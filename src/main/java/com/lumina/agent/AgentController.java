package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.IronGolem;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.Rabbit;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.SmithingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v2.0 20Hz Hybrid Reactive-Deliberative Controller (Utility AI Scorer + Behavior Subtrees).
 * Reads concurrent goals & weights from AgentBlackboard every tick and seamlessly blends:
 *   EAT_FOOD / FLEE (survival) / BLOCK_TASK / PILLAR_SUBTREE / COMBAT / GOTO / FOLLOW / IDLE
 * without waiting on LLM round-trips.
 */
public final class AgentController {
    public enum ActiveBehavior {
        IDLE,
        EAT_FOOD,
        FLEE,
        PILLAR_UP,
        BREAK_BLOCK,
        PLACE_BLOCK,
        INTERACT_BLOCK,
        COMBAT,
        SEEK_LOS,
        SEARCH_AREA,
        GOTO,
        FOLLOW,
        PICKUP_ITEM,
        FORAGE_FOOD
    }

    public enum BlockTaskType {
        NONE,
        BREAK_BLOCK,
        PLACE_BLOCK,
        INTERACT_BLOCK,
        PILLAR_UP
    }

    private final AgentPlayer bot;
    private final AgentBlackboard bb = new AgentBlackboard();
    private final GoalContractManager goalContracts = new GoalContractManager();
    private final WeaponArsenal arsenal = new WeaponArsenal();
    private final TacticalBlackboard tacticalBlackboard = new TacticalBlackboard();
    private final TacticalCombatSystem tacticalCombat = new TacticalCombatSystem();
    private final ChannelArbiter arbiter = new ChannelArbiter();
    private final CombatBehavior combat;
    private ActiveBehavior activeBehavior = ActiveBehavior.IDLE;

    private int senseCooldown = 0;

    // Distant foraging roam + return-home state
    @Nullable private BlockPos forageRoamPos = null;
    private int forageRoamTimeout = 0;
    private int forageBerryTimeout = 0;
    private final Map<BlockPos, Long> failedForagePositions = new ConcurrentHashMap<>();
    private boolean needReturnHomeAfterForage = false;
    @Nullable private BlockPos returnHomePos = null;
    private int returnHomeTimeout = 0;

    // Combat runtime moved into CombatBehavior + TacticalBlackboard (single source of truth)
    private int offhandCheckCooldown = 0;

    // Decision-collapse hysteresis state (prevents FOLLOW <-> PICKUP_ITEM twitching!)
    @Nullable private UUID committedPickupUuid = null;
    private long pickupCommitUntilMs = 0L;
    private boolean followEngaged = false;

    // Non-urgent idle empty-bucket water refill state
    @Nullable private BlockPos bucketRefillWaterPos = null;
    private int bucketRefillTimeout = 0;
    private int bucketRefillCooldown = 0;

    // Low-priority forage food state (strictly below FLEE / COMBAT)
    @Nullable private BlockPos forageBerryPos = null;
    private int forageScanCooldown = 0;
    private long lastHungryNotifyMs = 0L;
    private int recentCombatTicks = 0;
    private long lastPvpSupplyNotifyMs = 0L;

    // Lateral unwedge state when stuck against dock overhangs / pillars / water corners
    private int unwedgeTicks = 0;
    private Vec3 unwedgeDir = Vec3.ZERO;

    // Fair blind search patrol state
    @Nullable private BlockPos currentSearchWaypoint = null;
    private int searchWaypointTimeout = 0;

    // Active atomic block/pillar task
    private BlockTaskType blockTask = BlockTaskType.NONE;
    @Nullable private BlockPos blockTaskPos;
    @Nullable private String blockTaskItem;
    private String blockTaskReason = "";
    private int pillarRemaining = 0;
    private int pillarCooldown = 0;
    @Nullable private BlockPos pillarTargetPos = null;
    private int pillarAirTicks = 0;
    private int pillarWaitTicks = 0;

    // Navigation state
    private List<Pathfinder.PathStep> currentPath = Collections.emptyList();
    private int pathIndex = 0;
    private int repathCooldown = 0;
    @Nullable private BlockPos lastPathGoal = null;
    private Vec3 lastCheckPos = Vec3.ZERO;
    private int stuckTicks = 0;
    private int recoveryAttempts = 0;
    private final Map<BlockPos, Long> failedWaypoints = new ConcurrentHashMap<>();
    @Nullable private BlockPos mlgWaterPickupPos = null;
    private int mlgWaterPickupDelay = 0;

    // Universal Movement & Water-Spin Watchdog (catches spinning/wedging across ALL mobile behaviors!)
    private Vec3 watchdogAnchorPos = Vec3.ZERO;
    private int watchdogTicks = 0;
    private int watchdogStrikeCount = 0;
    @Nullable private BlockPos waterEscapeShorePos = null;
    private int waterEscapeTicks = 0;

    // Combat notification cooldown (beliefs live solely in TacticalBlackboard)
    private final Map<UUID, Long> lastDamageNotifyMs = new ConcurrentHashMap<>();
    private int pickupCooldown = 0;
    private int invOrganizeCooldown = 0;
    @Nullable private String lastFollowDimension = null;
    private boolean portalHintSentForCurrentDim = false;
    private Vec3 lastIdleAnchorPos = Vec3.ZERO;
    private boolean hasIdleAnchor = false;
    private long lastPassiveMoveEmitMs = 0;
    private int recentActiveTicks = 0; // Grace window after combat/strafe/respawn so residual momentum isn't misread as a push!
    // Generalized two-stage passive-displacement tracker (report only on damage or high return-path cost)
    @Nullable private Vec3 pendingPassiveOrigin = null;
    private long pendingPassiveAtMs = 0L;
    private double pendingPassiveDist = 0.0;
    private String pendingPassiveCause = "";
    private static final long PASSIVE_DAMAGE_WINDOW_MS = 4_000L;
    private static final long PASSIVE_EMIT_COOLDOWN_MS = 20_000L;

    public void resetIdleAnchor() {
        hasIdleAnchor = false;
        recentActiveTicks = 35;
    }
    private int idleLookCooldown = 0;
    private float idleTargetYaw = 0.0f;
    private float idleTargetPitch = 0.0f;
    private boolean waitingForElevatedTarget = false;

    // Idle wandering state (Elastic Home-Residency Wander + sliding-window novelty & man-made block density drift)
    @Nullable private BlockPos homeAnchor = null;
    @Nullable private BlockPos wanderPos = null;
    @Nullable private UUID wanderFriendUuid = null;
    private int wanderCooldown = 80;
    private int wanderTimeout = 0;
    private double homeTimeRatio = 0.85; // EMA of time spent within 8 blocks of homeAnchor (0.0..1.0)
    private final Map<Long, Long> visitedSectors = new ConcurrentHashMap<>();
    private static final long VISIT_WINDOW_MS = 600_000L; // 10-minute sliding window
    private int visitRecordCooldown = 0;
    private int anchorDriftCooldown = 600; // ~30-50s between interest-center drifts

    // Universal task efficiency monitor (elapsed vs effective progress ticks)
    private ActiveBehavior trackedTaskBehavior = ActiveBehavior.IDLE;
    private int taskElapsedTicks = 0;
    private int taskEffectiveTicks = 0;
    private double lastTaskTargetDist = Double.MAX_VALUE;

    // Player evasion & high-speed movement detector
    private double lastTrackedPlayerDist = -1.0;
    private Vec3 lastTrackedPlayerPos = Vec3.ZERO;
    private int playerRecedingTicks = 0;
    private long lastEvasionNotifyMs = 0;

    // Bounded underground cave dig-down state
    private int caveDigCooldown = 0;
    private int caveDigBudget = 0;
    private static final Set<Block> NATURAL_DIGGABLE_TERRAIN = Set.of(
        Blocks.STONE, Blocks.DEEPSLATE, Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.COARSE_DIRT,
        Blocks.GRAVEL, Blocks.SAND, Blocks.RED_SAND, Blocks.ANDESITE, Blocks.DIORITE,
        Blocks.GRANITE, Blocks.TUFF, Blocks.CLAY, Blocks.NETHERRACK, Blocks.CALCITE, Blocks.SNOW_BLOCK
    );

    public AgentController(AgentPlayer bot) {
        this.bot = bot;
        this.combat = new CombatBehavior(this, bot);
    }

    public WeaponArsenal getArsenal() {
        return arsenal;
    }

    public ChannelArbiter getArbiter() {
        return arbiter;
    }

    public void markRecentCombat() {
        this.recentCombatTicks = 200;
    }

    public Vec3 computePathLookaheadDir(BlockPos goal) {
        if (currentPath.isEmpty() || lastPathGoal == null || lastPathGoal.distSqr(goal) > 9) {
            boolean allowFly = bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE && bot.getAbilities().flying;
            Pathfinder.Capabilities caps = new Pathfinder.Capabilities(
                allowFly, bb.allowHelperBlocks, countSolidBlocksInHotbar() > 0,
                InventoryManager.findWaterBucketInHotbar(bot.getInventory()) >= 0,
                InventoryManager.findBoatInHotbar(bot.getInventory()) >= 0,
                bot.getHealth(), Math.max(4.0f, bb.acceptableHpAfterFall - 2.0f),
                hasBlockLineOfSight(goal)
            );
            currentPath = Pathfinder.findPath(bot.serverLevel(), bot.getX(), bot.getY(), bot.getZ(), goal, 1.5, caps, failedWaypoints.keySet());
            pathIndex = 0;
            lastPathGoal = goal;
            repathCooldown = 12;
        }
        if (currentPath.isEmpty()) {
            Vec3 toG = Vec3.atBottomCenterOf(goal).subtract(bot.position());
            return toG.horizontalDistanceSqr() > 0.04 ? new Vec3(toG.x, 0.0, toG.z).normalize() : Vec3.ZERO;
        }
        // Advance past waypoints already reached, then aim 3-4 steps ahead for smooth Path-Guided steering
        while (pathIndex < currentPath.size() - 1
            && Vec3.atBottomCenterOf(currentPath.get(pathIndex).pos()).distanceToSqr(bot.position()) < 1.2) {
            pathIndex++;
        }
        int lookIdx = Math.min(currentPath.size() - 1, pathIndex + 3);
        Vec3 wp = Vec3.atBottomCenterOf(currentPath.get(lookIdx).pos());
        Vec3 delta = wp.subtract(bot.position());
        return delta.horizontalDistanceSqr() > 0.04 ? new Vec3(delta.x, 0.0, delta.z).normalize() : Vec3.ZERO;
    }

    public AgentBlackboard getBlackboard() {
        return bb;
    }

    public GoalContractManager getGoalContracts() {
        return goalContracts;
    }

    public void facePosition(Vec3 pos) {
        lookAt(pos);
    }

    public ActiveBehavior getActiveBehavior() {
        return activeBehavior;
    }

    public String getGoalName() {
        return activeBehavior.name();
    }

    public boolean isPosOnCurrentPath(BlockPos pos) {
        if (currentPath.isEmpty()) return false;
        int end = Math.min(currentPath.size(), pathIndex + 8);
        for (int i = pathIndex; i < end; i++) {
            if (currentPath.get(i).pos().equals(pos)) return true;
        }
        return false;
    }

    public void onExternalPathDisrupted() {
        resetPath();
    }

    public void registerIndirectThreat(UUID playerUuid) {
        tacticalBlackboard.markIndirectHostile(bot, playerUuid);
    }

    public void onPlayerInteracted(String playerName) {
        if (playerName == null || playerName.isBlank()) return;
        bb.primaryIntent = AgentBlackboard.PrimaryIntent.INTERACT_WITH_PLAYER;
        bb.interactPlayerName = playerName;
        bb.lastInteractMs = System.currentTimeMillis();
        playerRecedingTicks = 0;
    }

    /**
     * Generalized item use primitive with count support (1..4) and clear food-full feedback.
     * Supports spawn eggs, bone meal, campfire cooking, buckets, potions, ender pearls, boats, etc.
     */
    public String useItemByKeyword(String itemQuery, @Nullable BlockPos targetPos, int count) {
        int slot = InventoryManager.selectItemByKeyword(bot, itemQuery);
        if (slot < 0) return "item_not_found:" + itemQuery;

        int repeat = Math.max(1, Math.min(count, 4));
        ServerLevel level = bot.serverLevel();
        ItemStack stack = bot.getMainHandItem();

        // Direct eating when no block target is specified and item is edible food
        if (targetPos == null && stack.has(DataComponents.FOOD)) {
            if (bot.getFoodData().getFoodLevel() >= 20 && bot.getHealth() >= bot.getMaxHealth()) {
                return "already_full_food";
            }
            var props = stack.get(DataComponents.FOOD);
            if (props != null) {
                int eaten = 0;
                for (int i = 0; i < repeat && !stack.isEmpty(); i++) {
                    if (bot.getFoodData().getFoodLevel() >= 20 && bot.getHealth() >= bot.getMaxHealth()) break;
                    bot.getFoodData().eat(props);
                    if (bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL) {
                        stack.shrink(1);
                    }
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    eaten++;
                }
                return eaten > 0 ? "ate_x" + eaten : "already_full_food";
            }
        }

        if (targetPos != null) {
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(targetPos)) > 4.8) {
                setGoto(targetPos, 2.6, "approach_use_item");
                return "approaching_target:" + targetPos.toShortString();
            }
            lookAt(Vec3.atCenterOf(targetPos));
            int used = 0;
            for (int i = 0; i < repeat && !bot.getMainHandItem().isEmpty(); i++) {
                bot.swing(InteractionHand.MAIN_HAND, true);
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(targetPos).add(0, 0.5, 0), Direction.UP, targetPos, false);
                var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                if (res.consumesAction()) {
                    used++;
                } else {
                    break;
                }
            }
            return used > 0 ? "used_on_block_x" + used : "use_on_block_no_effect";
        }

        // Air or front-ground use (spawn eggs, boats, ender pearls, potions)
        BlockPos frontGround = bot.blockPosition().relative(bot.getDirection()).below();
        lookAt(Vec3.atCenterOf(frontGround.above()));
        int used = 0;
        for (int i = 0; i < repeat && !bot.getMainHandItem().isEmpty(); i++) {
            bot.swing(InteractionHand.MAIN_HAND, true);
            BlockHitResult frontHit = new BlockHitResult(Vec3.atCenterOf(frontGround).add(0, 0.5, 0), Direction.UP, frontGround, false);
            var onRes = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, frontHit);
            if (onRes.consumesAction()) {
                used++;
                continue;
            }
            var airRes = bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
            if (airRes.consumesAction()) {
                used++;
            } else {
                break;
            }
        }
        return used > 0 ? "used_x" + used : "use_failed:" + itemQuery;
    }

    public void stopAll(String reason) {
        bb.clearMovementGoals();
        bb.huntMode = AgentBlackboard.HuntMode.RETALIATE_ONLY;
        bb.huntTypes.clear();
        tacticalBlackboard.clearAllHostility();
        tacticalBlackboard.perceptionQueue.clear();
        combat.reset();
        arbiter.reset();
        failedWaypoints.clear();
        lastDamageNotifyMs.clear();
        currentSearchWaypoint = null;
        goalContracts.clearAll();
        clearBlockTask();
        activeBehavior = ActiveBehavior.IDLE;
        resetPath();
        clearInputs();
    }

    public void forgiveEntity(@Nullable UUID uuid) {
        if (uuid == null) {
            tacticalBlackboard.clearAllHostility();
            bb.explicitAttackUuid = null;
            combat.clearActiveCombat();
            return;
        }
        tacticalBlackboard.calmPlayer(uuid);
        if (uuid.equals(bb.explicitAttackUuid)) bb.explicitAttackUuid = null;
        if (uuid.equals(combat.getActiveCombatUuid())) combat.clearActiveCombat();
    }

    public void setGoto(BlockPos pos, double closeEnough, String reason) {
        if (bot.isPassenger()) bot.stopRiding();
        // Explicit independent destination automatically cancels prior FOLLOW & suppresses soft-follow!
        bb.followTargetName = null;
        bb.followTargetUuid = null;
        bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 60_000L;
        bb.primaryIntent = AgentBlackboard.PrimaryIntent.EXECUTE_TASK;
        bb.gotoPos = pos;
        bb.gotoTolerance = Math.max(1.2, closeEnough);
        bb.gotoReason = reason != null ? reason : "goto";
        resetPath();
    }

    public void setFollow(UUID entityUuid, @Nullable String entityName, double distance, String reason) {
        if (bot.isPassenger() && !(bot.getVehicle() instanceof AbstractBoat)) bot.stopRiding();
        // Following someone implicitly forgives them so we don't keep attacking the person we're following
        forgiveEntity(entityUuid);
        bb.followTargetUuid = entityUuid;
        bb.followTargetName = entityName;
        bb.followDistance = Math.max(1.8, distance);
        portalHintSentForCurrentDim = false;
        resetPath();
    }

    public void setAttack(UUID entityUuid, String reason) {
        if (bot.isPassenger()) bot.stopRiding();
        bb.explicitAttackUuid = entityUuid;
        Entity e = bot.serverLevel().getEntity(entityUuid);
        if (e instanceof LivingEntity le) {
            tacticalBlackboard.markExplicitHostile(bot, le);
        }
        resetPath();
        selectBestWeapon();
    }

    public void setBreakBlock(BlockPos pos, String reason) {
        this.blockTask = BlockTaskType.BREAK_BLOCK;
        this.blockTaskPos = pos;
        this.blockTaskReason = reason != null ? reason : "break_block";
        resetPath();
    }

    public void setPlaceBlock(BlockPos pos, @Nullable String itemId, String reason) {
        this.blockTask = BlockTaskType.PLACE_BLOCK;
        this.blockTaskPos = pos;
        this.blockTaskItem = itemId;
        this.blockTaskReason = reason != null ? reason : "place_block";
        resetPath();
    }

    public void setInteractBlock(BlockPos pos, String reason) {
        this.blockTask = BlockTaskType.INTERACT_BLOCK;
        this.blockTaskPos = pos;
        this.blockTaskReason = reason != null ? reason : "interact_block";
        resetPath();
    }

    public void setPillarUp(int height, @Nullable String itemId, String reason) {
        if (bot.isPassenger()) bot.stopRiding();
        this.blockTask = BlockTaskType.PILLAR_UP;
        this.pillarRemaining = Math.max(1, Math.min(height, 16));
        this.blockTaskItem = itemId;
        this.blockTaskReason = reason != null ? reason : "pillar_up";
        this.pillarCooldown = 0;
        this.pillarTargetPos = null;
        this.pillarAirTicks = 0;
        clearInputs();
    }

    public boolean rideEntity(Entity vehicle) {
        if (vehicle == null || !vehicle.isAlive()) return false;
        bb.gotoPos = null;
        return bot.startRiding(vehicle, true);
    }

    public void dismount() {
        if (bot.isPassenger()) {
            bot.stopRiding();
        }
    }

    /**
     * Called synchronously when Deepseek takes real damage.
     * Registers threat for 20Hz Utility AI; returns true only if the event is significant enough to wake the LLM.
     */
    public boolean onDamaged(@Nullable Entity attacker, String damageType, float amount) {
        long now = System.currentTimeMillis();
        // If a low-cost passive displacement happened recently and caused real damage within 4s, escalate to LLM now!
        if (pendingPassiveOrigin != null && (now - pendingPassiveAtMs) <= PASSIVE_DAMAGE_WINDOW_MS
            && (now - lastPassiveMoveEmitMs) > PASSIVE_EMIT_COOLDOWN_MS) {
            lastPassiveMoveEmitMs = now;
            String cause = pendingPassiveCause;
            double dist = pendingPassiveDist;
            pendingPassiveOrigin = null;
            BridgeServer.emitActionEvent(bot, "passive_move",
                String.format("被动位移 %.1f 格（原因:%s）后短时间内受到伤害（类型:%s, %.1f 点），现位于 (%d,%d,%d)，请判断干扰来源并决策",
                    dist, cause, damageType, amount,
                    bot.blockPosition().getX(), bot.blockPosition().getY(), bot.blockPosition().getZ()));
        }
        if (attacker instanceof LivingEntity living && living != bot) {
            var existing = tacticalBlackboard.getBelief(living.getUUID());
            boolean isExplicitDuel = living.getUUID().equals(bb.explicitAttackUuid) || (existing != null && existing.isHostile());
            tacticalBlackboard.onDamagedBy(bot, living, amount, isExplicitDuel);
            boolean isPlayer = living instanceof ServerPlayer;
            boolean criticalHp = bot.getHealth() <= bb.retreatHp;
            Long prev = lastDamageNotifyMs.get(living.getUUID());
            boolean cooledDown = (prev == null || now - prev > 8_000L);
            if (cooledDown && (isPlayer || criticalHp || prev == null || now - prev > 12_000L)) {
                lastDamageNotifyMs.put(living.getUUID(), now);
                return true;
            }
            return false;
        }
        // Environmental damage (lava/fall/void): notify only if critical HP
        return bot.getHealth() <= bb.retreatHp;
    }

    public void tick() {
        clearInputs();
        arbiter.beginTick();
        pruneOldThreats();
        if (pendingPassiveOrigin != null && (System.currentTimeMillis() - pendingPassiveAtMs) > PASSIVE_DAMAGE_WINDOW_MS) {
            pendingPassiveOrigin = null;
        }

        if (++senseCooldown >= 2) {
            senseCooldown = 0;
            tacticalBlackboard.tickSense(bot, bb.explicitAttackUuid, bb.huntMode, bb.huntTypes);
        } else {
            tacticalBlackboard.perceptionQueue.drainReady(System.currentTimeMillis());
        }
        // Apply brief lateral sidestep pulse on accidental friendly-fire tap (no instant grudge!)
        Vec3 ffPulse = tacticalBlackboard.consumeSidestepPulse();
        if (ffPulse.horizontalDistanceSqr() > 0.01 && activeBehavior == ActiveBehavior.IDLE) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 30, 0, "ff_sidestep",
                () -> moveAlongWorldVector(ffPulse, false, false));
        }

        // If we finished foraging far away and now have food, queue a smooth return to homeAnchor!
        if (needReturnHomeAfterForage && hasAnyFoodInInventory()) {
            needReturnHomeAfterForage = false;
            forageRoamPos = null;
            if (homeAnchor != null && bot.blockPosition().distSqr(homeAnchor) > 100.0) {
                returnHomePos = homeAnchor;
                returnHomeTimeout = 240; // ~12s return window
            }
        }

        if (++pickupCooldown >= 5) {
            pickupCooldown = 0;
            pickupNearbyItems();
        }
        if (++invOrganizeCooldown >= 40) {
            invOrganizeCooldown = 0;
            InventoryManager.organize(bot);
            InventoryManager.pruneDroppedCache();
        }
        if (++offhandCheckCooldown >= 10) {
            offhandCheckCooldown = 0;
            TacticalCombatSystem.manageOffhand(bot);
        }
        combat.tickTimers();
        if (caveDigCooldown > 0) caveDigCooldown--;
        if (bucketRefillCooldown > 0) bucketRefillCooldown--;
        if (forageScanCooldown > 0) forageScanCooldown--;
        if (recentCombatTicks > 0) recentCombatTicks--;

        // Execute brief water-shore escape if Universal Watchdog caught us spinning in water!
        if (waterEscapeTicks > 0 && waterEscapeShorePos != null) {
            waterEscapeTicks--;
            if (!bot.isInWater() || bot.position().distanceTo(Vec3.atBottomCenterOf(waterEscapeShorePos)) <= 1.6) {
                waterEscapeTicks = 0;
                waterEscapeShorePos = null;
            } else {
                moveDirectlyToward(Vec3.atBottomCenterOf(waterEscapeShorePos));
                bot.setJumping(true);
                return;
            }
        }

        // Execute brief lateral unwedge maneuver to back out from under dock overhangs / water pillars
        if (unwedgeTicks > 0) {
            unwedgeTicks--;
            moveDirectlyToward(bot.position().add(unwedgeDir.scale(3.0)));
            if (bot.isInWater()) bot.setJumping(true);
            return;
        }
        if (homeAnchor == null) homeAnchor = bot.blockPosition();

        // Record 8x8 coarse visited sector every 20 ticks for sliding-window novelty drift
        if (++visitRecordCooldown >= 20) {
            visitRecordCooldown = 0;
            long nowVisit = System.currentTimeMillis();
            visitedSectors.put(packSectorXZ(bot.blockPosition().getX(), bot.blockPosition().getZ()), nowVisit);
            visitedSectors.entrySet().removeIf(e -> (nowVisit - e.getValue()) > VISIT_WINDOW_MS);
        }

        // Update Elastic Home-Residency EMA (core zone = within 8 blocks of homeAnchor)
        boolean inHomeCore = bot.blockPosition().distSqr(homeAnchor) <= 64.0;
        homeTimeRatio = homeTimeRatio * 0.996 + (inHomeCore ? 0.004 : 0.0);

        // Expire INTERACT_WITH_PLAYER primary intent smoothly after 75s of silence
        if (bb.primaryIntent == AgentBlackboard.PrimaryIntent.INTERACT_WITH_PLAYER
            && System.currentTimeMillis() - bb.lastInteractMs > 75_000L
            && bb.followTargetName == null) {
            bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
            bb.interactPlayerName = null;
        }

        // Detect follow-target dimension switch -> emit 1-turn portal location hint
        checkFollowDimensionSwitch();

        // 20Hz Goal Contract Condition Watcher (0 token cost!)
        goalContracts.tick(bot);

        // 20Hz MLG Fall Catcher (water bucket / boat / nearby vehicle) + water scoop-back
        tickMlgFallCatcher();

        // === System 1 Zero-Token ReflexChain (Priority 1: Drowning Air Breath, Priority 2: Lava/Fire Escape) ===
        // Temporarily overrides MOVEMENT/HAND without cancelling active background tasks (resumes automatically once safe)
        if (tickSurvivalReflexChain()) {
            return;
        }

        if (bot.isInWater() && !bot.isPassenger()) {
            bot.setJumping(true);
        }

        // If riding a boat with an active goto/follow destination, drive the boat!
        if (bot.getVehicle() instanceof AbstractBoat boat) {
            BlockPos waterDest = bb.gotoPos;
            if (waterDest == null) {
                Entity ft = resolveFollowTarget();
                if (ft != null && ft.level() == bot.level() && bot.distanceTo(ft) > bb.followDistance) {
                    waterDest = ft.blockPosition();
                }
            }
            if (waterDest != null) {
                tickBoatDrive(boat, waterDest);
                return;
            }
        }

        // If riding a non-boat vehicle and no movement/combat override is active, stay relaxed
        if (bot.isPassenger() && bb.gotoPos == null && bb.explicitAttackUuid == null && blockTask == BlockTaskType.NONE) {
            activeBehavior = ActiveBehavior.IDLE;
            return;
        }

        // === 20Hz Multi-Channel Arbitration Controller ===
        Entity followTarget = resolveFollowTarget();
        LivingEntity bestCombatTarget = combat.selectBestCombatTarget(followTarget);
        LivingEntity swellingCreeper = combat.findImminentExplosive();
        boolean survivalMode = bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;

        double bestScore = 5.0; // IDLE baseline
        ActiveBehavior chosen = ActiveBehavior.IDLE;

        // 0. Urgent explosive kiting (highest priority -> submits MOVE/LOOK/OFFHAND concurrently)
        boolean urgentFlee = false;
        LivingEntity fleeThreat = null;
        if (survivalMode && swellingCreeper != null) {
            double kiteScore = 98.0 * bb.wSurvival;
            if (kiteScore > bestScore) {
                bestScore = kiteScore;
                chosen = ActiveBehavior.FLEE;
                urgentFlee = true;
                fleeThreat = swellingCreeper;
            }
        }

        // 1. Concurrent Auto-Eat on MAINHAND channel (no longer blocks strafing/cover/glancing!)
        int bestFoodSlot = findEdibleSlot();
        boolean wantEat = false;
        boolean urgentEat = false;
        if (survivalMode && combat.getEatCooldown() == 0 && bestFoodSlot >= 0) {
            ItemStack foodStack = bot.getInventory().getItem(bestFoodSlot);
            var foodProps = foodStack.get(DataComponents.FOOD);
            int nutrition = foodProps != null ? foodProps.nutrition() : 0;
            boolean inActiveFight = bestCombatTarget != null && bot.distanceTo(bestCombatTarget) < 14.0;
            if (inActiveFight) {
                // In combat, eat nutritious food (nutrition >= 4) concurrently while kiting via MOVE channel!
                wantEat = nutrition >= 4 && (bot.getHealth() <= 11.5f || bot.getFoodData().getFoodLevel() <= 6);
                urgentEat = bot.getHealth() <= bb.retreatHp;
            } else {
                wantEat = (bot.getHealth() < 16.0f || bot.getFoodData().getFoodLevel() < 14);
                urgentEat = bot.getHealth() <= bb.retreatHp;
            }
            if (wantEat) {
                combat.submitEatFood(arbiter, bestFoodSlot, bestCombatTarget, urgentEat);
                double eatScore = (urgentEat ? 88.0 : 66.0) * bb.wSurvival;
                if (eatScore > bestScore && !inActiveFight) {
                    bestScore = eatScore;
                    chosen = ActiveBehavior.EAT_FOOD;
                }
            }
        }
        if (!wantEat && combat.isEating()) {
            combat.cancelEating();
        }

        // 2. Survival Flee (low HP + nearby threat)
        if (survivalMode && bot.getHealth() <= bb.retreatHp && bestCombatTarget != null && bot.distanceTo(bestCombatTarget) < 11.0) {
            double fleeScore = 92.0 * bb.wSurvival;
            if (fleeScore > bestScore) {
                bestScore = fleeScore;
                chosen = ActiveBehavior.FLEE;
                urgentFlee = true;
                fleeThreat = bestCombatTarget;
            }
        }

        // 3. Explicit Block / Pillar Task
        if (blockTask != BlockTaskType.NONE) {
            double taskScore = (blockTask == BlockTaskType.PILLAR_UP) ? 94.0 : (82.0 * bb.wTask);
            if (taskScore > bestScore) {
                bestScore = taskScore;
                chosen = switch (blockTask) {
                    case PILLAR_UP -> ActiveBehavior.PILLAR_UP;
                    case BREAK_BLOCK -> ActiveBehavior.BREAK_BLOCK;
                    case PLACE_BLOCK -> ActiveBehavior.PLACE_BLOCK;
                    case INTERACT_BLOCK -> ActiveBehavior.INTERACT_BLOCK;
                    default -> ActiveBehavior.IDLE;
                };
            }
        }

        // 4. Combat (visible target) OR 4b. SEEK_LOS (strictly from TacticalBlackboard phantom beliefs!)
        TacticalBlackboard.EntityBelief seekBelief = bestCombatTarget == null ? combat.findBestSeekLosBelief() : null;
        if (bestCombatTarget != null) {
            double dist = bot.distanceTo(bestCombatTarget);
            double absDy = Math.abs(bestCombatTarget.getY() - bot.getY());
            boolean canSee = bot.hasLineOfSight(bestCombatTarget);
            boolean isExplicit = bestCombatTarget.getUUID().equals(bb.explicitAttackUuid);
            var cbBelief = tacticalBlackboard.getBelief(bestCombatTarget.getUUID());
            boolean isThreat = cbBelief != null && cbBelief.isHostile();
            double base = isExplicit ? 80.0 : (isThreat ? 75.0 : 62.0);
            double proximityBonus = Math.max(0.0, (16.0 - dist) * 0.8);
            double verticalPenalty = absDy > 2.5 ? (absDy - 2.5) * 9.0 : 0.0;
            double losMultiplier = (!canSee && !isExplicit) ? 0.5 : 1.0;
            double combatScore = Math.max(0.0, (base + proximityBonus - verticalPenalty) * losMultiplier) * bb.wCombat;
            if (combatScore > bestScore) {
                bestScore = combatScore;
                chosen = ActiveBehavior.COMBAT;
            }
        } else if (seekBelief != null) {
            double confidence = seekBelief.confidence(System.currentTimeMillis());
            double urgency = seekBelief.highUrgency ? 1.0 : 0.72;
            double seekLosScore = 64.0 * confidence * urgency * bb.wCombat;
            if (seekLosScore > bestScore) {
                bestScore = seekLosScore;
                chosen = ActiveBehavior.SEEK_LOS;
            }
        } else if (combat.getActiveCombatUuid() != null) {
            combat.clearActiveCombat();
            if (bb.explicitAttackUuid != null) {
                bb.explicitAttackUuid = null;
                BridgeServer.emitActionEvent(bot, "combat_end", "Combat target defeated or gone");
            }
        }

        // 5. Explicit Goto
        if (bb.gotoPos != null) {
            double gotoScore = 58.0 * bb.wTask;
            if (gotoScore > bestScore) {
                bestScore = gotoScore;
                chosen = ActiveBehavior.GOTO;
            }
        }

        // 5b. Fair Blind Area Search (Hide-and-Seek / Patrol without wallhack!)
        if (bb.searchActive) {
            double searchScore = 56.0 * bb.wTask;
            if (searchScore > bestScore) {
                bestScore = searchScore;
                chosen = ActiveBehavior.SEARCH_AREA;
            }
        }

        // 5c. Low-priority Forage Food (when hungry/injured & completely out of food; strictly below FLEE/COMBAT/GOTO!)
        if (survivalMode && recentCombatTicks == 0 && !hasAnyFoodInInventory()
            && (bot.getFoodData().getFoodLevel() <= 12 || bot.getHealth() < 14.0f)) {
            double forageScore = (bot.getFoodData().getFoodLevel() <= 6) ? 48.0 : 38.0;
            if (forageScore > bestScore) {
                bestScore = forageScore;
                chosen = ActiveBehavior.FORAGE_FOOD;
            }
        }

        // 6. Follow Target OR Gentle Primary-Intent Companion Follow
        // Dynamically widen follow tolerance when standing on narrow footholds (pillars/ledges/bridges)
        Entity effectiveFollow = followTarget;
        boolean softCompanionFollow = false;
        if (effectiveFollow == null && bb.primaryIntent == AgentBlackboard.PrimaryIntent.INTERACT_WITH_PLAYER
            && bb.interactPlayerName != null
            && System.currentTimeMillis() > bb.suppressSoftFollowUntilMs) {
            ServerPlayer partner = bot.getServer().getPlayerList().getPlayerByName(bb.interactPlayerName);
            if (partner != null && partner.isAlive() && partner.level() == bot.level()) {
                effectiveFollow = partner;
                softCompanionFollow = true;
            }
        }
        if (effectiveFollow != null && effectiveFollow.level() == bot.level()) {
            // Check if player is intentionally speeding away / retreating far -> stop chasing cleanly!
            if (checkPlayerEvasionOrHighSpeed(effectiveFollow)) {
                effectiveFollow = null;
            }
        }
        double followDist = Double.MAX_VALUE;
        double followSafeTolerance = 2.8;
        if (effectiveFollow != null && effectiveFollow.level() == bot.level()) {
            followDist = bot.distanceTo(effectiveFollow);
            followSafeTolerance = softCompanionFollow ? Math.max(6.5, computeDynamicFollowDistance()) : computeDynamicFollowDistance();
            // Follow hysteresis: enter at tolerance + 0.6, exit at tolerance - 0.5 (prevents boundary oscillation!)
            if (followEngaged) {
                if (followDist <= Math.max(1.5, followSafeTolerance - 0.5)) {
                    followEngaged = false;
                }
            } else {
                if (followDist > followSafeTolerance + 0.6) {
                    followEngaged = true;
                }
            }
            if (followEngaged && (!softCompanionFollow || followDist < 24.0)) {
                double base = softCompanionFollow ? 32.0 : 42.0;
                double followScore = Math.min(70.0, base + Math.max(0.0, followDist - followSafeTolerance) * 2.2) * bb.wFollow;
                if (followScore > bestScore) {
                    bestScore = followScore;
                    chosen = ActiveBehavior.FOLLOW;
                }
            }
        } else {
            followEngaged = false;
        }

        // 7. Committed Dropped-Item Pickup (Decision Collapse: lock onto item for up to 2.5s so FOLLOW/PICKUP never twitch!)
        ItemEntity committedItem = resolveCommittedPickupItem(followDist, followSafeTolerance);
        if (committedItem != null && !bot.isPassenger()) {
            double pickupScore = 47.0;
            if (pickupScore > bestScore) {
                bestScore = pickupScore;
                chosen = ActiveBehavior.PICKUP_ITEM;
            }
        }

        activeBehavior = chosen;
        tickTaskEfficiencyMonitor(chosen, bestCombatTarget, effectiveFollow);
        tickUniversalMotionWatchdog(chosen, bestCombatTarget);

        // Release shield/draw cleanly when exiting combat
        if (chosen != ActiveBehavior.COMBAT && chosen != ActiveBehavior.FLEE && !urgentFlee) {
            tacticalCombat.stopBlocking(bot);
            combat.cancelRangedDraw();
        }

        // === Submit & Execute via 4-Channel Arbiter ===
        if (chosen != ActiveBehavior.IDLE) {
            hasIdleAnchor = false;
            recentActiveTicks = 35;
            wanderPos = null;
            wanderFriendUuid = null;
            if (chosen == ActiveBehavior.FOLLOW || chosen == ActiveBehavior.GOTO) {
                homeAnchor = bot.blockPosition();
            }
        } else if (recentActiveTicks > 0) {
            recentActiveTicks--;
            hasIdleAnchor = false;
        }

        // Combat/Flee/SeekLos/Pillar submit into the 4-channel arbiter so concurrent eating & shielding work naturally!
        if (urgentFlee && fleeThreat != null) {
            combat.submitFlee(arbiter, fleeThreat);
        }
        if (chosen == ActiveBehavior.COMBAT && bestCombatTarget != null) {
            combat.submitCombat(arbiter, bestCombatTarget, wantEat);
        } else if (chosen == ActiveBehavior.SEEK_LOS && seekBelief != null) {
            combat.submitSeekLos(arbiter, seekBelief);
        } else if (chosen == ActiveBehavior.PILLAR_UP) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 94, 2, "pillar", this::tickPillarUp);
        }

        // Non-combat macro behaviors (committed directly if their channels aren't claimed)
        switch (chosen) {
            case IDLE -> tickIdle(effectiveFollow);
            case EAT_FOOD -> {} // handled by arbiter MAINHAND/MOVE intents above
            case FLEE, COMBAT, SEEK_LOS, PILLAR_UP -> {} // handled by arbiter intents above
            case BREAK_BLOCK -> tickBreakBlock();
            case PLACE_BLOCK -> tickPlaceBlock();
            case INTERACT_BLOCK -> tickInteractBlock();
            case SEARCH_AREA -> tickSearchArea();
            case GOTO -> tickGoto();
            case FOLLOW -> tickFollow(effectiveFollow);
            case PICKUP_ITEM -> tickPickupItem(committedItem);
            case FORAGE_FOOD -> tickForageFood();
        }

        arbiter.commit();
    }

    private void tickIdle(@Nullable Entity followTarget) {
        // 1. Non-urgent Idle Empty Water Bucket Auto-Refill (when holding an empty bucket & no water bucket yet)
        if (!bot.isPassenger() && !bot.serverLevel().dimensionType().ultraWarm()
            && InventoryManager.findWaterBucketInHotbar(bot.getInventory()) < 0) {
            if (tickIdleBucketRefill()) {
                return;
            }
        } else {
            bucketRefillWaterPos = null;
        }

        // 2. Return to homeAnchor after distant foraging completed!
        if (returnHomePos != null && !bot.isPassenger()) {
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(returnHomePos)) <= 4.0 || --returnHomeTimeout <= 0) {
                returnHomePos = null;
            } else {
                hasIdleAnchor = false;
                navigateToward(returnHomePos, false, false);
                return;
            }
        }

        // 3. Preload an uncharged Crossbow quietly when standing idle so next fight opens with an instant shot!
        if (!bot.isPassenger() && !bot.isInWater()) {
            WeaponArsenal.WeaponEntry uncharged = arsenal.findUnchargedCrossbow();
            if (uncharged != null && uncharged.slot() < 9
                && (bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE || WeaponArsenal.countArrows(bot.getInventory()) > 0)) {
                bot.getInventory().selected = uncharged.slot();
                ItemStack stack = bot.getMainHandItem();
                if (stack.getItem() instanceof CrossbowItem && !CrossbowItem.isCharged(stack)) {
                    if (!bot.isUsingItem()) {
                        bot.startUsingItem(InteractionHand.MAIN_HAND);
                    }
                    return;
                } else if (bot.isUsingItem()) {
                    bot.stopUsingItem();
                }
            }
        }

        // 2. Casual Idle Wandering within 24 blocks of primary activity area (hang out with nearby players/friendly mobs)
        if (followTarget == null && !bot.isPassenger()) {
            if (wanderFriendUuid != null) {
                Entity friend = bot.serverLevel().getEntity(wanderFriendUuid);
                if (friend != null && friend.isAlive() && bot.distanceTo(friend) > 3.2 && bot.distanceTo(friend) < 22.0 && --wanderTimeout > 0) {
                    hasIdleAnchor = false; // Intentional self-movement: never treat as passive push!
                    lookAt(friend.getEyePosition());
                    moveDirectlyTowardSafe(friend.position(), false);
                    bot.setSprinting(false);
                    return;
                } else {
                    wanderFriendUuid = null;
                    hasIdleAnchor = false;
                    wanderCooldown = 100 + bot.getRandom().nextInt(100);
                }
            } else if (wanderPos != null) {
                if (bot.position().distanceTo(Vec3.atBottomCenterOf(wanderPos)) > 1.8 && --wanderTimeout > 0) {
                    hasIdleAnchor = false; // Intentional self-movement: never treat as passive push!
                    navigateToward(wanderPos, false, false);
                    bot.setSprinting(false);
                    return;
                } else {
                    wanderPos = null;
                    hasIdleAnchor = false;
                    wanderCooldown = 100 + bot.getRandom().nextInt(100);
                }
            } else if (--anchorDriftCooldown <= 0) {
                anchorDriftCooldown = 600 + bot.getRandom().nextInt(400);
                tryDriftHomeAnchor();
            } else if (--wanderCooldown <= 0) {
                pickIdleWanderTarget();
            }
        }

        // 3. Natural idle life: look at nearby players/entities or gently scan around every 2..4.5s
        if (followTarget != null && bot.distanceTo(followTarget) < 10.0) {
            lookAt(followTarget.getEyePosition());
        } else if (--idleLookCooldown <= 0) {
            idleLookCooldown = 40 + bot.getRandom().nextInt(50);
            List<LivingEntity> viewers = bot.serverLevel().getEntitiesOfClass(
                LivingEntity.class, bot.getBoundingBox().inflate(9.0),
                e -> e.isAlive() && e != bot
            );
            if (!viewers.isEmpty() && bot.getRandom().nextFloat() < 0.65f) {
                lookAt(viewers.get(bot.getRandom().nextInt(viewers.size())).getEyePosition());
                idleTargetYaw = bot.getYRot();
                idleTargetPitch = bot.getXRot();
            } else {
                idleTargetYaw = bot.getYRot() + (bot.getRandom().nextFloat() - 0.5f) * 90.0f;
                idleTargetPitch = (bot.getRandom().nextFloat() - 0.5f) * 28.0f;
            }
        } else {
            float curYaw = bot.getYRot();
            float nextYaw = curYaw + Mth.wrapDegrees(idleTargetYaw - curYaw) * 0.12f;
            bot.setYRot(nextYaw);
            bot.setYHeadRot(nextYaw);
            bot.setXRot(Mth.lerp(0.12f, bot.getXRot(), idleTargetPitch));
        }

        // 4. Generalized passive displacement detection:
        // Escalate to LLM ONLY when displacement immediately causes high return-path cost, fall/hazard risk,
        // or subsequent damage within PASSIVE_DAMAGE_WINDOW_MS (handled in onDamaged).
        if (recentActiveTicks > 0 || bot.hurtTime > 0) {
            hasIdleAnchor = false;
            return;
        }
        if (!hasIdleAnchor) {
            lastIdleAnchorPos = bot.position();
            hasIdleAnchor = true;
            return;
        }
        double moved = bot.position().distanceTo(lastIdleAnchorPos);
        long now = System.currentTimeMillis();
        if (moved >= 2.2) {
            String cause = bot.isPassenger() ? "乘坐载具移动"
                : (bot.isInWater() ? "水流推动" : "外力推动/击退");
            ServerLevel lvl = bot.serverLevel();
            BlockPos curBp = bot.blockPosition();
            BlockPos originBp = BlockPos.containing(lastIdleAnchorPos);
            boolean allowFly = bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE && bot.getAbilities().flying;
            Pathfinder.Capabilities caps = new Pathfinder.Capabilities(
                allowFly, false, false, false, false,
                bot.getHealth(), bb.acceptableHpAfterFall, hasBlockLineOfSight(originBp)
            );
            List<Pathfinder.PathStep> returnPath = Pathfinder.findPath(lvl, curBp, originBp, 1.5, caps);
            double dropY = lastIdleAnchorPos.y - bot.getY();
            boolean inHazard = Pathfinder.isHazard(lvl, curBp) || Pathfinder.isHazard(lvl, curBp.below());
            boolean highReturnCost = inHazard
                || dropY >= 2.5
                || (moved >= 2.5 && returnPath.isEmpty())
                || returnPath.size() >= Math.max(8, (int) Math.ceil(moved * 2.2));

            if (highReturnCost && (now - lastPassiveMoveEmitMs) > PASSIVE_EMIT_COOLDOWN_MS) {
                lastPassiveMoveEmitMs = now;
                pendingPassiveOrigin = null;
                String costReason = inHazard ? "落入危险方块"
                    : (dropY >= 2.5 ? String.format("落差 %.1f 格", dropY)
                    : (returnPath.isEmpty() ? "无法自行返回原位"
                    : String.format("返回绕路需 %d 步", returnPath.size())));
                lastIdleAnchorPos = bot.position();
                BridgeServer.emitActionEvent(bot, "passive_move",
                    String.format("待机时发生高代价被动位移 %.1f 格（原因:%s，后果:%s），现位于 (%d,%d,%d)",
                        moved, cause, costReason, curBp.getX(), curBp.getY(), curBp.getZ()));
            } else {
                // Low-cost push (e.g. gentle current on open ground): stay silent unless damage follows within 4s
                pendingPassiveOrigin = lastIdleAnchorPos;
                pendingPassiveAtMs = now;
                pendingPassiveDist = moved;
                pendingPassiveCause = cause;
                lastIdleAnchorPos = bot.position();
            }
        }
    }

    /**
     * Counts safe standable neighbor blocks around Deepseek (0..8) and widens follow tolerance
     * on narrow footholds (pillars, cliff edges, bridges) so she doesn't jitter or fall off.
     */
    private double computeDynamicFollowDistance() {
        ServerLevel level = bot.serverLevel();
        BlockPos cur = bot.blockPosition();
        int safeNeighbors = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos adj = cur.offset(dx, 0, dz);
                if (Pathfinder.isStandable(level, adj, false)
                    || Pathfinder.isStandable(level, adj.below(), false)
                    || Pathfinder.isStandable(level, adj.above(), false)) {
                    if (!Pathfinder.isHazard(level, adj) && !Pathfinder.isHazard(level, adj.below())) {
                        safeNeighbors++;
                    }
                }
            }
        }
        if (safeNeighbors <= 1) return Math.max(bb.followDistance, 8.5);
        if (safeNeighbors <= 3) return Math.max(bb.followDistance, 6.0);
        return bb.followDistance;
    }

    private static long packSectorXZ(int x, int z) {
        return ((long) (x >> 3) << 32) ^ ((z >> 3) & 0xFFFFFFFFL);
    }

    /**
     * Generalized detector for man-made functional blocks (covers all vanilla & modded BlockEntities
     * plus stateless workstations, doors, lights, redstone controls, bells, and composters).
     */
    private static boolean isManMadeFunctionalBlock(BlockState state) {
        if (state.isAir()) return false;
        if (state.hasBlockEntity()) return true;
        Block b = state.getBlock();
        return b instanceof CraftingTableBlock
            || b instanceof AnvilBlock
            || b instanceof GrindstoneBlock
            || b instanceof StonecutterBlock
            || b instanceof LoomBlock
            || b instanceof CartographyTableBlock
            || b instanceof SmithingTableBlock
            || b instanceof NoteBlock
            || b instanceof DoorBlock
            || b instanceof TrapDoorBlock
            || b instanceof LanternBlock
            || b instanceof TorchBlock
            || b instanceof RedstoneLampBlock
            || b instanceof ButtonBlock
            || b instanceof LeverBlock
            || b instanceof BellBlock
            || b instanceof ComposterBlock;
    }

    /**
     * Randomly drifts homeAnchor while biasing toward 8x8 sectors that have NOT been visited in the
     * 10-minute sliding window and have a higher local density of man-made functional blocks.
     */
    private void tryDriftHomeAnchor() {
        ServerLevel level = bot.serverLevel();
        BlockPos origin = homeAnchor != null ? homeAnchor : bot.blockPosition();
        long now = System.currentTimeMillis();

        List<BlockPos> candidates = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        double totalWeight = 0.0;

        for (int i = 0; i < 8; i++) {
            double ang = (i * (Math.PI * 2.0 / 8.0)) + (bot.getRandom().nextDouble() - 0.5) * 0.45;
            double dist = 10.0 + bot.getRandom().nextDouble() * 16.0;
            int cx = (int) Math.round(origin.getX() + Math.cos(ang) * dist);
            int cz = (int) Math.round(origin.getZ() + Math.sin(ang) * dist);

            double surfY = Pathfinder.findBestSurfaceInColumn(level, cx, cz, origin.getY() - 5.0, origin.getY() + 6.0, origin.getY());
            if (Double.isNaN(surfY)) continue;
            BlockPos stand = new BlockPos(cx, (int) Math.floor(surfY + 0.01), cz);
            if (Pathfinder.isHazard(level, stand) || Pathfinder.isHazard(level, stand.below())
                || Pathfinder.isWater(level, stand) || Pathfinder.isWater(level, stand.below())) {
                continue;
            }

            // Sliding-window novelty factor [0.15, 1.0]
            Long lastVisit = visitedSectors.get(packSectorXZ(cx, cz));
            double novelty = lastVisit == null ? 1.0 : (0.15 + 0.85 * UtilityCurves.linear(now - lastVisit, 0.0, VISIT_WINDOW_MS));

            // Sparse local 5x5x5 probe (step=2) for man-made functional block density
            int funcCount = 0;
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
            for (int ox = -4; ox <= 4; ox += 2) {
                for (int oy = -2; oy <= 2; oy += 2) {
                    for (int oz = -4; oz <= 4; oz += 2) {
                        mp.set(cx + ox, stand.getY() + oy, cz + oz);
                        if (isManMadeFunctionalBlock(level.getBlockState(mp))) {
                            funcCount++;
                        }
                    }
                }
            }
            double density = UtilityCurves.logistic(funcCount, 2.0, 0.75);
            double randBonus = bot.getRandom().nextDouble() * 0.45;
            double score = (0.35 + density * 1.15) * novelty + randBonus;

            candidates.add(stand);
            weights.add(score);
            totalWeight += score;
        }

        if (candidates.isEmpty() || totalWeight <= 0.0) {
            pickIdleWanderTarget();
            return;
        }

        double roll = bot.getRandom().nextDouble() * totalWeight;
        double acc = 0.0;
        BlockPos chosen = candidates.get(0);
        for (int i = 0; i < candidates.size(); i++) {
            acc += weights.get(i);
            if (roll <= acc) {
                chosen = candidates.get(i);
                break;
            }
        }
        homeAnchor = chosen;
        wanderPos = chosen;
        wanderTimeout = 160;
        wanderCooldown = 100 + bot.getRandom().nextInt(100);
    }

    private void pickIdleWanderTarget() {
        ServerLevel level = bot.serverLevel();
        BlockPos anchor = homeAnchor != null ? homeAnchor : bot.blockPosition();
        double distFromHome = Math.sqrt(bot.blockPosition().distSqr(anchor));
        // Elastic explore radius grows as homeTimeRatio rises (8..32 blocks), shrinks when away too long
        double maxRadius = 8.0 + 24.0 * homeTimeRatio;

        // If we've roamed outside our elastic budget, naturally stroll back toward homeAnchor!
        if (distFromHome > maxRadius || homeTimeRatio < 0.35) {
            BlockPos pullBack = BlockPos.containing(
                Mth.lerp(0.65, bot.getX(), anchor.getX() + 0.5),
                anchor.getY(),
                Mth.lerp(0.65, bot.getZ(), anchor.getZ() + 0.5)
            );
            for (int dy = 3; dy >= -3; dy--) {
                BlockPos test = pullBack.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test) && !Pathfinder.isHazard(level, test.below())
                    && !Pathfinder.isWater(level, test) && !Pathfinder.isWater(level, test.below())) {
                    wanderPos = test;
                    wanderTimeout = 130;
                    return;
                }
            }
        }

        // Otherwise explore freely within elastic radius: 55% hang out with nearby players/friendly entities on dry land
        if (bot.getRandom().nextFloat() < 0.55f) {
            List<LivingEntity> friends = level.getEntitiesOfClass(
                LivingEntity.class, bot.getBoundingBox().inflate(Math.min(22.0, maxRadius), 5.0, Math.min(22.0, maxRadius)),
                e -> e.isAlive() && e != bot && !(e instanceof Enemy) && !e.isInWater()
                    && e.blockPosition().distSqr(anchor) <= maxRadius * maxRadius
            );
            if (!friends.isEmpty()) {
                LivingEntity picked = friends.get(bot.getRandom().nextInt(friends.size()));
                if (bot.distanceTo(picked) > 3.5) {
                    wanderFriendUuid = picked.getUUID();
                    wanderTimeout = 120;
                    return;
                }
            }
        }

        // 45% stroll to a varied DRY-LAND point within elastic radius (heavily penalize/avoid wandering into water!)
        int stepRange = (int) Math.max(6, Math.min(16, maxRadius * 0.6));
        BlockPos waterFallback = null;
        for (int attempt = 0; attempt < 12; attempt++) {
            int dx = bot.getRandom().nextInt(stepRange * 2 + 1) - stepRange;
            int dz = bot.getRandom().nextInt(stepRange * 2 + 1) - stepRange;
            if (dx * dx + dz * dz < 16) continue;
            BlockPos cand = bot.blockPosition().offset(dx, 0, dz);
            if (cand.distSqr(anchor) > maxRadius * maxRadius) continue;
            for (int dy = 2; dy >= -2; dy--) {
                BlockPos test = cand.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test) && !Pathfinder.isHazard(level, test.below())) {
                    boolean inWater = Pathfinder.isWater(level, test) || Pathfinder.isWater(level, test.below());
                    if (!inWater) {
                        wanderPos = test;
                        wanderTimeout = 110;
                        return;
                    } else if (waterFallback == null) {
                        waterFallback = test;
                    }
                }
            }
        }
        // Only fall back to a water point if completely surrounded by water (tiny island)
        if (waterFallback != null && bot.isInWater()) {
            wanderPos = waterFallback;
            wanderTimeout = 90;
            return;
        }
        wanderCooldown = 80;
    }

    /**
     * Universal Task Efficiency Monitor: tracks elapsed vs effective progress ticks.
     * If a GOTO or COMBAT sub-task spends >78% of its time making no progress for 6+ seconds,
     * automatically suspends it and yields back to the Primary Intent instead of stubbornly grinding!
     */
    private void tickTaskEfficiencyMonitor(ActiveBehavior current, @Nullable LivingEntity combatTarget, @Nullable Entity followTarget) {
        if (current != ActiveBehavior.GOTO && current != ActiveBehavior.COMBAT) {
            trackedTaskBehavior = ActiveBehavior.IDLE;
            taskElapsedTicks = 0;
            taskEffectiveTicks = 0;
            lastTaskTargetDist = Double.MAX_VALUE;
            return;
        }
        if (current != trackedTaskBehavior) {
            trackedTaskBehavior = current;
            taskElapsedTicks = 0;
            taskEffectiveTicks = 0;
            lastTaskTargetDist = Double.MAX_VALUE;
        }
        taskElapsedTicks++;

        double curDist = Double.MAX_VALUE;
        if (current == ActiveBehavior.GOTO && bb.gotoPos != null) {
            curDist = bot.position().distanceTo(Vec3.atBottomCenterOf(bb.gotoPos));
        } else if (current == ActiveBehavior.COMBAT && combatTarget != null) {
            curDist = bot.distanceTo(combatTarget);
        }

        boolean activeCombatProgress = false;
        if (current == ActiveBehavior.COMBAT && combatTarget != null) {
            double reach = distanceToHitbox(combatTarget);
            // Count melee dueling/strafing (<=4.8m), shield blocking, AND ranged shooting/drawing with LOS as effective!
            activeCombatProgress = (reach <= 4.8)
                || combat.getRangedDrawTicks() > 0
                || bot.isBlocking()
                || (hasRangedWeapon() && curDist <= 28.0 && bot.hasLineOfSight(combatTarget));
        }

        if (curDist < lastTaskTargetDist - 0.04 || activeCombatProgress) {
            taskEffectiveTicks++;
        }
        lastTaskTargetDist = curDist;

        if (taskElapsedTicks >= 140) { // 7s observation window
            double eff = taskEffectiveTicks / (double) taskElapsedTicks;
            if (eff < 0.22) {
                String label = current.name();
                if (current == ActiveBehavior.GOTO) {
                    bb.gotoPos = null;
                } else if (current == ActiveBehavior.COMBAT) {
                    bb.explicitAttackUuid = null;
                    bb.huntTypes.clear();
                    if (combatTarget != null) {
                        tacticalBlackboard.calmPlayer(combatTarget.getUUID());
                        tacticalBlackboard.ignoreForDetour(combatTarget.getUUID(), 15_000L);
                    }
                }
                resetPath();
                taskElapsedTicks = 0;
                taskEffectiveTicks = 0;
                BridgeServer.emitActionEvent(bot, "task_inefficient",
                    String.format("任务 %s 持续 7 秒有效推进率仅 %.0f%%，已自动暂缓并回归主要意图", label, eff * 100.0));
            } else {
                // Slide window smoothly
                taskElapsedTicks = 70;
                taskEffectiveTicks = (int) (eff * 70);
            }
        }
    }

    /**
     * Detects when a followed/interacted player is moving at high speed (Elytra/minecart/creative sprint-fly)
     * or deliberately pulling away for >7s at >26 blocks, and gracefully releases chase!
     */
    private boolean checkPlayerEvasionOrHighSpeed(Entity player) {
        double dist = bot.distanceTo(player);
        double playerSpeed = lastTrackedPlayerPos.equals(Vec3.ZERO) ? 0.0 : player.position().distanceTo(lastTrackedPlayerPos);
        lastTrackedPlayerPos = player.position();

        boolean highSpeed = playerSpeed > 0.52; // > ~10.4 blocks/sec (Elytra / fast boat / creative sprint-fly)
        boolean receding = lastTrackedPlayerDist >= 0 && dist > lastTrackedPlayerDist + 0.06 && dist > 14.0;
        lastTrackedPlayerDist = dist;

        if (highSpeed || receding) {
            playerRecedingTicks += (highSpeed ? 2 : 1);
        } else {
            playerRecedingTicks = Math.max(0, playerRecedingTicks - 2);
        }

        if (playerRecedingTicks >= 120 && dist > 24.0) {
            playerRecedingTicks = 0;
            String pname = player.getName().getString();
            bb.followTargetName = null;
            bb.followTargetUuid = null;
            bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
            bb.interactPlayerName = null;
            resetPath();

            long now = System.currentTimeMillis();
            if (now - lastEvasionNotifyMs > 30_000L) {
                lastEvasionNotifyMs = now;
                BridgeServer.emitActionEvent(bot, "player_moving_away",
                    String.format("%s 持续高速/刻意远离（已距 %.0f 格），已自动停止追逐转为自由闲逛", pname, dist));
            }
            return true;
        }
        return false;
    }

    // Combat execution moved to CombatBehavior.java (P1 god-class decomposition).

    public TacticalCombatSystem getTacticalCombat() {
        return tacticalCombat;
    }

    public TacticalBlackboard getTacticalBlackboard() {
        return tacticalBlackboard;
    }

    @Nullable
    public LivingEntity getActiveCombatEntity() {
        return combat.getActiveCombatEntity();
    }

    private boolean isTridentReturnLocked() {
        return combat.isTridentReturnLocked();
    }

    @Nullable
    private ItemEntity resolveCommittedPickupItem(double followDist, double followTolerance) {
        // Reserve 1 empty slot while waiting for a Loyalty Trident to fly back!
        int minEmpty = isTridentReturnLocked() ? 2 : 1;
        if (WeaponArsenal.countEmptyMainSlots(bot.getInventory()) < minEmpty) {
            committedPickupUuid = null;
            return null;
        }
        // If player has moved far away, release pickup commitment immediately
        if (followDist > followTolerance + 4.5 && followDist < Double.MAX_VALUE) {
            committedPickupUuid = null;
            return null;
        }
        long now = System.currentTimeMillis();
        if (committedPickupUuid != null && now < pickupCommitUntilMs) {
            Entity e = bot.serverLevel().getEntity(committedPickupUuid);
            if (e instanceof ItemEntity ie && ie.isAlive() && !ie.hasPickUpDelay() && !ie.getItem().isEmpty()
                && bot.distanceTo(ie) <= 6.5 && !isDangerousDropAhead(ie.position())) {
                return ie;
            }
            committedPickupUuid = null;
        }
        // Pick a fresh nearby dropped item within 5 blocks and commit for 2.5s
        List<ItemEntity> nearItems = bot.serverLevel().getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(5.0, 2.0, 5.0),
            e -> e.isAlive() && !e.hasPickUpDelay() && !e.getItem().isEmpty()
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && !isDangerousDropAhead(e.position())
        );
        if (nearItems.isEmpty()) return null;
        nearItems.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        ItemEntity chosenItem = nearItems.get(0);
        committedPickupUuid = chosenItem.getUUID();
        pickupCommitUntilMs = now + 2_500L;
        return chosenItem;
    }

    private void tickPickupItem(@Nullable ItemEntity targetItem) {
        if (targetItem == null || !targetItem.isAlive()) {
            committedPickupUuid = null;
            return;
        }
        hasIdleAnchor = false;
        lookAt(targetItem.position());
        if (bot.distanceTo(targetItem) <= 1.5) {
            targetItem.playerTouch(bot);
            if (!targetItem.isAlive()) committedPickupUuid = null;
            return;
        }
        moveDirectlyTowardSafe(targetItem.position(), false);
    }

    /**
     * Real Minecraft melee reach: distance from Deepseek's eyes to the closest point on target's hitbox
     * (fixes hitting tall mobs like 2.7-block Iron Golems from on top of a 3-block pillar!).
     */
    double distanceToHitbox(Entity target) {
        Vec3 eye = bot.getEyePosition();
        var box = target.getBoundingBox();
        double cx = Mth.clamp(eye.x, box.minX, box.maxX);
        double cy = Mth.clamp(eye.y, box.minY, box.maxY);
        double cz = Mth.clamp(eye.z, box.minZ, box.maxZ);
        return eye.distanceTo(new Vec3(cx, cy, cz));
    }

    // Legacy TargetBelief/updateCombatBelief/tickSeekLos removed — unified in TacticalBlackboard + CombatBehavior.

    private void tickSearchArea() {
        ServerLevel level = bot.serverLevel();
        BlockPos center = bb.searchCenter != null ? bb.searchCenter : (homeAnchor != null ? homeAnchor : bot.blockPosition());
        double radius = Math.max(8.0, Math.min(bb.searchRadius, 40.0));

        if (currentSearchWaypoint == null || --searchWaypointTimeout <= 0
            || bot.position().distanceTo(Vec3.atBottomCenterOf(currentSearchWaypoint)) <= 2.2) {
            currentSearchWaypoint = pickBlindSearchPoint(level, center, radius);
            searchWaypointTimeout = 140; // ~7s per search spot
            resetPath();
        }
        if (currentSearchWaypoint != null) {
            navigateToward(currentSearchWaypoint, false, false);
            // Naturally sweep gaze left/right while searching so SPOTTED_ENTITY eyesight cone scans corners!
            float sweep = (float) Math.sin(bot.tickCount * 0.14) * 32.0f;
            bot.setYHeadRot(bot.getYRot() + sweep);
        }
    }

    @Nullable
    private BlockPos pickBlindSearchPoint(ServerLevel level, BlockPos center, double radius) {
        int r = (int) radius;
        for (int attempt = 0; attempt < 10; attempt++) {
            int dx = bot.getRandom().nextInt(r * 2 + 1) - r;
            int dz = bot.getRandom().nextInt(r * 2 + 1) - r;
            if (dx * dx + dz * dz < 25) continue; // At least 5 blocks away from center/current
            BlockPos cand = center.offset(dx, 0, dz);
            if (cand.distSqr(bot.blockPosition()) < 25.0) continue;
            for (int dy = 4; dy >= -4; dy--) {
                BlockPos test = cand.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false)
                    && !Pathfinder.isHazard(level, test)
                    && !Pathfinder.isHazard(level, test.below())) {
                    return test;
                }
            }
        }
        return center;
    }

    private void tickGoto() {
        if (bb.gotoPos == null) return;
        double dist = bot.position().distanceTo(Vec3.atBottomCenterOf(bb.gotoPos));
        if (dist <= bb.gotoTolerance) {
            BlockPos reached = bb.gotoPos;
            bb.gotoPos = null;
            resetPath();
            BridgeServer.emitActionEvent(bot, "arrived", "Arrived at " + reached.toShortString());
            return;
        }
        navigateToward(bb.gotoPos, true);
    }

    private void tickFollow(@Nullable Entity target) {
        if (target == null || !target.isAlive() || target.level() != bot.level()) return;
        lookAt(target.getEyePosition());

        // If following a Creative-mode flying player, project target onto the ground below them
        // so Deepseek runs smoothly beneath them instead of trying to climb/bridge into the air!
        if (target instanceof ServerPlayer sp && sp.getAbilities().flying) {
            waitingForElevatedTarget = false;
            BlockPos groundTarget = projectToGround(bot.serverLevel(), sp.blockPosition());
            if (Math.hypot(groundTarget.getX() + 0.5 - bot.getX(), groundTarget.getZ() + 0.5 - bot.getZ()) > bb.followDistance) {
                navigateToward(groundTarget, false, false);
            }
            return;
        }

        // If player pillared up or climbed far above us and we're already right underneath,
        // check if path can actually climb up; if not, stop jumping into the wall and wait calmly!
        double dy = target.getY() - bot.getY();
        double horizDist = Math.hypot(target.getX() - bot.getX(), target.getZ() - bot.getZ());
        if (dy >= 2.5 && horizDist <= 5.5 && waitingForElevatedTarget) {
            // Re-check periodically in case player placed stairs/ladder or came down
            if (repathCooldown > 0) {
                repathCooldown--;
                return;
            }
        }
        waitingForElevatedTarget = false;
        navigateToward(target.blockPosition(), false, bb.allowHelperBlocks);
    }

    private BlockPos projectToGround(ServerLevel level, BlockPos pos) {
        BlockPos cur = pos;
        int minY = level.getMinY() + 1;
        while (cur.getY() > minY && Pathfinder.isPassable(level, cur) && !Pathfinder.isStandable(level, cur, false)) {
            cur = cur.below();
        }
        return cur;
    }

    private void tickBreakBlock() {
        if (blockTaskPos == null) {
            clearBlockTask();
            return;
        }
        ServerLevel level = bot.serverLevel();
        BlockState state = level.getBlockState(blockTaskPos);
        if (state.isAir()) {
            BlockPos done = blockTaskPos;
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "block_broken", "Block at " + done.toShortString() + " is already air");
            return;
        }
        double dist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(blockTaskPos));
        if (dist > 4.5) {
            navigateToward(blockTaskPos, true);
            return;
        }
        lookAt(Vec3.atCenterOf(blockTaskPos));
        bot.swing(InteractionHand.MAIN_HAND, true);
        SensitiveAuditManager.inspectBeforeBreak(level, blockTaskPos, state, level.getBlockEntity(blockTaskPos), blockTaskReason);
        boolean ok = bot.gameMode.destroyBlock(blockTaskPos);
        BlockPos done = blockTaskPos;
        clearBlockTask();
        BridgeServer.emitActionEvent(bot, ok ? "block_broken" : "block_break_failed",
            (ok ? "Broke " : "Failed to break ") + BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " at " + done.toShortString());
    }

    private void tickPlaceBlock() {
        if (blockTaskPos == null) {
            clearBlockTask();
            return;
        }
        double dist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(blockTaskPos));
        if (dist > 4.5) {
            navigateToward(blockTaskPos, true);
            return;
        }
        boolean ok = tryPlaceBlockAt(blockTaskPos, blockTaskItem);
        BlockPos done = blockTaskPos;
        clearBlockTask();
        BridgeServer.emitActionEvent(bot, ok ? "block_placed" : "block_place_failed",
            (ok ? "Placed block at " : "Failed to place block at ") + done.toShortString());
    }

    private void tickInteractBlock() {
        if (blockTaskPos == null) {
            clearBlockTask();
            return;
        }
        double dist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(blockTaskPos));
        if (dist > 4.5) {
            navigateToward(blockTaskPos, true);
            return;
        }
        lookAt(Vec3.atCenterOf(blockTaskPos));
        bot.swing(InteractionHand.MAIN_HAND, true);
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(blockTaskPos), Direction.UP, blockTaskPos, false);
        var result = bot.gameMode.useItemOn(bot, bot.serverLevel(), bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
        BlockPos done = blockTaskPos;
        clearBlockTask();
        BridgeServer.emitActionEvent(bot, "block_interacted",
            "Interacted with block at " + done.toShortString() + " (" + result + ")");
    }

    private void tickPillarUp() {
        if (pillarRemaining <= 0) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_done", "Finished pillaring up");
            return;
        }
        if (pillarCooldown > 0) {
            pillarCooldown--;
            return;
        }

        // Phase 2: Mid-air (or rising out of 1-block water) -> feet have cleared pillarTargetPos so BlockItem.canPlace() succeeds!
        if (pillarTargetPos != null) {
            pillarAirTicks++;
            pillarWaitTicks = 0;
            bot.setXRot(90.0f);
            // Gently pull horizontally toward pillar block center so knockback/drift doesn't make us miss our own pillar
            double cx = pillarTargetPos.getX() + 0.5;
            double cz = pillarTargetPos.getZ() + 0.5;
            Vec3 dm = bot.getDeltaMovement();
            double pullX = Mth.clamp((cx - bot.getX()) * 0.35, -0.15, 0.15);
            double pullZ = Mth.clamp((cz - bot.getZ()) * 0.35, -0.15, 0.15);
            double nextY = bot.isInWater() ? Math.max(dm.y, 0.30) : dm.y;
            bot.setDeltaMovement(pullX, nextY, pullZ);

            if (bot.getY() >= pillarTargetPos.getY() + 1.02) {
                boolean ok = tryPlaceBlockAt(pillarTargetPos, blockTaskItem);
                pillarTargetPos = null;
                pillarAirTicks = 0;
                if (ok) {
                    pillarRemaining--;
                    pillarCooldown = 4;
                } else {
                    clearBlockTask();
                    BridgeServer.emitActionEvent(bot, "pillar_failed", "Failed to place pillar block beneath feet");
                }
                return;
            }
            if (pillarAirTicks > 16 || (bot.onGround() && pillarAirTicks > 2)) {
                pillarTargetPos = null;
                pillarAirTicks = 0;
                clearBlockTask();
                BridgeServer.emitActionEvent(bot, "pillar_failed", "Ceiling or obstacle prevented jumping to pillar up");
            }
            return;
        }

        // Phase 1: On ground OR floating in shallow water -> verify blocks & headroom, center on block, then jump/launch!
        if (bot.onGround() || bot.isInWater()) {
            pillarWaitTicks = 0;
            if (!selectBlockItem(blockTaskItem)) {
                clearBlockTask();
                BridgeServer.emitActionEvent(bot, "pillar_failed", "No solid blocks in hotbar to pillar up");
                return;
            }
            if (!Pathfinder.isPassable(bot.serverLevel(), bot.blockPosition().above())) {
                clearBlockTask();
                BridgeServer.emitActionEvent(bot, "pillar_failed", "Blocked overhead, cannot pillar up");
                return;
            }
            pillarTargetPos = bot.blockPosition().immutable();
            pillarAirTicks = 0;
            // Center horizontally on current block before jumping straight up
            bot.setPos(pillarTargetPos.getX() + 0.5, bot.getY(), pillarTargetPos.getZ() + 0.5);
            bot.setXRot(90.0f);
            if (bot.isInWater()) {
                bot.setDeltaMovement(0.0, 0.44, 0.0);
                bot.setJumping(true);
            } else {
                bot.setDeltaMovement(0.0, bot.getDeltaMovement().y, 0.0);
                bot.jumpFromGround();
            }
        } else if (++pillarWaitTicks > 35) {
            pillarWaitTicks = 0;
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed", "Unable to start pillar jump (not grounded)");
        }
    }

    /**
     * System 1 Zero-Token ReflexChain:
     * Priority 1: Drowning Air Breath (swim up / escape underwater pocket when oxygen < 40%).
     * Priority 2: Lava / Critical Fire Escape (water bucket extinguish + swim toward nearest safe shore).
     * Never clears background GOTO/FOLLOW/SEARCH goals; resumes seamlessly once safe.
     */
    private boolean tickSurvivalReflexChain() {
        if (bot.isPassenger()) return false;
        ServerLevel level = bot.serverLevel();
        boolean survivalMode = bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;

        // Priority 1: Drowning Air Breath (max air = 300 ticks; trigger below 120 ticks)
        if (bot.isUnderWater() && bot.getAirSupply() < 120) {
            bot.setJumping(true);
            Vec3 dm = bot.getDeltaMovement();
            bot.setDeltaMovement(dm.x * 0.8, Math.max(dm.y, 0.14), dm.z * 0.8);
            // If ceiling directly above is solid, steer toward nearest open water/shore column
            if (!Pathfinder.isPassable(level, bot.blockPosition().above())) {
                BlockPos escape = findNearestSafeShore(level, bot.blockPosition(), 5);
                if (escape != null) {
                    moveDirectlyToward(Vec3.atBottomCenterOf(escape));
                }
            }
            return true;
        }

        // Priority 2: Lava / Critical Fire Escape
        if (survivalMode && (bot.isInLava() || (bot.isOnFire() && bot.getHealth() < 14.0f))) {
            // Try extinguishing self with water bucket if not in ultrawarm dimension (Nether)
            if (!level.dimensionType().ultraWarm() && mlgWaterPickupPos == null) {
                int waterSlot = InventoryManager.findWaterBucketInHotbar(bot.getInventory());
                if (waterSlot >= 0) {
                    BlockPos feetPos = bot.blockPosition();
                    BlockPos belowPos = feetPos.below();
                    if (!level.getBlockState(belowPos).isAir()) {
                        bot.getInventory().selected = waterSlot;
                        bot.setXRot(90.0f);
                        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(belowPos).add(0, 0.5, 0), Direction.UP, belowPos, false);
                        bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        mlgWaterPickupPos = feetPos.immutable();
                        mlgWaterPickupDelay = 12;
                    }
                }
            }
            if (bot.isInLava()) {
                bot.setJumping(true);
                Vec3 dm = bot.getDeltaMovement();
                bot.setDeltaMovement(dm.x, Math.max(dm.y, 0.16), dm.z);
                BlockPos shore = findNearestSafeShore(level, bot.blockPosition(), 6);
                if (shore != null) {
                    moveDirectlyToward(Vec3.atBottomCenterOf(shore));
                }
                return true;
            }
        }

        return false;
    }

    @Nullable
    BlockPos findNearestSafeShore(ServerLevel level, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = 2; dy >= -1; dy--) {
                    BlockPos cand = origin.offset(dx, dy, dz);
                    if (Pathfinder.isStandable(level, cand, false)
                        && !Pathfinder.isHazard(level, cand)
                        && !Pathfinder.isHazard(level, cand.below())
                        && !Pathfinder.isWater(level, cand)) {
                        double dSq = cand.distSqr(origin);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = cand;
                        }
                        break;
                    }
                }
            }
        }
        return best;
    }

    // Combat target selection & creeper check moved into CombatBehavior.java (reads TacticalBlackboard exclusively).

    private void checkFollowDimensionSwitch() {
        if (bb.followTargetName == null || bb.followTargetName.isBlank()) return;
        ServerPlayer target = bot.getServer().getPlayerList().getPlayerByName(bb.followTargetName);
        if (target == null) return;
        String targetDim = target.serverLevel().dimension().location().toString();
        String myDim = bot.serverLevel().dimension().location().toString();
        if (targetDim.equals(myDim)) {
            lastFollowDimension = targetDim;
            portalHintSentForCurrentDim = false;
            return;
        }
        if (!portalHintSentForCurrentDim || !targetDim.equals(lastFollowDimension)) {
            lastFollowDimension = targetDim;
            portalHintSentForCurrentDim = true;
            BlockPos portal = BlockScanner.findNearestPortal(bot.serverLevel(), bot.blockPosition(), 32);
            BridgeServer.emitDimensionSwitchHint(bot, target.getGameProfile().getName(), myDim, targetDim, portal);
        }
    }

    private void tickBoatDrive(AbstractBoat boat, BlockPos dest) {
        double dx = (dest.getX() + 0.5) - boat.getX();
        double dz = (dest.getZ() + 0.5) - boat.getZ();
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist <= 2.5) {
            bot.stopRiding();
            return;
        }
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        boat.setYRot(yaw);
        Vec3 dir = new Vec3(dx / horizDist, 0, dz / horizDist);
        boat.setDeltaMovement(dir.x * 0.35, boat.getDeltaMovement().y, dir.z * 0.35);

        // If boat has reached dry land ahead, dismount cleanly
        BlockPos ahead = BlockPos.containing(boat.getX() + dir.x * 1.6, boat.getY(), boat.getZ() + dir.z * 1.6);
        if (!Pathfinder.isWater(bot.serverLevel(), ahead) && !bot.serverLevel().getBlockState(ahead.below()).isAir()
            && !Pathfinder.isWater(bot.serverLevel(), ahead.below())) {
            bot.stopRiding();
        }
    }

    private void tryOpenDoorOrGate(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand() && !state.getValue(DoorBlock.OPEN)) {
            door.setOpen(bot, level, state, pos, true);
            bot.swing(InteractionHand.MAIN_HAND, true);
        } else if (state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN)) {
            level.setBlock(pos, state.setValue(FenceGateBlock.OPEN, true), 10);
            bot.swing(InteractionHand.MAIN_HAND, true);
        } else if (Pathfinder.isHandOpenableTrapdoor(state) && state.getValue(TrapDoorBlock.OPEN)) {
            // Vertical open trapdoor blocking horizontal passage -> flip it flat to walk through!
            level.setBlock(pos, state.setValue(TrapDoorBlock.OPEN, false), 10);
            bot.swing(InteractionHand.MAIN_HAND, true);
        }
    }

    private void tryOpenTrapdoorVertical(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        BlockState state = level.getBlockState(pos);
        if (Pathfinder.isHandOpenableTrapdoor(state) && !state.getValue(TrapDoorBlock.OPEN)) {
            level.setBlock(pos, state.setValue(TrapDoorBlock.OPEN, true), 10);
            bot.swing(InteractionHand.MAIN_HAND, true);
        }
    }

    private void tryOpenDoorOrGateAlong(double dirX, double dirZ) {
        BlockPos cur = bot.blockPosition();
        BlockPos ahead = BlockPos.containing(bot.getX() + dirX * 0.95, bot.getY(), bot.getZ() + dirZ * 0.95);
        tryOpenDoorOrGate(cur);
        tryOpenDoorOrGate(cur.above());
        if (!ahead.equals(cur)) {
            tryOpenDoorOrGate(ahead);
            tryOpenDoorOrGate(ahead.above());
        }
    }

    private void tryDeployBoatInWater(BlockPos dest) {
        if (!bb.autoBoatCrossing || bot.isPassenger() || !bot.isInWater()) return;
        double distSq = bot.blockPosition().distSqr(dest);
        if (distSq < 36.0) return; // Only use boat for >6 blocks water crossing
        int boatSlot = InventoryManager.findBoatInHotbar(bot.getInventory());
        if (boatSlot < 0) return;

        // Check if water continues ahead
        Vec3 dir = Vec3.atBottomCenterOf(dest).subtract(bot.position()).normalize();
        BlockPos ahead = BlockPos.containing(bot.getX() + dir.x * 3.0, bot.getY(), bot.getZ() + dir.z * 3.0);
        if (!Pathfinder.isWater(bot.serverLevel(), ahead)) return;

        bot.getInventory().selected = boatSlot;
        lookAt(Vec3.atCenterOf(ahead));
        bot.gameMode.useItem(bot, bot.serverLevel(), bot.getMainHandItem(), InteractionHand.MAIN_HAND);
        List<AbstractBoat> boats = bot.serverLevel().getEntitiesOfClass(AbstractBoat.class, bot.getBoundingBox().inflate(4.0));
        if (!boats.isEmpty()) {
            bot.startRiding(boats.get(0), true);
        }
    }

    boolean isReachableTarget(LivingEntity target, boolean hasRanged) {
        if (!bb.ignoreUnreachableFlying || hasRanged) return true;
        // Ignore high-flying mobs (e.g. Phantoms hovering >3.5 blocks above) when melee-only
        double dy = target.getY() - bot.getY();
        if (dy > 3.5 && !target.onGround()) {
            return false;
        }
        return true;
    }

    boolean hasRangedWeapon() {
        return arsenal.hasAnyRanged(bot.getInventory(), bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE);
    }

    public int countSolidBlocksInHotbar() {
        int total = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof BlockItem) {
                total += st.getCount();
            }
        }
        if (bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) return 64;
        return total;
    }

    /**
     * Picks the HIGHEST-QUALITY edible item in hotbar (Golden Apple > Steak > Cooked Meat > Bread > ... > Sweet Berries),
     * instead of blindly eating whichever junk food sits in slot 0!
     */
    public int findEdibleSlot() {
        int bestSlot = -1;
        double bestQuality = -1.0;
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            var props = st.get(DataComponents.FOOD);
            if (props != null) {
                double q = props.nutrition() * 2.0 + props.saturation() * 3.0;
                if (st.is(Items.ENCHANTED_GOLDEN_APPLE)) q += 60.0;
                else if (st.is(Items.GOLDEN_APPLE)) q += 35.0;
                if (q > bestQuality) {
                    bestQuality = q;
                    bestSlot = i;
                }
            }
        }
        return bestSlot;
    }

    @Nullable
    private Entity resolveFollowTarget() {
        if (bb.followTargetUuid != null) {
            Entity e = bot.serverLevel().getEntity(bb.followTargetUuid);
            if (e != null && e.isAlive()) return e;
        }
        if (bb.followTargetName != null && !bb.followTargetName.isBlank()) {
            ServerPlayer p = bot.getServer().getPlayerList().getPlayerByName(bb.followTargetName);
            if (p != null && p.isAlive() && p.level() == bot.level()) {
                bb.followTargetUuid = p.getUUID();
                return p;
            }
        }
        return null;
    }

    private boolean tryPlaceBlockAt(BlockPos target, @Nullable String preferredItemId) {
        ServerLevel level = bot.serverLevel();
        if (!level.getBlockState(target).canBeReplaced()) return false;
        if (!selectBlockItem(preferredItemId)) return false;

        Direction supportDir = null;
        BlockPos supportPos = null;
        for (Direction d : Direction.values()) {
            BlockPos adj = target.relative(d);
            if (!level.getBlockState(adj).isAir()) {
                supportPos = adj;
                supportDir = d.getOpposite();
                break;
            }
        }
        if (supportPos == null) {
            supportPos = target.below();
            supportDir = Direction.UP;
        }

        lookAt(Vec3.atCenterOf(target));
        bot.swing(InteractionHand.MAIN_HAND, true);
        Vec3 hitPos = Vec3.atCenterOf(supportPos).add(
            supportDir.getStepX() * 0.5,
            supportDir.getStepY() * 0.5,
            supportDir.getStepZ() * 0.5
        );
        BlockHitResult hit = new BlockHitResult(hitPos, supportDir, supportPos, false);
        var result = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
        return result.consumesAction();
    }

    private void tickMlgFallCatcher() {
        ServerLevel level = bot.serverLevel();

        // Scoop back MLG water once safely landed
        if (mlgWaterPickupPos != null) {
            if (--mlgWaterPickupDelay <= 0) {
                int emptySlot = InventoryManager.findEmptyBucketInHotbar(bot.getInventory());
                if (emptySlot >= 0 && Pathfinder.isWater(level, mlgWaterPickupPos)
                    && bot.getEyePosition().distanceTo(Vec3.atCenterOf(mlgWaterPickupPos)) <= 4.5) {
                    bot.getInventory().selected = emptySlot;
                    lookAt(Vec3.atCenterOf(mlgWaterPickupPos));
                    bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                    // Fallback: ensure source water is cleanly scooped into water bucket
                    if (Pathfinder.isWater(level, mlgWaterPickupPos) && bot.getMainHandItem().is(Items.BUCKET)) {
                        level.setBlock(mlgWaterPickupPos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 3);
                        bot.getInventory().setItem(emptySlot, new ItemStack(Items.WATER_BUCKET));
                    }
                }
                mlgWaterPickupPos = null;
            }
            return;
        }

        if (bot.onGround() || bot.isPassenger() || bot.isInWater() || bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) {
            return;
        }
        if (bot.fallDistance < 2.6f || bot.getDeltaMovement().y > -0.2) {
            return;
        }

        // 1. Check for rideable vehicle (boat / minecart / horse) right below us -> mount to negate fall damage!
        List<Entity> vehicles = level.getEntities(bot, bot.getBoundingBox().inflate(2.2, 2.5, 2.2),
            e -> e.isAlive() && (e instanceof AbstractBoat || e instanceof AbstractMinecart || e instanceof AbstractHorse));
        if (!vehicles.isEmpty()) {
            bot.startRiding(vehicles.get(0), true);
            bot.resetFallDistance();
            return;
        }

        // Find solid ground within 2.6 blocks below feet
        BlockPos feet = bot.blockPosition();
        BlockPos landAir = null;
        for (int dy = 0; dy <= 2; dy++) {
            BlockPos check = feet.below(dy);
            if (Pathfinder.isPassable(level, check) && Pathfinder.isFullSolidTop(level, check.below())) {
                landAir = check;
                break;
            }
        }
        if (landAir == null) return;

        // 2. MLG Water Bucket!
        int wbSlot = InventoryManager.findWaterBucketInHotbar(bot.getInventory());
        if (wbSlot >= 0) {
            bot.getInventory().selected = wbSlot;
            bot.setXRot(90.0f);
            BlockHitResult hit = new BlockHitResult(Vec3.atBottomCenterOf(landAir), Direction.UP, landAir.below(), false);
            var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
            if (!res.consumesAction() && level.getBlockState(landAir).canBeReplaced()) {
                level.setBlock(landAir, net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(), 3);
                bot.getInventory().setItem(wbSlot, new ItemStack(Items.BUCKET));
            }
            bot.swing(InteractionHand.MAIN_HAND, true);
            mlgWaterPickupPos = landAir;
            mlgWaterPickupDelay = 8;
            return;
        }

        // 3. MLG Boat!
        int boatSlot = InventoryManager.findBoatInHotbar(bot.getInventory());
        if (boatSlot >= 0) {
            bot.getInventory().selected = boatSlot;
            bot.setXRot(90.0f);
            bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
            List<AbstractBoat> boats = level.getEntitiesOfClass(AbstractBoat.class, bot.getBoundingBox().inflate(3.5));
            if (!boats.isEmpty()) {
                bot.startRiding(boats.get(0), true);
                bot.resetFallDistance();
            }
        }
    }

    void navigateToward(BlockPos dest, boolean reportStuck) {
        navigateToward(dest, reportStuck, bb.allowHelperBlocks);
    }

    void navigateToward(BlockPos dest, boolean reportStuck, boolean allowHelperBlocksNow) {
        if (repathCooldown > 0) repathCooldown--;
        boolean hasLos = hasBlockLineOfSight(dest);
        boolean goalMoved = lastPathGoal == null || lastPathGoal.distSqr(dest) > 4;
        if (currentPath.isEmpty() || pathIndex >= currentPath.size() || repathCooldown == 0 || goalMoved) {
            boolean allowFly = bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE && bot.getAbilities().flying;
            float effectiveAcceptableHp = (activeBehavior == ActiveBehavior.COMBAT)
                ? Math.max(4.0f, bb.acceptableHpAfterFall - 2.0f)
                : bb.acceptableHpAfterFall;
            Pathfinder.Capabilities caps = new Pathfinder.Capabilities(
                allowFly,
                allowHelperBlocksNow,
                countSolidBlocksInHotbar() > 0,
                InventoryManager.findWaterBucketInHotbar(bot.getInventory()) >= 0,
                InventoryManager.findBoatInHotbar(bot.getInventory()) >= 0,
                bot.getHealth(),
                effectiveAcceptableHp,
                hasLos
            );
            long now = System.currentTimeMillis();
            failedWaypoints.entrySet().removeIf(e -> e.getValue() < now);
            currentPath = Pathfinder.findPath(bot.serverLevel(), bot.getX(), bot.getY(), bot.getZ(), dest, 1.5, caps, failedWaypoints.keySet());
            pathIndex = 0;
            repathCooldown = 15;
            lastPathGoal = dest;

            // Excessive detour penalty for combat: if path requires > 2.2x straight-line distance (+6 blocks),
            // abandon chasing this mob so Deepseek doesn't run a marathon around buildings!
            UUID activeUuid = combat.getActiveCombatUuid();
            if (activeBehavior == ActiveBehavior.COMBAT && activeUuid != null && !currentPath.isEmpty()) {
                double directDist = Math.sqrt(bot.blockPosition().distSqr(dest));
                if (currentPath.size() > directDist * 2.2 + 6.0 && !activeUuid.equals(bb.explicitAttackUuid)) {
                    tacticalBlackboard.ignoreForDetour(activeUuid, 15_000L);
                    tacticalBlackboard.calmPlayer(activeUuid);
                    combat.clearActiveCombat();
                    resetPath();
                    return;
                }
            }
        }

        // Controlled underground cave dig-down / horizontal tunnel fallback when target is deep underground without LOS
        // and A* could not find a natural cave entrance!
        boolean caveTargetBelow = !hasLos && (dest.getY() <= bot.getY() - 5) && bot.blockPosition().distSqr(dest) <= 400.0;
        boolean pathFailedToDescend = currentPath.isEmpty()
            || (currentPath.get(currentPath.size() - 1).pos().getY() - dest.getY() >= 4
                && bot.blockPosition().distSqr(currentPath.get(currentPath.size() - 1).pos()) <= 4);
        if (caveTargetBelow && pathFailedToDescend && tryControlledCaveDigStep(dest)) {
            return;
        }
        if (hasLos || Math.abs(bot.getY() - dest.getY()) <= 2) {
            caveDigBudget = 0;
        }

        if (currentPath.isEmpty()) {
            double dy = dest.getY() - bot.getY();
            double horizDist = Math.hypot((dest.getX() + 0.5) - bot.getX(), (dest.getZ() + 0.5) - bot.getZ());
            if (dy >= 2.2 && horizDist <= 6.0) {
                waitingForElevatedTarget = true;
                repathCooldown = 25;
                lookAt(Vec3.atCenterOf(dest));
                return;
            }
            moveDirectlyTowardSafe(Vec3.atBottomCenterOf(dest), false);
            // Sprint-jump on open flat full-cube ground ONLY (never bunny-hop on slabs/stairs/snow/carpets!)
            if (bot.onGround() && !bot.isInWater() && bot.blockPosition().distSqr(dest) > 20.0
                && isFlatFullBlockFooting(bot.blockPosition())
                && Pathfinder.hasJumpHeadClearance(bot.serverLevel(), bot.blockPosition())
                && !isDangerousDropAhead(Vec3.atBottomCenterOf(dest))) {
                bot.setJumping(true);
            }
            checkStuck(dest, reportStuck);
            return;
        }

        // Check if partial A* path cannot reach an elevated target and we already reached its closest point
        Pathfinder.PathStep finalStep = currentPath.get(currentPath.size() - 1);
        if (dest.getY() - finalStep.pos().getY() >= 2 && bot.blockPosition().distSqr(finalStep.pos()) <= 3) {
            waitingForElevatedTarget = true;
            repathCooldown = 25;
            lookAt(Vec3.atCenterOf(dest));
            return;
        }

        Pathfinder.PathStep step = currentPath.get(pathIndex);
        BlockPos waypoint = step.pos();
        tryOpenDoorOrGate(waypoint);
        tryOpenDoorOrGate(waypoint.above());
        if (waypoint.getY() != bot.blockPosition().getY() || bot.onClimbable()) {
            tryOpenTrapdoorVertical(waypoint);
            tryOpenTrapdoorVertical(bot.blockPosition().above());
            tryOpenTrapdoorVertical(bot.blockPosition().below());
        }
        tryDeployBoatInWater(dest);

        // For PLACE_BRIDGE: NEVER step forward into thin air until the support block beneath waypoint is actually solid!
        if (step.type() == Pathfinder.StepType.PLACE_BRIDGE && bot.serverLevel().getBlockState(waypoint.below()).canBeReplaced()) {
            bot.zza = 0.0f;
            bot.setSprinting(false);
            bot.setShiftKeyDown(true);
            boolean placed = tryPlaceBlockAt(waypoint.below(), null);
            if (!placed) {
                // Placement failed (out of blocks or unreachable face) -> replan instead of walking off the edge!
                resetPath();
            }
            return;
        }

        Vec3 wpCenter = new Vec3(waypoint.getX() + 0.5, step.surfaceY(), waypoint.getZ() + 0.5);
        double dx = wpCenter.x - bot.getX();
        double dz = wpCenter.z - bot.getZ();
        boolean nextNeedsClimb = false;
        if (pathIndex + 1 < currentPath.size()) {
            Pathfinder.PathStep nextStep = currentPath.get(pathIndex + 1);
            nextNeedsClimb = nextStep.type() == Pathfinder.StepType.JUMP_STEP
                || nextStep.surfaceY() > step.surfaceY() + 0.1;
        }
        double horizTolSq = nextNeedsClimb ? 0.22 : 0.45;
        double vertTol = nextNeedsClimb ? 0.25 : 0.35;
        if (dx * dx + dz * dz < horizTolSq && Math.abs(step.surfaceY() - bot.getY()) < vertTol) {
            pathIndex++;
            if (pathIndex >= currentPath.size()) return;
            step = currentPath.get(pathIndex);
            waypoint = step.pos();
            wpCenter = new Vec3(waypoint.getX() + 0.5, step.surfaceY(), waypoint.getZ() + 0.5);
        }

        boolean allowIntentionalDrop = step.type() == Pathfinder.StepType.WATER_DROP
            || step.type() == Pathfinder.StepType.VEHICLE_DROP
            || step.type() == Pathfinder.StepType.MLG_WATER
            || step.type() == Pathfinder.StepType.MLG_BOAT
            || step.type() == Pathfinder.StepType.SAFE_DROP_FALL
            || step.type() == Pathfinder.StepType.SPRINT_JUMP;

        boolean onOrExitingLadder = bot.onClimbable()
            || Pathfinder.isClimbable(bot.serverLevel(), bot.blockPosition())
            || Pathfinder.isClimbable(bot.serverLevel(), bot.blockPosition().below());

        moveDirectlyTowardSafe(wpCenter, allowIntentionalDrop || onOrExitingLadder);
        if (onOrExitingLadder && waypoint.getY() >= bot.getY() - 0.1) {
            bot.setShiftKeyDown(false);
            Vec3 dm = bot.getDeltaMovement();
            // Extra upward + forward push so she smoothly clears the top rung of a ladder onto the roof
            double hLen = Math.hypot(dx, dz);
            double pushX = hLen > 0.05 ? (dx / hLen) * 0.18 : dm.x;
            double pushZ = hLen > 0.05 ? (dz / hLen) * 0.18 : dm.z;
            bot.setDeltaMovement(pushX, 0.28, pushZ);
        } else if (step.type() == Pathfinder.StepType.SPRINT_JUMP && bot.onGround()
            && Pathfinder.hasJumpHeadClearance(bot.serverLevel(), bot.blockPosition())) {
            // Jump cleanly BEFORE stepping off the takeoff block edge
            double hDist = Math.hypot(wpCenter.x - bot.getX(), wpCenter.z - bot.getZ());
            if (hDist <= 2.4 && hDist >= 0.9) {
                bot.jumpFromGround();
            }
        } else if ((step.type() == Pathfinder.StepType.JUMP_STEP || (step.surfaceY() - bot.getY()) > Pathfinder.MAX_AUTO_STEP)
            && bot.onGround()
            && Pathfinder.hasEntityClearance(bot.serverLevel(), bot.getX(), bot.getY() + Math.max(0.7, step.surfaceY() - bot.getY()), bot.getZ(), Pathfinder.ENTITY_WIDTH, Pathfinder.ENTITY_HEIGHT)) {
            // Jump cleanly ONLY when 2.5D step delta is genuinely in (0.60, 1.22] and headroom is clear!
            bot.setJumping(true);
        } else if (bot.onGround() && !bot.isInWater()
            && step.type() == Pathfinder.StepType.WALK
            && bot.blockPosition().distSqr(dest) > 25.0
            && (activeBehavior == ActiveBehavior.FOLLOW || activeBehavior == ActiveBehavior.GOTO || activeBehavior == ActiveBehavior.COMBAT)
            && isFlatFullBlockFooting(bot.blockPosition())
            && isFlatFullBlockFooting(waypoint)
            && Pathfinder.hasJumpHeadClearance(bot.serverLevel(), bot.blockPosition())
            && !isDangerousDropAhead(wpCenter)) {
            // Player-like sprint-jumping ONLY on clean full-cube flat terrain (no awkward hopping on stairs/slabs/snow!)
            bot.setJumping(true);
        }
        checkStuck(dest, reportStuck);
    }

    private boolean isFlatFullBlockFooting(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        return level.getBlockState(pos).isAir() && Pathfinder.isFullFlatBlock(level, pos.below());
    }

    private boolean hasBlockLineOfSight(BlockPos dest) {
        Vec3 from = bot.getEyePosition();
        Vec3 to = Vec3.atCenterOf(dest);
        BlockHitResult hit = bot.serverLevel().clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().distSqr(dest) <= 2.0;
    }

    /**
     * Strictly bounded cave-search digger:
     * - Only digs natural terrain (never player structures/containers)
     * - Requires a pickaxe/shovel (or Creative mode)
     * - Checks below for lava/void before digging
     * - Capped at 1 block per 12 ticks and max 24 blocks per attempt
     */
    private boolean tryControlledCaveDigStep(BlockPos dest) {
        if (caveDigBudget >= 24) return false;
        if (caveDigCooldown > 0) return true; // Busy pacing dig rhythm

        boolean creative = bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE;
        int toolSlot = findDigToolSlot();
        if (!creative && toolSlot < 0) return false;

        ServerLevel level = bot.serverLevel();
        BlockPos digTarget;
        if (bot.blockPosition().getY() > dest.getY() + 1) {
            // Step 1: Dig safely downward toward target Y depth (check 2 blocks below for lava/void!)
            BlockPos below = bot.blockPosition().below();
            if (Pathfinder.isHazard(level, below) || Pathfinder.isHazard(level, below.below())
                || level.getBlockState(below.below()).isAir()) {
                return false;
            }
            digTarget = below;
        } else {
            // Step 2: Same depth reached -> dig horizontally toward target!
            double dx = (dest.getX() + 0.5) - bot.getX();
            double dz = (dest.getZ() + 0.5) - bot.getZ();
            Direction dir = Math.abs(dx) >= Math.abs(dz)
                ? (dx >= 0 ? Direction.EAST : Direction.WEST)
                : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
            digTarget = bot.blockPosition().relative(dir);
            if (Pathfinder.isHazard(level, digTarget) || Pathfinder.isHazard(level, digTarget.below())) {
                return false;
            }
        }

        BlockState state = level.getBlockState(digTarget);
        if (state.isAir() || !NATURAL_DIGGABLE_TERRAIN.contains(state.getBlock())) {
            return false;
        }

        if (toolSlot >= 0) bot.getInventory().selected = toolSlot;
        lookAt(Vec3.atCenterOf(digTarget));
        bot.swing(InteractionHand.MAIN_HAND, true);
        SensitiveAuditManager.inspectBeforeBreak(level, digTarget, state, level.getBlockEntity(digTarget), "cave_search_dig");
        if (bot.gameMode.destroyBlock(digTarget)) {
            caveDigBudget++;
            caveDigCooldown = 12;
            resetPath();
            return true;
        }
        return false;
    }

    private int findDigToolSlot() {
        for (int i = 0; i < 9; i++) {
            Item item = bot.getInventory().getItem(i).getItem();
            if (item instanceof PickaxeItem || item instanceof ShovelItem) return i;
        }
        return -1;
    }

    /**
     * Cliff & lava edge guard: checks 0.85 blocks ahead in the movement direction.
     * Prevents accidentally walking off pillars, bridges, cliffs, or into lava unless intentionally jumping/dropping.
     */
    private boolean isDangerousDropAhead(Vec3 target) {
        if (bot.isInWater() || bot.isPassenger() || bot.onClimbable()
            || Pathfinder.isClimbable(bot.serverLevel(), bot.blockPosition())
            || Pathfinder.isClimbable(bot.serverLevel(), bot.blockPosition().below())
            || bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) {
            return false;
        }
        double dx = target.x - bot.getX();
        double dz = target.z - bot.getZ();
        double horiz = Math.hypot(dx, dz);
        if (horiz < 0.15) return false;

        double probeX = bot.getX() + (dx / horiz) * 0.85;
        double probeZ = bot.getZ() + (dz / horiz) * 0.85;
        int px = (int) Math.floor(probeX);
        int pz = (int) Math.floor(probeZ);
        BlockPos probe = new BlockPos(px, (int) Math.floor(bot.getY()), pz);
        ServerLevel level = bot.serverLevel();

        if (Pathfinder.isHazard(level, probe) || Pathfinder.isHazard(level, probe.below())) {
            return true;
        }
        // Safe if there is water within 3 blocks below OR a reachable standable surface in [botY - 3.05, botY + 1.22]
        for (int dy = 0; dy <= 3; dy++) {
            if (Pathfinder.isWater(level, probe.below(dy))) return false;
        }
        double surf = Pathfinder.findBestSurfaceInColumn(level, px, pz, bot.getY() - 3.05, bot.getY() + Pathfinder.MAX_JUMP_HEIGHT, bot.getY());
        return Double.isNaN(surf);
    }

    /**
     * Leg vs Hand/Eye Decoupling: projects a world-space movement vector onto bot's current yaw
     * into local (zza, xxa) inputs WITHOUT overwriting bot.setYRot()!
     * Enables backpedaling while shielding, strafing while aiming, and breaking out while watching threats.
     */
    void moveAlongWorldVector(Vec3 worldDir, boolean sprint, boolean sneak) {
        if (worldDir.horizontalDistanceSqr() < 0.001) return;
        Vec3 norm = new Vec3(worldDir.x, 0.0, worldDir.z).normalize();
        Vec3 probeTarget = bot.position().add(norm.scale(1.2));

        // Guard against cliffs, lava, and thorny berry bushes!
        if (bot.onGround() && isDangerousDropAhead(probeTarget)) {
            Vec3 left = new Vec3(-norm.z, 0.0, norm.x);
            if (!isDangerousDropAhead(bot.position().add(left.scale(1.2)))) {
                norm = left;
            } else {
                Vec3 right = new Vec3(norm.z, 0.0, -norm.x);
                if (!isDangerousDropAhead(bot.position().add(right.scale(1.2)))) {
                    norm = right;
                } else {
                    bot.zza = 0.0f;
                    bot.xxa = 0.0f;
                    bot.setSprinting(false);
                    return;
                }
            }
        }

        double yawRad = Math.toRadians(bot.getYRot());
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        double leftX = Math.cos(yawRad);
        double leftZ = Math.sin(yawRad);

        float forwardInput = (float) (norm.x * fwdX + norm.z * fwdZ);
        float strafeInput = (float) (norm.x * leftX + norm.z * leftZ);

        bot.zza = Mth.clamp(forwardInput, -1.0f, 1.0f);
        bot.xxa = Mth.clamp(strafeInput, -1.0f, 1.0f);
        bot.setShiftKeyDown(sneak);
        bot.setSprinting(sprint && combat.getSprintResetTicks() == 0 && !sneak && forwardInput > 0.55f);

        if (bot.horizontalCollision) {
            tryOpenDoorOrGateAlong(norm.x, norm.z);
            if (bot.onGround()) {
                if (canJumpStepAhead(norm.x, norm.z)) {
                    bot.setJumping(true);
                }
            } else if (bot.isInWater()) {
                BlockPos front = bot.blockPosition().relative(bot.getDirection());
                if (Pathfinder.isPassable(bot.serverLevel(), front.above())
                    && Pathfinder.isPassable(bot.serverLevel(), bot.blockPosition().above())) {
                    Vec3 dm = bot.getDeltaMovement();
                    bot.setDeltaMovement(dm.x, Math.max(dm.y, 0.35), dm.z);
                    bot.setJumping(true);
                }
            }
        }
    }

    private void moveDirectlyTowardSafe(Vec3 target, boolean allowIntentionalDrop) {
        if (!allowIntentionalDrop && bot.onGround() && isDangerousDropAhead(target)) {
            // Brake cleanly at cliff/pillar edge instead of walking off!
            bot.zza = 0.0f;
            bot.setSprinting(false);
            bot.setShiftKeyDown(true);
            Vec3 dm = bot.getDeltaMovement();
            bot.setDeltaMovement(dm.x * 0.15, dm.y, dm.z * 0.15);
            return;
        }
        bot.setShiftKeyDown(false);
        moveDirectlyToward(target);
    }

    /**
     * Only allow reflexive wall-jump on horizontalCollision when there is actually a reachable
     * step surface in (botY + 0.15, botY + MAX_JUMP_HEIGHT] ahead with clear overhead headroom.
     */
    private boolean canJumpStepAhead(double dirX, double dirZ) {
        ServerLevel level = bot.serverLevel();
        int tx = (int) Math.floor(bot.getX() + dirX * 0.7);
        int tz = (int) Math.floor(bot.getZ() + dirZ * 0.7);
        double surf = Pathfinder.findBestSurfaceInColumn(
            level, tx, tz, bot.getY() + 0.15, bot.getY() + Pathfinder.MAX_JUMP_HEIGHT, bot.getY() + 0.8
        );
        if (Double.isNaN(surf)) return false;
        double dy = surf - bot.getY();
        return Pathfinder.hasEntityClearance(level, bot.getX(), bot.getY() + Math.max(0.65, dy), bot.getZ(),
            Pathfinder.ENTITY_WIDTH, Pathfinder.ENTITY_HEIGHT);
    }

    void moveDirectlyToward(Vec3 target) {
        double dx = target.x - bot.getX();
        double dz = target.z - bot.getZ();
        float targetYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        bot.setYRot(targetYaw);
        bot.setYHeadRot(targetYaw);
        bot.yBodyRot = targetYaw;
        bot.zza = 1.0f;
        bot.setSprinting(true);
        if (bot.horizontalCollision) {
            double h = Math.hypot(dx, dz);
            if (h > 0.05) {
                tryOpenDoorOrGateAlong(dx / h, dz / h);
            }
            if (bot.onGround()) {
                if (h > 0.05 && canJumpStepAhead(dx / h, dz / h)) {
                    bot.setJumping(true);
                }
            } else if (bot.isInWater()) {
                // Vanilla water-to-shore hop: pop cleanly onto 1-block-tall docks/steps from shallow water!
                BlockPos front = bot.blockPosition().relative(bot.getDirection());
                if (Pathfinder.isPassable(bot.serverLevel(), front.above())
                    && Pathfinder.isPassable(bot.serverLevel(), bot.blockPosition().above())) {
                    Vec3 dm = bot.getDeltaMovement();
                    bot.setDeltaMovement(dm.x, Math.max(dm.y, 0.35), dm.z);
                    bot.setJumping(true);
                }
            }
        }
    }

    private void checkStuck(BlockPos dest, boolean reportStuck) {
        // Measure HORIZONTAL displacement squared so vertical water-bobbing never masks being wedged under docks/signs!
        double dx = bot.getX() - lastCheckPos.x;
        double dz = bot.getZ() - lastCheckPos.z;
        double horizDistSq = dx * dx + dz * dz;
        if (horizDistSq < 0.04) {
            stuckTicks++;
            if (stuckTicks >= 24) {
                stuckTicks = 0;
                recoveryAttempts++;

                long expireAt = System.currentTimeMillis() + 25_000L;
                // Blacklist BOTH the blocked waypoint AND the block directly in front so A* detours around docks/fences!
                if (!currentPath.isEmpty() && pathIndex < currentPath.size()) {
                    failedWaypoints.put(currentPath.get(pathIndex).pos().immutable(), expireAt);
                }
                BlockPos front = bot.blockPosition().relative(bot.getDirection());
                failedWaypoints.put(front.immutable(), expireAt);

                // Compute lateral + slight backward unwedge direction to escape overhangs/pillars cleanly
                Vec3 forward = Vec3.directionFromRotation(0.0f, bot.getYRot());
                double sideSign = (recoveryAttempts % 2 == 0) ? 1.0 : -1.0;
                Vec3 lateral = new Vec3(-forward.z * sideSign, 0.0, forward.x * sideSign);
                unwedgeDir = lateral.scale(0.85).subtract(forward.scale(0.55)).normalize();
                unwedgeTicks = 10;

                bot.setJumping(true);
                resetPath();

                if (recoveryAttempts >= 3) {
                    recoveryAttempts = 0;
                    // Hard Circuit-Breaker: abort non-critical wedged sub-goals immediately!
                    wanderPos = null;
                    wanderFriendUuid = null;
                    forageBerryPos = null;
                    bucketRefillWaterPos = null;
                    committedPickupUuid = null;
                    if (activeBehavior == ActiveBehavior.GOTO) {
                        bb.gotoPos = null;
                    }
                    String blocker = BuiltInRegistries.BLOCK.getKey(bot.serverLevel().getBlockState(front).getBlock()).getPath();
                    if (reportStuck || activeBehavior == ActiveBehavior.FOLLOW) {
                        BridgeServer.emitActionEvent(bot, "stuck",
                            "多次尝试受阻已熔断改道(前方方块:" + blocker + ")，目标=" + dest.toShortString() + "，当前=" + bot.blockPosition().toShortString());
                    }
                }
            }
        } else {
            lastCheckPos = bot.position();
            stuckTicks = 0;
            recoveryAttempts = 0;
        }
    }

    /**
     * During active PvP, briefly call out missing key tactical supplies (at most once per 40s).
     */
    void checkPvpLowSupply(LivingEntity opponent) {
        long now = System.currentTimeMillis();
        if (now - lastPvpSupplyNotifyMs < 40_000L) return;
        if (bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) return;

        var inv = bot.getInventory();
        int arrows = WeaponArsenal.countArrows(inv);
        boolean hasRangedNoInfinity = false;
        for (WeaponArsenal.WeaponEntry e : arsenal.getEntries()) {
            if ((e.kind() == WeaponArsenal.WeaponKind.BOW && e.infinity() == 0)
                || (e.kind() == WeaponArsenal.WeaponKind.CROSSBOW && !e.charged())) {
                hasRangedNoInfinity = true;
                break;
            }
        }

        String msg = null;
        if (hasRangedNoInfinity && arrows == 0) {
            msg = "PVP中没箭了，远程武器暂时打不了，只能切近战硬拼";
        } else if (bot.getHealth() < 12.0f && !hasAnyFoodInInventory()) {
            msg = String.format("PVP中血量降到 %.1f，但背包里没吃的回血了", bot.getHealth());
        } else if (TacticalCombatSystem.isEnemyAimingRanged(opponent)
            && !(bot.getOffhandItem().getItem() instanceof net.minecraft.world.item.ShieldItem)) {
            msg = "对手在拉弓瞄我，但我现在没有盾牌可以挡箭";
        }

        if (msg != null) {
            lastPvpSupplyNotifyMs = now;
            BridgeServer.emitActionEvent(bot, "pvp_low_supply", msg);
        }
    }

    private void lookAt(Vec3 pos) {
        Vec3 eye = bot.getEyePosition();
        double dx = pos.x - eye.x;
        double dy = pos.y - eye.y;
        double dz = pos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        bot.setXRot(Mth.clamp(pitch, -90.0f, 90.0f));
    }

    private void clearInputs() {
        bot.xxa = 0.0f;
        bot.zza = 0.0f;
        bot.setJumping(false);
        bot.setSprinting(false);
        bot.setShiftKeyDown(false);
    }

    private void clearBlockTask() {
        blockTask = BlockTaskType.NONE;
        blockTaskPos = null;
        blockTaskItem = null;
        pillarRemaining = 0;
        pillarTargetPos = null;
        pillarAirTicks = 0;
    }

    private void resetPath() {
        currentPath = Collections.emptyList();
        pathIndex = 0;
        repathCooldown = 0;
        lastPathGoal = null;
    }

    private void pruneOldThreats() {
        long now = System.currentTimeMillis();
        lastDamageNotifyMs.entrySet().removeIf(e -> (now - e.getValue()) > 60_000L);
    }

    private void selectBestWeapon() {
        arsenal.refreshIfNeeded(bot.getInventory());
        int bestSlot = bot.getInventory().selected;
        int bestScore = 0;
        for (int i = 0; i < 9; i++) {
            int sc = WeaponArsenal.staticWeaponScore(bot.getInventory().getItem(i));
            if (sc > bestScore) {
                bestScore = sc;
                bestSlot = i;
            }
        }
        bot.getInventory().selected = bestSlot;
    }

    private boolean selectBlockItem(@Nullable String preferredItemId) {
        if (preferredItemId != null && !preferredItemId.isBlank()) {
            ResourceLocation rl = ResourceLocation.tryParse(preferredItemId);
            if (rl != null) {
                Item wanted = BuiltInRegistries.ITEM.getValue(rl);
                for (int i = 0; i < 9; i++) {
                    if (bot.getInventory().getItem(i).is(wanted)) {
                        bot.getInventory().selected = i;
                        return true;
                    }
                }
                if (bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE && wanted instanceof BlockItem) {
                    bot.getInventory().setItem(bot.getInventory().selected, new ItemStack(wanted, 64));
                    return true;
                }
            }
        }
        for (int i = 0; i < 9; i++) {
            ItemStack stack = bot.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof BlockItem) {
                bot.getInventory().selected = i;
                return true;
            }
        }
        if (bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) {
            bot.getInventory().setItem(bot.getInventory().selected, new ItemStack(Items.COBBLESTONE, 64));
            return true;
        }
        return false;
    }

    /**
     * Non-urgent idle behavior: when carrying an empty bucket (and no water bucket in hotbar),
     * walk to the nearest source water block within 12 blocks and refill it for MLG/fire safety.
     */
    private boolean tickIdleBucketRefill() {
        var inv = bot.getInventory();
        int emptyBucketSlot = InventoryManager.findEmptyBucketInHotbar(inv);
        if (emptyBucketSlot < 0) {
            // Check main inventory (9..35) and promote an empty bucket to hotbar if found
            for (int i = 9; i < 36; i++) {
                if (inv.getItem(i).is(Items.BUCKET)) {
                    int targetHotbar = 4;
                    if (inv.getItem(targetHotbar).is(Items.WATER_BUCKET)) targetHotbar = 8;
                    ItemStack tmp = inv.getItem(targetHotbar).copy();
                    inv.setItem(targetHotbar, inv.getItem(i).copy());
                    inv.setItem(i, tmp);
                    emptyBucketSlot = targetHotbar;
                    break;
                }
            }
        }
        if (emptyBucketSlot < 0) {
            bucketRefillWaterPos = null;
            return false;
        }

        ServerLevel level = bot.serverLevel();
        if (bucketRefillWaterPos == null) {
            if (bucketRefillCooldown > 0) return false;
            bucketRefillWaterPos = findNearestWaterSource(level, bot.blockPosition(), 12);
            if (bucketRefillWaterPos == null) {
                bucketRefillCooldown = 100; // Retry in 5s
                return false;
            }
            bucketRefillTimeout = 120; // 6s max effort
        }

        if (--bucketRefillTimeout <= 0 || !isSourceWater(level, bucketRefillWaterPos)) {
            bucketRefillWaterPos = null;
            bucketRefillCooldown = 100;
            return false;
        }

        double dist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(bucketRefillWaterPos));
        if (dist <= 3.8) {
            inv.selected = emptyBucketSlot;
            lookAt(Vec3.atCenterOf(bucketRefillWaterPos));
            bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
            bot.swing(InteractionHand.MAIN_HAND, true);
            // Fallback if vanilla raycast clipped an edge block
            if (bot.getMainHandItem().is(Items.BUCKET) && isSourceWater(level, bucketRefillWaterPos)) {
                ItemStack held = bot.getMainHandItem();
                if (held.getCount() == 1) {
                    inv.setItem(emptyBucketSlot, new ItemStack(Items.WATER_BUCKET));
                } else {
                    held.shrink(1);
                    if (!inv.add(new ItemStack(Items.WATER_BUCKET))) {
                        bot.drop(new ItemStack(Items.WATER_BUCKET), false);
                    }
                }
                level.setBlock(bucketRefillWaterPos, Blocks.AIR.defaultBlockState(), 3);
            }
            bucketRefillWaterPos = null;
            bucketRefillCooldown = 60;
            return true;
        }

        hasIdleAnchor = false;
        navigateToward(bucketRefillWaterPos, false, false);
        return true;
    }

    private static boolean isSourceWater(ServerLevel level, BlockPos pos) {
        var fluid = level.getFluidState(pos);
        return fluid.isSource() && fluid.is(net.minecraft.tags.FluidTags.WATER);
    }

    @Nullable
    private static BlockPos findNearestWaterSource(ServerLevel level, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = 2; dy >= -3; dy--) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (isSourceWater(level, pos) && !Pathfinder.isHazard(level, pos.above())) {
                        double dSq = pos.distSqr(origin);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = pos.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean hasAnyFoodInInventory() {
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.has(DataComponents.FOOD)) return true;
        }
        for (ItemStack st : inv.offhand) {
            if (!st.isEmpty() && st.has(DataComponents.FOOD)) return true;
        }
        return false;
    }

    /**
     * 4-Tier Non-Destructive Food Foraging (strictly lower priority than FLEE & COMBAT):
     * Tier 1: Pick up dropped edible items within 12 blocks.
     * Tier 2: Right-click harvest ripe sweet berry bushes within 16 blocks (0 block breaking).
     * Tier 3: Hunt wild, newly-spawned, unnamed passive food animals within 18 blocks.
     * Tier 4: Notify Brain (60s dedup) to naturally ask nearby players for food if nothing found.
     */
    private void tickForageFood() {
        ServerLevel level = bot.serverLevel();

        // Tier 1: Dropped edible items within 12 blocks
        List<ItemEntity> foodDrops = level.getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(12.0, 4.0, 12.0),
            e -> e.isAlive() && !e.hasPickUpDelay() && !e.getItem().isEmpty()
                && e.getItem().has(DataComponents.FOOD)
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && !isDangerousDropAhead(e.position())
        );
        if (!foodDrops.isEmpty()) {
            foodDrops.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
            ItemEntity drop = foodDrops.get(0);
            lookAt(drop.position());
            if (bot.distanceTo(drop) <= 1.6) {
                drop.playerTouch(bot);
            } else {
                navigateToward(drop.blockPosition(), false, false);
            }
            return;
        }

        // Tier 2: Ripe Sweet Berry Bushes within 16 blocks (non-destructive right-click harvest, with timeout + blacklist!)
        long nowMs = System.currentTimeMillis();
        failedForagePositions.entrySet().removeIf(e -> e.getValue() < nowMs);
        if (forageBerryPos != null) {
            BlockState bs = level.getBlockState(forageBerryPos);
            if (!(bs.getBlock() instanceof SweetBerryBushBlock) || bs.getValue(SweetBerryBushBlock.AGE) < 2) {
                forageBerryPos = null;
                forageBerryTimeout = 0;
            } else if (--forageBerryTimeout <= 0) {
                // Unreachable or failed harvest -> blacklist this bush for 45s so we never loop on it!
                failedForagePositions.put(forageBerryPos.immutable(), nowMs + 45_000L);
                forageBerryPos = null;
            }
        }
        if (forageBerryPos == null && forageScanCooldown == 0) {
            forageBerryPos = findNearestRipeBerryBush(level, bot.blockPosition(), 16, failedForagePositions);
            if (forageBerryPos != null) {
                forageBerryTimeout = 100; // 5s max per bush
            } else {
                forageScanCooldown = 40;
            }
        }
        if (forageBerryPos != null) {
            double dist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(forageBerryPos));
            if (dist <= 3.6) {
                lookAt(Vec3.atCenterOf(forageBerryPos));
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(forageBerryPos), Direction.UP, forageBerryPos, false);
                var res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                bot.swing(InteractionHand.MAIN_HAND, true);
                if (!res.consumesAction()) {
                    // Protected / obstructed bush -> blacklist for 45s instead of retrying forever!
                    failedForagePositions.put(forageBerryPos.immutable(), nowMs + 45_000L);
                }
                // Brief pause next tick lets Tier 1 immediately spot & pick up the dropped sweet_berries ItemEntity!
                forageBerryPos = null;
                forageBerryTimeout = 0;
            } else {
                // Walk to a safe standable block OUTSIDE the berry bush (never step into the thorns!)
                BlockPos approachPos = findSafeStandableAdjacent(level, forageBerryPos);
                if (approachPos == null) {
                    failedForagePositions.put(forageBerryPos.immutable(), nowMs + 45_000L);
                    forageBerryPos = null;
                } else {
                    navigateToward(approachPos, false, false);
                }
            }
            return;
        }

        // Tier 3: Hunt wild, unnamed, non-persistent, newly-spawned food animals (strict pet protection!)
        List<LivingEntity> prey = level.getEntitiesOfClass(
            LivingEntity.class, bot.getBoundingBox().inflate(18.0, 4.0, 18.0),
            e -> e.isAlive()
                && (e instanceof Cow || e instanceof Pig || e instanceof Sheep || e instanceof Chicken || e instanceof Rabbit)
                && !e.hasCustomName()
                && (!(e instanceof Mob m) || !m.isPersistenceRequired())
                && e.tickCount <= 6000
                && bot.hasLineOfSight(e)
        );
        if (!prey.isEmpty()) {
            prey.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
            LivingEntity target = prey.get(0);
            selectBestWeapon();
            lookAt(target.getEyePosition());
            double reach = distanceToHitbox(target);
            if (reach <= 3.2) {
                if (combat.getAttackCooldownTicks() == 0 && bot.getAttackStrengthScale(0.0f) >= 1.0f) {
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    bot.attack(target);
                    combat.setAttackCooldownTicks(Math.max(4, (int) Math.ceil(bot.getCurrentItemAttackStrengthDelay())));
                }
            } else {
                navigateToward(target.blockPosition(), false, false);
            }
            return;
        }

        // Tier 3.5: Distant Forage Roaming (expand outward up to 48 blocks from homeAnchor to find food, then return home!)
        needReturnHomeAfterForage = true;
        if (forageRoamPos != null) {
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(forageRoamPos)) <= 2.5 || --forageRoamTimeout <= 0) {
                forageRoamPos = null;
            } else {
                hasIdleAnchor = false;
                navigateToward(forageRoamPos, false, false);
                return;
            }
        } else {
            BlockPos anchor = homeAnchor != null ? homeAnchor : bot.blockPosition();
            for (int attempt = 0; attempt < 10; attempt++) {
                double ang = bot.getRandom().nextDouble() * Math.PI * 2.0;
                double r = 16.0 + bot.getRandom().nextDouble() * 14.0;
                int cx = (int) Math.round(bot.getX() + Math.cos(ang) * r);
                int cz = (int) Math.round(bot.getZ() + Math.sin(ang) * r);
                BlockPos cand = new BlockPos(cx, bot.blockPosition().getY(), cz);
                if (cand.distSqr(anchor) > 48.0 * 48.0) continue;
                for (int dy = 4; dy >= -4; dy--) {
                    BlockPos test = cand.offset(0, dy, 0);
                    if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test)
                        && !Pathfinder.isHazard(level, test.below()) && !Pathfinder.isWater(level, test)
                        && !Pathfinder.isWater(level, test.below())) {
                        forageRoamPos = test;
                        forageRoamTimeout = 180; // ~9s per distant forage leg
                        navigateToward(forageRoamPos, false, false);
                        return;
                    }
                }
            }
        }

        // Tier 4: Fallback — notify Brain ONLY when genuinely idle (no active follow/goto/task/recent combat!)
        long now = System.currentTimeMillis();
        boolean genuinelyIdle = (recentCombatTicks == 0 && bb.gotoPos == null && bb.followTargetName == null && blockTask == BlockTaskType.NONE);
        if (genuinelyIdle && now - lastHungryNotifyMs > 60_000L) {
            boolean playerNearby = !level.getEntitiesOfClass(
                ServerPlayer.class, bot.getBoundingBox().inflate(24.0),
                p -> p.isAlive() && !(p instanceof AgentPlayer)
            ).isEmpty();
            if (playerNearby) {
                lastHungryNotifyMs = now;
                BridgeServer.emitActionEvent(bot, "hungry_no_food",
                    String.format("饱食度仅剩 %d、HP %.1f，背包里没有食物，且附近 18 格内没找到掉落物/浆果/野生动物",
                        bot.getFoodData().getFoodLevel(), bot.getHealth()));
            }
        }
    }

    @Nullable
    private static BlockPos findSafeStandableAdjacent(ServerLevel level, BlockPos target) {
        int[][] dirs = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {1, 1}, {-1, 1}, {1, -1}, {-1, -1}};
        for (int[] d : dirs) {
            for (int dy = 1; dy >= -1; dy--) {
                BlockPos p = target.offset(d[0], dy, d[1]);
                if (Pathfinder.isStandable(level, p, false) && !Pathfinder.isHazard(level, p)
                    && !Pathfinder.isHazard(level, p.below()) && !Pathfinder.isWater(level, p)) {
                    return p;
                }
            }
        }
        return null;
    }

    /**
     * Universal Movement & Water-Spin Watchdog:
     * Monitors net horizontal displacement across ALL mobile behaviors (combat, flee, forage, pickup, follow, goto, wander).
     * If Deepseek spins in place in water or wedges against obstacles for 3s while NOT intentionally holding ground,
     * forces a dry-shore escape or lateral unwedge, blacklists the unreachable sub-goal, and emits explicit 'unreachable' feedback!
     */
    private void tickUniversalMotionWatchdog(ActiveBehavior current, @Nullable LivingEntity combatTarget) {
        boolean intentionallyStationary = (current == ActiveBehavior.IDLE && wanderPos == null && wanderFriendUuid == null && returnHomePos == null)
            || current == ActiveBehavior.EAT_FOOD
            || current == ActiveBehavior.PILLAR_UP
            || bot.isPassenger()
            || bot.isBlocking()
            || combat.getRangedDrawTicks() > 0
            || (current == ActiveBehavior.COMBAT && combatTarget != null && distanceToHitbox(combatTarget) <= 3.4);

        if (intentionallyStationary) {
            watchdogTicks = 0;
            watchdogStrikeCount = 0;
            watchdogAnchorPos = bot.position();
            return;
        }

        if (watchdogTicks == 0) {
            watchdogAnchorPos = bot.position();
        }
        watchdogTicks++;
        if (watchdogTicks < 60) return; // 3.0s rolling window

        double dx = bot.getX() - watchdogAnchorPos.x;
        double dz = bot.getZ() - watchdogAnchorPos.z;
        double netHorizSq = dx * dx + dz * dz;
        watchdogTicks = 0;
        watchdogAnchorPos = bot.position();

        if (netHorizSq >= 1.44) { // Moved >= 1.2 blocks net -> healthy progress!
            watchdogStrikeCount = 0;
            return;
        }

        watchdogStrikeCount++;
        // Strike 1+: If spinning in water, immediately escape to nearest dry shore!
        if (bot.isInWater()) {
            BlockPos shore = findNearestSafeShore(bot.serverLevel(), bot.blockPosition(), 8);
            if (shore != null) {
                waterEscapeShorePos = shore;
                waterEscapeTicks = 35;
                resetPath();
                if (watchdogStrikeCount < 2) return;
            }
        }

        // Lateral unwedge + abort unreachable sub-goals after 2 consecutive 3s stalls (6s total)
        Vec3 forward = Vec3.directionFromRotation(0.0f, bot.getYRot());
        double side = (watchdogStrikeCount % 2 == 0) ? 1.0 : -1.0;
        unwedgeDir = new Vec3(-forward.z * side, 0.0, forward.x * side).subtract(forward.scale(0.5)).normalize();
        unwedgeTicks = 12;
        resetPath();

        if (watchdogStrikeCount >= 2) {
            watchdogStrikeCount = 0;
            String targetDesc = current.name();
            if (current == ActiveBehavior.GOTO && bb.gotoPos != null) {
                targetDesc = "目标坐标 " + bb.gotoPos.toShortString();
                bb.gotoPos = null;
            } else if (current == ActiveBehavior.PICKUP_ITEM) {
                committedPickupUuid = null;
            } else if (current == ActiveBehavior.FORAGE_FOOD) {
                if (forageBerryPos != null) {
                    failedForagePositions.put(forageBerryPos.immutable(), System.currentTimeMillis() + 45_000L);
                    forageBerryPos = null;
                }
                forageRoamPos = null;
            } else if (current == ActiveBehavior.IDLE) {
                wanderPos = null;
                wanderFriendUuid = null;
                returnHomePos = null;
            }
            if (current == ActiveBehavior.GOTO || current == ActiveBehavior.FOLLOW || current == ActiveBehavior.COMBAT) {
                BridgeServer.emitActionEvent(bot, "unreachable",
                    String.format("在 %s 阶段持续 6 秒无法有效位移（可能地形阻挡或水域卡位），已主动脱困并放弃当前不可达路线", targetDesc));
            }
        }
    }

    @Nullable
    private static BlockPos findNearestRipeBerryBush(ServerLevel level, BlockPos origin, int radius, Map<BlockPos, Long> blacklist) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dz = -radius; dz <= radius; dz += 2) {
                for (int dy = 2; dy >= -2; dy--) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (blacklist.containsKey(pos)) continue;
                    BlockState bs = level.getBlockState(pos);
                    if (bs.getBlock() instanceof SweetBerryBushBlock && bs.getValue(SweetBerryBushBlock.AGE) >= 2) {
                        double dSq = pos.distSqr(origin);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = pos.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private void pickupNearbyItems() {
        // Freeze automatic item pickup when waiting for a Loyalty Trident to return and only 1 slot is free!
        if (isTridentReturnLocked() && WeaponArsenal.countEmptyMainSlots(bot.getInventory()) <= 1) {
            return;
        }
        List<ItemEntity> items = bot.serverLevel().getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(1.5, 0.8, 1.5),
            e -> e.isAlive() && !e.hasPickUpDelay() && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
        );
        for (ItemEntity item : items) {
            item.playerTouch(bot);
        }
    }
}
