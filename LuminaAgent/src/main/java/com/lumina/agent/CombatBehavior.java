package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Humanized Combat Behavior & Tempo/Commitment Mindgame Module (v2.0):
 * 1. Zero Floor/Wall Lock-On: if target belief is !visibleNow (e.g. downstairs beneath a half-slab floor),
 *    NEVER locks gaze through the floor — routes cleanly to SEEK_LOS doorway vantage!
 * 2. Delayed Kinematic Ballistic Aiming: projectile lead uses EntityBelief.laggedPos & laggedVel (~160ms
 *    perceptual lag) + analytical gravity compensation + GazeController Fitts's Law drift!
 * 3. Melee Attack Commitment & Spacing Feints:
 *    - Commits to a melee swing 2-3 ticks early when closing distance (can genuinely WHIFF if opponent
 *      executes a sharp spacing backstep!);
 *    - Performs brief forward-step brake feints (spacingFeintTicks) to bait eager opponents into whiffing!
 * 4. Building-Area PvP Etiquette & EphemeralBlockTracker:
 *    - Respects high AnthropicField (no pillar clutter inside buildings) and records all combat cobwebs
 *      into EphemeralBlockTracker for automatic post-duel Leave-No-Trace cleanup!
 */
public final class CombatBehavior {
    private final AgentController ctrl;
    private final AgentPlayer bot;

    @Nullable private UUID activeCombatUuid = null;
    @Nullable private UUID lastSelectedTargetUuid = null;
    private int attackCooldownTicks = 0;
    private int rangedDrawTicks = 0;
    private int sprintResetTicks = 0;
    private int comboFollowUpTicks = 0;
    private long tridentReturnLockUntilMs = 0L;
    private int tridentCountBeforeThrow = 0;
    @Nullable private BlockPos cachedPeekPos = null;
    private int peekSampleCooldown = 0;
    private int utilityCooldownTicks = 0;
    @Nullable private WeaponArsenal.UtilityPick pendingUtility = null;
    private int pendingUtilityTicks = 0;
    @Nullable private UUID pendingUtilityTargetUuid = null;
    private float pendingUtilityAimError = 99.0f;

    // Attack Commitment & Spacing Feint Mindgame state
    private int committedSwingCountdown = 0;
    private int spacingFeintTicks = 0;
    private int spacingFeintCooldown = 0;
    private boolean inCriticalMicroFrame = false;

    // A6 corner hold-angle state
    private long holdAngleUntilMs = 0L;
    @Nullable private Vec3 peekCornerPos = null;
    @Nullable private UUID holdAngleTargetUuid = null;
    private int consecutiveEmptyHolds = 0;
    private long snapFireReadyAtMs = 0L;
    @Nullable private UUID snapFireTargetUuid = null;
    private boolean eatingActive = false;
    private int eatingSlot = -1;
    private int lastEatRemainingTicks = 0;
    private int eatGuardTicks = 0;
    private int eatCooldown = 0;
    private String eatingItemName = "";
    private float preEatHp = 0.0f;
    private int preEatFood = 0;
    private int steeringStuckTicks = 0;
    private Vec3 lastSteerCheckPos = Vec3.ZERO;
    // 3D reach convergence tracker: detects sideways shore-strafing deadlocks even when self-displacement > 0!
    @Nullable private UUID reachProgressTargetUuid = null;
    private double bestObservedReachDist = Double.POSITIVE_INFINITY;
    private int noReachProgressTicks = 0;
    private int meleePathCommitTicks = 0;

    // Coupled Mobility-Defense-Perception escape locomotion state
    private Vec3 smoothedEscapeDir = Vec3.ZERO;
    private int shoulderGlanceCooldown = 0;
    private int shoulderGlanceRemaining = 0;
    private int escapeAirTicks = 0;

    public CombatBehavior(AgentController ctrl, AgentPlayer bot) {
        this.ctrl = ctrl;
        this.bot = bot;
    }

    public void tickTimers() {
        inCriticalMicroFrame = false;
        if (attackCooldownTicks > 0) attackCooldownTicks--;
        if (sprintResetTicks > 0) sprintResetTicks--;
        if (comboFollowUpTicks > 0) comboFollowUpTicks--;
        if (utilityCooldownTicks > 0) utilityCooldownTicks--;
        if (eatCooldown > 0) eatCooldown--;
        if (eatingActive) {
            boolean stillUsingFood = bot.isUsingItem()
                && bot.getUsedItemHand() == InteractionHand.MAIN_HAND
                && bot.getUseItem().has(DataComponents.FOOD);
            if (stillUsingFood) {
                lastEatRemainingTicks = bot.getUseItemRemainingTicks();
                eatGuardTicks = 0;
            } else if (lastEatRemainingTicks > 0 && lastEatRemainingTicks <= 4) {
                AgentTelemetryProbe.record("EAT", "COMPLETE", 0L, String.format(
                    "item=%s hp=%.1f->%.1f food=%d->%d",
                    eatingItemName, preEatHp, bot.getHealth(), preEatFood, bot.getFoodData().getFoodLevel()
                ));
                eatingActive = false;
                eatingSlot = -1;
                lastEatRemainingTicks = 0;
                eatGuardTicks = 0;
                eatCooldown = 24;
                ctrl.onExplicitFoodConsumed();
            } else if (++eatGuardTicks >= 2) {
                AgentTelemetryProbe.record("EAT", "INTERRUPTED", 400L, String.format(
                    "item=%s remTicks=%d hp=%.1f", eatingItemName, lastEatRemainingTicks, bot.getHealth()
                ));
                eatingActive = false;
                eatingSlot = -1;
                lastEatRemainingTicks = 0;
                eatGuardTicks = 0;
                eatCooldown = Math.max(eatCooldown, 32);
            }
        }
        if (spacingFeintTicks > 0) spacingFeintTicks--;
        if (spacingFeintCooldown > 0) spacingFeintCooldown--;
        if (shoulderGlanceCooldown > 0) shoulderGlanceCooldown--;
        escapeAirTicks = bot.onGround() ? 0 : (escapeAirTicks + 1);
        if (escapeAirTicks >= 6 || bot.onGround()) {
            shoulderGlanceRemaining = 0;
        }
        if (tridentReturnLockUntilMs > 0L) {
            if (System.currentTimeMillis() >= tridentReturnLockUntilMs
                || countTridentsInInventory() >= tridentCountBeforeThrow) {
                tridentReturnLockUntilMs = 0L;
            }
        }
    }

    public boolean isInCriticalCombatMicroFrame() {
        return inCriticalMicroFrame || committedSwingCountdown > 0 || pendingUtility != null;
    }

    public void reset() {
        activeCombatUuid = null;
        cachedPeekPos = null;
        rangedDrawTicks = 0;
        eatingActive = false;
        eatingSlot = -1;
        lastEatRemainingTicks = 0;
        eatGuardTicks = 0;
        steeringStuckTicks = 0;
        reachProgressTargetUuid = null;
        bestObservedReachDist = Double.POSITIVE_INFINITY;
        noReachProgressTicks = 0;
        consecutiveEmptyHolds = 0;
        committedSwingCountdown = 0;
        spacingFeintTicks = 0;
        smoothedEscapeDir = Vec3.ZERO;
        shoulderGlanceCooldown = 0;
        shoulderGlanceRemaining = 0;
        escapeAirTicks = 0;
        clearPendingUtility();
        clearHoldAngle();
    }

    public void clearActiveCombat() {
        activeCombatUuid = null;
        consecutiveEmptyHolds = 0;
        committedSwingCountdown = 0;
        clearPendingUtility();
        clearHoldAngle();
    }

    private void clearHoldAngle() {
        holdAngleUntilMs = 0L;
        peekCornerPos = null;
        holdAngleTargetUuid = null;
        snapFireReadyAtMs = 0L;
        snapFireTargetUuid = null;
    }

    private void clearPendingUtility() {
        pendingUtility = null;
        pendingUtilityTicks = 0;
        pendingUtilityTargetUuid = null;
        pendingUtilityAimError = 99.0f;
    }

    @Nullable
    public UUID getActiveCombatUuid() {
        return activeCombatUuid;
    }

    public int getAttackCooldownTicks() {
        return attackCooldownTicks;
    }

    public void setAttackCooldownTicks(int ticks) {
        this.attackCooldownTicks = Math.max(0, ticks);
    }

    public int getSprintResetTicks() {
        return sprintResetTicks;
    }

    public int getEatCooldown() {
        return eatCooldown;
    }

    public int getRangedDrawTicks() {
        return rangedDrawTicks;
    }

    public boolean isEating() {
        return eatingActive;
    }

    public int getRemainingEatTicks() {
        return (eatingActive && bot.isUsingItem()) ? bot.getUseItemRemainingTicks() : lastEatRemainingTicks;
    }

    public boolean isTridentReturnLocked() {
        return tridentReturnLockUntilMs > 0L && System.currentTimeMillis() < tridentReturnLockUntilMs;
    }

    public void cancelRangedDraw() {
        if (rangedDrawTicks > 0) {
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND
                && !bot.getUseItem().has(DataComponents.FOOD)) {
                bot.stopUsingItem();
            }
            rangedDrawTicks = 0;
        }
    }

    public void cancelEating() {
        cancelEating(0, "desire_ended");
    }

    public void cancelEating(int cooldownTicks, String reason) {
        if (eatingActive) {
            AgentTelemetryProbe.record("EAT", "CANCEL", 300L, String.format(
                "item=%s reason=%s remTicks=%d cd=%d",
                eatingItemName, reason, getRemainingEatTicks(), cooldownTicks
            ));
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND
                && bot.getUseItem().has(DataComponents.FOOD)) {
                bot.stopUsingItem();
            }
            eatingActive = false;
            eatingSlot = -1;
            lastEatRemainingTicks = 0;
            eatGuardTicks = 0;
        }
        if (cooldownTicks > 0) {
            eatCooldown = Math.max(eatCooldown, cooldownTicks);
        }
    }

    @Nullable
    public LivingEntity getActiveCombatEntity() {
        if (activeCombatUuid == null) return null;
        Entity e = bot.serverLevel().getEntity(activeCombatUuid);
        return (e instanceof LivingEntity le && le.isAlive()) ? le : null;
    }

    /**
     * Selects best combat target strictly from VISIBLE (or very recently seen same-floor) TacticalBlackboard beliefs!
     * Targets hidden behind walls/floors are handled by SEEK_LOS instead of blind floor-staring!
     */
    @Nullable
    public LivingEntity selectBestCombatTarget(@Nullable Entity followTarget) {
        ServerLevel level = bot.serverLevel();
        AgentBlackboard bb = ctrl.getBlackboard();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        boolean hasRanged = ctrl.hasRangedWeapon();
        long now = System.currentTimeMillis();

        if (bb.explicitAttackUuid != null) {
            TacticalBlackboard.EntityBelief eb = tbb.getBelief(bb.explicitAttackUuid);
            Entity e = level.getEntity(bb.explicitAttackUuid);
            if (e == null || !e.isAlive() || e.level() != bot.level()) {
                bb.explicitAttackUuid = null;
            } else if (eb != null && (eb.visibleNow || (now - eb.lastObservedMs) <= 12_000L)
                && e instanceof LivingEntity le && bot.distanceTo(le) <= 64.0 && ctrl.isReachableTarget(le, hasRanged)) {
                return le;
            }
        }

        if (bb.huntMode == AgentBlackboard.HuntMode.PASSIVE && bb.huntTypes.isEmpty()) return null;

        LivingEntity best = null;
        double bestScore = -1.0;

        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            // Must be currently visible (or vanished < 1.8s ago on same floor during active hold-angle)
            boolean recentlySeenSameFloor = !b.visibleNow && (now - b.lastVisibleMs) <= 1_800L
                && Math.abs(b.lastVisiblePos.y - bot.getY()) < 2.2;
            if (!b.visibleNow && !recentlySeenSameFloor) continue;
            if (tbb.isDetourIgnored(b.uuid) && !b.isHostile()) continue;

            Entity e = level.getEntity(b.uuid);
            if (!(e instanceof LivingEntity le) || !le.isAlive() || le == bot || le.level() != level) continue;
            if (!ctrl.isReachableTarget(le, hasRanged)) continue;

            boolean isThreat = b.isHostile();
            boolean attackingFollowTarget = followTarget != null
                && le instanceof net.minecraft.world.entity.Mob mob && mob.getTarget() == followTarget;
            boolean inHuntTypes = bb.huntTypes.contains(b.archetype);
            boolean isHostileMob = bb.huntMode == AgentBlackboard.HuntMode.HOSTILES
                && (le instanceof net.minecraft.world.entity.monster.Enemy);

            if (!isThreat && !attackingFollowTarget && !inHuntTypes && !isHostileMob) continue;

            if (!isThreat && !attackingFollowTarget) {
                if (le.hasCustomName()) continue;
                if (!inHuntTypes) {
                    if (le instanceof net.minecraft.world.entity.Mob mob && mob.isPersistenceRequired()) continue;
                    if (le.tickCount > 6000) continue;
                }
            }

            double dist = bot.position().distanceTo(b.laggedPos);
            double absDy = Math.abs(b.laggedPos.y - bot.getY());
            if (!isThreat && absDy > 4.5 && !hasRanged) continue;

            double score = (isThreat ? 42.0 : (attackingFollowTarget ? 38.0 : (inHuntTypes ? 30.0 : 20.0)))
                - dist - (absDy * 4.5) - (b.visibleNow ? 0.0 : 14.0)
                + b.powerRating() * 3.5;
            score -= TacticalCombatSystem.computeTransitToll(bot, le, tbb, hasRanged && b.visibleNow, bb.effectiveGambleDiscount());
            if (lastSelectedTargetUuid != null && lastSelectedTargetUuid.equals(le.getUUID())) {
                score += 5.0;
            }
            if (score > bestScore) {
                bestScore = score;
                best = le;
            }
        }
        lastSelectedTargetUuid = best != null ? best.getUUID() : null;
        return best;
    }

    @Nullable
    public LivingEntity findImminentExplosive() {
        ServerLevel level = bot.serverLevel();
        for (TacticalBlackboard.EntityBelief b : ctrl.getTacticalBlackboard().getAllBeliefs()) {
            if (!b.profile.explosive() || !b.visibleNow) continue;
            Entity e = level.getEntity(b.uuid);
            if (e instanceof LivingEntity le && le.isAlive() && bot.distanceTo(le) <= 6.5
                && b.profile.isImminentExplosion(le)) {
                return le;
            }
        }
        return null;
    }

    public void submitEatFood(ChannelArbiter arbiter, int slot, @Nullable LivingEntity threat, boolean urgent) {
        ItemStack food = bot.getInventory().getItem(slot);
        var props = food.get(DataComponents.FOOD);
        if (props == null || !bot.canEat(props.canAlwaysEat())) {
            cancelEating(0, "cannot_eat_full_hunger");
            return;
        }
        int mainPri = urgent ? 91 : 88;
        if (!arbiter.hasIntent(ChannelArbiter.Channel.MOVE)) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 55, 1, "eat_posture", () -> bot.setSprinting(false));
        }
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, mainPri, 6, "eat", true, () -> {
            bot.getInventory().selected = slot;
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.OFF_HAND) {
                ctrl.getTacticalCombat().stopBlocking(bot);
            }
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND
                && !ItemStack.isSameItem(bot.getUseItem(), food)) {
                bot.stopUsingItem();
            }
            if (!bot.isUsingItem()) {
                bot.gameMode.useItem(bot, bot.serverLevel(), food, InteractionHand.MAIN_HAND);
                if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                    eatingActive = true;
                    eatingSlot = slot;
                    lastEatRemainingTicks = bot.getUseItemRemainingTicks();
                    eatGuardTicks = 0;
                    eatingItemName = BuiltInRegistries.ITEM.getKey(food.getItem()).getPath();
                    preEatHp = bot.getHealth();
                    preEatFood = bot.getFoodData().getFoodLevel();
                    AgentTelemetryProbe.record("EAT", "START", 300L, String.format(
                        "item=%s slot=%d hp=%.1f food=%d threatDist=%s",
                        eatingItemName, slot, preEatHp, preEatFood,
                        threat != null ? String.format("%.1f", bot.distanceTo(threat)) : "none"
                    ));
                } else {
                    cancelEating(30, "vanilla_use_rejected");
                }
            } else if (bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                eatingActive = true;
                eatingSlot = slot;
                lastEatRemainingTicks = bot.getUseItemRemainingTicks();
            }
        });

        if (threat != null && bot.distanceTo(threat) < 13.0) {
            TacticalBlackboard.EntityBelief tb = ctrl.getTacticalBlackboard().getBelief(threat.getUUID());
            arbiter.submit(ChannelArbiter.Channel.MOVE, 89, 2, "eat_kite", () -> {
                Vec3 steer = ctrl.getTacticalCombat().computeContextSteeringVector(
                    bot, ctrl.getTacticalBlackboard(), threat,
                    TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 11.0,
                    Math.min(0.35, ctrl.getBlackboard().effectiveRiskTolerance()), true,
                    ctrl.computePathLookaheadDir(threat.blockPosition()), ctrl.getBlackboard()
                );
                ctrl.moveAlongWorldVector(steer, false, false);
            });
            if (tb != null && tb.visibleNow) {
                arbiter.submit(ChannelArbiter.Channel.LOOK, 72, 0, "eat_glance",
                    () -> ctrl.getTacticalCombat().smoothLookAt(bot, tb.laggedPos.add(0, threat.getEyeHeight(), 0)));
            }
        }
    }

    public void submitFlee(ChannelArbiter arbiter, LivingEntity threat) {
        if (bot.isPassenger()) bot.stopRiding();
        TacticalCombatSystem tc = ctrl.getTacticalCombat();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        TacticalBlackboard.EntityBelief belief = tbb.getBelief(threat.getUUID());
        boolean explosive = belief != null && belief.profile.isImminentExplosion(threat);
        double threatDist = bot.distanceTo(threat);

        boolean explosiveShield = explosive && threatDist <= 5.8;
        boolean eatingNow = isEating() && !explosiveShield;
        boolean fleeShieldWanted = explosiveShield
            ? tc.wouldRaiseShield(bot, null, threat, threatDist, false, tbb)
            : tc.wouldRaiseShield(bot, threat, null, threatDist, eatingNow, tbb);
        arbiter.submit(ChannelArbiter.Channel.OFFHAND, explosiveShield ? 96 : 80, 4, "flee_shield", fleeShieldWanted, () -> {
            if (explosiveShield) {
                tc.updateReactiveShield(bot, null, threat, threatDist, false, tbb);
            } else {
                tc.updateReactiveShield(bot, threat, null, threatDist, eatingNow, tbb);
            }
        });

        Vec3 rawEscapeDir;
        if (explosive && threatDist <= 5.8) {
            Vec3 backDir = bot.position().subtract(threat.position());
            rawEscapeDir = backDir.horizontalDistanceSqr() > 0.01 ? backDir.normalize() : Vec3.ZERO;
        } else {
            rawEscapeDir = tc.computeContextSteeringVector(
                bot, tbb, threat, TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 11.0,
                Math.min(0.35, ctrl.getBlackboard().effectiveRiskTolerance()), true,
                null, ctrl.getBlackboard()
            );
        }

        Vec3 threatEye = (belief != null ? belief.predictedPos(System.currentTimeMillis()) : threat.position())
            .add(0.0, threat.getEyeHeight(), 0.0);
        boolean defenseNeedsFront = explosiveShield || fleeShieldWanted || bot.isBlocking();
        submitCoupledEscapeLocomotion(
            arbiter, rawEscapeDir, threatEye,
            86, explosive ? 93 : 84, "flee",
            defenseNeedsFront, explosive && threatDist <= 5.8
        );
    }

    /**
     * Coupled Mobility-Defense-Perception Escape Driver:
     * - Allocates Yaw to escape heading (unlocking 5.61 m/s sprint + ~7.1 m/s sprint-jump!) whenever
     *   frontal shield/attack isn't actively required.
     * - Executes brief mid-air shoulder-check glances (ascending half of jump: airTicks 1..5) to refresh
     *   pursuer awareness without losing horizontal momentum, snapping forward before landing!
     */
    private void submitCoupledEscapeLocomotion(
        ChannelArbiter arbiter,
        Vec3 rawEscapeDir,
        Vec3 threatEye,
        int lookPriority,
        int movePriority,
        String ownerPrefix,
        boolean defenseNeedsFront,
        boolean explosiveClose
    ) {
        TacticalCombatSystem tc = ctrl.getTacticalCombat();
        Vec3 flat = new Vec3(rawEscapeDir.x, 0.0, rawEscapeDir.z);
        if (flat.horizontalDistanceSqr() > 0.0025) {
            Vec3 norm = flat.normalize();
            if (smoothedEscapeDir.horizontalDistanceSqr() < 0.0025) {
                smoothedEscapeDir = norm;
            } else {
                Vec3 blended = smoothedEscapeDir.scale(0.70).add(norm.scale(0.30));
                smoothedEscapeDir = blended.horizontalDistanceSqr() > 0.0025 ? blended.normalize() : norm;
            }
        }

        final Vec3 moveDir = smoothedEscapeDir.horizontalDistanceSqr() > 0.0025 ? smoothedEscapeDir : flat;
        boolean canSprintEscape = !defenseNeedsFront && !explosiveClose && !isEating()
            && !tc.isFeintSneaking() && bot.getFoodData().getFoodLevel() > 6
            && moveDir.horizontalDistanceSqr() > 0.04;

        boolean doingMidAirGlance = canSprintEscape && shoulderGlanceRemaining > 0 && escapeAirTicks >= 1 && escapeAirTicks <= 5;
        if (doingMidAirGlance) {
            shoulderGlanceRemaining--;
        }

        if (canSprintEscape && !doingMidAirGlance) {
            Vec3 forwardSight = bot.getEyePosition().add(moveDir.scale(8.0)).add(0.0, -0.35, 0.0);
            arbiter.submit(ChannelArbiter.Channel.LOOK, lookPriority, 0, ownerPrefix + "_escape_look",
                () -> tc.smoothLookAt(bot, forwardSight));
        } else {
            arbiter.submit(ChannelArbiter.Channel.LOOK, lookPriority, 0, ownerPrefix + "_threat_look",
                () -> tc.smoothLookAt(bot, threatEye));
        }

        arbiter.submit(ChannelArbiter.Channel.MOVE, movePriority, 1, ownerPrefix + "_move", () -> {
            if (moveDir.horizontalDistanceSqr() <= 0.0025) return;
            ctrl.moveAlongWorldVector(moveDir, canSprintEscape, tc.isFeintSneaking());

            // Unlock vanilla Sprint-Jump (~7.1 m/s) on safe dry ground with head clearance & no cliff ahead!
            if (canSprintEscape && bot.onGround() && bot.isSprinting()
                && !bot.isInWater() && !bot.onClimbable()
                && Pathfinder.hasJumpHeadClearance(bot.serverLevel(), bot.blockPosition())
                && !ctrl.isDangerousDropAhead(bot.position().add(moveDir.scale(2.6)), true)) {
                bot.jumpFromGround();
                if (shoulderGlanceCooldown == 0) {
                    shoulderGlanceRemaining = 5;
                    shoulderGlanceCooldown = 26 + bot.getRandom().nextInt(14);
                }
            }
        });
    }

    public void submitCombat(ChannelArbiter arbiter, LivingEntity target, boolean suppressMainHand) {
        submitCombat(arbiter, target, suppressMainHand, false);
    }

    public void submitCombat(
        ChannelArbiter arbiter, LivingEntity target, boolean suppressMainHand, boolean preferEatSeparation
    ) {
        if (!target.isAlive() || target.level() != bot.level()) {
            activeCombatUuid = null;
            ctrl.getTacticalCombat().stopBlocking(bot);
            cancelRangedDraw();
            return;
        }
        if (bot.isPassenger()) bot.stopRiding();
        AgentBlackboard bb = ctrl.getBlackboard();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        TacticalCombatSystem tc = ctrl.getTacticalCombat();
        ServerLevel level = bot.serverLevel();

        activeCombatUuid = target.getUUID();
        TacticalBlackboard.EntityBelief targetBelief = tbb.getBelief(target.getUUID());
        boolean isExplicitTarget = target.getUUID().equals(bb.explicitAttackUuid);
        double activeTargetREff = isExplicitTarget
            ? 1.0
            : TacticalBlackboard.computeEffectiveThreatReachability(
                bot, target, targetBelief, (targetBelief == null || targetBelief.visibleNow) && hasPhysicalAttackLine(bot, target)
            );
        if (activeTargetREff >= 0.40) {
            ctrl.markRecentCombat();
        }
        tbb.refreshActiveCombat(target.getUUID());
        if (target instanceof ServerPlayer) {
            ctrl.checkPvpLowSupply(target);
        }

        // Building-Area Etiquette + Physics-Derived Pillar Height Check:
        // Only pillar against low-vertical-mobility brutes when in wilderness (Phi < 0.40) AND physically feasible!
        boolean favorsPillar = targetBelief != null && targetBelief.profile.favorsVerticalEscape();
        int neededClearance = targetBelief != null ? targetBelief.profile.recommendedVerticalClearanceBlocks(target) : 3;
        double safeElevationDelta = Math.max(2.0, neededClearance - 0.8);
        double arenaPhi = ctrl.getWorldView().sampleAnthropicPotential(level, bot.blockPosition());
        if (bb.allowVerticalCombatPillar && favorsPillar && arenaPhi < 0.40
            && !bot.isInWater() && bot.onGround()
            && (bot.getY() - target.getY()) < safeElevationDelta
            && bot.distanceTo(target) < 6.0
            && MovementPhysics.selectBestPillarOption(level, bot, bot.blockPosition(), bot.getY(), 0.90) != null) {
            activeCombatUuid = null;
            tc.stopBlocking(bot);
            ctrl.setPillarUp(neededClearance, null, "tactic_vertical_escape_pillar");
            return;
        }

        double reachDist = ctrl.distanceToHitbox(target);
        boolean safelyElevated = (bot.getY() - target.getY()) >= safeElevationDelta;

        // 1. Fair delayed opponent intent classifier
        tc.updateOpponentIntent(bot, target, tbb);

        int nearbyEnemies = 1;
        int nearbyAllies = 0;
        for (TacticalBlackboard.EntityBelief other : tbb.getAllBeliefs()) {
            if (other.uuid.equals(target.getUUID())) continue;
            if (other.lastKnownPos.distanceTo(target.position()) <= 3.0) {
                if (other.isHostile()) nearbyEnemies++;
                else if (other.isPlayer) nearbyAllies++;
            }
        }

        // 3. Tactical utility item check
        boolean needEscape = bot.getHealth() <= 8.5f && reachDist <= 6.0;
        boolean needHeal = bot.getHealth() <= 10.5f;
        double shieldBias = targetBelief != null ? targetBelief.habits.shieldRate : 0.0;
        submitUtilityItem(arbiter, target, targetBelief, reachDist, needEscape, needHeal, shieldBias, suppressMainHand, tbb, bb);

        // 4. Hotbar-only WeaponArsenal selection
        WeaponArsenal.WeaponChoice choice = ctrl.getArsenal().selectBestForTarget(
            bot, target, reachDist, safelyElevated, nearbyEnemies, nearbyAllies, isTridentReturnLocked(), tbb
        );

        // 5. IAUS Stance (if opening distance to safely eat, force full-speed sprint DISENGAGE_COVER!)
        TacticalCombatSystem.CombatStance stance = (preferEatSeparation && !suppressMainHand)
            ? TacticalCombatSystem.CombatStance.DISENGAGE_COVER
            : tc.evaluateStance(bot, target, choice.mode(), reachDist, tbb, bb);

        boolean isRangedMode = choice.mode() == WeaponArsenal.WeaponMode.SHOOT_BOW
            || choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW
            || choice.mode() == WeaponArsenal.WeaponMode.THROW_TRIDENT;

        boolean visibleNow = targetBelief != null && targetBelief.visibleNow;
        boolean canHitPhysically = visibleNow && hasPhysicalAttackLine(bot, target);
        long now = System.currentTimeMillis();
        boolean preloadedCrossbow = choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW && isHoldingLoadedCrossbow();
        boolean hasDrawnRanged = rangedDrawTicks > 0 || preloadedCrossbow;

        if (holdAngleUntilMs > 0L && (holdAngleTargetUuid == null || !holdAngleTargetUuid.equals(target.getUUID()))) {
            clearHoldAngle();
            consecutiveEmptyHolds = 0;
        }
        if (suppressMainHand) {
            clearHoldAngle();
        }

        if (!suppressMainHand && isRangedMode) {
            if (!canHitPhysically) {
                if (holdAngleUntilMs == 0L && hasDrawnRanged) {
                    startHoldAngle(target, targetBelief, now);
                }
                if (holdAngleUntilMs > 0L) {
                    if (now < holdAngleUntilMs) {
                        submitHoldAngle(arbiter, target, targetBelief, choice, reachDist, stance, tbb, bb);
                        return;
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
                        return;
                    }
                    consecutiveEmptyHolds = 0;
                    clearHoldAngle();
                    submitRangedAttack(arbiter, target, targetBelief, choice, reachDist, safelyElevated, stance, true);
                    return;
                }
                clearHoldAngle();
            }
        }

        // Corner-push evaluation MUST run BEFORE !visibleNow SEEK_LOS short-circuit so an enemy hiding behind a
        // corner after >=2 empty holds or low HP triggers an aggressive melee push instead of unreachable dead code!
        if (!suppressMainHand && isRangedMode && !canHitPhysically) {
            boolean enemyWeakened = targetBelief != null
                && ("hurt".equals(targetBelief.estimatedHpBand()) || "critical".equals(targetBelief.estimatedHpBand()));
            boolean cornerPush = consecutiveEmptyHolds >= 2 || (reachDist < 7.0 && enemyWeakened && bot.getHealth() >= 12.0f);
            if (cornerPush) {
                WeaponArsenal.WeaponChoice meleeChoice = ctrl.getArsenal().selectBestMeleeForTarget(
                    bot, target, reachDist, safelyElevated, nearbyEnemies, nearbyAllies, isTridentReturnLocked(), tbb
                );
                if (meleeChoice.entry() != null) {
                    consecutiveEmptyHolds = 0;
                    choice = meleeChoice;
                    isRangedMode = false;
                    // Switch directly to aggressive melee push without double-advancing tc.evaluateStance in the same tick!
                    stance = TacticalCombatSystem.CombatStance.PRESSURE;
                }
            }
        }

        // If target is NOT visible right now and hold-angle finished, switch cleanly to SEEK_LOS
        // EXCEPT when intentionally turning our back to sprint-disengage (DISENGAGE_COVER / preferEatSeparation)!
        if (!visibleNow && targetBelief != null
            && stance != TacticalCombatSystem.CombatStance.DISENGAGE_COVER && !preferEatSeparation) {
            cancelRangedDraw();
            submitSeekLos(arbiter, targetBelief);
            return;
        }

        final WeaponArsenal.WeaponChoice finalChoice = choice;
        final TacticalCombatSystem.CombatStance finalStance = stance;

        if (!suppressMainHand && isRangedMode && canHitPhysically) {
            consecutiveEmptyHolds = 0;
            submitRangedAttack(arbiter, target, targetBelief, finalChoice, reachDist, safelyElevated, finalStance, false);
            return;
        }

        cancelRangedDraw();

        boolean shieldWanted = tc.wouldRaiseShield(bot, target, null, reachDist, suppressMainHand, tbb);
        arbiter.submit(ChannelArbiter.Channel.OFFHAND, 72, 2, "combat_shield", shieldWanted,
            () -> tc.updateReactiveShield(bot, target, null, reachDist, suppressMainHand, tbb));

        // Hold elevated vantage (suppress downward MOVE) ONLY when we actually have offensive projection
        // from this perch (melee strike reach <= 3.55m or usable ranged mode); prevents cliff-edge staring freeze!
        boolean holdElevatedVantage = shouldHoldElevatedVantage(safelyElevated, reachDist, false);
        boolean wantsBackTurnedDisengage = !holdElevatedVantage
            && (finalStance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER || preferEatSeparation)
            && !suppressMainHand
            && !shieldWanted && !bot.isBlocking()
            && committedSwingCountdown == 0
            && (reachDist > 3.25 || bot.getAttackStrengthScale(0.0f) < 0.80f);

        Vec3 laggedEye = targetBelief != null
            ? targetBelief.laggedPos.add(0.0, target.getEyeHeight() * 0.9, 0.0)
            : target.getEyePosition();

        if (wantsBackTurnedDisengage) {
            BlockPos eqsGoal = tc.pickTacticalMovePos(bot, target, TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 9.5, true, bb);
            Vec3 lookahead = eqsGoal != null ? ctrl.computePathLookaheadDir(eqsGoal) : null;
            Vec3 escapeDir = tc.computeContextSteeringVector(
                bot, tbb, target, TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 9.5,
                bb.effectiveRiskTolerance(), true, lookahead, bb
            );
            submitCoupledEscapeLocomotion(arbiter, escapeDir, laggedEye, 70, 68, "disengage", false, false);
        } else {
            // LOOK channel: track perceptually lagged eye position via 2nd-order GazeController.
            // While actively raising offhand shield, tighten tracking blend toward live attacker bearing
            // (still bounded by GazeController's physical spring angular speed — zero snap!) to prevent close-range flank leaks.
            boolean raisingShieldNow = shieldWanted || (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.OFF_HAND);
            Vec3 shieldTrackEye = raisingShieldNow
                ? laggedEye.lerp(target.getEyePosition(), 0.65)
                : laggedEye;
            arbiter.submit(ChannelArbiter.Channel.LOOK, 70, 0, "combat_look",
                () -> tc.smoothLookAt(bot, shieldTrackEye));
        }

        // MAINHAND channel: Attack Commitment + Fast-Combo Interruption + Genuine Whiff Possibility!
        if (!suppressMainHand) {
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 70, 1, "combat_melee", () -> {
                if (finalChoice.slot() >= 0 && finalChoice.slot() < 9 && bot.getInventory().selected != finalChoice.slot()) {
                    bot.getInventory().selected = finalChoice.slot();
                }

                // Smoothly tighten swing charge threshold from 0.98f toward 0.86f proportional to opponent rush posterior!
                float minCharge = (finalChoice.mode() != WeaponArsenal.WeaponMode.SHIELD_BREAK)
                    ? (float) (0.98 - 0.12 * tc.getIntentProbability(TacticalCombatSystem.OpponentIntent.AGGRESSIVE_RUSH))
                    : 0.98f;

                if (committedSwingCountdown > 0) {
                    inCriticalMicroFrame = true;
                    if (--committedSwingCountdown == 0 && !bot.isBlocking()) {
                        // Committed swing releases now! If opponent baited & stepped outside 3.15m, this genuinely WHIFFS!
                        executeMeleeSwingOrWhiff(target, finalChoice, finalStance, safelyElevated, reachDist <= 3.18 && canHitPhysically, tbb, tc);
                    }
                    return;
                }

                if (!bot.isBlocking() && attackCooldownTicks == 0 && bot.getAttackStrengthScale(0.0f) >= minCharge) {
                    if (reachDist <= 3.05 && canHitPhysically) {
                        inCriticalMicroFrame = true;
                        executeMeleeSwingOrWhiff(target, finalChoice, finalStance, safelyElevated, true, tbb, tc);
                    } else if (reachDist <= 3.58 && canHitPhysically && bot.zza > 0.3f) {
                        // Commit 2 ticks ahead while closing in — enables realistic spacing mindgames & whiffs!
                        committedSwingCountdown = 2;
                    }
                }
            });
        }

        // MOVE channel: Path-Guided Context Steering + Spacing Feint Brake!
        if (!holdElevatedVantage && !wantsBackTurnedDisengage) {
            // Trigger occasional spacing feint (brief step-in then 5-tick backstep) to bait eager opponents into whiffing!
            if (spacingFeintCooldown == 0 && finalStance == TacticalCombatSystem.CombatStance.DUEL_TRADE
                && reachDist >= 3.2 && reachDist <= 4.3 && target instanceof ServerPlayer
                && tbb.perceptionQueue.didPerceiveSwingRecently(target.getUUID(), now, 1200L)) {
                spacingFeintTicks = 6;
                spacingFeintCooldown = 55 + bot.getRandom().nextInt(35);
            }

            double desiredDist = switch (finalStance) {
                case PRESSURE -> 2.15;
                case DUEL_TRADE -> (spacingFeintTicks > 0 ? 3.85 : 2.65);
                case KITE_POKE -> 4.6;
                case DISENGAGE_COVER -> 8.5;
            };
            // Phase 1 Plan -> Phase 2 Commit: track BOTH self-displacement AND 3D reach convergence!
            if (bot.position().distanceToSqr(lastSteerCheckPos) < 0.04) {
                steeringStuckTicks++;
            } else {
                steeringStuckTicks = 0;
                lastSteerCheckPos = bot.position();
            }
            if (!target.getUUID().equals(reachProgressTargetUuid) || reachDist <= 3.15) {
                reachProgressTargetUuid = target.getUUID();
                bestObservedReachDist = reachDist;
                noReachProgressTicks = 0;
                meleePathCommitTicks = 0;
            } else if (reachDist < bestObservedReachDist - 0.15) {
                bestObservedReachDist = reachDist;
                noReachProgressTicks = 0;
            } else {
                noReachProgressTicks++;
            }

            boolean aquaticMeleePursuit = (bot.isInWater() || target.isInWater())
                && (finalStance == TacticalCombatSystem.CombatStance.PRESSURE
                    || finalStance == TacticalCombatSystem.CombatStance.DUEL_TRADE);
            if (!canHitPhysically && reachDist <= 4.5) {
                ctrl.navigateToward(target.blockPosition(), false, false);
            } else {
                // During aquatic melee pursuit, track the water target directly instead of snapping navGoal back to shore at 4.2m!
                BlockPos eqsGoal = (!aquaticMeleePursuit
                    && (reachDist > 4.2 || finalStance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER))
                    ? tc.pickTacticalMovePos(bot, target, finalStance, desiredDist, finalStance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER, bb)
                    : null;
                BlockPos navGoal = eqsGoal != null ? eqsGoal : target.blockPosition();
                // Eliminates the 3.05m..3.60m dead zone & shore-water ping-pong: once escalated to 3D Pathfinder,
                // hold commitment hysteresis (meleePathCommitTicks) until entering strike reach instead of snapping back at 0.15m!
                if (reachDist > 3.15 && (noReachProgressTicks > 14 || steeringStuckTicks > 18)) {
                    meleePathCommitTicks = Math.max(meleePathCommitTicks, aquaticMeleePursuit ? 24 : 12);
                }
                if (reachDist > 3.05 && (meleePathCommitTicks > 0 || noReachProgressTicks > 14 || steeringStuckTicks > 18)) {
                    if (meleePathCommitTicks > 0) meleePathCommitTicks--;
                    ctrl.navigateToward(navGoal, false, false);
                } else {
                    boolean wantCritJump = !suppressMainHand && !bot.isBlocking() && canHitPhysically && reachDist <= 3.15
                        && attackCooldownTicks == 0
                        && (finalStance == TacticalCombatSystem.CombatStance.PRESSURE || comboFollowUpTicks > 0 || tc.isPvpDesperationBurst())
                        && bot.onGround()
                        && Pathfinder.hasJumpHeadClearance(bot.serverLevel(), bot.blockPosition());
                    arbiter.submit(ChannelArbiter.Channel.MOVE, 65, 0, "combat_move", () -> {
                        Vec3 lookahead = (reachDist > 3.1 || eqsGoal != null) ? ctrl.computePathLookaheadDir(navGoal) : null;
                        boolean preferCover = finalStance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER || bb.effectiveCoverBias() > 0.35;
                        Vec3 steerDir = tc.computeContextSteeringVector(
                            bot, tbb, target, finalStance, desiredDist, bb.effectiveRiskTolerance(), preferCover, lookahead, bb
                        );
                        boolean sprintNow = !bot.isBlocking() && !tc.isFeintSneaking() && spacingFeintTicks == 0 && sprintResetTicks == 0;
                        ctrl.moveAlongWorldVector(steerDir, sprintNow, tc.isFeintSneaking());
                        if (wantCritJump && bot.onGround()) {
                            bot.jumpFromGround();
                        }
                        tc.maybePhaseTimedBowJuke(bot, target, reachDist, safelyElevated);
                    });
                }
            }
        }
    }

    /**
     * Physical Vantage-Hold Invariant: holding stationary on high ground is valid ONLY when the bot can
     * actually project force from this perch (within melee reach <= 3.55m or active ranged mode).
     */
    static boolean shouldHoldElevatedVantage(boolean safelyElevated, double reachDist, boolean isRangedMode) {
        return safelyElevated && (reachDist <= 3.55 || isRangedMode);
    }

    private void executeMeleeSwingOrWhiff(
        LivingEntity target,
        WeaponArsenal.WeaponChoice finalChoice,
        TacticalCombatSystem.CombatStance finalStance,
        boolean safelyElevated,
        boolean connectsHit,
        TacticalBlackboard tbb,
        TacticalCombatSystem tc
    ) {
        // Pure MAINHAND channel action: never mutates MOVE channel (jump/sprint) inside MAINHAND commit!
        bot.swing(InteractionHand.MAIN_HAND, true);
        if (connectsHit) {
            boolean wasTargetBlocking = tbb.perceptionQueue.isPerceivedRaisingShield(target.getUUID(), System.currentTimeMillis());
            double estDmg = finalChoice.entry() != null
                ? (finalChoice.entry().baseDamage() + finalChoice.entry().sharpness() * 0.6)
                : 4.0;
            bot.attack(target);
            tbb.recordObservedSelfHit(target.getUUID(), estDmg);
            tc.notifyLandedHit();
            noReachProgressTicks = 0;
            bestObservedReachDist = Double.POSITIVE_INFINITY;
            if (finalChoice.entry() != null && finalChoice.entry().kind() == WeaponArsenal.WeaponKind.AXE && wasTargetBlocking) {
                TacticalBlackboard.EntityBelief tb = tbb.getBelief(target.getUUID());
                if (tb != null) {
                    tb.observedShieldDisabledUntilMs = System.currentTimeMillis() + 4_600L;
                }
                comboFollowUpTicks = 45;
                AgentTelemetryProbe.record("COMBAT", "SHIELD_DISABLED", 400L, "target=" + target.getName().getString());
            } else if (finalChoice.mode() == WeaponArsenal.WeaponMode.SHIELD_BREAK) {
                comboFollowUpTicks = 30;
            }
        } else {
            // Whiffed swing resets attack strength timer cleanly via vanilla resetAttackStrengthTicker!
            bot.resetAttackStrengthTicker();
        }
        // Exact vanilla attack strength cadence & deterministic W-tap sprint reset (no cosmetic Random jitter)
        attackCooldownTicks = Math.max(4, (int) Math.ceil(bot.getCurrentItemAttackStrengthDelay()));
        sprintResetTicks = 2;
    }

    private void submitUtilityItem(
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

    private boolean isHoldingLoadedCrossbow() {
        ItemStack st = bot.getMainHandItem();
        return st.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(st);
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

    private void holdRangedWeapon() {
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

    /** Human-intuitive analytical gravity-arc approximation (replaces 14-iteration aimbot drag solver!). */
    private float[] computeAnalyticalBallisticToPoint(Vec3 point, double v0) {
        Vec3 muzzle = new Vec3(bot.getX(), bot.getEyeY() - 0.1, bot.getZ());
        double dx = point.x - muzzle.x;
        double dy = point.y - muzzle.y;
        double dz = point.z - muzzle.z;
        double horiz = Math.max(0.05, Math.hypot(dx, dz));
        double t = horiz / Math.max(0.6, v0 * 0.92);
        // Human archer rule-of-thumb gravity compensation (g_arrow ~ 0.05 b/t^2 -> 0.5 * g * t^2)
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

    private void submitRangedAttack(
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

        // Bow and uncharged Crossbow suffer severe drag in water -> prefer shore when engaging at range or pinned;
        // Trident fights natively in water (Impaling + zero water projectile drag)!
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
            inCriticalMicroFrame = true;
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
                        bot.setJumping(bot.isEyeInFluid(net.minecraft.tags.FluidTags.WATER));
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
                        bot.setJumping(bot.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) || bot.getY() < target.getY() - 0.35);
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
            // Compute fallback angle error if LOOK was preempted by a higher-priority reflex so bow draw never freezes!
            float effErr = lastErr[0] < 90.0f
                ? lastErr[0]
                : (float) Math.hypot(Mth.wrapDegrees(angles[0] - bot.getYRot()), angles[1] - bot.getXRot());
            // Natural release tolerance (3.2 deg, or impatient release after holding +8 ticks so she never freezes drawn!)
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
                        comboFollowUpTicks = 30;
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

    @Nullable
    public TacticalBlackboard.EntityBelief findBestSeekLosBelief() {
        long now = System.currentTimeMillis();
        TacticalBlackboard.EntityBelief best = null;
        double bestScore = 0.0;
        for (TacticalBlackboard.EntityBelief b : ctrl.getTacticalBlackboard().getAllBeliefs()) {
            if (b.visibleNow || (!b.isHostile() && !b.uuid.equals(ctrl.getBlackboard().explicitAttackUuid))) continue;
            // Ignore muffled sounds from a completely different floor without recent visual contact!
            if (b.lastVisibleMs == 0L && Math.abs(b.lastKnownPos.y - bot.getY()) >= 2.2) continue;
            double conf = b.confidence(now);
            if (conf <= 0.05) continue;
            double score = conf * (b.highUrgency ? 1.0 : 0.72);
            if (score > bestScore) {
                bestScore = score;
                best = b;
            }
        }
        return best;
    }

    public void submitSeekLos(ChannelArbiter arbiter, TacticalBlackboard.EntityBelief belief) {
        long now = System.currentTimeMillis();
        Vec3 refPos = belief.lastVisiblePos.horizontalDistanceSqr() > 0.001 ? belief.lastVisiblePos : belief.lastKnownPos;
        Vec3 virtualPos = belief.virtualExtrapolatedPos(now);
        // Project Occlusion-Shadow anchor 5.5m past the corner along opponent's escape/motion ray!
        Vec3 shadowDir = belief.lastVisibleVel.horizontalDistanceSqr() > 0.0025
            ? new Vec3(belief.lastVisibleVel.x, 0.0, belief.lastVisibleVel.z).normalize()
            : refPos.subtract(bot.position()).multiply(1.0, 0.0, 1.0);
        Vec3 shadowAnchor = shadowDir.horizontalDistanceSqr() > 0.01
            ? refPos.add(shadowDir.normalize().scale(5.5))
            : virtualPos;

        BlockHitResult clip = bot.serverLevel().clip(new ClipContext(
            refPos.add(0, 0.8, 0), shadowAnchor.add(0, 0.8, 0),
            ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
        ));
        Vec3 lookTarget = clip.getType() == HitResult.Type.MISS ? shadowAnchor : clip.getLocation();

        if (belief.confidence(now) > 0.5 && (rangedDrawTicks > 0 || isHoldingLoadedCrossbow())) {
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 76, 1, "seek_los_hold_ranged", true, this::holdRangedWeapon);
        }

        // Pre-aim at horizontal corner clearance level (never stare through floorboards!)
        Vec3 horizontalCorner = new Vec3(lookTarget.x, Math.max(bot.getY(), lookTarget.y) + 0.85, lookTarget.z);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 64, 0, "seek_los_look",
            () -> ctrl.getTacticalCombat().smoothLookAt(bot, horizontalCorner));

        // Phase 1 Plan -> Phase 2 Commit: submit navigation intents cleanly before arbiter.commit()!
        if (peekSampleCooldown > 0) peekSampleCooldown--;
        boolean reachedCached = cachedPeekPos != null
            && bot.position().distanceToSqr(Vec3.atBottomCenterOf(cachedPeekPos)) <= 2.25;
        if (cachedPeekPos == null || peekSampleCooldown == 0 || reachedCached) {
            cachedPeekPos = findBestInfoGainWaypoint(refPos, shadowAnchor);
            peekSampleCooldown = 14;
        }
        BlockPos dest = cachedPeekPos != null ? cachedPeekPos : BlockPos.containing(shadowAnchor);
        ctrl.navigateToward(dest, false, false);
    }

    /**
     * Multi-Ring Information-Gain & Occlusion-Flank Vantage Search:
     * Evaluates both near corner-peek spots (3-5m) AND proactive flank-push spots (6-12m around the
     * obstacle toward the occluded shadow) so Deepseek pushes or flanks to reclaim visual info instead of idling!
     */
    @Nullable
    private BlockPos findBestInfoGainWaypoint(Vec3 lastCorner, Vec3 shadowAnchor) {
        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        Vec3 botPos = bot.position();
        Vec3 toShadow = shadowAnchor.subtract(botPos).multiply(1.0, 0.0, 1.0);
        double curShadowDist = Math.max(0.5, toShadow.length());
        Vec3 fwd = toShadow.scale(1.0 / curShadowDist);
        Vec3 left = new Vec3(-fwd.z, 0.0, fwd.x);

        // Candidate templates: (forwardDist, lateralDist) covering near peeks + mid-range flank pushes!
        double[][] samples = {
            {0.0, 3.5}, {0.0, -3.5}, {3.0, 3.0}, {3.0, -3.0}, {4.0, 0.0},
            {6.0, 4.5}, {6.0, -4.5}, {7.5, 2.0}, {7.5, -2.0}, {8.5, 0.0},
            {10.0, 5.0}, {10.0, -5.0}, {11.0, 0.0}
        };

        BlockPos best = null;
        double bestScore = -Double.MAX_VALUE;
        for (double[] s : samples) {
            int cx = (int) Math.round(botPos.x + fwd.x * s[0] + left.x * s[1]);
            int cz = (int) Math.round(botPos.z + fwd.z * s[0] + left.z * s[1]);
            for (int dy = 2; dy >= -2; dy--) {
                BlockPos cand = new BlockPos(cx, origin.getY() + dy, cz);
                if (!Pathfinder.isStandable(level, cand, false) || Pathfinder.isHazard(level, cand)
                    || Pathfinder.isHazard(level, cand.below())) continue;
                Vec3 cPos = Vec3.atBottomCenterOf(cand);
                Vec3 eye = cPos.add(0.0, 0.75, 0.0);

                // Information gain: clear sightline to the occluded shadow OR past the last known corner
                boolean seesShadow = level.clip(new ClipContext(
                    eye, shadowAnchor.add(0.0, 0.9, 0.0),
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                )).getType() == HitResult.Type.MISS;
                boolean seesCorner = seesShadow || level.clip(new ClipContext(
                    eye, lastCorner.add(0.0, 0.9, 0.0),
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                )).getType() == HitResult.Type.MISS;

                double progress = curShadowDist - cPos.distanceTo(shadowAnchor);
                double flankBonus = Math.abs(s[1]) >= 2.5 ? 4.0 : 0.0;
                double travelCost = Math.sqrt(cand.distSqr(origin)) * 0.75;
                double score = (seesShadow ? 26.0 : (seesCorner ? 11.0 : 0.0))
                    + progress * 2.4 + flankBonus + (dy > 0 ? 1.5 : 0.0) - travelCost;
                if (score > bestScore) {
                    bestScore = score;
                    best = cand;
                }
                break;
            }
        }
        return best;
    }

    public static boolean hasPhysicalAttackLine(AgentPlayer bot, LivingEntity target) {
        Vec3 from = bot.getEyePosition();
        Vec3 chest = target.position().add(0.0, target.getBbHeight() * 0.55, 0.0);
        Vec3 head = target.getEyePosition();
        ServerLevel level = bot.serverLevel();
        BlockHitResult chestHit = level.clip(new ClipContext(from, chest, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
        if (chestHit.getType() == HitResult.Type.MISS) return true;
        BlockHitResult headHit = level.clip(new ClipContext(from, head, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
        return headHit.getType() == HitResult.Type.MISS;
    }

    public int countTridentsInInventory() {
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
}
