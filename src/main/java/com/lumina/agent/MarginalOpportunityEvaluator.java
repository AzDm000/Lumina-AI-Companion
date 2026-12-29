package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Zero-Magic-Number Common-Currency Marginal Opportunity Evaluator.
 *
 * <p>Replaces hard cliff gates ({@code hp < 12}, {@code invFullness >= 0.94}, task blocklists) with
 * continuous utility competition on {@code [0, 1]}:
 * <ol>
 *   <li><b>Kit-Reserve Plateau + Concave Marginal Decay</b>: equipment-tier materials (Diamond / Iron)
 *       retain full base value up to {@code kitDeficit + 1.5 * FULL_KIT_COST} (so {@code 1.5x} full set
 *       when fully geared, {@code 2.5x} full set when ungeared), decaying smoothly only beyond that buffer.</li>
 *   <li><b>Competitive Slot Displacement Cost ({@code C_slot})</b>: full bag never blindly rejects a Diamond;
 *       net value {@code max(0, V_marginal - V_cheapestEvictable)} naturally evicts a Bone to pick up a Diamond.</li>
 *   <li><b>Vulnerability x ActiveThreat Risk ({@code R_risk})</b>: low HP on a safe road ({@code threat = 0})
 *       still grabs a roadside Diamond, whereas low HP under active hostile pursuit suppresses detours.</li>
 *   <li><b>Mood/Leisure-Modulated Time Efficiency ({@code mu})</b>: reuses {@link CompanionDirector#getMoodWanderlust()}
 *       to widen detour tolerance when relaxed and anchor future rare-mob farming opportunities.</li>
 * </ol></p>
 */
public final class MarginalOpportunityEvaluator {

    /** Extensible opportunity taxonomy (anchors future rare-mob / loot opportunities on the same equation). */
    public enum OpportunityKind {
        EXPOSED_RESOURCE,
        GROUND_LOOT,
        RARE_ENTITY_OPPORTUNITY
    }

    /** Full survival armor (5+8+7+4=24) + core tools/weapons (sword 2 + pick 3 + axe 3 + shovel 1 = 9) = 33 raw items. */
    public static final double FULL_KIT_RAW_COST = 33.0;
    public static final double RESERVE_SET_MULTIPLIER = 1.5;

    public record OpportunityCandidate(
        OpportunityKind kind,
        BlockPos targetPos,
        String resourceKey,
        double utility,
        double netMarginalValue,
        double estimatedSeconds,
        int evictSlot
    ) {}

    public record SlotDisplacement(double displacementCost, int evictSlot) {
        public static final SlotDisplacement FREE = new SlotDisplacement(0.0, -1);
    }

    private MarginalOpportunityEvaluator() {}

    /**
     * Piecewise-smooth kit-reserve plateau + concave exponential decay:
     * - Plateau ceiling = {@code max(0, FULL_KIT_RAW_COST - equippedTierEquivalent) + 1.5 * FULL_KIT_RAW_COST}.
     *   -> Fully geared ({@code equippedTierEquivalent = 33}): plateau at {@code 1.5 * 33 = 49.5}.
     *   -> Ungeared ({@code equippedTierEquivalent = 0}): plateau at {@code 2.5 * 33 = 82.5}.
     * - Zero decay at or below plateau; smooth exponential decay beyond plateau.
     */
    public static double computeKitReserveMarginalValue(
        double baseValue,
        double knownStock,
        double equippedTierEquivalent
    ) {
        double clampedEquip = Math.max(0.0, Math.min(FULL_KIT_RAW_COST, equippedTierEquivalent));
        double kitDeficit = FULL_KIT_RAW_COST - clampedEquip;
        double plateauCeiling = kitDeficit + RESERVE_SET_MULTIPLIER * FULL_KIT_RAW_COST;
        double stock = Math.max(0.0, knownStock);
        if (stock <= plateauCeiling) {
            return UtilityCurves.clamp01(baseValue);
        }
        double excess = stock - plateauCeiling;
        double decayScale = 0.75 * FULL_KIT_RAW_COST;
        return UtilityCurves.clamp01(baseValue * Math.exp(-excess / decayScale));
    }

    /** Non-kit consumable/mineral plateau + exponential decay (Coal, Gold, Emerald, Redstone, Lapis). */
    public static double computeConsumableMarginalValue(
        double baseValue,
        double knownStock,
        double plateauStock,
        double decayScale
    ) {
        double stock = Math.max(0.0, knownStock);
        if (stock <= plateauStock) {
            return UtilityCurves.clamp01(baseValue);
        }
        return UtilityCurves.clamp01(baseValue * Math.exp(-(stock - plateauStock) / Math.max(1.0, decayScale)));
    }

    /**
     * Vulnerability x ActiveThreat Risk in {@code [0, 1]}:
     * Low HP alone on a completely safe road yields {@code risk ~= 0.0};
     * low HP combined with active hostile pursuit yields high risk.
     */
    public static double computeExpectedRisk(
        double hpRatio,
        double airRatio,
        boolean infiniteBreath,
        double activeThreat,
        boolean immediateLethalHazard
    ) {
        if (immediateLethalHazard) return 1.0;
        double hpVuln = UtilityCurves.logistic(hpRatio, 0.45, -7.0);
        double airVuln = infiniteBreath ? 0.0 : UtilityCurves.logistic(airRatio, 0.40, -8.0);
        double vulnerability = Math.max(hpVuln, airVuln);
        double threat = UtilityCurves.clamp01(activeThreat);
        // Active threat always carries baseline caution even at full HP, amplified sharply when vulnerable
        return UtilityCurves.clamp01(threat * (0.28 + 0.72 * vulnerability));
    }

    /**
     * Common-currency opportunity utility in {@code [0, 1]} modulated by continuous mood/leisure {@code mu in [0.35, 2.10]}.
     * Directly comparable against macro {@code currentTaskUtility} with mild hysteresis ({@code 1.04x}).
     */
    public static double computeOpportunityUtility(
        double resourceMarginalValue,
        double slotDisplacementCost,
        double totalDetourAndActionSec,
        double expectedRisk,
        double moodWanderlust
    ) {
        double netValue = UtilityCurves.clamp01(resourceMarginalValue - Math.max(0.0, slotDisplacementCost));
        if (netValue <= 0.02) return 0.0;

        // Higher mood/leisure mu widens acceptable detour time smoothly from ~5.5s to ~14.5s
        double leisureNorm = UtilityCurves.linear(moodWanderlust, 0.35, 2.10);
        double halfTimeSec = 5.5 + 9.0 * leisureNorm;
        double timeEfficiency = UtilityCurves.logistic(Math.max(0.0, totalDetourAndActionSec), halfTimeSec, -0.35);
        double safetyFactor = UtilityCurves.clamp01(1.0 - expectedRisk);
        return UtilityCurves.combine(netValue, timeEfficiency, safetyFactor);
    }

    public static boolean shouldTakeOpportunity(double opportunityUtility, double currentTaskUtility) {
        return opportunityUtility > Math.max(0.18, currentTaskUtility) * 1.04;
    }

    /** Computes competitive slot displacement cost across all 36 main slots. */
    public static SlotDisplacement computeSlotDisplacement(Inventory inv, Item expectedDropItem) {
        if (inv == null) return SlotDisplacement.FREE;
        // 1. Free if any empty slot or non-full matching stack exists
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) return SlotDisplacement.FREE;
            if (expectedDropItem != null && st.is(expectedDropItem) && st.getCount() < st.getMaxStackSize()) {
                return SlotDisplacement.FREE;
            }
        }
        // 2. Full bag -> find cheapest evictable slot (never evict essential weapons, tools, food, water, torches)
        int cheapestSlot = -1;
        double cheapestVal = 1.0;
        int cobbleStacks = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE)) cobbleStacks++;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            double v = estimateEvictableStackValue(st, cobbleStacks);
            if (v < cheapestVal) {
                cheapestVal = v;
                cheapestSlot = i;
            }
        }
        return cheapestSlot >= 0
            ? new SlotDisplacement(cheapestVal, cheapestSlot)
            : new SlotDisplacement(1.0, -1);
    }

    /** Continuous replacement value in {@code [0.05, 1.0]} for bag eviction competition (1.0 = protected non-evictable). */
    public static double estimateEvictableStackValue(ItemStack st, int totalCobbleStacks) {
        if (st == null || st.isEmpty()) return 0.0;
        var item = st.getItem();
        if (item instanceof SwordItem || item instanceof PickaxeItem || item instanceof AxeItem
            || item instanceof ShovelItem || item instanceof ArmorItem
            || st.is(Items.BOW) || st.is(Items.CROSSBOW) || st.is(Items.TRIDENT) || st.is(Items.SHIELD)
            || st.is(Items.WATER_BUCKET) || st.is(Items.TOTEM_OF_UNDYING)
            || st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE)
            || st.is(Items.TORCH) || st.is(Items.ENDER_PEARL) || st.isEnchanted()) {
            return 1.0; // Never evict core equipment or utility essentials
        }
        String id = BuiltInRegistries.ITEM.getKey(item).getPath();
        if (id.contains("diamond") || id.contains("netherite") || id.contains("emerald") || id.contains("ancient_debris")) {
            return 0.92;
        }
        if (id.contains("iron") || id.contains("gold") || id.contains("ender") || id.contains("blaze")) {
            return 0.56;
        }
        if (st.has(net.minecraft.core.component.DataComponents.FOOD) && !st.is(Items.ROTTEN_FLESH)
            && !st.is(Items.SPIDER_EYE) && !st.is(Items.POISONOUS_POTATO)) {
            return 0.65; // Preserve real food
        }
        if (st.is(Items.BONE) || st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE)
            || st.is(Items.POISONOUS_POTATO) || st.is(Items.WHEAT_SEEDS) || st.is(Items.BEETROOT_SEEDS)
            || st.is(Items.FEATHER) || st.is(Items.FLINT) || st.is(Items.STICK)
            || id.contains("flower") || id.contains("poppy") || id.contains("dandelion")
            || id.contains("sapling") || id.contains("rotten")) {
            return 0.08;
        }
        if (st.is(Items.DIRT) || st.is(Items.GRAVEL) || st.is(Items.SAND)
            || st.is(Items.ANDESITE) || st.is(Items.DIORITE) || st.is(Items.GRANITE) || st.is(Items.TUFF)
            || ((st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE)) && totalCobbleStacks >= 2)) {
            return 0.12;
        }
        if (st.is(Items.COAL) || st.is(Items.RAW_COPPER) || st.is(Items.REDSTONE) || st.is(Items.LAPIS_LAZULI)) {
            return 0.28;
        }
        return 0.35;
    }

    /** Computes equipped + carried kit raw-material equivalent in {@code [0, 33]} for tier {@code "diamond"} or {@code "iron"}. */
    public static double computeEquippedTierEquivalent(AgentPlayer bot, String tierPrefix) {
        if (bot == null) return 0.0;
        double total = 0.0;
        int tierRank = "diamond".equals(tierPrefix) ? 3 : 2; // netherite=4, diamond=3, iron=2

        total += armorRank(bot.getItemBySlot(EquipmentSlot.HEAD)) >= tierRank ? 5.0 : 0.0;
        total += armorRank(bot.getItemBySlot(EquipmentSlot.CHEST)) >= tierRank ? 8.0 : 0.0;
        total += armorRank(bot.getItemBySlot(EquipmentSlot.LEGS)) >= tierRank ? 7.0 : 0.0;
        total += armorRank(bot.getItemBySlot(EquipmentSlot.FEET)) >= tierRank ? 4.0 : 0.0;

        boolean hasSword = false, hasPick = false, hasAxe = false, hasShovel = false;
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            int r = toolRank(st);
            if (r < tierRank) continue;
            if (st.getItem() instanceof SwordItem) hasSword = true;
            else if (st.getItem() instanceof PickaxeItem) hasPick = true;
            else if (st.getItem() instanceof AxeItem) hasAxe = true;
            else if (st.getItem() instanceof ShovelItem) hasShovel = true;
        }
        if (hasSword) total += 2.0;
        if (hasPick) total += 3.0;
        if (hasAxe) total += 3.0;
        if (hasShovel) total += 1.0;
        return Math.min(FULL_KIT_RAW_COST, total);
    }

    private static int armorRank(ItemStack st) {
        if (st.isEmpty()) return 0;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("netherite_")) return 4;
        if (id.startsWith("diamond_")) return 3;
        if (id.startsWith("iron_")) return 2;
        return 1;
    }

    private static int toolRank(ItemStack st) {
        if (st.isEmpty()) return 0;
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        if (id.startsWith("netherite_")) return 4;
        if (id.startsWith("diamond_")) return 3;
        if (id.startsWith("iron_")) return 2;
        return 1;
    }

    /**
     * Scans immediate zero-X-Ray visual surroundings ({@code <= 6m}) for the highest-utility en-route
     * exposed mineral opportunity competing on common currency against {@code currentTaskUtility}.
     */
    @Nullable
    public static OpportunityCandidate findBestEnRouteOpportunity(
        ServerLevel level,
        AgentPlayer bot,
        HomesteadManager hm,
        double currentTaskUtility,
        @Nullable BlockPos excludePos
    ) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
        double moodMu = bot.getController().getCompanion().getMoodWanderlust();

        // Compute continuous ActiveThreat in [0, 1] from perceived hostiles + immediate lethal hazards
        long nowMs = System.currentTimeMillis();
        double nearestHostile = 999.0;
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (b.isHostile()) {
                nearestHostile = Math.min(nearestHostile, bot.position().distanceTo(b.predictedPos(nowMs)));
            }
        }
        double activeThreat = UtilityCurves.clamp01(
            UtilityCurves.linear(22.0 - nearestHostile, 0.0, 18.0) + (bot.hurtTime > 0 ? 0.55 : 0.0)
        );
        boolean immediateLethal = bot.isInLava() || bot.isInWall()
            || (bot.isEyeInFluid(FluidTags.WATER)
                && aquaProfile.needsEmergencySurface(
                    AquaticPhysics.estimateObservedDepthToBreath(wv.getVoxelGrid(), level, wv, bot.blockPosition())));
        double hpRatio = bot.getHealth() / Math.max(1.0, bot.getMaxHealth());
        double airRatio = (double) aquaProfile.airSupply() / Math.max(1, aquaProfile.maxAirSupply());
        double expectedRisk = computeExpectedRisk(hpRatio, airRatio, aquaProfile.infiniteBreath(), activeThreat, immediateLethal);
        if (expectedRisk >= 0.92) return null;

        Inventory inv = bot.getInventory();
        double diamondEquip = computeEquippedTierEquivalent(bot, "diamond");
        double ironEquip = computeEquippedTierEquivalent(bot, "iron");
        double diamondStock = TechTreePlanner.countCarried(inv, Items.DIAMOND) + hm.getBelievedItemCount(Items.DIAMOND);
        double ironStock = TechTreePlanner.countCarried(inv, Items.IRON_INGOT)
            + TechTreePlanner.countCarried(inv, Items.RAW_IRON)
            + TechTreePlanner.countCarried(inv, Items.IRON_ORE)
            + TechTreePlanner.countCarried(inv, Items.DEEPSLATE_IRON_ORE)
            + hm.getBelievedItemCount(Items.IRON_INGOT) + hm.getBelievedItemCount(Items.RAW_IRON);
        double coalStock = TechTreePlanner.countCarried(inv, Items.COAL) + hm.getBelievedItemCount(Items.COAL);
        double goldStock = TechTreePlanner.countCarried(inv, Items.GOLD_INGOT)
            + TechTreePlanner.countCarried(inv, Items.RAW_GOLD)
            + hm.getBelievedItemCount(Items.GOLD_INGOT) + hm.getBelievedItemCount(Items.RAW_GOLD);
        double emeraldStock = TechTreePlanner.countCarried(inv, Items.EMERALD) + hm.getBelievedItemCount(Items.EMERALD);

        BlockPos origin = bot.blockPosition();
        OpportunityCandidate best = null;
        int radius = 5;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                for (int dy = -2; dy <= 3; dy++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (excludePos != null && excludePos.equals(p)) continue;
                    BlockState st = level.getBlockState(p);
                    if (st.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    if (!id.endsWith("_ore") && !id.equals("ancient_debris")) continue;

                    double resMarginalVal;
                    Item dropItem;
                    if (id.contains("diamond") || id.equals("ancient_debris")) {
                        resMarginalVal = computeKitReserveMarginalValue(0.96, diamondStock, diamondEquip);
                        dropItem = Items.DIAMOND;
                    } else if (id.contains("emerald")) {
                        resMarginalVal = computeConsumableMarginalValue(0.84, emeraldStock, 48.0, 48.0);
                        dropItem = Items.EMERALD;
                    } else if (id.contains("iron")) {
                        resMarginalVal = computeKitReserveMarginalValue(0.76, ironStock, ironEquip);
                        dropItem = Items.RAW_IRON;
                    } else if (id.contains("gold")) {
                        resMarginalVal = computeConsumableMarginalValue(0.70, goldStock, 32.0, 32.0);
                        dropItem = Items.RAW_GOLD;
                    } else if (id.contains("coal")) {
                        resMarginalVal = computeConsumableMarginalValue(0.56, coalStock, 24.0, 28.0);
                        dropItem = Items.COAL;
                    } else {
                        continue; // Copper/Redstone/Lapis not urgent enough unless explicitly demanded
                    }

                    if (resMarginalVal <= 0.15) continue;

                    // Zero X-Ray exposure & visibility check
                    boolean dryExposed = isExposedToDryAir(level, p);
                    boolean waterExposed = !dryExposed && isExposedToWater(level, p);
                    if (!dryExposed && !waterExposed) continue;
                    if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                        && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                        continue;
                    }
                    if (!CompatBridge.canEditClaim(bot, p)) continue;
                    if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, p, st)) continue;
                    if (wv.sampleAnthropicPotential(level, p) >= 0.22) continue;
                    if (hm.isOwnedBlockPos(p)) continue;

                    MovementPhysics.MiningOption toolOpt = MovementPhysics.evaluateBestMiningTool(bot, level, p, st);
                    if (!toolOpt.willDrop() || toolOpt.mineTicks() > 160) continue;

                    double dist = Math.sqrt(p.distSqr(origin));
                    int mineTicks = toolOpt.mineTicks();
                    if (waterExposed) {
                        mineTicks = AquaticPhysics.predictMiningTicksInContext(bot, level, p, st, aquaProfile, true, false);
                        double depthToBreath = AquaticPhysics.estimateObservedDepthToBreath(wv.getVoxelGrid(), level, wv, p);
                        if (!AquaticPhysics.canSafelyExecuteUnderwater(aquaProfile, dist, mineTicks, depthToBreath)) {
                            continue;
                        }
                    }

                    SlotDisplacement disp = computeSlotDisplacement(inv, dropItem);
                    double totalSec = (dist * 0.45) + (mineTicks / 20.0) + 0.6;
                    double uOpp = computeOpportunityUtility(resMarginalVal, disp.displacementCost(), totalSec, expectedRisk, moodMu);
                    if (!shouldTakeOpportunity(uOpp, currentTaskUtility)) continue;

                    if (best == null || uOpp > best.utility()) {
                        double netV = Math.max(0.0, resMarginalVal - disp.displacementCost());
                        best = new OpportunityCandidate(
                            OpportunityKind.EXPOSED_RESOURCE, p.immutable(), id, uOpp, netV, totalSec, disp.evictSlot()
                        );
                    }
                }
            }
        }
        return best;
    }

    private static boolean isExposedToDryAir(ServerLevel level, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos nb = pos.relative(d);
            BlockState adj = level.getBlockState(nb);
            if (adj.getFluidState().is(FluidTags.WATER) || adj.getFluidState().is(FluidTags.LAVA)) continue;
            if (adj.isAir() || adj.getCollisionShape(level, nb).isEmpty()) return true;
        }
        return false;
    }

    private static boolean isExposedToWater(ServerLevel level, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos nb = pos.relative(d);
            BlockState adj = level.getBlockState(nb);
            if (adj.getFluidState().is(FluidTags.WATER) && adj.getCollisionShape(level, nb).isEmpty()) return true;
        }
        return false;
    }
}
