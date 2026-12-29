package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Witness-Gated Sabotage Tracker & SubjectiveWorldView Block-Event Hook (v2.0):
 * - Feeds unobserved nearby block edits into SubjectiveWorldView (so Deepseek retains her old terrain memory
 *   and forms acoustic suspicion hotspots instead of X-raying player traps!).
 * - Strictly attributes sabotage/traps ONLY to witnessed suspects (players actually seen in FOV recently!).
 *   If an unseen/command-invisible prankster sets a trap, Deepseek reacts to the trap without omnisciently naming them!
 */
public final class PlayerSabotageTracker {
    public record WorldEdit(
        @Nullable UUID playerUuid,
        String playerName, // Empty string when culprit was NOT witnessed!
        String action,
        String detail,
        BlockPos pos,
        long timestampMs,
        boolean witnessed
    ) {}

    private final Deque<WorldEdit> recentEdits = new ConcurrentLinkedDeque<>();
    private final Map<UUID, Long> perPlayerNotifyCooldown = new ConcurrentHashMap<>();
    private static final long MEMORY_WINDOW_MS = 12_000L;
    private static final long NOTIFY_COOLDOWN_MS = 25_000L;

    public PlayerSabotageTracker() {}

    public static void onPlayerBreakBlock(ServerPlayer player, BlockPos pos, BlockState oldState) {
        if (player instanceof AgentPlayer) return;
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.level() != player.level()) return;
        bot.getController().getSabotageTracker().handlePlayerBreakBlock(bot, player, pos, oldState);
    }

    public void handlePlayerBreakBlock(AgentPlayer bot, ServerPlayer player, BlockPos pos, BlockState oldState) {
        // 1. Always feed SubjectiveWorldView so unseen edits behind walls stay in private belief overlay!
        bot.getController().getWorldView().onExternalBlockChanged(
            bot.serverLevel(), bot, pos, oldState, Blocks.AIR.defaultBlockState()
        );

        BlockPos underFeet = bot.blockPosition().below();
        if (!pos.equals(underFeet)) return;

        boolean witnessed = isSuspectWitnessed(bot, player);
        String culpritName = witnessed ? player.getGameProfile().getName() : "";
        UUID culpritId = witnessed ? player.getUUID() : null;
        String blockId = BuiltInRegistries.BLOCK.getKey(oldState.getBlock()).getPath();

        record(new WorldEdit(culpritId, culpritName, "broke_under_feet", blockId, pos.immutable(), System.currentTimeMillis(), witnessed));
        bot.getController().onExternalPathDisrupted();

        if (witnessed) {
            notifySabotageIfReady(bot, player.getUUID(), culpritName, "broke_under_feet:" + blockId, pos);
        } else {
            BridgeServer.emitActionEvent(bot, "unseen_harassment", "support_removed block=" + blockId + " witness=none");
        }
    }

    public static void onPlayerUseItemOnBlock(ServerPlayer player, BlockPos placedPos, ItemStack stack) {
        if (player instanceof AgentPlayer || stack.isEmpty()) return;
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.level() != player.level()) return;
        bot.getController().getSabotageTracker().handlePlayerUseItemOnBlock(bot, player, placedPos, stack);
    }

    public void handlePlayerUseItemOnBlock(AgentPlayer bot, ServerPlayer player, BlockPos placedPos, ItemStack stack) {
        Item item = stack.getItem();
        if (item instanceof BlockItem bi) {
            // Feed SubjectiveWorldView before placement mutates world (oldState is current pre-place state!)
            BlockState oldState = bot.serverLevel().getBlockState(placedPos);
            bot.getController().getWorldView().onExternalBlockChanged(
                bot.serverLevel(), bot, placedPos, oldState, bi.getBlock().defaultBlockState()
            );
        }

        double distSq = bot.blockPosition().distSqr(placedPos);
        if (distSq > 25.0) return;

        boolean isHazardItem = item == Items.LAVA_BUCKET || item == Items.FLINT_AND_STEEL || item == Items.FIRE_CHARGE || item == Items.TNT;
        boolean isBlock = item instanceof BlockItem;
        if (!isHazardItem && !isBlock) return;

        boolean witnessed = isSuspectWitnessed(bot, player);
        String culpritName = witnessed ? player.getGameProfile().getName() : "";
        UUID culpritId = witnessed ? player.getUUID() : null;
        String itemId = BuiltInRegistries.ITEM.getKey(item).getPath();

        if (isHazardItem && distSq <= 12.25) {
            record(new WorldEdit(culpritId, culpritName, "hazard", itemId, placedPos.immutable(), System.currentTimeMillis(), witnessed));
            if (witnessed) {
                notifySabotageIfReady(bot, player.getUUID(), culpritName, "hazard_item:" + itemId, placedPos);
            }
            return;
        }

        if (isBlock && distSq <= 1.5) {
            boolean activelyBlocked = bot.getController().isPosOnCurrentPath(placedPos) || placedPos.equals(bot.blockPosition());
            if (activelyBlocked) {
                record(new WorldEdit(culpritId, culpritName, "placed_on_bot", itemId, placedPos.immutable(), System.currentTimeMillis(), witnessed));
                bot.getController().onExternalPathDisrupted();
                if (witnessed) {
                    notifySabotageIfReady(bot, player.getUUID(), culpritName, "blocked_path:" + itemId, placedPos);
                } else {
                    BridgeServer.emitActionEvent(bot, "unseen_harassment", "path_blocked pos=" + placedPos.toShortString() + " witness=none");
                }
            }
        }
    }

    private static boolean isSuspectWitnessed(AgentPlayer bot, ServerPlayer suspect) {
        if (TacticalBlackboard.canPerceiveEntityVisually(bot, suspect) > 0) return true;
        return bot.getController().getTacticalBlackboard().hasWitnessedPlayerRecently(suspect.getUUID(), 15_000L);
    }

    @Nullable
    public static WorldEdit findIndirectCulprit(AgentPlayer bot, String damageType) {
        return bot.getController().getSabotageTracker().findIndirectCulpritFor(bot, damageType);
    }

    @Nullable
    public WorldEdit findIndirectCulpritFor(AgentPlayer bot, String damageType) {
        prune();
        BlockPos botPos = bot.blockPosition();
        for (WorldEdit e : recentEdits) {
            if (e.pos().distSqr(botPos) > 36.0) continue;
            boolean match = (("lava".equals(damageType) || "inFire".equals(damageType) || "onFire".equals(damageType)) && "hazard".equals(e.action()))
                || ("fall".equals(damageType) && "broke_under_feet".equals(e.action()))
                || ("inWall".equals(damageType) && "placed_on_bot".equals(e.action()))
                || (damageType.contains("explosion") && "hazard".equals(e.action()) && e.detail().contains("tnt"));
            if (match) return e;
        }
        return null;
    }

    public static void clear() {
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot != null) {
            bot.getController().getSabotageTracker().clearInstance();
        }
    }

    public void clearInstance() {
        recentEdits.clear();
        perPlayerNotifyCooldown.clear();
    }

    private void record(WorldEdit edit) {
        recentEdits.addFirst(edit);
        while (recentEdits.size() > 24) {
            recentEdits.removeLast();
        }
        prune();
    }

    private void prune() {
        long cutoff = System.currentTimeMillis() - MEMORY_WINDOW_MS;
        recentEdits.removeIf(e -> e.timestampMs() < cutoff);
    }

    private void notifySabotageIfReady(AgentPlayer bot, UUID culpritUuid, String culpritName, String description, BlockPos pos) {
        long now = System.currentTimeMillis();
        Long prev = perPlayerNotifyCooldown.get(culpritUuid);
        if (prev != null && now - prev < NOTIFY_COOLDOWN_MS) return;
        perPlayerNotifyCooldown.put(culpritUuid, now);
        BridgeServer.emitSabotageEvent(bot, culpritName, culpritUuid.toString(), description, pos);
    }
}
