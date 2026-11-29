package tsbridge

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/hirochachacha/go-smb2"
)

type smbTargetRequest struct {
	Host         string `json:"host"`
	Port         int    `json:"port"`
	Share        string `json:"share"`
	BasePath     string `json:"basePath"`
	Username     string `json:"username"`
	Password     string `json:"password"`
	Domain       string `json:"domain"`
	Guest        bool   `json:"guest"`
	RelativePath string `json:"relativePath,omitempty"`
	MaxBytes     int    `json:"maxBytes,omitempty"`
	ConnectionID string `json:"connectionId,omitempty"`
	FileName     string `json:"fileName,omitempty"`
}

type smbEntryResponse struct {
	RelativePath        string `json:"relativePath"`
	Name                string `json:"name"`
	IsDirectory         bool   `json:"isDirectory"`
	SizeBytes           int64  `json:"sizeBytes"`
	LastModifiedEpochMs int64  `json:"lastModifiedEpochMs"`
}

type smbShareResponse struct {
	Name    string `json:"name"`
	Comment string `json:"comment"`
}

type smbStreamEntry struct {
	connectionID string
	req          smbTargetRequest
}

func (b *Bridge) withSmbSession(ctx context.Context, req smbTargetRequest, fn func(*smb2.Session) error) error {
	addr := formatHostPort(req.Host, req.Port)
	conn, err := b.DialContext(ctx, "tcp", addr)
	if err != nil {
		return &smbCodedError{failure: "UNREACHABLE", message: err.Error()}
	}
	defer conn.Close()

	dial := func(user, pass, domain string) (*smb2.Session, error) {
		if deadline, ok := ctx.Deadline(); ok {
			_ = conn.SetDeadline(deadline)
		}
		d := &smb2.Dialer{
			Initiator: &smb2.NTLMInitiator{
				User:     user,
				Password: pass,
				Domain:   domain,
			},
		}
		return d.Dial(conn)
	}

	var session *smb2.Session
	if req.Guest && strings.TrimSpace(req.Username) == "" && req.Password == "" {
		session, err = dial("Guest", "", req.Domain)
		if err != nil {
			conn2, dialErr := b.DialContext(ctx, "tcp", addr)
			if dialErr == nil {
				defer conn2.Close()
				if deadline, ok := ctx.Deadline(); ok {
					_ = conn2.SetDeadline(deadline)
				}
				d := &smb2.Dialer{Initiator: &smb2.NTLMInitiator{}}
				if anonSession, anonErr := d.Dial(conn2); anonErr == nil {
					session = anonSession
					err = nil
				}
			}
		}
	} else {
		session, err = dial(req.Username, req.Password, req.Domain)
	}
	_ = conn.SetDeadline(time.Time{})
	if err != nil {
		return mapGoSmbError(err, true)
	}
	defer session.Logoff()
	return fn(session)
}

func (b *Bridge) withMountedShare(ctx context.Context, req smbTargetRequest, fn func(*smb2.Share) error) error {
	return b.withSmbSession(ctx, req, func(session *smb2.Session) error {
		share, err := session.Mount(req.Share)
		if err != nil {
			return mapGoSmbError(err, false)
		}
		defer share.Umount()
		if err := fn(share); err != nil {
			return mapGoSmbError(err, false)
		}
		return nil
	})
}

func resolveShareRelativePath(basePath, relativePath string) string {
	parts := make([]string, 0, 2)
	cleanBase := strings.Trim(strings.ReplaceAll(strings.TrimSpace(basePath), "\\", "/"), "/")
	cleanRel := strings.Trim(strings.ReplaceAll(strings.TrimSpace(relativePath), "\\", "/"), "/")
	if cleanBase != "" {
		parts = append(parts, cleanBase)
	}
	if cleanRel != "" {
		parts = append(parts, cleanRel)
	}
	return strings.Join(parts, "/")
}

func (b *Bridge) handleSmbTest(w http.ResponseWriter, r *http.Request) {
	var req smbTargetRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeSmbError(w, http.StatusBadRequest, &smbCodedError{failure: "FAILED", message: err.Error()})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()
	err := b.withMountedShare(ctx, req, func(share *smb2.Share) error {
		dirPath := resolveShareRelativePath(req.BasePath, "")
		if dirPath == "" {
			dirPath = "."
		}
		_, err := share.ReadDir(dirPath)
		return err
	})
	if err != nil {
		writeSmbError(w, http.StatusBadGateway, err)
		return
	}
	serverName := req.Host
	cleanShare := strings.TrimSpace(req.Share)
	cleanBase := strings.Trim(strings.ReplaceAll(strings.TrimSpace(req.BasePath), "\\", "/"), "/")
	if cleanShare != "" {
		if cleanBase != "" {
			serverName = req.Host + " · " + cleanShare + " / " + cleanBase
		} else {
			serverName = req.Host + " · " + cleanShare
		}
	}
	writeJSON(w, http.StatusOK, map[string]string{"serverName": serverName})
}

func (b *Bridge) handleSmbList(w http.ResponseWriter, r *http.Request) {
	var req smbTargetRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeSmbError(w, http.StatusBadRequest, &smbCodedError{failure: "FAILED", message: err.Error()})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()

	normRel := strings.Trim(strings.ReplaceAll(strings.TrimSpace(req.RelativePath), "\\", "/"), "/")
	fullPath := resolveShareRelativePath(req.BasePath, normRel)
	if fullPath == "" {
		fullPath = "."
	}

	var items []smbEntryResponse
	err := b.withMountedShare(ctx, req, func(share *smb2.Share) error {
		entries, err := share.ReadDir(fullPath)
		if err != nil {
			return err
		}
		items = make([]smbEntryResponse, 0, len(entries))
		for _, info := range entries {
			name := info.Name()
			if name == "." || name == ".." {
				continue
			}
			rel := name
			if normRel != "" {
				rel = normRel + "/" + name
			}
			size := info.Size()
			if info.IsDir() {
				size = 0
			}
			items = append(items, smbEntryResponse{
				RelativePath:        rel,
				Name:                name,
				IsDirectory:         info.IsDir(),
				SizeBytes:           size,
				LastModifiedEpochMs: info.ModTime().UnixMilli(),
			})
		}
		return nil
	})
	if err != nil {
		writeSmbError(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, items)
}

func (b *Bridge) handleSmbReadText(w http.ResponseWriter, r *http.Request) {
	var req smbTargetRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeSmbError(w, http.StatusBadRequest, &smbCodedError{failure: "FAILED", message: err.Error()})
		return
	}
	maxBytes := req.MaxBytes
	if maxBytes <= 0 {
		maxBytes = 256 * 1024
	}
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()

	fullPath := resolveShareRelativePath(req.BasePath, req.RelativePath)
	var content string
	var found bool
	err := b.withMountedShare(ctx, req, func(share *smb2.Share) error {
		f, err := share.Open(fullPath)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				found = false
				return nil
			}
			return err
		}
		defer f.Close()
		data, err := io.ReadAll(io.LimitReader(f, int64(maxBytes)))
		if err != nil {
			return err
		}
		found = true
		content = string(data)
		return nil
	})
	if err != nil {
		writeSmbError(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"found":   found,
		"content": content,
	})
}

func (b *Bridge) handleSmbListShares(w http.ResponseWriter, r *http.Request) {
	var req smbTargetRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeSmbError(w, http.StatusBadRequest, &smbCodedError{failure: "FAILED", message: err.Error()})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()

	listWithReq := func(target smbTargetRequest) ([]smbShareResponse, error) {
		shares := make([]smbShareResponse, 0)
		err := b.withSmbSession(ctx, target, func(session *smb2.Session) error {
			names, err := session.ListSharenames()
			if err != nil {
				return mapGoSmbError(err, false)
			}
			for _, name := range names {
				trimmed := strings.TrimSpace(name)
				if trimmed == "" || strings.HasSuffix(trimmed, "$") {
					continue
				}
				shares = append(shares, smbShareResponse{Name: trimmed})
			}
			return nil
		})
		return shares, err
	}

	shares, err := listWithReq(req)
	if (err != nil || len(shares) == 0) && req.Guest && strings.TrimSpace(req.Username) == "" && req.Password == "" {
		// If guest session failed or saw no shares on IPC$ enumeration, retry anonymous on a fresh connection.
		anonReq := req
		anonReq.Guest = false
		anonReq.Username = ""
		anonReq.Password = ""
		if anonShares, anonErr := listWithReq(anonReq); anonErr == nil && len(anonShares) > 0 {
			shares = anonShares
			err = nil
		}
	}
	if err != nil {
		writeSmbError(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, shares)
}

func (b *Bridge) handleSmbOpenStream(w http.ResponseWriter, r *http.Request) {
	var req smbTargetRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeSmbError(w, http.StatusBadRequest, &smbCodedError{failure: "FAILED", message: err.Error()})
		return
	}
	tokBytes := make([]byte, 24)
	if _, err := rand.Read(tokBytes); err != nil {
		writeSmbError(w, http.StatusInternalServerError, err)
		return
	}
	token := hex.EncodeToString(tokBytes)

	b.streamsMu.Lock()
	b.streams[token] = smbStreamEntry{
		connectionID: req.ConnectionID,
		req:          req,
	}
	b.streamsMu.Unlock()

	fileName := req.FileName
	if fileName == "" {
		fileName = "stream.bin"
	}
	streamURL := fmt.Sprintf("http://127.0.0.1:%d/v1/smb/stream/%s/%s", b.controlPort, token, url.PathEscape(fileName))
	writeJSON(w, http.StatusOK, map[string]string{
		"token": token,
		"url":   streamURL,
	})
}

func (b *Bridge) handleSmbReleaseStream(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Token string `json:"token"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	b.streamsMu.Lock()
	delete(b.streams, req.Token)
	b.streamsMu.Unlock()
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (b *Bridge) handleSmbReleaseConnection(w http.ResponseWriter, r *http.Request) {
	var req struct {
		ConnectionID string `json:"connectionId"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	b.streamsMu.Lock()
	for k, v := range b.streams {
		if v.connectionID == req.ConnectionID {
			delete(b.streams, k)
		}
	}
	b.streamsMu.Unlock()
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (b *Bridge) handleSmbStream(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	trimmed := strings.TrimPrefix(r.URL.Path, "/v1/smb/stream/")
	slash := strings.IndexByte(trimmed, '/')
	if slash <= 0 {
		http.NotFound(w, r)
		return
	}
	token := trimmed[:slash]

	b.streamsMu.RLock()
	entry, ok := b.streams[token]
	b.streamsMu.RUnlock()
	if !ok {
		http.NotFound(w, r)
		return
	}

	fullPath := resolveShareRelativePath(entry.req.BasePath, entry.req.RelativePath)
	ctx := r.Context()
	err := b.withMountedShare(ctx, entry.req, func(share *smb2.Share) error {
		f, err := share.Open(fullPath)
		if err != nil {
			return err
		}
		defer f.Close()
		info, err := f.Stat()
		if err != nil {
			return err
		}
		w.Header().Set("Accept-Ranges", "bytes")
		http.ServeContent(w, r, entry.req.FileName, info.ModTime(), f)
		return nil
	})
	if err != nil && ctx.Err() == nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
	}
}

type smbCodedError struct {
	failure string
	message string
}

func (e *smbCodedError) Error() string { return e.message }

func mapGoSmbError(err error, duringAuth bool) error {
	var coded *smbCodedError
	if errors.As(err, &coded) {
		return coded
	}
	msg := err.Error()
	lower := strings.ToLower(msg)
	switch {
	case strings.Contains(lower, "logon_failure") ||
		strings.Contains(lower, "account_disabled") ||
		strings.Contains(lower, "wrong_password") ||
		strings.Contains(lower, "no_such_user") ||
		(duringAuth && strings.Contains(lower, "access_denied")):
		return &smbCodedError{failure: "AUTH_REQUIRED", message: msg}
	case strings.Contains(lower, "access_denied") || strings.Contains(lower, "sharing_violation"):
		return &smbCodedError{failure: "FORBIDDEN", message: msg}
	case errors.Is(err, os.ErrNotExist) ||
		strings.Contains(lower, "bad_network_name") ||
		strings.Contains(lower, "object_name_not_found") ||
		strings.Contains(lower, "object_path_not_found") ||
		strings.Contains(lower, "no_such_file"):
		return &smbCodedError{failure: "NOT_FOUND", message: msg}
	case strings.Contains(lower, "timeout") ||
		strings.Contains(lower, "refused") ||
		strings.Contains(lower, "unreachable") ||
		strings.Contains(lower, "no such host"):
		return &smbCodedError{failure: "UNREACHABLE", message: msg}
	default:
		return &smbCodedError{failure: "FAILED", message: msg}
	}
}

func writeSmbError(w http.ResponseWriter, status int, err error) {
	failure := "FAILED"
	msg := err.Error()
	var coded *smbCodedError
	if errors.As(err, &coded) {
		failure = coded.failure
		msg = coded.message
	}
	writeJSON(w, status, map[string]string{
		"failure": failure,
		"message": msg,
	})
}
