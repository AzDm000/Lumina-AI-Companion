package com.lumina.agent;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit tests for the v2 Convergence Architecture:
 * 1. Online Bellman ReturnTimeField + decaying sectorStaleness uncertainty + Weber-Fechner log commute friction
 * 2. Visually-grounded SocialPerception infrastructure (staring, trailing, harvest-poaching attribution)
 * 3. Top-level AgentController commitment hysteresis
 * 4. Vanilla ladder descent physics (never sneak when descending) + Forward-Splice repath continuity
 * 5. Cave sector 120s cooldown anti-circling + native Ingredient-parameterized PlanStep
 */
class LocomotionAndPlanningConvergenceTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void testReturnTimeFieldBellmanAndStalenessAndLogCommute() {
        SubjectiveWorldView wv = new SubjectiveWorldView();
        BlockPos home = new BlockPos(0, 64, 0);
        BlockPos mid = new BlockPos(32, 64, 0);
        BlockPos far = new BlockPos(64, 64, 0);
        long now = 1_000_000L;

        // Unfamiliar route (staleness = 1.0) has higher conservative prior than freshly seen route (staleness = 0.0)
        double unseenEst = wv.estimateOneWayReturnTimeSec(far, home, now);
        for (int x = 0; x <= 64; x += 8) {
            wv.markSectorSeen(x, 64, 0, now);
        }
        double familiarEst = wv.estimateOneWayReturnTimeSec(far, home, now);
        assertTrue(unseenEst > familiarEst * 1.35,
            "Unfamiliar stale route must inflate return-time uncertainty over freshly seen route (" + unseenEst + " vs " + familiarEst + ")");

        // Online Bellman relaxation learns actual terrain cost (e.g. slow river crossing taking 25s + 25s = 50s)
        wv.relaxReturnTimeBetween(mid, home, home, 25.0, now);
        wv.relaxReturnTimeBetween(far, mid, home, 25.0, now);
        double learnedSlow = wv.estimateOneWayReturnTimeSec(far, home, now);
        assertTrue(learnedSlow > familiarEst * 2.0,
            "Bellman ReturnTimeField must reflect empirically slow terrain (" + learnedSlow + "s vs flat prior " + familiarEst + "s)");

        // Weber-Fechner logarithmic commute friction: smooth, zero-threshold, bounded at huge distances
        double c0 = SubjectiveWorldView.computeLogCommuteCost(0.0);
        double cNear = SubjectiveWorldView.computeLogCommuteCost(5.0);
        double cFar = SubjectiveWorldView.computeLogCommuteCost(30.0);
        double cHuge = SubjectiveWorldView.computeLogCommuteCost(300.0);
        assertEquals(0.0, c0, 1e-6);
        assertTrue(cNear > 0.5 && cNear < 1.5);
        assertTrue(cFar > 2.5 && cFar < 4.5, "120m round-trip (~60s) commute cost must clearly outweigh local stone tool craft (~0.8)");
        assertTrue(cHuge < 8.0, "Logarithmic commute friction must stay bounded instead of exploding linearly");
    }

    @Test
    void testSocialPerceptionStaringTrailingAndPoachingAttribution() {
        TacticalBlackboard.SocialState social = new TacticalBlackboard.SocialState();
        long now = 500_000L;
        Vec3 botEye = new Vec3(0.0, 64.75, 0.0);
        Vec3 playerEye = new Vec3(6.0, 65.62, 0.0);
        Vec3 lookAtBot = botEye.subtract(playerEye).normalize();

        // 1. Brief glance (1.0s) -> watching, NOT yet staring
        social.updateVisualKinematics(botEye, Vec3.ZERO, playerEye, lookAtBot, Vec3.ZERO, false, 6.0, 1.0, now);
        assertTrue(social.isBeingWatched());
        assertFalse(social.isStaring());

        // 2. Sustained stare (3.5s more) -> staring!
        for (int i = 0; i < 7; i++) {
            now += 500L;
            social.updateVisualKinematics(botEye, Vec3.ZERO, playerEye, lookAtBot, Vec3.ZERO, false, 6.0, 0.5, now);
        }
        assertTrue(social.isStaring(), "Sustained direct gaze >= 3.2s must classify as staring");

        // 3. Trailing while Deepseek moves away (-X) and player follows (-X) at 5m range for 6s
        Vec3 botVel = new Vec3(-0.20, 0.0, 0.0);
        Vec3 playerVel = new Vec3(-0.18, 0.0, 0.0);
        for (int i = 0; i < 12; i++) {
            now += 500L;
            social.updateVisualKinematics(botEye, botVel, playerEye, lookAtBot, playerVel, false, 5.0, 0.5, now);
        }
        assertTrue(social.isTrailing(), "Sustained pursuit at 5m while bot moves away must classify as trailing");

        // 4. Universal harvest-poaching attribution ("老6" standing under tree/ore grabbing drops)
        assertFalse(social.isActivePoacher());
        social.recordObservedPoach("birch_log", now);
        assertFalse(social.isActivePoacher(), "Single ambiguous miss should raise suspicion without false-positive panic");
        social.recordObservedPoach("birch_log", now + 2000L);
        assertTrue(social.isActivePoacher(), "Repeated observed poaching (2x) must flag active poacher");
        String summary = social.toCompactSummary(now + 2000L);
        assertTrue(summary.contains("staring") && summary.contains("trailing") && summary.contains("poached_harvest"),
            "Compact Brain social summary must report all observed cues: " + summary);
    }

    @Test
    void testArbitrationHysteresisAndLadderPhysicsAndForwardSplice() {
        // 1. Commitment hysteresis protects active AUTONOMY from tiny 0.02 pickup fluctuation,
        //    while genuine high-utility emergencies still win immediately!
        double activeAutonomy = AgentController.applyHysteresisForTest(
            AgentController.ActiveBehavior.AUTONOMY, AgentController.ActiveBehavior.AUTONOMY, 0.48
        );
        double competingPickup = AgentController.applyHysteresisForTest(
            AgentController.ActiveBehavior.AUTONOMY, AgentController.ActiveBehavior.PICKUP_ITEM, 0.50
        );
        assertTrue(activeAutonomy > competingPickup,
            "Hysteresis must prevent 0.02 utility chatter between AUTONOMY and PICKUP_ITEM");
        assertTrue(0.75 > activeAutonomy, "Emergency COMBAT/FLEE must cleanly override hysteresis");

        // 2. Vanilla ladder descent: NEVER sneak when descending (prevents handleOnClimbable vy=0 freeze!)
        assertFalse(MovementExecutor.shouldSneakOnLadder(64.0, 62.0), "Descending a ladder must NOT hold Shift");
        assertFalse(MovementExecutor.shouldSneakOnLadder(64.0, 66.0), "Climbing up a ladder must NOT hold Shift");
        assertTrue(MovementExecutor.shouldSneakOnLadder(64.0, 64.02), "Holding stationary mid-ladder may sneak");

        // 3. Forward splice skips step 0 directly under the bot's feet to prevent repath backstep stutter
        List<Pathfinder.PathStep> path = List.of(
            new Pathfinder.PathStep(new BlockPos(10, 64, 10), 64.0, Pathfinder.StepType.WALK),
            new Pathfinder.PathStep(new BlockPos(11, 64, 10), 64.0, Pathfinder.StepType.WALK)
        );
        assertEquals(1, MovementExecutor.computeForwardSpliceIndex(path, new Vec3(10.6, 64.0, 10.5)));
        assertEquals(0, MovementExecutor.computeForwardSpliceIndex(path, new Vec3(8.5, 64.0, 10.5)));
    }

    @Test
    void testCaveSectorCooldownAndTagParameterizedPlanStep() {
        AutonomyEngine engine = new AutonomyEngine();
        long now = 2_000_000L;
        BlockPos p1 = new BlockPos(-30, 56, 116);
        BlockPos nearbySameSector = new BlockPos(-29, 57, 117);
        BlockPos farSector = new BlockPos(-45, 56, 116);

        assertFalse(engine.isCaveSectorOnCooldown(p1, now));
        engine.markCaveSectorVisited(p1, now);
        assertTrue(engine.isCaveSectorOnCooldown(p1, now + 10_000L));
        assertTrue(engine.isCaveSectorOnCooldown(nearbySameSector, now + 10_000L),
            "Adjacent blocks inside the same 4x4x4 cave sector must share cooldown to prevent 9s circling");
        assertFalse(engine.isCaveSectorOnCooldown(farSector, now + 10_000L));
        assertFalse(engine.isCaveSectorOnCooldown(p1, now + 130_000L), "Cooldown must expire after 120s");

        // Native Ingredient-parameterized PlanStep preserves equivalence class without hardcoding OAK_LOG
        Ingredient woodTag = Ingredient.of(Items.BIRCH_LOG, Items.SPRUCE_LOG, Items.OAK_LOG);
        TechTreePlanner.PlanStep tagStep = new TechTreePlanner.PlanStep(
            TechTreePlanner.StepKind.GATHER_WOOD, null, null, null, 4, null, 2.2, woodTag
        );
        assertNull(tagStep.targetItem(), "Zero-stock tag gather leaf should not lock onto a hardcoded species");
        assertNotNull(tagStep.targetIngredient());
        assertTrue(tagStep.targetIngredient().test(Items.BIRCH_LOG.getDefaultInstance()));
        assertTrue(tagStep.targetIngredient().test(Items.SPRUCE_LOG.getDefaultInstance()));
    }
}
