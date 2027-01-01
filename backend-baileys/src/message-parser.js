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
  'associatedChildMessage'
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

export function formatPollCreationText(poll) {
  if (!poll || typeof poll !== 'object') return '';
  const name = String(poll.name || '').trim();
  const lines = [name ? `📊 Poll: ${name}` : '📊 Poll'];
  for (const opt of poll.options || []) {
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
    hasMediaKey: false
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
  } else if (msg.documentMessage) {
    assignMedia(msg.documentMessage, 'DOCUMENT', 'document', 'application/octet-stream', true);
  } else {
    const poll = msg.pollCreationMessage || msg.pollCreationMessageV2 || msg.pollCreationMessageV3;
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

export function isViewOnceStub(msg) {
  if (!msg || typeof msg !== 'object') return false;
  const params = msg.messageStubParameters;
  if (Array.isArray(params) && params.some((p) => String(p).includes('view_once_unavailable'))) {
    return true;
  }
  if (msg.key?.isViewOnce === true && !msg.message) return true;
  const { message, isViewOnce } = unwrapMessage(msg.message);
  if (isViewOnce) {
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
