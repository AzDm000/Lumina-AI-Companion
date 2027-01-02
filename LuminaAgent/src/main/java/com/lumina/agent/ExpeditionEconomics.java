package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SwordItem;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.Map;

/**
 * Generalizable Expedition Readiness & Scarcity-Driven Demand Mathematical Model:
 *
 * <p>1. Any expedition/project declares a {@link ReadinessProfile} over 7 physical readiness dimensions
 * (food rations, tool durability, wood/log field-crafting support, lighting, combat kit, water-bucket safety,
 * and free backpack capacity). Composite readiness uses a bottleneck-aware product
 * {@code R = min(r_k)^0.6 * (prod r_k^w_k)^0.4}, and backpropagates prerequisite boost
 * {@code dU = alpha * U_demand * (1 - r_bottleneck)} onto the exact preparation task that resolves the bottleneck.</p>
 *
 * <p>2. Endogenous mining demand is derived continuously from missing OR worn (<30% durability) items in the
 * agent's baseline survival kit mapped back to scarce underground source materials (iron, coal, diamond, wood).</p>
 */
public final class ExpeditionEconomics {

    public enum ReadinessDimension {
        FOOD,
        TOOL_DURABILITY,
        WOOD_SUPPORT,
        TORCH_LIGHT,
        COMBAT_KIT,
        WATER_BUCKET,
        INVENTORY_SPACE
    }

    public record ReadinessProfile(
        double reqFoodNutrition,
        double reqToolDurability,
        double reqLogEquiv,
        double reqTorchEquiv,
        double reqEmptySlots,
        double wFood,
        double wTool,
        double wWood,
        double wTorch,
        double wCombat,
        double wWater,
        double wSpace
    ) {
        /** Standard deep-cave mining expedition profile (requires rations, pickaxe, logs for underground crafting, torches, water, bag room). */
        public static final ReadinessProfile CAVE_MINING = new ReadinessProfile(
            48.0, 80.0, 4.0, 12.0, 6.0,
            0.20, 0.25, 0.16, 0.12, 0.10, 0.05, 0.12
        );
    }

    public record ReadinessBreakdown(
        Map<ReadinessDimension, Double> scores,
        double compositeReadiness,
        ReadinessDimension bottleneck,
        double bottleneckScore
    ) {
        /** Prerequisite pressure backpropagated onto the task resolving {@code bottleneck}. */
        public double prerequisiteBoost(double expeditionDemand) {
            if (bottleneckScore >= 0.78 || expeditionDemand <= 0.05) return 0.0;
            return UtilityCurves.clamp01(0.55 * expeditionDemand * (1.0 - bottleneckScore));
        }
    }

    public record BaselineKitDeficit(
        double ironIngotDeficit,
        double coalDeficit,
        double logDeficit,
        double diamondDeficit,
        double caveMiningDemand
    ) {}

    private ExpeditionEconomics() {}

    /** Computes continuous wear-aware deficit contribution in [0, 1]: 1.0 if missing, smooth ramp below 30% durability. */
    static double gearMissingOrWearFactor(@Nullable ItemStack st, int minTargetTier, int actualTier) {
        if (st == null || st.isEmpty() || actualTier < minTargetTier) return 1.0;
        if (!st.isDamageableItem() || st.getMaxDamage() <= 0) return 0.0;
        double remFrac = Math.max(0.0, (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage());
        if (remFrac >= 0.30) return 0.0;
        return UtilityCurves.clamp01((0.30 - remFrac) / 0.30);
    }

    /**
     * Pure mathematical readiness evaluation: bottleneck^0.6 * weightedGeoMean^0.4.
     * Any critically depleted dimension (0 food, 0 wood, 0 pickaxe durability, 0 bag slots) smoothly suppresses
     * expedition utility and identifies the exact bottleneck dimension to prepare first.
     */
    public static ReadinessBreakdown computeReadiness(
        ReadinessProfile p,
        double carriedFoodNutr,
        double effectiveToolDurability,
        double carriedLogEquiv,
        double carriedTorchEquiv,
        double combatKitScore,
        boolean hasWaterBucket,
        boolean hasEmptyBucket,
        int emptySlots
    ) {
        Map<ReadinessDimension, Double> m = new EnumMap<>(ReadinessDimension.class);
        m.put(ReadinessDimension.FOOD, p.reqFoodNutrition() <= 0 ? 1.0 : UtilityCurves.clamp01(carriedFoodNutr / p.reqFoodNutrition()));
        m.put(ReadinessDimension.TOOL_DURABILITY, p.reqToolDurability() <= 0 ? 1.0 : UtilityCurves.clamp01(effectiveToolDurability / p.reqToolDurability()));
        m.put(ReadinessDimension.WOOD_SUPPORT, p.reqLogEquiv() <= 0 ? 1.0 : UtilityCurves.clamp01(carriedLogEquiv / p.reqLogEquiv()));
        m.put(ReadinessDimension.TORCH_LIGHT, p.reqTorchEquiv() <= 0 ? 1.0 : UtilityCurves.clamp01(carriedTorchEquiv / p.reqTorchEquiv()));
        m.put(ReadinessDimension.COMBAT_KIT, UtilityCurves.clamp01(combatKitScore));
        m.put(ReadinessDimension.WATER_BUCKET, hasWaterBucket ? 1.0 : (hasEmptyBucket ? 0.72 : 0.60));
        m.put(ReadinessDimension.INVENTORY_SPACE, p.reqEmptySlots() <= 0 ? 1.0 : UtilityCurves.clamp01(emptySlots / p.reqEmptySlots()));

        double[] weights = {
            p.wFood(), p.wTool(), p.wWood(), p.wTorch(), p.wCombat(), p.wWater(), p.wSpace()
        };
        ReadinessDimension[] dims = ReadinessDimension.values();

        double wSum = 0.0;
        for (double w : weights) wSum += Math.max(0.0, w);
        if (wSum <= 1e-6) {
            return new ReadinessBreakdown(m, 1.0, ReadinessDimension.FOOD, 1.0);
        }

        double logGeo = 0.0;
        ReadinessDimension worstDim = ReadinessDimension.FOOD;
        double worstScore = 2.0;
        for (int i = 0; i < dims.length; i++) {
            double w = weights[i];
            if (w <= 0.0) continue;
            double score = m.get(dims[i]);
            logGeo += (w / wSum) * Math.log(Math.max(0.05, score));
            if (score < worstScore) {
                worstScore = score;
                worstDim = dims[i];
            }
        }
        double geoMean = Math.exp(logGeo);
        double composite = Math.pow(Math.max(0.02, worstScore), 0.60) * Math.pow(geoMean, 0.40);
        return new ReadinessBreakdown(m, UtilityCurves.clamp01(composite), worstDim, worstScore);
    }

    /** Evaluates live bot inventory against a {@link ReadinessProfile}. */
    public static ReadinessBreakdown evaluateBotReadiness(
        ServerLevel level, AgentPlayer bot, ReadinessProfile profile, int effectivePickDurability
    ) {
        Inventory inv = bot.getInventory();
        double foodNutr = 0.0;
        double logEquiv = 0.0;
        double torchEquiv = 0.0;
        boolean hasWaterBucket = false;
        boolean hasEmptyBucket = false;
        boolean hasShield = bot.getOffhandItem().getItem() instanceof ShieldItem;
        double bestWeaponTier = 0.0;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (HomesteadManager.isSafeQualityFood(level, st)) {
                var fp = st.get(DataComponents.FOOD);
                if (fp != null) foodNutr += fp.nutrition() * st.getCount();
            }
            if (st.is(ItemTags.LOGS)) {
                logEquiv += st.getCount();
            } else if (st.is(ItemTags.PLANKS)) {
                logEquiv += st.getCount() * 0.25;
            } else if (st.is(Items.STICK)) {
                logEquiv += st.getCount() * 0.125;
            }
            if (st.is(Items.TORCH)) {
                torchEquiv += st.getCount();
            } else if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) {
                torchEquiv += st.getCount() * 4.0;
            }
            if (st.is(Items.WATER_BUCKET)) hasWaterBucket = true;
            if (st.is(Items.BUCKET)) hasEmptyBucket = true;
            if (st.getItem() instanceof ShieldItem) hasShield = true;
            if (st.getItem() instanceof SwordItem || st.getItem() instanceof AxeItem
                || st.getItem() instanceof BowItem || st.getItem() instanceof CrossbowItem) {
                bestWeaponTier = Math.max(bestWeaponTier, InventoryManager.weaponScore(st) / 4.0);
            }
        }

        double armorSum = 0.0;
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            armorSum += TechTreePlanner.armorTierScore(bot.getItemBySlot(slot));
        }
        double armorScore = UtilityCurves.clamp01((armorSum / 4.0) / 4.0);
        double combatScore = 0.50 * armorScore + 0.30 * UtilityCurves.clamp01(bestWeaponTier / 2.5) + 0.20 * (hasShield ? 1.0 : 0.0);
        int emptySlots = HomesteadManager.countEmptyMainSlots(inv);

        return computeReadiness(
            profile, foodNutr, effectivePickDurability, logEquiv, torchEquiv,
            combatScore, hasWaterBucket, hasEmptyBucket, emptySlots
        );
    }

    /**
     * Derives scarce underground source-material deficits directly from missing or worn (<30% durability)
     * baseline kit components (iron armor 4pc, iron+ pickaxe, sword, axe, shield, bucket, torch/log reserve).
     */
    public static BaselineKitDeficit computeBaselineKitDeficit(
        AgentPlayer bot, HomesteadManager hm, int knownIronTotal, int knownCoalTotal, int knownDiamondTotal
    ) {
        Inventory inv = bot.getInventory();
        double ironNeed = 0.0;

        // 4-piece Iron+ Armor baseline (5 + 8 + 7 + 4 = 24 iron)
        ironNeed += 5.0 * gearMissingOrWearFactor(bot.getItemBySlot(EquipmentSlot.HEAD), 4, TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.HEAD)));
        ironNeed += 8.0 * gearMissingOrWearFactor(bot.getItemBySlot(EquipmentSlot.CHEST), 4, TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.CHEST)));
        ironNeed += 7.0 * gearMissingOrWearFactor(bot.getItemBySlot(EquipmentSlot.LEGS), 4, TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.LEGS)));
        ironNeed += 4.0 * gearMissingOrWearFactor(bot.getItemBySlot(EquipmentSlot.FEET), 4, TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.FEET)));

        // Tools & logical weapons (Iron+ Pickaxe=3, Iron+ Axe=3, Iron+ Sword=2, Shield=1, Bucket=3)
        ItemStack bestPick = findBestItemByClass(inv, PickaxeItem.class);
        ItemStack bestSword = findBestItemByClass(inv, SwordItem.class);
        ItemStack bestAxe = findBestItemByClass(inv, AxeItem.class);
        boolean hasShield = bot.getOffhandItem().getItem() instanceof ShieldItem || findBestItemByClass(inv, ShieldItem.class) != null;
        boolean hasAnyBucket = TechTreePlanner.countCarried(inv, Items.WATER_BUCKET) > 0
            || TechTreePlanner.countCarried(inv, Items.BUCKET) > 0;

        ironNeed += 3.0 * gearMissingOrWearFactor(bestPick, 3, toolTierInt(bestPick));
        ironNeed += 2.0 * gearMissingOrWearFactor(bestSword, 3, toolTierInt(bestSword));
        ironNeed += 3.0 * gearMissingOrWearFactor(bestAxe, 3, toolTierInt(bestAxe));
        if (!hasShield) ironNeed += 1.0;
        if (!hasAnyBucket) ironNeed += 3.0;

        // Baseline strategic reserve (6 iron ingots for quick tool/anvil replacements + 12 coal for smelting/torches)
        ironNeed += 6.0;
        double ironDeficit = Math.max(0.0, ironNeed - knownIronTotal);
        double coalDeficit = Math.max(0.0, 12.0 - knownCoalTotal);

        double carriedLogEquiv = 0.0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(ItemTags.LOGS)) carriedLogEquiv += st.getCount();
            else if (st.is(ItemTags.PLANKS)) carriedLogEquiv += st.getCount() * 0.25;
        }
        double logDeficit = Math.max(0.0, 6.0 - carriedLogEquiv);

        // Diamond upgrade demand once iron kit is nearly satisfied (pickaxe 3 + sword 2 = 5)
        double diamondDeficit = Math.max(0.0, (bestPick != null && bestPick.is(Items.DIAMOND_PICKAXE) ? 0.0 : 3.0)
            + (bestSword != null && bestSword.is(Items.DIAMOND_SWORD) ? 0.0 : 2.0) - knownDiamondTotal);

        double weightedScarcity = 0.075 * ironDeficit + 0.055 * coalDeficit + 0.045 * diamondDeficit;
        double caveDemand = UtilityCurves.clamp01(1.0 - Math.exp(-weightedScarcity));
        return new BaselineKitDeficit(ironDeficit, coalDeficit, logDeficit, diamondDeficit, caveDemand);
    }

    @Nullable
    private static ItemStack findBestItemByClass(Inventory inv, Class<?> clazz) {
        ItemStack best = null;
        int bestTier = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && clazz.isInstance(st.getItem())) {
                int t = toolTierInt(st);
                if (t > bestTier) {
                    bestTier = t;
                    best = st;
                }
            }
        }
        return best;
    }

    private static int toolTierInt(@Nullable ItemStack st) {
        if (st == null || st.isEmpty()) return 0;
        String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("netherite_")) return 5;
        if (id.startsWith("diamond_")) return 4;
        if (id.startsWith("iron_")) return 3;
        if (id.startsWith("stone_")) return 2;
        if (id.startsWith("wooden_") || id.startsWith("golden_")) return 1;
        return 0;
    }
}
