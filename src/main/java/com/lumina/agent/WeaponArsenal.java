package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ArrowItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.GameType;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Logical Weapon Arsenal (IAUS Response-Curve + Affordance-Driven):
 * - Keeps fingerprint-cached incremental rebuild & isomorphic weapon deduplication.
 * - Replaces magic additive constants (+40/-32/+22) with normalized [0, 1] UtilityCurves + compensated products.
 * - Incorporates opponent habit bias (shieldRate -> boosts Axe/Piercing Crossbow).
 * - Evaluates tactical utility items (wind charge, ender pearl, snowball, cobweb, splash potion, golden apple)
 *   as first-class Affordances alongside weapons.
 */
public final class WeaponArsenal {

    public enum WeaponMode {
        MELEE,
        SHIELD_BREAK,
        THROW_TRIDENT,
        SHOOT_BOW,
        SHOOT_CROSSBOW,
        USE_UTILITY
    }

    public enum WeaponKind {
        SWORD,
        AXE,
        TRIDENT,
        MACE,
        BOW,
        CROSSBOW
    }

    public record WeaponEntry(
        int slot,
        WeaponKind kind,
        String specKey,
        double baseDamage,
        double attackSpeed,
        int remainingDurability,
        boolean unbreakable,
        boolean charged,
        int sharpness,
        int smite,
        int bane,
        int impaling,
        int fireAspect,
        int sweeping,
        int knockback,
        int power,
        int flame,
        int infinity,
        int punch,
        int quickCharge,
        int multishot,
        int piercing,
        int loyalty,
        int channeling,
        int density,
        int breach
    ) {
        public boolean canThrowTrident() {
            return kind == WeaponKind.TRIDENT && loyalty >= 1;
        }

        public double durabilityMultiplier() {
            if (unbreakable || remainingDurability < 0) return 1.0;
            return UtilityCurves.linear(remainingDurability, 2.0, 20.0) * 0.85 + 0.15;
        }

        /** Exposes this weapon + mode as a normalized Affordance descriptor. */
        public Affordance toAffordance(WeaponMode mode) {
            return switch (mode) {
                case MELEE -> new Affordance.SimpleAffordance(
                    specKey, Affordance.Category.MELEE,
                    0.5, 2.4, 4.2,
                    1.0 / Math.max(0.6, attackSpeed),
                    kind == WeaponKind.AXE ? 0.9 : 0.0,
                    UtilityCurves.clamp01(knockback * 0.35),
                    0.0, 0.0, 0.0,
                    UtilityCurves.clamp01((baseDamage + sharpness * 0.6 + breach * 0.5) / 14.0)
                );
                case SHIELD_BREAK -> new Affordance.SimpleAffordance(
                    specKey, Affordance.Category.SHIELD_BREAK,
                    0.5, 2.4, 3.9,
                    1.0 / Math.max(0.6, attackSpeed),
                    1.0, 0.1, 0.0, 0.0, 0.0,
                    UtilityCurves.clamp01((baseDamage + sharpness * 0.6) / 14.0)
                );
                case THROW_TRIDENT -> new Affordance.SimpleAffordance(
                    specKey, Affordance.Category.RANGED,
                    3.6, 12.0, 26.0,
                    0.55, 0.0, 0.1, 0.0, 0.0, 0.0,
                    UtilityCurves.clamp01((8.0 + impaling * 1.5 + channeling * 3.0) / 18.0)
                );
                case SHOOT_BOW -> new Affordance.SimpleAffordance(
                    specKey, Affordance.Category.RANGED,
                    4.0, 14.0, 36.0,
                    1.0, 0.0, UtilityCurves.clamp01(punch * 0.4),
                    0.0, 0.0, 0.0,
                    UtilityCurves.clamp01((9.0 * (1.0 + (power > 0 ? 0.25 * (power + 1) : 0.0)) + flame * 2.5) / 24.0)
                );
                case SHOOT_CROSSBOW -> new Affordance.SimpleAffordance(
                    specKey, Affordance.Category.RANGED,
                    charged ? 1.5 : 4.5,
                    13.0, 34.0,
                    charged ? 0.05 : Math.max(0.25, 1.25 - 0.25 * quickCharge),
                    piercing > 0 ? 0.95 : 0.0,
                    0.0, 0.0, 0.0,
                    multishot > 0 ? 0.4 : 0.0,
                    UtilityCurves.clamp01((9.0 + piercing * 1.5 + multishot * 3.5) / 18.0)
                );
                case USE_UTILITY -> new Affordance.SimpleAffordance(
                    specKey, Affordance.Category.CONTROL, 0.5, 4.0, 12.0, 0.1, 0.0, 0.0, 0.0, 0.0, 0.5, 0.1
                );
            };
        }
    }

    public record WeaponChoice(
        int slot,
        WeaponMode mode,
        @Nullable WeaponEntry entry,
        double score,
        boolean hardOverride
    ) {}

    private long cachedFingerprint = Long.MIN_VALUE;
    private final List<WeaponEntry> entries = new ArrayList<>();
    private int lastSelectedSlot = -1;
    private WeaponMode lastSelectedMode = WeaponMode.MELEE;
    private int lastSwitchTick = -100;

    public void refreshIfNeeded(Inventory inv) {
        long fp = computeInventoryWeaponFingerprint(inv);
        if (fp == cachedFingerprint) return;
        cachedFingerprint = fp;
        rebuild(inv);
    }

    public List<WeaponEntry> getEntries() {
        return entries;
    }

    @Nullable
    public WeaponEntry findUnchargedCrossbow() {
        for (WeaponEntry e : entries) {
            if (e.kind == WeaponKind.CROSSBOW && !e.charged && e.durabilityMultiplier() > 0.2) {
                return e;
            }
        }
        return null;
    }

    public boolean hasAnyRanged(Inventory inv, boolean creative) {
        refreshIfNeeded(inv);
        int arrows = creative ? 64 : countArrows(inv);
        for (WeaponEntry e : entries) {
            if (e.canThrowTrident()) return true;
            if (e.kind == WeaponKind.BOW && arrows > 0) return true;
            if (e.kind == WeaponKind.CROSSBOW && (e.charged || arrows > 0)) return true;
        }
        return false;
    }

    public static int countArrows(Inventory inv) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof ArrowItem) total += st.getCount();
        }
        for (ItemStack st : inv.offhand) {
            if (!st.isEmpty() && st.getItem() instanceof ArrowItem) total += st.getCount();
        }
        return total;
    }

    public static int countEmptyMainSlots(Inventory inv) {
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) empty++;
        }
        return empty;
    }

    public static int staticWeaponScore(ItemStack st) {
        WeaponEntry e = inspectStack(-1, st);
        if (e == null || e.kind == WeaponKind.BOW || e.kind == WeaponKind.CROSSBOW) return 0;
        double dmg = e.baseDamage + (e.sharpness > 0 ? 0.5 * e.sharpness + 0.5 : 0) + e.fireAspect * 1.5;
        double dps = dmg * Math.max(0.8, e.attackSpeed);
        if (e.kind == WeaponKind.TRIDENT) dps += e.loyalty * 3.0 + e.impaling * 1.5;
        return (int) Math.round(dps * 10.0 * e.durabilityMultiplier());
    }

    /** Backwards-compatible overload without TacticalBlackboard. */
    public WeaponChoice selectBestForTarget(
        AgentPlayer bot, LivingEntity target, double reachDist,
        boolean safelyPillared, int nearbyEnemyCount, int nearbyAllyCount, boolean tridentReturnLocked
    ) {
        return selectBestForTarget(bot, target, reachDist, safelyPillared, nearbyEnemyCount, nearbyAllyCount, tridentReturnLocked, null);
    }

    /**
     * IAUS Normalized Utility Weapon Selection with hysteresis anti-flutter and opponent habit modulation.
     */
    public WeaponChoice selectBestForTarget(
        AgentPlayer bot,
        LivingEntity target,
        double reachDist,
        boolean safelyPillared,
        int nearbyEnemyCount,
        int nearbyAllyCount,
        boolean tridentReturnLocked,
        @Nullable TacticalBlackboard tbb
    ) {
        Inventory inv = bot.getInventory();
        refreshIfNeeded(inv);

        long now = System.currentTimeMillis();
        TacticalBlackboard.EntityBelief belief = tbb != null ? tbb.getBelief(target.getUUID()) : null;
        double shieldBias = belief != null ? belief.habits.shieldRate : 0.0;
        boolean perceivedBlocking = tbb != null
            ? tbb.perceptionQueue.isPerceivedRaisingShield(target.getUUID(), now)
            : target.isBlocking();
        if (perceivedBlocking) shieldBias = Math.max(shieldBias, 0.95);

        boolean creative = bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE;
        int arrows = creative ? 64 : countArrows(inv);
        double dy = target.getY() - bot.getY();
        boolean airborneOrHigh = dy > 3.2 || (!target.onGround() && dy > 2.2);
        boolean targetFireImmune = target.fireImmune() || target.isInWaterOrRain();
        boolean targetUndead = target.getType().is(EntityTypeTags.SENSITIVE_TO_SMITE);
        boolean targetArthropod = target.getType().is(EntityTypeTags.SENSITIVE_TO_BANE_OF_ARTHROPODS);
        boolean targetAquatic = target.getType().is(EntityTypeTags.SENSITIVE_TO_IMPALING) || target.isInWaterOrRain();
        boolean isExplosive = belief != null && belief.profile.explosive();
        boolean isThunder = bot.serverLevel().isThundering() && bot.serverLevel().canSeeSky(target.blockPosition());

        // Hard Rule 1: Perceived active shield in melee range -> instant Axe shield-break
        if (perceivedBlocking && reachDist <= 3.9) {
            WeaponEntry bestAxe = null;
            double bestAxeScore = -1.0;
            for (WeaponEntry e : entries) {
                if (e.kind == WeaponKind.AXE) {
                    double s = (e.baseDamage + e.sharpness) * e.durabilityMultiplier();
                    if (s > bestAxeScore) {
                        bestAxeScore = s;
                        bestAxe = e;
                    }
                }
            }
            if (bestAxe != null) {
                int hotbarSlot = ensureInHotbar(inv, bestAxe.slot, 0);
                lastSelectedSlot = hotbarSlot;
                lastSelectedMode = WeaponMode.SHIELD_BREAK;
                lastSwitchTick = bot.tickCount;
                return new WeaponChoice(hotbarSlot, WeaponMode.SHIELD_BREAK, bestAxe, 1.0, true);
            }
        }

        // Hard Rule 2: Close-range emergency melee override (unless holding an already-loaded crossbow)
        boolean holdingPreloadedNow = false;
        if (lastSelectedSlot >= 0 && lastSelectedSlot < 9) {
            ItemStack curSt = inv.getItem(lastSelectedSlot);
            if (curSt.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(curSt)) {
                holdingPreloadedNow = true;
            }
        }
        if (reachDist <= 4.2 && !airborneOrHigh && !holdingPreloadedNow) {
            WeaponEntry bestMelee = null;
            double bestMeleeU = -1.0;
            for (WeaponEntry e : entries) {
                if (isMeleeKind(e.kind)) {
                    double u = utilityMelee(e, reachDist, false, safelyPillared, targetUndead, targetArthropod,
                        targetAquatic, targetFireImmune, isExplosive, nearbyEnemyCount, nearbyAllyCount, bot.fallDistance, shieldBias);
                    if (u > bestMeleeU) {
                        bestMeleeU = u;
                        bestMelee = e;
                    }
                }
            }
            if (bestMelee != null) {
                int hotbarSlot = ensureInHotbar(inv, bestMelee.slot, 0);
                lastSelectedSlot = hotbarSlot;
                lastSelectedMode = WeaponMode.MELEE;
                lastSwitchTick = bot.tickCount;
                return new WeaponChoice(hotbarSlot, WeaponMode.MELEE, bestMelee, Math.min(1.0, bestMeleeU + 0.15), true);
            }
        }

        WeaponEntry bestEntry = null;
        WeaponMode bestMode = WeaponMode.MELEE;
        double bestU = -1.0;
        WeaponEntry currentEntry = null;
        double currentU = -1.0;

        for (WeaponEntry e : entries) {
            if (isMeleeKind(e.kind)) {
                double u = utilityMelee(e, reachDist, airborneOrHigh, safelyPillared, targetUndead, targetArthropod,
                    targetAquatic, targetFireImmune, isExplosive, nearbyEnemyCount, nearbyAllyCount, bot.fallDistance, shieldBias);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.MELEE) {
                    currentEntry = e;
                    currentU = u;
                }
                if (u > bestU) {
                    bestU = u;
                    bestEntry = e;
                    bestMode = WeaponMode.MELEE;
                }
            }
            if (e.canThrowTrident() && !tridentReturnLocked && reachDist > 3.6) {
                double u = utilityTridentThrow(e, reachDist, airborneOrHigh, targetAquatic, isThunder);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.THROW_TRIDENT) {
                    currentEntry = e;
                    currentU = u;
                }
                if (u > bestU) {
                    bestU = u;
                    bestEntry = e;
                    bestMode = WeaponMode.THROW_TRIDENT;
                }
            }
            if (e.kind == WeaponKind.BOW && arrows > 0) {
                double u = utilityBow(e, reachDist, airborneOrHigh, arrows, targetFireImmune);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.SHOOT_BOW) {
                    currentEntry = e;
                    currentU = u;
                }
                if (u > bestU) {
                    bestU = u;
                    bestEntry = e;
                    bestMode = WeaponMode.SHOOT_BOW;
                }
            }
            if (e.kind == WeaponKind.CROSSBOW && (e.charged || arrows > 0)) {
                double u = utilityCrossbow(e, reachDist, airborneOrHigh, shieldBias, nearbyEnemyCount, safelyPillared);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.SHOOT_CROSSBOW) {
                    currentEntry = e;
                    currentU = u;
                }
                if (u > bestU) {
                    bestU = u;
                    bestEntry = e;
                    bestMode = WeaponMode.SHOOT_CROSSBOW;
                }
            }
        }

        if (bestEntry == null) {
            return new WeaponChoice(inv.selected, WeaponMode.MELEE, null, 0.0, false);
        }

        boolean emergencyModeFlip = (airborneOrHigh && lastSelectedMode == WeaponMode.MELEE && bestMode != WeaponMode.MELEE)
            || (reachDist <= 3.3 && lastSelectedMode != WeaponMode.MELEE && bestMode == WeaponMode.MELEE);

        if (!emergencyModeFlip && currentEntry != null
            && (bestEntry.slot != currentEntry.slot || bestMode != lastSelectedMode)) {
            int ticksSinceSwitch = bot.tickCount - lastSwitchTick;
            if (ticksSinceSwitch < 15 || bestU < currentU + 0.08) {
                bestEntry = currentEntry;
                bestMode = lastSelectedMode;
                bestU = currentU;
            }
        }

        int preferredHotbar = (bestMode == WeaponMode.MELEE) ? 0 : 1;
        int hotbarSlot = ensureInHotbar(inv, bestEntry.slot, preferredHotbar);
        if (hotbarSlot != lastSelectedSlot || bestMode != lastSelectedMode) {
            lastSelectedSlot = hotbarSlot;
            lastSelectedMode = bestMode;
            lastSwitchTick = bot.tickCount;
        }
        return new WeaponChoice(hotbarSlot, bestMode, bestEntry, bestU, emergencyModeFlip);
    }

    /** Evaluates best non-weapon tactical utility item (wind charge / ender pearl / snowball / cobweb / splash potion / gapple). */
    @Nullable
    public static UtilityPick selectBestUtilityItem(
        AgentPlayer bot, double dist, double enemyShieldBias, boolean needEscape, boolean needHeal
    ) {
        Inventory inv = bot.getInventory();
        double selfHpRatio = UtilityCurves.clamp01(bot.getHealth() / Math.max(1.0, bot.getMaxHealth()));
        int bestSlot = -1;
        Affordance bestAff = null;
        double bestU = 0.62; // Minimum threshold so utility items only trigger when genuinely valuable
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || bot.getCooldowns().isOnCooldown(st)) continue;
            Affordance aff = Affordance.inspectUtilityItem(st);
            if (aff == null) continue;
            double u = Affordance.scoreUtility(aff, dist, selfHpRatio, enemyShieldBias, needEscape, needHeal);
            if (u > bestU) {
                bestU = u;
                bestSlot = i;
                bestAff = aff;
            }
        }
        return bestSlot >= 0 ? new UtilityPick(bestSlot, bestAff, bestU) : null;
    }

    public record UtilityPick(int hotbarSlot, Affordance affordance, double utility) {}

    private static boolean isMeleeKind(WeaponKind k) {
        return k == WeaponKind.SWORD || k == WeaponKind.AXE || k == WeaponKind.TRIDENT || k == WeaponKind.MACE;
    }

    private double utilityMelee(
        WeaponEntry e, double dist, boolean airborneOrHigh, boolean safelyPillared,
        boolean undead, boolean arthropod, boolean aquatic, boolean fireImmune,
        boolean isExplosive, int nearbyEnemies, int nearbyAllies, float fallDistance, double shieldBias
    ) {
        double dmg = e.baseDamage
            + (e.sharpness > 0 ? 0.5 * e.sharpness + 0.5 : 0.0)
            + (undead ? 2.5 * e.smite : 0.0)
            + (arthropod ? 2.5 * e.bane : 0.0)
            + (aquatic ? 2.5 * e.impaling : 0.0)
            + (!fireImmune ? 2.5 * e.fireAspect : 0.0);
        if (e.kind == WeaponKind.MACE && fallDistance > 1.5f) {
            dmg += fallDistance * (3.5 + 0.5 * e.density);
        }
        double dps = dmg * Math.max(0.75, e.attackSpeed);
        if (e.kind == WeaponKind.SWORD && e.sweeping > 0 && nearbyEnemies >= 2) {
            dps *= (1.0 + 0.25 * e.sweeping * Math.min(nearbyEnemies - 1, 3));
        }

        double dpsFactor = UtilityCurves.logistic(dps, 11.0, 0.22);
        double rangeFactor = airborneOrHigh ? 0.12 : UtilityCurves.logistic(dist, 5.8, -0.55);
        double tacticFactor = 0.72;
        if (e.kind == WeaponKind.AXE && shieldBias > 0.25) tacticFactor += 0.26 * shieldBias;
        if (e.knockback > 0) {
            if (isExplosive) tacticFactor += 0.14 * Math.min(2, e.knockback);
            else if (safelyPillared) tacticFactor -= 0.12 * Math.min(2, e.knockback);
        }
        if (e.kind == WeaponKind.SWORD && e.sweeping > 0 && nearbyAllies > 0) {
            tacticFactor -= 0.35;
        }
        return UtilityCurves.combine(dpsFactor, rangeFactor, UtilityCurves.clamp01(tacticFactor), e.durabilityMultiplier());
    }

    private double utilityTridentThrow(WeaponEntry e, double dist, boolean airborneOrHigh, boolean aquatic, boolean isThunder) {
        double dmg = 8.0 + (aquatic ? 2.5 * e.impaling : 0.0) + (isThunder && e.channeling > 0 ? 12.0 : 0.0);
        double powerFactor = UtilityCurves.logistic(dmg, 10.0, 0.25) * (0.72 + 0.08 * Math.min(3, e.loyalty));
        double rangeFactor = UtilityCurves.bell(dist, 13.0, 8.5);
        if (dist <= 3.6) rangeFactor *= 0.25;
        if (airborneOrHigh) rangeFactor = Math.max(rangeFactor, 0.85);
        return UtilityCurves.combine(powerFactor, rangeFactor, e.durabilityMultiplier());
    }

    private double utilityBow(WeaponEntry e, double dist, boolean airborneOrHigh, int arrows, boolean fireImmune) {
        double mult = e.power > 0 ? (1.0 + 0.25 * (e.power + 1)) : 1.0;
        double dmg = 9.0 * mult + (!fireImmune && e.flame > 0 ? 4.5 : 0.0);
        double powerFactor = UtilityCurves.logistic(dmg, 11.0, 0.20);
        double rangeFactor = UtilityCurves.logistic(dist, 6.2, 0.50);
        if (airborneOrHigh) rangeFactor = Math.max(rangeFactor, 0.88);
        double ammoFactor = e.infinity > 0 ? 1.0 : UtilityCurves.linear(arrows, 0.0, 8.0) * 0.65 + 0.35;
        double kiteBonus = (e.punch > 0 && dist < 9.0) ? 0.12 : 0.0;
        return UtilityCurves.combine(powerFactor, rangeFactor, ammoFactor, e.durabilityMultiplier(), UtilityCurves.clamp01(0.85 + kiteBonus));
    }

    private double utilityCrossbow(WeaponEntry e, double dist, boolean airborneOrHigh, double shieldBias, int nearbyEnemies, boolean safelyPillared) {
        double loadSec = e.charged ? 0.0 : Math.max(0.25, 1.25 - 0.25 * e.quickCharge);
        double powerFactor = UtilityCurves.logistic(e.charged ? 18.0 : (11.0 / Math.max(0.6, loadSec + 0.45)), 11.0, 0.20);
        double rangeFactor = e.charged
            ? UtilityCurves.logistic(dist, 2.0, 0.45)
            : UtilityCurves.logistic(dist, 6.5, 0.55);
        if (airborneOrHigh) rangeFactor = Math.max(rangeFactor, 0.90);
        double enchantFactor = 0.72;
        if (e.multishot > 0 && nearbyEnemies >= 2) enchantFactor += 0.24;
        if (e.piercing > 0) enchantFactor += 0.28 * shieldBias + (nearbyEnemies >= 2 ? 0.12 : 0.0);
        if (!e.charged && dist < 6.0 && !safelyPillared) enchantFactor -= 0.25;
        return UtilityCurves.combine(powerFactor, rangeFactor, UtilityCurves.clamp01(enchantFactor), e.durabilityMultiplier());
    }

    private void rebuild(Inventory inv) {
        entries.clear();
        Map<String, WeaponEntry> dedup = new LinkedHashMap<>();
        for (int i = 0; i < 36; i++) {
            WeaponEntry candidate = inspectStack(i, inv.getItem(i));
            if (candidate == null) continue;
            WeaponEntry prev = dedup.get(candidate.specKey);
            if (prev == null || isBetterRepresentative(candidate, prev)) {
                dedup.put(candidate.specKey, candidate);
            }
        }
        entries.addAll(dedup.values());
    }

    private boolean isBetterRepresentative(WeaponEntry a, WeaponEntry b) {
        boolean aSafe = a.unbreakable || a.remainingDurability < 0 || a.remainingDurability > 12;
        boolean bSafe = b.unbreakable || b.remainingDurability < 0 || b.remainingDurability > 12;
        if (aSafe != bSafe) return aSafe;
        boolean aHot = a.slot < 9;
        boolean bHot = b.slot < 9;
        if (aHot != bHot) return aHot;
        return a.remainingDurability > b.remainingDurability;
    }

    @Nullable
    public static WeaponEntry inspectStack(int slot, ItemStack stack) {
        if (stack.isEmpty()) return null;
        var item = stack.getItem();
        WeaponKind kind;
        if (item instanceof SwordItem) kind = WeaponKind.SWORD;
        else if (item instanceof AxeItem) kind = WeaponKind.AXE;
        else if (item instanceof TridentItem) kind = WeaponKind.TRIDENT;
        else if (item instanceof MaceItem) kind = WeaponKind.MACE;
        else if (item instanceof BowItem) kind = WeaponKind.BOW;
        else if (item instanceof CrossbowItem) kind = WeaponKind.CROSSBOW;
        else return null;

        final double[] dmg = {1.0};
        final double[] spd = {4.0};
        stack.forEachModifier(EquipmentSlot.MAINHAND, (attr, mod) -> {
            if (attr.is(Attributes.ATTACK_DAMAGE)) dmg[0] += mod.amount();
            else if (attr.is(Attributes.ATTACK_SPEED)) spd[0] += mod.amount();
        });

        int sharpness = 0, smite = 0, bane = 0, impaling = 0, fireAspect = 0, sweeping = 0, knockback = 0;
        int power = 0, flame = 0, infinity = 0, punch = 0;
        int quickCharge = 0, multishot = 0, piercing = 0, loyalty = 0, channeling = 0, density = 0, breach = 0;

        TreeMap<String, Integer> combatEnchants = new TreeMap<>();
        ItemEnchantments ench = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        for (var entry : ench.entrySet()) {
            String path = entry.getKey().unwrapKey().map(k -> k.location().getPath()).orElse("");
            int lvl = entry.getIntValue();
            switch (path) {
                case "sharpness" -> { sharpness = lvl; combatEnchants.put(path, lvl); }
                case "smite" -> { smite = lvl; combatEnchants.put(path, lvl); }
                case "bane_of_arthropods" -> { bane = lvl; combatEnchants.put(path, lvl); }
                case "impaling" -> { impaling = lvl; combatEnchants.put(path, lvl); }
                case "fire_aspect" -> { fireAspect = lvl; combatEnchants.put(path, lvl); }
                case "sweeping_edge" -> { sweeping = lvl; combatEnchants.put(path, lvl); }
                case "knockback" -> { knockback = lvl; combatEnchants.put(path, lvl); }
                case "power" -> { power = lvl; combatEnchants.put(path, lvl); }
                case "flame" -> { flame = lvl; combatEnchants.put(path, lvl); }
                case "infinity" -> { infinity = lvl; combatEnchants.put(path, lvl); }
                case "punch" -> { punch = lvl; combatEnchants.put(path, lvl); }
                case "quick_charge" -> { quickCharge = lvl; combatEnchants.put(path, lvl); }
                case "multishot" -> { multishot = lvl; combatEnchants.put(path, lvl); }
                case "piercing" -> { piercing = lvl; combatEnchants.put(path, lvl); }
                case "loyalty" -> { loyalty = lvl; combatEnchants.put(path, lvl); }
                case "channeling" -> { channeling = lvl; combatEnchants.put(path, lvl); }
                case "density" -> { density = lvl; combatEnchants.put(path, lvl); }
                case "breach" -> { breach = lvl; combatEnchants.put(path, lvl); }
                default -> {}
            }
        }

        boolean charged = false;
        if (kind == WeaponKind.CROSSBOW) {
            ChargedProjectiles cp = stack.get(DataComponents.CHARGED_PROJECTILES);
            charged = cp != null && !cp.isEmpty();
        }

        boolean unbreakable = stack.has(DataComponents.UNBREAKABLE);
        int remDur = stack.isDamageableItem() ? (stack.getMaxDamage() - stack.getDamageValue()) : -1;
        String itemId = BuiltInRegistries.ITEM.getKey(item).getPath();
        StringBuilder key = new StringBuilder(itemId);
        for (var e : combatEnchants.entrySet()) key.append('|').append(e.getKey()).append(':').append(e.getValue());
        if (kind == WeaponKind.CROSSBOW) key.append(charged ? "|C" : "|U");

        return new WeaponEntry(
            slot, kind, key.toString(),
            Math.max(1.0, dmg[0]), Math.max(0.5, spd[0]),
            remDur, unbreakable, charged,
            sharpness, smite, bane, impaling, fireAspect, sweeping, knockback,
            power, flame, infinity, punch,
            quickCharge, multishot, piercing, loyalty, channeling, density, breach
        );
    }

    private long computeInventoryWeaponFingerprint(Inventory inv) {
        long h = 1469598103934665603L;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                h = (h ^ i) * 1099511628211L;
                continue;
            }
            var item = st.getItem();
            if (item instanceof SwordItem || item instanceof AxeItem || item instanceof TridentItem
                || item instanceof MaceItem || item instanceof BowItem || item instanceof CrossbowItem) {
                h = (h ^ (i * 31L + BuiltInRegistries.ITEM.getId(item))) * 1099511628211L;
                h = (h ^ st.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).hashCode()) * 1099511628211L;
                int durBucket = st.isDamageableItem() ? (st.getMaxDamage() - st.getDamageValue()) / 8 : 0;
                h = (h ^ durBucket) * 1099511628211L;
                if (item instanceof CrossbowItem) {
                    ChargedProjectiles cp = st.get(DataComponents.CHARGED_PROJECTILES);
                    h = (h ^ (cp != null && !cp.isEmpty() ? 997 : 13)) * 1099511628211L;
                }
            }
        }
        return h;
    }

    private int ensureInHotbar(Inventory inv, int slot, int preferredHotbar) {
        if (slot >= 0 && slot < 9) return slot;
        int target = preferredHotbar;
        if (inv.getItem(target).is(Items.WATER_BUCKET)) {
            target = (preferredHotbar == 0) ? 1 : 0;
        }
        ItemStack tmp = inv.getItem(target).copy();
        inv.setItem(target, inv.getItem(slot).copy());
        inv.setItem(slot, tmp);
        cachedFingerprint = Long.MIN_VALUE;
        return target;
    }
}
