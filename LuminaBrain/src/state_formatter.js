/**
 * Pure stateless formatting, clamping, and state-summarization utilities for LuminaBrain.
 * Zero I/O or global mutable state — directly unit-testable.
 */

export const VALID_POSTURES = new Set(['AUTO', 'PRESS', 'KITE', 'BREAKOUT', 'FEINT', 'HOLD']);

export function clampNum(v, lo, hi, fallback) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.max(lo, Math.min(hi, n)) : fallback;
}

export function clampTacticalIntent(raw = {}) {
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

export function parseHabitsString(compact) {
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

export function findHabitsInState(state, playerName) {
  if (!state || !Array.isArray(state.nearby) || !playerName) return null;
  const wanted = String(playerName).toLowerCase();
  const entity = state.nearby.find(e => e && e.name && String(e.name).toLowerCase() === wanted && e.habits);
  return entity ? parseHabitsString(entity.habits) : null;
}

export function computeStateFingerprint(st) {
  if (!st || !st.online) return 'offline';
  // Quantize to 2-block spatial cells & integer HP so minor cliff/strafe jitter doesn't defeat read-only dedup!
  const qx = Math.floor(Number(st.x || 0) / 2) * 2;
  const qy = Math.floor(Number(st.y || 0) / 2) * 2;
  const qz = Math.floor(Number(st.z || 0) / 2) * 2;
  const qhp = Math.round(Number(st.hp || 0));
  const invKeys = Object.entries(st.inventory || {}).sort().map(([k, v]) => `${k}:${v}`).join(',');
  return `${st.dimension}|${qx},${qy},${qz}|${qhp}|${st.food}|${st.goal}|${invKeys}`;
}

export function isDirectMention(text, botName = '', botAliases = []) {
  const lower = String(text || '').toLowerCase();
  if (lower.includes('@')) return true;
  if (botName && lower.includes(String(botName).toLowerCase())) return true;
  for (const alias of botAliases || []) {
    if (alias && lower.includes(String(alias).toLowerCase())) return true;
  }
  return false;
}

export function cleanPlainReply(text) {
  return String(text || '')
    .replace(/^（[^）]{1,36}）\s*/g, '')
    .replace(/^\([^)]{1,36}\)\s*/g, '')
    .trim();
}

export function summarizeState(st, { combatSlim = false } = {}) {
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
      if (e.unreachable) tags.push('不可达');
      else if (e.rEff != null && Number(e.rEff) < 0.45) tags.push(`可达:${Number(e.rEff).toFixed(2)}`);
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
  const abortStr = st.recentProjectAbort ? ` | 近期项目受阻=${st.recentProjectAbort}` : '';
  const tc = st.toolCaps;
  const toolCapStr = tc
    ? ` | 工具采集力=${tc.bestPickaxe || 'none'}(T${tc.pickaxeTier ?? 0}${tc.canMineDiamond ? ',可采钻石' : (tc.canMineIron ? ',可采铁/不可采钻石与金红石' : ',不可采铁与钻石')})`
    : '';
  const homeMeta = `\n基地&自治: ${st.homestead || '尚未建家'}${insecStr} | 当前自主项目=${st.activeProject || 'none'}${abortStr}${blockQueueStr}${l3Str ? ` | 记忆中基地多容器汇总=[${l3Str}]` : ''}${furnStr ? ` | 记忆中基地熔炉=[${furnStr}]` : ''}${fieldWsStr ? ` | 自放野外工作站=[${fieldWsStr}]` : ''}`;
  return `位置=${st.dimension}(${st.x},${st.y},${st.z}) HP=${st.hp}/${st.maxHp} 饱食=${st.food} 模式=${st.gameMode} 行为=${st.goal}${combatMeta} 主意图=${st.primaryIntent || 'WANDER_EXPLORE'}${st.riding ? ` 骑乘=${st.riding}` : ''}\n当前穿戴与手持=[${equipStr}]${toolCapStr}\n策略: follow=${st.followTarget || '无'} | hunt=${st.huntMode || 'RETALIATE_ONLY'} | 方块=${st.solidBlocks ?? 0} | 食物=${st.hasFood ? '有' : '无'}${spatialStr}${homeMeta}${goalsStr ? `\n活跃目标契约=[${goalsStr}]` : ''}\n全部背包与装备=[${invStr}]\n掉落物=[${droppedStr || '无'}]\n附近实体=[${nearbyStr || '无'}]${gridStr}`;
}
