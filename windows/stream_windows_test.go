package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net"
	"testing"
	"time"
)

var key = []byte{0, 0, 0, 1, 9, 16, 0, 0, 1, 103, 10, 0, 0, 0, 1, 101, 77}
var delta = []byte{0, 0, 1, 9, 16, 0, 0, 1, 65, 123}

func TestRecovery(t *testing.T) {
	if !isIDR(key) || isIDR(delta) {
		t.Fatal("Annex B classification")
	}
	sender, reader := net.Pipe()
	defer sender.Close()
	defer reader.Close()
	reader.SetReadDeadline(time.Now().Add(4 * time.Second))
	w := startWriter(sender, func() {}, false)
	if err := w.send(key, 0, 0); err != nil {
		t.Fatal(err)
	}
	// Read one byte and leave the socket blocked. The producers must stay live.
	if _, err := io.ReadFull(reader, make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	began := time.Now()
	for i := 1; i < 100; i++ {
		if err := w.send(delta, 0, uint64(i)); err != nil {
			t.Fatal(err)
		}
		if err := w.send([]byte{1, 2, 3, 4}, audioFlag, uint64(i)); err != nil {
			t.Fatal(err)
		}
	}
	if time.Since(began) > time.Second {
		t.Fatal("Producer waited for the network")
	}
	w.mu.Lock()
	if w.queued > maxQueuedBytes || w.pictures > maxQueuedPictures || w.audio > maxQueuedPCM {
		t.Error("Queue limit")
	}
	for _, p := range w.pending {
		p.at = time.Now().Add(-time.Second)
	}
	w.mu.Unlock()
	frame := bytes.Clone(key)
	w.send(delta, 0, 101)
	w.send([]byte{4, 5, 6, 7}, audioFlag, 102)
	w.send(frame, 0, 103)
	frame[len(frame)-1] = 1 // Producer reuses capture buffers on return.
	w.send(delta, 0, 104)
	done := make(chan error, 1)
	go func() { done <- w.finish() }()
	if _, err := io.ReadFull(reader, make([]byte, 16+len(key)-1)); err != nil {
		t.Fatal(err)
	}
	for _, want := range []struct {
		pts  uint64
		data []byte
	}{{102, []byte{4, 5, 6, 7}}, {103, key}, {104, delta}} {
		var header [16]byte
		if _, err := io.ReadFull(reader, header[:]); err != nil {
			t.Fatal(err)
		}
		if got := binary.BigEndian.Uint64(header[8:]); got != want.pts {
			t.Fatalf("PTS %d want %d", got, want.pts)
		}
		data := make([]byte, binary.BigEndian.Uint32(header[:4]))
		if _, err := io.ReadFull(reader, data); err != nil || !bytes.Equal(data, want.data) {
			t.Fatal("Corrupt payload", err)
		}
	}
	if err := <-done; err != nil || w.skipped != 100 || w.lostPCM != 99*4 {
		t.Fatal("drop accounting", err, w.skipped, w.lostPCM)
	}
}
func TestFailureCancelsProducer(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	w := startWriter(a, cancel, false)
	b.Close()
	w.send(key, 0, 0)
	<-ctx.Done()
	if ctx.Err() != context.Canceled || w.finish() == nil {
		t.Fatal("Lost writer error")
	}
}
func TestAudioOnly(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	b.SetReadDeadline(time.Now().Add(time.Second))
	w := startWriter(a, func() {}, false)
	if err := w.send(make([]byte, 1920), audioFlag, 0); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(b, make([]byte, 1936)); err != nil {
		t.Fatal(err)
	}
	if err := w.finish(); err != nil {
		t.Fatal(err)
	}
}
