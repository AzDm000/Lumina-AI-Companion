package com.lumina.agent;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;

/**
 * Zero-hard-dependency reflection bridges for LuminaModels and EasyAuth, plus admin permission checks.
 */
public final class CompatBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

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
