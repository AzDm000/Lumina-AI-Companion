package com.lumina.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Localhost NDJSON TCP bridge connecting LuminaAgent (body) to the external Node.js DeepSeek-Flash Brain Service.
 * Enforces hard code-level privilege separation via server-issued ephemeral adminTurnIds.
 */
public final class BridgeServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new Gson();

    private static volatile MinecraftServer serverRef;
    private static volatile boolean running = false;
    private static ServerSocket serverSocket;
    private static Thread acceptThread;

    private static final List<ClientSession> SESSIONS = new CopyOnWriteArrayList<>();
    /** Server-issued ephemeral admin turn tokens (token -> expiryMs). Never issued for non-admin chat! */
    private static final Map<String, Long> VALID_ADMIN_TURNS = new ConcurrentHashMap<>();

    private static final class ClientSession {
        final Socket socket;
        final BufferedWriter out;
        volatile boolean authed = false;

        ClientSession(Socket socket, BufferedWriter out) {
            this.socket = socket;
            this.out = out;
        }

        synchronized void send(JsonObject obj) {
            if (!authed || socket.isClosed()) return;
            try {
                out.write(GSON.toJson(obj));
                out.newLine();
                out.flush();
            } catch (IOException e) {
                closeQuietly();
            }
        }

        void closeQuietly() {
            SESSIONS.remove(this);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private BridgeServer() {}

    public static void start(MinecraftServer server) {
        serverRef = server;
        if (running) return;
        running = true;
        AgentConfig cfg = AgentConfig.get();

        acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(cfg.bridgePort, 4, InetAddress.getByName(cfg.bridgeBind));
                LOGGER.info("[LuminaAgent] Brain bridge listening on {}:{}", cfg.bridgeBind, cfg.bridgePort);
                while (running) {
                    Socket client = serverSocket.accept();
                    Thread reader = new Thread(() -> handleClient(client), "LuminaAgent-BridgeClient");
                    reader.setDaemon(true);
                    reader.start();
                }
            } catch (IOException e) {
                if (running) {
                    LOGGER.error("[LuminaAgent] Bridge accept loop error", e);
                }
            }
        }, "LuminaAgent-BridgeAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public static void stop() {
        running = false;
        for (ClientSession s : SESSIONS) {
            s.closeQuietly();
        }
        SESSIONS.clear();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
    }

    public static int getConnectedBrainCount() {
        int c = 0;
        for (ClientSession s : SESSIONS) {
            if (s.authed) c++;
        }
        return c;
    }

    private static void handleClient(Socket socket) {
        ClientSession session = null;
        try (
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
        ) {
            session = new ClientSession(socket, out);
            String line;
            while (running && (line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonObject msg;
                try {
                    msg = JsonParser.parseString(line).getAsJsonObject();
                } catch (Exception e) {
                    continue;
                }
                String type = msg.has("type") ? msg.get("type").getAsString() : "";
                if (!session.authed) {
                    if ("auth".equals(type) && msg.has("token")
                        && AgentConfig.get().bridgeToken.equals(msg.get("token").getAsString())) {
                        session.authed = true;
                        SESSIONS.add(session);
                        JsonObject ok = new JsonObject();
                        ok.addProperty("type", "auth_ok");
                        ok.addProperty("botName", AgentConfig.get().botName);
                        ok.addProperty("online", AgentLifecycleManager.isOnline());
                        session.send(ok);
                        LOGGER.info("[LuminaAgent] Brain Service authenticated from {}", socket.getRemoteSocketAddress());
                    } else {
                        socket.close();
                        return;
                    }
                    continue;
                }

                // Dispatch authenticated command onto MC server thread
                final ClientSession finalSession = session;
                MinecraftServer srv = serverRef;
                if (srv != null) {
                    srv.execute(() -> handleCommand(srv, finalSession, type, msg));
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (session != null) session.closeQuietly();
        }
    }

    private static void handleCommand(MinecraftServer server, ClientSession session, String type, JsonObject msg) {
        if ("get_state".equals(type)) {
            session.send(buildStateSnapshot(server));
            return;
        }

        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.isRemoved()) {
            sendCmdResult(session, msg, false, "Deepseek is currently sleeping/offline");
            return;
        }

        switch (type) {
            case "say" -> {
                String text = getStr(msg, "text", "");
                if (!text.isBlank()) {
                    AgentLifecycleManager.broadcastBotChat(server, text);
                    sendCmdResult(session, msg, true, "said");
                }
            }
            case "goto" -> {
                int x = getInt(msg, "x", bot.blockPosition().getX());
                int y = getInt(msg, "y", bot.blockPosition().getY());
                int z = getInt(msg, "z", bot.blockPosition().getZ());
                double dist = msg.has("distance") ? msg.get("distance").getAsDouble() : 1.8;
                bot.getController().setGoto(new BlockPos(x, y, z), dist, getStr(msg, "reason", "brain_goto"));
                sendCmdResult(session, msg, true, "moving_to_" + x + "_" + y + "_" + z);
            }
            case "follow" -> {
                Entity target = resolveEntity(bot, msg);
                if (target == null) {
                    sendCmdResult(session, msg, false, "target_not_found");
                    return;
                }
                double dist = msg.has("distance") ? msg.get("distance").getAsDouble() : 2.8;
                bot.getController().setFollow(target.getUUID(), target.getName().getString(), dist, getStr(msg, "reason", "brain_follow"));
                sendCmdResult(session, msg, true, "following_" + target.getName().getString());
            }
            case "update_blackboard" -> {
                AgentBlackboard bb = bot.getController().getBlackboard();
                if (msg.has("clearFollow") && msg.get("clearFollow").getAsBoolean()) {
                    bb.followTargetName = null;
                    bb.followTargetUuid = null;
                    bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
                    bb.interactPlayerName = null;
                    bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 45_000L;
                }
                if (msg.has("followTarget")) {
                    String ft = getStr(msg, "followTarget", "");
                    if (ft.isBlank()) {
                        bb.followTargetName = null;
                        bb.followTargetUuid = null;
                        bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
                        bb.interactPlayerName = null;
                        bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 45_000L;
                    } else {
                        bb.followTargetName = ft;
                        bb.suppressSoftFollowUntilMs = 0L;
                        ServerPlayer sp = server.getPlayerList().getPlayerByName(ft);
                        bb.followTargetUuid = sp != null ? sp.getUUID() : null;
                        if (sp != null) bot.getController().forgiveEntity(sp.getUUID());
                        if (bot.isPassenger()) bot.stopRiding();
                    }
                }
                if (msg.has("followDistance")) {
                    bb.followDistance = Math.max(1.8, msg.get("followDistance").getAsDouble());
                }
                if (msg.has("huntMode")) {
                    String hm = getStr(msg, "huntMode", "RETALIATE_ONLY").toUpperCase();
                    try {
                        bb.huntMode = AgentBlackboard.HuntMode.valueOf(hm);
                    } catch (IllegalArgumentException ignored) {}
                }
                if (msg.has("huntTypes") && msg.get("huntTypes").isJsonArray()) {
                    bb.huntTypes.clear();
                    for (var el : msg.getAsJsonArray("huntTypes")) {
                        if (!el.isJsonNull()) bb.huntTypes.add(el.getAsString().toLowerCase());
                    }
                }
                if (msg.has("clearGoto") && msg.get("clearGoto").getAsBoolean()) {
                    bb.gotoPos = null;
                }
                if (msg.has("clearAttack") && msg.get("clearAttack").getAsBoolean()) {
                    bot.getController().forgiveEntity(null);
                }
                if (msg.has("attackTarget")) {
                    String atkName = getStr(msg, "attackTarget", "");
                    if (!atkName.isBlank()) {
                        ServerPlayer sp = server.getPlayerList().getPlayerByName(atkName);
                        if (sp != null && sp != bot && sp.isAlive() && sp.level() == bot.level()) {
                            bb.followTargetName = null;
                            bb.followTargetUuid = null;
                            bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 60_000L;
                            bb.explicitAttackUuid = sp.getUUID();
                            bot.getController().getTacticalBlackboard().markExplicitHostile(bot, sp);
                        }
                    }
                }
                if (msg.has("forgiveTarget")) {
                    String name = getStr(msg, "forgiveTarget", "");
                    if (!name.isBlank()) {
                        ServerPlayer sp = server.getPlayerList().getPlayerByName(name);
                        if (sp != null) bot.getController().forgiveEntity(sp.getUUID());
                    }
                }
                if (msg.has("riskTolerance")) {
                    bb.llmRiskTolerance = Math.max(0.2, Math.min(0.95, msg.get("riskTolerance").getAsDouble()));
                    bb.llmPolicyStartMs = System.currentTimeMillis();
                    bb.llmPolicyExpireMs = bb.llmPolicyStartMs + 4_000L;
                }
                if (msg.has("posture")) {
                    bb.llmPosture = getStr(msg, "posture", "AUTO").toUpperCase();
                    bb.llmPolicyStartMs = System.currentTimeMillis();
                    bb.llmPolicyExpireMs = bb.llmPolicyStartMs + 4_000L;
                }
                if (msg.has("gambleTollDiscount")) {
                    bb.llmGambleDiscount = Math.max(0.3, Math.min(1.0, msg.get("gambleTollDiscount").getAsDouble()));
                    bb.llmPolicyStartMs = System.currentTimeMillis();
                    bb.llmPolicyExpireMs = bb.llmPolicyStartMs + 3_000L;
                }
                if (msg.has("tactical_intent") && msg.get("tactical_intent").isJsonObject()) {
                    applyTacticalIntent(bb, msg.getAsJsonObject("tactical_intent"));
                }
                if (msg.has("playerHistoryMod") && msg.has("playerName")) {
                    bot.getController().getTacticalBlackboard().setPlayerHistoryMod(
                        getStr(msg, "playerName", ""), msg.get("playerHistoryMod").getAsDouble()
                    );
                }
                if (msg.has("wSurvival")) bb.wSurvival = clampWeight(msg.get("wSurvival").getAsDouble());
                if (msg.has("wCombat")) bb.wCombat = clampWeight(msg.get("wCombat").getAsDouble());
                if (msg.has("wFollow")) bb.wFollow = clampWeight(msg.get("wFollow").getAsDouble());
                if (msg.has("wTask")) bb.wTask = clampWeight(msg.get("wTask").getAsDouble());
                if (msg.has("retreatHp")) bb.retreatHp = (float) Math.max(0.0, Math.min(18.0, msg.get("retreatHp").getAsDouble()));
                if (msg.has("acceptableHpAfterFall")) bb.acceptableHpAfterFall = (float) Math.max(1.0, Math.min(20.0, msg.get("acceptableHpAfterFall").getAsDouble()));
                if (msg.has("autoBoatCrossing")) bb.autoBoatCrossing = msg.get("autoBoatCrossing").getAsBoolean();
                if (msg.has("allowHelperBlocks")) bb.allowHelperBlocks = msg.get("allowHelperBlocks").getAsBoolean();
                if (msg.has("searchArea")) {
                    boolean active = msg.get("searchArea").getAsBoolean();
                    bb.searchActive = active;
                    if (active) {
                        bb.searchCenter = bot.blockPosition();
                        bb.searchRadius = msg.has("searchRadius") ? Math.max(8.0, Math.min(40.0, msg.get("searchRadius").getAsDouble())) : 24.0;
                    }
                }
                sendCmdResult(session, msg, true, "blackboard_updated");
            }
            case "register_goal" -> {
                GoalContractManager.GoalContract g = new GoalContractManager.GoalContract();
                g.id = getStr(msg, "goalId", "goal_" + System.currentTimeMillis());
                g.priority = getInt(msg, "priority", 15);
                g.desc = getStr(msg, "desc", "");
                g.maxSec = getInt(msg, "maxSec", 90);
                g.autoStopOnResolve = !msg.has("autoStopOnResolve") || msg.get("autoStopOnResolve").getAsBoolean();
                g.onSuccessHint = getStr(msg, "onSuccessHint", "");
                g.onAbortHint = getStr(msg, "onAbortHint", "");
                if (msg.has("successWhen") && msg.get("successWhen").isJsonObject()) {
                    g.successWhen = parsePredicate(msg.getAsJsonObject("successWhen"));
                }
                if (msg.has("abortWhen") && msg.get("abortWhen").isJsonObject()) {
                    g.abortWhen = parsePredicate(msg.getAsJsonObject("abortWhen"));
                }
                bot.getController().getGoalContracts().register(bot, g);
                sendCmdResult(session, msg, true, "goal_registered:" + g.id);
            }
            case "cancel_goal" -> {
                String gid = getStr(msg, "goalId", "*");
                boolean ok = bot.getController().getGoalContracts().cancel(gid);
                sendCmdResult(session, msg, ok, ok ? "goal_cancelled:" + gid : "goal_not_found:" + gid);
            }
            case "find_blocks" -> {
                String query = getStr(msg, "query", "");
                int radius = getInt(msg, "radius", 16);
                int maxResults = getInt(msg, "maxResults", 10);
                JsonObject scan = BlockScanner.findBlocksByType(bot.serverLevel(), bot.blockPosition(), query, radius, maxResults);
                JsonObject res = new JsonObject();
                res.addProperty("type", "scan_result");
                if (msg.has("id")) res.add("id", msg.get("id"));
                res.addProperty("mode", "find_blocks");
                res.add("data", scan);
                session.send(res);
            }
            case "scan_surface" -> {
                int radius = getInt(msg, "radius", 8);
                JsonObject scan = BlockScanner.scanSurfaceArea(bot.serverLevel(), bot.blockPosition(), radius);
                JsonObject res = new JsonObject();
                res.addProperty("type", "scan_result");
                if (msg.has("id")) res.add("id", msg.get("id"));
                res.addProperty("mode", "scan_surface");
                res.add("data", scan);
                session.send(res);
            }
            case "attack" -> {
                Entity target = resolveEntity(bot, msg);
                if (target == null || target == bot) {
                    sendCmdResult(session, msg, false, "attack_target_not_found");
                    return;
                }
                bot.getController().setAttack(target.getUUID(), getStr(msg, "reason", "brain_attack"));
                sendCmdResult(session, msg, true, "attacking_" + target.getName().getString());
            }
            case "tactical_intent" -> {
                applyTacticalIntent(bot.getController().getBlackboard(), msg);
                sendCmdResult(session, msg, true, "tactical_intent_applied");
            }
            case "stop" -> {
                bot.getController().stopAll("brain_stop");
                sendCmdResult(session, msg, true, "stopped");
            }
            case "break_block" -> {
                BlockPos pos = new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0));
                bot.getController().setBreakBlock(pos, getStr(msg, "reason", "brain_break"));
                sendCmdResult(session, msg, true, "breaking_" + pos.toShortString());
            }
            case "place_block" -> {
                BlockPos pos = new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0));
                String item = getStr(msg, "item", "");
                bot.getController().setPlaceBlock(pos, item.isBlank() ? null : item, getStr(msg, "reason", "brain_place"));
                sendCmdResult(session, msg, true, "placing_" + pos.toShortString());
            }
            case "interact_block" -> {
                BlockPos pos = new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0));
                bot.getController().setInteractBlock(pos, getStr(msg, "reason", "brain_interact"));
                sendCmdResult(session, msg, true, "interacting_" + pos.toShortString());
            }
            case "drop_item" -> {
                String item = getStr(msg, "item", "");
                boolean dropAll = msg.has("dropAll") && msg.get("dropAll").getAsBoolean();
                java.util.List<String> keep = new java.util.ArrayList<>();
                if (msg.has("keep") && msg.get("keep").isJsonArray()) {
                    for (var el : msg.getAsJsonArray("keep")) {
                        if (!el.isJsonNull()) keep.add(el.getAsString());
                    }
                }
                int dropped = InventoryManager.dropItems(bot, item, keep, dropAll);
                sendCmdResult(session, msg, dropped > 0, dropped > 0 ? "dropped_" + dropped + "_stacks" : "no_matching_items_to_drop");
            }
            case "use_item" -> {
                String item = getStr(msg, "item", "");
                int count = getInt(msg, "count", 1);
                BlockPos targetPos = (msg.has("x") && msg.has("y") && msg.has("z"))
                    ? new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0))
                    : null;
                String outcome = bot.getController().useItemByKeyword(item, targetPos, count);
                boolean ok = outcome.startsWith("used_") || outcome.startsWith("ate_") || outcome.startsWith("approaching_");
                sendCmdResult(session, msg, ok, outcome);
            }
            case "pillar_up" -> {
                int height = getInt(msg, "height", 3);
                String item = getStr(msg, "item", "");
                bot.getController().setPillarUp(height, item.isBlank() ? null : item, getStr(msg, "reason", "brain_pillar"));
                sendCmdResult(session, msg, true, "pillaring_" + height);
            }
            case "ride_entity" -> {
                Entity vehicle = resolveEntity(bot, msg);
                boolean ok = vehicle != null && bot.getController().rideEntity(vehicle);
                sendCmdResult(session, msg, ok, ok ? "riding_" + vehicle.getType().toShortString() : "ride_failed");
            }
            case "dismount" -> {
                bot.getController().dismount();
                sendCmdResult(session, msg, true, "dismounted");
            }
            case "set_gamemode" -> {
                // Deepseek is allowed to toggle her own survival/creative mode freely
                String gmStr = getStr(msg, "mode", "survival");
                GameType gm = "creative".equalsIgnoreCase(gmStr) ? GameType.CREATIVE : GameType.SURVIVAL;
                bot.setGameMode(gm);
                sendCmdResult(session, msg, true, "gamemode_" + gm.getName());
            }
            case "run_command" -> {
                // HARD PRIVILEGE GATE: strictly requires a valid server-issued adminTurnId!
                String adminTurnId = getStr(msg, "adminTurnId", "");
                String cmd = getStr(msg, "command", "").trim();
                if (!consumeOrValidateAdminTurn(adminTurnId)) {
                    LOGGER.warn("[LuminaAgent] BLOCKED unauthorized run_command attempt: '{}'", cmd);
                    sendCmdResult(session, msg, false, "DENIED: non-admin context cannot execute commands");
                    return;
                }
                if (cmd.startsWith("/")) cmd = cmd.substring(1);
                if (cmd.isBlank()) {
                    sendCmdResult(session, msg, false, "empty_command");
                    return;
                }
                try {
                    server.getCommands().performPrefixedCommand(
                        server.createCommandSourceStack()
                            .withLevel(bot.serverLevel())
                            .withEntity(bot)
                            .withPosition(bot.position())
                            .withRotation(bot.getRotationVector()),
                        cmd
                    );
                    LOGGER.info("[LuminaAgent] Executed admin-authorized command via {}: /{}", bot.getGameProfile().getName(), cmd);
                    sendCmdResult(session, msg, true, "executed");
                } catch (Exception e) {
                    sendCmdResult(session, msg, false, "error: " + e.getMessage());
                }
            }
            default -> sendCmdResult(session, msg, false, "unknown_type_" + type);
        }
    }

    @Nullable
    private static Entity resolveEntity(AgentPlayer bot, JsonObject msg) {
        if (msg.has("uuid")) {
            try {
                UUID id = UUID.fromString(msg.get("uuid").getAsString());
                Entity e = bot.serverLevel().getEntity(id);
                if (e != null) return e;
            } catch (Exception ignored) {}
        }
        String name = getStr(msg, "name", "");
        if (!name.isBlank()) {
            // Check players first
            ServerPlayer p = bot.getServer().getPlayerList().getPlayerByName(name);
            if (p != null && p.level() == bot.level()) return p;
            // Nearest matching entity within 32 blocks
            List<Entity> nearby = bot.serverLevel().getEntities(bot, bot.getBoundingBox().inflate(32.0),
                e -> e.isAlive() && (e.getName().getString().equalsIgnoreCase(name)
                    || BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equalsIgnoreCase(name)));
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

    public static void emitChatEvent(ServerPlayer sender, String message, boolean isAdminCommand) {
        if (SESSIONS.isEmpty()) return;
        boolean isAdmin = CompatBridge.isAdmin(sender);
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "chat");
        ev.addProperty("senderName", sender.getGameProfile().getName());
        ev.addProperty("senderUuid", sender.getUUID().toString());
        ev.addProperty("isAdmin", isAdmin);
        ev.addProperty("channel", isAdminCommand ? "admin_cmd" : "public");
        ev.addProperty("message", message);

        AgentPlayer bot = AgentLifecycleManager.getBot();
        double dist = (bot != null && bot.level() == sender.level()) ? bot.distanceTo(sender) : -1.0;
        ev.addProperty("distance", Math.round(dist * 10.0) / 10.0);

        // Activate INTERACT_WITH_PLAYER primary intent when a player speaks nearby or addresses Deepseek
        if (bot != null && (isAdminCommand || (dist >= 0 && dist <= 16.0)
            || message.toLowerCase().contains("deepseek") || message.contains("肥鱼"))) {
            bot.getController().onPlayerInteracted(sender.getGameProfile().getName());
        }

        // Issue a short-lived adminTurnId ONLY when sender is a verified Admin
        if (isAdmin) {
            pruneExpiredAdminTurns();
            String turnId = UUID.randomUUID().toString();
            VALID_ADMIN_TURNS.put(turnId, System.currentTimeMillis() + 30_000L);
            ev.addProperty("adminTurnId", turnId);
        }

        if (bot != null) {
            ev.add("state", buildStateSnapshot(sender.getServer()));
        }
        broadcast(ev);
    }

    public static void emitDamageEvent(AgentPlayer bot, @Nullable Entity attacker, String damageType, float amount, @Nullable PlayerSabotageTracker.WorldEdit indirectCulprit) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "damage");
        ev.addProperty("damageType", damageType);
        ev.addProperty("amount", amount);
        ev.addProperty("hp", bot.getHealth());
        if (attacker != null) {
            ev.addProperty("attackerName", attacker.getName().getString());
            ev.addProperty("attackerUuid", attacker.getUUID().toString());
            ev.addProperty("attackerType", BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()).getPath());
        } else if (indirectCulprit != null) {
            ev.addProperty("indirectCulpritName", indirectCulprit.playerName());
            ev.addProperty("indirectCulpritUuid", indirectCulprit.playerUuid().toString());
            ev.addProperty("indirectAction", indirectCulprit.action() + ":" + indirectCulprit.detail());
        }
        broadcast(ev);
    }

    public static void emitSabotageEvent(AgentPlayer bot, String playerName, String playerUuid, String description, BlockPos pos) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "sabotage");
        ev.addProperty("playerName", playerName);
        ev.addProperty("playerUuid", playerUuid);
        ev.addProperty("description", description);
        ev.addProperty("x", pos.getX());
        ev.addProperty("y", pos.getY());
        ev.addProperty("z", pos.getZ());
        broadcast(ev);
    }

    public static void emitDeathEvent(AgentPlayer bot, String damageType, @Nullable Entity killer) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "death");
        ev.addProperty("damageType", damageType);
        if (killer != null) {
            ev.addProperty("killerName", killer.getName().getString());
        }
        broadcast(ev);
    }

    public static void emitKillEvent(AgentPlayer bot, String victimName, boolean isPlayer, String damageType) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "kill");
        ev.addProperty("victimName", victimName);
        ev.addProperty("isPlayer", isPlayer);
        ev.addProperty("damageType", damageType);
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitActionEvent(AgentPlayer bot, String event, String detail) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "action");
        ev.addProperty("event", event);
        ev.addProperty("detail", detail);
        broadcast(ev);
    }

    public static void emitLifecycleEvent(String state, String reason) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "lifecycle");
        ev.addProperty("state", state);
        ev.addProperty("reason", reason);
        broadcast(ev);
    }

    public static void emitGoalResolvedEvent(AgentPlayer bot, String id, String desc, String status, String reason, String hint) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "goal_resolved");
        ev.addProperty("goalId", id);
        ev.addProperty("desc", desc);
        ev.addProperty("status", status);
        ev.addProperty("reason", reason);
        ev.addProperty("hint", hint);
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitDimensionSwitchHint(AgentPlayer bot, String playerName, String myDim, String targetDim, @Nullable BlockPos nearestPortal) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "follow_dimension_changed");
        ev.addProperty("playerName", playerName);
        ev.addProperty("myDim", myDim);
        ev.addProperty("targetDim", targetDim);
        if (nearestPortal != null) {
            ev.addProperty("portalX", nearestPortal.getX());
            ev.addProperty("portalY", nearestPortal.getY());
            ev.addProperty("portalZ", nearestPortal.getZ());
        }
        broadcast(ev);
    }

    public static JsonObject buildStateSnapshot(MinecraftServer server) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "state");
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.isRemoved()) {
            root.addProperty("online", false);
            return root;
        }
        root.addProperty("online", true);
        root.addProperty("dimension", bot.serverLevel().dimension().location().toString());
        root.addProperty("x", Math.round(bot.getX() * 10.0) / 10.0);
        root.addProperty("y", Math.round(bot.getY() * 10.0) / 10.0);
        root.addProperty("z", Math.round(bot.getZ() * 10.0) / 10.0);
        root.addProperty("hp", Math.round(bot.getHealth() * 10.0) / 10.0);
        root.addProperty("maxHp", bot.getMaxHealth());
        root.addProperty("food", bot.getFoodData().getFoodLevel());
        root.addProperty("gameMode", bot.gameMode.getGameModeForPlayer().getName());
        root.addProperty("goal", bot.getController().getGoalName());
        root.addProperty("riding", bot.isPassenger() ? bot.getVehicle().getType().toShortString() : "");
        AgentBlackboard bb = bot.getController().getBlackboard();
        root.addProperty("followTarget", bb.followTargetName != null ? bb.followTargetName : "");
        root.addProperty("huntMode", bb.huntMode.name());
        root.addProperty("primaryIntent", bb.primaryIntent.name());
        root.add("activeGoals", bot.getController().getGoalContracts().toJsonSummary());
        root.addProperty("solidBlocks", bot.getController().countSolidBlocksInHotbar());
        root.addProperty("hasFood", bot.getController().findEdibleSlot() >= 0);

        // Hotbar summary
        JsonArray hotbar = new JsonArray();
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (!st.isEmpty()) {
                JsonObject item = new JsonObject();
                item.addProperty("slot", i);
                item.addProperty("id", BuiltInRegistries.ITEM.getKey(st.getItem()).getPath());
                item.addProperty("count", st.getCount());
                hotbar.add(item);
            }
        }
        root.add("hotbar", hotbar);

        // Compact full inventory + armor summary so Brain sees everything Deepseek carries
        JsonObject allInv = new JsonObject();
        for (var entry : InventoryManager.summarizeAllItems(bot).entrySet()) {
            allInv.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("inventory", allInv);

        // Nearby visible entities (no X-ray through solid buildings/caves!)
        JsonArray entities = new JsonArray();
        List<Entity> nearby = bot.serverLevel().getEntities(bot, bot.getBoundingBox().inflate(24.0, 10.0, 24.0),
            e -> {
                if (!e.isAlive()) return false;
                if (!(e instanceof LivingEntity || e instanceof AbstractBoat || e instanceof AbstractMinecart)) return false;
                double d = bot.distanceTo(e);
                if (e instanceof ServerPlayer) return d <= 10.0 || bot.hasLineOfSight(e);
                return d <= 5.0 || bot.hasLineOfSight(e);
            });
        nearby.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        int limit = Math.min(nearby.size(), 16);
        for (int i = 0; i < limit; i++) {
            Entity e = nearby.get(i);
            JsonObject eo = new JsonObject();
            eo.addProperty("uuid", e.getUUID().toString());
            eo.addProperty("name", e.getName().getString());
            eo.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath());
            eo.addProperty("dist", Math.round(bot.distanceTo(e) * 10.0) / 10.0);
            eo.addProperty("x", Math.round(e.getX()));
            eo.addProperty("y", Math.round(e.getY()));
            eo.addProperty("z", Math.round(e.getZ()));
            if (e instanceof ServerPlayer sp) {
                eo.addProperty("isPlayer", true);
                eo.addProperty("isAdmin", CompatBridge.isAdmin(sp));
            }
            if (e instanceof LivingEntity le) {
                // Symmetric info: emit observed hpBand ("healthy"/"hurt"/"critical") + opponent habits, NEVER raw le.getHealth()!
                TacticalBlackboard.EntityBelief belief = bot.getController().getTacticalBlackboard().getBelief(le.getUUID());
                if (belief != null) {
                    eo.addProperty("hpBand", belief.estimatedHpBand());
                    if (e instanceof ServerPlayer && belief.habits.samples >= 6) {
                        eo.addProperty("habits", belief.habits.toCompactSummary());
                    }
                } else {
                    eo.addProperty("hpBand", "healthy");
                }
                ItemStack main = le.getMainHandItem();
                if (!main.isEmpty()) {
                    eo.addProperty("mainHand", BuiltInRegistries.ITEM.getKey(main.getItem()).getPath());
                }
                if (le.isCrouching()) eo.addProperty("crouching", true);
                if (le.swinging) eo.addProperty("swinging", true);
                if (le.isUsingItem() && !le.getUseItem().isEmpty()) {
                    eo.addProperty("usingItem", BuiltInRegistries.ITEM.getKey(le.getUseItem().getItem()).getPath());
                }
                if (le.isPassenger() && le.getVehicle() != null) {
                    eo.addProperty("riding", BuiltInRegistries.ENTITY_TYPE.getKey(le.getVehicle().getType()).getPath());
                }
                // Check if entity is looking roughly at Deepseek
                Vec3 look = le.getLookAngle();
                Vec3 toBot = bot.getEyePosition().subtract(le.getEyePosition());
                double len = toBot.length();
                if (len > 0.2 && len < 16.0 && look.dot(toBot.scale(1.0 / len)) > 0.88) {
                    eo.addProperty("lookingAtMe", true);
                }
                if (le instanceof Mob mob && mob.getTarget() != null) {
                    eo.addProperty("targeting", mob.getTarget().getName().getString());
                }
                if (le instanceof Creeper creeper && creeper.getSwellDir() > 0) {
                    eo.addProperty("creeperSwelling", true);
                }
            }
            if (e instanceof AbstractBoat || e instanceof AbstractMinecart || e instanceof AbstractHorse) {
                eo.addProperty("rideable", true);
            }
            entities.add(eo);
        }
        root.add("nearby", entities);

        // Nearby dropped items (ItemEntity within 16 blocks, up to 10 nearest)
        JsonArray dropped = new JsonArray();
        List<ItemEntity> items = bot.serverLevel().getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(16.0),
            e -> e.isAlive() && !e.getItem().isEmpty()
        );
        items.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        int itemLimit = Math.min(items.size(), 10);
        for (int i = 0; i < itemLimit; i++) {
            ItemEntity ie = items.get(i);
            JsonObject io = new JsonObject();
            io.addProperty("item", BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).getPath());
            io.addProperty("count", ie.getItem().getCount());
            io.addProperty("dist", Math.round(bot.distanceTo(ie) * 10.0) / 10.0);
            io.addProperty("x", Math.round(ie.getX()));
            io.addProperty("y", Math.round(ie.getY()));
            io.addProperty("z", Math.round(ie.getZ()));
            dropped.add(io);
        }
        root.add("droppedItems", dropped);

        // Compact 11x11 Egocentric Spatial Grid + Offhand + Combat Stance/Intent + Macro 1vN Tactical Views
        root.addProperty("offhand", bot.getOffhandItem().isEmpty()
            ? "none"
            : BuiltInRegistries.ITEM.getKey(bot.getOffhandItem().getItem()).getPath());
        root.addProperty("combatStance", bot.getController().getTacticalCombat().getCurrentStance().name());
        root.addProperty("opponentIntent", bot.getController().getTacticalCombat().getCurrentIntent().name());
        root.addProperty("encirclement", Math.round(bot.getController().getTacticalCombat().getEncirclementIndex() * 100.0) / 100.0);
        root.addProperty("blindRatio", Math.round(bot.getController().getTacticalBlackboard().getBlindRatio() * 100.0) / 100.0);
        root.addProperty("weakestDir", bot.getController().getTacticalCombat().getWeakestDirectionName());
        root.addProperty("llmPosture", bb.effectivePosture());
        root.addProperty("egocentricGrid", TacticalCombatSystem.buildEgocentricGrid(bot, bot.getController().getActiveCombatEntity()));
        return root;
    }

    private static void applyTacticalIntent(AgentBlackboard bb, JsonObject obj) {
        long now = System.currentTimeMillis();
        long ttlMs = obj.has("ttlMs") ? Math.max(1500L, Math.min(5500L, obj.get("ttlMs").getAsLong())) : 4000L;
        if (obj.has("posture")) {
            String p = getStr(obj, "posture", "AUTO").toUpperCase();
            if (p.equals("AUTO") || p.equals("PRESS") || p.equals("KITE") || p.equals("BREAKOUT") || p.equals("FEINT") || p.equals("HOLD")) {
                bb.llmPosture = p;
            }
        }
        if (obj.has("riskTolerance")) {
            bb.llmRiskTolerance = Math.max(0.2, Math.min(0.95, obj.get("riskTolerance").getAsDouble()));
        }
        if (obj.has("gambleTollDiscount")) {
            bb.llmGambleDiscount = Math.max(0.3, Math.min(1.0, obj.get("gambleTollDiscount").getAsDouble()));
        }
        if (obj.has("anchorDx")) {
            bb.llmAnchorDx = Math.max(-12.0, Math.min(12.0, obj.get("anchorDx").getAsDouble()));
        }
        if (obj.has("anchorDz")) {
            bb.llmAnchorDz = Math.max(-12.0, Math.min(12.0, obj.get("anchorDz").getAsDouble()));
        }
        if (obj.has("anchorWeight")) {
            bb.llmAnchorWeight = Math.max(0.0, Math.min(1.5, obj.get("anchorWeight").getAsDouble()));
        }
        if (obj.has("aggression")) {
            bb.llmAggression = Math.max(0.0, Math.min(1.0, obj.get("aggression").getAsDouble()));
        }
        if (obj.has("spacingBias")) {
            bb.llmSpacingBias = Math.max(-2.0, Math.min(4.0, obj.get("spacingBias").getAsDouble()));
        }
        if (obj.has("coverBias")) {
            bb.llmCoverBias = Math.max(0.0, Math.min(1.0, obj.get("coverBias").getAsDouble()));
        }
        bb.llmPolicyStartMs = now;
        bb.llmPolicyExpireMs = now + ttlMs;
    }

    private static boolean consumeOrValidateAdminTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) return false;
        Long expiry = VALID_ADMIN_TURNS.get(turnId);
        if (expiry == null) return false;
        if (System.currentTimeMillis() > expiry) {
            VALID_ADMIN_TURNS.remove(turnId);
            return false;
        }
        return true;
    }

    private static void pruneExpiredAdminTurns() {
        long now = System.currentTimeMillis();
        VALID_ADMIN_TURNS.entrySet().removeIf(e -> e.getValue() < now);
    }

    private static void sendCmdResult(ClientSession session, JsonObject req, boolean ok, String detail) {
        JsonObject res = new JsonObject();
        res.addProperty("type", "cmd_result");
        if (req.has("id")) res.add("id", req.get("id"));
        res.addProperty("ok", ok);
        res.addProperty("detail", detail);
        session.send(res);
    }

    private static void broadcast(JsonObject obj) {
        for (ClientSession s : SESSIONS) {
            s.send(obj);
        }
    }

    private static String getStr(JsonObject obj, String key, String def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : def;
    }

    private static int getInt(JsonObject obj, String key, int def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : def;
    }

    private static double clampWeight(double v) {
        return Math.max(0.0, Math.min(3.0, v));
    }

    private static GoalContractManager.PredicateSpec parsePredicate(JsonObject o) {
        GoalContractManager.PredicateSpec p = new GoalContractManager.PredicateSpec();
        p.type = getStr(o, "type", "");
        p.target = getStr(o, "target", "");
        p.item = getStr(o, "item", "");
        p.valueStr = getStr(o, "valueStr", "");
        if (o.has("radius") && !o.get("radius").isJsonNull()) p.radius = o.get("radius").getAsDouble();
        if (o.has("value") && !o.get("value").isJsonNull()) p.value = o.get("value").getAsDouble();
        p.x = getInt(o, "x", 0);
        p.y = getInt(o, "y", 0);
        p.z = getInt(o, "z", 0);
        return p;
    }
}
