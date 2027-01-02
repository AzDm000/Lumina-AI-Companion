package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * RAII ephemeral footprint cleanup (fluids/blocks/workstations), fire-douse water reclaim,
 * and vanilla boat deployment/rowing/shoreline-reclaim lifecycle. Extracted from {@link AgentController}.
 */
final class EphemeralCleanupAndBoatController {
    private final AgentController ctrl;
    private final AgentPlayer bot;

    @Nullable private BlockPos cleanupTrackedPos = null;
    private double cleanupBestDistSq = Double.POSITIVE_INFINITY;
    private int cleanupStallTicks = 0;

    @Nullable private BlockPos fireWaterPickupPos = null;
    private int fireWaterPickupDelay = 0;
    private int fireWaterPickupRetries = 0;

    @Nullable private UUID lastOwnedBoatUuid = null;
    private long reclaimBoatUntilMs = 0L;

    EphemeralCleanupAndBoatController(AgentController ctrl, AgentPlayer bot) {
        this.ctrl = ctrl;
        this.bot = bot;
    }

    boolean hasFireWaterPickupPending() {
        return fireWaterPickupPos != null;
    }

    void scheduleFireWaterPickup(BlockPos pos) {
        this.fireWaterPickupPos = pos.immutable();
        this.fireWaterPickupDelay = 8;
        this.fireWaterPickupRetries = 0;
    }

    void tickCleanupFootprint(
        EphemeralBlockTracker.FootprintEntry target,
        ExplicitBlockTaskExecutor blockTasks,
        ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();
        BlockPos pos = target.pos();
        MovementExecutor moveExec = ctrl.getMovementExecutor();
        if (!pos.equals(cleanupTrackedPos)) {
            cleanupTrackedPos = pos.immutable();
            cleanupBestDistSq = Double.POSITIVE_INFINITY;
            cleanupStallTicks = 0;
        }
        if (!level.hasChunkAt(pos)) {
            ctrl.navigateToward(pos, false, false);
            return;
        }

        double curDistSq = bot.position().distanceToSqr(Vec3.atCenterOf(pos));
        if (curDistSq + 0.05 < cleanupBestDistSq) {
            cleanupBestDistSq = curDistSq;
            cleanupStallTicks = 0;
        } else if (moveExec.hasRecentMiningAdvance(pos, level.getGameTime())) {
            cleanupStallTicks = 0;
        } else if (++cleanupStallTicks > 120) {
            EphemeralBlockTracker.deferEntry(level, pos, 60_000L);
            moveExec.clear();
            cleanupTrackedPos = null;
            cleanupBestDistSq = Double.POSITIVE_INFINITY;
            cleanupStallTicks = 0;
            return;
        }

        if (target.isFluidSource) {
            if (!FallMitigation.isFluidSourcePresent(level, pos)) {
                EphemeralBlockTracker.markRemoved(level, pos);
                return;
            }
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) > MovementPhysics.INTERACT_REACH) {
                ctrl.navigateToward(pos, false, false);
                return;
            }
            int emptySlot = InventoryManager.findEmptyBucketInHotbar(bot.getInventory());
            if (emptySlot < 0) {
                int l2Bucket = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.BUCKET));
                if (l2Bucket >= 9) {
                    ctrl.getLoadoutPrep().requestSlotFetch(l2Bucket);
                }
                return;
            }
            arbiter.submit(ChannelArbiter.Channel.LOOK, 70, 1, "cleanup_fluid_look",
                () -> ctrl.getGaze().trackPoint(bot, Vec3.atCenterOf(pos), 1.0f, false));
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 70, 1, "cleanup_fluid", true, () -> {
                if (FallMitigation.tryScoopFluidSource(bot, level, pos, emptySlot)) {
                    EphemeralBlockTracker.markRemoved(level, pos);
                    cleanupTrackedPos = null;
                    cleanupStallTicks = 0;
                }
            });
            return;
        }

        if (!MovementExecutor.canMineFromEye(level, bot, pos, MovementPhysics.INTERACT_REACH)) {
            ctrl.navigateToward(NavigationGoal.InteractTarget.of(pos, null), false, false);
            return;
        }
        moveExec.clearPathOnly();

        if (blockTasks.drainContainerViaSessionIfOccupied(level, pos, arbiter, "raii_drain_ephemeral")) {
            cleanupStallTicks = 0;
            return;
        }

        final BlockPos cleanPos = pos.immutable();
        moveExec.tickProgressiveMineBlock(bot, level, ctrl.getGaze(), cleanPos, arbiter, "cleanup_ephemeral", false, true, -1, () -> {
            EphemeralBlockTracker.markRemoved(level, cleanPos);
            ctrl.getAutonomyEngine().recordSelfHarvestSpot(cleanPos);
            if (cleanPos.equals(cleanupTrackedPos)) {
                cleanupTrackedPos = null;
                cleanupBestDistSq = Double.POSITIVE_INFINITY;
                cleanupStallTicks = 0;
            }
        });
    }

    void tickFireEscapeWaterPickup(ChannelArbiter arbiter) {
        if (fireWaterPickupPos == null || --fireWaterPickupDelay > 0) return;
        ServerLevel level = bot.serverLevel();
        BlockPos pos = fireWaterPickupPos;

        if (!FallMitigation.isFluidSourcePresent(level, pos)) {
            EphemeralBlockTracker.markRemoved(level, pos);
            fireWaterPickupPos = null;
            fireWaterPickupRetries = 0;
            return;
        }
        double reach = MovementPhysics.BLOCK_INTERACT_REACH;
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > reach * reach || ++fireWaterPickupRetries > 20) {
            fireWaterPickupPos = null;
            fireWaterPickupRetries = 0;
            return;
        }
        int emptySlot = InventoryManager.findEmptyBucketInHotbar(bot.getInventory());
        if (emptySlot < 0) return;

        arbiter.submit(ChannelArbiter.Channel.LOOK, 91, 1, "fire_pickup_look",
            () -> ctrl.getGaze().trackPoint(bot, Vec3.atCenterOf(pos), 1.35f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 91, 1, "fire_pickup", true, () -> {
            if (FallMitigation.tryScoopFluidSource(bot, level, pos, emptySlot)) {
                EphemeralBlockTracker.markRemoved(level, pos);
                fireWaterPickupPos = null;
                fireWaterPickupRetries = 0;
            }
        });
    }

    void tickBoatDrive(AbstractBoat boat, BlockPos dest) {
        double dx = (dest.getX() + 0.5) - boat.getX();
        double dz = (dest.getZ() + 0.5) - boat.getZ();
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist <= 2.5) {
            boat.setInput(false, false, false, false);
            bot.stopRiding();
            scheduleBoatReclaimIfOwned(boat);
            return;
        }
        float targetYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float yawDiff = Mth.wrapDegrees(targetYaw - boat.getYRot());
        boolean turnLeft = yawDiff < -8.0f;
        boolean turnRight = yawDiff > 8.0f;
        boolean forward = Math.abs(yawDiff) < 68.0f;
        boat.setInput(turnLeft, turnRight, forward, false);

        double yawRad = Math.toRadians(boat.getYRot());
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        BlockPos ahead = BlockPos.containing(boat.getX() + fwdX * 1.5, boat.getY(), boat.getZ() + fwdZ * 1.5);
        if (!Pathfinder.isWater(bot.serverLevel(), ahead) && !bot.serverLevel().getBlockState(ahead.below()).isAir()
            && !Pathfinder.isWater(bot.serverLevel(), ahead.below())) {
            boat.setInput(false, false, false, false);
            bot.stopRiding();
            scheduleBoatReclaimIfOwned(boat);
        }
    }

    void scheduleBoatReclaimIfOwned(AbstractBoat boat) {
        if (lastOwnedBoatUuid != null && lastOwnedBoatUuid.equals(boat.getUUID())) {
            reclaimBoatUntilMs = System.currentTimeMillis() + 5000L;
        }
    }

    void tickBoatReclaim(ChannelArbiter arbiter) {
        if (lastOwnedBoatUuid == null || reclaimBoatUntilMs <= 0L) return;
        long now = System.currentTimeMillis();
        if (now > reclaimBoatUntilMs || bot.isPassenger() || ctrl.isInTightMeleeCrisis()
            || bot.isInLava() || bot.getInventory().getFreeSlot() < 0) {
            reclaimBoatUntilMs = 0L;
            return;
        }
        ServerLevel level = bot.serverLevel();
        Entity ent = level.getEntity(lastOwnedBoatUuid);
        if (!(ent instanceof AbstractBoat boat) || !boat.isAlive() || !boat.getPassengers().isEmpty()) {
            lastOwnedBoatUuid = null;
            reclaimBoatUntilMs = 0L;
            return;
        }
        if (bot.distanceToSqr(boat) > 30.25) {
            reclaimBoatUntilMs = 0L;
            return;
        }
        Vec3 boatCenter = boat.position().add(0.0, 0.35, 0.0);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 54, 1, "reclaim_boat_look",
            () -> ctrl.getGaze().trackPoint(bot, boatCenter, 1.1f, false));
        if (bot.distanceToSqr(boat) > 12.25) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 54, 0, "reclaim_boat_move",
                () -> MovementExecutor.projectWorldMoveToInputs(bot, boat.position().subtract(bot.position()), false, false));
        } else {
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 54, 1, "reclaim_boat", false, () -> {
                if (!GazeController.isLookAligned(bot, boatCenter, 34.0f)) return;
                bot.attack(boat);
                arbiter.swingMainHand(bot);
            });
        }
    }

    void tryDeployBoatInWater(BlockPos dest, ChannelArbiter arbiter) {
        if (!ctrl.getBlackboard().autoBoatCrossing || bot.isPassenger() || !bot.isInWater()) return;
        if (bot.blockPosition().distSqr(dest) < 49.0) return;
        int boatSlot = InventoryManager.findBoatInHotbar(bot.getInventory());
        if (boatSlot < 0) return;

        Vec3 dir = Vec3.atBottomCenterOf(dest).subtract(bot.position()).normalize();
        BlockPos ahead = BlockPos.containing(bot.getX() + dir.x * 3.0, bot.getY(), bot.getZ() + dir.z * 3.0);
        if (!Pathfinder.isWater(bot.serverLevel(), ahead)) return;

        Vec3 aim = Vec3.atCenterOf(ahead);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 1, "deploy_boat_look",
            () -> ctrl.getGaze().trackPoint(bot, aim, 1.15f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 52, 1, "deploy_boat", true, () -> {
            if (!GazeController.isLookAligned(bot, aim, 32.0f)) return;
            deployAndBoardBoat(boatSlot, arbiter);
        });
    }

    private void deployAndBoardBoat(int boatSlot, ChannelArbiter arbiter) {
        arbiter.selectHotbarSlot(bot, boatSlot);
        bot.gameMode.useItem(bot, bot.serverLevel(), bot.getMainHandItem(), InteractionHand.MAIN_HAND);
        List<AbstractBoat> boats = bot.serverLevel().getEntitiesOfClass(
            AbstractBoat.class, bot.getBoundingBox().inflate(3.0), b -> b.isAlive() && b.getPassengers().isEmpty()
        );
        if (!boats.isEmpty()) {
            AbstractBoat boat = boats.get(0);
            lastOwnedBoatUuid = boat.getUUID();
            reclaimBoatUntilMs = 0L;
            bot.interactOn(boat, InteractionHand.MAIN_HAND);
        }
    }
}
