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
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Pure geometric column surface sampling, continuous swept-volume AABB clearance,
 * and terrain passability/hazard predicates shared by {@link Pathfinder} and navigation controllers.
 */
final class ColumnSurfaceIndex {
    static final double MAX_AUTO_STEP = MovementPhysics.MAX_AUTO_STEP;
    static final double MIN_STEP_CLEARANCE = 0.02;
    static final double MIN_SUPPORT_SPAN = 0.35;

    record CachedColumn(int minY, int maxY, double[] surfaces) {}

    private ColumnSurfaceIndex() {}

    static long colXZKey(int x, int z) {
        return (((long) x & 0xFFFFFFFFL) << 32) | ((long) z & 0xFFFFFFFFL);
    }

    static BlockState getState(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return wv != null ? wv.getBelievedState(level, pos) : level.getBlockState(pos);
    }

    static double[] sampleColumnCached(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Map<Long, CachedColumn> cache,
        int x, int z, int minY, int maxY, @Nullable AgentPlayer bot
    ) {
        long k = colXZKey(x, z);
        CachedColumn existing = cache.get(k);
        if (existing != null && minY >= existing.minY() && maxY <= existing.maxY()) {
            return existing.surfaces();
        }
        int newMin = existing != null ? Math.min(existing.minY(), minY - 4) : (minY - 4);
        int newMax = existing != null ? Math.max(existing.maxY(), maxY + 4) : (maxY + 4);
        double[] sampled = sampleColumnSurfaces(level, wv, x, z, newMin, newMax, bot);
        cache.put(k, new CachedColumn(newMin, newMax, sampled));
        return sampled;
    }

    static double findBestSurfaceCached(
        ServerLevel level, @Nullable SubjectiveWorldView wv, Map<Long, CachedColumn> cache,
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

    private static final double[] EMPTY_SURFACES = new double[0];

    static double[] sampleColumnSurfaces(
        ServerLevel level, @Nullable SubjectiveWorldView wv, int x, int z,
        int minBlockY, int maxBlockY, @Nullable AgentPlayer bot
    ) {
        if (!level.hasChunk(x >> 4, z >> 4)) return EMPTY_SURFACES;
        int clampedMin = Math.max(level.getMinY() + 1, minBlockY);
        int clampedMax = Math.min(level.getMaxY() - 2, maxBlockY);
        if (clampedMin > clampedMax) return EMPTY_SURFACES;

        double[] buf = new double[16];
        int count = 0;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos(x, clampedMin, z);
        for (int y = clampedMin; y <= clampedMax; y++) {
            mp.setY(y);
            BlockState st = getState(level, wv, mp);
            if (st.isAir()) continue;
            if (st.is(BlockTags.CLIMBABLE)) {
                count = addUniqueSurface(buf, count, y);
                continue;
            }
            if (st.getFluidState().is(FluidTags.WATER)) {
                if (isBreathableWaterSurface(level, wv, mp)) {
                    count = addUniqueSurface(buf, count, y);
                }
                continue;
            }
            if (isInteractiveDoorOrGateState(level, st, mp, bot)) continue;
            if (st.is(Blocks.POWDER_SNOW)) {
                if (bot != null && bot.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS)) {
                    count = addUniqueSurface(buf, count, y + 1.0);
                }
                continue;
            }
            if (isDirectContactHazard(st)) continue;

            MovementPhysics.SurfaceContract contract = MovementPhysics.profileSupportSurface(level, mp, st, bot);
            if (!contract.passableSupport()) continue;

            VoxelShape shape = st.getCollisionShape(level, mp);
            if (shape.isEmpty()) continue;
            if (Block.isShapeFullBlock(shape)) {
                count = addUniqueSurface(buf, count, y + 1.0);
                continue;
            }
            for (AABB box : shape.toAabbs()) {
                double spanX = box.maxX - box.minX;
                double spanZ = box.maxZ - box.minZ;
                if (spanX < MIN_SUPPORT_SPAN || spanZ < MIN_SUPPORT_SPAN) continue;
                count = addUniqueSurface(buf, count, y + box.maxY);
            }
        }
        if (count == 0) return EMPTY_SURFACES;
        return java.util.Arrays.copyOf(buf, count);
    }

    private static int addUniqueSurface(double[] buf, int count, double y) {
        if (count >= buf.length) return count;
        for (int i = 0; i < count; i++) {
            if (Math.abs(buf[i] - y) < 0.05) return count;
        }
        buf[count] = y;
        return count + 1;
    }

    private static boolean isInteractiveDoorOrGateState(
        ServerLevel level, BlockState st, BlockPos pos, @Nullable AgentPlayer bot
    ) {
        Block b = st.getBlock();
        boolean isOpenable = (b instanceof DoorBlock d && d.type().canOpenByHand())
            || (b instanceof FenceGateBlock);
        if (!isOpenable) return false;
        return bot == null || CompatBridge.canUseDoorInClaim(bot, pos);
    }

    static double findBestSurfaceInColumn(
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

    static boolean hasEntityClearance(
        ServerLevel level, @Nullable SubjectiveWorldView wv,
        double cx, double footY, double cz, double width, double height, @Nullable AgentPlayer bot
    ) {
        return hasSweptClearance(level, wv, cx, footY + MIN_STEP_CLEARANCE, footY + height, cz, width, bot);
    }

    static boolean hasSweptClearance(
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

    static boolean hasJumpHeadClearance(ServerLevel level, BlockPos pos) {
        double h = MovementPhysics.entityHeight();
        return hasSweptClearance(level, null, pos.getX() + 0.5, pos.getY() + MIN_STEP_CLEARANCE,
            pos.getY() + MovementPhysics.jumpApexHeight(0) + h, pos.getZ() + 0.5, MovementPhysics.entityWidth(), null);
    }

    static double getSupportHeight(ServerLevel level, BlockPos pos) {
        VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
        return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
    }

    static boolean isLowWalkableBlock(ServerLevel level, BlockPos pos) {
        double h = getSupportHeight(level, pos);
        return h > 0.0 && h <= MAX_AUTO_STEP;
    }

    static boolean isStandable(ServerLevel level, BlockPos pos, boolean allowFly) {
        if (allowFly) return isPassable(level, pos);
        double surf = findBestSurfaceInColumn(level, null, pos.getX(), pos.getZ(), pos.getY() - 0.5, pos.getY() + 0.5, pos.getY(), null);
        if (Double.isNaN(surf)) return false;
        BlockPos support = BlockPos.containing(pos.getX() + 0.5, surf - 0.08, pos.getZ() + 0.5);
        MovementPhysics.SurfaceContract c = MovementPhysics.profileSupportSurface(level, support, level.getBlockState(support), null);
        return !c.isTransient();
    }

    static boolean isTallBarrier(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.getBlock() instanceof FenceBlock || st.getBlock() instanceof WallBlock;
    }

    static boolean isPassable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.getFluidState().is(FluidTags.LAVA)) return false;
        if (st.isAir() || isInteractiveDoorOrGate(level, null, pos, null)) return true;
        return st.getCollisionShape(level, pos).isEmpty();
    }

    static boolean isFullSolidTop(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).isFaceSturdy(level, pos, Direction.UP);
    }

    static boolean isFullFlatBlock(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).isCollisionShapeFullBlock(level, pos);
    }

    static boolean hasAdjacentSolidSupport(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            BlockPos adj = pos.relative(dir);
            if (!getState(level, wv, adj).getCollisionShape(level, adj).isEmpty()) return true;
        }
        return false;
    }

    static boolean hasRideableVehicleAt(ServerLevel level, BlockPos pos) {
        return !level.getEntitiesOfClass(AbstractBoat.class, new AABB(pos).inflate(1.0), b -> b.isAlive()).isEmpty();
    }

    static boolean isHandOpenableTrapdoor(BlockState state) {
        return state.getBlock() instanceof TrapDoorBlock && !state.is(Blocks.IRON_TRAPDOOR);
    }

    static boolean isInteractiveDoorOrGate(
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

    static boolean isClimbable(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return getState(level, wv, pos).is(BlockTags.CLIMBABLE);
    }

    static boolean isWater(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return getState(level, wv, pos).getFluidState().is(FluidTags.WATER);
    }

    static boolean isBreathableWaterSurface(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        if (!isWater(level, wv, pos)) return false;
        BlockPos above = pos.above();
        BlockState aboveSt = getState(level, wv, above);
        return !aboveSt.getFluidState().is(FluidTags.WATER)
            && !isDirectContactHazard(aboveSt)
            && aboveSt.getCollisionShape(level, above).isEmpty();
    }

    static boolean isDirectContactHazard(BlockState st) {
        if (st.getFluidState().is(FluidTags.LAVA)) return true;
        return st.is(Blocks.FIRE) || st.is(Blocks.SOUL_FIRE) || st.is(Blocks.CACTUS)
            || st.is(Blocks.CAMPFIRE) || st.is(Blocks.SOUL_CAMPFIRE)
            || st.is(Blocks.WITHER_ROSE) || st.is(Blocks.SWEET_BERRY_BUSH);
    }

    static boolean isLethalUnmitigatedHazard(
        ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos landPos,
        BlockState supportState, MovementPhysics.SurfaceContract contract
    ) {
        if (!contract.passableSupport()) return true;
        BlockState at = getState(level, wv, landPos);
        if (isDirectContactHazard(at) || isDirectContactHazard(supportState)) return true;
        if (at.is(Blocks.POWDER_SNOW) && !contract.passableSupport()) return true;
        return false;
    }

    static boolean isHazard(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (isDirectContactHazard(st)) return true;
        return st.getBlock() instanceof MagmaBlock || st.is(Blocks.POWDER_SNOW);
    }

    static double specialBlockPenalty(ServerLevel level, BlockPos pos) {
        BlockState below = level.getBlockState(pos.below());
        float sf = Math.max(0.2f, below.getBlock().getSpeedFactor());
        double penalty = (sf < 0.99f) ? (MovementPhysics.WALK_ONE_BLOCK_COST / sf - MovementPhysics.WALK_ONE_BLOCK_COST) : 0.0;
        if (level.getBlockState(pos).is(Blocks.COBWEB)) penalty += 22.0;
        return penalty;
    }
}
