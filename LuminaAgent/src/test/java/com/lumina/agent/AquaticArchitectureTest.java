package com.lumina.agent;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit tests for the Aquatic & 3D Volumetric Medium Architecture:
 * - 4-bit medium-aware LocalVoxelGrid (AIR / WATER / BUBBLE_AIR / OCCUPIED / HAZARD / UNKNOWN)
 * - Dry vs submerged Optical Frontier isolation & underwater DDA visibility attenuation
 * - Zero X-Ray emergent Breath Source detection
 * - AquaticPhysics Round-Trip Oxygen Invariant, Respiration III scaling, and 5x/25x mining slowdown
 * - WeaponEntry Loyalty vs Riptide capability contract & Depth Strider swim speed scaling
 */
class AquaticArchitectureTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void testLocalVoxelGridFourBitMediumAndFrontierIsolation() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, 60, 0);

        // Write all 6 medium states across both even and odd ring indices
        grid.setState(1, 60, 0, LocalVoxelGrid.STATE_AIR);
        grid.setState(2, 60, 0, LocalVoxelGrid.STATE_WATER);
        grid.setState(3, 60, 0, LocalVoxelGrid.STATE_OCCUPIED);
        grid.setState(4, 60, 0, LocalVoxelGrid.STATE_HAZARD);
        grid.setState(5, 60, 0, LocalVoxelGrid.STATE_BUBBLE_AIR);

        assertEquals(LocalVoxelGrid.STATE_AIR, grid.getState(1, 60, 0));
        assertEquals(LocalVoxelGrid.STATE_WATER, grid.getState(2, 60, 0));
        assertEquals(LocalVoxelGrid.STATE_OCCUPIED, grid.getState(3, 60, 0));
        assertEquals(LocalVoxelGrid.STATE_HAZARD, grid.getState(4, 60, 0));
        assertEquals(LocalVoxelGrid.STATE_BUBBLE_AIR, grid.getState(5, 60, 0));

        // Slide toroidal window by (2, 0, 0) and confirm retained states survive cleanly
        grid.recenter(2, 60, 0);
        assertEquals(LocalVoxelGrid.STATE_WATER, grid.getState(2, 60, 0));
        assertEquals(LocalVoxelGrid.STATE_BUBBLE_AIR, grid.getState(5, 60, 0));
        assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(18, 60, 0), "Newly entered slice must be UNKNOWN");

        // Setup submerged riverbed at (6, 55, 0): solid stone floor at y=54, WATER at y=55, UNKNOWN neighbors
        grid.setState(6, 54, 0, LocalVoxelGrid.STATE_OCCUPIED);
        grid.setState(6, 55, 0, LocalVoxelGrid.STATE_WATER);

        // Setup genuine dry cave floor at (-4, 58, 0): solid stone floor at y=57, AIR at y=58, UNKNOWN neighbors
        grid.setState(-4, 57, 0, LocalVoxelGrid.STATE_OCCUPIED);
        grid.setState(-4, 58, 0, LocalVoxelGrid.STATE_AIR);

        List<BlockPos> dryFrontiers = grid.extractStandableOpticalFrontiers(new BlockPos(2, 60, 0), 12, 8, false);
        assertTrue(dryFrontiers.contains(new BlockPos(-4, 58, 0)), "Dry AIR over solid floor must be a standable frontier");
        assertFalse(dryFrontiers.contains(new BlockPos(6, 55, 0)), "Submerged WATER riverbed must NEVER be a dry standable frontier");

        List<BlockPos> wetFrontiers = grid.extractAquaticOpticalFrontiers(new BlockPos(2, 60, 0), 12, 8, true);
        assertTrue(wetFrontiers.contains(new BlockPos(6, 55, 0)), "Submerged WATER bordering UNKNOWN must be an aquatic frontier");
        assertFalse(wetFrontiers.contains(new BlockPos(-4, 58, 0)), "Dry AIR must not appear in aquatic frontiers");
    }

    @Test
    void testLocalVoxelGridUnderwaterAttenuationAndBreathSources() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, 50, 0);

        // Cast ray horizontally through deep water with 6.0m underwater optical attenuation
        grid.castRayDDA(0.5, 50.5, 0.5, 1.0, 0.0, 0.0, 15.0, 6.0, (wx, wy, wz) -> LocalVoxelGrid.CLASSIFY_WATER);

        assertEquals(LocalVoxelGrid.STATE_WATER, grid.getState(1, 50, 0));
        assertEquals(LocalVoxelGrid.STATE_WATER, grid.getState(5, 50, 0));
        assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(9, 50, 0), "Deep water beyond optical range must remain UNKNOWN");
        assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(12, 50, 0));

        // Build vertical water column from y=50..54 with AIR above at y=55 -> y=54 is an emergent water-surface breath source
        for (int y = 50; y <= 54; y++) {
            grid.setState(0, y, 0, LocalVoxelGrid.STATE_WATER);
        }
        grid.setState(0, 55, 0, LocalVoxelGrid.STATE_AIR);

        assertFalse(grid.isBreathSource(0, 52, 0), "Deep underwater cell below water is NOT a breath source");
        assertTrue(grid.isBreathSource(0, 54, 0), "Observed water surface directly beneath AIR must be a breath source");

        BlockPos nearestSurface = grid.findNearestBreathSource(new BlockPos(0, 50, 0), 10);
        assertEquals(new BlockPos(0, 54, 0), nearestSurface);

        // Place an observed bubble column closer at (2, 50, 0) while blocking overhead at (0, 51, 0)
        grid.setState(0, 51, 0, LocalVoxelGrid.STATE_OCCUPIED);
        grid.setState(2, 50, 0, LocalVoxelGrid.STATE_BUBBLE_AIR);
        assertTrue(grid.isBreathSource(2, 50, 0), "Bubble column must be recognized as an underwater breath source");
        BlockPos nearestWithCeiling = grid.findNearestBreathSource(new BlockPos(0, 50, 0), 10);
        assertEquals(new BlockPos(2, 50, 0), nearestWithCeiling, "Should route to nearer bubble column when direct ceiling is solid");
    }

    @Test
    void testAquaticPhysicsOxygenBudgetAndRespirationScaling() {
        AquaticPhysics.AquaticProfile unenchanted = AquaticPhysics.AquaticProfile.UNENCHANTED_FULL_AIR;
        assertEquals(300, unenchanted.remainingBreathTicks());

        // Shallow quick underwater grab (2m swim, 40 tick work, 2m deep) is safe on 300 ticks
        assertTrue(AquaticPhysics.canSafelyExecuteUnderwater(unenchanted, 2.0, 40, 2.0));

        // Deep long underwater mining (8m swim, 220 tick work, 10m deep) violates 300-tick budget
        assertFalse(AquaticPhysics.canSafelyExecuteUnderwater(unenchanted, 8.0, 220, 10.0));

        // Respiration III quadruples expected breath to 1200 ticks (60s) -> same deep dive is now safe!
        AquaticPhysics.AquaticProfile resp3 = new AquaticPhysics.AquaticProfile(0, 3, false, 0, false, false, 300, 300);
        assertEquals(1200, resp3.remainingBreathTicks());
        assertTrue(AquaticPhysics.canSafelyExecuteUnderwater(resp3, 8.0, 220, 10.0));

        // Water Breathing / Conduit Power gives infinite breath and never triggers emergency surfacing
        AquaticPhysics.AquaticProfile waterBreathing = new AquaticPhysics.AquaticProfile(0, 0, false, 0, true, false, 40, 300);
        assertFalse(waterBreathing.needsEmergencySurface(16.0));
        assertTrue(AquaticPhysics.canSafelyExecuteUnderwater(waterBreathing, 25.0, 600, 16.0));

        // Dynamic emergency ascent margin scales with depth: at 110 air ticks, 12m deep needs surfacing while 2m deep does not
        AquaticPhysics.AquaticProfile lowAir = new AquaticPhysics.AquaticProfile(0, 0, false, 0, false, false, 110, 300);
        assertTrue(lowAir.needsEmergencySurface(12.0), "110 ticks is insufficient to ascend 12 blocks safely");
        assertFalse(lowAir.needsEmergencySurface(2.0), "110 ticks is still safe 2 blocks below surface");
    }

    @Test
    void testAquaticPhysicsMiningSlowdown5xAnd25x() {
        AquaticPhysics.AquaticProfile plain = AquaticPhysics.AquaticProfile.UNENCHANTED_FULL_AIR;
        AquaticPhysics.AquaticProfile aquaAffinity = new AquaticPhysics.AquaticProfile(0, 0, true, 0, false, false, 300, 300);

        int dryGroundedIronTicks = 20;
        assertEquals(20, AquaticPhysics.predictMiningTicksFromDryGrounded(dryGroundedIronTicks, plain, false, true));
        assertEquals(100, AquaticPhysics.predictMiningTicksFromDryGrounded(dryGroundedIronTicks, plain, true, true),
            "Submerged grounded without Aqua Affinity must incur 5x penalty");
        assertEquals(500, AquaticPhysics.predictMiningTicksFromDryGrounded(dryGroundedIronTicks, plain, true, false),
            "Submerged floating without Aqua Affinity must incur 25x penalty");
        assertEquals(20, AquaticPhysics.predictMiningTicksFromDryGrounded(dryGroundedIronTicks, aquaAffinity, true, true),
            "Aqua Affinity eliminates the 5x submerged penalty when grounded on riverbed");
        assertEquals(100, AquaticPhysics.predictMiningTicksFromDryGrounded(dryGroundedIronTicks, aquaAffinity, true, false),
            "Aqua Affinity still incurs vanilla 5x floating penalty when not grounded");
    }

    @Test
    void testWeaponEntryRiptideAndDepthStriderScaling() {
        WeaponArsenal.WeaponEntry loyaltyTrident = new WeaponArsenal.WeaponEntry(
            0, WeaponArsenal.WeaponKind.TRIDENT, "trident|impaling:5|loyalty:3",
            9.0, 1.1, 200, false, false,
            0, 0, 0, 5, 0, 0, 0,
            0, 0, 0, 0,
            0, 0, 0, 3, 0, 0, 0, 0
        );
        assertTrue(loyaltyTrident.canThrowTrident());
        assertFalse(loyaltyTrident.canRiptideDash(true));

        WeaponArsenal.WeaponEntry riptideTrident = new WeaponArsenal.WeaponEntry(
            1, WeaponArsenal.WeaponKind.TRIDENT, "trident|riptide:3",
            9.0, 1.1, 200, false, false,
            0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0,
            0, 0, 0, 0, 0, 3, 0, 0
        );
        assertFalse(riptideTrident.canThrowTrident(), "Riptide trident cannot be thrown as a Loyalty projectile");
        assertTrue(riptideTrident.canRiptideDash(true), "Riptide trident can dash when in water or rain");
        assertFalse(riptideTrident.canRiptideDash(false), "Riptide trident cannot dash on dry land without rain");

        // Verify Depth Strider and Dolphin's Grace monotonically increase swim speed
        AquaticPhysics.AquaticProfile ds0 = new AquaticPhysics.AquaticProfile(0, 0, false, 0, false, false, 300, 300);
        AquaticPhysics.AquaticProfile ds3 = new AquaticPhysics.AquaticProfile(3, 0, false, 0, false, false, 300, 300);
        AquaticPhysics.AquaticProfile ds3Dolphin = new AquaticPhysics.AquaticProfile(3, 0, false, 0, false, true, 300, 300);
        assertTrue(ds3.horizontalSwimBlocksPerTick(true) > ds0.horizontalSwimBlocksPerTick(true));
        assertTrue(ds3Dolphin.horizontalSwimBlocksPerTick(true) > ds3.horizontalSwimBlocksPerTick(true));
    }

    @Test
    void testBreathSourceBfsRoutesAroundOverwaterBuildingFloor() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, 50, 0);

        // Submerged water layer y=50 from x=-2..4
        for (int x = -2; x <= 4; x++) {
            grid.setState(x, 50, 0, LocalVoxelGrid.STATE_WATER);
        }
        // Solid overwater building floor at y=51 across x=-2..2
        for (int x = -2; x <= 2; x++) {
            grid.setState(x, 51, 0, LocalVoxelGrid.STATE_OCCUPIED);
            // Observed AIR directly on top of the building floor at y=52 (Euclidean dist = 2.0 from (0,50,0)!)
            grid.setState(x, 52, 0, LocalVoxelGrid.STATE_AIR);
        }
        // Open water perimeter outside the building at x=3, y=51 (water) beneath y=52 (AIR)
        grid.setState(3, 51, 0, LocalVoxelGrid.STATE_WATER);
        grid.setState(3, 52, 0, LocalVoxelGrid.STATE_AIR);

        BlockPos breath = grid.findNearestBreathSource(new BlockPos(0, 50, 0), 10);
        assertEquals(new BlockPos(3, 51, 0), breath,
            "3D water BFS must NOT point through solid building floor at (0,52,0); must route to perimeter water surface (3,51,0)");
    }

    @Test
    void testGeologicalDigHeadingDoesNotReverseTowardBrightEntrance() {
        // During downward shaft digging (preferOpenSky=false), bright tunnel entrance (sky=15) MUST NOT beat dark rock (sky=0)
        double darkDigScore = AutonomyEngine.computeHeadingScore(0.0, 0, false);
        double brightExitDigScore = AutonomyEngine.computeHeadingScore(0.0, 15, false);
        assertEquals(darkDigScore, brightExitDigScore, 1e-6,
            "Downward geological digging must not reward skyLight (prevents 180-degree reversal out of tunnel)");

        // During upward escape (preferOpenSky=true), open sky direction MUST strictly outscore dark rock
        double darkEscapeScore = AutonomyEngine.computeHeadingScore(0.0, 0, true);
        double brightEscapeScore = AutonomyEngine.computeHeadingScore(0.0, 15, true);
        assertTrue(brightEscapeScore > darkEscapeScore + 5.0,
            "Upward escape should strongly prefer brighter skyLight exit direction");
    }

    @Test
    void testZermeloFlowingWaterKinematicsAndAntiBounce() {
        net.minecraft.world.phys.Vec3 eastStep = new net.minecraft.world.phys.Vec3(1.0, 0.0, 0.0);
        net.minecraft.world.phys.Vec3 upStep = new net.minecraft.world.phys.Vec3(0.0, 1.0, 0.0);
        net.minecraft.world.phys.Vec3 flowEast = AquaticPhysics.computeFluidDriftVelocity(
            new net.minecraft.world.phys.Vec3(1.0, 0.0, 0.0), false, 0
        );
        net.minecraft.world.phys.Vec3 flowWest = AquaticPhysics.computeFluidDriftVelocity(
            new net.minecraft.world.phys.Vec3(-1.0, 0.0, 0.0), false, 0
        );
        net.minecraft.world.phys.Vec3 flowNorth = AquaticPhysics.computeFluidDriftVelocity(
            new net.minecraft.world.phys.Vec3(0.0, 0.0, -1.0), false, 0
        );
        net.minecraft.world.phys.Vec3 waterfallDrift = AquaticPhysics.computeFluidDriftVelocity(
            new net.minecraft.world.phys.Vec3(0.0, -1.0, 0.0), true, 0
        );

        double vSprint = AquaticPhysics.AquaticProfile.UNENCHANTED_FULL_AIR.horizontalSwimBlocksPerTick(true);
        double tStill = AquaticPhysics.computeFlowAwareSwimTicks(vSprint, eastStep, net.minecraft.world.phys.Vec3.ZERO);
        double tDown = AquaticPhysics.computeFlowAwareSwimTicks(vSprint, eastStep, flowEast);
        double tCross = AquaticPhysics.computeFlowAwareSwimTicks(vSprint, eastStep, flowNorth);
        double tUp = AquaticPhysics.computeFlowAwareSwimTicks(vSprint, eastStep, flowWest);

        assertTrue(tDown < tStill && tStill < tCross && tCross < tUp,
            String.format("Expected tDown(%.2f) < tStill(%.2f) < tCross(%.2f) < tUp(%.2f)", tDown, tStill, tCross, tUp));

        // Slow non-sprint wading against strong current stalls (INF), while Depth Strider III unlocks upstream travel
        double tWadeUpstream = AquaticPhysics.computeFlowAwareSwimTicks(0.085, eastStep, flowWest);
        assertFalse(Double.isFinite(tWadeUpstream), "Slow wading against strong opposing flow must be marked stalled/INF");
        net.minecraft.world.phys.Vec3 flowWestDs3 = AquaticPhysics.computeFluidDriftVelocity(
            new net.minecraft.world.phys.Vec3(-1.0, 0.0, 0.0), false, 3
        );
        double vDs3 = new AquaticPhysics.AquaticProfile(3, 0, false, 0, false, false, 300, 300).horizontalSwimBlocksPerTick(true);
        double tDs3Up = AquaticPhysics.computeFlowAwareSwimTicks(vDs3, eastStep, flowWestDs3);
        assertTrue(Double.isFinite(tDs3Up) && tDs3Up < tUp,
            "Depth Strider III must smoothly reduce upstream cost (" + tDs3Up + " < " + tUp + ")");

        // Falling waterfall penalizes vertical upward swim heavily compared to still upward swim
        double tUpStill = AquaticPhysics.computeFlowAwareSwimTicks(1.0 / 7.5, upStep, net.minecraft.world.phys.Vec3.ZERO);
        double tUpWaterfall = AquaticPhysics.computeFlowAwareSwimTicks(1.0 / 7.5, upStep, waterfallDrift);
        assertTrue(tUpWaterfall > tUpStill * 1.5,
            "Swimming vertically up a falling waterfall must cost far more than still ascent");

        // Zermelo crab-angle feedforward cancels perpendicular lateral drift while preserving >0.55 forward alignment
        net.minecraft.world.phys.Vec3 crab = AquaticPhysics.computeZermeloHeading(eastStep, flowNorth, vSprint);
        assertTrue(crab.x >= 0.62, "Crab heading must preserve >=0.62 forward alignment for sprint-swim (got " + crab.x + ")");
        assertEquals(0.0, vSprint * crab.z + flowNorth.z, 1e-6,
            "Crab heading must exactly cancel perpendicular cross-current drift");
        // Pure head-on flow introduces zero spurious sideways drift
        net.minecraft.world.phys.Vec3 headOn = AquaticPhysics.computeZermeloHeading(eastStep, flowWest, vSprint);
        assertEquals(1.0, headOn.x, 1e-6);
        assertEquals(0.0, headOn.z, 1e-6);

        // Shallow-water anti-bounce: stay grounded in 0.35m shallow flow, float in >0.55m deep water or at wall/step
        assertFalse(AquaticPhysics.shouldKeepAfloatInSurfaceWater(false, 0.35, false, false),
            "Must NOT hop in 0.35m shallow flowing stream on flat floor");
        assertTrue(AquaticPhysics.shouldKeepAfloatInSurfaceWater(false, 0.65, false, false),
            "Must float in >0.55m deep water");
        assertTrue(AquaticPhysics.shouldKeepAfloatInSurfaceWater(false, 0.35, true, false),
            "Must jump when colliding horizontally against a bank edge");

        // Auto-sprint upstream triggers against opposing flow in swimmable water with sufficient hunger
        assertTrue(AquaticPhysics.shouldAutoSprintUpstream(0.50, eastStep, flowWest, 18));
        assertFalse(AquaticPhysics.shouldAutoSprintUpstream(0.50, eastStep, flowEast, 18), "Downstream does not need upstream sprint");
        assertFalse(AquaticPhysics.shouldAutoSprintUpstream(0.50, eastStep, flowWest, 6), "Starving bot cannot sprint");
        assertFalse(AquaticPhysics.shouldAutoSprintUpstream(0.20, eastStep, flowWest, 18), "Ankle-deep water should wade grounded");
    }
}
