package tsbridge

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBuildMariaDbDsnEscapesAndSelectsDialer(t *testing.T) {
	cfg := MariaDbConfig{
		Host:           "db.tailnet.ts.net",
		Port:           3307,
		Database:       "nuvio_sync",
		Username:       "nuvio",
		Password:       "p@ss:/w?ord#1",
		TlsMode:        "required",
		UseTailscale:   true,
		TimeoutSeconds: 12,
	}
	dsn := buildMariaDbDSN(cfg, "nuvio-ts-abc")
	if !strings.Contains(dsn, "nuvio-ts-abc(db.tailnet.ts.net:3307)") {
		t.Fatalf("expected Tailscale dial network in DSN, got %q", dsn)
	}
	if !strings.Contains(dsn, "tls=true") {
		t.Fatalf("expected tls=true in DSN, got %q", dsn)
	}
	if !strings.Contains(dsn, "/nuvio_sync?") {
		t.Fatalf("expected database name in DSN, got %q", dsn)
	}

	directCfg := cfg
	directCfg.UseTailscale = false
	directCfg.TlsMode = "disabled"
	directDsn := buildMariaDbDSN(directCfg, "nuvio-ts-abc")
	if !strings.Contains(directDsn, "nuvio-direct(db.tailnet.ts.net:3307)") {
		t.Fatalf("expected nuvio-direct dial network in DSN, got %q", directDsn)
	}
	if !strings.Contains(directDsn, "tls=false") {
		t.Fatalf("expected tls=false in DSN, got %q", directDsn)
	}
}

func TestMariaDbSchemaStatementsAreNamespacedAndValid(t *testing.T) {
	stmts := mariaDbSchemaStatements()
	if len(stmts) != len(mariaDbCategories)+1 {
		t.Fatalf("expected %d schema statements, got %d", len(mariaDbCategories)+1, len(stmts))
	}
	for _, stmt := range stmts {
		if !strings.Contains(stmt, "CREATE TABLE IF NOT EXISTS nuvio_") {
			t.Fatalf("expected nuvio_ table prefix in statement: %s", stmt)
		}
		if !strings.Contains(stmt, "CHARSET=utf8mb4") {
			t.Fatalf("expected utf8mb4 charset in statement: %s", stmt)
		}
	}
}

func TestHandleMariaDbTestRejectsMissingHostGracefully(t *testing.T) {
	b := &Bridge{token: "0123456789abcdef0123456789abcdef"}
	body, _ := json.Marshal(MariaDbConfig{
		Host:     "",
		Database: "nuvio",
		Username: "user",
	})
	req := httptest.NewRequest(http.MethodPost, "/v1/mariadb/test", bytes.NewReader(body))
	rec := httptest.NewRecorder()

	b.handleMariaDbTest(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected HTTP 200 diagnostic JSON, got %d", rec.Code)
	}
	var resp MariaDbTestResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("invalid JSON response: %v", err)
	}
	if resp.Ok {
		t.Fatalf("expected Ok=false for empty host")
	}
	if !strings.Contains(resp.Error, "host is required") {
		t.Fatalf("expected host required error, got %q", resp.Error)
	}
}
