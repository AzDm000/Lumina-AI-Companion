package com.lumina.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * L3 Subjective Storage Disk Ledger, Topological Homestead Builder, & 4-Phase Autonomous Relocation Engine.
 *
 * <p>Core Principles:
 * 1. Non-Omniscient L3 Disk: {@code believedChestStock} is ONLY updated when Deepseek physically interacts
 *    with her owned container within reach. Remote crafting planning reads her subjective memory, never
 *    live {@link BlockEntity} state.
 * 2. Surprise Emergence on Audit ({@code Delta = Actual - Believed}):
 *    - Theft ({@code lossScore >= 5.0} or broken chest): updates belief, attributes eyewitness suspects
 *      (without cheating via server Ledger DB), raises {@code storageTrustDeficit} so she keeps valuables
 *      in L2 personal backpack instead of L3 chest, and accumulates {@code siteInsecurity} toward self-relocation.
 *    - Secret Gift ({@code gainScore >= 5.0}): triggers warm surprise discovery feedback.
 * 3. Topological Interaction Invariants:
 *    - Doorway + central interior corridor strictly reserved as {@code WALKWAY};
 *    - {@code Chest} keeps {@code y+1, y+2} clear ({@code !ChestBlock.isChestBlockedAt});
 *    - {@code Bed} verifies vanilla {@code BedBlock.findStandUpPosition} respawn legality;
 *    - Every workstation verifies unobstructed <= 3.2m interaction sightline from a reachable standable tile.
 * 4. 4-Phase Relocation ({@code SCOUT_SITE -> BUILD_NEW -> SHUTTLE_HAUL -> DISMANTLE_OLD}):
 *    Builds new base first, shuttles all furnace/chest items & functional blocks in 1..N trips, rebinds bed
 *    & HomeGravityField, then cleanly dismantles old shell top-down leaving zero ruins.</p>
 */
public final class HomesteadManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final double DISTRUST_HALF_LIFE_MS = 18.0 * 60.0 * 1000.0;
    private static final double INSECURITY_HALF_LIFE_MS = 35.0 * 60.0 * 1000.0;
    private static final ExecutorService SAVE_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LuminaAgent-HomesteadSave");
        t.setDaemon(true);
        return t;
    });

    public enum RelocatePhase {
        NONE,
        SCOUT_NEW_SITE,
        BUILD_NEW_BASE,
        SHUTTLE_TRANSFER,
        DISMANTLE_OLD_SHELL
    }

    public static final class PosDto {
        public int x, y, z;
        public PosDto() {}
        public PosDto(BlockPos p) { this.x = p.getX(); this.y = p.getY(); this.z = p.getZ(); }
        public BlockPos toPos() { return new BlockPos(x, y, z); }
    }

    public static final class PlacedBlockRecord {
        public int x, y, z;
        public String blockId;
        public String role; // FLOOR, WALL, ROOF, WINDOW, DOOR, TORCH, FUNCTIONAL

        public PlacedBlockRecord() {}
        public PlacedBlockRecord(BlockPos p, String blockId, String role) {
            this.x = p.getX();
            this.y = p.getY();
            this.z = p.getZ();
            this.blockId = blockId;
            this.role = role;
        }
        public BlockPos pos() { return new BlockPos(x, y, z); }
    }

    public static final class SiteSnapshot {
        public boolean established = false;
        public String dimension = HomeGravityField.OVERWORLD_DIM;
        public int anchorX, anchorY, anchorZ; // Interior center floor air (u=0, dy=0, v=0)
        public String facing = "SOUTH";       // Outward direction of front door (-v)
        // Adaptive constraint-based shelter envelope (defaults preserve 100% compatibility with legacy homestead.json!)
        public int halfWidthU = 2;
        public int frontDepthV = 2;
        public int backDepthV = 2;
        public int roofDy = 3;
        public boolean reuseNaturalWalls = true;
        @Nullable public PosDto chestPos;
        @Nullable public PosDto craftingTablePos;
        @Nullable public PosDto furnacePos;
        @Nullable public PosDto bedFootPos;
        @Nullable public PosDto bedHeadPos;
        @Nullable public PosDto campfirePos;
        @Nullable public PosDto doorPos;
        public List<PlacedBlockRecord> placedBlocks = new ArrayList<>();

        public int hw() { return halfWidthU >= 2 && halfWidthU <= 3 ? halfWidthU : 2; }
        public int fd() { return frontDepthV >= 2 && frontDepthV <= 3 ? frontDepthV : 2; }
        public int bd() { return backDepthV >= 2 && backDepthV <= 3 ? backDepthV : 2; }
        public int rd() { return roofDy >= 3 && roofDy <= 4 ? roofDy : 3; }

        public BlockPos anchorPos() { return new BlockPos(anchorX, anchorY, anchorZ); }
        public Direction outwardDir() {
            Direction d = Direction.byName(facing == null ? "south" : facing.toLowerCase());
            return (d == null || d.getAxis().isVertical()) ? Direction.SOUTH : d;
        }
    }

    public static final class PersistentData {
        public SiteSnapshot activeSite = new SiteSnapshot();
        public Map<String, Integer> believedChestStock = new LinkedHashMap<>();
        public Map<String, Long> witnessedVisitorsSinceAudit = new LinkedHashMap<>();
        public double storageTrustDeficit = 0.0;
        public double siteInsecurity = 0.0;
        public long lastSecurityDecayMs = System.currentTimeMillis();
        public long lastChestAuditMs = 0L;

        // Relocation state machine (persisted across restarts)
        public RelocatePhase relocatePhase = RelocatePhase.NONE;
        public String relocateReason = "";
        @Nullable public PosDto relocateHintPos = null;
        @Nullable public SiteSnapshot oldSiteToMigrate = null;
        public Map<String, Integer> oldBelievedStock = new LinkedHashMap<>();
    }

    private static final Map<String, HomesteadManager> INSTANCES = new ConcurrentHashMap<>();

    private final String agentId;
    private PersistentData DATA = new PersistentData();
    private long lastIntegrityWarnMs = 0L;
    private long lastInsecurityAlertMs = 0L;
    private int actionCooldownTicks = 0;
    private boolean lastBuildStepMadeRealProgress = false;
    private volatile int cachedMissingEnclosure = 0;

    public HomesteadManager(String agentId) {
        this.agentId = (agentId == null || agentId.isBlank()) ? AgentConfig.get().botName : agentId;
    }

    public static HomesteadManager forAgentName(@Nullable String agentName) {
        String key = (agentName == null || agentName.isBlank()) ? AgentConfig.get().botName : agentName;
        return INSTANCES.computeIfAbsent(key.toLowerCase(), k -> {
            HomesteadManager hm = new HomesteadManager(key);
            hm.load();
            return hm;
        });
    }

    public static HomesteadManager forBot(@Nullable AgentPlayer bot) {
        if (bot != null && bot.getController() != null) {
            return bot.getController().getHomesteadManager();
        }
        return forAgentName(AgentConfig.get().botName);
    }

    public synchronized boolean consumeBuildStepProgress() {
        boolean v = lastBuildStepMadeRealProgress;
        lastBuildStepMadeRealProgress = false;
        return v;
    }

    private Path storeFile() {
        String defaultName = AgentConfig.get().botName;
        if (defaultName != null && agentId.equalsIgnoreCase(defaultName)) {
            return AgentConfig.configDir().resolve("homestead.json");
        }
        String safe = agentId.toLowerCase().replaceAll("[^a-z0-9_-]", "_");
        return AgentConfig.configDir().resolve("homestead_" + safe + ".json");
    }

    public synchronized void load() {
        Path f = storeFile();
        if (!Files.exists(f)) {
            DATA = new PersistentData();
            return;
        }
        try {
            String json = Files.readString(f, StandardCharsets.UTF_8);
            PersistentData loaded = GSON.fromJson(json, PersistentData.class);
            DATA = loaded != null ? loaded : new PersistentData();
            if (DATA.activeSite == null) DATA.activeSite = new SiteSnapshot();
            if (DATA.believedChestStock == null) DATA.believedChestStock = new LinkedHashMap<>();
            if (DATA.witnessedVisitorsSinceAudit == null) DATA.witnessedVisitorsSinceAudit = new LinkedHashMap<>();
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Failed loading {}: {}", f.getFileName(), e.toString());
            DATA = new PersistentData();
        }
    }

    public synchronized void saveAsync() {
        final String serialized = GSON.toJson(DATA);
        final Path targetFile = storeFile();
        SAVE_EXEC.execute(() -> {
            try {
                Files.createDirectories(AgentConfig.configDir());
                Files.writeString(targetFile, serialized, StandardCharsets.UTF_8);
            } catch (Exception e) {
                LOGGER.warn("[LuminaAgent] Failed saving {}: {}", targetFile.getFileName(), e.toString());
            }
        });
    }

    public synchronized void tickDecay() {
        if (actionCooldownTicks > 0) actionCooldownTicks--;
        long now = System.currentTimeMillis();
        long dt = now - DATA.lastSecurityDecayMs;
        if (dt < 10_000L) return;
        DATA.lastSecurityDecayMs = now;
        if (DATA.storageTrustDeficit > 0.001) {
            DATA.storageTrustDeficit *= Math.pow(0.5, dt / DISTRUST_HALF_LIFE_MS);
            if (DATA.storageTrustDeficit < 0.005) DATA.storageTrustDeficit = 0.0;
        }
        if (DATA.siteInsecurity > 0.001) {
            DATA.siteInsecurity *= Math.pow(0.5, dt / INSECURITY_HALF_LIFE_MS);
            if (DATA.siteInsecurity < 0.005) DATA.siteInsecurity = 0.0;
        }
    }

    // =========================================================================
    // Public Queries for L3 Subjective Ledger & Capability Frontier
    // =========================================================================

    public synchronized boolean hasHomestead() {
        return DATA.activeSite != null && DATA.activeSite.established;
    }

    @Nullable
    synchronized SiteSnapshot getActiveSiteInternal() {
        return hasHomestead() ? DATA.activeSite : null;
    }

    @Nullable
    public synchronized BlockPos getHomesteadAnchor() {
        return hasHomestead() ? DATA.activeSite.anchorPos() : null;
    }

    @Nullable
    public synchronized BlockPos getOwnedChestPos() {
        return (hasHomestead() && DATA.activeSite.chestPos != null) ? DATA.activeSite.chestPos.toPos() : null;
    }

    @Nullable
    public synchronized BlockPos getOwnedCraftingTablePos() {
        return (hasHomestead() && DATA.activeSite.craftingTablePos != null) ? DATA.activeSite.craftingTablePos.toPos() : null;
    }

    @Nullable
    public synchronized BlockPos getOwnedFurnacePos() {
        return (hasHomestead() && DATA.activeSite.furnacePos != null) ? DATA.activeSite.furnacePos.toPos() : null;
    }

    @Nullable
    public synchronized BlockPos getOwnedBedHeadPos() {
        return (hasHomestead() && DATA.activeSite.bedHeadPos != null) ? DATA.activeSite.bedHeadPos.toPos() : null;
    }

    @Nullable
    public synchronized BlockPos getOwnedCampfirePos() {
        return (hasHomestead() && DATA.activeSite.campfirePos != null) ? DATA.activeSite.campfirePos.toPos() : null;
    }

    @Nullable
    public synchronized BlockPos getOwnedDoorPos() {
        return (hasHomestead() && DATA.activeSite.doorPos != null) ? DATA.activeSite.doorPos.toPos() : null;
    }

    /** Counts missing perimeter wall, roof, and floor blocks across the site's adaptive shelter envelope. */
    public synchronized int countMissingEnclosureBlocks(ServerLevel level) {
        if (!hasHomestead()) return 0;
        SiteSnapshot site = DATA.activeSite;
        if (!site.dimension.equals(level.dimension().location().toString())) return 0;
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        int hw = site.hw(), fd = site.fd(), bd = site.bd(), rd = site.rd();
        int missing = 0;
        // Floor
        for (int u = -hw; u <= hw; u++) {
            for (int v = -fd; v <= bd; v++) {
                BlockPos fp = localToWorld(center, out, u, -1, v);
                BlockState st = level.getBlockState(fp);
                if (st.isAir() || st.canBeReplaced() || !st.isFaceSturdy(level, fp, Direction.UP)) missing++;
            }
        }
        // Perimeter walls dy=0..rd-1 (natural cliff/hillside solid walls count as already closed!)
        for (int dy = 0; dy < rd; dy++) {
            for (int u = -hw; u <= hw; u++) {
                for (int v = -fd; v <= bd; v++) {
                    if (Math.abs(u) < hw && v > -fd && v < bd) continue;
                    if (u == 0 && v == -fd && dy <= 1) continue;
                    boolean isWindow = dy == 1 && ((Math.abs(u) == hw && v == 0) || (u == 0 && v == bd));
                    if (isWindow) continue;
                    BlockState cur = level.getBlockState(localToWorld(center, out, u, dy, v));
                    if (cur.isAir() || cur.canBeReplaced()) missing++;
                }
            }
        }
        // Roof dy=rd
        for (int u = -hw; u <= hw; u++) {
            for (int v = -fd; v <= bd; v++) {
                BlockState cur = level.getBlockState(localToWorld(center, out, u, rd, v));
                if (cur.isAir() || cur.canBeReplaced()) missing++;
            }
        }
        cachedMissingEnclosure = missing;
        return missing;
    }

    public synchronized boolean isOwnedContainerPos(BlockPos pos) {
        if (pos == null) return false;
        if (DATA.activeSite != null && DATA.activeSite.chestPos != null && DATA.activeSite.chestPos.toPos().equals(pos)) {
            return true;
        }
        return DATA.oldSiteToMigrate != null && DATA.oldSiteToMigrate.chestPos != null
            && DATA.oldSiteToMigrate.chestPos.toPos().equals(pos);
    }

    public synchronized boolean isOwnedBlockPos(BlockPos pos) {
        if (pos == null || !hasHomestead()) return false;
        for (PlacedBlockRecord r : DATA.activeSite.placedBlocks) {
            if (r.x == pos.getX() && r.y == pos.getY() && r.z == pos.getZ()) return true;
        }
        return false;
    }

    public synchronized Map<String, Integer> getBelievedStockSnapshot() {
        return new LinkedHashMap<>(DATA.believedChestStock);
    }

    public synchronized int getBelievedItemCount(Item item) {
        String id = BuiltInRegistries.ITEM.getKey(item).getPath();
        return DATA.believedChestStock.getOrDefault(id, 0);
    }

    public synchronized double getStorageTrustDeficit() {
        return DATA.storageTrustDeficit;
    }

    public synchronized double getSiteInsecurity() {
        return DATA.siteInsecurity;
    }

    public synchronized boolean isRelocating() {
        return DATA.relocatePhase != RelocatePhase.NONE;
    }

    public synchronized RelocatePhase getRelocatePhase() {
        return DATA.relocatePhase;
    }

    public synchronized String describeStatus() {
        if (isRelocating()) {
            return String.format("搬家中(%s, 原因=%s)", DATA.relocatePhase.name(), DATA.relocateReason);
        }
        if (!hasHomestead()) {
            return "尚未建家";
        }
        SiteSnapshot s = DATA.activeSite;
        String enclosureDesc = cachedMissingEnclosure > 0
            ? ("未封顶(缺" + cachedMissingEnclosure + "块)")
            : "已封顶";
        return String.format("基地(%d,%d,%d) 围护=%s 门=%s 箱子=%s 熔炉=%s 床=%s 账本物品种数=%d 信任赤字=%.2f 不安全度=%.2f",
            s.anchorX, s.anchorY, s.anchorZ,
            enclosureDesc,
            s.doorPos != null ? "有" : "无",
            s.chestPos != null ? "有" : "无",
            s.furnacePos != null ? "有" : "无",
            s.bedHeadPos != null ? "有" : "无",
            DATA.believedChestStock.size(),
            DATA.storageTrustDeficit,
            DATA.siteInsecurity);
    }

    /**
     * Records a non-cheating eyewitness sighting when Deepseek personally perceives a player
     * (direct body LOS or 64m non-sneaking nametag) near her homestead.
     */
    public synchronized void recordWitnessedVisitorIfNearBase(ServerPlayer visitor) {
        if (!hasHomestead() || visitor == null || (visitor instanceof AgentPlayer)) return;
        if (!HomeGravityField.primaryHomeDim().equals(visitor.level().dimension().location().toString())) return;
        BlockPos anchor = DATA.activeSite.anchorPos();
        if (visitor.blockPosition().distSqr(anchor) <= 22.0 * 22.0) {
            DATA.witnessedVisitorsSinceAudit.put(visitor.getGameProfile().getName(), System.currentTimeMillis());
            if (DATA.witnessedVisitorsSinceAudit.size() > 16) {
                String oldest = DATA.witnessedVisitorsSinceAudit.entrySet().stream()
                    .min(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
                if (oldest != null) DATA.witnessedVisitorsSinceAudit.remove(oldest);
            }
        }
    }

    // =========================================================================
    // L1 / L2 / L3 Valuation & Deposit / Withdraw Economics
    // =========================================================================

    /**
     * Data-driven item rarity/value estimator using Minecraft 1.21.4 DataComponents
     * (RARITY, ENCHANTMENTS, TOOL, EQUIPPABLE, ATTRIBUTE_MODIFIERS, FOOD, maxDamage) — zero string-prefix hacks!
     */
    public static double itemRarityValue(ItemStack stack) {
        if (stack.isEmpty()) return 0.0;
        double val = 0.15;

        // 1. Official Rarity component (EPIC/RARE/UNCOMMON) + Enchantment glow
        Rarity rarity = stack.getRarity();
        if (rarity == Rarity.EPIC) val = Math.max(val, 22.0);
        else if (rarity == Rarity.RARE) val = Math.max(val, 14.0);
        else if (rarity == Rarity.UNCOMMON) val = Math.max(val, 8.5);
        if (stack.isEnchanted()) val += 4.5;

        // 2. Equipable armor & weapons/tools derived directly from physical attributes & durability
        int armorTier = TechTreePlanner.armorTierScore(stack);
        if (armorTier >= 6) val = Math.max(val, 22.0);
        else if (armorTier >= 5) val = Math.max(val, 16.0);
        else if (armorTier >= 4) val = Math.max(val, 6.5);
        else if (armorTier >= 2) val = Math.max(val, 3.0);

        if (stack.has(DataComponents.TOOL) || stack.getItem() instanceof SwordItem || stack.getItem() instanceof TridentItem) {
            double tt = toolTierScore(stack);
            if (tt >= 5.0) val = Math.max(val, 22.0);
            else if (tt >= 4.0) val = Math.max(val, 16.0);
            else if (tt >= 3.0) val = Math.max(val, 6.5);
            else if (tt >= 2.0) val = Math.max(val, 1.8);
        }

        // 3. Key survival & progression resources via ItemTags / DataComponents
        if (stack.is(Items.NETHERITE_INGOT) || stack.is(Items.NETHERITE_SCRAP) || stack.is(Items.ANCIENT_DEBRIS)) val = Math.max(val, 22.0);
        else if (stack.is(Items.DIAMOND)) val = Math.max(val, 12.0);
        else if (stack.is(Items.TOTEM_OF_UNDYING) || stack.is(Items.GOLDEN_APPLE)) val = Math.max(val, 9.0);
        else if (stack.is(Items.EMERALD) || stack.is(Items.ENDER_PEARL)) val = Math.max(val, 5.0);
        else if (stack.is(Items.IRON_INGOT)) val = Math.max(val, 2.6);
        else if (stack.is(Items.RAW_IRON) || stack.is(Items.GOLD_INGOT) || stack.is(Items.RAW_GOLD)) val = Math.max(val, 2.2);
        else if (stack.has(DataComponents.FOOD)) val = Math.max(val, 0.85);
        else if (stack.is(ItemTags.COALS) || stack.is(ItemTags.ARROWS)) val = Math.max(val, 0.55);
        return val;
    }

    /**
     * L2 -> L3 Deposit Utility:
     * U_deposit(i) = Pi_inv * w_bulk(i) + w_surplus(i) - tau_distrust * V_rarity_norm(i)
     * When tau_distrust spikes after a theft, high-rarity items get U_deposit < 0 so she keeps
     * iron ingots, diamonds, and golden apples safely on her own body (L2 RAM)!
     */
    public static double evaluateDepositUtility(ItemStack stack, double invFullness, double trustDeficit) {
        if (stack.isEmpty()) return -1.0;
        double rarityNorm = Math.min(1.8, itemRarityValue(stack) / 7.5);
        boolean bulkMaterial = stack.getItem() instanceof BlockItem
            || stack.is(Items.COBBLESTONE) || stack.is(Items.COBBLED_DEEPSLATE)
            || stack.is(Items.DIRT) || stack.is(ItemTags.PLANKS) || stack.is(ItemTags.LOGS);
        double bulkWeight = bulkMaterial ? 0.85 : 0.45;
        double stackFill = (double) stack.getCount() / Math.max(1, stack.getMaxStackSize());
        return invFullness * bulkWeight + 0.22 * stackFill - trustDeficit * rarityNorm * 1.15;
    }

    public synchronized boolean hasValuableSurplusWorthStoring(AgentPlayer bot) {
        if (!hasHomestead() || getOwnedChestPos() == null) return false;
        double fullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        if (fullness < 0.55) return false;
        Set<Integer> keepSlots = computeEssentialCarrySlots(bot);
        Inventory inv = bot.getInventory();
        double distrust = getStorageTrustDeficit();
        int depositableStacks = 0;
        for (int i = 0; i < 36; i++) {
            if (keepSlots.contains(i)) continue;
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && evaluateDepositUtility(st, fullness, distrust) > 0.22) {
                depositableStacks++;
            }
        }
        return depositableStacks >= 3;
    }

    /** Protects active L1 weapons, best tools, shield, MLG bucket, torches, and personal rations from L3 eviction. */
    public static Set<Integer> computeEssentialCarrySlots(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        Set<Integer> keep = new HashSet<>();
        int bestSword = -1, bestAxe = -1, bestPick = -1, bestRanged = -1, bestTrident = -1, shield = -1, waterBucket = -1, rod = -1;
        double swordScore = -1, axeScore = -1, pickScore = -1, tridentScore = -1;
        int keptFoodNutr = 0, keptTorches = 0, keptBlocks = 0, keptArrows = 0, keptPearls = 0, keptWind = 0;

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            Item it = st.getItem();
            if (it instanceof SwordItem) {
                double sc = InventoryManager.weaponScore(st);
                if (sc > swordScore) { swordScore = sc; bestSword = i; }
            } else if (it instanceof AxeItem) {
                double sc = InventoryManager.weaponScore(st);
                if (sc > axeScore) { axeScore = sc; bestAxe = i; }
            } else if (it instanceof TridentItem) {
                double sc = InventoryManager.weaponScore(st);
                if (sc > tridentScore) { tridentScore = sc; bestTrident = i; }
            } else if (it instanceof PickaxeItem) {
                double sc = toolTierScore(st);
                if (sc > pickScore) { pickScore = sc; bestPick = i; }
            } else if ((it instanceof BowItem || it instanceof CrossbowItem) && bestRanged < 0) {
                bestRanged = i;
            } else if (it instanceof ShieldItem && shield < 0) {
                shield = i;
            } else if ((st.is(Items.WATER_BUCKET) || st.is(Items.BUCKET)) && waterBucket < 0) {
                waterBucket = i;
            } else if (it instanceof FishingRodItem && rod < 0) {
                rod = i;
            } else if (st.is(Items.TORCH) && keptTorches < 24) {
                keep.add(i);
                keptTorches += st.getCount();
            } else if (st.is(ItemTags.ARROWS) && keptArrows < 128) {
                keep.add(i);
                keptArrows += st.getCount();
            } else if (st.is(Items.ENDER_PEARL) && keptPearls < 16) {
                keep.add(i);
                keptPearls += st.getCount();
            } else if (st.is(Items.WIND_CHARGE) && keptWind < 64) {
                keep.add(i);
                keptWind += st.getCount();
            } else if (st.is(Items.GOLDEN_APPLE) || st.is(Items.ENCHANTED_GOLDEN_APPLE) || st.is(Items.TOTEM_OF_UNDYING)) {
                keep.add(i);
            } else if (isSafeQualityFood(bot.serverLevel(), st) && keptFoodNutr < 96) {
                var fp = st.get(DataComponents.FOOD);
                if (fp != null && fp.nutrition() >= 4) {
                    keep.add(i);
                    keptFoodNutr += fp.nutrition() * st.getCount();
                }
            } else if (it instanceof BlockItem bi && keptBlocks < 32
                && (st.is(Items.COBBLESTONE) || st.is(Items.DIRT) || st.is(ItemTags.PLANKS))
                && bi.getBlock().defaultBlockState().isSolidRender()) {
                keep.add(i);
                keptBlocks += st.getCount();
            }
        }
        if (bestSword >= 0) keep.add(bestSword);
        if (bestAxe >= 0) keep.add(bestAxe);
        if (bestTrident >= 0) keep.add(bestTrident);
        if (bestPick >= 0) keep.add(bestPick);
        if (bestRanged >= 0) keep.add(bestRanged);
        if (shield >= 0) keep.add(shield);
        if (waterBucket >= 0) keep.add(waterBucket);
        if (rod >= 0) keep.add(rod);

        // Precursor Food Protection: when ready-to-eat rations are low (<96 nutr), protect cookable raw meat/fish
        // (raw beef, pork, mutton, cod, salmon, potato) by their expected cooked nutrition so L2 never evicts them!
        if (keptFoodNutr < 96) {
            for (int i = 0; i < 36 && keptFoodNutr < 96; i++) {
                if (keep.contains(i)) continue;
                ItemStack st = inv.getItem(i);
                if (isCookableRawFood(bot.serverLevel(), st)) {
                    var fp = st.get(DataComponents.FOOD);
                    int estCookedNutr = fp != null ? Math.max(5, fp.nutrition() * 2) : 6;
                    keep.add(i);
                    keptFoodNutr += estCookedNutr * st.getCount();
                }
            }
        }
        return keep;
    }

    /**
     * Generalized L2 Backpack Cache Replacement Policy:
     * When all 36 main slots are full (and L3 chest storage isn't yet available or immediate capacity is needed
     * to accept a harvested log/sapling/ore or a crafted output like planks/chest), evicts the single lowest
     * Marginal Retention Value slot (true clutter like rotten_flesh/spider_eye/flowers first, then redundant
     * excess stacks such as a 7th stack of spectral arrows or 2nd water bucket, never irreplaceable uniques).
     */
    public static boolean ensureL2CapacityFor(AgentPlayer bot, @Nullable ItemStack neededOrIncoming) {
        Inventory inv = bot.getInventory();
        if (neededOrIncoming != null && !neededOrIncoming.isEmpty()) {
            if (AutonomyEngine.canInventoryAccept(inv, neededOrIncoming)) return true;
        } else {
            if (countEmptyMainSlots(inv) >= 1) return true;
        }

        Set<Integer> essential = computeEssentialCarrySlots(bot);
        Map<Item, Integer> itemStackCounts = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) {
                itemStackCounts.merge(st.getItem(), 1, Integer::sum);
            }
        }

        int bestEvictSlot = -1;
        double lowestKeepValue = Double.MAX_VALUE;
        for (int i = 0; i < 36; i++) {
            if (essential.contains(i)) continue;
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || st.isEnchanted()) continue;
            if (neededOrIncoming != null && !neededOrIncoming.isEmpty() && st.is(neededOrIncoming.getItem())) continue;
            if (isProtectedProjectMaterial(st)) continue;

            int stacksOfSame = itemStackCounts.getOrDefault(st.getItem(), 1);
            double rarity = itemRarityValue(st);
            // Raw cookable meat/fish are smelting precursors (worth ~cooked food value), never throw before junk/surplus!
            if (isCookableRawFood(bot.serverLevel(), st)) {
                rarity = Math.max(rarity, 1.35);
            }
            // Never auto-evict irreplaceable high-tier items or unique mid-high valuables
            if (rarity >= 9.0) continue;
            if (rarity >= 4.5 && stacksOfSame <= 1) continue;

            double fillFactor = 0.35 + 0.65 * ((double) st.getCount() / Math.max(1, st.getMaxStackSize()));
            double redundancyDiscount = stacksOfSame >= 2 ? (1.0 / (stacksOfSame * stacksOfSame)) : 1.0;
            double junkBias = isLowValueClutter(st) ? -3.0 : 0.0;
            double keepValue = rarity * fillFactor * redundancyDiscount + junkBias;

            if (keepValue < lowestKeepValue) {
                lowestKeepValue = keepValue;
                bestEvictSlot = i;
            }
        }

        if (bestEvictSlot >= 0 && lowestKeepValue < 1.8) {
            return InventoryManager.dropSlotAsEvictedTrash(bot, bestEvictSlot);
        }
        return false;
    }

    private static boolean isProtectedProjectMaterial(ItemStack st) {
        return st.is(ItemTags.LOGS) || st.is(ItemTags.PLANKS) || st.is(ItemTags.SAPLINGS)
            || st.is(Items.CHEST) || st.is(Items.BARREL) || st.is(Items.CRAFTING_TABLE)
            || st.is(Items.FURNACE) || st.is(Items.BLAST_FURNACE) || st.is(Items.SMOKER)
            || st.is(Items.CAMPFIRE) || st.is(Items.TORCH)
            || st.is(Items.IRON_ORE) || st.is(Items.DEEPSLATE_IRON_ORE)
            || st.is(Items.RAW_IRON) || st.is(Items.IRON_INGOT) || st.is(Items.DIAMOND)
            || st.is(Items.COAL) || st.is(Items.CHARCOAL)
            || st.getItem() instanceof BedItem
            || (st.getItem() instanceof BlockItem bi && bi.getBlock() instanceof DoorBlock);
    }

    /** Excludes negative-effect / rotten / raw foods so rotten_flesh (nutrition=4!) is NEVER mistaken for ready rations. */
    public static boolean isSafeQualityFood(ServerLevel level, ItemStack st) {
        if (st.isEmpty() || !st.has(DataComponents.FOOD)) return false;
        if (st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE) || st.is(Items.POISONOUS_POTATO)
            || st.is(Items.PUFFERFISH) || st.is(Items.CHORUS_FRUIT) || st.is(Items.SUSPICIOUS_STEW)) {
            return false;
        }
        return !FoodProvisioner.isRawCookable(level, st);
    }

    /** True for raw meat/fish/potatoes that can be smelted into quality cooked rations (never rotten/poisonous). */
    public static boolean isCookableRawFood(ServerLevel level, ItemStack st) {
        if (st.isEmpty() || !st.has(DataComponents.FOOD)) return false;
        if (st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE) || st.is(Items.POISONOUS_POTATO)
            || st.is(Items.PUFFERFISH)) {
            return false;
        }
        return FoodProvisioner.isRawCookable(level, st);
    }

    public static boolean isLowValueClutter(ItemStack st) {
        return st.is(Items.ROTTEN_FLESH) || st.is(Items.SPIDER_EYE) || st.is(Items.POISONOUS_POTATO)
            || st.is(Items.WHEAT_SEEDS) || st.is(Items.BEETROOT_SEEDS) || st.is(Items.PUMPKIN_SEEDS)
            || st.is(Items.MELON_SEEDS)
            || (st.getItem() instanceof BlockItem bi && bi.getBlock().defaultBlockState().is(BlockTags.FLOWERS))
            || st.is(Items.DEAD_BUSH)
            || st.is(Items.SHORT_GRASS) || st.is(Items.TALL_GRASS) || st.is(Items.FERN)
            || st.is(Items.LILY_PAD) || st.is(Items.POPPY) || st.is(Items.DANDELION)
            || (st.is(Items.SUGAR_CANE) && st.getCount() <= 8)
            || (st.is(Items.SWEET_BERRIES) && st.getCount() <= 48);
    }

    /**
     * Data-driven tool/weapon tier estimator in [0.5, 5.0] derived purely from Minecraft 1.21.4
     * DataComponents (TOOL mining speed rules, ATTRIBUTE_MODIFIERS attack damage, maxDamage,
     * and fire-resistance / harvest capability) — zero item-ID string-prefix matching!
     */
    public static double toolTierScore(ItemStack st) {
        if (st.isEmpty()) return 0.5;
        int maxDmg = st.getMaxDamage();

        // 1. Mining tool capability via DataComponents.TOOL (speed + obsidian/diamond/iron harvest legality + durability)
        Tool tool = st.get(DataComponents.TOOL);
        if (tool != null) {
            boolean canHarvestDiamond = st.isCorrectToolForDrops(Blocks.DIAMOND_ORE.defaultBlockState());
            boolean canHarvestObsidian = st.isCorrectToolForDrops(Blocks.OBSIDIAN.defaultBlockState());
            boolean canHarvestIron = st.isCorrectToolForDrops(Blocks.IRON_ORE.defaultBlockState());
            if (canHarvestObsidian || maxDmg >= 1800) {
                return maxDmg >= 1800 ? 5.0 : 4.0;
            }
            if (canHarvestDiamond || maxDmg >= 1200) return maxDmg >= 1200 ? 4.0 : 3.0;
            if (canHarvestIron || (maxDmg >= 200 && maxDmg < 1200)) return 3.0;

            float maxRuleSpeed = tool.defaultMiningSpeed();
            for (Tool.Rule r : tool.rules()) {
                if (r.speed().isPresent()) maxRuleSpeed = Math.max(maxRuleSpeed, r.speed().get());
            }
            if (maxDmg >= 1800) return 5.0;
            if (maxDmg >= 1200) return 4.0;
            if (maxDmg >= 200) return 3.0;
            if (maxDmg >= 100 && maxRuleSpeed >= 3.5f) return 2.0;
            if (maxDmg >= 25) return 1.0;
        }

        // 2. Melee weapons (Swords / Axes / Tridents) via DataComponents.ATTRIBUTE_MODIFIERS + durability
        ItemAttributeModifiers mods = st.get(DataComponents.ATTRIBUTE_MODIFIERS);
        if (mods != null) {
            double atkBonus = 0.0;
            for (var entry : mods.modifiers()) {
                if (entry.attribute().equals(Attributes.ATTACK_DAMAGE)) {
                    atkBonus += entry.modifier().amount();
                }
            }
            if (atkBonus >= 2.0) {
                if (maxDmg >= 1800) return 5.0;
                if (maxDmg >= 1200 || atkBonus >= 7.5) return 4.0;
                if (maxDmg >= 200 || atkBonus >= 5.5) return 3.0;
                if (maxDmg >= 100 || atkBonus >= 4.5) return 2.0;
                return 1.0;
            }
        }
        return 0.5;
    }

    // =========================================================================
    // L3 Container Open, Belief Reconciliation & Surprise Theft/Gift Emergence
    // =========================================================================

    @Nullable
    public static Container resolveAccessibleOwnedContainer(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.getBlock() instanceof ChestBlock cb) {
            if (ChestBlock.isChestBlockedAt(level, pos)) return null;
            return ChestBlock.getContainer(cb, st, level, pos, false);
        }
        if (st.getBlock() instanceof BarrelBlock) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof BarrelBlockEntity barrel) return barrel;
        }
        return null;
    }

    /**
     * Checks when Deepseek arrives near her homestead whether someone physically broke her chest or bed!
     */
    public synchronized void checkVisualBaseIntegrity(AgentPlayer bot) {
        if (!hasHomestead() || isRelocating()) return;
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.primaryHomeDim().equals(level.dimension().location().toString())) return;

        SiteSnapshot site = DATA.activeSite;
        if (site.chestPos != null) {
            BlockPos cp = site.chestPos.toPos();
            if (bot.blockPosition().distSqr(cp) <= 10.0 * 10.0
                && SubjectiveWorldView.classifyVisionCone(bot, Vec3.atCenterOf(cp)) > 0
                && SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(cp))) {
                BlockState cur = level.getBlockState(cp);
                if (!(cur.getBlock() instanceof ChestBlock) && !(cur.getBlock() instanceof BarrelBlock)) {
                    boolean hadLoot = !DATA.believedChestStock.isEmpty();
                    String stolenSummary = summarizeStockTopItems(DATA.believedChestStock);
                    site.chestPos = null;
                    DATA.believedChestStock.clear();
                    DATA.storageTrustDeficit = Math.min(1.0, DATA.storageTrustDeficit + 0.78);
                    DATA.siteInsecurity = Math.min(1.0, DATA.siteInsecurity + 0.52);
                    String suspectNote = buildWitnessedSuspectClause();
                    DATA.witnessedVisitorsSinceAudit.clear();
                    saveAsync();

                    long now = System.currentTimeMillis();
                    if (now - lastIntegrityWarnMs > 25_000L) {
                        lastIntegrityWarnMs = now;
                        AgentTelemetryProbe.record("HOMESTEAD", "CHEST_DESTROYED", 0L,
                            "pos=" + cp.toShortString() + " hadLoot=" + hadLoot + " distrust=" + String.format("%.2f", DATA.storageTrustDeficit));
                        BridgeServer.emitActionEvent(bot, "chest_theft_discovered",
                            String.format("基地储物箱 (%d,%d,%d) 已被破坏消失，%s（账本记录：%s）；%s",
                                cp.getX(), cp.getY(), cp.getZ(),
                                hadLoot ? "原记录物资已不在" : "箱体缺失",
                                stolenSummary.isBlank() ? "空/杂物" : stolenSummary,
                                suspectNote));
                    }
                    maybeEmitInsecurityAlert(bot);
                }
            }
        }
        if (site.bedHeadPos != null) {
            BlockPos bp = site.bedHeadPos.toPos();
            if (bot.blockPosition().distSqr(bp) <= 9.0 * 9.0
                && SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(bp))
                && !(level.getBlockState(bp).getBlock() instanceof BedBlock)) {
                site.bedHeadPos = null;
                site.bedFootPos = null;
                DATA.siteInsecurity = Math.min(1.0, DATA.siteInsecurity + 0.25);
                saveAsync();
                maybeEmitInsecurityAlert(bot);
            }
        }
    }

    /**
     * Opens & reconciles the owned L3 container against {@code believedChestStock}.
     * Must ONLY be called when {@code bot.position().distanceTo(center(chestPos)) <= 3.8}.
     */
    @Nullable
    public synchronized Container openAndAuditOwnedChest(AgentPlayer bot) {
        BlockPos cp = getOwnedChestPos();
        if (cp == null) return null;
        ServerLevel level = bot.serverLevel();
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(cp)) > 4.0) return null;

        // Auto-clear accidental obstruction right above chest if we somehow placed a removable block, else fail cleanly
        if (level.getBlockState(cp).getBlock() instanceof ChestBlock && ChestBlock.isChestBlockedAt(level, cp)) {
            AgentTelemetryProbe.record("HOMESTEAD", "CHEST_BLOCKED_ABOVE", 5_000L, "pos=" + cp.toShortString());
            return null;
        }
        Container container = resolveAccessibleOwnedContainer(level, cp);
        if (container == null) return null;

        Map<String, Integer> actual = snapshotContainerCounts(container);
        if (DATA.lastChestAuditMs > 0L) {
            double lossScore = 0.0;
            double gainScore = 0.0;
            List<String> missingList = new ArrayList<>();
            List<String> giftedList = new ArrayList<>();

            Set<String> allKeys = new HashSet<>(DATA.believedChestStock.keySet());
            allKeys.addAll(actual.keySet());

            for (String itemKey : allKeys) {
                int exp = DATA.believedChestStock.getOrDefault(itemKey, 0);
                int act = actual.getOrDefault(itemKey, 0);
                if (act < exp) {
                    int diff = exp - act;
                    Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.ResourceLocation.withDefaultNamespace(itemKey));
                    double unitVal = item != Items.AIR ? itemRarityValue(new ItemStack(item)) : 0.4;
                    lossScore += diff * unitVal;
                    if (missingList.size() < 4) missingList.add(itemKey + " x" + diff);
                } else if (act > exp) {
                    int diff = act - exp;
                    Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.ResourceLocation.withDefaultNamespace(itemKey));
                    double unitVal = item != Items.AIR ? itemRarityValue(new ItemStack(item)) : 0.4;
                    gainScore += diff * unitVal;
                    if (giftedList.size() < 4) giftedList.add(itemKey + " x" + diff);
                }
            }

            if (lossScore >= 5.0) {
                DATA.storageTrustDeficit = Math.min(1.0, DATA.storageTrustDeficit + Math.min(0.85, 0.32 + lossScore * 0.03));
                DATA.siteInsecurity = Math.min(1.0, DATA.siteInsecurity + Math.min(0.50, 0.22 + lossScore * 0.018));
                String suspectClause = buildWitnessedSuspectClause();
                AgentTelemetryProbe.record("HOMESTEAD", "CHEST_THEFT_SURPRISE", 0L,
                    "lossScore=" + String.format("%.1f", lossScore) + " missing=" + missingList + " distrust=" + String.format("%.2f", DATA.storageTrustDeficit));
                BridgeServer.emitActionEvent(bot, "chest_theft_discovered",
                    String.format("基地储物箱对账发现物资减少：%s；%s；信任赤字=%.2f，基地不安全度=%.2f",
                        String.join(", ", missingList), suspectClause, DATA.storageTrustDeficit, DATA.siteInsecurity));

                // Emergent behavioral shift: immediately rescue remaining high-rarity items from the compromised chest onto own body!
                rescueValuablesFromCompromisedChest(bot, container);
                actual = snapshotContainerCounts(container);
                maybeEmitInsecurityAlert(bot);
            } else if (gainScore >= 5.0) {
                DATA.storageTrustDeficit = Math.max(0.0, DATA.storageTrustDeficit - 0.15);
                String visitorClause = buildWitnessedVisitorFriendlyClause();
                AgentTelemetryProbe.record("HOMESTEAD", "CHEST_GIFT_SURPRISE", 0L,
                    "gainScore=" + String.format("%.1f", gainScore) + " gifted=" + giftedList);
                BridgeServer.emitActionEvent(bot, "chest_gift_discovered",
                    String.format("基地储物箱对账发现新增物品：%s；%s",
                        String.join(", ", giftedList), visitorClause));
            }
        }

        DATA.believedChestStock = actual;
        DATA.lastChestAuditMs = System.currentTimeMillis();
        DATA.witnessedVisitorsSinceAudit.clear();
        bot.swing(InteractionHand.MAIN_HAND, true);
        saveAsync();
        return container;
    }

    public synchronized void syncOpenedChestLedger(Container container) {
        DATA.believedChestStock = snapshotContainerCounts(container);
        DATA.lastChestAuditMs = System.currentTimeMillis();
        saveAsync();
    }

    private static void rescueValuablesFromCompromisedChest(AgentPlayer bot, Container container) {
        Inventory inv = bot.getInventory();
        for (int s = 0; s < container.getContainerSize(); s++) {
            ItemStack st = container.getItem(s);
            if (st.isEmpty()) continue;
            if (itemRarityValue(st) >= 2.5) { // Iron ingots, iron/diamond gear, diamonds, golden apples
                ItemStack copy = st.copy();
                if (inv.add(copy)) {
                    container.setItem(s, ItemStack.EMPTY);
                } else {
                    container.setItem(s, copy);
                    break;
                }
            }
        }
        container.setChanged();
    }

    public synchronized int depositSurplusIntoOpenedChest(AgentPlayer bot, Container container) {
        Inventory inv = bot.getInventory();
        Set<Integer> keepSlots = computeEssentialCarrySlots(bot);
        double fullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        double distrust = DATA.storageTrustDeficit;
        int movedStacks = 0;

        for (int i = 0; i < 36; i++) {
            if (keepSlots.contains(i)) continue;
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (evaluateDepositUtility(st, Math.max(0.55, fullness), distrust) <= 0.15) continue;
            if (insertIntoContainer(container, st)) {
                movedStacks++;
            }
        }
        // Also rescue valuables if distrust is currently elevated!
        if (distrust >= 0.45) {
            rescueValuablesFromCompromisedChest(bot, container);
        }
        container.setChanged();
        syncOpenedChestLedger(container);
        if (movedStacks > 0) {
            AgentTelemetryProbe.record("HOMESTEAD", "L3_DEPOSIT", 500L,
                "stacks=" + movedStacks + " distrust=" + String.format("%.2f", distrust));
        }
        return movedStacks;
    }

    public synchronized int withdrawItemFromOpenedChest(AgentPlayer bot, Container container, Item target, int countNeeded) {
        int remaining = countNeeded;
        Inventory inv = bot.getInventory();
        for (int s = 0; s < container.getContainerSize() && remaining > 0; s++) {
            ItemStack st = container.getItem(s);
            if (st.isEmpty() || !st.is(target)) continue;
            int take = Math.min(remaining, st.getCount());
            ItemStack split = st.copyWithCount(take);
            if (inv.add(split)) {
                int actuallyTaken = take - split.getCount();
                st.shrink(actuallyTaken);
                if (st.isEmpty()) container.setItem(s, ItemStack.EMPTY);
                remaining -= actuallyTaken;
            } else {
                break;
            }
        }
        container.setChanged();
        syncOpenedChestLedger(container);
        int got = countNeeded - remaining;
        if (got > 0) {
            AgentTelemetryProbe.record("HOMESTEAD", "L3_WITHDRAW", 500L,
                "item=" + BuiltInRegistries.ITEM.getKey(target).getPath() + "x" + got);
        }
        return got;
    }

    private static boolean insertIntoContainer(Container c, ItemStack stack) {
        boolean movedAny = false;
        for (int i = 0; i < c.getContainerSize() && !stack.isEmpty(); i++) {
            ItemStack cur = c.getItem(i);
            if (!cur.isEmpty() && ItemStack.isSameItemSameComponents(cur, stack) && cur.getCount() < cur.getMaxStackSize()) {
                int add = Math.min(stack.getCount(), cur.getMaxStackSize() - cur.getCount());
                cur.grow(add);
                stack.shrink(add);
                movedAny = true;
            }
        }
        for (int i = 0; i < c.getContainerSize() && !stack.isEmpty(); i++) {
            if (c.getItem(i).isEmpty()) {
                c.setItem(i, stack.copy());
                stack.setCount(0);
                movedAny = true;
                break;
            }
        }
        return movedAny;
    }

    private static Map<String, Integer> snapshotContainerCounts(Container c) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < c.getContainerSize(); i++) {
            ItemStack st = c.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            map.merge(id, st.getCount(), Integer::sum);
        }
        return map;
    }

    private static String summarizeStockTopItems(Map<String, Integer> stock) {
        List<String> out = new ArrayList<>();
        for (var e : stock.entrySet()) {
            out.add(e.getKey() + "x" + e.getValue());
            if (out.size() >= 4) break;
        }
        return String.join(", ", out);
    }

    private String buildWitnessedSuspectClause() {
        if (DATA.witnessedVisitorsSinceAudit.isEmpty()) {
            return "期间未在视野内目击玩家靠近基地";
        }
        String names = String.join("、", DATA.witnessedVisitorsSinceAudit.keySet());
        return "上次开箱后视野内曾目击玩家靠近基地: " + names;
    }

    private String buildWitnessedVisitorFriendlyClause() {
        if (DATA.witnessedVisitorsSinceAudit.isEmpty()) {
            return "期间未在视野内目击玩家靠近基地";
        }
        return "上次开箱后视野内曾目击玩家靠近基地: " + String.join("、", DATA.witnessedVisitorsSinceAudit.keySet());
    }

    /**
     * System 1 / System 2 boundary: NEVER unilaterally starts homestead relocation inside System 1!
     * Emits an objective insecurity alert to System 2 (LuminaBrain) with 5-min cooldown so the LLM
     * decides autonomously whether to call relocate_homestead.
     */
    private void maybeEmitInsecurityAlert(AgentPlayer bot) {
        if (DATA.siteInsecurity < 0.72 || isRelocating() || !hasHomestead()) return;
        long now = System.currentTimeMillis();
        if (now - lastInsecurityAlertMs < 300_000L) return;
        lastInsecurityAlertMs = now;
        BlockPos anchor = DATA.activeSite.anchorPos();
        AgentTelemetryProbe.record("HOMESTEAD", "INSECURITY_ALERT", 0L,
            String.format("insecurity=%.2f distrust=%.2f anchor=%s", DATA.siteInsecurity, DATA.storageTrustDeficit, anchor.toShortString()));
        BridgeServer.emitActionEvent(bot, "homestead_insecurity_alert",
            String.format("基地 (%d,%d,%d) 连续出现储物箱/设施受损或物资减少（不安全度=%.2f，信任赤字=%.2f），可按需决定是否迁址（relocate_homestead）",
                anchor.getX(), anchor.getY(), anchor.getZ(), DATA.siteInsecurity, DATA.storageTrustDeficit));
    }

    // =========================================================================
    // Topological Homestead Layout, Accessibility Verifier & Builder
    // =========================================================================

    public static BlockPos localToWorld(BlockPos centerFloorAir, Direction outward, int u, int dy, int v) {
        Direction back = outward.getOpposite();
        Direction right = outward.getClockWise();
        return centerFloorAir.relative(right, u).relative(back, v).offset(0, dy, 0);
    }

    public static Set<BlockPos> computeReservedWalkways(SiteSnapshot site) {
        Set<BlockPos> set = new HashSet<>();
        BlockPos c = site.anchorPos();
        Direction out = site.outwardDir();
        int fd = site.fd();
        int bd = site.bd();
        for (int v = -(fd + 1); v <= bd - 1; v++) {
            for (int dy = 0; dy <= 2; dy++) {
                if (v == -fd && dy == 2) continue; // lintel above 2-block door
                set.add(localToWorld(c, out, 0, dy, v));
            }
        }
        return set;
    }

    /** True for sturdy natural rock/earth blocks that can be reused directly as free hillside/cliff shelter walls! */
    private static boolean isReusableNaturalWall(ServerLevel level, BlockPos pos, BlockState st) {
        if (st.isAir() || st.canBeReplaced()) return false;
        if (st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return false;
        if (st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES) || st.is(BlockTags.ICE)) return false;
        if (SubjectiveWorldView.isFunctionalAnchorBlock(st) || SubjectiveWorldView.craftednessPrior(st) >= 0.5) return false;
        return st.isFaceSturdy(level, pos, Direction.UP);
    }

    private static boolean isOccupiedByOtherStation(SiteSnapshot site, BlockPos pos) {
        if (site.chestPos != null && site.chestPos.toPos().equals(pos)) return true;
        if (site.craftingTablePos != null && site.craftingTablePos.toPos().equals(pos)) return true;
        if (site.furnacePos != null && site.furnacePos.toPos().equals(pos)) return true;
        if (site.bedFootPos != null && site.bedFootPos.toPos().equals(pos)) return true;
        if (site.bedHeadPos != null && site.bedHeadPos.toPos().equals(pos)) return true;
        return site.doorPos != null && site.doorPos.toPos().equals(pos);
    }

    /**
     * Constraint-Based Station Placement Solver:
     * Searches all interior cells of {@code site} (never restricted to fixed hardcoded coordinates!)
     * satisfying: not on reserved walkway, no station overlap, passes {@link #verifyFunctionalSlotAccessible},
     * and maximizes wall-hugging compactness + proximity to interior center!
     */
    @Nullable
    private static BlockPos solveAccessibleStationSlot(
        ServerLevel level, SiteSnapshot site, String functionalKind, @Nullable Direction bedFacing,
        int preferredU, int preferredV
    ) {
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        int hw = site.hw(), fd = site.fd(), bd = site.bd();
        BlockPos best = null;
        double bestScore = -1e9;

        for (int u = -(hw - 1); u <= (hw - 1); u++) {
            for (int v = -(fd - 1); v <= (bd - 1); v++) {
                BlockPos cand = localToWorld(center, out, u, 0, v);
                if (isOccupiedByOtherStation(site, cand)) continue;
                if (!isClearOrReplaceable(level, cand)) continue;
                if (!level.getBlockState(cand.below()).isFaceSturdy(level, cand.below(), Direction.UP)) continue;
                if ("BED".equals(functionalKind) && bedFacing != null) {
                    BlockPos head = cand.relative(bedFacing);
                    if (isOccupiedByOtherStation(site, head)) continue;
                }
                if (!verifyFunctionalSlotAccessible(level, site, cand, functionalKind, bedFacing)) continue;

                // Prefer wall-hugging interior tiles so central living area remains open; soft preference near ergonomic cluster
                boolean hugsWall = Math.abs(u) == (hw - 1) || v == (bd - 1) || v == -(fd - 1);
                double prefDist = Math.hypot(u - preferredU, v - preferredV);
                double score = (hugsWall ? 4.0 : 0.0) - prefDist * 0.8;
                if (score > bestScore) {
                    bestScore = score;
                    best = cand.immutable();
                }
            }
        }
        return best;
    }

    /**
     * Topological Accessibility Invariant Check before placing any functional workstation/container/bed:
     * 1. Never overlaps reserved doorway/aisle {@code WALKWAY};
     * 2. Chest requires {@code y+1} non-conductive / air so lid never locks;
     * 3. Bed requires 2 horizontal cells + air above + valid vanilla stand-up dismount position;
     * 4. At least 1 orthogonal adjacent standable tile has unobstructed sightline to the block face.
     */
    public static boolean verifyFunctionalSlotAccessible(
        ServerLevel level, SiteSnapshot site, BlockPos pos, String functionalKind, @Nullable Direction bedFacing
    ) {
        Set<BlockPos> walkways = computeReservedWalkways(site);
        if (walkways.contains(pos)) return false;

        if ("CHEST".equals(functionalKind)) {
            BlockPos above = pos.above();
            BlockState aboveSt = level.getBlockState(above);
            if (!aboveSt.isAir() && aboveSt.isRedstoneConductor(level, above)) return false;
        } else if ("BED".equals(functionalKind) && bedFacing != null) {
            BlockPos head = pos.relative(bedFacing);
            if (walkways.contains(head)) return false;
            if (!isClearOrReplaceable(level, pos) || !isClearOrReplaceable(level, head)) return false;
            if (!isClearOrReplaceable(level, pos.above()) || !isClearOrReplaceable(level, head.above())) return false;
            if (!level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)
                || !level.getBlockState(head.below()).isFaceSturdy(level, head.below(), Direction.UP)) {
                return false;
            }
        }

        // Verify at least one adjacent standable interaction tile
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos stand = pos.relative(dir);
            if (Pathfinder.isStandable(level, stand, false)) {
                Vec3 eye = Vec3.atBottomCenterOf(stand).add(0, 0.9, 0);
                Vec3 target = Vec3.atCenterOf(pos);
                BlockHitResult hit = level.clip(new ClipContext(
                    eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
                    net.minecraft.world.phys.shapes.CollisionContext.empty()
                ));
                if (hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(pos)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isClearOrReplaceable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.isAir() || st.canBeReplaced();
    }

    /** Finds the primary Overworld anchor home (e.g. Christmas tree /fish home) distinct from our own homestead. */
    @Nullable
    public static AgentConfig.HomeNode findPrimaryOverworldHome() {
        List<AgentConfig.HomeNode> homes = HomeGravityField.list(HomeGravityField.OVERWORLD_DIM);
        AgentConfig.HomeNode best = null;
        for (AgentConfig.HomeNode h : homes) {
            if (h == null || h.name == null) continue;
            if ("homestead".equalsIgnoreCase(h.name) || HomeGravityField.SESSION_FALLBACK_NAME.equalsIgnoreCase(h.name)) {
                continue;
            }
            if (best == null || h.weight > best.weight) {
                best = h;
            }
        }
        return best;
    }

    /**
     * Decouples Exploration Freedom from Homestead Anchoring:
     * When the bot is roaming far beyond the primary Home's suburban ring (32..110m),
     * returns a navigable waypoint on the suburban ring (~56m from Home) to return to before building.
     * Returns null if already inside the suburban ring or if no Overworld Home is configured.
     */
    @Nullable
    public static BlockPos computeSuburbanReturnWaypoint(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.OVERWORLD_DIM.equals(level.dimension().location().toString())) return null;
        AgentConfig.HomeNode home = findPrimaryOverworldHome();
        if (home == null) return null;

        double minRing = Math.max(home.radius + 10.0, 32.0);
        double idealRing = Math.max(minRing + 22.0, 56.0);
        double maxRing = Math.max(idealRing + 54.0, 110.0);

        double dx = bot.getX() - (home.x + 0.5);
        double dz = bot.getZ() - (home.z + 0.5);
        double dist = Math.hypot(dx, dz);
        if (dist <= maxRing) return null;

        double ux = dx / Math.max(1.0, dist);
        double uz = dz / Math.max(1.0, dist);
        int tx = (int) Math.round((home.x + 0.5) + ux * idealRing);
        int tz = (int) Math.round((home.z + 0.5) + uz * idealRing);
        int ty = home.y;
        if (level.hasChunkAt(new BlockPos(tx, home.y, tz))) {
            double sy = Pathfinder.findBestSurfaceInColumn(level, tx, tz, home.y - 16, home.y + 20, home.y);
            if (!Double.isNaN(sy)) ty = (int) Math.floor(sy + 0.01);
        }
        return new BlockPos(tx, ty, tz);
    }

    /**
     * Scouts a valid Overworld homestead pad within the primary Home's suburban ring (32..110m when configured),
     * preferring naturally flat clearings while also permitting wooded/gently-sloped wild plots that can be
     * autonomously cleared (chopping trees) & graded (cutting/filling natural dirt/stone) during site prep!
     */
    @Nullable
    public static SiteSnapshot scoutHomesteadSite(
        AgentPlayer bot, @Nullable BlockPos centerHint, @Nullable BlockPos avoidOldAnchor
    ) {
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.OVERWORLD_DIM.equals(level.dimension().location().toString())) return null;

        AgentConfig.HomeNode primaryHome = findPrimaryOverworldHome();
        double minRing = primaryHome != null ? Math.max(primaryHome.radius + 10.0, 32.0) : 0.0;
        double idealRing = primaryHome != null ? Math.max(minRing + 22.0, 56.0) : 0.0;
        double maxRing = primaryHome != null ? Math.max(idealRing + 54.0, 110.0) : Double.MAX_VALUE;

        BlockPos searchOrigin = centerHint != null ? centerHint : bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();

        BlockPos bestPos = null;
        Direction bestOut = Direction.SOUTH;
        double bestScore = -1e9;

        int minR = centerHint != null ? 0 : 6;
        int maxR = centerHint != null ? 24 : 44;

        for (int r = minR; r <= maxR; r += 4) {
            int samples = r == 0 ? 1 : 12;
            for (int k = 0; k < samples; k++) {
                double ang = (2.0 * Math.PI * k) / samples;
                int cx = searchOrigin.getX() + (int) Math.round(Math.cos(ang) * r);
                int cz = searchOrigin.getZ() + (int) Math.round(Math.sin(ang) * r);
                if (!level.hasChunkAt(new BlockPos(cx, searchOrigin.getY(), cz))) continue;

                if (avoidOldAnchor != null && avoidOldAnchor.distToCenterSqr(cx + 0.5, avoidOldAnchor.getY(), cz + 0.5) < 24.0 * 24.0) {
                    continue;
                }

                double distToHome = primaryHome != null
                    ? Math.hypot((cx + 0.5) - (primaryHome.x + 0.5), (cz + 0.5) - (primaryHome.z + 0.5))
                    : 0.0;
                if (primaryHome != null && (distToHome < minRing || distToHome > maxRing + 12.0)) {
                    continue; // Strictly respect Home suburban ring (avoid core town & avoid 300m wilderness exile!)
                }

                double surf = Pathfinder.findBestSurfaceInColumn(level, cx, cz, searchOrigin.getY() - 10, searchOrigin.getY() + 10, searchOrigin.getY());
                if (Double.isNaN(surf)) continue;
                int baseY = (int) Math.floor(surf + 0.01);
                BlockPos cand = new BlockPos(cx, baseY, cz);

                if (!CompatBridge.canEditClaim(bot, cand)) continue;
                double anthro = wv.sampleAnthropicPotential(level, cand);
                if (anthro >= 0.22) continue;

                // Constraint-based terrain-adaptive site scoring across all 4 horizontal orientations:
                // Rewards reusing natural hillsides/rock cliffs along the back/side perimeter as FREE walls,
                // while ensuring doorway & interior are clearable and free of water/lava/claims/player builds!
                for (Direction candOut : Direction.Plane.HORIZONTAL) {
                    boolean validPad = true;
                    int prepCost = 0;
                    int naturalWallReuse = 0;
                    for (int u = -2; u <= 2 && validPad; u++) {
                        for (int v = -3; v <= 2; v++) {
                            if (v == -3 && u != 0) continue;
                            BlockPos ground = localToWorld(cand, candOut, u, -1, v);
                            BlockPos air0 = localToWorld(cand, candOut, u, 0, v);
                            BlockPos air1 = localToWorld(cand, candOut, u, 1, v);
                            if (!CompatBridge.canEditClaim(bot, air0)
                                || Pathfinder.isWater(level, ground) || Pathfinder.isWater(level, air0)
                                || Pathfinder.isHazard(level, ground) || Pathfinder.isHazard(level, air0)) {
                                validPad = false;
                                break;
                            }
                            BlockState gs = level.getBlockState(ground);
                            BlockState a0 = level.getBlockState(air0);
                            BlockState a1 = level.getBlockState(air1);
                            if (gs.getBlock() instanceof net.minecraft.world.level.block.FallingBlock
                                && level.getBlockState(ground.below()).isAir()) {
                                validPad = false;
                                break;
                            }
                            if (SubjectiveWorldView.isFunctionalAnchorBlock(a0) || SubjectiveWorldView.isFunctionalAnchorBlock(a1)
                                || SubjectiveWorldView.craftednessPrior(a0) >= 0.85 || SubjectiveWorldView.craftednessPrior(a1) >= 0.85) {
                                validPad = false;
                                break;
                            }
                            if (gs.isAir() || gs.canBeReplaced()) prepCost += 1;

                            boolean isPerimeterWall = (Math.abs(u) == 2 || v == 2) && !(u == 0 && v == -2) && v >= -2;
                            if (isPerimeterWall && isReusableNaturalWall(level, air0, a0)) {
                                naturalWallReuse++;
                                if (isReusableNaturalWall(level, air1, a1)) naturalWallReuse++;
                                continue; // Natural cliff/hillside wall reused for free — zero excavation cost!
                            }
                            if (!a0.isAir() && !a0.canBeReplaced()) {
                                if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, air0, a0)) {
                                    validPad = false;
                                    break;
                                }
                                prepCost += a0.is(BlockTags.LOGS) ? 2 : 1;
                            }
                            if (!a1.isAir() && !a1.canBeReplaced()) {
                                if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, air1, a1)) {
                                    validPad = false;
                                    break;
                                }
                                prepCost += a1.is(BlockTags.LOGS) ? 2 : 1;
                            }
                            if (prepCost > 26) {
                                validPad = false;
                                break;
                            }
                        }
                    }
                    if (!validPad) continue;

                    double homeRingBonus = primaryHome != null
                        ? UtilityCurves.bell(distToHome, idealRing, 28.0) * 14.0
                        : 0.0;
                    double distPenalty = Math.sqrt(cand.distSqr(searchOrigin)) * 0.04;
                    double cliffBonus = Math.min(8.0, naturalWallReuse * 0.55);
                    double score = 14.0 + homeRingBonus + cliffBonus - prepCost * 0.35 - anthro * 15.0 - distPenalty;
                    if (score > bestScore) {
                        bestScore = score;
                        bestPos = cand;
                        bestOut = candOut;
                    }
                }
            }
        }

        if (bestPos == null) return null;
        SiteSnapshot snap = new SiteSnapshot();
        snap.established = true;
        snap.dimension = HomeGravityField.primaryHomeDim();
        snap.anchorX = bestPos.getX();
        snap.anchorY = bestPos.getY();
        snap.anchorZ = bestPos.getZ();
        snap.facing = bestOut.getName().toUpperCase();
        snap.halfWidthU = 2;
        snap.frontDepthV = 2;
        snap.backDepthV = 2;
        snap.roofDy = 3;
        snap.reuseNaturalWalls = true;
        return snap;
    }

    /**
     * Incrementally places the next missing block of {@code site} (foundation -> functional stations -> shell/door/lighting).
     * @return true if an action (navigation/mining/placement) was submitted this tick; false if current available build steps are complete.
     */
    public synchronized boolean tickBuildSiteStep(
        AgentPlayer bot, SiteSnapshot site, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter, boolean shellOptional
    ) {
        ServerLevel level = bot.serverLevel();
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        int hw = site.hw(), fd = site.fd(), bd = site.bd(), rd = site.rd();

        // Walk near construction site first
        if (bot.position().distanceTo(Vec3.atBottomCenterOf(localToWorld(center, out, 0, 0, -(fd + 1)))) > 5.5
            && bot.position().distanceTo(Vec3.atBottomCenterOf(center)) > 4.5) {
            moveExec.tickNavigate(bot, localToWorld(center, out, 0, 0, -(fd + 1)), 2.2, false, false, false, 0.90, true, fallMit, arbiter);
            return true;
        }
        if (actionCooldownTicks > 0) {
            lastBuildStepMadeRealProgress = true;
            return true;
        }

        // 0. Terrain-Adaptive Clearing & Grading (clears interior + doorway; PRESERVES reusable natural cliff/hillside walls!)
        GazeController gaze = bot.getController().getGaze();
        for (int dy = 0; dy <= rd; dy++) {
            for (int u = -hw; u <= hw; u++) {
                for (int v = -(fd + 1); v <= bd; v++) {
                    if (v == -(fd + 1) && u != 0) continue; // Only clear front porch doorway approach
                    boolean isPerimeterOrRoof = (dy == rd) || (Math.abs(u) == hw) || (v == bd) || (v == -fd && !(u == 0 && dy <= 1));
                    BlockPos clearPos = localToWorld(center, out, u, dy, v);
                    if (isOwnedBlockPos(clearPos)) continue;
                    BlockState cur = level.getBlockState(clearPos);
                    if (cur.isAir() || cur.canBeReplaced()) continue;
                    if (site.reuseNaturalWalls && isPerimeterOrRoof && isReusableNaturalWall(level, clearPos, cur)) {
                        continue; // Keep sturdy natural stone/earth cliff walls intact as free shelter enclosure!
                    }
                    if (cur.getBlock() instanceof DoorBlock || cur.getBlock() instanceof BedBlock
                        || SubjectiveWorldView.isFunctionalAnchorBlock(cur)
                        || SubjectiveWorldView.craftednessPrior(cur) >= 0.85) {
                        continue;
                    }
                    if (!CompatBridge.canEditClaim(bot, clearPos)
                        || SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, clearPos, cur)) {
                        continue;
                    }
                    if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(clearPos)) > 4.2) {
                        moveExec.tickNavigate(bot, clearPos, 2.2, false, false, false, 0.88, true, fallMit, arbiter);
                    } else {
                        // Tool-first prerequisite: craft highest immediately available Axe/Pickaxe/Shovel before bare-hand grading!
                        if (bot.getController().getAutonomyEngine().tryBootstrapToolForBlock(
                            level, bot, cur, moveExec, fallMit, gaze, arbiter)) {
                            lastBuildStepMadeRealProgress = true;
                            return true;
                        }
                        moveExec.tickProgressiveMineBlock(bot, level, gaze, clearPos, arbiter, "homestead_site_grade", true, true);
                        lastBuildStepMadeRealProgress = true;
                    }
                    return true;
                }
            }
        }

        // 1. Ensure sturdy floor under adaptive envelope + front threshold — fill natural holes with dirt/cobble/planks!
        for (int u = -hw; u <= hw; u++) {
            for (int v = -fd; v <= bd; v++) {
                BlockPos floorPos = localToWorld(center, out, u, -1, v);
                BlockState st = level.getBlockState(floorPos);
                if (st.isAir() || st.canBeReplaced() || !st.isFaceSturdy(level, floorPos, Direction.UP)) {
                    int slot = findFoundationFillSlot(bot.getInventory());
                    if (slot >= 0 && placeSiteBlock(bot, site, floorPos, slot, "FLOOR", moveExec, fallMit, arbiter)) {
                        return true;
                    }
                }
            }
        }
        BlockPos porchFloor = localToWorld(center, out, 0, -1, -(fd + 1));
        if (!level.getBlockState(porchFloor).isFaceSturdy(level, porchFloor, Direction.UP)) {
            int slot = findFoundationFillSlot(bot.getInventory());
            if (slot >= 0 && placeSiteBlock(bot, site, porchFloor, slot, "FLOOR", moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // Clear replaceable tall grass/snow inside interior & doorway walkway
        for (int u = -(hw - 1); u <= (hw - 1); u++) {
            for (int v = -(fd + 1); v <= (bd - 1); v++) {
                if (v < -(fd - 1) && u != 0) continue;
                for (int dy = 0; dy < rd; dy++) {
                    if (v == -fd && dy >= 2) continue;
                    BlockPos ip = localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(ip);
                    if (!cur.isAir() && cur.canBeReplaced() && !(cur.getBlock() instanceof DoorBlock)) {
                        level.destroyBlock(ip, true, bot);
                    }
                }
            }
        }

        // 2. Constraint-Based Core Functional Station Placement (solves reachable wall-hugging interior tiles!)
        // 2a. Chest / Barrel
        if (site.chestPos == null || !(level.getBlockState(site.chestPos.toPos()).getBlock() instanceof ChestBlock
            || level.getBlockState(site.chestPos.toPos()).getBlock() instanceof BarrelBlock)) {
            int cSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CHEST) || s.is(Items.BARREL));
            if (cSlot >= 0) {
                BlockPos chestSlotPos = solveAccessibleStationSlot(level, site, "CHEST", null, hw - 1, bd - 1);
                if (chestSlotPos != null
                    && placeContainerAt(bot, site, chestSlotPos, cSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                    return true;
                }
            }
        }

        // 2b. Crafting Table
        if (site.craftingTablePos == null || !(level.getBlockState(site.craftingTablePos.toPos()).getBlock() instanceof CraftingTableBlock)) {
            int tSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CRAFTING_TABLE));
            if (tSlot >= 0) {
                BlockPos tablePos = solveAccessibleStationSlot(level, site, "TABLE", null, hw - 1, -(fd - 1));
                if (tablePos != null && placeSiteBlock(bot, site, tablePos, tSlot, "FUNCTIONAL", moveExec, fallMit, arbiter)) {
                    site.craftingTablePos = new PosDto(tablePos);
                    saveAsync();
                    return true;
                }
            }
        }

        // 2c. Furnace
        if (site.furnacePos == null || !(level.getBlockState(site.furnacePos.toPos()).getBlock() instanceof AbstractFurnaceBlock)) {
            int fSlot = findItemInInventory(bot.getInventory(),
                s -> s.is(Items.FURNACE) || s.is(Items.BLAST_FURNACE) || s.is(Items.SMOKER));
            if (fSlot >= 0) {
                BlockPos furnacePos = solveAccessibleStationSlot(level, site, "FURNACE", null, hw - 1, 0);
                if (furnacePos != null
                    && placeDirectionalFunctionalAt(bot, site, furnacePos, fSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                    site.furnacePos = new PosDto(furnacePos);
                    saveAsync();
                    return true;
                }
            }
        }

        // 2d. Bed (solves 2-cell + vanilla respawn dismount legality!)
        Direction backDir = out.getOpposite();
        if (site.bedHeadPos == null || !(level.getBlockState(site.bedHeadPos.toPos()).getBlock() instanceof BedBlock)) {
            int bSlot = findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof BedItem);
            if (bSlot >= 0) {
                BlockPos bedFoot = solveAccessibleStationSlot(level, site, "BED", backDir, -(hw - 1), 0);
                if (bedFoot != null && placeBedAt(bot, site, bedFoot, bedFoot.relative(backDir), backDir, bSlot, moveExec, fallMit, arbiter)) {
                    return true;
                }
            }
        }

        // 2e. Outdoor Porch Campfire
        BlockPos campPos = localToWorld(center, out, hw, 0, -(fd + 1));
        if (level.getBlockState(campPos).getBlock() instanceof CampfireBlock) {
            site.campfirePos = new PosDto(campPos);
        } else {
            int cfSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CAMPFIRE));
            if (cfSlot >= 0 && level.getBlockState(campPos.below()).isFaceSturdy(level, campPos.below(), Direction.UP)
                && isClearOrReplaceable(level, campPos) && isClearOrReplaceable(level, campPos.above())) {
                if (placeSiteBlock(bot, site, campPos, cfSlot, "FUNCTIONAL", moveExec, fallMit, arbiter)) {
                    site.campfirePos = new PosDto(campPos);
                    saveAsync();
                    return true;
                }
            }
        }

        if (shellOptional && countShellBlocks(bot.getInventory()) < 6) {
            return false;
        }

        // 3. Adaptive Incremental Enclosure Closure (closes only open perimeter cells, reusing natural cliffs!)
        for (int dy = 0; dy < rd; dy++) {
            for (int u = -hw; u <= hw; u++) {
                for (int v = -fd; v <= bd; v++) {
                    if (Math.abs(u) < hw && v > -fd && v < bd) continue;
                    if (u == 0 && v == -fd && dy <= 1) continue; // Doorway!
                    boolean isWindow = dy == 1 && ((Math.abs(u) == hw && v == 0) || (u == 0 && v == bd));
                    BlockPos wp = localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(wp);
                    if (isWindow) {
                        if (cur.isAir() || cur.canBeReplaced()) {
                            int winSlot = findWindowBlockSlot(bot.getInventory());
                            if (winSlot >= 0 && placeSiteBlock(bot, site, wp, winSlot, "WINDOW", moveExec, fallMit, arbiter)) {
                                return true;
                            }
                        }
                        continue;
                    }
                    if (cur.isAir() || cur.canBeReplaced()) {
                        int sSlot = findShellBlockSlot(bot.getInventory());
                        if (sSlot < 0) return false;
                        if (placeSiteBlock(bot, site, wp, sSlot, "WALL", moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    }
                }
            }
        }

        // 4. Wooden Door at doorway (0, 0..1, -fd)
        BlockPos doorLower = localToWorld(center, out, 0, 0, -fd);
        if (level.getBlockState(doorLower).getBlock() instanceof DoorBlock) {
            site.doorPos = new PosDto(doorLower);
        } else {
            int dSlot = findItemInInventory(bot.getInventory(),
                s -> s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof DoorBlock && !s.is(Items.IRON_DOOR));
            if (dSlot >= 0 && placeDoorAt(bot, site, doorLower, out, dSlot, moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // 5. Indoor Torch Lighting (ensure BlockLight >= 9 inside)
        if (level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, center) < 9) {
            BlockPos torchFloorSlot = solveAccessibleStationSlot(level, site, "TORCH", null, -(hw - 1), -(fd - 1));
            if (torchFloorSlot != null && isClearOrReplaceable(level, torchFloorSlot)) {
                int trSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.TORCH) || s.is(Items.LANTERN));
                if (trSlot >= 0 && placeSiteBlock(bot, site, torchFloorSlot, trSlot, "TORCH", moveExec, fallMit, arbiter)) {
                    return true;
                }
            }
        }

        // 6. Roof closure at dy = rd (preserves headroom above Chest/Bed/Interior)
        for (int u = -hw; u <= hw; u++) {
            for (int v = -fd; v <= bd; v++) {
                BlockPos rp = localToWorld(center, out, u, rd, v);
                BlockState cur = level.getBlockState(rp);
                if (cur.isAir() || cur.canBeReplaced()) {
                    int sSlot = findShellBlockSlot(bot.getInventory());
                    if (sSlot < 0) return false;
                    if (placeSiteBlock(bot, site, rp, sSlot, "ROOF", moveExec, fallMit, arbiter)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    // =========================================================================
    // 4-Phase Autonomous Relocation Pipeline (/fish relocate or Admin Order)
    // =========================================================================

    public synchronized String startRelocation(AgentPlayer bot, @Nullable BlockPos targetHint, String reason) {
        if (!HomeGravityField.primaryHomeDim().equals(bot.serverLevel().dimension().location().toString())) {
            return "not_in_primary_home_dim";
        }
        if (hasHomestead() && DATA.relocatePhase == RelocatePhase.NONE) {
            DATA.oldSiteToMigrate = DATA.activeSite;
            DATA.oldBelievedStock = new LinkedHashMap<>(DATA.believedChestStock);
            DATA.activeSite = new SiteSnapshot();
            DATA.believedChestStock = new LinkedHashMap<>();
        }
        DATA.relocateHintPos = targetHint != null ? new PosDto(targetHint) : null;
        DATA.relocateReason = (reason == null || reason.isBlank()) ? "管理员要求搬家迁址" : reason;
        DATA.relocatePhase = RelocatePhase.SCOUT_NEW_SITE;
        saveAsync();
        AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_START", 0L,
            "reason=" + DATA.relocateReason + " hint=" + (targetHint != null ? targetHint.toShortString() : "auto"));
        return "relocation_started";
    }

    public synchronized boolean tickRelocation(
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (DATA.relocatePhase == RelocatePhase.NONE) return false;
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.primaryHomeDim().equals(level.dimension().location().toString())) return false;

        switch (DATA.relocatePhase) {
            case SCOUT_NEW_SITE -> {
                BlockPos hint = DATA.relocateHintPos != null ? DATA.relocateHintPos.toPos() : null;
                BlockPos avoidOld = DATA.oldSiteToMigrate != null ? DATA.oldSiteToMigrate.anchorPos() : null;
                if (hint != null && bot.blockPosition().distSqr(hint) > 20.0 * 20.0) {
                    moveExec.tickNavigate(bot, hint, 4.0, false, false, false, 0.92, true, fallMit, arbiter);
                    return true;
                }
                SiteSnapshot found = scoutHomesteadSite(bot, hint, avoidOld);
                if (found == null && hint != null) {
                    // Fallback: expand search without strict hint if exact spot was uneven/blocked
                    found = scoutHomesteadSite(bot, null, avoidOld);
                }
                if (found == null) {
                    AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_SCOUT_RETRY", 5_000L, "walking_outward");
                    // Restore old site if completely unable to find pad nearby? Walk 20m first
                    BlockPos roam = bot.blockPosition().offset(20, 0, 16);
                    double sy = Pathfinder.findBestSurfaceInColumn(level, roam.getX(), roam.getZ(), bot.getY() - 8, bot.getY() + 8, bot.getY());
                    if (!Double.isNaN(sy)) {
                        moveExec.tickNavigate(bot, new BlockPos(roam.getX(), (int) Math.floor(sy), roam.getZ()), 2.5, false, false, false, 0.88, true, fallMit, arbiter);
                    }
                    return true;
                }
                DATA.activeSite = found;
                HomeGravityField.upsert(HomeGravityField.OVERWORLD_DIM, "homestead", found.anchorPos(), 28.0, 1.8);
                DATA.relocatePhase = RelocatePhase.BUILD_NEW_BASE;
                saveAsync();
                AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_SITE_LOCKED", 0L,
                    "newAnchor=" + found.anchorPos().toShortString());
                return true;
            }

            case BUILD_NEW_BASE -> {
                // Ensure we have wood/chest to establish new receiving pad; craft a chest if we have 8 planks/2 logs
                Inventory inv = bot.getInventory();
                if (DATA.activeSite.chestPos == null
                    && findItemInInventory(inv, s -> s.is(Items.CHEST) || s.is(Items.BARREL)) < 0) {
                    if (!TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot)) {
                        // If we have an old base with a chest, move straight to SHUTTLE_TRANSFER to bring materials/chest!
                        if (DATA.oldSiteToMigrate != null) {
                            DATA.relocatePhase = RelocatePhase.SHUTTLE_TRANSFER;
                            saveAsync();
                            return true;
                        }
                    }
                }
                boolean building = tickBuildSiteStep(bot, DATA.activeSite, moveExec, fallMit, arbiter, true);
                if (!building) {
                    DATA.relocatePhase = DATA.oldSiteToMigrate != null
                        ? RelocatePhase.SHUTTLE_TRANSFER
                        : RelocatePhase.NONE;
                    saveAsync();
                }
                return true;
            }

            case SHUTTLE_TRANSFER -> {
                if (DATA.oldSiteToMigrate == null) {
                    DATA.relocatePhase = RelocatePhase.NONE;
                    saveAsync();
                    return false;
                }
                return tickShuttleTransfer(bot, level, moveExec, fallMit, arbiter);
            }

            case DISMANTLE_OLD_SHELL -> {
                if (DATA.oldSiteToMigrate == null || DATA.oldSiteToMigrate.placedBlocks.isEmpty()) {
                    finishRelocation(bot);
                    return false;
                }
                return tickDismantleOldShell(bot, level, moveExec, fallMit, arbiter);
            }

            default -> { return false; }
        }
    }

    private boolean tickShuttleTransfer(
        AgentPlayer bot, ServerLevel level, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        SiteSnapshot oldSite = DATA.oldSiteToMigrate;
        SiteSnapshot newSite = DATA.activeSite;
        Inventory inv = bot.getInventory();
        int freeSlots = countEmptyMainSlots(inv);

        boolean carryingTransferredStations = findItemInInventory(inv,
            s -> s.is(Items.CHEST) || s.is(Items.BARREL) || s.is(Items.FURNACE)
                || s.is(Items.CRAFTING_TABLE) || s.getItem() instanceof BedItem) >= 0;

        // If backpack is nearly full (<= 2 free slots) OR old functional stations/loot are all picked up -> deliver to newSite!
        boolean oldHasRemainingStationsOrChest = hasRemainingOldStations(level, oldSite);
        if (freeSlots <= 2 || (!oldHasRemainingStationsOrChest && (carryingTransferredStations || freeSlots < 26))) {
            BlockPos newCenter = newSite.anchorPos();
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(newCenter)) > 3.6) {
                moveExec.tickNavigate(bot, newCenter, 2.2, false, false, false, 0.92, true, fallMit, arbiter);
                return true;
            }
            // Install any carried functional stations (chest, bed, furnace, table) at newSite first!
            if (tickBuildSiteStep(bot, newSite, moveExec, fallMit, arbiter, true)) {
                return true;
            }
            // Deposit hauled cargo into new chest
            if (newSite.chestPos != null) {
                Container newChest = resolveAccessibleOwnedContainer(level, newSite.chestPos.toPos());
                if (newChest != null) {
                    depositSurplusIntoOpenedChest(bot, newChest);
                }
            }
            if (!oldHasRemainingStationsOrChest) {
                DATA.relocatePhase = RelocatePhase.DISMANTLE_OLD_SHELL;
                saveAsync();
            }
            return true;
        }

        if (!oldHasRemainingStationsOrChest) {
            DATA.relocatePhase = RelocatePhase.DISMANTLE_OLD_SHELL;
            saveAsync();
            return true;
        }

        // Walk to old site to collect furnace contents, chest contents, and functional blocks
        BlockPos oldTarget = pickNextOldStationPos(level, oldSite);
        if (oldTarget == null) {
            DATA.relocatePhase = RelocatePhase.DISMANTLE_OLD_SHELL;
            saveAsync();
            return true;
        }

        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(oldTarget)) > 3.5) {
            moveExec.tickNavigate(bot, oldTarget, 2.0, false, false, false, 0.92, true, fallMit, arbiter);
            return true;
        }

        // 1. Empty furnace slots before breaking it!
        if (oldSite.furnacePos != null && oldTarget.equals(oldSite.furnacePos.toPos())) {
            BlockEntity be = level.getBlockEntity(oldTarget);
            if (be instanceof AbstractFurnaceBlockEntity fbe) {
                for (int s = 0; s < 3; s++) {
                    ItemStack st = fbe.getItem(s);
                    if (!st.isEmpty()) {
                        if (inv.add(st.copy())) fbe.setItem(s, ItemStack.EMPTY);
                    }
                }
                fbe.setChanged();
            }
            level.destroyBlock(oldTarget, true, bot);
            pickupNearbyDropsImmediate(level, bot, oldTarget);
            oldSite.furnacePos = null;
            removePlacedRecord(oldSite, oldTarget);
            saveAsync();
            return true;
        }

        // 2. Withdraw stacks from old chest first; only break old chest once empty!
        if (oldSite.chestPos != null && oldTarget.equals(oldSite.chestPos.toPos())) {
            Container oldChest = resolveAccessibleOwnedContainer(level, oldTarget);
            if (oldChest != null) {
                boolean anyLeft = false;
                for (int s = 0; s < oldChest.getContainerSize(); s++) {
                    ItemStack st = oldChest.getItem(s);
                    if (st.isEmpty()) continue;
                    if (countEmptyMainSlots(inv) <= 1) {
                        anyLeft = true;
                        break;
                    }
                    ItemStack copy = st.copy();
                    if (inv.add(copy)) {
                        oldChest.setItem(s, ItemStack.EMPTY);
                    } else {
                        oldChest.setItem(s, copy);
                        anyLeft = true;
                        break;
                    }
                }
                oldChest.setChanged();
                if (anyLeft) return true; // Backpack full -> next tick delivers this load to new base!
            }
            level.destroyBlock(oldTarget, true, bot);
            pickupNearbyDropsImmediate(level, bot, oldTarget);
            oldSite.chestPos = null;
            removePlacedRecord(oldSite, oldTarget);
            saveAsync();
            return true;
        }

        // 3. Reclaim bed, crafting table, or campfire
        level.destroyBlock(oldTarget, true, bot);
        pickupNearbyDropsImmediate(level, bot, oldTarget);
        if (oldSite.bedHeadPos != null && (oldTarget.equals(oldSite.bedHeadPos.toPos()) || (oldSite.bedFootPos != null && oldTarget.equals(oldSite.bedFootPos.toPos())))) {
            oldSite.bedHeadPos = null;
            oldSite.bedFootPos = null;
        }
        if (oldSite.craftingTablePos != null && oldTarget.equals(oldSite.craftingTablePos.toPos())) {
            oldSite.craftingTablePos = null;
        }
        if (oldSite.campfirePos != null && oldTarget.equals(oldSite.campfirePos.toPos())) {
            oldSite.campfirePos = null;
        }
        removePlacedRecord(oldSite, oldTarget);
        saveAsync();
        return true;
    }

    private boolean tickDismantleOldShell(
        AgentPlayer bot, ServerLevel level, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        SiteSnapshot oldSite = DATA.oldSiteToMigrate;
        // Sort placed blocks Top-Down (highest Y first, TORCH/DOOR before WALL/FLOOR)
        oldSite.placedBlocks.removeIf(r -> level.getBlockState(r.pos()).isAir());
        if (oldSite.placedBlocks.isEmpty()) {
            finishRelocation(bot);
            return false;
        }

        oldSite.placedBlocks.sort(Comparator
            .<PlacedBlockRecord>comparingInt(r -> "TORCH".equals(r.role) || "DOOR".equals(r.role) ? 1000 : r.y)
            .reversed());

        PlacedBlockRecord next = oldSite.placedBlocks.get(0);
        BlockPos p = next.pos();
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(p)) > 4.0) {
            moveExec.tickNavigate(bot, p, 2.5, false, false, false, 0.90, true, fallMit, arbiter);
            return true;
        }
        if (actionCooldownTicks > 0) return true;

        // Do not dig out natural ground level FLOOR if it would leave an ugly pit; only remove elevated floor or structures!
        if ("FLOOR".equals(next.role) && p.getY() <= oldSite.anchorY - 1) {
            BlockState below = level.getBlockState(p.below());
            if (!below.isAir()) {
                oldSite.placedBlocks.remove(0);
                saveAsync();
                return true;
            }
        }

        level.destroyBlock(p, true, bot);
        bot.swing(InteractionHand.MAIN_HAND, true);
        pickupNearbyDropsImmediate(level, bot, p);
        oldSite.placedBlocks.remove(0);
        actionCooldownTicks = 4;
        saveAsync();
        return true;
    }

    private void finishRelocation(AgentPlayer bot) {
        BlockPos newPos = DATA.activeSite.anchorPos();
        DATA.oldSiteToMigrate = null;
        DATA.oldBelievedStock.clear();
        DATA.relocatePhase = RelocatePhase.NONE;
        DATA.siteInsecurity = 0.0;
        HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", newPos, 28.0, 1.8);
        saveAsync();
        AgentTelemetryProbe.record("HOMESTEAD", "RELOCATE_COMPLETE", 0L, "newPos=" + newPos.toShortString());
        BridgeServer.emitActionEvent(bot, "homestead_relocated",
            String.format("迁址完成：旧基地已拆除，新基地落户在 (%d,%d,%d)。",
                newPos.getX(), newPos.getY(), newPos.getZ()));
    }

    // =========================================================================
    // Low-Level Placement & Helpers
    // =========================================================================

    private static boolean hasRemainingOldStations(ServerLevel level, SiteSnapshot old) {
        return pickNextOldStationPos(level, old) != null;
    }

    @Nullable
    private static BlockPos pickNextOldStationPos(ServerLevel level, SiteSnapshot old) {
        if (old.furnacePos != null && !level.getBlockState(old.furnacePos.toPos()).isAir()) return old.furnacePos.toPos();
        if (old.chestPos != null && !level.getBlockState(old.chestPos.toPos()).isAir()) return old.chestPos.toPos();
        if (old.bedHeadPos != null && !level.getBlockState(old.bedHeadPos.toPos()).isAir()) return old.bedHeadPos.toPos();
        if (old.craftingTablePos != null && !level.getBlockState(old.craftingTablePos.toPos()).isAir()) return old.craftingTablePos.toPos();
        if (old.campfirePos != null && !level.getBlockState(old.campfirePos.toPos()).isAir()) return old.campfirePos.toPos();
        return null;
    }

    private static void removePlacedRecord(SiteSnapshot site, BlockPos pos) {
        site.placedBlocks.removeIf(r -> r.x == pos.getX() && r.y == pos.getY() && r.z == pos.getZ());
    }

    private void recordSitePlacement(SiteSnapshot site, BlockPos pos, Block block, String role) {
        removePlacedRecord(site, pos);
        site.placedBlocks.add(new PlacedBlockRecord(pos, BuiltInRegistries.BLOCK.getKey(block).getPath(), role));
        saveAsync();
    }

    private static boolean ensureReachOrStepAside(
        AgentPlayer bot, BlockPos targetPos, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        // Do not stand inside the block we're trying to place!
        // Use tight 0.22m clearance & direct repulsion impulse so 0.7m nav tolerance NEVER deadlocks on 0.15m AABB overlap!
        net.minecraft.world.phys.AABB blockBox = new net.minecraft.world.phys.AABB(targetPos).inflate(0.05);
        if (bot.getBoundingBox().intersects(blockBox)) {
            Vec3 away = bot.position().subtract(Vec3.atBottomCenterOf(targetPos));
            double horiz = Math.hypot(away.x, away.z);
            for (int distStep = 2; distStep >= 1; distStep--) {
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    BlockPos side = targetPos.relative(d, distStep);
                    if (Pathfinder.isStandable(bot.serverLevel(), side, false)
                        && !new net.minecraft.world.phys.AABB(side).inflate(0.05).intersects(blockBox)) {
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

    private static int findFoundationFillSlot(Inventory inv) {
        // Prefer natural earth/stone for grading holes before spending planks/shell blocks
        int dirtOrRock = findItemInInventory(inv, st ->
            st.is(Items.DIRT) || st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE)
                || st.is(Items.STONE) || st.is(Items.ANDESITE) || st.is(Items.GRANITE) || st.is(Items.DIORITE));
        return dirtOrRock >= 0 ? dirtOrRock : findShellBlockSlot(inv);
    }

    private boolean placeSiteBlock(
        AgentPlayer bot, SiteSnapshot site, BlockPos pos, int invSlot, String role,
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

            // Prefer vanilla useItemOn against an adjacent solid support face (sneak-click if anchor is interactive!)
            boolean placed = false;
            boolean prevShift = bot.isShiftKeyDown();
            try {
                for (Direction d : Direction.values()) {
                    BlockPos anchor = pos.relative(d);
                    BlockState anchorState = level.getBlockState(anchor);
                    if (!anchorState.getCollisionShape(level, anchor).isEmpty()) {
                        boolean interactiveAnchor = anchorState.hasBlockEntity()
                            || anchorState.getBlock() instanceof CraftingTableBlock
                            || anchorState.getBlock() instanceof DoorBlock
                            || anchorState.getBlock() instanceof BedBlock;
                        bot.setShiftKeyDown(interactiveAnchor);
                        Vec3 hitVec = Vec3.atCenterOf(anchor).add(Vec3.atLowerCornerOf(d.getOpposite().getUnitVec3i()).scale(0.5));
                        BlockHitResult hit = new BlockHitResult(hitVec, d.getOpposite(), anchor, false);
                        var res = bot.gameMode.useItemOn(bot, level, stack, InteractionHand.MAIN_HAND, hit);
                        if (res.consumesAction() && !level.getBlockState(pos).isAir()) {
                            placed = true;
                            break;
                        }
                    }
                }
            } finally {
                bot.setShiftKeyDown(prevShift);
            }
            if (!placed && level.getBlockState(pos).canBeReplaced()) {
                BlockState state = block instanceof TorchBlock && !(block instanceof WallTorchBlock)
                    ? Blocks.TORCH.defaultBlockState()
                    : block.defaultBlockState();
                if (block instanceof CampfireBlock) state = state.setValue(CampfireBlock.LIT, true);
                level.setBlock(pos, state, 3);
                stack.shrink(1);
                placed = true;
            }
            if (placed) {
                bot.swing(InteractionHand.MAIN_HAND, true);
                recordSitePlacement(site, pos, block, role);
                actionCooldownTicks = 5;
                lastBuildStepMadeRealProgress = true;
            }
        });
        return true;
    }

    private boolean placeContainerAt(
        AgentPlayer bot, SiteSnapshot site, BlockPos pos, int invSlot, Direction facing,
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
            BlockState state = block.defaultBlockState();
            if (block instanceof ChestBlock) {
                state = state.setValue(ChestBlock.FACING, facing).setValue(ChestBlock.TYPE, ChestType.SINGLE);
            } else if (block instanceof BarrelBlock) {
                state = state.setValue(BarrelBlock.FACING, facing);
            }
            level.setBlock(pos, state, 3);
            if (block instanceof ChestBlock && ChestBlock.isChestBlockedAt(level, pos)) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                return;
            }
            stack.shrink(1);
            bot.swing(InteractionHand.MAIN_HAND, true);
            site.chestPos = new PosDto(pos);
            recordSitePlacement(site, pos, block, "FUNCTIONAL");
            actionCooldownTicks = 6;
            lastBuildStepMadeRealProgress = true;
            AgentTelemetryProbe.record("HOMESTEAD", "PLACE_CONTAINER", 0L, "pos=" + pos.toShortString());
        });
        return true;
    }

    private boolean placeDirectionalFunctionalAt(
        AgentPlayer bot, SiteSnapshot site, BlockPos pos, int invSlot, Direction facing,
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
            BlockState state = block.defaultBlockState();
            if (state.hasProperty(AbstractFurnaceBlock.FACING)) {
                state = state.setValue(AbstractFurnaceBlock.FACING, facing);
            }
            level.setBlock(pos, state, 3);
            stack.shrink(1);
            bot.swing(InteractionHand.MAIN_HAND, true);
            recordSitePlacement(site, pos, block, "FUNCTIONAL");
            actionCooldownTicks = 6;
            lastBuildStepMadeRealProgress = true;
        });
        return true;
    }

    private boolean placeBedAt(
        AgentPlayer bot, SiteSnapshot site, BlockPos footPos, BlockPos headPos, Direction facing, int invSlot,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, footPos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canEditClaim(bot, footPos) || !CompatBridge.canEditClaim(bot, headPos)) return false;

        Vec3 aimCenter = Vec3.atCenterOf(footPos);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_bed_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_bed_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 32.0f)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BedItem bi)) return;

            Block bedBlock = bi.getBlock();
            BlockState footState = bedBlock.defaultBlockState()
                .setValue(BedBlock.FACING, facing)
                .setValue(BedBlock.PART, BedPart.FOOT);
            BlockState headState = bedBlock.defaultBlockState()
                .setValue(BedBlock.FACING, facing)
                .setValue(BedBlock.PART, BedPart.HEAD);

            level.setBlock(footPos, footState, 3);
            level.setBlock(headPos, headState, 3);

            if (BedBlock.findStandUpPosition(EntityType.PLAYER, level, headPos, facing, 0.0f).isEmpty()) {
                level.setBlock(headPos, Blocks.AIR.defaultBlockState(), 3);
                level.setBlock(footPos, Blocks.AIR.defaultBlockState(), 3);
                return;
            }

            stack.shrink(1);
            bot.swing(InteractionHand.MAIN_HAND, true);
            site.bedFootPos = new PosDto(footPos);
            site.bedHeadPos = new PosDto(headPos);
            recordSitePlacement(site, footPos, bedBlock, "FUNCTIONAL");
            recordSitePlacement(site, headPos, bedBlock, "FUNCTIONAL");

            bot.setRespawnPosition(level.dimension(), headPos, facing.toYRot(), false, false);
            HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", site.anchorPos(), 28.0, 1.8);
            actionCooldownTicks = 8;
            lastBuildStepMadeRealProgress = true;
            AgentTelemetryProbe.record("HOMESTEAD", "PLACE_BED_AND_BIND_SPAWN", 0L, "head=" + headPos.toShortString());
        });
        return true;
    }

    private boolean placeDoorAt(
        AgentPlayer bot, SiteSnapshot site, BlockPos lowerPos, Direction outward, int invSlot,
        MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!ensureReachOrStepAside(bot, lowerPos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        BlockPos upperPos = lowerPos.above();
        if (!isClearOrReplaceable(level, lowerPos) || !isClearOrReplaceable(level, upperPos)) return false;

        Vec3 aimCenter = Vec3.atCenterOf(lowerPos);
        GazeController gaze = bot.getController().getGaze();
        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, "homestead_door_look",
            () -> gaze.trackPoint(bot, aimCenter, 0.95f, false));
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 1, "homestead_door_place", true, () -> {
            if (!GazeController.isLookAligned(bot, aimCenter, 32.0f)) return;
            if (!isClearOrReplaceable(level, lowerPos) || !isClearOrReplaceable(level, upperPos)) return;
            int hot = promoteToHotbar(bot.getInventory(), invSlot);
            bot.getInventory().selected = hot;
            ItemStack stack = bot.getInventory().getItem(hot);
            if (!(stack.getItem() instanceof BlockItem bi) || !(bi.getBlock() instanceof DoorBlock doorBlock)) return;
            BlockState lower = doorBlock.defaultBlockState()
                .setValue(DoorBlock.FACING, outward.getOpposite())
                .setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER)
                .setValue(DoorBlock.OPEN, false);
            BlockState upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
            level.setBlock(lowerPos, lower, 3);
            level.setBlock(upperPos, upper, 3);
            stack.shrink(1);
            bot.swing(InteractionHand.MAIN_HAND, true);
            site.doorPos = new PosDto(lowerPos);
            recordSitePlacement(site, lowerPos, doorBlock, "DOOR");
            actionCooldownTicks = 6;
            lastBuildStepMadeRealProgress = true;
        });
        return true;
    }

    private static void pickupNearbyDropsImmediate(ServerLevel level, AgentPlayer bot, BlockPos pos) {
        // Player-symmetric pickup: only touch nearby items within vanilla pickup reach whose pickupDelay elapsed
        var drops = level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
            new net.minecraft.world.phys.AABB(pos).inflate(2.2));
        for (var ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.2) {
                ie.playerTouch(bot);
            }
        }
    }

    public synchronized void commitActiveSite(SiteSnapshot site) {
        DATA.activeSite = site;
        HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", site.anchorPos(), 28.0, 1.8);
        saveAsync();
    }

    @FunctionalInterface
    public interface StackPred {
        boolean test(ItemStack s);
    }

    public static int findItemInInventory(Inventory inv, StackPred pred) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && pred.test(s)) return i;
        }
        return -1;
    }

    public static int promoteToHotbar(Inventory inv, int slot) {
        if (slot >= 0 && slot < 9) return slot;
        int spare = (inv.player instanceof AgentPlayer bot)
            ? LoadoutPrepPlanner.selectHotbarVictimSlot(bot)
            : 8;
        ItemStack tmp = inv.getItem(spare);
        inv.setItem(spare, inv.getItem(slot));
        inv.setItem(slot, tmp);
        return spare;
    }

    public static int countEmptyMainSlots(Inventory inv) {
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) empty++;
        }
        return empty;
    }

    public static int findShellBlockSlot(Inventory inv) {
        return findItemInInventory(inv, s -> s.is(ItemTags.PLANKS)
            || s.is(Items.COBBLESTONE) || s.is(Items.COBBLED_DEEPSLATE)
            || s.is(Items.STONE_BRICKS));
    }

    public static int countShellBlocks(Inventory inv) {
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

    private static int findWindowBlockSlot(Inventory inv) {
        return findItemInInventory(inv, s -> {
            if (s.is(ItemTags.WOODEN_FENCES)) return true;
            if (s.getItem() instanceof BlockItem bi) {
                BlockState bs = bi.getBlock().defaultBlockState();
                return !bs.canOcclude() && !bs.isAir()
                    && (bi.getBlock() instanceof net.minecraft.world.level.block.IronBarsBlock
                        || bi.getBlock() instanceof net.minecraft.world.level.block.TransparentBlock);
            }
            return false;
        });
    }
}
