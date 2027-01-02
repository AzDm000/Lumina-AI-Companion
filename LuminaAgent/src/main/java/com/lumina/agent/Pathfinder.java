package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * LuminaAgent v2.0 Generalized Pathfinder:
 * 1. Time-Sliced Incremental Search (<= 2.0ms or 180 nodes/tick) -> eliminates chat/goto server MSPT lag spikes!
 * 2. Two-Phase Conservative Escalation:
 *    - Tier 0 (Pure Locomotion): walk, sprint, jump, parkour, doors, sneak-magma, transient-dripleaf. Zero block edits!
 *    - Tier 1 (Escalated World-Mutation): invoked ONLY when Tier 0 cannot reach goal; charges high mode-switch tax,
 *      forbids 3D diagonal TAS air-staircases, uses Expected Irreversible Material Cost + exponential AnthropicField
 *      penalty exp(4.6 * Phi), and supports grounded vertical pillaring (emergent adjacent-column follow pillaring!).
 * 3. SubjectiveWorldView Integration: reads believed block states + Frontier-Horizon fog-of-war gating (no maze/cave X-ray!).
 * 4. Swept-Volume Union AABB + Clearance-Verified Surface Cache: eliminates dense half-slab head-bonk & buried-floor bugs!
 * 5. Polymorphic SurfaceContract: enforces transient single-pass transit (Big Dripleaf: sprint-only, no dwell, no re-visit).
 */
public final class Pathfinder {

    public enum StepType {
        WALK,
        SNEAK_WALK,       // Safe sneak across Magma Block or acoustic suspicion corner
        TRANSIT_SPRINT,   // Mandatory non-stop sprint across transient surface (Big Dripleaf / Frosted Ice)
        DIAGONAL,
        JUMP_STEP,
        SPRINT_JUMP,      // 1..3 block parkour jump
        CLIMB,
        SWIM,
        SWIM_SURFACE,        // High-speed water-air interface swimming (zero oxygen drain, resets breath)
        SWIM_3D,             // 3D volumetric underwater diving/ascending with oxygen budget accounting
        SWIM_EXIT,           // Explicit water-to-dry-bank climb/hop transition
        SAFE_DROP_FALL,
        WATER_DROP,
        MLG_WATER,
        MLG_BOAT,
        MLG_ITEM,
        VEHICLE_DROP,
        PLACE_BRIDGE,        // Conservative horizontal sneak-bridge
        VERTICAL_PILLAR,     // Grounded vertical jump-place (supports slab-on-slab leveling -> full block)
        MINE_THROUGH,        // 0.9m-adapted 1x1 horizontal progressive block mining through low-anthropic obstacle
        MINE_STAIR_UP,       // 0.9m-adapted 2-block upward staircase mining + jump-step
        MINE_STAIR_DOWN,     // 0.9m-adapted 2-block downward staircase mining + step-down
        MINE_CEILING_PILLAR, // 0.9m-adapted break directly-visible ceiling + jump-place pillar
        OPEN_DOOR
    }

    public record PathStep(
        BlockPos pos,
        double surfaceY,
        StepType type,
        int gapBlocks,
        boolean needsRunup,
        FallMitigation.Strategy fallStrategy,
        @Nullable BlockPos mutatePos,
        @Nullable BlockPos secondaryMutatePos,
        int preferredHotbarSlot
    ) {
        public PathStep(BlockPos pos, StepType type) {
            this(pos, pos.getY(), type, 0, false, FallMitigation.Strategy.NONE, null, null, -1);
        }

        public PathStep(BlockPos pos, double surfaceY, StepType type) {
            this(pos, surfaceY, type, 0, false, FallMitigation.Strategy.NONE, null, null, -1);
        }

        public PathStep(BlockPos pos, double surfaceY, StepType type, int gapBlocks, boolean needsRunup, FallMitigation.Strategy fallStrategy) {
            this(pos, surfaceY, type, gapBlocks, needsRunup, fallStrategy, null, null, -1);
        }

        public PathStep(
            BlockPos pos, double surfaceY, StepType type, int gapBlocks, boolean needsRunup,
            FallMitigation.Strategy fallStrategy, @Nullable BlockPos mutatePos, int preferredHotbarSlot
        ) {
            this(pos, surfaceY, type, gapBlocks, needsRunup, fallStrategy, mutatePos, null, preferredHotbarSlot);
        }
    }

    public record Capabilities(
        boolean canBridge,
        boolean canPillar,
        boolean canMineObstacle,
        boolean canWaterMlg,
        boolean canBoatMlg,
        boolean allowParkour,
        boolean allowFly,
        int jumpBoostLevel,
        double maxAcceptableFallDamage,
        double returnProbability,
        @Nullable AgentPlayer botRef,
        @Nullable SubjectiveWorldView worldView
    ) {
        public Capabilities(boolean canBridge, boolean canWaterMlg, boolean canBoatMlg, boolean allowParkour, boolean allowFly) {
            this(canBridge, false, false, canWaterMlg, canBoatMlg, allowParkour, allowFly, 0, 2.0, 0.85, null, null);
        }

        public Capabilities(
            boolean allowFly,
            boolean allowHelperBlocks,
            boolean hasSolidBlocks,
            boolean hasWaterBucket,
            boolean hasBoat,
            float currentHp,
            float acceptableHpAfterFall,
            boolean hasLineOfSight
        ) {
            this(hasSolidBlocks && allowHelperBlocks, hasSolidBlocks && allowHelperBlocks, false,
                hasWaterBucket, hasBoat, true, allowFly, 0, Math.max(0.0, acceptableHpAfterFall), 0.85, null, null);
        }

        public static Capabilities fromBot(AgentPlayer bot, boolean allowMutation, boolean allowParkour) {
            return fromBot(bot, allowMutation, allowMutation, allowParkour, 0.88);
        }

        public static Capabilities fromBot(
            AgentPlayer bot, boolean allowPlace, boolean allowMine, boolean allowParkour, double returnProb
        ) {
            boolean hasWater = FallMitigation.findHotbarItem(bot.getInventory(), Items.WATER_BUCKET) >= 0
                && !bot.serverLevel().dimensionType().ultraWarm();
            boolean hasBoat = FallMitigation.findHotbarBoat(bot.getInventory()) >= 0;
            int jb = MovementPhysics.getJumpBoostLevel(bot);
            double maxDmg = Math.min(3.0, Math.max(0.0, bot.getHealth() - 10.0) * 0.25);
            SubjectiveWorldView wv = bot.getController().getWorldView();
            return new Capabilities(
                allowPlace, allowPlace, allowMine,
                hasWater, hasBoat, allowParkour, false, jb, maxDmg, returnProb, bot, wv
            );
        }

        /** Pure locomotion projection used for Tier 0 before considering any block placement/breaking. */
        public Capabilities asPureLocomotion() {
            return new Capabilities(
                false, false, false,
                canWaterMlg, canBoatMlg, allowParkour, allowFly,
                jumpBoostLevel, maxAcceptableFallDamage, returnProbability, botRef, worldView
            );
        }
    }

    public static final double ENTITY_WIDTH = 0.60;
    public static final double ENTITY_HEIGHT = 0.90;
    public static final double MAX_AUTO_STEP = MovementPhysics.MAX_AUTO_STEP;
    public static final double MAX_JUMP_HEIGHT = 1.22;

    private static final int TIER0_MAX_NODES = 360;
    private static final int TIER0_VERTICAL_BURIED_MAX_NODES = 120;
    private static final int TIER1_MAX_NODES = 220;
    private static final int MAX_DROP_SCAN = 32;
    private static final double MIN_STEP_CLEARANCE = 0.02;
    private static final double MIN_SUPPORT_SPAN = 0.35;

    private static final int[][] CARDINAL_DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONAL_DIRS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private record NodeKey(int x, int z, int qY) {}

    private static final class Node implements Comparable<Node> {
        final NodeKey key;
        final double surfaceY;
        final StepType stepType;
        final int gapBlocks;
        final boolean needsRunup;
        final FallMitigation.Strategy fallStrategy;
        final @Nullable BlockPos mutatePos;
        final @Nullable BlockPos secondaryMutatePos;
        final int preferredSlot;
        final boolean onTransient;
        final boolean usedMutation;
        final int remainingAirTicks;
        final int virtualBlocksUsed;
        final Node parent;
        final double g;
        final double f;

        Node(
            NodeKey key, double surfaceY, StepType stepType, int gapBlocks, boolean needsRunup,
            FallMitigation.Strategy fallStrategy, @Nullable BlockPos mutatePos,
            @Nullable BlockPos secondaryMutatePos, int preferredSlot,
            boolean onTransient, boolean usedMutation, int remainingAirTicks, int virtualBlocksUsed,
            Node parent, double g, double f
        ) {
            this.key = key;
            this.surfaceY = surfaceY;
            this.stepType = stepType;
            this.gapBlocks = gapBlocks;
            this.needsRunup = needsRunup;
            this.fallStrategy = fallStrategy;
            this.mutatePos = mutatePos;
            this.secondaryMutatePos = secondaryMutatePos;
            this.preferredSlot = preferredSlot;
            this.onTransient = onTransient;
            this.usedMutation = usedMutation;
            this.remainingAirTicks = remainingAirTicks;
            this.virtualBlocksUsed = virtualBlocksUsed;
            this.parent = parent;
            this.g = g;
            this.f = f;
        }

        @Override
        public int compareTo(Node o) {
            return Double.compare(this.f, o.f);
        }
    }

    /**
     * Time-sliced Two-Phase Incremental A* session:
     * Runs Tier 0 (Pure Locomotion) first; if Tier 0 cannot connect to the goal (or a visible Frontier Portal),
     * escalates seamlessly to Tier 1 (Conservative World-Mutation) across subsequent ticks within a strict
     * <= 2.0ms / 180-node per-tick budget.
     */
    public static final class IncrementalSearch {
        private final ServerLevel level;
        private final double startX, startY, startZ;
        private final NavigationGoal navGoal;
        private final BlockPos goal;
        private final Capabilities fullCaps;
        private final Set<BlockPos> avoided;
        private final AquaticPhysics.AquaticProfile aquaticProfile;

        private boolean inTier1 = false;
        private boolean finished = false;
        private boolean goalReached = false;
        private List<PathStep> result = Collections.emptyList();

        private Capabilities activeCaps;
        private int nodeLimit;
        private int expanded = 0;
        private double goalSurf;
        private record CachedColumn(int minY, int maxY, double[] surfaces) {}

        private final Map<Long, CachedColumn> columnCache = new HashMap<>(256);
        private final PriorityQueue<Node> open = new PriorityQueue<>();
        private final Map<NodeKey, Double> bestG = new HashMap<>(512);
        private final Set<NodeKey> closed = new HashSet<>(512);
        private Node startNode;
        private double startGoalDistSq;
        private Node bestClosest;
        private double bestClosestScore;
        private Node bestFrontier;
        private double bestFrontierF = Double.POSITIVE_INFINITY;
        private List<PathStep> tier0BestPartial = Collections.emptyList();
        private double tier0BestDistSq = Double.POSITIVE_INFINITY;
        private double tier0BestY = Double.NaN;

        public IncrementalSearch(
            ServerLevel level, double startX, double startY, double startZ,
            BlockPos goal, double closeEnough, Capabilities caps, Set<BlockPos> avoided
        ) {
            this(level, startX, startY, startZ, NavigationGoal.fromLegacy(goal, closeEnough), caps, avoided);
        }

        public IncrementalSearch(
            ServerLevel level, double startX, double startY, double startZ,
            NavigationGoal navGoal, Capabilities caps, Set<BlockPos> avoided
        ) {
            this.level = level;
            this.startX = startX;
            this.startY = startY;
            this.startZ = startZ;
            this.navGoal = navGoal;
            this.goal = navGoal.anchorPos();
            this.fullCaps = caps;
            this.avoided = avoided != null ? avoided : Collections.emptySet();
            this.aquaticProfile = AquaticPhysics.AquaticProfile.fromBot(caps.botRef());
            initPhase(false);
        }

        private void initPhase(boolean tier1) {
            this.inTier1 = tier1;
            this.activeCaps = tier1 ? fullCaps : fullCaps.asPureLocomotion();
            this.expanded = 0;
            this.open.clear();
            this.bestG.clear();
            this.closed.clear();
            this.bestFrontier = null;
            this.bestFrontierF = Double.POSITIVE_INFINITY;

            int sx = (int) Math.floor(startX);
            int sz = (int) Math.floor(startZ);
            double w = MovementPhysics.entityWidth();
            double h = MovementPhysics.entityHeight();

            double startSurf = findBestSurfaceCached(level, activeCaps.worldView(), columnCache,
                sx, sz, startY - 1.5, startY + 1.0, startY, w, h, activeCaps.botRef());
            if (Double.isNaN(startSurf)) startSurf = startY;

            double queriedGoalSurf = (navGoal instanceof NavigationGoal.InteractTarget)
                ? Double.NaN
                : findBestSurfaceCached(level, activeCaps.worldView(), columnCache,
                    goal.getX(), goal.getZ(), goal.getY() - 2.0, goal.getY() + 2.0, goal.getY(), w, h, activeCaps.botRef());
            this.goalSurf = resolveGoalSurfaceY(navGoal, queriedGoalSurf);

            NodeKey startKey = new NodeKey(sx, sz, quantizeY(startSurf));
            double startH = heuristic(sx, startSurf, sz, goal.getX(), goalSurf, goal.getZ());
            this.startNode = new Node(startKey, startSurf, StepType.WALK, 0, false,
                FallMitigation.Strategy.NONE, null, null, -1, false, false,
                aquaticProfile.remainingBreathTicks(), 0, null, 0.0, startH);
            this.open.add(startNode);
            this.bestG.put(startKey, 0.0);
            this.bestClosest = startNode;
            this.startGoalDistSq = distSq(sx, startSurf, sz, goal.getX(), goalSurf, goal.getZ());
            this.bestClosestScore = this.startGoalDistSq;
            this.nodeLimit = tier1
                ? TIER1_MAX_NODES
                : selectTier0NodeBudget(
                    fullCaps.canMineObstacle() || fullCaps.canPillar(),
                    startSurf, this.goalSurf, this.startGoalDistSq
                );
        }

        public boolean isFinished() {
            return finished;
        }

        /** True iff A* actually reached a node satisfying {@link NavigationGoal}, false on partial/frontier fallback. */
        public boolean didReachGoal() {
            return goalReached;
        }

        public List<PathStep> getResult() {
            return result;
        }

        public BlockPos getGoal() {
            return goal;
        }

        public NavigationGoal getNavigationGoal() {
            return navGoal;
        }

        /** Advances A* within strict frame budget (default 2.0ms & 180 nodes) so server MSPT never spikes! */
        public boolean step(double budgetMs, int maxNodesThisTick) {
            if (finished) return true;
            long deadlineNs = System.nanoTime() + (long) (budgetMs * 1_000_000.0);
            double w = MovementPhysics.entityWidth();
            double h = MovementPhysics.entityHeight();
            int nodesThisCall = 0;

            while (!open.isEmpty() && expanded < nodeLimit && nodesThisCall < maxNodesThisTick) {
                if (nodesThisCall >= 1 && System.nanoTime() >= deadlineNs) {
                    return false; // Per-node deadline guard prevents 7-12ms ARM spikes on heavy Tier-1 cave nodes!
                }
                Node cur = open.poll();
                if (!closed.add(cur.key)) continue;
                expanded++;
                nodesThisCall++;

                double dSq = distSq(cur.key.x(), cur.surfaceY, cur.key.z(), goal.getX(), goalSurf, goal.getZ());
                SubjectiveWorldView wv = activeCaps.worldView();
                // Never halt on a transient surface (Big Dripleaf) or in a non-breathable submerged dead-end
                // underneath an overwater overhang when the goal itself is not underwater!
                if (!cur.onTransient) {
                    if (navGoal.isSatisfiedAtNode(level, cur.key.x(), cur.surfaceY, cur.key.z())) {
                        List<PathStep> built = reconstruct(cur);
                        // Sub-block alignment guard: if startNode's tile center satisfies navGoal while the bot's
                        // exact sub-block coordinates do not yet, emit a 1-step tile-center walk so there is ZERO deadzone!
                        if (built.isEmpty() && !navGoal.isSatisfied(level, startX, startY, startZ)) {
                            BlockPos cellPos = new BlockPos(cur.key.x(), (int) Math.floor(cur.surfaceY + 0.05), cur.key.z());
                            built = List.of(new PathStep(cellPos, cur.surfaceY, StepType.WALK));
                        }
                        result = built;
                        goalReached = true;
                        finished = true;
                        return true;
                    }
                    BlockPos curFeet = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY + 0.05, cur.key.z() + 0.5);
                    boolean goalInWater = isWater(level, wv, goal);
                    boolean unsafeSubmergedHalt = !goalInWater
                        && isWater(level, wv, curFeet)
                        && !isWaterBreathPoint(level, wv, curFeet);
                    if (!unsafeSubmergedHalt && dSq < bestClosestScore) {
                        bestClosestScore = dSq;
                        bestClosest = cur;
                    }
                }

                // Frontier-Horizon Fog-of-War check: do not expand blind cave/indoor rooms behind unseen walls!
                // For vertical buried goals (e.g. downward staircase / upward escape), only record frontier candidates
                // that genuinely converge vertically so horizontal surface shadows never hijack Tier-1 MINE_STAIR_DOWN!
                if (wv != null && cur != startNode
                    && !wv.isKnownOrOpenSky(level, cur.key.x(), (int) Math.floor(cur.surfaceY), cur.key.z())) {
                    boolean verticalGoalHere = fullCaps.canMineObstacle()
                        && Math.abs(goalSurf - startNode.surfaceY) >= 2.0;
                    boolean frontierVerticalOk = !verticalGoalHere
                        || verticalFrontierConverged(startNode.surfaceY, goalSurf, cur.surfaceY);
                    if (!cur.onTransient && frontierVerticalOk && cur.f < bestFrontierF) {
                        bestFrontierF = cur.f;
                        bestFrontier = cur;
                    }
                    continue;
                }

                // Read polymorphic surface contract at current foothold
                BlockPos curSupportPos = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY - 0.08, cur.key.z() + 0.5);
                BlockState curSupportState = getState(level, wv, curSupportPos);
                MovementPhysics.SurfaceContract curContract = MovementPhysics.profileSupportSurface(
                    level, curSupportPos, curSupportState, activeCaps.botRef()
                );
                double maxJumpUp = MovementPhysics.maxPlannableJumpHeight(activeCaps.jumpBoostLevel(), curContract.jumpFactor());
                double jumpApex = MovementPhysics.jumpApexHeight(activeCaps.jumpBoostLevel(), curContract.jumpFactor());

                // 1. Cardinal Neighbors (track which directions lack a dry walkable same-level surface for parkour gating)
                int parkourDirMask = 0;
                for (int dirIdx = 0; dirIdx < CARDINAL_DIRS.length; dirIdx++) {
                    int[] d = CARDINAL_DIRS[dirIdx];
                    boolean foundDrySameLevel = expandCardinal(level, columnCache, cur, curContract, aquaticProfile,
                        cur.key.x() + d[0], cur.key.z() + d[1], d[0], d[1], goal, goalSurf, activeCaps, avoided,
                        w, h, maxJumpUp, jumpApex, open, bestG, closed);
                    if (!foundDrySameLevel) {
                        parkourDirMask |= (1 << dirIdx);
                    }
                }

                // 2. Diagonal Neighbors
                for (int[] d : DIAGONAL_DIRS) {
                    expandDiagonal(level, columnCache, cur, curContract, aquaticProfile, cur.key.x() + d[0], cur.key.z() + d[1],
                        d[0], d[1], goal, goalSurf, activeCaps, avoided, w, h, open, bestG, closed);
                }

                // 3. Climbable vertical movement & 3D Volumetric Aquatic Medium expansion
                BlockPos curBlock = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY + 0.05, cur.key.z() + 0.5);
                if (isClimbable(level, wv, curBlock) || isClimbable(level, wv, curBlock.below())) {
                    expandClimb(level, wv, cur, curBlock, goal, goalSurf, w, h, open, bestG, closed);
                }
                if (isWater(level, wv, curBlock) || (isWater(level, wv, curBlock.below()) && goalSurf < cur.surfaceY - 0.5)) {
                    expandVolumetricAquatic3D(level, wv, cur, curBlock, aquaticProfile, goal, goalSurf,
                        activeCaps, avoided, w, h, open, bestG, closed);
                }

                // 4. Parkour (1..3 block gaps) — ONLY in directions with an actual gap/cliff/water/hazard!
                // Skipping parkour on flat dry grass cuts ARM A* per-node cost by ~3-4x without losing real jumps.
                boolean skipParkourForVerticalDig = inTier1 && fullCaps.canMineObstacle()
                    && Math.abs(goalSurf - startNode.surfaceY) >= 2.0;
                if (parkourDirMask != 0 && !skipParkourForVerticalDig
                    && activeCaps.allowParkour() && !cur.onTransient && curContract.jumpFactor() >= 0.9f) {
                    for (int dirIdx = 0; dirIdx < CARDINAL_DIRS.length; dirIdx++) {
                        if ((parkourDirMask & (1 << dirIdx)) == 0) continue;
                        int[] d = CARDINAL_DIRS[dirIdx];
                        expandParkour(level, columnCache, cur, d[0], d[1], goal, goalSurf, activeCaps, avoided,
                            w, h, maxJumpUp, jumpApex, open, bestG, closed);
                    }
                }

                // 5. Tier 1 Grounded Vertical Pillaring & 0.9m Ceiling-Break Pillaring
                boolean wantsPillarUp = (navGoal instanceof NavigationGoal.InteractTarget)
                    ? (goalSurf > cur.surfaceY + 0.4)
                    : (goalSurf > cur.surfaceY + 0.9);
                if (inTier1 && activeCaps.canPillar() && activeCaps.botRef() != null && !cur.onTransient
                    && wantsPillarUp) {
                    expandVerticalPillar(level, cur, curBlock, goal, goalSurf, activeCaps, open, bestG, closed);
                }
            }

            boolean hasMutationCaps = fullCaps.canBridge() || fullCaps.canPillar() || fullCaps.canMineObstacle();
            boolean verticalBuriedGoal = (fullCaps.canMineObstacle() || fullCaps.canPillar())
                && Math.abs(goalSurf - startNode.surfaceY) >= 2.0;
            boolean hasValidClosest = bestClosest != null && bestClosest != startNode;

            // Phase exhausted: accept Optical Frontier ONLY if it meaningfully advances toward goal AND does not
            // discard a substantially closer bestClosest path (e.g., 3-block forest tree canopy overriding 20-block home path).
            if (bestFrontier != null && bestFrontier != startNode) {
                double frontierGoalDistSq = distSq(bestFrontier.key.x(), bestFrontier.surfaceY, bestFrontier.key.z(),
                    goal.getX(), goalSurf, goal.getZ());
                double frontierStepDistSq = distSq(bestFrontier.key.x(), bestFrontier.surfaceY, bestFrontier.key.z(),
                    startNode.key.x(), startNode.surfaceY, startNode.key.z());
                boolean advancesGoal = frontierStepDistSq >= 2.25 && frontierGoalDistSq < startGoalDistSq - 2.0;
                boolean blockedByVerticalGoal = verticalBuriedGoal
                    && !verticalFrontierConverged(startNode.surfaceY, goalSurf, bestFrontier.surfaceY);
                boolean beatsClosest = shouldPreferFrontierOverClosest(
                    startGoalDistSq, frontierGoalDistSq, bestClosestScore, hasValidClosest
                );
                if (!blockedByVerticalGoal && beatsClosest && (inTier1 || !hasMutationCaps || advancesGoal)) {
                    result = reconstruct(bestFrontier);
                    finished = true;
                    return true;
                }
            }

            // On long-range (>16m) surface trips, if Tier-0 pure locomotion already made strong progress (>=6m closer),
            // walk that clean partial segment immediately instead of stalling to escalate into Tier-1 world mutation!
            if (!inTier1 && shouldSkipTier1Escalation(verticalBuriedGoal, startGoalDistSq, bestClosestScore, hasValidClosest)) {
                result = reconstruct(bestClosest);
                finished = true;
                return true;
            }

            // If Tier 0 failed to reach goal and world-mutation capabilities are available, escalate to Tier 1!
            if (!inTier1 && hasMutationCaps) {
                if (hasValidClosest) {
                    tier0BestPartial = reconstruct(bestClosest);
                    tier0BestDistSq = bestClosestScore;
                    tier0BestY = bestClosest.surfaceY;
                }
                initPhase(true);
                return false; // Run Tier 1 on next budget slice
            }

            // Finalize best partial fallback between Tier 0 and Tier 1:
            // Symmetrically prefer Tier 1 whenever it reduces vertical error toward goalSurf by >= 0.85 blocks!
            boolean tier1VerticalWin = verticalBuriedGoal && bestClosest != null && bestClosest != startNode
                && prefersTier1VerticalProgress(goalSurf, tier0BestY, bestClosest.surfaceY);
            if (tier1VerticalWin || (bestClosest != null && bestClosest != startNode && bestClosestScore < tier0BestDistSq - 1.0)) {
                result = reconstruct(bestClosest);
            } else {
                result = tier0BestPartial;
            }
            finished = true;
            return true;
        }
    }

    private Pathfinder() {}

    /**
     * Exact physical minimum head-clearance top Y needed to jump from {@code curSurfaceY} onto {@code destSurfaceY}:
     * in vanilla MC, bumping a ceiling above {@code destSurfaceY + 0.04} still lets feet step cleanly onto
     * {@code destSurfaceY} (e.g. a 0.90m bot jumping up a 2-block-high staircase requires 50.94 < 51.0, NOT 51.15!).
     */
    static double requiredJumpHeadClearanceY(double curSurfaceY, double destSurfaceY, double jumpApex, double entityHeight) {
        double neededFootY = Math.max(destSurfaceY, Math.min(curSurfaceY + jumpApex, destSurfaceY + 0.04));
        return neededFootY + entityHeight;
    }

    /** Symmetric 3D vertical convergence test: true iff frontier advances >= 0.8 blocks along goal's vertical direction. */
    static boolean verticalFrontierConverged(double startY, double goalY, double frontierY) {
        if (goalY > startY) return frontierY >= startY + 0.8;
        if (goalY < startY) return frontierY <= startY - 0.8;
        return true;
    }

    /** Symmetric Tier-1 vertical preference: true iff Tier-1 shrinks vertical distance to goalY by >= 0.85 blocks vs Tier-0. */
    static boolean prefersTier1VerticalProgress(double goalY, double tier0Y, double tier1Y) {
        if (Double.isNaN(tier0Y)) return true;
        return Math.abs(tier1Y - goalY) <= Math.abs(tier0Y - goalY) - 0.85;
    }

    /** Right-sized Tier-0 node budget: fast escalation into Tier-1 for nearby buried vertical targets. */
    static int selectTier0NodeBudget(boolean canMineObstacle, double startY, double goalY, double startGoalDistSq) {
        boolean localBuriedVertical = canMineObstacle
            && Math.abs(goalY - startY) >= 2.0
            && startGoalDistSq <= 144.0;
        return localBuriedVertical ? TIER0_VERTICAL_BURIED_MAX_NODES : TIER0_MAX_NODES;
    }

    /** Prevent shallow forest-canopy optical frontiers from discarding substantially closer bestClosest paths. */
    static boolean shouldPreferFrontierOverClosest(
        double startGoalDistSq, double frontierGoalDistSq, double bestClosestScore, boolean hasValidClosest
    ) {
        if (!hasValidClosest) return true;
        double closestProgress = Math.sqrt(Math.max(0.0, startGoalDistSq)) - Math.sqrt(Math.max(0.0, bestClosestScore));
        if (closestProgress < 2.0) return true;
        double frontierDist = Math.sqrt(Math.max(0.0, frontierGoalDistSq));
        double closestDist = Math.sqrt(Math.max(0.0, bestClosestScore));
        return frontierDist <= closestDist + 1.5;
    }

    /** Skip Tier-1 mutation escalation on distant (>16m) non-vertical goals when Tier-0 already gained >=6m cleanly. */
    static boolean shouldSkipTier1Escalation(
        boolean verticalBuriedGoal, double startGoalDistSq, double bestClosestScore, boolean hasValidClosest
    ) {
        if (verticalBuriedGoal || !hasValidClosest || startGoalDistSq <= 256.0) return false;
        double progress = Math.sqrt(Math.max(0.0, startGoalDistSq)) - Math.sqrt(Math.max(0.0, bestClosestScore));
        return progress >= 6.0;
    }

    public static int quantizeY(double y) {
        return (int) Math.round(y * 16.0);
    }

    private static long colXZKey(int x, int z) {
        return (((long) x & 0xFFFFFFFFL) << 32) | ((long) z & 0xFFFFFFFFL);
    }

    /** Bounded synchronous search (kept for short local probes like passive-return distance checks). */
    public static List<PathStep> findPath(ServerLevel level, BlockPos start, BlockPos goal, double closeEnough, Capabilities caps) {
        return findPath(level, start.getX() + 0.5, start.getY(), start.getZ() + 0.5, goal, closeEnough, caps, Collections.emptySet());
    }

    public static List<PathStep> findPath(ServerLevel level, BlockPos start, BlockPos goal, double closeEnough, Capabilities caps, Set<BlockPos> avoided) {
        return findPath(level, start.getX() + 0.5, start.getY(), start.getZ() + 0.5, goal, closeEnough, caps, avoided);
    }

    public static List<PathStep> findPath(
        ServerLevel level, double startX, double startY, double startZ,
        BlockPos goal, double closeEnough, Capabilities caps, Set<BlockPos> avoided
    ) {
        IncrementalSearch search = new IncrementalSearch(level, startX, startY, startZ, goal, closeEnough, caps, avoided);
        // Synchronous callers get a hard 2.5ms / 420-node ceiling so even direct calls never stall the server!
        search.step(2.5, 420);
        return search.getResult();
    }

    private static BlockState getState(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return wv != null ? wv.getBelievedState(level, pos) : level.getBlockState(pos);
    }

    private static boolean visitedTransientEarlier(Node cur, int x, int z) {
        for (Node p = cur; p != null; p = p.parent) {
            if (p.onTransient && p.key.x() == x && p.key.z() == z) return true;
        }
        return false;
    }

    private static boolean expandCardinal(
        ServerLevel level, Map<Long, IncrementalSearch.CachedColumn> cache, Node cur, MovementPhysics.SurfaceContract curContract,
        AquaticPhysics.AquaticProfile aquaticProfile,
        int nx, int nz, int dx, int dz,
        BlockPos goal, double goalSurf, Capabilities caps, Set<BlockPos> avoided,
        double w, double h, double maxJumpUp, double jumpApex,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        SubjectiveWorldView wv = caps.worldView();
        BlockPos curBlock = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY + 0.05, cur.key.z() + 0.5);
        boolean curInWater = isWater(level, wv, curBlock);
        double effectiveMaxUp = curInWater ? Math.max(maxJumpUp, 1.15) : maxJumpUp;
        int minScanY = (int) Math.floor(cur.surfaceY - MAX_DROP_SCAN);
        int maxScanY = (int) Math.ceil(cur.surfaceY + effectiveMaxUp + 1.0);
        double[] surfaces = sampleColumnCached(level, wv, cache, nx, nz, minScanY, maxScanY, caps.botRef());

        boolean foundAnyWalkableSurface = false;
        boolean foundDrySameLevel = false;
        long nowMs = System.currentTimeMillis();

        for (double ny : surfaces) {
            double dy = ny - cur.surfaceY;
            if (dy > effectiveMaxUp || dy < -MAX_DROP_SCAN) continue;

            BlockPos landPos = BlockPos.containing(nx + 0.5, ny + 0.05, nz + 0.5);
            BlockPos supportPos = BlockPos.containing(nx + 0.5, ny - 0.08, nz + 0.5);
            BlockState supportState = getState(level, wv, supportPos);
            MovementPhysics.SurfaceContract landContract = MovementPhysics.profileSupportSurface(
                level, supportPos, supportState, caps.botRef()
            );

            if (isLethalUnmitigatedHazard(level, wv, landPos, supportState, landContract)) continue;
            if (!hasEntityClearance(level, wv, nx + 0.5, ny, nz + 0.5, w, h, caps.botRef())) continue;

            // Transient single-pass rule (Big Dripleaf): NEVER step back onto an already-stepped transient cell!
            if (landContract.isTransient() && visitedTransientEarlier(cur, nx, nz)) continue;

            StepType type;
            double stepCost;
            FallMitigation.Strategy fallStrat = FallMitigation.Strategy.NONE;
            int nextAirTicks = aquaticProfile.maxBreathTicks();

            if (isWater(level, wv, landPos)) {
                boolean landIsWaterSurface = isBreathableWaterSurface(level, wv, landPos);
                if (!landIsWaterSurface) {
                    // Ceilinged underwater overhangs & deep riverbeds are strictly navigated via 3D SWIM_3D!
                    continue;
                }
                Vec3 landDrift = AquaticPhysics.sampleObservedFluidDrift(level, wv, landPos, aquaticProfile.depthStrider());
                Vec3 edgeDrift = curInWater
                    ? landDrift.add(AquaticPhysics.sampleObservedFluidDrift(level, wv, curBlock, aquaticProfile.depthStrider())).scale(0.5)
                    : landDrift;
                if (curInWater) {
                    if (Math.abs(dy) > 1.25) continue;
                    double flowTicks = AquaticPhysics.computeFlowAwareSwimTicks(
                        aquaticProfile.horizontalSwimBlocksPerTick(true),
                        new Vec3(nx - cur.key.x(), dy, nz - cur.key.z()),
                        edgeDrift
                    );
                    if (!Double.isFinite(flowTicks)) continue;
                    type = StepType.SWIM_SURFACE;
                    stepCost = flowTicks;
                } else {
                    type = (dy < -3.0) ? StepType.WATER_DROP : StepType.SWIM_SURFACE;
                    if (dy < -3.0) {
                        stepCost = MovementPhysics.WALK_OFF_BLOCK_COST + MovementPhysics.fallCost(-dy);
                    } else {
                        double flowTicks = AquaticPhysics.computeFlowAwareSwimTicks(
                            aquaticProfile.horizontalSwimBlocksPerTick(true),
                            new Vec3(nx - cur.key.x(), dy, nz - cur.key.z()),
                            edgeDrift
                        );
                        if (!Double.isFinite(flowTicks)) continue;
                        stepCost = flowTicks + 1.5;
                    }
                }
            } else if (curInWater && dy >= -2.0 && dy <= 1.15) {
                // Explicit water-to-dry-bank exit transition (prefer side/downstream banks over fighting upstream current!)
                double transY = Math.max(cur.surfaceY + 0.25, ny);
                if (!hasSweptClearance(level, wv, nx + 0.5, ny + MIN_STEP_CLEARANCE,
                    transY + h, nz + 0.5, w, caps.botRef())) {
                    continue;
                }
                Vec3 curDrift = AquaticPhysics.sampleObservedFluidDrift(level, wv, curBlock, aquaticProfile.depthStrider());
                double exitFlowTicks = AquaticPhysics.computeFlowAwareSwimTicks(
                    aquaticProfile.horizontalSwimBlocksPerTick(true),
                    new Vec3(nx - cur.key.x(), 0.0, nz - cur.key.z()),
                    curDrift
                );
                // Always keep dry-bank exits passable so she is never trapped inside a stream, capping upstream penalty
                double clampedExitTicks = Double.isFinite(exitFlowTicks)
                    ? Math.min(28.0, exitFlowTicks)
                    : 28.0;
                type = StepType.SWIM_EXIT;
                stepCost = clampedExitTicks
                    + (dy > 0.2 ? MovementPhysics.JUMP_ONE_BLOCK_COST : 0.0) + 2.0;
            } else if (dy > MAX_AUTO_STEP) {
                // Continuous Swept-Volume Jump Verification:
                // Use physical minimum clearance to clear the ledge (ny + 0.04 + h), NOT unconstrained jump apex,
                // so a 0.90m bot can climb her own 2-block-tall staircase without false 0.15m ceiling rejection!
                double reqHeadTop = requiredJumpHeadClearanceY(cur.surfaceY, ny, jumpApex, h);
                if (!hasSweptClearance(level, wv, cur.key.x() + 0.5, cur.surfaceY + MIN_STEP_CLEARANCE,
                    reqHeadTop, cur.key.z() + 0.5, w, caps.botRef())) {
                    continue;
                }
                // 2) Destination column entry swept from [ny, reqHeadTop] (still catches top-slab overhangs!)
                if (!hasSweptClearance(level, wv, nx + 0.5, ny + MIN_STEP_CLEARANCE,
                    reqHeadTop, nz + 0.5, w, caps.botRef())) {
                    continue;
                }
                type = landContract.isTransient() ? StepType.TRANSIT_SPRINT : StepType.JUMP_STEP;
                stepCost = (MovementPhysics.WALK_ONE_BLOCK_COST / landContract.speedFactor()) + MovementPhysics.JUMP_ONE_BLOCK_COST;
            } else if (dy >= -3.05) {
                // Even for flat/step-down movement, verify head transition clearance at max(cur.surfaceY, ny)
                double transY = Math.max(cur.surfaceY, ny);
                if (transY > ny + 0.02 && !hasSweptClearance(level, wv, nx + 0.5, ny + MIN_STEP_CLEARANCE,
                    transY + h, nz + 0.5, w, caps.botRef())) {
                    continue;
                }
                boolean door = isInteractiveDoorOrGate(level, wv, landPos, caps.botRef());
                if (door) {
                    type = StepType.OPEN_DOOR;
                    stepCost = MovementPhysics.WALK_ONE_BLOCK_COST + MovementPhysics.DOOR_INTERACT_PENALTY;
                } else if (landContract.isTransient()) {
                    type = StepType.TRANSIT_SPRINT;
                    stepCost = MovementPhysics.SPRINT_ONE_BLOCK_COST + 4.0;
                } else if (landContract.requiresSneak() || (wv != null && wv.isInAcousticSuspicionZone(landPos))) {
                    type = StepType.SNEAK_WALK;
                    stepCost = MovementPhysics.SNEAK_ONE_BLOCK_COST;
                } else {
                    type = StepType.WALK;
                    stepCost = MovementPhysics.SPRINT_ONE_BLOCK_COST / landContract.speedFactor();
                }
                if (dy < -0.5) stepCost += MovementPhysics.fallCost(-dy) * 0.4;
            } else {
                if (!isVerticalDropShaftClear(level, wv, nx, nz, cur.surfaceY, ny, w, h, caps.botRef())) continue;
                double dropDist = -dy;
                FallMitigation.Plan mlgPlan = FallMitigation.selectBestPlan(
                    level, caps.botRef(), dropDist, landPos, caps.maxAcceptableFallDamage(),
                    caps.canWaterMlg() || caps.canBoatMlg() || caps.botRef() != null
                );
                if (!mlgPlan.isViable()) continue;
                fallStrat = mlgPlan.strategy();
                type = switch (fallStrat) {
                    case NATURAL_SAFE -> (MovementPhysics.blockFallDamageMultiplier(level, landPos) == 0.0)
                        ? StepType.WATER_DROP : StepType.SAFE_DROP_FALL;
                    case WATER_BUCKET -> StepType.MLG_WATER;
                    case BOAT_CLUTCH -> StepType.MLG_BOAT;
                    default -> StepType.MLG_ITEM;
                };
                stepCost = MovementPhysics.WALK_OFF_BLOCK_COST + MovementPhysics.fallCost(dropDist) + mlgPlan.extraTickCost();
            }

            if (getState(level, wv, landPos).is(Blocks.COBWEB)) stepCost += 22.0;
            if (wv != null) {
                stepCost += wv.sectorStaleness(nx, (int) Math.floor(ny), nz, nowMs) * 1.2;
            }
            if (avoided.contains(landPos)) stepCost += MovementPhysics.FAILED_WAYPOINT_PENALTY;

            foundAnyWalkableSurface = true;
            if (!isWater(level, wv, landPos) && dy >= -1.55 && dy <= effectiveMaxUp) {
                foundDrySameLevel = true;
            }
            pushNeighbor(cur, nx, nz, ny, type, 0, false, fallStrat, null, null, -1,
                landContract.isTransient(), cur.usedMutation, nextAirTicks, stepCost, goal, goalSurf, open, bestG, closed);
        }

        // Tier 1 Conservative Horizontal Sneak-Bridge (never off a transient surface, never over player roofs!)
        if (!foundAnyWalkableSurface && caps.canBridge() && caps.botRef() != null && !cur.onTransient) {
            BlockPos bridgeAir = BlockPos.containing(nx + 0.5, cur.surfaceY + 0.05, nz + 0.5);
            BlockPos supportSlot = bridgeAir.below();
            if (getState(level, wv, supportSlot).canBeReplaced()
                && hasAdjacentSolidSupport(level, wv, supportSlot)
                && !isHazard(level, bridgeAir)
                && hasEntityClearance(level, wv, nx + 0.5, Math.floor(cur.surfaceY), nz + 0.5, w, h, caps.botRef())) {
                int slot = MovementPhysics.selectBestBridgeBlockSlot(level, caps.botRef(), supportSlot, caps.returnProbability());
                if (slot >= 0) {
                    double ny = Math.floor(cur.surfaceY);
                    double phi = wv != null ? wv.sampleAnthropicPotential(level, supportSlot) : 0.0;
                    if (phi < 0.62) { // Never build ugly dirt bridges across high-anthropic roofs/courtyards!
                        double startup = cur.usedMutation ? 0.0 : MovementPhysics.MUTATION_MODE_STARTUP_PENALTY;
                        double econ = MovementPhysics.expectedPlacementMaterialCost(
                            caps.botRef(), level, supportSlot, caps.botRef().getInventory().getItem(slot),
                            ((net.minecraft.world.item.BlockItem) caps.botRef().getInventory().getItem(slot).getItem()).getBlock().defaultBlockState(),
                            caps.returnProbability()
                        );
                        double anthroPenalty = 14.0 * Math.exp(4.5 * phi);
                        double stepCost = startup + MovementPhysics.SNEAK_ONE_BLOCK_COST + MovementPhysics.PLACE_BRIDGE_PENALTY + econ + anthroPenalty;
                        if (avoided.contains(bridgeAir)) stepCost += MovementPhysics.FAILED_WAYPOINT_PENALTY;
                        pushNeighbor(cur, nx, nz, ny, StepType.PLACE_BRIDGE, 0, false, FallMitigation.Strategy.NONE,
                            supportSlot.immutable(), slot, false, true, stepCost, goal, goalSurf, open, bestG, closed);
                    }
                }
            }
        }

        // Tier 1 Safe Obstacle Mining (0.9m-adapted 1x1 MINE_THROUGH, 2-block MINE_STAIR_UP, 2-block MINE_STAIR_DOWN)
        if (caps.canMineObstacle() && caps.botRef() != null && !cur.onTransient) {
            AgentPlayer bot = caps.botRef();
            boolean compactHeight = h <= 0.96;

            // 1) Horizontal 1x1 MINE_THROUGH (0.9m NPC only needs 1 block vertical clearance!)
            if (!foundAnyWalkableSurface) {
                BlockPos frontFeet = BlockPos.containing(nx + 0.5, cur.surfaceY + 0.05, nz + 0.5);
                BlockState obstacle = getState(level, wv, frontFeet);
                BlockState belowFront = getState(level, wv, frontFeet.below());
                BlockState aboveFront = getState(level, wv, frontFeet.above());
                boolean headClear = compactHeight || aboveFront.getCollisionShape(level, frontFeet.above()).isEmpty();
                if (!obstacle.isAir()
                    && headClear
                    && !belowFront.getCollisionShape(level, frontFeet.below()).isEmpty()
                    && !isHazard(level, frontFeet.below())
                    && !isHazard(level, frontFeet)
                    && CompatBridge.canEditClaim(bot, frontFeet)
                    && !SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, frontFeet, obstacle)) {
                    double phi = wv != null ? wv.sampleAnthropicPotential(level, frontFeet) : 0.0;
                    if (phi < 0.42) {
                        MovementPhysics.MiningOption mine = MovementPhysics.evaluateBestMiningTool(bot, level, frontFeet, obstacle);
                        if (mine.mineTicks() <= 90 && MovementPhysics.canSafelyBreakWithoutDestroyingOre(obstacle, mine)) {
                            double startup = cur.usedMutation ? 0.0 : MovementPhysics.MUTATION_MODE_STARTUP_PENALTY;
                            double anthroPenalty = miningAnthroPenalty(phi);
                            double lightBonus = (wv == null || wv.isKnownOrOpenSky(level, frontFeet.getX(), frontFeet.getY(), frontFeet.getZ()))
                                ? level.getBrightness(net.minecraft.world.level.LightLayer.SKY, frontFeet) * 0.4
                                : 0.0;
                            double stepCost = Math.max(6.0, startup + mine.mineTicks() + MovementPhysics.WALK_ONE_BLOCK_COST + anthroPenalty - lightBonus);
                            pushNeighbor(cur, nx, nz, frontFeet.getY(), StepType.MINE_THROUGH, 0, false, FallMitigation.Strategy.NONE,
                                frontFeet.immutable(), null, mine.bestToolSlot(), false, true, stepCost, goal, goalSurf, open, bestG, closed);
                        }
                    }
                }
            }

            // 2) 0.9m-adapted MINE_STAIR_UP: only clears (cx, y+1, cz) + (nx, y+1, nz) (2 blocks instead of 4!)
            if (goalSurf > cur.surfaceY + 0.45 && compactHeight) {
                BlockPos curHead = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY + 1.05, cur.key.z() + 0.5);
                BlockPos destFeet = BlockPos.containing(nx + 0.5, cur.surfaceY + 1.05, nz + 0.5);
                BlockPos destFloor = destFeet.below();
                BlockState floorSt = getState(level, wv, destFloor);
                BlockState curHeadSt = getState(level, wv, curHead);
                BlockState destFeetSt = getState(level, wv, destFeet);
                boolean floorSolid = !floorSt.getCollisionShape(level, destFloor).isEmpty() && !isHazard(level, destFloor);
                boolean needMineHead = !curHeadSt.getCollisionShape(level, curHead).isEmpty();
                boolean needMineDest = !destFeetSt.getCollisionShape(level, destFeet).isEmpty();
                if (floorSolid && (needMineHead || needMineDest)
                    && !isHazard(level, curHead) && !isHazard(level, destFeet)) {
                    boolean headOk = !needMineHead || isSafeGeologicalMineBlock(level, bot, wv, curHead, curHeadSt);
                    boolean destOk = !needMineDest || isSafeGeologicalMineBlock(level, bot, wv, destFeet, destFeetSt);
                    if (headOk && destOk) {
                        int mineTicks = 0;
                        int bestTool = -1;
                        boolean oresSafe = true;
                        if (needMineHead) {
                            var m = MovementPhysics.evaluateBestMiningTool(bot, level, curHead, curHeadSt);
                            if (!MovementPhysics.canSafelyBreakWithoutDestroyingOre(curHeadSt, m)) oresSafe = false;
                            mineTicks += m.mineTicks();
                            bestTool = m.bestToolSlot();
                        }
                        if (oresSafe && needMineDest) {
                            var m = MovementPhysics.evaluateBestMiningTool(bot, level, destFeet, destFeetSt);
                            if (!MovementPhysics.canSafelyBreakWithoutDestroyingOre(destFeetSt, m)) oresSafe = false;
                            mineTicks += m.mineTicks();
                            if (bestTool < 0) bestTool = m.bestToolSlot();
                        }
                        if (oresSafe && mineTicks <= 130) {
                            double phi = Math.max(
                                wv != null ? wv.sampleAnthropicPotential(level, curHead) : 0.0,
                                wv != null ? wv.sampleAnthropicPotential(level, destFeet) : 0.0
                            );
                            if (phi < 0.42) {
                                // Tier 1 only runs AFTER Tier 0 proved no walk-around path exists; use lean startup tax for vertical goals
                                double startup = cur.usedMutation ? 0.0 : 8.0;
                                double anthroPenalty = miningAnthroPenalty(phi);
                                double lightBonus = (wv == null || wv.isKnownOrOpenSky(level, destFeet.getX(), destFeet.getY(), destFeet.getZ()))
                                    ? level.getBrightness(net.minecraft.world.level.LightLayer.SKY, destFeet) * 0.6
                                    : 0.0;
                                double stepCost = Math.max(8.0, startup + mineTicks * 0.65 + MovementPhysics.JUMP_ONE_BLOCK_COST
                                    + MovementPhysics.WALK_ONE_BLOCK_COST + anthroPenalty - lightBonus);
                                pushNeighbor(cur, nx, nz, destFeet.getY(), StepType.MINE_STAIR_UP, 0, false, FallMitigation.Strategy.NONE,
                                    needMineHead ? curHead.immutable() : null,
                                    needMineDest ? destFeet.immutable() : null,
                                    bestTool, false, true, stepCost, goal, goalSurf, open, bestG, closed);
                            }
                        }
                    }
                }
            }

            // 3) 0.9m-adapted MINE_STAIR_DOWN: only clears (nx, y, nz) + (nx, y-1, nz) (2 blocks instead of 3!)
            if (goalSurf < cur.surfaceY - 0.45 && compactHeight) {
                BlockPos destHead = BlockPos.containing(nx + 0.5, cur.surfaceY + 0.05, nz + 0.5);
                BlockPos destFeet = destHead.below();
                BlockPos destBelow = destFeet.below();
                BlockState destHeadSt = getState(level, wv, destHead);
                BlockState destFeetSt = getState(level, wv, destFeet);
                boolean needMineHead = !destHeadSt.getCollisionShape(level, destHead).isEmpty();
                boolean needMineFeet = !destFeetSt.getCollisionShape(level, destFeet).isEmpty();
                // Zero X-Ray: only reject destBelow if already known to be a hazard!
                boolean knownHazardBelow = (wv == null || wv.isKnownOrOpenSky(level, destBelow.getX(), destBelow.getY(), destBelow.getZ()))
                    && isHazard(level, destBelow);
                if (!knownHazardBelow && (needMineHead || needMineFeet)
                    && !isHazard(level, destHead) && !isHazard(level, destFeet)) {
                    boolean headOk = !needMineHead || isSafeGeologicalMineBlock(level, bot, wv, destHead, destHeadSt);
                    boolean feetOk = !needMineFeet || isSafeGeologicalMineBlock(level, bot, wv, destFeet, destFeetSt);
                    if (headOk && feetOk) {
                        int mineTicks = 0;
                        int bestTool = -1;
                        boolean oresSafe = true;
                        if (needMineHead) {
                            var m = MovementPhysics.evaluateBestMiningTool(bot, level, destHead, destHeadSt);
                            if (!MovementPhysics.canSafelyBreakWithoutDestroyingOre(destHeadSt, m)) oresSafe = false;
                            mineTicks += m.mineTicks();
                            bestTool = m.bestToolSlot();
                        }
                        if (oresSafe && needMineFeet) {
                            var m = MovementPhysics.evaluateBestMiningTool(bot, level, destFeet, destFeetSt);
                            if (!MovementPhysics.canSafelyBreakWithoutDestroyingOre(destFeetSt, m)) oresSafe = false;
                            mineTicks += m.mineTicks();
                            if (bestTool < 0) bestTool = m.bestToolSlot();
                        }
                        if (oresSafe && mineTicks <= 130) {
                            double phi = Math.max(
                                wv != null ? wv.sampleAnthropicPotential(level, destHead) : 0.0,
                                wv != null ? wv.sampleAnthropicPotential(level, destFeet) : 0.0
                            );
                            if (phi < 0.42) {
                                // Tier 1 only runs AFTER Tier 0 proved no walk-around path exists: zero phantom wilderness tax
                                // and lean startup cost ensure MINE_STAIR_DOWN is popped well within TIER1_MAX_NODES!
                                double startup = cur.usedMutation ? 0.0 : 8.0;
                                double anthroPenalty = miningAnthroPenalty(phi);
                                double stepCost = Math.max(8.0, startup + mineTicks * 0.65 + MovementPhysics.WALK_ONE_BLOCK_COST + anthroPenalty);
                                pushNeighbor(cur, nx, nz, destFeet.getY(), StepType.MINE_STAIR_DOWN, 0, false, FallMitigation.Strategy.NONE,
                                    needMineHead ? destHead.immutable() : null,
                                    needMineFeet ? destFeet.immutable() : null,
                                    bestTool, false, true, stepCost, goal, goalSurf, open, bestG, closed);
                            }
                        }
                    }
                }
            }
        }
        return foundDrySameLevel;
    }

    private static boolean isSafeGeologicalMineBlock(
        ServerLevel level, AgentPlayer bot, @Nullable SubjectiveWorldView wv, BlockPos pos, BlockState st
    ) {
        if (st.getDestroySpeed(level, pos) < 0.0f || st.is(Blocks.OBSIDIAN)) return false;
        if (st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return false;
        if (!CompatBridge.canEditClaim(bot, pos)) return false;
        if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, pos, st)) return false;
        if (wv != null && wv.getVoxelGrid().inBounds(pos.getX(), pos.getY(), pos.getZ())
            && wv.getVoxelGrid().getState(pos.getX(), pos.getY(), pos.getZ()) == LocalVoxelGrid.STATE_HAZARD) {
            return false;
        }
        return true;
    }

    /**
     * Exact goal surface Y contract:
     * For {@link NavigationGoal.InteractTarget} (e.g. ceiling iron ore), returns the ideal eye-aligned foot Y
     * ({@code targetY + 0.5 - entityEyeHeight}) without snapping onto unrelated floor/roof surfaces!
     */
    static double resolveGoalSurfaceY(NavigationGoal navGoal, double queriedSurfaceY) {
        if (navGoal instanceof NavigationGoal.InteractTarget it) {
            return it.targetPos().getY() + 0.5 - MovementPhysics.entityEyeHeight();
        }
        return Double.isNaN(queriedSurfaceY) ? navGoal.anchorPos().getY() : queriedSurfaceY;
    }

    /**
     * Unified Tier-1 pillar edge cost (aligned in physical tick units with MINE_STAIR_DOWN / MINE_CEILING_PILLAR):
     * Zero phantom tax in pure wilderness ({@code phi = 0}), steep exponential protection near player builds,
     * and lean startup cost (8.0) so Tier-1 pops multi-block pillars well within TIER1_MAX_NODES!
     */
    static double computePillarStepCost(
        boolean usedMutation, double optTotalTickCost, double phi, boolean hasAdjacentColumn
    ) {
        double startup = usedMutation ? 0.0 : 8.0;
        double anthroPenalty = 16.0 * (Math.exp(4.2 * Math.max(0.0, phi)) - 1.0);
        double supportBonus = hasAdjacentColumn ? -3.5 : 0.0;
        return Math.max(8.0, startup + optTotalTickCost + anthroPenalty + supportBonus);
    }

    private static void expandVerticalPillar(
        ServerLevel level, Node cur, BlockPos curBlock,
        BlockPos goal, double goalSurf, Capabilities caps,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        AgentPlayer bot = caps.botRef();
        if (bot == null) return;
        SubjectiveWorldView wv = caps.worldView();
        double phi = wv != null ? wv.sampleAnthropicPotential(level, curBlock) : 0.0;
        if (phi >= 0.65) return; // Respect building areas during routine navigation

        boolean virtualSupportBelow = (cur.stepType == StepType.VERTICAL_PILLAR || cur.stepType == StepType.MINE_CEILING_PILLAR);
        MovementPhysics.PillarPlacementOption opt = MovementPhysics.selectBestPillarOption(
            level, bot, curBlock, cur.surfaceY, caps.returnProbability(), virtualSupportBelow, cur.virtualBlocksUsed
        );
        if (opt != null) {
            boolean hasAdjacentColumn = hasAdjacentSolidSupport(level, wv, opt.placePos().above());
            double stepCost = computePillarStepCost(cur.usedMutation, opt.totalTickCost(), phi, hasAdjacentColumn);
            pushNeighbor(cur, cur.key.x(), cur.key.z(), opt.newSurfaceY(), StepType.VERTICAL_PILLAR,
                0, false, FallMitigation.Strategy.NONE, opt.placePos(), null, opt.inventorySlot(),
                false, true, stepCost, goal, goalSurf, open, bestG, closed);
            return;
        }

        // 0.9m-adapted MINE_CEILING_PILLAR:
        // Breaks the lowest solid ceiling block obstructing pillar jump clearance (curBlock.above(), or
        // curBlock.above(2) when standing on a slab/overhang where y+1 is air but y+2 blocks headroom).
        if (caps.canMineObstacle() && phi < 0.42 && MovementPhysics.entityHeight() <= 0.96) {
            BlockPos ceilingPos = curBlock.above();
            BlockState ceilingSt = getState(level, wv, ceilingPos);
            if (ceilingSt.getCollisionShape(level, ceilingPos).isEmpty()) {
                BlockPos upperCeiling = curBlock.above(2);
                BlockState upperSt = getState(level, wv, upperCeiling);
                double neededTop = Math.floor(cur.surfaceY) + 1.05 + MovementPhysics.entityHeight();
                if (!upperSt.getCollisionShape(level, upperCeiling).isEmpty() && upperCeiling.getY() < neededTop) {
                    ceilingPos = upperCeiling;
                    ceilingSt = upperSt;
                }
            }
            if (!ceilingSt.isAir()
                && !ceilingSt.getCollisionShape(level, ceilingPos).isEmpty()
                && !isHazard(level, ceilingPos)
                && isSafeGeologicalMineBlock(level, bot, wv, ceilingPos, ceilingSt)) {
                double ceilPhi = wv != null ? wv.sampleAnthropicPotential(level, ceilingPos) : 0.0;
                if (ceilPhi < 0.42) {
                    int blockSlot = MovementPhysics.selectBestBridgeBlockSlot(level, bot, curBlock, caps.returnProbability());
                    if (blockSlot >= 0) {
                        MovementPhysics.MiningOption mine = MovementPhysics.evaluateBestMiningTool(bot, level, ceilingPos, ceilingSt);
                        if (mine.mineTicks() <= 90 && MovementPhysics.canSafelyBreakWithoutDestroyingOre(ceilingSt, mine)) {
                            double startup = cur.usedMutation ? 0.0 : 8.0;
                            double anthroPenalty = miningAnthroPenalty(Math.max(phi, ceilPhi));
                            double stepCost = Math.max(10.0, startup + mine.mineTicks() + MovementPhysics.PILLAR_STEP_PENALTY + anthroPenalty);
                            pushNeighbor(cur, cur.key.x(), cur.key.z(), Math.floor(cur.surfaceY) + 1.0,
                                StepType.MINE_CEILING_PILLAR, 0, false, FallMitigation.Strategy.NONE,
                                ceilingPos.immutable(), curBlock.immutable(), blockSlot,
                                false, true, stepCost, goal, goalSurf, open, bestG, closed);
                        }
                    }
                }
            }
        }
    }

    private static void expandDiagonal(
        ServerLevel level, Map<Long, IncrementalSearch.CachedColumn> cache, Node cur, MovementPhysics.SurfaceContract curContract,
        AquaticPhysics.AquaticProfile aquaticProfile,
        int nx, int nz, int dx, int dz,
        BlockPos goal, double goalSurf, Capabilities caps, Set<BlockPos> avoided,
        double w, double h,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        SubjectiveWorldView wv = caps.worldView();
        int cx = cur.key.x();
        int cz = cur.key.z();
        BlockPos curBlock = BlockPos.containing(cx + 0.5, cur.surfaceY + 0.05, cz + 0.5);
        boolean curInWater = isWater(level, wv, curBlock);
        double ny = findBestSurfaceCached(level, wv, cache, nx, nz, cur.surfaceY - 1.5, cur.surfaceY + MAX_AUTO_STEP, cur.surfaceY, w, h, caps.botRef());
        if (Double.isNaN(ny)) return;
        double dy = ny - cur.surfaceY;
        if (dy > MAX_AUTO_STEP || dy < -1.5) return;

        BlockPos landPos = BlockPos.containing(nx + 0.5, ny + 0.05, nz + 0.5);
        boolean landInWater = isWater(level, wv, landPos);
        if (landInWater && !isBreathableWaterSurface(level, wv, landPos)) {
            return; // Ceilinged overhangs & submerged underwater transitions use 3D volumetric SWIM_3D
        }
        if (curInWater && !landInWater) {
            return; // Require cardinal SWIM_EXIT onto dry banks to avoid snagging on diagonal shoreline corners
        }

        BlockPos supportPos = BlockPos.containing(nx + 0.5, ny - 0.08, nz + 0.5);
        BlockState supportState = getState(level, wv, supportPos);
        MovementPhysics.SurfaceContract landContract = MovementPhysics.profileSupportSurface(level, supportPos, supportState, caps.botRef());

        if (isLethalUnmitigatedHazard(level, wv, landPos, supportState, landContract)) return;
        if (landContract.isTransient() && visitedTransientEarlier(cur, nx, nz)) return;
        if (!hasEntityClearance(level, wv, nx + 0.5, ny, nz + 0.5, w, h, caps.botRef())) return;

        double checkY = Math.max(cur.surfaceY, ny);
        int[][] shoulders = {{cx + dx, cz}, {cx, cz + dz}};
        for (int[] sh : shoulders) {
            BlockPos shPos = BlockPos.containing(sh[0] + 0.5, checkY + 0.05, sh[1] + 0.5);
            if (isHazard(level, shPos) || isHazard(level, shPos.below())) return;
            if (!hasEntityClearance(level, wv, sh[0] + 0.5, checkY, sh[1] + 0.5, w, h, caps.botRef())) return;
            double shSurf = findBestSurfaceCached(level, wv, cache, sh[0], sh[1], checkY - 3.0, checkY + 0.5, checkY, w, h, caps.botRef());
            if (Double.isNaN(shSurf)) return;
        }

        StepType stepType;
        double stepCost;
        if (landInWater) {
            Vec3 landDrift = AquaticPhysics.sampleObservedFluidDrift(level, wv, landPos, aquaticProfile.depthStrider());
            Vec3 edgeDrift = curInWater
                ? landDrift.add(AquaticPhysics.sampleObservedFluidDrift(level, wv, curBlock, aquaticProfile.depthStrider())).scale(0.5)
                : landDrift;
            double flowTicks = AquaticPhysics.computeFlowAwareSwimTicks(
                aquaticProfile.horizontalSwimBlocksPerTick(true),
                new Vec3(dx, dy, dz),
                edgeDrift
            );
            if (!Double.isFinite(flowTicks)) return;
            stepType = StepType.SWIM_SURFACE;
            stepCost = flowTicks;
        } else {
            boolean door = isInteractiveDoorOrGate(level, wv, landPos, caps.botRef());
            stepType = door ? StepType.OPEN_DOOR
                : (landContract.isTransient() ? StepType.TRANSIT_SPRINT
                : (landContract.requiresSneak() ? StepType.SNEAK_WALK : StepType.DIAGONAL));
            double base = landContract.requiresSneak() ? MovementPhysics.SNEAK_ONE_BLOCK_COST
                : (MovementPhysics.SPRINT_ONE_BLOCK_COST / landContract.speedFactor());
            stepCost = base * MovementPhysics.DIAGONAL_FACTOR
                + (door ? MovementPhysics.DOOR_INTERACT_PENALTY : 0.0);
        }
        if (avoided.contains(landPos)) stepCost += MovementPhysics.FAILED_WAYPOINT_PENALTY;
        pushNeighbor(cur, nx, nz, ny, stepType, 0, false, FallMitigation.Strategy.NONE, null, null, -1,
            landContract.isTransient(), cur.usedMutation, aquaticProfile.maxBreathTicks(), stepCost, goal, goalSurf, open, bestG, closed);
    }

    /**
     * 3D Volumetric Medium Expansion ({@link StepType#SWIM_3D}):
     * Expands 6-connected + vertical-diagonal 3D transitions inside water with per-node oxygen budget tracking.
     * Designed as a reusable (x, y, z, resourceBudget) volumetric template for future 3D flight / Riptide / Elytra.
     */
    private static void expandVolumetricAquatic3D(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Node cur, BlockPos curBlock,
        AquaticPhysics.AquaticProfile profile, BlockPos goal, double goalSurf,
        Capabilities caps, Set<BlockPos> avoided, double w, double h,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        int cx = cur.key.x();
        int cy = (int) Math.floor(cur.surfaceY + 0.05);
        int cz = cur.key.z();

        boolean curSubmerged = isWater(level, wv, curBlock) && !isWaterBreathPoint(level, wv, curBlock);
        boolean goalWantsDive = goalSurf < cur.surfaceY - 0.35 || isWater(level, wv, goal);

        // When skimming an open water surface toward a dry-bank goal, avoid diving under wide overwater buildings
        // unless already submerged (so exiting an overhang always remains possible) or goal itself requires diving.
        if (!curSubmerged && !goalWantsDive) {
            return;
        }

        // 6-connected 3D + 4 vertical-diagonal dive/ascend transitions
        int[][] deltas = {
            {0, 1, 0}, {0, -1, 0},
            {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1},
            {1, 1, 0}, {-1, 1, 0}, {0, 1, 1}, {0, 1, -1},
            {1, -1, 0}, {-1, -1, 0}, {0, -1, 1}, {0, -1, -1}
        };

        double hTicks = profile.horizontalSwimTicksPerBlock(true);
        double upTicks = profile.ascendTicksPerBlock();
        double downTicks = profile.descendTicksPerBlock();

        for (int[] d : deltas) {
            int nx = cx + d[0];
            int ny = cy + d[1];
            int nz = cz + d[2];
            if (ny <= level.getMinY() + 1 || ny >= level.getMaxY() - 2) continue;

            BlockPos targetPos = new BlockPos(nx, ny, nz);
            boolean targetIsWater = isWater(level, wv, targetPos);
            boolean verticalDown = (d[0] == 0 && d[2] == 0 && d[1] == -1);
            boolean targetIsDryClimb = !targetIsWater && verticalDown && isClimbable(level, wv, targetPos);
            boolean targetIsDryAirPocket = !targetIsWater && verticalDown && !targetIsDryClimb
                && !isDirectContactHazard(getState(level, wv, targetPos))
                && getState(level, wv, targetPos).getCollisionShape(level, targetPos).isEmpty()
                && getState(level, wv, targetPos).getFluidState().isEmpty();
            if (!targetIsWater && !targetIsDryClimb && !targetIsDryAirPocket) continue;
            BlockState targetSt = getState(level, wv, targetPos);
            if (isDirectContactHazard(targetSt)) continue;
            if (!hasEntityClearance(level, wv, nx + 0.5, ny, nz + 0.5, w, h, caps.botRef())) continue;

            // For vertical-diagonal moves, verify orthogonal corner is clear of solid walls
            if ((d[0] != 0 || d[2] != 0) && d[1] != 0) {
                if (!hasEntityClearance(level, wv, cx + 0.5, ny, cz + 0.5, w, h, caps.botRef())
                    && !hasEntityClearance(level, wv, nx + 0.5, cy, nz + 0.5, w, h, caps.botRef())) {
                    continue;
                }
            }

            boolean isBreathPoint = !targetIsWater || isWaterBreathPoint(level, wv, targetPos);
            double horizCost = (d[0] != 0 || d[2] != 0) ? hTicks : 0.0;
            double vertCost = d[1] > 0 ? upTicks : (d[1] < 0 ? downTicks : 0.0);
            double baseMoveTicks = (horizCost > 0.0 && vertCost > 0.0)
                ? Math.hypot(horizCost, vertCost)
                : (horizCost + vertCost);
            double moveTicks = baseMoveTicks;
            if (targetIsWater) {
                Vec3 tgtDrift = AquaticPhysics.sampleObservedFluidDrift(level, wv, targetPos, profile.depthStrider());
                if (tgtDrift.lengthSqr() > 1e-8) {
                    Vec3 deltaVec = new Vec3(d[0], d[1], d[2]);
                    double baseSpeed = deltaVec.length() / Math.max(0.5, baseMoveTicks);
                    double flowMoveTicks = AquaticPhysics.computeFlowAwareSwimTicks(baseSpeed, deltaVec, tgtDrift);
                    if (!Double.isFinite(flowMoveTicks)) {
                        // Allow last-resort vertical ascent only when already submerged seeking air; never route up waterfalls normally!
                        if (curSubmerged && d[0] == 0 && d[2] == 0 && d[1] > 0) {
                            moveTicks = 42.0;
                        } else {
                            continue;
                        }
                    } else {
                        moveTicks = flowMoveTicks;
                    }
                }
            }

            int nextAirTicks;
            if (profile.infiniteBreath() || isBreathPoint) {
                nextAirTicks = profile.maxBreathTicks();
            } else {
                nextAirTicks = cur.remainingAirTicks - (int) Math.ceil(moveTicks);
                // Enforce Round-Trip Oxygen Invariant on non-ascending moves; ALWAYS allow emergency upward ascent!
                if (d[1] <= 0) {
                    double depthAbove = estimateWaterDepthAbove(level, wv, targetPos);
                    if (nextAirTicks < profile.emergencyAscentMarginTicks(depthAbove)) {
                        continue;
                    }
                }
            }

            // Prefer surface swimming around obstacles over diving beneath ceilings when goal is dry/surface
            double ceilingDivePenalty = (!isBreathPoint && !goalWantsDive) ? 8.0 : 0.0;
            double stepCost = moveTicks + (d[1] < 0 ? 1.5 : 0.0) + ceilingDivePenalty;
            if (avoided.contains(targetPos)) stepCost += MovementPhysics.FAILED_WAYPOINT_PENALTY;
            StepType stepType = targetIsDryClimb
                ? StepType.CLIMB
                : (isBreathPoint && targetIsWater && d[1] == 0 ? StepType.SWIM_SURFACE : StepType.SWIM_3D);

            pushNeighbor(cur, nx, nz, ny, stepType, 0, false, FallMitigation.Strategy.NONE,
                null, null, -1, false, cur.usedMutation, nextAirTicks, stepCost, goal, goalSurf, open, bestG, closed);
        }
    }

    private static boolean isWaterBreathPoint(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        BlockState st = getState(level, wv, pos);
        if (st.is(Blocks.BUBBLE_COLUMN)) return true;
        if (!st.getFluidState().is(FluidTags.WATER)) {
            return st.getCollisionShape(level, pos).isEmpty();
        }
        BlockPos above = pos.above();
        BlockState aboveSt = getState(level, wv, above);
        return !aboveSt.getFluidState().is(FluidTags.WATER)
            && aboveSt.getCollisionShape(level, above).isEmpty();
    }

    private static double estimateWaterDepthAbove(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        BlockPos.MutableBlockPos mp = pos.mutable();
        for (int dy = 1; dy <= 16; dy++) {
            mp.set(pos.getX(), pos.getY() + dy, pos.getZ());
            if (wv != null && !wv.isKnownOrOpenSky(level, mp.getX(), mp.getY(), mp.getZ())) {
                return Math.max(dy + 4.0, 8.0);
            }
            BlockState st = getState(level, wv, mp);
            if (st.is(Blocks.BUBBLE_COLUMN)) return dy;
            if (!st.getFluidState().is(FluidTags.WATER)) {
                if (st.getCollisionShape(level, mp).isEmpty()) return dy;
                return Math.max(dy + 6.0, 10.0);
            }
        }
        return 16.0;
    }

    private static void expandClimb(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Node cur, BlockPos curBlock,
        BlockPos goal, double goalSurf, double w, double h,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        BlockPos up = curBlock.above();
        if (isClimbable(level, wv, up) || (isPassable(level, up) && hasEntityClearance(level, wv, cur.key.x() + 0.5, up.getY(), cur.key.z() + 0.5, w, h, null))) {
            pushNeighbor(cur, cur.key.x(), cur.key.z(), up.getY(), StepType.CLIMB, 0, false, FallMitigation.Strategy.NONE,
                null, -1, false, cur.usedMutation, MovementPhysics.LADDER_UP_ONE_COST, goal, goalSurf, open, bestG, closed);
        }
        BlockPos down = curBlock.below();
        if (isClimbable(level, wv, down) && hasEntityClearance(level, wv, cur.key.x() + 0.5, down.getY(), cur.key.z() + 0.5, w, h, null)) {
            pushNeighbor(cur, cur.key.x(), cur.key.z(), down.getY(), StepType.CLIMB, 0, false, FallMitigation.Strategy.NONE,
                null, -1, false, cur.usedMutation, MovementPhysics.LADDER_DOWN_ONE_COST, goal, goalSurf, open, bestG, closed);
        }
    }

    private static void expandParkour(
        ServerLevel level, Map<Long, IncrementalSearch.CachedColumn> cache, Node cur,
        int dx, int dz,
        BlockPos goal, double goalSurf, Capabilities caps, Set<BlockPos> avoided,
        double w, double h, double maxJumpUp, double jumpApex,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        SubjectiveWorldView wv = caps.worldView();
        int cx = cur.key.x();
        int cz = cur.key.z();

        BlockPos curBlock = BlockPos.containing(cx + 0.5, cur.surfaceY + 0.05, cz + 0.5);
        if (isWater(level, wv, curBlock)) return;

        // Full takeoff swept clearance from cur.surfaceY to jumpApex + h
        if (!hasSweptClearance(level, wv, cx + 0.5, cur.surfaceY + MIN_STEP_CLEARANCE,
            cur.surfaceY + jumpApex + h, cz + 0.5, w, caps.botRef())) {
            return;
        }

        boolean checkedRunup = false;
        boolean hasRunup = false;

        for (int gap = 1; gap <= 3; gap++) {
            int gapX = cx + dx * gap;
            int gapZ = cz + dz * gap;
            if (!hasSweptClearance(level, wv, gapX + 0.5, cur.surfaceY + 0.08,
                cur.surfaceY + jumpApex + h, gapZ + 0.5, w, caps.botRef())) {
                break;
            }
            if (!checkedRunup) {
                double backSurf = findBestSurfaceCached(level, wv, cache, cx - dx, cz - dz,
                    cur.surfaceY - 0.5, cur.surfaceY + 0.5, cur.surfaceY, w, h, caps.botRef());
                hasRunup = !Double.isNaN(backSurf) && Math.abs(backSurf - cur.surfaceY) <= 0.5;
                checkedRunup = true;
            }

            int lx = cx + dx * (gap + 1);
            int lz = cz + dz * (gap + 1);
            double[] landSurfaces = sampleColumnCached(level, wv, cache, lx, lz,
                (int) Math.floor(cur.surfaceY - 2.2), (int) Math.ceil(cur.surfaceY + maxJumpUp + 0.5), caps.botRef());

            for (double ly : landSurfaces) {
                double dy = ly - cur.surfaceY;
                int maxGapForDy = MovementPhysics.maxSafeParkourGap(dy, hasRunup, caps.jumpBoostLevel());
                if (gap > maxGapForDy) continue;

                BlockPos landPos = BlockPos.containing(lx + 0.5, ly + 0.05, lz + 0.5);
                BlockPos supportPos = BlockPos.containing(lx + 0.5, ly - 0.08, lz + 0.5);
                BlockState supportState = getState(level, wv, supportPos);
                MovementPhysics.SurfaceContract landContract = MovementPhysics.profileSupportSurface(level, supportPos, supportState, caps.botRef());

                if (isLethalUnmitigatedHazard(level, wv, landPos, supportState, landContract)) continue;
                if (landContract.isTransient() && visitedTransientEarlier(cur, lx, lz)) continue;

                // Full landing swept entry clearance up to jump arc arrival height!
                double arrivalTop = Math.max(ly, cur.surfaceY + 0.65) + h;
                if (!hasSweptClearance(level, wv, lx + 0.5, ly + MIN_STEP_CLEARANCE, arrivalTop, lz + 0.5, w, caps.botRef())) {
                    continue;
                }

                boolean needsRunup = (gap > MovementPhysics.maxSafeParkourGap(dy, false, caps.jumpBoostLevel()));
                double stepCost = MovementPhysics.SPRINT_ONE_BLOCK_COST * (gap + 1)
                    + MovementPhysics.PARKOUR_BASE_PENALTY + (needsRunup ? 4.0 : 0.0);
                if (avoided.contains(landPos)) stepCost += MovementPhysics.FAILED_WAYPOINT_PENALTY;

                pushNeighbor(cur, lx, lz, ly, StepType.SPRINT_JUMP, gap, needsRunup, FallMitigation.Strategy.NONE,
                    null, -1, landContract.isTransient(), cur.usedMutation, stepCost, goal, goalSurf, open, bestG, closed);
            }
        }
    }

    private static void pushNeighbor(
        Node cur, int nx, int nz, double ny, StepType type, int gapBlocks, boolean needsRunup,
        FallMitigation.Strategy fallStrat, @Nullable BlockPos mutatePos, int preferredSlot,
        boolean onTransient, boolean usedMutation, double stepCost,
        BlockPos goal, double goalSurf,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        pushNeighbor(cur, nx, nz, ny, type, gapBlocks, needsRunup, fallStrat, mutatePos, null,
            preferredSlot, onTransient, usedMutation, cur.remainingAirTicks, stepCost, goal, goalSurf, open, bestG, closed);
    }

    private static void pushNeighbor(
        Node cur, int nx, int nz, double ny, StepType type, int gapBlocks, boolean needsRunup,
        FallMitigation.Strategy fallStrat, @Nullable BlockPos mutatePos, @Nullable BlockPos secondaryMutatePos,
        int preferredSlot, boolean onTransient, boolean usedMutation, double stepCost,
        BlockPos goal, double goalSurf,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        pushNeighbor(cur, nx, nz, ny, type, gapBlocks, needsRunup, fallStrat, mutatePos, secondaryMutatePos,
            preferredSlot, onTransient, usedMutation, cur.remainingAirTicks, stepCost, goal, goalSurf, open, bestG, closed);
    }

    private static void pushNeighbor(
        Node cur, int nx, int nz, double ny, StepType type, int gapBlocks, boolean needsRunup,
        FallMitigation.Strategy fallStrat, @Nullable BlockPos mutatePos, @Nullable BlockPos secondaryMutatePos,
        int preferredSlot, boolean onTransient, boolean usedMutation, int remainingAirTicks, double stepCost,
        BlockPos goal, double goalSurf,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        NodeKey nk = new NodeKey(nx, nz, quantizeY(ny));
        if (closed.contains(nk)) return;
        double ng = cur.g + stepCost;
        Double prev = bestG.get(nk);
        if (prev != null && ng >= prev) return;
        bestG.put(nk, ng);
        double h = heuristic(nx, ny, nz, goal.getX(), goalSurf, goal.getZ());
        int nextVirtualBlocks = cur.virtualBlocksUsed
            + ((type == StepType.VERTICAL_PILLAR || type == StepType.PLACE_BRIDGE || type == StepType.MINE_CEILING_PILLAR) ? 1 : 0);
        open.add(new Node(nk, ny, type, gapBlocks, needsRunup, fallStrat, mutatePos, secondaryMutatePos,
            preferredSlot, onTransient, usedMutation, remainingAirTicks, nextVirtualBlocks, cur, ng, ng + h));
    }

    /** Zero-baseline exponential anthropic penalty: 0 in pure wilderness (phi=0), steep near player builds. */
    static double miningAnthroPenalty(double phi) {
        return 24.0 * (Math.exp(5.0 * Math.max(0.0, phi)) - 1.0);
    }

    private static double heuristic(int x, double y, int z, int gx, double gy, int gz) {
        double dx = Math.abs(gx - x);
        double dz = Math.abs(gz - z);
        double horiz = (Math.min(dx, dz) * MovementPhysics.DIAGONAL_FACTOR + Math.abs(dx - dz))
            * MovementPhysics.HEURISTIC_BASE_COST;
        double dy = gy - y;
        double vert = (dy > 0.0)
            ? dy * MovementPhysics.JUMP_ONE_BLOCK_COST
            : Math.max(MovementPhysics.fallCost(-dy), (-dy) * 5.2);
        return (horiz + vert) * MovementPhysics.HEURISTIC_GREEDY_WEIGHT;
    }

    private static boolean isVerticalDropShaftClear(
        ServerLevel level, @Nullable SubjectiveWorldView wv, int x, int z, double fromY, double toY,
        double w, double h, @Nullable AgentPlayer bot
    ) {
        return hasSweptClearance(level, wv, x + 0.5, toY + MIN_STEP_CLEARANCE, fromY + h, z + 0.5, w, bot);
    }

    private static double distSq(int x, double y, int z, int gx, double gy, int gz) {
        double dx = gx - x;
        double dy = gy - y;
        double dz = gz - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static List<PathStep> reconstruct(Node end) {
        List<PathStep> list = new ArrayList<>();
        Node cur = end;
        while (cur != null && cur.parent != null) {
            BlockPos bp = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY + 0.05, cur.key.z() + 0.5);
            list.add(new PathStep(bp, cur.surfaceY, cur.stepType, cur.gapBlocks, cur.needsRunup,
                cur.fallStrategy, cur.mutatePos, cur.secondaryMutatePos, cur.preferredSlot));
            cur = cur.parent;
        }
        Collections.reverse(list);
        return list;
    }

    // ===== Clearance-Verified Column Surface Sampling =====

    /** Unified per-(x,z) column surface cache (expands vertical span on demand with +-4 padding to eliminate rescan churn). */
    private static double[] sampleColumnCached(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Map<Long, IncrementalSearch.CachedColumn> cache,
        int x, int z, int minY, int maxY, @Nullable AgentPlayer bot
    ) {
        long k = colXZKey(x, z);
        IncrementalSearch.CachedColumn existing = cache.get(k);
        if (existing != null && minY >= existing.minY() && maxY <= existing.maxY()) {
            return existing.surfaces();
        }
        int newMin = existing != null ? Math.min(existing.minY(), minY - 4) : (minY - 4);
        int newMax = existing != null ? Math.max(existing.maxY(), maxY + 4) : (maxY + 4);
        double[] sampled = sampleColumnSurfaces(level, wv, x, z, newMin, newMax, bot);
        cache.put(k, new IncrementalSearch.CachedColumn(newMin, newMax, sampled));
        return sampled;
    }

    /**
     * FIXED P0 SLAB BUG: Always verifies hasEntityClearance before accepting a cached surface,
     * so buried floors beneath stacked half-slabs are NEVER mistaken for walkable surfaces!
     */
    private static double findBestSurfaceCached(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Map<Long, IncrementalSearch.CachedColumn> cache,
        int x, int z, double minY, double maxY, double refY, double w, double h, @Nullable AgentPlayer bot
    ) {
        double[] surfs = sampleColumnCached(level, wv, cache, x, z, (int) Math.floor(minY) - 1, (int) Math.ceil(maxY) + 1, bot);
        double best = Double.NaN;
        double bestDiff = Double.POSITIVE_INFINITY;
        for (double s : surfs) {
            if (s < minY || s > maxY) continue;
            if (!hasEntityClearance(level, wv, x + 0.5, s, z + 0.5, w, h, bot)) continue;
            double diff = Math.abs(s - refY);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    public static double[] sampleColumnSurfaces(ServerLevel level, int x, int z, int minBlockY, int maxBlockY) {
        return sampleColumnSurfaces(level, null, x, z, minBlockY, maxBlockY, null);
    }

    public static double[] sampleColumnSurfaces(
        ServerLevel level, @Nullable SubjectiveWorldView wv, int x, int z,
        int minBlockY, int maxBlockY, @Nullable AgentPlayer bot
    ) {
        int clampedMin = Math.max(level.getMinY() + 1, minBlockY);
        int clampedMax = Math.min(level.getMaxY() - 2, maxBlockY);
        List<Double> out = new ArrayList<>(6);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos(x, clampedMin, z);
        for (int y = clampedMin; y <= clampedMax; y++) {
            mp.setY(y);
            BlockState st = getState(level, wv, mp);
            if (isClimbable(level, wv, mp)) {
                addUniqueSurface(out, y);
                continue;
            }
            if (isWater(level, wv, mp)) {
                // Emit ONLY truly breathable open water surfaces in 2D column sampling
                // (water beneath solid building floors/overhangs is NOT a surface -> handled by 3D SWIM_3D!)
                if (isBreathableWaterSurface(level, wv, mp)) {
                    addUniqueSurface(out, y);
                }
                continue;
            }
            if (st.isAir() || isInteractiveDoorOrGate(level, wv, mp, bot)) continue;
            // Powder Snow counts as a surface ONLY when wearing Leather Boots
            if (st.is(Blocks.POWDER_SNOW)) {
                if (bot != null && bot.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS)) {
                    addUniqueSurface(out, y + 1.0);
                }
                continue;
            }
            // Note: Magma Block IS sampled here because SurfaceContract safely sneaks across it!
            if (isDirectContactHazard(st)) continue;

            MovementPhysics.SurfaceContract contract = MovementPhysics.profileSupportSurface(level, mp, st, bot);
            if (!contract.passableSupport()) continue;

            VoxelShape shape = st.getCollisionShape(level, mp);
            if (shape.isEmpty()) continue;
            if (Block.isShapeFullBlock(shape)) {
                addUniqueSurface(out, y + 1.0);
                continue;
            }
            for (AABB box : shape.toAabbs()) {
                double spanX = box.maxX - box.minX;
                double spanZ = box.maxZ - box.minZ;
                if (spanX < MIN_SUPPORT_SPAN || spanZ < MIN_SUPPORT_SPAN) continue;
                addUniqueSurface(out, y + box.maxY);
            }
        }
        if (out.isEmpty()) return new double[0];
        double[] arr = new double[out.size()];
        for (int i = 0; i < out.size(); i++) arr[i] = out.get(i);
        return arr;
    }

    private static void addUniqueSurface(List<Double> list, double y) {
        for (double prev : list) {
            if (Math.abs(prev - y) < 0.05) return;
        }
        list.add(y);
    }

    public static double findBestSurfaceInColumn(ServerLevel level, int x, int z, double minY, double maxY, double refY) {
        return findBestSurfaceInColumn(level, null, x, z, minY, maxY, refY, null);
    }

    public static double findBestSurfaceInColumn(
        ServerLevel level, @Nullable SubjectiveWorldView wv,
        int x, int z, double minY, double maxY, double refY, @Nullable AgentPlayer bot
    ) {
        double[] surfs = sampleColumnSurfaces(level, wv, x, z, (int) Math.floor(minY) - 1, (int) Math.ceil(maxY) + 1, bot);
        double best = Double.NaN;
        double bestDiff = Double.POSITIVE_INFINITY;
        double w = MovementPhysics.entityWidth();
        double h = MovementPhysics.entityHeight();
        for (double s : surfs) {
            if (s < minY || s > maxY) continue;
            if (!hasEntityClearance(level, wv, x + 0.5, s, z + 0.5, w, h, bot)) continue;
            double diff = Math.abs(s - refY);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    public static boolean hasEntityClearance(ServerLevel level, double cx, double footY, double cz, double width, double height) {
        return hasEntityClearance(level, null, cx, footY, cz, width, height, null);
    }

    public static boolean hasEntityClearance(
        ServerLevel level, @Nullable SubjectiveWorldView wv,
        double cx, double footY, double cz, double width, double height, @Nullable AgentPlayer bot
    ) {
        return hasSweptClearance(level, wv, cx, footY + MIN_STEP_CLEARANCE, footY + height, cz, width, bot);
    }

    /** Continuous Swept-Volume Union AABB collision check across [minY, maxY] using SubjectiveWorldView. */
    public static boolean hasSweptClearance(
        ServerLevel level, @Nullable SubjectiveWorldView wv,
        double cx, double minY, double maxY, double cz, double width, @Nullable AgentPlayer bot
    ) {
        double half = width * 0.5 - 0.01;
        AABB entityBox = new AABB(cx - half, minY, cz - half, cx + half, maxY, cz + half);
        int minX = (int) Math.floor(entityBox.minX);
        int maxX = (int) Math.floor(entityBox.maxX);
        int by0 = (int) Math.floor(entityBox.minY);
        int by1 = (int) Math.floor(entityBox.maxY);
        int minZ = (int) Math.floor(entityBox.minZ);
        int maxZ = (int) Math.floor(entityBox.maxZ);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int y = by0; y <= by1; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    mp.set(x, y, z);
                    BlockState state = getState(level, wv, mp);
                    if (state.isAir()) continue;
                    if (state.getFluidState().is(FluidTags.LAVA)) return false;
                    if (state.is(Blocks.POWDER_SNOW)
                        && (bot == null || !bot.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS))) {
                        return false;
                    }
                    if (isInteractiveDoorOrGate(level, wv, mp, bot) || isClimbable(level, wv, mp)) continue;
                    if (isHandOpenableTrapdoor(state) && state.getValue(TrapDoorBlock.OPEN)) continue;
                    VoxelShape shape = state.getCollisionShape(level, mp);
                    if (shape.isEmpty()) continue;
                    // Fast-path full cubes: avoids allocating ArrayList<AABB> + bb.move() on >90% of terrain blocks!
                    if (Block.isShapeFullBlock(shape)) {
                        if (entityBox.minX < x + 1.0 && entityBox.maxX > x
                            && entityBox.minY < y + 1.0 && entityBox.maxY > y
                            && entityBox.minZ < z + 1.0 && entityBox.maxZ > z) {
                            return false;
                        }
                        continue;
                    }
                    for (AABB bb : shape.toAabbs()) {
                        if (bb.move(x, y, z).intersects(entityBox)) return false;
                    }
                }
            }
        }
        return true;
    }

    public static boolean hasJumpHeadClearance(ServerLevel level, BlockPos pos) {
        double h = MovementPhysics.entityHeight();
        return hasSweptClearance(level, null, pos.getX() + 0.5, pos.getY() + MIN_STEP_CLEARANCE,
            pos.getY() + MovementPhysics.jumpApexHeight(0) + h, pos.getZ() + 0.5, MovementPhysics.entityWidth(), null);
    }

    public static double getSupportHeight(ServerLevel level, BlockPos pos) {
        VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
        return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
    }

    public static boolean isLowWalkableBlock(ServerLevel level, BlockPos pos) {
        double h = getSupportHeight(level, pos);
        return h > 0.0 && h <= MAX_AUTO_STEP;
    }

    public static boolean isStandable(ServerLevel level, BlockPos pos, boolean allowFly) {
        if (allowFly) return isPassable(level, pos);
        double surf = findBestSurfaceInColumn(level, pos.getX(), pos.getZ(), pos.getY() - 0.5, pos.getY() + 0.5, pos.getY());
        if (Double.isNaN(surf)) return false;
        BlockPos support = BlockPos.containing(pos.getX() + 0.5, surf - 0.08, pos.getZ() + 0.5);
        MovementPhysics.SurfaceContract c = MovementPhysics.profileSupportSurface(level, support, level.getBlockState(support), null);
        return !c.isTransient(); // findBestSurfaceInColumn already verified hasEntityClearance!
    }

    public static boolean isTallBarrier(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.getBlock() instanceof FenceBlock || st.getBlock() instanceof WallBlock;
    }

    public static boolean isPassable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.getFluidState().is(FluidTags.LAVA)) return false;
        if (st.isAir() || isInteractiveDoorOrGate(level, pos)) return true;
        return st.getCollisionShape(level, pos).isEmpty();
    }

    public static boolean isFullSolidTop(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).isFaceSturdy(level, pos, Direction.UP);
    }

    public static boolean isFullFlatBlock(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).isCollisionShapeFullBlock(level, pos);
    }

    public static boolean hasAdjacentSolidSupport(ServerLevel level, BlockPos pos) {
        return hasAdjacentSolidSupport(level, null, pos);
    }

    public static boolean hasAdjacentSolidSupport(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            BlockPos adj = pos.relative(dir);
            if (!getState(level, wv, adj).getCollisionShape(level, adj).isEmpty()) return true;
        }
        return false;
    }

    public static boolean hasRideableVehicleAt(ServerLevel level, BlockPos pos) {
        return !level.getEntitiesOfClass(AbstractBoat.class, new AABB(pos).inflate(1.0), b -> b.isAlive()).isEmpty();
    }

    public static boolean isHandOpenableTrapdoor(BlockState state) {
        return state.getBlock() instanceof TrapDoorBlock && !state.is(Blocks.IRON_TRAPDOOR);
    }

    public static boolean isInteractiveDoorOrGate(ServerLevel level, BlockPos pos) {
        return isInteractiveDoorOrGate(level, null, pos, null);
    }

    public static boolean isInteractiveDoorOrGate(
        ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos, @Nullable AgentPlayer bot
    ) {
        BlockState st = getState(level, wv, pos);
        if (st.getBlock() instanceof DoorBlock && !st.is(Blocks.IRON_DOOR)) {
            return bot == null || CompatBridge.canUseDoorInClaim(bot, pos);
        }
        if (st.getBlock() instanceof FenceGateBlock) {
            return bot == null || CompatBridge.canUseDoorInClaim(bot, pos);
        }
        return false;
    }

    public static boolean isClimbable(ServerLevel level, BlockPos pos) {
        return isClimbable(level, null, pos);
    }

    public static boolean isClimbable(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return getState(level, wv, pos).is(BlockTags.CLIMBABLE);
    }

    public static boolean isWater(ServerLevel level, BlockPos pos) {
        return isWater(level, null, pos);
    }

    public static boolean isWater(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return getState(level, wv, pos).getFluidState().is(FluidTags.WATER);
    }

    /**
     * True ONLY when {@code pos} is water with genuinely breathable non-solid dry air directly above it.
     * Water directly beneath a solid overwater building floor/dock/ice sheet returns {@code false}!
     */
    public static boolean isBreathableWaterSurface(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        if (!isWater(level, wv, pos)) return false;
        BlockPos above = pos.above();
        BlockState aboveSt = getState(level, wv, above);
        return !aboveSt.getFluidState().is(FluidTags.WATER)
            && !isDirectContactHazard(aboveSt)
            && aboveSt.getCollisionShape(level, above).isEmpty();
    }

    public static boolean isAquaticStep(StepType type) {
        return type == StepType.SWIM || type == StepType.SWIM_SURFACE
            || type == StepType.SWIM_3D || type == StepType.SWIM_EXIT;
    }

    private static boolean isDirectContactHazard(BlockState st) {
        if (st.getFluidState().is(FluidTags.LAVA)) return true;
        return st.is(Blocks.FIRE) || st.is(Blocks.SOUL_FIRE) || st.is(Blocks.CACTUS)
            || st.is(Blocks.CAMPFIRE) || st.is(Blocks.SOUL_CAMPFIRE)
            || st.is(Blocks.WITHER_ROSE) || st.is(Blocks.SWEET_BERRY_BUSH);
    }

    private static boolean isLethalUnmitigatedHazard(
        ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos landPos,
        BlockState supportState, MovementPhysics.SurfaceContract contract
    ) {
        if (!contract.passableSupport()) return true;
        BlockState at = getState(level, wv, landPos);
        if (isDirectContactHazard(at) || isDirectContactHazard(supportState)) return true;
        if (at.is(Blocks.POWDER_SNOW) && !contract.passableSupport()) return true;
        return false;
    }

    public static boolean isHazard(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (isDirectContactHazard(st)) return true;
        return st.getBlock() instanceof MagmaBlock || st.is(Blocks.POWDER_SNOW);
    }

    public static double specialBlockPenalty(ServerLevel level, BlockPos pos) {
        BlockState below = level.getBlockState(pos.below());
        float sf = Math.max(0.2f, below.getBlock().getSpeedFactor());
        double penalty = (sf < 0.99f) ? (MovementPhysics.WALK_ONE_BLOCK_COST / sf - MovementPhysics.WALK_ONE_BLOCK_COST) : 0.0;
        if (level.getBlockState(pos).is(Blocks.COBWEB)) penalty += 22.0;
        return penalty;
    }
}
