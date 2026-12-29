package com.lumina.agent;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit tests for:
 * 1. 1.5x (geared) / 2.5x (ungeared) kit-reserve plateau + concave marginal decay
 * 2. Zero-magic-number common-currency opportunity competition (evict bone for diamond, safe low-HP diamond,
 *    hostile pursuit suppression, base-building diamond interrupt vs saturated ignore, mood mu detour scaling)
 * 3. LogicalRoleCatalog durability/enchantment/Mending economics (COMBAT_AXE vs UTILITY_AXE, Fortune on ore vs stone)
 * 4. Symmetric 3D vertical convergence invariant (upward cave escape & downward shaft digging)
 */
class MarginalAndRoleEconomicsTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void testKitReservePlateau1_5xGearedAnd2_5xUngeared() {
        double fullSet = MarginalOpportunityEvaluator.FULL_KIT_RAW_COST; // 33.0
        double baseDiamond = 0.96;

        // Fully geared (equipped = 33.0): non-decaying plateau up to 1.5 * fullSet = 49.5
        assertEquals(baseDiamond, MarginalOpportunityEvaluator.computeKitReserveMarginalValue(baseDiamond, 49.0, fullSet), 1e-6,
            "Fully geared player should keep full marginal value up to 1.5x full kit reserve");
        double gearedExcess = MarginalOpportunityEvaluator.computeKitReserveMarginalValue(baseDiamond, 95.0, fullSet);
        assertTrue(gearedExcess < 0.25, "Well beyond 1.5x reserve, marginal value should decay smoothly");

        // Ungeared (equipped = 0.0): non-decaying plateau up to 2.5 * fullSet = 82.5
        assertEquals(baseDiamond, MarginalOpportunityEvaluator.computeKitReserveMarginalValue(baseDiamond, 82.0, 0.0), 1e-6,
            "Ungeared player should keep full marginal value up to 2.5x full kit reserve");
        double ungearedExcess = MarginalOpportunityEvaluator.computeKitReserveMarginalValue(baseDiamond, 150.0, 0.0);
        assertTrue(ungearedExcess < 0.15, "Massive surplus beyond 2.5x reserve should decay smoothly");
    }

    @Test
    void testZeroMagicNumberHumanScenarios() {
        double diamondBase = 0.96;
        double boneCost = MarginalOpportunityEvaluator.estimateEvictableStackValue(new ItemStack(Items.BONE, 3), 1);
        assertTrue(boneCost < 0.12, "Bone must be a cheap evictable item");

        // Scenario A: Full bag containing a Bone + Diamond 2s away while upgrading homestead (U=0.56) -> drops Bone & mines Diamond!
        double safeRisk = MarginalOpportunityEvaluator.computeExpectedRisk(1.0, 1.0, false, 0.0, false);
        double uDiamondEvictBone = MarginalOpportunityEvaluator.computeOpportunityUtility(diamondBase, boneCost, 2.2, safeRisk, 1.0);
        assertTrue(MarginalOpportunityEvaluator.shouldTakeOpportunity(uDiamondEvictBone, 0.56),
            "Full bag with bone must not abandon a diamond right in front of the player (U=" + uDiamondEvictBone + ")");

        // Scenario B: Low HP (4/20 = 0.20) on completely quiet safe road (activeThreat = 0.0) + roadside Diamond -> still mines it!
        double lowHpSafeRisk = MarginalOpportunityEvaluator.computeExpectedRisk(0.20, 1.0, false, 0.0, false);
        assertEquals(0.0, lowHpSafeRisk, 1e-6, "Low HP with zero active threat must have zero risk");
        double uLowHpSafe = MarginalOpportunityEvaluator.computeOpportunityUtility(diamondBase, 0.0, 2.2, lowHpSafeRisk, 0.85);
        assertTrue(MarginalOpportunityEvaluator.shouldTakeOpportunity(uLowHpSafe, 0.52),
            "Low HP on quiet safe road should still harvest a roadside diamond");

        // Scenario C: Low HP (4/20) under active hostile pursuit (activeThreat = 0.85) -> suppresses detour!
        double lowHpDangerRisk = MarginalOpportunityEvaluator.computeExpectedRisk(0.20, 1.0, false, 0.85, false);
        assertTrue(lowHpDangerRisk > 0.70);
        double uLowHpDanger = MarginalOpportunityEvaluator.computeOpportunityUtility(diamondBase, 0.0, 2.2, lowHpDangerRisk, 0.85);
        assertFalse(MarginalOpportunityEvaluator.shouldTakeOpportunity(uLowHpDanger, 0.52),
            "Low HP under active hostile pursuit must skip detours and survive");

        // Scenario D: Saturated diamonds (160 diamonds, already geared) -> ignores extra diamond while building homestead
        double saturatedDiamond = MarginalOpportunityEvaluator.computeKitReserveMarginalValue(diamondBase, 160.0, 33.0);
        double uSaturated = MarginalOpportunityEvaluator.computeOpportunityUtility(saturatedDiamond, 0.0, 2.2, 0.0, 1.0);
        assertFalse(MarginalOpportunityEvaluator.shouldTakeOpportunity(uSaturated, 0.56),
            "Player swimming in 160 diamonds should focus on finishing homestead instead of interrupting");

        // Scenario E: Mood/leisure mu smoothly widens acceptable detour duration
        double uRushed = MarginalOpportunityEvaluator.computeOpportunityUtility(0.80, 0.0, 10.0, 0.0, 0.40);
        double uRelaxed = MarginalOpportunityEvaluator.computeOpportunityUtility(0.80, 0.0, 10.0, 0.0, 1.95);
        assertTrue(uRelaxed > uRushed + 0.15,
            "Relaxed high-mood player (mu=1.95) must tolerate longer detours than rushed player (mu=0.40)");
    }

    @Test
    void testUtilityAxeProtectsCombatDiamondAxeAndMendingRevokesWearPenalty() {
        // Sharpness V Diamond Axe (NO Mending, healthy durability) vs plain Iron Axe chopping wood logs
        var sharp5DiamondNoMending = new LogicalRoleCatalog.ToolWearProfile(40.0, 5, 0, 0, 0, 0, false, false, 1400, 1561);
        var plainIronAxe = new LogicalRoleCatalog.ToolWearProfile(8.0, 0, 0, 0, 0, 0, false, false, 200, 250);

        double costSharpDiamond = LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(6, sharp5DiamondNoMending, false, false, false);
        double costIron = LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(9, plainIronAxe, false, false, false);
        assertTrue(costIron < costSharpDiamond,
            "UTILITY_AXE must protect non-Mending Sharpness V Diamond Axe and prefer Iron Axe for chopping wood");

        // Add Mending to the exact same healthy Sharpness V Diamond Axe -> revokes irreversible wear penalty!
        var sharp5DiamondMending = new LogicalRoleCatalog.ToolWearProfile(40.0, 5, 0, 0, 0, 0, true, false, 1400, 1561);
        double costMendingDiamond = LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(6, sharp5DiamondMending, false, false, false);
        assertTrue(costMendingDiamond < costIron,
            "Mending on healthy Sharpness V Diamond Axe must revoke wear penalty so it freely uses its higher speed");

        // Critically low durability (8 left) Mending Diamond Axe -> re-engages shatter protection!
        var fragileMendingDiamond = new LogicalRoleCatalog.ToolWearProfile(40.0, 5, 0, 0, 0, 0, true, false, 8, 1561);
        double costFragileMending = LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(6, fragileMendingDiamond, false, false, false);
        assertTrue(costIron < costFragileMending,
            "Critically low-durability Mending tool must still be protected from shattering before XP repair");

        // Fortune III Diamond Pickaxe (no Mending) vs plain Iron Pickaxe: save Fortune on plain stone, use on ores!
        var fortune3Diamond = new LogicalRoleCatalog.ToolWearProfile(40.0, 0, 0, 3, 0, 0, false, false, 1200, 1561);
        var plainIronPick = new LogicalRoleCatalog.ToolWearProfile(8.0, 0, 0, 0, 0, 0, false, false, 200, 250);
        assertTrue(
            LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(8, plainIronPick, false, false, false)
                < LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(6, fortune3Diamond, false, false, false),
            "Plain stone mining should conserve non-Mending Fortune III Diamond Pickaxe"
        );
        assertTrue(
            LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(12, fortune3Diamond, true, false, false)
                < LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(15, plainIronPick, true, false, false),
            "Ore mining should prefer Fortune III Diamond Pickaxe for expected yield bonus"
        );
    }

    @Test
    void testSymmetric3DVerticalConvergenceInvariant() {
        // Upward cave escape: startY=32, goalY=64 -> flat horizontal frontier at y=32.5 has NOT converged vertically
        assertFalse(Pathfinder.verticalFrontierConverged(32.0, 64.0, 32.5));
        assertTrue(Pathfinder.verticalFrontierConverged(32.0, 64.0, 33.2));
        assertTrue(Pathfinder.prefersTier1VerticalProgress(64.0, 32.0, 35.0));

        // Downward shaft digging: startY=64, goalY=56 -> flat surface frontier at y=63.5 has NOT converged vertically
        assertFalse(Pathfinder.verticalFrontierConverged(64.0, 56.0, 63.5));
        assertTrue(Pathfinder.verticalFrontierConverged(64.0, 56.0, 62.8));
        assertTrue(Pathfinder.prefersTier1VerticalProgress(56.0, 64.0, 61.0));
    }

    @Test
    void testWorkstationSessionDwellTimingBounds() {
        assertEquals(10, WorkstationSession.computeDwellTicks(0), "Minimum human container dwell is 0.5s (10 ticks)");
        assertEquals(16, WorkstationSession.computeDwellTicks(2), "2-op container dwell scales cleanly to 16 ticks");
        assertEquals(28, WorkstationSession.computeDwellTicks(12), "Container dwell caps cleanly at 28 ticks (1.4s)");
        WorkstationSession ws = new WorkstationSession();
        assertFalse(ws.isActive());
        assertNull(ws.getActivePos());
    }
}
