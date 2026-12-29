package com.lumina.agent;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.AbstractSkeleton;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Drowned;
import net.minecraft.world.entity.monster.Pillager;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TridentItem;

/**
 * Capability-driven ThreatProfile (replaces instanceof IronGolem / Skeleton / Creeper scatter).
 * Infers tactical physics properties from entity attributes, held items, and dimensions so
 * behaviors like "pillar up against tall low-mobility melee brutes" generalize to Wardens,
 * Ravagers, Iron Golems, and modded bosses automatically.
 */
public record ThreatProfile(
    double effectiveReach,
    boolean hasRanged,
    double verticalMobility,
    double burstThreat,
    double speed,
    boolean explosive,
    boolean canManipulateBlocks
) {
    /** Backwards-compatible 6-arg constructor (defaults to non-block-manipulating NPC). */
    public ThreatProfile(
        double effectiveReach, boolean hasRanged, double verticalMobility,
        double burstThreat, double speed, boolean explosive
    ) {
        this(effectiveReach, hasRanged, verticalMobility, burstThreat, speed, explosive, false);
    }

    /**
     * Pure vanilla ranged-capability rule: weapon-gated RangedAttackMobs (Drowned, Skeleton, Pillager)
     * ONLY possess ranged capability when actually holding a ranged weapon (eliminates false ranged flags on unarmed Drowned!).
     */
    static boolean inferHasRangedCapability(
        boolean holdingRangedWeapon, boolean isRangedAttackMob, boolean isWeaponGatedRangedMob
    ) {
        return holdingRangedWeapon || (!isWeaponGatedRangedMob && isRangedAttackMob);
    }

    private static boolean isRangedWeaponStack(ItemStack st) {
        return !st.isEmpty() && (st.getItem() instanceof BowItem
            || st.getItem() instanceof CrossbowItem
            || st.getItem() instanceof TridentItem);
    }

    /** Centralized trait inference — the single place allowed to inspect mob archetype traits. */
    public static ThreatProfile infer(LivingEntity le) {
        double speed = 0.23;
        var speedAttr = le.getAttribute(Attributes.MOVEMENT_SPEED);
        if (speedAttr != null) speed = speedAttr.getValue();

        double atkDmg = 2.0;
        var atkAttr = le.getAttribute(Attributes.ATTACK_DAMAGE);
        if (atkAttr != null) atkDmg = atkAttr.getValue();

        // Effective melee reach scales naturally with bounding box width & height
        double effectiveReach = Math.max(2.2, Math.min(4.8, 1.5 + le.getBbWidth() * 0.9 + le.getBbHeight() * 0.35));

        boolean holdingRanged = isRangedWeaponStack(le.getMainHandItem()) || isRangedWeaponStack(le.getOffhandItem());
        boolean weaponGatedRanged = (le instanceof Drowned)
            || (le instanceof AbstractSkeleton)
            || (le instanceof Pillager);
        boolean hasRanged = inferHasRangedCapability(holdingRanged, le instanceof RangedAttackMob, weaponGatedRanged);
        boolean canManipulateBlocks = (le instanceof net.minecraft.world.entity.player.Player);

        // Vertical mobility estimate: flyers/climbers/players vs heavy ground brutes
        double verticalMobility = 0.35;
        if (le.isNoGravity()) verticalMobility = 1.0;
        else if (canManipulateBlocks) verticalMobility = 0.95;
        else if (le.getBbHeight() >= 2.3 && speed <= 0.28) verticalMobility = 0.1; // heavy bruiser cannot jump/pillar
        else if (speed > 0.30) verticalMobility = 0.65;

        // Explosive trait concentrated here (no scattered instanceof Creeper outside profile inference)
        boolean explosive = (le instanceof Creeper);

        double burstThreat = explosive
            ? 2.2
            : UtilityCurves.clamp01((atkDmg + (hasRanged ? 4.0 : 0.0)) / 18.0) * 1.6;

        return new ThreatProfile(effectiveReach, hasRanged, verticalMobility, burstThreat, speed, explosive, canManipulateBlocks);
    }

    /**
     * Entity Capability Manifold kappa_cap in [0, 1]:
     * - Players (canManipulateBlocks) can pillar, bridge, dig, and pearl -> 1.0 (Euclidean distance is real threat).
     * - Flying/no-gravity mobs bypass ground obstacles -> 0.90.
     * - Ranged entities with direct LOS project threat across water/elevation -> 0.85.
     * - Ground melee NPCs are bounded by jump height, water drag, and pathing -> 0.0.
     */
    public double capabilityManifold(boolean hasRangedLos) {
        if (canManipulateBlocks) return 1.0;
        if (verticalMobility >= 0.90) return 0.90;
        if (hasRanged && hasRangedLos) return 0.85;
        return 0.0;
    }

    /** Normalized base power rating derived from physical threat attributes (no magic mob-type switch). */
    public double basePowerRating() {
        double reachF = UtilityCurves.linear(effectiveReach, 2.0, 4.8);
        double burstF = UtilityCurves.clamp01(burstThreat / 1.6);
        double rangedBonus = hasRanged ? 0.35 : 0.0;
        double boomBonus = explosive ? 0.55 : 0.0;
        return 0.8 + reachF * 0.55 + burstF * 1.15 + rangedBonus + boomBonus;
    }

    /** Emergent tactic: pillar up if enemy is a high-burst melee threat with low vertical mobility and no ranged. */
    public boolean favorsVerticalEscape() {
        return !hasRanged && !explosive && verticalMobility <= 0.20 && burstThreat >= 0.70;
    }

    /**
     * Physics-derived vertical safety clearance above target feet based on target's actual hitbox height
     * (replaces hardcoded 3-block Iron Golem pillar macro; scales automatically to Ravagers, Golems, Wardens, bosses!).
     */
    public int recommendedVerticalClearanceBlocks(LivingEntity le) {
        double targetTop = le.getBbHeight() + 0.45;
        return Math.max(2, Math.min(4, (int) Math.ceil(targetTop)));
    }

    public boolean isImminentExplosion(LivingEntity le) {
        return explosive && (le instanceof Creeper c) && c.getSwellDir() > 0;
    }
}
