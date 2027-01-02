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
        BlockTaskType type, BlockPos pos, @Nullable String itemId, String reason, String requester, boolean force
    ) {
        public QueuedBlockAction(BlockTaskType type, BlockPos pos, @Nullable String itemId, String reason, String requester) {
            this(type, pos, itemId, reason, requester, false);
        }
    }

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

    private final ExplicitBlockTaskExecutor blockTasks;
    private final EphemeralCleanupAndBoatController cleanupAndBoat;
    private final SurvivalReflexController survivalReflex;
    private final IdleAmbientCoordinator idleAmbient;
    private int explicitEatRemaining = 0;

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

    private final HomesteadManager homesteadManager;
    private final Map<BlockPos, Long> failedForagePositions = new ConcurrentHashMap<>();
    private long lastHungryNotifyMs = 0L;

    // Damage notification & pickup throttle
    private final Map<UUID, Long> lastDamageNotifyMs = new ConcurrentHashMap<>();
    private int pickupCooldown = 0;

    public AgentController(AgentPlayer bot) {
        this.bot = bot;
        this.homesteadManager = HomesteadManager.forAgentName(bot.getGameProfile().getName());
        this.worldView.bindHomestead(this.homesteadManager);
        this.tacticalBlackboard.bindHomestead(this.homesteadManager);
        this.autonomyEngine.bindHomestead(this.homesteadManager);
        this.combat = new CombatBehavior(this, bot);
        this.blockTasks = new ExplicitBlockTaskExecutor(this, bot);
        this.cleanupAndBoat = new EphemeralCleanupAndBoatController(this, bot);
        this.survivalReflex = new SurvivalReflexController(this, bot);
        this.idleAmbient = new IdleAmbientCoordinator(this, bot);
    }

    public HomesteadManager getHomesteadManager() { return homesteadManager; }
    FallMitigation getFallMitigation() { return fallMitigation; }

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
    public int getAwayFromHomeTicks() { return idleAmbient.getAwayFromHomeTicks(); }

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
        idleAmbient.resetIdleAnchor();
    }

    /**
     * Triggered by Virtual-Client Loopback on ClientboundPlayerPositionPacket (/tp, /fish tp, portal, pearl).
     * Prevents passive-displacement watchdog from mistaking server teleports for hostile pushing!
     */
    public void onAuthoritativeServerTeleport() {
        idleAmbient.onAuthoritativeServerTeleport();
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
        var sp = bot.getServer().getPlayerList().getPlayerByName(playerName);
        if (sp != null) {
            tacticalBlackboard.notifySocialInteraction(sp.getUUID());
        }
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
        blockTasks.clearDrainExhaustion();
        pendingUseItemAction = null;
        arbiter.reset();
        lastDamageNotifyMs.clear();
        idleAmbient.clearSearchWaypoint();
        goalContracts.clearAll();
        blockTasks.clearBlockTask();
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
        return blockTasks.setBreakBlock(pos, reason, requester, false);
    }

    public int setBreakBlock(BlockPos pos, String reason, String requester, boolean force) {
        return blockTasks.setBreakBlock(pos, reason, requester, force);
    }

    public int setPlaceBlock(BlockPos pos, @Nullable String itemId, String reason) {
        return blockTasks.setPlaceBlock(pos, itemId, reason);
    }

    public int setInteractBlock(BlockPos pos, String reason) {
        return blockTasks.setInteractBlock(pos, reason);
    }

    public int getPendingBlockTaskCount() {
        return blockTasks.getPendingBlockTaskCount();
    }

    public String describeActiveBlockTask() {
        return blockTasks.describeActiveBlockTask();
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
        blockTasks.setPillarUp(height, itemId, reason);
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

        idleAmbient.onDamagedPassiveCheck(damageType, amount, now);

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
        idleAmbient.tickHomeGravity(activeBehavior, recentCombatTicks);
        pruneOldThreats();

        long now = System.currentTimeMillis();
        idleAmbient.expirePendingPassiveOrigin(now);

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
        long tPrepStart = System.nanoTime();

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
        idleAmbient.decrementCooldowns();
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
        cleanupAndBoat.tickFireEscapeWaterPickup(arbiter);
        tickPendingUseItemAction(arbiter);
        survivalReflex.submitSurvivalReflexIntents(cleanupAndBoat, arbiter);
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
        survivalReflex.submitNbvActiveGazeIntent(recentCombatTicks, arbiter);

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
                arbiter.submit(ChannelArbiter.Channel.MOVE, 75, 1, "boat_drive", () -> cleanupAndBoat.tickBoatDrive(boat, waterDest));
                workstationSession.reconcileEndOfTick(bot, loadoutPrep);
                arbiter.commit();
                return;
            }
        }

        // Boat reclaim after shoreline dismount (only when safe and inventory has space)
        cleanupAndBoat.tickBoatReclaim(arbiter);

        if (bot.isPassenger() && bb.gotoPos == null && bb.explicitAttackUuid == null && blockTasks.getBlockTaskType() == BlockTaskType.NONE) {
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

        // A. Imminent Lethal Escape / Creeper Blast Barrier (modulated by Escape Mobility E_esc & 1v1 survival margin M_surv!)
        if (survivalMode && (swellingCreeper != null
            || (bestCombatTarget != null && bestTargetREff >= 0.35 && bot.getHealth() <= bb.retreatHp && bot.distanceTo(bestCombatTarget) < 11.0))) {
            double uFlee;
            if (swellingCreeper != null) {
                uFlee = 0.99;
            } else {
                double escapeMob = tacticalCombat.computeEscapeMobility(bot, bestCombatTarget.position());
                double survMargin = estimateLiveCombatSurvivalMargin(bestCombatTarget);
                uFlee = computeNonExplosiveFleeUtility(survivalBarrier, escapeMob, survMargin);
            }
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
        long prepUs = (tDecideStart - tPrepStart) / 1000L;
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
        BlockTaskType curBlockTask = blockTasks.getBlockTaskType();
        if (curBlockTask != BlockTaskType.NONE) {
            double uTask;
            if (curBlockTask == BlockTaskType.PILLAR_UP) {
                uTask = 0.92;
            } else {
                double remSec = movementExecutor.isMiningBlock() ? movementExecutor.getRemainingMineSeconds(bot) : 1.5;
                String req = blockTasks.getBlockTaskRequester();
                double socialMult = tacticalBlackboard.getSocialUtilityMultiplier(
                    !req.isBlank() ? req : bb.interactPlayerName
                );
                uTask = computeExplicitBlockTaskUtility(remSec, socialMult, survivalBarrier, bb.wTask);
            }
            if (uTask > bestUtility) {
                bestUtility = uTask;
                chosen = switch (curBlockTask) {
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

        // E. Explicit Goto & Fair Blind Area Search (T1 Explicit Directives: strictly > T2a/T2b, yield to survivalBarrier!)
        if (bb.gotoPos != null) {
            double gotoDist = bot.position().distanceTo(Vec3.atBottomCenterOf(bb.gotoPos));
            double uGoto = applyBehaviorHysteresis(ActiveBehavior.GOTO,
                computeGotoUtility(gotoDist, survivalBarrier));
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
            double uSearch = applyBehaviorHysteresis(ActiveBehavior.SEARCH_AREA,
                computeSearchAreaUtility(searchScope, survivalBarrier));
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
                double rawFollow = computeExplicitFollowUtility(Math.max(0.0, followDist - followTolerance), survivalBarrier);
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

        if (chosen != ActiveBehavior.COMBAT && chosen != ActiveBehavior.FLEE && swellingCreeper == null) {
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
        // Clear stale A* path/inflightSearch whenever switching into a behavior that does not drive MovementExecutor
        if (chosen != prevBehavior && !drivesMovementExecutor(chosen)) {
            movementExecutor.clearPathOnly();
        }

        idleAmbient.onBehaviorChosen(chosen);

        // =========================================================================================
        // 5. Phase 1 Intent Submission -> Phase 2 Deterministic ChannelArbiter Commit
        // =========================================================================================
        if ((chosen == ActiveBehavior.FLEE || swellingCreeper != null) && fleeThreat != null) {
            combat.submitFlee(arbiter, fleeThreat);
        }

        // Notice: if BREAK_BLOCK outbid COMBAT on MAINHAND+LOOK for the final 0.5s of mining a friend's ore,
        // we STILL let MOVE evade away from the approaching mob around the ore block!
        BlockPos curTaskPos = blockTasks.getBlockTaskPos();
        if (chosen == ActiveBehavior.BREAK_BLOCK && bestCombatTarget != null && bot.distanceTo(bestCombatTarget) < 5.5) {
            Vec3 awayFromMob = bot.position().subtract(bestCombatTarget.position());
            if (awayFromMob.horizontalDistanceSqr() > 0.01 && curTaskPos != null
                && bot.getEyePosition().distanceTo(Vec3.atCenterOf(curTaskPos)) <= 3.9) {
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
            case PILLAR_UP -> blockTasks.tickPillarUp(arbiter);
            case BREAK_BLOCK -> blockTasks.tickBreakBlock(arbiter);
            case PLACE_BLOCK -> blockTasks.tickPlaceBlock(arbiter);
            case INTERACT_BLOCK -> blockTasks.tickInteractBlock(arbiter);
            case CLEANUP_FOOTPRINT -> { if (cleanupRef != null) cleanupAndBoat.tickCleanupFootprint(cleanupRef, blockTasks, arbiter); }
            case SEARCH_AREA -> idleAmbient.tickSearchArea(arbiter);
            case GOTO -> tickGoto(arbiter);
            case FOLLOW -> tickFollow(followRef, arbiter);
            case PICKUP_ITEM -> tickPickupItem(pickupRef, arbiter);
            case FORAGE_FOOD -> tickForageFood(arbiter, foodReserveRef);
            case AUTONOMY -> autonomyEngine.tickActiveAutonomy(bot, movementExecutor, fallMitigation, gaze, arbiter);
            case IDLE -> idleAmbient.tickIdle(followRef, survivalReflex.hasAnyFoodInInventory(), arbiter);
            default -> {}
        }

        // Zero-whitelist ScreenMode lease reconciliation: any screen whose lease was NOT renewed by the winning
        // behavior/planner this tick automatically closes cleanly back to WORLD!
        workstationSession.reconcileEndOfTick(bot, loadoutPrep);
        arbiter.commit();
        long commitUs = (System.nanoTime() - tCommitStart) / 1000L;
        long totalUs = (System.nanoTime() - t0Ns) / 1000L;
        AgentTelemetryProbe.recordTickTiming(
            totalUs, senseUs, sweepUs, prepUs, decideUs, commitUs,
            chosen.name(), movementExecutor.hasInflightSearch()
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

    static boolean isExplicitBreakActivelyProgressing(boolean drainingContainer, boolean hasRecentMiningAdvance) {
        return drainingContainer || hasRecentMiningAdvance;
    }

    static boolean retainsProgressiveMining(ActiveBehavior b) {
        return b == ActiveBehavior.BREAK_BLOCK
            || b == ActiveBehavior.CLEANUP_FOOTPRINT
            || b == ActiveBehavior.GOTO
            || b == ActiveBehavior.FOLLOW
            || b == ActiveBehavior.AUTONOMY
            || b == ActiveBehavior.PILLAR_UP;
    }

    private static boolean drivesMovementExecutor(ActiveBehavior b) {
        return b == ActiveBehavior.COMBAT
            || b == ActiveBehavior.SEEK_LOS
            || b == ActiveBehavior.GOTO
            || b == ActiveBehavior.FOLLOW
            || b == ActiveBehavior.SEARCH_AREA
            || b == ActiveBehavior.AUTONOMY
            || b == ActiveBehavior.CLEANUP_FOOTPRINT
            || b == ActiveBehavior.PICKUP_ITEM
            || b == ActiveBehavior.FORAGE_FOOD;
    }

    static boolean canBreakCeilingForPillar(BlockState ceilSt, MovementPhysics.MiningOption mine) {
        if (ceilSt == null || mine == null || mine.mineTicks() > 90) return false;
        if (ceilSt.requiresCorrectToolForDrops() && !mine.willDrop()) return false;
        return true;
    }

    static boolean shouldSelfExtinguishFire(boolean onFire, boolean inLava, boolean hasFireResistance, float health) {
        return SurvivalReflexController.shouldSelfExtinguishFire(onFire, inLava, hasFireResistance, health);
    }

    public HomeGravityField.GravitySample getCurrentGravitySample() {
        return idleAmbient.currentGravity();
    }

    private BlockPos currentHomeTarget() {
        return idleAmbient.currentHomeTarget();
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
        idleAmbient.clearIdleAnchor();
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
            idleAmbient.markNeedReturnHomeAfterForage();
            return;
        }

        // Single-controller architecture: FoodProvisioner owns all food drop pickup, cooking, humane wild hunting
        // (!isBaby, !isSheared, !isLikelyFencedLivestock), berry foraging, and scout roaming.
        // If no food source was found while urgently hungry near a visible player, emit an objective event.
        long now = System.currentTimeMillis();
        boolean genuinelyIdle = (recentCombatTicks == 0 && bb.gotoPos == null && bb.followTargetName == null
            && blockTasks.getBlockTaskType() == BlockTaskType.NONE);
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
        // Solid step-up or cliff wall is NEVER a dangerous drop (fixes wall==cliff counter-brake into attacker!)
        if (!Pathfinder.isPassable(level, probe)) return false;
        double maxJump = MovementPhysics.maxPlannableJumpHeight(MovementPhysics.getJumpBoostLevel(bot));
        double surf = Pathfinder.findBestSurfaceInColumn(level, px, pz, bot.getY() - 3.05, bot.getY() + maxJump, bot.getY());
        return Double.isNaN(surf);
    }

    /**
     * Pure-Input World-Vector Steering:
     * Tests an 8-angle tangential fan (+/-30..120 deg) when facing a genuine drop/hazard, and holds position with
     * Shift zero-velocity if completely surrounded — NEVER reverses -norm straight into a melee attacker!
     */
    void moveAlongWorldVector(Vec3 worldDir, boolean sprint, boolean sneak) {
        if (worldDir.horizontalDistanceSqr() < 0.001) return;
        Vec3 norm = new Vec3(worldDir.x, 0.0, worldDir.z).normalize();
        Vec3 probeTarget = bot.position().add(norm.scale(1.2));

        if (bot.onGround() && isDangerousDropAhead(probeTarget, sprint)) {
            double[] fanDeg = { 30.0, -30.0, 60.0, -60.0, 90.0, -90.0, 120.0, -120.0 };
            Vec3 safeDir = null;
            double bestAbsDeg = 180.0;
            for (double deg : fanDeg) {
                double rad = Math.toRadians(deg);
                double c = Math.cos(rad);
                double s = Math.sin(rad);
                Vec3 cand = new Vec3(norm.x * c - norm.z * s, 0.0, norm.x * s + norm.z * c);
                if (!isDangerousDropAhead(bot.position().add(cand.scale(1.2)), false)) {
                    safeDir = cand;
                    bestAbsDeg = Math.abs(deg);
                    break;
                }
            }
            if (safeDir != null) {
                norm = safeDir;
                if (bestAbsDeg >= 60.0) sprint = false;
            } else {
                // Surrounded by cliff/hazard on all forward & flank arcs: hold ground with Shift, NEVER back into attacker!
                MovementExecutor.projectWorldMoveToInputs(bot, Vec3.ZERO, false, true);
                return;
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
        cleanupAndBoat.tryDeployBoatInWater(dest, arbiter);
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

    /** Stratified T1 Explicit Directives: GOTO [0.66, 0.74] calm, modulated by survivalBarrier. */
    static double computeGotoUtility(double gotoDist, double survivalBarrier) {
        double base = 0.66 + 0.08 * UtilityCurves.saturate(Math.max(0.0, gotoDist), 16.0);
        return UtilityCurves.clamp01(base * (1.0 - 0.75 * UtilityCurves.clamp01(survivalBarrier)));
    }

    /** Stratified T1 Explicit Directives: SEARCH_AREA [0.65, 0.69] calm, modulated by survivalBarrier. */
    static double computeSearchAreaUtility(double searchScope, double survivalBarrier) {
        double base = 0.65 + 0.04 * UtilityCurves.clamp01(searchScope);
        return UtilityCurves.clamp01(base * (1.0 - 0.75 * UtilityCurves.clamp01(survivalBarrier)));
    }

    /** Stratified T1 Explicit Directives: explicit FOLLOW [0.65, 0.72] calm, modulated by survivalBarrier. */
    static double computeExplicitFollowUtility(double excessDist, double survivalBarrier) {
        double base = 0.65 + 0.07 * UtilityCurves.saturate(Math.max(0.0, excessDist), 12.0);
        return UtilityCurves.clamp01(base * (1.0 - 0.75 * UtilityCurves.clamp01(survivalBarrier)));
    }

    /**
     * Continuous Asset-Value RAII Cleanup Utility (T2a Active Maintenance):
     * Lit field furnace (0.70) > unlit field furnace (0.64) > crafting table (0.55..0.59, strictly > T2b AUTONOMY!) > pillar (0.26..0.34).
     */
    static double computeCleanupUtility(boolean isWorkstation, boolean isFurnace, boolean isLitFurnace, double dist) {
        if (isFurnace) {
            double base = isLitFurnace ? 0.70 : 0.64;
            return UtilityCurves.clamp01(base - 0.12 * UtilityCurves.linear(dist, 8.0, 48.0));
        }
        if (isWorkstation) {
            return UtilityCurves.clamp01(0.55 + 0.04 * UtilityCurves.linear(14.0 - dist, 0.0, 14.0));
        }
        return UtilityCurves.clamp01(0.26 + 0.08 * UtilityCurves.linear(10.0 - dist, 0.0, 10.0));
    }

    static double applyHysteresisForTest(ActiveBehavior current, ActiveBehavior candidate, double rawUtility) {
        if (candidate != ActiveBehavior.IDLE && candidate == current) {
            double boosted = UtilityCurves.clamp01(rawUtility + BEHAVIOR_HYSTERESIS_BONUS);
            // Band-clamped T2b hysteresis: AUTONOMY momentum NEVER breaches T2a (0.545+) or T1 explicit directives!
            if (candidate == ActiveBehavior.AUTONOMY) {
                return Math.min(0.545, boosted);
            }
            return boosted;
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

    /**
     * Emits habituation-gated social-perception cues (staring / trailing) to System 2 Brain:
     * - Suppressed during combat, flee, food/block tasks, or recent combat;
     * - Persistently habituated per player UUID across 14s LOS dropouts (distant watch capped to 1/episode!).
     */
    private void maybeEmitSocialPerceptionCues(long now) {
        if (blockTasks.getBlockTaskType() != BlockTaskType.NONE) return;
        if (recentCombatTicks > 0
            || activeBehavior == ActiveBehavior.COMBAT
            || activeBehavior == ActiveBehavior.FLEE
            || activeBehavior == ActiveBehavior.SEEK_LOS
            || activeBehavior == ActiveBehavior.FORAGE_FOOD
            || activeBehavior == ActiveBehavior.PILLAR_UP) {
            return;
        }
        for (TacticalBlackboard.EntityBelief b : tacticalBlackboard.getAllBeliefs()) {
            if (!b.isPlayer || !b.visibleNow) continue;
            if (b.uuid.equals(bb.followTargetUuid)) continue;
            String req = blockTasks.getBlockTaskRequester();
            if (!req.isBlank() && b.name.equalsIgnoreCase(req)) continue;
            double dist = bot.position().distanceTo(b.lastKnownPos);
            if (b.social.isTrailing() && b.social.trailingDurationSec >= 6.5) {
                if (tacticalBlackboard.canEmitSocialCue(b.uuid, "trailing", dist, now)) {
                    b.social.lastSocialCueEmitMs = now;
                    BridgeServer.emitActionEvent(bot, "social_cue",
                        String.format("玩家 %s 持续尾随在你身后移动（约 %.1f 秒，距离 %.1f 格）",
                            b.name, b.social.trailingDurationSec, dist));
                }
            } else if (b.social.continuousStareSec >= 4.2 && b.social.gazeAtMeEma >= 0.55) {
                String cueKind = dist > 8.0 ? "distant_watch" : "close_stare";
                if (tacticalBlackboard.canEmitSocialCue(b.uuid, cueKind, dist, now)) {
                    b.social.lastSocialCueEmitMs = now;
                    BridgeServer.emitActionEvent(bot, "social_cue",
                        String.format("玩家 %s 持续凝视着你（约 %.1f 秒，距离 %.1f 格）",
                            b.name, b.social.continuousStareSec, dist));
                }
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

    /**
     * Continuous Escape-Mobility & Survival-Margin Modulated Flee Utility:
     * Prevents cornered cliff-ledge suicides against winnable single mobs while preserving open-ground retreat!
     */
    static double computeNonExplosiveFleeUtility(double survivalBarrier, double escapeMobility, double survivalMargin) {
        double baseFlee = UtilityCurves.clamp01(0.72 + survivalBarrier * 0.27);
        double mobFactor = 0.25 + 0.75 * UtilityCurves.clamp01(escapeMobility);
        double fightAdvantageSuppress = 1.0 - 0.55 * UtilityCurves.logistic(survivalMargin, 1.6, 2.5);
        return UtilityCurves.clamp01(baseFlee * mobFactor * fightAdvantageSuppress);
    }

    private double estimateLiveCombatSurvivalMargin(LivingEntity target) {
        double selfDps = CombatSurvivalMath.estimateBestCarriedMeleeDps(bot.getInventory());
        long nowMs = System.currentTimeMillis();
        double totalThreatNetDps = 0.0;
        for (TacticalBlackboard.EntityBelief b : tacticalBlackboard.getAllBeliefs()) {
            if (!b.isHostile()) continue;
            if (b.predictedPos(nowMs).distanceTo(bot.position()) > 6.5 && !b.uuid.equals(target.getUUID())) continue;
            double r = TacticalBlackboard.computeEffectiveThreatReachability(bot, b, nowMs);
            if (r < 0.35 && !b.uuid.equals(target.getUUID())) continue;
            double rawHit = b.isPlayer ? (6.0 + b.gearScore * 2.2) : (b.profile.burstThreat() * 11.25);
            double hitsPerSec = b.isPlayer ? 1.15 : (b.observedRanged ? 0.55 : 0.85);
            totalThreatNetDps += CombatSurvivalMath.netDamageToEntity(bot, rawHit) * hitsPerSec * Math.max(0.35, r);
        }
        if (totalThreatNetDps <= 0.05) {
            totalThreatNetDps = CombatSurvivalMath.netDamageToEntity(bot, 3.0) * 0.85;
        }
        double approachSec = Math.min(2.5, Math.max(0.0, bot.distanceTo(target) - 2.8) / 4.8);
        return CombatSurvivalMath.computeHuntSurvivalMargin(
            bot.getHealth(), bot.getAbsorptionAmount(), selfDps, Math.max(1.0, target.getHealth()), totalThreatNetDps, approachSec
        );
    }

    private void maybeEmitTacticalShift(@Nullable LivingEntity target) {
        if (target != null && target.isAlive() && !(target instanceof ServerPlayer)) {
            TacticalBlackboard.EntityBelief pveB = tacticalBlackboard.getBelief(target.getUUID());
            if (pveB != null) {
                long nowMs = System.currentTimeMillis();
                double d = bot.distanceTo(target);
                if (pveB.pveStalemateLastMs == 0L || (nowMs - pveB.pveStalemateLastMs) > 2_000L) {
                    pveB.pveStalemateLastMs = nowMs;
                    pveB.pveStalematePrevDist = d;
                    pveB.pveStalemateVelEma = 0.0;
                } else {
                    double dtSec = Math.max(0.02, (nowMs - pveB.pveStalemateLastMs) / 1000.0);
                    boolean recentHit = (nowMs - tacticalBlackboard.getLastCombatHitMs()) < 2_500L;
                    double[] next = stepStalemateIntegrator(
                        pveB.pveStalematePrevDist, d, dtSec, pveB.pveStalemateVelEma, pveB.pveStalemateSec, recentHit
                    );
                    pveB.pveStalemateVelEma = next[0];
                    pveB.pveStalemateSec = Math.min(40.0, next[1]);
                    pveB.pveStalematePrevDist = d;
                    pveB.pveStalemateLastMs = nowMs;
                }
            }
        }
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
        return survivalReflex.findGoldenAppleSlot();
    }

    /** Finds best routine safe food in hotbar (excludes Golden Apples, raw cookables, and poisonous/rotten junk!). */
    public int findRoutineSafeFoodSlot() {
        return survivalReflex.findRoutineSafeFoodSlot();
    }

    public int findEdibleSlot() {
        return survivalReflex.findEdibleSlot();
    }

    private boolean hasAnyFoodInInventory() {
        return survivalReflex.hasAnyFoodInInventory();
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
        return SurvivalReflexController.findNearestSafeShore(level, origin, radius);
    }

    private BlockPos projectToGround(ServerLevel level, BlockPos pos) {
        BlockPos cur = pos;
        int minY = level.getMinY() + 1;
        while (cur.getY() > minY && Pathfinder.isPassable(level, cur) && !Pathfinder.isStandable(level, cur, false)) {
            cur = cur.below();
        }
        return cur;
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

    void clearInputs() {
        bot.xxa = 0.0f;
        bot.zza = 0.0f;
        bot.setJumping(false);
        bot.setSprinting(false);
        bot.setShiftKeyDown(false);
    }

    private void resetPath() {
        movementExecutor.clear();
    }

    private void pruneOldThreats() {
        long now = System.currentTimeMillis();
        lastDamageNotifyMs.entrySet().removeIf(e -> (now - e.getValue()) > 60_000L);
    }
}
