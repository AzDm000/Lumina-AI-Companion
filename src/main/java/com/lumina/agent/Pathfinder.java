package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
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
        SAFE_DROP_FALL,
        WATER_DROP,
        MLG_WATER,
        MLG_BOAT,
        MLG_ITEM,
        VEHICLE_DROP,
        PLACE_BRIDGE,     // Conservative horizontal sneak-bridge
        VERTICAL_PILLAR,  // Grounded vertical jump-place (supports slab-on-slab leveling -> full block)
        MINE_THROUGH,     // Safe progressive block mining through low-anthropic obstacle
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
        int preferredHotbarSlot
    ) {
        public PathStep(BlockPos pos, StepType type) {
            this(pos, pos.getY(), type, 0, false, FallMitigation.Strategy.NONE, null, -1);
        }

        public PathStep(BlockPos pos, double surfaceY, StepType type) {
            this(pos, surfaceY, type, 0, false, FallMitigation.Strategy.NONE, null, -1);
        }

        public PathStep(BlockPos pos, double surfaceY, StepType type, int gapBlocks, boolean needsRunup, FallMitigation.Strategy fallStrategy) {
            this(pos, surfaceY, type, gapBlocks, needsRunup, fallStrategy, null, -1);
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

    private static final int TIER0_MAX_NODES = 1100;
    private static final int TIER1_MAX_NODES = 750;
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
        final int preferredSlot;
        final boolean onTransient;
        final boolean usedMutation;
        final Node parent;
        final double g;
        final double f;

        Node(
            NodeKey key, double surfaceY, StepType stepType, int gapBlocks, boolean needsRunup,
            FallMitigation.Strategy fallStrategy, @Nullable BlockPos mutatePos, int preferredSlot,
            boolean onTransient, boolean usedMutation, Node parent, double g, double f
        ) {
            this.key = key;
            this.surfaceY = surfaceY;
            this.stepType = stepType;
            this.gapBlocks = gapBlocks;
            this.needsRunup = needsRunup;
            this.fallStrategy = fallStrategy;
            this.mutatePos = mutatePos;
            this.preferredSlot = preferredSlot;
            this.onTransient = onTransient;
            this.usedMutation = usedMutation;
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
        private final BlockPos goal;
        private final double closeEnough;
        private final Capabilities fullCaps;
        private final Set<BlockPos> avoided;

        private boolean inTier1 = false;
        private boolean finished = false;
        private List<PathStep> result = Collections.emptyList();

        private Capabilities activeCaps;
        private int nodeLimit;
        private int expanded = 0;
        private double goalSurf;
        private final Map<Long, double[]> columnCache = new HashMap<>(256);
        private final PriorityQueue<Node> open = new PriorityQueue<>();
        private final Map<NodeKey, Double> bestG = new HashMap<>(512);
        private final Set<NodeKey> closed = new HashSet<>(512);
        private Node startNode;
        private Node bestClosest;
        private double bestClosestScore;
        private Node bestFrontier;
        private double bestFrontierF = Double.POSITIVE_INFINITY;
        private List<PathStep> tier0BestPartial = Collections.emptyList();
        private double tier0BestDistSq = Double.POSITIVE_INFINITY;

        public IncrementalSearch(
            ServerLevel level, double startX, double startY, double startZ,
            BlockPos goal, double closeEnough, Capabilities caps, Set<BlockPos> avoided
        ) {
            this.level = level;
            this.startX = startX;
            this.startY = startY;
            this.startZ = startZ;
            this.goal = goal;
            this.closeEnough = closeEnough;
            this.fullCaps = caps;
            this.avoided = avoided != null ? avoided : Collections.emptySet();
            initPhase(false);
        }

        private void initPhase(boolean tier1) {
            this.inTier1 = tier1;
            this.activeCaps = tier1 ? fullCaps : fullCaps.asPureLocomotion();
            this.nodeLimit = tier1 ? TIER1_MAX_NODES : TIER0_MAX_NODES;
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
                sx, sz, startY - 1.5, startY + 1.0, startY, w, h);
            if (Double.isNaN(startSurf)) startSurf = startY;

            this.goalSurf = findBestSurfaceCached(level, activeCaps.worldView(), columnCache,
                goal.getX(), goal.getZ(), goal.getY() - 2.0, goal.getY() + 2.0, goal.getY(), w, h);
            if (Double.isNaN(this.goalSurf)) this.goalSurf = goal.getY();

            NodeKey startKey = new NodeKey(sx, sz, quantizeY(startSurf));
            double startH = heuristic(sx, startSurf, sz, goal.getX(), goalSurf, goal.getZ());
            this.startNode = new Node(startKey, startSurf, StepType.WALK, 0, false,
                FallMitigation.Strategy.NONE, null, -1, false, false, null, 0.0, startH);
            this.open.add(startNode);
            this.bestG.put(startKey, 0.0);
            this.bestClosest = startNode;
            this.bestClosestScore = distSq(sx, startSurf, sz, goal.getX(), goalSurf, goal.getZ());
        }

        public boolean isFinished() {
            return finished;
        }

        public List<PathStep> getResult() {
            return result;
        }

        public BlockPos getGoal() {
            return goal;
        }

        /** Advances A* within strict frame budget (default 2.0ms & 180 nodes) so server MSPT never spikes! */
        public boolean step(double budgetMs, int maxNodesThisTick) {
            if (finished) return true;
            long deadlineNs = System.nanoTime() + (long) (budgetMs * 1_000_000.0);
            double w = MovementPhysics.entityWidth();
            double h = MovementPhysics.entityHeight();
            double closeSq = closeEnough * closeEnough;
            int nodesThisCall = 0;

            while (!open.isEmpty() && expanded < nodeLimit && nodesThisCall < maxNodesThisTick) {
                if ((nodesThisCall & 3) == 3 && System.nanoTime() >= deadlineNs) {
                    return false; // Yield cleanly to next server tick!
                }
                Node cur = open.poll();
                if (!closed.add(cur.key)) continue;
                expanded++;
                nodesThisCall++;

                double dSq = distSq(cur.key.x(), cur.surfaceY, cur.key.z(), goal.getX(), goalSurf, goal.getZ());
                // Never halt on a transient surface (Big Dripleaf)!
                if (!cur.onTransient) {
                    if (dSq < bestClosestScore) {
                        bestClosestScore = dSq;
                        bestClosest = cur;
                    }
                    if (dSq <= closeSq) {
                        result = reconstruct(cur);
                        finished = true;
                        return true;
                    }
                }

                // Frontier-Horizon Fog-of-War check: do not expand blind cave/indoor rooms behind unseen walls!
                SubjectiveWorldView wv = activeCaps.worldView();
                if (wv != null && cur != startNode
                    && !wv.isKnownOrOpenSky(level, cur.key.x(), (int) Math.floor(cur.surfaceY), cur.key.z())) {
                    if (!cur.onTransient && cur.f < bestFrontierF) {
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

                // 1. Cardinal Neighbors
                for (int[] d : CARDINAL_DIRS) {
                    expandCardinal(level, columnCache, cur, curContract, cur.key.x() + d[0], cur.key.z() + d[1],
                        d[0], d[1], goal, goalSurf, activeCaps, avoided, w, h, maxJumpUp, jumpApex, open, bestG, closed);
                }

                // 2. Diagonal Neighbors
                for (int[] d : DIAGONAL_DIRS) {
                    expandDiagonal(level, columnCache, cur, curContract, cur.key.x() + d[0], cur.key.z() + d[1],
                        d[0], d[1], goal, goalSurf, activeCaps, avoided, w, h, open, bestG, closed);
                }

                // 3. Climbable vertical movement
                BlockPos curBlock = BlockPos.containing(cur.key.x() + 0.5, cur.surfaceY + 0.05, cur.key.z() + 0.5);
                if (isClimbable(level, wv, curBlock) || isClimbable(level, wv, curBlock.below())) {
                    expandClimb(level, wv, cur, curBlock, goal, goalSurf, w, h, open, bestG, closed);
                }

                // 4. Parkour (1..3 block gaps) — forbidden off transient/low-jump blocks
                if (activeCaps.allowParkour() && !cur.onTransient && curContract.jumpFactor() >= 0.9f) {
                    for (int[] d : CARDINAL_DIRS) {
                        expandParkour(level, columnCache, cur, d[0], d[1], goal, goalSurf, activeCaps, avoided,
                            w, h, maxJumpUp, jumpApex, open, bestG, closed);
                    }
                }

                // 5. Tier 1 Grounded Vertical Pillaring (emerges adjacent-column follow pillaring, zero TAS air stairs!)
                if (inTier1 && activeCaps.canPillar() && activeCaps.botRef() != null && !cur.onTransient
                    && goalSurf > cur.surfaceY + 1.1) {
                    expandVerticalPillar(level, cur, curBlock, goal, goalSurf, activeCaps, open, bestG, closed);
                }
            }

            // Phase exhausted: check if Frontier Portal provides a clean exploratory route
            if (bestFrontier != null && bestFrontier != startNode) {
                result = reconstruct(bestFrontier);
                finished = true;
                return true;
            }

            // If Tier 0 failed to reach goal and world-mutation capabilities are available, escalate to Tier 1!
            boolean hasMutationCaps = fullCaps.canBridge() || fullCaps.canPillar() || fullCaps.canMineObstacle();
            if (!inTier1 && hasMutationCaps) {
                if (bestClosest != null && bestClosest != startNode) {
                    tier0BestPartial = reconstruct(bestClosest);
                    tier0BestDistSq = bestClosestScore;
                }
                initPhase(true);
                return false; // Run Tier 1 on next budget slice
            }

            // Finalize best partial fallback between Tier 0 and Tier 1
            if (bestClosest != null && bestClosest != startNode && bestClosestScore < tier0BestDistSq - 1.0) {
                result = reconstruct(bestClosest);
            } else {
                result = tier0BestPartial;
            }
            finished = true;
            return true;
        }
    }

    private Pathfinder() {}

    public static int quantizeY(double y) {
        return (int) Math.round(y * 16.0);
    }

    private static long colKey(int x, int z, int minY, int maxY) {
        return (((long) x & 0x3FFFFFL) << 42) | (((long) z & 0x3FFFFFL) << 20)
            | (((long) (minY + 1024) & 0x3FFL) << 10) | ((long) (maxY + 1024) & 0x3FFL);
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

    private static void expandCardinal(
        ServerLevel level, Map<Long, double[]> cache, Node cur, MovementPhysics.SurfaceContract curContract,
        int nx, int nz, int dx, int dz,
        BlockPos goal, double goalSurf, Capabilities caps, Set<BlockPos> avoided,
        double w, double h, double maxJumpUp, double jumpApex,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        SubjectiveWorldView wv = caps.worldView();
        int minScanY = (int) Math.floor(cur.surfaceY - MAX_DROP_SCAN);
        int maxScanY = (int) Math.ceil(cur.surfaceY + maxJumpUp + 1.0);
        double[] surfaces = sampleColumnCached(level, wv, cache, nx, nz, minScanY, maxScanY, caps.botRef());

        boolean foundAnyWalkableSurface = false;
        long nowMs = System.currentTimeMillis();

        for (double ny : surfaces) {
            double dy = ny - cur.surfaceY;
            if (dy > maxJumpUp || dy < -MAX_DROP_SCAN) continue;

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

            if (isWater(level, wv, landPos)) {
                type = (dy < -3.0) ? StepType.WATER_DROP : StepType.SWIM;
                stepCost = (dy < -3.0) ? MovementPhysics.WALK_OFF_BLOCK_COST + MovementPhysics.fallCost(-dy)
                    : MovementPhysics.WALK_ONE_IN_WATER_COST;
            } else if (dy > MAX_AUTO_STEP) {
                // Continuous Swept-Volume Jump Verification:
                // 1) Takeoff column swept from cur.surfaceY to cur.surfaceY + jumpApex + h
                double peakFootY = Math.max(ny, cur.surfaceY + jumpApex);
                if (!hasSweptClearance(level, wv, cur.key.x() + 0.5, cur.surfaceY + MIN_STEP_CLEARANCE,
                    peakFootY + h, cur.key.z() + 0.5, w, caps.botRef())) {
                    continue;
                }
                // 2) Destination column entry swept from [ny, peakFootY + h] (catches top-slab overhang above step!)
                if (!hasSweptClearance(level, wv, nx + 0.5, ny + MIN_STEP_CLEARANCE,
                    peakFootY + h, nz + 0.5, w, caps.botRef())) {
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
            pushNeighbor(cur, nx, nz, ny, type, 0, false, fallStrat, null, -1,
                landContract.isTransient(), cur.usedMutation, stepCost, goal, goalSurf, open, bestG, closed);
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

        // Tier 1 Safe Obstacle Mining (leaves/natural dirt blocking trapped bot; NEVER player walls!)
        if (!foundAnyWalkableSurface && caps.canMineObstacle() && caps.botRef() != null && !cur.onTransient) {
            BlockPos frontFeet = BlockPos.containing(nx + 0.5, cur.surfaceY + 0.05, nz + 0.5);
            BlockState obstacle = getState(level, wv, frontFeet);
            BlockState belowFront = getState(level, wv, frontFeet.below());
            BlockState aboveFront = getState(level, wv, frontFeet.above());
            if (!obstacle.isAir()
                && aboveFront.getCollisionShape(level, frontFeet.above()).isEmpty()
                && !belowFront.getCollisionShape(level, frontFeet.below()).isEmpty()
                && !isHazard(level, frontFeet.below())
                && !SensitiveAuditManager.isProtectedFromAutonomousBreak(level, caps.botRef(), frontFeet, obstacle)) {
                double phi = wv != null ? wv.sampleAnthropicPotential(level, frontFeet) : 0.0;
                if (phi < 0.42) { // Hard social norm gate: never smash through player matchbox walls!
                    MovementPhysics.MiningOption mine = MovementPhysics.evaluateBestMiningTool(caps.botRef(), level, frontFeet, obstacle);
                    if (mine.mineTicks() <= 90) {
                        double startup = cur.usedMutation ? 0.0 : MovementPhysics.MUTATION_MODE_STARTUP_PENALTY;
                        double anthroPenalty = 24.0 * Math.exp(5.0 * phi);
                        double ny = frontFeet.getY();
                        double stepCost = startup + mine.mineTicks() + MovementPhysics.WALK_ONE_BLOCK_COST + anthroPenalty;
                        pushNeighbor(cur, nx, nz, ny, StepType.MINE_THROUGH, 0, false, FallMitigation.Strategy.NONE,
                            frontFeet.immutable(), mine.bestToolSlot(), false, true, stepCost, goal, goalSurf, open, bestG, closed);
                    }
                }
            }
        }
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

        MovementPhysics.PillarPlacementOption opt = MovementPhysics.selectBestPillarOption(
            level, bot, curBlock, cur.surfaceY, caps.returnProbability()
        );
        if (opt == null) return;

        double startup = cur.usedMutation ? 0.0 : MovementPhysics.MUTATION_MODE_STARTUP_PENALTY;
        double anthroPenalty = 10.0 * Math.exp(4.2 * phi);
        // Bonus when pillaring directly adjacent to an existing column/wall (emerges adjacent-column follow pillaring!)
        boolean hasAdjacentColumn = hasAdjacentSolidSupport(level, wv, opt.placePos().above());
        double supportBonus = hasAdjacentColumn ? -4.5 : 0.0;

        double stepCost = Math.max(8.0, startup + opt.totalTickCost() + anthroPenalty + supportBonus);
        pushNeighbor(cur, cur.key.x(), cur.key.z(), opt.newSurfaceY(), StepType.VERTICAL_PILLAR,
            0, false, FallMitigation.Strategy.NONE, opt.placePos(), opt.inventorySlot(),
            false, true, stepCost, goal, goalSurf, open, bestG, closed);
    }

    private static void expandDiagonal(
        ServerLevel level, Map<Long, double[]> cache, Node cur, MovementPhysics.SurfaceContract curContract,
        int nx, int nz, int dx, int dz,
        BlockPos goal, double goalSurf, Capabilities caps, Set<BlockPos> avoided,
        double w, double h,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        SubjectiveWorldView wv = caps.worldView();
        int cx = cur.key.x();
        int cz = cur.key.z();
        double ny = findBestSurfaceCached(level, wv, cache, nx, nz, cur.surfaceY - 1.5, cur.surfaceY + MAX_AUTO_STEP, cur.surfaceY, w, h);
        if (Double.isNaN(ny)) return;
        double dy = ny - cur.surfaceY;
        if (dy > MAX_AUTO_STEP || dy < -1.5) return;

        BlockPos landPos = BlockPos.containing(nx + 0.5, ny + 0.05, nz + 0.5);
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
            double shSurf = findBestSurfaceCached(level, wv, cache, sh[0], sh[1], checkY - 3.0, checkY + 0.5, checkY, w, h);
            if (Double.isNaN(shSurf)) return;
        }

        boolean door = isInteractiveDoorOrGate(level, wv, landPos, caps.botRef());
        StepType stepType = door ? StepType.OPEN_DOOR
            : (landContract.isTransient() ? StepType.TRANSIT_SPRINT
            : (landContract.requiresSneak() ? StepType.SNEAK_WALK : StepType.DIAGONAL));
        double base = landContract.requiresSneak() ? MovementPhysics.SNEAK_ONE_BLOCK_COST
            : (MovementPhysics.SPRINT_ONE_BLOCK_COST / landContract.speedFactor());
        double stepCost = base * MovementPhysics.DIAGONAL_FACTOR
            + (door ? MovementPhysics.DOOR_INTERACT_PENALTY : 0.0);
        if (avoided.contains(landPos)) stepCost += MovementPhysics.FAILED_WAYPOINT_PENALTY;
        pushNeighbor(cur, nx, nz, ny, stepType, 0, false, FallMitigation.Strategy.NONE, null, -1,
            landContract.isTransient(), cur.usedMutation, stepCost, goal, goalSurf, open, bestG, closed);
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
        ServerLevel level, Map<Long, double[]> cache, Node cur,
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

        double backSurf = findBestSurfaceCached(level, wv, cache, cx - dx, cz - dz, cur.surfaceY - 0.5, cur.surfaceY + 0.5, cur.surfaceY, w, h);
        boolean hasRunup = !Double.isNaN(backSurf) && Math.abs(backSurf - cur.surfaceY) <= 0.5;

        for (int gap = 1; gap <= 3; gap++) {
            int gapX = cx + dx * gap;
            int gapZ = cz + dz * gap;
            if (!hasSweptClearance(level, wv, gapX + 0.5, cur.surfaceY + 0.08,
                cur.surfaceY + jumpApex + h, gapZ + 0.5, w, caps.botRef())) {
                break;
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
        NodeKey nk = new NodeKey(nx, nz, quantizeY(ny));
        if (closed.contains(nk)) return;
        double ng = cur.g + stepCost;
        Double prev = bestG.get(nk);
        if (prev != null && ng >= prev) return;
        bestG.put(nk, ng);
        double h = heuristic(nx, ny, nz, goal.getX(), goalSurf, goal.getZ());
        open.add(new Node(nk, ny, type, gapBlocks, needsRunup, fallStrat, mutatePos, preferredSlot,
            onTransient, usedMutation, cur, ng, ng + h));
    }

    private static double heuristic(int x, double y, int z, int gx, double gy, int gz) {
        double dx = Math.abs(gx - x);
        double dz = Math.abs(gz - z);
        double horiz = (Math.min(dx, dz) * MovementPhysics.DIAGONAL_FACTOR + Math.abs(dx - dz))
            * MovementPhysics.HEURISTIC_BASE_COST;
        double dy = gy - y;
        double vert = (dy > 0.0)
            ? dy * MovementPhysics.JUMP_ONE_BLOCK_COST
            : MovementPhysics.fallCost(-dy);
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
                cur.fallStrategy, cur.mutatePos, cur.preferredSlot));
            cur = cur.parent;
        }
        Collections.reverse(list);
        return list;
    }

    // ===== Clearance-Verified Column Surface Sampling =====

    private static double[] sampleColumnCached(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Map<Long, double[]> cache,
        int x, int z, int minY, int maxY, @Nullable AgentPlayer bot
    ) {
        long k = colKey(x, z, minY, maxY);
        return cache.computeIfAbsent(k, ignored -> sampleColumnSurfaces(level, wv, x, z, minY, maxY, bot));
    }

    /**
     * FIXED P0 SLAB BUG: Always verifies hasEntityClearance before accepting a cached surface,
     * so buried floors beneath stacked half-slabs are NEVER mistaken for walkable surfaces!
     */
    private static double findBestSurfaceCached(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Map<Long, double[]> cache,
        int x, int z, double minY, double maxY, double refY, double w, double h
    ) {
        double[] surfs = sampleColumnCached(level, wv, cache, x, z, (int) Math.floor(minY) - 1, (int) Math.ceil(maxY) + 1, null);
        double best = Double.NaN;
        double bestDiff = Double.POSITIVE_INFINITY;
        for (double s : surfs) {
            if (s < minY || s > maxY) continue;
            if (!hasEntityClearance(level, wv, x + 0.5, s, z + 0.5, w, h, null)) continue;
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
            if (isWater(level, wv, mp) || isClimbable(level, wv, mp)) {
                addUniqueSurface(out, y);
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
        double[] surfs = sampleColumnSurfaces(level, x, z, (int) Math.floor(minY) - 1, (int) Math.ceil(maxY) + 1);
        double best = Double.NaN;
        double bestDiff = Double.POSITIVE_INFINITY;
        double w = MovementPhysics.entityWidth();
        double h = MovementPhysics.entityHeight();
        for (double s : surfs) {
            if (s < minY || s > maxY) continue;
            if (!hasEntityClearance(level, x + 0.5, s, z + 0.5, w, h)) continue;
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
        if (c.isTransient()) return false; // Never treat a collapsing Big Dripleaf as a stationary standable spot!
        return hasEntityClearance(level, pos.getX() + 0.5, surf, pos.getZ() + 0.5,
            MovementPhysics.entityWidth(), MovementPhysics.entityHeight());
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
