package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Explicit player/Brain block task queue (BREAK_BLOCK / PLACE_BLOCK / INTERACT_BLOCK / PILLAR_UP),
 * polymorphic vanilla container drain-before-break destructor, and physical no-progress circuit breaker.
 * Extracted from {@link AgentController}.
 */
final class ExplicitBlockTaskExecutor {
    private final AgentController ctrl;
    private final AgentPlayer bot;

    private final Deque<AgentController.QueuedBlockAction> blockTaskQueue = new ArrayDeque<>(16);
    private final AgentController.DrainExhaustionGuard drainExhaustionGuard = new AgentController.DrainExhaustionGuard();
    private int completedQueuedActionsInBatch = 0;
    private AgentController.BlockTaskType blockTask = AgentController.BlockTaskType.NONE;
    @Nullable private BlockPos blockTaskPos;
    @Nullable private String blockTaskItem;
    private String blockTaskReason = "";
    private String blockTaskRequester = "";
    private boolean blockTaskForce = false;
    private int blockTaskNoProgressTicks = 0;
    private double blockTaskBestDistSq = Double.POSITIVE_INFINITY;
    private long lastLocalTrapCheckMs = 0L;
    private int pillarRemaining = 0;
    private int pillarStallTicks = 0;
    private int pillarLastY = Integer.MIN_VALUE;
    @Nullable private BlockPos drainSessionPos = null;
    private int drainSessionStartFp = 0;

    ExplicitBlockTaskExecutor(AgentController ctrl, AgentPlayer bot) {
        this.ctrl = ctrl;
        this.bot = bot;
    }

    AgentController.BlockTaskType getBlockTaskType() {
        return blockTask;
    }

    @Nullable
    BlockPos getBlockTaskPos() {
        return blockTaskPos;
    }

    String getBlockTaskRequester() {
        return blockTaskRequester;
    }

    int setBreakBlock(BlockPos pos, String reason, String requester) {
        return setBreakBlock(pos, reason, requester, false);
    }

    int setBreakBlock(BlockPos pos, String reason, String requester, boolean force) {
        return enqueueBlockAction(new AgentController.QueuedBlockAction(
            AgentController.BlockTaskType.BREAK_BLOCK, pos.immutable(), null,
            reason != null ? reason : "break_block",
            requester != null ? requester : "",
            force
        ));
    }

    int setPlaceBlock(BlockPos pos, @Nullable String itemId, String reason) {
        AgentBlackboard bb = ctrl.getBlackboard();
        return enqueueBlockAction(new AgentController.QueuedBlockAction(
            AgentController.BlockTaskType.PLACE_BLOCK, pos.immutable(), itemId,
            reason != null ? reason : "place_block",
            bb.interactPlayerName != null ? bb.interactPlayerName : ""
        ));
    }

    int setInteractBlock(BlockPos pos, String reason) {
        AgentBlackboard bb = ctrl.getBlackboard();
        return enqueueBlockAction(new AgentController.QueuedBlockAction(
            AgentController.BlockTaskType.INTERACT_BLOCK, pos.immutable(), null,
            reason != null ? reason : "interact_block",
            bb.interactPlayerName != null ? bb.interactPlayerName : ""
        ));
    }

    private int enqueueBlockAction(AgentController.QueuedBlockAction action) {
        ctrl.getBlackboard().gotoPos = null;
        if (blockTask == action.type() && action.pos().equals(blockTaskPos)) {
            return getPendingBlockTaskCount();
        }
        for (AgentController.QueuedBlockAction q : blockTaskQueue) {
            if (q.type() == action.type() && q.pos().equals(action.pos())) {
                return getPendingBlockTaskCount();
            }
        }
        if (blockTask == AgentController.BlockTaskType.NONE) {
            completedQueuedActionsInBatch = 0;
            activateBlockAction(action);
        } else {
            while (blockTaskQueue.size() >= 16) {
                blockTaskQueue.pollFirst();
            }
            blockTaskQueue.addLast(action);
        }
        return getPendingBlockTaskCount();
    }

    private void activateBlockAction(AgentController.QueuedBlockAction action) {
        this.blockTask = action.type();
        this.blockTaskPos = action.pos();
        this.blockTaskItem = action.itemId();
        this.blockTaskReason = action.reason();
        this.blockTaskRequester = action.requester();
        this.blockTaskForce = action.force();
        this.blockTaskNoProgressTicks = 0;
        this.blockTaskBestDistSq = Double.POSITIVE_INFINITY;
        ctrl.getMovementExecutor().clear();
    }

    int getPendingBlockTaskCount() {
        int active = (blockTask != AgentController.BlockTaskType.NONE) ? 1 : 0;
        return active + blockTaskQueue.size();
    }

    String describeActiveBlockTask() {
        if (blockTask == AgentController.BlockTaskType.NONE) return "none";
        if (blockTaskPos == null) return blockTask.name();
        return blockTask.name() + "@" + blockTaskPos.toShortString()
            + (blockTaskQueue.isEmpty() ? "" : " (+" + blockTaskQueue.size() + " queued)");
    }

    void setPillarUp(int height, @Nullable String itemId, String reason) {
        if (bot.isPassenger()) bot.stopRiding();
        this.blockTask = AgentController.BlockTaskType.PILLAR_UP;
        this.pillarRemaining = Math.max(1, Math.min(height, 16));
        this.blockTaskItem = itemId;
        this.blockTaskReason = reason != null ? reason : "pillar_up";
        this.pillarStallTicks = 0;
        this.pillarLastY = bot.blockPosition().getY();
        ctrl.clearInputs();
    }

    void clearDrainExhaustion() {
        drainExhaustionGuard.clear();
        drainSessionPos = null;
    }

    void clearBlockTask() {
        blockTask = AgentController.BlockTaskType.NONE;
        blockTaskPos = null;
        blockTaskItem = null;
        blockTaskRequester = "";
        blockTaskNoProgressTicks = 0;
        blockTaskBestDistSq = Double.POSITIVE_INFINITY;
        blockTaskQueue.clear();
        completedQueuedActionsInBatch = 0;
        pillarRemaining = 0;
        pillarStallTicks = 0;
    }

    private void advanceOrCompleteBlockTask(boolean emitQueueDoneIfEmpty) {
        AgentController.QueuedBlockAction next = blockTaskQueue.pollFirst();
        if (next != null) {
            activateBlockAction(next);
            return;
        }
        int totalDone = completedQueuedActionsInBatch;
        clearBlockTask();
        if (emitQueueDoneIfEmpty && totalDone > 0) {
            BridgeServer.emitActionEvent(bot, "task_queue_done",
                "Completed all " + totalDone + " queued block action(s)");
        }
    }

    private static int computeInventoryFingerprint(Inventory inv) {
        int h = 1;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            h = 31 * h + (st.isEmpty() ? 0 : (st.getItem().hashCode() * 37 + st.getCount() * 13 + st.getDamageValue()));
        }
        return h;
    }

    /**
     * Unified Polymorphic Vanilla Container/Furnace Drainer (Zero X-Ray / Zero Item Spill / Zero Magic Timers):
     * Shared identically by RAII ephemeral teardown AND player/Brain {@code break_block} commands.
     */
    boolean drainContainerViaSessionIfOccupied(
        ServerLevel level, BlockPos pos, ChannelArbiter arbiter, String owner
    ) {
        int invFp = computeInventoryFingerprint(bot.getInventory());
        if (drainExhaustionGuard.isExhausted(pos, invFp)) {
            return false;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof Container cont)) return false;
        int slots = (be instanceof AbstractFurnaceBlockEntity) ? 3 : cont.getContainerSize();
        boolean hasItems = false;
        for (int s = 0; s < slots; s++) {
            if (!cont.getItem(s).isEmpty()) {
                hasItems = true;
                break;
            }
        }
        if (!hasItems) return false;

        if (!pos.equals(drainSessionPos)) {
            drainSessionPos = pos.immutable();
            drainSessionStartFp = invFp;
        }
        WorkstationSession.Status wsStatus = ctrl.getWorkstationSession().tickPacedMenuInteraction(
            level, bot, pos, ctrl.getGaze(), arbiter, owner, 27,
            () -> {
                BlockEntity curBe = level.getBlockEntity(pos);
                if (!(curBe instanceof Container c)) return false;
                int nSlots = (curBe instanceof AbstractFurnaceBlockEntity) ? 3 : c.getContainerSize();
                boolean movedOne = false;
                for (int s = 0; s < nSlots; s++) {
                    ItemStack st = c.getItem(s);
                    if (st.isEmpty()) continue;
                    int beforeCount = st.getCount();
                    HomesteadManager.ensureL2CapacityFor(bot, st);
                    ItemStack copy = st.copy();
                    if (bot.getInventory().add(copy)) {
                        c.setItem(s, ItemStack.EMPTY);
                        movedOne = true;
                        break;
                    } else if (copy.getCount() < beforeCount) {
                        c.setItem(s, copy);
                        movedOne = true;
                        break;
                    }
                }
                if (movedOne) {
                    c.setChanged();
                }
                if (!movedOne) return false;
                for (int s = 0; s < nSlots; s++) {
                    if (!c.getItem(s).isEmpty()) return true;
                }
                return false;
            },
            () -> {
                BlockState targetState = level.getBlockState(pos);
                MovementPhysics.MiningOption toolOpt = MovementPhysics.evaluateBestMiningTool(bot, level, pos, targetState);
                if (toolOpt.bestToolSlot() >= 9) {
                    HomesteadManager.promoteToHotbar(bot.getInventory(), toolOpt.bestToolSlot());
                }
            }
        );
        if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
            ctrl.navigateToward(pos, false, false);
            return true;
        }
        if (wsStatus == WorkstationSession.Status.IN_PROGRESS) {
            return true;
        }
        if (wsStatus == WorkstationSession.Status.COMPLETED) {
            int postFp = computeInventoryFingerprint(bot.getInventory());
            boolean movedAny = postFp != drainSessionStartFp;
            boolean stillHasItems = false;
            BlockEntity postBe = level.getBlockEntity(pos);
            if (postBe instanceof Container postCont) {
                int postSlots = (postBe instanceof AbstractFurnaceBlockEntity) ? 3 : postCont.getContainerSize();
                for (int s = 0; s < postSlots; s++) {
                    if (!postCont.getItem(s).isEmpty()) {
                        stillHasItems = true;
                        break;
                    }
                }
            }
            drainExhaustionGuard.recordCompletedPass(pos, movedAny, stillHasItems, postFp);
            drainSessionPos = null;
            return stillHasItems && movedAny;
        }
        drainSessionPos = null;
        return true;
    }

    void tickBreakBlock(ChannelArbiter arbiter) {
        if (blockTaskPos == null) {
            advanceOrCompleteBlockTask(false);
            return;
        }
        ServerLevel level = bot.serverLevel();
        if (!level.hasChunkAt(blockTaskPos)) {
            ctrl.navigateToward(blockTaskPos, true);
            return;
        }
        BlockState state = level.getBlockState(blockTaskPos);
        MovementExecutor moveExec = ctrl.getMovementExecutor();
        HomesteadManager hm = ctrl.getHomesteadManager();
        if (state.isAir()) {
            BlockPos done = blockTaskPos;
            moveExec.cancelProgressiveMining(level);
            hm.onSelfBrokeBlock(done);
            ctrl.getAutonomyEngine().recordSelfHarvestSpot(done);
            completedQueuedActionsInBatch++;
            BridgeServer.emitActionEvent(bot, "block_broken", "Finished breaking block at " + done.toShortString());
            advanceOrCompleteBlockTask(true);
            return;
        }
        if (!CompatBridge.canBreakInClaim(bot, blockTaskPos)) {
            BlockPos denied = blockTaskPos;
            BridgeServer.emitActionEvent(bot, "block_break_failed", "Denied by Flan land claim at " + denied.toShortString());
            advanceOrCompleteBlockTask(false);
            return;
        }
        // Unconditional Non-Destructive Ore Guard: even explicit Brain/player break_block MUST NOT shatter
        // diamond/gold/emerald/redstone/iron ores with an under-tiered pickaxe unless force=true!
        if (!blockTaskForce) {
            MovementPhysics.MiningOption toolOpt = MovementPhysics.evaluateBestMiningTool(bot, level, blockTaskPos, state);
            if (!MovementPhysics.canSafelyBreakWithoutDestroyingOre(state, toolOpt)) {
                String blkId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
                BlockPos guarded = blockTaskPos;
                moveExec.cancelProgressiveMining(level);
                BridgeServer.emitActionEvent(bot, "block_break_failed",
                    "tool_tier_insufficient: 当前镐子等级不足以安全采集 " + blkId + " (" + guarded.toShortString()
                        + ")，已阻止毁矿；请先合成更高等级镐子或传 force=true");
                advanceOrCompleteBlockTask(false);
                return;
            }
        }
        if (!MovementExecutor.canMineFromEye(level, bot, blockTaskPos, MovementPhysics.INTERACT_REACH)) {
            BlockPos stand = hm.findAccessibleStandPosFor(level, blockTaskPos, bot.blockPosition());
            ctrl.navigateToward(NavigationGoal.InteractTarget.of(blockTaskPos, stand), true, ctrl.getBlackboard().allowHelperBlocks);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_break_failed", false);
            return;
        }
        moveExec.clearPathOnly();
        if (drainContainerViaSessionIfOccupied(level, blockTaskPos, arbiter, "break_drain_container")) {
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_break_failed", true);
            return;
        }
        moveExec.tickProgressiveMineBlock(
            bot, level, ctrl.getGaze(), blockTaskPos, arbiter, blockTaskReason, false, true, -1, blockTaskForce, null
        );
        boolean activelyMining = AgentController.isExplicitBreakActivelyProgressing(
            false, moveExec.hasRecentMiningAdvance(blockTaskPos, level.getGameTime())
        );
        checkExplicitBlockTaskStall(level, blockTaskPos, "block_break_failed", activelyMining);
    }

    void tickPlaceBlock(ChannelArbiter arbiter) {
        if (blockTaskPos == null) {
            advanceOrCompleteBlockTask(false);
            return;
        }
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canPlaceInClaim(bot, blockTaskPos)) {
            BlockPos denied = blockTaskPos;
            BridgeServer.emitActionEvent(bot, "block_place_failed", "Denied by Flan land claim at " + denied.toShortString());
            advanceOrCompleteBlockTask(false);
            return;
        }
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(blockTaskPos)) > MovementPhysics.INTERACT_REACH) {
            BlockPos stand = ctrl.getHomesteadManager().findAccessibleStandPosFor(level, blockTaskPos, bot.blockPosition());
            NavigationGoal placeGoal = stand != null
                ? NavigationGoal.StandPoint.exact(stand)
                : NavigationGoal.StandPoint.near(blockTaskPos, 2.5);
            ctrl.navigateToward(placeGoal, true, ctrl.getBlackboard().allowHelperBlocks);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_place_failed", false);
            return;
        }
        arbiter.submit(ChannelArbiter.Channel.LOOK, 72, 1, "place_look",
            () -> ctrl.getGaze().trackPoint(bot, Vec3.atCenterOf(blockTaskPos), 1.1f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 72, 1, "place_act", true, () -> {
            boolean ok = tryPlaceBlockAt(blockTaskPos, blockTaskItem, arbiter);
            BlockPos done = blockTaskPos;
            if (ok) completedQueuedActionsInBatch++;
            BridgeServer.emitActionEvent(bot, ok ? "block_placed" : "block_place_failed",
                (ok ? "Placed block at " : "Failed to place block at ") + done.toShortString());
            advanceOrCompleteBlockTask(ok);
        });
    }

    void tickInteractBlock(ChannelArbiter arbiter) {
        if (blockTaskPos == null) {
            advanceOrCompleteBlockTask(false);
            return;
        }
        ServerLevel level = bot.serverLevel();
        if (!level.hasChunkAt(blockTaskPos)) {
            ctrl.navigateToward(blockTaskPos, true);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_interact_failed", false);
            return;
        }
        HomesteadManager hm = ctrl.getHomesteadManager();
        WorkstationSession ws = ctrl.getWorkstationSession();
        BlockEntity be = level.getBlockEntity(blockTaskPos);
        if (be instanceof Container) {
            final BlockPos targetPos = blockTaskPos.immutable();
            final String[] observedSummary = {"空"};
            WorkstationSession.Status st = ws.tickMenuInteraction(
                level, bot, targetPos, ctrl.getGaze(), arbiter, "interact_inspect_container",
                WorkstationSession.computeDwellTicks(2),
                () -> {
                    BlockEntity curBe = level.getBlockEntity(targetPos);
                    if (!(curBe instanceof Container c)) return false;
                    if (hm.isOwnedContainerPos(targetPos)) {
                        hm.openAndAuditOwnedStorage(bot, targetPos);
                    } else if (curBe instanceof AbstractFurnaceBlockEntity fbe) {
                        hm.syncOpenedFurnaceBelief(targetPos, fbe);
                    }
                    observedSummary[0] = HomesteadManager.formatContainerSummary(c, 12);
                    return true;
                }
            );
            if (st == WorkstationSession.Status.NEED_APPROACH) {
                BlockPos stand = hm.findAccessibleStandPosFor(level, targetPos, bot.blockPosition());
                ctrl.navigateToward(NavigationGoal.InteractTarget.of(targetPos, stand), true, ctrl.getBlackboard().allowHelperBlocks);
                checkExplicitBlockTaskStall(level, targetPos, "block_interact_failed", false);
                return;
            }
            if (st == WorkstationSession.Status.IN_PROGRESS) {
                blockTaskNoProgressTicks = 0;
                return;
            }
            String blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(targetPos).getBlock()).getPath();
            if (st == WorkstationSession.Status.COMPLETED) {
                completedQueuedActionsInBatch++;
                BridgeServer.emitActionEvent(bot, "block_interacted",
                    "Opened " + blockId + " at " + targetPos.toShortString() + " -> contents: [" + observedSummary[0] + "]");
                advanceOrCompleteBlockTask(true);
            } else {
                BridgeServer.emitActionEvent(bot, "block_interact_failed",
                    "Could not open " + blockId + " at " + targetPos.toShortString());
                advanceOrCompleteBlockTask(false);
            }
            return;
        }

        WorkstationSession.Status st = ws.tickDirectUseBlock(
            level, bot, blockTaskPos, ctrl.getGaze(), arbiter, "interact_block", MovementPhysics.INTERACT_REACH, () -> {
                BlockPos done = blockTaskPos;
                completedQueuedActionsInBatch++;
                BridgeServer.emitActionEvent(bot, "block_interacted",
                    "Interacted with block at " + done.toShortString());
                advanceOrCompleteBlockTask(true);
            }
        );
        if (st == WorkstationSession.Status.NEED_APPROACH) {
            BlockPos stand = hm.findAccessibleStandPosFor(level, blockTaskPos, bot.blockPosition());
            ctrl.navigateToward(NavigationGoal.InteractTarget.of(blockTaskPos, stand), true, ctrl.getBlackboard().allowHelperBlocks);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_interact_failed", false);
        } else if (st == WorkstationSession.Status.IN_PROGRESS) {
            blockTaskNoProgressTicks = 0;
        }
    }

    private boolean checkExplicitBlockTaskStall(
        ServerLevel level, BlockPos targetPos, String failEventName, boolean activelyProgressing
    ) {
        if (activelyProgressing) {
            blockTaskNoProgressTicks = 0;
            return false;
        }
        double distSq = bot.position().distanceToSqr(Vec3.atCenterOf(targetPos));
        boolean movedMeaningfully = bot.getDeltaMovement().horizontalDistanceSqr() > 0.0025;
        if (distSq + 0.05 < blockTaskBestDistSq) {
            blockTaskBestDistSq = distSq;
            blockTaskNoProgressTicks = 0;
            return false;
        }
        if (movedMeaningfully && blockTaskNoProgressTicks < 60) {
            return false;
        }
        blockTaskNoProgressTicks++;
        if (blockTaskNoProgressTicks < 140) {
            return false;
        }

        String detail = "Target at " + targetPos.toShortString() + " is occluded or unreachable after approach timeout";
        BlockState targetSt = level.getBlockState(targetPos);
        if (MovementExecutor.canMineFromEye(level, bot, targetPos, MovementPhysics.BLOCK_INTERACT_REACH)
            && !targetSt.isAir()
            && (targetSt.getDestroySpeed(level, targetPos) < 0.0f
                || targetSt.getDestroyProgress(bot, level, targetPos) <= 0.0f)) {
            String targetId = BuiltInRegistries.BLOCK.getKey(targetSt.getBlock()).getPath();
            detail = "Target " + targetId + " at " + targetPos.toShortString() + " is unbreakable or cannot be mined";
        } else {
            BlockHitResult occ = WorkstationSession.firstOccludingHitFromEye(level, bot.getEyePosition(), targetPos, 5.2);
            if (occ != null) {
                String occId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(occ.getBlockPos()).getBlock()).getPath();
                detail += " (occluded by " + occId + " at " + occ.getBlockPos().toShortString() + ")";
            }
        }

        long nowMs = System.currentTimeMillis();
        if (nowMs - lastLocalTrapCheckMs >= 15_000L) {
            lastLocalTrapCheckMs = nowMs;
            BlockPos bp = bot.blockPosition();
            HomesteadTopology.BreakCostEvaluator eval = HomesteadTopology.liveEvaluator(level, bot, ctrl.getHomesteadManager(), true);
            HomesteadTopology.BreachPlan esc = HomesteadTopology.solveEscapeFromBox(
                level, bp, bp.getX() - 3, bp.getX() + 3, bp.getY() - 1, bp.getY() + 2, bp.getZ() - 3, bp.getZ() + 3,
                eval, LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory()) >= 0
            );
            if (esc.outcome() == HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE
                || esc.outcome() == HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT) {
                String barrier = esc.dominantBarrierBlockId().isEmpty() ? "solid_barrier" : esc.dominantBarrierBlockId();
                BridgeServer.emitActionEvent(bot, "trapped_in_enclosure",
                    "Trapped inside sealed enclosure at " + bp.toShortString()
                        + " (outcome=" + esc.outcome().name().toLowerCase()
                        + ", barrier=" + barrier + ", minBreakTicks=" + esc.totalBreakTicks() + ")");
            }
        }

        BridgeServer.emitActionEvent(bot, failEventName, detail);
        advanceOrCompleteBlockTask(false);
        return true;
    }

    void tickPillarUp(ChannelArbiter arbiter) {
        if (pillarRemaining <= 0) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_done", "Finished pillaring up");
            return;
        }

        ServerLevel level = bot.serverLevel();
        BlockPos curCell = bot.blockPosition();
        if (curCell.getY() > pillarLastY) {
            pillarLastY = curCell.getY();
            pillarStallTicks = 0;
        } else if (++pillarStallTicks > 160) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed",
                "Pillaring stalled with no altitude gain at " + curCell.toShortString());
            return;
        }

        MovementExecutor moveExec = ctrl.getMovementExecutor();
        MovementPhysics.PillarPlacementOption opt = MovementPhysics.selectBestPillarOption(
            level, bot, curCell, bot.getY(), 0.92
        );
        if (opt == null && !moveExec.isInCriticalMicroFrame(bot, ctrl.getFallMitigation())) {
            BlockPos ceilingPos = curCell.above();
            BlockState ceilSt = level.getBlockState(ceilingPos);
            if (ceilSt.getCollisionShape(level, ceilingPos).isEmpty()) {
                BlockPos upperCeiling = curCell.above(2);
                BlockState upperSt = level.getBlockState(upperCeiling);
                if (!upperSt.getCollisionShape(level, upperCeiling).isEmpty()
                    && upperCeiling.getY() < Math.floor(bot.getY()) + 1.05 + MovementPhysics.entityHeight()) {
                    ceilingPos = upperCeiling;
                    ceilSt = upperSt;
                }
            }
            if (!ceilSt.isAir()
                && !ceilSt.getCollisionShape(level, ceilingPos).isEmpty()
                && !Pathfinder.isHazard(level, ceilingPos)
                && !(ceilSt.getBlock() instanceof FallingBlock)
                && ceilSt.getDestroySpeed(level, ceilingPos) >= 0.0f
                && !ceilSt.is(Blocks.OBSIDIAN)
                && CompatBridge.canEditClaim(bot, ceilingPos)
                && !SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, ceilingPos, ceilSt)
                && ctrl.getWorldView().sampleAnthropicPotential(level, ceilingPos) < 0.42
                && LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory()) >= 0) {
                MovementPhysics.MiningOption mine = MovementPhysics.evaluateBestMiningTool(bot, level, ceilingPos, ceilSt);
                if (AgentController.canBreakCeilingForPillar(ceilSt, mine)) {
                    moveExec.tickProgressiveMineBlock(bot, level, ctrl.getGaze(), ceilingPos, arbiter, "pillar_break_ceiling", true);
                    return;
                }
                String blockId = BuiltInRegistries.BLOCK.getKey(ceilSt.getBlock()).getPath();
                clearBlockTask();
                BridgeServer.emitActionEvent(bot, "pillar_failed",
                    "Overhead block " + blockId + " requires a proper mining tool not currently in inventory (mineTicks=" + mine.mineTicks() + ")");
                return;
            }
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed",
                "Current surface or blocks do not physically support jump-pillaring here");
            return;
        }

        BlockPos placePos = opt != null ? opt.placePos() : curCell;
        double targetSurfY = opt != null ? opt.newSurfaceY() : (curCell.getY() + 1.0);
        int slot = opt != null ? opt.inventorySlot() : -1;
        MovementExecutor.PillarStepOutcome outcome = moveExec.tickUnifiedPillarStep(
            bot, level, ctrl.getGaze(), placePos, targetSurfY, slot, arbiter, blockTaskReason, 93, () -> {
                pillarRemaining--;
                pillarStallTicks = 0;
            }
        );
        if (outcome == MovementExecutor.PillarStepOutcome.FAILED) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed", "Interrupted or blocked overhead while pillaring");
        }
    }

    private boolean tryPlaceBlockAt(BlockPos target, @Nullable String preferredItemId, ChannelArbiter arbiter) {
        ServerLevel level = bot.serverLevel();
        if (!level.getBlockState(target).canBeReplaced() || !CompatBridge.canPlaceInClaim(bot, target)) return false;
        if (!selectBlockItem(target, preferredItemId, arbiter)) return false;

        Direction supportDir = null;
        BlockPos supportPos = null;
        for (Direction d : Direction.values()) {
            BlockPos adj = target.relative(d);
            if (!level.getBlockState(adj).isAir()) {
                supportPos = adj;
                supportDir = d.getOpposite();
                break;
            }
        }
        if (supportPos == null) {
            supportPos = target.below();
            supportDir = Direction.UP;
        }

        arbiter.swingMainHand(bot);
        Vec3 hitPos = Vec3.atCenterOf(supportPos).add(
            supportDir.getStepX() * 0.5, supportDir.getStepY() * 0.5, supportDir.getStepZ() * 0.5
        );
        BlockHitResult hit = new BlockHitResult(hitPos, supportDir, supportPos, false);
        return bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit).consumesAction();
    }

    private boolean selectBlockItem(BlockPos targetPos, @Nullable String preferredItemId, ChannelArbiter arbiter) {
        if (preferredItemId != null && !preferredItemId.isBlank()) {
            ResourceLocation rl = ResourceLocation.tryParse(preferredItemId);
            if (rl != null) {
                Item wanted = BuiltInRegistries.ITEM.getValue(rl);
                for (int i = 0; i < 36; i++) {
                    if (bot.getInventory().getItem(i).is(wanted)) {
                        int hot = i >= 9 ? HomesteadManager.promoteToHotbar(bot.getInventory(), i) : i;
                        if (hot >= 0 && hot < 9) {
                            arbiter.selectHotbarSlot(bot, hot);
                            return true;
                        }
                    }
                }
            }
        }
        // Fallback routes strictly through shadow-priced Scaffold SSOT across 0..35 (never grabs raw logs from hotbar!)
        ServerLevel level = bot.serverLevel();
        int ssotSlot = MovementPhysics.selectBestBridgeBlockSlot(level, bot, targetPos, 0.85);
        if (ssotSlot < 0) {
            ssotSlot = LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory());
        }
        if (ssotSlot >= 0) {
            ssotSlot = TechTreePlanner.resolveOrExpandScaffoldSlot(level, bot, ssotSlot, bot.getController().isInTightMeleeCrisis());
            int hot = ssotSlot >= 9 ? HomesteadManager.promoteToHotbar(bot.getInventory(), ssotSlot) : ssotSlot;
            if (hot >= 0 && hot < 9) {
                arbiter.selectHotbarSlot(bot, hot);
                return true;
            }
        }
        return false;
    }
}
