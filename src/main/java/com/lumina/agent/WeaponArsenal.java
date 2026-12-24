package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Creeper;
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
 * Logical Weapon Arsenal with:
 * - Fingerprint-cached incremental rebuild (only rebuilds when inventory weapons change)
 * - Isomorphic deduplication (10 identical enchanted swords collapse into 1 logical slot)
 * - Real MC 1.21.4 attribute damage/speed + combat-effective enchantment evaluation
 * - Multi-dimensional tactical scoring (melee, shield break, loyalty trident, bow, multishot/piercing/preloaded crossbow)
 * - Strict Loyalty-only trident throw policy & hysteresis anti-flutter switching
 */
public final class WeaponArsenal {

    public enum WeaponMode {
        MELEE,
        SHIELD_BREAK,
        THROW_TRIDENT,
        SHOOT_BOW,
        SHOOT_CROSSBOW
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
            // Strict policy: only Loyalty tridents may be thrown; non-loyalty tridents are melee-only!
            return kind == WeaponKind.TRIDENT && loyalty >= 1;
        }

        public double durabilityMultiplier() {
            if (unbreakable || remainingDurability < 0) return 1.0;
            if (remainingDurability <= 5) return 0.15;
            if (remainingDurability <= 15) return 0.70;
            return 1.0;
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
            if (e.kind == WeaponKind.BOW && (arrows > 0)) return true;
            if (e.kind == WeaponKind.CROSSBOW && (e.charged || arrows > 0)) return true;
        }
        return false;
    }

    public static int countArrows(Inventory inv) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof ArrowItem) {
                total += st.getCount();
            }
        }
        for (ItemStack st : inv.offhand) {
            if (!st.isEmpty() && st.getItem() instanceof ArrowItem) {
                total += st.getCount();
            }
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

    /**
     * Static melee weapon score for InventoryManager hotbar promotion.
     */
    public static int staticWeaponScore(ItemStack st) {
        WeaponEntry e = inspectStack(-1, st);
        if (e == null) return 0;
        if (e.kind == WeaponKind.BOW || e.kind == WeaponKind.CROSSBOW) return 0;
        double dmg = e.baseDamage + (e.sharpness > 0 ? 0.5 * e.sharpness + 0.5 : 0) + e.fireAspect * 1.5;
        double dps = dmg * Math.max(0.8, e.attackSpeed);
        if (e.kind == WeaponKind.TRIDENT) dps += e.loyalty * 3.0 + e.impaling * 1.5;
        return (int) Math.round(dps * 10.0 * e.durabilityMultiplier());
    }

    /**
     * Evaluates all deduplicated logical weapons for the current combat context and selects the optimal
     * weapon + mode with hysteresis anti-flutter protection.
     */
    public WeaponChoice selectBestForTarget(
        AgentPlayer bot,
        LivingEntity target,
        double reachDist,
        boolean safelyPillared,
        int nearbyEnemyCount,
        int nearbyAllyCount,
        boolean tridentReturnLocked
    ) {
        Inventory inv = bot.getInventory();
        refreshIfNeeded(inv);

        boolean creative = bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE;
        int arrows = creative ? 64 : countArrows(inv);
        double dy = target.getY() - bot.getY();
        boolean airborneOrHigh = dy > 3.2 || (!target.onGround() && dy > 2.2);
        boolean targetBlocking = target.isBlocking();
        boolean targetFireImmune = target.fireImmune() || target.isInWaterOrRain();
        boolean targetUndead = target.getType().is(EntityTypeTags.SENSITIVE_TO_SMITE);
        boolean targetArthropod = target.getType().is(EntityTypeTags.SENSITIVE_TO_BANE_OF_ARTHROPODS);
        boolean targetAquatic = target.getType().is(EntityTypeTags.SENSITIVE_TO_IMPALING) || target.isInWaterOrRain();
        boolean isCreeper = target instanceof Creeper;
        boolean isThunder = bot.serverLevel().isThundering() && bot.serverLevel().canSeeSky(target.blockPosition());

        // Hard Rule 1: Target is actively blocking with a shield in melee range -> instant Axe Shield-Break!
        if (targetBlocking && reachDist <= 3.9) {
            WeaponEntry bestAxe = null;
            double bestAxeScore = -1;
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
                return new WeaponChoice(hotbarSlot, WeaponMode.SHIELD_BREAK, bestAxe, 200.0, true);
            }
        }

        // Hard Rule 2: Close-Range Emergency Melee Override!
        // If enemy rushes into close melee (<= 4.2m) and we are NOT holding an instant-fire preloaded crossbow,
        // immediately snap to best MELEE weapon (bypassing 15-tick hysteresis so she never gets caught reloading a bow/crossbow!).
        boolean holdingPreloadedNow = false;
        if (lastSelectedSlot >= 0 && lastSelectedSlot < 9) {
            ItemStack curSt = inv.getItem(lastSelectedSlot);
            if (curSt.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(curSt)) {
                holdingPreloadedNow = true;
            }
        }
        if (reachDist <= 4.2 && !airborneOrHigh && !holdingPreloadedNow) {
            WeaponEntry bestMelee = null;
            double bestMeleeScore = -1000.0;
            for (WeaponEntry e : entries) {
                if (e.kind == WeaponKind.SWORD || e.kind == WeaponKind.AXE || e.kind == WeaponKind.TRIDENT || e.kind == WeaponKind.MACE) {
                    double s = scoreMelee(
                        e, reachDist, false, safelyPillared,
                        targetUndead, targetArthropod, targetAquatic, targetFireImmune,
                        isCreeper, nearbyEnemyCount, nearbyAllyCount, bot.fallDistance
                    );
                    if (s > bestMeleeScore) {
                        bestMeleeScore = s;
                        bestMelee = e;
                    }
                }
            }
            if (bestMelee != null) {
                int hotbarSlot = ensureInHotbar(inv, bestMelee.slot, 0);
                lastSelectedSlot = hotbarSlot;
                lastSelectedMode = WeaponMode.MELEE;
                lastSwitchTick = bot.tickCount;
                return new WeaponChoice(hotbarSlot, WeaponMode.MELEE, bestMelee, bestMeleeScore + 50.0, true);
            }
        }

        WeaponEntry bestEntry = null;
        WeaponMode bestMode = WeaponMode.MELEE;
        double bestScore = -1000.0;

        WeaponEntry currentEntry = null;
        double currentScore = -1000.0;

        for (WeaponEntry e : entries) {
            // 1. Evaluate MELEE capability (Sword, Axe, Trident melee, Mace)
            if (e.kind == WeaponKind.SWORD || e.kind == WeaponKind.AXE || e.kind == WeaponKind.TRIDENT || e.kind == WeaponKind.MACE) {
                double score = scoreMelee(
                    e, reachDist, airborneOrHigh, safelyPillared,
                    targetUndead, targetArthropod, targetAquatic, targetFireImmune,
                    isCreeper, nearbyEnemyCount, nearbyAllyCount, bot.fallDistance
                );
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.MELEE) {
                    currentEntry = e;
                    currentScore = score;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestEntry = e;
                    bestMode = WeaponMode.MELEE;
                }
            }

            // 2. Evaluate LOYALTY TRIDENT THROW (strictly disabled if loyalty == 0 or return-locked)
            if (e.canThrowTrident() && !tridentReturnLocked && reachDist > 3.6) {
                double score = scoreTridentThrow(e, reachDist, airborneOrHigh, targetAquatic, isThunder);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.THROW_TRIDENT) {
                    currentEntry = e;
                    currentScore = score;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestEntry = e;
                    bestMode = WeaponMode.THROW_TRIDENT;
                }
            }

            // 3. Evaluate BOW
            if (e.kind == WeaponKind.BOW && arrows > 0 && (e.infinity > 0 || arrows >= 1)) {
                double score = scoreBow(e, reachDist, airborneOrHigh, arrows, targetFireImmune);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.SHOOT_BOW) {
                    currentEntry = e;
                    currentScore = score;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestEntry = e;
                    bestMode = WeaponMode.SHOOT_BOW;
                }
            }

            // 4. Evaluate CROSSBOW
            if (e.kind == WeaponKind.CROSSBOW && (e.charged || arrows > 0)) {
                double score = scoreCrossbow(e, reachDist, airborneOrHigh, targetBlocking, nearbyEnemyCount, safelyPillared);
                if (e.slot == lastSelectedSlot && lastSelectedMode == WeaponMode.SHOOT_CROSSBOW) {
                    currentEntry = e;
                    currentScore = score;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestEntry = e;
                    bestMode = WeaponMode.SHOOT_CROSSBOW;
                }
            }
        }

        if (bestEntry == null) {
            return new WeaponChoice(inv.selected, WeaponMode.MELEE, null, 0.0, false);
        }

        // Hysteresis anti-flutter: keep current weapon unless new one is >= 15% better & 15 ticks elapsed
        // (Bypass hysteresis when switching between unreachable melee and ranged for airborne/far targets)
        boolean emergencyModeFlip = (airborneOrHigh && lastSelectedMode == WeaponMode.MELEE && bestMode != WeaponMode.MELEE)
            || (reachDist <= 3.3 && lastSelectedMode != WeaponMode.MELEE && bestMode == WeaponMode.MELEE);

        if (!emergencyModeFlip && currentEntry != null
            && (bestEntry.slot != currentEntry.slot || bestMode != lastSelectedMode)) {
            int ticksSinceSwitch = bot.tickCount - lastSwitchTick;
            if (ticksSinceSwitch < 15 || bestScore < currentScore * 1.15) {
                bestEntry = currentEntry;
                bestMode = lastSelectedMode;
                bestScore = currentScore;
            }
        }

        int preferredHotbar = (bestMode == WeaponMode.MELEE) ? 0 : 1;
        int hotbarSlot = ensureInHotbar(inv, bestEntry.slot, preferredHotbar);
        if (hotbarSlot != lastSelectedSlot || bestMode != lastSelectedMode) {
            lastSelectedSlot = hotbarSlot;
            lastSelectedMode = bestMode;
            lastSwitchTick = bot.tickCount;
        }
        return new WeaponChoice(hotbarSlot, bestMode, bestEntry, bestScore, emergencyModeFlip);
    }

    private double scoreMelee(
        WeaponEntry e,
        double dist,
        boolean airborneOrHigh,
        boolean safelyPillared,
        boolean undead,
        boolean arthropod,
        boolean aquatic,
        boolean fireImmune,
        boolean isCreeper,
        int nearbyEnemies,
        int nearbyAllies,
        float fallDistance
    ) {
        double dmg = e.baseDamage;
        if (e.sharpness > 0) dmg += 0.5 * e.sharpness + 0.5;
        if (undead && e.smite > 0) dmg += 2.5 * e.smite;
        if (arthropod && e.bane > 0) dmg += 2.5 * e.bane;
        if (aquatic && e.impaling > 0) dmg += 2.5 * e.impaling;
        if (!fireImmune && e.fireAspect > 0) dmg += 2.5 * e.fireAspect;
        if (e.kind == WeaponKind.MACE && fallDistance > 1.5f) {
            dmg += fallDistance * (3.5 + 0.5 * e.density);
        }

        double dps = dmg * Math.max(0.75, e.attackSpeed);
        if (e.kind == WeaponKind.SWORD && e.sweeping > 0 && nearbyEnemies >= 2) {
            dps *= (1.0 + 0.25 * e.sweeping * Math.min(nearbyEnemies - 1, 3));
        }

        double score = dps * 2.2 + dmg * 0.8;

        // Range band bonus/penalty
        if (dist <= 3.6) score += 40.0;
        else if (dist <= 7.5) score += airborneOrHigh ? -35.0 : 14.0;
        else if (dist <= 18.0) score -= 32.0;
        else score -= 60.0;

        if (airborneOrHigh) score -= 30.0;

        // Tactical modifiers
        if (e.knockback > 0) {
            if (isCreeper) score += 6.0 * e.knockback;
            else if (safelyPillared) score -= 4.0 * e.knockback; // Don't knock Iron Golem out of reach
        }
        if (e.kind == WeaponKind.SWORD && e.sweeping > 0 && nearbyAllies > 0) {
            score -= 22.0; // Avoid accidental friendly-fire sweep!
        }

        return score * e.durabilityMultiplier();
    }

    private double scoreTridentThrow(
        WeaponEntry e,
        double dist,
        boolean airborneOrHigh,
        boolean aquatic,
        boolean isThunder
    ) {
        double dmg = 8.0 + (aquatic ? 2.5 * e.impaling : 0.0) + (isThunder && e.channeling > 0 ? 12.0 : 0.0);
        double returnFactor = 0.72 + 0.08 * Math.min(3, e.loyalty);
        double score = (dmg * 2.4) * returnFactor;

        if (dist <= 3.6) score -= 12.0;
        else if (dist <= 7.5) score += 26.0;
        else if (dist <= 18.0) score += 36.0; // High-priority reusable ranged weapon!
        else score += 24.0;

        if (airborneOrHigh) score += 12.0;
        return score * e.durabilityMultiplier();
    }

    private double scoreBow(
        WeaponEntry e,
        double dist,
        boolean airborneOrHigh,
        int arrows,
        boolean fireImmune
    ) {
        double mult = e.power > 0 ? (1.0 + 0.25 * (e.power + 1)) : 1.0;
        double dmg = 9.0 * mult + (!fireImmune && e.flame > 0 ? 4.5 : 0.0);
        double score = dmg * 1.9;

        if (dist <= 3.6) score -= 22.0;
        else if (dist <= 7.5) score += 22.0 + (e.flame > 0 ? 8.0 : 0.0);
        else if (dist <= 18.0) score += 30.0;
        else score += 34.0;

        if (airborneOrHigh) score += 15.0;

        // Infinity arrow-conservation value
        if (e.infinity > 0) {
            score += (arrows < 16) ? 28.0 : 6.0;
        } else if (arrows <= 2) {
            score -= 18.0; // Conserve last non-infinity arrows
        }

        // Punch kiting bonus when enemy is closing in
        if (e.punch > 0 && dist < 8.5) {
            score += 5.0 * e.punch;
        }

        return score * e.durabilityMultiplier();
    }

    private double scoreCrossbow(
        WeaponEntry e,
        double dist,
        boolean airborneOrHigh,
        boolean targetBlocking,
        int nearbyEnemies,
        boolean safelyPillared
    ) {
        double loadSec = e.charged ? 0.0 : Math.max(0.25, 1.25 - 0.25 * e.quickCharge);
        double effectiveDps = 9.0 / Math.max(0.6, loadSec + 0.35);
        double score = effectiveDps * 2.2 + 12.0;

        if (e.charged) {
            score += 22.0; // Zero-windup instant opener!
        }

        // Range band
        if (dist <= 3.6) score += e.charged ? 10.0 : -26.0;
        else if (dist <= 7.5) score += 18.0;
        else if (dist <= 18.0) score += 28.0;
        else score += 36.0;

        if (airborneOrHigh) score += 16.0;

        // Multishot crowd & close-mid scatter value
        if (e.multishot > 0) {
            if (nearbyEnemies >= 2) score += 18.0 * Math.min(nearbyEnemies, 3);
            else if (dist < 7.0) score += 6.0;
        }

        // Piercing shield-bypass & long-range sniper value
        if (e.piercing > 0) {
            if (targetBlocking) score += 30.0;
            if (dist >= 10.0) score += 10.0 + 2.0 * e.piercing;
            if (nearbyEnemies >= 2) score += 10.0;
        }

        // Slow-reload vulnerability penalty when uncharged at close range
        if (!e.charged && dist < 6.5 && !safelyPillared) {
            score -= 14.0 * loadSec;
        }

        return score * e.durabilityMultiplier();
    }

    private void rebuild(Inventory inv) {
        entries.clear();
        // Map specKey -> best representative WeaponEntry (isomorphic deduplication!)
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
        // 1. Prefer non-critical durability (> 12)
        boolean aSafe = a.unbreakable || a.remainingDurability < 0 || a.remainingDurability > 12;
        boolean bSafe = b.unbreakable || b.remainingDurability < 0 || b.remainingDurability > 12;
        if (aSafe != bSafe) return aSafe;
        // 2. Prefer already in hotbar (0..8) to minimize inventory swaps
        boolean aHot = a.slot < 9;
        boolean bHot = b.slot < 9;
        if (aHot != bHot) return aHot;
        // 3. Prefer higher remaining durability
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

        // Read real attack damage & speed from MC 1.21.4 item attribute modifiers
        final double[] dmg = {1.0};
        final double[] spd = {4.0};
        stack.forEachModifier(EquipmentSlot.MAINHAND, (attr, mod) -> {
            if (attr.is(Attributes.ATTACK_DAMAGE)) {
                dmg[0] += mod.amount();
            } else if (attr.is(Attributes.ATTACK_SPEED)) {
                spd[0] += mod.amount();
            }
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
                default -> {} // Ignore non-combat enchants (mending, unbreaking, etc.) for isomorphic collapse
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
        for (var e : combatEnchants.entrySet()) {
            key.append('|').append(e.getKey()).append(':').append(e.getValue());
        }
        if (kind == WeaponKind.CROSSBOW) {
            key.append(charged ? "|C" : "|U");
        }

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
        // Pick preferredHotbar if it doesn't hold critical water bucket; otherwise fallback to slot 0/1/8
        int target = preferredHotbar;
        if (inv.getItem(target).is(Items.WATER_BUCKET)) {
            target = (preferredHotbar == 0) ? 1 : 0;
        }
        ItemStack tmp = inv.getItem(target).copy();
        inv.setItem(target, inv.getItem(slot).copy());
        inv.setItem(slot, tmp);
        cachedFingerprint = Long.MIN_VALUE; // Force refresh on next tick so slot indices stay exact
        return target;
    }
}
