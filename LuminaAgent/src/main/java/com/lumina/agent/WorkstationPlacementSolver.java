package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Unified 3D Steep-Slope Workstation Placement Solver (shared by Crafting Table & Field Furnace executors):
 * - Scans 3D neighborhood dx,dz in [-3,3], dy in [-2,+3] INCLUDING bot's own tile (with verified step-aside);
 * - Supports all 6 vanilla solid anchors {DOWN, N/S/E/W, UP} so 45-degree ravine walls host workstations cleanly;
 * - Verifies line-of-sight to anchor face when within reach and provides an r=8 verified relocation search!
 */
final class WorkstationPlacementSolver {

    private static final Direction[] ANCHOR_ORDER = {
        Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP
    };

    record PlacementPlan(
        BlockPos placePos,
        BlockPos anchorPos,
        Direction hitFace,
        Vec3 hitVec,
        boolean needsStepAside,
        double score
    ) {}

    private WorkstationPlacementSolver() {}

    /**
     * Pure scoring rule (lower is better): prefers immediate floor-supported reachable spots,
     * smoothly accepts horizontal wall-mounted anchors (+0.4) and step-aside origin tiles (+1.8) on 45-deg slopes.
     */
    static double scoreCandidate(
        double distSq, int dy, Direction supportDir, boolean needsStepAside, boolean withinImmediateReach
    ) {
        double anchorPenalty = switch (supportDir) {
            case DOWN -> 0.0;
            case UP -> 1.2;
            default -> 0.4;
        };
        double stepAsidePenalty = needsStepAside ? 1.8 : 0.0;
        double reachPenalty = withinImmediateReach ? 0.0 : 2.2;
        return distSq + Math.abs(dy) * 1.15 + anchorPenalty + stepAsidePenalty + reachPenalty;
    }

    @Nullable
    static PlacementPlan findBestPlacement(ServerLevel level, AgentPlayer bot, BlockState previewState) {
        BlockPos origin = bot.blockPosition();
        Vec3 eye = bot.getEyePosition();
        double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;

        PlacementPlan best = null;
        for (int dy = -2; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    int hSq = dx * dx + dz * dz;
                    if (hSq > 9) continue;
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (!level.hasChunkAt(p)) continue;
                    PlacementPlan cand = evaluateCandidate(level, bot, previewState, origin, eye, reachSq, p, dx, dy, dz);
                    if (cand != null && (best == null || cand.score() < best.score())) {
                        best = cand;
                    }
                }
            }
        }
        return best;
    }

    @Nullable
    private static PlacementPlan evaluateCandidate(
        ServerLevel level, AgentPlayer bot, BlockState previewState,
        BlockPos origin, Vec3 eye, double reachSq,
        BlockPos p, int dx, int dy, int dz
    ) {
        if (!level.getBlockState(p).canBeReplaced()) return null;
        if (Pathfinder.isWater(level, p) || Pathfinder.isHazard(level, p)) return null;
        if (!CompatBridge.canEditClaim(bot, p)) return null;

        AABB box = new AABB(p);
        boolean botOverlaps = bot.getBoundingBox().intersects(box);
        if (!botOverlaps) {
            if (!level.isUnobstructed(previewState, p, CollisionContext.empty())) return null;
        } else {
            // Only allow self-overlap when no OTHER living entity occupies the tile AND a safe adjacent step-aside exists!
            List<LivingEntity> others = level.getEntitiesOfClass(
                LivingEntity.class, box.inflate(0.05), e -> e != bot && e.isAlive()
            );
            if (!others.isEmpty() || findStepAsideTile(level, p, bot) == null) return null;
        }

        // Find best vanilla solid anchor face {DOWN, N/S/E/W, UP}
        BlockPos bestAnchor = null;
        Direction bestSupportDir = null;
        Vec3 bestHitVec = null;
        boolean bestImmediateReach = false;
        for (Direction d : ANCHOR_ORDER) {
            BlockPos anchor = p.relative(d);
            BlockState anchorState = level.getBlockState(anchor);
            if (anchorState.getCollisionShape(level, anchor).isEmpty() || Pathfinder.isHazard(level, anchor)) continue;
            if (d == Direction.DOWN && !anchorState.isFaceSturdy(level, anchor, Direction.UP)
                && !anchorState.isCollisionShapeFullBlock(level, anchor)) {
                continue;
            }
            Direction hitFace = d.getOpposite();
            Vec3 hitVec = Vec3.atCenterOf(anchor).add(
                hitFace.getStepX() * 0.5, hitFace.getStepY() * 0.5, hitFace.getStepZ() * 0.5
            );
            boolean withinReach = eye.distanceToSqr(hitVec) <= reachSq;
            if (withinReach && !botOverlaps) {
                if (WorkstationSession.raycastBlockHit(level, bot, anchor, MovementPhysics.INTERACT_REACH) == null) {
                    continue;
                }
            }
            bestAnchor = anchor.immutable();
            bestSupportDir = d;
            bestHitVec = hitVec;
            bestImmediateReach = withinReach;
            break;
        }
        if (bestAnchor == null || bestSupportDir == null || bestHitVec == null) return null;

        double dSq = dx * dx + dz * dz + dy * dy;
        double score = scoreCandidate(dSq, dy, bestSupportDir, botOverlaps, bestImmediateReach);
        return new PlacementPlan(p.immutable(), bestAnchor, bestSupportDir.getOpposite(), bestHitVec, botOverlaps, score);
    }

    /** Finds a dry standable tile adjacent to {@code occupiedPos} that does not overlap its AABB. */
    @Nullable
    static BlockPos findStepAsideTile(ServerLevel level, BlockPos occupiedPos, AgentPlayer bot) {
        AABB blockBox = new AABB(occupiedPos).inflate(0.05);
        for (int dy : new int[]{0, 1, -1}) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos side = occupiedPos.relative(d).offset(0, dy, 0);
                if (!level.hasChunkAt(side)) continue;
                if (Pathfinder.isStandable(level, side, false)
                    && !Pathfinder.isWater(level, side)
                    && !Pathfinder.isHazard(level, side)
                    && !new AABB(side).inflate(0.05).intersects(blockBox)) {
                    return side.immutable();
                }
            }
        }
        return null;
    }

    /**
     * Verified r=8 steep-slope relocation search: finds the nearest standable tile (dy in [-3, +4])
     * that actually has at least one adjacent replaceable & solid-anchored workstation slot!
     */
    @Nullable
    static BlockPos findRelocationSite(ServerLevel level, AgentPlayer bot, int radius) {
        BlockPos origin = bot.blockPosition();
        int r = Math.max(3, Math.min(radius, 10));
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > r * r) continue;
                for (int dy = -3; dy <= 4; dy++) {
                    BlockPos stand = origin.offset(dx, dy, dz);
                    if (stand.equals(origin) || !level.hasChunkAt(stand)) continue;
                    if (!Pathfinder.isStandable(level, stand, false)
                        || Pathfinder.isWater(level, stand)
                        || Pathfinder.isHazard(level, stand)) {
                        continue;
                    }
                    if (!hasAnyAdjacentPlaceableSlot(level, bot, stand)) continue;
                    double score = dx * dx + dz * dz + Math.abs(dy) * 2.5;
                    if (score < bestScore) {
                        bestScore = score;
                        best = stand.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static boolean hasAnyAdjacentPlaceableSlot(ServerLevel level, AgentPlayer bot, BlockPos stand) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos cand = stand.relative(d);
            if (!level.getBlockState(cand).canBeReplaced()
                || Pathfinder.isWater(level, cand)
                || Pathfinder.isHazard(level, cand)
                || !CompatBridge.canEditClaim(bot, cand)) {
                continue;
            }
            for (Direction ancDir : ANCHOR_ORDER) {
                BlockPos anc = cand.relative(ancDir);
                BlockState ancState = level.getBlockState(anc);
                if (!ancState.getCollisionShape(level, anc).isEmpty() && !Pathfinder.isHazard(level, anc)) {
                    return true;
                }
            }
        }
        return false;
    }
}
