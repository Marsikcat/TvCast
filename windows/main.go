package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"flag"
	"fmt"
	"io"
	"math"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	port      = "8765"
	width     = 1920
	height    = 1080
	frameRate = 60
	maxFrame  = 1024 * 1024
	audioFlag = 4
	audioRate = 48000
)

func main() {
	host := flag.String("tv", "", "IPv4-адрес телевизора")
	pin := flag.String("code", "", "Шестизначный код с экрана ТВ")
	test := flag.Bool("test", false, "Передать тестовое изображение вместо рабочего стола")
	mute := flag.Bool("mute", false, "Отключить передачу звука")
	localAudio := flag.Bool("local-audio", false, "Оставить звук также на компьютере")
	discover := flag.Bool("discover", false, "Найти телевизоры и завершить поиск")
	ui := flag.Bool("ui", false, "Принимать адрес, код и команду остановки от окна приложения")
	flag.Parse()
	if *discover {
		for _, tv := range discoverTVs() {
			fmt.Printf("%s\t%s\n", tv.host, strings.ReplaceAll(tv.name, "\t", " "))
		}
		return
	}
	interactive := !*ui && (*host == "" || *pin == "")
	console := bufio.NewReader(os.Stdin)
	if *ui {
		*host = readLine(console)
		*pin = readLine(console)
	} else {
		if *host == "" {
			*host = selectTV(console)
		}
		if *pin == "" {
			fmt.Print("Код с экрана телевизора: ")
			*pin = readLine(console)
		}
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if *ui {
		go func() {
			// A stop line or a closed parent pipe must both release capture and sound.
			_, _ = console.ReadString('\n')
			stop()
		}()
	}
	if err := sendScreen(ctx, *host, *pin, *test, *mute, *localAudio, *ui); err != nil && ctx.Err() == nil {
		fmt.Fprintln(os.Stderr, err)
		if interactive {
			fmt.Print("Нажми Enter для выхода.")
			console.ReadString('\n')
		}
		os.Exit(1)
	}
}

func readLine(in *bufio.Reader) string {
	line, _ := in.ReadString('\n')
	return strings.TrimSpace(line)
}

func sendScreen(ctx context.Context, host, pin string, test, mute, localAudio, ui bool) error {
	address := net.ParseIP(host)
	if address == nil || address.To4() == nil {
		return errors.New("Введи адрес IPv4, показанный на телевизоре")
	}
	if len(pin) != 6 || strings.IndexFunc(pin, func(r rune) bool { return r < '0' || r > '9' }) >= 0 {
		return errors.New("Код должен содержать шесть цифр")
	}
	ffmpeg, err := exec.LookPath("ffmpeg.exe")
	if err != nil {
		return errors.New("Нужен ffmpeg.exe в PATH")
	}

	dialer := net.Dialer{Timeout: 4 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp4", net.JoinHostPort(address.String(), port))
	if err != nil {
		return fmt.Errorf("Не удалось подключиться к ТВ. Проверь адрес и локальную сеть: %w", err)
	}
	defer conn.Close()
	disconnected := make(chan struct{})
	defer close(disconnected)
	go func() {
		select {
		case <-ctx.Done():
			_ = conn.Close()
		case <-disconnected:
		}
	}()
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.SetWriteBuffer(64 * 1024)
	}
	if err := pair(conn, pin); err != nil {
		return err
	}

	capture, cancel := context.WithCancel(ctx)
	defer cancel()
	writer := frameWriter{conn: conn}
	audioStart := make(chan time.Time, 1)
	audioDone := make(chan error, 1)
	if !mute {
		go func() {
			select {
			case started := <-audioStart:
				send := func(pcm []byte) error {
					return writer.send(pcm, audioFlag, uint64(time.Since(started).Microseconds()))
				}
				var err error
				if test {
					err = testAudio(capture, send)
				} else {
					err = captureLoopback(capture, send, !localAudio)
				}
				audioDone <- err
				if err != nil {
					cancel()
				}
			case <-capture.Done():
				audioDone <- nil
			}
		}()
	}
	if test {
		fmt.Println("Проверка соединения. Передаю тестовое изображение.")
	} else {
		fmt.Println("Передаю рабочий стол на ТВ. Ctrl+C останавливает трансляцию.")
	}
	var measuredAt time.Time
	var lastFrame int
	sendVideo := func(data []byte, frames int) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		micros := uint64(frames) * 1000000 / frameRate
		if err := writer.send(data, 0, micros); err != nil {
			return fmt.Errorf("Телевизор закрыл соединение: %w", err)
		}
		if frames == 0 && !mute {
			audioStart <- time.Now()
		}
		if ui {
			now := time.Now()
			if frames == 0 {
				fmt.Println("UI_STARTED")
				measuredAt = now
			} else if elapsed := now.Sub(measuredAt); elapsed >= time.Second {
				fmt.Printf("UI_FPS %.0f\n", float64(frames-lastFrame)/elapsed.Seconds())
				measuredAt, lastFrame = now, frames
			}
		}
		return nil
	}
	frames, streamErr := runVideo(capture, ffmpeg, test, !test, sendVideo)
	if frames == 0 && !test && capture.Err() == nil && streamErr != nil {
		fmt.Println("Пробую совместимый захват Windows.")
		_, streamErr = runVideo(capture, ffmpeg, false, false, sendVideo)
	}
	cancel()
	if !mute {
		if err := <-audioDone; err != nil {
			return fmt.Errorf("Захват звука Windows прервался: %w", err)
		}
	}
	if streamErr != nil {
		return streamErr
	}
	return nil
}

func runVideo(ctx context.Context, ffmpeg string, test, hardware bool,
	send func([]byte, int) error) (int, error) {
	run, stop := context.WithCancel(ctx)
	defer stop()
	cmd := exec.CommandContext(run, ffmpeg, ffmpegArgs(test, hardware)...)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	cmd.Stderr = os.Stderr
	output, err := cmd.StdoutPipe()
	if err != nil {
		return 0, err
	}
	if err = cmd.Start(); err != nil {
		return 0, err
	}
	frames := 0
	streamErr := splitAVC(output, func(frame []byte) error {
		if err := send(frame, frames); err != nil {
			return err
		}
		if frames == 0 && hardware {
			fmt.Println("Использую Desktop Duplication и NVIDIA NVENC.")
		}
		frames++
		return nil
	})
	if streamErr != nil {
		stop()
	}
	processErr := cmd.Wait()
	if streamErr != nil {
		return frames, streamErr
	}
	if processErr != nil {
		return frames, fmt.Errorf("FFmpeg завершил захват с ошибкой: %w", processErr)
	}
	if frames == 0 {
		return 0, errors.New("FFmpeg не выдал видеокадры")
	}
	return frames, nil
}

func pair(conn net.Conn, pin string) error {
	if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		return err
	}
	var hello [15]byte
	copy(hello[:4], "TLK2")
	copy(hello[4:10], pin)
	binary.BigEndian.PutUint16(hello[10:12], width)
	binary.BigEndian.PutUint16(hello[12:14], height)
	hello[14] = frameRate
	if _, err := conn.Write(hello[:]); err != nil {
		return err
	}
	var reply [1]byte
	if _, err := io.ReadFull(conn, reply[:]); err != nil {
		return fmt.Errorf("Телевизор не подтвердил подключение: %w", err)
	}
	if reply[0] != 6 {
		return errors.New("Телевизор отклонил подключение. Проверь код")
	}
	return conn.SetDeadline(time.Time{})
}

func ffmpegArgs(test, hardware bool) []string {
	args := []string{"-hide_banner", "-loglevel", "error", "-nostdin"}
	scale := "scale=1920:1080:force_original_aspect_ratio=decrease:force_divisible_by=2,pad=1920:1080:(ow-iw)/2:(oh-ih)/2"
	if test {
		args = append(args, "-re", "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=60", "-t", "8")
	} else if hardware {
		args = append(args, "-f", "lavfi", "-probesize", "32", "-analyzeduration", "0",
			"-i", "ddagrab=framerate=75:draw_mouse=1",
			"-vf", "fps=60,hwdownload,format=bgra,"+scale+",format=bgra,setpts=N/(60*TB)",
			"-an", "-c:v", "h264_nvenc", "-pix_fmt", "bgra", "-preset", "p1", "-tune", "ull",
			"-zerolatency", "1", "-delay", "0", "-rc-lookahead", "0", "-rc", "cbr", "-b:v", "6500k",
			"-maxrate", "6500k", "-bufsize", "750k", "-g", "60", "-bf", "0",
			"-profile:v", "baseline", "-level:v", "4.2", "-aud", "1",
			"-fps_mode", "passthrough", "-f", "h264", "pipe:1")
		return args
	} else {
		args = append(args, "-f", "gdigrab", "-framerate", "60", "-i", "desktop",
			"-vf", "fps=60,"+scale)
	}
	return append(args, "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p",
		"-preset", "ultrafast", "-tune", "zerolatency", "-profile:v", "baseline",
		"-threads", "4", "-g", "60", "-bf", "0", "-crf", "22", "-level:v", "4.2",
		"-maxrate", "6500k", "-bufsize", "750k",
		"-x264-params", "aud=1:repeat-headers=1", "-f", "h264", "pipe:1")
}

type frameWriter struct {
	conn net.Conn
	mu   sync.Mutex
}

func (out *frameWriter) send(frame []byte, flags uint32, micros uint64) error {
	out.mu.Lock()
	defer out.mu.Unlock()
	if err := out.conn.SetWriteDeadline(time.Now().Add(5 * time.Second)); err != nil {
		return err
	}
	var header [16]byte
	binary.BigEndian.PutUint32(header[:4], uint32(len(frame)))
	binary.BigEndian.PutUint32(header[4:8], flags)
	binary.BigEndian.PutUint64(header[8:], micros)
	buffers := net.Buffers{header[:], frame}
	_, err := buffers.WriteTo(out.conn)
	return err
}

func testAudio(ctx context.Context, send func([]byte) error) error {
	tick := time.NewTicker(10 * time.Millisecond)
	defer tick.Stop()
	pcm := make([]byte, audioRate*4/100)
	var sampleIndex int
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-tick.C:
			for offset := 0; offset < len(pcm); offset += 4 {
				sample := int16(1800 * math.Sin(2*math.Pi*440*float64(sampleIndex)/audioRate))
				if sampleIndex%audioRate >= audioRate/5 {
					sample = 0
				}
				binary.LittleEndian.PutUint16(pcm[offset:offset+2], uint16(sample))
				binary.LittleEndian.PutUint16(pcm[offset+2:offset+4], uint16(sample))
				sampleIndex++
			}
			if err := send(pcm); err != nil && ctx.Err() == nil {
				return err
			}
		}
	}
}

// FFmpeg inserts an access unit delimiter (NAL type 9) at the start of each frame.
// The splitter preserves the SPS/PPS and every slice in the same access unit.
func splitAVC(input io.Reader, send func([]byte) error) error {
	in := bufio.NewReaderSize(input, 32768)
	frame := make([]byte, 0, 262144)
	zeroes, start := 0, 0
	seenDelimiter, readNalType := false, false
	for {
		b, err := in.ReadByte()
		if err == io.EOF {
			if seenDelimiter && len(frame) > 0 {
				return send(frame)
			}
			return nil
		}
		if err != nil {
			return err
		}
		if readNalType && b&31 == 9 {
			if seenDelimiter && start > 0 {
				if err := send(frame[:start]); err != nil {
					return err
				}
				frame = append(frame[:0], frame[start:]...)
			}
			seenDelimiter = true
		}
		readNalType = b == 1 && zeroes >= 2
		if readNalType {
			prefix := zeroes
			if prefix > 3 {
				prefix = 3
			}
			start = len(frame) - prefix
		}
		frame = append(frame, b)
		if len(frame) > maxFrame {
			return errors.New("Видеокадр превысил допустимый размер")
		}
		if b == 0 {
			zeroes++
		} else {
			zeroes = 0
		}
	}
}
