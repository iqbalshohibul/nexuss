package wa

import (
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// MessageRevision represents one persisted revision of an edited WhatsApp message.
type MessageRevision struct {
	ID               int64  `json:"id"`
	MessageID        string `json:"messageId"`
	ChatJID          string `json:"chatJid"`
	SenderJID        string `json:"senderJid"`
	SenderName       string `json:"senderName"`
	SourceLabel      string `json:"sourceLabel"`
	MessageType      string `json:"messageType"`
	RevisionNumber   int    `json:"revisionNumber"`
	OriginalText     string `json:"originalText"`
	PreviousText     string `json:"previousText"`
	CurrentText      string `json:"currentText"`
	EditTimestamp    int64  `json:"editTimestamp"`
	ProcessingStatus string `json:"processingStatus"`
	DedupeKey        string `json:"dedupeKey"`
	CreatedAt        int64  `json:"createdAt"`
}

// PeekMessageDTO is the JSON shape returned by /api/v1/peek/messages and /api/v1/edits/recent.
type PeekMessageDTO struct {
	MessageID       string `json:"messageId"`
	ChatJID         string `json:"chatJid"`
	SenderJID       string `json:"senderJid"`
	SenderName      string `json:"senderName"`
	SourceLabel     string `json:"sourceLabel"`
	MessageType     string `json:"messageType"`
	Text            string `json:"text"`
	Caption         string `json:"caption"`
	OriginalText    string `json:"originalText"`
	OriginalCaption string `json:"originalCaption"`
	QuotedMessageID string `json:"quotedMessageId,omitempty"`
	QuotedText      string `json:"quotedText,omitempty"`
	IsGroup         bool   `json:"isGroup"`
	IsStatus        bool   `json:"isStatus"`
	IsViewOnce      bool   `json:"isViewOnce"`
	IsFromMe        bool   `json:"isFromMe"`
	IsDeleted       bool   `json:"isDeleted"`
	DeletedAt       int64  `json:"deletedAt,omitempty"`
	RevisionCount   int    `json:"revisionCount"`
	EditedAt        int64  `json:"editedAt,omitempty"`
	MediaID         string `json:"mediaId,omitempty"`
	MimeType        string `json:"mimeType,omitempty"`
	FileName        string `json:"fileName,omitempty"`
	SizeBytes       int64  `json:"sizeBytes"`
	MediaAvailable  bool   `json:"mediaAvailable"`
	MediaStatus     string `json:"mediaStatus"`
	FailureReason   string `json:"failureReason,omitempty"`
	ReceivedAt      int64  `json:"receivedAt"`
	Timestamp       int64  `json:"timestamp"`
}

// PeekQuery filters messages in the persistent SQLite cache.
type PeekQuery struct {
	ID       string
	From     string
	Search   string
	ChatJID  string
	Category string // "", "all", "deleted", "viewonce", "edited"
	Limit    int
}

// PeekStatusDTO reports health and storage metrics for Peek & Anti-Edit cache.
type PeekStatusDTO struct {
	TotalMessages    int   `json:"totalMessages"`
	ViewOnceCount    int   `json:"viewOnceCount"`
	DeletedCount     int   `json:"deletedCount"`
	EditedCount      int   `json:"editedCount"`
	RevisionCount    int   `json:"revisionCount"`
	CachedMediaFiles int   `json:"cachedMediaFiles"`
	CachedMediaBytes int64 `json:"cachedMediaBytes"`
	MaxCacheBytes    int64 `json:"maxCacheBytes"`
	AutoPeekViewOnce bool  `json:"autoPeekViewOnce"`
	ViewOnceSave     bool  `json:"viewOnceSaveMedia"`
	AntiEditEnabled  bool  `json:"antiEditEnabled"`
	AntiEditGroup    bool  `json:"antiEditGroup"`
	AntiEditPrivate  bool  `json:"antiEditPrivate"`
}

// RevisionResult summarizes the outcome of recording an edit event.
type RevisionResult struct {
	Revision          MessageRevision
	IsDuplicate       bool
	OriginalFound     bool
	PreviousAvailable bool
}

func ensureExtendedSchema(db *sql.DB) error {
	if db == nil {
		return nil
	}
	alterStmts := []string{
		"ALTER TABLE ad_messages ADD COLUMN is_view_once INTEGER DEFAULT 0",
		"ALTER TABLE ad_messages ADD COLUMN media_status TEXT DEFAULT ''",
		"ALTER TABLE ad_messages ADD COLUMN failure_reason TEXT DEFAULT ''",
		"ALTER TABLE ad_messages ADD COLUMN original_text TEXT DEFAULT ''",
		"ALTER TABLE ad_messages ADD COLUMN original_caption TEXT DEFAULT ''",
		"ALTER TABLE ad_messages ADD COLUMN revision_count INTEGER DEFAULT 0",
		"ALTER TABLE ad_messages ADD COLUMN edited_at INTEGER DEFAULT 0",
		"ALTER TABLE ad_messages ADD COLUMN is_deleted INTEGER DEFAULT 0",
		"ALTER TABLE ad_messages ADD COLUMN deleted_at INTEGER DEFAULT 0",
		"ALTER TABLE ad_messages ADD COLUMN received_at INTEGER DEFAULT 0",
		"ALTER TABLE ad_messages ADD COLUMN quoted_message_id TEXT DEFAULT ''",
		"ALTER TABLE ad_messages ADD COLUMN quoted_text TEXT DEFAULT ''",
	}
	for _, stmt := range alterStmts {
		// SQLite returns "duplicate column name" when already migrated; safe to ignore only that case.
		if _, err := db.Exec(stmt); err != nil && !strings.Contains(strings.ToLower(err.Error()), "duplicate column") {
			log.Printf("WARN: schema migration stmt failed (%s): %v", stmt, err)
		}
	}

	tables := `
	CREATE INDEX IF NOT EXISTS idx_ad_chat ON ad_messages(chat_jid);
	CREATE INDEX IF NOT EXISTS idx_ad_sender ON ad_messages(sender_jid);
	CREATE INDEX IF NOT EXISTS idx_ad_vo ON ad_messages(is_view_once);
	CREATE INDEX IF NOT EXISTS idx_ad_del ON ad_messages(is_deleted);
	CREATE INDEX IF NOT EXISTS idx_ad_edited ON ad_messages(revision_count);

	CREATE TABLE IF NOT EXISTS message_revisions (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		message_id TEXT NOT NULL,
		chat_jid TEXT NOT NULL,
		sender_jid TEXT NOT NULL,
		sender_name TEXT NOT NULL,
		source_label TEXT DEFAULT '',
		message_type TEXT NOT NULL,
		revision_number INTEGER NOT NULL,
		original_text TEXT DEFAULT '',
		previous_text TEXT DEFAULT '',
		current_text TEXT DEFAULT '',
		edit_timestamp INTEGER NOT NULL,
		processing_status TEXT DEFAULT 'RECORDED',
		dedupe_key TEXT NOT NULL UNIQUE,
		created_at INTEGER NOT NULL
	);
	CREATE INDEX IF NOT EXISTS idx_rev_msg ON message_revisions(message_id, revision_number);
	CREATE INDEX IF NOT EXISTS idx_rev_ts ON message_revisions(edit_timestamp);

	CREATE TABLE IF NOT EXISTS bot_config (
		id INTEGER PRIMARY KEY CHECK (id = 1),
		config_json TEXT NOT NULL,
		updated_at INTEGER NOT NULL
	);
	`
	if _, err := db.Exec(tables); err != nil {
		return fmt.Errorf("create extended schema: %w", err)
	}
	return nil
}

// SaveConfigToDB persists BotConfig so Auto-Peek and Anti-Edit toggles survive restarts.
func (m *Manager) SaveConfigToDB(cfg BotConfig) error {
	if m.cacheDB == nil {
		return nil
	}
	raw, err := json.Marshal(cfg)
	if err != nil {
		return err
	}
	_, err = m.cacheDB.Exec(`
		INSERT INTO bot_config (id, config_json, updated_at)
		VALUES (1, ?, ?)
		ON CONFLICT(id) DO UPDATE SET config_json = excluded.config_json, updated_at = excluded.updated_at
	`, string(raw), time.Now().UnixMilli())
	return err
}

// LoadConfigFromDB restores BotConfig if previously saved, otherwise returns defaults.
func (m *Manager) LoadConfigFromDB() BotConfig {
	def := DefaultBotConfig()
	if m.cacheDB == nil {
		return def
	}
	var raw string
	err := m.cacheDB.QueryRow("SELECT config_json FROM bot_config WHERE id = 1").Scan(&raw)
	if err != nil || strings.TrimSpace(raw) == "" {
		return def
	}
	cfg := def
	if err := json.Unmarshal([]byte(raw), &cfg); err != nil {
		log.Printf("WARN: invalid persisted bot_config JSON, using defaults: %v", err)
		return def
	}
	if strings.TrimSpace(cfg.Prefix) == "" {
		cfg.Prefix = "."
	}
	if cfg.ViewOnceMaxSizeMb <= 0 {
		cfg.ViewOnceMaxSizeMb = 20
	}
	cfg.CompanionProfile = normalizeCompanionProfile(cfg.CompanionProfile)
	return cfg
}

func makeEditDedupeKey(messageID, content string) string {
	sum := sha256.Sum256([]byte(strings.TrimSpace(content)))
	return messageID + ":" + hex.EncodeToString(sum[:8])
}

// RecordMessageRevisionTx atomically deduplicates and appends a new edit revision
// while keeping the original message text immutable across repeated edits.
func (m *Manager) RecordMessageRevisionTx(
	messageID string,
	chatJID string,
	senderJID string,
	senderName string,
	sourceLabel string,
	msgType string,
	newText string,
	newCaption string,
	isGroup bool,
	isStatus bool,
	editTs int64,
	origTs int64,
) (RevisionResult, error) {
	if strings.TrimSpace(messageID) == "" {
		return RevisionResult{}, fmt.Errorf("messageID empty")
	}
	if editTs <= 0 {
		editTs = time.Now().UnixMilli()
	}
	if origTs <= 0 {
		origTs = editTs
	}
	newCombined := strings.TrimSpace(newText)
	if newCombined == "" {
		newCombined = strings.TrimSpace(newCaption)
	}
	if msgType == "" {
		msgType = "TEXT"
	}

	dedupeKey := makeEditDedupeKey(messageID, newCombined)

	if m.cacheDB == nil {
		return RevisionResult{
			Revision: MessageRevision{
				MessageID:        messageID,
				ChatJID:          chatJID,
				SenderJID:        senderJID,
				SenderName:       senderName,
				SourceLabel:      sourceLabel,
				MessageType:      msgType,
				RevisionNumber:   1,
				CurrentText:      newCombined,
				EditTimestamp:    editTs,
				ProcessingStatus: "NO_DB",
				DedupeKey:        dedupeKey,
				CreatedAt:        editTs,
			},
			IsDuplicate:       false,
			OriginalFound:     false,
			PreviousAvailable: false,
		}, nil
	}

	tx, err := m.cacheDB.Begin()
	if err != nil {
		return RevisionResult{}, fmt.Errorf("begin edit tx: %w", err)
	}
	defer func() {
		if tx != nil {
			_ = tx.Rollback()
		}
	}()

	// Idempotency / deduplication check inside transaction
	var existingRevID int64
	if err := tx.QueryRow("SELECT id FROM message_revisions WHERE dedupe_key = ? LIMIT 1", dedupeKey).Scan(&existingRevID); err == nil {
		return RevisionResult{IsDuplicate: true}, nil
	}

	var storedText, storedCaption, storedOrigText, storedOrigCap, storedType, storedSource, storedSenderName, storedSenderJID string
	var storedRevCount int
	var storedTs int64
	found := false
	err = tx.QueryRow(`
		SELECT COALESCE(text_content,''), COALESCE(caption,''), COALESCE(original_text,''), COALESCE(original_caption,''),
		       COALESCE(message_type,''), COALESCE(source_label,''), COALESCE(sender_name,''), COALESCE(sender_jid,''),
		       COALESCE(revision_count,0), COALESCE(timestamp,0)
		FROM ad_messages WHERE message_id = ? LIMIT 1
	`, messageID).Scan(&storedText, &storedCaption, &storedOrigText, &storedOrigCap, &storedType, &storedSource, &storedSenderName, &storedSenderJID, &storedRevCount, &storedTs)
	if err == nil {
		found = true
	}

	// Query latest revision row if any
	var lastRevNum int
	var lastRevCurrent, lastRevOrig string
	hasLastRev := false
	if rErr := tx.QueryRow(`
		SELECT revision_number, COALESCE(current_text,''), COALESCE(original_text,'')
		FROM message_revisions WHERE message_id = ? ORDER BY revision_number DESC LIMIT 1
	`, messageID).Scan(&lastRevNum, &lastRevCurrent, &lastRevOrig); rErr == nil {
		hasLastRev = true
	}

	originalText := ""
	switch {
	case strings.TrimSpace(lastRevOrig) != "":
		originalText = strings.TrimSpace(lastRevOrig)
	case strings.TrimSpace(storedOrigText) != "":
		originalText = strings.TrimSpace(storedOrigText)
	case strings.TrimSpace(storedOrigCap) != "":
		originalText = strings.TrimSpace(storedOrigCap)
	case strings.TrimSpace(storedText) != "":
		originalText = strings.TrimSpace(storedText)
	case strings.TrimSpace(storedCaption) != "":
		originalText = strings.TrimSpace(storedCaption)
	}

	previousText := ""
	if hasLastRev && strings.TrimSpace(lastRevCurrent) != "" {
		previousText = strings.TrimSpace(lastRevCurrent)
	} else if originalText != "" {
		previousText = originalText
	}

	// If latest revision already has identical text, ignore as duplicate
	if hasLastRev && strings.TrimSpace(lastRevCurrent) == newCombined {
		return RevisionResult{IsDuplicate: true, OriginalFound: found}, nil
	}

	nextRev := lastRevNum + 1
	if storedRevCount >= nextRev {
		nextRev = storedRevCount + 1
	}

	if sourceLabel == "" {
		sourceLabel = storedSource
	}
	if senderName == "" {
		senderName = storedSenderName
	}
	if senderJID == "" {
		senderJID = storedSenderJID
	}
	if storedType != "" && (msgType == "" || msgType == "TEXT") {
		msgType = storedType
	}
	if storedTs > 0 {
		origTs = storedTs
	}

	// Avoid saving identical content to the original unedited message as a bogus edit
	if !hasLastRev && found && originalText != "" && originalText == newCombined {
		return RevisionResult{IsDuplicate: true, OriginalFound: true}, nil
	}

	status := "RECORDED"
	if !found && originalText == "" {
		status = "ORIGINAL_UNAVAILABLE"
	}

	nowMs := time.Now().UnixMilli()
	res, err := tx.Exec(`
		INSERT INTO message_revisions (
			message_id, chat_jid, sender_jid, sender_name, source_label, message_type,
			revision_number, original_text, previous_text, current_text, edit_timestamp,
			processing_status, dedupe_key, created_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`, messageID, chatJID, senderJID, senderName, sourceLabel, msgType,
		nextRev, originalText, previousText, newCombined, editTs,
		status, dedupeKey, nowMs)
	if err != nil {
		if strings.Contains(strings.ToLower(err.Error()), "unique") {
			return RevisionResult{IsDuplicate: true, OriginalFound: found}, nil
		}
		return RevisionResult{}, fmt.Errorf("insert revision: %w", err)
	}
	revID, _ := res.LastInsertId()

	isGrpInt := 0
	if isGroup {
		isGrpInt = 1
	}
	isStatInt := 0
	if isStatus {
		isStatInt = 1
	}

	if found {
		finalOrigText := storedOrigText
		if finalOrigText == "" {
			finalOrigText = storedText
		}
		finalOrigCap := storedOrigCap
		if finalOrigCap == "" {
			finalOrigCap = storedCaption
		}
		updatedText := storedText
		updatedCap := storedCaption
		if strings.TrimSpace(newText) != "" {
			updatedText = strings.TrimSpace(newText)
		}
		if strings.TrimSpace(newCaption) != "" {
			updatedCap = strings.TrimSpace(newCaption)
		}
		// Fallback for media message edited via text-only payload
		if strings.TrimSpace(newText) == "" && strings.TrimSpace(newCaption) == "" && newCombined != "" {
			if msgType == "TEXT" {
				updatedText = newCombined
			} else {
				updatedCap = newCombined
			}
		}
		if _, err := tx.Exec(`
			UPDATE ad_messages
			SET text_content = ?, caption = ?, original_text = ?, original_caption = ?,
			    revision_count = ?, edited_at = ?
			WHERE message_id = ?
		`, updatedText, updatedCap, finalOrigText, finalOrigCap, nextRev, editTs, messageID); err != nil {
			return RevisionResult{}, fmt.Errorf("update ad_messages edit: %w", err)
		}
	} else {
		insText := strings.TrimSpace(newText)
		insCap := strings.TrimSpace(newCaption)
		if _, err := tx.Exec(`
			INSERT INTO ad_messages (
				message_id, chat_jid, sender_jid, sender_name, source_label, message_type,
				text_content, caption, original_text, original_caption,
				is_group, is_status, is_view_once, is_from_me, media_id, media_path,
				mime_type, file_name, size_bytes, media_status, failure_reason,
				revision_count, edited_at, is_deleted, deleted_at, received_at, timestamp
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, '', '', '', '', 0, 'METADATA_ONLY', '', ?, ?, 0, 0, ?, ?)
		`, messageID, chatJID, senderJID, senderName, sourceLabel, msgType,
			insText, insCap, originalText, "",
			isGrpInt, isStatInt, nextRev, editTs, nowMs, origTs); err != nil {
			return RevisionResult{}, fmt.Errorf("insert fallback ad_messages edit: %w", err)
		}
	}

	if err := tx.Commit(); err != nil {
		return RevisionResult{}, fmt.Errorf("commit edit tx: %w", err)
	}
	tx = nil

	return RevisionResult{
		Revision: MessageRevision{
			ID:               revID,
			MessageID:        messageID,
			ChatJID:          chatJID,
			SenderJID:        senderJID,
			SenderName:       senderName,
			SourceLabel:      sourceLabel,
			MessageType:      msgType,
			RevisionNumber:   nextRev,
			OriginalText:     originalText,
			PreviousText:     previousText,
			CurrentText:      newCombined,
			EditTimestamp:    editTs,
			ProcessingStatus: status,
			DedupeKey:        dedupeKey,
			CreatedAt:        nowMs,
		},
		IsDuplicate:       false,
		OriginalFound:     found,
		PreviousAvailable: strings.TrimSpace(previousText) != "",
	}, nil
}

// MarkMessageDeletedDB marks a cached message as deleted while keeping its metadata & revisions intact.
func (m *Manager) MarkMessageDeletedDB(messageID string, deletedAt int64) {
	if m.cacheDB == nil || strings.TrimSpace(messageID) == "" {
		return
	}
	if deletedAt <= 0 {
		deletedAt = time.Now().UnixMilli()
	}
	_, err := m.cacheDB.Exec(`UPDATE ad_messages SET is_deleted = 1, deleted_at = ? WHERE message_id = ?`, deletedAt, messageID)
	if err != nil {
		log.Printf("WARN: mark deleted failed (id=%s): %v", messageID, err)
	}
}

// ValidateMediaFile verifies that a cached file exists, is non-empty, and is not truncated.
func ValidateMediaFile(path string, expectedSize int64) (int64, error) {
	st, err := os.Stat(path)
	if err != nil {
		return 0, err
	}
	if st.IsDir() {
		return 0, fmt.Errorf("path is a directory")
	}
	if st.Size() <= 0 {
		return 0, fmt.Errorf("media file is empty (0 bytes)")
	}
	if expectedSize > 0 && st.Size() < expectedSize/2 && expectedSize > 1024 {
		return st.Size(), fmt.Errorf("media file looks truncated (got %d, expected ~%d)", st.Size(), expectedSize)
	}
	return st.Size(), nil
}

// SafeCachePath resolves fileName strictly inside cacheDir and rejects path traversal attempts.
func SafeCachePath(cacheDir, fileName string) (string, error) {
	cleanName := strings.TrimSpace(fileName)
	if cleanName == "" || cleanName == "." || cleanName == ".." {
		return "", fmt.Errorf("nama file cache tidak valid")
	}
	if strings.ContainsAny(cleanName, `/\`) || filepath.Base(cleanName) != cleanName {
		return "", fmt.Errorf("nama file cache mengandung path separator")
	}
	absBase, err := filepath.Abs(filepath.Clean(cacheDir))
	if err != nil {
		return "", fmt.Errorf("gagal resolve direktori cache: %w", err)
	}
	absTarget, err := filepath.Abs(filepath.Join(absBase, cleanName))
	if err != nil {
		return "", fmt.Errorf("gagal resolve path file cache: %w", err)
	}
	rel, err := filepath.Rel(absBase, absTarget)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) || filepath.IsAbs(rel) {
		return "", fmt.Errorf("akses file di luar direktori cache ditolak")
	}
	return absTarget, nil
}

// GetRevisionsForMessage returns all stored revisions for messageID ordered from oldest to newest.
func (m *Manager) GetRevisionsForMessage(messageID string) ([]MessageRevision, error) {
	if m.cacheDB == nil || strings.TrimSpace(messageID) == "" {
		return []MessageRevision{}, nil
	}
	rows, err := m.cacheDB.Query(`
		SELECT id, message_id, chat_jid, sender_jid, sender_name, COALESCE(source_label,''),
		       message_type, revision_number, COALESCE(original_text,''), COALESCE(previous_text,''),
		       COALESCE(current_text,''), edit_timestamp, COALESCE(processing_status,'RECORDED'),
		       dedupe_key, created_at
		FROM message_revisions
		WHERE message_id = ?
		ORDER BY revision_number ASC
	`, messageID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]MessageRevision, 0)
	for rows.Next() {
		var r MessageRevision
		if err := rows.Scan(&r.ID, &r.MessageID, &r.ChatJID, &r.SenderJID, &r.SenderName, &r.SourceLabel,
			&r.MessageType, &r.RevisionNumber, &r.OriginalText, &r.PreviousText,
			&r.CurrentText, &r.EditTimestamp, &r.ProcessingStatus, &r.DedupeKey, &r.CreatedAt); err != nil {
			continue
		}
		out = append(out, r)
	}
	return out, nil
}

// QueryPeekMessages queries persisted messages by id, sender, text search, chat, or category.
func (m *Manager) QueryPeekMessages(q PeekQuery) ([]PeekMessageDTO, error) {
	if m.cacheDB == nil {
		return []PeekMessageDTO{}, nil
	}
	limit := q.Limit
	if limit <= 0 || limit > 200 {
		limit = 30
	}

	where := make([]string, 0, 5)
	args := make([]any, 0, 6)

	if id := strings.TrimSpace(q.ID); id != "" {
		where = append(where, "message_id = ?")
		args = append(args, id)
	}
	if from := strings.TrimSpace(q.From); from != "" {
		like := "%" + strings.ToLower(from) + "%"
		where = append(where, "(LOWER(sender_name) LIKE ? OR LOWER(sender_jid) LIKE ?)")
		args = append(args, like, like)
	}
	if search := strings.TrimSpace(q.Search); search != "" {
		like := "%" + strings.ToLower(search) + "%"
		where = append(where, "(LOWER(text_content) LIKE ? OR LOWER(caption) LIKE ? OR LOWER(COALESCE(original_text,'')) LIKE ? OR LOWER(file_name) LIKE ?)")
		args = append(args, like, like, like, like)
	}
	if chat := strings.TrimSpace(q.ChatJID); chat != "" {
		where = append(where, "chat_jid = ?")
		args = append(args, chat)
	}
	switch strings.ToLower(strings.TrimSpace(q.Category)) {
	case "deleted":
		where = append(where, "COALESCE(is_deleted, 0) = 1")
	case "viewonce":
		where = append(where, "COALESCE(is_view_once, 0) = 1")
	case "edited":
		where = append(where, "COALESCE(revision_count, 0) > 0")
	}

	query := `
		SELECT message_id, COALESCE(chat_jid,''), COALESCE(sender_jid,''), COALESCE(sender_name,''),
		       COALESCE(source_label,''), COALESCE(message_type,'TEXT'), COALESCE(text_content,''),
		       COALESCE(caption,''), COALESCE(original_text,''), COALESCE(original_caption,''),
		       COALESCE(quoted_message_id,''), COALESCE(quoted_text,''),
		       COALESCE(is_group,0), COALESCE(is_status,0), COALESCE(is_view_once,0), COALESCE(is_from_me,0),
		       COALESCE(is_deleted,0), COALESCE(deleted_at,0), COALESCE(revision_count,0), COALESCE(edited_at,0),
		       COALESCE(media_id,''), COALESCE(media_path,''), COALESCE(mime_type,''), COALESCE(file_name,''),
		       COALESCE(size_bytes,0), COALESCE(media_status,''), COALESCE(failure_reason,''),
		       COALESCE(received_at,0), COALESCE(timestamp,0)
		FROM ad_messages
	`
	if len(where) > 0 {
		query += " WHERE " + strings.Join(where, " AND ")
	}
	query += " ORDER BY timestamp DESC LIMIT ?"
	args = append(args, limit)

	rows, err := m.cacheDB.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	results := make([]PeekMessageDTO, 0)
	for rows.Next() {
		var dto PeekMessageDTO
		var mediaPath string
		var isGrp, isStat, isVO, isMe, isDel int
		if err := rows.Scan(
			&dto.MessageID, &dto.ChatJID, &dto.SenderJID, &dto.SenderName,
			&dto.SourceLabel, &dto.MessageType, &dto.Text,
			&dto.Caption, &dto.OriginalText, &dto.OriginalCaption,
			&dto.QuotedMessageID, &dto.QuotedText,
			&isGrp, &isStat, &isVO, &isMe,
			&isDel, &dto.DeletedAt, &dto.RevisionCount, &dto.EditedAt,
			&dto.MediaID, &mediaPath, &dto.MimeType, &dto.FileName,
			&dto.SizeBytes, &dto.MediaStatus, &dto.FailureReason,
			&dto.ReceivedAt, &dto.Timestamp,
		); err != nil {
			continue
		}
		dto.IsGroup = isGrp != 0
		dto.IsStatus = isStat != 0
		dto.IsViewOnce = isVO != 0
		dto.IsFromMe = isMe != 0
		dto.IsDeleted = isDel != 0
		if mediaPath != "" && dto.MediaID != "" {
			if sz, vErr := ValidateMediaFile(mediaPath, 0); vErr == nil {
				dto.MediaAvailable = true
				dto.SizeBytes = sz
				if dto.MediaStatus == "" {
					dto.MediaStatus = "SAVED"
				}
			} else {
				dto.MediaAvailable = false
				if dto.MediaStatus == "" || dto.MediaStatus == "SAVED" {
					dto.MediaStatus = "UNAVAILABLE"
					dto.FailureReason = vErr.Error()
				}
			}
		} else {
			dto.MediaAvailable = false
			if dto.MediaStatus == "" {
				dto.MediaStatus = "METADATA_ONLY"
			}
		}
		results = append(results, dto)
	}
	return results, nil
}

// GetPeekStatus returns aggregated cache counts and active Peek/Anti-Edit configuration.
func (m *Manager) GetPeekStatus() PeekStatusDTO {
	cfg := m.GetConfig()
	m.cacheMu.Lock()
	mediaFiles := len(m.mediaCache)
	mediaBytes := m.totalMediaSz
	m.cacheMu.Unlock()

	dto := PeekStatusDTO{
		CachedMediaFiles: mediaFiles,
		CachedMediaBytes: mediaBytes,
		MaxCacheBytes:    maxMediaCacheBytes,
		AutoPeekViewOnce: cfg.AutoPeekViewOnce,
		ViewOnceSave:     cfg.ViewOnceSaveMedia,
		AntiEditEnabled:  cfg.AntiEditEnabled,
		AntiEditGroup:    cfg.AntiEditGroup,
		AntiEditPrivate:  cfg.AntiEditPrivate,
	}
	if m.cacheDB == nil {
		return dto
	}
	_ = m.cacheDB.QueryRow("SELECT COUNT(*) FROM ad_messages").Scan(&dto.TotalMessages)
	_ = m.cacheDB.QueryRow("SELECT COUNT(*) FROM ad_messages WHERE COALESCE(is_view_once, 0) = 1").Scan(&dto.ViewOnceCount)
	_ = m.cacheDB.QueryRow("SELECT COUNT(*) FROM ad_messages WHERE COALESCE(is_deleted, 0) = 1").Scan(&dto.DeletedCount)
	_ = m.cacheDB.QueryRow("SELECT COUNT(*) FROM ad_messages WHERE COALESCE(revision_count, 0) > 0").Scan(&dto.EditedCount)
	_ = m.cacheDB.QueryRow("SELECT COUNT(*) FROM message_revisions").Scan(&dto.RevisionCount)
	return dto
}
