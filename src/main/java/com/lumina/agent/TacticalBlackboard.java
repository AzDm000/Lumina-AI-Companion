package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.IronGolem;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Skeleton;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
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
 * Shared Squad/Faction TacticalBlackboard (Dependency Inversion):
 * - Unifies PvP players and PvE mobs into a single EntityBelief model (Phantom Targets).
 * - Maintains continuous hostility [-1.0, +1.0] for graceful friendly-fire tolerance.
 * - Computes PowerRating = BaseArchetype * GearScore * HistoryMod strictly from observable visuals.
 * - Computes derived macro views: blindRatio, amIObserved, and active threat list.
 * - Includes zero-overhead multi-AI reservation stubs for future squad expansion.
 */
public final class TacticalBlackboard {

    public static final double HOSTILITY_AGGRO_THRESHOLD = 0.60;

    public static final class EntityBelief {
        public final UUID uuid;
        public String name;
        public String archetype;       // "player", "skeleton", "creeper", "iron_golem", etc.
        public boolean isPlayer;
        public Vec3 lastKnownPos;
        public Vec3 velocityHint = Vec3.ZERO;
        public double uncertaintyRadius = 0.0; // Grows when out of LOS; contracts on audio clues
        public String observedHeldItem = "";
        public boolean observedRanged = false;
        public double baseArchetype = 1.0;
        public double gearScore = 1.0;
        public double historyMod = 1.0;
        public double hostility = 0.0;         // Continuous [-1.0, +1.0]
        public boolean visibleNow = false;
        public long lastObservedMs = 0L;
        public long lastDamagedMeMs = 0L;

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

        public Vec3 predictedPos(long nowMs) {
            if (visibleNow) return lastKnownPos;
            double lostSec = Math.min(1.5, (nowMs - lastObservedMs) / 1000.0);
            return lastKnownPos.add(velocityHint.x * lostSec * 12.0, 0.0, velocityHint.z * lostSec * 12.0);
        }
    }

    // Zero-overhead multi-AI reservation stubs (ready for future squad expansion)
    public static final class SquadReservations {
        public final List<Vec3> firingLanes = Collections.emptyList();
        public final Map<UUID, UUID> frontlineTokens = Collections.emptyMap();
        public final List<UUID> distressSignals = Collections.emptyList();
    }

    private final Map<UUID, EntityBelief> beliefs = new ConcurrentHashMap<>();
    private final Map<String, Double> playerHistoryMods = new ConcurrentHashMap<>();
    public final SquadReservations reservations = new SquadReservations();

    // Derived tactical views (recomputed every 2 ticks)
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
        return beliefs.get(uuid);
    }

    public double getBlindRatio() {
        return blindRatio;
    }

    public boolean isAmIObserved() {
        return amIObserved;
    }

    /** True on the exact tick amIObserved transitions from true -> false (triggers corner sneak feint!). */
    public boolean didJustBreakLos() {
        return justBrokeLos;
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

    /**
     * Continuous Hostility update on damage:
     * - Friendly players start negative (-0.5) so a single accidental tap (+0.28) triggers a sidestep pulse
     *   without instantly flipping into a full grudge; repeated hits or heavy damage (>= 6 HP) cross +0.60 aggro!
     * - Hostile mobs or explicit duels jump immediately to +1.0.
     */
    public boolean onDamagedBy(AgentPlayer bot, LivingEntity attacker, float amount, boolean isExplicitDuel) {
        long now = System.currentTimeMillis();
        EntityBelief b = getOrCreateBelief(bot, attacker, now);
        b.lastDamagedMeMs = now;
        b.lastKnownPos = attacker.position();
        b.uncertaintyRadius = 0.0;

        if (!(attacker instanceof ServerPlayer) || isExplicitDuel) {
            b.hostility = 1.0;
        } else {
            // Tiny accidental bump/punch (<= 2.0 HP) stays tolerant; any real weapon/arrow hit (>= 3.0 HP) aggros immediately!
            double delta = (amount >= 3.0f) ? 1.0 : 0.30;
            if (now - b.lastDamagedMeMs < 6_000L && b.hostility > -0.2) {
                delta += 0.40;
            }
            b.hostility = Math.min(1.0, b.hostility + delta);
        }

        // Trigger brief lateral sidestep pulse away from attacker sector on friendly-fire tap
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
    }

    public void calmPlayer(UUID uuid) {
        EntityBelief b = beliefs.get(uuid);
        if (b != null) b.hostility = -0.5;
    }

    public Vec3 consumeSidestepPulse() {
        if (System.currentTimeMillis() - lastSidestepPulseMs < 400L) {
            return sidestepPulseDir;
        }
        return Vec3.ZERO;
    }

    /**
     * Symmetric perception update (visual + audio clues only, NEVER peeks enemy inventory).
     */
    public void tickSense(AgentPlayer bot, @Nullable UUID explicitAttackUuid, AgentBlackboard.HuntMode huntMode) {
        ServerLevel level = bot.serverLevel();
        long now = System.currentTimeMillis();

        // Mark all currently unseen before refreshing
        for (EntityBelief b : beliefs.values()) {
            b.visibleNow = false;
        }

        List<LivingEntity> nearby = level.getEntitiesOfClass(
            LivingEntity.class, bot.getBoundingBox().inflate(48.0, 16.0, 48.0),
            e -> e.isAlive() && e != bot
        );

        boolean anyObservingMe = false;

        for (LivingEntity le : nearby) {
            boolean isEnemyMob = le instanceof Enemy;
            boolean isPlayer = le instanceof ServerPlayer;
            boolean isTracked = beliefs.containsKey(le.getUUID()) || le.getUUID().equals(explicitAttackUuid);
            if (!isEnemyMob && !isPlayer && !isTracked) continue;

            double dist = bot.distanceTo(le);
            if (!isPlayer && !isTracked && dist > 24.0) continue;

            boolean canSee = bot.hasLineOfSight(le);

            // Symmetric Vanilla Nametag Perception: non-crouching, non-invisible players show a floating nametag
            // up to 48m unobstructed or 32m translucent through walls! Crouching/invisibility hides it completely.
            boolean nametagVisible = isPlayer && !le.isCrouching() && !le.isInvisible()
                && (dist <= 32.0 || (canSee && dist <= 48.0));

            // Audio clues (footsteps, bow draw, eating, blocking) within 8.5 blocks when not crouching
            boolean audioClue = !canSee && dist <= 8.5 && !le.isCrouching()
                && (le.getDeltaMovement().horizontalDistanceSqr() > 0.002 || le.isUsingItem() || le.swinging);

            if (!canSee && !nametagVisible && !audioClue) continue;

            EntityBelief b = getOrCreateBelief(bot, le, now);
            if (canSee) {
                b.visibleNow = true;
                b.lastKnownPos = le.position();
                b.velocityHint = le.getDeltaMovement();
                b.uncertaintyRadius = 0.0;
                b.lastObservedMs = now;
                b.gearScore = estimateObservableGearScore(le);
                ItemStack main = le.getMainHandItem();
                b.observedHeldItem = main.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(main.getItem()).getPath();
                b.observedRanged = (main.getItem() instanceof BowItem || main.getItem() instanceof CrossbowItem || le instanceof Skeleton);

                // Check if this hostile entity is currently observing Deepseek
                if (b.isHostile() && dist <= 22.0) {
                    Vec3 look = le.getLookAngle();
                    Vec3 toBot = bot.getEyePosition().subtract(le.getEyePosition());
                    double len = toBot.length();
                    if (len > 0.2 && look.dot(toBot.scale(1.0 / len)) > 0.55) {
                        anyObservingMe = true;
                    }
                }
            } else if (nametagVisible) {
                // Behind-wall translucent nametag: knows player location accurately without peeking held item/gear
                b.lastKnownPos = le.position();
                b.velocityHint = le.getDeltaMovement();
                b.uncertaintyRadius = 1.2;
                b.lastObservedMs = now;
            } else {
                // Audio clue: refresh fuzzy phantom position with contracted radius (3.0m)
                b.lastKnownPos = le.position();
                b.uncertaintyRadius = Math.min(b.uncertaintyRadius, 3.0);
                b.lastObservedMs = Math.max(b.lastObservedMs, now - 1500L);
            }

            if (le.getUUID().equals(explicitAttackUuid)) {
                b.hostility = 1.0;
            } else if (isEnemyMob && huntMode == AgentBlackboard.HuntMode.HOSTILES && dist <= 16.0) {
                b.hostility = Math.max(b.hostility, 0.85);
            }
        }

        // Decay hostility smoothly, expand uncertaintyRadius for unseen phantoms, prune stale entries
        double totalHostilePower = 0.0;
        double blindHostilePower = 0.0;

        List<UUID> toRemove = new ArrayList<>();
        for (EntityBelief b : beliefs.values()) {
            long unseenMs = now - b.lastObservedMs;
            if (!b.visibleNow) {
                b.uncertaintyRadius = Math.min(12.0, 0.6 + (unseenMs / 1000.0) * 1.4);
            }
            // Natural hostility decay for players when not recently hitting us (> 12s)
            if (b.isPlayer && !b.uuid.equals(explicitAttackUuid) && (now - b.lastDamagedMeMs) > 12_000L) {
                if (b.hostility > -0.35) {
                    b.hostility = Math.max(-0.35, b.hostility - 0.008); // ~6s from +0.3 to neutral
                }
            }
            // Prune dead or very stale (> 12s unseen) entities
            Entity live = level.getEntity(b.uuid);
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
        for (UUID id : toRemove) beliefs.remove(id);

        this.blindRatio = totalHostilePower > 0.01 ? (blindHostilePower / totalHostilePower) : 0.0;
        this.wasObservedPrev = this.amIObserved;
        this.amIObserved = anyObservingMe;
        this.justBrokeLos = this.wasObservedPrev && !this.amIObserved;
    }

    private EntityBelief getOrCreateBelief(AgentPlayer bot, LivingEntity le, long now) {
        return beliefs.computeIfAbsent(le.getUUID(), id -> {
            String arch = BuiltInRegistries.ENTITY_TYPE.getKey(le.getType()).getPath();
            boolean isPlayer = le instanceof ServerPlayer;
            EntityBelief b = new EntityBelief(id, le.getName().getString(), arch, isPlayer, le.position());
            b.lastObservedMs = now;
            if (isPlayer) {
                b.baseArchetype = 2.2;
                b.hostility = -0.35; // Friendly/neutral baseline: tolerates 1 accidental tap!
                b.historyMod = playerHistoryMods.getOrDefault(b.name.toLowerCase(), 1.0);
            } else if (le instanceof Creeper) {
                b.baseArchetype = 2.0;
                b.hostility = 0.85;
            } else if (le instanceof IronGolem) {
                b.baseArchetype = 2.5;
                b.hostility = 0.0;
            } else if (le instanceof Enemy) {
                b.baseArchetype = (le instanceof Skeleton) ? 1.3 : 1.0;
                b.hostility = (le instanceof Mob m && m.getTarget() == bot) ? 1.0 : 0.5;
            } else {
                b.baseArchetype = 0.5;
                b.hostility = -0.5;
            }
            b.gearScore = estimateObservableGearScore(le);
            return b;
        });
    }

    /**
     * Estimates combat gear strength strictly from visually observable armor & held weapon.
     */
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
