import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const ROOT_DIR = path.resolve(__dirname, '..');

function loadEnvFile() {
  const envPath = path.join(ROOT_DIR, '.env');
  if (!fs.existsSync(envPath)) return;
  const lines = fs.readFileSync(envPath, 'utf8').split(/\r?\n/);
  for (const raw of lines) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    const idx = line.indexOf('=');
    if (idx <= 0) continue;
    const key = line.slice(0, idx).trim();
    let val = line.slice(idx + 1).trim();
    if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
      val = val.slice(1, -1);
    }
    if (!(key in process.env)) {
      process.env[key] = val;
    }
  }
}

loadEnvFile();

export const CONFIG = {
  apiKey: process.env.DEEPSEEK_API_KEY || '',
  baseUrl: (process.env.DEEPSEEK_BASE_URL || 'https://api.deepseek.com').replace(/\/+$/, ''),
  model: process.env.DEEPSEEK_MODEL || 'deepseek-flash',
  apiTimeoutMs: Number(process.env.DEEPSEEK_TIMEOUT_MS || 18000),
  bridgeHost: process.env.BRIDGE_HOST || '127.0.0.1',
  bridgePort: Number(process.env.BRIDGE_PORT || 25590),
  bridgeToken: process.env.BRIDGE_TOKEN || 'lumina-deepseek-local-bridge',
  botName: process.env.BOT_NAME || 'Deepseek',
  botAliases: (process.env.BOT_ALIASES || 'deepseek,大肥鱼,肥鱼,小鱼')
    .split(',')
    .map(s => s.trim().toLowerCase())
    .filter(Boolean),
  hourlyTokenLimit: Number(process.env.HOURLY_TOKEN_LIMIT || 120000),
  dailyTokenLimit: Number(process.env.DAILY_TOKEN_LIMIT || 800000),
  ambientFlushMs: Number(process.env.AMBIENT_FLUSH_SEC || 25) * 1000,
  ambientBatchSize: Number(process.env.AMBIENT_BATCH_SIZE || 6),
  playerCooldownMs: Number(process.env.PLAYER_COOLDOWN_MS || 4000),
  dataDir: path.join(ROOT_DIR, 'data')
};
