package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Set;

/**
 * 4-Phase Autonomous Relocation Pipeline & Crash-Resilient Atomic Container Migration Controller.
 * Extracted from {@link HomesteadManager} to isolate relocation state machines from steady-state storage/audit.
 */
final class HomesteadRelocationController {

    private long lastOldSiteAuditMs = 0L;

    String startRelocation(
        HomesteadManager hm, HomesteadManager.PersistentData data,
        AgentPlayer bot, @Nullable BlockPos targetHint, String reason
    ) {
        if (!HomeGravityField.primaryHomeDim().equals(bot.serverLevel().dimension().location().toString())) {
            return "not_in_primary_home_dim";
        }
        if (hm.hasHomestead() && data.relocatePhase == HomesteadManager.RelocatePhase.NONE) {
            data.oldSiteToMigrate = data.activeSite;
            data.oldBelievedStock = new LinkedHashMap<>(data.believedChestStock);
            data.activeSite = new HomesteadManager.SiteSnapshot();
            data.believedChestStock = new LinkedHashMap<>();
        }
        data.relocateHintPos = targetHint != null ? new HomesteadManager.PosDto(targetHint) : null;
        data.relocateReason = (reason == null || reason.isBlank()) ? "管理员要求搬家迁址" : reason;
        data.relocatePhase = HomesteadManager.RelocatePhase.SCOUT_NEW_SITE;
        hm.saveAsync();
        AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_START", 0L,
            "reason=" + data.relocateReason + " hint=" + (targetHint != null ? targetHint.toShortString() : "auto"));
        return "relocation_started";
    }

    boolean tickRelocation(
        HomesteadManager hm, HomesteadManager.PersistentData data,
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (data.relocatePhase == HomesteadManager.RelocatePhase.NONE) return false;
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.primaryHomeDim().equals(level.dimension().location().toString())) return false;

        switch (data.relocatePhase) {
            case SCOUT_NEW_SITE -> {
                BlockPos hint = data.relocateHintPos != null ? data.relocateHintPos.toPos() : null;
                BlockPos avoidOld = data.oldSiteToMigrate != null ? data.oldSiteToMigrate.anchorPos() : null;
                if (hint != null && bot.blockPosition().distSqr(hint) > 20.0 * 20.0) {
                    moveExec.tickNavigate(bot, hint, 4.0, false, false, false, 0.92, true, fallMit, arbiter);
                    return true;
                }
                HomesteadManager.SiteSnapshot found = HomesteadScoutAndExpander.scoutHomesteadSite(bot, hint, avoidOld);
                if (found == null && hint != null) {
                    found = HomesteadScoutAndExpander.scoutHomesteadSite(bot, null, avoidOld);
                }
                if (found == null) {
                    AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_SCOUT_RETRY", 5_000L, "walking_outward");
                    BlockPos roam = bot.blockPosition().offset(20, 0, 16);
                    double sy = Pathfinder.findBestSurfaceInColumn(level, roam.getX(), roam.getZ(), bot.getY() - 8, bot.getY() + 8, bot.getY());
                    if (!Double.isNaN(sy)) {
                        moveExec.tickNavigate(bot, new BlockPos(roam.getX(), (int) Math.floor(sy), roam.getZ()), 2.5, false, false, false, 0.88, true, fallMit, arbiter);
                    }
                    return true;
                }
                data.activeSite = found;
                HomeGravityField.upsert(HomeGravityField.OVERWORLD_DIM, "homestead", found.anchorPos(), 28.0, 1.8);
                data.relocatePhase = HomesteadManager.RelocatePhase.BUILD_NEW_BASE;
                hm.saveAsync();
                AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_SITE_LOCKED", 0L,
                    "newAnchor=" + found.anchorPos().toShortString());
                return true;
            }

            case BUILD_NEW_BASE -> {
                Inventory inv = bot.getInventory();
                int missingShell = hm.countMissingEnclosureBlocks(level);
                boolean hasNewStorage = !hm.getOwnedStoragePositions().isEmpty();
                boolean carryingStorage = HomesteadPlacementUtil.findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST)) >= 0;

                if (!hasNewStorage && !carryingStorage) {
                    TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
                    carryingStorage = HomesteadPlacementUtil.findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST)) >= 0;
                    if (!carryingStorage) {
                        bot.getController().getAutonomyEngine().tickSustainableWoodHarvestExternal(
                            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
                        );
                        return true;
                    }
                }
                if (missingShell > 0 && HomesteadPlacementUtil.countShellBlocks(inv) < Math.min(12, missingShell)) {
                    TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
                    if (HomesteadPlacementUtil.countShellBlocks(inv) < Math.min(12, missingShell)) {
                        bot.getController().getAutonomyEngine().tickSustainableWoodHarvestExternal(
                            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
                        );
                        return true;
                    }
                }

                boolean building = hm.tickBuildSiteStep(bot, data.activeSite, moveExec, fallMit, arbiter, false);
                if (!building && hm.countMissingEnclosureBlocks(level) == 0 && !hm.getOwnedStoragePositions().isEmpty()) {
                    data.relocatePhase = data.oldSiteToMigrate != null
                        ? HomesteadManager.RelocatePhase.SHUTTLE_TRANSFER
                        : HomesteadManager.RelocatePhase.NONE;
                    hm.saveAsync();
                }
                return true;
            }

            case SHUTTLE_TRANSFER -> {
                if (data.oldSiteToMigrate == null) {
                    data.relocatePhase = HomesteadManager.RelocatePhase.NONE;
                    hm.saveAsync();
                    return false;
                }
                return tickShuttleTransfer(hm, data, bot, level, moveExec, fallMit, arbiter);
            }

            case DISMANTLE_OLD_SHELL -> {
                if (data.oldSiteToMigrate == null || data.oldSiteToMigrate.placedBlocks.isEmpty()) {
                    finishRelocation(hm, data, bot);
                    return false;
                }
                return tickDismantleOldShell(hm, data, bot, level, moveExec, fallMit, arbiter);
            }

            default -> { return false; }
        }
    }

    boolean tickContainerMigration(
        HomesteadManager hm, HomesteadManager.PersistentData data,
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!hm.hasPendingContainerMigration()) return false;
        ServerLevel level = bot.serverLevel();
        HomesteadManager.SiteSnapshot newSite = data.activeSite;
        if (newSite == null || !newSite.established) {
            data.activeContainerMigration = null;
            hm.saveAsync();
            return false;
        }
        HomesteadManager.ContainerMigrationTask task = data.activeContainerMigration;
        BlockPos srcPos = task.srcPos.toPos();
        BlockPos dstPos = task.dstPos.toPos();
        Inventory inv = bot.getInventory();
        int freeSlots = ItemValuationService.countEmptyMainSlots(inv);

        boolean dstLoadedAndNear = level.hasChunkAt(dstPos) && bot.blockPosition().distSqr(dstPos) <= 16.0 * 16.0;
        boolean dstConfirmedReady = dstLoadedAndNear && HomesteadManager.resolveAccessibleOwnedContainer(level, dstPos) != null;

        if (!dstConfirmedReady || freeSlots <= 2) {
            if (!dstLoadedAndNear) {
                BlockPos nav = hm.findAccessibleStandPosFor(level, dstPos, bot.blockPosition());
                moveExec.tickNavigate(bot, nav != null ? nav : dstPos, 2.0, false, true, true, 0.92, true, fallMit, arbiter);
                if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) hm.setBuildStepProgress(true);
                return true;
            }

            Container dstCont = HomesteadManager.resolveAccessibleOwnedContainer(level, dstPos);
            if (dstCont == null) {
                BlockState dstState = level.getBlockState(dstPos);
                Block preferredBlock = "chest".equals(task.blockId) ? Blocks.CHEST : Blocks.BARREL;
                BlockState aboveSt = level.getBlockState(dstPos.above());
                boolean lockedAbove = (dstState.getBlock() instanceof ChestBlock && ChestBlock.isChestBlockedAt(level, dstPos))
                    || !HomesteadLayout.canPlaceBlockAtColumn(level, dstPos, preferredBlock.defaultBlockState(), level.getBlockState(dstPos.below()), aboveSt);
                boolean blockedExternal = !dstState.isAir() && !dstState.canBeReplaced()
                    && !hm.isOwnedBlockPos(dstPos)
                    && SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, dstPos, dstState);

                if (lockedAbove || blockedExternal) {
                    BlockPos replacement = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, newSite, preferredBlock, null, 1, 1);
                    if (replacement == null) {
                        Block alt = (preferredBlock == Blocks.CHEST) ? Blocks.BARREL : Blocks.CHEST;
                        replacement = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, newSite, alt, null, 1, 1);
                    }
                    if (replacement != null) {
                        task.dstPos = new HomesteadManager.PosDto(replacement);
                        hm.saveAsync();
                        return true;
                    }
                    if (hm.tryPlanInPlaceExpansion(bot)) return true;
                    data.activeContainerMigration = null;
                    hm.saveAsync();
                    return false;
                }

                if (!dstState.isAir() && !dstState.canBeReplaced()) {
                    if (!MovementExecutor.canMineFromEye(level, bot, dstPos, MovementPhysics.INTERACT_REACH)) {
                        moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(dstPos, null),
                            false, true, true, 0.90, true, fallMit, arbiter);
                    } else {
                        moveExec.clearPathOnly();
                        moveExec.tickProgressiveMineBlock(bot, level, bot.getController().getGaze(), dstPos, arbiter, "migration_clear_dst", true, true);
                        hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(dstPos, level.getGameTime()));
                    }
                    return true;
                }

                int placeSlot = "chest".equals(task.blockId)
                    ? HomesteadPlacementUtil.findItemInInventory(inv, s -> s.is(Items.CHEST))
                    : HomesteadPlacementUtil.findItemInInventory(inv, s -> s.is(Items.BARREL));
                if (placeSlot < 0) {
                    placeSlot = HomesteadPlacementUtil.findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST));
                }
                if (placeSlot < 0) {
                    if (!TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot)) {
                        bot.getController().getAutonomyEngine().tickSustainableWoodHarvestExternal(
                            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
                        );
                    }
                    return true;
                }
                HomesteadPlacementUtil.placeContainerAt(hm, bot, newSite, dstPos, placeSlot, newSite.outwardDir().getCounterClockWise(), moveExec, fallMit, arbiter);
                return true;
            }

            if (freeSlots <= 2 || hm.hasValuableSurplusWorthStoring(bot)) {
                BlockPos sinkPos = dstPos;
                HomesteadLayout.ContainerBelief dstBelief = data.containerBeliefs.get(HomesteadLayout.posKey(dstPos));
                if (dstBelief != null && dstBelief.freeSlots() <= 0) {
                    BlockPos overflow = hm.selectBestDepositStoragePos(Set.of(dstPos));
                    if (overflow != null) sinkPos = overflow;
                    else if (hm.tryPlanInPlaceExpansion(bot)) return true;
                }
                final BlockPos activeSink = sinkPos;
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status wsSt = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(activeSink)) <= reachSq
                    ? ws.tickPacedMenuInteraction(
                        level, bot, activeSink, bot.getController().getGaze(), arbiter, "migration_unload_dst", 27,
                        () -> {
                            Container c = ws.getPacedOpsExecuted() == 0
                                ? hm.openAndAuditOwnedStorage(bot, activeSink)
                                : HomesteadManager.resolveAccessibleOwnedContainer(level, activeSink);
                            if (c == null) return false;
                            return hm.depositOneSurplusStackIntoOpenedStorage(bot, activeSink, c);
                        },
                        () -> {
                            Container c = HomesteadManager.resolveAccessibleOwnedContainer(level, activeSink);
                            if (c != null) hm.finishPacedStorageDepositSession(bot, activeSink, c);
                        }
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (wsSt == WorkstationSession.Status.NEED_APPROACH) {
                    BlockPos nav = hm.findAccessibleStandPosFor(level, activeSink, bot.blockPosition());
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(activeSink, nav),
                        false, true, true, 0.90, true, fallMit, arbiter);
                    return true;
                }
                if (wsSt == WorkstationSession.Status.IN_PROGRESS || wsSt == WorkstationSession.Status.COMPLETED) {
                    hm.setBuildStepProgress(true);
                    if (wsSt == WorkstationSession.Status.COMPLETED && ItemValuationService.countEmptyMainSlots(inv) <= 2) {
                        BlockPos altSink = hm.selectBestDepositStoragePos(Set.of(activeSink));
                        if (altSink != null) {
                            task.dstPos = new HomesteadManager.PosDto(altSink);
                            hm.saveAsync();
                        } else {
                            hm.tryPlanInPlaceExpansion(bot);
                        }
                    }
                    return true;
                }
            }
        }

        boolean srcLoadedAndNear = level.hasChunkAt(srcPos) && bot.blockPosition().distSqr(srcPos) <= 16.0 * 16.0;
        if (!srcLoadedAndNear) {
            BlockPos nav = hm.findAccessibleStandPosFor(level, srcPos, bot.blockPosition());
            moveExec.tickNavigate(bot, nav != null ? nav : srcPos, 2.0, false, true, true, 0.92, true, fallMit, arbiter);
            if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) hm.setBuildStepProgress(true);
            return true;
        }

        BlockState srcState = level.getBlockState(srcPos);
        if (!(srcState.getBlock() instanceof ChestBlock || srcState.getBlock() instanceof BarrelBlock)) {
            HomesteadPlacementUtil.pickupNearbyDropsImmediate(level, bot, srcPos);
            HomesteadManager.SiteSnapshot ownerSite = task.fromOldSite ? data.oldSiteToMigrate : data.activeSite;
            if (ownerSite != null) {
                ownerSite.removeStationAt(srcPos);
                HomesteadManager.removePlacedRecord(ownerSite, srcPos);
            }
            data.containerBeliefs.remove(HomesteadLayout.posKey(srcPos));
            hm.rebuildAggregateBelievedStock();
            data.activeContainerMigration = null;
            hm.saveAsync();
            AgentTelemetryProbe.record("HOMESTEAD", "CONTAINER_MIGRATION_SRC_GONE", 0L, "src=" + srcPos.toShortString());
            return true;
        }

        Container srcCont = HomesteadManager.resolveAccessibleOwnedContainer(level, srcPos);
        if (srcCont == null) {
            BlockPos aboveLid = srcPos.above();
            BlockState aboveSt = level.getBlockState(aboveLid);
            if (!aboveSt.isAir() && !aboveSt.getCollisionShape(level, aboveLid).isEmpty()
                && CompatBridge.canEditClaim(bot, aboveLid)
                && !SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, aboveLid, aboveSt)) {
                if (MovementExecutor.canMineFromEye(level, bot, aboveLid, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickProgressiveMineBlock(bot, level, bot.getController().getGaze(), aboveLid, arbiter, "migration_unblock_lid", false, true);
                } else {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(aboveLid, null), false, true, true, 0.90, true, fallMit, arbiter);
                }
            }
            return true;
        }
        boolean hasItemsInSrc = false;
        for (int s = 0; s < srcCont.getContainerSize(); s++) {
            if (!srcCont.getItem(s).isEmpty()) { hasItemsInSrc = true; break; }
        }

        if (hasItemsInSrc) {
            WorkstationSession ws = bot.getController().getWorkstationSession();
            double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
            WorkstationSession.Status wsSt = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(srcPos)) <= reachSq
                ? ws.tickPacedMenuInteraction(
                    level, bot, srcPos, bot.getController().getGaze(), arbiter, "migration_pull_src", 27,
                    () -> {
                        Container c = HomesteadManager.resolveAccessibleOwnedContainer(level, srcPos);
                        if (c == null || ItemValuationService.countEmptyMainSlots(inv) <= 1) return false;
                        for (int s = 0; s < c.getContainerSize(); s++) {
                            ItemStack st = c.getItem(s);
                            if (st.isEmpty()) continue;
                            ItemStack copy = st.copy();
                            if (inv.add(copy)) {
                                c.setItem(s, ItemStack.EMPTY);
                            } else {
                                c.setItem(s, copy);
                                if (copy.getCount() == st.getCount()) return false;
                            }
                            c.setChanged();
                            hm.updateContainerBeliefAndAggregate(srcPos, c);
                            return true;
                        }
                        return false;
                    },
                    () -> {
                        Container c = HomesteadManager.resolveAccessibleOwnedContainer(level, srcPos);
                        if (c != null) hm.updateContainerBeliefAndAggregate(srcPos, c);
                    }
                )
                : WorkstationSession.Status.NEED_APPROACH;
            if (wsSt == WorkstationSession.Status.NEED_APPROACH) {
                BlockPos nav = hm.findAccessibleStandPosFor(level, srcPos, bot.blockPosition());
                moveExec.tickNavigate(bot, nav != null ? nav : srcPos, nav != null ? 0.45 : 1.5,
                    false, true, true, 0.92, true, fallMit, arbiter);
                return true;
            }
            if (wsSt == WorkstationSession.Status.IN_PROGRESS || wsSt == WorkstationSession.Status.COMPLETED) {
                hm.setBuildStepProgress(true);
            }
            return true;
        }

        if (!MovementExecutor.canMineFromEye(level, bot, srcPos, MovementPhysics.INTERACT_REACH)) {
            BlockPos nav = hm.findAccessibleStandPosFor(level, srcPos, bot.blockPosition());
            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(srcPos, nav),
                false, true, true, 0.90, true, fallMit, arbiter);
            return true;
        }
        moveExec.clearPathOnly();
        final BlockPos reclaimSrcPos = srcPos.immutable();
        final BlockPos reclaimDstPos = dstPos.immutable();
        moveExec.tickProgressiveMineBlock(
            bot, level, bot.getController().getGaze(), reclaimSrcPos, arbiter, "migration_reclaim_src", false, true, -1, () -> {
                HomesteadPlacementUtil.pickupNearbyDropsImmediate(level, bot, reclaimSrcPos);
                HomesteadManager.SiteSnapshot ownerSite = task.fromOldSite ? data.oldSiteToMigrate : data.activeSite;
                if (ownerSite != null) {
                    ownerSite.removeStationAt(reclaimSrcPos);
                    HomesteadManager.removePlacedRecord(ownerSite, reclaimSrcPos);
                }
                data.containerBeliefs.remove(HomesteadLayout.posKey(reclaimSrcPos));
                hm.rebuildAggregateBelievedStock();
                data.activeContainerMigration = null;
                hm.saveAsync();
                AgentTelemetryProbe.record("HOMESTEAD", "CONTAINER_MIGRATION_DONE", 0L,
                    "src=" + reclaimSrcPos.toShortString() + " dst=" + reclaimDstPos.toShortString());
            }
        );
        hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(reclaimSrcPos, level.getGameTime()));
        return true;
    }

    private boolean tickShuttleTransfer(
        HomesteadManager hm, HomesteadManager.PersistentData data,
        AgentPlayer bot, ServerLevel level, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (hm.hasPendingContainerMigration()) {
            return tickContainerMigration(hm, data, bot, moveExec, fallMit, arbiter);
        }

        HomesteadManager.SiteSnapshot oldSite = data.oldSiteToMigrate;
        HomesteadManager.SiteSnapshot newSite = data.activeSite;
        Inventory inv = bot.getInventory();
        int freeSlots = ItemValuationService.countEmptyMainSlots(inv);

        long nowMs = System.currentTimeMillis();
        if (oldSite != null && oldSite.anchorPos() != null && level.hasChunkAt(oldSite.anchorPos())
            && bot.blockPosition().distSqr(oldSite.anchorPos()) <= 16.0 * 16.0
            && nowMs - lastOldSiteAuditMs >= 3_000L) {
            lastOldSiteAuditMs = nowMs;
            HomesteadTopology.BreakCostEvaluator eval = HomesteadTopology.liveEvaluator(level, bot, hm, true);
            HomesteadTopology.BreachPlan oldPlan = HomesteadTopology.solveEntryIntoHomestead(
                level, bot.blockPosition(), oldSite.envelope(), oldSite.anchorPos(), oldSite.outwardDir(),
                eval, LogicalRoleCatalog.findBestTerrainBlockSlot(inv) >= 0
            );
            if (oldPlan.outcome() == HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE
                || oldPlan.outcome() == HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT) {
                BridgeServer.emitActionEvent(bot, "homestead_compromised",
                    "Old homestead at " + oldSite.anchorPos().toShortString()
                        + " is sealed (" + oldPlan.outcome().name().toLowerCase()
                        + ", barrier=" + oldPlan.dominantBarrierBlockId() + "); completing relocation to new base.");
                data.activeContainerMigration = null;
                finishRelocation(hm, data, bot);
                return false;
            }
        }

        HomesteadLayout.StationRecord nextOldStorage = pickNextOldStorageRecord(level, oldSite);
        if (nextOldStorage != null && nextOldStorage.pos != null) {
            BlockPos srcPos = nextOldStorage.pos.toPos();
            BlockPos dstPos = hm.selectBestDepositStoragePos(Set.of());
            if (dstPos == null) {
                Block prefBlock = "chest".equals(nextOldStorage.blockId) ? Blocks.CHEST : Blocks.BARREL;
                dstPos = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, newSite, prefBlock, null, 1, 1);
            }
            if (dstPos != null) {
                hm.startContainerMigration(srcPos, dstPos, nextOldStorage.blockId, true);
                return tickContainerMigration(hm, data, bot, moveExec, fallMit, arbiter);
            }
        }

        boolean carryingTransferredStations = HomesteadPlacementUtil.findItemInInventory(inv,
            s -> s.is(Items.CHEST) || s.is(Items.BARREL) || s.is(Items.FURNACE)
                || s.is(Items.CRAFTING_TABLE) || s.getItem() instanceof BedItem) >= 0;

        boolean oldHasRemainingStations = hasRemainingOldStations(level, oldSite);
        if (freeSlots <= 2 || (!oldHasRemainingStations && (carryingTransferredStations || freeSlots < 26))) {
            BlockPos newCenter = newSite.anchorPos();
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(newCenter)) > 3.6) {
                moveExec.tickNavigate(bot, newCenter, 2.2, false, false, false, 0.92, true, fallMit, arbiter);
                return true;
            }
            if (hm.tickBuildSiteStep(bot, newSite, moveExec, fallMit, arbiter, false)) {
                return true;
            }
            BlockPos sink = hm.selectBestDepositStoragePos(Set.of());
            if (sink != null) {
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status wsSt = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(sink)) <= reachSq
                    ? ws.tickPacedMenuInteraction(
                        level, bot, sink, bot.getController().getGaze(), arbiter, "relocate_deposit_new", 27,
                        () -> {
                            Container newCont = ws.getPacedOpsExecuted() == 0
                                ? hm.openAndAuditOwnedStorage(bot, sink)
                                : HomesteadManager.resolveAccessibleOwnedContainer(level, sink);
                            if (newCont == null) return false;
                            return hm.depositOneSurplusStackIntoOpenedStorage(bot, sink, newCont);
                        },
                        () -> {
                            Container newCont = HomesteadManager.resolveAccessibleOwnedContainer(level, sink);
                            if (newCont != null) hm.finishPacedStorageDepositSession(bot, sink, newCont);
                        }
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (wsSt == WorkstationSession.Status.NEED_APPROACH) {
                    BlockPos nav = hm.findAccessibleStandPosFor(level, sink, bot.blockPosition());
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(sink, nav),
                        false, true, true, 0.90, true, fallMit, arbiter);
                    return true;
                }
                if (wsSt == WorkstationSession.Status.IN_PROGRESS) return true;
            }
            if (!oldHasRemainingStations) {
                data.relocatePhase = HomesteadManager.RelocatePhase.DISMANTLE_OLD_SHELL;
                hm.saveAsync();
            }
            return true;
        }

        if (!oldHasRemainingStations) {
            data.relocatePhase = HomesteadManager.RelocatePhase.DISMANTLE_OLD_SHELL;
            hm.saveAsync();
            return true;
        }

        BlockPos oldTarget = pickNextOldStationPos(level, oldSite);
        if (oldTarget == null) {
            data.relocatePhase = HomesteadManager.RelocatePhase.DISMANTLE_OLD_SHELL;
            hm.saveAsync();
            return true;
        }
        if (!level.hasChunkAt(oldTarget)
            || !MovementExecutor.canMineFromEye(level, bot, oldTarget, MovementPhysics.INTERACT_REACH)) {
            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(oldTarget, null),
                false, false, false, 0.92, true, fallMit, arbiter);
            return true;
        }

        BlockEntity be = level.getBlockEntity(oldTarget);
        if (be instanceof AbstractFurnaceBlockEntity fbe) {
            boolean hasItems = !fbe.getItem(0).isEmpty() || !fbe.getItem(1).isEmpty() || !fbe.getItem(2).isEmpty();
            if (hasItems) {
                WorkstationSession ws = bot.getController().getWorkstationSession();
                WorkstationSession.Status wsStatus = ws.tickPacedMenuInteraction(
                    level, bot, oldTarget, bot.getController().getGaze(), arbiter, "relocate_empty_furnace", 3,
                    () -> {
                        BlockEntity curBe = level.getBlockEntity(oldTarget);
                        if (!(curBe instanceof AbstractFurnaceBlockEntity curFbe)) return false;
                        for (int s = 0; s < 3; s++) {
                            ItemStack st = curFbe.getItem(s);
                            if (!st.isEmpty() && inv.add(st.copy())) {
                                curFbe.setItem(s, ItemStack.EMPTY);
                                curFbe.setChanged();
                                return true;
                            }
                        }
                        return false;
                    },
                    null
                );
                if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(oldTarget, null),
                        false, true, true, 0.92, true, fallMit, arbiter);
                    return true;
                }
                if (wsStatus == WorkstationSession.Status.IN_PROGRESS || wsStatus == WorkstationSession.Status.COMPLETED) {
                    return true;
                }
            }
        }

        moveExec.clearPathOnly();
        final BlockPos reclaimOldPos = oldTarget.immutable();
        moveExec.tickProgressiveMineBlock(
            bot, level, bot.getController().getGaze(), reclaimOldPos, arbiter, "homestead_reclaim_station", false, true, -1, () -> {
                HomesteadPlacementUtil.pickupNearbyDropsImmediate(level, bot, reclaimOldPos);
                oldSite.removeStationAt(reclaimOldPos);
                HomesteadManager.removePlacedRecord(oldSite, reclaimOldPos);
                hm.saveAsync();
            }
        );
        return true;
    }

    @Nullable
    private static HomesteadLayout.StationRecord pickNextOldStorageRecord(ServerLevel level, HomesteadManager.SiteSnapshot old) {
        old.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : old.stations) {
            if (sr != null && sr.pos != null && sr.capabilityEnum() == HomesteadLayout.StationCapability.STORAGE) {
                BlockPos p = sr.pos.toPos();
                if (!level.hasChunkAt(p) || !level.getBlockState(p).isAir()) return sr;
            }
        }
        return null;
    }

    private boolean tickDismantleOldShell(
        HomesteadManager hm, HomesteadManager.PersistentData data,
        AgentPlayer bot, ServerLevel level, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        HomesteadManager.SiteSnapshot oldSite = data.oldSiteToMigrate;
        oldSite.placedBlocks.removeIf(r -> level.hasChunkAt(r.pos()) && level.getBlockState(r.pos()).isAir());
        if (oldSite.placedBlocks.isEmpty()) {
            finishRelocation(hm, data, bot);
            return false;
        }

        oldSite.placedBlocks.sort(Comparator
            .<HomesteadManager.PlacedBlockRecord>comparingInt(r -> "TORCH".equals(r.role) || "DOOR".equals(r.role) ? 1000 : r.y)
            .reversed());

        HomesteadManager.PlacedBlockRecord next = oldSite.placedBlocks.get(0);
        final BlockPos p = next.pos().immutable();
        if (!MovementExecutor.canMineFromEye(level, bot, p, MovementPhysics.INTERACT_REACH)) {
            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(p, null),
                false, false, false, 0.90, true, fallMit, arbiter);
            return true;
        }
        if (hm.getActionCooldownTicks() > 0) return true;

        if ("FLOOR".equals(next.role) && p.getY() <= oldSite.anchorY - 1) {
            BlockState below = level.getBlockState(p.below());
            if (!below.isAir()) {
                oldSite.placedBlocks.remove(0);
                hm.saveAsync();
                return true;
            }
        }

        moveExec.clearPathOnly();
        moveExec.tickProgressiveMineBlock(
            bot, level, bot.getController().getGaze(), p, arbiter, "homestead_dismantle", false, true, -1, () -> {
                HomesteadPlacementUtil.pickupNearbyDropsImmediate(level, bot, p);
                oldSite.placedBlocks.removeIf(r -> r.pos().equals(p));
                hm.setActionCooldownTicks(2);
                hm.saveAsync();
            }
        );
        return true;
    }

    private void finishRelocation(HomesteadManager hm, HomesteadManager.PersistentData data, AgentPlayer bot) {
        BlockPos newPos = data.activeSite.anchorPos();
        data.oldSiteToMigrate = null;
        data.oldBelievedStock.clear();
        data.relocatePhase = HomesteadManager.RelocatePhase.NONE;
        data.siteInsecurity = 0.0;
        HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", newPos, 28.0, 1.8);
        hm.saveAsync();
        AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_COMPLETE", 0L, "newPos=" + newPos.toShortString());
        BridgeServer.emitActionEvent(bot, "homestead_relocated",
            String.format("迁址完成：旧基地已拆除，新基地落户在 (%d,%d,%d)。",
                newPos.getX(), newPos.getY(), newPos.getZ()));
    }

    private static boolean hasRemainingOldStations(ServerLevel level, HomesteadManager.SiteSnapshot old) {
        return pickNextOldStationPos(level, old) != null;
    }

    @Nullable
    private static BlockPos pickNextOldStationPos(ServerLevel level, HomesteadManager.SiteSnapshot old) {
        old.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : old.stations) {
            if (sr != null && sr.pos != null
                && sr.capabilityEnum() != HomesteadLayout.StationCapability.STORAGE) {
                BlockPos p = sr.pos.toPos();
                if (!level.hasChunkAt(p) || !level.getBlockState(p).isAir()) return p;
            }
        }
        return null;
    }
}
