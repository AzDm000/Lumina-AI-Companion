package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Spider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;

/**
 * Multi-Source Wilderness Raw Resource Gatherer (String / Flint / Feather / Leather / Wool / Exposed Natural Blocks).
 * Extracted from {@link AutonomyEngine} to isolate wild gathering, zero-X-ray exposure checks, and drop collection.
 */
final class WildResourceGatherer {

    @Nullable private BlockPos gravelReminePos = null;

    void reset() {
        gravelReminePos = null;
    }

    @Nullable
    static BlockPos findExposedNaturalResource(
        ServerLevel level, AgentPlayer bot, HomesteadManager hm, TechTreePlanner.MineResource wanted, int radius
    ) {
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
        BlockPos best = null;
        double bestScore = -1e9;

        int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
        long deadlineNs = System.nanoTime() + 1_000_000L; // Hard 1.0ms main-thread budget
        boolean cheapCommonRock = wanted == TechTreePlanner.MineResource.COBBLESTONE;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int r = 1; r <= radius; r++) {
            if (best != null && (r > 8 || (cheapCommonRock && r > 4))) break;
            if (r > 2 && System.nanoTime() >= deadlineNs) break;
            for (int dx = -r; dx <= r; dx++) {
                int wx = ox + dx;
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int wz = oz + dz;
                    if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                    int colSkyY = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                    for (int dy = -6; dy <= 5; dy++) {
                        int wy = oy + dy;
                        if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;
                        mp.set(wx, wy, wz);
                        BlockState st = wv.getBelievedState(level, mp);
                        if (!matchesMineResource(st, wanted)) continue;
                        boolean dryExposed = isExposedToDryAir(level, wv, mp);
                        boolean waterExposed = !dryExposed && isExposedToWater(level, wv, mp);
                        if (!dryExposed && !waterExposed) continue;
                        BlockPos p = mp.immutable();
                        if (!CompatBridge.canEditClaim(bot, p)) continue;
                        if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, p, st)) continue;
                        if (wv.sampleAnthropicPotential(level, p) >= 0.22) continue;
                        if (hm.isOwnedBlockPos(p)) continue;
                        MovementPhysics.MiningOption oreToolOpt = MovementPhysics.evaluateBestMiningTool(bot, level, p, st);
                        if (!MovementPhysics.canSafelyBreakWithoutDestroyingOre(st, oreToolOpt)) continue;

                        double dist = Math.sqrt(p.distSqr(origin));
                        double score = 20.0 - dist;
                        if (waterExposed) {
                            boolean canStandOnBed = hasGroundedAdjacentWaterFoothold(level, p);
                            int mineTicks = AquaticPhysics.predictMiningTicksInContext(
                                bot, level, p, st, aquaProfile, true, canStandOnBed
                            );
                            if (mineTicks > 180) continue;
                            double depthToBreath = AquaticPhysics.estimateObservedDepthToBreath(
                                wv.getVoxelGrid(), level, wv, p
                            );
                            if (!AquaticPhysics.canSafelyExecuteUnderwater(aquaProfile, dist, mineTicks, depthToBreath)) {
                                continue;
                            }
                            score -= (mineTicks * 0.12 + depthToBreath * 1.4);
                        }
                        if (score > bestScore) {
                            bestScore = score;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    static boolean isExposedToDryAir(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos nb = pos.relative(d);
            BlockState adj = wv != null ? wv.getBelievedState(level, nb) : level.getBlockState(nb);
            if (adj.getFluidState().is(FluidTags.WATER) || adj.getFluidState().is(FluidTags.LAVA)) continue;
            if (adj.isAir() || adj.getCollisionShape(level, nb).isEmpty()) return true;
        }
        return false;
    }

    static boolean isExposedToWater(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos nb = pos.relative(d);
            BlockState adj = wv != null ? wv.getBelievedState(level, nb) : level.getBlockState(nb);
            if (adj.getFluidState().is(FluidTags.WATER) && adj.getCollisionShape(level, nb).isEmpty()) return true;
        }
        return false;
    }

    static boolean hasGroundedAdjacentWaterFoothold(ServerLevel level, BlockPos orePos) {
        for (Direction d : Direction.values()) {
            BlockPos nb = orePos.relative(d);
            BlockState adj = level.getBlockState(nb);
            if (adj.getFluidState().is(FluidTags.WATER)
                && adj.getCollisionShape(level, nb).isEmpty()
                && !level.getBlockState(nb.below()).getCollisionShape(level, nb.below()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesMineResource(BlockState st, TechTreePlanner.MineResource wanted) {
        if (st.isAir()) return false;
        if (wanted != TechTreePlanner.MineResource.GRAVEL && wanted != TechTreePlanner.MineResource.COBWEB && isDiamondOre(st)) {
            return true;
        }
        String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
        return switch (wanted) {
            case IRON -> id.equals("iron_ore") || id.equals("deepslate_iron_ore");
            case COAL -> id.equals("coal_ore") || id.equals("deepslate_coal_ore");
            case SAND -> st.is(Blocks.SAND) || st.is(Blocks.RED_SAND);
            case GRAVEL -> st.is(Blocks.GRAVEL);
            case COBWEB -> st.is(Blocks.COBWEB);
            case COBBLESTONE -> st.is(Blocks.STONE) || st.is(Blocks.DEEPSLATE) || st.is(Blocks.COBBLESTONE) || st.is(Blocks.ANDESITE);
        };
    }

    static boolean isDiamondOre(BlockState st) {
        return st.is(Blocks.DIAMOND_ORE) || st.is(Blocks.DEEPSLATE_DIAMOND_ORE);
    }

    static boolean isNaturalCaveRock(BlockState st) {
        return st.is(Blocks.STONE) || st.is(Blocks.DEEPSLATE) || st.is(Blocks.TUFF)
            || st.is(Blocks.ANDESITE) || st.is(Blocks.DIORITE) || st.is(Blocks.GRANITE) || st.is(Blocks.GRAVEL);
    }

    void tickGatherString(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm, FishingSession fishingSession,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(host, level, bot, Items.STRING, moveExec, fallMit, arbiter)) return;

        BlockPos cobweb = findExposedNaturalResource(level, bot, hm, TechTreePlanner.MineResource.COBWEB, 22);
        if (cobweb != null) {
            if (!MovementExecutor.canMineFromEye(level, bot, cobweb, 4.0)) {
                moveExec.tickNavigate(bot, new NavigationGoal.InteractTarget(cobweb, 3.80, null),
                    false, true, false, 0.88, true, fallMit, arbiter);
            } else {
                moveExec.clearPathOnly();
                int swordOrShear = HomesteadManager.findItemInInventory(bot.getInventory(),
                    s -> s.getItem() instanceof SwordItem || s.getItem() instanceof ShearsItem);
                int cobwebSlot = swordOrShear >= 0 ? HomesteadManager.promoteToHotbar(bot.getInventory(), swordOrShear) : -1;
                final BlockPos webPos = cobweb.immutable();
                moveExec.tickProgressiveMineBlock(bot, level, gaze, webPos, arbiter, "gather_cobweb_string", true, true, cobwebSlot, () -> {
                    host.recordSelfHarvestSpot(webPos, 6.5, 48);
                    pickupDropsAround(level, bot, webPos, 3.2);
                    host.markProgress();
                });
            }
            return;
        }

        if (tryHuntEntityForDrop(host, level, bot, Spider.class, false, moveExec, fallMit, gaze, arbiter)) {
            return;
        }

        if (HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof FishingRodItem) >= 0
            && !level.dimensionType().ultraWarm() && fishingSession.hasCachedSpot()) {
            fishingSession.tick(new ExecutionSession.SessionContext(level, bot, moveExec, fallMit, gaze, arbiter));
            return;
        }

        if (!host.tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            host.abortCurrentProject(bot, "no_string_source_found", true);
        }
    }

    void tickGatherFlint(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, HomesteadManager hm, Item[] shovelTiers,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(host, level, bot, Items.FLINT, moveExec, fallMit, arbiter)) return;

        if (host.tryBootstrapToolBeforeHarvest(level, bot, shovelTiers, ShovelItem.class, 1.0,
            TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter)) {
            return;
        }

        if (gravelReminePos != null) {
            BlockState gs = level.getBlockState(gravelReminePos);
            if (gs.is(Blocks.GRAVEL) && bot.blockPosition().distSqr(gravelReminePos) <= 25.0) {
                if (!MovementExecutor.canMineFromEye(level, bot, gravelReminePos, 4.0)) {
                    moveExec.tickNavigate(bot, new NavigationGoal.InteractTarget(gravelReminePos, 3.80, null),
                        false, false, false, 0.88, false, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    final BlockPos reminePos = gravelReminePos.immutable();
                    moveExec.tickProgressiveMineBlock(bot, level, gaze, reminePos, arbiter, "remine_gravel_flint", true, true, -1, () -> {
                        host.recordSelfHarvestSpot(reminePos, 6.5, 48);
                        pickupDropsAround(level, bot, reminePos, 3.2);
                        if (reminePos.equals(gravelReminePos)) gravelReminePos = null;
                        host.markProgress();
                    });
                }
                return;
            }
            gravelReminePos = null;
        }

        int gravelSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.GRAVEL));
        if (gravelSlot >= 0) {
            BlockPos placeSpot = WorkstationCraftSmeltExecutor.findAdjacentWorkstationSpot(level, bot);
            if (placeSpot != null
                && bot.getController().getWorldView().sampleAnthropicPotential(level, placeSpot) < 0.25) {
                BlockPos support = placeSpot.below();
                Vec3 hitVec = Vec3.atCenterOf(support).add(0.0, 0.5, 0.0);
                arbiter.submit(ChannelArbiter.Channel.LOOK, 56, 1, "place_gravel_look",
                    () -> gaze.trackPoint(bot, hitVec, 1.0f, false));
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 56, 1, "place_gravel", true, () -> {
                    if (!GazeController.isLookAligned(bot, hitVec, 32.0f)) return;
                    int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), gravelSlot);
                    bot.getInventory().selected = hot;
                    ItemStack st = bot.getInventory().getItem(hot);
                    if (!st.is(Items.GRAVEL)) return;
                    var hit = new BlockHitResult(hitVec, Direction.UP, support, false);
                    var res = bot.gameMode.useItemOn(bot, level, st, InteractionHand.MAIN_HAND, hit);
                    if (res.consumesAction() && level.getBlockState(placeSpot).is(Blocks.GRAVEL)) {
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        gravelReminePos = placeSpot.immutable();
                        EphemeralBlockTracker.recordPlacedBlock(level, placeSpot, level.getBlockState(placeSpot), "gravel_flint_remine");
                        host.markProgress();
                    }
                });
                return;
            }
        }

        BlockPos gravelPos = findExposedNaturalResource(level, bot, hm, TechTreePlanner.MineResource.GRAVEL, 22);
        if (gravelPos != null) {
            if (!MovementExecutor.canMineFromEye(level, bot, gravelPos, 4.0)) {
                moveExec.tickNavigate(bot, new NavigationGoal.InteractTarget(gravelPos, 3.80, null),
                    false, true, false, 0.88, true, fallMit, arbiter);
            } else {
                moveExec.clearPathOnly();
                final BlockPos natGravel = gravelPos.immutable();
                moveExec.tickProgressiveMineBlock(bot, level, gaze, natGravel, arbiter, "mine_natural_gravel", true, true, -1, () -> {
                    host.recordSelfHarvestSpot(natGravel, 6.5, 48);
                    pickupDropsAround(level, bot, natGravel, 3.2);
                    host.markProgress();
                });
            }
            return;
        }

        if (!host.tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            host.abortCurrentProject(bot, "no_gravel_source_for_flint", true);
        }
    }

    void tickGatherFeather(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(host, level, bot, Items.FEATHER, moveExec, fallMit, arbiter)) return;
        if (tryHuntEntityForDrop(host, level, bot, Chicken.class, true, moveExec, fallMit, gaze, arbiter)) return;
        if (!host.tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            host.abortCurrentProject(bot, "no_wild_chicken_for_feather", true);
        }
    }

    void tickGatherLeather(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(host, level, bot, Items.LEATHER, moveExec, fallMit, arbiter)) return;
        if (tryHuntEntityForDrop(host, level, bot, Cow.class, true, moveExec, fallMit, gaze, arbiter)) return;
        if (!host.tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            host.abortCurrentProject(bot, "no_wild_cow_for_leather", true);
        }
    }

    void tickHumaneSheepShearing(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        int shearSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof ShearsItem);
        if (shearSlot < 0) {
            host.abortCurrentProject(bot, "missing_shears", true);
            return;
        }
        List<Sheep> flock = level.getEntitiesOfClass(Sheep.class, bot.getBoundingBox().inflate(28.0, 8.0, 28.0),
            s -> s.isAlive() && s.readyForShearing() && CompatBridge.canInteractEntityInClaim(bot, s));
        if (flock.isEmpty()) {
            host.abortCurrentProject(bot, "no_woolly_sheep_nearby", true);
            return;
        }
        flock.sort(Comparator.comparingDouble(bot::distanceToSqr));
        Sheep target = flock.get(0);

        if (bot.distanceTo(target) > 2.8) {
            moveExec.tickNavigate(bot, target.blockPosition(), 1.8, false, false, false, 0.88, true, fallMit, arbiter);
            return;
        }

        Vec3 sheepAim = target.position().add(0, 0.6, 0);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 1, "look_sheep",
            () -> gaze.trackPoint(bot, sheepAim, 0.80f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 52, 1, "shear_sheep", true, () -> {
            if (!GazeController.isLookAligned(bot, sheepAim, 30.0f) || !target.isAlive() || !target.readyForShearing()) {
                return;
            }
            int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), shearSlot);
            bot.getInventory().selected = hot;
            ItemStack shears = bot.getInventory().getItem(hot);
            if (!shears.is(Items.SHEARS)) return;
            target.shear(level, SoundSource.PLAYERS, shears);
            shears.hurtAndBreak(1, bot, EquipmentSlot.MAINHAND);
            bot.swing(InteractionHand.MAIN_HAND, true);
            pickupDropsAround(level, bot, target.blockPosition(), 3.5);
            host.markProgress();
            host.setStepActionCooldown(12);
            AgentTelemetryProbe.record("AUTONOMY", "SHEAR_SHEEP", 500L, "pos=" + target.blockPosition().toShortString());
        });
    }

    boolean tryPickupVisibleItemDrop(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, Item wantedItem,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        List<ItemEntity> drops = level.getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(18.0, 5.0, 18.0),
            e -> e.isAlive() && !e.hasPickUpDelay() && e.getItem().is(wantedItem)
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && SubjectiveWorldView.hasTrueVisualLine(bot, e.position().add(0, 0.25, 0))
                && bot.getController().getCompanion().isPoliteToPickup(bot, e)
        );
        if (drops.isEmpty()) return false;
        drops.sort(Comparator.comparingDouble(bot::distanceToSqr));
        ItemEntity nearest = drops.get(0);
        if (bot.distanceTo(nearest) <= 1.8) {
            if (!AutonomyEngine.canInventoryAccept(bot.getInventory(), nearest.getItem())) {
                HomesteadManager.ensureL2CapacityFor(bot, nearest.getItem());
            }
            nearest.playerTouch(bot);
            host.markProgress();
        } else {
            moveExec.tickNavigate(bot, nearest.blockPosition(), 1.3, true, false, false, 0.90, true, fallMit, arbiter);
            if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) host.markProgress();
        }
        return true;
    }

    <T extends LivingEntity> boolean tryHuntEntityForDrop(
        AutonomyEngine host, ServerLevel level, AgentPlayer bot, Class<T> entityClass, boolean passiveLivestockRules,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        List<T> targets = level.getEntitiesOfClass(
            entityClass, bot.getBoundingBox().inflate(26.0, 6.0, 26.0),
            e -> e.isAlive()
                && TacticalBlackboard.canPerceiveEntityVisually(bot, e) > 0
                && CombatSurvivalMath.isHuntFavorable(bot, e, bot.distanceTo(e))
                && (!passiveLivestockRules || (
                    !e.isBaby()
                        && !e.hasCustomName()
                        && (!(e instanceof Mob m) || !m.isPersistenceRequired())
                        && !CompatBridge.isInsideAnyClaim(level, e.blockPosition())
                        && !FoodProvisioner.isLikelyFencedLivestock(level, bot, e.blockPosition())
                ))
        );
        if (targets.isEmpty()) return false;
        targets.sort(Comparator.comparingDouble(bot::distanceToSqr));
        T target = targets.get(0);

        if (bot.getController().distanceToHitbox(target) <= 3.1) {
            arbiter.submit(ChannelArbiter.Channel.LOOK, 64, 1, "gather_hunt_look",
                () -> gaze.trackPoint(bot, target.getEyePosition(), 1.0f, false));
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 64, 1, "gather_hunt_attack", false, () -> {
                bot.getController().selectBestHotbarMeleeWeapon();
                var combat = bot.getController().getCombatBehavior();
                if (combat.getAttackCooldownTicks() == 0 && bot.getAttackStrengthScale(0.0f) >= 0.94f) {
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    bot.attack(target);
                    combat.setAttackCooldownTicks(Math.max(4, (int) Math.ceil(bot.getCurrentItemAttackStrengthDelay())));
                    host.recordSelfHarvestSpot(target.blockPosition(), 6.0, 40);
                    host.markProgress();
                }
            });
        } else {
            moveExec.tickNavigate(bot, target.blockPosition(), 1.8, true, false, false, 0.90, true, fallMit, arbiter);
            if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) host.markProgress();
        }
        return true;
    }

    static void pickupDropsAround(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(r));
        for (ItemEntity ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.4
                && !InventoryManager.wasRecentlyDroppedBySelf(ie.getUUID())) {
                ie.playerTouch(bot);
            }
        }
    }

    static void pickupDropsAroundWithEviction(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(r));
        for (ItemEntity ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.6
                && !InventoryManager.wasRecentlyDroppedBySelf(ie.getUUID())
                && TreeHarvestSession.isTreeHarvestDrop(ie.getItem())) {
                if (!AutonomyEngine.canInventoryAccept(bot.getInventory(), ie.getItem())) {
                    HomesteadManager.ensureL2CapacityFor(bot, ie.getItem());
                }
                ie.playerTouch(bot);
            }
        }
    }

    static Item matchingSaplingForLog(Block logBlock) {
        String id = BuiltInRegistries.BLOCK.getKey(logBlock).getPath();
        if (id.contains("spruce")) return Items.SPRUCE_SAPLING;
        if (id.contains("birch")) return Items.BIRCH_SAPLING;
        if (id.contains("jungle")) return Items.JUNGLE_SAPLING;
        if (id.contains("acacia")) return Items.ACACIA_SAPLING;
        if (id.contains("dark_oak")) return Items.DARK_OAK_SAPLING;
        if (id.contains("cherry")) return Items.CHERRY_SAPLING;
        if (id.contains("pale_oak")) return Items.PALE_OAK_SAPLING;
        return Items.OAK_SAPLING;
    }

    static int findSaplingSlot(Inventory inv, @Nullable Item preferred) {
        if (preferred != null) {
            int s = HomesteadManager.findItemInInventory(inv, st -> st.is(preferred));
            if (s >= 0) return s;
        }
        return HomesteadManager.findItemInInventory(inv, st -> st.is(ItemTags.SAPLINGS));
    }
}
