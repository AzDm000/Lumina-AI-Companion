package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Pure-input survival reflexes (oxygen surfacing, lava/fire self-douse, falling-block dodge,
 * suffocation self-rescue), Next-Best-View (NBV) active perception gaze sweeps, and safe hotbar food selection.
 * Extracted from {@link AgentController}.
 */
final class SurvivalReflexController {
    private final AgentController ctrl;
    private final AgentPlayer bot;

    private int nbvScanHoldTicks = 0;
    private int nbvScanCooldownTicks = 0;
    private float nbvTargetYaw = 0.0f;
    private float nbvTargetPitch = 0.0f;

    SurvivalReflexController(AgentController ctrl, AgentPlayer bot) {
        this.ctrl = ctrl;
        this.bot = bot;
    }

    static boolean shouldSelfExtinguishFire(boolean onFire, boolean inLava, boolean hasFireResistance, float health) {
        if (!onFire || hasFireResistance) return false;
        return !inLava || health < 14.0f;
    }

    void submitSurvivalReflexIntents(EphemeralCleanupAndBoatController cleanupAndBoat, ChannelArbiter arbiter) {
        if (bot.isPassenger()) return;
        ServerLevel level = bot.serverLevel();
        boolean survival = bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;
        MovementExecutor moveExec = ctrl.getMovementExecutor();
        SubjectiveWorldView worldView = ctrl.getWorldView();
        GazeController gaze = ctrl.getGaze();

        if (bot.isInLava() || (bot.isInWater() && !moveExec.isActivelyDiving(bot))) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 25, 0, "swim_float", () -> bot.setJumping(true));
        }

        // Priority 1: Dynamic AquaticProfile Oxygen Reflex
        if (bot.isEyeInFluid(FluidTags.WATER)) {
            AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
            double depthToBreath = AquaticPhysics.estimateObservedDepthToBreath(
                worldView.getVoxelGrid(), level, worldView, bot.blockPosition()
            );
            if (aquaProfile.needsEmergencySurface(depthToBreath)) {
                BlockPos breathTarget = worldView.getVoxelGrid().findNearestBreathSource(bot.blockPosition(), 14);
                if (breathTarget == null && !Pathfinder.isPassable(level, bot.blockPosition().above())) {
                    breathTarget = findNearestSafeShore(level, bot.blockPosition(), 8);
                }
                final BlockPos targetPos = breathTarget;
                if (targetPos != null) {
                    Vec3 breathAim = Vec3.atCenterOf(targetPos);
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 96, 2, "drown_escape_look",
                        () -> gaze.trackPoint(bot, breathAim, 1.35f, false));
                }
                arbiter.submit(ChannelArbiter.Channel.MOVE, 97, 2, "drown_escape", () -> {
                    bot.setShiftKeyDown(false);
                    bot.setJumping(true);
                    if (targetPos != null) {
                        MovementExecutor.projectWorldMoveToInputs(
                            bot, Vec3.atCenterOf(targetPos).subtract(bot.position()), true, false
                        );
                    }
                });
            }
        }

        // Priority 2: Lava / Fire Escape + self-douse with WATER_BUCKET
        boolean hasFireRes = bot.hasEffect(MobEffects.FIRE_RESISTANCE);
        if (survival && (bot.isInLava() || bot.isOnFire())) {
            if (!level.dimensionType().ultraWarm() && !cleanupAndBoat.hasFireWaterPickupPending()
                && shouldSelfExtinguishFire(bot.isOnFire(), bot.isInLava(), hasFireRes, bot.getHealth())) {
                int waterSlot = InventoryManager.findWaterBucketInHotbar(bot.getInventory());
                if (waterSlot < 0) {
                    int l2Water = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.WATER_BUCKET));
                    if (l2Water >= 9) {
                        waterSlot = HomesteadManager.promoteToHotbar(bot.getInventory(), l2Water);
                    }
                }
                BlockPos feetPos = bot.blockPosition();
                BlockPos belowPos = feetPos.below();
                if (waterSlot >= 0 && !level.getBlockState(belowPos).isAir() && CompatBridge.canUseBucketInClaim(bot, feetPos)) {
                    final int useSlot = waterSlot;
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 98, 2, "fire_douse_look",
                        () -> gaze.trackAngles(bot, bot.getYRot(), 88.0f, 1.55f, false, 1.5f));
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 98, 2, "fire_douse", true, () -> {
                        arbiter.selectHotbarSlot(bot, useSlot);
                        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(belowPos).add(0, 0.5, 0), Direction.UP, belowPos, false);
                        bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                        arbiter.swingMainHand(bot);
                        BlockState afterWater = level.getBlockState(feetPos);
                        if (FallMitigation.isFluidSourcePresent(level, feetPos)) {
                            EphemeralBlockTracker.recordPlacedBlock(level, feetPos, afterWater, "fire_douse");
                        }
                        cleanupAndBoat.scheduleFireWaterPickup(feetPos);
                    });
                }
            }
            if (bot.isInLava()) {
                BlockPos shore = findNearestSafeShore(level, bot.blockPosition(), 6);
                arbiter.submit(ChannelArbiter.Channel.MOVE, 98, 2, "lava_escape", () -> {
                    bot.setJumping(true);
                    if (shore != null) {
                        MovementExecutor.projectWorldMoveToInputs(bot, Vec3.atBottomCenterOf(shore).subtract(bot.position()), true, false);
                    }
                });
            }
        }

        // Priority 3: Reactive Falling-Block Dodge & Suffocation Escape (5Hz idle poll, immediate if hurt/suffocating)
        if (survival && ((bot.tickCount & 3) == 0 || bot.hurtTime > 0 || bot.isInWall())) {
            var fallingBox = bot.getBoundingBox().inflate(0.85, 0.0, 0.85).expandTowards(0.0, 5.0, 0.0);
            var fallingList = level.getEntitiesOfClass(
                FallingBlockEntity.class,
                fallingBox,
                e -> e.isAlive() && e.getY() > bot.getY() + 0.35 && e.getDeltaMovement().y < -0.02
            );
            if (!fallingList.isEmpty()) {
                moveExec.cancelProgressiveMining(level);
                BlockPos dodgePos = findSafeLateralDodgeTile(level, bot.blockPosition());
                if (dodgePos != null) {
                    Vec3 dodgeCenter = Vec3.atBottomCenterOf(dodgePos);
                    arbiter.submit(ChannelArbiter.Channel.MOVE, 96, 3, "falling_block_dodge",
                        () -> MovementExecutor.projectWorldMoveToInputs(bot, dodgeCenter.subtract(bot.position()), true, false));
                }
            }

            if (bot.isInWall()) {
                BlockPos eyeBlock = BlockPos.containing(bot.getEyePosition());
                BlockState eyeState = level.getBlockState(eyeBlock);
                BlockPos breakPos = (!eyeState.isAir() && eyeState.getDestroySpeed(level, eyeBlock) >= 0.0f)
                    ? eyeBlock
                    : bot.blockPosition();
                BlockState breakState = level.getBlockState(breakPos);
                if (!breakState.isAir() && breakState.getDestroySpeed(level, breakPos) >= 0.0f
                    && CompatBridge.canEditClaim(bot, breakPos)) {
                    moveExec.tickProgressiveMineBlock(
                        bot, level, gaze, breakPos, arbiter, "suffocation_rescue", false, true
                    );
                }
            }
        }
    }

    void submitNbvActiveGazeIntent(int recentCombatTicks, ChannelArbiter arbiter) {
        if (bot.isPassenger() || recentCombatTicks > 0) {
            nbvScanHoldTicks = 0;
            return;
        }
        if (nbvScanCooldownTicks > 0) {
            nbvScanCooldownTicks--;
            return;
        }
        GazeController gaze = ctrl.getGaze();
        if (nbvScanHoldTicks > 0) {
            nbvScanHoldTicks--;
            final float ty = nbvTargetYaw;
            final float tp = nbvTargetPitch;
            arbiter.submit(ChannelArbiter.Channel.LOOK, 42, 0, "nbv_active_scan",
                () -> gaze.trackAngles(bot, ty, tp, 0.72f, false, 8.0f));
            if (nbvScanHoldTicks == 0) {
                nbvScanCooldownTicks = 12;
            }
            return;
        }
        SubjectiveWorldView worldView = ctrl.getWorldView();
        LocalVoxelGrid.NbvResult nbv = worldView.getLastNbv();
        boolean enclosedOrCave = worldView.isSubterranean(bot.serverLevel(), bot.blockPosition())
            || (nbv.opticalFrontierCount() >= 8 && nbv.opennessRatio() < 0.55);
        if (!enclosedOrCave || nbv.bestGain() < 3.5) return;

        float yawDiff = Math.abs(Mth.wrapDegrees(nbv.bestYawDeg() - bot.getYRot()));
        float pitchDiff = Math.abs(nbv.bestPitchDeg() - bot.getXRot());
        if (yawDiff < 24.0f && pitchDiff < 18.0f) return;

        nbvTargetYaw = nbv.bestYawDeg();
        nbvTargetPitch = nbv.bestPitchDeg();
        nbvScanHoldTicks = 8;
        final float ty = nbvTargetYaw;
        final float tp = nbvTargetPitch;
        arbiter.submit(ChannelArbiter.Channel.LOOK, 42, 0, "nbv_active_scan",
            () -> gaze.trackAngles(bot, ty, tp, 0.72f, false, 8.0f));
    }

    @Nullable
    static BlockPos findSafeLateralDodgeTile(ServerLevel level, BlockPos origin) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos cand = origin.relative(d);
            if (Pathfinder.isPassable(level, cand)
                && !Pathfinder.isHazard(level, cand)
                && !level.getBlockState(cand.below()).getCollisionShape(level, cand.below()).isEmpty()) {
                return cand.immutable();
            }
        }
        return null;
    }

    @Nullable
    static BlockPos findNearestSafeShore(ServerLevel level, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = 2; dy >= -1; dy--) {
                    BlockPos cand = origin.offset(dx, dy, dz);
                    if (Pathfinder.isStandable(level, cand, false) && !Pathfinder.isHazard(level, cand)
                        && !Pathfinder.isHazard(level, cand.below()) && !Pathfinder.isWater(level, cand)) {
                        double dSq = cand.distSqr(origin);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = cand;
                        }
                        break;
                    }
                }
            }
        }
        return best;
    }

    int findGoldenAppleSlot() {
        int bestSlot = -1;
        int bestRank = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (st.is(Items.ENCHANTED_GOLDEN_APPLE) && bestRank < 2) {
                bestRank = 2;
                bestSlot = i;
            } else if (st.is(Items.GOLDEN_APPLE) && bestRank < 1) {
                bestRank = 1;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    int findRoutineSafeFoodSlot() {
        int bestSlot = -1;
        double bestQuality = -1.0;
        ServerLevel level = bot.serverLevel();
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (st.isEmpty() || st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE)) continue;
            if (!HomesteadManager.isSafeQualityFood(level, st)) continue;
            var props = st.get(DataComponents.FOOD);
            if (props != null && bot.canEat(props.canAlwaysEat())) {
                double q = props.nutrition() * 2.0 + props.saturation() * 3.0;
                if (q > bestQuality) {
                    bestQuality = q;
                    bestSlot = i;
                }
            }
        }
        if (bestSlot < 0 && bot.getFoodData().getFoodLevel() <= 6) {
            for (int i = 0; i < 9; i++) {
                ItemStack st = bot.getInventory().getItem(i);
                if (!HomesteadManager.isCookableRawFood(level, st)) continue;
                var props = st.get(DataComponents.FOOD);
                if (props != null && bot.canEat(props.canAlwaysEat())) {
                    return i;
                }
            }
        }
        return bestSlot;
    }

    int findEdibleSlot() {
        int routine = findRoutineSafeFoodSlot();
        return routine >= 0 ? routine : findGoldenAppleSlot();
    }

    boolean hasAnyFoodInInventory() {
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            if (!inv.getItem(i).isEmpty() && inv.getItem(i).has(DataComponents.FOOD)) return true;
        }
        for (ItemStack st : inv.offhand) {
            if (!st.isEmpty() && st.has(DataComponents.FOOD)) return true;
        }
        return false;
    }
}
