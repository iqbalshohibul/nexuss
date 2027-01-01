import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import {
  MAX_MEDIA_CACHE_BYTES,
  DEFAULT_BOT_CONFIG,
  normalizeConfig,
  makeRevisionDedupeKey,
  validateMediaFile
} from './config.js';

export class NexusCacheStore {
  constructor(dbPath, cacheDir) {
    this.dbPath = dbPath;
    this.cacheDir = cacheDir;
    fs.mkdirSync(path.dirname(dbPath), { recursive: true });
    fs.mkdirSync(cacheDir, { recursive: true });
    this.db = new DatabaseSync(dbPath);
    this.initSchema();
  }

  initSchema() {
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA busy_timeout = 5000;

      CREATE TABLE IF NOT EXISTS ad_messages (
        message_id TEXT PRIMARY KEY,
        chat_jid TEXT NOT NULL,
        sender_jid TEXT NOT NULL,
        sender_name TEXT NOT NULL,
        source_label TEXT DEFAULT '',
        message_type TEXT NOT NULL,
        text_content TEXT DEFAULT '',
        caption TEXT DEFAULT '',
        original_text TEXT DEFAULT '',
        original_caption TEXT DEFAULT '',
        quoted_message_id TEXT DEFAULT '',
        quoted_text TEXT DEFAULT '',
        is_group INTEGER DEFAULT 0,
        is_status INTEGER DEFAULT 0,
        is_view_once INTEGER DEFAULT 0,
        is_from_me INTEGER DEFAULT 0,
        is_deleted INTEGER DEFAULT 0,
        deleted_at INTEGER DEFAULT 0,
        revision_count INTEGER DEFAULT 0,
        edited_at INTEGER DEFAULT 0,
        media_id TEXT DEFAULT '',
        media_path TEXT DEFAULT '',
        mime_type TEXT DEFAULT '',
        file_name TEXT DEFAULT '',
        size_bytes INTEGER DEFAULT 0,
        media_status TEXT DEFAULT '',
        failure_reason TEXT DEFAULT '',
        received_at INTEGER DEFAULT 0,
        timestamp INTEGER NOT NULL
      );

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

      CREATE TABLE IF NOT EXISTS lid_mappings (
        lid TEXT PRIMARY KEY,
        pn TEXT NOT NULL,
        updated_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_lid_pn ON lid_mappings(pn);
    `);
  }

  close() {
    try {
      this.db.close();
    } catch {
      // ignore close errors
    }
  }

  upsertLidMapping(lid, pn) {
    const cleanLid = String(lid || '').trim();
    const cleanPn = String(pn || '').trim();
    if (!cleanLid.endsWith('@lid') || !cleanPn.endsWith('@s.whatsapp.net')) return;
    this.db
      .prepare(
        `INSERT INTO lid_mappings (lid, pn, updated_at)
         VALUES (?, ?, ?)
         ON CONFLICT(lid) DO UPDATE SET pn = excluded.pn, updated_at = excluded.updated_at`
      )
      .run(cleanLid, cleanPn, Date.now());
  }

  getPnForLid(lid) {
    if (!lid) return null;
    const row = this.db.prepare('SELECT pn FROM lid_mappings WHERE lid = ? LIMIT 1').get(String(lid).trim());
    return row?.pn || null;
  }

  getLidForPn(pn) {
    if (!pn) return null;
    const row = this.db.prepare('SELECT lid FROM lid_mappings WHERE pn = ? ORDER BY updated_at DESC LIMIT 1').get(String(pn).trim());
    return row?.lid || null;
  }

  getAllLidMappings() {
    return this.db.prepare('SELECT lid, pn FROM lid_mappings').all();
  }

  saveConfig(cfg) {
    const normalized = normalizeConfig(cfg);
    this.db
      .prepare(
        `INSERT INTO bot_config (id, config_json, updated_at)
         VALUES (1, ?, ?)
         ON CONFLICT(id) DO UPDATE SET config_json = excluded.config_json, updated_at = excluded.updated_at`
      )
      .run(JSON.stringify(normalized), Date.now());
    return normalized;
  }

  loadConfig() {
    const row = this.db.prepare('SELECT config_json FROM bot_config WHERE id = 1').get();
    if (!row?.config_json) return { ...DEFAULT_BOT_CONFIG };
    try {
      return normalizeConfig(JSON.parse(row.config_json));
    } catch {
      return { ...DEFAULT_BOT_CONFIG };
    }
  }

  upsertMessage(msg) {
    if (!msg?.messageId) return;
    const now = Date.now();
    this.db
      .prepare(
        `INSERT INTO ad_messages (
          message_id, chat_jid, sender_jid, sender_name, source_label,
          message_type, text_content, caption, original_text, original_caption,
          quoted_message_id, quoted_text, is_group, is_status, is_view_once,
          is_from_me, is_deleted, deleted_at, revision_count, edited_at,
          media_id, media_path, mime_type, file_name, size_bytes,
          media_status, failure_reason, received_at, timestamp
        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(message_id) DO UPDATE SET
          sender_name = CASE WHEN excluded.sender_name != '' THEN excluded.sender_name ELSE ad_messages.sender_name END,
          source_label = CASE WHEN excluded.source_label != '' THEN excluded.source_label ELSE ad_messages.source_label END,
          message_type = CASE WHEN ad_messages.message_type = '' OR ad_messages.message_type = 'TEXT' THEN excluded.message_type ELSE ad_messages.message_type END,
          text_content = CASE WHEN excluded.text_content != '' THEN excluded.text_content ELSE ad_messages.text_content END,
          caption = CASE WHEN excluded.caption != '' THEN excluded.caption ELSE ad_messages.caption END,
          original_text = CASE WHEN ad_messages.original_text != '' THEN ad_messages.original_text ELSE excluded.original_text END,
          original_caption = CASE WHEN ad_messages.original_caption != '' THEN ad_messages.original_caption ELSE excluded.original_caption END,
          quoted_message_id = CASE WHEN ad_messages.quoted_message_id != '' THEN ad_messages.quoted_message_id ELSE excluded.quoted_message_id END,
          quoted_text = CASE WHEN ad_messages.quoted_text != '' THEN ad_messages.quoted_text ELSE excluded.quoted_text END,
          is_view_once = CASE WHEN ad_messages.is_view_once = 1 OR excluded.is_view_once = 1 THEN 1 ELSE 0 END,
          is_deleted = CASE WHEN ad_messages.is_deleted = 1 OR excluded.is_deleted = 1 THEN 1 ELSE 0 END,
          media_id = CASE WHEN excluded.media_id != '' THEN excluded.media_id ELSE ad_messages.media_id END,
          media_path = CASE WHEN excluded.media_path != '' THEN excluded.media_path ELSE ad_messages.media_path END,
          mime_type = CASE WHEN excluded.mime_type != '' THEN excluded.mime_type ELSE ad_messages.mime_type END,
          file_name = CASE WHEN excluded.file_name != '' THEN excluded.file_name ELSE ad_messages.file_name END,
          size_bytes = CASE WHEN excluded.size_bytes > 0 THEN excluded.size_bytes ELSE ad_messages.size_bytes END,
          media_status = CASE WHEN ad_messages.media_status = 'SAVED' THEN 'SAVED' WHEN excluded.media_status != '' THEN excluded.media_status ELSE ad_messages.media_status END,
          failure_reason = CASE WHEN ad_messages.media_status = 'SAVED' OR excluded.media_status = 'SAVED' THEN '' WHEN excluded.failure_reason != '' THEN excluded.failure_reason ELSE ad_messages.failure_reason END`
      )
      .run(
        msg.messageId,
        msg.chatJid || '',
        msg.senderJid || '',
        msg.senderName || '',
        msg.sourceLabel || '',
        msg.messageType || 'TEXT',
        msg.text || '',
        msg.caption || '',
        msg.originalText ?? msg.text ?? '',
        msg.originalCaption ?? msg.caption ?? '',
        msg.quotedMessageId || '',
        msg.quotedText || '',
        msg.isGroup ? 1 : 0,
        msg.isStatus ? 1 : 0,
        msg.isViewOnce ? 1 : 0,
        msg.isFromMe ? 1 : 0,
        msg.isDeleted ? 1 : 0,
        msg.deletedAt || 0,
        msg.revisionCount || 0,
        msg.editedAt || 0,
        msg.mediaId || '',
        msg.mediaPath || '',
        msg.mimeType || '',
        msg.fileName || '',
        msg.sizeBytes || 0,
        msg.mediaStatus || '',
        msg.failureReason || '',
        msg.receivedAt || now,
        msg.timestamp || now
      );
  }

  getMessage(messageId) {
    if (!messageId) return null;
    const row = this.db.prepare('SELECT * FROM ad_messages WHERE message_id = ? LIMIT 1').get(messageId);
    return row ? this.rowToDto(row) : null;
  }

  getCachedMediaById(mediaId) {
    if (!mediaId) return null;
    const row = this.db
      .prepare('SELECT media_id, media_path, mime_type, file_name, size_bytes FROM ad_messages WHERE media_id = ? LIMIT 1')
      .get(mediaId);
    if (!row?.media_path) return null;
    try {
      const size = validateMediaFile(row.media_path, 0);
      return {
        mediaId: row.media_id,
        path: row.media_path,
        mimeType: row.mime_type || 'application/octet-stream',
        fileName: row.file_name || '',
        sizeBytes: size
      };
    } catch {
      return null;
    }
  }

  getCachedMediaByMessageId(messageId) {
    if (!messageId) return null;
    const row = this.db
      .prepare("SELECT media_id, media_path, mime_type, file_name, size_bytes FROM ad_messages WHERE message_id = ? AND media_id != '' AND media_path != '' LIMIT 1")
      .get(messageId);
    if (!row?.media_path) return null;
    try {
      const size = validateMediaFile(row.media_path, 0);
      return {
        mediaId: row.media_id,
        path: row.media_path,
        mimeType: row.mime_type || 'application/octet-stream',
        fileName: row.file_name || '',
        sizeBytes: size
      };
    } catch {
      return null;
    }
  }

  getLatestCachedViewOnce() {
    const row = this.db
      .prepare("SELECT * FROM ad_messages WHERE is_view_once = 1 AND media_id != '' AND media_path != '' ORDER BY timestamp DESC LIMIT 1")
      .get();
    if (!row) return null;
    try {
      const size = validateMediaFile(row.media_path, 0);
      const dto = this.rowToDto(row);
      dto.sizeBytes = size;
      dto.mediaAvailable = true;
      return dto;
    } catch {
      return null;
    }
  }

  markDeleted(messageId, deletedAt = Date.now()) {
    if (!messageId) return;
    this.db
      .prepare('UPDATE ad_messages SET is_deleted = 1, deleted_at = ? WHERE message_id = ?')
      .run(deletedAt, messageId);
  }

  recordRevisionTx({
    messageId,
    chatJid = '',
    senderJid = '',
    senderName = '',
    sourceLabel = '',
    messageType = 'TEXT',
    newText = '',
    newCaption = '',
    isGroup = false,
    isStatus = false,
    editTimestamp = Date.now(),
    originalTimestamp = Date.now()
  }) {
    const current = String(newText || newCaption || '').trim();
    const now = Date.now();
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const row = this.db.prepare('SELECT * FROM ad_messages WHERE message_id = ? LIMIT 1').get(messageId);
      const originalFound = Boolean(row);
      let originalText = '';
      let previousText = '';
      let existingRevCount = 0;

      if (row) {
        originalText = String(row.original_text || row.original_caption || row.text_content || row.caption || '').trim();
        existingRevCount = Number(row.revision_count || 0);
      }

      const lastRev = this.db
        .prepare('SELECT revision_number, current_text, original_text FROM message_revisions WHERE message_id = ? ORDER BY revision_number DESC LIMIT 1')
        .get(messageId);

      let previousAvailable = false;
      if (lastRev) {
        previousText = String(lastRev.current_text || '');
        if (!originalText && lastRev.original_text) originalText = String(lastRev.original_text);
        existingRevCount = Math.max(existingRevCount, Number(lastRev.revision_number || 0));
        previousAvailable = true;
      } else if (originalText) {
        previousText = originalText;
        previousAvailable = true;
      }

      // Deduplicate identical content against the most recent text/original
      if (current && current === previousText) {
        this.db.exec('COMMIT');
        return {
          isDuplicate: true,
          originalFound,
          previousAvailable,
          revision: {
            messageId,
            revisionNumber: existingRevCount,
            originalText,
            previousText,
            currentText: current,
            editTimestamp,
            processingStatus: 'DUPLICATE'
          }
        };
      }

      const revisionNumber = existingRevCount + 1;
      const dedupeKey = makeRevisionDedupeKey(messageId, revisionNumber, current);
      const status = originalFound ? 'RECORDED' : 'ORIGINAL_UNAVAILABLE';

      const insertRes = this.db
        .prepare(
          `INSERT OR IGNORE INTO message_revisions (
            message_id, chat_jid, sender_jid, sender_name, source_label,
            message_type, revision_number, original_text, previous_text,
            current_text, edit_timestamp, processing_status, dedupe_key, created_at
          ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)`
        )
        .run(
          messageId,
          chatJid,
          senderJid,
          senderName,
          sourceLabel,
          messageType,
          revisionNumber,
          originalText,
          previousText,
          current,
          editTimestamp,
          status,
          dedupeKey,
          now
        );

      if (insertRes.changes === 0) {
        this.db.exec('COMMIT');
        return {
          isDuplicate: true,
          originalFound,
          previousAvailable,
          revision: {
            messageId,
            revisionNumber: existingRevCount,
            originalText,
            previousText,
            currentText: current,
            editTimestamp,
            processingStatus: 'DUPLICATE'
          }
        };
      }

      if (row) {
        this.db
          .prepare(
            `UPDATE ad_messages SET
              text_content = CASE WHEN ? != '' THEN ? ELSE text_content END,
              caption = CASE WHEN ? != '' THEN ? ELSE caption END,
              original_text = CASE WHEN original_text = '' THEN ? ELSE original_text END,
              revision_count = ?,
              edited_at = ?
             WHERE message_id = ?`
          )
          .run(newText, newText, newCaption, newCaption, originalText, revisionNumber, editTimestamp, messageId);
      } else {
        this.db
          .prepare(
            `INSERT INTO ad_messages (
              message_id, chat_jid, sender_jid, sender_name, source_label,
              message_type, text_content, caption, original_text, original_caption,
              is_group, is_status, revision_count, edited_at, media_status, received_at, timestamp
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`
          )
          .run(
            messageId,
            chatJid,
            senderJid,
            senderName,
            sourceLabel,
            messageType,
            newText || current,
            newCaption,
            '',
            '',
            isGroup ? 1 : 0,
            isStatus ? 1 : 0,
            revisionNumber,
            editTimestamp,
            'METADATA_ONLY',
            now,
            originalTimestamp || editTimestamp
          );
      }

      this.db.exec('COMMIT');
      return {
        isDuplicate: false,
        originalFound,
        previousAvailable,
        revision: {
          id: Number(insertRes.lastInsertRowid),
          messageId,
          chatJid,
          senderJid,
          senderName,
          sourceLabel,
          messageType,
          revisionNumber,
          originalText,
          previousText,
          currentText: current,
          editTimestamp,
          processingStatus: status,
          dedupeKey,
          createdAt: now
        }
      };
    } catch (err) {
      this.db.exec('ROLLBACK');
      throw err;
    }
  }

  getRevisionsForMessage(messageId) {
    if (!messageId) return [];
    const rows = this.db
      .prepare('SELECT * FROM message_revisions WHERE message_id = ? ORDER BY revision_number ASC')
      .all(messageId);
    return rows.map((r) => ({
      id: r.id,
      messageId: r.message_id,
      chatJid: r.chat_jid,
      senderJid: r.sender_jid,
      senderName: r.sender_name,
      sourceLabel: r.source_label || '',
      messageType: r.message_type,
      revisionNumber: r.revision_number,
      originalText: r.original_text || '',
      previousText: r.previous_text || '',
      currentText: r.current_text || '',
      editTimestamp: r.edit_timestamp,
      processingStatus: r.processing_status || 'RECORDED',
      dedupeKey: r.dedupe_key,
      createdAt: r.created_at
    }));
  }

  queryPeekMessages({ id = '', from = '', q = '', chat = '', type = '', limit = 30 } = {}) {
    const conds = [];
    const params = [];

    if (String(id).trim()) {
      conds.push('message_id = ?');
      params.push(String(id).trim());
    }
    if (String(from).trim()) {
      const like = `%${String(from).trim().toLowerCase()}%`;
      conds.push('(LOWER(sender_name) LIKE ? OR LOWER(sender_jid) LIKE ?)');
      params.push(like, like);
    }
    if (String(q).trim()) {
      const like = `%${String(q).trim().toLowerCase()}%`;
      conds.push('(LOWER(text_content) LIKE ? OR LOWER(caption) LIKE ? OR LOWER(file_name) LIKE ? OR LOWER(original_text) LIKE ?)');
      params.push(like, like, like, like);
    }
    if (String(chat).trim()) {
      conds.push('chat_jid = ?');
      params.push(String(chat).trim());
    }
    const cat = String(type || '').trim().toLowerCase();
    if (cat === 'deleted') conds.push('is_deleted = 1');
    else if (cat === 'viewonce') conds.push('is_view_once = 1');
    else if (cat === 'edited') conds.push('revision_count > 0');

    const safeLimit = Math.min(Math.max(Number(limit) || 30, 1), 200);
    const where = conds.length ? `WHERE ${conds.join(' AND ')}` : '';
    const orderBy = cat === 'edited' ? 'edited_at DESC, timestamp DESC' : 'timestamp DESC';
    const rows = this.db.prepare(`SELECT * FROM ad_messages ${where} ORDER BY ${orderBy} LIMIT ?`).all(...params, safeLimit);
    return rows.map((r) => this.rowToDto(r));
  }

  getPeekStatus(cfg) {
    const totals = this.db
      .prepare(
        `SELECT
          COUNT(*) AS total,
          SUM(CASE WHEN is_view_once = 1 THEN 1 ELSE 0 END) AS vo,
          SUM(CASE WHEN is_deleted = 1 THEN 1 ELSE 0 END) AS del,
          SUM(CASE WHEN revision_count > 0 THEN 1 ELSE 0 END) AS edited
         FROM ad_messages`
      )
      .get();
    const revRow = this.db.prepare('SELECT COUNT(*) AS cnt FROM message_revisions').get();
    let files = 0;
    let bytes = 0;
    try {
      for (const name of fs.readdirSync(this.cacheDir)) {
        if (name.endsWith('.tmp')) continue;
        const st = fs.statSync(path.join(this.cacheDir, name));
        if (st.isFile()) {
          files++;
          bytes += st.size;
        }
      }
    } catch {
      // ignore missing cache dir
    }

    return {
      totalMessages: Number(totals?.total || 0),
      viewOnceCount: Number(totals?.vo || 0),
      deletedCount: Number(totals?.del || 0),
      editedCount: Number(totals?.edited || 0),
      revisionCount: Number(revRow?.cnt || 0),
      cachedMediaFiles: files,
      cachedMediaBytes: bytes,
      maxCacheBytes: MAX_MEDIA_CACHE_BYTES,
      autoPeekViewOnce: Boolean(cfg?.autoPeekViewOnce),
      viewOnceSaveMedia: Boolean(cfg?.viewOnceSaveMedia),
      antiEditEnabled: Boolean(cfg?.antiEditEnabled),
      antiEditGroup: Boolean(cfg?.antiEditGroup),
      antiEditPrivate: Boolean(cfg?.antiEditPrivate)
    };
  }

  pruneCacheFiles(maxBytes = MAX_MEDIA_CACHE_BYTES) {
    try {
      const entries = fs
        .readdirSync(this.cacheDir)
        .filter((n) => !n.endsWith('.tmp'))
        .map((n) => {
          const full = path.join(this.cacheDir, n);
          const st = fs.statSync(full);
          return { full, size: st.size, mtime: st.mtimeMs, isFile: st.isFile() };
        })
        .filter((e) => e.isFile)
        .sort((a, b) => a.mtime - b.mtime);

      let total = entries.reduce((acc, e) => acc + e.size, 0);
      if (total <= maxBytes) return;
      const target = Math.floor(maxBytes * 0.75);
      for (const e of entries) {
        if (total <= target) break;
        try {
          fs.unlinkSync(e.full);
          total -= e.size;
        } catch {
          // ignore
        }
      }
    } catch {
      // ignore
    }
  }

  rowToDto(r) {
    let mediaAvailable = false;
    let sizeBytes = Number(r.size_bytes || 0);
    if (r.media_id && r.media_path) {
      try {
        sizeBytes = validateMediaFile(r.media_path, 0);
        mediaAvailable = true;
      } catch {
        mediaAvailable = false;
      }
    }
    return {
      messageId: r.message_id,
      chatJid: r.chat_jid,
      senderJid: r.sender_jid,
      senderName: r.sender_name,
      sourceLabel: r.source_label || '',
      messageType: r.message_type,
      text: r.text_content || '',
      caption: r.caption || '',
      originalText: r.original_text || '',
      originalCaption: r.original_caption || '',
      quotedMessageId: r.quoted_message_id || '',
      quotedText: r.quoted_text || '',
      isGroup: Boolean(r.is_group),
      isStatus: Boolean(r.is_status),
      isViewOnce: Boolean(r.is_view_once),
      isFromMe: Boolean(r.is_from_me),
      isDeleted: Boolean(r.is_deleted),
      deletedAt: Number(r.deleted_at || 0),
      revisionCount: Number(r.revision_count || 0),
      editedAt: Number(r.edited_at || 0),
      mediaId: r.media_id || '',
      mimeType: r.mime_type || '',
      fileName: r.file_name || '',
      sizeBytes,
      mediaAvailable,
      mediaStatus: r.media_status || '',
      failureReason: r.failure_reason || '',
      receivedAt: Number(r.received_at || 0),
      timestamp: Number(r.timestamp || 0)
    };
  }
}
