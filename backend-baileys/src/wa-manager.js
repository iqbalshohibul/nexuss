import fs from 'node:fs';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import {
  DEFAULT_BOT_CONFIG,
  MAX_ANTI_DELETE_SIZE,
  extFromMime,
  formatWIB,
  isSameUserJid,
  jidUser,
  normalizeCompanionProfile,
  normalizeConfig,
  normalizeUserJid,
  randomId,
  resolveViewOnceDests,
  safeCachePath,
  shouldLogKeys,
  stripDevice,
  validateMediaFile
} from './config.js';
import {
  extractContextInfo,
  extractMessageDetails,
  extractProtocolMessage,
  extractSecretEncryptedEdit,
  hasDecryptableMedia,
  hasViewOnceWrapper,
  isBotReplyText,
  isDownloadable,
  isEditProtocol,
  isRevokeProtocol,
  isViewOnceStub,
  unwrapMessage
} from './message-parser.js';
import { attachViewOnceFanoutHook, createViewOnceResendRequester } from './viewonce-hooks.js';
import { sendSoundStickerWithBaileys } from './sound-sticker.js';

const execFileAsync = promisify(execFile);

const QUOTED_WATCH_DEDUPE_MS = 10 * 60 * 1000;
const RECONNECT_DELAY_MS = 4000;
const MAX_RAW_MESSAGE_CACHE = 1200;
const MAX_RETRY_COUNTER_CACHE = 1000;

export function createRetryCounterCache(maxEntries = MAX_RETRY_COUNTER_CACHE) {
  const map = new Map();
  return {
    get: (key) => map.get(key),
    set: (key, value) => {
      if (key == null) return false;
      map.set(key, value);
      if (map.size > maxEntries) {
        map.delete(map.keys().next().value);
      }
      return true;
    },
    del: (key) => map.delete(key),
    flushAll: () => map.clear()
  };
}

function toTimestampMs(val) {
  if (typeof val === 'number' && Number.isFinite(val)) {
    return val < 1e12 ? val * 1000 : val;
  }
  if (typeof val === 'bigint') {
    const n = Number(val);
    return n < 1e12 ? n * 1000 : n;
  }
  if (val && typeof val.toNumber === 'function') {
    const n = val.toNumber();
    return n < 1e12 ? n * 1000 : n;
  }
  return Date.now();
}

function getDisconnectStatusCode(lastDisconnect) {
  const err = lastDisconnect?.error;
  return err?.output?.statusCode || err?.data?.statusCode || err?.statusCode || 0;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function createFallbackLogger(level = 'warn') {
  const noop = () => {};
  const logger = {
    level,
    trace: noop,
    debug: noop,
    info: (...args) => {
      if (level === 'info' || level === 'debug' || level === 'trace') console.info(...args);
    },
    warn: (...args) => console.warn(...args),
    error: (...args) => console.error(...args),
    fatal: (...args) => console.error(...args),
    child: () => logger
  };
  return logger;
}

export class BaileysManager {
  constructor({
    store,
    authDir,
    tempDir,
    cacheDir,
    baileysLoader = () => import('@whiskeysockets/baileys'),
    loggerLoader = () => import('pino'),
    logger = null
  }) {
    this.store = store;
    this.authDir = authDir;
    this.tempDir = tempDir;
    this.cacheDir = cacheDir || path.join(tempDir, 'cache');
    this.baileysLoader = baileysLoader;
    this.loggerLoader = loggerLoader;
    this.customLoggerProvided = Boolean(logger);
    this.logger = logger || createFallbackLogger(process.env.LOG_LEVEL || 'warn');

    fs.mkdirSync(this.authDir, { recursive: true });
    fs.mkdirSync(this.tempDir, { recursive: true });
    fs.mkdirSync(this.cacheDir, { recursive: true });

    this.baileys = null;
    this.sock = null;
    this.connected = false;
    this.jid = '';
    this.selfJid = '';
    this.pairingPhone = '';
    this.config = this.store.loadConfig ? this.store.loadConfig() : { ...DEFAULT_BOT_CONFIG };

    this.subscribers = new Set();
    this.lidToPn = new Map();
    if (typeof this.store.getAllLidMappings === 'function') {
      try {
        for (const row of this.store.getAllLidMappings()) {
          if (row?.lid && row?.pn) this.lidToPn.set(stripDevice(row.lid), stripDevice(row.pn));
        }
      } catch {
        // ignore startup cache load errors
      }
    }
    this.groupNameCache = new Map();
    this.quotedWatchSeen = new Map();
    this.voDelivered = new Set();
    this.viewOnceCache = new Map();
    this.rawMessageCache = new Map();
    this.msgRetryCounterCache = createRetryCounterCache();
    this.pdoRequestedIds = new Set();
    this.viewOncePromises = new Map();
    this.requestViewOnceResend = createViewOnceResendRequester();
    this.reconnectTimer = null;
    this.shuttingDown = false;
    this.ffmpegAvailable = false;
    this.connectingPromise = null;
  }

  async ensureLogger() {
    if (this.customLoggerProvided || this.pinoLoaded) return this.logger;
    this.pinoLoaded = true;
    try {
      const mod = await this.loggerLoader();
      const pinoFn = mod?.default || mod;
      if (typeof pinoFn === 'function') {
        this.logger = pinoFn({ level: process.env.LOG_LEVEL || 'warn' });
      }
    } catch {
      // keep fallback logger when pino is absent (e.g. zero-deps test environment)
    }
    return this.logger;
  }

  async init() {
    await this.ensureLogger();
    this.ffmpegAvailable = await this.detectFfmpeg();
    if (this.hasSavedSession()) {
      await this.connect().catch((err) => {
        this.emit('connection', { connected: false, error: err.message });
      });
    }
  }

  async detectFfmpeg() {
    try {
      await execFileAsync('ffmpeg', ['-version'], { timeout: 3000 });
      return true;
    } catch {
      return false;
    }
  }

  hasSavedSession() {
    try {
      return fs.existsSync(path.join(this.authDir, 'creds.json'));
    } catch {
      return false;
    }
  }

  async loadBaileys() {
    if (!this.baileys) {
      const mod = await this.baileysLoader();
      this.baileys = mod.default && typeof mod.default === 'function' ? mod : mod;
    }
    return this.baileys;
  }

  resolveBrowserTuple(mod, profile) {
    const p = normalizeCompanionProfile(profile);
    const Browsers = mod.Browsers;
    if (Browsers) {
      if (p === 'CHROME' && typeof Browsers.ubuntu === 'function') {
        return Browsers.ubuntu('Chrome');
      }
      if (p === 'WINDOWS' && typeof Browsers.windows === 'function') {
        return Browsers.windows('Desktop');
      }
      if (typeof Browsers.macOS === 'function') {
        return Browsers.macOS('Safari');
      }
    }
    if (p === 'CHROME') return ['Ubuntu', 'Chrome', '128.0.0'];
    if (p === 'WINDOWS') return ['Windows', 'Desktop', '10.0'];
    return ['Mac OS', 'Safari', '17.0'];
  }

  subscribe(fn) {
    this.subscribers.add(fn);
    return () => this.subscribers.delete(fn);
  }

  emit(type, payload = {}) {
    const event = {
      type,
      ts: Date.now(),
      ...payload
    };
    for (const fn of this.subscribers) {
      try {
        fn(event);
      } catch {
        // ignore subscriber errors
      }
    }
  }

  getConfig() {
    return { ...this.config };
  }

  updateConfig(nextConfig = {}) {
    const merged = normalizeConfig({ ...this.config, ...nextConfig });
    this.config = this.store.saveConfig ? this.store.saveConfig(merged) : merged;
    this.emit('config', { config: this.config });
    return this.getConfig();
  }

  getStatus() {
    return {
      ok: true,
      connected: this.connected,
      jid: this.jid,
      selfJid: this.selfJid,
      ffmpegAvailable: this.ffmpegAvailable,
      config: this.getConfig(),
      ts: Date.now()
    };
  }

  async connect() {
    if (this.shuttingDown) return;
    if (this.connectingPromise) return this.connectingPromise;

    this.connectingPromise = (async () => {
      await this.ensureLogger();
      const mod = await this.loadBaileys();
      const makeWASocket = mod.default || mod.makeWASocket;
      const { useMultiFileAuthState, fetchLatestBaileysVersion, DisconnectReason } = mod;

      if (!makeWASocket || !useMultiFileAuthState) {
        throw new Error('modul @whiskeysockets/baileys tidak lengkap');
      }

      this.clearReconnectTimer();
      if (this.sock) {
        try {
          this.sock.ev.removeAllListeners();
          this.sock.end(undefined);
        } catch {
          // ignore cleanup errors
        }
        this.sock = null;
      }

      const { state, saveCreds } = await useMultiFileAuthState(this.authDir);
      let version;
      if (typeof fetchLatestBaileysVersion === 'function') {
        try {
          const v = await fetchLatestBaileysVersion();
          version = v?.version;
        } catch {
          version = undefined;
        }
      }

      const browser = this.resolveBrowserTuple(mod, this.config.companionProfile);
      const sock = makeWASocket({
        ...(version ? { version } : {}),
        auth: state,
        logger: this.logger,
        browser,
        printQRInTerminal: false,
        markOnlineOnConnect: false,
        syncFullHistory: Boolean(this.config.syncHistoryOnConnect),
        shouldSyncHistoryMessage: (m) => m?.syncType !== 2,
        msgRetryCounterCache: this.msgRetryCounterCache,
        maxMsgRetryCount: 5,
        retryRequestDelayMs: 350,
        getMessage: (key) => this.resolveGetMessage(key)
      });

      this.sock = sock;

      sock.ev.on('creds.update', async () => {
        try {
          await saveCreds();
        } catch (err) {
          this.logger.warn({ err }, 'gagal menyimpan kredensial');
        }
      });

      sock.ev.on('contacts.upsert', (contacts) => this.recordContacts(contacts));
      sock.ev.on('contacts.update', (contacts) => this.recordContacts(contacts));
      sock.ev.on('messaging-history.set', async ({ messages, contacts }) => {
        try {
          await this.handleHistorySync({ messages, contacts });
        } catch (err) {
          this.logger.warn({ err }, 'error memproses history sync');
        }
      });

      sock.ev.on('connection.update', (update) => {
        const { connection, lastDisconnect, qr } = update;
        if (qr) {
          this.emit('qr', { qr });
        }
        if (connection === 'open') {
          this.connected = true;
          this.jid = sock.user?.id || '';
          this.selfJid = this.jid ? `${jidUser(this.jid)}@s.whatsapp.net` : '';
          this.emit('connection', {
            connected: true,
            jid: this.jid,
            selfJid: this.selfJid
          });
        } else if (connection === 'close') {
          const code = getDisconnectStatusCode(lastDisconnect);
          const loggedOutCode = DisconnectReason?.loggedOut ?? 401;
          this.connected = false;
          this.emit('connection', {
            connected: false,
            jid: this.jid,
            selfJid: this.selfJid,
            statusCode: code,
            loggedOut: code === loggedOutCode
          });
          if (!this.shuttingDown && code !== loggedOutCode && this.hasSavedSession()) {
            this.scheduleReconnect();
          }
        }
      });

      sock.ev.on('messages.upsert', async (event) => {
        const list = Array.isArray(event?.messages) ? event.messages : [];
        // Eagerly cache raw messages (for getMessage/Signal retries) and start ViewOnce downloads before serial batch processing
        for (const msg of list) {
          const msgId = msg?.key?.id;
          if (msgId && msg?.message) {
            this.rememberRawMessage(msgId, msg.message);
            if (
              (hasViewOnceWrapper(msg) || Boolean(msg.key?.isViewOnce)) &&
              !isViewOnceStub(msg) &&
              this.config.viewOnceEnabled &&
              this.config.viewOnceSaveMedia &&
              !this.viewOncePromises.has(msgId) &&
              this.shouldLog(msg.key, msg.message?.protocolMessage?.key)
            ) {
              const { message: unwrapped } = unwrapMessage(msg.message);
              const details = extractMessageDetails(unwrapped);
              const maxAllowed = Number(this.config.viewOnceMaxSizeMb || 20) * 1024 * 1024;
              if (hasDecryptableMedia(details) && !(details.sizeBytes > maxAllowed)) {
                const p = this.downloadAndCacheMedia(msg, details).catch((err) => ({ __err: err }));
                this.viewOncePromises.set(msgId, p);
              }
            }
          }
        }
        for (const msg of list) {
          try {
            await this.handleIncomingMessage(msg, event?.type || 'notify');
          } catch (err) {
            this.logger.warn({ err, msgId: msg?.key?.id }, 'error memproses pesan masuk');
          }
        }
      });

      attachViewOnceFanoutHook(sock, {
        alreadySeen: (id) => this.voDelivered.has(id) || Boolean(this.store.getMessage(id)),
        log: (m) => this.logger.info(`[view-once] ${m}`)
      });

      sock.ev.on('messages.delete', async (deletion) => {
        try {
          if (deletion && Array.isArray(deletion.keys)) {
            for (const key of deletion.keys) {
              if (key?.id) {
                await this.processRevoke(key, key.id, Date.now());
              }
            }
          }
        } catch (err) {
          this.logger.warn({ err }, 'error memproses messages.delete');
        }
      });

      sock.ev.on('messages.update', async (updates) => {
        const list = Array.isArray(updates) ? updates : [];
        for (const item of list) {
          try {
            await this.handleMessageUpdate(item);
          } catch (err) {
            this.logger.warn({ err, msgId: item?.key?.id }, 'error memproses update pesan');
          }
        }
      });
    })();

    try {
      await this.connectingPromise;
    } finally {
      this.connectingPromise = null;
    }
  }

  scheduleReconnect() {
    this.clearReconnectTimer();
    this.reconnectTimer = setTimeout(() => {
      if (!this.shuttingDown) {
        this.connect().catch((err) => {
          this.logger.warn({ err }, 'auto-reconnect gagal');
          this.scheduleReconnect();
        });
      }
    }, RECONNECT_DELAY_MS);
  }

  clearReconnectTimer() {
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  cacheLidPn(lid, pn) {
    const cleanLid = stripDevice(lid);
    const cleanPn = stripDevice(pn);
    if (!cleanLid.endsWith('@lid') || !cleanPn.endsWith('@s.whatsapp.net')) return;
    this.lidToPn.set(cleanLid, cleanPn);
    try {
      this.store.upsertLidMapping?.(cleanLid, cleanPn);
    } catch {
      // ignore persistence errors
    }
  }

  getCachedPnForLid(lid) {
    const cleanLid = stripDevice(lid);
    return this.lidToPn.get(cleanLid) || this.store.getPnForLid?.(cleanLid) || null;
  }

  recordContacts(contacts = []) {
    for (const c of contacts) {
      if (c?.lid && c?.id && String(c.id).endsWith('@s.whatsapp.net')) {
        this.cacheLidPn(c.lid, c.id);
      }
    }
  }

  resolveSenderJid(key = {}) {
    const alt = key.participantAlt || key.remoteJidAlt || '';
    if (alt && String(alt).endsWith('@s.whatsapp.net')) {
      if (key.participant?.endsWith('@lid')) this.cacheLidPn(key.participant, alt);
      if (key.remoteJid?.endsWith('@lid')) this.cacheLidPn(key.remoteJid, alt);
      return stripDevice(alt);
    }
    const raw = key.participant || key.remoteJid || '';
    if (raw.endsWith('@lid')) {
      const cached = this.getCachedPnForLid(raw);
      if (cached) return cached;
    }
    return stripDevice(raw);
  }

  async resolveLidToPn(lidJid, groupJid = null) {
    const clean = stripDevice(lidJid);
    if (!clean.endsWith('@lid')) return clean;
    const cached = this.getCachedPnForLid(clean);
    if (cached) return cached;

    try {
      const pn = await this.sock?.signalRepository?.lidMapping?.getPNForLID?.(clean);
      if (pn) {
        this.cacheLidPn(clean, pn);
        return stripDevice(pn);
      }
    } catch {
      // ignore
    }
    if (typeof this.sock?.getPNForLID === 'function') {
      try {
        const pn = await this.sock.getPNForLID(clean);
        if (pn) {
          this.cacheLidPn(clean, pn);
          return stripDevice(pn);
        }
      } catch {
        // ignore
      }
    }
    if (groupJid && typeof this.sock?.groupMetadata === 'function') {
      try {
        const meta = await this.sock.groupMetadata(groupJid);
        for (const p of meta?.participants || []) {
          const pId = stripDevice(p.id || '');
          const pLid = stripDevice(p.lid || '');
          if (pId === clean || pLid === clean) {
            const pn = p.phoneNumber || p.pn || (pId.endsWith('@s.whatsapp.net') ? pId : null);
            if (pn) {
              this.cacheLidPn(pLid || clean, pn);
              return stripDevice(pn);
            }
          }
        }
      } catch {
        // ignore
      }
    }
    return clean;
  }

  shouldLog(...keys) {
    return shouldLogKeys(this.config, keys, (lid) => this.getCachedPnForLid(lid));
  }

  rememberVoDelivered(id) {
    if (!id) return;
    this.voDelivered.add(id);
    if (this.voDelivered.size > 1000) {
      this.voDelivered.delete(this.voDelivered.values().next().value);
    }
  }

  rememberPdoRequested(id) {
    if (!id) return;
    this.pdoRequestedIds.add(id);
    if (this.pdoRequestedIds.size > 500) {
      this.pdoRequestedIds.delete(this.pdoRequestedIds.values().next().value);
    }
  }

  rememberRawMessage(msgId, message) {
    if (!msgId || !message || typeof message !== 'object') return;
    this.rawMessageCache.set(msgId, message);
    if (this.rawMessageCache.size > MAX_RAW_MESSAGE_CACHE) {
      this.rawMessageCache.delete(this.rawMessageCache.keys().next().value);
    }
  }

  async resolveGetMessage(key) {
    const id = key?.id;
    if (!id) return undefined;
    const raw = this.rawMessageCache.get(id);
    if (raw) return raw;
    const saved = this.store.getMessage(id);
    if (!saved?.text) return undefined;
    return { conversation: saved.text };
  }

  async resolveSourceLabel(chatJid, isGroup, isStatus) {
    if (isStatus) return 'Status';
    if (!isGroup) return 'Private Chat';
    if (this.groupNameCache.has(chatJid)) return this.groupNameCache.get(chatJid);
    if (this.sock && typeof this.sock.groupMetadata === 'function') {
      try {
        const meta = await this.sock.groupMetadata(chatJid);
        if (meta?.subject) {
          this.groupNameCache.set(chatJid, meta.subject);
          return meta.subject;
        }
      } catch {
        // ignore metadata errors
      }
    }
    return chatJid;
  }

  async pair({ phone = '', companionProfile = '' } = {}) {
    const cleanPhone = String(phone).replace(/\D/g, '');
    if (!cleanPhone) {
      throw new Error('nomor telepon wajib diisi');
    }
    if (companionProfile) {
      this.updateConfig({ companionProfile });
    }
    this.pairingPhone = cleanPhone;

    await this.connect();

    if (this.connected) {
      return {
        pairingCode: '',
        connected: true,
        jid: this.jid,
        selfJid: this.selfJid
      };
    }

    if (!this.sock || typeof this.sock.requestPairingCode !== 'function') {
      throw new Error('socket Baileys tidak mendukung pairing code');
    }

    // Small delay allows noise handshake to initialize before pairing code request
    await sleep(600);
    const code = await this.sock.requestPairingCode(cleanPhone);
    const formatted = String(code || '').trim();
    this.emit('pairing_code', { pairingCode: formatted, phone: cleanPhone });
    return {
      pairingCode: formatted,
      connected: this.connected,
      jid: this.jid,
      selfJid: this.selfJid
    };
  }

  async reconnect() {
    await this.connect();
    return {
      connected: this.connected,
      jid: this.jid,
      selfJid: this.selfJid
    };
  }

  async disconnect() {
    this.clearReconnectTimer();
    this.connected = false;
    if (this.sock) {
      try {
        this.sock.ev.removeAllListeners();
        this.sock.end(undefined);
      } catch {
        // ignore
      }
      this.sock = null;
    }
    this.emit('connection', { connected: false, jid: this.jid, selfJid: this.selfJid });
    return { ok: true };
  }

  async logout() {
    this.clearReconnectTimer();
    let warning = '';
    if (this.sock) {
      try {
        if (typeof this.sock.logout === 'function') {
          await this.sock.logout();
        }
      } catch (err) {
        warning = err.message || 'logout remote gagal';
      }
      try {
        this.sock.ev.removeAllListeners();
        this.sock.end(undefined);
      } catch {
        // ignore
      }
      this.sock = null;
    }
    this.connected = false;
    this.jid = '';
    this.selfJid = '';
    try {
      fs.rmSync(this.authDir, { recursive: true, force: true });
      fs.mkdirSync(this.authDir, { recursive: true });
    } catch (err) {
      if (!warning) warning = err.message;
    }
    this.emit('connection', { connected: false, jid: '', selfJid: '', loggedOut: true });
    return warning ? { ok: true, warning } : { ok: true };
  }

  async handleMessageUpdate(item) {
    const key = item?.key || {};
    const update = item?.update || {};
    const msgId = key.id || '';
    if (!msgId) return;

    // WhatsApp may deliver edits or revokes via messages.update
    if (update.messageStubType === 1 || update.message === null) {
      await this.processRevoke(key, msgId, Date.now());
      return;
    }

    if (update.message) {
      const pm = extractProtocolMessage(update.message);
      if (pm && isRevokeProtocol(pm)) {
        await this.processRevoke(pm.key || key, pm.key?.id || msgId, Date.now());
        return;
      }
      if (pm && isEditProtocol(pm)) {
        await this.processEdit(key, pm, Date.now());
        return;
      }
      const { message } = unwrapMessage(update.message);
      if (message) {
        const details = extractMessageDetails(message);
        const text = details.text || details.caption;
        if (text) {
          await this.processEditContent({
            key,
            targetMsgId: msgId,
            messageType: details.msgType,
            newText: details.text,
            newCaption: details.caption,
            editTimestamp: Date.now()
          });
        }
      }
    }
  }

  async handleIncomingMessage(msg, upsertType = 'notify') {
    if (!msg?.key?.id) return;
    const key = msg.key;
    const msgId = key.id;
    if (msg.message) {
      this.rememberRawMessage(msgId, msg.message);
    }
    const chatJid = key.remoteJid || '';
    const isGroup = chatJid.endsWith('@g.us');
    const isStatus = chatJid === 'status@broadcast';
    const isFromMe = Boolean(key.fromMe);
    let senderJid = isFromMe && this.selfJid ? this.selfJid : this.resolveSenderJid(key);
    if (!isFromMe && senderJid.endsWith('@lid')) {
      senderJid = await this.resolveLidToPn(senderJid, isGroup ? chatJid : null);
    }
    const senderName = String(msg.pushName || jidUser(senderJid) || 'Unknown').trim();
    const ts = toTimestampMs(msg.messageTimestamp);
    const sourceLabel = await this.resolveSourceLabel(chatJid, isGroup, isStatus);

    if (!this.shouldLog(key, msg.message?.protocolMessage?.key)) {
      return;
    }

    // 1. Check protocol messages (revoke / edit)
    const pm = extractProtocolMessage(msg.message);
    if (pm) {
      if (isRevokeProtocol(pm)) {
        await this.processRevoke({ ...key, remoteJid: chatJid }, pm.key?.id || msgId, ts);
        return;
      }
      if (isEditProtocol(pm)) {
        await this.processEdit(key, pm, ts);
        return;
      }
    }

    // 1b. Check secretEncryptedMessage edit (honest notice when WhatsApp encrypts new edit text)
    const secretEdit = extractSecretEncryptedEdit(msg.message);
    if (secretEdit) {
      const targetId = secretEdit.targetMessageKey?.id || msgId;
      const saved = this.store.getMessage(targetId);
      const originalText = saved?.originalText || saved?.text || saved?.caption || '';
      this.emit('anti_edit', {
        messageId: targetId,
        chatJid,
        senderJid: saved?.senderJid || senderJid,
        senderName: saved?.senderName || senderName,
        sourceLabel: saved?.sourceLabel || sourceLabel,
        messageType: saved?.messageType || 'TEXT',
        originalText,
        previousText: originalText,
        currentText: '',
        editTimestamp: ts,
        processingStatus: 'ENCRYPTED_UNAVAILABLE',
        originalFound: Boolean(saved),
        previousAvailable: Boolean(originalText),
        isGroup
      });
      if (
        this.config.antiEditEnabled &&
        this.config.antiEditNotify &&
        !isFromMe &&
        ((isGroup && this.config.antiEditGroup) || (!isGroup && this.config.antiEditPrivate))
      ) {
        const target = this.config.antiEditTargetJid || this.selfJid;
        if (target) {
          const lines = [
            '[ANTI-EDIT]',
            `Pengirim: ${saved?.senderName || senderName} (${saved?.sourceLabel || sourceLabel})`,
            `ID: ${targetId}`,
            `Waktu: ${formatWIB(ts)}`,
            `Asli: ${originalText || '(tidak tersedia)'}`,
            'Sekarang: (teks edit terenkripsi oleh WhatsApp dan tidak dapat dibaca di perangkat tertaut ini)'
          ];
          await this.sendText({ chatJid: target, text: lines.join('\n') }).catch(() => {});
        }
      }
      return;
    }

    // 2. Check honest ViewOnce unavailable stub — try standard placeholder resend (PDO) first
    if (isViewOnceStub(msg)) {
      const stubUnwrapped = msg.message ? unwrapMessage(msg.message) : null;
      const stubDetails = stubUnwrapped?.message ? extractMessageDetails(stubUnwrapped.message) : null;

      // Persist an immediate placeholder row so .peek and fan-out dedupe know this stanza exists during the PDO wait.
      if (!this.store.getMessage(msgId)) {
        this.store.upsertMessage({
          messageId: msgId,
          chatJid,
          senderJid,
          senderName,
          sourceLabel,
          messageType: stubDetails?.msgType && stubDetails.msgType !== 'TEXT' ? stubDetails.msgType : 'VIEW_ONCE',
          isGroup,
          isStatus,
          isViewOnce: true,
          isFromMe,
          mediaStatus: 'PENDING_RESEND',
          failureReason: 'view_once_pending_resend',
          timestamp: ts
        });
      }

      if (this.sock && !isFromMe) {
        this.requestViewOnceResend(this.sock, key, (m) => this.logger.info(`[view-once] ${m}`))
          .then((ok) => {
            if (ok) this.rememberPdoRequested(msgId);
          })
          .catch(() => {});
      }

      const publishUnavailable = async () => {
        if (this.voDelivered.has(msgId)) return;
        const existingSaved = this.store.getMessage(msgId);
        if (existingSaved?.mediaStatus === 'SAVED' && existingSaved?.mediaId) return;

        let mediaId = '';
        let mediaPath = '';
        let sizeBytes = 0;
        let mimeType = stubDetails?.mimeType || '';
        let mediaStatus = 'UNAVAILABLE';
        let failureReason = 'view_once_unavailable';

        if (stubDetails?.hasThumbnail && stubDetails.jpegThumbnail) {
          try {
            const thumbSaved = this.cacheMediaBuffer(stubDetails.jpegThumbnail, 'image/jpeg', 'viewonce_thumb.jpg');
            mediaId = thumbSaved.mediaId;
            mediaPath = thumbSaved.path;
            sizeBytes = thumbSaved.sizeBytes;
            mimeType = 'image/jpeg';
            mediaStatus = 'PREVIEW_THUMBNAIL';
            failureReason = 'PREVIEW_THUMBNAIL';
          } catch {
            // keep UNAVAILABLE if thumbnail write fails
          }
        }

        const resolvedType =
          stubDetails?.msgType && stubDetails.msgType !== 'TEXT' ? stubDetails.msgType : 'VIEW_ONCE';

        this.store.upsertMessage({
          messageId: msgId,
          chatJid,
          senderJid,
          senderName,
          sourceLabel,
          messageType: resolvedType,
          isGroup,
          isStatus,
          isViewOnce: true,
          isFromMe,
          mediaId,
          mediaPath,
          mimeType,
          sizeBytes,
          mediaStatus,
          failureReason,
          timestamp: ts
        });

        this.emit('view_once', {
          messageId: msgId,
          chatJid,
          senderJid,
          senderName,
          sourceLabel,
          messageType: resolvedType,
          isGroup,
          isStatus,
          isViewOnce: true,
          isFromMe,
          alreadyForwarded: false,
          mediaId,
          mimeType,
          sizeBytes,
          mediaAvailable: false,
          mediaStatus,
          failureReason,
          timestamp: ts
        });

        if (this.config.viewOnceEnabled && this.config.viewOnceNotify && !isFromMe) {
          const dests = resolveViewOnceDests(this.config, chatJid, this.selfJid);
          const statusLine =
            mediaStatus === 'PREVIEW_THUMBNAIL'
              ? 'Status: Media penuh ViewOnce tidak tersedia di perangkat tertaut; hanya thumbnail pratinjau resolusi rendah yang tersedia.'
              : 'Status: Media ViewOnce tidak disediakan oleh server WhatsApp untuk perangkat tertaut ini.';
          const notice = [
            '[VIEWONCE]',
            `Dari: ${senderName} (${sourceLabel})`,
            `ID: ${msgId}`,
            `Waktu: ${formatWIB(ts)}`,
            statusLine
          ].join('\n');
          for (const dest of dests) {
            const target = dest === 'self' ? this.selfJid : dest;
            if (!target) continue;
            if (mediaStatus === 'PREVIEW_THUMBNAIL' && mediaPath) {
              try {
                const buf = fs.readFileSync(mediaPath);
                await this.sendMedia({
                  chatJid: target,
                  mimeType: 'image/jpeg',
                  base64: buf.toString('base64'),
                  caption: notice,
                  fileName: 'viewonce_preview.jpg'
                });
                continue;
              } catch {
                // fallback to text notice
              }
            }
            await this.sendText({ chatJid: target, text: notice }).catch(() => {});
          }
        }
      };

      // Allow brief window for a legitimate PDO placeholder resend response before marking unavailable
      if (!isFromMe && this.sock && (typeof this.sock.requestPlaceholderResend === 'function' || typeof this.sock.sendPeerDataOperationMessage === 'function')) {
        const timer = setTimeout(() => { publishUnavailable().catch(() => {}); }, 12000);
        timer.unref?.();
      } else {
        await publishUnavailable();
      }
      return;
    }

    if (!msg.message) return;
    this.rememberVoDelivered(msgId);

    const { message: unwrapped, isViewOnce: wrappedVO } = unwrapMessage(msg.message);
    if (!unwrapped) return;

    const details = extractMessageDetails(unwrapped);
    const isVO = wrappedVO || details.mediaViewOnce || hasViewOnceWrapper(msg) || Boolean(key.isViewOnce);
    const deepCtx = details.ctxInfo || extractContextInfo(msg.message);
    const quotedId = deepCtx?.stanzaId || '';
    const quotedParticipant = deepCtx?.participant || '';
    let quotedText = '';
    let quotedMessageType = '';
    let quotedMediaId = '';
    let quotedMimeType = '';
    let quotedReason = '';
    let qUnwrapped = null;
    let qDetails = null;
    let isQVO = false;

    const skipEcho = isFromMe && isBotReplyText(details.text || details.caption);
    const prefix = String(this.config.prefix || '.').trim() || '.';
    const cmdText = String(details.text || details.caption || '').trim();
    const isCommand = Boolean(this.config.botEnabled && !skipEcho && cmdText.startsWith(prefix));
    const cmdWord = isCommand
      ? cmdText.slice(prefix.length).trim().split(/\s+/)[0]?.toLowerCase() || ''
      : '';
    const isPeekCmd = cmdWord === 'peek' || cmdWord === 'vv' || cmdWord === 'viewonce';

    if (deepCtx?.quotedMessage) {
      qUnwrapped = unwrapMessage(deepCtx.quotedMessage);
      qDetails = extractMessageDetails(qUnwrapped.message);
      isQVO = Boolean(qUnwrapped.isViewOnce || qDetails.mediaViewOnce || hasViewOnceWrapper(deepCtx.quotedMessage));
      quotedMessageType = qDetails.msgType || '';
      quotedMimeType = qDetails.mimeType || '';
      quotedText = qDetails.text || qDetails.caption || '';
      // Backfill pre-bot quoted messages so Anti-Delete/Anti-Edit/.peek can inspect them
      if (quotedId && !this.store.getMessage(quotedId) && (quotedText || qDetails.msgType !== 'TEXT')) {
        const qSender = quotedParticipant ? stripDevice(quotedParticipant) : '';
        this.store.upsertMessage({
          messageId: quotedId,
          chatJid,
          senderJid: qSender ? this.getCachedPnForLid(qSender) || qSender : '',
          senderName: jidUser(qSender || chatJid) || 'Unknown',
          sourceLabel,
          messageType: qDetails.msgType,
          text: qDetails.text,
          caption: qDetails.caption,
          originalText: qDetails.text,
          originalCaption: qDetails.caption,
          isGroup,
          isStatus,
          isViewOnce: isQVO,
          mimeType: qDetails.mimeType,
          fileName: qDetails.fileName,
          mediaStatus: 'METADATA_ONLY',
          timestamp: ts
        });
      }
    }

    let mediaId = '';
    let mediaPath = '';
    let sizeBytes = details.sizeBytes || 0;
    let mediaStatus = isDownloadable(details) ? 'PENDING' : 'METADATA_ONLY';
    let failureReason = '';

    const shouldCacheMedia =
      isDownloadable(details) &&
      ((isVO && this.config.viewOnceEnabled && this.config.viewOnceSaveMedia) ||
        (!isVO && this.config.antiDeleteEnabled && this.config.antiDeleteSaveMedia));

    const eagerPromise = this.viewOncePromises.get(msgId);
    if (eagerPromise) {
      this.viewOncePromises.delete(msgId);
    }

    if (shouldCacheMedia && !skipEcho) {
      const maxAllowed = isVO
        ? Number(this.config.viewOnceMaxSizeMb || 20) * 1024 * 1024
        : MAX_ANTI_DELETE_SIZE;

      if (details.sizeBytes > maxAllowed) {
        mediaStatus = 'TOO_LARGE';
        failureReason = `ukuran ${details.sizeBytes} byte melebihi batas ${maxAllowed} byte`;
      } else {
        try {
          const eagerResult = eagerPromise ? await eagerPromise : null;
          if (eagerResult?.__err) throw eagerResult.__err;
          const saved = eagerResult || (await this.downloadAndCacheMedia(msg, details));
          mediaId = saved.mediaId;
          mediaPath = saved.path;
          sizeBytes = saved.sizeBytes;
          mediaStatus = 'SAVED';
        } catch (err) {
          mediaStatus = 'FAILED';
          failureReason = err.message || 'gagal mengunduh media';
        }
      }
    }

    if (!skipEcho) {
      this.store.upsertMessage({
        messageId: msgId,
        chatJid,
        senderJid,
        senderName,
        sourceLabel,
        messageType: details.msgType,
        text: details.text,
        caption: details.caption,
        originalText: details.text,
        originalCaption: details.caption,
        quotedMessageId: quotedId,
        quotedText,
        isGroup,
        isStatus,
        isViewOnce: isVO,
        isFromMe,
        mediaId,
        mediaPath,
        mimeType: details.mimeType,
        fileName: details.fileName,
        sizeBytes,
        mediaStatus,
        failureReason,
        timestamp: ts
      });
    }

    // Keep an in-memory quick index of recently saved ViewOnce media (max 50)
    if (isVO && mediaStatus === 'SAVED' && mediaId) {
      this.viewOnceCache.set(msgId, {
        mediaId,
        path: mediaPath,
        mimeType: details.mimeType,
        sizeBytes,
        caption: details.caption,
        at: Date.now()
      });
      while (this.viewOnceCache.size > 50) {
        this.viewOnceCache.delete(this.viewOnceCache.keys().next().value);
      }
    }

    // 3. Quoted-media recovery (explicit .peek/.vv/.viewonce works even in self-DM; passive watcher respects peekWatchQuoted)
    const isSelfDm = Boolean(this.selfJid && isSameUserJid(chatJid, this.selfJid));
    if (quotedId && isCommand && qDetails && qUnwrapped?.message && (isPeekCmd || this.config.viewOnceEnabled)) {
      if (hasDecryptableMedia(qDetails)) {
        try {
          const fakeMsg = {
            key: {
              remoteJid: chatJid,
              id: quotedId,
              participant: quotedParticipant || undefined
            },
            message: qUnwrapped.message
          };
          const saved = await this.downloadAndCacheMedia(fakeMsg, qDetails);
          quotedMediaId = saved.mediaId;
          quotedMimeType = qDetails.mimeType || quotedMimeType;
          this.store.upsertMessage({
            messageId: quotedId,
            chatJid,
            senderJid: quotedParticipant ? this.getCachedPnForLid(stripDevice(quotedParticipant)) || stripDevice(quotedParticipant) : '',
            senderName: jidUser(quotedParticipant || chatJid),
            sourceLabel,
            messageType: qDetails.msgType,
            caption: qDetails.caption,
            originalCaption: qDetails.caption,
            isGroup,
            isStatus,
            isViewOnce: isQVO,
            mediaId: saved.mediaId,
            mediaPath: saved.path,
            mimeType: qDetails.mimeType,
            fileName: qDetails.fileName,
            sizeBytes: saved.sizeBytes,
            mediaStatus: 'SAVED',
            timestamp: ts
          });
        } catch (err) {
          quotedReason = `Unduhan media kutipan gagal (${err?.message || err}).`;
        }
      }
    }

    if (
      !quotedMediaId &&
      !isSelfDm &&
      !isCommand &&
      this.config.peekWatchQuoted &&
      deepCtx?.quotedMessage &&
      quotedId &&
      this.config.viewOnceEnabled &&
      this.config.viewOnceSaveMedia
    ) {
      const watched = await this.watchQuotedMedia({
        chatJid,
        quotedId,
        quotedParticipant,
        quotedMessage: deepCtx.quotedMessage,
        sourceLabel,
        ts
      });
      if (watched?.mediaId) {
        quotedMediaId = watched.mediaId;
        if (watched.mimeType) quotedMimeType = watched.mimeType;
      }
    }

    // Lookup cached quoted media if direct download did not yield one
    if (!quotedMediaId && quotedId) {
      const cached = this.store.getCachedMediaByMessageId(quotedId);
      if (cached?.mediaId) {
        quotedMediaId = cached.mediaId;
        quotedReason = '';
        if (!quotedMessageType || quotedMessageType === 'TEXT') {
          quotedMessageType = cached.messageType || '';
        }
        if (!quotedMimeType) {
          quotedMimeType = cached.mimeType || '';
        }
      }
    }

    // On-demand PDO resend when user explicitly replies .peek / .vv / .viewonce to an uncached ViewOnce
    if (isPeekCmd && !quotedMediaId && quotedId) {
      let pdoStatus = 'Perangkat belum terhubung untuk PDO resend.';
      if (this.sock) {
        let participantJid = quotedParticipant || '';
        if (participantJid && participantJid.endsWith('@lid')) {
          participantJid = await this.resolveLidToPn(participantJid, isGroup ? chatJid : null);
        }
        const resendKey = {
          remoteJid: chatJid,
          id: quotedId,
          fromMe: false,
          ...(participantJid ? { participant: participantJid } : {})
        };
        const sentPdo = await this.requestViewOnceResend(this.sock, resendKey, (m) =>
          this.logger.info(`[view-once] on-demand ${m}`)
        );
        if (sentPdo) {
          this.rememberPdoRequested(quotedId);
          pdoStatus = 'PDO resend diminta, namun HP utama tidak mengembalikan media (ViewOnce kemungkinan sudah dibuka/kedaluwarsa).';
          for (let i = 0; i < 12; i++) {
            await sleep(450);
            const cached = this.store.getCachedMediaByMessageId(quotedId);
            if (cached?.mediaId) {
              quotedMediaId = cached.mediaId;
              quotedReason = '';
              pdoStatus = '';
              if (!quotedMessageType || quotedMessageType === 'TEXT') {
                quotedMessageType = cached.messageType || '';
              }
              if (!quotedMimeType) {
                quotedMimeType = cached.mimeType || '';
              }
              break;
            }
          }
        } else {
          pdoStatus = 'PDO resend tidak dikirim (sudah pernah diminta atau Baileys tidak mendukung API resend).';
        }
      }

      // Honest fallback: if WhatsApp still included jpegThumbnail bytes in the quote, expose it clearly as a low-res preview.
      if (!quotedMediaId && qDetails?.hasThumbnail && qDetails.jpegThumbnail) {
        try {
          const thumbSaved = this.cacheMediaBuffer(qDetails.jpegThumbnail, 'image/jpeg', 'peek_thumb.jpg');
          quotedMediaId = thumbSaved.mediaId;
          quotedMimeType = 'image/jpeg';
          quotedReason = 'PREVIEW_THUMBNAIL';
        } catch {
          // ignore thumbnail cache write error
        }
      }

      if (!quotedMediaId && !quotedReason) {
        const thumbLen = qDetails?.jpegThumbnail?.length || 0;
        quotedReason = `Media ViewOnce belum tersedia (url=${Boolean(qDetails?.hasURL)}, directPath=${Boolean(qDetails?.hasDirectPath)}, mediaKey=${Boolean(qDetails?.hasMediaKey)}, thumb=${thumbLen}B). ${pdoStatus}`;
      }
    } else if (isCommand && isQVO && !quotedMediaId && !quotedReason && qDetails && !qDetails.hasMediaKey) {
      quotedReason = `Kutipan ViewOnce tidak menyertakan mediaKey/payload (url=${Boolean(qDetails.hasURL)}, directPath=${Boolean(qDetails.hasDirectPath)}, mediaKey=${Boolean(qDetails.hasMediaKey)}, thumb=${qDetails.jpegThumbnail?.length || 0}B).`;
    }

    // 4. Auto-forward if enabled, then emit view_once event with accurate alreadyForwarded flag
    if (isVO && !skipEcho) {
      let forwarded = false;
      const isFreshAppend = upsertType === 'append' && Date.now() - ts < 5 * 60 * 1000;
      const wasPdoRequested = this.pdoRequestedIds.has(msgId);
      if (wasPdoRequested) {
        this.pdoRequestedIds.delete(msgId);
      }
      const shouldAutoForward =
        this.config.viewOnceEnabled &&
        this.config.autoPeekViewOnce &&
        !isFromMe &&
        (upsertType === 'notify' || wasPdoRequested || isFreshAppend);

      if (shouldAutoForward) {
        const dests = resolveViewOnceDests(this.config, chatJid, this.selfJid);
        const header = [
          '[VIEWONCE]',
          `Dari: ${senderName} (${sourceLabel})`,
          `ID: ${msgId}`,
          `Waktu: ${formatWIB(ts)}`,
          details.caption ? `Caption: ${details.caption}` : ''
        ]
          .filter(Boolean)
          .join('\n');

        for (const dest of dests) {
          const target = dest === 'self' ? this.selfJid : dest;
          if (!target) continue;
          if (mediaStatus === 'SAVED' && mediaPath) {
            try {
              const buf = fs.readFileSync(mediaPath);
              await this.sendMedia({
                chatJid: target,
                mimeType: details.mimeType,
                base64: buf.toString('base64'),
                caption: header,
                fileName: details.fileName || `viewonce${extFromMime(details.mimeType)}`
              });
              forwarded = true;
            } catch {
              // keep forwarded false unless at least one send succeeded
            }
          } else if (this.config.viewOnceNotify) {
            await this.sendText({
              chatJid: target,
              text: `${header}\nStatus: ${failureReason || 'Media tidak tersedia.'}`
            }).catch(() => {});
          }
        }
      }

      this.emit('view_once', {
        messageId: msgId,
        chatJid,
        senderJid,
        senderName,
        sourceLabel,
        messageType: details.msgType,
        caption: details.caption,
        isGroup,
        isStatus,
        isViewOnce: true,
        isFromMe,
        alreadyForwarded: forwarded,
        mediaId,
        mimeType: details.mimeType,
        fileName: details.fileName,
        sizeBytes,
        mediaAvailable: mediaStatus === 'SAVED',
        mediaStatus,
        failureReason,
        timestamp: ts
      });

      if (!isCommand) {
        return;
      }
    }

    // 5. Emit generic message event for Android command router / UI
    if (!skipEcho) {
      this.emit('message', {
        messageId: msgId,
        chatJid,
        senderJid,
        senderName,
        sourceLabel,
        messageType: details.msgType,
        text: details.text,
        caption: details.caption,
        quotedMessageId: quotedId,
        quotedMessageType,
        quotedMediaId,
        quotedMimeType,
        quotedText,
        isGroup,
        isStatus,
        isViewOnce: false,
        isFromMe,
        mediaId,
        mimeType: details.mimeType,
        fileName: details.fileName,
        sizeBytes,
        mediaAvailable: mediaStatus === 'SAVED',
        mediaStatus,
        reason: quotedReason || failureReason || '',
        timestamp: ts
      });
    }
  }

  async watchQuotedMedia({ chatJid, quotedId, quotedParticipant, quotedMessage, sourceLabel, ts }) {
    const now = Date.now();
    const lastSeen = this.quotedWatchSeen.get(quotedId) || 0;
    if (now - lastSeen < QUOTED_WATCH_DEDUPE_MS) return null;

    const existing = this.store.getCachedMediaByMessageId(quotedId);
    if (existing) {
      this.quotedWatchSeen.set(quotedId, now);
      return {
        mediaId: existing.mediaId,
        path: existing.path,
        sizeBytes: existing.sizeBytes,
        mimeType: existing.mimeType,
        isVO: false
      };
    }

    const qUnwrapped = unwrapMessage(quotedMessage);
    if (!qUnwrapped.message) return null;
    const qDetails = extractMessageDetails(qUnwrapped.message);
    if (!isDownloadable(qDetails) || !qDetails.hasMediaKey) return null;

    const fakeMsg = {
      key: {
        remoteJid: chatJid,
        id: quotedId,
        participant: quotedParticipant || undefined
      },
      message: qUnwrapped.message
    };

    try {
      const saved = await this.downloadAndCacheMedia(fakeMsg, qDetails);
      this.quotedWatchSeen.set(quotedId, now);
      const isVO = qUnwrapped.isViewOnce || qDetails.mediaViewOnce;
      this.store.upsertMessage({
        messageId: quotedId,
        chatJid,
        senderJid: quotedParticipant || '',
        senderName: jidUser(quotedParticipant || chatJid),
        sourceLabel,
        messageType: qDetails.msgType,
        caption: qDetails.caption,
        originalCaption: qDetails.caption,
        isGroup: chatJid.endsWith('@g.us'),
        isViewOnce: isVO,
        mediaId: saved.mediaId,
        mediaPath: saved.path,
        mimeType: qDetails.mimeType,
        fileName: qDetails.fileName,
        sizeBytes: saved.sizeBytes,
        mediaStatus: 'SAVED',
        timestamp: ts
      });
      if (isVO) {
        this.emit('view_once', {
          messageId: quotedId,
          chatJid,
          senderJid: quotedParticipant || '',
          sourceLabel,
          messageType: qDetails.msgType,
          caption: qDetails.caption,
          isViewOnce: true,
          mediaId: saved.mediaId,
          mimeType: qDetails.mimeType,
          fileName: qDetails.fileName,
          sizeBytes: saved.sizeBytes,
          mediaAvailable: true,
          mediaStatus: 'SAVED',
          timestamp: ts
        });
      }
      return { ...saved, mimeType: qDetails.mimeType, isVO };
    } catch {
      // Do not permanently poison retry window on transient failure
      return null;
    }
  }

  async processRevoke(targetKey, targetMsgId, ts) {
    if (!targetMsgId) return;
    const saved = this.store.getMessage(targetMsgId);
    this.store.markDeleted(targetMsgId, ts);

    const chatJid = targetKey?.remoteJid || saved?.chatJid || '';
    const isGroup = chatJid.endsWith('@g.us');
    const senderName = saved?.senderName || jidUser(targetKey?.participant || chatJid);
    const sourceLabel = saved?.sourceLabel || (await this.resolveSourceLabel(chatJid, isGroup, false));

    this.emit('anti_delete', {
      messageId: targetMsgId,
      chatJid,
      senderJid: saved?.senderJid || targetKey?.participant || '',
      senderName,
      sourceLabel,
      messageType: saved?.messageType || 'TEXT',
      text: saved?.originalText || saved?.text || '',
      caption: saved?.originalCaption || saved?.caption || '',
      mediaId: saved?.mediaId || '',
      mimeType: saved?.mimeType || '',
      fileName: saved?.fileName || '',
      sizeBytes: saved?.sizeBytes || 0,
      mediaAvailable: Boolean(saved?.mediaAvailable),
      isGroup,
      deletedAt: ts,
      timestamp: saved?.timestamp || ts
    });

    const allowed =
      this.config.antiDeleteEnabled &&
      ((isGroup && this.config.antiDeleteGroup) || (!isGroup && this.config.antiDeletePrivate));

    if (!allowed || !saved) return;

    const target = this.config.antiDeleteTargetJid || this.selfJid;
    if (!target) return;

    const lines = [
      '[ANTI-DELETE]',
      `Pengirim: ${senderName} (${sourceLabel})`,
      `ID: ${targetMsgId}`,
      `Dihapus: ${formatWIB(ts)}`,
      saved.originalText || saved.text ? `Isi: ${saved.originalText || saved.text}` : '',
      saved.originalCaption || saved.caption ? `Caption: ${saved.originalCaption || saved.caption}` : ''
    ].filter(Boolean);

    await this.sendText({ chatJid: target, text: lines.join('\n') }).catch(() => {});
  }

  async processEdit(key, pm, ts) {
    const targetMsgId = pm?.key?.id || key?.id || '';
    if (!targetMsgId || !pm?.editedMessage) return;

    const { message } = unwrapMessage(pm.editedMessage);
    if (!message) return;
    const details = extractMessageDetails(message);
    await this.processEditContent({
      key: { ...key, remoteJid: pm?.key?.remoteJid || key?.remoteJid },
      targetMsgId,
      messageType: details.msgType,
      newText: details.text,
      newCaption: details.caption,
      editTimestamp: pm.timestampMs ? toTimestampMs(pm.timestampMs) : ts
    });
  }

  async processEditContent({ key, targetMsgId, messageType, newText, newCaption, editTimestamp }) {
    const saved = this.store.getMessage(targetMsgId);
    const chatJid = key?.remoteJid || saved?.chatJid || '';
    const isGroup = chatJid.endsWith('@g.us');
    const isStatus = chatJid === 'status@broadcast';
    const senderJid = saved?.senderJid || this.resolveSenderJid(key);
    const senderName = saved?.senderName || jidUser(senderJid);
    const sourceLabel = saved?.sourceLabel || (await this.resolveSourceLabel(chatJid, isGroup, isStatus));

    const result = this.store.recordRevisionTx({
      messageId: targetMsgId,
      chatJid,
      senderJid,
      senderName,
      sourceLabel,
      messageType: messageType || saved?.messageType || 'TEXT',
      newText,
      newCaption,
      isGroup,
      isStatus,
      editTimestamp,
      originalTimestamp: saved?.timestamp || editTimestamp
    });

    if (result.isDuplicate) return;

    this.emit('anti_edit', {
      ...result.revision,
      originalFound: result.originalFound,
      previousAvailable: result.previousAvailable,
      isGroup
    });

    const allowed =
      this.config.antiEditEnabled &&
      this.config.antiEditNotify &&
      ((isGroup && this.config.antiEditGroup) || (!isGroup && this.config.antiEditPrivate));

    if (!allowed) return;
    const target = this.config.antiEditTargetJid || this.selfJid;
    if (!target) return;

    const rev = result.revision;
    const lines = [
      '[ANTI-EDIT]',
      `Pengirim: ${senderName} (${sourceLabel})`,
      `Revisi #${rev.revisionNumber}`,
      `ID: ${targetMsgId}`,
      `Waktu: ${formatWIB(editTimestamp)}`,
      result.originalFound ? `Asli: ${rev.originalText || '(kosong)'}` : 'Asli: (tidak tersedia)',
      rev.previousText && rev.previousText !== rev.originalText ? `Sebelumnya: ${rev.previousText}` : '',
      `Sekarang: ${rev.currentText || '(kosong)'}`
    ].filter(Boolean);

    await this.sendText({ chatJid: target, text: lines.join('\n') }).catch(() => {});
  }

  async downloadAndCacheMedia(msg, details) {
    const mod = await this.loadBaileys();
    const downloadMediaMessage = mod.downloadMediaMessage;
    const downloadContentFromMessage = mod.downloadContentFromMessage;
    if (typeof downloadMediaMessage !== 'function' && typeof downloadContentFromMessage !== 'function') {
      throw new Error('fungsi unduh media tidak tersedia pada modul Baileys');
    }

    const mediaId = randomId(12);
    const ext = extFromMime(details.mimeType);
    const targetPath = safeCachePath(this.cacheDir, `${mediaId}${ext}`);
    const tmpPath = safeCachePath(this.cacheDir, `${mediaId}${ext}.tmp`);

    let lastErr = null;
    for (let attempt = 1; attempt <= 2; attempt++) {
      try {
        let buffer = null;

        // Strategy 1: direct stream download (low memory, fast)
        if (typeof downloadContentFromMessage === 'function' && details.mediaNode && details.baileysMediaType) {
          try {
            const stream = await downloadContentFromMessage(details.mediaNode, details.baileysMediaType);
            const chunks = [];
            for await (const chunk of stream) chunks.push(chunk);
            const joined = Buffer.concat(chunks);
            if (joined.length > 0) buffer = joined;
          } catch (streamErr) {
            lastErr = streamErr;
          }
        }

        // Strategy 2: fallback to downloadMediaMessage with reuploadRequest
        if (!buffer && typeof downloadMediaMessage === 'function') {
          buffer = await downloadMediaMessage(
            msg,
            'buffer',
            {},
            {
              logger: this.logger,
              reuploadRequest: this.sock?.updateMediaMessage
            }
          );
        }

        if (!Buffer.isBuffer(buffer) || buffer.length === 0) {
          throw lastErr || new Error('buffer media kosong (0 bytes)');
        }
        return this.cacheMediaBuffer(buffer, details.mimeType, details.fileName, details.sizeBytes || 0);
      } catch (err) {
        lastErr = err;
        try {
          if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
        } catch {
          // ignore
        }
        if (attempt < 2) await sleep(500);
      }
    }
    throw lastErr || new Error('gagal mengunduh media');
  }

  cacheMediaBuffer(buffer, mimeType, fileName = '', expectedSize = 0) {
    if (!Buffer.isBuffer(buffer) || buffer.length === 0) {
      throw new Error('buffer media kosong (0 bytes)');
    }
    const mediaId = randomId(12);
    const ext = extFromMime(mimeType);
    const targetPath = safeCachePath(this.cacheDir, `${mediaId}${ext}`);
    const tmpPath = safeCachePath(this.cacheDir, `${mediaId}${ext}.tmp`);
    try {
      fs.writeFileSync(tmpPath, buffer);
      fs.renameSync(tmpPath, targetPath);
      const sizeBytes = validateMediaFile(targetPath, expectedSize);
      this.store.pruneCacheFiles?.();
      return { mediaId, path: targetPath, sizeBytes, fileName };
    } catch (err) {
      try {
        if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
      } catch {
        // ignore
      }
      throw err;
    }
  }

  ensureConnected() {
    if (!this.sock || !this.connected) {
      throw new Error('WhatsApp belum terhubung');
    }
  }

  async react({ chatJid, senderJid = '', messageId = '', emoji = '', typing = undefined }) {
    this.ensureConnected();
    const target = normalizeUserJid(chatJid);
    if (!target) {
      throw new Error('chatJid wajib diisi');
    }
    if (typeof typing === 'boolean') {
      await this.sock.sendPresenceUpdate(typing ? 'composing' : 'paused', target).catch(() => {});
    }
    if (String(messageId || '').trim()) {
      await this.sock.sendMessage(target, {
        react: {
          text: emoji,
          key: {
            remoteJid: target,
            id: messageId,
            participant: senderJid || undefined
          }
        }
      });
    }
    return { ok: true };
  }

  buildQuotedOption(chatJid, quotedId) {
    if (!quotedId) return undefined;
    return {
      quoted: {
        key: { remoteJid: chatJid, id: quotedId },
        message: { conversation: this.store.getMessage(quotedId)?.text || '' }
      }
    };
  }

  async sendText({ chatJid, text, quotedId = '' }) {
    this.ensureConnected();
    const target = normalizeUserJid(chatJid);
    if (!target) throw new Error('chatJid wajib diisi');
    await this.sock.sendMessage(target, { text: String(text || '') }, this.buildQuotedOption(target, quotedId));
    return { ok: true };
  }

  async handleHistorySync({ messages = [], contacts = [] } = {}) {
    if (Array.isArray(contacts) && contacts.length > 0) {
      this.recordContacts(contacts);
    }
    if (!Array.isArray(messages) || messages.length === 0) return { indexed: 0 };
    if (String(this.config.loggingMode || 'on').toLowerCase() === 'off') return { indexed: 0 };

    let indexed = 0;
    for (const msg of messages) {
      try {
        const key = msg?.key;
        if (!key?.id || !key?.remoteJid || !msg?.message) continue;
        if (!this.shouldLog(key)) continue;

        const { message: unwrapped, isViewOnce: wrappedVO } = unwrapMessage(msg.message);
        if (!unwrapped) continue;
        const details = extractMessageDetails(unwrapped);
        if (!details.text && !details.caption && !details.mediaNode) continue;

        const chatJid = key.remoteJid;
        const isGroup = chatJid.endsWith('@g.us');
        const isStatus = chatJid === 'status@broadcast';
        const isFromMe = Boolean(key.fromMe);
        const senderJid = isFromMe && this.selfJid ? this.selfJid : this.resolveSenderJid(key);
        const senderName = String(msg.pushName || jidUser(senderJid) || 'Unknown').trim();
        const ts = toTimestampMs(msg.messageTimestamp);
        const isVO = wrappedVO || details.mediaViewOnce || hasViewOnceWrapper(msg) || Boolean(key.isViewOnce);

        this.store.upsertMessage({
          messageId: key.id,
          chatJid,
          senderJid,
          senderName,
          sourceLabel: isStatus ? 'Status' : isGroup ? chatJid : 'Private Chat',
          messageType: details.msgType,
          text: details.text,
          caption: details.caption,
          originalText: details.text,
          originalCaption: details.caption,
          isGroup,
          isStatus,
          isViewOnce: isVO,
          isFromMe,
          mimeType: details.mimeType,
          fileName: details.fileName,
          sizeBytes: details.sizeBytes || 0,
          mediaStatus: 'METADATA_ONLY',
          timestamp: ts
        });
        indexed++;
      } catch {
        // continue indexing remaining history entries
      }
    }
    if (indexed > 0) {
      this.logger.info(`[history-sync] indexed ${indexed} pre-existing messages/statuses`);
      this.emit('history_sync', { indexed });
    }
    return { indexed };
  }

  async sendSticker({
    chatJid,
    webpBase64,
    isAnimated = true,
    quotedId = '',
    audioBase64 = '',
    audioMimeType = 'audio/ogg; codecs=opus',
    audioSeconds = 0,
    emoji = '🔊'
  }) {
    this.ensureConnected();
    const target = normalizeUserJid(chatJid);
    if (!target || !webpBase64) throw new Error('chatJid dan webpBase64 wajib diisi');

    const stickerBuf = Buffer.from(webpBase64, 'base64');
    if (stickerBuf.length === 0) throw new Error('data sticker kosong');

    const quotedOption = this.buildQuotedOption(target, quotedId);
    if (audioBase64) {
      const audioBuf = Buffer.from(audioBase64, 'base64');
      if (audioBuf.length > 0) {
        const mod = await this.loadBaileys();
        return sendSoundStickerWithBaileys({
          sock: this.sock,
          baileysMod: mod,
          target,
          stickerBuf,
          audioBuf,
          audioMimeType,
          audioSeconds,
          isAnimated,
          emoji,
          quotedOption
        });
      }
    }

    await this.sock.sendMessage(target, { sticker: stickerBuf }, quotedOption);
    return {
      ok: true,
      target,
      bytes: stickerBuf.length,
      soundSticker: false
    };
  }

  async sendMedia({ chatJid, mimeType = 'application/octet-stream', base64, caption = '', fileName = '', quotedId = '', isPtt = false }) {
    this.ensureConnected();
    const target = normalizeUserJid(chatJid);
    if (!target || !base64) throw new Error('chatJid dan base64 wajib diisi');

    const buf = Buffer.from(base64, 'base64');
    if (buf.length === 0) throw new Error('data media kosong');

    const mime = String(mimeType).toLowerCase();
    let payload;
    if (mime.startsWith('image/')) {
      payload = { image: buf, caption, mimetype: mimeType };
    } else if (mime.startsWith('video/')) {
      payload = { video: buf, caption, mimetype: mimeType };
    } else if (mime.startsWith('audio/')) {
      payload = { audio: buf, mimetype: mimeType, ptt: Boolean(isPtt) };
    } else {
      payload = {
        document: buf,
        mimetype: mimeType,
        fileName: fileName || `file${extFromMime(mimeType)}`,
        caption
      };
    }

    await this.sock.sendMessage(target, payload, this.buildQuotedOption(target, quotedId));
    return {
      ok: true,
      target,
      bytes: buf.length
    };
  }

  async groupAction({ action = '', groupJid = '', targets = [], value = '' }) {
    this.ensureConnected();
    const group = normalizeUserJid(groupJid);
    if (!group) throw new Error('groupJid wajib diisi');
    const cleanTargets = (Array.isArray(targets) ? targets : []).map(normalizeUserJid).filter(Boolean);
    const act = String(action || '').trim().toLowerCase();

    switch (act) {
      case 'add':
      case 'remove':
      case 'promote':
      case 'demote':
        await this.sock.groupParticipantsUpdate(group, cleanTargets, act);
        break;
      case 'subject':
      case 'rename':
        await this.sock.groupUpdateSubject(group, String(value || ''));
        break;
      case 'description':
      case 'desc':
        await this.sock.groupUpdateDescription(group, String(value || ''));
        break;
      case 'lock':
      case 'announce':
        await this.sock.groupSettingUpdate(group, 'announcement');
        break;
      case 'unlock':
      case 'not_announcement':
        await this.sock.groupSettingUpdate(group, 'not_announcement');
        break;
      case 'leave':
        await this.sock.groupLeave(group);
        break;
      default:
        throw new Error(`aksi grup tidak didukung: ${act}`);
    }
    return { ok: true };
  }

  async shutdown() {
    this.shuttingDown = true;
    await this.disconnect();
  }
}
