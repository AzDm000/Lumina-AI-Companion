package com.lumina.agent;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit tests for:
 * 1. First-principles protection, self-homestead Phi_anthro stripping, and anthropic field priors
 * 2. Vanilla Minecraft 1.21.4 exact isRedstoneConductor 1x1xH storage column stacking invariants
 * 3. Single mutable envelope free-aspect geometry & in-place L/W/+Y expansion with zero-exposure partition lists
 * 4. RAII scoped ephemeral resource lifecycle (hold live while scope active, release atomically on scope exit)
 * 5. Backwards-compatible legacy homestead.json migration & multi-container occupancy accounting
 */
public class HomesteadAndProtectionTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void loneWildTorchAndSelfHomesteadNodeHandling() {
        // Real human cognition: a lone torch in a natural cave is NOT a player house or untouchable asset!
        assertFalse(SubjectiveWorldView.isFunctionalAnchorBlock(Blocks.TORCH.defaultBlockState()),
            "TorchBlock must not be a strong 0.95 functional dwelling anchor");
        assertTrue(SubjectiveWorldView.craftednessPrior(Blocks.TORCH.defaultBlockState()) <= 0.20,
            "TorchBlock should carry only a weak contextual prior");
        assertFalse(SensitiveAuditManager.isHardProtectedAsset(Blocks.TORCH.defaultBlockState()),
            "Lone wilderness torch must not be a hard-blocked mining asset");

        // Genuine ownership & structural assets remain strictly protected
        assertTrue(SubjectiveWorldView.isFunctionalAnchorBlock(Blocks.CHEST.defaultBlockState()));
        assertTrue(SubjectiveWorldView.isFunctionalAnchorBlock(Blocks.WHITE_BED.defaultBlockState()));
        assertTrue(SensitiveAuditManager.isHardProtectedAsset(Blocks.CHEST.defaultBlockState()));
        assertTrue(SensitiveAuditManager.isHardProtectedAsset(Blocks.BARREL.defaultBlockState()));
        assertTrue(SensitiveAuditManager.isHardProtectedAsset(Blocks.OAK_SIGN.defaultBlockState()));
        assertTrue(SensitiveAuditManager.isHardProtectedAsset(Blocks.WHITE_BED.defaultBlockState()));

        // Self-stripping invariant: own "homestead" node in HomeGravityField must NOT pollute Phi_anthro!
        AgentConfig.HomeNode selfNode = new AgentConfig.HomeNode();
        selfNode.name = "homestead";
        AgentConfig.HomeNode townNode = new AgentConfig.HomeNode();
        townNode.name = "christmas_tree";
        assertTrue(SubjectiveWorldView.isSelfHomesteadHomeNode(selfNode),
            "Own homestead node must be stripped when computing external anthropic potential");
        assertFalse(SubjectiveWorldView.isSelfHomesteadHomeNode(townNode),
            "External player town/home nodes must remain protected in Phi_anthro");
    }

    @Test
    void vanillaStorageColumnStackingInvariants() {
        // 1. Chest on Chest is 100% LEGAL in vanilla MC 1.21.4 (Chest is NOT a redstone conductor!)
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.CHEST, Blocks.AIR),
            "Chest on top of Chest under air must be legal");
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.CHEST, Blocks.CHEST),
            "Middle Chest in a 3-high Chest stack must be legal");

        // 2. Chest directly beneath a solid full block (planks/cobblestone) is BLOCKED (locked lid!)
        assertFalse(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.CHEST, Blocks.OAK_PLANKS),
            "Chest directly beneath a solid roof block must be rejected");
        assertFalse(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.AIR, Blocks.COBBLESTONE),
            "Chest beneath cobblestone roof must be rejected");

        // 3. Chest beneath a non-conductor roof block (slab/glass) IS legal!
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.CHEST, Blocks.OAK_SLAB),
            "Chest directly beneath a non-conductor slab roof must be legal");
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.CHEST, Blocks.GLASS),
            "Chest directly beneath glass roof must be legal");

        // 4. CRITICAL VANILLA INVARIANT: Barrel IS a full redstone conductor -> NEVER place Barrel on top of Chest!
        assertFalse(HomesteadLayout.canPlaceBlockAtColumn(Blocks.BARREL, Blocks.CHEST, Blocks.AIR),
            "Barrel directly on top of a Chest would permanently lock the lower Chest and MUST be forbidden!");
        assertFalse(HomesteadLayout.canPlaceBlockAtColumn(Blocks.BARREL, Blocks.CHEST, Blocks.OAK_PLANKS),
            "Barrel on top of a Chest under solid roof MUST be forbidden!");

        // 5. Full 1 x 1 x H Barrel column flush against a solid ceiling IS 100% legal!
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.BARREL, Blocks.BARREL, Blocks.OAK_PLANKS),
            "Barrel flush against solid planks roof on top of Barrel must be legal");
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.BARREL, Blocks.COBBLESTONE, Blocks.OAK_PLANKS),
            "Ground Barrel under solid ceiling must be legal");

        // 6. Chest on top of Barrel under air IS legal (Barrel does not need an open lid above!)
        assertTrue(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.BARREL, Blocks.AIR),
            "Chest stacked on top of a Barrel with air above must be legal");
    }

    @Test
    void polymorphicStationClassificationAndVerticalFootprints() {
        assertEquals(HomesteadLayout.StationCapability.STORAGE, HomesteadLayout.classifyBlock(Blocks.CHEST));
        assertEquals(HomesteadLayout.StationCapability.STORAGE, HomesteadLayout.classifyBlock(Blocks.BARREL));
        assertEquals(HomesteadLayout.StationCapability.SMELTING, HomesteadLayout.classifyBlock(Blocks.FURNACE));
        assertEquals(HomesteadLayout.StationCapability.SMELTING, HomesteadLayout.classifyBlock(Blocks.BLAST_FURNACE));
        assertEquals(HomesteadLayout.StationCapability.SMELTING, HomesteadLayout.classifyBlock(Blocks.SMOKER));
        assertEquals(HomesteadLayout.StationCapability.SLEEP, HomesteadLayout.classifyBlock(Blocks.RED_BED));
        assertEquals(HomesteadLayout.StationCapability.CRAFTING, HomesteadLayout.classifyBlock(Blocks.CRAFTING_TABLE));

        // Extensible future workstations classify automatically via Minecraft Block hierarchy
        assertEquals(HomesteadLayout.StationCapability.UTILITY, HomesteadLayout.classifyBlock(Blocks.ANVIL));
        assertEquals(HomesteadLayout.StationCapability.UTILITY, HomesteadLayout.classifyBlock(Blocks.ENCHANTING_TABLE));
        assertEquals(HomesteadLayout.StationCapability.UTILITY, HomesteadLayout.classifyBlock(Blocks.BREWING_STAND));
        assertEquals(HomesteadLayout.StationCapability.UTILITY, HomesteadLayout.classifyBlock(Blocks.STONECUTTER));
        assertEquals(HomesteadLayout.StationCapability.UTILITY, HomesteadLayout.classifyBlock(Blocks.GRINDSTONE));

        HomesteadLayout.StationFootprint chestFp = HomesteadLayout.footprintOf(Blocks.CHEST);
        assertTrue(chestFp.needsOpenLidAbove());
        assertTrue(chestFp.allowStackVertical(), "Chests must allow vertical Chest-on-Chest stacking");

        HomesteadLayout.StationFootprint barrelFp = HomesteadLayout.footprintOf(Blocks.BARREL);
        assertFalse(barrelFp.needsOpenLidAbove());
        assertTrue(barrelFp.allowStackVertical());
        assertTrue(barrelFp.maxDy() >= 2, "Barrels must support full 1x1xH wall columns");

        HomesteadLayout.StationFootprint bedFp = HomesteadLayout.footprintOf(Blocks.WHITE_BED);
        assertEquals(2, bedFp.length());
        assertTrue(bedFp.needsOpenLidAbove());
    }

    @Test
    void singleMutableEnvelopeAndInPlaceExpansions() {
        // Free-aspect non-square envelope (5 wide x 7 long)
        HomesteadLayout.RoomVolume env = new HomesteadLayout.RoomVolume("core", "CORE_LIVING", -2, 2, 0, 3, -2, 4);
        List<HomesteadLayout.RoomVolume> single = List.of(env);

        assertEquals(5, env.outerWidthU());
        assertEquals(7, env.outerLengthV());
        assertEquals(HomesteadLayout.CellRole.DOORWAY, HomesteadLayout.classifyLocalCell(single, 0, 0, -2));
        assertEquals(HomesteadLayout.CellRole.WALL, HomesteadLayout.classifyLocalCell(single, 2, 0, 1));
        assertEquals(HomesteadLayout.CellRole.INTERIOR, HomesteadLayout.classifyLocalCell(single, 0, 1, 3));
        assertEquals(HomesteadLayout.CellRole.ROOF, HomesteadLayout.classifyLocalCell(single, 0, 3, 3));

        // Generates 4 horizontal in-place expansions (-U, +U, +V, -V) + RAISE_ROOF (+Y)
        List<HomesteadLayout.ExpansionCandidate> cands = HomesteadLayout.generateInPlaceExpansions(env);
        assertEquals(5, cands.size(), "3-high 5x7 envelope should yield 4 horizontal + 1 roof-raise expansion");

        HomesteadLayout.ExpansionCandidate rightExp = cands.stream()
            .filter(c -> "EXPAND_RIGHT".equals(c.label())).findFirst().orElseThrow();
        assertEquals(4, rightExp.expanded().uMax);
        assertFalse(rightExp.shiftsDoorway());
        // Old right wall (u=2, v=-1..3, dy=0..2) becomes interior -> 5 * 3 = 15 partition cells to clear AFTER new shell closes!
        assertEquals(15, rightExp.oldPartitionCells().size());
        assertEquals(HomesteadLayout.CellRole.INTERIOR, HomesteadLayout.classifyLocalCell(rightExp.expanded(), 2, 0, 1));
        assertEquals(HomesteadLayout.CellRole.WALL, HomesteadLayout.classifyLocalCell(rightExp.expanded(), 4, 0, 1));

        // Elevated wall torch finds solid exterior wall support at dy=2
        assertNotNull(HomesteadLayout.findWallTorchSupportDir(single, Direction.SOUTH, -1, 2, 0));
    }

    @Test
    void raiiScopedEphemeralLifecycleHoldsWhileActiveAndReleasesOnExit() {
        EphemeralBlockTracker.clearForTest();
        try {
            String dim = "minecraft:overworld";
            String scopeA = "project:craft_iron_chestplate:1";
            String scopeB = "project:mine_iron:2";

            // Project-owned field furnace & crafting table stay held live (scopeReleased == false)
            EphemeralBlockTracker.recordEntryInternal(
                dim, new BlockPos(-63, 63, 63), "furnace", false, "temp_furnace",
                scopeA, EphemeralBlockTracker.ReclaimClass.WORKSTATION
            );
            EphemeralBlockTracker.recordEntryInternal(
                dim, new BlockPos(-62, 63, 63), "crafting_table", false, "temp_crafting_table",
                scopeA, EphemeralBlockTracker.ReclaimClass.WORKSTATION
            );
            // Unrelated scope resource
            EphemeralBlockTracker.recordEntryInternal(
                dim, new BlockPos(-10, 64, 10), "furnace", false, "temp_furnace",
                scopeB, EphemeralBlockTracker.ReclaimClass.WORKSTATION
            );
            // Maneuver pillar is immediately eligible (scopeReleased == true)
            EphemeralBlockTracker.recordEntryInternal(
                dim, new BlockPos(0, 65, 0), "cobblestone", false, "nav_pillar",
                "maneuver", EphemeralBlockTracker.ReclaimClass.TERRAIN
            );

            List<EphemeralBlockTracker.FootprintEntry> before = EphemeralBlockTracker.snapshotEntriesForTest();
            assertEquals(4, before.size());
            long releasedBefore = before.stream().filter(e -> e.scopeReleased).count();
            assertEquals(1, releasedBefore, "Only maneuver pillar should be released while project scopes A & B are active");

            // Exiting scopeA triggers RAII destructor release ONLY for scopeA's 2 workstations!
            int releasedNow = EphemeralBlockTracker.releaseScope(scopeA);
            assertEquals(2, releasedNow);

            List<EphemeralBlockTracker.FootprintEntry> after = EphemeralBlockTracker.snapshotEntriesForTest();
            assertTrue(after.stream().filter(e -> scopeA.equals(e.ownerScope)).allMatch(e -> e.scopeReleased && e.isWorkstation()));
            assertTrue(after.stream().filter(e -> scopeB.equals(e.ownerScope)).noneMatch(e -> e.scopeReleased),
                "Unrelated active scopeB must remain untouched");
        } finally {
            EphemeralBlockTracker.clearForTest();
        }
    }

    @Test
    void legacySiteSnapshotMigratesAndCollapsesMultiRoomCleanly() {
        HomesteadManager.SiteSnapshot legacy = new HomesteadManager.SiteSnapshot();
        legacy.established = true;
        legacy.anchorX = 10;
        legacy.anchorY = 64;
        legacy.anchorZ = 20;
        legacy.chestPos = new HomesteadManager.PosDto(new BlockPos(11, 64, 21));
        legacy.furnacePos = new HomesteadManager.PosDto(new BlockPos(11, 64, 20));
        legacy.bedFootPos = new HomesteadManager.PosDto(new BlockPos(9, 64, 20));
        legacy.bedHeadPos = new HomesteadManager.PosDto(new BlockPos(9, 64, 21));
        // Simulate an older multi-room save (core + right wing)
        legacy.rooms.add(new HomesteadLayout.RoomVolume("core", "CORE_LIVING", -2, 2, 0, 3, -2, 2));
        legacy.rooms.add(new HomesteadLayout.RoomVolume("wing_r_1", "STORAGE_WING", 2, 6, 0, 3, -2, 2));

        legacy.ensureDefaultsAndMigrate();

        assertEquals(1, legacy.rooms.size(), "Multi-room legacy save must collapse into 1 canonical mutable envelope");
        assertEquals(-2, legacy.envelope().uMin);
        assertEquals(6, legacy.envelope().uMax);
        assertEquals(3, legacy.stations.size(), "Legacy chest, furnace, and bed must migrate into station registry");

        // Registering a 2nd stacked Barrel + an Anvil keeps all prior stations intact
        legacy.registerStation(new BlockPos(11, 65, 20), null, HomesteadLayout.StationCapability.STORAGE, Blocks.BARREL);
        legacy.registerStation(new BlockPos(9, 64, 19), null, HomesteadLayout.StationCapability.UTILITY, Blocks.ANVIL);

        long storageCount = legacy.stations.stream()
            .filter(s -> s.capabilityEnum() == HomesteadLayout.StationCapability.STORAGE)
            .count();
        assertEquals(2, storageCount, "Registry must retain multiple storage containers");
        assertTrue(legacy.hasStationAt(new BlockPos(9, 64, 19)), "Extensible Anvil station must be registered");

        // ContainerBelief occupancy accounting
        HomesteadLayout.ContainerBelief b1 = new HomesteadLayout.ContainerBelief(Map.of("cobblestone", 640), 23, 27, 1000L);
        assertTrue(b1.occupancy() >= 0.80, "23/27 slots should trigger >=80% expansion threshold");
        assertEquals(4, b1.freeSlots());
    }

    @Test
    void techTreeRejectsDestructiveGearSalvageSmeltingAndProtectsHealthyTools() {
        // Destructive equipment-to-nugget salvage recipes MUST be excluded from reverse-DAG smelting edges!
        assertTrue(TechTreePlanner.isDestructiveGearSalvageSmelt(
            List.of(Items.IRON_AXE, Items.IRON_PICKAXE, Items.IRON_CHESTPLATE, Items.IRON_HORSE_ARMOR), Items.IRON_NUGGET
        ), "Smelting iron tools/armor into 1 iron_nugget must be blocked");
        assertTrue(TechTreePlanner.isDestructiveGearSalvageSmelt(
            List.of(Items.GOLDEN_SWORD, Items.GOLDEN_HELMET, Items.GOLDEN_HORSE_ARMOR), Items.GOLD_NUGGET
        ), "Smelting gold gear into 1 gold_nugget must be blocked");

        // Normal material smelting recipes MUST remain intact!
        assertFalse(TechTreePlanner.isDestructiveGearSalvageSmelt(List.of(Items.RAW_IRON), Items.IRON_INGOT));
        assertFalse(TechTreePlanner.isDestructiveGearSalvageSmelt(List.of(Items.IRON_ORE), Items.IRON_INGOT));
        assertFalse(TechTreePlanner.isDestructiveGearSalvageSmelt(List.of(Items.OAK_LOG), Items.CHARCOAL));
        assertFalse(TechTreePlanner.isDestructiveGearSalvageSmelt(List.of(Items.SAND), Items.GLASS));
        assertFalse(TechTreePlanner.isDestructiveGearSalvageSmelt(List.of(Items.BEEF), Items.COOKED_BEEF));

        // Equipment safety guard protects healthy iron axe & essential slots while allowing raw materials
        ItemStack healthyAxe = new ItemStack(Items.IRON_AXE);
        healthyAxe.setDamageValue(5); // barely used (245/250 remaining!)
        assertFalse(TechTreePlanner.isSafeConsumableIngredient(healthyAxe, 3, Set.of()),
            "Barely-used iron axe must NEVER be consumed as a crafting/smelting ingredient");

        ItemStack essentialShovel = new ItemStack(Items.IRON_SHOVEL);
        essentialShovel.setDamageValue(essentialShovel.getMaxDamage() - 2);
        assertFalse(TechTreePlanner.isSafeConsumableIngredient(essentialShovel, 4, Set.of(4)),
            "Essential active role slot must NEVER be consumed as a raw ingredient");

        assertTrue(TechTreePlanner.isSafeConsumableIngredient(new ItemStack(Items.RAW_IRON, 4), 10, Set.of(0, 1)),
            "Raw iron ore must be freely consumable");
        assertTrue(TechTreePlanner.isSafeConsumableIngredient(new ItemStack(Items.OAK_PLANKS, 16), 11, Set.of(0, 1)),
            "Planks must be freely consumable");
    }

    @Test
    void explicitBlockTaskUtilityOutranksAutonomyAndYieldsToLethalThreat() {
        // Initial explicit player break_block (remSec=1.5, neutral socialMult=1.0, calm survivalBarrier=0)
        double uStart = AgentController.computeExplicitBlockTaskUtility(1.5, 1.0, 0.0, 1.0);
        assertTrue(uStart >= 0.64 && uStart < 0.75,
            "Explicit player break_block (" + uStart + ") must outrank AUTONOMY (0.42..0.55) & GOTO (0.52..0.62) while yielding to COMBAT (0.74+)");

        // Final-second hyperbolic finish momentum for a liked friend surges above routine melee
        double uFinish = AgentController.computeExplicitBlockTaskUtility(0.15, 1.4, 0.0, 1.0);
        assertTrue(uFinish >= 0.85,
            "Near-complete break_block for liked friend (" + uFinish + ") should retain finish momentum");

        // Lethal survival threat drops explicit block task so bot stays alive!
        double uDanger = AgentController.computeExplicitBlockTaskUtility(1.5, 1.0, 0.85, 1.0);
        assertTrue(uDanger < 0.25,
            "Under high survivalBarrier, explicit block task (" + uDanger + ") must yield to survival/flee");
    }

    @Test
    void screenSessionEnforcesStrictMutualExclusionAndZeroWhitelistLeaseClose() {
        WorkstationSession screen = new WorkstationSession();
        assertEquals(WorkstationSession.ScreenMode.WORLD, screen.getScreenMode());

        // 1. Acquire CONTAINER_MENU lease -> blocks PLAYER_INVENTORY (E-key) strictly!
        screen.beginTick();
        assertTrue(screen.tryAcquireContainerLeaseForTest("break_drain_container"));
        assertEquals(WorkstationSession.ScreenMode.CONTAINER_MENU, screen.getScreenMode());
        assertFalse(screen.tryRenewPlayerInventoryLease("loadout_prep_gui"),
            "E-key PLAYER_INVENTORY must be mutually exclusive with open CONTAINER_MENU");
        // Renewed this tick -> stays open at tick end
        assertFalse(screen.reconcileEndOfTick(null, null));
        assertEquals(WorkstationSession.ScreenMode.CONTAINER_MENU, screen.getScreenMode());

        // 2. Next tick: simulated COMBAT preemption (no behavior renews screen lease) -> auto-closes to WORLD!
        screen.beginTick();
        assertTrue(screen.reconcileEndOfTick(null, null),
            "Unrenewed CONTAINER_MENU lease must automatically close at end of tick with zero behavior whitelists");
        assertEquals(WorkstationSession.ScreenMode.WORLD, screen.getScreenMode());

        // 3. Acquire PLAYER_INVENTORY (E-key) lease -> blocks CONTAINER_MENU until E-key closes!
        screen.beginTick();
        assertTrue(screen.tryRenewPlayerInventoryLease("loadout_prep_gui"));
        assertEquals(WorkstationSession.ScreenMode.PLAYER_INVENTORY, screen.getScreenMode());
        assertFalse(screen.tryAcquireContainerLeaseForTest("smelt_furnace"),
            "CONTAINER_MENU must be mutually exclusive with active E-key PLAYER_INVENTORY");
        screen.releasePlayerInventoryLease();
        assertEquals(WorkstationSession.ScreenMode.WORLD, screen.getScreenMode());
    }

    @Test
    void drainExhaustionGuardUsesPureInventoryFingerprintNotTimers() {
        AgentController.DrainExhaustionGuard guard = new AgentController.DrainExhaustionGuard();
        BlockPos furnacePos = new BlockPos(-77, 63, 78);
        int fpFull = 123456;
        int fpChanged = 789012;

        // Before any completed pass (or after combat FAILED interruption) -> NEVER exhausted!
        assertFalse(guard.isExhausted(furnacePos, fpFull));

        // Partial progress (movedAny=true, stillHasItems=true) -> NOT exhausted, keep draining!
        guard.recordCompletedPass(furnacePos, true, true, fpFull);
        assertFalse(guard.isExhausted(furnacePos, fpFull));

        // Genuinely full backpack (movedAny=false, stillHasItems=true) -> exhausted for THIS exact inventory fingerprint!
        guard.recordCompletedPass(furnacePos, false, true, fpFull);
        assertTrue(guard.isExhausted(furnacePos, fpFull),
            "Full non-evictable backpack must stop infinite drain loop for identical inventory state");

        // The instant inventory changes (ate/dropped/stored/died), fingerprint mismatches -> draining auto-resumes!
        assertFalse(guard.isExhausted(furnacePos, fpChanged),
            "Any inventory change must invalidate exhaustion snapshot and re-enable draining");
    }

    @Test
    void dagCycleGuardFuelPredicateBedHeadroomAndL3StockPriority() {
        // 1. DAG cycle guard blocks shredding iron_ingot -> 9 iron_nugget when iron_ingot is already in visiting!
        TechTreePlanner.IngredientSlot ingotSlot = new TechTreePlanner.IngredientSlot(
            net.minecraft.world.item.crafting.Ingredient.of(Items.IRON_INGOT), 1, List.of(Items.IRON_INGOT)
        );
        TechTreePlanner.CraftRule unpackIngotRule = new TechTreePlanner.CraftRule(
            "iron_nugget", Items.IRON_NUGGET, 9, false, List.of(ingotSlot)
        );
        assertTrue(TechTreePlanner.createsVisitingCycle(unpackIngotRule, Set.of(Items.IRON_INGOT)),
            "iron_ingot -> iron_nugget -> iron_ingot cycle must be pruned");
        assertFalse(TechTreePlanner.createsVisitingCycle(unpackIngotRule, Set.of(Items.LANTERN)),
            "Legitimate lantern -> iron_nugget unpack must remain allowed");

        // 2. Single canonical furnace fuel predicate (eliminates TechTreePlanner vs AutonomyEngine mismatch)
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.COAL)));
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.CHARCOAL)));
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.SPRUCE_LOG)));
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.OAK_PLANKS)));
        assertTrue(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.STICK)));
        assertFalse(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.RAW_IRON)));
        assertFalse(TechTreePlanner.isUsableFurnaceFuel(new ItemStack(Items.IRON_AXE)));

        // 3. Bed headroom preservation: never stack chests/barrels on top of a bed head!
        assertFalse(HomesteadLayout.canPlaceBlockAtColumn(Blocks.CHEST, Blocks.WHITE_BED, Blocks.AIR),
            "Chest must NEVER be stacked on top of a BedBlock");
        assertFalse(HomesteadLayout.canPlaceBlockAtColumn(Blocks.BARREL, Blocks.WHITE_BED, Blocks.AIR),
            "Barrel must NEVER be stacked on top of a BedBlock");

        // 4. Distributed L3 stock prioritization puts high-value ores/ingots ahead of early low-value clutter
        Map<String, Integer> rawStock = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 18; i++) {
            rawStock.put("dirt_" + i, 64);
        }
        rawStock.put("cobblestone", 256);
        rawStock.put("raw_iron", 12);
        rawStock.put("diamond", 3);
        Map<String, Integer> top = HomesteadManager.prioritizeStockMap(rawStock, 5);
        assertTrue(top.containsKey("diamond"), "Diamonds must never be truncated out of prioritized L3 snapshot");
        assertTrue(top.containsKey("raw_iron"), "Raw iron from secondary barrels/chests must never be truncated");
    }

    /** Lightweight in-memory BlockGetter for pure headless 3D topology & raycast testing. */
    private static final class MapBlockGetter implements net.minecraft.world.level.BlockGetter {
        private final Map<BlockPos, BlockState> map = new java.util.HashMap<>();

        void set(BlockPos pos, BlockState state) {
            if (state == null || state.isAir()) map.remove(pos.immutable());
            else map.put(pos.immutable(), state);
        }

        void fillBox(int x0, int x1, int y0, int y1, int z0, int z1, BlockState state) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        set(new BlockPos(x, y, z), state);
                    }
                }
            }
        }

        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return map.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        @Override
        public net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return 256;
        }

        @Override
        public int getMinY() {
            return -64;
        }
    }

    @Test
    void globalPlacementInvariantsPreventOverpackingAndPreserveExistingStationSightlines() {
        // Build a 3x3 interior (5x5 outer) shelter centered at (0, 64, 0), facing NORTH (doorway at z=-2)
        MapBlockGetter world = new MapBlockGetter();
        HomesteadLayout.RoomVolume env = HomesteadLayout.defaultCoreRoom(2, 2, 2, 3);
        BlockPos center = new BlockPos(0, 64, 0);
        Direction out = Direction.NORTH;

        // Solid dirt ground + planks floor + walls + roof, open doorway at (0, 64..65, -2)
        world.fillBox(-4, 4, 63, 63, -4, 4, Blocks.OAK_PLANKS.defaultBlockState());
        for (int dy = 0; dy <= 3; dy++) {
            for (int u = -2; u <= 2; u++) {
                for (int v = -2; v <= 2; v++) {
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(env, u, dy, v);
                    if (role == HomesteadLayout.CellRole.WALL || role == HomesteadLayout.CellRole.ROOF) {
                        world.set(HomesteadManager.localToWorld(center, out, u, dy, v), Blocks.OAK_PLANKS.defaultBlockState());
                    }
                }
            }
        }

        // Place an existing corner chest at u=-1, dy=0, v=1 -> world (-1, 64, 1)
        BlockPos cornerChest = HomesteadManager.localToWorld(center, out, -1, 0, 1);
        world.set(cornerChest, Blocks.CHEST.defaultBlockState());
        List<BlockPos> stations = List.of(cornerChest);

        // 1. Valid opposite-wall barrel preserves doorway walkway & corner chest sightline -> ALLOWED
        BlockPos oppositeBarrel = HomesteadManager.localToWorld(center, out, 1, 0, 1);
        assertTrue(HomesteadTopology.verifyGlobalPlacementInvariants(
            world, env, center, out, stations, oppositeBarrel, Blocks.BARREL.defaultBlockState(), null
        ), "Wall-hugging barrel on opposite wall must pass global non-occlusion invariant");

        // 2. Blocking the doorway interior cell (u=0, dy=0, v=-1) -> REJECTED!
        BlockPos doorwayBlock = HomesteadManager.localToWorld(center, out, 0, 0, -1);
        assertFalse(HomesteadTopology.verifyGlobalPlacementInvariants(
            world, env, center, out, stations, doorwayBlock, Blocks.BARREL.defaultBlockState(), null
        ), "Placing a block directly on the doorway interior threshold must be rejected");

        // 3. Placing a redstone-conducting barrel directly above the existing chest -> REJECTED!
        assertFalse(HomesteadTopology.verifyGlobalPlacementInvariants(
            world, env, center, out, stations, cornerChest.above(), Blocks.BARREL.defaultBlockState(), null
        ), "Placing a barrel above an existing chest must be rejected by lid preservation");

        // 4. Packing blocks around the corner chest so its sightline is completely occluded -> REJECTED!
        world.set(HomesteadManager.localToWorld(center, out, -1, 0, 0), Blocks.BARREL.defaultBlockState());
        world.set(HomesteadManager.localToWorld(center, out, -1, 1, 0), Blocks.BARREL.defaultBlockState());
        world.set(HomesteadManager.localToWorld(center, out, 0, 0, 1), Blocks.BARREL.defaultBlockState());
        // Placing the final blocking barrel at (0, 1, 1) completely seals off all sightlines to cornerChest!
        BlockPos finalSealer = HomesteadManager.localToWorld(center, out, 0, 1, 1);
        assertFalse(HomesteadTopology.verifyGlobalPlacementInvariants(
            world, env, center, out, stations, finalSealer, Blocks.BARREL.defaultBlockState(), null
        ), "Placing a block that cuts off the last unobstructed sightline to an existing chest must be rejected");
    }

    @Test
    void continuousBarrierPhysicsAnd3DBreachDijkstraEmergeNaturalCountermeasuresForCobbleObsidianAndBedrock() {
        // Pure cost function mirroring vanilla getDestroyProgress (ZERO block-name branching in solver!)
        HomesteadTopology.BreakCostEvaluator ironPickEval = (pos, st) -> {
            if (st.isAir() || st.canBeReplaced()) return 0;
            if (st.is(Blocks.BEDROCK)) return HomesteadTopology.UNBREAKABLE_COST;
            if (st.is(Blocks.OBSIDIAN)) return 5000; // Iron pickaxe -> 250s/block
            if (st.is(Blocks.OAK_PLANKS)) return 15;
            if (st.is(Blocks.DIRT)) return 12;
            return 25;
        };
        HomesteadTopology.BreakCostEvaluator diamondPickEval = (pos, st) -> {
            if (st.isAir() || st.canBeReplaced()) return 0;
            if (st.is(Blocks.BEDROCK)) return HomesteadTopology.UNBREAKABLE_COST;
            if (st.is(Blocks.OBSIDIAN)) return 188; // Diamond pickaxe -> 9.4s/block
            if (st.is(Blocks.OAK_PLANKS)) return 15;
            if (st.is(Blocks.DIRT)) return 12;
            return 25;
        };

        HomesteadLayout.RoomVolume env = HomesteadLayout.defaultCoreRoom(2, 2, 2, 3);
        BlockPos center = new BlockPos(0, 64, 0);
        Direction out = Direction.NORTH;

        // Scenario A: Foreign cobblestone stuffed in doorway -> detected as affordable obstruction!
        MapBlockGetter cabin = new MapBlockGetter();
        cabin.fillBox(-6, 6, 62, 63, -6, 6, Blocks.DIRT.defaultBlockState());
        for (int dy = 0; dy <= 3; dy++) {
            for (int u = -2; u <= 2; u++) {
                for (int v = -2; v <= 2; v++) {
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(env, u, dy, v);
                    if (role == HomesteadLayout.CellRole.WALL || role == HomesteadLayout.CellRole.ROOF) {
                        cabin.set(HomesteadManager.localToWorld(center, out, u, dy, v), Blocks.OAK_PLANKS.defaultBlockState());
                    }
                }
            }
        }
        BlockPos doorCell = HomesteadManager.localToWorld(center, out, 0, 0, -2);
        cabin.set(doorCell, Blocks.COBBLESTONE.defaultBlockState());
        HomesteadTopology.ObstructionFinding cobbleObs = HomesteadTopology.findForeignObstruction(
            cabin, env, center, out, p -> false, List.of(), ironPickEval
        );
        assertNotNull(cobbleObs);
        assertTrue(cobbleObs.affordable(), "Foreign cobblestone in doorway must be cleared automatically");
        assertEquals(doorCell, cobbleObs.pos());

        // Scenario B: Doorway sealed with BEDROCK while wooden walls remain intact -> bypasses bedrock via planks!
        cabin.set(doorCell, Blocks.BEDROCK.defaultBlockState());
        cabin.set(doorCell.above(), Blocks.BEDROCK.defaultBlockState());
        int[] wb = HomesteadTopology.envelopeWorldBounds(env, center, out);
        HomesteadTopology.BreachPlan partialBedrock = HomesteadTopology.solveEscapeFromBox(
            cabin, center, wb[0], wb[1], wb[2], wb[3], wb[4], wb[5], ironPickEval, false
        );
        assertEquals(HomesteadTopology.BreachOutcome.AFFORDABLE_BREACH, partialBedrock.outcome(),
            "Partial bedrock doorway block must naturally route through cheap wooden side wall or under floor");
        assertNotNull(partialBedrock.firstBlockToMine());
        assertFalse(cabin.getBlockState(partialBedrock.firstBlockToMine()).is(Blocks.BEDROCK),
            "Solver must never select bedrock when a breakable wall/floor bypass exists");

        // Scenario C: Complete 6-sided OBSIDIAN tomb -> diamond pickaxe breaches, iron pickaxe flags TOOL_INSUFFICIENT!
        MapBlockGetter obsidianTomb = new MapBlockGetter();
        obsidianTomb.fillBox(-6, 6, 61, 63, -6, 6, Blocks.DIRT.defaultBlockState());
        obsidianTomb.fillBox(-2, 2, 63, 67, -2, 2, Blocks.OBSIDIAN.defaultBlockState());
        obsidianTomb.fillBox(-1, 1, 64, 66, -1, 1, Blocks.AIR.defaultBlockState());

        HomesteadTopology.BreachPlan obsDiamond = HomesteadTopology.solveEscapeFromBox(
            obsidianTomb, center, -2, 2, 63, 67, -2, 2, diamondPickEval, true
        );
        assertEquals(HomesteadTopology.BreachOutcome.AFFORDABLE_BREACH, obsDiamond.outcome(),
            "With diamond pickaxe, 2-block obsidian breach (376 ticks) must be affordable");

        HomesteadTopology.BreachPlan obsIron = HomesteadTopology.solveEscapeFromBox(
            obsidianTomb, center, -2, 2, 63, 67, -2, 2, ironPickEval, true
        );
        assertEquals(HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT, obsIron.outcome(),
            "Without diamond pickaxe, 6-sided obsidian tomb must report TOOL_INSUFFICIENT rather than punching for 8 minutes");
        assertEquals("obsidian", obsIron.dominantBarrierBlockId());

        // Scenario D: Complete 6-sided BEDROCK cage -> both escape (inside) and entry (outside) return SEALED_UNBREAKABLE!
        MapBlockGetter bedrockCage = new MapBlockGetter();
        bedrockCage.fillBox(-6, 6, 61, 63, -6, 6, Blocks.DIRT.defaultBlockState());
        bedrockCage.fillBox(-2, 2, 63, 67, -2, 2, Blocks.BEDROCK.defaultBlockState());
        bedrockCage.fillBox(-1, 1, 64, 66, -1, 1, Blocks.AIR.defaultBlockState());

        HomesteadTopology.BreachPlan insideBedrock = HomesteadTopology.solveEscapeFromBox(
            bedrockCage, center, -2, 2, 63, 67, -2, 2, diamondPickEval, true
        );
        assertEquals(HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE, insideBedrock.outcome());
        assertEquals("bedrock", insideBedrock.dominantBarrierBlockId());

        HomesteadTopology.BreachPlan outsideBedrock = HomesteadTopology.solveEntryIntoHomestead(
            bedrockCage, new BlockPos(0, 64, -4), env, center, out, diamondPickEval, true
        );
        assertEquals(HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE, outsideBedrock.outcome());
        assertEquals("bedrock", outsideBedrock.dominantBarrierBlockId());
    }

    @Test
    void thermodynamicFurnaceFuelLoadsExactAmountAndDistinguishesStackCapFromShortage() {
        java.util.function.ToIntFunction<ItemStack> burnFn = st -> TechTreePlanner.burnDurationTicks(null, st);

        // 1. Exact one-shot load without waste: 12 raw iron (2400t) + 10 planks (300t each) -> loads exactly 8 planks!
        ItemStack[] slot1 = {ItemStack.EMPTY};
        List<ItemStack> inv1 = new ArrayList<>(List.of(new ItemStack(Items.OAK_PLANKS, 10)));
        TechTreePlanner.FurnaceFuelAssessment r1 = TechTreePlanner.topUpFurnaceFuelThermodynamic(12, slot1, 0, inv1, burnFn);
        assertEquals(8, slot1[0].getCount(), "Must load exact 8 planks (2400t) for 12 raw iron in one go");
        assertEquals(2, inv1.get(0).getCount(), "Must not waste surplus planks beyond required burn ticks");
        assertFalse(r1.slot1AtStackCap());
        assertFalse(r1.genuineFuelShortage());

        // 2. Energy-density priority: Coal (1600t) beats Planks (300t) & Sticks (100t)
        ItemStack[] slot2 = {ItemStack.EMPTY};
        List<ItemStack> inv2 = new ArrayList<>(List.of(
            new ItemStack(Items.STICK, 16),
            new ItemStack(Items.OAK_PLANKS, 16),
            new ItemStack(Items.COAL, 5)
        ));
        TechTreePlanner.FurnaceFuelAssessment r2 = TechTreePlanner.topUpFurnaceFuelThermodynamic(12, slot2, 0, inv2, burnFn);
        assertTrue(slot2[0].is(Items.COAL));
        assertEquals(2, slot2[0].getCount(), "12 raw iron (2400t) needs exactly 2 coal (3200t)");
        assertEquals(3, inv2.get(2).getCount());
        assertFalse(r2.genuineFuelShortage());

        // 3. Live top-up while lit & partially fueled: 12 raw iron (2400t), slot1 has 2 planks (600t), estLit=200t -> adds 6 planks!
        ItemStack[] slot3 = {new ItemStack(Items.OAK_PLANKS, 2)};
        List<ItemStack> inv3 = new ArrayList<>(List.of(new ItemStack(Items.OAK_PLANKS, 12)));
        TechTreePlanner.FurnaceFuelAssessment r3 = TechTreePlanner.topUpFurnaceFuelThermodynamic(12, slot3, 200, inv3, burnFn);
        assertEquals(8, slot3[0].getCount(), "Must top up matching fuel while lit without waiting for flame-out");
        assertEquals(6, r3.totalInsertedCount());
        assertFalse(r3.genuineFuelShortage());

        // 4. Physical stack-cap saturation: 64 iron (12800t) with sticks capping slot1 at 64 (6400t) -> NOT a fuel shortage!
        ItemStack[] slot4 = {new ItemStack(Items.STICK, 32)};
        List<ItemStack> inv4 = new ArrayList<>(List.of(new ItemStack(Items.STICK, 64)));
        TechTreePlanner.FurnaceFuelAssessment r4 = TechTreePlanner.topUpFurnaceFuelThermodynamic(64, slot4, 0, inv4, burnFn);
        assertEquals(64, slot4[0].getCount());
        assertTrue(r4.slot1AtStackCap(), "64 sticks hitting slot-1 maxStackSize must be flagged as stack cap");
        assertFalse(r4.genuineFuelShortage(), "Stack-cap saturation must NEVER trigger wood-chopping shortage collapse");

        // 5. Genuine fuel shortage: 12 iron (2400t) with only 3 planks (900t) -> loads 3 planks & flags shortage (deficit 1500t)!
        ItemStack[] slot5 = {ItemStack.EMPTY};
        List<ItemStack> inv5 = new ArrayList<>(List.of(new ItemStack(Items.OAK_PLANKS, 3)));
        TechTreePlanner.FurnaceFuelAssessment r5 = TechTreePlanner.topUpFurnaceFuelThermodynamic(12, slot5, 0, inv5, burnFn);
        assertEquals(3, slot5[0].getCount());
        assertEquals(1500, r5.remainingDeficitTicks());
        assertFalse(r5.slot1AtStackCap());
        assertTrue(r5.genuineFuelShortage(), "True fuel deficit below stack cap must trigger wood-harvest collapse");

        // 6. Non-matching slot1 (1 stick) while inventory STILL holds plenty of coal (4800t) -> NOT a fuel shortage!
        ItemStack[] slot6 = {new ItemStack(Items.STICK, 1)};
        List<ItemStack> inv6 = new ArrayList<>(List.of(new ItemStack(Items.COAL, 3)));
        TechTreePlanner.FurnaceFuelAssessment r6 = TechTreePlanner.topUpFurnaceFuelThermodynamic(12, slot6, 0, inv6, burnFn);
        assertFalse(r6.genuineFuelShortage(), "Carrying enough coal for remaining deficit must NOT falsely chop trees");
    }
}
