import http from 'node:http';
import fs from 'node:fs';
import crypto from 'node:crypto';
import { isSafeMediaId, validateMediaFile } from './config.js';

const DEFAULT_JSON_LIMIT = 2 * 1024 * 1024;
const STICKER_JSON_LIMIT = 18 * 1024 * 1024;
const MEDIA_JSON_LIMIT = 24 * 1024 * 1024;

function writeJson(res, statusCode, payload) {
  if (res.headersSent) return;
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json',
    'Content-Length': Buffer.byteLength(body)
  });
  res.end(body);
}

function readJsonBody(req, maxBytes = DEFAULT_JSON_LIMIT) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let done = false;

    req.on('data', (chunk) => {
      if (done) return;
      total += chunk.length;
      if (total > maxBytes) {
        done = true;
        const err = new Error('Payload terlalu besar');
        err.statusCode = 413;
        reject(err);
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });

    req.on('end', () => {
      if (done) return;
      done = true;
      const raw = Buffer.concat(chunks).toString('utf8').trim();
      if (!raw) {
        resolve({});
        return;
      }
      try {
        resolve(JSON.parse(raw));
      } catch {
        const err = new Error('Invalid JSON body');
        err.statusCode = 400;
        reject(err);
      }
    });

    req.on('error', (err) => {
      if (done) return;
      done = true;
      reject(err);
    });
  });
}

function isAuthorized(req, authToken) {
  if (!authToken) return true;
  const header = String(req.headers.authorization || '');
  const expected = `Bearer ${authToken}`;
  const a = Buffer.from(header, 'utf8');
  const b = Buffer.from(expected, 'utf8');
  if (a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}

function safeDecodeParam(value) {
  try {
    return decodeURIComponent(value || '');
  } catch {
    return '';
  }
}

function serveMediaFile(res, media, extraHeaders = {}) {
  let size;
  try {
    size = validateMediaFile(media.path, 0);
  } catch (err) {
    writeJson(res, 404, { error: `File cache media kosong atau rusak: ${err.message}` });
    return;
  }

  let data;
  try {
    data = fs.readFileSync(media.path);
  } catch {
    writeJson(res, 500, { error: 'Gagal membaca cache media' });
    return;
  }

  const headers = {
    'Content-Type': media.mimeType || 'application/octet-stream',
    'Content-Length': String(data.length),
    'X-Media-Size': String(size),
    'X-Content-Type-Options': 'nosniff',
    ...extraHeaders
  };
  if (media.fileName) {
    headers['X-File-Name'] = String(media.fileName).replace(/[\r\n]/g, '');
  }
  res.writeHead(200, headers);
  res.end(data);
}

export function createNexusServer({
  manager,
  store,
  authToken = '',
  wsLoader = () => import('ws')
}) {
  const server = http.createServer(async (req, res) => {
    const method = (req.method || 'GET').toUpperCase();
    const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    const pathname = url.pathname;

    try {
      // Public health endpoint (matches Go backend contract)
      if (method === 'GET' && pathname === '/health') {
        writeJson(res, 200, manager.getStatus());
        return;
      }

      // All /api/v1/* endpoints require constant-time Bearer token check when AUTH_TOKEN is set
      if (!isAuthorized(req, authToken)) {
        writeJson(res, 401, { error: 'Unauthorized' });
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/pair') {
        const body = await readJsonBody(req);
        const result = await manager.pair({
          phone: body.phone,
          companionProfile: body.companionProfile
        });
        writeJson(res, 200, result);
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/reconnect') {
        const result = await manager.reconnect();
        writeJson(res, 200, result);
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/disconnect') {
        const result = await manager.disconnect();
        writeJson(res, 200, result);
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/logout') {
        const result = await manager.logout();
        writeJson(res, 200, result);
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/react') {
        const body = await readJsonBody(req);
        if (!String(body.chatJid || '').trim()) {
          writeJson(res, 400, { error: 'chatJid required' });
          return;
        }
        const result = await manager.react({
          chatJid: body.chatJid,
          senderJid: body.senderJid,
          messageId: body.messageId,
          emoji: body.emoji,
          typing: typeof body.typing === 'boolean' ? body.typing : undefined
        });
        writeJson(res, 200, result);
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/send/text') {
        const body = await readJsonBody(req);
        if (!String(body.chatJid || '').trim()) {
          writeJson(res, 400, { error: 'chatJid and text required' });
          return;
        }
        const result = await manager.sendText({
          chatJid: body.chatJid,
          text: body.text,
          quotedId: body.quotedId
        });
        writeJson(res, 200, result);
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/send/sticker') {
        const body = await readJsonBody(req, STICKER_JSON_LIMIT);
        const webpBase64 = String(body.webpBase64 || '').trim();
        if (!webpBase64) {
          writeJson(res, 400, { error: 'Invalid webpBase64 payload' });
          return;
        }
        const target = String(body.chatJid || '').trim() || 'self';
        const result = await manager.sendSticker({
          chatJid: target === 'self' ? manager.selfJid : target,
          webpBase64,
          isAnimated: Boolean(body.isAnimated),
          quotedId: body.quotedId,
          audioBase64: String(body.audioBase64 || '').trim(),
          audioMimeType: body.audioMimeType,
          audioSeconds: body.audioSeconds,
          emoji: body.emoji
        });
        writeJson(res, 200, { ...result, target });
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/send/media') {
        const body = await readJsonBody(req, MEDIA_JSON_LIMIT);
        const base64 = String(body.base64 || '').trim();
        if (!base64) {
          writeJson(res, 400, { error: 'Invalid base64 payload' });
          return;
        }
        const target = String(body.chatJid || '').trim() || 'self';
        const result = await manager.sendMedia({
          chatJid: target === 'self' ? manager.selfJid : target,
          mimeType: body.mimeType,
          base64,
          caption: body.caption,
          fileName: body.fileName,
          quotedId: body.quotedId,
          isPtt: Boolean(body.isPtt)
        });
        writeJson(res, 200, { ...result, target });
        return;
      }

      if (method === 'GET' && pathname.startsWith('/api/v1/media/')) {
        const id = safeDecodeParam(pathname.slice('/api/v1/media/'.length));
        if (!isSafeMediaId(id)) {
          writeJson(res, 404, { error: 'Media tidak ditemukan atau ID tidak valid' });
          return;
        }
        const media = store.getCachedMediaById(id);
        if (!media) {
          writeJson(res, 404, { error: 'Media tidak ditemukan atau sudah kedaluwarsa' });
          return;
        }
        serveMediaFile(res, media);
        return;
      }

      if (method === 'GET' && pathname.startsWith('/api/v1/viewonce/media/')) {
        const messageId = safeDecodeParam(pathname.slice('/api/v1/viewonce/media/'.length));
        if (!messageId || messageId.includes('/') || messageId.includes('\\') || messageId.includes('..')) {
          writeJson(res, 404, { error: 'Media ViewOnce tidak valid' });
          return;
        }
        const media = store.getCachedMediaByMessageId(messageId);
        if (!media) {
          writeJson(res, 404, { error: 'Media ViewOnce belum ada di backend cache' });
          return;
        }
        serveMediaFile(res, media, { 'X-Media-Id': media.mediaId });
        return;
      }

      if (method === 'GET' && pathname === '/api/v1/viewonce/latest') {
        const latest = store.getLatestCachedViewOnce();
        if (!latest) {
          writeJson(res, 404, { error: 'Belum ada media tersimpan di backend cache' });
          return;
        }
        writeJson(res, 200, {
          ok: true,
          messageId: latest.messageId,
          mediaId: latest.mediaId,
          messageType: latest.messageType,
          mimeType: latest.mimeType,
          senderName: latest.senderName,
          sourceLabel: latest.sourceLabel,
          caption: latest.caption,
          sizeBytes: latest.sizeBytes,
          timestamp: latest.timestamp
        });
        return;
      }

      if (method === 'GET' && pathname === '/api/v1/peek/status') {
        writeJson(res, 200, store.getPeekStatus(manager.getConfig()));
        return;
      }

      if (method === 'GET' && pathname === '/api/v1/peek/messages') {
        const limitRaw = Number.parseInt(url.searchParams.get('limit') || '30', 10);
        const limit = Number.isFinite(limitRaw) && limitRaw > 0 && limitRaw <= 200 ? limitRaw : 30;
        const items = store.queryPeekMessages({
          id: url.searchParams.get('id') || '',
          from: url.searchParams.get('from') || '',
          q: url.searchParams.get('q') || '',
          chat: url.searchParams.get('chat') || '',
          type: url.searchParams.get('type') || '',
          limit
        });
        writeJson(res, 200, { ok: true, count: items.length, items });
        return;
      }

      if (method === 'GET' && pathname.startsWith('/api/v1/peek/revisions/')) {
        const messageId = safeDecodeParam(pathname.slice('/api/v1/peek/revisions/'.length)).trim();
        if (!messageId) {
          writeJson(res, 400, { error: 'messageId required' });
          return;
        }
        const revisions = store.getRevisionsForMessage(messageId);
        writeJson(res, 200, { ok: true, messageId, count: revisions.length, revisions });
        return;
      }

      if (method === 'GET' && pathname === '/api/v1/edits/recent') {
        const limitRaw = Number.parseInt(url.searchParams.get('limit') || '30', 10);
        const limit = Number.isFinite(limitRaw) && limitRaw > 0 && limitRaw <= 200 ? limitRaw : 30;
        const items = store.queryPeekMessages({ type: 'edited', limit });
        writeJson(res, 200, { ok: true, count: items.length, items });
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/group/action') {
        const body = await readJsonBody(req);
        const result = await manager.groupAction({
          action: body.action,
          groupJid: body.groupJid,
          targets: body.targets,
          value: body.value
        });
        writeJson(res, 200, result);
        return;
      }

      if (method === 'GET' && pathname === '/api/v1/config') {
        writeJson(res, 200, manager.getConfig());
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/config') {
        const body = await readJsonBody(req);
        const config = manager.updateConfig(body);
        writeJson(res, 200, { ok: true, config });
        return;
      }

      if (method === 'POST' && pathname === '/api/v1/downloader/fetch') {
        writeJson(res, 501, {
          error:
            'Direct media URL downloads run natively on Android. For social platform extraction, configure an authorized media provider binary on an external host.'
        });
        return;
      }

      writeJson(res, 404, { error: 'Not Found' });
    } catch (err) {
      const code = err?.statusCode || 502;
      writeJson(res, code, { error: err?.message || 'Internal server error' });
    }
  });

  let wss = null;

  async function attachWebSocket() {
    try {
      const wsMod = await wsLoader();
      const WebSocketServer = wsMod.WebSocketServer || wsMod.default?.WebSocketServer;
      if (!WebSocketServer) return null;

      wss = new WebSocketServer({ noServer: true });
      wss.on('connection', (socket) => {
        const unsubscribe = manager.subscribe((evt) => {
          if (socket.readyState === 1) {
            try {
              socket.send(JSON.stringify(evt));
            } catch {
              // ignore broken pipe
            }
          }
        });
        socket.on('close', unsubscribe);
        socket.on('error', unsubscribe);
      });

      server.on('upgrade', (req, socket, head) => {
        const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
        if (url.pathname !== '/api/v1/events') {
          socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
          socket.destroy();
          return;
        }
        if (!isAuthorized(req, authToken)) {
          socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
          socket.destroy();
          return;
        }
        wss.handleUpgrade(req, socket, head, (ws) => {
          wss.emit('connection', ws, req);
        });
      });
      return wss;
    } catch {
      // Optional dependency not installed during pure HTTP unit tests
      return null;
    }
  }

  return {
    server,
    attachWebSocket,
    close: () =>
      new Promise((resolve) => {
        if (wss) {
          try {
            wss.close();
          } catch {
            // ignore
          }
        }
        server.close(() => resolve());
      })
  };
}
