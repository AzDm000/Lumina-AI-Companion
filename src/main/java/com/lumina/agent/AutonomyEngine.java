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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
    private static final long PROJECT_STALL_TIMEOUT_MS = 48_000L;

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

    @Nullable private BlockPos gravelReminePos = null;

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
    private int stepActionCooldown = 0;

    // Atomic Sustainable Tree-Felling State Machine (never leaves floating trunks or uncollected wood!)
    private enum TreeHarvestPhase {
        NONE,
        CHOP_TRUNK,
        CLEAR_LEAVES_FOR_SAPLING,
        COLLECT_DROPS,
        REPLANT_SAPLING
    }
    private TreeHarvestPhase treePhase = TreeHarvestPhase.NONE;
    @Nullable private BlockPos treeSoilPos = null;
    @Nullable private BlockPos activeTreeBlockPos = null;
    @Nullable private Item treeSaplingItem = null;
    private int treeLeavesBroken = 0;
    private int treeDropsSweepTicks = 0;
    private int treeSessionTicks = 0;
    private int treeReachStallTicks = 0;
    private double treeApproachBestDist = Double.MAX_VALUE;
    private int treeApproachNoProgressTicks = 0;
    @Nullable private BlockPos wildernessRoamPos = null;
    private int wildernessRoamTimeout = 0;
    private int wildernessRoamHops = 0;

    // Natural Cave Exploration, Geological Prior & 5-Level Subterranean Escape Sub-State
    private final SubterraneanNavigator subNav = new SubterraneanNavigator();
    private final Map<BlockPos, Long> failedTreeCooldowns = new HashMap<>();
    private final Map<BlockPos, Long> abandonedShaftRegions = new HashMap<>();
    @Nullable private BlockPos activeOreOrRockPos = null;
    private double oreApproachBestDist = Double.MAX_VALUE;
    private int oreApproachNoProgressTicks = 0;
    @Nullable private BlockPos caveWaypointPos = null;
    private int caveWaypointTimeout = 0;
    @Nullable private BlockPos lastPlacedCaveTorchPos = null;

    // Furnace Smelting Sub-State (zero wallhack: local ledger of inspected player-occupied furnaces)
    @Nullable private BlockPos activeSmeltFurnacePos = null;
    private final Map<BlockPos, Long> knownOccupiedFurnaces = new HashMap<>();

    // Homestead suburban return waypoint when currently exploring far from primary Home
    @Nullable private BlockPos homesteadReturnTarget = null;
    private double homesteadReturnBestDist = Double.MAX_VALUE;
    private int homesteadReturnNoProgressTicks = 0;

    public void onMiningIntrusionDetected(AgentPlayer bot, BlockPos breachedPos) {
        subNav.onMiningIntrusionAt(bot, breachedPos);
        if (activeOreOrRockPos != null && activeOreOrRockPos.distSqr(breachedPos) <= 16.0) {
            activeOreOrRockPos = null;
        }
    }

    // Self-Harvest Loot Collection State (prevents walking away before 10-tick pickupDelay expires!)
    @Nullable private BlockPos recentSelfHarvestPos = null;
    private long recentSelfHarvestAtMs = 0L;
    private int pendingLootSweepTicks = 0;
    private double pendingLootSweepRadius = 6.5;

    // Cached open-water probe to avoid scanning every 2s in evaluateFrontier
    private record FishingSpotPair(BlockPos shore, BlockPos water, double score) {}
    @Nullable private FishingSpotPair cachedFishingSpot = null;
    private long cachedOpenWaterAtMs = 0L;

    // Open-Water Physics Fishing Sub-State (purely visual/physical bobber dip + PerceptionQueue, zero reflection!)
    @Nullable private BlockPos fishingShorePos = null;
    @Nullable private BlockPos fishingWaterPos = null;
    private int fishingHookAgeTicks = 0;
    private int fishCaughtThisSession = 0;
    private int fishingRecastCooldown = 0;
    private int fishingConsecutiveDryMisses = 0;
    private boolean fishingBiteQueuedThisDip = false;

    // Bed Sleep Sub-State
    private int sleepingTicks = 0;
    private long lastNightSleepAttemptDay = -1L;

    public void onInterruptedByPriority() {
        calmIdleTicks = 0;
        fishingBiteQueuedThisDip = false;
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

    private void recordSelfHarvestSpot(BlockPos pos) {
        recordSelfHarvestSpot(pos, 6.5, 42);
    }

    private void recordSelfHarvestSpot(BlockPos pos, double radius, int sweepTicks) {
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
        cachedFrontier = evaluateFrontier(level, bot);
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
        if (projectId.toLowerCase().contains("home") || projectId.toLowerCase().contains("camp") || projectId.toLowerCase().contains("base")) {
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

        // Relocation (only when explicitly ordered by System 2 or admin) uses continuous UtilityCurves priority
        if (hm.isRelocating()) {
            return UtilityCurves.clamp01(0.48 + 0.06 * UtilityCurves.clamp01(hm.getSiteInsecurity()));
        }

        // Wake up cleanly if sleeping during daytime or threat
        if (bot.isSleeping()) {
            return 0.48;
        }

        // Level 4 Honest Entrapment Wait: hold safe ground quietly until rescued instead of spinning projects!
        if (subNav.isEscapeExhausted()) {
            return 0.43;
        }

        // Active subterranean escape or geological staircase excavation keeps calm priority momentum
        if (subNav.isBusy() && !hasExplicitCompanionFollow) {
            return 0.47;
        }

        // Do not run off on solo cave expeditions while actively bound to a human follow command!
        if (hasExplicitCompanionFollow) {
            calmIdleTicks = 0;
            return 0.0;
        }

        calmIdleTicks++;

        if (--frontierEvalCooldown <= 0) {
            frontierEvalCooldown = 40;
            cachedFrontier = evaluateFrontier(level, bot);
        }

        long now = System.currentTimeMillis();
        if (activeProject != null) {
            if (now - lastProgressAtMs > PROJECT_STALL_TIMEOUT_MS) {
                abortCurrentProject(bot, "stalled_timeout", true);
                return 0.0;
            }
            // Keep smooth hysteresis momentum (0.42~0.49) below combat (0.74+) & explicit goto (0.56), above soft wander!
            return Math.max(0.41, Math.min(0.50, activeProject.utility() + 0.05));
        }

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
        return Math.max(0.40, Math.min(0.49, top.utility() + 0.04));
    }

    public void tickActiveAutonomy(
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        ServerLevel level = bot.serverLevel();

        // 1. Relocation state machine overrides standard idle projects
        HomesteadManager hm = homesteadOf(bot);
        if (hm.isRelocating()) {
            hm.tickRelocation(bot, moveExec, fallMit, arbiter);
            return;
        }

        // 1b. Subterranean 5-Level Escape (vertical pit / all-around-lava fallback) takes priority over surface projects
        if (subNav.getMode() == SubterraneanNavigator.Mode.ESCAPE_TO_SURFACE) {
            if (subNav.tickEscapeToSurface(level, bot, moveExec, fallMit, gaze, arbiter)) {
                if (!subNav.isEscapeExhausted()) markProgress();
                return;
            }
            if (subNav.consumeEscapeFinishedFromExcavation()) {
                // Record the abandoned shaft exit for 5 minutes and finish/cooldown this mining attempt
                // so she NEVER immediately plunges back down the exact same dead-end tunnel!
                abandonedShaftRegions.put(bot.blockPosition().immutable(), System.currentTimeMillis() + 300_000L);
                caveWaypointPos = null;
                activeOreOrRockPos = null;
                if (activeProject != null && (activeProject.kind() == ProjectKind.CAVE_EXPEDITION
                    || activeProject.kind() == ProjectKind.CRAFT_TARGET)) {
                    abortCurrentProject(bot, "shaft_blocked_returned_surface", true);
                    return;
                }
            }
        }

        // 2. Atomic tree-felling lifecycle: finish trunk -> clear canopy leaves for sapling -> collect drops -> replant!
        if (treePhase != TreeHarvestPhase.NONE) {
            if (tickTreeHarvestSession(level, bot, moveExec, fallMit, gaze, arbiter)) return;
        }

        // 3. Always collect our own freshly dropped harvest loot (ores/fish/wool) before moving on!
        if (pendingLootSweepTicks > 0 && recentSelfHarvestPos != null) {
            if (tickCollectOwnHarvestDrops(level, bot, moveExec, fallMit, arbiter)) return;
        }

        if (activeProject == null) return;
        if (stepActionCooldown > 0) {
            stepActionCooldown--;
            return;
        }

        TechTreePlanner.autoEquipArmorUpgrades(bot);

        switch (activeProject.kind()) {
            case REPAIR_2X2 -> {
                if (TechTreePlanner.tryRepairDamagedPair2x2(bot)) {
                    completeCurrentProject(bot, 0.35);
                } else {
                    abortCurrentProject(bot, "nothing_to_repair", false);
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
        TechTreePlanner.ensureIndexed(level);
        Inventory inv = bot.getInventory();
        long now = System.currentTimeMillis();
        HomesteadManager hm = homesteadOf(bot);
        boolean inOverworld = HomeGravityField.primaryHomeDim().equals(level.dimension().location().toString());
        double wanderlust = bot.getController().getCompanion().getMoodWanderlust();

        List<FrontierOption> candidates = new ArrayList<>();

        // 0. 2x2 Durability Merge Repair
        if (TechTreePlanner.hasRepairableDamagedPair(inv)) {
            addCandidate(candidates, now, "repair_damaged_gear", ProjectKind.REPAIR_2X2,
                "合并修补磨损工具/鱼竿", null, 1, 0.72, 0.0, 0.2);
        }

        // 1. Highest-Tier Pickaxe Progression (ALWAYS picks highest craftable tier: Diamond -> Iron -> Stone -> Wood!)
        int diamondsKnown = TechTreePlanner.countCarried(inv, Items.DIAMOND) + hm.getBelievedItemCount(Items.DIAMOND);
        int totalIronAvail = totalKnownIronEquivalent(hm, inv);
        int cobbleKnown = TechTreePlanner.countCarried(inv, Items.COBBLESTONE)
            + TechTreePlanner.countCarried(inv, Items.COBBLED_DEEPSLATE)
            + hm.getBelievedItemCount(Items.COBBLESTONE)
            + hm.getBelievedItemCount(Items.COBBLED_DEEPSLATE);

        double bestPickTier = bestToolTier(inv, PickaxeItem.class);
        if (diamondsKnown >= 3 && bestPickTier < 4.0) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_diamond_pickaxe", "用偶遇钻石锻造钻石镐",
                Items.DIAMOND_PICKAXE, 1, 0.91, "钻石充足，直接打造钻石镐");
        } else if (totalIronAvail >= 3 && bestPickTier < 3.0) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_iron_pickaxe", "锻造铁镐",
                Items.IRON_PICKAXE, 1, bestPickTier < 1.0 ? 0.94 : 0.87, "已有铁资源，直接锻造铁镐");
        } else if (bestPickTier < 2.0 && (cobbleKnown >= 3 || bestPickTier >= 1.0)) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_stone_pickaxe", "升级石镐",
                Items.STONE_PICKAXE, 1, bestPickTier < 1.0 ? 0.93 : 0.88, "直接合成石镐以开采铁矿与煤矿");
        } else if (bestPickTier < 1.0) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_wooden_pickaxe", "制作木镐开荒",
                Items.WOODEN_PICKAXE, 1, 0.92, "背包无镐子且无石/铁，先做木镐开荒");
        }

        // 2. Core Combat & Survival Kit (Highest Craftable Tier First: Shield, Bucket, Sword, Axe, Shovel, Bow, Arrows!)
        boolean hasShield = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof ShieldItem) >= 0
            || inv.offhand.get(0).getItem() instanceof ShieldItem;
        if (!hasShield) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_shield", "打造防身盾牌",
                Items.SHIELD, 1, 0.87, "缺少盾牌，1块铁锭+6木板即可大幅提升生存力");
        }

        boolean hasBucket = TechTreePlanner.countCarried(inv, Items.WATER_BUCKET) > 0
            || TechTreePlanner.countCarried(inv, Items.BUCKET) > 0;
        if (!hasBucket && totalIronAvail >= 3) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_bucket", "打造铁桶装水防摔/灭火",
                Items.BUCKET, 1, 0.78, "打造铁桶解锁落地水 MLG 与灭火能力");
        }

        double bestSwordTier = bestToolTier(inv, SwordItem.class);
        double bestAxeTier = bestToolTier(inv, AxeItem.class);
        double bestShovelTier = bestToolTier(inv, ShovelItem.class);
        if (diamondsKnown >= 2 && bestSwordTier < 4.0) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_diamond_sword", "用偶遇的钻石打造钻石剑",
                Items.DIAMOND_SWORD, 1, 0.90, "手头正好有偶遇的钻石，打造钻石剑！");
        } else if (bestSwordTier < 3.0) {
            Item swordTarget = totalIronAvail >= 2 ? Items.IRON_SWORD
                : (cobbleKnown >= 2 || bestPickTier >= 1.0) && bestSwordTier < 2.0 ? Items.STONE_SWORD
                : (bestSwordTier < 1.0 ? Items.WOODEN_SWORD : null);
            if (swordTarget != null) {
                scoreCraftCandidate(level, bot, candidates, now, "craft_" + BuiltInRegistries.ITEM.getKey(swordTarget).getPath(),
                    "打造近战主剑", swordTarget, 1, swordTarget == Items.IRON_SWORD ? 0.82 : 0.74, "直接打造当前可合成最高阶近战主剑");
            }
        }
        if (diamondsKnown >= 3 && bestAxeTier < 4.0) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_diamond_axe", "用偶遇的钻石打造钻石斧",
                Items.DIAMOND_AXE, 1, 0.89, "偶遇钻石充足，升级破盾与伐木利器钻石斧");
        } else if (bestAxeTier < 3.0) {
            Item axeTarget = totalIronAvail >= 3 ? Items.IRON_AXE
                : (cobbleKnown >= 3 || bestPickTier >= 1.0) && bestAxeTier < 2.0 ? Items.STONE_AXE
                : (bestAxeTier < 1.0 ? Items.WOODEN_AXE : null);
            if (axeTarget != null) {
                double axeDesire = bestAxeTier < 1.0 ? 0.86 : (axeTarget == Items.IRON_AXE ? 0.80 : 0.75);
                scoreCraftCandidate(level, bot, candidates, now, "craft_" + BuiltInRegistries.ITEM.getKey(axeTarget).getPath(),
                    "打造战斧/伐木斧", axeTarget, 1, axeDesire, "直接打造当前可合成最高阶斧头用于伐木与破盾");
            }
        }
        if (bestShovelTier < 1.0 && (totalIronAvail >= 1 || cobbleKnown >= 1)) {
            Item shovelTarget = totalIronAvail >= 1 ? Items.IRON_SHOVEL : Items.STONE_SHOVEL;
            scoreCraftCandidate(level, bot, candidates, now, "craft_" + BuiltInRegistries.ITEM.getKey(shovelTarget).getPath(),
                "打造挖掘锹", shovelTarget, 1, 0.66, "备一把锹加速平整土地与开采砂砾取燧石");
        }

        // 2b. Ranged Kit (Bow + Multi-Source Arrows: Flint/Gravel + Feather/Chicken + Stick + Skeleton Drops!)
        boolean hasRangedWeapon = HomesteadManager.findItemInInventory(inv,
            s -> s.getItem() instanceof BowItem || s.getItem() instanceof CrossbowItem) >= 0;
        int stringsKnown = TechTreePlanner.countCarried(inv, Items.STRING) + hm.getBelievedItemCount(Items.STRING);
        if (!hasRangedWeapon && (stringsKnown >= 3 || bestSwordTier >= 2.0)) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_bow", "合成远程长弓",
                Items.BOW, 1, stringsKnown >= 3 ? 0.82 : 0.62,
                stringsKnown >= 3 ? "蛛丝充足，合成一把远程弓" : "通过蜘蛛网/蜘蛛/钓鱼收集丝线合成长弓");
        }
        int carriedArrows = WeaponArsenal.countArrows(inv);
        if (hasRangedWeapon && carriedArrows < 16) {
            int targetArrows = Math.min(20, carriedArrows + 8);
            scoreCraftCandidate(level, bot, candidates, now, "craft_arrows", "收集燧石与羽毛合成箭矢",
                Items.ARROW, targetArrows, carriedArrows < 4 ? 0.79 : 0.66,
                "通过砂砾取燧石、野鸡取羽毛或击杀骷髅补充远程箭矢");
        }

        // 3. Armor Progression (Iron Suit Ceiling + Opportunistic Diamond!)
        evaluateArmorSlotDesire(level, bot, candidates, now, EquipmentSlot.CHEST, Items.IRON_CHESTPLATE, Items.DIAMOND_CHESTPLATE, 8, diamondsKnown, 0.84);
        evaluateArmorSlotDesire(level, bot, candidates, now, EquipmentSlot.LEGS, Items.IRON_LEGGINGS, Items.DIAMOND_LEGGINGS, 7, diamondsKnown, 0.81);
        evaluateArmorSlotDesire(level, bot, candidates, now, EquipmentSlot.HEAD, Items.IRON_HELMET, Items.DIAMOND_HELMET, 5, diamondsKnown, 0.77);
        evaluateArmorSlotDesire(level, bot, candidates, now, EquipmentSlot.FEET, Items.IRON_BOOTS, Items.DIAMOND_BOOTS, 4, diamondsKnown, 0.75);

        // 4. Smelt Raw Iron / Iron Ore (supports both vanilla raw_iron and no-raw-ore iron_ore drops!) -> Iron Ingots
        int rawIronCarried = countSmeltableIronCarried(inv);
        if (rawIronCarried > 0) {
            int wantIngots = TechTreePlanner.countCarried(inv, Items.IRON_INGOT) + Math.min(8, rawIronCarried);
            scoreCraftCandidate(level, bot, candidates, now, "smelt_iron_ingots", "把铁矿/粗铁熔炼成铁锭",
                Items.IRON_INGOT, wantIngots, 0.83, "包里有铁矿/粗铁待冶炼成铁锭");
        }

        // 5. Lifestyle & Exploration Tools (Fishing Rod, Torches, Shears, Bed, Boat, Flint & Steel)
        boolean hasRod = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof FishingRodItem) >= 0;
        if (!hasRod && stringsKnown >= 2) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_fishing_rod", "用蛛丝做一根钓鱼竿",
                Items.FISHING_ROD, 1, 0.82, "凑够了蛛丝，做根鱼竿就能随时去水边钓鱼");
        }

        int torches = TechTreePlanner.countCarried(inv, Items.TORCH);
        int coalKnown = TechTreePlanner.countCarried(inv, Items.COAL) + TechTreePlanner.countCarried(inv, Items.CHARCOAL);
        if (torches < 8 && coalKnown >= 1) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_torches", "补充探洞与照明火把",
                Items.TORCH, torches + 8, 0.76, "补充火把以便进自然洞穴探矿照明与基地防刷怪");
        }

        boolean hasShears = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof ShearsItem) >= 0;
        boolean hasBedAnywhere = (hm.getOwnedBedHeadPos() != null)
            || HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof BedItem) >= 0;
        if (!hasBedAnywhere && !hasShears && totalKnownIronEquivalent(hm, inv) >= 2) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_shears", "打造剪刀剪羊毛做床",
                Items.SHEARS, 1, 0.74, "有铁锭先做把剪刀，遇到绵羊不用杀羊就能剪毛做床");
        }
        if (!hasBedAnywhere && (hasShears || TechTreePlanner.countCarriedTag(inv, ItemTags.WOOL) >= 3)) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_bed", "制作一张温暖的床",
                Items.WHITE_BED, 1, 0.79, "收集羊毛与木板制作床，绑定基地重生点");
        }

        boolean hasBoat = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof BoatItem) >= 0;
        if (!hasBoat && TechTreePlanner.countCarriedTag(inv, ItemTags.PLANKS) >= 5) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_boat", "做一艘小木船备用",
                Items.OAK_BOAT, 1, 0.62, "木板充裕，备一艘船方便渡河与水上漫游");
        }

        if (TechTreePlanner.countCarried(inv, Items.FLINT_AND_STEEL) == 0
            && TechTreePlanner.countCarried(inv, Items.FLINT) >= 1 && totalKnownIronEquivalent(hm, inv) >= 1) {
            scoreCraftCandidate(level, bot, candidates, now, "craft_flint_and_steel", "顺手做个打火石",
                Items.FLINT_AND_STEEL, 1, 0.64, "手头正好有燧石和铁锭，做个打火石备用");
        }

        // 6. Homestead Establishment, Facility Upgrade & L3 Storage Logistics
        double invFullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        if (inOverworld && !hm.hasHomestead() && (bestPickTier >= 2.0 || invFullness >= 0.48)) {
            double uHome = 0.44 + invFullness * 0.28;
            addCandidate(candidates, now, "establish_homestead", ProjectKind.ESTABLISH_HOMESTEAD,
                "选址搭建个人带门小木屋与储物箱", null, 1, uHome, 0.0, 0.4);
        } else if (inOverworld && hm.hasHomestead()) {
            int missingEnclosure = hm.countMissingEnclosureBlocks(level);
            boolean missingDoor = hm.getOwnedDoorPos() == null;
            boolean missingCoreStation = hm.getOwnedChestPos() == null
                || (hm.getOwnedFurnacePos() == null && TechTreePlanner.countCarried(inv, Items.COBBLESTONE) >= 8)
                || (hm.getOwnedBedHeadPos() == null && HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof BedItem) >= 0)
                || (hm.getOwnedCampfirePos() == null && TechTreePlanner.countCarried(inv, Items.CAMPFIRE) > 0);
            if (missingCoreStation || missingEnclosure > 0 || missingDoor) {
                double uUpgrade = missingEnclosure > 0 ? 0.62 : 0.56;
                String title = missingEnclosure > 0 ? "补充建材并把庇护所墙体屋顶与门盖完" : "回基地添置与完善床/箱子/熔炉设施";
                addCandidate(candidates, now, "upgrade_homestead", ProjectKind.UPGRADE_HOMESTEAD,
                    title, null, 1, uUpgrade, 0.0, 0.3);
            }
            if (hm.hasValuableSurplusWorthStoring(bot)) {
                double uStore = 0.38 + invFullness * 0.38;
                addCandidate(candidates, now, "store_surplus_l3", ProjectKind.STORE_SURPLUS_L3,
                    "回基地把富余物资归拢进私人储物箱", null, 1, uStore, 0.0, 0.2);
            }
        }

        // 7. Natural Cave Expedition (Concave Iron/Coal Saturation -> stops once Iron Kit + 16 ingots saturated!)
        int totalIron = totalKnownIronEquivalent(hm, inv);
        boolean fullIronArmor = isFullIronOrBetterArmor(bot);
        if (inOverworld && bestPickTier >= 2.0 && (!fullIronArmor || totalIron < 14 || coalKnown < 10)) {
            // Concave marginal desire: decays exponentially as iron stock approaches saturation!
            double ironGap = fullIronArmor ? Math.exp(-totalIron / 10.0) * 0.45 : (0.78 * Math.exp(-totalIron / 22.0));
            double caveDesire = Math.max(ironGap, coalKnown < 4 ? 0.58 : 0.0);
            if (caveDesire > 0.22) {
                addCandidate(candidates, now, "cave_mining_expedition", ProjectKind.CAVE_EXPEDITION,
                    "寻找自然洞穴插火把探矿（煤/铁）", null, 1, caveDesire, 0.15 * wanderlust, 0.6);
            }
        }

        // 8. Autotelic Leisure Fishing (Open-Water Sky-Exposed Joint Solver + Satiation Decay, 12s cached probe)
        if (hasRod && !level.dimensionType().ultraWarm()) {
            if (now - cachedOpenWaterAtMs > 12_000L || cachedFishingSpot == null
                || cachedFishingSpot.shore().distSqr(bot.blockPosition()) > 42.0 * 42.0) {
                cachedFishingSpot = findBestOpenWaterFishingPair(level, bot, 28);
                cachedOpenWaterAtMs = now;
            }
            if (cachedFishingSpot != null) {
                double foodBonus = bot.getFoodData().getFoodLevel() < 18 ? 0.14 : 0.0;
                addCandidate(candidates, now, "leisure_fishing", ProjectKind.LEISURE_FISHING,
                    "去附近开阔露天水岸边抛竿钓鱼放松", Items.FISHING_ROD, 3, 0.22 + foodBonus, 0.42 * Math.max(0.7, wanderlust), 0.25);
            }
        }

        // 9. Nighttime Homestead Bed Sleep
        long dayNumber = level.getDayTime() / 24000L;
        long timeOfDay = level.getDayTime() % 24000L;
        boolean sleepWindow = inOverworld && (level.isThundering() || (timeOfDay >= 12600L && timeOfDay <= 23200L));
        if (sleepWindow && dayNumber != lastNightSleepAttemptDay
            && hm.getOwnedBedHeadPos() != null
            && bot.blockPosition().distSqr(hm.getOwnedBedHeadPos()) <= 72.0 * 72.0) {
            addCandidate(candidates, now, "sleep_at_homestead", ProjectKind.SLEEP_AT_HOMESTEAD,
                "天黑回小屋关门躺床上睡觉", null, 1, 0.64, 0.20, 0.2);
        }

        candidates.sort(Comparator.comparingDouble(FrontierOption::utility).reversed());
        return candidates.size() > 6 ? new ArrayList<>(candidates.subList(0, 6)) : candidates;
    }

    private void evaluateArmorSlotDesire(
        ServerLevel level, AgentPlayer bot, List<FrontierOption> out, long now,
        EquipmentSlot slot, Item ironItem, Item diamondItem, int ingotCost, int diamondsKnown, double baseVal
    ) {
        int curTier = TechTreePlanner.armorTierScore(bot.getItemBySlot(slot));
        if (diamondsKnown >= ingotCost && curTier < 5) {
            String id = BuiltInRegistries.ITEM.getKey(diamondItem).getPath();
            scoreCraftCandidate(level, bot, out, now, "craft_" + id, "用偶遇钻石打造 " + id,
                diamondItem, 1, baseVal + 0.08, "钻石充足，顺势升级钻石护甲");
        } else if (curTier < 4 && totalKnownIronEquivalent(homesteadOf(bot), bot.getInventory()) >= Math.max(2, ingotCost - 2)) {
            String id = BuiltInRegistries.ITEM.getKey(ironItem).getPath();
            scoreCraftCandidate(level, bot, out, now, "craft_" + id, "锻造铁甲组件 " + id,
                ironItem, 1, baseVal, "补齐全身铁套防具缺口");
        }
    }

    private void scoreCraftCandidate(
        ServerLevel level, AgentPlayer bot, List<FrontierOption> out, long now,
        String id, String title, Item target, int count, double deltaCap, String rationale
    ) {
        Long cd = projectCooldownUntilMs.get(id);
        if (cd != null && now < cd) return;
        TechTreePlanner.PlanStep plan = TechTreePlanner.planForItem(level, bot, target, count, true);
        if (plan.kind() == TechTreePlanner.StepKind.ALREADY_HAVE || plan.kind() == TechTreePlanner.StepKind.UNREACHABLE) {
            return;
        }
        double sat = satiationMap.getOrDefault(id, 0.0);
        double score = (deltaCap * Math.exp(-sat)) / (1.0 + 0.22 * plan.estimatedDagCost());
        if (score >= 0.22) {
            out.add(new FrontierOption(id, ProjectKind.CRAFT_TARGET, title, target, count, score, rationale));
        }
    }

    private void addCandidate(
        List<FrontierOption> out, long now, String id, ProjectKind kind, String title,
        @Nullable Item item, int count, double capTerm, double leisureTerm, double dagCost
    ) {
        Long cd = projectCooldownUntilMs.get(id);
        if (cd != null && now < cd) return;
        double sat = satiationMap.getOrDefault(id, 0.0);
        double score = (capTerm + leisureTerm * Math.exp(-sat)) / (1.0 + 0.25 * dagCost);
        if (score >= 0.22) {
            out.add(new FrontierOption(id, kind, title, item, count, score, title));
        }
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
        // or hunt a nearby visible Skeleton/Stray when healthy & armed!
        if (activeProject.targetItem() == Items.ARROW) {
            if (tryPickupVisibleItemDrop(level, bot, Items.ARROW, moveExec, fallMit, arbiter)) return;
            if (bot.getHealth() >= 13.0f && bestToolTier(bot.getInventory(), SwordItem.class) >= 2.0) {
                if (tryHuntEntityForDrop(level, bot, AbstractSkeleton.class, false, moveExec, fallMit, gaze, arbiter)) {
                    return;
                }
            }
        }
        TechTreePlanner.PlanStep step = TechTreePlanner.planForItem(
            level, bot, activeProject.targetItem(), activeProject.targetCount(), true
        );

        switch (step.kind()) {
            case ALREADY_HAVE -> {
                TechTreePlanner.autoEquipArmorUpgrades(bot);
                completeCurrentProject(bot, 0.45);
            }
            default -> executePlanStep(level, bot, step, moveExec, fallMit, gaze, arbiter);
        }
    }

    private boolean executePlanStep(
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
                BlockPos tablePos = findOrPlaceCraftingTable(level, bot, moveExec, fallMit, arbiter);
                if (tablePos == null) return true;
                if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(tablePos)) > 3.6) {
                    moveExec.tickNavigate(bot, tablePos, 2.0, false, false, false, 0.88, true, fallMit, arbiter);
                    return true;
                }
                arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 0, "look_crafting_table",
                    () -> gaze.trackPoint(bot, Vec3.atCenterOf(tablePos), 0.65f, false));
                bot.swing(InteractionHand.MAIN_HAND, true);
                if (step.craftRule() != null && TechTreePlanner.executeCraftRule(level, bot, step.craftRule())) {
                    markProgress();
                    stepActionCooldown = 10;
                    return true;
                }
                abortCurrentProject(bot, "craft_3x3_failed", true);
                return false;
            }
            case WITHDRAW_L3_CHEST -> {
                HomesteadManager hm = homesteadOf(bot);
                BlockPos chestPos = hm.getOwnedChestPos();
                if (chestPos == null) {
                    markProgress();
                    return true;
                }
                if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(chestPos)) > 3.6) {
                    BlockPos navGoal = hm.getHomesteadAnchor() != null ? hm.getHomesteadAnchor() : chestPos;
                    moveExec.tickNavigate(bot, navGoal, 1.8, false, false, false, 0.90, true, fallMit, arbiter);
                    if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) markProgress();
                    return true;
                }
                Container c = hm.openAndAuditOwnedChest(bot);
                if (c != null && step.targetItem() != null) {
                    hm.withdrawItemFromOpenedChest(bot, c, step.targetItem(), Math.max(1, step.targetCount()));
                }
                markProgress();
                stepActionCooldown = 10;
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

    @Nullable
    private BlockPos findOrPlaceCraftingTable(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        HomesteadManager hm = homesteadOf(bot);
        BlockPos owned = hm.getOwnedCraftingTablePos();
        if (owned != null && level.getBlockState(owned).getBlock() instanceof CraftingTableBlock
            && bot.blockPosition().distSqr(owned) <= 36.0 * 36.0) {
            return owned;
        }
        BlockPos nearby = TechTreePlanner.findNearbyBlock(level, bot.blockPosition(), 14,
            st -> st.getBlock() instanceof CraftingTableBlock);
        if (nearby != null) return nearby;

        int slot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.CRAFTING_TABLE));
        if (slot < 0) return null;

        BlockPos placeSpot = findAdjacentWorkstationSpot(level, bot);
        if (placeSpot == null) return null;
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
            var hit = new net.minecraft.world.phys.BlockHitResult(hitVec, Direction.UP, support, false);
            var res = bot.gameMode.useItemOn(bot, level, st, InteractionHand.MAIN_HAND, hit);
            if (res.consumesAction() && level.getBlockState(placeSpot).getBlock() instanceof CraftingTableBlock) {
                bot.swing(InteractionHand.MAIN_HAND, true);
                if (!hm.isOwnedBlockPos(placeSpot)) {
                    EphemeralBlockTracker.recordPlacedBlock(level, placeSpot, level.getBlockState(placeSpot), "temp_crafting_table");
                    EphemeralBlockTracker.deferCleanup(35_000L);
                }
                markProgress();
                stepActionCooldown = 6;
            }
        });
        return null;
    }

    private void tickFurnaceSmelting(
        ServerLevel level, AgentPlayer bot, @Nullable TechTreePlanner.SmeltRule rule,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (rule == null) {
            abortCurrentProject(bot, "null_smelt_rule", false);
            return;
        }
        HomesteadManager hm = homesteadOf(bot);
        BlockPos fPos = activeSmeltFurnacePos;
        if (fPos == null || !(level.getBlockState(fPos).getBlock() instanceof AbstractFurnaceBlock)) {
            BlockPos owned = hm.getOwnedFurnacePos();
            if (owned != null && level.getBlockState(owned).getBlock() instanceof AbstractFurnaceBlock
                && bot.blockPosition().distSqr(owned) <= 44.0 * 44.0) {
                fPos = owned;
            } else {
                fPos = findEmptyOrOwnedNearbyFurnace(level, bot, 14);
            }
        }
        if (fPos == null) {
            // Place a carried furnace via ChannelArbiter(LOOK + MAINHAND) + vanilla useItemOn!
            int slot = HomesteadManager.findItemInInventory(bot.getInventory(),
                s -> s.is(Items.FURNACE) || s.is(Items.BLAST_FURNACE));
            BlockPos spot = slot >= 0 ? findAdjacentWorkstationSpot(level, bot) : null;
            if (spot == null) {
                abortCurrentProject(bot, "cannot_place_furnace", true);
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
                var hit = new net.minecraft.world.phys.BlockHitResult(hitVec, Direction.UP, support, false);
                var res = bot.gameMode.useItemOn(bot, level, st, InteractionHand.MAIN_HAND, hit);
                if (res.consumesAction() && level.getBlockState(spot).getBlock() instanceof AbstractFurnaceBlock) {
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    activeSmeltFurnacePos = spot.immutable();
                    if (!hm.isOwnedBlockPos(spot)) {
                        EphemeralBlockTracker.recordPlacedBlock(level, spot, level.getBlockState(spot), "temp_furnace");
                        EphemeralBlockTracker.deferCleanup(95_000L);
                    }
                    markProgress();
                    stepActionCooldown = 6;
                }
            });
            return;
        }
        activeSmeltFurnacePos = fPos;

        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(fPos)) > 3.6) {
            moveExec.tickNavigate(bot, fPos, 2.0, false, false, false, 0.88, true, fallMit, arbiter);
            return;
        }

        BlockEntity be = level.getBlockEntity(fPos);
        if (!(be instanceof AbstractFurnaceBlockEntity fbe)) {
            activeSmeltFurnacePos = null;
            return;
        }
        // Only inspect interior slots after physically arriving at the furnace (zero wallhack!)
        boolean isOwned = fPos.equals(hm.getOwnedFurnacePos()) || EphemeralBlockTracker.isSelfPlaced(level, fPos);
        if (!isOwned && (!fbe.getItem(0).isEmpty() || !fbe.getItem(2).isEmpty())) {
            knownOccupiedFurnaces.put(fPos.immutable(), System.currentTimeMillis() + 180_000L);
            activeSmeltFurnacePos = null;
            return;
        }

        Inventory inv = bot.getInventory();
        // 1. Collect smelted output from slot 2
        ItemStack out = fbe.getItem(2);
        if (!out.isEmpty()) {
            ItemStack copy = out.copy();
            if (inv.add(copy)) {
                fbe.setItem(2, ItemStack.EMPTY);
                fbe.setChanged();
                bot.swing(InteractionHand.MAIN_HAND, true);
                markProgress();
                AgentTelemetryProbe.record("AUTONOMY", "SMELT_COLLECT", 500L,
                    "out=" + BuiltInRegistries.ITEM.getKey(out.getItem()).getPath() + "x" + out.getCount());
            }
        }

        // 2. Insert matching input into slot 0
        ItemStack curIn = fbe.getItem(0);
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && rule.inputIngredient().test(st)) {
                if (curIn.isEmpty() || (ItemStack.isSameItemSameComponents(curIn, st) && curIn.getCount() < 16)) {
                    int move = Math.min(st.getCount(), 16 - curIn.getCount());
                    if (move > 0) {
                        if (curIn.isEmpty()) fbe.setItem(0, st.copyWithCount(move));
                        else curIn.grow(move);
                        st.shrink(move);
                        fbe.setChanged();
                        markProgress();
                    }
                }
                break;
            }
        }

        // 3. Ensure fuel in slot 1 if input exists
        boolean lit = level.getBlockState(fPos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
        if (!fbe.getItem(0).isEmpty() && !lit && fbe.getItem(1).isEmpty()) {
            for (int i = 0; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if ((st.is(Items.COAL) || st.is(Items.CHARCOAL) || st.is(ItemTags.PLANKS)) && fbe.canPlaceItem(1, st)) {
                    int take = (st.is(Items.COAL) || st.is(Items.CHARCOAL)) ? Math.min(2, st.getCount()) : Math.min(4, st.getCount());
                    fbe.setItem(1, st.copyWithCount(take));
                    st.shrink(take);
                    fbe.setChanged();
                    markProgress();
                    break;
                }
            }
        }

        // Keep alive while furnace is actively smelting our ore!
        if (!fbe.getItem(0).isEmpty() && (lit || !fbe.getItem(1).isEmpty())) {
            markProgress();
            EphemeralBlockTracker.deferCleanup(30_000L);
            stepActionCooldown = 20;
        }
    }

    // =========================================================================
    // Sustainable Tree Harvest + Automatic Sapling Replanting (Zero Clear-Cut!)
    // =========================================================================

    private void resetTreeHarvestSession() {
        treePhase = TreeHarvestPhase.NONE;
        treeSoilPos = null;
        activeTreeBlockPos = null;
        treeSaplingItem = null;
        treeLeavesBroken = 0;
        treeDropsSweepTicks = 0;
        treeSessionTicks = 0;
        treeReachStallTicks = 0;
        treeApproachBestDist = Double.MAX_VALUE;
        treeApproachNoProgressTicks = 0;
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

    private boolean tryBootstrapToolBeforeHarvest(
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

        if (treePhase != TreeHarvestPhase.NONE) {
            tickTreeHarvestSession(level, bot, moveExec, fallMit, gaze, arbiter);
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

        wildernessRoamPos = null;
        wildernessRoamHops = 0;
        BlockState baseLog = level.getBlockState(baseLogPos);
        treeSoilPos = baseLogPos.below().immutable();
        activeTreeBlockPos = baseLogPos.immutable();
        treeSaplingItem = matchingSaplingForLog(baseLog.getBlock());
        treePhase = TreeHarvestPhase.CHOP_TRUNK;
        treeLeavesBroken = 0;
        treeDropsSweepTicks = 0;
        treeSessionTicks = 0;
        treeReachStallTicks = 0;
        treeApproachBestDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(baseLogPos));
        treeApproachNoProgressTicks = 0;
        AgentTelemetryProbe.record("AUTONOMY", "TREE_SESSION_START", 0L,
            "base=" + baseLogPos.toShortString() + " log=" + BuiltInRegistries.BLOCK.getKey(baseLog.getBlock()).getPath());
        tickTreeHarvestSession(level, bot, moveExec, fallMit, gaze, arbiter);
    }

    /**
     * Atomic 4-Phase Sustainable Tree-Felling Session:
     * CHOP_TRUNK (all reachable logs dy=1..5 + branches, stepping onto stump for 4.45m eye reach)
     * -> CLEAR_LEAVES_FOR_SAPLING (breaks reachable canopy leaves with non-shear/non-silk-touch slot until >=1 sapling)
     * -> COLLECT_DROPS (sweeps all fallen logs/saplings/apples with automatic L2 clutter eviction if 36/36 full)
     * -> REPLANT_SAPLING (plants 1 sapling on treeSoilPos.above() if obtained).
     */
    private boolean tickTreeHarvestSession(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (treeSoilPos == null || ++treeSessionTicks > 520) {
            resetTreeHarvestSession();
            return false;
        }

        BlockPos stumpPos = treeSoilPos.above();
        // Opportunistically sweep nearby drops at our feet during trunk/leaf clearing
        if (treePhase == TreeHarvestPhase.CHOP_TRUNK || treePhase == TreeHarvestPhase.CLEAR_LEAVES_FOR_SAPLING) {
            pickupDropsAroundWithEviction(level, bot, stumpPos, 3.2);
        }

        switch (treePhase) {
            case CHOP_TRUNK -> {
                if (activeTreeBlockPos == null || !level.getBlockState(activeTreeBlockPos).is(BlockTags.LOGS)) {
                    activeTreeBlockPos = findNextReachableTreeLog(level, bot, treeSoilPos);
                    treeReachStallTicks = 0;
                    if (activeTreeBlockPos == null) {
                        // Entire reachable trunk cleared! Proceed to leaf clearing if we still need a sapling.
                        treePhase = TreeHarvestPhase.CLEAR_LEAVES_FOR_SAPLING;
                        markProgress();
                        return true;
                    }
                }

                double eyeDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeTreeBlockPos));
                if (eyeDist > 4.35) {
                    // Once bottom stump is open, walk right onto stumpPos so eyeY+4.35 reaches dy=5 cleanly!
                    boolean stumpAlreadyCleared = level.getBlockState(stumpPos).isAir();
                    BlockPos standGoal = stumpAlreadyCleared ? stumpPos : activeTreeBlockPos;
                    moveExec.tickNavigate(bot, standGoal, 0.9, false, false, false, 0.88, true, fallMit, arbiter);
                    if (stumpAlreadyCleared) {
                        // Already at tree stump trying to reach a high branch log -> short 45-tick guard
                        if (++treeReachStallTicks > 45) {
                            activeTreeBlockPos = null;
                            treeReachStallTicks = 0;
                            treePhase = TreeHarvestPhase.CLEAR_LEAVES_FOR_SAPLING;
                        }
                    } else {
                        // Approaching distant tree trunk: measure actual distance progress instead of a fixed 2.25s timer!
                        if (eyeDist + 0.45 < treeApproachBestDist) {
                            treeApproachBestDist = eyeDist;
                            treeApproachNoProgressTicks = 0;
                            markProgress();
                        } else if (++treeApproachNoProgressTicks > 90) {
                            // Genuinely stuck/unreachable for 4.5s without closing distance -> blacklist & drop cleanly
                            failedTreeCooldowns.put(stumpPos.immutable(), System.currentTimeMillis() + 180_000L);
                            resetTreeHarvestSession();
                            return false;
                        }
                    }
                    return true;
                }
                treeReachStallTicks = 0;
                treeApproachNoProgressTicks = 0;

                int axeSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof AxeItem);
                if (axeSlot >= 0) {
                    bot.getInventory().selected = HomesteadManager.promoteToHotbar(bot.getInventory(), axeSlot);
                }

                moveExec.tickProgressiveMineBlock(bot, level, gaze, activeTreeBlockPos, arbiter, "autonomy_chop_tree", true, true);
                if (level.getBlockState(activeTreeBlockPos).isAir()) {
                    recordSelfHarvestSpot(activeTreeBlockPos, 7.5, 50);
                    pickupDropsAroundWithEviction(level, bot, activeTreeBlockPos, 3.2);
                    bot.getController().getWorldView().recordSustainableHarvest(activeTreeBlockPos);
                    activeTreeBlockPos = null;
                    markProgress();
                }
                return true;
            }
            case CLEAR_LEAVES_FOR_SAPLING -> {
                boolean hasSapling = findSaplingSlot(bot.getInventory(), treeSaplingItem) >= 0;
                boolean saplingDropVisible = hasNearbySaplingDrop(level, stumpPos, 7.5);
                if (hasSapling || saplingDropVisible || treeLeavesBroken >= 18) {
                    activeTreeBlockPos = null;
                    treeDropsSweepTicks = 48;
                    treePhase = TreeHarvestPhase.COLLECT_DROPS;
                    markProgress();
                    return true;
                }

                if (activeTreeBlockPos == null || !level.getBlockState(activeTreeBlockPos).is(BlockTags.LEAVES)) {
                    activeTreeBlockPos = findNextReachableTreeLeaf(level, bot, treeSoilPos);
                    treeReachStallTicks = 0;
                    if (activeTreeBlockPos == null) {
                        treeDropsSweepTicks = 48;
                        treePhase = TreeHarvestPhase.COLLECT_DROPS;
                        markProgress();
                        return true;
                    }
                }

                double eyeDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeTreeBlockPos));
                if (eyeDist > 4.35) {
                    moveExec.tickNavigate(bot, stumpPos, 0.9, false, false, false, 0.88, true, fallMit, arbiter);
                    if (++treeReachStallTicks > 35) {
                        activeTreeBlockPos = null;
                        treeDropsSweepTicks = 48;
                        treePhase = TreeHarvestPhase.COLLECT_DROPS;
                    }
                    return true;
                }
                treeReachStallTicks = 0;

                // CRITICAL: Use a non-shear, non-enchanted hotbar slot so vanilla leaves drop SAPLINGS (not leaf blocks)!
                bot.getInventory().selected = selectNonShearNonSilkHotbarSlot(bot.getInventory());
                moveExec.tickProgressiveMineBlock(bot, level, gaze, activeTreeBlockPos, arbiter, "autonomy_clear_leaves", true, false);
                if (level.getBlockState(activeTreeBlockPos).isAir()) {
                    treeLeavesBroken++;
                    recordSelfHarvestSpot(activeTreeBlockPos, 7.5, 45);
                    pickupDropsAroundWithEviction(level, bot, activeTreeBlockPos, 3.4);
                    activeTreeBlockPos = null;
                    markProgress();
                }
                return true;
            }
            case COLLECT_DROPS -> {
                treeDropsSweepTicks--;
                List<ItemEntity> treeDrops = level.getEntitiesOfClass(
                    ItemEntity.class, new AABB(stumpPos).inflate(7.5, 5.0, 7.5),
                    e -> e.isAlive() && !e.getItem().isEmpty()
                        && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                        && isTreeHarvestDrop(e.getItem())
                );
                if (treeDrops.isEmpty()) {
                    if (treeDropsSweepTicks <= 30) {
                        treePhase = TreeHarvestPhase.REPLANT_SAPLING;
                        markProgress();
                    }
                    return true;
                }
                treeDrops.sort(Comparator.comparingDouble(bot::distanceToSqr));
                ItemEntity nearest = treeDrops.get(0);
                // If backpack is 36/36 full and cannot stack this log/sapling, evict lowest-value L2 clutter!
                if (!canInventoryAccept(bot.getInventory(), nearest.getItem())) {
                    if (!HomesteadManager.ensureL2CapacityFor(bot, nearest.getItem())) {
                        // Truly zero evictable clutter left -> advance to replant instead of spinning forever
                        treePhase = TreeHarvestPhase.REPLANT_SAPLING;
                        return true;
                    }
                }
                if (bot.distanceTo(nearest) <= 2.2) {
                    if (!nearest.hasPickUpDelay()) {
                        nearest.playerTouch(bot);
                    }
                    markProgress();
                } else {
                    moveExec.tickNavigate(bot, nearest.blockPosition(), 0.9, false, false, false, 0.90, false, fallMit, arbiter);
                    markProgress();
                }
                if (treeDropsSweepTicks <= 0) {
                    treePhase = TreeHarvestPhase.REPLANT_SAPLING;
                }
                return true;
            }
            case REPLANT_SAPLING -> {
                pickupDropsAroundWithEviction(level, bot, stumpPos, 3.6);
                int sapSlot = findSaplingSlot(bot.getInventory(), treeSaplingItem);
                if (sapSlot >= 0 && level.getBlockState(stumpPos).canBeReplaced()
                    && level.getBlockState(treeSoilPos).is(BlockTags.DIRT)
                    && CompatBridge.canEditClaim(bot, stumpPos)) {
                    if (bot.position().distanceTo(Vec3.atBottomCenterOf(stumpPos)) > 2.8) {
                        moveExec.tickNavigate(bot, stumpPos, 1.5, false, false, false, 0.88, false, fallMit, arbiter);
                        return true;
                    }
                    Vec3 hitVec = Vec3.atCenterOf(treeSoilPos).add(0.0, 0.5, 0.0);
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 56, 1, "replant_look",
                        () -> gaze.trackPoint(bot, hitVec, 1.0f, false));
                    if (!GazeController.isLookAligned(bot, hitVec, 34.0f)) {
                        return true;
                    }
                    final BlockPos soilCopy = treeSoilPos.immutable();
                    final BlockPos stumpCopy = stumpPos.immutable();
                    final int leavesCountSnapshot = treeLeavesBroken;
                    arbiter.submit(ChannelArbiter.Channel.MAINHAND, 56, 1, "replant_sapling", true, () -> {
                        int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), sapSlot);
                        bot.getInventory().selected = hot;
                        ItemStack sapStack = bot.getInventory().getItem(hot);
                        if (sapStack.getItem() instanceof net.minecraft.world.item.BlockItem bi) {
                            var hit = new net.minecraft.world.phys.BlockHitResult(hitVec, Direction.UP, soilCopy, false);
                            var res = bot.gameMode.useItemOn(bot, level, sapStack, InteractionHand.MAIN_HAND, hit);
                            if (res.consumesAction()) {
                                bot.swing(InteractionHand.MAIN_HAND, true);
                                AgentTelemetryProbe.record("AUTONOMY", "REPLANT_SAPLING", 0L,
                                    "sapling=" + BuiltInRegistries.BLOCK.getKey(bi.getBlock()).getPath()
                                        + " pos=" + stumpCopy.toShortString() + " leavesCleared=" + leavesCountSnapshot);
                            }
                        }
                    });
                } else {
                    if (level.getBlockState(stumpPos).is(BlockTags.LOGS)) {
                        // Base log was never broken (protected/unbreakable/unreachable) -> blacklist 3 min to avoid loops!
                        failedTreeCooldowns.put(stumpPos.immutable(), System.currentTimeMillis() + 180_000L);
                    }
                    AgentTelemetryProbe.record("AUTONOMY", "TREE_SESSION_DONE_NO_SAPLING", 0L,
                        "pos=" + stumpPos.toShortString() + " leavesCleared=" + treeLeavesBroken);
                }
                resetTreeHarvestSession();
                pendingLootSweepTicks = 0;
                markProgress();
                return false;
            }
            default -> {
                resetTreeHarvestSession();
                return false;
            }
        }
    }

    @Nullable
    private BlockPos findNextReachableTreeLog(ServerLevel level, AgentPlayer bot, BlockPos soilPos) {
        Vec3 stumpEye = Vec3.atBottomCenterOf(soilPos.above()).add(0.0, 0.75, 0.0);
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = 1; dy <= 6; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos pos = soilPos.offset(dx, dy, dz);
                    if (!level.getBlockState(pos).is(BlockTags.LOGS)) continue;
                    if (!CompatBridge.canEditClaim(bot, pos)) continue;
                    double reachFromStump = stumpEye.distanceTo(Vec3.atCenterOf(pos));
                    double reachNow = bot.getEyePosition().distanceTo(Vec3.atCenterOf(pos));
                    if (reachFromStump > 4.45 && reachNow > 4.45) continue;
                    // Bottom-up order, prioritizing the central trunk column first
                    double score = dy * 10.0 + (dx * dx + dz * dz) * 1.5;
                    if (score < bestScore) {
                        bestScore = score;
                        best = pos.immutable();
                    }
                }
            }
        }
        return best;
    }

    @Nullable
    private BlockPos findNextReachableTreeLeaf(ServerLevel level, AgentPlayer bot, BlockPos soilPos) {
        Vec3 stumpEye = Vec3.atBottomCenterOf(soilPos.above()).add(0.0, 0.75, 0.0);
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = 2; dy <= 5; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos pos = soilPos.offset(dx, dy, dz);
                    if (!level.getBlockState(pos).is(BlockTags.LEAVES)) continue;
                    if (!CompatBridge.canEditClaim(bot, pos)) continue;
                    double reachFromStump = stumpEye.distanceTo(Vec3.atCenterOf(pos));
                    double reachNow = bot.getEyePosition().distanceTo(Vec3.atCenterOf(pos));
                    if (reachFromStump > 4.40 && reachNow > 4.40) continue;
                    double score = reachNow + dy * 0.4;
                    if (score < bestScore) {
                        bestScore = score;
                        best = pos.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static boolean hasNearbySaplingDrop(ServerLevel level, BlockPos center, double r) {
        return !level.getEntitiesOfClass(
            ItemEntity.class, new AABB(center).inflate(r, 5.0, r),
            e -> e.isAlive() && !e.getItem().isEmpty()
                && !InventoryManager.wasRecentlyDroppedBySelf(e.getUUID())
                && e.getItem().is(ItemTags.SAPLINGS)
        ).isEmpty();
    }

    private static boolean isTreeHarvestDrop(ItemStack stack) {
        return stack.is(ItemTags.LOGS) || stack.is(ItemTags.SAPLINGS)
            || stack.is(Items.STICK) || stack.is(Items.APPLE);
    }

    private static int selectNonShearNonSilkHotbarSlot(Inventory inv) {
        // Prefer an empty slot or non-tool/non-enchanted slot so we don't trigger shears/Silk Touch or waste durability
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) return i;
        }
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!(st.getItem() instanceof ShearsItem) && !st.isEnchanted() && !st.isDamageableItem()) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!(st.getItem() instanceof ShearsItem) && !st.isEnchanted()) {
                return i;
            }
        }
        return inv.selected;
    }

    /**
     * Actively walks over and collects drops spawned by Deepseek's own mining/tree-felling/fishing
     * (handles vanilla's 10-tick pickupDelay and invokes L2 clutter eviction if 36/36 full!).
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
        if (bot.distanceTo(nearest) <= 2.2) {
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
            moveExec.tickNavigate(bot, nearest.blockPosition(), 1.1, false, false, false, 0.90, false, fallMit, arbiter);
        }
        markProgress();
        return true;
    }

    /**
     * When Deepseek is standing inside a built-up player town/claim where trees are protected,
     * commutes outward (28..42m per hop, up to 3 hops) along the lowest-Phi_anthro bearing to reach real wilderness!
     */
    private boolean tickWildernessCommute(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        // CRITICAL: If trapped underground / in a vertical pit (e.g. y=36 while surface is y=63), escape to surface FIRST!
        if (SubterraneanNavigator.isUndergroundOrDeepPit(level, bot)) {
            if (subNav.isEscapeExhausted()) return false;
            subNav.beginEscapeToSurface(bot, "wilderness_commute_underground");
            markProgress();
            return true;
        }

        if (wildernessRoamPos != null) {
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(wildernessRoamPos)) <= 3.0 || --wildernessRoamTimeout <= 0) {
                wildernessRoamPos = null;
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
            double score = ((unclaimed ? 14.0 : 0.0) - anthro * 25.0 + wv.sectorStaleness(tx, cand.getY(), tz, System.currentTimeMillis()) * 4.0)
                + (homeBias - 1.0) * 6.5;
            if (score > bestScore) {
                bestScore = score;
                best = cand.immutable();
            }
        }
        if (best == null) return false;
        wildernessRoamPos = best;
        wildernessRoamTimeout = 240;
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
        failedTreeCooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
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
                            if (failedTreeCooldowns.containsKey(logPos)) continue;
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

        // 1. Place a torch in dark natural caves (brightness < 5) via ChannelArbiter(LOOK + MAINHAND) + useItemOn!
        maybePlaceCaveTorch(level, bot, gaze, arbiter);

        // 2. Check for an active exposed ore / rock block in SubjectiveWorldView / direct LOS
        if (activeOreOrRockPos != null && !matchesMineResource(level.getBlockState(activeOreOrRockPos), wanted)) {
            activeOreOrRockPos = null;
            oreApproachBestDist = Double.MAX_VALUE;
            oreApproachNoProgressTicks = 0;
        }
        if (activeOreOrRockPos == null) {
            // While actively digging a stable geological shaft, only interrupt for close visually-exposed targets (<= 7m)!
            int scanR = subNav.getMode() == SubterraneanNavigator.Mode.STAIR_DOWN_EXCAVATE ? 7 : 18;
            activeOreOrRockPos = findExposedNaturalResource(level, bot, wanted, scanR);
            oreApproachBestDist = activeOreOrRockPos != null ? bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeOreOrRockPos)) : Double.MAX_VALUE;
            oreApproachNoProgressTicks = 0;
        }

        if (activeOreOrRockPos != null) {
            // Stop any staircase digging immediately once a close exposed target ore/stone appears!
            if (subNav.getMode() == SubterraneanNavigator.Mode.STAIR_DOWN_EXCAVATE) {
                subNav.reset();
            }
            double oreDist = bot.getEyePosition().distanceTo(Vec3.atCenterOf(activeOreOrRockPos));
            if (oreDist > 3.9) {
                moveExec.tickNavigate(bot, activeOreOrRockPos, 2.2, false, true, true, 0.88, true, fallMit, arbiter);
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
            oreApproachNoProgressTicks = 0;
            int pickSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof PickaxeItem);
            if (pickSlot >= 0) {
                bot.getInventory().selected = HomesteadManager.promoteToHotbar(bot.getInventory(), pickSlot);
            }
            moveExec.tickProgressiveMineBlock(bot, level, gaze, activeOreOrRockPos, arbiter, "autonomy_cave_mine", true);
            if (level.getBlockState(activeOreOrRockPos).isAir()) {
                recordSelfHarvestSpot(activeOreOrRockPos);
                pickupDropsAround(level, bot, activeOreOrRockPos, 3.2);
                AgentTelemetryProbe.record("AUTONOMY", "CAVE_MINE_EXPOSED", 800L,
                    "res=" + wanted.name() + " pos=" + activeOreOrRockPos.toShortString());
                activeOreOrRockPos = null;
                markProgress();
                // Complete standalone cave expedition once a healthy haul of iron ore / raw iron is collected
                if (activeProject != null && activeProject.kind() == ProjectKind.CAVE_EXPEDITION
                    && countSmeltableIronCarried(bot.getInventory()) >= 8) {
                    completeCurrentProject(bot, 0.55);
                }
            }
            return;
        }

        // 2b. Continue active Geological Prior STAIR_DOWN excavation if running
        // CRITICAL: Only refresh markProgress() on REAL block break / step advancement (never hide zero-progress sand loops!)
        if (subNav.getMode() == SubterraneanNavigator.Mode.STAIR_DOWN_EXCAVATE) {
            if (subNav.tickGeologicalExcavation(level, bot, moveExec, fallMit, gaze, arbiter)) {
                BlockPos minedValuable = subNav.consumeLastBrokenValuablePos();
                if (minedValuable != null) {
                    recordSelfHarvestSpot(minedValuable, 6.5, 45);
                }
                if (subNav.consumeRealProgress()) {
                    markProgress();
                }
                return;
            }
        }

        // 3. No exposed target right here -> search for a Natural Cave Mouth / Exposed Rock Passage (even for COBBLESTONE!)
        if (caveWaypointPos != null && (bot.position().distanceTo(Vec3.atBottomCenterOf(caveWaypointPos)) <= 2.2 || --caveWaypointTimeout <= 0)) {
            caveWaypointPos = null;
        }
        if (caveWaypointPos == null) {
            caveWaypointPos = findNaturalCaveWaypoint(level, bot, 28);
            caveWaypointTimeout = 180;
            if (caveWaypointPos != null) {
                AgentTelemetryProbe.record("AUTONOMY", "CAVE_DESCEND_WAYPOINT", 2_500L,
                    "pos=" + caveWaypointPos.toShortString());
            }
        }
        if (caveWaypointPos != null) {
            moveExec.tickNavigate(bot, caveWaypointPos, 1.8, false, true, true, 0.85, true, fallMit, arbiter);
            return;
        }

        // 4. Spatial Geological Prior (Zero X-Ray & Gravity-Safe):
        //    Only excavate downward on stable solid dirt/rock away from recently abandoned dead-end shafts!
        if (!isNearAbandonedShaft(bot.blockPosition()) && subNav.beginGeologicalExcavation(level, bot, wanted)) {
            return;
        }

        // If trapped underground where excavation is blocked by sand/water/intrusion -> escape upward FIRST!
        if (SubterraneanNavigator.isUndergroundOrDeepPit(level, bot) && !subNav.isEscapeExhausted()) {
            subNav.beginEscapeToSurface(bot, "excavation_unstable_escape");
            return;
        }

        // Otherwise commute to stable rocky wilderness away from beaches/claims!
        if (tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            return;
        }
        abortCurrentProject(bot, "no_natural_cave_in_range", true);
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
                EphemeralBlockTracker.recordSelfCaveTorch(level, target);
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
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos best = null;
        double bestScore = -1e9;

        // Spiral outward & strictly enforce SubjectiveWorldView + true LOS (ZERO wall-piercing cave X-Ray!)
        for (int r = 1; r <= radius; r++) {
            if (best != null && r > 8) break;
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = -6; dy <= 5; dy++) {
                        BlockPos p = origin.offset(dx, dy, dz);
                        BlockState st = level.getBlockState(p);
                        if (!matchesMineResource(st, wanted)) continue;
                        if (!isExposedToCaveOrSurfaceAir(level, p)) continue;
                        if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                            && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                            continue;
                        }
                        if (!CompatBridge.canEditClaim(bot, p)) continue;
                        if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, p, st)) continue;
                        if (wv.sampleAnthropicPotential(level, p) >= 0.22) continue;
                        if (homesteadOf(bot).isOwnedBlockPos(p)) continue;

                        double score = 20.0 - Math.sqrt(p.distSqr(origin));
                        if (score > bestScore) {
                            bestScore = score;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean isNearAbandonedShaft(BlockPos pos) {
        long now = System.currentTimeMillis();
        abandonedShaftRegions.entrySet().removeIf(e -> e.getValue() <= now);
        for (BlockPos bad : abandonedShaftRegions.keySet()) {
            double dx = pos.getX() - bad.getX();
            double dz = pos.getZ() - bad.getZ();
            if (dx * dx + dz * dz <= 24.0 * 24.0) return true;
        }
        return false;
    }

    @Nullable
    private BlockPos findNaturalCaveWaypoint(ServerLevel level, AgentPlayer bot, int radius) {
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos best = null;
        double bestScore = -1e9;

        for (int i = 0; i < 40; i++) {
            int dx = bot.getRandom().nextInt(radius * 2 + 1) - radius;
            int dz = bot.getRandom().nextInt(radius * 2 + 1) - radius;
            if (dx * dx + dz * dz < 25) continue;
            for (int dy = 2; dy >= -14; dy -= 2) {
                BlockPos p = origin.offset(dx, dy, dz);
                if (!level.hasChunkAt(p)) continue;
                if (isNearAbandonedShaft(p)) continue;
                // Strictly require SubjectiveWorldView known sector or direct visual line (NO X-Ray to unseen y=50 caves!)
                if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                    && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                    continue;
                }
                if (!Pathfinder.isStandable(level, p, false) || Pathfinder.isHazard(level, p) || Pathfinder.isWater(level, p)) {
                    continue;
                }
                if (level.canSeeSky(p)) continue; // Must be under a rock roof / overhang!
                int sky = level.getBrightness(LightLayer.SKY, p);
                if (sky > 9) continue;
                BlockState floor = level.getBlockState(p.below());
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

    private static boolean isExposedToCaveOrSurfaceAir(ServerLevel level, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockState adj = level.getBlockState(pos.relative(d));
            if (adj.isAir() || adj.getCollisionShape(level, pos.relative(d)).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesMineResource(BlockState st, TechTreePlanner.MineResource wanted) {
        if (st.isAir()) return false;
        if (wanted != TechTreePlanner.MineResource.GRAVEL && wanted != TechTreePlanner.MineResource.COBWEB && isDiamondOre(st)) {
            return true; // Opportunistically harvest exposed diamonds during ore expeditions!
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

    // =========================================================================
    // Multi-Source Raw Material Gatherers (Bow / Arrow / Shield / Leather Chains)
    // =========================================================================

    /**
     * Multi-source STRING acquisition (100% player-symmetric, zero wallhack):
     * 1) Visible dropped string -> 2) Visually exposed natural COBWEB -> 3) Visible Spider/CaveSpider hunt
     * -> 4) Opportunistic open-water fishing if rod carried -> 5) Wilderness exploration.
     */
    private void tickGatherString(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(level, bot, Items.STRING, moveExec, fallMit, arbiter)) return;

        // Source 2: Visually exposed natural cobwebs (caves/mineshafts) broken with sword/shears!
        BlockPos cobweb = findExposedNaturalResource(level, bot, TechTreePlanner.MineResource.COBWEB, 22);
        if (cobweb != null) {
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(cobweb)) > 4.0) {
                moveExec.tickNavigate(bot, cobweb, 2.0, false, false, false, 0.88, true, fallMit, arbiter);
            } else {
                int swordOrShear = HomesteadManager.findItemInInventory(bot.getInventory(),
                    s -> s.getItem() instanceof SwordItem || s.getItem() instanceof ShearsItem);
                if (swordOrShear >= 0) {
                    bot.getInventory().selected = HomesteadManager.promoteToHotbar(bot.getInventory(), swordOrShear);
                }
                moveExec.tickProgressiveMineBlock(bot, level, gaze, cobweb, arbiter, "gather_cobweb_string", true, true);
                if (level.getBlockState(cobweb).isAir()) {
                    recordSelfHarvestSpot(cobweb);
                    pickupDropsAround(level, bot, cobweb, 3.2);
                    markProgress();
                }
            }
            return;
        }

        // Source 3: Visually perceived Spider / CaveSpider (night or caves, healthy & armed)
        if (bot.getHealth() >= 12.0f && bestToolTier(bot.getInventory(), SwordItem.class) >= 1.0) {
            if (tryHuntEntityForDrop(level, bot, Spider.class, false, moveExec, fallMit, gaze, arbiter)) {
                return;
            }
        }

        // Source 4: Opportunistic open-water fishing during calm daytime if carrying a rod
        if (HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof FishingRodItem) >= 0
            && !level.dimensionType().ultraWarm() && cachedFishingSpot != null) {
            tickLeisureFishing(level, bot, moveExec, fallMit, gaze, arbiter);
            return;
        }

        // Source 5: Roam outward to find caves/spiders/cobwebs
        if (!tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            abortCurrentProject(bot, "no_string_source_found", true);
        }
    }

    /**
     * Multi-source FLINT acquisition (100% vanilla player method):
     * 1) Visible dropped flint -> 2) Place & re-mine carried GRAVEL on safe wilderness tile with Shovel bootstrap
     * -> 3) Visually exposed natural GRAVEL outcrops -> 4) Wilderness exploration toward riverbanks/caves.
     */
    private void tickGatherFlint(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(level, bot, Items.FLINT, moveExec, fallMit, arbiter)) return;

        // Tool-first prerequisite: craft highest immediately available Shovel before digging gravel!
        if (tryBootstrapToolBeforeHarvest(level, bot, SHOVEL_TIERS, ShovelItem.class, 1.0,
            TechTreePlanner.StepKind.EXPLORE_CAVE_MINE, moveExec, fallMit, gaze, arbiter)) {
            return;
        }

        // Source 2: Active or new gravel re-mine cycle (place carried gravel block -> break -> repeat until flint!)
        if (gravelReminePos != null) {
            BlockState gs = level.getBlockState(gravelReminePos);
            if (gs.is(Blocks.GRAVEL) && bot.blockPosition().distSqr(gravelReminePos) <= 25.0) {
                if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(gravelReminePos)) > 4.0) {
                    moveExec.tickNavigate(bot, gravelReminePos, 1.8, false, false, false, 0.88, false, fallMit, arbiter);
                } else {
                    moveExec.tickProgressiveMineBlock(bot, level, gaze, gravelReminePos, arbiter, "remine_gravel_flint", true, true);
                    if (level.getBlockState(gravelReminePos).isAir()) {
                        recordSelfHarvestSpot(gravelReminePos);
                        pickupDropsAround(level, bot, gravelReminePos, 3.2);
                        gravelReminePos = null;
                        markProgress();
                    }
                }
                return;
            }
            gravelReminePos = null;
        }

        int gravelSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.GRAVEL));
        if (gravelSlot >= 0) {
            BlockPos placeSpot = findAdjacentWorkstationSpot(level, bot);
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
                    var hit = new net.minecraft.world.phys.BlockHitResult(hitVec, Direction.UP, support, false);
                    var res = bot.gameMode.useItemOn(bot, level, st, InteractionHand.MAIN_HAND, hit);
                    if (res.consumesAction() && level.getBlockState(placeSpot).is(Blocks.GRAVEL)) {
                        bot.swing(InteractionHand.MAIN_HAND, true);
                        gravelReminePos = placeSpot.immutable();
                        EphemeralBlockTracker.recordPlacedBlock(level, placeSpot, level.getBlockState(placeSpot), "gravel_flint_remine");
                        markProgress();
                    }
                });
                return;
            }
        }

        // Source 3: Visually exposed natural gravel veins (riverbeds / caves)
        BlockPos gravelPos = findExposedNaturalResource(level, bot, TechTreePlanner.MineResource.GRAVEL, 22);
        if (gravelPos != null) {
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(gravelPos)) > 4.0) {
                moveExec.tickNavigate(bot, gravelPos, 2.0, false, false, false, 0.88, true, fallMit, arbiter);
            } else {
                moveExec.tickProgressiveMineBlock(bot, level, gaze, gravelPos, arbiter, "mine_natural_gravel", true, true);
                if (level.getBlockState(gravelPos).isAir()) {
                    recordSelfHarvestSpot(gravelPos);
                    pickupDropsAround(level, bot, gravelPos, 3.2);
                    markProgress();
                }
            }
            return;
        }

        // Source 4: Roam outward to discover riverbanks / gravel outcrops
        if (!tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            abortCurrentProject(bot, "no_gravel_for_flint", true);
        }
    }

    /**
     * Multi-source FEATHER acquisition (humane wild adult chickens only, zero farm griefing):
     * 1) Visible dropped feathers -> 2) Wild, adult, unnamed, unclaimed, unfenced Chicken -> 3) Wilderness roam.
     */
    private void tickGatherFeather(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(level, bot, Items.FEATHER, moveExec, fallMit, arbiter)) return;
        if (tryHuntEntityForDrop(level, bot, Chicken.class, true, moveExec, fallMit, gaze, arbiter)) return;
        if (!tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            abortCurrentProject(bot, "no_wild_chicken_for_feather", true);
        }
    }

    /**
     * Multi-source LEATHER acquisition (wild adult unfenced cows only, zero farm griefing):
     * 1) Visible dropped leather -> 2) Wild, adult, unnamed, unclaimed, unfenced Cow -> 3) Wilderness roam.
     */
    private void tickGatherLeather(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (tryPickupVisibleItemDrop(level, bot, Items.LEATHER, moveExec, fallMit, arbiter)) return;
        if (tryHuntEntityForDrop(level, bot, Cow.class, true, moveExec, fallMit, gaze, arbiter)) return;
        if (!tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
            abortCurrentProject(bot, "no_wild_cow_for_leather", true);
        }
    }

    private boolean tryPickupVisibleItemDrop(
        ServerLevel level, AgentPlayer bot, Item wantedItem,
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
            if (!canInventoryAccept(bot.getInventory(), nearest.getItem())) {
                HomesteadManager.ensureL2CapacityFor(bot, nearest.getItem());
            }
            nearest.playerTouch(bot);
            markProgress();
        } else {
            moveExec.tickNavigate(bot, nearest.blockPosition(), 1.3, true, false, false, 0.90, true, fallMit, arbiter);
            if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) markProgress();
        }
        return true;
    }

    private <T extends LivingEntity> boolean tryHuntEntityForDrop(
        ServerLevel level, AgentPlayer bot, Class<T> entityClass, boolean passiveLivestockRules,
        MovementExecutor moveExec, FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        List<T> targets = level.getEntitiesOfClass(
            entityClass, bot.getBoundingBox().inflate(26.0, 6.0, 26.0),
            e -> e.isAlive()
                && TacticalBlackboard.canPerceiveEntityVisually(bot, e) > 0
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
                    recordSelfHarvestSpot(target.blockPosition(), 6.0, 40);
                    markProgress();
                }
            });
        } else {
            moveExec.tickNavigate(bot, target.blockPosition(), 1.8, true, false, false, 0.90, true, fallMit, arbiter);
            if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) markProgress();
        }
        return true;
    }

    private static boolean isDiamondOre(BlockState st) {
        return st.is(Blocks.DIAMOND_ORE) || st.is(Blocks.DEEPSLATE_DIAMOND_ORE);
    }

    private static boolean isNaturalCaveRock(BlockState st) {
        return st.is(Blocks.STONE) || st.is(Blocks.DEEPSLATE) || st.is(Blocks.TUFF)
            || st.is(Blocks.ANDESITE) || st.is(Blocks.DIORITE) || st.is(Blocks.GRANITE) || st.is(Blocks.GRAVEL);
    }

    // =========================================================================
    // Open-Water Physics Fishing (Bobber Plunge Observation + Human Reflex)
    // =========================================================================

    private void tickLeisureFishing(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        int rodSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof FishingRodItem);
        if (rodSlot < 0) {
            abortCurrentProject(bot, "missing_fishing_rod", false);
            return;
        }

        if (fishingShorePos == null || fishingWaterPos == null) {
            FishingSpotPair pair = cachedFishingSpot != null
                && cachedFishingSpot.shore().distSqr(bot.blockPosition()) <= 36.0 * 36.0
                ? cachedFishingSpot
                : findBestOpenWaterFishingPair(level, bot, 28);
            if (pair == null) {
                abortCurrentProject(bot, "no_open_water_shore", true);
                return;
            }
            fishingShorePos = pair.shore();
            fishingWaterPos = pair.water();
            cachedFishingSpot = pair;
            fishCaughtThisSession = 0;
        }

        // Strictly require standing on the dry shoreline bank (!isInWater && onGround) within 0.85m BEFORE casting!
        if (bot.isInWater() || !bot.onGround()
            || bot.position().distanceTo(Vec3.atBottomCenterOf(fishingShorePos)) > 0.95) {
            if (bot.fishing != null) {
                submitReelOrCastRod(level, bot, rodSlot, arbiter, null);
            }
            moveExec.tickNavigate(bot, fishingShorePos, 0.55, false, false, false, 0.86, true, fallMit, arbiter);
            return;
        }

        // Ballistic cast elevation: aim slightly above horizon so the bobber arcs cleanly 6..9m out into open water!
        double castHorizDist = Math.hypot(fishingWaterPos.getX() - fishingShorePos.getX(), fishingWaterPos.getZ() - fishingShorePos.getZ());
        Vec3 castAimPoint = Vec3.atCenterOf(fishingWaterPos).add(0, Math.max(1.2, castHorizDist * 0.28), 0);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 0, "fishing_watch_bobber", () -> {
            Vec3 aim = bot.fishing != null ? bot.fishing.position().add(0, 0.10, 0) : castAimPoint;
            gaze.trackPoint(bot, aim, 0.58f, false);
        });

        if (fishingRecastCooldown > 0) {
            fishingRecastCooldown--;
            pickupDropsAround(level, bot, bot.blockPosition(), 4.2);
            return;
        }

        FishingHook hook = bot.fishing;
        if (hook == null || !hook.isAlive()) {
            // Wait until spring-damper gaze is cleanly aligned with the ballistic cast angle before casting!
            Vec3 toWater = castAimPoint.subtract(bot.getEyePosition());
            double hDist = Math.hypot(toWater.x, toWater.z);
            float wantYaw = (float) Math.toDegrees(Math.atan2(-toWater.x, toWater.z));
            float yawDiff = Math.abs(net.minecraft.util.Mth.wrapDegrees(wantYaw - bot.getYRot()));
            if (hDist > 0.5 && yawDiff > 12.0f) {
                return;
            }
            fishingHookAgeTicks = 0;
            fishingBiteQueuedThisDip = false;
            submitReelOrCastRod(level, bot, rodSlot, arbiter, () -> {
                fishingRecastCooldown = 16;
                markProgress();
                AgentTelemetryProbe.record("AUTONOMY", "FISHING_CAST", 2_000L,
                    "shore=" + fishingShorePos.toShortString() + " water=" + fishingWaterPos.toShortString());
            });
            return;
        }

        fishingHookAgeTicks++;
        markProgress(); // Actively waiting by the river with bobber in water is valid calm progress

        // CRITICAL VANILLA PHYSICS: While floating in FishHookState.BOBBING, Entity.isInWater() is often FALSE!
        // Vanilla FishingHook itself checks FluidState at blockPosition() (and blockPosition().below() at surface crest).
        boolean bobberInWater = isHookFloatingInWater(level, hook);

        // Re-cast ONLY if the bobber genuinely snagged on dry land/ground (not water!) or timed out (>45s)
        if ((fishingHookAgeTicks > 55 && !bobberInWater) || fishingHookAgeTicks > 900) {
            submitReelOrCastRod(level, bot, rodSlot, arbiter, () -> {
                fishingRecastCooldown = 22;
                if (!bobberInWater && ++fishingConsecutiveDryMisses >= 2) {
                    // Bad cast spot (overshot narrow creek or hit ledge) -> relocate fishing spot cleanly!
                    fishingShorePos = null;
                    fishingWaterPos = null;
                    fishingConsecutiveDryMisses = 0;
                    abortCurrentProject(bot, "fishing_spot_obstructed", true);
                }
            });
            return;
        }
        if (bobberInWater) {
            fishingConsecutiveDryMisses = 0;
        }

        // Purely observable bobber physics (zero reflection!): vanilla bite applies a sudden downward impulse (vy <= -0.055)
        // when the bobber plunges underwater. Route the visual splash cue through the unified PerceptionQueue!
        long nowMs = System.currentTimeMillis();
        PerceptionQueue pq = bot.getController().getTacticalBlackboard().perceptionQueue;
        double bobberVy = hook.getDeltaMovement().y;
        boolean bobberPlunging = fishingHookAgeTicks > 25 && bobberInWater && bobberVy < -0.055;
        if (bobberPlunging && !fishingBiteQueuedThisDip
            && SubjectiveWorldView.hasTrueVisualLine(bot, hook.position().add(0, 0.12, 0))) {
            boolean frontal = SubjectiveWorldView.classifyVisionCone(bot, hook.position()) >= 2;
            pq.observe(PerceptionQueue.EventType.FISHING_BOBBER_BITE, hook.getUUID(), hook.position(), frontal, (float) Math.abs(bobberVy), nowMs);
            fishingBiteQueuedThisDip = true;
            AgentTelemetryProbe.record("AUTONOMY", "FISHING_BITE_OBSERVED", 500L,
                "age=" + fishingHookAgeTicks + " vy=" + String.format("%.3f", bobberVy));
        } else if (bobberVy >= -0.015) {
            fishingBiteQueuedThisDip = false;
        }

        if (pq.consumePerceivedBobberBite(nowMs, 1_800L)) {
            Vec3 hookSnapshot = hook.position();
            submitReelOrCastRod(level, bot, rodSlot, arbiter, () -> {
                // Fish arcs from hook toward bot: center loot sweep at midpoint with 9.5m radius & 75 ticks
                BlockPos midLootSpot = BlockPos.containing(bot.position().add(hookSnapshot).scale(0.5));
                recordSelfHarvestSpot(midLootSpot, 9.5, 75);
                fishCaughtThisSession++;
                fishingRecastCooldown = 28;
                fishingBiteQueuedThisDip = false;
                AgentTelemetryProbe.record("AUTONOMY", "FISHING_REEL_CATCH", 0L,
                    "catches=" + fishCaughtThisSession + " lootCenter=" + midLootSpot.toShortString());
                if (fishCaughtThisSession >= 3) {
                    completeCurrentProject(bot, 0.70);
                }
            });
        }
    }

    private static boolean isHookFloatingInWater(ServerLevel level, FishingHook hook) {
        BlockPos hp = hook.blockPosition();
        return hook.isInWater()
            || level.getFluidState(hp).is(FluidTags.WATER)
            || level.getFluidState(hp.below()).is(FluidTags.WATER);
    }

    private void submitReelOrCastRod(
        ServerLevel level, AgentPlayer bot, int rodInvSlot, ChannelArbiter arbiter, @Nullable Runnable onExecuted
    ) {
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 48, 2, "fishing_rod", true, () -> {
            int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), rodInvSlot);
            bot.getInventory().selected = hot;
            ItemStack rod = bot.getInventory().getItem(hot);
            if (rod.getItem() instanceof FishingRodItem) {
                bot.gameMode.useItem(bot, level, rod, InteractionHand.MAIN_HAND);
                bot.swing(InteractionHand.MAIN_HAND, true);
                if (onExecuted != null) onExecuted.run();
            }
        });
    }

    // =========================================================================
    // Humane Sheep Shearing, Homestead Building, Storage & Night Bed Sleep
    // =========================================================================

    private void tickHumaneSheepShearing(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec,
        FallMitigation fallMit, GazeController gaze, ChannelArbiter arbiter
    ) {
        int shearSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof ShearsItem);
        if (shearSlot < 0) {
            abortCurrentProject(bot, "missing_shears", true);
            return;
        }

        List<Sheep> flock = level.getEntitiesOfClass(Sheep.class, bot.getBoundingBox().inflate(28.0, 8.0, 28.0),
            s -> s.isAlive() && s.readyForShearing() && CompatBridge.canInteractEntityInClaim(bot, s));
        if (flock.isEmpty()) {
            abortCurrentProject(bot, "no_woolly_sheep_nearby", true);
            return;
        }
        flock.sort(Comparator.comparingDouble(bot::distanceToSqr));
        Sheep target = flock.get(0);

        if (bot.distanceTo(target) > 2.8) {
            moveExec.tickNavigate(bot, target.blockPosition(), 1.8, false, false, false, 0.88, true, fallMit, arbiter);
            return;
        }

        int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), shearSlot);
        bot.getInventory().selected = hot;
        ItemStack shears = bot.getInventory().getItem(hot);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 0, "look_sheep",
            () -> gaze.trackPoint(bot, target.position().add(0, 0.6, 0), 0.65f, false));
        target.shear(level, SoundSource.PLAYERS, shears);
        shears.hurtAndBreak(1, bot, EquipmentSlot.MAINHAND);
        bot.swing(InteractionHand.MAIN_HAND, true);
        pickupDropsAround(level, bot, target.blockPosition(), 3.5);
        markProgress();
        stepActionCooldown = 12;
        AgentTelemetryProbe.record("AUTONOMY", "SHEAR_SHEEP", 500L, "pos=" + target.blockPosition().toShortString());
    }

    private void tickEstablishHomestead(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        HomesteadManager hm = homesteadOf(bot);
        if (hm.hasHomestead()) {
            tickUpgradeHomestead(level, bot, moveExec, fallMit, arbiter);
            return;
        }
        Inventory inv = bot.getInventory();
        // Ensure we have a chest (running DAG step directly under establish_homestead so cooldowns propagate cleanly!)
        if (HomesteadManager.findItemInInventory(inv, s -> s.is(Items.CHEST) || s.is(Items.BARREL)) < 0) {
            TechTreePlanner.PlanStep cStep = TechTreePlanner.planForItem(level, bot, Items.CHEST, 1, false);
            if (cStep.kind() != TechTreePlanner.StepKind.ALREADY_HAVE) {
                executePlanStep(level, bot, cStep, moveExec, fallMit, bot.getController().getGaze(), arbiter);
                return;
            }
        }
        if (HomesteadManager.countShellBlocks(inv) < 24) {
            tickSustainableWoodHarvest(level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter);
            TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
            return;
        }

        // Decouple Exploration Freedom from Homestead Anchoring:
        // Roaming/fishing/mining is unrestricted, but establishing a persistent homestead returns to the
        // primary Home's suburban ring (32..110m from Christmas tree/Home) before scouting a site!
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
                    markProgress();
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
            if (tickWildernessCommute(level, bot, moveExec, fallMit, arbiter)) {
                return;
            }
            abortCurrentProject(bot, "no_flat_unclaimed_homestead_site", true);
            return;
        }
        hm.commitActiveSite(site);
        markProgress();
        AgentTelemetryProbe.record("HOMESTEAD", "ESTABLISH_SITE", 0L, "anchor=" + site.anchorPos().toShortString());
    }

    private void tickUpgradeHomestead(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        HomesteadManager hm = homesteadOf(bot);
        if (!hm.hasHomestead()) {
            abortCurrentProject(bot, "no_homestead", false);
            return;
        }
        Inventory inv = bot.getInventory();
        int missingEnclosure = hm.countMissingEnclosureBlocks(level);
        boolean needDoor = hm.getOwnedDoorPos() == null
            && HomesteadManager.findItemInInventory(inv,
                s -> s.getItem() instanceof net.minecraft.world.item.BlockItem bi
                    && bi.getBlock() instanceof DoorBlock && !s.is(Items.IRON_DOOR)) < 0;

        // If enclosure is incomplete and we are out of shell blocks, withdraw from L3 chest ONLY if it holds >= 8 blocks;
        // otherwise skip pointless trips for 2 scraps and chop wild wood + craft planks directly!
        int carriedShell = HomesteadManager.countShellBlocks(inv);
        if (missingEnclosure > 0 && carriedShell < Math.min(16, missingEnclosure)) {
            BlockPos chestPos = hm.getOwnedChestPos();
            int chestShellStock = hm.getBelievedItemCount(Items.COBBLESTONE)
                + hm.getBelievedItemCount(Items.OAK_PLANKS)
                + hm.getBelievedItemCount(Items.BIRCH_PLANKS)
                + hm.getBelievedItemCount(Items.SPRUCE_PLANKS)
                + hm.getBelievedItemCount(Items.COBBLED_DEEPSLATE);
            if (chestPos != null && chestShellStock >= 8) {
                if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(chestPos)) > 3.6) {
                    // Navigate to standable interior anchor (open through doorway!), NEVER the solid corner chestPos!
                    BlockPos navGoal = hm.getHomesteadAnchor() != null ? hm.getHomesteadAnchor() : chestPos;
                    moveExec.tickNavigate(bot, navGoal, 1.8, false, false, false, 0.90, true, fallMit, arbiter);
                    if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) markProgress();
                    return;
                }
                Container c = hm.openAndAuditOwnedChest(bot);
                if (c != null) {
                    int want = Math.min(48, missingEnclosure + 8);
                    hm.withdrawItemFromOpenedChest(bot, c, Items.COBBLESTONE, want);
                    hm.withdrawItemFromOpenedChest(bot, c, Items.OAK_PLANKS, want);
                    hm.withdrawItemFromOpenedChest(bot, c, Items.BIRCH_PLANKS, want);
                    hm.withdrawItemFromOpenedChest(bot, c, Items.SPRUCE_PLANKS, want);
                    hm.withdrawItemFromOpenedChest(bot, c, Items.COBBLED_DEEPSLATE, want);
                    markProgress();
                    stepActionCooldown = 8;
                    return;
                }
            }
            // Otherwise autonomously gather wild wood and craft planks to finish walls & roof!
            tickSustainableWoodHarvest(level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter);
            TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
            return;
        }

        // Craft a wooden door if the cabin has no door yet
        if (needDoor) {
            TechTreePlanner.PlanStep doorStep = TechTreePlanner.planForItem(level, bot, Items.OAK_DOOR, 1, false);
            if (doorStep.kind() != TechTreePlanner.StepKind.ALREADY_HAVE && doorStep.kind() != TechTreePlanner.StepKind.UNREACHABLE) {
                executePlanStep(level, bot, doorStep, moveExec, fallMit, bot.getController().getGaze(), arbiter);
                return;
            }
        }

        // Build all stations, walls, door, lighting, and roof (shellOptional = false so we never declare done half-built!)
        HomesteadManager.SiteSnapshot active = hm.getActiveSiteInternal();
        if (active != null && hm.tickBuildSiteStep(bot, active, moveExec, fallMit, arbiter, false)) {
            if (hm.consumeBuildStepProgress() || bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) {
                markProgress();
            }
            return;
        }
        if (hm.countMissingEnclosureBlocks(level) > 0) {
            // Still missing shell blocks (e.g. ran out right on the roof) -> loop back into gathering on next tick!
            return;
        }
        completeCurrentProject(bot, 0.45);
    }

    private void tickStoreSurplusL3(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        HomesteadManager hm = homesteadOf(bot);
        BlockPos cp = hm.getOwnedChestPos();
        if (cp == null) {
            abortCurrentProject(bot, "no_owned_chest", false);
            return;
        }
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(cp)) > 3.6) {
            moveExec.tickNavigate(bot, cp, 2.0, false, false, false, 0.90, true, fallMit, arbiter);
            return;
        }
        Container c = hm.openAndAuditOwnedChest(bot);
        if (c != null) {
            hm.depositSurplusIntoOpenedChest(bot, c);
            completeCurrentProject(bot, 0.40);
        } else {
            abortCurrentProject(bot, "chest_inaccessible", true);
        }
    }

    private void tickSleepAtHomestead(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        HomesteadManager hm = homesteadOf(bot);
        BlockPos bedHead = hm.getOwnedBedHeadPos();
        if (bedHead == null || !(level.getBlockState(bedHead).getBlock() instanceof BedBlock)) {
            abortCurrentProject(bot, "bed_missing", false);
            return;
        }

        if (bot.isSleeping()) {
            sleepingTicks++;
            markProgress();
            long tod = level.getDayTime() % 24000L;
            boolean morning = !level.isThundering() && (tod < 12500L || tod > 23450L);
            // Wake up cleanly at morning OR after 14s if multiplayer teammates aren't sleeping!
            if (morning || sleepingTicks >= 280) {
                bot.stopSleepInBed(true, true);
                lastNightSleepAttemptDay = level.getDayTime() / 24000L;
                sleepingTicks = 0;
                completeCurrentProject(bot, 0.65);
            }
            return;
        }

        if (bot.position().distanceTo(Vec3.atBottomCenterOf(bedHead)) > 2.6) {
            moveExec.tickNavigate(bot, bedHead, 1.8, false, false, false, 0.88, true, fallMit, arbiter);
            return;
        }

        // Close cabin door for safety before sleeping!
        BlockPos doorPos = hm.hasHomestead() ? findNearbyDoor(level, bedHead, 4) : null;
        if (doorPos != null) {
            BlockState ds = level.getBlockState(doorPos);
            if (ds.getBlock() instanceof DoorBlock db && db.isOpen(ds)) {
                db.setOpen(bot, level, ds, doorPos, false);
            }
        }

        var res = bot.startSleepInBed(bedHead);
        if (res.right().isPresent()) {
            sleepingTicks = 1;
            markProgress();
            AgentTelemetryProbe.record("AUTONOMY", "BED_SLEEP_START", 0L, "bed=" + bedHead.toShortString());
        } else {
            lastNightSleepAttemptDay = level.getDayTime() / 24000L;
            abortCurrentProject(bot, "cannot_sleep_now", false);
        }
    }

    // =========================================================================
    // Low-Frequency System 2 Endogenous Reflection & Utility Helpers
    // =========================================================================

    private void emitIdleReflectionToBrain(AgentPlayer bot, List<FrontierOption> options) {
        ServerLevel level = bot.serverLevel();
        List<ServerPlayer> nearPlayers = level.getEntitiesOfClass(ServerPlayer.class,
            bot.getBoundingBox().inflate(24.0, 10.0, 24.0),
            p -> p.isAlive() && !(p instanceof AgentPlayer) && TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, p));

        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(5, options.size()); i++) {
            FrontierOption o = options.get(i);
            JsonObject jo = new JsonObject();
            jo.addProperty("id", o.id());
            jo.addProperty("title", o.title());
            jo.addProperty("utility", Math.round(o.utility() * 100.0) / 100.0);
            jo.addProperty("rationale", o.rationale());
            arr.add(jo);
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("homestead", homesteadOf(bot).describeStatus());
        payload.addProperty("hasNearbyPlayer", !nearPlayers.isEmpty());
        if (!nearPlayers.isEmpty()) {
            payload.addProperty("nearbyPlayerName", nearPlayers.get(0).getGameProfile().getName());
        }
        payload.add("frontier", arr);
        BridgeServer.emitIdleReflectionEvent(bot, payload);
    }

    private void startProject(AgentPlayer bot, FrontierOption opt, String source) {
        activeProject = opt;
        projectStartedAtMs = System.currentTimeMillis();
        lastProgressAtMs = projectStartedAtMs;
        resetTreeHarvestSession();
        wildernessRoamPos = null;
        wildernessRoamHops = 0;
        activeOreOrRockPos = null;
        caveWaypointPos = null;
        fishingShorePos = null;
        fishingWaterPos = null;
        gravelReminePos = null;
        sleepingTicks = 0;
        AgentTelemetryProbe.record("AUTONOMY", "PROJECT_START", 0L,
            "id=" + opt.id() + " u=" + String.format("%.2f", opt.utility()) + " src=" + source);
    }

    private void completeCurrentProject(AgentPlayer bot, double satiationDelta) {
        if (activeProject == null) return;
        String id = activeProject.id();
        satiationMap.merge(id, satiationDelta, Double::sum);
        AgentTelemetryProbe.record("AUTONOMY", "PROJECT_DONE", 0L, "id=" + id);
        activeProject = null;
        cachedFrontier = List.of();
        frontierEvalCooldown = 10;
        calmIdleTicks = 30;
    }

    private void abortCurrentProject(AgentPlayer bot, String reason, boolean applyCooldown) {
        if (activeProject == null) return;
        String id = activeProject.id();
        if (applyCooldown) {
            projectCooldownUntilMs.put(id, System.currentTimeMillis() + 4 * 60_000L);
        }
        AgentTelemetryProbe.record("AUTONOMY", "PROJECT_ABORT", 500L, "id=" + id + " reason=" + reason);
        if (bot.fishing != null) {
            bot.fishing.discard();
        }
        activeProject = null;
        // CRITICAL: Immediately invalidate stale cachedFrontier so cooled-down project is NEVER re-picked!
        cachedFrontier = List.of();
        frontierEvalCooldown = 10;
    }

    private void markProgress() {
        lastProgressAtMs = System.currentTimeMillis();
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
        return TechTreePlanner.countCarried(inv, Items.RAW_IRON)
            + TechTreePlanner.countCarried(inv, Items.IRON_ORE)
            + TechTreePlanner.countCarried(inv, Items.DEEPSLATE_IRON_ORE);
    }

    private static int totalKnownIronEquivalent(HomesteadManager hm, Inventory inv) {
        return TechTreePlanner.countCarried(inv, Items.IRON_INGOT)
            + countSmeltableIronCarried(inv)
            + hm.getBelievedItemCount(Items.IRON_INGOT)
            + hm.getBelievedItemCount(Items.RAW_IRON)
            + hm.getBelievedItemCount(Items.IRON_ORE)
            + hm.getBelievedItemCount(Items.DEEPSLATE_IRON_ORE);
    }

    private static double bestToolTier(Inventory inv, Class<?> itemClass) {
        double best = 0.0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && itemClass.isInstance(st.getItem())) {
                best = Math.max(best, HomesteadManager.toolTierScore(st));
            }
        }
        return best;
    }

    private static boolean isFullIronOrBetterArmor(AgentPlayer bot) {
        return TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.HEAD)) >= 4
            && TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.CHEST)) >= 4
            && TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.LEGS)) >= 4
            && TechTreePlanner.armorTierScore(bot.getItemBySlot(EquipmentSlot.FEET)) >= 4;
    }

    /**
     * Joint Shore & Open-Water Sky-Exposed Fishing Spot Solver:
     * 1. Strongly prefers low, natural dry banks right at waterline (dy = +1 over water) with open sky overhead,
     *    heavily penalizing elevated pillars/gazebos where caught fish snag ledges and drop back into water.
     * 2. For each dry bank, probes 12 outward cast bearings (5.5..10.5m from shore) to maximize:
     *    - Full 3x3 unobstructed sky exposure above the water (canSeeSky -> full bite rate, never under bridges!);
     *    - Full vanilla 5x5 Open-Water clearance (depth >= 2 water + 2 air above -> openWater=true treasure table!);
     *    - Distance away from shoreline/pillars (prefers casting out into the wide lake center!).
     */
    @Nullable
    private static FishingSpotPair findBestOpenWaterFishingPair(ServerLevel level, AgentPlayer bot, int radius) {
        long deadlineNs = System.nanoTime() + 1_300_000L; // Hard 1.3ms budget to prevent SLOW_TICK!
        BlockPos origin = bot.blockPosition();
        FishingSpotPair best = null;

        for (int dx = -radius; dx <= radius; dx += 4) {
            for (int dz = -radius; dz <= radius; dz += 4) {
                if (System.nanoTime() > deadlineNs) return best;
                int sx = origin.getX() + dx;
                int sz = origin.getZ() + dz;
                double surfY = Pathfinder.findBestSurfaceInColumn(level, sx, sz, origin.getY() - 6, origin.getY() + 6, origin.getY());
                if (Double.isNaN(surfY)) continue;
                BlockPos shore = new BlockPos(sx, (int) Math.floor(surfY + 0.01), sz);
                if (!Pathfinder.isStandable(level, shore, false)
                    || Pathfinder.isWater(level, shore) || Pathfinder.isWater(level, shore.below())
                    || Pathfinder.isHazard(level, shore) || !CompatBridge.canStayInClaim(bot, shore)) {
                    continue;
                }
                if (!level.getBlockState(shore.below()).isFaceSturdy(level, shore.below(), Direction.UP)) continue;

                // Quickly verify this bank is actually near water (within 2 blocks horizontally at y-1..y-2)
                int waterSurfaceY = detectNearbyWaterSurfaceY(level, shore);
                if (waterSurfaceY == Integer.MIN_VALUE) continue;

                int bankHeightAboveWater = shore.getY() - waterSurfaceY;
                if (bankHeightAboveWater < 1 || bankHeightAboveWater > 3) continue;

                double shoreBaseScore = (bankHeightAboveWater == 1 ? 10.0 : (bankHeightAboveWater == 2 ? 2.0 : -11.0))
                    + (level.canSeeSky(shore.above()) ? 5.0 : -4.0)
                    - Math.sqrt(shore.distSqr(origin)) * 0.25;

                // Probe 12 outward bearings at 6m & 9m out into open water!
                for (int b = 0; b < 12; b++) {
                    double ang = b * (Math.PI * 2.0 / 12.0);
                    double cos = Math.cos(ang), sin = Math.sin(ang);
                    for (double dist : new double[]{6.0, 9.0}) {
                        int wx = (int) Math.round(shore.getX() + cos * dist);
                        int wz = (int) Math.round(shore.getZ() + sin * dist);
                        BlockPos w = new BlockPos(wx, waterSurfaceY, wz);
                        if (!level.hasChunkAt(w)) continue;
                        if (!level.getFluidState(w).is(FluidTags.WATER) || !level.getBlockState(w.above()).isAir()) continue;
                        // Hard preference: target water center MUST have unobstructed sky overhead (never under bridges/roofs!)
                        if (!level.canSeeSky(w.above())) continue;

                        int open5x5 = countVanillaOpenWaterCells(level, w);
                        if (open5x5 < 9) continue; // Skip cramped 1-2 block puddles/ditches
                        int sky3x3 = countSkyExposed3x3(level, w);

                        // Verify unobstructed cast sightline from bank eye to water target
                        Vec3 eye = Vec3.atBottomCenterOf(shore).add(0, 0.75, 0);
                        Vec3 target = Vec3.atCenterOf(w).add(0, 0.55, 0);
                        var hit = level.clip(new net.minecraft.world.level.ClipContext(
                            eye, target, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                            net.minecraft.world.level.ClipContext.Fluid.NONE, bot
                        ));
                        if (hit.getType() != net.minecraft.world.phys.HitResult.Type.MISS
                            && hit.getBlockPos().distSqr(w) > 2.5) continue;

                        // Score strongly rewards: full 5x5 open water (+25), sky-exposed 3x3 (+9), casting further out (+dist*0.9)
                        double totalScore = shoreBaseScore + open5x5 * 1.15 + sky3x3 * 1.1 + dist * 0.9;
                        if (best == null || totalScore > best.score()) {
                            best = new FishingSpotPair(shore.immutable(), w.immutable(), totalScore);
                        }
                    }
                }
            }
        }
        return best;
    }

    private static int detectNearbyWaterSurfaceY(ServerLevel level, BlockPos shore) {
        for (int r = 1; r <= 2; r++) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos adj = shore.relative(d, r);
                for (int dy = -1; dy >= -3; dy--) {
                    BlockPos wp = adj.offset(0, dy, 0);
                    if (level.getFluidState(wp).is(FluidTags.WATER) && level.getBlockState(wp.above()).isAir()) {
                        return wp.getY();
                    }
                }
            }
        }
        return Integer.MIN_VALUE;
    }

    /** Counts how many of the 25 cells in the 5x5 square around {@code w} meet vanilla open-water clearance. */
    private static int countVanillaOpenWaterCells(ServerLevel level, BlockPos w) {
        int count = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                BlockPos p = w.offset(dx, 0, dz);
                if (level.getFluidState(p).is(FluidTags.WATER)
                    && level.getFluidState(p.below()).is(FluidTags.WATER)
                    && level.getBlockState(p.above()).isAir()
                    && level.getBlockState(p.above(2)).isAir()) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int countSkyExposed3x3(ServerLevel level, BlockPos w) {
        int count = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (level.canSeeSky(w.offset(dx, 1, dz))) count++;
            }
        }
        return count;
    }

    @Nullable
    private static BlockPos findAdjacentWorkstationSpot(ServerLevel level, AgentPlayer bot) {
        BlockPos origin = bot.blockPosition();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos p = origin.relative(d);
            if (level.getBlockState(p).canBeReplaced()
                && !Pathfinder.isWater(level, p)
                && level.getBlockState(p.below()).isFaceSturdy(level, p.below(), Direction.UP)
                && CompatBridge.canEditClaim(bot, p)) {
                return p;
            }
        }
        return null;
    }

    @Nullable
    private BlockPos findEmptyOrOwnedNearbyFurnace(ServerLevel level, AgentPlayer bot, int r) {
        long now = System.currentTimeMillis();
        knownOccupiedFurnaces.entrySet().removeIf(e -> e.getValue() <= now);
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(p);
                    if (!(st.getBlock() instanceof AbstractFurnaceBlock)) continue;
                    if (!CompatBridge.canEditClaim(bot, p)) continue;
                    if (!wv.isSectorKnown(p.getX(), p.getY(), p.getZ())
                        && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) continue;
                    if (knownOccupiedFurnaces.containsKey(p)) continue;
                    // Exterior-only check: skip lit furnaces belonging to others without X-raying slots!
                    boolean isOwned = p.equals(homesteadOf(bot).getOwnedFurnacePos()) || EphemeralBlockTracker.isSelfPlaced(level, p);
                    if (!isOwned && st.getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false)) continue;
                    return p.immutable();
                }
            }
        }
        return null;
    }

    @Nullable
    private static BlockPos findNearbyDoor(ServerLevel level, BlockPos center, int r) {
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (level.getBlockState(p).getBlock() instanceof DoorBlock) return p;
                }
            }
        }
        return null;
    }

    private static void pickupDropsAround(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(r));
        for (ItemEntity ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.4
                && !InventoryManager.wasRecentlyDroppedBySelf(ie.getUUID())) {
                ie.playerTouch(bot);
            }
        }
    }

    private static void pickupDropsAroundWithEviction(ServerLevel level, AgentPlayer bot, BlockPos center, double r) {
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(r));
        for (ItemEntity ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.6
                && !InventoryManager.wasRecentlyDroppedBySelf(ie.getUUID())
                && isTreeHarvestDrop(ie.getItem())) {
                if (!canInventoryAccept(bot.getInventory(), ie.getItem())) {
                    HomesteadManager.ensureL2CapacityFor(bot, ie.getItem());
                }
                ie.playerTouch(bot);
            }
        }
    }

    private static Item matchingSaplingForLog(Block logBlock) {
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

    private static int findSaplingSlot(Inventory inv, @Nullable Item preferred) {
        if (preferred != null) {
            int s = HomesteadManager.findItemInInventory(inv, st -> st.is(preferred));
            if (s >= 0) return s;
        }
        return HomesteadManager.findItemInInventory(inv, st -> st.is(ItemTags.SAPLINGS));
    }
}
