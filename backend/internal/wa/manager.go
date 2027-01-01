package wa

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waCompanionReg"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"
	_ "modernc.org/sqlite"
)

type BotConfig struct {
	BotEnabled              bool   `json:"botEnabled"`
	Prefix                  string `json:"prefix"`
	AllowSelfChatCommands   bool   `json:"allowSelfChatCommands"`
	AntiDeleteEnabled       bool   `json:"antiDeleteEnabled"`
	AntiDeletePrivate       bool   `json:"antiDeletePrivate"`
	AntiDeleteGroup         bool   `json:"antiDeleteGroup"`
	AntiDeleteSaveMedia     bool   `json:"antiDeleteSaveMedia"`
	AntiDeleteTargetJid     string `json:"antiDeleteTargetJid"`
	AntiEditEnabled         bool   `json:"antiEditEnabled"`
	AntiEditPrivate         bool   `json:"antiEditPrivate"`
	AntiEditGroup           bool   `json:"antiEditGroup"`
	AntiEditNotify          bool   `json:"antiEditNotify"`
	AntiEditTargetJid       string `json:"antiEditTargetJid"`
	ViewOnceEnabled         bool   `json:"viewOnceEnabled"`
	AutoPeekViewOnce        bool   `json:"autoPeekViewOnce"`
	ViewOnceNotify          bool   `json:"viewOnceNotify"`
	ViewOnceSaveMedia       bool   `json:"viewOnceSaveMedia"`
	ViewOnceMaxSizeMb       int    `json:"viewOnceMaxSizeMb"`
	ViewOnceTargetJid       string `json:"viewOnceTargetJid"`
	StickerEnabled          bool   `json:"stickerEnabled"`
	AutoSticker             bool   `json:"autoSticker"`
	DownloaderEnabled       bool   `json:"downloaderEnabled"`
	GroupEnabled            bool   `json:"groupEnabled"`
	AiEnabled               bool   `json:"aiEnabled"`
	StickerMaxDurationSec   int    `json:"stickerMaxDurationSec"`
	StickerTargetKb         int    `json:"stickerTargetKb"`
	StickerMaxKb            int    `json:"stickerMaxKb"`
	StickerMaxFps           int    `json:"stickerMaxFps"`
	StickerWebpQuality      int    `json:"stickerWebpQuality"`
	StickerIncludeAudioOpus bool   `json:"stickerIncludeAudioOpus"`
	CompanionProfile        string `json:"companionProfile"`
}

func DefaultBotConfig() BotConfig {
	return BotConfig{
		BotEnabled:              true,
		Prefix:                  ".",
		AllowSelfChatCommands:   true,
		AntiDeleteEnabled:       true,
		AntiDeletePrivate:       true,
		AntiDeleteGroup:         true,
		AntiDeleteSaveMedia:     true,
		AntiEditEnabled:         true,
		AntiEditPrivate:         true,
		AntiEditGroup:           true,
		AntiEditNotify:          true,
		ViewOnceEnabled:         true,
		AutoPeekViewOnce:        true,
		ViewOnceNotify:          true,
		ViewOnceSaveMedia:       true,
		ViewOnceMaxSizeMb:       20,
		StickerEnabled:          true,
		AutoSticker:             false,
		DownloaderEnabled:       true,
		GroupEnabled:            true,
		AiEnabled:               true,
		StickerMaxDurationSec:   120,
		StickerTargetKb:         850,
		StickerMaxKb:            1000,
		StickerMaxFps:           15,
		StickerWebpQuality:      72,
		StickerIncludeAudioOpus: true,
		CompanionProfile:        "SAFARI_MACOS",
	}
}

var wibLocation = func() *time.Location {
	if loc, err := time.LoadLocation("Asia/Jakarta"); err == nil {
		return loc
	}
	return time.FixedZone("WIB", 7*3600)
}()

func formatWIB(ms int64, layout string) string {
	if ms <= 0 {
		ms = time.Now().UnixMilli()
	}
	return time.UnixMilli(ms).In(wibLocation).Format(layout) + " WIB"
}

type OutgoingEvent struct {
	Type              string `json:"type"`
	MessageID         string `json:"messageId,omitempty"`
	ChatJID           string `json:"chatJid,omitempty"`
	SenderJID         string `json:"senderJid,omitempty"`
	SenderName        string `json:"senderName,omitempty"`
	SourceLabel       string `json:"sourceLabel,omitempty"`
	MessageType       string `json:"messageType,omitempty"`
	Text              string `json:"text,omitempty"`
	Caption           string `json:"caption,omitempty"`
	QuotedText        string `json:"quotedText,omitempty"`
	QuotedMessageID   string `json:"quotedMessageId,omitempty"`
	QuotedMessageType string `json:"quotedMessageType,omitempty"`
	QuotedMediaID     string `json:"quotedMediaId,omitempty"`
	QuotedMimeType    string `json:"quotedMimeType,omitempty"`
	MediaID           string `json:"mediaId,omitempty"`
	MimeType          string `json:"mimeType,omitempty"`
	IsGroup           bool   `json:"isGroup,omitempty"`
	IsStatus          bool   `json:"isStatus,omitempty"`
	IsViewOnce        bool   `json:"isViewOnce,omitempty"`
	IsFromMe          bool   `json:"isFromMe,omitempty"`
	AlreadyForwarded  bool   `json:"alreadyForwarded,omitempty"`
	MediaSizeBytes    int64  `json:"mediaSizeBytes,omitempty"`
	MediaAvailable    bool   `json:"mediaAvailable,omitempty"`
	MediaStatus       string `json:"mediaStatus,omitempty"`
	FailureReason     string `json:"failureReason,omitempty"`
	FileName          string `json:"fileName,omitempty"`
	ReceivedAt        int64  `json:"receivedAt,omitempty"`
	OriginalText      string `json:"originalText,omitempty"`
	PreviousText      string `json:"previousText,omitempty"`
	NewText           string `json:"newText,omitempty"`
	RevisionNumber    int    `json:"revisionNumber,omitempty"`
	EditTimestamp     int64  `json:"editTimestamp,omitempty"`
	ProcessingStatus  string `json:"processingStatus,omitempty"`
	IsDuplicate       bool   `json:"isDuplicate,omitempty"`
	Status            string `json:"status,omitempty"`
	PairingCode       string `json:"pairingCode,omitempty"`
	JID               string `json:"jid,omitempty"`
	SelfJID           string `json:"selfJid,omitempty"`
	Reason            string `json:"reason,omitempty"`
	OriginalTimestamp int64  `json:"originalTimestamp,omitempty"`
	Timestamp         int64  `json:"timestamp"`
}

type cachedMessage struct {
	MessageID       string
	ChatJID         string
	SenderJID       string
	SenderName      string
	SourceLabel     string
	MessageType     string
	Text            string
	Caption         string
	OriginalText    string
	OriginalCaption string
	QuotedMessageID string
	QuotedText      string
	IsGroup         bool
	IsStatus        bool
	IsViewOnce      bool
	IsFromMe        bool
	IsDeleted       bool
	DeletedAt       int64
	RevisionCount   int
	EditedAt        int64
	MediaID         string
	MediaPath       string
	MimeType        string
	FileName        string
	SizeBytes       int64
	MediaStatus     string
	FailureReason   string
	ReceivedAt      int64
	Timestamp       int64
}

type cachedMedia struct {
	Path     string
	MimeType string
	FileName string
	Size     int64
	AddedAt  time.Time
}

const (
	maxCachedMessages   = 1500
	maxCacheAgeHours    = 24
	maxMediaCacheBytes  = 160 * 1024 * 1024 // 160 MiB soft cap for statuses + chats + stickers
	maxAntiDeleteSize   = 20 * 1024 * 1024  // 20 MiB cap per cached message/status video
	maxStickerInputSize = 64 * 1024 * 1024  // 64 MiB cap for up to 120s sticker source videos
)

type Manager struct {
	client    *whatsmeow.Client
	container *sqlstore.Container
	cacheDB   *sql.DB
	mu        sync.RWMutex
	cfgMu     sync.RWMutex
	config    BotConfig
	listeners map[chan OutgoingEvent]struct{}
	listMu    sync.RWMutex

	cacheDir     string
	cacheMu      sync.Mutex
	mediaCache   map[string]cachedMedia
	totalMediaSz int64

	groupNameMu sync.RWMutex
	groupNames  map[string]string

	forwardedMu    sync.Mutex
	forwardedVOIds map[string]time.Time
	quotedVOIds    map[string]time.Time

	lidCacheMu sync.RWMutex
	lidToPN    map[string]string

	pendingVOMu    sync.Mutex
	pendingVO      map[string]bool
	requestedVOIds map[string]time.Time
	pdoReqToMsgID  map[string]string
}

func NewManager(ctx context.Context, dbDSN string, tempDir string) (*Manager, error) {
	dbLog := waLog.Stdout("WA-DB", "WARN", false)

	db, err := sql.Open("sqlite", dbDSN)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)

	container := sqlstore.NewWithDB(db, "sqlite", dbLog)
	if err := container.Upgrade(ctx); err != nil {
		_ = container.Close()
		return nil, fmt.Errorf("upgrade sqlite schema: %w", err)
	}

	deviceStore, err := container.GetFirstDevice(ctx)
	if err != nil {
		_ = container.Close()
		return nil, fmt.Errorf("get first device: %w", err)
	}

	clientLog := waLog.Stdout("WA-Client", "INFO", false)
	client := whatsmeow.NewClient(deviceStore, clientLog)

	cacheDir := filepath.Join(tempDir, "wa_cache")
	_ = os.MkdirAll(cacheDir, 0o755)

	// Separate persistent SQLite cache next to nexus_wa.db (keeps 24h anti-delete & self-reply media)
	cacheDB := openPersistentCacheDB(dbDSN)

	defaultCfg := DefaultBotConfig()
	applyCompanionProfile(defaultCfg.CompanionProfile)

	m := &Manager{
		client:         client,
		container:      container,
		cacheDB:        cacheDB,
		config:         defaultCfg,
		listeners:      make(map[chan OutgoingEvent]struct{}),
		cacheDir:       cacheDir,
		mediaCache:     make(map[string]cachedMedia, 64),
		groupNames:     make(map[string]string, 32),
		forwardedVOIds: make(map[string]time.Time, 32),
		quotedVOIds:    make(map[string]time.Time, 32),
		lidToPN:        make(map[string]string, 64),
		pendingVO:      make(map[string]bool, 32),
		requestedVOIds: make(map[string]time.Time, 32),
		pdoReqToMsgID:  make(map[string]string, 32),
	}
	if cacheDB != nil {
		if persisted := m.LoadConfigFromDB(); persisted.Prefix != "" {
			m.config = persisted
			applyCompanionProfile(persisted.CompanionProfile)
		}
	}
	m.restoreMediaIndexFromDB()
	client.AddEventHandler(m.handleWhatsAppEvent)
	return m, nil
}

func openPersistentCacheDB(waDSN string) *sql.DB {
	baseDir := "."
	raw := strings.TrimPrefix(waDSN, "file:")
	if idx := strings.Index(raw, "?"); idx >= 0 {
		raw = raw[:idx]
	}
	if dir := filepath.Dir(raw); dir != "" {
		baseDir = dir
	}
	cachePath := filepath.Join(baseDir, "nexus_ad_cache.db")
	dsn := "file:" + cachePath + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		log.Printf("WARN: open anti-delete cache db failed: %v", err)
		return nil
	}
	db.SetMaxOpenConns(1)
	schema := `
	CREATE TABLE IF NOT EXISTS ad_messages (
		message_id TEXT PRIMARY KEY,
		chat_jid TEXT,
		sender_jid TEXT,
		sender_name TEXT,
		source_label TEXT,
		message_type TEXT,
		text_content TEXT,
		caption TEXT,
		is_group INTEGER,
		is_status INTEGER,
		is_view_once INTEGER DEFAULT 0,
		is_from_me INTEGER,
		media_id TEXT,
		media_path TEXT,
		mime_type TEXT,
		file_name TEXT,
		size_bytes INTEGER,
		timestamp INTEGER
	);
	CREATE INDEX IF NOT EXISTS idx_ad_ts ON ad_messages(timestamp);
	`
	if _, err := db.Exec(schema); err != nil {
		log.Printf("WARN: create anti-delete cache schema failed: %v", err)
		_ = db.Close()
		return nil
	}
	if err := ensureExtendedSchema(db); err != nil {
		log.Printf("WARN: extend cache schema failed: %v", err)
	}
	return db
}

func (m *Manager) restoreMediaIndexFromDB() {
	if m.cacheDB == nil {
		return
	}
	cutoff := time.Now().Add(-maxCacheAgeHours * time.Hour).UnixMilli()
	// Clean expired rows & orphan media files
	rowsOld, err := m.cacheDB.Query("SELECT media_path FROM ad_messages WHERE timestamp < ? AND media_path != ''", cutoff)
	if err == nil {
		for rowsOld.Next() {
			var p string
			if err := rowsOld.Scan(&p); err == nil && p != "" {
				_ = os.Remove(p)
			}
		}
		_ = rowsOld.Close()
	}
	_, _ = m.cacheDB.Exec("DELETE FROM ad_messages WHERE timestamp < ?", cutoff)

	rows, err := m.cacheDB.Query("SELECT media_id, media_path, mime_type, file_name, size_bytes, timestamp FROM ad_messages WHERE media_id != '' AND media_path != '' ORDER BY timestamp ASC")
	if err != nil {
		return
	}
	defer rows.Close()

	m.cacheMu.Lock()
	defer m.cacheMu.Unlock()
	for rows.Next() {
		var id, p, mime, fn string
		var sz, ts int64
		if err := rows.Scan(&id, &p, &mime, &fn, &sz, &ts); err != nil {
			continue
		}
		if sz, vErr := ValidateMediaFile(p, 0); vErr == nil {
			m.mediaCache[id] = cachedMedia{
				Path:     p,
				MimeType: mime,
				FileName: fn,
				Size:     sz,
				AddedAt:  time.UnixMilli(ts),
			}
			m.totalMediaSz += sz
		}
	}
	m.evictOldMediaLocked()
	log.Printf("INFO: Restored %d cached media files (%d KB) from persistent SQLite cache.", len(m.mediaCache), m.totalMediaSz/1024)
}

func normalizeCompanionProfile(profile string) string {
	switch strings.ToUpper(strings.TrimSpace(profile)) {
	case "SAFARI_MACOS", "SAFARI", "MACOS":
		return "SAFARI_MACOS"
	case "CHROME_ANDROID":
		return "CHROME_ANDROID"
	case "WINDOWS", "WINDOWS_DESKTOP", "DESKTOP":
		return "WINDOWS"
	case "ANDROID":
		return "ANDROID"
	case "CHROME", "CHROME_LINUX":
		return "CHROME"
	default:
		return "SAFARI_MACOS"
	}
}

func applyCompanionProfile(profile string) (whatsmeow.PairClientType, string) {
	switch normalizeCompanionProfile(profile) {
	case "SAFARI_MACOS":
		store.DeviceProps.Os = proto.String("Mac OS")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_SAFARI.Enum()
		return whatsmeow.PairClientSafari, "Safari (macOS)"
	case "CHROME_ANDROID":
		store.DeviceProps.Os = proto.String("Android")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_CHROME.Enum()
		return whatsmeow.PairClientChrome, "Chrome (Android)"
	case "WINDOWS":
		store.DeviceProps.Os = proto.String("Windows")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_DESKTOP.Enum()
		return whatsmeow.PairClientChrome, "Chrome (Windows)"
	case "ANDROID":
		store.DeviceProps.Os = proto.String("Android")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_ANDROID_PHONE.Enum()
		return whatsmeow.PairClientAndroid, "Android (NEXUS)"
	default:
		store.DeviceProps.Os = proto.String("Linux")
		store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_CHROME.Enum()
		return whatsmeow.PairClientChrome, "Chrome (Linux)"
	}
}

func (m *Manager) UpdateConfig(cfg BotConfig) {
	m.cfgMu.Lock()
	if strings.TrimSpace(cfg.Prefix) == "" {
		cfg.Prefix = "."
	}
	if cfg.ViewOnceMaxSizeMb <= 0 {
		cfg.ViewOnceMaxSizeMb = 20
	}
	cfg.CompanionProfile = normalizeCompanionProfile(cfg.CompanionProfile)
	applyCompanionProfile(cfg.CompanionProfile)
	m.config = cfg
	m.cfgMu.Unlock()

	if err := m.SaveConfigToDB(cfg); err != nil {
		log.Printf("WARN: persist bot_config failed: %v", err)
	}
}

func (m *Manager) GetConfig() BotConfig {
	m.cfgMu.RLock()
	defer m.cfgMu.RUnlock()
	return m.config
}

func (m *Manager) HasExistingSession() bool {
	return m.client.Store.ID != nil
}

func (m *Manager) IsConnected() bool {
	return m.client.IsConnected() && m.client.Store.ID != nil
}

func (m *Manager) JIDString() string {
	if m.client.Store.ID == nil {
		return ""
	}
	return m.client.Store.ID.String()
}

func (m *Manager) SelfJIDString() string {
	if m.client.Store.ID == nil {
		return ""
	}
	return m.client.Store.ID.ToNonAD().String()
}

func (m *Manager) resolveTargetJID(raw string) (types.JID, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || strings.EqualFold(trimmed, "self") {
		if m.client.Store.ID == nil {
			return types.EmptyJID, fmt.Errorf("WhatsApp belum terhubung")
		}
		return m.client.Store.ID.ToNonAD(), nil
	}
	normalized := normalizeUserJID(trimmed)
	parsed, err := types.ParseJID(normalized)
	if err != nil {
		return types.EmptyJID, err
	}
	if parsed.Server == types.DefaultUserServer {
		return parsed.ToNonAD(), nil
	}
	return parsed, nil
}

func (m *Manager) ConnectOnly() error {
	if m.client.IsConnected() {
		return nil
	}
	return m.client.Connect()
}

func (m *Manager) RequestPhonePairing(ctx context.Context, phone string, companionProfile string) (string, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	profile := strings.TrimSpace(companionProfile)
	if profile == "" {
		profile = m.GetConfig().CompanionProfile
	}
	profile = normalizeCompanionProfile(profile)
	pairType, pairName := applyCompanionProfile(profile)

	if m.client.Store.ID != nil {
		if !m.client.IsConnected() {
			if err := m.client.Connect(); err != nil {
				return "", false, err
			}
		}
		return "", true, nil
	}

	digits := strings.Map(func(r rune) rune {
		if r >= '0' && r <= '9' {
			return r
		}
		return -1
	}, phone)
	if len(digits) < 8 || len(digits) > 15 {
		return "", false, fmt.Errorf("invalid phone number format")
	}

	if !m.client.IsConnected() {
		if err := m.client.Connect(); err != nil {
			return "", false, fmt.Errorf("socket connect failed: %w", err)
		}
		deadline := time.Now().Add(8 * time.Second)
		for !m.client.IsConnected() && time.Now().Before(deadline) {
			time.Sleep(200 * time.Millisecond)
		}
		time.Sleep(1500 * time.Millisecond)
	}

	log.Printf("Requesting PairPhone (digits_len=%d, profile=%s, client=%s)...", len(digits), profile, pairName)
	code, err := m.client.PairPhone(ctx, digits, true, pairType, pairName)
	if err != nil {
		return "", false, fmt.Errorf("PairPhone failed: %w", err)
	}
	m.broadcast(OutgoingEvent{
		Type:        "pairing",
		PairingCode: code,
		Status:      "PAIRING",
		Timestamp:   time.Now().UnixMilli(),
	})
	return code, false, nil
}

func (m *Manager) LogoutSession(ctx context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	var err error
	if m.client.Store.ID != nil {
		err = m.client.Logout(ctx)
	}
	if err != nil || m.client.Store.ID != nil {
		m.client.Disconnect()
		_ = m.client.Store.Delete(ctx)
	}
	m.broadcast(OutgoingEvent{
		Type:      "disconnected",
		Status:    "DISCONNECTED",
		Reason:    "Session reset (logout)",
		Timestamp: time.Now().UnixMilli(),
	})
	return err
}

func (m *Manager) Disconnect() {
	m.client.Disconnect()
	m.broadcast(OutgoingEvent{
		Type:      "disconnected",
		Status:    "DISCONNECTED",
		Reason:    "Manual disconnect",
		Timestamp: time.Now().UnixMilli(),
	})
}

func (m *Manager) React(ctx context.Context, chatJIDStr, senderJIDStr, messageID, emoji string) error {
	if strings.TrimSpace(messageID) == "" || strings.TrimSpace(chatJIDStr) == "" {
		return fmt.Errorf("chatJid and messageId required")
	}
	chatJID, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	senderJID := types.EmptyJID
	if strings.TrimSpace(senderJIDStr) != "" {
		if parsed, pErr := m.resolveTargetJID(senderJIDStr); pErr == nil {
			if m.client.Store.ID != nil && parsed.ToNonAD() == m.client.Store.ID.ToNonAD() {
				senderJID = types.EmptyJID
			} else {
				senderJID = parsed
			}
		}
	}
	msg := m.client.BuildReaction(chatJID, senderJID, types.MessageID(messageID), emoji)
	_, err = m.client.SendMessage(ctx, chatJID, msg)
	return err
}

func (m *Manager) SetTyping(ctx context.Context, chatJIDStr string, composing bool) error {
	chatJID, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	state := types.ChatPresencePaused
	if composing {
		state = types.ChatPresenceComposing
	}
	return m.client.SendChatPresence(ctx, chatJID, state, types.ChatPresenceMediaText)
}

func (m *Manager) SendText(ctx context.Context, chatJIDStr, text, quotedID string) error {
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	msg := &waE2E.Message{
		Conversation: proto.String(text),
	}
	if quotedID != "" {
		msg = &waE2E.Message{
			ExtendedTextMessage: &waE2E.ExtendedTextMessage{
				Text: proto.String(text),
				ContextInfo: &waE2E.ContextInfo{
					StanzaID: proto.String(quotedID),
				},
			},
		}
	}
	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

func extractWebpDimensions(webpData []byte) (uint32, uint32) {
	if len(webpData) >= 30 &&
		string(webpData[0:4]) == "RIFF" &&
		string(webpData[8:12]) == "WEBP" &&
		string(webpData[12:16]) == "VP8X" {
		w := 1 + (uint32(webpData[24]) | (uint32(webpData[25]) << 8) | (uint32(webpData[26]) << 16))
		h := 1 + (uint32(webpData[27]) | (uint32(webpData[28]) << 8) | (uint32(webpData[29]) << 16))
		if w >= 64 && w <= 2048 && h >= 64 && h <= 2048 {
			return w, h
		}
	}
	return 512, 512
}

func (m *Manager) SendSticker(ctx context.Context, chatJIDStr string, webpData []byte, isAnimated bool, quotedID string) error {
	if len(webpData) == 0 {
		return fmt.Errorf("data sticker WebP kosong")
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}
	uploadResp, err := m.client.Upload(ctx, webpData, whatsmeow.MediaImage)
	if err != nil {
		return fmt.Errorf("upload sticker gagal: %w", err)
	}
	w, h := extractWebpDimensions(webpData)
	var ctxInfo *waE2E.ContextInfo
	if quotedID != "" {
		ctxInfo = &waE2E.ContextInfo{
			StanzaID: proto.String(quotedID),
		}
	}
	msg := &waE2E.Message{
		StickerMessage: &waE2E.StickerMessage{
			URL:           proto.String(uploadResp.URL),
			DirectPath:    proto.String(uploadResp.DirectPath),
			MediaKey:      uploadResp.MediaKey,
			Mimetype:      proto.String("image/webp"),
			FileEncSHA256: uploadResp.FileEncSHA256,
			FileSHA256:    uploadResp.FileSHA256,
			FileLength:    proto.Uint64(uploadResp.FileLength),
			Width:         proto.Uint32(w),
			Height:        proto.Uint32(h),
			IsAnimated:    proto.Bool(isAnimated),
			ContextInfo:   ctxInfo,
		},
	}
	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

// SendSoundSticker sends a native WhatsApp Sound Sticker using Message unknown field 134 -> field 1 -> field 26
// (StickerMessage with appended field 24=0, 25=emoji, 26=AudioMessage Ogg/Opus).
func (m *Manager) SendSoundSticker(
	ctx context.Context,
	chatJIDStr string,
	webpData []byte,
	oggAudioData []byte,
	audioSeconds uint32,
	isAnimated bool,
	emoji string,
	quotedID string,
) error {
	if len(webpData) == 0 {
		return fmt.Errorf("data sticker WebP kosong")
	}
	if len(oggAudioData) == 0 {
		return m.SendSticker(ctx, chatJIDStr, webpData, isAnimated, quotedID)
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return err
	}

	stkUp, err := m.client.Upload(ctx, webpData, whatsmeow.MediaImage)
	if err != nil {
		return fmt.Errorf("upload sticker webp gagal: %w", err)
	}
	audUp, err := m.client.Upload(ctx, oggAudioData, whatsmeow.MediaAudio)
	if err != nil {
		return fmt.Errorf("upload audio ogg gagal: %w", err)
	}

	w, h := extractWebpDimensions(webpData)
	var ctxInfo *waE2E.ContextInfo
	if quotedID != "" {
		ctxInfo = &waE2E.ContextInfo{
			StanzaID: proto.String(quotedID),
		}
	}

	stickerMsg := &waE2E.StickerMessage{
		URL:           proto.String(stkUp.URL),
		DirectPath:    proto.String(stkUp.DirectPath),
		MediaKey:      stkUp.MediaKey,
		Mimetype:      proto.String("image/webp"),
		FileEncSHA256: stkUp.FileEncSHA256,
		FileSHA256:    stkUp.FileSHA256,
		FileLength:    proto.Uint64(stkUp.FileLength),
		Width:         proto.Uint32(w),
		Height:        proto.Uint32(h),
		IsAnimated:    proto.Bool(isAnimated),
		ContextInfo:   ctxInfo,
	}
	stickerBytes, err := proto.Marshal(stickerMsg)
	if err != nil {
		return fmt.Errorf("marshal StickerMessage gagal: %w", err)
	}

	if audioSeconds == 0 {
		audioSeconds = 1
	}
	audioMsg := &waE2E.AudioMessage{
		URL:           proto.String(audUp.URL),
		DirectPath:    proto.String(audUp.DirectPath),
		MediaKey:      audUp.MediaKey,
		Mimetype:      proto.String("audio/ogg; codecs=opus"),
		FileEncSHA256: audUp.FileEncSHA256,
		FileSHA256:    audUp.FileSHA256,
		FileLength:    proto.Uint64(audUp.FileLength),
		Seconds:       proto.Uint32(audioSeconds),
		PTT:           proto.Bool(false),
	}
	audioBytes, err := proto.Marshal(audioMsg)
	if err != nil {
		return fmt.Errorf("marshal AudioMessage gagal: %w", err)
	}

	cleanEmoji := strings.TrimSpace(emoji)
	if cleanEmoji == "" {
		cleanEmoji = "🔊"
	}

	stickerPayload := make([]byte, len(stickerBytes), len(stickerBytes)+len(audioBytes)+32)
	copy(stickerPayload, stickerBytes)
	stickerPayload = protowire.AppendTag(stickerPayload, 24, protowire.VarintType)
	stickerPayload = protowire.AppendVarint(stickerPayload, 0)
	stickerPayload = protowire.AppendTag(stickerPayload, 25, protowire.BytesType)
	stickerPayload = protowire.AppendBytes(stickerPayload, []byte(cleanEmoji))
	stickerPayload = protowire.AppendTag(stickerPayload, 26, protowire.BytesType)
	stickerPayload = protowire.AppendBytes(stickerPayload, audioBytes)

	var innerMsg []byte
	innerMsg = protowire.AppendTag(innerMsg, 26, protowire.BytesType)
	innerMsg = protowire.AppendBytes(innerMsg, stickerPayload)

	var futureProofWrap []byte
	futureProofWrap = protowire.AppendTag(futureProofWrap, 1, protowire.BytesType)
	futureProofWrap = protowire.AppendBytes(futureProofWrap, innerMsg)

	var rawUnknown []byte
	rawUnknown = protowire.AppendTag(rawUnknown, 134, protowire.BytesType)
	rawUnknown = protowire.AppendBytes(rawUnknown, futureProofWrap)

	msg := &waE2E.Message{}
	msg.ProtoReflect().SetUnknown(protoreflect.RawFields(rawUnknown))

	_, err = m.client.SendMessage(ctx, jid, msg)
	return err
}

func (m *Manager) SendMedia(ctx context.Context, chatJIDStr string, data []byte, mimeType, caption, fileName, quotedID string, pttOverride *bool) (types.MessageID, error) {
	if len(data) == 0 {
		return "", fmt.Errorf("data media kosong")
	}
	jid, err := m.resolveTargetJID(chatJIDStr)
	if err != nil {
		return "", err
	}
	lowerMime := strings.ToLower(strings.TrimSpace(mimeType))
	if lowerMime == "" {
		lowerMime = "application/octet-stream"
	}

	var ctxInfo *waE2E.ContextInfo
	if quotedID != "" {
		ctxInfo = &waE2E.ContextInfo{
			StanzaID: proto.String(quotedID),
		}
	}

	var msg *waE2E.Message
	switch {
	case strings.HasPrefix(lowerMime, "image/webp") && strings.Contains(strings.ToLower(fileName), "sticker"):
		err := m.SendSticker(ctx, jid.String(), data, false, quotedID)
		return "", err
	case strings.HasPrefix(lowerMime, "image/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaImage)
		if err != nil {
			return "", fmt.Errorf("upload image gagal: %w", err)
		}
		msg = &waE2E.Message{
			ImageMessage: &waE2E.ImageMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				Caption:       proto.String(caption),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				ContextInfo:   ctxInfo,
			},
		}
	case strings.HasPrefix(lowerMime, "video/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaVideo)
		if err != nil {
			return "", fmt.Errorf("upload video gagal: %w", err)
		}
		msg = &waE2E.Message{
			VideoMessage: &waE2E.VideoMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				Caption:       proto.String(caption),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				ContextInfo:   ctxInfo,
			},
		}
	case strings.HasPrefix(lowerMime, "audio/"):
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaAudio)
		if err != nil {
			return "", fmt.Errorf("upload audio gagal: %w", err)
		}
		ptt := strings.Contains(lowerMime, "ogg") || strings.Contains(lowerMime, "opus")
		if pttOverride != nil {
			ptt = *pttOverride
		}
		msg = &waE2E.Message{
			AudioMessage: &waE2E.AudioMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				PTT:           proto.Bool(ptt),
				ContextInfo:   ctxInfo,
			},
		}
	default:
		up, err := m.client.Upload(ctx, data, whatsmeow.MediaDocument)
		if err != nil {
			return "", fmt.Errorf("upload document gagal: %w", err)
		}
		if fileName == "" {
			fileName = "media_nexus"
		}
		msg = &waE2E.Message{
			DocumentMessage: &waE2E.DocumentMessage{
				URL:           proto.String(up.URL),
				DirectPath:    proto.String(up.DirectPath),
				MediaKey:      up.MediaKey,
				Mimetype:      proto.String(lowerMime),
				Title:         proto.String(fileName),
				FileName:      proto.String(fileName),
				Caption:       proto.String(caption),
				FileEncSHA256: up.FileEncSHA256,
				FileSHA256:    up.FileSHA256,
				FileLength:    proto.Uint64(up.FileLength),
				ContextInfo:   ctxInfo,
			},
		}
	}

	resp, err := m.client.SendMessage(ctx, jid, msg)
	return resp.ID, err
}

func (m *Manager) GetCachedMedia(mediaID string) (path string, mimeType string, fileName string, ok bool) {
	if !isSafeMediaID(mediaID) {
		return "", "", "", false
	}
	m.cacheMu.Lock()
	entry, exists := m.mediaCache[mediaID]
	m.cacheMu.Unlock()
	if !exists {
		// Try SQLite fallback in case map evicted or reopened
		if m.cacheDB != nil {
			var p, mime, fn string
			err := m.cacheDB.QueryRow("SELECT media_path, mime_type, file_name FROM ad_messages WHERE media_id = ? LIMIT 1", mediaID).Scan(&p, &mime, &fn)
			if err == nil && p != "" {
				if _, sErr := ValidateMediaFile(p, 0); sErr == nil {
					return p, mime, fn, true
				}
			}
		}
		return "", "", "", false
	}
	if _, err := ValidateMediaFile(entry.Path, 0); err != nil {
		return "", "", "", false
	}
	return entry.Path, entry.MimeType, entry.FileName, true
}

func (m *Manager) GetCachedMediaByMessageID(msgID string) (mediaID string, path string, mimeType string, fileName string, ok bool) {
	cleanID := strings.TrimSpace(msgID)
	if cleanID == "" {
		return "", "", "", "", false
	}
	if isSafeMediaID(cleanID) {
		if p, mime, fn, found := m.GetCachedMedia(cleanID); found {
			return cleanID, p, mime, fn, true
		}
	}
	if m.cacheDB == nil {
		return "", "", "", "", false
	}
	var mid, p, mime, fn string
	err := m.cacheDB.QueryRow(`
		SELECT media_id, media_path, mime_type, file_name
		FROM ad_messages
		WHERE message_id = ? AND media_id != '' AND media_path != ''
		LIMIT 1
	`, cleanID).Scan(&mid, &p, &mime, &fn)
	if err != nil || p == "" {
		return "", "", "", "", false
	}
	if _, sErr := ValidateMediaFile(p, 0); sErr != nil {
		return "", "", "", "", false
	}
	return mid, p, mime, fn, true
}

func (m *Manager) GetLatestCachedViewOnce() (cachedMessage, bool) {
	if m.cacheDB == nil {
		return cachedMessage{}, false
	}
	var cm cachedMessage
	var isGroup, isStatus, isVO, isFromMe int
	err := m.cacheDB.QueryRow(`
		SELECT message_id, chat_jid, sender_jid, sender_name, source_label, message_type, text_content, caption,
		       is_group, is_status, COALESCE(is_view_once, 0), is_from_me, media_id, media_path, mime_type, file_name, size_bytes, timestamp
		FROM ad_messages
		WHERE COALESCE(is_view_once, 0) = 1 AND media_id != '' AND media_path != ''
		ORDER BY timestamp DESC
		LIMIT 1
	`).Scan(
		&cm.MessageID, &cm.ChatJID, &cm.SenderJID, &cm.SenderName, &cm.SourceLabel, &cm.MessageType,
		&cm.Text, &cm.Caption, &isGroup, &isStatus, &isVO, &isFromMe, &cm.MediaID, &cm.MediaPath,
		&cm.MimeType, &cm.FileName, &cm.SizeBytes, &cm.Timestamp,
	)
	if err != nil {
		return cachedMessage{}, false
	}
	if sz, sErr := ValidateMediaFile(cm.MediaPath, 0); sErr != nil {
		return cachedMessage{}, false
	} else {
		cm.SizeBytes = sz
	}
	cm.IsGroup = isGroup != 0
	cm.IsStatus = isStatus != 0
	cm.IsViewOnce = isVO != 0
	cm.IsFromMe = isFromMe != 0
	return cm, true
}

func (m *Manager) GroupAction(ctx context.Context, action, groupJIDStr string, targets []string, value string) error {
	groupJID, err := types.ParseJID(groupJIDStr)
	if err != nil {
		return err
	}
	switch action {
	case "open":
		return m.client.SetGroupAnnounce(ctx, groupJID, false)
	case "close":
		return m.client.SetGroupAnnounce(ctx, groupJID, true)
	case "setname":
		return m.client.SetGroupName(ctx, groupJID, value)
	case "setdesc":
		return m.client.SetGroupTopic(ctx, groupJID, "", "", value)
	case "kick", "add", "promote", "demote":
		var jids []types.JID
		for _, t := range targets {
			j, err := types.ParseJID(normalizeUserJID(t))
			if err != nil {
				continue
			}
			jids = append(jids, j)
		}
		if len(jids) == 0 {
			return fmt.Errorf("no valid target JIDs")
		}
		var waChange whatsmeow.ParticipantChange
		switch action {
		case "kick":
			waChange = whatsmeow.ParticipantChangeRemove
		case "add":
			waChange = whatsmeow.ParticipantChangeAdd
		case "promote":
			waChange = whatsmeow.ParticipantChangePromote
		case "demote":
			waChange = whatsmeow.ParticipantChangeDemote
		}
		_, err := m.client.UpdateGroupParticipants(ctx, groupJID, jids, waChange)
		return err
	default:
		return fmt.Errorf("unsupported group action: %s", action)
	}
}

func (m *Manager) Subscribe() chan OutgoingEvent {
	ch := make(chan OutgoingEvent, 128)
	m.listMu.Lock()
	m.listeners[ch] = struct{}{}
	m.listMu.Unlock()
	return ch
}

func (m *Manager) Unsubscribe(ch chan OutgoingEvent) {
	m.listMu.Lock()
	delete(m.listeners, ch)
	m.listMu.Unlock()
	close(ch)
}

func (m *Manager) broadcast(evt OutgoingEvent) {
	m.listMu.RLock()
	defer m.listMu.RUnlock()
	for ch := range m.listeners {
		select {
		case ch <- evt:
		default:
		}
	}
}

func (m *Manager) handleWhatsAppEvent(raw interface{}) {
	now := time.Now().UnixMilli()
	switch v := raw.(type) {
	case *events.PairSuccess:
		log.Printf("PairSuccess: %s", v.ID.String())
		m.broadcast(OutgoingEvent{Type: "pair_success", Status: "CONNECTED", JID: v.ID.String(), SelfJID: v.ID.ToNonAD().String(), Timestamp: now})
	case *events.Connected:
		m.broadcast(OutgoingEvent{Type: "connected", Status: "CONNECTED", JID: m.JIDString(), SelfJID: m.SelfJIDString(), Timestamp: now})
	case *events.Disconnected:
		m.broadcast(OutgoingEvent{Type: "disconnected", Status: "DISCONNECTED", Reason: "Socket closed", Timestamp: now})
	case *events.UndecryptableMessage:
		go m.handleUndecryptableMessage(v)
	case *events.Message:
		m.dispatchMessageEvent(v)
	}
}

type extractedMedia struct {
	msgType       string
	caption       string
	mimeType      string
	fileName      string
	sizeBytes     int64
	downloadable  whatsmeow.DownloadableMessage
	ctxInfo       *waE2E.ContextInfo
	text          string
	mediaViewOnce bool
	hasURL        bool
	hasDirectPath bool
	hasMediaKey   bool
	jpegThumbnail []byte
}

func unwrapMessage(root *waE2E.Message) (*waE2E.Message, bool) {
	cur := root
	isVO := false
	for i := 0; i < 10 && cur != nil; i++ {
		if dsm := cur.GetDeviceSentMessage(); dsm != nil && dsm.GetMessage() != nil {
			cur = dsm.GetMessage()
			continue
		}
		if vo := cur.GetViewOnceMessage(); vo != nil && vo.GetMessage() != nil {
			isVO = true
			cur = vo.GetMessage()
			continue
		}
		if vo2 := cur.GetViewOnceMessageV2(); vo2 != nil && vo2.GetMessage() != nil {
			isVO = true
			cur = vo2.GetMessage()
			continue
		}
		if vo2e := cur.GetViewOnceMessageV2Extension(); vo2e != nil && vo2e.GetMessage() != nil {
			isVO = true
			cur = vo2e.GetMessage()
			continue
		}
		if eph := cur.GetEphemeralMessage(); eph != nil && eph.GetMessage() != nil {
			cur = eph.GetMessage()
			continue
		}
		if ed := cur.GetEditedMessage(); ed != nil && ed.GetMessage() != nil {
			cur = ed.GetMessage()
			continue
		}
		if dwc := cur.GetDocumentWithCaptionMessage(); dwc != nil && dwc.GetMessage() != nil {
			cur = dwc.GetMessage()
			continue
		}
		if acm := cur.GetAssociatedChildMessage(); acm != nil && acm.GetMessage() != nil {
			cur = acm.GetMessage()
			continue
		}
		break
	}
	return cur, isVO
}

func formatPollCreationText(poll *waE2E.PollCreationMessage) string {
	if poll == nil {
		return ""
	}
	name := strings.TrimSpace(poll.GetName())
	var sb strings.Builder
	sb.WriteString("📊 Poll")
	if name != "" {
		sb.WriteString(": ")
		sb.WriteString(name)
	}
	for _, opt := range poll.GetOptions() {
		optName := strings.TrimSpace(opt.GetOptionName())
		if optName != "" {
			sb.WriteString("\n• ")
			sb.WriteString(optName)
		}
	}
	return sb.String()
}

func extractMessageDetails(msg *waE2E.Message) extractedMedia {
	res := extractedMedia{msgType: "TEXT"}
	if msg == nil {
		return res
	}
	if txt := msg.GetConversation(); txt != "" {
		res.text = txt
	}
	if ext := msg.GetExtendedTextMessage(); ext != nil {
		if res.text == "" {
			res.text = ext.GetText()
		}
		res.ctxInfo = ext.GetContextInfo()
	}
	switch {
	case msg.GetImageMessage() != nil:
		img := msg.GetImageMessage()
		res.msgType = "IMAGE"
		res.caption = img.GetCaption()
		res.mimeType = img.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "image/jpeg"
		}
		res.sizeBytes = int64(img.GetFileLength())
		res.ctxInfo = img.GetContextInfo()
		res.mediaViewOnce = img.GetViewOnce()
		res.hasURL = img.GetURL() != ""
		res.hasDirectPath = img.GetDirectPath() != ""
		res.hasMediaKey = len(img.GetMediaKey()) > 0
		res.jpegThumbnail = img.GetJPEGThumbnail()
		if res.hasURL || res.hasDirectPath {
			res.downloadable = img
		}
	case msg.GetVideoMessage() != nil:
		vid := msg.GetVideoMessage()
		res.msgType = "VIDEO"
		res.caption = vid.GetCaption()
		res.mimeType = vid.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "video/mp4"
		}
		res.sizeBytes = int64(vid.GetFileLength())
		res.ctxInfo = vid.GetContextInfo()
		res.mediaViewOnce = vid.GetViewOnce()
		res.hasURL = vid.GetURL() != ""
		res.hasDirectPath = vid.GetDirectPath() != ""
		res.hasMediaKey = len(vid.GetMediaKey()) > 0
		res.jpegThumbnail = vid.GetJPEGThumbnail()
		if res.hasURL || res.hasDirectPath {
			res.downloadable = vid
		}
	case msg.GetPtvMessage() != nil:
		ptv := msg.GetPtvMessage()
		res.msgType = "VIDEO"
		res.caption = ptv.GetCaption()
		res.mimeType = ptv.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "video/mp4"
		}
		res.sizeBytes = int64(ptv.GetFileLength())
		res.ctxInfo = ptv.GetContextInfo()
		res.mediaViewOnce = ptv.GetViewOnce()
		res.hasURL = ptv.GetURL() != ""
		res.hasDirectPath = ptv.GetDirectPath() != ""
		res.hasMediaKey = len(ptv.GetMediaKey()) > 0
		res.jpegThumbnail = ptv.GetJPEGThumbnail()
		if res.hasURL || res.hasDirectPath {
			res.downloadable = ptv
		}
	case msg.GetAudioMessage() != nil:
		aud := msg.GetAudioMessage()
		res.msgType = "AUDIO"
		res.mimeType = aud.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "audio/ogg; codecs=opus"
		}
		res.sizeBytes = int64(aud.GetFileLength())
		res.ctxInfo = aud.GetContextInfo()
		res.mediaViewOnce = aud.GetViewOnce()
		res.hasURL = aud.GetURL() != ""
		res.hasDirectPath = aud.GetDirectPath() != ""
		res.hasMediaKey = len(aud.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
			res.downloadable = aud
		}
	case msg.GetStickerMessage() != nil:
		stk := msg.GetStickerMessage()
		res.msgType = "STICKER"
		res.mimeType = stk.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "image/webp"
		}
		res.sizeBytes = int64(stk.GetFileLength())
		res.ctxInfo = stk.GetContextInfo()
		res.hasURL = stk.GetURL() != ""
		res.hasDirectPath = stk.GetDirectPath() != ""
		res.hasMediaKey = len(stk.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
			res.downloadable = stk
		}
	case msg.GetDocumentMessage() != nil:
		doc := msg.GetDocumentMessage()
		res.msgType = "DOCUMENT"
		res.caption = doc.GetCaption()
		res.fileName = doc.GetFileName()
		res.mimeType = doc.GetMimetype()
		if res.mimeType == "" {
			res.mimeType = "application/octet-stream"
		}
		res.sizeBytes = int64(doc.GetFileLength())
		res.ctxInfo = doc.GetContextInfo()
		res.hasURL = doc.GetURL() != ""
		res.hasDirectPath = doc.GetDirectPath() != ""
		res.hasMediaKey = len(doc.GetMediaKey()) > 0
		if res.hasURL || res.hasDirectPath {
			res.downloadable = doc
		}
	case msg.GetPollCreationMessage() != nil || msg.GetPollCreationMessageV2() != nil || msg.GetPollCreationMessageV3() != nil:
		poll := msg.GetPollCreationMessage()
		if poll == nil {
			poll = msg.GetPollCreationMessageV2()
		}
		if poll == nil {
			poll = msg.GetPollCreationMessageV3()
		}
		res.msgType = "POLL"
		res.text = formatPollCreationText(poll)
		res.ctxInfo = poll.GetContextInfo()
	}
	return res
}

func (m *Manager) resolveCanonicalJID(ctx context.Context, jid, alt types.JID) types.JID {
	if jid.IsEmpty() {
		return alt
	}
	if jid.Server == types.DefaultUserServer {
		return jid
	}
	if !alt.IsEmpty() && alt.Server == types.DefaultUserServer {
		m.cacheLIDMapping(jid, alt)
		return alt
	}
	if jid.Server == types.HiddenUserServer {
		key := jid.ToNonAD().String()
		m.lidCacheMu.RLock()
		if cached, ok := m.lidToPN[key]; ok {
			m.lidCacheMu.RUnlock()
			if parsed, err := types.ParseJID(cached); err == nil {
				return parsed
			}
		} else {
			m.lidCacheMu.RUnlock()
		}
		if m.client != nil && m.client.Store != nil && m.client.Store.LIDs != nil {
			lookupCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
			pn, err := m.client.Store.LIDs.GetPNForLID(lookupCtx, jid.ToNonAD())
			cancel()
			if err == nil && !pn.IsEmpty() {
				m.cacheLIDMapping(jid, pn)
				return pn
			}
		}
	}
	return jid
}

func (m *Manager) cacheLIDMapping(lid, pn types.JID) {
	if lid.IsEmpty() || pn.IsEmpty() {
		return
	}
	m.lidCacheMu.Lock()
	if m.lidToPN == nil {
		m.lidToPN = make(map[string]string, 64)
	}
	if len(m.lidToPN) > 512 {
		m.lidToPN = make(map[string]string, 64)
	}
	m.lidToPN[lid.ToNonAD().String()] = pn.ToNonAD().String()
	m.lidCacheMu.Unlock()
}

func (m *Manager) isSelfChatJID(chat, alt types.JID) bool {
	if m.client == nil || m.client.Store == nil || m.client.Store.ID == nil {
		return false
	}
	selfUser := m.client.Store.ID.User
	if selfUser == "" {
		return false
	}
	if chat.User == selfUser {
		return true
	}
	if !alt.IsEmpty() && alt.User == selfUser {
		return true
	}
	resolved := m.resolveCanonicalJID(context.Background(), chat, alt)
	return resolved.User == selfUser
}

func (m *Manager) markQuotedVODedup(stanzaID string) bool {
	id := strings.TrimSpace(stanzaID)
	if id == "" {
		return false
	}
	now := time.Now()
	m.forwardedMu.Lock()
	defer m.forwardedMu.Unlock()
	if m.quotedVOIds == nil {
		m.quotedVOIds = make(map[string]time.Time, 32)
	}
	if prev, ok := m.quotedVOIds[id]; ok && now.Sub(prev) < 10*time.Minute {
		return false
	}
	m.quotedVOIds[id] = now
	if len(m.quotedVOIds) > 300 {
		cutoff := now.Add(-15 * time.Minute)
		for k, t := range m.quotedVOIds {
			if t.Before(cutoff) {
				delete(m.quotedVOIds, k)
			}
		}
	}
	return true
}

func (m *Manager) resolveSourceLabel(chatJID types.JID, isGroup bool) (label string, isStatus bool) {
	if chatJID.String() == "status@broadcast" {
		return "Status WA (Story)", true
	}
	if isGroup || chatJID.Server == types.GroupServer {
		name := m.lookupGroupName(chatJID)
		if name != "" {
			return fmt.Sprintf("Grup (%s)", name), false
		}
		return "Grup WhatsApp", false
	}
	return "Chat Pribadi", false
}

func (m *Manager) lookupGroupName(groupJID types.JID) string {
	key := groupJID.String()
	m.groupNameMu.RLock()
	if name, ok := m.groupNames[key]; ok {
		m.groupNameMu.RUnlock()
		return name
	}
	m.groupNameMu.RUnlock()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	info, err := m.client.GetGroupInfo(ctx, groupJID)
	if err != nil || info == nil || strings.TrimSpace(info.Name) == "" {
		return ""
	}
	m.groupNameMu.Lock()
	m.groupNames[key] = info.Name
	m.groupNameMu.Unlock()
	return info.Name
}

func (m *Manager) markForwardedVO(id types.MessageID) {
	if id == "" {
		return
	}
	m.forwardedMu.Lock()
	defer m.forwardedMu.Unlock()
	m.forwardedVOIds[string(id)] = time.Now()
	if len(m.forwardedVOIds) > 200 {
		cutoff := time.Now().Add(-30 * time.Minute)
		for k, t := range m.forwardedVOIds {
			if t.Before(cutoff) {
				delete(m.forwardedVOIds, k)
			}
		}
	}
}

func (m *Manager) isForwardedVO(id string) bool {
	m.forwardedMu.Lock()
	defer m.forwardedMu.Unlock()
	_, ok := m.forwardedVOIds[id]
	return ok
}

func (m *Manager) dispatchMessageEvent(v *events.Message) {
	if v.Message == nil && v.RawMessage == nil {
		return
	}
	wasRequestedVO := false
	origResendVO := ""
	// Mark PDO resend resolved if this matches a pending ViewOnce unavailable request
	if v.Info.ID != "" {
		m.resolvePendingVO(v.Info.ID)
		if m.consumeRequestedVO(v.Info.ID) {
			wasRequestedVO = true
		}
	}
	if v.UnavailableRequestID != "" {
		origVO := m.consumePDORequest(v.UnavailableRequestID)
		log.Printf("INFO: Unavailable PDO resend arrived (reqID=%s, origID=%s, msgID=%s, chat=%s)", v.UnavailableRequestID, origVO, v.Info.ID, v.Info.Chat)
		m.resolvePendingVO(v.UnavailableRequestID)
		if origVO != "" {
			origResendVO = origVO
			m.resolvePendingVO(origVO)
			m.consumeRequestedVO(origVO)
		}
		if m.consumeRequestedVO(v.UnavailableRequestID) {
			wasRequestedVO = true
		}
		wasRequestedVO = true
	}

	// Skip echo of our own forwarded ViewOnce copies
	if m.isForwardedVO(v.Info.ID) {
		return
	}

	cfg := m.GetConfig()
	now := v.Info.Timestamp.UnixMilli()
	if now <= 0 {
		now = time.Now().UnixMilli()
	}

	innerMsg, unwrappedVO := unwrapMessage(v.Message)
	rawInner, rawUnwrappedVO := unwrapMessage(v.RawMessage)
	if innerMsg == nil {
		innerMsg = rawInner
	}

	// Check ProtocolMessage REVOKE (Anti-Delete) & MESSAGE_EDIT (Anti-Edit) across Message and RawMessage
	pm := innerMsg.GetProtocolMessage()
	if pm == nil && v.Message != nil {
		pm = v.Message.GetProtocolMessage()
	}
	if pm == nil && rawInner != nil {
		pm = rawInner.GetProtocolMessage()
	}
	if pm == nil && v.RawMessage != nil {
		pm = v.RawMessage.GetProtocolMessage()
	}
	if pm != nil {
		switch pm.GetType() {
		case waE2E.ProtocolMessage_REVOKE:
			if !cfg.AntiDeleteEnabled {
				return
			}
			revokedID := pm.GetKey().GetID()
			go m.handleRevoke(cfg, v, revokedID, now)
			return
		case waE2E.ProtocolMessage_MESSAGE_EDIT:
			if !cfg.AntiEditEnabled {
				return
			}
			log.Printf("[ANTI-EDIT] Edit event detected (id=%s, chat=%s, isGroup=%v)", pm.GetKey().GetID(), v.Info.Chat, v.Info.IsGroup)
			go m.handleMessageEdit(cfg, v, pm, now)
			return
		}
	}

	// Fallback: handle standalone EditedMessage wrapper (when ProtocolMessage isn't populated directly)
	if v.Message != nil && v.Message.GetEditedMessage() != nil && cfg.AntiEditEnabled {
		if innerPM := v.Message.GetEditedMessage().GetMessage().GetProtocolMessage(); innerPM != nil && innerPM.GetType() == waE2E.ProtocolMessage_MESSAGE_EDIT {
			log.Printf("[ANTI-EDIT] Edit event detected via EditedMessage wrapper (id=%s)", innerPM.GetKey().GetID())
			go m.handleMessageEdit(cfg, v, innerPM, now)
			return
		}
	}

	// Decrypt SecretEncryptedMessage_MESSAGE_EDIT (used by modern WhatsApp mobile clients for edits)
	if cfg.AntiEditEnabled {
		var sem *waE2E.SecretEncryptedMessage
		if v.Message != nil {
			sem = v.Message.GetSecretEncryptedMessage()
		}
		if sem == nil && innerMsg != nil {
			sem = innerMsg.GetSecretEncryptedMessage()
		}
		if sem == nil && v.RawMessage != nil {
			sem = v.RawMessage.GetSecretEncryptedMessage()
		}
		if sem == nil && rawInner != nil {
			sem = rawInner.GetSecretEncryptedMessage()
		}
		if sem != nil && (sem.GetSecretEncType() == waE2E.SecretEncryptedMessage_MESSAGE_EDIT || sem.GetSecretEncType() == waE2E.SecretEncryptedMessage_EVENT_EDIT) {
			log.Printf("[ANTI-EDIT] Secret encrypted edit event detected (type=%v, target=%s, chat=%s, isGroup=%v)", sem.GetSecretEncType(), sem.GetTargetMessageKey().GetID(), v.Info.Chat, v.Info.IsGroup)
			go m.handleSecretEncryptedEdit(cfg, v, sem, now)
			return
		}
	}

	details := extractMessageDetails(innerMsg)
	rawDetails := extractMessageDetails(rawInner)

	// If unwrapped Message lacks media but RawMessage has it, prefer RawMessage details
	if details.downloadable == nil && rawDetails.downloadable != nil {
		details = rawDetails
	}
	if details.ctxInfo == nil && rawDetails.ctxInfo != nil {
		details.ctxInfo = rawDetails.ctxInfo
	}

	// Detect ViewOnce across ALL WhatsApp MD formats + late PDO resends
	isViewOnce := v.IsViewOnce || v.IsViewOnceV2 || v.IsViewOnceV2Extension ||
		unwrappedVO || rawUnwrappedVO ||
		details.mediaViewOnce || rawDetails.mediaViewOnce ||
		(wasRequestedVO && details.downloadable != nil)

	resolvedSender := m.resolveCanonicalJID(context.Background(), v.Info.Sender, v.Info.SenderAlt)
	senderName := strings.TrimSpace(v.Info.PushName)
	if senderName == "" {
		senderName = resolvedSender.User
	}
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	sourceLabel, isStatus := m.resolveSourceLabel(v.Info.Chat, v.Info.IsGroup)
	log.Printf("[PEEK] Incoming message detected (id=%s, type=%s, vo=%v, from=%s, chat=%s)",
		v.Info.ID, details.msgType, isViewOnce, senderName, sourceLabel)

	if isViewOnce {
		log.Printf("[PEEK] View Once wrapper detected (id=%s, type=%s, from=%s, source=%s, isFromMe=%v, pdo=%v, flags=[vo=%v,v2=%v,v2e=%v,wrap=%v,rawWrap=%v,mediaVO=%v], url=%v, dp=%v, key=%v, len=%d)",
			v.Info.ID, details.msgType, senderName, sourceLabel, v.Info.IsFromMe, wasRequestedVO,
			v.IsViewOnce, v.IsViewOnceV2, v.IsViewOnceV2Extension, unwrappedVO, rawUnwrappedVO, details.mediaViewOnce,
			details.hasURL, details.hasDirectPath, details.hasMediaKey, details.sizeBytes)
		if cfg.ViewOnceEnabled {
			go m.handleViewOnce(cfg, v, details, senderName, sourceLabel, isStatus, now, origResendVO)
			return
		}
	}

	// Ignore our own bot reaction / bot formatted echo messages
	cmdText := strings.TrimSpace(details.text)
	if cmdText == "" {
		cmdText = strings.TrimSpace(details.caption)
	}
	isCommand := cfg.BotEnabled &&
		strings.HasPrefix(cmdText, cfg.Prefix) &&
		!strings.HasPrefix(cmdText, "[ANTI-DELETE]") &&
		!strings.HasPrefix(cmdText, "[ANTI-EDIT]") &&
		!strings.HasPrefix(cmdText, "ANTI EDIT DETECTED") &&
		!strings.HasPrefix(cmdText, "[PEEK]") &&
		!strings.HasPrefix(cmdText, "[PEEK QUOTED]") &&
		!strings.HasPrefix(cmdText, "[VIEWONCE]")

	// Extract quoted metadata early so it is also stored in SQLite
	var quotedStanzaID, quotedMetaText string
	if details.ctxInfo != nil {
		quotedStanzaID = details.ctxInfo.GetStanzaID()
		if details.ctxInfo.GetQuotedMessage() != nil {
			qInner, _ := unwrapMessage(details.ctxInfo.GetQuotedMessage())
			qDetails := extractMessageDetails(qInner)
			quotedMetaText = strings.TrimSpace(qDetails.text)
			if quotedMetaText == "" {
				quotedMetaText = strings.TrimSpace(qDetails.caption)
			}
		}
	}

	// Check if media for this message ID is already cached cleanly (prevents duplicate downloads on resend)
	var mediaID, mediaPath, mediaStatus, failureReason string
	var mediaSize int64 = details.sizeBytes
	receivedAt := time.Now().UnixMilli()
	if v.Info.ID != "" && details.downloadable != nil {
		if existingMID, existingPath, _, _, found := m.GetCachedMediaByMessageID(v.Info.ID); found {
			mediaID = existingMID
			mediaPath = existingPath
			if sz, vErr := ValidateMediaFile(existingPath, 0); vErr == nil {
				mediaSize = sz
			}
			mediaStatus = "SAVED"
			log.Printf("[PEEK] Duplicate event ignored for media download (id=%s, mediaId=%s)", v.Info.ID, existingMID)
		}
	}

	// Always cache recent media (including IsFromMe & incoming videos up to 64 MB when StickerEnabled) so replying .stiker / .peek works reliably
	shouldCacheForSelfReply := v.Info.IsFromMe && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxStickerInputSize)
	shouldCacheForStickerReply := cfg.StickerEnabled && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxStickerInputSize)
	shouldCacheForAntiDelete := cfg.AntiDeleteEnabled && cfg.AntiDeleteSaveMedia && !v.Info.IsFromMe &&
		((isStatus) || (v.Info.IsGroup && cfg.AntiDeleteGroup) || (!v.Info.IsGroup && cfg.AntiDeletePrivate)) &&
		details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxAntiDeleteSize)
	shouldCacheForPeek := cfg.ViewOnceEnabled && cfg.ViewOnceSaveMedia && details.downloadable != nil &&
		(details.sizeBytes == 0 || details.sizeBytes <= int64(cfg.ViewOnceMaxSizeMb)*1024*1024)
	isCmdWithMedia := isCommand && details.downloadable != nil && (details.sizeBytes == 0 || details.sizeBytes <= maxStickerInputSize)

	if mediaID == "" && (shouldCacheForSelfReply || shouldCacheForStickerReply || shouldCacheForAntiDelete || shouldCacheForPeek || isCmdWithMedia) {
		log.Printf("[PEEK] Media download started (id=%s, type=%s)", v.Info.ID, details.msgType)
		if id, p, data, err := m.downloadAndCache(details.downloadable, details.mimeType, details.fileName, details.sizeBytes); err == nil {
			mediaID = id
			mediaPath = p
			mediaSize = int64(len(data))
			mediaStatus = "SAVED"
			log.Printf("[PEEK] Media saved successfully (id=%s, mediaId=%s, bytes=%d)", v.Info.ID, id, len(data))
		} else {
			mediaStatus = "FAILED"
			failureReason = err.Error()
			log.Printf("[PEEK] Media unavailable (id=%s, type=%s, err=%v)", v.Info.ID, details.msgType, err)
		}
	} else if mediaID == "" && details.msgType != "TEXT" {
		if details.downloadable == nil {
			mediaStatus = "UNAVAILABLE"
			failureReason = "Payload media (URL/DirectPath) tidak disertakan oleh WhatsApp"
		} else {
			mediaStatus = "METADATA_ONLY"
		}
	} else if mediaID == "" {
		mediaStatus = "METADATA_ONLY"
	}

	// Persist message metadata independently for Anti-Delete, Anti-Edit, and Peek
	shouldPersistForAntiEdit := cfg.AntiEditEnabled && ((isStatus) || (v.Info.IsGroup && cfg.AntiEditGroup) || (!v.Info.IsGroup && cfg.AntiEditPrivate))
	if v.Info.ID != "" && (cfg.AntiDeleteEnabled || shouldPersistForAntiEdit || cfg.ViewOnceEnabled || shouldCacheForSelfReply || shouldCacheForStickerReply || mediaID != "") {
		m.putCachedMessage(cachedMessage{
			MessageID:       v.Info.ID,
			ChatJID:         v.Info.Chat.String(),
			SenderJID:       resolvedSender.String(),
			SenderName:      senderName,
			SourceLabel:     sourceLabel,
			MessageType:     details.msgType,
			Text:            details.text,
			Caption:         details.caption,
			OriginalText:    details.text,
			OriginalCaption: details.caption,
			QuotedMessageID: quotedStanzaID,
			QuotedText:      quotedMetaText,
			IsGroup:         v.Info.IsGroup,
			IsStatus:        isStatus,
			IsViewOnce:      isViewOnce,
			IsFromMe:        v.Info.IsFromMe,
			MediaID:         mediaID,
			MediaPath:       mediaPath,
			MimeType:        details.mimeType,
			FileName:        details.fileName,
			SizeBytes:       mediaSize,
			MediaStatus:     mediaStatus,
			FailureReason:   failureReason,
			ReceivedAt:      receivedAt,
			Timestamp:       now,
		})
		log.Printf("[PEEK] Metadata stored (id=%s, type=%s, vo=%v, mediaStatus=%s)", v.Info.ID, details.msgType, isViewOnce, mediaStatus)
	}

	// Filter self-chat / own messages when AllowSelfChatCommands is explicitly disabled
	if v.Info.IsFromMe && !cfg.AllowSelfChatCommands {
		return
	}

	// Instant hourglass reaction underneath command message while bot processes!
	if isCommand {
		go func(chat, sender types.JID, msgID string) {
			ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
			defer cancel()
			senderStr := sender.String()
			if v.Info.IsFromMe {
				senderStr = ""
			}
			_ = m.React(ctx, chat.String(), senderStr, msgID, "⏳")
			_ = m.SetTyping(ctx, chat.String(), true)
		}(v.Info.Chat, v.Info.Sender, v.Info.ID)
	}

	// Extract quoted message media (for replying .sticker / .stiker / .toimg / .peek / .vv / .viewonce)
	var quotedID, quotedText, quotedType, quotedMediaID, quotedMime, quotedErr string
	if details.ctxInfo != nil {
		quotedID = details.ctxInfo.GetStanzaID()
		var qDetails extractedMedia
		var isQVO bool
		if details.ctxInfo.GetQuotedMessage() != nil {
			qInner, qUnwrappedVO := unwrapMessage(details.ctxInfo.GetQuotedMessage())
			qDetails = extractMessageDetails(qInner)
			isQVO = qUnwrappedVO || qDetails.mediaViewOnce
			quotedType = qDetails.msgType
			quotedText = strings.TrimSpace(qDetails.text)
			if quotedText == "" {
				quotedText = strings.TrimSpace(qDetails.caption)
			}
			quotedMime = qDetails.mimeType

			// 1) Try downloading directly from quoted protobuf (even if FileLength == 0)
			if isCommand && qDetails.downloadable != nil && (qDetails.sizeBytes == 0 || qDetails.sizeBytes <= maxStickerInputSize) {
				if id, p, data, err := m.downloadAndCache(qDetails.downloadable, qDetails.mimeType, qDetails.fileName, qDetails.sizeBytes); err == nil {
					quotedMediaID = id
					log.Printf("[PEEK] Quoted media downloaded directly (stanza=%s, type=%s, vo=%v, mediaId=%s, bytes=%d)", quotedID, qDetails.msgType, isQVO, id, len(data))
					if quotedID != "" {
						m.putCachedMessage(cachedMessage{
							MessageID:       quotedID,
							ChatJID:         v.Info.Chat.String(),
							SenderJID:       resolvedSender.String(),
							SenderName:      senderName,
							SourceLabel:     sourceLabel,
							MessageType:     qDetails.msgType,
							Text:            qDetails.text,
							Caption:         qDetails.caption,
							OriginalText:    qDetails.text,
							OriginalCaption: qDetails.caption,
							IsGroup:         v.Info.IsGroup,
							IsStatus:        isStatus,
							IsViewOnce:      isQVO,
							IsFromMe:        false,
							MediaID:         id,
							MediaPath:       p,
							MimeType:        qDetails.mimeType,
							FileName:        qDetails.fileName,
							SizeBytes:       int64(len(data)),
							MediaStatus:     "SAVED",
							ReceivedAt:      receivedAt,
							Timestamp:       now,
						})
					}
					if isQVO {
						m.broadcast(OutgoingEvent{
							Type:             "view_once",
							MessageID:        quotedID,
							ChatJID:          v.Info.Chat.String(),
							SenderJID:        resolvedSender.String(),
							SenderName:       senderName,
							SourceLabel:      sourceLabel,
							MessageType:      qDetails.msgType,
							Text:             qDetails.text,
							Caption:          qDetails.caption,
							MediaID:          id,
							MimeType:         qDetails.mimeType,
							FileName:         qDetails.fileName,
							IsGroup:          v.Info.IsGroup,
							IsStatus:         isStatus,
							IsViewOnce:       true,
							IsFromMe:         false,
							AlreadyForwarded: false,
							MediaSizeBytes:   int64(len(data)),
							MediaAvailable:   true,
							MediaStatus:      "SAVED",
							ReceivedAt:       receivedAt,
							SelfJID:          m.SelfJIDString(),
							Timestamp:        now,
						})
					}
				} else {
					quotedErr = fmt.Sprintf("Unduhan media kutipan gagal (%v)", err)
					log.Printf("[PEEK] Media unavailable for quoted stanza=%s type=%s err=%v", quotedID, qDetails.msgType, err)
				}
			} else if isCommand && isQVO && qDetails.downloadable == nil {
				log.Printf("[PEEK] Quoted ViewOnce stub has no downloadable payload (stanza=%s, type=%s, hasURL=%v, hasDP=%v, hasKey=%v, thumbBytes=%d)",
					quotedID, qDetails.msgType, qDetails.hasURL, qDetails.hasDirectPath, qDetails.hasMediaKey, len(qDetails.jpegThumbnail))
			} else if !isCommand && cfg.ViewOnceEnabled && cfg.AutoPeekViewOnce && cfg.ViewOnceSaveMedia &&
				!m.isSelfChatJID(v.Info.Chat, v.Info.RecipientAlt) &&
				qDetails.downloadable != nil && qDetails.hasMediaKey {
				maxVOBytes := int64(cfg.ViewOnceMaxSizeMb) * 1024 * 1024
				if maxVOBytes <= 0 {
					maxVOBytes = 20 * 1024 * 1024
				}
				if (qDetails.sizeBytes == 0 || qDetails.sizeBytes <= maxVOBytes) && m.markQuotedVODedup(quotedID) {
					go m.watchQuotedMedia(cfg, v, quotedID, qDetails, isQVO, senderName, sourceLabel, isStatus, now)
				}
			}
		}

		// 2) Fallback: lookup in persistent SQLite cache (fixes ViewOnce & self-chat where WA strips URL/DirectPath!)
		if quotedMediaID == "" && quotedID != "" {
			if cm, ok := m.getCachedMessage(quotedID); ok {
				if cm.MediaID != "" {
					if _, _, _, exists := m.GetCachedMedia(cm.MediaID); exists {
						quotedMediaID = cm.MediaID
						quotedErr = ""
						if quotedType == "" || quotedType == "TEXT" {
							quotedType = cm.MessageType
						}
						if quotedMime == "" {
							quotedMime = cm.MimeType
						}
						log.Printf("INFO: Quoted media resolved from cache (stanza=%s, type=%s, mediaId=%s)", quotedID, quotedType, quotedMediaID)
					}
				}
				if quotedText == "" {
					quotedText = strings.TrimSpace(cm.Text)
					if quotedText == "" {
						quotedText = strings.TrimSpace(cm.Caption)
					}
				}
			} else if isCommand {
				log.Printf("WARN: quoted stanza %s not found in cache for command %s", quotedID, cmdText)
			}
		}

		// 3) On-demand PDO resend when user explicitly replies .peek / .vv / .viewonce to an uncached/locked ViewOnce bubble
		cmdWord := ""
		if isCommand {
			fields := strings.Fields(strings.ToLower(strings.TrimPrefix(cmdText, cfg.Prefix)))
			if len(fields) > 0 {
				cmdWord = fields[0]
			}
		}
		isPeekCmd := cmdWord == "peek" || cmdWord == "vv" || cmdWord == "viewonce"
		if isPeekCmd && quotedMediaID == "" && quotedID != "" && m.client.Store.ID != nil {
			participantJID := v.Info.Chat
			if pStr := strings.TrimSpace(details.ctxInfo.GetParticipant()); pStr != "" {
				if parsed, pErr := types.ParseJID(pStr); pErr == nil {
					participantJID = parsed
				}
			} else if !v.Info.IsGroup && !m.isSelfChatJID(v.Info.Chat, v.Info.RecipientAlt) {
				participantJID = m.resolveCanonicalJID(context.Background(), v.Info.Chat, v.Info.RecipientAlt)
			}
			m.recordRequestedVO(quotedID)
			reqCtx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
			reqMsg := m.client.BuildUnavailableMessageRequest(v.Info.Chat, participantJID, quotedID)
			resp, pdoErr := m.client.SendPeerMessage(reqCtx, reqMsg)
			cancel()
			pdoStatus := ""
			if pdoErr == nil {
				m.recordPDORequest(resp.ID, quotedID)
				pdoStatus = "PDO resend diminta, namun HP utama tidak mengembalikan media (ViewOnce kemungkinan sudah dibuka/kedaluwarsa)."
				log.Printf("INFO: On-demand .%s PDO resend requested (reqID=%s, stanza=%s)", cmdWord, resp.ID, quotedID)
				for waitIdx := 0; waitIdx < 12; waitIdx++ {
					time.Sleep(450 * time.Millisecond)
					if cm, ok := m.getCachedMessage(quotedID); ok && cm.MediaID != "" {
						if _, _, _, exists := m.GetCachedMedia(cm.MediaID); exists {
							quotedMediaID = cm.MediaID
							quotedErr = ""
							pdoStatus = ""
							if quotedType == "" || quotedType == "TEXT" {
								quotedType = cm.MessageType
							}
							if quotedMime == "" {
								quotedMime = cm.MimeType
							}
							log.Printf("INFO: On-demand .%s PDO resend succeeded (stanza=%s, mediaId=%s)", cmdWord, quotedID, quotedMediaID)
							break
						}
					}
				}
			} else {
				pdoStatus = fmt.Sprintf("PDO resend gagal dikirim (%v).", pdoErr)
				log.Printf("WARN: On-demand .%s PDO resend failed (stanza=%s): %v", cmdWord, quotedID, pdoErr)
			}

			// Honest fallback: if WhatsApp still included jpegThumbnail bytes in the quote, expose it clearly as a low-res preview.
			if quotedMediaID == "" && len(qDetails.jpegThumbnail) > 0 {
				if id, _, _, cErr := m.cacheMediaBytes(qDetails.jpegThumbnail, "image/jpeg", "peek_thumb.jpg"); cErr == nil {
					quotedMediaID = id
					quotedMime = "image/jpeg"
					quotedErr = "PREVIEW_THUMBNAIL"
					log.Printf("[PEEK] Falling back to quoted jpegThumbnail preview (stanza=%s, mediaId=%s, bytes=%d)", quotedID, id, len(qDetails.jpegThumbnail))
				}
			}

			if quotedMediaID == "" && quotedErr == "" {
				quotedErr = fmt.Sprintf(
					"Media ViewOnce belum tersedia (url=%v, directPath=%v, mediaKey=%v, thumb=%dB). %s",
					qDetails.hasURL, qDetails.hasDirectPath, qDetails.hasMediaKey, len(qDetails.jpegThumbnail), pdoStatus,
				)
			}
		} else if isCommand && isQVO && quotedMediaID == "" && quotedErr == "" && !qDetails.hasMediaKey {
			quotedErr = fmt.Sprintf(
				"Kutipan ViewOnce tidak menyertakan mediaKey/payload (url=%v, directPath=%v, mediaKey=%v, thumb=%dB).",
				qDetails.hasURL, qDetails.hasDirectPath, qDetails.hasMediaKey, len(qDetails.jpegThumbnail),
			)
		}
	}

	m.broadcast(OutgoingEvent{
		Type:              "message",
		MessageID:         v.Info.ID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
		MessageType:       details.msgType,
		Text:              details.text,
		Caption:           details.caption,
		QuotedText:        quotedText,
		QuotedMessageID:   quotedID,
		QuotedMessageType: quotedType,
		QuotedMediaID:     quotedMediaID,
		QuotedMimeType:    quotedMime,
		MediaID:           mediaID,
		MimeType:          details.mimeType,
		IsGroup:           v.Info.IsGroup,
		IsStatus:          isStatus,
		IsViewOnce:        false,
		IsFromMe:          v.Info.IsFromMe,
		MediaSizeBytes:    mediaSize,
		MediaAvailable:    mediaID != "" && mediaPath != "",
		MediaStatus:       mediaStatus,
		FailureReason:     failureReason,
		FileName:          details.fileName,
		ReceivedAt:        receivedAt,
		SelfJID:           m.SelfJIDString(),
		Reason:            quotedErr,
		Timestamp:         now,
	})
}

func (m *Manager) markPendingVO(id string) {
	if id == "" {
		return
	}
	m.pendingVOMu.Lock()
	m.pendingVO[id] = true
	m.pendingVOMu.Unlock()
}

func (m *Manager) resolvePendingVO(id string) {
	if id == "" {
		return
	}
	m.pendingVOMu.Lock()
	delete(m.pendingVO, id)
	m.pendingVOMu.Unlock()
}

func (m *Manager) hasPendingVO(id string) bool {
	if id == "" {
		return false
	}
	m.pendingVOMu.Lock()
	exists := m.pendingVO[id]
	m.pendingVOMu.Unlock()
	return exists
}

func (m *Manager) consumePendingVO(id string) bool {
	if id == "" {
		return false
	}
	m.pendingVOMu.Lock()
	stillPending := m.pendingVO[id]
	delete(m.pendingVO, id)
	m.pendingVOMu.Unlock()
	return stillPending
}

func (m *Manager) recordRequestedVO(id string) {
	if id == "" {
		return
	}
	m.pendingVOMu.Lock()
	m.requestedVOIds[id] = time.Now()
	if len(m.requestedVOIds) > 200 {
		cutoff := time.Now().Add(-15 * time.Minute)
		for k, t := range m.requestedVOIds {
			if t.Before(cutoff) {
				delete(m.requestedVOIds, k)
			}
		}
	}
	m.pendingVOMu.Unlock()
}

func (m *Manager) consumeRequestedVO(id string) bool {
	if id == "" {
		return false
	}
	m.pendingVOMu.Lock()
	defer m.pendingVOMu.Unlock()
	t, ok := m.requestedVOIds[id]
	if ok {
		delete(m.requestedVOIds, id)
		return time.Since(t) <= 15*time.Minute
	}
	return false
}

func (m *Manager) recordPDORequest(reqID, origMsgID string) {
	reqID = strings.TrimSpace(reqID)
	origMsgID = strings.TrimSpace(origMsgID)
	if reqID == "" || origMsgID == "" {
		return
	}
	m.pendingVOMu.Lock()
	if m.pdoReqToMsgID == nil {
		m.pdoReqToMsgID = make(map[string]string, 32)
	}
	if len(m.pdoReqToMsgID) > 300 {
		m.pdoReqToMsgID = make(map[string]string, 32)
	}
	m.pdoReqToMsgID[reqID] = origMsgID
	m.pendingVOMu.Unlock()
}

func (m *Manager) consumePDORequest(reqID string) string {
	reqID = strings.TrimSpace(reqID)
	if reqID == "" {
		return ""
	}
	m.pendingVOMu.Lock()
	defer m.pendingVOMu.Unlock()
	orig := m.pdoReqToMsgID[reqID]
	delete(m.pdoReqToMsgID, reqID)
	return orig
}

func (m *Manager) resolveViewOnceDests(cfg BotConfig, originChat types.JID) []string {
	target := strings.TrimSpace(cfg.ViewOnceTargetJid)
	origin := ""
	if !originChat.IsEmpty() {
		origin = originChat.String()
	}
	switch {
	case strings.EqualFold(target, "both"):
		dests := []string{"self"}
		if origin != "" && !m.isSelfChatJID(originChat, types.EmptyJID) {
			dests = append(dests, origin)
		}
		return dests
	case strings.EqualFold(target, "chat") || strings.EqualFold(target, "same"):
		if origin != "" {
			return []string{origin}
		}
		return []string{"self"}
	case target == "" || strings.EqualFold(target, "owner"):
		return []string{"self"}
	default:
		return []string{target}
	}
}

func (m *Manager) resolveViewOnceDest(cfg BotConfig, originChat types.JID) string {
	dests := m.resolveViewOnceDests(cfg, originChat)
	if len(dests) == 0 {
		return "self"
	}
	return dests[0]
}

func (m *Manager) watchQuotedMedia(cfg BotConfig, v *events.Message, quotedID string, qDetails extractedMedia, isQVO bool, senderName, sourceLabel string, isStatus bool, now int64) {
	if quotedID == "" || qDetails.downloadable == nil || !qDetails.hasMediaKey {
		return
	}
	// Skip if already saved in cache
	if _, existingPath, _, _, found := m.GetCachedMediaByMessageID(quotedID); found {
		if _, err := ValidateMediaFile(existingPath, 0); err == nil {
			return
		}
	}
	id, p, data, err := m.downloadAndCache(qDetails.downloadable, qDetails.mimeType, qDetails.fileName, qDetails.sizeBytes)
	if err != nil {
		log.Printf("[PEEK] Quoted passive cache skipped (stanza=%s, type=%s, err=%v)", quotedID, qDetails.msgType, err)
		return
	}
	receivedAt := time.Now().UnixMilli()
	mediaSize := int64(len(data))
	isQVO = isQVO || qDetails.mediaViewOnce
	m.putCachedMessage(cachedMessage{
		MessageID:       quotedID,
		ChatJID:         v.Info.Chat.String(),
		SenderJID:       v.Info.Sender.String(),
		SenderName:      senderName,
		SourceLabel:     sourceLabel,
		MessageType:     qDetails.msgType,
		Text:            qDetails.text,
		Caption:         qDetails.caption,
		OriginalText:    qDetails.text,
		OriginalCaption: qDetails.caption,
		IsGroup:         v.Info.IsGroup,
		IsStatus:        isStatus,
		IsViewOnce:      isQVO,
		IsFromMe:        false,
		MediaID:         id,
		MediaPath:       p,
		MimeType:        qDetails.mimeType,
		FileName:        qDetails.fileName,
		SizeBytes:       mediaSize,
		MediaStatus:     "SAVED",
		ReceivedAt:      receivedAt,
		Timestamp:       now,
	})
	log.Printf("[PEEK] Quoted media cached passively (stanza=%s, type=%s, mediaId=%s, bytes=%d, vo=%v)", quotedID, qDetails.msgType, id, mediaSize, isQVO)

	if isQVO && cfg.AutoPeekViewOnce {
		tsStr := formatWIB(now, "02 Jan 15:04:05")
		caption := fmt.Sprintf("[PEEK QUOTED]\nSumber: %s\nDari: %s\nTipe: %s\nWaktu: %s", sourceLabel, senderName, qDetails.msgType, tsStr)
		if strings.TrimSpace(qDetails.caption) != "" {
			caption += "\nCaption: " + strings.TrimSpace(qDetails.caption)
		}
		forwarded := false
		for _, dest := range m.resolveViewOnceDests(cfg, v.Info.Chat) {
			ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
			sentID, sendErr := m.SendMedia(ctx, dest, data, qDetails.mimeType, caption, qDetails.fileName, "", nil)
			cancel()
			if sendErr == nil {
				m.markForwardedVO(sentID)
				forwarded = true
			} else {
				log.Printf("WARN: [PEEK] Quoted ViewOnce forward failed to %s: %v", dest, sendErr)
			}
		}
		m.broadcast(OutgoingEvent{
			Type:             "view_once",
			MessageID:        quotedID,
			ChatJID:          v.Info.Chat.String(),
			SenderJID:        v.Info.Sender.String(),
			SenderName:       senderName,
			SourceLabel:      sourceLabel,
			MessageType:      qDetails.msgType,
			Text:             qDetails.text,
			Caption:          qDetails.caption,
			MediaID:          id,
			MimeType:         qDetails.mimeType,
			FileName:         qDetails.fileName,
			IsGroup:          v.Info.IsGroup,
			IsStatus:         isStatus,
			IsViewOnce:       true,
			IsFromMe:         false,
			AlreadyForwarded: forwarded,
			MediaSizeBytes:   mediaSize,
			MediaAvailable:   true,
			MediaStatus:      "SAVED",
			ReceivedAt:       receivedAt,
			SelfJID:          m.SelfJIDString(),
			Timestamp:        now,
		})
	}
}

func (m *Manager) handleUndecryptableMessage(v *events.UndecryptableMessage) {
	if v == nil {
		return
	}
	log.Printf("WARN: UndecryptableMessage (id=%s, unavail=%v, type=%s, fail=%v, chat=%s, sender=%s, isFromMe=%v)",
		v.Info.ID, v.IsUnavailable, v.UnavailableType, v.DecryptFailMode, v.Info.Chat, v.Info.Sender, v.Info.IsFromMe)

	if !v.IsUnavailable || v.UnavailableType != events.UnavailableTypeViewOnce {
		return
	}
	cfg := m.GetConfig()
	if !cfg.BotEnabled || !cfg.ViewOnceEnabled {
		return
	}

	m.recordRequestedVO(v.Info.ID)
	m.markPendingVO(v.Info.ID)

	// Request primary phone resend via WhatsApp Peer Data Operation (PDO) using SendPeerMessage (Al-Jin style)
	sendPDO := func() {
		if m.client.Store.ID == nil {
			return
		}
		reqCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		senderJID := v.Info.Sender
		if senderJID.IsEmpty() {
			senderJID = v.Info.Chat
		}
		reqMsg := m.client.BuildUnavailableMessageRequest(v.Info.Chat, senderJID, v.Info.ID)
		resp, err := m.client.SendPeerMessage(reqCtx, reqMsg)
		if err != nil {
			log.Printf("WARN: PDO BuildUnavailableMessageRequest SendPeerMessage failed (id=%s): %v", v.Info.ID, err)
		} else {
			m.recordPDORequest(resp.ID, v.Info.ID)
			log.Printf("INFO: Requested primary device PDO resend via SendPeerMessage (reqID=%s, origID=%s)", resp.ID, v.Info.ID)
		}
	}
	sendPDO()

	// Poll up to 12s (with 1 retry at 2.5s) to catch primary phone PDO resend promptly into dispatchMessageEvent
	for i := 0; i < 24; i++ {
		time.Sleep(500 * time.Millisecond)
		if !m.hasPendingVO(v.Info.ID) {
			return
		}
		if i == 5 {
			sendPDO()
		}
	}
	if !m.consumePendingVO(v.Info.ID) {
		return
	}

	senderName := strings.TrimSpace(v.Info.PushName)
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	sourceLabel, isStatus := m.resolveSourceLabel(v.Info.Chat, v.Info.IsGroup)
	now := v.Info.Timestamp.UnixMilli()
	if now <= 0 {
		now = time.Now().UnixMilli()
	}

	targets := m.resolveViewOnceDests(cfg, v.Info.Chat)
	forwardedAlert := false
	timeStr := formatWIB(now, "02 Jan 15:04:05")
	reason := "Server WA mengirim <unavailable type='view_once'/> pada sesi tertaut dan permintaan PDO resend tidak mengembalikan payload media."

	if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
		alert := fmt.Sprintf("[VIEWONCE]\nSumber: %s\nDari: %s (%s)\nWaktu: %s\nStatus: Media tidak tersedia (<unavailable type='view_once'/>).\nAlasan: Server WhatsApp tidak menyertakan payload media ke sesi tertaut ini dan PDO resend tidak mengembalikan file.",
			sourceLabel, senderName, v.Info.Sender.User, timeStr)
		for _, target := range targets {
			ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
			if err := m.SendText(ctx, target, alert, ""); err == nil {
				forwardedAlert = true
			}
			cancel()
		}
	}

	log.Printf("[PEEK] Media unavailable (id=%s, reason=%s)", v.Info.ID, reason)
	m.putCachedMessage(cachedMessage{
		MessageID:     v.Info.ID,
		ChatJID:       v.Info.Chat.String(),
		SenderJID:     v.Info.Sender.String(),
		SenderName:    senderName,
		SourceLabel:   sourceLabel,
		MessageType:   "VIEW_ONCE_LOCKED",
		IsGroup:       v.Info.IsGroup,
		IsStatus:      isStatus,
		IsViewOnce:    true,
		IsFromMe:      v.Info.IsFromMe,
		MediaStatus:   "UNAVAILABLE",
		FailureReason: reason,
		ReceivedAt:    time.Now().UnixMilli(),
		Timestamp:     now,
	})
	m.broadcast(OutgoingEvent{
		Type:             "view_once",
		MessageID:        v.Info.ID,
		ChatJID:          v.Info.Chat.String(),
		SenderJID:        v.Info.Sender.String(),
		SenderName:       senderName,
		SourceLabel:      sourceLabel,
		MessageType:      "VIEW_ONCE_LOCKED",
		IsGroup:          v.Info.IsGroup,
		IsStatus:         isStatus,
		IsViewOnce:       true,
		IsFromMe:         v.Info.IsFromMe,
		AlreadyForwarded: forwardedAlert,
		MediaAvailable:   false,
		MediaStatus:      "UNAVAILABLE",
		FailureReason:    reason,
		Reason:           reason,
		SelfJID:          m.SelfJIDString(),
		Timestamp:        now,
	})
}

func (m *Manager) handleViewOnce(cfg BotConfig, v *events.Message, details extractedMedia, senderName, sourceLabel string, isStatus bool, now int64, origAliasID ...string) {
	maxBytes := int64(cfg.ViewOnceMaxSizeMb) * 1024 * 1024
	if maxBytes <= 0 {
		maxBytes = 20 * 1024 * 1024
	}

	receivedAt := time.Now().UnixMilli()
	var mediaID, mediaPath, mediaStatus, failureReason string
	mediaSize := details.sizeBytes
	mediaAvail := false
	forwarded := false
	targets := m.resolveViewOnceDests(cfg, v.Info.Chat)
	tsStr := formatWIB(now, "02 Jan 15:04:05")

	// Deduplicate if this ViewOnce message was already downloaded and saved cleanly
	if v.Info.ID != "" {
		if existingMID, existingPath, _, _, found := m.GetCachedMediaByMessageID(v.Info.ID); found {
			log.Printf("[PEEK] Duplicate event ignored (id=%s, existingMediaId=%s)", v.Info.ID, existingMID)
			if sz, vErr := ValidateMediaFile(existingPath, 0); vErr == nil {
				mediaID = existingMID
				mediaPath = existingPath
				mediaSize = sz
				mediaAvail = true
				mediaStatus = "SAVED"
			}
		}
	}

	if !mediaAvail {
		switch {
		case details.downloadable == nil:
			mediaStatus = "UNAVAILABLE"
			failureReason = "Payload media tidak disertakan oleh WhatsApp pada sesi tertaut ini."
			log.Printf("[PEEK] Media unavailable (id=%s, reason=%s)", v.Info.ID, failureReason)
			if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
				msg := fmt.Sprintf("[PEEK]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s\nStatus: %s", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr, failureReason)
				for _, target := range targets {
					ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
					if err := m.SendText(ctx, target, msg, ""); err == nil {
						forwarded = true
					}
					cancel()
				}
			}
		case details.sizeBytes > maxBytes:
			mediaStatus = "TOO_LARGE"
			failureReason = fmt.Sprintf("Ukuran melebihi batas %d MB.", cfg.ViewOnceMaxSizeMb)
			log.Printf("[PEEK] Media unavailable (id=%s, reason=%s)", v.Info.ID, failureReason)
			if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
				msg := fmt.Sprintf("[PEEK]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s\nStatus: %s", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr, failureReason)
				for _, target := range targets {
					ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
					if err := m.SendText(ctx, target, msg, ""); err == nil {
						forwarded = true
					}
					cancel()
				}
			}
		case cfg.AutoPeekViewOnce || cfg.ViewOnceSaveMedia:
			log.Printf("[PEEK] Media download started (id=%s, type=%s)", v.Info.ID, details.msgType)
			id, p, data, err := m.downloadAndCache(details.downloadable, details.mimeType, details.fileName, details.sizeBytes)
			if err != nil {
				mediaStatus = "FAILED"
				failureReason = err.Error()
				mediaAvail = false
				log.Printf("[PEEK] Media unavailable (id=%s, type=%s, err=%v)", v.Info.ID, details.msgType, err)
				if cfg.AutoPeekViewOnce && cfg.ViewOnceNotify {
					msg := fmt.Sprintf("[PEEK]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s\nStatus: Gagal mengunduh media (%v)", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr, err)
					for _, target := range targets {
						ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
						if err := m.SendText(ctx, target, msg, ""); err == nil {
							forwarded = true
						}
						cancel()
					}
				}
			} else {
				mediaID = id
				mediaPath = p
				mediaSize = int64(len(data))
				mediaAvail = true
				mediaStatus = "SAVED"
				log.Printf("[PEEK] Media saved successfully (id=%s, mediaId=%s, bytes=%d)", v.Info.ID, mediaID, mediaSize)

				if cfg.AutoPeekViewOnce {
					caption := fmt.Sprintf("[VIEWONCE]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nWaktu: %s", sourceLabel, senderName, v.Info.Sender.User, details.msgType, tsStr)
					if strings.TrimSpace(details.caption) != "" {
						caption += "\nCaption: " + strings.TrimSpace(details.caption)
					}
					for _, target := range targets {
						ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
						sentID, sendErr := m.SendMedia(ctx, target, data, details.mimeType, caption, details.fileName, "", nil)
						cancel()
						if sendErr != nil {
							log.Printf("ERROR: [PEEK] ViewOnce auto-forward media failed (target=%s): %v", target, sendErr)
						} else {
							m.markForwardedVO(sentID)
							forwarded = true
							log.Printf("[PEEK] ViewOnce media (%s, %d bytes) forwarded to %s (sentID=%s)", details.msgType, len(data), target, sentID)
						}
					}
				}
			}
		default:
			mediaStatus = "METADATA_ONLY"
		}
	}

	// Always persist ViewOnce metadata (even when media payload is unavailable/failed)
	m.putCachedMessage(cachedMessage{
		MessageID:       v.Info.ID,
		ChatJID:         v.Info.Chat.String(),
		SenderJID:       v.Info.Sender.String(),
		SenderName:      senderName,
		SourceLabel:     sourceLabel,
		MessageType:     details.msgType,
		Text:            details.text,
		Caption:         details.caption,
		OriginalText:    details.text,
		OriginalCaption: details.caption,
		IsGroup:         v.Info.IsGroup,
		IsStatus:        isStatus,
		IsViewOnce:      true,
		IsFromMe:        v.Info.IsFromMe,
		MediaID:         mediaID,
		MediaPath:       mediaPath,
		MimeType:        details.mimeType,
		FileName:        details.fileName,
		SizeBytes:       mediaSize,
		MediaStatus:     mediaStatus,
		FailureReason:   failureReason,
		ReceivedAt:      receivedAt,
		Timestamp:       now,
	})
	if len(origAliasID) > 0 && origAliasID[0] != "" && origAliasID[0] != v.Info.ID && mediaID != "" {
		m.putCachedMessage(cachedMessage{
			MessageID:       origAliasID[0],
			ChatJID:         v.Info.Chat.String(),
			SenderJID:       v.Info.Sender.String(),
			SenderName:      senderName,
			SourceLabel:     sourceLabel,
			MessageType:     details.msgType,
			Text:            details.text,
			Caption:         details.caption,
			OriginalText:    details.text,
			OriginalCaption: details.caption,
			IsGroup:         v.Info.IsGroup,
			IsStatus:        isStatus,
			IsViewOnce:      true,
			IsFromMe:        v.Info.IsFromMe,
			MediaID:         mediaID,
			MediaPath:       mediaPath,
			MimeType:        details.mimeType,
			FileName:        details.fileName,
			SizeBytes:       mediaSize,
			MediaStatus:     mediaStatus,
			FailureReason:   failureReason,
			ReceivedAt:      receivedAt,
			Timestamp:       now,
		})
	}
	log.Printf("[PEEK] Metadata stored (id=%s, vo=true, status=%s)", v.Info.ID, mediaStatus)

	m.broadcast(OutgoingEvent{
		Type:             "view_once",
		MessageID:        v.Info.ID,
		ChatJID:          v.Info.Chat.String(),
		SenderJID:        v.Info.Sender.String(),
		SenderName:       senderName,
		SourceLabel:      sourceLabel,
		MessageType:      details.msgType,
		Text:             details.text,
		Caption:          details.caption,
		MediaID:          mediaID,
		MimeType:         details.mimeType,
		FileName:         details.fileName,
		IsGroup:          v.Info.IsGroup,
		IsStatus:         isStatus,
		IsViewOnce:       true,
		IsFromMe:         v.Info.IsFromMe,
		AlreadyForwarded: forwarded,
		MediaSizeBytes:   mediaSize,
		MediaAvailable:   mediaAvail,
		MediaStatus:      mediaStatus,
		FailureReason:    failureReason,
		Reason:           failureReason,
		ReceivedAt:       receivedAt,
		SelfJID:          m.SelfJIDString(),
		Timestamp:        now,
	})
}

func (m *Manager) handleRevoke(cfg BotConfig, v *events.Message, revokedID string, now int64) {
	cm, found := m.getCachedMessage(revokedID)
	forwarded := false

	sourceLabel := cm.SourceLabel
	if sourceLabel == "" {
		sourceLabel, _ = m.resolveSourceLabel(v.Info.Chat, v.Info.IsGroup)
	}
	senderName := cm.SenderName
	if senderName == "" {
		senderName = strings.TrimSpace(v.Info.PushName)
	}
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	senderPhone := v.Info.Sender.User
	if cm.SenderJID != "" {
		if parsed, err := types.ParseJID(cm.SenderJID); err == nil && parsed.User != "" {
			senderPhone = parsed.User
		}
	}

	if found && !cm.IsFromMe {
		target := strings.TrimSpace(cfg.AntiDeleteTargetJid)
		if target == "" {
			target = "self"
		}
		sentTimeStr := formatWIB(cm.Timestamp, "02 Jan 15:04:05")
		delTimeStr := formatWIB(now, "15:04:05")

		summary := fmt.Sprintf("[ANTI-DELETE]\nSumber: %s\nDari: %s (%s)\nTipe: %s\nDikirim: %s\nDihapus: %s",
			sourceLabel, senderName, senderPhone, cm.MessageType, sentTimeStr, delTimeStr)
		if strings.TrimSpace(cm.Text) != "" {
			summary += "\nPesan: " + strings.TrimSpace(cm.Text)
		}
		if strings.TrimSpace(cm.Caption) != "" {
			summary += "\nCaption: " + strings.TrimSpace(cm.Caption)
		}

		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		if cm.MediaID != "" {
			if p, mime, fn, ok := m.GetCachedMedia(cm.MediaID); ok {
				if data, err := os.ReadFile(p); err == nil {
					if _, err := m.SendMedia(ctx, target, data, mime, summary, fn, "", nil); err == nil {
						forwarded = true
						log.Printf("Anti-Delete media (%s, source=%s) recovered & forwarded to %s", cm.MessageType, sourceLabel, target)
					} else {
						log.Printf("ERROR: Anti-Delete send media failed: %v", err)
					}
				}
			}
		}
		if !forwarded {
			if err := m.SendText(ctx, target, summary, ""); err == nil {
				forwarded = true
			} else {
				log.Printf("ERROR: Anti-Delete send text failed: %v", err)
			}
		}
		cancel()
	}

	m.MarkMessageDeletedDB(revokedID, now)

	m.broadcast(OutgoingEvent{
		Type:              "revoke",
		MessageID:         revokedID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
		MessageType:       cm.MessageType,
		Text:              cm.Text,
		Caption:           cm.Caption,
		MediaID:           cm.MediaID,
		MimeType:          cm.MimeType,
		IsGroup:           v.Info.IsGroup || cm.IsGroup,
		IsStatus:          cm.IsStatus || v.Info.Chat.String() == "status@broadcast",
		IsFromMe:          v.Info.IsFromMe,
		AlreadyForwarded:  forwarded,
		MediaSizeBytes:    cm.SizeBytes,
		MediaAvailable:    cm.MediaID != "",
		SelfJID:           m.SelfJIDString(),
		OriginalTimestamp: cm.Timestamp,
		Timestamp:         now,
	})
}

func (m *Manager) handleMessageEdit(cfg BotConfig, v *events.Message, pm *waE2E.ProtocolMessage, now int64) {
	if pm == nil || pm.GetKey() == nil {
		return
	}
	editedID := strings.TrimSpace(pm.GetKey().GetID())
	if editedID == "" {
		return
	}
	editInner, _ := unwrapMessage(pm.GetEditedMessage())
	editDetails := extractMessageDetails(editInner)
	m.processResolvedMessageEdit(cfg, v, editedID, editDetails.text, editDetails.caption, editDetails.msgType, now)
}

func (m *Manager) processResolvedMessageEdit(cfg BotConfig, v *events.Message, editedID, rawNewText, rawNewCaption, editMsgType string, now int64) {
	cm, found := m.getCachedMessage(editedID)
	if v.Info.IsFromMe || (found && cm.IsFromMe) {
		return
	}

	isStatus := cm.IsStatus || v.Info.Chat.String() == "status@broadcast"
	isGroup := v.Info.IsGroup || cm.IsGroup
	// Anti-Edit uses its OWN independent group/private toggles (NOT Anti-Delete toggles).
	if !isStatus && isGroup && !cfg.AntiEditGroup {
		return
	}
	if !isStatus && !isGroup && !cfg.AntiEditPrivate {
		return
	}

	newText := strings.TrimSpace(rawNewText)
	newCaption := strings.TrimSpace(rawNewCaption)
	newCombined := newText
	if newCombined == "" {
		newCombined = newCaption
	}
	if newCombined == "" && found && cm.Text == "" && cm.Caption == "" {
		log.Printf("[ANTI-EDIT] Ignored empty edit payload (id=%s)", editedID)
		return
	}

	sourceLabel := cm.SourceLabel
	if sourceLabel == "" {
		sourceLabel, _ = m.resolveSourceLabel(v.Info.Chat, isGroup)
	}
	senderName := cm.SenderName
	if senderName == "" {
		senderName = strings.TrimSpace(v.Info.PushName)
	}
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	senderJID := cm.SenderJID
	if senderJID == "" {
		senderJID = v.Info.Sender.String()
	}

	msgType := cm.MessageType
	if msgType == "" || msgType == "TEXT" {
		if editMsgType != "" && editMsgType != "TEXT" {
			msgType = editMsgType
		} else if msgType == "" {
			msgType = "TEXT"
		}
	}

	origTs := cm.Timestamp
	if origTs <= 0 {
		origTs = now
	}

	revRes, err := m.RecordMessageRevisionTx(
		editedID,
		v.Info.Chat.String(),
		senderJID,
		senderName,
		sourceLabel,
		msgType,
		newText,
		newCaption,
		isGroup,
		isStatus,
		now,
		origTs,
	)
	if err != nil {
		log.Printf("ERROR: [ANTI-EDIT] Record revision failed (id=%s): %v", editedID, err)
		return
	}
	if revRes.IsDuplicate {
		log.Printf("[ANTI-EDIT] Duplicate edit ignored (id=%s)", editedID)
		return
	}
	if revRes.OriginalFound {
		log.Printf("[ANTI-EDIT] Original message found (id=%s)", editedID)
	} else {
		log.Printf("[ANTI-EDIT] Original message unavailable (id=%s)", editedID)
	}
	if revRes.PreviousAvailable {
		log.Printf("[ANTI-EDIT] Previous revision loaded (id=%s, rev=%d)", editedID, revRes.Revision.RevisionNumber)
	}
	log.Printf("[ANTI-EDIT] Revision stored (id=%s, rev=%d, status=%s)", editedID, revRes.Revision.RevisionNumber, revRes.Revision.ProcessingStatus)

	target := strings.TrimSpace(cfg.AntiEditTargetJid)
	if target == "" {
		target = "self"
	}

	editTimeStr := formatWIB(now, "02 Jan 15:04:05")
	prevDisplay := strings.TrimSpace(revRes.Revision.PreviousText)
	if prevDisplay == "" {
		prevDisplay = "(versi asli belum tersimpan)"
	}
	newDisplay := strings.TrimSpace(revRes.Revision.CurrentText)
	if newDisplay == "" {
		newDisplay = "(kosong)"
	}

	summary := fmt.Sprintf(
		"ANTI EDIT DETECTED\nPengirim: %s\nChat: %s\nPesan sebelumnya: %s\nPesan terbaru: %s\nRevisi: %d\nWaktu edit: %s",
		senderName, sourceLabel, prevDisplay, newDisplay, revRes.Revision.RevisionNumber, editTimeStr,
	)

	forwarded := false
	if cfg.AntiEditNotify {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		if err := m.SendText(ctx, target, summary, ""); err == nil {
			forwarded = true
			log.Printf("[ANTI-EDIT] Notification dispatched (id=%s, rev=%d, target=%s)", editedID, revRes.Revision.RevisionNumber, target)
		} else {
			log.Printf("ERROR: [ANTI-EDIT] Notification dispatch failed (id=%s): %v", editedID, err)
		}
		cancel()
	}

	m.broadcast(OutgoingEvent{
		Type:              "edit",
		MessageID:         editedID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         senderJID,
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
		MessageType:       msgType,
		Text:              revRes.Revision.PreviousText,
		Caption:           cm.Caption,
		QuotedText:        revRes.Revision.CurrentText,
		OriginalText:      revRes.Revision.OriginalText,
		PreviousText:      revRes.Revision.PreviousText,
		NewText:           revRes.Revision.CurrentText,
		RevisionNumber:    revRes.Revision.RevisionNumber,
		EditTimestamp:     now,
		ProcessingStatus:  revRes.Revision.ProcessingStatus,
		MediaID:           cm.MediaID,
		MimeType:          cm.MimeType,
		IsGroup:           isGroup,
		IsStatus:          isStatus,
		IsFromMe:          v.Info.IsFromMe,
		AlreadyForwarded:  forwarded,
		MediaSizeBytes:    cm.SizeBytes,
		MediaAvailable:    cm.MediaID != "",
		SelfJID:           m.SelfJIDString(),
		OriginalTimestamp: origTs,
		Timestamp:         now,
	})
}

func (m *Manager) handleSecretEncryptedEdit(cfg BotConfig, v *events.Message, sem *waE2E.SecretEncryptedMessage, now int64) {
	if sem == nil || sem.GetTargetMessageKey() == nil || v.Info.IsFromMe {
		return
	}
	editedID := strings.TrimSpace(sem.GetTargetMessageKey().GetID())
	if editedID == "" {
		return
	}
	isGroup := v.Info.IsGroup
	isStatus := v.Info.Chat.String() == "status@broadcast"
	if !isStatus && isGroup && !cfg.AntiEditGroup {
		return
	}
	if !isStatus && !isGroup && !cfg.AntiEditPrivate {
		return
	}

	// Attempt legitimate E2EE decryption using whatsmeow's built-in message secret store.
	if m.client != nil {
		evtForDecrypt := v
		if v.Message == nil || v.Message.GetSecretEncryptedMessage() == nil {
			copied := *v
			copied.Message = &waE2E.Message{SecretEncryptedMessage: sem}
			evtForDecrypt = &copied
		}
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		decrypted, err := m.client.DecryptSecretEncryptedMessage(ctx, evtForDecrypt)
		cancel()
		if err == nil && decrypted != nil {
			decInner, _ := unwrapMessage(decrypted)
			if decInner == nil {
				decInner = decrypted
			}
			// Handle nested ProtocolMessage or EditedMessage if present inside decrypted payload
			if pm := decInner.GetProtocolMessage(); pm != nil && pm.GetEditedMessage() != nil {
				decInner, _ = unwrapMessage(pm.GetEditedMessage())
			} else if decrypted.GetProtocolMessage() != nil && decrypted.GetProtocolMessage().GetEditedMessage() != nil {
				decInner, _ = unwrapMessage(decrypted.GetProtocolMessage().GetEditedMessage())
			} else if decInner.GetEditedMessage() != nil && decInner.GetEditedMessage().GetMessage() != nil {
				em := decInner.GetEditedMessage().GetMessage()
				if innerPM := em.GetProtocolMessage(); innerPM != nil && innerPM.GetEditedMessage() != nil {
					decInner, _ = unwrapMessage(innerPM.GetEditedMessage())
				} else {
					decInner, _ = unwrapMessage(em)
				}
			}
			editDetails := extractMessageDetails(decInner)
			if strings.TrimSpace(editDetails.text) != "" || strings.TrimSpace(editDetails.caption) != "" {
				log.Printf("[ANTI-EDIT] Secret encrypted edit decrypted successfully (id=%s)", editedID)
				m.processResolvedMessageEdit(cfg, v, editedID, editDetails.text, editDetails.caption, editDetails.msgType, now)
				return
			}
			log.Printf("WARN: [ANTI-EDIT] Secret encrypted edit decrypted but text/caption empty (id=%s)", editedID)
		} else if err != nil {
			errStr := err.Error()
			log.Printf("WARN: [ANTI-EDIT] DecryptSecretEncryptedMessage failed (id=%s, chat=%s): %s", editedID, v.Info.Chat, errStr)
			m.broadcastSecretEncryptedUnavailable(v, editedID, isGroup, isStatus, now, errStr)
			return
		}
	}

	m.broadcastSecretEncryptedUnavailable(v, editedID, isGroup, isStatus, now, "message secret tidak tersedia pada sesi tertaut")
}

func (m *Manager) broadcastSecretEncryptedUnavailable(v *events.Message, editedID string, isGroup, isStatus bool, now int64, failReason string) {
	cm, found := m.getCachedMessage(editedID)
	sourceLabel := cm.SourceLabel
	if sourceLabel == "" {
		sourceLabel, _ = m.resolveSourceLabel(v.Info.Chat, isGroup)
	}
	senderName := cm.SenderName
	if senderName == "" {
		senderName = strings.TrimSpace(v.Info.PushName)
	}
	if senderName == "" {
		senderName = v.Info.Sender.User
	}
	prev := strings.TrimSpace(cm.Text)
	if prev == "" {
		prev = strings.TrimSpace(cm.Caption)
	}
	reasonText := strings.TrimSpace(failReason)
	if reasonText == "" {
		reasonText = "konten edit terenkripsi tidak dapat didekripsi pada sesi tertaut"
	}
	m.broadcast(OutgoingEvent{
		Type:              "edit",
		MessageID:         editedID,
		ChatJID:           v.Info.Chat.String(),
		SenderJID:         v.Info.Sender.String(),
		SenderName:        senderName,
		SourceLabel:       sourceLabel,
		MessageType:       cm.MessageType,
		Text:              prev,
		PreviousText:      prev,
		OriginalText:      cm.OriginalText,
		QuotedText:        "(konten edit terenkripsi tidak dapat didekripsi: " + reasonText + ")",
		NewText:           "(konten edit terenkripsi tidak dapat didekripsi: " + reasonText + ")",
		ProcessingStatus:  "ENCRYPTED_UNAVAILABLE",
		FailureReason:     reasonText,
		Reason:            reasonText,
		IsGroup:           isGroup,
		IsStatus:          isStatus,
		IsFromMe:          false,
		OriginalTimestamp: cm.Timestamp,
		EditTimestamp:     now,
		Timestamp:         now,
	})
	if found {
		log.Printf("[ANTI-EDIT] Original message found for undecrypted edit notice (id=%s, reason=%s)", editedID, reasonText)
	}
}

func (m *Manager) downloadAndCache(dl whatsmeow.DownloadableMessage, mimeType, fileName string, expectedSize int64) (string, string, []byte, error) {
	var data []byte
	var lastErr error
	const maxAttempts = 2
	for attempt := 1; attempt <= maxAttempts; attempt++ {
		ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
		data, lastErr = m.client.Download(ctx, dl)
		cancel()
		if lastErr == nil && len(data) > 0 {
			break
		}
		if lastErr == nil && len(data) == 0 {
			lastErr = fmt.Errorf("media kosong (0 bytes)")
		}
		if attempt < maxAttempts {
			time.Sleep(time.Duration(attempt*600) * time.Millisecond)
		}
	}
	if lastErr != nil {
		return "", "", nil, lastErr
	}
	if len(data) == 0 {
		return "", "", nil, fmt.Errorf("media kosong (0 bytes)")
	}
	if expectedSize > 1024 && int64(len(data)) < expectedSize/2 {
		return "", "", nil, fmt.Errorf("media terpotong/rusak (dapat %d byte, harap ~%d byte)", len(data), expectedSize)
	}

	return m.cacheMediaBytes(data, mimeType, fileName)
}

func (m *Manager) cacheMediaBytes(data []byte, mimeType, fileName string) (string, string, []byte, error) {
	if len(data) == 0 {
		return "", "", nil, fmt.Errorf("media kosong (0 bytes)")
	}
	id := randomID(16)
	ext := extFromMime(mimeType)
	path, err := SafeCachePath(m.cacheDir, id+ext)
	if err != nil {
		return "", "", nil, fmt.Errorf("path cache tidak aman: %w", err)
	}
	tmpPath := path + ".tmp"
	if err := os.WriteFile(tmpPath, data, 0o600); err != nil {
		_ = os.Remove(tmpPath)
		return "", "", nil, fmt.Errorf("simpan cache temp gagal: %w", err)
	}
	if err := os.Rename(tmpPath, path); err != nil {
		_ = os.Remove(tmpPath)
		return "", "", nil, fmt.Errorf("commit cache gagal: %w", err)
	}

	m.cacheMu.Lock()
	m.mediaCache[id] = cachedMedia{
		Path:     path,
		MimeType: mimeType,
		FileName: fileName,
		Size:     int64(len(data)),
		AddedAt:  time.Now(),
	}
	m.totalMediaSz += int64(len(data))
	m.evictOldMediaLocked()
	m.cacheMu.Unlock()

	return id, path, data, nil
}

func (m *Manager) evictOldMediaLocked() {
	if m.totalMediaSz <= maxMediaCacheBytes {
		return
	}
	type item struct {
		id string
		cm cachedMedia
	}
	items := make([]item, 0, len(m.mediaCache))
	for k, v := range m.mediaCache {
		items = append(items, item{id: k, cm: v})
	}
	sort.Slice(items, func(i, j int) bool {
		return items[i].cm.AddedAt.Before(items[j].cm.AddedAt)
	})
	for _, it := range items {
		if m.totalMediaSz <= maxMediaCacheBytes*3/4 {
			break
		}
		_ = os.Remove(it.cm.Path)
		delete(m.mediaCache, it.id)
		m.totalMediaSz -= it.cm.Size
	}
}

func (m *Manager) putCachedMessage(cm cachedMessage) {
	if m.cacheDB == nil {
		return
	}
	isGroup := 0
	if cm.IsGroup {
		isGroup = 1
	}
	isStatus := 0
	if cm.IsStatus {
		isStatus = 1
	}
	isVO := 0
	if cm.IsViewOnce {
		isVO = 1
	}
	isFromMe := 0
	if cm.IsFromMe {
		isFromMe = 1
	}
	if cm.OriginalText == "" {
		cm.OriginalText = cm.Text
	}
	if cm.OriginalCaption == "" {
		cm.OriginalCaption = cm.Caption
	}
	if cm.ReceivedAt <= 0 {
		cm.ReceivedAt = time.Now().UnixMilli()
	}
	if cm.MediaStatus == "" {
		if cm.MediaID != "" && cm.MediaPath != "" {
			cm.MediaStatus = "SAVED"
		} else {
			cm.MediaStatus = "METADATA_ONLY"
		}
	}
	// Preserve existing original_text / revision_count / is_deleted on duplicate inserts
	_, err := m.cacheDB.Exec(`
		INSERT INTO ad_messages
		(message_id, chat_jid, sender_jid, sender_name, source_label, message_type, text_content, caption,
		 original_text, original_caption, quoted_message_id, quoted_text,
		 is_group, is_status, is_view_once, is_from_me, media_id, media_path, mime_type, file_name,
		 size_bytes, media_status, failure_reason, received_at, timestamp)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(message_id) DO UPDATE SET
			media_id = CASE WHEN excluded.media_id != '' THEN excluded.media_id ELSE ad_messages.media_id END,
			media_path = CASE WHEN excluded.media_path != '' THEN excluded.media_path ELSE ad_messages.media_path END,
			mime_type = CASE WHEN excluded.mime_type != '' THEN excluded.mime_type ELSE ad_messages.mime_type END,
			file_name = CASE WHEN excluded.file_name != '' THEN excluded.file_name ELSE ad_messages.file_name END,
			size_bytes = CASE WHEN excluded.size_bytes > 0 THEN excluded.size_bytes ELSE ad_messages.size_bytes END,
			media_status = CASE WHEN excluded.media_status = 'SAVED' THEN 'SAVED' ELSE COALESCE(NULLIF(ad_messages.media_status,''), excluded.media_status) END,
			failure_reason = CASE WHEN excluded.media_status = 'SAVED' THEN '' ELSE excluded.failure_reason END,
			is_view_once = MAX(COALESCE(ad_messages.is_view_once, 0), excluded.is_view_once),
			original_text = CASE WHEN COALESCE(ad_messages.original_text, '') != '' THEN ad_messages.original_text ELSE excluded.original_text END,
			original_caption = CASE WHEN COALESCE(ad_messages.original_caption, '') != '' THEN ad_messages.original_caption ELSE excluded.original_caption END,
			quoted_message_id = CASE WHEN COALESCE(ad_messages.quoted_message_id, '') != '' THEN ad_messages.quoted_message_id ELSE excluded.quoted_message_id END,
			quoted_text = CASE WHEN COALESCE(ad_messages.quoted_text, '') != '' THEN ad_messages.quoted_text ELSE excluded.quoted_text END
	`, cm.MessageID, cm.ChatJID, cm.SenderJID, cm.SenderName, cm.SourceLabel, cm.MessageType, cm.Text, cm.Caption,
		cm.OriginalText, cm.OriginalCaption, cm.QuotedMessageID, cm.QuotedText,
		isGroup, isStatus, isVO, isFromMe, cm.MediaID, cm.MediaPath, cm.MimeType, cm.FileName,
		cm.SizeBytes, cm.MediaStatus, cm.FailureReason, cm.ReceivedAt, cm.Timestamp)
	if err != nil {
		log.Printf("WARN: upsert ad_messages failed: %v", err)
	}
	// Keep row count bounded
	_, _ = m.cacheDB.Exec(`
		DELETE FROM ad_messages WHERE message_id NOT IN (
			SELECT message_id FROM ad_messages ORDER BY timestamp DESC LIMIT ?
		)
	`, maxCachedMessages)
}

func (m *Manager) getCachedMessage(id string) (cachedMessage, bool) {
	if m.cacheDB == nil || strings.TrimSpace(id) == "" {
		return cachedMessage{}, false
	}
	var cm cachedMessage
	var isGroup, isStatus, isVO, isFromMe, isDel int
	err := m.cacheDB.QueryRow(`
		SELECT message_id, COALESCE(chat_jid,''), COALESCE(sender_jid,''), COALESCE(sender_name,''),
		       COALESCE(source_label,''), COALESCE(message_type,'TEXT'), COALESCE(text_content,''), COALESCE(caption,''),
		       COALESCE(original_text,''), COALESCE(original_caption,''), COALESCE(quoted_message_id,''), COALESCE(quoted_text,''),
		       COALESCE(is_group,0), COALESCE(is_status,0), COALESCE(is_view_once, 0), COALESCE(is_from_me,0),
		       COALESCE(is_deleted,0), COALESCE(deleted_at,0), COALESCE(revision_count,0), COALESCE(edited_at,0),
		       COALESCE(media_id,''), COALESCE(media_path,''), COALESCE(mime_type,''), COALESCE(file_name,''),
		       COALESCE(size_bytes,0), COALESCE(media_status,''), COALESCE(failure_reason,''),
		       COALESCE(received_at,0), COALESCE(timestamp,0)
		FROM ad_messages WHERE message_id = ? LIMIT 1
	`, id).Scan(
		&cm.MessageID, &cm.ChatJID, &cm.SenderJID, &cm.SenderName,
		&cm.SourceLabel, &cm.MessageType, &cm.Text, &cm.Caption,
		&cm.OriginalText, &cm.OriginalCaption, &cm.QuotedMessageID, &cm.QuotedText,
		&isGroup, &isStatus, &isVO, &isFromMe,
		&isDel, &cm.DeletedAt, &cm.RevisionCount, &cm.EditedAt,
		&cm.MediaID, &cm.MediaPath, &cm.MimeType, &cm.FileName,
		&cm.SizeBytes, &cm.MediaStatus, &cm.FailureReason,
		&cm.ReceivedAt, &cm.Timestamp,
	)
	if err != nil {
		return cachedMessage{}, false
	}
	cm.IsGroup = isGroup != 0
	cm.IsStatus = isStatus != 0
	cm.IsViewOnce = isVO != 0
	cm.IsFromMe = isFromMe != 0
	cm.IsDeleted = isDel != 0
	return cm, true
}

func randomID(nBytes int) string {
	b := make([]byte, nBytes)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func isSafeMediaID(id string) bool {
	if len(id) < 8 || len(id) > 64 {
		return false
	}
	for _, r := range id {
		if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F')) {
			return false
		}
	}
	return true
}

func extFromMime(mime string) string {
	lower := strings.ToLower(mime)
	switch {
	case strings.Contains(lower, "webp"):
		return ".webp"
	case strings.Contains(lower, "png"):
		return ".png"
	case strings.Contains(lower, "jpeg"), strings.Contains(lower, "jpg"):
		return ".jpg"
	case strings.Contains(lower, "gif"):
		return ".gif"
	case strings.Contains(lower, "mp4"):
		return ".mp4"
	case strings.Contains(lower, "ogg"), strings.Contains(lower, "opus"):
		return ".ogg"
	case strings.Contains(lower, "mpeg"), strings.Contains(lower, "mp3"):
		return ".mp3"
	case strings.Contains(lower, "m4a"):
		return ".m4a"
	case strings.Contains(lower, "pdf"):
		return ".pdf"
	default:
		return ".bin"
	}
}

func normalizeUserJID(raw string) string {
	raw = strings.TrimSpace(strings.TrimPrefix(raw, "@"))
	raw = strings.TrimPrefix(raw, "+")
	if strings.Contains(raw, "@") {
		return raw
	}
	digits := strings.Map(func(r rune) rune {
		if r >= '0' && r <= '9' {
			return r
		}
		return -1
	}, raw)
	if strings.HasPrefix(digits, "0") && len(digits) >= 9 {
		digits = "62" + digits[1:]
	}
	return digits + "@s.whatsapp.net"
}

func (m *Manager) Close() {
	m.client.Disconnect()
	if m.cacheDB != nil {
		_ = m.cacheDB.Close()
	}
	_ = m.container.Close()
}
