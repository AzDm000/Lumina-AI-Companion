package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.MushroomCow;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.AbstractSkeleton;
import net.minecraft.world.entity.monster.CaveSpider;
import net.minecraft.world.entity.monster.Spider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Endogenous Capability-Frontier Autonomy Engine (v2.1).
 *
 * <p>Solves Idle Degeneration without Oak Syndrome or Civ50 Bureaucratic Thrashing:
 * 1. Concave Marginal Saturation (Gossen's First Law): {@code U_desire(g)} decays exponentially with
 *    existing stock {@code exp(-n / tau)}, so basic resources are ONLY gathered via Derived Demand
 *    from unsatisfied higher-tier capability or leisure desires.
 * 2. Engine-Polymorphic DAG Execution: executes multi-step crafting, furnace smelting, L3 chest
 *    withdrawals/deposits, natural cave exploration with dark-cave torch lighting, sustainable tree
 *    felling + sapling replanting, humane sheep shearing, open-water physics bobber fishing, and night sleep.
 * 3. Low-Frequency System 2 Reflection: surfaces Top-5 frontier options to {@code LuminaBrain} during
 *    sustained calm idle; stays 100% silent in chat when alone (>24m from players) and only shares a
 *    brief natural remark when hanging out near a companion.</p>
 */
public final class AutonomyEngine {

    public enum ProjectKind {
        CRAFT_TARGET,
        ESTABLISH_HOMESTEAD,
        UPGRADE_HOMESTEAD,
        STORE_SURPLUS_L3,
        LEISURE_FISHING,
        CAVE_EXPEDITION,
        SLEEP_AT_HOMESTEAD,
        REPAIR_2X2
    }

    public record FrontierOption(
        String id,
        ProjectKind kind,
        String title,
        @Nullable Item targetItem,
        int targetCount,
        double utility,
        String rationale
    ) {}

    private static final double SATIATION_HALF_LIFE_MS = 6.5 * 60.0 * 1000.0;
    private static final long REFLECTION_MIN_INTERVAL_MS = 55_000L;
    private static final int PROJECT_STALL_ACTIVE_TICKS = 960; // 48s of ACTUAL execution ticks (paused during combat/eat/follow!)

    private static final Item[] PICKAXE_TIERS = {
        Items.DIAMOND_PICKAXE, Items.IRON_PICKAXE, Items.STONE_PICKAXE, Items.WOODEN_PICKAXE
    };
    private static final Item[] AXE_TIERS = {
        Items.DIAMOND_AXE, Items.IRON_AXE, Items.STONE_AXE, Items.WOODEN_AXE
    };
    private static final Item[] SHOVEL_TIERS = {
        Items.DIAMOND_SHOVEL, Items.IRON_SHOVEL, Items.STONE_SHOVEL, Items.WOODEN_SHOVEL
    };

    private final Map<String, Double> satiationMap = new HashMap<>();
    private final Map<String, Long> projectCooldownUntilMs = new HashMap<>();
    private long lastSatiationDecayMs = System.currentTimeMillis();

    // Extracted domain sub-engines (Phase 2B decomposition)
    private final HomesteadProjectRunner homesteadProjectRunner = new HomesteadProjectRunner();
    private final WildResourceGatherer wildGatherer = new WildResourceGatherer();
    private final WorkstationCraftSmeltExecutor workstationExecutor = new WorkstationCraftSmeltExecutor();

    private List<FrontierOption> cachedFrontier = List.of();
    private int frontierEvalCooldown = 20;
    private int calmIdleTicks = 0;
    private long lastBrainReflectionMs = 0L;
    private long waitingBrainReplyUntilMs = 0L;

    // Active Autonomous Project State
    @Nullable private FrontierOption activeProject = null;
    @Nullable private HomesteadManager boundHomestead = null;

    public void bindHomestead(HomesteadManager hm) {
        this.boundHomestead = hm;
    }

    private HomesteadManager homesteadOf(AgentPlayer bot) {
        if (boundHomestead != null) return boundHomestead;
        HomesteadManager hm = bot.getController().getHomesteadManager();
        boundHomestead = hm;
        return hm;
    }
    private long projectStartedAtMs = 0L;
    private long lastProgressAtMs = 0L;
    private int projectNoProgressActiveTicks = 0;
    private int stepActionCooldown = 0;
    @Nullable private String activeProjectScopeId = null;
    private long projectScopeSeq = 0L;

    // Zero-Magic-Number Local Marginal Opportunity Detour State (bounded micro-opportunity while commuting/escaping/working)
    @Nullable private MarginalOpportunityEvaluator.OpportunityCandidate activeOpportunity = null;
    private int opportunityScanCooldown = 0;
    private int opportunityApproachTicks = 0;
    private int opportunityConsecutiveCount = 0;
    private final Map<BlockPos, Long> opportunityBlacklist = new HashMap<>();

    @Nullable private BlockPos wildernessRoamPos = null;
    private int wildernessRoamTimeout = 0;
    private double wildernessRoamBestDist = Double.MAX_VALUE;
    private int wildernessRoamStagnantTicks = 0;
    private int wildernessRoamHops = 0;

    // Unified Subterranean Escape & Geological Down-Exploration State (backed by CaveTopologyGraph + 3D Pathfinder)
    private boolean escapeToSurfaceActive = false;
    private boolean escapeTriggeredByShaftBlockage = false;
    @Nullable private BlockPos escapeBlockedUndergroundPos = null;
    private long escapeExhaustedUntilMs = 0L;
    private boolean escapeDistressSent = false;
    private int escapeBestY = Integer.MIN_VALUE;
    private int escapeFallReanchors = 0;
    private int escapeStallTicks = 0;
    private int escapeNoClimbTicks = 0;
    private int escapeRecheckTicks = 0;
    @Nullable private BlockPos escapeExhaustedStartPos = null;
    @Nullable private BlockPos escapeWaypointPos = null;
    private double escapeWaypointBestDist = Double.MAX_VALUE;
    private int escapeWaypointTicks = 0;
    private int escapeTierCAttempts = 0;
    @Nullable private BlockPos escapeSupplyRockPos = null;
    private int escapeSupplyStallTicks = 0;
    private int shaftBlockedConsecutiveTicks = 0;

    @Nullable private BlockPos geologicalDigGoal = null;
    @Nullable private Direction geologicalDigHeading = null;
    private int geologicalDigTicks = 0;
    private int geologicalDigNoProgressTicks = 0;
    private int geologicalDigBestY = Integer.MAX_VALUE;
    @Nullable private BlockPos withdrawNavTarget = null;
    private double withdrawNavBestDist = Double.MAX_VALUE;
    private final Map<Long, Long> recentCaveWaypoints = new HashMap<>();
    private static final long CAVE_SECTOR_COOLDOWN_MS = 120_000L;

    // Universal visually-grounded harvest attribution (detects players poaching freshly broken drops!)
    private record PendingHarvestAttribution(
        BlockPos pos, String blockId, int prevItemTotal, long createdTick, long expireTick
    ) {}
    private final Deque<PendingHarvestAttribution> pendingHarvestAttributions = new ArrayDeque<>(8);
    @Nullable private BlockPos activeOreOrRockPos = null;
    private double oreApproachBestDist = Double.MAX_VALUE;
    private int oreApproachNoProgressTicks = 0;
    @Nullable private BlockPos caveWaypointPos = null;
    private int caveWaypointTimeout = 0;
    private double caveWaypointBestDist = Double.MAX_VALUE;
    private int caveWaypointStagnantTicks = 0;
    private final Map<BlockPos, Long> recentFailedCaveNodes = new HashMap<>();
    @Nullable private BlockPos lastPlacedCaveTorchPos = null;

    public void onMiningIntrusionDetected(AgentPlayer bot, BlockPos breachedPos) {
        geologicalDigGoal = null;
        geologicalDigHeading = null;
        geologicalDigTicks = 0;
        geologicalDigNoProgressTicks = 0;
        escapeWaypointPos = null;
        if (activeOreOrRockPos != null && activeOreOrRockPos.distSqr(breachedPos) <= 16.0) {
            activeOreOrRockPos = null;
        }
        bot.getController().getWorldView().getTopologyGraph()
            .markEdgeFailed(bot.blockPosition(), breachedPos, 180_000L, System.currentTimeMillis());
    }

    // Self-Harvest Loot Collection State (prevents walking away before 10-tick pickupDelay expires!)
    @Nullable private BlockPos recentSelfHarvestPos = null;
    private long recentSelfHarvestAtMs = 0L;
    private int pendingLootSweepTicks = 0;
    private int calmScaffoldRebalanceCooldown = 0;
    private double pendingLootSweepRadius = 6.5;

    // Extracted Domain ExecutionSessions (auto-paused on preemption and auto-cancelled on hard stop)
    private final FishingSession fishingSession = new FishingSession(new FishingSession.Host() {
        @Override public void markProgress() { AutonomyEngine.this.markProgress(); }
        @Override public void recordSelfHarvestSpot(BlockPos pos, double radius, int sweepTicks) {
            AutonomyEngine.this.recordSelfHarvestSpot(pos, radius, sweepTicks);
        }
        @Override public void completeProject(AgentPlayer bot, double satiation) {
            AutonomyEngine.this.completeCurrentProject(bot, satiation);
        }
        @Override public void abortProject(AgentPlayer bot, String reason, boolean applyCooldown) {
            AutonomyEngine.this.abortCurrentProject(bot, reason, applyCooldown);
        }
    });

    private final SleepSession sleepSession = new SleepSession(new SleepSession.Host() {
        @Override public HomesteadManager homesteadOf(AgentPlayer bot) { return AutonomyEngine.this.homesteadOf(bot); }
        @Override public void markProgress() { AutonomyEngine.this.markProgress(); }
        @Override public void navigateWithProgress(
            AgentPlayer bot, MovementExecutor moveExec, NavigationGoal goal,
            boolean sprint, boolean allowPlace, boolean allowMine,
            double returnProb, boolean allowParkour, FallMitigation fallMit, ChannelArbiter arbiter
        ) {
            AutonomyEngine.this.navigateTowardGoalWithProgress(
                bot, moveExec, goal, sprint, allowPlace, allowMine, returnProb, allowParkour, fallMit, arbiter
            );
        }
        @Override public void completeProject(AgentPlayer bot, double satiation) {
            AutonomyEngine.this.completeCurrentProject(bot, satiation);
        }
        @Override public void abortProject(AgentPlayer bot, String reason, boolean applyCooldown) {
            AutonomyEngine.this.abortCurrentProject(bot, reason, applyCooldown);
        }
    });

    private final TreeHarvestSession treeSession = new TreeHarvestSession(new TreeHarvestSession.Host() {
        @Override public void markProgress() { AutonomyEngine.this.markProgress(); }
        @Override public void recordSelfHarvestSpot(BlockPos pos, double radius, int sweepTicks) {
            AutonomyEngine.this.recordSelfHarvestSpot(pos, radius, sweepTicks);
        }
        @Override public void recordPendingHarvestAttribution(ServerLevel level, BlockPos pos, BlockState preBreak, int prevInvTotal) {
            AutonomyEngine.this.recordPendingHarvestAttribution(level, pos, preBreak, prevInvTotal);
        }
        @Override public void onLogBrokenResetWildernessHops() { AutonomyEngine.this.wildernessRoamHops = 0; }
        @Override public void clearPendingLootSweep() { AutonomyEngine.this.pendingLootSweepTicks = 0; }
        @Override public int countTotalInventoryItems(Inventory inv) { return AutonomyEngine.countTotalInventoryItems(inv); }
        @Override public boolean canInventoryAccept(Inventory inv, ItemStack stack) { return AutonomyEngine.canInventoryAccept(inv, stack); }
        @Override public int findSaplingSlot(Inventory inv, @Nullable Item preferred) { return AutonomyEngine.findSaplingSlot(inv, preferred); }
        @Override @Nullable public Item matchingSaplingForLog(net.minecraft.world.level.block.Block logBlock) {
            return AutonomyEngine.matchingSaplingForLog(logBlock);
        }
        @Override public void pickupDropsAroundWithEviction(ServerLevel level, AgentPlayer bot, BlockPos center, double radius) {
            AutonomyEngine.pickupDropsAroundWithEviction(level, bot, center, radius);
        }
    });

    private final List<ExecutionSession> registeredSessions = List.of(treeSession, fishingSession, sleepSession);

    @Nullable
    public ProjectKind getActiveProjectKind() {
        return activeProject != null ? activeProject.kind() : null;
    }

    public void onInterruptedByPriority() {
        calmIdleTicks = 0;
        for (ExecutionSession s : registeredSessions) {
            s.onPause();
        }
        // Preserve paused treeSession across priority combat interruptions (resumes if within spatial-temporal domain)!
        // Clear transient smelt, cave, commute & micro-opportunity sub-states so resuming re-anchors cleanly.
        activeOreOrRockPos = null;
        caveWaypointPos = null;
        caveWaypointTimeout = 0;
        caveWaypointBestDist = Double.MAX_VALUE;
        caveWaypointStagnantTicks = 0;
        workstationExecutor.reset();
        withdrawNavTarget = null;
        withdrawNavBestDist = Double.MAX_VALUE;
        escapeWaypointPos = null;
        escapeWaypointBestDist = Double.MAX_VALUE;
        escapeWaypointTicks = 0;
        escapeSupplyRockPos = null;
        geologicalDigGoal = null;
        geologicalDigTicks = 0;
        activeOpportunity = null;
        opportunityApproachTicks = 0;
    }

    /** Hard reset invoked by AgentController.stopAll(): releases RAII ephemeral scope and cancels all sessions cleanly. */
    public void onHardStop(@Nullable AgentPlayer bot) {
        onInterruptedByPriority();
        for (ExecutionSession s : registeredSessions) {
            s.onCancel(bot);
        }
        if (activeProjectScopeId != null) {
            EphemeralBlockTracker.releaseScope(activeProjectScopeId);
            activeProjectScopeId = null;
        }
        activeProject = null;
        homesteadProjectRunner.reset();
        wildGatherer.reset();
        resetSubterraneanState();
    }

    private boolean isEscapeExhaustedNow() {
        return escapeExhaustedUntilMs > System.currentTimeMillis();
    }

    private void resetSubterraneanState() {
        escapeToSurfaceActive = false;
        escapeTriggeredByShaftBlockage = false;
        escapeBlockedUndergroundPos = null;
        escapeExhaustedUntilMs = 0L;
        escapeDistressSent = false;
        escapeBestY = Integer.MIN_VALUE;
        escapeFallReanchors = 0;
        escapeStallTicks = 0;
        escapeNoClimbTicks = 0;
        escapeRecheckTicks = 0;
        escapeExhaustedStartPos = null;
        escapeWaypointPos = null;
        escapeWaypointBestDist = Double.MAX_VALUE;
        escapeWaypointTicks = 0;
        escapeTierCAttempts = 0;
        escapeSupplyRockPos = null;
        shaftBlockedConsecutiveTicks = 0;
        geologicalDigGoal = null;
        geologicalDigHeading = null;
        geologicalDigTicks = 0;
        geologicalDigNoProgressTicks = 0;
        geologicalDigBestY = Integer.MAX_VALUE;
        withdrawNavTarget = null;
        withdrawNavBestDist = Double.MAX_VALUE;
    }

    private void beginUnifiedEscapeToSurface(AgentPlayer bot, String reason) {
        if (escapeToSurfaceActive || isEscapeExhaustedNow()) return;
        escapeToSurfaceActive = true;
        // Strictly distinguish physical shaft blockage from normal durability/economic return!
        escapeTriggeredByShaftBlockage = "excavation_unstable_escape".equals(reason);
        escapeBlockedUndergroundPos = escapeTriggeredByShaftBlockage ? bot.blockPosition().immutable() : null;
        escapeBestY = bot.blockPosition().getY();
        escapeFallReanchors = 0;
        escapeStallTicks = 0;
        escapeNoClimbTicks = 0;
        escapeWaypointPos = null;
        escapeWaypointBestDist = Double.MAX_VALUE;
        escapeWaypointTicks = 0;
        escapeTierCAttempts = 0;
        escapeSupplyRockPos = null;
        escapeDistressSent = false;
        shaftBlockedConsecutiveTicks = 0;
        geologicalDigGoal = null;
        AgentTelemetryProbe.record("AUTONOMY", "UNIFIED_ESCAPE_START", 0L,
            "pos=" + bot.blockPosition().toShortString() + " reason=" + reason);
    }

    public boolean hasActiveProject() {
        return activeProject != null;
    }

    public boolean isNearRecentSelfHarvest(Vec3 pos) {
        if (recentSelfHarvestPos == null) return false;
        if (System.currentTimeMillis() - recentSelfHarvestAtMs > 22_000L) return false;
        double r = Math.max(6.5, pendingLootSweepRadius);
        return pos.distanceToSqr(Vec3.atCenterOf(recentSelfHarvestPos)) <= r * r;
    }

    void recordSelfHarvestSpot(BlockPos pos) {
        recordSelfHarvestSpot(pos, 6.5, 42);
    }

    void recordSelfHarvestSpot(BlockPos pos, double radius, int sweepTicks) {
        recentSelfHarvestPos = pos.immutable();
        recentSelfHarvestAtMs = System.currentTimeMillis();
        pendingLootSweepRadius = radius;
        pendingLootSweepTicks = Math.max(pendingLootSweepTicks, sweepTicks);
    }

    public static boolean canInventoryAccept(Inventory inv, ItemStack stack) {
        if (stack.isEmpty()) return false;
        for (int i = 0; i < 36; i++) {
            ItemStack cur = inv.getItem(i);
            if (cur.isEmpty()) return true;
            if (ItemStack.isSameItemSameComponents(cur, stack) && cur.getCount() < cur.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    public String describeActiveProject() {
        if (boundHomestead != null && boundHomestead.isRelocating()) {
            return "relocate:" + boundHomestead.getRelocatePhase().name();
        }
        return activeProject != null ? activeProject.id() : "none";
    }

    public List<FrontierOption> getCachedFrontier() {
        return cachedFrontier;
    }

    /**
     * Allows LuminaBrain (via {@code pursue_project}) to select or override the active endogenous project!
     */
    public String selectProjectFromBrain(ServerLevel level, AgentPlayer bot, String projectId) {
        if (projectId == null || projectId.isBlank()) return "empty_project_id";
        if ("stop".equalsIgnoreCase(projectId) || "none".equalsIgnoreCase(projectId)) {
            abortCurrentProject(bot, "brain_cancelled", false);
            return "stopped_project";
        }
        long nowMs = System.currentTimeMillis();
        if (cachedFrontier.isEmpty() || nowMs - cachedFrontierBuiltMs > 2_500L) {
            cachedFrontier = evaluateFrontier(level, bot);
            cachedFrontierBuiltMs = nowMs;
        }
        for (FrontierOption opt : cachedFrontier) {
            if (opt.id().equalsIgnoreCase(projectId) || opt.id().contains(projectId.toLowerCase())) {
                startProject(bot, opt, "brain_selected");
                return "started:" + opt.id();
            }
        }
        // Direct item fallback: e.g. pursue_project("fishing_rod" / "iron_chestplate" / "bed")
        Item direct = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.ResourceLocation.withDefaultNamespace(projectId.toLowerCase()));
        if (direct != Items.AIR) {
            FrontierOption custom = new FrontierOption(
                "craft_" + projectId.toLowerCase(), ProjectKind.CRAFT_TARGET,
                "自主打造 " + projectId, direct, 1, 0.50, "大脑钦定打造目标"
            );
            startProject(bot, custom, "brain_custom_item");
            return "started:" + custom.id();
        }
        if (projectId.toLowerCase().contains("fish")) {
            FrontierOption fOpt = new FrontierOption("leisure_fishing", ProjectKind.LEISURE_FISHING, "去水边钓鱼", Items.FISHING_ROD, 1, 0.48, "大脑选择钓鱼");
            startProject(bot, fOpt, "brain_fishing");
            return "started:leisure_fishing";
        }
        String lowId = projectId.toLowerCase();
        if (lowId.contains("cave") || lowId.contains("mine") || lowId.contains("ore") || lowId.contains("挖矿") || lowId.contains("探矿")) {
            FrontierOption mOpt = new FrontierOption(
                "cave_mining_expedition", ProjectKind.CAVE_EXPEDITION,
                "深入自然矿洞插火把采矿（煤/铁/钻石）", null, 1, 0.62, "大脑/玩家指定挖矿"
            );
            startProject(bot, mOpt, "brain_mining");
            return "started:cave_mining_expedition";
        }
        if (lowId.contains("home") || lowId.contains("camp") || lowId.contains("base")) {
            FrontierOption hOpt = new FrontierOption("establish_homestead", ProjectKind.ESTABLISH_HOMESTEAD, "选址搭建个人小基地", null, 1, 0.50, "大脑选择建家");
            startProject(bot, hOpt, "brain_homestead");
            return "started:establish_homestead";
        }
        return "project_not_feasible_now:" + projectId;
    }

    // =========================================================================
    // Main Common-Currency Utility Evaluation & 20Hz Execution Hook
    // =========================================================================

    public double evaluateAutonomyUtility(ServerLevel level, AgentPlayer bot, boolean hasExplicitCompanionFollow) {
        HomesteadManager hm = homesteadOf(bot);
        tickTimersAndSatiation();
        hm.tickDecay();
        hm.checkVisualBaseIntegrity(bot);

        // Relocation & persisted container migrations stay inside T2b [0.36..0.50] so T1 GOTO/BLOCK & T2a cooking dominate cleanly
        if (hm.isRelocating()) {
            return UtilityCurves.clamp01(0.46 + 0.04 * UtilityCurves.clamp01(hm.getSiteInsecurity()));
        }
        if (hm.hasPendingContainerMigration()) {
            return 0.47;
        }

        // Wake up cleanly if sleeping during daytime or threat
        if (bot.isSleeping()) {
            return 0.47;
        }

        // Level 4 Honest Entrapment Wait: hold safe ground quietly until rescued instead of spinning projects!
        if (isEscapeExhaustedNow()) {
            return 0.42;
        }

        // Active subterranean escape keeps calm priority momentum (geologicalDigGoal is strictly bound to activeProject!)
        if (escapeToSurfaceActive && !hasExplicitCompanionFollow) {
            return 0.48;
        }

        // Do not run off on solo cave expeditions while actively bound to a human follow command!
        if (hasExplicitCompanionFollow) {
            calmIdleTicks = 0;
            return 0.0;
        }

        calmIdleTicks++;

        // Active project keeps smooth T2b momentum inside [0.40, 0.50] (hysteresis ceiling <= 0.545!)
        if (activeProject != null) {
            return Math.max(0.40, Math.min(0.50, activeProject.utility() * 0.55 + 0.22));
        }

        // Resumable paused tree session, RAII replant finalizer, or active self-harvest drop sweep completes promptly!
        if (treeSession.hasResumableOrFinalizerWork(level, bot, System.currentTimeMillis())
            || (pendingLootSweepTicks > 0 && recentSelfHarvestPos != null)) {
            return 0.46;
        }

        if (--frontierEvalCooldown <= 0) {
            frontierEvalCooldown = 40;
            cachedFrontier = evaluateFrontier(level, bot);
            cachedFrontierBuiltMs = System.currentTimeMillis();
        }

        long now = System.currentTimeMillis();

        if (cachedFrontier.isEmpty() || calmIdleTicks < 90) { // ~4.5s breather after combat/chat
            return 0.0;
        }

        FrontierOption top = cachedFrontier.get(0);
        if (top.utility() < 0.24) return 0.0;

        // Consult System 2 LuminaBrain at calm project boundaries so personality & companion small-talk emerge!
        if (BridgeServer.getConnectedBrainCount() > 0 && now - lastBrainReflectionMs >= REFLECTION_MIN_INTERVAL_MS) {
            lastBrainReflectionMs = now;
            waitingBrainReplyUntilMs = now + 4_200L;
            emitIdleReflectionToBrain(bot, cachedFrontier);
            return 0.0;
        }

        // Wait up to 4.2s for Brain's choice; if Brain replied SILENT or is soft-budget sleeping, auto-commit top desire!
        if (now < waitingBrainReplyUntilMs) {
            return 0.0;
        }

        startProject(bot, top, "endogenous_top_frontier");
        return Math.max(0.36, Math.min(0.48, top.utility() * 0.55 + 0.18));
    }

    public void tickActiveAutonomy(
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();
        tickVerifyPendingHarvestAttributions(level, bot);

        // Calm-window optimal scaffold portfolio rebalancing (KKT marginal equilibrium via ResourceShadowPricing):
        // When non-combat, expands at most 1 surplus Log -> 4x Planks per ~2s if cheap rocks & planks are scarce!
        if (!bot.isSleeping() && bot.hurtTime == 0 && ++calmScaffoldRebalanceCooldown >= 40) {
            calmScaffoldRebalanceCooldown = 0;
            TechTreePlanner.tryCalmScaffoldEquilibriumRebalance(level, bot);
        }

        // 1. Relocation & persisted atomic container migration override standard idle projects
        HomesteadManager hm = homesteadOf(bot);
        if (hm.isRelocating()) {
            hm.tickRelocation(bot, moveExec, fallMit, arbiter);
            return;
        }
        if (hm.hasPendingContainerMigration()) {
            hm.tickContainerMigration(bot, moveExec, fallMit, arbiter);
            return;
        }

        // 2. Atomic tree-felling lifecycle & RAII sapling finalizer (resumes cleanly after combat if still nearby!)
        if (treeSession.hasResumableOrFinalizerWork(level, bot, System.currentTimeMillis())) {
            if (treeSession.tickAndCheckActive(new ExecutionSession.SessionContext(level, bot, moveExec, fallMit, gaze, arbiter))) return;
        }

        // 3. Always collect our own freshly dropped harvest loot (ores/fish/wool) before moving on!
        if (pendingLootSweepTicks > 0 && recentSelfHarvestPos != null) {
            if (tickCollectOwnHarvestDrops(level, bot, moveExec, fallMit, arbiter)) return;
        }

        // 3b. Zero-Magic-Number Local Marginal Opportunity Layer:
        // Competes on common currency [0, 1] against active task/escape utility (mood mu, kit-reserve plateau,
        // competitive slot eviction, vulnerability x activeThreat risk) — naturally mines roadside diamonds/iron!
        if (!bot.isSleeping()
            && !(activeProject != null && activeProject.kind() == ProjectKind.CAVE_EXPEDITION && activeOreOrRockPos != null)) {
            double currentTaskU = escapeToSurfaceActive
                ? 0.50
                : (activeProject != null ? activeProject.utility() : 0.30);
            if (tickEnRouteMarginalOpportunity(level, bot, hm, currentTaskU, moveExec, fallMit, gaze, arbiter)) {
                return;
            }
        }

        // 1b. Unified Topology + Frontier + 3D Pathfinder Subterranean Escape
        if (escapeToSurfaceActive || isEscapeExhaustedNow()) {
            if (tickUnifiedSubterraneanEscape(level, bot, moveExec, fallMit, gaze, arbiter)) {
                if (!isEscapeExhaustedNow()) markProgress();
                return;
            }
        }

        if (activeProject == null) return;
        if (++projectNoProgressActiveTicks > PROJECT_STALL_ACTIVE_TICKS) {
            abortCurrentProject(bot, "stalled_timeout", true);
            return;
        }
        if (stepActionCooldown > 0) {
            stepActionCooldown--;
            return;
        }

        // Armor upgrades & 2x2 durability merges run strictly inside LoadoutPrepPlanner's E-key GUI safe window!
        maybeRefillEmptyWaterBucketNearby(level, bot, gaze, arbiter);

        switch (activeProject.kind()) {
            case REPAIR_2X2 -> {
                LoadoutPrepPlanner lp = bot.getController().getLoadoutPrep();
                int res = lp.consume2x2RepairResult();
                if (res > 0) {
                    completeCurrentProject(bot, 0.35);
                } else if (res < 0 || !TechTreePlanner.hasRepairableDamagedPair(bot.getInventory())) {
                    abortCurrentProject(bot, "nothing_to_repair", false);
                } else {
                    lp.request2x2Repair();
                }
            }
            case CRAFT_TARGET -> tickCraftTargetProject(level, bot, moveExec, fallMit, gaze, arbiter);
            case ESTABLISH_HOMESTEAD -> tickEstablishHomestead(level, bot, moveExec, fallMit, arbiter);
            case UPGRADE_HOMESTEAD -> tickUpgradeHomestead(level, bot, moveExec, fallMit, arbiter);
            case STORE_SURPLUS_L3 -> tickStoreSurplusL3(level, bot, moveExec, fallMit, arbiter);
            case LEISURE_FISHING -> tickLeisureFishing(level, bot, moveExec, fallMit, gaze, arbiter);
            case CAVE_EXPEDITION -> tickNaturalCaveExpedition(level, bot, TechTreePlanner.MineResource.IRON, moveExec, fallMit, gaze, arbiter);
            case SLEEP_AT_HOMESTEAD -> tickSleepAtHomestead(level, bot, moveExec, fallMit, arbiter);
        }
    }

    // =========================================================================
    // Capability Frontier Valuation: Concave Marginal Utility + Adjacent Possible
    // =========================================================================

    public List<FrontierOption> evaluateFrontier(ServerLevel level, AgentPlayer bot) {
        return FrontierValuationService.evaluateFrontier(
            this, level, bot, homesteadOf(bot), fishingSession, sleepSession, satiationMap, projectCooldownUntilMs
        );
    }

    // =========================================================================
    // System 1.5 Multi-Step Execution Engines
    // =========================================================================

    private void tickCraftTargetProject(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (activeProject == null || activeProject.targetItem() == null) {
            abortCurrentProject(bot, "invalid_target", false);
            return;
        }
        // Multi-source Arrow acquisition: before crafting arrows from scratch, grab any visible dropped arrows
        // or hunt a nearby visible Skeleton/Stray when TTK survival margin is favorable!
        if (activeProject.targetItem() == Items.ARROW) {
            if (wildGatherer.tryPickupVisibleItemDrop(this, level, bot, Items.ARROW, moveExec, fallMit, arbiter)) return;
            if (wildGatherer.tryHuntEntityForDrop(this, level, bot, AbstractSkeleton.class, false, moveExec, fallMit, gaze, arbiter)) {
                return;
            }
        }
        TechTreePlanner.PlanStep step = TechTreePlanner.planForItem(
            level, bot, activeProject.targetItem(), activeProject.targetCount(), true
        );

        switch (step.kind()) {
            case ALREADY_HAVE -> {
                completeCurrentProject(bot, 0.45);
            }
            default -> executePlanStep(level, bot, step, moveExec, fallMit, gaze, arbiter);
        }
    }

    boolean executePlanStep(
        ServerLevel level, AgentPlayer bot, TechTreePlanner.PlanStep step,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        switch (step.kind()) {
            case ALREADY_HAVE -> { return true; }
            case CRAFT_2X2 -> {
                if (step.craftRule() != null && TechTreePlanner.executeCraftRule(level, bot, step.craftRule())) {
                    markProgress();
                    stepActionCooldown = 8;
                    return true;
                }
                abortCurrentProject(bot, "craft_2x2_failed", true);
                return false;
            }
            case USE_CRAFTING_TABLE -> {
                WorkstationAcquireResult acquired = workstationExecutor.acquireCraftingTable(
                    this, level, bot, homesteadOf(bot), activeProjectScopeId, moveExec, fallMit, arbiter
                );
                if (acquired.state() == WorkstationAcquireState.PLACING) {
                    return true;
                }
                if (acquired.state() == WorkstationAcquireState.NEED_APPROACH && acquired.pos() != null) {
                    navigateTowardGoalWithProgress(
                        bot, moveExec, NavigationGoal.StandPoint.near(acquired.pos(), 1.5),
                        false, true, true, 0.88, true, fallMit, arbiter
                    );
                    return true;
                }
                if (acquired.state() != WorkstationAcquireState.READY || acquired.pos() == null) {
                    if (workstationExecutor.incrementAndGetCraftingTableNoSiteTicks() > 140) {
                        workstationExecutor.resetCraftingTableNoSiteTicks();
                        abortCurrentProject(bot, "crafting_table_no_valid_site:" + acquired.detail(), true);
                        return false;
                    }
                    BlockPos relocateSpot = WorkstationPlacementSolver.findRelocationSite(level, bot, 8);
                    if (relocateSpot != null) {
                        navigateTowardGoalWithProgress(
                            bot, moveExec, NavigationGoal.StandPoint.near(relocateSpot, 1.2),
                            false, true, false, 0.85, true, fallMit, arbiter
                        );
                    }
                    return true;
                }
                workstationExecutor.resetCraftingTableNoSiteTicks();
                BlockPos tablePos = acquired.pos();
                HomesteadManager hm = homesteadOf(bot);
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status st = (level.hasChunkAt(tablePos)
                    && bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(tablePos)) <= reachSq)
                    ? ws.tickMenuInteraction(
                        level, bot, tablePos, gaze, arbiter, "craft_3x3",
                        WorkstationSession.computeDwellTicks(1),
                        () -> step.craftRule() != null && TechTreePlanner.executeCraftRule(level, bot, step.craftRule())
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (st == WorkstationSession.Status.NEED_APPROACH) {
                    NavigationGoal goal = buildWorkstationApproachGoal(level, bot, hm, tablePos,
                        tablePos.equals(hm.getOwnedCraftingTablePos()));
                    navigateTowardGoalWithProgress(bot, moveExec, goal, false, true, true, 0.88, true, fallMit, arbiter);
                    return true;
                }
                if (st == WorkstationSession.Status.IN_PROGRESS) {
                    markProgress();
                    return true;
                }
                if (st == WorkstationSession.Status.COMPLETED) {
                    markProgress();
                    stepActionCooldown = 8;
                    return true;
                }
                abortCurrentProject(bot, "craft_3x3_failed", true);
                return false;
            }
            case WITHDRAW_L3_CHEST -> {
                HomesteadManager hm = homesteadOf(bot);
                BlockPos chestPos = step.targetItem() != null
                    ? hm.selectOwnedStorageContaining(step.targetItem())
                    : hm.getOwnedChestPos();
                if (chestPos == null) {
                    markProgress();
                    return true;
                }
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status st = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(chestPos)) <= reachSq
                    ? ws.tickMenuInteraction(
                        level, bot, chestPos, gaze, arbiter, "l3_withdraw",
                        WorkstationSession.computeDwellTicks(2),
                        () -> {
                            Container c = hm.openAndAuditOwnedStorage(bot, chestPos);
                            if (c == null) return false;
                            if (step.targetItem() != null) {
                                hm.withdrawItemFromOpenedStorage(bot, chestPos, c, step.targetItem(), Math.max(1, step.targetCount()));
                            }
                            return true;
                        }
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (st == WorkstationSession.Status.NEED_APPROACH) {
                    NavigationGoal goal = buildWorkstationApproachGoal(level, bot, hm, chestPos, true);
                    navigateTowardGoalWithProgress(bot, moveExec, goal, false, true, true, 0.90, true, fallMit, arbiter);
                    return true;
                }
                withdrawNavTarget = null;
                withdrawNavBestDist = Double.MAX_VALUE;
                if (st == WorkstationSession.Status.IN_PROGRESS) {
                    markProgress();
                    return true;
                }
                markProgress();
                stepActionCooldown = 8;
                return true;
            }
            case SMELT_IN_FURNACE -> {
                tickFurnaceSmelting(level, bot, step.smeltRule(), moveExec, fallMit, arbiter);
                return true;
            }
            case GATHER_WOOD -> {
                tickSustainableWoodHarvest(level, bot, moveExec, fallMit, gaze, arbiter);
                return true;
            }
            case EXPLORE_CAVE_MINE -> {
                tickNaturalCaveExpedition(
                    level, bot, step.mineResource() != null ? step.mineResource() : TechTreePlanner.MineResource.COBBLESTONE,
                    moveExec, fallMit, gaze, arbiter
                );
                return true;
            }
            case SHEAR_SHEEP -> {
                tickHumaneSheepShearing(level, bot, moveExec, fallMit, gaze, arbiter);
                return true;
            }
            case GATHER_STRING -> {
                tickGatherString(level, bot, moveExec, fallMit, gaze, arbiter);
                return true;
            }
            case GATHER_FLINT -> {
                tickGatherFlint(level, bot, moveExec, fallMit, gaze, arbiter);
                return true;
            }
            case GATHER_FEATHER -> {
                tickGatherFeather(level, bot, moveExec, fallMit, gaze, arbiter);
                return true;
            }
            case GATHER_LEATHER -> {
                tickGatherLeather(level, bot, moveExec, fallMit, gaze, arbiter);
                return true;
            }
            default -> {
                abortCurrentProject(bot, "step_unreachable_" + step.kind(), true);
                return false;
            }
        }
    }

    enum WorkstationAcquireState {
        READY,
        NEED_APPROACH,
        PLACING,
        NO_VALID_SITE
    }

    record WorkstationAcquireResult(WorkstationAcquireState state, @Nullable BlockPos pos, String detail) {}

    NavigationGoal buildWorkstationApproachGoal(
        ServerLevel level, AgentPlayer bot, HomesteadManager hm, BlockPos stationPos, boolean preferHomeAnchor
    ) {
        return workstationExecutor.buildWorkstationApproachGoal(level, bot, hm, stationPos, preferHomeAnchor);
    }

    private void tickFurnaceSmelting(
        ServerLevel level, AgentPlayer bot, @Nullable TechTreePlanner.SmeltRule rule,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        workstationExecutor.tickFurnaceSmelting(
            this, level, bot, homesteadOf(bot), activeProjectScopeId, rule, moveExec, fallMit, arbiter
        );
    }

    /** Package-private delegate for HomesteadManager when gathering local wood during new-base build or container prep. */
    void tickSustainableWoodHarvestExternal(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        tickSustainableWoodHarvest(level, bot, moveExec, fallMit, gaze, arbiter);
    }

    // =========================================================================
    // Sustainable Tree Harvest + Automatic Sapling Replanting (Zero Clear-Cut!)
    // =========================================================================

    private void resetTreeHarvestSession() {
        treeSession.onCancel(null);
    }

    /**
     * Tool-First Prerequisite Bootstrap:
     * Before bare-hand harvesting any block (homestead site grading, wood chopping, mining, gravel digging),
     * checks if the agent lacks an adequate tool AND can immediately craft the highest available tier
     * (Diamond -> Iron -> Stone -> Wood) from carried/L3 resources without entering a raw gather cycle!
     */
    public boolean tryBootstrapToolForBlock(
        ServerLevel level, AgentPlayer bot, BlockState targetState,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (targetState.is(BlockTags.LOGS) || targetState.is(BlockTags.MINEABLE_WITH_AXE)) {
            return tryBootstrapToolBeforeHarvest(level, bot, AXE_TIERS, AxeItem.class, 1.0,
                TechTreePlanner.StepKind.GATHER_WOOD, moveExec, fallMit, gaze, arbiter);
        }
        if (targetState.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
            double minTier = targetState.is(BlockTags.NEEDS_IRON_TOOL) ? 3.0
                : (targetState.is(BlockTags.NEEDS_STONE_TOOL) ? 2.0 : 1.0);
            return tryBootstrapToolBeforeHarvest(level, bot, PICKAXE_TIERS, PickaxeItem.class, minTier,
                TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter);
        }
        if (targetState.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
            return tryBootstrapToolBeforeHarvest(level, bot, SHOVEL_TIERS, ShovelItem.class, 1.0,
                TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter);
        }
        return false;
    }

    boolean tryBootstrapToolBeforeHarvest(
        ServerLevel level, AgentPlayer bot, Item[] tiersHighToLow, Class<?> toolClass, double minTier,
        @Nullable TechTreePlanner.StepKind forbiddenLeaf,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (bestToolTier(bot.getInventory(), toolClass) >= minTier) return false;
        TechTreePlanner.PlanStep toolStep = TechTreePlanner.planHighestImmediateTool(
            level, bot, tiersHighToLow, minTier, forbiddenLeaf
        );
        if (toolStep == null) return false;
        AgentTelemetryProbe.record("AUTONOMY", "TOOL_BOOTSTRAP", 1_500L,
            "need=" + toolClass.getSimpleName() + " minTier=" + minTier + " step=" + toolStep.kind().name());
        return executePlanStep(level, bot, toolStep, moveExec, fallMit, gaze, arbiter);
    }

    private void tickSustainableWoodHarvest(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        // Tool-first prerequisite: if carrying no Axe at all, craft the highest tier Axe we already have materials for
        // (Diamond -> Iron -> Stone -> Wood) BEFORE punching trees bare-handed!
        if (tryBootstrapToolBeforeHarvest(level, bot, AXE_TIERS, AxeItem.class, 1.0,
            TechTreePlanner.StepKind.GATHER_WOOD, moveExec, fallMit, gaze, arbiter)) {
            return;
        }

        if (treeSession.isActive()) {
            treeSession.tickAndCheckActive(new ExecutionSession.SessionContext(level, bot, moveExec, fallMit, gaze, arbiter));
            return;
        }

        // Ensure at least 1 free L2 slot before felling so freshly chopped logs & saplings can be picked up!
        if (HomesteadManager.countEmptyMainSlots(bot.getInventory()) == 0) {
            HomesteadManager.ensureL2CapacityFor(bot, null);
        }

        // Commitment hysteresis: if already mid-commute toward wilderness, don't thrash every tick for distant trees;
        // only interrupt an active commute early when a valid wild tree is close (<= 14m)!
        int searchRadius = (wildernessRoamPos != null && wildernessRoamTimeout > 150) ? 14 : 28;
        BlockPos baseLogPos = findWildSustainableTreeBase(level, bot, searchRadius);
        if (baseLogPos == null) {
            // Inside a built-up player town/claim with no wild trees nearby -> commute outward into wilderness!
            if (tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
                return;
            }
            abortCurrentProject(bot, "no_wild_trees_nearby", true);
            return;
        }

        // Keep wildernessRoamHops intact until a log is ACTUALLY broken (prevents 40m commute <-> failed-tree ping-pong!)
        wildernessRoamPos = null;
        treeSession.startTree(level, bot, baseLogPos);
        treeSession.tickAndCheckActive(new ExecutionSession.SessionContext(level, bot, moveExec, fallMit, gaze, arbiter));
    }

    /**
     * Effective pickup reach distance using both feet and eye positions so drops sitting inside
     * eye-height 1x1 wall pockets (common after wall/ceiling iron/coal mining) are collected reliably.
     */
    static double computeDropCollectionReachDist(Vec3 feetPos, Vec3 eyePos, Vec3 dropPos) {
        return Math.min(feetPos.distanceTo(dropPos), eyePos.distanceTo(dropPos));
    }

    /**
     * Actively walks over and collects drops spawned by Deepseek's own mining/tree-felling/fishing
     * (handles vanilla's 10-tick pickupDelay, wall-pocket ore ledges, and L2 clutter eviction if 36/36 full!).
     */
    private boolean tickCollectOwnHarvestDrops(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        pendingLootSweepTicks--;
        if (recentSelfHarvestPos == null) {
            pendingLootSweepTicks = 0;
            return false;
        }
        double r = Math.max(6.5, pendingLootSweepRadius);
        List<ItemEntity> allOwnDrops = level.getEntitiesOfClass(
            ItemEntity.class, new AABB(recentSelfHarvestPos).inflate(r, 5.0, r),
            e -> e.isAlive() && !e.getItem().isEmpty()
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
        );
        if (allOwnDrops.isEmpty()) {
            if (pendingLootSweepTicks < 28) {
                pendingLootSweepTicks = 0;
            }
            return false;
        }
        allOwnDrops.sort((a, b) -> {
            int valCmp = Double.compare(HomesteadManager.itemRarityValue(b.getItem()), HomesteadManager.itemRarityValue(a.getItem()));
            return valCmp != 0 ? valCmp : Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b));
        });
        ItemEntity nearest = allOwnDrops.get(0);
        if (!canInventoryAccept(bot.getInventory(), nearest.getItem())) {
            if (!HomesteadManager.ensureL2CapacityFor(bot, nearest.getItem())) {
                pendingLootSweepTicks = 0;
                return false;
            }
        }
        double dropReach = computeDropCollectionReachDist(bot.position(), bot.getEyePosition(), nearest.position());
        if (dropReach <= 2.35) {
            if (!nearest.hasPickUpDelay()) {
                nearest.playerTouch(bot);
            }
            markProgress();
            return true;
        }
        // Fish/logs that splashed into shallow water: swim/walk straight to the floating drop to retrieve it!
        if (Pathfinder.isWater(level, nearest.blockPosition()) || Pathfinder.isWater(level, nearest.blockPosition().below())) {
            Vec3 toDrop = nearest.position().subtract(bot.position());
            arbiter.submit(ChannelArbiter.Channel.MOVE, 64, 0, "collect_water_drop", () -> {
                MovementExecutor.projectWorldMoveToInputs(bot, toDrop, false, false);
                if (bot.isInWater()) bot.setJumping(true);
            });
            arbiter.submit(ChannelArbiter.Channel.LOOK, 50, 0, "look_water_drop",
                () -> bot.getController().getGaze().trackPoint(bot, nearest.position().add(0, 0.2, 0), 0.7f, false));
        } else {
            // StandPoint.near handles drops resting inside unstandable 1x1 wall pockets or overhead ore ledges!
            moveExec.tickNavigate(bot, NavigationGoal.StandPoint.near(nearest.blockPosition(), 1.4),
                false, false, false, 0.90, false, fallMit, arbiter);
        }
        markProgress();
        return true;
    }

    /**
     * When Deepseek is standing inside a built-up player town/claim where trees are protected,
     * commutes outward (28..42m per hop, up to 3 hops) along the lowest-Phi_anthro bearing to reach real wilderness!
     */
    boolean tickWildernessCommute(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        // CRITICAL: If underground / in a deep pit, escape to surface FIRST via shared Topology + 3D Pathfinder!
        if (bot.getController().getWorldView().isSubterranean(level, bot.blockPosition())) {
            if (isEscapeExhaustedNow()) return false;
            beginUnifiedEscapeToSurface(bot, "wilderness_commute_underground");
            markProgress();
            return true;
        }

        if (wildernessRoamPos != null) {
            double roamDist = bot.position().distanceTo(Vec3.atBottomCenterOf(wildernessRoamPos));
            if (roamDist + 1.0 < wildernessRoamBestDist) {
                wildernessRoamBestDist = roamDist;
                wildernessRoamStagnantTicks = 0;
            } else {
                wildernessRoamStagnantTicks++;
            }
            if (roamDist <= 3.0 || wildernessRoamStagnantTicks >= 110 || --wildernessRoamTimeout <= 0) {
                wildernessRoamPos = null;
                wildernessRoamBestDist = Double.MAX_VALUE;
                wildernessRoamStagnantTicks = 0;
            } else {
                // Enable Phi_anthro-governed terrain modification (full freedom in wilderness, strict no-grief in towns!)
                moveExec.tickNavigate(bot, wildernessRoamPos, 2.5, true, true, true, 0.90, true, fallMit, arbiter);
                markProgress();
                return true;
            }
        }
        if (wildernessRoamHops >= 3) {
            return false;
        }

        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        HomeGravityField.GravitySample homeGrav = HomeGravityField.evaluate(
            level.dimension().location().toString(), bot.position(), origin, 2400,
            bot.getController().getCompanion().getMoodWanderlust()
        );
        BlockPos best = null;
        double bestScore = -1e9;
        for (int i = 0; i < 12; i++) {
            double ang = i * (Math.PI * 2.0 / 12.0) + bot.getRandom().nextDouble() * 0.25;
            double dist = 24.0 + bot.getRandom().nextDouble() * 14.0;
            double dxDir = Math.cos(ang);
            double dzDir = Math.sin(ang);
            int tx = origin.getX() + (int) Math.round(dxDir * dist);
            int tz = origin.getZ() + (int) Math.round(dzDir * dist);
            if (!level.hasChunkAt(new BlockPos(tx, origin.getY(), tz))) continue;
            double sy = Pathfinder.findBestSurfaceInColumn(level, tx, tz, origin.getY() - 10, origin.getY() + 12, origin.getY());
            if (Double.isNaN(sy)) continue;
            BlockPos cand = new BlockPos(tx, (int) Math.floor(sy + 0.01), tz);
            if (Pathfinder.isWater(level, cand) || Pathfinder.isHazard(level, cand) || !CompatBridge.canStayInClaim(bot, cand)) {
                continue;
            }
            boolean unclaimed = CompatBridge.canEditClaim(bot, cand);
            double anthro = wv.sampleAnthropicPotential(level, cand);
            double homeBias = Math.min(2.2, Math.max(0.45, HomeGravityField.sectorMultiplier(homeGrav, dxDir, dzDir)));
            // Repel commute candidates near recently failed trees or failed cave/dig spots so commute advances cleanly outward!
            double failedPenalty = 0.0;
            for (BlockPos fp : treeSession.getFailedTreePositions()) {
                if (fp.distSqr(cand) < 400.0) {
                    failedPenalty += 12.0;
                }
            }
            long nowMs = System.currentTimeMillis();
            for (var e : recentFailedCaveNodes.entrySet()) {
                if (e.getValue() > nowMs && e.getKey().distSqr(cand) < 324.0) {
                    failedPenalty += 18.0;
                }
            }
            double score = ((unclaimed ? 14.0 : 0.0) - anthro * 25.0 - failedPenalty
                + wv.sectorStaleness(tx, cand.getY(), tz, nowMs) * 4.0)
                + (homeBias - 1.0) * 6.5;
            if (score > bestScore) {
                bestScore = score;
                best = cand.immutable();
            }
        }
        if (best == null) return false;
        wildernessRoamPos = best;
        double initRoamDist = bot.position().distanceTo(Vec3.atBottomCenterOf(best));
        wildernessRoamBestDist = initRoamDist;
        wildernessRoamStagnantTicks = 0;
        // Distance-scaled budget (>= 15s, 14 ticks/block) so 35m rough-terrain commutes actually arrive!
        wildernessRoamTimeout = Math.max(300, Math.min(720, (int) Math.ceil(initRoamDist * 14.0)));
        wildernessRoamHops++;
        markProgress();
        AgentTelemetryProbe.record("AUTONOMY", "WILDERNESS_COMMUTE", 1_000L,
            "hop=" + wildernessRoamHops + " dest=" + best.toShortString());
        return true;
    }

    @Nullable
    private BlockPos findWildSustainableTreeBase(ServerLevel level, AgentPlayer bot, int radius) {
        long deadlineNs = System.nanoTime() + 1_600_000L;
        long nowMs = System.currentTimeMillis();
        treeSession.pruneCooldowns(nowMs);
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos best = null;
        double bestScore = -1e9;

        // Spiral outward in concentric rings from the bot so nearest visible trees are ALWAYS found first!
        for (int ring = 2; ring <= radius; ring += 3) {
            if (best != null && ring > 14) break; // Already found a nearby wild tree; no need to scan far perimeter
            for (int dx = -ring; dx <= ring; dx += 3) {
                for (int dz = -ring; dz <= ring; dz += 3) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) < ring - 2) continue;
                    if (System.nanoTime() > deadlineNs) return best;
                    int x = origin.getX() + dx;
                    int z = origin.getZ() + dz;
                    double surf = Pathfinder.findBestSurfaceInColumn(level, x, z, origin.getY() - 8, origin.getY() + 10, origin.getY());
                    if (Double.isNaN(surf)) continue;
                    BlockPos ground = new BlockPos(x, (int) Math.floor(surf + 0.01), z);
                    for (int checkX = -1; checkX <= 1; checkX++) {
                        for (int checkZ = -1; checkZ <= 1; checkZ++) {
                            BlockPos logPos = ground.offset(checkX, 0, checkZ);
                            if (treeSession.isTreeOnCooldown(logPos, nowMs)) continue;
                            if (!wv.isKnownOrOpenSky(level, logPos.getX(), logPos.getY(), logPos.getZ())
                                && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(logPos))) continue;
                            BlockState st = level.getBlockState(logPos);
                            if (!st.is(BlockTags.LOGS)) continue;
                            if (!level.getBlockState(logPos.below()).is(BlockTags.DIRT)) continue;
                            if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, logPos, st)) continue;
                            boolean hasNaturalCanopy = false;
                            for (int ly = 2; ly <= 7 && !hasNaturalCanopy; ly++) {
                                if (level.getBlockState(logPos.above(ly)).is(BlockTags.LEAVES)) hasNaturalCanopy = true;
                            }
                            if (!hasNaturalCanopy) continue;
                            if (!CompatBridge.canEditClaim(bot, logPos)) continue;
                            double anthro = wv.sampleAnthropicPotential(level, logPos);
                            if (anthro >= 0.36) continue;

                            double depletion = wv.getHarvestDepletion(logPos);
                            double dist = Math.sqrt(logPos.distSqr(origin));
                            double score = 12.0 - dist * 0.45 - depletion * 9.0 - anthro * 20.0;
                            if (score > bestScore) {
                                bestScore = score;
                                best = logPos.immutable();
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    // =========================================================================
    // Zero-X-Ray Natural Cave Discovery & Torch-Lit Exposed Ore Mining
    // =========================================================================

    private void tickNaturalCaveExpedition(
        ServerLevel level, AgentPlayer bot, TechTreePlanner.MineResource wanted,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        // 0. Tool-first prerequisite before mining rock/ore/gravel:
        //    IRON requires Stone+ Pickaxe (tier >= 2.0); COBBLESTONE/COAL require Wood+ Pickaxe (tier >= 1.0);
        //    SAND/GRAVEL benefit from highest immediately craftable Shovel!
        if (wanted == TechTreePlanner.MineResource.IRON || wanted == TechTreePlanner.MineResource.COBBLESTONE
            || wanted == TechTreePlanner.MineResource.COAL) {
            double minPickTier = (wanted == TechTreePlanner.MineResource.IRON) ? 2.0 : 1.0;
            double curPickTier = bestToolTier(bot.getInventory(), PickaxeItem.class);
            if (curPickTier < minPickTier) {
                if (tryBootstrapToolBeforeHarvest(level, bot, PICKAXE_TIERS, PickaxeItem.class, minPickTier,
                    TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter)) {
                    return;
                }
                if (curPickTier < 1.0) {
                    // Truly have 0 pickaxe AND 0 wood to craft one -> gather 3 logs first so we NEVER punch stone bare-handed!
                    if (tryBootstrapToolBeforeHarvest(level, bot, PICKAXE_TIERS, PickaxeItem.class, 1.0,
                        TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter)) {
                        return;
                    }
                    tickSustainableWoodHarvest(level, bot, moveExec, fallMit, gaze, arbiter);
                    return;
                }
                // Have Wooden Pickaxe (< 2.0) but want IRON -> mine 3 cobblestone first so STONE_PICKAXE unlocks!
                if (wanted == TechTreePlanner.MineResource.IRON) {
                    wanted = TechTreePlanner.MineResource.COBBLESTONE;
                }
            }
        } else if (wanted == TechTreePlanner.MineResource.SAND || wanted == TechTreePlanner.MineResource.GRAVEL) {
            if (tryBootstrapToolBeforeHarvest(level, bot, SHOVEL_TIERS, ShovelItem.class, 1.0,
                TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter)) {
                return;
            }
        }

        // 0b. Topology-Coupled Pickaxe-Durability x Depth x Deepslate Extraction Return Model:
        // Uses directed homing mutation durability when a walkable natural cave exit exists (avoids premature
        // retreat from open natural caves!), falling back to deepslate-adjusted staircase reserve when sealed.
        SubjectiveWorldView expWv = bot.getController().getWorldView();
        long nowExpMs = System.currentTimeMillis();
        int effectivePickDur = estimateEffectivePickaxeDurability(level, bot);
        if (expWv.isSubterranean(level, bot.blockPosition()) && !isEscapeExhaustedNow()) {
            HomesteadManager hmRef = homesteadOf(bot);
            int surfaceRefY = (hmRef.hasHomestead() && hmRef.getHomesteadAnchor() != null)
                ? hmRef.getHomesteadAnchor().getY()
                : level.getSeaLevel();
            int depthBelowSurface = Math.max(0, surfaceRefY - bot.blockPosition().getY());
            CaveTopologyGraph.HomingEstimate homing = expWv.getTopologyGraph().estimateHomingCost(bot.blockPosition(), nowExpMs);
            double homingMutDur = homing.reachable() ? homing.estimatedMutationDurability() : Double.POSITIVE_INFINITY;
            double caveScalePrior = expWv.getTopologyGraph().computeObservedCaveScalePrior(bot.blockPosition(), true, nowExpMs);
            double localOpenPrior = UtilityCurves.linear(expWv.getLastNbv().opennessRatio(), 0.20, 0.65);
            double openCavernPrior = UtilityCurves.clamp01(Math.max(caveScalePrior, localOpenPrior));
            double retPressure = computeSubterraneanExtractionReturnPressure(
                effectivePickDur, depthBelowSurface, bot.blockPosition().getY(), homingMutDur, openCavernPrior
            );
            if (retPressure >= 0.85) {
                AgentTelemetryProbe.record("AUTONOMY", "MINE_DURABILITY_DEPTH_RETURN", 2_000L,
                    "dur=" + effectivePickDur + " depth=" + depthBelowSurface + " y=" + bot.blockPosition().getY()
                        + " homMut=" + (Double.isFinite(homingMutDur) ? Math.round(homingMutDur) : -1)
                        + " open=" + String.format("%.2f", openCavernPrior)
                        + " p=" + String.format("%.2f", retPressure));
                beginUnifiedEscapeToSurface(bot, "excavation_durability_return");
                return;
            }
        }

        // 1. Place a torch in dark natural caves (brightness < 5) via ChannelArbiter(LOOK + MAINHAND) + useItemOn!
        maybePlaceCaveTorch(level, bot, gaze, arbiter);

        // 2. Check for an active exposed ore / rock block in SubjectiveWorldView / direct LOS
        if (activeOreOrRockPos != null) {
            BlockState activeSt = level.getBlockState(activeOreOrRockPos);
            MovementPhysics.MiningOption activeOpt = MovementPhysics.evaluateBestMiningTool(bot, level, activeOreOrRockPos, activeSt);
            if (!matchesMineResource(activeSt, wanted)
                || !MovementPhysics.canSafelyBreakWithoutDestroyingOre(activeSt, activeOpt)) {
                activeOreOrRockPos = null;
                oreApproachBestDist = Double.MAX_VALUE;
                oreApproachNoProgressTicks = 0;
            }
        }
        if (activeOreOrRockPos == null) {
            int scanR = geologicalDigGoal != null ? 7 : 18;
            activeOreOrRockPos = findExposedNaturalResource(level, bot, wanted, scanR);
            oreApproachBestDist = activeOreOrRockPos != null ? bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeOreOrRockPos)) : Double.MAX_VALUE;
            oreApproachNoProgressTicks = 0;
        }

        if (activeOreOrRockPos != null) {
            shaftBlockedConsecutiveTicks = 0;
            // Stop downward geological exploration immediately once an exposed target ore/stone appears!
            if (geologicalDigGoal != null) {
                geologicalDigGoal = null;
                geologicalDigTicks = 0;
            }
            double oreDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeOreOrRockPos));
            if (!MovementExecutor.canMineFromEye(level, bot, activeOreOrRockPos, 3.9)) {
                moveExec.tickNavigate(bot, new NavigationGoal.InteractTarget(activeOreOrRockPos, 3.70, null),
                    false, true, true, 0.88, true, fallMit, arbiter);
                if (oreDist + 0.40 < oreApproachBestDist) {
                    oreApproachBestDist = oreDist;
                    oreApproachNoProgressTicks = 0;
                    markProgress();
                } else if (++oreApproachNoProgressTicks > 70) {
                    moveExec.blacklistWaypoint(activeOreOrRockPos, level.getGameTime() + 1800L);
                    activeOreOrRockPos = null;
                    oreApproachNoProgressTicks = 0;
                }
                return;
            }
            moveExec.clearPathOnly();
            if (moveExec.hasRecentMiningAdvance(activeOreOrRockPos, level.getGameTime())) {
                oreApproachNoProgressTicks = 0;
            } else if (++oreApproachNoProgressTicks > 70) {
                moveExec.blacklistWaypoint(activeOreOrRockPos, level.getGameTime() + 1800L);
                activeOreOrRockPos = null;
                oreApproachNoProgressTicks = 0;
                return;
            }
            TacticalBlackboard.EntityBelief orePoacher = bot.getController().getTacticalBlackboard()
                .findActivePoacherNear(Vec3.atCenterOf(activeOreOrRockPos), 5.0);
            if (orePoacher != null) {
                moveExec.blacklistWaypoint(activeOreOrRockPos, level.getGameTime() + 1800L);
                activeOreOrRockPos = null;
                return;
            }
            final BlockPos minedOrePos = activeOreOrRockPos.immutable();
            final BlockState preBreakOre = level.getBlockState(minedOrePos);
            final int prevInvTotal = countTotalInventoryItems(bot.getInventory());
            final String wantedName = wanted.name();
            moveExec.tickProgressiveMineBlock(bot, level, gaze, minedOrePos, arbiter, "autonomy_cave_mine", true, true, -1, () -> {
                recordSelfHarvestSpot(minedOrePos, 6.5, 52);
                recordPendingHarvestAttribution(level, minedOrePos, preBreakOre, prevInvTotal);
                pickupDropsAround(level, bot, minedOrePos, 3.2);
                AgentTelemetryProbe.record("AUTONOMY", "CAVE_MINE_EXPOSED", 800L,
                    "res=" + wantedName + " pos=" + minedOrePos.toShortString());
                if (minedOrePos.equals(activeOreOrRockPos)) activeOreOrRockPos = null;
                markProgress();
                // Complete standalone cave expedition once a cave-scale-elastic haul of iron ore / raw iron is collected
                boolean subNow = bot.getController().getWorldView().isSubterranean(level, bot.blockPosition());
                double cavePrior = bot.getController().getWorldView().getTopologyGraph()
                    .computeObservedCaveScalePrior(bot.blockPosition(), subNow, System.currentTimeMillis());
                int ironBatchTarget = computeCaveExpeditionIronTarget(cavePrior);
                if (activeProject != null && activeProject.kind() == ProjectKind.CAVE_EXPEDITION
                    && countSmeltableIronCarried(bot.getInventory()) >= ironBatchTarget) {
                    completeCurrentProject(bot, 0.55);
                }
            });
            return;
        }

        // 2b. Continue active Geological Prior downward exploration via unified 0.9m 3D Pathfinder
        if (geologicalDigGoal != null) {
            if (tickUnifiedGeologicalDig(level, bot, wanted, moveExec, fallMit, arbiter)) {
                return;
            }
        }

        // 2c. Commitment Hysteresis: if already mid-commute to a fresh wilderness zone, finish the commute
        // instead of letting startUnifiedGeologicalDig hijack it 1-2s later and cause back-and-forth ping-pong!
        if (wildernessRoamPos != null) {
            if (tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
                return;
            }
        }

        // 3. No exposed target right here -> topology-graph + progress-convergence cave navigation (ZERO 9s ping-pong!)
        SubjectiveWorldView caveWv = bot.getController().getWorldView();
        long nowMs = System.currentTimeMillis();
        recentFailedCaveNodes.entrySet().removeIf(e -> e.getValue() <= nowMs);
        if (caveWaypointPos != null) {
            double wpDist = bot.position().distanceTo(Vec3.atBottomCenterOf(caveWaypointPos));
            if (wpDist + 1.0 < caveWaypointBestDist) {
                caveWaypointBestDist = wpDist;
                caveWaypointStagnantTicks = 0;
            } else {
                caveWaypointStagnantTicks++;
            }
            boolean arrivedWp = wpDist <= 2.2;
            boolean stalledWp = caveWaypointStagnantTicks >= 100 || --caveWaypointTimeout <= 0;
            if (arrivedWp || stalledWp) {
                markCaveSectorVisited(caveWaypointPos, nowMs);
                // 7.0m topological exclusion prevents bouncing 1 block adjacent to a visited/stalled waypoint!
                recentFailedCaveNodes.put(caveWaypointPos.immutable(), nowMs + CAVE_SECTOR_COOLDOWN_MS);
                if (stalledWp) {
                    caveWv.getTopologyGraph().markEdgeFailed(bot.blockPosition(), caveWaypointPos, CAVE_SECTOR_COOLDOWN_MS, nowMs);
                }
                caveWaypointPos = null;
                caveWaypointBestDist = Double.MAX_VALUE;
                caveWaypointStagnantTicks = 0;
            }
        }
        if (caveWaypointPos == null) {
            BlockPos chosenFrontier = null;
            int targetStratumY = wanted == TechTreePlanner.MineResource.COBBLESTONE ? 32
                : (wanted == TechTreePlanner.MineResource.COAL ? 44 : 16);
            boolean needGoDeeper = bot.blockPosition().getY() > targetStratumY + 6;
            if (caveWv.isSubterranean(level, bot.blockPosition())) {
                // GBPlanner2 Endurance-Constrained Frontier Selection: bound round-trip homing cost by tool durability!
                double maxRoundTripCost = Math.max(45.0, effectivePickDur * 1.45);
                List<BlockPos> topoRoute = caveWv.getTopologyGraph().findRouteToBestFrontier(
                    bot.blockPosition(), nowMs, false, maxRoundTripCost
                );
                for (BlockPos step : topoRoute) {
                    if (!isCaveNodeExcluded(step, nowMs)
                        && (!needGoDeeper || step.getY() <= bot.blockPosition().getY() + 1)) {
                        chosenFrontier = step;
                        break;
                    }
                }
                if (chosenFrontier == null) {
                    List<BlockPos> frontiers = caveWv.getVoxelGrid().extractStandableOpticalFrontiers(bot.blockPosition(), 12, 4, false);
                    for (BlockPos f : frontiers) {
                        if (!isCaveNodeExcluded(f, nowMs)
                            && (!needGoDeeper || f.getY() <= bot.blockPosition().getY() + 1)) {
                            chosenFrontier = f;
                            break;
                        }
                    }
                }
            }
            if (chosenFrontier == null) {
                BlockPos natCave = findNaturalCaveWaypoint(level, bot, 28);
                if (natCave != null && (!needGoDeeper || natCave.getY() <= bot.blockPosition().getY() + 1)) {
                    chosenFrontier = natCave;
                }
            }
            caveWaypointPos = chosenFrontier;
            if (caveWaypointPos != null) {
                double initDist = bot.position().distanceTo(Vec3.atBottomCenterOf(caveWaypointPos));
                caveWaypointBestDist = initDist;
                caveWaypointStagnantTicks = 0;
                // Distance-scaled timeout: >= 10s, scales smoothly at 14 ticks/block (40 blocks = 28s, not 9s!)
                caveWaypointTimeout = Math.max(200, Math.min(900, (int) Math.ceil(initDist * 14.0)));
                AgentTelemetryProbe.record("AUTONOMY", "CAVE_DESCEND_WAYPOINT", 2_500L,
                    "pos=" + caveWaypointPos.toShortString() + " dist=" + Math.round(initDist));
            }
        }
        if (caveWaypointPos != null) {
            shaftBlockedConsecutiveTicks = 0;
            navigateTowardGoalWithProgress(bot, moveExec, caveWaypointPos, 1.8, false, true, true, 0.85, true, fallMit, arbiter);
            return;
        }

        // 4. Spatial Geological Prior (Zero X-Ray): pick a clean downward target for unified 0.9m Pathfinder MINE_STAIR_DOWN
        boolean inSub = bot.getController().getWorldView().isSubterranean(level, bot.blockPosition());
        if (!isCaveNodeExcluded(bot.blockPosition(), nowMs)
            && startUnifiedGeologicalDig(level, bot, wanted)) {
            shaftBlockedConsecutiveTicks = 0;
            return;
        }

        // Only retreat from an underground shaft after sustained multi-direction blockage (~2s), never on a 1-tick hiccup!
        if (inSub && !isEscapeExhaustedNow()) {
            if (++shaftBlockedConsecutiveTicks < 40) {
                geologicalDigHeading = null; // Clear locked heading so next tick tests alternative horizontal headings
                return;
            }
            beginUnifiedEscapeToSurface(bot, "excavation_unstable_escape");
            return;
        }

        // Otherwise commute to stable rocky wilderness away from beaches/claims!
        if (tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            return;
        }
        abortCurrentProject(bot, "no_natural_cave_in_range", true);
    }

    /**
     * Unified Subterranean Escape driven by shared Global Cave Topology Graph + Local Optical Frontiers + 3D Pathfinder:
     * 1. Global Topology Dijkstra backtrack to nearest sky-access node.
     * 2. Local/Global upward Optical Frontier exploration.
     * 3. Unified 3D Pathfinder Tier-1 Geological Frontier escalation (0.9m MINE_CEILING_PILLAR / MINE_STAIR_UP / MINE_THROUGH).
     * 4. Honest trapped_distress when all routes stall without elevation gain.
     */
    private boolean tickUnifiedSubterraneanEscape(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit,
        GazeController gaze, ChannelArbiter arbiter
    ) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos feet = bot.blockPosition();
        long now = System.currentTimeMillis();

        if (wv.isOnTrueOpenSurface(level, feet)) {
            boolean fromBlockage = escapeTriggeredByShaftBlockage;
            BlockPos blockedDeepPos = escapeBlockedUndergroundPos;
            AgentTelemetryProbe.record("AUTONOMY", "UNIFIED_ESCAPE_SUCCESS", 0L,
                "pos=" + feet.toShortString() + " blocked=" + fromBlockage);
            resetSubterraneanState();
            if (fromBlockage) {
                // Record the ACTUAL underground blockage site (never ban a 48m surface-exit circle on durability return!)
                if (blockedDeepPos != null) {
                    recentFailedCaveNodes.put(blockedDeepPos.immutable(), now + 300_000L);
                }
                caveWaypointPos = null;
                activeOreOrRockPos = null;
                if (activeProject != null && (activeProject.kind() == ProjectKind.CAVE_EXPEDITION
                    || activeProject.kind() == ProjectKind.CRAFT_TARGET)) {
                    abortCurrentProject(bot, "shaft_blocked_returned_surface", true);
                }
            }
            return false;
        }

        if (isEscapeExhaustedNow()) {
            if (++escapeRecheckTicks >= 40) {
                escapeRecheckTicks = 0;
                boolean movedUp = escapeExhaustedStartPos != null
                    && (feet.getY() >= escapeExhaustedStartPos.getY() + 2 || feet.distSqr(escapeExhaustedStartPos) >= 12.0);
                if (movedUp || wv.isOnTrueOpenSurface(level, feet)) {
                    resetSubterraneanState();
                    return false;
                }
            }
            return true;
        }

        maybePlaceCaveTorch(level, bot, gaze, arbiter);

        // Fall-aware altitude watermark: if knocked/slid >= 3 blocks down a ravine slope, re-anchor escapeBestY
        // (up to 4 times) so climbing back up registers genuine progress instead of triggering false trapped_distress!
        if (shouldReanchorEscapeBestY(feet.getY(), escapeBestY, escapeFallReanchors)) {
            escapeBestY = feet.getY();
            escapeFallReanchors++;
            escapeNoClimbTicks = 0;
            escapeStallTicks = Math.min(escapeStallTicks, 80);
        }

        // Multi-dimensional real progress: altitude climb OR converging toward exit waypoint OR upward mining!
        // Never let sideways digging at constant Y reset escapeStallTicks indefinitely!
        boolean madeProgress = false;
        if (feet.getY() > escapeBestY) {
            escapeBestY = feet.getY();
            escapeNoClimbTicks = 0;
            madeProgress = true;
        } else {
            escapeNoClimbTicks++;
        }
        if (escapeWaypointPos != null) {
            double curWpDist = bot.position().distanceTo(Vec3.atBottomCenterOf(escapeWaypointPos));
            if (curWpDist + 0.75 < escapeWaypointBestDist) {
                escapeWaypointBestDist = curWpDist;
                madeProgress = true;
            }
        }
        if (moveExec.hasRecentMiningAdvance(moveExec.getActiveMiningPos(), level.getGameTime())
            && (escapeTierCAttempts >= 1 || escapeNoClimbTicks < 180)) {
            madeProgress = true;
        }

        if (madeProgress) {
            escapeStallTicks = 0;
        } else {
            escapeStallTicks++;
        }

        // Escalate to Tier C (true 45-deg staircase + 4 cardinal headings + vertical shaft) when stalled!
        if ((escapeStallTicks > 240 || (escapeTierCAttempts == 0 && escapeNoClimbTicks > 220)) && escapeTierCAttempts < 5) {
            escapeTierCAttempts++;
            escapeStallTicks = 0;
            escapeNoClimbTicks = 0;
            escapeWaypointPos = null;
            escapeWaypointBestDist = Double.MAX_VALUE;
            escapeSupplyRockPos = null;
            Direction baseDir = pickLowestAnthropicWildernessHeading(level, bot, feet, true);
            escapeWaypointPos = buildTierCEscapeGoal(feet, baseDir, escapeTierCAttempts);
            escapeWaypointBestDist = bot.position().distanceTo(Vec3.atBottomCenterOf(escapeWaypointPos));
            escapeWaypointTicks = 360;
            AgentTelemetryProbe.record("AUTONOMY", "UNIFIED_ESCAPE_ESCALATE_TIERC", 1_000L,
                "attempt=" + escapeTierCAttempts + " pos=" + feet.toShortString() + " goal=" + escapeWaypointPos.toShortString());
        }

        if (escapeStallTicks > 480) {
            escapeToSurfaceActive = false;
            escapeExhaustedUntilMs = now + 90_000L;
            escapeExhaustedStartPos = feet.immutable();
            escapeRecheckTicks = 0;
            escapeWaypointPos = null;
            escapeSupplyRockPos = null;
            AgentTelemetryProbe.record("AUTONOMY", "UNIFIED_ESCAPE_EXHAUSTED", 0L, "pos=" + feet.toShortString());
            if (!escapeDistressSent) {
                escapeDistressSent = true;
                int pickDur = estimateEffectivePickaxeDurability(level, bot);
                int scafCount = LogicalRoleCatalog.countEffectiveScaffoldBlocks(bot.getInventory());
                BridgeServer.emitActionEvent(bot, "trapped_distress",
                    "地下脱困路径（含拓扑回溯、光学前沿与向上开路）均受阻，当前坐标 (" + feet.getX() + ", " + feet.getY() + ", " + feet.getZ()
                        + ")，自检状态: pickDur=" + pickDur + ", scaffold=" + scafCount + ", inWater=" + bot.isInWater()
                        + "；已暂停等待脱困条件改善");
            }
            return true;
        }

        // L1+L2 Emergency Pickaxe Self-Craft before Tier C upward excavation:
        // If escaping a sealed pit with 0 pickaxes AND L1/L2 carries materials (wood + stone/iron), craft a pickaxe first!
        if (escapeTierCAttempts >= 1 && bestToolTier(bot.getInventory(), PickaxeItem.class) < 1.0) {
            if (tryBootstrapToolBeforeHarvest(level, bot, PICKAXE_TIERS, PickaxeItem.class, 1.0,
                TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter)) {
                escapeStallTicks = 0;
                return true;
            }
        }

        // TERRAIN_BLOCK Self-Supply Loop during Tier C climb (respects 2x2 Log->4xPlanks DAG capacity!):
        // If we need to pillar/stair upward but carry < 4 effective scaffold blocks, harvest nearby natural rock/dirt first!
        if (escapeTierCAttempts >= 1 && LogicalRoleCatalog.countEffectiveScaffoldBlocks(bot.getInventory()) < 4) {
            if (tickSelfSupplyTerrainBlocks(level, bot, moveExec, fallMit, gaze, arbiter)) {
                escapeStallTicks = 0;
                return true;
            }
        } else {
            escapeSupplyRockPos = null;
        }

        if (escapeWaypointPos != null
            && (bot.position().distanceTo(Vec3.atBottomCenterOf(escapeWaypointPos)) <= 1.8 || --escapeWaypointTicks <= 0)) {
            if (escapeWaypointTicks <= 0) {
                wv.getTopologyGraph().markEdgeFailed(feet, escapeWaypointPos, 45_000L, now);
                moveExec.blacklistWaypoint(escapeWaypointPos, level.getGameTime() + 400L);
            }
            escapeWaypointPos = null;
            escapeWaypointBestDist = Double.MAX_VALUE;
        }

        if (escapeWaypointPos == null) {
            // Tier A: Backtrack along directed Global Cave Topology Graph to nearest remembered sky-access exit
            // (re-checked even after Tier C breaks into a known walkable cave corridor!)
            List<BlockPos> skyRoute = wv.getTopologyGraph().findRouteToNearestSkyAccess(feet, now);
            if (!skyRoute.isEmpty()) {
                BlockPos firstSkyStep = skyRoute.get(0);
                if (!moveExec.isWaypointBlacklisted(firstSkyStep, level.getGameTime())) {
                    escapeWaypointPos = firstSkyStep;
                    escapeWaypointTicks = 180;
                }
            }
            // Tier B: Explore upward local/global Optical Frontiers (preferring strictly higher cells first)
            if (escapeWaypointPos == null && escapeTierCAttempts == 0) {
                List<BlockPos> localFrontiers = wv.getVoxelGrid().extractStandableOpticalFrontiers(feet, 12, 3, true);
                for (BlockPos lf : localFrontiers) {
                    if (lf.getY() > feet.getY() && !moveExec.isWaypointBlacklisted(lf, level.getGameTime())) {
                        escapeWaypointPos = lf;
                        escapeWaypointTicks = 150;
                        break;
                    }
                }
            }
            // Tier B.5: Climb highest already-observed dry standable cell (handles illuminated staircases where unk == 0!)
            if (escapeWaypointPos == null && escapeTierCAttempts == 0) {
                BlockPos climbCell = wv.getVoxelGrid().findHighestObservedClimbCell(
                    level, feet, 12, p -> moveExec.isWaypointBlacklisted(p, level.getGameTime())
                );
                if (climbCell != null) {
                    escapeWaypointPos = climbCell;
                    escapeWaypointTicks = 160;
                }
            }
            if (escapeWaypointPos == null && escapeTierCAttempts == 0) {
                List<BlockPos> localFrontiers = wv.getVoxelGrid().extractStandableOpticalFrontiers(feet, 12, 3, true);
                if (!localFrontiers.isEmpty() && localFrontiers.get(0).getY() >= feet.getY()) {
                    escapeWaypointPos = localFrontiers.get(0);
                    escapeWaypointTicks = 150;
                }
            }
            if (escapeWaypointPos == null && escapeTierCAttempts == 0) {
                List<BlockPos> topoFrontiers = wv.getTopologyGraph().findRouteToBestFrontier(feet, now, true);
                if (!topoFrontiers.isEmpty()) {
                    escapeWaypointPos = topoFrontiers.get(0);
                    escapeWaypointTicks = 160;
                }
            }
            // Tier C: Geological Frontier Escalation via unified 0.9m 3D Pathfinder (true 45-deg slope / vertical shaft)
            if (escapeWaypointPos == null) {
                escapeTierCAttempts = Math.max(1, escapeTierCAttempts);
                Direction baseDir = pickLowestAnthropicWildernessHeading(level, bot, feet, true);
                escapeWaypointPos = buildTierCEscapeGoal(feet, baseDir, escapeTierCAttempts);
                escapeWaypointTicks = 360;
            }
            escapeWaypointBestDist = bot.position().distanceTo(Vec3.atBottomCenterOf(escapeWaypointPos));
        }

        boolean allowMut = CompatBridge.canEditClaim(bot, feet) && wv.sampleAnthropicPotential(level, feet) < 0.42;
        boolean suppressMacroPortal = escapeTierCAttempts >= 1;
        moveExec.tickNavigate(bot, escapeWaypointPos, 1.5, false, allowMut, allowMut, 0.88, true, suppressMacroPortal, fallMit, arbiter);
        return true;
    }

    /** True when falling >= 3 blocks down a ravine slope should re-anchor escapeBestY (bounded to <=4 re-anchors). */
    static boolean shouldReanchorEscapeBestY(int currentY, int escapeBestY, int reanchorCount) {
        return escapeBestY != Integer.MIN_VALUE && currentY <= escapeBestY - 3 && reanchorCount < 4;
    }

    /**
     * Rotates Tier-C upward escape headings across all 4 cardinal 45-deg staircases (dx=6, dy=6)
     * before attempting a vertical ceiling-break pillar shaft on attempt 5.
     */
    static BlockPos buildTierCEscapeGoal(BlockPos feet, @Nullable Direction baseDir, int attempt) {
        if (baseDir == null || attempt >= 5) {
            return feet.above(8);
        }
        Direction dir = switch ((Math.max(1, attempt) - 1) % 4) {
            case 1 -> baseDir.getClockWise();
            case 2 -> baseDir.getOpposite();
            case 3 -> baseDir.getCounterClockWise();
            default -> baseDir;
        };
        return feet.relative(dir, 6).above(6);
    }

    /**
     * Self-supplying TERRAIN_BLOCK replenishment when escaping underground with < 4 placeable blocks:
     * harvests adjacent visible natural stone/deepslate/dirt (Phi < 0.25, non-protected, zero X-Ray)
     * whenever carried tools can legally drop blocks.
     */
    private boolean tickSelfSupplyTerrainBlocks(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        if (escapeSupplyRockPos != null) {
            BlockState st = level.getBlockState(escapeSupplyRockPos);
            if (st.isAir() || st.getDestroySpeed(level, escapeSupplyRockPos) < 0.0f
                || bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(escapeSupplyRockPos)) > 25.0) {
                escapeSupplyRockPos = null;
                escapeSupplyStallTicks = 0;
            }
        }
        if (escapeSupplyRockPos == null) {
            BlockPos origin = bot.blockPosition();
            double bestDistSq = Double.MAX_VALUE;
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    for (int dy = 0; dy <= 2; dy++) {
                        if (dx == 0 && dz == 0 && dy == 0) continue;
                        BlockPos p = origin.offset(dx, dy, dz);
                        BlockState st = wv.getBelievedState(level, p);
                        if (st.isAir() || st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) continue;
                        if (!isNaturalCaveRock(st) && !st.is(Blocks.DIRT) && !st.is(Blocks.COARSE_DIRT)) continue;
                        if (!isExposedToDryAir(level, wv, p)) continue;
                        if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                            && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) continue;
                        if (!CompatBridge.canEditClaim(bot, p)) continue;
                        if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, p, st)) continue;
                        if (wv.sampleAnthropicPotential(level, p) >= 0.25) continue;
                        MovementPhysics.MiningOption opt = MovementPhysics.evaluateBestMiningTool(bot, level, p, st);
                        if (!opt.willDrop() || opt.mineTicks() > 65) continue;
                        double dSq = origin.distSqr(p);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            escapeSupplyRockPos = p.immutable();
                        }
                    }
                }
            }
        }
        if (escapeSupplyRockPos == null) {
            escapeSupplyStallTicks = 0;
            return false;
        }
        if (moveExec.hasRecentMiningAdvance(escapeSupplyRockPos, level.getGameTime())) {
            escapeSupplyStallTicks = 0;
        } else if (++escapeSupplyStallTicks > 65) {
            moveExec.blacklistWaypoint(escapeSupplyRockPos, level.getGameTime() + 1200L);
            escapeSupplyRockPos = null;
            escapeSupplyStallTicks = 0;
            return false;
        }
        if (!MovementExecutor.canMineFromEye(level, bot, escapeSupplyRockPos, 3.9)) {
            moveExec.tickNavigate(bot, new NavigationGoal.InteractTarget(escapeSupplyRockPos, 3.70, null),
                false, false, true, 0.88, false, fallMit, arbiter);
            return true;
        }
        moveExec.clearPathOnly();
        final BlockPos supplyPos = escapeSupplyRockPos.immutable();
        moveExec.tickProgressiveMineBlock(bot, level, gaze, supplyPos, arbiter, "escape_self_supply_block", true, true, -1, () -> {
            recordSelfHarvestSpot(supplyPos, 4.5, 36);
            pickupDropsAround(level, bot, supplyPos, 3.0);
            if (supplyPos.equals(escapeSupplyRockPos)) {
                escapeSupplyRockPos = null;
                escapeSupplyStallTicks = 0;
            }
        });
        return true;
    }

    /**
     * Executes zero-magic-number en-route marginal opportunities (e.g., roadside diamonds/iron while returning home
     * or climbing out of a cave), evicting cheapest clutter (like a bone) when bag is full and value gain is positive.
     */
    private boolean tickEnRouteMarginalOpportunity(
        ServerLevel level, AgentPlayer bot, HomesteadManager hm, double currentTaskUtility,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        long now = System.currentTimeMillis();
        opportunityBlacklist.entrySet().removeIf(e -> e.getValue() <= now);

        if (activeOpportunity != null) {
            BlockPos pos = activeOpportunity.targetPos();
            BlockState st = level.getBlockState(pos);
            if (st.isAir() || opportunityBlacklist.containsKey(pos)
                || bot.blockPosition().distSqr(pos) > 81.0
                || ++opportunityApproachTicks > 100) {
                if (opportunityApproachTicks > 100) {
                    opportunityBlacklist.put(pos.immutable(), now + 60_000L);
                }
                activeOpportunity = null;
                opportunityApproachTicks = 0;
            }
        }

        if (activeOpportunity == null) {
            if (--opportunityScanCooldown > 0) return false;
            opportunityScanCooldown = 14;
            MarginalOpportunityEvaluator.OpportunityCandidate cand = MarginalOpportunityEvaluator.findBestEnRouteOpportunity(
                level, bot, hm, currentTaskUtility, null
            );
            if (cand == null || opportunityBlacklist.containsKey(cand.targetPos())) {
                opportunityConsecutiveCount = 0;
                return false;
            }
            // MVT Vein-Cluster Continuity: never interrupt an exposed ore vein at an arbitrary 4-block cap!
            // Cap only prevents infinite non-vein chain detours (> 14 consecutive blocks in one detour burst).
            if (opportunityConsecutiveCount >= 14) {
                opportunityConsecutiveCount = 0;
                opportunityScanCooldown = 40;
                return false;
            }
            activeOpportunity = cand;
            opportunityApproachTicks = 0;
            AgentTelemetryProbe.record("AUTONOMY", "MARGINAL_OPPORTUNITY_START", 500L,
                "res=" + cand.resourceKey() + " u=" + String.format("%.2f", cand.utility())
                    + " pos=" + cand.targetPos().toShortString() + " evict=" + cand.evictSlot());
        }

        BlockPos targetPos = activeOpportunity.targetPos();
        // Competitive eviction: if full bag & cheapest evictable slot was selected (e.g. bone for diamond), drop it cleanly
        if (activeOpportunity.evictSlot() >= 0 && HomesteadManager.countEmptyMainSlots(bot.getInventory()) == 0) {
            InventoryManager.dropSlotAsEvictedTrash(bot, activeOpportunity.evictSlot());
        }

        if (!MovementExecutor.canMineFromEye(level, bot, targetPos, 3.9)) {
            moveExec.tickNavigate(bot, new NavigationGoal.InteractTarget(targetPos, 3.70, null),
                false, true, true, 0.90, true, fallMit, arbiter);
            return true;
        }
        moveExec.clearPathOnly();
        final BlockPos oppPos = targetPos.immutable();
        moveExec.tickProgressiveMineBlock(bot, level, gaze, oppPos, arbiter, "marginal_opportunity_mine", true, true, -1, () -> {
            recordSelfHarvestSpot(oppPos, 6.0, 52);
            pickupDropsAround(level, bot, oppPos, 3.2);
            opportunityConsecutiveCount++;
            opportunityScanCooldown = 4; // Quickly inspect adjacent blocks of the same ore vein!
            if (activeOpportunity != null && oppPos.equals(activeOpportunity.targetPos())) {
                activeOpportunity = null;
                opportunityApproachTicks = 0;
            }
            markProgress();
        });
        return true;
    }

    /** Minimum horizontal exclusion buffer (blocks) around own homestead anchor where mine shafts must NEVER start. */
    static final double HOMESTEAD_MINING_EXCLUSION_RADIUS = 24.0;

    static boolean isOutsideHomesteadMiningBuffer(BlockPos pos, @Nullable BlockPos homesteadAnchor) {
        if (pos == null || homesteadAnchor == null) return true;
        double dx = pos.getX() - homesteadAnchor.getX();
        double dz = pos.getZ() - homesteadAnchor.getZ();
        return (dx * dx + dz * dz) >= HOMESTEAD_MINING_EXCLUSION_RADIUS * HOMESTEAD_MINING_EXCLUSION_RADIUS;
    }

    /**
     * Opportunistically refills an empty carried BUCKET into a WATER_BUCKET whenever standing within reach
     * of an open water source block (eliminates carrying empty buckets into lava caves!).
     */
    private void maybeRefillEmptyWaterBucketNearby(
        ServerLevel level, AgentPlayer bot, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (level.dimensionType().ultraWarm() || bot.isInLava() || bot.isOnFire()) return;
        Inventory inv = bot.getInventory();
        if (TechTreePlanner.countCarried(inv, Items.WATER_BUCKET) > 0) return;
        int emptySlot = HomesteadManager.findItemInInventory(inv, s -> s.is(Items.BUCKET));
        if (emptySlot < 0) return;

        BlockPos origin = bot.blockPosition();
        BlockPos waterSrc = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -2; dy <= 1; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    var fluid = level.getFluidState(p);
                    if (!fluid.is(net.minecraft.tags.FluidTags.WATER) || !fluid.isSource()) continue;
                    double dSq = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(p));
                    if (dSq > 16.0 || dSq >= bestDistSq) continue;
                    if (!CompatBridge.canUseBucketInClaim(bot, p)) continue;
                    bestDistSq = dSq;
                    waterSrc = p.immutable();
                }
            }
        }
        if (waterSrc == null) return;

        final BlockPos targetWater = waterSrc;
        final int bucketSlot = emptySlot;
        Vec3 aim = Vec3.atCenterOf(targetWater);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 1, "refill_water_look",
            () -> gaze.trackPoint(bot, aim, 0.90f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 52, 1, "refill_water_bucket", true, () -> {
            if (!GazeController.isLookAligned(bot, aim, 28.0f)) return;
            int hot = bucketSlot < 9 ? bucketSlot : HomesteadManager.promoteToHotbar(bot.getInventory(), bucketSlot);
            if (hot < 0 || hot >= 9) return;
            bot.getInventory().selected = hot;
            if (!bot.getMainHandItem().is(Items.BUCKET)) return;
            bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
            bot.swing(InteractionHand.MAIN_HAND, true);
        });
    }

    private boolean startUnifiedGeologicalDig(ServerLevel level, AgentPlayer bot, TechTreePlanner.MineResource wanted) {
        BlockPos feet = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        boolean alreadyUnderground = wv.isSubterranean(level, feet);
        if (bot.isInWater() || bot.isInLava()) return false;
        if (!alreadyUnderground && isCaveSectorOnCooldown(feet, System.currentTimeMillis())) return false;
        // Never START a brand-new mine shaft on surface inside or right beside our own homestead!
        HomesteadManager hm = homesteadOf(bot);
        if (!alreadyUnderground && hm.hasHomestead() && !isOutsideHomesteadMiningBuffer(feet, hm.getHomesteadAnchor())) {
            return false;
        }
        if (!CompatBridge.canEditClaim(bot, feet) || wv.sampleAnthropicPotential(level, feet) >= 0.18) return false;
        if (!alreadyUnderground && level.getBlockState(feet.below()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) {
            return false;
        }
        // On surface, refuse to launch a dry staircase right on a riverbank/shoreline where adjacent sub-feet cells are open water!
        if (!alreadyUnderground) {
            for (Direction hd : Direction.Plane.HORIZONTAL) {
                BlockPos shoreProbe = feet.relative(hd).below();
                if (wv.isKnownOrOpenSky(level, shoreProbe.getX(), shoreProbe.getY(), shoreProbe.getZ())
                    && (Pathfinder.isWater(level, shoreProbe) || Pathfinder.isWater(level, shoreProbe.above()))) {
                    return false;
                }
            }
        }

        // Preserve locked shaft heading when continuing downward; never bias toward bright tunnel entrance (+sky)!
        Direction dir = (geologicalDigHeading != null && isValidGeologicalDigHeading(level, bot, feet, geologicalDigHeading, false))
            ? geologicalDigHeading
            : pickLowestAnthropicWildernessHeading(level, bot, feet, false);
        if (dir == null) return false;
        int segDepth = 4;
        geologicalDigHeading = dir;
        geologicalDigGoal = feet.relative(dir, segDepth).below(segDepth);
        geologicalDigTicks = 0;
        geologicalDigNoProgressTicks = 0;
        geologicalDigBestY = feet.getY();
        AgentTelemetryProbe.record("AUTONOMY", "UNIFIED_GEOLOGICAL_DIG_START", 0L,
            "target=" + wanted.name() + " dir=" + dir.getName() + " goal=" + geologicalDigGoal.toShortString());
        return true;
    }

    private boolean tickUnifiedGeologicalDig(
        ServerLevel level, AgentPlayer bot, TechTreePlanner.MineResource wanted,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (geologicalDigGoal == null) return false;
        BlockPos feet = bot.blockPosition();
        if (bot.isInWater() || bot.isInLava()) {
            markCaveSectorVisited(feet, System.currentTimeMillis());
            geologicalDigGoal = null;
            geologicalDigHeading = null;
            geologicalDigTicks = 0;
            geologicalDigNoProgressTicks = 0;
            return false;
        }
        int targetFloorY = wanted == TechTreePlanner.MineResource.COBBLESTONE ? 32 : 16;

        // Progress-resettable budget: total session cap 90s (1800 ticks), stall cap 11s (220 ticks) without descent/mining
        if (feet.getY() < geologicalDigBestY) {
            geologicalDigBestY = feet.getY();
            geologicalDigNoProgressTicks = 0;
            markProgress();
        } else if (moveExec.isMiningBlock()) {
            geologicalDigNoProgressTicks = Math.max(0, geologicalDigNoProgressTicks - 1);
        } else {
            geologicalDigNoProgressTicks++;
        }

        if (++geologicalDigTicks > 1800 || geologicalDigNoProgressTicks > 220 || feet.getY() <= targetFloorY) {
            if (geologicalDigNoProgressTicks > 220 && feet.getY() >= geologicalDigBestY) {
                long nowMs = System.currentTimeMillis();
                markCaveSectorVisited(feet, nowMs);
                // Exclude full 7m topological neighborhood around failed dig site so she never re-digs 2 blocks away!
                recentFailedCaveNodes.put(feet.immutable(), nowMs + CAVE_SECTOR_COOLDOWN_MS);
                if (geologicalDigGoal != null) {
                    recentFailedCaveNodes.put(geologicalDigGoal.immutable(), nowMs + CAVE_SECTOR_COOLDOWN_MS);
                }
            }
            geologicalDigGoal = null;
            geologicalDigHeading = null;
            geologicalDigTicks = 0;
            geologicalDigNoProgressTicks = 0;
            return false;
        }

        // Only break out of descending staircase if we actually reached a deep ore-bearing cavern (y <= 36)
        // with abundant optical frontiers (prevents shallow y=43..53 pockets from terminating deep mining early!).
        LocalVoxelGrid.NbvResult nbv = bot.getController().getWorldView().getLastNbv();
        if (wanted != TechTreePlanner.MineResource.COBBLESTONE && feet.getY() <= 36 && nbv.opticalFrontierCount() >= 28) {
            geologicalDigGoal = null;
            geologicalDigHeading = null;
            geologicalDigTicks = 0;
            geologicalDigNoProgressTicks = 0;
            AgentTelemetryProbe.record("AUTONOMY", "GEOLOGICAL_DIG_FOUND_CAVERN", 0L, "pos=" + feet.toShortString());
            return false;
        }

        // Seamlessly extend the staircase forward-and-down along the locked heading upon reaching current 4x4 anchor!
        if (bot.position().distanceTo(Vec3.atBottomCenterOf(geologicalDigGoal)) <= 2.2) {
            Direction dir = (geologicalDigHeading != null && isValidGeologicalDigHeading(level, bot, feet, geologicalDigHeading, false))
                ? geologicalDigHeading
                : pickLowestAnthropicWildernessHeading(level, bot, feet, false);
            if (dir == null) {
                geologicalDigGoal = null;
                geologicalDigHeading = null;
                return false;
            }
            geologicalDigHeading = dir;
            geologicalDigGoal = feet.relative(dir, 4).below(4);
            geologicalDigNoProgressTicks = 0;
            markProgress();
        }

        moveExec.tickNavigate(bot, geologicalDigGoal, 1.8, false, true, true, 0.88, true, fallMit, arbiter);
        return true;
    }

    private static boolean isValidGeologicalDigHeading(
        ServerLevel level, AgentPlayer bot, BlockPos origin, Direction d, boolean upward
    ) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos probe = origin.relative(d, 3);
        HomesteadManager hm = bot.getController().getHomesteadManager();
        if (hm.hasHomestead() && hm.getHomesteadAnchor() != null) {
            BlockPos anchor = hm.getHomesteadAnchor();
            if (!isOutsideHomesteadMiningBuffer(probe, anchor)
                && probe.distSqr(anchor) < origin.distSqr(anchor)) {
                return false; // Never dig a shaft heading INTO own homestead buffer!
            }
        }
        if (!CompatBridge.canEditClaim(bot, probe)) return false;
        if (wv.sampleAnthropicPotential(level, probe) >= 0.42) return false;
        // Inspect the ACTUAL staircase corridor along the intended vertical direction (strictly Zero X-Ray):
        // upward escape inspects horiz.above(step) so cavern-floor water underfoot NEVER vetoes upward digging!
        for (int step = 1; step <= 4; step++) {
            BlockPos horiz = origin.relative(d, step);
            BlockPos[] checks;
            if (upward) {
                BlockPos upStair = horiz.above(step);
                checks = new BlockPos[]{upStair.below(), upStair, upStair.above()};
            } else {
                BlockPos stair = horiz.below(step);
                checks = new BlockPos[]{horiz, horiz.below(), stair.above(), stair, stair.below()};
            }
            for (BlockPos cp : checks) {
                if (wv.isKnownOrOpenSky(level, cp.getX(), cp.getY(), cp.getZ())
                    && (Pathfinder.isWater(level, cp) || Pathfinder.isHazard(level, cp))) {
                    return false;
                }
            }
        }
        return true;
    }

    @Nullable
    static Direction pickLowestAnthropicWildernessHeading(
        ServerLevel level, AgentPlayer bot, BlockPos origin, boolean preferOpenSky
    ) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        Direction best = null;
        double bestScore = -1e9;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (!isValidGeologicalDigHeading(level, bot, origin, d, preferOpenSky)) continue;
            BlockPos probe = origin.relative(d, 3);
            double phi = wv.sampleAnthropicPotential(level, probe);
            int sky = preferOpenSky ? level.getBrightness(LightLayer.SKY, origin.relative(d).above()) : 0;
            double sc = computeHeadingScore(phi, sky, preferOpenSky);
            if (sc > bestScore) {
                bestScore = sc;
                best = d;
            }
        }
        return best;
    }

    /** Pure-math heading scorer: rewards open sky ONLY during upward escape, never during downward shaft digging. */
    static double computeHeadingScore(double anthropicPhi, int skyLight, boolean preferOpenSky) {
        return 10.0 - anthropicPhi * 25.0 + (preferOpenSky ? skyLight * 0.5 : 0.0);
    }

    private void maybePlaceCaveTorch(ServerLevel level, AgentPlayer bot, GazeController gaze, ChannelArbiter arbiter) {
        BlockPos feet = bot.blockPosition();
        if (level.canSeeSky(feet)) return;
        int sky = level.getBrightness(LightLayer.SKY, feet);
        int blk = level.getBrightness(LightLayer.BLOCK, feet);
        if (Math.max(sky, blk) >= 5) return;
        if (lastPlacedCaveTorchPos != null && lastPlacedCaveTorchPos.distSqr(feet) < 49.0) return;

        Inventory inv = bot.getInventory();
        int tSlot = HomesteadManager.findItemInInventory(inv, s -> s.is(Items.TORCH));
        if (tSlot < 0) return;
        if (!level.getBlockState(feet).isAir()
            || !level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
            || !CompatBridge.canEditClaim(bot, feet)) {
            return;
        }
        BlockPos floor = feet.below().immutable();
        BlockPos target = feet.immutable();
        Vec3 hitVec = Vec3.atCenterOf(floor).add(0.0, 0.5, 0.0);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 54, 1, "cave_torch_look",
            () -> gaze.trackPoint(bot, hitVec, 1.10f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 54, 1, "cave_torch_place", true, () -> {
            if (!GazeController.isLookAligned(bot, hitVec, 34.0f)) return;
            int hot = HomesteadManager.promoteToHotbar(inv, tSlot);
            inv.selected = hot;
            ItemStack st = inv.getItem(hot);
            if (!st.is(Items.TORCH)) return;
            var hit = new net.minecraft.world.phys.BlockHitResult(hitVec, Direction.UP, floor, false);
            var res = bot.gameMode.useItemOn(bot, level, st, InteractionHand.MAIN_HAND, hit);
            if (res.consumesAction() && level.getBlockState(target).getBlock() instanceof net.minecraft.world.level.block.TorchBlock) {
                EphemeralBlockTracker.markSelfPlaced(level, target);
                bot.getController().getWorldView().onObservedBlockMutated(level, target);
                bot.swing(InteractionHand.MAIN_HAND, true);
                lastPlacedCaveTorchPos = target;
                AgentTelemetryProbe.record("AUTONOMY", "CAVE_PLACE_TORCH", 1_000L, "pos=" + target.toShortString());
            }
        });
    }

    @Nullable
    private BlockPos findExposedNaturalResource(
        ServerLevel level, AgentPlayer bot, TechTreePlanner.MineResource wanted, int radius
    ) {
        return WildResourceGatherer.findExposedNaturalResource(level, bot, homesteadOf(bot), wanted, radius);
    }

    @Nullable
    private BlockPos findNaturalCaveWaypoint(ServerLevel level, AgentPlayer bot, int radius) {
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        long nowMs = System.currentTimeMillis();
        recentCaveWaypoints.entrySet().removeIf(e -> e.getValue() <= nowMs);
        BlockPos best = null;
        double bestScore = -1e9;

        for (int i = 0; i < 40; i++) {
            int dx = bot.getRandom().nextInt(radius * 2 + 1) - radius;
            int dz = bot.getRandom().nextInt(radius * 2 + 1) - radius;
            if (dx * dx + dz * dz < 25) continue;
            for (int dy = 2; dy >= -14; dy -= 2) {
                BlockPos p = origin.offset(dx, dy, dz);
                if (!level.hasChunkAt(p)) continue;
                if (isCaveNodeExcluded(p, nowMs)) continue;
                // Strictly require SubjectiveWorldView known sector or direct visual line (NO X-Ray to unseen y=50 caves!)
                if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                    && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                    continue;
                }
                if (!Pathfinder.isStandable(level, p, false) || Pathfinder.isHazard(level, p) || Pathfinder.isWater(level, wv, p)) {
                    continue;
                }
                // Do not mistake artificial underwater ladder shafts / airlocks for natural caves!
                if (Pathfinder.isClimbable(level, wv, p)
                    || Pathfinder.isWater(level, wv, p.above())
                    || Pathfinder.isWater(level, wv, p.above(2))) {
                    continue;
                }
                if (level.canSeeSky(p)) continue; // Must be under a rock roof / overhang!
                int sky = level.getBrightness(LightLayer.SKY, p);
                if (sky > 9) continue;
                BlockState floor = wv.getBelievedState(level, p.below());
                if (!isNaturalCaveRock(floor)) continue;
                if (!CompatBridge.canStayInClaim(bot, p) || wv.sampleAnthropicPotential(level, p) >= 0.20) continue;

                double novelty = wv.sectorStaleness(p.getX(), p.getY(), p.getZ(), System.currentTimeMillis());
                double depthGain = Math.max(-4.0, origin.getY() - p.getY());
                double score = novelty * 10.0 + depthGain * 0.8 - sky * 0.5;
                if (score > bestScore) {
                    bestScore = score;
                    best = p.immutable();
                }
            }
        }
        return best;
    }

    private static boolean isExposedToDryAir(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        return WildResourceGatherer.isExposedToDryAir(level, wv, pos);
    }

    private static boolean matchesMineResource(BlockState st, TechTreePlanner.MineResource wanted) {
        return WildResourceGatherer.matchesMineResource(st, wanted);
    }

    private static boolean isDiamondOre(BlockState st) { return WildResourceGatherer.isDiamondOre(st); }
    private static boolean isNaturalCaveRock(BlockState st) { return WildResourceGatherer.isNaturalCaveRock(st); }

    private void tickGatherString(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        wildGatherer.tickGatherString(this, level, bot, homesteadOf(bot), fishingSession, moveExec, fallMit, gaze, arbiter);
    }

    private void tickGatherFlint(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        wildGatherer.tickGatherFlint(this, level, bot, homesteadOf(bot), SHOVEL_TIERS, moveExec, fallMit, gaze, arbiter);
    }

    private void tickGatherFeather(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        wildGatherer.tickGatherFeather(this, level, bot, moveExec, fallMit, gaze, arbiter);
    }

    private void tickGatherLeather(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        wildGatherer.tickGatherLeather(this, level, bot, moveExec, fallMit, gaze, arbiter);
    }

    private void tickLeisureFishing(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        fishingSession.tick(new ExecutionSession.SessionContext(level, bot, moveExec, fallMit, gaze, arbiter));
    }

    private void tickHumaneSheepShearing(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        wildGatherer.tickHumaneSheepShearing(this, level, bot, moveExec, fallMit, gaze, arbiter);
    }

    private void tickEstablishHomestead(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        homesteadProjectRunner.tickEstablishHomestead(this, level, bot, homesteadOf(bot), moveExec, fallMit, arbiter);
    }

    private void tickUpgradeHomestead(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        homesteadProjectRunner.tickUpgradeHomestead(this, level, bot, homesteadOf(bot), moveExec, fallMit, arbiter);
    }

    private void tickStoreSurplusL3(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        homesteadProjectRunner.tickStoreSurplusL3(this, level, bot, homesteadOf(bot), moveExec, fallMit, arbiter);
    }

    private void tickSleepAtHomestead(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        sleepSession.tick(new ExecutionSession.SessionContext(
            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
        ));
    }

    private void emitIdleReflectionToBrain(AgentPlayer bot, List<FrontierOption> options) {
        FrontierValuationService.emitIdleReflectionToBrain(bot, homesteadOf(bot), options);
    }

    /** Single invariant sub-state reset invoked on EVERY project start, completion, and abort (eliminates zombie locks!). */
    private void resetProjectSubStates() {
        // RAII tree-felling finalizer: if a trunk was already chopped, run leaf-clear + sapling replant teardown
        // instead of abandoning a half-cleared tree without replanting!
        if (treeSession.needsFinalizerTeardown()) {
            treeSession.enterFinalizerTeardown();
        } else {
            resetTreeHarvestSession();
        }
        wildernessRoamPos = null;
        wildernessRoamHops = 0;
        activeOreOrRockPos = null;
        oreApproachBestDist = Double.MAX_VALUE;
        oreApproachNoProgressTicks = 0;
        caveWaypointPos = null;
        caveWaypointTimeout = 0;
        caveWaypointBestDist = Double.MAX_VALUE;
        caveWaypointStagnantTicks = 0;
        geologicalDigGoal = null;
        geologicalDigHeading = null;
        geologicalDigTicks = 0;
        geologicalDigNoProgressTicks = 0;
        geologicalDigBestY = Integer.MAX_VALUE;
        workstationExecutor.reset();
        withdrawNavTarget = null;
        withdrawNavBestDist = Double.MAX_VALUE;
        wildGatherer.reset();
        for (ExecutionSession s : registeredSessions) {
            if (s == treeSession && treeSession.needsFinalizerTeardown()) continue;
            s.onCancel(null);
        }
    }

    private void startProject(AgentPlayer bot, FrontierOption opt, String source) {
        if (activeProjectScopeId != null) {
            EphemeralBlockTracker.releaseScope(activeProjectScopeId);
        }
        activeProject = opt;
        activeProjectScopeId = "project:" + opt.id() + ":" + (++projectScopeSeq);
        projectStartedAtMs = System.currentTimeMillis();
        lastProgressAtMs = projectStartedAtMs;
        projectNoProgressActiveTicks = 0;
        resetProjectSubStates();
        AgentTelemetryProbe.record("AUTONOMY", "PROJECT_START", 0L,
            "id=" + opt.id() + " u=" + String.format("%.2f", opt.utility()) + " src=" + source);
    }

    void completeCurrentProject(AgentPlayer bot, double satiationDelta) {
        if (activeProject == null) return;
        String id = activeProject.id();
        satiationMap.merge(id, satiationDelta, Double::sum);
        AgentTelemetryProbe.record("AUTONOMY", "PROJECT_DONE", 0L, "id=" + id);
        if (activeProjectScopeId != null) {
            EphemeralBlockTracker.releaseScope(activeProjectScopeId);
            activeProjectScopeId = null;
        }
        activeProject = null;
        resetProjectSubStates();
        cachedFrontier = List.of();
        frontierEvalCooldown = 10;
        calmIdleTicks = 30;
    }

    @Nullable private String lastProjectAbortSummary = null;
    private long lastProjectAbortMs = 0L;
    private long cachedFrontierBuiltMs = 0L;

    @Nullable
    public String getRecentProjectAbort(long nowMs) {
        if (lastProjectAbortSummary == null || nowMs - lastProjectAbortMs > 60_000L) return null;
        return lastProjectAbortSummary;
    }

    static long computeProjectAbortCooldownMs(String reason) {
        if (reason != null && (reason.contains("cannot_place_furnace") || reason.contains("crafting_table_no_valid_site"))) {
            return 20_000L; // Short 20s retry cooldown on steep-slope site failures instead of 240s lockout!
        }
        return 4 * 60_000L;
    }

    void abortCurrentProject(AgentPlayer bot, String reason, boolean applyCooldown) {
        if (activeProject == null) return;
        String id = activeProject.id();
        long nowMs = System.currentTimeMillis();
        if (applyCooldown) {
            projectCooldownUntilMs.put(id, nowMs + computeProjectAbortCooldownMs(reason));
        }
        lastProjectAbortSummary = id + " (" + reason + ")";
        lastProjectAbortMs = nowMs;
        AgentTelemetryProbe.record("AUTONOMY", "PROJECT_ABORT", 500L, "id=" + id + " reason=" + reason);
        if (bot.fishing != null) {
            bot.fishing.discard();
        }
        if (activeProjectScopeId != null) {
            EphemeralBlockTracker.releaseScope(activeProjectScopeId);
            activeProjectScopeId = null;
        }
        activeProject = null;
        resetProjectSubStates();
        // CRITICAL: Immediately invalidate stale cachedFrontier so cooled-down project is NEVER re-picked!
        cachedFrontier = List.of();
        frontierEvalCooldown = 10;
    }

    void markProgress() {
        lastProgressAtMs = System.currentTimeMillis();
        projectNoProgressActiveTicks = 0;
    }

    void setStepActionCooldown(int ticks) {
        this.stepActionCooldown = ticks;
    }

    static int countTotalPickaxeDurability(Inventory inv) {
        return FrontierValuationService.countTotalPickaxeDurability(inv);
    }

    private int estimateEffectivePickaxeDurability(ServerLevel level, AgentPlayer bot) {
        return FrontierValuationService.estimateEffectivePickaxeDurability(level, bot);
    }

    /**
     * Continuous subterranean extraction return pressure in [0, 1] coupling remaining pickaxe durability with depth:
     * escaping depth {@code d} via a 2-block-tall 45° staircase costs ~{@code 2.2 * d + 10} durability.
     * Pressure rises smoothly from 0 (reserveRatio >= 1.0) to 1.0 (reserveRatio <= 0.45), driving proactive return
     * to surface BEFORE the final pickaxe shatters underground!
     */
    static double computeSubterraneanExtractionReturnPressure(int effectivePickaxeDurability, int depthBelowSurface) {
        if (depthBelowSurface <= 2) return 0.0;
        double requiredEscapeDurability = Math.max(8.0, 2.2 * depthBelowSurface + 10.0);
        double reserveRatio = Math.max(0, effectivePickaxeDurability) / requiredEscapeDurability;
        return UtilityCurves.clamp01((1.0 - reserveRatio) / 0.55);
    }

    /**
     * Generalized Topology-Coupled & Deepslate-Aware Extraction Return Pressure in [0, 1]:
     * - Applies deepslate tortuosity multiplier {@code eta(y) = 1 + 0.35 * logistic(-y, 0, 0.12)} when y < 0;
     * - When a known walkable homing route exists in {@link CaveTopologyGraph} ({@code homingMutationDurability < inf}),
     *   caps required escape durability by {@code min(staircaseDur, homingMutationDurability + 14.0)} so open
     *   natural caves never trigger premature staircase-reserve panic!
     */
    static double computeSubterraneanExtractionReturnPressure(
        int effectivePickaxeDurability, int depthBelowSurface, int currentY, double homingMutationDurability
    ) {
        return computeSubterraneanExtractionReturnPressure(
            effectivePickaxeDurability, depthBelowSurface, currentY, homingMutationDurability, 0.0
        );
    }

    /**
     * Generalized Topology-Coupled, Deepslate-Aware & Open-Cavern Extraction Return Pressure in [0, 1]:
     * - Applies deepslate tortuosity multiplier {@code eta(y) = 1 + 0.35 * logistic(-y, 0, 0.12)} when y < 0;
     * - When a known walkable homing route exists ({@code homingMutationDurability < inf}), caps required
     *   escape durability by {@code min(staircaseDur, homingMutationDurability + 14.0)};
     * - When topology is cold-started ({@code homingMutationDurability = inf}) inside a wide open natural cavern
     *   ({@code openCavernPrior in [0, 1]}), continuously discounts the blind solid-rock staircase assumption
     *   by {@code 1 - 0.65 * openCavernPrior} (cramped sealed tunnels with prior=0 keep full 1.0 safety reserve!).
     */
    static double computeSubterraneanExtractionReturnPressure(
        int effectivePickaxeDurability, int depthBelowSurface, int currentY,
        double homingMutationDurability, double openCavernPrior
    ) {
        if (depthBelowSurface <= 2) return 0.0;
        double deepslateTortuosity = 1.0 + 0.35 * UtilityCurves.logistic(-currentY, 0.0, 0.12);
        double staircaseDur = Math.max(8.0, (2.2 * depthBelowSurface + 10.0) * deepslateTortuosity);
        double requiredEscapeDur;
        if (Double.isFinite(homingMutationDurability)) {
            requiredEscapeDur = Math.min(staircaseDur, Math.max(12.0, homingMutationDurability + 14.0));
        } else {
            double solidRockFactor = 1.0 - 0.65 * UtilityCurves.clamp01(openCavernPrior);
            requiredEscapeDur = Math.max(18.0, staircaseDur * solidRockFactor);
        }
        double reserveRatio = Math.max(0, effectivePickaxeDurability) / requiredEscapeDur;
        return UtilityCurves.clamp01((1.0 - reserveRatio) / 0.55);
    }

    private void navigateTowardGoalWithProgress(
        AgentPlayer bot, MovementExecutor moveExec, BlockPos navGoal,
        double arriveDist, boolean sprint, boolean allowPlace, boolean allowMine,
        double returnProb, boolean allowParkour, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        navigateTowardGoalWithProgress(
            bot, moveExec, NavigationGoal.fromLegacy(navGoal, arriveDist),
            sprint, allowPlace, allowMine, returnProb, allowParkour, fallMit, arbiter
        );
    }

    static double computeEffectiveCaveMiningDemand(double baseKitDemand, double caveScalePrior) {
        return FrontierValuationService.computeEffectiveCaveMiningDemand(baseKitDemand, caveScalePrior);
    }

    static int computeCaveExpeditionIronTarget(double caveScalePrior) {
        return FrontierValuationService.computeCaveExpeditionIronTarget(caveScalePrior);
    }

    static double computeCommuteDiscountFactor(double commuteFriction) {
        return FrontierValuationService.computeCommuteDiscountFactor(commuteFriction);
    }

    void navigateTowardGoalWithProgress(
        AgentPlayer bot, MovementExecutor moveExec, NavigationGoal navGoal,
        boolean sprint, boolean allowPlace, boolean allowMine,
        double returnProb, boolean allowParkour, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        BlockPos anchor = navGoal.anchorPos();
        double preDist = bot.position().distanceTo(Vec3.atBottomCenterOf(anchor));
        if (withdrawNavTarget == null || !withdrawNavTarget.equals(anchor)) {
            withdrawNavTarget = anchor.immutable();
            withdrawNavBestDist = preDist;
        }
        boolean effectiveSprint = sprint || (preDist > 10.0 && bot.getFoodData().getFoodLevel() >= 10 && !bot.isInWater());
        moveExec.tickNavigate(bot, navGoal, effectiveSprint, allowPlace, allowMine, returnProb, allowParkour, fallMit, arbiter);
        double curDist = bot.position().distanceTo(Vec3.atBottomCenterOf(anchor));
        if (curDist + 0.80 < withdrawNavBestDist) {
            withdrawNavBestDist = curDist;
            markProgress();
        }
    }

    static long packCaveSector4(BlockPos pos) {
        long sx = ((long) (pos.getX() >> 2)) & 0x1FFFFFL;
        long sy = ((long) (pos.getY() >> 2)) & 0x1FFFFFL;
        long sz = ((long) (pos.getZ() >> 2)) & 0x1FFFFFL;
        return (sx << 42) | (sy << 21) | sz;
    }

    void markCaveSectorVisited(BlockPos pos, long nowMs) {
        if (recentCaveWaypoints.size() > 128) {
            recentCaveWaypoints.entrySet().removeIf(e -> e.getValue() <= nowMs);
        }
        recentCaveWaypoints.put(packCaveSector4(pos), nowMs + CAVE_SECTOR_COOLDOWN_MS);
    }

    boolean isCaveSectorOnCooldown(BlockPos pos, long nowMs) {
        Long until = recentCaveWaypoints.get(packCaveSector4(pos));
        return until != null && until > nowMs;
    }

    private void recordPendingHarvestAttribution(ServerLevel level, BlockPos pos, BlockState brokenState, int prevItemTotal) {
        if (brokenState == null || brokenState.isAir()) return;
        String blockId = BuiltInRegistries.BLOCK.getKey(brokenState.getBlock()).getPath();
        long tick = level.getGameTime();
        while (pendingHarvestAttributions.size() >= 8) {
            pendingHarvestAttributions.pollFirst();
        }
        pendingHarvestAttributions.addLast(new PendingHarvestAttribution(
            pos.immutable(), blockId, prevItemTotal, tick, tick + 26L
        ));
    }

    /**
     * Purely physical, zero-X-ray harvest-poaching attribution:
     * When Deepseek breaks a resource block and within ~1.3s (1) her own inventory did NOT gain items,
     * (2) drops around the harvest spot vanished, and (3) a currently visible real player is standing
     * inside pickup radius (<=3.0m), attributes the poached harvest to that player's SocialState and
     * notifies System 2 Brain so she reacts naturally instead of denying obvious theft!
     */
    private void tickVerifyPendingHarvestAttributions(ServerLevel level, AgentPlayer bot) {
        if (pendingHarvestAttributions.isEmpty()) return;
        long tick = level.getGameTime();
        long nowMs = System.currentTimeMillis();
        int curItemTotal = countTotalInventoryItems(bot.getInventory());
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();

        Iterator<PendingHarvestAttribution> it = pendingHarvestAttributions.iterator();
        while (it.hasNext()) {
            PendingHarvestAttribution attr = it.next();
            if (curItemTotal > attr.prevItemTotal()) {
                it.remove();
                continue;
            }
            if (tick < attr.createdTick() + 12L) continue;
            Vec3 center = Vec3.atCenterOf(attr.pos());
            boolean dropStillPresent = !level.getEntitiesOfClass(
                ItemEntity.class, new AABB(attr.pos()).inflate(2.8), ItemEntity::isAlive
            ).isEmpty();
            if (dropStillPresent && tick < attr.expireTick()) continue;

            if (!dropStillPresent) {
                TacticalBlackboard.EntityBelief poacher = tbb.findVisiblePlayerNearHarvest(center, 3.0);
                if (poacher != null) {
                    poacher.social.recordObservedPoach(attr.blockId(), nowMs);
                    AgentTelemetryProbe.record("SOCIAL", "HARVEST_POACHED", 1_000L,
                        "player=" + poacher.name + " block=" + attr.blockId() + " count=" + poacher.social.observedPoachCount);
                    if (poacher.social.isActivePoacher() && nowMs - poacher.social.lastSocialCueEmitMs >= 25_000L) {
                        poacher.social.lastSocialCueEmitMs = nowMs;
                        BridgeServer.emitActionEvent(bot, "harvest_poach",
                            String.format("玩家 %s 站在你刚挖的 %s 旁直接捡走了你挖出的掉落物（已观察到 %d 次），已停止继续在此处白打工",
                                poacher.name, attr.blockId(), poacher.social.observedPoachCount));
                    }
                }
            }
            if (!dropStillPresent || tick >= attr.expireTick()) {
                it.remove();
            }
        }
    }

    private static int countTotalInventoryItems(Inventory inv) {
        int sum = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) sum += st.getCount();
        }
        return sum;
    }

    private void tickTimersAndSatiation() {
        long now = System.currentTimeMillis();
        long dt = now - lastSatiationDecayMs;
        if (dt < 10_000L) return;
        lastSatiationDecayMs = now;
        double factor = Math.pow(0.5, dt / SATIATION_HALF_LIFE_MS);
        satiationMap.replaceAll((k, v) -> v * factor < 0.01 ? 0.0 : v * factor);
        projectCooldownUntilMs.entrySet().removeIf(e -> e.getValue() <= now);
    }

    private static int countSmeltableIronCarried(Inventory inv) {
        return FrontierValuationService.countSmeltableIronCarried(inv);
    }

    private static int totalKnownIronEquivalent(HomesteadManager hm, Inventory inv) {
        return FrontierValuationService.totalKnownIronEquivalent(hm, inv);
    }

    private static double bestToolTier(Inventory inv, Class<?> itemClass) {
        return FrontierValuationService.bestToolTier(inv, itemClass);
    }

    @Nullable
    static BlockPos findAdjacentWorkstationSpot(ServerLevel level, AgentPlayer bot) {
        return WorkstationCraftSmeltExecutor.findAdjacentWorkstationSpot(level, bot);
    }

    boolean isCaveNodeExcluded(BlockPos pos, long nowMs) {
        if (isCaveSectorOnCooldown(pos, nowMs)) return true;
        for (var e : recentFailedCaveNodes.entrySet()) {
            if (e.getValue() > nowMs && e.getKey().distSqr(pos) <= 49.0) { // 7.0m topological exclusion radius
                return true;
            }
        }
        return false;
    }

    @Nullable
    BlockPos findEmptyOrOwnedNearbyFurnace(ServerLevel level, AgentPlayer bot, int r) {
        return homesteadOf(bot).getBeliefStore().findUsableWorkstation(
            level, bot, WorldBeliefStore.WorkstationKind.FURNACE_ANY, r, workstationExecutor.getActiveSmeltFurnacePos()
        );
    }

    static void pickupDropsAroundPublic(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        WildResourceGatherer.pickupDropsAround(level, bot, center, r);
    }

    private static void pickupDropsAround(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        WildResourceGatherer.pickupDropsAround(level, bot, center, r);
    }

    private static void pickupDropsAroundWithEviction(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        WildResourceGatherer.pickupDropsAroundWithEviction(level, bot, center, r);
    }

    private static Item matchingSaplingForLog(Block logBlock) {
        return WildResourceGatherer.matchingSaplingForLog(logBlock);
    }

    private static int findSaplingSlot(Inventory inv, @Nullable Item preferred) {
        return WildResourceGatherer.findSaplingSlot(inv, preferred);
    }
}
