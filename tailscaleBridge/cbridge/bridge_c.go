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

func startBridgeGo(stateDir string) (string, error) {
	cBridgeMu.Lock()
	defer cBridgeMu.Unlock()

	if cBridge == nil {
		bridge, err := tsbridge.StartBridge(stateDir)
		if err != nil {
			return "", err
		}
		cBridge = bridge
	}
	return fmt.Sprintf("%d|%d|%s", cBridge.ControlPort(), cBridge.SocksPort(), cBridge.Token()), nil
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
	result, err := startBridgeGo(dir)
	if err != nil {
		return C.CString("ERR|" + err.Error())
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
