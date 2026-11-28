package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"fmt"
	"sync"
	"unsafe"

	tsbridge "github.com/pierino971/NuvioDestop-SMB/tailscaleBridge"
)

var (
	cBridgeMu sync.Mutex
	cBridge   *tsbridge.Bridge
)

func main() {}

func startBridgeGo(stateDir string) (string, bool) {
	cBridgeMu.Lock()
	defer cBridgeMu.Unlock()

	if cBridge == nil {
		bridge, err := tsbridge.StartBridge(stateDir)
		if err != nil {
			return "", false
		}
		cBridge = bridge
	}
	return fmt.Sprintf("%d|%d|%s", cBridge.ControlPort(), cBridge.SocksPort(), cBridge.Token()), true
}

func stopBridgeGo() {
	cBridgeMu.Lock()
	bridge := cBridge
	cBridge = nil
	cBridgeMu.Unlock()
	if bridge != nil {
		_ = bridge.Close()
	}
}

//export nuvio_tsbridge_start
func nuvio_tsbridge_start(stateDir *C.char) *C.char {
	dir := ""
	if stateDir != nil {
		dir = C.GoString(stateDir)
	}
	result, ok := startBridgeGo(dir)
	if !ok {
		return nil
	}
	return C.CString(result)
}

//export nuvio_tsbridge_stop
func nuvio_tsbridge_stop() {
	stopBridgeGo()
}

//export nuvio_tsbridge_free_string
func nuvio_tsbridge_free_string(str *C.char) {
	if str != nil {
		C.free(unsafe.Pointer(str))
	}
}
