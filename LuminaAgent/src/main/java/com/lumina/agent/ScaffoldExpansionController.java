package com.lumina.agent;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Pre-baked 2x2 Scaffold-Amplification DAG & Calm-Window Portfolio Rebalancer.
 * Extracted from {@link TechTreePlanner} so morphological block expansion (1 Log -> 4 Planks,
 * 1 Bamboo Block -> 2 Planks) lives in a dedicated, cohesive controller.
 */
final class ScaffoldExpansionController {

    private static final double SCAFFOLD_DAG_CRAFT_EPSILON = 0.08;

    private ScaffoldExpansionController() {}

    /**
     * Pre-bakes single-input 2x2 scaffold-amplification paths via Bellman-Ford DAG relaxation over live MC recipes
     * (zero hardcoded log/plank item IDs).
     */
    static Map<Item, TechTreePlanner.ScaffoldUpgradeRule> bakeScaffoldAmplificationDag(
        Map<Item, List<TechTreePlanner.CraftRule>> craftByOutput,
        Predicate<Item> isValidScaffoldItem
    ) {
        Map<Item, Double> bestYield = new HashMap<>();
        Map<Item, TechTreePlanner.ScaffoldUpgradeRule> upgrades = new HashMap<>();
        List<TechTreePlanner.CraftRule> singleSlotHandRules = new ArrayList<>();

        for (List<TechTreePlanner.CraftRule> rules : craftByOutput.values()) {
            for (TechTreePlanner.CraftRule r : rules) {
                if (r.requires3x3Table() || r.ingredients().size() != 1) continue;
                TechTreePlanner.IngredientSlot slot = r.ingredients().get(0);
                if (slot.count() <= 0 || slot.acceptedItems().isEmpty()) continue;
                if (!isValidScaffoldItem.test(r.outputItem())) continue;
                singleSlotHandRules.add(r);
                bestYield.putIfAbsent(r.outputItem(), 1.0);
                for (Item inItem : slot.acceptedItems()) {
                    bestYield.computeIfAbsent(inItem, it -> isValidScaffoldItem.test(it) ? 1.0 : 0.0);
                }
            }
        }

        for (int pass = 0; pass < 4; pass++) {
            boolean changed = false;
            for (TechTreePlanner.CraftRule r : singleSlotHandRules) {
                double outUnitYield = bestYield.getOrDefault(r.outputItem(), 0.0);
                if (outUnitYield <= 0.0) continue;
                TechTreePlanner.IngredientSlot slot = r.ingredients().get(0);
                int inCount = slot.count();
                double effPerInput = (r.outputCount() * outUnitYield - SCAFFOLD_DAG_CRAFT_EPSILON) / inCount;
                for (Item inItem : slot.acceptedItems()) {
                    if (inItem == r.outputItem()) continue;
                    double curYield = bestYield.getOrDefault(inItem, 0.0);
                    double rawDirect = isValidScaffoldItem.test(inItem) ? 1.0 : 0.0;
                    double ratio = (double) r.outputCount() / inCount;
                    if (ratio > 1.0 + 1e-6 && effPerInput > Math.max(curYield, rawDirect) + 0.05) {
                        bestYield.put(inItem, effPerInput);
                        upgrades.put(inItem, new TechTreePlanner.ScaffoldUpgradeRule(r, inCount, r.outputCount(), ratio));
                        changed = true;
                    }
                }
            }
            if (!changed) break;
        }
        return upgrades;
    }

    /**
     * Just-In-Time 2x2 Morphological Expansion before placing a pillar/bridge/patch block:
     * Uses existing expanded output or expands 1 input via 2x2 hand-craft outside split-second emergencies.
     */
    static int resolveOrExpandScaffoldSlot(
        ServerLevel level, AgentPlayer bot, int candidateSlot, boolean isEmergency,
        Map<Item, TechTreePlanner.ScaffoldUpgradeRule> prebaked
    ) {
        if (candidateSlot < 0 || candidateSlot >= 36) return candidateSlot;
        TechTreePlanner.ensureIndexed(level);
        Inventory inv = bot.getInventory();
        ItemStack st = inv.getItem(candidateSlot);
        if (st.isEmpty()) return candidateSlot;

        TechTreePlanner.ScaffoldUpgradeRule upg = prebaked.get(st.getItem());
        if (upg == null || isEmergency) {
            return candidateSlot;
        }

        Item outItem = upg.rule().outputItem();
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).is(outItem)) {
                return i;
            }
        }
        if (st.getCount() >= upg.inputCount() && TechTreePlanner.executeCraftRule(level, bot, upg.rule())) {
            for (int i = 0; i < 36; i++) {
                if (inv.getItem(i).is(outItem)) {
                    AgentTelemetryProbe.record("AUTONOMY", "SCAFFOLD_DAG_EXPAND", 1_000L,
                        "in=" + BuiltInRegistries.ITEM.getKey(st.getItem()).getPath()
                            + " -> " + upg.outputCount() + "x " + BuiltInRegistries.ITEM.getKey(outItem).getPath());
                    return i;
                }
            }
        }
        return candidateSlot;
    }

    /**
     * Calm-Window Optimal Scaffold Portfolio Rebalancing:
     * Expands at most 1 surplus Log -> 4x Planks per calm cadence when cheap scaffold blocks are scarce
     * and logs are in surplus, governed by {@link ResourceShadowPricing#shouldProactivelyExpandLogToPlanks}.
     */
    static boolean tryCalmScaffoldEquilibriumRebalance(
        ServerLevel level, AgentPlayer bot,
        Map<Item, TechTreePlanner.ScaffoldUpgradeRule> prebaked
    ) {
        TechTreePlanner.ensureIndexed(level);
        Inventory inv = bot.getInventory();
        int readyScaffold = 0;
        int carriedUpgradable = 0;
        int carriedCoal = 0;
        int emptySlots = 0;
        TechTreePlanner.ScaffoldUpgradeRule bestUpg = null;
        int bestSourceCount = 0;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                emptySlots++;
                continue;
            }
            if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) {
                carriedCoal += st.getCount();
            }
            if (ResourceShadowPricing.isScaffoldBlock(st) || st.is(ItemTags.PLANKS)) {
                readyScaffold += st.getCount();
            }
            TechTreePlanner.ScaffoldUpgradeRule upg = prebaked.get(st.getItem());
            if (upg != null && st.getCount() >= upg.inputCount()) {
                carriedUpgradable += st.getCount();
                if (st.getCount() > bestSourceCount) {
                    bestSourceCount = st.getCount();
                    bestUpg = upg;
                }
            }
        }
        if (bestUpg == null || carriedUpgradable <= 0) return false;

        Item outItem = bestUpg.rule().outputItem();
        boolean hasPartialOutStack = false;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(outItem) && st.getCount() + bestUpg.outputCount() <= st.getMaxStackSize()) {
                hasPartialOutStack = true;
                break;
            }
        }
        boolean needsNewSlot = !hasPartialOutStack;
        boolean subterranean = bot.getController().getWorldView().isSubterranean(level, bot.blockPosition());
        int scaffoldTarget = subterranean ? 36 : 18;
        int logReserve = carriedCoal < 8 ? 8 : 4;

        if (!ResourceShadowPricing.shouldProactivelyExpandLogToPlanks(
            readyScaffold, scaffoldTarget, carriedUpgradable, logReserve, emptySlots, needsNewSlot, subterranean
        )) {
            return false;
        }
        if (TechTreePlanner.executeCraftRule(level, bot, bestUpg.rule())) {
            AgentTelemetryProbe.record("AUTONOMY", "SCAFFOLD_EQUILIBRIUM_REBALANCE", 2_000L,
                String.format("ready=%d/%d logs=%d(res=%d) -> +%dx %s",
                    readyScaffold, scaffoldTarget, carriedUpgradable, logReserve,
                    bestUpg.outputCount(), BuiltInRegistries.ITEM.getKey(outItem).getPath()));
            return true;
        }
        return false;
    }
}
