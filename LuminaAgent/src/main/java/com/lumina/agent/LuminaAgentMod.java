package com.lumina.agent;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LuminaAgentMod implements DedicatedServerModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

    @Override
    public void onInitializeServer() {
        AgentConfig.load();
        SensitiveAuditManager.load();
        EphemeralBlockTracker.load();
        HomesteadManager.forAgentName(AgentConfig.get().botName);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            AgentCommands.register(dispatcher)
        );

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            AtomicJsonStore.ensureRunning();
            BridgeServer.start(server);
            // Defer to first server tick so WorldManager/Fantasy finishes loading custom dimensions
            server.execute(() -> {
                for (ServerLevel lvl : server.getAllLevels()) {
                    String dimId = lvl.dimension().location().toString();
                    if (AgentConfig.get().keepInventoryCustomDimensions.contains(dimId)) {
                        lvl.getGameRules().getRule(GameRules.RULE_KEEPINVENTORY).set(true, server);
                        boolean verified = lvl.getGameRules().getBoolean(GameRules.RULE_KEEPINVENTORY);
                        LOGGER.info("[LuminaAgent] Enabled keepInventory=true on custom dimension {} (verified={})", dimId, verified);
                    }
                }
            });
            String ver = net.fabricmc.loader.api.FabricLoader.getInstance()
                .getModContainer("lumina_agent")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("dev");
            LOGGER.info("[LuminaAgent] v{} initialized (bot={}, model={}, bridge={}:{})",
                ver,
                AgentConfig.get().botName, AgentConfig.get().modelKey,
                AgentConfig.get().bridgeBind, AgentConfig.get().bridgePort);
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            AgentLifecycleManager.despawn(server, "server_stopping");
            BridgeServer.stop();
            AtomicJsonStore.flushAndShutdown(3_000L);
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            BridgeServer.tickCommandBudget(server);
            AgentLifecycleManager.tick(server);
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer player = handler.player;
            if (player instanceof AgentPlayer) return;
            AgentLifecycleManager.onRealPlayerJoin(server, player);
            // Slight delay or immediate audit notification for admins
            SensitiveAuditManager.notifyAdminOnJoin(player);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (handler.player instanceof AgentPlayer) return;
            AgentLifecycleManager.onRealPlayerLeave(server);
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            if (sender instanceof AgentPlayer) return;
            String text = message.signedContent();
            if (text != null && !text.isBlank()) {
                BridgeServer.emitChatEvent(sender, text, false);
            }
        });

        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (player instanceof ServerPlayer sp && !(sp instanceof AgentPlayer)) {
                PlayerSabotageTracker.onPlayerBreakBlock(sp, pos, state);
            }
        });

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (!world.isClientSide() && player instanceof ServerPlayer sp && !(sp instanceof AgentPlayer)) {
                BlockPos placedPos = hitResult.getBlockPos().relative(hitResult.getDirection());
                PlayerSabotageTracker.onPlayerUseItemOnBlock(sp, placedPos, sp.getItemInHand(hand));
            }
            return InteractionResult.PASS;
        });

        // Notify Brain whenever Deepseek defeats a player or Iron Golem so victories are celebrated & remembered!
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            AgentPlayer bot = AgentLifecycleManager.getBot();
            if (bot == null || entity == bot) return;
            boolean killedByBot = (damageSource.getEntity() == bot) || (entity.getKillCredit() == bot);
            if (killedByBot && (entity instanceof ServerPlayer || entity instanceof net.minecraft.world.entity.animal.IronGolem)) {
                BridgeServer.emitKillEvent(bot, entity.getName().getString(), entity instanceof ServerPlayer, damageSource.getMsgId());
            }
        });
    }
}
