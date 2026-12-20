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
	"runtime"
	"strings"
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

var testSeconds = 8

func main() {
	host := flag.String("tv", "", "IPv4-адрес телевизора")
	pin := flag.String("code", "", "Шестизначный код с экрана ТВ")
	test := flag.Bool("test", false, "Передать тестовое изображение вместо рабочего стола")
	flag.IntVar(&testSeconds, "test-seconds", 8, "Длительность тестового видео в секундах (1–600)")
	mute := flag.Bool("mute", false, "Отключить передачу звука")
	localAudio := flag.Bool("local-audio", false, "Оставить звук также на компьютере")
	discover := flag.Bool("discover", false, "Найти телевизоры и завершить поиск")
	ui := flag.Bool("ui", false, "Принимать адрес, код и команду остановки от окна приложения")
	flag.Parse()
	durationSet := false
	flag.Visit(func(f *flag.Flag) {
		if f.Name == "test-seconds" {
			durationSet = true
		}
	})
	if !*test && durationSet {
		fmt.Fprintln(os.Stderr, "Для теста добавьте параметр -test")
		os.Exit(2)
	}
	if *test && (testSeconds < 1 || testSeconds > 600) {
		fmt.Fprintln(os.Stderr, "Длительность теста должна быть от 1 до 600 секунд")
		os.Exit(2)
	}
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
	if tcp, ok := conn.(*net.TCPConn); ok && !test {
		if release := mediaPriority(tcp); release != nil {
			defer release()
			if ui {
				fmt.Println("UI_QOS audio-video")
			}
		}
	}

	capture, cancel := context.WithCancel(ctx)
	defer cancel()
	writer := startWriter(conn, cancel, ui)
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
					err = testAudio(capture, started, send)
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
	var videoStart time.Time
	sendVideo := func(data []byte, frames int) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		now := time.Now()
		if frames == 0 {
			videoStart = now
		}
		// The desktop can slow down. Its timeline must still advance with
		// the audio clock, including intervals with no new picture.
		micros := uint64(now.Sub(videoStart).Microseconds())
		if test {
			micros = uint64(frames) * 1000000 / frameRate
		}
		if err := writer.send(data, 0, micros); err != nil {
			return fmt.Errorf("Телевизор закрыл соединение: %w", err)
		}
		if frames == 0 && !mute {
			audioStart <- videoStart
		}
		return nil
	}
	frames, streamErr := runVideo(capture, ffmpeg, test, !test, sendVideo)
	if frames == 0 && !test && capture.Err() == nil && streamErr != nil {
		fmt.Println("Пробую совместимый захват Windows.")
		_, streamErr = runVideo(capture, ffmpeg, false, false, sendVideo)
	}
	cancel()
	var audioErr error
	if !mute {
		audioErr = <-audioDone
	}
	if err := writer.finish(); err != nil {
		return err
	}
	if audioErr != nil {
		return fmt.Errorf("Захват звука Windows прервался: %w", audioErr)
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
	streamErr := readVideoChunks(output, func(frame []byte) error {
		if err := send(frame, frames); err != nil {
			return err
		}
		if frames == 0 && hardware {
			fmt.Println("Использую Desktop Duplication.")
		}
		frames++
		return nil
	})
	if streamErr != nil {
		stop()
		output.Close()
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
		args = append(args, "-re", "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=60", "-t", fmt.Sprint(testSeconds))
	} else if hardware {
		// Pull directly from Desktop Duplication when the encoder is ready.
		// Pace acquired frames without filling capture stalls with duplicates.
		// On larger CPUs x264 can encode each frame immediately. Keep
		// NVENC on smaller machines to leave room for the foreground app.
		format := "nv12"
		encoder := []string{"-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull",
			"-zerolatency", "1", "-delay", "2", "-rc-lookahead", "0", "-rc", "vbr",
			"-cq", "19", "-b:v", "4200k", "-aud", "1"}
		if runtime.NumCPU() >= 12 {
			format = "yuv420p"
			encoder = []string{"-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
				"-threads", "6", "-crf", "22", "-x264-params", "aud=1:repeat-headers=1"}
		}
		graph := "ddagrab=framerate=75:draw_mouse=1,hwdownload,format=bgra," + scale +
			",format=" + format + ",settb=1/60000,setpts=N*1000,realtime=limit=0.04"
		args = append(args, "-filter_complex_threads", "4", "-filter_complex", graph,
			"-r", "60", "-an", "-pix_fmt", format)
		args = append(args, encoder...)
		args = append(args,
			"-maxrate", "6200k", "-bufsize", "480k", "-g", "20", "-bf", "0",
			"-profile:v", "baseline", "-level:v", "4.2",
			"-fps_mode", "cfr", "-flush_packets", "1", "-f", "avi", "pipe:1")
		return args
	} else {
		args = append(args, "-f", "gdigrab", "-framerate", "60", "-i", "desktop",
			"-vf", scale+",setpts=N/(60*TB)", "-fps_mode", "passthrough")
	}
	return append(args, "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p",
		"-preset", "ultrafast", "-tune", "zerolatency", "-profile:v", "baseline",
		"-threads", "4", "-g", "30", "-bf", "0", "-crf", "22", "-level:v", "4.2",
		"-maxrate", "6500k", "-bufsize", "750k",
		"-x264-params", "aud=1:repeat-headers=1", "-flush_packets", "1", "-f", "avi", "pipe:1")
}

func testAudio(ctx context.Context, started time.Time, send func([]byte) error) error {
	const block = 10 * time.Millisecond
	tick := time.NewTicker(block)
	defer tick.Stop()
	pcm := make([]byte, audioRate*4/100)
	// Like WASAPI, base the sample count on the media clock. A slow wakeup
	// must not shorten every subsequent second of the synthetic soundtrack.
	sent := 0
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-tick.C:
			due := int(time.Since(started) / block)
			if due-sent > 4 {
				sent = due - 4
			}
			for sent < due {
				sampleIndex := sent * (audioRate / 100)
				for offset := 0; offset < len(pcm); offset += 4 {
					// Full-size stereo traffic with a quiet, smoothly gated reference tone.
					phase := 2 * math.Pi * float64(sampleIndex%audioRate) / audioRate
					gain := 6.0
					if n := sampleIndex % (5 * audioRate); n < audioRate/8 {
						window := math.Sin(math.Pi * float64(n) * 8 / audioRate)
						gain += 100 * window * window
					}
					binary.LittleEndian.PutUint16(pcm[offset:offset+2], uint16(int16(gain*math.Sin(phase*400))))
					binary.LittleEndian.PutUint16(pcm[offset+2:offset+4], uint16(int16(gain*math.Sin(phase*500))))
					sampleIndex++
				}
				if err := send(pcm); err != nil && ctx.Err() == nil {
					return err
				}
				sent++
			}
		}
	}
}

// FFmpeg writes one size-prefixed Annex B access unit per AVI video chunk.
// AVI stays local to the pipe. A frame can go to the TV as soon as its last
// byte arrives, even if capture pauses before the next access unit.
func readVideoChunks(input io.Reader, send func([]byte) error) error {
	in := bufio.NewReaderSize(input, 32768)
	var header [12]byte
	if _, err := io.ReadFull(in, header[:]); err != nil {
		return err
	}
	if string(header[:4]) != "RIFF" || string(header[8:]) != "AVI " {
		return errors.New("FFmpeg не выдал заголовок AVI")
	}

	// Only the non-seekable, single video stream produced by ffmpegArgs
	// is expected here. RIFF pads odd chunk lengths to an even boundary.
	frame := make([]byte, 0, 65536)
	media := false
	for {
		if _, err := io.ReadFull(in, header[:8]); err != nil {
			if err == io.EOF && media {
				return nil
			}
			return err
		}
		tag := string(header[:4])
		size := int64(binary.LittleEndian.Uint32(header[4:8]))
		padded := size + size%2
		if !media && tag == "LIST" {
			if size < 4 {
				return errors.New("Повреждён заголовок AVI")
			}
			if _, err := io.ReadFull(in, header[8:]); err != nil {
				return err
			}
			if string(header[8:]) == "movi" {
				media = true
				continue
			}
			padded -= 4
		}
		if !media || tag == "JUNK" || tag == "idx1" {
			if padded > maxFrame {
				return errors.New("Превышен размер заголовка AVI")
			}
			if _, err := io.CopyN(io.Discard, in, padded); err != nil {
				return err
			}
			continue
		}
		if tag != "00dc" || size > maxFrame {
			return errors.New("Некорректный видеокадр FFmpeg")
		}
		if size == 0 {
			continue
		}
		if int64(cap(frame)) < padded {
			frame = make([]byte, padded)
		}
		if _, err := io.ReadFull(in, frame[:padded]); err != nil {
			return err
		}
		if err := send(frame[:size]); err != nil {
			return err
		}
	}
}
