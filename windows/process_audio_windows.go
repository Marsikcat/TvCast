package main

import (
	"context"
	"os"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"
)

var (
	mmdevapi      = syscall.NewLazyDLL("Mmdevapi.dll")
	activateAudio = mmdevapi.NewProc("ActivateAudioInterfaceAsync")
	iidUnknown    = syscall.GUID{Data4: [8]byte{0xc0, 0, 0, 0, 0, 0, 0, 0x46}}
	iidAgile      = syscall.GUID{Data1: 0x94ea2b94, Data2: 0xe9cc, Data3: 0x49e0, Data4: [8]byte{0xc0, 0xff, 0xee, 0x64, 0xca, 0x8f, 0x5b, 0x90}}
	iidCompletion = syscall.GUID{Data1: 0x41d949ab, Data2: 0xea49, Data3: 0x466f, Data4: [8]byte{0x87, 0xf6, 0xbb, 0xc3, 0xdd, 0x9d, 0xbf, 0x17}}
	// Windows retains the callback asynchronously. Keep it reachable until COM releases it.
	activations   sync.Map
	callbackTable = [4]uintptr{
		syscall.NewCallback(activationQuery),
		syscall.NewCallback(activationAddRef),
		syscall.NewCallback(activationRelease),
		syscall.NewCallback(activationCompleted),
	}
)

type activationResult struct {
	client *comObject
	err    error
}

type activationHandler struct {
	vtable *[4]uintptr
	refs   atomic.Uint32
	ctx    context.Context
	result chan activationResult
}

type processAudioParams struct {
	activationType uint32
	processID      uint32
	mode           uint32
}

type variantBlob struct {
	valueType uint16
	reserved  [3]uint16
	byteCount uint32
	data      unsafe.Pointer
}

func processAudioClient(ctx context.Context) (*comObject, error) {
	if err := activateAudio.Find(); err != nil {
		return nil, err
	}
	activation, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	handler := &activationHandler{
		vtable: &callbackTable,
		ctx:    activation,
		result: make(chan activationResult),
	}
	handler.refs.Store(1)
	id := uintptr(unsafe.Pointer(handler))
	activations.Store(id, handler)
	defer activationRelease(id)

	device, _ := syscall.UTF16PtrFromString("VAD\\Process_Loopback")
	params := processAudioParams{activationType: 1, processID: uint32(os.Getpid()), mode: 1}
	blob := variantBlob{valueType: 65, byteCount: uint32(unsafe.Sizeof(params)), data: unsafe.Pointer(&params)}
	var operation *comObject
	result, _, _ := activateAudio.Call(uintptr(unsafe.Pointer(device)),
		uintptr(unsafe.Pointer(&iidAudioClient)), uintptr(unsafe.Pointer(&blob)),
		id, uintptr(unsafe.Pointer(&operation)))
	if err := checkHR(result, "Запуск процессного захвата Windows"); err != nil {
		return nil, err
	}
	defer operation.call(2)
	select {
	case completed := <-handler.result:
		return completed.client, completed.err
	case <-activation.Done():
		return nil, activation.Err()
	}
}

func activationQuery(id uintptr, iidPtr *syscall.GUID, output *uintptr) uintptr {
	if iidPtr == nil || output == nil {
		return 0x80004003 // E_POINTER
	}
	iid := *iidPtr
	*output = 0
	if iid != iidUnknown && iid != iidAgile && iid != iidCompletion {
		return 0x80004002 // E_NOINTERFACE
	}
	if activationAddRef(id) == 0 {
		return 0x80004002
	}
	*output = id
	return 0
}

func activationAddRef(id uintptr) uintptr {
	if current, ok := activations.Load(id); ok {
		return uintptr(current.(*activationHandler).refs.Add(1))
	}
	return 0
}

func activationRelease(id uintptr) uintptr {
	if current, ok := activations.Load(id); ok {
		count := current.(*activationHandler).refs.Add(^uint32(0))
		if count == 0 {
			activations.Delete(id)
		}
		return uintptr(count)
	}
	return 0
}

func activationCompleted(id uintptr, operation *comObject) uintptr {
	if operation == nil {
		return 0x80004003
	}
	current, ok := activations.Load(id)
	if !ok {
		return 0
	}
	handler := current.(*activationHandler)
	var status uint32
	var client *comObject
	result := operation.call(3, uintptr(unsafe.Pointer(&status)), uintptr(unsafe.Pointer(&client)))
	err := checkHR(result, "Чтение результата захвата Windows")
	if err == nil {
		err = checkHR(uintptr(status), "Активация звукового потока Windows")
	}
	select {
	case handler.result <- activationResult{client, err}:
	case <-handler.ctx.Done():
		if client != nil {
			client.call(2)
		}
	}
	return 0
}
