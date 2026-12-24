package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Extracted Combat Behavior module (owns target selection, ranged/melee execution,
 * ballistic spring-damped aiming, utility item use, flee, and LOS peek seeking).
 * Submits MOVE / LOOK / MAINHAND / OFFHAND intents into ChannelArbiter so eating,
 * shielding, glancing, and maneuvering compose naturally without single-winner locks.
 */
public final class CombatBehavior {
    private final AgentController ctrl;
    private final AgentPlayer bot;

    // Combat runtime state
    @Nullable private UUID activeCombatUuid = null;
    private int attackCooldownTicks = 0;
    private int rangedDrawTicks = 0;
    private int sprintResetTicks = 0;
    private int comboFollowUpTicks = 0;
    private long tridentReturnLockUntilMs = 0L;
    private int tridentCountBeforeThrow = 0;
    @Nullable private BlockPos cachedPeekPos = null;
    private int peekSampleCooldown = 0;
    private int utilityCooldownTicks = 0;
    private int eatingTicks = 0;
    private int eatingSlot = -1;
    private int eatCooldown = 0;
    private int steeringStuckTicks = 0;
    private Vec3 lastSteerCheckPos = Vec3.ZERO;

    public CombatBehavior(AgentController ctrl, AgentPlayer bot) {
        this.ctrl = ctrl;
        this.bot = bot;
    }

    public void tickTimers() {
        if (attackCooldownTicks > 0) attackCooldownTicks--;
        if (sprintResetTicks > 0) sprintResetTicks--;
        if (comboFollowUpTicks > 0) comboFollowUpTicks--;
        if (utilityCooldownTicks > 0) utilityCooldownTicks--;
        if (eatCooldown > 0) eatCooldown--;
        if (tridentReturnLockUntilMs > 0L) {
            if (System.currentTimeMillis() >= tridentReturnLockUntilMs
                || countTridentsInInventory() >= tridentCountBeforeThrow) {
                tridentReturnLockUntilMs = 0L;
            }
        }
    }

    public void reset() {
        activeCombatUuid = null;
        cachedPeekPos = null;
        rangedDrawTicks = 0;
        eatingTicks = 0;
        eatingSlot = -1;
        steeringStuckTicks = 0;
    }

    public void clearActiveCombat() {
        activeCombatUuid = null;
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
        return eatingTicks > 0;
    }

    public boolean isTridentReturnLocked() {
        return tridentReturnLockUntilMs > 0L && System.currentTimeMillis() < tridentReturnLockUntilMs;
    }

    public void cancelRangedDraw() {
        if (rangedDrawTicks > 0) {
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                bot.stopUsingItem();
            }
            rangedDrawTicks = 0;
        }
    }

    public void cancelEating() {
        if (eatingTicks > 0) {
            if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
                bot.stopUsingItem();
            }
            eatingTicks = 0;
            eatingSlot = -1;
        }
    }

    @Nullable
    public LivingEntity getActiveCombatEntity() {
        if (activeCombatUuid == null) return null;
        Entity e = bot.serverLevel().getEntity(activeCombatUuid);
        return (e instanceof LivingEntity le && le.isAlive()) ? le : null;
    }

    /**
     * Selects the best combat target strictly from TacticalBlackboard beliefs (Single Source of Truth!).
     * Never scans level.getEntitiesOfClass() directly.
     */
    @Nullable
    public LivingEntity selectBestCombatTarget(@Nullable Entity followTarget) {
        ServerLevel level = bot.serverLevel();
        AgentBlackboard bb = ctrl.getBlackboard();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        boolean hasRanged = ctrl.hasRangedWeapon();

        // 1. Explicit target first (up to 64m for arena PvP engagements)
        if (bb.explicitAttackUuid != null) {
            Entity e = level.getEntity(bb.explicitAttackUuid);
            if (e instanceof LivingEntity le && le.isAlive() && bot.distanceTo(le) <= 64.0 && ctrl.isReachableTarget(le, hasRanged)) {
                return le;
            }
            if (e == null || !e.isAlive()) {
                bb.explicitAttackUuid = null;
            }
        }

        if (bb.huntMode == AgentBlackboard.HuntMode.PASSIVE && bb.huntTypes.isEmpty()) return null;

        LivingEntity best = null;
        double bestScore = -1.0;

        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.visibleNow && !b.isHostile()) continue;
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

            double dist = bot.distanceTo(le);
            double absDy = Math.abs(le.getY() - bot.getY());
            boolean canSee = b.visibleNow;

            if (!isThreat) {
                if (!canSee && dist > 4.0) continue;
                if (absDy > 4.5 && !hasRanged) continue;
            }

            double score = (isThreat ? 42.0 : (attackingFollowTarget ? 38.0 : (inHuntTypes ? 30.0 : 20.0)))
                - dist - (absDy * 4.5) - (canSee ? 0.0 : 16.0)
                + b.powerRating() * 3.5;
            double transitToll = TacticalCombatSystem.computeTransitToll(
                bot, le, tbb, hasRanged && canSee, bb.effectiveGambleDiscount()
            );
            score -= transitToll;
            if (score > bestScore) {
                bestScore = score;
                best = le;
            }
        }
        return best;
    }

    /** Finds an imminent explosive threat strictly via TacticalBlackboard ThreatProfile (no scattered instanceof Creeper). */
    @Nullable
    public LivingEntity findImminentExplosive() {
        ServerLevel level = bot.serverLevel();
        for (TacticalBlackboard.EntityBelief b : ctrl.getTacticalBlackboard().getAllBeliefs()) {
            if (!b.profile.explosive()) continue;
            Entity e = level.getEntity(b.uuid);
            if (e instanceof LivingEntity le && le.isAlive() && bot.distanceTo(le) <= 6.5
                && b.profile.isImminentExplosion(le)) {
                return le;
            }
        }
        return null;
    }

    /**
     * Submits concurrent EAT_FOOD intents to MAINHAND + optional MOVE backpedal (never blocks LOOK/OFFHAND!).
     */
    public void submitEatFood(ChannelArbiter arbiter, int slot, @Nullable LivingEntity threat, boolean urgent) {
        ItemStack food = bot.getInventory().getItem(slot);
        var props = food.get(DataComponents.FOOD);
        if (props == null) {
            cancelEating();
            return;
        }
        int mainPri = urgent ? 82 : 68;
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, mainPri, 4, "eat", () -> {
            if (slot != eatingSlot) {
                eatingSlot = slot;
                eatingTicks = 0;
            }
            bot.getInventory().selected = slot;
            bot.setSprinting(false);
            if (!bot.isUsingItem()) {
                bot.startUsingItem(InteractionHand.MAIN_HAND);
            }
            if (++eatingTicks >= 32) {
                if (bot.isUsingItem()) bot.stopUsingItem();
                bot.getFoodData().eat(props);
                if (bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL) {
                    food.shrink(1);
                }
                bot.swing(InteractionHand.MAIN_HAND, true);
                eatingTicks = 0;
                eatingSlot = -1;
                eatCooldown = 16;
            }
        });
        // Gently retreat/strafe behind cover while eating when threat is nearby (concurrent MOVE channel!)
        if (threat != null && bot.distanceTo(threat) < 12.0) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, urgent ? 74 : 58, 0, "eat_kite", () -> {
                Vec3 steer = ctrl.getTacticalCombat().computeContextSteeringVector(
                    bot, ctrl.getTacticalBlackboard(), threat,
                    TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 11.0,
                    Math.min(0.35, ctrl.getBlackboard().effectiveRiskTolerance()), true,
                    ctrl.computePathLookaheadDir(threat.blockPosition()), ctrl.getBlackboard()
                );
                ctrl.moveAlongWorldVector(steer, false, false);
            });
            arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 0, "eat_glance",
                () -> ctrl.getTacticalCombat().smoothLookAt(bot, threat.getEyePosition()));
        }
    }

    /** Submits concurrent FLEE / explosive-kite intents onto MOVE, LOOK, and OFFHAND channels. */
    public void submitFlee(ChannelArbiter arbiter, LivingEntity threat) {
        if (bot.isPassenger()) bot.stopRiding();
        TacticalCombatSystem tc = ctrl.getTacticalCombat();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        TacticalBlackboard.EntityBelief belief = tbb.getBelief(threat.getUUID());
        boolean explosive = belief != null && belief.profile.isImminentExplosion(threat);

        arbiter.submit(ChannelArbiter.Channel.LOOK, 86, 0, "flee_look",
            () -> tc.smoothLookAt(bot, threat.getEyePosition()));

        arbiter.submit(ChannelArbiter.Channel.OFFHAND, 90, 4, "flee_shield", () -> {
            if (explosive && bot.distanceTo(threat) <= 5.8) {
                tc.updateReactiveShield(bot, null, threat, bot.distanceTo(threat), false, tbb);
            } else {
                tc.updateReactiveShield(bot, threat, null, bot.distanceTo(threat), false, tbb);
            }
        });

        arbiter.submit(ChannelArbiter.Channel.MOVE, 88, 2, "flee_move", () -> {
            if (explosive && bot.distanceTo(threat) <= 5.8) {
                Vec3 backDir = bot.position().subtract(threat.position());
                if (backDir.horizontalDistanceSqr() > 0.01) {
                    ctrl.moveAlongWorldVector(backDir.normalize(), false, false);
                }
                return;
            }
            Vec3 steerDir = tc.computeContextSteeringVector(
                bot, tbb, threat, TacticalCombatSystem.CombatStance.DISENGAGE_COVER, 11.0,
                Math.min(0.35, ctrl.getBlackboard().effectiveRiskTolerance()), true,
                null, ctrl.getBlackboard()
            );
            ctrl.moveAlongWorldVector(steerDir, !bot.isBlocking() && !tc.isFeintSneaking(), tc.isFeintSneaking());
        });
    }

    /**
     * Submits combat intents into the 4-channel arbiter (LOOK / OFFHAND / MAINHAND / MOVE).
     * Uses Path-Guided Context Steering for smooth追击+走位 fusion with U-corner fallback.
     */
    public void submitCombat(ChannelArbiter arbiter, LivingEntity target, boolean suppressMainHand) {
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

        activeCombatUuid = target.getUUID();
        ctrl.markRecentCombat();
        tbb.refreshActiveCombat(target.getUUID());
        if (target instanceof ServerPlayer) {
            ctrl.checkPvpLowSupply(target);
        }

        // Capability-driven vertical escape (replaces instanceof IronGolem!):
        // Trigger 3-block pillar against ANY high-burst, non-ranged, low-vertical-mobility brute!
        TacticalBlackboard.EntityBelief targetBelief = tbb.getBelief(target.getUUID());
        boolean favorsPillar = targetBelief != null && targetBelief.profile.favorsVerticalEscape();
        if (bb.autoIronGolemPillar && favorsPillar
            && !bot.isInWater() && bot.onGround()
            && (bot.getY() - target.getY()) < 2.2
            && bot.distanceTo(target) < 6.0
            && ctrl.countSolidBlocksInHotbar() >= 3) {
            tc.stopBlocking(bot);
            ctrl.setPillarUp(3, null, "tactic_vertical_escape_pillar");
            return;
        }

        double reachDist = ctrl.distanceToHitbox(target);
        boolean safelyElevated = (bot.getY() - target.getY()) >= 2.2;

        // 1. Opponent intent classifier
        tc.updateOpponentIntent(bot, target);

        // 2. Count nearby enemies & allies strictly from TacticalBlackboard beliefs
        int nearbyEnemies = 1;
        int nearbyAllies = 0;
        for (TacticalBlackboard.EntityBelief other : tbb.getAllBeliefs()) {
            if (other.uuid.equals(target.getUUID())) continue;
            if (other.lastKnownPos.distanceTo(target.position()) <= 3.0) {
                if (other.isHostile()) nearbyEnemies++;
                else if (other.isPlayer) nearbyAllies++;
            }
        }

        // 3. Optional tactical utility item check (wind charge / ender pearl / snowball / cobweb / splash potion)
        boolean needEscape = bot.getHealth() <= 8.5f && reachDist <= 6.0;
        boolean needHeal = bot.getHealth() <= 10.5f;
        double shieldBias = targetBelief != null ? targetBelief.habits.shieldRate : 0.0;
        if (!suppressMainHand && utilityCooldownTicks == 0) {
            WeaponArsenal.UtilityPick util = WeaponArsenal.selectBestUtilityItem(bot, reachDist, shieldBias, needEscape, needHeal);
            if (util != null && (util.affordance().category() == Affordance.Category.CONTROL
                || util.affordance().category() == Affordance.Category.MOBILITY
                || (util.affordance().category() == Affordance.Category.HEAL && util.affordance().id().startsWith("splash")))) {
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 84, 3, "combat_utility", () -> {
                    bot.getInventory().selected = util.hotbarSlot();
                    ItemStack st = bot.getMainHandItem();
                    if (!st.isEmpty()) {
                        bot.gameMode.useItem(bot, bot.serverLevel(), st, InteractionHand.MAIN_HAND);
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        utilityCooldownTicks = 28;
                    }
                });
                arbiter.submit(ChannelArbiter.Channel.LOOK, 84, 2, "combat_utility_look",
                    () -> tc.smoothLookAt(bot, target.getEyePosition()));
            }
        }

        // 4. Query IAUS WeaponArsenal
        WeaponArsenal.WeaponChoice choice = ctrl.getArsenal().selectBestForTarget(
            bot, target, reachDist, safelyElevated, nearbyEnemies, nearbyAllies, isTridentReturnLocked(), tbb
        );

        // 5. Evaluate IAUS Stance (with inertia + Top-K Softmax + LLM tactical intent bias)
        TacticalCombatSystem.CombatStance stance = tc.evaluateStance(bot, target, choice.mode(), reachDist, tbb, bb);

        boolean isRangedMode = choice.mode() == WeaponArsenal.WeaponMode.SHOOT_BOW
            || choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW
            || choice.mode() == WeaponArsenal.WeaponMode.THROW_TRIDENT;

        boolean canHitPhysically = hasPhysicalAttackLine(bot, target);

        if (!suppressMainHand && isRangedMode && canHitPhysically) {
            if (choice.slot() >= 0 && choice.slot() < 9 && bot.getInventory().selected != choice.slot()) {
                cancelRangedDraw();
                bot.getInventory().selected = choice.slot();
            }
            submitRangedAttack(arbiter, target, choice, reachDist, safelyElevated, stance);
            return;
        }

        cancelRangedDraw();

        // LOOK channel: smooth spring-damped tracking
        arbiter.submit(ChannelArbiter.Channel.LOOK, 70, 0, "combat_look",
            () -> tc.smoothLookAt(bot, target.getEyePosition()));

        // OFFHAND channel: reactive shield driven by PerceptionQueue
        arbiter.submit(ChannelArbiter.Channel.OFFHAND, 72, 2, "combat_shield",
            () -> tc.updateReactiveShield(bot, target, null, reachDist, false, tbb));

        // MAINHAND channel: melee strike ONLY with unobstructed COLLIDER ray (never swing through glass/bars/closed doors!)
        if (!suppressMainHand) {
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 70, 1, "combat_melee", () -> {
                if (choice.slot() >= 0 && choice.slot() < 9 && bot.getInventory().selected != choice.slot()) {
                    bot.getInventory().selected = choice.slot();
                }
                if (reachDist <= 3.25 && canHitPhysically && !bot.isBlocking() && attackCooldownTicks == 0
                    && bot.getAttackStrengthScale(0.0f) >= 1.0f) {
                    if ((stance == TacticalCombatSystem.CombatStance.PRESSURE || comboFollowUpTicks > 0 || tc.isPvpDesperationBurst())
                        && !safelyElevated && bot.onGround()
                        && Pathfinder.isPassable(bot.serverLevel(), bot.blockPosition().above())) {
                        bot.jumpFromGround();
                    }
                    if (!safelyElevated && sprintResetTicks == 0 && bot.zza > 0.2f) {
                        bot.setSprinting(true);
                    }
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    double estDmg = choice.entry() != null
                        ? (choice.entry().baseDamage() + choice.entry().sharpness() * 0.6)
                        : 4.0;
                    bot.attack(target);
                    tbb.recordObservedSelfHit(target.getUUID(), estDmg);
                    attackCooldownTicks = Math.max(4, (int) Math.ceil(bot.getCurrentItemAttackStrengthDelay()));
                    sprintResetTicks = 3;
                    if (choice.mode() == WeaponArsenal.WeaponMode.SHIELD_BREAK) {
                        comboFollowUpTicks = 30;
                    }
                }
            });
        }

        // MOVE channel: unified Path-Guided Context Steering (never drops back to dumb straight-line walk in 1v1!)
        if (!safelyElevated) {
            double desiredDist = switch (stance) {
                case PRESSURE -> 2.15;
                case DUEL_TRADE -> 2.65;
                case KITE_POKE -> 4.6;
                case DISENGAGE_COVER -> 8.5;
            };
            arbiter.submit(ChannelArbiter.Channel.MOVE, 65, 0, "combat_move", () -> {
                // If close in Euclidean distance but blocked by glass/bars/closed door, route around via A*!
                if (!canHitPhysically && reachDist <= 4.5) {
                    ctrl.navigateToward(target.blockPosition(), false);
                    return;
                }
                // Wire pickTacticalMovePos (EQS) as macro destination hint for steering!
                BlockPos eqsGoal = (reachDist > 4.2 || stance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER)
                    ? tc.pickTacticalMovePos(bot, target, stance, desiredDist, stance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER, bb)
                    : null;
                BlockPos navGoal = eqsGoal != null ? eqsGoal : target.blockPosition();
                Vec3 lookahead = (reachDist > 3.1 || eqsGoal != null) ? ctrl.computePathLookaheadDir(navGoal) : null;

                // U-corner stuck fallback: if steering displacement is tiny for > 18 ticks while far, follow pure A*
                if (bot.position().distanceToSqr(lastSteerCheckPos) < 0.04) {
                    steeringStuckTicks++;
                } else {
                    steeringStuckTicks = 0;
                    lastSteerCheckPos = bot.position();
                }
                if (steeringStuckTicks > 18 && reachDist > 3.6) {
                    ctrl.navigateToward(navGoal, false);
                    return;
                }

                boolean preferCover = stance == TacticalCombatSystem.CombatStance.DISENGAGE_COVER || bb.effectiveCoverBias() > 0.35;
                Vec3 steerDir = tc.computeContextSteeringVector(
                    bot, tbb, target, stance, desiredDist, bb.effectiveRiskTolerance(), preferCover, lookahead, bb
                );
                ctrl.moveAlongWorldVector(steerDir, !bot.isBlocking() && !tc.isFeintSneaking(), tc.isFeintSneaking());
                if (TacticalCombatSystem.isEnemyAimingRanged(target)) {
                    tc.maybeAntiAimJumpJuke(bot, target, reachDist, safelyElevated);
                }
            });
        }
    }

    private void submitRangedAttack(
        ChannelArbiter arbiter,
        LivingEntity target,
        WeaponArsenal.WeaponChoice choice,
        double reachDist,
        boolean safelyElevated,
        TacticalCombatSystem.CombatStance stance
    ) {
        TacticalCombatSystem tc = ctrl.getTacticalCombat();
        TacticalBlackboard tbb = ctrl.getTacticalBlackboard();
        AgentBlackboard bb = ctrl.getBlackboard();
        ItemStack stack = bot.getMainHandItem();
        boolean isPreloadedCrossbow = choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW
            && stack.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(stack);

        if (bot.isInWater() && !isPreloadedCrossbow) {
            BlockPos shore = ctrl.findNearestSafeShore(bot.serverLevel(), bot.blockPosition(), 4);
            if (shore != null && (bot.horizontalCollision || bot.blockPosition().distSqr(shore) <= 9.0)) {
                cancelRangedDraw();
                arbiter.submit(ChannelArbiter.Channel.MOVE, 76, 3, "ranged_shore_exit", () -> {
                    ctrl.moveDirectlyToward(Vec3.atBottomCenterOf(shore));
                    bot.setJumping(true);
                });
                return;
            }
        }

        int targetBowTicks = (reachDist < 9.0 && choice.entry() != null && choice.entry().flame() > 0) ? 14 : 20;
        boolean aboutToRelease = isPreloadedCrossbow
            || (choice.mode() == WeaponArsenal.WeaponMode.SHOOT_BOW && rangedDrawTicks >= targetBowTicks - 2)
            || (choice.mode() == WeaponArsenal.WeaponMode.THROW_TRIDENT && rangedDrawTicks >= 9);

        double projSpeed = switch (choice.mode()) {
            case SHOOT_CROSSBOW -> 3.15;
            case THROW_TRIDENT -> 2.5;
            case SHOOT_BOW -> Math.max(0.6, BowItem.getPowerForTime(Math.max(rangedDrawTicks, targetBowTicks)) * 3.0);
            default -> 3.0;
        };

        float[] angles = computeBallisticAngles(target, projSpeed);
        final float[] lastErr = {99.0f};
        arbiter.submit(ChannelArbiter.Channel.LOOK, 78, 0, "ranged_aim",
            () -> lastErr[0] = tc.smoothLookAtAngles(bot, angles[0], angles[1]));

        arbiter.submit(ChannelArbiter.Channel.OFFHAND, 75, 0, "ranged_lower_shield",
            () -> tc.stopBlocking(bot));

        // Stabilize via MOVE channel intent (replaces raw setDeltaMovement hack!)
        if (!safelyElevated) {
            if (aboutToRelease) {
                arbiter.submit(ChannelArbiter.Channel.MOVE, 78, 2, "ranged_steady", () -> {
                    bot.zza = 0.0f;
                    bot.xxa = 0.0f;
                    bot.setSprinting(false);
                });
            } else {
                arbiter.submit(ChannelArbiter.Channel.MOVE, 66, 0, "ranged_kite", () -> {
                    boolean preferCoverPeek = TacticalCombatSystem.isEnemyAimingRanged(target);
                    Vec3 steerDir = tc.computeContextSteeringVector(
                        bot, tbb, target, stance, 9.5, bb.effectiveRiskTolerance(), preferCoverPeek, null, bb
                    );
                    ctrl.moveAlongWorldVector(steerDir, false, tc.isFeintSneaking());
                    tc.maybeAntiAimJumpJuke(bot, target, reachDist, safelyElevated);
                });
            }
        }

        // Release only when angular error < 1.8° and stabilized for >= 2 ticks (or failsafe timeout)
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 76, 1, "ranged_fire", () -> {
            boolean aimReady = (lastErr[0] < 1.8f && tc.getAimStableTicks() >= 2) || rangedDrawTicks >= targetBowTicks + 10;
            if (choice.mode() == WeaponArsenal.WeaponMode.SHOOT_CROSSBOW && stack.getItem() instanceof CrossbowItem) {
                if (CrossbowItem.isCharged(stack)) {
                    if (aimReady || isPreloadedCrossbow && tc.getAimStableTicks() >= 1) {
                        if (bot.isUsingItem()) bot.stopUsingItem();
                        bot.gameMode.useItem(bot, bot.serverLevel(), stack, InteractionHand.MAIN_HAND);
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        rangedDrawTicks = 0;
                        comboFollowUpTicks = 30;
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
                    }
                }
            }
        });
    }

    /** Exact MC 1.21.4 discrete drag+gravity solver returning [goalYaw, goalPitch] for spring-damped aiming. */
    private float[] computeBallisticAngles(LivingEntity target, double v0) {
        Vec3 muzzle = new Vec3(bot.getX(), bot.getEyeY() - 0.1, bot.getZ());
        Vec3 targetCenter = target.position().add(0.0, target.getBbHeight() * 0.55, 0.0);
        Vec3 targetVel = target.getDeltaMovement();
        Vec3 shooterVel = bot.getDeltaMovement();

        double horizDist = Math.hypot(targetCenter.x - muzzle.x, targetCenter.z - muzzle.z);
        double flightTicks = Math.max(1.0, horizDist / Math.max(0.8, v0));
        Vec3 aimPoint = targetCenter;
        for (int iter = 0; iter < 2; iter++) {
            double clampedT = Math.min(28.0, flightTicks);
            double leadX = targetVel.x * clampedT * 0.85 - shooterVel.x * clampedT * 0.45;
            double leadY = target.onGround() ? 0.0 : targetVel.y * clampedT * 0.4;
            double leadZ = targetVel.z * clampedT * 0.85 - shooterVel.z * clampedT * 0.45;
            aimPoint = targetCenter.add(leadX, leadY, leadZ);
            horizDist = Math.hypot(aimPoint.x - muzzle.x, aimPoint.z - muzzle.z);
            double arg = 1.0 - (0.01 * horizDist) / Math.max(0.8, v0);
            flightTicks = (arg > 0.05) ? (Math.log(arg) / Math.log(0.99)) : (horizDist / Math.max(0.8, v0));
        }

        double dx = aimPoint.x - muzzle.x;
        double dz = aimPoint.z - muzzle.z;
        double dy = aimPoint.y - muzzle.y;
        double R = Math.max(0.05, Math.hypot(dx, dz));

        double lo = Math.toRadians(-75.0);
        double hi = Math.toRadians(60.0);
        double bestTheta = Math.atan2(dy, R);
        for (int i = 0; i < 14; i++) {
            double mid = 0.5 * (lo + hi);
            double vx = v0 * Math.cos(mid);
            double vy = v0 * Math.sin(mid);
            double arg = 1.0 - (0.01 * R) / Math.max(0.05, vx);
            if (arg <= 0.01) {
                hi = mid;
                continue;
            }
            double t = Math.log(arg) / Math.log(0.99);
            double S = (1.0 - Math.pow(0.99, t)) / 0.01;
            double simY = (vy + 5.0) * S - 5.0 * t;
            bestTheta = mid;
            if (simY < dy) lo = mid;
            else hi = mid;
        }
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) Mth.clamp(-Math.toDegrees(bestTheta), -89.0, 89.0);
        return new float[]{yaw, pitch};
    }

    /** Returns the highest-confidence hostile phantom belief for SEEK_LOS (replaces legacy TargetBelief). */
    @Nullable
    public TacticalBlackboard.EntityBelief findBestSeekLosBelief() {
        long now = System.currentTimeMillis();
        TacticalBlackboard.EntityBelief best = null;
        double bestScore = 0.0;
        for (TacticalBlackboard.EntityBelief b : ctrl.getTacticalBlackboard().getAllBeliefs()) {
            if (b.visibleNow || (!b.isHostile() && !b.uuid.equals(ctrl.getBlackboard().explicitAttackUuid))) continue;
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
        Vec3 virtualPos = belief.virtualExtrapolatedPos(now);
        BlockHitResult clip = bot.serverLevel().clip(new ClipContext(
            belief.lastKnownPos.add(0, 0.8, 0), virtualPos.add(0, 0.8, 0),
            ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
        ));
        Vec3 lookTarget = clip.getType() == HitResult.Type.MISS ? virtualPos : clip.getLocation();

        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 0, "seek_los_look",
            () -> ctrl.getTacticalCombat().smoothLookAt(bot, lookTarget.add(0, 0.9, 0)));

        arbiter.submit(ChannelArbiter.Channel.MOVE, 60, 0, "seek_los_move", () -> {
            if (peekSampleCooldown > 0) peekSampleCooldown--;
            if (cachedPeekPos == null || peekSampleCooldown == 0) {
                cachedPeekPos = findBestPeekVantage(lookTarget);
                peekSampleCooldown = 20;
            }
            BlockPos dest = cachedPeekPos != null ? cachedPeekPos : BlockPos.containing(lookTarget);
            ctrl.navigateToward(dest, false, false);
        });
    }

    @Nullable
    private BlockPos findBestPeekVantage(Vec3 targetPos) {
        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        BlockPos best = null;
        double bestScore = -Double.MAX_VALUE;
        int[][] offsets = {
            {3, 0}, {-3, 0}, {0, 3}, {0, -3},
            {4, 3}, {-4, 3}, {4, -3}, {-4, -3},
            {2, 2}, {-2, 2}, {2, -2}, {-2, -2}
        };
        for (int[] off : offsets) {
            for (int dy = 1; dy >= -1; dy--) {
                BlockPos cand = origin.offset(off[0], dy, off[1]);
                if (!Pathfinder.isStandable(level, cand, false) || Pathfinder.isHazard(level, cand)) continue;
                Vec3 eye = Vec3.atBottomCenterOf(cand).add(0, 0.75, 0);
                BlockHitResult hit = level.clip(new ClipContext(
                    eye, targetPos.add(0, 0.9, 0),
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                ));
                if (hit.getType() == HitResult.Type.MISS) {
                    double score = -Math.sqrt(cand.distSqr(origin)) + (dy > 0 ? 1.5 : 0.0);
                    if (score > bestScore) {
                        bestScore = score;
                        best = cand;
                    }
                    break;
                }
            }
        }
        return best;
    }

    /**
     * Physical COLLIDER line-of-attack check (blocks glass, glass panes, iron bars, closed doors, etc.,
     * unlike LivingEntity.hasLineOfSight which only clips VISUAL opacity).
     */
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
