package main

import (
	"bufio"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"syscall"

	tsbridge "github.com/pierino971/NuvioDestop-SMB/tailscaleBridge"
)

type launchInfo struct {
	ControlPort int    `json:"controlPort"`
	SocksPort   int    `json:"socksPort"`
	Token       string `json:"token"`
}

func main() {
	stateDir := flag.String("state-dir", "", "Tailscale state directory")
	flag.Parse()

	bridge, err := tsbridge.StartBridge(*stateDir)
	if err != nil {
		fmt.Fprintf(os.Stderr, "nuvio-tsbridge: %v\n", err)
		os.Exit(1)
	}
	defer bridge.Close()

	payload, err := json.Marshal(launchInfo{
		ControlPort: bridge.ControlPort(),
		SocksPort:   bridge.SocksPort(),
		Token:       bridge.Token(),
	})
	if err != nil {
		fmt.Fprintf(os.Stderr, "nuvio-tsbridge: %v\n", err)
		os.Exit(1)
	}
	fmt.Println(string(payload))

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)

	stdinDone := make(chan struct{})
	go func() {
		reader := bufio.NewReader(os.Stdin)
		buf := make([]byte, 256)
		for {
			if _, readErr := reader.Read(buf); readErr != nil {
				close(stdinDone)
				return
			}
		}
	}()

	select {
	case <-stdinDone:
	case <-sigCh:
	}
}
