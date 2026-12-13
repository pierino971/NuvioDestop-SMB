package tsbridge

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"runtime/debug"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

type PeerInfo struct {
	HostName    string   `json:"hostName"`
	DNSName     string   `json:"dnsName"`
	TailscaleIP string   `json:"tailscaleIp"`
	Online      bool     `json:"online"`
	OS          string   `json:"os"`
	Routes      []string `json:"routes,omitempty"`
}

type StatusSnapshot struct {
	State       string     `json:"state"`
	AuthURL     string     `json:"authUrl,omitempty"`
	SelfIP      string     `json:"selfIp,omitempty"`
	Hostname    string     `json:"hostname,omitempty"`
	TailnetName string     `json:"tailnetName,omitempty"`
	SocksPort   int        `json:"socksPort"`
	Peers       []PeerInfo `json:"peers"`
	Error       string     `json:"error,omitempty"`
	RecentLogs  []string   `json:"recentLogs,omitempty"`
}

const maxRecentLogs = 120

type Bridge struct {
	token           string
	defaultStateDir string
	controlListener net.Listener
	socksListener   net.Listener
	controlPort     int
	socksPort       int
	httpServer      *http.Server

	mu          sync.RWMutex
	tsServer    *tsnet.Server
	watchCancel context.CancelFunc
	stateDir    string
	hostname    string
	state       string
	authURL     string
	selfIP      string
	tailnetName string
	lastError   string
	peers       []PeerInfo
	closed      bool

	logMu      sync.Mutex
	recentLogs []string

	streamsMu sync.RWMutex
	streams   map[string]smbStreamEntry

	listenerOpMu      sync.Mutex
	relayMu           sync.RWMutex
	listenerSrv       *tsnet.Server
	libraryListener   net.Listener
	smbListener       net.Listener
	libraryHostTarget string
	smbRelayTarget    string
}

func (b *Bridge) appendLog(format string, args ...any) {
	msg := strings.TrimSpace(fmt.Sprintf(format, args...))
	if msg == "" {
		return
	}
	entry := time.Now().Format("15:04:05") + " " + msg
	b.logMu.Lock()
	b.recentLogs = append(b.recentLogs, entry)
	if len(b.recentLogs) > maxRecentLogs {
		trim := len(b.recentLogs) - maxRecentLogs
		copy(b.recentLogs, b.recentLogs[trim:])
		b.recentLogs = b.recentLogs[:maxRecentLogs]
	}
	b.logMu.Unlock()
}

func (b *Bridge) snapshotLogs() []string {
	b.logMu.Lock()
	defer b.logMu.Unlock()
	if len(b.recentLogs) == 0 {
		return nil
	}
	out := make([]string, len(b.recentLogs))
	copy(out, b.recentLogs)
	return out
}

func ensureWritableEnvDirs(baseDir string) {
	root := strings.TrimSpace(baseDir)
	if root == "" {
		root = filepath.Join(os.TempDir(), "nuvio-tailscale")
	}
	_ = os.MkdirAll(root, 0o700)

	subdirs := []struct {
		env  string
		name string
	}{
		{"TS_LOGS_DIR", "logs"},
		{"HOME", "home"},
		{"XDG_CACHE_HOME", "cache"},
		{"XDG_CONFIG_HOME", "config"},
		{"TMPDIR", "tmp"},
	}
	for _, entry := range subdirs {
		dir := filepath.Join(root, entry.name)
		_ = os.MkdirAll(dir, 0o700)
		current := strings.TrimSpace(os.Getenv(entry.env))
		if current == "" || !isWritableDir(current) {
			_ = os.Setenv(entry.env, dir)
		}
	}
}

func isWritableDir(path string) bool {
	info, err := os.Stat(path)
	if err != nil || !info.IsDir() {
		return false
	}
	f, err := os.CreateTemp(path, ".nuvio-probe-*")
	if err != nil {
		return false
	}
	name := f.Name()
	_ = f.Close()
	_ = os.Remove(name)
	return true
}

type bridgeLogWriter struct {
	b *Bridge
}

func (w *bridgeLogWriter) Write(p []byte) (int, error) {
	if w != nil && w.b != nil {
		w.b.appendLog("http: %s", string(p))
	}
	return len(p), nil
}

func StartBridge(defaultStateDir string) (*Bridge, error) {
	ensureWritableEnvDirs(defaultStateDir)
	tokenBytes := make([]byte, 32)
	if _, err := rand.Read(tokenBytes); err != nil {
		return nil, fmt.Errorf("generate bridge token: %w", err)
	}
	controlLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("bind control listener: %w", err)
	}
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		_ = controlLn.Close()
		return nil, fmt.Errorf("bind socks listener: %w", err)
	}

	b := &Bridge{
		token:           hex.EncodeToString(tokenBytes),
		defaultStateDir: strings.TrimSpace(defaultStateDir),
		controlListener: controlLn,
		socksListener:   socksLn,
		controlPort:     controlLn.Addr().(*net.TCPAddr).Port,
		socksPort:       socksLn.Addr().(*net.TCPAddr).Port,
		state:           "stopped",
		peers:           []PeerInfo{},
		streams:         make(map[string]smbStreamEntry),
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/v1/status", b.requireAuth(b.handleStatus))
	mux.HandleFunc("/v1/start", b.requireAuth(b.handleStart))
	mux.HandleFunc("/v1/stop", b.requireAuth(b.handleStop))
	mux.HandleFunc("/v1/logout", b.requireAuth(b.handleLogout))
	mux.HandleFunc("/v1/smb/test", b.requireAuth(b.handleSmbTest))
	mux.HandleFunc("/v1/smb/list", b.requireAuth(b.handleSmbList))
	mux.HandleFunc("/v1/smb/read-text", b.requireAuth(b.handleSmbReadText))
	mux.HandleFunc("/v1/smb/list-shares", b.requireAuth(b.handleSmbListShares))
	mux.HandleFunc("/v1/smb/open-stream", b.requireAuth(b.handleSmbOpenStream))
	mux.HandleFunc("/v1/smb/release-stream", b.requireAuth(b.handleSmbReleaseStream))
	mux.HandleFunc("/v1/smb/release-connection", b.requireAuth(b.handleSmbReleaseConnection))
	mux.HandleFunc("/v1/smb/stream/", b.handleSmbStream)
	mux.HandleFunc("/v1/tailnet-host/register", b.requireAuth(b.handleTailnetHostRegister))
	mux.HandleFunc("/v1/mariadb/test", b.requireAuth(b.handleMariaDbTest))
	mux.HandleFunc("/v1/mariadb/pull", b.requireAuth(b.handleMariaDbPull))
	mux.HandleFunc("/v1/mariadb/push", b.requireAuth(b.handleMariaDbPush))

	b.httpServer = &http.Server{
		Handler:           b.withRecovery(mux),
		ReadHeaderTimeout: 15 * time.Second,
		ErrorLog:          log.New(&bridgeLogWriter{b: b}, "", 0),
	}

	go func() {
		_ = b.httpServer.Serve(controlLn)
	}()
	go b.serveSocks5()

	return b, nil
}

func (b *Bridge) ControlPort() int { return b.controlPort }
func (b *Bridge) SocksPort() int   { return b.socksPort }
func (b *Bridge) Token() string    { return b.token }

func (b *Bridge) Close() error {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return nil
	}
	b.closed = true
	b.mu.Unlock()

	_ = b.StopTailscale()
	if b.httpServer != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = b.httpServer.Shutdown(ctx)
		cancel()
	}
	_ = b.controlListener.Close()
	_ = b.socksListener.Close()
	return nil
}

func (b *Bridge) StartTailscale(stateDir, hostname string) error {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return errors.New("bridge is closed")
	}
	if b.tsServer != nil {
		b.mu.Unlock()
		return nil
	}

	resolvedDir := strings.TrimSpace(stateDir)
	if resolvedDir == "" {
		resolvedDir = b.defaultStateDir
	}
	if resolvedDir == "" {
		if cfg, err := os.UserConfigDir(); err == nil && cfg != "" {
			resolvedDir = filepath.Join(cfg, "nuvio", "tailscale")
		} else {
			resolvedDir = filepath.Join(os.TempDir(), "nuvio-tailscale")
		}
	}
	_ = os.MkdirAll(resolvedDir, 0o700)
	ensureWritableEnvDirs(resolvedDir)

	resolvedHost := sanitizeHostname(hostname)
	srv := &tsnet.Server{
		Hostname: resolvedHost,
		Dir:      resolvedDir,
		Logf:     b.appendLog,
	}

	ctx, cancel := context.WithCancel(context.Background())
	b.tsServer = srv
	b.watchCancel = cancel
	b.stateDir = resolvedDir
	b.hostname = resolvedHost
	b.state = "starting"
	b.authURL = ""
	b.lastError = ""
	b.mu.Unlock()

	startErr := b.startServerSafely(srv)
	if startErr != nil {
		cancel()
		_ = srv.Close()
		b.mu.Lock()
		if b.tsServer == srv {
			b.tsServer = nil
			b.watchCancel = nil
			b.state = "error"
			b.lastError = startErr.Error()
		}
		b.mu.Unlock()
		return startErr
	}

	go b.monitorTailscale(ctx, srv)
	return nil
}

func (b *Bridge) startServerSafely(srv *tsnet.Server) (err error) {
	defer func() {
		if r := recover(); r != nil {
			stack := string(debug.Stack())
			err = fmt.Errorf("tailscale panic: %v", r)
			b.appendLog("tailscale start panic: %v\n%s", r, stack)
		}
	}()
	return srv.Start()
}

func (b *Bridge) StopTailscale() error {
	b.mu.Lock()
	cancel := b.watchCancel
	srv := b.tsServer
	b.watchCancel = nil
	b.tsServer = nil
	b.state = "stopped"
	b.authURL = ""
	b.selfIP = ""
	b.tailnetName = ""
	b.lastError = ""
	b.peers = []PeerInfo{}
	b.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	b.stopTailnetListeners()
	if srv != nil {
		return srv.Close()
	}
	return nil
}

func (b *Bridge) LogoutTailscale(ctx context.Context) error {
	b.mu.RLock()
	srv := b.tsServer
	dir := b.stateDir
	if dir == "" {
		dir = b.defaultStateDir
	}
	b.mu.RUnlock()

	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			_ = lc.Logout(ctx)
		}
	}
	_ = b.StopTailscale()
	if dir != "" {
		_ = os.RemoveAll(dir)
		_ = os.MkdirAll(dir, 0o700)
	}
	return nil
}

func (b *Bridge) monitorTailscale(ctx context.Context, srv *tsnet.Server) {
	lc, err := srv.LocalClient()
	if err != nil {
		b.mu.Lock()
		if b.tsServer == srv {
			b.state = "error"
			b.lastError = err.Error()
		}
		b.mu.Unlock()
		return
	}

	// Accept subnet routes advertised by peers on the same tailnet across all platforms
	// (tsnet defaults RouteAll=false on macOS and Linux, which blocks reaching remote LAN IPs
	// such as 192.168.x.y via a Tailscale subnet router). Retry once connected in case
	// preferences were not persisted prior to initial login.
	var routeAllApplied atomic.Bool
	applyRouteAll := func() {
		prefsCtx, prefsCancel := context.WithTimeout(ctx, 4*time.Second)
		defer prefsCancel()
		if _, err := lc.EditPrefs(prefsCtx, &ipn.MaskedPrefs{
			Prefs:       ipn.Prefs{RouteAll: true},
			RouteAllSet: true,
		}); err == nil {
			routeAllApplied.Store(true)
		}
	}
	applyRouteAll()

	refresh := func() {
		statusCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
		defer cancel()
		st, err := lc.Status(statusCtx)
		if err != nil {
			if ctx.Err() == nil {
				b.mu.Lock()
				if b.tsServer == srv {
					b.lastError = err.Error()
				}
				b.mu.Unlock()
			}
			return
		}

		mappedState := "starting"
		switch st.BackendState {
		case "Running":
			mappedState = "connected"
			if !routeAllApplied.Load() {
				applyRouteAll()
			}
			go b.ensureTailnetListeners(srv)
		case "NeedsLogin", "NeedsMachineAuth":
			mappedState = "needs_login"
			routeAllApplied.Store(false)
			b.stopTailnetListeners()
		case "Stopped", "NoState":
			mappedState = "stopped"
			routeAllApplied.Store(false)
			b.stopTailnetListeners()
		}

		var selfIP string
		if len(st.TailscaleIPs) > 0 {
			selfIP = st.TailscaleIPs[0].String()
		} else if st.Self != nil && len(st.Self.TailscaleIPs) > 0 {
			selfIP = st.Self.TailscaleIPs[0].String()
		}

		var tailnetName string
		if st.CurrentTailnet != nil {
			tailnetName = st.CurrentTailnet.Name
		}

		peers := make([]PeerInfo, 0, len(st.Peer))
		for _, p := range st.Peer {
			if p == nil || len(p.TailscaleIPs) == 0 {
				continue
			}
			var ip string
			for _, candidate := range p.TailscaleIPs {
				if candidate.Is4() {
					ip = candidate.String()
					break
				}
			}
			if ip == "" {
				ip = p.TailscaleIPs[0].String()
			}
			var routes []string
			if p.PrimaryRoutes != nil && p.PrimaryRoutes.Len() > 0 {
				routes = make([]string, 0, p.PrimaryRoutes.Len())
				for i := 0; i < p.PrimaryRoutes.Len(); i++ {
					pfx := p.PrimaryRoutes.At(i)
					if pfx.IsValid() && pfx.Bits() > 0 {
						routes = append(routes, pfx.String())
					}
				}
			}
			peers = append(peers, PeerInfo{
				HostName:    p.HostName,
				DNSName:     strings.TrimSuffix(p.DNSName, "."),
				TailscaleIP: ip,
				Online:      p.Online,
				OS:          p.OS,
				Routes:      routes,
			})
		}
		sort.Slice(peers, func(i, j int) bool {
			if peers[i].Online != peers[j].Online {
				return peers[i].Online
			}
			return strings.ToLower(peers[i].HostName) < strings.ToLower(peers[j].HostName)
		})

		b.mu.Lock()
		if b.tsServer == srv {
			b.state = mappedState
			if st.AuthURL != "" {
				b.authURL = st.AuthURL
			} else if mappedState == "connected" {
				b.authURL = ""
			}
			b.selfIP = selfIP
			b.tailnetName = tailnetName
			b.peers = peers
			if mappedState == "connected" {
				b.lastError = ""
			}
		}
		b.mu.Unlock()
	}

	refresh()

	go func() {
		watcher, err := lc.WatchIPNBus(ctx, 0)
		if err != nil {
			return
		}
		defer watcher.Close()
		for {
			n, err := watcher.Next()
			if err != nil {
				return
			}
			if n.BrowseToURL != nil && *n.BrowseToURL != "" {
				b.mu.Lock()
				if b.tsServer == srv {
					b.authURL = *n.BrowseToURL
					if b.state != "connected" {
						b.state = "needs_login"
					}
				}
				b.mu.Unlock()
			}
			if n.ErrMessage != nil && *n.ErrMessage != "" {
				b.mu.Lock()
				if b.tsServer == srv {
					b.lastError = *n.ErrMessage
				}
				b.mu.Unlock()
			}
			refresh()
		}
	}()

	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			refresh()
		}
	}
}

func (b *Bridge) Snapshot() StatusSnapshot {
	b.mu.RLock()
	peersCopy := make([]PeerInfo, len(b.peers))
	copy(peersCopy, b.peers)
	snap := StatusSnapshot{
		State:       b.state,
		AuthURL:     b.authURL,
		SelfIP:      b.selfIP,
		Hostname:    b.hostname,
		TailnetName: b.tailnetName,
		SocksPort:   b.socksPort,
		Peers:       peersCopy,
		Error:       b.lastError,
	}
	b.mu.RUnlock()
	snap.RecentLogs = b.snapshotLogs()
	return snap
}

func (b *Bridge) DialTailscaleOnly(ctx context.Context, network, address string) (net.Conn, error) {
	b.mu.RLock()
	srv := b.tsServer
	b.mu.RUnlock()
	if srv == nil {
		return nil, errors.New("tailscale is not started")
	}
	return srv.Dial(ctx, network, address)
}

func (b *Bridge) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		host = address
	}

	b.mu.RLock()
	srv := b.tsServer
	connected := b.state == "connected"
	peers := b.peers
	b.mu.RUnlock()

	if srv != nil && b.isTailscaleTarget(host, peers) {
		return srv.Dial(ctx, network, address)
	}

	directDialer := &net.Dialer{Timeout: 10 * time.Second}
	conn, directErr := directDialer.DialContext(ctx, network, address)
	if directErr == nil {
		return conn, nil
	}
	if srv != nil && connected {
		if tsConn, tsErr := srv.Dial(ctx, network, address); tsErr == nil {
			return tsConn, nil
		}
	}
	return nil, directErr
}

func (b *Bridge) isTailscaleTarget(host string, peers []PeerInfo) bool {
	trimmed := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	if trimmed == "" {
		return false
	}
	if strings.HasSuffix(trimmed, ".ts.net") {
		return true
	}
	parsedAddr, addrErr := netip.ParseAddr(trimmed)
	if addrErr == nil {
		tsV4Range := netip.MustParsePrefix("100.64.0.0/10")
		tsV6Range := netip.MustParsePrefix("fd7a:115c:a1e0::/48")
		if tsV4Range.Contains(parsedAddr) || tsV6Range.Contains(parsedAddr) {
			return true
		}
	}
	for _, p := range peers {
		if strings.EqualFold(p.TailscaleIP, trimmed) ||
			strings.EqualFold(p.HostName, trimmed) ||
			strings.EqualFold(strings.TrimSuffix(p.DNSName, "."), trimmed) {
			return true
		}
		if addrErr == nil {
			for _, route := range p.Routes {
				if pfx, err := netip.ParsePrefix(strings.TrimSpace(route)); err == nil && pfx.Bits() > 0 && pfx.Contains(parsedAddr) {
					return true
				}
			}
		}
	}
	return false
}

func (b *Bridge) withRecovery(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if rec := recover(); rec != nil {
				stack := string(debug.Stack())
				b.appendLog("http panic on %s %s: %v\n%s", r.Method, r.URL.Path, rec, stack)
				writeJSON(w, http.StatusInternalServerError, map[string]string{
					"error": fmt.Sprintf("bridge panic: %v", rec),
				})
			}
		}()
		next.ServeHTTP(w, r)
	})
}

func (b *Bridge) requireAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		provided := r.Header.Get("X-Nuvio-Bridge-Token")
		if len(provided) != len(b.token) ||
			subtle.ConstantTimeCompare([]byte(provided), []byte(b.token)) != 1 {
			writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "unauthorized"})
			return
		}
		next(w, r)
	}
}

func (b *Bridge) handleStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	writeJSON(w, http.StatusOK, b.Snapshot())
}

type startRequest struct {
	StateDir string `json:"stateDir"`
	Hostname string `json:"hostname"`
}

func (b *Bridge) handleStart(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req startRequest
	_ = json.NewDecoder(r.Body).Decode(&req)
	if err := b.StartTailscale(req.StateDir, req.Hostname); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, b.Snapshot())
}

func (b *Bridge) handleStop(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	_ = b.StopTailscale()
	writeJSON(w, http.StatusOK, b.Snapshot())
}

func (b *Bridge) handleLogout(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	_ = b.LogoutTailscale(r.Context())
	writeJSON(w, http.StatusOK, b.Snapshot())
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func sanitizeHostname(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		if sys, err := os.Hostname(); err == nil && sys != "" {
			trimmed = "nuvio-" + sys
		} else {
			trimmed = "nuvio-device"
		}
	}
	var out strings.Builder
	for _, r := range strings.ToLower(trimmed) {
		switch {
		case (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-':
			out.WriteRune(r)
		case r == ' ' || r == '_' || r == '.':
			out.WriteRune('-')
		}
	}
	cleaned := strings.Trim(out.String(), "-")
	if cleaned == "" {
		return "nuvio-device"
	}
	if len(cleaned) > 63 {
		cleaned = strings.TrimRight(cleaned[:63], "-")
	}
	return cleaned
}

func formatHostPort(host string, port int) string {
	if port <= 0 {
		port = 445
	}
	return net.JoinHostPort(host, strconv.Itoa(port))
}
