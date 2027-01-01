package wa

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
)

func newTestManager(t *testing.T) (*Manager, string) {
	t.Helper()
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "nexus_wa.db")
	cacheDir := filepath.Join(dir, "wa_cache")
	if err := os.MkdirAll(cacheDir, 0o755); err != nil {
		t.Fatalf("mkdir cacheDir: %v", err)
	}
	cacheDB := openPersistentCacheDB("file:" + dbPath + "?_pragma=foreign_keys(1)")
	if cacheDB == nil {
		t.Fatalf("openPersistentCacheDB returned nil")
	}
	t.Cleanup(func() {
		_ = cacheDB.Close()
	})
	m := &Manager{
		cacheDB:        cacheDB,
		config:         DefaultBotConfig(),
		listeners:      make(map[chan OutgoingEvent]struct{}),
		cacheDir:       cacheDir,
		mediaCache:     make(map[string]cachedMedia, 16),
		groupNames:     make(map[string]string),
		forwardedVOIds: make(map[string]time.Time),
		quotedVOIds:    make(map[string]time.Time),
		lidToPN:        make(map[string]string),
		pendingVO:      make(map[string]bool),
		requestedVOIds: make(map[string]time.Time),
		pdoReqToMsgID:  make(map[string]string),
	}
	return m, dbPath
}

func TestConfigPersistence_AutoPeekAndIndependentAntiEdit(t *testing.T) {
	m, dbPath := newTestManager(t)
	cfg := DefaultBotConfig()
	cfg.AutoPeekViewOnce = false
	cfg.AntiDeleteEnabled = false
	cfg.AntiDeleteGroup = false
	cfg.AntiDeletePrivate = false
	cfg.AntiEditEnabled = true
	cfg.AntiEditGroup = true
	cfg.AntiEditPrivate = false
	cfg.AntiEditNotify = true
	m.UpdateConfig(cfg)

	// Reopen DB to verify persistence across restart
	reopenedDB := openPersistentCacheDB("file:" + dbPath + "?_pragma=foreign_keys(1)")
	if reopenedDB == nil {
		t.Fatalf("reopen cacheDB returned nil")
	}
	defer reopenedDB.Close()
	m2 := &Manager{cacheDB: reopenedDB, config: DefaultBotConfig()}
	got := m2.LoadConfigFromDB()

	if got.AutoPeekViewOnce {
		t.Fatalf("expected AutoPeekViewOnce=false after reload")
	}
	if got.AntiDeleteEnabled {
		t.Fatalf("expected AntiDeleteEnabled=false after reload")
	}
	if !got.AntiEditEnabled || !got.AntiEditGroup || got.AntiEditPrivate {
		t.Fatalf("unexpected independent AntiEdit flags after reload: %+v", got)
	}
}

func TestRecordMessageRevisionTx_MultiRevisionAndDedupe(t *testing.T) {
	m, _ := newTestManager(t)
	now := time.Now().UnixMilli()

	m.putCachedMessage(cachedMessage{
		MessageID:   "MSG_EDIT_1",
		ChatJID:     "628111@s.whatsapp.net",
		SenderJID:   "628222@s.whatsapp.net",
		SenderName:  "Budi",
		SourceLabel: "Chat Pribadi",
		MessageType: "TEXT",
		Text:        "versi asli",
		MediaStatus: "METADATA_ONLY",
		Timestamp:   now - 5000,
	})

	// Same content as original must be treated as duplicate/no-op
	sameRes, err := m.RecordMessageRevisionTx("MSG_EDIT_1", "628111@s.whatsapp.net", "628222@s.whatsapp.net", "Budi", "Chat Pribadi", "TEXT", "versi asli", "", false, false, now-4000, now-5000)
	if err != nil {
		t.Fatalf("same content err: %v", err)
	}
	if !sameRes.IsDuplicate {
		t.Fatalf("expected identical-to-original edit to be marked duplicate")
	}

	// Revision 1
	r1, err := m.RecordMessageRevisionTx("MSG_EDIT_1", "628111@s.whatsapp.net", "628222@s.whatsapp.net", "Budi", "Chat Pribadi", "TEXT", "revisi satu", "", false, false, now-3000, now-5000)
	if err != nil {
		t.Fatalf("rev1 err: %v", err)
	}
	if r1.IsDuplicate || r1.Revision.RevisionNumber != 1 {
		t.Fatalf("unexpected rev1: %+v", r1)
	}
	if r1.Revision.OriginalText != "versi asli" || r1.Revision.PreviousText != "versi asli" || r1.Revision.CurrentText != "revisi satu" {
		t.Fatalf("rev1 texts mismatch: %+v", r1.Revision)
	}

	// Duplicate rev1 resend
	dup1, err := m.RecordMessageRevisionTx("MSG_EDIT_1", "628111@s.whatsapp.net", "628222@s.whatsapp.net", "Budi", "Chat Pribadi", "TEXT", "revisi satu", "", false, false, now-2500, now-5000)
	if err != nil {
		t.Fatalf("dup1 err: %v", err)
	}
	if !dup1.IsDuplicate {
		t.Fatalf("expected duplicate rev1 resend to be ignored")
	}

	// Revision 2
	r2, err := m.RecordMessageRevisionTx("MSG_EDIT_1", "628111@s.whatsapp.net", "628222@s.whatsapp.net", "Budi", "Chat Pribadi", "TEXT", "revisi dua", "", false, false, now-2000, now-5000)
	if err != nil {
		t.Fatalf("rev2 err: %v", err)
	}
	if r2.Revision.RevisionNumber != 2 || r2.Revision.OriginalText != "versi asli" || r2.Revision.PreviousText != "revisi satu" {
		t.Fatalf("rev2 mismatch: %+v", r2.Revision)
	}

	// Revision 3
	r3, err := m.RecordMessageRevisionTx("MSG_EDIT_1", "628111@s.whatsapp.net", "628222@s.whatsapp.net", "Budi", "Chat Pribadi", "TEXT", "revisi tiga", "", false, false, now-1000, now-5000)
	if err != nil {
		t.Fatalf("rev3 err: %v", err)
	}
	if r3.Revision.RevisionNumber != 3 || r3.Revision.OriginalText != "versi asli" || r3.Revision.PreviousText != "revisi dua" {
		t.Fatalf("rev3 mismatch: %+v", r3.Revision)
	}

	revs, err := m.GetRevisionsForMessage("MSG_EDIT_1")
	if err != nil {
		t.Fatalf("GetRevisionsForMessage err: %v", err)
	}
	if len(revs) != 3 {
		t.Fatalf("expected 3 revisions, got %d", len(revs))
	}
}

func TestRecordMessageRevisionTx_CaptionAndMissingOriginal(t *testing.T) {
	m, _ := newTestManager(t)
	now := time.Now().UnixMilli()

	// Caption edit
	m.putCachedMessage(cachedMessage{
		MessageID:   "MSG_CAP_1",
		ChatJID:     "1203630001@g.us",
		SenderJID:   "628333@s.whatsapp.net",
		SenderName:  "Siti",
		SourceLabel: "Grup Uji",
		MessageType: "IMAGE",
		Caption:     "caption awal",
		IsGroup:     true,
		Timestamp:   now - 2000,
	})
	capRes, err := m.RecordMessageRevisionTx("MSG_CAP_1", "1203630001@g.us", "628333@s.whatsapp.net", "Siti", "Grup Uji", "IMAGE", "", "caption baru", true, false, now-1000, now-2000)
	if err != nil {
		t.Fatalf("caption edit err: %v", err)
	}
	if capRes.Revision.OriginalText != "caption awal" || capRes.Revision.CurrentText != "caption baru" {
		t.Fatalf("caption revision mismatch: %+v", capRes.Revision)
	}

	// Missing original in cache
	missRes, err := m.RecordMessageRevisionTx("MSG_MISS_1", "628444@s.whatsapp.net", "628444@s.whatsapp.net", "Andi", "Chat Pribadi", "TEXT", "isi baru tanpa asli", "", false, false, now, now)
	if err != nil {
		t.Fatalf("missing original err: %v", err)
	}
	if missRes.OriginalFound {
		t.Fatalf("expected OriginalFound=false")
	}
	if missRes.Revision.ProcessingStatus != "ORIGINAL_UNAVAILABLE" {
		t.Fatalf("expected ORIGINAL_UNAVAILABLE, got %s", missRes.Revision.ProcessingStatus)
	}
}

func TestPeekQueriesAndMediaValidation(t *testing.T) {
	m, _ := newTestManager(t)
	now := time.Now().UnixMilli()

	// Empty cache status
	emptyStatus := m.GetPeekStatus()
	if emptyStatus.TotalMessages != 0 || emptyStatus.CachedMediaFiles != 0 {
		t.Fatalf("expected empty status, got %+v", emptyStatus)
	}

	// Valid media file
	validPath := filepath.Join(m.cacheDir, "abcdef0123456789.jpg")
	if err := os.WriteFile(validPath, []byte("fake-jpeg-bytes"), 0o600); err != nil {
		t.Fatalf("write valid media: %v", err)
	}
	if sz, err := ValidateMediaFile(validPath, 15); err != nil || sz != 15 {
		t.Fatalf("expected valid media size 15, got sz=%d err=%v", sz, err)
	}

	// Empty 0-byte media file must fail validation
	emptyPath := filepath.Join(m.cacheDir, "0000000000000000.jpg")
	if err := os.WriteFile(emptyPath, []byte{}, 0o600); err != nil {
		t.Fatalf("write empty media: %v", err)
	}
	if _, err := ValidateMediaFile(emptyPath, 0); err == nil {
		t.Fatalf("expected ValidateMediaFile to reject 0-byte file")
	}

	m.putCachedMessage(cachedMessage{
		MessageID:       "VO_SAVED_1",
		ChatJID:         "628111@s.whatsapp.net",
		SenderJID:       "628111@s.whatsapp.net",
		SenderName:      "Rina",
		SourceLabel:     "Chat Pribadi",
		MessageType:     "IMAGE",
		Caption:         "rahasia sekali lihat",
		QuotedMessageID: "Q_100",
		QuotedText:      "pesan dikutip",
		IsViewOnce:      true,
		MediaID:         "abcdef0123456789",
		MediaPath:       validPath,
		MimeType:        "image/jpeg",
		SizeBytes:       15,
		MediaStatus:     "SAVED",
		Timestamp:       now - 1000,
	})
	m.putCachedMessage(cachedMessage{
		MessageID:     "VO_MISS_1",
		ChatJID:       "1203630001@g.us",
		SenderJID:     "628555@s.whatsapp.net",
		SenderName:    "Dina",
		SourceLabel:   "Grup Uji",
		MessageType:   "VIEW_ONCE_LOCKED",
		IsGroup:       true,
		IsViewOnce:    true,
		MediaStatus:   "UNAVAILABLE",
		FailureReason: "payload unavailable",
		Timestamp:     now - 500,
	})
	m.putCachedMessage(cachedMessage{
		MessageID:   "DEL_1",
		ChatJID:     "628999@s.whatsapp.net",
		SenderJID:   "628999@s.whatsapp.net",
		SenderName:  "Tono",
		SourceLabel: "Chat Pribadi",
		MessageType: "TEXT",
		Text:        "halo terhapus",
		Timestamp:   now,
	})
	m.MarkMessageDeletedDB("DEL_1", now)

	// Duplicate putCachedMessage must preserve SAVED media & is_view_once
	m.putCachedMessage(cachedMessage{
		MessageID:   "VO_SAVED_1",
		ChatJID:     "628111@s.whatsapp.net",
		SenderJID:   "628111@s.whatsapp.net",
		SenderName:  "Rina",
		MessageType: "IMAGE",
		IsViewOnce:  false,
		MediaStatus: "METADATA_ONLY",
		Timestamp:   now - 1000,
	})

	voItems, err := m.QueryPeekMessages(PeekQuery{Category: "viewonce"})
	if err != nil || len(voItems) != 2 {
		t.Fatalf("expected 2 viewonce items, got %d (err=%v)", len(voItems), err)
	}

	byID, err := m.QueryPeekMessages(PeekQuery{ID: "VO_SAVED_1"})
	if err != nil || len(byID) != 1 || !byID[0].MediaAvailable || !byID[0].IsViewOnce {
		t.Fatalf("expected VO_SAVED_1 available & viewonce, got %+v (err=%v)", byID, err)
	}

	byFrom, err := m.QueryPeekMessages(PeekQuery{From: "rina"})
	if err != nil || len(byFrom) != 1 {
		t.Fatalf("expected 1 item from rina, got %d (err=%v)", len(byFrom), err)
	}

	bySearch, err := m.QueryPeekMessages(PeekQuery{Search: "rahasia"})
	if err != nil || len(bySearch) != 1 {
		t.Fatalf("expected 1 search result, got %d (err=%v)", len(bySearch), err)
	}

	byChat, err := m.QueryPeekMessages(PeekQuery{ChatJID: "1203630001@g.us"})
	if err != nil || len(byChat) != 1 || byChat[0].MediaAvailable {
		t.Fatalf("expected 1 unavailable group item, got %+v (err=%v)", byChat, err)
	}

	deleted, err := m.QueryPeekMessages(PeekQuery{Category: "deleted"})
	if err != nil || len(deleted) != 1 || deleted[0].MessageID != "DEL_1" {
		t.Fatalf("expected DEL_1 in deleted query, got %+v (err=%v)", deleted, err)
	}

	notFound, err := m.QueryPeekMessages(PeekQuery{ID: "DOES_NOT_EXIST"})
	if err != nil || len(notFound) != 0 {
		t.Fatalf("expected 0 results for missing id, got %d (err=%v)", len(notFound), err)
	}
}

func TestSafeCachePath_RejectsTraversal(t *testing.T) {
	base := t.TempDir()
	okPath, err := SafeCachePath(base, "abcdef1234.jpg")
	if err != nil {
		t.Fatalf("expected valid path, got err=%v", err)
	}
	if filepath.Dir(okPath) != filepath.Clean(base) {
		t.Fatalf("expected path inside base dir, got %s (base %s)", okPath, base)
	}

	badInputs := []string{
		"",
		".",
		"..",
		"../secret.jpg",
		"sub/file.jpg",
		`sub\file.jpg`,
		"/etc/passwd",
	}
	for _, bad := range badInputs {
		if _, err := SafeCachePath(base, bad); err == nil {
			t.Fatalf("expected SafeCachePath to reject %q", bad)
		}
	}
}

func TestResolveViewOnceDests_AndQuotedDedup(t *testing.T) {
	m, _ := newTestManager(t)
	origin := types.NewJID("6287777777", types.DefaultUserServer)

	cfg := DefaultBotConfig()
	cfg.ViewOnceTargetJid = "owner"
	if got := m.resolveViewOnceDests(cfg, origin); len(got) != 1 || got[0] != "self" {
		t.Fatalf("owner dest mismatch: %+v", got)
	}

	cfg.ViewOnceTargetJid = "same"
	if got := m.resolveViewOnceDests(cfg, origin); len(got) != 1 || got[0] != origin.String() {
		t.Fatalf("same dest mismatch: %+v", got)
	}

	cfg.ViewOnceTargetJid = "both"
	both := m.resolveViewOnceDests(cfg, origin)
	if len(both) != 2 || both[0] != "self" || both[1] != origin.String() {
		t.Fatalf("both dest mismatch: %+v", both)
	}

	if !m.markQuotedVODedup("STANZA_1") {
		t.Fatalf("expected first markQuotedVODedup to return true")
	}
	if m.markQuotedVODedup("STANZA_1") {
		t.Fatalf("expected duplicate markQuotedVODedup to return false")
	}
}

func TestPDORequestCorrelation_AndQuotedViewOnceUnwrap(t *testing.T) {
	m, _ := newTestManager(t)
	m.markPendingVO("VO_ORIG_1")
	m.recordPDORequest("PDO_REQ_99", "VO_ORIG_1")
	if got := m.consumePDORequest("PDO_REQ_99"); got != "VO_ORIG_1" {
		t.Fatalf("expected VO_ORIG_1, got %q", got)
	}
	if again := m.consumePDORequest("PDO_REQ_99"); again != "" {
		t.Fatalf("expected empty after consume, got %q", again)
	}
	m.resolvePendingVO("VO_ORIG_1")
	if m.hasPendingVO("VO_ORIG_1") {
		t.Fatalf("expected VO_ORIG_1 pending cleared")
	}

	wrapped := &waE2E.Message{
		ViewOnceMessageV2: &waE2E.FutureProofMessage{
			Message: &waE2E.Message{
				ImageMessage: &waE2E.ImageMessage{
					Caption: proto.String("rahasia"),
				},
			},
		},
	}
	inner, isVO := unwrapMessage(wrapped)
	if !isVO || inner == nil || inner.GetImageMessage() == nil {
		t.Fatalf("expected ViewOnceMessageV2 to unwrap with isVO=true, got isVO=%v inner=%v", isVO, inner)
	}
}

