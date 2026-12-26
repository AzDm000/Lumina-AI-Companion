package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fair Hotbar & Inventory Query Utility (v2.0):
 * - All background backpack -> hotbar batch swaps and crossbow preloads are now governed by
 *   LoadoutPrepPlanner (kx + b GUI safe-window cost).
 * - In tight melee (< 7m from active combat target), only hotbar slots (0..8) are immediately selectable.
 */
public final class InventoryManager {
    /** ItemEntities recently dropped by Deepseek herself -> expiryMs (active loot-seek ignore only; never hacks vanilla pickup!) */
    private static final Map<UUID, Long> RECENTLY_DROPPED_BY_SELF = new ConcurrentHashMap<>();
    /** Tracks short-term repeat evictions per item id so accidental re-pickup triggers impatient farther reverse-toss! */
    private static final Map<String, long[]> RECENT_EVICT_ITEM_STATE = new ConcurrentHashMap<>(); // [count, lastMs]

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
        var ctrl = bot.getController();
        if (ctrl.getActiveBehavior() == AgentController.ActiveBehavior.COMBAT
            && ctrl.getActiveCombatEntity() != null
            && bot.distanceTo(ctrl.getActiveCombatEntity()) < 7.0f) {
            return -1; // Cannot open backpack GUI in tight melee; LoadoutPrepPlanner handles safe windows
        }
        for (int i = 9; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath().toLowerCase();
                if (id.equals(q) || id.contains(q)) {
                    bot.setSprinting(false);
                    bot.zza = 0.0f;
                    bot.xxa = 0.0f;
                    int hotbarSlot = findSpareHotbarSlot(inv, 5);
                    swapSlots(inv, hotbarSlot, i);
                    inv.selected = hotbarSlot;
                    return hotbarSlot;
                }
            }
        }
        return -1;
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

    /**
     * Player-symmetric L2 item eviction: drops the slot using pure vanilla drop physics at the bot's
     * real current orientation (zero 1-tick instant yaw/pitch snap-and-restore, zero drop velocity scaling!).
     */
    public static boolean dropSlotAsEvictedTrash(AgentPlayer bot, int slot) {
        if (slot < 0 || slot >= 36) return false;
        Inventory inv = bot.getInventory();
        ItemStack stack = inv.getItem(slot);
        if (stack.isEmpty()) return false;
        String itemPath = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
        int count = stack.getCount();

        long now = System.currentTimeMillis();
        long[] prev = RECENT_EVICT_ITEM_STATE.get(itemPath);
        int repeatCount = (prev != null && now - prev[1] < 45_000L) ? (int) prev[0] + 1 : 1;
        RECENT_EVICT_ITEM_STATE.put(itemPath, new long[]{repeatCount, now});

        inv.setItem(slot, ItemStack.EMPTY);
        ItemEntity dropped = bot.drop(stack.copy(), false, true);
        if (dropped != null) {
            dropped.setPickUpDelay(45);
            RECENTLY_DROPPED_BY_SELF.put(dropped.getUUID(), now + 90_000L);
        }

        AgentTelemetryProbe.record("AUTONOMY", "L2_EVICT_SLOT", 0L,
            "slot=" + slot + " item=" + itemPath + "x" + count + " repeat=" + repeatCount);
        return true;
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
