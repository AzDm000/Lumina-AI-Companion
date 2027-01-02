package com.lumina.agent;

import com.mojang.authlib.GameProfile;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.UUID;

/**
 * Single-instance lifecycle manager for Deepseek.
 * Handles auto-sleep (despawn to free resources when no real players are online)
 * and timely auto-wake when any real player joins.
 */
public final class AgentLifecycleManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

    public enum Mode {
        AUTO,
        FORCED_AWAKE,
        FORCED_SLEEP
    }

    @Nullable private static AgentPlayer activeBot = null;
    private static Mode mode = Mode.AUTO;
    private static int wakeCountdownTicks = -1;
    private static int sleepCountdownTicks = -1;
    private static int modelRebindTicks = -1;
    private static final java.util.Deque<Long> RECENT_DEATH_TIMESTAMPS = new java.util.ArrayDeque<>();

    private AgentLifecycleManager() {}

    @Nullable
    public static AgentPlayer getBot() {
        return activeBot;
    }

    public static boolean isOnline() {
        return activeBot != null && !activeBot.isRemoved();
    }

    public static Mode getMode() {
        return mode;
    }

    public static void setMode(MinecraftServer server, Mode newMode) {
        mode = newMode;
        wakeCountdownTicks = -1;
        sleepCountdownTicks = -1;
        if (newMode == Mode.FORCED_AWAKE && !isOnline()) {
            spawn(server, null);
        } else if (newMode == Mode.FORCED_SLEEP && isOnline()) {
            despawn(server, "admin_forced_sleep");
        } else if (newMode == Mode.AUTO) {
            evaluateAutoState(server);
        }
    }

    public static int countRealPlayers(MinecraftServer server) {
        int count = 0;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!(p instanceof AgentPlayer)) {
                count++;
            }
        }
        return count;
    }

    public static void onRealPlayerJoin(MinecraftServer server, ServerPlayer joined) {
        sleepCountdownTicks = -1;
        if (mode == Mode.AUTO && !isOnline() && wakeCountdownTicks < 0) {
            wakeCountdownTicks = Math.max(20, AgentConfig.get().wakeDelaySeconds * 20);
            LOGGER.info("[LuminaAgent] Real player {} joined; scheduling {} wake in {}s",
                joined.getGameProfile().getName(), AgentConfig.get().botName, AgentConfig.get().wakeDelaySeconds);
        } else if (isOnline()) {
            // Re-sync DaFeiYu_Winter model to newly joined player after LuminaModels handshake
            modelRebindTicks = 30;
        }
    }

    public static void onRealPlayerLeave(MinecraftServer server) {
        // Note: onDisconnect fires while player may still be in playerList; evaluate on next tick
        if (mode == Mode.AUTO && AgentConfig.get().autoSleepWhenEmpty) {
            // Schedule check; tick() will confirm realCount == 0
            if (isOnline() && sleepCountdownTicks < 0) {
                sleepCountdownTicks = Math.max(100, AgentConfig.get().emptyGraceSeconds * 20);
            }
        }
    }

    public static void tick(MinecraftServer server) {
        if (modelRebindTicks > 0) {
            modelRebindTicks--;
            if (modelRebindTicks == 0 && activeBot != null) {
                CompatBridge.bindLuminaModel(server, activeBot, AgentConfig.get().modelKey);
            }
        }

        if (mode != Mode.AUTO) return;

        int realPlayers = countRealPlayers(server);

        if (realPlayers > 0) {
            sleepCountdownTicks = -1;
            if (!isOnline()) {
                if (wakeCountdownTicks < 0) {
                    wakeCountdownTicks = Math.max(20, AgentConfig.get().wakeDelaySeconds * 20);
                } else if (--wakeCountdownTicks == 0) {
                    wakeCountdownTicks = -1;
                    spawn(server, null);
                }
            }
        } else {
            wakeCountdownTicks = -1;
            if (isOnline() && AgentConfig.get().autoSleepWhenEmpty) {
                if (sleepCountdownTicks < 0) {
                    sleepCountdownTicks = Math.max(100, AgentConfig.get().emptyGraceSeconds * 20);
                } else if (--sleepCountdownTicks == 0) {
                    sleepCountdownTicks = -1;
                    despawn(server, "server_empty_idle_sleep");
                }
            }
        }
    }

    private static void evaluateAutoState(MinecraftServer server) {
        int realPlayers = countRealPlayers(server);
        if (realPlayers > 0 && !isOnline()) {
            wakeCountdownTicks = 20;
        } else if (realPlayers == 0 && isOnline() && AgentConfig.get().autoSleepWhenEmpty) {
            sleepCountdownTicks = Math.max(100, AgentConfig.get().emptyGraceSeconds * 20);
        }
    }

    public static boolean spawn(MinecraftServer server, @Nullable ServerPlayer nearPlayer) {
        if (isOnline()) return true;

        AgentConfig cfg = AgentConfig.get();
        String name = cfg.botName;
        UUID uuid = UUIDUtil.createOfflinePlayerUUID(name);

        // Guard against a real player already using the name
        ServerPlayer existing = server.getPlayerList().getPlayer(uuid);
        if (existing != null && !(existing instanceof AgentPlayer)) {
            LOGGER.warn("[LuminaAgent] Cannot spawn {}: UUID already occupied by a real player", name);
            return false;
        }

        ServerLevel targetLevel = server.overworld();
        double x, y, z;
        float yaw = 0f, pitch = 0f;
        GameType gm = GameType.SURVIVAL;

        // If no explicit nearPlayer given, pick first online real player when saved state is missing or in the void
        ServerPlayer fallbackAnchor = nearPlayer;
        if (fallbackAnchor == null) {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (!(p instanceof AgentPlayer)) {
                    fallbackAnchor = p;
                    break;
                }
            }
        }

        boolean validSaved = false;
        if (nearPlayer == null && cfg.lastState != null) {
            ResourceLocation dimLoc = ResourceLocation.tryParse(cfg.lastState.dimension);
            if (dimLoc != null) {
                ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, dimLoc);
                ServerLevel savedLvl = server.getLevel(key);
                if (savedLvl != null && cfg.lastState.y >= savedLvl.getMinY() + 2) {
                    targetLevel = savedLvl;
                    validSaved = true;
                }
            }
        }

        if (nearPlayer != null) {
            targetLevel = nearPlayer.serverLevel();
            BlockPos safe = findSafeStandableNear(targetLevel, nearPlayer.blockPosition(), 4);
            if (safe != null) {
                x = safe.getX() + 0.5;
                y = safe.getY();
                z = safe.getZ() + 0.5;
            } else if (nearPlayer.onGround()) {
                x = nearPlayer.getX();
                y = nearPlayer.getY();
                z = nearPlayer.getZ();
            } else {
                BlockPos sp = targetLevel.getSharedSpawnPos();
                BlockPos spSafe = findSafeStandableNear(targetLevel, sp, 6);
                x = (spSafe != null ? spSafe.getX() : sp.getX()) + 0.5;
                y = spSafe != null ? spSafe.getY() : Math.max(targetLevel.getMinY() + 2, sp.getY() + 1.0);
                z = (spSafe != null ? spSafe.getZ() : sp.getZ()) + 0.5;
            }
            yaw = nearPlayer.getYRot();
        } else if (validSaved) {
            BlockPos savedBp = BlockPos.containing(cfg.lastState.x, cfg.lastState.y, cfg.lastState.z);
            BlockPos safeSaved = (!Pathfinder.isHazard(targetLevel, savedBp)
                && !Pathfinder.isHazard(targetLevel, savedBp.below())
                && targetLevel.getBlockState(savedBp).getCollisionShape(targetLevel, savedBp).isEmpty())
                ? null
                : findSafeStandableNear(targetLevel, savedBp, 5);
            if (safeSaved != null) {
                x = safeSaved.getX() + 0.5;
                y = safeSaved.getY();
                z = safeSaved.getZ() + 0.5;
            } else {
                x = cfg.lastState.x;
                y = cfg.lastState.y;
                z = cfg.lastState.z;
            }
            yaw = cfg.lastState.yaw;
            pitch = cfg.lastState.pitch;
            gm = "creative".equalsIgnoreCase(cfg.lastState.gameMode) ? GameType.CREATIVE : GameType.SURVIVAL;
        } else if (fallbackAnchor != null) {
            targetLevel = fallbackAnchor.serverLevel();
            BlockPos safe = findSafeStandableNear(targetLevel, fallbackAnchor.blockPosition(), 4);
            if (safe != null) {
                x = safe.getX() + 0.5;
                y = safe.getY();
                z = safe.getZ() + 0.5;
            } else if (fallbackAnchor.onGround()) {
                x = fallbackAnchor.getX();
                y = fallbackAnchor.getY();
                z = fallbackAnchor.getZ();
            } else {
                BlockPos sp = targetLevel.getSharedSpawnPos();
                BlockPos spSafe = findSafeStandableNear(targetLevel, sp, 6);
                x = (spSafe != null ? spSafe.getX() : sp.getX()) + 0.5;
                y = spSafe != null ? spSafe.getY() : Math.max(targetLevel.getMinY() + 2, sp.getY() + 1.0);
                z = (spSafe != null ? spSafe.getZ() : sp.getZ()) + 0.5;
            }
            yaw = fallbackAnchor.getYRot();
        } else {
            BlockPos spawnPos = targetLevel.getSharedSpawnPos();
            int safeY = targetLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, spawnPos.getX(), spawnPos.getZ());
            x = spawnPos.getX() + 0.5;
            y = Math.max(safeY + 1.0, spawnPos.getY() + 1.0);
            z = spawnPos.getZ() + 0.5;
        }

        GameProfile profile = new GameProfile(uuid, name);
        FakeClientConnection conn = new FakeClientConnection();
        try {
            AgentPlayer bot = new AgentPlayer(server, targetLevel, profile, conn);
            CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);

            // Register into Minecraft PlayerList cleanly so all vanilla & Fabric mods see Deepseek as a real player
            server.getPlayerList().placeNewPlayer(conn, bot, cookie);
            bot.connection = new FakePacketListener(server, conn, bot, cookie);

            // Ensure Deepseek never spawns dead from stale playerdata NBT
            if (bot.getHealth() <= 0.0f || bot.isDeadOrDying()) {
                bot.setHealth(bot.getMaxHealth());
                bot.deathTime = 0;
            }
            bot.getFoodData().setFoodLevel(20);
            bot.clearFire();
            bot.resetFallDistance();
            bot.setDeltaMovement(Vec3.ZERO);

            // Place at saved/requested safe position & mode
            bot.teleportTo(targetLevel, x, y, z, Set.of(), yaw, pitch, true);
            bot.setGameMode(gm);
            bot.refreshDimensions();

            // Mark authenticated in EasyAuth and bind DaFeiYu_Winter in LuminaModels
            CompatBridge.authenticateEasyAuth(server, bot);
            CompatBridge.bindLuminaModel(server, bot, cfg.modelKey);
            modelRebindTicks = 30; // Re-broadcast after 1.5s to ensure late clients receive it

            activeBot = bot;
            BridgeServer.bumpLifeEpoch("spawn");
            LOGGER.info("[LuminaAgent] Spawned {} at {} ({}, {}, {}) mode={}",
                name, targetLevel.dimension().location(), Math.round(x), Math.round(y), Math.round(z), gm.getName());
            BridgeServer.emitLifecycleEvent("online", "Deepseek joined the server");
            return true;
        } catch (Throwable t) {
            LOGGER.error("[LuminaAgent] Failed to spawn {} (isolated to prevent server crash; backing off 30s)", name, t);
            conn.closeVirtual();
            activeBot = null;
            // Back off cleanly instead of permanently locking mode=FORCED_SLEEP on transient spawn errors!
            wakeCountdownTicks = 600;
            return false;
        }
    }

    public static void despawn(MinecraftServer server, String reason) {
        despawn(server, reason, true);
    }

    public static void despawn(MinecraftServer server, String reason, boolean persistState) {
        if (activeBot == null) return;
        AgentPlayer bot = activeBot;
        activeBot = null;

        try {
            if (persistState && !bot.isDeadOrDying() && bot.getY() >= bot.serverLevel().getMinY() + 2) {
                saveState(bot);
            }
            bot.getController().stopAll(reason);
            PlayerSabotageTracker.clear();
            CompatBridge.notifyLuminaDisconnect(server, bot);
            server.getPlayerList().remove(bot);
            bot.getFakeConnection().closeVirtual();
            LOGGER.info("[LuminaAgent] Despawned {} (reason: {})", bot.getGameProfile().getName(), reason);
        } catch (Exception e) {
            LOGGER.error("[LuminaAgent] Error during despawn", e);
        }
        BridgeServer.bumpLifeEpoch("despawn:" + reason);
        BridgeServer.emitLifecycleEvent("sleeping", reason);
    }

    public static void respawnAgent(MinecraftServer server, @Nullable Entity killer) {
        if (activeBot == null) return;
        AgentPlayer bot = activeBot;

        long now = System.currentTimeMillis();
        RECENT_DEATH_TIMESTAMPS.addLast(now);
        while (!RECENT_DEATH_TIMESTAMPS.isEmpty() && now - RECENT_DEATH_TIMESTAMPS.peekFirst() > 120_000L) {
            RECENT_DEATH_TIMESTAMPS.removeFirst();
        }
        int recentDeathStreak = RECENT_DEATH_TIMESTAMPS.size();

        boolean agreedSpar = bot.getController().getGoalContracts().hasActiveSparGoal();
        ServerLevel overworld = server.overworld();
        java.util.List<AgentConfig.HomeNode> owHomes = HomeGravityField.list(HomeGravityField.OVERWORLD_DIM);

        ServerLevel targetLevel = overworld;
        double rx, ry, rz;

        // Progressive anti-spawn-camp radius expansion when dying >= 3 times within 120s!
        double scatterRadius = recentDeathStreak >= 4 ? 56.0 : (recentDeathStreak == 3 ? 32.0 : 14.0);

        if (agreedSpar && killer instanceof ServerPlayer kp && kp.level() == bot.serverLevel() && recentDeathStreak < 5) {
            targetLevel = bot.serverLevel();
            double angle = bot.getRandom().nextDouble() * Math.PI * 2.0;
            int candX = (int) Math.round(kp.getX() + Math.cos(angle) * scatterRadius);
            int candZ = (int) Math.round(kp.getZ() + Math.sin(angle) * scatterRadius);
            int safeY = targetLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, candX, candZ);
            rx = candX + 0.5;
            ry = Math.max(targetLevel.getMinY() + 2, safeY + 1.0);
            rz = candZ + 0.5;
        } else if (!owHomes.isEmpty()) {
            // Normal survival death -> respawn at her Overworld Home (with escalating scatter if spawn-camped at home!)
            AgentConfig.HomeNode home = owHomes.get(0);
            BlockPos base = new BlockPos(home.x, home.y, home.z);
            if (recentDeathStreak >= 3) {
                double angle = bot.getRandom().nextDouble() * Math.PI * 2.0;
                int cx = (int) Math.round(home.x + Math.cos(angle) * scatterRadius);
                int cz = (int) Math.round(home.z + Math.sin(angle) * scatterRadius);
                int sy = overworld.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz);
                base = new BlockPos(cx, Math.max(overworld.getMinY() + 2, sy + 1), cz);
            }
            BlockPos safe = findSafeStandableNear(overworld, base, 5);
            rx = (safe != null ? safe.getX() : base.getX()) + 0.5;
            ry = safe != null ? safe.getY() : base.getY();
            rz = (safe != null ? safe.getZ() : base.getZ()) + 0.5;
        } else {
            // Homeless fallback -> Overworld shared spawn (with escalating scatter on 3+ consecutive deaths)
            BlockPos sp = overworld.getSharedSpawnPos();
            if (recentDeathStreak >= 3) {
                double angle = bot.getRandom().nextDouble() * Math.PI * 2.0;
                int cx = (int) Math.round(sp.getX() + Math.cos(angle) * scatterRadius);
                int cz = (int) Math.round(sp.getZ() + Math.sin(angle) * scatterRadius);
                int sy = overworld.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz);
                sp = new BlockPos(cx, Math.max(overworld.getMinY() + 2, sy + 1), cz);
            }
            BlockPos spSafe = findSafeStandableNear(overworld, sp, 6);
            int safeY = overworld.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sp.getX(), sp.getZ());
            rx = (spSafe != null ? spSafe.getX() : sp.getX()) + 0.5;
            ry = spSafe != null ? spSafe.getY() : Math.max(safeY + 1.0, sp.getY() + 1.0);
            rz = (spSafe != null ? spSafe.getZ() : sp.getZ()) + 0.5;
        }

        // True in-place respawn: NO leave/join spam and NO redundant LuminaModels NBT reload on clients!
        boolean changedDim = (bot.serverLevel() != targetLevel);
        bot.performInPlaceRespawn(targetLevel, rx, ry, rz);
        if (changedDim) {
            CompatBridge.bindLuminaModel(server, bot, AgentConfig.get().modelKey);
        }
        saveState(bot);
        LOGGER.info("[LuminaAgent] Respawned {} in-place at {} ({}, {}, {})",
            bot.getGameProfile().getName(), targetLevel.dimension().location(), Math.round(rx), Math.round(ry), Math.round(rz));
        BridgeServer.bumpLifeEpoch("respawned");
        BridgeServer.emitLifecycleEvent("respawned", "In-place respawn complete");
    }

    /**
     * Searches nearby cells for a genuinely standable, non-hazard landing spot (prevents void/wall respawns).
     * Prefers distances in [1.5, 3.0] blocks around the anchor so the bot appears neatly beside the player.
     */
    @Nullable
    private static BlockPos findSafeStandableNear(ServerLevel level, BlockPos center, int radius) {
        BlockPos best = null;
        double bestScore = -Double.MAX_VALUE;
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = 2; dy >= -4; dy--) {
                        BlockPos cand = center.offset(dx, dy, dz);
                        if (cand.getY() < level.getMinY() + 2) continue;
                        if (Pathfinder.isStandable(level, cand, false)
                            && !Pathfinder.isHazard(level, cand)
                            && !Pathfinder.isHazard(level, cand.below())) {
                            double dist = Math.hypot(dx, dz);
                            double score = -Math.abs(dist - 2.2) - Math.abs(dy) * 0.5;
                            if (score > bestScore) {
                                bestScore = score;
                                best = cand.immutable();
                            }
                            break;
                        }
                    }
                }
            }
        }
        return best;
    }

    public static void saveState(AgentPlayer bot) {
        AgentConfig.SavedState st = new AgentConfig.SavedState();
        st.dimension = bot.serverLevel().dimension().location().toString();
        st.x = bot.getX();
        st.y = bot.getY();
        st.z = bot.getZ();
        st.yaw = bot.getYRot();
        st.pitch = bot.getXRot();
        st.gameMode = bot.gameMode.getGameModeForPlayer().getName();
        AgentConfig.get().lastState = st;
        AgentConfig.save();
    }

    public static void broadcastBotChat(MinecraftServer server, String message) {
        if (message == null || message.isBlank()) return;
        AgentPlayer bot = activeBot;
        if (bot != null && !bot.isRemoved()) {
            // Send via authentic vanilla PlayerChatMessage channel (bound to AgentPlayer's real GameProfile & UUID)
            // so clients & client mods treat Deepseek identically to a real player without regex-scraping SystemChat!
            PlayerChatMessage chatMsg = PlayerChatMessage.unsigned(bot.getUUID(), message);
            server.getPlayerList().broadcastChatMessage(chatMsg, bot, ChatType.bind(ChatType.CHAT, bot));
            return;
        }
        String name = AgentConfig.get().botName;
        Component formatted = Component.literal("<" + name + "> ")
            .withStyle(ChatFormatting.AQUA)
            .append(Component.literal(message).withStyle(ChatFormatting.WHITE));
        server.getPlayerList().broadcastSystemMessage(formatted, false);
    }
}
