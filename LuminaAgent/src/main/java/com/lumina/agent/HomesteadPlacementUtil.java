package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Map;

/**
 * Pure-Vanilla Block, Container, Station, Bed & Door Placement Primitives plus Inventory Material Helpers.
 * Extracted from {@link HomesteadManager} so placement physics stays cleanly separated from storage/site state.
 */
final class HomesteadPlacementUtil {

    private HomesteadPlacementUtil() {}

    static boolean isClearOrReplaceable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.isAir() || st.canBeReplaced();
    }

    static boolean ensureReachOrStepAside(
        AgentPlayer bot, BlockPos targetPos, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        AABB blockBox = new AABB(targetPos).inflate(0.05);
        if (bot.getBoundingBox().intersects(blockBox)) {
            Vec3 away = bot.position().subtract(Vec3.atBottomCenterOf(targetPos));
            double horiz = Math.hypot(away.x, away.z);
            for (int distStep = 2; distStep >= 1; distStep--) {
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    BlockPos side = targetPos.relative(d, distStep);
                    if (Pathfinder.isStandable(bot.serverLevel(), side, false)
                        && !new AABB(side).inflate(0.05).intersects(blockBox)) {
                        Vec3 goal = Vec3.atBottomCenterOf(side);
                        if (bot.position().distanceTo(goal) <= 1.6) {
                            arbiter.submit(ChannelArbiter.Channel.MOVE, 66, 1, "homestead_step_aside",
                                () -> MovementExecutor.projectWorldMoveToInputs(bot, goal.subtract(bot.position()), false, false));
                        } else {
                            moveExec.tickNavigate(bot, side, 0.22, false, false, false, 0.85, false, fallMit, arbiter);
                        }
                        return false;
                    }
                }
            }
            if (horiz > 0.01) {
                arbiter.submit(ChannelArbiter.Channel.MOVE, 66, 1, "homestead_step_aside",
                    () -> MovementExecutor.projectWorldMoveToInputs(bot, away, false, false));
            }
            return false;
        }
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(targetPos)) > 4.1) {
            moveExec.tickNavigate(bot, targetPos, 2.0, false, false, false, 0.88, true, fallMit, arbiter);
            return false;
        }
        return true;
    }

    /**
     * Pure vanilla block placement via {@code bot.gameMode.useItemOn}, checking floor support first
     * and sneak-clicking interactive anchors so chests/tables/doors are never accidentally opened.
     */
    static boolean tryVanillaPlaceViaUseItemOn(
        AgentPlayer bot, ServerLevel level, BlockPos targetPos, ItemStack stack, boolean forceSneak
    ) {
        if (!level.getBlockState(targetPos).canBeReplaced()) return false;
        Direction[] order = {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
        boolean prevShift = bot.isShiftKeyDown();
        try {
            for (Direction d : order) {
                BlockPos anchor = targetPos.relative(d);
                BlockState anchorState = level.getBlockState(anchor);
                if (anchorState.getCollisionShape(level, anchor).isEmpty()) continue;
                boolean interactiveAnchor = forceSneak
                    || anchorState.hasBlockEntity()
                    || anchorState.getBlock() instanceof CraftingTableBlock
                    || anchorState.getBlock() instanceof DoorBlock
                    || anchorState.getBlock() instanceof BedBlock;
                bot.setShiftKeyDown(interactiveAnchor);
                Vec3 hitVec = Vec3.atCenterOf(anchor)
                    .add(Vec3.atLowerCornerOf(d.getOpposite().getUnitVec3i()).scale(0.5));
                BlockHitResult hit = new BlockHitResult(hitVec, d.getOpposite(), anchor, false);
                var res = bot.gameMode.useItemOn(bot, level, stack, InteractionHand.MAIN_HAND, hit);
                if (res.consumesAction() && !level.getBlockState(targetPos).isAir()) {
                    return true;
                }
            }
        } finally {
            bot.setShiftKeyDown(prevShift);
        }
        return false;
    }

    static boolean placeSiteBlock(
        HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site, BlockPos pos, int invSlot, String role,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, pos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canEditClaim(bot, pos)) return false;

        Vec3 aimCenter = Vec3.atCenterOf(pos);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_place_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 32.0f)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BlockItem bi)) return;
            Block block = bi.getBlock();

            if (tryVanillaPlaceViaUseItemOn(bot, level, pos, stack, false)) {
                bot.swing(InteractionHand.MAIN_HAND, true);
                hm.recordSitePlacement(site, pos, block, role);
                hm.onPlacementSucceeded(5);
            }
        });
        return true;
    }

    static boolean placeContainerAt(
        HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site, BlockPos pos, int invSlot, Direction facing,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, pos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canEditClaim(bot, pos)) return false;

        Vec3 aimCenter = Vec3.atCenterOf(pos);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_container_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_container_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 32.0f)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BlockItem bi)) return;

            Block block = bi.getBlock();
            if (!tryVanillaPlaceViaUseItemOn(bot, level, pos, stack, true)) return;
            BlockState placedState = level.getBlockState(pos);
            if (!(placedState.getBlock() instanceof ChestBlock || placedState.getBlock() instanceof BarrelBlock)) return;
            bot.swing(InteractionHand.MAIN_HAND, true);
            site.registerStation(pos, null, HomesteadLayout.StationCapability.STORAGE, placedState.getBlock());
            hm.registerFreshContainerBelief(pos, new HomesteadLayout.ContainerBelief(Map.of(), 0, 27, System.currentTimeMillis()));
            hm.recordSitePlacement(site, pos, block, "FUNCTIONAL");
            hm.onPlacementSucceeded(6);
            AgentTelemetryProbe.record("HOMESTEAD", "PLACE_CONTAINER", 0L,
                "pos=" + pos.toShortString() + " totalStorage=" + hm.getOwnedStoragePositions().size());
        });
        return true;
    }

    static boolean placeDirectionalFunctionalAt(
        HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site, BlockPos pos, int invSlot, Direction facing,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, pos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canEditClaim(bot, pos)) return false;

        Vec3 aimCenter = Vec3.atCenterOf(pos);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_station_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_station_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 32.0f)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BlockItem bi)) return;
            Block block = bi.getBlock();
            if (!tryVanillaPlaceViaUseItemOn(bot, level, pos, stack, false)) return;
            bot.swing(InteractionHand.MAIN_HAND, true);
            HomesteadLayout.StationCapability cap = HomesteadLayout.classifyBlock(block);
            if (cap != null) {
                site.registerStation(pos, null, cap, block);
            }
            hm.recordSitePlacement(site, pos, block, "FUNCTIONAL");
            hm.onPlacementSucceeded(6);
        });
        return true;
    }

    static boolean placeBedAt(
        HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site,
        BlockPos footPos, BlockPos headPos, Direction facing, int invSlot,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, footPos, moveExec, fallMit, arbiter)) return true;
        if (!ensureReachOrStepAside(bot, headPos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canEditClaim(bot, footPos) || !CompatBridge.canEditClaim(bot, headPos)) return false;

        BlockPos standHint = footPos.relative(facing.getOpposite());
        if (Pathfinder.isStandable(level, standHint, false)
            && bot.position().distanceTo(Vec3.atBottomCenterOf(standHint)) > 1.2) {
            moveExec.tickNavigate(bot, standHint, 0.9, false, false, false, 0.88, false, fallMit, arbiter);
            return true;
        }

        Vec3 aimCenter = Vec3.atCenterOf(footPos.below()).add(0.0, 0.5, 0.0);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_bed_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_bed_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 34.0f)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BedItem bi)) return;

            Block bedBlock = bi.getBlock();
            if (!tryVanillaPlaceViaUseItemOn(bot, level, footPos, stack, false)) return;
            BlockState placedFoot = level.getBlockState(footPos);
            if (!(placedFoot.getBlock() instanceof BedBlock)) return;
            Direction actualFacing = placedFoot.getValue(BedBlock.FACING);
            BlockPos actualHead = footPos.relative(actualFacing);

            bot.swing(InteractionHand.MAIN_HAND, true);
            site.registerStation(footPos, actualHead, HomesteadLayout.StationCapability.SLEEP, bedBlock);
            hm.recordSitePlacement(site, footPos, bedBlock, "FUNCTIONAL");
            hm.recordSitePlacement(site, actualHead, bedBlock, "FUNCTIONAL");

            BlockHitResult bedClick = new BlockHitResult(Vec3.atCenterOf(actualHead), Direction.UP, actualHead, false);
            bot.gameMode.useItemOn(bot, level, ItemStack.EMPTY, InteractionHand.MAIN_HAND, bedClick);
            HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", site.anchorPos(), 28.0, 1.8);
            hm.onPlacementSucceeded(8);
            AgentTelemetryProbe.record("HOMESTEAD", "PLACE_BED_AND_BIND_SPAWN", 0L, "head=" + actualHead.toShortString());
        });
        return true;
    }

    static boolean placeDoorAt(
        HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site, BlockPos lowerPos, Direction outward, int invSlot,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, lowerPos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        BlockPos upperPos = lowerPos.above();
        if (!isClearOrReplaceable(level, lowerPos) || !isClearOrReplaceable(level, upperPos)) return false;

        Vec3 aimCenter = Vec3.atCenterOf(lowerPos.below()).add(0.0, 0.5, 0.0);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_door_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_door_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 34.0f)) return;
            if (!isClearOrReplaceable(level, lowerPos) || !isClearOrReplaceable(level, upperPos)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BlockItem bi) || !(bi.getBlock() instanceof DoorBlock doorBlock)) return;
            if (!tryVanillaPlaceViaUseItemOn(bot, level, lowerPos, stack, false)) return;
            if (!(level.getBlockState(lowerPos).getBlock() instanceof DoorBlock)) return;
            bot.swing(InteractionHand.MAIN_HAND, true);
            site.doorPos = new HomesteadManager.PosDto(lowerPos);
            hm.recordSitePlacement(site, lowerPos, doorBlock, "DOOR");
            hm.onPlacementSucceeded(6);
        });
        return true;
    }

    static void pickupNearbyDropsImmediate(ServerLevel level, AgentPlayer bot, BlockPos pos) {
        var drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(2.2));
        for (var ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.2) {
                ie.playerTouch(bot);
            }
        }
    }

    static int findFoundationFillSlot(Inventory inv) {
        int dirtOrRock = findItemInInventory(inv, st ->
            st.is(Items.DIRT) || st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE)
                || st.is(Items.STONE) || st.is(Items.ANDESITE) || st.is(Items.GRANITE) || st.is(Items.DIORITE));
        return dirtOrRock >= 0 ? dirtOrRock : findShellBlockSlot(inv);
    }

    static int findItemInInventory(Inventory inv, HomesteadManager.StackPred pred) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && pred.test(s)) return i;
        }
        return -1;
    }

    static int promoteToHotbar(Inventory inv, int slot) {
        if (slot >= 0 && slot < 9) return slot;
        int spare = (inv.player instanceof AgentPlayer bot)
            ? LoadoutPrepPlanner.selectHotbarVictimSlot(bot)
            : 8;
        ItemStack tmp = inv.getItem(spare);
        inv.setItem(spare, inv.getItem(slot));
        inv.setItem(slot, tmp);
        return spare;
    }

    static int findShellBlockSlot(Inventory inv) {
        return findItemInInventory(inv, s -> s.is(ItemTags.PLANKS)
            || s.is(Items.COBBLESTONE) || s.is(Items.COBBLED_DEEPSLATE)
            || s.is(Items.STONE_BRICKS));
    }

    static int countShellBlocks(Inventory inv) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(ItemTags.PLANKS) || s.is(Items.COBBLESTONE)
                || s.is(Items.COBBLED_DEEPSLATE) || s.is(Items.STONE_BRICKS)) {
                total += s.getCount();
            }
        }
        return total;
    }

    static int findWindowBlockSlot(Inventory inv) {
        return findItemInInventory(inv, s -> {
            if (s.is(ItemTags.WOODEN_FENCES)) return true;
            if (s.getItem() instanceof BlockItem bi) {
                BlockState bs = bi.getBlock().defaultBlockState();
                return !bs.canOcclude() && !bs.isAir()
                    && (bi.getBlock() instanceof IronBarsBlock || bi.getBlock() instanceof TransparentBlock);
            }
            return false;
        });
    }
}
