package tsbridge

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/go-sql-driver/mysql"
)

var (
	registerDirectDialOnce sync.Once
	registeredBridgeDials  sync.Map // dialNetName -> *Bridge
)

// MariaDbConfig holds connection parameters passed from Kotlin for testing,
// pulling, or pushing Nuvio cloud-sync replacement state to MariaDB/MySQL.
type MariaDbConfig struct {
	Host           string `json:"host"`
	Port           int    `json:"port"`
	Database       string `json:"database"`
	Username       string `json:"username"`
	Password       string `json:"password"`
	TlsMode        string `json:"tlsMode,omitempty"`
	UseTailscale   bool   `json:"useTailscale,omitempty"`
	TimeoutSeconds int    `json:"timeoutSeconds,omitempty"`
}

// MariaDbEntityDto represents one synchronized record in a namespaced nuvio_* table.
type MariaDbEntityDto struct {
	Category    string `json:"category"`
	ProfileID   int    `json:"profileId"`
	ItemKey     string `json:"itemKey"`
	PayloadJSON string `json:"payloadJson"`
	UpdatedAt   int64  `json:"updatedAt"`
	Deleted     bool   `json:"deleted"`
}

type MariaDbTestResponse struct {
	Ok            bool   `json:"ok"`
	ServerVersion string `json:"serverVersion,omitempty"`
	Database      string `json:"database,omitempty"`
	TablesReady   bool   `json:"tablesReady"`
	Error         string `json:"error,omitempty"`
}

type MariaDbPullRequest struct {
	Config       MariaDbConfig `json:"config"`
	ProfileID    *int          `json:"profileId,omitempty"`
	Categories   []string      `json:"categories,omitempty"`
	SinceEpochMs int64         `json:"sinceEpochMs,omitempty"`
}

type MariaDbPullResponse struct {
	Ok            bool               `json:"ok"`
	ServerEpochMs int64              `json:"serverEpochMs"`
	Entities      []MariaDbEntityDto `json:"entities"`
}

type MariaDbPushRequest struct {
	Config   MariaDbConfig      `json:"config"`
	Entities []MariaDbEntityDto `json:"entities"`
}

type MariaDbPushResponse struct {
	Ok            bool  `json:"ok"`
	AppliedCount  int   `json:"appliedCount"`
	ServerEpochMs int64 `json:"serverEpochMs"`
}

type mariaDbCategorySpec struct {
	name  string
	table string
}

var mariaDbCategories = []mariaDbCategorySpec{
	{name: "profiles", table: "nuvio_profiles"},
	{name: "library", table: "nuvio_library_items"},
	{name: "watch_progress", table: "nuvio_watch_progress"},
	{name: "watched_items", table: "nuvio_watched_items"},
	{name: "addons", table: "nuvio_addons"},
	{name: "plugins", table: "nuvio_plugins"},
	{name: "media_servers", table: "nuvio_media_servers"},
	{name: "collections", table: "nuvio_collections"},
	{name: "provider_credentials", table: "nuvio_provider_credentials"},
	{name: "settings", table: "nuvio_settings"},
}

var mariaDbTableByCategory = func() map[string]string {
	m := make(map[string]string, len(mariaDbCategories))
	for _, spec := range mariaDbCategories {
		m[spec.name] = spec.table
	}
	return m
}()

func (b *Bridge) registerMariaDbDialer() string {
	registerDirectDialOnce.Do(func() {
		d := &net.Dialer{Timeout: 8 * time.Second}
		mysql.RegisterDialContext("nuvio-direct", func(ctx context.Context, addr string) (net.Conn, error) {
			return d.DialContext(ctx, "tcp", addr)
		})
	})

	netName := "nuvio-ts-" + b.token[:min(12, len(b.token))]
	if _, loaded := registeredBridgeDials.LoadOrStore(netName, b); !loaded {
		mysql.RegisterDialContext(netName, func(ctx context.Context, addr string) (net.Conn, error) {
			if raw, ok := registeredBridgeDials.Load(netName); ok {
				if bridge, ok := raw.(*Bridge); ok && bridge != nil {
					return bridge.DialContext(ctx, "tcp", addr)
				}
			}
			d := &net.Dialer{Timeout: 8 * time.Second}
			return d.DialContext(ctx, "tcp", addr)
		})
	}
	return netName
}

func validateMariaDbConfig(cfg *MariaDbConfig) error {
	cfg.Host = strings.TrimSpace(cfg.Host)
	cfg.Database = strings.TrimSpace(cfg.Database)
	cfg.Username = strings.TrimSpace(cfg.Username)
	cfg.TlsMode = strings.TrimSpace(strings.ToLower(cfg.TlsMode))
	if cfg.Port <= 0 {
		cfg.Port = 3306
	}
	if cfg.TimeoutSeconds <= 0 {
		cfg.TimeoutSeconds = 10
	}
	if cfg.Host == "" {
		return errors.New("MariaDB host is required")
	}
	if cfg.Database == "" {
		return errors.New("MariaDB database name is required")
	}
	if cfg.Username == "" {
		return errors.New("MariaDB username is required")
	}
	return nil
}

func normalizeMariaDbTlsParam(mode string) string {
	switch strings.TrimSpace(strings.ToLower(mode)) {
	case "", "preferred":
		return "preferred"
	case "required", "true":
		return "true"
	case "skip-verify":
		return "skip-verify"
	case "disabled", "false":
		return "false"
	default:
		return "preferred"
	}
}

func buildMariaDbDSN(cfg MariaDbConfig, tsNetName string) string {
	port := cfg.Port
	if port <= 0 {
		port = 3306
	}
	timeout := time.Duration(cfg.TimeoutSeconds) * time.Second
	if timeout <= 0 {
		timeout = 10 * time.Second
	}

	netName := "nuvio-direct"
	if cfg.UseTailscale && strings.TrimSpace(tsNetName) != "" {
		netName = tsNetName
	}

	mc := mysql.NewConfig()
	mc.User = cfg.Username
	mc.Passwd = cfg.Password
	mc.Net = netName
	mc.Addr = net.JoinHostPort(cfg.Host, strconv.Itoa(port))
	mc.DBName = cfg.Database
	mc.Timeout = timeout
	mc.ReadTimeout = timeout * 2
	mc.WriteTimeout = timeout * 2
	mc.TLSConfig = normalizeMariaDbTlsParam(cfg.TlsMode)
	mc.ParseTime = false
	mc.AllowNativePasswords = true
	mc.Params = map[string]string{
		"charset": "utf8mb4",
	}
	return mc.FormatDSN()
}

func (b *Bridge) openMariaDb(ctx context.Context, cfg MariaDbConfig) (*sql.DB, error) {
	if err := validateMariaDbConfig(&cfg); err != nil {
		return nil, err
	}
	tsNet := b.registerMariaDbDialer()
	dsn := buildMariaDbDSN(cfg, tsNet)
	db, err := sql.Open("mysql", dsn)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(2)
	db.SetMaxIdleConns(1)
	db.SetConnMaxLifetime(2 * time.Minute)
	if err := db.PingContext(ctx); err != nil {
		_ = db.Close()
		return nil, err
	}
	return db, nil
}

func mariaDbSchemaStatements() []string {
	stmts := make([]string, 0, len(mariaDbCategories)+1)
	stmts = append(stmts, `CREATE TABLE IF NOT EXISTS nuvio_sync_meta (
		meta_key VARCHAR(128) NOT NULL PRIMARY KEY,
		meta_value LONGTEXT NOT NULL,
		updated_at BIGINT NOT NULL DEFAULT 0
	) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`)

	for _, spec := range mariaDbCategories {
		stmts = append(stmts, fmt.Sprintf(`CREATE TABLE IF NOT EXISTS %s (
			profile_id INT NOT NULL DEFAULT 1,
			item_key VARCHAR(191) NOT NULL,
			payload_json LONGTEXT NOT NULL,
			updated_at BIGINT NOT NULL DEFAULT 0,
			deleted TINYINT(1) NOT NULL DEFAULT 0,
			PRIMARY KEY (profile_id, item_key),
			KEY idx_%s_updated_at (updated_at)
		) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`, spec.table, spec.name))
	}
	return stmts
}

func ensureMariaDbSchema(ctx context.Context, db *sql.DB) error {
	for _, stmt := range mariaDbSchemaStatements() {
		if _, err := db.ExecContext(ctx, stmt); err != nil {
			return fmt.Errorf("ensure MariaDB schema: %w", err)
		}
	}
	return nil
}

func (b *Bridge) handleMariaDbTest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var cfg MariaDbConfig
	if err := json.NewDecoder(r.Body).Decode(&cfg); err != nil {
		writeJSON(w, http.StatusBadRequest, MariaDbTestResponse{
			Ok:    false,
			Error: "invalid MariaDB test payload: " + err.Error(),
		})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), time.Duration(max(cfg.TimeoutSeconds, 10))*time.Second)
	defer cancel()

	db, err := b.openMariaDb(ctx, cfg)
	if err != nil {
		writeJSON(w, http.StatusOK, MariaDbTestResponse{
			Ok:          false,
			Database:    cfg.Database,
			TablesReady: false,
			Error:       err.Error(),
		})
		return
	}
	defer db.Close()

	var version string
	_ = db.QueryRowContext(ctx, "SELECT VERSION()").Scan(&version)

	if err := ensureMariaDbSchema(ctx, db); err != nil {
		writeJSON(w, http.StatusOK, MariaDbTestResponse{
			Ok:            false,
			ServerVersion: version,
			Database:      cfg.Database,
			TablesReady:   false,
			Error:         err.Error(),
		})
		return
	}

	writeJSON(w, http.StatusOK, MariaDbTestResponse{
		Ok:            true,
		ServerVersion: version,
		Database:      cfg.Database,
		TablesReady:   true,
	})
}

func (b *Bridge) handleMariaDbPull(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req MariaDbPullRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid pull request: " + err.Error()})
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), time.Duration(max(req.Config.TimeoutSeconds, 20))*time.Second)
	defer cancel()

	db, err := b.openMariaDb(ctx, req.Config)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	defer db.Close()

	if err := ensureMariaDbSchema(ctx, db); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}

	selectedCategories := mariaDbCategories
	if len(req.Categories) > 0 {
		wanted := make(map[string]struct{}, len(req.Categories))
		for _, c := range req.Categories {
			wanted[strings.TrimSpace(c)] = struct{}{}
		}
		filtered := make([]mariaDbCategorySpec, 0, len(wanted))
		for _, spec := range mariaDbCategories {
			if _, ok := wanted[spec.name]; ok {
				filtered = append(filtered, spec)
			}
		}
		selectedCategories = filtered
	}

	entities := make([]MariaDbEntityDto, 0)
	for _, spec := range selectedCategories {
		var query strings.Builder
		query.WriteString("SELECT profile_id, item_key, payload_json, updated_at, deleted FROM ")
		query.WriteString(spec.table)
		query.WriteString(" WHERE 1=1")
		args := make([]any, 0, 2)
		if req.ProfileID != nil {
			query.WriteString(" AND profile_id = ?")
			args = append(args, *req.ProfileID)
		}
		if req.SinceEpochMs > 0 {
			query.WriteString(" AND updated_at > ?")
			args = append(args, req.SinceEpochMs)
		}
		rows, err := db.QueryContext(ctx, query.String(), args...)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": fmt.Sprintf("query %s: %v", spec.table, err)})
			return
		}
		for rows.Next() {
			var (
				profileID   int
				itemKey     string
				payloadJSON string
				updatedAt   int64
				deletedInt  int
			)
			if err := rows.Scan(&profileID, &itemKey, &payloadJSON, &updatedAt, &deletedInt); err != nil {
				_ = rows.Close()
				writeJSON(w, http.StatusInternalServerError, map[string]string{"error": fmt.Sprintf("scan %s: %v", spec.table, err)})
				return
			}
			entities = append(entities, MariaDbEntityDto{
				Category:    spec.name,
				ProfileID:   profileID,
				ItemKey:     itemKey,
				PayloadJSON: payloadJSON,
				UpdatedAt:   updatedAt,
				Deleted:     deletedInt != 0,
			})
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": fmt.Sprintf("rows %s: %v", spec.table, err)})
			return
		}
		_ = rows.Close()
	}

	writeJSON(w, http.StatusOK, MariaDbPullResponse{
		Ok:            true,
		ServerEpochMs: time.Now().UnixMilli(),
		Entities:      entities,
	})
}

func (b *Bridge) handleMariaDbPush(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req MariaDbPushRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid push request: " + err.Error()})
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), time.Duration(max(req.Config.TimeoutSeconds, 25))*time.Second)
	defer cancel()

	db, err := b.openMariaDb(ctx, req.Config)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	defer db.Close()

	if err := ensureMariaDbSchema(ctx, db); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}

	if len(req.Entities) == 0 {
		writeJSON(w, http.StatusOK, MariaDbPushResponse{
			Ok:            true,
			AppliedCount:  0,
			ServerEpochMs: time.Now().UnixMilli(),
		})
		return
	}

	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "begin MariaDB tx: " + err.Error()})
		return
	}
	defer func() {
		_ = tx.Rollback()
	}()

	nowMs := time.Now().UnixMilli()
	applied := 0
	for _, entity := range req.Entities {
		table, ok := mariaDbTableByCategory[strings.TrimSpace(entity.Category)]
		if !ok {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "unknown MariaDB sync category: " + entity.Category})
			return
		}
		itemKey := strings.TrimSpace(entity.ItemKey)
		if itemKey == "" {
			continue
		}
		updatedAt := entity.UpdatedAt
		if updatedAt <= 0 {
			updatedAt = nowMs
		}
		deletedVal := 0
		if entity.Deleted {
			deletedVal = 1
		}
		query := fmt.Sprintf(`INSERT INTO %s (profile_id, item_key, payload_json, updated_at, deleted)
			VALUES (?, ?, ?, ?, ?)
			ON DUPLICATE KEY UPDATE
				payload_json = IF(VALUES(updated_at) >= updated_at, VALUES(payload_json), payload_json),
				deleted = IF(VALUES(updated_at) >= updated_at, VALUES(deleted), deleted),
				updated_at = GREATEST(updated_at, VALUES(updated_at))`, table)
		if _, err := tx.ExecContext(ctx, query, entity.ProfileID, itemKey, entity.PayloadJSON, updatedAt, deletedVal); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": fmt.Sprintf("upsert %s/%s: %v", table, itemKey, err)})
			return
		}
		applied++
	}

	if err := tx.Commit(); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "commit MariaDB tx: " + err.Error()})
		return
	}

	writeJSON(w, http.StatusOK, MariaDbPushResponse{
		Ok:            true,
		AppliedCount:  applied,
		ServerEpochMs: time.Now().UnixMilli(),
	})
}
