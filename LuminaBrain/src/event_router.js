/**
 * Inbound S1 -> S2 Bridge Event Router:
 * Translates lifecycle, combat, chat, delegation callback, and objective perception events into PIANO turns.
 */

import { isDirectMention } from './state_formatter.js';
import { DELEGATION_CALLBACK_EVENTS } from './delegation_tracker.js';
import { REFLEX_DEDUP_MS } from './turn_scheduler.js';

const TACTICAL_SHIFT_COOLDOWN_MS = 6000;
const ACTIVE_CONVO_WINDOW_MS = 45_000;

const OBJECTIVE_ACTION_EVENTS = new Set([
  'passive_move', 'player_moving_away',
  'hungry_no_food', 'pvp_low_supply', 'journey_completed', 'co_ride_mismatch',
  'surprise_intrusion', 'surprise_blocked', 'unseen_harassment', 'social_cue', 'harvest_poach',
  'dimension_arrived', 'travel_blocked_by_claim',
  'chest_theft_discovered', 'chest_gift_discovered', 'homestead_relocated',
  'homestead_insecurity_alert', 'trapped_distress',
  'homestead_compromised', 'trapped_in_enclosure'
]);

const SILENT_CMD_ERROR_CODES = new Set(['bot_dead_or_respawning', 'bot_offline', 'stale_life_epoch']);

export function isNonActionableCmdFailure(ev, botAlive = true) {
  if (!ev || ev.ok) return true;
  if (!botAlive) return true;
  if (ev.errorCode && SILENT_CMD_ERROR_CODES.has(String(ev.errorCode))) return true;
  const detail = String(ev.detail || '').toLowerCase();
  return detail.includes('dead/respawning') || detail.includes('sleeping/offline') || detail.includes('stale_epoch');
}

const HIGH_PRIORITY_ALERTS = new Set([
  'trapped_distress', 'trapped_in_enclosure', 'homestead_compromised',
  'chest_theft_discovered', 'homestead_insecurity_alert'
]);

const NOTEWORTHY_ACTIONS = new Set([
  'trapped_distress', 'trapped_in_enclosure', 'homestead_compromised',
  'chest_theft_discovered', 'chest_gift_discovered', 'homestead_relocated',
  'homestead_insecurity_alert', 'journey_completed'
]);

export function createEventRouter(ctx) {
  let lastTacticalShiftMs = 0;
  let lastFailureFeedbackMs = 0;
  let lastDamageLlmMs = 0;
  let pendingDeathFeedback = null;

  return function handleEvent(ev) {
    const {
      config,
      bridge,
      memory,
      budget,
      scheduler,
      delegations,
      activeConvoPlayers,
      getBotOnline,
      setBotOnline,
      getBotAlive = () => true,
      setBotAlive = () => {},
      bumpEpoch,
      getBotEpoch,
      getLatestState,
      applyState,
      refreshState,
      pushAllKnownHabits,
      sendPlayerProfile,
      enqueueTurn,
      flushAmbientQueue
    } = ctx;

    if (ev.type === 'lifecycle') {
      if (ev.state === 'respawned') {
        setBotAlive(true);
        bumpEpoch();
        memory.purgeTransientNotes('respawned');
        console.log(`[Lifecycle] Deepseek respawned in-place! (epoch -> ${getBotEpoch()}, s1LifeEpoch=${bridge.lifeEpoch})`);
        refreshState(800).catch(() => {});
        if (pendingDeathFeedback && (Date.now() - pendingDeathFeedback.ts) < 15_000) {
          const d = pendingDeathFeedback;
          pendingDeathFeedback = null;
          const killerLabel = d.killerName ? `被 ${d.killerName} (${d.damageType})` : `因 ${d.damageType}`;
          enqueueTurn(d.killerName ? 0 : 1, {
            triggerLabel: '战败复活反馈',
            userPrompt: `你刚才${killerLabel}击败了，刚刚原地复活站起来。如果周围有玩家或值得回应，可自然简短说一句反应；若独自一人且无须多言可直接回复 SILENT。`,
            isAdminTurn: false,
            focusPlayers: d.killerName ? [d.killerName] : [],
            ambientMode: false,
            forceFreshState: true
          });
        }
        return;
      }
      const online = ev.state === 'online';
      setBotOnline(online);
      setBotAlive(online);
      bumpEpoch();
      scheduler.clearAll();
      if (!online) {
        delegations.reset();
        console.log(`[Lifecycle] Deepseek entered 0-token sleep (${ev.reason}).`);
      } else {
        console.log('[Lifecycle] Deepseek woke up online!');
        memory.purgeTransientNotes('online');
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
      const preKillState = getLatestState();
      if (ev.state) applyState(ev.state);
      const victim = ev.victimName || '对手';
      memory.recordSelf(`[战果: 我击败了 ${victim} (${ev.damageType || 'combat'})]`);
      if (ev.isPlayer) {
        memory.addNote(`刚才切磋/战斗中击败了玩家 ${victim}`);
        const nextMod = memory.updateCombatHistoryMod(victim, true);
        sendPlayerProfile(victim, { historyMod: nextMod, state: preKillState || getLatestState(), persistObserved: true });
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
      const preDeathState = getLatestState();
      if (ev.state) applyState(ev.state);
      setBotAlive(false);
      bumpEpoch();
      delegations.reset();
      scheduler.clearAll();
      memory.purgeTransientNotes('death');
      if (ev.killerName) {
        const nextMod = memory.updateCombatHistoryMod(ev.killerName, false);
        sendPlayerProfile(ev.killerName, { historyMod: nextMod, state: preDeathState || getLatestState(), persistObserved: true });
      }
      pendingDeathFeedback = {
        damageType: ev.damageType || 'unknown',
        killerName: ev.killerName || '',
        ts: Date.now()
      };
      console.log(`[Event] Deepseek died (${ev.damageType} by ${ev.killerName || 'env'}), epoch -> ${getBotEpoch()}`);
      return;
    }

    if (ev.type === 'state' || ev.type === 'combat_end') {
      if (ev.state) applyState(ev.state);
      else if (ev.type === 'state') applyState(ev);
      return;
    }

    if (ev.type === 'follow_dimension_changed') {
      delegations.reset();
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
      if (!getBotOnline() || !budget.canSpendSoft()) return;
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

    if (!getBotOnline()) return;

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
        if (isNonActionableCmdFailure(ev, getBotAlive())) {
          console.log(`[CmdResult] Ignored non-actionable failure (${ev.errorCode || 'state_fence'}): ${ev.detail}`);
          return;
        }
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
      const mentioned = ev.channel === 'admin_cmd' || isDirectMention(ev.message, config.botName, config.botAliases);
      const nearby = ev.distance >= 0 && ev.distance <= 16.0;
      const lastConvoTs = activeConvoPlayers.get(ev.senderName) || 0;
      const inActiveConvo = (Date.now() - lastConvoTs) <= ACTIVE_CONVO_WINDOW_MS;
      const distLabel = ev.distance < 0
        ? (ev.lookedAround ? '已转头环顾360度仍未看到对方身影或名牌[对方在64m外/潜行藏匿/跨维度]' : '跨维度/不在当前视野')
        : (ev.lookedAround && ev.spottedBySweep ? `刚转头扫视看到对方, 距离${ev.distance}m` : `距离${ev.distance}m`);

      const latestState = getLatestState();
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
        scheduler.pushAmbient(ev, flushAmbientQueue);
      }
      return;
    }

    if (ev.type === 'sabotage') {
      if (ev.state) applyState(ev.state);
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
      if (!ev.indirectCulpritName && (now - lastDamageLlmMs < 8000 || scheduler.shouldDedupe(dmgDedupKey, REFLEX_DEDUP_MS))) return;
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
      const latestState = getLatestState();
      if (DELEGATION_CALLBACK_EVENTS.has(ev.event)) {
        const res = delegations.handleCallbackEvent(ev, {
          pendingBlockTasks: latestState?.pendingBlockTasks || 0,
          dedupCheck: (k, w) => scheduler.shouldDedupe(k, w)
        });
        if (res.kind === 'wake' && res.turnTask) {
          enqueueTurn(1, res.turnTask);
        }
        return;
      }

      if (ev.event === 'social_cue') {
        const curGoal = latestState?.goal;
        if (!getBotAlive()
          || curGoal === 'COMBAT' || curGoal === 'FLEE' || curGoal === 'SEEK_LOS'
          || Number(latestState?.pendingBlockTasks || 0) > 0
          || delegations.isActive()) {
          return;
        }
      }
      if (!OBJECTIVE_ACTION_EVENTS.has(ev.event)) return;

      const dedupMs = ev.event === 'social_cue' ? 120_000
        : ev.event === 'hungry_no_food' ? 60_000
        : ev.event === 'pvp_low_supply' ? 40_000
        : (ev.event === 'trapped_distress' || ev.event === 'trapped_in_enclosure') ? 120_000
        : ev.event === 'homestead_compromised' ? 60_000
        : ev.event === 'homestead_insecurity_alert' ? 300_000
        : ev.event === 'surprise_intrusion' ? 90_000
        : REFLEX_DEDUP_MS;
      if (scheduler.shouldDedupe(`action:${ev.event}`, dedupMs)) return;

      if (NOTEWORTHY_ACTIONS.has(ev.event)) {
        memory.addNote(`[${ev.event}] ${String(ev.detail || '').slice(0, 110)}`, {
          category: ev.event,
          key: ev.event
        });
      }
      const priority = HIGH_PRIORITY_ALERTS.has(ev.event) ? 0 : 1;
      enqueueTurn(priority, {
        triggerLabel: `感知事件(${ev.event})`,
        userPrompt: `客观感知事件 [${ev.event}]：${ev.detail}。请结合当前处境与在场玩家自主决定是否调用工具、表达或回复 SILENT。`,
        isAdminTurn: false,
        ambientMode: priority > 0,
        socialMode: ev.event === 'social_cue'
      });
    }
  };
}
