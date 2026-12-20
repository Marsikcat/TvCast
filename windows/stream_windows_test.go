package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net"
	"os/exec"
	"strings"
	"testing"
	"testing/iotest"
	"time"
)

var key = []byte{0, 0, 0, 1, 9, 16, 0, 0, 1, 103, 10, 0, 0, 0, 1, 101, 77}
var delta = []byte{0, 0, 1, 9, 16, 0, 0, 1, 65, 123}

// A 2 s pause in capture used to cause the fps filter to encode ~120
// copies of the old desktop. Exercise the real temporal filters and mux
// options without recording the desktop or requiring an NVIDIA device.
func TestDesktopPauseDoesNotRepeatFrames(t *testing.T) {
	ffmpeg, err := exec.LookPath("ffmpeg.exe")
	if err != nil {
		t.Skip("FFmpeg not installed")
	}
	for _, hardware := range []bool{false, true} {
		mode := "software"
		if hardware {
			mode = "hardware"
		}
		t.Run(mode, func(t *testing.T) {
			args := ffmpegArgs(false, hardware)
			input := "color=black:s=128x72:r=75,trim=end_frame=16,geq=lum='16+N*10':cb=128:cr=128,setpts='PTS+if(gte(N,8),150,0)'"
			probe := []string{"-v", "error", "-nostdin", "-f", "lavfi", "-i", input}
			for i, arg := range args {
				switch arg {
				case "-vf", "-filter_complex":
					filters := args[i+1]
					if arg == "-filter_complex" {
						_, filters, _ = strings.Cut(filters, "hwdownload,format=bgra,")
					}
					probe = append(probe, "-vf", filters)
				case "-r", "-fps_mode":
					probe = append(probe, arg, args[i+1])
				}
			}
			probe = append(probe, "-f", "framemd5", "pipe:1")
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			output, err := exec.CommandContext(ctx, ffmpeg, probe...).CombinedOutput()
			if err != nil {
				t.Fatalf("FFmpeg: %v: %s", err, output)
			}
			seen := map[string]bool{}
			for _, row := range strings.Split(string(output), "\n") {
				if strings.HasPrefix(row, "#") || strings.TrimSpace(row) == "" {
					continue
				}
				fields := strings.Split(row, ",")
				hash := strings.TrimSpace(fields[len(fields)-1])
				if len(fields) != 6 || seen[hash] {
					t.Fatalf("invalid or repeated frame: %s", row)
				}
				seen[hash] = true
			}
			if len(seen) != 16 {
				t.Fatalf("got %d distinct frames, want 16", len(seen))
			}
		})
	}
}

func TestVideoChunks(t *testing.T) {
	header := []byte("RIFF\xff\xff\xff\xffAVI LIST\x04\x00\x00\x00hdrlLIST\xff\xff\xff\xffmovi")
	chunk := func(b []byte) []byte {
		p := binary.LittleEndian.AppendUint32([]byte("00dc"), uint32(len(b)))
		p = append(p, b...)
		if len(b)%2 == 1 {
			p = append(p, 0)
		}
		return p
	}
	stream := bytes.Join([][]byte{header, chunk(key), chunk(nil), chunk(delta)}, nil)
	var got [][]byte
	err := readVideoChunks(bytes.NewReader(stream), func(b []byte) error {
		got = append(got, bytes.Clone(b))
		return nil
	})
	if err != nil || len(got) != 2 || !bytes.Equal(got[0], key) || !bytes.Equal(got[1], delta) {
		t.Fatal("broken access units", err, got)
	}
	// No following frame, not even EOF, should be needed to send the first.
	first := io.MultiReader(bytes.NewReader(header), bytes.NewReader(chunk(key)), iotest.ErrReader(io.ErrNoProgress))
	err = readVideoChunks(iotest.OneByteReader(first), func(b []byte) error {
		if !bytes.Equal(b, key) {
			t.Fatal("corrupt first frame")
		}
		return io.ErrClosedPipe
	})
	if err != io.ErrClosedPipe {
		t.Fatal("waited for the next chunk or lost the send error", err)
	}
	for _, invalid := range [][]byte{
		header[:10], stream[:len(stream)-1],
		append(bytes.Clone(header), []byte("00dc\xff\xff\xff\xff")...),
	} {
		if readVideoChunks(bytes.NewReader(invalid), func([]byte) error { return nil }) == nil {
			t.Fatal("accepted invalid or incomplete chunk")
		}
	}
}

func TestLoopbackGap(t *testing.T) {
	var gaps loopbackGaps
	start := time.Unix(42, 0)
	at := func(ms int) time.Time { return start.Add(time.Duration(ms) * time.Millisecond) }
	if gaps.pad(start) {
		t.Fatal("started before first audio packet")
	}
	for i := 0; i <= 100; i += 10 {
		gaps.active(at(i))
		if gaps.pad(at(i + 9)) {
			t.Fatal("inserted silence during continuous input")
		}
	}
	if gaps.pad(at(124)) || !gaps.pad(at(125)) || gaps.pad(at(134)) || !gaps.pad(at(135)) {
		t.Fatal("idle audio clock")
	}
	if !gaps.pad(at(555)) || gaps.pad(at(556)) {
		t.Fatal("a long stall must not cause a burst")
	}
	gaps.active(at(562))
	if gaps.pad(at(568)) || len(gaps.silence) != 1920 {
		t.Fatal("resume audio")
	}
}

func TestLoopbackClockDuringBlockedRead(t *testing.T) {
	var gaps loopbackGaps
	gaps.active(time.Now().Add(-time.Second))
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	packets := 0
	err := gaps.run(ctx, func(pcm []byte) error {
		if !bytes.Equal(pcm, make([]byte, 1920)) {
			t.Fatal("expected 10 ms of stereo silence")
		}
		packets++
		return io.ErrClosedPipe
	})
	if err != io.ErrClosedPipe || packets != 1 {
		t.Fatal("silent clock did not stop on sender error", err, packets)
	}
}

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
