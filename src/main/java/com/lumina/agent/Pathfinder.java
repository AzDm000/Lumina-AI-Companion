package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 2.5D Column-Surface A* Pathfinder with 1/16-block quantized heights and exact VoxelShape AABB clearance.
 * Handles bottom slabs, double slabs, top slabs with headroom gaps, stairs, carpets, snow layers,
 * trapdoors, fences, and modded non-full blocks uniformly with zero block-type special casing.
 */
public final class Pathfinder {
    public enum StepType {
        WALK,
        JUMP_STEP,
        SPRINT_JUMP,
        PLACE_BRIDGE,
        SAFE_DROP_FALL,
        WATER_DROP,
        VEHICLE_DROP,
        MLG_WATER,
        MLG_BOAT
    }

    public record PathStep(BlockPos pos, double surfaceY, StepType type) {
        public PathStep(BlockPos pos, StepType type) {
            this(pos, pos.getY(), type);
        }
    }

    public record Capabilities(
        boolean allowFly,
        boolean allowHelperBlocks,
        boolean hasSolidBlocks,
        boolean hasWaterBucket,
        boolean hasBoat,
        float currentHp,
        float acceptableHpAfterFall,
        boolean hasLineOfSight
    ) {}

    public static final double ENTITY_WIDTH = 0.56;
    public static final double ENTITY_HEIGHT = 0.90;
    public static final double MAX_AUTO_STEP = 0.60;
    public static final double MAX_JUMP_HEIGHT = 1.05;

    private static final int MAX_NODES = 1100;
    private static final int MAX_DROP_SCAN = 14;
    private static final double MIN_SUPPORT_SPAN = 0.35;
    private static final int[][] CARDINAL = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONAL = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    private static final double[] EMPTY_SURFACES = new double[0];

    private record NodeKey(int x, int z, int qY) {}

    private static final class Node implements Comparable<Node> {
        final int x, z;
        final double surfaceY;
        final NodeKey key;
        final StepType stepType;
        final double g;
        final double f;
        final Node parent;

        Node(int x, int z, double surfaceY, StepType stepType, double g, double f, Node parent) {
            this.x = x;
            this.z = z;
            this.surfaceY = surfaceY;
            this.key = new NodeKey(x, z, quantizeY(surfaceY));
            this.stepType = stepType;
            this.g = g;
            this.f = f;
            this.parent = parent;
        }

        BlockPos toBlockPos() {
            return new BlockPos(x, (int) Math.floor(surfaceY + 0.01), z);
        }

        @Override
        public int compareTo(Node o) {
            return Double.compare(this.f, o.f);
        }
    }

    private Pathfinder() {}

    public static int quantizeY(double y) {
        return (int) Math.round(y * 16.0);
    }

    private static long packXZ(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    public static List<PathStep> findPath(ServerLevel level, BlockPos start, BlockPos goal, double closeEnough, Capabilities caps) {
        return findPath(level, start, goal, closeEnough, caps, Collections.emptySet());
    }

    public static List<PathStep> findPath(ServerLevel level, BlockPos start, BlockPos goal, double closeEnough, Capabilities caps, Set<BlockPos> avoided) {
        double startY = findBestSurfaceInColumn(level, start.getX(), start.getZ(), start.getY() - 1.5, start.getY() + 1.5, start.getY());
        if (Double.isNaN(startY)) startY = start.getY();
        return findPath(level, start.getX() + 0.5, startY, start.getZ() + 0.5, goal, closeEnough, caps, avoided);
    }

    public static List<PathStep> findPath(
        ServerLevel level,
        double startX,
        double startY,
        double startZ,
        BlockPos goal,
        double closeEnough,
        Capabilities caps,
        Set<BlockPos> avoided
    ) {
        int sx = (int) Math.floor(startX);
        int sz = (int) Math.floor(startZ);
        double dx0 = (goal.getX() + 0.5) - startX;
        double dy0 = goal.getY() - startY;
        double dz0 = (goal.getZ() + 0.5) - startZ;
        if (dx0 * dx0 + dy0 * dy0 + dz0 * dz0 <= closeEnough * closeEnough) {
            return Collections.emptyList();
        }

        // Per-search column surface cache keeps 2.5D VoxelShape resolution < 1ms
        Map<Long, double[]> colCache = new HashMap<>(256);
        int yMin = Math.max(level.getMinY() + 1, Math.min((int) Math.floor(startY), goal.getY()) - MAX_DROP_SCAN - 2);
        int yMax = Math.min(level.getMaxY() - 2, Math.max((int) Math.ceil(startY), goal.getY()) + 6);

        PriorityQueue<Node> open = new PriorityQueue<>();
        Map<NodeKey, Double> bestG = new HashMap<>();
        Set<NodeKey> closed = new HashSet<>();

        double dyWeight = caps.hasLineOfSight() ? 0.55 : 1.65;
        double closeSq = Math.max(1.5, closeEnough * closeEnough);
        Node startNode = new Node(sx, sz, startY, StepType.WALK, 0.0, heuristic(sx, startY, sz, goal, dyWeight), null);
        open.add(startNode);
        bestG.put(startNode.key, 0.0);

        Node bestSoFar = startNode;
        double bestDistSq = dx0 * dx0 + dy0 * dy0 + dz0 * dz0;
        int expanded = 0;

        while (!open.isEmpty() && expanded < MAX_NODES) {
            Node cur = open.poll();
            if (closed.contains(cur.key)) continue;
            closed.add(cur.key);
            expanded++;

            double gx = cur.x - goal.getX();
            double gy = cur.surfaceY - goal.getY();
            double gz = cur.z - goal.getZ();
            double dSq = gx * gx + gy * gy + gz * gz;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestSoFar = cur;
            }
            if (dSq <= closeSq) {
                return reconstruct(cur);
            }

            BlockPos curBp = cur.toBlockPos();

            // 1. Cardinal transitions over real column surfaces
            for (int[] dir : CARDINAL) {
                int nx = cur.x + dir[0];
                int nz = cur.z + dir[1];
                double[] surfaces = getCachedSurfaces(level, colCache, nx, nz, yMin, yMax, caps.allowFly(), cur.surfaceY);

                boolean hasDirectWalkOrJump = false;
                for (double nextY : surfaces) {
                    double dy = nextY - cur.surfaceY;
                    if (dy > MAX_JUMP_HEIGHT) continue; // Physically unreachable (>1.22m)! Rejects 1.5m slab+block walls.
                    if (dy < -MAX_DROP_SCAN) continue;

                    BlockPos nextBp = new BlockPos(nx, (int) Math.floor(nextY + 0.01), nz);
                    if (isHazard(level, nextBp) || (nextY == Math.floor(nextY) && isHazard(level, nextBp.below()))) {
                        continue;
                    }

                    if (dy >= -0.05 && dy <= MAX_AUTO_STEP) {
                        // Smooth walk / auto-step up <= 0.60m
                        double transY = Math.max(cur.surfaceY, nextY);
                        if (!hasEntityClearance(level, nx + 0.5, transY, nz + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) continue;
                        tryAddNode(level, cur, nx, nz, nextY, StepType.WALK, 1.0 + Math.max(0.0, dy) * 0.35, goal, dyWeight, avoided, open, bestG, closed);
                        hasDirectWalkOrJump = true;
                    } else if (dy > MAX_AUTO_STEP) {
                        // Normal jump step (0.60..1.22m): MUST verify overhead headroom at takeoff AND landing!
                        if (!hasEntityClearance(level, cur.x + 0.5, cur.surfaceY + dy, cur.z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) continue;
                        if (!hasEntityClearance(level, nx + 0.5, nextY, nz + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) continue;
                        tryAddNode(level, cur, nx, nz, nextY, StepType.JUMP_STEP, 1.38, goal, dyWeight, avoided, open, bestG, closed);
                        hasDirectWalkOrJump = true;
                    } else {
                        // Drop down: verify entry clearance at cur.surfaceY and unobstructed vertical shaft
                        if (!hasEntityClearance(level, nx + 0.5, cur.surfaceY, nz + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) continue;
                        double dropDist = -dy;
                        if (!hasVerticalDropClearance(level, nx, nz, nextY, cur.surfaceY)) continue;

                        if (isWater(level, nextBp)) {
                            tryAddNode(level, cur, nx, nz, nextY, dropDist > 3.05 ? StepType.WATER_DROP : StepType.WALK,
                                1.1 + dropDist * 0.1, goal, dyWeight, avoided, open, bestG, closed);
                        } else if (dropDist <= 3.05 || caps.allowFly()) {
                            tryAddNode(level, cur, nx, nz, nextY, StepType.WALK,
                                1.0 + dropDist * 0.2, goal, dyWeight, avoided, open, bestG, closed);
                        } else {
                            if (hasRideableVehicleAt(level, nextBp)) {
                                tryAddNode(level, cur, nx, nz, nextY, StepType.VEHICLE_DROP, 1.4 + dropDist * 0.12, goal, dyWeight, avoided, open, bestG, closed);
                            } else if (caps.hasWaterBucket() && isFullSolidTop(level, nextBp.below())) {
                                tryAddNode(level, cur, nx, nz, nextY, StepType.MLG_WATER, 1.7 + dropDist * 0.12, goal, dyWeight, avoided, open, bestG, closed);
                            } else if (caps.hasBoat() && isFullSolidTop(level, nextBp.below())) {
                                tryAddNode(level, cur, nx, nz, nextY, StepType.MLG_BOAT, 1.9 + dropDist * 0.12, goal, dyWeight, avoided, open, bestG, closed);
                            } else {
                                float predictedDamage = Math.max(0.0f, (float) (dropDist - 3.0));
                                if (caps.currentHp() - predictedDamage >= caps.acceptableHpAfterFall()) {
                                    tryAddNode(level, cur, nx, nz, nextY, StepType.SAFE_DROP_FALL,
                                        2.6 + predictedDamage * 1.35, goal, dyWeight, avoided, open, bestG, closed);
                                }
                            }
                        }
                    }
                }

                // Helper block bridge ONLY across genuine chasm/hazard (drop >= 2 blocks or hazard below)
                BlockPos flat = new BlockPos(nx, (int) Math.floor(cur.surfaceY), nz);
                if (!hasDirectWalkOrJump && caps.allowHelperBlocks() && caps.hasSolidBlocks() && !caps.allowFly()
                    && !avoided.contains(flat)
                    && hasEntityClearance(level, nx + 0.5, cur.surfaceY, nz + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)
                    && level.getBlockState(flat.below()).canBeReplaced()
                    && !hasAnySurfaceInRange(surfaces, cur.surfaceY - 1.9, cur.surfaceY + 0.6)
                    && hasAdjacentSolidSupport(level, flat.below())) {
                    tryBridgeNode(level, cur, nx, nz, Math.floor(cur.surfaceY), 6.0, goal, dyWeight, open, bestG, closed);
                }

                // 2. Sprint-jump across a genuine 1-block gap ONLY (flat/downward, never upward onto ledges/railings!)
                int jx = cur.x + dir[0] * 2;
                int jz = cur.z + dir[1] * 2;
                boolean isGap = !hasAnySurfaceInRange(surfaces, cur.surfaceY - 0.6, cur.surfaceY + 0.6);
                if (isGap
                    && hasEntityClearance(level, cur.x + 0.5, cur.surfaceY + 0.9, cur.z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)
                    && hasEntityClearance(level, nx + 0.5, cur.surfaceY + 0.2, nz + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT + 0.5)
                    && !isTallBarrier(level, flat.below()) && !isHazard(level, flat.below())) {
                    double[] landSurfs = getCachedSurfaces(level, colCache, jx, jz, yMin, yMax, caps.allowFly(), cur.surfaceY);
                    for (double landY : landSurfs) {
                        double ldy = landY - cur.surfaceY;
                        if (ldy >= -1.2 && ldy <= 0.05) {
                            BlockPos landBp = new BlockPos(jx, (int) Math.floor(landY + 0.01), jz);
                            if (!isHazard(level, landBp)) {
                                tryAddNode(level, cur, jx, jz, landY, StepType.SPRINT_JUMP, 2.8, goal, dyWeight, avoided, open, bestG, closed);
                            }
                        }
                    }
                }
            }

            // 3. Vertical swim / fly / ladder-climb moves
            if (caps.allowFly() || isWater(level, curBp) || isClimbable(level, curBp)) {
                double upY = cur.surfaceY + 1.0;
                if (hasEntityClearance(level, cur.x + 0.5, upY, cur.z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) {
                    tryAddNode(level, cur, cur.x, cur.z, upY, StepType.WALK, 1.15, goal, dyWeight, avoided, open, bestG, closed);
                }
                double downY = cur.surfaceY - 1.0;
                if (downY >= level.getMinY() + 1 && hasEntityClearance(level, cur.x + 0.5, downY, cur.z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) {
                    tryAddNode(level, cur, cur.x, cur.z, downY, StepType.WALK, 1.15, goal, dyWeight, avoided, open, bestG, closed);
                }
            }

            // 4. Diagonal moves (generalized: works cleanly across bottom slabs, carpets, snow layers & flat blocks!)
            for (int[] dir : DIAGONAL) {
                int nx = cur.x + dir[0];
                int nz = cur.z + dir[1];
                double[] surfaces = getCachedSurfaces(level, colCache, nx, nz, yMin, yMax, caps.allowFly(), cur.surfaceY);
                for (double nextY : surfaces) {
                    double dy = nextY - cur.surfaceY;
                    if (dy < -MAX_AUTO_STEP || dy > MAX_AUTO_STEP) continue;
                    double transY = Math.max(cur.surfaceY, nextY);
                    if (hasEntityClearance(level, cur.x + dir[0] + 0.5, transY, cur.z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)
                        && hasEntityClearance(level, cur.x + 0.5, transY, cur.z + dir[1] + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)
                        && hasEntityClearance(level, nx + 0.5, transY, nz + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) {
                        tryAddNode(level, cur, nx, nz, nextY, StepType.WALK, 1.414, goal, dyWeight, avoided, open, bestG, closed);
                    }
                }
            }
        }

        if (bestSoFar != startNode) {
            return reconstruct(bestSoFar);
        }
        return Collections.emptyList();
    }

    private static boolean hasAnySurfaceInRange(double[] surfaces, double lo, double hi) {
        for (double s : surfaces) {
            if (s >= lo && s <= hi) return true;
        }
        return false;
    }

    private static double[] getCachedSurfaces(
        ServerLevel level, Map<Long, double[]> cache, int x, int z, int yMin, int yMax, boolean allowFly, double refY
    ) {
        long k = packXZ(x, z);
        double[] s = cache.get(k);
        if (s == null) {
            s = sampleColumnSurfaces(level, x, z, yMin, yMax);
            if (allowFly && s.length == 0) {
                if (hasEntityClearance(level, x + 0.5, refY, z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) {
                    s = new double[]{refY};
                } else {
                    s = EMPTY_SURFACES;
                }
            }
            cache.put(k, s);
        }
        return s;
    }

    /**
     * Extracts all physically standable top-surface Y coordinates in column (x, z) inside [minBlockY, maxBlockY]
     * strictly from Minecraft VoxelShape collision AABBs (handles slabs, double slabs, stairs, carpets, snow, fences).
     */
    public static double[] sampleColumnSurfaces(ServerLevel level, int x, int z, int minBlockY, int maxBlockY) {
        int lo = Math.max(level.getMinY() + 1, minBlockY);
        int hi = Math.min(level.getMaxY() - 2, maxBlockY);
        List<Double> out = new ArrayList<>(6);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos(x, lo, z);

        for (int y = lo; y <= hi; y++) {
            mp.setY(y);
            BlockState state = level.getBlockState(mp);
            if (isWater(level, mp) || isClimbable(level, mp)) {
                addUniqueSurface(out, y);
                continue;
            }
            if (state.isAir() || isHazard(level, mp) || isInteractiveDoorOrGate(level, mp)) continue;
            VoxelShape shape = state.getCollisionShape(level, mp);
            if (shape.isEmpty()) continue;

            for (AABB box : shape.toAabbs()) {
                double spanX = box.maxX - box.minX;
                double spanZ = box.maxZ - box.minZ;
                if (spanX < MIN_SUPPORT_SPAN || spanZ < MIN_SUPPORT_SPAN) continue; // Ignore thin rods/bars
                double surfY = y + box.maxY;
                if (hasEntityClearance(level, x + 0.5, surfY, z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) {
                    addUniqueSurface(out, surfY);
                }
            }
        }
        if (out.isEmpty()) return EMPTY_SURFACES;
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

    /** Finds the closest valid walkable surface height in column (x, z) within [minY, maxY], or Double.NaN. */
    public static double findBestSurfaceInColumn(ServerLevel level, int x, int z, double minY, double maxY, double refY) {
        int lo = (int) Math.floor(minY) - 1;
        int hi = (int) Math.ceil(maxY) + 1;
        double[] surfs = sampleColumnSurfaces(level, x, z, lo, hi);
        double best = Double.NaN;
        double bestDiff = Double.MAX_VALUE;
        for (double s : surfs) {
            if (s < minY || s > maxY) continue;
            double d = Math.abs(s - refY);
            if (d < bestDiff) {
                bestDiff = d;
                best = s;
            }
        }
        return best;
    }

    /**
     * Exact VoxelShape AABB clearance test for Deepseek's hitbox centered at (cx, footY, cz).
     * Automatically allows walking under top-slabs, through open doors, and across double-slab steps.
     */
    public static boolean hasEntityClearance(ServerLevel level, double cx, double footY, double cz, double width, double height) {
        double hw = width * 0.5;
        AABB entityBox = new AABB(cx - hw, footY + 0.02, cz - hw, cx + hw, footY + height, cz + hw);
        int minX = (int) Math.floor(entityBox.minX);
        int maxX = (int) Math.floor(entityBox.maxX);
        int minY = (int) Math.floor(entityBox.minY);
        int maxY = (int) Math.floor(entityBox.maxY);
        int minZ = (int) Math.floor(entityBox.minZ);
        int maxZ = (int) Math.floor(entityBox.maxZ);

        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    mp.set(x, y, z);
                    BlockState state = level.getBlockState(mp);
                    if (state.isAir()) continue;
                    if (state.getFluidState().is(Fluids.LAVA) || state.getFluidState().is(Fluids.FLOWING_LAVA)) {
                        return false;
                    }
                    if (isInteractiveDoorOrGate(level, mp) || isClimbable(level, mp)) continue;
                    // Hand-openable open (vertical) trapdoors can be flipped flat to walk through
                    if (isHandOpenableTrapdoor(state) && state.getValue(TrapDoorBlock.OPEN)) continue;
                    VoxelShape shape = state.getCollisionShape(level, mp);
                    if (shape.isEmpty()) continue;
                    for (AABB bb : shape.toAabbs()) {
                        if (bb.move(x, y, z).intersects(entityBox)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean hasVerticalDropClearance(ServerLevel level, int x, int z, double bottomY, double topY) {
        for (double y = bottomY; y <= topY + 0.01; y += 0.85) {
            if (!hasEntityClearance(level, x + 0.5, y, z + 0.5, ENTITY_WIDTH, ENTITY_HEIGHT)) {
                return false;
            }
        }
        return true;
    }

    private static void tryAddNode(
        ServerLevel level, Node cur, int nx, int nz, double surfY, StepType type, double moveCost,
        BlockPos goal, double dyWeight, Set<BlockPos> avoided,
        PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        NodeKey nk = new NodeKey(nx, nz, quantizeY(surfY));
        if (closed.contains(nk)) return;

        BlockPos bp = new BlockPos(nx, (int) Math.floor(surfY + 0.01), nz);
        if (isHazard(level, bp) || (Math.abs(surfY - Math.floor(surfY)) < 0.05 && isHazard(level, bp.below()))) return;

        double penalty = isWater(level, bp) ? 0.5 : (isInteractiveDoorOrGate(level, bp) ? 0.4 : 0.0);
        if (isHandOpenableTrapdoor(level.getBlockState(bp)) && level.getBlockState(bp).getValue(TrapDoorBlock.OPEN)) {
            penalty += 0.5;
        }
        penalty += specialBlockPenalty(level, bp) + specialBlockPenalty(level, bp.below());
        if (avoided.contains(bp)) penalty += 18.0;

        double ng = cur.g + moveCost + penalty;
        Double prev = bestG.get(nk);
        if (prev == null || ng < prev) {
            bestG.put(nk, ng);
            open.add(new Node(nx, nz, surfY, type, ng, ng + heuristic(nx, surfY, nz, goal, dyWeight), cur));
        }
    }

    private static void tryBridgeNode(
        ServerLevel level, Node cur, int nx, int nz, double surfY, double moveCost,
        BlockPos goal, double dyWeight, PriorityQueue<Node> open, Map<NodeKey, Double> bestG, Set<NodeKey> closed
    ) {
        NodeKey nk = new NodeKey(nx, nz, quantizeY(surfY));
        if (closed.contains(nk)) return;
        BlockPos bp = new BlockPos(nx, (int) Math.floor(surfY + 0.01), nz);
        if (isHazard(level, bp)) return;
        double ng = cur.g + moveCost;
        Double prev = bestG.get(nk);
        if (prev == null || ng < prev) {
            bestG.put(nk, ng);
            open.add(new Node(nx, nz, surfY, StepType.PLACE_BRIDGE, ng, ng + heuristic(nx, surfY, nz, goal, dyWeight), cur));
        }
    }

    private static double heuristic(int x, double y, int z, BlockPos goal, double dyWeight) {
        return Math.abs(x - goal.getX()) + Math.abs(z - goal.getZ()) + Math.abs(y - goal.getY()) * dyWeight;
    }

    public static boolean hasJumpHeadClearance(ServerLevel level, BlockPos pos) {
        return isPassable(level, pos.above()) && isPassable(level, pos.above(2));
    }

    private static List<PathStep> reconstruct(Node end) {
        List<PathStep> path = new ArrayList<>();
        Node cur = end;
        while (cur != null && cur.parent != null) {
            path.add(new PathStep(cur.toBlockPos(), cur.surfaceY, cur.stepType));
            cur = cur.parent;
        }
        Collections.reverse(path);
        return path;
    }

    public static double getSupportHeight(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || isWater(level, pos) || isInteractiveDoorOrGate(level, pos) || isClimbable(level, pos)) {
            return 0.0;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
    }

    public static boolean isLowWalkableBlock(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || isHazard(level, pos) || isInteractiveDoorOrGate(level, pos) || isClimbable(level, pos)) {
            return false;
        }
        double h = getSupportHeight(level, pos);
        return h > 0.0 && h <= 0.55 && isPassable(level, pos.above());
    }

    public static boolean isStandable(ServerLevel level, BlockPos pos, boolean allowFly) {
        if (!isHazard(level, pos) && isLowWalkableBlock(level, pos)) return true;
        if (!isPassable(level, pos)) return false;
        if (allowFly || isWater(level, pos) || isClimbable(level, pos)) return true;
        BlockState below = level.getBlockState(pos.below());
        if (below.isAir()) return false;
        if (isClimbable(level, pos.below())) return true;
        if (isLowWalkableBlock(level, pos.below())) return false;
        if (isTallBarrier(level, pos.below())) return false;
        VoxelShape shape = below.getCollisionShape(level, pos.below());
        return !shape.isEmpty();
    }

    public static boolean isTallBarrier(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || isInteractiveDoorOrGate(level, pos)) return false;
        VoxelShape shape = state.getCollisionShape(level, pos);
        return !shape.isEmpty() && shape.max(Direction.Axis.Y) > 1.05;
    }

    public static boolean isPassable(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return true;
        if (state.getFluidState().is(Fluids.LAVA) || state.getFluidState().is(Fluids.FLOWING_LAVA)) return false;
        if (isInteractiveDoorOrGate(level, pos) || isClimbable(level, pos)) return true;
        VoxelShape shape = state.getCollisionShape(level, pos);
        return shape.isEmpty();
    }

    public static boolean isFullSolidTop(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.isFaceSturdy(level, pos, Direction.UP);
    }

    public static boolean isFullFlatBlock(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return !state.isAir() && state.isCollisionShapeFullBlock(level, pos);
    }

    public static boolean hasAdjacentSolidSupport(ServerLevel level, BlockPos pos) {
        for (Direction d : Direction.values()) {
            if (!level.getBlockState(pos.relative(d)).isAir()) return true;
        }
        return false;
    }

    public static boolean hasRideableVehicleAt(ServerLevel level, BlockPos pos) {
        AABB box = new AABB(pos).inflate(1.2, 1.0, 1.2);
        List<Entity> vehicles = level.getEntities((Entity) null, box,
            e -> e.isAlive() && (e instanceof AbstractBoat || e instanceof AbstractMinecart || e instanceof AbstractHorse));
        return !vehicles.isEmpty();
    }

    public static boolean isHandOpenableTrapdoor(BlockState state) {
        return state.getBlock() instanceof TrapDoorBlock && state.getBlock() != Blocks.IRON_TRAPDOOR;
    }

    public static boolean isInteractiveDoorOrGate(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof DoorBlock door) {
            return door.type().canOpenByHand();
        }
        return state.getBlock() instanceof FenceGateBlock;
    }

    public static boolean isClimbable(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.getBlock() instanceof LadderBlock || state.getBlock() instanceof VineBlock;
    }

    public static boolean isWater(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.getFluidState().is(Fluids.WATER) || state.getFluidState().is(Fluids.FLOWING_WATER);
    }

    public static boolean isHazard(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getFluidState().is(Fluids.LAVA) || state.getFluidState().is(Fluids.FLOWING_LAVA)) return true;
        return state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE) || state.is(Blocks.CACTUS)
            || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.SWEET_BERRY_BUSH)
            || state.is(Blocks.CAMPFIRE) || state.is(Blocks.SOUL_CAMPFIRE)
            || state.is(Blocks.WITHER_ROSE) || state.is(Blocks.POWDER_SNOW)
            || state.is(Blocks.COBWEB) || state.is(Blocks.POINTED_DRIPSTONE)
            || state.is(Blocks.FARMLAND) || state.is(Blocks.TURTLE_EGG);
    }

    public static double specialBlockPenalty(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        double pen = 0.0;
        if (state.getBlock() instanceof BaseRailBlock) pen += 4.0;
        else if (state.getBlock() instanceof BasePressurePlateBlock || state.is(Blocks.TRIPWIRE)) pen += 5.0;
        else if (state.is(Blocks.SOUL_SAND) || state.is(Blocks.HONEY_BLOCK)) pen += 2.5;

        int[][] adj = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : adj) {
            BlockState nb = level.getBlockState(pos.offset(d[0], 0, d[1]));
            if (nb.is(Blocks.SWEET_BERRY_BUSH) || nb.is(Blocks.CACTUS)) {
                pen += 6.0;
                break;
            }
        }
        return pen;
    }
}
