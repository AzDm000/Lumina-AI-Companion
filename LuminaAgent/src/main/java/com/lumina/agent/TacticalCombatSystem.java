package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.UUID;

/**
 * Tactical Combat System (20Hz System 1, v2.0 — Humanized Cognition, Inertia & Mindgame):
 * 1. Zero 0-tick Entity Peeking: opponent intent & kinematics read strictly from TacticalBlackboard's
 *    perceptually delayed EntityBelief + PerceptionQueue!
 * 2. GazeController Integration: 2nd-order underdamped spring aiming with Fitts's Law drift modulated
 *    by continuous Composure/Adrenaline state (startled on sudden burst damage, steadier when landing combos).
 * 3. Phase-Timed Bow-Release Evasion & Shield Baiting: replaces random 1/16 bunny-hopping with timed
 *    pre-release lateral juke / shield-flash in the opponent's 16..22-tick full-draw window, and avoids
 *    100% deterministic instant shield-drop against brief axe-feints!
 * 4. Fog-of-War Egocentric Grid: unseen sectors behind walls render as '?' instead of X-raying sealed rooms.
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

    @Nullable private UUID trackedOpponentUuid = null;
    private double prevTargetDist = -1.0;
    private double prevTargetY = 0.0;
    private double emaRadialVel = 0.0;
    private double emaVerticalGain = 0.0;
    private int rangedHoldTicks = 0;
    private int healSuspectTicks = 0;
    private final EnumMap<OpponentIntent, Double> intentPosterior = createNeutralIntentDistribution();
    private OpponentIntent currentIntent = OpponentIntent.NEUTRAL;
    private CombatStance currentStance = CombatStance.DUEL_TRADE;
    private int stanceLockTicks = 0;

    // Continuous psychological composure in [0.25, 0.95] (modulates GazeController overshoot & reaction risk)
    private double composure = 0.82;
    private float lastBotHp = 20.0f;

    // Reactive shield, 5-tick vanilla warmup awareness, axe-feint resistance, knockback-stall breaker & strafe rhythm
    public static final int VANILLA_SHIELD_WARMUP_TICKS = 5;
    public static final int MELEE_SHIELD_HOLD_TICKS = VANILLA_SHIELD_WARMUP_TICKS + 6;   // 11t = 5t warmup + 6t active block
    public static final int RANGED_SHIELD_HOLD_TICKS = VANILLA_SHIELD_WARMUP_TICKS + 7;  // 12t = 5t warmup + 7t active block
    private int shieldHoldTicks = 0;
    private int consecutiveBlockTicks = 0;
    private long closeRangeBlockSuppressUntilMs = 0L;
    private int axeReactionDelayTicks = 0;
    @Nullable private UUID shieldStallTargetUuid = null;
    private double shieldStallBestDist = Double.POSITIVE_INFINITY;
    private int shieldStallTicks = 0;
    private long shieldStallSuppressUntilMs = 0L;
    private int strafeDir = 1;
    private int strafeFlipCooldown = 0;
    private int lastPhaseJukeTick = -100;

    @Nullable private BlockPos cachedTacticalPos = null;
    private int eqsCooldown = 0;

    public static final int SECTORS = 12;
    private final double[] dangerRing = new double[SECTORS];
    private final double[] interestRing = new double[SECTORS];
    private final boolean[] hardVetoRing = new boolean[SECTORS];
    // 5Hz (4-tick) cache for static terrain-hazard ring (invalidated on >0.85m displacement or water toggle)
    private long cachedTerrainTick = Long.MIN_VALUE;
    private Vec3 cachedTerrainPos = Vec3.ZERO;
    private boolean cachedTerrainAquatic = false;
    private final double[] cachedTerrainDanger = new double[SECTORS];
    private final boolean[] cachedTerrainHardVeto = new boolean[SECTORS];
    private double encirclementIndex = 0.0;
    private int weakestSector = 0;
    private int pvpPressureTicks = 0;
    private int feintSneakTicks = 0;
    private boolean emergencyDisengageLatched = false;
    private int pvpStalemateTicks = 0;
    @Nullable private UUID lastStalemateTargetUuid = null;

    static final double HP_DISENGAGE_ENTER = 5.5;
    static final double HP_DISENGAGE_RELEASE = 8.0;

    /** Pure Schmitt-trigger dual-threshold hysteresis: enters at <=5.5 HP, releases only once >=8.0 HP. */
    static boolean updateEmergencyDisengageLatch(boolean currentlyLatched, double selfHp) {
        if (currentlyLatched) {
            return selfHp < HP_DISENGAGE_RELEASE;
        }
        return selfHp <= HP_DISENGAGE_ENTER;
    }

    /** Computes local PvP stalemate fatigue in [0, 1] after >=240 ticks (12s) without meaningful hit exchange. */
    static double computePvpStalemateFatigue(int stalemateTicks) {
        if (stalemateTicks <= 240) return 0.0;
        return UtilityCurves.clamp01((stalemateTicks - 240) / 360.0);
    }

    public double getEncirclementIndex() {
        return encirclementIndex;
    }

    public int getWeakestSector() {
        return weakestSector;
    }

    public int getAimStableTicks(AgentPlayer bot) {
        return bot.getController().getGaze().getStableTicks();
    }

    public double getComposure() {
        return composure;
    }

    public void notifyLandedHit() {
        // Landing hits builds rhythm & confidence and resets local PvP stalemate fatigue!
        composure = Math.min(0.95, composure + 0.05);
        pvpStalemateTicks = 0;
        consecutiveBlockTicks = 0;
    }

    public void onMeleeSwingAttempted() {
        consecutiveBlockTicks = 0;
    }

    public void tickComposure(AgentPlayer bot) {
        float curHp = bot.getHealth();
        float deltaDmg = lastBotHp - curHp;
        lastBotHp = curHp;
        if (deltaDmg >= 1.5f) {
            pvpStalemateTicks = 0;
        }
        if (deltaDmg >= 3.5f) {
            // Startled by heavy burst hit -> temporary adrenaline tremor & sharper saccade overshoot
            composure = Math.max(0.25, composure - deltaDmg * 0.045);
        }
        double targetComp = 0.84 - encirclementIndex * 0.28 - (curHp < 8.0f ? 0.22 : 0.0);
        composure = composure * 0.96 + Mth.clamp(targetComp, 0.28, 0.94) * 0.04;
        bot.getController().getGaze().setComposure(composure);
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
        tickComposure(bot);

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
            double rEff = TacticalBlackboard.computeEffectiveThreatReachability(bot, b, now);
            double threatMag = Math.min(1.15, (b.powerRating() * (b.observedRanged ? 1.25 : 1.0)) / (2.0 + dist * 0.25)) * rEff;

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

        // 2. Project local terrain hazards via 5Hz cached ring (adjacent cliffs apply soft danger toll, NOT hard veto!)
        boolean aquaticEngagement = bot.isInWater() || (primaryTarget != null && primaryTarget.isInWater());
        refreshTerrainRingCache(bot, aquaticEngagement);
        for (int s = 0; s < SECTORS; s++) {
            dangerRing[s] += cachedTerrainDanger[s];
            if (cachedTerrainHardVeto[s]) {
                hardVetoRing[s] = true;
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

        double lowHpPressure = UtilityCurves.logistic(bot.getHealth(), 12.0, -0.55);
        if (hostilePlayerCount > 0 && (lowHpPressure > 0.45 || encirclementIndex > 0.48)) {
            pvpPressureTicks = Math.min(200, pvpPressureTicks + 2);
        } else {
            pvpPressureTicks = Math.max(0, pvpPressureTicks - 3);
        }
        double swarmFactor = (hostilePlayerCount == 0) ? UtilityCurves.linear(hostileMobCount, 3.0, 6.0) : 0.0;
        double effectiveRisk = baseRiskTolerance + (0.82 - composure) * 0.18;
        if (isPvpDesperationBurst()) {
            effectiveRisk = 0.95;
        } else if (swarmFactor > 0.6) {
            effectiveRisk = Math.min(effectiveRisk, 0.25 + (1.0 - swarmFactor) * 0.4);
        }

        if (feintSneakTicks > 0) feintSneakTicks--;
        if (hostilePlayerCount > 0 && tbb.didJustBreakLos()
            && (stance == CombatStance.KITE_POKE || stance == CombatStance.DISENGAGE_COVER)) {
            feintSneakTicks = 22;
        }

        // 5. Phase-Aware Strafe Rhythm (counters opponent strafe habit & bow-release window!)
        boolean perceivedRanged = primaryTarget != null && tbb.perceptionQueue.isPerceivedAimingRanged(primaryTarget.getUUID(), now);
        double oppRangedRate = targetBelief != null ? targetBelief.habits.rangedRate : 0.0;
        double oppShieldRate = targetBelief != null ? targetBelief.habits.shieldRate : 0.0;
        double oppStrafeLeft = targetBelief != null ? targetBelief.habits.strafeLeftBias : 0.5;
        if (--strafeFlipCooldown <= 0) {
            if (oppShieldRate > 0.35) {
                strafeDir = oppStrafeLeft >= 0.5 ? -1 : 1;
            } else {
                strafeDir = -strafeDir;
            }
            boolean erratic = perceivedRanged || oppRangedRate > 0.4;
            strafeFlipCooldown = erratic ? 14 : 28;
        }

        double coverWeight = preferCoverPeek ? 0.95 : 0.0;
        if (bb != null) {
            coverWeight = Math.max(coverWeight, bb.effectiveCoverBias() * 1.15);
            desiredDist = Math.max(1.6, desiredDist + bb.effectiveSpacingBias());
        }

        if (macroLookaheadDir != null && macroLookaheadDir.horizontalDistanceSqr() > 0.01) {
            double lookAng = Math.atan2(macroLookaheadDir.z, macroLookaheadDir.x);
            for (int s = 0; s < SECTORS; s++) {
                double sAng = s * (Math.PI * 2.0 / SECTORS);
                interestRing[s] += Math.cos(sAng - lookAng) * 0.95;
            }
        }

        if (bb != null && bb.llmAnchorWorldPos != null) {
            double aW = bb.effectiveAnchorWeight();
            double adx = bb.llmAnchorWorldPos.x - bot.getX();
            double adz = bb.llmAnchorWorldPos.z - bot.getZ();
            double aDist = Math.hypot(adx, adz);
            if (aW > 0.05 && aDist > 0.6) {
                double reachFade = Math.min(1.0, Math.max(0.0, (aDist - 0.6) / 1.4));
                double anchorAng = Math.atan2(adz, adx);
                for (int s = 0; s < SECTORS; s++) {
                    double sAng = s * (Math.PI * 2.0 / SECTORS);
                    interestRing[s] += Math.cos(sAng - anchorAng) * aW * reachFade;
                }
            }
        }

        if (primaryTarget != null) {
            Vec3 enemyPos = targetBelief != null ? targetBelief.predictedPos(now) : primaryTarget.position();
            double dx = enemyPos.x - bot.getX();
            double dy = enemyPos.y - bot.getY();
            double dz = enemyPos.z - bot.getZ();
            double dist2d = Math.max(0.2, Math.hypot(dx, dz));
            double dist3d = Math.max(dist2d, Math.sqrt(dx * dx + dy * dy + dz * dz));
            // For offensive melee stances, drive radial advance by 3D distance so vertical drop never triggers shore backpedaling!
            double radialDist = (stance == CombatStance.PRESSURE || stance == CombatStance.DUEL_TRADE) ? dist3d : dist2d;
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
                    double radialWant = Math.max(-1.0, Math.min(1.0, (radialDist - desiredDist) * 0.45));
                    interestRing[s] += Math.cos(sAng - toEnemyAng) * radialWant;
                    interestRing[s] += Math.cos(sAng - strafeAng) * strafeWeight;
                }
                if (coverWeight > 0.1 || stance == CombatStance.DISENGAGE_COVER || oppRangedRate > 0.45) {
                    double cBonus = Math.max(coverWeight, oppRangedRate * 0.75);
                    if (stance == CombatStance.DISENGAGE_COVER) cBonus = Math.max(cBonus, 0.9);
                    BlockPos probe = BlockPos.containing(bot.getX() + Math.cos(sAng) * 2.2, bot.getY(), bot.getZ() + Math.sin(sAng) * 2.2);
                    BlockHitResult clip = level.clip(new ClipContext(
                        Vec3.atBottomCenterOf(probe).add(0, 0.75, 0), enemyPos.add(0, 1.2, 0),
                        ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                    ));
                    if (clip.getType() != HitResult.Type.MISS) {
                        interestRing[s] += cBonus;
                    }
                }
            }
        }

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

    /** Routes combat look tracking through unified 2nd-order underdamped GazeController with Fitts's Law drift! */
    public void smoothLookAt(AgentPlayer bot, Vec3 targetPos) {
        bot.getController().getGaze().trackPoint(bot, targetPos, 1.05f, true);
    }

    public float smoothLookAtAngles(AgentPlayer bot, float goalYaw, float goalPitch, float dist) {
        return bot.getController().getGaze().trackAngles(bot, goalYaw, goalPitch, 1.08f, true, dist);
    }

    public float smoothLookAtAngles(AgentPlayer bot, float goalYaw, float goalPitch) {
        return smoothLookAtAngles(bot, goalYaw, goalPitch, 8.0f);
    }

    private static EnumMap<OpponentIntent, Double> createNeutralIntentDistribution() {
        EnumMap<OpponentIntent, Double> m = new EnumMap<>(OpponentIntent.class);
        for (OpponentIntent oi : OpponentIntent.values()) m.put(oi, oi == OpponentIntent.NEUTRAL ? 1.0 : 0.0);
        return m;
    }

    /**
     * Pure continuous Logit -> Softmax opponent intent likelihood distribution (no hard if-else waterfall!).
     * Allows overlapping signals (e.g., retreating while taking high ground) to coexist smoothly.
     */
    public static EnumMap<OpponentIntent, Double> computeIntentSoftmax(
        int healSuspectTicks,
        double emaRadialVel,
        double dist,
        double emaVerticalGain,
        double targetMinusBotY,
        int rangedHoldTicks
    ) {
        double zHeal = 2.8 * UtilityCurves.logistic(healSuspectTicks, 10.0, 0.34)
            + 2.2 * UtilityCurves.logistic(-emaRadialVel, 0.09, 24.0) * UtilityCurves.logistic(dist, 4.5, 0.70)
            - 0.35;
        double zTerrain = 2.6 * UtilityCurves.logistic(emaVerticalGain, 0.10, 22.0)
            + 2.4 * UtilityCurves.logistic(targetMinusBotY, 2.1, 1.45)
            - 0.35;
        double zKite = 2.8 * UtilityCurves.logistic(rangedHoldTicks, 9.0, 0.30) * UtilityCurves.logistic(dist, 4.0, 0.70)
            - 0.25;
        double zRush = 2.8 * UtilityCurves.logistic(emaRadialVel, 0.07, 28.0) * UtilityCurves.logistic(dist, 10.5, -0.45)
            - 0.25;
        double zNeutral = 0.85;

        double temp = 0.65;
        double[] logits = { zNeutral / temp, zRush / temp, zHeal / temp, zKite / temp, zTerrain / temp };
        double maxL = Double.NEGATIVE_INFINITY;
        for (double l : logits) if (l > maxL) maxL = l;

        double sum = 0.0;
        double[] exps = new double[logits.length];
        for (int i = 0; i < logits.length; i++) {
            exps[i] = Math.exp(logits[i] - maxL);
            sum += exps[i];
        }
        EnumMap<OpponentIntent, Double> probs = new EnumMap<>(OpponentIntent.class);
        OpponentIntent[] vals = OpponentIntent.values();
        for (int i = 0; i < vals.length; i++) {
            probs.put(vals[i], exps[i] / Math.max(1e-9, sum));
        }
        return probs;
    }

    public double getIntentProbability(OpponentIntent intent) {
        return intentPosterior.getOrDefault(intent, 0.0);
    }

    public OpponentIntent getCurrentIntent() {
        return currentIntent;
    }

    public CombatStance getCurrentStance() {
        return currentStance;
    }

    /**
     * Opponent Intent Classifier driven strictly by perceptually delayed EntityBelief + PerceptionQueue!
     * Eliminates 0-tick item/eating command reading.
     */
    public void updateOpponentIntent(AgentPlayer bot, @Nullable LivingEntity target, TacticalBlackboard tbb) {
        if (target == null || !target.isAlive()) {
            trackedOpponentUuid = null;
            resetIntentPosterior();
            return;
        }
        TacticalBlackboard.EntityBelief belief = tbb.getBelief(target.getUUID());
        if (belief == null || !belief.visibleNow) {
            return; // Keep last believed intent when enemy ducks out of sight!
        }

        long now = System.currentTimeMillis();
        Vec3 perceivedPos = belief.laggedPos;
        double dist = bot.position().distanceTo(perceivedPos);

        if (!target.getUUID().equals(trackedOpponentUuid)) {
            trackedOpponentUuid = target.getUUID();
            prevTargetDist = dist;
            prevTargetY = perceivedPos.y;
            emaRadialVel = 0.0;
            emaVerticalGain = 0.0;
            rangedHoldTicks = 0;
            healSuspectTicks = 0;
            resetIntentPosterior();
        } else {
            double radial = prevTargetDist - dist;
            double dy = perceivedPos.y - prevTargetY;
            emaRadialVel = emaRadialVel * 0.8 + radial * 0.2;
            emaVerticalGain = emaVerticalGain * 0.85 + Math.max(0.0, dy) * 0.15;
            prevTargetDist = dist;
            prevTargetY = perceivedPos.y;
        }

        boolean perceivedRanged = belief.observedRanged || tbb.perceptionQueue.isPerceivedAimingRanged(target.getUUID(), now);
        if (perceivedRanged) rangedHoldTicks = Math.min(60, rangedHoldTicks + 2);
        else rangedHoldTicks = Math.max(0, rangedHoldTicks - 1);

        // Require ~12 ticks (600ms, after first audible chew/drink frames) before classifying as healing!
        String held = belief.observedHeldItem;
        boolean looksLikeConsumable = held.contains("apple") || held.contains("beef") || held.contains("pork")
            || held.contains("bread") || held.contains("carrot") || held.contains("potion") || held.contains("stew");
        if (looksLikeConsumable && emaRadialVel <= 0.02) {
            healSuspectTicks = Math.min(40, healSuspectTicks + 1);
        } else {
            healSuspectTicks = Math.max(0, healSuspectTicks - 2);
        }

        // Continuous Softmax posterior + EMA smoothing (eliminates brittle if-else cascade & boundary ping-pong)
        EnumMap<OpponentIntent, Double> obs = computeIntentSoftmax(
            healSuspectTicks, emaRadialVel, dist, emaVerticalGain, perceivedPos.y - bot.getY(), rangedHoldTicks
        );
        double alpha = 0.25;
        double norm = 0.0;
        for (OpponentIntent oi : OpponentIntent.values()) {
            double blended = (1.0 - alpha) * intentPosterior.getOrDefault(oi, 0.0) + alpha * obs.getOrDefault(oi, 0.0);
            intentPosterior.put(oi, blended);
            norm += blended;
        }
        if (norm > 1e-9) {
            for (OpponentIntent oi : OpponentIntent.values()) {
                intentPosterior.put(oi, intentPosterior.get(oi) / norm);
            }
        }
        // MAP label with mild probability hysteresis (+0.08) for stable S2 snapshot reporting
        OpponentIntent best = currentIntent;
        double curP = intentPosterior.getOrDefault(currentIntent, 0.0);
        double bestP = curP;
        for (OpponentIntent oi : OpponentIntent.values()) {
            double p = intentPosterior.getOrDefault(oi, 0.0);
            if (p > bestP && (oi == currentIntent || p >= curP + 0.08)) {
                bestP = p;
                best = oi;
            }
        }
        currentIntent = best;
    }

    private void resetIntentPosterior() {
        for (OpponentIntent oi : OpponentIntent.values()) {
            intentPosterior.put(oi, oi == OpponentIntent.NEUTRAL ? 1.0 : 0.0);
        }
        currentIntent = OpponentIntent.NEUTRAL;
    }

    public CombatStance evaluateStance(
        AgentPlayer bot,
        LivingEntity target,
        WeaponArsenal.WeaponMode mode,
        double reachDist,
        @Nullable TacticalBlackboard tbb,
        @Nullable AgentBlackboard bb
    ) {
        double selfHp = bot.getHealth();
        emergencyDisengageLatched = updateEmergencyDisengageLatch(emergencyDisengageLatched, selfHp);

        if (target instanceof net.minecraft.server.level.ServerPlayer) {
            if (lastStalemateTargetUuid == null || !lastStalemateTargetUuid.equals(target.getUUID())) {
                lastStalemateTargetUuid = target.getUUID();
                pvpStalemateTicks = 0;
            } else {
                pvpStalemateTicks = Math.min(1200, pvpStalemateTicks + 1);
            }
        } else {
            pvpStalemateTicks = 0;
            lastStalemateTargetUuid = null;
        }

        if (emergencyDisengageLatched) {
            currentStance = CombatStance.DISENGAGE_COVER;
            stanceLockTicks = Math.max(stanceLockTicks, 8);
            return currentStance;
        }

        if (stanceLockTicks > 0) {
            stanceLockTicks--;
            return currentStance;
        }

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
        double stalemateFatigue = computePvpStalemateFatigue(pvpStalemateTicks);

        double pHeal = getIntentProbability(OpponentIntent.RETREATING_HEAL);
        double pKiteOrTerrain = getIntentProbability(OpponentIntent.KITING_POKE)
            + getIntentProbability(OpponentIntent.TERRAIN_EXPLOIT);

        EnumMap<CombatStance, Double> scores = new EnumMap<>(CombatStance.class);
        scores.put(CombatStance.DISENGAGE_COVER,
            UtilityCurves.clamp01(lowSelfHp * 0.85 + encirl * 0.35 + (1.0 - risk) * 0.18
                + (bb != null ? bb.effectiveCoverBias() * 0.25 : 0.0)
                + lowSelfHp * stalemateFatigue * 0.35));
        scores.put(CombatStance.PRESSURE,
            UtilityCurves.clamp01(0.28 + highSelfHp * lowEnemyHp * 0.55
                + pHeal * 0.45
                + (aggression - 0.5) * 0.45 + distClose * 0.15 - lowSelfHp * 0.40 + (composure - 0.75) * 0.25
                + highSelfHp * stalemateFatigue * 0.40));
        scores.put(CombatStance.KITE_POKE,
            UtilityCurves.clamp01(0.22 + (isRangedMode ? 0.52 : 0.0)
                + distFar * 0.35 * pKiteOrTerrain
                + (belief != null ? belief.habits.rangedRate * 0.20 : 0.0)
                - (mode == WeaponArsenal.WeaponMode.SHIELD_BREAK ? 0.25 : 0.0)
                - stalemateFatigue * 0.35));
        scores.put(CombatStance.DUEL_TRADE,
            UtilityCurves.clamp01(0.42 + (1.0 - Math.abs(selfHpRatio - 0.65)) * 0.25
                + (isRangedMode ? -0.18 : 0.18) - lowSelfHp * 0.35));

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

        scores.put(currentStance, scores.get(currentStance) + 0.14);

        // Mild temperature linked to composure (calm = decisive, rattled = slightly more volatile)
        CombatStance[] ordered = CombatStance.values().clone();
        Arrays.sort(ordered, (a, b) -> Double.compare(scores.get(b), scores.get(a)));
        double temperature = Math.max(0.05, Math.min(0.16, 0.06 + (1.0 - composure) * 0.12));
        double maxS = scores.get(ordered[0]);
        double w0 = 1.0;
        double w1 = Math.exp((scores.get(ordered[1]) - maxS) / temperature);
        CombatStance picked = (bot.getRandom().nextDouble() * (w0 + w1) <= w0) ? ordered[0] : ordered[1];
        if (picked != currentStance) {
            currentStance = picked;
            stanceLockTicks = 14;
        }
        return currentStance;
    }

    private enum ShieldIntent {
        NONE,
        NONE_RESET,
        CREEPER,
        RANGED_WINDOW,
        MELEE,
        HOLD_TARGET,
        HOLD_NULL
    }

    /**
     * Pure ranged shield-flash timing rule accounting for vanilla's 5-tick shield warmup:
     * - Preloaded Crossbow -> immediate block (can fire on any tick).
     * - Bow / Trident -> raise at drawTicks >= 7 so 5-tick warmup finishes right before release (12..20t),
     *   leaving the inter-volley cooldown free for full-speed sprint advance!
     * - Knockback standing-wave suppression -> temporarily drops non-lethal shield so the agent breaks out
     *   of Trident/Bow knockback loops instead of burning shield durability at zero net progress.
     */
    static boolean shouldFlashRangedShield(
        boolean preloadedCrossbow, int drawTicks, boolean suppressForStallBreak, boolean lethalRisk
    ) {
        if (suppressForStallBreak && !lethalRisk) return false;
        return preloadedCrossbow || drawTicks >= 7;
    }

    /**
     * Phase-aware & Mindgame Shield Logic:
     * - Pure query ({@code mutateState = false}) vs authoritative tick update ({@code mutateState = true})
     *   prevents double-incrementing {@code axeReactionDelayTicks} when called from both wouldRaiseShield and updateReactiveShield!
     * - Explicitly models vanilla's 5-tick shield warmup and breaks knockback-stall loops against Trident Drowned / Punch bows.
     */
    private ShieldIntent decideReactiveShield(
        AgentPlayer bot,
        @Nullable LivingEntity target,
        @Nullable LivingEntity swellingCreeper,
        double reachDist,
        boolean mainHandDrawing,
        @Nullable TacticalBlackboard tbb,
        boolean mutateState
    ) {
        ItemStack offhand = bot.getOffhandItem();
        boolean hasShield = offhand.getItem() instanceof ShieldItem
            && !bot.getCooldowns().isOnCooldown(offhand)
            && (offhand.getMaxDamage() - offhand.getDamageValue()) > 5;

        if (!hasShield || mainHandDrawing) return ShieldIntent.NONE;
        if (swellingCreeper != null) {
            TacticalBlackboard.EntityBelief cb = tbb != null ? tbb.getBelief(swellingCreeper.getUUID()) : null;
            double creeperDist = cb != null ? bot.position().distanceTo(cb.laggedPos) : bot.distanceTo(swellingCreeper);
            if (creeperDist <= 5.8) return ShieldIntent.CREEPER;
        }

        if (target == null) {
            return shieldHoldTicks > 0 ? ShieldIntent.HOLD_NULL : ShieldIntent.NONE;
        }

        long now = System.currentTimeMillis();
        TacticalBlackboard.EntityBelief belief = tbb != null ? tbb.getBelief(target.getUUID()) : null;
        boolean perceivedAxe = tbb != null && tbb.perceptionQueue.isPerceivedHoldingAxe(target.getUUID(), now) && reachDist <= 4.3;
        int effectiveAxeDelay = perceivedAxe ? (axeReactionDelayTicks + 1) : 0;
        if (mutateState) {
            axeReactionDelayTicks = effectiveAxeDelay;
        }

        // Knockback standing-wave detector + close-range shield duty-cycle tracker
        if (mutateState) {
            if (shieldStallTargetUuid == null || !shieldStallTargetUuid.equals(target.getUUID())) {
                shieldStallTargetUuid = target.getUUID();
                shieldStallBestDist = reachDist;
                shieldStallTicks = 0;
                consecutiveBlockTicks = 0;
            } else if (reachDist <= 3.15) {
                shieldStallBestDist = reachDist;
                shieldStallTicks = 0;
            } else if (bot.isBlocking() || shieldHoldTicks > 0) {
                if (reachDist < shieldStallBestDist - 0.6) {
                    shieldStallBestDist = reachDist;
                    shieldStallTicks = 0;
                } else if (++shieldStallTicks >= 28) {
                    shieldStallSuppressUntilMs = now + 1_300L; // 26 ticks of unobstructed sprint-advance breakout!
                    shieldStallTicks = 0;
                    shieldStallBestDist = reachDist;
                }
            } else {
                shieldStallTicks = Math.max(0, shieldStallTicks - 1);
                if (reachDist < shieldStallBestDist) shieldStallBestDist = reachDist;
            }
            if (bot.isBlocking()) {
                consecutiveBlockTicks = Math.min(40, consecutiveBlockTicks + 1);
            } else {
                consecutiveBlockTicks = Math.max(0, consecutiveBlockTicks - 2);
            }
        }
        boolean suppressForStallBreak = now < shieldStallSuppressUntilMs;

        double pHeal = getIntentProbability(OpponentIntent.RETREATING_HEAL);
        double pRush = getIntentProbability(OpponentIntent.AGGRESSIVE_RUSH);

        // Human commitment delay: takes ~4 ticks (200ms) after perceiving axe to consciously drop shield (can be baited!)
        if (effectiveAxeDelay >= 4 || pHeal >= 0.72) {
            return ShieldIntent.NONE_RESET;
        }

        boolean hasAtkLine = belief != null && belief.visibleNow && CombatBehavior.hasPhysicalAttackLine(bot, target);
        double rEff = TacticalBlackboard.computeEffectiveThreatReachability(bot, target, belief, hasAtkLine);

        boolean perceivedAimRanged = tbb != null
            ? tbb.perceptionQueue.isPerceivedAimingRanged(target.getUUID(), now)
            : isEnemyAimingRanged(target);
        if (perceivedAimRanged && reachDist <= 24.0 && hasAtkLine && rEff >= 0.30 && belief != null && belief.visibleNow) {
            int drawPhase = belief.habits.estimatedBowDrawTicks;
            boolean preloadedXbow = belief.habits.observedPreloadedCrossbow;
            double estNetShot = CombatSurvivalMath.netDamageToEntity(bot, belief.isPlayer ? 9.0 : 6.0);
            boolean lethalRisk = estNetShot >= (bot.getHealth() + bot.getAbsorptionAmount()) * 0.45;
            if (shouldFlashRangedShield(preloadedXbow, drawPhase, suppressForStallBreak, lethalRisk)) {
                return ShieldIntent.RANGED_WINDOW;
            }
        }

        // Continuous EHP + Kinematic-Intercept + Duty-Cycle melee shield evaluation:
        // Eliminates inflated Zombie damage floor & low-HP permanent shield lock!
        boolean perceivedSwing = tbb != null && tbb.perceptionQueue.didPerceiveSwingRecently(target.getUUID(), now, 450L);
        double rawHalfSecDmg = (target instanceof net.minecraft.server.level.ServerPlayer)
            ? (belief != null ? 6.0 + belief.gearScore * 2.2 : 8.0)
            : (belief != null ? belief.profile.burstThreat() * 11.25 : 3.5);
        double netHalfSecDmg = CombatSurvivalMath.netDamageToEntity(bot, rawHalfSecDmg);
        double effPool = bot.getHealth() + bot.getAbsorptionAmount();
        double rhoHit = netHalfSecDmg / Math.max(0.5, effPool);

        if (mutateState && consecutiveBlockTicks >= 16 && reachDist <= 3.35 && rhoHit < 0.85) {
            closeRangeBlockSuppressUntilMs = now + 600L; // 12-tick active counter-swing window
            consecutiveBlockTicks = 0;
        }
        boolean closeRangeSuppress = now < closeRangeBlockSuppressUntilMs && rhoHit < 0.85;
        if (closeRangeSuppress) {
            return ShieldIntent.NONE_RESET;
        }

        double enemyReach = belief != null ? belief.profile.effectiveReach() : 2.5;
        double enemyMaxSpeedBps = belief != null ? Math.max(2.2, belief.profile.speed() * 20.0) : 4.6;
        double targetRadVel = belief != null ? belief.targetRadialVelEma : 0.0;
        double absDy = Math.abs(target.getY() - bot.getY());
        double pIntercept = CombatSurvivalMath.computeKinematicMeleeInterceptProb(
            reachDist, enemyReach, absDy, targetRadVel, enemyMaxSpeedBps, pRush, hasAtkLine
        );
        float charge = bot.getAttackStrengthScale(0.0f);
        double shieldMargin = CombatSurvivalMath.computeMeleeShieldMargin(
            netHalfSecDmg,
            effPool,
            charge,
            pIntercept,
            pRush,
            pHeal,
            perceivedSwing,
            consecutiveBlockTicks
        );
        // Attack-ready early release: when weapon is charged in melee range and next hit is non-lethal, drop hold ticks to swing!
        if (charge >= 0.92f && reachDist <= 3.10 && shieldMargin <= 0.0 && rhoHit < 0.85) {
            return ShieldIntent.NONE_RESET;
        }
        if (shieldMargin > 0.0 && (!suppressForStallBreak || rhoHit >= 0.40)) {
            return ShieldIntent.MELEE;
        }

        if (suppressForStallBreak && shieldHoldTicks > 0 && reachDist > 3.4) {
            return ShieldIntent.NONE_RESET;
        }
        return shieldHoldTicks > 0 ? ShieldIntent.HOLD_TARGET : ShieldIntent.NONE;
    }

    public boolean wouldRaiseShield(
        AgentPlayer bot,
        @Nullable LivingEntity target,
        @Nullable LivingEntity swellingCreeper,
        double reachDist,
        boolean mainHandDrawing,
        @Nullable TacticalBlackboard tbb
    ) {
        ShieldIntent intent = decideReactiveShield(bot, target, swellingCreeper, reachDist, mainHandDrawing, tbb, false);
        return intent != ShieldIntent.NONE && intent != ShieldIntent.NONE_RESET;
    }

    public boolean updateReactiveShield(
        AgentPlayer bot,
        @Nullable LivingEntity target,
        @Nullable LivingEntity swellingCreeper,
        double reachDist,
        boolean mainHandDrawing,
        @Nullable TacticalBlackboard tbb
    ) {
        switch (decideReactiveShield(bot, target, swellingCreeper, reachDist, mainHandDrawing, tbb, true)) {
            case CREEPER -> {
                shieldHoldTicks = Math.max(shieldHoldTicks, 14);
                startBlocking(bot);
                return true;
            }
            case RANGED_WINDOW -> {
                shieldHoldTicks = Math.max(shieldHoldTicks, RANGED_SHIELD_HOLD_TICKS);
                startBlocking(bot);
                return true;
            }
            case MELEE -> {
                shieldHoldTicks = Math.max(shieldHoldTicks, MELEE_SHIELD_HOLD_TICKS);
                startBlocking(bot);
                return true;
            }
            case HOLD_TARGET -> {
                shieldHoldTicks--;
                startBlocking(bot);
                return true;
            }
            case HOLD_NULL -> {
                if (shieldHoldTicks > 0) shieldHoldTicks--;
                if (shieldHoldTicks <= 0) stopBlocking(bot);
                return bot.isBlocking();
            }
            case NONE_RESET -> {
                shieldHoldTicks = 0;
                stopBlocking(bot);
                return false;
            }
            default -> {
                stopBlocking(bot);
                return false;
            }
        }
    }

    public void stopBlocking(AgentPlayer bot) {
        if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.OFF_HAND) {
            bot.stopUsingItem();
        }
        shieldHoldTicks = 0;
    }

    private void startBlocking(AgentPlayer bot) {
        if (bot.isUsingItem() && bot.getUsedItemHand() == InteractionHand.MAIN_HAND) {
            bot.stopUsingItem();
        }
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

    /**
     * Phase-Timed Bow-Release Lateral Juke (replaces stateless 1/16 random bunny-hopping!):
     * Reads opponent's estimated bow draw phase (16..22 ticks full-draw window) and executes a sudden
     * direction reversal + brief crouch/strafe juke right before release, without exposing predictable jump arcs!
     */
    public void maybePhaseTimedBowJuke(AgentPlayer bot, LivingEntity target, double reachDist, boolean safelyElevated) {
        if (safelyElevated || !bot.onGround() || bot.isBlocking() || reachDist < 4.5 || reachDist > 26.0) return;
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        TacticalBlackboard.EntityBelief b = tbb.getBelief(target.getUUID());
        if (b == null || !b.visibleNow) return;

        int draw = b.habits.estimatedBowDrawTicks;
        if (draw >= 16 && draw <= 22 && bot.tickCount - lastPhaseJukeTick >= 14) {
            lastPhaseJukeTick = bot.tickCount;
            strafeDir = -strafeDir;
            strafeFlipCooldown = 12;
            feintSneakTicks = 4; // Sharp brake + reverse sidestep throws off linear lead!
        }
    }

    @Nullable
    public BlockPos pickTacticalMovePos(
        AgentPlayer bot, LivingEntity target, CombatStance stance,
        double desiredDist, boolean preferCoverPeek, @Nullable AgentBlackboard bb
    ) {
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        boolean enemyAiming = tbb.perceptionQueue.isPerceivedAimingRanged(target.getUUID(), System.currentTimeMillis());
        if (eqsCooldown > 0 && cachedTacticalPos != null) {
            eqsCooldown--;
            return cachedTacticalPos;
        }
        eqsCooldown = enemyAiming ? 4 : 6;

        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        TacticalBlackboard.EntityBelief belief = tbb.getBelief(target.getUUID());
        Vec3 enemyPos = belief != null ? belief.predictedPos(System.currentTimeMillis()) : target.position();
        Vec3 toBot = bot.position().subtract(enemyPos);
        if (toBot.horizontalDistanceSqr() < 0.01) toBot = new Vec3(1, 0, 0);
        Vec3 perp = new Vec3(-toBot.z, 0, toBot.x).normalize().scale(strafeDir);

        double anchorW = bb != null ? bb.effectiveAnchorWeight() : 0.0;
        Vec3 anchorTarget = (bb != null && anchorW > 0.05) ? bb.llmAnchorWorldPos : null;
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

        boolean allowAquatic = (stance == CombatStance.PRESSURE || stance == CombatStance.DUEL_TRADE)
            && (bot.isInWater() || target.isInWater());

        for (int[] off : offsets) {
            for (int dy = 1; dy >= -1; dy--) {
                BlockPos cand = origin.offset(off[0], dy, off[1]);
                boolean dryStandable = Pathfinder.isStandable(level, cand, false);
                boolean aquaticSwimmable = !dryStandable && allowAquatic
                    && Pathfinder.isWater(level, cand)
                    && Pathfinder.isPassable(level, cand.above())
                    && !Pathfinder.isHazard(level, cand.above());
                if ((!dryStandable && !aquaticSwimmable) || Pathfinder.isHazard(level, cand) || Pathfinder.isHazard(level, cand.below())) {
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
                double heightDiff = cand.getY() - enemyPos.y;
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
                        cPos.add(0, 0.75, 0), enemyPos.add(0, 1.3, 0),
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

    /** Fog-of-War Egocentric Grid: unseen sectors behind walls show '?' instead of X-raying sealed rooms! */
    public static String buildEgocentricGrid(AgentPlayer bot, @Nullable Entity primaryEnemy) {
        final int r = 5;
        final int size = r * 2 + 1;
        ServerLevel level = bot.serverLevel();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos c = bot.blockPosition();

        TacticalBlackboard.EntityBelief eb = (primaryEnemy != null)
            ? bot.getController().getTacticalBlackboard().getBelief(primaryEnemy.getUUID())
            : null;
        BlockPos enemyBp = (eb != null && eb.visibleNow) ? BlockPos.containing(eb.laggedPos) : null;

        char[][] grid = new char[size][size];
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                int gx = c.getX() + dx;
                int gz = c.getZ() + dz;
                if (!wv.isKnownOrOpenSky(level, gx, c.getY(), gz) && Math.hypot(dx, dz) > 2.0) {
                    grid[dz + r][dx + r] = '?';
                } else {
                    grid[dz + r][dx + r] = classifyCell(level, gx, c.getY(), gz, bot);
                }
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
            case SOUTH -> "S";
            case WEST -> "W";
            case EAST -> "E";
            default -> "N";
        };

        StringBuilder sb = new StringBuilder(380);
        sb.append("[SpatialGrid] center=(").append(c.getX()).append(',').append(c.getY()).append(',').append(c.getZ())
            .append(") facing=").append(facing).append(" north=UP r=").append(r).append('\n');
        sb.append("Legend: @=self E=enemy .=flat ^=step+1 v=drop1-3 V=cliff4+ #=wall ~=water !=lava x=lava_buf ?=fog\n");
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

    private static char classifyCell(ServerLevel level, int x, int y0, int z, AgentPlayer bot) {
        BlockPos at = new BlockPos(x, y0, z);
        if (Pathfinder.isHazard(level, at.below()) || Pathfinder.isHazard(level, at) || Pathfinder.isHazard(level, at.above())) {
            return '!';
        }
        if (Pathfinder.isWater(level, at) || (Pathfinder.isWater(level, at.below()) && Pathfinder.isPassable(level, at))) {
            return '~';
        }
        double maxJump = MovementPhysics.maxPlannableJumpHeight(MovementPhysics.getJumpBoostLevel(bot));
        double surf = Pathfinder.findBestSurfaceInColumn(level, x, z, y0 - 3.5, y0 + 2.5, y0);
        if (!Double.isNaN(surf)) {
            double dy = surf - y0;
            if (dy > maxJump) return '#';
            if (dy > MovementPhysics.MAX_AUTO_STEP) return '^';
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

    /**
     * Pure physics cliff definition: a 4-block drop column is ONLY a lethal air cliff when all 4 cells
     * are passable AND none of them is water (water cushions all fall damage to 0 and is a navigable swim medium!).
     */
    static boolean isAirCliffColumn(boolean p0, boolean p1, boolean p2, boolean p3, boolean anyWater) {
        return !anyWater && p0 && p1 && p2 && p3;
    }

    static boolean isAirCliffAt(ServerLevel level, BlockPos pos) {
        BlockPos b1 = pos.below();
        BlockPos b2 = pos.below(2);
        BlockPos b3 = pos.below(3);
        boolean anyWater = Pathfinder.isWater(level, pos)
            || Pathfinder.isWater(level, b1)
            || Pathfinder.isWater(level, b2)
            || Pathfinder.isWater(level, b3);
        return isAirCliffColumn(
            Pathfinder.isPassable(level, pos),
            Pathfinder.isPassable(level, b1),
            Pathfinder.isPassable(level, b2),
            Pathfinder.isPassable(level, b3),
            anyWater
        );
    }

    static int adjacentCliffCount(ServerLevel level, BlockPos pos) {
        int count = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            BlockPos adj = pos.offset(d[0], 0, d[1]);
            if (Pathfinder.isHazard(level, adj) || Pathfinder.isHazard(level, adj.below()) || isAirCliffAt(level, adj)) {
                count++;
            }
        }
        return count;
    }

    static boolean isNearCliffOrLava(ServerLevel level, BlockPos pos) {
        return adjacentCliffCount(level, pos) > 0;
    }

    private void refreshTerrainRingCache(AgentPlayer bot, boolean aquaticEngagement) {
        ServerLevel level = bot.serverLevel();
        long tick = level.getGameTime();
        if (tick - cachedTerrainTick < 4L
            && cachedTerrainAquatic == aquaticEngagement
            && bot.position().distanceToSqr(cachedTerrainPos) <= 0.72) {
            return;
        }
        cachedTerrainTick = tick;
        cachedTerrainPos = bot.position();
        cachedTerrainAquatic = aquaticEngagement;

        double botY = bot.getY();
        double maxJump = MovementPhysics.maxPlannableJumpHeight(MovementPhysics.getJumpBoostLevel(bot));
        for (int s = 0; s < SECTORS; s++) {
            double sAng = s * (Math.PI * 2.0 / SECTORS);
            double sx = Math.cos(sAng);
            double sz = Math.sin(sAng);
            int x1 = (int) Math.floor(bot.getX() + sx * 1.4);
            int z1 = (int) Math.floor(bot.getZ() + sz * 1.4);
            BlockPos step1 = new BlockPos(x1, (int) Math.floor(botY), z1);
            BlockPos step2 = BlockPos.containing(bot.getX() + sx * 2.6, botY, bot.getZ() + sz * 2.6);
            BlockPos step3 = BlockPos.containing(bot.getX() + sx * 3.8, botY, bot.getZ() + sz * 3.8);

            double d = 0.0;
            boolean veto = false;
            boolean step1Water = Pathfinder.isWater(level, step1) || Pathfinder.isWater(level, step1.below());
            if (Pathfinder.isHazard(level, step1) || Pathfinder.isHazard(level, step1.below()) || isAirCliffAt(level, step1)) {
                veto = true;
                d += 2.5;
            } else if (step1Water) {
                if (!aquaticEngagement) d += 0.35;
            } else {
                double surf1 = Pathfinder.findBestSurfaceInColumn(level, x1, z1, botY - 3.05, botY + maxJump, botY);
                if (Double.isNaN(surf1)) {
                    d += Pathfinder.isPassable(level, step1) ? 1.0 : 0.65;
                }
                int adj1 = adjacentCliffCount(level, step1);
                if (adj1 > 0) {
                    d += 0.45 * (adj1 / 2.0); // Soft cliff-exposure toll on narrow ledges instead of total hard-veto
                }
            }
            if (Pathfinder.isHazard(level, step2) || isAirCliffAt(level, step2)) {
                d += 0.9;
            } else {
                int adj2 = adjacentCliffCount(level, step2);
                if (adj2 > 0) d += 0.20 * adj2;
            }
            if (Pathfinder.isHazard(level, step3)) {
                d += 0.45;
            }
            cachedTerrainDanger[s] = d;
            cachedTerrainHardVeto[s] = veto;
        }
    }

    /**
     * Continuous Escape Mobility E_esc in [0, 1] computed over non-threat steering sectors:
     * ~0.85..1.0 on open ground; drops to ~0.05..0.25 on a 1-block 45-deg ravine cliff ledge!
     */
    public double computeEscapeMobility(AgentPlayer bot, @Nullable Vec3 threatPos) {
        refreshTerrainRingCache(bot, bot.isInWater());
        boolean hasThreat = threatPos != null && threatPos.subtract(bot.position()).horizontalDistanceSqr() > 0.04;
        double threatAngle = hasThreat
            ? Math.atan2(threatPos.z - bot.getZ(), threatPos.x - bot.getX())
            : 0.0;
        double safeSum = 0.0;
        int sectors = 0;
        for (int s = 0; s < SECTORS; s++) {
            double sAng = s * (Math.PI * 2.0 / SECTORS);
            if (hasThreat && Math.cos(sAng - threatAngle) > 0.25) continue;
            sectors++;
            if (!cachedTerrainHardVeto[s]) {
                safeSum += UtilityCurves.clamp01(1.0 - cachedTerrainDanger[s] / 2.0);
            }
        }
        return sectors > 0 ? UtilityCurves.clamp01(safeSum / sectors) : 0.0;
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
}
