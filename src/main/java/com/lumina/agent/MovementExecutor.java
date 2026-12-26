package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified Pure-Input 20Hz Path & Progressive World-Mutation Executor (v2.0):
 * - Time-sliced IncrementalSearch driver (<= 2.0ms / 180 nodes per tick -> zero chat/goto server lag spikes!).
 * - Strictly outputs pure virtual player inputs (zza, xxa, jump, sneak, sprint, GazeController, progressive mining).
 *   Zero setPos() teleporting, zero setDeltaMovement() anti-knockback cheats, zero 1-tick creative block deletion!
 * - Handles transient single-pass blocks (Big Dripleaf non-stop sprint), Magma sneak-walk, acoustic suspicion
 *   slow-peek, progressive multi-tick crack-stage mining, and SURPRISE_INTRUSION immediate repair & apology.
 */
public final class MovementExecutor {

    private enum ParkourPhase {
        NONE,
        RUNUP_BACK,
        SPRINT_TO_EDGE,
        MIDAIR_STEER
    }

    private List<Pathfinder.PathStep> path = Collections.emptyList();
    private int pathIndex = 0;
    @Nullable private BlockPos activeGoal = null;
    @Nullable private Pathfinder.IncrementalSearch inflightSearch = null;
    private int repathCooldown = 0;
    private int stepStuckTicks = 0;
    private Vec3 lastProgressPos = Vec3.ZERO;

    private ParkourPhase parkourPhase = ParkourPhase.NONE;
    private Vec3 takeoffCenter = null;
    private Vec3 jumpDirUnit = null;
    private int parkourTicks = 0;

    private boolean pillaringMidair = false;
    private int pillarTicks = 0;

    @Nullable private BlockPos activeMiningPos = null;
    private int activeMiningEntityId = -1;
    private float miningProgress = 0.0f;
    private int lastCrackStage = -1;

    private final Map<BlockPos, Long> failedWaypoints = new ConcurrentHashMap<>();
    private boolean directMode = false;

    public void setDirectMode(boolean direct) {
        this.directMode = direct;
    }

    public void clear() {
        cancelProgressiveMining(null);
        path = Collections.emptyList();
        pathIndex = 0;
        activeGoal = null;
        inflightSearch = null;
        parkourPhase = ParkourPhase.NONE;
        pillaringMidair = false;
        pillarTicks = 0;
        stepStuckTicks = 0;
    }

    public void cancelProgressiveMining(@Nullable ServerLevel level) {
        if (activeMiningPos != null && level != null) {
            int entityId = activeMiningEntityId >= 0 ? activeMiningEntityId : 1938471;
            level.destroyBlockProgress(entityId, activeMiningPos, -1);
        }
        activeMiningPos = null;
        activeMiningEntityId = -1;
        miningProgress = 0.0f;
        lastCrackStage = -1;
    }

    @Nullable
    public BlockPos getActiveGoal() {
        return activeGoal;
    }

    public boolean isMiningBlock() {
        return activeMiningPos != null;
    }

    public float getRemainingMineSeconds(AgentPlayer bot) {
        if (activeMiningPos == null) return 0.0f;
        BlockState st = bot.serverLevel().getBlockState(activeMiningPos);
        if (st.isAir()) return 0.0f;
        float perTick = Math.max(0.005f, st.getDestroyProgress(bot, bot.serverLevel(), activeMiningPos));
        float remTicks = Math.max(0.0f, (1.0f - miningProgress) / perTick);
        return remTicks / 20.0f;
    }

    public boolean isActionLocked(AgentPlayer bot, FallMitigation fallMitigation) {
        if (fallMitigation.isBusy()) return true;
        if (parkourPhase != ParkourPhase.NONE || pillaringMidair || activeMiningPos != null) return true;
        if (!bot.onGround() && pathIndex < path.size()) {
            Pathfinder.StepType t = path.get(pathIndex).type();
            return t == Pathfinder.StepType.SPRINT_JUMP
                || t == Pathfinder.StepType.TRANSIT_SPRINT
                || t == Pathfinder.StepType.VERTICAL_PILLAR
                || t == Pathfinder.StepType.MLG_WATER
                || t == Pathfinder.StepType.MLG_BOAT
                || t == Pathfinder.StepType.MLG_ITEM
                || t == Pathfinder.StepType.WATER_DROP
                || t == Pathfinder.StepType.SAFE_DROP_FALL;
        }
        return false;
    }

    public boolean isInCriticalMicroFrame(AgentPlayer bot, FallMitigation fallMitigation) {
        return fallMitigation.isBusy() || parkourPhase == ParkourPhase.SPRINT_TO_EDGE
            || parkourPhase == ParkourPhase.MIDAIR_STEER || pillaringMidair;
    }

    public List<Pathfinder.PathStep> getCurrentPath() {
        return path;
    }

    public int getPathIndex() {
        return pathIndex;
    }

    public void blacklistWaypoint(BlockPos pos, long untilGameTick) {
        failedWaypoints.put(pos.immutable(), untilGameTick);
    }

    public Vec3 sampleLookaheadDir(AgentPlayer bot, BlockPos goal, boolean allowMutation, double returnProb) {
        ServerLevel level = bot.serverLevel();
        pruneFailedWaypoints(level.getGameTime());

        boolean goalShifted = activeGoal == null || activeGoal.distSqr(goal) > 9.0;
        if ((path.isEmpty() || goalShifted || repathCooldown <= 0) && inflightSearch == null) {
            Pathfinder.Capabilities caps = Pathfinder.Capabilities.fromBot(bot, allowMutation, false, true, returnProb);
            inflightSearch = new Pathfinder.IncrementalSearch(
                level, bot.getX(), bot.getY(), bot.getZ(), goal, 1.5, caps, failedWaypoints.keySet()
            );
            activeGoal = goal;
            repathCooldown = 16;
        } else if (repathCooldown > 0) {
            repathCooldown--;
        }

        if (inflightSearch != null && inflightSearch.step(1.0, 70)) {
            path = inflightSearch.getResult();
            pathIndex = 0;
            inflightSearch = null;
        }

        if (path.isEmpty()) {
            Vec3 toG = Vec3.atBottomCenterOf(goal).subtract(bot.position());
            return toG.horizontalDistanceSqr() > 0.04 ? new Vec3(toG.x, 0.0, toG.z).normalize() : Vec3.ZERO;
        }

        while (pathIndex < path.size() - 1
            && Vec3.atBottomCenterOf(path.get(pathIndex).pos()).distanceToSqr(bot.position()) < 1.3) {
            pathIndex++;
        }
        int lookIdx = Math.min(path.size() - 1, pathIndex + 3);
        Vec3 wp = Vec3.atBottomCenterOf(path.get(lookIdx).pos());
        Vec3 delta = wp.subtract(bot.position());
        return delta.horizontalDistanceSqr() > 0.04 ? new Vec3(delta.x, 0.0, delta.z).normalize() : Vec3.ZERO;
    }

    public boolean tickNavigate(
        AgentPlayer bot,
        BlockPos dest,
        double arriveDist,
        boolean sprint,
        boolean allowBridgeAndPillar,
        boolean allowParkour,
        FallMitigation fallMitigation,
        ChannelArbiter arbiter
    ) {
        return tickNavigate(bot, dest, arriveDist, sprint, allowBridgeAndPillar, false, 0.88, allowParkour, fallMitigation, arbiter);
    }

    public boolean tickNavigate(
        AgentPlayer bot,
        BlockPos dest,
        double arriveDist,
        boolean sprint,
        boolean allowPlace,
        boolean allowMine,
        double returnProb,
        boolean allowParkour,
        FallMitigation fallMitigation,
        ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();
        GazeController gaze = bot.getController().getGaze();
        pruneFailedWaypoints(level.getGameTime());

        BlockPos underNow = BlockPos.containing(bot.getX(), bot.getY() - 0.08, bot.getZ());
        boolean standingOnTransient = MovementPhysics.profileSupportSurface(
            level, underNow, level.getBlockState(underNow), bot
        ).isTransient();
        if (!standingOnTransient && bot.position().distanceToSqr(Vec3.atCenterOf(dest)) <= arriveDist * arriveDist) {
            clear();
            return true;
        }
        // Self-rescue from a >= 2-block enclosed vertical pit in unclaimed wilderness even when caller passed allowPlace=false!
        if (!allowPlace && SubterraneanNavigator.isHorizontallyEnclosed(level, bot.blockPosition())
            && CompatBridge.canEditClaim(bot, bot.blockPosition())
            && bot.getController().getWorldView().sampleAnthropicPotential(level, bot.blockPosition()) < 0.25) {
            allowPlace = true;
            allowMine = true;
        }

        boolean goalChanged = activeGoal == null || activeGoal.distSqr(dest) > 2.25;
        boolean needRepath = path.isEmpty() || pathIndex >= path.size() || goalChanged || repathCooldown <= 0;
        if (needRepath && !isActionLocked(bot, fallMitigation)) {
            if (inflightSearch == null || !inflightSearch.getGoal().equals(dest)) {
                Pathfinder.Capabilities caps = Pathfinder.Capabilities.fromBot(bot, allowPlace, allowMine, allowParkour, returnProb);
                inflightSearch = new Pathfinder.IncrementalSearch(
                    level, bot.getX(), bot.getY(), bot.getZ(), dest, Math.max(1.2, arriveDist), caps, failedWaypoints.keySet()
                );
                activeGoal = dest;
            }
        } else if (repathCooldown > 0) {
            repathCooldown--;
        }

        if (inflightSearch != null) {
            if (inflightSearch.step(1.2, 85)) {
                cancelProgressiveMining(level);
                path = inflightSearch.getResult();
                pathIndex = 0;
                inflightSearch = null;
                repathCooldown = 22;
                stepStuckTicks = 0;
                lastProgressPos = bot.position();
                parkourPhase = ParkourPhase.NONE;
                pillaringMidair = false;
            }
        }

        if (path.isEmpty() || pathIndex >= path.size()) {
            return false;
        }

        Pathfinder.PathStep step = path.get(pathIndex);
        Vec3 targetCenter = new Vec3(step.pos().getX() + 0.5, step.surfaceY(), step.pos().getZ() + 0.5);

        double hDistSq = sq(targetCenter.x - bot.getX()) + sq(targetCenter.z - bot.getZ());
        double yDiff = Math.abs(targetCenter.y - bot.getY());
        double reachRad = (step.type() == Pathfinder.StepType.SPRINT_JUMP || step.type() == Pathfinder.StepType.TRANSIT_SPRINT)
            ? 0.55 : 0.45;
        boolean stepComplete = (step.type() == Pathfinder.StepType.VERTICAL_PILLAR)
            ? (bot.getY() >= step.surfaceY() - 0.06 && bot.onGround())
            : (hDistSq <= reachRad * reachRad && yDiff <= 0.65);

        if (stepComplete) {
            cancelProgressiveMining(level);
            pathIndex++;
            stepStuckTicks = 0;
            parkourPhase = ParkourPhase.NONE;
            pillaringMidair = false;
            lastProgressPos = bot.position();
            return !standingOnTransient && pathIndex >= path.size()
                && bot.position().distanceToSqr(Vec3.atCenterOf(dest)) <= arriveDist * arriveDist;
        }

        if (activeMiningPos != null || bot.position().distanceToSqr(lastProgressPos) > 0.035) {
            lastProgressPos = bot.position();
            stepStuckTicks = 0;
        } else if (++stepStuckTicks > 36) {
            cancelProgressiveMining(level);
            failedWaypoints.put(step.pos().immutable(), level.getGameTime() + 220L);
            parkourPhase = ParkourPhase.NONE;
            pillaringMidair = false;
            repathCooldown = 0;
            inflightSearch = null;
            path = Collections.emptyList();
            stepStuckTicks = 0;
            return false;
        }

        boolean suspiciousCorner = bot.getController().getWorldView().isInAcousticSuspicionZone(step.pos());
        boolean effectiveSprint = sprint && !suspiciousCorner;

        switch (step.type()) {
            case SPRINT_JUMP -> tickParkourStep(bot, gaze, step, targetCenter, arbiter);
            case TRANSIT_SPRINT -> steerToward(bot, gaze, targetCenter, true, false, arbiter, "transit_dripleaf");
            case SNEAK_WALK -> steerToward(bot, gaze, targetCenter, false, true, arbiter, "sneak_safe");
            case PLACE_BRIDGE -> tickBridgeStep(bot, level, gaze, step, targetCenter, arbiter);
            case VERTICAL_PILLAR -> tickVerticalPillarStep(bot, level, gaze, step, arbiter);
            case MINE_THROUGH -> tickMineThroughStep(bot, level, gaze, step, targetCenter, arbiter);
            case OPEN_DOOR -> tickDoorStep(bot, level, gaze, step, targetCenter, effectiveSprint, arbiter);
            case CLIMB -> tickClimbStep(bot, gaze, step, targetCenter, arbiter);
            default -> tickStandardStep(bot, gaze, step, targetCenter, effectiveSprint, standingOnTransient, arbiter);
        }
        return false;
    }

    public boolean tickProgressiveMineBlock(
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous
    ) {
        return tickProgressiveMineBlock(bot, level, gaze, targetPos, arbiter, owner, autonomous, true);
    }

    public boolean tickProgressiveMineBlock(
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous, boolean autoSelectBestTool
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
            cancelProgressiveMining(level);
            blacklistWaypoint(targetPos, level.getGameTime() + 600L);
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

        // Auto-promote matching tool from L2 backpack (9..35) if hotbar lacks a proper tool and not in tight melee!
        if (autoSelectBestTool && !bot.getController().isInTightMeleeCrisis()) {
            ensureMatchingToolInHotbar(bot, state);
        }
        MovementPhysics.MiningOption toolOpt = autoSelectBestTool
            ? MovementPhysics.evaluateBestMiningTool(bot, level, targetPos, state)
            : null;
        Vec3 hitCenter = Vec3.atCenterOf(targetPos);

        dispatch(arbiter, ChannelArbiter.Channel.LOOK, 78, 1, owner,
            () -> gaze.trackPoint(bot, hitCenter, 1.05f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MAINHAND, 78, 1, owner, false, () -> {
            if (!GazeController.isLookAligned(bot, hitCenter, 26.0f)) {
                return; // Wait for smooth spring gaze to turn onto the block before swinging pickaxe
            }
            if (toolOpt != null && toolOpt.bestToolSlot() >= 0 && toolOpt.bestToolSlot() < 9) {
                bot.getInventory().selected = toolOpt.bestToolSlot();
            }
            float delta = state.getDestroyProgress(bot, level, targetPos);
            if (delta <= 0.0f) {
                cancelProgressiveMining(level);
                return;
            }
            bot.swing(InteractionHand.MAIN_HAND, true);
            miningProgress += delta;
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
                    if (autonomous && bot.getController().getWorldView().checkMiningIntrusion(level, targetPos)) {
                        tryImmediateIntrusionPatch(bot, level, targetPos, brokenBlock);
                    }
                }
            }
        });
        return false;
    }

    private void tryImmediateIntrusionPatch(AgentPlayer bot, ServerLevel level, BlockPos breachedPos, Block originalBlock) {
        clear();
        blacklistWaypoint(breachedPos, level.getGameTime() + 3600L);
        // CRITICAL: Notify AutonomyEngine & SubterraneanNavigator immediately so they block this heading and NEVER re-dig it!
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
        boolean patched = false;
        if (patchSlot >= 0 && CompatBridge.canPlaceInClaim(bot, breachedPos)) {
            for (Direction dir : Direction.values()) {
                BlockPos anchor = breachedPos.relative(dir);
                if (!level.getBlockState(anchor).getCollisionShape(level, anchor).isEmpty()) {
                    inv.selected = patchSlot;
                    Vec3 hitVec = Vec3.atCenterOf(anchor).add(Vec3.atLowerCornerOf(dir.getOpposite().getUnitVec3i()).scale(0.5));
                    if (!GazeController.isLookAligned(bot, hitVec, 40.0f)) {
                        break;
                    }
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

    private void tickMineThroughStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        BlockPos minePos = step.mutatePos() != null ? step.mutatePos() : step.pos();
        if (!level.getBlockState(minePos).isAir()) {
            dispatch(arbiter, ChannelArbiter.Channel.MOVE, 64, 0, "mine_hold", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
            });
            tickProgressiveMineBlock(bot, level, gaze, minePos, arbiter, "path_mine", true);
        } else {
            steerToward(bot, gaze, targetCenter, false, false, arbiter, "mine_walk");
        }
    }

    private void tickVerticalPillarStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze, Pathfinder.PathStep step, ChannelArbiter arbiter
    ) {
        BlockPos placePos = step.mutatePos() != null ? step.mutatePos() : step.pos();
        double cx = step.pos().getX() + 0.5;
        double cz = step.pos().getZ() + 0.5;
        Vec3 columnCenter = new Vec3(cx, bot.getY(), cz);

        if (!pillaringMidair) {
            double offSq = sq(cx - bot.getX()) + sq(cz - bot.getZ());
            if (offSq > 0.05) {
                steerToward(bot, gaze, columnCenter, false, true, arbiter, "pillar_center");
                return;
            }
            if (bot.onGround()) {
                pillaringMidair = true;
                pillarTicks = 0;
                Vec3 belowAim = new Vec3(cx, placePos.getY(), cz);
                dispatch(arbiter, ChannelArbiter.Channel.LOOK, 82, 2, "pillar_look",
                    () -> gaze.trackPoint(bot, belowAim, 1.35f, false));
                dispatch(arbiter, ChannelArbiter.Channel.MOVE, 82, 2, "pillar_jump", () -> {
                    projectWorldMoveToInputs(bot, columnCenter.subtract(bot.position()), false, false);
                    bot.jumpFromGround();
                });
            }
            return;
        }

        pillarTicks++;
        Vec3 belowAim = new Vec3(cx, placePos.getY(), cz);
        dispatch(arbiter, ChannelArbiter.Channel.LOOK, 84, 2, "pillar_look",
            () -> gaze.trackPoint(bot, belowAim, 1.45f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MOVE, 80, 1, "pillar_balance",
            () -> projectWorldMoveToInputs(bot, columnCenter.subtract(bot.position()), false, false));

        if (bot.getY() >= step.surfaceY() + 0.02) {
            int slot = step.preferredHotbarSlot() >= 0 ? step.preferredHotbarSlot() : findAnyBuildingBlock(bot);
            if (slot >= 0) {
                dispatch(arbiter, ChannelArbiter.Channel.MAINHAND, 84, 2, "pillar_place", true, () -> {
                    BlockPos support = placePos.below();
                    Vec3 hitVec = new Vec3(cx, support.getY() + 1.0, cz);
                    if (!GazeController.isLookAligned(bot, hitVec, 28.0f)) {
                        return; // Must actually look down at pillar support before placing
                    }
                    bot.getInventory().selected = slot;
                    BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, support, false);
                    var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                    if (!res.consumesAction()) {
                        BlockHitResult directHit = new BlockHitResult(Vec3.atCenterOf(placePos), Direction.UP, placePos, false);
                        bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, directHit);
                    }
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    BlockState after = level.getBlockState(placePos);
                    if (!after.isAir()) {
                        EphemeralBlockTracker.recordPlacedBlock(level, placePos, after, "nav_pillar");
                    }
                    pillaringMidair = false;
                });
            } else {
                pillaringMidair = false;
            }
            return;
        }

        if (pillarTicks > 15 || (bot.onGround() && pillarTicks > 2)) {
            pillaringMidair = false;
        }
    }

    private void tickParkourStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step, Vec3 landCenter, ChannelArbiter arbiter
    ) {
        if (parkourPhase == ParkourPhase.NONE) {
            BlockPos curBlock = bot.blockPosition();
            takeoffCenter = new Vec3(curBlock.getX() + 0.5, bot.getY(), curBlock.getZ() + 0.5);
            Vec3 flat = new Vec3(landCenter.x - takeoffCenter.x, 0.0, landCenter.z - takeoffCenter.z);
            double len = flat.length();
            jumpDirUnit = (len > 1e-4) ? flat.scale(1.0 / len) : new Vec3(1, 0, 0);
            parkourTicks = 0;
            parkourPhase = step.needsRunup() ? ParkourPhase.RUNUP_BACK : ParkourPhase.SPRINT_TO_EDGE;
        }

        parkourTicks++;
        if (parkourTicks > 45) {
            parkourPhase = ParkourPhase.NONE;
            return;
        }

        switch (parkourPhase) {
            case RUNUP_BACK -> {
                Vec3 runupPoint = takeoffCenter.subtract(jumpDirUnit.scale(0.90));
                double dSq = sq(runupPoint.x - bot.getX()) + sq(runupPoint.z - bot.getZ());
                if (dSq <= 0.18 || parkourTicks > 12) {
                    parkourPhase = ParkourPhase.SPRINT_TO_EDGE;
                } else {
                    steerToward(bot, gaze, runupPoint, false, false, arbiter, "parkour_runup", 74, 0, null);
                }
            }
            case SPRINT_TO_EDGE -> {
                double along = (bot.getX() - takeoffCenter.x) * jumpDirUnit.x
                    + (bot.getZ() - takeoffCenter.z) * jumpDirUnit.z;
                // Kinematic Takeoff Gate: NEVER jump short over lava/chasms with misaligned Yaw or non-sprint speed!
                double yawRad = Math.toRadians(bot.getYRot());
                double lookDot = (-Math.sin(yawRad)) * jumpDirUnit.x + Math.cos(yawRad) * jumpDirUnit.z;
                double horizSpeed = Math.hypot(bot.getDeltaMovement().x, bot.getDeltaMovement().z);
                boolean takeoffReady = lookDot >= 0.84 && (bot.isSprinting() || horizSpeed >= 0.19 || parkourTicks > 18);

                if (bot.onGround() && along >= 0.34 && !takeoffReady && parkourTicks <= 16) {
                    // Reached ledge before head aligned / sprint engaged -> step back to align safely instead of jumping short!
                    parkourPhase = ParkourPhase.RUNUP_BACK;
                    steerToward(bot, gaze, landCenter, false, true, arbiter, "parkour_align_brake", 78, 1, null);
                    break;
                }

                boolean shouldJump = bot.onGround() && along >= 0.36 && takeoffReady;
                steerToward(
                    bot, gaze, landCenter, true, false, arbiter, "parkour_sprint",
                    shouldJump ? 80 : 76, shouldJump ? 2 : 0,
                    shouldJump ? () -> {
                        bot.setSprinting(true);
                        bot.jumpFromGround();
                    } : null
                );
                if (shouldJump) {
                    parkourPhase = ParkourPhase.MIDAIR_STEER;
                }
            }
            case MIDAIR_STEER -> {
                steerToward(bot, gaze, landCenter, true, false, arbiter, "parkour_air", 76, 0, null);
                if (bot.onGround() && parkourTicks > 4) {
                    parkourPhase = ParkourPhase.NONE;
                }
            }
            default -> parkourPhase = ParkourPhase.NONE;
        }
    }

    private void tickBridgeStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        BlockPos supportPos = step.mutatePos() != null ? step.mutatePos() : step.pos().below();
        if (level.getBlockState(supportPos).canBeReplaced()) {
            EphemeralBlockTracker.deferCleanup(6_000L);
            steerToward(bot, gaze, targetCenter, false, true, arbiter, "bridge_sneak");
            for (Direction dir : Direction.values()) {
                BlockPos anchor = supportPos.relative(dir);
                if (!level.getBlockState(anchor).getCollisionShape(level, anchor).isEmpty()) {
                    Vec3 hitPos = Vec3.atCenterOf(anchor).add(Vec3.atLowerCornerOf(dir.getOpposite().getUnitVec3i()).scale(0.5));
                    dispatch(arbiter, ChannelArbiter.Channel.LOOK, 80, 2, "bridge_place",
                        () -> gaze.trackPoint(bot, hitPos, 1.25f, false));
                    dispatch(arbiter, ChannelArbiter.Channel.MAINHAND, 80, 2, "bridge_place", true, () -> {
                        if (!GazeController.isLookAligned(bot, hitPos, 28.0f)) {
                            return; // Wait until gaze turns toward bridge anchor face
                        }
                        int blockSlot = step.preferredHotbarSlot() >= 0
                            ? step.preferredHotbarSlot()
                            : MovementPhysics.selectBestBridgeBlockSlot(level, bot, supportPos, 0.85);
                        if (blockSlot >= 0) {
                            bot.getInventory().selected = blockSlot;
                            BlockHitResult hit = new BlockHitResult(hitPos, dir.getOpposite(), anchor, false);
                            bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                            bot.swing(InteractionHand.MAIN_HAND, true);
                            BlockState placed = level.getBlockState(supportPos);
                            if (!placed.isAir()) {
                                EphemeralBlockTracker.recordPlacedBlock(level, supportPos, placed, "nav_bridge");
                            }
                        }
                    });
                    return;
                }
            }
        } else {
            steerToward(bot, gaze, targetCenter, false, true, arbiter, "bridge_walk");
        }
    }

    private void tickDoorStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, Vec3 targetCenter, boolean sprint, ChannelArbiter arbiter
    ) {
        BlockState st = level.getBlockState(step.pos());
        boolean closedDoor = (st.getBlock() instanceof DoorBlock && !st.getValue(DoorBlock.OPEN))
            || (st.getBlock() instanceof FenceGateBlock && !st.getValue(FenceGateBlock.OPEN));
        if (closedDoor && bot.position().distanceToSqr(targetCenter) <= 9.0) {
            dispatch(arbiter, ChannelArbiter.Channel.LOOK, 68, 1, "open_door_look",
                () -> gaze.trackPoint(bot, Vec3.atCenterOf(step.pos()), 1.0f, false));
            dispatch(arbiter, ChannelArbiter.Channel.MAINHAND, 72, 2, "open_door", true, () -> {
                if (!GazeController.isLookAligned(bot, Vec3.atCenterOf(step.pos()), 32.0f)) {
                    return;
                }
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(step.pos()), Direction.UP, step.pos(), false);
                bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                bot.swing(InteractionHand.MAIN_HAND, true);
            });
        }
        steerToward(bot, gaze, targetCenter, sprint, false, arbiter, "walk_door");
    }

    private void tickClimbStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        boolean climbUp = targetCenter.y > bot.getY() + 0.08;
        boolean holdLadder = !climbUp && targetCenter.y < bot.getY() - 0.08;
        steerToward(
            bot, gaze, targetCenter, false, holdLadder, arbiter, "climb",
            climbUp ? 70 : 60, climbUp ? 1 : 0,
            climbUp ? () -> bot.setJumping(true) : null
        );
    }

    private void tickStandardStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step,
        Vec3 targetCenter, boolean sprint, boolean onTransientNow, ChannelArbiter arbiter
    ) {
        int jb = MovementPhysics.getJumpBoostLevel(bot);
        BlockPos under = BlockPos.containing(bot.getX(), bot.getY() - 0.08, bot.getZ());
        float jf = bot.serverLevel().getBlockState(under).getBlock().getJumpFactor();
        double apex = MovementPhysics.jumpApexHeight(jb, jf);

        boolean shouldJump = !onTransientNow
            && (step.type() == Pathfinder.StepType.JUMP_STEP || (step.surfaceY() - bot.getY()) > MovementPhysics.MAX_AUTO_STEP)
            && bot.onGround()
            && Pathfinder.hasSweptClearance(bot.serverLevel(), bot.getController().getWorldView(),
                bot.getX(), bot.getY() + 0.02, bot.getY() + apex + MovementPhysics.entityHeight(),
                bot.getZ(), MovementPhysics.entityWidth(), bot);

        boolean mustSprint = onTransientNow || sprint;
        steerToward(
            bot, gaze, targetCenter, mustSprint && !shouldJump, false, arbiter, "nav_move",
            shouldJump ? 68 : 60, shouldJump ? 1 : 0,
            shouldJump ? bot::jumpFromGround : null
        );
    }

    private void steerToward(
        AgentPlayer bot, GazeController gaze, Vec3 target, boolean sprint, boolean sneak,
        ChannelArbiter arbiter, String owner
    ) {
        steerToward(bot, gaze, target, sprint, sneak, arbiter, owner, 60, 0, null);
    }

    private void steerToward(
        AgentPlayer bot, GazeController gaze, Vec3 target, boolean sprint, boolean sneak,
        ChannelArbiter arbiter, String owner, int movePriority, int moveLockTicks, @Nullable Runnable extraMoveAction
    ) {
        Vec3 lookPoint = new Vec3(target.x, target.y + bot.getEyeHeight() * 0.85, target.z);
        // Kinematic LOOK-MOVE Coupling Invariant:
        // Whenever sprinting, jumping/parkouring, or traversing hazards (movePriority >= 65),
        // heading LOOK MUST dominate passive social eye-contact (50) so sprint forwardInput (>0.55) is never starved!
        int lookPriority = (parkourPhase != ParkourPhase.NONE)
            ? Math.max(78, movePriority)
            : (sprint ? Math.max(68, movePriority) : (movePriority >= 65 ? movePriority : 45));
        float gazeUrgency = (parkourPhase != ParkourPhase.NONE || sprint) ? 1.05f : 0.72f;
        dispatch(arbiter, ChannelArbiter.Channel.LOOK, lookPriority, moveLockTicks, owner,
            () -> gaze.trackPoint(bot, lookPoint, gazeUrgency, false));
        dispatch(arbiter, ChannelArbiter.Channel.MOVE, movePriority, moveLockTicks, owner, () -> {
            projectWorldMoveToInputs(bot, target.subtract(bot.position()), sprint, sneak);
            if (extraMoveAction != null) extraMoveAction.run();
        });
    }

    public static void projectWorldMoveToInputs(AgentPlayer bot, Vec3 worldDelta, boolean sprint, boolean sneak) {
        double dx = worldDelta.x;
        double dz = worldDelta.z;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len <= 1e-4) {
            bot.zza = 0.0f;
            bot.xxa = 0.0f;
            bot.setSprinting(false);
            bot.setShiftKeyDown(sneak);
            return;
        }
        double nx = dx / len;
        double nz = dz / len;

        double yawRad = Math.toRadians(bot.getYRot());
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        double leftX = Math.cos(yawRad);
        double leftZ = Math.sin(yawRad);

        float forwardInput = (float) Mth.clamp(nx * fwdX + nz * fwdZ, -1.0, 1.0);
        float strafeInput = (float) Mth.clamp(nx * leftX + nz * leftZ, -1.0, 1.0);

        bot.zza = forwardInput;
        bot.xxa = strafeInput;
        bot.setShiftKeyDown(sneak);
        bot.setSprinting(sprint && !sneak && forwardInput > 0.55f);
    }

    private void dispatch(
        ChannelArbiter arbiter, ChannelArbiter.Channel channel, int priority, int lockTicks,
        String owner, Runnable action
    ) {
        if (directMode) {
            if (blockedByHigherPriority(arbiter, channel, priority, owner)) return;
            action.run();
        } else {
            arbiter.submit(channel, priority, lockTicks, owner, action);
        }
    }

    private void dispatch(
        ChannelArbiter arbiter, ChannelArbiter.Channel channel, int priority, int lockTicks,
        String owner, boolean claimsUseItem, Runnable action
    ) {
        if (directMode) {
            if (blockedByHigherPriority(arbiter, channel, priority, owner)) return;
            action.run();
        } else {
            arbiter.submit(channel, priority, lockTicks, owner, claimsUseItem, action);
        }
    }

    private static boolean blockedByHigherPriority(ChannelArbiter arbiter, ChannelArbiter.Channel channel, int priority, String owner) {
        return arbiter.isChannelBlocked(channel, priority, owner);
    }

    private static void ensureMatchingToolInHotbar(AgentPlayer bot, BlockState state) {
        var inv = bot.getInventory();
        java.util.function.Predicate<ItemStack> pred = null;
        if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE)) {
            pred = s -> s.getItem() instanceof net.minecraft.world.item.PickaxeItem;
        } else if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE)) {
            pred = s -> s.getItem() instanceof net.minecraft.world.item.AxeItem;
        } else if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL)) {
            pred = s -> s.getItem() instanceof net.minecraft.world.item.ShovelItem;
        }
        if (pred == null) return;
        for (int i = 0; i < 9; i++) {
            if (pred.test(inv.getItem(i))) return; // Already in L1 hotbar!
        }
        int bestL2 = -1;
        double bestTier = -1.0;
        for (int i = 9; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (pred.test(st)) {
                double t = HomesteadManager.toolTierScore(st);
                if (t > bestTier) {
                    bestTier = t;
                    bestL2 = i;
                }
            }
        }
        if (bestL2 >= 9) {
            HomesteadManager.promoteToHotbar(inv, bestL2);
        }
    }

    private static int findAnyBuildingBlock(AgentPlayer bot) {
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof BlockItem) return i;
        }
        return -1;
    }

    private void pruneFailedWaypoints(long nowTick) {
        failedWaypoints.entrySet().removeIf(e -> e.getValue() <= nowTick);
    }

    private static double sq(double v) {
        return v * v;
    }
}
