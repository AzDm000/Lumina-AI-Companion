package com.lumina.agent;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntFunction;

/**
 * Unified Furnace Fuel Thermodynamics, Fuel-Amplification DAG Baking, and Shadow-Priced Fuel Selection.
 * Extracted from {@link TechTreePlanner} so burn-duration math, Nether plank exclusions, 2x2 fuel expansion,
 * and stack-cap vs shortage diagnostics live in one cohesive module.
 */
final class FurnaceFuelEconomics {

    private static final double FUEL_DAG_CRAFT_OVERHEAD_TICKS = 4.0;

    private FurnaceFuelEconomics() {}

    /**
     * Pre-bakes single-input 2x2 fuel-amplification paths via Bellman-Ford DAG relaxation over live MC recipes
     * and vanilla FuelValues (e.g., 1 oak_log 300t -> 4 oak_planks 1196t; rejects planks->sticks / coal_block->coal).
     */
    static Map<Item, TechTreePlanner.FuelUpgradeRule> bakeFuelAmplificationDag(
        Map<Item, List<TechTreePlanner.CraftRule>> craftByOutput,
        ToIntFunction<ItemStack> burnFn
    ) {
        Map<Item, Double> bestBurn = new HashMap<>();
        Map<Item, TechTreePlanner.FuelUpgradeRule> upgrades = new HashMap<>();
        List<TechTreePlanner.CraftRule> singleSlotHandRules = new ArrayList<>();

        for (List<TechTreePlanner.CraftRule> rules : craftByOutput.values()) {
            for (TechTreePlanner.CraftRule r : rules) {
                if (r.requires3x3Table() || r.ingredients().size() != 1) continue;
                TechTreePlanner.IngredientSlot slot = r.ingredients().get(0);
                if (slot.count() <= 0 || slot.acceptedItems().isEmpty()) continue;
                singleSlotHandRules.add(r);
                bestBurn.computeIfAbsent(r.outputItem(), it -> (double) Math.max(0, burnFn.applyAsInt(it.getDefaultInstance())));
                for (Item inItem : slot.acceptedItems()) {
                    bestBurn.computeIfAbsent(inItem, it -> (double) Math.max(0, burnFn.applyAsInt(it.getDefaultInstance())));
                }
            }
        }

        for (int pass = 0; pass < 4; pass++) {
            boolean changed = false;
            for (TechTreePlanner.CraftRule r : singleSlotHandRules) {
                double outUnitBurn = bestBurn.getOrDefault(r.outputItem(), 0.0);
                double outTotalBurn = r.outputCount() * outUnitBurn;
                if (outTotalBurn <= FUEL_DAG_CRAFT_OVERHEAD_TICKS) continue;
                TechTreePlanner.IngredientSlot slot = r.ingredients().get(0);
                int inCount = slot.count();
                double yieldPerInput = (outTotalBurn - FUEL_DAG_CRAFT_OVERHEAD_TICKS) / (double) inCount;
                for (Item inItem : slot.acceptedItems()) {
                    if (inItem == r.outputItem()) continue;
                    double curBest = bestBurn.getOrDefault(inItem, 0.0);
                    int directBurn = Math.max(0, burnFn.applyAsInt(inItem.getDefaultInstance()));
                    if (yieldPerInput > curBest + 1e-3 && yieldPerInput > directBurn + 1e-3) {
                        bestBurn.put(inItem, yieldPerInput);
                        int effInt = (int) Math.round(yieldPerInput);
                        upgrades.put(inItem, new TechTreePlanner.FuelUpgradeRule(r, inCount, effInt, Math.max(1, effInt - directBurn)));
                        changed = true;
                    }
                }
            }
            if (!changed) break;
        }
        return upgrades;
    }

    /** Single canonical furnace fuel predicate (excludes non-flammable Crimson/Warped Nether woods!). */
    static boolean isUsableFurnaceFuel(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("crimson_") || id.startsWith("warped_")) return false;
        if (st.is(Items.COAL) || st.is(Items.CHARCOAL) || st.is(Items.COAL_BLOCK)
            || st.is(Items.BLAZE_ROD) || st.is(Items.STICK)) return true;
        if (st.is(ItemTags.PLANKS) || st.is(ItemTags.LOGS_THAT_BURN)) return true;
        return id.endsWith("_planks") || id.endsWith("_log") || id.endsWith("_wood");
    }

    static boolean isBurnableLogItem(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("crimson_") || id.startsWith("warped_")) return false;
        if (st.is(ItemTags.LOGS_THAT_BURN)) return true;
        return id.endsWith("_log") || id.endsWith("_wood");
    }

    static boolean isBurnablePlanksItem(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("crimson_") || id.startsWith("warped_")) return false;
        if (st.is(ItemTags.PLANKS)) return true;
        return id.endsWith("_planks");
    }

    /** Exact vanilla burn duration in ticks via MC 1.21.4 FuelValues (with deterministic headless fallback). */
    static int burnDurationTicks(@Nullable ServerLevel level, ItemStack st) {
        if (st == null || st.isEmpty()) return 0;
        if (level != null) {
            return Math.max(0, level.fuelValues().burnDuration(st));
        }
        if (st.is(Items.COAL_BLOCK)) return 16000;
        if (st.is(Items.BLAZE_ROD)) return 2400;
        if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) return 1600;
        if (isBurnablePlanksItem(st) || isBurnableLogItem(st)) return 300;
        if (st.is(Items.STICK)) return 100;
        return 0;
    }

    static int fuelPriorityTier(ItemStack st) {
        if (st == null || st.isEmpty()) return -1;
        if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) return 4;
        if (st.is(Items.COAL_BLOCK) || st.is(Items.BLAZE_ROD)) return 4;
        if (isBurnablePlanksItem(st)) return 3;
        if (isBurnableLogItem(st)) return 2;
        if (st.is(Items.STICK)) return 1;
        return 0;
    }

    static int estimateEffectiveCarriedFuelBurnTicks(
        List<ItemStack> slots, ToIntFunction<ItemStack> burnDurationFn,
        Map<Item, TechTreePlanner.FuelUpgradeRule> prebaked
    ) {
        int total = 0;
        for (ItemStack st : slots) {
            if (st == null || st.isEmpty()) continue;
            TechTreePlanner.FuelUpgradeRule upg = prebaked.get(st.getItem());
            if (upg != null && st.getCount() >= upg.inputCount()) {
                total += st.getCount() * upg.effectiveBurnPerInput();
            } else if (isUsableFurnaceFuel(st)) {
                total += st.getCount() * Math.max(0, burnDurationFn.applyAsInt(st));
            }
        }
        return total;
    }

    static boolean tryApplyPrebakedFuelUpgrades(
        ServerLevel level, AgentPlayer bot, ItemStack slot1Cur, int neededBurnTicks,
        Map<Item, TechTreePlanner.FuelUpgradeRule> prebaked
    ) {
        if (neededBurnTicks <= 0) return false;
        TechTreePlanner.ensureIndexed(level);
        Inventory inv = bot.getInventory();
        int remaining = neededBurnTicks;
        boolean craftedAny = false;

        for (int guard = 0; guard < 16 && remaining > 0; guard++) {
            TechTreePlanner.FuelUpgradeRule bestUpg = null;
            for (int i = 0; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty()) continue;
                TechTreePlanner.FuelUpgradeRule upg = prebaked.get(st.getItem());
                if (upg == null || st.getCount() < upg.inputCount()) continue;
                if (!slot1Cur.isEmpty() && !slot1Cur.is(upg.rule().outputItem())) continue;
                if (bestUpg == null || upg.netBurnGainPerInput() > bestUpg.netBurnGainPerInput()) {
                    bestUpg = upg;
                }
            }
            if (bestUpg == null) break;
            if (!TechTreePlanner.executeCraftRule(level, bot, bestUpg.rule())) break;
            craftedAny = true;
            remaining -= bestUpg.inputCount() * bestUpg.effectiveBurnPerInput();
        }
        return craftedAny;
    }

    static TechTreePlanner.FurnaceFuelAssessment prepareAndLoadFurnaceFuel(
        ServerLevel level, AgentPlayer bot, int inputCount, ItemStack[] slot1Ref,
        int estimatedLitRemainingTicks, Map<Item, TechTreePlanner.FuelUpgradeRule> prebaked
    ) {
        TechTreePlanner.ensureIndexed(level);
        Inventory inv = bot.getInventory();
        HomesteadManager hm = bot.getController().getHomesteadManager();
        ResourceShadowPricing.Context priceCtx = ResourceShadowPricing.buildContextForBot(bot, hm, Math.max(0, inputCount));
        ResourceShadowPricing.PriceVector prices = ResourceShadowPricing.evaluate(bot, hm, priceCtx);

        ItemStack slot1Cur = (slot1Ref != null && slot1Ref.length > 0 && slot1Ref[0] != null) ? slot1Ref[0] : ItemStack.EMPTY;
        int reqTicks = Math.max(0, inputCount) * TechTreePlanner.FURNACE_COOK_TICKS_PER_ITEM;
        int curSlot1Burn = slot1Cur.isEmpty() ? 0 : slot1Cur.getCount() * burnDurationTicks(level, slot1Cur);
        int preDeficit = Math.max(0, reqTicks - (Math.max(0, estimatedLitRemainingTicks) + curSlot1Burn));

        boolean allowUpgradableRawFallback = false;
        if (preDeficit > 0) {
            int directReadyFuelTicks = 0;
            boolean hasCompatibleUpgradable = false;
            double cheapestUpgradedCostPerTick = Double.POSITIVE_INFINITY;
            double cheapestDirectCostPerTick = Double.POSITIVE_INFINITY;
            for (int i = 0; i < 36; i++) {
                ItemStack s = inv.getItem(i);
                if (s.isEmpty()) continue;
                TechTreePlanner.FuelUpgradeRule upg = prebaked.get(s.getItem());
                if (upg != null && s.getCount() >= upg.inputCount()) {
                    if (slot1Cur.isEmpty() || slot1Cur.is(upg.rule().outputItem())) {
                        hasCompatibleUpgradable = true;
                        ItemStack outSample = new ItemStack(upg.rule().outputItem());
                        int outBurn = burnDurationTicks(level, outSample);
                        if (outBurn > 0) {
                            cheapestUpgradedCostPerTick = Math.min(
                                cheapestUpgradedCostPerTick, prices.burnOpportunityCostPerTick(outSample, outBurn)
                            );
                        }
                    }
                } else if (isUsableFurnaceFuel(s)) {
                    int b = burnDurationTicks(level, s);
                    directReadyFuelTicks += s.getCount() * b;
                    if (b > 0) {
                        cheapestDirectCostPerTick = Math.min(
                            cheapestDirectCostPerTick, prices.burnOpportunityCostPerTick(s, b)
                        );
                    }
                }
            }
            boolean upgradedIsCheaper = hasCompatibleUpgradable && cheapestUpgradedCostPerTick < cheapestDirectCostPerTick;
            if (hasCompatibleUpgradable && (directReadyFuelTicks < preDeficit || upgradedIsCheaper)) {
                int craftBudget = upgradedIsCheaper ? preDeficit : (preDeficit - directReadyFuelTicks);
                boolean upgraded = tryApplyPrebakedFuelUpgrades(level, bot, slot1Cur, craftBudget, prebaked);
                if (!upgraded && directReadyFuelTicks < preDeficit) {
                    allowUpgradableRawFallback = true;
                }
            }
        }

        List<ItemStack> invView = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) invView.add(inv.getItem(i));
        Predicate<ItemStack> isUpgradableRaw = allowUpgradableRawFallback
            ? (st -> false)
            : (st -> st != null && !st.isEmpty() && prebaked.containsKey(st.getItem()));
        return topUpFurnaceFuelThermodynamic(
            inputCount, slot1Ref, estimatedLitRemainingTicks, invView,
            st -> burnDurationTicks(level, st), isUpgradableRaw,
            st -> prices.burnOpportunityCostPerTick(st, burnDurationTicks(level, st)), prebaked
        );
    }

    static TechTreePlanner.FurnaceFuelAssessment topUpFurnaceFuelThermodynamic(
        int inputCount,
        ItemStack[] slot1Ref,
        int estimatedLitRemainingTicks,
        List<ItemStack> invSlots,
        ToIntFunction<ItemStack> burnDurationFn,
        @Nullable Predicate<ItemStack> deferUpgradableRawFuel,
        @Nullable ToDoubleFunction<ItemStack> burnOpportunityCostFn,
        Map<Item, TechTreePlanner.FuelUpgradeRule> prebaked
    ) {
        int requiredBurnTicks = Math.max(0, inputCount) * TechTreePlanner.FURNACE_COOK_TICKS_PER_ITEM;
        ItemStack slot1 = (slot1Ref != null && slot1Ref.length > 0 && slot1Ref[0] != null) ? slot1Ref[0] : ItemStack.EMPTY;
        int slot1UnitBurn = (!slot1.isEmpty() && isUsableFurnaceFuel(slot1))
            ? Math.max(0, burnDurationFn.applyAsInt(slot1))
            : 0;
        int loadedTicks = Math.max(0, estimatedLitRemainingTicks) + (slot1.isEmpty() ? 0 : slot1.getCount() * slot1UnitBurn);
        int totalInserted = 0;

        while (loadedTicks < requiredBurnTicks) {
            int deficit = requiredBurnTicks - loadedTicks;
            if (!slot1.isEmpty()) {
                if (deferUpgradableRawFuel != null && deferUpgradableRawFuel.test(slot1)) break;
                int cap = slot1.getMaxStackSize() - slot1.getCount();
                if (cap <= 0 || slot1UnitBurn <= 0) break;
                int matchIdx = -1;
                for (int i = 0; i < invSlots.size(); i++) {
                    ItemStack st = invSlots.get(i);
                    if (!st.isEmpty() && ItemStack.isSameItemSameComponents(slot1, st)) {
                        matchIdx = i;
                        break;
                    }
                }
                if (matchIdx < 0) break;
                ItemStack src = invSlots.get(matchIdx);
                int needUnits = (deficit + slot1UnitBurn - 1) / slot1UnitBurn;
                int take = Math.min(needUnits, Math.min(cap, src.getCount()));
                if (take <= 0) break;
                slot1.grow(take);
                src.shrink(take);
                totalInserted += take;
                loadedTicks += take * slot1UnitBurn;
            } else {
                int bestIdx = -1;
                double bestCostPerTick = Double.POSITIVE_INFINITY;
                int bestTier = -1;
                int bestBurn = -1;
                int bestCount = -1;
                for (int i = 0; i < invSlots.size(); i++) {
                    ItemStack st = invSlots.get(i);
                    if (!isUsableFurnaceFuel(st)) continue;
                    if (deferUpgradableRawFuel != null && deferUpgradableRawFuel.test(st)) continue;
                    int burn = burnDurationFn.applyAsInt(st);
                    if (burn <= 0) continue;
                    if (burnOpportunityCostFn != null) {
                        double cost = burnOpportunityCostFn.applyAsDouble(st);
                        boolean better = cost < bestCostPerTick - 1e-7
                            || (Math.abs(cost - bestCostPerTick) <= 1e-7 && (burn > bestBurn || (burn == bestBurn && st.getCount() > bestCount)));
                        if (better) {
                            bestCostPerTick = cost;
                            bestBurn = burn;
                            bestCount = st.getCount();
                            bestIdx = i;
                        }
                    } else {
                        int tier = fuelPriorityTier(st);
                        if (tier > bestTier || (tier == bestTier && (burn > bestBurn || (burn == bestBurn && st.getCount() > bestCount)))) {
                            bestTier = tier;
                            bestBurn = burn;
                            bestCount = st.getCount();
                            bestIdx = i;
                        }
                    }
                }
                if (bestIdx < 0) break;
                ItemStack src = invSlots.get(bestIdx);
                int cap = src.getMaxStackSize();
                int needUnits = (deficit + bestBurn - 1) / bestBurn;
                int take = Math.min(needUnits, Math.min(cap, src.getCount()));
                if (take <= 0) break;
                slot1 = src.copyWithCount(take);
                slot1UnitBurn = bestBurn;
                src.shrink(take);
                totalInserted += take;
                loadedTicks += take * bestBurn;
            }
        }

        if (slot1Ref != null && slot1Ref.length > 0) {
            slot1Ref[0] = slot1;
        }
        int remDeficit = Math.max(0, requiredBurnTicks - loadedTicks);
        boolean slot1AtCap = !slot1.isEmpty() && slot1.getCount() >= slot1.getMaxStackSize();
        int remainingInvBurn = estimateEffectiveCarriedFuelBurnTicks(invSlots, burnDurationFn, prebaked);
        boolean genuineShortage = (remDeficit > 0) && !slot1AtCap && (remainingInvBurn < remDeficit);
        return new TechTreePlanner.FurnaceFuelAssessment(requiredBurnTicks, loadedTicks, remDeficit, totalInserted, slot1AtCap, genuineShortage);
    }

    @Nullable
    static Item findUsableFuelInL3(@Nullable HomesteadManager hm) {
        if (hm == null) return null;
        if (hm.selectOwnedStorageContaining(Items.COAL) != null) return Items.COAL;
        if (hm.selectOwnedStorageContaining(Items.CHARCOAL) != null) return Items.CHARCOAL;
        Map<String, Integer> stock = hm.getBelievedStockSnapshot();
        for (Map.Entry<String, Integer> e : stock.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) continue;
            String k = e.getKey();
            if (k.startsWith("crimson_") || k.startsWith("warped_")) continue;
            if (k.endsWith("_planks") || k.endsWith("_log")) {
                ResourceLocation loc = ResourceLocation.tryParse(k.contains(":") ? k : "minecraft:" + k);
                if (loc != null && BuiltInRegistries.ITEM.containsKey(loc)) {
                    Item it = BuiltInRegistries.ITEM.getValue(loc);
                    if (hm.selectOwnedStorageContaining(it) != null) return it;
                }
            }
        }
        return null;
    }
}
