/**
 * ReAct Tool Execution Dispatcher mapping LLM function calls to S1 Bridge commands and MemoryStore updates.
 */

import { clampTacticalIntent } from './state_formatter.js';

export async function executeToolCall(fn, args, ctx) {
  const {
    bridge,
    memory,
    delegations,
    latestState,
    focusPlayers,
    isAdminTurn,
    allowAdminCmd,
    adminTurnId,
    allowSecurityRelocate,
    sendPlayerProfile
  } = ctx;

  if ((fn === 'goto' || fn === 'follow' || fn === 'attack') && latestState?.riding) {
    bridge.sendCommand('dismount');
  }

  let spokeViaTool = false;
  let needsFollowUpStep = false;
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
    delegations.reset();
    toolOut = await bridge.request('stop');
  } else if (fn === 'break_block') {
    const requester = focusPlayers[0] || latestState?.followTarget || '';
    if (requester) sendPlayerProfile(requester, { state: latestState });
    toolOut = await bridge.request('break_block', {
      x: args.x,
      y: args.y,
      z: args.z,
      reason: args.reason || 'brain_break',
      requester,
      force: Boolean(args.force)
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

  return { toolOut, needsFollowUpStep, spokeViaTool };
}
