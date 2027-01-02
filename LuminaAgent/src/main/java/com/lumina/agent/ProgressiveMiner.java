package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

/**
 * Pure-vanilla progressive block mining state machine & zero-through-wall OUTLINE raycast gate.
 * Extracted from {@link MovementExecutor} to isolate mining progress, tool promotion, crack sync,
 * and surprise-intrusion patching from pathfinding/locomotion execution.
 */
final class ProgressiveMiner {
    @Nullable private BlockPos activeMiningPos = null;
    private int activeMiningEntityId = -1;
    private float miningProgress = 0.0f;
    private int lastCrackStage = -1;
    @Nullable private BlockPos lastMiningAdvancePos = null;
    private long lastMiningAdvanceTick = Long.MIN_VALUE;

    void resetAll(@Nullable ServerLevel level) {
        cancel(level);
        lastMiningAdvancePos = null;
        lastMiningAdvanceTick = Long.MIN_VALUE;
    }

    void cancel(@Nullable ServerLevel level) {
        if (activeMiningPos != null && level != null) {
            int entityId = activeMiningEntityId >= 0 ? activeMiningEntityId : 1938471;
            level.destroyBlockProgress(entityId, activeMiningPos, -1);
        }
        activeMiningPos = null;
        activeMiningEntityId = -1;
        miningProgress = 0.0f;
        lastCrackStage = -1;
    }

    boolean isMiningBlock() {
        return activeMiningPos != null;
    }

    @Nullable
    BlockPos getActiveMiningPos() {
        return activeMiningPos;
    }

    boolean hasRecentMiningAdvance(@Nullable BlockPos targetPos, long currentGameTime) {
        return isMiningAdvanceRecent(lastMiningAdvancePos, lastMiningAdvanceTick, targetPos, currentGameTime);
    }

    static boolean isMiningAdvanceRecent(
        @Nullable BlockPos lastAdvancePos, long lastAdvanceTick,
        @Nullable BlockPos targetPos, long currentGameTime
    ) {
        return targetPos != null
            && targetPos.equals(lastAdvancePos)
            && lastAdvanceTick >= 0L
            && currentGameTime >= lastAdvanceTick
            && (currentGameTime - lastAdvanceTick) <= 2L;
    }

    float getRemainingMineSeconds(AgentPlayer bot) {
        if (activeMiningPos == null) return 0.0f;
        BlockState st = bot.serverLevel().getBlockState(activeMiningPos);
        if (st.isAir()) return 0.0f;
        float perTick = Math.max(0.005f, st.getDestroyProgress(bot, bot.serverLevel(), activeMiningPos));
        float remTicks = Math.max(0.0f, (1.0f - miningProgress) / perTick);
        return remTicks / 20.0f;
    }

    /**
     * Physical Zero-Through-Wall Mining Invariant:
     * True iff an unobstructed {@code ClipContext.Block.OUTLINE} ray from {@code eye} reaches {@code targetPos}
     * within {@code maxReach} (or {@code eye} is physically inside {@code targetPos} during suffocation rescue).
     */
    static boolean hasMiningLineOfSight(
        BlockGetter level, Vec3 eye, BlockPos targetPos, double maxReach, @Nullable Entity ctxEntity
    ) {
        if (level == null || eye == null || targetPos == null) return false;
        if (BlockPos.containing(eye).equals(targetPos)) return true;
        var ctx = ctxEntity != null ? CollisionContext.of(ctxEntity) : CollisionContext.empty();
        return WorkstationSession.raycastBlockHitFromEye(level, eye, targetPos, maxReach, null, ctx) != null;
    }

    static boolean canMineFromEye(BlockGetter level, AgentPlayer bot, BlockPos targetPos, double maxReach) {
        if (level == null || bot == null || targetPos == null) return false;
        return hasMiningLineOfSight(level, bot.getEyePosition(), targetPos, maxReach, bot);
    }

    boolean tickProgressiveMineBlock(
        MovementExecutor moveExec,
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous, boolean autoSelectBestTool,
        int forcedHotbarSlot, @Nullable Runnable onBreakCommitted
    ) {
        return tickProgressiveMineBlock(
            moveExec, bot, level, gaze, targetPos, arbiter, owner, autonomous,
            autoSelectBestTool, forcedHotbarSlot, false, onBreakCommitted
        );
    }

    boolean tickProgressiveMineBlock(
        MovementExecutor moveExec,
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous, boolean autoSelectBestTool,
        int forcedHotbarSlot, boolean allowDestructiveOreBreak, @Nullable Runnable onBreakCommitted
    ) {
        BlockState state = level.getBlockState(targetPos);
        if (state.isAir()) {
            if (activeMiningPos != null && activeMiningPos.equals(targetPos)) {
                level.destroyBlockProgress(bot.getId(), targetPos, -1);
                activeMiningPos = null;
                miningProgress = 0.0f;
                lastCrackStage = -1;
            }
            return true;
        }
        if (autonomous && SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, targetPos, state)) {
            cancel(level);
            moveExec.blacklistWaypoint(targetPos, level.getGameTime() + 600L);
            return false;
        }
        BlockHitResult losHit = BlockPos.containing(bot.getEyePosition()).equals(targetPos)
            ? null
            : WorkstationSession.raycastBlockHit(level, bot, targetPos, MovementPhysics.BLOCK_INTERACT_REACH);
        if (!BlockPos.containing(bot.getEyePosition()).equals(targetPos) && losHit == null) {
            cancel(level);
            moveExec.blacklistWaypoint(targetPos, level.getGameTime() + 120L);
            return false;
        }

        if (activeMiningPos == null || !activeMiningPos.equals(targetPos)) {
            if (activeMiningPos != null) {
                level.destroyBlockProgress(bot.getId(), activeMiningPos, -1);
            }
            activeMiningPos = targetPos.immutable();
            activeMiningEntityId = bot.getId();
            miningProgress = 0.0f;
            lastCrackStage = -1;
        }

        MovementPhysics.MiningOption toolOpt = autoSelectBestTool
            ? MovementPhysics.evaluateBestMiningTool(bot, level, targetPos, state)
            : null;
        if (!allowDestructiveOreBreak && toolOpt != null && !MovementPhysics.canSafelyBreakWithoutDestroyingOre(state, toolOpt)) {
            cancel(level);
            moveExec.blacklistWaypoint(targetPos, level.getGameTime() + 600L);
            return false;
        }
        Vec3 hitCenter = losHit != null ? losHit.getLocation() : Vec3.atCenterOf(targetPos);

        arbiter.submit(ChannelArbiter.Channel.LOOK, 78, 1, owner,
            () -> gaze.trackPoint(bot, hitCenter, 1.05f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 78, 1, owner, false, () -> {
            if (!GazeController.isLookAligned(bot, hitCenter, 26.0f)) {
                return;
            }
            if (forcedHotbarSlot >= 0 && forcedHotbarSlot < 9) {
                bot.getInventory().selected = forcedHotbarSlot;
            } else if (toolOpt != null && toolOpt.bestToolSlot() >= 0) {
                int slot = toolOpt.bestToolSlot();
                if (slot >= 9) {
                    LoadoutPrepPlanner prep = bot.getController().getLoadoutPrep();
                    prep.requestSlotFetch(slot);
                    if (prep.isGuiOpen()) {
                        return;
                    }
                    MovementPhysics.MiningOption l1Fallback = MovementPhysics.evaluateBestHotbarMiningTool(bot, level, targetPos, state);
                    if (!allowDestructiveOreBreak && !MovementPhysics.canSafelyBreakWithoutDestroyingOre(state, l1Fallback)) {
                        cancel(level);
                        return;
                    }
                    slot = l1Fallback.bestToolSlot();
                }
                if (slot >= 0 && slot < 9) {
                    bot.getInventory().selected = slot;
                }
            }
            float delta = state.getDestroyProgress(bot, level, targetPos);
            if (delta <= 0.0f) {
                cancel(level);
                return;
            }
            bot.swing(InteractionHand.MAIN_HAND, true);
            miningProgress += delta;
            lastMiningAdvancePos = targetPos.immutable();
            lastMiningAdvanceTick = level.getGameTime();
            int stage = Math.min(9, (int) (miningProgress * 10.0f));
            if (stage != lastCrackStage) {
                level.destroyBlockProgress(bot.getId(), targetPos, stage);
                lastCrackStage = stage;
            }
            if (miningProgress >= 1.0f) {
                level.destroyBlockProgress(bot.getId(), targetPos, -1);
                Block brokenBlock = state.getBlock();
                SensitiveAuditManager.inspectBeforeBreak(level, targetPos, state, level.getBlockEntity(targetPos), owner);
                boolean broke = bot.gameMode.destroyBlock(targetPos);
                activeMiningPos = null;
                activeMiningEntityId = -1;
                miningProgress = 0.0f;
                lastCrackStage = -1;

                if (broke) {
                    EphemeralBlockTracker.markRemoved(level, targetPos);
                    bot.getController().getWorldView().onObservedBlockMutated(level, targetPos, true);
                    if (autonomous && bot.getController().getWorldView().checkMiningIntrusion(level, targetPos)) {
                        tryImmediateIntrusionPatch(moveExec, bot, level, targetPos, brokenBlock);
                    }
                    if (onBreakCommitted != null) {
                        onBreakCommitted.run();
                    }
                }
            }
        });
        return false;
    }

    private void tryImmediateIntrusionPatch(
        MovementExecutor moveExec, AgentPlayer bot, ServerLevel level, BlockPos breachedPos, Block originalBlock
    ) {
        moveExec.clear();
        moveExec.blacklistWaypoint(breachedPos, level.getGameTime() + 3600L);
        bot.getController().getAutonomyEngine().onMiningIntrusionDetected(bot, breachedPos);

        int patchSlot = -1;
        var inv = bot.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof BlockItem bi && bi.getBlock() == originalBlock) {
                patchSlot = i;
                break;
            }
        }
        if (patchSlot < 0) {
            patchSlot = MovementPhysics.selectBestBridgeBlockSlot(level, bot, breachedPos, 0.0);
        }
        patchSlot = TechTreePlanner.resolveOrExpandScaffoldSlot(level, bot, patchSlot, false);
        if (patchSlot >= 9) {
            patchSlot = HomesteadManager.promoteToHotbar(inv, patchSlot);
        }
        boolean patched = false;
        if (patchSlot >= 0 && patchSlot < 9 && CompatBridge.canPlaceInClaim(bot, breachedPos)) {
            for (Direction dir : Direction.values()) {
                BlockPos anchor = breachedPos.relative(dir);
                if (!level.getBlockState(anchor).getCollisionShape(level, anchor).isEmpty()) {
                    Vec3 hitVec = Vec3.atCenterOf(anchor).add(Vec3.atLowerCornerOf(dir.getOpposite().getUnitVec3i()).scale(0.5));
                    if (!GazeController.isLookAligned(bot, hitVec, 40.0f)) {
                        break;
                    }
                    inv.selected = patchSlot;
                    BlockHitResult hit = new BlockHitResult(hitVec, dir.getOpposite(), anchor, false);
                    var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    patched = res.consumesAction();
                    break;
                }
            }
        }
        if (bot.getController().getWorldView().shouldEmitIntrusionAlert(breachedPos, System.currentTimeMillis())) {
            String blockName = BuiltInRegistries.BLOCK.getKey(originalBlock).getPath();
            BridgeServer.emitActionEvent(bot, "surprise_intrusion",
                "挖掘 " + blockName + " (" + breachedPos.toShortString() + ") 时暴露出非己方室内空间，已停止向该方向挖掘"
                    + (patched ? "并将原位补回" : "") + "。");
        }
    }
}
