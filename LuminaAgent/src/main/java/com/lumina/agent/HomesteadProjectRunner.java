package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

/**
 * Homestead Establishment, Facility Self-Healing Upgrade & L3 Multi-Container Deposit Project Runner.
 * Extracted from {@link AutonomyEngine} to isolate homestead macro-projects from mining/crafting loops.
 */
final class HomesteadProjectRunner {

    private final Set<BlockPos> depositFullContainersTried = new HashSet<>();
    @Nullable private BlockPos homesteadReturnTarget = null;
    private double homesteadReturnBestDist = Double.MAX_VALUE;
    private int homesteadReturnNoProgressTicks = 0;

    void reset() {
        depositFullContainersTried.clear();
        homesteadReturnTarget = null;
        homesteadReturnBestDist = Double.MAX_VALUE;
        homesteadReturnNoProgressTicks = 0;
    }

    void tickEstablishHomestead(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (hm.hasHomestead()) {
            tickUpgradeHomestead(host, level, bot, hm, moveExec, fallMit, arbiter);
            return;
        }
        Inventory inv = bot.getInventory();
        if (HomesteadManager.findItemInInventory(inv, s -> s.is(Items.CHEST) || s.is(Items.BARREL)) < 0) {
            TechTreePlanner.PlanStep cStep = TechTreePlanner.planForItem(level, bot, Items.CHEST, 1, false);
            if (cStep.kind() != TechTreePlanner.StepKind.ALREADY_HAVE) {
                host.executePlanStep(level, bot, cStep, moveExec, fallMit, bot.getController().getGaze(), arbiter);
                return;
            }
        }
        if (HomesteadManager.countShellBlocks(inv) < 24) {
            host.tickSustainableWoodHarvestExternal(level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter);
            TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
            return;
        }

        BlockPos returnRingTarget = HomesteadManager.computeSuburbanReturnWaypoint(bot);
        if (returnRingTarget != null) {
            if (homesteadReturnTarget == null || homesteadReturnTarget.distSqr(returnRingTarget) > 400.0) {
                homesteadReturnTarget = returnRingTarget;
                homesteadReturnBestDist = bot.position().distanceTo(Vec3.atBottomCenterOf(returnRingTarget));
                homesteadReturnNoProgressTicks = 0;
            }
            double distToRing = bot.position().distanceTo(Vec3.atBottomCenterOf(homesteadReturnTarget));
            if (distToRing > 10.0) {
                moveExec.tickNavigate(bot, homesteadReturnTarget, 4.0, true, true, true, 0.90, true, fallMit, arbiter);
                if (distToRing + 0.6 < homesteadReturnBestDist) {
                    homesteadReturnBestDist = distToRing;
                    homesteadReturnNoProgressTicks = 0;
                    host.markProgress();
                } else if (++homesteadReturnNoProgressTicks > 120) {
                    homesteadReturnTarget = null;
                    homesteadReturnNoProgressTicks = 0;
                }
                return;
            }
            homesteadReturnTarget = null;
        }

        HomesteadManager.SiteSnapshot site = HomesteadManager.scoutHomesteadSite(bot, null, null);
        if (site == null) {
            if (host.tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
                return;
            }
            host.abortCurrentProject(bot, "no_flat_unclaimed_homestead_site", true);
            return;
        }
        hm.commitActiveSite(site);
        host.markProgress();
        AgentTelemetryProbe.record("HOMESTEAD", "ESTABLISH_SITE", 0L, "anchor=" + site.anchorPos().toShortString());
    }

    void tickUpgradeHomestead(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!hm.hasHomestead()) {
            host.abortCurrentProject(bot, "no_homestead", false);
            return;
        }
        Inventory inv = bot.getInventory();
        int missingEnclosure = hm.countMissingEnclosureBlocks(level);
        boolean needDoor = hm.getOwnedDoorPos() == null
            && HomesteadManager.findItemInInventory(inv,
                s -> s.getItem() instanceof BlockItem bi
                    && bi.getBlock() instanceof DoorBlock && !s.is(Items.IRON_DOOR)) < 0;

        int carriedShell = HomesteadManager.countShellBlocks(inv);
        if (missingEnclosure > 0 && carriedShell < Math.min(16, missingEnclosure)) {
            BlockPos chestPos = hm.getOwnedChestPos();
            int chestShellStock = hm.getBelievedItemCount(Items.COBBLESTONE)
                + hm.getBelievedItemCount(Items.OAK_PLANKS)
                + hm.getBelievedItemCount(Items.BIRCH_PLANKS)
                + hm.getBelievedItemCount(Items.SPRUCE_PLANKS)
                + hm.getBelievedItemCount(Items.COBBLED_DEEPSLATE);
            if (chestPos != null && chestShellStock >= 8) {
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status wsStatus = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(chestPos)) <= reachSq
                    ? ws.tickMenuInteraction(
                        level, bot, chestPos, bot.getController().getGaze(), arbiter, "upgrade_withdraw",
                        WorkstationSession.computeDwellTicks(2),
                        () -> {
                            Container c = hm.openAndAuditOwnedChest(bot);
                            if (c == null) return false;
                            int want = Math.min(48, missingEnclosure + 8);
                            hm.withdrawItemFromOpenedChest(bot, c, Items.COBBLESTONE, want);
                            hm.withdrawItemFromOpenedChest(bot, c, Items.OAK_PLANKS, want);
                            hm.withdrawItemFromOpenedChest(bot, c, Items.BIRCH_PLANKS, want);
                            hm.withdrawItemFromOpenedChest(bot, c, Items.SPRUCE_PLANKS, want);
                            hm.withdrawItemFromOpenedChest(bot, c, Items.COBBLED_DEEPSLATE, want);
                            return true;
                        }
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
                    NavigationGoal goal = host.buildWorkstationApproachGoal(level, bot, hm, chestPos, true);
                    host.navigateTowardGoalWithProgress(bot, moveExec, goal, true, true, true, 0.90, true, fallMit, arbiter);
                    return;
                }
                if (wsStatus == WorkstationSession.Status.IN_PROGRESS) {
                    host.markProgress();
                    return;
                }
                if (wsStatus == WorkstationSession.Status.COMPLETED) {
                    host.markProgress();
                    host.setStepActionCooldown(8);
                    return;
                }
            }
            host.tickSustainableWoodHarvestExternal(level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter);
            TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
            return;
        }

        if (hm.needsStorageExpansion()
            && HomesteadManager.findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST)) < 0) {
            if (tryAcquireMissingHomesteadStation(host, level, bot, hm, Items.BARREL, Items.CHEST, true, moveExec, fallMit, arbiter)) {
                return;
            }
        }

        boolean missingCrafting = !hm.hasStation(HomesteadLayout.StationCapability.CRAFTING);
        if (missingCrafting && HomesteadManager.findItemInInventory(inv, s -> s.is(Items.CRAFTING_TABLE)) < 0) {
            if (tryAcquireMissingHomesteadStation(host, level, bot, hm, Items.CRAFTING_TABLE, null, true, moveExec, fallMit, arbiter)) {
                return;
            }
        }

        boolean missingSmelting = !hm.hasStation(HomesteadLayout.StationCapability.SMELTING);
        if (missingSmelting && HomesteadManager.findItemInInventory(inv,
            s -> s.is(Items.FURNACE) || s.is(Items.BLAST_FURNACE) || s.is(Items.SMOKER)) < 0) {
            if (tryAcquireMissingHomesteadStation(host, level, bot, hm, Items.FURNACE, null, true, moveExec, fallMit, arbiter)) {
                return;
            }
        }

        if (needDoor) {
            if (tryAcquireMissingHomesteadStation(host, level, bot, hm, Items.OAK_DOOR, null, false, moveExec, fallMit, arbiter)) {
                return;
            }
        }

        HomesteadManager.SiteSnapshot active = hm.getActiveSiteInternal();
        if (active != null && hm.tickBuildSiteStep(bot, active, moveExec, fallMit, arbiter, false)) {
            if (hm.consumeBuildStepProgress() || bot.getDeltaMovement().horizontalDistanceSqr() > 0.002
                || moveExec.isExecutingMacroDetour()) {
                host.markProgress();
            }
            return;
        }
        if (hm.countMissingEnclosureBlocks(level) > 0) {
            return;
        }
        boolean stillMissingCore = hm.needsStorageExpansion()
            || !hm.hasStation(HomesteadLayout.StationCapability.CRAFTING)
            || !hm.hasStation(HomesteadLayout.StationCapability.SMELTING)
            || (active != null && !active.pendingPartitionClear.isEmpty());
        if (stillMissingCore) {
            host.abortCurrentProject(bot, "homestead_upgrade_blocked", true);
            return;
        }
        host.completeCurrentProject(bot, 0.45);
    }

    private boolean tryAcquireMissingHomesteadStation(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm,
        Item primaryItem, @Nullable Item fallbackItem, boolean allowL3Belief,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        TechTreePlanner.PlanStep step;
        if (allowL3Belief && hm.getBelievedItemCount(primaryItem) > 0) {
            step = new TechTreePlanner.PlanStep(
                TechTreePlanner.StepKind.WITHDRAW_L3_CHEST, null, null, primaryItem, 1, null, 1.2
            );
        } else if (allowL3Belief && fallbackItem != null && hm.getBelievedItemCount(fallbackItem) > 0) {
            step = new TechTreePlanner.PlanStep(
                TechTreePlanner.StepKind.WITHDRAW_L3_CHEST, null, null, fallbackItem, 1, null, 1.2
            );
        } else {
            step = TechTreePlanner.planForItem(level, bot, primaryItem, 1, allowL3Belief);
            if (step.kind() == TechTreePlanner.StepKind.UNREACHABLE && fallbackItem != null) {
                step = TechTreePlanner.planForItem(level, bot, fallbackItem, 1, allowL3Belief);
            }
        }
        if (step.kind() != TechTreePlanner.StepKind.ALREADY_HAVE && step.kind() != TechTreePlanner.StepKind.UNREACHABLE) {
            host.executePlanStep(level, bot, step, moveExec, fallMit, bot.getController().getGaze(), arbiter);
            return true;
        }
        return false;
    }

    void tickStoreSurplusL3(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        BlockPos cp = hm.selectBestDepositStoragePos(depositFullContainersTried);
        if (cp == null) {
            depositFullContainersTried.clear();
            if (!hm.getOwnedStoragePositions().isEmpty()) {
                hm.markStorageOverflowDetected();
            }
            host.abortCurrentProject(bot, "all_storage_full_need_expansion", false);
            return;
        }
        final boolean[] moreToDeposit = {false};
        WorkstationSession ws = bot.getController().getWorkstationSession();
        double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
        WorkstationSession.Status wsStatus = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(cp)) <= reachSq
            ? ws.tickPacedMenuInteraction(
                level, bot, cp, bot.getController().getGaze(), arbiter, "l3_deposit", 27,
                () -> {
                    Container c = ws.getPacedOpsExecuted() == 0
                        ? hm.openAndAuditOwnedStorage(bot, cp)
                        : HomesteadManager.resolveAccessibleOwnedContainer(level, cp);
                    if (c == null) return false;
                    return hm.depositOneSurplusStackIntoOpenedStorage(bot, cp, c);
                },
                () -> {
                    Container c = HomesteadManager.resolveAccessibleOwnedContainer(level, cp);
                    if (c != null) hm.finishPacedStorageDepositSession(bot, cp, c);
                    moreToDeposit[0] = hm.hasValuableSurplusWorthStoring(bot);
                }
            )
            : WorkstationSession.Status.NEED_APPROACH;

        if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
            NavigationGoal goal = host.buildWorkstationApproachGoal(level, bot, hm, cp, true);
            host.navigateTowardGoalWithProgress(bot, moveExec, goal, true, true, true, 0.90, true, fallMit, arbiter);
            return;
        }
        if (wsStatus == WorkstationSession.Status.IN_PROGRESS) {
            host.markProgress();
            return;
        }
        if (wsStatus == WorkstationSession.Status.COMPLETED) {
            if (moreToDeposit[0]) {
                depositFullContainersTried.add(cp.immutable());
                host.markProgress();
                return;
            }
            depositFullContainersTried.clear();
            host.completeCurrentProject(bot, 0.40);
        } else {
            depositFullContainersTried.add(cp.immutable());
        }
    }
}
