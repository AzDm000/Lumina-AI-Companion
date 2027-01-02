package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.SingleItemRecipe;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.equipment.Equippable;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntFunction;

/**
 * Engine-Polymorphic Minecraft 1.21.4 RecipeManager Reverse-DAG Compiler & Executor.
 *
 * <p>Introspects {@link ServerLevel#recipeAccess()} dynamically (Shaped, Shapeless, Smelting, Blasting, Smoking)
 * without hardcoded recipe tables, plans across L1 (hotbar) + L2 (backpack) + L3 (subjective homestead chest belief),
 * prevents storage-block unpack cycles via recursion-stack guards, and supports 2x2 damaged tool merging.</p>
 */
public final class TechTreePlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");

    public enum StepKind {
        ALREADY_HAVE,
        CRAFT_2X2,
        USE_CRAFTING_TABLE,
        SMELT_IN_FURNACE,
        WITHDRAW_L3_CHEST,
        GATHER_WOOD,
        EXPLORE_CAVE_MINE,
        SHEAR_SHEEP,
        GATHER_STRING,
        GATHER_FLINT,
        GATHER_FEATHER,
        GATHER_LEATHER,
        UNREACHABLE
    }

    public enum MineResource {
        COBBLESTONE,
        COAL,
        IRON,
        SAND,
        GRAVEL,
        COBWEB
    }

    public record IngredientSlot(Ingredient ingredient, int count, List<Item> acceptedItems) {}

    public record CraftRule(
        String recipeId,
        Item outputItem,
        int outputCount,
        boolean requires3x3Table,
        List<IngredientSlot> ingredients
    ) {}

    public record SmeltRule(
        String recipeId,
        Item outputItem,
        int outputCount,
        Ingredient inputIngredient,
        List<Item> acceptedInputs
    ) {}

    public record PlanStep(
        StepKind kind,
        @Nullable CraftRule craftRule,
        @Nullable SmeltRule smeltRule,
        @Nullable Item targetItem,
        int targetCount,
        @Nullable MineResource mineResource,
        double estimatedDagCost,
        @Nullable Ingredient targetIngredient
    ) {
        public PlanStep(
            StepKind kind,
            @Nullable CraftRule craftRule,
            @Nullable SmeltRule smeltRule,
            @Nullable Item targetItem,
            int targetCount,
            @Nullable MineResource mineResource,
            double estimatedDagCost
        ) {
            this(kind, craftRule, smeltRule, targetItem, targetCount, mineResource, estimatedDagCost, null);
        }
    }

    private static volatile boolean indexed = false;
    private static final Map<Item, List<CraftRule>> CRAFT_BY_OUTPUT = new HashMap<>();
    private static final Map<Item, List<SmeltRule>> SMELT_BY_OUTPUT = new HashMap<>();
    private static final Map<Item, FuelUpgradeRule> PREBAKED_FUEL_UPGRADE = new HashMap<>();
    private static final Map<Item, ScaffoldUpgradeRule> PREBAKED_SCAFFOLD_UPGRADE = new HashMap<>();
    private static final double FUEL_DAG_CRAFT_OVERHEAD_TICKS = 4.0;
    private static final double SCAFFOLD_DAG_CRAFT_EPSILON = 0.08;

    /** Pre-baked 2x2 fuel-amplification DAG edge: crafting {@code rule} yields strictly higher burn ticks per input! */
    public record FuelUpgradeRule(
        CraftRule rule,
        int inputCount,
        int effectiveBurnPerInput,
        int netBurnGainPerInput
    ) {}

    /**
     * Pre-baked 2x2 scaffold-amplification DAG edge (exact Bellman-Ford twin of {@link FuelUpgradeRule}):
     * crafting {@code rule} yields strictly higher usable non-falling terrain block count per input
     * (e.g. 1x Log -> 4x Planks [4.0x], 1x BambooBlock -> 2x BambooPlanks [2.0x]).
     */
    public record ScaffoldUpgradeRule(
        CraftRule rule,
        int inputCount,
        int outputCount,
        double amplificationRatio
    ) {}

    private TechTreePlanner() {}

    public static synchronized void ensureIndexed(ServerLevel level) {
        if (indexed) return;
        CRAFT_BY_OUTPUT.clear();
        SMELT_BY_OUTPUT.clear();
        PREBAKED_FUEL_UPGRADE.clear();
        PREBAKED_SCAFFOLD_UPGRADE.clear();

        Collection<RecipeHolder<?>> all = level.recipeAccess().getRecipes();
        int craftCount = 0;
        int smeltCount = 0;

        for (RecipeHolder<?> holder : all) {
            Recipe<?> rec = holder.value();
            if (rec.isSpecial()) continue;
            String recId = holder.id().location().getPath();

            try {
                if (rec instanceof ShapedRecipe sr) {
                    int w = sr.getWidth();
                    int h = sr.getHeight();
                    List<Optional<Ingredient>> rawIngs = sr.getIngredients();
                    List<ItemStack> protoGrid = new ArrayList<>(w * h);
                    Map<Ingredient, Integer> grouped = new HashMap<>();

                    for (int i = 0; i < w * h; i++) {
                        Optional<Ingredient> opt = i < rawIngs.size() ? rawIngs.get(i) : Optional.empty();
                        if (opt.isPresent() && !opt.get().isEmpty()) {
                            Ingredient ing = opt.get();
                            Optional<Item> sample = ing.items().findFirst().map(net.minecraft.core.Holder::value);
                            protoGrid.add(sample.map(ItemStack::new).orElse(ItemStack.EMPTY));
                            grouped.merge(ing, 1, Integer::sum);
                        } else {
                            protoGrid.add(ItemStack.EMPTY);
                        }
                    }
                    ItemStack out = sr.assemble(CraftingInput.of(w, h, protoGrid), level.registryAccess());
                    if (!out.isEmpty() && !grouped.isEmpty()) {
                        CraftRule rule = new CraftRule(
                            recId, out.getItem(), Math.max(1, out.getCount()),
                            w > 2 || h > 2, toIngredientSlots(grouped)
                        );
                        CRAFT_BY_OUTPUT.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(rule);
                        craftCount++;
                    }
                } else if (rec instanceof ShapelessRecipe sl) {
                    List<Ingredient> rawIngs = sl.placementInfo().ingredients();
                    if (rawIngs.isEmpty() || rawIngs.size() > 9) continue;
                    int w = rawIngs.size() <= 4 ? 2 : 3;
                    int h = rawIngs.size() <= 2 ? 1 : (rawIngs.size() <= 4 ? 2 : 3);
                    List<ItemStack> protoGrid = new ArrayList<>(w * h);
                    Map<Ingredient, Integer> grouped = new HashMap<>();
                    for (int i = 0; i < w * h; i++) {
                        if (i < rawIngs.size() && !rawIngs.get(i).isEmpty()) {
                            Ingredient ing = rawIngs.get(i);
                            Optional<Item> sample = ing.items().findFirst().map(net.minecraft.core.Holder::value);
                            protoGrid.add(sample.map(ItemStack::new).orElse(ItemStack.EMPTY));
                            grouped.merge(ing, 1, Integer::sum);
                        } else {
                            protoGrid.add(ItemStack.EMPTY);
                        }
                    }
                    ItemStack out = sl.assemble(CraftingInput.of(w, h, protoGrid), level.registryAccess());
                    if (!out.isEmpty() && !grouped.isEmpty()) {
                        CraftRule rule = new CraftRule(
                            recId, out.getItem(), Math.max(1, out.getCount()),
                            rawIngs.size() > 4, toIngredientSlots(grouped)
                        );
                        CRAFT_BY_OUTPUT.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(rule);
                        craftCount++;
                    }
                } else if (rec instanceof SingleItemRecipe sir
                    && (rec.getType() == RecipeType.SMELTING || rec.getType() == RecipeType.BLASTING || rec.getType() == RecipeType.SMOKING)) {
                    if (rec.getType() != RecipeType.SMELTING) continue; // SMELTING covers all furnace recipes universally
                    Ingredient in = sir.input();
                    Optional<Item> sample = in.items().findFirst().map(net.minecraft.core.Holder::value);
                    if (sample.isPresent()) {
                        ItemStack out = sir.assemble(new SingleRecipeInput(new ItemStack(sample.get())), level.registryAccess());
                        if (!out.isEmpty()) {
                            List<Item> accepted = in.items().map(net.minecraft.core.Holder::value).toList();
                            // Value-Conservation Invariant: never index destructive gear-salvage smelting rules
                            // (e.g. smelting iron_axe/armor -> 1 iron_nugget destroys >96% of material value!)
                            if (isDestructiveGearSalvageSmelt(accepted, out.getItem())) {
                                continue;
                            }
                            SmeltRule rule = new SmeltRule(recId, out.getItem(), Math.max(1, out.getCount()), in, accepted);
                            SMELT_BY_OUTPUT.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(rule);
                            smeltCount++;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        PREBAKED_FUEL_UPGRADE.putAll(bakeFuelAmplificationDag(CRAFT_BY_OUTPUT, st -> burnDurationTicks(level, st)));
        PREBAKED_SCAFFOLD_UPGRADE.putAll(bakeScaffoldAmplificationDag(
            CRAFT_BY_OUTPUT, it -> LogicalRoleCatalog.isValidTerrainBlock(it.getDefaultInstance())
        ));
        indexed = true;
        LOGGER.info("[LuminaAgent] TechTreePlanner indexed {} crafting, {} smelting rules, {} fuel-amp & {} scaffold-amp DAG paths from 1.21.4 RecipeManager.",
            craftCount, smeltCount, PREBAKED_FUEL_UPGRADE.size(), PREBAKED_SCAFFOLD_UPGRADE.size());
    }

    /**
     * Pre-bakes single-input 2x2 scaffold-amplification paths via Bellman-Ford DAG relaxation over live MC recipes
     * (isomorphic to {@link #bakeFuelAmplificationDag}, zero hardcoded log/plank item IDs!):
     * - 1x Log / Stripped Log / Stem -> 4x matching Planks (4.0x scaffold yield) EMERGES naturally;
     * - 1x Bamboo Block -> 2x Bamboo Planks (2.0x scaffold yield) EMERGES naturally;
     * - 4x Log -> 3x Wood (0.75x), 4x Cobble -> 4x Brick (1.0x), 1x Iron Block -> 9x Ingots (non-block),
     *   and 3x Planks -> 6x Slabs (3x3 table) are all automatically rejected!
     */
    static Map<Item, ScaffoldUpgradeRule> bakeScaffoldAmplificationDag(
        Map<Item, List<CraftRule>> craftByOutput,
        java.util.function.Predicate<Item> isValidScaffoldItem
    ) {
        Map<Item, Double> bestYield = new HashMap<>();
        Map<Item, ScaffoldUpgradeRule> upgrades = new HashMap<>();
        List<CraftRule> singleSlotHandRules = new ArrayList<>();

        for (List<CraftRule> rules : craftByOutput.values()) {
            for (CraftRule r : rules) {
                if (r.requires3x3Table() || r.ingredients().size() != 1) continue;
                IngredientSlot slot = r.ingredients().get(0);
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
            for (CraftRule r : singleSlotHandRules) {
                double outUnitYield = bestYield.getOrDefault(r.outputItem(), 0.0);
                if (outUnitYield <= 0.0) continue;
                IngredientSlot slot = r.ingredients().get(0);
                int inCount = slot.count();
                double effPerInput = (r.outputCount() * outUnitYield - SCAFFOLD_DAG_CRAFT_EPSILON) / inCount;
                for (Item inItem : slot.acceptedItems()) {
                    if (inItem == r.outputItem()) continue;
                    double curYield = bestYield.getOrDefault(inItem, 0.0);
                    double rawDirect = isValidScaffoldItem.test(inItem) ? 1.0 : 0.0;
                    double ratio = (double) r.outputCount() / inCount;
                    if (ratio > 1.0 + 1e-6 && effPerInput > Math.max(curYield, rawDirect) + 0.05) {
                        bestYield.put(inItem, effPerInput);
                        upgrades.put(inItem, new ScaffoldUpgradeRule(r, inCount, r.outputCount(), ratio));
                        changed = true;
                    }
                }
            }
            if (!changed) break;
        }
        return upgrades;
    }

    /** O(1) lookup of any pre-baked 2x2 scaffold-amplification rule for {@code item} (null if none). */
    @Nullable
    public static ScaffoldUpgradeRule getScaffoldUpgrade(@Nullable Item item) {
        return item != null ? PREBAKED_SCAFFOLD_UPGRADE.get(item) : null;
    }

    /**
     * Just-In-Time 2x2 Morphological Expansion before placing a pillar/bridge/patch block:
     * If {@code candidateSlot} holds a DAG-amplifiable compressed parent (e.g. Log -> 4x Planks) and this is NOT
     * a split-second emergency, automatically uses existing expanded output or expands 1 input via 2x2 hand-craft
     * so raw logs are NEVER wasted on scaffolding!
     */
    public static int resolveOrExpandScaffoldSlot(
        ServerLevel level, AgentPlayer bot, int candidateSlot, boolean isEmergency
    ) {
        if (candidateSlot < 0 || candidateSlot >= 36) return candidateSlot;
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        ItemStack st = inv.getItem(candidateSlot);
        if (st.isEmpty()) return candidateSlot;

        ScaffoldUpgradeRule upg = PREBAKED_SCAFFOLD_UPGRADE.get(st.getItem());
        if (upg == null || isEmergency) {
            return candidateSlot;
        }

        // First check if expanded output (e.g. matching Planks) is already sitting in inventory
        Item outItem = upg.rule().outputItem();
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).is(outItem)) {
                return i;
            }
        }
        // Otherwise expand 1 unit via 2x2 hand-craft (1 Log -> 4 Planks) if inventory can accept the output!
        if (st.getCount() >= upg.inputCount() && executeCraftRule(level, bot, upg.rule())) {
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
     * When NOT in combat, checks the {@link ResourceShadowPricing#shouldProactivelyExpandLogToPlanks} KKT
     * equilibrium condition and expands at most 1 surplus Log -> 4x Planks per calm cadence when cheap
     * non-plank scaffold blocks are scarce and logs are in surplus (never bloats full bags or drains reserve!).
     */
    public static boolean tryCalmScaffoldEquilibriumRebalance(ServerLevel level, AgentPlayer bot) {
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        int readyScaffold = 0;
        int carriedUpgradable = 0;
        int carriedCoal = 0;
        int emptySlots = 0;
        ScaffoldUpgradeRule bestUpg = null;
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
            ScaffoldUpgradeRule upg = PREBAKED_SCAFFOLD_UPGRADE.get(st.getItem());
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
        if (executeCraftRule(level, bot, bestUpg.rule())) {
            AgentTelemetryProbe.record("AUTONOMY", "SCAFFOLD_EQUILIBRIUM_REBALANCE", 2_000L,
                String.format("ready=%d/%d logs=%d(res=%d) -> +%dx %s",
                    readyScaffold, scaffoldTarget, carriedUpgradable, logReserve,
                    bestUpg.outputCount(), BuiltInRegistries.ITEM.getKey(outItem).getPath()));
            return true;
        }
        return false;
    }

    /**
     * Pre-bakes single-input 2x2 fuel-amplification paths via Bellman-Ford DAG relaxation over real MC recipes
     * and vanilla FuelValues (zero hardcoded log/plank rules!):
     * - 1 oak_log (300t) -> 4 oak_planks (1200t - 4t = 1196t) EMERGES naturally (+896t gain);
     * - 1 bamboo_block (300t) -> 2 bamboo_planks (596t) EMERGES naturally (+296t gain);
     * - 2 planks (600t) -> 4 sticks (396t), 3 planks (900t) -> 6 slabs (896t), 1 coal_block (16000t) -> 9 coal (14396t)
     *   all have <= 0 net gain and are automatically rejected!
     */
    static Map<Item, FuelUpgradeRule> bakeFuelAmplificationDag(
        Map<Item, List<CraftRule>> craftByOutput,
        ToIntFunction<ItemStack> burnFn
    ) {
        Map<Item, Double> bestBurn = new HashMap<>();
        Map<Item, FuelUpgradeRule> upgrades = new HashMap<>();
        List<CraftRule> singleSlotHandRules = new ArrayList<>();

        for (List<CraftRule> rules : craftByOutput.values()) {
            for (CraftRule r : rules) {
                if (r.requires3x3Table() || r.ingredients().size() != 1) continue;
                IngredientSlot slot = r.ingredients().get(0);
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
            for (CraftRule r : singleSlotHandRules) {
                double outUnitBurn = bestBurn.getOrDefault(r.outputItem(), 0.0);
                double outTotalBurn = r.outputCount() * outUnitBurn;
                if (outTotalBurn <= FUEL_DAG_CRAFT_OVERHEAD_TICKS) continue;
                IngredientSlot slot = r.ingredients().get(0);
                int inCount = slot.count();
                double yieldPerInput = (outTotalBurn - FUEL_DAG_CRAFT_OVERHEAD_TICKS) / (double) inCount;
                for (Item inItem : slot.acceptedItems()) {
                    if (inItem == r.outputItem()) continue;
                    double curBest = bestBurn.getOrDefault(inItem, 0.0);
                    int directBurn = Math.max(0, burnFn.applyAsInt(inItem.getDefaultInstance()));
                    // Only index genuine fuel-amplification upgrades (either amplifying an existing fuel or
                    // converting a raw single-ingredient biomass directly into fuel with net gain > 0)
                    if (yieldPerInput > curBest + 1e-3 && yieldPerInput > directBurn + 1e-3) {
                        bestBurn.put(inItem, yieldPerInput);
                        int effInt = (int) Math.round(yieldPerInput);
                        upgrades.put(inItem, new FuelUpgradeRule(r, inCount, effInt, Math.max(1, effInt - directBurn)));
                        changed = true;
                    }
                }
            }
            if (!changed) break;
        }
        return upgrades;
    }

    private static List<IngredientSlot> toIngredientSlots(Map<Ingredient, Integer> grouped) {
        List<IngredientSlot> list = new ArrayList<>(grouped.size());
        for (var e : grouped.entrySet()) {
            List<Item> accepted = e.getKey().items().map(net.minecraft.core.Holder::value).toList();
            list.add(new IngredientSlot(e.getKey(), e.getValue(), accepted));
        }
        return list;
    }

    // =========================================================================
    // Reverse-DAG Next-Step Resolver across L1 + L2 + L3 Subjective Belief
    // =========================================================================

    public static PlanStep planForItem(
        ServerLevel level, AgentPlayer bot, Item target, int desiredTotal, boolean allowL3Belief
    ) {
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        int carried = countCarried(inv, target) + countEquippedArmor(inv, target);
        if (carried >= desiredTotal) {
            return new PlanStep(StepKind.ALREADY_HAVE, null, null, target, 0, null, 0.0);
        }

        int missing = desiredTotal - carried;
        HomesteadManager hm = bot.getController().getHomesteadManager();
        PlanStep l3Direct = null;
        if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
            int inL3 = hm.getBelievedItemCount(target);
            if (inL3 > 0) {
                double commute = estimateL3CommuteCost(bot, hm);
                l3Direct = new PlanStep(StepKind.WITHDRAW_L3_CHEST, null, null, target, Math.min(missing, inL3), null, 1.4 + commute);
            }
        }

        Set<Item> visiting = new HashSet<>();
        Map<Item, PlanStep> memo = new HashMap<>();
        PlanStep localPlan = resolveMissingRecursive(level, bot, target, missing, allowL3Belief, visiting, memo, 0);
        return chooseCheaperPlanStep(l3Direct, localPlan);
    }

    /** Fair minimum-cost DAG arbitration between two candidate steps (e.g. L3 home withdrawal vs local craft/smelt). */
    static PlanStep chooseCheaperPlanStep(@Nullable PlanStep a, @Nullable PlanStep b) {
        if (a == null || a.kind() == StepKind.UNREACHABLE) return b;
        if (b == null || b.kind() == StepKind.UNREACHABLE) return a;
        return a.estimatedDagCost() <= b.estimatedDagCost() ? a : b;
    }

    /**
     * Unified spatial commute friction C_commute combining surface Weber-Fechner travel cost
     * with real subterranean vertical climb and CaveTopologyGraph homing tortuosity.
     */
    public static double computeTotalCommuteFriction(
        double baseLogCommute, boolean subterranean, double depthBelowHome, double homingDirectedCost
    ) {
        double base = Math.max(0.0, baseLogCommute);
        if (!subterranean) return base;
        double depthPen = 0.14 * Math.max(0.0, depthBelowHome);
        double topoPen = Double.isFinite(homingDirectedCost)
            ? 0.03 * Math.min(120.0, Math.max(0.0, homingDirectedCost))
            : 3.6;
        return base + depthPen + topoPen;
    }

    /** Estimates unified round-trip commute friction to L3 homestead storage (surface + subterranean climb/topology). */
    public static double estimateL3CommuteCost(AgentPlayer bot, @Nullable HomesteadManager hm) {
        if (bot == null || hm == null || !hm.hasHomestead()) return 0.0;
        net.minecraft.core.BlockPos anchor = hm.getHomesteadAnchor() != null
            ? hm.getHomesteadAnchor()
            : hm.getOwnedChestPos();
        if (anchor == null) return 0.0;
        SubjectiveWorldView wv = bot.getController().getWorldView();
        long now = System.currentTimeMillis();
        double oneWaySec = wv.estimateOneWayReturnTimeSec(bot.blockPosition(), anchor, now);
        double baseLog = SubjectiveWorldView.computeLogCommuteCost(oneWaySec);
        boolean sub = wv.isSubterranean(bot.serverLevel(), bot.blockPosition());
        double depth = Math.max(0.0, anchor.getY() - bot.getY());
        double homingCost = sub
            ? wv.getTopologyGraph().estimateHomingCost(bot.blockPosition(), now).directedCost()
            : 0.0;
        return computeTotalCommuteFriction(baseLog, sub, depth, homingCost);
    }

    /**
     * Continuous commute-vs-field-setup cost comparison for home workstations (zero magic 48m cutoff):
     * Prefers commuting back to the owned home workstation whenever Weber-Fechner round-trip commute friction
     * is cheaper than crafting/placing/tearing down a temporary field copy.
     */
    public static boolean shouldPreferHomeWorkstation(AgentPlayer bot, @Nullable HomesteadManager hm, boolean isFurnace) {
        if (bot == null || hm == null || !hm.hasHomestead()) return false;
        net.minecraft.core.BlockPos station = isFurnace ? hm.getOwnedFurnacePos() : hm.getOwnedCraftingTablePos();
        if (station == null) return false;
        double commuteCost = estimateL3CommuteCost(bot, hm);
        double fieldSetupCost = isFurnace ? 3.8 : 2.8;
        return commuteCost <= fieldSetupCost;
    }

    private static PlanStep resolveMissingRecursive(
        ServerLevel level, AgentPlayer bot, Item target, int needed,
        boolean allowL3Belief, Set<Item> visiting, Map<Item, PlanStep> memo, int depth
    ) {
        if (depth > 5 || !visiting.add(target)) {
            return classifyRawGatherLeaf(target, needed);
        }
        // Single-call DAG memoization: only reuse/store when visiting.size()==1 (top-level sub-tree)
        // so cycle-pruned deep branches can never poison sibling branches with suboptimal/UNREACHABLE results!
        if (needed <= 1 && visiting.size() == 1) {
            PlanStep cached = memo.get(target);
            if (cached != null) {
                visiting.remove(target);
                return cached;
            }
        }

        try {
            Inventory inv = bot.getInventory();

            // 1. Check direct raw-resource leaf shortcuts when appropriate
            PlanStep rawLeaf = tryDirectNaturalLeaf(target, needed);
            if (rawLeaf != null && !CRAFT_BY_OUTPUT.containsKey(target) && !SMELT_BY_OUTPUT.containsKey(target)) {
                return rawLeaf;
            }

            PlanStep bestSubStep = null;
            double bestCost = Double.POSITIVE_INFINITY;

            // 2. Evaluate Crafting Rules (Shaped / Shapeless)
            List<CraftRule> craftRules = CRAFT_BY_OUTPUT.getOrDefault(target, List.of());
            for (CraftRule rule : craftRules) {
                if (createsVisitingCycle(rule, visiting)) {
                    continue;
                }
                if (isUnpackStorageCycleRule(rule)) {
                    // Only consider unpacking storage block (e.g. iron_block -> 9 iron_ingot) if we ALREADY hold the block!
                    IngredientSlot s0 = rule.ingredients().get(0);
                    if (countMatchingIngredient(inv, s0.ingredient()) < s0.count()) continue;
                }

                int batches = Math.max(1, (int) Math.ceil((double) needed / rule.outputCount()));
                PlanStep firstMissingDep = null;
                double totalRuleCost = rule.requires3x3Table() ? 1.1 : 0.4;
                boolean feasible = true;

                for (IngredientSlot slot : rule.ingredients()) {
                    int reqCount = slot.count() * batches;
                    int haveCarried = countMatchingIngredient(inv, slot.ingredient());
                    if (haveCarried >= reqCount) continue;

                    int deficit = reqCount - haveCarried;
                    PlanStep sub = resolveIngredientSlot(level, bot, slot, deficit, allowL3Belief, visiting, memo, depth + 1);
                    if (sub.kind() == StepKind.UNREACHABLE) {
                        feasible = false;
                        break;
                    }
                    totalRuleCost += sub.estimatedDagCost();
                    if (firstMissingDep == null) {
                        firstMissingDep = sub;
                    }
                }

                if (!feasible) continue;

                if (firstMissingDep == null) {
                    // All ingredients for this CraftRule are right here in L1 + L2!
                    StepKind craftKind = rule.requires3x3Table() ? StepKind.USE_CRAFTING_TABLE : StepKind.CRAFT_2X2;
                    if (rule.requires3x3Table() && !hasCraftingTableAvailableOrCarried(level, bot)) {
                        // Sub-plan a crafting table first!
                        if (!visiting.contains(Items.CRAFTING_TABLE)) {
                            PlanStep tableStep = resolveMissingRecursive(level, bot, Items.CRAFTING_TABLE, 1, allowL3Belief, visiting, memo, depth + 1);
                            if (tableStep.kind() != StepKind.UNREACHABLE && totalRuleCost + 1.0 < bestCost) {
                                bestCost = totalRuleCost + 1.0;
                                bestSubStep = tableStep;
                            }
                        }
                        continue;
                    }
                    if (totalRuleCost < bestCost) {
                        bestCost = totalRuleCost;
                        bestSubStep = new PlanStep(craftKind, rule, null, target, batches, null, totalRuleCost);
                    }
                } else if (totalRuleCost < bestCost) {
                    bestCost = totalRuleCost;
                    bestSubStep = new PlanStep(
                        firstMissingDep.kind(), firstMissingDep.craftRule(), firstMissingDep.smeltRule(),
                        firstMissingDep.targetItem(), firstMissingDep.targetCount(), firstMissingDep.mineResource(),
                        totalRuleCost, firstMissingDep.targetIngredient()
                    );
                }
            }

            // 3. Evaluate Smelting Rules (e.g. raw_iron -> iron_ingot, log -> charcoal, sand -> glass)
            List<SmeltRule> smeltRules = SMELT_BY_OUTPUT.getOrDefault(target, List.of());
            for (SmeltRule sRule : smeltRules) {
                HomesteadManager hmSmelt = bot.getController().getHomesteadManager();
                // Check unified WorldBeliefStore across BOTH active field furnaces AND owned home furnaces;
                // compete fairly on total DAG accessCost so nearby field furnaces beat mining/home while distant
                // home furnaces never block local cave smelting!
                WorldBeliefStore.PendingSmeltChoice pending = hmSmelt.getBeliefStore()
                    .inspectBestPendingSmelt(level, bot, target, sRule.acceptedInputs(), allowL3Belief);
                if (pending != null && pending.summary().totalAvailableOrPending() > 0) {
                    double c = pending.accessCost();
                    if (c < bestCost) {
                        bestCost = c;
                        bestSubStep = new PlanStep(
                            StepKind.SMELT_IN_FURNACE, null, sRule, target,
                            Math.min(needed, pending.summary().totalAvailableOrPending()), null, c
                        );
                    }
                }

                int haveInput = countMatchingIngredient(inv, sRule.inputIngredient());
                double smeltCost = 2.0;

                // Ensure furnace exists nearby, at homestead, or in inventory; otherwise sub-plan Items.FURNACE!
                if (!hasFurnaceAvailableOrCarried(level, bot)) {
                    if (!visiting.contains(Items.FURNACE)) {
                        PlanStep fStep = resolveMissingRecursive(level, bot, Items.FURNACE, 1, allowL3Belief, visiting, memo, depth + 1);
                        if (fStep.kind() != StepKind.UNREACHABLE && smeltCost + fStep.estimatedDagCost() < bestCost) {
                            bestCost = smeltCost + fStep.estimatedDagCost();
                            bestSubStep = fStep;
                        }
                    }
                    continue;
                }

                if (haveInput > 0) {
                    // Thermodynamic fuel budget check: ensure carried fuel (counting 1 log = 4 planks = 1200t)
                    // can cover the planned smelt batch; compete L3 home fuel fairly against local wood harvesting!
                    int plannedSmelt = Math.min(haveInput, Math.max(1, needed));
                    int requiredBurnTicks = plannedSmelt * FURNACE_COOK_TICKS_PER_ITEM;
                    int carriedBurnTicks = estimateEffectiveCarriedFuelBurnTicks(inv, st -> burnDurationTicks(level, st));
                    if (carriedBurnTicks < requiredBurnTicks) {
                        HomesteadManager hm = bot.getController().getHomesteadManager();
                        if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
                            Item l3Fuel = findUsableFuelInL3(hm);
                            if (l3Fuel != null) {
                                int unitBurn = isBurnableLogItem(l3Fuel.getDefaultInstance())
                                    ? 1200
                                    : Math.max(100, burnDurationTicks(level, l3Fuel.getDefaultInstance()));
                                int withdrawCount = Math.max(1, Math.min(64,
                                    (requiredBurnTicks - carriedBurnTicks + unitBurn - 1) / unitBurn));
                                double c = smeltCost + 1.5 + estimateL3CommuteCost(bot, hm);
                                if (c < bestCost) {
                                    bestCost = c;
                                    bestSubStep = new PlanStep(StepKind.WITHDRAW_L3_CHEST, null, null, l3Fuel, withdrawCount, null, c);
                                }
                            }
                        }
                        int missingLogs = Math.max(1, (requiredBurnTicks - carriedBurnTicks + 1199) / 1200);
                        PlanStep fuelStep = new PlanStep(StepKind.GATHER_WOOD, null, null, Items.OAK_LOG, missingLogs, null, smeltCost + 2.0);
                        if (fuelStep.estimatedDagCost() < bestCost) {
                            bestCost = fuelStep.estimatedDagCost();
                            bestSubStep = fuelStep;
                        }
                        continue;
                    }
                    if (smeltCost < bestCost) {
                        bestCost = smeltCost;
                        bestSubStep = new PlanStep(StepKind.SMELT_IN_FURNACE, null, sRule, target, needed, null, smeltCost);
                    }
                } else {
                    // Compete L3 chest raw input (e.g. raw_iron) fairly against local cave mining by total DAG cost!
                    HomesteadManager hm = bot.getController().getHomesteadManager();
                    if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
                        Item l3Raw = findAcceptedItemInL3(hm, sRule.acceptedInputs());
                        if (l3Raw != null) {
                            double c = smeltCost + 1.5 + estimateL3CommuteCost(bot, hm);
                            if (c < bestCost) {
                                bestCost = c;
                                bestSubStep = new PlanStep(StepKind.WITHDRAW_L3_CHEST, null, null, l3Raw, needed, null, c);
                            }
                        }
                    }
                    Item rawTarget = choosePreferredSmeltInput(sRule.acceptedInputs(), target);
                    if (rawTarget != null && !visiting.contains(rawTarget)) {
                        PlanStep rawStep = resolveMissingRecursive(level, bot, rawTarget, needed, allowL3Belief, visiting, memo, depth + 1);
                        if (rawStep.kind() != StepKind.UNREACHABLE && smeltCost + rawStep.estimatedDagCost() < bestCost) {
                            bestCost = smeltCost + rawStep.estimatedDagCost();
                            bestSubStep = new PlanStep(
                                rawStep.kind(), rawStep.craftRule(), rawStep.smeltRule(),
                                rawStep.targetItem(), rawStep.targetCount(), rawStep.mineResource(),
                                bestCost
                            );
                        }
                    }
                }
            }

            PlanStep result = bestSubStep != null ? bestSubStep : classifyRawGatherLeaf(target, needed);
            if (needed <= 1 && visiting.size() == 1) {
                memo.put(target, result);
            }
            return result;
        } finally {
            visiting.remove(target);
        }
    }

    private static boolean isUnpackStorageCycleRule(CraftRule rule) {
        if (rule.ingredients().size() != 1) return false;
        IngredientSlot s = rule.ingredients().get(0);
        // Only treat 3x3 compression unpack rules (1 block -> 9 ingots/gems/nuggets/wheat/coal) as cycle guards!
        // Never block 1 log -> 4 planks or 2 planks -> 4 sticks!
        return s.count() == 1 && rule.outputCount() == 9;
    }

    /**
     * Graph-Theory DAG Cycle Guard:
     * Rejects any CraftRule that requires consuming an item currently on the active recursion stack
     * ({@code visiting}), preventing catastrophic self-shredding loops like:
     * {@code iron_ingot -> (9 iron_nugget -> 1 iron_ingot) -> (1 iron_ingot -> 9 iron_nugget)}!
     */
    static boolean createsVisitingCycle(CraftRule rule, Set<Item> visiting) {
        if (rule == null || visiting == null || visiting.isEmpty()) return false;
        for (IngredientSlot slot : rule.ingredients()) {
            List<Item> acc = slot.acceptedItems();
            if (acc.isEmpty()) continue;
            boolean allInVisiting = true;
            for (Item it : acc) {
                if (!visiting.contains(it)) {
                    allInVisiting = false;
                    break;
                }
            }
            if (allInVisiting) return true;
        }
        return false;
    }

    @Nullable
    private static PlanStep tryDirectNaturalLeaf(Item target, int needed) {
        PlanStep s = classifyRawGatherLeaf(target, needed);
        return s.kind() == StepKind.UNREACHABLE ? null : s;
    }

    private static PlanStep classifyRawGatherLeaf(Item target, int needed) {
        ItemStack probe = new ItemStack(target);
        if (probe.is(ItemTags.LOGS)) {
            return new PlanStep(StepKind.GATHER_WOOD, null, null, target, needed, null, 2.2);
        }
        if (probe.is(ItemTags.STONE_TOOL_MATERIALS) || target == Items.COBBLESTONE || target == Items.COBBLED_DEEPSLATE) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, target, needed, MineResource.COBBLESTONE, 2.6);
        }
        if (probe.is(ItemTags.COALS) && target == Items.COAL) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, target, needed, MineResource.COAL, 3.8);
        }
        if (target == Items.RAW_IRON || (target instanceof BlockItem bi && bi.getBlock().defaultBlockState().is(BlockTags.IRON_ORES))) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, target, needed, MineResource.IRON, 4.6);
        }
        if (probe.is(ItemTags.SAND)) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, target, needed, MineResource.SAND, 3.2);
        }
        if (target == Items.GRAVEL) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, target, needed, MineResource.GRAVEL, 3.0);
        }
        if (probe.is(ItemTags.WOOL)) {
            return new PlanStep(StepKind.SHEAR_SHEEP, null, null, target, needed, null, 3.5);
        }
        if (target == Items.STRING) {
            return new PlanStep(StepKind.GATHER_STRING, null, null, target, needed, null, 5.2);
        }
        if (target == Items.FLINT) {
            return new PlanStep(StepKind.GATHER_FLINT, null, null, target, needed, null, 4.2);
        }
        if (target == Items.FEATHER) {
            return new PlanStep(StepKind.GATHER_FEATHER, null, null, target, needed, null, 4.5);
        }
        if (target == Items.LEATHER) {
            return new PlanStep(StepKind.GATHER_LEATHER, null, null, target, needed, null, 4.8);
        }
        return new PlanStep(StepKind.UNREACHABLE, null, null, target, needed, null, 99.0);
    }

    /**
     * Native Ingredient Equivalence-Class Solver:
     * Preserves Minecraft's tag-based Ingredient equivalence class through reverse-DAG recursion instead
     * of collapsing early onto a hardcoded variant (e.g. OAK_PLANKS / OAK_LOG):
     * 1. Competes L3 withdrawal (priced with logarithmic commute friction) against local variant crafting.
     * 2. Evaluates all variants in the equivalence class that have carried/L3 precursors (1..2 hops) so
     *    carried birch_log/spruce_log/cobbled_deepslate/colored wool win purely by minimum DAG cost.
     * 3. When zero stock exists across the entire equivalence class, emits tag-parameterized raw gathering
     *    carrying {@link PlanStep#targetIngredient()} rather than a hardcoded species/variant!
     */
    private static PlanStep resolveIngredientSlot(
        ServerLevel level, AgentPlayer bot, IngredientSlot slot, int deficit,
        boolean allowL3Belief, Set<Item> visiting, Map<Item, PlanStep> memo, int depth
    ) {
        List<Item> accepted = slot.acceptedItems();
        if (accepted.isEmpty()) {
            return new PlanStep(StepKind.UNREACHABLE, null, null, null, deficit, null, 99.0, slot.ingredient());
        }

        Inventory inv = bot.getInventory();
        HomesteadManager hm = bot.getController().getHomesteadManager();
        PlanStep best = null;
        double bestCost = Double.POSITIVE_INFINITY;

        // 1. Candidate: withdraw best-stocked matching variant from L3 (priced with continuous log commute cost)
        if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
            Item l3Match = findBestAcceptedItemInL3(hm, accepted);
            if (l3Match != null) {
                int l3Avail = hm.getBelievedItemCount(l3Match);
                double l3Cost = 1.5 + estimateL3CommuteCost(bot, hm);
                bestCost = l3Cost;
                best = new PlanStep(
                    StepKind.WITHDRAW_L3_CHEST, null, null, l3Match,
                    Math.min(deficit, l3Avail), null, l3Cost, slot.ingredient()
                );
            }
        }

        // 2. Direct tag-level raw-gather leaf if this equivalence class is itself a gatherable natural tag
        //    (e.g. #logs, #stone_tool_materials, #wool, #sand) and none of its members are purely crafted intermediates.
        PlanStep directTagLeaf = classifyRawGatherLeafForIngredient(slot.ingredient(), accepted, deficit);
        if (directTagLeaf != null) {
            boolean anyPureCraft = false;
            for (Item it : accepted) {
                if (CRAFT_BY_OUTPUT.containsKey(it) && hasPrecursorInStock(inv, hm, allowL3Belief, it, 1)) {
                    anyPureCraft = true;
                    break;
                }
            }
            if (!anyPureCraft && directTagLeaf.estimatedDagCost() < bestCost) {
                bestCost = directTagLeaf.estimatedDagCost();
                best = directTagLeaf;
            }
        }

        // 3. Evaluate all members with local or L3 precursor readiness (up to 2 hops: e.g. birch_log -> birch_planks -> birch_slab)
        boolean evaluatedAnyStocked = false;
        for (Item cand : accepted) {
            if (visiting.contains(cand)) continue;
            if (!hasPrecursorInStock(inv, hm, allowL3Belief, cand, 2)) continue;
            evaluatedAnyStocked = true;
            PlanStep sub = resolveMissingRecursive(level, bot, cand, deficit, allowL3Belief, visiting, memo, depth);
            if (sub.kind() != StepKind.UNREACHABLE && sub.estimatedDagCost() < bestCost) {
                bestCost = sub.estimatedDagCost();
                best = sub;
            }
        }

        // 4. Zero-stock equivalence class fallback: evaluate one representative craftable member (or single item)
        //    so multi-hop tag chains (e.g. #wooden_slabs -> #planks -> #logs) cleanly resolve to a tag-parameterized leaf!
        if (!evaluatedAnyStocked && directTagLeaf == null) {
            Item rep = pickRepresentativeCraftable(accepted, visiting);
            if (rep != null) {
                PlanStep sub = resolveMissingRecursive(level, bot, rep, deficit, allowL3Belief, visiting, memo, depth);
                if (sub.kind() != StepKind.UNREACHABLE && sub.estimatedDagCost() < bestCost) {
                    // Preserve tag-generality on zero-stock raw-gather leaves (never lock onto OAK_LOG!)
                    if (isRawGatherLeaf(sub.kind())) {
                        sub = generalizeRawGatherLeaf(sub);
                    }
                    bestCost = sub.estimatedDagCost();
                    best = sub;
                }
            }
        }

        return best != null
            ? best
            : new PlanStep(StepKind.UNREACHABLE, null, null, null, deficit, null, 99.0, slot.ingredient());
    }

    private static boolean hasPrecursorInStock(
        Inventory inv, HomesteadManager hm, boolean allowL3, Item item, int maxHops
    ) {
        if (countCarried(inv, item) > 0) return true;
        if (allowL3 && hm.hasHomestead() && hm.getBelievedItemCount(item) > 0) return true;
        if (maxHops <= 0) return false;

        for (CraftRule r : CRAFT_BY_OUTPUT.getOrDefault(item, List.of())) {
            if (isUnpackStorageCycleRule(r)) continue;
            boolean hasAnyNonStickPrecursor = false;
            boolean allSlotsHavePrecursor = true;
            for (IngredientSlot s : r.ingredients()) {
                boolean isStickOnly = s.acceptedItems().size() == 1 && s.acceptedItems().get(0) == Items.STICK;
                if (countMatchingIngredient(inv, s.ingredient()) > 0
                    || (allowL3 && hm.hasHomestead() && findAcceptedItemInL3(hm, s.acceptedItems()) != null)) {
                    if (!isStickOnly) hasAnyNonStickPrecursor = true;
                    continue;
                }
                boolean subFound = false;
                if (maxHops > 1) {
                    for (Item acc : s.acceptedItems()) {
                        if (hasPrecursorInStock(inv, hm, allowL3, acc, maxHops - 1)) {
                            subFound = true;
                            if (!isStickOnly) hasAnyNonStickPrecursor = true;
                            break;
                        }
                    }
                }
                if (!subFound) {
                    allSlotsHavePrecursor = false;
                }
            }
            if (allSlotsHavePrecursor || hasAnyNonStickPrecursor) return true;
        }
        for (SmeltRule sr : SMELT_BY_OUTPUT.getOrDefault(item, List.of())) {
            if (countMatchingIngredient(inv, sr.inputIngredient()) > 0) return true;
            if (allowL3 && hm.hasHomestead() && findAcceptedItemInL3(hm, sr.acceptedInputs()) != null) return true;
        }
        return false;
    }

    @Nullable
    private static PlanStep classifyRawGatherLeafForIngredient(Ingredient ing, List<Item> accepted, int needed) {
        if (accepted.isEmpty()) return null;
        boolean allLogs = accepted.stream().allMatch(it -> new ItemStack(it).is(ItemTags.LOGS));
        if (allLogs) {
            return new PlanStep(StepKind.GATHER_WOOD, null, null, null, needed, null, 2.2, ing);
        }
        boolean allStoneMat = accepted.stream().allMatch(it -> new ItemStack(it).is(ItemTags.STONE_TOOL_MATERIALS)
            || it == Items.COBBLESTONE || it == Items.COBBLED_DEEPSLATE);
        if (allStoneMat) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, null, needed, MineResource.COBBLESTONE, 2.6, ing);
        }
        boolean allWool = accepted.stream().allMatch(it -> new ItemStack(it).is(ItemTags.WOOL));
        if (allWool) {
            return new PlanStep(StepKind.SHEAR_SHEEP, null, null, null, needed, null, 3.5, ing);
        }
        boolean allSand = accepted.stream().allMatch(it -> new ItemStack(it).is(ItemTags.SAND));
        if (allSand) {
            return new PlanStep(StepKind.EXPLORE_CAVE_MINE, null, null, null, needed, MineResource.SAND, 3.2, ing);
        }
        if (accepted.size() == 1) {
            PlanStep single = classifyRawGatherLeaf(accepted.get(0), needed);
            if (single.kind() != StepKind.UNREACHABLE) {
                return new PlanStep(single.kind(), null, null, single.targetItem(), single.targetCount(),
                    single.mineResource(), single.estimatedDagCost(), ing);
            }
        }
        return null;
    }

    private static boolean isRawGatherLeaf(StepKind kind) {
        return kind == StepKind.GATHER_WOOD
            || kind == StepKind.EXPLORE_CAVE_MINE
            || kind == StepKind.SHEAR_SHEEP
            || kind == StepKind.GATHER_STRING
            || kind == StepKind.GATHER_FLINT
            || kind == StepKind.GATHER_FEATHER
            || kind == StepKind.GATHER_LEATHER;
    }

    private static PlanStep generalizeRawGatherLeaf(PlanStep step) {
        if (step.kind() == StepKind.GATHER_WOOD && step.targetItem() != null) {
            return new PlanStep(StepKind.GATHER_WOOD, null, null, null, step.targetCount(),
                null, step.estimatedDagCost(), step.targetIngredient());
        }
        return step;
    }

    @Nullable
    private static Item pickRepresentativeCraftable(List<Item> accepted, Set<Item> visiting) {
        for (Item it : accepted) {
            if (!visiting.contains(it) && (CRAFT_BY_OUTPUT.containsKey(it) || SMELT_BY_OUTPUT.containsKey(it))) {
                return it;
            }
        }
        for (Item it : accepted) {
            if (!visiting.contains(it)) return it;
        }
        return null;
    }

    @Nullable
    private static Item findAcceptedItemInL3(HomesteadManager hm, List<Item> accepted) {
        return findBestAcceptedItemInL3(hm, accepted);
    }

    @Nullable
    private static Item findBestAcceptedItemInL3(HomesteadManager hm, List<Item> accepted) {
        Item best = null;
        int bestCount = 0;
        for (Item it : accepted) {
            int c = hm.getBelievedItemCount(it);
            if (c > bestCount) {
                bestCount = c;
                best = it;
            }
        }
        return best;
    }

    @Nullable
    private static Item choosePreferredSmeltInput(List<Item> accepted, Item output) {
        if (output == Items.IRON_INGOT) return Items.RAW_IRON;
        if (output == Items.CHARCOAL) return Items.OAK_LOG;
        if (output == Items.GLASS) return Items.SAND;
        return accepted.isEmpty() ? null : accepted.get(0);
    }

    // =========================================================================
    // Deterministic Craft Execution & Quick Helpers
    // =========================================================================

    /**
     * Continuous Cost-Discounted Tool-First Prerequisite Selector (Zero Magic Distance Cutoff):
     * Evaluates all craftable/withdrawable tool tiers >= minTier on common currency:
     *   NetScore(tier) = tierUtilityBonus(tier) - step.estimatedDagCost()
     * where L3 withdrawals automatically carry Weber-Fechner logarithmic round-trip commute friction
     * from {@link SubjectiveWorldView#estimateOneWayReturnTimeSec}. Near home, iron/diamond tools win;
     * far in the wilderness, local stone/wood tools crafted from carried materials win naturally!
     */
    @Nullable
    public static PlanStep planHighestImmediateTool(
        ServerLevel level, AgentPlayer bot, Item[] tiersHighToLow, double minTier, @Nullable StepKind forbiddenLeaf
    ) {
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        HomesteadManager hm = bot.getController().getHomesteadManager();
        PlanStep bestStep = null;
        double bestNetScore = Double.NEGATIVE_INFINITY;

        for (Item toolItem : tiersHighToLow) {
            double tier = HomesteadManager.toolTierScore(new ItemStack(toolItem));
            if (tier < minTier) continue;
            if (!hasHeadMaterialForTool(inv, hm, toolItem)) continue;
            PlanStep step = planForItem(level, bot, toolItem, 1, true);
            if (step.kind() == StepKind.ALREADY_HAVE) return null;
            if (step.kind() == StepKind.UNREACHABLE) continue;
            if (step.kind() == forbiddenLeaf) continue;
            if (step.kind() == StepKind.CRAFT_2X2
                || step.kind() == StepKind.USE_CRAFTING_TABLE
                || step.kind() == StepKind.WITHDRAW_L3_CHEST
                || step.kind() == StepKind.SMELT_IN_FURNACE) {
                double tierBonus = 1.0 + 1.15 * (tier - 1.0);
                double net = tierBonus - step.estimatedDagCost();
                if (net > bestNetScore) {
                    bestNetScore = net;
                    bestStep = step;
                }
            }
        }
        return bestStep;
    }

    /**
     * Data-driven recipe head-material verification: introspects the indexed RecipeManager rules
     * for {@code toolItem} and verifies non-stick primary ingredients (including direct smeltable precursors
     * and logs->planks equivalents) exist in carried + L3 stock — zero string-prefix matching!
     */
    private static boolean hasHeadMaterialForTool(Inventory inv, HomesteadManager hm, Item toolItem) {
        List<CraftRule> rules = CRAFT_BY_OUTPUT.getOrDefault(toolItem, List.of());
        if (rules.isEmpty()) return false;
        for (CraftRule rule : rules) {
            boolean allHeadSlotsSatisfied = true;
            for (IngredientSlot slot : rule.ingredients()) {
                boolean isStickOnly = slot.acceptedItems().size() == 1 && slot.acceptedItems().get(0) == Items.STICK;
                if (isStickOnly) continue;

                int avail = countMatchingIngredient(inv, slot.ingredient());
                WorldBeliefStore beliefs = hm.getBeliefStore();
                for (Item acc : slot.acceptedItems()) {
                    avail += beliefs.countAvailable(acc) + beliefs.countInOwnedFurnaces(acc);
                    // Account for direct smeltable precursors (e.g., raw_iron / iron_ore -> iron_ingot)
                    for (SmeltRule sr : SMELT_BY_OUTPUT.getOrDefault(acc, List.of())) {
                        avail += countMatchingIngredient(inv, sr.inputIngredient());
                        for (Item rawIn : sr.acceptedInputs()) {
                            avail += beliefs.countAvailable(rawIn) + beliefs.countInOwnedFurnaces(rawIn);
                        }
                    }
                }
                // Account for carried logs convertible 1->4 into planks for wooden tools
                boolean acceptsPlanks = slot.acceptedItems().stream().anyMatch(it -> new ItemStack(it).is(ItemTags.PLANKS));
                if (acceptsPlanks) {
                    avail += countCarriedTag(inv, ItemTags.LOGS) * 4;
                    int sticks = countCarried(inv, Items.STICK);
                    if (avail < slot.count() + (sticks >= 2 ? 0 : 2)) {
                        allHeadSlotsSatisfied = false;
                        break;
                    }
                    continue;
                }
                if (avail < slot.count()) {
                    allHeadSlotsSatisfied = false;
                    break;
                }
            }
            if (allHeadSlotsSatisfied) return true;
        }
        return false;
    }

    public static boolean executeCraftRule(ServerLevel level, AgentPlayer bot, CraftRule rule) {
        Inventory inv = bot.getInventory();
        for (IngredientSlot slot : rule.ingredients()) {
            if (countMatchingIngredient(inv, slot.ingredient()) < slot.count()) {
                return false;
            }
        }
        for (IngredientSlot slot : rule.ingredients()) {
            consumeMatchingIngredient(inv, slot.ingredient(), slot.count());
        }
        ItemStack result = new ItemStack(rule.outputItem(), rule.outputCount());
        if (!AutonomyEngine.canInventoryAccept(inv, result)) {
            HomesteadManager.ensureL2CapacityFor(bot, result);
        }
        if (!inv.add(result)) {
            bot.drop(result, false);
        }
        // Armor upgrades are equipped strictly through LoadoutPrepPlanner's E-key GUI safe window (never 0-tick WORLD!)
        AgentTelemetryProbe.record("AUTONOMY", "CRAFT_ITEM", 250L,
            "out=" + BuiltInRegistries.ITEM.getKey(rule.outputItem()).getPath() + "x" + rule.outputCount()
                + " via=" + (rule.requires3x3Table() ? "3x3" : "2x2"));
        return true;
    }

    public static boolean tryQuickCraftChestOrPlanks(ServerLevel level, AgentPlayer bot) {
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        boolean craftedAny = false;
        // Craft planks up to 36 (not capped at 8!) so homestead wall/roof building always accumulates enough blocks!
        if (countCarriedTag(inv, ItemTags.PLANKS) < 36 && countCarriedTag(inv, ItemTags.LOGS) >= 1) {
            for (int k = 0; k < 4 && countCarriedTag(inv, ItemTags.PLANKS) < 36; k++) {
                boolean stepDone = false;
                for (var entry : CRAFT_BY_OUTPUT.entrySet()) {
                    Item outItem = entry.getKey();
                    if (!outItem.getDefaultInstance().is(ItemTags.PLANKS)) continue;
                    for (CraftRule r : entry.getValue()) {
                        if (!r.requires3x3Table() && executeCraftRule(level, bot, r)) {
                            stepDone = true;
                            craftedAny = true;
                            break;
                        }
                    }
                    if (stepDone) break;
                }
                if (!stepDone) break;
            }
        }
        // Only craft a Chest if we genuinely do NOT own a homestead chest AND do NOT already carry a chest/barrel!
        boolean alreadyHasChest = bot.getController().getHomesteadManager().getOwnedChestPos() != null
            || HomesteadManager.findItemInInventory(inv, s -> s.is(Items.CHEST) || s.is(Items.BARREL)) >= 0;
        if (!alreadyHasChest && countCarriedTag(inv, ItemTags.PLANKS) >= 8 && hasCraftingTableAvailableOrCarried(level, bot)) {
            for (CraftRule r : CRAFT_BY_OUTPUT.getOrDefault(Items.CHEST, List.of())) {
                if (executeCraftRule(level, bot, r)) return true;
            }
        }
        return craftedAny;
    }

    /**
     * Vanilla 2x2 Grindstone/Crafting Grid Durability Merge:
     * Combines two damaged (< 68% remaining) unenchanted rods, bows, crossbows, shears, or tools.
     */
    public static boolean tryRepairDamagedPair2x2(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack a = inv.getItem(i);
            if (!is2x2RepairCandidate(a)) continue;
            for (int j = i + 1; j < 36; j++) {
                ItemStack b = inv.getItem(j);
                if (!is2x2RepairCandidate(b) || a.getItem() != b.getItem()) continue;
                int maxDmg = a.getMaxDamage();
                int remA = maxDmg - a.getDamageValue();
                int remB = maxDmg - b.getDamageValue();
                int mergedRem = Math.min(maxDmg, remA + remB + Math.max(1, maxDmg / 20));
                ItemStack repaired = new ItemStack(a.getItem(), 1);
                repaired.setDamageValue(Math.max(0, maxDmg - mergedRem));
                inv.setItem(i, repaired);
                inv.setItem(j, ItemStack.EMPTY);
                AgentTelemetryProbe.record("AUTONOMY", "REPAIR_2X2_MERGE", 0L,
                    "item=" + BuiltInRegistries.ITEM.getKey(repaired.getItem()).getPath());
                return true;
            }
        }
        return false;
    }

    public static boolean hasRepairableDamagedPair(Inventory inv) {
        Map<Item, Integer> seen = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!is2x2RepairCandidate(s)) continue;
            int c = seen.merge(s.getItem(), 1, Integer::sum);
            if (c >= 2) return true;
        }
        return false;
    }

    private static boolean is2x2RepairCandidate(ItemStack st) {
        if (st.isEmpty() || !st.isDamageableItem() || st.isEnchanted()) return false;
        Item it = st.getItem();
        boolean supported = it instanceof FishingRodItem || it instanceof BowItem
            || it instanceof CrossbowItem || it instanceof ShearsItem
            || it instanceof SwordItem || st.has(DataComponents.TOOL);
        if (!supported) return false;
        int max = st.getMaxDamage();
        return max > 0 && st.getDamageValue() > max * 0.32;
    }

    /**
     * Automatically equips newly forged or looted higher-tier armor pieces onto HEAD/CHEST/LEGS/FEET.
     */
    public static void autoEquipArmorUpgrades(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack cand = inv.getItem(i);
            if (cand.isEmpty()) continue;
            Equippable eq = cand.get(DataComponents.EQUIPPABLE);
            if (eq == null) continue;
            EquipmentSlot slot = eq.slot();
            if (slot != EquipmentSlot.HEAD && slot != EquipmentSlot.CHEST
                && slot != EquipmentSlot.LEGS && slot != EquipmentSlot.FEET) {
                continue;
            }
            ItemStack current = bot.getItemBySlot(slot);
            if (armorTierScore(cand) > armorTierScore(current)) {
                ItemStack prev = current.copy();
                bot.setItemSlot(slot, cand.copyWithCount(1));
                cand.shrink(1);
                if (!prev.isEmpty()) {
                    if (!inv.add(prev)) bot.drop(prev, false);
                }
                AgentTelemetryProbe.record("AUTONOMY", "EQUIP_ARMOR", 0L,
                    "slot=" + slot.getName() + " item=" + BuiltInRegistries.ITEM.getKey(bot.getItemBySlot(slot).getItem()).getPath());
            }
        }
    }

    /**
     * Data-driven armor tier estimator in [0..6] derived from DataComponents.ATTRIBUTE_MODIFIERS
     * (ARMOR + ARMOR_TOUGHNESS + KNOCKBACK_RESISTANCE) and maxDamage — zero item-ID string prefixes!
     */
    public static int armorTierScore(ItemStack stack) {
        if (stack.isEmpty()) return 0;
        Equippable eq = stack.get(DataComponents.EQUIPPABLE);
        if (eq == null) return 0;
        EquipmentSlot slot = eq.slot();
        if (slot != EquipmentSlot.HEAD && slot != EquipmentSlot.CHEST
            && slot != EquipmentSlot.LEGS && slot != EquipmentSlot.FEET) {
            return 0;
        }
        ItemAttributeModifiers mods = stack.get(DataComponents.ATTRIBUTE_MODIFIERS);
        double armor = 0.0, toughness = 0.0, kbRes = 0.0;
        if (mods != null) {
            for (var entry : mods.modifiers()) {
                if (entry.attribute().equals(Attributes.ARMOR)) armor += entry.modifier().amount();
                else if (entry.attribute().equals(Attributes.ARMOR_TOUGHNESS)) toughness += entry.modifier().amount();
                else if (entry.attribute().equals(Attributes.KNOCKBACK_RESISTANCE)) kbRes += entry.modifier().amount();
            }
        }
        int maxDmg = stack.getMaxDamage();
        if (kbRes > 0.0 || toughness >= 2.5 || maxDmg >= 400 && toughness > 0.0) return 6; // Netherite-class
        if (toughness >= 1.5 || maxDmg >= 350) return 5;                                 // Diamond-class
        // Normalize slot-specific defense (chestplate=8, legs=6, head/feet=3) into effective protection ratio
        double slotMaxIron = switch (slot) {
            case CHEST -> 6.0;
            case LEGS -> 5.0;
            default -> 2.0;
        };
        if (armor >= slotMaxIron && maxDmg >= 160) return 4; // Iron / Turtle-class
        if (armor >= slotMaxIron - 1.0 && maxDmg >= 140) return 3; // Chainmail-class
        if (armor >= 1.0 && maxDmg >= 70) return 2;          // Gold-class
        return armor > 0.0 ? 1 : 0;                          // Leather-class
    }

    public static boolean hasCraftingTableAvailableOrCarried(ServerLevel level, AgentPlayer bot) {
        if (countCarried(bot.getInventory(), Items.CRAFTING_TABLE) > 0) return true;
        HomesteadManager hm = bot.getController().getHomesteadManager();
        if (shouldPreferHomeWorkstation(bot, hm, false)) {
            return true;
        }
        return hm.getBeliefStore().findUsableWorkstation(
            level, bot, WorldBeliefStore.WorkstationKind.CRAFTING_TABLE, 14, null
        ) != null;
    }

    public static boolean hasFurnaceAvailableOrCarried(ServerLevel level, AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        if (countCarried(inv, Items.FURNACE) > 0 || countCarried(inv, Items.BLAST_FURNACE) > 0) return true;
        HomesteadManager hm = bot.getController().getHomesteadManager();
        if (shouldPreferHomeWorkstation(bot, hm, true)) {
            return true;
        }
        return hm.getBeliefStore().findUsableWorkstation(
            level, bot, WorldBeliefStore.WorkstationKind.FURNACE_ANY, 14, null
        ) != null;
    }

    /** Vanilla furnace-equivalent cook ticks per item (ratio burnDuration/200 is invariant across Furnace/Blast/Smoker!). */
    public static final int FURNACE_COOK_TICKS_PER_ITEM = 200;

    public record FurnaceFuelAssessment(
        int requiredBurnTicks,
        int loadedBurnTicksAfter,
        int remainingDeficitTicks,
        int totalInsertedCount,
        boolean slot1AtStackCap,
        boolean genuineFuelShortage
    ) {}

    /** Single canonical furnace fuel predicate shared by both TechTreePlanner and AutonomyEngine (zero mismatch!). */
    public static boolean isUsableFurnaceFuel(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        // MC 1.21.4: Crimson/Warped Nether planks/stems are in #minecraft:planks yet have burnDuration == 0!
        if (id.startsWith("crimson_") || id.startsWith("warped_")) return false;
        if (st.is(Items.COAL) || st.is(Items.CHARCOAL) || st.is(Items.COAL_BLOCK)
            || st.is(Items.BLAZE_ROD) || st.is(Items.STICK)) return true;
        if (st.is(ItemTags.PLANKS) || st.is(ItemTags.LOGS_THAT_BURN)) return true;
        return id.endsWith("_planks") || id.endsWith("_log") || id.endsWith("_wood");
    }

    public static boolean isBurnableLogItem(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("crimson_") || id.startsWith("warped_")) return false;
        if (st.is(ItemTags.LOGS_THAT_BURN)) return true;
        return id.endsWith("_log") || id.endsWith("_wood");
    }

    public static boolean isBurnablePlanksItem(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("crimson_") || id.startsWith("warped_")) return false;
        if (st.is(ItemTags.PLANKS)) return true;
        return id.endsWith("_planks");
    }

    /** Exact vanilla burn duration in ticks via MC 1.21.4 FuelValues (with deterministic headless fallback). */
    public static int burnDurationTicks(@Nullable ServerLevel level, ItemStack st) {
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

    /** Energy-density preference tier when slot 1 is empty: Coal/Charcoal > BlazeRod/CoalBlock > Planks > Logs > Sticks. */
    public static int fuelPriorityTier(ItemStack st) {
        if (st == null || st.isEmpty()) return -1;
        if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) return 4;
        if (st.is(Items.COAL_BLOCK) || st.is(Items.BLAZE_ROD)) return 4;
        if (isBurnablePlanksItem(st)) return 3;
        if (isBurnableLogItem(st)) return 2;
        if (st.is(Items.STICK)) return 1;
        return 0;
    }

    /**
     * Sums effective burn ticks across inventory slots, consulting the pre-baked Fuel-Amplification DAG
     * (so any 2x2-amplifiable fuel like logs/bamboo_blocks is valued at its exact DAG-derived yield!).
     */
    public static int estimateEffectiveCarriedFuelBurnTicks(List<ItemStack> slots, ToIntFunction<ItemStack> burnDurationFn) {
        int total = 0;
        for (ItemStack st : slots) {
            if (st == null || st.isEmpty()) continue;
            FuelUpgradeRule upg = PREBAKED_FUEL_UPGRADE.get(st.getItem());
            if (upg != null && st.getCount() >= upg.inputCount()) {
                total += st.getCount() * upg.effectiveBurnPerInput();
            } else if (isUsableFurnaceFuel(st)) {
                total += st.getCount() * Math.max(0, burnDurationFn.applyAsInt(st));
            }
        }
        return total;
    }

    public static int estimateEffectiveCarriedFuelBurnTicks(Inventory inv, ToIntFunction<ItemStack> burnDurationFn) {
        List<ItemStack> slots = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) slots.add(inv.getItem(i));
        return estimateEffectiveCarriedFuelBurnTicks(slots, burnDurationFn);
    }

    /**
     * Executes pre-baked Fuel-Amplification DAG upgrades (O(1) lookup, zero hardcoded log/plank rules!)
     * until {@code neededBurnTicks} is satisfied or no compatible upgradable fuel remains in inventory.
     */
    public static boolean tryApplyPrebakedFuelUpgrades(
        ServerLevel level, AgentPlayer bot, ItemStack slot1Cur, int neededBurnTicks
    ) {
        if (neededBurnTicks <= 0) return false;
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        int remaining = neededBurnTicks;
        boolean craftedAny = false;

        for (int guard = 0; guard < 16 && remaining > 0; guard++) {
            FuelUpgradeRule bestUpg = null;
            for (int i = 0; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty()) continue;
                FuelUpgradeRule upg = PREBAKED_FUEL_UPGRADE.get(st.getItem());
                if (upg == null || st.getCount() < upg.inputCount()) continue;
                if (!slot1Cur.isEmpty() && !slot1Cur.is(upg.rule().outputItem())) continue;
                if (bestUpg == null || upg.netBurnGainPerInput() > bestUpg.netBurnGainPerInput()) {
                    bestUpg = upg;
                }
            }
            if (bestUpg == null) break;
            if (!executeCraftRule(level, bot, bestUpg.rule())) break;
            craftedAny = true;
            remaining -= bestUpg.inputCount() * bestUpg.effectiveBurnPerInput();
        }
        return craftedAny;
    }

    /**
     * Unified Furnace Fuel Preparation & Thermodynamic Loader (shared by both AutonomyEngine and FoodProvisioner!):
     * 1. Evaluates dual shadow prices ({@link ResourceShadowPricing}) to pick the minimum-opportunity-cost fuel
     *    (burns Planks when Wood is saturated & Coal scarce; burns Coal when Wood is scarce & Lighting saturated!);
     * 2. Consults the pre-baked Fuel-Amplification DAG to upgrade raw fuels (e.g. logs -> 4x planks) whenever
     *    upgraded planks are cheaper per burn tick than alternative fuels or direct fuel is insufficient;
     * 3. Refuses to burn DAG-upgradable raw inputs directly unless inventory is completely full and crafting failed.
     */
    public static FurnaceFuelAssessment prepareAndLoadFurnaceFuel(
        ServerLevel level,
        AgentPlayer bot,
        int inputCount,
        ItemStack[] slot1Ref,
        int estimatedLitRemainingTicks
    ) {
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        HomesteadManager hm = bot.getController().getHomesteadManager();
        ResourceShadowPricing.Context priceCtx = ResourceShadowPricing.buildContextForBot(bot, hm, Math.max(0, inputCount));
        ResourceShadowPricing.PriceVector prices = ResourceShadowPricing.evaluate(bot, hm, priceCtx);

        ItemStack slot1Cur = (slot1Ref != null && slot1Ref.length > 0 && slot1Ref[0] != null) ? slot1Ref[0] : ItemStack.EMPTY;
        int reqTicks = Math.max(0, inputCount) * FURNACE_COOK_TICKS_PER_ITEM;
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
                FuelUpgradeRule upg = PREBAKED_FUEL_UPGRADE.get(s.getItem());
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
                boolean upgraded = tryApplyPrebakedFuelUpgrades(level, bot, slot1Cur, craftBudget);
                if (!upgraded && directReadyFuelTicks < preDeficit) {
                    allowUpgradableRawFallback = true;
                }
            }
        }

        List<ItemStack> invView = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) invView.add(inv.getItem(i));
        Predicate<ItemStack> isUpgradableRaw = allowUpgradableRawFallback
            ? (st -> false)
            : (st -> st != null && !st.isEmpty() && PREBAKED_FUEL_UPGRADE.containsKey(st.getItem()));
        return topUpFurnaceFuelThermodynamic(
            inputCount, slot1Ref, estimatedLitRemainingTicks, invView,
            st -> burnDurationTicks(level, st), isUpgradableRaw,
            st -> prices.burnOpportunityCostPerTick(st, burnDurationTicks(level, st))
        );
    }

    /**
     * Exact Thermodynamic Furnace Fuel Loader:
     * 1. Tops up slot 1 (even while lit or partially filled!) to cover {@code inputCount * 200} burn ticks in one go
     *    without over-loading excess fuel;
     * 2. Distinguishes physical stack-cap saturation ({@code slot1AtStackCap = true}, e.g. 64 sticks smelting 64 ore)
     *    from genuine fuel shortage ({@code genuineFuelShortage = true} -> collapses cleanly into wood/fuel gathering!).
     */
    public static FurnaceFuelAssessment topUpFurnaceFuelThermodynamic(
        int inputCount,
        ItemStack[] slot1Ref,
        int estimatedLitRemainingTicks,
        List<ItemStack> invSlots,
        ToIntFunction<ItemStack> burnDurationFn
    ) {
        return topUpFurnaceFuelThermodynamic(inputCount, slot1Ref, estimatedLitRemainingTicks, invSlots, burnDurationFn, st -> false, null);
    }

    public static FurnaceFuelAssessment topUpFurnaceFuelThermodynamic(
        int inputCount,
        ItemStack[] slot1Ref,
        int estimatedLitRemainingTicks,
        List<ItemStack> invSlots,
        ToIntFunction<ItemStack> burnDurationFn,
        Predicate<ItemStack> deferUpgradableRawFuel
    ) {
        return topUpFurnaceFuelThermodynamic(inputCount, slot1Ref, estimatedLitRemainingTicks, invSlots, burnDurationFn, deferUpgradableRawFuel, null);
    }

    public static FurnaceFuelAssessment topUpFurnaceFuelThermodynamic(
        int inputCount,
        ItemStack[] slot1Ref,
        int estimatedLitRemainingTicks,
        List<ItemStack> invSlots,
        ToIntFunction<ItemStack> burnDurationFn,
        Predicate<ItemStack> deferUpgradableRawFuel,
        @Nullable ToDoubleFunction<ItemStack> burnOpportunityCostFn
    ) {
        int requiredBurnTicks = Math.max(0, inputCount) * FURNACE_COOK_TICKS_PER_ITEM;
        ItemStack slot1 = (slot1Ref != null && slot1Ref.length > 0 && slot1Ref[0] != null) ? slot1Ref[0] : ItemStack.EMPTY;
        int slot1UnitBurn = (!slot1.isEmpty() && isUsableFurnaceFuel(slot1))
            ? Math.max(0, burnDurationFn.applyAsInt(slot1))
            : 0;
        int loadedTicks = Math.max(0, estimatedLitRemainingTicks) + (slot1.isEmpty() ? 0 : slot1.getCount() * slot1UnitBurn);
        int totalInserted = 0;

        while (loadedTicks < requiredBurnTicks) {
            int deficit = requiredBurnTicks - loadedTicks;
            if (!slot1.isEmpty()) {
                if (deferUpgradableRawFuel != null && deferUpgradableRawFuel.test(slot1)) {
                    // Never stack more DAG-upgradable raw inputs on top of a leftover raw fuel; let it finish burning!
                    break;
                }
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
        int remainingInvBurn = estimateEffectiveCarriedFuelBurnTicks(invSlots, burnDurationFn);
        boolean genuineShortage = (remDeficit > 0) && !slot1AtCap && (remainingInvBurn < remDeficit);
        return new FurnaceFuelAssessment(requiredBurnTicks, loadedTicks, remDeficit, totalInserted, slot1AtCap, genuineShortage);
    }

    @Nullable
    private static Item findUsableFuelInL3(HomesteadManager hm) {
        if (hm == null) return null;
        if (hm.selectOwnedStorageContaining(Items.COAL) != null) return Items.COAL;
        if (hm.selectOwnedStorageContaining(Items.CHARCOAL) != null) return Items.CHARCOAL;
        Map<String, Integer> stock = hm.getBelievedStockSnapshot();
        for (Map.Entry<String, Integer> e : stock.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) continue;
            String k = e.getKey();
            if (k.startsWith("crimson_") || k.startsWith("warped_")) continue;
            if (k.endsWith("_planks") || k.endsWith("_log")) {
                var loc = net.minecraft.resources.ResourceLocation.tryParse(k.contains(":") ? k : "minecraft:" + k);
                if (loc != null && BuiltInRegistries.ITEM.containsKey(loc)) {
                    Item it = BuiltInRegistries.ITEM.getValue(loc);
                    if (hm.selectOwnedStorageContaining(it) != null) return it;
                }
            }
        }
        return null;
    }

    public static boolean hasAnySmeltFuel(Inventory inv) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!isUsableFurnaceFuel(st)) continue;
            if (st.is(Items.COAL) || st.is(Items.CHARCOAL)) return true;
            if (st.is(ItemTags.PLANKS) && countCarriedTag(inv, ItemTags.PLANKS) >= 2) return true;
            if (st.is(ItemTags.LOGS_THAT_BURN) && countCarriedTag(inv, ItemTags.LOGS_THAT_BURN) >= 1) return true;
            if (st.is(Items.STICK) && countCarried(inv, Items.STICK) >= 4) return true;
        }
        return false;
    }

    @Nullable
    public static net.minecraft.core.BlockPos findNearbyBlock(
        ServerLevel level, net.minecraft.core.BlockPos origin, int r,
        java.util.function.Predicate<net.minecraft.world.level.block.state.BlockState> pred
    ) {
        net.minecraft.core.BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx += 1) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dz = -r; dz <= r; dz += 1) {
                    net.minecraft.core.BlockPos p = origin.offset(dx, dy, dz);
                    if (pred.test(level.getBlockState(p))) {
                        double d = p.distSqr(origin);
                        if (d < bestD) {
                            bestD = d;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    public static int countCarried(Inventory inv, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(item)) total += st.getCount();
        }
        if (inv.offhand.get(0).is(item)) total += inv.offhand.get(0).getCount();
        return total;
    }

    /** Counts matching items currently equipped in armor slots (HEAD/CHEST/LEGS/FEET) so crafted armor isn't double-crafted. */
    public static int countEquippedArmor(Inventory inv, Item item) {
        int total = 0;
        for (ItemStack st : inv.armor) {
            if (!st.isEmpty() && st.is(item)) total += st.getCount();
        }
        return total;
    }

    public static int countCarriedTag(Inventory inv, TagKey<Item> tag) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(tag)) total += st.getCount();
        }
        if (inv.offhand.get(0).is(tag)) total += inv.offhand.get(0).getCount();
        return total;
    }

    /**
     * Value-Conservation Invariant for Smelting Edges:
     * Rejects destructive equipment-salvage smelting recipes (e.g. tools/weapons/armor/horse armor -> 1 nugget)
     * from ever entering the reverse-DAG planner as material production edges.
     */
    public static boolean isDestructiveGearSalvageSmelt(List<Item> acceptedInputs, Item outputItem) {
        if (acceptedInputs == null || acceptedInputs.isEmpty()) return false;
        boolean allGear = true;
        for (Item it : acceptedInputs) {
            ItemStack probe = new ItemStack(it);
            boolean isGear = probe.isDamageableItem()
                || it == Items.IRON_HORSE_ARMOR
                || it == Items.GOLDEN_HORSE_ARMOR;
            if (!isGear) {
                allGear = false;
                break;
            }
        }
        return allGear;
    }

    /**
     * Equipment Safety Guard for Crafting & Smelting Consumption:
     * Protects enchanted items, active essential role slots, and healthy damageable tools/weapons/armor
     * from ever being consumed as raw ingredients or fed into a furnace input slot!
     */
    public static boolean isSafeConsumableIngredient(
        ItemStack st, int slot, @Nullable Set<Integer> essentialSlots
    ) {
        if (st == null || st.isEmpty()) return false;
        if (st.isEnchanted()) return false;
        if (st.isDamageableItem()) {
            if (essentialSlots != null && essentialSlots.contains(slot)) return false;
            int max = Math.max(1, st.getMaxDamage());
            int rem = Math.max(0, max - st.getDamageValue());
            // Never consume healthy tools/armor/weapons (>10% durability remaining) as raw ingredients
            if ((double) rem / max > 0.10) return false;
        }
        return true;
    }

    public static int countMatchingIngredient(Inventory inv, Ingredient ing) {
        Set<Integer> essential = (inv.player instanceof AgentPlayer bot)
            ? HomesteadManager.computeEssentialCarrySlots(bot)
            : null;
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && ing.test(st) && isSafeConsumableIngredient(st, i, essential)) {
                total += st.getCount();
            }
        }
        return total;
    }

    private static void consumeMatchingIngredient(Inventory inv, Ingredient ing, int needed) {
        Set<Integer> essential = (inv.player instanceof AgentPlayer bot)
            ? HomesteadManager.computeEssentialCarrySlots(bot)
            : null;
        int rem = needed;
        for (int i = 0; i < 36 && rem > 0; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && ing.test(st) && isSafeConsumableIngredient(st, i, essential)) {
                int take = Math.min(rem, st.getCount());
                st.shrink(take);
                rem -= take;
            }
        }
    }
}
