package main

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

const (
	maxQueuedPictures = 6
	maxQueuedPCM      = 10
	maxQueuedBytes    = 2 << 20
	maxPacketAge      = 90 * time.Millisecond
	audioWait         = 10 * time.Millisecond
)

// Request Windows' audio/video traffic class only for the paired TCP
// socket. Closing the qWave handle removes its flow. This is optional on
// systems without qWave, and does not change any network adapter setting.
func mediaPriority(conn *net.TCPConn) func() {
	root := os.Getenv("SystemRoot")
	if !filepath.IsAbs(root) {
		return nil
	}
	qwave := syscall.NewLazyDLL(filepath.Join(root, "System32", "qwave.dll"))
	open := qwave.NewProc("QOSCreateHandle")
	add := qwave.NewProc("QOSAddSocketToFlow")
	closeHandle := qwave.NewProc("QOSCloseHandle")
	if open.Find() != nil || add.Find() != nil || closeHandle.Find() != nil {
		return nil
	}
	raw, err := conn.SyscallConn()
	if err != nil {
		return nil
	}
	version := [2]uint16{1, 0}
	var handle syscall.Handle
	ok, _, _ := open.Call(uintptr(unsafe.Pointer(&version)), uintptr(unsafe.Pointer(&handle)))
	if ok == 0 {
		return nil
	}
	release := func() { closeHandle.Call(uintptr(handle)) }
	const audioVideo, nonAdaptive = 3, 2
	var flow uint32
	err = raw.Control(func(fd uintptr) {
		ok, _, _ = add.Call(uintptr(handle), fd, 0, audioVideo, nonAdaptive, uintptr(unsafe.Pointer(&flow)))
	})
	if err != nil || ok == 0 {
		release()
		return nil
	}
	return release
}

type mediaPacket struct {
	wire       []byte
	at         time.Time
	video, idr bool
}

// One goroutine owns the socket. Neither producer ever holds a lock across I/O.
// Audio is collected up to the next picture to avoid interleaving small writes.
type frameWriter struct {
	conn                            net.Conn
	cancel                          context.CancelFunc
	ui                              bool
	wake                            chan struct{}
	done                            chan struct{}
	mu                              sync.Mutex
	pending                         []*mediaPacket
	pool                            []*mediaPacket
	pooled, queued, pictures, audio int
	needIDR, closing                bool
	err                             error
	skipped, lostPCM                int
	maxWrite                        time.Duration
	written                         int64
}

func startWriter(conn net.Conn, cancel context.CancelFunc, ui bool) *frameWriter {
	w := &frameWriter{conn: conn, cancel: cancel, ui: ui, wake: make(chan struct{}, 1), done: make(chan struct{})}
	go w.run()
	return w
}

func (w *frameWriter) signal() {
	select {
	case w.wake <- struct{}{}:
	default:
	}
}

// Access units are Annex B. AUD, SPS, PPS and SEI may precede the IDR slice.
func isIDR(data []byte) bool {
	for i := 2; i+1 < len(data); i++ {
		if data[i] != 1 || data[i-1] != 0 || data[i-2] != 0 {
			continue
		}
		switch data[i+1] & 31 {
		case 5:
			return true
		case 1, 2, 3, 4:
			return false
		}
	}
	return false
}

func (w *frameWriter) recycle(p *mediaPacket) {
	if w.pooled+cap(p.wire) <= maxQueuedBytes && len(w.pool) < maxQueuedPCM+maxQueuedPictures {
		w.pooled += cap(p.wire)
		w.pool = append(w.pool, p)
	}
}

// Dropping a reference picture invalidates all following deltas until an IDR.
func (w *frameWriter) pop(drop bool) *mediaPacket {
	p := w.pending[0]
	copy(w.pending, w.pending[1:])
	w.pending[len(w.pending)-1] = nil
	w.pending = w.pending[:len(w.pending)-1]
	w.queued -= len(p.wire)
	if p.video {
		w.pictures--
		if drop {
			w.needIDR = true
			w.skipped++
		}
	} else {
		w.audio--
		if drop {
			w.lostPCM += len(p.wire) - 16
		}
	}
	if drop {
		w.recycle(p)
	}
	return p
}

func (w *frameWriter) send(data []byte, flags uint32, micros uint64) error {
	video := flags == 0
	if len(data) == 0 || len(data) > maxFrame || (!video && (flags != audioFlag || len(data) > 32768 || len(data)%4 != 0)) {
		return fmt.Errorf("некорректный пакет трансляции")
	}
	at := time.Now()
	key := video && isIDR(data)
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.err != nil {
		return w.err
	}
	if w.closing {
		return io.ErrClosedPipe
	}
	for len(w.pending) > 0 && (at.Sub(w.pending[0].at) > maxPacketAge || w.queued+16+len(data) > maxQueuedBytes ||
		(video && w.pictures >= maxQueuedPictures) || (!video && w.audio >= maxQueuedPCM)) {
		w.pop(true)
	}
	var p *mediaPacket
	if n := len(w.pool); n > 0 {
		p = w.pool[n-1]
		w.pool[n-1] = nil
		w.pool = w.pool[:n-1]
		w.pooled -= cap(p.wire)
	} else {
		p = new(mediaPacket)
	}
	if cap(p.wire) < 16+len(data) {
		p.wire = make([]byte, 16+len(data))
	}
	p.wire = p.wire[:16+len(data)]
	binary.BigEndian.PutUint32(p.wire, uint32(len(data)))
	binary.BigEndian.PutUint32(p.wire[4:], flags)
	binary.BigEndian.PutUint64(p.wire[8:], micros)
	copy(p.wire[16:], data)
	p.video, p.idr, p.at = video, key, at
	if video {
		w.pictures++
	} else {
		w.audio++
	}
	w.queued += len(p.wire)
	w.pending = append(w.pending, p)
	w.signal()
	return nil
}

// Pack up to one access unit and its preceding audio using the original TLK2 framing.
func (w *frameWriter) batch(dst []byte) ([]byte, bool, time.Duration, bool) {
	w.mu.Lock()
	defer w.mu.Unlock()
	now := time.Now()
	for len(w.pending) > 0 {
		p := w.pending[0]
		if now.Sub(p.at) > maxPacketAge || (p.video && w.needIDR && !p.idr) {
			w.pop(true)
			continue
		}
		if w.pictures == 0 && !w.closing && len(dst) == 0 {
			if wait := audioWait - now.Sub(p.at); wait > 0 {
				return dst, false, wait, false
			}
		}
		w.pop(false)
		dst = append(dst, p.wire...)
		w.recycle(p)
		if p.video {
			w.needIDR = false
			return dst, true, 0, false
		}
	}
	return dst, false, 0, w.closing && len(dst) == 0
}

func (w *frameWriter) run() {
	defer close(w.done)
	var start time.Time
	frames := 0
	buf := make([]byte, 0, 65536)
	for {
		payload, video, wait, stop := w.batch(buf[:0])
		if stop {
			return
		}
		if len(payload) == 0 {
			if wait <= 0 {
				<-w.wake
			} else {
				select {
				case <-w.wake:
				case <-time.After(wait):
				}
			}
			continue
		}
		buf = payload
		before := time.Now()
		err := w.conn.SetWriteDeadline(before.Add(2 * time.Second))
		if err == nil {
			var n int
			n, err = w.conn.Write(payload)
			if err == nil && n != len(payload) {
				err = io.ErrShortWrite
			}
		}
		if err != nil {
			w.mu.Lock()
			w.err = fmt.Errorf("передача на ТВ прервалась: %w", err)
			w.mu.Unlock()
			w.cancel()
			return
		}
		now := time.Now()
		w.written += int64(len(payload))
		if elapsed := now.Sub(before); elapsed > w.maxWrite {
			w.maxWrite = elapsed
		}
		if !video || !w.ui {
			continue
		}
		if start.IsZero() {
			fmt.Println("UI_STARTED")
			start = now
		} else {
			frames++
			if elapsed := now.Sub(start); elapsed >= time.Second {
				fmt.Printf("UI_FPS %.0f\n", float64(frames)/elapsed.Seconds())
				start, frames = now, 0
			}
		}
	}
}

func (w *frameWriter) finish() error {
	w.mu.Lock()
	w.closing = true
	w.mu.Unlock()
	w.signal()
	<-w.done
	if w.ui {
		fmt.Printf("UI_STATS maxWriteMs=%d skipped=%d droppedAudioMs=%d bytes=%d\n",
			w.maxWrite.Milliseconds(), w.skipped, w.lostPCM*1000/(audioRate*4), w.written)
	}
	return w.err
}
