package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Domain ExecutionSession for Atomic 4-Phase Sustainable Tree Harvesting:
 * CHOP_TRUNK -> CLEAR_LEAVES_FOR_SAPLING -> COLLECT_DROPS -> REPLANT_SAPLING.
 * Extracted out of {@link AutonomyEngine} with unified pause/cancel lifecycle cleanup.
 */
public final class TreeHarvestSession implements ExecutionSession {

    public enum Phase {
        NONE,
        CHOP_TRUNK,
        CLEAR_LEAVES_FOR_SAPLING,
        COLLECT_DROPS,
        REPLANT_SAPLING
    }

    public interface Host {
        void markProgress();
        void recordSelfHarvestSpot(BlockPos pos, double radius, int sweepTicks);
        void recordPendingHarvestAttribution(ServerLevel level, BlockPos pos, BlockState preBreak, int prevInvTotal);
        void onLogBrokenResetWildernessHops();
        void clearPendingLootSweep();
        int countTotalInventoryItems(Inventory inv);
        boolean canInventoryAccept(Inventory inv, ItemStack stack);
        int findSaplingSlot(Inventory inv, @Nullable Item preferredSapling);
        @Nullable Item matchingSaplingForLog(net.minecraft.world.level.block.Block logBlock);
        void pickupDropsAroundWithEviction(ServerLevel level, AgentPlayer bot, BlockPos center, double radius);
    }

    private final Host host;
    private Phase phase = Phase.NONE;
    @Nullable private BlockPos soilPos = null;
    @Nullable private BlockPos activeBlockPos = null;
    @Nullable private Item saplingItem = null;
    private int leavesBroken = 0;
    private int dropsSweepTicks = 0;
    private int sessionTicks = 0;
    private int reachStallTicks = 0;
    private double approachBestDist = Double.MAX_VALUE;
    private int approachNoProgressTicks = 0;
    private boolean paused = false;
    private long pausedAtMs = 0L;
    @Nullable private String sessionDimension = null;
    private boolean trunkSubstantiallyTouched = false;
    private boolean finalizerOnly = false;
    private boolean completed = false;
    private final Map<BlockPos, Long> failedTreeCooldowns = new HashMap<>();

    public TreeHarvestSession(Host host) {
        this.host = host;
    }

    @Override
    public String sessionName() {
        return "tree_harvest";
    }

    @Override
    public boolean isActive() {
        return phase != Phase.NONE && !paused;
    }

    public boolean isPaused() {
        return phase != Phase.NONE && paused;
    }

    /** True once at least 1 trunk log was actually broken and replanting teardown has not yet finished. */
    public boolean needsFinalizerTeardown() {
        return phase != Phase.NONE && soilPos != null && trunkSubstantiallyTouched;
    }

    /**
     * RAII Finalizer transition: skips chopping any remaining logs when the parent wood goal is already
     * satisfied, and runs the mandatory CLEAR_LEAVES_FOR_SAPLING -> COLLECT_DROPS -> REPLANT_SAPLING teardown.
     */
    public void enterFinalizerTeardown() {
        if (!needsFinalizerTeardown()) {
            resetState();
            return;
        }
        finalizerOnly = true;
        paused = false;
        if (phase == Phase.CHOP_TRUNK) {
            phase = Phase.CLEAR_LEAVES_FOR_SAPLING;
            activeBlockPos = null;
            reachStallTicks = 0;
        }
    }

    /**
     * Continuous spatial-temporal resume utility U_resume in [0, 0.85]:
     * Higher commitment once the trunk was actually cut (0.85 vs 0.45), decaying smoothly with
     * commute distance (28m scale) and pause duration (90s scale).
     */
    public static double computeResumeUtility(double distBlocks, double pausedSec, boolean trunkSubstantiallyTouched) {
        double base = trunkSubstantiallyTouched ? 0.85 : 0.45;
        return base * Math.exp(-Math.max(0.0, distBlocks) / 28.0) * Math.exp(-Math.max(0.0, pausedSec) / 90.0);
    }

    /** Checks whether an active or paused tree session remains within its spatial-temporal validity envelope. */
    public boolean hasResumableOrFinalizerWork(ServerLevel level, AgentPlayer bot, long nowMs) {
        if (phase == Phase.NONE || soilPos == null) return false;
        if (sessionDimension != null && !sessionDimension.equals(level.dimension().location().toString())) {
            resetState();
            return false;
        }
        if (!paused) return true;
        double dist = bot.position().distanceTo(Vec3.atBottomCenterOf(soilPos.above()));
        double pausedSec = Math.max(0.0, (nowMs - pausedAtMs) / 1000.0);
        if (computeResumeUtility(dist, pausedSec, trunkSubstantiallyTouched) < 0.22) {
            AgentTelemetryProbe.record("AUTONOMY", "TREE_PAUSE_EXPIRED", 0L,
                String.format("soil=%s dist=%.1f pausedSec=%.1f touched=%s",
                    soilPos.toShortString(), dist, pausedSec, trunkSubstantiallyTouched));
            resetState();
            return false;
        }
        return true;
    }

    @Override
    public boolean isCompleted() {
        return completed;
    }

    public Set<BlockPos> getFailedTreePositions() {
        return failedTreeCooldowns.keySet();
    }

    public boolean isTreeOnCooldown(BlockPos pos, long nowMs) {
        failedTreeCooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
        return failedTreeCooldowns.containsKey(pos);
    }

    public void pruneCooldowns(long nowMs) {
        failedTreeCooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
    }

    public void startTree(ServerLevel level, AgentPlayer bot, BlockPos baseLogPos) {
        BlockState baseLog = level.getBlockState(baseLogPos);
        soilPos = baseLogPos.below().immutable();
        activeBlockPos = baseLogPos.immutable();
        saplingItem = host.matchingSaplingForLog(baseLog.getBlock());
        phase = Phase.CHOP_TRUNK;
        leavesBroken = 0;
        dropsSweepTicks = 0;
        sessionTicks = 0;
        reachStallTicks = 0;
        approachBestDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(baseLogPos));
        approachNoProgressTicks = 0;
        paused = false;
        pausedAtMs = 0L;
        sessionDimension = level.dimension().location().toString();
        trunkSubstantiallyTouched = false;
        finalizerOnly = false;
        completed = false;
        AgentTelemetryProbe.record("AUTONOMY", "TREE_SESSION_START", 0L,
            "base=" + baseLogPos.toShortString() + " log=" + BuiltInRegistries.BLOCK.getKey(baseLog.getBlock()).getPath());
    }

    /**
     * True suspend (Pause != Cancel): freezes transient approach counters and clears stale target lock
     * while preserving phase, soilPos, saplingItem, and trunkSubstantiallyTouched so combat interruptions
     * resume chopping & replanting once the threat clears!
     */
    @Override
    public void onPause() {
        if (phase == Phase.NONE) return;
        paused = true;
        pausedAtMs = System.currentTimeMillis();
        activeBlockPos = null;
        reachStallTicks = 0;
        approachNoProgressTicks = 0;
        approachBestDist = Double.MAX_VALUE;
    }

    @Override
    public void onCancel(@Nullable AgentPlayer bot) {
        resetState();
        completed = false;
    }

    private void resetState() {
        phase = Phase.NONE;
        soilPos = null;
        activeBlockPos = null;
        saplingItem = null;
        leavesBroken = 0;
        dropsSweepTicks = 0;
        sessionTicks = 0;
        reachStallTicks = 0;
        approachBestDist = Double.MAX_VALUE;
        approachNoProgressTicks = 0;
        paused = false;
        pausedAtMs = 0L;
        sessionDimension = null;
        trunkSubstantiallyTouched = false;
        finalizerOnly = false;
    }

    @Override
    public void tick(SessionContext ctx) {
        tickAndCheckActive(ctx);
    }

    /** Runs one tick of the tree harvest state machine; returns true while session remains active. */
    public boolean tickAndCheckActive(SessionContext ctx) {
        ServerLevel level = ctx.level();
        AgentPlayer bot = ctx.bot();
        MovementExecutor moveExec = ctx.moveExec();
        FallMitigation fallMit = ctx.fallMit();
        GazeController gaze = ctx.gaze();
        ChannelArbiter arbiter = ctx.arbiter();

        if (soilPos == null || (phase != Phase.REPLANT_SAPLING && ++sessionTicks > 520) || sessionTicks > 620) {
            resetState();
            return false;
        }
        if (paused) {
            if (!hasResumableOrFinalizerWork(level, bot, System.currentTimeMillis())) {
                return false;
            }
            paused = false;
            pausedAtMs = 0L;
            sessionTicks = Math.min(sessionTicks, 260);
            if (!level.getBlockState(soilPos).is(BlockTags.DIRT)
                && findNextReachableTreeLog(level, bot, soilPos) == null) {
                resetState();
                return false;
            }
            AgentTelemetryProbe.record("AUTONOMY", "TREE_SESSION_RESUME", 0L,
                "soil=" + soilPos.toShortString() + " phase=" + phase.name() + " touched=" + trunkSubstantiallyTouched);
        }
        if (finalizerOnly && phase == Phase.CHOP_TRUNK) {
            phase = Phase.CLEAR_LEAVES_FOR_SAPLING;
            activeBlockPos = null;
        }

        BlockPos stumpPos = soilPos.above();
        if (phase == Phase.CHOP_TRUNK || phase == Phase.CLEAR_LEAVES_FOR_SAPLING) {
            host.pickupDropsAroundWithEviction(level, bot, stumpPos, 3.2);
        }

        switch (phase) {
            case CHOP_TRUNK -> {
                if (activeBlockPos == null || !level.getBlockState(activeBlockPos).is(BlockTags.LOGS)) {
                    activeBlockPos = findNextReachableTreeLog(level, bot, soilPos);
                    reachStallTicks = 0;
                    if (activeBlockPos == null) {
                        phase = Phase.CLEAR_LEAVES_FOR_SAPLING;
                        host.markProgress();
                        return true;
                    }
                }

                double eyeDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeBlockPos));
                if (!MovementExecutor.canMineFromEye(level, bot, activeBlockPos, MovementPhysics.INTERACT_REACH)) {
                    boolean stumpAlreadyCleared = level.getBlockState(stumpPos).isAir();
                    BlockPos standGoal = stumpAlreadyCleared ? stumpPos : activeBlockPos;
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(activeBlockPos, standGoal),
                        false, false, false, 0.88, true, fallMit, arbiter);
                    if (stumpAlreadyCleared) {
                        if (++reachStallTicks > 45) {
                            activeBlockPos = null;
                            reachStallTicks = 0;
                            phase = Phase.CLEAR_LEAVES_FOR_SAPLING;
                        }
                    } else {
                        if (eyeDist + 0.45 < approachBestDist) {
                            approachBestDist = eyeDist;
                            approachNoProgressTicks = 0;
                            host.markProgress();
                        } else if (++approachNoProgressTicks > 150) {
                            failedTreeCooldowns.put(stumpPos.immutable(), System.currentTimeMillis() + 180_000L);
                            resetState();
                            return false;
                        }
                    }
                    return true;
                }
                moveExec.clearPathOnly();
                if (moveExec.hasRecentMiningAdvance(activeBlockPos, level.getGameTime())) {
                    reachStallTicks = 0;
                    approachNoProgressTicks = 0;
                } else if (++reachStallTicks > 45) {
                    activeBlockPos = null;
                    reachStallTicks = 0;
                    phase = Phase.CLEAR_LEAVES_FOR_SAPLING;
                    return true;
                }

                // Select best UTILITY axe via LogicalRoleCatalog (preserves Sharpness V combat Diamond Axes!)
                int axeSlot = -1;
                double bestAxeScore = -1.0;
                for (int i = 0; i < 36; i++) {
                    ItemStack cand = bot.getInventory().getItem(i);
                    if (cand.isEmpty() || !(cand.getItem() instanceof AxeItem)) continue;
                    double sc = LogicalRoleCatalog.scoreUtilityAxe(cand, i < 9);
                    if (sc > bestAxeScore) {
                        bestAxeScore = sc;
                        axeSlot = i;
                    }
                }
                if (axeSlot >= 9) {
                    bot.getController().getLoadoutPrep().requestSlotFetch(axeSlot);
                }

                TacticalBlackboard.EntityBelief poacher = bot.getController().getTacticalBlackboard()
                    .findActivePoacherNear(Vec3.atCenterOf(activeBlockPos), 5.0);
                if (poacher != null) {
                    failedTreeCooldowns.put(stumpPos.immutable(), System.currentTimeMillis() + 180_000L);
                    resetState();
                    return false;
                }

                final BlockPos logPos = activeBlockPos.immutable();
                final BlockState preBreakLog = level.getBlockState(logPos);
                final int prevInvTotal = host.countTotalInventoryItems(bot.getInventory());
                moveExec.tickProgressiveMineBlock(bot, level, gaze, logPos, arbiter, "autonomy_chop_tree", true, true, -1, () -> {
                    trunkSubstantiallyTouched = true;
                    host.recordSelfHarvestSpot(logPos, 7.5, 52);
                    host.recordPendingHarvestAttribution(level, logPos, preBreakLog, prevInvTotal);
                    host.pickupDropsAroundWithEviction(level, bot, logPos, 3.2);
                    bot.getController().getWorldView().recordSustainableHarvest(logPos);
                    host.onLogBrokenResetWildernessHops();
                    if (logPos.equals(activeBlockPos)) activeBlockPos = null;
                    host.markProgress();
                });
                return true;
            }
            case CLEAR_LEAVES_FOR_SAPLING -> {
                boolean hasSapling = host.findSaplingSlot(bot.getInventory(), saplingItem) >= 0;
                boolean saplingDropVisible = hasNearbySaplingDrop(level, stumpPos, 7.5);
                if (hasSapling || saplingDropVisible || leavesBroken >= 18) {
                    activeBlockPos = null;
                    dropsSweepTicks = 48;
                    phase = Phase.COLLECT_DROPS;
                    host.markProgress();
                    return true;
                }

                if (activeBlockPos == null || !level.getBlockState(activeBlockPos).is(BlockTags.LEAVES)) {
                    activeBlockPos = findNextReachableTreeLeaf(level, bot, soilPos);
                    reachStallTicks = 0;
                    if (activeBlockPos == null) {
                        dropsSweepTicks = 48;
                        phase = Phase.COLLECT_DROPS;
                        host.markProgress();
                        return true;
                    }
                }

                if (!MovementExecutor.canMineFromEye(level, bot, activeBlockPos, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(activeBlockPos, stumpPos),
                        false, false, false, 0.88, true, fallMit, arbiter);
                    if (++reachStallTicks > 35) {
                        activeBlockPos = null;
                        dropsSweepTicks = 48;
                        phase = Phase.COLLECT_DROPS;
                    }
                    return true;
                }
                moveExec.clearPathOnly();
                if (moveExec.hasRecentMiningAdvance(activeBlockPos, level.getGameTime())) {
                    reachStallTicks = 0;
                } else if (++reachStallTicks > 35) {
                    activeBlockPos = null;
                    dropsSweepTicks = 48;
                    phase = Phase.COLLECT_DROPS;
                    return true;
                }

                final BlockPos leafPos = activeBlockPos.immutable();
                int leafSlot = selectNonShearNonSilkHotbarSlot(bot.getInventory());
                moveExec.tickProgressiveMineBlock(bot, level, gaze, leafPos, arbiter, "autonomy_clear_leaves", true, false, leafSlot, () -> {
                    leavesBroken++;
                    host.recordSelfHarvestSpot(leafPos, 7.5, 48);
                    host.pickupDropsAroundWithEviction(level, bot, leafPos, 3.4);
                    if (leafPos.equals(activeBlockPos)) activeBlockPos = null;
                    host.markProgress();
                });
                return true;
            }
            case COLLECT_DROPS -> {
                dropsSweepTicks--;
                List<ItemEntity> treeDrops = level.getEntitiesOfClass(
                    ItemEntity.class, new AABB(stumpPos).inflate(7.5, 5.0, 7.5),
                    e -> e.isAlive() && !e.getItem().isEmpty()
                        && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                        && isTreeHarvestDrop(e.getItem())
                );
                if (treeDrops.isEmpty()) {
                    if (dropsSweepTicks <= 30) {
                        phase = Phase.REPLANT_SAPLING;
                        host.markProgress();
                    }
                    return true;
                }
                treeDrops.sort(Comparator.comparingDouble(bot::distanceToSqr));
                ItemEntity nearest = treeDrops.get(0);
                if (!host.canInventoryAccept(bot.getInventory(), nearest.getItem())) {
                    if (!HomesteadManager.ensureL2CapacityFor(bot, nearest.getItem())) {
                        phase = Phase.REPLANT_SAPLING;
                        return true;
                    }
                }
                if (bot.distanceTo(nearest) <= 2.2) {
                    if (!nearest.hasPickUpDelay()) {
                        nearest.playerTouch(bot);
                    }
                    host.markProgress();
                } else {
                    moveExec.tickNavigate(bot, NavigationGoal.StandPoint.near(nearest.blockPosition(), 0.9), false, false, false, 0.90, false, fallMit, arbiter);
                    host.markProgress();
                }
                if (dropsSweepTicks <= 0) {
                    phase = Phase.REPLANT_SAPLING;
                }
                return true;
            }
            case REPLANT_SAPLING -> {
                host.pickupDropsAroundWithEviction(level, bot, stumpPos, 3.6);
                int sapSlot = host.findSaplingSlot(bot.getInventory(), saplingItem);
                if (sapSlot >= 0 && level.getBlockState(stumpPos).canBeReplaced()
                    && level.getBlockState(soilPos).is(BlockTags.DIRT)
                    && CompatBridge.canEditClaim(bot, stumpPos)) {
                    if (bot.position().distanceTo(Vec3.atBottomCenterOf(stumpPos)) > 2.8) {
                        moveExec.tickNavigate(bot, NavigationGoal.StandPoint.near(stumpPos, 1.5), false, false, false, 0.88, false, fallMit, arbiter);
                        return true;
                    }
                    Vec3 hitVec = Vec3.atCenterOf(soilPos).add(0.0, 0.5, 0.0);
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 56, 1, "replant_look",
                        () -> gaze.trackPoint(bot, hitVec, 1.0f, false));
                    if (!GazeController.isLookAligned(bot, hitVec, 34.0f)) {
                        return true;
                    }
                    final BlockPos soilCopy = soilPos.immutable();
                    final BlockPos stumpCopy = stumpPos.immutable();
                    final int leavesCountSnapshot = leavesBroken;
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 56, 1, "replant_sapling", true, () -> {
                        int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), sapSlot);
                        bot.getInventory().selected = hot;
                        ItemStack sapStack = bot.getInventory().getItem(hot);
                        if (sapStack.getItem() instanceof net.minecraft.world.item.BlockItem bi) {
                            var hit = new net.minecraft.world.phys.BlockHitResult(hitVec, Direction.UP, soilCopy, false);
                            var res = bot.gameMode.useItemOn(bot, level, sapStack, InteractionHand.MAIN_HAND, hit);
                            if (res.consumesAction()) {
                                bot.swing(InteractionHand.MAIN_HAND, true);
                                AgentTelemetryProbe.record("AUTONOMY", "REPLANT_SAPLING", 0L,
                                    "sapling=" + BuiltInRegistries.BLOCK.getKey(bi.getBlock()).getPath()
                                        + " pos=" + stumpCopy.toShortString() + " leavesCleared=" + leavesCountSnapshot);
                            }
                        }
                    });
                } else {
                    if (level.getBlockState(stumpPos).is(BlockTags.LOGS)) {
                        failedTreeCooldowns.put(stumpPos.immutable(), System.currentTimeMillis() + 180_000L);
                    }
                    AgentTelemetryProbe.record("AUTONOMY", "TREE_SESSION_DONE_NO_SAPLING", 0L,
                        "pos=" + stumpPos.toShortString() + " leavesCleared=" + leavesBroken);
                }
                resetState();
                completed = true;
                host.clearPendingLootSweep();
                host.markProgress();
                return false;
            }
            default -> {
                resetState();
                return false;
            }
        }
    }

    @Nullable
    private static BlockPos findNextReachableTreeLog(ServerLevel level, AgentPlayer bot, BlockPos soilPos) {
        Vec3 stumpEye = Vec3.atBottomCenterOf(soilPos.above()).add(0.0, MovementPhysics.entityEyeHeight(), 0.0);
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = 1; dy <= 6; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos pos = soilPos.offset(dx, dy, dz);
                    if (!level.getBlockState(pos).is(BlockTags.LOGS)) continue;
                    if (!CompatBridge.canEditClaim(bot, pos)) continue;
                    double reachFromStump = stumpEye.distanceTo(Vec3.atCenterOf(pos));
                    double reachNow = bot.getEyePosition().distanceTo(Vec3.atCenterOf(pos));
                    if (reachFromStump > MovementPhysics.BLOCK_INTERACT_REACH && reachNow > MovementPhysics.BLOCK_INTERACT_REACH) continue;
                    double score = dy * 10.0 + (dx * dx + dz * dz) * 1.5;
                    if (score < bestScore) {
                        bestScore = score;
                        best = pos.immutable();
                    }
                }
            }
        }
        return best;
    }

    @Nullable
    private static BlockPos findNextReachableTreeLeaf(ServerLevel level, AgentPlayer bot, BlockPos soilPos) {
        Vec3 stumpEye = Vec3.atBottomCenterOf(soilPos.above()).add(0.0, MovementPhysics.entityEyeHeight(), 0.0);
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = 2; dy <= 5; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos pos = soilPos.offset(dx, dy, dz);
                    if (!level.getBlockState(pos).is(BlockTags.LEAVES)) continue;
                    if (!CompatBridge.canEditClaim(bot, pos)) continue;
                    double reachFromStump = stumpEye.distanceTo(Vec3.atCenterOf(pos));
                    double reachNow = bot.getEyePosition().distanceTo(Vec3.atCenterOf(pos));
                    if (reachFromStump > MovementPhysics.BLOCK_INTERACT_REACH && reachNow > MovementPhysics.BLOCK_INTERACT_REACH) continue;
                    double score = reachNow + dy * 0.4;
                    if (score < bestScore) {
                        bestScore = score;
                        best = pos.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static boolean hasNearbySaplingDrop(ServerLevel level, BlockPos center, double r) {
        return !level.getEntitiesOfClass(
            ItemEntity.class, new AABB(center).inflate(r, 5.0, r),
            e -> e.isAlive() && !e.getItem().isEmpty()
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && e.getItem().is(ItemTags.SAPLINGS)
        ).isEmpty();
    }

    static boolean isTreeHarvestDrop(ItemStack stack) {
        return stack.is(ItemTags.LOGS) || stack.is(ItemTags.SAPLINGS)
            || stack.is(Items.STICK) || stack.is(Items.APPLE);
    }

    private static int selectNonShearNonSilkHotbarSlot(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) return i;
        }
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!(st.getItem() instanceof ShearsItem) && !st.isEnchanted() && !st.isDamageableItem()) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!(st.getItem() instanceof ShearsItem) && !st.isEnchanted()) {
                return i;
            }
        }
        return inv.selected;
    }
}
