package com.lumina.agent;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import org.jetbrains.annotations.Nullable;

/**
 * Unified Minecraft 1.21.4 vanilla survival dynamics (EHP, net damage, lethality ratio, and TTK margin).
 *
 * Replaces scattered absolute-HP / weapon-tier hardpoints across reactive shielding, offhand totem switching,
 * autonomous mob hunting, and combat eating with one physics-accurate model of:
 * 1) Vanilla armor + armor toughness + Protection EPF + Resistance mitigation ({@code CombatRules}).
 * 2) Armor-bypassing fall damage mitigation (Feather Falling + Protection EPF + Slow Falling).
 * 3) Dimensionless lethality ratio {@code rho_lethal = (D_fall_net + D_burst_net) / (HP + Absorption)}.
 * 4) Dimensionless hunting survival margin {@code M_surv = TTK_death / (TTK_kill + t_approach)}.
 */
public final class CombatSurvivalMath {

    private CombatSurvivalMath() {}

    /**
     * Exact Minecraft 1.21.4 {@code CombatRules} net damage after armor, armor toughness, and magic Protection EPF.
     */
    public static double netDamageAfterArmorAndProtection(
        double rawDamage, double armorPoints, double armorToughness, int protectionEpf
    ) {
        if (rawDamage <= 0.0) return 0.0;
        double a = Math.max(0.0, armorPoints);
        double t = Math.max(0.0, armorToughness);
        double reducedArmor = Math.max(a / 5.0, a - (4.0 * rawDamage) / (t + 8.0));
        double clampedArmor = Math.max(0.0, Math.min(20.0, reducedArmor));
        double afterArmor = rawDamage * (1.0 - clampedArmor / 25.0);

        double clampedEpf = Math.max(0.0, Math.min(20.0, protectionEpf));
        return afterArmor * (1.0 - clampedEpf / 25.0);
    }

    /** Generic Protection EPF summed across equipped armor pieces (vanilla cap 20). */
    public static int computeGenericProtectionEpf(@Nullable LivingEntity entity) {
        if (entity == null) return 0;
        int epf = 0;
        for (EquipmentSlot slot : new EquipmentSlot[]{
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
        }) {
            ItemStack armor = entity.getItemBySlot(slot);
            if (armor.isEmpty()) continue;
            ItemEnchantments ench = armor.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
            for (var entry : ench.entrySet()) {
                Holder<Enchantment> holder = entry.getKey();
                if (holder.is(Enchantments.PROTECTION)) {
                    epf += entry.getIntValue();
                }
            }
        }
        return Math.min(20, epf);
    }

    /** Resistance potion damage multiplier: 20% reduction per level (vanilla {@code MobEffects.DAMAGE_RESISTANCE}). */
    public static double resistanceMultiplier(@Nullable LivingEntity entity) {
        if (entity == null) return 1.0;
        MobEffectInstance res = entity.getEffect(MobEffects.DAMAGE_RESISTANCE);
        if (res == null) return 1.0;
        return Math.max(0.0, 1.0 - 0.20 * (res.getAmplifier() + 1));
    }

    /** Net HP damage an entity will take from a single armor-mitigated hit of {@code rawDamage}. */
    public static double netDamageToEntity(@Nullable LivingEntity entity, double rawDamage) {
        if (rawDamage <= 0.0) return 0.0;
        if (entity == null) return rawDamage;
        double armor = entity.getArmorValue();
        double toughness = 0.0;
        var toughAttr = entity.getAttribute(Attributes.ARMOR_TOUGHNESS);
        if (toughAttr != null) toughness = toughAttr.getValue();
        int epf = computeGenericProtectionEpf(entity);
        double net = netDamageAfterArmorAndProtection(rawDamage, armor, toughness, epf);
        return net * resistanceMultiplier(entity);
    }

    /**
     * Pure vanilla fall net HP damage (bypasses armor; mitigated only by Feather Falling + Protection EPF,
     * Jump Boost safe-drop bonus, Resistance, and Slow Falling). Includes short downward velocity lookahead
     * so emergency Totem triggers before ground impact.
     */
    public static double predictImminentFallNetDamage(
        double fallDistanceBlocks,
        double verticalVelBlocksPerTick,
        double fallEnchantMult,
        double resistanceMult,
        int jumpBoostLevel,
        boolean slowFalling
    ) {
        if (slowFalling) return 0.0;
        double lookaheadDrop = verticalVelBlocksPerTick < -0.18
            ? Math.min(6.0, (-verticalVelBlocksPerTick) * 6.0)
            : 0.0;
        double projectedDrop = Math.max(0.0, fallDistanceBlocks) + lookaheadDrop;
        double effectiveDrop = Math.max(0.0, projectedDrop - 3.0 - Math.max(0, jumpBoostLevel));
        if (effectiveDrop <= 0.0) return 0.0;
        return effectiveDrop * Math.max(0.0, fallEnchantMult) * Math.max(0.0, resistanceMult);
    }

    /** Live entity wrapper for {@link #predictImminentFallNetDamage}. */
    public static double predictImminentFallNetDamage(@Nullable LivingEntity entity) {
        if (entity == null || entity.onGround() || entity.isInWater() || entity.isInLava()) return 0.0;
        double fallDist = entity.fallDistance;
        double vy = entity.getDeltaMovement().y;
        if (fallDist <= 1.5 && vy >= -0.35) return 0.0;
        return predictImminentFallNetDamage(
            fallDist,
            vy,
            MovementPhysics.fallEnchantDamageMultiplier(entity),
            resistanceMultiplier(entity),
            MovementPhysics.getJumpBoostLevel(entity),
            entity.hasEffect(MobEffects.SLOW_FALLING)
        );
    }

    /**
     * Dimensionless Totem lethality risk index combining physical burst lethality
     * {@code (D_fall_net + D_threat_net) / (HP + Absorption)} with a smooth low-HP ambush floor.
     */
    public static double computeTotemRiskIndex(
        double hp, double absorption, double netFallDmg, double netThreatBurstDmg
    ) {
        double pool = Math.max(0.5, hp + Math.max(0.0, absorption));
        double physicalLethality = (Math.max(0.0, netFallDmg) + Math.max(0.0, netThreatBurstDmg)) / pool;
        // Residual ambush floor only rises sharply below ~6 effective HP to guard against unseen alpha strikes
        double ambushFloor = UtilityCurves.logistic(pool, 5.5, -0.85) * 0.68;
        return Math.max(physicalLethality, ambushFloor);
    }

    /**
     * Estimates imminent single-tick / short-window net burst damage from perceptually known hostiles
     * (100% player-symmetric via {@link TacticalBlackboard}; zero wallhack).
     */
    public static double estimateImminentThreatBurstNet(AgentPlayer bot, @Nullable TacticalBlackboard tbb) {
        if (tbb == null) return 0.0;
        long now = System.currentTimeMillis();
        double primaryRaw = 0.0;
        double secondaryRaw = 0.0;

        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.isHostile()) continue;
            double dist = bot.position().distanceTo(b.predictedPos(now));
            double rawBurst = 0.0;

            if (b.profile.explosive() && dist <= 7.0) {
                double proximity = Math.max(0.25, 1.0 - dist / 7.5);
                rawBurst = 24.0 * proximity;
            } else if (b.observedRanged && b.visibleNow && dist <= 26.0) {
                rawBurst = b.isPlayer ? (8.5 + b.gearScore * 1.4) : 5.5;
            } else if (dist <= b.profile.effectiveReach() + 3.2) {
                double singleHit = b.isPlayer
                    ? (6.0 + b.gearScore * 2.2)
                    : Math.max(3.5, b.profile.burstThreat() * 7.2);
                double proximity = UtilityCurves.logistic(dist - b.profile.effectiveReach(), 1.2, -1.35);
                rawBurst = singleHit * proximity;
            }

            if (rawBurst > primaryRaw) {
                secondaryRaw = primaryRaw;
                primaryRaw = rawBurst;
            } else if (rawBurst > secondaryRaw) {
                secondaryRaw = rawBurst;
            }
        }
        double netPrimary = netDamageToEntity(bot, primaryRaw);
        double netSecondary = netDamageToEntity(bot, secondaryRaw) * 0.35;
        return netPrimary + netSecondary;
    }

    /** Convenience live Totem risk index for {@code LoadoutPrepPlanner}. */
    public static double computeLiveTotemRiskIndex(AgentPlayer bot, @Nullable TacticalBlackboard tbb) {
        double netFall = predictImminentFallNetDamage(bot);
        double netThreat = estimateImminentThreatBurstNet(bot, tbb);
        return computeTotemRiskIndex(bot.getHealth(), bot.getAbsorptionAmount(), netFall, netThreat);
    }

    /**
     * Kinematic melee intercept probability P_intercept in [0, 1]:
     * Couples unobstructed line-of-attack, kinematic time-to-intercept t_int, and vertical separation |dy|
     * so distant or perched ravine mobs never lock the offhand shield raised.
     */
    public static double computeKinematicMeleeInterceptProb(
        double reachDist,
        double enemyReach,
        double absDy,
        double targetRadialVelBps,
        double enemyMaxSpeedBps,
        double pRush,
        boolean hasPhysicalAttackLine
    ) {
        if (!hasPhysicalAttackLine) return 0.0;
        double gap = Math.max(0.0, reachDist - Math.max(1.8, enemyReach));
        double effSpeed = Math.max(0.6, Math.max(0.0, targetRadialVelBps) + 0.5 * Math.max(2.0, enemyMaxSpeedBps) * UtilityCurves.clamp01(pRush));
        double tInt = gap / effSpeed;
        double timeGate = UtilityCurves.logistic(tInt, 0.45, -8.0);
        double vertGate = Math.exp(-0.85 * Math.max(0.0, absDy - 1.6));
        return UtilityCurves.clamp01(timeGate * vertGate);
    }

    /**
     * Backward-compatible 7-arg melee reactive-shield margin (defaults interceptProb to distance curve, duty=0).
     */
    public static double computeMeleeShieldMargin(
        double netExpectedHalfSecDmg,
        double effectiveHpPool,
        double attackStrengthScale,
        double reachDist,
        double pAggressiveRush,
        double pRetreatingHeal,
        boolean perceivedRecentSwing
    ) {
        double rangeProximity = UtilityCurves.logistic(reachDist, 3.85, -3.5);
        return computeMeleeShieldMargin(
            netExpectedHalfSecDmg, effectiveHpPool, attackStrengthScale,
            rangeProximity, pAggressiveRush, pRetreatingHeal, perceivedRecentSwing, 0
        );
    }

    /**
     * Duty-cycle & kinematic-intercept melee reactive-shield margin:
     * Adds continuous duty-cycle pressure B_duty = clamp01(consecutiveBlockTicks / 18) onto attack opportunity cost,
     * eliminating low-HP permanent shield lock while preserving one-shot lethality protection.
     */
    public static double computeMeleeShieldMargin(
        double netExpectedHalfSecDmg,
        double effectiveHpPool,
        double attackStrengthScale,
        double interceptProbability,
        double pAggressiveRush,
        double pRetreatingHeal,
        boolean perceivedRecentSwing,
        int consecutiveBlockTicks
    ) {
        double pool = Math.max(0.5, effectiveHpPool);
        double halfSecFraction = Math.max(0.0, netExpectedHalfSecDmg) / pool;
        double threatPressure = UtilityCurves.logistic(halfSecFraction, 0.19, 18.0);
        double pRush = UtilityCurves.clamp01(pAggressiveRush);
        double strikeLikelihood = Math.min(1.0, pRush + (perceivedRecentSwing ? 0.72 * (1.0 - pRush) : 0.0));
        double intercept = UtilityCurves.clamp01(interceptProbability);
        double healSuppression = 1.0 - 0.85 * UtilityCurves.clamp01(pRetreatingHeal);

        double blockUtility = threatPressure * strikeLikelihood * intercept * healSuppression;
        double scale = UtilityCurves.clamp01(attackStrengthScale);
        double bDuty = UtilityCurves.clamp01(Math.max(0, consecutiveBlockTicks) / 18.0);
        double attackOpportunityCost = 0.12 + 0.56 * scale * scale + 0.42 * bDuty * scale;
        return blockUtility - attackOpportunityCost;
    }

    /**
     * Dimensionless hunting survival margin:
     * {@code M_surv = TTK_death / max(0.5, TTK_kill + t_approach)}.
     * Values {@code >= 2.2} imply the agent can outlast >2.2x the expected kill duration
     * (retaining >54% effective HP on average) across all armor & weapon tiers uniformly.
     */
    public static double computeHuntSurvivalMargin(
        double selfHp,
        double selfAbsorption,
        double selfMeleeDps,
        double targetHp,
        double targetNetDps,
        double approachSec
    ) {
        double selfPool = Math.max(0.5, selfHp + Math.max(0.0, selfAbsorption));
        double ttkKill = Math.max(0.4, targetHp) / Math.max(1.0, selfMeleeDps);
        double ttkDeath = selfPool / Math.max(0.15, targetNetDps);
        return ttkDeath / Math.max(0.5, ttkKill + Math.max(0.0, approachSec));
    }

    /**
     * Estimates the agent's best actual melee DPS across ALL carried melee weapons (Swords, Axes, Tridents —
     * not restricted to SwordItem!).
     */
    public static double estimateBestCarriedMeleeDps(Inventory inv) {
        double bestDps = 2.0; // Unarmed fallback (1 dmg @ ~2 effective hits/s)
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            var item = st.getItem();
            if (!(item instanceof SwordItem || item instanceof AxeItem || item instanceof TridentItem)) continue;
            if (st.isDamageableItem() && (st.getMaxDamage() - st.getDamageValue()) <= 2) continue;

            double baseDmg = 1.0;
            double atkSpeed = 4.0;
            var mods = st.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS,
                net.minecraft.world.item.component.ItemAttributeModifiers.EMPTY);
            for (var entry : mods.modifiers()) {
                if (entry.attribute().equals(Attributes.ATTACK_DAMAGE)) {
                    baseDmg += entry.modifier().amount();
                } else if (entry.attribute().equals(Attributes.ATTACK_SPEED)) {
                    atkSpeed += entry.modifier().amount();
                }
            }
            int sharp = 0;
            ItemEnchantments ench = st.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
            for (var e : ench.entrySet()) {
                if (e.getKey().is(Enchantments.SHARPNESS)) sharp = e.getIntValue();
            }
            double dmg = baseDmg + (sharp > 0 ? (0.5 * sharp + 0.5) : 0.0);
            double dps = dmg * Math.max(0.75, Math.min(2.2, atkSpeed));
            if (dps > bestDps) bestDps = dps;
        }
        return bestDps;
    }

    /**
     * Unified equipment- & target-aware hunting admissibility gate (replaces hardcoded {@code hp >= 13 && SwordTier >= 2}).
     * Automatically adapts from wooden sword vs sheep to iron axe + diamond armor vs skeleton/spider.
     */
    public static boolean isHuntFavorable(AgentPlayer bot, LivingEntity target, double dist) {
        if (target == null || !target.isAlive()) return false;
        double selfMeleeDps = estimateBestCarriedMeleeDps(bot.getInventory());
        // Require a real carried melee tool/weapon against hostile monsters (don't punch skeletons bare-handed)
        boolean hostileArchetype = (target instanceof Monster) || (target instanceof Player);
        if (hostileArchetype && selfMeleeDps < 3.5) return false;

        ThreatProfile prof = ThreatProfile.infer(target);
        double targetHp = Math.max(1.0, target.getHealth());
        double targetSingleHitRaw = 0.0;
        double hitsPerSec = 0.85;

        var atkAttr = target.getAttribute(Attributes.ATTACK_DAMAGE);
        if (atkAttr != null && atkAttr.getValue() > 0.1) {
            targetSingleHitRaw = atkAttr.getValue();
        }
        if (prof.hasRanged()) {
            targetSingleHitRaw = Math.max(targetSingleHitRaw, 4.5);
            hitsPerSec = 0.55; // ~1 arrow per 1.8s
        } else if (hostileArchetype && targetSingleHitRaw < 2.0) {
            targetSingleHitRaw = Math.max(2.5, prof.burstThreat() * 5.0);
        }

        double targetNetDps = targetSingleHitRaw > 0.0
            ? netDamageToEntity(bot, targetSingleHitRaw) * hitsPerSec
            : 0.0;
        double approachSec = prof.hasRanged()
            ? Math.min(3.5, Math.max(0.0, dist - 3.0) / 4.8)
            : (hostileArchetype ? 0.45 : 0.0);

        double margin = computeHuntSurvivalMargin(
            bot.getHealth(), bot.getAbsorptionAmount(), selfMeleeDps, targetHp, targetNetDps, approachSec
        );
        return margin >= 2.2;
    }
}
