package com.lumina.agent;

import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArrowItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TippedArrowItem;
import net.minecraft.world.item.TridentItem;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Context-Adaptive L1 Working-Set Optimizer & Opportunity-Window Inventory GUI Batch Swapper (v2.2):
 * - Abolishes superhuman 0-tick mid-combat swaps from main backpack (slots 9..35).
 * - Evaluates tactical Safe Window T_safe vs human GUI latency (b_open + k_slot * dx).
 * - Replaces static checklist with Context-Adaptive L1 Residency scoring across anticipated regimes:
 *   COMBAT / WORK / LEISURE — ensuring Sword, Shield-Breaker Axe, Ranged Bow/Crossbow, Food, MLG Water,
 *   and contextual tools (Pickaxe / Torches / Fishing Rod) cleanly inhabit hotbar 0..8 while L2-transparent
 *   items (regular/spectral arrows, duplicate buckets, clutter) yield L1 back to L2!
 * - Responds to Virtual Capability Space Cache-Miss Demand Fetches emitted by WeaponArsenal (e.g., Bow in Slot 22)
 *   during tactical cover/standoff safe windows, and consolidates partial L2 stacks during calm GUI opens.
 */
public final class LoadoutPrepPlanner {

    private record SlotAction(int fromSlot, int toHotbarOrSpecial) {} // toSlot: 0..8 hotbar, 40 = offhand, 100..103 = armor

    private int guiBusyTicksRemaining = 0;
    private final List<SlotAction> pendingBatch = new ArrayList<>();
    private boolean consolidateL2OnFinish = false;
    private boolean executeRepair2x2OnFinish = false;
    private boolean repair2x2Requested = false;
    private long repair2x2ExpireMs = 0L;
    private int repair2x2Result = 0; // 0 = pending/idle, 1 = merged, -1 = nothing_to_repair
    private int scanCooldown = 0;
    /** Generic L2->L1 slot fetch request (e.g., Pickaxe/Axe/Shovel from tickProgressiveMineBlock) honoring E-key safe window. */
    private int requestedL2FetchSlot = -1;
    private long requestedL2FetchExpireMs = 0L;

    // Out-of-combat tipped-arrow crossbow preloading sub-state
    private boolean loadingTippedCrossbow = false;
    private int crossbowDrawTicks = 0;

    public boolean isGuiOpen() {
        return guiBusyTicksRemaining > 0;
    }

    /** Queues a vanilla E-key 2x2 durability repair inside the unified KLM-GOMS safe-window inventory session. */
    public void request2x2Repair() {
        this.repair2x2Requested = true;
        this.repair2x2ExpireMs = System.currentTimeMillis() + 12_000L;
        this.repair2x2Result = 0;
        this.scanCooldown = 0;
    }

    /** Consumes the outcome of a queued E-key 2x2 repair (1 = succeeded, -1 = nothing to repair, 0 = pending). */
    public int consume2x2RepairResult() {
        int r = this.repair2x2Result;
        this.repair2x2Result = 0;
        return r;
    }

    /** Requests a safe-window E-key L2->L1 promotion for {@code l2Slot} (9..35), replacing 0-tick WORLD swaps! */
    public void requestSlotFetch(int l2Slot) {
        if (l2Slot < 9 || l2Slot >= 36) return;
        this.requestedL2FetchSlot = l2Slot;
        this.requestedL2FetchExpireMs = System.currentTimeMillis() + 3_500L;
        this.scanCooldown = 0;
    }

    public int peekRequestedL2FetchSlot() {
        if (requestedL2FetchSlot < 9) return -1;
        if (System.currentTimeMillis() > requestedL2FetchExpireMs) {
            requestedL2FetchSlot = -1;
            return -1;
        }
        return requestedL2FetchSlot;
    }

    public void cancelGuiIfHit() {
        if (guiBusyTicksRemaining > 0) {
            guiBusyTicksRemaining = 0;
            pendingBatch.clear();
            consolidateL2OnFinish = false;
            executeRepair2x2OnFinish = false;
        }
    }

    /**
     * Hysteresis band for E-key offhand Totem vs Shield preference based on dimensionless lethality risk.
     * Switches to Totem at {@code risk >= 0.55}; only swaps back to Shield once {@code risk <= 0.30 && hpRatio >= 0.65}.
     */
    static boolean shouldPreferOffhandTotem(boolean currentlyHoldingTotem, double totemRiskIndex, double hpRatio) {
        if (currentlyHoldingTotem) {
            return !(totemRiskIndex <= 0.30 && hpRatio >= 0.65);
        }
        return totemRiskIndex >= 0.55;
    }

    /**
     * Fast emergency 1-tick 'F'-key swap ONLY from hotbar (0..8) -> Offhand when critically endangered!
     * Driven by unified {@link CombatSurvivalMath#computeLiveTotemRiskIndex} (vanilla armor/EPF + armor-bypassing fall burst).
     * Never reaches into backpack 9..35 without opening GUI, and strictly arbitrates through ChannelArbiter.
     */
    private static void submitEmergencyHotbarFKeyTotem(
        AgentPlayer bot, @Nullable TacticalBlackboard tbb, ChannelArbiter arbiter
    ) {
        if (bot.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) return;
        double risk = CombatSurvivalMath.computeLiveTotemRiskIndex(bot, tbb);
        if (risk < 0.72) return;
        Inventory inv = bot.getInventory();
        int totemSlot = -1;
        for (int hot = 0; hot < 9; hot++) {
            if (inv.getItem(hot).is(Items.TOTEM_OF_UNDYING)) {
                totemSlot = hot;
                break;
            }
        }
        if (totemSlot < 0) return;
        final int slot = totemSlot;
        arbiter.submit(ChannelArbiter.Channel.OFFHAND, 95, 2, "emergency_totem_fkey", false, () -> {
            if (bot.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) return;
            if (!inv.getItem(slot).is(Items.TOTEM_OF_UNDYING)) return;
            ItemStack off = bot.getOffhandItem().copy();
            bot.setItemSlot(EquipmentSlot.OFFHAND, inv.getItem(slot).copy());
            inv.setItem(slot, off);
        });
    }

    /**
     * Estimates available safe window (in ticks) before any hostile entity can land an attack.
     */
    public static int estimateSafeWindowTicks(AgentPlayer bot, TacticalBlackboard tbb) {
        long now = System.currentTimeMillis();
        int minContactTicks = 999;
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.isHostile()) continue;
            double dist = bot.position().distanceTo(b.predictedPos(now));
            if (b.observedRanged && b.visibleNow && dist <= 26.0) {
                minContactTicks = Math.min(minContactTicks, 6);
            } else {
                double speedPerTick = Math.max(0.18, b.profile.speed() * 1.25);
                double effectiveDist = Math.max(0.0, dist - b.profile.effectiveReach());
                int eta = (int) (effectiveDist / speedPerTick) + (b.visibleNow ? 0 : 14);
                minContactTicks = Math.min(minContactTicks, eta);
            }
        }
        return minContactTicks;
    }

    /**
     * Runs at 20Hz; coordinates with {@link WorkstationSession}'s exclusive {@link WorkstationSession.ScreenMode}
     * mutex so E-key {@code PLAYER_INVENTORY} never conflicts with an open {@code CONTAINER_MENU}, and submits
     * high-priority MOVE pause while the E-key batch window is open.
     */
    public boolean tick(
        AgentPlayer bot, TacticalBlackboard tbb, WeaponArsenal arsenal,
        WorkstationSession screenSession, ChannelArbiter arbiter
    ) {
        // Never interrupt active item consumption (eating food / drawing bow) unless critically saving with Totem!
        double liveTotemRisk = CombatSurvivalMath.computeLiveTotemRiskIndex(bot, tbb);
        if (bot.isUsingItem() && !loadingTippedCrossbow && liveTotemRisk < 0.80) {
            return false;
        }
        // 1. Instant hotbar 'F'-key reflex (100% legal vanilla keybind, arbitrated via ChannelArbiter.OFFHAND)
        submitEmergencyHotbarFKeyTotem(bot, tbb, arbiter);

        // Strict ScreenMode mutual exclusion: never open E-key GUI while a Container/Workstation screen is open!
        if (screenSession != null && screenSession.getScreenMode() == WorkstationSession.ScreenMode.CONTAINER_MENU) {
            cancelGuiIfHit();
            return false;
        }

        int safeTicks = estimateSafeWindowTicks(bot, tbb);

        // 2. Active GUI Batch Countdown: stand still (no sprint, no attack) until batch finishes, then apply swaps!
        if (guiBusyTicksRemaining > 0) {
            if (safeTicks < 7 || bot.hurtTime > 0
                || (screenSession != null && !screenSession.tryRenewPlayerInventoryLease("loadout_prep_gui"))) {
                cancelGuiIfHit();
                if (screenSession != null) screenSession.releasePlayerInventoryLease();
                return false;
            }
            guiBusyTicksRemaining--;
            arbiter.submit(ChannelArbiter.Channel.MOVE, 83, 1, "inv_gui_pause", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
            });
            if (guiBusyTicksRemaining == 0) {
                applyQueuedSwaps(bot, arsenal);
                requestedL2FetchSlot = -1;
                if (screenSession != null) screenSession.releasePlayerInventoryLease();
            }
            return true;
        }

        // 3. Out-of-combat Crossbow + Optional Tipped-Arrow Offhand Preload
        if (safeTicks >= 70 && !bot.isPassenger() && !bot.isInWater()) {
            if (tickCrossbowPreload(bot, arsenal, arbiter)) {
                return true;
            }
        } else if (loadingTippedCrossbow) {
            loadingTippedCrossbow = false;
            crossbowDrawTicks = 0;
        }

        // 4. Periodically evaluate desired L1 working-set delta dx (including combat/work L2 demand fetch & 2x2 repair!)
        long nowMs = System.currentTimeMillis();
        if (repair2x2Requested && nowMs > repair2x2ExpireMs) {
            repair2x2Requested = false;
        }
        boolean wantRepair2x2 = false;
        if (repair2x2Requested) {
            if (TechTreePlanner.hasRepairableDamagedPair(bot.getInventory())) {
                wantRepair2x2 = true;
            } else {
                repair2x2Requested = false;
                repair2x2Result = -1;
            }
        }
        int weaponDemandSlot = arsenal.peekDemandFetchSlot();
        int toolDemandSlot = peekRequestedL2FetchSlot();
        int demandSlot = weaponDemandSlot >= 9 ? weaponDemandSlot : toolDemandSlot;
        if (demandSlot < 9 && !wantRepair2x2 && --scanCooldown > 0) return false;
        scanCooldown = (demandSlot >= 9 || wantRepair2x2) ? 2 : 16;

        List<SlotAction> desired = planAdaptiveSwaps(bot, tbb, arsenal, demandSlot);
        boolean needConsolidate = safeTicks >= 60 && hasConsolidatablePartialStacksInL2(bot.getInventory());
        if (desired.isEmpty() && !needConsolidate && !wantRepair2x2) {
            requestedL2FetchSlot = -1;
            return false;
        }

        int totalOps = desired.size() + (wantRepair2x2 ? 3 : 0) + (needConsolidate ? 1 : 0);
        int costTicks = WorkstationSession.computeKlmGuiTicks(Math.max(1, totalOps));
        // Demand-driven weapon/tool fetch uses tighter safe margin so mining/ranged prep feels crisp & responsive
        int minSafeNeeded = demandSlot >= 9 ? (costTicks + 3) : Math.max(30, costTicks + 10);
        if (bot.hurtTime == 0 && safeTicks >= minSafeNeeded) {
            if (screenSession != null && !screenSession.tryRenewPlayerInventoryLease("loadout_prep_gui")) {
                return false;
            }
            pendingBatch.clear();
            pendingBatch.addAll(desired);
            consolidateL2OnFinish = needConsolidate;
            executeRepair2x2OnFinish = wantRepair2x2;
            guiBusyTicksRemaining = costTicks;
            return true;
        }
        return false;
    }

    private boolean tickCrossbowPreload(AgentPlayer bot, WeaponArsenal arsenal, ChannelArbiter arbiter) {
        Inventory inv = bot.getInventory();
        arsenal.refreshIfNeeded(inv);
        WeaponArsenal.WeaponEntry uncharged = arsenal.findUnchargedCrossbow();
        if (uncharged == null || uncharged.slot() >= 9) {
            loadingTippedCrossbow = false;
            crossbowDrawTicks = 0;
            return false;
        }
        int arrows = WeaponArsenal.countArrows(inv);
        if (arrows <= 0) return false;

        int tippedHotbar = findHotbarTippedArrow(inv);
        if (tippedHotbar >= 0 && !(bot.getOffhandItem().getItem() instanceof TippedArrowItem)) {
            final int arrowSlot = tippedHotbar;
            arbiter.submit(ChannelArbiter.Channel.OFFHAND, 52, 2, "prep_crossbow_arrow", false, () -> {
                if (inv.getItem(arrowSlot).getItem() instanceof TippedArrowItem) {
                    ItemStack prevOff = bot.getOffhandItem().copy();
                    bot.setItemSlot(EquipmentSlot.OFFHAND, inv.getItem(arrowSlot).copy());
                    inv.setItem(arrowSlot, prevOff);
                }
            });
        }

        loadingTippedCrossbow = true;
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 52, 2, "prep_crossbow", true, () -> {
            inv.selected = uncharged.slot();
            ItemStack st = bot.getMainHandItem();
            if (!(st.getItem() instanceof CrossbowItem) || CrossbowItem.isCharged(st)) {
                loadingTippedCrossbow = false;
                crossbowDrawTicks = 0;
                return;
            }
            if (!bot.isUsingItem()) {
                bot.startUsingItem(InteractionHand.MAIN_HAND);
                crossbowDrawTicks = 1;
            } else {
                crossbowDrawTicks++;
                int needed = Math.max(6, CrossbowItem.getChargeDuration(st, bot));
                if (crossbowDrawTicks >= needed + 1) {
                    bot.releaseUsingItem();
                    loadingTippedCrossbow = false;
                    crossbowDrawTicks = 0;
                    scanCooldown = 1;
                }
            }
        });
        return true;
    }

    private static int findHotbarTippedArrow(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).getItem() instanceof TippedArrowItem) return i;
        }
        return -1;
    }

    /**
     * Context-Adaptive L1 Working-Set Planner:
     * Scores all 36 main slots for L1 residency under the current anticipated regime, promotes high-value L2 items
     * (including Bow/Crossbow/Axe/Pickaxe/Demand-Fetched weapons) into the lowest-value hotbar victim slots,
     * and naturally moves L2-transparent ammo (regular/spectral arrows) and duplicate buckets out of L1!
     */
    private List<SlotAction> planAdaptiveSwaps(
        AgentPlayer bot, @Nullable TacticalBlackboard tbb, WeaponArsenal arsenal, int demandFetchSlot
    ) {
        Inventory inv = bot.getInventory();
        List<SlotAction> plan = new ArrayList<>(6);

        // A. Equip empty armor slots OR strictly higher-tier armor upgrades inside E-key GUI (zero 0-tick WORLD swaps!)
        for (EquipmentSlot eq : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            int curScore = TechTreePlanner.armorTierScore(bot.getItemBySlot(eq));
            int bestSlot = -1;
            int bestScore = curScore;
            for (int i = 0; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty()) continue;
                var eqComp = st.get(DataComponents.EQUIPPABLE);
                if (eqComp == null || eqComp.slot() != eq) continue;
                int sc = TechTreePlanner.armorTierScore(st);
                if (sc > bestScore) {
                    bestScore = sc;
                    bestSlot = i;
                }
            }
            if (bestSlot >= 0) {
                plan.add(new SlotAction(bestSlot, 100 + eq.getIndex()));
                if (plan.size() >= 4) return plan;
            }
        }

        // B. Offhand Totem vs Shield driven by unified lethality risk index with clean hysteresis band
        ItemStack off = bot.getOffhandItem();
        boolean holdingTotem = off.is(Items.TOTEM_OF_UNDYING);
        double totemRisk = CombatSurvivalMath.computeLiveTotemRiskIndex(bot, tbb);
        double hpRatio = (bot.getHealth() + bot.getAbsorptionAmount()) / Math.max(1.0, bot.getMaxHealth());
        boolean wantTotem = shouldPreferOffhandTotem(holdingTotem, totemRisk, hpRatio);
        if (wantTotem && !holdingTotem) {
            int totem = findInAll(inv, st -> st.is(Items.TOTEM_OF_UNDYING));
            if (totem >= 0) plan.add(new SlotAction(totem, 40));
        } else if (!wantTotem && !(off.getItem() instanceof ShieldItem)) {
            int shield = findInAll(inv, st -> st.getItem() instanceof ShieldItem && (st.getMaxDamage() - st.getDamageValue()) > 5);
            if (shield >= 0) plan.add(new SlotAction(shield, 40));
        }

        // C. Compute Context-Adaptive L1 Residency Scores across all 36 main slots
        double[] scores = computeAllL1ResidencyScores(bot, demandFetchSlot);

        // Identify L2 candidates that belong in L1 vs lowest-value L1 victim slots
        List<Integer> l2Candidates = new ArrayList<>();
        for (int i = 9; i < 36; i++) {
            if (!inv.getItem(i).isEmpty() && scores[i] >= 55.0) {
                l2Candidates.add(i);
            }
        }
        l2Candidates.sort(Comparator.comparingDouble((Integer idx) -> scores[idx]).reversed());

        Set<Integer> claimedHotbar = new HashSet<>();
        for (int fromL2 : l2Candidates) {
            if (plan.size() >= 5) break;
            int victim = -1;
            double lowestHotScore = Double.MAX_VALUE;
            for (int h = 0; h < 9; h++) {
                if (claimedHotbar.contains(h)) continue;
                double hs = inv.getItem(h).isEmpty() ? -1.0 : scores[h];
                if (hs < lowestHotScore) {
                    lowestHotScore = hs;
                    victim = h;
                }
            }
            // Hysteresis margin (+15.0) prevents hotbar thrashing while guaranteeing demand-fetch (105) & Bow (82-94) swap cleanly!
            if (victim >= 0 && scores[fromL2] > lowestHotScore + 15.0) {
                plan.add(new SlotAction(fromL2, victim));
                claimedHotbar.add(victim);
            }
        }

        return plan.size() > 5 ? plan.subList(0, 5) : plan;
    }

    /**
     * Unified L1 Hotbar Victim Selector for HomesteadManager / AutonomyEngine / InventoryManager:
     * Picks an empty hotbar slot first, otherwise the slot with the lowest L1 Residency score under the current regime
     * so temporary blocks/saplings/torches NEVER clobber primary combat weapons (Sword / Axe / Bow / Water Bucket)!
     */
    public static int selectHotbarVictimSlot(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) return i;
        }
        double[] scores = computeAllL1ResidencyScores(bot, -1);
        int victim = 8;
        double lowest = Double.MAX_VALUE;
        for (int i = 0; i < 9; i++) {
            if (scores[i] < lowest) {
                lowest = scores[i];
                victim = i;
            }
        }
        return victim;
    }

    /**
     * Assigns each slot 0..35 a context-adaptive L1 Residency Score in [0, 105].
     * Unique role winners prevent duplicates (e.g., 2nd water bucket, 7 stacks of arrows) from crowding L1.
     */
    public static double[] computeAllL1ResidencyScores(AgentPlayer bot, int demandFetchSlot) {
        Inventory inv = bot.getInventory();
        double[] scores = new double[36];
        int totalArrows = WeaponArsenal.countArrows(inv);
        boolean underground = bot.getController().getWorldView().isSubterranean(bot.serverLevel(), bot.blockPosition());

        int bestSword = -1, bestCombatAxe = -1, bestUtilityAxe = -1, bestRanged = -1, bestTrident = -1, bestPick = -1;
        int bestFood = -1, fallbackRawFood = -1, bestGapple = -1, bestWater = -1, bestBlock = -1, bestTorch = -1;
        int bestRod = -1, bestBoat = -1, bestTotem = -1, bestMobility = -1;
        double swordSc = -1, combatAxeSc = -1, utilityAxeSc = -1e9, rangedSc = -1, tridentSc = -1, pickSc = -1;
        double foodSc = -1, rawFoodSc = -1, blockSc = -1e9;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            var item = st.getItem();

            if (item instanceof SwordItem) {
                double sc = WeaponArsenal.staticWeaponScore(st) + (i < 9 ? 0.5 : 0.0);
                if (sc > swordSc) { swordSc = sc; bestSword = i; }
            } else if (item instanceof AxeItem) {
                double cSc = WeaponArsenal.staticWeaponScore(st) + (i < 9 ? 0.5 : 0.0);
                if (cSc > combatAxeSc) { combatAxeSc = cSc; bestCombatAxe = i; }
                double uSc = LogicalRoleCatalog.scoreUtilityAxe(st, i < 9);
                if (uSc > utilityAxeSc) { utilityAxeSc = uSc; bestUtilityAxe = i; }
            } else if (item instanceof TridentItem) {
                double sc = WeaponArsenal.staticWeaponScore(st) + (i < 9 ? 0.5 : 0.0);
                if (sc > tridentSc) { tridentSc = sc; bestTrident = i; }
            } else if (item instanceof BowItem || item instanceof CrossbowItem) {
                if (totalArrows > 0 || (item instanceof CrossbowItem && CrossbowItem.isCharged(st))) {
                    double sc = (item instanceof BowItem ? 10.0 : 9.5)
                        + (st.isEnchanted() ? 5.0 : 0.0)
                        + (i < 9 ? 0.5 : 0.0);
                    if (sc > rangedSc) { rangedSc = sc; bestRanged = i; }
                }
            } else if (item instanceof PickaxeItem) {
                double sc = HomesteadManager.toolTierScore(st) + (i < 9 ? 0.1 : 0.0);
                if (sc > pickSc) { pickSc = sc; bestPick = i; }
            } else if (st.is(Items.ENCHANTED_GOLDEN_APPLE) || st.is(Items.GOLDEN_APPLE)) {
                if (bestGapple < 0 || (st.is(Items.ENCHANTED_GOLDEN_APPLE) && !inv.getItem(bestGapple).is(Items.ENCHANTED_GOLDEN_APPLE))) {
                    bestGapple = i;
                }
            } else if (HomesteadManager.isSafeQualityFood(bot.serverLevel(), st)) {
                var fp = st.get(DataComponents.FOOD);
                double sc = (fp != null ? fp.nutrition() * 2.0 + fp.saturation() : 1.0) + Math.min(32, st.getCount()) * 0.05;
                if (sc > foodSc) { foodSc = sc; bestFood = i; }
            } else if (HomesteadManager.isCookableRawFood(bot.serverLevel(), st) && !st.is(Items.CHICKEN)) {
                var fp = st.get(DataComponents.FOOD);
                double sc = (fp != null ? fp.nutrition() : 1.0) + Math.min(32, st.getCount()) * 0.05;
                if (sc > rawFoodSc) { rawFoodSc = sc; fallbackRawFood = i; }
            } else if (st.is(Items.WATER_BUCKET) || st.is(Items.POWDER_SNOW_BUCKET)) {
                if (bestWater < 0 || (i < 9 && bestWater >= 9)) bestWater = i;
            } else if (st.is(Items.TORCH)) {
                if (bestTorch < 0 || st.getCount() > inv.getItem(bestTorch).getCount()) bestTorch = i;
            } else if (item instanceof FishingRodItem) {
                if (bestRod < 0 || (i < 9 && bestRod >= 9)) bestRod = i;
            } else if (item instanceof BoatItem) {
                if (bestBoat < 0 || (i < 9 && bestBoat >= 9)) bestBoat = i;
            } else if (st.is(Items.TOTEM_OF_UNDYING)) {
                if (bestTotem < 0 && !bot.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) bestTotem = i;
            } else if (st.is(Items.WIND_CHARGE) || st.is(Items.ENDER_PEARL)) {
                if (bestMobility < 0 || (st.is(Items.ENDER_PEARL) && !inv.getItem(bestMobility).is(Items.ENDER_PEARL))) {
                    bestMobility = i;
                }
            } else if (LogicalRoleCatalog.isValidTerrainBlock(st)) {
                double sc = LogicalRoleCatalog.scoreTerrainBlockStack(st, i < 9);
                if (sc > blockSc) { blockSc = sc; bestBlock = i; }
            }

            // Default baseline scores for non-winner slots:
            // L2-transparent arrows score 2.0 so they yield hotbar cleanly to Bow/Axe/Tools!
            if (item instanceof ArrowItem && !(item instanceof TippedArrowItem)) {
                scores[i] = 2.0;
            } else if (HomesteadManager.isLowValueClutter(st)) {
                scores[i] = 1.0;
            } else {
                scores[i] = 8.0;
            }
        }

        if (bestFood < 0 && fallbackRawFood >= 0) bestFood = fallbackRawFood;
        // Continuous Situational Pressure Vector (replaces 3-regime switch + 42 magic scores with smooth UtilityCurves!)
        var ctrl = bot.getController();
        var tbb = ctrl.getTacticalBlackboard();
        long nowMs = System.currentTimeMillis();
        double nearestHostile = 999.0;
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (b.isHostile()) {
                nearestHostile = Math.min(nearestHostile, bot.position().distanceTo(b.predictedPos(nowMs)));
            }
        }
        double combatP = (ctrl.getActiveBehavior() == AgentController.ActiveBehavior.COMBAT
            || ctrl.getActiveBehavior() == AgentController.ActiveBehavior.FLEE
            || bot.hurtTime > 0 || ctrl.getBlackboard().explicitAttackUuid != null)
            ? 1.0
            : UtilityCurves.clamp01(UtilityCurves.linear(26.0 - nearestHostile, 0.0, 22.0)
                + (bot.serverLevel().isNight() ? 0.25 : 0.0));
        double darknessP = UtilityCurves.clamp01((underground ? 0.90 : 0.0) + (bot.serverLevel().isNight() ? 0.45 : 0.0));
        boolean activeProject = ctrl.getAutonomyEngine().hasActiveProject();
        AutonomyEngine.ProjectKind projKind = ctrl.getAutonomyEngine().getActiveProjectKind();
        boolean fishingActive = projKind == AutonomyEngine.ProjectKind.LEISURE_FISHING;
        boolean sleepActive = projKind == AutonomyEngine.ProjectKind.SLEEP_AT_HOMESTEAD;
        double workP = activeProject && !fishingActive && !sleepActive
            ? 0.90
            : UtilityCurves.clamp01((underground ? 0.60 : 0.20) + (1.0 - combatP) * 0.15);
        double fishingP = fishingActive ? 1.0 : (bot.isInWater() ? 0.20 : (1.0 - combatP) * (1.0 - workP) * 0.45);
        double lowHpP = UtilityCurves.linear(16.0 - bot.getHealth(), 0.0, 12.0);
        double calmP = UtilityCurves.clamp01(1.0 - combatP);

        // Assign continuous context-adaptive residency scores in [0, 100] to unique logical role winners
        if (bestSword >= 0) scores[bestSword] = 88.0 + 10.0 * combatP;
        if (bestCombatAxe >= 0) scores[bestCombatAxe] = 82.0 + 10.0 * combatP + 4.0 * workP;
        if (bestUtilityAxe >= 0 && bestUtilityAxe != bestCombatAxe) {
            // Separate UTILITY_AXE logical slot stays resident during work to protect combat-enchanted axes!
            scores[bestUtilityAxe] = 52.0 + 34.0 * workP * (1.0 - combatP * 0.5);
        }
        if (bestRanged >= 0) scores[bestRanged] = 78.0 + 17.0 * combatP + 6.0 * calmP * (1.0 - workP);
        if (bestWater >= 0) scores[bestWater] = 85.0 + 6.0 * Math.max(combatP, lowHpP);
        if (bestFood >= 0) scores[bestFood] = 84.0 + 6.0 * Math.max(combatP, lowHpP);
        if (bestGapple >= 0) scores[bestGapple] = 72.0 + 17.0 * Math.max(combatP, lowHpP);
        // TERRAIN_BLOCK first-class logical slot: stays resident underground, during work, and during combat!
        if (bestBlock >= 0) scores[bestBlock] = 76.0 + 14.0 * Math.max(workP, Math.max(darknessP * 0.85, combatP * 0.6));
        if (bestTrident >= 0) scores[bestTrident] = 60.0 + 24.0 * combatP;
        if (bestMobility >= 0) scores[bestMobility] = 52.0 + 30.0 * Math.max(combatP, lowHpP);
        if (bestTotem >= 0) scores[bestTotem] = 50.0 + 36.0 * Math.max(combatP, lowHpP);
        // Pickaxe stays >= 68 in all regimes so nighttime/combat pressure never evicts mining capability into L2!
        if (bestPick >= 0) scores[bestPick] = 68.0 + 25.0 * workP;
        if (bestTorch >= 0) scores[bestTorch] = 30.0 + 58.0 * Math.max(darknessP, workP * 0.85);
        if (bestRod >= 0) scores[bestRod] = 12.0 + 80.0 * fishingP;
        if (bestBoat >= 0) scores[bestBoat] = 24.0 + 38.0 * calmP * (1.0 - workP * 0.7);

        // Cache-miss demand fetch from WeaponArsenal overrides everything!
        if (demandFetchSlot >= 9 && demandFetchSlot < 36 && !inv.getItem(demandFetchSlot).isEmpty()) {
            scores[demandFetchSlot] = 105.0;
        }
        return scores;
    }

    private void applyQueuedSwaps(AgentPlayer bot, WeaponArsenal arsenal) {
        Inventory inv = bot.getInventory();
        for (SlotAction act : pendingBatch) {
            if (act.fromSlot < 0 || act.fromSlot >= 36) continue;
            ItemStack src = inv.getItem(act.fromSlot);
            if (src.isEmpty()) continue;

            if (act.toHotbarOrSpecial == 40) {
                ItemStack prevOff = bot.getOffhandItem().copy();
                bot.setItemSlot(EquipmentSlot.OFFHAND, src.copy());
                inv.setItem(act.fromSlot, prevOff);
            } else if (act.toHotbarOrSpecial >= 100) {
                var eqComp = src.get(DataComponents.EQUIPPABLE);
                if (eqComp != null && eqComp.slot().isArmor()) {
                    EquipmentSlot eq = eqComp.slot();
                    ItemStack cur = bot.getItemBySlot(eq);
                    if (TechTreePlanner.armorTierScore(src) > TechTreePlanner.armorTierScore(cur)) {
                        ItemStack prev = cur.copy();
                        bot.setItemSlot(eq, src.copyWithCount(1));
                        src.shrink(1);
                        if (src.isEmpty()) {
                            inv.setItem(act.fromSlot, prev);
                        } else if (!prev.isEmpty() && !inv.add(prev)) {
                            bot.drop(prev, false);
                        }
                        AgentTelemetryProbe.record("AUTONOMY", "EQUIP_ARMOR", 0L,
                            "slot=" + eq.getName() + " item=" + net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(bot.getItemBySlot(eq).getItem()).getPath());
                    }
                }
            } else if (act.toHotbarOrSpecial >= 0 && act.toHotbarOrSpecial < 9 && act.fromSlot != act.toHotbarOrSpecial) {
                ItemStack tmp = inv.getItem(act.toHotbarOrSpecial).copy();
                inv.setItem(act.toHotbarOrSpecial, src.copy());
                inv.setItem(act.fromSlot, tmp);
            }
        }
        if (executeRepair2x2OnFinish) {
            boolean repaired = TechTreePlanner.tryRepairDamagedPair2x2(bot);
            repair2x2Result = repaired ? 1 : -1;
            repair2x2Requested = false;
            executeRepair2x2OnFinish = false;
        }
        if (consolidateL2OnFinish) {
            consolidatePartialStacksInL2(inv);
            consolidateL2OnFinish = false;
        }
        arsenal.clearDemandFetchSlot();
        pendingBatch.clear();
    }

    private static boolean hasConsolidatablePartialStacksInL2(Inventory inv) {
        Map<String, Integer> partialSeen = new HashMap<>();
        for (int i = 9; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || st.getMaxStackSize() <= 1 || st.getCount() >= st.getMaxStackSize()) continue;
            String key = st.getItem().toString() + ":" + st.getComponents().hashCode();
            if (partialSeen.put(key, i) != null) return true;
        }
        return false;
    }

    /** Merges partial identical stacks inside L2 backpack (9..35) during calm GUI pauses to eliminate slot fragmentation. */
    private static void consolidatePartialStacksInL2(Inventory inv) {
        for (int i = 9; i < 36; i++) {
            ItemStack dst = inv.getItem(i);
            if (dst.isEmpty() || dst.getCount() >= dst.getMaxStackSize()) continue;
            for (int j = i + 1; j < 36 && dst.getCount() < dst.getMaxStackSize(); j++) {
                ItemStack src = inv.getItem(j);
                if (src.isEmpty() || !ItemStack.isSameItemSameComponents(dst, src)) continue;
                int move = Math.min(dst.getMaxStackSize() - dst.getCount(), src.getCount());
                if (move > 0) {
                    dst.grow(move);
                    src.shrink(move);
                    if (src.isEmpty()) inv.setItem(j, ItemStack.EMPTY);
                }
            }
        }
    }

    private interface Pred {
        boolean test(ItemStack st);
    }

    private static int findInAll(Inventory inv, Pred p) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && p.test(st)) return i;
        }
        return -1;
    }
}
