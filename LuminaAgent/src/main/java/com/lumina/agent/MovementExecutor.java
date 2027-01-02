package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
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

    public enum PillarStepOutcome {
        IN_PROGRESS,
        PLACED,
        FAILED
    }

    private List<Pathfinder.PathStep> path = Collections.emptyList();
    private int pathIndex = 0;
    @Nullable private BlockPos activeGoal = null;
    @Nullable private Pathfinder.IncrementalSearch inflightSearch = null;
    private int repathCooldown = 0;
    private int consecutiveEmptyRepaths = 0;
    @Nullable private Vec3 lastEmptyRepathPos = null;
    private int stepStuckTicks = 0;
    private Vec3 lastProgressPos = Vec3.ZERO;

    private ParkourPhase parkourPhase = ParkourPhase.NONE;
    private Vec3 takeoffCenter = null;
    private Vec3 jumpDirUnit = null;
    private int parkourTicks = 0;

    private boolean pillaringMidair = false;
    private int pillarTicks = 0;
    private int pillarAimWaitTicks = 0;

    @Nullable private BlockPos activeMiningPos = null;
    private int activeMiningEntityId = -1;
    private float miningProgress = 0.0f;
    private int lastCrackStage = -1;
    @Nullable private BlockPos lastMiningAdvancePos = null;
    private long lastMiningAdvanceTick = Long.MIN_VALUE;

    private final Map<BlockPos, Long> failedWaypoints = new ConcurrentHashMap<>();

    // Layer-2 Macro / Topological Portal Detour state (breaks 3D cave & 2D peninsula local minima uniformly)
    @Nullable private BlockPos macroTrackedDest = null;
    private double macroBestDistToDest = Double.MAX_VALUE;
    private int macroStagnantTicks = 0;
    @Nullable private BlockPos macroDetourGoal = null;
    private boolean macroDetourIsPortal = false;
    private int macroDetourTicks = 0;
    private int macroDetourSign = 1;

    public void clear() {
        cancelProgressiveMining(null);
        lastMiningAdvancePos = null;
        lastMiningAdvanceTick = Long.MIN_VALUE;
        clearPathOnly();
        macroTrackedDest = null;
        macroBestDistToDest = Double.MAX_VALUE;
        macroStagnantTicks = 0;
        macroDetourGoal = null;
        macroDetourIsPortal = false;
        macroDetourTicks = 0;
    }

    /** Clears active navigation path/search state without cancelling in-progress block mining cracks. */
    public void clearPathOnly() {
        path = Collections.emptyList();
        pathIndex = 0;
        activeGoal = null;
        inflightSearch = null;
        consecutiveEmptyRepaths = 0;
        lastEmptyRepathPos = null;
        parkourPhase = ParkourPhase.NONE;
        pillaringMidair = false;
        pillarTicks = 0;
        pillarAimWaitTicks = 0;
        stepStuckTicks = 0;
    }

    /** True while navigating toward an underwater target below current Y (suppresses swim_float repath bounce). */
    public boolean isActivelyDiving(AgentPlayer bot) {
        if (bot == null || !bot.isInWater() || activeGoal == null) return false;
        if (activeGoal.getY() >= bot.getY() - 0.5) return false;
        return !path.isEmpty() || inflightSearch != null;
    }

    public boolean isExecutingMacroDetour() {
        return macroDetourGoal != null && macroDetourTicks > 0;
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

    @Nullable
    public BlockPos getActiveMiningPos() {
        return activeMiningPos;
    }

    /**
     * Pure-physics mining liveness predicate: true iff vanilla {@code miningProgress} on {@code targetPos}
     * genuinely advanced in Phase-2 execution within the last 2 ticks (distinguishing real progress from
     * occluded/unbreakable/gaze-stalled no-op calls).
     */
    public boolean hasRecentMiningAdvance(@Nullable BlockPos targetPos, long currentGameTime) {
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
                || t == Pathfinder.StepType.MINE_CEILING_PILLAR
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

    public boolean isWaypointBlacklisted(BlockPos pos, long nowGameTick) {
        Long until = failedWaypoints.get(pos);
        return until != null && until > nowGameTick;
    }

    /** True when an incremental A* search is currently running across ticks (honest SLOW_TICK telemetry). */
    public boolean hasInflightSearch() {
        return inflightSearch != null;
    }

    /** Exponential backoff ticks for repeated unreachable/empty A* searches: 20 -> 40 -> 80 ticks. */
    static int computeEmptyRepathBackoffTicks(int consecutiveEmptySearches) {
        int exp = Math.max(0, Math.min(2, consecutiveEmptySearches - 1));
        return Math.min(80, 20 << exp);
    }

    public Vec3 sampleLookaheadDir(AgentPlayer bot, BlockPos goal, boolean allowMutation, double returnProb) {
        ServerLevel level = bot.serverLevel();
        pruneFailedWaypoints(level.getGameTime());

        boolean goalShifted = activeGoal == null || activeGoal.distSqr(goal) > 9.0;
        if ((goalShifted || repathCooldown <= 0) && inflightSearch == null) {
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
            if (path.isEmpty()) {
                consecutiveEmptyRepaths++;
                repathCooldown = computeEmptyRepathBackoffTicks(consecutiveEmptyRepaths);
            } else {
                consecutiveEmptyRepaths = 0;
            }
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
        return tickNavigate(
            bot, NavigationGoal.fromLegacy(dest, arriveDist),
            sprint, allowPlace, allowMine, returnProb, allowParkour, fallMitigation, arbiter
        );
    }

    public boolean tickNavigate(
        AgentPlayer bot,
        NavigationGoal navGoal,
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
        BlockPos dest = navGoal.anchorPos();

        // Online O(1) Bellman Return-Time Field update from real lived locomotion transitions
        HomesteadManager hm = bot.getController().getHomesteadManager();
        if (hm.hasHomestead() && hm.getHomesteadAnchor() != null) {
            bot.getController().getWorldView().recordLocomotionReturnTime(
                level.dimension().location().toString(), bot.blockPosition(), hm.getHomesteadAnchor(), System.currentTimeMillis()
            );
        }

        BlockPos underNow = BlockPos.containing(bot.getX(), bot.getY() - 0.08, bot.getZ());
        boolean standingOnTransient = MovementPhysics.profileSupportSurface(
            level, underNow, level.getBlockState(underNow), bot
        ).isTransient();
        if (!standingOnTransient && navGoal.isSatisfiedByBot(level, bot)) {
            clear();
            return true;
        }
        // Pose-height reconciliation: standing eye (+1.62m) at current spot already sees InteractTarget,
        // only lowered crouch/swim eye height clipped the edge -> rise smoothly so next tick satisfies live eye LOS.
        if (!standingOnTransient && navGoal instanceof NavigationGoal.InteractTarget
            && navGoal.isSatisfied(level, bot.getX(), bot.getY(), bot.getZ())
            && (bot.isShiftKeyDown() || bot.isSwimming())) {
            dispatch(arbiter, ChannelArbiter.Channel.MOVE, 64, 0, "interact_stand_up", () -> {
                bot.setShiftKeyDown(false);
                bot.setSprinting(false);
            });
            return false;
        }

        // Layer-2 Hierarchical Topological Portal & Macro-Detour State Machine:
        // Breaks both 3D subterranean/enclosed local minima (e.g. reverse-heading mine shafts & same-Y caves)
        // and 2D surface river-peninsula local minima uniformly for ALL callers (Autonomy, Homestead, Goto, Follow).
        SubjectiveWorldView wv = bot.getController().getWorldView();
        double curDestDist = bot.position().distanceTo(Vec3.atBottomCenterOf(dest));
        if (macroTrackedDest == null || macroTrackedDest.distSqr(dest) > 16.0) {
            macroTrackedDest = dest.immutable();
            macroBestDistToDest = curDestDist;
            macroStagnantTicks = 0;
            macroDetourGoal = null;
            macroDetourIsPortal = false;
            macroDetourTicks = 0;
        } else if (curDestDist + 2.0 < macroBestDistToDest) {
            macroBestDistToDest = curDestDist;
            macroStagnantTicks = 0;
        }
        if (macroDetourGoal != null) {
            if (macroDetourIsPortal) {
                if (wv.isOnTrueOpenSurface(level, bot.blockPosition())) {
                    // Exited enclosure onto open sky -> hand control straight back to primary goal A*!
                    macroDetourGoal = null;
                    macroDetourIsPortal = false;
                    macroDetourTicks = 0;
                    macroBestDistToDest = curDestDist;
                } else if (bot.position().distanceToSqr(Vec3.atBottomCenterOf(macroDetourGoal)) <= 4.0) {
                    // Reached intermediate portal while still subterranean -> chain smoothly to the next exit portal!
                    BlockPos nextPortal = selectSubterraneanPortalWaypoint(level, bot, allowMine);
                    if (nextPortal != null && !nextPortal.equals(macroDetourGoal)) {
                        macroDetourGoal = nextPortal;
                        macroDetourTicks = 160;
                    } else {
                        macroDetourGoal = null;
                        macroDetourIsPortal = false;
                        macroDetourTicks = 0;
                    }
                } else if (--macroDetourTicks <= 0) {
                    blacklistWaypoint(macroDetourGoal, level.getGameTime() + 400L);
                    macroDetourGoal = null;
                    macroDetourIsPortal = false;
                }
            } else {
                if (bot.position().distanceToSqr(Vec3.atBottomCenterOf(macroDetourGoal)) <= 12.25
                    || --macroDetourTicks <= 0
                    || curDestDist < macroBestDistToDest - 1.5) {
                    macroDetourGoal = null;
                    macroDetourTicks = 0;
                }
            }
        } else if (curDestDist > 16.0 && activeMiningPos == null && ++macroStagnantTicks >= 140) {
            BlockPos detour = wv.isSubterranean(level, bot.blockPosition())
                ? selectSubterraneanPortalWaypoint(level, bot, allowMine)
                : pickMacroDetourWaypoint(level, bot, dest, macroDetourSign);
            macroDetourSign = -macroDetourSign;
            macroStagnantTicks = 0;
            if (detour != null) {
                macroDetourGoal = detour;
                macroDetourIsPortal = wv.isSubterranean(level, bot.blockPosition());
                macroDetourTicks = 160;
            }
        }

        NavigationGoal effectiveGoal = macroDetourGoal != null
            ? NavigationGoal.StandPoint.near(macroDetourGoal, macroDetourIsPortal ? 1.8 : 2.5)
            : navGoal;
        BlockPos effectiveDest = effectiveGoal.anchorPos();
        boolean goalChanged = activeGoal == null || activeGoal.distSqr(effectiveDest) > 2.25;
        boolean pathEmpty = path.isEmpty() || pathIndex >= path.size();
        boolean approachingPartialEnd = !pathEmpty
            && (path.size() - pathIndex) <= 5
            && path.get(path.size() - 1).pos().distSqr(effectiveDest) > 16.0;
        boolean driftedOffPath = !pathEmpty
            && bot.position().distanceToSqr(Vec3.atBottomCenterOf(path.get(pathIndex).pos())) > 6.25;

        if (goalChanged || (lastEmptyRepathPos != null && bot.position().distanceToSqr(lastEmptyRepathPos) > 2.25)) {
            consecutiveEmptyRepaths = 0;
            lastEmptyRepathPos = null;
            repathCooldown = 0;
        }

        // Event-driven healthy-path retention + exponential backoff on repeated unreachable searches (kills 20Hz A* storm!)
        boolean needRepath = goalChanged || ((pathEmpty || approachingPartialEnd || driftedOffPath) && repathCooldown <= 0);
        if (needRepath && !isActionLocked(bot, fallMitigation)) {
            if (inflightSearch == null || !inflightSearch.getNavigationGoal().equals(effectiveGoal)) {
                Pathfinder.Capabilities caps = Pathfinder.Capabilities.fromBot(bot, allowPlace, allowMine, allowParkour, returnProb);
                inflightSearch = new Pathfinder.IncrementalSearch(
                    level, bot.getX(), bot.getY(), bot.getZ(), effectiveGoal, caps, failedWaypoints.keySet()
                );
                activeGoal = effectiveDest;
            }
        } else if (repathCooldown > 0) {
            repathCooldown--;
        }

        if (inflightSearch != null) {
            if (inflightSearch.step(1.35, 48)) {
                cancelProgressiveMining(level);
                boolean reachedGoal = inflightSearch.didReachGoal();
                List<Pathfinder.PathStep> nextPath = inflightSearch.getResult();
                inflightSearch = null;
                if (nextPath.isEmpty()) {
                    consecutiveEmptyRepaths++;
                    lastEmptyRepathPos = bot.position();
                    repathCooldown = computeEmptyRepathBackoffTicks(consecutiveEmptyRepaths);
                } else {
                    consecutiveEmptyRepaths = 0;
                    lastEmptyRepathPos = null;
                    repathCooldown = 20;
                }
                stepStuckTicks = 0;
                lastProgressPos = bot.position();
                parkourPhase = ParkourPhase.NONE;
                pillaringMidair = false;
                pillarAimWaitTicks = 0;

                // Parameter-free Local-Minimum Detection:
                // When Layer-1 A* on the primary goal cannot reach dest AND makes < 1.0 block of net progress
                // across its full search horizon, we are provably trapped in a non-convex pocket -> immediately
                // escalate to Layer-2 Topological Portal Routing (skipping nearby <=10m InteractTargets like ceiling ores!).
                boolean nearbyInteractGoal = (navGoal instanceof NavigationGoal.InteractTarget) && curDestDist <= 10.0;
                if (macroDetourGoal == null && activeMiningPos == null && !nearbyInteractGoal) {
                    double pathEndDist = nextPath.isEmpty()
                        ? curDestDist
                        : Vec3.atBottomCenterOf(nextPath.get(nextPath.size() - 1).pos()).distanceTo(Vec3.atBottomCenterOf(dest));
                    if (isLocalMinimumPartial(reachedGoal, curDestDist, pathEndDist)) {
                        boolean sub = wv.isSubterranean(level, bot.blockPosition());
                        BlockPos portal = sub
                            ? selectSubterraneanPortalWaypoint(level, bot, allowMine)
                            : (curDestDist > 10.0 ? pickMacroDetourWaypoint(level, bot, dest, macroDetourSign) : null);
                        if (portal != null) {
                            macroDetourGoal = portal;
                            macroDetourIsPortal = sub;
                            macroDetourTicks = 160;
                            macroDetourSign = -macroDetourSign;
                            path = Collections.emptyList();
                            pathIndex = 0;
                            repathCooldown = 0;
                            return false;
                        }
                    }
                }

                path = nextPath;
                pathIndex = computeForwardSpliceIndex(nextPath, bot.position());
            }
        }

        if (path.isEmpty() || pathIndex >= path.size()) {
            return false;
        }

        // Generalized boat crossing lifecycle: deploy boat for long open surface water crossings (>= 10 steps)
        // across ALL navigation callers (Autonomy, Explore, Companion, Goto), when destination is dry land.
        if (!bot.isPassenger() && bot.isInWater() && bot.getController().getBlackboard().autoBoatCrossing
            && !bot.getController().isInTightMeleeCrisis() && !Pathfinder.isWater(level, dest)) {
            int consecutiveSurfaceSwim = 0;
            for (int i = pathIndex; i < path.size() && consecutiveSurfaceSwim < 10; i++) {
                Pathfinder.StepType st = path.get(i).type();
                if (st == Pathfinder.StepType.SWIM_SURFACE || st == Pathfinder.StepType.SWIM) {
                    consecutiveSurfaceSwim++;
                } else {
                    break;
                }
            }
            if (consecutiveSurfaceSwim >= 10) {
                bot.getController().tryDeployBoatInWater(dest);
                if (bot.isPassenger()) {
                    clear();
                    return false;
                }
            }
        }

        Pathfinder.PathStep step = path.get(pathIndex);
        Vec3 targetCenter = new Vec3(step.pos().getX() + 0.5, step.surfaceY(), step.pos().getZ() + 0.5);

        double hDistSq = sq(targetCenter.x - bot.getX()) + sq(targetCenter.z - bot.getZ());
        double yDiff = Math.abs(targetCenter.y - bot.getY());
        boolean isAquatic = Pathfinder.isAquaticStep(step.type());
        double reachRad = isAquatic
            ? (step.type() == Pathfinder.StepType.SWIM_EXIT ? 0.55 : 0.62)
            : ((step.type() == Pathfinder.StepType.SPRINT_JUMP || step.type() == Pathfinder.StepType.TRANSIT_SPRINT)
                ? 0.55 : 0.45);
        double yTol = isAquatic
            ? ((step.type() == Pathfinder.StepType.SWIM_SURFACE || step.type() == Pathfinder.StepType.SWIM) ? 1.05 : 0.85)
            : 0.65;
        boolean isPillarStep = step.type() == Pathfinder.StepType.VERTICAL_PILLAR
            || step.type() == Pathfinder.StepType.MINE_CEILING_PILLAR;
        boolean stepComplete = isPillarStep
            ? (bot.getY() >= step.surfaceY() - 0.06 && bot.onGround())
            : (hDistSq <= reachRad * reachRad && yDiff <= yTol);

        if (stepComplete) {
            cancelProgressiveMining(level);
            pathIndex++;
            stepStuckTicks = 0;
            parkourPhase = ParkourPhase.NONE;
            pillaringMidair = false;
            lastProgressPos = bot.position();
            return !standingOnTransient && pathIndex >= path.size()
                && navGoal.isSatisfiedByBot(level, bot);
        }

        if (hasRecentMiningAdvance(activeMiningPos, level.getGameTime())
            || bot.position().distanceToSqr(lastProgressPos) > 0.035) {
            lastProgressPos = bot.position();
            stepStuckTicks = 0;
        } else if (++stepStuckTicks > 36) {
            cancelProgressiveMining(level);
            long blacklistTtl = curDestDist > 16.0 ? 600L : 220L;
            failedWaypoints.put(step.pos().immutable(), level.getGameTime() + blacklistTtl);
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
            case MINE_STAIR_UP -> tickMineStairUpStep(bot, level, gaze, step, targetCenter, arbiter);
            case MINE_STAIR_DOWN -> tickMineStairDownStep(bot, level, gaze, step, targetCenter, arbiter);
            case MINE_CEILING_PILLAR -> tickMineCeilingPillarStep(bot, level, gaze, step, arbiter);
            case OPEN_DOOR -> tickDoorStep(bot, level, gaze, step, targetCenter, effectiveSprint, arbiter);
            case CLIMB -> tickClimbStep(bot, gaze, step, targetCenter, arbiter);
            case SWIM, SWIM_SURFACE -> tickSwimSurfaceStep(bot, gaze, step, targetCenter, effectiveSprint, arbiter);
            case SWIM_3D -> tickSwim3DStep(bot, gaze, step, targetCenter, effectiveSprint, arbiter);
            case SWIM_EXIT -> tickSwimExitStep(bot, gaze, step, targetCenter, arbiter);
            default -> tickStandardStep(bot, gaze, step, targetCenter, effectiveSprint, standingOnTransient, arbiter);
        }
        return false;
    }

    public boolean tickProgressiveMineBlock(
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous
    ) {
        return tickProgressiveMineBlock(bot, level, gaze, targetPos, arbiter, owner, autonomous, true, -1, null);
    }

    public boolean tickProgressiveMineBlock(
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous, boolean autoSelectBestTool
    ) {
        return tickProgressiveMineBlock(bot, level, gaze, targetPos, arbiter, owner, autonomous, autoSelectBestTool, -1, null);
    }

    public boolean tickProgressiveMineBlock(
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous, boolean autoSelectBestTool, int forcedHotbarSlot
    ) {
        return tickProgressiveMineBlock(bot, level, gaze, targetPos, arbiter, owner, autonomous, autoSelectBestTool, forcedHotbarSlot, null);
    }

    /**
     * Physical Zero-Through-Wall Mining Invariant:
     * True iff an unobstructed {@code ClipContext.Block.OUTLINE} ray from {@code eye} reaches {@code targetPos}
     * within {@code maxReach} (or {@code eye} is physically inside {@code targetPos} during suffocation rescue).
     */
    public static boolean hasMiningLineOfSight(
        net.minecraft.world.level.BlockGetter level, Vec3 eye, BlockPos targetPos, double maxReach,
        @Nullable net.minecraft.world.entity.Entity ctxEntity
    ) {
        if (level == null || eye == null || targetPos == null) return false;
        if (BlockPos.containing(eye).equals(targetPos)) return true;
        var ctx = ctxEntity != null
            ? net.minecraft.world.phys.shapes.CollisionContext.of(ctxEntity)
            : net.minecraft.world.phys.shapes.CollisionContext.empty();
        return WorkstationSession.raycastBlockHitFromEye(level, eye, targetPos, maxReach, null, ctx) != null;
    }

    /** Single canonical outer mining/interaction reachability gate shared by all controllers and sessions. */
    public static boolean canMineFromEye(
        net.minecraft.world.level.BlockGetter level, AgentPlayer bot, BlockPos targetPos, double maxReach
    ) {
        if (level == null || bot == null || targetPos == null) return false;
        return hasMiningLineOfSight(level, bot.getEyePosition(), targetPos, maxReach, bot);
    }

    public boolean tickProgressiveMineBlock(
        AgentPlayer bot, ServerLevel level, GazeController gaze, BlockPos targetPos,
        ChannelArbiter arbiter, String owner, boolean autonomous, boolean autoSelectBestTool,
        int forcedHotbarSlot, @Nullable Runnable onBreakCommitted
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
        // Physical Zero-Through-Wall Mining Invariant: NEVER destroy a block occluded behind another solid block!
        BlockHitResult losHit = BlockPos.containing(bot.getEyePosition()).equals(targetPos)
            ? null
            : WorkstationSession.raycastBlockHit(level, bot, targetPos, MovementPhysics.BLOCK_INTERACT_REACH);
        if (!BlockPos.containing(bot.getEyePosition()).equals(targetPos) && losHit == null) {
            cancelProgressiveMining(level);
            blacklistWaypoint(targetPos, level.getGameTime() + 120L);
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
        if (autonomous && toolOpt != null && !MovementPhysics.canSafelyBreakWithoutDestroyingOre(state, toolOpt)) {
            cancelProgressiveMining(level);
            blacklistWaypoint(targetPos, level.getGameTime() + 600L);
            return false;
        }
        Vec3 hitCenter = losHit != null ? losHit.getLocation() : Vec3.atCenterOf(targetPos);

        dispatch(arbiter, ChannelArbiter.Channel.LOOK, 78, 1, owner,
            () -> gaze.trackPoint(bot, hitCenter, 1.05f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MAINHAND, 78, 1, owner, false, () -> {
            if (!GazeController.isLookAligned(bot, hitCenter, 26.0f)) {
                return; // Wait for smooth spring gaze to turn onto the block before swinging pickaxe
            }
            if (forcedHotbarSlot >= 0 && forcedHotbarSlot < 9) {
                bot.getInventory().selected = forcedHotbarSlot;
            } else if (toolOpt != null && toolOpt.bestToolSlot() >= 0) {
                int slot = toolOpt.bestToolSlot();
                if (slot >= 9) {
                    // Abolish 0-tick WORLD L2 swap: request real safe-window E-key fetch via LoadoutPrepPlanner!
                    LoadoutPrepPlanner prep = bot.getController().getLoadoutPrep();
                    prep.requestSlotFetch(slot);
                    if (prep.isGuiOpen()) {
                        return; // Wait cleanly while E-key GUI batch promotes the tool into hotbar 0..8!
                    }
                    // If unsafe combat edge blocks E-key GUI, gracefully fall back to best L1 hotbar tool (0..8)
                    MovementPhysics.MiningOption l1Fallback = MovementPhysics.evaluateBestHotbarMiningTool(bot, level, targetPos, state);
                    if (autonomous && !MovementPhysics.canSafelyBreakWithoutDestroyingOre(state, l1Fallback)) {
                        cancelProgressiveMining(level);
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
                cancelProgressiveMining(level);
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
                        tryImmediateIntrusionPatch(bot, level, targetPos, brokenBlock);
                    }
                    if (onBreakCommitted != null) {
                        onBreakCommitted.run();
                    }
                }
            }
        });
        return false;
    }

    private void tryImmediateIntrusionPatch(AgentPlayer bot, ServerLevel level, BlockPos breachedPos, Block originalBlock) {
        clear();
        blacklistWaypoint(breachedPos, level.getGameTime() + 3600L);
        // CRITICAL: Notify AutonomyEngine immediately so it blocks this heading and NEVER re-digs it!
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

    private void tickMineThroughStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        BlockPos minePos = step.mutatePos() != null ? step.mutatePos() : step.pos();
        if (!level.getBlockState(minePos).getCollisionShape(level, minePos).isEmpty()) {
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

    private void tickMineStairUpStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        BlockPos first = step.mutatePos();
        BlockPos second = step.secondaryMutatePos();
        BlockPos toMine = (first != null && !level.getBlockState(first).getCollisionShape(level, first).isEmpty())
            ? first
            : ((second != null && !level.getBlockState(second).getCollisionShape(level, second).isEmpty()) ? second : null);
        if (toMine != null) {
            if (Pathfinder.isHazard(level, toMine)) {
                blacklistWaypoint(step.pos(), level.getGameTime() + 400L);
                path = Collections.emptyList();
                return;
            }
            dispatch(arbiter, ChannelArbiter.Channel.MOVE, 64, 0, "stair_up_mine_hold", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
            });
            tickProgressiveMineBlock(bot, level, gaze, toMine, arbiter, "path_stair_up", true);
            return;
        }
        // Both 0.9m stair blocks clear -> jump cleanly onto step.pos() (also works when stepping out of water!)
        boolean shouldJump = (bot.onGround() || bot.isInWater())
            && (step.surfaceY() - bot.getY()) > MovementPhysics.MAX_AUTO_STEP;
        steerToward(bot, gaze, targetCenter, false, false, arbiter, "stair_up_step",
            shouldJump ? 70 : 62, shouldJump ? 1 : 0, shouldJump ? bot::jumpFromGround : null);
    }

    private void tickMineStairDownStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        BlockPos first = step.mutatePos();
        BlockPos second = step.secondaryMutatePos();
        BlockPos toMine = (first != null && !level.getBlockState(first).getCollisionShape(level, first).isEmpty())
            ? first
            : ((second != null && !level.getBlockState(second).getCollisionShape(level, second).isEmpty()) ? second : null);
        if (toMine != null) {
            if (Pathfinder.isHazard(level, toMine)) {
                blacklistWaypoint(step.pos(), level.getGameTime() + 400L);
                path = Collections.emptyList();
                return;
            }
            dispatch(arbiter, ChannelArbiter.Channel.MOVE, 64, 0, "stair_down_mine_hold", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
            });
            tickProgressiveMineBlock(bot, level, gaze, toMine, arbiter, "path_stair_down", true);
            return;
        }
        // Reactive floor verification after mining (zero X-Ray pre-peeking!)
        BlockPos floorPos = step.pos().below();
        if (Pathfinder.isHazard(level, floorPos)
            || level.getBlockState(floorPos).getCollisionShape(level, floorPos).isEmpty()) {
            blacklistWaypoint(step.pos(), level.getGameTime() + 400L);
            path = Collections.emptyList();
            return;
        }
        steerToward(bot, gaze, targetCenter, false, false, arbiter, "stair_down_step");
    }

    private void tickMineCeilingPillarStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        Pathfinder.PathStep step, ChannelArbiter arbiter
    ) {
        BlockPos ceilingPos = step.mutatePos();
        if (ceilingPos != null && !level.getBlockState(ceilingPos).getCollisionShape(level, ceilingPos).isEmpty()) {
            if (Pathfinder.isHazard(level, ceilingPos)) {
                blacklistWaypoint(step.pos(), level.getGameTime() + 400L);
                path = Collections.emptyList();
                return;
            }
            dispatch(arbiter, ChannelArbiter.Channel.MOVE, 66, 0, "ceil_pillar_hold", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
            });
            tickProgressiveMineBlock(bot, level, gaze, ceilingPos, arbiter, "path_ceil_pillar_mine", true);
            return;
        }
        BlockPos placePos = step.secondaryMutatePos() != null ? step.secondaryMutatePos() : step.pos().below();
        tickUnifiedPillarStep(bot, level, gaze, placePos, step.surfaceY(), step.preferredHotbarSlot(),
            arbiter, "nav_ceil_pillar", 84, null);
    }

    private void tickVerticalPillarStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze, Pathfinder.PathStep step, ChannelArbiter arbiter
    ) {
        BlockPos placePos = step.mutatePos() != null ? step.mutatePos() : step.pos();
        tickUnifiedPillarStep(bot, level, gaze, placePos, step.surfaceY(), step.preferredHotbarSlot(),
            arbiter, "nav_pillar", 84, null);
    }

    /**
     * Single Unified Pure-Input Pillar-Up Primitive shared by Pathfinder, MovementExecutor, and AgentController.
     * Strictly enforces horizontal centering, jump apex clearance, zero self-AABB overlap,
     * GazeController alignment, and vanilla useItemOn placement through ChannelArbiter.
     */
    public PillarStepOutcome tickUnifiedPillarStep(
        AgentPlayer bot, ServerLevel level, GazeController gaze,
        BlockPos placePos, double targetSurfaceY, int preferredSlot,
        ChannelArbiter arbiter, String reason, int priority, @Nullable Runnable onPlaced
    ) {
        double cx = placePos.getX() + 0.5;
        double cz = placePos.getZ() + 0.5;
        Vec3 columnCenter = new Vec3(cx, bot.getY(), cz);

        if (!pillaringMidair) {
            double offSq = sq(cx - bot.getX()) + sq(cz - bot.getZ());
            if (offSq > 0.055) {
                pillarAimWaitTicks = 0;
                steerToward(bot, gaze, columnCenter, false, true, arbiter, "pillar_center", priority - 2, 1, null);
                return PillarStepOutcome.IN_PROGRESS;
            }
            if (bot.onGround()) {
                Vec3 belowAim = new Vec3(cx, placePos.getY(), cz);
                dispatch(arbiter, ChannelArbiter.Channel.LOOK, priority, 2, "pillar_look",
                    () -> gaze.trackPoint(bot, belowAim, 1.48f, false));
                // Pitch down BEFORE jumping (prevents whiffing midair when transitioning from looking up at ceiling ore!)
                if (!GazeController.isLookAligned(bot, belowAim, 45.0f) && ++pillarAimWaitTicks < 8) {
                    dispatch(arbiter, ChannelArbiter.Channel.MOVE, priority - 2, 1, "pillar_aim_wait", () -> {
                        bot.zza = 0.0f;
                        bot.xxa = 0.0f;
                        bot.setSprinting(false);
                    });
                    return PillarStepOutcome.IN_PROGRESS;
                }
                pillarAimWaitTicks = 0;
                pillaringMidair = true;
                pillarTicks = 0;
                dispatch(arbiter, ChannelArbiter.Channel.MOVE, priority, 2, "pillar_jump", () -> {
                    projectWorldMoveToInputs(bot, columnCenter.subtract(bot.position()), false, false);
                    bot.jumpFromGround();
                });
            }
            return PillarStepOutcome.IN_PROGRESS;
        }

        pillarTicks++;
        Vec3 belowAim = new Vec3(cx, placePos.getY(), cz);
        dispatch(arbiter, ChannelArbiter.Channel.LOOK, priority, 2, "pillar_look",
            () -> gaze.trackPoint(bot, belowAim, 1.48f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MOVE, priority - 2, 1, "pillar_balance",
            () -> projectWorldMoveToInputs(bot, columnCenter.subtract(bot.position()), false, false));

        if (bot.getY() >= targetSurfaceY + 0.02
            && !bot.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(placePos))) {
            int resolvedSlot = preferredSlot >= 0 ? preferredSlot : LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory());
            if (resolvedSlot < 0) {
                pillaringMidair = false;
                return PillarStepOutcome.FAILED;
            }
            final int chosenSlot = resolvedSlot;
            dispatch(arbiter, ChannelArbiter.Channel.MAINHAND, priority, 2, "pillar_place", true, () -> {
                BlockPos support = placePos.below();
                Vec3 hitVec = new Vec3(cx, support.getY() + 1.0, cz);
                if (!GazeController.isLookAligned(bot, hitVec, 32.0f)) {
                    return;
                }
                boolean emergency = bot.getController().isInTightMeleeCrisis();
                int hotSlot = TechTreePlanner.resolveOrExpandScaffoldSlot(level, bot, chosenSlot, emergency);
                if (hotSlot >= 9) {
                    hotSlot = HomesteadManager.promoteToHotbar(bot.getInventory(), hotSlot);
                }
                if (hotSlot < 0 || hotSlot >= 9) {
                    pillaringMidair = false;
                    return;
                }
                bot.getInventory().selected = hotSlot;
                BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, support, false);
                var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                if (!res.consumesAction()) {
                    BlockHitResult directHit = new BlockHitResult(Vec3.atCenterOf(placePos), Direction.UP, placePos, false);
                    res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, directHit);
                }
                bot.swing(InteractionHand.MAIN_HAND, true);
                BlockState after = level.getBlockState(placePos);
                if (res.consumesAction() && !after.isAir()) {
                    EphemeralBlockTracker.recordPlacedBlock(level, placePos, after, reason);
                    bot.getController().getWorldView().onObservedBlockMutated(level, placePos);
                    if (onPlaced != null) onPlaced.run();
                }
                pillaringMidair = false;
            });
            return PillarStepOutcome.IN_PROGRESS;
        }

        if (pillarTicks > 15 || (bot.onGround() && pillarTicks > 2)) {
            pillaringMidair = false;
            return PillarStepOutcome.FAILED;
        }
        return PillarStepOutcome.IN_PROGRESS;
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
                        boolean emergency = bot.getController().isInTightMeleeCrisis();
                        blockSlot = TechTreePlanner.resolveOrExpandScaffoldSlot(level, bot, blockSlot, emergency);
                        if (blockSlot >= 9 && !emergency) {
                            blockSlot = HomesteadManager.promoteToHotbar(bot.getInventory(), blockSlot);
                        }
                        if (blockSlot >= 0 && blockSlot < 9) {
                            bot.getInventory().selected = blockSlot;
                            BlockHitResult hit = new BlockHitResult(hitPos, dir.getOpposite(), anchor, false);
                            bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                            bot.swing(InteractionHand.MAIN_HAND, true);
                            BlockState placed = level.getBlockState(supportPos);
                            if (!placed.isAir()) {
                                EphemeralBlockTracker.recordPlacedBlock(level, supportPos, placed, "nav_bridge");
                                bot.getController().getWorldView().onObservedBlockMutated(level, supportPos);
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

    /**
     * Vanilla ladder descent physics: holding Shift on a ladder clamps vy = 0 (LivingEntity.handleOnClimbable).
     * Only sneak when intentionally holding stationary mid-ladder (|dy| <= 0.08); release BOTH jump and shift
     * when descending so she slides smoothly down at vanilla -0.15 blocks/tick!
     */
    static boolean shouldSneakOnLadder(double botY, double targetY) {
        return Math.abs(targetY - botY) <= 0.08;
    }

    private void tickClimbStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step, Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        boolean climbUp = targetCenter.y > bot.getY() + 0.08;
        boolean holdStationary = shouldSneakOnLadder(bot.getY(), targetCenter.y);
        steerToward(
            bot, gaze, targetCenter, false, holdStationary, arbiter, "climb",
            climbUp ? 70 : 60, climbUp ? 1 : 0,
            climbUp ? () -> bot.setJumping(true) : () -> bot.setJumping(false)
        );
    }

    /** Samples local vanilla water drift velocity at the bot's feet/submerged column (zero X-Ray). */
    private static Vec3 sampleBotFluidDrift(ServerLevel level, AgentPlayer bot, int depthStrider) {
        BlockPos bp = bot.blockPosition();
        Vec3 drift = AquaticPhysics.sampleObservedFluidDrift(level, null, bp, depthStrider);
        if (drift.lengthSqr() < 1e-8) {
            drift = AquaticPhysics.sampleObservedFluidDrift(level, null, bp.below(), depthStrider);
        }
        return drift;
    }

    /**
     * Conflict-free surface swimming with Zermelo crab-angle flow compensation, upstream sprint-swim
     * auto-engagement, and shallow-stream anti-bounce grounding.
     */
    private void tickSwimSurfaceStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step,
        Vec3 targetCenter, boolean sprint, ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();
        Vec3 delta = targetCenter.subtract(bot.position());
        AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
        Vec3 drift = sampleBotFluidDrift(level, bot, aquaProfile.depthStrider());
        double waterHeight = bot.getFluidHeight(FluidTags.WATER);
        boolean autoUpstreamSprint = AquaticPhysics.shouldAutoSprintUpstream(
            waterHeight, delta, drift, bot.getFoodData().getFoodLevel()
        );
        boolean effectiveSprint = sprint || autoUpstreamSprint;
        double swimSpeed = aquaProfile.horizontalSwimBlocksPerTick(effectiveSprint);
        Vec3 crabDir = AquaticPhysics.computeZermeloHeading(delta, drift, swimSpeed);

        Vec3 lookPoint = drift.lengthSqr() > 1e-6 && crabDir.horizontalDistanceSqr() > 0.01
            ? new Vec3(bot.getX() + crabDir.x * 2.5, step.surfaceY() + 0.70, bot.getZ() + crabDir.z * 2.5)
            : new Vec3(targetCenter.x, step.surfaceY() + 0.70, targetCenter.z);
        int lookPrio = effectiveSprint ? 68 : 58;
        dispatch(arbiter, ChannelArbiter.Channel.LOOK, lookPrio, 0, "swim_surface",
            () -> gaze.trackPoint(bot, lookPoint, 0.95f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MOVE, 60, 0, "swim_surface", () -> {
            projectWorldMoveToInputs(bot, crabDir, effectiveSprint, false);
            boolean stepHigher = step.surfaceY() > bot.getY() + 0.25;
            boolean keepAfloat = AquaticPhysics.shouldKeepAfloatInSurfaceWater(
                bot.isEyeInFluid(FluidTags.WATER), waterHeight, bot.horizontalCollision, stepHigher
            );
            bot.setJumping(keepAfloat);
        });
    }

    /**
     * True 3D volumetric underwater locomotion (SWIM_3D) with Zermelo horizontal flow compensation:
     * - Ascend: jump key + slight upward pitch
     * - Descend: release jump + pitch-guided sprint-swim (Pose.SWIMMING) + shift sink when steep
     * - Cruise: gentle velocity-damped buoyancy hold + automatic upstream sprint against currents
     */
    private void tickSwim3DStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step,
        Vec3 targetCenter, boolean sprint, ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();
        Vec3 delta = targetCenter.subtract(bot.position());
        double dy = delta.y;
        double hDistSq = sq(delta.x) + sq(delta.z);
        AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
        Vec3 drift = sampleBotFluidDrift(level, bot, aquaProfile.depthStrider());
        boolean wantDive = dy < -0.18;
        boolean wantAscend = dy > 0.18;
        boolean steepDive = wantDive && hDistSq < 0.9;
        boolean autoUpstreamSprint = !steepDive && AquaticPhysics.shouldAutoSprintUpstream(
            bot.getFluidHeight(FluidTags.WATER), delta, drift, bot.getFoodData().getFoodLevel()
        );
        boolean allowSprintSwim = !steepDive && hDistSq > 0.25 && (sprint || wantDive || autoUpstreamSprint);
        double swimSpeed = aquaProfile.horizontalSwimBlocksPerTick(allowSprintSwim);
        Vec3 crabDir = hDistSq > 0.04 ? AquaticPhysics.computeZermeloHeading(delta, drift, swimSpeed) : delta;

        double lookYOffset = dy < -0.25 ? 0.15 : (dy > 0.25 ? 0.85 : 0.55);
        Vec3 lookPoint = drift.lengthSqr() > 1e-6 && crabDir.horizontalDistanceSqr() > 0.01
            ? new Vec3(bot.getX() + crabDir.x * 2.5, targetCenter.y + lookYOffset, bot.getZ() + crabDir.z * 2.5)
            : new Vec3(targetCenter.x, targetCenter.y + lookYOffset, targetCenter.z);

        dispatch(arbiter, ChannelArbiter.Channel.LOOK, 64, 0, "swim_3d",
            () -> gaze.trackPoint(bot, lookPoint, 1.05f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MOVE, 62, 0, "swim_3d", () -> {
            projectWorldMoveToInputs(bot, crabDir, allowSprintSwim, steepDive);
            if (wantAscend) {
                bot.setShiftKeyDown(false);
                bot.setJumping(true);
            } else if (wantDive) {
                bot.setJumping(false);
                // Triggers vanilla AgentPlayer.aiStep() -> goDownInWater() (-0.04/tick) on vertical dives!
                bot.setShiftKeyDown(steepDive);
            } else {
                bot.setShiftKeyDown(false);
                boolean holdFloat = bot.getDeltaMovement().y < -0.025 || dy > 0.04;
                bot.setJumping(holdFloat);
            }
        });
    }

    /** Forward-splice helper: avoids backward half-step stutter when a repath starts right under the bot's feet. */
    static int computeForwardSpliceIndex(List<Pathfinder.PathStep> newPath, Vec3 botPos) {
        if (newPath == null || newPath.size() < 2) return 0;
        Pathfinder.PathStep s0 = newPath.get(0);
        double dx0 = (s0.pos().getX() + 0.5) - botPos.x;
        double dz0 = (s0.pos().getZ() + 0.5) - botPos.z;
        double dy0 = Math.abs(s0.surfaceY() - botPos.y);
        if (dx0 * dx0 + dz0 * dz0 <= 0.72 && dy0 <= 0.65) {
            return 1;
        }
        return 0;
    }

    /**
     * Exact parameter-free local-minimum predicate: true iff Layer-1 A* did NOT reach its goal AND its best
     * partial path gained < 1.0 block of Euclidean progress toward {@code dest}.
     */
    static boolean isLocalMinimumPartial(boolean reachedGoal, double startDist, double pathEndDist) {
        return !reachedGoal && (startDist - pathEndDist) < 1.0;
    }

    /**
     * Layer-2 Subterranean Topological Portal Selector (zero X-Ray):
     * 1) Global CaveTopologyGraph Dijkstra route to nearest remembered sky-access node;
     * 2) LocalVoxelGrid upward Optical Frontier (unexplored staircase/tunnel heading higher);
     * 3) LocalVoxelGrid highest already-observed climb/sky cell (handles illuminated staircases where unk == 0);
     * 4) LocalVoxelGrid any unexplored horizontal cave frontier (handles same-Y horizontal dead-end caves!).
     */
    @Nullable
    private BlockPos selectSubterraneanPortalWaypoint(ServerLevel level, AgentPlayer bot, boolean allowExcavateFallback) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos origin = bot.blockPosition();
        long nowMs = System.currentTimeMillis();
        long nowTick = level.getGameTime();

        List<BlockPos> skyRoute = wv.getTopologyGraph().findRouteToNearestSkyAccess(origin, nowMs);
        for (BlockPos step : skyRoute) {
            if (!isWaypointBlacklisted(step, nowTick) && step.distSqr(origin) >= 2.25) {
                return step.immutable();
            }
        }

        List<BlockPos> localFrontiers = wv.getVoxelGrid().extractStandableOpticalFrontiers(origin, 12, 4, true);
        for (BlockPos lf : localFrontiers) {
            if (lf.getY() > origin.getY() && !isWaypointBlacklisted(lf, nowTick)) {
                return lf.immutable();
            }
        }

        BlockPos climbCell = wv.getVoxelGrid().findHighestObservedClimbCell(
            level, origin, 12, p -> isWaypointBlacklisted(p, nowTick)
        );
        if (climbCell != null) {
            return climbCell.immutable();
        }

        for (BlockPos lf : localFrontiers) {
            if (!isWaypointBlacklisted(lf, nowTick) && lf.distSqr(origin) >= 2.25) {
                return lf.immutable();
            }
        }

        List<BlockPos> topoFrontiers = wv.getTopologyGraph().findRouteToBestFrontier(origin, nowMs, true);
        for (BlockPos tf : topoFrontiers) {
            if (!isWaypointBlacklisted(tf, nowTick) && tf.distSqr(origin) >= 2.25) {
                return tf.immutable();
            }
        }

        // Physical sealed-pit fallback: if truly NO open exit/staircase exists anywhere AND mining is permitted
        // in low-anthropic wilderness, emit a local skyward subgoal (origin.above(6)) so Pathfinder Tier-1
        // MINE_STAIR_UP / MINE_CEILING_PILLAR can dig out (automatically gated by real tool mineTicks!).
        if (allowExcavateFallback
            && CompatBridge.canEditClaim(bot, origin)
            && wv.sampleAnthropicPotential(level, origin) < 0.42) {
            BlockPos skyward = origin.above(6);
            if (!isWaypointBlacklisted(skyward, nowTick)) {
                return skyward.immutable();
            }
        }
        return null;
    }

    @Nullable
    private BlockPos pickMacroDetourWaypoint(ServerLevel level, AgentPlayer bot, BlockPos dest, int sideSign) {
        Vec3 toDest = Vec3.atCenterOf(dest).subtract(bot.position());
        double hLen = Math.hypot(toDest.x, toDest.z);
        if (hLen < 4.0) return null;
        double baseAng = Math.atan2(toDest.z, toDest.x);
        double[] offsets = { sideSign * 1.15, sideSign * 0.80, -sideSign * 1.15, -sideSign * 0.80 };
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        for (double off : offsets) {
            double ang = baseAng + off;
            for (double dist : new double[]{ 20.0, 14.0 }) {
                int tx = origin.getX() + (int) Math.round(Math.cos(ang) * dist);
                int tz = origin.getZ() + (int) Math.round(Math.sin(ang) * dist);
                BlockPos probeCol = new BlockPos(tx, origin.getY(), tz);
                if (!level.hasChunkAt(probeCol)) continue;
                // Zero-X-Ray guard: only pick macro-detour waypoints in known or open-sky columns!
                if (!wv.isKnownOrOpenSky(level, tx, origin.getY(), tz)) continue;
                double sy = Pathfinder.findBestSurfaceInColumn(level, wv, tx, tz, origin.getY() - 8, origin.getY() + 10, origin.getY(), bot);
                if (Double.isNaN(sy)) continue;
                BlockPos cand = new BlockPos(tx, (int) Math.floor(sy + 0.01), tz);
                if (!wv.isKnownOrOpenSky(level, cand.getX(), cand.getY(), cand.getZ())) continue;
                if (Pathfinder.isHazard(level, cand) || !CompatBridge.canStayInClaim(bot, cand)) continue;
                return cand.immutable();
            }
        }
        return null;
    }

    /**
     * Explicit water-to-dry-bank exit with Zermelo flow compensation and bank-edge jump gating:
     * drives smoothly into the shore tile (sprinting upstream if fighting flow), holding jump ONLY once
     * near the bank edge / submerged so she doesn't prematurely hop mid-stream and get flushed backward.
     */
    private void tickSwimExitStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step,
        Vec3 targetCenter, ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();
        Vec3 delta = targetCenter.subtract(bot.position());
        double hDistSq = sq(delta.x) + sq(delta.z);
        AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
        Vec3 drift = sampleBotFluidDrift(level, bot, aquaProfile.depthStrider());
        double waterHeight = bot.getFluidHeight(FluidTags.WATER);
        boolean upstreamSprint = hDistSq > 0.49 && !bot.horizontalCollision
            && AquaticPhysics.shouldAutoSprintUpstream(waterHeight, delta, drift, bot.getFoodData().getFoodLevel());
        double swimSpeed = aquaProfile.horizontalSwimBlocksPerTick(upstreamSprint);
        Vec3 crabDir = AquaticPhysics.computeZermeloHeading(delta, drift, swimSpeed);

        Vec3 lookPoint = drift.lengthSqr() > 1e-6 && crabDir.horizontalDistanceSqr() > 0.01
            ? new Vec3(bot.getX() + crabDir.x * 2.5, targetCenter.y + 0.75, bot.getZ() + crabDir.z * 2.5)
            : new Vec3(targetCenter.x, targetCenter.y + 0.75, targetCenter.z);
        dispatch(arbiter, ChannelArbiter.Channel.LOOK, 66, 1, "swim_exit",
            () -> gaze.trackPoint(bot, lookPoint, 1.05f, false));
        dispatch(arbiter, ChannelArbiter.Channel.MOVE, 66, 1, "swim_exit", () -> {
            projectWorldMoveToInputs(bot, crabDir, upstreamSprint, false);
            bot.setShiftKeyDown(false);
            boolean nearBankEdge = hDistSq <= 1.25 || bot.horizontalCollision;
            boolean needsHop = (nearBankEdge && (bot.isInWater() || targetCenter.y > bot.getY() + 0.15))
                || bot.isEyeInFluid(FluidTags.WATER)
                || waterHeight > 0.55;
            bot.setJumping(needsHop);
        });
    }

    private void tickStandardStep(
        AgentPlayer bot, GazeController gaze, Pathfinder.PathStep step,
        Vec3 targetCenter, boolean sprint, boolean onTransientNow, ChannelArbiter arbiter
    ) {
        int jb = MovementPhysics.getJumpBoostLevel(bot);
        BlockPos under = BlockPos.containing(bot.getX(), bot.getY() - 0.08, bot.getZ());
        float jf = bot.serverLevel().getBlockState(under).getBlock().getJumpFactor();
        double apex = MovementPhysics.jumpApexHeight(jb, jf);

        double reqHeadTop = Pathfinder.requiredJumpHeadClearanceY(
            bot.getY(), step.surfaceY(), apex, MovementPhysics.entityHeight()
        );
        boolean shouldJump = !onTransientNow
            && (step.type() == Pathfinder.StepType.JUMP_STEP || (step.surfaceY() - bot.getY()) > MovementPhysics.MAX_AUTO_STEP)
            && bot.onGround()
            && Pathfinder.hasSweptClearance(bot.serverLevel(), bot.getController().getWorldView(),
                bot.getX(), bot.getY() + 0.02, reqHeadTop,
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
        bot.setSprinting(sprint && !sneak && !bot.isUsingItem() && forwardInput > 0.55f);
    }

    private void dispatch(
        ChannelArbiter arbiter, ChannelArbiter.Channel channel, int priority, int lockTicks,
        String owner, Runnable action
    ) {
        arbiter.submit(channel, priority, lockTicks, owner, action);
    }

    private void dispatch(
        ChannelArbiter arbiter, ChannelArbiter.Channel channel, int priority, int lockTicks,
        String owner, boolean claimsUseItem, Runnable action
    ) {
        arbiter.submit(channel, priority, lockTicks, owner, claimsUseItem, action);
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
