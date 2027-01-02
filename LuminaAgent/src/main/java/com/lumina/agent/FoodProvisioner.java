package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cod;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.Rabbit;
import net.minecraft.world.entity.animal.Salmon;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Autonomous Idle Survival Provisioner (Proactive Hunting + Multi-Modal Campfire & Furnace Cooking):
 * - Queries Minecraft 1.21.4 ServerLevel RecipeManager (CAMPFIRE_COOKING / SMOKING) polymorphically
 *   so any raw meat, fish, potato, or kelp is recognized without hardcoded food-ID lists.
 * - Proactively hunts unclaimed wild adult livestock during idle downtime when food reserves fall
 *   below ~4.5 steaks (never slaughters babies, named pets, sheared sheep, claimed animals, or fenced farm pens).
 * - Roasts raw food on nearby lit Campfires, smelts in empty/self-owned Smokers & Furnaces (never
 *   touching a player's items), or crafts & places a cozy wilderness Campfire when carrying logs + coal.
 */
public final class FoodProvisioner {

    public record FoodReserveProfile(
        int cookedNutritionTotal,
        int cookedItemCount,
        int rawCookableCount,
        int firstRawSlot
    ) {
        public int effectiveTotalReserveNutrition() {
            return cookedNutritionTotal + rawCookableCount * 6;
        }
    }

    @Nullable private BlockPos activeCampfirePos = null;
    @Nullable private String activeCampfireScopeId = null;
    private long campfireWatchUntilMs = 0L;
    private int placeClickCooldown = 0;

    @Nullable private BlockPos ownedFurnacePos = null;
    private long furnaceWatchUntilMs = 0L;
    private int furnaceBelievedPendingCount = 0;

    @Nullable private BlockPos forageBerryPos = null;
    private int forageBerryTimeout = 0;
    private int forageScanCooldown = 0;
    @Nullable private BlockPos huntRoamPos = null;
    private int huntRoamTimeout = 0;

    public void tickCooldowns() {
        if (placeClickCooldown > 0) placeClickCooldown--;
        if (forageScanCooldown > 0) forageScanCooldown--;
    }

    public void reset() {
        releaseCampfireScope();
        activeCampfirePos = null;
        campfireWatchUntilMs = 0L;
        forageBerryPos = null;
        huntRoamPos = null;
    }

    // O(1) per-Item cookability cache (eliminates 2,000-10,000+ RecipeManager.getRecipeFor scans per tick!)
    private static final Map<net.minecraft.world.item.Item, Boolean> RAW_COOKABLE_CACHE = new java.util.concurrent.ConcurrentHashMap<>(128);
    // Per-bot inventory-fingerprint memo for analyzeInventory
    private static final Map<Integer, CachedFoodProfile> FOOD_PROFILE_CACHE = new java.util.concurrent.ConcurrentHashMap<>(8);

    private record CachedFoodProfile(int fingerprint, FoodReserveProfile profile) {}

    public static FoodReserveProfile analyzeInventory(ServerLevel level, AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        int fp = ItemValuationService.computeInventoryFingerprint(inv);
        CachedFoodProfile cached = FOOD_PROFILE_CACHE.get(bot.getId());
        if (cached != null && cached.fingerprint() == fp) {
            return cached.profile();
        }
        int cookedNutr = 0;
        int cookedItems = 0;
        int rawCount = 0;
        int firstRaw = -1;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (isRawCookable(level, st)) {
                rawCount += st.getCount();
                if (firstRaw < 0) firstRaw = i;
                continue;
            }
            var props = st.get(DataComponents.FOOD);
            if (props != null && !isHarmfulJunkFood(st)) {
                cookedNutr += Math.max(1, props.nutrition()) * st.getCount();
                cookedItems += st.getCount();
            }
        }
        FoodReserveProfile profile = new FoodReserveProfile(cookedNutr, cookedItems, rawCount, firstRaw);
        FOOD_PROFILE_CACHE.put(bot.getId(), new CachedFoodProfile(fp, profile));
        return profile;
    }

    public static boolean isRawCookable(ServerLevel level, ItemStack stack) {
        if (stack.isEmpty()) return false;
        net.minecraft.world.item.Item item = stack.getItem();
        Boolean cached = RAW_COOKABLE_CACHE.get(item);
        if (cached != null) return cached;
        SingleRecipeInput input = new SingleRecipeInput(stack);
        boolean cookable = level.recipeAccess().getRecipeFor(RecipeType.CAMPFIRE_COOKING, input, level).isPresent()
            || level.recipeAccess().getRecipeFor(RecipeType.SMOKING, input, level).isPresent();
        RAW_COOKABLE_CACHE.put(item, cookable);
        return cookable;
    }

    private static boolean isHarmfulJunkFood(ItemStack st) {
        return st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE)
            || st.is(Items.PUFFERFISH) || st.is(Items.POISONOUS_POTATO) || st.is(Items.CHORUS_FRUIT);
    }

    /**
     * Continuous Common-Currency utility for idle food provisioning (cooking raw catch or proactive hunting),
     * replacing discrete 0.50/0.43/0.42/0.37 step ladders with smooth UtilityCurves!
     */
    public double evaluateUtility(ServerLevel level, AgentPlayer bot, FoodReserveProfile profile) {
        long now = System.currentTimeMillis();
        double uBest = 0.0;

        // 1. Tending an active campfire or owned furnace session (T2a Active Maintenance: strictly > T2b AUTONOMY!)
        if (hasOngoingCookingSession(level, bot, now)) {
            double hungerUrgency = UtilityCurves.linear(20.0 - bot.getFoodData().getFoodLevel(), 0.0, 16.0);
            uBest = Math.max(uBest, 0.56 + 0.06 * hungerUrgency);
        }
        // 2. Cooking raw meat/fish/potato when cooked reserve isn't overflowing (T2a: [0.545, 0.62])
        if (profile.rawCookableCount() > 0 && profile.cookedNutritionTotal() < 72
            && canCookNearbyOrSetupCampfire(level, bot, profile)) {
            double reserveDeficit = UtilityCurves.linear(72.0 - profile.cookedNutritionTotal(), 0.0, 72.0);
            double batchWeight = UtilityCurves.saturate(profile.rawCookableCount(), 4.0);
            uBest = Math.max(uBest, 0.545 + 0.075 * reserveDeficit * batchWeight);
        }
        // 3. Urgent hunger/low HP with zero ready cooked food (T2a high: [0.58, 0.70])
        if (profile.cookedNutritionTotal() == 0 && (bot.getFoodData().getFoodLevel() <= 14 || bot.getHealth() < 15.0f)) {
            double hungerCurve = UtilityCurves.logistic(14.0 - bot.getFoodData().getFoodLevel(), 2.0, 0.45);
            double hpCurve = UtilityCurves.linear(15.0 - bot.getHealth(), 0.0, 11.0);
            uBest = Math.max(uBest, 0.58 + 0.08 * hungerCurve + 0.04 * hpCurve);
        }
        // 4. Proactive idle hunting/stockpiling when total food reserve < 40 nutrition (~5 steaks)
        if (profile.effectiveTotalReserveNutrition() < 40) {
            double gap = UtilityCurves.linear(40.0 - profile.effectiveTotalReserveNutrition(), 0.0, 40.0);
            uBest = Math.max(uBest, 0.30 + 0.14 * gap);
        }
        return UtilityCurves.clamp01(uBest);
    }

    public boolean tickProvision(
        AgentPlayer bot,
        FoodReserveProfile profile,
        MovementExecutor movementExecutor,
        FallMitigation fallMitigation,
        GazeController gaze,
        ChannelArbiter arbiter,
        Map<BlockPos, Long> failedForagePositions,
        BlockPos homeAnchor
    ) {
        ServerLevel level = bot.serverLevel();
        long now = System.currentTimeMillis();

        // Always grab visible freshly-dropped raw meat / cooked food within 12m first!
        List<ItemEntity> foodDrops = level.getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(12.0, 4.0, 12.0),
            e -> e.isAlive() && !e.hasPickUpDelay() && !e.getItem().isEmpty()
                && (e.getItem().has(DataComponents.FOOD) || isRawCookable(level, e.getItem()))
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && SubjectiveWorldView.hasTrueVisualLine(bot, e.position().add(0, 0.25, 0))
                && bot.getController().getCompanion().isPoliteToPickup(bot, e)
        );
        if (!foodDrops.isEmpty()) {
            foodDrops.sort(Comparator.comparingDouble(bot::distanceToSqr));
            ItemEntity drop = foodDrops.get(0);
            if (bot.distanceTo(drop) <= 1.55) {
                drop.playerTouch(bot);
            } else {
                movementExecutor.tickNavigate(bot, drop.blockPosition(), 1.3, true, false, false, 0.88, true, fallMitigation, arbiter);
            }
            return true;
        }

        // Phase 1: Cook existing raw food or tend ongoing campfire/furnace
        if (hasOngoingCookingSession(level, bot, now)
            || (profile.rawCookableCount() > 0 && profile.cookedNutritionTotal() < 72)) {
            if (tickCooking(level, bot, profile, movementExecutor, fallMitigation, gaze, arbiter, now)) {
                return true;
            }
        }

        // Phase 2: Proactive wild hunting & berry foraging
        return tickWildHuntingAndForaging(
            level, bot, profile, movementExecutor, fallMitigation, gaze, arbiter, failedForagePositions, homeAnchor, now
        );
    }

    private void releaseCampfireScope() {
        if (activeCampfireScopeId != null) {
            EphemeralBlockTracker.releaseScope(activeCampfireScopeId);
            activeCampfireScopeId = null;
        }
    }

    private boolean hasOngoingCookingSession(ServerLevel level, AgentPlayer bot, long now) {
        if (activeCampfirePos != null) {
            if (now > campfireWatchUntilMs || bot.blockPosition().distSqr(activeCampfirePos) > 24 * 24) {
                releaseCampfireScope();
                activeCampfirePos = null;
            } else if (level.getBlockEntity(activeCampfirePos) instanceof CampfireBlockEntity cbe
                && level.getBlockState(activeCampfirePos).getOptionalValue(CampfireBlock.LIT).orElse(false)) {
                for (ItemStack s : cbe.getItems()) {
                    if (!s.isEmpty()) return true;
                }
                releaseCampfireScope();
                activeCampfirePos = null;
            } else {
                releaseCampfireScope();
                activeCampfirePos = null;
            }
        }
        if (ownedFurnacePos != null) {
            if (now > furnaceWatchUntilMs || bot.blockPosition().distSqr(ownedFurnacePos) > 24 * 24) {
                ownedFurnacePos = null;
                furnaceBelievedPendingCount = 0;
            } else {
                BlockState fState = level.getBlockState(ownedFurnacePos);
                if (fState.getBlock() instanceof AbstractFurnaceBlock) {
                    // Player-symmetric: rely ONLY on visually observable LIT exterior state + our local belief count (zero slot X-Ray!)
                    boolean lit = fState.getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
                    if (lit || furnaceBelievedPendingCount > 0) {
                        return true;
                    }
                }
                ownedFurnacePos = null;
                furnaceBelievedPendingCount = 0;
            }
        }
        return false;
    }

    private long cachedCanCookUntilTick = -1L;
    private boolean cachedCanCookResult = false;
    @Nullable private BlockPos cachedCanCookOrigin = null;

    private boolean canCookNearbyOrSetupCampfire(ServerLevel level, AgentPlayer bot, FoodReserveProfile profile) {
        long nowTick = level.getGameTime();
        BlockPos bp = bot.blockPosition();
        if (nowTick <= cachedCanCookUntilTick && cachedCanCookOrigin != null && cachedCanCookOrigin.distSqr(bp) <= 16.0) {
            return cachedCanCookResult;
        }
        boolean hasCarriedFurnace = HomesteadManager.findItemInInventory(
            bot.getInventory(), s -> s.is(Items.FURNACE) || s.is(Items.SMOKER)
        ) >= 0;
        boolean res = findUsableLitCampfire(level, bot, 20) != null
            || (findUsableFurnace(level, bot, 20) != null && (hasSafeFurnaceFuel(bot.getInventory()) || isOwnedFurnaceLit(level)))
            || (hasCarriedFurnace && hasSafeFurnaceFuel(bot.getInventory()) && profile.rawCookableCount() >= 2 && profile.cookedNutritionTotal() < 48)
            || (profile.rawCookableCount() >= 2 && profile.cookedNutritionTotal() < 24 && canSetupWildernessCampfire(level, bot));
        cachedCanCookResult = res;
        cachedCanCookUntilTick = nowTick + 20L;
        cachedCanCookOrigin = bp.immutable();
        return res;
    }

    private boolean tickCooking(
        ServerLevel level, AgentPlayer bot, FoodReserveProfile profile,
        MovementExecutor movementExecutor, FallMitigation fallMitigation,
        GazeController gaze, ChannelArbiter arbiter, long now
    ) {
        // Tier 1: Nearby Lit Campfire
        BlockPos campfire = activeCampfirePos != null ? activeCampfirePos : findUsableLitCampfire(level, bot, 20);
        if (campfire != null && level.getBlockEntity(campfire) instanceof CampfireBlockEntity cbe
            && level.getBlockState(campfire).getOptionalValue(CampfireBlock.LIT).orElse(false)) {
            EphemeralBlockTracker.deferCleanup(15_000L);
            boolean hasEmptyRack = cbe.getItems().stream().anyMatch(ItemStack::isEmpty);
            boolean hasSizzling = cbe.getItems().stream().anyMatch(s -> !s.isEmpty());

            if (profile.rawCookableCount() > 0 && hasEmptyRack) {
                BlockHitResult campHit = WorkstationSession.raycastBlockHit(level, bot, campfire, 3.5);
                if (campHit != null) {
                    Vec3 aimPt = campHit.getLocation();
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 58, 1, "cook_campfire_look",
                        () -> gaze.trackPoint(bot, aimPt, 0.95f, false));
                    arbiter.submit(ChannelArbiter.Channel.MOVE, 58, 1, "cook_campfire_stand", () -> {
                        bot.zza = 0.0f;
                        bot.xxa = 0.0f;
                        bot.setSprinting(false);
                        bot.setShiftKeyDown(false);
                    });
                    if (placeClickCooldown == 0) {
                        final BlockHitResult clickHit = campHit;
                        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 2, "cook_campfire_place", true, () -> {
                            if (!GazeController.isLookAligned(bot, aimPt, 24.0f)) return;
                            int hotSlot = promoteRawToHotbar(bot, profile.firstRawSlot());
                            if (hotSlot >= 0) {
                                bot.getInventory().selected = hotSlot;
                                ItemStack held = bot.getMainHandItem();
                                String rawName = BuiltInRegistries.ITEM.getKey(held.getItem()).getPath();
                                var res = bot.gameMode.useItemOn(bot, level, held, InteractionHand.MAIN_HAND, clickHit);
                                if (res.consumesAction()) {
                                    bot.swing(InteractionHand.MAIN_HAND, true);
                                    activeCampfirePos = campfire.immutable();
                                    campfireWatchUntilMs = System.currentTimeMillis() + 36_000L;
                                    placeClickCooldown = 8;
                                    AgentTelemetryProbe.record("PROVISION", "CAMPFIRE_ROAST", 1_000L,
                                        "item=" + rawName + " pos=" + campfire.toShortString());
                                }
                            }
                        });
                    }
                } else {
                    BlockPos stand = findSafeAdjacentStand(level, campfire);
                    movementExecutor.tickNavigate(bot, stand != null ? stand : campfire, 2.2, false, false, false, 0.90, false, fallMitigation, arbiter);
                }
                return true;
            }

            if (hasSizzling) {
                activeCampfirePos = campfire.immutable();
                double d = bot.position().distanceTo(Vec3.atCenterOf(campfire));
                if (d > 3.8) {
                    BlockPos stand = findSafeAdjacentStand(level, campfire);
                    movementExecutor.tickNavigate(bot, stand != null ? stand : campfire, 2.4, false, false, false, 0.90, false, fallMitigation, arbiter);
                } else {
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 46, 0, "watch_campfire_sizzle",
                        () -> gaze.trackPoint(bot, Vec3.atCenterOf(campfire).add(0, 0.35, 0), 0.55f, false));
                }
                return true;
            }
        }

        // Tier 2: Visually known Smoker / Furnace via real vanilla WorkstationSession (unobstructed LOS -> open -> cook -> close!)
        BlockPos furnacePos = ownedFurnacePos != null ? ownedFurnacePos : findUsableFurnace(level, bot, 20);
        if (furnacePos != null && level.getBlockEntity(furnacePos) instanceof AbstractFurnaceBlockEntity) {
            boolean isLit = level.getBlockState(furnacePos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
            boolean canFuelOrCheck = isLit || furnacePos.equals(ownedFurnacePos) || hasSafeFurnaceFuel(bot.getInventory());
            if (canFuelOrCheck) {
                final BlockPos targetFurnace = furnacePos;
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status wsStatus = (placeClickCooldown == 0 && bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(targetFurnace)) <= reachSq)
                    ? ws.tickPacedMenuInteraction(
                        level, bot, targetFurnace, gaze, arbiter, "cook_furnace", 4,
                        () -> {
                            if (!(level.getBlockEntity(targetFurnace) instanceof AbstractFurnaceBlockEntity fbe)) return false;
                            HomesteadManager foodHm = bot.getController().getHomesteadManager();
                            boolean isOwnedOrSelf = targetFurnace.equals(ownedFurnacePos)
                                || foodHm.isOwnedSmeltingPos(targetFurnace)
                                || EphemeralBlockTracker.isSelfPlaced(level, targetFurnace);
                            if (!isOwnedOrSelf && (!fbe.getItem(0).isEmpty() || !fbe.getItem(2).isEmpty())) {
                                foodHm.getBeliefStore().markFurnaceOccupiedByOther(targetFurnace);
                                return false;
                            }
                            return stepOwnedFurnaceOp(level, bot, targetFurnace, fbe);
                        },
                        () -> {
                            if (level.getBlockEntity(targetFurnace) instanceof AbstractFurnaceBlockEntity fbe) {
                                bot.getController().getHomesteadManager().getBeliefStore()
                                    .syncOpenedFurnaceBelief(level, targetFurnace, fbe);
                                if (fbe.getItem(0).isEmpty() && fbe.getItem(2).isEmpty()) {
                                    EphemeralBlockTracker.releaseScope("food_cook_furnace:" + targetFurnace.toShortString());
                                    ownedFurnacePos = null;
                                    furnaceBelievedPendingCount = 0;
                                } else {
                                    furnaceBelievedPendingCount = fbe.getItem(0).getCount() + fbe.getItem(2).getCount();
                                }
                            }
                        }
                    )
                    : (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(targetFurnace)) <= reachSq
                        ? WorkstationSession.Status.IN_PROGRESS
                        : WorkstationSession.Status.NEED_APPROACH);

                if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
                    movementExecutor.tickNavigate(bot, NavigationGoal.InteractTarget.of(targetFurnace, null),
                        false, true, true, 0.90, false, fallMitigation, arbiter);
                } else if (wsStatus == WorkstationSession.Status.COMPLETED || wsStatus == WorkstationSession.Status.FAILED) {
                    placeClickCooldown = 14;
                }
                return true;
            }
        }

        // Tier 2b: Field Furnace Setup via unified 3D steep-slope WorkstationPlacementSolver + r=8 relocation fallback!
        if (furnacePos == null && profile.rawCookableCount() >= 2 && profile.cookedNutritionTotal() < 48
            && hasSafeFurnaceFuel(bot.getInventory())) {
            int carriedFurnSlot = HomesteadManager.findItemInInventory(
                bot.getInventory(), s -> s.is(Items.FURNACE) || s.is(Items.SMOKER)
            );
            if (carriedFurnSlot >= 0) {
                WorkstationPlacementSolver.PlacementPlan plan = WorkstationPlacementSolver.findBestPlacement(
                    level, bot, net.minecraft.world.level.block.Blocks.FURNACE.defaultBlockState()
                );
                if (plan == null) {
                    BlockPos relocateSpot = WorkstationPlacementSolver.findRelocationSite(level, bot, 8);
                    if (relocateSpot != null) {
                        movementExecutor.tickNavigate(bot, NavigationGoal.StandPoint.near(relocateSpot, 1.2),
                            false, true, false, 0.85, true, fallMitigation, arbiter);
                        return true;
                    }
                } else {
                    BlockPos placeSpot = plan.placePos();
                    if (plan.needsStepAside()) {
                        if (!HomesteadPlacementUtil.ensureReachOrStepAside(bot, placeSpot, movementExecutor, fallMitigation, arbiter)) {
                            return true;
                        }
                    }
                    double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                    if (bot.getEyePosition().distanceToSqr(plan.hitVec()) > reachSq) {
                        movementExecutor.tickNavigate(bot, NavigationGoal.StandPoint.near(placeSpot, 1.5),
                            false, true, true, 0.88, true, fallMitigation, arbiter);
                        return true;
                    }
                    Vec3 hitVec = plan.hitVec();
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "place_cook_furnace_look",
                        () -> gaze.trackPoint(bot, hitVec, 1.0f, false));
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 64, 2, "place_cook_furnace", true, () -> {
                        if (!GazeController.isLookAligned(bot, hitVec, 32.0f)) return;
                        int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), carriedFurnSlot);
                        bot.getInventory().selected = hot;
                        ItemStack st = bot.getInventory().getItem(hot);
                        if (HomesteadManager.tryVanillaPlaceViaUseItemOn(bot, level, placeSpot, st, false)
                            && level.getBlockState(placeSpot).getBlock() instanceof AbstractFurnaceBlock) {
                            bot.swing(InteractionHand.MAIN_HAND, true);
                            bot.getController().getWorldView().onObservedBlockMutated(level, placeSpot);
                            ownedFurnacePos = placeSpot.immutable();
                            furnaceWatchUntilMs = System.currentTimeMillis() + 55_000L;
                            placeClickCooldown = 8;
                            cachedCanCookUntilTick = -1L;
                            if (!bot.getController().getHomesteadManager().isOwnedBlockPos(placeSpot)) {
                                EphemeralBlockTracker.recordPlacedBlock(
                                    level, placeSpot, level.getBlockState(placeSpot),
                                    "temp_cook_furnace", "food_cook_furnace:" + placeSpot.toShortString(),
                                    EphemeralBlockTracker.ReclaimClass.WORKSTATION
                                );
                            }
                            AgentTelemetryProbe.record("PROVISION", "SETUP_FIELD_COOK_FURNACE", 0L, "pos=" + placeSpot.toShortString());
                        }
                    });
                    return true;
                }
            }
        }

        // Tier 3: Wilderness Campfire Setup (when holding >=2 raw meats, <24 cooked nutrition, and logs+coal available)
        if (profile.rawCookableCount() >= 2 && profile.cookedNutritionTotal() < 24 && canSetupWildernessCampfire(level, bot)) {
            BlockPos placeSpot = findWildCampfireSpot(level, bot);
            if (placeSpot != null) {
                int campSlot = ensureCampfireInHotbarOrCraft(bot);
                if (campSlot >= 0) {
                    Vec3 campHitVec = Vec3.atCenterOf(placeSpot.below()).add(0, 0.5, 0);
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "place_campfire_look",
                        () -> gaze.trackPoint(bot, campHitVec, 1.0f, false));
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 64, 2, "place_campfire", true, () -> {
                        if (!GazeController.isLookAligned(bot, campHitVec, 32.0f)) return;
                        bot.getInventory().selected = campSlot;
                        BlockHitResult hit = new BlockHitResult(campHitVec, Direction.UP, placeSpot.below(), false);
                        var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                        if (res.consumesAction() && level.getBlockState(placeSpot).getBlock() instanceof CampfireBlock) {
                            bot.swing(InteractionHand.MAIN_HAND, true);
                            releaseCampfireScope();
                            activeCampfireScopeId = "food_cook:" + placeSpot.toShortString();
                            EphemeralBlockTracker.recordPlacedBlock(
                                level, placeSpot, level.getBlockState(placeSpot),
                                "wild_cook_campfire", activeCampfireScopeId, EphemeralBlockTracker.ReclaimClass.WORKSTATION
                            );
                            activeCampfirePos = placeSpot.immutable();
                            campfireWatchUntilMs = System.currentTimeMillis() + 42_000L;
                            placeClickCooldown = 10;
                            AgentTelemetryProbe.record("PROVISION", "SETUP_WILD_CAMPFIRE", 0L, "pos=" + placeSpot.toShortString());
                        }
                    });
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * KLM-GOMS Single-Slot Paced Furnace Operation (1 discrete slot click per 3-tick beat):
     * Step 1: Collect cooked output (slot 2) -> Step 2: Insert raw food (slot 0) -> Step 3: Load fuel (slot 1).
     */
    private boolean stepOwnedFurnaceOp(
        ServerLevel level, AgentPlayer bot, BlockPos pos, AbstractFurnaceBlockEntity fbe
    ) {
        Inventory inv = bot.getInventory();
        // 1. Collect finished cooked food from result slot (2) if we own this session
        if (pos.equals(ownedFurnacePos) && !fbe.getItem(2).isEmpty()) {
            ItemStack out = fbe.getItem(2).copy();
            String cookedName = BuiltInRegistries.ITEM.getKey(out.getItem()).getPath();
            int count = out.getCount();
            if (inv.add(out)) {
                fbe.setItem(2, ItemStack.EMPTY);
            } else {
                fbe.setItem(2, out);
            }
            fbe.setChanged();
            bot.getController().getHomesteadManager().getBeliefStore().syncOpenedFurnaceBelief(level, pos, fbe);
            AgentTelemetryProbe.record("PROVISION", "FURNACE_COLLECT", 500L,
                "item=" + cookedName + "x" + count + " pos=" + pos.toShortString());
            return true;
        }

        // 2. Insert raw food into input slot (0) if empty or matching
        FoodReserveProfile fresh = analyzeInventory(level, bot);
        if (fresh.rawCookableCount() > 0 && fresh.firstRawSlot() >= 0) {
            ItemStack raw = inv.getItem(fresh.firstRawSlot());
            ItemStack curIn = fbe.getItem(0);
            if (!raw.isEmpty() && (curIn.isEmpty() || (ItemStack.isSameItemSameComponents(curIn, raw) && curIn.getCount() < 8))) {
                int toMove = Math.min(raw.getCount(), 8 - curIn.getCount());
                if (toMove > 0) {
                    if (curIn.isEmpty()) {
                        fbe.setItem(0, raw.copyWithCount(toMove));
                    } else {
                        curIn.grow(toMove);
                    }
                    raw.shrink(toMove);
                    ownedFurnacePos = pos.immutable();
                    furnaceWatchUntilMs = System.currentTimeMillis() + 55_000L;
                    furnaceBelievedPendingCount = fbe.getItem(0).getCount() + fbe.getItem(2).getCount();
                    fbe.setChanged();
                    bot.getController().getHomesteadManager().getBeliefStore().syncOpenedFurnaceBelief(level, pos, fbe);
                    AgentTelemetryProbe.record("PROVISION", "FURNACE_INSERT", 1_000L,
                        "count=" + toMove + " pos=" + pos.toShortString());
                    return true;
                }
            }
        }

        // 3. Top up fuel thermodynamically via unified TechTreePlanner helper (auto-converts logs -> 4x planks!)
        boolean isLit = level.getBlockState(pos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
        ItemStack curInput = fbe.getItem(0);
        if (!curInput.isEmpty()) {
            ItemStack[] slot1Ref = {fbe.getItem(1)};
            int estLitRem = isLit ? 200 : 0;
            TechTreePlanner.FurnaceFuelAssessment fuelRes = TechTreePlanner.prepareAndLoadFurnaceFuel(
                level, bot, curInput.getCount(), slot1Ref, estLitRem
            );
            if (fuelRes.totalInsertedCount() > 0) {
                fbe.setItem(1, slot1Ref[0]);
                fbe.setChanged();
                bot.getController().getHomesteadManager().getBeliefStore().syncOpenedFurnaceBelief(level, pos, fbe);
            }
        }
        return false;
    }

    private boolean tickWildHuntingAndForaging(
        ServerLevel level, AgentPlayer bot, FoodReserveProfile profile,
        MovementExecutor movementExecutor, FallMitigation fallMitigation,
        GazeController gaze, ChannelArbiter arbiter,
        Map<BlockPos, Long> failedForagePositions, BlockPos homeAnchor, long nowMs
    ) {
        // 1. Visual hunt of wild, unclaimed, unfenced ADULT livestock/fish (never slaughters babies, named pets, or pen animals!)
        List<LivingEntity> prey = level.getEntitiesOfClass(
            LivingEntity.class, bot.getBoundingBox().inflate(22.0, 5.0, 22.0),
            e -> e.isAlive()
                && (e instanceof Cow || e instanceof Pig || e instanceof Sheep || e instanceof Chicken
                    || e instanceof Rabbit || e instanceof Cod || e instanceof Salmon)
                && !e.isBaby()
                && !e.hasCustomName()
                && !(e instanceof Sheep sh && sh.isSheared())
                && (!(e instanceof Mob m) || !m.isPersistenceRequired())
                && TacticalBlackboard.canPerceiveEntityVisually(bot, e) > 0
                && !CompatBridge.isInsideAnyClaim(level, e.blockPosition())
                && !isLikelyFencedLivestock(level, bot, e.blockPosition())
        );
        if (!prey.isEmpty()) {
            prey.sort(Comparator.comparingDouble(bot::distanceToSqr));
            LivingEntity target = prey.get(0);
            if (bot.getController().distanceToHitbox(target) <= 3.1) {
                arbiter.submit(ChannelArbiter.Channel.LOOK, 66, 1, "hunt_prey_look",
                    () -> gaze.trackPoint(bot, target.getEyePosition(), 1.0f, false));
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 66, 1, "hunt_prey", false, () -> {
                    bot.getController().selectBestHotbarMeleeWeapon();
                    var combat = bot.getController().getCombatBehavior();
                    if (combat.getAttackCooldownTicks() == 0 && bot.getAttackStrengthScale(0.0f) >= 0.94f) {
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        bot.attack(target);
                        combat.setAttackCooldownTicks(Math.max(4, (int) Math.ceil(bot.getCurrentItemAttackStrengthDelay())));
                        AgentTelemetryProbe.record("PROVISION", "HUNT_STRIKE", 2_000L,
                            "prey=" + target.getType().toShortString() + " reserve=" + profile.effectiveTotalReserveNutrition());
                    }
                });
            } else {
                movementExecutor.tickNavigate(bot, target.blockPosition(), 1.8, true, false, false, 0.88, true, fallMitigation, arbiter);
            }
            return true;
        }

        // 2. Ripe Sweet Berry harvest when reserve is genuinely low (< 20 nutrition)
        failedForagePositions.entrySet().removeIf(e -> e.getValue() < nowMs);
        if (profile.cookedNutritionTotal() < 20) {
            if (forageBerryPos != null) {
                BlockState bs = level.getBlockState(forageBerryPos);
                if (!(bs.getBlock() instanceof SweetBerryBushBlock) || bs.getValue(SweetBerryBushBlock.AGE) < 2) {
                    forageBerryPos = null;
                } else if (--forageBerryTimeout <= 0) {
                    failedForagePositions.put(forageBerryPos.immutable(), nowMs + 45_000L);
                    forageBerryPos = null;
                }
            }
            if (forageBerryPos == null && forageScanCooldown == 0) {
                forageBerryPos = findNearestRipeBerry(level, bot, 16, failedForagePositions);
                if (forageBerryPos != null) forageBerryTimeout = 100;
                else forageScanCooldown = 40;
            }
            if (forageBerryPos != null) {
                if (!CompatBridge.canInteractBlockInClaim(bot, forageBerryPos)) {
                    failedForagePositions.put(forageBerryPos.immutable(), nowMs + 60_000L);
                    forageBerryPos = null;
                    return false;
                }
                if (MovementExecutor.canMineFromEye(level, bot, forageBerryPos, 3.6)) {
                    BlockPos bush = forageBerryPos;
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 66, 1, "forage_berry_look",
                        () -> gaze.trackPoint(bot, Vec3.atCenterOf(bush), 1.0f, false));
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 66, 1, "forage_berry", true, () -> {
                        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(bush), Direction.UP, bush, false);
                        var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        if (!res.consumesAction()) {
                            failedForagePositions.put(bush.immutable(), nowMs + 45_000L);
                        }
                    });
                    forageBerryPos = null;
                } else {
                    BlockPos adj = findSafeAdjacentStand(level, forageBerryPos);
                    if (adj == null) {
                        failedForagePositions.put(forageBerryPos.immutable(), nowMs + 45_000L);
                        forageBerryPos = null;
                    } else {
                        movementExecutor.tickNavigate(bot, adj, 1.4, false, false, false, 0.88, false, fallMitigation, arbiter);
                    }
                }
                return true;
            }
        }

        // 3. Gentle hunting scout patrol around Home when reserves are low
        // If subterranean, navigate back toward the nearest known sky exit via shared CaveTopologyGraph instead of blind horizontal roaming!
        if (huntRoamPos != null) {
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(huntRoamPos)) <= 2.5 || --huntRoamTimeout <= 0) {
                huntRoamPos = null;
            } else {
                boolean underground = bot.getController().getWorldView().isSubterranean(level, bot.blockPosition());
                movementExecutor.tickNavigate(bot, huntRoamPos, 2.0, false, underground, underground, 0.88, true, fallMitigation, arbiter);
                return true;
            }
        } else if (profile.effectiveTotalReserveNutrition() < 20) {
            SubjectiveWorldView wv = bot.getController().getWorldView();
            if (wv.isSubterranean(level, bot.blockPosition())) {
                List<BlockPos> skyRoute = wv.getTopologyGraph().findRouteToNearestSkyAccess(bot.blockPosition(), nowMs);
                if (!skyRoute.isEmpty()) {
                    huntRoamPos = skyRoute.get(0);
                    huntRoamTimeout = 160;
                    movementExecutor.tickNavigate(bot, huntRoamPos, 2.0, false, true, true, 0.88, true, fallMitigation, arbiter);
                    return true;
                }
                return false;
            }
            for (int attempt = 0; attempt < 8; attempt++) {
                double ang = bot.getRandom().nextDouble() * Math.PI * 2.0;
                double r = 14.0 + bot.getRandom().nextDouble() * 18.0;
                int cx = (int) Math.round(bot.getX() + Math.cos(ang) * r);
                int cz = (int) Math.round(bot.getZ() + Math.sin(ang) * r);
                BlockPos cand = new BlockPos(cx, bot.blockPosition().getY(), cz);
                if (cand.distSqr(homeAnchor) > 54.0 * 54.0) continue;
                for (int dy = 4; dy >= -4; dy--) {
                    BlockPos test = cand.offset(0, dy, 0);
                    if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test) && !Pathfinder.isWater(level, test)) {
                        huntRoamPos = test;
                        huntRoamTimeout = 160;
                        movementExecutor.tickNavigate(bot, huntRoamPos, 2.0, false, false, false, 0.88, true, fallMitigation, arbiter);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static boolean isLikelyFencedLivestock(ServerLevel level, AgentPlayer bot, BlockPos pos) {
        if (bot.getController().getWorldView().sampleAnthropicPotential(level, pos) >= 0.48) {
            return true;
        }
        int fenceSides = 0;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            for (int d = 1; d <= 3; d++) {
                BlockState st = level.getBlockState(pos.relative(dir, d));
                if (st.getBlock() instanceof FenceBlock || st.getBlock() instanceof FenceGateBlock || st.getBlock() instanceof WallBlock) {
                    fenceSides++;
                    break;
                }
            }
        }
        return fenceSides >= 2;
    }

    @Nullable
    private BlockPos findUsableLitCampfire(ServerLevel level, AgentPlayer bot, int radius) {
        return bot.getController().getHomesteadManager().getBeliefStore().findUsableWorkstation(
            level, bot, WorldBeliefStore.WorkstationKind.LIT_CAMPFIRE, radius, activeCampfirePos
        );
    }

    @Nullable
    private BlockPos findUsableFurnace(ServerLevel level, AgentPlayer bot, int radius) {
        return bot.getController().getHomesteadManager().getBeliefStore().findUsableWorkstation(
            level, bot, WorldBeliefStore.WorkstationKind.FURNACE_FOOD, radius, ownedFurnacePos
        );
    }

    private boolean isOwnedFurnaceLit(ServerLevel level) {
        return ownedFurnacePos != null
            && level.getBlockState(ownedFurnacePos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
    }

    private static boolean hasSafeFurnaceFuel(Inventory inv) {
        for (int i = 0; i < 36; i++) {
            if (TechTreePlanner.isUsableFurnaceFuel(inv.getItem(i))) return true;
        }
        return false;
    }

    private static boolean canSetupWildernessCampfire(ServerLevel level, AgentPlayer bot) {
        BlockPos bp = bot.blockPosition();
        if (CompatBridge.isInsideAnyClaim(level, bp)) return false;
        if (bot.getController().getWorldView().sampleAnthropicPotential(level, bp) >= 0.35) return false;
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).is(Items.CAMPFIRE)) return true;
        }
        return false;
    }

    private static int ensureCampfireInHotbarOrCraft(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.CAMPFIRE)) return i;
        }
        for (int i = 9; i < 36; i++) {
            if (inv.getItem(i).is(Items.CAMPFIRE)) {
                return swapIntoSpareHotbar(bot, i);
            }
        }
        return -1;
    }

    private static int promoteRawToHotbar(AgentPlayer bot, int rawSlot) {
        if (rawSlot >= 0 && rawSlot < 9) return rawSlot;
        if (rawSlot >= 9 && rawSlot < 36) {
            return swapIntoSpareHotbar(bot, rawSlot);
        }
        return -1;
    }

    private static int swapIntoSpareHotbar(AgentPlayer bot, int backpackSlot) {
        Inventory inv = bot.getInventory();
        int hot = bot.getController().getLoadoutPrep().selectHotbarVictimSlot(bot);
        if (hot < 0 || hot >= 9) hot = 1;
        ItemStack tmp = inv.getItem(hot).copy();
        inv.setItem(hot, inv.getItem(backpackSlot).copy());
        inv.setItem(backpackSlot, tmp);
        return hot;
    }

    @Nullable
    private static BlockPos findWildCampfireSpot(ServerLevel level, AgentPlayer bot) {
        BlockPos origin = bot.blockPosition();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos cand = origin.relative(dir, 2);
            BlockPos below = cand.below();
            if (level.getBlockState(cand).isAir()
                && level.getBlockState(cand.above()).isAir()
                && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)
                && !level.getBlockState(below).is(BlockTags.LEAVES)
                && CompatBridge.canPlaceInClaim(bot, cand)) {
                return cand;
            }
        }
        return null;
    }

    @Nullable
    private static BlockPos findSafeAdjacentStand(ServerLevel level, BlockPos target) {
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos adj = target.relative(dir);
            if (Pathfinder.isStandable(level, adj, false) && !Pathfinder.isHazard(level, adj)) {
                return adj;
            }
        }
        return null;
    }

    @Nullable
    private static BlockPos findNearestRipeBerry(ServerLevel level, AgentPlayer bot, int radius, Map<BlockPos, Long> blacklist) {
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            int wx = ox + dx;
            for (int dz = -radius; dz <= radius; dz++) {
                int wz = oz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int colSkyY = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, wx, wz);
                for (int dy = -3; dy <= 3; dy++) {
                    int wy = oy + dy;
                    if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;
                    mp.set(wx, wy, wz);
                    BlockState st = wv.getBelievedState(level, mp);
                    if (st.getBlock() instanceof SweetBerryBushBlock && st.getValue(SweetBerryBushBlock.AGE) >= 2) {
                        if (blacklist.containsKey(mp)) continue;
                        double d = mp.distSqr(origin);
                        if (d < bestDist && findSafeAdjacentStand(level, mp) != null) {
                            bestDist = d;
                            best = mp.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }
}
