package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Field & Home Workstation Placement, Crafting-Table Acquisition, and Paced Furnace Smelting Executor.
 * Extracted from {@link AutonomyEngine} to isolate workstation logistics & thermodynamic smelting loops.
 */
final class WorkstationCraftSmeltExecutor {

    @Nullable private BlockPos activeSmeltFurnacePos = null;
    private int pendingSmeltFuelDeficitTicks = 0;
    private int craftingTableNoSiteTicks = 0;
    private int furnaceNoSiteTicks = 0;

    void reset() {
        activeSmeltFurnacePos = null;
        pendingSmeltFuelDeficitTicks = 0;
        craftingTableNoSiteTicks = 0;
        furnaceNoSiteTicks = 0;
    }

    @Nullable
    BlockPos getActiveSmeltFurnacePos() {
        return activeSmeltFurnacePos;
    }

    int incrementAndGetCraftingTableNoSiteTicks() {
        return ++craftingTableNoSiteTicks;
    }

    void resetCraftingTableNoSiteTicks() {
        craftingTableNoSiteTicks = 0;
    }

    NavigationGoal buildWorkstationApproachGoal(
        ServerLevel level, AgentPlayer bot, HomesteadManager hm, BlockPos stationPos, boolean preferHomeAnchor
    ) {
        if (preferHomeAnchor && hm.getHomesteadAnchor() != null && bot.blockPosition().distSqr(stationPos) > 49.0) {
            return NavigationGoal.StandPoint.near(hm.getHomesteadAnchor(), 2.2);
        }
        BlockPos stand = hm.findAccessibleStandPosFor(level, stationPos, bot.blockPosition());
        if (stand != null) {
            return NavigationGoal.InteractTarget.of(stationPos, stand);
        }
        return NavigationGoal.InteractTarget.of(stationPos, null);
    }

    AutonomyEngine.WorkstationAcquireResult acquireCraftingTable(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm, @Nullable String activeProjectScopeId,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        BlockPos owned = hm.getOwnedCraftingTablePos();
        if (owned != null && TechTreePlanner.shouldPreferHomeWorkstation(bot, hm, false)
            && (!level.hasChunkAt(owned) || level.getBlockState(owned).getBlock() instanceof CraftingTableBlock)) {
            return new AutonomyEngine.WorkstationAcquireResult(AutonomyEngine.WorkstationAcquireState.READY, owned, "owned_home_table");
        }
        BlockPos nearby = hm.getBeliefStore().findUsableWorkstation(
            level, bot, WorldBeliefStore.WorkstationKind.CRAFTING_TABLE, 14, null
        );
        if (nearby != null) {
            return new AutonomyEngine.WorkstationAcquireResult(AutonomyEngine.WorkstationAcquireState.READY, nearby, "nearby_accessible_table");
        }

        int slot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.CRAFTING_TABLE));
        if (slot < 0) {
            return new AutonomyEngine.WorkstationAcquireResult(AutonomyEngine.WorkstationAcquireState.NO_VALID_SITE, null, "no_table_in_inventory");
        }

        BlockPos placeSpot = findAdjacentWorkstationSpot(level, bot);
        if (placeSpot == null) {
            return new AutonomyEngine.WorkstationAcquireResult(AutonomyEngine.WorkstationAcquireState.NO_VALID_SITE, null, "no_placeable_spot");
        }
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(placeSpot)) > MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH) {
            return new AutonomyEngine.WorkstationAcquireResult(AutonomyEngine.WorkstationAcquireState.NEED_APPROACH, placeSpot, "approach_place_spot");
        }
        BlockPos support = placeSpot.below();
        Vec3 hitVec = Vec3.atCenterOf(support).add(0.0, 0.5, 0.0);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 58, 1, "place_table_look",
            () -> gaze.trackPoint(bot, hitVec, 1.0f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 58, 1, "place_table", true, () -> {
            if (!GazeController.isLookAligned(bot, hitVec, 32.0f)) return;
            int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), slot);
            bot.getInventory().selected = hot;
            ItemStack st = bot.getInventory().getItem(hot);
            if (!st.is(Items.CRAFTING_TABLE)) return;
            if (HomesteadManager.tryVanillaPlaceViaUseItemOn(bot, level, placeSpot, st, false)
                && level.getBlockState(placeSpot).getBlock() instanceof CraftingTableBlock) {
                bot.swing(InteractionHand.MAIN_HAND, true);
                bot.getController().getWorldView().onObservedBlockMutated(level, placeSpot);
                if (!hm.isOwnedBlockPos(placeSpot)) {
                    EphemeralBlockTracker.recordPlacedBlock(
                        level, placeSpot, level.getBlockState(placeSpot),
                        "temp_crafting_table", activeProjectScopeId, EphemeralBlockTracker.ReclaimClass.WORKSTATION
                    );
                }
                host.markProgress();
                host.setStepActionCooldown(6);
            }
        });
        return new AutonomyEngine.WorkstationAcquireResult(AutonomyEngine.WorkstationAcquireState.PLACING, placeSpot, "placing_table");
    }

    @Nullable
    static BlockPos findNearestDryFlatTile(ServerLevel level, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestSq = Double.POSITIVE_INFINITY;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (Pathfinder.isWater(level, p) || Pathfinder.isHazard(level, p)) continue;
                    if (level.getBlockState(p).getCollisionShape(level, p).isEmpty()
                        && level.getBlockState(p.below()).isFaceSturdy(level, p.below(), Direction.UP)) {
                        double sq = p.distSqr(origin);
                        if (sq > 1.0 && sq < bestSq) {
                            bestSq = sq;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    @Nullable
    static BlockPos findAdjacentWorkstationSpot(ServerLevel level, AgentPlayer bot) {
        BlockPos origin = bot.blockPosition();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos p = origin.relative(d);
            if (isValidWorkstationSpot(level, bot, p)) return p;
        }
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        for (int dy : new int[]{0, 1, -1}) {
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (dx == 0 && dz == 0 && dy == 0) continue;
                    int dSq = dx * dx + dz * dz;
                    if (dSq > 9) continue;
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (!isValidWorkstationSpot(level, bot, p)) continue;
                    double score = dSq + Math.abs(dy) * 1.5;
                    if (score < bestDistSq) {
                        bestDistSq = score;
                        best = p.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static boolean isValidWorkstationSpot(ServerLevel level, AgentPlayer bot, BlockPos p) {
        return level.getBlockState(p).canBeReplaced()
            && !Pathfinder.isWater(level, p)
            && !Pathfinder.isHazard(level, p)
            && level.isUnobstructed(Blocks.FURNACE.defaultBlockState(), p, CollisionContext.empty())
            && level.getBlockState(p.below()).isFaceSturdy(level, p.below(), Direction.UP)
            && !Pathfinder.isHazard(level, p.below())
            && CompatBridge.canEditClaim(bot, p);
    }

    void tickFurnaceSmelting(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm, @Nullable String activeProjectScopeId,
        @Nullable TechTreePlanner.SmeltRule rule, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (rule == null) {
            host.abortCurrentProject(bot, "null_smelt_rule", false);
            return;
        }

        if (pendingSmeltFuelDeficitTicks > 0) {
            int carriedBurn = TechTreePlanner.estimateEffectiveCarriedFuelBurnTicks(
                bot.getInventory(), st -> TechTreePlanner.burnDurationTicks(level, st)
            );
            if (carriedBurn >= pendingSmeltFuelDeficitTicks) {
                pendingSmeltFuelDeficitTicks = 0;
            } else {
                host.tickSustainableWoodHarvestExternal(level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter);
                return;
            }
        }

        BlockPos fPos = activeSmeltFurnacePos;
        if (fPos != null && level.hasChunkAt(fPos) && !(level.getBlockState(fPos).getBlock() instanceof AbstractFurnaceBlock)) {
            hm.getBeliefStore().forgetFieldFurnace(fPos);
            fPos = null;
        }
        if (fPos == null) {
            WorldBeliefStore.PendingSmeltChoice pending = hm.getBeliefStore()
                .inspectBestPendingSmelt(level, bot, rule.outputItem(), rule.acceptedInputs(), true);
            if (pending != null && pending.furnacePos() != null
                && (!pending.isHomeFurnace()
                    || TechTreePlanner.shouldPreferHomeWorkstation(bot, hm, true)
                    || TechTreePlanner.countMatchingIngredient(bot.getInventory(), rule.inputIngredient()) <= 0)) {
                fPos = pending.furnacePos();
            }
        }
        if (fPos == null) {
            BlockPos owned = hm.getOwnedFurnacePos();
            if (owned != null && TechTreePlanner.shouldPreferHomeWorkstation(bot, hm, true)
                && (!level.hasChunkAt(owned) || level.getBlockState(owned).getBlock() instanceof AbstractFurnaceBlock)) {
                fPos = owned;
            } else {
                fPos = hm.getBeliefStore().findUsableWorkstation(
                    level, bot, WorldBeliefStore.WorkstationKind.FURNACE_ANY, 20, activeSmeltFurnacePos
                );
            }
        }
        if (fPos == null) {
            int slot = HomesteadManager.findItemInInventory(bot.getInventory(),
                s -> s.is(Items.FURNACE) || s.is(Items.BLAST_FURNACE));
            if (slot < 0) {
                furnaceNoSiteTicks = 0;
                host.abortCurrentProject(bot, "no_furnace_in_inventory", true);
                return;
            }
            BlockPos spot = findAdjacentWorkstationSpot(level, bot);
            if (spot == null) {
                if (++furnaceNoSiteTicks > 40) {
                    furnaceNoSiteTicks = 0;
                    host.abortCurrentProject(bot, "cannot_place_furnace", true);
                    return;
                }
                BlockPos dryStep = findNearestDryFlatTile(level, bot.blockPosition(), 6);
                if (dryStep != null) {
                    host.navigateTowardGoalWithProgress(
                        bot, moveExec, NavigationGoal.StandPoint.near(dryStep, 1.2),
                        false, true, false, 0.85, true, fallMit, arbiter
                    );
                }
                return;
            }
            furnaceNoSiteTicks = 0;
            double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
            if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(spot)) > reachSq) {
                host.navigateTowardGoalWithProgress(
                    bot, moveExec, NavigationGoal.StandPoint.near(spot, 1.5),
                    false, true, true, 0.88, true, fallMit, arbiter
                );
                return;
            }
            BlockPos support = spot.below();
            Vec3 hitVec = Vec3.atCenterOf(support).add(0.0, 0.5, 0.0);
            GazeController gaze = bot.getController().getGaze();
            arbiter.submit(ChannelArbiter.Channel.LOOK, 58, 1, "place_furnace_look",
                () -> gaze.trackPoint(bot, hitVec, 1.0f, false));
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 58, 1, "place_furnace", true, () -> {
                if (!GazeController.isLookAligned(bot, hitVec, 32.0f)) return;
                int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), slot);
                bot.getInventory().selected = hot;
                ItemStack st = bot.getInventory().getItem(hot);
                if (HomesteadManager.tryVanillaPlaceViaUseItemOn(bot, level, spot, st, false)
                    && level.getBlockState(spot).getBlock() instanceof AbstractFurnaceBlock) {
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    bot.getController().getWorldView().onObservedBlockMutated(level, spot);
                    activeSmeltFurnacePos = spot.immutable();
                    if (!hm.isOwnedBlockPos(spot)) {
                        EphemeralBlockTracker.recordPlacedBlock(
                            level, spot, level.getBlockState(spot),
                            "temp_furnace", activeProjectScopeId, EphemeralBlockTracker.ReclaimClass.WORKSTATION
                        );
                    }
                    host.markProgress();
                    host.setStepActionCooldown(6);
                }
            });
            return;
        }
        furnaceNoSiteTicks = 0;
        activeSmeltFurnacePos = fPos;
        final BlockPos furnacePos = fPos;
        final boolean[] furnaceActiveSmelting = {false};
        final int[] fuelShortageDeficit = {0};

        WorkstationSession ws = bot.getController().getWorkstationSession();
        double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
        WorkstationSession.Status wsStatus = (level.hasChunkAt(furnacePos)
            && bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(furnacePos)) <= reachSq)
            ? ws.tickPacedMenuInteraction(
                level, bot, furnacePos, bot.getController().getGaze(), arbiter, "smelt_furnace", 8,
                () -> {
                    BlockEntity be = level.getBlockEntity(furnacePos);
                    if (!(be instanceof AbstractFurnaceBlockEntity fbe)) {
                        activeSmeltFurnacePos = null;
                        return false;
                    }
                    boolean isOwned = furnacePos.equals(hm.getOwnedFurnacePos()) || EphemeralBlockTracker.isSelfPlaced(level, furnacePos);
                    if (!isOwned && (!fbe.getItem(0).isEmpty() || !fbe.getItem(2).isEmpty())) {
                        hm.getBeliefStore().markFurnaceOccupiedByOther(furnacePos);
                        activeSmeltFurnacePos = null;
                        return false;
                    }

                    Inventory inv = bot.getInventory();
                    ItemStack out = fbe.getItem(2);
                    if (!out.isEmpty()) {
                        ItemStack copy = out.copy();
                        if (inv.add(copy)) {
                            fbe.setItem(2, ItemStack.EMPTY);
                            fbe.setChanged();
                            hm.getBeliefStore().syncOpenedFurnaceBelief(level, furnacePos, fbe);
                            host.markProgress();
                            AgentTelemetryProbe.record("AUTONOMY", "SMELT_COLLECT", 500L,
                                "out=" + BuiltInRegistries.ITEM.getKey(out.getItem()).getPath() + "x" + out.getCount());
                            return true;
                        }
                    }

                    Set<Integer> essentialSlots = HomesteadManager.computeEssentialCarrySlots(bot);
                    for (int i = 0; i < 36; i++) {
                        ItemStack curIn = fbe.getItem(0);
                        ItemStack st = inv.getItem(i);
                        if (!st.isEmpty() && rule.inputIngredient().test(st)
                            && TechTreePlanner.isSafeConsumableIngredient(st, i, essentialSlots)) {
                            int maxIn = st.getMaxStackSize();
                            if (curIn.isEmpty() || (ItemStack.isSameItemSameComponents(curIn, st) && curIn.getCount() < maxIn)) {
                                int move = Math.min(st.getCount(), maxIn - curIn.getCount());
                                if (move > 0) {
                                    if (curIn.isEmpty()) fbe.setItem(0, st.copyWithCount(move));
                                    else curIn.grow(move);
                                    st.shrink(move);
                                    fbe.setChanged();
                                    hm.getBeliefStore().syncOpenedFurnaceBelief(level, furnacePos, fbe);
                                    host.markProgress();
                                    return true;
                                }
                            }
                        }
                    }

                    boolean lit = level.getBlockState(furnacePos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
                    ItemStack curInput = fbe.getItem(0);
                    if (!curInput.isEmpty()) {
                        ItemStack slot1Cur = fbe.getItem(1);
                        int estLitRemaining = 0;
                        if (bot.containerMenu instanceof AbstractFurnaceMenu fm && fm.isLit()) {
                            int refBurn = !slot1Cur.isEmpty()
                                ? Math.max(100, TechTreePlanner.burnDurationTicks(level, slot1Cur))
                                : 300;
                            estLitRemaining = Math.max(1, Math.round(fm.getLitProgress() * refBurn));
                        } else if (lit) {
                            estLitRemaining = 100;
                        }

                        ItemStack[] slot1Ref = {fbe.getItem(1)};
                        TechTreePlanner.FurnaceFuelAssessment assessment = TechTreePlanner.prepareAndLoadFurnaceFuel(
                            level, bot, curInput.getCount(), slot1Ref, estLitRemaining
                        );
                        if (assessment.totalInsertedCount() > 0) {
                            fbe.setItem(1, slot1Ref[0]);
                            fbe.setChanged();
                            hm.getBeliefStore().syncOpenedFurnaceBelief(level, furnacePos, fbe);
                            host.markProgress();
                        }
                        if (assessment.genuineFuelShortage()) {
                            fuelShortageDeficit[0] = assessment.remainingDeficitTicks();
                        }
                    }
                    return false;
                },
                () -> {
                    BlockEntity be = level.getBlockEntity(furnacePos);
                    if (be instanceof AbstractFurnaceBlockEntity fbe) {
                        boolean lit = level.getBlockState(furnacePos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
                        hm.getBeliefStore().syncOpenedFurnaceBelief(level, furnacePos, fbe);
                        furnaceActiveSmelting[0] = !fbe.getItem(0).isEmpty() && (lit || !fbe.getItem(1).isEmpty());
                    }
                }
            )
            : WorkstationSession.Status.NEED_APPROACH;

        if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
            NavigationGoal goal = buildWorkstationApproachGoal(level, bot, hm, furnacePos,
                furnacePos.equals(hm.getOwnedFurnacePos()));
            host.navigateTowardGoalWithProgress(bot, moveExec, goal, false, true, true, 0.88, true, fallMit, arbiter);
            return;
        }
        if (wsStatus == WorkstationSession.Status.IN_PROGRESS) return;
        if (wsStatus == WorkstationSession.Status.COMPLETED && fuelShortageDeficit[0] > 0) {
            pendingSmeltFuelDeficitTicks = fuelShortageDeficit[0];
            AgentTelemetryProbe.record("AUTONOMY", "SMELT_FUEL_SHORTAGE_WOOD", 2_000L,
                "deficitTicks=" + pendingSmeltFuelDeficitTicks);
            host.tickSustainableWoodHarvestExternal(level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter);
            return;
        }
        if (furnaceActiveSmelting[0]) {
            host.markProgress();
            host.setStepActionCooldown(25);
        } else if (wsStatus == WorkstationSession.Status.COMPLETED) {
            host.setStepActionCooldown(20);
        }
    }
}
