package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/**
 * Tactical Combat System (20Hz System 1) — upgraded with:
 * 1. Path-Guided 12-Sector Context Steering (macro A* lookahead waypoint injected into interestRing,
 *    longer 3-4 block hazard probes, continuous LLM anchor + coverBias + spacingBias modulation).
 * 2. IAUS Utility-Curve Stance Evaluation with Inertia/Hysteresis (+0.12 + MinLockTicks)
 *    and Top-K (K=3) Softmax temperature sampling driven by riskTolerance.
 * 3. Perceptual Latency Queue consumption for reactive shield defense (no 0-tick command reading).
 * 4. Symmetric health observation (reads EntityBelief.estimatedHpRatio(), NEVER target.getHealth()).
 * 5. Spring-damped smoothLookAtAngles() overload for ballistic aiming (no instant snap-lock).
 */
public final class TacticalCombatSystem {

    public enum OpponentIntent {
        NEUTRAL,
        AGGRESSIVE_RUSH,
        RETREATING_HEAL,
        KITING_POKE,
        TERRAIN_EXPLOIT
    }

    public enum CombatStance {
        PRESSURE,
        DUEL_TRADE,
        KITE_POKE,
        DISENGAGE_COVER
    }

    // Sliding-window opponent kinematics
    @Nullable private UUID trackedOpponentUuid = null;
    private double prevTargetDist = -1.0;
    private double prevTargetY = 0.0;
    private double emaRadialVel = 0.0;
    private double emaVerticalGain = 0.0;
    private int rangedHoldTicks = 0;
    private int healUseTicks = 0;
    private OpponentIntent currentIntent = OpponentIntent.NEUTRAL;
    private CombatStance currentStance = CombatStance.DUEL_TRADE;
    private int stanceLockTicks = 0;

    // Reactive shield & strafe rhythm
    private int shieldHoldTicks = 0;
    private int strafeDir = 1;
    private int strafeFlipCooldown = 0;

    // EQS tactical waypoint cache
    @Nullable private BlockPos cachedTacticalPos = null;
    private int eqsCooldown = 0;

    // 12-Sector Polar Context Steering
    public static final int SECTORS = 12;
    private final double[] dangerRing = new double[SECTORS];
    private final double[] interestRing = new double[SECTORS];
    private final boolean[] hardVetoRing = new boolean[SECTORS];
    private double encirclementIndex = 0.0;
    private int weakestSector = 0;
    private int pvpPressureTicks = 0;
    private int feintSneakTicks = 0;

    // 2nd-order spring-damped aim velocities (degrees/tick)
    private float yawVel = 0.0f;
    private float pitchVel = 0.0f;
    private int aimStableTicks = 0;

    public double getEncirclementIndex() {
        return encirclementIndex;
    }

    public int getWeakestSector() {
        return weakestSector;
    }

    public int getAimStableTicks() {
        return aimStableTicks;
    }

    public String getWeakestDirectionName() {
        double deg = (weakestSector * 30.0) % 360.0;
        if (deg < 22.5 || deg >= 337.5) return "E";
        if (deg < 67.5) return "SE";
        if (deg < 112.5) return "S";
        if (deg < 157.5) return "SW";
        if (deg < 202.5) return "W";
        if (deg < 247.5) return "NW";
        if (deg < 292.5) return "N";
        return "NE";
    }

    public boolean isFeintSneaking() {
        return feintSneakTicks > 0;
    }

    public boolean isPvpDesperationBurst() {
        return pvpPressureTicks >= 120;
    }

    /**
     * Reserved hook for future PvP terrain-mutation policy (disabled by current requirements).
     * TODO: Connect to Affordance.TerrainAction.PLACE_COVER when terrain destruction/placement is enabled in PvP.
     */
    @SuppressWarnings("unused")
    public Affordance.TerrainAction evaluateTerrainActionPlaceholder(double distToNearestCover, boolean underRangedFire, boolean lowHp) {
        return Affordance.TerrainAction.NONE;
    }

    /** Backwards-compatible overload without lookahead/blackboard intent. */
    public Vec3 computeContextSteeringVector(
        AgentPlayer bot,
        TacticalBlackboard tbb,
        @Nullable LivingEntity primaryTarget,
        CombatStance stance,
        double desiredDist,
        double baseRiskTolerance,
        boolean preferCoverPeek
    ) {
        return computeContextSteeringVector(bot, tbb, primaryTarget, stance, desiredDist, baseRiskTolerance, preferCoverPeek, null, null);
    }

    /**
     * Path-Guided 12-Sector Polar Context Steering:
     * - Macro A* lookahead waypoint (3-4m ahead) injects primary navigation direction into interestRing.
     * - Optional LLM spatial anchor (anchorDx, anchorDz, anchorWeight) & coverBias modulate interestRing.
     * - Opponent habit bias (shieldRate -> flank; rangedRate -> erratic strafe flips & cover).
     * - Terrain hazards probed up to 3.8 blocks so walls/cliffs/lava are avoided smoothly.
     */
    public Vec3 computeContextSteeringVector(
        AgentPlayer bot,
        TacticalBlackboard tbb,
        @Nullable LivingEntity primaryTarget,
        CombatStance stance,
        double desiredDist,
        double baseRiskTolerance,
        boolean preferCoverPeek,
        @Nullable Vec3 macroLookaheadDir,
        @Nullable AgentBlackboard bb
    ) {
        ServerLevel level = bot.serverLevel();
        long now = System.currentTimeMillis();
        for (int i = 0; i < SECTORS; i++) {
            dangerRing[i] = 0.0;
            interestRing[i] = 0.0;
            hardVetoRing[i] = false;
        }

        int hostileMobCount = 0;
        int hostilePlayerCount = 0;
        TacticalBlackboard.EntityBelief targetBelief = primaryTarget != null ? tbb.getBelief(primaryTarget.getUUID()) : null;

        // 1. Project hostile beliefs onto Danger[12]
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.isHostile()) continue;
            if (b.isPlayer) hostilePlayerCount++;
            else hostileMobCount++;

            Vec3 bPos = b.predictedPos(now);
            double dx = bPos.x - bot.getX();
            double dz = bPos.z - bot.getZ();
            double dist = Math.max(0.5, Math.hypot(dx, dz));
            if (dist > 24.0) continue;

            double angle = Math.atan2(dz, dx);
            boolean lethalBoom = b.profile.explosive() && dist < 5.5;
            double threatMag = Math.min(1.15, (b.powerRating() * (b.observedRanged ? 1.25 : 1.0)) / (2.0 + dist * 0.25));

            for (int s = 0; s < SECTORS; s++) {
                double sAng = s * (Math.PI * 2.0 / SECTORS);
                double align = Math.cos(sAng - angle);
                if (align > 0.1) {
                    dangerRing[s] += threatMag * align * align;
                    if (lethalBoom && align > 0.45) {
                        hardVetoRing[s] = true;
                    }
                }
            }
        }

        // 2. Project local terrain hazards using exact 2.5D column surface deltas (no slab-as-wall bugs!)
        double botY = bot.getY();
        for (int s = 0; s < SECTORS; s++) {
            double sAng = s * (Math.PI * 2.0 / SECTORS);
            double sx = Math.cos(sAng);
            double sz = Math.sin(sAng);
            int x1 = (int) Math.floor(bot.getX() + sx * 1.4);
            int z1 = (int) Math.floor(bot.getZ() + sz * 1.4);
            BlockPos step1 = new BlockPos(x1, (int) Math.floor(botY), z1);
            BlockPos step2 = BlockPos.containing(bot.getX() + sx * 2.6, botY, bot.getZ() + sz * 2.6);
            BlockPos step3 = BlockPos.containing(bot.getX() + sx * 3.8, botY, bot.getZ() + sz * 3.8);
            double surf1 = Pathfinder.findBestSurfaceInColumn(level, x1, z1, botY - 3.05, botY + Pathfinder.MAX_JUMP_HEIGHT, botY);
            if (Pathfinder.isHazard(level, step1) || Pathfinder.isHazard(level, step1.below()) || isNearCliffOrLava(level, step1)) {
                hardVetoRing[s] = true;
                dangerRing[s] += 2.5;
            } else if (Double.isNaN(surf1) && !Pathfinder.isWater(level, step1)) {
                dangerRing[s] += 1.0;
            }
            if (Pathfinder.isHazard(level, step2) || isNearCliffOrLava(level, step2)) {
                dangerRing[s] += 0.9;
            }
            if (Pathfinder.isHazard(level, step3)) {
                dangerRing[s] += 0.45;
            }
        }

        // 3. EncirclementIndex & Weakest Breakout Sector
        int highDangerSectors = 0;
        int nonAdjacentHigh = 0;
        double minDanger = Double.MAX_VALUE;
        int bestWeak = 0;
        for (int s = 0; s < SECTORS; s++) {
            if (dangerRing[s] < minDanger) {
                minDanger = dangerRing[s];
                bestWeak = s;
            }
            if (dangerRing[s] >= 0.85) {
                highDangerSectors++;
                if (dangerRing[(s + SECTORS - 1) % SECTORS] < 0.85) {
                    nonAdjacentHigh++;
                }
            }
        }
        weakestSector = bestWeak;
        encirclementIndex = Math.min(1.0, (nonAdjacentHigh >= 2 ? 0.65 : 0.0) + highDangerSectors * 0.08);

        // 4. PvP Pressure Burst vs PvE Swarm Saturation (smooth curves instead of sharp cliffs)
        double lowHpPressure = UtilityCurves.logistic(bot.getHealth(), 12.0, -0.55);
        if (hostilePlayerCount > 0 && (lowHpPressure > 0.45 || encirclementIndex > 0.48)) {
            pvpPressureTicks = Math.min(200, pvpPressureTicks + 2);
        } else {
            pvpPressureTicks = Math.max(0, pvpPressureTicks - 3);
        }
        double swarmFactor = (hostilePlayerCount == 0) ? UtilityCurves.linear(hostileMobCount, 3.0, 6.0) : 0.0;
        double effectiveRisk = baseRiskTolerance;
        if (isPvpDesperationBurst()) {
            effectiveRisk = 0.95;
        } else if (swarmFactor > 0.6) {
            effectiveRisk = Math.min(effectiveRisk, 0.25 + (1.0 - swarmFactor) * 0.4);
        }

        // Corner Sneak Feint when LOS just broke
        if (feintSneakTicks > 0) feintSneakTicks--;
        if (hostilePlayerCount > 0 && tbb.didJustBreakLos()
            && (stance == CombatStance.KITE_POKE || stance == CombatStance.DISENGAGE_COVER)) {
            feintSneakTicks = 22;
        }

        // 5. Strafe rhythm modulated by perceived ranged aim & opponent habits
        boolean perceivedRanged = primaryTarget != null && tbb.perceptionQueue.isPerceivedAimingRanged(primaryTarget.getUUID(), now);
        double oppRangedRate = targetBelief != null ? targetBelief.habits.rangedRate : 0.0;
        double oppShieldRate = targetBelief != null ? targetBelief.habits.shieldRate : 0.0;
        double oppStrafeLeft = targetBelief != null ? targetBelief.habits.strafeLeftBias : 0.5;
        if (--strafeFlipCooldown <= 0) {
            if (oppShieldRate > 0.35 && bot.getRandom().nextDouble() < 0.7) {
                // Flank opposite to frequent shielder's preferred strafe direction
                strafeDir = oppStrafeLeft >= 0.5 ? -1 : 1;
            } else {
                strafeDir = bot.getRandom().nextBoolean() ? 1 : -1;
            }
            boolean erratic = perceivedRanged || oppRangedRate > 0.4;
            strafeFlipCooldown = erratic ? (7 + bot.getRandom().nextInt(13)) : (18 + bot.getRandom().nextInt(26));
        }

        double coverWeight = preferCoverPeek ? 0.95 : 0.0;
        if (bb != null) {
            coverWeight = Math.max(coverWeight, bb.effectiveCoverBias() * 1.15);
            desiredDist = Math.max(1.6, desiredDist + bb.effectiveSpacingBias());
        }

        // 6. Write Interest[12]: macro A* lookahead + radial/strafe + LLM spatial anchor + cover peek
        if (macroLookaheadDir != null && macroLookaheadDir.horizontalDistanceSqr() > 0.01) {
            double lookAng = Math.atan2(macroLookaheadDir.z, macroLookaheadDir.x);
            for (int s = 0; s < SECTORS; s++) {
                double sAng = s * (Math.PI * 2.0 / SECTORS);
                interestRing[s] += Math.cos(sAng - lookAng) * 0.95;
            }
        }

        if (bb != null) {
            double aW = bb.effectiveAnchorWeight();
            if (aW > 0.05 && (Math.abs(bb.llmAnchorDx) > 0.1 || Math.abs(bb.llmAnchorDz) > 0.1)) {
                double anchorAng = Math.atan2(bb.llmAnchorDz, bb.llmAnchorDx);
                for (int s = 0; s < SECTORS; s++) {
                    double sAng = s * (Math.PI * 2.0 / SECTORS);
                    interestRing[s] += Math.cos(sAng - anchorAng) * aW;
                }
            }
        }

        if (primaryTarget != null) {
            double dx = primaryTarget.getX() - bot.getX();
            double dz = primaryTarget.getZ() - bot.getZ();
            double dist = Math.max(0.2, Math.hypot(dx, dz));
            double toEnemyAng = Math.atan2(dz, dx);
            double strafeAng = toEnemyAng + strafeDir * (Math.PI * 0.5);
            double flankBonus = oppShieldRate * 0.45;
            double strafeWeight = (feintSneakTicks > 0 ? 0.95 : 0.48) + flankBonus;

            for (int s = 0; s < SECTORS; s++) {
                double sAng = s * (Math.PI * 2.0 / SECTORS);
                if (swarmFactor > 0.65 || encirclementIndex >= 0.72 || stance == CombatStance.DISENGAGE_COVER) {
                    double weakAng = weakestSector * (Math.PI * 2.0 / SECTORS);
                    interestRing[s] += Math.max(0.0, Math.cos(sAng - weakAng)) * 1.4;
                } else {
                    double radialWant = Math.max(-1.0, Math.min(1.0, (dist - desiredDist) * 0.45));
                    interestRing[s] += Math.cos(sAng - toEnemyAng) * radialWant;
                    interestRing[s] += Math.cos(sAng - strafeAng) * strafeWeight;
                }
                if (coverWeight > 0.1 || stance == CombatStance.DISENGAGE_COVER || oppRangedRate > 0.45) {
                    double cBonus = Math.max(coverWeight, oppRangedRate * 0.75);
                    if (stance == CombatStance.DISENGAGE_COVER) cBonus = Math.max(cBonus, 0.9);
                    BlockPos probe = BlockPos.containing(bot.getX() + Math.cos(sAng) * 2.2, bot.getY(), bot.getZ() + Math.sin(sAng) * 2.2);
                    BlockHitResult clip = level.clip(new ClipContext(
                        Vec3.atBottomCenterOf(probe).add(0, 0.75, 0), primaryTarget.getEyePosition(),
                        ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                    ));
                    if (clip.getType() != HitResult.Type.MISS) {
                        interestRing[s] += cBonus;
                    }
                }
            }
        }

        // 7. Combine Interest with RiskTolerance Mask + Hard Safety Veto
        double dangerCutoff = 0.75 + effectiveRisk * 1.8;
        boolean in1v1Offense = (hostilePlayerCount + hostileMobCount <= 1) && stance != CombatStance.DISENGAGE_COVER;
        double sumX = 0.0, sumZ = 0.0;
        for (int s = 0; s < SECTORS; s++) {
            if (hardVetoRing[s]) continue;
            if (!in1v1Offense && dangerRing[s] > dangerCutoff) continue;
            double dangerPenalty = in1v1Offense ? (dangerRing[s] * 0.15) : (dangerRing[s] * (1.0 - effectiveRisk));
            double weight = Math.max(0.0, interestRing[s] - dangerPenalty);
            double sAng = s * (Math.PI * 2.0 / SECTORS);
            sumX += Math.cos(sAng) * weight;
            sumZ += Math.sin(sAng) * weight;
        }

        if (sumX * sumX + sumZ * sumZ < 0.01) {
            double weakAng = weakestSector * (Math.PI * 2.0 / SECTORS);
            return new Vec3(Math.cos(weakAng), 0.0, Math.sin(weakAng));
        }
        return new Vec3(sumX, 0.0, sumZ).normalize();
    }

    /** Unified TransitToll using TacticalBlackboard beliefs (no world peeks). */
    public static double computeTransitToll(
        AgentPlayer bot,
        LivingEntity candidate,
        TacticalBlackboard tbb,
        boolean hasRangedLos,
        double gambleTollDiscount
    ) {
        if (hasRangedLos) return 0.0;
        Vec3 start = bot.position();
        Vec3 toCand = candidate.position().subtract(start);
        double candDist = toCand.length();
        if (candDist < 3.5) return 0.0;
        Vec3 dir = toCand.scale(1.0 / candDist);

        double toll = 0.0;
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.isHostile() || b.uuid.equals(candidate.getUUID())) continue;
            Vec3 toFront = b.lastKnownPos.subtract(start);
            double proj = toFront.dot(dir);
            if (proj > 0.5 && proj < candDist - 1.0) {
                double perpDist = toFront.subtract(dir.scale(proj)).horizontalDistance();
                if (perpDist < 3.5) {
                    toll += b.powerRating() * (3.5 - perpDist) * 2.2;
                }
            }
        }
        return toll * Math.max(0.3, Math.min(1.0, gambleTollDiscount));
    }

    /** 2nd-order spring-damped aiming toward a world position. */
    public void smoothLookAt(AgentPlayer bot, Vec3 targetPos) {
        Vec3 eye = bot.getEyePosition();
        double dx = targetPos.x - eye.x;
        double dy = targetPos.y - eye.y;
        double dz = targetPos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float goalYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float goalPitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        smoothLookAtAngles(bot, goalYaw, goalPitch);
    }

    /**
     * 2nd-order spring-damped aiming toward target yaw/pitch angles.
     * Returns angular error in degrees so ballistic fire checks can wait until stabilized (< 1.5° for >= 2 ticks).
     */
    public float smoothLookAtAngles(AgentPlayer bot, float goalYaw, float goalPitch) {
        float yawErr = Mth.wrapDegrees(goalYaw - bot.getYRot());
        float pitchErr = Mth.clamp(goalPitch, -89.0f, 89.0f) - bot.getXRot();

        yawVel = yawVel * 0.35f + yawErr * 0.65f;
        pitchVel = pitchVel * 0.35f + pitchErr * 0.65f;

        float stepYaw = Mth.clamp(yawVel, -55.0f, 55.0f);
        float stepPitch = Mth.clamp(pitchVel, -40.0f, 40.0f);

        float nextYaw = bot.getYRot() + stepYaw;
        float nextPitch = Mth.clamp(bot.getXRot() + stepPitch, -89.0f, 89.0f);
        bot.setYRot(nextYaw);
        bot.setYHeadRot(nextYaw);
        bot.yBodyRot = nextYaw;
        bot.setXRot(nextPitch);

        float remErr = (float) Math.hypot(Mth.wrapDegrees(goalYaw - nextYaw), goalPitch - nextPitch);
        if (remErr <= 1.8f) {
            aimStableTicks++;
        } else {
            aimStableTicks = 0;
        }
        return remErr;
    }

    public OpponentIntent getCurrentIntent() {
        return currentIntent;
    }

    public CombatStance getCurrentStance() {
        return currentStance;
    }

    public static void manageOffhand(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        ItemStack offhand = bot.getOffhandItem();
        boolean criticalDanger = bot.getHealth() <= 8.0f
            || (bot.fallDistance > 4.0f && InventoryManager.findWaterBucketInHotbar(inv) < 0);

        if (criticalDanger) {
            if (!offhand.is(Items.TOTEM_OF_UNDYING)) {
                int totemSlot = findItemInMain(inv, Items.TOTEM_OF_UNDYING);
                if (totemSlot >= 0) {
                    swapWithOffhand(bot, inv, totemSlot);
                    return;
                }
            } else {
                return;
            }
        }

        boolean hasUsableShieldOffhand = offhand.getItem() instanceof ShieldItem
            && (offhand.getMaxDamage() - offhand.getDamageValue()) > 5;
        if (!hasUsableShieldOffhand && !offhand.is(Items.TOTEM_OF_UNDYING)) {
            int shieldSlot = findBestShieldSlot(inv);
            if (shieldSlot >= 0) {
                swapWithOffhand(bot, inv, shieldSlot);
            }
        } else if (!criticalDanger && offhand.is(Items.TOTEM_OF_UNDYING)) {
            if (bot.getHealth() >= 15.0f) {
                int shieldSlot = findBestShieldSlot(inv);
                if (shieldSlot >= 0) {
                    swapWithOffhand(bot, inv, shieldSlot);
                }
            }
        }
    }

    public void updateOpponentIntent(AgentPlayer bot, @Nullable LivingEntity target) {
        if (target == null || !target.isAlive()) {
            trackedOpponentUuid = null;
            currentIntent = OpponentIntent.NEUTRAL;
            return;
        }
        double dist = bot.distanceTo(target);
        if (!target.getUUID().equals(trackedOpponentUuid)) {
            trackedOpponentUuid = target.getUUID();
            prevTargetDist = dist;
            prevTargetY = target.getY();
            emaRadialVel = 0.0;
            emaVerticalGain = 0.0;
            rangedHoldTicks = 0;
            healUseTicks = 0;
        } else {
            double radial = prevTargetDist - dist;
            double dy = target.getY() - prevTargetY;
            emaRadialVel = emaRadialVel * 0.8 + radial * 0.2;
            emaVerticalGain = emaVerticalGain * 0.85 + Math.max(0.0, dy) * 0.15;
            prevTargetDist = dist;
            prevTargetY = target.getY();
        }

        ItemStack main = target.getMainHandItem();
        boolean holdingRanged = main.getItem() instanceof BowItem || main.getItem() instanceof CrossbowItem;
        if (holdingRanged) rangedHoldTicks = Math.min(60, rangedHoldTicks + 2);
        else rangedHoldTicks = Math.max(0, rangedHoldTicks - 1);

        boolean usingHeal = target.isUsingItem() && (target.getUseItem().has(DataComponents.FOOD)
            || target.getUseItem().is(Items.POTION));
        if (usingHeal) healUseTicks = Math.min(40, healUseTicks + 2);
        else healUseTicks = Math.max(0, healUseTicks - 1);

        if (healUseTicks >= 4 || (emaRadialVel < -0.10 && dist > 4.5)) {
            currentIntent = OpponentIntent.RETREATING_HEAL;
        } else if (emaVerticalGain > 0.12 || (target.getY() - bot.getY()) >= 2.3) {
            currentIntent = OpponentIntent.TERRAIN_EXPLOIT;
        } else if (rangedHoldTicks >= 10 && dist >= 4.5) {
            currentIntent = OpponentIntent.KITING_POKE;
        } else if (emaRadialVel > 0.08 && dist < 10.0) {
            currentIntent = OpponentIntent.AGGRESSIVE_RUSH;
        } else {
            currentIntent = OpponentIntent.NEUTRAL;
        }
    }

    /** Backwards-compatible overload. */
    public CombatStance evaluateStance(AgentPlayer bot, LivingEntity target, WeaponArsenal.WeaponMode mode, double reachDist) {
        return evaluateStance(bot, target, mode, reachDist, null, null);
    }

    /**
     * IAUS Normalized Response-Curve Stance Evaluation with:
     * - Symmetric HP estimation via TacticalBlackboard.EntityBelief (NEVER target.getHealth()).
     * - Continuous LLM tactical modulation (posture bias, aggression, riskTolerance).
     * - Inertia/Hysteresis (+0.12 bonus to current stance + MinLockTicks).
     * - Top-K (K=3) Softmax temperature sampling driven by riskTolerance (breaks deterministic predictability!).
     */
    public CombatStance evaluateStance(
        AgentPlayer bot,
        LivingEntity target,
        WeaponArsenal.WeaponMode mode,
        double reachDist,
        @Nullable TacticalBlackboard tbb,
        @Nullable AgentBlackboard bb
    ) {
        if (stanceLockTicks > 0) {
            stanceLockTicks--;
            return currentStance;
        }

        double selfHp = bot.getHealth();
        double selfHpRatio = UtilityCurves.clamp01(selfHp / Math.max(1.0, bot.getMaxHealth()));
        TacticalBlackboard.EntityBelief belief = tbb != null ? tbb.getBelief(target.getUUID()) : null;
        double estEnemyHpRatio = belief != null ? belief.estimatedHpRatio() : 0.7;
        double aggression = bb != null ? bb.effectiveAggression() : 0.5;
        double risk = bb != null ? bb.effectiveRiskTolerance() : 0.55;
        String posture = bb != null ? bb.effectivePosture() : "AUTO";

        boolean isRangedMode = mode != WeaponArsenal.WeaponMode.MELEE && mode != WeaponArsenal.WeaponMode.SHIELD_BREAK;
        double lowSelfHp = UtilityCurves.logistic(selfHp, 7.8, -0.75);
        double highSelfHp = UtilityCurves.logistic(selfHp, 12.5, 0.45);
        double lowEnemyHp = UtilityCurves.logistic(estEnemyHpRatio, 0.42, -5.5);
        double distClose = UtilityCurves.logistic(reachDist, 4.8, -0.65);
        double distFar = UtilityCurves.logistic(reachDist, 5.2, 0.65);
        double encirl = encirclementIndex;

        EnumMap<CombatStance, Double> scores = new EnumMap<>(CombatStance.class);
        scores.put(CombatStance.DISENGAGE_COVER,
            UtilityCurves.clamp01(lowSelfHp * 0.85 + encirl * 0.35 + (1.0 - risk) * 0.18 + (bb != null ? bb.effectiveCoverBias() * 0.25 : 0.0)));
        scores.put(CombatStance.PRESSURE,
            UtilityCurves.clamp01(0.28 + highSelfHp * lowEnemyHp * 0.55
                + (currentIntent == OpponentIntent.RETREATING_HEAL ? 0.42 : 0.0)
                + (aggression - 0.5) * 0.45 + distClose * 0.15 - lowSelfHp * 0.40));
        scores.put(CombatStance.KITE_POKE,
            UtilityCurves.clamp01(0.22 + (isRangedMode ? 0.52 : 0.0)
                + (currentIntent == OpponentIntent.KITING_POKE || currentIntent == OpponentIntent.TERRAIN_EXPLOIT ? distFar * 0.32 : 0.0)
                + (belief != null ? belief.habits.rangedRate * 0.20 : 0.0)
                - (mode == WeaponArsenal.WeaponMode.SHIELD_BREAK ? 0.25 : 0.0)));
        scores.put(CombatStance.DUEL_TRADE,
            UtilityCurves.clamp01(0.42 + (1.0 - Math.abs(selfHpRatio - 0.65)) * 0.25
                + (isRangedMode ? -0.18 : 0.18) - lowSelfHp * 0.35));

        // Connect LLM posture bias (+0.25 soft bias; safety disengage at critical HP still dominates!)
        switch (posture) {
            case "PRESS" -> scores.put(CombatStance.PRESSURE, scores.get(CombatStance.PRESSURE) + 0.25);
            case "KITE" -> scores.put(CombatStance.KITE_POKE, scores.get(CombatStance.KITE_POKE) + 0.25);
            case "BREAKOUT" -> scores.put(CombatStance.DISENGAGE_COVER, scores.get(CombatStance.DISENGAGE_COVER) + 0.28);
            case "FEINT" -> {
                scores.put(CombatStance.KITE_POKE, scores.get(CombatStance.KITE_POKE) + 0.18);
                scores.put(CombatStance.DUEL_TRADE, scores.get(CombatStance.DUEL_TRADE) + 0.15);
            }
            case "HOLD" -> scores.put(CombatStance.DUEL_TRADE, scores.get(CombatStance.DUEL_TRADE) + 0.25);
            default -> {}
        }

        // Inertia / hysteresis bonus for staying in current stance
        scores.put(currentStance, scores.get(currentStance) + 0.12);

        // Hard emergency override if critically low HP (safety veto over LLM posture)
        if (selfHp <= 5.5f && scores.get(CombatStance.DISENGAGE_COVER) >= 0.55) {
            if (currentStance != CombatStance.DISENGAGE_COVER) {
                currentStance = CombatStance.DISENGAGE_COVER;
                stanceLockTicks = 12;
            }
            return currentStance;
        }

        // Top-K (K=3) Softmax sampling with temperature linked to riskTolerance (0.06..0.22)
        CombatStance[] ordered = CombatStance.values().clone();
        Arrays.sort(ordered, (a, b) -> Double.compare(scores.get(b), scores.get(a)));
        int k = Math.min(3, ordered.length);
        double temperature = Math.max(0.06, Math.min(0.22, 0.07 + risk * 0.14));
        double maxS = scores.get(ordered[0]);
        double[] weights = new double[k];
        double sumW = 0.0;
        for (int i = 0; i < k; i++) {
            double w = Math.exp((scores.get(ordered[i]) - maxS) / temperature);
            weights[i] = w;
            sumW += w;
        }
        double roll = bot.getRandom().nextDouble() * sumW;
        CombatStance picked = ordered[0];
        double acc = 0.0;
        for (int i = 0; i < k; i++) {
            acc += weights[i];
            if (roll <= acc) {
                picked = ordered[i];
                break;
            }
        }
        if (picked != currentStance) {
            currentStance = picked;
            stanceLockTicks = 10; // MinLockTicks = 0.5s prevents flicker
        }
        return currentStance;
    }

    /**
     * Reactive Shield Logic driven strictly by PerceptionQueue delayed events (120-180ms frontal / 250-380ms blind).
     */
    public boolean updateReactiveShield(
        AgentPlayer bot,
        @Nullable LivingEntity target,
        @Nullable LivingEntity swellingCreeper,
        double reachDist,
        boolean mainHandDrawing,
        @Nullable TacticalBlackboard tbb
    ) {
        ItemStack offhand = bot.getOffhandItem();
        boolean hasShield = offhand.getItem() instanceof ShieldItem
            && !bot.getCooldowns().isOnCooldown(offhand)
            && (offhand.getMaxDamage() - offhand.getDamageValue()) > 5;

        if (!hasShield || mainHandDrawing) {
            stopBlocking(bot);
            return false;
        }

        // 1. Imminent Creeper/explosive blast -> immediate survival block
        if (swellingCreeper != null && bot.distanceTo(swellingCreeper) <= 5.8) {
            shieldHoldTicks = 12;
            startBlocking(bot);
            return true;
        }

        if (target == null) {
            if (shieldHoldTicks > 0) shieldHoldTicks--;
            if (shieldHoldTicks <= 0) stopBlocking(bot);
            return bot.isBlocking();
        }

        long now = System.currentTimeMillis();
        boolean enemyHoldingAxe = tbb != null
            ? (tbb.perceptionQueue.isPerceivedHoldingAxe(target.getUUID(), now) && reachDist <= 4.3)
            : (target.getMainHandItem().getItem() instanceof net.minecraft.world.item.AxeItem && reachDist <= 4.3);

        if (enemyHoldingAxe || currentIntent == OpponentIntent.RETREATING_HEAL) {
            shieldHoldTicks = 0;
            stopBlocking(bot);
            return false;
        }

        // 2. Perceived ranged aim (already passed through 120-380ms latency queue!)
        boolean perceivedAimRanged = tbb != null
            ? tbb.perceptionQueue.isPerceivedAimingRanged(target.getUUID(), now)
            : isEnemyAimingRanged(target);

        if (perceivedAimRanged && reachDist <= 22.0 && bot.hasLineOfSight(target)) {
            shieldHoldTicks = Math.max(shieldHoldTicks, 14);
            startBlocking(bot);
            return true;
        }

        // 3. Melee cooldown defensive shield trade (uses perceived swing event)
        boolean perceivedSwing = tbb != null
            ? tbb.perceptionQueue.didPerceiveSwingRecently(target.getUUID(), now, 450L)
            : target.swinging;
        if (reachDist <= 3.8 && bot.getHealth() < 13.0f && bot.getAttackStrengthScale(0.0f) < 0.65f
            && (currentIntent == OpponentIntent.AGGRESSIVE_RUSH || perceivedSwing)) {
            shieldHoldTicks = 5;
            startBlocking(bot);
            return true;
        }

        if (shieldHoldTicks > 0) {
            shieldHoldTicks--;
            startBlocking(bot);
            return true;
        }

        stopBlocking(bot);
        return false;
    }

    public boolean updateReactiveShield(
        AgentPlayer bot,
        @Nullable LivingEntity target,
        @Nullable LivingEntity swellingCreeper,
        double reachDist,
        boolean mainHandDrawing
    ) {
        return updateReactiveShield(bot, target, swellingCreeper, reachDist, mainHandDrawing, null);
    }

    public void stopBlocking(AgentPlayer bot) {
        if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.OFF_HAND) {
            bot.stopUsingItem();
        }
        shieldHoldTicks = 0;
    }

    private void startBlocking(AgentPlayer bot) {
        if (!bot.isUsingItem()) {
            bot.startUsingItem(InteractionHand.OFF_HAND);
        }
    }

    public static boolean isEnemyAimingRanged(@Nullable LivingEntity target) {
        if (target == null) return false;
        ItemStack enemyMain = target.getMainHandItem();
        if (enemyMain.getItem() instanceof BowItem && target.isUsingItem()) return true;
        if (enemyMain.getItem() instanceof CrossbowItem) {
            ChargedProjectiles cp = enemyMain.get(DataComponents.CHARGED_PROJECTILES);
            return cp != null && !cp.isEmpty();
        }
        return false;
    }

    public void maybeAntiAimJumpJuke(AgentPlayer bot, LivingEntity target, double reachDist, boolean safelyElevated) {
        if (safelyElevated || !bot.onGround() || bot.isBlocking() || reachDist < 4.5 || reachDist > 24.0) return;
        if (!isEnemyAimingRanged(target)) return;
        if (bot.getRandom().nextInt(16) == 0 && Pathfinder.isPassable(bot.serverLevel(), bot.blockPosition().above())) {
            bot.jumpFromGround();
            strafeDir = -strafeDir;
        }
    }

    /** EQS Tactical Position Scorer (now actively wired into combat positioning). */
    @Nullable
    public BlockPos pickTacticalMovePos(AgentPlayer bot, LivingEntity target, CombatStance stance, double desiredDist) {
        return pickTacticalMovePos(bot, target, stance, desiredDist, false, null);
    }

    @Nullable
    public BlockPos pickTacticalMovePos(AgentPlayer bot, LivingEntity target, CombatStance stance, double desiredDist, boolean preferCoverPeek) {
        return pickTacticalMovePos(bot, target, stance, desiredDist, preferCoverPeek, null);
    }

    @Nullable
    public BlockPos pickTacticalMovePos(AgentPlayer bot, LivingEntity target, CombatStance stance, double desiredDist, boolean preferCoverPeek, @Nullable AgentBlackboard bb) {
        boolean enemyAiming = isEnemyAimingRanged(target);
        if (eqsCooldown > 0 && cachedTacticalPos != null) {
            eqsCooldown--;
            return cachedTacticalPos;
        }
        eqsCooldown = enemyAiming ? 4 : 6;

        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        Vec3 enemyPos = target.position();
        Vec3 toBot = bot.position().subtract(enemyPos);
        if (toBot.horizontalDistanceSqr() < 0.01) toBot = new Vec3(1, 0, 0);
        Vec3 perp = new Vec3(-toBot.z, 0, toBot.x).normalize().scale(strafeDir);

        double anchorW = bb != null ? bb.effectiveAnchorWeight() : 0.0;
        Vec3 anchorTarget = (bb != null && anchorW > 0.05)
            ? bot.position().add(bb.llmAnchorDx, 0.0, bb.llmAnchorDz)
            : null;
        double effDesired = bb != null ? Math.max(1.6, desiredDist + bb.effectiveSpacingBias()) : desiredDist;
        double coverBoost = bb != null ? bb.effectiveCoverBias() * 22.0 : 0.0;

        BlockPos best = null;
        double bestScore = -Double.MAX_VALUE;

        int[][] offsets = {
            {2, 0}, {-2, 0}, {0, 2}, {0, -2},
            {2, 2}, {-2, 2}, {2, -2}, {-2, -2},
            {4, 0}, {-4, 0}, {0, 4}, {0, -4},
            {3, 3}, {-3, 3}, {3, -3}, {-3, -3}
        };

        for (int[] off : offsets) {
            for (int dy = 1; dy >= -1; dy--) {
                BlockPos cand = origin.offset(off[0], dy, off[1]);
                if (!Pathfinder.isStandable(level, cand, false) || Pathfinder.isHazard(level, cand) || Pathfinder.isHazard(level, cand.below())) {
                    continue;
                }
                Vec3 cPos = Vec3.atBottomCenterOf(cand);
                double dEnemy = cPos.distanceTo(enemyPos);
                double score = -Math.abs(dEnemy - effDesired) * 4.0;

                Vec3 stepVec = cPos.subtract(bot.position());
                if (stepVec.horizontalDistanceSqr() > 0.1) {
                    score += stepVec.normalize().dot(perp) * 8.0;
                }
                if (anchorTarget != null) {
                    score -= cPos.distanceTo(anchorTarget) * 2.5 * anchorW;
                }
                double heightDiff = cand.getY() - target.getY();
                if (heightDiff >= 0.8 && heightDiff <= 2.5) {
                    score += 15.0;
                }
                if (isNearCliffOrLava(level, cand)) {
                    score -= 40.0;
                }
                if (countAdjacentWalls(level, cand) >= 3) {
                    score -= 20.0;
                }
                if (stance == CombatStance.DISENGAGE_COVER || preferCoverPeek || coverBoost > 2.0) {
                    BlockHitResult clip = level.clip(new ClipContext(
                        cPos.add(0, 0.75, 0), target.getEyePosition(),
                        ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                    ));
                    if (clip.getType() != HitResult.Type.MISS) {
                        score += (stance == CombatStance.DISENGAGE_COVER ? 28.0 : 20.0) + coverBoost;
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = cand;
                }
                break;
            }
        }
        cachedTacticalPos = best;
        return best;
    }

    public static String buildEgocentricGrid(AgentPlayer bot, @Nullable Entity primaryEnemy) {
        final int r = 5;
        final int size = r * 2 + 1;
        ServerLevel level = bot.serverLevel();
        BlockPos c = bot.blockPosition();
        BlockPos enemyBp = (primaryEnemy != null && primaryEnemy.level() == level) ? primaryEnemy.blockPosition() : null;

        char[][] grid = new char[size][size];
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                grid[dz + r][dx + r] = classifyCell(level, c.getX() + dx, c.getY(), c.getZ() + dz);
            }
        }

        char[][] dilated = new char[size][size];
        for (int z = 0; z < size; z++) {
            System.arraycopy(grid[z], 0, dilated[z], 0, size);
        }
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) {
                if (grid[z][x] != '!') continue;
                for (int oz = -1; oz <= 1; oz++) {
                    for (int ox = -1; ox <= 1; ox++) {
                        if (ox == 0 && oz == 0) continue;
                        int nz = z + oz, nx = x + ox;
                        if (nz >= 0 && nz < size && nx >= 0 && nx < size) {
                            char cur = dilated[nz][nx];
                            if (cur == '.' || cur == '^' || cur == 'v') {
                                dilated[nz][nx] = 'x';
                            }
                        }
                    }
                }
            }
        }

        if (enemyBp != null) {
            int edx = enemyBp.getX() - c.getX();
            int edz = enemyBp.getZ() - c.getZ();
            if (Math.abs(edx) <= r && Math.abs(edz) <= r) {
                dilated[edz + r][edx + r] = 'E';
            }
        }
        dilated[r][r] = '@';

        String facing = switch (bot.getDirection()) {
            case NORTH -> "N";
            case SOUTH -> "S";
            case WEST -> "W";
            case EAST -> "E";
            default -> "N";
        };

        StringBuilder sb = new StringBuilder(380);
        sb.append("[SpatialGrid] center=(").append(c.getX()).append(',').append(c.getY()).append(',').append(c.getZ())
            .append(") facing=").append(facing).append(" north=UP r=").append(r).append('\n');
        sb.append("Legend: @=self E=enemy .=flat ^=step+1 v=drop1-3 V=cliff4+ #=wall ~=water !=lava x=lava_buf\n");
        sb.append("     -5        0        +5");
        for (int dz = -r; dz <= r; dz++) {
            sb.append('\n');
            if (dz < 0) sb.append(String.format("%2d |", dz));
            else if (dz == 0) sb.append(" 0 |");
            else sb.append(String.format("+%d |", dz));
            for (int dx = -r; dx <= r; dx++) {
                sb.append(' ').append(dilated[dz + r][dx + r]);
            }
        }
        return sb.toString();
    }

    private static char classifyCell(ServerLevel level, int x, int y0, int z) {
        BlockPos at = new BlockPos(x, y0, z);
        if (Pathfinder.isHazard(level, at.below()) || Pathfinder.isHazard(level, at) || Pathfinder.isHazard(level, at.above())) {
            return '!';
        }
        if (Pathfinder.isWater(level, at) || (Pathfinder.isWater(level, at.below()) && Pathfinder.isPassable(level, at))) {
            return '~';
        }
        double surf = Pathfinder.findBestSurfaceInColumn(level, x, z, y0 - 3.5, y0 + 2.5, y0);
        if (!Double.isNaN(surf)) {
            double dy = surf - y0;
            if (dy > Pathfinder.MAX_JUMP_HEIGHT) return '#';
            if (dy > Pathfinder.MAX_AUTO_STEP) return '^';
            if (dy >= -0.6) return '.';
            return 'v';
        }
        if (!Pathfinder.isPassable(level, at)) {
            return '#';
        }
        for (int drop = 1; drop <= 3; drop++) {
            BlockPos below = at.below(drop);
            if (Pathfinder.isHazard(level, below)) return '!';
            if (Pathfinder.isWater(level, below)) return '~';
        }
        return 'V';
    }

    private static boolean isNearCliffOrLava(ServerLevel level, BlockPos pos) {
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            BlockPos adj = pos.offset(d[0], 0, d[1]);
            if (Pathfinder.isHazard(level, adj) || Pathfinder.isHazard(level, adj.below())) return true;
            if (Pathfinder.isPassable(level, adj) && Pathfinder.isPassable(level, adj.below())
                && Pathfinder.isPassable(level, adj.below(2)) && Pathfinder.isPassable(level, adj.below(3))) {
                return true;
            }
        }
        return false;
    }

    private static int countAdjacentWalls(ServerLevel level, BlockPos pos) {
        int walls = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            BlockPos adj = pos.offset(d[0], 0, d[1]);
            if (!Pathfinder.isPassable(level, adj)) walls++;
        }
        return walls;
    }

    private static int findItemInMain(Inventory inv, net.minecraft.world.item.Item item) {
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).is(item)) return i;
        }
        return -1;
    }

    private static int findBestShieldSlot(Inventory inv) {
        int best = -1;
        int bestDur = 5;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.getItem() instanceof ShieldItem) {
                int rem = st.getMaxDamage() - st.getDamageValue();
                if (rem > bestDur) {
                    bestDur = rem;
                    best = i;
                }
            }
        }
        return best;
    }

    private static void swapWithOffhand(AgentPlayer bot, Inventory inv, int mainSlot) {
        ItemStack oldOff = bot.getOffhandItem().copy();
        ItemStack newOff = inv.getItem(mainSlot).copy();
        bot.setItemSlot(EquipmentSlot.OFFHAND, newOff);
        inv.setItem(mainSlot, oldOff);
    }
}
