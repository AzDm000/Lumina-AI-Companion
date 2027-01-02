package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NavigationAndMiningInvariantsTest {

    @BeforeAll
    static void bootstrapRegistry() {
        TestWorldFixtures.bootstrapRegistry();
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
        TestWorldFixtures.SimpleMapWorld wallWorld = new TestWorldFixtures.SimpleMapWorld();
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
    void compactHitboxGeometryAllowsOneBlockHighStandabilityAndUnifiedEyeHeight() {
        assertEquals(0.90, MovementPhysics.entityHeight(), 0.05, "Compact hitbox height should be 0.90m");
        assertEquals(MovementPhysics.entityEyeHeight(), WorkstationSession.standingEyeHeight(), 1e-6,
            "WorkstationSession eye height must match MovementPhysics single source of truth");
        assertTrue(WorkstationSession.standingEyeHeight() < 1.0,
            "Compact agent eye height must be < 1.0m (not vanilla 1.62m)");

        // Construct a 1-block-tall crawl tunnel: solid floor at y=63, air at y=64, solid stone ceiling at y=65!
        TestWorldFixtures.SimpleMapWorld tunnel = new TestWorldFixtures.SimpleMapWorld();
        BlockPos stand = new BlockPos(0, 64, 0);
        tunnel.set(stand.below(), Blocks.STONE.defaultBlockState());
        tunnel.set(stand, Blocks.AIR.defaultBlockState());
        tunnel.set(stand.above(), Blocks.STONE.defaultBlockState());

        assertTrue(HomesteadTopology.isVirtuallyStandable(tunnel, stand, null),
            "Compact 0.90m agent must be standable in a 1-block-tall tunnel (no 2.0m split-brain)");
    }

    @Test
    void ballisticMlgPredictsHorizontalArcAndFailClosedBlockScannerAndSecurityGates() throws Exception {
        // 1. 3D Ballistic MLG Impact Solver: unifies vertical drop & horizontal sprint/knockback arc
        TestWorldFixtures.SimpleMapWorld floor = new TestWorldFixtures.SimpleMapWorld();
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
    void unifiedMiningLineOfSightAndProgressGatedStallBreakerInvariants() {
        TestWorldFixtures.SimpleMapWorld world = new TestWorldFixtures.SimpleMapWorld();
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
    void shadowPricedScaffoldSsotAndRavineEscapeVerticalInvariants() {
        // 1. Shadow-priced Scaffold SSOT: L2 Cobblestone (stone pick 15t) MUST beat L1 Birch Planks (iron axe 10t)
        // and L1 Birch Log even under tight melee crisis!
        double vCobble = MovementPhysics.computeEffectiveScaffoldMaterialValue(Blocks.COBBLESTONE.defaultBlockState(), 0.50, null);
        double vPlanks = MovementPhysics.computeEffectiveScaffoldMaterialValue(Blocks.BIRCH_PLANKS.defaultBlockState(), 0.50, null);
        double vLogDirect = MovementPhysics.computeEffectiveScaffoldMaterialValue(Blocks.BIRCH_LOG.defaultBlockState(), 0.50, null);
        assertEquals(1.0, vCobble, 1e-6);
        assertTrue(vPlanks >= 18.0, "Birch planks with lambdaWood=0.50 must reflect shadow value (got " + vPlanks + ")");
        assertTrue(vLogDirect >= 190.0, "Direct unexpanded log must carry severe penalty (got " + vLogDirect + ")");

        double cL2CobbleCalm = MovementPhysics.computeUnifiedScaffoldCost(vCobble, 15.0, true, 0.88, true, false);
        double cL2CobbleCrisis = MovementPhysics.computeUnifiedScaffoldCost(vCobble, 15.0, true, 0.88, true, true);
        double cL1PlanksCalm = MovementPhysics.computeUnifiedScaffoldCost(vPlanks, 10.0, true, 0.88, false, false);
        double cL1LogExpanded = MovementPhysics.computeUnifiedScaffoldCost(vPlanks + 6.0, 10.0, true, 0.88, false, false) + 6.0;
        double cL1LogDirect = MovementPhysics.computeUnifiedScaffoldCost(vLogDirect, 10.0, true, 0.88, false, true);

        assertTrue(cL2CobbleCalm < cL1PlanksCalm,
            "L2 Cobble (" + cL2CobbleCalm + ") must strictly beat L1 Planks (" + cL1PlanksCalm + ")");
        assertTrue(cL2CobbleCrisis < cL1PlanksCalm,
            "Even in tight melee crisis, L2 Cobble (" + cL2CobbleCrisis + ") must beat L1 Planks (" + cL1PlanksCalm + ")");
        assertTrue(cL1PlanksCalm < cL1LogExpanded && cL1LogExpanded < cL1LogDirect,
            "Strict scaffold economic ordering: planks < DAG-expanded log << direct unexpanded log");

        // 2. Pathfinder Tier-1 upward heuristic & anisotropic vertical partial scoring & fast Tier-0 escalation
        double hUpTier0 = Pathfinder.heuristic(0, 0.0, 0, 6, 6.0, 0, false);
        double hUpTier1 = Pathfinder.heuristic(0, 0.0, 0, 6, 6.0, 0, true);
        assertTrue(hUpTier1 > hUpTier0 * 1.4,
            "Tier-1 upward heuristic (" + hUpTier1 + ") must align with climb/pillar cost vs Tier-0 (" + hUpTier0 + ")");

        // Climbing +3m vertically toward (6, 6, 0) must beat standing flat under goal at (6, 0, 0)
        double scoreFlatUnderGoal = Pathfinder.partialGoalScoreSq(0.0, -6.0, 0.0, true);
        double scoreClimbedHalfway = Pathfinder.partialGoalScoreSq(-4.0, -3.0, 0.0, true);
        assertTrue(scoreClimbedHalfway < scoreFlatUnderGoal,
            "Anisotropic vertical partial score must prefer climbing +3m (" + scoreClimbedHalfway + ") over flat floor (" + scoreFlatUnderGoal + ")");

        assertEquals(120, Pathfinder.selectTier0NodeBudget(true, 0.0, 6.0, 400.0),
            "High vertical delta (>=4m) with mining capability must escalate rapidly from Tier-0");

        // 3. Fall-aware escapeBestY re-anchor & true 45-deg Tier-C 4-heading + vertical rotation
        assertTrue(AutonomyEngine.shouldReanchorEscapeBestY(-7, 10, 0));
        assertFalse(AutonomyEngine.shouldReanchorEscapeBestY(9, 10, 0));
        assertFalse(AutonomyEngine.shouldReanchorEscapeBestY(-7, 10, 4), "Re-anchor count must cap at 4");

        BlockPos origin = new BlockPos(0, 0, 0);
        BlockPos g1 = AutonomyEngine.buildTierCEscapeGoal(origin, net.minecraft.core.Direction.NORTH, 1);
        BlockPos g2 = AutonomyEngine.buildTierCEscapeGoal(origin, net.minecraft.core.Direction.NORTH, 2);
        BlockPos g3 = AutonomyEngine.buildTierCEscapeGoal(origin, net.minecraft.core.Direction.NORTH, 3);
        BlockPos g4 = AutonomyEngine.buildTierCEscapeGoal(origin, net.minecraft.core.Direction.NORTH, 4);
        BlockPos g5 = AutonomyEngine.buildTierCEscapeGoal(origin, net.minecraft.core.Direction.NORTH, 5);
        assertEquals(new BlockPos(0, 6, -6), g1, "Attempt 1 must be true 45-deg (6, 6) North");
        assertEquals(new BlockPos(6, 6, 0), g2, "Attempt 2 must rotate clockwise to East");
        assertEquals(new BlockPos(0, 6, 6), g3, "Attempt 3 must rotate to South");
        assertEquals(new BlockPos(-6, 6, 0), g4, "Attempt 4 must rotate to West");
        assertEquals(new BlockPos(0, 8, 0), g5, "Attempt 5 must escalate to vertical shaft");

        // 4. Algebraic NBV yaw octant matches exact MC atan2(dz, dx)*180/pi - 90 across 360 degrees
        for (int deg = 0; deg < 360; deg += 5) {
            // Skip exact 22.5-deg boundaries where floating point rounding is ambiguous
            if ((deg % 45) == 22 || (deg % 45) == 23) continue;
            double rad = Math.toRadians(deg);
            double dx = Math.cos(rad);
            double dz = Math.sin(rad);
            double yawDeg = Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
            double normYaw = ((yawDeg % 360.0) + 360.0) % 360.0;
            int expectedSector = ((int) Math.floor((normYaw + 22.5) / 45.0)) & 7;
            assertEquals(expectedSector, LocalVoxelGrid.computeYawOctant(dx, dz),
                "Algebraic octant mismatch at angle=" + deg + " deg");
        }
    }
}
