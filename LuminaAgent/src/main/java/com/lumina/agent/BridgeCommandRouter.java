package com.lumina.agent;

import com.google.gson.JsonObject;
import com.lumina.agent.bridge.BridgeAuthGuard;
import com.lumina.agent.bridge.BridgeJson;
import com.lumina.agent.bridge.BridgeSession;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.GameType;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Inbound S2 -> S1 command dispatcher enforcing epoch fencing, non-omniscient target resolution,
 * 4D directive validation, tactical intent clamping, and least-privilege admin command execution.
 */
final class BridgeCommandRouter {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

    private BridgeCommandRouter() {}

    static void handleCommand(MinecraftServer server, BridgeSession session, String type, JsonObject msg) {
        if ("get_state".equals(type)) {
            JsonObject snapshot = BridgeServer.buildStateSnapshot(server);
            if (msg.has("id")) snapshot.add("id", msg.get("id"));
            session.send(snapshot);
            return;
        }

        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.isRemoved() || bot.isDeadOrDying()) {
            boolean dead = bot != null && bot.isDeadOrDying();
            BridgeServer.sendCmdResult(session, msg, false,
                dead ? "Deepseek is dead/respawning" : "Deepseek is currently sleeping/offline",
                dead ? "bot_dead_or_respawning" : "bot_offline");
            return;
        }

        Long reqEpoch = BridgeJson.getLongOrNull(msg, "lifeEpoch");
        long curEpoch = BridgeServer.currentLifeEpoch();
        if (!BridgeAuthGuard.isCommandEpochValid(type, reqEpoch, curEpoch)) {
            BridgeServer.sendCmdResult(session, msg, false,
                "stale_epoch: expected=" + curEpoch + " got=" + reqEpoch,
                "stale_life_epoch");
            return;
        }

        switch (type) {
            case "say" -> {
                String text = BridgeJson.getStr(msg, "text", "");
                if (!text.isBlank()) {
                    bot.getController().enqueueOrSpeakChat(server, text);
                    BridgeServer.sendCmdResult(session, msg, true, "said");
                }
            }
            case "goto" -> {
                int x = BridgeJson.getInt(msg, "x", bot.blockPosition().getX());
                int y = BridgeJson.getInt(msg, "y", bot.blockPosition().getY());
                int z = BridgeJson.getInt(msg, "z", bot.blockPosition().getZ());
                double dist = Math.max(0.8, Math.min(16.0, BridgeJson.getFiniteDouble(msg, "distance", 1.8)));
                bot.getController().setGoto(new BlockPos(x, y, z), dist, BridgeJson.getStr(msg, "reason", "brain_goto"));
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, true, "moving_to_" + x + "_" + y + "_" + z);
            }
            case "follow" -> {
                Entity target = resolvePerceivedEntity(bot, msg);
                if (target == null) {
                    BridgeServer.sendCmdResult(session, msg, false, "target_not_in_sight_ask_coordinates");
                    return;
                }
                double dist = Math.max(1.8, Math.min(16.0, BridgeJson.getFiniteDouble(msg, "distance", 2.8)));
                bot.getController().setFollow(target.getUUID(), target.getName().getString(), dist, BridgeJson.getStr(msg, "reason", "brain_follow"));
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, true, "following_" + target.getName().getString());
            }
            case "set_directive" -> {
                List<String> errors = applyCompanionDirective(bot, msg);
                if (!errors.isEmpty()) {
                    BridgeServer.sendCmdResult(session, msg, false, "invalid_directive_enum: " + String.join(", ", errors));
                } else {
                    BridgeServer.bumpStateSeq();
                    BridgeServer.sendCmdResult(session, msg, true, "directive_applied");
                }
            }
            case "travel_dimension" -> {
                String targetDim = BridgeJson.getStr(msg, "dimension", HomeGravityField.OVERWORLD_DIM);
                String res = bot.getController().requestDimensionTravel(targetDim, false);
                boolean ok = res.startsWith("casting_") || res.startsWith("already_");
                BridgeServer.sendCmdResult(session, msg, ok, res);
            }
            case "update_blackboard" -> handleUpdateBlackboard(server, session, bot, msg);
            case "register_goal" -> {
                GoalContractManager.GoalContract g = new GoalContractManager.GoalContract();
                g.id = BridgeJson.getStr(msg, "goalId", "goal_" + System.currentTimeMillis());
                g.priority = BridgeJson.getInt(msg, "priority", 15);
                g.desc = BridgeJson.getStr(msg, "desc", "");
                g.maxSec = BridgeJson.getInt(msg, "maxSec", 90);
                g.autoStopOnResolve = BridgeJson.getBool(msg, "autoStopOnResolve", true);
                g.isSpar = BridgeJson.getBool(msg, "isSpar", false);
                g.onSuccessHint = BridgeJson.getStr(msg, "onSuccessHint", "");
                g.onAbortHint = BridgeJson.getStr(msg, "onAbortHint", "");
                if (msg.has("successWhen") && msg.get("successWhen").isJsonObject()) {
                    g.successWhen = parsePredicate(msg.getAsJsonObject("successWhen"));
                }
                if (msg.has("abortWhen") && msg.get("abortWhen").isJsonObject()) {
                    g.abortWhen = parsePredicate(msg.getAsJsonObject("abortWhen"));
                }
                bot.getController().getGoalContracts().register(bot, g);
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, true, "goal_registered:" + g.id);
            }
            case "cancel_goal" -> {
                String gid = BridgeJson.getStr(msg, "goalId", "*");
                boolean ok = bot.getController().getGoalContracts().cancel(gid);
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, ok, ok ? "goal_cancelled:" + gid : "goal_not_found:" + gid);
            }
            case "find_blocks" -> {
                String query = BridgeJson.getStr(msg, "query", "");
                int radius = BridgeJson.getInt(msg, "radius", 16);
                int maxResults = BridgeJson.getInt(msg, "maxResults", 10);
                JsonObject scan = BlockScanner.findBlocksByType(bot.serverLevel(), bot, bot.blockPosition(), query, radius, maxResults);
                JsonObject res = new JsonObject();
                res.addProperty("type", "scan_result");
                if (msg.has("id")) res.add("id", msg.get("id"));
                res.addProperty("mode", "find_blocks");
                res.add("data", scan);
                session.send(res);
            }
            case "scan_surface" -> {
                int radius = BridgeJson.getInt(msg, "radius", 8);
                JsonObject scan = BlockScanner.scanSurfaceArea(bot.serverLevel(), bot, bot.blockPosition(), radius);
                JsonObject res = new JsonObject();
                res.addProperty("type", "scan_result");
                if (msg.has("id")) res.add("id", msg.get("id"));
                res.addProperty("mode", "scan_surface");
                res.add("data", scan);
                session.send(res);
            }
            case "attack" -> {
                Entity target = resolvePerceivedEntity(bot, msg);
                if (target == null || target == bot) {
                    BridgeServer.sendCmdResult(session, msg, false, "attack_target_not_in_sight");
                    return;
                }
                bot.getController().setAttack(target.getUUID(), BridgeJson.getStr(msg, "reason", "brain_attack"));
                BridgeServer.sendCmdResult(session, msg, true, "attacking_" + target.getName().getString());
            }
            case "tactical_intent" -> {
                applyTacticalIntent(bot, bot.getController().getBlackboard(), msg);
                BridgeServer.sendCmdResult(session, msg, true, "tactical_intent_applied");
            }
            case "stop" -> {
                bot.getController().stopAll("brain_stop");
                BridgeServer.sendCmdResult(session, msg, true, "stopped");
            }
            case "break_block" -> {
                BlockPos pos = new BlockPos(BridgeJson.getInt(msg, "x", 0), BridgeJson.getInt(msg, "y", 0), BridgeJson.getInt(msg, "z", 0));
                String requester = BridgeJson.getStr(msg, "requester", "");
                boolean force = BridgeJson.getBool(msg, "force", false);
                int qSize = bot.getController().setBreakBlock(pos, BridgeJson.getStr(msg, "reason", "brain_break"), requester, force);
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, true, "breaking_" + pos.toShortString() + " (queue=" + qSize + ")");
            }
            case "place_block" -> {
                BlockPos pos = new BlockPos(BridgeJson.getInt(msg, "x", 0), BridgeJson.getInt(msg, "y", 0), BridgeJson.getInt(msg, "z", 0));
                String item = BridgeJson.getStr(msg, "item", "");
                int qSize = bot.getController().setPlaceBlock(pos, item.isBlank() ? null : item, BridgeJson.getStr(msg, "reason", "brain_place"));
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, true, "placing_" + pos.toShortString() + " (queue=" + qSize + ")");
            }
            case "interact_block" -> {
                BlockPos pos = new BlockPos(BridgeJson.getInt(msg, "x", 0), BridgeJson.getInt(msg, "y", 0), BridgeJson.getInt(msg, "z", 0));
                int qSize = bot.getController().setInteractBlock(pos, BridgeJson.getStr(msg, "reason", "brain_interact"));
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, true, "interacting_" + pos.toShortString() + " (queue=" + qSize + ")");
            }
            case "drop_item" -> {
                String item = BridgeJson.getStr(msg, "item", "");
                boolean dropAll = BridgeJson.getBool(msg, "dropAll", false);
                List<String> keep = new ArrayList<>();
                if (msg.has("keep") && msg.get("keep").isJsonArray()) {
                    for (var el : msg.getAsJsonArray("keep")) {
                        if (el != null && el.isJsonPrimitive()) keep.add(el.getAsString());
                    }
                }
                int dropped = InventoryManager.dropItems(bot, item, keep, dropAll);
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, dropped > 0, dropped > 0 ? "dropped_" + dropped + "_stacks" : "no_matching_items_to_drop");
            }
            case "use_item" -> {
                String item = BridgeJson.getStr(msg, "item", "");
                int count = BridgeJson.getInt(msg, "count", 1);
                BlockPos targetPos = (msg.has("x") && msg.has("y") && msg.has("z"))
                    ? new BlockPos(BridgeJson.getInt(msg, "x", 0), BridgeJson.getInt(msg, "y", 0), BridgeJson.getInt(msg, "z", 0))
                    : null;
                String outcome = bot.getController().useItemByKeyword(item, targetPos, count);
                boolean ok = outcome.startsWith("used_") || outcome.startsWith("eating_") || outcome.startsWith("approaching_");
                BridgeServer.sendCmdResult(session, msg, ok, outcome);
            }
            case "pillar_up" -> {
                int height = BridgeJson.getInt(msg, "height", 3);
                String item = BridgeJson.getStr(msg, "item", "");
                bot.getController().setPillarUp(height, item.isBlank() ? null : item, BridgeJson.getStr(msg, "reason", "brain_pillar"));
                BridgeServer.sendCmdResult(session, msg, true, "pillaring_" + height);
            }
            case "ride_entity" -> {
                Entity partner = bot.getController().resolveCompanionPartner();
                Entity vehicle = CompanionDirector.selectPartnerCentricVehicle(bot, BridgeJson.getStr(msg, "name", ""), partner);
                boolean ok = vehicle != null && bot.getController().rideEntity(vehicle);
                BridgeServer.sendCmdResult(session, msg, ok, ok ? "riding_" + vehicle.getType().toShortString() : "ride_failed_no_visible_vehicle");
            }
            case "dismount" -> {
                bot.getController().dismount();
                BridgeServer.sendCmdResult(session, msg, true, "dismounted");
            }
            case "pursue_project" -> {
                String projectId = BridgeJson.getStr(msg, "projectId", BridgeJson.getStr(msg, "goal", ""));
                String res = bot.getController().getAutonomyEngine().selectProjectFromBrain(bot.serverLevel(), bot, projectId);
                boolean ok = res.startsWith("started:") || res.startsWith("stopped");
                BridgeServer.bumpStateSeq();
                BridgeServer.sendCmdResult(session, msg, ok, res);
            }
            case "relocate_homestead" -> handleRelocateHomestead(session, bot, msg);
            case "set_gamemode" -> {
                String adminTurnId = BridgeJson.getStr(msg, "adminTurnId", "");
                if (!BridgeAuthGuard.consumeOrValidateAdminTurn(adminTurnId)) {
                    BridgeServer.sendCmdResult(session, msg, false, "DENIED: survival companion cannot self-switch gamemode");
                    return;
                }
                String gmStr = BridgeJson.getStr(msg, "mode", "survival");
                GameType gm = "creative".equalsIgnoreCase(gmStr) ? GameType.CREATIVE : GameType.SURVIVAL;
                bot.setGameMode(gm);
                BridgeServer.sendCmdResult(session, msg, true, "gamemode_" + gm.getName());
            }
            case "run_command" -> handleRunAdminCommand(server, session, bot, msg);
            default -> BridgeServer.sendCmdResult(session, msg, false, "unknown_type_" + type);
        }
    }

    private static void handleUpdateBlackboard(MinecraftServer server, BridgeSession session, AgentPlayer bot, JsonObject msg) {
        AgentBlackboard bb = bot.getController().getBlackboard();
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        if (BridgeJson.getBool(msg, "clearFollow", false)) {
            bb.followTargetName = null;
            bb.followTargetUuid = null;
            bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
            bb.interactPlayerName = null;
            bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 45_000L;
        }
        boolean followTargetMissing = false;
        if (msg.has("followTarget")) {
            String ft = BridgeJson.getStr(msg, "followTarget", "");
            if (ft.isBlank()) {
                bb.followTargetName = null;
                bb.followTargetUuid = null;
                bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
                bb.interactPlayerName = null;
                bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 45_000L;
            } else {
                ServerPlayer sp = server.getPlayerList().getPlayerByName(ft);
                if (sp != null && tbb.isPlayerPerceivedOrTethered(bot, sp, bb.followTargetUuid)) {
                    double dist = Math.max(1.8, Math.min(16.0, BridgeJson.getFiniteDouble(msg, "followDistance", bb.followDistance)));
                    bot.getController().setFollow(sp.getUUID(), ft, dist, "policy_follow");
                    bb.suppressSoftFollowUntilMs = 0L;
                } else {
                    followTargetMissing = true;
                }
            }
        }
        if (msg.has("followDistance")) {
            bb.followDistance = Math.max(1.8, Math.min(16.0, BridgeJson.getFiniteDouble(msg, "followDistance", bb.followDistance)));
        }
        if (msg.has("huntMode")) {
            String hm = BridgeJson.getStr(msg, "huntMode", "RETALIATE_ONLY").toUpperCase();
            try {
                bb.huntMode = AgentBlackboard.HuntMode.valueOf(hm);
            } catch (IllegalArgumentException ignored) {}
        }
        if (msg.has("huntTypes") && msg.get("huntTypes").isJsonArray()) {
            bb.huntTypes.clear();
            for (var el : msg.getAsJsonArray("huntTypes")) {
                if (el != null && el.isJsonPrimitive()) bb.huntTypes.add(el.getAsString().toLowerCase());
            }
        }
        if (BridgeJson.getBool(msg, "clearGoto", false)) bb.gotoPos = null;
        if (BridgeJson.getBool(msg, "clearAttack", false)) bot.getController().forgiveEntity(null);
        boolean attackTargetMissing = false;
        if (msg.has("attackTarget")) {
            String atkName = BridgeJson.getStr(msg, "attackTarget", "");
            if (!atkName.isBlank()) {
                ServerPlayer sp = server.getPlayerList().getPlayerByName(atkName);
                if (sp != null && sp != bot && sp.isAlive()
                    && tbb.isPlayerPerceivedOrTethered(bot, sp, bb.followTargetUuid)) {
                    bb.followTargetName = null;
                    bb.followTargetUuid = null;
                    bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 60_000L;
                    bb.explicitAttackUuid = sp.getUUID();
                    tbb.markExplicitHostile(bot, sp);
                } else {
                    attackTargetMissing = true;
                }
            }
        }
        if (msg.has("forgiveTarget")) {
            String name = BridgeJson.getStr(msg, "forgiveTarget", "");
            if (!name.isBlank()) {
                ServerPlayer sp = server.getPlayerList().getPlayerByName(name);
                if (sp != null) bot.getController().forgiveEntity(sp.getUUID());
            }
        }
        if (msg.has("tactical_intent") && msg.get("tactical_intent").isJsonObject()) {
            applyTacticalIntent(bot, bb, msg.getAsJsonObject("tactical_intent"));
        }
        if (msg.has("playerName")) {
            String pName = BridgeJson.getStr(msg, "playerName", "");
            if (msg.has("playerHistoryMod")) {
                tbb.setPlayerHistoryMod(pName, BridgeJson.getFiniteDouble(msg, "playerHistoryMod", 1.0));
            }
            if (msg.has("playerAffinity")) {
                tbb.setPlayerAffinity(pName, BridgeJson.getFiniteDouble(msg, "playerAffinity", 0.0));
            }
            if (msg.has("opponentHabits") && msg.get("opponentHabits").isJsonObject()) {
                JsonObject habits = msg.getAsJsonObject("opponentHabits");
                tbb.seedPlayerHabits(
                    pName,
                    BridgeJson.getFiniteDouble(habits, "shieldRate", 0.0),
                    BridgeJson.getFiniteDouble(habits, "rangedRate", 0.0),
                    BridgeJson.getFiniteDouble(habits, "axeSwapFreq", 0.0),
                    BridgeJson.getFiniteDouble(habits, "strafeLeftBias", 0.5)
                );
            }
        }
        if (msg.has("wSurvival")) bb.wSurvival = BridgeJson.clampWeight(BridgeJson.getFiniteDouble(msg, "wSurvival", bb.wSurvival));
        if (msg.has("wCombat")) bb.wCombat = BridgeJson.clampWeight(BridgeJson.getFiniteDouble(msg, "wCombat", bb.wCombat));
        if (msg.has("wFollow")) bb.wFollow = BridgeJson.clampWeight(BridgeJson.getFiniteDouble(msg, "wFollow", bb.wFollow));
        if (msg.has("wTask")) bb.wTask = BridgeJson.clampWeight(BridgeJson.getFiniteDouble(msg, "wTask", bb.wTask));
        if (msg.has("retreatHp")) bb.retreatHp = (float) Math.max(0.0, Math.min(18.0, BridgeJson.getFiniteDouble(msg, "retreatHp", bb.retreatHp)));
        if (msg.has("acceptableHpAfterFall")) bb.acceptableHpAfterFall = (float) Math.max(1.0, Math.min(20.0, BridgeJson.getFiniteDouble(msg, "acceptableHpAfterFall", bb.acceptableHpAfterFall)));
        if (msg.has("autoBoatCrossing")) bb.autoBoatCrossing = BridgeJson.getBool(msg, "autoBoatCrossing", bb.autoBoatCrossing);
        if (msg.has("allowHelperBlocks")) bb.allowHelperBlocks = BridgeJson.getBool(msg, "allowHelperBlocks", bb.allowHelperBlocks);
        if (msg.has("searchArea")) {
            boolean active = BridgeJson.getBool(msg, "searchArea", bb.searchActive);
            bb.searchActive = active;
            if (active) {
                bb.searchCenter = bot.blockPosition();
                bb.searchRadius = Math.max(8.0, Math.min(40.0, BridgeJson.getFiniteDouble(msg, "searchRadius", 24.0)));
            }
        }
        BridgeServer.bumpStateSeq();
        if (attackTargetMissing) {
            BridgeServer.sendCmdResult(session, msg, false, "attack_target_not_in_sight_ask_coordinates");
        } else if (followTargetMissing) {
            BridgeServer.sendCmdResult(session, msg, false, "follow_target_not_in_sight_ask_coordinates");
        } else {
            BridgeServer.sendCmdResult(session, msg, true, "blackboard_updated");
        }
    }

    private static void handleRelocateHomestead(BridgeSession session, AgentPlayer bot, JsonObject msg) {
        String adminTurnId = BridgeJson.getStr(msg, "adminTurnId", "");
        HomesteadManager hm = bot.getController().getHomesteadManager();
        boolean adminAuth = BridgeAuthGuard.consumeOrValidateAdminTurn(adminTurnId);
        boolean autonomousSecurityAuth = hm.hasHomestead() && hm.getSiteInsecurity() >= 0.65;
        if (!adminAuth && !autonomousSecurityAuth) {
            BridgeServer.sendCmdResult(session, msg, false, "DENIED: requires admin approval or elevated homestead siteInsecurity (>=0.65)");
            return;
        }
        BlockPos hint = (msg.has("x") && msg.has("y") && msg.has("z"))
            ? new BlockPos(BridgeJson.getInt(msg, "x", 0), BridgeJson.getInt(msg, "y", 0), BridgeJson.getInt(msg, "z", 0))
            : null;
        String res = hm.startRelocation(bot, hint, BridgeJson.getStr(msg, "reason", adminAuth ? "管理员通知搬家迁址" : "基地不安全自主决定迁址"));
        BridgeServer.sendCmdResult(session, msg, "relocation_started".equals(res), res);
    }

    private static void handleRunAdminCommand(MinecraftServer server, BridgeSession session, AgentPlayer bot, JsonObject msg) {
        String adminTurnId = BridgeJson.getStr(msg, "adminTurnId", "");
        String cmd = BridgeJson.getStr(msg, "command", "").trim();
        if (!BridgeAuthGuard.consumeOrValidateAdminTurn(adminTurnId)) {
            LOGGER.warn("[LuminaAgent] BLOCKED unauthorized run_command attempt: '{}'", cmd);
            BridgeServer.sendCmdResult(session, msg, false, "DENIED: non-admin context cannot execute commands");
            return;
        }
        if (cmd.startsWith("/")) cmd = cmd.substring(1).trim();
        if (cmd.isBlank()) {
            BridgeServer.sendCmdResult(session, msg, false, "empty_command");
            return;
        }
        if (!BridgeAuthGuard.isAllowedAdminCommand(cmd, AgentConfig.get().allowedAdminCommands)) {
            LOGGER.warn("[LuminaAgent] BLOCKED disallowed run_command outside allowlist: '/{}'", cmd);
            BridgeServer.sendCmdResult(session, msg, false, "DENIED: command root not in allowedAdminCommands");
            return;
        }
        try {
            server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack()
                    .withPermission(2)
                    .withLevel(bot.serverLevel())
                    .withEntity(bot)
                    .withPosition(bot.position())
                    .withRotation(bot.getRotationVector()),
                cmd
            );
            SensitiveAuditManager.recordAdminCommand(bot, cmd);
            LOGGER.info("[LuminaAgent] Executed admin-authorized command via {}: /{}", bot.getGameProfile().getName(), cmd);
            BridgeServer.sendCmdResult(session, msg, true, "executed");
        } catch (Exception e) {
            BridgeServer.sendCmdResult(session, msg, false, "error: " + e.getMessage());
        }
    }

    static List<String> validateAndApplyDirective(CompanionDirector cd, AgentBlackboard bb, JsonObject msg) {
        List<String> errors = new ArrayList<>();
        if (msg.has("spatial") && !msg.get("spatial").isJsonNull()) {
            String raw = BridgeJson.getStr(msg, "spatial", "").toUpperCase();
            try { cd.spatialMode = CompanionDirector.SpatialMode.valueOf(raw); }
            catch (IllegalArgumentException e) { errors.add("spatial=" + raw); }
        }
        if (msg.has("bearing") && !msg.get("bearing").isJsonNull()) {
            String raw = BridgeJson.getStr(msg, "bearing", "").toUpperCase();
            try { cd.bearingPref = CompanionDirector.BearingPref.valueOf(raw); }
            catch (IllegalArgumentException e) { errors.add("bearing=" + raw); }
        }
        if (msg.has("posture") && !msg.get("posture").isJsonNull()) {
            String raw = BridgeJson.getStr(msg, "posture", "").toUpperCase();
            try { cd.postureMode = CompanionDirector.PostureMode.valueOf(raw); }
            catch (IllegalArgumentException e) { errors.add("posture=" + raw); }
        }
        if (msg.has("attention") && !msg.get("attention").isJsonNull()) {
            String raw = BridgeJson.getStr(msg, "attention", "").toUpperCase();
            try { cd.attentionMode = CompanionDirector.AttentionMode.valueOf(raw); }
            catch (IllegalArgumentException e) { errors.add("attention=" + raw); }
        }
        if (msg.has("loot") && !msg.get("loot").isJsonNull()) {
            String raw = BridgeJson.getStr(msg, "loot", "").toUpperCase();
            try { cd.lootPolicy = CompanionDirector.LootPolicy.valueOf(raw); }
            catch (IllegalArgumentException e) { errors.add("loot=" + raw); }
        }
        if (msg.has("terrain") && !msg.get("terrain").isJsonNull()) {
            String raw = BridgeJson.getStr(msg, "terrain", "").toUpperCase();
            try {
                cd.terrainPolicy = CompanionDirector.TerrainPolicy.valueOf(raw);
                bb.allowHelperBlocks = cd.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
            } catch (IllegalArgumentException e) {
                errors.add("terrain=" + raw);
            }
        }
        if (msg.has("minDist")) cd.orbitMinDist = Math.max(1.8, Math.min(16.0, BridgeJson.getFiniteDouble(msg, "minDist", cd.orbitMinDist)));
        if (msg.has("maxDist")) cd.orbitMaxDist = Math.max(cd.orbitMinDist + 1.0, Math.min(24.0, BridgeJson.getFiniteDouble(msg, "maxDist", cd.orbitMaxDist)));
        if (msg.has("guardYaw")) cd.guardSectorYaw = (float) BridgeJson.getFiniteDouble(msg, "guardYaw", cd.guardSectorYaw);
        return errors;
    }

    private static List<String> applyCompanionDirective(AgentPlayer bot, JsonObject msg) {
        CompanionDirector cd = bot.getController().getCompanion();
        AgentBlackboard bb = bot.getController().getBlackboard();
        List<String> errors = validateAndApplyDirective(cd, bb, msg);
        if (msg.has("target")) {
            Entity t = resolvePerceivedEntity(bot, msg);
            if (t != null && cd.spatialMode == CompanionDirector.SpatialMode.COMPANION_ORBIT) {
                bot.getController().setFollow(t.getUUID(), t.getName().getString(), cd.orbitMinDist, "directive_companion");
            }
        }
        return errors;
    }

    @Nullable
    private static Entity resolvePerceivedEntity(AgentPlayer bot, JsonObject msg) {
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        AgentBlackboard bb = bot.getController().getBlackboard();

        if (msg.has("uuid")) {
            String rawUuid = BridgeJson.getStr(msg, "uuid", "");
            if (!rawUuid.isBlank()) try {
                UUID id = UUID.fromString(rawUuid);
                Entity e = bot.serverLevel().getEntity(id);
                if (e instanceof ServerPlayer sp && tbb.isPlayerPerceivedOrTethered(bot, sp, bb.followTargetUuid)) {
                    return sp;
                }
                if (e instanceof LivingEntity le && TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0) {
                    return le;
                }
            } catch (Exception ignored) {}
        }

        String name = BridgeJson.getStr(msg, "name", BridgeJson.getStr(msg, "target", ""));
        if (!name.isBlank()) {
            ServerPlayer p = bot.getServer().getPlayerList().getPlayerByName(name);
            if (p != null && tbb.isPlayerPerceivedOrTethered(bot, p, bb.followTargetUuid)) {
                return p;
            }
            List<Entity> nearby = bot.serverLevel().getEntities(bot, bot.getBoundingBox().inflate(32.0),
                e -> {
                    if (!e.isAlive()) return false;
                    boolean match = e.getName().getString().equalsIgnoreCase(name)
                        || BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equalsIgnoreCase(name);
                    if (!match) return false;
                    if (e instanceof LivingEntity le) return TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0;
                    return SubjectiveWorldView.hasTrueVisualLine(bot, e.position().add(0, 0.4, 0));
                });
            Entity best = null;
            double bestDist = Double.MAX_VALUE;
            for (Entity e : nearby) {
                double d = bot.distanceToSqr(e);
                if (d < bestDist) {
                    bestDist = d;
                    best = e;
                }
            }
            return best;
        }
        return null;
    }

    private static void applyTacticalIntent(AgentPlayer bot, AgentBlackboard bb, JsonObject obj) {
        long now = System.currentTimeMillis();
        long ttlMs = Math.max(1500L, Math.min(5500L, BridgeJson.getLong(obj, "ttlMs", 4000L)));
        if (obj.has("posture")) {
            String p = BridgeJson.getStr(obj, "posture", "AUTO").toUpperCase();
            if (p.equals("AUTO") || p.equals("PRESS") || p.equals("KITE") || p.equals("BREAKOUT") || p.equals("FEINT") || p.equals("HOLD")) {
                bb.llmPosture = p;
            }
        }
        if (obj.has("riskTolerance")) {
            bb.llmRiskTolerance = Math.max(0.2, Math.min(0.95, BridgeJson.getFiniteDouble(obj, "riskTolerance", bb.llmRiskTolerance)));
        }
        if (obj.has("gambleTollDiscount")) {
            bb.llmGambleDiscount = Math.max(0.3, Math.min(1.0, BridgeJson.getFiniteDouble(obj, "gambleTollDiscount", bb.llmGambleDiscount)));
        }
        if (obj.has("anchorDx") || obj.has("anchorDz")) {
            double dx = Math.max(-12.0, Math.min(12.0, BridgeJson.getFiniteDouble(obj, "anchorDx", 0.0)));
            double dz = Math.max(-12.0, Math.min(12.0, BridgeJson.getFiniteDouble(obj, "anchorDz", 0.0)));
            bb.llmAnchorDx = dx;
            bb.llmAnchorDz = dz;
            bb.llmAnchorWorldPos = (Math.hypot(dx, dz) > 0.25) ? bot.position().add(dx, 0.0, dz) : null;
        }
        if (obj.has("anchorWeight")) {
            bb.llmAnchorWeight = Math.max(0.0, Math.min(1.5, BridgeJson.getFiniteDouble(obj, "anchorWeight", bb.llmAnchorWeight)));
        }
        if (obj.has("aggression")) {
            bb.llmAggression = Math.max(0.0, Math.min(1.0, BridgeJson.getFiniteDouble(obj, "aggression", bb.llmAggression)));
        }
        if (obj.has("spacingBias")) {
            bb.llmSpacingBias = Math.max(-2.0, Math.min(4.0, BridgeJson.getFiniteDouble(obj, "spacingBias", bb.llmSpacingBias)));
        }
        if (obj.has("coverBias")) {
            bb.llmCoverBias = Math.max(0.0, Math.min(1.0, BridgeJson.getFiniteDouble(obj, "coverBias", bb.llmCoverBias)));
        }
        bb.llmPolicyStartMs = now;
        bb.llmPolicyExpireMs = now + ttlMs;
    }

    static GoalContractManager.PredicateSpec parsePredicate(JsonObject o) {
        GoalContractManager.PredicateSpec p = new GoalContractManager.PredicateSpec();
        p.type = BridgeJson.getStr(o, "type", "");
        p.target = BridgeJson.getStr(o, "target", "");
        p.item = BridgeJson.getStr(o, "item", "");
        p.valueStr = BridgeJson.getStr(o, "valueStr", "");
        p.radius = BridgeJson.getFiniteDouble(o, "radius", p.radius);
        p.value = BridgeJson.getFiniteDouble(o, "value", p.value);
        p.minValue = BridgeJson.getFiniteDouble(o, "minValue", p.minValue);
        p.x = BridgeJson.getInt(o, "x", 0);
        p.y = BridgeJson.getInt(o, "y", 0);
        p.z = BridgeJson.getInt(o, "z", 0);
        return p;
    }
}
