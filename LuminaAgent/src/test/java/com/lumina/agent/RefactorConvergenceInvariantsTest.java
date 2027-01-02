package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end invariant regression tests covering Phase 1, Phase 2, and Phase 3 architectural fixes:
 * - Zero 0.45m..1.20m navigation deadzone via unified NavigationGoal
 * - 0.90m compact hitbox geometry consistency across HomesteadTopology and WorkstationSession
 * - Strict S1<->S2 directive enum validation & schema export
 * - S1 lifeEpoch fencing against stale in-flight S2 commands
 * - WorldBeliefStore in-transit smelting awareness & shared furnace occupancy TTL
 * - Combat dual-threshold HP hysteresis & PvP stalemate fatigue
 */
class RefactorConvergenceInvariantsTest {

    @BeforeAll
    static void bootstrapRegistry() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class SimpleMapWorld implements BlockGetter {
        private final Map<BlockPos, BlockState> blocks = new HashMap<>();

        void set(BlockPos pos, BlockState state) {
            blocks.put(pos.immutable(), state);
        }

        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockState getBlockState(BlockPos pos) { return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState()); }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public int getHeight() { return 256; }
        @Override public int getMinY() { return -64; }
    }

    @Test
    void navigationGoalEliminatesHalfMeterTo1_2MeterDeadzone() {
        BlockPos dest = new BlockPos(10, 64, -5);
        NavigationGoal.StandPoint legacyTight = NavigationGoal.fromLegacy(dest, 0.45);

        // Standing dead-center on the target block (foot bottom at y=64.0) MUST be satisfied!
        assertTrue(legacyTight.isSatisfied(null, 10.5, 64.0, -4.5),
            "Foot-center on target tile must satisfy StandPoint (eliminating Vec3.atCenterOf +0.5m impossibility)");
        // Standing on a half-slab at y=64.5 MUST also satisfy vertical tolerance (0.65 >= 0.50)
        assertTrue(legacyTight.isSatisfied(null, 10.5, 64.5, -4.5),
            "Half-slab surface at y+0.5 must satisfy cylindrical vertical tolerance");
        // Standing 0.90m away (inside the old 0.50..1.20m deadzone) MUST NOT be satisfied by outer OR A* node check!
        assertFalse(legacyTight.isSatisfied(null, 11.4, 64.0, -4.5),
            "0.90m away must not satisfy tight StandPoint");
        assertFalse(legacyTight.isSatisfiedAtNode(null, 11, 64.0, -5),
            "Adjacent tile (1.0m away) must NOT satisfy tight StandPoint in IncrementalSearch");
        // Target tile itself MUST satisfy A* node check
        assertTrue(legacyTight.isSatisfiedAtNode(null, 10, 64.0, -5),
            "Target tile center must satisfy A* node termination");

        // InteractTarget arrival envelope MUST stay strictly inside WorkstationSession.INTERACT_REACH (zero 3.85..4.25m gap!)
        NavigationGoal.InteractTarget stationGoal = NavigationGoal.InteractTarget.of(dest, null);
        assertTrue(stationGoal.maxReach() < MovementPhysics.INTERACT_REACH,
            "InteractTarget maxReach must be strictly tighter than WorkstationSession INTERACT_REACH");

        // Vertical buried goal convergence MUST reject horizontal surface shadows (preventing Tier-1 dig ping-pong)
        assertFalse(Pathfinder.verticalFrontierConverged(64.0, 60.0, 63.5),
            "Horizontal surface shadow (dy=-0.5) must NOT count as downward frontier convergence");
        assertTrue(Pathfinder.verticalFrontierConverged(64.0, 60.0, 63.0),
            "Genuine downward step (dy=-1.0) must satisfy downward frontier convergence");

        // Zero-baseline wilderness anthropic mining penalty: 0 in pure wilderness, steep near builds!
        assertEquals(0.0, Pathfinder.miningAnthroPenalty(0.0), 1e-6,
            "Pure wilderness (phi=0) must incur ZERO phantom mining penalty");
        assertTrue(Pathfinder.miningAnthroPenalty(0.30) > 60.0,
            "Near player builds (phi=0.30) must retain steep exponential mining deterrent");

        // Forest-canopy 3-block optical frontier must NEVER override a 22-block bestClosest homeward segment!
        assertFalse(Pathfinder.shouldPreferFrontierOverClosest(122.0 * 122.0, 119.0 * 119.0, 100.0 * 100.0, true),
            "Shallow 3-block forest shadow frontier must not discard 22-block bestClosest progress");
        assertTrue(Pathfinder.shouldPreferFrontierOverClosest(30.0 * 30.0, 18.0 * 18.0, 19.0 * 19.0, true),
            "Genuine closer optical frontier must still be preferred over bestClosest");

        // Long-range (>16m) Tier-0 pure locomotion making >=6m progress must skip Tier-1 mutation escalation!
        assertTrue(Pathfinder.shouldSkipTier1Escalation(false, 122.0 * 122.0, 102.0 * 102.0, true),
            "Long-range surface return with 20m Tier-0 progress must skip Tier-1 escalation");
        assertFalse(Pathfinder.shouldSkipTier1Escalation(true, 122.0 * 122.0, 102.0 * 102.0, true),
            "Vertical buried goals must still escalate to Tier-1 for downward/upward digging");

        // Nearby buried vertical goals must use tight Tier-0 budget (120 nodes) for rapid Tier-1 mining escalation!
        assertEquals(120, Pathfinder.selectTier0NodeBudget(true, 65.0, 60.0, 25.0));
        assertEquals(360, Pathfinder.selectTier0NodeBudget(true, 65.0, 64.0, 15000.0));

        // 0.90m bot climbing her own 2-block-high staircase (cur=49.0 -> ny=50.0 under y=51.0 ceiling) MUST fit (< 51.0)!
        double stairHeadTop = Pathfinder.requiredJumpHeadClearanceY(49.0, 50.0, 1.2522, 0.90);
        assertTrue(stairHeadTop < 51.0 && stairHeadTop > 50.90,
            "0.90m jump onto ny=50.0 must fit under y=51.0 ceiling (got " + stairHeadTop + ")");
        // Top-slab overhang at y=50.5 MUST still be rejected (50.94 > 50.5)!
        assertTrue(stairHeadTop > 50.5,
            "Jump clearance must still catch top-slab overhangs at y=50.5");

        // PILLAR_UP MUST retain progressive mining across ticks (never wipe progress to 0 every tick!)
        assertTrue(AgentController.retainsProgressiveMining(AgentController.ActiveBehavior.PILLAR_UP),
            "PILLAR_UP must be retained so ceiling-break pillaring does not reset miningProgress every tick");
        // Barehand punching stone (requiresCorrectToolForDrops=true, canDropItem=false, 150 ticks) MUST be rejected!
        assertFalse(AgentController.canBreakCeilingForPillar(
            Blocks.STONE.defaultBlockState(), new MovementPhysics.MiningOption(0, 150, false)),
            "tickPillarUp must never punch stone barehanded when no pickaxe is carried");
        assertTrue(AgentController.canBreakCeilingForPillar(
            Blocks.STONE.defaultBlockState(), new MovementPhysics.MiningOption(0, 15, true)),
            "tickPillarUp should allow breaking stone ceiling when carrying a real pickaxe");
        assertTrue(AgentController.canBreakCeilingForPillar(
            Blocks.DIRT.defaultBlockState(), new MovementPhysics.MiningOption(0, 15, true)),
            "tickPillarUp should allow breaking soft dirt ceiling even without a pickaxe");

        // Layer-2 Hierarchical Navigation local-minimum detector (parameter-free, works for any Y/distance/caller!)
        assertTrue(MovementExecutor.isLocalMinimumPartial(false, 34.0, 33.8),
            "Partial A* gaining <1m across its full search horizon must trigger Layer-2 portal routing");
        assertFalse(MovementExecutor.isLocalMinimumPartial(true, 34.0, 33.8),
            "Full A* path reaching goal must never trigger portal detour");
        assertFalse(MovementExecutor.isLocalMinimumPartial(false, 34.0, 18.0),
            "Healthy long-range partial path advancing 16m closer must continue smoothly without detour");

        // Honest enclosure telemetry: missing wall blocks must NEVER be misreported as unroofed ("未封顶")!
        String wallOnly = HomesteadManager.formatEnclosureStatus(0, 5, 0);
        assertTrue(wallOnly.startsWith("已封顶") && wallOnly.contains("墙体待补/换5块") && !wallOnly.contains("屋顶"),
            "Wall-only deficit must report 已封顶 + 墙体待补/换5块 (got: " + wallOnly + ")");
        String roofDeficit = HomesteadManager.formatEnclosureStatus(0, 1, 3);
        assertTrue(roofDeficit.startsWith("未封顶") && roofDeficit.contains("屋顶缺3块"),
            "Actual roof deficit must report 未封顶 + 屋顶缺3块 (got: " + roofDeficit + ")");

        // Pre-baked Fuel-Amplification DAG emergence (zero hardcoded log/plank rules!):
        // Verify Bellman-Ford relaxation over synthetic MC recipes derives oak_log -> 4x oak_planks automatically
        // while rejecting lossy/neutral transforms (planks -> sticks, planks -> slabs, coal_block -> coal).
        Map<net.minecraft.world.item.Item, List<TechTreePlanner.CraftRule>> dagRecipes = new HashMap<>();
        dagRecipes.put(Items.OAK_PLANKS, List.of(new TechTreePlanner.CraftRule(
            "oak_planks", Items.OAK_PLANKS, 4, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 1, List.of(Items.OAK_LOG)))
        )));
        dagRecipes.put(Items.STICK, List.of(new TechTreePlanner.CraftRule(
            "stick", Items.STICK, 4, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 2, List.of(Items.OAK_PLANKS)))
        )));
        dagRecipes.put(Items.OAK_SLAB, List.of(new TechTreePlanner.CraftRule(
            "oak_slab", Items.OAK_SLAB, 6, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 3, List.of(Items.OAK_PLANKS)))
        )));
        dagRecipes.put(Items.COAL, List.of(new TechTreePlanner.CraftRule(
            "coal_from_block", Items.COAL, 9, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 1, List.of(Items.COAL_BLOCK)))
        )));
        var bakedDag = TechTreePlanner.bakeFuelAmplificationDag(dagRecipes, st -> {
            if (st.is(Items.COAL_BLOCK)) return 16000;
            if (st.is(Items.COAL)) return 1600;
            if (st.is(Items.OAK_LOG) || st.is(Items.OAK_PLANKS)) return 300;
            if (st.is(Items.OAK_SLAB)) return 150;
            if (st.is(Items.STICK)) return 100;
            return 0;
        });
        assertTrue(bakedDag.containsKey(Items.OAK_LOG),
            "1 oak_log -> 4 oak_planks (+896t gain) must emerge automatically from the pre-baked fuel DAG");
        assertEquals(Items.OAK_PLANKS, bakedDag.get(Items.OAK_LOG).rule().outputItem());
        assertTrue(bakedDag.get(Items.OAK_LOG).netBurnGainPerInput() > 800);
        assertFalse(bakedDag.containsKey(Items.OAK_PLANKS),
            "Planks -> sticks/slabs has <= 0 net burn gain and must NOT be upgraded");
        assertFalse(bakedDag.containsKey(Items.COAL_BLOCK),
            "Coal block -> 9 coal loses 1600t burn value and must NOT be broken down");

        // Furnace fuel efficiency invariant: DAG-upgradable raw inputs must NEVER be fed directly when deferred!
        var logOnlyInv = new java.util.ArrayList<>(List.of(new net.minecraft.world.item.ItemStack(Items.OAK_LOG, 8)));
        net.minecraft.world.item.ItemStack[] emptySlot1 = { net.minecraft.world.item.ItemStack.EMPTY };
        var noRawRes = TechTreePlanner.topUpFurnaceFuelThermodynamic(
            4, emptySlot1, 0, logOnlyInv, st -> 300, st -> bakedDag.containsKey(st.getItem())
        );
        assertEquals(0, noRawRes.totalInsertedCount(),
            "DAG-upgradable raw fuels must not be fed directly into furnace before conversion");
        assertTrue(emptySlot1[0].isEmpty());

        // Continuous Pickaxe-Durability x Depth Extraction Return Model:
        assertEquals(0.0, AutonomyEngine.computeSubterraneanExtractionReturnPressure(15, 0), 1e-6,
            "On surface (depth=0), low pickaxe durability must not trigger subterranean extraction pressure");
        assertEquals(0.0, AutonomyEngine.computeSubterraneanExtractionReturnPressure(60, 14), 1e-6,
            "Healthy pickaxe durability above depth extraction reserve must have zero return pressure");
        double midPressure = AutonomyEngine.computeSubterraneanExtractionReturnPressure(38, 20);
        assertTrue(midPressure > 0.25 && midPressure < 0.85,
            "Depleting pickaxe reserve at depth=20 must produce smooth intermediate return pressure (got " + midPressure + ")");
        assertTrue(AutonomyEngine.computeSubterraneanExtractionReturnPressure(20, 25) >= 0.85,
            "Critical pickaxe durability at depth=25 must trigger proactive surface return before shattering underground");

        // Zero-Through-Wall Mining Invariant: a 1-block solid stone wall between eye and target MUST block mining!
        SimpleMapWorld wallWorld = new SimpleMapWorld();
        BlockPos wallBlock = new BlockPos(1, 64, 0);
        BlockPos behindWall = new BlockPos(2, 64, 0);
        wallWorld.set(wallBlock, Blocks.STONE.defaultBlockState());
        wallWorld.set(behindWall, Blocks.IRON_ORE.defaultBlockState());
        net.minecraft.world.phys.Vec3 eye = new net.minecraft.world.phys.Vec3(0.5, 64.75, 0.5);
        assertTrue(MovementExecutor.hasMiningLineOfSight(wallWorld, eye, wallBlock, 4.4, null),
            "Directly visible front stone wall must pass mining LOS");
        assertFalse(MovementExecutor.hasMiningLineOfSight(wallWorld, eye, behindWall, 4.4, null),
            "Block occluded behind solid stone wall must NEVER pass mining LOS (zero through-wall mining!)");

        // Homestead mining exclusion buffer (>= 24 blocks from anchor)
        BlockPos homeAnchor = new BlockPos(-2, 64, 134);
        assertFalse(AutonomyEngine.isOutsideHomesteadMiningBuffer(new BlockPos(-4, 64, 135), homeAnchor),
            "Must never start a mine shaft inside/beside own homestead");
        assertTrue(AutonomyEngine.isOutsideHomesteadMiningBuffer(new BlockPos(-30, 64, 134), homeAnchor),
            "Wilderness >= 24 blocks from homestead anchor must be eligible for mining");

        // Fire self-extinguish trigger: always douse on dry shore regardless of HP (even full 20 HP!), never with Fire Resistance
        assertTrue(AgentController.shouldSelfExtinguishFire(true, false, false, 20.0f),
            "On fire on dry shore must immediately self-extinguish even at full 20 HP");
        assertFalse(AgentController.shouldSelfExtinguishFire(true, false, true, 10.0f),
            "Fire Resistance suppresses unnecessary water douse");
        assertFalse(AgentController.shouldSelfExtinguishFire(true, true, false, 18.0f),
            "While still inside lava at healthy HP, prioritize swimming to shore before spending water bucket");
        assertTrue(AgentController.shouldSelfExtinguishFire(true, true, false, 12.0f),
            "At critical HP inside lava, emergency water douse must fire");

        // ExpeditionEconomics bottleneck readiness & prerequisite backpropagation
        var noWoodReady = ExpeditionEconomics.computeReadiness(
            ExpeditionEconomics.ReadinessProfile.CAVE_MINING,
            64.0, 180.0, 0.0, 24.0, 0.90, true, false, 12
        );
        assertEquals(ExpeditionEconomics.ReadinessDimension.WOOD_SUPPORT, noWoodReady.bottleneck());
        assertTrue(noWoodReady.compositeReadiness() < 0.35,
            "Zero wood support must sharply suppress cave mining readiness via bottleneck product");
        assertTrue(noWoodReady.prerequisiteBoost(0.75) > 0.35,
            "Zero wood with high mining demand must strongly boost wood preparation prerequisite");
        var fullReady = ExpeditionEconomics.computeReadiness(
            ExpeditionEconomics.ReadinessProfile.CAVE_MINING,
            64.0, 180.0, 8.0, 24.0, 0.90, true, false, 12
        );
        assertTrue(fullReady.compositeReadiness() > 0.92,
            "Fully provisioned bot must achieve >0.92 readiness");
    }

    @Test
    void floorWalkableGraphDoesNotClimbFurnitureAndDetectsDisconnectedWings() {
        SimpleMapWorld house = new SimpleMapWorld();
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
        SimpleMapWorld house = new SimpleMapWorld();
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
    void compactHitboxGeometryAllowsOneBlockHighStandabilityAndUnifiedEyeHeight() {
        assertEquals(0.90, MovementPhysics.entityHeight(), 0.05, "Compact hitbox height should be 0.90m");
        assertEquals(MovementPhysics.entityEyeHeight(), WorkstationSession.standingEyeHeight(), 1e-6,
            "WorkstationSession eye height must match MovementPhysics single source of truth");
        assertTrue(WorkstationSession.standingEyeHeight() < 1.0,
            "Compact agent eye height must be < 1.0m (not vanilla 1.62m)");

        // Construct a 1-block-tall crawl tunnel: solid floor at y=63, air at y=64, solid stone ceiling at y=65!
        SimpleMapWorld tunnel = new SimpleMapWorld();
        BlockPos stand = new BlockPos(0, 64, 0);
        tunnel.set(stand.below(), Blocks.STONE.defaultBlockState());
        tunnel.set(stand, Blocks.AIR.defaultBlockState());
        tunnel.set(stand.above(), Blocks.STONE.defaultBlockState());

        assertTrue(HomesteadTopology.isVirtuallyStandable(tunnel, stand, null),
            "Compact 0.90m agent must be standable in a 1-block-tall tunnel (no 2.0m split-brain)");
    }

    @Test
    void bridgeDirectiveValidationExportsCanonicalSchemaAndRejectsBrokenEnums() {
        JsonObject schema = CompanionDirector.directiveSchemaJson();
        for (String key : List.of("spatial", "bearing", "posture", "attention", "loot", "terrain")) {
            assertTrue(schema.has(key) && schema.getAsJsonArray(key).size() >= 3,
                "Handshake schema must export enum values for " + key);
        }

        // Valid canonical directive must succeed with zero errors
        CompanionDirector cd = new CompanionDirector();
        AgentBlackboard bb = new AgentBlackboard();
        JsonObject valid = new JsonObject();
        valid.addProperty("spatial", "PATROL_SWEEP");
        valid.addProperty("bearing", "REAR");
        valid.addProperty("posture", "SNEAK_STEALTH");
        valid.addProperty("attention", "WATCH_ENTITY");
        valid.addProperty("loot", "ASSIST_GATHER");
        valid.addProperty("terrain", "WORK_ALLOWED");
        List<String> okErrors = BridgeServer.validateAndApplyDirective(cd, bb, valid);
        assertTrue(okErrors.isEmpty(), "Canonical S1 directive enums must validate cleanly: " + okErrors);
        assertEquals(CompanionDirector.SpatialMode.PATROL_SWEEP, cd.spatialMode);
        assertEquals(CompanionDirector.PostureMode.SNEAK_STEALTH, cd.postureMode);
        assertTrue(bb.allowHelperBlocks);

        // Legacy mismatched S2 enums must be explicitly rejected (NEVER silently swallowed!)
        JsonObject broken = new JsonObject();
        broken.addProperty("spatial", "GUARD_PERIMETER");
        broken.addProperty("bearing", "TRAIL_BEHIND");
        broken.addProperty("posture", "ALERT_GUARD");
        broken.addProperty("terrain", "FREE_SURVIVAL");
        List<String> badErrors = BridgeServer.validateAndApplyDirective(cd, bb, broken);
        assertEquals(4, badErrors.size(), "All 4 unknown enum values must be reported explicitly");
    }

    @Test
    void bridgeLifeEpochFencingRejectsStaleCommandsAndAllowsCurrent() {
        assertTrue(BridgeServer.isCommandEpochValid("goto", 5L, 5L));
        assertFalse(BridgeServer.isCommandEpochValid("goto", 4L, 5L), "Stale goto must be rejected");
        assertFalse(BridgeServer.isCommandEpochValid("attack", 4L, 5L), "Stale attack must be rejected");
        assertFalse(BridgeServer.isCommandEpochValid("break_block", 4L, 5L), "Stale break_block must be rejected");
        assertFalse(BridgeServer.isCommandEpochValid("tactical_intent", 4L, 5L), "Stale tactical_intent must be rejected");
        // Non-fenced commands (e.g., get_state / stop) remain accepted
        assertTrue(BridgeServer.isCommandEpochValid("stop", 1L, 5L));
        assertTrue(BridgeServer.isCommandEpochValid("get_state", 1L, 5L));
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
    void combatHysteresisAndPvpStalemateFatiguePreventOscillation() {
        // Schmitt-trigger dual-threshold hysteresis: enter <= 5.5, stay latched at 6.0 & 7.5, release >= 8.0
        boolean latched = TacticalCombatSystem.updateEmergencyDisengageLatch(false, 6.0);
        assertFalse(latched, "Above 5.5 HP without prior latch must not force emergency disengage");
        latched = TacticalCombatSystem.updateEmergencyDisengageLatch(latched, 5.5);
        assertTrue(latched, "At 5.5 HP must latch emergency disengage");
        latched = TacticalCombatSystem.updateEmergencyDisengageLatch(latched, 6.5);
        assertTrue(latched, "At 6.5 HP must STAY latched (no 5.5 HP oscillation!)");
        latched = TacticalCombatSystem.updateEmergencyDisengageLatch(latched, 7.9);
        assertTrue(latched, "At 7.9 HP must stay latched until full recovery margin");
        latched = TacticalCombatSystem.updateEmergencyDisengageLatch(latched, 8.0);
        assertFalse(latched, "At 8.0 HP hysteresis latch must cleanly release");

        // PvP stalemate fatigue: zero for first 12s (240t), then ramps smoothly to 1.0
        assertEquals(0.0, TacticalCombatSystem.computePvpStalemateFatigue(200), 1e-6);
        assertTrue(TacticalCombatSystem.computePvpStalemateFatigue(420) > 0.45);
        assertEquals(1.0, TacticalCombatSystem.computePvpStalemateFatigue(650), 1e-6);
    }

    @Test
    void ballisticMlgPredictsHorizontalArcAndFailClosedBlockScannerAndSecurityGates() throws Exception {
        // 1. 3D Ballistic MLG Impact Solver: unifies vertical drop & horizontal sprint/knockback arc
        SimpleMapWorld floor = new SimpleMapWorld();
        for (int x = -2; x <= 6; x++) {
            for (int z = -2; z <= 2; z++) {
                floor.set(new BlockPos(x, 60, z), Blocks.STONE.defaultBlockState());
            }
        }
        // Vertical fall directly above (0.5, 68, 0.5)
        FallMitigation.BallisticImpact vert = FallMitigation.predictBallisticImpact(
            floor,
            new net.minecraft.world.phys.Vec3(0.5, 68.0, 0.5),
            new net.minecraft.world.phys.Vec3(0.0, -0.5, 0.0),
            16,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        );
        assertNotNull(vert);
        assertEquals(new BlockPos(0, 60, 0), vert.groundBlock());
        assertEquals(new BlockPos(0, 61, 0), vert.landingAir());
        assertTrue(vert.ticksToImpact() > 1.0 && vert.ticksToImpact() < 12.0);
        assertEquals(7.0, vert.verticalDrop(), 0.25);

        // Oblique sprint/knockback cliff jump (vx = 0.55) lands several blocks forward in +X!
        FallMitigation.BallisticImpact oblique = FallMitigation.predictBallisticImpact(
            floor,
            new net.minecraft.world.phys.Vec3(0.5, 68.0, 0.5),
            new net.minecraft.world.phys.Vec3(0.55, -0.25, 0.0),
            16,
            net.minecraft.world.phys.shapes.CollisionContext.empty()
        );
        assertNotNull(oblique);
        assertTrue(oblique.groundBlock().getX() >= 2,
            "Oblique fall must predict forward landing block rather than vertical X=0 (got x=" + oblique.groundBlock().getX() + ")");
        assertEquals(60, oblique.groundBlock().getY());

        // 2. BlockScanner fail-closed non-omniscience when SubjectiveWorldView / bot is null
        JsonObject scanEmpty = BlockScanner.findBlocksByType(null, null, BlockPos.ZERO, "diamond_ore", 12, 5);
        assertEquals(0, scanEmpty.get("totalFound").getAsInt());
        assertEquals(0, scanEmpty.getAsJsonArray("blocks").size());
        JsonObject surfEmpty = BlockScanner.scanSurfaceArea(null, null, BlockPos.ZERO, 8);
        assertEquals(0, surfEmpty.get("surfaceTypes").getAsInt());
        assertNull(BlockScanner.findNearestPortal(null, null, BlockPos.ZERO, 16));
        assertFalse(BlockScanner.isExposedSurface(null, null, BlockPos.ZERO));

        // 3. Faint-particle-only invisibility observation jitter stays bounded and time-coherent
        java.util.UUID invId = java.util.UUID.fromString("12345678-1234-5678-1234-567812345678");
        net.minecraft.world.phys.Vec3 truePos = new net.minecraft.world.phys.Vec3(10.0, 64.0, -5.0);
        assertEquals(truePos, TacticalBlackboard.perturbParticleObservation(truePos, invId, 1000L, 0.0));
        net.minecraft.world.phys.Vec3 noisyA = TacticalBlackboard.perturbParticleObservation(truePos, invId, 1000L, 1.1);
        net.minecraft.world.phys.Vec3 noisyB = TacticalBlackboard.perturbParticleObservation(truePos, invId, 1050L, 1.1);
        assertEquals(noisyA, noisyB, "Particle cloud centroid should remain coherent within the same 450ms bucket");
        double errHoriz = Math.hypot(noisyA.x - truePos.x, noisyA.z - truePos.z);
        assertTrue(errHoriz > 1e-4 && errHoriz <= 1.1 + 1e-6, "Horizontal particle jitter must stay within sigma=1.1");

        // 4. Unified KLM-GOMS GUI motor-time law T(n) = 6 + 3*n + 4
        assertEquals(10, WorkstationSession.computeKlmGuiTicks(0));
        assertEquals(13, WorkstationSession.computeKlmGuiTicks(1));
        assertEquals(40, WorkstationSession.computeKlmGuiTicks(10));
        assertEquals(91, WorkstationSession.computeKlmGuiTicks(27));

        // 5. ChannelArbiter runtime channel ownership guard
        ChannelArbiter arbiter = new ChannelArbiter();
        assertNull(arbiter.getActiveExecutingChannel());
        assertFalse(arbiter.selectHotbarSlot(null, 0));
        ChannelArbiter.Channel[] observedDuringMove = {null};
        ChannelArbiter.Channel[] observedDuringMain = {null};
        arbiter.beginTick();
        arbiter.submit(ChannelArbiter.Channel.MOVE, 50, 0, "test_move",
            () -> observedDuringMove[0] = arbiter.getActiveExecutingChannel());
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 50, 0, "test_main",
            () -> observedDuringMain[0] = arbiter.getActiveExecutingChannel());
        arbiter.commit();
        assertEquals(ChannelArbiter.Channel.MOVE, observedDuringMove[0]);
        assertEquals(ChannelArbiter.Channel.MAINHAND, observedDuringMain[0]);
        assertNull(arbiter.getActiveExecutingChannel());

        // 6. BridgeServer safe JSON primitive parsing & bounded line reader
        JsonObject hostile = BridgeServer.parseBridgeFrame("{\"type\":{\"nested\":1},\"token\":[\"a\"],\"lifeEpoch\":{\"bad\":true}}");
        assertNotNull(hostile);
        assertEquals("", BridgeServer.getStr(hostile, "type", ""));
        assertEquals("", BridgeServer.getStr(hostile, "token", ""));
        assertNull(BridgeServer.getLongOrNull(hostile, "lifeEpoch"));
        assertNull(BridgeServer.parseBridgeFrame("[1,2,3]"));

        try (var br = new java.io.BufferedReader(new java.io.StringReader("hello\r\nworld\n"))) {
            assertEquals("hello", BridgeServer.readBoundedLine(br, 64));
            assertEquals("world", BridgeServer.readBoundedLine(br, 64));
            assertNull(BridgeServer.readBoundedLine(br, 64));
        }
        try (var br = new java.io.BufferedReader(new java.io.StringReader("0123456789ABCDEF\n"))) {
            assertThrows(java.io.IOException.class, () -> BridgeServer.readBoundedLine(br, 8));
        }

        // 7. BridgeServer least-privilege admin command allowlist
        List<String> allow = AgentConfig.DEFAULT_ALLOWED_ADMIN_COMMANDS;
        assertTrue(BridgeServer.isAllowedAdminCommand("tp @s 0 64 0", allow));
        assertTrue(BridgeServer.isAllowedAdminCommand("/time set day", allow));
        assertTrue(BridgeServer.isAllowedAdminCommand("minecraft:weather clear", allow));
        assertTrue(BridgeServer.isAllowedAdminCommand("lumina status", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("stop", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("/op EvilUser", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("ban Player1", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("execute as @a run stop", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("function evil:exploit", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("save-off", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("tp 0 64 0\nstop", allow));
        assertFalse(BridgeServer.isAllowedAdminCommand("   ", allow));
    }

    @Test
    void tickBudgetUrgentBypassColumnSkyCacheAndSnapshotInvalidationPreventMainThreadSpikes() {
        // 1. Column-cached open-sky / known-cache gate (zero BlockPos alloc, zero level.clip)
        SubjectiveWorldView wv = new SubjectiveWorldView();
        assertTrue(wv.isKnownOrOpenSky(10, 63, -5, 64), "Surface block below open sky (y+1 == colSkyY) must pass");
        assertFalse(wv.isKnownOrOpenSky(10, 40, -5, 64), "Unseen underground block (y+1 < colSkyY) must stay hidden");
        wv.markSectorSeen(10, 40, -5, System.currentTimeMillis());
        assertTrue(wv.isKnownOrOpenSky(10, 40, -5, 64), "Observed underground sector must be retrievable from cache");

        // 2. High-priority urgent bypass vs budgeted heavy command lane
        assertTrue(BridgeServer.isUrgentCommand("stop"));
        assertTrue(BridgeServer.isUrgentCommand("tactical_intent"));
        assertTrue(BridgeServer.isUrgentCommand("say"));
        assertTrue(BridgeServer.isUrgentCommand("get_state"));
        assertFalse(BridgeServer.isUrgentCommand("find_blocks"));
        assertFalse(BridgeServer.isUrgentCommand("scan_surface"));
        assertFalse(BridgeServer.isUrgentCommand("goto"));
        assertEquals(0.0, BridgeServer.commandBudgetCost("stop"), 1e-6);
        assertEquals(1.0, BridgeServer.commandBudgetCost("find_blocks"), 1e-6);
        assertEquals(1.0, BridgeServer.commandBudgetCost("scan_surface"), 1e-6);
        assertEquals(1.0, BridgeServer.commandBudgetCost("goto"), 1e-6);
        assertEquals(0.35, BridgeServer.commandBudgetCost("follow"), 1e-6);

        // 3. Per-tick cost & 5ms time budget prevents multi-tool bursts from stalling a single 50ms tick
        assertTrue(BridgeServer.shouldContinueHeavyDrain(0.0, 0L, 1.0, 5_000_000L),
            "First heavy command in a tick must always make forward progress");
        assertFalse(BridgeServer.shouldContinueHeavyDrain(1.0, 1_000_000L, 1.0, 5_000_000L),
            "After 1 heavy scan (cost=1.0), further heavy commands defer to next tick");
        assertTrue(BridgeServer.shouldContinueHeavyDrain(0.35, 1_000_000L, 1.0, 5_000_000L),
            "Lightweight budgeted commands under 5ms can pack within the tick budget");
        assertFalse(BridgeServer.shouldContinueHeavyDrain(0.35, 5_000_000L, 1.0, 5_000_000L),
            "Exceeding 5ms wall-clock budget immediately defers remaining commands to next tick");

        // 4. Short-TTL snapshot cache strictly invalidates on TTL expiry, lifeEpoch, dimension, HP/hurtTime, or online change
        var baseKey = new BridgeServer.SnapshotCacheKey(5L, 12L, "minecraft:overworld", 42, 200, false, 20, true);
        assertTrue(BridgeServer.isSnapshotCacheValid(baseKey, baseKey, 1000L, 1180L, 200L),
            "Identical key within 200ms TTL should hit snapshot cache");
        assertFalse(BridgeServer.isSnapshotCacheValid(baseKey, baseKey, 1000L, 1201L, 200L),
            "Snapshot past 200ms TTL must expire");
        assertFalse(BridgeServer.isSnapshotCacheValid(baseKey,
            new BridgeServer.SnapshotCacheKey(6L, 12L, "minecraft:overworld", 42, 200, false, 20, true), 1000L, 1050L, 200L),
            "lifeEpoch change must immediately invalidate snapshot cache");
        assertFalse(BridgeServer.isSnapshotCacheValid(baseKey,
            new BridgeServer.SnapshotCacheKey(5L, 12L, "minecraft:the_nether", 42, 200, false, 20, true), 1000L, 1050L, 200L),
            "Dimension change must immediately invalidate snapshot cache");
        assertFalse(BridgeServer.isSnapshotCacheValid(baseKey,
            new BridgeServer.SnapshotCacheKey(5L, 12L, "minecraft:overworld", 42, 180, true, 20, true), 1000L, 1050L, 200L),
            "Taking damage (hp/hurtTime) must immediately invalidate snapshot cache");
        assertFalse(BridgeServer.isSnapshotCacheValid(baseKey,
            new BridgeServer.SnapshotCacheKey(5L, 12L, "minecraft:overworld", -1, 0, false, 0, false), 1000L, 1050L, 200L),
            "Online -> offline transition must immediately invalidate snapshot cache");
    }

    @Test
    void continuousCapabilityManifoldEffectiveThreatAnd3dWeaponUtilityEliminateUnderwaterStandoff() {
        // 1. Entity Capability Manifold: Player (block-manipulator) vs Ground NPC vs Ranged vs Flyer
        ThreatProfile playerProf = new ThreatProfile(3.0, false, 0.95, 1.0, 0.30, false, true);
        ThreatProfile zombieProf = new ThreatProfile(2.72, false, 0.35, 0.4, 0.23, false, false);
        ThreatProfile skeletonProf = new ThreatProfile(2.5, true, 0.35, 0.6, 0.25, false, false);
        ThreatProfile phantomProf = new ThreatProfile(2.4, false, 1.0, 0.5, 0.35, false, false);
        assertEquals(1.0, playerProf.capabilityManifold(false), 1e-6);
        assertEquals(0.0, zombieProf.capabilityManifold(true), 1e-6);
        assertEquals(0.85, skeletonProf.capabilityManifold(true), 1e-6);
        assertEquals(0.0, skeletonProf.capabilityManifold(false), 1e-6);
        assertEquals(0.90, phantomProf.capabilityManifold(false), 1e-6);

        // 2. Continuous Empirical Engagement Activity relaxation (no step timers!)
        double act = 1.0;
        for (int i = 0; i < 15; i++) {
            act = TacticalBlackboard.updateEngagementActivity(act, 0.0, false, false, 1.0);
        }
        assertTrue(act < 0.12 && act >= 0.02, "Stalled target activity must smoothly relax toward 0.02 (got " + act + ")");
        double recharged = TacticalBlackboard.updateEngagementActivity(act, 2.0, false, false, 1.0);
        assertTrue(recharged > 0.85, "Real closing speed must rapidly recharge engagement activity (got " + recharged + ")");

        // 3. Unified R_eff(e): Player vs Point-Blank Stationary Zombie vs Swelling Creeper vs Trapped Underwater Zombie
        double rPlayerUnderwater = TacticalBlackboard.computeEffectiveThreatReachability(
            3.35, 64.0, 61.5, false, true, true, false, 3.0, playerProf.capabilityManifold(true), act
        );
        assertEquals(1.0, rPlayerUnderwater, 1e-6, "Player in water remains full threat due to block-manipulation capability");

        double rPointBlankZombie = TacticalBlackboard.computeEffectiveThreatReachability(
            2.1, 64.0, 64.0, false, false, true, false, zombieProf.effectiveReach(), 0.0, act
        );
        assertTrue(rPointBlankZombie > 0.90,
            "Point-blank zombie already swinging at 2.1m must stay high threat even when v_close=0 (got " + rPointBlankZombie + ")");

        double rSwellingCreeper = TacticalBlackboard.computeEffectiveThreatReachability(
            4.2, 64.0, 64.0, false, false, true, true, 2.5, 0.0, act
        );
        assertEquals(1.0, rSwellingCreeper, 1e-6, "Swelling Creeper standing still must remain R_eff=1.0");

        double rTrappedUnderwaterZombie = TacticalBlackboard.computeEffectiveThreatReachability(
            3.35, 64.0, 61.5, false, true, true, false, zombieProf.effectiveReach(), 0.0, act
        );
        assertTrue(rTrappedUnderwaterZombie < 0.12,
            "Stalled underwater zombie 2.5m below dry shore must smoothly drop below 0.12 (got " + rTrappedUnderwaterZombie + ")");

        // 4. Common-currency uCombat vs Fishing (~0.48): trapped underwater zombie yields cleanly to fishing!
        double uFishingBaseline = 0.48;
        double uTrappedZombie = AgentController.computeCombatUtility(false, true, 3.35, rTrappedUnderwaterZombie, 0.0, 1.0);
        double uActivePlayer = AgentController.computeCombatUtility(false, true, 3.35, rPlayerUnderwater, 0.0, 1.0);
        double uExplicitOrder = AgentController.computeCombatUtility(true, true, 3.35, rTrappedUnderwaterZombie, 0.0, 1.0);
        assertTrue(uTrappedZombie < uFishingBaseline - 0.15,
            "Trapped underwater zombie uCombat (" + uTrappedZombie + ") must fall cleanly below fishing (" + uFishingBaseline + ")");
        assertTrue(uActivePlayer > uFishingBaseline + 0.30,
            "Hostile player at 3.35m must dominate fishing (got " + uActivePlayer + ")");
        assertTrue(uExplicitOrder > 0.85,
            "Explicit attack command must remain high priority even on underwater targets");

        // 5. 3D Melee Engagement Factor in IAUS [0, 1] scale
        double fCloseDry = WeaponArsenal.computeMeleeRangeFactor(2.8, 0.1, false, false, false);
        double fUnderwaterBank = WeaponArsenal.computeMeleeRangeFactor(3.4, 2.4, true, false, false);
        assertTrue(fCloseDry > 0.80, "Within 3.05m dry strike reach melee factor must stay high (got " + fCloseDry + ")");
        assertTrue(fUnderwaterBank < 0.45, "Beyond 3.05m across shore-water elevation gap melee factor must decay smoothly (got " + fUnderwaterBank + ")");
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
    void continuousSurvivalMathSoftmaxIntentDistanceStorageAndStalemateInvariants() {
        // 1. Vanilla CombatRules armor + toughness + Protection EPF + armor-bypassing fall lethality
        double nakedDmg = CombatSurvivalMath.netDamageAfterArmorAndProtection(10.0, 0.0, 0.0, 0);
        double diamondProt4Dmg = CombatSurvivalMath.netDamageAfterArmorAndProtection(10.0, 20.0, 8.0, 16);
        assertEquals(10.0, nakedDmg, 1e-6);
        assertTrue(diamondProt4Dmg > 0.9 && diamondProt4Dmg < 1.25,
            "Diamond Prot IV must mitigate 10 raw dmg to ~1.08 net (got " + diamondProt4Dmg + ")");

        double nakedRisk = CombatSurvivalMath.computeTotemRiskIndex(10.0, 0.0, 0.0, nakedDmg);
        double armoredRisk = CombatSurvivalMath.computeTotemRiskIndex(10.0, 0.0, 0.0, diamondProt4Dmg);
        assertTrue(nakedRisk >= 0.72, "Naked 10 HP facing 10 raw dmg must trigger emergency Totem (" + nakedRisk + ")");
        assertTrue(armoredRisk < 0.20, "Diamond Prot IV 10 HP facing 10 raw dmg must NOT panic-swap Totem (" + armoredRisk + ")");

        // Fall damage bypasses armor (only Protection EPF=16 -> 0.36x)
        double fallNet = CombatSurvivalMath.predictImminentFallNetDamage(24.0, -0.5, 0.36, 1.0, 0, false);
        double fallRisk = CombatSurvivalMath.computeTotemRiskIndex(10.0, 0.0, fallNet, 0.0);
        assertTrue(fallRisk >= 0.72, "Armored 10 HP in a 24-block fall must still trigger emergency Totem (" + fallRisk + ")");

        // Hysteresis band for offhand Totem <-> Shield
        assertFalse(LoadoutPrepPlanner.shouldPreferOffhandTotem(false, 0.45, 0.70), "Below 0.55 enter threshold stays Shield");
        assertTrue(LoadoutPrepPlanner.shouldPreferOffhandTotem(false, 0.60, 0.55), "At >=0.55 switches to Totem");
        assertTrue(LoadoutPrepPlanner.shouldPreferOffhandTotem(true, 0.40, 0.75), "Inside hysteresis band keeps Totem");
        assertFalse(LoadoutPrepPlanner.shouldPreferOffhandTotem(true, 0.20, 0.75), "Low risk + recovered HP returns to Shield");

        // 2. EHP-aware melee reactive shield margin
        double nakedShieldMargin = CombatSurvivalMath.computeMeleeShieldMargin(6.0, 14.0, 0.35, 3.0, 0.85, 0.05, true);
        double armoredShieldMargin = CombatSurvivalMath.computeMeleeShieldMargin(0.9, 12.0, 0.45, 3.0, 0.85, 0.05, true);
        double fullChargeShieldMargin = CombatSurvivalMath.computeMeleeShieldMargin(2.5, 16.0, 0.98, 3.0, 0.85, 0.05, true);
        assertTrue(nakedShieldMargin > 0.0, "Naked 14 HP mid-cooldown under heavy rush must raise shield (" + nakedShieldMargin + ")");
        assertTrue(armoredShieldMargin < 0.0, "Armored 12 HP taking scratch damage should keep swinging (" + armoredShieldMargin + ")");
        assertTrue(fullChargeShieldMargin < 0.0, "Full swing charge should not cancel for moderate damage (" + fullChargeShieldMargin + ")");

        // 3. Unified TTK hunting survival margin
        double armoredAxeVsSkeleton = CombatSurvivalMath.computeHuntSurvivalMargin(12.0, 0.0, 7.2, 20.0, 0.65, 2.2);
        double nakedHurtVsSkeleton = CombatSurvivalMath.computeHuntSurvivalMargin(11.0, 0.0, 9.6, 20.0, 2.6, 2.7);
        assertTrue(armoredAxeVsSkeleton >= 2.2, "Armored axe hunter vs Skeleton must be favorable (" + armoredAxeVsSkeleton + ")");
        assertTrue(nakedHurtVsSkeleton < 2.2, "Naked low-HP rush vs Skeleton must be rejected (" + nakedHurtVsSkeleton + ")");

        // 4. Softmax opponent intent posterior (no hard waterfall clobbering!)
        var neutralP = TacticalCombatSystem.computeIntentSoftmax(0, 0.0, 8.0, 0.0, 0.0, 0);
        double sumP = neutralP.values().stream().mapToDouble(Double::doubleValue).sum();
        assertEquals(1.0, sumP, 1e-6, "Intent posterior must sum to 1.0");
        assertTrue(neutralP.get(TacticalCombatSystem.OpponentIntent.NEUTRAL) > 0.45, "Idle target must be NEUTRAL-dominant");

        var overlapP = TacticalCombatSystem.computeIntentSoftmax(14, -0.15, 7.0, 0.16, 2.6, 0);
        assertTrue(overlapP.get(TacticalCombatSystem.OpponentIntent.RETREATING_HEAL) > 0.20
                && overlapP.get(TacticalCombatSystem.OpponentIntent.TERRAIN_EXPLOIT) > 0.20,
            "Overlapping heal + high-ground signals must coexist smoothly: " + overlapP);

        var rushP = TacticalCombatSystem.computeIntentSoftmax(0, 0.22, 4.0, 0.0, 0.0, 0);
        assertTrue(rushP.get(TacticalCombatSystem.OpponentIntent.AGGRESSIVE_RUSH) > 0.50,
            "Fast closing melee opponent must yield high AGGRESSIVE_RUSH posterior: " + rushP);

        // 5. Smooth crossbow reload exposure (no cliff jump across dist=6.0)
        double expNear = WeaponArsenal.computeCrossbowReloadExposureFactor(false, false, 1.25, 0.60);
        double expMid = WeaponArsenal.computeCrossbowReloadExposureFactor(false, false, 1.25, 1.25);
        double expFar = WeaponArsenal.computeCrossbowReloadExposureFactor(false, false, 1.25, 2.20);
        assertTrue(expNear < expMid && expMid < expFar,
            "Uncharged crossbow exposure factor must increase smoothly with melee engagement time");
        assertEquals(1.0, WeaponArsenal.computeCrossbowReloadExposureFactor(true, false, 0.0, 0.2), 1e-6);
        assertEquals(1.0, WeaponArsenal.computeCrossbowReloadExposureFactor(false, true, 1.25, 0.2), 1e-6);

        // 6. Distance-coupled homestead storage threshold, combined risk, and signed-velocity stalemate integrator
        double nearStore = HomesteadManager.computeDistanceCoupledStoreThreshold(5.0);
        double farStore = HomesteadManager.computeDistanceCoupledStoreThreshold(200.0);
        assertTrue(nearStore < 0.46, "Near home (5m) should store opportunistically (" + nearStore + ")");
        assertTrue(farStore > 0.78 && farStore < 0.86, "200m expedition should wait until near-full (" + farStore + ")");
        assertTrue(HomesteadManager.computeCombinedHomesteadRisk(0.60, 0.90) >= 0.68,
            "Repeated theft trust deficit + moderate insecurity must cross combined risk alert threshold");

        // Back-and-forth +-4m kiting oscillation over 7s must accumulate stalemate instead of resetting!
        double vEma = 0.0;
        double accum = 0.0;
        double prevD = 12.0;
        for (int step = 1; step <= 140; step++) { // 7.0s at 20Hz
            double d = 12.0 + 4.0 * Math.sin(step * 0.12);
            double[] next = AgentController.stepStalemateIntegrator(prevD, d, 0.05, vEma, accum, false);
            vEma = next[0];
            accum = next[1];
            prevD = d;
        }
        assertTrue(accum >= 4.5, "Oscillating +-4m kiting loop must accumulate stalemate (got " + accum + ")");

        // Sustained unidirectional closing (-2.5 m/s) must NOT accumulate stalemate
        double vChase = 0.0;
        double accumChase = 0.0;
        double dChase = 30.0;
        for (int step = 1; step <= 100; step++) {
            double nextD = dChase - 0.125;
            double[] next = AgentController.stepStalemateIntegrator(dChase, nextD, 0.05, vChase, accumChase, false);
            vChase = next[0];
            accumChase = next[1];
            dChase = nextD;
        }
        assertTrue(accumChase < 1.0, "Sustained unidirectional chase must keep stalemate near zero (got " + accumChase + ")");
    }

    @Test
    void drownedRangedGatingOrthogonalActivityReachabilityAndAquaticNonCliffInvariants() {
        // 1. Weapon-gated RangedAttackMob inference: unarmed Drowned must NOT be flagged ranged!
        assertFalse(ThreatProfile.inferHasRangedCapability(false, true, true),
            "Unarmed Drowned/Skeleton/Pillager must NOT be marked hasRanged");
        assertTrue(ThreatProfile.inferHasRangedCapability(true, true, true),
            "Trident-holding Drowned or Bow Skeleton must be marked hasRanged");
        assertTrue(ThreatProfile.inferHasRangedCapability(false, true, false),
            "Innate RangedAttackMob (e.g. Witch/Breeze) must remain hasRanged");

        // 2. Orthogonal R_eff decoupling: idle distant Trident Drowned yields to fishing; aiming Trident Drowned triggers combat!
        double rIdleTridentDrowned = TacticalBlackboard.computeEffectiveThreatReachability(
            14.0, 64.0, 61.5, false, true, true, false, 2.7, 0.85, 0.15
        );
        double rAimingTridentDrowned = TacticalBlackboard.computeEffectiveThreatReachability(
            14.0, 64.0, 61.5, false, true, true, false, 2.7, 0.85, 1.0
        );
        double uFishing = 0.48;
        double uIdleDrowned = AgentController.computeCombatUtility(false, true, 14.0, rIdleTridentDrowned, 0.0, 1.0);
        double uAimingDrowned = AgentController.computeCombatUtility(false, true, 14.0, rAimingTridentDrowned, 0.0, 1.0);
        assertTrue(rIdleTridentDrowned <= 0.14, "Idle distant Trident Drowned must drop below 0.14 (got " + rIdleTridentDrowned + ")");
        assertTrue(uIdleDrowned < uFishing - 0.18,
            "Idle distant Trident Drowned uCombat (" + uIdleDrowned + ") must NOT interrupt fishing (" + uFishing + ")");
        assertTrue(rAimingTridentDrowned >= 0.84 && uAimingDrowned > uFishing + 0.15,
            "Actively aiming Trident Drowned must immediately dominate fishing (r=" + rAimingTridentDrowned + ", u=" + uAimingDrowned + ")");

        // Neutral-cautious initial belief prior (0.30) charges rapidly (>0.75 in 0.6s) when hostile actively aims/closes
        var freshBelief = new TacticalBlackboard.EntityBelief(
            java.util.UUID.randomUUID(), "Drowned", "drowned", false, new net.minecraft.world.phys.Vec3(0, 62, 14)
        );
        assertEquals(0.30, freshBelief.engagementActivity, 1e-6);
        double fastCharge = TacticalBlackboard.updateEngagementActivity(freshBelief.engagementActivity, 0.0, true, false, 0.6);
        assertTrue(fastCharge > 0.75, "Aiming ranged must charge engagementActivity rapidly from 0.30 prior (got " + fastCharge + ")");

        // 3. Deep water column is NEVER an air cliff (prevents water hardVeto ping-pong!)
        assertFalse(TacticalCombatSystem.isAirCliffColumn(true, true, true, true, true),
            "4-block deep water column must NOT be classified as a lethal cliff");
        assertTrue(TacticalCombatSystem.isAirCliffColumn(true, true, true, true, false),
            "4-block dry air drop must still be classified as a cliff");

        // 4. Aquatic self-ranged alignment: Bow & uncharged Crossbow penalized in water; Trident & charged Crossbow stay 1.0
        assertTrue(WeaponArsenal.computeAquaticSelfRangedFactor(true, WeaponArsenal.WeaponKind.BOW, false) < 0.60);
        assertTrue(WeaponArsenal.computeAquaticSelfRangedFactor(true, WeaponArsenal.WeaponKind.CROSSBOW, false) < 0.60);
        assertEquals(1.0, WeaponArsenal.computeAquaticSelfRangedFactor(true, WeaponArsenal.WeaponKind.CROSSBOW, true), 1e-6);
        assertEquals(1.0, WeaponArsenal.computeAquaticSelfRangedFactor(true, WeaponArsenal.WeaponKind.TRIDENT, false), 1e-6);
        assertEquals(1.0, WeaponArsenal.computeAquaticSelfRangedFactor(false, WeaponArsenal.WeaponKind.BOW, false), 1e-6);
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
    void highOreInteractPillarScaffoldDagAndCalmEquilibriumRebalanceInvariants() {
        // 1. InteractTarget goalSurf contract & zero-phantom-tax Tier-1 pillar cost
        var ceilingOre = new BlockPos(10, 55, 10);
        var interactGoal = new NavigationGoal.InteractTarget(ceilingOre, 3.9, null);
        double resolvedY = Pathfinder.resolveGoalSurfaceY(interactGoal, 50.0);
        assertEquals(55.5 - MovementPhysics.entityEyeHeight(), resolvedY, 1e-6,
            "InteractTarget goalSurf must stay eye-aligned to ceiling ore instead of snapping to unrelated floor y=50");

        double wildFirstPillar = Pathfinder.computePillarStepCost(false, 16.0, 0.0, false);
        double wildSecondPillar = Pathfinder.computePillarStepCost(true, 16.0, 0.0, false);
        double buildNearPillar = Pathfinder.computePillarStepCost(false, 16.0, 0.50, false);
        assertEquals(24.0, wildFirstPillar, 1e-6, "Wilderness Tier-1 first pillar must carry lean 8.0 startup & 0.0 anthro tax");
        assertEquals(16.0, wildSecondPillar, 1e-6, "Consecutive pillar step pays zero extra startup tax");
        assertTrue(buildNearPillar > 120.0, "Player-built area (phi=0.50) must retain steep exponential pillar protection");

        int reqPillars = MarginalOpportunityEvaluator.estimateRequiredPillarBlocks(55, 50.0, 0.75);
        assertEquals(2, reqPillars, "Ceiling ore 5 blocks above 0.75m-eye bot needs 2 pillar blocks");
        assertTrue(MarginalOpportunityEvaluator.computePillarDetourSeconds(2, 0.9)
            > MarginalOpportunityEvaluator.computePillarDetourSeconds(2, 0.1));

        // 2. Pre-baked 2x2 Scaffold-Amplification DAG (isomorphic to Fuel DAG, zero hardcoded item IDs)
        Map<net.minecraft.world.item.Item, List<TechTreePlanner.CraftRule>> syntheticRecipes = new HashMap<>();
        syntheticRecipes.put(Items.OAK_PLANKS, List.of(new TechTreePlanner.CraftRule(
            "test:oak_planks", Items.OAK_PLANKS, 4, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 1, List.of(Items.OAK_LOG)))
        )));
        syntheticRecipes.put(Items.BAMBOO_PLANKS, List.of(new TechTreePlanner.CraftRule(
            "test:bamboo_planks", Items.BAMBOO_PLANKS, 2, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 1, List.of(Items.BAMBOO_BLOCK)))
        )));
        syntheticRecipes.put(Items.OAK_WOOD, List.of(new TechTreePlanner.CraftRule(
            "test:oak_wood", Items.OAK_WOOD, 3, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 4, List.of(Items.OAK_LOG)))
        )));
        syntheticRecipes.put(Items.STONE_BRICKS, List.of(new TechTreePlanner.CraftRule(
            "test:stone_bricks", Items.STONE_BRICKS, 4, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 4, List.of(Items.COBBLESTONE)))
        )));
        syntheticRecipes.put(Items.IRON_INGOT, List.of(new TechTreePlanner.CraftRule(
            "test:iron_ingot", Items.IRON_INGOT, 9, false,
            List.of(new TechTreePlanner.IngredientSlot(null, 1, List.of(Items.IRON_BLOCK)))
        )));
        syntheticRecipes.put(Items.OAK_SLAB, List.of(new TechTreePlanner.CraftRule(
            "test:oak_slab", Items.OAK_SLAB, 6, true, // requires 3x3 table
            List.of(new TechTreePlanner.IngredientSlot(null, 3, List.of(Items.OAK_PLANKS)))
        )));

        var scafDag = TechTreePlanner.bakeScaffoldAmplificationDag(
            syntheticRecipes,
            it -> it == Items.OAK_LOG || it == Items.OAK_PLANKS || it == Items.BAMBOO_BLOCK
                || it == Items.BAMBOO_PLANKS || it == Items.OAK_WOOD
                || it == Items.COBBLESTONE || it == Items.STONE_BRICKS || it == Items.IRON_BLOCK
        );
        assertTrue(scafDag.containsKey(Items.OAK_LOG) && scafDag.get(Items.OAK_LOG).outputCount() == 4,
            "1x OAK_LOG -> 4x OAK_PLANKS (4x) must emerge in Scaffold DAG");
        assertTrue(scafDag.containsKey(Items.BAMBOO_BLOCK) && scafDag.get(Items.BAMBOO_BLOCK).outputCount() == 2,
            "1x BAMBOO_BLOCK -> 2x BAMBOO_PLANKS (2x) must emerge in Scaffold DAG");
        assertFalse(scafDag.containsKey(Items.COBBLESTONE), "4:4 Stone Bricks (1.0x) must NOT be baked");
        assertFalse(scafDag.containsKey(Items.IRON_BLOCK), "Non-block Iron Ingot output must NOT be baked");
        assertFalse(scafDag.containsKey(Items.OAK_PLANKS), "3x3-only Slab recipe must NOT be baked");

        // 3. Cave rocks valuation & strict terrain-block monotonicity (1 Diorite > 64 Planks >> 64 Hotbar Logs)
        assertEquals(1.0, MovementPhysics.intrinsicMaterialValue(Blocks.DIORITE.defaultBlockState()), 1e-6);
        assertEquals(1.0, MovementPhysics.intrinsicMaterialValue(Blocks.ANDESITE.defaultBlockState()), 1e-6);
        assertEquals(1.0, MovementPhysics.intrinsicMaterialValue(Blocks.GRANITE.defaultBlockState()), 1e-6);
        assertEquals(1.0, MovementPhysics.intrinsicMaterialValue(Blocks.TUFF.defaultBlockState()), 1e-6);
        assertTrue(MovementPhysics.intrinsicMaterialValue(Blocks.OAK_LOG.defaultBlockState())
            >= 4.0 * MovementPhysics.intrinsicMaterialValue(Blocks.OAK_PLANKS.defaultBlockState()) + 8.0);

        double sc1Diorite = LogicalRoleCatalog.scoreTerrainBlockStack(new net.minecraft.world.item.ItemStack(Items.DIORITE, 1), false);
        double sc64Planks = LogicalRoleCatalog.scoreTerrainBlockStack(new net.minecraft.world.item.ItemStack(Items.OAK_PLANKS, 64), true);
        double sc1Plank = LogicalRoleCatalog.scoreTerrainBlockStack(new net.minecraft.world.item.ItemStack(Items.OAK_PLANKS, 1), false);
        double sc64LogsHot = LogicalRoleCatalog.scoreTerrainBlockStack(new net.minecraft.world.item.ItemStack(Items.OAK_LOG, 64), true);
        assertTrue(sc1Diorite > sc64Planks, "1 Diorite (" + sc1Diorite + ") must strictly beat 64 Planks (" + sc64Planks + ")");
        assertTrue(sc1Plank > sc64LogsHot, "1 Plank (" + sc1Plank + ") must strictly beat 64 hotbar Logs (" + sc64LogsHot + ")");

        // 4. Calm-Window Optimal Scaffold Equilibrium Rebalancing (KKT marginal condition)
        assertFalse(ResourceShadowPricing.shouldProactivelyExpandLogToPlanks(40, 36, 16, 4, 12, true, true),
            "Abundant rocks (40 >= 36) must NOT proactively convert any logs");
        assertFalse(ResourceShadowPricing.shouldProactivelyExpandLogToPlanks(0, 18, 4, 4, 12, true, false),
            "Logs at/below raw reserve (4 <= 4) must be protected");
        assertFalse(ResourceShadowPricing.shouldProactivelyExpandLogToPlanks(0, 18, 20, 4, 2, true, false),
            "Nearly-full bag needing a new slot (empty=2) must NOT bloat inventory");

        // Simulate calm equilibrium convergence from (ready=4, logs=16, target=18) -> converts a few logs & stops!
        int simReady = 4;
        int simLogs = 16;
        int converted = 0;
        for (int step = 0; step < 10; step++) {
            boolean needsNew = (step == 0);
            if (!ResourceShadowPricing.shouldProactivelyExpandLogToPlanks(simReady, 18, simLogs, 4, 12, needsNew, false)) {
                break;
            }
            simLogs--;
            simReady += 4;
            converted++;
        }
        assertTrue(converted >= 2 && converted <= 5,
            "Equilibrium rebalance must convert a bounded subset of surplus logs (converted=" + converted + ")");
        assertTrue(simReady >= 12 && simLogs >= 10,
            "Equilibrium must reach healthy ready scaffold (" + simReady + ") while preserving log surplus (" + simLogs + ")");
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
    void unifiedMiningLineOfSightAndProgressGatedStallBreakerInvariants() {
        SimpleMapWorld world = new SimpleMapWorld();
        BlockPos target = new BlockPos(0, 64, 3);
        BlockPos wall = new BlockPos(0, 64, 2);
        net.minecraft.world.phys.Vec3 eye = new net.minecraft.world.phys.Vec3(0.5, 64.62, 0.5);
        world.set(target, Blocks.IRON_ORE.defaultBlockState());
        world.set(wall, Blocks.DEEPSLATE.defaultBlockState());

        // 1. Target is only 2.5m away (< INTERACT_REACH=4.25m) but occluded by wall -> MUST be false!
        assertTrue(eye.distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(target)) < MovementPhysics.INTERACT_REACH);
        assertFalse(MovementExecutor.hasMiningLineOfSight(world, eye, target, MovementPhysics.INTERACT_REACH, null),
            "Occluded block within Euclidean reach MUST fail unified OUTLINE raycast gate");

        // 2. Removing the occluding block restores unobstructed sightline
        world.set(wall, Blocks.AIR.defaultBlockState());
        assertTrue(MovementExecutor.hasMiningLineOfSight(world, eye, target, MovementPhysics.INTERACT_REACH, null),
            "Unobstructed block within INTERACT_REACH must pass unified OUTLINE raycast gate");

        // 3. Suffocation rescue parity: eye physically inside target satisfies BOTH hasMiningLineOfSight and InteractTarget
        net.minecraft.world.phys.Vec3 insideEye = new net.minecraft.world.phys.Vec3(0.5, 64.5, 3.5);
        assertTrue(MovementExecutor.hasMiningLineOfSight(world, insideEye, target, MovementPhysics.INTERACT_REACH, null),
            "Eye inside target block must pass hasMiningLineOfSight for suffocation rescue");
        assertTrue(NavigationGoal.InteractTarget.of(target, null)
                .isSatisfied(null, 0.5, 64.5 - MovementPhysics.entityEyeHeight(), 3.5),
            "InteractTarget must match hasMiningLineOfSight suffocation-inside-block rule");

        // 4. Strict nested hysteresis inequality: nav < outer < inner (eliminating edge ping-pong)
        double navReach = NavigationGoal.InteractTarget.of(target, null).maxReach();
        assertTrue(navReach < MovementPhysics.INTERACT_REACH
                && MovementPhysics.INTERACT_REACH < MovementPhysics.BLOCK_INTERACT_REACH,
            "Reach envelopes must strictly nest: nav=" + navReach
                + " < outer=" + MovementPhysics.INTERACT_REACH
                + " < inner=" + MovementPhysics.BLOCK_INTERACT_REACH);

        // 5. Progress-gated mining liveness: never-advanced / unbreakable / wrong-block / stale ticks MUST NOT reset stall!
        BlockPos other = new BlockPos(1, 64, 3);
        assertFalse(MovementExecutor.isMiningAdvanceRecent(null, Long.MIN_VALUE, target, 100L),
            "Unstarted or LOS-rejected mining must NOT count as active progress");
        assertFalse(AgentController.isExplicitBreakActivelyProgressing(false, false),
            "Stalled/unbreakable mining must let explicit block-task circuit breaker increment");
        assertTrue(MovementExecutor.isMiningAdvanceRecent(target, 100L, target, 100L));
        assertTrue(MovementExecutor.isMiningAdvanceRecent(target, 100L, target, 102L));
        assertTrue(AgentController.isExplicitBreakActivelyProgressing(false, true),
            "Genuine Phase-2 crack progress must keep stall breaker reset");
        assertFalse(MovementExecutor.isMiningAdvanceRecent(target, 100L, target, 103L),
            "Mining with no advance for >2 ticks must stop resetting stall timers");
        assertFalse(MovementExecutor.isMiningAdvanceRecent(other, 102L, target, 102L),
            "Progress on a different block must not mask stall on current target");
        assertTrue(AgentController.isExplicitBreakActivelyProgressing(true, false),
            "Active container draining before break must keep explicit task alive");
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

    @Test
    void dryGroundedMiningProgressCavityWallRevealAndColdStartCavernReturnInvariants() {
        // 1. Dry-grounded planning mining ticks: stone pickaxe (speed=4.0) vs deepslate (3.0) & deepslate_iron_ore (4.5)
        float deepslateProg = MovementPhysics.computeDryGroundedDestroyProgress(3.0f, 4.0f, 0, -1, -1, true);
        int deepslateTicks = (int) Math.ceil(1.0f / deepslateProg);
        assertTrue(deepslateTicks >= 22 && deepslateTicks <= 24,
            "Stone pickaxe dry-grounded vs deepslate must be ~23 ticks (got " + deepslateTicks + "), well inside 90t/130t gates");

        float deepslateIronProg = MovementPhysics.computeDryGroundedDestroyProgress(4.5f, 4.0f, 0, -1, -1, true);
        int deepslateIronTicks = (int) Math.ceil(1.0f / deepslateIronProg);
        assertTrue(deepslateIronTicks >= 33 && deepslateIronTicks <= 35,
            "Stone pickaxe dry-grounded vs deepslate_iron_ore must be ~34 ticks (got " + deepslateIronTicks + "), never inflated to 170t");

        // Barehand vs stone (hardness=1.5, canHarvest=false) remains 150 ticks (> 90t gate)
        float bareStoneProg = MovementPhysics.computeDryGroundedDestroyProgress(1.5f, 1.0f, 0, -1, -1, false);
        assertEquals(150, (int) Math.ceil(1.0f / bareStoneProg));

        // 2. 1-hop cavity wall visibility propagation after breaking an outer ore (Zero X-Ray!)
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, -20, 0);
        BlockPos brokenOuterOre = new BlockPos(1, -20, 0);
        BlockPos exposedInteriorOre = new BlockPos(2, -20, 0);
        BlockPos buriedBehindInterior = new BlockPos(3, -20, 0);
        grid.setState(brokenOuterOre.getX(), brokenOuterOre.getY(), brokenOuterOre.getZ(), LocalVoxelGrid.STATE_AIR);

        assertFalse(grid.isKnown(exposedInteriorOre.getX(), exposedInteriorOre.getY(), exposedInteriorOre.getZ()));
        SubjectiveWorldView.revealCavityNeighborsInGrid(grid, brokenOuterOre, p -> LocalVoxelGrid.STATE_OCCUPIED);

        assertTrue(grid.isKnown(exposedInteriorOre.getX(), exposedInteriorOre.getY(), exposedInteriorOre.getZ()),
            "Breaking outer ore must immediately reveal face-adjacent interior ore wall in LocalVoxelGrid");
        assertTrue(grid.isKnown(1, -19, 0) && grid.isKnown(1, -21, 0),
            "All 6 cavity walls of the broken air voxel must become immediately known");
        assertFalse(grid.isKnown(buriedBehindInterior.getX(), buriedBehindInterior.getY(), buriedBehindInterior.getZ()),
            "Strict Zero X-Ray: 2-hop buried blocks behind solid rock must remain UNKNOWN");

        // 3. Cold-start open-cavern vs sealed-tunnel subterranean durability return pressure (live y=-33, depth=97, dur=126)
        double pSealed = AutonomyEngine.computeSubterraneanExtractionReturnPressure(
            126, 97, -33, Double.POSITIVE_INFINITY, 0.0
        );
        double pOpenCavern = AutonomyEngine.computeSubterraneanExtractionReturnPressure(
            126, 97, -33, Double.POSITIVE_INFINITY, 0.85
        );
        double pOpenCavernLowDur = AutonomyEngine.computeSubterraneanExtractionReturnPressure(
            45, 97, -33, Double.POSITIVE_INFINITY, 0.85
        );
        assertTrue(pSealed >= 0.95, "Cramped sealed pit with unknown exit must retain strict safety return (p=" + pSealed + ")");
        assertTrue(pOpenCavern < 0.30, "Cold-start open cavern with healthy stone pickaxe (126 dur) must NOT false-escape (p=" + pOpenCavern + ")");
        assertTrue(pOpenCavernLowDur >= 0.95, "Even in open cavern, genuinely low pickaxe durability (45) must still trigger return (p=" + pOpenCavernLowDur + ")");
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
    void round3TpsBackoffAndFishingNegativeCacheInvariants() {
        // 1. Exponential empty-repath backoff prevents 20Hz unreachable A* storm
        assertEquals(20, MovementExecutor.computeEmptyRepathBackoffTicks(1));
        assertEquals(40, MovementExecutor.computeEmptyRepathBackoffTicks(2));
        assertEquals(80, MovementExecutor.computeEmptyRepathBackoffTicks(3));
        assertEquals(80, MovementExecutor.computeEmptyRepathBackoffTicks(10));

        // 2. FishingSession negative-cache TTL: null spot in cave MUST NOT rescan before 12s if bot stayed nearby!
        BlockPos cavePos = new BlockPos(-29, -30, 240);
        long t0 = 1_000_000L;
        assertTrue(FishingSession.shouldRescanFishingSpot(0L, null, null, cavePos, t0),
            "Initial unsearched state must scan once");
        assertFalse(FishingSession.shouldRescanFishingSpot(t0, cavePos, null, cavePos.offset(2, 0, 1), t0 + 2_000L),
            "Null fishing spot in cave must honor 12s negative cache instead of rescanning 57x57 every 2s!");
        assertTrue(FishingSession.shouldRescanFishingSpot(t0, cavePos, null, cavePos.offset(20, 0, 0), t0 + 2_000L),
            "Moving >16m away from last scan origin must refresh fishing spot scan");
        assertTrue(FishingSession.shouldRescanFishingSpot(t0, cavePos, null, cavePos, t0 + 12_500L),
            "Expired 12s TTL must refresh fishing spot scan");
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
}
