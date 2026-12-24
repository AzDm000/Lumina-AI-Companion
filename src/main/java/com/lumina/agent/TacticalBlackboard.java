package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared Squad/Faction TacticalBlackboard (Single Source of Truth for entity beliefs):
 * - Unifies PvP players and PvE mobs into EntityBelief (Phantom Targets + velocity extrapolation).
 * - Maintains continuous hostility [-1.0, +1.0] with proper previous-timestamp damage check.
 * - Symmetric information: estimates opponent HP band strictly from OBSERVED damage (hurtTime + own hits),
 *   NEVER peeking le.getHealth()!
 * - Uses capability-driven ThreatProfile (no scattered instanceof IronGolem / Skeleton / Creeper).
 * - Maintains online sliding-window Opponent Profile (shieldRate, rangedRate, axeSwapFreq, strafeLeftBias).
 * - Feeds observable combat events through PerceptionQueue (120-180ms frontal / 250-380ms blind).
 */
public final class TacticalBlackboard {

    public static final double HOSTILITY_AGGRO_THRESHOLD = 0.60;

    /** Online sliding-window habit stats per opponent (updated only when visible). */
    public static final class OpponentProfile {
        public double shieldRate = 0.0;      // EMA [0,1] of ticks spent raising shield
        public double rangedRate = 0.0;      // EMA [0,1] of ticks holding/aiming ranged
        public double axeSwapFreq = 0.0;     // EMA [0,1] rate of switching to an axe
        public double strafeLeftBias = 0.5;  // EMA [0,1] (>0.5 favors circling left relative to bot)
        public boolean prevHeldAxe = false;
        public boolean prevBlocking = false;
        public boolean prevAimingRanged = false;
        public int samples = 0;

        public String toCompactSummary() {
            return String.format("shield=%.2f,ranged=%.2f,axe=%.2f,strafeL=%.2f",
                shieldRate, rangedRate, axeSwapFreq, strafeLeftBias);
        }
    }

    public static final class EntityBelief {
        public final UUID uuid;
        public String name;
        public String archetype;
        public boolean isPlayer;
        public Vec3 lastKnownPos;
        public Vec3 velocityHint = Vec3.ZERO;
        public double uncertaintyRadius = 0.0;
        public String observedHeldItem = "";
        public boolean observedRanged = false;
        public double baseArchetype = 1.0;
        public double gearScore = 1.0;
        public double historyMod = 1.0;
        public double hostility = 0.0;
        public boolean visibleNow = false;
        public boolean highUrgency = false;
        public long lastObservedMs = 0L;
        public long lastDamagedMeMs = 0L;
        public long lastHitTimeMs = 0L; // Tracks when bot or observer saw hurtTime>0

        // Symmetric health estimation (NO direct le.getHealth() reads!)
        public double observedDamageTaken = 0.0;
        public int observedArmorTier = 0;   // 0..4 visually inferred
        public boolean observedAbsorptionHint = false;
        public int prevHurtTime = 0;
        public long lastSelfDamageAtMs = 0L;

        // Capability-driven threat profile & opponent habit stats
        public ThreatProfile profile = new ThreatProfile(2.5, false, 0.35, 0.4, 0.23, false);
        public final OpponentProfile habits = new OpponentProfile();

        public EntityBelief(UUID uuid, String name, String archetype, boolean isPlayer, Vec3 pos) {
            this.uuid = uuid;
            this.name = name;
            this.archetype = archetype;
            this.isPlayer = isPlayer;
            this.lastKnownPos = pos;
        }

        public double powerRating() {
            return baseArchetype * gearScore * historyMod;
        }

        public boolean isHostile() {
            return hostility >= HOSTILITY_AGGRO_THRESHOLD;
        }

        /** Normalized belief confidence [0, 1] fading from 1.5s to 8.0s after losing sight. */
        public double confidence(long nowMs) {
            if (visibleNow) return 1.0;
            double lostSec = (nowMs - lastObservedMs) / 1000.0;
            if (lostSec <= 1.5) return 1.0;
            if (lostSec >= 8.0) return 0.0;
            return 1.0 - ((lostSec - 1.5) / 6.5);
        }

        /** Estimated max effective HP based strictly on archetype baseline + armor mitigation (no peeking!). */
        public double estimatedHpRatio() {
            double effectivePool = isPlayer ? (20.0 + observedArmorTier * 3.5 + (observedAbsorptionHint ? 4.0 : 0.0)) : 20.0;
            double estRem = Math.max(0.0, effectivePool - observedDamageTaken);
            return UtilityCurves.clamp01(estRem / effectivePool);
        }

        /** Fuzzy band exposed to LLM / stance evaluator: "healthy" / "hurt" / "critical". */
        public String estimatedHpBand() {
            double r = estimatedHpRatio();
            if (r >= 0.65) return "healthy";
            if (r >= 0.30) return "hurt";
            return "critical";
        }

        public Vec3 predictedPos(long nowMs) {
            if (visibleNow) return lastKnownPos;
            double lostSec = Math.min(1.5, (nowMs - lastObservedMs) / 1000.0);
            return lastKnownPos.add(velocityHint.x * lostSec * 12.0, 0.0, velocityHint.z * lostSec * 12.0);
        }

        public Vec3 virtualExtrapolatedPos(long nowMs) {
            if (visibleNow) return lastKnownPos;
            double lostSec = (nowMs - lastObservedMs) / 1000.0;
            if (lostSec <= 2.0 && velocityHint.horizontalDistanceSqr() > 0.001) {
                double extrapTicks = Math.min(lostSec, 1.2) * 20.0 * 0.6;
                return lastKnownPos.add(velocityHint.x * extrapTicks, 0.0, velocityHint.z * extrapTicks);
            }
            return lastKnownPos;
        }
    }

    // Zero-overhead multi-AI reservation stubs
    public static final class SquadReservations {
        public final List<Vec3> firingLanes = Collections.emptyList();
        public final Map<UUID, UUID> frontlineTokens = Collections.emptyMap();
        public final List<UUID> distressSignals = Collections.emptyList();
    }

    private final Map<UUID, EntityBelief> beliefs = new ConcurrentHashMap<>();
    private final Map<String, Double> playerHistoryMods = new ConcurrentHashMap<>();
    private final Map<UUID, Long> detourIgnoredTargets = new ConcurrentHashMap<>();
    public final PerceptionQueue perceptionQueue = new PerceptionQueue();
    public final SquadReservations reservations = new SquadReservations();

    // Derived tactical views
    private double blindRatio = 0.0;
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

    public double getBlindRatio() {
        return blindRatio;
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
        detourIgnoredTargets.clear();
        perceptionQueue.clear();
        blindRatio = 0.0;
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

    public void recordPvpOutcome(String playerName, boolean botWon) {
        if (playerName == null || playerName.isBlank()) return;
        double cur = playerHistoryMods.getOrDefault(playerName.toLowerCase(), 1.0);
        double next = botWon ? (cur * 0.92) : (cur * 1.12);
        setPlayerHistoryMod(playerName, next);
    }

    /** Records damage dealt by the bot itself (symmetric observation of own attacks). */
    public void recordObservedSelfHit(UUID targetUuid, double estimatedDmg) {
        EntityBelief b = beliefs.get(targetUuid);
        if (b != null) {
            b.observedDamageTaken = Math.min(60.0, b.observedDamageTaken + Math.max(1.0, estimatedDmg));
            b.lastSelfDamageAtMs = System.currentTimeMillis();
        }
    }

    /** Registers indirect environmental threat attributed to a player (e.g. placed lava/dropped anvil). */
    public void markIndirectHostile(AgentPlayer bot, UUID playerUuid) {
        if (playerUuid == null) return;
        long now = System.currentTimeMillis();
        Entity e = bot.serverLevel().getEntity(playerUuid);
        if (e instanceof LivingEntity le) {
            EntityBelief b = getOrCreateBelief(bot, le, now);
            b.hostility = 1.0;
            b.highUrgency = true;
            b.lastDamagedMeMs = now;
        }
    }

    /** Refreshes active combat target timer so long duels never decay out mid-fight. */
    public void refreshActiveCombat(UUID targetUuid) {
        EntityBelief b = beliefs.get(targetUuid);
        if (b != null) {
            b.lastDamagedMeMs = System.currentTimeMillis();
            b.highUrgency = true;
        }
    }

    /**
     * Continuous Hostility update on damage:
     * FIXED P0 bug: reads prevDamagedMeMs BEFORE updating b.lastDamagedMeMs so consecutive-hit escalation works!
     */
    public boolean onDamagedBy(AgentPlayer bot, LivingEntity attacker, float amount, boolean isExplicitDuel) {
        long now = System.currentTimeMillis();
        EntityBelief b = getOrCreateBelief(bot, attacker, now);
        long prevDamagedMeMs = b.lastDamagedMeMs;
        b.lastDamagedMeMs = now;
        b.lastKnownPos = attacker.position();
        b.uncertaintyRadius = 0.0;

        // Feed damage event into perceptual latency queue
        boolean frontal = isFrontalToBot(bot, attacker.getEyePosition());
        perceptionQueue.observe(PerceptionQueue.EventType.TOOK_DAMAGE, attacker.getUUID(), attacker.position(), frontal, amount, now);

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

    public Vec3 consumeSidestepPulse() {
        if (System.currentTimeMillis() - lastSidestepPulseMs < 400L) {
            return sidestepPulseDir;
        }
        return Vec3.ZERO;
    }

    public static boolean isFrontalToBot(AgentPlayer bot, Vec3 targetEye) {
        Vec3 toEnemy = targetEye.subtract(bot.getEyePosition());
        double len = toEnemy.length();
        if (len < 0.05) return true;
        return bot.getLookAngle().dot(toEnemy.scale(1.0 / len)) > 0.35;
    }

    /**
     * Symmetric perception update (single authoritative world entity scan).
     * Never peeks enemy inventory or exact HP; pushes combat cues into PerceptionQueue.
     */
    public void tickSense(AgentPlayer bot, @Nullable UUID explicitAttackUuid, AgentBlackboard.HuntMode huntMode, Collection<String> huntTypes) {
        ServerLevel level = bot.serverLevel();
        long now = System.currentTimeMillis();

        // Drain events that finished perceptual delay
        perceptionQueue.drainReady(now);

        Map<UUID, Boolean> prevVisible = new java.util.HashMap<>();
        for (EntityBelief b : beliefs.values()) {
            prevVisible.put(b.uuid, b.visibleNow);
            b.visibleNow = false;
        }

        double scanRadius = explicitAttackUuid != null ? 64.0 : 48.0;
        List<LivingEntity> nearby = level.getEntitiesOfClass(
            LivingEntity.class, bot.getBoundingBox().inflate(scanRadius, 16.0, scanRadius),
            e -> e.isAlive() && e != bot
        );

        boolean anyObservingMe = false;

        for (LivingEntity le : nearby) {
            String arch = BuiltInRegistries.ENTITY_TYPE.getKey(le.getType()).getPath();
            boolean isEnemyMob = le instanceof Enemy;
            boolean isPlayer = le instanceof ServerPlayer;
            boolean inHuntTypes = huntTypes != null && huntTypes.contains(arch);
            boolean isTracked = beliefs.containsKey(le.getUUID()) || le.getUUID().equals(explicitAttackUuid);
            if (!isEnemyMob && !isPlayer && !inHuntTypes && !isTracked) continue;

            double dist = bot.distanceTo(le);
            if (!isPlayer && !isTracked && !inHuntTypes && dist > 24.0) continue;

            boolean canSee = bot.hasLineOfSight(le);
            boolean nametagVisible = isPlayer && !le.isCrouching() && !le.isInvisible()
                && (dist <= 32.0 || (canSee && dist <= 48.0));
            boolean audioClue = !canSee && dist <= 8.5 && !le.isCrouching()
                && (le.getDeltaMovement().horizontalDistanceSqr() > 0.002 || le.isUsingItem() || le.swinging);

            if (!canSee && !nametagVisible && !audioClue && !le.getUUID().equals(explicitAttackUuid)) continue;

            EntityBelief b = getOrCreateBelief(bot, le, now);
            boolean wasVis = Boolean.TRUE.equals(prevVisible.get(b.uuid));
            boolean frontal = isFrontalToBot(bot, le.getEyePosition());

            if (canSee) {
                b.visibleNow = true;
                b.lastKnownPos = le.position();
                b.velocityHint = le.getDeltaMovement();
                b.uncertaintyRadius = 0.0;
                b.lastObservedMs = now;
                b.profile = ThreatProfile.infer(le);
                b.baseArchetype = isPlayer ? 2.2 : b.profile.basePowerRating();
                b.gearScore = estimateObservableGearScore(le);
                b.observedArmorTier = estimateObservableArmorTier(le);
                b.observedAbsorptionHint = le.getAbsorptionAmount() > 0.5f; // golden hearts visual sheen on players
                ItemStack main = le.getMainHandItem();
                b.observedHeldItem = main.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(main.getItem()).getPath();
                b.observedRanged = b.profile.hasRanged();

                // Observe hurt flash (vanilla red hit animation) to accumulate symmetric observedDamageTaken
                if (le.hurtTime > 0 && b.prevHurtTime == 0 && (now - b.lastSelfDamageAtMs) > 250L) {
                    b.observedDamageTaken = Math.min(60.0, b.observedDamageTaken + 3.5);
                    b.lastHitTimeMs = now;
                }
                b.prevHurtTime = le.hurtTime;

                // Slowly decay estimated damage when enemy appears to heal/eat or after long pause out of hitstun
                if (le.isUsingItem() && le.getUseItem().has(DataComponents.FOOD)) {
                    b.observedDamageTaken = Math.max(0.0, b.observedDamageTaken - 0.15);
                } else if (now - b.lastHitTimeMs > 6_000L && now - b.lastSelfDamageAtMs > 6_000L) {
                    b.observedDamageTaken = Math.max(0.0, b.observedDamageTaken - 0.06);
                }

                // Feed combat cues into PerceptionQueue
                if (!wasVis) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_ENTER_LOS, b.uuid, le.position(), frontal, 1.0f, now);
                }
                boolean aimingRanged = isAimingRanged(le);
                boolean holdingAxe = main.getItem() instanceof AxeItem;
                boolean raisingShield = le.isBlocking() || (le.isUsingItem() && le.getUseItem().getItem() instanceof ShieldItem);

                if (aimingRanged) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_AIM_RANGED, b.uuid, le.position(), frontal, 1.0f, now);
                } else if (b.habits.prevAimingRanged) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_STOP_ACTION, b.uuid, le.position(), frontal, 0.0f, now);
                }
                if (holdingAxe) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_HOLD_AXE, b.uuid, le.position(), frontal, 1.0f, now);
                }
                if (raisingShield) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_RAISE_SHIELD, b.uuid, le.position(), frontal, 1.0f, now);
                }
                if (le.swinging) {
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_SWING, b.uuid, le.position(), frontal, 1.0f, now);
                }

                // Update sliding-window opponent habit profile (only on visible ticks!)
                updateOpponentProfile(bot, le, b, holdingAxe, raisingShield, aimingRanged);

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
                    perceptionQueue.observe(PerceptionQueue.EventType.ENEMY_EXIT_LOS, b.uuid, le.position(), frontal, 0.0f, now);
                }
                if (nametagVisible) {
                    b.lastKnownPos = le.position();
                    b.velocityHint = le.getDeltaMovement();
                    b.uncertaintyRadius = 1.2;
                    b.lastObservedMs = now;
                } else if (audioClue) {
                    b.lastKnownPos = le.position();
                    b.velocityHint = Vec3.ZERO;
                    b.uncertaintyRadius = Math.min(b.uncertaintyRadius, 3.0);
                    b.lastObservedMs = Math.max(b.lastObservedMs, now - 1500L);
                } else if (le.getUUID().equals(explicitAttackUuid)) {
                    // Track explicit duel target's general area without granting item peeking
                    b.lastKnownPos = le.position();
                    b.uncertaintyRadius = Math.min(b.uncertaintyRadius + 0.5, 4.0);
                    b.lastObservedMs = Math.max(b.lastObservedMs, now - 1200L);
                }
            }

            if (le.getUUID().equals(explicitAttackUuid)) {
                b.hostility = 1.0;
                b.highUrgency = true;
            } else if (isEnemyMob && huntMode == AgentBlackboard.HuntMode.HOSTILES && dist <= 16.0) {
                b.hostility = Math.max(b.hostility, 0.85);
            } else if (inHuntTypes && dist <= 18.0) {
                b.hostility = Math.max(b.hostility, 0.70);
            }
        }

        // Decay hostility, expand uncertainty, prune stale entries
        double totalHostilePower = 0.0;
        double blindHostilePower = 0.0;
        detourIgnoredTargets.entrySet().removeIf(e -> e.getValue() < now);

        List<UUID> toRemove = new ArrayList<>();
        for (EntityBelief b : beliefs.values()) {
            long unseenMs = now - b.lastObservedMs;
            if (!b.visibleNow) {
                b.uncertaintyRadius = Math.min(12.0, 0.6 + (unseenMs / 1000.0) * 1.4);
            }
            Entity live = level.getEntity(b.uuid);
            if (b.isPlayer && !b.uuid.equals(explicitAttackUuid)) {
                long hitAge = now - b.lastDamagedMeMs;
                if (live instanceof ServerPlayer sp && sp.isCrouching() && hitAge > 4_000L && b.hostility > 0.0) {
                    b.hostility = Math.max(-0.35, b.hostility - 0.08);
                    if (b.hostility < HOSTILITY_AGGRO_THRESHOLD) b.highUrgency = false;
                } else if (hitAge > 12_000L && b.hostility > -0.35) {
                    b.hostility = Math.max(-0.35, b.hostility - 0.015);
                    if (b.hostility < HOSTILITY_AGGRO_THRESHOLD) b.highUrgency = false;
                }
            }
            if (unseenMs > 12_000L || (live != null && !live.isAlive())) {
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

        // Lateral strafe bias relative to line-of-sight vector from bot -> enemy
        Vec3 toEnemy = le.position().subtract(bot.position());
        if (toEnemy.horizontalDistanceSqr() > 0.5) {
            Vec3 fwd = new Vec3(toEnemy.x, 0.0, toEnemy.z).normalize();
            Vec3 leftOfBot = new Vec3(-fwd.z, 0.0, fwd.x);
            double latVel = le.getDeltaMovement().dot(leftOfBot);
            if (Math.abs(latVel) > 0.04) {
                h.strafeLeftBias = h.strafeLeftBias * 0.94 + (latVel > 0 ? 0.06 : 0.0);
            }
        }
        h.prevHeldAxe = holdingAxe;
        h.prevBlocking = raisingShield;
        h.prevAimingRanged = aimingRanged;
        h.samples = Math.min(10000, h.samples + 1);
    }

    private static boolean isAimingRanged(LivingEntity le) {
        ItemStack main = le.getMainHandItem();
        if (main.getItem() instanceof BowItem && le.isUsingItem()) return true;
        if (main.getItem() instanceof CrossbowItem) {
            ChargedProjectiles cp = main.get(DataComponents.CHARGED_PROJECTILES);
            return cp != null && !cp.isEmpty();
        }
        return false;
    }

    private EntityBelief getOrCreateBelief(AgentPlayer bot, LivingEntity le, long now) {
        return beliefs.computeIfAbsent(le.getUUID(), id -> {
            String arch = BuiltInRegistries.ENTITY_TYPE.getKey(le.getType()).getPath();
            boolean isPlayer = le instanceof ServerPlayer;
            EntityBelief b = new EntityBelief(id, le.getName().getString(), arch, isPlayer, le.position());
            b.lastObservedMs = now;
            b.profile = ThreatProfile.infer(le);
            if (isPlayer) {
                b.baseArchetype = 2.2;
                b.hostility = -0.35;
                b.historyMod = playerHistoryMods.getOrDefault(b.name.toLowerCase(), 1.0);
            } else {
                b.baseArchetype = b.profile.basePowerRating();
                if (b.profile.explosive()) {
                    b.hostility = 0.85;
                } else if (le instanceof Enemy) {
                    b.hostility = (le instanceof Mob m && m.getTarget() == bot) ? 1.0 : 0.5;
                } else if (b.profile.favorsVerticalEscape()) {
                    b.hostility = 0.0; // Heavy neutral brutes (e.g. Iron Golem) stay neutral until provoked
                } else {
                    b.hostility = -0.5;
                }
            }
            b.gearScore = estimateObservableGearScore(le);
            b.observedArmorTier = estimateObservableArmorTier(le);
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
