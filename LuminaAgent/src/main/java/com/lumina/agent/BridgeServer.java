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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Asynchronous Non-Blocking NDJSON TCP Bridge (v2.0):
 * - Offloads socket serialization & out.flush() onto a dedicated per-session writer queue so chat/events
 *   NEVER block the 50ms Minecraft Server Tick Thread!
 * - Enforces Sensory Fairness:
 *   1) buildStateSnapshot strictly filters entities & dropped items by true FOV/LOS (no 10m wallhack!).
 *   2) follow/attack prohibit global PlayerList GPS on unseen strangers (while keeping 112m companion tether).
 *   3) ride_entity uses Partner-Centric vehicle grounding.
 *   4) emitDamageEvent hides unseen sniper identity & coordinates.
 *   5) set_gamemode is locked exclusively to admin-authorized turns.
 * - Exposes 4D Orthogonal Control Basis (set_directive) and safe 3s-stationary travel_dimension.
 */
public final class BridgeServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new Gson();

    private static volatile MinecraftServer serverRef;
    private static volatile boolean running = false;
    private static ServerSocket serverSocket;
    private static Thread acceptThread;

    private static final List<ClientSession> SESSIONS = new CopyOnWriteArrayList<>();
    private static final int MAX_CONCURRENT_SESSIONS = 4;
    private static final int MAX_URGENT_QUEUE_SIZE = 128;
    private static final int MAX_BUDGETED_QUEUE_SIZE = 256;
    private static final int MAX_ADMIN_OPS_PER_TURN = 4;

    private record AdminTurnGrant(long expiresAtMs, java.util.concurrent.atomic.AtomicInteger remainingOps) {}

    private static final Map<String, AdminTurnGrant> VALID_ADMIN_TURNS = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong LIFE_EPOCH = new java.util.concurrent.atomic.AtomicLong(1L);
    private static final java.util.concurrent.atomic.AtomicLong STATE_SEQ = new java.util.concurrent.atomic.AtomicLong(1L);

    private static final java.util.Set<String> EPOCH_FENCED_COMMANDS = java.util.Set.of(
        "goto", "follow", "attack", "tactical_intent", "break_block", "place_block",
        "interact_block", "use_item", "pillar_up", "ride_entity", "dismount",
        "drop_item", "pursue_project", "set_directive", "travel_dimension",
        "update_blackboard", "register_goal", "relocate_homestead", "set_gamemode", "run_command"
    );

    /** High-priority lightweight lane: NEVER delayed behind heavy scans (find_blocks / scan_surface / goto). */
    private static final Set<String> URGENT_BYPASS_COMMANDS = Set.of(
        "stop", "tactical_intent", "say", "get_state", "update_blackboard",
        "set_directive", "cancel_goal", "dismount", "set_gamemode"
    );

    /** Heavy spatial/pathfinding/command operations capped to at most 1 per server tick (cost = 1.0). */
    private static final Set<String> HEAVY_COST_COMMANDS = Set.of(
        "find_blocks", "scan_surface", "goto", "relocate_homestead", "run_command"
    );

    static final double MAX_HEAVY_COST_PER_TICK = 1.0;
    static final long TICK_COMMAND_BUDGET_NS = 5_000_000L; // 5ms soft budget per 50ms tick
    private static final int MAX_URGENT_PER_TICK = 24;
    private static final long SLOW_OP_WARN_MS = 20L;
    static final long SNAPSHOT_CACHE_TTL_MS = 200L; // ~4 ticks short-window snapshot reuse

    private record QueuedCommand(ClientSession session, String type, JsonObject msg) {}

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

    @Nullable private static volatile SnapshotCacheKey cachedSnapshotKey = null;
    @Nullable private static volatile JsonObject cachedSnapshotPayload = null;
    private static volatile long cachedSnapshotAtMs = 0L;

    static boolean isUrgentCommand(@Nullable String type) {
        return type != null && URGENT_BYPASS_COMMANDS.contains(type);
    }

    static double commandBudgetCost(@Nullable String type) {
        if (type == null) return 0.35;
        if (URGENT_BYPASS_COMMANDS.contains(type)) return 0.0;
        return HEAVY_COST_COMMANDS.contains(type) ? 1.0 : 0.35;
    }

    /**
     * Unified cost-time tick drain predicate:
     * Always guarantees forward progress on at least 1 budgeted command per tick, then continues only while
     * cumulative cost < maxCostPerTick AND wall-clock elapsed < maxBudgetNs.
     */
    static boolean shouldContinueHeavyDrain(double usedCost, long elapsedNs, double maxCostPerTick, long maxBudgetNs) {
        if (usedCost <= 0.0) return true;
        return usedCost < maxCostPerTick && elapsedNs < maxBudgetNs;
    }

    static boolean isSnapshotCacheValid(
        @Nullable SnapshotCacheKey cachedKey, SnapshotCacheKey curKey, long cachedAtMs, long nowMs, long ttlMs
    ) {
        return cachedKey != null && cachedKey.equals(curKey)
            && nowMs >= cachedAtMs && (nowMs - cachedAtMs) <= ttlMs;
    }

    public static void invalidateSnapshotCache() {
        cachedSnapshotKey = null;
        cachedSnapshotPayload = null;
        cachedSnapshotAtMs = 0L;
    }

    /**
     * Per-tick main-thread bridge command pump (invoked from END_SERVER_TICK):
     * 1) Immediately drains all urgent/lightweight commands (stop, tactical_intent, say, get_state, ...);
     * 2) Drains heavy/world-mutating commands within the per-tick cost (<=1.0) and time (<=5ms) budget,
     *    smoothing multi-tool LLM bursts across 1..3 ticks instead of spiking a single 50ms server tick!
     */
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
            if (!shouldContinueHeavyDrain(usedCost, elapsedNs, MAX_HEAVY_COST_PER_TICK, TICK_COMMAND_BUDGET_NS)) {
                break;
            }
            QueuedCommand heavy = BUDGETED_QUEUE.poll();
            if (heavy == null) break;
            usedCost += commandBudgetCost(heavy.type());
            executeQueuedCommandSafe(server, heavy);
        }
    }

    private static void executeQueuedCommandSafe(MinecraftServer server, QueuedCommand cmd) {
        if (cmd.session().closed) return;
        long t0 = System.nanoTime();
        try {
            handleCommand(server, cmd.session(), cmd.type(), cmd.msg());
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

    public static long currentLifeEpoch() {
        return LIFE_EPOCH.get();
    }

    public static long currentStateSeq() {
        return STATE_SEQ.get();
    }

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

    static boolean isCommandEpochValid(String type, @Nullable Long reqEpoch, long currentEpoch) {
        if (!EPOCH_FENCED_COMMANDS.contains(type) || reqEpoch == null) {
            return true;
        }
        return reqEpoch == currentEpoch;
    }

    private static final class ClientSession {
        final Socket socket;
        final BufferedWriter out;
        final BlockingQueue<String> sendQueue = new LinkedBlockingQueue<>(256);
        @Nullable volatile Thread writerThread;
        volatile boolean authed = false;
        volatile boolean closed = false;

        ClientSession(Socket socket, BufferedWriter out) {
            this.socket = socket;
            this.out = out;
        }

        synchronized void startWriterAfterAuth() {
            if (closed || writerThread != null) return;
            Thread t = new Thread(this::drainLoop, "LuminaAgent-BridgeWriter");
            t.setDaemon(true);
            writerThread = t;
            t.start();
        }

        private void drainLoop() {
            try {
                while (!closed && !socket.isClosed()) {
                    String payload = sendQueue.take();
                    out.write(payload);
                    out.newLine();
                    if (sendQueue.isEmpty()) {
                        out.flush();
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                closeQuietly();
            }
        }

        void send(JsonObject obj) {
            if (closed || socket.isClosed()) return;
            if (!authed && !("auth_ok".equals(getStr(obj, "type", "")))) return;
            String line = GSON.toJson(obj);
            if (!sendQueue.offer(line)) {
                sendQueue.poll(); // Drop oldest if Brain stalled
                sendQueue.offer(line);
            }
        }

        void closeQuietly() {
            closed = true;
            SESSIONS.remove(this);
            Thread t = writerThread;
            if (t != null) t.interrupt();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private BridgeServer() {}

    static final int MAX_LINE_CHARS = 65_536;
    private static final int AUTH_TIMEOUT_MS = 10_000;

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
        URGENT_QUEUE.clear();
        BUDGETED_QUEUE.clear();
        invalidateSnapshotCache();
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

    /** Bounded NDJSON line reader preventing unbounded memory growth from malformed/missing-newline streams. */
    static @Nullable String readBoundedLine(BufferedReader in, int maxChars) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            if (sb.length() >= maxChars) {
                throw new IOException("Bridge line exceeded max length (" + maxChars + " chars)");
            }
            sb.append((char) ch);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /** Safely parses an NDJSON frame line; returns {@code null} for blank/non-object/malformed JSON. */
    static @Nullable JsonObject parseBridgeFrame(@Nullable String line) {
        if (line == null || line.isBlank()) return null;
        try {
            var parsed = JsonParser.parseString(line);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void handleClient(Socket socket) {
        ClientSession session = null;
        try {
            socket.setSoTimeout(AUTH_TIMEOUT_MS);
            try (
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
            ) {
                session = new ClientSession(socket, out);
                String line;
                while (running && (line = readBoundedLine(in, MAX_LINE_CHARS)) != null) {
                    if (line.isBlank()) continue;
                    JsonObject msg = parseBridgeFrame(line);
                    if (msg == null) {
                        if (!session.authed) {
                            socket.close();
                            return;
                        }
                        continue;
                    }
                    String type = getStr(msg, "type", "");
                    if (!session.authed) {
                        String token = getStr(msg, "token", "");
                        if ("auth".equals(type) && !token.isEmpty()
                            && AgentConfig.get().bridgeToken.equals(token)) {
                            if (SESSIONS.size() >= MAX_CONCURRENT_SESSIONS) {
                                LOGGER.warn("[LuminaAgent] Rejected bridge auth: max concurrent sessions ({}) reached", MAX_CONCURRENT_SESSIONS);
                                socket.close();
                                return;
                            }
                            session.authed = true;
                            session.startWriterAfterAuth();
                            socket.setSoTimeout(0); // Authenticated Brain remains connected across idle periods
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

                    final ClientSession finalSession = session;
                    final String finalType = type;
                    final JsonObject finalMsg = msg;
                    if (serverRef != null) {
                        QueuedCommand queued = new QueuedCommand(finalSession, finalType, finalMsg);
                        if (isUrgentCommand(finalType)) {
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

    private static void handleCommand(MinecraftServer server, ClientSession session, String type, JsonObject msg) {
        if ("get_state".equals(type)) {
            JsonObject snapshot = buildStateSnapshot(server);
            if (msg.has("id")) snapshot.add("id", msg.get("id"));
            session.send(snapshot);
            return;
        }

        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.isRemoved() || bot.isDeadOrDying()) {
            sendCmdResult(session, msg, false, bot != null && bot.isDeadOrDying()
                ? "Deepseek is dead/respawning"
                : "Deepseek is currently sleeping/offline");
            return;
        }

        // Strict S1 <- S2 lifeEpoch fence: reject in-flight stale control commands from before death/respawn/dim-change!
        Long reqEpoch = getLongOrNull(msg, "lifeEpoch");
        long curEpoch = LIFE_EPOCH.get();
        if (!isCommandEpochValid(type, reqEpoch, curEpoch)) {
            sendCmdResult(session, msg, false, "stale_epoch: expected=" + curEpoch + " got=" + reqEpoch);
            return;
        }

        switch (type) {
            case "say" -> {
                String text = getStr(msg, "text", "");
                if (!text.isBlank()) {
                    bot.getController().enqueueOrSpeakChat(server, text);
                    sendCmdResult(session, msg, true, "said");
                }
            }
            case "goto" -> {
                int x = getInt(msg, "x", bot.blockPosition().getX());
                int y = getInt(msg, "y", bot.blockPosition().getY());
                int z = getInt(msg, "z", bot.blockPosition().getZ());
                double dist = Math.max(0.8, Math.min(16.0, getFiniteDouble(msg, "distance", 1.8)));
                bot.getController().setGoto(new BlockPos(x, y, z), dist, getStr(msg, "reason", "brain_goto"));
                bumpStateSeq();
                sendCmdResult(session, msg, true, "moving_to_" + x + "_" + y + "_" + z);
            }
            case "follow" -> {
                Entity target = resolvePerceivedEntity(bot, msg);
                if (target == null) {
                    sendCmdResult(session, msg, false, "target_not_in_sight_ask_coordinates");
                    return;
                }
                double dist = Math.max(1.8, Math.min(16.0, getFiniteDouble(msg, "distance", 2.8)));
                bot.getController().setFollow(target.getUUID(), target.getName().getString(), dist, getStr(msg, "reason", "brain_follow"));
                bumpStateSeq();
                sendCmdResult(session, msg, true, "following_" + target.getName().getString());
            }
            case "set_directive" -> {
                List<String> errors = applyCompanionDirective(bot, msg);
                if (!errors.isEmpty()) {
                    sendCmdResult(session, msg, false, "invalid_directive_enum: " + String.join(", ", errors));
                } else {
                    bumpStateSeq();
                    sendCmdResult(session, msg, true, "directive_applied");
                }
            }
            case "travel_dimension" -> {
                String targetDim = getStr(msg, "dimension", HomeGravityField.OVERWORLD_DIM);
                String res = bot.getController().requestDimensionTravel(targetDim, false);
                boolean ok = res.startsWith("casting_") || res.startsWith("already_");
                sendCmdResult(session, msg, ok, res);
            }
            case "update_blackboard" -> {
                AgentBlackboard bb = bot.getController().getBlackboard();
                TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
                if (getBool(msg, "clearFollow", false)) {
                    bb.followTargetName = null;
                    bb.followTargetUuid = null;
                    bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
                    bb.interactPlayerName = null;
                    bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 45_000L;
                }
                boolean followTargetMissing = false;
                if (msg.has("followTarget")) {
                    String ft = getStr(msg, "followTarget", "");
                    if (ft.isBlank()) {
                        bb.followTargetName = null;
                        bb.followTargetUuid = null;
                        bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
                        bb.interactPlayerName = null;
                        bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 45_000L;
                    } else {
                        ServerPlayer sp = server.getPlayerList().getPlayerByName(ft);
                        if (sp != null && tbb.isPlayerPerceivedOrTethered(bot, sp, bb.followTargetUuid)) {
                            double dist = Math.max(1.8, Math.min(16.0, getFiniteDouble(msg, "followDistance", bb.followDistance)));
                            bot.getController().setFollow(sp.getUUID(), ft, dist, "policy_follow");
                            bb.suppressSoftFollowUntilMs = 0L;
                        } else {
                            followTargetMissing = true;
                        }
                    }
                }
                if (msg.has("followDistance")) {
                    bb.followDistance = Math.max(1.8, Math.min(16.0, getFiniteDouble(msg, "followDistance", bb.followDistance)));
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
                        if (el != null && el.isJsonPrimitive()) bb.huntTypes.add(el.getAsString().toLowerCase());
                    }
                }
                if (getBool(msg, "clearGoto", false)) {
                    bb.gotoPos = null;
                }
                if (getBool(msg, "clearAttack", false)) {
                    bot.getController().forgiveEntity(null);
                }
                boolean attackTargetMissing = false;
                if (msg.has("attackTarget")) {
                    String atkName = getStr(msg, "attackTarget", "");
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
                    String name = getStr(msg, "forgiveTarget", "");
                    if (!name.isBlank()) {
                        ServerPlayer sp = server.getPlayerList().getPlayerByName(name);
                        if (sp != null) bot.getController().forgiveEntity(sp.getUUID());
                    }
                }
                if (msg.has("tactical_intent") && msg.get("tactical_intent").isJsonObject()) {
                    applyTacticalIntent(bot, bb, msg.getAsJsonObject("tactical_intent"));
                }
                if (msg.has("playerName")) {
                    String pName = getStr(msg, "playerName", "");
                    if (msg.has("playerHistoryMod")) {
                        tbb.setPlayerHistoryMod(pName, getFiniteDouble(msg, "playerHistoryMod", 1.0));
                    }
                    if (msg.has("playerAffinity")) {
                        tbb.setPlayerAffinity(pName, getFiniteDouble(msg, "playerAffinity", 0.0));
                    }
                    if (msg.has("opponentHabits") && msg.get("opponentHabits").isJsonObject()) {
                        JsonObject habits = msg.getAsJsonObject("opponentHabits");
                        double shieldRate = getFiniteDouble(habits, "shieldRate", 0.0);
                        double rangedRate = getFiniteDouble(habits, "rangedRate", 0.0);
                        double axeSwapFreq = getFiniteDouble(habits, "axeSwapFreq", 0.0);
                        double strafeLeftBias = getFiniteDouble(habits, "strafeLeftBias", 0.5);
                        tbb.seedPlayerHabits(pName, shieldRate, rangedRate, axeSwapFreq, strafeLeftBias);
                    }
                }
                if (msg.has("wSurvival")) bb.wSurvival = clampWeight(getFiniteDouble(msg, "wSurvival", bb.wSurvival));
                if (msg.has("wCombat")) bb.wCombat = clampWeight(getFiniteDouble(msg, "wCombat", bb.wCombat));
                if (msg.has("wFollow")) bb.wFollow = clampWeight(getFiniteDouble(msg, "wFollow", bb.wFollow));
                if (msg.has("wTask")) bb.wTask = clampWeight(getFiniteDouble(msg, "wTask", bb.wTask));
                if (msg.has("retreatHp")) bb.retreatHp = (float) Math.max(0.0, Math.min(18.0, getFiniteDouble(msg, "retreatHp", bb.retreatHp)));
                if (msg.has("acceptableHpAfterFall")) bb.acceptableHpAfterFall = (float) Math.max(1.0, Math.min(20.0, getFiniteDouble(msg, "acceptableHpAfterFall", bb.acceptableHpAfterFall)));
                if (msg.has("autoBoatCrossing")) bb.autoBoatCrossing = getBool(msg, "autoBoatCrossing", bb.autoBoatCrossing);
                if (msg.has("allowHelperBlocks")) bb.allowHelperBlocks = getBool(msg, "allowHelperBlocks", bb.allowHelperBlocks);
                if (msg.has("searchArea")) {
                    boolean active = getBool(msg, "searchArea", bb.searchActive);
                    bb.searchActive = active;
                    if (active) {
                        bb.searchCenter = bot.blockPosition();
                        bb.searchRadius = Math.max(8.0, Math.min(40.0, getFiniteDouble(msg, "searchRadius", 24.0)));
                    }
                }
                bumpStateSeq();
                if (attackTargetMissing) {
                    sendCmdResult(session, msg, false, "attack_target_not_in_sight_ask_coordinates");
                } else if (followTargetMissing) {
                    sendCmdResult(session, msg, false, "follow_target_not_in_sight_ask_coordinates");
                } else {
                    sendCmdResult(session, msg, true, "blackboard_updated");
                }
            }
            case "register_goal" -> {
                GoalContractManager.GoalContract g = new GoalContractManager.GoalContract();
                g.id = getStr(msg, "goalId", "goal_" + System.currentTimeMillis());
                g.priority = getInt(msg, "priority", 15);
                g.desc = getStr(msg, "desc", "");
                g.maxSec = getInt(msg, "maxSec", 90);
                g.autoStopOnResolve = getBool(msg, "autoStopOnResolve", true);
                g.isSpar = getBool(msg, "isSpar", false);
                g.onSuccessHint = getStr(msg, "onSuccessHint", "");
                g.onAbortHint = getStr(msg, "onAbortHint", "");
                if (msg.has("successWhen") && msg.get("successWhen").isJsonObject()) {
                    g.successWhen = parsePredicate(msg.getAsJsonObject("successWhen"));
                }
                if (msg.has("abortWhen") && msg.get("abortWhen").isJsonObject()) {
                    g.abortWhen = parsePredicate(msg.getAsJsonObject("abortWhen"));
                }
                bot.getController().getGoalContracts().register(bot, g);
                bumpStateSeq();
                sendCmdResult(session, msg, true, "goal_registered:" + g.id);
            }
            case "cancel_goal" -> {
                String gid = getStr(msg, "goalId", "*");
                boolean ok = bot.getController().getGoalContracts().cancel(gid);
                bumpStateSeq();
                sendCmdResult(session, msg, ok, ok ? "goal_cancelled:" + gid : "goal_not_found:" + gid);
            }
            case "find_blocks" -> {
                String query = getStr(msg, "query", "");
                int radius = getInt(msg, "radius", 16);
                int maxResults = getInt(msg, "maxResults", 10);
                JsonObject scan = BlockScanner.findBlocksByType(bot.serverLevel(), bot, bot.blockPosition(), query, radius, maxResults);
                JsonObject res = new JsonObject();
                res.addProperty("type", "scan_result");
                if (msg.has("id")) res.add("id", msg.get("id"));
                res.addProperty("mode", "find_blocks");
                res.add("data", scan);
                session.send(res);
            }
            case "scan_surface" -> {
                int radius = getInt(msg, "radius", 8);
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
                    sendCmdResult(session, msg, false, "attack_target_not_in_sight");
                    return;
                }
                bot.getController().setAttack(target.getUUID(), getStr(msg, "reason", "brain_attack"));
                sendCmdResult(session, msg, true, "attacking_" + target.getName().getString());
            }
            case "tactical_intent" -> {
                applyTacticalIntent(bot, bot.getController().getBlackboard(), msg);
                sendCmdResult(session, msg, true, "tactical_intent_applied");
            }
            case "stop" -> {
                bot.getController().stopAll("brain_stop");
                sendCmdResult(session, msg, true, "stopped");
            }
            case "break_block" -> {
                BlockPos pos = new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0));
                String requester = getStr(msg, "requester", "");
                int qSize = bot.getController().setBreakBlock(pos, getStr(msg, "reason", "brain_break"), requester);
                bumpStateSeq();
                sendCmdResult(session, msg, true, "breaking_" + pos.toShortString() + " (queue=" + qSize + ")");
            }
            case "place_block" -> {
                BlockPos pos = new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0));
                String item = getStr(msg, "item", "");
                int qSize = bot.getController().setPlaceBlock(pos, item.isBlank() ? null : item, getStr(msg, "reason", "brain_place"));
                bumpStateSeq();
                sendCmdResult(session, msg, true, "placing_" + pos.toShortString() + " (queue=" + qSize + ")");
            }
            case "interact_block" -> {
                BlockPos pos = new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0));
                int qSize = bot.getController().setInteractBlock(pos, getStr(msg, "reason", "brain_interact"));
                bumpStateSeq();
                sendCmdResult(session, msg, true, "interacting_" + pos.toShortString() + " (queue=" + qSize + ")");
            }
            case "drop_item" -> {
                String item = getStr(msg, "item", "");
                boolean dropAll = getBool(msg, "dropAll", false);
                java.util.List<String> keep = new java.util.ArrayList<>();
                if (msg.has("keep") && msg.get("keep").isJsonArray()) {
                    for (var el : msg.getAsJsonArray("keep")) {
                        if (el != null && el.isJsonPrimitive()) keep.add(el.getAsString());
                    }
                }
                int dropped = InventoryManager.dropItems(bot, item, keep, dropAll);
                bumpStateSeq();
                sendCmdResult(session, msg, dropped > 0, dropped > 0 ? "dropped_" + dropped + "_stacks" : "no_matching_items_to_drop");
            }
            case "use_item" -> {
                String item = getStr(msg, "item", "");
                int count = getInt(msg, "count", 1);
                BlockPos targetPos = (msg.has("x") && msg.has("y") && msg.has("z"))
                    ? new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0))
                    : null;
                String outcome = bot.getController().useItemByKeyword(item, targetPos, count);
                boolean ok = outcome.startsWith("used_") || outcome.startsWith("eating_") || outcome.startsWith("approaching_");
                sendCmdResult(session, msg, ok, outcome);
            }
            case "pillar_up" -> {
                int height = getInt(msg, "height", 3);
                String item = getStr(msg, "item", "");
                bot.getController().setPillarUp(height, item.isBlank() ? null : item, getStr(msg, "reason", "brain_pillar"));
                sendCmdResult(session, msg, true, "pillaring_" + height);
            }
            case "ride_entity" -> {
                Entity partner = bot.getController().resolveCompanionPartner();
                Entity vehicle = CompanionDirector.selectPartnerCentricVehicle(bot, getStr(msg, "name", ""), partner);
                boolean ok = vehicle != null && bot.getController().rideEntity(vehicle);
                sendCmdResult(session, msg, ok, ok ? "riding_" + vehicle.getType().toShortString() : "ride_failed_no_visible_vehicle");
            }
            case "dismount" -> {
                bot.getController().dismount();
                sendCmdResult(session, msg, true, "dismounted");
            }
            case "pursue_project" -> {
                String projectId = getStr(msg, "projectId", getStr(msg, "goal", ""));
                String res = bot.getController().getAutonomyEngine().selectProjectFromBrain(bot.serverLevel(), bot, projectId);
                boolean ok = res.startsWith("started:") || res.startsWith("stopped");
                bumpStateSeq();
                sendCmdResult(session, msg, ok, res);
            }
            case "relocate_homestead" -> {
                String adminTurnId = getStr(msg, "adminTurnId", "");
                HomesteadManager hm = bot.getController().getHomesteadManager();
                boolean adminAuth = consumeOrValidateAdminTurn(adminTurnId);
                boolean autonomousSecurityAuth = hm.hasHomestead() && hm.getSiteInsecurity() >= 0.65;
                if (!adminAuth && !autonomousSecurityAuth) {
                    sendCmdResult(session, msg, false, "DENIED: requires admin approval or elevated homestead siteInsecurity (>=0.65)");
                    return;
                }
                BlockPos hint = (msg.has("x") && msg.has("y") && msg.has("z"))
                    ? new BlockPos(getInt(msg, "x", 0), getInt(msg, "y", 0), getInt(msg, "z", 0))
                    : null;
                String res = hm.startRelocation(bot, hint, getStr(msg, "reason", adminAuth ? "管理员通知搬家迁址" : "基地不安全自主决定迁址"));
                sendCmdResult(session, msg, "relocation_started".equals(res), res);
            }
            case "set_gamemode" -> {
                // HARD PRIVILEGE GATE: AI cannot self-toggle Creative mode; strictly requires adminTurnId!
                String adminTurnId = getStr(msg, "adminTurnId", "");
                if (!consumeOrValidateAdminTurn(adminTurnId)) {
                    sendCmdResult(session, msg, false, "DENIED: survival companion cannot self-switch gamemode");
                    return;
                }
                String gmStr = getStr(msg, "mode", "survival");
                GameType gm = "creative".equalsIgnoreCase(gmStr) ? GameType.CREATIVE : GameType.SURVIVAL;
                bot.setGameMode(gm);
                sendCmdResult(session, msg, true, "gamemode_" + gm.getName());
            }
            case "run_command" -> {
                String adminTurnId = getStr(msg, "adminTurnId", "");
                String cmd = getStr(msg, "command", "").trim();
                if (!consumeOrValidateAdminTurn(adminTurnId)) {
                    LOGGER.warn("[LuminaAgent] BLOCKED unauthorized run_command attempt: '{}'", cmd);
                    sendCmdResult(session, msg, false, "DENIED: non-admin context cannot execute commands");
                    return;
                }
                if (cmd.startsWith("/")) cmd = cmd.substring(1).trim();
                if (cmd.isBlank()) {
                    sendCmdResult(session, msg, false, "empty_command");
                    return;
                }
                if (!isAllowedAdminCommand(cmd, AgentConfig.get().allowedAdminCommands)) {
                    LOGGER.warn("[LuminaAgent] BLOCKED disallowed run_command outside allowlist: '/{}'", cmd);
                    sendCmdResult(session, msg, false, "DENIED: command root not in allowedAdminCommands");
                    return;
                }
                try {
                    // Least-privilege isolation: game-master level 2 (never level-4 server console OP!)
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
                    sendCmdResult(session, msg, true, "executed");
                } catch (Exception e) {
                    sendCmdResult(session, msg, false, "error: " + e.getMessage());
                }
            }
            default -> sendCmdResult(session, msg, false, "unknown_type_" + type);
        }
    }

    static List<String> validateAndApplyDirective(CompanionDirector cd, AgentBlackboard bb, JsonObject msg) {
        List<String> errors = new java.util.ArrayList<>();
        if (msg.has("spatial") && !msg.get("spatial").isJsonNull()) {
            String raw = getStr(msg, "spatial", "").toUpperCase();
            try {
                cd.spatialMode = CompanionDirector.SpatialMode.valueOf(raw);
            } catch (IllegalArgumentException e) {
                errors.add("spatial=" + raw);
            }
        }
        if (msg.has("bearing") && !msg.get("bearing").isJsonNull()) {
            String raw = getStr(msg, "bearing", "").toUpperCase();
            try {
                cd.bearingPref = CompanionDirector.BearingPref.valueOf(raw);
            } catch (IllegalArgumentException e) {
                errors.add("bearing=" + raw);
            }
        }
        if (msg.has("posture") && !msg.get("posture").isJsonNull()) {
            String raw = getStr(msg, "posture", "").toUpperCase();
            try {
                cd.postureMode = CompanionDirector.PostureMode.valueOf(raw);
            } catch (IllegalArgumentException e) {
                errors.add("posture=" + raw);
            }
        }
        if (msg.has("attention") && !msg.get("attention").isJsonNull()) {
            String raw = getStr(msg, "attention", "").toUpperCase();
            try {
                cd.attentionMode = CompanionDirector.AttentionMode.valueOf(raw);
            } catch (IllegalArgumentException e) {
                errors.add("attention=" + raw);
            }
        }
        if (msg.has("loot") && !msg.get("loot").isJsonNull()) {
            String raw = getStr(msg, "loot", "").toUpperCase();
            try {
                cd.lootPolicy = CompanionDirector.LootPolicy.valueOf(raw);
            } catch (IllegalArgumentException e) {
                errors.add("loot=" + raw);
            }
        }
        if (msg.has("terrain") && !msg.get("terrain").isJsonNull()) {
            String raw = getStr(msg, "terrain", "").toUpperCase();
            try {
                cd.terrainPolicy = CompanionDirector.TerrainPolicy.valueOf(raw);
                bb.allowHelperBlocks = cd.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
            } catch (IllegalArgumentException e) {
                errors.add("terrain=" + raw);
            }
        }
        if (msg.has("minDist")) cd.orbitMinDist = Math.max(1.8, Math.min(16.0, getFiniteDouble(msg, "minDist", cd.orbitMinDist)));
        if (msg.has("maxDist")) cd.orbitMaxDist = Math.max(cd.orbitMinDist + 1.0, Math.min(24.0, getFiniteDouble(msg, "maxDist", cd.orbitMaxDist)));
        if (msg.has("guardYaw")) cd.guardSectorYaw = (float) getFiniteDouble(msg, "guardYaw", cd.guardSectorYaw);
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

    /**
     * Non-Omniscient Entity Resolver:
     * Never uses global PlayerList GPS on unseen strangers! Players must be visually perceived,
     * within close audible range, or already tethered within 112m as an active companion.
     */
    @Nullable
    private static Entity resolvePerceivedEntity(AgentPlayer bot, JsonObject msg) {
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        AgentBlackboard bb = bot.getController().getBlackboard();

        if (msg.has("uuid")) {
            String rawUuid = getStr(msg, "uuid", "");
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

        String name = getStr(msg, "name", getStr(msg, "target", ""));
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

    public static void emitChatEvent(ServerPlayer sender, String message, boolean isAdminCommand) {
        if (SESSIONS.isEmpty()) return;
        boolean isAdmin = CompatBridge.isAdmin(sender);
        String adminTurnId = null;
        if (isAdmin) {
            pruneExpiredAdminTurns();
            adminTurnId = UUID.randomUUID().toString();
            VALID_ADMIN_TURNS.put(adminTurnId, new AdminTurnGrant(
                System.currentTimeMillis() + 35_000L,
                new java.util.concurrent.atomic.AtomicInteger(MAX_ADMIN_OPS_PER_TURN)
            ));
        }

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

        // Human Look-Around Reflex: when called/addressed while caller is outside current vision cone (>18m or blind rear),
        // turn around for ~1.2s looking for their body or 64m translucent nametag BEFORE claiming we can't see them!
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
        if (adminTurnId != null) {
            ev.addProperty("adminTurnId", adminTurnId);
        }
        if (bot != null) {
            ev.add("state", buildStateSnapshot(bot.getServer()));
        }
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

    /**
     * Non-Omniscient Damage Event:
     * Hides sniper name/UUID when shot from outside FOV, and only names trap culprits if witnessed!
     */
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
        if (bot != null) {
            ev.addProperty("queueRemaining", bot.getController().getPendingBlockTaskCount());
        }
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

    public static JsonObject buildStateSnapshot(MinecraftServer server) {
        long t0 = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        AgentPlayer bot = AgentLifecycleManager.getBot();
        boolean online = bot != null && !bot.isRemoved();
        SnapshotCacheKey curKey = online
            ? new SnapshotCacheKey(
                LIFE_EPOCH.get(),
                STATE_SEQ.get(),
                bot.serverLevel().dimension().location().toString(),
                bot.getId(),
                Math.round(bot.getHealth() * 10.0f),
                bot.hurtTime > 0,
                bot.getFoodData().getFoodLevel(),
                true
            )
            : new SnapshotCacheKey(LIFE_EPOCH.get(), STATE_SEQ.get(), "", -1, 0, false, 0, false);

        JsonObject cached = cachedSnapshotPayload;
        if (cached != null && isSnapshotCacheValid(cachedSnapshotKey, curKey, cachedSnapshotAtMs, nowMs, SNAPSHOT_CACHE_TTL_MS)) {
            return cached.deepCopy();
        }

        JsonObject root = new JsonObject();
        root.addProperty("type", "state");
        root.addProperty("lifeEpoch", curKey.lifeEpoch());
        root.addProperty("stateSeq", curKey.stateSeq());
        if (!online) {
            root.addProperty("online", false);
            cachedSnapshotKey = curKey;
            cachedSnapshotPayload = root;
            cachedSnapshotAtMs = nowMs;
            return root.deepCopy();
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
        root.addProperty("mood", Math.round(bot.getController().getCompanion().getMoodWanderlust() * 100.0) / 100.0);
        root.add("activeGoals", bot.getController().getGoalContracts().toJsonSummary());
        root.addProperty("solidBlocks", bot.getController().countSolidBlocksInHotbar());
        root.addProperty("hasFood", bot.getController().findEdibleSlot() >= 0);
        HomesteadManager hm = bot.getController().getHomesteadManager();
        root.addProperty("homestead", hm.describeStatus());
        root.addProperty("siteInsecurity", Math.round(hm.getSiteInsecurity() * 100.0) / 100.0);
        root.addProperty("activeProject", bot.getController().getAutonomyEngine().describeActiveProject());
        root.addProperty("pendingBlockTasks", bot.getController().getPendingBlockTaskCount());
        root.addProperty("activeBlockTask", bot.getController().describeActiveBlockTask());

        SubjectiveWorldView wv = bot.getController().getWorldView();
        LocalVoxelGrid.NbvResult nbv = wv.getLastNbv();
        BlockPos botBp = bot.blockPosition();
        JsonObject spatial = new JsonObject();
        spatial.addProperty("skyExposed", wv.isOnTrueOpenSurface(bot.serverLevel(), botBp));
        spatial.addProperty("isSubterranean", wv.isSubterranean(bot.serverLevel(), botBp));
        spatial.addProperty("opticalFrontierCount", nbv.opticalFrontierCount());
        spatial.addProperty("opennessRatio", Math.round(nbv.opennessRatio() * 100.0) / 100.0);
        double skyExitDist = wv.getTopologyGraph().getNearestSkyNodeDistance(botBp);
        spatial.addProperty("nearestSkyExitDist", skyExitDist >= 0.0 ? Math.round(skyExitDist * 10.0) / 10.0 : -1.0);
        spatial.addProperty("topologyNodes", wv.getTopologyGraph().getNodeCount());
        root.add("spatialContext", spatial);
        if (hm.hasHomestead() && !hm.getBelievedStockSnapshot().isEmpty()) {
            JsonObject l3Obj = new JsonObject();
            for (var e : hm.getPrioritizedBelievedStock(36).entrySet()) {
                l3Obj.addProperty(e.getKey(), e.getValue());
            }
            root.add("believedHomeChest", l3Obj);
        }
        if (hm.hasHomestead() && !hm.getBelievedFurnaceStockSnapshot().isEmpty()) {
            JsonObject furnObj = new JsonObject();
            for (var e : hm.getBelievedFurnaceStockSnapshot().entrySet()) {
                furnObj.addProperty(e.getKey(), e.getValue());
            }
            root.add("believedHomeFurnace", furnObj);
        }
        List<EphemeralBlockTracker.FootprintEntry> fieldWs = EphemeralBlockTracker.listTrackedWorkstations(
            bot.serverLevel(), botBp, 64.0
        );
        if (!fieldWs.isEmpty()) {
            fieldWs.sort(Comparator.<EphemeralBlockTracker.FootprintEntry, Boolean>comparing(
                    EphemeralBlockTracker.FootprintEntry::isFurnace).reversed()
                .thenComparingDouble(e -> botBp.distSqr(e.pos())));
            JsonArray wsArr = new JsonArray();
            int cap = Math.min(8, fieldWs.size());
            for (int i = 0; i < cap; i++) {
                EphemeralBlockTracker.FootprintEntry fe = fieldWs.get(i);
                BlockPos fp = fe.pos();
                JsonObject wo = new JsonObject();
                wo.addProperty("type", fe.blockId);
                wo.addProperty("x", fp.getX());
                wo.addProperty("y", fp.getY());
                wo.addProperty("z", fp.getZ());
                wo.addProperty("dist", Math.round(Math.sqrt(botBp.distSqr(fp)) * 10.0) / 10.0);
                if (fe.isFurnace()) {
                    boolean lit = bot.serverLevel().isLoaded(fp)
                        && bot.serverLevel().getBlockState(fp)
                            .getOptionalValue(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT).orElse(false);
                    wo.addProperty("lit", lit);
                }
                wo.addProperty("released", fe.scopeReleased);
                wsArr.add(wo);
            }
            root.add("fieldWorkstations", wsArr);
        }

        JsonObject equipped = new JsonObject();
        equipped.addProperty("mainHand", itemIdOrNone(bot.getMainHandItem()));
        equipped.addProperty("offhand", itemIdOrNone(bot.getOffhandItem()));
        equipped.addProperty("head", itemIdOrNone(bot.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.HEAD)));
        equipped.addProperty("chest", itemIdOrNone(bot.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST)));
        equipped.addProperty("legs", itemIdOrNone(bot.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.LEGS)));
        equipped.addProperty("feet", itemIdOrNone(bot.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.FEET)));
        root.add("equipped", equipped);
        root.addProperty("offhand", itemIdOrNone(bot.getOffhandItem()));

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

        JsonObject allInv = new JsonObject();
        for (var entry : InventoryManager.summarizeAllItems(bot).entrySet()) {
            allInv.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("inventory", allInv);

        // S1 <-> S2 Perceptual Symmetry (Zero 128x48x128 Full-World Scan!):
        // Reuse TacticalBlackboard's 20Hz perception beliefs directly for mobs & players, plus a tight 18m vehicle check.
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        Vec3 botLook = bot.getLookAngle().normalize();
        var level = bot.serverLevel();
        JsonArray entities = new JsonArray();
        List<Entity> nearby = new ArrayList<>(16);
        Set<UUID> seenEntityIds = new HashSet<>(24);

        // 1. Players in same dimension (O(online players), reusing TBB belief before fallback check)
        for (ServerPlayer sp : level.players()) {
            if (sp == bot || !sp.isAlive()) continue;
            if (bot.distanceToSqr(sp) > 64.0 * 64.0) continue;
            TacticalBlackboard.EntityBelief pb = tbb.getBelief(sp.getUUID());
            boolean perceived = (pb != null && (pb.visibleNow || pb.nametagSeenNow))
                || TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, sp);
            if (perceived && seenEntityIds.add(sp.getUUID())) {
                nearby.add(sp);
            }
        }

        // 2. Visible non-player LivingEntities directly from TacticalBlackboard's 20Hz cache (O(beliefs), zero AABB scan!)
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.visibleNow || b.isPlayer) continue;
            if (!seenEntityIds.add(b.uuid)) continue;
            Entity ent = level.getEntity(b.uuid);
            if (ent instanceof LivingEntity le && le.isAlive() && bot.distanceToSqr(le) <= 28.0 * 28.0) {
                nearby.add(le);
            }
        }

        // 3. Nearby rideable vehicles (tight 18m radius, distance-sorted, capped LOS checks)
        List<Entity> vehicleCandidates = level.getEntities(bot, bot.getBoundingBox().inflate(18.0, 8.0, 18.0),
            e -> {
                if (!e.isAlive() || !(e instanceof AbstractBoat || e instanceof AbstractMinecart)) return false;
                Vec3 delta = e.position().subtract(bot.getEyePosition());
                double dSq = delta.lengthSqr();
                return dSq <= 16.0 || (dSq > 1e-4 && botLook.dot(delta.normalize()) > 0.05);
            });
        if (vehicleCandidates.size() > 1) {
            vehicleCandidates.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        }
        int vehicleRayCap = Math.min(vehicleCandidates.size(), 6);
        for (int i = 0; i < vehicleRayCap; i++) {
            Entity veh = vehicleCandidates.get(i);
            if (SubjectiveWorldView.hasTrueVisualLine(bot, veh.position().add(0, 0.4, 0))
                && seenEntityIds.add(veh.getUUID())) {
                nearby.add(veh);
            }
        }

        nearby.sort((a, b) -> {
            TacticalBlackboard.EntityBelief ba = tbb.getBelief(a.getUUID());
            TacticalBlackboard.EntityBelief bb2 = tbb.getBelief(b.getUUID());
            double da = ba != null ? bot.position().distanceToSqr(ba.laggedPos) : bot.distanceToSqr(a);
            double db = bb2 != null ? bot.position().distanceToSqr(bb2.laggedPos) : bot.distanceToSqr(b);
            return Double.compare(da, db);
        });
        int limit = Math.min(nearby.size(), 16);
        for (int i = 0; i < limit; i++) {
            Entity e = nearby.get(i);
            JsonObject eo = new JsonObject();
            eo.addProperty("uuid", e.getUUID().toString());
            eo.addProperty("name", e.getName().getString());
            eo.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath());

            TacticalBlackboard.EntityBelief belief = tbb.getBelief(e.getUUID());
            boolean nametagOnly = false;
            if (e instanceof ServerPlayer sp) {
                if (belief != null && (belief.visibleNow || belief.nametagSeenNow)) {
                    nametagOnly = !belief.visibleNow && belief.nametagSeenNow;
                } else {
                    nametagOnly = TacticalBlackboard.canPerceiveEntityVisually(bot, sp) == 0;
                }
                eo.addProperty("isPlayer", true);
                if (nametagOnly) {
                    // Never leak isAdmin or exact coords on a through-wall nametag!
                    eo.addProperty("nametagThroughWall", true);
                    eo.addProperty("sector", coarseDirectionSector(e.getX() - bot.getX(), e.getZ() - bot.getZ()));
                    entities.add(eo);
                    continue;
                }
                eo.addProperty("isAdmin", CompatBridge.isAdmin(sp));
            }

            Vec3 perceivedPos = (belief != null && belief.laggedPos != null) ? belief.laggedPos : e.position();
            eo.addProperty("dist", Math.round(bot.position().distanceTo(perceivedPos) * 10.0) / 10.0);
            eo.addProperty("x", Math.round(perceivedPos.x));
            eo.addProperty("y", Math.round(perceivedPos.y));
            eo.addProperty("z", Math.round(perceivedPos.z));

            if (e instanceof LivingEntity le) {
                if (belief != null) {
                    eo.addProperty("hpBand", belief.estimatedHpBand());
                    if (e instanceof ServerPlayer) {
                        if (belief.habits.samples >= 6) {
                            eo.addProperty("habits", belief.habits.toCompactSummary());
                        }
                        String socialSummary = belief.social.toCompactSummary(nowMs);
                        if (!socialSummary.isEmpty()) {
                            eo.addProperty("social", socialSummary);
                        }
                    }
                    if (belief.profile.isImminentExplosion(le)) {
                        eo.addProperty("imminentExplosion", true);
                    }
                } else {
                    eo.addProperty("hpBand", "healthy");
                }
                boolean faintInvisible = belief != null && belief.uncertaintyRadius > 0.0;
                ItemStack main = faintInvisible ? ItemStack.EMPTY : le.getMainHandItem();
                if (!main.isEmpty()) {
                    eo.addProperty("mainHand", BuiltInRegistries.ITEM.getKey(main.getItem()).getPath());
                }
                if (le.isCrouching()) eo.addProperty("crouching", true);
                if (tbb.perceptionQueue.didPerceiveSwingRecently(le.getUUID(), nowMs, 600L)) eo.addProperty("swinging", true);
                if (!faintInvisible && le.isUsingItem() && !le.getUseItem().isEmpty()) {
                    eo.addProperty("usingItem", BuiltInRegistries.ITEM.getKey(le.getUseItem().getItem()).getPath());
                }
                if (le.isPassenger() && le.getVehicle() != null) {
                    eo.addProperty("riding", BuiltInRegistries.ENTITY_TYPE.getKey(le.getVehicle().getType()).getPath());
                }
                if (belief != null && belief.social.isBeingWatched()) {
                    eo.addProperty("lookingAtMe", true);
                }
            }
            if (e instanceof AbstractBoat || e instanceof AbstractMinecart || e instanceof AbstractHorse) {
                eo.addProperty("rideable", true);
            }
            entities.add(eo);
        }
        root.add("nearby", entities);

        // STRICT FOV + LOS Dropped Items: cone-filter & distance-sort FIRST, then cap raycasts to <= 16 nearest!
        JsonArray dropped = new JsonArray();
        List<ItemEntity> itemCandidates = level.getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(14.0),
            e -> {
                if (!e.isAlive() || e.getItem().isEmpty()) return false;
                Vec3 delta = e.position().subtract(bot.getEyePosition());
                double dSq = delta.lengthSqr();
                return dSq <= 16.0 || (dSq > 1e-4 && botLook.dot(delta.normalize()) > 0.05);
            }
        );
        if (itemCandidates.size() > 1) {
            itemCandidates.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        }
        int maxItemRays = Math.min(itemCandidates.size(), 16);
        int collectedItems = 0;
        for (int i = 0; i < maxItemRays && collectedItems < 10; i++) {
            ItemEntity ie = itemCandidates.get(i);
            if (!SubjectiveWorldView.hasTrueVisualLine(bot, ie.position().add(0, 0.25, 0))) continue;
            JsonObject io = new JsonObject();
            io.addProperty("item", BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).getPath());
            io.addProperty("count", ie.getItem().getCount());
            io.addProperty("dist", Math.round(bot.distanceTo(ie) * 10.0) / 10.0);
            io.addProperty("x", Math.round(ie.getX()));
            io.addProperty("y", Math.round(ie.getY()));
            io.addProperty("z", Math.round(ie.getZ()));
            dropped.add(io);
            collectedItems++;
        }
        root.add("droppedItems", dropped);

        root.addProperty("combatStance", bot.getController().getTacticalCombat().getCurrentStance().name());
        root.addProperty("opponentIntent", bot.getController().getTacticalCombat().getCurrentIntent().name());
        root.addProperty("encirclement", Math.round(bot.getController().getTacticalCombat().getEncirclementIndex() * 100.0) / 100.0);
        root.addProperty("blindRatio", Math.round(bot.getController().getTacticalBlackboard().getBlindRatio() * 100.0) / 100.0);
        root.addProperty("weakestDir", bot.getController().getTacticalCombat().getWeakestDirectionName());
        root.addProperty("llmPosture", bb.effectivePosture());
        // Only compute 11x11 egocentric grid when in active combat/flee/seek (eliminates 121-column scan on casual chat!)
        ActiveCheck: {
            AgentController.ActiveBehavior ab = bot.getController().getActiveBehavior();
            if (ab == AgentController.ActiveBehavior.COMBAT || ab == AgentController.ActiveBehavior.FLEE
                || ab == AgentController.ActiveBehavior.SEEK_LOS) {
                root.addProperty("egocentricGrid", TacticalCombatSystem.buildEgocentricGrid(bot, bot.getController().getActiveCombatEntity()));
            }
        }

        cachedSnapshotKey = curKey;
        cachedSnapshotPayload = root;
        cachedSnapshotAtMs = nowMs;

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        if (elapsedMs >= SLOW_OP_WARN_MS) {
            LOGGER.warn("[LuminaAgent][Perf] BridgeServer.buildStateSnapshot took {}ms (nearby={}, itemCand={})",
                elapsedMs, entities.size(), itemCandidates.size());
        }
        return root.deepCopy();
    }

    private static void applyTacticalIntent(AgentPlayer bot, AgentBlackboard bb, JsonObject obj) {
        long now = System.currentTimeMillis();
        long ttlMs = Math.max(1500L, Math.min(5500L, getLong(obj, "ttlMs", 4000L)));
        if (obj.has("posture")) {
            String p = getStr(obj, "posture", "AUTO").toUpperCase();
            if (p.equals("AUTO") || p.equals("PRESS") || p.equals("KITE") || p.equals("BREAKOUT") || p.equals("FEINT") || p.equals("HOLD")) {
                bb.llmPosture = p;
            }
        }
        if (obj.has("riskTolerance")) {
            bb.llmRiskTolerance = Math.max(0.2, Math.min(0.95, getFiniteDouble(obj, "riskTolerance", bb.llmRiskTolerance)));
        }
        if (obj.has("gambleTollDiscount")) {
            bb.llmGambleDiscount = Math.max(0.3, Math.min(1.0, getFiniteDouble(obj, "gambleTollDiscount", bb.llmGambleDiscount)));
        }
        if (obj.has("anchorDx") || obj.has("anchorDz")) {
            double dx = Math.max(-12.0, Math.min(12.0, getFiniteDouble(obj, "anchorDx", 0.0)));
            double dz = Math.max(-12.0, Math.min(12.0, getFiniteDouble(obj, "anchorDz", 0.0)));
            bb.llmAnchorDx = dx;
            bb.llmAnchorDz = dz;
            bb.llmAnchorWorldPos = (Math.hypot(dx, dz) > 0.25) ? bot.position().add(dx, 0.0, dz) : null;
        }
        if (obj.has("anchorWeight")) {
            bb.llmAnchorWeight = Math.max(0.0, Math.min(1.5, getFiniteDouble(obj, "anchorWeight", bb.llmAnchorWeight)));
        }
        if (obj.has("aggression")) {
            bb.llmAggression = Math.max(0.0, Math.min(1.0, getFiniteDouble(obj, "aggression", bb.llmAggression)));
        }
        if (obj.has("spacingBias")) {
            bb.llmSpacingBias = Math.max(-2.0, Math.min(4.0, getFiniteDouble(obj, "spacingBias", bb.llmSpacingBias)));
        }
        if (obj.has("coverBias")) {
            bb.llmCoverBias = Math.max(0.0, Math.min(1.0, getFiniteDouble(obj, "coverBias", bb.llmCoverBias)));
        }
        bb.llmPolicyStartMs = now;
        bb.llmPolicyExpireMs = now + ttlMs;
    }

    private static void offerBounded(ConcurrentLinkedQueue<QueuedCommand> q, QueuedCommand cmd, int maxSize) {
        while (q.size() >= maxSize) {
            if (q.poll() == null) break;
        }
        q.offer(cmd);
    }

    private static String coarseDirectionSector(double dx, double dz) {
        if (Math.hypot(dx, dz) < 1.0) return "NEAR";
        // MC coordinates: -Z = N, +X = E, +Z = S, -X = W
        double deg = Math.toDegrees(Math.atan2(dx, -dz));
        if (deg < 0) deg += 360.0;
        String[] sectors = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return sectors[(int) Math.round(deg / 45.0) % 8];
    }

    /** Registers a short-lived admin turn token (up to MAX_ADMIN_OPS_PER_TURN ops within ttlMs) — package-private for tests. */
    static void registerAdminTurnForTest(String turnId, long expiresAtMs, int maxOps) {
        VALID_ADMIN_TURNS.put(turnId, new AdminTurnGrant(expiresAtMs, new java.util.concurrent.atomic.AtomicInteger(maxOps)));
    }

    static boolean consumeOrValidateAdminTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) return false;
        AdminTurnGrant grant = VALID_ADMIN_TURNS.get(turnId);
        if (grant == null) return false;
        if (System.currentTimeMillis() > grant.expiresAtMs()) {
            VALID_ADMIN_TURNS.remove(turnId, grant);
            return false;
        }
        int rem = grant.remainingOps().decrementAndGet();
        if (rem <= 0) {
            VALID_ADMIN_TURNS.remove(turnId, grant);
        }
        return rem >= 0;
    }

    private static void pruneExpiredAdminTurns() {
        long now = System.currentTimeMillis();
        VALID_ADMIN_TURNS.entrySet().removeIf(e -> e.getValue().expiresAtMs() < now);
    }

    private static void sendCmdResult(ClientSession session, JsonObject req, boolean ok, String detail) {
        JsonObject res = new JsonObject();
        res.addProperty("type", "cmd_result");
        if (req.has("id")) res.add("id", req.get("id"));
        res.addProperty("ok", ok);
        res.addProperty("detail", detail);
        res.addProperty("lifeEpoch", LIFE_EPOCH.get());
        res.addProperty("stateSeq", STATE_SEQ.get());
        session.send(res);
    }

    private static void broadcast(JsonObject obj) {
        if (!obj.has("lifeEpoch")) obj.addProperty("lifeEpoch", LIFE_EPOCH.get());
        if (!obj.has("stateSeq")) obj.addProperty("stateSeq", STATE_SEQ.get());
        for (ClientSession s : SESSIONS) {
            s.send(obj);
        }
    }

    private static String itemIdOrNone(ItemStack st) {
        if (st == null || st.isEmpty()) return "none";
        return BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
    }

    /**
     * Least-privilege admin command allowlist validator:
     * Strips leading '/' and optional 'minecraft:' namespace, rejects control chars & command-chaining roots
     * like 'execute'/'function', and requires an exact root match against {@code allowedRoots}.
     */
    static boolean isAllowedAdminCommand(@Nullable String rawCmd, @Nullable java.util.Collection<String> allowedRoots) {
        if (rawCmd == null || allowedRoots == null || allowedRoots.isEmpty()) return false;
        String trimmed = rawCmd.trim();
        if (trimmed.startsWith("/")) trimmed = trimmed.substring(1).trim();
        if (trimmed.isEmpty()) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') return false;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        int sp = trimmed.indexOf(' ');
        String root = (sp >= 0 ? lower.substring(0, sp) : lower);
        if (root.startsWith("minecraft:")) {
            root = root.substring("minecraft:".length());
        }
        if (root.isEmpty() || "execute".equals(root) || "function".equals(root)) return false;
        // Block destructive mass selectors & dangerous subcommands/entities even inside allowlisted roots
        if (lower.contains("@a") || lower.contains("@e") || lower.contains("@r")) return false;
        if (lower.contains("command_block") || lower.contains("tnt_minecart")) return false;
        if ("mv".equals(root) && (lower.contains(" delete") || lower.contains(" remove") || lower.contains(" regen"))) {
            return false;
        }
        for (String allowed : allowedRoots) {
            if (allowed != null && root.equals(allowed.trim().toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    static String getStr(JsonObject obj, String key, String def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsString();
        } catch (Exception e) {
            return def;
        }
    }

    static int getInt(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    static long getLong(JsonObject obj, String key, long def) {
        Long v = getLongOrNull(obj, key);
        return v != null ? v : def;
    }

    static double getFiniteDouble(JsonObject obj, String key, double def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            double v = el.getAsDouble();
            return Double.isFinite(v) ? v : def;
        } catch (Exception e) {
            return def;
        }
    }

    static boolean getBool(JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }

    static @Nullable Long getLongOrNull(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsLong();
        } catch (Exception e) {
            return null;
        }
    }

    private static double clampWeight(double v) {
        if (!Double.isFinite(v)) return 1.0;
        return Math.max(0.0, Math.min(3.0, v));
    }

    static GoalContractManager.PredicateSpec parsePredicate(JsonObject o) {
        GoalContractManager.PredicateSpec p = new GoalContractManager.PredicateSpec();
        p.type = getStr(o, "type", "");
        p.target = getStr(o, "target", "");
        p.item = getStr(o, "item", "");
        p.valueStr = getStr(o, "valueStr", "");
        p.radius = getFiniteDouble(o, "radius", p.radius);
        p.value = getFiniteDouble(o, "value", p.value);
        p.minValue = getFiniteDouble(o, "minValue", p.minValue);
        p.x = getInt(o, "x", 0);
        p.y = getInt(o, "y", 0);
        p.z = getInt(o, "z", 0);
        return p;
    }
}
