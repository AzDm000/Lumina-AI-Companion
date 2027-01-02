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

class CombatAndBridgeInvariantsTest {

    @BeforeAll
    static void bootstrapRegistry() {
        TestWorldFixtures.bootstrapRegistry();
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
    void ravineSymmetricReachabilityDutyCycleShieldAndCorneredFleeInvariants() {
        // 1. Symmetric upward cliff-chasm R_eff: Zombie perched +6m ABOVE across 7m chasm must decay sharply!
        double rZombieAboveChasm = TacticalBlackboard.computeEffectiveThreatReachability(
            9.2, 60.0, 66.0, false, false, false, 0.0, true, false, 2.5, 0.0, 0.30, 0.0, 0.0
        );
        double rZombieOverheadDrop = TacticalBlackboard.computeEffectiveThreatReachability(
            3.0, 60.0, 63.0, false, false, false, 0.0, true, false, 2.5, 0.0, 0.65, 0.0, 0.0
        );
        assertTrue(rZombieAboveChasm < 0.12,
            "Zombie +6m above across ravine chasm must have low R_eff (got " + rZombieAboveChasm + ")");
        assertTrue(rZombieOverheadDrop > rZombieAboveChasm * 2.5,
            "Zombie directly overhead ready to drop must retain higher R_eff than across-chasm zombie");

        // 2. Topological impedance & PvE stalemate smoothly relax R_eff for unreachable melee standoffs
        double rBaseline = TacticalBlackboard.computeEffectiveThreatReachability(
            6.5, 60.0, 61.5, false, false, false, 0.0, true, false, 2.5, 0.0, 0.55, 0.0, 0.0
        );
        double rImpeded = TacticalBlackboard.computeEffectiveThreatReachability(
            6.5, 60.0, 61.5, false, false, false, 0.0, true, false, 2.5, 0.0, 0.55, 14.0, 18.0
        );
        assertTrue(rImpeded < rBaseline * 0.25,
            "Sustained topological impedance + PvE stalemate must decay R_eff sharply (base=" + rBaseline + ", imp=" + rImpeded + ")");

        // 3. Wobble-proof engagement activity: tiny +-0.35 m/s jitter must NOT ratchet activity up!
        double act = 0.25;
        for (int i = 0; i < 60; i++) {
            double wobble = (i % 2 == 0) ? 0.35 : -0.35;
            act = TacticalBlackboard.updateEngagementActivity(act, wobble, false, false, 0.1);
        }
        assertTrue(act < 0.15, "Small +-0.35 m/s wobble must relax rather than ratchet engagementActivity (got " + act + ")");

        // 4. Kinematic intercept probability gates distant / perched mobs from locking shield
        double pCloseLevel = CombatSurvivalMath.computeKinematicMeleeInterceptProb(2.6, 2.5, 0.2, 1.5, 4.6, 0.7, true);
        double pHighLedge = CombatSurvivalMath.computeKinematicMeleeInterceptProb(5.0, 2.5, 4.5, 0.2, 4.6, 0.3, true);
        double pNoLos = CombatSurvivalMath.computeKinematicMeleeInterceptProb(2.4, 2.5, 0.0, 2.0, 4.6, 0.8, false);
        assertTrue(pCloseLevel > 0.85, "Close level rusher must yield high intercept prob (got " + pCloseLevel + ")");
        assertTrue(pHighLedge < 0.05, "Mob +4.5m on high ledge must yield near-zero intercept prob (got " + pHighLedge + ")");
        assertEquals(0.0, pNoLos, 1e-6, "Occluded mob must yield zero intercept prob");

        // 5. Low-HP duty-cycle shield breakout: at 5.8 HP vs Zombie (~2.1 net dmg) with 100% Diamond Sword charge,
        // holding shield for 16 ticks MUST yield negative margin so the bot drops shield and counter-swings!
        double mFreshLowHp = CombatSurvivalMath.computeMeleeShieldMargin(2.1, 5.8, 0.30, pCloseLevel, 0.85, 0.0, true, 0);
        double mReadyAfterBlock = CombatSurvivalMath.computeMeleeShieldMargin(2.1, 5.8, 1.0, pCloseLevel, 0.85, 0.0, true, 16);
        assertTrue(mFreshLowHp > 0.0, "Mid-cooldown low-HP bot under active swing should briefly raise shield (" + mFreshLowHp + ")");
        assertTrue(mReadyAfterBlock < 0.0, "Charged low-HP bot after 16t blocking must break out to swing (" + mReadyAfterBlock + ")");

        // 6. Cornered cliff-ledge vs open-ground flee modulation
        double uFleeCorneredWinnable = AgentController.computeNonExplosiveFleeUtility(0.45, 0.12, 2.25);
        double uFleeOpenOutmatched = AgentController.computeNonExplosiveFleeUtility(0.75, 0.85, 0.55);
        assertTrue(uFleeCorneredWinnable < 0.25,
            "Cornered cliff-ledge bot with winnable 1v1 margin must NOT panic-flee (got " + uFleeCorneredWinnable + ")");
        assertTrue(uFleeOpenOutmatched > 0.72,
            "Outmatched bot on open ground must decisively flee (got " + uFleeOpenOutmatched + ")");

        // 7. Persistent SocialHabituation exponential cooldown, distant_watch episode cap, and novelty reset
        assertEquals(60_000L, TacticalBlackboard.computeSocialHabituationCooldownMs(0.0, 60_000L, 600_000L));
        assertEquals(120_000L, TacticalBlackboard.computeSocialHabituationCooldownMs(1.0, 60_000L, 600_000L));
        assertEquals(240_000L, TacticalBlackboard.computeSocialHabituationCooldownMs(2.0, 60_000L, 600_000L));
        assertEquals(600_000L, TacticalBlackboard.computeSocialHabituationCooldownMs(5.0, 60_000L, 600_000L));

        TacticalBlackboard tbb = new TacticalBlackboard();
        java.util.UUID observer = java.util.UUID.randomUUID();
        long t0 = 1_000_000L;
        assertTrue(tbb.canEmitSocialCue(observer, "distant_watch", 14.0, t0), "First distant watch emits");
        assertFalse(tbb.canEmitSocialCue(observer, "distant_watch", 14.0, t0 + 180_000L),
            "Repeated distant watch in same episode must be capped at 1 even after 3 min");
        assertTrue(tbb.canEmitSocialCue(observer, "trailing", 12.0, t0 + 10_000L),
            "Escalating from distant_watch to trailing must break habituation immediately");
        assertFalse(tbb.canEmitSocialCue(observer, "close_stare", 5.0, t0 + 20_000L),
            "Non-escalating close_stare within cooldown must stay suppressed");
        tbb.notifySocialInteraction(observer);
        assertTrue(tbb.canEmitSocialCue(observer, "distant_watch", 14.0, t0 + 250_000L),
            "Genuine player interaction resets distant_watch episode cap");
    }
}
