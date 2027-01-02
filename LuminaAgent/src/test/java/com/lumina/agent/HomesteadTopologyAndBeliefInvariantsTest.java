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

class HomesteadTopologyAndBeliefInvariantsTest {

    @BeforeAll
    static void bootstrapRegistry() {
        TestWorldFixtures.bootstrapRegistry();
    }

    @Test
    void floorWalkableGraphDoesNotClimbFurnitureAndDetectsDisconnectedWings() {
        TestWorldFixtures.SimpleMapWorld house = new TestWorldFixtures.SimpleMapWorld();
        BlockPos anchor = new BlockPos(-2, 64, 134);
        HomesteadLayout.RoomVolume env = new HomesteadLayout.RoomVolume("core", "CORE_LIVING", -2, 4, 0, 3, -2, 2);
        // Solid stone floor at y=63 across x=-6..0, z=132..136
        for (int x = -6; x <= 0; x++) {
            for (int z = 132; z <= 136; z++) {
                house.set(new BlockPos(x, 63, z), Blocks.STONE.defaultBlockState());
            }
        }
        // Seal x=-3 completely at y=64 with Chest + Furnace + CraftingTable
        house.set(new BlockPos(-3, 64, 133), Blocks.CHEST.defaultBlockState());
        house.set(new BlockPos(-3, 64, 134), Blocks.FURNACE.defaultBlockState());
        house.set(new BlockPos(-3, 64, 135), Blocks.CRAFTING_TABLE.defaultBlockState());

        // Floor-level graph from doorway (-2,64,135) MUST NOT climb over x=-3 furniture into x=-4..-5!
        var sealedWalk = HomesteadTopology.computeFloorWalkableGraph(
            house, env, anchor, net.minecraft.core.Direction.SOUTH, null, null
        );
        assertTrue(sealedWalk.contains(new BlockPos(-2, 64, 135)));
        assertFalse(sealedWalk.contains(new BlockPos(-4, 64, 134)),
            "West wing behind solid chest/furnace/table wall must be recognized as floor-disconnected");

        // Virtually relocating crafting_table at (-3,64,135) MUST immediately connect the entire west wing!
        var openedWalk = HomesteadTopology.computeFloorWalkableGraph(
            house, env, anchor, net.minecraft.core.Direction.SOUTH, null, java.util.Set.of(new BlockPos(-3, 64, 135))
        );
        assertTrue(openedWalk.contains(new BlockPos(-4, 64, 134)),
            "Relocating (-3,64,135) crafting table must connect doorway directly into west wing");
        assertTrue(openedWalk.contains(new BlockPos(-5, 64, 133)));
    }

    @Test
    void foreignBlockPolicyPreservesNonInterferingAndClearsObstructions() {
        TestWorldFixtures.SimpleMapWorld house = new TestWorldFixtures.SimpleMapWorld();
        BlockPos anchor = new BlockPos(-2, 64, 134);
        HomesteadLayout.RoomVolume env = new HomesteadLayout.RoomVolume("core", "CORE_LIVING", -2, 4, 0, 3, -2, 2);
        for (int x = -6; x <= 0; x++) {
            for (int z = 132; z <= 136; z++) {
                house.set(new BlockPos(x, 63, z), Blocks.STONE.defaultBlockState());
            }
        }
        BlockPos chest = new BlockPos(-3, 64, 133);
        BlockPos furnace = new BlockPos(-3, 64, 134);
        house.set(chest, Blocks.CHEST.defaultBlockState());
        house.set(furnace, Blocks.FURNACE.defaultBlockState());

        // 1. Player's blue bed perched harmlessly at y=65 above furnace (off walkway, not locking chest lid) -> PRESERVE!
        BlockPos harmlessBed = new BlockPos(-3, 65, 134);
        house.set(harmlessBed, Blocks.BLUE_BED.defaultBlockState());
        HomesteadTopology.BreakCostEvaluator eval = (p, st) -> st.isAir() ? 0 : 12;
        var none = HomesteadTopology.findForeignObstruction(
            house, env, anchor, net.minecraft.core.Direction.SOUTH,
            p -> p.equals(chest) || p.equals(furnace), List.of(chest, furnace), eval
        );
        assertNull(none, "Non-interfering foreign blue_bed above furnace must be preserved untouched");

        // 2. Foreign bed blocking doorway aisle (-2,64,135) -> CLEAR (territorial defense)!
        BlockPos aisleBed = new BlockPos(-2, 64, 135);
        house.set(aisleBed, Blocks.BLUE_BED.defaultBlockState());
        var aisleHit = HomesteadTopology.findForeignObstruction(
            house, env, anchor, net.minecraft.core.Direction.SOUTH,
            p -> p.equals(chest) || p.equals(furnace), List.of(chest, furnace), eval
        );
        assertNotNull(aisleHit, "Foreign bed blocking doorway aisle must be flagged for territorial clearing");
        assertEquals(aisleBed, aisleHit.pos());

        // 3. Remove aisle bed, place cobblestone locking chest lid at (-3,65,133) -> CLEAR!
        house.set(aisleBed, Blocks.AIR.defaultBlockState());
        BlockPos lidBlocker = new BlockPos(-3, 65, 133);
        house.set(lidBlocker, Blocks.COBBLESTONE.defaultBlockState());
        var lidHit = HomesteadTopology.findForeignObstruction(
            house, env, anchor, net.minecraft.core.Direction.SOUTH,
            p -> p.equals(chest) || p.equals(furnace), List.of(chest, furnace), eval
        );
        assertNotNull(lidHit, "Foreign block locking owned chest lid must be flagged for clearing");
        assertEquals(lidBlocker, lidHit.pos());
        assertEquals("chest_lid_blocked", lidHit.reason());
    }

    @Test
    void worldBeliefStoreSummarizesInTransitSmeltingAndSharedOccupancyTtl() {
        Map<String, Integer> furnaceSnapshot = Map.of("raw_iron", 15, "iron_ingot", 3, "birch_planks", 8);
        WorldBeliefStore.SmeltTransitSummary summary = WorldBeliefStore.summarizeFurnaceTransit(
            furnaceSnapshot, Items.IRON_INGOT, List.of(Items.RAW_IRON, Items.IRON_ORE)
        );
        assertEquals(3, summary.finishedOutputCount());
        assertEquals(15, summary.rawInputCount());
        assertEquals(18, summary.totalAvailableOrPending(),
            "TechTreePlanner must see both finished ingots (3) and raw iron actively smelting (15)");
        assertEquals(3000, summary.estimatedEtaTicks());

        WorldBeliefStore store = new WorldBeliefStore(null);
        BlockPos otherFurnace = new BlockPos(4, 65, -2);
        long t0 = 100_000L;
        store.markFurnaceOccupiedByOther(otherFurnace, t0, 10_000L);
        assertTrue(store.isFurnaceOccupiedByOther(otherFurnace, t0 + 5_000L));
        assertFalse(store.isFurnaceOccupiedByOther(otherFurnace, t0 + 10_001L),
            "Occupied-by-other furnace entry must expire cleanly after TTL");
    }

    @Test
    void homesteadCapabilitySelfHealingShieldWarmupTridentPhaseAndResumableTreeInvariants() {
        // 1. Declarative Homestead Capability Restore Urgency (Crafting & Smelting never silently skipped!)
        double uHealthy = HomesteadManager.computeHomesteadRestoreUrgency(false, false, false, false, false, false, 0, false);
        double uMissingCraft = HomesteadManager.computeHomesteadRestoreUrgency(false, true, false, false, false, false, 0, false);
        double uMissingSmelt = HomesteadManager.computeHomesteadRestoreUrgency(false, false, true, false, false, false, 0, false);
        double uMultiMissing = HomesteadManager.computeHomesteadRestoreUrgency(false, true, true, true, false, false, 0, false);
        assertEquals(0.0, uHealthy, 1e-6, "Complete homestead should have 0 restore urgency");
        assertTrue(uMissingCraft >= 0.58, "Missing Crafting Table alone must trigger UPGRADE_HOMESTEAD (" + uMissingCraft + ")");
        assertTrue(uMissingSmelt >= 0.54, "Missing Furnace alone must trigger UPGRADE_HOMESTEAD even without carried cobble (" + uMissingSmelt + ")");
        assertTrue(uMultiMissing > uMissingCraft, "Multiple simultaneous station deficits must escalate urgency smoothly");

        // 2. Vanilla 5-tick shield warmup coverage + Trident phase separation + knockback-stall breakout
        assertTrue(TacticalCombatSystem.MELEE_SHIELD_HOLD_TICKS >= TacticalCombatSystem.VANILLA_SHIELD_WARMUP_TICKS + 5,
            "Melee shield hold must leave >=5 active blocking ticks after 5-tick vanilla warmup");
        assertTrue(TacticalCombatSystem.RANGED_SHIELD_HOLD_TICKS >= TacticalCombatSystem.VANILLA_SHIELD_WARMUP_TICKS + 5,
            "Ranged shield hold must leave >=5 active blocking ticks after 5-tick vanilla warmup");

        assertFalse(TacticalCombatSystem.shouldFlashRangedShield(false, 0, false, false),
            "Inter-volley Trident/Bow cooldown (drawTicks=0, not preloaded crossbow) must NOT lock shield up!");
        assertTrue(TacticalCombatSystem.shouldFlashRangedShield(true, 0, false, false),
            "Preloaded Crossbow must immediately trigger ranged shield flash");
        assertTrue(TacticalCombatSystem.shouldFlashRangedShield(false, 8, false, false),
            "Bow/Trident at drawTicks>=7 must pre-raise shield ahead of 5-tick vanilla warmup");
        assertFalse(TacticalCombatSystem.shouldFlashRangedShield(false, 12, true, false),
            "Knockback standing-wave suppression must drop non-lethal ranged shield to sprint-close");
        assertTrue(TacticalCombatSystem.shouldFlashRangedShield(false, 12, true, true),
            "Lethal incoming shot must STILL override stall suppression to save life");

        // 3. Resumable TreeHarvestSession spatial-temporal utility (Pause != Cancel + RAII teardown)
        double uNearbyChopped = TreeHarvestSession.computeResumeUtility(14.0, 20.0, true);
        double uFarChopped = TreeHarvestSession.computeResumeUtility(60.0, 20.0, true);
        double uStaleChopped = TreeHarvestSession.computeResumeUtility(10.0, 240.0, true);
        double uFarUntouched = TreeHarvestSession.computeResumeUtility(26.0, 45.0, false);
        assertTrue(uNearbyChopped >= 0.22, "Nearby chopped tree after 20s zombie fight must resume (" + uNearbyChopped + ")");
        assertTrue(uFarChopped < 0.22, "Tree 60m away must expire cleanly (" + uFarChopped + ")");
        assertTrue(uStaleChopped < 0.22, "Tree paused for 4 minutes must expire cleanly (" + uStaleChopped + ")");
        assertTrue(uFarUntouched < 0.22, "Untouched tree 26m away after 45s should not force backtracking (" + uFarUntouched + ")");

        // 4. Wall-pocket / eye-height ore drop collection reach (feet dist 2.66m vs eye dist 1.61m)
        var feet = new net.minecraft.world.phys.Vec3(0.0, 64.0, 0.0);
        var eye = new net.minecraft.world.phys.Vec3(0.0, 65.62, 0.0);
        var wallPocketDrop = new net.minecraft.world.phys.Vec3(1.5, 66.2, 0.0);
        assertTrue(feet.distanceTo(wallPocketDrop) > 2.35, "Feet-only distance misses elevated wall-pocket ore drop");
        assertTrue(AutonomyEngine.computeDropCollectionReachDist(feet, eye, wallPocketDrop) <= 2.35,
            "Eye-inclusive drop reach must cover elevated 1x1 wall-pocket ore drops");
    }

    @Test
    void cavernHighVantageThreatWorkstationRecallAndCleanupInvariants() {
        // 1. Water-swept melee mob 12m below cavern ledge must yield near-zero R_eff and uCombat << IDLE(0.08)
        double rPitZombie = TacticalBlackboard.computeEffectiveThreatReachability(
            15.0, -3.0, -15.0, false, true, true, -0.5, true, false, 2.5, 0.0, 0.04
        );
        double uPitZombie = AgentController.computeCombatUtility(false, true, 15.0, rPitZombie, 0.0, 1.0);
        assertTrue(rPitZombie < 0.005, "Water-swept pit zombie R_eff must approach 0 (got " + rPitZombie + ")");
        assertTrue(uPitZombie < 0.02, "Water-swept pit zombie uCombat must drop far below IDLE 0.08 (got " + uPitZombie + ")");

        // 2. Steep uphill cavern skeleton swept in flowing water must NOT lock out AUTONOMY (uCombat < 0.65)
        double rPitSkeletonAiming = TacticalBlackboard.computeEffectiveThreatReachability(
            15.0, -3.0, -15.0, false, true, true, -0.3, true, false, 2.5, 0.85, 1.0
        );
        double rPitSkeletonSweptIdle = TacticalBlackboard.computeEffectiveThreatReachability(
            15.0, -3.0, -15.0, false, true, true, -0.6, true, false, 2.5, 0.85, 0.04
        );
        double uPitSkelAim = AgentController.computeCombatUtility(false, true, 15.0, rPitSkeletonAiming, 0.0, 1.0);
        double uPitSkelIdle = AgentController.computeCombatUtility(false, true, 15.0, rPitSkeletonSweptIdle, 0.0, 1.0);
        assertTrue(rPitSkeletonAiming < 0.35 && uPitSkelAim < 0.58,
            "Steep uphill flowing-water skeleton must be attenuated below AUTONOMY lockout (r=" + rPitSkeletonAiming + ", u=" + uPitSkelAim + ")");
        assertTrue(uPitSkelIdle < 0.04,
            "Swept idle pit skeleton must drop below IDLE 0.08 (got " + uPitSkelIdle + ")");

        // 3. Elevated Vantage Hold invariant: never freeze MOVE when melee-out-of-range on a cavern cliff!
        assertTrue(CombatBehavior.shouldHoldElevatedVantage(true, 3.0, false),
            "Active pillar melee within strike reach (3.0m) should hold elevated perch");
        assertTrue(CombatBehavior.shouldHoldElevatedVantage(true, 12.0, true),
            "High-ground ranged mode should hold elevated perch");
        assertFalse(CombatBehavior.shouldHoldElevatedVantage(true, 12.0, false),
            "Melee-only bot on cliff 12m above mob MUST NOT hold frozen perch staring down");

        // 4. 3D Workstation Commute-vs-Rebuild cost prevents duplicate tables/furnaces across cavern ledges
        double table6UpCost = WorldBeliefStore.computeWorkstation3DCost(4.0, 6.0, 0.0, true, false, false);
        double table6DownCost = WorldBeliefStore.computeWorkstation3DCost(4.0, 0.0, 6.0, true, false, false);
        double litFurnace10UpCost = WorldBeliefStore.computeWorkstation3DCost(6.0, 10.0, 0.0, true, true, false);
        assertTrue(table6UpCost > table6DownCost, "Climbing up 6m must cost strictly more than descending 6m");
        assertTrue(table6UpCost <= 24.0, "Self-placed table 6m up ledge must be reused instead of crafting duplicates (cost=" + table6UpCost + ")");
        assertTrue(litFurnace10UpCost <= 5.0, "Self-placed lit field furnace 10m up must dominate rebuilding (cost=" + litFurnace10UpCost + ")");

        // 5. Asset-value RAII cleanup hierarchy: lit furnace > unlit furnace > crafting table > terrain pillar
        double uLitFurn = AgentController.computeCleanupUtility(true, true, true, 10.0);
        double uFurn = AgentController.computeCleanupUtility(true, true, false, 10.0);
        double uTable = AgentController.computeCleanupUtility(true, false, false, 10.0);
        double uPillar = AgentController.computeCleanupUtility(false, false, false, 10.0);
        assertTrue(uLitFurn > uFurn && uFurn > uTable && uTable > uPillar,
            String.format("Cleanup utility must follow asset value: lit=%.2f > furn=%.2f > table=%.2f > pillar=%.2f",
                uLitFurn, uFurn, uTable, uPillar));
        assertTrue(uFurn >= 0.60, "Field furnace reclaim must outbid launching new low-urgency expeditions");
    }
}
