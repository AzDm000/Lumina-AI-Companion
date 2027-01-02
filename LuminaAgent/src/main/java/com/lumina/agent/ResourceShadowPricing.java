package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Capability-Supply Bipartite Shadow Pricing Engine (Dual Marginal Utility Economics):
 *
 * <p>Replaces static item-centric value tables ({@code coal = 0.56}, hardcoded fuel priority tiers,
 * hardcoded eviction whitelists) with a single continuous convex-duality model over orthogonal survival
 * capability dimensions:</p>
 * <ol>
 *   <li><b>Spatial-Discounted Effective Supply</b>: remote homestead chest stock is smoothly discounted
 *       by {@code exp(-distToHome / 48.0)} so underground scarcity reflects on-person capability.</li>
 *   <li><b>No Double-Counting of Dual-Use Goods</b>: multi-purpose goods (Coal for LIGHTING vs FUEL;
 *       Wood for CRAFT vs FUEL) allocate supply proportionally to remaining capability deficits.</li>
 *   <li><b>Dual Shadow Price Vector {@code lambda_c in [0, 1]}</b>:
 *       <ul>
 *         <li><i>Acquisition / Retention Value</i>: smooth Log-Sum-Exp over served capabilities
 *             (auto-boosts Coal in dark caves, auto-protects last escape scaffold blocks underground).</li>
 *         <li><i>Consumption Opportunity Cost</i>: non-target capability value forfeited per unit delivered
 *             (e.g. {@code V_nonFuel(i) / burnTicks(i)} -> burns Planks when Wood is abundant & Coal scarce,
 *             burns Coal when Wood is scarce & Lighting near saturation!).</li>
 *       </ul>
 *   </li>
 * </ol>
 */
public final class ResourceShadowPricing {

    public enum Capability {
        LIGHTING,
        THERMAL_FUEL,
        WOOD_CRAFT,
        TERRAIN_SCAFFOLD,
        IRON_KIT,
        DIAMOND_KIT,
        GOLD_EMERALD
    }

    public record Context(
        boolean subterranean,
        int depthBelowSurface,
        int localLightLevel,
        double distToHome,
        int pendingRawSmeltItems,
        double equippedIronEq,
        double equippedDiamondEq
    ) {
        public double homeDiscount() {
            return Math.exp(-Math.max(0.0, distToHome) / 48.0);
        }
    }

    /** Explicit raw supply counts (carried + home-chest) enabling pure unit testing without a live Minecraft world. */
    public record SupplySnapshot(
        double carriedTorches,
        double carriedCoal,
        double homeCoal,
        double carriedLogs,
        double carriedPlanks,
        double carriedSticks,
        double homeWoodPlankEq,
        double carriedScaffoldBlocks,
        double carriedIronEq,
        double homeIronEq,
        double carriedDiamondEq,
        double homeDiamondEq,
        double carriedGoldEmeraldEq,
        double homeGoldEmeraldEq
    ) {}

    public static final class PriceVector {
        private final Map<Capability, Double> lambda = new EnumMap<>(Capability.class);
        private final Context ctx;
        private final double scaffoldSupply;
        private final double scaffoldTarget;

        private PriceVector(Context ctx, Map<Capability, Double> lambda, double scaffoldSupply, double scaffoldTarget) {
            this.ctx = ctx;
            this.lambda.putAll(lambda);
            this.scaffoldSupply = scaffoldSupply;
            this.scaffoldTarget = scaffoldTarget;
        }

        public double shadowPrice(Capability cap) {
            return lambda.getOrDefault(cap, 0.0);
        }

        public Context context() {
            return ctx;
        }

        /** Smooth Log-Sum-Exp acquisition/retention value in [0, 1] for an ore/resource key. */
        public double acquisitionValueForOreKey(String blockOrItemKey) {
            if (blockOrItemKey == null || blockOrItemKey.isEmpty()) return 0.0;
            String id = blockOrItemKey.toLowerCase();
            if (id.contains("diamond") || id.equals("ancient_debris")) {
                return shadowPrice(Capability.DIAMOND_KIT);
            }
            if (id.contains("emerald")) {
                return UtilityCurves.clamp01(shadowPrice(Capability.GOLD_EMERALD) * 1.12);
            }
            if (id.contains("iron")) {
                return shadowPrice(Capability.IRON_KIT);
            }
            if (id.contains("gold")) {
                return shadowPrice(Capability.GOLD_EMERALD);
            }
            if (id.contains("coal")) {
                return smoothDualMax(shadowPrice(Capability.LIGHTING) * 1.0, shadowPrice(Capability.THERMAL_FUEL) * 0.94);
            }
            return 0.0;
        }

        /**
         * Furnace burn opportunity cost per burn tick:
         * {@code (V_nonFuel(stack) + 0.06 * lambda_fuel) / burnTicks}.
         * Lower value = economically superior fuel to burn right now!
         */
        public double burnOpportunityCostPerTick(ItemStack st, int burnTicks) {
            if (st == null || st.isEmpty() || burnTicks <= 0) return Double.POSITIVE_INFINITY;
            double nonFuelValue = nonFuelShadowValue(st);
            double fuelBaseline = 0.06 * shadowPrice(Capability.THERMAL_FUEL);
            return (nonFuelValue + fuelBaseline) / Math.max(1.0, burnTicks);
        }

        /** Opportunity cost of consuming 1 unit of {@code st} across all non-FUEL capabilities. */
        public double nonFuelShadowValue(ItemStack st) {
            if (st == null || st.isEmpty()) return 0.0;
            if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) {
                return shadowPrice(Capability.LIGHTING);
            }
            if (TechTreePlanner.isBurnableLogItem(st)) {
                // Burning an uncrafted log forfeits 4x wood-craft plank equivalents AND 3x wasted burn ticks!
                return shadowPrice(Capability.WOOD_CRAFT) * 4.0 + 0.35;
            }
            if (TechTreePlanner.isBurnablePlanksItem(st)) {
                return shadowPrice(Capability.WOOD_CRAFT);
            }
            if (st.is(Items.STICK)) {
                return shadowPrice(Capability.WOOD_CRAFT) * 0.45;
            }
            if (st.is(Items.BLAZE_ROD)) {
                return 0.72;
            }
            if (st.is(Items.COAL_BLOCK)) {
                return shadowPrice(Capability.LIGHTING) * 9.0;
            }
            return 0.30;
        }

        /**
         * Continuous eviction retention value in [0.05, 1.0] (1.0 = protected essential):
         * Naturally protects escape scaffold blocks when underground & near scaffold target without hardcoded cobble rules!
         */
        public double retentionValueForEviction(ItemStack st) {
            if (st == null || st.isEmpty()) return 0.0;
            var item = st.getItem();
            if (item instanceof SwordItem || item instanceof PickaxeItem || item instanceof AxeItem
                || item instanceof ShovelItem || item instanceof ArmorItem
                || st.is(Items.BOW) || st.is(Items.CROSSBOW) || st.is(Items.TRIDENT) || st.is(Items.SHIELD)
                || st.is(Items.WATER_BUCKET) || st.is(Items.TOTEM_OF_UNDYING)
                || st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE)
                || st.is(Items.TORCH) || st.is(Items.ENDER_PEARL) || st.isEnchanted()) {
                return 1.0;
            }
            String id = BuiltInRegistries.ITEM.getKey(item).getPath();
            if (id.contains("diamond") || id.contains("netherite") || id.contains("emerald") || id.contains("ancient_debris")) {
                return Math.max(0.88, shadowPrice(Capability.DIAMOND_KIT));
            }
            if (id.contains("iron")) {
                return Math.max(0.54, shadowPrice(Capability.IRON_KIT) * 0.85);
            }
            if (id.contains("gold") || id.contains("ender") || id.contains("blaze")) {
                return Math.max(0.52, shadowPrice(Capability.GOLD_EMERALD) * 0.82);
            }
            if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) {
                return Math.max(0.26, acquisitionValueForOreKey("coal") * 0.90);
            }
            if (st.is(ItemTags.LOGS) || st.is(ItemTags.PLANKS)) {
                double woodVal = shadowPrice(Capability.WOOD_CRAFT);
                return Math.max(0.24, Math.min(0.95, woodVal * (st.is(ItemTags.LOGS) ? 1.05 : 0.85)));
            }
            if (st.has(DataComponents.FOOD) && !st.is(Items.ROTTEN_FLESH)
                && !st.is(Items.SPIDER_EYE) && !st.is(Items.POISONOUS_POTATO)) {
                return 0.65;
            }
            if (isScaffoldBlock(st)) {
                // Continuous scaffold scarcity: if dropping this stack leaves us at/below escape scaffold demand -> protect!
                double remainingAfterDrop = Math.max(0.0, scaffoldSupply - st.getCount());
                if (remainingAfterDrop < scaffoldTarget) {
                    return ctx.subterranean() ? 1.0 : Math.max(0.58, shadowPrice(Capability.TERRAIN_SCAFFOLD));
                }
                return Math.max(0.10, shadowPrice(Capability.TERRAIN_SCAFFOLD) * 0.45);
            }
            if (st.is(Items.BONE) || st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE)
                || st.is(Items.POISONOUS_POTATO) || st.is(Items.WHEAT_SEEDS) || st.is(Items.BEETROOT_SEEDS)
                || st.is(Items.FEATHER) || st.is(Items.FLINT) || st.is(Items.STICK)
                || id.contains("flower") || id.contains("poppy") || id.contains("dandelion")
                || id.contains("sapling") || id.contains("rotten")) {
                return 0.08;
            }
            if (st.is(Items.SAND) || st.is(Items.GRAVEL) || st.is(Items.RAW_COPPER)
                || st.is(Items.REDSTONE) || st.is(Items.LAPIS_LAZULI)) {
                return 0.22;
            }
            return 0.34;
        }
    }

    private ResourceShadowPricing() {}

    /** Smooth Log-Sum-Exp maximum with subtle multi-purpose option premium, clamped to [0, 1]. */
    static double smoothDualMax(double a, double b) {
        double beta = 7.0;
        double m = Math.max(a, b);
        double lse = m + Math.log(Math.exp(beta * (a - m)) + Math.exp(beta * (b - m))) / beta;
        // Center slight optionality bonus so equal dual-use items gain ~+0.05 without inflating saturated values
        double bonusAdjusted = Math.max(m, lse - 0.045);
        return UtilityCurves.clamp01(bonusAdjusted);
    }

    private static double capabilityShadowPrice(double baseWeight, double supply, double target, double plateauRatio, double decayScaleRatio) {
        if (target <= 1e-6) return 0.0;
        double ratio = Math.max(0.0, supply) / target;
        if (ratio <= plateauRatio) {
            return UtilityCurves.clamp01(baseWeight);
        }
        double excess = ratio - plateauRatio;
        return UtilityCurves.clamp01(baseWeight * Math.exp(-excess / Math.max(0.1, decayScaleRatio)));
    }

    /**
     * Calm-Window Optimal Scaffold Portfolio Rebalancing Margin (KKT marginal optimality condition):
     * Compares the dual shadow-price marginal benefit of expanding 1 compressed parent (e.g. Log -> 4x Planks)
     * into ready-to-place scaffold blocks against the raw-log option-reserve cost and inventory slot-compression tax.
     * Positive margin means converting 1 log moves the scaffold system strictly closer to equilibrium.
     */
    public static double computeCalmScaffoldRebalanceMargin(
        int readyScaffoldBlocks,
        int scaffoldTarget,
        int carriedLogs,
        int logReserve,
        int emptySlots,
        boolean needsNewSlot,
        boolean subterranean
    ) {
        if (carriedLogs <= 0 || scaffoldTarget <= 0) return -1.0;
        double wScaf = subterranean ? 0.92 : 0.72;
        double lamScaf = capabilityShadowPrice(wScaf, readyScaffoldBlocks, scaffoldTarget, 1.00, 0.85);
        double shortage = Math.max(0.0, scaffoldTarget - readyScaffoldBlocks);
        double deficitPull = UtilityCurves.saturate(shortage, 6.0);
        double marginalBenefit = lamScaf * deficitPull;

        double excessLogs = Math.max(0, carriedLogs - Math.max(0, logReserve));
        double logReserveCost = (carriedLogs <= logReserve ? 0.35 : 0.0)
            + 0.75 * Math.exp(-excessLogs / 4.0);
        double slotExpansionTax = needsNewSlot
            ? (emptySlots <= 2 ? 1.0 : 0.35 * Math.exp(-Math.max(0, emptySlots) / 5.0))
            : 0.02;
        return marginalBenefit - (logReserveCost + slotExpansionTax + 0.12);
    }

    public static boolean shouldProactivelyExpandLogToPlanks(
        int readyScaffoldBlocks,
        int scaffoldTarget,
        int carriedLogs,
        int logReserve,
        int emptySlots,
        boolean needsNewSlot,
        boolean subterranean
    ) {
        return computeCalmScaffoldRebalanceMargin(
            readyScaffoldBlocks, scaffoldTarget, carriedLogs, logReserve, emptySlots, needsNewSlot, subterranean
        ) > 0.0;
    }

    public static boolean isScaffoldBlock(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        if (st.is(ItemTags.PLANKS)) return true;
        return st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE) || st.is(Items.DIRT)
            || st.is(Items.STONE) || st.is(Items.DEEPSLATE) || st.is(Items.ANDESITE)
            || st.is(Items.DIORITE) || st.is(Items.GRANITE) || st.is(Items.TUFF) || st.is(Items.NETHERRACK);
    }

    /** Pure-math solver computing the dual Shadow Price Vector from supply snapshot & situational context. */
    public static PriceVector solve(SupplySnapshot s, Context ctx) {
        double hDisc = ctx.homeDiscount();
        double effCoal = s.carriedCoal() + s.homeCoal() * hDisc;
        double effWoodPlankEq = s.carriedLogs() * 4.0 + s.carriedPlanks() + s.carriedSticks() * 0.5
            + s.homeWoodPlankEq() * hDisc;
        double effIron = s.carriedIronEq() + s.homeIronEq() * hDisc;
        double effDiamond = s.carriedDiamondEq() + s.homeDiamondEq() * hDisc;
        double effGoldEmerald = s.carriedGoldEmeraldEq() + s.homeGoldEmeraldEq() * hDisc;

        // 1. Context-modulated target demand D_c(ctx) & base urgency weight w_c(ctx)
        double lightTarget = ctx.subterranean() ? (16.0 + Math.min(24.0, ctx.depthBelowSurface() * 0.50)) : 8.0;
        double darkUrgency = ctx.subterranean() ? UtilityCurves.linear(7.0 - ctx.localLightLevel(), 0.0, 7.0) : 0.0;
        double wLight = ctx.subterranean() ? (0.84 + 0.12 * darkUrgency) : 0.48;

        double fuelTarget = 1600.0 + ctx.pendingRawSmeltItems() * 200.0 + (ctx.subterranean() ? 1000.0 : 0.0);
        double wFuel = 0.62 + 0.24 * UtilityCurves.saturate(ctx.pendingRawSmeltItems(), 10.0);

        double woodTarget = ctx.subterranean() ? 36.0 : 28.0;
        double wWood = ctx.subterranean() ? 0.84 : 0.72;

        double scaffoldTarget = ctx.subterranean()
            ? Math.max(24.0, 1.8 * ctx.depthBelowSurface() + 16.0)
            : 16.0;
        double wScaffold = ctx.subterranean() ? 0.90 : 0.36;

        // 2. Proportional allocation of multi-purpose goods (zero double-counting!)
        // 2a. Wood: satisfies WOOD_CRAFT first; surplus above 1.0x woodTarget overflows to THERMAL_FUEL
        double woodForFuelPlanks = Math.max(0.0, effWoodPlankEq - woodTarget);
        double woodFuelTicks = woodForFuelPlanks * 300.0;

        // 2b. Coal: dedicated torches fill LIGHTING first; Coal splits proportionally between remaining LIGHTING & FUEL deficits
        double lightDeficitFrac = UtilityCurves.clamp01(1.0 - s.carriedTorches() / Math.max(1.0, lightTarget));
        double fuelDeficitFrac = UtilityCurves.clamp01(1.0 - woodFuelTicks / Math.max(1.0, fuelTarget));
        double lightPull = wLight * lightDeficitFrac + 0.04;
        double fuelPull = wFuel * fuelDeficitFrac + 0.04;
        double coalToLightShare = lightPull / (lightPull + fuelPull);
        double coalToFuelShare = 1.0 - coalToLightShare;

        double effLightSupply = s.carriedTorches() + effCoal * coalToLightShare * 4.0;
        double effFuelSupply = woodFuelTicks + effCoal * coalToFuelShare * 1600.0;

        Map<Capability, Double> lambdas = new EnumMap<>(Capability.class);
        lambdas.put(Capability.LIGHTING, capabilityShadowPrice(wLight, effLightSupply, lightTarget, 0.80, 0.75));
        lambdas.put(Capability.THERMAL_FUEL, capabilityShadowPrice(wFuel, effFuelSupply, fuelTarget, 0.85, 0.85));
        lambdas.put(Capability.WOOD_CRAFT, capabilityShadowPrice(wWood, effWoodPlankEq, woodTarget, 0.85, 0.70));
        lambdas.put(Capability.TERRAIN_SCAFFOLD, capabilityShadowPrice(wScaffold, s.carriedScaffoldBlocks(), scaffoldTarget, 1.00, 0.85));
        lambdas.put(Capability.IRON_KIT, MarginalOpportunityEvaluator.computeKitReserveMarginalValue(0.80, effIron, ctx.equippedIronEq()));
        lambdas.put(Capability.DIAMOND_KIT, MarginalOpportunityEvaluator.computeKitReserveMarginalValue(0.96, effDiamond, ctx.equippedDiamondEq()));
        lambdas.put(Capability.GOLD_EMERALD, MarginalOpportunityEvaluator.computeConsumableMarginalValue(0.72, effGoldEmerald, 32.0, 32.0));

        return new PriceVector(ctx, lambdas, s.carriedScaffoldBlocks(), scaffoldTarget);
    }

    /** Convenience snapshot builder from live Inventory + HomesteadManager + situational Context. */
    public static PriceVector evaluate(AgentPlayer bot, @Nullable HomesteadManager hm, Context ctx) {
        Inventory inv = bot.getInventory();
        double carriedTorches = 0.0, carriedCoal = 0.0, carriedLogs = 0.0, carriedPlanks = 0.0, carriedSticks = 0.0;
        double carriedScaffold = 0.0, carriedIron = 0.0, carriedDiamond = 0.0, carriedGoldEmerald = 0.0;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            int c = st.getCount();
            if (st.is(Items.TORCH)) carriedTorches += c;
            else if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) carriedCoal += c;
            else if (st.is(Items.COAL_BLOCK)) carriedCoal += c * 9.0;
            else if (st.is(ItemTags.LOGS)) carriedLogs += c;
            else if (st.is(ItemTags.PLANKS)) carriedPlanks += c;
            else if (st.is(Items.STICK)) carriedSticks += c;
            else if (st.is(Items.IRON_INGOT) || st.is(Items.RAW_IRON) || st.is(Items.IRON_ORE) || st.is(Items.DEEPSLATE_IRON_ORE)) carriedIron += c;
            else if (st.is(Items.DIAMOND) || st.is(Items.ANCIENT_DEBRIS)) carriedDiamond += c;
            else if (st.is(Items.GOLD_INGOT) || st.is(Items.RAW_GOLD) || st.is(Items.EMERALD)) carriedGoldEmerald += c;
            if (isScaffoldBlock(st)) carriedScaffold += c;
        }

        double homeCoal = hm != null ? (hm.getBelievedItemCount(Items.COAL) + hm.getBelievedItemCount(Items.CHARCOAL)) : 0.0;
        double homeWood = 0.0;
        double homeIron = hm != null ? (hm.getBelievedItemCount(Items.IRON_INGOT) + hm.getBelievedItemCount(Items.RAW_IRON)) : 0.0;
        double homeDiamond = hm != null ? hm.getBelievedItemCount(Items.DIAMOND) : 0.0;
        double homeGoldEm = hm != null ? (hm.getBelievedItemCount(Items.GOLD_INGOT) + hm.getBelievedItemCount(Items.RAW_GOLD) + hm.getBelievedItemCount(Items.EMERALD)) : 0.0;
        if (hm != null) {
            for (var e : hm.getBelievedStockSnapshot().entrySet()) {
                if (e.getValue() == null || e.getValue() <= 0) continue;
                String k = e.getKey();
                if (k.endsWith("_log")) homeWood += e.getValue() * 4.0;
                else if (k.endsWith("_planks")) homeWood += e.getValue();
            }
        }

        return solve(new SupplySnapshot(
            carriedTorches, carriedCoal, homeCoal, carriedLogs, carriedPlanks, carriedSticks, homeWood,
            carriedScaffold, carriedIron, homeIron, carriedDiamond, homeDiamond, carriedGoldEmerald, homeGoldEm
        ), ctx);
    }

    /** Convenience context constructor for a live AgentPlayer. */
    public static Context buildContextForBot(AgentPlayer bot, @Nullable HomesteadManager hm, int pendingRawSmeltItems) {
        var level = bot.serverLevel();
        var bp = bot.blockPosition();
        var wv = bot.getController().getWorldView();
        boolean sub = wv.isSubterranean(level, bp);
        int surfaceRefY = (hm != null && hm.hasHomestead() && hm.getHomesteadAnchor() != null)
            ? hm.getHomesteadAnchor().getY()
            : level.getSeaLevel();
        int depth = Math.max(0, surfaceRefY - bp.getY());
        int light = Math.max(
            level.getBrightness(net.minecraft.world.level.LightLayer.SKY, bp),
            level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, bp)
        );
        double distHome = (hm != null && hm.hasHomestead() && hm.getHomesteadAnchor() != null)
            ? Math.sqrt(bp.distSqr(hm.getHomesteadAnchor()))
            : 120.0;
        double ironEq = MarginalOpportunityEvaluator.computeEquippedTierEquivalent(bot, "iron");
        double diamondEq = MarginalOpportunityEvaluator.computeEquippedTierEquivalent(bot, "diamond");
        return new Context(sub, depth, light, distHome, pendingRawSmeltItems, ironEq, diamondEq);
    }

    /** Convenience helper: counts raw cookable/smeltable items in carried inventory for fuel demand estimation. */
    public static int countCarriedPendingSmeltItems(List<ItemStack> slots) {
        int n = 0;
        for (ItemStack st : slots) {
            if (st == null || st.isEmpty()) continue;
            if (st.is(Items.RAW_IRON) || st.is(Items.RAW_GOLD) || st.is(Items.RAW_COPPER)
                || st.is(Items.IRON_ORE) || st.is(Items.DEEPSLATE_IRON_ORE)) {
                n += st.getCount();
            }
        }
        return n;
    }
}
