import path from 'node:path';
import { NexusCacheStore } from './store.js';
import { BaileysManager } from './wa-manager.js';
import { createNexusServer } from './server.js';

function parseBindAddress() {
  const bind = String(process.env.NEXUS_BIND_ADDR || '').trim();
  if (bind && bind.includes(':')) {
    const lastColon = bind.lastIndexOf(':');
    const host = bind.slice(0, lastColon) || '127.0.0.1';
    const port = Number.parseInt(bind.slice(lastColon + 1), 10) || 8765;
    return { host, port };
  }
  return {
    host: process.env.HOST || '127.0.0.1',
    port: Number.parseInt(process.env.PORT || '8765', 10) || 8765
  };
}

async function main() {
  const { host, port } = parseBindAddress();
  const dataDir = path.resolve(process.env.DATA_DIR || './data');
  const dbPath = path.resolve(process.env.DB_PATH || path.join(dataDir, 'nexus_baileys.db'));
  const authDir = path.resolve(process.env.AUTH_DIR || path.join(dataDir, 'auth'));
  const tempDir = path.resolve(process.env.TEMP_DIR || path.join(dataDir, 'tmp'));
  const cacheDir = path.resolve(process.env.CACHE_DIR || path.join(tempDir, 'cache'));
  const authToken = String(process.env.AUTH_TOKEN || '').trim();

  if (!authToken) {
    console.warn('[NEXUS-Baileys] PERINGATAN: AUTH_TOKEN kosong. Disarankan set AUTH_TOKEN sebelum expose di jaringan.');
  }

  const store = new NexusCacheStore(dbPath, cacheDir);
  const manager = new BaileysManager({
    store,
    authDir,
    tempDir,
    cacheDir
  });

  const api = createNexusServer({
    manager,
    store,
    authToken
  });

  await api.attachWebSocket();
  await new Promise((resolve) => api.server.listen(port, host, resolve));
  console.log(`[NEXUS-Baileys] Server aktif di http://${host}:${port}`);

  await manager.init();

  let closing = false;
  const shutdown = async (signal) => {
    if (closing) return;
    closing = true;
    console.log(`[NEXUS-Baileys] Menerima ${signal}, menutup layanan...`);
    await manager.shutdown().catch(() => {});
    await api.close().catch(() => {});
    store.close();
    process.exit(0);
  };

  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));
}

main().catch((err) => {
  console.error('[NEXUS-Baileys] Fatal error:', err);
  process.exit(1);
});
