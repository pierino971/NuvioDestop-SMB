package tsbridge

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

const (
	DefaultTailnetServicePort = 7842
	DefaultTailnetSmbPort     = 445
)

type tailnetHostRegisterRequest struct {
	LibraryPort int    `json:"libraryPort"`
	SmbTarget   string `json:"smbTarget,omitempty"`
}

func (b *Bridge) handleTailnetHostRegister(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req tailnetHostRegisterRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	if req.LibraryPort < 0 || req.LibraryPort > 65535 {
		http.Error(w, "invalid libraryPort", http.StatusBadRequest)
		return
	}

	b.relayMu.Lock()
	if req.LibraryPort > 0 {
		b.libraryHostTarget = net.JoinHostPort("127.0.0.1", strconv.Itoa(req.LibraryPort))
	} else {
		b.libraryHostTarget = ""
	}
	trimmedSmb := strings.TrimSpace(req.SmbTarget)
	if trimmedSmb != "" {
		b.smbRelayTarget = trimmedSmb
	} else if b.smbRelayTarget == "" {
		b.smbRelayTarget = "127.0.0.1:445"
	}
	srv := b.tsServerSnapshot()
	b.relayMu.Unlock()

	if srv != nil {
		b.mu.RLock()
		isConnected := b.state == "connected"
		b.mu.RUnlock()
		if isConnected {
			go b.ensureTailnetListeners(srv)
		}
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":                true,
		"libraryServicePort": DefaultTailnetServicePort,
		"smbRelayPort":      DefaultTailnetSmbPort,
	})
}

func (b *Bridge) tsServerSnapshot() *tsnet.Server {
	b.mu.RLock()
	defer b.mu.RUnlock()
	return b.tsServer
}

func (b *Bridge) ensureTailnetListeners(srv *tsnet.Server) {
	if srv == nil {
		return
	}
	b.listenerOpMu.Lock()
	defer b.listenerOpMu.Unlock()

	b.relayMu.Lock()
	if b.listenerSrv == srv && b.libraryListener != nil {
		b.relayMu.Unlock()
		return
	}
	b.closeListenersLocked()
	b.listenerSrv = srv
	b.relayMu.Unlock()

	auth := b.tailnetPeerAuthorizer(srv)
	libLn, err := srv.Listen("tcp", ":"+strconv.Itoa(DefaultTailnetServicePort))
	if err != nil {
		b.appendLog("tailnet host listen :%d failed: %v", DefaultTailnetServicePort, err)
	} else {
		b.relayMu.Lock()
		if b.listenerSrv == srv {
			b.libraryListener = libLn
			b.relayMu.Unlock()
			go b.serveForwardListener(libLn, auth, func() string {
				b.relayMu.RLock()
				defer b.relayMu.RUnlock()
				return b.libraryHostTarget
			})
		} else {
			b.relayMu.Unlock()
			_ = libLn.Close()
		}
	}

	smbLn, smbErr := srv.Listen("tcp", ":"+strconv.Itoa(DefaultTailnetSmbPort))
	if smbErr != nil {
		b.appendLog("tailnet smb relay listen :%d failed: %v", DefaultTailnetSmbPort, smbErr)
	} else {
		b.relayMu.Lock()
		if b.listenerSrv == srv {
			b.smbListener = smbLn
			if b.smbRelayTarget == "" {
				b.smbRelayTarget = "127.0.0.1:445"
			}
			b.relayMu.Unlock()
			go b.serveForwardListener(smbLn, auth, func() string {
				b.relayMu.RLock()
				defer b.relayMu.RUnlock()
				if b.smbRelayTarget != "" {
					return b.smbRelayTarget
				}
				return "127.0.0.1:445"
			})
		} else {
			b.relayMu.Unlock()
			_ = smbLn.Close()
		}
	}
}

func (b *Bridge) tailnetPeerAuthorizer(srv *tsnet.Server) func(remoteAddr string) bool {
	if srv == nil {
		return nil
	}
	lc, err := srv.LocalClient()
	if err != nil || lc == nil {
		return func(string) bool { return false }
	}
	return func(remoteAddr string) bool {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		who, err := lc.WhoIs(ctx, remoteAddr)
		if err != nil || who == nil || who.Node == nil {
			b.appendLog("tailnet relay rejected unverified peer %s: %v", remoteAddr, err)
			return false
		}
		if who.Node.Sharer != 0 {
			b.appendLog("tailnet relay rejected externally shared node %s (%s)", who.Node.Name, remoteAddr)
			return false
		}
		return true
	}
}

func (b *Bridge) stopTailnetListeners() {
	b.listenerOpMu.Lock()
	defer b.listenerOpMu.Unlock()

	b.relayMu.Lock()
	b.closeListenersLocked()
	b.listenerSrv = nil
	b.relayMu.Unlock()
}

func (b *Bridge) closeListenersLocked() {
	if b.libraryListener != nil {
		_ = b.libraryListener.Close()
		b.libraryListener = nil
	}
	if b.smbListener != nil {
		_ = b.smbListener.Close()
		b.smbListener = nil
	}
}

func (b *Bridge) serveForwardListener(
	ln net.Listener,
	peerAuthorizer func(remoteAddr string) bool,
	targetProvider func() string,
) {
	for {
		client, err := ln.Accept()
		if err != nil {
			return
		}
		if peerAuthorizer != nil {
			remoteAddr := ""
			if addr := client.RemoteAddr(); addr != nil {
				remoteAddr = addr.String()
			}
			if !peerAuthorizer(remoteAddr) {
				_ = client.Close()
				continue
			}
		}
		target := targetProvider()
		if target == "" {
			_ = client.Close()
			continue
		}
		go proxyBidirectional(client, target)
	}
}

func proxyBidirectional(client net.Conn, target string) {
	defer client.Close()
	dialer := net.Dialer{Timeout: 8 * time.Second}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	upstream, err := dialer.DialContext(ctx, "tcp", target)
	cancel()
	if err != nil {
		return
	}
	defer upstream.Close()

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		_, _ = io.Copy(upstream, client)
		if tcp, ok := upstream.(interface{ CloseWrite() error }); ok {
			_ = tcp.CloseWrite()
		}
	}()
	go func() {
		defer wg.Done()
		_, _ = io.Copy(client, upstream)
		if tcp, ok := client.(interface{ CloseWrite() error }); ok {
			_ = tcp.CloseWrite()
		}
	}()
	wg.Wait()
}
