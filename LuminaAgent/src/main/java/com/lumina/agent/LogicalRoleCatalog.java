package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Unified Logical Equipment / Utility Role Catalog & Durability-Amortization Economics (0..35 full inventory).
 *
 * <p>Core Principles:
 * 1. Decouples item type from functional role:
 *    - {@link LogicalRole#COMBAT_AXE} (high-damage / shield-breaker weapon) vs
 *      {@link LogicalRole#UTILITY_AXE} (logging/wood-work tool).
 *    - {@link LogicalRole#TERRAIN_BLOCK} (pillar/bridge blocks) treated as a first-class logical slot
 *      on par with weapon/tool slots across the entire 36-slot backpack.
 * 2. Universal Durability & Enchantment Amortization:
 *    - Routine utility mining/chopping penalizes wearing out precious combat-enchanted tools
 *      (e.g., Sharpness V Diamond Axe) or Fortune/Silk Touch tools on plain rock/wood.
 *    - Mending ({@code mending > 0}) cancels irreversible wear penalties while durability is healthy,
 *      re-engaging protection only when critically near shattering so the tool never breaks before XP repair.
 *    - Unbreaking ({@code unbreaking > 0}) scales expected wear per block by {@code 1 / (u + 1)}.
 *    - Ore blocks grant a Fortune expected-yield bonus so Fortune pickaxes naturally win on ores.</p>
 */
public final class LogicalRoleCatalog {

    public enum LogicalRole {
        COMBAT_MELEE,
        COMBAT_AXE,
        COMBAT_RANGED,
        COMBAT_TRIDENT,
        UTILITY_PICKAXE,
        UTILITY_AXE,
        UTILITY_SHOVEL,
        TERRAIN_BLOCK
    }

    /** Pure snapshot of a tool stack's material/enchantment/durability profile (deterministic for unit tests). */
    public record ToolWearProfile(
        double materialScarcity,
        int combatEnchantSum,
        int efficiencyLevel,
        int fortuneLevel,
        int silkTouchLevel,
        int unbreakingLevel,
        boolean hasMending,
        boolean unbreakable,
        int remainingDurability,
        int maxDurability
    ) {
        public static ToolWearProfile fromStack(ItemStack stack) {
            if (stack == null || stack.isEmpty()) {
                return new ToolWearProfile(0.0, 0, 0, 0, 0, 0, false, true, -1, 0);
            }
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
            double scarcity = materialScarcityFromId(id);

            int combatSum = 0, eff = 0, fort = 0, silk = 0, unb = 0;
            boolean mending = false;
            ItemEnchantments ench = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
            for (var entry : ench.entrySet()) {
                String path = entry.getKey().unwrapKey().map(k -> k.location().getPath()).orElse("");
                int lvl = entry.getIntValue();
                switch (path) {
                    case "sharpness", "smite", "bane_of_arthropods", "fire_aspect",
                        "knockback", "sweeping_edge", "looting", "breach", "density" -> combatSum += lvl;
                    case "efficiency" -> eff = lvl;
                    case "fortune" -> fort = lvl;
                    case "silk_touch" -> silk = lvl;
                    case "unbreaking" -> unb = lvl;
                    case "mending" -> { if (lvl > 0) mending = true; }
                    default -> {}
                }
            }

            boolean unbreakable = stack.has(DataComponents.UNBREAKABLE) || !stack.isDamageableItem();
            int maxDur = stack.isDamageableItem() ? Math.max(1, stack.getMaxDamage()) : 0;
            int remDur = stack.isDamageableItem() ? Math.max(0, maxDur - stack.getDamageValue()) : -1;
            return new ToolWearProfile(scarcity, combatSum, eff, fort, silk, unb, mending, unbreakable, remDur, maxDur);
        }
    }

    private LogicalRoleCatalog() {}

    public static double materialScarcityFromId(String itemPath) {
        if (itemPath == null) return 1.0;
        if (itemPath.startsWith("netherite_")) return 120.0;
        if (itemPath.startsWith("diamond_")) return 40.0;
        if (itemPath.startsWith("iron_")) return 8.0;
        if (itemPath.startsWith("golden_")) return 6.0;
        if (itemPath.startsWith("stone_")) return 2.0;
        if (itemPath.startsWith("wooden_")) return 1.0;
        return 4.0;
    }

    /** True if {@code state} benefits from Fortune extra drops (ores / gravel / redstone / etc.). */
    public static boolean isFortuneValuableBlock(BlockState state) {
        if (state == null || state.isAir()) return false;
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        return id.endsWith("_ore") || id.equals("ancient_debris") || state.is(Blocks.GLOWSTONE);
    }

    /** True if {@code state} requires Silk Touch to avoid shattering (glass / ice / sea lantern / bookshelf). */
    public static boolean isSilkTouchBeneficialBlock(BlockState state) {
        if (state == null || state.isAir()) return false;
        Block b = state.getBlock();
        if (b == Blocks.GLASS || b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE
            || b == Blocks.SEA_LANTERN || b == Blocks.GLOWSTONE || b == Blocks.BOOKSHELF) {
            return true;
        }
        String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
        return id.contains("glass");
    }

    /**
     * Pure-math durability & enchantment wear penalty (in equivalent mining-tick units) for using a tool
     * with {@code profile} on a utility work block.
     *
     * <p>Behavior emerging from one general formula:
     * - Sharpness V Diamond Axe (no Mending) chopping logs incurs heavy combat-investment wear penalty ->
     *   {@link LogicalRole#UTILITY_AXE} preserves it and selects an Iron/Stone axe instead!
     * - Mending cancels irreversible durability wear penalties whenever {@code remainingDurability > 16},
     *   so a Mending Efficiency V + Sharpness V Diamond Axe freely enjoys its full speed!
     * - Critically low durability ({@code <= 16}) re-engages strong shatter-avoidance protection even with Mending.
     * - Fortune III pickaxe mining plain stone incurs protection penalty (saving Fortune for ores),
     *   while mining ores earns a large yield bonus outweighing wear!</p>
     */
    public static double computeWorkWearPenaltyTicks(
        ToolWearProfile profile,
        boolean blockBenefitsFromFortune,
        boolean blockBenefitsFromSilk
    ) {
        if (profile == null || profile.unbreakable()) return 0.0;

        // 1. Base investment value exposed to irreversible wear: material scarcity + misplaced enchantments
        double investValue = profile.materialScarcity();
        // Combat enchantments (Sharpness/Smite/Fire Aspect/etc.) should NOT be burned on chopping wood / digging stone!
        investValue += profile.combatEnchantSum() * 26.0;
        // Utility rare enchantments (Fortune / Silk Touch) are conserved when NOT earning their bonus
        if (profile.fortuneLevel() > 0 && !blockBenefitsFromFortune) {
            investValue += profile.fortuneLevel() * 14.0;
        }
        if (profile.silkTouchLevel() > 0 && !blockBenefitsFromSilk) {
            investValue += 18.0;
        }

        // 2. Vanilla Unbreaking amortization: expected durability points lost per block = 1 / (u + 1)
        double wearProb = 1.0 / (Math.max(0, profile.unbreakingLevel()) + 1.0);

        // 3. Critical shatter-avoidance urgency curve when remaining durability is dangerously low
        double rem = Math.max(0, profile.remainingDurability());
        double nearBreakRisk = UtilityCurves.logistic(rem, 14.0, -0.35); // ~0 when rem > 28, approaches 1 when rem < 10

        // 4. Mending cancels irreversible wear penalty while tool durability is healthy (> 16)!
        double mendingFactor = profile.hasMending()
            ? (0.04 + 0.96 * nearBreakRisk)
            : (1.0 + 2.8 * nearBreakRisk);

        // Convert amortized investment loss into equivalent mining-tick units
        double baseWearTicks = (investValue * 0.28) * wearProb * mendingFactor;

        // Subtract expected Fortune yield bonus when mining actual ores so Fortune pickaxes naturally win on ores
        double yieldBonus = (blockBenefitsFromFortune && profile.fortuneLevel() > 0)
            ? (18.0 + profile.fortuneLevel() * 14.0)
            : 0.0;
        if (blockBenefitsFromSilk && profile.silkTouchLevel() > 0) {
            yieldBonus += 25.0;
        }

        return baseWearTicks - yieldBonus;
    }

    /**
     * Combined work-tool objective (lower is better, in equivalent ticks):
     * {@code mineTicks + wearPenaltyTicks + swapTicks}.
     */
    public static double evaluateEffectiveWorkCostTicks(
        int mineTicks,
        ToolWearProfile profile,
        boolean blockBenefitsFromFortune,
        boolean blockBenefitsFromSilk,
        boolean isInL2Backpack
    ) {
        double swapCost = isInL2Backpack ? 2.0 : 0.0;
        double wear = computeWorkWearPenaltyTicks(profile, blockBenefitsFromFortune, blockBenefitsFromSilk);
        return mineTicks + wear + swapCost;
    }

    /**
     * Scores an Axe stack specifically for {@link LogicalRole#UTILITY_AXE} (chopping wood / planks),
     * separating it cleanly from {@link LogicalRole#COMBAT_AXE} (Sharpness/Smite shield-breaker).
     * Higher score = better dedicated utility logging axe.
     */
    public static double scoreUtilityAxe(ItemStack stack, boolean inHotbar) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof AxeItem)) return -1e9;
        ToolWearProfile p = ToolWearProfile.fromStack(stack);
        double speedScore = HomesteadManager.toolTierScore(stack) * 14.0 + p.efficiencyLevel() * 8.0;
        double wearPenalty = computeWorkWearPenaltyTicks(p, false, false);
        return speedScore - wearPenalty + (inHotbar ? 1.5 : 0.0);
    }

    /**
     * Scores a terrain block stack for {@link LogicalRole#TERRAIN_BLOCK} (pillar / bridge logical slot)
     * across all 36 main slots: bounded logarithmic abundance guarantees strict monotonicity
     * (cheap rocks/dirt > planks >> unexpanded logs even when 64 logs sit in the hotbar!).
     */
    public static double scoreTerrainBlockStack(ItemStack stack, boolean inHotbar) {
        if (!isValidTerrainBlock(stack)) return -1e9;
        Block b = ((BlockItem) stack.getItem()).getBlock();
        double matCost = MovementPhysics.intrinsicMaterialValue(b.defaultBlockState());
        double abundance = Math.log1p(Math.min(64, stack.getCount())) * 0.8;
        return 40.0 - matCost * 2.5 + abundance + (inHotbar ? 1.5 : 0.0);
    }

    /** True if {@code stack} is a safe non-falling full solid block suitable for {@link LogicalRole#TERRAIN_BLOCK}. */
    public static boolean isValidTerrainBlock(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof BlockItem bi)) return false;
        Block b = bi.getBlock();
        if (b instanceof FallingBlock) return false;
        if (stack.is(ItemTags.SAPLINGS)) return false;
        BlockState def = b.defaultBlockState();
        if (def.hasBlockEntity() || SensitiveAuditManager.isFragileOrRedstoneFixture(def)) return false;
        return def.isSolidRender();
    }

    /** Counts total safe placeable {@link LogicalRole#TERRAIN_BLOCK} items across the entire 36-slot backpack. */
    public static int countPlaceableTerrainBlocks(Inventory inv) {
        if (inv == null) return 0;
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (isValidTerrainBlock(st)) {
                total += st.getCount();
            }
        }
        return total;
    }

    /**
     * Counts effective scaffold block capacity across the 36-slot inventory, factoring in pre-baked
     * 2x2 scaffold-amplification DAG edges (e.g. 1 Log = 4 Planks equivalent).
     */
    public static int countEffectiveScaffoldBlocks(Inventory inv) {
        if (inv == null) return 0;
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!isValidTerrainBlock(st)) continue;
            TechTreePlanner.ScaffoldUpgradeRule upg = TechTreePlanner.getScaffoldUpgrade(st.getItem());
            int mult = upg != null ? Math.max(1, (int) Math.floor(upg.amplificationRatio())) : 1;
            total += st.getCount() * mult;
        }
        return total;
    }

    /** Finds the best {@link LogicalRole#TERRAIN_BLOCK} slot across 0..35 (returns -1 if none carried). */
    public static int findBestTerrainBlockSlot(Inventory inv) {
        if (inv == null) return -1;
        int best = -1;
        double bestSc = -1e8;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!isValidTerrainBlock(st)) continue;
            double sc = scoreTerrainBlockStack(st, i < 9);
            if (sc > bestSc) {
                bestSc = sc;
                best = i;
            }
        }
        return best;
    }

    /**
     * Checks whether the agent carries any pickaxe or shovel capable of self-harvesting nearby stone/dirt
     * to replenish an empty {@link LogicalRole#TERRAIN_BLOCK} slot.
     */
    public static boolean hasAnyTerrainHarvestTool(Inventory inv) {
        if (inv == null) return false;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.getItem() instanceof PickaxeItem || st.getItem() instanceof ShovelItem) {
                return true;
            }
        }
        return false;
    }
}
