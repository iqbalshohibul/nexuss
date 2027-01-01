import crypto from 'node:crypto';

/**
 * Extracts width and height from a WebP buffer (VP8X, VP8L, or VP8 chunk).
 * Falls back to 512x512 when the chunk header cannot be parsed.
 */
export function extractWebpDimensions(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 30) {
    return { width: 512, height: 512 };
  }
  if (buf.subarray(0, 4).toString('ascii') !== 'RIFF' || buf.subarray(8, 12).toString('ascii') !== 'WEBP') {
    return { width: 512, height: 512 };
  }

  let offset = 12;
  while (offset + 8 <= buf.length) {
    const fourCC = buf.subarray(offset, offset + 4).toString('ascii');
    const chunkSize = buf.readUInt32LE(offset + 4);
    const dataStart = offset + 8;
    const dataEnd = dataStart + chunkSize;
    if (dataEnd > buf.length) break;

    if (fourCC === 'VP8X' && chunkSize >= 10) {
      const w = 1 + (buf[dataStart + 4] | (buf[dataStart + 5] << 8) | (buf[dataStart + 6] << 16));
      const h = 1 + (buf[dataStart + 7] | (buf[dataStart + 8] << 8) | (buf[dataStart + 9] << 16));
      return { width: w || 512, height: h || 512 };
    }
    if (fourCC === 'VP8L' && chunkSize >= 5 && buf[dataStart] === 0x2f) {
      const b0 = buf[dataStart + 1];
      const b1 = buf[dataStart + 2];
      const b2 = buf[dataStart + 3];
      const b3 = buf[dataStart + 4];
      const w = 1 + (b0 | ((b1 & 0x3f) << 8));
      const h = 1 + (((b1 >> 6) | (b2 << 2) | ((b3 & 0x0f) << 10)));
      return { width: w || 512, height: h || 512 };
    }
    if (fourCC === 'VP8 ' && chunkSize >= 10) {
      if (buf[dataStart + 3] === 0x9d && buf[dataStart + 4] === 0x01 && buf[dataStart + 5] === 0x2a) {
        const w = buf.readUInt16LE(dataStart + 6) & 0x3fff;
        const h = buf.readUInt16LE(dataStart + 8) & 0x3fff;
        return { width: w || 512, height: h || 512 };
      }
    }

    offset = dataEnd + (chunkSize & 1);
  }
  return { width: 512, height: 512 };
}

export function sha256Base64(buf) {
  return crypto.createHash('sha256').update(buf).digest('base64');
}

function encodeVarint(val) {
  let n = BigInt(val);
  const bytes = [];
  do {
    let b = Number(n & 0x7fn);
    n >>= 7n;
    if (n > 0n) b |= 0x80;
    bytes.push(b);
  } while (n > 0n);
  return Buffer.from(bytes);
}

function encodeFieldTag(fieldNumber, wireType) {
  return encodeVarint((fieldNumber << 3) | wireType);
}

function encodeLengthDelimited(fieldNumber, payloadBuf) {
  return Buffer.concat([
    encodeFieldTag(fieldNumber, 2),
    encodeVarint(payloadBuf.length),
    payloadBuf
  ]);
}

function encodeVarintField(fieldNumber, val) {
  return Buffer.concat([encodeFieldTag(fieldNumber, 0), encodeVarint(val)]);
}

/**
 * Builds the WhatsApp Sound Sticker protobuf wire payload (matching Go SendSoundSticker):
 * Message field 134 -> field 1 -> field 26 -> StickerMessage (+ fields 24=0, 25=emoji, 26=AudioMessage).
 */
export function buildSoundStickerWirePayload({
  stickerMessageBytes,
  audioMessageBytes,
  emoji = '🔊'
}) {
  const cleanEmoji = String(emoji || '').trim() || '🔊';
  const stickerPayload = Buffer.concat([
    stickerMessageBytes,
    encodeVarintField(24, 0),
    encodeLengthDelimited(25, Buffer.from(cleanEmoji, 'utf8')),
    encodeLengthDelimited(26, audioMessageBytes)
  ]);
  const innerMsg = encodeLengthDelimited(26, stickerPayload);
  const futureProofWrap = encodeLengthDelimited(1, innerMsg);
  return encodeLengthDelimited(134, futureProofWrap);
}

/**
 * Attempts to send a single native WhatsApp Sound Sticker bubble via Baileys.
 * Strategy 1: If the installed Baileys protobuf schema includes `audioStickerMessage`,
 *             uploads media via `prepareWAMessageMedia` and relays as a native bubble.
 * Strategy 2: Falls back cleanly to sending the animated WebP sticker + companion
 *             Ogg/Opus audio message so audio is never silently lost.
 */
export async function sendSoundStickerWithBaileys({
  sock,
  baileysMod,
  target,
  stickerBuf,
  audioBuf,
  audioMimeType = 'audio/ogg; codecs=opus',
  audioSeconds = 1,
  isAnimated = true,
  emoji = '🔊',
  quotedOption = undefined
}) {
  const cleanEmoji = String(emoji || '').trim() || '🔊';
  const secs = Math.max(1, Math.min(120, Math.round(Number(audioSeconds) || 1)));
  const { width, height } = extractWebpDimensions(stickerBuf);
  const prepareMedia = baileysMod?.prepareWAMessageMedia;
  const proto = baileysMod?.proto || baileysMod?.default?.proto;
  const generateID = baileysMod?.generateMessageIDV2 || baileysMod?.generateMessageID;

  // Strategy 1: Native audioStickerMessage when supported by the installed Baileys protobuf build
  const hasAudioStickerField = Boolean(proto?.Message?.prototype && 'audioStickerMessage' in proto.Message.prototype) ||
    Boolean(proto?.Message?.AudioStickerMessage);

  if (
    hasAudioStickerField &&
    typeof prepareMedia === 'function' &&
    typeof sock?.waUploadToServer === 'function' &&
    typeof sock?.relayMessage === 'function'
  ) {
    try {
      const stkPrepared = await prepareMedia(
        { sticker: stickerBuf, isAnimated: Boolean(isAnimated) },
        { upload: sock.waUploadToServer }
      );
      const audPrepared = await prepareMedia(
        { audio: audioBuf, mimetype: audioMimeType || 'audio/ogg; codecs=opus', ptt: false },
        { upload: sock.waUploadToServer }
      );

      if (stkPrepared?.stickerMessage && audPrepared?.audioMessage) {
        const stickerNode = {
          ...stkPrepared.stickerMessage,
          width,
          height,
          isAnimated: Boolean(isAnimated),
          ...(quotedOption?.quoted?.key?.id
            ? { contextInfo: { stanzaId: quotedOption.quoted.key.id } }
            : {})
        };
        const audioNode = {
          ...audPrepared.audioMessage,
          mimetype: audioMimeType || 'audio/ogg; codecs=opus',
          seconds: secs,
          ptt: false
        };
        const message = {
          audioStickerMessage: {
            message: {
              stickerMessage: {
                ...stickerNode,
                audioMessage: audioNode,
                emoji: cleanEmoji
              }
            }
          }
        };
        const msgId = typeof generateID === 'function' ? generateID(sock.user?.id) : undefined;
        await sock.relayMessage(target, message, msgId ? { messageId: msgId } : {});
        return {
          ok: true,
          target,
          bytes: stickerBuf.length,
          audioBytes: audioBuf.length,
          soundSticker: true,
          soundStickerMode: 'native_audio_sticker'
        };
      }
    } catch {
      // Fall through cleanly to paired sticker + Ogg/Opus audio delivery
    }
  }

  // Strategy 2: Reliable fallback — send animated WebP sticker + paired Ogg/Opus audio
  await sock.sendMessage(target, { sticker: stickerBuf }, quotedOption);
  await sock.sendMessage(
    target,
    {
      audio: audioBuf,
      mimetype: audioMimeType || 'audio/ogg; codecs=opus',
      ptt: true,
      seconds: secs
    },
    quotedOption
  );
  return {
    ok: true,
    target,
    bytes: stickerBuf.length,
    audioBytes: audioBuf.length,
    soundSticker: true,
    soundStickerMode: 'paired_audio_fallback'
  };
}
