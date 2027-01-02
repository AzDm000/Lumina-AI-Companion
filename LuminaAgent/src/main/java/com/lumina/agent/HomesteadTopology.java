package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Pure Spatial Reachability, Non-Occlusion & Continuous Barrier-Cost Topology Solver.
 *
 * <p>Unifies four emergent shelter & survival behaviors without any hardcoded block-name whitelists
 * (no {@code Blocks.BEDROCK} or {@code Blocks.OBSIDIAN} special cases) and zero magic density limits:</p>
 * <ol>
 *   <li><b>Unified Interaction Stand Solver</b>: shares {@link WorkstationSession#raycastBlockHitFromStand}
 *       (real standing eye height 1.62 + {@code OUTLINE} 7-face probes) with live container opening.</li>
 *   <li><b>Global Station Reachability Invariant {@code I_reach}</b>: verifies that placing a new block keeps
 *       the interior walkable graph {@code G_walk} connected to the doorway AND preserves unobstructed sightlines
 *       + open chest lids for EVERY existing owned station, naturally triggering expansion/relocation when full.</li>
 *   <li><b>Continuous Barrier Cost Physics</b>: maps any obstructing block via vanilla {@code getDestroyProgress}
 *       to real work ticks {@code [1, +inf]}, distinguishing cheap clutter, diamond-pickaxe-breakable obsidian,
 *       tool-insufficient obsidian, and unbreakable bedrock/claims seamlessly.</li>
 *   <li><b>Bounded 3D Weighted Breach / Escape Dijkstra</b>: computes the cheapest physical 3D route out of or
 *       into an enclosure, naturally routing around partial bedrock/obsidian sieges via cheaper walls/floor,
 *       breaching 6-sided obsidian with a diamond pickaxe, or recognizing complete isolation (relocate / seek help).</li>
 * </ol>
 */
public final class HomesteadTopology {

    /** Sentinel cost representing physically unbreakable or protected/claim-denied blocks (+inf). */
    public static final int UNBREAKABLE_COST = 1_000_000_000;

    /** Soft penalty discouraging breaking our own functional stations during breach pathing. */
    public static final int OWNED_STATION_PENALTY = 50_000;

    /** Maximum single-block clearing cost (~12s: clears wood/stone/bricks AND obsidian with diamond pickaxe). */
    public static final int AFFORDABLE_CLEAR_TICKS = 240;

    /** Maximum 2-block breach cost (~22.5s: allows 1x2 diamond-pick obsidian breach 376t, rejects 10000t iron-pick obsidian). */
    public static final int AFFORDABLE_BREACH_TICKS = 450;

    private static final double INTERACT_REACH = MovementPhysics.INTERACT_REACH;
    private static final int[][] HORIZ_DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private HomesteadTopology() {}

    @FunctionalInterface
    public interface BreakCostEvaluator {
        /**
         * Returns the real work cost in ticks to pass through/clear {@code pos} (0 if already passable),
         * or {@link #UNBREAKABLE_COST} if physically unbreakable, claim-denied, or hard-protected.
         */
        int breakTicks(BlockPos pos, BlockState state);
    }

    public enum BreachOutcome {
        /** Zero solid blocks need breaking; unobstructed walkable route exists. */
        FREE_PASSAGE,
        /** One or more affordable blocks (<= AFFORDABLE_BREACH_TICKS) can be mined to open passage. */
        AFFORDABLE_BREACH,
        /** Finite but prohibitive break cost (e.g. obsidian without diamond pickaxe). */
        TOOL_INSUFFICIENT,
        /** Completely sealed behind unbreakable/protected/claim-denied barriers (+inf, e.g. bedrock). */
        SEALED_UNBREAKABLE
    }

    public record ObstructionFinding(
        BlockPos pos,
        String blockId,
        int breakTicks,
        boolean affordable,
        boolean unbreakable,
        String reason
    ) {}

    public record BreachPlan(
        BreachOutcome outcome,
        int totalBreakTicks,
        @Nullable BlockPos firstBlockToMine,
        String dominantBarrierBlockId
    ) {}

    /**
     * Binds continuous barrier cost directly to vanilla MC 1.21.4 mining physics ({@link MovementPhysics#evaluateBestMiningTool})
     * and pre-break protection ({@link SensitiveAuditManager#isProtectedFromAutonomousBreak}).
     */
    public static BreakCostEvaluator liveEvaluator(
        ServerLevel level,
        AgentPlayer bot,
        @Nullable HomesteadManager hm,
        boolean protectOwnedStations
    ) {
        return (pos, state) -> {
            if (state == null || state.isAir() || state.canBeReplaced() || state.getBlock() instanceof DoorBlock) {
                return 0;
            }
            FluidState fluid = state.getFluidState();
            if (fluid.is(FluidTags.LAVA)) {
                return UNBREAKABLE_COST;
            }
            if (state.getDestroySpeed(level, pos) < 0.0f) {
                return UNBREAKABLE_COST;
            }
            if (!CompatBridge.canBreakInClaim(bot, pos)) {
                return UNBREAKABLE_COST;
            }
            if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, pos, state)) {
                return UNBREAKABLE_COST;
            }
            if (protectOwnedStations && hm != null && hm.isOwnedStationPos(pos)) {
                return OWNED_STATION_PENALTY;
            }
            MovementPhysics.MiningOption opt = MovementPhysics.evaluateBestMiningTool(bot, level, pos, state);
            if (opt.bestToolSlot() < 0 || opt.mineTicks() >= 999_999) {
                return UNBREAKABLE_COST;
            }
            return Math.max(1, opt.mineTicks());
        };
    }

    /**
     * Territorial evaluator used strictly for verified interfering obstructions INSIDE Deepseek's own homestead
     * (doorway/porch/aisle blockers, floor splitters, chest-lid locks, station sightline occluders):
     * - Allows reclaiming territory from intrusive non-container player blocks (e.g. a bed or lantern blocking her doorway);
     * - Still strictly protects bedrock, lava, out-of-claim areas, owned stations, portals, and foreign containers/shulkers!
     */
    public static BreakCostEvaluator territorialLiveEvaluator(
        ServerLevel level,
        AgentPlayer bot,
        @Nullable HomesteadManager hm,
        boolean protectOwnedStations
    ) {
        return (pos, state) -> {
            if (state == null || state.isAir() || state.canBeReplaced() || state.getBlock() instanceof DoorBlock) {
                return 0;
            }
            if (state.getFluidState().is(FluidTags.LAVA) || state.getDestroySpeed(level, pos) < 0.0f) {
                return UNBREAKABLE_COST;
            }
            if (!CompatBridge.canBreakInClaim(bot, pos)) {
                return UNBREAKABLE_COST;
            }
            // Never destroy another player's container / block-entity / shulker / portal even on territorial conflict
            if (state.hasBlockEntity()
                || state.is(net.minecraft.tags.BlockTags.SHULKER_BOXES)
                || state.is(net.minecraft.tags.BlockTags.PORTALS)) {
                return UNBREAKABLE_COST;
            }
            if (protectOwnedStations && hm != null && hm.isOwnedStationPos(pos)) {
                return OWNED_STATION_PENALTY;
            }
            MovementPhysics.MiningOption opt = MovementPhysics.evaluateBestMiningTool(bot, level, pos, state);
            if (opt.bestToolSlot() < 0 || opt.mineTicks() >= 999_999) {
                return UNBREAKABLE_COST;
            }
            return Math.max(1, opt.mineTicks());
        };
    }

    /**
     * True if the agent (respecting {@link MovementPhysics#entityHeight()}) can stand safely at {@code pos}
     * under an optional {@code virtualBlocked} overlay. For compact 0.90m hitbox height, only single-block
     * vertical clearance at {@code pos} is required (avoiding split-brain with Pathfinder in 1-high tunnels).
     */
    public static boolean isVirtuallyStandable(BlockGetter level, BlockPos pos, @Nullable Set<BlockPos> virtualBlocked) {
        return isVirtuallyStandable(level, pos, virtualBlocked, null);
    }

    public static boolean isVirtuallyStandable(
        BlockGetter level, BlockPos pos, @Nullable Set<BlockPos> virtualBlocked, @Nullable Set<BlockPos> virtualOpen
    ) {
        if (pos == null) return false;
        boolean requiresHeadCell = MovementPhysics.entityHeight() > 0.98;
        if (virtualBlocked != null && (virtualBlocked.contains(pos) || (requiresHeadCell && virtualBlocked.contains(pos.above())))) {
            return false;
        }
        BlockPos below = pos.below();
        boolean belowSolid;
        if (virtualBlocked != null && virtualBlocked.contains(below)) {
            belowSolid = true;
        } else if (virtualOpen != null && virtualOpen.contains(below)) {
            belowSolid = false;
        } else {
            BlockState belowSt = level.getBlockState(below);
            belowSolid = !belowSt.getCollisionShape(level, below).isEmpty()
                && !belowSt.getFluidState().is(FluidTags.LAVA);
        }
        if (!belowSolid) return false;

        boolean feetVirtuallyOpen = virtualOpen != null && virtualOpen.contains(pos);
        if (!feetVirtuallyOpen) {
            BlockState feet = level.getBlockState(pos);
            if (feet.getFluidState().is(FluidTags.LAVA)) {
                return false;
            }
            boolean feetPassable = feet.getCollisionShape(level, pos).isEmpty() || feet.getBlock() instanceof DoorBlock;
            if (!feetPassable) return false;
        }
        if (!requiresHeadCell) {
            return true;
        }
        if (virtualOpen != null && virtualOpen.contains(pos.above())) {
            return true;
        }
        BlockState head = level.getBlockState(pos.above());
        if (head.getFluidState().is(FluidTags.LAVA)) {
            return false;
        }
        return head.getCollisionShape(level, pos.above()).isEmpty() || head.getBlock() instanceof DoorBlock;
    }

    /**
     * Unified unobstructed stand-tile finder sharing the EXACT {@link WorkstationSession#raycastBlockHitFromStand}
     * eye-height (1.62) + {@code OUTLINE} sightline model used by live container interaction.
     */
    @Nullable
    public static BlockPos findUnobstructedStandPos(
        BlockGetter level,
        BlockPos targetPos,
        BlockPos botPos,
        @Nullable Predicate<BlockPos> preferInsidePredicate
    ) {
        if (level == null || targetPos == null || botPos == null) return null;
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        Vec3 targetCenter = Vec3.atCenterOf(targetPos);
        BlockState targetSt = level.getBlockState(targetPos);
        Set<BlockPos> virtualTarget = (targetSt.isAir() || targetSt.canBeReplaced()) ? Set.of(targetPos.immutable()) : null;

        int raycasts = 0;
        for (int dy = 1; dy >= -2 && raycasts < 24; dy--) {
            for (int dx = -3; dx <= 3 && raycasts < 24; dx++) {
                for (int dz = -3; dz <= 3 && raycasts < 24; dz++) {
                    if (dx == 0 && dz == 0 && dy == 0) continue;
                    if (dx * dx + dz * dz > 10) continue;
                    BlockPos stand = targetPos.offset(dx, dy, dz);
                    if (!isVirtuallyStandable(level, stand, null)) continue;

                    raycasts++;
                    BlockHitResult hit = WorkstationSession.raycastBlockHitFromStand(
                        level, stand, targetPos, INTERACT_REACH, virtualTarget
                    );
                    if (hit == null) continue;

                    double distBot = Math.sqrt(stand.distSqr(botPos));
                    double distRay = Vec3.atBottomCenterOf(stand).add(0.0, WorkstationSession.standingEyeHeight(), 0.0)
                        .distanceTo(targetCenter);
                    boolean inside = preferInsidePredicate != null && preferInsidePredicate.test(stand);
                    double insideBonus = inside ? -8.0 : 0.0;
                    double score = distBot + insideBonus + Math.abs(dy) * 0.35 + distRay * 0.15;
                    if (score < bestScore) {
                        bestScore = score;
                        best = stand.immutable();
                        if (bestScore <= 1.8 && (preferInsidePredicate == null || inside)) {
                            return best;
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * Computes the doorway-connected FLOOR-LEVEL ({@code dy == env.dyMin}) walkable interior graph {@code G_walk}
     * inside {@code env} under optional {@code virtualBlocked} / {@code virtualOpen} overlays.
     * Strictly walks on floor level (never climbs onto chests/furnaces/beds) so disconnected wings are faithfully detected!
     */
    public static Set<BlockPos> computeInteriorWalkableGraph(
        BlockGetter level,
        HomesteadLayout.RoomVolume env,
        BlockPos center,
        Direction out,
        @Nullable Set<BlockPos> virtualBlocked
    ) {
        return computeFloorWalkableGraph(level, env, center, out, virtualBlocked, null);
    }

    public static Set<BlockPos> computeFloorWalkableGraph(
        BlockGetter level,
        HomesteadLayout.RoomVolume env,
        BlockPos center,
        Direction out,
        @Nullable Set<BlockPos> virtualBlocked,
        @Nullable Set<BlockPos> virtualOpen
    ) {
        Set<BlockPos> walkable = new LinkedHashSet<>();
        if (level == null || env == null || center == null || out == null) return walkable;

        int doorU = Math.max(env.uMin + 1, Math.min(env.uMax - 1, 0));
        BlockPos doorInside = HomesteadManager.localToWorld(center, out, doorU, env.dyMin, env.vMin + 1);
        BlockPos anchorFloor = HomesteadManager.localToWorld(center, out, 0, env.dyMin, 0);

        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        if (isStrictlyInsideEnvelope(env, center, out, doorInside)
            && isVirtuallyStandable(level, doorInside, virtualBlocked, virtualOpen)) {
            walkable.add(doorInside);
            queue.add(doorInside);
        } else if (isStrictlyInsideEnvelope(env, center, out, anchorFloor)
            && isVirtuallyStandable(level, anchorFloor, virtualBlocked, virtualOpen)) {
            walkable.add(anchorFloor);
            queue.add(anchorFloor);
        } else {
            BlockPos fallback = null;
            double bestD = Double.POSITIVE_INFINITY;
            for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                    BlockPos p = HomesteadManager.localToWorld(center, out, u, env.dyMin, v);
                    if (isVirtuallyStandable(level, p, virtualBlocked, virtualOpen)) {
                        double d = p.distSqr(doorInside);
                        if (d < bestD) {
                            bestD = d;
                            fallback = p;
                        }
                    }
                }
            }
            if (fallback != null) {
                walkable.add(fallback);
                queue.add(fallback);
            }
        }

        int floorY = center.getY() + env.dyMin;
        while (!queue.isEmpty()) {
            BlockPos cur = queue.poll();
            for (int[] d : HORIZ_DIRS) {
                BlockPos nxt = new BlockPos(cur.getX() + d[0], floorY, cur.getZ() + d[1]);
                if (walkable.contains(nxt)) continue;
                if (!isStrictlyInsideEnvelope(env, center, out, nxt)) continue;
                if (!isVirtuallyStandable(level, nxt, virtualBlocked, virtualOpen)) continue;
                walkable.add(nxt);
                queue.add(nxt);
            }
        }
        return walkable;
    }

    /**
     * Global Non-Occlusion & Walkable Connectivity Invariant ({@code I_reach}):
     * Returns {@code true} iff placing {@code candState} at {@code candPos} (plus optional {@code bedHeadPos}):
     * <ol>
     *   <li>Preserves a non-empty doorway-accessible floor walkable aisle {@code G_walk'} without splitting
     *       previously doorway-connected interior floor areas into disconnected pockets;</li>
     *   <li>Preserves unobstructed interaction sightline (eye + OUTLINE) AND unlocked chest lids for
     *       EVERY live existing station in {@code existingStations};</li>
     *   <li>Provides unobstructed interaction sightline from {@code G_walk'} to {@code candPos} itself.</li>
     * </ol>
     */
    public static boolean verifyGlobalPlacementInvariants(
        BlockGetter level,
        HomesteadLayout.RoomVolume env,
        BlockPos center,
        Direction out,
        Collection<BlockPos> existingStations,
        BlockPos candPos,
        BlockState candState,
        @Nullable BlockPos bedHeadPos
    ) {
        if (level == null || env == null || candPos == null || candState == null) return false;
        Set<BlockPos> virtualBlocked = new HashSet<>();
        virtualBlocked.add(candPos.immutable());
        if (bedHeadPos != null) {
            virtualBlocked.add(bedHeadPos.immutable());
        }

        // 1. Doorway interior threshold must remain enterable & connected to >= 1 standable floor cell
        int doorU = Math.max(env.uMin + 1, Math.min(env.uMax - 1, 0));
        BlockPos doorInside = HomesteadManager.localToWorld(center, out, doorU, env.dyMin, env.vMin + 1);
        if (virtualBlocked.contains(doorInside) || virtualBlocked.contains(doorInside.above())) {
            return false;
        }
        Set<BlockPos> walkBefore = computeFloorWalkableGraph(level, env, center, out, null, null);
        Set<BlockPos> walkAfter = computeFloorWalkableGraph(level, env, center, out, virtualBlocked, null);
        if (walkAfter.isEmpty()) return false;
        boolean doorwayConnected = false;
        for (BlockPos s : walkAfter) {
            if (s.distManhattan(doorInside) <= 1) {
                doorwayConnected = true;
                break;
            }
        }
        if (!doorwayConnected) return false;
        // Never allow placing a station that cuts a doorway-connected floor aisle into disconnected pockets!
        for (BlockPos prevCell : walkBefore) {
            if (!virtualBlocked.contains(prevCell) && !walkAfter.contains(prevCell)) {
                return false;
            }
        }

        // 2. Every existing live station MUST remain reachable from G_walk' AND (if Chest) lid-unlocked!
        if (existingStations != null) {
            for (BlockPos stPos : existingStations) {
                if (stPos == null || virtualBlocked.contains(stPos)) continue;
                BlockState stState = level.getBlockState(stPos);
                if (stState.isAir()) continue;
                // Chest lid preservation: never place a redstone-conducting block directly above an existing chest
                if (stState.getBlock() instanceof ChestBlock && virtualBlocked.contains(stPos.above())) {
                    if (candState.isRedstoneConductor(level, stPos.above())) {
                        return false;
                    }
                }
                boolean stationReachable = false;
                for (BlockPos stand : walkAfter) {
                    if (WorkstationSession.raycastBlockHitFromStand(level, stand, stPos, INTERACT_REACH, virtualBlocked) != null) {
                        stationReachable = true;
                        break;
                    }
                }
                if (!stationReachable) {
                    return false;
                }
            }
        }

        // 3. The newly placed station itself MUST be reachable from G_walk' (using virtualBlocked so candPos is solid!)
        for (BlockPos stand : walkAfter) {
            if (WorkstationSession.raycastBlockHitFromStand(level, stand, candPos, INTERACT_REACH, virtualBlocked) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Audits the shelter for foreign blocking blocks inside INTERIOR / DOORWAY / FRONT_APPROACH or directly
     * occluding an owned station's sightline or chest lid. Returns the highest-priority obstruction (cheapest
     * affordable block first, or an unbreakable/prohibitive barrier if all obstructions exceed clear budget).
     */
    @Nullable
    public static ObstructionFinding findForeignObstruction(
        BlockGetter level,
        HomesteadLayout.RoomVolume env,
        BlockPos center,
        Direction out,
        Predicate<BlockPos> isOwnedBlock,
        Collection<BlockPos> ownedStations,
        BreakCostEvaluator costEval
    ) {
        if (level == null || env == null || center == null || out == null || costEval == null) return null;

        ObstructionFinding bestAffordable = null;
        ObstructionFinding firstProhibitive = null;
        int doorU = Math.max(env.uMin + 1, Math.min(env.uMax - 1, 0));
        boolean requiresHeadCell = MovementPhysics.entityHeight() > 0.98;
        int walkHeadMaxDy = requiresHeadCell ? Math.min(env.dyMax - 1, env.dyMin + 1) : env.dyMin;
        Set<BlockPos> baseFloorWalk = computeFloorWalkableGraph(level, env, center, out, null, null);

        // Pass A (Interference-Only Territorial Audit):
        // Preserve harmless foreign decor/beds placed off the walkway; ONLY flag blocks that actually interfere with
        // porch/doorway entry, the doorway spine walkway, or floor-level room connectivity!
        for (int dy = env.dyMin; dy < env.dyMax; dy++) {
            for (int u = env.uMin; u <= env.uMax; u++) {
                for (int v = env.vMin - 1; v <= env.vMax; v++) {
                    boolean isPorch = (v == env.vMin - 1 && u == doorU && dy >= env.dyMin && dy <= walkHeadMaxDy);
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(env, u, dy, v);
                    if (!isPorch && role != HomesteadLayout.CellRole.INTERIOR && role != HomesteadLayout.CellRole.DOORWAY) {
                        continue;
                    }
                    BlockPos p = HomesteadManager.localToWorld(center, out, u, dy, v);
                    if (isOwnedBlock.test(p)) continue;
                    BlockState st = level.getBlockState(p);
                    if (st.isAir() || st.canBeReplaced() || st.getBlock() instanceof DoorBlock) continue;

                    boolean inDoorwayOrPorch = isPorch || (role == HomesteadLayout.CellRole.DOORWAY && dy <= walkHeadMaxDy);
                    boolean inDoorwayAisle = (role == HomesteadLayout.CellRole.INTERIOR && u == doorU && dy <= walkHeadMaxDy);
                    boolean splitsFloorCorridor = false;
                    if (!inDoorwayOrPorch && !inDoorwayAisle && role == HomesteadLayout.CellRole.INTERIOR && dy == env.dyMin) {
                        Set<BlockPos> openedWalk = computeFloorWalkableGraph(level, env, center, out, null, Set.of(p));
                        if (openedWalk.size() - baseFloorWalk.size() >= 2) {
                            splitsFloorCorridor = true;
                        }
                    }
                    if (!inDoorwayOrPorch && !inDoorwayAisle && !splitsFloorCorridor) {
                        continue; // Non-interfering foreign block -> preserve peacefully!
                    }

                    int ticks = costEval.breakTicks(p, st);
                    if (ticks <= 0) continue;
                    String blockId = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    boolean unbreakable = ticks >= UNBREAKABLE_COST;
                    boolean affordable = ticks <= AFFORDABLE_CLEAR_TICKS;
                    String reason = isPorch ? "doorway_approach_blocked"
                        : (role == HomesteadLayout.CellRole.DOORWAY ? "doorway_blocked"
                            : (splitsFloorCorridor ? "corridor_blocked" : "aisle_blocked"));
                    ObstructionFinding f = new ObstructionFinding(
                        p.immutable(), blockId, ticks, affordable, unbreakable, reason
                    );
                    if (affordable) {
                        if (bestAffordable == null || ticks < bestAffordable.breakTicks()) {
                            bestAffordable = f;
                        }
                    } else if (firstProhibitive == null) {
                        firstProhibitive = f;
                    }
                }
            }
        }
        if (bestAffordable != null) return bestAffordable;

        // Pass B: owned stations occluded in sightline or Chest lid-locked by a non-owned block
        if (ownedStations != null && !ownedStations.isEmpty()) {
            Set<BlockPos> walk = computeInteriorWalkableGraph(level, env, center, out, null);
            for (BlockPos stPos : ownedStations) {
                if (stPos == null) continue;
                BlockState stState = level.getBlockState(stPos);
                if (stState.isAir()) continue;

                // Chest lid locked above by non-owned redstone conductor?
                if (stState.getBlock() instanceof ChestBlock) {
                    BlockPos above = stPos.above();
                    BlockState aboveSt = level.getBlockState(above);
                    if (!aboveSt.isAir() && aboveSt.isRedstoneConductor(level, above) && !isOwnedBlock.test(above)) {
                        int ticks = costEval.breakTicks(above, aboveSt);
                        String bid = BuiltInRegistries.BLOCK.getKey(aboveSt.getBlock()).getPath();
                        ObstructionFinding f = new ObstructionFinding(
                            above.immutable(), bid, ticks,
                            ticks <= AFFORDABLE_CLEAR_TICKS, ticks >= UNBREAKABLE_COST, "chest_lid_blocked"
                        );
                        if (f.affordable()) return f;
                        if (firstProhibitive == null) firstProhibitive = f;
                    }
                }

                // Check if station has ANY unobstructed sightline from G_walk
                boolean reachable = false;
                for (BlockPos stand : walk) {
                    if (WorkstationSession.raycastBlockHitFromStand(level, stand, stPos, INTERACT_REACH, null) != null) {
                        reachable = true;
                        break;
                    }
                }
                if (!reachable && !walk.isEmpty()) {
                    BlockPos nearestStand = null;
                    double bestD = Double.POSITIVE_INFINITY;
                    for (BlockPos s : walk) {
                        double d = s.distSqr(stPos);
                        if (d < bestD) {
                            bestD = d;
                            nearestStand = s;
                        }
                    }
                    if (nearestStand != null) {
                        Vec3 eye = Vec3.atBottomCenterOf(nearestStand).add(0.0, WorkstationSession.standingEyeHeight(), 0.0);
                        BlockHitResult occ = WorkstationSession.firstOccludingHitFromEye(level, eye, stPos, INTERACT_REACH + 1.0);
                        if (occ != null && !isOwnedBlock.test(occ.getBlockPos())) {
                            BlockPos occPos = occ.getBlockPos().immutable();
                            BlockState occSt = level.getBlockState(occPos);
                            int ticks = costEval.breakTicks(occPos, occSt);
                            String bid = BuiltInRegistries.BLOCK.getKey(occSt.getBlock()).getPath();
                            ObstructionFinding f = new ObstructionFinding(
                                occPos, bid, ticks,
                                ticks <= AFFORDABLE_CLEAR_TICKS, ticks >= UNBREAKABLE_COST, "station_sightline_occluded"
                            );
                            if (f.affordable()) return f;
                            if (firstProhibitive == null) firstProhibitive = f;
                        }
                    }
                }
            }
        }
        return firstProhibitive;
    }

    private record NodeEntry(BlockPos pos, int totalCost, int breakTicks, @Nullable BlockPos firstMine) {}

    /**
     * Bounded 3D Weighted Breach / Escape Dijkstra:
     * Finds the minimum-work-cost 3D path from {@code startPos} to any cell satisfying {@code isGoal}
     * within the bounding box {@code [minX..maxX] x [minY..maxY] x [minZ..maxZ]}.
     *
     * <p>Zero hardcoded block names: naturally discovers cheap side-wall/under-floor bypasses around partial
     * obsidian/bedrock sieges, mines 1x2 obsidian when holding a diamond pickaxe, and detects complete
     * {@link BreachOutcome#SEALED_UNBREAKABLE} or {@link BreachOutcome#TOOL_INSUFFICIENT} isolation.</p>
     */
    public static BreachPlan solveWeightedBreachOrEscape(
        BlockGetter level,
        BlockPos startPos,
        Predicate<BlockPos> isGoal,
        int minX, int maxX,
        int minY, int maxY,
        int minZ, int maxZ,
        BreakCostEvaluator costEval,
        boolean allowPillarUp
    ) {
        if (level == null || startPos == null || isGoal == null || costEval == null) {
            return new BreachPlan(BreachOutcome.SEALED_UNBREAKABLE, UNBREAKABLE_COST, null, "unknown");
        }
        if (isGoal.test(startPos)) {
            return new BreachPlan(BreachOutcome.FREE_PASSAGE, 0, null, "");
        }

        PriorityQueue<NodeEntry> open = new PriorityQueue<>(Comparator.comparingInt(NodeEntry::totalCost));
        Map<BlockPos, Integer> bestCost = new HashMap<>();
        Map<String, Integer> barrierCounts = new HashMap<>();

        BlockPos start = startPos.immutable();
        open.add(new NodeEntry(start, 0, 0, null));
        bestCost.put(start, 0);

        NodeEntry bestGoal = null;
        int expansions = 0;
        final int maxExpansions = 1800;

        while (!open.isEmpty() && expansions < maxExpansions) {
            NodeEntry cur = open.poll();
            Integer recorded = bestCost.get(cur.pos);
            if (recorded != null && cur.totalCost > recorded) continue;
            expansions++;

            if (isGoal.test(cur.pos)) {
                bestGoal = cur;
                break;
            }

            // 1. Horizontal moves (flat, step-up +1, step-down -1)
            for (int[] d : HORIZ_DIRS) {
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos nxt = cur.pos.offset(d[0], dy, d[1]);
                    if (!inBox(nxt, minX, maxX, minY, maxY, minZ, maxZ)) continue;
                    // Floor under destination must be non-lava; for horizontal step-down/flat require solid support
                    // unless nxt itself is already a goal outside
                    BlockState belowSt = level.getBlockState(nxt.below());
                    if (belowSt.getFluidState().is(FluidTags.LAVA)) continue;
                    boolean hasFloor = !belowSt.getCollisionShape(level, nxt.below()).isEmpty()
                        || !belowSt.getFluidState().isEmpty();
                    if (!hasFloor && !isGoal.test(nxt)) continue;

                    int moveBreak = 0;
                    BlockPos firstMine = cur.firstMine;

                    // Stepping up requires origin headroom cur.pos.above(2) to be clear/breakable
                    if (dy == 1) {
                        BlockPos upHead = cur.pos.above(2);
                        int cUp = evalCellCost(level, upHead, costEval, barrierCounts);
                        if (cUp >= UNBREAKABLE_COST) continue;
                        if (cUp > 0 && firstMine == null) firstMine = upHead;
                        moveBreak += cUp;
                    }

                    int cFoot = evalCellCost(level, nxt, costEval, barrierCounts);
                    if (cFoot >= UNBREAKABLE_COST) continue;
                    if (cFoot > 0 && firstMine == null) firstMine = nxt;
                    moveBreak += cFoot;

                    int cHead = evalCellCost(level, nxt.above(), costEval, barrierCounts);
                    if (cHead >= UNBREAKABLE_COST) continue;
                    if (cHead > 0 && firstMine == null) firstMine = nxt.above();
                    moveBreak += cHead;

                    int newBreak = cur.breakTicks + moveBreak;
                    int newTotal = cur.totalCost + 1 + moveBreak;
                    Integer prev = bestCost.get(nxt);
                    if (prev == null || newTotal < prev) {
                        bestCost.put(nxt, newTotal);
                        open.add(new NodeEntry(nxt, newTotal, newBreak, firstMine));
                    }
                }
            }

            // 2. Vertical dig-down (tunnel under partial wall siege!)
            BlockPos down = cur.pos.below();
            if (inBox(down, minX, maxX, minY, maxY, minZ, maxZ)) {
                BlockState downFloor = level.getBlockState(down.below());
                if (!downFloor.getFluidState().is(FluidTags.LAVA)
                    && !downFloor.getCollisionShape(level, down.below()).isEmpty()) {
                    int cDown = evalCellCost(level, down, costEval, barrierCounts);
                    if (cDown < UNBREAKABLE_COST) {
                        BlockPos firstMine = cur.firstMine != null ? cur.firstMine : (cDown > 0 ? down : null);
                        int newBreak = cur.breakTicks + cDown;
                        int newTotal = cur.totalCost + 2 + cDown;
                        Integer prev = bestCost.get(down);
                        if (prev == null || newTotal < prev) {
                            bestCost.put(down, newTotal);
                            open.add(new NodeEntry(down, newTotal, newBreak, firstMine));
                        }
                    }
                }
            }

            // 3. Vertical pillar-up (escape upward through breakable roof!)
            if (allowPillarUp) {
                BlockPos up = cur.pos.above();
                if (inBox(up, minX, maxX, minY, maxY, minZ, maxZ)) {
                    BlockPos newHead = up.above();
                    int cHead = evalCellCost(level, newHead, costEval, barrierCounts);
                    if (cHead < UNBREAKABLE_COST) {
                        BlockPos firstMine = cur.firstMine != null ? cur.firstMine : (cHead > 0 ? newHead : null);
                        int newBreak = cur.breakTicks + cHead;
                        int newTotal = cur.totalCost + 3 + cHead;
                        Integer prev = bestCost.get(up);
                        if (prev == null || newTotal < prev) {
                            bestCost.put(up, newTotal);
                            open.add(new NodeEntry(up, newTotal, newBreak, firstMine));
                        }
                    }
                }
            }
        }

        String dominantBarrier = dominantBarrierOf(barrierCounts);
        if (bestGoal == null) {
            return new BreachPlan(BreachOutcome.SEALED_UNBREAKABLE, UNBREAKABLE_COST, null, dominantBarrier);
        }
        if (bestGoal.breakTicks <= 0) {
            return new BreachPlan(BreachOutcome.FREE_PASSAGE, 0, null, "");
        }
        if (bestGoal.breakTicks <= AFFORDABLE_BREACH_TICKS) {
            return new BreachPlan(BreachOutcome.AFFORDABLE_BREACH, bestGoal.breakTicks, bestGoal.firstMine, dominantBarrier);
        }
        // Finite path exists, but exceeds affordable work budget (e.g., obsidian without diamond pickaxe)
        String toolBarrier = dominantBarrier;
        if (toolBarrier.isEmpty() && bestGoal.firstMine != null) {
            toolBarrier = BuiltInRegistries.BLOCK.getKey(level.getBlockState(bestGoal.firstMine).getBlock()).getPath();
        }
        return new BreachPlan(BreachOutcome.TOOL_INSUFFICIENT, bestGoal.breakTicks, bestGoal.firstMine, toolBarrier);
    }

    /** Convenience wrapper: evaluates whether {@code origin} can escape outside a padded box around {@code centerBox}. */
    public static BreachPlan solveEscapeFromBox(
        BlockGetter level,
        BlockPos origin,
        int boxMinX, int boxMaxX,
        int boxMinY, int boxMaxY,
        int boxMinZ, int boxMaxZ,
        BreakCostEvaluator costEval,
        boolean allowPillarUp
    ) {
        int pad = 3;
        int minX = boxMinX - pad, maxX = boxMaxX + pad;
        int minY = Math.max(level.getMinY() + 1, boxMinY - 2);
        int maxY = boxMaxY + 3;
        int minZ = boxMinZ - pad, maxZ = boxMaxZ + pad;

        Predicate<BlockPos> isEscaped = p -> {
            boolean outside = p.getX() <= boxMinX - 2 || p.getX() >= boxMaxX + 2
                || p.getZ() <= boxMinZ - 2 || p.getZ() >= boxMaxZ + 2
                || p.getY() >= boxMaxY + 1;
            return outside && isVirtuallyStandable(level, p, null);
        };
        return solveWeightedBreachOrEscape(level, origin, isEscaped, minX, maxX, minY, maxY, minZ, maxZ, costEval, allowPillarUp);
    }

    /** Convenience wrapper: evaluates whether an external player at {@code botPos} can reach any interior cell of {@code env}. */
    public static BreachPlan solveEntryIntoHomestead(
        BlockGetter level,
        BlockPos startOutside,
        HomesteadLayout.RoomVolume env,
        BlockPos center,
        Direction out,
        BreakCostEvaluator costEval,
        boolean allowPillarUp
    ) {
        int[] worldBounds = envelopeWorldBounds(env, center, out);
        int minX = Math.min(worldBounds[0], startOutside.getX()) - 3;
        int maxX = Math.max(worldBounds[1], startOutside.getX()) + 3;
        int minY = Math.max(level.getMinY() + 1, Math.min(worldBounds[2], startOutside.getY()) - 2);
        int maxY = Math.max(worldBounds[3], startOutside.getY()) + 3;
        int minZ = Math.min(worldBounds[4], startOutside.getZ()) - 3;
        int maxZ = Math.max(worldBounds[5], startOutside.getZ()) + 3;

        Predicate<BlockPos> isInsideWalkable = p ->
            isStrictlyInsideEnvelope(env, center, out, p) && isVirtuallyStandable(level, p, null);

        return solveWeightedBreachOrEscape(
            level, startOutside, isInsideWalkable, minX, maxX, minY, maxY, minZ, maxZ, costEval, allowPillarUp
        );
    }

    /** Returns {@code [minX, maxX, minY, maxY, minZ, maxZ]} in world coordinates for an envelope. */
    public static int[] envelopeWorldBounds(HomesteadLayout.RoomVolume env, BlockPos center, Direction out) {
        BlockPos c1 = HomesteadManager.localToWorld(center, out, env.uMin, env.dyMin - 1, env.vMin);
        BlockPos c2 = HomesteadManager.localToWorld(center, out, env.uMax, env.dyMax, env.vMax);
        return new int[]{
            Math.min(c1.getX(), c2.getX()), Math.max(c1.getX(), c2.getX()),
            Math.min(c1.getY(), c2.getY()), Math.max(c1.getY(), c2.getY()),
            Math.min(c1.getZ(), c2.getZ()), Math.max(c1.getZ(), c2.getZ())
        };
    }

    private static boolean isStrictlyInsideEnvelope(
        HomesteadLayout.RoomVolume env, BlockPos center, Direction out, BlockPos worldPos
    ) {
        int[] b = envelopeWorldBounds(env, center, out);
        // Strictly inside outer walls (uMin+1..uMax-1, vMin+1..vMax-1) and floor..roof-1 (dyMin..dyMax-1)
        return worldPos.getX() > b[0] && worldPos.getX() < b[1]
            && worldPos.getY() >= center.getY() + env.dyMin && worldPos.getY() < center.getY() + env.dyMax
            && worldPos.getZ() > b[4] && worldPos.getZ() < b[5];
    }

    private static int evalCellCost(
        BlockGetter level, BlockPos pos, BreakCostEvaluator costEval, Map<String, Integer> barrierCounts
    ) {
        BlockState st = level.getBlockState(pos);
        int c = costEval.breakTicks(pos, st);
        if (c >= UNBREAKABLE_COST || c > AFFORDABLE_CLEAR_TICKS) {
            if (st != null && !st.isAir()) {
                String bid = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                barrierCounts.merge(bid, 1, Integer::sum);
            }
        }
        return c;
    }

    private static String dominantBarrierOf(Map<String, Integer> counts) {
        String best = "";
        int max = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > max) {
                max = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    private static boolean inBox(BlockPos p, int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        return p.getX() >= minX && p.getX() <= maxX
            && p.getY() >= minY && p.getY() <= maxY
            && p.getZ() >= minZ && p.getZ() <= maxZ;
    }
}
