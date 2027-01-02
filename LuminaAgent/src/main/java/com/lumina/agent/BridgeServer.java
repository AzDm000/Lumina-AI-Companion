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
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asynchronous Non-Blocking NDJSON TCP Bridge Facade (v3.0 Modular):
 * Delegates framing/JSON parsing to {@link BridgeJson}, security/epoch/allowlist fencing to {@link BridgeAuthGuard},
 * per-client socket I/O to {@link BridgeSession}, state serialization to {@link BridgeStateSnapshotBuilder},
 * and command dispatch to {@link BridgeCommandRouter}.
 */
public final class BridgeServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

    private static volatile MinecraftServer serverRef;
    private static volatile boolean running = false;
    private static ServerSocket serverSocket;
    private static Thread acceptThread;

    private static final List<BridgeSession> SESSIONS = new CopyOnWriteArrayList<>();
    private static final int MAX_CONCURRENT_SESSIONS = 4;
    private static final int MAX_URGENT_QUEUE_SIZE = 128;
    private static final int MAX_BUDGETED_QUEUE_SIZE = 256;
    private static final int MAX_URGENT_PER_TICK = 24;
    private static final int AUTH_TIMEOUT_MS = 10_000;
    private static final long SLOW_OP_WARN_MS = 20L;

    static final int MAX_LINE_CHARS = BridgeJson.MAX_LINE_CHARS;
    static final double MAX_HEAVY_COST_PER_TICK = BridgeAuthGuard.MAX_HEAVY_COST_PER_TICK;
    static final long TICK_COMMAND_BUDGET_NS = BridgeAuthGuard.TICK_COMMAND_BUDGET_NS;
    static final long SNAPSHOT_CACHE_TTL_MS = BridgeStateSnapshotBuilder.SNAPSHOT_CACHE_TTL_MS;

    private static final AtomicLong LIFE_EPOCH = new AtomicLong(1L);
    private static final AtomicLong STATE_SEQ = new AtomicLong(1L);

    private record QueuedCommand(BridgeSession session, String type, JsonObject msg) {}

    private static final ConcurrentLinkedQueue<QueuedCommand> URGENT_QUEUE = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<QueuedCommand> BUDGETED_QUEUE = new ConcurrentLinkedQueue<>();

    /** Strict invalidation fingerprint for short-TTL state snapshot caching (zero stale death/dim/damage state). */
    record SnapshotCacheKey(
        long lifeEpoch,
        long stateSeq,
        String dimension,
        int botEntityId,
        int hpTenths,
        boolean hurtNow,
        int foodLevel,
        boolean online
    ) {}

    private BridgeServer() {}

    // =========================================================================
    // Lifecycle, TCP Transport & Per-Tick Command Budget Pump
    // =========================================================================

    public static void start(MinecraftServer server) {
        serverRef = server;
        if (running) return;
        running = true;
        AgentConfig cfg = AgentConfig.get();
        boolean loopback = "127.0.0.1".equals(cfg.bridgeBind) || "localhost".equalsIgnoreCase(cfg.bridgeBind) || "::1".equals(cfg.bridgeBind);
        if (!loopback && "lumina-deepseek-local-bridge".equals(cfg.bridgeToken)) {
            LOGGER.warn("[LuminaAgent] SECURITY WARNING: BridgeServer bound to non-loopback '{}' with default bridgeToken! Change bridgeToken in config.json.", cfg.bridgeBind);
        }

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
                if (running) LOGGER.error("[LuminaAgent] Bridge accept loop error", e);
            }
        }, "LuminaAgent-BridgeAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public static void stop() {
        running = false;
        URGENT_QUEUE.clear();
        BUDGETED_QUEUE.clear();
        invalidateSnapshotCache();
        for (BridgeSession s : SESSIONS) {
            s.closeQuietly();
        }
        SESSIONS.clear();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
    }

    public static int getConnectedBrainCount() {
        int c = 0;
        for (BridgeSession s : SESSIONS) {
            if (s.authed) c++;
        }
        return c;
    }

    public static void tickCommandBudget(MinecraftServer server) {
        if (server == null) return;
        int urgentCount = 0;
        QueuedCommand cmd;
        while (urgentCount < MAX_URGENT_PER_TICK && (cmd = URGENT_QUEUE.poll()) != null) {
            urgentCount++;
            executeQueuedCommandSafe(server, cmd);
        }

        if (BUDGETED_QUEUE.isEmpty()) return;
        long startNs = System.nanoTime();
        double usedCost = 0.0;
        while (!BUDGETED_QUEUE.isEmpty()) {
            long elapsedNs = System.nanoTime() - startNs;
            if (!BridgeAuthGuard.shouldContinueHeavyDrain(usedCost, elapsedNs, MAX_HEAVY_COST_PER_TICK, TICK_COMMAND_BUDGET_NS)) {
                break;
            }
            QueuedCommand heavy = BUDGETED_QUEUE.poll();
            if (heavy == null) break;
            usedCost += BridgeAuthGuard.commandBudgetCost(heavy.type());
            executeQueuedCommandSafe(server, heavy);
        }
    }

    private static void executeQueuedCommandSafe(MinecraftServer server, QueuedCommand cmd) {
        if (cmd.session().closed) return;
        long t0 = System.nanoTime();
        try {
            BridgeCommandRouter.handleCommand(server, cmd.session(), cmd.type(), cmd.msg());
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Malformed bridge command '{}': {}", cmd.type(), e.toString());
            sendCmdResult(cmd.session(), cmd.msg(), false, "malformed_command");
        } finally {
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            if (elapsedMs >= SLOW_OP_WARN_MS) {
                LOGGER.warn("[LuminaAgent][Perf] BridgeServer.handleCommand({}) took {}ms", cmd.type(), elapsedMs);
            }
        }
    }

    private static void handleClient(Socket socket) {
        BridgeSession session = null;
        try {
            socket.setSoTimeout(AUTH_TIMEOUT_MS);
            try (
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
            ) {
                session = new BridgeSession(socket, out, SESSIONS::remove);
                String line;
                while (running && (line = BridgeJson.readBoundedLine(in, MAX_LINE_CHARS)) != null) {
                    if (line.isBlank()) continue;
                    JsonObject msg = BridgeJson.parseBridgeFrame(line);
                    if (msg == null) {
                        if (!session.authed) {
                            socket.close();
                            return;
                        }
                        continue;
                    }
                    String type = BridgeJson.getStr(msg, "type", "");
                    if (!session.authed) {
                        String token = BridgeJson.getStr(msg, "token", "");
                        if ("auth".equals(type) && !token.isEmpty()
                            && AgentConfig.get().bridgeToken.equals(token)) {
                            if (SESSIONS.size() >= MAX_CONCURRENT_SESSIONS) {
                                LOGGER.warn("[LuminaAgent] Rejected bridge auth: max concurrent sessions ({}) reached", MAX_CONCURRENT_SESSIONS);
                                socket.close();
                                return;
                            }
                            session.authed = true;
                            session.startWriterAfterAuth();
                            socket.setSoTimeout(0);
                            SESSIONS.add(session);
                            JsonObject ok = new JsonObject();
                            ok.addProperty("type", "auth_ok");
                            ok.addProperty("botName", AgentConfig.get().botName);
                            ok.addProperty("online", AgentLifecycleManager.isOnline());
                            ok.addProperty("lifeEpoch", LIFE_EPOCH.get());
                            ok.addProperty("stateSeq", STATE_SEQ.get());
                            ok.add("directiveSchema", CompanionDirector.directiveSchemaJson());
                            session.send(ok);
                            LOGGER.info("[LuminaAgent] Brain Service authenticated from {}", socket.getRemoteSocketAddress());
                        } else {
                            LOGGER.warn("[LuminaAgent] Rejected bridge auth from {}", socket.getRemoteSocketAddress());
                            socket.close();
                            return;
                        }
                        continue;
                    }

                    if (serverRef != null) {
                        QueuedCommand queued = new QueuedCommand(session, type, msg);
                        if (BridgeAuthGuard.isUrgentCommand(type)) {
                            offerBounded(URGENT_QUEUE, queued, MAX_URGENT_QUEUE_SIZE);
                        } else {
                            offerBounded(BUDGETED_QUEUE, queued, MAX_BUDGETED_QUEUE_SIZE);
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (running) {
                LOGGER.debug("[LuminaAgent] Bridge client disconnected ({}): {}", socket.getRemoteSocketAddress(), e.toString());
            }
        } finally {
            if (session != null) session.closeQuietly();
            else {
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static void offerBounded(ConcurrentLinkedQueue<QueuedCommand> q, QueuedCommand cmd, int maxSize) {
        while (q.size() >= maxSize) {
            if (q.poll() == null) break;
        }
        q.offer(cmd);
    }

    // =========================================================================
    // Epoch / Sequence / Snapshot Cache Facade
    // =========================================================================

    public static long currentLifeEpoch() { return LIFE_EPOCH.get(); }
    public static long currentStateSeq() { return STATE_SEQ.get(); }

    public static long bumpLifeEpoch(String reason) {
        long next = LIFE_EPOCH.incrementAndGet();
        STATE_SEQ.incrementAndGet();
        invalidateSnapshotCache();
        LOGGER.debug("[LuminaAgent] lifeEpoch -> {} ({})", next, reason);
        return next;
    }

    public static long bumpStateSeq() {
        invalidateSnapshotCache();
        return STATE_SEQ.incrementAndGet();
    }

    public static void invalidateSnapshotCache() {
        BridgeStateSnapshotBuilder.invalidate();
    }

    public static JsonObject buildStateSnapshot(MinecraftServer server) {
        return BridgeStateSnapshotBuilder.build(server, LIFE_EPOCH.get(), STATE_SEQ.get());
    }

    // =========================================================================
    // Outbound S1 -> S2 Event Emitters
    // =========================================================================

    public static void emitChatEvent(ServerPlayer sender, String message, boolean isAdminCommand) {
        if (SESSIONS.isEmpty()) return;
        boolean isAdmin = CompatBridge.isAdmin(sender);
        String adminTurnId = isAdmin ? BridgeAuthGuard.issueAdminTurn() : null;

        AgentPlayer bot = AgentLifecycleManager.getBot();
        boolean sameLevel = bot != null && bot.level() == sender.level();
        boolean perceivedNow = sameLevel && TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, sender);

        if (sameLevel && bot.distanceTo(sender) <= 18.0) {
            bot.getController().getTacticalBlackboard().onHeardPlayerVoice(bot, sender);
        }

        boolean engagingBot = isAdminCommand || AgentConfig.get().isBotMentioned(message);
        if (bot != null && (engagingBot || perceivedNow)) {
            bot.getController().onPlayerInteracted(sender.getGameProfile().getName());
        }

        if (bot != null && !perceivedNow && engagingBot && !isAdminCommand && !bot.getController().isInTightMeleeCrisis()) {
            bot.getController().enqueueCalloutVisualSweep(sender, message, isAdmin, false, adminTurnId);
            return;
        }

        dispatchResolvedChatEvent(
            sender, sender.getGameProfile().getName(), sender.getUUID().toString(),
            isAdmin, message, isAdminCommand, adminTurnId, perceivedNow, false
        );
    }

    public static void dispatchResolvedChatEvent(
        @Nullable ServerPlayer sender, String senderName, String senderUuid,
        boolean isAdmin, String message, boolean isAdminCommand,
        @Nullable String adminTurnId, boolean perceivedAfterCheck, boolean didLookAroundSweep
    ) {
        if (SESSIONS.isEmpty()) return;
        AgentPlayer bot = AgentLifecycleManager.getBot();
        boolean perceived = perceivedAfterCheck;
        if (!perceived && bot != null && sender != null && bot.level() == sender.level()) {
            perceived = TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, sender);
        }
        double dist = (perceived && bot != null && sender != null && bot.level() == sender.level()
            && TacticalBlackboard.canPerceiveEntityVisually(bot, sender) > 0)
            ? Math.round(bot.distanceTo(sender) * 10.0) / 10.0
            : -1.0;

        JsonObject ev = new JsonObject();
        ev.addProperty("type", "chat");
        ev.addProperty("senderName", senderName);
        ev.addProperty("senderUuid", senderUuid);
        ev.addProperty("isAdmin", isAdmin);
        ev.addProperty("channel", isAdminCommand ? "admin_cmd" : "public");
        ev.addProperty("message", message);
        ev.addProperty("distance", dist);
        if (didLookAroundSweep) {
            ev.addProperty("lookedAround", true);
            ev.addProperty("spottedBySweep", perceived);
        }
        if (adminTurnId != null) ev.addProperty("adminTurnId", adminTurnId);
        if (bot != null) ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitIdleReflectionEvent(AgentPlayer bot, JsonObject reflectionPayload) {
        if (SESSIONS.isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "idle_reflection");
        ev.add("data", reflectionPayload);
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitDamageEvent(
        AgentPlayer bot, @Nullable Entity attacker, String damageType, float amount,
        @Nullable PlayerSabotageTracker.WorldEdit indirectCulprit
    ) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "damage");
        ev.addProperty("damageType", damageType);
        ev.addProperty("amount", amount);
        ev.addProperty("hp", bot.getHealth());

        boolean attackerIdentified = false;
        if (attacker instanceof LivingEntity le) {
            attackerIdentified = TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0
                || (bot.distanceTo(le) <= 2.4 && !TacticalBlackboard.isCommandInvisibleNaked(le));
        }
        if (attacker != null && attackerIdentified) {
            ev.addProperty("attackerName", attacker.getName().getString());
            ev.addProperty("attackerUuid", attacker.getUUID().toString());
            ev.addProperty("attackerType", BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()).getPath());
        } else if (indirectCulprit != null && indirectCulprit.witnessed() && !indirectCulprit.playerName().isBlank()) {
            ev.addProperty("indirectCulpritName", indirectCulprit.playerName());
            if (indirectCulprit.playerUuid() != null) {
                ev.addProperty("indirectCulpritUuid", indirectCulprit.playerUuid().toString());
            }
            ev.addProperty("indirectAction", indirectCulprit.action() + ":" + indirectCulprit.detail());
        } else {
            ev.addProperty("attackerName", "视野外/未知偷袭者");
            ev.addProperty("unseenAttack", true);
        }
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitTacticalShiftEvent(AgentPlayer bot, String reason, @Nullable String targetName) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "tactical_shift");
        ev.addProperty("reason", reason);
        if (targetName != null && !targetName.isBlank()) ev.addProperty("targetName", targetName);
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitSabotageEvent(AgentPlayer bot, String playerName, String playerUuid, String description, BlockPos pos) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "sabotage");
        ev.addProperty("playerName", playerName);
        ev.addProperty("playerUuid", playerUuid);
        ev.addProperty("description", description);
        ev.addProperty("x", pos.getX());
        ev.addProperty("y", pos.getY());
        ev.addProperty("z", pos.getZ());
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitDeathEvent(AgentPlayer bot, String damageType, @Nullable Entity killer) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "death");
        ev.addProperty("damageType", damageType);
        if (killer != null && !(killer instanceof LivingEntity le && TacticalBlackboard.isCommandInvisibleNaked(le))) {
            ev.addProperty("killerName", killer.getName().getString());
        }
        ev.add("state", buildStateSnapshot(bot.getServer()));
        broadcast(ev);
    }

    public static void emitKillEvent(AgentPlayer bot, String victimName, boolean isPlayer, String damageType) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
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
        if (bot != null) ev.addProperty("queueRemaining", bot.getController().getPendingBlockTaskCount());
        broadcast(ev);
    }

    public static void emitLifecycleEvent(String state, String reason) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "lifecycle");
        ev.addProperty("state", state);
        ev.addProperty("reason", reason);
        broadcast(ev);
    }

    public static void emitGoalResolvedEvent(AgentPlayer bot, String id, String desc, String status, String reason, String hint) {
        if (SESSIONS.isEmpty()) return;
        invalidateSnapshotCache();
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

    static void sendCmdResult(BridgeSession session, JsonObject req, boolean ok, String detail) {
        sendCmdResult(session, req, ok, detail, null);
    }

    static void sendCmdResult(BridgeSession session, JsonObject req, boolean ok, String detail, @Nullable String errorCode) {
        JsonObject res = new JsonObject();
        res.addProperty("type", "cmd_result");
        if (req.has("id")) res.add("id", req.get("id"));
        Long reqEpoch = BridgeJson.getLongOrNull(req, "lifeEpoch");
        if (reqEpoch != null) res.addProperty("reqLifeEpoch", reqEpoch);
        res.addProperty("ok", ok);
        res.addProperty("detail", detail);
        if (errorCode != null && !errorCode.isBlank()) {
            res.addProperty("errorCode", errorCode);
        }
        res.addProperty("lifeEpoch", LIFE_EPOCH.get());
        res.addProperty("stateSeq", STATE_SEQ.get());
        session.send(res);
    }

    private static void broadcast(JsonObject obj) {
        if (!obj.has("lifeEpoch")) obj.addProperty("lifeEpoch", LIFE_EPOCH.get());
        if (!obj.has("stateSeq")) obj.addProperty("stateSeq", STATE_SEQ.get());
        for (BridgeSession s : SESSIONS) {
            s.send(obj);
        }
    }

    // =========================================================================
    // Package-Private Delegating Hooks (Preserved for Existing JUnit Suites)
    // =========================================================================

    static boolean isUrgentCommand(@Nullable String type) { return BridgeAuthGuard.isUrgentCommand(type); }
    static double commandBudgetCost(@Nullable String type) { return BridgeAuthGuard.commandBudgetCost(type); }
    static boolean shouldContinueHeavyDrain(double usedCost, long elapsedNs, double maxCostPerTick, long maxBudgetNs) {
        return BridgeAuthGuard.shouldContinueHeavyDrain(usedCost, elapsedNs, maxCostPerTick, maxBudgetNs);
    }
    static boolean isSnapshotCacheValid(
        @Nullable SnapshotCacheKey cachedKey, SnapshotCacheKey curKey, long cachedAtMs, long nowMs, long ttlMs
    ) {
        return BridgeStateSnapshotBuilder.isSnapshotCacheValid(cachedKey, curKey, cachedAtMs, nowMs, ttlMs);
    }
    static boolean isCommandEpochValid(String type, @Nullable Long reqEpoch, long currentEpoch) {
        return BridgeAuthGuard.isCommandEpochValid(type, reqEpoch, currentEpoch);
    }
    static void registerAdminTurnForTest(String turnId, long expiresAtMs, int maxOps) {
        BridgeAuthGuard.registerAdminTurn(turnId, expiresAtMs, maxOps);
    }
    static boolean consumeOrValidateAdminTurn(String turnId) { return BridgeAuthGuard.consumeOrValidateAdminTurn(turnId); }
    static boolean isAllowedAdminCommand(@Nullable String rawCmd, @Nullable Collection<String> allowedRoots) {
        return BridgeAuthGuard.isAllowedAdminCommand(rawCmd, allowedRoots);
    }
    static List<String> validateAndApplyDirective(CompanionDirector cd, AgentBlackboard bb, JsonObject msg) {
        return BridgeCommandRouter.validateAndApplyDirective(cd, bb, msg);
    }
    static GoalContractManager.PredicateSpec parsePredicate(JsonObject o) {
        return BridgeCommandRouter.parsePredicate(o);
    }
    static @Nullable String readBoundedLine(BufferedReader in, int maxChars) throws IOException {
        return BridgeJson.readBoundedLine(in, maxChars);
    }
    static @Nullable JsonObject parseBridgeFrame(@Nullable String line) { return BridgeJson.parseBridgeFrame(line); }
    static String getStr(JsonObject obj, String key, String def) { return BridgeJson.getStr(obj, key, def); }
    static int getInt(JsonObject obj, String key, int def) { return BridgeJson.getInt(obj, key, def); }
    static long getLong(JsonObject obj, String key, long def) { return BridgeJson.getLong(obj, key, def); }
    static double getFiniteDouble(JsonObject obj, String key, double def) { return BridgeJson.getFiniteDouble(obj, key, def); }
    static boolean getBool(JsonObject obj, String key, boolean def) { return BridgeJson.getBool(obj, key, def); }
    static @Nullable Long getLongOrNull(JsonObject obj, String key) { return BridgeJson.getLongOrNull(obj, key); }
}
