package main

import (
	"context"
	"fmt"
	"runtime"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

var (
	ole32             = syscall.NewLazyDLL("ole32.dll")
	coInitialize      = ole32.NewProc("CoInitializeEx")
	coUninitialize    = ole32.NewProc("CoUninitialize")
	coCreateInstance  = ole32.NewProc("CoCreateInstance")
	deviceEnumerator  = syscall.GUID{Data1: 0xbcde0395, Data2: 0xe52f, Data3: 0x467c, Data4: [8]byte{0x8e, 0x3d, 0xc4, 0x57, 0x92, 0x91, 0x69, 0x2e}}
	iidEnumerator     = syscall.GUID{Data1: 0xa95664d2, Data2: 0x9614, Data3: 0x4f35, Data4: [8]byte{0xa7, 0x46, 0xde, 0x8d, 0xb6, 0x36, 0x17, 0xe6}}
	iidAudioClient    = syscall.GUID{Data1: 0x1cb9ad4c, Data2: 0xdbfa, Data3: 0x4c32, Data4: [8]byte{0xb1, 0x78, 0xc2, 0xf5, 0x68, 0xa7, 0x03, 0xb2}}
	iidCaptureClient  = syscall.GUID{Data1: 0xc8adbd64, Data2: 0xe71e, Data3: 0x48a0, Data4: [8]byte{0xa4, 0xde, 0x18, 0x5c, 0x39, 0x5c, 0xd3, 0x17}}
	iidEndpointVolume = syscall.GUID{Data1: 0x5cdf2c82, Data2: 0x841e, Data3: 0x4546, Data4: [8]byte{0x97, 0x22, 0x0c, 0xf7, 0x40, 0x78, 0x22, 0x9a}}
)

const (
	clsctxAll       = 23
	streamLoopback  = 0x00020000
	streamConvert   = 0x80000000
	streamQuality   = 0x08000000
	bufferSilent    = 0x2
	audioBlockBytes = 4
)

type comObject struct {
	vtable *[21]uintptr
}

//go:uintptrescapes
func (object *comObject) call(index int, args ...uintptr) uintptr {
	params := make([]uintptr, 1, len(args)+1)
	params[0] = uintptr(unsafe.Pointer(object))
	params = append(params, args...)
	result, _, _ := syscall.SyscallN(object.vtable[index], params...)
	return result
}

type pcmFormat struct {
	formatTag      uint16
	channels       uint16
	samplesPerSec  uint32
	avgBytesPerSec uint32
	blockAlign     uint16
	bitsPerSample  uint16
	extraBytes     uint16
}

func checkHR(result uintptr, operation string) error {
	if int32(result) < 0 {
		return fmt.Errorf("%s (0x%08X)", operation, uint32(result))
	}
	return nil
}

func captureLoopback(ctx context.Context, send func([]byte) error, tvOnly bool) error {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	result, _, _ := coInitialize.Call(0, 0)
	if err := checkHR(result, "CoInitializeEx"); err != nil {
		return err
	}
	defer coUninitialize.Call()

	var enumerator *comObject
	result, _, _ = coCreateInstance.Call(uintptr(unsafe.Pointer(&deviceEnumerator)), 0, clsctxAll,
		uintptr(unsafe.Pointer(&iidEnumerator)), uintptr(unsafe.Pointer(&enumerator)))
	if err := checkHR(result, "Открытие списка аудиоустройств"); err != nil {
		return err
	}
	defer enumerator.call(2)

	var endpoint *comObject
	// eRender, eConsole: the current default speaker/headphone output.
	if err := checkHR(enumerator.call(4, 0, 0, uintptr(unsafe.Pointer(&endpoint))),
		"Поиск устройства вывода по умолчанию"); err != nil {
		return err
	}
	defer endpoint.call(2)

	var client *comObject
	if tvOnly {
		var err error
		client, err = processAudioClient(ctx)
		if err != nil {
			return err
		}
	} else {
		if err := checkHR(endpoint.call(3, uintptr(unsafe.Pointer(&iidAudioClient)), clsctxAll, 0,
			uintptr(unsafe.Pointer(&client))), "Открытие WASAPI"); err != nil {
			return err
		}
	}
	defer client.call(2)

	format := pcmFormat{formatTag: 1, channels: 2, samplesPerSec: audioRate,
		avgBytesPerSec: audioRate * audioBlockBytes, blockAlign: audioBlockBytes, bitsPerSample: 16}
	streamFlags := uintptr(streamLoopback | streamConvert | streamQuality)
	if tvOnly {
		streamFlags = streamLoopback
	}
	if err := checkHR(client.call(3, 0, streamFlags, 1000000, 0,
		uintptr(unsafe.Pointer(&format)), 0), "Настройка стереозахвата WASAPI"); err != nil {
		return err
	}
	var capture *comObject
	if err := checkHR(client.call(14, uintptr(unsafe.Pointer(&iidCaptureClient)),
		uintptr(unsafe.Pointer(&capture))), "Получение аудиопотока"); err != nil {
		return err
	}
	defer capture.call(2)
	if err := checkHR(client.call(10), "Запуск захвата звука"); err != nil {
		return err
	}
	defer client.call(11)
	if tvOnly {
		restore, err := muteOutput(endpoint)
		if err != nil {
			return err
		}
		defer restore()
	}

	ticker := time.NewTicker(4 * time.Millisecond)
	defer ticker.Stop()
	pcm := make([]byte, 32768)
	var gaps loopbackGaps
	// Opening a new Windows playback stream can block GetNextPacketSize.
	// Keep the playout clock independent of that COM call.
	clockCtx, stopClock := context.WithCancel(ctx)
	clockDone := make(chan error, 1)
	go func() {
		defer close(clockDone)
		clockDone <- gaps.run(clockCtx, send)
	}()
	defer func() {
		stopClock()
		<-clockDone
	}()
	for {
		select {
		case <-ctx.Done():
			return nil
		case err := <-clockDone:
			return err
		case <-ticker.C:
			for ctx.Err() == nil {
				size, err := capturePacket(capture, pcm)
				if err != nil {
					return err
				}
				if size == 0 {
					break
				}
				gaps.mu.Lock()
				gaps.active(time.Now())
				err = send(pcm[:size])
				gaps.mu.Unlock()
				if err != nil {
					if ctx.Err() != nil {
						return nil
					}
					return err
				}
			}
		}
	}
}

// Some WASAPI endpoints stop producing packets between sounds. Preserve
// the receiver's playout buffer through idle periods without recording or
// replaying any old audio. Never catch up a long stall with a burst.
type loopbackGaps struct {
	mu      sync.Mutex
	next    time.Time
	silence [audioRate * audioBlockBytes / 100]byte
}

func (g *loopbackGaps) run(ctx context.Context, send func([]byte) error) error {
	tick := time.NewTicker(5 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-tick.C:
			g.mu.Lock()
			var err error
			if g.pad(time.Now()) {
				err = send(g.silence[:])
			}
			g.mu.Unlock()
			if err != nil {
				return err
			}
		}
	}
}

func (g *loopbackGaps) active(now time.Time) {
	// Allow time for two normal 10 ms capture periods and scheduler jitter.
	g.next = now.Add(25 * time.Millisecond)
}

func (g *loopbackGaps) pad(now time.Time) bool {
	if g.next.IsZero() || now.Before(g.next) {
		return false
	}
	if now.Sub(g.next) >= 10*time.Millisecond {
		g.next = now
	}
	g.next = g.next.Add(10 * time.Millisecond)
	return true
}

func muteOutput(endpoint *comObject) (func(), error) {
	var volume *comObject
	if err := checkHR(endpoint.call(3, uintptr(unsafe.Pointer(&iidEndpointVolume)), clsctxAll, 0,
		uintptr(unsafe.Pointer(&volume))), "Открытие управления звуковым выходом"); err != nil {
		return nil, err
	}
	var wasMuted int32
	if err := checkHR(volume.call(15, uintptr(unsafe.Pointer(&wasMuted))),
		"Чтение состояния звукового выхода"); err != nil {
		volume.call(2)
		return nil, err
	}
	if wasMuted != 0 {
		volume.call(2)
		return func() {}, nil
	}
	if err := checkHR(volume.call(14, 1, 0), "Отключение звука на ноутбуке"); err != nil {
		volume.call(2)
		return nil, err
	}
	return func() {
		err := checkHR(volume.call(14, 0, 0), "Восстановление звука на ноутбуке")
		volume.call(2)
		if err != nil {
			fmt.Println(err)
		}
	}, nil
}

func capturePacket(capture *comObject, pcm []byte) (int, error) {
	var available uint32
	if err := checkHR(capture.call(5, uintptr(unsafe.Pointer(&available))),
		"Чтение очереди WASAPI"); err != nil || available == 0 {
		return 0, err
	}
	var data *byte
	var frames, flags uint32
	if err := checkHR(capture.call(3, uintptr(unsafe.Pointer(&data)), uintptr(unsafe.Pointer(&frames)),
		uintptr(unsafe.Pointer(&flags)), 0, 0), "Захват аудиосэмплов"); err != nil {
		return 0, err
	}
	if frames == 0 {
		return 0, nil
	}
	size := int(frames) * audioBlockBytes
	if size <= len(pcm) {
		if flags&bufferSilent != 0 || data == nil {
			clear(pcm[:size])
		} else {
			copy(pcm[:size], unsafe.Slice(data, size))
		}
	}
	if err := checkHR(capture.call(4, uintptr(frames)), "Освобождение аудиобуфера"); err != nil {
		return 0, err
	}
	if size > len(pcm) {
		return 0, fmt.Errorf("Аудиобуфер WASAPI слишком велик: %d байт", size)
	}
	return size, nil
}
