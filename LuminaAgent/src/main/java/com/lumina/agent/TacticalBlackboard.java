package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fair Human-Bounded Sensory Gateway & TacticalBlackboard (v2.0):
 * 1. Dual-Cone FOV (Foveal <=95 deg, Peripheral 95-150 deg, Blind Rear >150 deg) + seam-proof COLLIDER sightlines
 *    (eliminates 360-degree rear eyes AND 2nd-floor half-slab floor lock-on!).
 * 2. Floor/Ceiling Acoustic Occlusion: muffled sounds across solid floors (|dy| >= 2.2m) never trigger blind floor lock-on.
 * 3. Weather-Coupled Invisibility & Command-Invisible Harassment Fallback:
 *    - Visible armor/held items betray invisible entities;
 *    - Potion swirl particles (isVisible=true) are detectable at <=9.5m in clear weather, halved to <=4.5m in rain;
 *    - Command invisibility (isVisible=false & naked) has 0 visual coordinates, triggering UNSEEN_HARASSMENT when hit repeatedly!
 * 4. Blind-Side Damage Azimuth (theta +- 20 deg): sniper/blind hits ONLY yield incoming direction azimuth, NEVER exact XYZ or identity!
 * 5. Delayed Filtered Kinematics (laggedPos / laggedVel) & Bow-Draw Phase Tracking so aiming never 0-tick reads raw velocity!
 * 6. Generous 112m Companion Tether for already-witnessed/followed players (while blocking global GPS on unseen strangers).
 */
public final class TacticalBlackboard {

    public static final double HOSTILITY_AGGRO_THRESHOLD = 0.60;
    public static final double COMPANION_TETHER_RANGE = 112.0;
    private static final long CUE_KEEPALIVE_MS = 600L;

    @Nullable private HomesteadManager homesteadManager = null;

    public void bindHomestead(@Nullable HomesteadManager hm) {
        this.homesteadManager = hm;
    }

    public static final class OpponentProfile {
        public double shieldRate = 0.0;
        public double rangedRate = 0.0;
        public double axeSwapFreq = 0.0;
        public double strafeLeftBias = 0.5;
        public boolean prevHeldAxe = false;
        public boolean prevRaisingShield = false;
        public boolean prevAimingRanged = false;
        public boolean prevSwinging = false;
        public long lastAimEventMs = 0L;
        public long lastAxeEventMs = 0L;
        public long lastShieldEventMs = 0L;
        public long lastSwingEventMs = 0L;
        public long lastEnterLosMs = 0L;
        public int estimatedBowDrawTicks = 0; // Phase tracker for Bow/Trident pre-release dodge & shield flash!
        public boolean observedPreloadedCrossbow = false; // True ONLY for charged Crossbow (instant release threat)
        public final ArrayDeque<Long> peekTimestampsMs = new ArrayDeque<>();
        public int samples = 0;

        public void recordPeek(long nowMs) {
            peekTimestampsMs.addLast(nowMs);
            while (!peekTimestampsMs.isEmpty() && nowMs - peekTimestampsMs.peekFirst() > 10_000L) {
                peekTimestampsMs.removeFirst();
            }
        }

        public int recentPeekCount(long nowMs) {
            while (!peekTimestampsMs.isEmpty() && nowMs - peekTimestampsMs.peekFirst() > 10_000L) {
                peekTimestampsMs.removeFirst();
            }
            return peekTimestampsMs.size();
        }

        public String toCompactSummary() {
            return String.format("shield=%.2f,ranged=%.2f,axe=%.2f,strafeL=%.2f",
                shieldRate, rangedRate, axeSwapFreq, strafeLeftBias);
        }
    }

    /**
     * Purely Visually-Grounded Social Perception State (Zero X-Ray):
     * Tracks continuous kinematic social signals for each visible real player:
     * - Gaze & staring (brief watch vs sustained stare)
     * - Trailing / shadowing while Deepseek is on the move
     * - Work-axis overlap (foundation for future polite spatial yielding & contention)
     * - Universal harvest-poaching attribution (detects players grabbing freshly mined/chopped drops)
     */
    public static final class SocialState {
        public double gazeAtMeEma = 0.0;
        public double continuousStareSec = 0.0;
        public double trailingScore = 0.0;
        public double trailingDurationSec = 0.0;
        public double workAxisOverlapSec = 0.0;
        public double poachSuspicion = 0.0;
        public int observedPoachCount = 0;
        public String lastPoachedItem = "";
        public long lastPoachMs = 0L;
        public long lastSocialCueEmitMs = 0L;
        public long lastUpdateMs = 0L;

        public void updateVisualKinematics(
            Vec3 botEye, Vec3 botVel, Vec3 playerEye, Vec3 playerLook, Vec3 playerVel,
            boolean playerBusy, double dist, double dtSec, long nowMs
        ) {
            double dt = Math.max(0.05, Math.min(1.5, dtSec));
            lastUpdateMs = nowMs;

            // 1. Gaze & sustained staring
            Vec3 toBot = botEye.subtract(playerEye);
            double len = toBot.length();
            double lookDot = len > 0.2 ? playerLook.dot(toBot.scale(1.0 / len)) : 0.0;
            boolean lookingAtMe = dist <= 18.0 && lookDot > 0.86;
            double gazeInst = lookingAtMe ? Math.min(1.0, (lookDot - 0.86) / 0.12) : 0.0;
            gazeAtMeEma = gazeAtMeEma * Math.exp(-dt / 1.8) + gazeInst * (1.0 - Math.exp(-dt / 1.8));
            if (lookingAtMe) {
                continuousStareSec = Math.min(30.0, continuousStareSec + dt);
            } else {
                continuousStareSec = Math.max(0.0, continuousStareSec - dt * 1.6);
            }

            // 2. Trailing / shadowing detection (player moving toward bot while bot moves away at close-mid range)
            double botSpeed = Math.hypot(botVel.x, botVel.z);
            Vec3 horizToBot = new Vec3(toBot.x, 0.0, toBot.z);
            double hLen = horizToBot.length();
            double towardSpeed = hLen > 0.2
                ? (playerVel.x * horizToBot.x + playerVel.z * horizToBot.z) / hLen
                : 0.0;
            boolean trailingNow = dist >= 2.2 && dist <= 15.0 && botSpeed > 0.045 && towardSpeed > 0.035;
            if (trailingNow) {
                trailingDurationSec = Math.min(60.0, trailingDurationSec + dt);
                trailingScore = Math.min(1.0, trailingScore + 0.14 * dt);
            } else {
                trailingDurationSec = Math.max(0.0, trailingDurationSec - dt * 0.7);
                trailingScore *= Math.exp(-dt / 8.0);
            }

            // 3. Work-axis overlap (pure perception primitive; future polite-yield / contention anchor)
            if (dist <= 3.8 && playerBusy && lookDot > 0.78) {
                workAxisOverlapSec = Math.min(15.0, workAxisOverlapSec + dt);
            } else {
                workAxisOverlapSec = Math.max(0.0, workAxisOverlapSec - dt * 2.0);
            }

            // 4. Exponential decay of harvest-poach suspicion (90s characteristic horizon)
            if (poachSuspicion > 0.0) {
                poachSuspicion *= Math.exp(-dt / 90.0);
                if (poachSuspicion < 0.03) {
                    poachSuspicion = 0.0;
                    observedPoachCount = 0;
                }
            }
        }

        public void recordObservedPoach(String itemId, long nowMs) {
            observedPoachCount++;
            poachSuspicion = Math.min(1.0, poachSuspicion + 0.36);
            lastPoachedItem = itemId != null ? itemId : "drop";
            lastPoachMs = nowMs;
        }

        public boolean isStaring() {
            return continuousStareSec >= 3.2 && gazeAtMeEma >= 0.45;
        }

        public boolean isBeingWatched() {
            return gazeAtMeEma >= 0.35 || continuousStareSec >= 1.2;
        }

        public boolean isTrailing() {
            return trailingScore >= 0.55 && trailingDurationSec >= 5.0;
        }

        public boolean isActivePoacher() {
            return poachSuspicion >= 0.45;
        }

        public String toCompactSummary(long nowMs) {
            StringBuilder sb = new StringBuilder();
            if (isStaring()) {
                sb.append(String.format("staring(%.1fs)", continuousStareSec));
            } else if (isBeingWatched()) {
                sb.append("watching");
            }
            if (isTrailing()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(String.format("trailing(%.1fs)", trailingDurationSec));
            }
            if (poachSuspicion >= 0.30 && nowMs - lastPoachMs <= 90_000L) {
                if (sb.length() > 0) sb.append(", ");
                sb.append("poached_harvest(").append(observedPoachCount).append("x ").append(lastPoachedItem).append(")");
            }
            return sb.toString();
        }
    }

    public static final class EntityBelief {
        public final UUID uuid;
        public String name;
        public String archetype;
        public boolean isPlayer;
        public Vec3 lastKnownPos;
        public Vec3 velocityHint = Vec3.ZERO;
        /** Perceptually delayed (~160ms EMA) position & velocity used by ballistic & melee aiming (no 0-tick velocity cheat!). */
        public Vec3 laggedPos;
        public Vec3 laggedVel = Vec3.ZERO;
        public double uncertaintyRadius = 0.0;
        public String observedHeldItem = "";
        public boolean observedRanged = false;
        public double baseArchetype = 1.0;
        public double gearScore = 1.0;
        public double historyMod = 1.0;
        public double hostility = 0.0;
        public boolean visibleNow = false;
        public boolean nametagSeenNow = false;
        public boolean highUrgency = false;
        public long lastObservedMs = 0L;
        public long lastDamagedMeMs = 0L;
        public Vec3 lastVisiblePos = Vec3.ZERO;
        public Vec3 lastVisibleVel = Vec3.ZERO;
        public long lastVisibleMs = 0L;
        public long lastHitTimeMs = 0L;

        public double observedDamageTaken = 0.0;
        public int observedArmorTier = 0;
        public boolean observedAbsorptionHint = false;
        public int prevHurtTime = 0;
        public long lastSelfDamageAtMs = 0L;

        // Visually observable shield state for game-theoretic Axe/Sword payoff matrix
        public boolean observedHasOffhandShield = false;
        public long lastShieldRaisedMs = 0L;
        public long observedShieldDisabledUntilMs = 0L;

        // Closed-loop empirical ranged efficacy & miss-streak fallback
        public int rangedShotsFired = 0;
        public int consecutiveRangedMisses = 0;
        public double empiricalRangedHitRate = 0.72;
        public long pendingShotVerifyUntilMs = 0L;
        public long rangedSuppressedUntilMs = 0L;

        // Continuous empirical engagement activity a_interact in [0.15, 1.0] (exponential relaxation, zero step timers!)
        // Neutral-cautious prior (0.30) avoids false interruptions on newly spotted distant idle mobs while charging
        // to >0.80 in <0.6s (tau=0.5s) as soon as a hostile actually closes in, aims ranged, or deals damage.
        public double engagementActivity = 0.30;
        public double targetRadialVelEma = 0.0;
        public double lastActivityDist = Double.NaN;
        public long lastActivityUpdateMs = 0L;
        public long lastTrueHurtMeMs = 0L;
        public boolean observedInWater = false;
        public boolean observedInFlowingWater = false;

        // Closed-loop topological reachability impedance & PvE stalemate accumulator (zero step timers!)
        public double topoImpedanceSec = 0.0;
        public double pveStalemateSec = 0.0;
        public double pveStalemateVelEma = 0.0;
        public double pveStalematePrevDist = Double.NaN;
        public long pveStalemateLastMs = 0L;

        public ThreatProfile profile = new ThreatProfile(2.5, false, 0.35, 0.4, 0.23, false, false);
        public final OpponentProfile habits = new OpponentProfile();
        public final SocialState social = new SocialState();

        public EntityBelief(UUID uuid, String name, String archetype, boolean isPlayer, Vec3 pos) {
            this.uuid = uuid;
            this.name = name;
            this.archetype = archetype;
            this.isPlayer = isPlayer;
            this.lastKnownPos = pos;
            this.laggedPos = pos;
        }

        public double powerRating() {
            return baseArchetype * gearScore * historyMod;
        }

        public boolean isHostile() {
            return hostility >= HOSTILITY_AGGRO_THRESHOLD;
        }

        public double confidence(long nowMs) {
            if (visibleNow) return 1.0;
            double lostSec = (nowMs - lastObservedMs) / 1000.0;
            if (lostSec <= 2.0) return 1.0;
            if (lostSec >= 12.5) return 0.0;
            return 1.0 - ((lostSec - 2.0) / 10.5);
        }

        /**
         * Visually-grounded continuous probability p_s in [0, 1] that the opponent will block our next
         * melee swing with a shield. Drops to 0.0 during the vanilla 5s axe shield-disable window!
         */
        public double predictShieldProbability(long nowMs, boolean perceivedBlockingNow) {
            if (nowMs < observedShieldDisabledUntilMs) return 0.0;
            if (perceivedBlockingNow) return 0.95;
            if (!observedHasOffhandShield) return 0.0;
            double recency = lastShieldRaisedMs > 0L
                ? Math.exp(-Math.max(0.0, nowMs - lastShieldRaisedMs) / 4200.0)
                : 0.0;
            return UtilityCurves.clamp01(0.22 + 0.52 * habits.shieldRate + 0.38 * recency);
        }

        public double estimatedHpRatio() {
            double effectivePool = isPlayer ? (20.0 + observedArmorTier * 3.5 + (observedAbsorptionHint ? 4.0 : 0.0)) : 20.0;
            double estRem = Math.max(0.0, effectivePool - observedDamageTaken);
            return UtilityCurves.clamp01(estRem / effectivePool);
        }

        public String estimatedHpBand() {
            double r = estimatedHpRatio();
            if (r >= 0.65) return "healthy";
            if (r >= 0.30) return "hurt";
            return "critical";
        }

        public Vec3 predictedPos(long nowMs) {
            if (visibleNow) return laggedPos;
            double lostSec = Math.min(1.5, (nowMs - lastObservedMs) / 1000.0);
            return lastKnownPos.add(velocityHint.x * lostSec * 12.0, 0.0, velocityHint.z * lostSec * 12.0);
        }

        public Vec3 virtualExtrapolatedPos(long nowMs) {
            if (visibleNow) return laggedPos;
            double lostSec = (nowMs - lastObservedMs) / 1000.0;
            if (lostSec <= 2.0 && velocityHint.horizontalDistanceSqr() > 0.001) {
                double extrapTicks = Math.min(lostSec, 1.2) * 20.0 * 0.6;
                return lastKnownPos.add(velocityHint.x * extrapTicks, 0.0, velocityHint.z * extrapTicks);
            }
            return lastKnownPos;
        }

        public void recordRangedShotFired(long nowMs, double distBlocks, String weaponName, double waterFactor) {
            settleExpiredPendingShot(nowMs);
            this.rangedShotsFired++;
            long flightMs = Math.max(650L, Math.min(2000L, Math.round(distBlocks * 65.0) + 450L));
            this.pendingShotVerifyUntilMs = nowMs + flightMs;
            AgentTelemetryProbe.record("RANGED", "SHOT_FIRED", 250L, String.format(
                "target=%s weapon=%s dist=%.1f waterFactor=%.2f hitRate=%.2f missStreak=%d",
                name, weaponName, distBlocks, waterFactor, empiricalRangedHitRate, consecutiveRangedMisses
            ));
        }

        public void confirmRangedHit(long nowMs) {
            if (pendingShotVerifyUntilMs > 0L) {
                pendingShotVerifyUntilMs = 0L;
                consecutiveRangedMisses = 0;
                empiricalRangedHitRate = Math.min(1.0, empiricalRangedHitRate * 0.70 + 0.30);
                AgentTelemetryProbe.record("RANGED", "SHOT_HIT", 250L, String.format(
                    "target=%s hitRate=%.2f", name, empiricalRangedHitRate
                ));
            }
        }

        public void settleExpiredPendingShot(long nowMs) {
            if (pendingShotVerifyUntilMs > 0L && nowMs > pendingShotVerifyUntilMs) {
                pendingShotVerifyUntilMs = 0L;
                consecutiveRangedMisses++;
                empiricalRangedHitRate = Math.max(0.05, empiricalRangedHitRate * 0.70);
                if (consecutiveRangedMisses >= 3 || (rangedShotsFired >= 4 && empiricalRangedHitRate < 0.26)) {
                    rangedSuppressedUntilMs = nowMs + 10_000L;
                    AgentTelemetryProbe.record("RANGED", "FALLBACK_MELEE", 0L, String.format(
                        "target=%s missStreak=%d hitRate=%.2f suppressSec=10",
                        name, consecutiveRangedMisses, empiricalRangedHitRate
                    ));
                } else {
                    AgentTelemetryProbe.record("RANGED", "SHOT_MISS", 250L, String.format(
                        "target=%s missStreak=%d hitRate=%.2f", name, consecutiveRangedMisses, empiricalRangedHitRate
                    ));
                }
            }
        }

        public boolean isRangedSuppressed(long nowMs) {
            return nowMs < rangedSuppressedUntilMs;
        }
    }

    /**
     * Persistent per-player social habituation (survives 14s EntityBelief out-of-LOS purges!):
     * Enforces exponential cooldowns T_cd = min(T_max, T_0 * 2^floor(h)), caps passive distant watching
     * to 1 episode, and resets novelty ONLY on escalation, genuine approach (>4m closer), or real interaction.
     */
    static final class SocialHabituation {
        double level = 0.0;
        long lastEmitMs = 0L;
        double lastEmitDist = Double.POSITIVE_INFINITY;
        int distantWatchEpisodes = 0;
        String lastCueKind = "";
    }

    private final Map<UUID, EntityBelief> beliefs = new ConcurrentHashMap<>();
    private final Map<UUID, SocialHabituation> socialHabituations = new ConcurrentHashMap<>();
    private final Map<UUID, Long> witnessedPlayersMs = new ConcurrentHashMap<>();
    private final Map<String, Long> confirmedDefeatedMs = new ConcurrentHashMap<>();
    private final Map<String, Double> playerHistoryMods = new ConcurrentHashMap<>();
    private final Map<String, double[]> playerHabitPriors = new ConcurrentHashMap<>();
    private final Map<String, Double> playerAffinityMap = new ConcurrentHashMap<>();
    private final Map<UUID, Long> detourIgnoredTargets = new ConcurrentHashMap<>();
    public final PerceptionQueue perceptionQueue = new PerceptionQueue();

    // Blind-side incoming attack azimuth & unseen invisible prankster state
    @Nullable private Vec3 alertLookTarget = null;
    private long alertLookExpireMs = 0L;
    private int unseenHarassmentStrikes = 0;
    private long lastUnseenHarassmentMs = 0L;

    private double blindRatio = 0.0;
    private long lastCombatHitMs = 0L;
    private boolean amIObserved = false;
    private boolean wasObservedPrev = false;
    private boolean justBrokeLos = false;
    private long lastSidestepPulseMs = 0L;
    private Vec3 sidestepPulseDir = Vec3.ZERO;

    public Collection<EntityBelief> getAllBeliefs() {
        return beliefs.values();
    }

    @Nullable
    public EntityBelief getBelief(UUID uuid) {
        return uuid == null ? null : beliefs.get(uuid);
    }

    public boolean hasWitnessedPlayerRecently(UUID playerUuid, long windowMs) {
        Long ts = witnessedPlayersMs.get(playerUuid);
        return ts != null && (System.currentTimeMillis() - ts) <= windowMs;
    }

    public boolean wasRecentlyConfirmedDefeated(String targetName, long sinceMs) {
        if (targetName == null || targetName.isBlank()) return false;
        Long ts = confirmedDefeatedMs.get(targetName.trim().toLowerCase());
        return ts != null && ts >= sinceMs;
    }

    public boolean isPlayerPerceivedOrTethered(AgentPlayer bot, ServerPlayer target, @Nullable UUID activeCompanionUuid) {
        if (target.level() != bot.level()) return false;
        double dist = bot.distanceTo(target);
        if (activeCompanionUuid != null && activeCompanionUuid.equals(target.getUUID()) && dist <= COMPANION_TETHER_RANGE) {
            return true;
        }
        EntityBelief b = beliefs.get(target.getUUID());
        if (b != null && (b.visibleNow || b.nametagSeenNow || System.currentTimeMillis() - b.lastObservedMs <= 45_000L) && dist <= COMPANION_TETHER_RANGE) {
            return true;
        }
        return canPerceivePlayerSocialOrVisual(bot, target);
    }

    /**
     * Fair Human Voice Hearing (<= 18m same dimension, non-command-invisible):
     * When a player literally speaks right beside/behind Deepseek ("来", "在你面前"), she hears
     * where the voice came from, turns her head toward them, and refreshes short-range acoustic belief!
     */
    public void onHeardPlayerVoice(AgentPlayer bot, ServerPlayer speaker) {
        if (speaker == null || speaker == bot || speaker.level() != bot.level()) return;
        if (isCommandInvisibleNaked(speaker)) return;
        double dist = bot.distanceTo(speaker);
        if (dist > 18.0) return;
        long now = System.currentTimeMillis();
        alertLookTarget = speaker.getEyePosition();
        alertLookExpireMs = now + 2_200L;
        witnessedPlayersMs.put(speaker.getUUID(), now);
        EntityBelief b = getOrCreateBelief(bot, speaker, now);
        b.lastKnownPos = speaker.position();
        b.laggedPos = speaker.position();
        b.lastObservedMs = now;
        b.uncertaintyRadius = Math.min(2.0, dist * 0.15);
    }

    @Nullable
    public Vec3 sampleAlertLookTarget(AgentPlayer bot, long nowMs) {
        if (alertLookTarget != null && nowMs < alertLookExpireMs) {
            return alertLookTarget;
        }
        alertLookTarget = null;
        return null;
    }

    public boolean consumeUnseenHarassmentAlert(long nowMs) {
        if (unseenHarassmentStrikes >= 2 && nowMs - lastUnseenHarassmentMs <= 10_000L) {
            unseenHarassmentStrikes = 0;
            return true;
        }
        return false;
    }

    public void setPlayerAffinity(String playerName, double affinity) {
        if (playerName != null && !playerName.isBlank()) {
            playerAffinityMap.put(playerName.toLowerCase(), Math.max(-100.0, Math.min(100.0, affinity)));
        }
    }

    /** Social multiplier M_social in [0.55, 1.65] for Common-Currency Task Utility! */
    public double getSocialUtilityMultiplier(@Nullable String playerName) {
        if (playerName == null || playerName.isBlank()) return 1.0;
        double aff = playerAffinityMap.getOrDefault(playerName.toLowerCase(), 0.0);
        return Math.max(0.55, Math.min(1.65, 1.0 + aff * 0.0065));
    }

    public double getBlindRatio() {
        return blindRatio;
    }

    public long getLastCombatHitMs() {
        return lastCombatHitMs;
    }

    public boolean isAmIObserved() {
        return amIObserved;
    }

    public boolean didJustBreakLos() {
        return justBrokeLos;
    }

    public void ignoreForDetour(UUID uuid, long durationMs) {
        if (uuid != null) {
            detourIgnoredTargets.put(uuid, System.currentTimeMillis() + durationMs);
        }
    }

    public boolean isDetourIgnored(UUID uuid) {
        Long until = detourIgnoredTargets.get(uuid);
        if (until == null) return false;
        if (System.currentTimeMillis() > until) {
            detourIgnoredTargets.remove(uuid);
            return false;
        }
        return true;
    }

    public void clearAllHostility() {
        for (EntityBelief b : beliefs.values()) {
            b.hostility = -0.35;
            b.highUrgency = false;
        }
    }

    public void resetAll() {
        beliefs.clear();
        witnessedPlayersMs.clear();
        detourIgnoredTargets.clear();
        perceptionQueue.clear();
        alertLookTarget = null;
        unseenHarassmentStrikes = 0;
        blindRatio = 0.0;
        lastCombatHitMs = 0L;
        amIObserved = false;
        wasObservedPrev = false;
        justBrokeLos = false;
    }

    public void setPlayerHistoryMod(String playerName, double mod) {
        if (playerName == null || playerName.isBlank()) return;
        double clamped = Math.max(0.6, Math.min(2.0, mod));
        playerHistoryMods.put(playerName.toLowerCase(), clamped);
        for (EntityBelief b : beliefs.values()) {
            if (b.isPlayer && b.name.equalsIgnoreCase(playerName)) {
                b.historyMod = clamped;
            }
        }
    }

    public void seedPlayerHabits(String playerName, double shieldRate, double rangedRate, double axeSwapFreq, double strafeLeftBias) {
        if (playerName == null || playerName.isBlank()) return;
        double[] prior = new double[]{
            clamp01(shieldRate), clamp01(rangedRate), clamp01(axeSwapFreq), clamp01(strafeLeftBias)
        };
        playerHabitPriors.put(playerName.toLowerCase(), prior);
        for (EntityBelief b : beliefs.values()) {
            if (b.isPlayer && b.name.equalsIgnoreCase(playerName)) {
                applyHabitPrior(b.habits, prior);
            }
        }
    }

    private static double clamp01(double v) {
        return Double.isFinite(v) ? Math.max(0.0, Math.min(1.0, v)) : 0.0;
    }

    private static void applyHabitPrior(OpponentProfile h, double[] prior) {
        h.shieldRate = prior[0];
        h.rangedRate = prior[1];
        h.axeSwapFreq = prior[2];
        h.strafeLeftBias = prior[3];
        h.samples = Math.max(h.samples, 6);
        h.prevHeldAxe = false;
        h.prevRaisingShield = false;
        h.prevAimingRanged = false;
        h.prevSwinging = false;
    }

    public void recordPvpOutcome(String playerName, boolean botWon) {
        if (playerName == null || playerName.isBlank()) return;
        double cur = playerHistoryMods.getOrDefault(playerName.toLowerCase(), 1.0);
        double next = botWon ? (cur * 0.92) : (cur * 1.12);
        setPlayerHistoryMod(playerName, next);
    }

    public void recordObservedSelfHit(UUID targetUuid, double estimatedDmg) {
        EntityBelief b = beliefs.get(targetUuid);
        if (b != null) {
            long now = System.currentTimeMillis();
            b.observedDamageTaken = Math.min(60.0, b.observedDamageTaken + Math.max(1.0, estimatedDmg));
            b.lastSelfDamageAtMs = now;
            b.engagementActivity = 1.0;
            b.lastActivityUpdateMs = now;
            lastCombatHitMs = now;
        }
    }

    public void markIndirectHostile(AgentPlayer bot, UUID playerUuid) {
        if (playerUuid == null || !hasWitnessedPlayerRecently(playerUuid, 20_000L)) return;
        long now = System.currentTimeMillis();
        Entity e = bot.serverLevel().getEntity(playerUuid);
        if (e instanceof LivingEntity le) {
            EntityBelief b = getOrCreateBelief(bot, le, now);
            b.hostility = 1.0;
            b.highUrgency = true;
            b.lastDamagedMeMs = now;
            b.lastTrueHurtMeMs = now;
            b.engagementActivity = 1.0;
            b.lastActivityUpdateMs = now;
        }
    }

    public void refreshActiveCombat(UUID targetUuid) {
        EntityBelief b = beliefs.get(targetUuid);
        if (b != null) {
            b.lastDamagedMeMs = System.currentTimeMillis();
            b.highUrgency = true;
        }
    }

    /**
     * Fair Non-Omniscient Damage Perception:
     * - If attacker is visually perceived right now (or touching in melee & not command-invisible), updates belief normally.
     * - If sniped from behind/bushes OR hit by a command-invisible harasser, ONLY derives an incoming azimuth sector
     *   (+- 16 deg) to turn and scan — NEVER leaks sniper coordinates or hidden username!
     */
    public boolean onDamagedBy(AgentPlayer bot, LivingEntity attacker, float amount, boolean isExplicitDuel) {
        long now = System.currentTimeMillis();
        lastCombatHitMs = now;

        int cone = canPerceiveEntityVisually(bot, attacker);
        boolean closeTactileVisible = bot.distanceTo(attacker) <= 2.4 && !isCommandInvisibleNaked(attacker);
        boolean attackerIdentified = (cone > 0) || closeTactileVisible;

        // Always compute imprecise incoming direction azimuth (+- 15 deg human hurt-tilt uncertainty)
        Vec3 rawFrom = attacker.position().subtract(bot.position());
        if (rawFrom.horizontalDistanceSqr() > 0.01) {
            double ang = Math.atan2(rawFrom.z, rawFrom.x) + Math.toRadians((bot.getRandom().nextDouble() - 0.5) * 30.0);
            this.alertLookTarget = bot.getEyePosition().add(Math.cos(ang) * 9.0, 0.0, Math.sin(ang) * 9.0);
            this.alertLookExpireMs = now + 2_600L;
        }

        if (!attackerIdentified) {
            // Unseen sniper or command-invisible troll! Do NOT leak attacker coordinates or name into beliefs!
            if (isCommandInvisibleNaked(attacker) || bot.distanceTo(attacker) <= 5.5) {
                unseenHarassmentStrikes++;
                lastUnseenHarassmentMs = now;
            }
            return false;
        }

        EntityBelief b = getOrCreateBelief(bot, attacker, now);
        long prevDamagedMeMs = b.lastDamagedMeMs;
        b.lastDamagedMeMs = now;
        b.lastTrueHurtMeMs = now;
        b.engagementActivity = 1.0;
        b.lastActivityUpdateMs = now;
        b.lastKnownPos = attacker.position();
        b.uncertaintyRadius = cone == 2 ? 0.0 : 1.5;

        perceptionQueue.observe(PerceptionQueue.EventType.TOOK_DAMAGE, attacker.getUUID(), attacker.position(), cone == 2, amount, now);

        if (!(attacker instanceof ServerPlayer) || isExplicitDuel) {
            b.hostility = 1.0;
            b.highUrgency = true;
        } else {
            double delta = (amount >= 3.0f) ? 1.0 : 0.30;
            if (prevDamagedMeMs > 0L && (now - prevDamagedMeMs) < 6_000L && b.hostility > -0.2) {
                delta += 0.40;
            }
            b.hostility = Math.min(1.0, b.hostility + delta);
            if (b.hostility >= HOSTILITY_AGGRO_THRESHOLD) {
                b.highUrgency = true;
            }
        }

        if (attacker instanceof ServerPlayer && !b.isHostile()) {
            Vec3 away = bot.position().subtract(attacker.position());
            if (away.horizontalDistanceSqr() > 0.01) {
                Vec3 norm = away.normalize();
                sidestepPulseDir = new Vec3(-norm.z, 0.0, norm.x);
                lastSidestepPulseMs = now;
            }
        }
        return b.isHostile();
    }

    public void markExplicitHostile(AgentPlayer bot, LivingEntity target) {
        EntityBelief b = getOrCreateBelief(bot, target, System.currentTimeMillis());
        b.hostility = 1.0;
        b.highUrgency = true;
    }

    public void calmPlayer(@Nullable UUID uuid) {
        if (uuid == null) return;
        EntityBelief b = beliefs.get(uuid);
        if (b != null) {
            b.hostility = -0.5;
            b.highUrgency = false;
        }
    }

    public static boolean isCommandInvisibleNaked(LivingEntity le) {
        MobEffectInstance inv = le.getEffect(MobEffects.INVISIBILITY);
        if (inv == null) return false;
        boolean hasVisibleGear = !le.getMainHandItem().isEmpty() || !le.getOffhandItem().isEmpty()
            || !le.getItemBySlot(EquipmentSlot.HEAD).isEmpty()
            || !le.getItemBySlot(EquipmentSlot.CHEST).isEmpty()
            || !le.getItemBySlot(EquipmentSlot.LEGS).isEmpty()
            || !le.getItemBySlot(EquipmentSlot.FEET).isEmpty();
        return !hasVisibleGear && !inv.isVisible();
    }

    /**
     * Vanilla 64m All-Object-Penetrating Translucent Nametag Perception:
     * In vanilla Minecraft client rendering (SEE_THROUGH nameplate), any non-sneaking (!isDiscrete())
     * and non-invisible (!isInvisible()) player within 64 blocks inside the camera frustum (cone > 0)
     * displays a visible translucent nametag THROUGH ANY SOLID WALL, MOUNTAIN, OR FLOOR.
     * Sneaking (holding Shift) immediately disables through-wall nametag visibility!
     */
    public static boolean canSeePlayerNametag(AgentPlayer bot, ServerPlayer player) {
        if (player == null || player == bot || !player.isAlive() || player.level() != bot.level()) return false;
        if (player.isDiscrete() || player.isInvisible() || player.hasEffect(MobEffects.INVISIBILITY)) return false;
        if (bot.distanceToSqr(player) > 64.0 * 64.0) return false;
        Vec3 nameplatePos = player.position().add(0.0, player.getBbHeight() + 0.35, 0.0);
        return SubjectiveWorldView.classifyVisionCone(bot, nameplatePos) > 0;
    }

    public static boolean canPerceivePlayerSocialOrVisual(AgentPlayer bot, ServerPlayer player) {
        return canPerceiveEntityVisually(bot, player) > 0 || canSeePlayerNametag(bot, player);
    }

    /**
     * Evaluates direct body visual perception tier (strict collider sightline, used for weapon fire & stealth!):
     * @return 2 = Foveal clear sight, 1 = Peripheral/particle-faint sight, 0 = Body unseen!
     */
    public static int canPerceiveEntityVisually(AgentPlayer bot, LivingEntity le) {
        Vec3 chest = le.position().add(0.0, le.getBbHeight() * 0.6, 0.0);
        int cone = SubjectiveWorldView.classifyVisionCone(bot, chest);
        if (cone == 0) return 0; // Rear blind spot (>105 deg off look axis)!

        if (!SubjectiveWorldView.hasTrueVisualLine(bot, le.getEyePosition())
            && !SubjectiveWorldView.hasTrueVisualLine(bot, chest)) {
            return 0; // Blocked by solid wall or half-slab floor!
        }

        MobEffectInstance inv = le.getEffect(MobEffects.INVISIBILITY);
        if (inv == null) {
            return cone;
        }

        // Invisible entity: check visible held items / armor pieces first
        boolean hasVisibleGear = !le.getMainHandItem().isEmpty() || !le.getOffhandItem().isEmpty()
            || !le.getItemBySlot(EquipmentSlot.HEAD).isEmpty()
            || !le.getItemBySlot(EquipmentSlot.CHEST).isEmpty()
            || !le.getItemBySlot(EquipmentSlot.LEGS).isEmpty()
            || !le.getItemBySlot(EquipmentSlot.FEET).isEmpty();
        double dist = bot.distanceTo(le);
        if (hasVisibleGear) {
            return dist <= 20.0 ? cone : 0;
        }

        // Command-hidden particles & naked -> completely invisible!
        if (!inv.isVisible()) {
            return 0;
        }

        // Potion swirl particles: only noticeable in foveal cone at short range, heavily masked in rain!
        if (cone < 2) return 0;
        boolean raining = bot.serverLevel().isRaining();
        double maxParticleRange = raining ? 4.5 : 9.5;
        return dist <= maxParticleRange ? 1 : 0;
    }

    public void tickSense(
        AgentPlayer bot,
        @Nullable UUID explicitAttackUuid,
        AgentBlackboard.HuntMode huntMode,
        Collection<String> huntTypes
    ) {
        ServerLevel level = bot.serverLevel();
        long now = System.currentTimeMillis();
        perceptionQueue.drainReady(now);

        Map<UUID, Boolean> prevVisible = new java.util.HashMap<>();
        for (EntityBelief b : beliefs.values()) {
            prevVisible.put(b.uuid, b.visibleNow);
            b.visibleNow = false;
            b.nametagSeenNow = false;
        }

        UUID followUuid = bot.getController().getBlackboard().followTargetUuid;
        // Split scan: O(P) server players up to 64m + tight 26m mob AABB (replaces 128x48x128 full-entity AABB!)
        double mobRadius = (huntTypes != null && !huntTypes.isEmpty()) ? 32.0 : 26.0;
        List<LivingEntity> nearby = new ArrayList<>(32);
        for (ServerPlayer sp : level.players()) {
            if (sp != bot && sp.isAlive() && sp.distanceToSqr(bot) <= 64.0 * 64.0) {
                nearby.add(sp);
            }
        }
        List<LivingEntity> nearbyMobs = level.getEntitiesOfClass(
            LivingEntity.class, bot.getBoundingBox().inflate(mobRadius, 18.0, mobRadius),
            e -> e.isAlive() && e != bot && !(e instanceof ServerPlayer)
        );
        if (nearbyMobs.size() > 16) {
            nearbyMobs.sort(java.util.Comparator.comparingDouble(bot::distanceToSqr));
        }
        nearby.addAll(nearbyMobs);

        boolean anyObservingMe = false;
        int visualRaycastsUsed = 0;

        for (LivingEntity le : nearby) {
            String arch = BuiltInRegistries.ENTITY_TYPE.getKey(le.getType()).getPath();
            boolean isEnemyMob = le instanceof Enemy;
            boolean isPlayer = le instanceof ServerPlayer;
            boolean inHuntTypes = huntTypes != null && huntTypes.contains(arch);
            boolean isCompanion = le.getUUID().equals(followUuid);
            boolean isTracked = beliefs.containsKey(le.getUUID()) || isCompanion;
            if (!isEnemyMob && !isPlayer && !inHuntTypes && !isTracked) continue;

            double dist = bot.distanceTo(le);
            if (!isPlayer && !isTracked && !inHuntTypes && dist > 26.0) continue;
            if (isPlayer && !isCompanion && dist > 64.0) continue;

            // Cap non-player visual raycasts per tick at 16 (closest mobs & tracked beliefs evaluated first!)
            int visionTier = 0;
            if (isPlayer || isTracked || visualRaycastsUsed < 16) {
                if (!isPlayer) visualRaycastsUsed++;
                visionTier = canPerceiveEntityVisually(bot, le);
            }
            boolean canSee = visionTier > 0;
            boolean nametagSeen = !canSee && isPlayer && canSeePlayerNametag(bot, (ServerPlayer) le);

            // Floor/Ceiling Acoustic Occlusion: sounds separated by >= 2.2m vertical floor slab do NOT trigger direct lock!
            double absDy = Math.abs(le.getY() - bot.getY());
            boolean sameFloorAcoustic = absDy < 2.15;
            boolean makingNoise = !le.isCrouching()
                && (le.getDeltaMovement().horizontalDistanceSqr() > 0.0025 || le.isUsingItem() || le.swinging);
            boolean audioClue = !canSee && !nametagSeen && !isCommandInvisibleNaked(le)
                && sameFloorAcoustic && dist <= 9.0 && makingNoise;

            // REMOVED 112m wall-penetrating companionTrail GPS lock & explicitAttackUuid wallhack!
            // Perception strictly flows from direct visual sight, vanilla 64m translucent nametag, or same-floor acoustic clue.
            if (!canSee && !nametagSeen && !audioClue) continue;

            boolean faintParticleOnly = canSee && le.hasEffect(MobEffects.INVISIBILITY) && visionTier == 1;
            double particleSigma = faintParticleOnly ? (level.isRaining() ? 2.4 : 1.1) : 0.0;
            Vec3 observedPos = faintParticleOnly
                ? perturbParticleObservation(le.position(), le.getUUID(), now, particleSigma)
                : le.position();

            EntityBelief b = getOrCreateBelief(bot, le, now, observedPos, faintParticleOnly);
            boolean wasVis = Boolean.TRUE.equals(prevVisible.get(b.uuid));
            boolean frontal = (visionTier == 2);

            if (canSee) {
                b.visibleNow = true;
                if (isPlayer && !faintParticleOnly) {
                    witnessedPlayersMs.put(b.uuid, now);
                    if (homesteadManager != null) homesteadManager.recordWitnessedVisitorIfNearBase((ServerPlayer) le);
                }

                // Continuous signal-fidelity observation model:
                // faintParticleOnly (invisible naked swirls) observes a noisy particle cloud centroid with zero gear/item leaks!
                Vec3 observedVel = faintParticleOnly ? Vec3.ZERO : le.getDeltaMovement();
                b.lastKnownPos = observedPos;
                b.velocityHint = observedVel;
                // Perceptual kinematic lag (~150ms EMA filter): human eyes cannot read instantaneous 1-tick A/D velocity reversals!
                double kAlpha = faintParticleOnly ? 0.16 : (frontal ? 0.42 : 0.24);
                b.laggedPos = b.laggedPos.scale(1.0 - kAlpha).add(observedPos.scale(kAlpha));
                b.laggedVel = b.laggedVel.scale(1.0 - kAlpha).add(observedVel.scale(kAlpha));

                b.lastVisiblePos = b.laggedPos;
                b.lastVisibleVel = b.laggedVel;
                b.lastVisibleMs = now;
                b.uncertaintyRadius = particleSigma;
                b.lastObservedMs = now;
                ItemStack main = faintParticleOnly ? ItemStack.EMPTY : le.getMainHandItem();
                if (faintParticleOnly) {
                    b.gearScore = 1.0;
                    b.observedArmorTier = 0;
                    b.observedHeldItem = "";
                    b.observedRanged = false;
                } else {
                    b.profile = ThreatProfile.infer(le);
                    b.baseArchetype = isPlayer ? 2.2 : b.profile.basePowerRating();
                    b.gearScore = estimateObservableGearScore(le);
                    b.observedArmorTier = estimateObservableArmorTier(le);
                    b.observedHeldItem = main.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(main.getItem()).getPath();
                    b.observedRanged = b.profile.hasRanged();
                }

                if (le.hurtTime > 0 && b.prevHurtTime == 0) {
                    if (b.pendingShotVerifyUntilMs > 0L && now <= b.pendingShotVerifyUntilMs) {
                        b.confirmRangedHit(now);
                    }
                    if ((now - b.lastSelfDamageAtMs) > 250L) {
                        b.observedDamageTaken = Math.min(60.0, b.observedDamageTaken + 3.5);
                        b.lastHitTimeMs = now;
                    }
                }
                b.prevHurtTime = le.hurtTime;

                if (!faintParticleOnly && le.isUsingItem() && le.getUseItem().has(DataComponents.FOOD)) {
                    b.observedDamageTaken = Math.max(0.0, b.observedDamageTaken - 0.15);
                    if (le.getUseItem().is(net.minecraft.world.item.Items.GOLDEN_APPLE)
                        || le.getUseItem().is(net.minecraft.world.item.Items.ENCHANTED_GOLDEN_APPLE)) {
                        b.observedAbsorptionHint = true;
                    }
                } else if (now - b.lastHitTimeMs > 6_000L && now - b.lastSelfDamageAtMs > 6_000L) {
                    b.observedDamageTaken = Math.max(0.0, b.observedDamageTaken - 0.06);
                }

                if (!wasVis) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_ENTER_LOS, b.uuid, observedPos, frontal, faintParticleOnly ? 0.5f : 1.0f, now);
                    b.habits.lastEnterLosMs = now;
                }
                Vec3 toBotDir = bot.position().subtract(observedPos);
                double curDist3d = toBotDir.length();
                Vec3 toBotUnit = curDist3d > 0.2 ? toBotDir.scale(1.0 / curDist3d) : Vec3.ZERO;
                boolean facingMe = curDist3d <= 5.0 || isPlayer
                    || (curDist3d > 0.2 && le.getLookAngle().dot(toBotUnit) > 0.55);
                boolean aimingRanged = !faintParticleOnly && isAimingRanged(le) && facingMe
                    && (isPlayer || curDist3d <= 18.0);
                b.observedInWater = le.isInWater();
                b.observedInFlowingWater = b.observedInWater
                    && level.getFluidState(le.blockPosition()).getFlow(level, le.blockPosition()).lengthSqr() > 0.04;
                // Continuous empirical engagement activity update (strictly target-motion-only, zero self-wobble ratchet!):
                // Filters bot's own ledge-shuffling micro-steps by integrating a 2.5s EMA of the TARGET's own radial velocity.
                double dtActSec = b.lastActivityUpdateMs > 0L
                    ? Math.max(0.05, Math.min(1.5, (now - b.lastActivityUpdateMs) / 1000.0))
                    : 0.05;
                double laggedVelCloseRate = curDist3d > 0.2 ? b.laggedVel.dot(toBotUnit) * 20.0 : 0.0;
                double alphaVel = 1.0 - Math.exp(-dtActSec / 2.5);
                b.targetRadialVelEma = (1.0 - alphaVel) * b.targetRadialVelEma + alphaVel * laggedVelCloseRate;
                double netCloseSpeed = b.observedInWater
                    ? Math.min(b.targetRadialVelEma, laggedVelCloseRate)
                    : Math.max(b.targetRadialVelEma, laggedVelCloseRate * 0.75);
                boolean recentExchange = (now - b.lastTrueHurtMeMs) <= 3_500L || (now - b.lastSelfDamageAtMs) <= 3_500L;
                if (recentExchange || b.targetRadialVelEma >= 0.8) {
                    b.topoImpedanceSec *= Math.exp(-dtActSec / 0.6);
                    if (b.topoImpedanceSec < 0.05) b.topoImpedanceSec = 0.0;
                }
                b.engagementActivity = updateEngagementActivity(b.engagementActivity, netCloseSpeed, aimingRanged, recentExchange, dtActSec);
                b.lastActivityDist = curDist3d;
                b.lastActivityUpdateMs = now;
                boolean holdingAxe = !faintParticleOnly && main.getItem() instanceof AxeItem;
                boolean raisingShield = !faintParticleOnly
                    && (le.isBlocking() || (le.isUsingItem() && le.getUseItem().getItem() instanceof ShieldItem));
                b.observedHasOffhandShield = !faintParticleOnly
                    && (le.getOffhandItem().getItem() instanceof ShieldItem || main.getItem() instanceof ShieldItem);
                if (raisingShield) {
                    b.lastShieldRaisedMs = now;
                    // If opponent visibly raised shield again, disable window clearly ended
                    b.observedShieldDisabledUntilMs = 0L;
                }

                // Track opponent Bow OR Trident draw phase for timed pre-release dodge/shield flash,
                // and distinguish preloaded Crossbow so Trident Drowned no longer traps shield in permanent bowPhase==0!
                ItemStack off = faintParticleOnly ? ItemStack.EMPTY : le.getOffhandItem();
                boolean drawingChargedRanged = !faintParticleOnly && le.isUsingItem()
                    && (main.getItem() instanceof BowItem || off.getItem() instanceof BowItem
                        || main.getItem() instanceof TridentItem || off.getItem() instanceof TridentItem);
                if (drawingChargedRanged) {
                    b.habits.estimatedBowDrawTicks = Math.min(40, b.habits.estimatedBowDrawTicks + 2);
                } else {
                    b.habits.estimatedBowDrawTicks = 0;
                }
                b.habits.observedPreloadedCrossbow = !faintParticleOnly && isHoldingChargedCrossbow(main, off);

                if (aimingRanged) {
                    if (!b.habits.prevAimingRanged || now - b.habits.lastAimEventMs >= CUE_KEEPALIVE_MS) {
                        perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_AIM_RANGED, b.uuid, observedPos, frontal, 1.0f, now);
                        b.habits.lastAimEventMs = now;
                    }
                } else if (b.habits.prevAimingRanged) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_STOP_RANGED, b.uuid, observedPos, frontal, 0.0f, now);
                    b.habits.lastAimEventMs = now;
                }
                if (holdingAxe) {
                    if (!b.habits.prevHeldAxe || now - b.habits.lastAxeEventMs >= CUE_KEEPALIVE_MS) {
                        perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_HOLD_AXE, b.uuid, observedPos, frontal, 1.0f, now);
                        b.habits.lastAxeEventMs = now;
                    }
                } else if (b.habits.prevHeldAxe) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_UNHOLD_AXE, b.uuid, observedPos, frontal, 0.0f, now);
                    b.habits.lastAxeEventMs = now;
                }
                if (raisingShield) {
                    if (!b.habits.prevRaisingShield || now - b.habits.lastShieldEventMs >= CUE_KEEPALIVE_MS) {
                        perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_RAISE_SHIELD, b.uuid, observedPos, frontal, 1.0f, now);
                        b.habits.lastShieldEventMs = now;
                    }
                } else if (b.habits.prevRaisingShield) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_LOWER_SHIELD, b.uuid, observedPos, frontal, 0.0f, now);
                    b.habits.lastShieldEventMs = now;
                }
                boolean observedSwing = !faintParticleOnly && le.swinging;
                if (observedSwing) {
                    if (!b.habits.prevSwinging || now - b.habits.lastSwingEventMs >= 250L) {
                        perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_SWING, b.uuid, observedPos, frontal, 1.0f, now);
                        b.habits.lastSwingEventMs = now;
                    }
                }
                b.habits.prevSwinging = observedSwing;

                updateOpponentProfile(bot, le, b, holdingAxe, raisingShield, aimingRanged);

                if (b.isPlayer && !faintParticleOnly) {
                    double dtSec = b.social.lastUpdateMs > 0L
                        ? Math.max(0.05, (now - b.social.lastUpdateMs) / 1000.0)
                        : 0.25;
                    boolean playerBusy = le.swinging || le.isUsingItem() || le.isCrouching();
                    b.social.updateVisualKinematics(
                        bot.getEyePosition(), bot.getDeltaMovement(),
                        le.getEyePosition(), le.getLookAngle(), b.lastVisibleVel,
                        playerBusy, dist, dtSec, now
                    );
                }

                if (b.isHostile() && dist <= 22.0) {
                    Vec3 look = le.getLookAngle();
                    Vec3 toBot = bot.getEyePosition().subtract(le.getEyePosition());
                    double len = toBot.length();
                    if (len > 0.2 && look.dot(toBot.scale(1.0 / len)) > 0.55) {
                        anyObservingMe = true;
                    }
                }
            } else {
                if (wasVis) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_EXIT_LOS, b.uuid, b.lastVisiblePos, frontal, 0.0f, now);
                    if (now - b.habits.lastEnterLosMs <= 2500L) {
                        b.habits.recordPeek(now);
                    }
                }
                if (nametagSeen) {
                    // Vanilla translucent nametag through terrain/walls: reveals coarse direction/presence, NOT exact velocity or attack line!
                    b.nametagSeenNow = true;
                    witnessedPlayersMs.put(b.uuid, now);
                    if (homesteadManager != null) homesteadManager.recordWitnessedVisitorIfNearBase((ServerPlayer) le);
                    b.lastKnownPos = le.position();
                    b.laggedPos = b.laggedPos.scale(0.80).add(le.position().scale(0.20));
                    b.uncertaintyRadius = 2.0;
                    b.lastObservedMs = now;
                } else if (audioClue) {
                    // Imprecise acoustic sound circle on same floor (no velocity vector, triggers early-warning head turn!)
                    double jitterX = (bot.getRandom().nextDouble() - 0.5) * 2.4;
                    double jitterZ = (bot.getRandom().nextDouble() - 0.5) * 2.4;
                    b.lastKnownPos = le.position().add(jitterX, 0.0, jitterZ);
                    b.velocityHint = Vec3.ZERO;
                    b.uncertaintyRadius = 3.2;
                    b.lastObservedMs = Math.max(b.lastObservedMs, now - 1200L);
                    if (isEnemyMob && alertLookTarget == null) {
                        alertLookTarget = b.lastKnownPos.add(0, 1.0, 0);
                        alertLookExpireMs = now + 1_600L;
                    }
                }
            }

            // NEVER promote an unseen mob behind walls/floors to active hostility! Must be seen first!
            if (le.getUUID().equals(explicitAttackUuid)) {
                b.hostility = 1.0;
                b.highUrgency = true;
            } else if (canSee && isEnemyMob && huntMode == AgentBlackboard.HuntMode.HOSTILES && dist <= 16.0) {
                b.hostility = Math.max(b.hostility, 0.85);
            } else if (canSee && inHuntTypes && dist <= 18.0) {
                b.hostility = Math.max(b.hostility, 0.70);
            }
        }

        double totalHostilePower = 0.0;
        double blindHostilePower = 0.0;
        detourIgnoredTargets.entrySet().removeIf(e -> e.getValue() < now);
        witnessedPlayersMs.entrySet().removeIf(e -> now - e.getValue() > 120_000L);

        List<UUID> toRemove = new ArrayList<>();
        for (EntityBelief b : beliefs.values()) {
            b.settleExpiredPendingShot(now);
            long unseenMs = now - b.lastObservedMs;
            if (!b.visibleNow) {
                b.uncertaintyRadius = Math.min(14.0, 0.8 + (unseenMs / 1000.0) * 1.5);
            }
            Entity live = level.getEntity(b.uuid);
            boolean chunkLoaded = level.hasChunkAt(BlockPos.containing(b.lastKnownPos));
            boolean deadOrDiscarded = (live != null && !live.isAlive()) || (!b.isPlayer && live == null && chunkLoaded);
            if (deadOrDiscarded) {
                // Player-symmetric death verification: only instantly confirm death & ranged hit when visually seen
                // (or when directly inspecting the empty lastKnownPos in clear LOS); never wallhack-confirm behind walls!
                Vec3 checkSpot = b.lastKnownPos.add(0.0, 0.7, 0.0);
                boolean canVisuallyVerifySpot = b.visibleNow
                    || (bot.position().distanceToSqr(checkSpot) <= 26.0 * 26.0
                        && SubjectiveWorldView.classifyVisionCone(bot, checkSpot) > 0
                        && SubjectiveWorldView.hasTrueVisualLine(bot, checkSpot));
                if (canVisuallyVerifySpot) {
                    if (b.pendingShotVerifyUntilMs > 0L) {
                        b.confirmRangedHit(now);
                    }
                    confirmedDefeatedMs.put(b.name.toLowerCase(), now);
                    if (b.archetype != null && !b.archetype.isBlank()) {
                        confirmedDefeatedMs.put(b.archetype.toLowerCase(), now);
                    }
                    AgentTelemetryProbe.record("BELIEF", "PURGE_GONE_VERIFIED", 500L, "entity=" + b.name);
                    toRemove.add(b.uuid);
                    continue;
                }
            }
            confirmedDefeatedMs.entrySet().removeIf(e -> now - e.getValue() > 60_000L);
            // Occlusion-Shadow Propagation: seeing empty air at the last corner does NOT mean the opponent
            // vanished — shift probability mass forward into the occluded shadow behind the corner!
            if (!b.visibleNow && (now - b.lastVisibleMs) > 650L) {
                Vec3 checkPt = b.lastKnownPos.add(0.0, 0.7, 0.0);
                if (bot.position().distanceToSqr(checkPt) <= 20.0 * 20.0
                    && SubjectiveWorldView.classifyVisionCone(bot, checkPt) >= 2
                    && SubjectiveWorldView.hasTrueVisualLine(bot, checkPt)) {
                    Vec3 pushDir = b.lastVisibleVel.horizontalDistanceSqr() > 0.0025
                        ? new Vec3(b.lastVisibleVel.x, 0.0, b.lastVisibleVel.z).normalize()
                        : b.lastKnownPos.subtract(bot.position()).multiply(1.0, 0.0, 1.0);
                    if (pushDir.horizontalDistanceSqr() > 0.01) {
                        b.lastKnownPos = b.lastKnownPos.add(pushDir.normalize().scale(2.8));
                    }
                    b.lastObservedMs -= 700L;
                    unseenMs = now - b.lastObservedMs;
                }
            }
            if (b.isPlayer && !b.uuid.equals(explicitAttackUuid)) {
                long hitAge = now - b.lastDamagedMeMs;
                if (b.visibleNow && live instanceof ServerPlayer sp && sp.isCrouching() && hitAge > 4_000L && b.hostility > 0.0) {
                    b.hostility = Math.max(-0.35, b.hostility - 0.08);
                    if (b.hostility < HOSTILITY_AGGRO_THRESHOLD) b.highUrgency = false;
                } else if (hitAge > 12_000L && b.hostility > -0.35) {
                    b.hostility = Math.max(-0.35, b.hostility - 0.015);
                    if (b.hostility < HOSTILITY_AGGRO_THRESHOLD) b.highUrgency = false;
                }
            } else if (!b.isPlayer && !b.uuid.equals(explicitAttackUuid) && b.hostility > 0.0) {
                // Smoothly release non-explicit PvE hostility when a stranded mob has proven unreachable for >12s
                long hitAge = now - Math.max(b.lastTrueHurtMeMs, b.lastSelfDamageAtMs);
                if (hitAge > 12_000L && computeEffectiveThreatReachability(bot, b, now) < 0.14) {
                    b.hostility = Math.max(0.0, b.hostility - 0.035);
                    if (b.hostility < HOSTILITY_AGGRO_THRESHOLD) b.highUrgency = false;
                }
            }
            long keepMs = b.uuid.equals(followUuid) ? 60_000L : 14_000L;
            if (unseenMs > keepMs) {
                toRemove.add(b.uuid);
                continue;
            }
            if (b.isHostile()) {
                double pr = b.powerRating();
                totalHostilePower += pr;
                if (!b.visibleNow) blindHostilePower += pr;
            }
        }
        for (UUID id : toRemove) {
            beliefs.remove(id);
            perceptionQueue.prune(id);
        }

        this.blindRatio = totalHostilePower > 0.01 ? (blindHostilePower / totalHostilePower) : 0.0;
        this.wasObservedPrev = this.amIObserved;
        this.amIObserved = anyObservingMe;
        this.justBrokeLos = this.wasObservedPrev && !this.amIObserved;
    }

    /**
     * Purely visual (zero X-Ray) lookup of a currently visible real player standing within pickup radius
     * of a harvest drop spot, used for causal harvest-poaching attribution.
     */
    @Nullable
    public EntityBelief findVisiblePlayerNearHarvest(Vec3 harvestCenter, double maxDist) {
        double maxSq = maxDist * maxDist;
        EntityBelief closest = null;
        double bestSq = Double.POSITIVE_INFINITY;
        for (EntityBelief b : beliefs.values()) {
            if (!b.isPlayer || !b.visibleNow) continue;
            double dSq = b.lastKnownPos.distanceToSqr(harvestCenter);
            if (dSq <= maxSq && dSq < bestSq) {
                bestSq = dSq;
                closest = b;
            }
        }
        return closest;
    }

    /** Returns true if any currently visible player near {@code pos} has active harvest-poach suspicion. */
    @Nullable
    public EntityBelief findActivePoacherNear(Vec3 pos, double radius) {
        double rSq = radius * radius;
        for (EntityBelief b : beliefs.values()) {
            if (!b.isPlayer || !b.visibleNow || !b.social.isActivePoacher()) continue;
            if (b.lastKnownPos.distanceToSqr(pos) <= rSq) {
                return b;
            }
        }
        return null;
    }

    private void updateOpponentProfile(
        AgentPlayer bot, LivingEntity le, EntityBelief b,
        boolean holdingAxe, boolean raisingShield, boolean aimingRanged
    ) {
        OpponentProfile h = b.habits;
        double alpha = h.samples < 20 ? 0.12 : 0.04;
        h.shieldRate = h.shieldRate * (1.0 - alpha) + (raisingShield ? alpha : 0.0);
        h.rangedRate = h.rangedRate * (1.0 - alpha) + ((aimingRanged || b.observedRanged) ? alpha : 0.0);
        double axeSwapped = (holdingAxe && !h.prevHeldAxe) ? 1.0 : 0.0;
        h.axeSwapFreq = h.axeSwapFreq * (1.0 - alpha) + axeSwapped * alpha;

        Vec3 toEnemy = b.laggedPos.subtract(bot.position());
        if (toEnemy.horizontalDistanceSqr() > 0.5) {
            Vec3 fwd = new Vec3(toEnemy.x, 0.0, toEnemy.z).normalize();
            Vec3 leftOfBot = new Vec3(-fwd.z, 0.0, fwd.x);
            double latVel = b.laggedVel.dot(leftOfBot);
            if (Math.abs(latVel) > 0.04) {
                h.strafeLeftBias = h.strafeLeftBias * 0.94 + (latVel > 0 ? 0.06 : 0.0);
            }
        }
        h.prevHeldAxe = holdingAxe;
        h.prevRaisingShield = raisingShield;
        h.prevAimingRanged = aimingRanged;
        h.samples = Math.min(10000, h.samples + 1);
    }

    private static boolean isHoldingChargedCrossbow(ItemStack main, ItemStack off) {
        for (ItemStack st : new ItemStack[]{ main, off }) {
            if (st.getItem() instanceof CrossbowItem) {
                ChargedProjectiles cp = st.get(DataComponents.CHARGED_PROJECTILES);
                if (cp != null && !cp.isEmpty()) return true;
            }
        }
        return false;
    }

    private static boolean isAimingRanged(LivingEntity le) {
        ItemStack main = le.getMainHandItem();
        ItemStack off = le.getOffhandItem();
        if (le.isUsingItem() && (main.getItem() instanceof BowItem || off.getItem() instanceof BowItem
            || main.getItem() instanceof TridentItem || off.getItem() instanceof TridentItem)) {
            return true;
        }
        return isHoldingChargedCrossbow(main, off);
    }

    /**
     * Pure continuous exponential relaxation for empirical engagement activity a_interact in [0.02, 1.0]:
     * Uses smooth logistic drive on target-only radial closing velocity (eliminating binary wobble ratchets),
     * charging fast (tau=0.5s) on genuine closing/ranged aim/damage exchange and decaying smoothly (tau=5.5s)
     * down to 0.02 when stranded on pillars or swept away by water.
     */
    public static double updateEngagementActivity(
        double prevActivity, double netCloseSpeedBlocksPerSec, boolean aimingRanged, boolean recentExchange, double dtSec
    ) {
        double dt = Math.max(0.01, Math.min(2.0, dtSec));
        double velDrive = UtilityCurves.logistic(netCloseSpeedBlocksPerSec, 0.65, 6.0);
        double target = (recentExchange || aimingRanged) ? 1.0 : Math.max(0.02, velDrive);
        double tau = target > prevActivity ? 0.50 : 5.50;
        double next = target + (prevActivity - target) * Math.exp(-dt / tau);
        return Math.max(0.02, UtilityCurves.clamp01(next));
    }

    /** Exponential social-cue habituation cooldown: 60s -> 120s -> 240s -> 480s -> 600s cap. */
    static long computeSocialHabituationCooldownMs(double habituationLevel, long baseMs, long maxMs) {
        double exp = Math.min(4.0, Math.floor(Math.max(0.0, habituationLevel)));
        long scaled = (long) (baseMs * Math.pow(2.0, exp));
        return Math.min(maxMs, Math.max(baseMs, scaled));
    }

    private static int cueSeverityRank(String cueKind) {
        if ("trailing".equals(cueKind)) return 2;
        if ("close_stare".equals(cueKind)) return 1;
        return 0; // distant_watch
    }

    /** Resets passive-observation habituation when a player genuinely interacts (chat, damage, trade). */
    public void notifySocialInteraction(@Nullable UUID playerUuid) {
        if (playerUuid == null) return;
        SocialHabituation sh = socialHabituations.get(playerUuid);
        if (sh != null) {
            sh.level = 0.0;
            sh.distantWatchEpisodes = 0;
            sh.lastEmitDist = Double.POSITIVE_INFINITY;
        }
    }

    /**
     * Stateful social-cue habituation gate: prevents 21x repetitive stare/trailing LLM storms when a player
     * observes from a ravine ledge while preserving immediate responsiveness to genuine approach or escalation!
     */
    public boolean canEmitSocialCue(UUID playerUuid, String cueKind, double dist, long nowMs) {
        SocialHabituation sh = socialHabituations.computeIfAbsent(playerUuid, k -> new SocialHabituation());
        if (sh.lastEmitMs > 0L) {
            long silentMs = Math.max(0L, nowMs - sh.lastEmitMs);
            if (silentMs > 0L) {
                // Smooth 10-minute habituation half-life during sustained silence
                sh.level *= Math.pow(0.5, silentMs / 600_000.0);
                if (silentMs >= 600_000L) {
                    sh.distantWatchEpisodes = 0;
                }
            }
            boolean escalated = cueSeverityRank(cueKind) > cueSeverityRank(sh.lastCueKind);
            boolean approached = Double.isFinite(sh.lastEmitDist) && dist < sh.lastEmitDist - 4.0;
            if (escalated || approached) {
                sh.level = Math.max(0.0, sh.level - 1.5);
            }
            if ("distant_watch".equals(cueKind) && sh.distantWatchEpisodes >= 1 && !approached) {
                return false;
            }
            long cdMs = computeSocialHabituationCooldownMs(sh.level, 60_000L, 600_000L);
            if (!escalated && (nowMs - sh.lastEmitMs) < cdMs) {
                return false;
            }
        }
        sh.lastEmitMs = nowMs;
        sh.lastEmitDist = dist;
        sh.lastCueKind = cueKind;
        sh.level = Math.min(5.0, sh.level + 1.0);
        if ("distant_watch".equals(cueKind)) {
            sh.distantWatchEpisodes++;
        }
        return true;
    }

    /** Backward-compatible 10-arg overload (still-water default). */
    public static double computeEffectiveThreatReachability(
        double dist3d,
        double botY,
        double targetY,
        boolean botInWater,
        boolean targetInWater,
        boolean hasPhysicalAttackLine,
        boolean imminentExplosive,
        double enemyReach,
        double capabilityManifold,
        double engagementActivity
    ) {
        return computeEffectiveThreatReachability(
            dist3d, botY, targetY, botInWater, targetInWater, false, 0.0,
            hasPhysicalAttackLine, imminentExplosive, enemyReach, capabilityManifold, engagementActivity,
            0.0, 0.0
        );
    }

    /** Backward-compatible 12-arg overload (zero impedance/stalemate default). */
    public static double computeEffectiveThreatReachability(
        double dist3d,
        double botY,
        double targetY,
        boolean botInWater,
        boolean targetInWater,
        boolean targetInFlowingWater,
        double radialClosingSpeed,
        boolean hasPhysicalAttackLine,
        boolean imminentExplosive,
        double enemyReach,
        double capabilityManifold,
        double engagementActivity
    ) {
        return computeEffectiveThreatReachability(
            dist3d, botY, targetY, botInWater, targetInWater, targetInFlowingWater, radialClosingSpeed,
            hasPhysicalAttackLine, imminentExplosive, enemyReach, capabilityManifold, engagementActivity,
            0.0, 0.0
        );
    }

    /**
     * Unified Continuous Effective Threat Reachability R_eff(e) in [0, 1]:
     * - Inside-envelope immediate threat I_in: never discounted (protects point-blank attackers & swelling Creepers!).
     * - Symmetric 3D vertical separation barrier: discounts BOTH below-bot pits (dy_down) AND across-chasm perched
     *   melee mobs above bot (dy_up coupled with horizontal gap d_h, keeping adjacent 1-2m stair foes lethal!).
     * - Closed-loop topological path-impedance F_topo and PvE stalemate damping F_stale break 14-minute ravine standoffs.
     * - Players (cap >= 0.99) retain full 1.0 reachability.
     */
    public static double computeEffectiveThreatReachability(
        double dist3d,
        double botY,
        double targetY,
        boolean botInWater,
        boolean targetInWater,
        boolean targetInFlowingWater,
        double radialClosingSpeed,
        boolean hasPhysicalAttackLine,
        boolean imminentExplosive,
        double enemyReach,
        double capabilityManifold,
        double engagementActivity,
        double topoImpedanceSec,
        double pveStalemateSec
    ) {
        double insideEnvelope = 0.0;
        if (imminentExplosive && dist3d <= 6.5) {
            insideEnvelope = 1.0;
        } else if (hasPhysicalAttackLine) {
            insideEnvelope = UtilityCurves.logistic(dist3d, Math.max(1.8, enemyReach), -5.0);
        }

        double dy = targetY - botY;
        double climbGapDown = Math.max(0.0, -dy);
        double upwardGap = Math.max(0.0, dy);
        double horizDist = Math.sqrt(Math.max(0.0, dist3d * dist3d - dy * dy));
        double gUp = Math.max(0.0, upwardGap - 1.25) * UtilityCurves.logistic(horizDist, 2.8, 0.9)
            + 0.65 * Math.max(0.0, upwardGap - 3.2);
        double verticalFactor = Math.exp(-0.55 * Math.max(0.0, climbGapDown - 1.0) - 0.38 * gUp);

        double waterBarrier;
        if (targetInWater && !botInWater) {
            waterBarrier = (targetInFlowingWater && radialClosingSpeed <= 0.05) ? 0.18 : 0.35;
        } else {
            waterBarrier = 1.0;
        }
        double topoFactor = 0.05 + 0.95 * Math.exp(-Math.max(0.0, topoImpedanceSec) / 4.5);
        double rTerrain = UtilityCurves.clamp01(verticalFactor * waterBarrier * topoFactor);

        double cap = UtilityCurves.clamp01(capabilityManifold);
        double effectiveCap = cap;
        if (cap > 0.0 && cap < 0.89) {
            double sinUp = climbGapDown / Math.max(1.0, dist3d);
            double uphillFactor = Math.exp(-1.10 * Math.max(0.0, sinUp - 0.35));
            double rangeFactor = Math.exp(-0.045 * Math.max(0.0, dist3d - 14.0));
            double flowFactor = (targetInFlowingWater && !botInWater) ? 0.55 : 1.0;
            effectiveCap = UtilityCurves.clamp01(cap * uphillFactor * rangeFactor * flowFactor);
        }

        double act = Math.max(0.02, UtilityCurves.clamp01(engagementActivity));
        double staleFactor = 0.15 + 0.85 * Math.exp(-Math.max(0.0, pveStalemateSec - 6.0) / 8.0);
        double rEffTerrain = effectiveCap + (1.0 - effectiveCap) * rTerrain;
        double externalReach = (cap >= 0.99) ? 1.0 : (rEffTerrain * act * staleFactor);

        return UtilityCurves.clamp01(Math.max(insideEnvelope, externalReach));
    }

    /** Convenience overload computing R_eff(e) for a live perceived target entity. */
    public static double computeEffectiveThreatReachability(
        AgentPlayer bot, LivingEntity target, @Nullable EntityBelief belief, boolean hasPhysicalAttackLine
    ) {
        if (bot == null || target == null) return 0.0;
        double dist3d = bot.getController().distanceToHitbox(target);
        ThreatProfile prof = belief != null ? belief.profile : ThreatProfile.infer(target);
        boolean hasRangedLos = (belief != null ? belief.visibleNow : true) && hasPhysicalAttackLine;
        double cap = prof.capabilityManifold(hasRangedLos);
        boolean boom = prof.isImminentExplosion(target);
        double act = belief != null ? belief.engagementActivity : 1.0;
        boolean inFlow = belief != null
            ? belief.observedInFlowingWater
            : (target.isInWater() && bot.serverLevel().getFluidState(target.blockPosition())
                .getFlow(bot.serverLevel(), target.blockPosition()).lengthSqr() > 0.04);
        Vec3 toBot = bot.position().subtract(target.position());
        double radialClose = (belief != null && toBot.lengthSqr() > 0.04)
            ? belief.laggedVel.dot(toBot.normalize()) * 20.0
            : 0.0;
        double topoImp = belief != null ? belief.topoImpedanceSec : 0.0;
        double pveStale = belief != null ? belief.pveStalemateSec : 0.0;
        double rEff = computeEffectiveThreatReachability(
            dist3d, bot.getY(), target.getY(), bot.isInWater(), target.isInWater(), inFlow, radialClose,
            hasPhysicalAttackLine, boom, prof.effectiveReach(), cap, act, topoImp, pveStale
        );
        if (belief != null && (System.currentTimeMillis() - belief.lastTrueHurtMeMs) <= 4_000L) {
            rEff = Math.max(rEff, 0.85);
        }
        return rEff;
    }

    /** Convenience overload computing R_eff(e) directly from an EntityBelief (used by Danger Ring). */
    public static double computeEffectiveThreatReachability(
        AgentPlayer bot, EntityBelief b, long nowMs
    ) {
        if (bot == null || b == null) return 0.0;
        Vec3 pos = b.predictedPos(nowMs);
        double dist3d = bot.position().distanceTo(pos);
        double cap = b.profile.capabilityManifold(b.visibleNow);
        Vec3 toBot = bot.position().subtract(pos);
        double radialClose = toBot.lengthSqr() > 0.04 ? b.laggedVel.dot(toBot.normalize()) * 20.0 : 0.0;
        double rEff = computeEffectiveThreatReachability(
            dist3d, bot.getY(), pos.y, bot.isInWater(), b.observedInWater, b.observedInFlowingWater, radialClose,
            b.visibleNow, false, b.profile.effectiveReach(), cap, b.engagementActivity,
            b.topoImpedanceSec, b.pveStalemateSec
        );
        if ((nowMs - b.lastTrueHurtMeMs) <= 4_000L) {
            rEff = Math.max(rEff, 0.85);
        }
        return rEff;
    }

    /**
     * Deterministic time-bucketed particle-cloud observation jitter for faint-particle-only invisible entities:
     * prevents leaking exact sub-block coordinates while drifting smoothly (~0.45s coherence) within radius {@code sigma}.
     */
    static Vec3 perturbParticleObservation(Vec3 truePos, UUID uuid, long nowMs, double sigma) {
        if (sigma <= 1e-6) return truePos;
        long bucket = nowMs / 450L;
        long h1 = uuid.getMostSignificantBits() ^ (bucket * 0x9E3779B97F4A7C15L);
        h1 = (h1 ^ (h1 >>> 30)) * 0xBF58476D1CE4E5B9L;
        long h2 = uuid.getLeastSignificantBits() ^ (bucket * 0xC2B2AE3D27D4EB4FL);
        h2 = (h2 ^ (h2 >>> 27)) * 0x94D049BB133111EBL;
        double angle = ((h1 & 0xFFFFL) / 65536.0) * Math.PI * 2.0;
        double rad = Math.sqrt(((h2 & 0xFFFFL) / 65536.0)) * sigma;
        double dy = ((((h2 >>> 16) & 0xFFFFL) / 65536.0) - 0.5) * 0.5 * sigma;
        return new Vec3(
            truePos.x + Math.cos(angle) * rad,
            truePos.y + dy,
            truePos.z + Math.sin(angle) * rad
        );
    }

    private EntityBelief getOrCreateBelief(AgentPlayer bot, LivingEntity le, long now) {
        return getOrCreateBelief(bot, le, now, le.position(), false);
    }

    private EntityBelief getOrCreateBelief(
        AgentPlayer bot, LivingEntity le, long now, Vec3 initialPos, boolean faintParticleOnly
    ) {
        return beliefs.computeIfAbsent(le.getUUID(), id -> {
            String arch = BuiltInRegistries.ENTITY_TYPE.getKey(le.getType()).getPath();
            boolean isPlayer = le instanceof ServerPlayer;
            EntityBelief b = new EntityBelief(id, le.getName().getString(), arch, isPlayer, initialPos);
            b.lastObservedMs = now;
            b.profile = ThreatProfile.infer(le);
            if (isPlayer) {
                b.baseArchetype = 2.2;
                b.hostility = -0.35;
                b.historyMod = playerHistoryMods.getOrDefault(b.name.toLowerCase(), 1.0);
                double[] prior = playerHabitPriors.get(b.name.toLowerCase());
                if (prior != null) applyHabitPrior(b.habits, prior);
            } else {
                b.baseArchetype = b.profile.basePowerRating();
                if (b.profile.explosive()) {
                    b.hostility = 0.85;
                } else if (le instanceof Enemy) {
                    b.hostility = (le instanceof Mob m && m.getTarget() == bot) ? 1.0 : 0.5;
                } else {
                    b.hostility = 0.0;
                }
            }
            if (faintParticleOnly) {
                b.gearScore = 1.0;
                b.observedArmorTier = 0;
            } else {
                b.gearScore = estimateObservableGearScore(le);
                b.observedArmorTier = estimateObservableArmorTier(le);
            }
            return b;
        });
    }

    private static int estimateObservableArmorTier(LivingEntity le) {
        int tier = 0;
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            ItemStack arm = le.getItemBySlot(slot);
            if (!arm.isEmpty() && arm.getItem() instanceof ArmorItem) {
                String id = BuiltInRegistries.ITEM.getKey(arm.getItem()).getPath();
                if (id.contains("netherite") || id.contains("diamond")) tier += 1;
            }
        }
        return tier;
    }

    private static double estimateObservableGearScore(LivingEntity le) {
        double score = 1.0;
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            ItemStack arm = le.getItemBySlot(slot);
            if (!arm.isEmpty() && arm.getItem() instanceof ArmorItem) {
                String id = BuiltInRegistries.ITEM.getKey(arm.getItem()).getPath();
                if (id.contains("netherite")) score += 0.25;
                else if (id.contains("diamond")) score += 0.20;
                else if (id.contains("iron")) score += 0.12;
                else score += 0.06;
                if (!arm.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty()) {
                    score += 0.08;
                }
            }
        }
        ItemStack main = le.getMainHandItem();
        if (!main.isEmpty()) {
            String id = BuiltInRegistries.ITEM.getKey(main.getItem()).getPath();
            if (id.contains("netherite") || id.contains("trident") || id.contains("mace")) score += 0.25;
            else if (id.contains("diamond") || id.contains("bow") || id.contains("crossbow")) score += 0.15;
            if (!main.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty()) {
                score += 0.10;
            }
        }
        return score;
    }
}
