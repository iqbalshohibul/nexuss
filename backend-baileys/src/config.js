import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const MAX_MEDIA_CACHE_BYTES = 160 * 1024 * 1024;
export const MAX_ANTI_DELETE_SIZE = 20 * 1024 * 1024;
export const MAX_STICKER_INPUT_SIZE = 64 * 1024 * 1024;
export const MAX_CACHED_MESSAGES = 1500;

export const DEFAULT_BOT_CONFIG = Object.freeze({
  botEnabled: true,
  prefix: '.',
  allowSelfChatCommands: true,
  antiDeleteEnabled: true,
  antiDeletePrivate: true,
  antiDeleteGroup: true,
  antiDeleteSaveMedia: true,
  antiDeleteTargetJid: '',
  antiEditEnabled: true,
  antiEditPrivate: true,
  antiEditGroup: true,
  antiEditNotify: true,
  antiEditTargetJid: '',
  viewOnceEnabled: true,
  autoPeekViewOnce: true,
  peekWatchQuoted: true,
  viewOnceNotify: true,
  viewOnceSaveMedia: true,
  viewOnceMaxSizeMb: 20,
  viewOnceTargetJid: '',
  syncHistoryOnConnect: true,
  loggingMode: 'on',
  loggingOnly: [],
  stickerEnabled: true,
  autoSticker: false,
  downloaderEnabled: true,
  groupEnabled: true,
  aiEnabled: true,
  stickerMaxDurationSec: 120,
  stickerTargetKb: 850,
  stickerMaxKb: 1000,
  stickerMaxFps: 15,
  stickerWebpQuality: 72,
  stickerIncludeAudioOpus: true,
  companionProfile: 'SAFARI_MACOS'
});

export function normalizeCompanionProfile(profile) {
  const val = String(profile || '').trim().toUpperCase();
  if (val === 'SAFARI_MACOS' || val === 'SAFARI' || val === 'MACOS') return 'SAFARI_MACOS';
  if (val === 'CHROME' || val === 'CHROME_LINUX' || val === 'UBUNTU') return 'CHROME';
  if (val === 'WINDOWS' || val === 'WINDOWS_DESKTOP' || val === 'DESKTOP') return 'WINDOWS';
  return 'SAFARI_MACOS';
}

export function normalizeConfig(input = {}) {
  const merged = { ...DEFAULT_BOT_CONFIG, ...input };
  merged.prefix = String(merged.prefix || '.').trim() || '.';
  merged.viewOnceMaxSizeMb = Number(merged.viewOnceMaxSizeMb) > 0 ? Number(merged.viewOnceMaxSizeMb) : 20;
  merged.companionProfile = normalizeCompanionProfile(merged.companionProfile);
  merged.antiDeleteTargetJid = String(merged.antiDeleteTargetJid || '').trim();
  merged.antiEditTargetJid = String(merged.antiEditTargetJid || '').trim();
  merged.viewOnceTargetJid = String(merged.viewOnceTargetJid || '').trim();
  merged.syncHistoryOnConnect = merged.syncHistoryOnConnect !== false;
  merged.peekWatchQuoted = merged.peekWatchQuoted !== false;
  const lm = String(merged.loggingMode || 'on').trim().toLowerCase();
  merged.loggingMode = lm === 'off' || lm === 'only' ? lm : 'on';
  merged.loggingOnly = Array.isArray(merged.loggingOnly)
    ? [...new Set(merged.loggingOnly.map((v) => stripDevice(String(v || '').trim())).filter(Boolean))]
    : [];
  return merged;
}

export function randomId(bytes = 16) {
  return crypto.randomBytes(bytes).toString('hex');
}

export function isSafeMediaId(id) {
  return typeof id === 'string' && /^[a-fA-F0-9_-]{4,64}$/.test(id.trim());
}

export function safeCachePath(cacheDir, fileName) {
  const cleanName = String(fileName || '').trim();
  if (!cleanName || cleanName === '.' || cleanName === '..') {
    throw new Error('nama file cache tidak valid');
  }
  if (cleanName.includes('/') || cleanName.includes('\\') || path.basename(cleanName) !== cleanName) {
    throw new Error('nama file cache mengandung path separator');
  }
  const absBase = path.resolve(cacheDir);
  const absTarget = path.resolve(absBase, cleanName);
  const rel = path.relative(absBase, absTarget);
  if (!rel || rel === '..' || rel.startsWith(`..${path.sep}`) || path.isAbsolute(rel)) {
    throw new Error('akses file di luar direktori cache ditolak');
  }
  return absTarget;
}

export function validateMediaFile(filePath, expectedSize = 0) {
  if (!filePath) throw new Error('path media kosong');
  const st = fs.statSync(filePath);
  if (!st.isFile()) throw new Error('path bukan file biasa');
  if (st.size <= 0) throw new Error('media file kosong (0 bytes)');
  if (expectedSize > 1024 && st.size < expectedSize / 2) {
    throw new Error(`media terpotong/rusak (dapat ${st.size} byte, harap ~${expectedSize} byte)`);
  }
  return st.size;
}

export function extFromMime(mimeType = '') {
  const m = String(mimeType).toLowerCase();
  if (m.includes('webp')) return '.webp';
  if (m.includes('png')) return '.png';
  if (m.includes('gif')) return '.gif';
  if (m.includes('jpeg') || m.includes('jpg')) return '.jpg';
  if (m.includes('mp4')) return '.mp4';
  if (m.includes('webm')) return '.webm';
  if (m.includes('ogg') || m.includes('opus')) return '.ogg';
  if (m.includes('mpeg') || m.includes('mp3')) return '.mp3';
  if (m.includes('pdf')) return '.pdf';
  return '.bin';
}

export function normalizeUserJid(raw = '') {
  const trimmed = String(raw).trim();
  if (!trimmed) return '';
  if (trimmed.includes('@')) return trimmed;
  const digits = trimmed.replace(/\D/g, '');
  return digits ? `${digits}@s.whatsapp.net` : trimmed;
}

export function jidUser(jid = '') {
  return String(jid || '').split('@')[0].split(':')[0];
}

export function isSameUserJid(a = '', b = '') {
  const ua = jidUser(a);
  const ub = jidUser(b);
  return Boolean(ua && ub && ua === ub);
}

export function resolveViewOnceDests(cfg, originChat = '', selfJid = '') {
  const target = String(cfg?.viewOnceTargetJid || '').trim();
  const origin = String(originChat || '').trim();
  const lower = target.toLowerCase();
  if (lower === 'both') {
    const dests = ['self'];
    if (origin && !isSameUserJid(origin, selfJid)) {
      dests.push(origin);
    }
    return dests;
  }
  if (lower === 'chat' || lower === 'same') {
    return [origin || 'self'];
  }
  if (!target || lower === 'owner') {
    return ['self'];
  }
  return [target];
}

export function formatWIB(ms = Date.now()) {
  const date = new Date(Number(ms) > 0 ? Number(ms) : Date.now());
  try {
    const fmt = new Intl.DateTimeFormat('en-GB', {
      timeZone: 'Asia/Jakarta',
      day: '2-digit',
      month: 'short',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false
    });
    return `${fmt.format(date)} WIB`;
  } catch {
    return `${date.toISOString()} WIB`;
  }
}

export function makeRevisionDedupeKey(messageId, revisionNumber, currentText) {
  return crypto
    .createHash('sha256')
    .update(`${messageId}|${revisionNumber}|${currentText}`)
    .digest('hex');
}

export function stripDevice(jid = '') {
  const s = String(jid || '').trim();
  const atIdx = s.indexOf('@');
  if (atIdx === -1) return s;
  const userPart = s.slice(0, atIdx);
  const serverPart = s.slice(atIdx);
  const colonIdx = userPart.indexOf(':');
  return colonIdx !== -1 ? `${userPart.slice(0, colonIdx)}${serverPart}` : s;
}

export function jidType(jid = '') {
  const s = String(jid || '');
  if (s.endsWith('@lid')) return 'lid';
  if (s.endsWith('@s.whatsapp.net')) return 'pn';
  if (s.endsWith('@g.us')) return 'group';
  if (s.endsWith('@newsletter')) return 'newsletter';
  if (s.endsWith('@broadcast')) return 'broadcast';
  return 'unknown';
}

const LOG_KEY_FIELDS = [
  'remoteJid',
  'remoteJidAlt',
  'participant',
  'participantAlt',
  'participantPn',
  'participantLid',
  'senderPn',
  'senderLid'
];

export function shouldLogKeys(cfg, keys = [], getPnForLid = () => null) {
  const mode = String(cfg?.loggingMode || 'on').toLowerCase();
  if (mode === 'off') return false;
  if (mode !== 'only') return true;
  const allow = Array.isArray(cfg?.loggingOnly)
    ? cfg.loggingOnly.map((v) => stripDevice(v)).filter(Boolean)
    : [];
  if (allow.length === 0) return false;
  const allowSet = new Set(allow);
  return keys.some((k) =>
    LOG_KEY_FIELDS.some((field) => {
      const raw = k?.[field];
      if (!raw) return false;
      const id = stripDevice(raw);
      if (allowSet.has(id)) return true;
      if (id.endsWith('@lid')) {
        const pn = getPnForLid(id);
        if (pn) {
          const normPn = stripDevice(String(pn).includes('@') ? pn : `${pn}@s.whatsapp.net`);
          if (allowSet.has(normPn)) return true;
        }
      }
      return false;
    })
  );
}
