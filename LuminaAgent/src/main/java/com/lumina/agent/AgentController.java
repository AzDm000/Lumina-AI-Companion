package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.Rabbit;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Clean, Modularized 20Hz Agent Orchestrator (v2.0 — Common-Currency Utility & Zero Physics Cheats):
 * - Decomposed into SubjectiveWorldView, GazeController, MovementExecutor, LoadoutPrepPlanner,
 *   CompanionDirector, EpisodicJourneySketch, EphemeralBlockTracker, TacticalCombatSystem & CombatBehavior.
 * - Uses Common-Currency Time-Discounted Utility with a Survival Control Barrier:
 *   U(task) = clamp01((V * M_social) / (tau + T_finish)) vs U(survival_barrier).
 *   Naturally emerges finishing the last 0.6s of mining an ore for a liked friend before fighting a zombie!
 * - Zero setPos(), zero setDeltaMovement() cheats, zero 1-tick block deletion, zero 0-tick food swallowing,
 *   zero duplicate A* caches, and zero PvP-cancelling efficiency watchdogs!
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
        FORAGE_FOOD,
        AUTONOMY,
        CLEANUP_FOOTPRINT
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
    private final SubjectiveWorldView worldView = new SubjectiveWorldView();
    private final GazeController gaze = new GazeController();
    private final CompanionDirector companion = new CompanionDirector();
    private final LoadoutPrepPlanner loadoutPrep = new LoadoutPrepPlanner();
    private final WorkstationSession workstationSession = new WorkstationSession();
    private final EpisodicJourneySketch journeySketch = new EpisodicJourneySketch();
    private final PlayerSabotageTracker sabotageTracker = new PlayerSabotageTracker();
    private final GoalContractManager goalContracts = new GoalContractManager();
    private final WeaponArsenal arsenal = new WeaponArsenal();
    private final TacticalBlackboard tacticalBlackboard = new TacticalBlackboard();
    private final TacticalCombatSystem tacticalCombat = new TacticalCombatSystem();
    private final ChannelArbiter arbiter = new ChannelArbiter();
    private final MovementExecutor movementExecutor = new MovementExecutor();
    private final FallMitigation fallMitigation = new FallMitigation();
    private final FoodProvisioner foodProvisioner = new FoodProvisioner();
    private final AutonomyEngine autonomyEngine = new AutonomyEngine();
    private final CombatBehavior combat;
    private ActiveBehavior activeBehavior = ActiveBehavior.IDLE;
    private int activeBehaviorDwellTicks = 0;
    static final double BEHAVIOR_HYSTERESIS_BONUS = 0.055;
    static final int MIN_LATERAL_DWELL_TICKS = 12;

    private static final class PendingCalloutSweep {
        final UUID senderUuid;
        final String senderName;
        final boolean isAdmin;
        final String message;
        final boolean isAdminCommand;
        @Nullable final String adminTurnId;
        final float startYaw;
        int ticksRemaining;

        PendingCalloutSweep(
            UUID senderUuid, String senderName, boolean isAdmin, String message,
            boolean isAdminCommand, @Nullable String adminTurnId, float startYaw, int ticks
        ) {
            this.senderUuid = senderUuid;
            this.senderName = senderName;
            this.isAdmin = isAdmin;
            this.message = message;
            this.isAdminCommand = isAdminCommand;
            this.adminTurnId = adminTurnId;
            this.startYaw = startYaw;
            this.ticksRemaining = ticks;
        }
    }
    @Nullable private PendingCalloutSweep pendingCalloutSweep = null;
    @Nullable private Vec3 pendingRequestedLookPoint = null;
    private int pendingRequestedLookTicks = 0;

    // Speech-Motor Gate buffer (defers outbound chat ONLY during split-second MLG/parkour/swing micro-frames)
    private record PendingSpeech(String text, long enqueuedAtMs) {}
    private final Deque<PendingSpeech> speechBuffer = new ArrayDeque<>(4);

    private int senseCooldown = 0;
    private int visualSweepCooldown = 0;
    private int journeySampleCooldown = 0;
    private int recentCombatTicks = 0;
    private long lastPvpSupplyNotifyMs = 0L;

    // Sparse System 2 tactical_shift detector
    private long lastTacticalShiftMs = 0L;
    private boolean lastEncirclementHigh = false;
    private boolean selfHpLow = false;
    @Nullable private UUID lastTacticalTargetUuid = null;
    @Nullable private String lastOpponentHpBand = null;
    private long stalemateLastSampleMs = 0L;
    private double stalematePrevDist = 0.0;
    private double stalemateSignedClosingVelEma = 0.0;
    private double stalemateAccumSec = 0.0;
    private final Set<UUID> habitShiftNotified = ConcurrentHashMap.newKeySet();

    // Active block/pillar/explicit-eat task state + FIFO explicit block action queue (never overwrites multi-block requests!)
    public record QueuedBlockAction(
        BlockTaskType type, BlockPos pos, @Nullable String itemId, String reason, String requester
    ) {}

    /**
     * Pure-State Container Drain Exhaustion Guard (zero magic timers!):
     * Only marks a container's drain pass exhausted when a real open-menu pass completed with
     * {@code movedAny == false && stillHasItems == true} (backpack genuinely 100% full of non-evictable valuables),
     * keyed by {@code invFingerprint}. Combat interruptions ({@code Status.FAILED}) NEVER mark exhaustion,
     * and any subsequent inventory change automatically invalidates the fingerprint!
     */
    static final class DrainExhaustionGuard {
        @Nullable private BlockPos exhaustedPos = null;
        private int exhaustedInvFingerprint = 0;

        boolean isExhausted(BlockPos pos, int invFingerprint) {
            return exhaustedPos != null && exhaustedPos.equals(pos) && exhaustedInvFingerprint == invFingerprint;
        }

        void recordCompletedPass(BlockPos pos, boolean movedAny, boolean stillHasItems, int invFingerprint) {
            if (stillHasItems && !movedAny) {
                exhaustedPos = pos.immutable();
                exhaustedInvFingerprint = invFingerprint;
            } else if (exhaustedPos != null && exhaustedPos.equals(pos)) {
                exhaustedPos = null;
            }
        }

        void clear() {
            exhaustedPos = null;
        }
    }

    private final Deque<QueuedBlockAction> blockTaskQueue = new ArrayDeque<>(16);
    private final DrainExhaustionGuard drainExhaustionGuard = new DrainExhaustionGuard();
    private int completedQueuedActionsInBatch = 0;
    private BlockTaskType blockTask = BlockTaskType.NONE;
    @Nullable private BlockPos blockTaskPos;
    @Nullable private String blockTaskItem;
    private String blockTaskReason = "";
    private String blockTaskRequester = "";
    private int blockTaskNoProgressTicks = 0;
    private double blockTaskBestDistSq = Double.POSITIVE_INFINITY;
    private long lastLocalTrapCheckMs = 0L;
    @Nullable private BlockPos cleanupTrackedPos = null;
    private double cleanupBestDistSq = Double.POSITIVE_INFINITY;
    private int cleanupStallTicks = 0;
    private int pillarRemaining = 0;
    private boolean pillarStepMidair = false;
    private int pillarAirTicks = 0;
    private int pillarStallTicks = 0;
    private int pillarLastY = Integer.MIN_VALUE;
    private int explicitEatRemaining = 0;

    // Boat crossing lifecycle (deploy -> row -> dismount & reclaim own boat)
    @Nullable private UUID lastOwnedBoatUuid = null;
    private long reclaimBoatUntilMs = 0L;

    // Follow & pickup hysteresis
    @Nullable private UUID committedPickupUuid = null;
    private long pickupCommitUntilMs = 0L;
    private boolean followEngaged = false;
    @Nullable private String lastFollowDimension = null;
    private boolean portalHintSentForCurrentDim = false;
    private double lastTrackedPlayerDist = -1.0;
    private Vec3 lastTrackedPlayerPos = Vec3.ZERO;
    private int playerRecedingTicks = 0;
    private long lastEvasionNotifyMs = 0L;

    // Idle wandering, Overworld home gravity, bucket refill & forage
    @Nullable private BlockPos overworldFallbackAnchor = null;
    private int awayFromHomeTicks = 0;
    private double awayFromHomeFrac = 0.0;
    private final HomesteadManager homesteadManager;
    @Nullable private BlockPos wanderPos = null;
    @Nullable private UUID wanderFriendUuid = null;
    private int wanderCooldown = 80;
    private int wanderTimeout = 0;
    private int sectorWanderCooldown = 500;
    private int idleLookCooldown = 0;
    private float idleTargetYaw = 0.0f;
    private float idleTargetPitch = 0.0f;
    @Nullable private BlockPos currentSearchWaypoint = null;
    private int searchWaypointTimeout = 0;

    @Nullable private BlockPos bucketRefillWaterPos = null;
    private int bucketRefillTimeout = 0;
    private int bucketRefillCooldown = 0;
    @Nullable private BlockPos fireWaterPickupPos = null;
    private int fireWaterPickupDelay = 0;
    private int fireWaterPickupRetries = 0;
    @Nullable private BlockPos drainSessionPos = null;
    private int drainSessionStartFp = 0;

    @Nullable private BlockPos forageBerryPos = null;
    private int forageBerryTimeout = 0;
    private int forageScanCooldown = 0;
    @Nullable private BlockPos forageRoamPos = null;
    private int forageRoamTimeout = 0;
    private final Map<BlockPos, Long> failedForagePositions = new ConcurrentHashMap<>();
    private boolean needReturnHomeAfterForage = false;
    @Nullable private BlockPos returnHomePos = null;
    private int returnHomeTimeout = 0;
    private long lastHungryNotifyMs = 0L;

    // Passive displacement & damage notification
    private final Map<UUID, Long> lastDamageNotifyMs = new ConcurrentHashMap<>();
    private int pickupCooldown = 0;
    private Vec3 lastIdleAnchorPos = Vec3.ZERO;
    private boolean hasIdleAnchor = false;
    private int recentActiveTicks = 0;
    private long lastPassiveMoveEmitMs = 0L;
    @Nullable private Vec3 pendingPassiveOrigin = null;
    private long pendingPassiveAtMs = 0L;
    private double pendingPassiveDist = 0.0;
    private String pendingPassiveCause = "";
    private static final long PASSIVE_DAMAGE_WINDOW_MS = 4_000L;
    private static final long PASSIVE_EMIT_COOLDOWN_MS = 20_000L;

    public AgentController(AgentPlayer bot) {
        this.bot = bot;
        this.homesteadManager = HomesteadManager.forAgentName(bot.getGameProfile().getName());
        this.worldView.bindHomestead(this.homesteadManager);
        this.tacticalBlackboard.bindHomestead(this.homesteadManager);
        this.autonomyEngine.bindHomestead(this.homesteadManager);
        this.combat = new CombatBehavior(this, bot);
    }

    public HomesteadManager getHomesteadManager() { return homesteadManager; }

    public SubjectiveWorldView getWorldView() { return worldView; }
    public GazeController getGaze() { return gaze; }
    public CompanionDirector getCompanion() { return companion; }
    public WorkstationSession getWorkstationSession() { return workstationSession; }
    public LoadoutPrepPlanner getLoadoutPrep() { return loadoutPrep; }
    public EpisodicJourneySketch getJourneySketch() { return journeySketch; }
    public PlayerSabotageTracker getSabotageTracker() { return sabotageTracker; }
    public WeaponArsenal getArsenal() { return arsenal; }
    public ChannelArbiter getArbiter() { return arbiter; }
    public AgentBlackboard getBlackboard() { return bb; }
    public GoalContractManager getGoalContracts() { return goalContracts; }
    public TacticalCombatSystem getTacticalCombat() { return tacticalCombat; }
    public TacticalBlackboard getTacticalBlackboard() { return tacticalBlackboard; }
    public CombatBehavior getCombatBehavior() { return combat; }
    public AutonomyEngine getAutonomyEngine() { return autonomyEngine; }
    public MovementExecutor getMovementExecutor() { return movementExecutor; }
    public ActiveBehavior getActiveBehavior() { return activeBehavior; }
    public String getGoalName() {
        return activeBehavior == ActiveBehavior.AUTONOMY
            ? "AUTONOMY(" + autonomyEngine.describeActiveProject() + ")"
            : activeBehavior.name();
    }
    public int getAwayFromHomeTicks() { return awayFromHomeTicks; }

    public void onExplicitFoodConsumed() {
        if (explicitEatRemaining > 0) {
            explicitEatRemaining--;
        }
    }

    public void selectBestHotbarMeleeWeapon() {
        selectBestHotbarMelee();
    }

    @Nullable
    public LivingEntity getActiveCombatEntity() {
        return combat.getActiveCombatEntity();
    }

    public void markRecentCombat() {
        this.recentCombatTicks = 200;
        EphemeralBlockTracker.deferCleanup(4_000L);
    }

    /** Lightweight Speech-Motor Gate: speaks immediately unless inside a critical 0.3s MLG/parkour/swing micro-frame! */
    public void enqueueOrSpeakChat(MinecraftServer server, String text) {
        if (text == null || text.isBlank()) return;
        boolean busyMicro = movementExecutor.isInCriticalMicroFrame(bot, fallMitigation)
            || combat.isInCriticalCombatMicroFrame();
        if (!busyMicro) {
            AgentLifecycleManager.broadcastBotChat(server, text);
        } else {
            if (speechBuffer.size() >= 4) speechBuffer.removeFirst();
            speechBuffer.addLast(new PendingSpeech(text, System.currentTimeMillis()));
        }
    }

    private void flushSpeechBufferIfSafe() {
        if (speechBuffer.isEmpty()) return;
        long now = System.currentTimeMillis();
        boolean busyMicro = movementExecutor.isInCriticalMicroFrame(bot, fallMitigation)
            || combat.isInCriticalCombatMicroFrame();
        PendingSpeech head = speechBuffer.peekFirst();
        if (!busyMicro || (head != null && now - head.enqueuedAtMs() >= 650L)) {
            PendingSpeech msg = speechBuffer.removeFirst();
            AgentLifecycleManager.broadcastBotChat(bot.getServer(), msg.text());
        }
    }

    public void resetIdleAnchor() {
        hasIdleAnchor = false;
        recentActiveTicks = 35;
        if (HomeGravityField.OVERWORLD_DIM.equals(currentDimKey()) && overworldFallbackAnchor == null) {
            overworldFallbackAnchor = bot.blockPosition();
        }
    }

    /**
     * Triggered by Virtual-Client Loopback on ClientboundPlayerPositionPacket (/tp, /fish tp, portal, pearl).
     * Prevents passive-displacement watchdog from mistaking server teleports for hostile pushing!
     */
    public void onAuthoritativeServerTeleport() {
        hasIdleAnchor = false;
        pendingPassiveOrigin = null;
        lastIdleAnchorPos = bot.position();
        recentActiveTicks = 60;
        movementExecutor.clear();
        AgentTelemetryProbe.record("BELIEF", "SERVER_TELEPORT_ACK", 500L,
            "pos=" + bot.blockPosition().toShortString());
    }

    /** Single-cache lookahead direction delegated directly to MovementExecutor! */
    public Vec3 computePathLookaheadDir(BlockPos goal) {
        boolean allowMut = bb.allowHelperBlocks && companion.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
        return movementExecutor.sampleLookaheadDir(bot, goal, allowMut, 0.70);
    }

    public void facePosition(Vec3 pos) {
        if (pos == null) return;
        this.pendingRequestedLookPoint = pos;
        this.pendingRequestedLookTicks = 6;
    }

    public boolean isPosOnCurrentPath(BlockPos pos) {
        List<Pathfinder.PathStep> path = movementExecutor.getCurrentPath();
        if (path.isEmpty()) return false;
        int idx = movementExecutor.getPathIndex();
        int end = Math.min(path.size(), idx + 8);
        for (int i = idx; i < end; i++) {
            if (path.get(i).pos().distSqr(pos) <= 2.5) return true;
        }
        return false;
    }

    private boolean isActivelyNavigatingRoute() {
        return !movementExecutor.getCurrentPath().isEmpty()
            && (activeBehavior == ActiveBehavior.GOTO
                || activeBehavior == ActiveBehavior.FOLLOW
                || activeBehavior == ActiveBehavior.BREAK_BLOCK
                || activeBehavior == ActiveBehavior.PLACE_BLOCK
                || activeBehavior == ActiveBehavior.INTERACT_BLOCK
                || activeBehavior == ActiveBehavior.SEARCH_AREA
                || activeBehavior == ActiveBehavior.FORAGE_FOOD);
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

    public String requestDimensionTravel(String dimId, boolean autonomous) {
        return companion.requestDimensionTravel(bot, dimId, recentCombatTicks, autonomous);
    }

    public boolean isInTightMeleeCrisis() {
        LivingEntity target = combat.getActiveCombatEntity();
        return (target != null && bot.distanceTo(target) < 6.0) || bot.hurtTime > 0;
    }

    public void enqueueCalloutVisualSweep(
        ServerPlayer sender, String message, boolean isAdmin, boolean isAdminCommand, @Nullable String adminTurnId
    ) {
        if (pendingCalloutSweep != null) {
            PendingCalloutSweep prev = pendingCalloutSweep;
            pendingCalloutSweep = null;
            ServerPlayer prevP = bot.getServer().getPlayerList().getPlayer(prev.senderUuid);
            BridgeServer.dispatchResolvedChatEvent(
                prevP, prev.senderName, prev.senderUuid.toString(), prev.isAdmin,
                prev.message, prev.isAdminCommand, prev.adminTurnId, false, true
            );
        }
        pendingCalloutSweep = new PendingCalloutSweep(
            sender.getUUID(), sender.getGameProfile().getName(), isAdmin,
            message, isAdminCommand, adminTurnId, bot.getYRot(), 24
        );
        AgentTelemetryProbe.record("BELIEF", "CALLOUT_SWEEP_START", 500L,
            "caller=" + sender.getGameProfile().getName());
    }

    private void tickCalloutVisualSweep(ChannelArbiter arbiter) {
        if (pendingCalloutSweep == null) return;
        PendingCalloutSweep sweep = pendingCalloutSweep;
        ServerPlayer caller = bot.getServer().getPlayerList().getPlayer(sweep.senderUuid);

        boolean spotted = caller != null && caller.isAlive() && caller.level() == bot.level()
            && TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, caller);
        if (spotted) {
            pendingCalloutSweep = null;
            tacticalBlackboard.tickSense(bot, bb.explicitAttackUuid, bb.huntMode, bb.huntTypes);
            Vec3 eye = caller.getEyePosition();
            arbiter.submit(ChannelArbiter.Channel.LOOK, 60, 4, "callout_spotted_lock",
                () -> gaze.trackPoint(bot, eye, 0.92f, false));
            AgentTelemetryProbe.record("BELIEF", "CALLOUT_SWEEP_SPOTTED", 500L,
                "caller=" + sweep.senderName + " dist=" + String.format("%.1f", bot.distanceTo(caller)));
            BridgeServer.dispatchResolvedChatEvent(
                caller, sweep.senderName, sweep.senderUuid.toString(), sweep.isAdmin,
                sweep.message, sweep.isAdminCommand, sweep.adminTurnId, true, true
            );
            return;
        }

        if (sweep.ticksRemaining <= 0) {
            pendingCalloutSweep = null;
            AgentTelemetryProbe.record("BELIEF", "CALLOUT_SWEEP_UNSEEN", 500L, "caller=" + sweep.senderName);
            BridgeServer.dispatchResolvedChatEvent(
                caller, sweep.senderName, sweep.senderUuid.toString(), sweep.isAdmin,
                sweep.message, sweep.isAdminCommand, sweep.adminTurnId, false, true
            );
            return;
        }

        int elapsed = 24 - sweep.ticksRemaining;
        sweep.ticksRemaining--;
        float targetYaw = sweep.startYaw + (elapsed + 1) * (345.0f / 24.0f);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 58, 0, "callout_look_around",
            () -> gaze.trackAngles(bot, targetYaw, 1.5f, 0.90f, false, 19.0f));
    }

    private record PendingUseItemAction(String itemQuery, @Nullable BlockPos targetPos, int remainingUses, int ttlTicks) {}
    @Nullable private PendingUseItemAction pendingUseItemAction = null;

    /**
     * Vanilla-fair item use: purely schedules eating or queues an arbitrated LOOK+MAINHAND use action inside tick()
     * (never mutates hotbar selection, sprint posture, or L2 slots from asynchronous Bridge RPC threads!).
     */
    public String useItemByKeyword(String itemQuery, @Nullable BlockPos targetPos, int count) {
        int slot = InventoryManager.findItemSlotByKeyword(bot.getInventory(), itemQuery);
        if (slot < 0) return "item_not_found:" + itemQuery;
        if (slot >= 9) {
            loadoutPrep.requestSlotFetch(slot);
        }

        int repeat = Math.max(1, Math.min(count, 4));
        ItemStack stack = bot.getInventory().getItem(slot);

        if (targetPos == null && stack.has(DataComponents.FOOD)) {
            if (bot.getFoodData().getFoodLevel() >= 20 && bot.getHealth() >= bot.getMaxHealth()) {
                return "already_full_food";
            }
            this.explicitEatRemaining = repeat;
            return "eating_progressively_x" + repeat;
        }

        if (targetPos != null) {
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(targetPos)) > MovementPhysics.BLOCK_INTERACT_REACH) {
                setGoto(targetPos, 2.5, "approach_use_item");
                return "approaching_target:" + targetPos.toShortString();
            }
            if (!CompatBridge.canInteractBlockInClaim(bot, targetPos)) {
                return "denied_by_flan_claim";
            }
            this.pendingUseItemAction = new PendingUseItemAction(itemQuery, targetPos.immutable(), repeat, 60);
            return "queued_use_on_block_x" + repeat;
        }

        this.pendingUseItemAction = new PendingUseItemAction(itemQuery, null, repeat, 60);
        return "queued_use_x" + repeat;
    }

    private void tickPendingUseItemAction(ChannelArbiter arbiter) {
        PendingUseItemAction act = this.pendingUseItemAction;
        if (act == null) return;
        if (act.remainingUses() <= 0 || act.ttlTicks() <= 0) {
            this.pendingUseItemAction = null;
            return;
        }
        int foundSlot = InventoryManager.findItemSlotByKeyword(bot.getInventory(), act.itemQuery());
        if (foundSlot < 0) {
            this.pendingUseItemAction = null;
            return;
        }
        this.pendingUseItemAction = new PendingUseItemAction(
            act.itemQuery(), act.targetPos(), act.remainingUses(), act.ttlTicks() - 1
        );
        if (foundSlot >= 9) {
            // Wait for LoadoutPrepPlanner E-key safe-window promotion into L1 hotbar!
            loadoutPrep.requestSlotFetch(foundSlot);
            return;
        }
        ServerLevel level = bot.serverLevel();
        BlockPos aimBlock = act.targetPos() != null
            ? act.targetPos()
            : bot.blockPosition().relative(bot.getDirection()).below();
        Vec3 aimVec = act.targetPos() != null
            ? Vec3.atCenterOf(aimBlock)
            : Vec3.atCenterOf(aimBlock.above());

        final int hotSlot = foundSlot;
        arbiter.submit(ChannelArbiter.Channel.LOOK, 74, 1, "use_item_look",
            () -> gaze.trackPoint(bot, aimVec, 1.25f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 74, 1, "use_item_act", true, () -> {
            if (!GazeController.isLookAligned(bot, aimVec, 28.0f)) return;
            if (!arbiter.selectHotbarSlot(bot, hotSlot) || bot.getMainHandItem().isEmpty()) {
                this.pendingUseItemAction = null;
                return;
            }
            arbiter.swingMainHand(bot);
            boolean consumed;
            if (act.targetPos() != null) {
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(act.targetPos()).add(0, 0.5, 0), Direction.UP, act.targetPos(), false);
                consumed = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit).consumesAction();
            } else {
                BlockHitResult frontHit = new BlockHitResult(Vec3.atCenterOf(aimBlock).add(0, 0.5, 0), Direction.UP, aimBlock, false);
                consumed = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, frontHit).consumesAction()
                    || bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND).consumesAction();
            }
            int nextRem = consumed ? act.remainingUses() - 1 : 0;
            this.pendingUseItemAction = nextRem > 0
                ? new PendingUseItemAction(act.itemQuery(), act.targetPos(), nextRem, act.ttlTicks() - 1)
                : null;
        });
    }

    public void stopAll(String reason) {
        bb.clearMovementGoals();
        bb.huntMode = AgentBlackboard.HuntMode.RETALIATE_ONLY;
        bb.huntTypes.clear();
        tacticalBlackboard.clearAllHostility();
        tacticalBlackboard.perceptionQueue.clear();
        combat.reset();
        loadoutPrep.cancelGuiIfHit();
        workstationSession.cancelIfOpen(bot);
        companion.interruptTravelCast();
        autonomyEngine.onHardStop(bot);
        foodProvisioner.reset();
        drainExhaustionGuard.clear();
        pendingUseItemAction = null;
        arbiter.reset();
        lastDamageNotifyMs.clear();
        currentSearchWaypoint = null;
        goalContracts.clearAll();
        clearBlockTask();
        explicitEatRemaining = 0;
        activeBehavior = ActiveBehavior.IDLE;
        movementExecutor.clear();
        fallMitigation.reset();
        clearInputs();
        BridgeServer.bumpStateSeq();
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
        bb.followTargetName = null;
        bb.followTargetUuid = null;
        bb.suppressSoftFollowUntilMs = System.currentTimeMillis() + 60_000L;
        bb.primaryIntent = AgentBlackboard.PrimaryIntent.EXECUTE_TASK;
        bb.gotoPos = pos;
        bb.gotoTolerance = Math.max(1.2, closeEnough);
        bb.gotoReason = reason != null ? reason : "goto";
        journeySketch.resetJourney(bot);
        resetPath();
    }

    public void setFollow(UUID entityUuid, @Nullable String entityName, double distance, String reason) {
        if (bot.isSleeping()) bot.stopSleepInBed(true, true);
        if (bot.isPassenger() && !(bot.getVehicle() instanceof AbstractBoat)) bot.stopRiding();
        forgiveEntity(entityUuid);
        bb.followTargetUuid = entityUuid;
        bb.followTargetName = entityName;
        bb.followDistance = Math.max(1.8, distance);
        companion.orbitMinDist = bb.followDistance;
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
    }

    public void setBreakBlock(BlockPos pos, String reason) {
        setBreakBlock(pos, reason, bb.interactPlayerName != null ? bb.interactPlayerName : "");
    }

    public int setBreakBlock(BlockPos pos, String reason, String requester) {
        return enqueueBlockAction(new QueuedBlockAction(
            BlockTaskType.BREAK_BLOCK, pos.immutable(), null,
            reason != null ? reason : "break_block",
            requester != null ? requester : ""
        ));
    }

    public int setPlaceBlock(BlockPos pos, @Nullable String itemId, String reason) {
        return enqueueBlockAction(new QueuedBlockAction(
            BlockTaskType.PLACE_BLOCK, pos.immutable(), itemId,
            reason != null ? reason : "place_block",
            bb.interactPlayerName != null ? bb.interactPlayerName : ""
        ));
    }

    public int setInteractBlock(BlockPos pos, String reason) {
        return enqueueBlockAction(new QueuedBlockAction(
            BlockTaskType.INTERACT_BLOCK, pos.immutable(), null,
            reason != null ? reason : "interact_block",
            bb.interactPlayerName != null ? bb.interactPlayerName : ""
        ));
    }

    private int enqueueBlockAction(QueuedBlockAction action) {
        // Explicit block action supersedes any stale goto waypoint so they never fight each other
        bb.gotoPos = null;
        if (blockTask == action.type() && action.pos().equals(blockTaskPos)) {
            return getPendingBlockTaskCount();
        }
        for (QueuedBlockAction q : blockTaskQueue) {
            if (q.type() == action.type() && q.pos().equals(action.pos())) {
                return getPendingBlockTaskCount();
            }
        }
        if (blockTask == BlockTaskType.NONE) {
            completedQueuedActionsInBatch = 0;
            activateBlockAction(action);
        } else {
            while (blockTaskQueue.size() >= 16) {
                blockTaskQueue.pollFirst();
            }
            blockTaskQueue.addLast(action);
        }
        return getPendingBlockTaskCount();
    }

    private void activateBlockAction(QueuedBlockAction action) {
        this.blockTask = action.type();
        this.blockTaskPos = action.pos();
        this.blockTaskItem = action.itemId();
        this.blockTaskReason = action.reason();
        this.blockTaskRequester = action.requester();
        this.blockTaskNoProgressTicks = 0;
        this.blockTaskBestDistSq = Double.POSITIVE_INFINITY;
        resetPath();
    }

    public int getPendingBlockTaskCount() {
        int active = (blockTask != BlockTaskType.NONE) ? 1 : 0;
        return active + blockTaskQueue.size();
    }

    public String describeActiveBlockTask() {
        if (blockTask == BlockTaskType.NONE) return "none";
        if (blockTaskPos == null) return blockTask.name();
        return blockTask.name() + "@" + blockTaskPos.toShortString()
            + (blockTaskQueue.isEmpty() ? "" : " (+" + blockTaskQueue.size() + " queued)");
    }

    /**
     * Common-currency utility for explicit player/Brain block commands (break/place/interact):
     * Starts at >=0.64 (strictly above AUTONOMY 0.42..0.55, GOTO 0.52..0.62, and passive FOLLOW),
     * surges up to 0.88 on final-second hyperbolic completion momentum for liked friends,
     * and yields cleanly to lethal combat/flee via {@code survivalBarrier}.
     */
    public static double computeExplicitBlockTaskUtility(
        double remSec, double socialMult, double survivalBarrier, double wTask
    ) {
        double sprintBoost = 0.24 * (Math.max(0.5, socialMult) / (1.0 + Math.max(0.0, remSec) * 1.4));
        double rawDrive = 0.64 + sprintBoost;
        double riskPenalty = survivalBarrier * 0.65;
        return UtilityCurves.clamp01(rawDrive - riskPenalty) * Math.min(1.25, wTask);
    }

    public void setPillarUp(int height, @Nullable String itemId, String reason) {
        if (bot.isPassenger()) bot.stopRiding();
        this.blockTask = BlockTaskType.PILLAR_UP;
        this.pillarRemaining = Math.max(1, Math.min(height, 16));
        this.blockTaskItem = itemId;
        this.blockTaskReason = reason != null ? reason : "pillar_up";
        this.pillarStepMidair = false;
        this.pillarAirTicks = 0;
        this.pillarStallTicks = 0;
        this.pillarLastY = bot.blockPosition().getY();
        clearInputs();
    }

    public boolean rideEntity(Entity vehicle) {
        if (vehicle == null || !vehicle.isAlive()) return false;
        bb.gotoPos = null;
        bot.interactOn(vehicle, InteractionHand.MAIN_HAND);
        return bot.isPassenger() || bot.startRiding(vehicle, false);
    }

    public void dismount() {
        if (bot.isPassenger()) {
            bot.stopRiding();
        }
    }

    public boolean onDamaged(@Nullable Entity attacker, String damageType, float amount) {
        long now = System.currentTimeMillis();
        loadoutPrep.cancelGuiIfHit();
        workstationSession.cancelIfOpen(bot);
        companion.interruptTravelCast();

        if (pendingPassiveOrigin != null && (now - pendingPassiveAtMs) <= PASSIVE_DAMAGE_WINDOW_MS
            && (now - lastPassiveMoveEmitMs) > PASSIVE_EMIT_COOLDOWN_MS) {
            lastPassiveMoveEmitMs = now;
            String cause = pendingPassiveCause;
            double dist = pendingPassiveDist;
            pendingPassiveOrigin = null;
            BridgeServer.emitActionEvent(bot, "passive_move",
                String.format("被动位移 %.1f 格（原因:%s）后受到伤害（%s, %.1f 点），现位于 (%d,%d,%d)",
                    dist, cause, damageType, amount,
                    bot.blockPosition().getX(), bot.blockPosition().getY(), bot.blockPosition().getZ()));
        }

        if (tacticalBlackboard.consumeUnseenHarassmentAlert(now)) {
            BridgeServer.emitActionEvent(bot, "unseen_harassment",
                "连续遭到看不见人影的隐身攻击/骚扰！看不到对方坐标，但确定身边有个隐身老六在搞鬼！");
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
        return bot.getHealth() <= bb.retreatHp;
    }

    // =========================================================================================
    // 20Hz Main Tick — Declarative 4-Channel Bus + Common-Currency Expected Utility Rate
    // =========================================================================================
    public void tick() {
        long t0Ns = System.nanoTime();
        clearInputs();
        arbiter.beginTick();
        flushSpeechBufferIfSafe();
        companion.updateMoodWanderlust(bot);
        tickHomeGravity();
        pruneOldThreats();

        long now = System.currentTimeMillis();
        if (pendingPassiveOrigin != null && (now - pendingPassiveAtMs) > PASSIVE_DAMAGE_WINDOW_MS) {
            pendingPassiveOrigin = null;
        }

        // 1. Sensory Gateway & Subjective World View FOV Sweep
        long tSenseStart = System.nanoTime();
        if (++senseCooldown >= 2) {
            senseCooldown = 0;
            tacticalBlackboard.tickSense(bot, bb.explicitAttackUuid, bb.huntMode, bb.huntTypes);
        } else {
            tacticalBlackboard.perceptionQueue.drainReady(now);
        }
        long senseUs = (System.nanoTime() - tSenseStart) / 1000L;

        long tSweepStart = System.nanoTime();
        SubjectiveWorldView.SurpriseEvent surprise = worldView.tickVisualSweep(bot);
        if (surprise != null) {
            boolean blocksCurrentRoute = isActivelyNavigatingRoute() && isPosOnCurrentPath(surprise.pos());
            if (blocksCurrentRoute) {
                resetPath();
                AgentTelemetryProbe.record("SURPRISE", "ROUTE_BLOCKED", 1_000L,
                    "pos=" + surprise.pos().toShortString() + " goal=" + activeBehavior.name());
                if (surprise.kind() == SubjectiveWorldView.SurpriseKind.SURPRISE_BLOCKED) {
                    BridgeServer.emitActionEvent(bot, "surprise_blocked",
                        "路径节点 " + surprise.pos().toShortString() + " 变为实心阻挡，正在重新规划路径。");
                }
            } else {
                AgentTelemetryProbe.record("SURPRISE", "SILENT_RECONCILE", 2_000L,
                    "offPathPos=" + surprise.pos().toShortString() + " goal=" + activeBehavior.name());
            }
        }
        long sweepUs = (System.nanoTime() - tSweepStart) / 1000L;

        // 2. Zero-Token Episodic Journey Breadcrumb & Co-Ride Lifecycle
        if (++journeySampleCooldown >= 10) {
            journeySampleCooldown = 0;
            journeySketch.tickSample(bot);
        }

        Entity companionPartner = resolveCompanionPartner();
        EpisodicJourneySketch.RideEvent rideEv = journeySketch.tickRideLifecycle(bot, companionPartner);
        if (rideEv != null) {
            BridgeServer.emitActionEvent(bot, rideEv.eventType(), rideEv.summary());
        }

        if (++pickupCooldown >= 5) {
            pickupCooldown = 0;
            pickupNearbyItems();
        }
        InventoryManager.pruneDroppedCache();

        combat.tickTimers();
        foodProvisioner.tickCooldowns();
        if (bucketRefillCooldown > 0) bucketRefillCooldown--;
        if (forageScanCooldown > 0) forageScanCooldown--;
        if (recentCombatTicks > 0) recentCombatTicks--;

        if (bb.primaryIntent == AgentBlackboard.PrimaryIntent.INTERACT_WITH_PLAYER
            && now - bb.lastInteractMs > 75_000L && bb.followTargetName == null) {
            bb.primaryIntent = AgentBlackboard.PrimaryIntent.WANDER_EXPLORE;
            bb.interactPlayerName = null;
        }

        checkFollowDimensionSwitch();
        goalContracts.tick(bot);

        // 3. Submit Emergency Survival Reflexes into ChannelArbiter (NEVER early-returns before commit()!)
        fallMitigation.tick(bot, arbiter, gaze);
        tickFireEscapeWaterPickup(arbiter);
        tickPendingUseItemAction(arbiter);
        submitSurvivalReflexIntents();
        companion.tickTravelCast(bot, arbiter);
        tickCalloutVisualSweep(arbiter);
        if (pendingRequestedLookPoint != null && pendingRequestedLookTicks > 0) {
            Vec3 lookTarget = pendingRequestedLookPoint;
            pendingRequestedLookTicks--;
            if (pendingRequestedLookTicks <= 0) pendingRequestedLookPoint = null;
            arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 0, "requested_look",
                () -> gaze.trackPoint(bot, lookTarget, 1.05f, false));
        }

        // Next-Best-View (NBV) Active Perception Gaze Driver:
        // In caves/shafts/enclosed spaces with high Optical Frontier gain, calmly sweep GazeController toward
        // the highest information-gain direction (low priority 42 -> never interrupts combat, mining, or parkour!).
        submitNbvActiveGazeIntent();

        // Reset single exclusive ScreenMode per-tick lease before any planner or behavior runs
        workstationSession.beginTick();

        // Phase-1 door opening for doors encountered by MOVE on the previous tick (never discarded inside MOVE commit!)
        if (pendingMoveDoorPos != null) {
            BlockPos doorPos = pendingMoveDoorPos;
            pendingMoveDoorPos = null;
            if (bot.blockPosition().distSqr(doorPos) <= 10.24 && CompatBridge.canUseDoorInClaim(bot, doorPos)) {
                ServerLevel doorLevel = bot.serverLevel();
                BlockState dst = doorLevel.getBlockState(doorPos);
                boolean stillOpenable = (dst.getBlock() instanceof DoorBlock d && d.type().canOpenByHand() && !dst.getValue(DoorBlock.OPEN))
                    || (dst.getBlock() instanceof FenceGateBlock && !dst.getValue(FenceGateBlock.OPEN))
                    || (Pathfinder.isHandOpenableTrapdoor(dst) && dst.getValue(TrapDoorBlock.OPEN));
                if (stillOpenable) {
                    Vec3 doorCenter = Vec3.atCenterOf(doorPos);
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 0, "move_door_look",
                        () -> gaze.trackPoint(bot, doorCenter, 1.0f, false));
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 50, 1, "move_door", true, () -> {
                        if (!GazeController.isLookAligned(bot, doorCenter, 55.0f)) return;
                        bot.gameMode.useItemOn(bot, doorLevel, bot.getMainHandItem(), InteractionHand.MAIN_HAND,
                            new BlockHitResult(doorCenter, Direction.UP, doorPos, false));
                        arbiter.swingMainHand(bot);
                    });
                }
            }
        }

        // Opportunity-Window Inventory GUI Batch Swapper & Crossbow/Tipped-Arrow Preload (mutually exclusive with Container GUI!)
        loadoutPrep.tick(bot, tacticalBlackboard, arsenal, workstationSession, arbiter);

        // Boat driving via ChannelArbiter (ONLY when safe — never bypasses imminent Creeper/FLEE survival check!)
        if (bot.getVehicle() instanceof AbstractBoat boat && combat.findImminentExplosive() == null
            && bot.getHealth() > bb.retreatHp) {
            BlockPos waterDest = bb.gotoPos != null ? bb.gotoPos
                : (movementExecutor.getActiveGoal() != null ? movementExecutor.getActiveGoal()
                    : (companionPartner != null && companionPartner.level() == bot.level() && bot.distanceTo(companionPartner) > bb.followDistance
                        ? companionPartner.blockPosition() : null));
            if (waterDest != null) {
                Vec3 destVec = Vec3.atCenterOf(waterDest);
                arbiter.submit(ChannelArbiter.Channel.LOOK, 74, 0, "boat_look",
                    () -> gaze.trackPoint(bot, destVec, 0.70f, false));
                arbiter.submit(ChannelArbiter.Channel.MOVE, 75, 1, "boat_drive", () -> tickBoatDrive(boat, waterDest));
                workstationSession.reconcileEndOfTick(bot, loadoutPrep);
                arbiter.commit();
                return;
            }
        }

        // Boat reclaim after shoreline dismount (only when safe and inventory has space)
        tickBoatReclaim();

        if (bot.isPassenger() && bb.gotoPos == null && bb.explicitAttackUuid == null && blockTask == BlockTaskType.NONE) {
            activeBehavior = ActiveBehavior.IDLE;
            Vec3 gazeTarget = companion.computeSaliencyGazePoint(bot, tacticalBlackboard, companionPartner);
            if (gazeTarget != null) {
                arbiter.submit(ChannelArbiter.Channel.LOOK, 35, 0, "ride_gaze", () -> gaze.trackPoint(bot, gazeTarget, 0.55f, false));
            }
            workstationSession.reconcileEndOfTick(bot, loadoutPrep);
            arbiter.commit();
            return;
        }

        // =========================================================================================
        // 4. Common-Currency Bounded Expected Utility Competition (all normalized to [0, 1])
        // =========================================================================================
        LivingEntity bestCombatTarget = combat.selectBestCombatTarget(companionPartner);
        LivingEntity swellingCreeper = combat.findImminentExplosive();
        boolean survivalMode = bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;

        // Compute Continuous Effective Threat Reachability R_eff(e) in [0, 1] ONCE for the primary combat target:
        // Shared across survivalBarrier, FLEE, and uCombat so trapped/unreachable NPCs never hijack survival or daily tasks!
        double bestTargetREff = 0.0;
        boolean bestTargetIsExplicit = false;
        boolean bestTargetAttackingPartner = false;
        if (bestCombatTarget != null) {
            bestTargetIsExplicit = bestCombatTarget.getUUID().equals(bb.explicitAttackUuid);
            bestTargetAttackingPartner = companionPartner != null
                && bestCombatTarget instanceof net.minecraft.world.entity.Mob mob
                && mob.getTarget() == companionPartner;
            var tb = tacticalBlackboard.getBelief(bestCombatTarget.getUUID());
            boolean hasAtkLine = (tb == null || tb.visibleNow) && CombatBehavior.hasPhysicalAttackLine(bot, bestCombatTarget);
            bestTargetREff = TacticalBlackboard.computeEffectiveThreatReachability(bot, bestCombatTarget, tb, hasAtkLine);
            if (bestTargetIsExplicit) {
                bestTargetREff = 1.0;
            } else if (bestTargetAttackingPartner) {
                bestTargetREff = Math.max(bestTargetREff, 0.85);
            }
        }

        // Compute Continuous Survival Control Barrier U_survival in [0, 1]:
        // Approaches 1.0 ONLY when (HP - expectedImminentDamage) -> safety floor!
        double expectedImminentDmg = 0.0;
        if (swellingCreeper != null) {
            expectedImminentDmg = 18.0;
        } else if (bestCombatTarget != null) {
            double d = bot.distanceTo(bestCombatTarget);
            var tb = tacticalBlackboard.getBelief(bestCombatTarget.getUUID());
            double baseBurst = tb != null ? tb.profile.burstThreat() * 5.5 : 3.5;
            double rawImminent = d <= 4.5 ? baseBurst : (tb != null && tb.observedRanged ? 3.5 : 1.0);
            expectedImminentDmg = rawImminent * bestTargetREff;
        }
        double hpMargin = Math.max(0.0, bot.getHealth() - expectedImminentDmg);
        double survivalBarrier = survivalMode ? Math.exp(-0.24 * hpMargin) : 0.0;

        double bestUtility = 0.08; // IDLE baseline
        ActiveBehavior chosen = ActiveBehavior.IDLE;
        boolean urgentFlee = false;
        LivingEntity fleeThreat = null;

        // A. Imminent Lethal Escape / Creeper Blast Barrier (gated by real reachability R_eff >= 0.35!)
        if (survivalMode && (swellingCreeper != null
            || (bestCombatTarget != null && bestTargetREff >= 0.35 && bot.getHealth() <= bb.retreatHp && bot.distanceTo(bestCombatTarget) < 11.0))) {
            double uFlee = swellingCreeper != null ? 0.99 : UtilityCurves.clamp01(0.72 + survivalBarrier * 0.27);
            if (uFlee > bestUtility) {
                bestUtility = uFlee;
                chosen = ActiveBehavior.FLEE;
                urgentFlee = true;
                fleeThreat = swellingCreeper != null ? swellingCreeper : bestCombatTarget;
            }
        }

        // B. Two-Stage Human Combat & Survival Eating on MAINHAND channel:
        // Stage 1: If enemy is in close melee (<4.8m), keep weapon active for knockback & sprint-separate first!
        // Stage 2: Once safe gap opens (or behind cover / elevated / GApple), commit vanilla chew until swallowed!
        long tDecideStart = System.nanoTime();
        boolean inActiveFight = bestCombatTarget != null && bot.distanceTo(bestCombatTarget) < 14.0;
        int gappleSlot = findGoldenAppleSlot();
        int routineFoodSlot = findRoutineSafeFoodSlot();
        boolean wantEmergencyGapple = survivalMode && gappleSlot >= 0 && (inActiveFight
            ? bot.getHealth() <= 11.5f
            : (bot.getHealth() <= 8.0f && !bot.hasEffect(net.minecraft.world.effect.MobEffects.REGENERATION)));
        int bestFoodSlot = wantEmergencyGapple ? gappleSlot : (routineFoodSlot >= 0 ? routineFoodSlot : gappleSlot);
        boolean desireEat = false;
        boolean activelyEating = false;
        boolean preferEatSeparation = false;
        if (bestFoodSlot >= 0 && combat.getEatCooldown() == 0) {
            ItemStack foodStack = bot.getInventory().getItem(bestFoodSlot);
            var foodProps = foodStack.get(DataComponents.FOOD);
            int nutrition = foodProps != null ? foodProps.nutrition() : 0;
            boolean isGoldenApple = foodStack.is(Items.GOLDEN_APPLE) || foodStack.is(Items.ENCHANTED_GOLDEN_APPLE);
            boolean explicitHungry = explicitEatRemaining > 0;
            boolean autoHungry = survivalMode && (inActiveFight
                ? (isGoldenApple
                    ? bot.getHealth() <= 11.5f
                    : (nutrition >= 4 && (bot.getFoodData().getFoodLevel() <= 6
                        || (bot.getHealth() <= 10.5f && bot.getFoodData().getFoodLevel() < 18))))
                : (isGoldenApple
                    ? (bot.getHealth() <= 8.0f && !bot.hasEffect(net.minecraft.world.effect.MobEffects.REGENERATION))
                    : (bot.getFoodData().getFoodLevel() < 15
                        || (bot.getHealth() < 16.0f && bot.getFoodData().getFoodLevel() < 18))));

            desireEat = explicitHungry || autoHungry;
            if (desireEat) {
                boolean urgentEat = survivalMode && bot.getHealth() <= bb.retreatHp + 1.5f;
                if (!inActiveFight) {
                    combat.submitEatFood(arbiter, bestFoodSlot, null, urgentEat);
                    activelyEating = true;
                    double uEat = urgentEat ? 0.88 : 0.62;
                    if (uEat > bestUtility) {
                        bestUtility = uEat;
                        chosen = ActiveBehavior.EAT_FOOD;
                    }
                } else {
                    // Kinematic Intercept-Time & Expected Net-EHP Gain Model (replaces static 3.3m/4.8m distance hacks!)
                    double dist = bot.distanceTo(bestCombatTarget);
                    var tb = tacticalBlackboard.getBelief(bestCombatTarget.getUUID());
                    // True physical cover check (turning our back to sprint away in an open meadow is NOT wall cover!)
                    boolean behindPhysicalCover = !CombatBehavior.hasPhysicalAttackLine(bot, bestCombatTarget);
                    boolean safelyElevated = (bot.getY() - bestCombatTarget.getY()) >= 2.2;
                    boolean isEnchGapple = foodStack.is(Items.ENCHANTED_GOLDEN_APPLE);

                    // 1. Marginal EHP gained by completing this item (accounts for active Regeneration & Absorption!)
                    double marginalHeal;
                    if (isEnchGapple) {
                        marginalHeal = Math.max(0.0, 16.0 - bot.getAbsorptionAmount())
                            + (bot.hasEffect(net.minecraft.world.effect.MobEffects.REGENERATION) ? 4.0 : 12.0);
                    } else if (isGoldenApple) {
                        double absorbGain = Math.max(0.0, 4.0 - bot.getAbsorptionAmount());
                        double regenGain = bot.hasEffect(net.minecraft.world.effect.MobEffects.REGENERATION) ? 0.5 : 4.0;
                        marginalHeal = absorbGain + regenGain;
                    } else {
                        marginalHeal = (bot.getFoodData().getFoodLevel() <= 6 ? 5.5 : 0.0)
                            + Math.min(4.5, nutrition * 0.55);
                    }

                    // 2. Kinematic intercept time while slowed to 0.86 m/s eating crawl
                    double chewSec = combat.isEating()
                        ? Math.max(0.10, combat.getRemainingEatTicks() / 20.0)
                        : Math.max(0.80, foodStack.getUseDuration(bot) / 20.0);
                    double interceptSec;
                    if (behindPhysicalCover || safelyElevated) {
                        interceptSec = chewSec + 0.8;
                    } else {
                        double enemyMaxSpeed = bestCombatTarget instanceof ServerPlayer ? 5.61
                            : (tb != null ? Math.max(2.4, tb.profile.speed() * 14.5) : 3.2);
                        Vec3 toBot = bot.position().subtract(bestCombatTarget.position()).multiply(1.0, 0.0, 1.0);
                        double closingActual = (tb != null && toBot.horizontalDistanceSqr() > 0.04)
                            ? tb.laggedVel.dot(toBot.normalize()) * 20.0
                            : 0.0;
                        double effectiveCloseSpeed = Math.max(0.6, Math.max(enemyMaxSpeed * 0.85, closingActual) - 0.86);
                        interceptSec = Math.max(0.0, (dist - 3.15) / effectiveCloseSpeed);
                    }

                    double exposedSec = Math.max(0.0, chewSec - interceptSec);
                    double enemyDps = bestCombatTarget instanceof ServerPlayer
                        ? (tb != null ? 5.5 + tb.gearScore * 2.4 : 8.5)
                        : (tb != null ? Math.max(2.5, tb.profile.burstThreat() * 5.0) : 3.5);
                    double enemySingleHitRaw = bestCombatTarget instanceof ServerPlayer
                        ? (tb != null ? 5.5 + tb.gearScore * 2.0 : 7.5)
                        : (tb != null ? Math.max(3.0, tb.profile.burstThreat() * 6.0) : 4.0);
                    double enemyHitsPerSec = enemyDps / Math.max(1.0, enemySingleHitRaw);
                    double expectedDmgDuringChew = CombatSurvivalMath.netDamageToEntity(bot, enemySingleHitRaw)
                        * enemyHitsPerSec * exposedSec;
                    double currentEhp = bot.getHealth() + bot.getAbsorptionAmount();
                    double netEhpGain = marginalHeal - expectedDmgDuringChew;

                    if (combat.isEating()) {
                        boolean mustBail = swellingCreeper != null
                            || (exposedSec > 0.35 && (netEhpGain < -1.0 || (currentEhp - expectedDmgDuringChew) <= 2.5));
                        if (mustBail) {
                            combat.cancelEating(45, String.format("net_ehp_neg(%.1f,exp=%.1f)", netEhpGain, expectedDmgDuringChew));
                        } else {
                            combat.submitEatFood(arbiter, bestFoodSlot, bestCombatTarget, true);
                            activelyEating = true;
                        }
                    } else {
                        // Only start chewing if we genuinely gain net EHP AND survive the exposed window!
                        boolean safeProfitableWindow = swellingCreeper == null
                            && marginalHeal >= 2.2
                            && netEhpGain > 1.5
                            && (currentEhp - expectedDmgDuringChew) > 3.5;
                        if (safeProfitableWindow) {
                            combat.submitEatFood(arbiter, bestFoodSlot, bestCombatTarget, urgentEat);
                            activelyEating = true;
                        } else if (marginalHeal >= 2.2 && bot.getHealth() <= bb.retreatHp + 2.0f) {
                            // Too close to eat profitably right now: keep weapon/shield live and sprint-disengage to break LOS / open gap!
                            preferEatSeparation = true;
                        }
                    }
                }
            }
        } else if (bestFoodSlot < 0) {
            explicitEatRemaining = 0;
        }
        if (!desireEat && combat.isEating()) {
            combat.cancelEating(0, "full_or_no_desire");
        }

        // C. Explicit Block / Mining / Pillar Task with Proper Player-Command Priority + Hyperbolic Finish Boost
        if (blockTask != BlockTaskType.NONE) {
            double uTask;
            if (blockTask == BlockTaskType.PILLAR_UP) {
                uTask = 0.92;
            } else {
                double remSec = movementExecutor.isMiningBlock() ? movementExecutor.getRemainingMineSeconds(bot) : 1.5;
                double socialMult = tacticalBlackboard.getSocialUtilityMultiplier(
                    !blockTaskRequester.isBlank() ? blockTaskRequester : bb.interactPlayerName
                );
                uTask = computeExplicitBlockTaskUtility(remSec, socialMult, survivalBarrier, bb.wTask);
            }
            if (uTask > bestUtility) {
                bestUtility = uTask;
                chosen = switch (blockTask) {
                    case PILLAR_UP -> ActiveBehavior.PILLAR_UP;
                    case BREAK_BLOCK -> ActiveBehavior.BREAK_BLOCK;
                    case PLACE_BLOCK -> ActiveBehavior.PLACE_BLOCK;
                    case INTERACT_BLOCK -> ActiveBehavior.INTERACT_BLOCK;
                    default -> ActiveBehavior.IDLE;
                };
            }
        }

        // D. Combat & SEEK_LOS (continuous R_eff-modulated utility competing fairly on the common [0, 1] currency!)
        TacticalBlackboard.EntityBelief seekBelief = bestCombatTarget == null ? combat.findBestSeekLosBelief() : null;
        double uCombat = 0.0;
        if (bestCombatTarget != null) {
            double dist = bot.distanceTo(bestCombatTarget);
            var cbBelief = tacticalBlackboard.getBelief(bestCombatTarget.getUUID());
            boolean isThreat = (cbBelief != null && cbBelief.isHostile()) || bestTargetAttackingPartner;
            double rawCombat = computeCombatUtility(
                bestTargetIsExplicit, isThreat, dist, bestTargetREff, survivalBarrier, bb.wCombat
            );
            uCombat = applyBehaviorHysteresis(ActiveBehavior.COMBAT, rawCombat);
            if (uCombat > bestUtility) {
                bestUtility = uCombat;
                chosen = ActiveBehavior.COMBAT;
            }
        } else if (seekBelief != null) {
            double conf = seekBelief.confidence(now);
            boolean isDuelSeek = seekBelief.uuid.equals(bb.explicitAttackUuid);
            double uSeek = UtilityCurves.clamp01(isDuelSeek
                ? Math.max(0.62, 0.76 * conf)
                : (0.68 * conf * (seekBelief.highUrgency ? 1.0 : 0.78)));
            if (uSeek > bestUtility) {
                bestUtility = uSeek;
                chosen = ActiveBehavior.SEEK_LOS;
            }
        } else if (combat.getActiveCombatUuid() != null) {
            combat.clearActiveCombat();
            if (bb.explicitAttackUuid != null) {
                Entity exp = bot.serverLevel().getEntity(bb.explicitAttackUuid);
                TacticalBlackboard.EntityBelief expB = tacticalBlackboard.getBelief(bb.explicitAttackUuid);
                boolean expGone = exp == null || !exp.isAlive() || exp.level() != bot.level()
                    || (expB != null && (now - expB.lastObservedMs) > 15_000L && bot.distanceTo(exp) > 48.0);
                if (expGone) {
                    bb.explicitAttackUuid = null;
                    BridgeServer.emitActionEvent(bot, "combat_end", "Combat target defeated or lost");
                }
            }
        }

        // E. Explicit Goto & Fair Blind Area Search (continuous UtilityCurves)
        if (bb.gotoPos != null) {
            double gotoDist = bot.position().distanceTo(Vec3.atBottomCenterOf(bb.gotoPos));
            double uGoto = applyBehaviorHysteresis(ActiveBehavior.GOTO,
                0.52 + 0.10 * UtilityCurves.saturate(gotoDist, 16.0));
            if (uGoto > bestUtility) {
                bestUtility = uGoto;
                chosen = ActiveBehavior.GOTO;
            }
        }
        if (bb.searchActive) {
            double distFromCenter = bb.searchCenter != null
                ? bot.position().distanceTo(Vec3.atBottomCenterOf(bb.searchCenter))
                : 0.0;
            double searchScope = UtilityCurves.clamp01(1.0 - distFromCenter / Math.max(8.0, bb.searchRadius * 2.0));
            double uSearch = applyBehaviorHysteresis(ActiveBehavior.SEARCH_AREA, 0.49 + 0.07 * searchScope);
            if (uSearch > bestUtility) {
                bestUtility = uSearch;
                chosen = ActiveBehavior.SEARCH_AREA;
            }
        }

        // F. Proactive Idle Provisioning & Endogenous Capability-Frontier Autonomy!
        // Competes directly on the shared [0, 1] utility currency whenever not in urgent flee or high-threat combat
        // (eliminates the old bestCombatTarget == null hard mutex so harmless trapped mobs cannot lock out fishing!).
        FoodProvisioner.FoodReserveProfile foodReserve = null;
        boolean allowAutonomyCompetition = survivalMode && !urgentFlee && !bot.isPassenger()
            && (bestCombatTarget == null ? recentCombatTicks <= 40 : (uCombat < 0.65 && (recentCombatTicks <= 40 || bestTargetREff < 0.35)));
        if (allowAutonomyCompetition) {
            foodReserve = FoodProvisioner.analyzeInventory(bot.serverLevel(), bot);
            double rawProvision = foodProvisioner.evaluateUtility(bot.serverLevel(), bot, foodReserve);
            double uProvision = rawProvision > 0.0 ? applyBehaviorHysteresis(ActiveBehavior.FORAGE_FOOD, rawProvision) : 0.0;
            if (uProvision > bestUtility) {
                bestUtility = uProvision;
                chosen = ActiveBehavior.FORAGE_FOOD;
            }
            boolean explicitFollow = bb.followTargetUuid != null || bb.followTargetName != null;
            double rawAutonomy = autonomyEngine.evaluateAutonomyUtility(bot.serverLevel(), bot, explicitFollow);
            double uAutonomy = rawAutonomy > 0.0 ? applyBehaviorHysteresis(ActiveBehavior.AUTONOMY, rawAutonomy) : 0.0;
            if (uAutonomy > bestUtility) {
                bestUtility = uAutonomy;
                chosen = ActiveBehavior.AUTONOMY;
            }
        }

        // G. Explicit Companion Follow ONLY (legacy uncommanded softCompanion FOLLOW & work-cone top-level
        //    hijack retired; uncommanded casual socializing lives strictly inside tickIdle!)
        boolean hasExplicitFollow = bb.followTargetUuid != null || bb.followTargetName != null;
        Entity effectiveFollow = hasExplicitFollow ? resolveFollowTarget() : null;
        if (effectiveFollow != null && effectiveFollow.level() == bot.level() && checkPlayerEvasionOrHighSpeed(effectiveFollow)) {
            effectiveFollow = null;
        }
        double followDist = Double.MAX_VALUE;
        double followTolerance = companion.orbitMinDist;
        if (effectiveFollow != null && effectiveFollow.level() == bot.level()) {
            followDist = bot.distanceTo(effectiveFollow);
            followTolerance = computeDynamicFollowDistance();
            if (followEngaged) {
                if (followDist <= Math.max(1.8, followTolerance - 0.4)) {
                    followEngaged = false;
                }
            } else if (followDist > followTolerance + 0.6) {
                followEngaged = true;
            }

            if (followEngaged) {
                double rawFollow = UtilityCurves.clamp01(0.46 + Math.min(0.22, Math.max(0.0, followDist - followTolerance) * 0.02));
                double uFollow = applyBehaviorHysteresis(ActiveBehavior.FOLLOW, rawFollow);
                if (uFollow > bestUtility) {
                    bestUtility = uFollow;
                    chosen = ActiveBehavior.FOLLOW;
                }
            }
        } else {
            followEngaged = false;
        }

        // H. Polite Dropped-Item Pickup (continuous proximity + rarity UtilityCurves)
        ItemEntity committedItem = resolveCommittedPickupItem(followDist, followTolerance);
        if (committedItem != null && !bot.isPassenger()) {
            double itemDist = bot.distanceTo(committedItem);
            double prox = UtilityCurves.linear(14.0 - itemDist, 0.0, 14.0);
            double rarity = UtilityCurves.saturate(HomesteadManager.itemRarityValue(committedItem.getItem()), 6.0);
            double uPickup = applyBehaviorHysteresis(ActiveBehavior.PICKUP_ITEM,
                UtilityCurves.clamp01(0.36 + 0.10 * prox + 0.08 * rarity));
            if (uPickup > bestUtility) {
                bestUtility = uPickup;
                chosen = ActiveBehavior.PICKUP_ITEM;
            }
        }

        // I. RAII Scoped Resource Destructor & Leave-No-Trace Ephemeral Block Cleanup
        //    Shares the exact same continuous risk-reachability gate as AUTONOMY (abolishes legacy bestCombatTarget==null
        //    hard mutex!) and prices reclaim urgency continuously by retained asset value (field furnace > table > pillar).
        EphemeralBlockTracker.FootprintEntry cleanupEntry = null;
        boolean allowCleanupCompetition = !urgentFlee && !bot.isPassenger()
            && (bestCombatTarget == null ? recentCombatTicks <= 40 : (uCombat < 0.65 && (recentCombatTicks <= 40 || bestTargetREff < 0.35)));
        if (allowCleanupCompetition) {
            cleanupEntry = EphemeralBlockTracker.selectNextCleanupTarget(bot);
            if (cleanupEntry != null) {
                BlockPos cleanPos = cleanupEntry.pos();
                double cleanDist = bot.position().distanceTo(Vec3.atCenterOf(cleanPos));
                boolean isFurnace = cleanupEntry.isFurnace();
                boolean isLitFurnace = isFurnace && bot.serverLevel().hasChunkAt(cleanPos)
                    && bot.serverLevel().getBlockState(cleanPos)
                        .getOptionalValue(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT).orElse(false);
                double rawClean = computeCleanupUtility(cleanupEntry.isWorkstation(), isFurnace, isLitFurnace, cleanDist);
                double uClean = applyBehaviorHysteresis(ActiveBehavior.CLEANUP_FOOTPRINT, rawClean);
                if (uClean > bestUtility) {
                    bestUtility = uClean;
                    chosen = ActiveBehavior.CLEANUP_FOOTPRINT;
                }
            }
        }

        // Minimum dwell anti-chatter guard for lateral non-emergency switches
        if (chosen != activeBehavior
            && !isEmergencyBehavior(chosen)
            && !isEmergencyBehavior(activeBehavior)
            && isLateralBehavior(activeBehavior)
            && isLateralBehavior(chosen)
            && activeBehaviorDwellTicks < MIN_LATERAL_DWELL_TICKS
            && canContinueLateralBehavior(activeBehavior, foodReserve, effectiveFollow, committedItem, cleanupEntry)) {
            chosen = activeBehavior;
        }
        ActiveBehavior prevBehavior = activeBehavior;
        if (chosen == activeBehavior) {
            activeBehaviorDwellTicks = Math.min(1000, activeBehaviorDwellTicks + 1);
        } else {
            activeBehaviorDwellTicks = 0;
        }
        activeBehavior = chosen;
        maybeEmitSocialPerceptionCues(now);
        LivingEntity shiftTarget = chosen == ActiveBehavior.COMBAT ? bestCombatTarget
            : (chosen == ActiveBehavior.FLEE ? fleeThreat : null);
        maybeEmitTacticalShift(shiftTarget);

        if (chosen != ActiveBehavior.COMBAT && chosen != ActiveBehavior.SEEK_LOS
            && chosen != ActiveBehavior.FLEE && !urgentFlee) {
            tacticalCombat.stopBlocking(bot);
            combat.cancelRangedDraw();
        }
        // Uniform transition-driven preemption hook (replaces fragile behavior whitelists!)
        if (prevBehavior == ActiveBehavior.AUTONOMY && chosen != ActiveBehavior.AUTONOMY) {
            autonomyEngine.onInterruptedByPriority();
        }
        // Note: Screen close-on-preemption is now handled cleanly with ZERO behavior whitelists by
        // workstationSession.reconcileEndOfTick(bot, loadoutPrep) right after the winning behavior executes!
        if (!retainsProgressiveMining(chosen)) {
            movementExecutor.cancelProgressiveMining(bot.serverLevel());
        }

        if (chosen != ActiveBehavior.IDLE) {
            hasIdleAnchor = false;
            recentActiveTicks = 35;
            wanderPos = null;
            wanderFriendUuid = null;
        } else if (recentActiveTicks > 0) {
            recentActiveTicks--;
            hasIdleAnchor = false;
        }

        // =========================================================================================
        // 5. Phase 1 Intent Submission -> Phase 2 Deterministic ChannelArbiter Commit
        // =========================================================================================
        if (urgentFlee && fleeThreat != null) {
            combat.submitFlee(arbiter, fleeThreat);
        }

        // Notice: if BREAK_BLOCK outbid COMBAT on MAINHAND+LOOK for the final 0.5s of mining a friend's ore,
        // we STILL let MOVE evade away from the approaching mob around the ore block!
        if (chosen == ActiveBehavior.BREAK_BLOCK && bestCombatTarget != null && bot.distanceTo(bestCombatTarget) < 5.5) {
            Vec3 awayFromMob = bot.position().subtract(bestCombatTarget.position());
            if (awayFromMob.horizontalDistanceSqr() > 0.01 && blockTaskPos != null
                && bot.getEyePosition().distanceTo(Vec3.atCenterOf(blockTaskPos)) <= 3.9) {
                arbiter.submit(ChannelArbiter.Channel.MOVE, 68, 0, "mine_kite_around_ore",
                    () -> moveAlongWorldVector(awayFromMob.normalize(), false, false));
            }
        }

        final Entity followRef = effectiveFollow;
        final ItemEntity pickupRef = committedItem;
        final EphemeralBlockTracker.FootprintEntry cleanupRef = cleanupEntry;
        final FoodProvisioner.FoodReserveProfile foodReserveRef = foodReserve;
        long decideUs = (System.nanoTime() - tDecideStart) / 1000L;

        long tCommitStart = System.nanoTime();
        switch (chosen) {
            case COMBAT -> { if (bestCombatTarget != null) combat.submitCombat(arbiter, bestCombatTarget, activelyEating, preferEatSeparation); }
            case SEEK_LOS -> { if (seekBelief != null) combat.submitSeekLos(arbiter, seekBelief); }
            case PILLAR_UP -> tickPillarUp(arbiter);
            case BREAK_BLOCK -> tickBreakBlock(arbiter);
            case PLACE_BLOCK -> tickPlaceBlock(arbiter);
            case INTERACT_BLOCK -> tickInteractBlock(arbiter);
            case CLEANUP_FOOTPRINT -> { if (cleanupRef != null) tickCleanupFootprint(cleanupRef, arbiter); }
            case SEARCH_AREA -> tickSearchArea(arbiter);
            case GOTO -> tickGoto(arbiter);
            case FOLLOW -> tickFollow(followRef, arbiter);
            case PICKUP_ITEM -> tickPickupItem(pickupRef, arbiter);
            case FORAGE_FOOD -> tickForageFood(arbiter, foodReserveRef);
            case AUTONOMY -> autonomyEngine.tickActiveAutonomy(bot, movementExecutor, fallMitigation, gaze, arbiter);
            case IDLE -> tickIdle(followRef, arbiter);
            default -> {}
        }

        // Zero-whitelist ScreenMode lease reconciliation: any screen whose lease was NOT renewed by the winning
        // behavior/planner this tick automatically closes cleanly back to WORLD!
        workstationSession.reconcileEndOfTick(bot, loadoutPrep);
        arbiter.commit();
        long commitUs = (System.nanoTime() - tCommitStart) / 1000L;
        long totalUs = (System.nanoTime() - t0Ns) / 1000L;
        AgentTelemetryProbe.recordTickTiming(
            totalUs, senseUs, sweepUs, decideUs, commitUs,
            chosen.name(), !movementExecutor.getCurrentPath().isEmpty() || movementExecutor.hasInflightSearch()
        );
    }

    @Nullable
    public Entity resolveCompanionPartner() {
        Entity explicit = resolveFollowTarget();
        if (explicit != null) return explicit;
        if (bb.primaryIntent == AgentBlackboard.PrimaryIntent.INTERACT_WITH_PLAYER
            && bb.interactPlayerName != null
            && System.currentTimeMillis() > bb.suppressSoftFollowUntilMs) {
            ServerPlayer partner = bot.getServer().getPlayerList().getPlayerByName(bb.interactPlayerName);
            if (partner != null && partner.isAlive() && partner.level() == bot.level()
                && tacticalBlackboard.isPlayerPerceivedOrTethered(bot, partner, null)) {
                return partner;
            }
        }
        return null;
    }

    private void tickCleanupFootprint(EphemeralBlockTracker.FootprintEntry target, ChannelArbiter arbiter) {
        ServerLevel level = bot.serverLevel();
        BlockPos pos = target.pos();
        if (!pos.equals(cleanupTrackedPos)) {
            cleanupTrackedPos = pos.immutable();
            cleanupBestDistSq = Double.POSITIVE_INFINITY;
            cleanupStallTicks = 0;
        }
        if (!level.hasChunkAt(pos)) {
            navigateToward(pos, false, false);
            return;
        }

        double curDistSq = bot.position().distanceToSqr(Vec3.atCenterOf(pos));
        if (curDistSq + 0.05 < cleanupBestDistSq) {
            cleanupBestDistSq = curDistSq;
            cleanupStallTicks = 0;
        } else if (movementExecutor.hasRecentMiningAdvance(pos, level.getGameTime())) {
            cleanupStallTicks = 0;
        } else if (++cleanupStallTicks > 120) {
            EphemeralBlockTracker.deferEntry(level, pos, 60_000L);
            movementExecutor.clear();
            cleanupTrackedPos = null;
            cleanupBestDistSq = Double.POSITIVE_INFINITY;
            cleanupStallTicks = 0;
            return;
        }

        if (target.isFluidSource) {
            if (!FallMitigation.isFluidSourcePresent(level, pos)) {
                EphemeralBlockTracker.markRemoved(level, pos);
                return;
            }
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) > MovementPhysics.INTERACT_REACH) {
                navigateToward(pos, false, false);
                return;
            }
            int emptySlot = InventoryManager.findEmptyBucketInHotbar(bot.getInventory());
            if (emptySlot < 0) {
                // Request E-key L2->L1 fetch if an empty bucket is in backpack; NEVER silently erase tracked fluid!
                int l2Bucket = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.BUCKET));
                if (l2Bucket >= 9) {
                    loadoutPrep.requestSlotFetch(l2Bucket);
                }
                return;
            }
            arbiter.submit(ChannelArbiter.Channel.LOOK, 70, 1, "cleanup_fluid_look",
                () -> gaze.trackPoint(bot, Vec3.atCenterOf(pos), 1.0f, false));
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 70, 1, "cleanup_fluid", true, () -> {
                if (FallMitigation.tryScoopFluidSource(bot, level, pos, emptySlot)) {
                    EphemeralBlockTracker.markRemoved(level, pos);
                    cleanupTrackedPos = null;
                    cleanupStallTicks = 0;
                }
            });
            return;
        }

        // Unified Zero-Through-Wall Mining Gate: fluid sources have empty OUTLINE shape (handled above),
        // while solid footprints require exact unobstructed OUTLINE raycast before stopping navigation!
        if (!MovementExecutor.canMineFromEye(level, bot, pos, MovementPhysics.INTERACT_REACH)) {
            navigateToward(NavigationGoal.InteractTarget.of(pos, null), false, false);
            return;
        }
        movementExecutor.clearPathOnly();

        // Unified Polymorphic Drain-Before-Break Destructor (shared by RAII cleanup & explicit break_block!)
        if (drainContainerViaSessionIfOccupied(level, pos, arbiter, "raii_drain_ephemeral")) {
            cleanupStallTicks = 0;
            return;
        }

        final BlockPos cleanPos = pos.immutable();
        movementExecutor.tickProgressiveMineBlock(bot, level, gaze, cleanPos, arbiter, "cleanup_ephemeral", false, true, -1, () -> {
            EphemeralBlockTracker.markRemoved(level, cleanPos);
            autonomyEngine.recordSelfHarvestSpot(cleanPos);
            if (cleanPos.equals(cleanupTrackedPos)) {
                cleanupTrackedPos = null;
                cleanupBestDistSq = Double.POSITIVE_INFINITY;
                cleanupStallTicks = 0;
            }
        });
    }

    /**
     * Unified Polymorphic Vanilla Container/Furnace Drainer (Zero X-Ray / Zero Item Spill):
     * Shared identically by RAII ephemeral teardown AND player/Brain {@code break_block} commands.
     * Returns {@code true} while still approaching/opening/emptying remaining items; {@code false} once empty.
     */
    private static int computeInventoryFingerprint(net.minecraft.world.entity.player.Inventory inv) {
        int h = 1;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            h = 31 * h + (st.isEmpty() ? 0 : (st.getItem().hashCode() * 37 + st.getCount() * 13 + st.getDamageValue()));
        }
        return h;
    }

    /**
     * Unified Polymorphic Vanilla Container/Furnace Drainer (Zero X-Ray / Zero Item Spill / Zero Magic Timers):
     * Shared identically by RAII ephemeral teardown AND player/Brain {@code break_block} commands.
     *
     * <p>Leverages {@code CONTAINER_MENU}'s inherited {@code PlayerInventoryOps} while the screen is open:
     * 1. Evicts clutter if full and pulls all container/furnace slots into inventory;
     * 2. Piggybacks L2->L1 hotbar swap of the optimal mining tool (e.g. Pickaxe for Furnace) inside the SAME open screen;
     * 3. Uses pure-state {@link DrainExhaustionGuard} (keyed by inventory fingerprint) so combat interruptions
     *    NEVER skip draining, while genuinely full non-evictable backpacks never infinite-loop!</p>
     */
    private boolean drainContainerViaSessionIfOccupied(
        ServerLevel level, BlockPos pos, ChannelArbiter arbiter, String owner
    ) {
        int invFp = computeInventoryFingerprint(bot.getInventory());
        if (drainExhaustionGuard.isExhausted(pos, invFp)) {
            return false;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof Container cont)) return false;
        int slots = (be instanceof AbstractFurnaceBlockEntity) ? 3 : cont.getContainerSize();
        boolean hasItems = false;
        for (int s = 0; s < slots; s++) {
            if (!cont.getItem(s).isEmpty()) {
                hasItems = true;
                break;
            }
        }
        if (!hasItems) return false;

        if (!pos.equals(drainSessionPos)) {
            drainSessionPos = pos.immutable();
            drainSessionStartFp = invFp;
        }
        WorkstationSession.Status wsStatus = workstationSession.tickPacedMenuInteraction(
            level, bot, pos, gaze, arbiter, owner, 27,
            () -> {
                BlockEntity curBe = level.getBlockEntity(pos);
                if (!(curBe instanceof Container c)) return false;
                int nSlots = (curBe instanceof AbstractFurnaceBlockEntity) ? 3 : c.getContainerSize();
                boolean movedOne = false;
                for (int s = 0; s < nSlots; s++) {
                    ItemStack st = c.getItem(s);
                    if (st.isEmpty()) continue;
                    int beforeCount = st.getCount();
                    HomesteadManager.ensureL2CapacityFor(bot, st);
                    ItemStack copy = st.copy();
                    if (bot.getInventory().add(copy)) {
                        c.setItem(s, ItemStack.EMPTY);
                        movedOne = true;
                        break;
                    } else if (copy.getCount() < beforeCount) {
                        c.setItem(s, copy);
                        movedOne = true;
                        break;
                    }
                }
                if (movedOne) {
                    c.setChanged();
                }
                if (!movedOne) return false;
                // Check whether another non-empty slot remains to shift on the next 3-tick KLM step
                for (int s = 0; s < nSlots; s++) {
                    if (!c.getItem(s).isEmpty()) return true;
                }
                return false;
            },
            () -> {
                // Inherited PlayerInventoryOps inside still-open CONTAINER_MENU:
                // Piggyback L2 -> L1 swap of optimal mining tool (e.g. Pickaxe for Furnace) before closing!
                BlockState targetState = level.getBlockState(pos);
                MovementPhysics.MiningOption toolOpt = MovementPhysics.evaluateBestMiningTool(bot, level, pos, targetState);
                if (toolOpt.bestToolSlot() >= 9) {
                    HomesteadManager.promoteToHotbar(bot.getInventory(), toolOpt.bestToolSlot());
                }
            }
        );
        if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
            navigateToward(pos, false, false);
            return true;
        }
        if (wsStatus == WorkstationSession.Status.IN_PROGRESS) {
            return true;
        }
        if (wsStatus == WorkstationSession.Status.COMPLETED) {
            int postFp = computeInventoryFingerprint(bot.getInventory());
            boolean movedAny = postFp != drainSessionStartFp;
            boolean stillHasItems = false;
            BlockEntity postBe = level.getBlockEntity(pos);
            if (postBe instanceof Container postCont) {
                int postSlots = (postBe instanceof AbstractFurnaceBlockEntity) ? 3 : postCont.getContainerSize();
                for (int s = 0; s < postSlots; s++) {
                    if (!postCont.getItem(s).isEmpty()) {
                        stillHasItems = true;
                        break;
                    }
                }
            }
            drainExhaustionGuard.recordCompletedPass(pos, movedAny, stillHasItems, postFp);
            drainSessionPos = null;
            return stillHasItems && movedAny;
        }
        // Status.FAILED (e.g. combat hurtTime interruption or pushed away): NEVER mark exhausted!
        drainSessionPos = null;
        // Yield cleanly so combat/recovery runs and next resume re-opens & drains cleanly!
        return true;
    }

    private void tickBreakBlock(ChannelArbiter arbiter) {
        if (blockTaskPos == null) {
            advanceOrCompleteBlockTask(false);
            return;
        }
        ServerLevel level = bot.serverLevel();
        if (!level.hasChunkAt(blockTaskPos)) {
            navigateToward(blockTaskPos, true);
            return;
        }
        BlockState state = level.getBlockState(blockTaskPos);
        if (state.isAir()) {
            BlockPos done = blockTaskPos;
            movementExecutor.cancelProgressiveMining(level);
            homesteadManager.onSelfBrokeBlock(done);
            autonomyEngine.recordSelfHarvestSpot(done);
            completedQueuedActionsInBatch++;
            BridgeServer.emitActionEvent(bot, "block_broken", "Finished breaking block at " + done.toShortString());
            advanceOrCompleteBlockTask(true);
            return;
        }
        if (!CompatBridge.canBreakInClaim(bot, blockTaskPos)) {
            BlockPos denied = blockTaskPos;
            BridgeServer.emitActionEvent(bot, "block_break_failed", "Denied by Flan land claim at " + denied.toShortString());
            advanceOrCompleteBlockTask(false);
            return;
        }
        // Unified Zero-Through-Wall Mining Gate: outer check uses exact same OUTLINE raycast as tickProgressiveMineBlock!
        if (!MovementExecutor.canMineFromEye(level, bot, blockTaskPos, MovementPhysics.INTERACT_REACH)) {
            BlockPos stand = homesteadManager.findAccessibleStandPosFor(level, blockTaskPos, bot.blockPosition());
            navigateToward(NavigationGoal.InteractTarget.of(blockTaskPos, stand), true, bb.allowHelperBlocks);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_break_failed", false);
            return;
        }
        movementExecutor.clearPathOnly();
        // Polymorphic Drain-Before-Break: empty any furnace/container contents via WorkstationSession before mining!
        if (drainContainerViaSessionIfOccupied(level, blockTaskPos, arbiter, "break_drain_container")) {
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_break_failed", true);
            return;
        }
        movementExecutor.tickProgressiveMineBlock(bot, level, gaze, blockTaskPos, arbiter, blockTaskReason, false);
        boolean activelyMining = isExplicitBreakActivelyProgressing(
            false, movementExecutor.hasRecentMiningAdvance(blockTaskPos, level.getGameTime())
        );
        checkExplicitBlockTaskStall(level, blockTaskPos, "block_break_failed", activelyMining);
    }

    static boolean isExplicitBreakActivelyProgressing(boolean drainingContainer, boolean hasRecentMiningAdvance) {
        return drainingContainer || hasRecentMiningAdvance;
    }

    private void tickPlaceBlock(ChannelArbiter arbiter) {
        if (blockTaskPos == null) {
            advanceOrCompleteBlockTask(false);
            return;
        }
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canPlaceInClaim(bot, blockTaskPos)) {
            BlockPos denied = blockTaskPos;
            BridgeServer.emitActionEvent(bot, "block_place_failed", "Denied by Flan land claim at " + denied.toShortString());
            advanceOrCompleteBlockTask(false);
            return;
        }
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(blockTaskPos)) > MovementPhysics.INTERACT_REACH) {
            BlockPos stand = homesteadManager.findAccessibleStandPosFor(level, blockTaskPos, bot.blockPosition());
            NavigationGoal placeGoal = stand != null
                ? NavigationGoal.StandPoint.exact(stand)
                : NavigationGoal.StandPoint.near(blockTaskPos, 2.5);
            navigateToward(placeGoal, true, bb.allowHelperBlocks);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_place_failed", false);
            return;
        }
        arbiter.submit(ChannelArbiter.Channel.LOOK, 72, 1, "place_look",
            () -> gaze.trackPoint(bot, Vec3.atCenterOf(blockTaskPos), 1.1f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 72, 1, "place_act", true, () -> {
            boolean ok = tryPlaceBlockAt(blockTaskPos, blockTaskItem);
            BlockPos done = blockTaskPos;
            if (ok) completedQueuedActionsInBatch++;
            BridgeServer.emitActionEvent(bot, ok ? "block_placed" : "block_place_failed",
                (ok ? "Placed block at " : "Failed to place block at ") + done.toShortString());
            advanceOrCompleteBlockTask(ok);
        });
    }

    private void tickInteractBlock(ChannelArbiter arbiter) {
        if (blockTaskPos == null) {
            advanceOrCompleteBlockTask(false);
            return;
        }
        ServerLevel level = bot.serverLevel();
        if (!level.hasChunkAt(blockTaskPos)) {
            navigateToward(blockTaskPos, true);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_interact_failed", false);
            return;
        }
        // Universal Look-and-Sync Invariant: interacting with ANY Container/Furnace uses real WorkstationSession
        // (lid open -> visual inspection -> L3 belief sync if owned -> close -> report observed contents to Brain!).
        BlockEntity be = level.getBlockEntity(blockTaskPos);
        if (be instanceof Container) {
            final BlockPos targetPos = blockTaskPos.immutable();
            final String[] observedSummary = {"空"};
            WorkstationSession.Status st = workstationSession.tickMenuInteraction(
                level, bot, targetPos, gaze, arbiter, "interact_inspect_container",
                WorkstationSession.computeDwellTicks(2),
                () -> {
                    BlockEntity curBe = level.getBlockEntity(targetPos);
                    if (!(curBe instanceof Container c)) return false;
                    if (homesteadManager.isOwnedContainerPos(targetPos)) {
                        homesteadManager.openAndAuditOwnedStorage(bot, targetPos);
                    } else if (curBe instanceof AbstractFurnaceBlockEntity fbe) {
                        homesteadManager.syncOpenedFurnaceBelief(targetPos, fbe);
                    }
                    observedSummary[0] = HomesteadManager.formatContainerSummary(c, 12);
                    return true;
                }
            );
            if (st == WorkstationSession.Status.NEED_APPROACH) {
                BlockPos stand = homesteadManager.findAccessibleStandPosFor(level, targetPos, bot.blockPosition());
                navigateToward(NavigationGoal.InteractTarget.of(targetPos, stand), true, bb.allowHelperBlocks);
                checkExplicitBlockTaskStall(level, targetPos, "block_interact_failed", false);
                return;
            }
            if (st == WorkstationSession.Status.IN_PROGRESS) {
                blockTaskNoProgressTicks = 0;
                return;
            }
            String blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(targetPos).getBlock()).getPath();
            if (st == WorkstationSession.Status.COMPLETED) {
                completedQueuedActionsInBatch++;
                BridgeServer.emitActionEvent(bot, "block_interacted",
                    "Opened " + blockId + " at " + targetPos.toShortString() + " -> contents: [" + observedSummary[0] + "]");
                advanceOrCompleteBlockTask(true);
            } else {
                BridgeServer.emitActionEvent(bot, "block_interact_failed",
                    "Could not open " + blockId + " at " + targetPos.toShortString());
                advanceOrCompleteBlockTask(false);
            }
            return;
        }

        WorkstationSession.Status st = workstationSession.tickDirectUseBlock(
            level, bot, blockTaskPos, gaze, arbiter, "interact_block", MovementPhysics.INTERACT_REACH, () -> {
                BlockPos done = blockTaskPos;
                completedQueuedActionsInBatch++;
                BridgeServer.emitActionEvent(bot, "block_interacted",
                    "Interacted with block at " + done.toShortString());
                advanceOrCompleteBlockTask(true);
            }
        );
        if (st == WorkstationSession.Status.NEED_APPROACH) {
            BlockPos stand = homesteadManager.findAccessibleStandPosFor(level, blockTaskPos, bot.blockPosition());
            navigateToward(NavigationGoal.InteractTarget.of(blockTaskPos, stand), true, bb.allowHelperBlocks);
            checkExplicitBlockTaskStall(level, blockTaskPos, "block_interact_failed", false);
        } else if (st == WorkstationSession.Status.IN_PROGRESS) {
            blockTaskNoProgressTicks = 0;
        }
    }

    /**
     * Physical no-progress circuit breaker for explicit block tasks (INTERACT/BREAK/PLACE):
     * Prevents infinite deadlocks when a target is occluded or sealed behind an unreachable barrier,
     * diagnosing the exact occluding block and checking whether the bot is trapped in a sealed enclosure!
     */
    private boolean checkExplicitBlockTaskStall(
        ServerLevel level, BlockPos targetPos, String failEventName, boolean activelyProgressing
    ) {
        if (activelyProgressing) {
            blockTaskNoProgressTicks = 0;
            return false;
        }
        double distSq = bot.position().distanceToSqr(Vec3.atCenterOf(targetPos));
        boolean movedMeaningfully = bot.getDeltaMovement().horizontalDistanceSqr() > 0.0025;
        if (distSq + 0.05 < blockTaskBestDistSq) {
            blockTaskBestDistSq = distSq;
            blockTaskNoProgressTicks = 0;
            return false;
        }
        if (movedMeaningfully && blockTaskNoProgressTicks < 60) {
            return false;
        }
        blockTaskNoProgressTicks++;
        if (blockTaskNoProgressTicks < 140) {
            return false;
        }

        // Diagnose exact physical occlusion, unbreakable block, or enclosure trap before failing cleanly and advancing queue!
        String detail = "Target at " + targetPos.toShortString() + " is occluded or unreachable after approach timeout";
        BlockState targetSt = level.getBlockState(targetPos);
        if (MovementExecutor.canMineFromEye(level, bot, targetPos, MovementPhysics.BLOCK_INTERACT_REACH)
            && !targetSt.isAir()
            && (targetSt.getDestroySpeed(level, targetPos) < 0.0f
                || targetSt.getDestroyProgress(bot, level, targetPos) <= 0.0f)) {
            String targetId = BuiltInRegistries.BLOCK.getKey(targetSt.getBlock()).getPath();
            detail = "Target " + targetId + " at " + targetPos.toShortString() + " is unbreakable or cannot be mined";
        } else {
            BlockHitResult occ = WorkstationSession.firstOccludingHitFromEye(level, bot.getEyePosition(), targetPos, 5.2);
            if (occ != null) {
                String occId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(occ.getBlockPos()).getBlock()).getPath();
                detail += " (occluded by " + occId + " at " + occ.getBlockPos().toShortString() + ")";
            }
        }

        long nowMs = System.currentTimeMillis();
        if (nowMs - lastLocalTrapCheckMs >= 15_000L) {
            lastLocalTrapCheckMs = nowMs;
            BlockPos bp = bot.blockPosition();
            HomesteadTopology.BreakCostEvaluator eval = HomesteadTopology.liveEvaluator(level, bot, homesteadManager, true);
            HomesteadTopology.BreachPlan esc = HomesteadTopology.solveEscapeFromBox(
                level, bp, bp.getX() - 3, bp.getX() + 3, bp.getY() - 1, bp.getY() + 2, bp.getZ() - 3, bp.getZ() + 3,
                eval, LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory()) >= 0
            );
            if (esc.outcome() == HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE
                || esc.outcome() == HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT) {
                String barrier = esc.dominantBarrierBlockId().isEmpty() ? "solid_barrier" : esc.dominantBarrierBlockId();
                BridgeServer.emitActionEvent(bot, "trapped_in_enclosure",
                    "Trapped inside sealed enclosure at " + bp.toShortString()
                        + " (outcome=" + esc.outcome().name().toLowerCase()
                        + ", barrier=" + barrier + ", minBreakTicks=" + esc.totalBreakTicks() + ")");
            }
        }

        BridgeServer.emitActionEvent(bot, failEventName, detail);
        advanceOrCompleteBlockTask(false);
        return true;
    }

    /** Behaviors that legitimately drive progressive block mining across consecutive ticks. */
    static boolean retainsProgressiveMining(ActiveBehavior b) {
        return b == ActiveBehavior.BREAK_BLOCK
            || b == ActiveBehavior.CLEANUP_FOOTPRINT
            || b == ActiveBehavior.GOTO
            || b == ActiveBehavior.FOLLOW
            || b == ActiveBehavior.AUTONOMY
            || b == ActiveBehavior.PILLAR_UP;
    }

    /** True iff overhead ceiling block can be broken reasonably with current tools (never punch stone barehanded!). */
    static boolean canBreakCeilingForPillar(BlockState ceilSt, MovementPhysics.MiningOption mine) {
        if (ceilSt == null || mine == null || mine.mineTicks() > 90) return false;
        if (ceilSt.requiresCorrectToolForDrops() && !mine.willDrop()) return false;
        return true;
    }

    /**
     * Unified Pure-Input Pillar-Up delegated to MovementExecutor.tickUnifiedPillarStep
     * (single source of truth shared across Pathfinder, combat vertical escape, and explicit /agent pillar).
     */
    private void tickPillarUp(ChannelArbiter arbiter) {
        if (pillarRemaining <= 0) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_done", "Finished pillaring up");
            return;
        }

        ServerLevel level = bot.serverLevel();
        BlockPos curCell = bot.blockPosition();
        if (curCell.getY() > pillarLastY) {
            pillarLastY = curCell.getY();
            pillarStallTicks = 0;
        } else if (++pillarStallTicks > 160) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed",
                "Pillaring stalled with no altitude gain at " + curCell.toShortString());
            return;
        }

        MovementPhysics.PillarPlacementOption opt = MovementPhysics.selectBestPillarOption(
            level, bot, curCell, bot.getY(), 0.92
        );
        if (opt == null && !movementExecutor.isInCriticalMicroFrame(bot, fallMitigation)) {
            // Unified ceiling-break pillar capability: break the lowest solid natural ceiling block obstructing
            // pillar clearance ONLY when we actually have a viable tool (never punch stone/ore barehanded!).
            BlockPos ceilingPos = curCell.above();
            BlockState ceilSt = level.getBlockState(ceilingPos);
            if (ceilSt.getCollisionShape(level, ceilingPos).isEmpty()) {
                BlockPos upperCeiling = curCell.above(2);
                BlockState upperSt = level.getBlockState(upperCeiling);
                if (!upperSt.getCollisionShape(level, upperCeiling).isEmpty()
                    && upperCeiling.getY() < Math.floor(bot.getY()) + 1.05 + MovementPhysics.entityHeight()) {
                    ceilingPos = upperCeiling;
                    ceilSt = upperSt;
                }
            }
            if (!ceilSt.isAir()
                && !ceilSt.getCollisionShape(level, ceilingPos).isEmpty()
                && !Pathfinder.isHazard(level, ceilingPos)
                && !(ceilSt.getBlock() instanceof net.minecraft.world.level.block.FallingBlock)
                && ceilSt.getDestroySpeed(level, ceilingPos) >= 0.0f
                && !ceilSt.is(net.minecraft.world.level.block.Blocks.OBSIDIAN)
                && CompatBridge.canEditClaim(bot, ceilingPos)
                && !SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, ceilingPos, ceilSt)
                && worldView.sampleAnthropicPotential(level, ceilingPos) < 0.42
                && LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory()) >= 0) {
                MovementPhysics.MiningOption mine = MovementPhysics.evaluateBestMiningTool(bot, level, ceilingPos, ceilSt);
                if (canBreakCeilingForPillar(ceilSt, mine)) {
                    movementExecutor.tickProgressiveMineBlock(bot, level, gaze, ceilingPos, arbiter, "pillar_break_ceiling", true);
                    return;
                }
                String blockId = BuiltInRegistries.BLOCK.getKey(ceilSt.getBlock()).getPath();
                clearBlockTask();
                BridgeServer.emitActionEvent(bot, "pillar_failed",
                    "Overhead block " + blockId + " requires a proper mining tool not currently in inventory (mineTicks=" + mine.mineTicks() + ")");
                return;
            }
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed",
                "Current surface or blocks do not physically support jump-pillaring here");
            return;
        }

        BlockPos placePos = opt != null ? opt.placePos() : curCell;
        double targetSurfY = opt != null ? opt.newSurfaceY() : (curCell.getY() + 1.0);
        int slot = opt != null ? opt.inventorySlot() : -1;
        MovementExecutor.PillarStepOutcome outcome = movementExecutor.tickUnifiedPillarStep(
            bot, level, gaze, placePos, targetSurfY, slot, arbiter, blockTaskReason, 93, () -> {
                pillarRemaining--;
                pillarStallTicks = 0;
            }
        );
        if (outcome == MovementExecutor.PillarStepOutcome.FAILED) {
            clearBlockTask();
            BridgeServer.emitActionEvent(bot, "pillar_failed", "Interrupted or blocked overhead while pillaring");
        }
    }

    /**
     * Pure-Input Survival Reflex Intents (submits into ChannelArbiter; ZERO setDeltaMovement velocity cheats!).
     */
    /** True iff bot should pour water at feet to self-extinguish fire (always on dry land at ANY HP, or critical HP in lava). */
    static boolean shouldSelfExtinguishFire(boolean onFire, boolean inLava, boolean hasFireResistance, float health) {
        if (!onFire || hasFireResistance) return false;
        return !inLava || health < 14.0f;
    }

    private void submitSurvivalReflexIntents() {
        if (bot.isPassenger()) return;
        ServerLevel level = bot.serverLevel();
        boolean survival = bot.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;

        // Keep afloat naturally via vanilla jump key when in water/lava — EXCEPT while intentionally diving
        // toward an underwater goal (prevents 1..3 tick repath gaps from popping her back to the surface!).
        // Emergency oxygen reflex (Priority 1 below, MOVE=97) ALWAYS overrides diving when air gets low.
        if (bot.isInLava() || (bot.isInWater() && !movementExecutor.isActivelyDiving(bot))) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 25, 0, "swim_float", () -> bot.setJumping(true));
        }

        // Priority 1: Dynamic AquaticProfile Oxygen Reflex -> surface toward nearest observed breath source
        if (bot.isEyeInFluid(FluidTags.WATER)) {
            AquaticPhysics.AquaticProfile aquaProfile = AquaticPhysics.AquaticProfile.fromBot(bot);
            double depthToBreath = AquaticPhysics.estimateObservedDepthToBreath(
                worldView.getVoxelGrid(), level, worldView, bot.blockPosition()
            );
            if (aquaProfile.needsEmergencySurface(depthToBreath)) {
                BlockPos breathTarget = worldView.getVoxelGrid().findNearestBreathSource(bot.blockPosition(), 14);
                if (breathTarget == null && !Pathfinder.isPassable(level, bot.blockPosition().above())) {
                    breathTarget = findNearestSafeShore(level, bot.blockPosition(), 8);
                }
                final BlockPos targetPos = breathTarget;
                if (targetPos != null) {
                    Vec3 breathAim = Vec3.atCenterOf(targetPos);
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 96, 2, "drown_escape_look",
                        () -> gaze.trackPoint(bot, breathAim, 1.35f, false));
                }
                arbiter.submit(ChannelArbiter.Channel.MOVE, 97, 2, "drown_escape", () -> {
                    bot.setShiftKeyDown(false);
                    bot.setJumping(true);
                    if (targetPos != null) {
                        MovementExecutor.projectWorldMoveToInputs(
                            bot, Vec3.atCenterOf(targetPos).subtract(bot.position()), true, false
                        );
                    }
                });
            }
        }

        // Priority 2: Lava / Fire Escape -> swim to shore first; once on dry land (at ANY HP!) or critical HP in lava,
        // immediately douse self-fire using WATER_BUCKET from L1 hotbar OR L2 backpack and scoop water right back up!
        boolean hasFireRes = bot.hasEffect(net.minecraft.world.effect.MobEffects.FIRE_RESISTANCE);
        if (survival && (bot.isInLava() || bot.isOnFire())) {
            if (!level.dimensionType().ultraWarm() && fireWaterPickupPos == null
                && shouldSelfExtinguishFire(bot.isOnFire(), bot.isInLava(), hasFireRes, bot.getHealth())) {
                int waterSlot = InventoryManager.findWaterBucketInHotbar(bot.getInventory());
                if (waterSlot < 0) {
                    int l2Water = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.WATER_BUCKET));
                    if (l2Water >= 9) {
                        waterSlot = HomesteadManager.promoteToHotbar(bot.getInventory(), l2Water);
                    }
                }
                BlockPos feetPos = bot.blockPosition();
                BlockPos belowPos = feetPos.below();
                if (waterSlot >= 0 && !level.getBlockState(belowPos).isAir() && CompatBridge.canUseBucketInClaim(bot, feetPos)) {
                    final int useSlot = waterSlot;
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 98, 2, "fire_douse_look",
                        () -> gaze.trackAngles(bot, bot.getYRot(), 88.0f, 1.55f, false, 1.5f));
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 98, 2, "fire_douse", true, () -> {
                        bot.getInventory().selected = useSlot;
                        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(belowPos).add(0, 0.5, 0), Direction.UP, belowPos, false);
                        bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        BlockState afterWater = level.getBlockState(feetPos);
                        if (FallMitigation.isFluidSourcePresent(level, feetPos)) {
                            EphemeralBlockTracker.recordPlacedBlock(level, feetPos, afterWater, "fire_douse");
                        }
                        fireWaterPickupPos = feetPos.immutable();
                        fireWaterPickupDelay = 8;
                        fireWaterPickupRetries = 0;
                    });
                }
            }
            if (bot.isInLava()) {
                BlockPos shore = findNearestSafeShore(level, bot.blockPosition(), 6);
                arbiter.submit(ChannelArbiter.Channel.MOVE, 98, 2, "lava_escape", () -> {
                    bot.setJumping(true);
                    if (shore != null) {
                        MovementExecutor.projectWorldMoveToInputs(bot, Vec3.atBottomCenterOf(shore).subtract(bot.position()), true, false);
                    }
                });
            }
        }

        // Priority 3: Reactive Falling-Block Dodge & Suffocation Escape (physical reflex replacing ceiling X-Ray!)
        if (survival) {
            // 3a. Dodge visible falling sand/gravel descending directly overhead
            var fallingBox = bot.getBoundingBox().inflate(0.85, 0.0, 0.85).expandTowards(0.0, 5.0, 0.0);
            var fallingList = level.getEntitiesOfClass(
                net.minecraft.world.entity.item.FallingBlockEntity.class,
                fallingBox,
                e -> e.isAlive() && e.getY() > bot.getY() + 0.35 && e.getDeltaMovement().y < -0.02
            );
            if (!fallingList.isEmpty()) {
                movementExecutor.cancelProgressiveMining(level);
                BlockPos dodgePos = findSafeLateralDodgeTile(level, bot.blockPosition());
                if (dodgePos != null) {
                    Vec3 dodgeCenter = Vec3.atBottomCenterOf(dodgePos);
                    arbiter.submit(ChannelArbiter.Channel.MOVE, 96, 3, "falling_block_dodge",
                        () -> MovementExecutor.projectWorldMoveToInputs(bot, dodgeCenter.subtract(bot.position()), true, false));
                }
            }

            // 3b. Suffocation self-rescue if buried inside sand/gravel/solid block
            if (bot.isInWall()) {
                BlockPos eyeBlock = BlockPos.containing(bot.getEyePosition());
                BlockState eyeState = level.getBlockState(eyeBlock);
                BlockPos breakPos = (!eyeState.isAir() && eyeState.getDestroySpeed(level, eyeBlock) >= 0.0f)
                    ? eyeBlock
                    : bot.blockPosition();
                BlockState breakState = level.getBlockState(breakPos);
                if (!breakState.isAir() && breakState.getDestroySpeed(level, breakPos) >= 0.0f
                    && CompatBridge.canEditClaim(bot, breakPos)) {
                    movementExecutor.tickProgressiveMineBlock(
                        bot, level, gaze, breakPos, arbiter, "suffocation_rescue", false, true
                    );
                }
            }
        }
    }

    private int nbvScanHoldTicks = 0;
    private int nbvScanCooldownTicks = 0;
    private float nbvTargetYaw = 0.0f;
    private float nbvTargetPitch = 0.0f;

    private void submitNbvActiveGazeIntent() {
        if (bot.isPassenger() || recentCombatTicks > 0) {
            nbvScanHoldTicks = 0;
            return;
        }
        if (nbvScanCooldownTicks > 0) {
            nbvScanCooldownTicks--;
            return;
        }
        if (nbvScanHoldTicks > 0) {
            nbvScanHoldTicks--;
            final float ty = nbvTargetYaw;
            final float tp = nbvTargetPitch;
            arbiter.submit(ChannelArbiter.Channel.LOOK, 42, 0, "nbv_active_scan",
                () -> gaze.trackAngles(bot, ty, tp, 0.72f, false, 8.0f));
            if (nbvScanHoldTicks == 0) {
                nbvScanCooldownTicks = 12;
            }
            return;
        }
        LocalVoxelGrid.NbvResult nbv = worldView.getLastNbv();
        boolean enclosedOrCave = worldView.isSubterranean(bot.serverLevel(), bot.blockPosition())
            || (nbv.opticalFrontierCount() >= 8 && nbv.opennessRatio() < 0.55);
        if (!enclosedOrCave || nbv.bestGain() < 3.5) return;

        // Only turn if the highest-gain frontier lies noticeably outside the current foveal direction
        float yawDiff = Math.abs(Mth.wrapDegrees(nbv.bestYawDeg() - bot.getYRot()));
        float pitchDiff = Math.abs(nbv.bestPitchDeg() - bot.getXRot());
        if (yawDiff < 24.0f && pitchDiff < 18.0f) return;

        nbvTargetYaw = nbv.bestYawDeg();
        nbvTargetPitch = nbv.bestPitchDeg();
        nbvScanHoldTicks = 8;
        final float ty = nbvTargetYaw;
        final float tp = nbvTargetPitch;
        arbiter.submit(ChannelArbiter.Channel.LOOK, 42, 0, "nbv_active_scan",
            () -> gaze.trackAngles(bot, ty, tp, 0.72f, false, 8.0f));
    }

    @Nullable
    private static BlockPos findSafeLateralDodgeTile(ServerLevel level, BlockPos origin) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos cand = origin.relative(d);
            if (Pathfinder.isPassable(level, cand)
                && !Pathfinder.isHazard(level, cand)
                && !level.getBlockState(cand.below()).getCollisionShape(level, cand.below()).isEmpty()) {
                return cand.immutable();
            }
        }
        return null;
    }

    private void tickFireEscapeWaterPickup(ChannelArbiter arbiter) {
        if (fireWaterPickupPos == null || --fireWaterPickupDelay > 0) return;
        ServerLevel level = bot.serverLevel();
        BlockPos pos = fireWaterPickupPos;

        if (!FallMitigation.isFluidSourcePresent(level, pos)) {
            EphemeralBlockTracker.markRemoved(level, pos);
            fireWaterPickupPos = null;
            fireWaterPickupRetries = 0;
            return;
        }
        double reach = MovementPhysics.BLOCK_INTERACT_REACH;
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > reach * reach || ++fireWaterPickupRetries > 20) {
            // Abandon immediate pickup loop but leave EphemeralBlockTracker intact for Leave-No-Trace!
            fireWaterPickupPos = null;
            fireWaterPickupRetries = 0;
            return;
        }
        int emptySlot = InventoryManager.findEmptyBucketInHotbar(bot.getInventory());
        if (emptySlot < 0) return;

        arbiter.submit(ChannelArbiter.Channel.LOOK, 91, 1, "fire_pickup_look",
            () -> gaze.trackPoint(bot, Vec3.atCenterOf(pos), 1.35f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 91, 1, "fire_pickup", true, () -> {
            if (FallMitigation.tryScoopFluidSource(bot, level, pos, emptySlot)) {
                EphemeralBlockTracker.markRemoved(level, pos);
                fireWaterPickupPos = null;
                fireWaterPickupRetries = 0;
            }
        });
    }

    /**
     * Overworld-Sovereign Home Gravity Tracking:
     * Visiting non-Overworld dimensions NEVER resets awayFromHomeTicks; instead accumulates 1.3x homesickness
     * and triggers a peaceful return home once sightseeing satisfies her wanderlust!
     */
    private void tickHomeGravity() {
        String dimKey = currentDimKey();
        String primaryHomeDim = HomeGravityField.primaryHomeDim();
        if (primaryHomeDim.equals(dimKey) && overworldFallbackAnchor == null) {
            overworldFallbackAnchor = bot.blockPosition();
        }
        HomeGravityField.GravitySample sample = currentGravity();
        if (sample.inAnyComfortZone()) {
            awayFromHomeTicks = Math.max(0, awayFromHomeTicks - 4);
            awayFromHomeFrac = 0.0;
        } else {
            // Exact 1.3x homesickness accumulation outside primary home dimension (matches HomeGravityField spec!)
            awayFromHomeFrac += sample.inNonHomeDimension() ? 1.3 : 1.0;
            int whole = (int) awayFromHomeFrac;
            if (whole > 0) {
                awayFromHomeFrac -= whole;
                awayFromHomeTicks = Math.min(HomeGravityField.AWAY_CAP_TICKS, awayFromHomeTicks + whole);
            }
        }

        // Autonomous return to Primary Home dimension when homesick after cross-dimension sightseeing & idle
        if (sample.shouldReturnToOverworld() && activeBehavior == ActiveBehavior.IDLE
            && bb.followTargetName == null && recentCombatTicks == 0) {
            companion.requestDimensionTravel(bot, primaryHomeDim, recentCombatTicks, true);
        }
    }

    public HomeGravityField.GravitySample getCurrentGravitySample() {
        return currentGravity();
    }

    private HomeGravityField.GravitySample currentGravity() {
        return HomeGravityField.evaluate(
            currentDimKey(), bot.position(), overworldFallbackAnchor, awayFromHomeTicks, companion.getMoodWanderlust()
        );
    }

    private BlockPos currentHomeTarget() {
        BlockPos homestead = homesteadManager.getHomesteadAnchor();
        String primaryHomeDim = HomeGravityField.primaryHomeDim();
        if (homestead != null && primaryHomeDim.equals(currentDimKey())) {
            return homestead;
        }
        HomeGravityField.GravitySample sample = currentGravity();
        if (sample.dominantHomeName() != null) {
            AgentConfig.HomeNode node = HomeGravityField.find(primaryHomeDim, sample.dominantHomeName());
            if (node != null) return new BlockPos(node.x, node.y, node.z);
        }
        return overworldFallbackAnchor != null ? overworldFallbackAnchor : bot.blockPosition();
    }

    private String currentDimKey() {
        return bot.serverLevel().dimension().location().toString();
    }

    private void tickFollow(@Nullable Entity target, ChannelArbiter arbiter) {
        if (target == null || !target.isAlive() || target.level() != bot.level()) return;

        boolean mirrorSneak = companion.shouldSneakWithPartner(target);
        boolean partnerSprinting = target.isSprinting() || bot.distanceTo(target) > companion.orbitMaxDist + 2.0;

        // Information-Throttle: Only spend LOOK on social eye-contact when walking calmly & NOT action-locked
        // in parkour/jump/sprint over hazards! While sprinting or jumping gaps, eyes watch the terrain!
        if (!partnerSprinting && !movementExecutor.isActionLocked(bot, fallMitigation)) {
            Vec3 gazePoint = companion.computeSaliencyGazePoint(bot, tacticalBlackboard, target);
            if (gazePoint != null) {
                arbiter.submit(ChannelArbiter.Channel.LOOK, 46, 0, "companion_gaze",
                    () -> gaze.trackPoint(bot, gazePoint, 0.65f, false));
            }
        }

        if (target instanceof ServerPlayer sp && sp.getAbilities().flying) {
            BlockPos groundTarget = projectToGround(bot.serverLevel(), sp.blockPosition());
            if (Math.hypot(groundTarget.getX() + 0.5 - bot.getX(), groundTarget.getZ() + 0.5 - bot.getZ()) > bb.followDistance) {
                navigateToward(groundTarget, false, false);
            }
            return;
        }

        // Polite Proxemics Companion Spot + Unified Tier-0 -> Tier-1 Navigation (handles caves & vertical climb naturally!)
        boolean allowFollowMut = bb.allowHelperBlocks && companion.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
        boolean allowFollowMine = allowFollowMut && worldView.isSubterranean(bot.serverLevel(), bot.blockPosition());
        BlockPos politeSpot = companion.computePoliteCompanionSpot(bot, target);
        movementExecutor.tickNavigate(
            bot, politeSpot, 1.4, partnerSprinting && !mirrorSneak,
            allowFollowMut, allowFollowMine, 0.88, true, fallMitigation, arbiter
        );
        if (mirrorSneak) {
            arbiter.submit(ChannelArbiter.Channel.MOVE, 61, 0, "companion_sneak_mirror", () -> {
                bot.setShiftKeyDown(true);
                bot.setSprinting(false);
            });
        }
    }

    private void tickGoto(ChannelArbiter arbiter) {
        if (bb.gotoPos == null) return;
        double dist = bot.position().distanceTo(Vec3.atBottomCenterOf(bb.gotoPos));
        if (dist <= bb.gotoTolerance) {
            BlockPos reached = bb.gotoPos;
            bb.gotoPos = null;
            resetPath();
            BridgeServer.emitActionEvent(bot, "arrived", "Arrived at " + reached.toShortString());
            return;
        }
        boolean allowMut = bb.allowHelperBlocks && companion.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
        boolean allowMine = companion.terrainPolicy == CompanionDirector.TerrainPolicy.WORK_ALLOWED || allowMut;
        movementExecutor.tickNavigate(bot, bb.gotoPos, bb.gotoTolerance, true, allowMut, allowMine, 0.88, true, fallMitigation, arbiter);
    }

    private void tickSearchArea(ChannelArbiter arbiter) {
        ServerLevel level = bot.serverLevel();
        BlockPos center = bb.searchCenter != null ? bb.searchCenter : currentHomeTarget();
        double radius = Math.max(8.0, Math.min(bb.searchRadius, 40.0));

        if (currentSearchWaypoint == null || --searchWaypointTimeout <= 0
            || bot.position().distanceTo(Vec3.atBottomCenterOf(currentSearchWaypoint)) <= 2.2) {
            currentSearchWaypoint = pickBlindSearchPoint(level, center, radius);
            searchWaypointTimeout = 140;
            resetPath();
        }
        if (currentSearchWaypoint != null) {
            movementExecutor.tickNavigate(bot, currentSearchWaypoint, 1.8, false, false, false, 0.85, true, fallMitigation, arbiter);
            // Information-entropy driven search gaze: inspect the highest-staleness unobserved sector (zero sinusoidal wag!)
            float entropyYaw = pickHighestEntropyLookYaw(10.0);
            arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 0, "search_entropy_scan",
                () -> gaze.trackAngles(bot, entropyYaw, 2.0f, 0.65f, false, 10.0f));
        }
    }

    /** Selects the horizontal viewing azimuth whose 8x8x8 sector in SubjectiveWorldView has the highest staleness/entropy. */
    private float pickHighestEntropyLookYaw(double sampleDist) {
        long now = System.currentTimeMillis();
        float bestYaw = bot.getYRot();
        double bestEntropy = -1.0;
        for (int i = 0; i < 8; i++) {
            float yaw = i * 45.0f;
            double rad = Math.toRadians(yaw);
            int sx = (int) Math.floor(bot.getX() - Math.sin(rad) * sampleDist);
            int sy = (int) Math.floor(bot.getY() + 1.0);
            int sz = (int) Math.floor(bot.getZ() + Math.cos(rad) * sampleDist);
            double staleness = worldView.sectorStaleness(sx, sy, sz, now);
            // Slight continuity penalty for huge 180-deg whips so gaze glides across fresh sectors naturally
            double turnPenalty = Math.abs(Mth.wrapDegrees(yaw - bot.getYRot())) / 720.0;
            double score = staleness - turnPenalty;
            if (score > bestEntropy) {
                bestEntropy = score;
                bestYaw = yaw;
            }
        }
        return bestYaw;
    }

    private void tickIdle(@Nullable Entity partner, ChannelArbiter arbiter) {
        // 1. Idle empty water bucket refill
        if (!bot.isPassenger() && !bot.serverLevel().dimensionType().ultraWarm()
            && InventoryManager.findWaterBucketInHotbar(bot.getInventory()) < 0) {
            if (tickIdleBucketRefill(arbiter)) return;
        } else {
            bucketRefillWaterPos = null;
        }

        // 2. Return home ONLY after distant foraging (inventory storage unloading is owned solely by AutonomyEngine's
        //    distance-coupled store_surplus_l3 so tickIdle NEVER runs a contradicting P_inv>0.65 no-mine A* storm!)
        if (needReturnHomeAfterForage && hasAnyFoodInInventory()) {
            needReturnHomeAfterForage = false;
            forageRoamPos = null;
            BlockPos homeTarget = currentHomeTarget();
            if (returnHomePos == null && bot.blockPosition().distSqr(homeTarget) > 100.0) {
                returnHomePos = homeTarget;
                returnHomeTimeout = 240;
            }
        }
        if (returnHomePos != null && !bot.isPassenger()) {
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(returnHomePos)) <= 4.0 || --returnHomeTimeout <= 0) {
                returnHomePos = null;
            } else {
                hasIdleAnchor = false;
                boolean allowSubEscape = worldView.isSubterranean(bot.serverLevel(), bot.blockPosition());
                movementExecutor.tickNavigate(bot, returnHomePos, 3.0, false, allowSubEscape, allowSubEscape, 0.90, true, fallMitigation, arbiter);
                return;
            }
        }

        // 3. Ambient Life Micro-Affordances (seek rain roof/canopy or night campfire) & Mood-Scaled Wandering
        if (partner == null && !bot.isPassenger()) {
            if (wanderFriendUuid != null) {
                Entity friend = bot.serverLevel().getEntity(wanderFriendUuid);
                if (friend instanceof LivingEntity le && TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0
                    && bot.distanceTo(friend) > 3.4 && bot.distanceTo(friend) < 22.0 && --wanderTimeout > 0) {
                    hasIdleAnchor = false;
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 35, 0, "idle_friend_look",
                        () -> gaze.trackPoint(bot, friend.getEyePosition(), 0.55f, false));
                    arbiter.submit(ChannelArbiter.Channel.MOVE, 22, 0, "idle_friend_walk",
                        () -> moveAlongWorldVector(friend.position().subtract(bot.position()), false, false));
                    return;
                }
                wanderFriendUuid = null;
                wanderCooldown = 100 + bot.getRandom().nextInt(100);
            } else if (wanderPos != null) {
                if (bot.position().distanceTo(Vec3.atBottomCenterOf(wanderPos)) > 1.8 && --wanderTimeout > 0) {
                    hasIdleAnchor = false;
                    movementExecutor.tickNavigate(bot, wanderPos, 1.6, false, false, false, 0.85, false, fallMitigation, arbiter);
                    return;
                }
                wanderPos = null;
                wanderCooldown = 100 + bot.getRandom().nextInt(100);
            } else if (--sectorWanderCooldown <= 0) {
                sectorWanderCooldown = 500 + bot.getRandom().nextInt(400);
                BlockPos comfort = companion.findAmbientComfortSpot(bot);
                if (comfort != null) {
                    wanderPos = comfort;
                    wanderTimeout = 160;
                } else {
                    pickSectorWanderTarget();
                }
            } else if (--wanderCooldown <= 0) {
                pickIdleWanderTarget();
            }
        }

        // 4. Joint Attention Saliency Gaze (speaker / acoustic alert / worksite / relaxed scenery)
        Vec3 saliency = companion.computeSaliencyGazePoint(bot, tacticalBlackboard, partner);
        if (saliency != null) {
            arbiter.submit(ChannelArbiter.Channel.LOOK, 38, 0, "idle_saliency",
                () -> gaze.trackPoint(bot, saliency, 0.60f, false));
            idleTargetYaw = bot.getYRot();
            idleTargetPitch = bot.getXRot();
        } else {
            if (--idleLookCooldown <= 0) {
                idleLookCooldown = 70;
                idleTargetYaw = pickHighestEntropyLookYaw(12.0);
                idleTargetPitch = 0.0f;
            }
            arbiter.submit(ChannelArbiter.Channel.LOOK, 20, 0, "idle_entropy_gaze",
                () -> gaze.trackAngles(bot, idleTargetYaw, idleTargetPitch, 0.35f, false, 8.0f));
        }

        // 5. Passive displacement check
        checkIdlePassiveDisplacement();
    }

    private void checkIdlePassiveDisplacement() {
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
            String cause = bot.isPassenger() ? "乘坐载具移动" : (bot.isInWater() ? "水流推动" : "外力推动");
            ServerLevel lvl = bot.serverLevel();
            BlockPos curBp = bot.blockPosition();
            BlockPos originBp = BlockPos.containing(lastIdleAnchorPos);
            Pathfinder.Capabilities caps = Pathfinder.Capabilities.fromBot(bot, false, false);
            List<Pathfinder.PathStep> returnPath = Pathfinder.findPath(lvl, curBp, originBp, 1.5, caps);
            double dropY = lastIdleAnchorPos.y - bot.getY();
            boolean inHazard = Pathfinder.isHazard(lvl, curBp) || Pathfinder.isHazard(lvl, curBp.below());
            boolean highReturnCost = inHazard || dropY >= 2.5 || (moved >= 2.5 && returnPath.isEmpty())
                || returnPath.size() >= Math.max(8, (int) Math.ceil(moved * 2.2));

            if (highReturnCost && (now - lastPassiveMoveEmitMs) > PASSIVE_EMIT_COOLDOWN_MS) {
                lastPassiveMoveEmitMs = now;
                pendingPassiveOrigin = null;
                String costReason = inHazard ? "落入危险方块"
                    : (dropY >= 2.5 ? String.format("落差 %.1f 格", dropY)
                    : (returnPath.isEmpty() ? "无法自行返回原位" : String.format("返回绕路需 %d 步", returnPath.size())));
                lastIdleAnchorPos = bot.position();
                BridgeServer.emitActionEvent(bot, "passive_move",
                    String.format("待机时发生高代价被动位移 %.1f 格（原因:%s，后果:%s），现位于 (%d,%d,%d)",
                        moved, cause, costReason, curBp.getX(), curBp.getY(), curBp.getZ()));
            } else {
                pendingPassiveOrigin = lastIdleAnchorPos;
                pendingPassiveAtMs = now;
                pendingPassiveDist = moved;
                pendingPassiveCause = cause;
                lastIdleAnchorPos = bot.position();
            }
        }
    }

    private void pickSectorWanderTarget() {
        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        long now = System.currentTimeMillis();
        HomeGravityField.GravitySample gravity = currentGravity();
        double scale = Math.max(0.6, companion.getMoodWanderlust());

        List<BlockPos> candidates = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        double totalWeight = 0.0;

        for (int i = 0; i < 12; i++) {
            double ang = (i * (Math.PI * 2.0 / 12.0)) + (bot.getRandom().nextDouble() - 0.5) * 0.45;
            double dist = (9.0 + bot.getRandom().nextDouble() * 14.0) * scale;
            int cx = (int) Math.round(origin.getX() + Math.cos(ang) * dist);
            int cz = (int) Math.round(origin.getZ() + Math.sin(ang) * dist);

            double surfY = Pathfinder.findBestSurfaceInColumn(level, cx, cz, origin.getY() - 5.0, origin.getY() + 6.0, origin.getY());
            if (Double.isNaN(surfY)) continue;
            BlockPos stand = new BlockPos(cx, (int) Math.floor(surfY + 0.01), cz);
            if (Pathfinder.isHazard(level, stand) || Pathfinder.isHazard(level, stand.below())
                || Pathfinder.isWater(level, stand) || !CompatBridge.canStayInClaim(bot, stand)) {
                continue;
            }

            // Reuse SubjectiveWorldView sector staleness directly as novelty curiosity!
            double novelty = 0.20 + 0.80 * worldView.sectorStaleness(cx, stand.getY(), cz, now);
            double anthroInterest = worldView.sampleAnthropicPotential(level, stand) * 0.65;
            double gravityFactor = HomeGravityField.sectorMultiplier(gravity, Math.cos(ang), Math.sin(ang));
            double score = ((0.40 + anthroInterest) * novelty + bot.getRandom().nextDouble() * 0.35) * gravityFactor;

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
        for (int i = 0; i < candidates.size(); i++) {
            acc += weights.get(i);
            if (roll <= acc) {
                wanderPos = candidates.get(i);
                break;
            }
        }
        wanderTimeout = 160;
        wanderCooldown = 100 + bot.getRandom().nextInt(100);
    }

    private void pickIdleWanderTarget() {
        ServerLevel level = bot.serverLevel();
        HomeGravityField.GravitySample gravity = currentGravity();

        double friendChance = 0.50 / (1.0 + 2.5 * gravity.pullStrength() * gravity.timeMultiplier());
        if (bot.getRandom().nextDouble() < friendChance) {
            List<LivingEntity> friends = level.getEntitiesOfClass(
                LivingEntity.class, bot.getBoundingBox().inflate(20.0, 4.0, 20.0),
                e -> e != bot && !(e instanceof Enemy) && !e.isInWater()
                    && TacticalBlackboard.canPerceiveEntityVisually(bot, e) > 0
            );
            for (LivingEntity f : friends) {
                if (bot.distanceTo(f) > 3.8) {
                    wanderFriendUuid = f.getUUID();
                    wanderPos = null;
                    wanderTimeout = 110;
                    return;
                }
            }
        }

        int stepRange = (int) Math.round((6 + bot.getRandom().nextInt(10)) * Math.max(0.7, companion.getMoodWanderlust()));
        for (int attempt = 0; attempt < 10; attempt++) {
            int dx = bot.getRandom().nextInt(stepRange * 2 + 1) - stepRange;
            int dz = bot.getRandom().nextInt(stepRange * 2 + 1) - stepRange;
            if (dx * dx + dz * dz < 16) continue;
            BlockPos cand = bot.blockPosition().offset(dx, 0, dz);
            for (int dy = 2; dy >= -2; dy--) {
                BlockPos test = cand.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test)
                    && !Pathfinder.isWater(level, test) && CompatBridge.canStayInClaim(bot, test)) {
                    wanderPos = test;
                    wanderFriendUuid = null;
                    wanderTimeout = 110;
                    return;
                }
            }
        }
        wanderCooldown = 80;
    }

    @Nullable
    private ItemEntity resolveCommittedPickupItem(double followDist, double followTolerance) {
        int emptySlots = WeaponArsenal.countEmptyMainSlots(bot.getInventory());
        boolean allowStackOnly = !combat.isTridentReturnLocked() && emptySlots == 0;
        if (combat.isTridentReturnLocked() && emptySlots < 2) {
            committedPickupUuid = null;
            return null;
        }
        if (followDist > followTolerance + 5.0 && followDist < Double.MAX_VALUE) {
            committedPickupUuid = null;
            return null;
        }
        long now = System.currentTimeMillis();
        if (committedPickupUuid != null && now < pickupCommitUntilMs) {
            Entity e = bot.serverLevel().getEntity(committedPickupUuid);
            if (e instanceof ItemEntity ie && ie.isAlive() && !ie.hasPickUpDelay() && !ie.getItem().isEmpty()
                && (!allowStackOnly || AutonomyEngine.canInventoryAccept(bot.getInventory(), ie.getItem()))
                && bot.distanceTo(ie) <= 6.5 && !isDangerousDropAhead(ie.position(), false)
                && companion.isPoliteToPickup(bot, ie)) {
                return ie;
            }
            committedPickupUuid = null;
        }
        List<ItemEntity> nearItems = bot.serverLevel().getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(5.5, 2.5, 5.5),
            e -> e.isAlive() && !e.hasPickUpDelay() && !e.getItem().isEmpty()
                && (!allowStackOnly || AutonomyEngine.canInventoryAccept(bot.getInventory(), e.getItem()))
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && SubjectiveWorldView.hasTrueVisualLine(bot, e.position().add(0, 0.25, 0))
                && companion.isPoliteToPickup(bot, e)
                && !isDangerousDropAhead(e.position(), false)
        );
        if (nearItems.isEmpty()) return null;
        nearItems.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        ItemEntity chosenItem = nearItems.get(0);
        committedPickupUuid = chosenItem.getUUID();
        pickupCommitUntilMs = now + 2_500L;
        return chosenItem;
    }

    private void tickPickupItem(@Nullable ItemEntity targetItem, ChannelArbiter arbiter) {
        if (targetItem == null || !targetItem.isAlive()) {
            committedPickupUuid = null;
            return;
        }
        hasIdleAnchor = false;
        if (bot.distanceTo(targetItem) <= 1.5) {
            targetItem.playerTouch(bot);
            if (!targetItem.isAlive()) committedPickupUuid = null;
            return;
        }
        movementExecutor.tickNavigate(bot, targetItem.blockPosition(), 1.2, false, false, false, 0.90, false, fallMitigation, arbiter);
    }

    private void tickForageFood(ChannelArbiter arbiter, @Nullable FoodProvisioner.FoodReserveProfile precomputed) {
        ServerLevel level = bot.serverLevel();
        FoodProvisioner.FoodReserveProfile profile = precomputed != null
            ? precomputed
            : FoodProvisioner.analyzeInventory(level, bot);
        boolean acted = foodProvisioner.tickProvision(
            bot, profile, movementExecutor, fallMitigation, gaze, arbiter, failedForagePositions, currentHomeTarget()
        );
        if (acted) {
            needReturnHomeAfterForage = true;
            return;
        }

        // Single-controller architecture: FoodProvisioner owns all food drop pickup, cooking, humane wild hunting
        // (!isBaby, !isSheared, !isLikelyFencedLivestock), berry foraging, and scout roaming.
        // If no food source was found while urgently hungry near a visible player, emit an objective event.
        long now = System.currentTimeMillis();
        boolean genuinelyIdle = (recentCombatTicks == 0 && bb.gotoPos == null && bb.followTargetName == null && blockTask == BlockTaskType.NONE);
        if (genuinelyIdle && profile.cookedNutritionTotal() == 0 && bot.getFoodData().getFoodLevel() <= 10
            && now - lastHungryNotifyMs > 60_000L) {
            boolean playerNearby = !level.getEntitiesOfClass(
                ServerPlayer.class, bot.getBoundingBox().inflate(20.0),
                p -> p.isAlive() && !(p instanceof AgentPlayer) && TacticalBlackboard.canPerceiveEntityVisually(bot, p) > 0
            ).isEmpty();
            if (playerNearby) {
                lastHungryNotifyMs = now;
                BridgeServer.emitActionEvent(bot, "hungry_no_food",
                    String.format("饱食度仅剩 %d、HP %.1f，背包无食物且附近未发现可用食材",
                        bot.getFoodData().getFoodLevel(), bot.getHealth()));
            }
        }
    }

    private boolean tickIdleBucketRefill(ChannelArbiter arbiter) {
        var inv = bot.getInventory();
        int emptyBucketSlot = InventoryManager.findEmptyBucketInHotbar(inv);
        if (emptyBucketSlot < 0) {
            bucketRefillWaterPos = null;
            return false;
        }
        ServerLevel level = bot.serverLevel();
        if (bucketRefillWaterPos == null) {
            if (bucketRefillCooldown > 0) return false;
            bucketRefillWaterPos = findNearestWaterSource(level, bot.blockPosition(), 12);
            if (bucketRefillWaterPos == null) {
                bucketRefillCooldown = 100;
                return false;
            }
            bucketRefillTimeout = 120;
        }
        if (--bucketRefillTimeout <= 0 || !isSourceWater(level, bucketRefillWaterPos)
            || !CompatBridge.canUseBucketInClaim(bot, bucketRefillWaterPos)) {
            bucketRefillWaterPos = null;
            bucketRefillCooldown = 100;
            return false;
        }

        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(bucketRefillWaterPos)) <= 3.8) {
            BlockPos wp = bucketRefillWaterPos;
            int slot = emptyBucketSlot;
            arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 1, "refill_look",
                () -> gaze.trackPoint(bot, Vec3.atCenterOf(wp), 0.9f, false));
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 48, 1, "refill_bucket", true, () -> {
                inv.selected = slot;
                bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                bot.swing(InteractionHand.MAIN_HAND, true);
            });
            bucketRefillWaterPos = null;
            bucketRefillCooldown = 60;
            return true;
        }

        hasIdleAnchor = false;
        movementExecutor.tickNavigate(bot, bucketRefillWaterPos, 2.5, false, false, false, 0.85, false, fallMitigation, arbiter);
        return true;
    }

    /**
     * Vanilla Boat Steering: drives AbstractBoat purely through vanilla paddle inputs (setInput),
     * zero direct setYRot() / setDeltaMovement() physics overrides!
     */
    private void tickBoatDrive(AbstractBoat boat, BlockPos dest) {
        double dx = (dest.getX() + 0.5) - boat.getX();
        double dz = (dest.getZ() + 0.5) - boat.getZ();
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist <= 2.5) {
            boat.setInput(false, false, false, false);
            bot.stopRiding();
            scheduleBoatReclaimIfOwned(boat);
            return;
        }
        float targetYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float yawDiff = Mth.wrapDegrees(targetYaw - boat.getYRot());
        boolean turnLeft = yawDiff < -8.0f;
        boolean turnRight = yawDiff > 8.0f;
        boolean forward = Math.abs(yawDiff) < 68.0f;
        boat.setInput(turnLeft, turnRight, forward, false);

        double yawRad = Math.toRadians(boat.getYRot());
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        BlockPos ahead = BlockPos.containing(boat.getX() + fwdX * 1.5, boat.getY(), boat.getZ() + fwdZ * 1.5);
        if (!Pathfinder.isWater(bot.serverLevel(), ahead) && !bot.serverLevel().getBlockState(ahead.below()).isAir()
            && !Pathfinder.isWater(bot.serverLevel(), ahead.below())) {
            boat.setInput(false, false, false, false);
            bot.stopRiding();
            scheduleBoatReclaimIfOwned(boat);
        }
    }

    private void scheduleBoatReclaimIfOwned(AbstractBoat boat) {
        if (lastOwnedBoatUuid != null && lastOwnedBoatUuid.equals(boat.getUUID())) {
            reclaimBoatUntilMs = System.currentTimeMillis() + 5000L;
        }
    }

    /**
     * Reclaims our own deployed boat after shoreline dismount via vanilla melee break + item pickup,
     * skipping immediately if inventory is full or the bot is under melee threat / lava danger.
     */
    private void tickBoatReclaim() {
        if (lastOwnedBoatUuid == null || reclaimBoatUntilMs <= 0L) return;
        long now = System.currentTimeMillis();
        if (now > reclaimBoatUntilMs || bot.isPassenger() || isInTightMeleeCrisis()
            || bot.isInLava() || bot.getInventory().getFreeSlot() < 0) {
            reclaimBoatUntilMs = 0L;
            return;
        }
        ServerLevel level = bot.serverLevel();
        Entity ent = level.getEntity(lastOwnedBoatUuid);
        if (!(ent instanceof AbstractBoat boat) || !boat.isAlive() || !boat.getPassengers().isEmpty()) {
            lastOwnedBoatUuid = null;
            reclaimBoatUntilMs = 0L;
            return;
        }
        if (bot.distanceToSqr(boat) > 30.25) { // > 5.5 blocks away
            reclaimBoatUntilMs = 0L;
            return;
        }
        Vec3 boatCenter = boat.position().add(0.0, 0.35, 0.0);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 54, 1, "reclaim_boat_look",
            () -> gaze.trackPoint(bot, boatCenter, 1.1f, false));
        if (bot.distanceToSqr(boat) > 12.25) { // Step closer if 3.5..5.5 blocks
            arbiter.submit(ChannelArbiter.Channel.MOVE, 54, 0, "reclaim_boat_move",
                () -> MovementExecutor.projectWorldMoveToInputs(bot, boat.position().subtract(bot.position()), false, false));
        } else {
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 54, 1, "reclaim_boat", false, () -> {
                if (!GazeController.isLookAligned(bot, boatCenter, 34.0f)) return;
                bot.attack(boat);
                bot.swing(InteractionHand.MAIN_HAND, true);
            });
        }
    }

    // =========================================================================================
    // Pure-Input Navigation & Friction-Aware Edge Guard Helpers
    // =========================================================================================
    void navigateToward(BlockPos dest, boolean reportStuck) {
        boolean allowMut = bb.allowHelperBlocks && companion.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
        navigateToward(dest, 1.5, reportStuck, allowMut);
    }

    void navigateToward(BlockPos dest, double arriveDist, boolean reportStuck) {
        boolean allowMut = bb.allowHelperBlocks && companion.terrainPolicy != CompanionDirector.TerrainPolicy.NO_MUTATION;
        navigateToward(dest, arriveDist, reportStuck, allowMut);
    }

    void navigateToward(BlockPos dest, boolean reportStuck, boolean allowHelperBlocksNow) {
        navigateToward(dest, 1.5, reportStuck, allowHelperBlocksNow);
    }

    void navigateToward(BlockPos dest, double arriveDist, boolean reportStuck, boolean allowHelperBlocksNow) {
        navigateToward(NavigationGoal.fromLegacy(dest, arriveDist), reportStuck, allowHelperBlocksNow);
    }

    void navigateToward(NavigationGoal navGoal, boolean reportStuck, boolean allowHelperBlocksNow) {
        if (bot.isPassenger()) return;
        tryDeployBoatInWater(navGoal.anchorPos());
        if (bot.isPassenger()) return;

        movementExecutor.tickNavigate(bot, navGoal, true, allowHelperBlocksNow, false, 0.85, true, fallMitigation, arbiter);
    }

    /** Friction-aware cliff & hazard probe (scales probe distance automatically on Ice / Blue Ice!). */
    boolean isDangerousDropAhead(Vec3 target, boolean sprinting) {
        if (bot.isInWater() || bot.isPassenger() || bot.onClimbable()
            || Pathfinder.isClimbable(bot.serverLevel(), bot.blockPosition())
            || bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) {
            return false;
        }
        double dx = target.x - bot.getX();
        double dz = target.z - bot.getZ();
        double horiz = Math.hypot(dx, dz);
        if (horiz < 0.15) return false;

        ServerLevel level = bot.serverLevel();
        double probeDist = MovementPhysics.safeBrakingProbeDistance(level, bot.blockPosition().below(), sprinting);
        double probeX = bot.getX() + (dx / horiz) * probeDist;
        double probeZ = bot.getZ() + (dz / horiz) * probeDist;
        int px = (int) Math.floor(probeX);
        int pz = (int) Math.floor(probeZ);
        BlockPos probe = new BlockPos(px, (int) Math.floor(bot.getY()), pz);

        if (Pathfinder.isHazard(level, probe) || Pathfinder.isHazard(level, probe.below())) return true;
        for (int dy = 0; dy <= 3; dy++) {
            if (Pathfinder.isWater(level, probe.below(dy))) return false;
        }
        double maxJump = MovementPhysics.maxPlannableJumpHeight(MovementPhysics.getJumpBoostLevel(bot));
        double surf = Pathfinder.findBestSurfaceInColumn(level, px, pz, bot.getY() - 3.05, bot.getY() + maxJump, bot.getY());
        return Double.isNaN(surf);
    }

    /**
     * Pure-Input World-Vector Steering (uses unified MovementExecutor.projectWorldMoveToInputs + vanilla Shift/counter-input braking!).
     */
    void moveAlongWorldVector(Vec3 worldDir, boolean sprint, boolean sneak) {
        if (worldDir.horizontalDistanceSqr() < 0.001) return;
        Vec3 norm = new Vec3(worldDir.x, 0.0, worldDir.z).normalize();
        Vec3 probeTarget = bot.position().add(norm.scale(1.2));

        if (bot.onGround() && isDangerousDropAhead(probeTarget, sprint)) {
            Vec3 left = new Vec3(-norm.z, 0.0, norm.x);
            if (!isDangerousDropAhead(bot.position().add(left.scale(1.2)), false)) {
                norm = left;
                sprint = false;
            } else {
                Vec3 right = new Vec3(norm.z, 0.0, -norm.x);
                if (!isDangerousDropAhead(bot.position().add(right.scale(1.2)), false)) {
                    norm = right;
                    sprint = false;
                } else {
                    // Pure vanilla sneak + counter-brake input (ZERO setDeltaMovement * 0.15 momentum cheat!)
                    MovementExecutor.projectWorldMoveToInputs(bot, norm.scale(-1.0), false, true);
                    return;
                }
            }
        }

        boolean allowSprint = sprint && combat.getSprintResetTicks() == 0 && !sneak;
        MovementExecutor.projectWorldMoveToInputs(bot, norm, allowSprint, sneak);

        if (bot.horizontalCollision) {
            tryOpenDoorOrGateAlong(norm.x, norm.z);
            if (bot.onGround() && canJumpStepAhead(norm.x, norm.z)) {
                bot.setJumping(true);
            } else if (bot.isInWater()) {
                bot.setJumping(true);
            }
        }
    }

    void moveDirectlyToward(Vec3 target) {
        movementExecutor.clear();
        Vec3 delta = target.subtract(bot.position());
        if (!arbiter.isChannelBlocked(ChannelArbiter.Channel.LOOK, 40, "move_direct_look")) {
            gaze.trackPoint(bot, target.add(0, bot.getEyeHeight() * 0.8, 0), 0.80f, false);
        }
        moveAlongWorldVector(delta, true, false);
    }

    private boolean canJumpStepAhead(double dirX, double dirZ) {
        ServerLevel level = bot.serverLevel();
        int tx = (int) Math.floor(bot.getX() + dirX * 0.7);
        int tz = (int) Math.floor(bot.getZ() + dirZ * 0.7);
        int jb = MovementPhysics.getJumpBoostLevel(bot);
        float jf = level.getBlockState(bot.blockPosition().below()).getBlock().getJumpFactor();
        double maxJump = MovementPhysics.maxPlannableJumpHeight(jb, jf);
        double apex = MovementPhysics.jumpApexHeight(jb, jf);
        double surf = Pathfinder.findBestSurfaceInColumn(level, tx, tz, bot.getY() + 0.15, bot.getY() + maxJump, bot.getY() + 0.8);
        if (Double.isNaN(surf)) return false;
        double h = MovementPhysics.entityHeight();
        double w = MovementPhysics.entityWidth();
        double peak = Math.max(surf, bot.getY() + apex);
        return Pathfinder.hasSweptClearance(level, worldView, bot.getX(), bot.getY() + 0.02, peak + h, bot.getZ(), w, bot)
            && Pathfinder.hasSweptClearance(level, worldView, tx + 0.5, surf + 0.02, peak + h, tz + 0.5, w, bot);
    }

    private void tryOpenDoorOrGateAlong(double dirX, double dirZ) {
        BlockPos cur = bot.blockPosition();
        BlockPos ahead = BlockPos.containing(bot.getX() + dirX * 0.95, bot.getY(), bot.getZ() + dirZ * 0.95);
        tryOpenDoorOrGate(cur);
        if (!ahead.equals(cur)) tryOpenDoorOrGate(ahead);
    }

    @Nullable private BlockPos pendingMoveDoorPos = null;

    private void tryOpenDoorOrGate(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canUseDoorInClaim(bot, pos)) return;
        BlockState state = level.getBlockState(pos);
        boolean openable = (state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand() && !state.getValue(DoorBlock.OPEN))
            || (state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN))
            || (Pathfinder.isHandOpenableTrapdoor(state) && state.getValue(TrapDoorBlock.OPEN));
        if (!openable) return;
        // Defer MAINHAND submission to next tick Phase 1 (since moveAlongWorldVector runs inside MOVE commit after MAINHAND!)
        pendingMoveDoorPos = pos.immutable();
    }

    void tryDeployBoatInWater(BlockPos dest) {
        if (!bb.autoBoatCrossing || bot.isPassenger() || !bot.isInWater()) return;
        if (bot.blockPosition().distSqr(dest) < 49.0) return;
        int boatSlot = InventoryManager.findBoatInHotbar(bot.getInventory());
        if (boatSlot < 0) return;

        Vec3 dir = Vec3.atBottomCenterOf(dest).subtract(bot.position()).normalize();
        BlockPos ahead = BlockPos.containing(bot.getX() + dir.x * 3.0, bot.getY(), bot.getZ() + dir.z * 3.0);
        if (!Pathfinder.isWater(bot.serverLevel(), ahead)) return;

        Vec3 aim = Vec3.atCenterOf(ahead);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 1, "deploy_boat_look",
            () -> gaze.trackPoint(bot, aim, 1.15f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 52, 1, "deploy_boat", true, () -> {
            if (!GazeController.isLookAligned(bot, aim, 32.0f)) return;
            deployAndBoardBoat(boatSlot);
        });
    }

    private void deployAndBoardBoat(int boatSlot) {
        bot.getInventory().selected = boatSlot;
        bot.gameMode.useItem(bot, bot.serverLevel(), bot.getMainHandItem(), InteractionHand.MAIN_HAND);
        List<AbstractBoat> boats = bot.serverLevel().getEntitiesOfClass(
            AbstractBoat.class, bot.getBoundingBox().inflate(3.0), b -> b.isAlive() && b.getPassengers().isEmpty()
        );
        if (!boats.isEmpty()) {
            AbstractBoat boat = boats.get(0);
            lastOwnedBoatUuid = boat.getUUID();
            reclaimBoatUntilMs = 0L;
            bot.interactOn(boat, InteractionHand.MAIN_HAND);
        }
    }

    private boolean checkPlayerEvasionOrHighSpeed(Entity player) {
        double dist = bot.distanceTo(player);
        double playerSpeed = lastTrackedPlayerPos.equals(Vec3.ZERO) ? 0.0 : player.position().distanceTo(lastTrackedPlayerPos);
        lastTrackedPlayerPos = player.position();

        boolean highSpeed = playerSpeed > 0.60;
        boolean receding = lastTrackedPlayerDist >= 0 && dist > lastTrackedPlayerDist + 0.08 && dist > 28.0;
        lastTrackedPlayerDist = dist;

        if (highSpeed || receding) playerRecedingTicks += (highSpeed ? 2 : 1);
        else playerRecedingTicks = Math.max(0, playerRecedingTicks - 2);

        // Generous companion tether: only give up if player rockets > 72 blocks away at sustained high speed!
        if (playerRecedingTicks >= 160 && dist > 72.0) {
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
                    String.format("%s 持续高速远离（已超出 %.0f 格视野），已停止追逐", pname, dist));
            }
            return true;
        }
        return false;
    }

    public boolean isInActivePvp() {
        long now = System.currentTimeMillis();
        if (bb.explicitAttackUuid != null) {
            Entity explicit = bot.serverLevel().getEntity(bb.explicitAttackUuid);
            if (explicit instanceof ServerPlayer sp && sp.isAlive() && sp.level() == bot.level()) return true;
        }
        for (TacticalBlackboard.EntityBelief b : tacticalBlackboard.getAllBeliefs()) {
            if (!b.isPlayer || !b.isHostile() || now - b.lastDamagedMeMs > 15_000L) continue;
            Entity live = bot.serverLevel().getEntity(b.uuid);
            if (live instanceof ServerPlayer sp && sp.isAlive()) return true;
        }
        return false;
    }

    /**
     * Pure continuous Combat Utility U_combat in [0, 1]:
     * Zero-floor Hill modulation W(r) = r^1.35 / (r^1.35 + 0.18*(1-r)) ensures unreachable water-pit NPCs
     * drop smoothly below IDLE (0.08) instead of staring from cliffs or blocking workstation reclaim,
     * while approaching/aiming/close threats and Players (R_eff=1) dominate cleanly.
     */
    static double computeCombatUtility(
        boolean isExplicit, boolean isThreat, double dist, double rEff, double survivalBarrier, double wCombat
    ) {
        double prox = UtilityCurves.linear(16.0 - dist, 0.0, 14.0) * 0.12;
        double r = UtilityCurves.clamp01(rEff);
        double raw;
        if (isExplicit) {
            raw = 0.84 + prox + survivalBarrier * 0.14;
        } else {
            double base = isThreat ? 0.74 : 0.58;
            double rPow = Math.pow(r, 1.35);
            double threatWeight = r <= 1e-6 ? 0.0 : (rPow / (rPow + 0.18 * (1.0 - r)));
            raw = (base + prox) * threatWeight + survivalBarrier * 0.18 * r;
        }
        return UtilityCurves.clamp01(raw * Math.min(1.2, Math.max(0.0, wCombat)));
    }

    /**
     * Continuous Asset-Value RAII Cleanup Utility:
     * Prioritizes draining & recovering self-placed field furnaces (potentially holding smelted iron)
     * above launching unrelated exploration/escape projects, while keeping crafting tables and terrain pillars balanced.
     */
    static double computeCleanupUtility(boolean isWorkstation, boolean isFurnace, boolean isLitFurnace, double dist) {
        if (isFurnace) {
            double base = isLitFurnace ? 0.70 : 0.64;
            return UtilityCurves.clamp01(base - 0.12 * UtilityCurves.linear(dist, 8.0, 48.0));
        }
        if (isWorkstation) {
            return UtilityCurves.clamp01(0.48 + 0.06 * UtilityCurves.linear(14.0 - dist, 0.0, 14.0));
        }
        return UtilityCurves.clamp01(0.26 + 0.08 * UtilityCurves.linear(10.0 - dist, 0.0, 10.0));
    }

    static double applyHysteresisForTest(ActiveBehavior current, ActiveBehavior candidate, double rawUtility) {
        if (candidate != ActiveBehavior.IDLE && candidate == current) {
            return UtilityCurves.clamp01(rawUtility + BEHAVIOR_HYSTERESIS_BONUS);
        }
        return rawUtility;
    }

    private double applyBehaviorHysteresis(ActiveBehavior candidate, double rawUtility) {
        return applyHysteresisForTest(activeBehavior, candidate, rawUtility);
    }

    private static boolean isEmergencyBehavior(ActiveBehavior b) {
        return b == ActiveBehavior.FLEE
            || b == ActiveBehavior.COMBAT
            || b == ActiveBehavior.SEEK_LOS
            || b == ActiveBehavior.PILLAR_UP;
    }

    private static boolean isLateralBehavior(ActiveBehavior b) {
        return b == ActiveBehavior.AUTONOMY
            || b == ActiveBehavior.FOLLOW
            || b == ActiveBehavior.PICKUP_ITEM
            || b == ActiveBehavior.FORAGE_FOOD
            || b == ActiveBehavior.CLEANUP_FOOTPRINT;
    }

    private boolean canContinueLateralBehavior(
        ActiveBehavior prev,
        @Nullable FoodProvisioner.FoodReserveProfile foodReserve,
        @Nullable Entity followRef,
        @Nullable ItemEntity pickupRef,
        @Nullable EphemeralBlockTracker.FootprintEntry cleanupRef
    ) {
        return switch (prev) {
            case AUTONOMY -> autonomyEngine.hasActiveProject() || homesteadManager.isRelocating();
            case FOLLOW -> followRef != null && followEngaged;
            case PICKUP_ITEM -> pickupRef != null && pickupRef.isAlive();
            case FORAGE_FOOD -> foodReserve != null && foodProvisioner.evaluateUtility(bot.serverLevel(), bot, foodReserve) > 0.0;
            case CLEANUP_FOOTPRINT -> cleanupRef != null;
            default -> false;
        };
    }

    /** Emits debounced factual social-perception cues (sustained staring / trailing) to System 2 Brain. */
    private void maybeEmitSocialPerceptionCues(long now) {
        // Do not emit suspicious staring/trailing alarms while actively executing a player's block task
        if (blockTask != BlockTaskType.NONE) return;
        for (TacticalBlackboard.EntityBelief b : tacticalBlackboard.getAllBeliefs()) {
            if (!b.isPlayer || !b.visibleNow) continue;
            // Looking at a companion you are actively following is normal cooperation, not suspicious staring!
            if (b.uuid.equals(bb.followTargetUuid)) continue;
            if (!blockTaskRequester.isBlank() && b.name.equalsIgnoreCase(blockTaskRequester)) continue;
            if (now - b.social.lastSocialCueEmitMs < 45_000L) continue;
            if (b.social.continuousStareSec >= 4.2 && b.social.gazeAtMeEma >= 0.55) {
                b.social.lastSocialCueEmitMs = now;
                BridgeServer.emitActionEvent(bot, "social_cue",
                    String.format("玩家 %s 持续凝视着你（约 %.1f 秒，距离 %.1f 格）",
                        b.name, b.social.continuousStareSec, bot.position().distanceTo(b.lastKnownPos)));
            } else if (b.social.isTrailing() && b.social.trailingDurationSec >= 6.5) {
                b.social.lastSocialCueEmitMs = now;
                BridgeServer.emitActionEvent(bot, "social_cue",
                    String.format("玩家 %s 持续尾随在你身后移动（约 %.1f 秒）",
                        b.name, b.social.trailingDurationSec));
            }
        }
    }

    /**
     * Pure signed-velocity stalemate integrator step:
     * Uses an EMA of signed closing velocity {@code (prevDist - dist) / dt}. Back-and-forth kiting
     * oscillations cancel out to {@code |v_ema| ~ 0} so stalemate continues accumulating instead of resetting,
     * while sustained unidirectional pursuit/escape or actual combat hits smoothly drain it.
     *
     * @return {@code double[]{newSignedVelEma, newAccumSec}}
     */
    static double[] stepStalemateIntegrator(
        double prevDist, double dist, double dtSec, double prevSignedVelEma, double prevAccumSec, boolean recentHit
    ) {
        double dt = Math.max(0.02, Math.min(0.50, dtSec));
        double signedClosingVel = (prevDist - dist) / dt;
        // 3.0s low-pass time constant averages out multi-second +-4m kiting oscillations to |v_ema| ~ 0
        double alpha = 1.0 - Math.exp(-dt / 3.0);
        double vEma = (1.0 - alpha) * prevSignedVelEma + alpha * signedClosingVel;

        double accum = prevAccumSec;
        if (recentHit) {
            accum = Math.max(0.0, accum - dt * 3.0);
        } else {
            double stallRate = UtilityCurves.logistic(1.35 - Math.abs(vEma), 0.0, 4.5);
            double rate = (stallRate - 0.35) / 0.65;
            if (rate < 0.0) rate *= 2.2;
            accum = Math.max(0.0, accum + dt * rate);
        }
        return new double[]{ vEma, accum };
    }

    private void maybeEmitTacticalShift(@Nullable LivingEntity target) {
        if (!(target instanceof ServerPlayer) || !target.isAlive()) {
            lastTacticalTargetUuid = null;
            lastOpponentHpBand = null;
            selfHpLow = false;
            stalemateLastSampleMs = 0L;
            stalemateSignedClosingVelEma = 0.0;
            stalemateAccumSec = 0.0;
            lastEncirclementHigh = false;
            return;
        }
        long now = System.currentTimeMillis();
        UUID uuid = target.getUUID();
        double dist = bot.distanceTo(target);
        if (lastTacticalTargetUuid == null || !lastTacticalTargetUuid.equals(uuid)) {
            lastTacticalTargetUuid = uuid;
            lastOpponentHpBand = null;
            selfHpLow = bot.getHealth() <= 10.0f;
            stalemateLastSampleMs = now;
            stalematePrevDist = dist;
            stalemateSignedClosingVelEma = 0.0;
            stalemateAccumSec = 0.0;
            lastEncirclementHigh = tacticalCombat.getEncirclementIndex() >= 0.68;
        } else {
            double dtSec = Math.max(0.02, (now - stalemateLastSampleMs) / 1000.0);
            boolean recentHit = (now - tacticalBlackboard.getLastCombatHitMs()) < 2_500L;
            double[] next = stepStalemateIntegrator(
                stalematePrevDist, dist, dtSec, stalemateSignedClosingVelEma, stalemateAccumSec, recentHit
            );
            stalemateSignedClosingVelEma = next[0];
            stalemateAccumSec = next[1];
            stalematePrevDist = dist;
            stalemateLastSampleMs = now;
        }

        TacticalBlackboard.EntityBelief belief = tacticalBlackboard.getBelief(uuid);
        String band = belief != null ? belief.estimatedHpBand() : null;
        boolean hpDrop = false;
        if (band != null) {
            if (lastOpponentHpBand == null) lastOpponentHpBand = band;
            else if (!band.equals(lastOpponentHpBand)) {
                if (bandRank(band) < bandRank(lastOpponentHpBand)) hpDrop = true;
                lastOpponentHpBand = band;
            }
        }
        boolean nowHpLow = bot.getHealth() <= 10.0f;
        if (!selfHpLow && nowHpLow) hpDrop = true;
        selfHpLow = nowHpLow;

        boolean habitShift = belief != null && belief.habits.samples >= 10
            && (belief.habits.shieldRate >= 0.55 || belief.habits.rangedRate >= 0.55)
            && habitShiftNotified.add(uuid);

        double enc = tacticalCombat.getEncirclementIndex();
        boolean encSpike = enc >= 0.68 && !lastEncirclementHigh;
        lastEncirclementHigh = enc >= 0.68;

        boolean stalemate = stalemateAccumSec >= 6.0 && now - tacticalBlackboard.getLastCombatHitMs() >= 6_000L;

        String reason = encSpike ? "ENCIRCLEMENT_SPIKE"
            : (hpDrop ? "HP_BAND_DROP" : (habitShift ? "OPPONENT_HABIT_SHIFT" : (stalemate ? "STALEMATE" : null)));
        if (reason == null || (lastTacticalShiftMs > 0L && now - lastTacticalShiftMs < 5_000L)) return;

        lastTacticalShiftMs = now;
        stalemateAccumSec = 0.0;
        BridgeServer.emitTacticalShiftEvent(bot, reason, target.getName().getString());
    }

    private static int bandRank(@Nullable String band) {
        return "critical".equals(band) ? 0 : ("hurt".equals(band) ? 1 : 2);
    }

    void checkPvpLowSupply(LivingEntity opponent) {
        long now = System.currentTimeMillis();
        if (now - lastPvpSupplyNotifyMs < 40_000L || bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) return;

        int arrows = WeaponArsenal.countArrows(bot.getInventory());
        boolean hasRangedNoInfinity = false;
        for (WeaponArsenal.WeaponEntry e : arsenal.getEntries()) {
            if (e.slot() < 9 && ((e.kind() == WeaponArsenal.WeaponKind.BOW && e.infinity() == 0)
                || (e.kind() == WeaponArsenal.WeaponKind.CROSSBOW && !e.charged()))) {
                hasRangedNoInfinity = true;
                break;
            }
        }

        String msg = null;
        if (hasRangedNoInfinity && arrows == 0) {
            msg = "PVP中没箭了，只能切近战拼刀";
        } else if (bot.getHealth() < 12.0f && !hasAnyFoodInInventory()) {
            msg = String.format("PVP中血量降到 %.1f，背包里没食物回血了", bot.getHealth());
        } else if (tacticalBlackboard.perceptionQueue.isPerceivedAimingRanged(opponent.getUUID(), now)
            && !(bot.getOffhandItem().getItem() instanceof net.minecraft.world.item.ShieldItem)) {
            msg = "对手在拉弓瞄我，但我副手没有盾牌挡箭";
        }
        if (msg != null) {
            lastPvpSupplyNotifyMs = now;
            BridgeServer.emitActionEvent(bot, "pvp_low_supply", msg);
        }
    }

    private double computeDynamicFollowDistance() {
        ServerLevel level = bot.serverLevel();
        BlockPos cur = bot.blockPosition();
        int safeNeighbors = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos adj = cur.offset(dx, 0, dz);
                if ((Pathfinder.isStandable(level, adj, false) || Pathfinder.isStandable(level, adj.below(), false)
                    || Pathfinder.isStandable(level, adj.above(), false))
                    && !Pathfinder.isHazard(level, adj) && !Pathfinder.isHazard(level, adj.below())) {
                    safeNeighbors++;
                }
            }
        }
        if (safeNeighbors <= 1) return Math.max(bb.followDistance, 7.5);
        if (safeNeighbors <= 3) return Math.max(bb.followDistance, 5.2);
        return bb.followDistance;
    }

    private void checkFollowDimensionSwitch() {
        if (bb.followTargetName == null || bb.followTargetName.isBlank()) return;
        ServerPlayer target = bot.getServer().getPlayerList().getPlayerByName(bb.followTargetName);
        if (target == null) return;
        String targetDim = target.serverLevel().dimension().location().toString();
        String myDim = currentDimKey();
        if (targetDim.equals(myDim)) {
            lastFollowDimension = targetDim;
            portalHintSentForCurrentDim = false;
            return;
        }
        if (!portalHintSentForCurrentDim || !targetDim.equals(lastFollowDimension)) {
            lastFollowDimension = targetDim;
            portalHintSentForCurrentDim = true;
            BlockPos portal = BlockScanner.findNearestPortal(bot.serverLevel(), bot, bot.blockPosition(), 32);
            BridgeServer.emitDimensionSwitchHint(bot, target.getGameProfile().getName(), myDim, targetDim, portal);
        }
    }

    private boolean tryPlaceBlockAt(BlockPos target, @Nullable String preferredItemId) {
        ServerLevel level = bot.serverLevel();
        if (!level.getBlockState(target).canBeReplaced() || !CompatBridge.canPlaceInClaim(bot, target)) return false;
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

        bot.swing(InteractionHand.MAIN_HAND, true);
        Vec3 hitPos = Vec3.atCenterOf(supportPos).add(
            supportDir.getStepX() * 0.5, supportDir.getStepY() * 0.5, supportDir.getStepZ() * 0.5
        );
        BlockHitResult hit = new BlockHitResult(hitPos, supportDir, supportPos, false);
        return bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit).consumesAction();
    }

    /** Strictly selects real items present in hotbar (NEVER conjures infinite cobblestone out of thin air!). */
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
            }
        }
        for (int i = 0; i < 9; i++) {
            ItemStack stack = bot.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof BlockItem) {
                bot.getInventory().selected = i;
                return true;
            }
        }
        return false;
    }

    private void selectBestHotbarMelee() {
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

    double distanceToHitbox(Entity target) {
        Vec3 eye = bot.getEyePosition();
        var box = target.getBoundingBox();
        return eye.distanceTo(new Vec3(
            Mth.clamp(eye.x, box.minX, box.maxX),
            Mth.clamp(eye.y, box.minY, box.maxY),
            Mth.clamp(eye.z, box.minZ, box.maxZ)
        ));
    }

    boolean isReachableTarget(LivingEntity target, boolean hasRanged) {
        if (!bb.ignoreUnreachableFlying || hasRanged) return true;
        return !((target.getY() - bot.getY()) > 3.5 && !target.onGround());
    }

    boolean hasRangedWeapon() {
        return arsenal.hasAnyRanged(bot.getInventory(), bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE);
    }

    public int countSolidBlocksInHotbar() {
        int total = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof BlockItem) total += st.getCount();
        }
        return total;
    }

    public int findGoldenAppleSlot() {
        int bestSlot = -1;
        int bestRank = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (st.is(Items.ENCHANTED_GOLDEN_APPLE) && bestRank < 2) {
                bestRank = 2;
                bestSlot = i;
            } else if (st.is(Items.GOLDEN_APPLE) && bestRank < 1) {
                bestRank = 1;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    /** Finds best routine safe food in hotbar (excludes Golden Apples, raw cookables, and poisonous/rotten junk!). */
    public int findRoutineSafeFoodSlot() {
        int bestSlot = -1;
        double bestQuality = -1.0;
        ServerLevel level = bot.serverLevel();
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (st.isEmpty() || st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE)) continue;
            if (!HomesteadManager.isSafeQualityFood(level, st)) continue;
            var props = st.get(DataComponents.FOOD);
            if (props != null && bot.canEat(props.canAlwaysEat())) {
                double q = props.nutrition() * 2.0 + props.saturation() * 3.0;
                if (q > bestQuality) {
                    bestQuality = q;
                    bestSlot = i;
                }
            }
        }
        // Starvation emergency fallback (foodLevel <= 6): allow raw cookable meat/fish (NEVER poisonous/rotten junk!)
        if (bestSlot < 0 && bot.getFoodData().getFoodLevel() <= 6) {
            for (int i = 0; i < 9; i++) {
                ItemStack st = bot.getInventory().getItem(i);
                if (!HomesteadManager.isCookableRawFood(level, st)) continue;
                var props = st.get(DataComponents.FOOD);
                if (props != null && bot.canEat(props.canAlwaysEat())) {
                    return i;
                }
            }
        }
        return bestSlot;
    }

    public int findEdibleSlot() {
        int routine = findRoutineSafeFoodSlot();
        return routine >= 0 ? routine : findGoldenAppleSlot();
    }

    private boolean hasAnyFoodInInventory() {
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            if (!inv.getItem(i).isEmpty() && inv.getItem(i).has(DataComponents.FOOD)) return true;
        }
        for (ItemStack st : inv.offhand) {
            if (!st.isEmpty() && st.has(DataComponents.FOOD)) return true;
        }
        return false;
    }

    @Nullable
    private Entity resolveFollowTarget() {
        if (bb.followTargetUuid != null) {
            Entity e = bot.serverLevel().getEntity(bb.followTargetUuid);
            if (e != null && e.isAlive() && bot.distanceTo(e) <= TacticalBlackboard.COMPANION_TETHER_RANGE) return e;
        }
        if (bb.followTargetName != null && !bb.followTargetName.isBlank()) {
            ServerPlayer p = bot.getServer().getPlayerList().getPlayerByName(bb.followTargetName);
            if (p != null && p.isAlive() && tacticalBlackboard.isPlayerPerceivedOrTethered(bot, p, bb.followTargetUuid)) {
                bb.followTargetUuid = p.getUUID();
                return p;
            }
        }
        return null;
    }

    @Nullable
    BlockPos findNearestSafeShore(ServerLevel level, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = 2; dy >= -1; dy--) {
                    BlockPos cand = origin.offset(dx, dy, dz);
                    if (Pathfinder.isStandable(level, cand, false) && !Pathfinder.isHazard(level, cand)
                        && !Pathfinder.isHazard(level, cand.below()) && !Pathfinder.isWater(level, cand)) {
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

    private BlockPos projectToGround(ServerLevel level, BlockPos pos) {
        BlockPos cur = pos;
        int minY = level.getMinY() + 1;
        while (cur.getY() > minY && Pathfinder.isPassable(level, cur) && !Pathfinder.isStandable(level, cur, false)) {
            cur = cur.below();
        }
        return cur;
    }

    @Nullable
    private BlockPos pickBlindSearchPoint(ServerLevel level, BlockPos center, double radius) {
        int r = (int) radius;
        for (int attempt = 0; attempt < 10; attempt++) {
            int dx = bot.getRandom().nextInt(r * 2 + 1) - r;
            int dz = bot.getRandom().nextInt(r * 2 + 1) - r;
            if (dx * dx + dz * dz < 25) continue;
            BlockPos cand = center.offset(dx, 0, dz);
            if (cand.distSqr(bot.blockPosition()) < 25.0) continue;
            for (int dy = 4; dy >= -4; dy--) {
                BlockPos test = cand.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test)) return test;
            }
        }
        return center;
    }

    private static boolean isSourceWater(ServerLevel level, BlockPos pos) {
        var fluid = level.getFluidState(pos);
        return fluid.isSource() && fluid.is(FluidTags.WATER);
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

    @Nullable
    private static BlockPos findSafeStandableAdjacent(ServerLevel level, BlockPos target) {
        int[][] dirs = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {1, 1}, {-1, 1}, {1, -1}, {-1, -1}};
        for (int[] d : dirs) {
            for (int dy = 1; dy >= -1; dy--) {
                BlockPos p = target.offset(d[0], dy, d[1]);
                if (Pathfinder.isStandable(level, p, false) && !Pathfinder.isHazard(level, p) && !Pathfinder.isWater(level, p)) {
                    return p;
                }
            }
        }
        return null;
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
        if (combat.isTridentReturnLocked() && WeaponArsenal.countEmptyMainSlots(bot.getInventory()) <= 1) {
            return;
        }
        List<ItemEntity> items = bot.serverLevel().getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(1.4, 0.8, 1.4),
            e -> e.isAlive() && !e.hasPickUpDelay()
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && companion.isPoliteToPickup(bot, e)
        );
        for (ItemEntity item : items) {
            item.playerTouch(bot);
        }
    }

    private void clearInputs() {
        bot.xxa = 0.0f;
        bot.zza = 0.0f;
        bot.setJumping(false);
        bot.setSprinting(false);
        bot.setShiftKeyDown(false);
    }

    private void advanceOrCompleteBlockTask(boolean emitQueueDoneIfEmpty) {
        QueuedBlockAction next = blockTaskQueue.pollFirst();
        if (next != null) {
            activateBlockAction(next);
            return;
        }
        int totalDone = completedQueuedActionsInBatch;
        clearBlockTask();
        if (emitQueueDoneIfEmpty && totalDone > 0) {
            BridgeServer.emitActionEvent(bot, "task_queue_done",
                "Completed all " + totalDone + " queued block action(s)");
        }
    }

    private void clearBlockTask() {
        blockTask = BlockTaskType.NONE;
        blockTaskPos = null;
        blockTaskItem = null;
        blockTaskRequester = "";
        blockTaskNoProgressTicks = 0;
        blockTaskBestDistSq = Double.POSITIVE_INFINITY;
        blockTaskQueue.clear();
        completedQueuedActionsInBatch = 0;
        pillarRemaining = 0;
        pillarStepMidair = false;
        pillarAirTicks = 0;
    }

    private void resetPath() {
        movementExecutor.clear();
    }

    private void pruneOldThreats() {
        long now = System.currentTimeMillis();
        lastDamageNotifyMs.entrySet().removeIf(e -> (now - e.getValue()) > 60_000L);
    }
}
