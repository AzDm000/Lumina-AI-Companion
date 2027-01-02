import fs from 'node:fs';
import path from 'node:path';
import { CONFIG } from './config.js';

const DEFAULT_TACTICS = [
  {
    id: 'fair_survival_unstuck',
    trigger: '被困深坑/寻路受阻无法通过',
    steps: '优先换路线、用合适工具破坏天然障碍方块（绝不拆玩家建筑或领地）、或在脚下保守垫高脱困；若仍过不去就坦诚告诉玩家请求接应',
    source: 'builtin_community'
  }
];

const PURGED_SCRIPTED_TACTIC_IDS = new Set([
  'stuck_creative_escape',
  'iron_golem_pillar',
  'creeper_kite'
]);

const MAX_PLAYERS = 200;

function readJson(file, fallback) {
  try {
    if (fs.existsSync(file)) {
      return JSON.parse(fs.readFileSync(file, 'utf8'));
    }
  } catch (e) {
    console.error(`[Memory] Failed reading ${file}:`, e.message);
    try {
      const backup = `${file}.corrupt.${Date.now()}`;
      fs.renameSync(file, backup);
      console.warn(`[Memory] Preserved corrupt file as ${backup}`);
    } catch (_) {}
  }
  return fallback;
}

function writeJson(file, data) {
  const dir = path.dirname(file);
  fs.mkdirSync(dir, { recursive: true });
  const payload = JSON.stringify(data, null, 2);
  const tmpFile = `${file}.${process.pid}.${Date.now()}.${Math.random().toString(16).slice(2, 8)}.tmp`;
  try {
    fs.writeFileSync(tmpFile, payload, 'utf8');
    fs.renameSync(tmpFile, file);
  } catch (e) {
    try {
      if (fs.existsSync(tmpFile)) fs.unlinkSync(tmpFile);
    } catch (_) {}
    throw e;
  }
}

export class MemoryStore {
  constructor() {
    this.playersFile = path.join(CONFIG.dataDir, 'players.json');
    this.tacticsFile = path.join(CONFIG.dataDir, 'tactics.json');
    this.notesFile = path.join(CONFIG.dataDir, 'notes.json');

    this.players = readJson(this.playersFile, {});
    const loadedTactics = readJson(this.tacticsFile, DEFAULT_TACTICS);
    this.tactics = Array.isArray(loadedTactics)
      ? loadedTactics.filter(t => t && !PURGED_SCRIPTED_TACTIC_IDS.has(t.id))
      : [...DEFAULT_TACTICS];
    if (!this.tactics.some(t => t.id === 'fair_survival_unstuck')) {
      this.tactics.push(DEFAULT_TACTICS[0]);
    }
    this.notes = readJson(this.notesFile, []);
    this.recentChat = []; // Rolling short-term buffer (players + Deepseek's own speech/actions)
  }

  recordChat(sender, text, isAdmin) {
    this.recentChat.push({
      ts: Date.now(),
      sender,
      isAdmin,
      text: text.slice(0, 200)
    });
    if (this.recentChat.length > 22) {
      this.recentChat.shift();
    }
  }

  recordSelf(text) {
    if (!text) return;
    this.recentChat.push({
      ts: Date.now(),
      sender: 'Deepseek(自己)',
      isAdmin: false,
      text: text.slice(0, 200)
    });
    if (this.recentChat.length > 22) {
      this.recentChat.shift();
    }
  }

  recordSystem(text) {
    if (!text) return;
    this.recentChat.push({
      ts: Date.now(),
      sender: '系统边界',
      isAdmin: false,
      text: text.slice(0, 220)
    });
    if (this.recentChat.length > 22) {
      this.recentChat.shift();
    }
  }

  /**
   * Fuses a newly observed opponent habit vector into the long-term player record.
   * EMA alpha = 0.35; returns the merged habits object (or null if nothing usable).
   */
  updateOpponentHabits(playerName, observed) {
    if (!playerName || !observed) return null;
    const now = Date.now();
    const rec = this.players[playerName] || { affinity: 0, notes: [], updatedAt: 0 };
    if (!Array.isArray(rec.notes)) rec.notes = [];
    if (rec.affinity == null) rec.affinity = 0;
    const prev = rec.habits || {
      shieldRate: 0.0,
      rangedRate: 0.0,
      axeSwapFreq: 0.0,
      strafeLeftBias: 0.5,
      matches: 0
    };
    const alpha = 0.35;
    const blend = (oldVal, newVal, fallback) => {
      const n = Number(newVal);
      if (!Number.isFinite(n)) return oldVal;
      const clamped = Math.max(0, Math.min(1, n));
      const base = Number.isFinite(Number(oldVal)) ? Number(oldVal) : fallback;
      return base * (1 - alpha) + clamped * alpha;
    };
    const merged = {
      shieldRate: blend(prev.shieldRate, observed.shieldRate, 0.0),
      rangedRate: blend(prev.rangedRate, observed.rangedRate, 0.0),
      axeSwapFreq: blend(prev.axeSwapFreq, observed.axeSwapFreq, 0.0),
      strafeLeftBias: blend(prev.strafeLeftBias, observed.strafeLeftBias, 0.5),
      matches: Math.min(10000, Number(prev.matches || 0) + 1)
    };
    const rounded = {
      shieldRate: Math.round(merged.shieldRate * 1000) / 1000,
      rangedRate: Math.round(merged.rangedRate * 1000) / 1000,
      axeSwapFreq: Math.round(merged.axeSwapFreq * 1000) / 1000,
      strafeLeftBias: Math.round(merged.strafeLeftBias * 1000) / 1000,
      matches: merged.matches
    };
    rec.habits = rounded;
    rec.updatedAt = now;
    this.players[playerName] = rec;
    this._prunePlayers();
    writeJson(this.playersFile, this.players);
    return rounded;
  }

  _prunePlayers() {
    const entries = Object.entries(this.players);
    if (entries.length <= MAX_PLAYERS) return;
    entries.sort((a, b) => {
      const ra = a[1] || {};
      const rb = b[1] || {};
      const scoreA = (Math.abs(Number(ra.affinity || 0)) > 0 ? 2 : 0) + (ra.pvp ? 2 : 0) + (Array.isArray(ra.notes) && ra.notes.length > 0 ? 1 : 0);
      const scoreB = (Math.abs(Number(rb.affinity || 0)) > 0 ? 2 : 0) + (rb.pvp ? 2 : 0) + (Array.isArray(rb.notes) && rb.notes.length > 0 ? 1 : 0);
      if (scoreA !== scoreB) return scoreA - scoreB;
      return Number(ra.updatedAt || 0) - Number(rb.updatedAt || 0);
    });
    const excess = entries.length - MAX_PLAYERS;
    for (let i = 0; i < excess; i++) {
      delete this.players[entries[i][0]];
    }
  }

  getOpponentHabits(playerName) {
    return this.players[playerName]?.habits || null;
  }

  getAffinity(playerName) {
    return Number(this.players[playerName]?.affinity || 0);
  }

  updateCombatHistoryMod(playerName, botWon) {
    if (!playerName) return 1.0;
    const now = Date.now();
    const rec = this.players[playerName] || { affinity: 0, notes: [], historyMod: 1.0, updatedAt: 0 };
    if (!rec.pvp) {
      rec.pvp = {
        sessionBotWins: 0,
        sessionPlayerWins: 0,
        lastMatchMs: 0,
        totalBotWins: 0,
        totalPlayerWins: 0,
        recentWindow: [] // Invisible 20-match rolling window for combat power estimation!
      };
    }
    // Reset current session score if > 20 minutes since last duel
    if (rec.pvp.lastMatchMs > 0 && (now - rec.pvp.lastMatchMs) > 20 * 60 * 1000) {
      rec.pvp.sessionBotWins = 0;
      rec.pvp.sessionPlayerWins = 0;
    }
    if (botWon) {
      rec.pvp.sessionBotWins++;
      rec.pvp.totalBotWins++;
    } else {
      rec.pvp.sessionPlayerWins++;
      rec.pvp.totalPlayerWins++;
    }
    rec.pvp.lastMatchMs = now;
    rec.pvp.recentWindow.push(Boolean(botWon));
    if (rec.pvp.recentWindow.length > 20) rec.pvp.recentWindow.shift();

    // Compute smooth historyMod from invisible 20-match rolling winrate (higher when player beats us more)
    const wins = rec.pvp.recentWindow.filter(Boolean).length;
    const winRate = wins / rec.pvp.recentWindow.length;
    rec.historyMod = Math.round(Math.max(0.70, Math.min(1.75, 0.75 + 0.90 * (1.0 - winRate))) * 100) / 100;
    rec.updatedAt = now;
    this.players[playerName] = rec;
    this._prunePlayers();
    writeJson(this.playersFile, this.players);
    return rec.historyMod;
  }

  getPvpScoreSummary(playerName) {
    const rec = this.players[playerName];
    if (!rec || !rec.pvp) return null;
    const p = rec.pvp;
    const freshSession = (Date.now() - (p.lastMatchMs || 0)) <= 20 * 60 * 1000;
    const sBot = freshSession ? (p.sessionBotWins || 0) : 0;
    const sPlr = freshSession ? (p.sessionPlayerWins || 0) : 0;
    return `本轮当前 自己${sBot} : ${playerName}${sPlr}（历史总比分 自己${p.totalBotWins || 0} : ${playerName}${p.totalPlayerWins || 0}）`;
  }

  adjustAffinity(playerName, delta, note) {
    if (!playerName) return;
    const rec = this.players[playerName] || { affinity: 0, notes: [], updatedAt: 0 };
    rec.affinity = Math.max(-100, Math.min(100, rec.affinity + delta));
    if (note) {
      rec.notes.push(note.slice(0, 80));
      if (rec.notes.length > 6) rec.notes.shift();
    }
    rec.updatedAt = Date.now();
    this.players[playerName] = rec;
    this._prunePlayers();
    writeJson(this.playersFile, this.players);
  }

  learnTactic(id, trigger, steps, source = 'learned') {
    const cleanId = (id || `tactic_${Date.now()}`).replace(/[^a-zA-Z0-9_-]/g, '_');
    const existing = this.tactics.findIndex(t => t.id === cleanId);
    const entry = { id: cleanId, trigger, steps, source, updatedAt: Date.now() };
    if (existing >= 0) {
      this.tactics[existing] = entry;
    } else {
      this.tactics.push(entry);
      while (this.tactics.length > 40) {
        const dropIdx = this.tactics.findIndex(t => t && t.id !== 'fair_survival_unstuck');
        if (dropIdx >= 0) this.tactics.splice(dropIdx, 1);
        else break;
      }
    }
    writeJson(this.tacticsFile, this.tactics);
    return entry;
  }

  addNote(text) {
    if (!text) return;
    this.notes.push({ ts: Date.now(), text: text.slice(0, 140) });
    if (this.notes.length > 30) this.notes.shift();
    writeJson(this.notesFile, this.notes);
  }

  formatRecentChatWithTimeMarkers(limit = 12) {
    const slice = this.recentChat.slice(-limit);
    const lines = [];
    let prevTs = 0;
    for (const c of slice) {
      if (prevTs > 0 && c.ts) {
        const gapMs = c.ts - prevTs;
        if (gapMs >= 60 * 60 * 1000) {
          lines.push(`[间隔 ${Math.round(gapMs / 3600000)} 小时]`);
        } else if (gapMs >= 10 * 60 * 1000) {
          lines.push(`[间隔 ${Math.round(gapMs / 60000)} 分钟]`);
        }
      }
      prevTs = c.ts || prevTs;
      const roleTag = c.isAdmin ? 'ADMIN' : c.sender === 'Deepseek(自己)' ? 'SELF' : 'PLAYER';
      lines.push(`[${roleTag}] ${c.sender}: ${c.text}`);
    }
    return lines.join('\n');
  }

  formatPromptContext(focusPlayers = []) {
    const parts = [];
    if (this.tactics.length > 0) {
      parts.push('【已记住的实战技巧/战术库】\n' +
        this.tactics.map(t => `- [${t.id}] 场景: ${t.trigger} => 做法: ${t.steps}`).join('\n'));
    }
    const relLines = [];
    for (const name of new Set(focusPlayers)) {
      const p = this.players[name];
      if (p) {
        const pvpStr = this.getPvpScoreSummary(name);
        const h = p.habits;
        const habitStr = h && h.matches > 0
          ? ` | 习惯: shield=${Number(h.shieldRate).toFixed(2)},ranged=${Number(h.rangedRate).toFixed(2)},axe=${Number(h.axeSwapFreq).toFixed(2)},strafeL=${Number(h.strafeLeftBias).toFixed(2)}`
          : '';
        relLines.push(`- ${name}: 好感=${p.affinity}${pvpStr ? ` | 友好PVP比分: ${pvpStr}` : ''}${habitStr}${p.notes.length ? ` (${p.notes.slice(-3).join('; ')})` : ''}`);
      }
    }
    if (relLines.length > 0) {
      parts.push('【玩家印象】\n' + relLines.join('\n'));
    }
    if (this.notes.length > 0) {
      parts.push('【记忆备忘】\n' + this.notes.slice(-6).map(n => `- ${n.text}`).join('\n'));
    }
    return parts.join('\n\n');
  }
}
