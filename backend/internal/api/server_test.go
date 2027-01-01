package api

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"nexus-wa-backend/internal/wa"
)

func newTestServer(t *testing.T, token string) (*Server, *wa.Manager) {
	t.Helper()
	dir := t.TempDir()
	dsn := "file:" + filepath.Join(dir, "wa_test.db") + "?_pragma=foreign_keys(1)"
	mgr, err := wa.NewManager(context.Background(), dsn, dir)
	if err != nil {
		t.Fatalf("NewManager failed: %v", err)
	}
	t.Cleanup(func() { mgr.Disconnect() })
	srv := NewServer(mgr, token, dir, "")
	return srv, mgr
}

func TestPeekAndEditEndpoints_AuthAndResponses(t *testing.T) {
	const token = "test-secret-token"
	srv, mgr := newTestServer(t, token)
	handler := srv.Routes()

	// Unauthenticated request must return 401
	reqUnauth := httptest.NewRequest(http.MethodGet, "/api/v1/peek/status", nil)
	recUnauth := httptest.NewRecorder()
	handler.ServeHTTP(recUnauth, reqUnauth)
	if recUnauth.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", recUnauth.Code)
	}

	// Seed revision data through Manager public API
	if _, err := mgr.RecordMessageRevisionTx("M1", "628111@s.whatsapp.net", "628222@s.whatsapp.net", "Budi", "Chat Pribadi", "TEXT", "edited text", "", false, false, 2000, 1000); err != nil {
		t.Fatalf("seed revision: %v", err)
	}

	// GET /api/v1/peek/status
	reqStatus := httptest.NewRequest(http.MethodGet, "/api/v1/peek/status", nil)
	reqStatus.Header.Set("Authorization", "Bearer "+token)
	recStatus := httptest.NewRecorder()
	handler.ServeHTTP(recStatus, reqStatus)
	if recStatus.Code != http.StatusOK {
		t.Fatalf("expected 200 for peek/status, got %d: %s", recStatus.Code, recStatus.Body.String())
	}
	var statusPayload map[string]any
	if err := json.Unmarshal(recStatus.Body.Bytes(), &statusPayload); err != nil {
		t.Fatalf("decode status json: %v", err)
	}
	if statusPayload["revisionCount"].(float64) < 1 {
		t.Fatalf("expected revisionCount >= 1, got %v", statusPayload["revisionCount"])
	}

	// GET /api/v1/peek/messages?type=edited
	reqMsgs := httptest.NewRequest(http.MethodGet, "/api/v1/peek/messages?type=edited&limit=10", nil)
	reqMsgs.Header.Set("Authorization", "Bearer "+token)
	recMsgs := httptest.NewRecorder()
	handler.ServeHTTP(recMsgs, reqMsgs)
	if recMsgs.Code != http.StatusOK {
		t.Fatalf("expected 200 for peek/messages, got %d", recMsgs.Code)
	}

	// GET /api/v1/peek/revisions/M1
	reqRev := httptest.NewRequest(http.MethodGet, "/api/v1/peek/revisions/M1", nil)
	reqRev.Header.Set("Authorization", "Bearer "+token)
	recRev := httptest.NewRecorder()
	handler.ServeHTTP(recRev, reqRev)
	if recRev.Code != http.StatusOK {
		t.Fatalf("expected 200 for peek/revisions/M1, got %d", recRev.Code)
	}
	var revPayload struct {
		Count int `json:"count"`
	}
	if err := json.Unmarshal(recRev.Body.Bytes(), &revPayload); err != nil || revPayload.Count != 1 {
		t.Fatalf("expected 1 revision, got %+v (err=%v)", revPayload, err)
	}

	// GET /api/v1/edits/recent
	reqEdits := httptest.NewRequest(http.MethodGet, "/api/v1/edits/recent", nil)
	reqEdits.Header.Set("Authorization", "Bearer "+token)
	recEdits := httptest.NewRecorder()
	handler.ServeHTTP(recEdits, reqEdits)
	if recEdits.Code != http.StatusOK {
		t.Fatalf("expected 200 for edits/recent, got %d", recEdits.Code)
	}

	// POST /api/v1/config with independent antiEdit flags
	cfgBody, _ := json.Marshal(map[string]any{
		"antiDeleteEnabled": false,
		"antiEditEnabled":   true,
		"antiEditGroup":     true,
		"antiEditPrivate":   false,
		"antiEditNotify":    true,
		"autoPeekViewOnce":  false,
	})
	reqCfg := httptest.NewRequest(http.MethodPost, "/api/v1/config", bytes.NewReader(cfgBody))
	reqCfg.Header.Set("Authorization", "Bearer "+token)
	recCfg := httptest.NewRecorder()
	handler.ServeHTTP(recCfg, reqCfg)
	if recCfg.Code != http.StatusOK {
		t.Fatalf("expected 200 for config update, got %d", recCfg.Code)
	}
	gotCfg := mgr.GetConfig()
	if gotCfg.AntiDeleteEnabled || !gotCfg.AntiEditEnabled || !gotCfg.AntiEditGroup || gotCfg.AntiEditPrivate || gotCfg.AutoPeekViewOnce {
		t.Fatalf("unexpected updated config: %+v", gotCfg)
	}

	// Missing media returns 404
	reqMedia := httptest.NewRequest(http.MethodGet, "/api/v1/media/doesnotexist1234", nil)
	reqMedia.Header.Set("Authorization", "Bearer "+token)
	recMedia := httptest.NewRecorder()
	handler.ServeHTTP(recMedia, reqMedia)
	if recMedia.Code != http.StatusNotFound {
		t.Fatalf("expected 404 for missing media, got %d", recMedia.Code)
	}
}
