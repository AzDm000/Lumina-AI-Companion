package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.AxeItem;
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

import java.util.UUID;

/**
 * Tactical Combat System (20Hz System 1):
 * 1. Offhand Manager: Auto-equips Totem of Undying on critical HP/fall, Shield otherwise.
 * 2. Reactive Shield Controller: Blocks arrows/creepers/melee-CD, lowers against Axes to prevent shield-break.
 * 3. Opponent Intent Classifier: Classifies enemy behavior into AGGRESSIVE_RUSH, RETREATING_HEAL, KITING_POKE, TERRAIN_EXPLOIT.
 * 4. Combat Stance FSM + EQS Tactical Positioning: Strafe, high-ground, LOS cover, cliff/corner avoidance.
 * 5. 9x9 Egocentric Spatial Grid: Shared compact terrain map for both Java EQS and LLM perception.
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
    private double emaRadialVel = 0.0;   // >0 approaching, <0 retreating
    private double emaVerticalGain = 0.0;
    private int rangedHoldTicks = 0;
    private int healUseTicks = 0;
    private OpponentIntent currentIntent = OpponentIntent.NEUTRAL;
    private CombatStance currentStance = CombatStance.DUEL_TRADE;

    // Reactive shield state
    private int shieldHoldTicks = 0;
    private int strafeDir = 1;
    private int strafeFlipCooldown = 0;

    // EQS tactical waypoint cache
    @Nullable private BlockPos cachedTacticalPos = null;
    private int eqsCooldown = 0;

    // 12-Sector Polar Context Steering (Danger / Interest / HardVeto rings + Encirclement + Breakout)
    public static final int SECTORS = 12;
    private final double[] dangerRing = new double[SECTORS];
    private final double[] interestRing = new double[SECTORS];
    private final boolean[] hardVetoRing = new boolean[SECTORS]; // ONLY lethal terrain (lava/cliff) or exploding creeper!
    private double encirclementIndex = 0.0;
    private int weakestSector = 0;
    private int pvpPressureTicks = 0;
    private int feintSneakTicks = 0;
    private int blindReactionDelayTicks = 0;

    // 2nd-order spring-damped aim velocities (degrees/tick)
    private float yawVel = 0.0f;
    private float pitchVel = 0.0f;

    public double getEncirclementIndex() {
        return encirclementIndex;
    }

    public int getWeakestSector() {
        return weakestSector;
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
        return pvpPressureTicks >= 120; // Pressured in PvP for >= 6s -> Attrition Penalty triggers burst!
    }

    /**
     * Placeholder design hook (NOT placing blocks yet per user preference):
     * Evaluates whether walking to natural cover costs more than creating a 1-block self-cover in open terrain.
     * Kept as an analytical placeholder until terrain-mutation policy is explicitly enabled.
     */
    @SuppressWarnings("unused")
    public boolean evaluateOpenTerrainCoverPlaceholder(double distToNearestCover, boolean underRangedFire, boolean lowHp) {
        // Placeholder: open-terrain cover cost > self-cover threshold (e.g., distToNearestCover > 9.0 && underRangedFire && lowHp)
        return false;
    }

    /**
     * 12-Sector Polar Context Steering:
     * Projects all known/phantom threats & terrain hazards onto Danger[12], writes tactical goal onto Interest[12],
     * applies RiskTolerance mask + Hard Safety Veto, and outputs a decoupled world movement vector (vx, 0, vz).
     */
    public Vec3 computeContextSteeringVector(
        AgentPlayer bot,
        TacticalBlackboard tbb,
        @Nullable LivingEntity primaryTarget,
        CombatStance stance,
        double desiredDist,
        double baseRiskTolerance,
        boolean preferCoverPeek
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

        // 1. Project all hostile beliefs (visible + phantom) onto Danger[12] (capped per entity so 1v1 gear never fakes a lethal veto!)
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
            boolean lethalCreeper = "creeper".equals(b.archetype) && dist < 5.5;
            double threatMag = Math.min(1.15, (b.powerRating() * (b.observedRanged ? 1.25 : 1.0)) / (2.0 + dist * 0.25));

            for (int s = 0; s < SECTORS; s++) {
                double sAng = s * (Math.PI * 2.0 / SECTORS);
                double align = Math.cos(sAng - angle);
                if (align > 0.1) {
                    dangerRing[s] += threatMag * align * align;
                    if (lethalCreeper && align > 0.45) {
                        hardVetoRing[s] = true;
                    }
                }
            }
        }

        // 2. Project local terrain hazards (cliffs, lava, berry bushes, walls) onto HardVeto / Danger[12]
        for (int s = 0; s < SECTORS; s++) {
            double sAng = s * (Math.PI * 2.0 / SECTORS);
            double sx = Math.cos(sAng);
            double sz = Math.sin(sAng);
            BlockPos step1 = BlockPos.containing(bot.getX() + sx * 1.4, bot.getY(), bot.getZ() + sz * 1.4);
            BlockPos step2 = BlockPos.containing(bot.getX() + sx * 2.6, bot.getY(), bot.getZ() + sz * 2.6);
            if (Pathfinder.isHazard(level, step1) || Pathfinder.isHazard(level, step1.below()) || isNearCliffOrLava(level, step1)) {
                hardVetoRing[s] = true;
                dangerRing[s] += 2.5;
            } else if (!Pathfinder.isPassable(level, step1) && !Pathfinder.isStandable(level, step1.above(), false)) {
                dangerRing[s] += 1.0; // Solid wall
            }
            if (Pathfinder.isHazard(level, step2)) {
                dangerRing[s] += 0.8;
            }
        }

        // 3. Compute EncirclementIndex & Weakest Breakout Sector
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

        // 4. PvP Attrition Penalty (Desperation Burst) vs PvE Swarm Saturation (Retreat)
        if (hostilePlayerCount > 0 && (bot.getHealth() < 12.0f || encirclementIndex > 0.5)) {
            pvpPressureTicks = Math.min(200, pvpPressureTicks + 2);
        } else {
            pvpPressureTicks = Math.max(0, pvpPressureTicks - 3);
        }
        boolean pveSwarm = (hostileMobCount >= 5 && hostilePlayerCount == 0);
        double effectiveRisk = baseRiskTolerance;
        if (isPvpDesperationBurst()) {
            effectiveRisk = 0.95; // Fuse minor threats & commit to high-burst kill!
        } else if (pveSwarm) {
            effectiveRisk = 0.25; // Swarm saturation -> full breakout/retreat!
        }

        // Corner Sneak Feint (FEINT_REDIRECT): when LOS just broke in PvP while kiting/disengaging
        if (feintSneakTicks > 0) feintSneakTicks--;
        if (hostilePlayerCount > 0 && tbb.didJustBreakLos()
            && (stance == CombatStance.KITE_POKE || stance == CombatStance.DISENGAGE_COVER)) {
            feintSneakTicks = 22; // ~1.1s Shift sneak to hide footsteps + nametag & shift angle
        }

        // 5. Write tactical Interest[12] (approach/kite/strafe/cover/breakout)
        if (--strafeFlipCooldown <= 0) {
            boolean enemyAiming = isEnemyAimingRanged(primaryTarget);
            strafeDir = bot.getRandom().nextBoolean() ? 1 : -1;
            strafeFlipCooldown = enemyAiming ? (8 + bot.getRandom().nextInt(14)) : (24 + bot.getRandom().nextInt(24));
        }

        if (primaryTarget != null) {
            double dx = primaryTarget.getX() - bot.getX();
            double dz = primaryTarget.getZ() - bot.getZ();
            double dist = Math.max(0.2, Math.hypot(dx, dz));
            double toEnemyAng = Math.atan2(dz, dx);
            double strafeAng = toEnemyAng + strafeDir * (Math.PI * 0.5);

            for (int s = 0; s < SECTORS; s++) {
                double sAng = s * (Math.PI * 2.0 / SECTORS);
                if (pveSwarm || encirclementIndex >= 0.72 || stance == CombatStance.DISENGAGE_COVER) {
                    // Breakout toward weakest sector!
                    double weakAng = weakestSector * (Math.PI * 2.0 / SECTORS);
                    interestRing[s] += Math.max(0.0, Math.cos(sAng - weakAng)) * 1.4;
                } else {
                    // Desired distance radial pull + strafe component
                    double radialWant = Math.max(-1.0, Math.min(1.0, (dist - desiredDist) * 0.45));
                    interestRing[s] += Math.cos(sAng - toEnemyAng) * radialWant;
                    interestRing[s] += Math.cos(sAng - strafeAng) * (feintSneakTicks > 0 ? 0.95 : 0.45);
                }
                if (preferCoverPeek || stance == CombatStance.DISENGAGE_COVER) {
                    BlockPos probe = BlockPos.containing(bot.getX() + Math.cos(sAng) * 2.2, bot.getY(), bot.getZ() + Math.sin(sAng) * 2.2);
                    BlockHitResult clip = level.clip(new ClipContext(
                        Vec3.atBottomCenterOf(probe).add(0, 0.75, 0), primaryTarget.getEyePosition(),
                        ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                    ));
                    if (clip.getType() != HitResult.Type.MISS) {
                        interestRing[s] += 0.9;
                    }
                }
            }
        }

        // 6. Combine with RiskTolerance Mask + Hard Safety Veto (ONLY lava/cliff/creeper hard-vetoed; never veto 1v1 offense!)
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

        // Fallback to weakest sector if all sectors were masked
        if (sumX * sumX + sumZ * sumZ < 0.01) {
            double weakAng = weakestSector * (Math.PI * 2.0 / SECTORS);
            return new Vec3(Math.cos(weakAng), 0.0, Math.sin(weakAng));
        }
        return new Vec3(sumX, 0.0, sumZ).normalize();
    }

    /**
     * Unified TransitToll + KillExposure cost for target selection (solves frontliner vs backliner coupling):
     * - Melee pays transit toll for hostile frontliners along the path.
     * - Ready ranged/loaded crossbow/loyalty trident with LOS pays 0 transit toll -> automatic backline sniping!
     */
    public static double computeTransitToll(
        AgentPlayer bot,
        LivingEntity candidate,
        TacticalBlackboard tbb,
        boolean hasRangedLos,
        double gambleTollDiscount
    ) {
        if (hasRangedLos) return 0.0; // Direct ranged fire skips frontline transit toll!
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

    /**
     * 2nd-order spring-damped aiming: snappy on steady targets, smooth natural micro-inertia on sudden reversals.
     */
    public void smoothLookAt(AgentPlayer bot, Vec3 targetPos) {
        Vec3 eye = bot.getEyePosition();
        double dx = targetPos.x - eye.x;
        double dy = targetPos.y - eye.y;
        double dz = targetPos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float goalYaw = (float) (net.minecraft.util.Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float goalPitch = (float) (-(net.minecraft.util.Mth.atan2(dy, horiz) * (180.0 / Math.PI)));

        float yawErr = net.minecraft.util.Mth.wrapDegrees(goalYaw - bot.getYRot());
        float pitchErr = goalPitch - bot.getXRot();

        // High-stiffness critically-damped spring (fast 10-40ms feel, natural slight inertia on >60 deg flicks)
        yawVel = yawVel * 0.35f + yawErr * 0.65f;
        pitchVel = pitchVel * 0.35f + pitchErr * 0.65f;

        float stepYaw = net.minecraft.util.Mth.clamp(yawVel, -55.0f, 55.0f);
        float stepPitch = net.minecraft.util.Mth.clamp(pitchVel, -40.0f, 40.0f);

        float nextYaw = bot.getYRot() + stepYaw;
        float nextPitch = net.minecraft.util.Mth.clamp(bot.getXRot() + stepPitch, -89.0f, 89.0f);
        bot.setYRot(nextYaw);
        bot.setYHeadRot(nextYaw);
        bot.yBodyRot = nextYaw;
        bot.setXRot(nextPitch);
    }

    public OpponentIntent getCurrentIntent() {
        return currentIntent;
    }

    public CombatStance getCurrentStance() {
        return currentStance;
    }

    /**
     * Auto-manages Offhand slot:
     * - Tier 1: Critical HP (<= 8) or high fall without water bucket -> Totem of Undying
     * - Tier 2: Combat / Default -> Shield (durability > 5 and not on cooldown)
     */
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

        // Default / Combat: keep a usable Shield in offhand
        boolean hasUsableShieldOffhand = offhand.getItem() instanceof ShieldItem
            && (offhand.getMaxDamage() - offhand.getDamageValue()) > 5;
        if (!hasUsableShieldOffhand && !offhand.is(Items.TOTEM_OF_UNDYING)) {
            int shieldSlot = findBestShieldSlot(inv);
            if (shieldSlot >= 0) {
                swapWithOffhand(bot, inv, shieldSlot);
            }
        } else if (!criticalDanger && offhand.is(Items.TOTEM_OF_UNDYING)) {
            // Once healthy again (HP >= 15), swap back to Shield for active blocking if available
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
            double radial = prevTargetDist - dist; // positive = closing in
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

    public CombatStance evaluateStance(AgentPlayer bot, LivingEntity target, WeaponArsenal.WeaponMode mode, double reachDist) {
        if (bot.getHealth() <= 7.5f) {
            currentStance = CombatStance.DISENGAGE_COVER;
        } else if (currentIntent == OpponentIntent.RETREATING_HEAL || (bot.getHealth() > 14.0f && target.getHealth() < 8.0f)) {
            currentStance = CombatStance.PRESSURE;
        } else if (mode != WeaponArsenal.WeaponMode.MELEE && mode != WeaponArsenal.WeaponMode.SHIELD_BREAK) {
            currentStance = CombatStance.KITE_POKE;
        } else if (currentIntent == OpponentIntent.KITING_POKE || currentIntent == OpponentIntent.TERRAIN_EXPLOIT) {
            currentStance = (reachDist > 5.0) ? CombatStance.KITE_POKE : CombatStance.PRESSURE;
        } else {
            currentStance = CombatStance.DUEL_TRADE;
        }
        return currentStance;
    }

    /**
     * Reactive Shield Logic: returns true if shield is currently raised (suppressing main-hand attack this tick).
     */
    public boolean updateReactiveShield(
        AgentPlayer bot,
        @Nullable LivingEntity target,
        @Nullable LivingEntity swellingCreeper,
        double reachDist,
        boolean mainHandDrawing
    ) {
        ItemStack offhand = bot.getOffhandItem();
        boolean hasShield = offhand.getItem() instanceof ShieldItem
            && !bot.getCooldowns().isOnCooldown(offhand)
            && (offhand.getMaxDamage() - offhand.getDamageValue()) > 5;

        if (!hasShield || mainHandDrawing) {
            stopBlocking(bot);
            return false;
        }

        // 1. Imminent Creeper explosion within 5.5m -> face Creeper & raise shield for 0 blast damage!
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

        // Anti-Shield-Break: NEVER hold shield when opponent holds an Axe in melee range!
        boolean enemyHoldingAxe = target.getMainHandItem().getItem() instanceof AxeItem && reachDist <= 4.3;
        if (enemyHoldingAxe || currentIntent == OpponentIntent.RETREATING_HEAL) {
            shieldHoldTicks = 0;
            stopBlocking(bot);
            return false;
        }

        // 2. Enemy aiming a bow or charged crossbow at us -> reactive arrow block!
        ItemStack enemyMain = target.getMainHandItem();
        boolean enemyAimingRanged = false;
        if (enemyMain.getItem() instanceof BowItem && target.isUsingItem()) {
            enemyAimingRanged = true;
        } else if (enemyMain.getItem() instanceof CrossbowItem) {
            ChargedProjectiles cp = enemyMain.get(DataComponents.CHARGED_PROJECTILES);
            if (cp != null && !cp.isEmpty()) enemyAimingRanged = true;
        }
        if (enemyAimingRanged && reachDist <= 22.0 && bot.hasLineOfSight(target)) {
            // 10-40ms humanized reaction delay: 0 ticks when watching frontally, 1 tick (50ms) max on blind-side!
            Vec3 toEnemy = target.getEyePosition().subtract(bot.getEyePosition()).normalize();
            boolean frontal = bot.getLookAngle().dot(toEnemy) > 0.35;
            if (!frontal && blindReactionDelayTicks < 1) {
                blindReactionDelayTicks++;
                return false;
            }
            blindReactionDelayTicks = 0;
            shieldHoldTicks = Math.max(shieldHoldTicks, 14);
            startBlocking(bot);
            return true;
        }
        blindReactionDelayTicks = 0;

        // 3. Melee attack-cooldown shield trade: ONLY block during defensive low-HP trades (HP < 13),
        // NOT after every single sword swing in a healthy offensive duel (which cripples movement speed to 20%)!
        if (reachDist <= 3.8 && bot.getHealth() < 13.0f && bot.getAttackStrengthScale(0.0f) < 0.65f
            && (currentIntent == OpponentIntent.AGGRESSIVE_RUSH || target.swinging)) {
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

    /**
     * Randomized anti-predictive-aim jump-juke when an enemy is aiming a bow/crossbow at us.
     */
    public void maybeAntiAimJumpJuke(AgentPlayer bot, LivingEntity target, double reachDist, boolean safelyElevated) {
        if (safelyElevated || !bot.onGround() || bot.isBlocking() || reachDist < 4.5 || reachDist > 24.0) return;
        if (!isEnemyAimingRanged(target)) return;
        if (bot.getRandom().nextInt(16) == 0 && Pathfinder.isPassable(bot.serverLevel(), bot.blockPosition().above())) {
            bot.jumpFromGround();
            strafeDir = -strafeDir; // Combine jump with sudden strafe reversal!
        }
    }

    /**
     * EQS Tactical Position Scorer: evaluates nearby standable cells for strafing, high ground,
     * LOS cover peek-in/out, and cliff/lava/corner avoidance.
     */
    @Nullable
    public BlockPos pickTacticalMovePos(AgentPlayer bot, LivingEntity target, CombatStance stance, double desiredDist) {
        return pickTacticalMovePos(bot, target, stance, desiredDist, false);
    }

    @Nullable
    public BlockPos pickTacticalMovePos(AgentPlayer bot, LivingEntity target, CombatStance stance, double desiredDist, boolean preferCoverPeek) {
        boolean enemyAiming = isEnemyAimingRanged(target);
        if (--strafeFlipCooldown <= 0) {
            strafeDir = bot.getRandom().nextBoolean() ? 1 : -1;
            // Tighter randomized strafe reversals (8..21 ticks) when dodging enemy ranged aim!
            strafeFlipCooldown = enemyAiming ? (8 + bot.getRandom().nextInt(14)) : (25 + bot.getRandom().nextInt(25));
        }
        if (eqsCooldown > 0) {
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
                double score = -Math.abs(dEnemy - desiredDist) * 4.0;

                // Strafe direction preference (keeps circling instead of standing still)
                Vec3 stepVec = cPos.subtract(bot.position());
                if (stepVec.horizontalDistanceSqr() > 0.1) {
                    score += stepVec.normalize().dot(perp) * 8.0;
                }

                // High ground advantage (+1..+2 blocks above enemy)
                double heightDiff = cand.getY() - target.getY();
                if (heightDiff >= 0.8 && heightDiff <= 2.5) {
                    score += 15.0;
                }

                // Cliff / lava edge penalty (prevent getting knocked off ledges!)
                if (isNearCliffOrLava(level, cand)) {
                    score -= 40.0;
                }

                // Corner trap penalty (3+ adjacent solid walls)
                if (countAdjacentWalls(level, cand) >= 3) {
                    score -= 20.0;
                }

                // LOS Cover bonus when disengaging/healing OR ducking behind cover between shots against a ranged enemy!
                if (stance == CombatStance.DISENGAGE_COVER || preferCoverPeek) {
                    BlockHitResult clip = level.clip(new ClipContext(
                        cPos.add(0, 0.75, 0), target.getEyePosition(),
                        ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot
                    ));
                    if (clip.getType() != HitResult.Type.MISS) {
                        score += (stance == CombatStance.DISENGAGE_COVER) ? 28.0 : 22.0;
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

    /**
     * Numen-style 11x11 (r=5) Egocentric Spatial Grid, fixed world orientation (North=-Z UP, East=+X RIGHT).
     * - 7-block vertical column (y0-4 .. y0+2) priority tree: ! (lava) > ~ (water) > ^ (step+1) > # (wall) > . (flat) > v (safe drop 1-3) / V (cliff >=4)
     * - Pass 2: 8-neighbor dilation around '!' -> 'x' (lava buffer)
     * - Single-space separated characters to prevent LLM BPE token merging, with -5 / 0 / +5 coordinate ruler.
     */
    public static String buildEgocentricGrid(AgentPlayer bot, @Nullable Entity primaryEnemy) {
        final int r = 5;
        final int size = r * 2 + 1; // 11x11
        ServerLevel level = bot.serverLevel();
        BlockPos c = bot.blockPosition();
        BlockPos enemyBp = (primaryEnemy != null && primaryEnemy.level() == level) ? primaryEnemy.blockPosition() : null;

        char[][] grid = new char[size][size];

        // Pass 1: 7-block vertical column classification
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                grid[dz + r][dx + r] = classifyCell(level, c.getX() + dx, c.getY(), c.getZ() + dz);
            }
        }

        // Pass 2: Lava buffer dilation ('x' on 8-neighbors of '!' that are walkable '.' / '^' / 'v')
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

        // Overlay primary enemy ('E') and self ('@')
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
        // 1. Lava / Fire / Magma priority (!)
        if (Pathfinder.isHazard(level, at.below()) || Pathfinder.isHazard(level, at) || Pathfinder.isHazard(level, at.above())) {
            return '!';
        }
        // 2. Water (~) unless standing on a solid bridge at y0-1 with dry air at y0
        if (Pathfinder.isWater(level, at) || (Pathfinder.isWater(level, at.below()) && Pathfinder.isPassable(level, at))) {
            return '~';
        }
        // 3. Step up +1 (^) vs Wall (#)
        if (!Pathfinder.isPassable(level, at)) {
            if (Pathfinder.isStandable(level, at.above(), false) && Pathfinder.isPassable(level, at.above(2))) {
                return '^';
            }
            return '#';
        }
        // 4. Flat walkable (.)
        if (Pathfinder.isStandable(level, at, false)) {
            return '.';
        }
        // 5. Drop / Cliff probe (v = safe drop 1..3, V = fall-damage cliff >= 4)
        for (int drop = 1; drop <= 3; drop++) {
            BlockPos below = at.below(drop);
            if (Pathfinder.isHazard(level, below)) return '!';
            if (Pathfinder.isWater(level, below)) return '~';
            if (Pathfinder.isStandable(level, below, false)) {
                return 'v';
            }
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
