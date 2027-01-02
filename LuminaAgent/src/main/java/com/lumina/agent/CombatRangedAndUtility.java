package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Ranged weapon execution (Bow / Crossbow / Trident), A6 corner hold-angle / snap-fire state,
 * analytical ballistic lead solver, and tactical utility item deployment (Pearls / Wind Charges /
 * Cobwebs / Splash Potions). Extracted from {@link CombatBehavior}.
 */
final class CombatRangedAndUtility {
    enum HoldAngleOutcome {
        NONE,
        HOLDING,
        SNAP_FIRE
    }

    private final AgentController ctrl;
    private final AgentPlayer bot;
    private final CombatBehavior parent;

    private int rangedDrawTicks = 0;
    private long tridentReturnLockUntilMs = 0L;
    private int tridentCountBeforeThrow = 0;

    private int utilityCooldownTicks = 0;
    @Nullable private WeaponArsenal.UtilityPick pendingUtility = null;
    private int pendingUtilityTicks = 0;
    @Nullable private UUID pendingUtilityTargetUuid = null;
    private float pendingUtilityAimError = 99.0f;

    // A6 corner hold-angle state
    private long holdAngleUntilMs = 0L;
    @Nullable private Vec3 peekCornerPos = null;
    @Nullable private UUID holdAngleTargetUuid = null;
    private int consecutiveEmptyHolds = 0;
    private long snapFireReadyAtMs = 0L;
    @Nullable private UUID snapFireTargetUuid = null;

    CombatRangedAndUtility(AgentController ctrl, AgentPlayer bot, CombatBehavior parent) {
        this.ctrl = ctrl;
        this.bot = bot;
        this.parent = parent;
    }

    void tickTimers() {
        if (utilityCooldownTicks > 0) utilityCooldownTicks--;
        if (tridentReturnLockUntilMs > 0L) {
            if (System.currentTimeMillis() >= tridentReturnLockUntilMs
                || countTridentsInInventory() >= tridentCountBeforeThrow) {
                tridentReturnLockUntilMs = 0L;
            }
        }
    }

    boolean hasPendingUtility() {
        return pendingUtility != null;
    }

    void reset() {
        rangedDrawTicks = 0;
        consecutiveEmptyHolds = 0;
        clearPendingUtility();
        clearHoldAngle();
    }

    void clearActiveCombat() {
        consecutiveEmptyHolds = 0;
        clearPendingUtility();
        clearHoldAngle();
    }

    void clearHoldAngle() {
        holdAngleUntilMs = 0L;
        peekCornerPos = null;
        holdAngleTargetUuid = null;
        snapFireReadyAtMs = 0L;
        snapFireTargetUuid = null;
    }

    void clearPendingUtility() {
        pendingUtility = null;
        pendingUtilityTicks = 0;
        pendingUtilityTargetUuid = null;
        pendingUtilityAimError = 99.0f;
    }

    int getRangedDrawTicks() {
        return rangedDrawTicks;
    }

    int getConsecutiveEmptyHolds() {
        return consecutiveEmptyHolds;
    }

    void resetConsecutiveEmptyHolds() {
        consecutiveEmptyHolds = 0;
    }

    boolean isTridentReturnLocked() {
        return tridentReturnLockUntilMs > 0L && System.currentTimeMillis() < tridentReturnLockUntilMs;
    }

    void cancelRangedDraw() {
        if (rangedDrawTicks > 0) {
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND
                && !bot.getUseItem().has(DataComponents.FOOD)) {
                bot.stopUsingItem();
            }
            rangedDrawTicks = 0;
        }
    }

    boolean isHoldingLoadedCrossbow() {
        ItemStack st = bot.getMainHandItem();
        return st.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(st);
    }

    int countTridentsInInventory() {
        int count = 0;
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).getItem() instanceof TridentItem) count++;
        }
        for (ItemStack st : inv.offhand) {
            if (st.getItem() instanceof TridentItem) count++;
        }
        return count;
    }

    HoldAngleOutcome evaluateAndSubmitHoldAngle(
        ChannelArbiter arbiter,
        LivingEntity target,
        @Nullable TacticalBlackboard.EntityBelief targetBelief,
        WeaponArsenal.WeaponChoice choice,
        double reachDist,
        TacticalCombatSystem.CombatStance stance,
        boolean suppressMainHand,
        boolean isRangedMode,
        boolean canHitPhysically,
        TacticalBlackboard tbb,
        AgentBlackboard bb
    ) {
        long now = System.currentTimeMillis();
        boolean preloadedCrossbow = choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW && isHoldingLoadedCrossbow();
        boolean hasDrawnRanged = rangedDrawTicks > 0 || preloadedCrossbow;

        if (holdAngleUntilMs > 0L && (holdAngleTargetUuid == null || !holdAngleTargetUuid.equals(target.getUUID()))) {
            clearHoldAngle();
            consecutiveEmptyHolds = 0;
        }
        if (suppressMainHand) {
            clearHoldAngle();
            return HoldAngleOutcome.NONE;
        }
        if (!isRangedMode) return HoldAngleOutcome.NONE;

        if (!canHitPhysically) {
            if (holdAngleUntilMs == 0L && hasDrawnRanged) {
                startHoldAngle(target, targetBelief, now);
            }
            if (holdAngleUntilMs > 0L) {
                if (now < holdAngleUntilMs) {
                    submitHoldAngle(arbiter, target, targetBelief, choice, reachDist, stance, tbb, bb);
                    return HoldAngleOutcome.HOLDING;
                }
                consecutiveEmptyHolds++;
                clearHoldAngle();
            }
        } else if (holdAngleUntilMs > 0L) {
            if (now < holdAngleUntilMs) {
                if (snapFireTargetUuid == null || !snapFireTargetUuid.equals(target.getUUID())) {
                    snapFireTargetUuid = target.getUUID();
                    snapFireReadyAtMs = now + 110 + bot.getRandom().nextInt(61);
                }
                if (now < snapFireReadyAtMs) {
                    submitHoldAngle(arbiter, target, targetBelief, choice, reachDist, stance, tbb, bb);
                    return HoldAngleOutcome.HOLDING;
                }
                consecutiveEmptyHolds = 0;
                clearHoldAngle();
                return HoldAngleOutcome.SNAP_FIRE;
            }
            clearHoldAngle();
        }
        return HoldAngleOutcome.NONE;
    }

    void submitUtilityItem(
        ChannelArbiter arbiter,
        LivingEntity target,
        @Nullable TacticalBlackboard.EntityBelief targetBelief,
        double reachDist,
        boolean needEscape,
        boolean needHeal,
        double shieldBias,
        boolean suppressMainHand,
        TacticalBlackboard tbb,
        AgentBlackboard bb
    ) {
        if (suppressMainHand) {
            clearPendingUtility();
            return;
        }
        if (pendingUtility != null && (pendingUtilityTargetUuid == null || !pendingUtilityTargetUuid.equals(target.getUUID()))) {
            clearPendingUtility();
        }
        if (pendingUtility == null && utilityCooldownTicks == 0) {
            WeaponArsenal.UtilityPick util = WeaponArsenal.selectBestUtilityItem(bot, reachDist, shieldBias, needEscape, needHeal);
            if (util != null && isTacticalUtility(util.affordance())) {
                pendingUtility = util;
                pendingUtilityTargetUuid = target.getUUID();
                pendingUtilityTicks = 0;
            }
        }
        if (pendingUtility == null) return;

        WeaponArsenal.UtilityPick util = pendingUtility;
        String id = util.affordance().id();
        Affordance.UsePolicy policy = util.affordance().usePolicy();
        if (needEscape && ("ender_pearl".equals(id) || "wind_charge".equals(id))) {
            policy = Affordance.UsePolicy.AIM_ESCAPE_SECTOR;
        }

        if (++pendingUtilityTicks > 7) {
            clearPendingUtility();
            utilityCooldownTicks = 20;
            return;
        }

        boolean visibleNow = targetBelief != null && targetBelief.visibleNow;
        if ((policy == Affordance.UsePolicy.AIM_TARGET_BALLISTIC || policy == Affordance.UsePolicy.AIM_TARGET_FEET_BLOCK)
            && !visibleNow) {
            clearPendingUtility();
            utilityCooldownTicks = 10;
            return;
        }

        ServerLevel level = bot.serverLevel();
        float goalYaw;
        float goalPitch;
        boolean useBlock = false;
        BlockPos targetBelow = null;
        BlockPos placedFeetPos = null;

        if (policy == Affordance.UsePolicy.AIM_SELF_FEET) {
            goalYaw = bot.getYRot();
            goalPitch = 82.0f;
        } else if (policy == Affordance.UsePolicy.AIM_ESCAPE_SECTOR) {
            // Do not hijack MAINHAND/LOOK with Wind Charge or blind Pearl on a 45-deg cliff lip with low escape mobility!
            if (TacticalCombatSystem.isNearCliffOrLava(level, bot.blockPosition())
                || ctrl.getTacticalCombat().computeEscapeMobility(bot, target.position()) < 0.40) {
                clearPendingUtility();
                utilityCooldownTicks = 20;
                return;
            }
            Vec3 escapeVec = ctrl.getTacticalCombat().computeContextSteeringVector(
                bot, tbb, target, TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 11.0,
                Math.min(0.35, bb.effectiveRiskTolerance()), true, null, bb
            );
            float escapeYaw = (float) Math.toDegrees(Math.atan2(-escapeVec.x, escapeVec.z));
            if ("ender_pearl".equals(id)) {
                goalYaw = escapeYaw;
                goalPitch = -22.0f;
            } else {
                goalYaw = Mth.wrapDegrees(escapeYaw + 180.0f);
                goalPitch = 62.0f;
            }
        } else if (policy == Affordance.UsePolicy.AIM_TARGET_FEET_BLOCK) {
            Vec3 lagPos = targetBelief != null ? targetBelief.laggedPos : target.position();
            BlockPos feet = BlockPos.containing(lagPos);
            BlockPos below = feet.below();
            if (reachDist > 4.2
                || !CompatBridge.canPlaceInClaim(bot, feet)
                || !level.getBlockState(feet).canBeReplaced()
                || !level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) {
                clearPendingUtility();
                utilityCooldownTicks = 12;
                return;
            }
            float[] angles = anglesToPoint(Vec3.atCenterOf(below));
            goalYaw = angles[0];
            goalPitch = angles[1];
            useBlock = true;
            targetBelow = below.immutable();
            placedFeetPos = feet.immutable();
        } else {
            float[] angles = computeBallisticAngles(target, targetBelief, utilityProjectileSpeed(id));
            goalYaw = angles[0];
            goalPitch = angles[1];
        }

        final float aimYaw = goalYaw;
        final float aimPitch = goalPitch;
        final boolean blockUse = useBlock;
        final BlockPos blockTarget = targetBelow;
        final BlockPos recordFeetPos = placedFeetPos;
        final Affordance.UsePolicy effectivePolicy = policy;
        final WeaponArsenal.UtilityPick selected = util;
        final float tolerance = switch (effectivePolicy) {
            case AIM_SELF_FEET -> 8.0f;
            case AIM_ESCAPE_SECTOR -> 6.5f;
            case AIM_TARGET_FEET_BLOCK, AIM_TARGET_BALLISTIC -> 5.5f;
        };

        pendingUtilityAimError = 99.0f;
        arbiter.submit(ChannelArbiter.Channel.LOOK, 84, 2, "combat_utility_look", () -> {
            if (effectivePolicy == Affordance.UsePolicy.AIM_SELF_FEET) {
                ctrl.getTacticalCombat().smoothLookAtAngles(bot, bot.getYRot(), 82.0f, 1.5f);
                pendingUtilityAimError = Math.abs(bot.getXRot() - 82.0f);
            } else {
                pendingUtilityAimError = ctrl.getTacticalCombat().smoothLookAtAngles(bot, aimYaw, aimPitch, (float) reachDist);
            }
        });

        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 84, 3, "combat_utility", true, () -> {
            if (pendingUtility != selected || pendingUtilityAimError > tolerance) return;
            bot.getInventory().selected = selected.hotbarSlot();
            ItemStack st = bot.getMainHandItem();
            if (st.isEmpty()) {
                clearPendingUtility();
                utilityCooldownTicks = 10;
                return;
            }
            ctrl.getTacticalCombat().stopBlocking(bot);
            if (blockUse && blockTarget != null) {
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(blockTarget), Direction.UP, blockTarget, false);
                bot.gameMode.useItemOn(bot, level, st, InteractionHand.MAIN_HAND, hit);
                if (recordFeetPos != null) {
                    BlockState after = level.getBlockState(recordFeetPos);
                    if (!after.isAir()) {
                        EphemeralBlockTracker.recordPlacedBlock(level, recordFeetPos, after, "pvp_cobweb");
                    }
                }
            } else {
                bot.gameMode.useItem(bot, level, st, InteractionHand.MAIN_HAND);
            }
            bot.swing(InteractionHand.MAIN_HAND, true);
            utilityCooldownTicks = 28;
            clearPendingUtility();
        });
    }

    private static boolean isTacticalUtility(Affordance affordance) {
        return affordance.category() == Affordance.Category.CONTROL
            || affordance.category() == Affordance.Category.MOBILITY
            || (affordance.category() == Affordance.Category.HEAL && affordance.id().startsWith("splash"));
    }

    private static double utilityProjectileSpeed(String id) {
        return id.startsWith("splash") ? 0.5 : 1.5;
    }

    private float[] anglesToPoint(Vec3 point) {
        Vec3 eye = bot.getEyePosition();
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        return new float[]{yaw, pitch};
    }

    private void startHoldAngle(LivingEntity target, @Nullable TacticalBlackboard.EntityBelief belief, long now) {
        if (belief == null) return;
        Vec3 visiblePos = belief.lastVisiblePos.horizontalDistanceSqr() > 0.0001 ? belief.lastVisiblePos : belief.lastKnownPos;
        Vec3 outward = belief.lastVisibleVel.horizontalDistanceSqr() > 0.002
            ? belief.lastVisibleVel.normalize().scale(-0.45)
            : Vec3.ZERO;
        peekCornerPos = visiblePos.add(outward).add(0.0, target.getBbHeight() * 0.55, 0.0);

        int peekCount = belief.habits.recentPeekCount(now);
        int holdMs = (peekCount > 1 && belief.uncertaintyRadius <= 2.0)
            ? (2400 + bot.getRandom().nextInt(1800))
            : (1100 + bot.getRandom().nextInt(800));
        holdAngleUntilMs = now + holdMs;
        holdAngleTargetUuid = target.getUUID();
    }

    private void submitHoldAngle(
        ChannelArbiter arbiter,
        LivingEntity target,
        @Nullable TacticalBlackboard.EntityBelief belief,
        WeaponArsenal.WeaponChoice choice,
        double reachDist,
        TacticalCombatSystem.CombatStance stance,
        TacticalBlackboard tbb,
        AgentBlackboard bb
    ) {
        if (peekCornerPos == null) return;
        double projSpeed = currentRangedProjSpeed(choice);
        float[] aim = computeAnalyticalBallisticToPoint(peekCornerPos, projSpeed);

        arbiter.submit(ChannelArbiter.Channel.LOOK, 78, 0, "hold_angle_look",
            () -> ctrl.getTacticalCombat().smoothLookAtAngles(bot, aim[0], aim[1], (float) reachDist));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 76, 1, "hold_angle_draw", true, this::holdRangedWeapon);
        arbiter.submit(ChannelArbiter.Channel.MOVE, 66, 0, "hold_angle_move", () -> {
            Vec3 steer = ctrl.getTacticalCombat().computeContextSteeringVector(
                bot, tbb, target, stance, 8.5, bb.effectiveRiskTolerance(), true, null, bb
            );
            ctrl.moveAlongWorldVector(steer, false, ctrl.getTacticalCombat().isFeintSneaking());
        });
    }

    private double currentRangedProjSpeed(WeaponArsenal.WeaponChoice choice) {
        return switch (choice.mode()) {
            case SHOOT_CROSSBOW -> 3.15;
            case THROW_TRIDENT -> 2.5;
            default -> 3.0;
        };
    }

    void holdRangedWeapon() {
        ctrl.getTacticalCombat().stopBlocking(bot);
        ItemStack st = bot.getMainHandItem();
        if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND
            && !bot.getUseItem().is(st.getItem())) {
            bot.stopUsingItem();
        }
        if (st.getItem() instanceof BowItem) {
            if (!bot.isUsingItem()) {
                bot.startUsingItem(InteractionHand.MAIN_HAND);
                rangedDrawTicks = 1;
            } else if (bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                rangedDrawTicks = Math.min(20, rangedDrawTicks + 1);
            }
        } else if (st.getItem() instanceof CrossbowItem) {
            if (CrossbowItem.isCharged(st)) return;
            if (!bot.isUsingItem()) {
                bot.startUsingItem(InteractionHand.MAIN_HAND);
                rangedDrawTicks = 1;
            } else if (bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                rangedDrawTicks++;
                int needed = Math.max(6, CrossbowItem.getChargeDuration(st, bot));
                if (rangedDrawTicks >= needed + 1) {
                    bot.releaseUsingItem();
                    rangedDrawTicks = 0;
                }
            }
        } else if (st.getItem() instanceof TridentItem) {
            if (!bot.isUsingItem()) {
                bot.startUsingItem(InteractionHand.MAIN_HAND);
                rangedDrawTicks = 1;
            } else if (bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                rangedDrawTicks = Math.min(11, rangedDrawTicks + 1);
            }
        }
    }

    private float[] computeAnalyticalBallisticToPoint(Vec3 point, double v0) {
        Vec3 muzzle = new Vec3(bot.getX(), bot.getEyeY() - 0.1, bot.getZ());
        double dx = point.x - muzzle.x;
        double dy = point.y - muzzle.y;
        double dz = point.z - muzzle.z;
        double horiz = Math.max(0.05, Math.hypot(dx, dz));
        double t = horiz / Math.max(0.6, v0 * 0.92);
        double dropComp = 0.5 * 0.05 * t * t;
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) Mth.clamp(-Math.toDegrees(Math.atan2(dy + dropComp, horiz)), -89.0, 89.0);
        return new float[]{yaw, pitch};
    }

    private float[] computeBallisticAngles(
        LivingEntity target, @Nullable TacticalBlackboard.EntityBelief belief, double v0
    ) {
        Vec3 basePos = belief != null ? belief.laggedPos : target.position();
        Vec3 targetVel = belief != null ? belief.laggedVel : Vec3.ZERO;
        Vec3 targetCenter = basePos.add(0.0, target.getBbHeight() * 0.55, 0.0);
        Vec3 muzzle = new Vec3(bot.getX(), bot.getEyeY() - 0.1, bot.getZ());

        double horizDist = Math.hypot(targetCenter.x - muzzle.x, targetCenter.z - muzzle.z);
        double estTicks = Math.min(24.0, horizDist / Math.max(0.7, v0 * 0.90));
        Vec3 leadPoint = targetCenter.add(
            targetVel.x * estTicks * 0.80,
            target.onGround() ? 0.0 : targetVel.y * estTicks * 0.35,
            targetVel.z * estTicks * 0.80
        );
        return computeAnalyticalBallisticToPoint(leadPoint, v0);
    }

    void submitRangedAttack(
        ChannelArbiter arbiter,
        LivingEntity target,
        @Nullable TacticalBlackboard.EntityBelief targetBelief,
        WeaponArsenal.WeaponChoice choice,
        double reachDist,
        boolean safelyElevated,
        TacticalCombatSystem.CombatStance stance,
        boolean snapFire
    ) {
        TacticalCombatSystem tc = ctrl.getTacticalCombat();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        AgentBlackboard bb = ctrl.getBlackboard();
        ItemStack plannedStack = (choice.slot() >= 0 && choice.slot() < 9)
            ? bot.getInventory().getItem(choice.slot())
            : bot.getMainHandItem();
        boolean isPreloadedCrossbow = choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW
            && plannedStack.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(plannedStack);
        boolean isTridentThrow = choice.mode() == WeaponArsenal.WeaponMode.THROW_TRIDENT;

        if (bot.isInWater() && !isPreloadedCrossbow && !isTridentThrow && (reachDist > 5.0 || bot.horizontalCollision)) {
            BlockPos shore = ctrl.findNearestSafeShore(bot.serverLevel(), bot.blockPosition(), 4);
            if (shore != null && (bot.horizontalCollision || bot.blockPosition().distSqr(shore) <= 9.0)) {
                cancelRangedDraw();
                Vec3 shoreVec = Vec3.atBottomCenterOf(shore);
                arbiter.submit(ChannelArbiter.Channel.LOOK, 76, 1, "ranged_shore_exit_look",
                    () -> ctrl.getGaze().trackPoint(bot, shoreVec.add(0.0, bot.getEyeHeight() * 0.8, 0.0), 0.90f, false));
                arbiter.submit(ChannelArbiter.Channel.MOVE, 76, 3, "ranged_shore_exit", () -> {
                    ctrl.getMovementExecutor().clear();
                    ctrl.moveAlongWorldVector(shoreVec.subtract(bot.position()), true, false);
                    bot.setJumping(true);
                });
                return;
            }
        }

        int targetBowTicks = (reachDist < 9.0 && choice.entry() != null && choice.entry().flame() > 0) ? 14 : 20;
        boolean aboutToRelease = isPreloadedCrossbow
            || (choice.mode() == WeaponArsenal.WeaponMode.SHOOT_BOW && rangedDrawTicks >= targetBowTicks - 2)
            || (choice.mode() == WeaponArsenal.WeaponMode.THROW_TRIDENT && rangedDrawTicks >= 9);
        if (aboutToRelease) {
            parent.markCriticalMicroFrame();
        }

        double projSpeed = switch (choice.mode()) {
            case SHOOT_CROSSBOW -> 3.15;
            case THROW_TRIDENT -> 2.5;
            case SHOOT_BOW -> Math.max(0.6, BowItem.getPowerForTime(Math.max(rangedDrawTicks, targetBowTicks)) * 3.0);
            default -> 3.0;
        };

        float[] angles = computeBallisticAngles(target, targetBelief, projSpeed);
        final float[] lastErr = {99.0f};
        arbiter.submit(ChannelArbiter.Channel.LOOK, 78, 0, "ranged_aim",
            () -> lastErr[0] = tc.smoothLookAtAngles(bot, angles[0], angles[1], (float) reachDist));

        arbiter.submit(ChannelArbiter.Channel.OFFHAND, 75, 0, "ranged_lower_shield",
            () -> tc.stopBlocking(bot));

        if (!safelyElevated) {
            if (aboutToRelease) {
                arbiter.submit(ChannelArbiter.Channel.MOVE, 78, 2, "ranged_steady", () -> {
                    bot.zza = 0.0f;
                    bot.xxa = 0.0f;
                    bot.setSprinting(false);
                    if (bot.isInWater()) {
                        bot.setJumping(bot.isEyeInFluid(FluidTags.WATER));
                    }
                });
            } else {
                arbiter.submit(ChannelArbiter.Channel.MOVE, 66, 0, "ranged_kite", () -> {
                    boolean preferCoverPeek = tbb.perceptionQueue.isPerceivedAimingRanged(target.getUUID(), System.currentTimeMillis());
                    Vec3 steerDir = tc.computeContextSteeringVector(
                        bot, tbb, target, stance, 9.5, bb.effectiveRiskTolerance(), preferCoverPeek, null, bb
                    );
                    ctrl.moveAlongWorldVector(steerDir, false, tc.isFeintSneaking());
                    if (bot.isInWater()) {
                        bot.setJumping(bot.isEyeInFluid(FluidTags.WATER) || bot.getY() < target.getY() - 0.35);
                    }
                    tc.maybePhaseTimedBowJuke(bot, target, reachDist, safelyElevated);
                });
            }
        }

        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 76, 1, "ranged_fire", true, () -> {
            if (choice.slot() >= 0 && choice.slot() < 9 && bot.getInventory().selected != choice.slot()) {
                cancelRangedDraw();
                bot.getInventory().selected = choice.slot();
            }
            ItemStack stack = bot.getMainHandItem();
            float effErr = lastErr[0] < 90.0f
                ? lastErr[0]
                : (float) Math.hypot(Mth.wrapDegrees(angles[0] - bot.getYRot()), angles[1] - bot.getXRot());
            boolean aimReady = (effErr < 3.2f && tc.getAimStableTicks(bot) >= 1)
                || (!snapFire && rangedDrawTicks >= targetBowTicks + 8 && effErr < 14.0f)
                || (snapFire && effErr < 6.5f);
            if (choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW && stack.getItem() instanceof CrossbowItem) {
                if (CrossbowItem.isCharged(stack)) {
                    if (aimReady) {
                        if (bot.isUsingItem()) bot.stopUsingItem();
                        bot.gameMode.useItem(bot, bot.serverLevel(), stack, InteractionHand.MAIN_HAND);
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        rangedDrawTicks = 0;
                        parent.onCrossbowShotFired();
                        if (targetBelief != null) {
                            targetBelief.recordRangedShotFired(
                                System.currentTimeMillis(), reachDist, "CROSSBOW",
                                MovementPhysics.arrowFluidTransmissionFactor(bot.serverLevel(), bot, target)
                            );
                        }
                    }
                } else {
                    if (!bot.isUsingItem()) {
                        bot.startUsingItem(InteractionHand.MAIN_HAND);
                        rangedDrawTicks = 1;
                    } else {
                        rangedDrawTicks++;
                        int needed = Math.max(6, CrossbowItem.getChargeDuration(stack, bot));
                        if (rangedDrawTicks >= needed + 1) {
                            bot.releaseUsingItem();
                            rangedDrawTicks = 0;
                        }
                    }
                }
                return;
            }
            if (choice.mode() == WeaponArsenal.WeaponMode.SHOOT_BOW && stack.getItem() instanceof BowItem) {
                if (!bot.isUsingItem()) {
                    bot.startUsingItem(InteractionHand.MAIN_HAND);
                    rangedDrawTicks = 1;
                } else {
                    rangedDrawTicks++;
                    if (rangedDrawTicks >= targetBowTicks && aimReady) {
                        bot.releaseUsingItem();
                        rangedDrawTicks = 0;
                        if (targetBelief != null) {
                            targetBelief.recordRangedShotFired(
                                System.currentTimeMillis(), reachDist, "BOW",
                                MovementPhysics.arrowFluidTransmissionFactor(bot.serverLevel(), bot, target)
                            );
                        }
                    }
                }
                return;
            }
            if (choice.mode() == WeaponArsenal.WeaponMode.THROW_TRIDENT && stack.getItem() instanceof TridentItem) {
                if (!bot.isUsingItem()) {
                    bot.startUsingItem(InteractionHand.MAIN_HAND);
                    rangedDrawTicks = 1;
                } else {
                    rangedDrawTicks++;
                    if (rangedDrawTicks >= 11 && aimReady) {
                        tridentCountBeforeThrow = countTridentsInInventory();
                        tridentReturnLockUntilMs = System.currentTimeMillis() + 8_000L;
                        bot.releaseUsingItem();
                        rangedDrawTicks = 0;
                        if (targetBelief != null) {
                            targetBelief.recordRangedShotFired(
                                System.currentTimeMillis(), reachDist, "TRIDENT", 0.98
                            );
                        }
                    }
                }
            }
        });
    }
}
