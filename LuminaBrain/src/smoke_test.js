import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { CONFIG } from './config.js';
import { getToolsForTurn, syncDirectiveSchema } from './deepseek.js';
import { TokenBudget } from './budget.js';
import { MemoryStore } from './memory.js';

// 1. Verify hard tool privilege isolation
const playerTools = getToolsForTurn(false).map(t => t.function.name);
const adminTools = getToolsForTurn(true).map(t => t.function.name);
assert.equal(playerTools.includes('run_server_command'), false, 'Non-admin MUST NOT see run_server_command');
assert.equal(adminTools.includes('run_server_command'), true, 'Admin MUST see run_server_command');
assert.equal(playerTools.includes('relocate_homestead'), false, 'Non-admin MUST NOT see relocate_homestead without high siteInsecurity');
assert.equal(adminTools.includes('relocate_homestead'), true, 'Admin MUST see relocate_homestead');
const insecureTools = getToolsForTurn(false, false, true).map(t => t.function.name);
assert.equal(insecureTools.includes('relocate_homestead'), true, 'High siteInsecurity (>=0.65) MUST unlock autonomous relocate_homestead');
assert.equal(insecureTools.includes('run_server_command'), false, 'High siteInsecurity MUST STILL NEVER expose run_server_command');
assert.equal(playerTools.includes('pursue_project'), true, 'Endogenous pursue_project primitive must exist');
assert.equal(playerTools.includes('set_gamemode'), false, 'Self-service set_gamemode MUST be revoked');
assert.equal(adminTools.includes('set_gamemode'), false, 'LLM set_gamemode tool MUST NOT be exposed');
assert.equal(playerTools.includes('set_directive'), true, '4D set_directive primitive must exist');
assert.equal(playerTools.includes('travel_dimension'), true, 'Whitelisted travel_dimension primitive must exist');
assert.equal(playerTools.includes('pillar_up'), true, 'pillar_up primitive must exist');
assert.equal(playerTools.includes('ride_entity'), true, 'ride_entity primitive must exist');
const regGoal = getToolsForTurn(false).find(t => t.function.name === 'register_goal');
assert.equal('minValue' in regGoal.function.parameters.properties.successWhen.properties, true, 'register_goal must support minValue satisficing');

// 1a. Verify canonical S1 <-> S2 set_directive enum alignment + dynamic schema sync
const directiveProps = getToolsForTurn(false).find(t => t.function.name === 'set_directive').function.parameters.properties;
assert.deepEqual(directiveProps.spatial.enum, ['COMPANION_ORBIT', 'ANCHOR_HOLD', 'PATROL_SWEEP', 'GOTO_POINT']);
assert.deepEqual(directiveProps.bearing.enum, ['AUTO_SIDE', 'LEAD', 'REAR']);
assert.deepEqual(directiveProps.posture.enum, ['RELAXED', 'MIRROR_PLAYER', 'SNEAK_STEALTH', 'GUARD_ALERT']);
assert.deepEqual(directiveProps.attention.enum, ['AUTO_SALIENCY', 'WATCH_ENTITY', 'WATCH_WORKSITE', 'GUARD_SECTOR']);
assert.deepEqual(directiveProps.loot.enum, ['RESPECT_PLAYER', 'ASSIST_GATHER', 'FREE']);
assert.deepEqual(directiveProps.terrain.enum, ['NO_MUTATION', 'LEAVE_NO_TRACE', 'WORK_ALLOWED']);
syncDirectiveSchema({ bearing: ['AUTO_SIDE', 'LEAD', 'REAR'] });
assert.deepEqual(directiveProps.bearing.enum, ['AUTO_SIDE', 'LEAD', 'REAR']);

// 1b. Minimal combat-tactical tool subset + decoupled update_policy schema
const minimalCombatTools = getToolsForTurn(false, true).map(t => t.function.name).sort();
assert.deepEqual(minimalCombatTools, ['say', 'tactical_intent'], 'Combat tactical turn should only expose say + tactical_intent');
const updatePolicy = getToolsForTurn(false).find(t => t.function.name === 'update_policy');
for (const banned of ['posture', 'riskTolerance', 'gambleTollDiscount']) {
  assert.equal(banned in updatePolicy.function.parameters.properties, false, `update_policy must not expose transient ${banned}`);
}

// 2. Verify token budget guard (pin limits so .env overrides cannot make this smoke test flaky)
const savedHourlyLimit = CONFIG.hourlyTokenLimit;
const savedDailyLimit = CONFIG.dailyTokenLimit;
CONFIG.hourlyTokenLimit = 120000;
CONFIG.dailyTokenLimit = 800000;
try {
  const b = new TokenBudget();
  b.recordUsage({ total_tokens: 100000 });
  assert.equal(b.isSoftLimited(), true, '80% soft limit should trigger');
  assert.equal(b.canSpendSoft(), false, 'canSpendSoft should mirror !isSoftLimited');
  assert.equal(b.isHardLimited(), false, 'Hard limit should not trigger yet');
  b.recordUsage({ total_tokens: 30000 });
  assert.equal(b.isHardLimited(), true, '100% hard limit should trigger');

  // 2b. Verify DeepSeek prompt cache-hit billing (0.1x weight) prevents premature soft throttle
  const bCache = new TokenBudget();
  bCache.recordUsage({ prompt_tokens: 100000, prompt_cache_hit_tokens: 90000, completion_tokens: 2000, total_tokens: 102000 });
  assert.equal(bCache.hourTokens, 21000, '90k cached @ 0.1x (9k) + 10k uncached + 2k completion = 21k effective tokens');
  assert.equal(bCache.isSoftLimited(), false, 'Cached prompt tokens must not falsely trigger 80% soft throttle');
} finally {
  CONFIG.hourlyTokenLimit = savedHourlyLimit;
  CONFIG.dailyTokenLimit = savedDailyLimit;
}

// 3. Verify hardcoded mob combat scripts are purged (S1 ThreatProfile handles combat emergently!)
const mem = new MemoryStore();
const ctx = mem.formatPromptContext();
assert.equal(ctx.includes('iron_golem_pillar'), false, 'Hardcoded iron_golem_pillar script must be purged');
assert.equal(ctx.includes('creeper_kite'), false, 'Hardcoded creeper_kite script must be purged');
assert.equal(ctx.includes('stuck_creative_escape'), false, 'Legacy creative-mode escape tactic must be purged');
assert.ok(ctx.includes('fair_survival_unstuck'), 'Fair survival unstuck guideline must be present');

// 4. Verify opponent habits EMA merge + players.json persistence in an isolated temp data dir
const originalDataDir = CONFIG.dataDir;
const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lumina-brain-smoke-'));
try {
  CONFIG.dataDir = tmpDir;
  const mem2 = new MemoryStore();
  const habits = mem2.updateOpponentHabits('Tester', {
    shieldRate: 0.8, rangedRate: 0.1, axeSwapFreq: 0.2, strafeLeftBias: 0.7
  });
  assert.equal(habits.matches, 1, 'First observation should start at one match');
  assert.equal(habits.shieldRate, 0.28, 'EMA alpha=0.35 should blend 0.8 into 0.0');
  mem2.adjustAffinity('Tester', 25, '挖矿好搭子');
  assert.equal(mem2.getAffinity('Tester'), 25, 'getAffinity should return persisted affinity');
  assert.ok(fs.existsSync(path.join(tmpDir, 'players.json')), 'players.json must be persisted');
  const strayTmp = fs.readdirSync(tmpDir).filter(f => f.endsWith('.tmp'));
  assert.equal(strayTmp.length, 0, 'Atomic writeJson must leave zero stray .tmp files');
  const memReloaded = new MemoryStore();
  assert.equal(memReloaded.getAffinity('Tester'), 25, 'Reloaded MemoryStore must recover atomically persisted state');
} finally {
  CONFIG.dataDir = originalDataDir;
  fs.rmSync(tmpDir, { recursive: true, force: true });
}

// 5. Verify S1 <-> S2 fieldWorkstations snapshot integration exists in Brain prompt formatter
const indexSrc = fs.readFileSync(new URL('./index.js', import.meta.url), 'utf8');
assert.ok(indexSrc.includes('st.fieldWorkstations'), 'LuminaBrain state formatter must render S1 fieldWorkstations');

console.log('ALL SMOKE TESTS PASSED');
