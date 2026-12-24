package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SwordItem;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Automatic inventory organizer and armor equipper for Deepseek.
 * Ensures best melee weapon, food, solid blocks, and boats are promoted from main inventory (9..35)
 * into hotbar slots (0..8), and equips better armor automatically.
 */
public final class InventoryManager {
    /** ItemEntities recently dropped by Deepseek herself -> expiryMs (15s no re-pickup) */
    private static final Map<UUID, Long> RECENTLY_DROPPED_BY_SELF = new ConcurrentHashMap<>();

    private InventoryManager() {}

    public static boolean wasRecentlyDroppedBySelf(UUID itemEntityUuid) {
        Long exp = RECENTLY_DROPPED_BY_SELF.get(itemEntityUuid);
        if (exp == null) return false;
        if (System.currentTimeMillis() > exp) {
            RECENTLY_DROPPED_BY_SELF.remove(itemEntityUuid);
            return false;
        }
        return true;
    }

    public static void pruneDroppedCache() {
        long now = System.currentTimeMillis();
        RECENTLY_DROPPED_BY_SELF.entrySet().removeIf(e -> e.getValue() < now);
    }

    /**
     * Finds an item matching `query` across all 36 slots and promotes it into hotbar if needed.
     * Returns hotbar slot (0..8), or -1 if not found.
     */
    public static int selectItemByKeyword(AgentPlayer bot, String query) {
        if (query == null || query.isBlank()) return -1;
        String q = query.trim().toLowerCase().replace("minecraft:", "");
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath().toLowerCase();
                if (id.equals(q) || id.contains(q)) {
                    inv.selected = i;
                    return i;
                }
            }
        }
        for (int i = 9; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath().toLowerCase();
                if (id.equals(q) || id.contains(q)) {
                    int hotbarSlot = findSpareHotbarSlot(inv, 5);
                    swapSlots(inv, hotbarSlot, i);
                    inv.selected = hotbarSlot;
                    return hotbarSlot;
                }
            }
        }
        return -1;
    }

    public static void organize(AgentPlayer bot) {
        Inventory inv = bot.getInventory();

        // 1. Auto-equip armor from inventory into empty armor slots
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (st.getItem() instanceof ArmorItem) {
                EquipmentSlot slot = bot.getEquipmentSlotForItem(st);
                if (slot.isArmor()) {
                    ItemStack equipped = bot.getItemBySlot(slot);
                    if (equipped.isEmpty()) {
                        bot.setItemSlot(slot, st.copy());
                        inv.setItem(i, ItemStack.EMPTY);
                    }
                }
            }
        }

        // 1b. Auto-manage Offhand (Totem on critical HP/fall, Shield otherwise)
        TacticalCombatSystem.manageOffhand(bot);

        // 2. Ensure slot 0 has best melee weapon (real DPS + enchantments via WeaponArsenal)
        int bestWeaponSlot = findBestSlot(inv, InventoryManager::weaponScore);
        if (bestWeaponSlot >= 9) {
            swapSlots(inv, 0, bestWeaponSlot);
        }

        // 3. Ensure a hotbar slot has edible food
        if (!hasInHotbar(inv, st -> st.has(DataComponents.FOOD))) {
            int foodSlot = findInMain(inv, st -> st.has(DataComponents.FOOD));
            if (foodSlot >= 9) {
                int targetHotbar = findSpareHotbarSlot(inv, 1);
                swapSlots(inv, targetHotbar, foodSlot);
            }
        }

        // 4. Ensure a hotbar slot has solid building blocks
        if (!hasInHotbar(inv, st -> st.getItem() instanceof BlockItem)) {
            int blockSlot = findInMain(inv, st -> st.getItem() instanceof BlockItem);
            if (blockSlot >= 9) {
                int targetHotbar = findSpareHotbarSlot(inv, 2);
                swapSlots(inv, targetHotbar, blockSlot);
            }
        }

        // 5. Ensure a hotbar slot has a boat if one exists in main inventory
        if (!hasInHotbar(inv, st -> st.getItem() instanceof BoatItem)) {
            int boatSlot = findInMain(inv, st -> st.getItem() instanceof BoatItem);
            if (boatSlot >= 9) {
                int targetHotbar = findSpareHotbarSlot(inv, 3);
                swapSlots(inv, targetHotbar, boatSlot);
            }
        }

        // 6. Ensure a hotbar slot has a water bucket for MLG landing saves
        if (!hasInHotbar(inv, st -> st.is(Items.WATER_BUCKET))) {
            int wbSlot = findInMain(inv, st -> st.is(Items.WATER_BUCKET));
            if (wbSlot >= 9) {
                int targetHotbar = findSpareHotbarSlot(inv, 4);
                swapSlots(inv, targetHotbar, wbSlot);
            }
        }
    }

    public static int findWaterBucketInHotbar(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.WATER_BUCKET)) return i;
        }
        return -1;
    }

    public static int findEmptyBucketInHotbar(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.BUCKET)) return i;
        }
        return -1;
    }

    /**
     * Compact summary of all items across main inventory (0..35), offhand, and armor slots.
     */
    public static Map<String, Integer> summarizeAllItems(AgentPlayer bot) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            addCount(counts, inv.getItem(i));
        }
        for (ItemStack st : inv.armor) {
            addCount(counts, st);
        }
        for (ItemStack st : inv.offhand) {
            addCount(counts, st);
        }
        return counts;
    }

    private static void addCount(Map<String, Integer> counts, ItemStack st) {
        if (st.isEmpty()) return;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        counts.merge(id, st.getCount(), Integer::sum);
    }

    /**
     * Drops items matching `itemQuery` (if non-blank), OR drops all items NOT matching `keepKeywords`
     * (when `keepKeywords` is non-empty or `dropAll` is true).
     * Sets a 60-tick pickup delay so Deepseek doesn't immediately re-pickup what she just gave away.
     */
    public static int dropItems(AgentPlayer bot, String itemQuery, List<String> keepKeywords, boolean dropAll) {
        String q = itemQuery == null ? "" : itemQuery.trim().toLowerCase().replace("minecraft:", "");
        int droppedStacks = 0;
        Inventory inv = bot.getInventory();

        // Main + hotbar (0..35)
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (shouldDrop(st, q, keepKeywords, dropAll)) {
                spawnDroppedStack(bot, st.copy());
                inv.setItem(i, ItemStack.EMPTY);
                droppedStacks++;
            }
        }
        // Armor slots
        for (int i = 0; i < inv.armor.size(); i++) {
            ItemStack st = inv.armor.get(i);
            if (shouldDrop(st, q, keepKeywords, dropAll)) {
                spawnDroppedStack(bot, st.copy());
                inv.armor.set(i, ItemStack.EMPTY);
                droppedStacks++;
            }
        }
        // Offhand
        for (int i = 0; i < inv.offhand.size(); i++) {
            ItemStack st = inv.offhand.get(i);
            if (shouldDrop(st, q, keepKeywords, dropAll)) {
                spawnDroppedStack(bot, st.copy());
                inv.offhand.set(i, ItemStack.EMPTY);
                droppedStacks++;
            }
        }
        return droppedStacks;
    }

    private static boolean shouldDrop(ItemStack st, String q, List<String> keepKeywords, boolean dropAll) {
        if (st.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath().toLowerCase();
        if (!q.isBlank()) {
            return id.equals(q) || id.contains(q);
        }
        if (keepKeywords != null && !keepKeywords.isEmpty()) {
            for (String k : keepKeywords) {
                if (k == null || k.isBlank()) continue;
                String kn = k.trim().toLowerCase().replace("minecraft:", "");
                if (id.equals(kn) || id.contains(kn)) return false;
            }
            return true;
        }
        return dropAll;
    }

    private static void spawnDroppedStack(AgentPlayer bot, ItemStack stack) {
        ItemEntity dropped = bot.drop(stack, false, true);
        if (dropped != null) {
            dropped.setPickUpDelay(60); // 3s vanilla delay
            RECENTLY_DROPPED_BY_SELF.put(dropped.getUUID(), System.currentTimeMillis() + 15_000L);
        }
    }

    public static int findBoatInHotbar(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).getItem() instanceof BoatItem) return i;
        }
        return -1;
    }

    public static int weaponScore(ItemStack st) {
        return WeaponArsenal.staticWeaponScore(st);
    }

    private interface StackPred {
        boolean test(ItemStack st);
    }

    private interface StackScorer {
        int score(ItemStack st);
    }

    private static int findBestSlot(Inventory inv, StackScorer scorer) {
        int best = -1;
        int bestScore = 0;
        for (int i = 0; i < 36; i++) {
            int sc = scorer.score(inv.getItem(i));
            if (sc > bestScore) {
                bestScore = sc;
                best = i;
            }
        }
        return best;
    }

    private static boolean hasInHotbar(Inventory inv, StackPred pred) {
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && pred.test(st)) return true;
        }
        return false;
    }

    private static int findInMain(Inventory inv, StackPred pred) {
        for (int i = 9; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && pred.test(st)) return i;
        }
        return -1;
    }

    private static int findSpareHotbarSlot(Inventory inv, int preferred) {
        // First look for an empty hotbar slot
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) return i;
        }
        // Avoid overwriting slot 0 (weapon)
        return Math.max(1, Math.min(8, preferred));
    }

    private static void swapSlots(Inventory inv, int a, int b) {
        if (a == b) return;
        ItemStack tmp = inv.getItem(a).copy();
        inv.setItem(a, inv.getItem(b).copy());
        inv.setItem(b, tmp);
    }
}
