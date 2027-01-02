package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EconomicsAndResourceInvariantsTest {

    @BeforeAll
    static void bootstrapRegistry() {
        TestWorldFixtures.bootstrapRegistry();
    }

    @Test
    void shadowPricingFuelSubstitutionEscapeProtectionAndTopologyBackboneInvariants() {
        // 1A. Wood saturated + Coal scarce underground -> Planks must have LOWER burn opportunity cost than Coal!
        var ctxDarkCave = new ResourceShadowPricing.Context(true, 25, 0, 120.0, 8, 12.0, 0.0);
        var woodRichCoalScarce = new ResourceShadowPricing.SupplySnapshot(
            0, 3, 40, // 0 torches, 3 carried coal, 40 home coal (120m away -> heavily discounted!)
            24, 64, 8, 64, // abundant wood (160+ plank-eq!)
            32, 4, 0, 0, 0, 0, 0
        );
        var pWoodRich = ResourceShadowPricing.solve(woodRichCoalScarce, ctxDarkCave);
        var plankStack = new net.minecraft.world.item.ItemStack(Items.OAK_PLANKS, 16);
        var coalStack = new net.minecraft.world.item.ItemStack(Items.COAL, 3);
        double plankCostRich = pWoodRich.burnOpportunityCostPerTick(plankStack, 300);
        double coalCostRich = pWoodRich.burnOpportunityCostPerTick(coalStack, 1600);
        assertTrue(plankCostRich < coalCostRich,
            "When wood is saturated and coal is scarce in dark cave, burning planks (" + plankCostRich
                + ") must beat burning coal (" + coalCostRich + ")");

        // Verify thermodynamic loader actually picks Planks and preserves Coal!
        var invWoodRich = new java.util.ArrayList<>(List.of(coalStack.copy(), plankStack.copy()));
        net.minecraft.world.item.ItemStack[] slot1A = { net.minecraft.world.item.ItemStack.EMPTY };
        TechTreePlanner.topUpFurnaceFuelThermodynamic(
            4, slot1A, 0, invWoodRich,
            st -> st.is(Items.COAL) ? 1600 : 300,
            st -> false,
            st -> pWoodRich.burnOpportunityCostPerTick(st, st.is(Items.COAL) ? 1600 : 300)
        );
        assertTrue(slot1A[0].is(Items.OAK_PLANKS), "Furnace must burn Planks and preserve scarce Coal for torches");

        // 1B. Wood scarce + Torches/Lighting saturated -> Coal must have MUCH LOWER burn opportunity cost than Planks!
        var woodScarceCoalRich = new ResourceShadowPricing.SupplySnapshot(
            36, 16, 0, // 36 torches (lighting saturated!) + 16 coal
            1, 4, 2, 0, // scarce wood (only 9 plank-eq!)
            64, 4, 0, 0, 0, 0, 0
        );
        var pWoodScarce = ResourceShadowPricing.solve(woodScarceCoalRich, ctxDarkCave);
        double plankCostScarce = pWoodScarce.burnOpportunityCostPerTick(plankStack, 300);
        double coalCostScarce = pWoodScarce.burnOpportunityCostPerTick(coalStack, 1600);
        assertTrue(coalCostScarce < plankCostScarce * 0.25,
            "When wood is scarce and lighting is saturated, burning coal (" + coalCostScarce
                + ") must strongly beat burning planks (" + plankCostScarce + ")");

        var invWoodScarce = new java.util.ArrayList<>(List.of(plankStack.copy(), coalStack.copy()));
        net.minecraft.world.item.ItemStack[] slot1B = { net.minecraft.world.item.ItemStack.EMPTY };
        TechTreePlanner.topUpFurnaceFuelThermodynamic(
            4, slot1B, 0, invWoodScarce,
            st -> st.is(Items.COAL) ? 1600 : 300,
            st -> false,
            st -> pWoodScarce.burnOpportunityCostPerTick(st, st.is(Items.COAL) ? 1600 : 300)
        );
        assertTrue(slot1B[0].is(Items.COAL), "Furnace must burn Coal and save scarce Wood for crafting");

        // 2. Dark-cave coal surge + spatial home-chest discount
        assertTrue(pWoodRich.acquisitionValueForOreKey("coal_ore") > 0.80,
            "Zero torches underground 120m from home must boost coal value > 0.80 (got "
                + pWoodRich.acquisitionValueForOreKey("coal_ore") + ")");

        // 3. Emergent escape scaffold protection (protects final cobble stack underground; evicts surplus on surface!)
        var cobble32 = new net.minecraft.world.item.ItemStack(Items.COBBLESTONE, 32);
        assertEquals(1.0, pWoodRich.retentionValueForEviction(cobble32), 1e-6,
            "Underground with only 32 scaffold blocks (below target 61), cobble stack must be protected (1.0)");
        var surfaceRich = ResourceShadowPricing.solve(
            new ResourceShadowPricing.SupplySnapshot(16, 16, 0, 16, 32, 8, 0, 256, 20, 0, 0, 0, 0, 0),
            new ResourceShadowPricing.Context(false, 0, 15, 10.0, 0, 20.0, 0.0)
        );
        assertTrue(surfaceRich.retentionValueForEviction(new net.minecraft.world.item.ItemStack(Items.COBBLESTONE, 64)) < 0.20,
            "On surface with 4 stacks of cobble, surplus cobble must be cheaply evictable");

        // 4. CaveTopologyGraph: asymmetric directed costs, directed markEdgeFailed, drop-off link, & Homing Backbone Pinning!
        double costUp = CaveTopologyGraph.computeDirectedEdgeCost(new BlockPos(0, 40, 0), new BlockPos(0, 48, 0), false);
        double costDown = CaveTopologyGraph.computeDirectedEdgeCost(new BlockPos(0, 48, 0), new BlockPos(0, 40, 0), false);
        assertTrue(costUp > costDown * 2.0, "Climbing +8 blocks (" + costUp + ") must cost >2x dropping -8 (" + costDown + ")");

        CaveTopologyGraph graph = new CaveTopologyGraph();
        long t = 10_000L;
        // Build a 4-node backbone from surface sky exit (0,64,0) down to deep cave (30,44,0)
        graph.observePosition(new BlockPos(0, 64, 0), true, 0, 0f, false, t);
        graph.observePosition(new BlockPos(10, 58, 0), false, 0, 0f, false, t + 100);
        graph.observePosition(new BlockPos(20, 51, 0), false, 0, 0f, false, t + 200);
        BlockPos deepPos = new BlockPos(30, 44, 0);
        graph.observePosition(deepPos, false, 12, 0f, false, t + 300);

        // Directed markEdgeFailed(20->30) must NOT sever the reverse homing route (30->20->10->0)!
        graph.markEdgeFailed(new BlockPos(20, 51, 0), deepPos, 120_000L, t + 400);
        assertFalse(graph.findRouteToNearestSkyAccess(deepPos, t + 500).isEmpty(),
            "Directed outbound failure must NOT block return-to-sky homing edge!");

        // Fill graph beyond MAX_NODES with exhausted distant leaf nodes -> Homing Backbone MUST survive eviction!
        for (int i = 0; i < CaveTopologyGraph.MAX_NODES + 20; i++) {
            int lx = 200 + (i % 40) * 10;
            int lz = 200 + (i / 40) * 10;
            graph.observePosition(new BlockPos(lx, 44, lz), false, 0, 0f, false, t + 1000 + i);
            // Re-anchor activeNodeId at deepPos right before eviction threshold
            if (i == CaveTopologyGraph.MAX_NODES - 10) {
                graph.observePosition(deepPos, false, 12, 0f, false, t + 50_000);
            }
        }
        graph.observePosition(deepPos, false, 12, 0f, false, t + 100_000);
        assertFalse(graph.findRouteToNearestSkyAccess(deepPos, t + 100_100).isEmpty(),
            "Homing Backbone Pinning must preserve sky-access connectivity even after MAX_NODES eviction!");

        // Deep ravine drop (dy = -20) must still link back to rim instead of stranding in an island
        CaveTopologyGraph dropGraph = new CaveTopologyGraph();
        dropGraph.observePosition(new BlockPos(0, 64, 0), true, 0, 0f, false, t);
        dropGraph.observePosition(new BlockPos(2, 44, 0), false, 8, 0f, false, t + 500);
        CaveTopologyGraph.HomingEstimate dropHoming = dropGraph.estimateHomingCost(new BlockPos(2, 44, 0), t + 600);
        assertTrue(dropHoming.reachable(), "20-block ravine drop must remain linked to rim");
        assertTrue(dropHoming.estimatedMutationDurability() > 30.0,
            "Climbing back up a 20-block sheer drop must account for pillar/stair mutation durability");

        // 5. Topology-coupled & deepslate-aware extraction return pressure
        double pOpenCave = AutonomyEngine.computeSubterraneanExtractionReturnPressure(30, 30, 34, 0.0);
        double pSealedStone = AutonomyEngine.computeSubterraneanExtractionReturnPressure(30, 30, 34, Double.POSITIVE_INFINITY);
        double pSealedDeepslate = AutonomyEngine.computeSubterraneanExtractionReturnPressure(60, 30, -30, Double.POSITIVE_INFINITY);
        double pSealedShallow = AutonomyEngine.computeSubterraneanExtractionReturnPressure(60, 30, 34, Double.POSITIVE_INFINITY);
        assertEquals(0.0, pOpenCave, 1e-6, "Walkable open cave exit (homingMut=0) must NOT trigger premature durability retreat");
        assertTrue(pSealedStone >= 0.85, "Sealed depth=30 shaft with 30 durability must trigger proactive return");
        assertTrue(pSealedDeepslate > pSealedShallow,
            "Deepslate layer (y=-30) must apply higher tortuosity reserve than shallow stone (y=34)");
    }

    @Test
    void naturalCaveScalePriorConnectedComponentAndCommuteFrictionCoexistenceInvariants() {
        // 1. Connected-component G_cave: large natural cavern gets high prior; distant tiny pit stays isolated & low!
        CaveTopologyGraph g = new CaveTopologyGraph();
        long t = 20_000L;
        g.observePosition(new BlockPos(0, 64, 0), true, 0, 0f, false, t);
        for (int i = 1; i <= 10; i++) {
            g.observePosition(new BlockPos(i * 8, 42, 0), false, 6, 0f, false, t + i * 100);
        }
        // Separate tiny pit 250m away
        BlockPos tinyPit = new BlockPos(250, 50, 250);
        g.observePosition(tinyPit, false, 1, 0f, false, t + 5000);

        double gSurface = g.computeObservedCaveScalePrior(new BlockPos(0, 64, 0), false, t + 6000);
        double gLargeCavern = g.computeObservedCaveScalePrior(new BlockPos(40, 42, 0), true, t + 6000);
        double gTinyPit = g.computeObservedCaveScalePrior(tinyPit, true, t + 6000);
        assertEquals(0.0, gSurface, 1e-6, "Surface must have G_cave = 0");
        assertTrue(gLargeCavern > 0.65, "Large connected cavern (10 nodes, 60 frontiers) must yield high G_cave (" + gLargeCavern + ")");
        assertTrue(gTinyPit < 0.12, "Distant tiny 1-node pit must NOT be polluted by old cavern (" + gTinyPit + ")");

        // 2. Unified C_commute: surface prefers home furnace & dusk sleep; deep cave prefers field furnace & stays mining!
        double cSurface = TechTreePlanner.computeTotalCommuteFriction(1.4, false, 0.0, 0.0);
        double cDeepCave = TechTreePlanner.computeTotalCommuteFriction(1.8, true, 22.0, 45.0);
        assertTrue(cSurface <= 3.8, "Surface 40m commute (" + cSurface + ") should prefer home furnace");
        assertTrue(cDeepCave > 3.8, "Deep cave (depth=22, homing=45) commute (" + cDeepCave + ") must prefer field furnace");

        double uSleepSurface = 0.64 * AutonomyEngine.computeCommuteDiscountFactor(cSurface);
        double uSleepDeepCave = 0.64 * AutonomyEngine.computeCommuteDiscountFactor(cDeepCave);
        assertTrue(uSleepSurface > 0.48, "Surface dusk sleep stays high priority (" + uSleepSurface + ")");
        assertTrue(uSleepDeepCave < 0.28, "Deep cave dusk sleep yields smoothly to cavern mining (" + uSleepDeepCave + ")");

        // 3. MVT effective cave demand & elastic batch iron horizon
        double effDemandInBigCave = AutonomyEngine.computeEffectiveCaveMiningDemand(0.08, gLargeCavern);
        assertTrue(effDemandInBigCave > 0.42, "Large natural cavern must keep cave mining attractive even when kit deficit is low (" + effDemandInBigCave + ")");
        assertEquals(8, AutonomyEngine.computeCaveExpeditionIronTarget(0.0));
        assertTrue(AutonomyEngine.computeCaveExpeditionIronTarget(gLargeCavern) >= 16,
            "Large natural cavern must expand single-trip iron batch target before returning home");
    }

    @Test
    void oreValueConservationFieldSmeltPersistenceAndDagFairnessInvariants() throws Exception {
        // 1. Ore Value-Conservation Invariant: tier-gated valuable ores MUST require willDrop=true
        var stonePickNoDrop = new MovementPhysics.MiningOption(4, 75, false);
        var ironPickDrops = new MovementPhysics.MiningOption(4, 38, true);
        assertFalse(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.DIAMOND_ORE.defaultBlockState(), stonePickNoDrop),
            "Stone pickaxe (willDrop=false) must NEVER break diamond_ore");
        assertFalse(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(), new MovementPhysics.MiningOption(4, 113, false)),
            "Stone pickaxe (willDrop=false) must NEVER break deepslate_diamond_ore");
        assertFalse(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.GOLD_ORE.defaultBlockState(), stonePickNoDrop),
            "Stone pickaxe (willDrop=false) must NEVER break gold_ore");
        assertFalse(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.IRON_ORE.defaultBlockState(), new MovementPhysics.MiningOption(4, 90, false)),
            "Wooden pickaxe/barehand (willDrop=false) must NEVER break iron_ore");
        assertTrue(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.DIAMOND_ORE.defaultBlockState(), ironPickDrops),
            "Iron pickaxe (willDrop=true) must be allowed to mine diamond_ore");
        assertTrue(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.IRON_ORE.defaultBlockState(), new MovementPhysics.MiningOption(4, 34, true)),
            "Stone pickaxe (willDrop=true) must be allowed to mine iron_ore");
        assertTrue(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.STONE.defaultBlockState(), new MovementPhysics.MiningOption(0, 150, false)),
            "Non-valuable stone must remain breakable for emergency escape even without optimal tool");
        assertTrue(MovementPhysics.canSafelyBreakWithoutDestroyingOre(Blocks.GLOWSTONE.defaultBlockState(), new MovementPhysics.MiningOption(0, 15, false)),
            "Glowstone (does not requireCorrectToolForDrops) must remain harvestable without Silk Touch");

        // 2. Field-Furnace In-Transit Conservation (works even without homestead & mid-session before fuel loads!)
        WorldBeliefStore beliefStore = new WorldBeliefStore(null);
        BlockPos fieldFurnace = new BlockPos(-28, -31, 240);
        long now = System.currentTimeMillis();
        beliefStore.syncFieldFurnaceCounts("minecraft:overworld", fieldFurnace, Map.of("raw_iron", 9), false, now);

        WorldBeliefStore.SmeltTransitSummary pending = beliefStore.inspectPendingSmelt(Items.IRON_INGOT, List.of(Items.RAW_IRON));
        assertEquals(9, pending.rawInputCount(),
            "Field furnace raw_iron loaded in Op 2 must immediately be visible in inspectPendingSmelt across ticks");
        assertEquals(9, pending.totalAvailableOrPending());

        double adjacentFieldCost = WorldBeliefStore.computeFieldSmeltAccessCost(1.5, 0.0, 0.0);
        assertTrue(adjacentFieldCost < 1.2 && adjacentFieldCost < 2.0,
            "Active adjacent field furnace access cost (" + adjacentFieldCost + ") must beat fresh smelt (2.0) and mining (6.6)");

        // Breaking/reclaiming the field furnace immediately clears its in-transit belief
        beliefStore.onObservedBlockMutated(fieldFurnace, Blocks.AIR.defaultBlockState());
        assertEquals(0, beliefStore.inspectPendingSmelt(Items.IRON_INGOT, List.of(Items.RAW_IRON)).totalAvailableOrPending(),
            "Broken/reclaimed field furnace must clear its in-transit belief immediately");

        // 3. Fair DAG L3-vs-Local Competition (no unconditional L3 short-circuit from deep caves)
        var l3DeepCave = new TechTreePlanner.PlanStep(
            TechTreePlanner.StepKind.WITHDRAW_L3_CHEST, null, null, Items.IRON_INGOT, 3, null, 16.4
        );
        var localSmelt = new TechTreePlanner.PlanStep(
            TechTreePlanner.StepKind.SMELT_IN_FURNACE, null, null, Items.IRON_INGOT, 3, null, 2.0
        );
        assertSame(localSmelt, TechTreePlanner.chooseCheaperPlanStep(l3DeepCave, localSmelt),
            "Deep underground, local smelting (2.0) must beat hiking 150m home for L3 chest (16.4)");

        var l3NearHome = new TechTreePlanner.PlanStep(
            TechTreePlanner.StepKind.WITHDRAW_L3_CHEST, null, null, Items.IRON_INGOT, 3, null, 2.4
        );
        var localMine = new TechTreePlanner.PlanStep(
            TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, null, null, Items.RAW_IRON, 3, TechTreePlanner.MineResource.IRON, 6.6
        );
        assertSame(l3NearHome, TechTreePlanner.chooseCheaperPlanStep(l3NearHome, localMine),
            "Near home on surface, L3 chest withdrawal (2.4) must beat cave mining (6.6)");

        // 4. Decoupled Self-Placed Identity survives MAX_AGE_MS cleanup expiry and restarts
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory("lumina_ephemeral_self_id_");
        try {
            java.nio.file.Path ephFile = tmpDir.resolve("ephemeral_blocks.json");
            java.nio.file.Path selfFile = tmpDir.resolve("self_placed_blocks.json");
            BlockPos oldPillarPos = new BlockPos(-29, -21, 232);
            BlockPos caveTorchPos = new BlockPos(-31, -33, 240);

            EphemeralBlockTracker.clearForTest();
            EphemeralBlockTracker.recordEntryInternal(
                "minecraft:overworld", oldPillarPos, "cobblestone", false, "pillar_step",
                "maneuver", EphemeralBlockTracker.ReclaimClass.TERRAIN
            );
            // Age the pillar footprint 2 hours past MAX_AGE_MS (25 min)
            EphemeralBlockTracker.snapshotEntriesForTest().get(0).placedAtMs = now - 2L * 60L * 60L * 1000L;
            assertTrue(EphemeralBlockTracker.markSelfPlacedRaw("minecraft:overworld", caveTorchPos));
            EphemeralBlockTracker.saveToFilesSync(ephFile, selfFile);

            // Simulate next-day server restart reload
            EphemeralBlockTracker.loadFromFiles(ephFile, selfFile, now);
            assertTrue(EphemeralBlockTracker.snapshotEntriesForTest().isEmpty(),
                "Expired terrain cleanup entries must still expire from RAII ENTRIES after MAX_AGE_MS");
            assertTrue(EphemeralBlockTracker.isSelfPlacedRaw("minecraft:overworld", oldPillarPos),
                "Expired self-placed pillar must RETAIN self-placed identity so it never triggers foreign Phi_anthro");
            assertTrue(EphemeralBlockTracker.isSelfPlacedRaw("minecraft:overworld", caveTorchPos),
                "Self-placed cave torch must persist across restarts without triggering false surprise_intrusion");
        } finally {
            EphemeralBlockTracker.clearForTest();
            java.nio.file.Files.deleteIfExists(tmpDir.resolve("ephemeral_blocks.json"));
            java.nio.file.Files.deleteIfExists(tmpDir.resolve("self_placed_blocks.json"));
            java.nio.file.Files.deleteIfExists(tmpDir);
        }
    }

    @Test
    void round2ValuationFuelMonotonicityAndArbiterPreemptionInvariants() {
        // 1. Strict toolTierScore monotonicity: Stone(2.0) < Iron(3.0) < Diamond(4.0) < Netherite(5.0), Shears(1.5)
        double woodPick = HomesteadManager.toolTierScore(Items.WOODEN_PICKAXE.getDefaultInstance());
        double stonePick = HomesteadManager.toolTierScore(Items.STONE_PICKAXE.getDefaultInstance());
        double ironPick = HomesteadManager.toolTierScore(Items.IRON_PICKAXE.getDefaultInstance());
        double diamondPick = HomesteadManager.toolTierScore(Items.DIAMOND_PICKAXE.getDefaultInstance());
        double netheritePick = HomesteadManager.toolTierScore(Items.NETHERITE_PICKAXE.getDefaultInstance());
        double shearsScore = HomesteadManager.toolTierScore(Items.SHEARS.getDefaultInstance());
        assertEquals(1.0, woodPick, 1e-6);
        assertEquals(2.0, stonePick, 1e-6, "Stone pickaxe must score 2.0 (NOT 3.0) so craft_iron_pickaxe triggers!");
        assertEquals(3.0, ironPick, 1e-6);
        assertEquals(4.0, diamondPick, 1e-6);
        assertEquals(5.0, netheritePick, 1e-6);
        assertEquals(1.5, shearsScore, 1e-6, "Shears must never masquerade as Iron tier 3.0");
        assertEquals(3.0, HomesteadManager.toolTierScore(Items.IRON_AXE.getDefaultInstance()), 1e-6);
        assertEquals(2.0, HomesteadManager.toolTierScore(Items.STONE_AXE.getDefaultInstance()), 1e-6);

        // 2. High-value compact mineral blocks & shulker/obsidian must NEVER be valued as 0.15 trash
        assertTrue(HomesteadManager.itemRarityValue(Items.DIAMOND_BLOCK.getDefaultInstance()) >= 40.0);
        assertTrue(HomesteadManager.itemRarityValue(Items.NETHERITE_BLOCK.getDefaultInstance()) >= 55.0);
        assertTrue(HomesteadManager.itemRarityValue(Items.IRON_BLOCK.getDefaultInstance()) >= 15.0);
        assertTrue(HomesteadManager.itemRarityValue(Items.SHULKER_BOX.getDefaultInstance()) >= 15.0);
        assertTrue(HomesteadManager.itemRarityValue(Items.OBSIDIAN.getDefaultInstance()) >= 4.0);
        // Under high distrust, diamond_block must NOT be treated as bulk material to deposit into compromised chest
        assertTrue(HomesteadManager.evaluateDepositUtility(Items.DIAMOND_BLOCK.getDefaultInstance(), 0.70, 0.85) < 0.0,
            "High-value diamond_block must have negative deposit utility under high chest distrust");

        // 3. Non-burnable Nether planks rejected as fuel; coal_block & blaze_rod accepted
        assertFalse(TechTreePlanner.isUsableFurnaceFuel(Items.CRIMSON_PLANKS.getDefaultInstance()),
            "Crimson planks are non-burnable in vanilla MC 1.21.4");
        assertFalse(TechTreePlanner.isUsableFurnaceFuel(Items.WARPED_PLANKS.getDefaultInstance()),
            "Warped planks are non-burnable in vanilla MC 1.21.4");
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(Items.BIRCH_PLANKS.getDefaultInstance()));
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(Items.COAL_BLOCK.getDefaultInstance()));
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(Items.BLAZE_ROD.getDefaultInstance()));
        assertEquals(16000, TechTreePlanner.burnDurationTicks(null, Items.COAL_BLOCK.getDefaultInstance()));

        // 4. Water bucket readiness monotonicity: no bucket < empty bucket < water bucket
        var rNoBucket = ExpeditionEconomics.computeReadiness(ExpeditionEconomics.ReadinessProfile.CAVE_MINING, 60, 120, 8, 16, 0.9, false, false, 10);
        var rEmptyBucket = ExpeditionEconomics.computeReadiness(ExpeditionEconomics.ReadinessProfile.CAVE_MINING, 60, 120, 8, 16, 0.9, false, true, 10);
        var rWaterBucket = ExpeditionEconomics.computeReadiness(ExpeditionEconomics.ReadinessProfile.CAVE_MINING, 60, 120, 8, 16, 0.9, true, false, 10);
        assertTrue(rNoBucket.scores().get(ExpeditionEconomics.ReadinessDimension.WATER_BUCKET)
                < rEmptyBucket.scores().get(ExpeditionEconomics.ReadinessDimension.WATER_BUCKET),
            "Crafting an empty bucket must improve WATER_BUCKET readiness, never decrease it!");
        assertTrue(rEmptyBucket.scores().get(ExpeditionEconomics.ReadinessDimension.WATER_BUCKET)
                < rWaterBucket.scores().get(ExpeditionEconomics.ReadinessDimension.WATER_BUCKET));

        // 5. ChannelArbiter lock preemption must NOT inherit old lower-priority owner's remaining lock ticks
        ChannelArbiter arbiter = new ChannelArbiter();
        String[] ran = {""};
        arbiter.beginTick();
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 50, 8, "low_long_lock", () -> ran[0] = "low_long_lock");
        arbiter.commit();
        arbiter.beginTick();
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 90, 1, "high_short_lock", () -> ran[0] = "high_short_lock");
        arbiter.commit();
        assertEquals("high_short_lock", ran[0]);
        // Next tick (lockTicks=1 expired after beginTick decrement): prio 60 should now win cleanly!
        arbiter.beginTick();
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 60, 0, "mid_owner", () -> ran[0] = "mid_owner");
        arbiter.commit();
        assertEquals("mid_owner", ran[0],
            "Preempting high_short_lock(1t) must NOT inherit low_long_lock's 8-tick lock duration");
    }

    @Test
    void round4SingleSourceValuationAndGoalContractInvariants() {
        // 1. ItemValuationService single source of truth agrees with HomesteadManager & MarginalOpportunityEvaluator
        assertEquals(2, ItemValuationService.toolTierInt(new ItemStack(Items.STONE_PICKAXE)));
        assertEquals(3, ItemValuationService.toolTierInt(new ItemStack(Items.IRON_PICKAXE)));
        assertEquals(4, ItemValuationService.toolTierInt(new ItemStack(Items.DIAMOND_PICKAXE)));
        assertEquals(5, ItemValuationService.toolTierInt(new ItemStack(Items.NETHERITE_PICKAXE)));
        assertEquals(1, ItemValuationService.toolMaterialRank(new ItemStack(Items.STONE_PICKAXE)));
        assertEquals(2, ItemValuationService.toolMaterialRank(new ItemStack(Items.IRON_PICKAXE)));
        assertEquals(3, ItemValuationService.toolMaterialRank(new ItemStack(Items.DIAMOND_PICKAXE)));
        assertEquals(2, ItemValuationService.armorMaterialRank(new ItemStack(Items.IRON_HELMET)));
        assertEquals(2, ItemValuationService.armorMaterialRank(new ItemStack(Items.IRON_CHESTPLATE)));
        assertEquals(3, ItemValuationService.armorMaterialRank(new ItemStack(Items.DIAMOND_HELMET)));
        assertEquals(3, ItemValuationService.armorMaterialRank(new ItemStack(Items.DIAMOND_CHESTPLATE)));
        assertEquals(3, ItemValuationService.armorMaterialRank(new ItemStack(Items.DIAMOND_LEGGINGS)));
        assertEquals(4, ItemValuationService.armorMaterialRank(new ItemStack(Items.NETHERITE_HELMET)));
        assertEquals(4, ItemValuationService.armorMaterialRank(new ItemStack(Items.NETHERITE_CHESTPLATE)));
        assertEquals(
            ItemValuationService.estimateEvictableStackValue(new ItemStack(Items.DIAMOND_BLOCK), 1),
            MarginalOpportunityEvaluator.estimateEvictableStackValue(new ItemStack(Items.DIAMOND_BLOCK), 1),
            1e-9
        );
        assertTrue(ItemValuationService.estimateEvictableStackValue(new ItemStack(Items.DIAMOND_BLOCK), 2) >= 0.90,
            "Diamond blocks must never be classified as low-value eviction clutter");

        // 2. GoalContractManager explicit isSpar boolean works even without magic keywords in desc/id
        GoalContractManager gcm = new GoalContractManager();
        GoalContractManager.GoalContract spar = new GoalContractManager.GoalContract();
        spar.id = "custom_match_1";
        spar.desc = "friendly match";
        spar.isSpar = true;
        gcm.register(null, spar);
        assertTrue(gcm.hasActiveSparGoal(), "Explicit isSpar=true must mark spar goal without keyword matching");
        assertTrue(gcm.cancel("custom_match_1"));
        assertFalse(gcm.hasActiveSparGoal());
    }

    @Test
    void wave3StratifiedUtilitySteepSlopeWorkstationAndCommuteStoreInvariants() {
        // 1. Stratified Common-Currency Hierarchy: T0 Survival > T1 Explicit GOTO/FOLLOW/SEARCH > T2a Table/Cook > T2b AUTONOMY
        double uAutonomyMaxWithHyst = AgentController.applyHysteresisForTest(
            AgentController.ActiveBehavior.AUTONOMY, AgentController.ActiveBehavior.AUTONOMY, 0.50
        );
        double uGotoNear = AgentController.computeGotoUtility(3.0, 0.0);
        double uGotoFar = AgentController.computeGotoUtility(40.0, 0.0);
        double uSearch = AgentController.computeSearchAreaUtility(0.5, 0.0);
        double uFollow = AgentController.computeExplicitFollowUtility(4.0, 0.0);
        double uTableCleanup = AgentController.computeCleanupUtility(true, false, false, 6.0);
        double uGotoInDanger = AgentController.computeGotoUtility(10.0, 0.90);

        assertTrue(uAutonomyMaxWithHyst <= 0.545 + 1e-6,
            "Band-clamped T2b AUTONOMY hysteresis must stay <= 0.545 (got " + uAutonomyMaxWithHyst + ")");
        assertTrue(uTableCleanup > uAutonomyMaxWithHyst,
            "T2a crafting-table cleanup (" + uTableCleanup + ") must outrank T2b AUTONOMY (" + uAutonomyMaxWithHyst + ")");
        assertTrue(uGotoNear > uTableCleanup && uGotoFar >= uGotoNear,
            "T1 explicit GOTO at ALL distances (" + uGotoNear + ".." + uGotoFar + ") must strictly outrank T2a/T2b");
        assertTrue(uSearch > uTableCleanup && uFollow > uTableCleanup,
            "T1 SEARCH_AREA and explicit FOLLOW must strictly outrank T2a/T2b");
        assertTrue(uGotoInDanger < 0.28,
            "Under lethal survivalBarrier, T1 GOTO (" + uGotoInDanger + ") must yield to survival");

        // 2. Steep-Slope 3D WorkstationPlacementSolver scoring & short 20s site-abort retry cooldown
        double sFloor = WorkstationPlacementSolver.scoreCandidate(1.0, 0, net.minecraft.core.Direction.DOWN, false, true);
        double sWall = WorkstationPlacementSolver.scoreCandidate(1.0, 0, net.minecraft.core.Direction.NORTH, false, true);
        double sSelfStepAside = WorkstationPlacementSolver.scoreCandidate(0.0, 0, net.minecraft.core.Direction.DOWN, true, true);
        assertTrue(sFloor < sWall && sWall < sSelfStepAside,
            "Workstation placement preference: adjacent floor < wall-mounted < origin step-aside");
        assertEquals(20_000L, AutonomyEngine.computeProjectAbortCooldownMs("cannot_place_furnace"));
        assertEquals(20_000L, AutonomyEngine.computeProjectAbortCooldownMs("crafting_table_no_valid_site:no_placeable_spot"));
        assertEquals(240_000L, AutonomyEngine.computeProjectAbortCooldownMs("unrelated_abort"));

        // 3. Commute-coupled & deficit-aware store_surplus_l3
        double uStoreDeepRavine = FrontierValuationService.computeStoreSurplusUtility(0.72, 14.0, 9, 1.0, 0.90, true);
        double uStoreNearHome = FrontierValuationService.computeStoreSurplusUtility(0.82, 1.2, 2, 0.0, 0.0, false);
        double uStoreCriticallyLocked = FrontierValuationService.computeStoreSurplusUtility(0.96, 14.0, 1, 1.0, 0.90, true);
        assertTrue(uStoreDeepRavine < 0.08,
            "110m deep in ravine with iron-pick & raw-cod deficit and 9 free slots must NOT flee home to store (got " + uStoreDeepRavine + ")");
        assertTrue(uStoreNearHome > 0.50,
            "Near home with full bags and zero deficits must promptly store surplus (got " + uStoreNearHome + ")");
        assertTrue(uStoreCriticallyLocked >= 0.48,
            "Critically locked bag (<=1 empty slot) must retain return-to-store floor (got " + uStoreCriticallyLocked + ")");
    }
}
