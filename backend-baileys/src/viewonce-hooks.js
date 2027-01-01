// Standard linked-device ViewOnce fan-out stub listener & placeholder resend (PDO) helper.
// Does NOT modify device/companion identity — uses only official Baileys events and APIs.

export const VIEW_ONCE_STUB_TEXT = 'view_once_unavailable';

function hasViewOnceMarker(node) {
  const str = (v) => String(v ?? '');
  if (str(node?.attrs?.type).includes('view_once')) return true;
  const children = Array.isArray(node?.content) ? node.content : [];
  return children.some(
    (c) => str(c?.tag).includes('view_once') || str(c?.attrs?.type).includes('view_once')
  );
}

/**
 * Listens on Baileys raw websocket events for view_once fan-out stanzas that stock
 * decoding drops. If nothing was upserted for that ID after delayMs, emits an honest
 * stub message so NEXUS can display "view_once_unavailable" instead of losing the event.
 */
export function attachViewOnceFanoutHook(
  sock,
  { alreadySeen = () => false, log = () => {}, delayMs = 1500 } = {}
) {
  const emitted = new Set();
  const handle = (node) => {
    try {
      if (!node?.attrs || !hasViewOnceMarker(node)) return;
      const id = node.attrs.id || node.attrs.message_id || `VO${Date.now().toString(36)}`;
      if (emitted.has(id)) return;
      emitted.add(id);
      if (emitted.size > 500) emitted.delete(emitted.values().next().value);
      const from = node.attrs.from || node.attrs.chat || node.attrs.participant;
      if (!from) return;

      const timer = setTimeout(() => {
        try {
          if (alreadySeen(id)) return;
          const stub = {
            key: {
              remoteJid: from,
              id,
              fromMe: false,
              participant: node.attrs.participant || undefined,
              isViewOnce: true
            },
            messageTimestamp: Number(node.attrs.t) || Math.floor(Date.now() / 1000),
            messageStubType: 0,
            messageStubParameters: [VIEW_ONCE_STUB_TEXT],
            pushName: node.attrs.notify || undefined
          };
          sock.ev.emit('messages.upsert', { messages: [stub], type: 'notify' });
          log(`view-once fan-out stub emitted for ${id}`);
        } catch (err) {
          log(`stub emit failed: ${err?.message || err}`);
        }
      }, delayMs);
      timer.unref?.();
    } catch {
      // never crash the socket on malformed stanza
    }
  };

  for (const ev of ['CB:notification', 'CB:ib', 'CB:message']) {
    try {
      sock.ws?.on?.(ev, handle);
    } catch {
      // ignore unsupported ws implementation
    }
  }
}

/**
 * Requests a standard WhatsApp placeholder resend (PDO type 4) from the primary phone.
 * One request per message ID; never throws. Works only while the primary phone is online
 * and the view-once has not been opened yet.
 */
export function createViewOnceResendRequester() {
  const asked = new Set();

  return async function requestViewOnceResend(sock, key, log = () => {}) {
    try {
      const id = key?.id;
      if (!sock || !id || !key?.remoteJid || asked.has(id)) return false;
      asked.add(id);
      if (asked.size > 500) asked.delete(asked.values().next().value);

      const cleanKey = {
        remoteJid: key.remoteJid,
        id,
        fromMe: false,
        ...(key.participant ? { participant: key.participant } : {})
      };

      if (typeof sock.requestPlaceholderResend === 'function') {
        await sock.requestPlaceholderResend(cleanKey);
        log(`placeholder resend requested for ${id} (requestPlaceholderResend)`);
        return true;
      }
      if (typeof sock.sendPeerDataOperationMessage === 'function') {
        await sock.sendPeerDataOperationMessage({
          peerDataOperationRequestType: 4, // PLACEHOLDER_MESSAGE_RESEND
          placeholderMessageResendRequest: [{ messageKey: cleanKey }]
        });
        log(`placeholder resend requested for ${id} (peerDataOperation)`);
        return true;
      }
      log('Baileys build has no placeholder-resend API');
      return false;
    } catch (err) {
      log(`resend failed: ${err?.message || err}`);
      return false;
    }
  };
}
