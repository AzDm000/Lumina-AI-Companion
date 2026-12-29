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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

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

    /** Computes competitive slot displacement cost across all 36 main slots using optional dual shadow prices. */
    public static SlotDisplacement computeSlotDisplacement(Inventory inv, Item expectedDropItem) {
        return computeSlotDisplacement(inv, expectedDropItem, null);
    }

    public static SlotDisplacement computeSlotDisplacement(
        Inventory inv, Item expectedDropItem, @Nullable ResourceShadowPricing.PriceVector prices
    ) {
        if (inv == null) return SlotDisplacement.FREE;
        // 1. Free if any empty slot or non-full matching stack exists
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) return SlotDisplacement.FREE;
            if (expectedDropItem != null && st.is(expectedDropItem) && st.getCount() < st.getMaxStackSize()) {
                return SlotDisplacement.FREE;
            }
        }
        // 2. Full bag -> find cheapest evictable slot (shadow-priced retention naturally protects last escape blocks!)
        int cheapestSlot = -1;
        double cheapestVal = 1.0;
        int cobbleStacks = 0;
        if (prices == null) {
            for (int i = 0; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if (ResourceShadowPricing.isScaffoldBlock(st)) cobbleStacks++;
            }
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            double v = prices != null ? prices.retentionValueForEviction(st) : estimateEvictableStackValue(st, cobbleStacks);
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
        if ((st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE)) && totalCobbleStacks <= 1) {
            return 1.0; // Protect final escape/pillar scaffold block stack!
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
     * Scans zero-X-Ray observed surroundings ({@code <= 7m}, {@code dy in [-4, 5]}) using column sky cache &
     * {@link SubjectiveWorldView} (zero per-voxel {@code level.clip()}!), dual {@link ResourceShadowPricing},
     * reachable threat {@code R_eff(e)}, and visible ore-vein cluster amortization.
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

        // Compute continuous reachable ActiveThreat in [0, 1] using R_eff(e) so trapped/walled mobs never suppress mining!
        long nowMs = System.currentTimeMillis();
        double maxEffectiveThreat = 0.0;
        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.isHostile()) continue;
            double dist = bot.position().distanceTo(b.predictedPos(nowMs));
            if (dist > 22.0) continue;
            double rEff = TacticalBlackboard.computeEffectiveThreatReachability(bot, b, nowMs);
            double proxThreat = UtilityCurves.linear(22.0 - dist, 0.0, 18.0) * rEff;
            maxEffectiveThreat = Math.max(maxEffectiveThreat, proxThreat);
        }
        double activeThreat = UtilityCurves.clamp01(maxEffectiveThreat + (bot.hurtTime > 0 ? 0.55 : 0.0));
        boolean immediateLethal = bot.isInLava() || bot.isInWall()
            || (bot.isEyeInFluid(FluidTags.WATER)
                && aquaProfile.needsEmergencySurface(
                    AquaticPhysics.estimateObservedDepthToBreath(wv.getVoxelGrid(), level, wv, bot.blockPosition())));
        double hpRatio = bot.getHealth() / Math.max(1.0, bot.getMaxHealth());
        double airRatio = (double) aquaProfile.airSupply() / Math.max(1, aquaProfile.maxAirSupply());
        double expectedRisk = computeExpectedRisk(hpRatio, airRatio, aquaProfile.infiniteBreath(), activeThreat, immediateLethal);
        if (expectedRisk >= 0.92) return null;

        Inventory inv = bot.getInventory();
        int pendingSmelt = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && (s.is(Items.RAW_IRON) || s.is(Items.RAW_GOLD) || s.is(Items.IRON_ORE)
                || s.is(Items.DEEPSLATE_IRON_ORE) || FoodProvisioner.isRawCookable(level, s))) {
                pendingSmelt += s.getCount();
            }
        }
        ResourceShadowPricing.Context priceCtx = ResourceShadowPricing.buildContextForBot(bot, hm, pendingSmelt);
        ResourceShadowPricing.PriceVector prices = ResourceShadowPricing.evaluate(bot, hm, priceCtx);

        BlockPos origin = bot.blockPosition();
        int cx = origin.getX();
        int cy = origin.getY();
        int cz = origin.getZ();
        OpportunityCandidate best = null;
        int radius = 7;
        int rSq = radius * radius;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();

        for (int dx = -radius; dx <= radius; dx++) {
            int wx = cx + dx;
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz > rSq) continue;
                int wz = cz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int colSkyY = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                for (int dy = -4; dy <= 5; dy++) {
                    int wy = cy + dy;
                    // Gate 1 (O(1), zero raycast, zero X-Ray): must be inside SubjectiveWorldView known cache or open sky!
                    if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;

                    mp.set(wx, wy, wz);
                    if (excludePos != null && excludePos.equals(mp)) continue;
                    BlockState st = wv.getBelievedState(level, mp);
                    if (st.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    if (!id.endsWith("_ore") && !id.equals("ancient_debris")) continue;

                    double resMarginalVal = prices.acquisitionValueForOreKey(id);
                    if (resMarginalVal <= 0.15) continue;

                    Item dropItem;
                    if (id.contains("diamond") || id.equals("ancient_debris")) dropItem = Items.DIAMOND;
                    else if (id.contains("emerald")) dropItem = Items.EMERALD;
                    else if (id.contains("iron")) dropItem = Items.RAW_IRON;
                    else if (id.contains("gold")) dropItem = Items.RAW_GOLD;
                    else if (id.contains("coal")) dropItem = Items.COAL;
                    else continue;

                    // Gate 2 (Zero X-Ray exposure via SubjectiveWorldView believed state)
                    boolean dryExposed = isExposedToDryAir(level, wv, mp, nb);
                    boolean waterExposed = !dryExposed && isExposedToWater(level, wv, mp, nb);
                    if (!dryExposed && !waterExposed) continue;
                    if (!CompatBridge.canEditClaim(bot, mp)) continue;
                    if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, mp, st)) continue;
                    if (wv.sampleAnthropicPotential(level, mp) >= 0.22) continue;
                    if (hm.isOwnedBlockPos(mp)) continue;

                    MovementPhysics.MiningOption toolOpt = MovementPhysics.evaluateBestMiningTool(bot, level, mp, st);
                    if (!toolOpt.willDrop() || toolOpt.mineTicks() > 160) continue;

                    double dist = Math.sqrt(mp.distSqr(origin));
                    int mineTicks = toolOpt.mineTicks();
                    if (waterExposed) {
                        mineTicks = AquaticPhysics.predictMiningTicksInContext(bot, level, mp, st, aquaProfile, true, false);
                        double depthToBreath = AquaticPhysics.estimateObservedDepthToBreath(wv.getVoxelGrid(), level, wv, mp);
                        if (!AquaticPhysics.canSafelyExecuteUnderwater(aquaProfile, dist, mineTicks, depthToBreath)) {
                            continue;
                        }
                    }

                    // Visible Ore-Vein Cluster Amortization (MVT patch value): amortize walk-over & pillar cost across visible vein!
                    int reqPillars = estimateRequiredPillarBlocks(wy, bot.getY(), MovementPhysics.entityEyeHeight());
                    if (reqPillars > 0 && LogicalRoleCatalog.countEffectiveScaffoldBlocks(inv) < reqPillars + 2) {
                        continue; // Cannot safely pillar up to this elevated ore without carried scaffold blocks
                    }
                    int visibleVeinSize = countAdjacentVisibleOreCluster(level, wv, mp, st.getBlock(), 8);
                    double pillarSec = computePillarDetourSeconds(
                        reqPillars, prices.shadowPrice(ResourceShadowPricing.Capability.TERRAIN_SCAFFOLD)
                    );
                    double amortizedApproachSec = (dist * 0.45 + pillarSec) / Math.sqrt(visibleVeinSize);
                    double totalSec = amortizedApproachSec + (mineTicks / 20.0) + 0.45;
                    double clusterBoostedVal = UtilityCurves.clamp01(resMarginalVal + Math.min(0.08, (visibleVeinSize - 1) * 0.02));

                    SlotDisplacement disp = computeSlotDisplacement(inv, dropItem, prices);
                    double uOpp = computeOpportunityUtility(clusterBoostedVal, disp.displacementCost(), totalSec, expectedRisk, moodMu);
                    if (!shouldTakeOpportunity(uOpp, currentTaskUtility)) continue;

                    if (best == null || uOpp > best.utility()) {
                        double netV = Math.max(0.0, clusterBoostedVal - disp.displacementCost());
                        best = new OpportunityCandidate(
                            OpportunityKind.EXPOSED_RESOURCE, mp.immutable(), id, uOpp, netV, totalSec, disp.evictSlot()
                        );
                    }
                }
            }
        }
        return best;
    }

    /** Minimum pillar blocks needed to bring eye level within comfortable 3.2m reach of an elevated ore block. */
    static int estimateRequiredPillarBlocks(int oreY, double botFootY, double eyeHeight) {
        double verticalExcess = oreY - (botFootY + eyeHeight + 3.2);
        return verticalExcess > 0.0 ? (int) Math.ceil(verticalExcess) : 0;
    }

    /** Pillar climb detour time-cost coupling vertical blocks with TERRAIN_SCAFFOLD dual shadow price. */
    static double computePillarDetourSeconds(int requiredPillarBlocks, double scaffoldShadowPrice) {
        if (requiredPillarBlocks <= 0) return 0.0;
        return requiredPillarBlocks * (0.85 + 0.65 * UtilityCurves.clamp01(scaffoldShadowPrice));
    }

    /** Counts connected known-visible blocks of the same ore type (capped at {@code maxCount}, strictly zero X-Ray). */
    private static int countAdjacentVisibleOreCluster(
        ServerLevel level, SubjectiveWorldView wv, BlockPos seed, Block targetBlock, int maxCount
    ) {
        Set<Long> visited = new HashSet<>(16);
        ArrayDeque<BlockPos> queue = new ArrayDeque<>(12);
        BlockPos start = seed.immutable();
        visited.add(start.asLong());
        queue.add(start);
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        int count = 0;

        while (!queue.isEmpty() && count < maxCount) {
            BlockPos cur = queue.poll();
            count++;
            for (Direction d : Direction.values()) {
                BlockPos next = cur.relative(d);
                long key = next.asLong();
                if (!visited.add(key)) continue;
                if (!wv.isKnownInCache(next.getX(), next.getY(), next.getZ())) continue;
                BlockState ns = wv.getBelievedState(level, next);
                if (ns.getBlock() == targetBlock && (isExposedToDryAir(level, wv, next, nb) || isExposedToWater(level, wv, next, nb))) {
                    queue.add(next);
                }
            }
        }
        return Math.max(1, count);
    }

    private static boolean isExposedToDryAir(ServerLevel level, SubjectiveWorldView wv, BlockPos pos, BlockPos.MutableBlockPos nb) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        for (Direction d : Direction.values()) {
            nb.set(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
            BlockState adj = wv.getBelievedState(level, nb);
            if (adj.getFluidState().is(FluidTags.WATER) || adj.getFluidState().is(FluidTags.LAVA)) continue;
            if (adj.isAir() || adj.getCollisionShape(level, nb).isEmpty()) return true;
        }
        return false;
    }

    private static boolean isExposedToWater(ServerLevel level, SubjectiveWorldView wv, BlockPos pos, BlockPos.MutableBlockPos nb) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        for (Direction d : Direction.values()) {
            nb.set(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
            BlockState adj = wv.getBelievedState(level, nb);
            if (adj.getFluidState().is(FluidTags.WATER) && adj.getCollisionShape(level, nb).isEmpty()) return true;
        }
        return false;
    }
}
