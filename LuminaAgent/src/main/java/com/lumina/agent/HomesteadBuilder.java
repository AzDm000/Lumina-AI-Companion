package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.Set;

/**
 * Multi-Room Volumetric Shelter Builder, Foreign-Obstruction Cleaner, Siege-Breach Auditor & Corridor Reconnector.
 * Extracted from {@link HomesteadManager} to isolate incremental construction from storage & persistence.
 */
final class HomesteadBuilder {

    private long lastTopologyAuditMs = 0L;
    private long lastTrappedAlertMs = 0L;

    boolean tickBuildSiteStep(
        HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter, boolean shellOptional
    ) {
        site.ensureDefaultsAndMigrate();
        ServerLevel level = bot.serverLevel();
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        HomesteadLayout.RoomVolume core = site.rooms.get(0);
        HomesteadLayout.LocalBounds bounds = HomesteadLayout.computeUnionBounds(site.rooms);
        int hw = site.hw(), fd = site.fd(), bd = site.bd();

        if (bot.position().distanceTo(Vec3.atBottomCenterOf(HomesteadScoutAndExpander.localToWorld(center, out, 0, 0, core.vMin - 1))) > 6.5
            && bot.position().distanceTo(Vec3.atBottomCenterOf(center)) > 6.5) {
            moveExec.tickNavigate(bot, HomesteadScoutAndExpander.localToWorld(center, out, 0, 0, core.vMin - 1),
                2.2, true, true, true, 0.90, true, fallMit, arbiter);
            return true;
        }
        if (hm.getActionCooldownTicks() > 0) {
            hm.setBuildStepProgress(true);
            return true;
        }

        GazeController gaze = bot.getController().getGaze();
        HomesteadTopology.BreakCostEvaluator costEval = HomesteadTopology.liveEvaluator(level, bot, hm, true);
        HomesteadTopology.BreakCostEvaluator territorialEval = HomesteadTopology.territorialLiveEvaluator(level, bot, hm, true);
        HomesteadTopology.ObstructionFinding foreignObs = HomesteadTopology.findForeignObstruction(
            level, core, center, out, hm::isOwnedBlockPos, HomesteadScoutAndExpander.collectLiveStationPositions(level, site), territorialEval
        );
        if (foreignObs != null && foreignObs.affordable()) {
            BlockPos obsPos = foreignObs.pos();
            BlockState obsSt = level.getBlockState(obsPos);
            if (!obsSt.isAir() && !obsSt.canBeReplaced()) {
                if (!MovementExecutor.canMineFromEye(level, bot, obsPos, MovementPhysics.INTERACT_REACH)) {
                    BlockPos stand = hm.findAccessibleStandPosFor(level, obsPos, bot.blockPosition());
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(obsPos, stand),
                        false, false, false, 0.90, true, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    if (bot.getController().getAutonomyEngine().tryBootstrapToolForBlock(
                        level, bot, obsSt, moveExec, fallMit, gaze, arbiter)) {
                        hm.setBuildStepProgress(true);
                        return true;
                    }
                    moveExec.tickProgressiveMineBlock(bot, level, gaze, obsPos, arbiter, "homestead_clear_obstruction", false, true);
                    hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(obsPos, level.getGameTime()));
                }
                return true;
            }
        }

        long nowMs = System.currentTimeMillis();
        if (nowMs - lastTopologyAuditMs >= 2_000L && site == hm.getActiveSiteInternal()) {
            lastTopologyAuditMs = nowMs;
            boolean botInside = hm.isInsideOwnedEnvelope(bot.blockPosition());
            boolean hasPillarBlocks = LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory()) >= 0;
            HomesteadTopology.BreachPlan plan;
            if (botInside) {
                int[] wb = HomesteadTopology.envelopeWorldBounds(core, center, out);
                plan = HomesteadTopology.solveEscapeFromBox(
                    level, bot.blockPosition(), wb[0], wb[1], wb[2], wb[3], wb[4], wb[5], costEval, hasPillarBlocks
                );
            } else if (bot.blockPosition().distSqr(center) <= 14.0 * 14.0) {
                plan = HomesteadTopology.solveEntryIntoHomestead(
                    level, bot.blockPosition(), core, center, out, costEval, hasPillarBlocks
                );
            } else {
                plan = null;
            }

            if (plan != null) {
                if (plan.outcome() == HomesteadTopology.BreachOutcome.AFFORDABLE_BREACH && plan.firstBlockToMine() != null) {
                    BlockPos bp = plan.firstBlockToMine();
                    if (!MovementExecutor.canMineFromEye(level, bot, bp, MovementPhysics.INTERACT_REACH)) {
                        BlockPos stand = hm.findAccessibleStandPosFor(level, bp, bot.blockPosition());
                        moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(bp, stand),
                            false, false, false, 0.90, true, fallMit, arbiter);
                    } else {
                        moveExec.clearPathOnly();
                        moveExec.tickProgressiveMineBlock(bot, level, gaze, bp, arbiter,
                            botInside ? "homestead_breach_escape" : "homestead_breach_entry", true, true);
                        hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(bp, level.getGameTime()));
                    }
                    return true;
                }
                if (plan.outcome() == HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE
                    || plan.outcome() == HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT) {
                    if (!botInside && !hm.isRelocating()) {
                        hm.abandonUnreachableAndRelocate(bot, plan.dominantBarrierBlockId(), plan.outcome().name().toLowerCase());
                        return true;
                    }
                    if (botInside) {
                        int chorusSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.is(Items.CHORUS_FRUIT));
                        if (chorusSlot >= 0) {
                            if (chorusSlot < 9) {
                                final int useChorus = chorusSlot;
                                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 88, 6, "chorus_escape", true, () -> {
                                    if (arbiter.selectHotbarSlot(bot, useChorus)) {
                                        bot.startUsingItem(InteractionHand.MAIN_HAND);
                                    }
                                });
                                hm.setBuildStepProgress(true);
                            } else {
                                bot.getController().getLoadoutPrep().requestSlotFetch(chorusSlot);
                            }
                            return true;
                        }
                        if (nowMs - lastTrappedAlertMs >= 60_000L) {
                            lastTrappedAlertMs = nowMs;
                            String barrier = plan.dominantBarrierBlockId().isEmpty() ? "solid_barrier" : plan.dominantBarrierBlockId();
                            BridgeServer.emitActionEvent(bot, "trapped_in_enclosure",
                                "Trapped inside enclosure at " + bot.blockPosition().toShortString()
                                    + " (outcome=" + plan.outcome().name().toLowerCase()
                                    + ", barrier=" + barrier + ", minBreakTicks=" + plan.totalBreakTicks() + ")");
                        }
                        hm.setBuildStepProgress(false);
                        return false;
                    }
                }
            }
        }

        // 0c. Terrain-Adaptive Clearing across envelope
        int doorU = Math.max(core.uMin + 1, Math.min(core.uMax - 1, 0));
        for (int dy = Math.max(bounds.dyMin() + 1, core.dyMin); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = Math.min(bounds.vMin(), core.vMin - 1); v <= bounds.vMax(); v++) {
                    boolean isFrontApproach = (v == core.vMin - 1 && u == doorU && dy >= core.dyMin && dy <= core.dyMin + 1);
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v);
                    if (!isFrontApproach && role == HomesteadLayout.CellRole.OUTSIDE) continue;
                    if (role == HomesteadLayout.CellRole.FLOOR) continue;

                    BlockPos clearPos = HomesteadScoutAndExpander.localToWorld(center, out, u, dy, v);
                    if (hm.isOwnedBlockPos(clearPos) || site.isPendingPartitionPos(clearPos)) continue;
                    BlockState cur = level.getBlockState(clearPos);
                    if (cur.isAir() || cur.canBeReplaced()) continue;
                    boolean isPerimeterOrRoof = role == HomesteadLayout.CellRole.WALL || role == HomesteadLayout.CellRole.ROOF;
                    if (site.reuseNaturalWalls && isPerimeterOrRoof && HomesteadScoutAndExpander.isReusableNaturalWall(level, clearPos, cur)) {
                        continue;
                    }
                    if (cur.getBlock() instanceof DoorBlock || cur.getBlock() instanceof BedBlock
                        || SubjectiveWorldView.isFunctionalAnchorBlock(cur)
                        || SubjectiveWorldView.craftednessPrior(cur) >= 0.85) {
                        continue;
                    }
                    if (!CompatBridge.canEditClaim(bot, clearPos)
                        || SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, clearPos, cur)) {
                        continue;
                    }
                    int clearCost = costEval.breakTicks(clearPos, cur);
                    if (clearCost > HomesteadTopology.AFFORDABLE_CLEAR_TICKS) continue;
                    if (!MovementExecutor.canMineFromEye(level, bot, clearPos, MovementPhysics.INTERACT_REACH)) {
                        moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(clearPos, null),
                            false, false, false, 0.88, true, fallMit, arbiter);
                    } else {
                        moveExec.clearPathOnly();
                        if (bot.getController().getAutonomyEngine().tryBootstrapToolForBlock(
                            level, bot, cur, moveExec, fallMit, gaze, arbiter)) {
                            hm.setBuildStepProgress(true);
                            return true;
                        }
                        moveExec.tickProgressiveMineBlock(bot, level, gaze, clearPos, arbiter, "homestead_site_grade", true, true);
                        hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(clearPos, level.getGameTime()));
                    }
                    return true;
                }
            }
        }

        // 1. Sturdy FLOOR across all rooms + front threshold
        for (int dy = bounds.dyMin(); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    if (HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v) != HomesteadLayout.CellRole.FLOOR) continue;
                    BlockPos floorPos = HomesteadScoutAndExpander.localToWorld(center, out, u, dy, v);
                    BlockState st = level.getBlockState(floorPos);
                    if (st.isAir() || st.canBeReplaced() || !st.isFaceSturdy(level, floorPos, Direction.UP)) {
                        int slot = HomesteadPlacementUtil.findFoundationFillSlot(bot.getInventory());
                        if (slot >= 0 && HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, floorPos, slot, "FLOOR", moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    }
                }
            }
        }
        BlockPos porchFloor = HomesteadScoutAndExpander.localToWorld(center, out, 0, core.dyMin - 1, core.vMin - 1);
        if (!level.getBlockState(porchFloor).isFaceSturdy(level, porchFloor, Direction.UP)) {
            int slot = HomesteadPlacementUtil.findFoundationFillSlot(bot.getInventory());
            if (slot >= 0 && HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, porchFloor, slot, "FLOOR", moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // Clear replaceable tall grass/snow inside interior & doorway
        for (int dy = bounds.dyMin() + 1; dy < bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v);
                    if (role != HomesteadLayout.CellRole.INTERIOR && role != HomesteadLayout.CellRole.DOORWAY) continue;
                    BlockPos ip = HomesteadScoutAndExpander.localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(ip);
                    if (!cur.isAir() && cur.canBeReplaced() && !(cur.getBlock() instanceof DoorBlock)) {
                        if (!MovementExecutor.canMineFromEye(level, bot, ip, MovementPhysics.INTERACT_REACH)) {
                            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(ip, null),
                                false, false, false, 0.88, true, fallMit, arbiter);
                        } else {
                            moveExec.clearPathOnly();
                            moveExec.tickProgressiveMineBlock(bot, level, gaze, ip, arbiter, "homestead_clear_veg", true, false);
                            hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(ip, level.getGameTime()));
                        }
                        return true;
                    }
                }
            }
        }

        // 2. Storage Columns & Functional Station Placement (blocked while old expansion partition awaits clearing)
        if (site.pendingPartitionClear.isEmpty()) {
            boolean needStorageNow = hm.getOwnedStoragePositions().isEmpty() || hm.needsStorageExpansion();
            if (needStorageNow) {
                int bSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.is(Items.BARREL));
                int cSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.is(Items.CHEST));
                int chosenSlot = -1;
                BlockPos storageSlotPos = null;
                if (bSlot >= 0) {
                    storageSlotPos = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, site, Blocks.BARREL, null, hw - 1, bd - 1);
                    if (storageSlotPos != null) chosenSlot = bSlot;
                }
                if (storageSlotPos == null && cSlot >= 0) {
                    storageSlotPos = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, site, Blocks.CHEST, null, hw - 1, bd - 1);
                    if (storageSlotPos != null) chosenSlot = cSlot;
                }
                if (storageSlotPos != null && chosenSlot >= 0) {
                    if (HomesteadPlacementUtil.placeContainerAt(hm, bot, site, storageSlotPos, chosenSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                        return true;
                    }
                } else if ((bSlot >= 0 || cSlot >= 0) && hm.tryExpandOrRelocateForSpace(bot, "仓库空间饱和且无法原地扩建，自动搬家")) {
                    return true;
                }
            }

            if (!hasLiveStation(level, site, HomesteadLayout.StationCapability.CRAFTING)) {
                int tSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.is(Items.CRAFTING_TABLE));
                if (tSlot >= 0) {
                    BlockPos tablePos = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, site, Blocks.CRAFTING_TABLE, null, hw - 1, -(fd - 1));
                    if (tablePos != null) {
                        if (HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, tablePos, tSlot, "FUNCTIONAL", moveExec, fallMit, arbiter)) {
                            if (level.getBlockState(tablePos).getBlock() instanceof CraftingTableBlock) {
                                site.registerStation(tablePos, null, HomesteadLayout.StationCapability.CRAFTING, Blocks.CRAFTING_TABLE);
                                hm.saveAsync();
                            }
                            return true;
                        }
                    } else if (hm.tryExpandOrRelocateForSpace(bot, "空间不足安放工作台且无法原地扩建，自动搬家")) {
                        return true;
                    }
                }
            }

            if (!hasLiveStation(level, site, HomesteadLayout.StationCapability.SMELTING)) {
                int fSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(),
                    s -> s.is(Items.FURNACE) || s.is(Items.BLAST_FURNACE) || s.is(Items.SMOKER));
                if (fSlot >= 0) {
                    Block fBlock = ((BlockItem) bot.getInventory().getItem(fSlot).getItem()).getBlock();
                    BlockPos furnacePos = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, site, fBlock, null, hw - 1, 0);
                    if (furnacePos != null) {
                        if (HomesteadPlacementUtil.placeDirectionalFunctionalAt(hm, bot, site, furnacePos, fSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    } else if (hm.tryExpandOrRelocateForSpace(bot, "空间不足安放熔炉且无法原地扩建，自动搬家")) {
                        return true;
                    }
                }
            }

            Direction backDir = out.getOpposite();
            if (!hasLiveStation(level, site, HomesteadLayout.StationCapability.SLEEP)) {
                int bSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof BedItem);
                if (bSlot >= 0) {
                    Block bedBlock = ((BedItem) bot.getInventory().getItem(bSlot).getItem()).getBlock();
                    BlockPos bedFoot = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, site, bedBlock, backDir, -(hw - 1), 0);
                    if (bedFoot != null) {
                        if (HomesteadPlacementUtil.placeBedAt(hm, bot, site, bedFoot, bedFoot.relative(backDir), backDir, bSlot, moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    } else if (hm.tryExpandOrRelocateForSpace(bot, "空间不足安放床铺且无法原地扩建，自动搬家")) {
                        return true;
                    }
                }
            }

            int utilSlot = findCarriedUnplacedUtilitySlot(bot.getInventory(), site);
            if (utilSlot >= 0) {
                Block utilBlock = ((BlockItem) bot.getInventory().getItem(utilSlot).getItem()).getBlock();
                BlockPos utilPos = HomesteadScoutAndExpander.solveAccessibleStationSlot(level, site, utilBlock, null, 0, bd - 1);
                if (utilPos != null) {
                    if (HomesteadPlacementUtil.placeDirectionalFunctionalAt(hm, bot, site, utilPos, utilSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                        return true;
                    }
                } else if (hm.tryExpandOrRelocateForSpace(bot, "空间不足安放新工作站且无法原地扩建，自动搬家")) {
                    return true;
                }
            }

            BlockPos campPos = HomesteadScoutAndExpander.localToWorld(center, out, hw, core.dyMin, core.vMin - 1);
            if (level.getBlockState(campPos).getBlock() instanceof CampfireBlock) {
                if (!site.hasStationAt(campPos)) {
                    site.registerStation(campPos, null, HomesteadLayout.StationCapability.CAMPFIRE, level.getBlockState(campPos).getBlock());
                    hm.saveAsync();
                }
            } else {
                int cfSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.is(Items.CAMPFIRE));
                if (cfSlot >= 0 && level.getBlockState(campPos.below()).isFaceSturdy(level, campPos.below(), Direction.UP)
                    && HomesteadPlacementUtil.isClearOrReplaceable(level, campPos)
                    && HomesteadPlacementUtil.isClearOrReplaceable(level, campPos.above())) {
                    if (HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, campPos, cfSlot, "FUNCTIONAL", moveExec, fallMit, arbiter)) {
                        if (level.getBlockState(campPos).getBlock() instanceof CampfireBlock) {
                            site.registerStation(campPos, null, HomesteadLayout.StationCapability.CAMPFIRE, Blocks.CAMPFIRE);
                            hm.saveAsync();
                        }
                        return true;
                    }
                }
            }

            if (shellOptional && HomesteadPlacementUtil.countShellBlocks(bot.getInventory()) < 6) {
                return false;
            }
        }

        // 3. Exterior Wall Closure
        for (int dy = bounds.dyMin() + 1; dy < bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    if (HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v) != HomesteadLayout.CellRole.WALL) continue;
                    BlockPos wp = HomesteadScoutAndExpander.localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(wp);
                    if (HomesteadManager.isDecorativeWindowCell(site, u, dy, v)) {
                        if (cur.isAir() || cur.canBeReplaced()) {
                            int winSlot = HomesteadPlacementUtil.findWindowBlockSlot(bot.getInventory());
                            if (winSlot >= 0 && HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, wp, winSlot, "WINDOW", moveExec, fallMit, arbiter)) {
                                return true;
                            }
                        }
                        continue;
                    }
                    if (cur.isAir() || cur.canBeReplaced()) {
                        int sSlot = HomesteadPlacementUtil.findShellBlockSlot(bot.getInventory());
                        if (sSlot < 0) return false;
                        if (HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, wp, sSlot, "WALL", moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    }
                }
            }
        }

        // 4. Front Wooden Door
        BlockPos doorLower = HomesteadScoutAndExpander.localToWorld(center, out, doorU, core.dyMin, core.vMin);
        if (level.getBlockState(doorLower).getBlock() instanceof DoorBlock) {
            site.doorPos = new HomesteadManager.PosDto(doorLower);
        } else {
            int dSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(),
                s -> s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof DoorBlock && !s.is(Items.IRON_DOOR));
            if (dSlot >= 0 && HomesteadPlacementUtil.placeDoorAt(hm, bot, site, doorLower, out, dSlot, moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // 5. Elevated Wall-Mounted Lighting
        for (HomesteadLayout.RoomVolume r : site.rooms) {
            BlockPos roomMid = HomesteadScoutAndExpander.localToWorld(center, out, (r.uMin + r.uMax) / 2, r.dyMin, (r.vMin + r.vMax) / 2);
            if (level.getBrightness(LightLayer.BLOCK, roomMid) >= 9) continue;
            int trSlot = HomesteadPlacementUtil.findItemInInventory(bot.getInventory(), s -> s.is(Items.TORCH) || s.is(Items.LANTERN));
            if (trSlot < 0) break;
            BlockPos wallLightPos = findElevatedWallLightSlot(level, site, r);
            if (wallLightPos != null && HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, wallLightPos, trSlot, "TORCH", moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // 6. Roof Closure
        for (int dy = bounds.dyMin(); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    if (HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v) != HomesteadLayout.CellRole.ROOF) continue;
                    BlockPos rp = HomesteadScoutAndExpander.localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(rp);
                    if (cur.isAir() || cur.canBeReplaced()) {
                        int sSlot = HomesteadPlacementUtil.findShellBlockSlot(bot.getInventory());
                        if (sSlot < 0) return false;
                        if (HomesteadPlacementUtil.placeSiteBlock(hm, bot, site, rp, sSlot, "ROOF", moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    }
                }
            }
        }

        // 7. Zero-Exposure Partition Clearing
        if (!site.pendingPartitionClear.isEmpty() && hm.countMissingEnclosureBlocks(level) == 0) {
            site.pendingPartitionClear.removeIf(d -> d == null || level.getBlockState(d.toPos()).isAir());
            if (!site.pendingPartitionClear.isEmpty()) {
                site.pendingPartitionClear.sort(Comparator.comparingInt((HomesteadManager.PosDto d) -> d.y).reversed());
                final BlockPos partPos = site.pendingPartitionClear.get(0).toPos().immutable();
                if (!MovementExecutor.canMineFromEye(level, bot, partPos, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(partPos, null),
                        false, false, false, 0.88, true, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    moveExec.tickProgressiveMineBlock(
                        bot, level, gaze, partPos, arbiter, "homestead_clear_old_partition", false, true, -1, () -> {
                            HomesteadPlacementUtil.pickupNearbyDropsImmediate(level, bot, partPos);
                            HomesteadManager.removePlacedRecord(site, partPos);
                            site.pendingPartitionClear.removeIf(d -> d != null && d.toPos().equals(partPos));
                            hm.saveAsync();
                        }
                    );
                    hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(partPos, level.getGameTime()));
                }
                return true;
            }
            hm.saveAsync();
        }

        // 7b. Interior Wing Floor-Corridor Reconnection
        if (site.pendingPartitionClear.isEmpty() && hm.countMissingEnclosureBlocks(level) == 0) {
            BlockPos blocker = findOwnedCorridorBlockerToRelocate(level, site);
            if (blocker != null) {
                final BlockPos blockerPos = blocker.immutable();
                if (!MovementExecutor.canMineFromEye(level, bot, blockerPos, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(blockerPos, null),
                        false, false, false, 0.88, true, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    moveExec.tickProgressiveMineBlock(
                        bot, level, gaze, blockerPos, arbiter, "homestead_open_corridor", false, true, -1, () -> {
                            HomesteadPlacementUtil.pickupNearbyDropsImmediate(level, bot, blockerPos);
                            HomesteadManager.removePlacedRecord(site, blockerPos);
                            site.stations.removeIf(sr -> sr == null || sr.occupies(blockerPos));
                            if (site.craftingTablePos != null && site.craftingTablePos.toPos().equals(blockerPos)) {
                                site.craftingTablePos = null;
                            }
                            if (site.furnacePos != null && site.furnacePos.toPos().equals(blockerPos)) {
                                site.furnacePos = null;
                            }
                            hm.removeFurnaceBeliefKey(HomesteadLayout.posKey(blockerPos));
                            hm.saveAsync();
                            AgentTelemetryProbe.record("HOMESTEAD", "CORRIDOR_RELOCATE_STATION", 0L,
                                "freed=" + blockerPos.toShortString());
                        }
                    );
                    hm.setBuildStepProgress(moveExec.hasRecentMiningAdvance(blockerPos, level.getGameTime()));
                }
                return true;
            }
        }

        return false;
    }

    @Nullable
    static BlockPos findOwnedCorridorBlockerToRelocate(ServerLevel level, HomesteadManager.SiteSnapshot site) {
        HomesteadLayout.RoomVolume env = site.envelope();
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        Set<BlockPos> floorWalk = HomesteadTopology.computeFloorWalkableGraph(level, env, center, out, null, null);
        if (floorWalk.isEmpty()) return null;

        boolean hasDisconnectedFloor = false;
        for (int u = env.uMin + 1; u <= env.uMax - 1 && !hasDisconnectedFloor; u++) {
            for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                BlockPos fp = HomesteadScoutAndExpander.localToWorld(center, out, u, env.dyMin, v);
                if (!floorWalk.contains(fp) && HomesteadTopology.isVirtuallyStandable(level, fp, null, null)) {
                    hasDisconnectedFloor = true;
                    break;
                }
            }
        }
        if (!hasDisconnectedFloor) return null;

        int floorY = center.getY() + env.dyMin;
        BlockPos best = null;
        int bestPriority = Integer.MAX_VALUE;
        int bestGain = 0;

        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr == null || sr.pos == null) continue;
            BlockPos p = sr.pos.toPos();
            if (p.getY() != floorY) continue;
            if (!level.hasChunkAt(p)) continue;
            BlockState st = level.getBlockState(p);
            int prio;
            if (st.getBlock() instanceof CraftingTableBlock) {
                prio = 1;
            } else if (st.getBlock() instanceof AbstractFurnaceBlock) {
                if (level.getBlockEntity(p) instanceof Container c) {
                    boolean empty = true;
                    for (int s = 0; s < c.getContainerSize(); s++) {
                        if (!c.getItem(s).isEmpty()) { empty = false; break; }
                    }
                    if (!empty) continue;
                }
                prio = 2;
            } else {
                continue;
            }
            Set<BlockPos> afterWalk = HomesteadTopology.computeFloorWalkableGraph(level, env, center, out, null, Set.of(p));
            int gain = afterWalk.size() - floorWalk.size();
            if (gain >= 2 && (prio < bestPriority || (prio == bestPriority && gain > bestGain))) {
                bestPriority = prio;
                bestGain = gain;
                best = p.immutable();
            }
        }
        return best;
    }

    private static boolean hasLiveStation(ServerLevel level, HomesteadManager.SiteSnapshot site, HomesteadLayout.StationCapability cap) {
        site.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr == null || sr.pos == null || sr.capabilityEnum() != cap) continue;
            Block b = level.getBlockState(sr.pos.toPos()).getBlock();
            if (HomesteadLayout.classifyBlock(b) == cap) return true;
        }
        return false;
    }

    private static int findCarriedUnplacedUtilitySlot(Inventory inv, HomesteadManager.SiteSnapshot site) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
            HomesteadLayout.StationCapability cap = HomesteadLayout.classifyBlock(bi.getBlock());
            if (cap != HomesteadLayout.StationCapability.UTILITY && cap != HomesteadLayout.StationCapability.SMELTING) continue;
            String blockId = BuiltInRegistries.BLOCK.getKey(bi.getBlock()).getPath();
            boolean alreadyHave = false;
            for (HomesteadLayout.StationRecord sr : site.stations) {
                if (sr != null && blockId.equals(sr.blockId)) { alreadyHave = true; break; }
            }
            if (!alreadyHave) return i;
        }
        return -1;
    }

    @Nullable
    private static BlockPos findElevatedWallLightSlot(ServerLevel level, HomesteadManager.SiteSnapshot site, HomesteadLayout.RoomVolume r) {
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        int[] prefDys = {r.dyMin + 1, r.dyMin + 2};
        for (int dy : prefDys) {
            if (dy >= r.dyMax) continue;
            for (int u = r.uMin + 1; u <= r.uMax - 1; u++) {
                for (int v = r.vMin + 1; v <= r.vMax - 1; v++) {
                    if (!HomesteadLayout.isWallHuggingInterior(r, u, v)) continue;
                    Direction wallDir = HomesteadLayout.findWallTorchSupportDir(site.rooms, out, u, dy, v);
                    if (wallDir == null) continue;
                    BlockPos p = HomesteadScoutAndExpander.localToWorld(center, out, u, dy, v);
                    if (!HomesteadPlacementUtil.isClearOrReplaceable(level, p)) continue;
                    if (!level.getBlockState(p.relative(wallDir)).isFaceSturdy(level, p.relative(wallDir), wallDir.getOpposite())) {
                        continue;
                    }
                    return p.immutable();
                }
            }
        }
        return null;
    }
}
