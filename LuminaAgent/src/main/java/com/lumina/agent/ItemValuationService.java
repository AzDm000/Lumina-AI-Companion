package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Single Source of Truth for Minecraft 1.21.4 DataComponent-driven Item Valuation, Tool/Armor Tier Scoring,
 * Safe Food Classification, L2 Essential Carry Protection, L2 Eviction Retention, and L3 Deposit Utility.
 *
 * <p>Eliminates 4-way divergent copies previously scattered across {@link HomesteadManager},
 * {@link ExpeditionEconomics}, {@link MarginalOpportunityEvaluator}, and {@link WeaponArsenal}.</p>
 */
public final class ItemValuationService {

    private ItemValuationService() {}

    public static int countEmptyMainSlots(Inventory inv) {
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) empty++;
        }
        return empty;
    }

    public static double itemRarityValue(Item item) {
        if (item == null || item == Items.AIR) return 0.0;
        return itemRarityValue(new ItemStack(item));
    }

    /**
     * Data-driven item rarity/value estimator using Minecraft 1.21.4 DataComponents
     * (RARITY, ENCHANTMENTS, TOOL, EQUIPPABLE, ATTRIBUTE_MODIFIERS, FOOD, maxDamage) — zero string-prefix hacks!
     */
    public static double itemRarityValue(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return 0.0;
        double val = 0.15;

        // 1. Official Rarity component (EPIC/RARE/UNCOMMON) + Enchantment glow
        Rarity rarity = stack.getRarity();
        if (rarity == Rarity.EPIC) val = Math.max(val, 22.0);
        else if (rarity == Rarity.RARE) val = Math.max(val, 14.0);
        else if (rarity == Rarity.UNCOMMON) val = Math.max(val, 8.5);
        if (stack.isEnchanted()) val += 4.5;

        // 2. Equipable armor & weapons/tools derived directly from physical attributes & durability
        int armorTier = TechTreePlanner.armorTierScore(stack);
        if (armorTier >= 6) val = Math.max(val, 22.0);
        else if (armorTier >= 5) val = Math.max(val, 16.0);
        else if (armorTier >= 4) val = Math.max(val, 6.5);
        else if (armorTier >= 2) val = Math.max(val, 3.0);

        if (stack.has(DataComponents.TOOL) || stack.getItem() instanceof SwordItem || stack.getItem() instanceof TridentItem) {
            double tt = toolTierScore(stack);
            if (tt >= 5.0) val = Math.max(val, 22.0);
            else if (tt >= 4.0) val = Math.max(val, 16.0);
            else if (tt >= 3.0) val = Math.max(val, 6.5);
            else if (tt >= 2.0) val = Math.max(val, 1.8);
        }

        // 3. Key survival, storage & compact mineral resources via ItemTags / DataComponents
        if (stack.is(Items.NETHERITE_BLOCK)) val = Math.max(val, 60.0);
        else if (stack.is(Items.DIAMOND_BLOCK)) val = Math.max(val, 45.0);
        else if (stack.is(Items.EMERALD_BLOCK)) val = Math.max(val, 32.0);
        else if (stack.is(Items.IRON_BLOCK) || stack.is(Items.GOLD_BLOCK) || stack.is(Items.SHULKER_BOX)
            || BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_shulker_box")) val = Math.max(val, 18.0);
        else if (stack.is(Items.NETHERITE_INGOT) || stack.is(Items.NETHERITE_SCRAP) || stack.is(Items.ANCIENT_DEBRIS)) val = Math.max(val, 22.0);
        else if (stack.is(Items.DIAMOND)) val = Math.max(val, 12.0);
        else if (stack.is(Items.TOTEM_OF_UNDYING) || stack.is(Items.GOLDEN_APPLE)) val = Math.max(val, 9.0);
        else if (stack.is(Items.EMERALD) || stack.is(Items.ENDER_PEARL) || stack.is(Items.BLAZE_ROD)
            || stack.is(Items.GHAST_TEAR) || stack.is(Items.OBSIDIAN)) val = Math.max(val, 5.0);
        else if (stack.is(Items.IRON_INGOT)) val = Math.max(val, 2.6);
        else if (stack.is(Items.RAW_IRON) || stack.is(Items.GOLD_INGOT) || stack.is(Items.RAW_GOLD)) val = Math.max(val, 2.2);
        else if (stack.has(DataComponents.FOOD)) val = Math.max(val, 0.85);
        else if (stack.is(ItemTags.COALS) || stack.is(ItemTags.ARROWS)) val = Math.max(val, 0.55);
        return val;
    }

    /**
     * Data-driven tool/weapon tier estimator in [0.5, 5.0] derived purely from Minecraft 1.21.4
     * DataComponents (TOOL mining speed rules, ATTRIBUTE_MODIFIERS attack damage, maxDamage,
     * and harvest legality) — zero item-ID string-prefix matching!
     */
    public static double toolTierScore(ItemStack st) {
        if (st == null || st.isEmpty()) return 0.5;
        int maxDmg = st.getMaxDamage();

        // 1. Mining tool capability via DataComponents.TOOL (speed + obsidian/diamond/iron harvest legality + durability)
        Tool tool = st.get(DataComponents.TOOL);
        if (tool != null) {
            if (st.getItem() instanceof ShearsItem) return 1.5;
            boolean canHarvestObsidian = st.isCorrectToolForDrops(Blocks.OBSIDIAN.defaultBlockState());
            boolean canHarvestDiamond = st.isCorrectToolForDrops(Blocks.DIAMOND_ORE.defaultBlockState());
            boolean canHarvestIron = st.isCorrectToolForDrops(Blocks.IRON_ORE.defaultBlockState());
            if (canHarvestObsidian || maxDmg >= 1800) {
                return maxDmg >= 1800 ? 5.0 : 4.0;
            }
            if (canHarvestDiamond || maxDmg >= 1200) return maxDmg >= 1200 ? 4.0 : 3.0;
            // Stone pickaxe harvests iron_ore (tier 2.0, maxDmg=131), whereas Iron tools have maxDmg >= 250!
            if (canHarvestIron) return maxDmg >= 245 ? 3.0 : 2.0;

            float maxRuleSpeed = tool.defaultMiningSpeed();
            for (Tool.Rule r : tool.rules()) {
                if (r.speed().isPresent()) maxRuleSpeed = Math.max(maxRuleSpeed, r.speed().get());
            }
            if (maxDmg >= 1800) return 5.0;
            if (maxDmg >= 1200) return 4.0;
            if (maxDmg >= 245) return 3.0;
            if (maxDmg >= 100 && maxRuleSpeed >= 3.5f) return 2.0;
            if (maxDmg >= 25) return 1.0;
        }

        // 2. Melee weapons (Swords / Axes / Tridents) via DataComponents.ATTRIBUTE_MODIFIERS + durability
        ItemAttributeModifiers mods = st.get(DataComponents.ATTRIBUTE_MODIFIERS);
        if (mods != null) {
            double atkBonus = 0.0;
            for (var entry : mods.modifiers()) {
                if (entry.attribute().equals(Attributes.ATTACK_DAMAGE)) {
                    atkBonus += entry.modifier().amount();
                }
            }
            if (atkBonus >= 2.0) {
                if (maxDmg >= 1800) return 5.0;
                if (maxDmg >= 1200 || atkBonus >= 7.5) return 4.0;
                if (maxDmg >= 200 || atkBonus >= 5.5) return 3.0;
                if (maxDmg >= 100 || atkBonus >= 4.5) return 2.0;
                return 1.0;
            }
        }
        return 0.5;
    }

    /** Integer tool/weapon tier in [0..5] (0=none, 1=wood/gold, 2=stone, 3=iron, 4=diamond, 5=netherite). */
    public static int toolTierInt(@Nullable ItemStack st) {
        if (st == null || st.isEmpty()) return 0;
        double score = toolTierScore(st);
        return score < 1.0 ? 0 : Math.min(5, (int) Math.floor(score));
    }

    /**
     * Normalized armor material rank in [0..4] (0=none, 1=leather/gold/chain, 2=iron, 3=diamond, 4=netherite)
     * derived directly from DataComponent-driven {@link TechTreePlanner#armorTierScore}.
     */
    public static int armorMaterialRank(@Nullable ItemStack st) {
        if (st == null || st.isEmpty()) return 0;
        int tier = TechTreePlanner.armorTierScore(st);
        if (tier >= 6) return 4; // Netherite
        if (tier >= 5) return 3; // Diamond
        if (tier >= 4) return 2; // Iron
        if (tier >= 1) return 1; // Leather / Gold / Chain / Turtle
        return 0;
    }

    /**
     * Normalized tool material rank in [0..4] (0=none, 1=wood/stone/gold, 2=iron, 3=diamond, 4=netherite)
     * aligned with {@link #armorMaterialRank} for kit-equivalent accounting.
     */
    public static int toolMaterialRank(@Nullable ItemStack st) {
        int t = toolTierInt(st);
        if (t >= 5) return 4; // Netherite
        if (t >= 4) return 3; // Diamond
        if (t >= 3) return 2; // Iron
        return t >= 1 ? 1 : 0;
    }

    /**
     * L2 -> L3 Deposit Utility:
     * U_deposit(i) = Pi_inv * w_bulk(i) + w_surplus(i) - tau_distrust * V_rarity_norm(i)
     */
    public static double evaluateDepositUtility(ItemStack stack, double invFullness, double trustDeficit) {
        if (stack == null || stack.isEmpty()) return -1.0;
        double rarity = itemRarityValue(stack);
        double rarityNorm = Math.min(1.8, rarity / 7.5);
        boolean bulkMaterial = rarity < 2.0 && (stack.getItem() instanceof BlockItem
            || stack.is(Items.COBBLESTONE) || stack.is(Items.COBBLED_DEEPSLATE)
            || stack.is(Items.DIRT) || stack.is(ItemTags.PLANKS) || stack.is(ItemTags.LOGS));
        double bulkWeight = bulkMaterial ? 0.85 : 0.45;
        double stackFill = (double) stack.getCount() / Math.max(1, stack.getMaxStackSize());
        return invFullness * bulkWeight + 0.22 * stackFill - trustDeficit * rarityNorm * 1.15;
    }

    /** Excludes negative-effect / rotten / raw foods so rotten_flesh (nutrition=4!) is NEVER mistaken for ready rations. */
    public static boolean isSafeQualityFood(ServerLevel level, ItemStack st) {
        if (st == null || st.isEmpty() || !st.has(DataComponents.FOOD)) return false;
        if (st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE) || st.is(Items.POISONOUS_POTATO)
            || st.is(Items.PUFFERFISH) || st.is(Items.CHORUS_FRUIT) || st.is(Items.SUSPICIOUS_STEW)) {
            return false;
        }
        return !FoodProvisioner.isRawCookable(level, st);
    }

    /** True for raw meat/fish/potatoes that can be smelted into quality cooked rations (never rotten/poisonous). */
    public static boolean isCookableRawFood(ServerLevel level, ItemStack st) {
        if (st == null || st.isEmpty() || !st.has(DataComponents.FOOD)) return false;
        if (st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE) || st.is(Items.POISONOUS_POTATO)
            || st.is(Items.PUFFERFISH)) {
            return false;
        }
        return FoodProvisioner.isRawCookable(level, st);
    }

    public static boolean isLowValueClutter(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        return st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE) || st.is(Items.POISONOUS_POTATO)
            || st.is(Items.WHEAT_SEEDS) || st.is(Items.BEETROOT_SEEDS) || st.is(Items.PUMPKIN_SEEDS)
            || st.is(Items.MELON_SEEDS)
            || (st.getItem() instanceof BlockItem bi && bi.getBlock().defaultBlockState().is(BlockTags.FLOWERS))
            || st.is(Items.DEAD_BUSH)
            || st.is(Items.SHORT_GRASS) || st.is(Items.TALL_GRASS) || st.is(Items.FERN)
            || st.is(Items.LILY_PAD) || st.is(Items.POPPY) || st.is(Items.DANDELION)
            || (st.is(Items.SUGAR_CANE) && st.getCount() <= 8)
            || (st.is(Items.SWEET_BERRIES) && st.getCount() <= 48);
    }

    public static boolean isProtectedProjectMaterial(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        return st.is(ItemTags.LOGS) || st.is(ItemTags.PLANKS) || st.is(ItemTags.SAPLINGS)
            || st.is(Items.CHEST) || st.is(Items.BARREL) || st.is(Items.CRAFTING_TABLE)
            || st.is(Items.FURNACE) || st.is(Items.BLAST_FURNACE) || st.is(Items.SMOKER)
            || st.is(Items.CAMPFIRE) || st.is(Items.TORCH)
            || st.is(Items.IRON_ORE) || st.is(Items.DEEPSLATE_IRON_ORE)
            || st.is(Items.RAW_IRON) || st.is(Items.IRON_INGOT) || st.is(Items.DIAMOND)
            || st.is(Items.COAL) || st.is(Items.CHARCOAL)
            || st.getItem() instanceof BedItem
            || (st.getItem() instanceof BlockItem bi && bi.getBlock() instanceof DoorBlock);
    }

    private record CachedEssentialSlots(int fingerprint, Set<Integer> slots) {}
    private static final Map<Integer, CachedEssentialSlots> ESSENTIAL_SLOT_CACHE = new java.util.concurrent.ConcurrentHashMap<>(8);

    /** Fast O(36) structural fingerprint of main inventory slots (item identity + count + damage + enchant hash). */
    static int computeInventoryFingerprint(Inventory inv) {
        int h = 1;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                h = 31 * h;
            } else {
                h = 31 * h + System.identityHashCode(st.getItem());
                h = 31 * h + st.getCount();
                h = 31 * h + (st.isDamageableItem() ? st.getDamageValue() : 0);
                h = 31 * h + (st.isEnchanted() ? 17 : 0);
            }
        }
        return h;
    }

    /** Protects active L1 weapons, best tools, shield, MLG bucket, torches, <=1 field table/furnace, and personal rations from L3 eviction. */
    public static Set<Integer> computeEssentialCarrySlots(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        int invFp = computeInventoryFingerprint(inv);
        CachedEssentialSlots cached = ESSENTIAL_SLOT_CACHE.get(bot.getId());
        if (cached != null && cached.fingerprint() == invFp) {
            return cached.slots();
        }
        Set<Integer> keep = new HashSet<>();
        int bestSword = -1, bestAxe = -1, bestPick = -1, bestShovel = -1, bestRanged = -1, bestTrident = -1, shield = -1, waterBucket = -1, emptyBucket = -1, rod = -1;
        int firstTable = -1, firstFurnace = -1;
        double swordScore = -1, axeScore = -1, pickScore = -1, shovelScore = -1, rangedScore = -1, tridentScore = -1, shieldScore = -1, rodScore = -1;
        int keptFoodNutr = 0, keptTorches = 0, keptBlocks = 0, keptArrows = 0, keptPearls = 0, keptWind = 0;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            Item it = st.getItem();
            if (it instanceof SwordItem) {
                double sc = InventoryManager.weaponScore(st);
                if (sc > swordScore) { swordScore = sc; bestSword = i; }
            } else if (it instanceof AxeItem) {
                double sc = InventoryManager.weaponScore(st);
                if (sc > axeScore) { axeScore = sc; bestAxe = i; }
            } else if (it instanceof TridentItem) {
                double sc = InventoryManager.weaponScore(st);
                if (sc > tridentScore) { tridentScore = sc; bestTrident = i; }
            } else if (it instanceof PickaxeItem) {
                double sc = toolTierScore(st) * 10.0 + (st.isEnchanted() ? 3.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 0.0);
                if (sc > pickScore) { pickScore = sc; bestPick = i; }
            } else if (it instanceof ShovelItem) {
                double sc = toolTierScore(st) * 10.0 + (st.isEnchanted() ? 3.0 : 0.0);
                if (sc > shovelScore) { shovelScore = sc; bestShovel = i; }
            } else if (it instanceof BowItem || it instanceof CrossbowItem) {
                double sc = (it instanceof BowItem ? 10.0 : 9.5) + (st.isEnchanted() ? 5.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 0.0);
                if (sc > rangedScore) { rangedScore = sc; bestRanged = i; }
            } else if (it instanceof ShieldItem) {
                double sc = (st.isEnchanted() ? 5.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 1.0);
                if (sc > shieldScore) { shieldScore = sc; shield = i; }
            } else if (st.is(Items.WATER_BUCKET) && waterBucket < 0) {
                waterBucket = i;
            } else if (st.is(Items.BUCKET) && emptyBucket < 0) {
                emptyBucket = i;
            } else if (st.is(Items.CRAFTING_TABLE) && firstTable < 0) {
                firstTable = i;
            } else if ((st.is(Items.FURNACE) || st.is(Items.SMOKER) || st.is(Items.BLAST_FURNACE)) && firstFurnace < 0) {
                firstFurnace = i;
            } else if (it instanceof FishingRodItem) {
                double sc = (st.isEnchanted() ? 5.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 1.0);
                if (sc > rodScore) { rodScore = sc; rod = i; }
            } else if (st.is(Items.TORCH) && keptTorches < 24) {
                keep.add(i);
                keptTorches += st.getCount();
            } else if (st.is(ItemTags.ARROWS) && keptArrows < 128) {
                keep.add(i);
                keptArrows += st.getCount();
            } else if (st.is(Items.ENDER_PEARL) && keptPearls < 16) {
                keep.add(i);
                keptPearls += st.getCount();
            } else if (st.is(Items.WIND_CHARGE) && keptWind < 64) {
                keep.add(i);
                keptWind += st.getCount();
            } else if (st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE) || st.is(Items.TOTEM_OF_UNDYING)) {
                keep.add(i);
            } else if (isSafeQualityFood(bot.serverLevel(), st) && keptFoodNutr < 96) {
                var fp = st.get(DataComponents.FOOD);
                if (fp != null && fp.nutrition() >= 4) {
                    keep.add(i);
                    keptFoodNutr += fp.nutrition() * st.getCount();
                }
            } else if (it instanceof BlockItem bi && keptBlocks < 32
                && (st.is(Items.COBBLESTONE) || st.is(Items.DIRT) || st.is(ItemTags.PLANKS))
                && bi.getBlock().defaultBlockState().isSolidRender()) {
                keep.add(i);
                keptBlocks += st.getCount();
            }
        }
        if (bestSword >= 0) keep.add(bestSword);
        if (bestAxe >= 0) keep.add(bestAxe);
        if (bestTrident >= 0) keep.add(bestTrident);
        if (bestPick >= 0) keep.add(bestPick);
        if (bestShovel >= 0) keep.add(bestShovel);
        if (bestRanged >= 0) keep.add(bestRanged);
        if (shield >= 0) keep.add(shield);
        if (waterBucket >= 0) keep.add(waterBucket);
        else if (emptyBucket >= 0) keep.add(emptyBucket);
        if (rod >= 0) keep.add(rod);
        if (firstTable >= 0) keep.add(firstTable);
        if (firstFurnace >= 0) keep.add(firstFurnace);

        // Precursor Food Protection: protect cookable raw meat/fish when ready-to-eat rations < 96 nutrition
        if (keptFoodNutr < 96) {
            for (int i = 0; i < 36 && keptFoodNutr < 96; i++) {
                if (keep.contains(i)) continue;
                ItemStack st = inv.getItem(i);
                if (isCookableRawFood(bot.serverLevel(), st)) {
                    var fp = st.get(DataComponents.FOOD);
                    int estCookedNutr = fp != null ? Math.max(5, fp.nutrition() * 2) : 6;
                    keep.add(i);
                    keptFoodNutr += estCookedNutr * st.getCount();
                }
            }
        }
        Set<Integer> unmod = java.util.Collections.unmodifiableSet(keep);
        ESSENTIAL_SLOT_CACHE.put(bot.getId(), new CachedEssentialSlots(invFp, unmod));
        return unmod;
    }

    /**
     * Generalized L2 Backpack Cache Replacement Policy:
     * Evicts the single lowest Marginal Retention Value slot when all 36 main slots are full.
     */
    public static boolean ensureL2CapacityFor(AgentPlayer bot, @Nullable ItemStack neededOrIncoming) {
        Inventory inv = bot.getInventory();
        if (neededOrIncoming != null && !neededOrIncoming.isEmpty()) {
            if (AutonomyEngine.canInventoryAccept(inv, neededOrIncoming)) return true;
        } else {
            if (countEmptyMainSlots(inv) >= 1) return true;
        }

        Set<Integer> essential = computeEssentialCarrySlots(bot);
        Map<Item, Integer> itemStackCounts = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) {
                itemStackCounts.merge(st.getItem(), 1, Integer::sum);
            }
        }

        int bestEvictSlot = -1;
        double lowestKeepValue = Double.MAX_VALUE;
        for (int i = 0; i < 36; i++) {
            if (essential.contains(i)) continue;
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || st.isEnchanted()) continue;
            if (neededOrIncoming != null && !neededOrIncoming.isEmpty() && st.is(neededOrIncoming.getItem())) continue;
            boolean isSurplusWorkstation = (st.is(Items.CRAFTING_TABLE) || st.is(Items.FURNACE)
                || st.is(Items.SMOKER) || st.is(Items.BLAST_FURNACE))
                && !essential.contains(i);
            if (isProtectedProjectMaterial(st) && !isSurplusWorkstation) continue;

            int stacksOfSame = itemStackCounts.getOrDefault(st.getItem(), 1);
            double rarity = itemRarityValue(st);
            if (isCookableRawFood(bot.serverLevel(), st)) {
                rarity = Math.max(rarity, 1.35);
            }
            if (rarity >= 9.0) continue;
            if (rarity >= 4.5 && stacksOfSame <= 1) continue;

            double fillFactor = 0.35 + 0.65 * ((double) st.getCount() / Math.max(1, st.getMaxStackSize()));
            double redundancyDiscount = stacksOfSame >= 2 ? (1.0 / (stacksOfSame * stacksOfSame)) : 1.0;
            double junkBias = isLowValueClutter(st) ? -3.0 : 0.0;
            double keepValue = rarity * fillFactor * redundancyDiscount + junkBias;

            if (keepValue < lowestKeepValue) {
                lowestKeepValue = keepValue;
                bestEvictSlot = i;
            }
        }

        if (bestEvictSlot >= 0 && lowestKeepValue < 1.8) {
            return InventoryManager.dropSlotAsEvictedTrash(bot, bestEvictSlot);
        }
        return false;
    }

    /**
     * Continuous replacement value in {@code [0.05, 1.0]} for bag eviction competition (1.0 = non-evictable).
     * Derived from the single {@link #itemRarityValue} + {@link #isLowValueClutter} + {@link ResourceShadowPricing#isScaffoldBlock}
     * model instead of maintaining a separate string-matched table.
     */
    public static double estimateEvictableStackValue(@Nullable ItemStack st, int totalScaffoldStacks) {
        if (st == null || st.isEmpty()) return 0.0;
        Item item = st.getItem();
        if (item instanceof SwordItem || item instanceof PickaxeItem || item instanceof AxeItem
            || item instanceof ShovelItem || item instanceof ArmorItem
            || st.is(Items.BOW) || st.is(Items.CROSSBOW) || st.is(Items.TRIDENT) || st.is(Items.SHIELD)
            || st.is(Items.WATER_BUCKET) || st.is(Items.TOTEM_OF_UNDYING)
            || st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE)
            || st.is(Items.TORCH) || st.is(Items.ENDER_PEARL) || st.isEnchanted()) {
            return 1.0;
        }
        double rarity = itemRarityValue(st);
        if (rarity >= 12.0) return 0.92;
        if (rarity >= 2.2) return 0.56;
        if (st.has(DataComponents.FOOD) && !st.is(Items.ROTTEN_FLESH)
            && !st.is(Items.SPIDER_EYE) && !st.is(Items.POISONOUS_POTATO) && !st.is(Items.PUFFERFISH)) {
            return 0.65;
        }
        if (isLowValueClutter(st) || st.is(Items.BONE) || st.is(Items.FEATHER)
            || st.is(Items.FLINT) || st.is(Items.STICK) || st.is(ItemTags.SAPLINGS)) {
            return 0.08;
        }
        if (ResourceShadowPricing.isScaffoldBlock(st)) {
            if ((st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE)) && totalScaffoldStacks <= 1) {
                return 1.0; // Protect final escape/pillar scaffold block stack
            }
            return 0.12;
        }
        if (st.is(Items.GRAVEL) || st.is(Items.SAND)) return 0.12;
        if (st.is(ItemTags.COALS) || st.is(Items.RAW_COPPER) || st.is(Items.REDSTONE) || st.is(Items.LAPIS_LAZULI)) {
            return 0.28;
        }
        return 0.35;
    }
}
