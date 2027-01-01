import { describe, it, beforeEach, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
  DEFAULT_BOT_CONFIG,
  isSafeMediaId,
  jidType,
  normalizeCompanionProfile,
  normalizeConfig,
  resolveViewOnceDests,
  safeCachePath,
  shouldLogKeys,
  stripDevice,
  validateMediaFile
} from '../src/config.js';
import {
  PROTOCOL_TYPE_MESSAGE_EDIT,
  PROTOCOL_TYPE_REVOKE,
  extractContextInfo,
  extractMessageDetails,
  extractProtocolMessage,
  extractSecretEncryptedEdit,
  hasDecryptableMedia,
  hasViewOnceWrapper,
  isDownloadable,
  isEditProtocol,
  isRevokeProtocol,
  isViewOnceStub,
  unwrapMessage
} from '../src/message-parser.js';
import { attachViewOnceFanoutHook, createViewOnceResendRequester, VIEW_ONCE_STUB_TEXT } from '../src/viewonce-hooks.js';
import {
  buildSoundStickerWirePayload,
  extractWebpDimensions,
  sendSoundStickerWithBaileys
} from '../src/sound-sticker.js';
import { NexusCacheStore } from '../src/store.js';
import { createNexusServer } from '../src/server.js';

function makeTempEnv() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nexus-baileys-test-'));
  const dbPath = path.join(dir, 'test.db');
  const cacheDir = path.join(dir, 'cache');
  const store = new NexusCacheStore(dbPath, cacheDir);
  return { dir, dbPath, cacheDir, store };
}

function createFakeManager(store) {
  let cfg = { ...DEFAULT_BOT_CONFIG };
  const listeners = new Set();
  return {
    selfJid: '628111111111@s.whatsapp.net',
    getStatus: () => ({
      ok: true,
      connected: false,
      jid: '',
      selfJid: '628111111111@s.whatsapp.net',
      ffmpegAvailable: false,
      config: { ...cfg },
      ts: Date.now()
    }),
    getConfig: () => ({ ...cfg }),
    updateConfig: (next) => {
      cfg = normalizeConfig({ ...cfg, ...next });
      store.saveConfig(cfg);
      return { ...cfg };
    },
    subscribe: (fn) => {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    pair: async () => ({ pairingCode: 'ABCD-EFGH', connected: false, jid: '', selfJid: '' }),
    reconnect: async () => ({ connected: false, jid: '', selfJid: '' }),
    disconnect: async () => ({ ok: true }),
    logout: async () => ({ ok: true }),
    react: async () => ({ ok: true }),
    sendText: async () => ({ ok: true }),
    sendSticker: async () => ({ ok: true, bytes: 10, soundSticker: false }),
    sendMedia: async () => ({ ok: true, bytes: 10 }),
    groupAction: async () => ({ ok: true })
  };
}

describe('config helpers', () => {
  it('safeCachePath rejects traversal and invalid filenames', () => {
    const base = path.join(os.tmpdir(), 'nexus-safe-cache-base');
    assert.throws(() => safeCachePath(base, ''));
    assert.throws(() => safeCachePath(base, '.'));
    assert.throws(() => safeCachePath(base, '..'));
    assert.throws(() => safeCachePath(base, '../secret.jpg'));
    assert.throws(() => safeCachePath(base, 'sub/file.jpg'));
    assert.throws(() => safeCachePath(base, 'sub\\file.jpg'));
    assert.throws(() => safeCachePath(base, '/etc/passwd'));

    const okPath = safeCachePath(base, 'abcdef1234.jpg');
    assert.equal(okPath, path.resolve(base, 'abcdef1234.jpg'));
  });

  it('isSafeMediaId validates ID format', () => {
    assert.equal(isSafeMediaId('a1b2c3d4_e5'), true);
    assert.equal(isSafeMediaId('../bad'), false);
    assert.equal(isSafeMediaId('ab'), false);
  });

  it('resolveViewOnceDests supports owner, same/chat, both, and dedupes self origin', () => {
    const self = '628123456789@s.whatsapp.net';
    const other = '628987654321@s.whatsapp.net';

    assert.deepEqual(resolveViewOnceDests({ viewOnceTargetJid: 'owner' }, other, self), ['self']);
    assert.deepEqual(resolveViewOnceDests({ viewOnceTargetJid: 'same' }, other, self), [other]);
    assert.deepEqual(resolveViewOnceDests({ viewOnceTargetJid: 'chat' }, other, self), [other]);
    assert.deepEqual(resolveViewOnceDests({ viewOnceTargetJid: 'both' }, other, self), ['self', other]);
    assert.deepEqual(resolveViewOnceDests({ viewOnceTargetJid: 'both' }, self, self), ['self']);
    assert.deepEqual(resolveViewOnceDests({ viewOnceTargetJid: '628555@s.whatsapp.net' }, other, self), [
      '628555@s.whatsapp.net'
    ]);
  });

  it('normalizeCompanionProfile allows only standard browser profiles', () => {
    assert.equal(normalizeCompanionProfile('CHROME'), 'CHROME');
    assert.equal(normalizeCompanionProfile('WINDOWS'), 'WINDOWS');
    assert.equal(normalizeCompanionProfile('UNKNOWN'), 'SAFARI_MACOS');
  });

  it('validateMediaFile rejects 0-byte and missing files', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nexus-media-val-'));
    try {
      const emptyFile = path.join(dir, 'empty.jpg');
      fs.writeFileSync(emptyFile, Buffer.alloc(0));
      assert.throws(() => validateMediaFile(emptyFile, 0));
      assert.throws(() => validateMediaFile(path.join(dir, 'missing.jpg'), 0));

      const validFile = path.join(dir, 'ok.jpg');
      fs.writeFileSync(validFile, Buffer.from('hello-image-data'));
      assert.equal(validateMediaFile(validFile, 0), 16);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });
});

describe('message-parser', () => {
  it('unwraps viewOnceMessageV2 and associatedChildMessage wrappers', () => {
    const wrapped = {
      associatedChildMessage: {
        message: {
          viewOnceMessageV2: {
            message: {
              imageMessage: {
                mimetype: 'image/jpeg',
                caption: 'rahasia',
                url: 'https://example.invalid/media',
                mediaKey: Buffer.from([1, 2, 3]),
                fileLength: 1024
              }
            }
          }
        }
      }
    };
    const res = unwrapMessage(wrapped);
    assert.equal(res.isViewOnce, true);
    const details = extractMessageDetails(res.message);
    assert.equal(details.msgType, 'IMAGE');
    assert.equal(details.caption, 'rahasia');
    assert.equal(isDownloadable(details), true);
  });

  it('extracts poll creation text cleanly', () => {
    const details = extractMessageDetails({
      pollCreationMessageV3: {
        name: 'Makan siang?',
        options: [{ optionName: 'Nasi Goreng' }, { optionName: 'Sate' }]
      }
    });
    assert.equal(details.msgType, 'POLL');
    assert.match(details.text, /Makan siang\?/);
    assert.match(details.text, /Nasi Goreng/);
    assert.match(details.text, /Sate/);
  });

  it('detects view_once_unavailable stubs honestly', () => {
    assert.equal(
      isViewOnceStub({
        key: { id: 'VO1', isViewOnce: true },
        messageStubParameters: ['view_once_unavailable']
      }),
      true
    );
    assert.equal(
      isViewOnceStub({
        key: { id: 'VO2', isViewOnce: true },
        message: null
      }),
      true
    );
  });

  it('identifies revoke and edit protocol messages', () => {
    const revokePm = extractProtocolMessage({
      protocolMessage: { type: PROTOCOL_TYPE_REVOKE, key: { id: 'M1' } }
    });
    assert.equal(isRevokeProtocol(revokePm), true);
    assert.equal(isEditProtocol(revokePm), false);

    const editPm = extractProtocolMessage({
      editedMessage: {
        message: {
          protocolMessage: {
            type: PROTOCOL_TYPE_MESSAGE_EDIT,
            key: { id: 'M2' },
            editedMessage: { conversation: 'revisi baru' }
          }
        }
      }
    });
    assert.equal(isEditProtocol(editPm), true);
    assert.equal(isRevokeProtocol(editPm), false);
  });
});

describe('NexusCacheStore', () => {
  let env;

  beforeEach(() => {
    env = makeTempEnv();
  });

  afterEach(() => {
    env.store.close();
    fs.rmSync(env.dir, { recursive: true, force: true });
  });

  it('persists config changes', () => {
    env.store.saveConfig({ prefix: '!', antiEditGroup: false, companionProfile: 'CHROME' });
    const loaded = env.store.loadConfig();
    assert.equal(loaded.prefix, '!');
    assert.equal(loaded.antiEditGroup, false);
    assert.equal(loaded.companionProfile, 'CHROME');
  });

  it('records multi-revision edits atomically and deduplicates identical content', () => {
    const ts = 1700000000000;
    env.store.upsertMessage({
      messageId: 'MSG-EDIT-1',
      chatJid: '6281@s.whatsapp.net',
      senderJid: '6282@s.whatsapp.net',
      senderName: 'Budi',
      messageType: 'TEXT',
      text: 'Versi awal',
      timestamp: ts
    });

    const r1 = env.store.recordRevisionTx({
      messageId: 'MSG-EDIT-1',
      chatJid: '6281@s.whatsapp.net',
      senderName: 'Budi',
      newText: 'Versi dua',
      editTimestamp: ts + 1000
    });
    assert.equal(r1.isDuplicate, false);
    assert.equal(r1.originalFound, true);
    assert.equal(r1.revision.revisionNumber, 1);
    assert.equal(r1.revision.originalText, 'Versi awal');
    assert.equal(r1.revision.previousText, 'Versi awal');
    assert.equal(r1.revision.currentText, 'Versi dua');

    // Duplicate edit should be ignored
    const dup = env.store.recordRevisionTx({
      messageId: 'MSG-EDIT-1',
      chatJid: '6281@s.whatsapp.net',
      senderName: 'Budi',
      newText: 'Versi dua',
      editTimestamp: ts + 1500
    });
    assert.equal(dup.isDuplicate, true);

    const r2 = env.store.recordRevisionTx({
      messageId: 'MSG-EDIT-1',
      chatJid: '6281@s.whatsapp.net',
      senderName: 'Budi',
      newText: 'Versi tiga',
      editTimestamp: ts + 2000
    });
    assert.equal(r2.isDuplicate, false);
    assert.equal(r2.revision.revisionNumber, 2);
    assert.equal(r2.revision.previousText, 'Versi dua');
    assert.equal(r2.revision.currentText, 'Versi tiga');

    const revs = env.store.getRevisionsForMessage('MSG-EDIT-1');
    assert.equal(revs.length, 2);
    assert.equal(env.store.getMessage('MSG-EDIT-1').originalText, 'Versi awal');
    assert.equal(env.store.getMessage('MSG-EDIT-1').text, 'Versi tiga');
    assert.equal(env.store.getMessage('MSG-EDIT-1').revisionCount, 2);
  });

  it('handles edits when original message is missing with ORIGINAL_UNAVAILABLE', () => {
    const r = env.store.recordRevisionTx({
      messageId: 'MSG-MISSING',
      chatJid: '6281@s.whatsapp.net',
      senderName: 'Siti',
      newText: 'Teks setelah edit',
      editTimestamp: Date.now()
    });
    assert.equal(r.originalFound, false);
    assert.equal(r.revision.processingStatus, 'ORIGINAL_UNAVAILABLE');
  });

  it('preserves SAVED media status on duplicate upsert and supports Peek queries', () => {
    const mediaPath = safeCachePath(env.cacheDir, 'media1234.jpg');
    fs.writeFileSync(mediaPath, Buffer.from('jpeg-payload-bytes'));

    env.store.upsertMessage({
      messageId: 'VO-1',
      chatJid: 'grp@g.us',
      senderJid: '6282@s.whatsapp.net',
      senderName: 'Ani',
      messageType: 'IMAGE',
      caption: 'Foto penting',
      isGroup: true,
      isViewOnce: true,
      mediaId: 'media1234',
      mediaPath,
      mimeType: 'image/jpeg',
      sizeBytes: 18,
      mediaStatus: 'SAVED',
      timestamp: 1000
    });

    // Subsequent metadata-only upsert must not overwrite SAVED
    env.store.upsertMessage({
      messageId: 'VO-1',
      chatJid: 'grp@g.us',
      senderName: 'Ani',
      mediaStatus: 'FAILED',
      failureReason: 'stale retry',
      timestamp: 1000
    });

    const got = env.store.getMessage('VO-1');
    assert.equal(got.mediaStatus, 'SAVED');
    assert.equal(got.failureReason, '');
    assert.equal(got.mediaAvailable, true);

    env.store.markDeleted('VO-1', 2000);
    assert.equal(env.store.queryPeekMessages({ id: 'VO-1' }).length, 1);
    assert.equal(env.store.queryPeekMessages({ from: 'ani' }).length, 1);
    assert.equal(env.store.queryPeekMessages({ q: 'penting' }).length, 1);
    assert.equal(env.store.queryPeekMessages({ chat: 'grp@g.us' }).length, 1);
    assert.equal(env.store.queryPeekMessages({ type: 'viewonce' }).length, 1);
    assert.equal(env.store.queryPeekMessages({ type: 'deleted' }).length, 1);

    const status = env.store.getPeekStatus(DEFAULT_BOT_CONFIG);
    assert.equal(status.totalMessages, 1);
    assert.equal(status.viewOnceCount, 1);
    assert.equal(status.deletedCount, 1);
    assert.equal(status.cachedMediaFiles, 1);
  });
});

describe('HTTP API server', () => {
  let env;
  let api;
  let baseUrl;
  const token = 'secret-test-token';

  beforeEach(async () => {
    env = makeTempEnv();
    const manager = createFakeManager(env.store);
    api = createNexusServer({
      manager,
      store: env.store,
      authToken: token,
      wsLoader: async () => ({})
    });
    await new Promise((resolve) => api.server.listen(0, '127.0.0.1', resolve));
    const addr = api.server.address();
    baseUrl = `http://127.0.0.1:${addr.port}`;
  });

  afterEach(async () => {
    await api.close();
    env.store.close();
    fs.rmSync(env.dir, { recursive: true, force: true });
  });

  it('enforces Bearer auth on /api/v1/* and leaves /health public', async () => {
    const health = await fetch(`${baseUrl}/health`);
    assert.equal(health.status, 200);
    const healthJson = await health.json();
    assert.equal(healthJson.ok, true);

    const unauth = await fetch(`${baseUrl}/api/v1/config`);
    assert.equal(unauth.status, 401);

    const wrong = await fetch(`${baseUrl}/api/v1/config`, {
      headers: { Authorization: 'Bearer wrong-token' }
    });
    assert.equal(wrong.status, 401);
  });

  it('supports GET/POST config, peek endpoints, edits, and media serving', async () => {
    const headers = {
      Authorization: `Bearer ${token}`,
      'Content-Type': 'application/json'
    };

    const postCfg = await fetch(`${baseUrl}/api/v1/config`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ prefix: '#', autoPeekViewOnce: false })
    });
    assert.equal(postCfg.status, 200);
    const cfgJson = await postCfg.json();
    assert.equal(cfgJson.config.prefix, '#');
    assert.equal(cfgJson.config.autoPeekViewOnce, false);

    const mediaPath = safeCachePath(env.cacheDir, 'deadbeef01.png');
    const payload = Buffer.from('fake-png-content');
    fs.writeFileSync(mediaPath, payload);

    env.store.upsertMessage({
      messageId: 'M-MEDIA-1',
      chatJid: '6281@s.whatsapp.net',
      senderName: 'Dewi',
      messageType: 'IMAGE',
      isViewOnce: true,
      mediaId: 'deadbeef01',
      mediaPath,
      mimeType: 'image/png',
      fileName: 'sample.png',
      sizeBytes: payload.length,
      mediaStatus: 'SAVED',
      timestamp: Date.now()
    });
    env.store.recordRevisionTx({
      messageId: 'M-MEDIA-1',
      chatJid: '6281@s.whatsapp.net',
      senderName: 'Dewi',
      newCaption: 'caption baru',
      editTimestamp: Date.now()
    });

    const peekRes = await fetch(`${baseUrl}/api/v1/peek/messages?type=viewonce`, { headers });
    assert.equal(peekRes.status, 200);
    const peekJson = await peekRes.json();
    assert.equal(peekJson.count, 1);

    const revRes = await fetch(`${baseUrl}/api/v1/peek/revisions/M-MEDIA-1`, { headers });
    assert.equal(revRes.status, 200);
    const revJson = await revRes.json();
    assert.equal(revJson.count, 1);

    const editsRes = await fetch(`${baseUrl}/api/v1/edits/recent`, { headers });
    assert.equal(editsRes.status, 200);
    const editsJson = await editsRes.json();
    assert.equal(editsJson.count, 1);

    const mediaRes = await fetch(`${baseUrl}/api/v1/media/deadbeef01`, { headers });
    assert.equal(mediaRes.status, 200);
    assert.equal(mediaRes.headers.get('content-type'), 'image/png');
    assert.equal(mediaRes.headers.get('x-media-size'), String(payload.length));
    assert.equal(mediaRes.headers.get('x-content-type-options'), 'nosniff');
    assert.equal(mediaRes.headers.get('x-file-name'), 'sample.png');
    assert.deepEqual(Buffer.from(await mediaRes.arrayBuffer()), payload);

    const voMediaRes = await fetch(`${baseUrl}/api/v1/viewonce/media/M-MEDIA-1`, { headers });
    assert.equal(voMediaRes.status, 200);
    assert.equal(voMediaRes.headers.get('x-media-id'), 'deadbeef01');

    const latestRes = await fetch(`${baseUrl}/api/v1/viewonce/latest`, { headers });
    assert.equal(latestRes.status, 200);
    const latestJson = await latestRes.json();
    assert.equal(latestJson.messageId, 'M-MEDIA-1');

    const badMedia = await fetch(`${baseUrl}/api/v1/media/..%2Fsecret`, { headers });
    assert.equal(badMedia.status, 404);
  });
});

describe('Al-Jinbot ported legitimate helpers', () => {
  it('stripDevice, jidType, and shouldLogKeys handle modes and LID aliases', () => {
    assert.equal(stripDevice('628123:12@s.whatsapp.net'), '628123@s.whatsapp.net');
    assert.equal(stripDevice('999888:3@lid'), '999888@lid');
    assert.equal(jidType('999888@lid'), 'lid');
    assert.equal(jidType('628123@s.whatsapp.net'), 'pn');
    assert.equal(jidType('123@g.us'), 'group');
    assert.equal(jidType('123@newsletter'), 'newsletter');

    const key = { remoteJid: '999888:2@lid' };
    const lidMap = (lid) => (lid === '999888@lid' ? '628123@s.whatsapp.net' : null);

    assert.equal(shouldLogKeys({ loggingMode: 'on' }, [key], lidMap), true);
    assert.equal(shouldLogKeys({ loggingMode: 'off' }, [key], lidMap), false);
    assert.equal(
      shouldLogKeys({ loggingMode: 'only', loggingOnly: ['628123@s.whatsapp.net'] }, [key], lidMap),
      true
    );
    assert.equal(
      shouldLogKeys({ loggingMode: 'only', loggingOnly: ['628999@s.whatsapp.net'] }, [key], lidMap),
      false
    );
  });

  it('persists LID-to-PN mappings in SQLite store', () => {
    const env = makeTempEnv();
    try {
      env.store.upsertLidMapping('111222@lid', '628123456789@s.whatsapp.net');
      assert.equal(env.store.getPnForLid('111222@lid'), '628123456789@s.whatsapp.net');
      assert.equal(env.store.getLidForPn('628123456789@s.whatsapp.net'), '111222@lid');
      assert.equal(env.store.getAllLidMappings().length, 1);
    } finally {
      env.store.close();
      fs.rmSync(env.dir, { recursive: true, force: true });
    }
  });

  it('parses poll V5/V6, audioStickerMessage, nested contextInfo, and secretEncryptedMessage edits', () => {
    const pollV6 = extractMessageDetails({
      pollCreationMessageV6: {
        message: {
          pollCreationMessage: {
            name: 'Pilih warna',
            options: [{ optionName: 'Biru' }, { optionName: 'Hijau' }]
          }
        }
      }
    });
    assert.equal(pollV6.msgType, 'POLL');
    assert.match(pollV6.text, /Pilih warna/);
    assert.match(pollV6.text, /Biru/);

    const sticker = extractMessageDetails({
      audioStickerMessage: {
        message: {
          stickerMessage: { mimetype: 'image/webp', url: 'https://example.invalid/s.webp' }
        }
      }
    });
    assert.equal(sticker.msgType, 'STICKER');
    assert.equal(isDownloadable(sticker), true);

    assert.equal(hasViewOnceWrapper({ imageMessage: { viewOnce: true } }), true);
    assert.equal(hasViewOnceWrapper({ conversation: 'halo' }), false);

    const ctx = extractContextInfo({
      ephemeralMessage: {
        message: {
          extendedTextMessage: {
            text: 'balas',
            contextInfo: { stanzaId: 'Q123', participant: '6281@s.whatsapp.net' }
          }
        }
      }
    });
    assert.equal(ctx?.stanzaId, 'Q123');

    const semEdit = extractSecretEncryptedEdit({
      secretEncryptedMessage: {
        secretEncType: 2,
        targetMessageKey: { id: 'ORIG-1' }
      }
    });
    assert.equal(semEdit?.kind, 'MESSAGE_EDIT');
    assert.equal(semEdit?.targetMessageKey?.id, 'ORIG-1');
  });

  it('attachViewOnceFanoutHook emits honest stub when no real message arrived', async () => {
    const wsHandlers = new Map();
    const emitted = [];
    const sock = {
      ws: { on: (ev, fn) => wsHandlers.set(ev, fn) },
      ev: { emit: (ev, data) => emitted.push({ ev, data }) }
    };
    attachViewOnceFanoutHook(sock, { alreadySeen: () => false, delayMs: 20 });
    wsHandlers.get('CB:message')({
      attrs: { id: 'VO-STUB-1', from: '6281@s.whatsapp.net', type: 'view_once' }
    });
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(emitted.length, 1);
    assert.equal(emitted[0].ev, 'messages.upsert');
    assert.deepEqual(emitted[0].data.messages[0].messageStubParameters, [VIEW_ONCE_STUB_TEXT]);
  });

  it('createViewOnceResendRequester sends PDO resend once per message ID', async () => {
    const calls = [];
    const sock = {
      requestPlaceholderResend: async (k) => {
        calls.push(k);
      }
    };
    const requestResend = createViewOnceResendRequester();
    const ok1 = await requestResend(sock, { remoteJid: '6281@s.whatsapp.net', id: 'M-PDO-1' });
    const ok2 = await requestResend(sock, { remoteJid: '6281@s.whatsapp.net', id: 'M-PDO-1' });
    assert.equal(ok1, true);
    assert.equal(ok2, false);
    assert.equal(calls.length, 1);
  });
});

describe('sound-sticker and history-sync helpers', () => {
  it('syncHistoryOnConnect defaults to true and can be toggled', () => {
    assert.equal(DEFAULT_BOT_CONFIG.syncHistoryOnConnect, true);
    assert.equal(normalizeConfig({ syncHistoryOnConnect: false }).syncHistoryOnConnect, false);
    assert.equal(normalizeConfig({}).syncHistoryOnConnect, true);
  });

  it('extractWebpDimensions parses VP8X header and defaults to 512x512', () => {
    const vp8x = Buffer.alloc(30);
    vp8x.write('RIFF', 0, 'ascii');
    vp8x.writeUInt32LE(22, 4);
    vp8x.write('WEBP', 8, 'ascii');
    vp8x.write('VP8X', 12, 'ascii');
    vp8x.writeUInt32LE(10, 16);
    // width = 320 -> 319 = 0x00013f
    vp8x[24] = 0x3f;
    vp8x[25] = 0x01;
    vp8x[26] = 0x00;
    // height = 240 -> 239 = 0x0000ef
    vp8x[27] = 0xef;
    vp8x[28] = 0x00;
    vp8x[29] = 0x00;
    assert.deepEqual(extractWebpDimensions(vp8x), { width: 320, height: 240 });
    assert.deepEqual(extractWebpDimensions(Buffer.from('not-webp')), { width: 512, height: 512 });
  });

  it('buildSoundStickerWirePayload wraps field 134 -> 1 -> 26 with emoji and audio', () => {
    const wire = buildSoundStickerWirePayload({
      stickerMessageBytes: Buffer.from([0x0a, 0x02, 0x61, 0x62]),
      audioMessageBytes: Buffer.from([0x12, 0x02, 0x63, 0x64]),
      emoji: '🔥'
    });
    // Field 134, wire type 2 => (134 << 3) | 2 = 1074 => varint [0xb2, 0x08]
    assert.equal(wire[0], 0xb2);
    assert.equal(wire[1], 0x08);
    assert.ok(wire.includes(Buffer.from('🔥', 'utf8')));
    assert.ok(wire.includes(Buffer.from([0x12, 0x02, 0x63, 0x64])));
  });

  it('sendSoundStickerWithBaileys falls back cleanly to paired sticker + Ogg/Opus audio', async () => {
    const sent = [];
    const sock = {
      sendMessage: async (target, payload) => {
        sent.push({ target, payload });
      }
    };
    const res = await sendSoundStickerWithBaileys({
      sock,
      baileysMod: {},
      target: '6281@s.whatsapp.net',
      stickerBuf: Buffer.from('fake-webp'),
      audioBuf: Buffer.from('fake-ogg'),
      audioSeconds: 5,
      emoji: '🔊'
    });
    assert.equal(res.ok, true);
    assert.equal(res.soundSticker, true);
    assert.equal(res.soundStickerMode, 'paired_audio_fallback');
    assert.equal(sent.length, 2);
    assert.ok(sent[0].payload.sticker);
    assert.equal(sent[1].payload.mimetype, 'audio/ogg; codecs=opus');
    assert.equal(sent[1].payload.seconds, 5);
  });

  it('extractMessageDetails captures jpegThumbnail and hasDecryptableMedia requires mediaKey', () => {
    const thumbBytes = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
    const withoutKey = extractMessageDetails({
      imageMessage: {
        url: 'https://mmg.whatsapp.net/x',
        directPath: '/v/t62',
        viewOnce: true,
        jpegThumbnail: thumbBytes.toString('base64')
      }
    });
    assert.equal(withoutKey.hasThumbnail, true);
    assert.deepEqual(withoutKey.jpegThumbnail, thumbBytes);
    assert.equal(isDownloadable(withoutKey), true);
    assert.equal(hasDecryptableMedia(withoutKey), false);

    const withKey = extractMessageDetails({
      imageMessage: {
        directPath: '/v/t62',
        mediaKey: Buffer.from([1, 2, 3, 4]),
        viewOnce: true
      }
    });
    assert.equal(hasDecryptableMedia(withKey), true);
  });
});

import { BaileysManager, createRetryCounterCache } from '../src/wa-manager.js';

describe('BaileysManager ViewOnce & retry cache', () => {
  let env;
  let manager;

  beforeEach(() => {
    env = makeTempEnv();
    manager = new BaileysManager({
      store: env.store,
      authDir: path.join(env.dir, 'auth'),
      tempDir: path.join(env.dir, 'tmp'),
      cacheDir: env.cacheDir
    });
    manager.selfJid = '628999999999@s.whatsapp.net';
    manager.connected = true;
  });

  afterEach(async () => {
    await manager.shutdown();
    env.store.close();
    fs.rmSync(env.dir, { recursive: true, force: true });
  });

  it('createRetryCounterCache enforces bounded eviction and resolveGetMessage returns raw message before store fallback', async () => {
    const retryCache = createRetryCounterCache(2);
    retryCache.set('k1', 1);
    retryCache.set('k2', 2);
    retryCache.set('k3', 3);
    assert.equal(retryCache.get('k1'), undefined);
    assert.equal(retryCache.get('k3'), 3);
    retryCache.del('k3');
    assert.equal(retryCache.get('k3'), undefined);
    retryCache.flushAll();
    assert.equal(retryCache.get('k2'), undefined);

    const rawMsg = { imageMessage: { url: 'https://mmg.whatsapp.net/1', mimetype: 'image/jpeg' } };
    manager.rememberRawMessage('RAW-1', rawMsg);
    assert.deepEqual(await manager.resolveGetMessage({ id: 'RAW-1' }), rawMsg);

    env.store.upsertMessage({
      messageId: 'TXT-1',
      chatJid: '6281@s.whatsapp.net',
      messageType: 'TEXT',
      text: 'halo dunia',
      timestamp: Date.now()
    });
    assert.deepEqual(await manager.resolveGetMessage({ id: 'TXT-1' }), { conversation: 'halo dunia' });
    assert.equal(await manager.resolveGetMessage({ id: 'UNKNOWN' }), undefined);
  });

  it('auto-forwards ViewOnce once with alreadyForwarded=true and suppresses trailing duplicate message event', async () => {
    const events = [];
    const sentMediaCalls = [];
    manager.subscribe((ev) => events.push(ev));
    manager.downloadAndCacheMedia = async () => manager.cacheMediaBuffer(Buffer.from('vo-image-bytes'), 'image/jpeg', 'vo.jpg');
    manager.sendMedia = async (args) => {
      sentMediaCalls.push(args);
      return { ok: true, bytes: 14 };
    };

    await manager.handleIncomingMessage(
      {
        key: { remoteJid: '628123@s.whatsapp.net', id: 'VO-LIVE-1', fromMe: false },
        messageTimestamp: Math.floor(Date.now() / 1000),
        pushName: 'Iqbal',
        message: {
          viewOnceMessageV2: {
            message: {
              imageMessage: {
                mimetype: 'image/jpeg',
                caption: 'rahasia',
                url: 'https://example.invalid/vo',
                mediaKey: Buffer.from([1, 2, 3, 4]),
                fileLength: 14
              }
            }
          }
        }
      },
      'notify'
    );

    assert.equal(sentMediaCalls.length, 1);
    const voEvents = events.filter((e) => e.type === 'view_once');
    const msgEvents = events.filter((e) => e.type === 'message');
    assert.equal(voEvents.length, 1);
    assert.equal(voEvents[0].alreadyForwarded, true);
    assert.equal(voEvents[0].mediaStatus, 'SAVED');
    assert.equal(msgEvents.length, 0);
  });

  it('auto-forwards PDO-requested ViewOnce even when resend arrives with upsertType=append', async () => {
    const events = [];
    const sentMediaCalls = [];
    manager.subscribe((ev) => events.push(ev));
    manager.downloadAndCacheMedia = async () => manager.cacheMediaBuffer(Buffer.from('vo-pdo-bytes'), 'image/jpeg', 'vo.jpg');
    manager.sendMedia = async (args) => {
      sentMediaCalls.push(args);
      return { ok: true, bytes: 12 };
    };

    manager.rememberPdoRequested('VO-PDO-APPEND');
    await manager.handleIncomingMessage(
      {
        key: { remoteJid: '628123@s.whatsapp.net', id: 'VO-PDO-APPEND', fromMe: false },
        // Old timestamp (> 5 min ago) to verify explicit pdoRequestedIds match drives auto-forward
        messageTimestamp: Math.floor((Date.now() - 20 * 60 * 1000) / 1000),
        pushName: 'Iqbal',
        message: {
          viewOnceMessageV2: {
            message: {
              imageMessage: {
                mimetype: 'image/jpeg',
                url: 'https://example.invalid/vo2',
                mediaKey: Buffer.from([5, 6, 7, 8]),
                fileLength: 12
              }
            }
          }
        }
      },
      'append'
    );

    assert.equal(sentMediaCalls.length, 1);
    const voEvents = events.filter((e) => e.type === 'view_once');
    assert.equal(voEvents.length, 1);
    assert.equal(voEvents[0].alreadyForwarded, true);
  });

  it('caches jpegThumbnail as PREVIEW_THUMBNAIL when ViewOnce stub has no decryptable media', async () => {
    const events = [];
    const sentMediaCalls = [];
    manager.subscribe((ev) => events.push(ev));
    manager.sendMedia = async (args) => {
      sentMediaCalls.push(args);
      return { ok: true, bytes: 4 };
    };
    const thumbBytes = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);

    await manager.handleIncomingMessage(
      {
        key: { remoteJid: '628123@s.whatsapp.net', id: 'VO-STUB-THUMB', fromMe: false, isViewOnce: true },
        messageTimestamp: Math.floor(Date.now() / 1000),
        pushName: 'Iqbal',
        message: {
          viewOnceMessageV2: {
            message: {
              imageMessage: {
                mimetype: 'image/jpeg',
                jpegThumbnail: thumbBytes
              }
            }
          }
        }
      },
      'notify'
    );

    const voEvents = events.filter((e) => e.type === 'view_once');
    assert.equal(voEvents.length, 1);
    assert.equal(voEvents[0].mediaStatus, 'PREVIEW_THUMBNAIL');
    assert.equal(voEvents[0].failureReason, 'PREVIEW_THUMBNAIL');
    assert.equal(voEvents[0].mediaAvailable, false);
    assert.equal(voEvents[0].alreadyForwarded, false);
    assert.ok(voEvents[0].mediaId);
    assert.equal(sentMediaCalls.length, 1);
  });
});

