package api

import (
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/gorilla/websocket"
	"nexus-wa-backend/internal/media"
	"nexus-wa-backend/internal/wa"
)

type Server struct {
	wa         *wa.Manager
	authToken  string
	tempDir    string
	ffmpegPath string
	upgrader   websocket.Upgrader
}

func NewServer(manager *wa.Manager, authToken, tempDir, ffmpegPath string) *Server {
	return &Server{
		wa:         manager,
		authToken:  authToken,
		tempDir:    tempDir,
		ffmpegPath: ffmpegPath,
		upgrader: websocket.Upgrader{
			CheckOrigin: func(r *http.Request) bool { return true },
		},
	}
}

func (s *Server) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", s.handleHealth)
	mux.HandleFunc("POST /api/v1/pair", s.withAuth(s.handlePair))
	mux.HandleFunc("POST /api/v1/reconnect", s.withAuth(s.handleReconnect))
	mux.HandleFunc("POST /api/v1/disconnect", s.withAuth(s.handleDisconnect))
	mux.HandleFunc("POST /api/v1/logout", s.withAuth(s.handleLogout))
	mux.HandleFunc("POST /api/v1/react", s.withAuth(s.handleReact))
	mux.HandleFunc("POST /api/v1/send/text", s.withAuth(s.handleSendText))
	mux.HandleFunc("POST /api/v1/send/sticker", s.withAuth(s.handleSendSticker))
	mux.HandleFunc("POST /api/v1/send/media", s.withAuth(s.handleSendMedia))
	mux.HandleFunc("GET /api/v1/media/{id}", s.withAuth(s.handleGetCachedMedia))
	mux.HandleFunc("GET /api/v1/viewonce/media/{id}", s.withAuth(s.handleGetViewOnceCachedMedia))
	mux.HandleFunc("GET /api/v1/viewonce/latest", s.withAuth(s.handleGetLatestViewOnce))
	mux.HandleFunc("GET /api/v1/peek/status", s.withAuth(s.handlePeekStatus))
	mux.HandleFunc("GET /api/v1/peek/messages", s.withAuth(s.handlePeekMessages))
	mux.HandleFunc("GET /api/v1/peek/revisions/{messageId}", s.withAuth(s.handlePeekRevisions))
	mux.HandleFunc("GET /api/v1/edits/recent", s.withAuth(s.handleRecentEdits))
	mux.HandleFunc("POST /api/v1/group/action", s.withAuth(s.handleGroupAction))
	mux.HandleFunc("GET /api/v1/config", s.withAuth(s.handleGetConfig))
	mux.HandleFunc("POST /api/v1/config", s.withAuth(s.handleUpdateConfig))
	mux.HandleFunc("POST /api/v1/downloader/fetch", s.withAuth(s.handleDownloader))
	mux.HandleFunc("GET /api/v1/events", s.withAuth(s.handleEventsWS))
	return mux
}

func (s *Server) withAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if s.authToken != "" {
			header := r.Header.Get("Authorization")
			expected := "Bearer " + s.authToken
			if subtle.ConstantTimeCompare([]byte(header), []byte(expected)) != 1 {
				writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "Unauthorized"})
				return
			}
		}
		next(w, r)
	}
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	_, ffmpegErr := media.ResolveFFmpegPath(s.ffmpegPath)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":              true,
		"connected":       s.wa.IsConnected(),
		"jid":             s.wa.JIDString(),
		"selfJid":         s.wa.SelfJIDString(),
		"ffmpegAvailable": ffmpegErr == nil,
		"config":          s.wa.GetConfig(),
		"ts":              time.Now().UnixMilli(),
	})
}

func (s *Server) handlePair(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Phone            string `json:"phone"`
		CompanionProfile string `json:"companionProfile"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON body"})
		return
	}
	code, already, err := s.wa.RequestPhonePairing(r.Context(), body.Phone, body.CompanionProfile)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"pairingCode": code,
		"connected":   already,
		"jid":         s.wa.JIDString(),
		"selfJid":     s.wa.SelfJIDString(),
	})
}

func (s *Server) handleReconnect(w http.ResponseWriter, r *http.Request) {
	if err := s.wa.ConnectOnly(); err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"connected": s.wa.IsConnected(),
		"jid":       s.wa.JIDString(),
		"selfJid":   s.wa.SelfJIDString(),
	})
}

func (s *Server) handleDisconnect(w http.ResponseWriter, r *http.Request) {
	s.wa.Disconnect()
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	err := s.wa.LogoutSession(r.Context())
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "warning": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleReact(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ChatJID   string `json:"chatJid"`
		SenderJID string `json:"senderJid"`
		MessageID string `json:"messageId"`
		Emoji     string `json:"emoji"`
		Typing    *bool  `json:"typing"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.ChatJID) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "chatJid required"})
		return
	}
	if body.Typing != nil {
		_ = s.wa.SetTyping(r.Context(), body.ChatJID, *body.Typing)
	}
	if strings.TrimSpace(body.MessageID) != "" {
		if err := s.wa.React(r.Context(), body.ChatJID, body.SenderJID, body.MessageID, body.Emoji); err != nil {
			writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
			return
		}
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleSendText(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ChatJID  string `json:"chatJid"`
		Text     string `json:"text"`
		QuotedID string `json:"quotedId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.ChatJID) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "chatJid and text required"})
		return
	}
	if err := s.wa.SendText(r.Context(), body.ChatJID, body.Text, body.QuotedID); err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleSendSticker(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ChatJID       string `json:"chatJid"`
		WebpBase64    string `json:"webpBase64"`
		IsAnimated    bool   `json:"isAnimated"`
		QuotedID      string `json:"quotedId"`
		AudioBase64   string `json:"audioBase64"`
		AudioMimeType string `json:"audioMimeType"`
		AudioSeconds  uint32 `json:"audioSeconds"`
		Emoji         string `json:"emoji"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 18<<20)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON body"})
		return
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(body.WebpBase64))
	if err != nil || len(raw) == 0 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid webpBase64 payload"})
		return
	}
	target := strings.TrimSpace(body.ChatJID)
	if target == "" {
		target = "self"
	}

	var audioRaw []byte
	if strings.TrimSpace(body.AudioBase64) != "" {
		audioRaw, _ = base64.StdEncoding.DecodeString(strings.TrimSpace(body.AudioBase64))
	}

	if len(audioRaw) > 0 {
		if err := s.wa.SendSoundSticker(r.Context(), target, raw, audioRaw, body.AudioSeconds, body.IsAnimated, body.Emoji, body.QuotedID); err != nil {
			writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":          true,
			"target":      target,
			"bytes":       len(raw),
			"audioBytes":  len(audioRaw),
			"soundSticker": true,
		})
		return
	}

	if err := s.wa.SendSticker(r.Context(), target, raw, body.IsAnimated, body.QuotedID); err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "target": target, "bytes": len(raw), "soundSticker": false})
}

func (s *Server) handleSendMedia(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ChatJID  string `json:"chatJid"`
		MimeType string `json:"mimeType"`
		Base64   string `json:"base64"`
		Caption  string `json:"caption"`
		FileName string `json:"fileName"`
		QuotedID string `json:"quotedId"`
		IsPtt    *bool  `json:"isPtt"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 24<<20)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON body"})
		return
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(body.Base64))
	if err != nil || len(raw) == 0 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid base64 payload"})
		return
	}
	target := strings.TrimSpace(body.ChatJID)
	if target == "" {
		target = "self"
	}
	if _, err := s.wa.SendMedia(r.Context(), target, raw, body.MimeType, body.Caption, body.FileName, body.QuotedID, body.IsPtt); err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "target": target, "bytes": len(raw)})
}

func (s *Server) handleGetCachedMedia(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	path, mimeType, fileName, ok := s.wa.GetCachedMedia(id)
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Media tidak ditemukan atau sudah kedaluwarsa"})
		return
	}
	sz, err := wa.ValidateMediaFile(path, 0)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "File cache media kosong atau rusak: " + err.Error()})
		return
	}
	data, err := os.ReadFile(path)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "Gagal membaca cache media"})
		return
	}
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}
	w.Header().Set("Content-Type", mimeType)
	w.Header().Set("X-Media-Size", strconv.FormatInt(sz, 10))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if fileName != "" {
		w.Header().Set("X-File-Name", fileName)
	}
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

func (s *Server) handleGetViewOnceCachedMedia(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	mediaID, path, mimeType, fileName, ok := s.wa.GetCachedMediaByMessageID(id)
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Media ViewOnce belum ada di backend cache"})
		return
	}
	sz, err := wa.ValidateMediaFile(path, 0)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "File cache ViewOnce kosong atau rusak: " + err.Error()})
		return
	}
	data, err := os.ReadFile(path)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "Gagal membaca cache media ViewOnce"})
		return
	}
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}
	w.Header().Set("Content-Type", mimeType)
	w.Header().Set("X-Media-Id", mediaID)
	w.Header().Set("X-Media-Size", strconv.FormatInt(sz, 10))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if fileName != "" {
		w.Header().Set("X-File-Name", fileName)
	}
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

func (s *Server) handleGetLatestViewOnce(w http.ResponseWriter, r *http.Request) {
	cm, ok := s.wa.GetLatestCachedViewOnce()
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Belum ada media tersimpan di backend cache"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":          true,
		"messageId":   cm.MessageID,
		"mediaId":     cm.MediaID,
		"messageType": cm.MessageType,
		"mimeType":    cm.MimeType,
		"senderName":  cm.SenderName,
		"sourceLabel": cm.SourceLabel,
		"caption":     cm.Caption,
		"sizeBytes":   cm.SizeBytes,
		"timestamp":   cm.Timestamp,
	})
}

func (s *Server) handlePeekStatus(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, s.wa.GetPeekStatus())
}

func (s *Server) handlePeekMessages(w http.ResponseWriter, r *http.Request) {
	qParams := r.URL.Query()
	limit, _ := strconv.Atoi(strings.TrimSpace(qParams.Get("limit")))
	if limit <= 0 || limit > 200 {
		limit = 30
	}
	query := wa.PeekQuery{
		ID:       qParams.Get("id"),
		From:     qParams.Get("from"),
		Search:   qParams.Get("q"),
		ChatJID:  qParams.Get("chat"),
		Category: qParams.Get("type"),
		Limit:    limit,
	}
	items, err := s.wa.QueryPeekMessages(query)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":    true,
		"count": len(items),
		"items": items,
	})
}

func (s *Server) handlePeekRevisions(w http.ResponseWriter, r *http.Request) {
	messageID := strings.TrimSpace(r.PathValue("messageId"))
	if messageID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "messageId required"})
		return
	}
	revs, err := s.wa.GetRevisionsForMessage(messageID)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":        true,
		"messageId": messageID,
		"count":     len(revs),
		"revisions": revs,
	})
}

func (s *Server) handleRecentEdits(w http.ResponseWriter, r *http.Request) {
	limit, _ := strconv.Atoi(strings.TrimSpace(r.URL.Query().Get("limit")))
	if limit <= 0 || limit > 200 {
		limit = 30
	}
	items, err := s.wa.QueryPeekMessages(wa.PeekQuery{Category: "edited", Limit: limit})
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":    true,
		"count": len(items),
		"items": items,
	})
}

func (s *Server) handleGroupAction(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Action   string   `json:"action"`
		GroupJID string   `json:"groupJid"`
		Targets  []string `json:"targets"`
		Value    string   `json:"value"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON body"})
		return
	}
	if err := s.wa.GroupAction(r.Context(), body.Action, body.GroupJID, body.Targets, body.Value); err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleGetConfig(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, s.wa.GetConfig())
}

func (s *Server) handleUpdateConfig(w http.ResponseWriter, r *http.Request) {
	cfg := s.wa.GetConfig()
	if err := json.NewDecoder(r.Body).Decode(&cfg); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid config JSON"})
		return
	}
	s.wa.UpdateConfig(cfg)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":     true,
		"config": s.wa.GetConfig(),
	})
}

func (s *Server) handleDownloader(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusNotImplemented, map[string]string{
		"error": "Direct media URL downloads run natively on Android. For social platform extraction, configure an authorized media provider binary on an external host.",
	})
}

func (s *Server) handleEventsWS(w http.ResponseWriter, r *http.Request) {
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()

	ch := s.wa.Subscribe()
	defer s.wa.Unsubscribe(ch)

	for evt := range ch {
		if err := conn.WriteJSON(evt); err != nil {
			return
		}
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
