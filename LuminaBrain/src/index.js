import { CONFIG } from './config.js';
import { BridgeClient } from './bridge.js';
import { MemoryStore } from './memory.js';
import { TokenBudget } from './budget.js';
import { SYSTEM_PROMPT, callDeepSeekFlash, syncDirectiveSchema } from './deepseek.js';

const bridge = new BridgeClient();
const memory = new MemoryStore();
const budget = new TokenBudget();

let botOnline = false;
let botEpoch = 1; // Incremented on death/sleep to discard stale in-flight LLM outputs
let latestState = null;
let lastStateTs = 0;
let lastTacticalShiftMs = 0;
const TACTICAL_SHIFT_COOLDOWN_MS = 6000;
let processingQueue = false;
let ambientQueue = [];
let ambientTimer = null;
let lastFailureFeedbackMs = 0;
let lastDamageLlmMs = 0;
let pendingDeathFeedback = null; // Stores death cause so she gives natural feedback right after respawning!
// EventInbox 30s dedupKey map (prevents repeated mob/hazard/stuck events from spamming LLM)
const eventDedupMap = new Map();
const REFLEX_DEDUP_MS = 30_000;
// StateFingerprintGate: stops consecutive identical read-only turns from spin-burning tokens
let lastReadonlyFingerprint = null;
let identicalReadonlyStreak = 0;
const READONLY_TOOLS = new Set(['find_blocks', 'scan_surface']);
// Tracks active conversation partner -> timestampMs so follow-up replies aren't delayed 25s in ambient queue
const activeConvoPlayers = new Map();
const ACTIVE_CONVO_WINDOW_MS = 45_000;

// Active user-delegated multi-step instruction latch (enables event-driven self-wakeup follow-ups at 0 idle token bloat!)
let activeDelegation = null; // { requester, instruction, isAdmin, expiresAtMs, followUps, maxFollowUps }
let queuedInteractionSummaries = []; // Buffers mid-queue container open summaries until task_queue_done!
const DELEGATION_ACTION_TOOLS = new Set([
  'goto', 'follow', 'break_block', 'place_block', 'interact_block',
  'find_blocks', 'scan_surface', 'use_item', 'drop_item', 'pillar_up'
]);
const DELEGATION_CALLBACK_EVENTS = new Set([
  'arrived', 'task_queue_done', 'block_broken', 'block_break_failed',
  'block_placed', 'block_place_failed', 'block_interacted', 'block_interact_failed', 'pillar_done', 'pillar_failed'
]);

function clampNum(v, lo, hi, fallback) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.max(lo, Math.min(hi, n)) : fallback;
}

const VALID_POSTURES = new Set(['AUTO', 'PRESS', 'KITE', 'BREAKOUT', 'FEINT', 'HOLD']);

function clampTacticalIntent(raw = {}) {
  const out = {};
  if (raw.posture && VALID_POSTURES.has(String(raw.posture).toUpperCase())) {
    out.posture = String(raw.posture).toUpperCase();
  }
  if (raw.riskTolerance != null) out.riskTolerance = clampNum(raw.riskTolerance, 0.2, 0.95, 0.55);
  if (raw.gambleTollDiscount != null) out.gambleTollDiscount = clampNum(raw.gambleTollDiscount, 0.3, 1.0, 1.0);
  if (raw.anchorDx != null) out.anchorDx = clampNum(raw.anchorDx, -12, 12, 0);
  if (raw.anchorDz != null) out.anchorDz = clampNum(raw.anchorDz, -12, 12, 0);
  if (raw.anchorWeight != null) out.anchorWeight = clampNum(raw.anchorWeight, 0, 1.5, 0);
  if (raw.aggression != null) out.aggression = clampNum(raw.aggression, 0, 1, 0.5);
  if (raw.spacingBias != null) out.spacingBias = clampNum(raw.spacingBias, -2, 4, 0);
  if (raw.coverBias != null) out.coverBias = clampNum(raw.coverBias, 0, 1, 0);
  if (raw.ttlMs != null) out.ttlMs = Math.round(clampNum(raw.ttlMs, 1500, 5500, 4000));
  return out;
}

function shouldDedupeEvent(dedupKey, windowMs = REFLEX_DEDUP_MS) {
  if (!dedupKey) return false;
  const now = Date.now();
  const prev = eventDedupMap.get(dedupKey) || 0;
  if (now - prev < windowMs) return true;
  eventDedupMap.set(dedupKey, now);
  if (eventDedupMap.size > 64) {
    for (const [k, ts] of eventDedupMap) {
      if (now - ts > 120_000) eventDedupMap.delete(k);
    }
  }
  return false;
}

function parseHabitsString(compact) {
  if (!compact || typeof compact !== 'string') return null;
  const out = {};
  for (const part of compact.split(',')) {
    const idx = part.indexOf('=');
    if (idx <= 0) continue;
    const key = part.slice(0, idx).trim();
    const value = Number(part.slice(idx + 1).trim());
    if (!Number.isFinite(value)) continue;
    if (key === 'shield') out.shieldRate = value;
    else if (key === 'ranged') out.rangedRate = value;
    else if (key === 'axe') out.axeSwapFreq = value;
    else if (key === 'strafeL') out.strafeLeftBias = value;
  }
  return Object.keys(out).length > 0 ? out : null;
}

function findHabitsInState(state, playerName) {
  if (!state || !Array.isArray(state.nearby) || !playerName) return null;
  const wanted = String(playerName).toLowerCase();
  const entity = state.nearby.find(e => e && e.name && String(e.name).toLowerCase() === wanted && e.habits);
  return entity ? parseHabitsString(entity.habits) : null;
}

/**
 * Reads the persisted cross-match profile and pushes it to Java's TacticalBlackboard.
 * When persistObserved=true (kill/death settlement only), it also fuses latestState.nearby habits
 * into the EMA. Attack/update_policy only read the existing vector, so starting a new duel does not
 * count the previous match's observed habits a second time.
 */
function sendPlayerProfile(playerName, { historyMod = null, affinity = null, state = latestState, persistObserved = false } = {}) {
  if (!playerName) return;
  const payload = { playerName };
  if (historyMod != null) payload.playerHistoryMod = historyMod;
  const aff = affinity != null ? affinity : memory.getAffinity(playerName);
  payload.playerAffinity = aff;
  let habits = memory.getOpponentHabits(playerName);
  if (persistObserved) {
    const observed = findHabitsInState(state, playerName);
    if (observed) habits = memory.updateOpponentHabits(playerName, observed) || habits;
  }
  if (habits) payload.opponentHabits = habits;
  if (Object.keys(payload).length > 1) {
    bridge.sendCommand('update_blackboard', payload);
  }
}

function pushAllKnownHabits() {
  for (const [name, rec] of Object.entries(memory.players || {})) {
    if (!rec) continue;
    const payload = { playerName: name, playerAffinity: Number(rec.affinity || 0) };
    if (rec.habits) payload.opponentHabits = rec.habits;
    if (rec.historyMod != null) payload.playerHistoryMod = rec.historyMod;
    bridge.sendCommand('update_blackboard', payload);
  }
}

function applyState(st) {
  if (!st || st.type !== 'state') return false;
  if (latestState?.dimension && st.dimension && latestState.dimension !== st.dimension) {
    botEpoch++;
    console.log(`[Lifecycle] Dimension changed ${latestState.dimension} -> ${st.dimension}, epoch -> ${botEpoch}`);
  }
  latestState = st;
  lastStateTs = Date.now();
  return true;
}

async function refreshState(maxWaitMs = 1200) {
  const fresh = await bridge.request('get_state', {}, maxWaitMs);
  if (fresh && fresh.type === 'state') {
    applyState(fresh);
    return fresh;
  }
  return null;
}

function computeStateFingerprint(st) {
  if (!st || !st.online) return 'offline';
  const invKeys = Object.entries(st.inventory || {}).sort().map(([k, v]) => `${k}:${v}`).join(',');
  return `${st.dimension}|${st.x},${st.y},${st.z}|${st.hp}|${st.food}|${st.goal}|${invKeys}`;
}

// PIANO Zero-Drop Priority Queues: P0 (Player/Admin Chat) > P1 (Significant Events) > P2 (Ambient)
const p0Queue = [];
const p1Queue = [];
const p2Queue = [];

function isDirectMention(text) {
  const lower = String(text || '').toLowerCase();
  if (lower.includes('@')) return true;
  if (CONFIG.botName && lower.includes(CONFIG.botName.toLowerCase())) return true;
  for (const alias of CONFIG.botAliases || []) {
    if (alias && lower.includes(alias)) return true;
  }
  return false;
}

function summarizeState(st, { combatSlim = false } = {}) {
  if (!st || !st.online) return '当前状态: 离线/休眠';
  const nearbyStr = (st.nearby || [])
    .slice(0, 8)
    .map(e => {
      const tags = [e.type];
      if (e.isAdmin) tags.push('ADMIN');
      else if (e.isPlayer) tags.push('PLAYER');
      if (e.nametagThroughWall) {
        tags.push('隔墙名牌');
        return `${e.name}(${tags.join(',')}, 方向:${e.sector || '未知'})`;
      }
      if (e.rideable) tags.push('可骑乘');
      if (e.mainHand) tags.push(`手持:${e.mainHand}`);
      if (e.usingItem) tags.push(`正在用:${e.usingItem}`);
      if (e.crouching) tags.push('潜行');
      if (e.swinging) tags.push('挥手');
      if (e.riding) tags.push(`乘:${e.riding}`);
      if (e.lookingAtMe) tags.push('看着我');
      if (e.imminentExplosion) tags.push('即将爆炸!');
      if (e.hpBand) tags.push(`状态:${e.hpBand}`);
      if (e.social) tags.push(`社交:${e.social}`);
      if (e.habits) tags.push(`习惯:${e.habits}`);
      return `${e.name}(${tags.join(',')}, ${e.dist}m, ${e.x},${e.y},${e.z})`;
    })
    .join('; ');
  const invObj = st.inventory || {};
  const invStr = Object.entries(invObj).slice(0, 28).map(([k, v]) => `${k}x${v}`).join(', ') || '空';
  const eq = st.equipped || {};
  const equipStr = `头=${eq.head || 'none'}, 胸=${eq.chest || 'none'}, 腿=${eq.legs || 'none'}, 脚=${eq.feet || 'none'}, 主手=${eq.mainHand || 'none'}, 副手=${eq.offhand || st.offhand || 'none'}`;
  const gridStr = st.egocentricGrid ? `\n${st.egocentricGrid}` : '';
  const combatMeta = (st.goal === 'COMBAT' || st.goal === 'FLEE')
    ? ` | 战斗姿态=${st.combatStance || 'DUEL_TRADE'}(敌意图:${st.opponentIntent || 'NEUTRAL'}, 包围度:${st.encirclement ?? 0}, 盲区:${st.blindRatio ?? 0}, 突围口:${st.weakestDir || 'N'})`
    : '';
  if (combatSlim) {
    return `位置=${st.dimension}(${st.x},${st.y},${st.z}) HP=${st.hp}/${st.maxHp} 饱食=${st.food} 行为=${st.goal}${combatMeta}${st.riding ? ` 骑乘=${st.riding}` : ''}\n当前穿戴与手持=[${equipStr}] | 方块=${st.solidBlocks ?? 0} | 食物=${st.hasFood ? '有' : '无'}\n附近实体=[${nearbyStr || '无'}]${gridStr}`;
  }
  const droppedStr = (st.droppedItems || [])
    .slice(0, 6)
    .map(d => `${d.item}x${d.count}(${d.dist}m, ${d.x},${d.y},${d.z})`)
    .join('; ');
  const goalsStr = (st.activeGoals || [])
    .map(g => `[${g.id}: ${g.desc} (${g.elapsedSec}/${g.maxSec}s)]`)
    .join('; ');
  const l3Obj = st.believedHomeChest || {};
  const l3Str = Object.entries(l3Obj).map(([k, v]) => `${k}x${v}`).join(', ');
  const furnObj = st.believedHomeFurnace || {};
  const furnStr = Object.entries(furnObj).map(([k, v]) => `${k}x${v}`).join(', ');
  const fieldWsStr = (st.fieldWorkstations || [])
    .slice(0, 6)
    .map(w => `${w.type}(${w.x},${w.y},${w.z},${w.dist}m${w.lit ? ',燃' : ''})`)
    .join(', ');
  const insec = Number(st.siteInsecurity || 0);
  const insecStr = insec >= 0.25 ? ` | 基地不安全度=${insec.toFixed(2)}` : '';
  const sc = st.spatialContext;
  const spatialStr = sc
    ? `\n空间感知: ${sc.isSubterranean ? '地下/受限空间' : (sc.skyExposed ? '开阔地表' : '半遮蔽区域')} | 开放度=${sc.opennessRatio ?? 0} | 光学前沿=${sc.opticalFrontierCount ?? 0} | 拓扑节点=${sc.topologyNodes ?? 0}${sc.nearestSkyExitDist >= 0 ? ` | 最近天窗出口=${sc.nearestSkyExitDist}m` : ''}`
    : '';
  const blockQueueStr = (st.activeBlockTask && st.activeBlockTask !== 'none')
    ? ` | 方块任务=${st.activeBlockTask}`
    : '';
  const homeMeta = `\n基地&自治: ${st.homestead || '尚未建家'}${insecStr} | 当前自主项目=${st.activeProject || 'none'}${blockQueueStr}${l3Str ? ` | 记忆中基地多容器汇总=[${l3Str}]` : ''}${furnStr ? ` | 记忆中基地熔炉=[${furnStr}]` : ''}${fieldWsStr ? ` | 自放野外工作站=[${fieldWsStr}]` : ''}`;
  return `位置=${st.dimension}(${st.x},${st.y},${st.z}) HP=${st.hp}/${st.maxHp} 饱食=${st.food} 模式=${st.gameMode} 行为=${st.goal}${combatMeta} 主意图=${st.primaryIntent || 'WANDER_EXPLORE'}${st.riding ? ` 骑乘=${st.riding}` : ''}\n当前穿戴与手持=[${equipStr}]\n策略: follow=${st.followTarget || '无'} | hunt=${st.huntMode || 'RETALIATE_ONLY'} | 方块=${st.solidBlocks ?? 0} | 食物=${st.hasFood ? '有' : '无'}${spatialStr}${homeMeta}${goalsStr ? `\n活跃目标契约=[${goalsStr}]` : ''}\n全部背包与装备=[${invStr}]\n掉落物=[${droppedStr || '无'}]\n附近实体=[${nearbyStr || '无'}]${gridStr}`;
}

function enqueueTurn(priority, task) {
  if (!botOnline) return;
  if (priority === 0) {
    p0Queue.push(task);
    if (p0Queue.length > 6) p0Queue.shift();
  } else if (priority === 1) {
    // Keep P1 lean (at most 2 pending world events)
    if (p1Queue.length >= 2) p1Queue.shift();
    p1Queue.push(task);
  } else {
    if (p2Queue.length >= 1) p2Queue.shift();
    p2Queue.push(task);
  }
  drainQueues();
}

async function drainQueues() {
  if (processingQueue || !botOnline) return;
  processingQueue = true;
  try {
    while (botOnline) {
      let next = null;
      if (p0Queue.length > 0) {
        // Strict privilege boundary: NEVER coalesce non-admin player messages into an admin turn!
        const first = p0Queue.shift();
        if (first.isAdminTurn || p0Queue.length === 0 || p0Queue[0].isAdminTurn) {
          next = first;
        } else {
          const batch = [first];
          while (p0Queue.length > 0 && !p0Queue[0].isAdminTurn) {
            batch.push(p0Queue.shift());
          }
          next = {
            triggerLabel: '玩家连续对话',
            userPrompt: batch.map(b => b.userPrompt).join('\n'),
            isAdminTurn: false,
            adminTurnId: null,
            focusPlayers: batch.flatMap(b => b.focusPlayers || []),
            ambientMode: false
          };
        }
      } else if (p1Queue.length > 0) {
        next = p1Queue.shift();
      } else if (p2Queue.length > 0) {
        next = p2Queue.shift();
      } else {
        break;
      }

      await runDecisionTurn(next);
    }
  } finally {
    processingQueue = false;
  }
}

async function runDecisionTurn({ triggerLabel, userPrompt, isAdminTurn = false, adminTurnId = null, focusPlayers = [], ambientMode = false, combatTacticalMode = false, isDelegationFollowUp = false, rawPlayerMessage = '' }) {
  if (!botOnline) return;
  if ((!isAdminTurn || isDelegationFollowUp) && budget.isHardLimited()) {
    console.warn('[Budget] Hard token limit reached; skipping non-admin turn.');
    if (budget.consumeHardLimitNotice()) {
      const s = budget.summary();
      bridge.sendCommand('say', {
        text: `哎呀我的 Token 预算到上限啦（本小时 ${s.hourTokens}/${s.hourLimit}），先省电歇会儿，管理员还可以直接叫我~`
      });
    }
    return;
  }

  // One synchronous freshness gate replaces the scattered fire-and-forget get_state calls.
  if (!latestState || (Date.now() - lastStateTs > 2500)) {
    await refreshState(1200);
  }

  const startEpoch = botEpoch;
  const startedAt = Date.now();
  const turnFingerprint = computeStateFingerprint(latestState);
  try {
    const recentStr = combatTacticalMode ? '' : memory.formatRecentChatWithTimeMarkers(12);
    const memContext = combatTacticalMode
      ? ''
      : memory.formatPromptContext(focusPlayers);

    const contextBlock = [
      `【当前世界感知】\n${summarizeState(latestState, { combatSlim: combatTacticalMode })}`,
      memContext,
      recentStr ? `【近期对话与自身动作】\n${recentStr}` : ''
    ].filter(Boolean).join('\n\n');

    const messages = [
      { role: 'system', content: SYSTEM_PROMPT },
      { role: 'user', content: `${contextBlock}\n\n【当前事件: ${triggerLabel}】\n${userPrompt}` }
    ];

    const allowAdminCmd = Boolean(isAdminTurn && adminTurnId);
    const allowSecurityRelocate = Number(latestState?.siteInsecurity || 0) >= 0.65;
    const MAX_REACT_STEPS = ambientMode ? 2 : 4;
    const allExecutedTools = [];
    let totalTokens = 0;
    let spokeViaTool = false;
    let finalPlainText = '';

    for (let step = 0; step < MAX_REACT_STEPS; step++) {
      const result = await callDeepSeekFlash({
        messages,
        allowAdminCommands: allowAdminCmd,
        allowSecurityRelocate,
        maxTokens: combatTacticalMode ? 140 : (ambientMode ? 160 : 300),
        minimalTools: combatTacticalMode
      });

      budget.recordUsage(result.usage);
      totalTokens += Number(result.usage?.total_tokens || 0);

      // Staleness Guard: if Deepseek died or went to sleep while API was in-flight, discard stale output!
      if (!botOnline || startEpoch !== botEpoch) {
        console.log(`[Turn] Discarded stale response for "${triggerLabel}" (epoch ${startEpoch} != ${botEpoch})`);
        return;
      }

      if (!result.toolCalls || result.toolCalls.length === 0) {
        finalPlainText = (result.content || '').trim();
        break;
      }

      // Append assistant message with tool_calls for standard OpenAI multi-step ReAct loop
      messages.push({
        role: 'assistant',
        content: result.content || '',
        tool_calls: result.toolCalls
      });

      let needsFollowUpStep = false;

      for (const tc of result.toolCalls) {
        const fn = tc.function?.name;
        let args = {};
        try {
          args = JSON.parse(tc.function?.arguments || '{}');
        } catch {
          messages.push({ role: 'tool', tool_call_id: tc.id, content: JSON.stringify({ ok: false, detail: 'invalid_json_args' }) });
          continue;
        }
        allExecutedTools.push(fn);

        if ((fn === 'goto' || fn === 'follow' || fn === 'attack') && latestState?.riding) {
          bridge.sendCommand('dismount');
        }

        let toolOut = { ok: false, detail: `unknown_tool:${fn}` };
        if (fn === 'say' && args.text) {
          spokeViaTool = true;
          const msg = String(args.text).slice(0, 180);
          bridge.sendCommand('say', { text: msg });
          memory.recordSelf(msg);
          toolOut = { ok: true, detail: 'said' };
        } else if (fn === 'update_policy') {
          const payload = { ...args };
          toolOut = await bridge.request('update_blackboard', payload);
          if (!toolOut.ok) needsFollowUpStep = true;
          if (payload.attackTarget && toolOut.ok) {
            sendPlayerProfile(payload.attackTarget, { state: latestState });
          }
        } else if (fn === 'tactical_intent') {
          toolOut = await bridge.request('tactical_intent', clampTacticalIntent(args));
        } else if (fn === 'register_goal') {
          toolOut = await bridge.request('register_goal', args);
        } else if (fn === 'cancel_goal') {
          toolOut = await bridge.request('cancel_goal', { goalId: args.goalId || '*' });
        } else if (fn === 'find_blocks') {
          const scanRes = await bridge.request('find_blocks', {
            query: args.query || '',
            radius: args.radius || 16,
            maxResults: args.maxResults || 8
          });
          toolOut = scanRes.data || scanRes;
          needsFollowUpStep = true;
        } else if (fn === 'scan_surface') {
          const scanRes = await bridge.request('scan_surface', { radius: args.radius || 8 });
          toolOut = scanRes.data || scanRes;
          needsFollowUpStep = true;
        } else if (fn === 'interact_block') {
          toolOut = await bridge.request('interact_block', { x: args.x, y: args.y, z: args.z, reason: args.reason || 'brain_interact' });
        } else if (fn === 'use_item') {
          const payload = { item: args.item || '', count: args.count || 1 };
          if (args.x != null && args.y != null && args.z != null) {
            payload.x = args.x;
            payload.y = args.y;
            payload.z = args.z;
          }
          toolOut = await bridge.request('use_item', payload);
          if (!toolOut.ok) needsFollowUpStep = true;
        } else if (fn === 'drop_item') {
          toolOut = await bridge.request('drop_item', {
            item: args.item || '',
            keep: Array.isArray(args.keep) ? args.keep : [],
            dropAll: Boolean(args.dropAll)
          });
          if (!toolOut.ok) needsFollowUpStep = true;
        } else if (fn === 'goto') {
          toolOut = await bridge.request('goto', { x: args.x, y: args.y, z: args.z, reason: args.reason || 'brain' });
        } else if (fn === 'follow') {
          toolOut = await bridge.request('follow', { name: args.name, distance: args.distance || 2.8 });
          if (!toolOut.ok) needsFollowUpStep = true;
        } else if (fn === 'set_directive') {
          toolOut = await bridge.request('set_directive', args || {});
        } else if (fn === 'travel_dimension') {
          toolOut = await bridge.request('travel_dimension', { dimension: args.dimension || 'minecraft:overworld' });
          if (!toolOut.ok) needsFollowUpStep = true;
        } else if (fn === 'attack') {
          toolOut = await bridge.request('attack', { name: args.name, uuid: args.uuid, reason: args.reason || 'brain_attack' });
          if (!toolOut.ok) needsFollowUpStep = true;
          if (args.name) sendPlayerProfile(args.name, { state: latestState });
        } else if (fn === 'stop') {
          activeDelegation = null;
          queuedInteractionSummaries = [];
          toolOut = await bridge.request('stop');
        } else if (fn === 'break_block') {
          const requester = focusPlayers[0] || latestState?.followTarget || '';
          if (requester) sendPlayerProfile(requester, { state: latestState });
          toolOut = await bridge.request('break_block', {
            x: args.x,
            y: args.y,
            z: args.z,
            reason: args.reason || 'brain_break',
            requester
          });
        } else if (fn === 'place_block') {
          toolOut = await bridge.request('place_block', { x: args.x, y: args.y, z: args.z, item: args.item || '', reason: args.reason || 'brain_place' });
        } else if (fn === 'pillar_up') {
          toolOut = await bridge.request('pillar_up', { height: args.height || 3, item: args.item || '', reason: args.reason || 'tactic_pillar' });
        } else if (fn === 'ride_entity') {
          toolOut = await bridge.request('ride_entity', { name: args.name, uuid: args.uuid });
          if (!toolOut.ok) needsFollowUpStep = true;
        } else if (fn === 'dismount') {
          toolOut = await bridge.request('dismount');
        } else if (fn === 'pursue_project') {
          toolOut = await bridge.request('pursue_project', { projectId: String(args.projectId || '') });
        } else if (fn === 'relocate_homestead') {
          if (allowAdminCmd || allowSecurityRelocate) {
            const payload = {
              reason: String(args.reason || (allowAdminCmd ? '管理员要求搬家迁址' : '基地多次遇险自主决定搬家迁址'))
            };
            if (allowAdminCmd && adminTurnId) payload.adminTurnId = adminTurnId;
            if (Number.isInteger(args.x) && Number.isInteger(args.y) && Number.isInteger(args.z)) {
              payload.x = args.x;
              payload.y = args.y;
              payload.z = args.z;
            }
            toolOut = await bridge.request('relocate_homestead', payload);
          } else {
            toolOut = { ok: false, detail: 'DENIED: requires admin approval or siteInsecurity >= 0.65' };
          }
        } else if (fn === 'learn_tactic') {
          const saved = memory.learnTactic(args.id, args.trigger, args.steps, isAdminTurn ? 'admin_taught' : 'learned');
          console.log(`[Memory] Learned tactic: ${saved.id}`);
          toolOut = { ok: true, detail: 'learned_' + saved.id };
        } else if (fn === 'remember_player') {
          memory.adjustAffinity(args.player, Number(args.delta || 0), args.note || '');
          sendPlayerProfile(args.player, { state: latestState });
          toolOut = { ok: true, detail: 'remembered' };
        } else if (fn === 'run_server_command') {
          if (allowAdminCmd && args.command) {
            toolOut = await bridge.request('run_command', { command: String(args.command), adminTurnId });
          } else {
            console.warn('[Security] Blocked run_server_command outside admin turn.');
            toolOut = { ok: false, detail: 'DENIED: non-admin' };
          }
        }

        messages.push({
          role: 'tool',
          tool_call_id: tc.id,
          content: JSON.stringify(toolOut).slice(0, 900)
        });
      }

      if (!needsFollowUpStep) {
        finalPlainText = (result.content || '').trim();
        break;
      }

      // StateFingerprintGate: if this ReAct step only ran read-only tools and world state hasn't changed twice in a row, yield!
      const stepReadonly = result.toolCalls.every(tc => READONLY_TOOLS.has(tc.function?.name));
      if (stepReadonly && step >= 1 && turnFingerprint === lastReadonlyFingerprint && ++identicalReadonlyStreak >= 2) {
        console.log('[FingerprintGate] Yielding turn after repeated identical read-only queries');
        break;
      }
    }

    const wasReadonlyTurn = allExecutedTools.length > 0 && allExecutedTools.every(t => READONLY_TOOLS.has(t)) && !spokeViaTool;
    if (wasReadonlyTurn) {
      if (turnFingerprint === lastReadonlyFingerprint) {
        identicalReadonlyStreak++;
      } else {
        lastReadonlyFingerprint = turnFingerprint;
        identicalReadonlyStreak = 1;
      }
    } else {
      lastReadonlyFingerprint = turnFingerprint;
      identicalReadonlyStreak = 0;
    }

    const nonSayTools = allExecutedTools.filter(t => t !== 'say');
    if (nonSayTools.length > 0) {
      memory.recordSelf(`[执行: ${nonSayTools.join(' -> ')}]`);
    }

    // Update active multi-step user delegation latch for event-driven self-wakeup follow-up
    const executedActionTool = allExecutedTools.some(t => DELEGATION_ACTION_TOOLS.has(t));
    if (isDelegationFollowUp) {
      if (executedActionTool && activeDelegation) {
        activeDelegation.expiresAtMs = Date.now() + 90_000;
      } else {
        activeDelegation = null;
      }
    } else if (!ambientMode && !combatTacticalMode && executedActionTool && focusPlayers.length > 0 && rawPlayerMessage) {
      activeDelegation = {
        requester: focusPlayers[0],
        instruction: String(rawPlayerMessage).slice(0, 140),
        isAdmin: Boolean(isAdminTurn),
        expiresAtMs: Date.now() + 90_000,
        followUps: 0,
        maxFollowUps: 5
      };
    }

    const cleanedPlain = finalPlainText
      .replace(/^（[^）]{1,36}）\s*/g, '')
      .replace(/^\([^)]{1,36}\)\s*/g, '')
      .trim();
    const suppressAmbientNarration = ambientMode && nonSayTools.length > 0;
    if (!spokeViaTool && !suppressAmbientNarration && cleanedPlain && cleanedPlain.toUpperCase() !== 'SILENT') {
      const msg = cleanedPlain.slice(0, 180);
      bridge.sendCommand('say', { text: msg });
      memory.recordSelf(msg);
    }

    if (spokeViaTool || (finalPlainText && finalPlainText.toUpperCase() !== 'SILENT')) {
      const now = Date.now();
      for (const p of focusPlayers) {
        if (p) activeConvoPlayers.set(p, now);
      }
    }

    const elapsed = Date.now() - startedAt;
    console.log(`[Turn] trigger="${triggerLabel}" latency=${elapsed}ms tools=[${allExecutedTools.join('->')}] tokens=${totalTokens} q=[${p0Queue.length},${p1Queue.length},${p2Queue.length}]`);
  } catch (err) {
    console.error('[Brain] Decision turn error:', err.message);
  }
}

function scheduleAmbientFlush() {
  if (ambientTimer || !botOnline) return;
  ambientTimer = setTimeout(() => {
    ambientTimer = null;
    flushAmbientQueue();
  }, CONFIG.ambientFlushMs);
}

function flushAmbientQueue() {
  if (!botOnline || ambientQueue.length === 0) return;
  if (budget.isSoftLimited()) {
    ambientQueue = [];
    return;
  }
  const batch = ambientQueue.splice(0, ambientQueue.length);
  // Strict privilege isolation: partition untrusted PLAYER messages from ADMIN messages so prompt injection
  // in public chat can NEVER ride an adminTurnId into an admin-authorized turn!
  const playerBatch = batch.filter(m => !m.isAdmin);
  const adminBatch = batch.filter(m => m.isAdmin);

  if (playerBatch.length > 0) {
    const lines = playerBatch.map(m => `[PLAYER] ${m.senderName}: ${m.message}`).join('\n');
    enqueueTurn(2, {
      triggerLabel: '旁听公屏汇总',
      userPrompt: `以下是最近公屏聊天，如果你感兴趣就简短插嘴或调整策略，没必要说话就只回复 SILENT：\n${lines}`,
      isAdminTurn: false,
      adminTurnId: null,
      focusPlayers: playerBatch.map(m => m.senderName),
      ambientMode: true
    });
  }
  if (adminBatch.length > 0) {
    const lines = adminBatch.map(m => `[ADMIN] ${m.senderName}: ${m.message}`).join('\n');
    const lastAdmin = [...adminBatch].reverse().find(m => m.adminTurnId);
    enqueueTurn(0, {
      triggerLabel: '旁听公屏汇总(管理员)',
      userPrompt: `以下是管理员刚才的公屏聊天，请按需回应或调整策略，没必要说话就只回复 SILENT：\n${lines}`,
      isAdminTurn: true,
      adminTurnId: lastAdmin ? lastAdmin.adminTurnId : null,
      focusPlayers: adminBatch.map(m => m.senderName),
      ambientMode: false
    });
  }
}

bridge.on('ready', info => {
  botOnline = Boolean(info.online);
  if (info.directiveSchema) {
    syncDirectiveSchema(info.directiveSchema);
  }
  if (botOnline) {
    pushAllKnownHabits();
    refreshState().catch(() => {});
  }
});

bridge.on('disconnected', () => {
  if (botOnline) {
    botOnline = false;
    botEpoch++;
    activeDelegation = null;
    queuedInteractionSummaries = [];
    p0Queue.length = 0;
    p1Queue.length = 0;
    p2Queue.length = 0;
    ambientQueue = [];
    if (ambientTimer) {
      clearTimeout(ambientTimer);
      ambientTimer = null;
    }
    console.log('[Bridge] Disconnected from MC server; waiting for auto-reconnect (0-token sleep).');
  }
});

bridge.on('event', ev => {
  if (ev.type === 'lifecycle') {
    if (ev.state === 'respawned') {
      botEpoch++;
      console.log(`[Lifecycle] Deepseek respawned in-place! (epoch -> ${botEpoch}, s1LifeEpoch=${bridge.lifeEpoch})`);
      refreshState().catch(() => {});
      if (pendingDeathFeedback && (Date.now() - pendingDeathFeedback.ts) < 15_000) {
        const d = pendingDeathFeedback;
        pendingDeathFeedback = null;
        const killerLabel = d.killerName ? `被 ${d.killerName} (${d.damageType})` : `因 ${d.damageType}`;
        enqueueTurn(d.killerName ? 0 : 1, {
          triggerLabel: '战败复活反馈',
          userPrompt: `你刚才${killerLabel}击败了，刚刚原地复活站起来。如果周围有玩家或值得回应，可自然简短说一句反应；若独自一人且无须多言可直接回复 SILENT。`,
          isAdminTurn: false,
          focusPlayers: d.killerName ? [d.killerName] : [],
          ambientMode: false
        });
      }
      return;
    }
    botOnline = ev.state === 'online';
    botEpoch++;
    p0Queue.length = 0;
    p1Queue.length = 0;
    p2Queue.length = 0;
    if (!botOnline) {
      activeDelegation = null;
      queuedInteractionSummaries = [];
      ambientQueue = [];
      if (ambientTimer) {
        clearTimeout(ambientTimer);
        ambientTimer = null;
      }
      console.log(`[Lifecycle] Deepseek entered 0-token sleep (${ev.reason}).`);
    } else {
      console.log('[Lifecycle] Deepseek woke up online!');
      memory.recordSystem('[服务器重启/重新连线边界：重启前的临时等待或移动口头任务已重置，请严格以最新状态快照中的 activeProject 与当前实时行动为准]');
      pushAllKnownHabits();
      refreshState().catch(() => {});
    }
    return;
  }

  if (ev.type === 'goal_resolved') {
    if (ev.state) applyState(ev.state);
    enqueueTurn(0, {
      triggerLabel: `目标契约结算(${ev.status}:${ev.goalId})`,
      userPrompt: `目标契约「${ev.desc}」(${ev.goalId}) 已结算：状态=${ev.status}，原因=${ev.reason}。收尾提示：${ev.hint || '请做出自然明确的达成或放弃反馈'}。`,
      isAdminTurn: false,
      ambientMode: false
    });
    return;
  }

  if (ev.type === 'kill') {
    const preKillState = latestState;
    if (ev.state) applyState(ev.state);
    const victim = ev.victimName || '对手';
    memory.recordSelf(`[战果: 我击败了 ${victim} (${ev.damageType || 'combat'})]`);
    if (ev.isPlayer) {
      memory.addNote(`刚才切磋/战斗中击败了玩家 ${victim}`);
      const nextMod = memory.updateCombatHistoryMod(victim, true);
      sendPlayerProfile(victim, { historyMod: nextMod, state: preKillState || latestState, persistObserved: true });
    }
    enqueueTurn(ev.isPlayer ? 0 : 1, {
      triggerLabel: ev.isPlayer ? 'PVP获胜反馈' : '击败强敌反馈',
      userPrompt: `你刚刚成功击败了 ${victim}（${ev.damageType || '战斗'}）！如果是玩家切磋或附近有人可自然简短回应一句；若独自清怪无须多言可直接回复 SILENT。`,
      isAdminTurn: false,
      focusPlayers: ev.isPlayer ? [victim] : [],
      ambientMode: false
    });
    return;
  }

  if (ev.type === 'death') {
    const preDeathState = latestState;
    if (ev.state) applyState(ev.state);
    botEpoch++; // Immediately invalidate any in-flight pre-death LLM output!
    activeDelegation = null;
    queuedInteractionSummaries = [];
    p1Queue.length = 0;
    if (ev.killerName) {
      const nextMod = memory.updateCombatHistoryMod(ev.killerName, false);
      sendPlayerProfile(ev.killerName, { historyMod: nextMod, state: preDeathState || latestState, persistObserved: true });
    }
    pendingDeathFeedback = {
      damageType: ev.damageType || 'unknown',
      killerName: ev.killerName || '',
      ts: Date.now()
    };
    console.log(`[Event] Deepseek died (${ev.damageType} by ${ev.killerName || 'env'}), epoch -> ${botEpoch}`);
    return;
  }

  if (ev.type === 'state' || ev.type === 'combat_end') {
    if (ev.state) applyState(ev.state);
    else if (ev.type === 'state') applyState(ev);
    return;
  }

  if (ev.type === 'follow_dimension_changed') {
    activeDelegation = null;
    queuedInteractionSummaries = [];
    const portalInfo = ev.portalX != null
      ? `附近 32 格内发现传送门坐标 (${ev.portalX}, ${ev.portalY}, ${ev.portalZ})，你可以用 goto 走过去跟上。`
      : '附近 32 格内暂未发现传送门，可询问或提醒对方。';
    enqueueTurn(1, {
      triggerLabel: '跟随目标切换维度',
      userPrompt: `你正在跟随的 ${ev.playerName} 已从 ${ev.myDim} 切换到 ${ev.targetDim}！${portalInfo}`,
      isAdminTurn: false,
      focusPlayers: [ev.playerName],
      ambientMode: false
    });
    return;
  }

  if (ev.type === 'idle_reflection') {
    if (ev.state) applyState(ev.state);
    if (!botOnline || !budget.canSpendSoft()) return;
    const data = ev.data || {};
    const frontierList = (data.frontier || [])
      .map(o => `${o.id} (效用${o.utility}: ${o.title} - ${o.rationale})`)
      .join('； ');
    if (!frontierList) return;
    const hasNear = Boolean(data.hasNearbyPlayer);
    const speechRule = hasNear
      ? `附近有玩家 ${data.nearbyPlayerName || ''}，选定 pursue_project 后可以顺便自然简短跟对方打声招呼（不超过25字），也可以静默回复 SILENT。`
      : '周围 24m 没有任何玩家独处中：请只调用 pursue_project 选定你想干的主线/闲暇目标，严禁调用 say 发言，文本直接回复 SILENT！';
    enqueueTurn(2, {
      triggerLabel: '待机内生主线思考',
      userPrompt: `[闲暇内生驱动] 当前基地状态=${data.homestead || '未建家'}。结合你现有的物资与环境，当前可涌现的能力前沿候选有：${frontierList}。\n请按你的心情与长期发展偏好调用 pursue_project 选择其中一项开始行动！${speechRule}`,
      isAdminTurn: false,
      ambientMode: !hasNear
    });
    return;
  }

  if (!botOnline) return;

  if (ev.type === 'tactical_shift') {
    if (ev.state) applyState(ev.state);
    if (!budget.canSpendSoft()) return;
    const now = Date.now();
    if (now - lastTacticalShiftMs < TACTICAL_SHIFT_COOLDOWN_MS) return;
    lastTacticalShiftMs = now;
    enqueueTurn(1, {
      triggerLabel: `战局突变(${ev.reason})`,
      userPrompt: `[战中战术指令] 触发原因=${ev.reason}，当前主目标=${ev.targetName || '未知'}。请结合状态里的 egocentricGrid、encirclement、weakestDir、对手 hpBand 与 habits，仅调用 tactical_intent 下发一条 3500~5000ms 的战术偏置（无需公屏发言，若当前自动策略已最优则直接回复 SILENT）。`,
      isAdminTurn: false,
      focusPlayers: ev.targetName ? [ev.targetName] : [],
      ambientMode: true,
      combatTacticalMode: true
    });
    return;
  }

  if (ev.type === 'cmd_result') {
    if (!ev.ok) {
      console.warn(`[CmdResult] FAILED: ${ev.detail}`);
      const now = Date.now();
      if (now - lastFailureFeedbackMs > 6000) {
        lastFailureFeedbackMs = now;
        enqueueTurn(1, {
          triggerLabel: '动作失败纠偏',
          userPrompt: `刚才的动作失败了：${ev.detail}。请结合当前状态调整策略或简短告知玩家。`,
          isAdminTurn: false,
          ambientMode: true
        });
      }
    }
    return;
  }

  if (ev.type === 'chat') {
    if (ev.state) applyState(ev.state);
    memory.recordChat(ev.senderName, ev.message, Boolean(ev.isAdmin));

    const isAdmin = Boolean(ev.isAdmin);
    const mentioned = ev.channel === 'admin_cmd' || isDirectMention(ev.message);
    const nearby = ev.distance >= 0 && ev.distance <= 16.0;
    const lastConvoTs = activeConvoPlayers.get(ev.senderName) || 0;
    const inActiveConvo = (Date.now() - lastConvoTs) <= ACTIVE_CONVO_WINDOW_MS;
    const distLabel = ev.distance < 0
      ? (ev.lookedAround ? '已转头环顾360度仍未看到对方身影或名牌[对方在64m外/潜行藏匿/跨维度]' : '跨维度/不在当前视野')
      : (ev.lookedAround && ev.spottedBySweep ? `刚转头扫视看到对方, 距离${ev.distance}m` : `距离${ev.distance}m`);

    const isFollowTarget = Boolean(
      latestState?.followTarget &&
      latestState.followTarget.toLowerCase() === String(ev.senderName || '').toLowerCase()
    );
    const crossDimAdmin = isAdmin && ev.distance < 0;

    if (isAdmin && (mentioned || nearby || inActiveConvo || ev.channel === 'admin_cmd' || crossDimAdmin || isFollowTarget)) {
      enqueueTurn(0, {
        triggerLabel: ev.channel === 'admin_cmd' ? '管理员专属指令' : '管理员对话',
        userPrompt: `[ADMIN] ${ev.senderName} (${distLabel}) 说: ${ev.message}`,
        isAdminTurn: true,
        adminTurnId: ev.adminTurnId || null,
        focusPlayers: [ev.senderName],
        rawPlayerMessage: ev.message
      });
    } else if (mentioned || nearby || inActiveConvo) {
      if (!budget.canPlayerTrigger(ev.senderName, isAdmin)) return;
      enqueueTurn(0, {
        triggerLabel: mentioned ? '玩家点名对话' : (inActiveConvo ? '延续对话' : '附近玩家说话'),
        userPrompt: `[${isAdmin ? 'ADMIN' : 'PLAYER'}] ${ev.senderName} (${distLabel}) 说: ${ev.message}`,
        isAdminTurn: isAdmin,
        adminTurnId: isAdmin ? (ev.adminTurnId || null) : null,
        focusPlayers: [ev.senderName],
        rawPlayerMessage: ev.message
      });
    } else {
      ambientQueue.push(ev);
      if (ambientQueue.length >= CONFIG.ambientBatchSize) {
        if (ambientTimer) {
          clearTimeout(ambientTimer);
          ambientTimer = null;
        }
        flushAmbientQueue();
      } else {
        scheduleAmbientFlush();
      }
    }
    return;
  }

  if (ev.type === 'sabotage') {
    if (ev.state) applyState(ev.state);
    // Do NOT hardcode JS affinity deductions; let LLM judge context (friendly banter vs prank vs malice) via remember_player!
    enqueueTurn(1, {
      triggerLabel: '环境方块变动事件',
      userPrompt: `客观事件：玩家 ${ev.playerName} 在 (${ev.x},${ev.y},${ev.z}) ${ev.description}。请结合当前关系与语境自主决定是否行动、调整好感(remember_player)、发言或回复 SILENT。`,
      isAdminTurn: false,
      focusPlayers: [ev.playerName],
      ambientMode: true
    });
    return;
  }

  if (ev.type === 'damage') {
    if (ev.state) applyState(ev.state);
    if (Number(ev.hp) <= 0) return;
    const isUnseen = Boolean(ev.unseenAttack);
    const attacker = isUnseen ? '未知来源(视野外)' : (ev.attackerName || ev.indirectCulpritName || ev.damageType || '环境');
    const now = Date.now();
    const dmgDedupKey = `damage:${isUnseen ? 'unseen' : (ev.attackerType || ev.damageType || 'env')}:${isUnseen ? '' : (ev.attackerName || '')}`;
    if (!ev.indirectCulpritName && (now - lastDamageLlmMs < 8000 || shouldDedupeEvent(dmgDedupKey, REFLEX_DEDUP_MS))) return;
    lastDamageLlmMs = now;
    const detail = ev.indirectCulpritName
      ? `客观事件：受到 ${ev.damageType} 伤害 ${ev.amount}（当前 HP=${ev.hp}）；近期目击玩家 ${ev.indirectCulpritName} 在附近执行了 ${ev.indirectAction}。可结合情境自主决定策略、好感或回复 SILENT。`
      : `客观事件：受到来自 ${attacker}（类型=${ev.attackerType || ev.damageType}）的 ${ev.amount} 点伤害，当前 HP=${ev.hp}。底层 20Hz 系统已按当前策略应对，可按需调整策略、调用 remember_player 或回复 SILENT。`;
    enqueueTurn(1, {
      triggerLabel: isUnseen ? '未知来源受击' : '受击事件',
      userPrompt: detail,
      isAdminTurn: false,
      focusPlayers: (!isUnseen && ev.attackerName) ? [ev.attackerName] : (ev.indirectCulpritName ? [ev.indirectCulpritName] : []),
      ambientMode: true
    });
    return;
  }

  if (ev.type === 'action') {
    // 1. Event-driven self-wakeup for active multi-step player/admin delegations (0 idle token bloat when no delegation!)
    if (DELEGATION_CALLBACK_EVENTS.has(ev.event)) {
      const now = Date.now();
      const isFailure = ev.event.endsWith('_failed');
      const hasLiveDelegation = Boolean(
        activeDelegation && now < activeDelegation.expiresAtMs && activeDelegation.followUps < activeDelegation.maxFollowUps
      );
      if (activeDelegation && now >= activeDelegation.expiresAtMs) {
        activeDelegation = null;
      }
      // When multiple blocks remain queued (prefer S1 wire queueRemaining over stale snapshot), wake cleanly on task_queue_done or failure!
      const remainingQueued = ev.queueRemaining != null
        ? Number(ev.queueRemaining)
        : Math.max(0, Number(latestState?.pendingBlockTasks || 0) - 1);
      if ((ev.event === 'block_broken' || ev.event === 'block_interacted') && remainingQueued > 0) {
        if (ev.event === 'block_interacted' && ev.detail) {
          queuedInteractionSummaries.push(String(ev.detail));
          if (queuedInteractionSummaries.length > 12) queuedInteractionSummaries.shift();
        }
        return;
      }
      if ((hasLiveDelegation || isFailure) && !shouldDedupeEvent(`delegation:${ev.event}`, 1500)) {
        const del = hasLiveDelegation ? activeDelegation : null;
        if (del) del.followUps++;
        const delContext = del
          ? `原玩家(${del.requester})指令：「${del.instruction}」（第 ${del.followUps}/${del.maxFollowUps} 次进度跟进）。`
          : '近期方块/移动动作回调。';
        let batchSummaryBlock = '';
        if (queuedInteractionSummaries.length > 0 && (ev.event === 'task_queue_done' || ev.event === 'block_interacted' || isFailure)) {
          batchSummaryBlock = `\n本批次已逐个打开并观测到的容器明细：\n- ${queuedInteractionSummaries.join('\n- ')}`;
          queuedInteractionSummaries = [];
        }
        enqueueTurn(1, {
          triggerLabel: `委托自唤醒(${ev.event})`,
          userPrompt: `[动作进度回调 ${ev.event}] ${ev.detail}。${batchSummaryBlock}\n${delContext}请核对当前坐标、背包与方块任务队列：若目标尚未全部完成请立刻调用下一步工具（如直接 break_block 排队拆完剩余目标）；若已全部完成请向玩家简短自然汇报（无需多说则回复 SILENT）。`,
          isAdminTurn: Boolean(del?.isAdmin),
          focusPlayers: del?.requester ? [del.requester] : [],
          ambientMode: false,
          isDelegationFollowUp: true
        });
      }
      return;
    }

    if (ev.event === 'social_cue' && (Number(latestState?.pendingBlockTasks || 0) > 0 || (activeDelegation && Date.now() < activeDelegation.expiresAtMs))) {
      return;
    }
    const actionNames = new Set([
      'passive_move', 'player_moving_away',
      'hungry_no_food', 'pvp_low_supply', 'journey_completed', 'co_ride_mismatch',
      'surprise_intrusion', 'surprise_blocked', 'unseen_harassment', 'social_cue',
      'dimension_arrived', 'travel_blocked_by_claim',
      'chest_theft_discovered', 'chest_gift_discovered', 'homestead_relocated',
      'homestead_insecurity_alert', 'trapped_distress',
      'homestead_compromised', 'trapped_in_enclosure'
    ]);
    if (!actionNames.has(ev.event)) return;
    const dedupMs = ev.event === 'hungry_no_food' ? 60_000
      : ev.event === 'pvp_low_supply' ? 40_000
      : (ev.event === 'trapped_distress' || ev.event === 'trapped_in_enclosure') ? 60_000
      : ev.event === 'homestead_compromised' ? 60_000
      : ev.event === 'homestead_insecurity_alert' ? 300_000
      : ev.event === 'surprise_intrusion' ? 90_000
      : REFLEX_DEDUP_MS;
    if (shouldDedupeEvent(`action:${ev.event}`, dedupMs)) return;

    // Unified objective physical/perceptual event pipe: zero scripted lines, zero forced speech ("不要回复 SILENT")!
    if (ev.event === 'trapped_distress' || ev.event === 'trapped_in_enclosure'
      || ev.event === 'homestead_compromised' || ev.event === 'chest_theft_discovered'
      || ev.event === 'chest_gift_discovered' || ev.event === 'homestead_relocated'
      || ev.event === 'homestead_insecurity_alert' || ev.event === 'journey_completed') {
      memory.addNote(`[${ev.event}] ${String(ev.detail || '').slice(0, 110)}`);
    }
    const priority = (ev.event === 'trapped_distress' || ev.event === 'trapped_in_enclosure'
      || ev.event === 'homestead_compromised' || ev.event === 'chest_theft_discovered'
      || ev.event === 'homestead_insecurity_alert') ? 0 : 1;
    enqueueTurn(priority, {
      triggerLabel: `感知事件(${ev.event})`,
      userPrompt: `客观感知事件 [${ev.event}]：${ev.detail}。请结合当前处境与在场玩家自主决定是否调用工具、表达或回复 SILENT。`,
      isAdminTurn: false,
      ambientMode: priority > 0
    });
  }
});

console.log(`[LuminaBrain] Starting DeepSeek-Flash Brain Service v3.1.0 (Tri-State Spatial Context + Objective Event Pipe, thinking=disabled)...`);
bridge.start();
