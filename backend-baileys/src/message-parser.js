const VO_WRAPPERS = [
  'viewOnceMessage',
  'viewOnceMessageV2',
  'viewOnceMessageV2Extension',
  'viewOnceMessageV3',
  'viewOnceMessageV3Extension'
];

const OTHER_WRAPPERS = [
  'deviceSentMessage',
  'ephemeralMessage',
  'editedMessage',
  'documentWithCaptionMessage',
  'associatedChildMessage',
  'audioStickerMessage'
];

export function unwrapMessage(root) {
  let cur = root?.message || root || null;
  let isVO = false;
  const seen = new Set();

  for (let i = 0; i < 10 && cur && typeof cur === 'object' && !seen.has(cur); i++) {
    seen.add(cur);
    let next = null;
    for (const key of VO_WRAPPERS) {
      if (cur[key]?.message && typeof cur[key].message === 'object') {
        isVO = true;
        next = cur[key].message;
        break;
      }
    }
    if (!next) {
      for (const key of OTHER_WRAPPERS) {
        if (cur[key]?.message && typeof cur[key].message === 'object') {
          next = cur[key].message;
          break;
        }
      }
    }
    if (!next) break;
    cur = next;
  }

  return { message: cur, isViewOnce: isVO };
}

export function extractContextInfo(input) {
  if (!input || typeof input !== 'object') return null;
  let cur = input.message || input;
  const seen = new Set();
  for (let depth = 0; depth < 6 && cur && typeof cur === 'object' && !seen.has(cur); depth++) {
    seen.add(cur);
    if (cur.contextInfo) return cur.contextInfo;
    const next =
      cur.extendedTextMessage ||
      cur.imageMessage ||
      cur.videoMessage ||
      cur.audioMessage ||
      cur.documentMessage ||
      cur.stickerMessage ||
      cur.ptvMessage ||
      VO_WRAPPERS.map((k) => cur[k]?.message).find(Boolean) ||
      OTHER_WRAPPERS.map((k) => cur[k]?.message).find(Boolean);
    if (!next || next === cur) break;
    cur = next;
  }
  return null;
}

export function hasViewOnceWrapper(input) {
  try {
    let m = input?.message || input;
    const seen = new Set();
    for (let d = 0; d < 8 && m && typeof m === 'object' && !seen.has(m); d++) {
      seen.add(m);
      if (VO_WRAPPERS.some((k) => m[k] !== undefined && m[k] !== null)) return true;
      if (m.ptvMessage && typeof m.ptvMessage === 'object') return true;
      for (const k of ['imageMessage', 'videoMessage', 'audioMessage', 'documentMessage', 'stickerMessage']) {
        if (m[k] && typeof m[k] === 'object' && m[k].viewOnce === true) return true;
      }
      const next = OTHER_WRAPPERS.map((k) => m[k]?.message).find((v) => v && typeof v === 'object');
      if (!next) return false;
      m = next;
    }
  } catch {
    // never throw on malformed payloads
  }
  return false;
}

export function formatPollCreationText(poll) {
  if (!poll || typeof poll !== 'object') return '';
  const inner = poll.message?.pollCreationMessage || poll;
  const name = String(inner.name || '').trim();
  const lines = [name ? `📊 Poll: ${name}` : '📊 Poll'];
  for (const opt of inner.options || []) {
    const optName = String(opt?.optionName || '').trim();
    if (optName) lines.push(`• ${optName}`);
  }
  return lines.join('\n');
}

function toSizeNumber(val) {
  if (typeof val === 'number' && Number.isFinite(val)) return val;
  if (typeof val === 'bigint') return Number(val);
  if (val && typeof val.toNumber === 'function') return val.toNumber();
  const n = Number(val);
  return Number.isFinite(n) ? n : 0;
}

function toBufferOrNull(val) {
  if (!val) return null;
  if (Buffer.isBuffer(val)) return val.length > 0 ? val : null;
  if (val instanceof Uint8Array) return val.byteLength > 0 ? Buffer.from(val) : null;
  if (typeof val === 'string' && val.trim()) {
    try {
      const b = Buffer.from(val.trim(), 'base64');
      return b.length > 0 ? b : null;
    } catch {
      return null;
    }
  }
  return null;
}

export function extractMessageDetails(msg) {
  const res = {
    msgType: 'TEXT',
    baileysMediaType: null,
    mediaNode: null,
    caption: '',
    mimeType: '',
    fileName: '',
    sizeBytes: 0,
    ctxInfo: null,
    text: '',
    mediaViewOnce: false,
    hasURL: false,
    hasDirectPath: false,
    hasMediaKey: false,
    jpegThumbnail: null,
    hasThumbnail: false
  };
  if (!msg || typeof msg !== 'object') return res;

  if (typeof msg.conversation === 'string' && msg.conversation) {
    res.text = msg.conversation;
  }
  if (msg.extendedTextMessage) {
    if (!res.text && msg.extendedTextMessage.text) {
      res.text = msg.extendedTextMessage.text;
    }
    res.ctxInfo = msg.extendedTextMessage.contextInfo || null;
  }

  const assignMedia = (node, msgType, baileysMediaType, defaultMime, hasCaption = true) => {
    res.msgType = msgType;
    res.baileysMediaType = baileysMediaType;
    res.mediaNode = node;
    res.caption = hasCaption ? String(node.caption || '') : '';
    res.mimeType = String(node.mimetype || defaultMime);
    res.fileName = String(node.fileName || '');
    res.sizeBytes = toSizeNumber(node.fileLength);
    res.ctxInfo = node.contextInfo || res.ctxInfo;
    res.mediaViewOnce = node.viewOnce === true;
    res.hasURL = Boolean(node.url);
    res.hasDirectPath = Boolean(node.directPath);
    res.hasMediaKey = Boolean(node.mediaKey && node.mediaKey.length > 0);
    const thumb = toBufferOrNull(node.jpegThumbnail);
    res.jpegThumbnail = thumb;
    res.hasThumbnail = Boolean(thumb && thumb.length > 0);
  };

  if (msg.imageMessage) {
    assignMedia(msg.imageMessage, 'IMAGE', 'image', 'image/jpeg', true);
  } else if (msg.videoMessage) {
    assignMedia(msg.videoMessage, 'VIDEO', 'video', 'video/mp4', true);
  } else if (msg.ptvMessage) {
    assignMedia(msg.ptvMessage, 'VIDEO', 'video', 'video/mp4', true);
    res.mediaViewOnce = true;
  } else if (msg.audioMessage) {
    assignMedia(msg.audioMessage, 'AUDIO', 'audio', 'audio/ogg; codecs=opus', false);
  } else if (msg.stickerMessage) {
    assignMedia(msg.stickerMessage, 'STICKER', 'sticker', 'image/webp', false);
  } else if (msg.audioStickerMessage?.message?.stickerMessage) {
    assignMedia(msg.audioStickerMessage.message.stickerMessage, 'STICKER', 'sticker', 'image/webp', false);
  } else if (msg.documentMessage) {
    assignMedia(msg.documentMessage, 'DOCUMENT', 'document', 'application/octet-stream', true);
  } else {
    const poll =
      msg.pollCreationMessage ||
      msg.pollCreationMessageV2 ||
      msg.pollCreationMessageV3 ||
      msg.pollCreationMessageV5 ||
      msg.pollCreationMessageV6?.message?.pollCreationMessage ||
      msg.pollCreationMessageV6;
    if (poll) {
      res.msgType = 'POLL';
      res.text = formatPollCreationText(poll);
      res.ctxInfo = poll.contextInfo || res.ctxInfo;
    }
  }

  return res;
}

export function isDownloadable(details) {
  return Boolean(details?.mediaNode && details?.baileysMediaType && (details.hasURL || details.hasDirectPath));
}

export function hasDecryptableMedia(details) {
  return Boolean(isDownloadable(details) && details.hasMediaKey);
}

export function isViewOnceStub(msg) {
  if (!msg || typeof msg !== 'object') return false;
  const params = msg.messageStubParameters;
  if (Array.isArray(params) && params.some((p) => String(p).includes('view_once_unavailable'))) {
    return true;
  }
  if (msg.key?.isViewOnce === true && !msg.message) return true;
  const { message, isViewOnce } = unwrapMessage(msg.message);
  if (isViewOnce || hasViewOnceWrapper(msg)) {
    if (!message) return true;
    const d = extractMessageDetails(message);
    if (!d.mediaNode || (!d.hasMediaKey && !d.hasURL && !d.hasDirectPath)) {
      return true;
    }
  }
  return false;
}

export function extractProtocolMessage(rawMsg) {
  if (!rawMsg || typeof rawMsg !== 'object') return null;
  if (rawMsg.protocolMessage) return rawMsg.protocolMessage;
  const { message } = unwrapMessage(rawMsg);
  if (message?.protocolMessage) return message.protocolMessage;
  if (rawMsg.editedMessage?.message?.protocolMessage) {
    return rawMsg.editedMessage.message.protocolMessage;
  }
  return null;
}

export function extractSecretEncryptedEdit(rawMsg) {
  const sem = rawMsg?.secretEncryptedMessage || null;
  if (!sem) return null;
  const t = sem.secretEncType;
  if (t === 2 || t === 'MESSAGE_EDIT') {
    return { kind: 'MESSAGE_EDIT', targetMessageKey: sem.targetMessageKey || null, sem };
  }
  if (t === 1 || t === 'EVENT_EDIT') {
    return { kind: 'EVENT_EDIT', targetMessageKey: sem.targetMessageKey || null, sem };
  }
  return null;
}

// ProtocolMessage.Type numeric values from WhatsApp protobuf schema
export const PROTOCOL_TYPE_REVOKE = 0;
export const PROTOCOL_TYPE_MESSAGE_EDIT = 14;

export function isRevokeProtocol(pm) {
  if (!pm) return false;
  return pm.type === PROTOCOL_TYPE_REVOKE || pm.type === 'REVOKE';
}

export function isEditProtocol(pm) {
  if (!pm) return false;
  return pm.type === PROTOCOL_TYPE_MESSAGE_EDIT || pm.type === 'MESSAGE_EDIT';
}

export function isBotReplyText(text = '') {
  const s = String(text || '').trim();
  const prefixes = [
    '[ANTI-DELETE]',
    '[ANTI-EDIT]',
    'ANTI EDIT DETECTED',
    '[PEEK]',
    '[PEEK QUOTED]',
    '[VIEWONCE]',
    '[PEEK VIEWONCE]',
    '[MODERATION]'
  ];
  return prefixes.some((p) => s.startsWith(p));
}
