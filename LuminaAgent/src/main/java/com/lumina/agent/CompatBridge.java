package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;

/**
 * Zero-hard-dependency reflection bridges for LuminaModels, EasyAuth, and Flan land claims.
 */
public final class CompatBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

    // Lazy reflective handles for Flan (io.github.flemmli97.flan.api.ClaimHandler)
    private static volatile boolean flanProbed = false;
    private static volatile boolean flanPresent = false;
    private static Method flanCanInteractMethod = null;
    private static Method flanGetStorageMethod = null;
    private static volatile Method flanGetForPermCheckMethod = null;
    private static Object permBreak = null;
    private static Object permPlace = null;
    private static Object permCanStay = null;
    private static Object permBucket = null;
    private static Object permOpenContainer = null;
    private static Object permDoor = null;
    private static Object permInteractBlock = null;

    private CompatBridge() {}

    public static boolean isAdmin(ServerPlayer player) {
        if (player == null) return false;
        if (player instanceof AgentPlayer) return false;
        if (player.hasPermissions(2)) return true;
        String uuidStr = player.getUUID().toString();
        for (String extra : AgentConfig.get().extraAdminUuids) {
            if (uuidStr.equalsIgnoreCase(extra)) return true;
        }
        return false;
    }

    private static void initFlanIfNeeded() {
        if (flanProbed) return;
        synchronized (CompatBridge.class) {
            if (flanProbed) return;
            try {
                Class<?> claimHandlerCls = Class.forName("io.github.flemmli97.flan.api.ClaimHandler");
                Class<?> builtinPermCls = Class.forName("io.github.flemmli97.flan.api.permission.BuiltinPermission");

                for (Method m : claimHandlerCls.getMethods()) {
                    if ("canInteract".equals(m.getName()) && m.getParameterCount() == 3) {
                        flanCanInteractMethod = m;
                    } else if ("getPermissionStorage".equals(m.getName()) && m.getParameterCount() == 1) {
                        flanGetStorageMethod = m;
                    }
                }
                permBreak = readStaticField(builtinPermCls, "BREAK");
                permPlace = readStaticField(builtinPermCls, "PLACE");
                permCanStay = readStaticField(builtinPermCls, "CANSTAY");
                permBucket = readStaticField(builtinPermCls, "BUCKET");
                permOpenContainer = readStaticField(builtinPermCls, "OPENCONTAINER");
                permDoor = readStaticField(builtinPermCls, "DOOR");
                permInteractBlock = readStaticField(builtinPermCls, "INTERACTBLOCK");

                flanPresent = (flanCanInteractMethod != null && permBreak != null && permPlace != null);
                if (flanPresent) {
                    LOGGER.info("[LuminaAgent] Hooked Flan ClaimHandler API for claim-aware pathfinding & world safety");
                }
            } catch (ClassNotFoundException ignored) {
                flanPresent = false;
            } catch (Throwable t) {
                LOGGER.warn("[LuminaAgent] Flan API probe failed, defaulting to permissive claim checks: {}", t.toString());
                flanPresent = false;
            } finally {
                flanProbed = true;
            }
        }
    }

    private static Object readStaticField(Class<?> cls, String name) {
        try {
            Field f = cls.getField(name);
            return f.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private record ClaimCacheEntry(boolean value, long expireTick) {}
    private static final java.util.concurrent.ConcurrentHashMap<Long, ClaimCacheEntry> INSIDE_CLAIM_CACHE = new java.util.concurrent.ConcurrentHashMap<>(256);
    private static final java.util.concurrent.ConcurrentHashMap<Long, ClaimCacheEntry> PERM_CLAIM_CACHE = new java.util.concurrent.ConcurrentHashMap<>(512);
    private static final long CLAIM_CACHE_TTL_TICKS = 100L;

    private static long packClaimCell4(int dimHash, int x, int y, int z) {
        long cx = (x >> 2) & 0x3FFFFFL;
        long cz = (z >> 2) & 0x3FFFFFL;
        long cy = ((y >> 2) + 512) & 0x3FFL;
        long dh = (dimHash & 0x3FFL);
        return (dh << 54) | (cx << 32) | (cz << 10) | cy;
    }

    private static boolean checkFlanPerm(ServerPlayer player, BlockPos pos, Object permObj) {
        initFlanIfNeeded();
        if (!flanPresent || permObj == null || player == null || pos == null) return true;
        ServerLevel level = player.serverLevel();
        long tick = level.getGameTime();
        long key = packClaimCell4(
            System.identityHashCode(level.dimension()) ^ (player.getId() * 31) ^ System.identityHashCode(permObj),
            pos.getX(), pos.getY(), pos.getZ()
        );
        ClaimCacheEntry cached = PERM_CLAIM_CACHE.get(key);
        if (cached != null && tick <= cached.expireTick()) {
            return cached.value();
        }
        try {
            Object res = flanCanInteractMethod.invoke(null, player, pos, permObj);
            boolean allowed = !(res instanceof Boolean b) || b;
            if (PERM_CLAIM_CACHE.size() > 2048) PERM_CLAIM_CACHE.clear();
            PERM_CLAIM_CACHE.put(key, new ClaimCacheEntry(allowed, tick + CLAIM_CACHE_TTL_TICKS));
            return allowed;
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean canBreakInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permBreak);
    }

    public static boolean canPlaceInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permPlace);
    }

    public static boolean canStayInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permCanStay);
    }

    public static boolean canUseBucketInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permBucket) && checkFlanPerm(player, pos, permPlace);
    }

    public static boolean canOpenContainerInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permOpenContainer);
    }

    public static boolean canUseDoorInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permDoor);
    }

    public static boolean canInteractBlockInClaim(ServerPlayer player, BlockPos pos) {
        return checkFlanPerm(player, pos, permInteractBlock);
    }

    /**
     * Strict Wild-Only Edit Check for Autonomous Homestead/Harvesting:
     * Rejects ANY inside-claim block (even permissive claims) and verifies both BREAK + PLACE permissions.
     */
    public static boolean canEditClaim(ServerPlayer player, BlockPos pos) {
        if (player == null || pos == null) return false;
        if (isInsideAnyClaim(player.serverLevel(), pos)) return false;
        return canBreakInClaim(player, pos) && canPlaceInClaim(player, pos);
    }

    public static boolean canInteractEntityInClaim(ServerPlayer player, net.minecraft.world.entity.Entity entity) {
        if (player == null || entity == null) return false;
        BlockPos p = entity.blockPosition();
        return !isInsideAnyClaim(player.serverLevel(), p) && canInteractBlockInClaim(player, p);
    }

    /**
     * Returns true if {@code pos} lies inside an actual player/admin claim (as opposed to wilderness GlobalClaim).
     */
    public static boolean isInsideAnyClaim(ServerLevel level, BlockPos pos) {
        initFlanIfNeeded();
        if (!flanPresent || flanGetStorageMethod == null || level == null || pos == null) return false;
        long tick = level.getGameTime();
        long key = packClaimCell4(System.identityHashCode(level.dimension()), pos.getX(), pos.getY(), pos.getZ());
        ClaimCacheEntry cached = INSIDE_CLAIM_CACHE.get(key);
        if (cached != null && tick <= cached.expireTick()) {
            return cached.value();
        }
        try {
            Object storage = flanGetStorageMethod.invoke(null, level);
            if (storage == null) return false;
            Method getter = flanGetForPermCheckMethod;
            if (getter == null) {
                for (Method m : storage.getClass().getMethods()) {
                    if ("getForPermissionCheck".equals(m.getName()) && m.getParameterCount() == 1) {
                        getter = m;
                        flanGetForPermCheckMethod = m;
                        break;
                    }
                }
            }
            if (getter == null) return false;
            Object container = getter.invoke(storage, pos);
            boolean inside = container != null && !"GlobalClaim".equals(container.getClass().getSimpleName());
            if (INSIDE_CLAIM_CACHE.size() > 1024) INSIDE_CLAIM_CACHE.clear();
            INSIDE_CLAIM_CACHE.put(key, new ClaimCacheEntry(inside, tick + CLAIM_CACHE_TTL_TICKS));
            return inside;
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Binds the configured trusted Figura model (e.g. DaFeiYu_Winter/DaFeiYu_Winter) via LuminaModels
     * and broadcasts it immediately to all online players.
     */
    @SuppressWarnings("unchecked")
    public static void bindLuminaModel(MinecraftServer server, ServerPlayer bot, String modelKey) {
        if (modelKey == null || modelKey.isBlank()) return;
        try {
            Class<?> configCls = Class.forName("com.lumina.models.config.ModelConfig");
            Field selectionsField = configCls.getField("SELECTIONS");
            Map<UUID, String> selections = (Map<UUID, String>) selectionsField.get(null);
            selections.put(bot.getUUID(), modelKey);

            Class<?> syncCls = Class.forName("com.lumina.models.server.SyncManager");
            Method syncAll = syncCls.getMethod("syncPlayerToAll", MinecraftServer.class, ServerPlayer.class);
            syncAll.invoke(null, server, bot);
            LOGGER.info("[LuminaAgent] Bound LuminaModels '{}' to {} ({})", modelKey, bot.getGameProfile().getName(), bot.getUUID());
        } catch (ClassNotFoundException e) {
            LOGGER.debug("[LuminaAgent] LuminaModels not present, skipping model bind");
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Failed to bind LuminaModels '{}': {}", modelKey, e.toString());
        }
    }

    public static void notifyLuminaDisconnect(MinecraftServer server, ServerPlayer bot) {
        try {
            Class<?> syncCls = Class.forName("com.lumina.models.server.SyncManager");
            Method onDisconnect = syncCls.getMethod("onDisconnect", MinecraftServer.class, ServerPlayer.class);
            onDisconnect.invoke(null, server, bot);
        } catch (ClassNotFoundException ignored) {
        } catch (Exception e) {
            LOGGER.debug("[LuminaAgent] Failed to notify LuminaModels disconnect: {}", e.toString());
        }
    }

    /**
     * Marks the virtual AgentPlayer as authenticated in EasyAuth so movement, combat,
     * block interaction, and chat are never blocked by EasyAuth's unauthenticated restrictions.
     */
    public static void authenticateEasyAuth(MinecraftServer server, ServerPlayer bot) {
        try {
            Class<?> playerAuthCls = Class.forName("xyz.nikitacartes.easyauth.utils.PlayerAuth");
            if (playerAuthCls.isInstance(bot)) {
                Method setAuth = playerAuthCls.getMethod("easyAuth$setAuthenticated", boolean.class);
                setAuth.invoke(bot, true);
                try {
                    Method setSkip = playerAuthCls.getMethod("easyAuth$canSkipAuth");
                    setSkip.invoke(bot);
                } catch (NoSuchMethodException ignored) {}
                LOGGER.info("[LuminaAgent] Authenticated {} via EasyAuth PlayerAuth interface", bot.getGameProfile().getName());
            }
        } catch (ClassNotFoundException e) {
            LOGGER.debug("[LuminaAgent] EasyAuth not present, skipping auth");
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] EasyAuth reflective auth failed, trying fallback login: {}", e.toString());
            try {
                String pwd = AgentConfig.get().easyAuthPassword;
                if (pwd != null && !pwd.isBlank()) {
                    server.getCommands().performPrefixedCommand(bot.createCommandSourceStack(), "login " + pwd);
                }
            } catch (Exception ignored) {}
        }
    }
}
