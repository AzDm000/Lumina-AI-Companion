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
        double estimatedDagCost
    ) {}

    private static volatile boolean indexed = false;
    private static final Map<Item, List<CraftRule>> CRAFT_BY_OUTPUT = new HashMap<>();
    private static final Map<Item, List<SmeltRule>> SMELT_BY_OUTPUT = new HashMap<>();

    private TechTreePlanner() {}

    public static synchronized void ensureIndexed(ServerLevel level) {
        if (indexed) return;
        CRAFT_BY_OUTPUT.clear();
        SMELT_BY_OUTPUT.clear();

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
                            SmeltRule rule = new SmeltRule(recId, out.getItem(), Math.max(1, out.getCount()), in, accepted);
                            SMELT_BY_OUTPUT.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(rule);
                            smeltCount++;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        indexed = true;
        LOGGER.info("[LuminaAgent] TechTreePlanner indexed {} crafting & {} smelting rules from 1.21.4 RecipeManager.", craftCount, smeltCount);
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
        int carried = countCarried(inv, target);
        if (carried >= desiredTotal) {
            return new PlanStep(StepKind.ALREADY_HAVE, null, null, target, 0, null, 0.0);
        }

        int missing = desiredTotal - carried;
        HomesteadManager hm = bot.getController().getHomesteadManager();
        if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
            int inL3 = hm.getBelievedItemCount(target);
            if (inL3 > 0) {
                return new PlanStep(StepKind.WITHDRAW_L3_CHEST, null, null, target, Math.min(missing, inL3), null, 1.4);
            }
        }

        Set<Item> visiting = new HashSet<>();
        return resolveMissingRecursive(level, bot, target, missing, allowL3Belief, visiting, 0);
    }

    private static PlanStep resolveMissingRecursive(
        ServerLevel level, AgentPlayer bot, Item target, int needed,
        boolean allowL3Belief, Set<Item> visiting, int depth
    ) {
        if (depth > 5 || !visiting.add(target)) {
            return classifyRawGatherLeaf(target, needed);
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
                    // Check L3 believed chest stock for any accepted item in this Ingredient!
                    HomesteadManager hm = bot.getController().getHomesteadManager();
                    if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
                        Item l3Match = findAcceptedItemInL3(hm, slot.acceptedItems());
                        if (l3Match != null) {
                            int l3Avail = hm.getBelievedItemCount(l3Match);
                            if (firstMissingDep == null) {
                                firstMissingDep = new PlanStep(
                                    StepKind.WITHDRAW_L3_CHEST, null, null, l3Match, Math.min(deficit, l3Avail), null, 1.5
                                );
                            }
                            totalRuleCost += 1.5;
                            continue;
                        }
                    }

                    // Pick canonical sub-ingredient to craft or gather
                    Item subTarget = choosePreferredSubIngredient(slot.acceptedItems());
                    if (subTarget == null || visiting.contains(subTarget)) {
                        feasible = false;
                        break;
                    }
                    PlanStep sub = resolveMissingRecursive(level, bot, subTarget, deficit, allowL3Belief, visiting, depth + 1);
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
                            PlanStep tableStep = resolveMissingRecursive(level, bot, Items.CRAFTING_TABLE, 1, allowL3Belief, visiting, depth + 1);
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
                        totalRuleCost
                    );
                }
            }

            // 3. Evaluate Smelting Rules (e.g. raw_iron -> iron_ingot, log -> charcoal, sand -> glass)
            List<SmeltRule> smeltRules = SMELT_BY_OUTPUT.getOrDefault(target, List.of());
            for (SmeltRule sRule : smeltRules) {
                int haveInput = countMatchingIngredient(inv, sRule.inputIngredient());
                double smeltCost = 2.0;

                // Ensure furnace exists nearby, at homestead, or in inventory; otherwise sub-plan Items.FURNACE!
                if (!hasFurnaceAvailableOrCarried(level, bot)) {
                    if (!visiting.contains(Items.FURNACE)) {
                        PlanStep fStep = resolveMissingRecursive(level, bot, Items.FURNACE, 1, allowL3Belief, visiting, depth + 1);
                        if (fStep.kind() != StepKind.UNREACHABLE && smeltCost + fStep.estimatedDagCost() < bestCost) {
                            bestCost = smeltCost + fStep.estimatedDagCost();
                            bestSubStep = fStep;
                        }
                    }
                    continue;
                }

                if (haveInput > 0) {
                    // Ensure fuel exists (coal/charcoal/excess planks/logs)
                    if (!hasAnySmeltFuel(inv)) {
                        PlanStep fuelStep = new PlanStep(StepKind.GATHER_WOOD, null, null, Items.OAK_LOG, 2, null, smeltCost + 2.0);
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
                    // Check L3 chest for raw input (e.g. raw_iron)
                    HomesteadManager hm = bot.getController().getHomesteadManager();
                    if (allowL3Belief && hm.hasHomestead() && hm.getOwnedChestPos() != null) {
                        Item l3Raw = findAcceptedItemInL3(hm, sRule.acceptedInputs());
                        if (l3Raw != null) {
                            double c = smeltCost + 1.5;
                            if (c < bestCost) {
                                bestCost = c;
                                bestSubStep = new PlanStep(StepKind.WITHDRAW_L3_CHEST, null, null, l3Raw, needed, null, c);
                            }
                            continue;
                        }
                    }
                    Item rawTarget = choosePreferredSmeltInput(sRule.acceptedInputs(), target);
                    if (rawTarget != null && !visiting.contains(rawTarget)) {
                        PlanStep rawStep = resolveMissingRecursive(level, bot, rawTarget, needed, allowL3Belief, visiting, depth + 1);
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

            if (bestSubStep != null) return bestSubStep;
            return classifyRawGatherLeaf(target, needed);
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

    @Nullable
    private static Item findAcceptedItemInL3(HomesteadManager hm, List<Item> accepted) {
        for (Item it : accepted) {
            if (hm.getBelievedItemCount(it) > 0) return it;
        }
        return null;
    }

    @Nullable
    private static Item choosePreferredSubIngredient(List<Item> accepted) {
        if (accepted.isEmpty()) return null;
        for (Item it : accepted) {
            if (it == Items.COBBLESTONE || it == Items.OAK_PLANKS || it == Items.OAK_LOG
                || it == Items.IRON_INGOT || it == Items.COAL || it == Items.WHITE_WOOL || it == Items.STICK) {
                return it;
            }
        }
        return accepted.get(0);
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
     * Tool-First Prerequisite Selector (Highest Craftable Tier First):
     * Evaluates candidate tool tiers from highest -> lowest (e.g. Diamond -> Iron -> Stone -> Wood),
     * verifies the tier's head material is actually present in carried + L3 stock (preventing wasted
     * stick crafts for an unattainable tier), and returns the FIRST tier whose next DAG step is
     * immediately actionable without recursing back into a forbidden raw gather loop.
     */
    @Nullable
    public static PlanStep planHighestImmediateTool(
        ServerLevel level, AgentPlayer bot, Item[] tiersHighToLow, double minTier, @Nullable StepKind forbiddenLeaf
    ) {
        ensureIndexed(level);
        Inventory inv = bot.getInventory();
        HomesteadManager hm = bot.getController().getHomesteadManager();
        for (Item toolItem : tiersHighToLow) {
            if (HomesteadManager.toolTierScore(new ItemStack(toolItem)) < minTier) continue;
            if (!hasHeadMaterialForTool(inv, hm, toolItem)) continue;
            PlanStep step = planForItem(level, bot, toolItem, 1, true);
            if (step.kind() == StepKind.ALREADY_HAVE) return null;
            if (step.kind() == StepKind.UNREACHABLE) continue;
            if (step.kind() == forbiddenLeaf) continue;
            if (step.kind() == StepKind.CRAFT_2X2
                || step.kind() == StepKind.USE_CRAFTING_TABLE
                || step.kind() == StepKind.WITHDRAW_L3_CHEST
                || step.kind() == StepKind.SMELT_IN_FURNACE) {
                return step;
            }
        }
        return null;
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
                for (Item acc : slot.acceptedItems()) {
                    avail += hm.getBelievedItemCount(acc);
                    // Account for direct smeltable precursors (e.g., raw_iron / iron_ore -> iron_ingot)
                    for (SmeltRule sr : SMELT_BY_OUTPUT.getOrDefault(acc, List.of())) {
                        avail += countMatchingIngredient(inv, sr.inputIngredient());
                        for (Item rawIn : sr.acceptedInputs()) {
                            avail += hm.getBelievedItemCount(rawIn);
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
        autoEquipArmorUpgrades(bot);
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
        net.minecraft.core.BlockPos ownedTable = bot.getController().getHomesteadManager().getOwnedCraftingTablePos();
        if (ownedTable != null
            && bot.blockPosition().distSqr(ownedTable) <= 48.0 * 48.0) {
            return true;
        }
        return findNearbyBlock(level, bot.blockPosition(), 14, st -> st.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE)) != null;
    }

    public static boolean hasFurnaceAvailableOrCarried(ServerLevel level, AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        if (countCarried(inv, Items.FURNACE) > 0 || countCarried(inv, Items.BLAST_FURNACE) > 0) return true;
        net.minecraft.core.BlockPos ownedFurnace = bot.getController().getHomesteadManager().getOwnedFurnacePos();
        if (ownedFurnace != null
            && bot.blockPosition().distSqr(ownedFurnace) <= 48.0 * 48.0) {
            return true;
        }
        return findNearbyBlock(level, bot.blockPosition(), 14,
            st -> st.getBlock() instanceof net.minecraft.world.level.block.AbstractFurnaceBlock) != null;
    }

    public static boolean hasAnySmeltFuel(Inventory inv) {
        return countCarried(inv, Items.COAL) > 0
            || countCarried(inv, Items.CHARCOAL) > 0
            || countCarriedTag(inv, ItemTags.PLANKS) >= 3
            || countCarriedTag(inv, ItemTags.LOGS_THAT_BURN) >= 2;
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

    public static int countCarriedTag(Inventory inv, TagKey<Item> tag) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(tag)) total += st.getCount();
        }
        if (inv.offhand.get(0).is(tag)) total += inv.offhand.get(0).getCount();
        return total;
    }

    public static int countMatchingIngredient(Inventory inv, Ingredient ing) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && ing.test(st)) total += st.getCount();
        }
        return total;
    }

    private static void consumeMatchingIngredient(Inventory inv, Ingredient ing, int needed) {
        int rem = needed;
        for (int i = 0; i < 36 && rem > 0; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && ing.test(st)) {
                int take = Math.min(rem, st.getCount());
                st.shrink(take);
                rem -= take;
            }
        }
    }
}
