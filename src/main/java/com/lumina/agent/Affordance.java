package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.WindChargeItem;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.effect.MobEffects;

/**
 * Capability-driven action/item Affordance model.
 * Declares tactical properties in normalized [0, 1] / physical units so weapons and tactical utility
 * items (wind charge, ender pearl, snowball, cobweb, splash potion, golden apple) compete on one scale.
 */
public interface Affordance {
    enum Category {
        MELEE,
        RANGED,
        SHIELD_BREAK,
        MOBILITY,
        CONTROL,
        HEAL,
        /** Reserved for future PvP terrain manipulation (disabled by policy for now). */
        TERRAIN_ACTION
    }

    /** How a tactical utility item must be aimed/used before it is released. */
    enum UsePolicy {
        /** splash_heal: look down and smash at own feet. */
        AIM_SELF_FEET,
        /** needEscape ender_pearl / wind_charge: use the context-steering escape sector (pearl forward, wind-charge recoil behind). */
        AIM_ESCAPE_SECTOR,
        /** cobweb: useItemOn() the solid face beneath the target's feet. */
        AIM_TARGET_FEET_BLOCK,
        /** snowball / splash_debuff / splash_harm / offensive wind_charge & ender_pearl: ballistic lead. */
        AIM_TARGET_BALLISTIC
    }

    /**
     * Reserved terrain-mutation action flags.
     * TODO: PvP block breaking/cover placement is intentionally disabled in current scope;
     * enable and wire through SensitiveAuditManager when extending PvP terrain destruction.
     */
    enum TerrainAction {
        NONE,
        BREAK_BLOCK,
        PLACE_COVER
    }

    String id();
    Category category();
    double minRange();
    double idealRange();
    double maxRange();
    double windupSec();
    double shieldBreak();
    double knockback();
    double mobilityGain();
    double healValue();
    double controlValue();
    double burstValue();
    default UsePolicy usePolicy() { return UsePolicy.AIM_TARGET_BALLISTIC; }
    default TerrainAction terrainAction() { return TerrainAction.NONE; }

    /** Evaluates normalized utility [0, 1] for this affordance in the given combat context. */
    static double scoreUtility(Affordance a, double dist, double selfHpRatio, double enemyShieldBias, boolean needEscape, boolean needHeal) {
        if (a.category() == Category.TERRAIN_ACTION) return 0.0; // Disabled per current PvP policy
        double rangeFit = UtilityCurves.bell(dist, a.idealRange(), Math.max(1.5, (a.maxRange() - a.minRange()) * 0.45));
        if (dist < a.minRange() * 0.6 || dist > a.maxRange() * 1.2) rangeFit *= 0.2;
        double speedFit = 1.0 - UtilityCurves.linear(a.windupSec(), 0.0, 2.0) * 0.45;
        double power = UtilityCurves.clamp01(
            a.burstValue() * 0.55 + a.shieldBreak() * enemyShieldBias * 0.45
                + a.controlValue() * 0.25 + (needEscape ? a.mobilityGain() * 0.6 : 0.0)
                + (needHeal ? a.healValue() * (1.0 - selfHpRatio) * 0.9 : 0.0)
        );
        return UtilityCurves.combine(rangeFit, speedFit, Math.max(0.15, power));
    }

    /** Describes vanilla tactical utility items (non-weapon) as Affordances. */
    static Affordance inspectUtilityItem(ItemStack stack) {
        if (stack.isEmpty()) return null;
        if (stack.getItem() instanceof WindChargeItem || stack.is(Items.WIND_CHARGE)) {
            return new SimpleAffordance("wind_charge", Category.MOBILITY, 0.5, 4.0, 10.0, 0.1, 0.1, 0.85, 0.85, 0.0, 0.65, 0.25, UsePolicy.AIM_TARGET_BALLISTIC);
        }
        if (stack.is(Items.ENDER_PEARL)) {
            return new SimpleAffordance("ender_pearl", Category.MOBILITY, 4.0, 14.0, 28.0, 0.15, 0.0, 0.0, 1.0, 0.0, 0.2, 0.0, UsePolicy.AIM_TARGET_BALLISTIC);
        }
        if (stack.is(Items.SNOWBALL)) {
            return new SimpleAffordance("snowball", Category.CONTROL, 2.5, 8.0, 18.0, 0.05, 0.0, 0.45, 0.0, 0.0, 0.55, 0.10, UsePolicy.AIM_TARGET_BALLISTIC);
        }
        if (stack.is(Items.COBWEB)) {
            return new SimpleAffordance("cobweb", Category.CONTROL, 0.5, 2.5, 4.2, 0.1, 0.2, 0.0, 0.0, 0.0, 0.95, 0.0, UsePolicy.AIM_TARGET_FEET_BLOCK);
        }
        if (stack.is(Items.GOLDEN_APPLE) || stack.is(Items.ENCHANTED_GOLDEN_APPLE)) {
            boolean ench = stack.is(Items.ENCHANTED_GOLDEN_APPLE);
            return new SimpleAffordance(ench ? "enchanted_golden_apple" : "golden_apple", Category.HEAL, 0.0, 10.0, 64.0, 1.6, 0.0, 0.0, 0.0, ench ? 1.0 : 0.80, 0.0, 0.0, UsePolicy.AIM_SELF_FEET);
        }
        if (stack.is(Items.SPLASH_POTION)) {
            PotionContents pc = stack.get(DataComponents.POTION_CONTENTS);
            if (pc != null) {
                for (var eff : pc.getAllEffects()) {
                    if (eff.getEffect().equals(MobEffects.HEAL) || eff.getEffect().equals(MobEffects.REGENERATION)) {
                        return new SimpleAffordance("splash_heal", Category.HEAL, 0.0, 1.5, 4.0, 0.1, 0.0, 0.0, 0.0, 0.85, 0.0, 0.0, UsePolicy.AIM_SELF_FEET);
                    }
                    if (eff.getEffect().equals(MobEffects.MOVEMENT_SLOWDOWN) || eff.getEffect().equals(MobEffects.WEAKNESS) || eff.getEffect().equals(MobEffects.POISON)) {
                        return new SimpleAffordance("splash_debuff", Category.CONTROL, 1.5, 4.5, 9.0, 0.1, 0.2, 0.0, 0.0, 0.0, 0.80, 0.35, UsePolicy.AIM_TARGET_BALLISTIC);
                    }
                    if (eff.getEffect().equals(MobEffects.HARM)) {
                        return new SimpleAffordance("splash_harm", Category.RANGED, 1.5, 4.5, 9.0, 0.1, 0.8, 0.0, 0.0, 0.0, 0.1, 0.70, UsePolicy.AIM_TARGET_BALLISTIC);
                    }
                }
            }
        }
        return null;
    }

    record SimpleAffordance(
        String id,
        Category category,
        double minRange,
        double idealRange,
        double maxRange,
        double windupSec,
        double shieldBreak,
        double knockback,
        double mobilityGain,
        double healValue,
        double controlValue,
        double burstValue,
        UsePolicy usePolicy
    ) implements Affordance {
        /** Backwards-compatible constructor for weapons and other non-thrown affordances. */
        public SimpleAffordance(
            String id,
            Category category,
            double minRange,
            double idealRange,
            double maxRange,
            double windupSec,
            double shieldBreak,
            double knockback,
            double mobilityGain,
            double healValue,
            double controlValue,
            double burstValue
        ) {
            this(id, category, minRange, idealRange, maxRange, windupSec, shieldBreak, knockback,
                mobilityGain, healValue, controlValue, burstValue, UsePolicy.AIM_TARGET_BALLISTIC);
        }
    }
}
