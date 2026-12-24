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
 * v2.2 Parkour & MLG-Aware 3D A* Pathfinder tailored for Deepseek's 0.9-block tall hitbox.
 * Supports:
 * - Normal walking, 1-block step-up, doors/gates, ladders/vines, swimming, flying
 * - Sprint-jumping across 1-2 block gaps (SPRINT_JUMP)
 * - Placing helper bridge blocks when carrying solid blocks (PLACE_BRIDGE)
 * - Controlled damaging drops when predicted HP >= acceptableHpAfterFall (SAFE_DROP_FALL)
 * - Zero-damage drops into water (WATER_DROP), onto rideable boats/minecarts/horses (VEHICLE_DROP),
 *   or MLG water bucket (MLG_WATER) / MLG boat (MLG_BOAT) onto solid full blocks!
 */
public final class Pathfinder {
    public enum StepType {
        WALK,
        SPRINT_JUMP,
        PLACE_BRIDGE,
        SAFE_DROP_FALL,
        WATER_DROP,
        VEHICLE_DROP,
        MLG_WATER,
        MLG_BOAT
    }

    public record PathStep(BlockPos pos, StepType type) {}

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

    private static final int MAX_NODES = 1100;
    private static final int MAX_DROP_SCAN = 14;
    private static final int[][] CARDINAL = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONAL = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private static final class Node implements Comparable<Node> {
        final BlockPos pos;
        final StepType stepType;
        final double g;
        final double f;
        final Node parent;

        Node(BlockPos pos, StepType stepType, double g, double f, Node parent) {
            this.pos = pos;
            this.stepType = stepType;
            this.g = g;
            this.f = f;
            this.parent = parent;
        }

        @Override
        public int compareTo(Node o) {
            return Double.compare(this.f, o.f);
        }
    }

    private Pathfinder() {}

    public static List<PathStep> findPath(ServerLevel level, BlockPos start, BlockPos goal, double closeEnough, Capabilities caps) {
        return findPath(level, start, goal, closeEnough, caps, Collections.emptySet());
    }

    public static List<PathStep> findPath(ServerLevel level, BlockPos start, BlockPos goal, double closeEnough, Capabilities caps, Set<BlockPos> avoided) {
        if (start.distSqr(goal) <= closeEnough * closeEnough) {
            return Collections.emptyList();
        }

        PriorityQueue<Node> open = new PriorityQueue<>();
        Map<BlockPos, Double> bestG = new HashMap<>();
        Set<BlockPos> closed = new HashSet<>();

        double dyWeight = caps.hasLineOfSight() ? 0.55 : 1.65;
        Node startNode = new Node(start, StepType.WALK, 0.0, heuristic(start, goal, dyWeight), null);
        open.add(startNode);
        bestG.put(start, 0.0);

        Node bestSoFar = startNode;
        double bestDistSq = start.distSqr(goal);
        int expanded = 0;

        while (!open.isEmpty() && expanded < MAX_NODES) {
            Node cur = open.poll();
            if (closed.contains(cur.pos)) continue;
            closed.add(cur.pos);
            expanded++;

            double dSq = cur.pos.distSqr(goal);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestSoFar = cur;
            }
            if (dSq <= Math.max(1.5, closeEnough * closeEnough)) {
                return reconstruct(cur);
            }

            // 1. Cardinal moves: same Y, step up +1, helper-block bridge, drops (safe / water / vehicle / MLG / controlled fall)
            for (int[] dir : CARDINAL) {
                int nx = cur.pos.getX() + dir[0];
                int nz = cur.pos.getZ() + dir[1];
                BlockPos flat = new BlockPos(nx, cur.pos.getY(), nz);

                // Same level walk
                tryNeighbor(level, cur, flat, StepType.WALK, 1.0, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);

                // Step up +1 (NEVER allow stepping up onto/over a >1-block tall barrier like a Fence or Wall!)
                if (isPassable(level, cur.pos.above()) && !isTallBarrier(level, flat)) {
                    tryNeighbor(level, cur, flat.above(), StepType.WALK, 1.35, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                }

                // Helper block bridge ONLY across a genuine chasm/hazard (drop >= 2 blocks or hazard below),
                // NEVER just to stay 1 block elevated over normal walkable ground!
                if (caps.allowHelperBlocks() && caps.hasSolidBlocks() && !caps.allowFly()
                    && !avoided.contains(flat)
                    && isPassable(level, flat) && !isStandable(level, flat, false)
                    && level.getBlockState(flat.below()).canBeReplaced()
                    && (!isStandable(level, flat.below(), false) || isHazard(level, flat.below()))
                    && (!isStandable(level, flat.below(2), false) || isHazard(level, flat.below(2)))
                    && hasAdjacentSolidSupport(level, flat.below())) {
                    tryBridgeNeighbor(level, cur, flat, 6.0, goal, dyWeight, open, bestG, closed);
                }

                // Drops down 1..MAX_DROP_SCAN blocks if entry column at cur.y is passable
                if (isPassable(level, flat)) {
                    for (int drop = 1; drop <= MAX_DROP_SCAN; drop++) {
                        BlockPos dropPos = new BlockPos(nx, cur.pos.getY() - drop, nz);

                        if (isWater(level, dropPos)) {
                            // Water pool landing: 0 damage from any height!
                            tryNeighbor(level, cur, dropPos, drop > 3 ? StepType.WATER_DROP : StepType.WALK,
                                1.1 + drop * 0.1, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                            break;
                        }

                        if (isStandable(level, dropPos, caps.allowFly())) {
                            if (drop <= 3 || caps.allowFly()) {
                                tryNeighbor(level, cur, dropPos, StepType.WALK, 1.0 + drop * 0.2, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                            } else {
                                // Drop > 3 blocks: check zero-damage options first, then acceptable fall damage
                                if (hasRideableVehicleAt(level, dropPos)) {
                                    tryNeighbor(level, cur, dropPos, StepType.VEHICLE_DROP, 1.4 + drop * 0.12, goal, dyWeight, false, avoided, open, bestG, closed);
                                } else if (caps.hasWaterBucket() && isFullSolidTop(level, dropPos.below())) {
                                    tryNeighbor(level, cur, dropPos, StepType.MLG_WATER, 1.7 + drop * 0.12, goal, dyWeight, false, avoided, open, bestG, closed);
                                } else if (caps.hasBoat() && isFullSolidTop(level, dropPos.below())) {
                                    tryNeighbor(level, cur, dropPos, StepType.MLG_BOAT, 1.9 + drop * 0.12, goal, dyWeight, false, avoided, open, bestG, closed);
                                } else {
                                    float predictedDamage = Math.max(0.0f, drop - 3.0f);
                                    if (caps.currentHp() - predictedDamage >= caps.acceptableHpAfterFall()) {
                                        tryNeighbor(level, cur, dropPos, StepType.SAFE_DROP_FALL,
                                            2.6 + predictedDamage * 1.35, goal, dyWeight, false, avoided, open, bestG, closed);
                                    }
                                }
                            }
                            break;
                        }

                        if (!isPassable(level, dropPos)) break; // Hit solid ceiling/wall
                    }
                }

                // 2. Sprint-jump across 1-block gap ONLY when full 2-block overhead clearance exists (no ceiling head-bump!)
                BlockPos jumpMid = flat;
                BlockPos jumpLand = new BlockPos(cur.pos.getX() + dir[0] * 2, cur.pos.getY(), cur.pos.getZ() + dir[1] * 2);
                if (hasJumpHeadClearance(level, cur.pos) && isPassable(level, jumpMid) && hasJumpHeadClearance(level, jumpMid)
                    && !isTallBarrier(level, jumpMid.below()) && !isHazard(level, jumpMid.below())) {
                    if (isStandable(level, jumpLand, caps.allowFly())) {
                        tryNeighbor(level, cur, jumpLand, StepType.SPRINT_JUMP, 2.2, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                    } else if (isStandable(level, jumpLand.below(), caps.allowFly()) && isPassable(level, jumpLand)) {
                        tryNeighbor(level, cur, jumpLand.below(), StepType.SPRINT_JUMP, 2.3, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                    } else if (isStandable(level, jumpLand.above(), caps.allowFly()) && isPassable(level, jumpLand.above())) {
                        tryNeighbor(level, cur, jumpLand.above(), StepType.SPRINT_JUMP, 2.6, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                    }
                }
            }

            // 3. Vertical swim / fly / ladder-climb moves
            if (caps.allowFly() || isWater(level, cur.pos) || isClimbable(level, cur.pos)) {
                tryNeighbor(level, cur, cur.pos.above(), StepType.WALK, 1.15, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                tryNeighbor(level, cur, cur.pos.below(), StepType.WALK, 1.15, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
            }

            // 4. Diagonal moves on same Y
            for (int[] dir : DIAGONAL) {
                BlockPos c1 = cur.pos.offset(dir[0], 0, 0);
                BlockPos c2 = cur.pos.offset(0, 0, dir[1]);
                if ((isPassable(level, c1) || isLowWalkableBlock(level, c1))
                    && (isPassable(level, c2) || isLowWalkableBlock(level, c2))) {
                    BlockPos diag = cur.pos.offset(dir[0], 0, dir[1]);
                    tryNeighbor(level, cur, diag, StepType.WALK, 1.414, goal, dyWeight, caps.allowFly(), avoided, open, bestG, closed);
                }
            }
        }

        if (bestSoFar != startNode) {
            return reconstruct(bestSoFar);
        }
        return Collections.emptyList();
    }

    private static void tryNeighbor(
        ServerLevel level, Node cur, BlockPos next, StepType type, double moveCost, BlockPos goal, double dyWeight, boolean allowFly,
        Set<BlockPos> avoided, PriorityQueue<Node> open, Map<BlockPos, Double> bestG, Set<BlockPos> closed
    ) {
        if (closed.contains(next)) return;
        if (!isStandable(level, next, allowFly)) return;
        if (isHazard(level, next) || isHazard(level, next.below())) return;
        if (next.getY() > cur.pos.getY() && !isPassable(level, cur.pos.above())) return;

        double penalty = isWater(level, next) ? 0.5 : (isInteractiveDoorOrGate(level, next) ? 0.4 : 0.0);
        penalty += specialBlockPenalty(level, next) + specialBlockPenalty(level, next.below());
        if (avoided.contains(next)) penalty += 18.0; // Heavy penalty for recently-failed waypoints
        double ng = cur.g + moveCost + penalty;
        Double prev = bestG.get(next);
        if (prev == null || ng < prev) {
            bestG.put(next, ng);
            open.add(new Node(next, type, ng, ng + heuristic(next, goal, dyWeight), cur));
        }
    }

    private static void tryBridgeNeighbor(
        ServerLevel level, Node cur, BlockPos next, double moveCost, BlockPos goal, double dyWeight,
        PriorityQueue<Node> open, Map<BlockPos, Double> bestG, Set<BlockPos> closed
    ) {
        if (closed.contains(next)) return;
        if (isHazard(level, next)) return;
        double ng = cur.g + moveCost;
        Double prev = bestG.get(next);
        if (prev == null || ng < prev) {
            bestG.put(next, ng);
            open.add(new Node(next, StepType.PLACE_BRIDGE, ng, ng + heuristic(next, goal, dyWeight), cur));
        }
    }

    private static double heuristic(BlockPos a, BlockPos b, double dyWeight) {
        double dx = Math.abs(a.getX() - b.getX());
        double dy = Math.abs(a.getY() - b.getY());
        double dz = Math.abs(a.getZ() - b.getZ());
        return dx + dz + dy * dyWeight;
    }

    public static boolean hasJumpHeadClearance(ServerLevel level, BlockPos pos) {
        return isPassable(level, pos.above()) && isPassable(level, pos.above(2));
    }

    private static List<PathStep> reconstruct(Node end) {
        List<PathStep> path = new ArrayList<>();
        Node cur = end;
        while (cur != null && cur.parent != null) {
            path.add(new PathStep(cur.pos, cur.stepType));
            cur = cur.parent;
        }
        Collections.reverse(path);
        return path;
    }

    /**
     * Returns the walkable top-surface offset inside a block (e.g. 0.5 for bottom slabs, 0.0 for air/fluids/doors).
     */
    public static double getSupportHeight(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || isWater(level, pos) || isInteractiveDoorOrGate(level, pos) || isClimbable(level, pos)) {
            return 0.0;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
    }

    /**
     * True for low walkable surfaces within a cell (bottom slabs, carpets, thin snow, bottom trapdoors)
     * whose collision top is in (0, 0.55] and have passable space directly above.
     */
    public static boolean isLowWalkableBlock(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || isHazard(level, pos) || isInteractiveDoorOrGate(level, pos) || isClimbable(level, pos)) {
            return false;
        }
        double h = getSupportHeight(level, pos);
        return h > 0.0 && h <= 0.55 && isPassable(level, pos.above());
    }

    public static boolean isStandable(ServerLevel level, BlockPos pos, boolean allowFly) {
        // Bottom slabs / carpets / thin snow occupy pos itself: treat pos as the canonical standable node
        if (!isHazard(level, pos) && isLowWalkableBlock(level, pos)) {
            return true;
        }
        if (!isPassable(level, pos)) return false;
        if (allowFly || isWater(level, pos) || isClimbable(level, pos)) return true;
        BlockState below = level.getBlockState(pos.below());
        if (below.isAir()) return false;
        if (isClimbable(level, pos.below())) return true;
        // Avoid duplicating a bottom slab as two stacked nodes (pos.below() is already standable on its own)
        if (isLowWalkableBlock(level, pos.below())) return false;
        // Never treat the top of a 1.5-block-tall fence/wall as standable from ground level
        if (isTallBarrier(level, pos.below())) return false;
        VoxelShape shape = below.getCollisionShape(level, pos.below());
        return !shape.isEmpty();
    }

    /**
     * Returns true for blocks taller than 1.05 blocks (e.g. FenceBlock, WallBlock = 1.5 blocks)
     * that cannot be cleared by a normal jump.
     */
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

    /**
     * Returns true ONLY for full solid 1x1x1 cubes (excludes stairs, slabs, snow layers, carpets, paths, trapdoors).
     * Used to keep voluntary sprint-jumping clean and natural on flat full blocks only.
     */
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

    /**
     * Soft avoidance penalty for special blocks that aren't lethal but should be routed around
     * (rails, redstone pressure plates/tripwires, soul sand, honey blocks).
     */
    public static double specialBlockPenalty(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        double pen = 0.0;
        if (state.getBlock() instanceof BaseRailBlock) pen += 4.0;
        else if (state.getBlock() instanceof BasePressurePlateBlock || state.is(Blocks.TRIPWIRE)) pen += 5.0;
        else if (state.is(Blocks.SOUL_SAND) || state.is(Blocks.HONEY_BLOCK)) pen += 2.5;

        // Add 1-block clearance buffer around thorny hazards (Sweet Berry Bushes / Cactus) so hitbox corners never clip them!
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
