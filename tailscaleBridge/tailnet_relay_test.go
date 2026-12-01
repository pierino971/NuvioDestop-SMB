package tsbridge

import (
	"bytes"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
)

func TestHandleTailnetHostRegisterAndForwarding(t *testing.T) {
	// Echo TCP server pretending to be the local NuvioTailnetHostServer
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen echo: %v", err)
	}
	defer echoLn.Close()

	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	echoPort := echoLn.Addr().(*net.TCPAddr).Port
	b := &Bridge{token: "secret-token"}

	// Reject wrong token
	reqBad := httptest.NewRequest(http.MethodPost, "/v1/tailnet-host/register", bytes.NewBufferString(`{"libraryPort":`+strconv.Itoa(echoPort)+`}`))
	reqBad.Header.Set("X-Nuvio-Bridge-Token", "wrong")
	recBad := httptest.NewRecorder()
	b.requireAuth(b.handleTailnetHostRegister)(recBad, reqBad)
	if recBad.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", recBad.Code)
	}

	// Accept valid token + register libraryPort & smbTarget
	body := `{"libraryPort":` + strconv.Itoa(echoPort) + `,"smbTarget":"192.168.1.50:445"}`
	reqOk := httptest.NewRequest(http.MethodPost, "/v1/tailnet-host/register", bytes.NewBufferString(body))
	reqOk.Header.Set("X-Nuvio-Bridge-Token", "secret-token")
	recOk := httptest.NewRecorder()
	b.requireAuth(b.handleTailnetHostRegister)(recOk, reqOk)
	if recOk.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", recOk.Code, recOk.Body.String())
	}

	var resp map[string]any
	if err := json.Unmarshal(recOk.Body.Bytes(), &resp); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if resp["ok"] != true {
		t.Fatalf("expected ok=true, got %v", resp)
	}

	b.relayMu.RLock()
	libTarget := b.libraryHostTarget
	smbTarget := b.smbRelayTarget
	b.relayMu.RUnlock()
	if libTarget != "127.0.0.1:"+strconv.Itoa(echoPort) {
		t.Fatalf("unexpected libraryHostTarget: %s", libTarget)
	}
	if smbTarget != "192.168.1.50:445" {
		t.Fatalf("unexpected smbRelayTarget: %s", smbTarget)
	}

	// Verify serveForwardListener pipes traffic to echo server
	frontLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen front: %v", err)
	}
	defer frontLn.Close()

	go b.serveForwardListener(frontLn, nil, func() string {
		b.relayMu.RLock()
		defer b.relayMu.RUnlock()
		return b.libraryHostTarget
	})

	conn, err := net.Dial("tcp", frontLn.Addr().String())
	if err != nil {
		t.Fatalf("dial front: %v", err)
	}
	defer conn.Close()

	payload := []byte("HELLO-TAILNET-RELAY")
	if _, err := conn.Write(payload); err != nil {
		t.Fatalf("write: %v", err)
	}
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.CloseWrite()
	}
	got, err := io.ReadAll(conn)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatalf("expected %q, got %q", payload, got)
	}
}

func TestServeForwardListenerEnforcesPeerAuthorizer(t *testing.T) {
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen echo: %v", err)
	}
	defer echoLn.Close()
	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	frontLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen front: %v", err)
	}
	defer frontLn.Close()

	b := &Bridge{token: "t"}
	allow := false
	go b.serveForwardListener(frontLn, func(remoteAddr string) bool {
		return allow && remoteAddr != ""
	}, func() string {
		return echoLn.Addr().String()
	})

	// Unauthorized connection must be closed without forwarding
	c1, err := net.Dial("tcp", frontLn.Addr().String())
	if err != nil {
		t.Fatalf("dial 1: %v", err)
	}
	_, _ = c1.Write([]byte("ping"))
	got1, _ := io.ReadAll(c1)
	_ = c1.Close()
	if len(got1) != 0 {
		t.Fatalf("expected unauthorized connection to receive 0 bytes, got %q", got1)
	}

	// Authorized connection forwards normally
	allow = true
	c2, err := net.Dial("tcp", frontLn.Addr().String())
	if err != nil {
		t.Fatalf("dial 2: %v", err)
	}
	defer c2.Close()
	_, _ = c2.Write([]byte("pong"))
	if tcp, ok := c2.(*net.TCPConn); ok {
		_ = tcp.CloseWrite()
	}
	got2, err := io.ReadAll(c2)
	if err != nil {
		t.Fatalf("read 2: %v", err)
	}
	if string(got2) != "pong" {
		t.Fatalf("expected pong, got %q", got2)
	}
}

func TestIsTailscaleTargetSupportsAdvertisedSubnetRoutesAndLogRingBuffer(t *testing.T) {
	b := &Bridge{state: "stopped", peers: []PeerInfo{}}
	peers := []PeerInfo{
		{
			HostName:    "nas-router",
			DNSName:     "nas-router.tail123.ts.net",
			TailscaleIP: "100.70.1.2",
			Online:      true,
			Routes:      []string{"192.168.10.0/24", "fd00:10::/64"},
		},
	}

	if !b.isTailscaleTarget("192.168.10.42", peers) {
		t.Fatalf("expected advertised IPv4 subnet route target to match")
	}
	if !b.isTailscaleTarget("fd00:10::5", peers) {
		t.Fatalf("expected advertised IPv6 subnet route target to match")
	}
	if b.isTailscaleTarget("192.168.11.42", peers) {
		t.Fatalf("did not expect unrelated LAN IP to match")
	}

	for i := 0; i < maxRecentLogs+15; i++ {
		b.appendLog("line %d", i)
	}
	snap := b.Snapshot()
	if len(snap.RecentLogs) != maxRecentLogs {
		t.Fatalf("expected %d buffered log lines, got %d", maxRecentLogs, len(snap.RecentLogs))
	}
}
