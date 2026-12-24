package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Conservative, low-false-positive tracker for deliberate player obstruction & indirect environmental harm.
 * - Ignores casual nearby building/mining so Deepseek doesn't falsely accuse players.
 * - Per-player 25s cooldown to avoid nagging.
 * - Strict cause-effect matching for indirect damage attribution (never blames normal block placement for natural lava).
 */
public final class PlayerSabotageTracker {
    public record WorldEdit(
        UUID playerUuid,
        String playerName,
        String action,   // "placed_on_bot", "broke_under_feet", "hazard"
        String detail,
        BlockPos pos,
        long timestampMs
    ) {}

    private static final Deque<WorldEdit> RECENT_EDITS = new ConcurrentLinkedDeque<>();
    private static final Map<UUID, Long> PER_PLAYER_NOTIFY_COOLDOWN = new ConcurrentHashMap<>();
    private static final long MEMORY_WINDOW_MS = 10_000L;
    private static final long NOTIFY_COOLDOWN_MS = 25_000L;

    private PlayerSabotageTracker() {}

    public static void onPlayerBreakBlock(ServerPlayer player, BlockPos pos, BlockState state) {
        if (player instanceof AgentPlayer) return;
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.level() != player.level()) return;

        // Only care if player broke the EXACT block directly beneath Deepseek's feet!
        BlockPos underFeet = bot.blockPosition().below();
        if (!pos.equals(underFeet)) return;

        String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        WorldEdit edit = new WorldEdit(player.getUUID(), player.getGameProfile().getName(), "broke_under_feet", blockId, pos.immutable(), System.currentTimeMillis());
        record(edit);
        bot.getController().onExternalPathDisrupted();
        notifySabotageIfReady(bot, player, "挖掉了你脚下的 " + blockId, pos);
    }

    public static void onPlayerUseItemOnBlock(ServerPlayer player, BlockPos placedPos, ItemStack stack) {
        if (player instanceof AgentPlayer || stack.isEmpty()) return;
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null || bot.level() != player.level()) return;

        double distSq = bot.blockPosition().distSqr(placedPos);
        if (distSq > 25.0) return;

        Item item = stack.getItem();
        boolean isHazardItem = item == Items.LAVA_BUCKET || item == Items.FLINT_AND_STEEL || item == Items.FIRE_CHARGE || item == Items.TNT;
        boolean isBlock = item instanceof BlockItem;
        if (!isHazardItem && !isBlock) return;

        String itemId = BuiltInRegistries.ITEM.getKey(item).getPath();

        if (isHazardItem && distSq <= 12.25) { // Within 3.5 blocks
            WorldEdit edit = new WorldEdit(player.getUUID(), player.getGameProfile().getName(), "hazard", itemId, placedPos.immutable(), System.currentTimeMillis());
            record(edit);
            notifySabotageIfReady(bot, player, "在你身边使用了危险物品 " + itemId, placedPos);
            return;
        }

        // For normal blocks: ONLY flag if placed directly inside/adjacent to Deepseek's body (<= 1.2 blocks)
        // while she is actively trying to move through it (not casual nearby building!)
        if (isBlock && distSq <= 1.5) {
            boolean activelyBlocked = bot.getController().isPosOnCurrentPath(placedPos) || placedPos.equals(bot.blockPosition());
            if (activelyBlocked) {
                WorldEdit edit = new WorldEdit(player.getUUID(), player.getGameProfile().getName(), "placed_on_bot", itemId, placedPos.immutable(), System.currentTimeMillis());
                record(edit);
                bot.getController().onExternalPathDisrupted();
                notifySabotageIfReady(bot, player, "故意在你脸上/脚边放了 " + itemId + " 堵路", placedPos);
            }
        }
    }

    /**
     * Strict cause-and-effect attribution: NEVER blames players for natural lava or unrelated falls.
     */
    @Nullable
    public static WorldEdit findIndirectCulprit(AgentPlayer bot, String damageType) {
        prune();
        BlockPos botPos = bot.blockPosition();
        for (WorldEdit e : RECENT_EDITS) {
            if (e.pos().distSqr(botPos) > 36.0) continue;
            if (("lava".equals(damageType) || "inFire".equals(damageType) || "onFire".equals(damageType))
                && "hazard".equals(e.action())) {
                return e;
            }
            if ("fall".equals(damageType) && "broke_under_feet".equals(e.action())) {
                return e;
            }
            if ("inWall".equals(damageType) && "placed_on_bot".equals(e.action())) {
                return e;
            }
            if (damageType.contains("explosion") && "hazard".equals(e.action()) && e.detail().contains("tnt")) {
                return e;
            }
        }
        return null;
    }

    public static void clear() {
        RECENT_EDITS.clear();
        PER_PLAYER_NOTIFY_COOLDOWN.clear();
    }

    private static void record(WorldEdit edit) {
        RECENT_EDITS.addFirst(edit);
        while (RECENT_EDITS.size() > 20) {
            RECENT_EDITS.removeLast();
        }
        prune();
    }

    private static void prune() {
        long cutoff = System.currentTimeMillis() - MEMORY_WINDOW_MS;
        RECENT_EDITS.removeIf(e -> e.timestampMs() < cutoff);
    }

    private static void notifySabotageIfReady(AgentPlayer bot, ServerPlayer culprit, String description, BlockPos pos) {
        long now = System.currentTimeMillis();
        Long prev = PER_PLAYER_NOTIFY_COOLDOWN.get(culprit.getUUID());
        if (prev != null && now - prev < NOTIFY_COOLDOWN_MS) return;
        PER_PLAYER_NOTIFY_COOLDOWN.put(culprit.getUUID(), now);
        BridgeServer.emitSabotageEvent(bot, culprit.getGameProfile().getName(), culprit.getUUID().toString(), description, pos);
    }
}
