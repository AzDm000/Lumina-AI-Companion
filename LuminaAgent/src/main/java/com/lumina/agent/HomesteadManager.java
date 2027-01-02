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
        // Single mutable axis-aligned envelope (stored in rooms[0] for 100% homestead.json compatibility)
        public List<HomesteadLayout.RoomVolume> rooms = new ArrayList<>();
        public List<HomesteadLayout.StationRecord> stations = new ArrayList<>();
        /** Old exterior wall/roof blocks scheduled for removal ONLY AFTER an in-place expansion's new outer shell closes. */
        public List<PosDto> pendingPartitionClear = new ArrayList<>();

        public int hw() { return halfWidthU >= 2 && halfWidthU <= 6 ? halfWidthU : 2; }
        public int fd() { return frontDepthV >= 2 && frontDepthV <= 6 ? frontDepthV : 2; }
        public int bd() { return backDepthV >= 2 && backDepthV <= 6 ? backDepthV : 2; }
        public int rd() { return roofDy >= 3 && roofDy <= HomesteadLayout.MAX_INTERIOR_HEIGHT ? roofDy : 3; }

        public BlockPos anchorPos() { return new BlockPos(anchorX, anchorY, anchorZ); }
        public Direction outwardDir() {
            Direction d = Direction.byName(facing == null ? "south" : facing.toLowerCase());
            return (d == null || d.getAxis().isVertical()) ? Direction.SOUTH : d;
        }

        public HomesteadLayout.RoomVolume envelope() {
            ensureDefaultsAndMigrate();
            return rooms.get(0);
        }

        public boolean isPendingPartitionPos(BlockPos p) {
            if (pendingPartitionClear == null || pendingPartitionClear.isEmpty()) return false;
            for (PosDto d : pendingPartitionClear) {
                if (d != null && d.x == p.getX() && d.y == p.getY() && d.z == p.getZ()) return true;
            }
            return false;
        }

        /** Ensures single mutable envelope & station registry are initialized and migrates legacy saves cleanly. */
        public void ensureDefaultsAndMigrate() {
            if (placedBlocks == null) placedBlocks = new ArrayList<>();
            if (pendingPartitionClear == null) pendingPartitionClear = new ArrayList<>();
            if (rooms == null) rooms = new ArrayList<>();
            if (rooms.isEmpty()) {
                rooms.add(HomesteadLayout.defaultCoreRoom(hw(), fd(), bd(), rd()));
            } else if (rooms.size() > 1) {
                HomesteadLayout.RoomVolume unified = HomesteadLayout.collapseToSingleEnvelope(rooms);
                rooms.clear();
                rooms.add(unified);
            }
            if (stations == null) stations = new ArrayList<>();
            if (chestPos != null && !hasStationAt(chestPos.toPos())) {
                stations.add(new HomesteadLayout.StationRecord("storage_0", chestPos.toPos(), null, HomesteadLayout.StationCapability.STORAGE, "chest"));
            }
            if (craftingTablePos != null && !hasStationAt(craftingTablePos.toPos())) {
                stations.add(new HomesteadLayout.StationRecord("crafting_0", craftingTablePos.toPos(), null, HomesteadLayout.StationCapability.CRAFTING, "crafting_table"));
            }
            if (furnacePos != null && !hasStationAt(furnacePos.toPos())) {
                stations.add(new HomesteadLayout.StationRecord("smelting_0", furnacePos.toPos(), null, HomesteadLayout.StationCapability.SMELTING, "furnace"));
            }
            if (bedFootPos != null && bedHeadPos != null && !hasStationAt(bedFootPos.toPos())) {
                stations.add(new HomesteadLayout.StationRecord("sleep_0", bedFootPos.toPos(), bedHeadPos.toPos(), HomesteadLayout.StationCapability.SLEEP, "bed"));
            }
            if (campfirePos != null && !hasStationAt(campfirePos.toPos())) {
                stations.add(new HomesteadLayout.StationRecord("campfire_0", campfirePos.toPos(), null, HomesteadLayout.StationCapability.CAMPFIRE, "campfire"));
            }
        }

        public boolean hasStationAt(BlockPos p) {
            if (stations == null) return false;
            for (HomesteadLayout.StationRecord sr : stations) {
                if (sr != null && sr.occupies(p)) return true;
            }
            return false;
        }

        // O(1) transient packed BlockPos index over placedBlocks (eliminates O(N) linear scan in isOwnedBlockPos!)
        transient Set<Long> ownedPlacedPacked = null;
        transient int ownedPlacedPackedSize = -1;

        boolean hasPlacedAt(BlockPos pos) {
            if (placedBlocks == null || placedBlocks.isEmpty()) return false;
            if (ownedPlacedPacked == null || ownedPlacedPackedSize != placedBlocks.size()) {
                Set<Long> set = new HashSet<>(Math.max(16, placedBlocks.size() * 2));
                for (PlacedBlockRecord r : placedBlocks) {
                    set.add(BlockPos.asLong(r.x, r.y, r.z));
                }
                ownedPlacedPacked = set;
                ownedPlacedPackedSize = placedBlocks.size();
            }
            return ownedPlacedPacked.contains(pos.asLong());
        }

        void invalidatePlacedIndex() {
            ownedPlacedPacked = null;
            ownedPlacedPackedSize = -1;
        }

        public void registerStation(
            BlockPos pos, @Nullable BlockPos secondaryPos, HomesteadLayout.StationCapability cap, Block block
        ) {
            ensureDefaultsAndMigrate();
            stations.removeIf(sr -> sr == null || sr.occupies(pos) || (secondaryPos != null && sr.occupies(secondaryPos)));
            String blockId = BuiltInRegistries.BLOCK.getKey(block).getPath();
            String id = cap.name().toLowerCase() + "_" + stations.size();
            stations.add(new HomesteadLayout.StationRecord(id, pos, secondaryPos, cap, blockId));
            // Keep primary legacy single-fields synchronized for backwards compatibility
            switch (cap) {
                case STORAGE -> { if (chestPos == null) chestPos = new PosDto(pos); }
                case CRAFTING -> { if (craftingTablePos == null) craftingTablePos = new PosDto(pos); }
                case SMELTING -> { if (furnacePos == null) furnacePos = new PosDto(pos); }
                case SLEEP -> {
                    bedFootPos = new PosDto(pos);
                    bedHeadPos = new PosDto(secondaryPos != null ? secondaryPos : pos);
                }
                case CAMPFIRE -> { if (campfirePos == null) campfirePos = new PosDto(pos); }
                default -> {}
            }
        }

        public void removeStationAt(BlockPos pos) {
            if (stations != null) {
                stations.removeIf(sr -> sr == null || sr.occupies(pos));
            }
            if (chestPos != null && chestPos.toPos().equals(pos)) {
                chestPos = findFirstPosByCap(HomesteadLayout.StationCapability.STORAGE);
            }
            if (craftingTablePos != null && craftingTablePos.toPos().equals(pos)) {
                craftingTablePos = findFirstPosByCap(HomesteadLayout.StationCapability.CRAFTING);
            }
            if (furnacePos != null && furnacePos.toPos().equals(pos)) {
                furnacePos = findFirstPosByCap(HomesteadLayout.StationCapability.SMELTING);
            }
            if ((bedHeadPos != null && bedHeadPos.toPos().equals(pos))
                || (bedFootPos != null && bedFootPos.toPos().equals(pos))) {
                bedFootPos = null;
                bedHeadPos = null;
            }
            if (campfirePos != null && campfirePos.toPos().equals(pos)) {
                campfirePos = findFirstPosByCap(HomesteadLayout.StationCapability.CAMPFIRE);
            }
        }

        @Nullable
        private PosDto findFirstPosByCap(HomesteadLayout.StationCapability cap) {
            if (stations == null) return null;
            for (HomesteadLayout.StationRecord sr : stations) {
                if (sr != null && sr.pos != null && sr.capabilityEnum() == cap) return sr.pos;
            }
            return null;
        }
    }

    /**
     * Persisted, Crash/Preemption-Resilient Atomic Container Migration Intent:
     * Stores ONLY the declarative intent (srcPos -> dstPos, preferred equivalent storage blockId) — never volatile
     * sub-step counters! Resuming after combat, long-range chase, chunk unload, or server restart re-derives the
     * exact next step purely from live world + inventory invariants.
     */
    public static final class ContainerMigrationTask {
        public PosDto srcPos;
        public PosDto dstPos;
        public String blockId = "barrel";
        public boolean fromOldSite = false;
        public long createdAtMs = System.currentTimeMillis();

        public ContainerMigrationTask() {}

        public ContainerMigrationTask(BlockPos src, BlockPos dst, String blockId, boolean fromOldSite) {
            this.srcPos = new PosDto(src);
            this.dstPos = new PosDto(dst);
            this.blockId = (blockId != null && !blockId.isBlank()) ? blockId : "barrel";
            this.fromOldSite = fromOldSite;
            this.createdAtMs = System.currentTimeMillis();
        }
    }

    public static final class PersistentData {
        public SiteSnapshot activeSite = new SiteSnapshot();
        public Map<String, Integer> believedChestStock = new LinkedHashMap<>();
        public Map<String, HomesteadLayout.ContainerBelief> containerBeliefs = new LinkedHashMap<>();
        /** Separate per-furnace L3 beliefs (never distorts STORAGE occupancy %, keeps home smelting visible!). */
        public Map<String, HomesteadLayout.ContainerBelief> furnaceBeliefs = new LinkedHashMap<>();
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

        // Persisted atomic container migration task (shared by in-place storage moves & long-distance relocation)
        @Nullable public ContainerMigrationTask activeContainerMigration = null;
    }

    private static final Map<String, HomesteadManager> INSTANCES = new ConcurrentHashMap<>();

    private final String agentId;
    private PersistentData DATA = new PersistentData();
    private final HomesteadBuilder builder = new HomesteadBuilder();
    private final HomesteadRelocationController relocationController = new HomesteadRelocationController();
    private long lastIntegrityWarnMs = 0L;
    private long lastInsecurityAlertMs = 0L;
    private int actionCooldownTicks = 0;
    private boolean lastBuildStepMadeRealProgress = false;
    private volatile int cachedMissingEnclosure = 0;
    private volatile int cachedMissingFloor = 0;
    private volatile int cachedMissingWall = 0;
    private volatile int cachedMissingRoof = 0;
    private long cachedMissingEnclosureTick = Long.MIN_VALUE;
    private boolean storageOverflowDetected = false;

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

    synchronized int getActionCooldownTicks() {
        return actionCooldownTicks;
    }

    synchronized void setActionCooldownTicks(int ticks) {
        this.actionCooldownTicks = ticks;
    }

    synchronized void setBuildStepProgress(boolean progressed) {
        this.lastBuildStepMadeRealProgress = progressed;
    }

    synchronized void onPlacementSucceeded(int cooldownTicks) {
        this.actionCooldownTicks = cooldownTicks;
        this.lastBuildStepMadeRealProgress = true;
    }

    synchronized void registerFreshContainerBelief(BlockPos pos, HomesteadLayout.ContainerBelief belief) {
        DATA.containerBeliefs.put(HomesteadLayout.posKey(pos), belief);
        storageOverflowDetected = false;
    }

    synchronized void removeFurnaceBeliefKey(String posKey) {
        DATA.furnaceBeliefs.remove(posKey);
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
            DATA.activeSite.ensureDefaultsAndMigrate();
            if (DATA.oldSiteToMigrate != null) DATA.oldSiteToMigrate.ensureDefaultsAndMigrate();
            if (DATA.believedChestStock == null) DATA.believedChestStock = new LinkedHashMap<>();
            if (DATA.containerBeliefs == null) DATA.containerBeliefs = new LinkedHashMap<>();
            if (DATA.furnaceBeliefs == null) DATA.furnaceBeliefs = new LinkedHashMap<>();
            if (DATA.containerBeliefs.isEmpty() && DATA.activeSite.chestPos != null && !DATA.believedChestStock.isEmpty()) {
                DATA.containerBeliefs.put(
                    HomesteadLayout.posKey(DATA.activeSite.chestPos.toPos()),
                    new HomesteadLayout.ContainerBelief(DATA.believedChestStock, Math.min(27, DATA.believedChestStock.size()), 27, DATA.lastChestAuditMs)
                );
            }
            if (DATA.witnessedVisitorsSinceAudit == null) DATA.witnessedVisitorsSinceAudit = new LinkedHashMap<>();
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Failed loading {}: {}", f.getFileName(), e.toString());
            DATA = new PersistentData();
        }
    }

    public synchronized void saveAsync() {
        Path dir = AgentConfig.tryConfigDir();
        if (dir == null) return;
        final String serialized = GSON.toJson(DATA);
        final Path targetFile = storeFile();
        AtomicJsonStore.writeAsync(targetFile, serialized, targetFile.getFileName().toString());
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

    public synchronized List<BlockPos> getStationsByCapability(HomesteadLayout.StationCapability cap) {
        if (!hasHomestead()) return List.of();
        DATA.activeSite.ensureDefaultsAndMigrate();
        List<BlockPos> out = new ArrayList<>();
        for (HomesteadLayout.StationRecord sr : DATA.activeSite.stations) {
            if (sr != null && sr.pos != null && sr.capabilityEnum() == cap) {
                out.add(sr.pos.toPos());
            }
        }
        return out;
    }

    public synchronized boolean hasStation(HomesteadLayout.StationCapability cap) {
        return !getStationsByCapability(cap).isEmpty();
    }

    public synchronized List<BlockPos> getOwnedStoragePositions() {
        return getStationsByCapability(HomesteadLayout.StationCapability.STORAGE);
    }

    public synchronized double getBelievedStorageOccupancy() {
        List<BlockPos> storages = getOwnedStoragePositions();
        if (storages.isEmpty()) return 1.0;
        int used = 0;
        int total = 0;
        for (BlockPos p : storages) {
            HomesteadLayout.ContainerBelief b = DATA.containerBeliefs.get(HomesteadLayout.posKey(p));
            if (b != null) {
                used += b.usedSlots;
                total += b.totalSlots;
            } else {
                total += 27;
            }
        }
        return total > 0 ? (double) used / total : 1.0;
    }

    public synchronized boolean needsStorageExpansion() {
        if (!hasHomestead()) return false;
        if (getOwnedStoragePositions().isEmpty()) return true;
        return storageOverflowDetected || getBelievedStorageOccupancy() >= 0.80;
    }

    public synchronized void markStorageOverflowDetected() {
        this.storageOverflowDetected = true;
    }

    /** True if the bot is currently carrying a functional station (bed, extra container, workstation) that should be installed. */
    public synchronized boolean hasCarriedUnplacedStation(AgentPlayer bot) {
        if (!hasHomestead()) return false;
        Inventory inv = bot.getInventory();
        boolean needStorage = needsStorageExpansion();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
            HomesteadLayout.StationCapability cap = HomesteadLayout.classifyBlock(bi.getBlock());
            if (cap == null) continue;
            if (cap == HomesteadLayout.StationCapability.STORAGE && needStorage) return true;
            if (cap == HomesteadLayout.StationCapability.SLEEP && !hasStation(HomesteadLayout.StationCapability.SLEEP)) return true;
            if (cap == HomesteadLayout.StationCapability.CRAFTING && !hasStation(HomesteadLayout.StationCapability.CRAFTING)) return true;
            if (cap == HomesteadLayout.StationCapability.SMELTING && !hasStation(HomesteadLayout.StationCapability.SMELTING)) return true;
            if (cap == HomesteadLayout.StationCapability.CAMPFIRE && !hasStation(HomesteadLayout.StationCapability.CAMPFIRE)) return true;
            if (cap == HomesteadLayout.StationCapability.UTILITY) {
                String blockId = BuiltInRegistries.BLOCK.getKey(bi.getBlock()).getPath();
                boolean alreadyHaveKind = false;
                for (HomesteadLayout.StationRecord sr : DATA.activeSite.stations) {
                    if (sr != null && blockId.equals(sr.blockId)) { alreadyHaveKind = true; break; }
                }
                if (!alreadyHaveKind) return true;
            }
        }
        return false;
    }

    @Nullable
    public synchronized BlockPos selectBestDepositStoragePos(Set<BlockPos> excludePositions) {
        List<BlockPos> storages = getOwnedStoragePositions();
        BlockPos best = null;
        int bestFree = -1;
        for (BlockPos p : storages) {
            if (excludePositions != null && excludePositions.contains(p)) continue;
            HomesteadLayout.ContainerBelief b = DATA.containerBeliefs.get(HomesteadLayout.posKey(p));
            int free = b != null ? b.freeSlots() : 27;
            if (free > bestFree) {
                bestFree = free;
                best = p;
            }
        }
        return best;
    }

    @Nullable
    public synchronized BlockPos selectOwnedStorageContaining(Item target) {
        String key = BuiltInRegistries.ITEM.getKey(target).getPath();
        List<BlockPos> storages = getOwnedStoragePositions();
        for (BlockPos p : storages) {
            HomesteadLayout.ContainerBelief b = DATA.containerBeliefs.get(HomesteadLayout.posKey(p));
            if (b != null && b.items.getOrDefault(key, 0) > 0) {
                return p;
            }
        }
        return storages.isEmpty() ? null : storages.get(0);
    }

    /** Counts missing floor, outer wall, and roof blocks across ALL rooms in the site's volumetric union (40-tick cached). */
    public synchronized int countMissingEnclosureBlocks(ServerLevel level) {
        if (!hasHomestead()) return 0;
        SiteSnapshot site = DATA.activeSite;
        if (!site.dimension.equals(level.dimension().location().toString())) return 0;
        long nowTick = level.getGameTime();
        if (cachedMissingEnclosureTick != Long.MIN_VALUE && Math.abs(nowTick - cachedMissingEnclosureTick) < 40L) {
            return cachedMissingEnclosure;
        }
        site.ensureDefaultsAndMigrate();
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        HomesteadLayout.LocalBounds bounds = HomesteadLayout.computeUnionBounds(site.rooms);
        int missingFloor = 0;
        int missingWall = 0;
        int missingRoof = 0;

        for (int dy = bounds.dyMin(); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v);
                    if (role != HomesteadLayout.CellRole.FLOOR
                        && role != HomesteadLayout.CellRole.WALL
                        && role != HomesteadLayout.CellRole.ROOF) {
                        continue;
                    }
                    if (role == HomesteadLayout.CellRole.WALL && isDecorativeWindowCell(site, u, dy, v)) {
                        continue;
                    }
                    BlockPos wp = localToWorld(center, out, u, dy, v);
                    if (!level.hasChunkAt(wp)) continue;
                    BlockState cur = level.getBlockState(wp);
                    if (role == HomesteadLayout.CellRole.FLOOR) {
                        if (cur.isAir() || cur.canBeReplaced() || !cur.isFaceSturdy(level, wp, Direction.UP)) missingFloor++;
                    } else if (role == HomesteadLayout.CellRole.WALL) {
                        if (cur.isAir() || cur.canBeReplaced()
                            || (!isOwnedBlockPos(wp) && isSoftNaturalSoilBlock(cur))) {
                            missingWall++;
                        }
                    } else {
                        if (cur.isAir() || cur.canBeReplaced()) missingRoof++;
                    }
                }
            }
        }
        cachedMissingFloor = missingFloor;
        cachedMissingWall = missingWall;
        cachedMissingRoof = missingRoof;
        cachedMissingEnclosure = missingFloor + missingWall + missingRoof;
        cachedMissingEnclosureTick = nowTick;
        return cachedMissingEnclosure;
    }

    static boolean isDecorativeWindowCell(SiteSnapshot site, int u, int dy, int v) {
        if (site.rooms.isEmpty()) return false;
        HomesteadLayout.RoomVolume core = site.rooms.get(0);
        return dy == core.dyMin + 1
            && (((u == core.uMin || u == core.uMax) && v == (core.vMin + core.vMax) / 2)
                || (u == (core.uMin + core.uMax) / 2 && v == core.vMax));
    }

    public synchronized boolean isOwnedContainerPos(BlockPos pos) {
        if (pos == null) return false;
        if (DATA.activeSite != null) {
            DATA.activeSite.ensureDefaultsAndMigrate();
            for (HomesteadLayout.StationRecord sr : DATA.activeSite.stations) {
                if (sr != null && sr.capabilityEnum() == HomesteadLayout.StationCapability.STORAGE && sr.occupies(pos)) {
                    return true;
                }
            }
        }
        if (DATA.oldSiteToMigrate != null) {
            DATA.oldSiteToMigrate.ensureDefaultsAndMigrate();
            for (HomesteadLayout.StationRecord sr : DATA.oldSiteToMigrate.stations) {
                if (sr != null && sr.capabilityEnum() == HomesteadLayout.StationCapability.STORAGE && sr.occupies(pos)) {
                    return true;
                }
            }
        }
        return false;
    }

    public synchronized boolean isOwnedBlockPos(BlockPos pos) {
        if (pos == null) return false;
        if (hasHomestead() && isSiteOwnedBlock(DATA.activeSite, pos)) return true;
        return DATA.oldSiteToMigrate != null && isSiteOwnedBlock(DATA.oldSiteToMigrate, pos);
    }

    private static boolean isSiteOwnedBlock(@Nullable SiteSnapshot site, BlockPos pos) {
        if (site == null) return false;
        if (site.hasPlacedAt(pos)) return true;
        if (site.hasStationAt(pos)) return true;
        if (site.doorPos != null) {
            BlockPos dp = site.doorPos.toPos();
            if (dp.equals(pos) || dp.above().equals(pos)) return true;
        }
        return false;
    }

    /**
     * True if {@code pos} lies anywhere inside Deepseek's own homestead envelope (floor..roof, uMin..uMax, vMin..vMax),
     * enabling complete self-stripping when computing the external Anthropic Potential Field {@code Phi_anthro}!
     */
    public synchronized boolean isInsideOwnedEnvelope(BlockPos pos) {
        if (pos == null || !hasHomestead()) return false;
        SiteSnapshot site = DATA.activeSite;
        HomesteadLayout.RoomVolume env = site.envelope();
        BlockPos anchor = site.anchorPos();
        Direction out = site.outwardDir();
        Direction right = out.getClockWise();
        Direction back = out.getOpposite();
        int dx = pos.getX() - anchor.getX();
        int dy = pos.getY() - anchor.getY();
        int dz = pos.getZ() - anchor.getZ();
        int u = dx * right.getStepX() + dz * right.getStepZ();
        int v = dx * back.getStepX() + dz * back.getStepZ();
        return env.isWithinEnvelope(u, dy, v);
    }

    public synchronized boolean hasPendingContainerMigration() {
        return DATA.activeContainerMigration != null
            && DATA.activeContainerMigration.srcPos != null
            && DATA.activeContainerMigration.dstPos != null;
    }

    public synchronized void startContainerMigration(BlockPos srcPos, BlockPos dstPos, String blockId, boolean fromOldSite) {
        DATA.activeContainerMigration = new ContainerMigrationTask(srcPos, dstPos, blockId, fromOldSite);
        saveAsync();
        AgentTelemetryProbe.record("HOMESTEAD", "CONTAINER_MIGRATION_START", 0L,
            "src=" + srcPos.toShortString() + " dst=" + dstPos.toShortString() + " type=" + blockId);
    }

    public synchronized boolean isOwnedStationPos(BlockPos pos) {
        if (pos == null) return false;
        if (DATA.activeSite != null && DATA.activeSite.hasStationAt(pos)) return true;
        return DATA.oldSiteToMigrate != null && DATA.oldSiteToMigrate.hasStationAt(pos);
    }

    private record CachedStandPos(
        @Nullable BlockPos standPos,
        long cachedTick,
        boolean preferInside,
        BlockState targetState,
        @Nullable BlockState standState,
        BlockPos botBucket
    ) {}

    private final WorldBeliefStore beliefStore = new WorldBeliefStore(this);
    private final Map<BlockPos, CachedStandPos> standPosCache = new HashMap<>(32);

    public WorldBeliefStore getBeliefStore() {
        return beliefStore;
    }
    private static final double STAND_SOLVE_MAX_DIST_SQ = 100.0; // >10m away: route toward target/anchor first!
    private static final long STAND_CACHE_TTL_TICKS = 40L;

    /**
     * Finds the nearest unobstructed standable tile for interacting with {@code targetPos} using the unified
     * {@link WorkstationSession#raycastBlockHitFromStand} eye-height + {@code OUTLINE} sightline model.
     * Guarded by a 10m distance gate and a world-state-validated O(1) cache to eliminate 20Hz raycast storms.
     */
    @Nullable
    public synchronized BlockPos findAccessibleStandPosFor(ServerLevel level, BlockPos targetPos, BlockPos botPos) {
        if (targetPos == null || botPos == null || !level.hasChunkAt(targetPos)) return null;
        if (botPos.distSqr(targetPos) > STAND_SOLVE_MAX_DIST_SQ) {
            return null;
        }
        boolean preferInside = hasHomestead() && isInsideOwnedEnvelope(targetPos);
        long nowTick = level.getGameTime();
        BlockPos key = targetPos.immutable();
        BlockState curTargetState = level.getBlockState(key);
        BlockPos botBucket = new BlockPos(botPos.getX() >> 1, botPos.getY() >> 1, botPos.getZ() >> 1);

        CachedStandPos cached = standPosCache.get(key);
        if (cached != null
            && (nowTick - cached.cachedTick) <= STAND_CACHE_TTL_TICKS
            && cached.preferInside == preferInside
            && cached.targetState.equals(curTargetState)
            && cached.botBucket.equals(botBucket)) {
            if (cached.standPos == null) {
                return null;
            }
            if (level.hasChunkAt(cached.standPos)
                && level.getBlockState(cached.standPos).equals(cached.standState)
                && HomesteadTopology.isVirtuallyStandable(level, cached.standPos, null)
                && WorkstationSession.raycastBlockHitFromStand(
                    level, cached.standPos, key, MovementPhysics.INTERACT_REACH, null) != null) {
                return cached.standPos;
            }
        }

        BlockPos solved = HomesteadTopology.findUnobstructedStandPos(
            level, key, botPos, preferInside ? this::isInsideOwnedEnvelope : null
        );
        if (standPosCache.size() > 64) {
            standPosCache.clear();
        }
        BlockState solvedState = (solved != null && level.hasChunkAt(solved)) ? level.getBlockState(solved) : null;
        standPosCache.put(key, new CachedStandPos(solved, nowTick, preferInside, curTargetState, solvedState, botBucket));
        return solved;
    }

    public synchronized Map<String, Integer> getBelievedStockSnapshot() {
        return new LinkedHashMap<>(DATA.believedChestStock);
    }

    /**
     * Returns distributed L3 storage stock prioritized by item rarity/utility descending (up to {@code maxEntries}),
     * preventing high-value ores/ingots/tools in secondary barrels/chests from being truncated behind early clutter!
     */
    public synchronized Map<String, Integer> getPrioritizedBelievedStock(int maxEntries) {
        return prioritizeStockMap(DATA.believedChestStock, maxEntries);
    }

    static Map<String, Integer> prioritizeStockMap(Map<String, Integer> stock, int maxEntries) {
        if (stock == null || stock.isEmpty()) return Map.of();
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(stock.entrySet());
        entries.sort((a, b) -> {
            double ra = rarityForItemKey(a.getKey());
            double rb = rarityForItemKey(b.getKey());
            int cmp = Double.compare(rb, ra);
            return cmp != 0 ? cmp : Integer.compare(b.getValue(), a.getValue());
        });
        Map<String, Integer> out = new LinkedHashMap<>();
        int lim = Math.min(maxEntries, entries.size());
        for (int i = 0; i < lim; i++) {
            out.put(entries.get(i).getKey(), entries.get(i).getValue());
        }
        return out;
    }

    private static double rarityForItemKey(String key) {
        if (key == null || key.isBlank()) return 0.1;
        Item it = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.ResourceLocation.withDefaultNamespace(key));
        if (it == Items.AIR) return 0.1;
        return itemRarityValue(new ItemStack(it));
    }

    /** Look-and-Sync for owned SMELTING stations: updates per-furnace L3 belief whenever physically opened. */
    public synchronized void syncOpenedFurnaceBelief(BlockPos pos, AbstractFurnaceBlockEntity fbe) {
        if (pos == null || fbe == null || !hasHomestead()) return;
        if (!isOwnedSmeltingPos(pos)) return;
        if (DATA.furnaceBeliefs == null) DATA.furnaceBeliefs = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        int used = 0;
        for (int s = 0; s < 3; s++) {
            ItemStack st = fbe.getItem(s);
            if (!st.isEmpty()) {
                used++;
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                counts.merge(id, st.getCount(), Integer::sum);
            }
        }
        DATA.furnaceBeliefs.put(HomesteadLayout.posKey(pos),
            new HomesteadLayout.ContainerBelief(counts, used, 3, System.currentTimeMillis()));
        saveAsync();
    }

    public synchronized boolean isOwnedSmeltingPos(BlockPos pos) {
        if (pos == null || !hasHomestead()) return false;
        DATA.activeSite.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : DATA.activeSite.stations) {
            if (sr != null && sr.capabilityEnum() == HomesteadLayout.StationCapability.SMELTING && sr.occupies(pos)) {
                return true;
            }
        }
        return false;
    }

    public synchronized Map<String, Integer> getBelievedFurnaceStockSnapshot() {
        if (DATA.furnaceBeliefs == null || DATA.furnaceBeliefs.isEmpty()) return Map.of();
        Map<String, Integer> agg = new LinkedHashMap<>();
        for (BlockPos p : getStationsByCapability(HomesteadLayout.StationCapability.SMELTING)) {
            HomesteadLayout.ContainerBelief b = DATA.furnaceBeliefs.get(HomesteadLayout.posKey(p));
            if (b == null) continue;
            for (var e : b.items.entrySet()) {
                agg.merge(e.getKey(), e.getValue(), Integer::sum);
            }
        }
        return agg;
    }

    /** Formats a live opened Container's contents sorted by rarity descending for Brain visual observation feedback. */
    public static String formatContainerSummary(Container container, int maxEntries) {
        Map<String, Integer> counts = snapshotContainerCounts(container);
        if (counts.isEmpty()) return "空";
        Map<String, Integer> top = prioritizeStockMap(counts, maxEntries);
        List<String> parts = new ArrayList<>(top.size());
        for (var e : top.entrySet()) {
            parts.add(e.getKey() + "x" + e.getValue());
        }
        return String.join(", ", parts);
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
        s.ensureDefaultsAndMigrate();
        String enclosureDesc = formatEnclosureStatus(cachedMissingFloor, cachedMissingWall, cachedMissingRoof);
        int storageCount = getOwnedStoragePositions().size();
        int occPct = (int) Math.round(getBelievedStorageOccupancy() * 100.0);
        return String.format("基地(%d,%d,%d) 房间=%d 围护=%s 门=%s 仓库=%d个(%d%%满) 熔炉=%s 床=%s 设施总数=%d 账本物品种数=%d 信任赤字=%.2f 不安全度=%.2f",
            s.anchorX, s.anchorY, s.anchorZ,
            s.rooms.size(),
            enclosureDesc,
            s.doorPos != null ? "有" : "无",
            storageCount,
            occPct,
            hasStation(HomesteadLayout.StationCapability.SMELTING) ? "有" : "无",
            hasStation(HomesteadLayout.StationCapability.SLEEP) ? "有" : "无",
            s.stations.size(),
            DATA.believedChestStock.size(),
            DATA.storageTrustDeficit,
            DATA.siteInsecurity);
    }

    /** Honest per-component enclosure status so missing wall/floor blocks are NEVER misreported as missing roof! */
    static String formatEnclosureStatus(int missingFloor, int missingWall, int missingRoof) {
        if (missingFloor <= 0 && missingWall <= 0 && missingRoof <= 0) {
            return "完整(已封顶)";
        }
        List<String> parts = new ArrayList<>(3);
        if (missingRoof > 0) parts.add("屋顶缺" + missingRoof + "块");
        if (missingWall > 0) parts.add("墙体待补/换" + missingWall + "块");
        if (missingFloor > 0) parts.add("地板缺" + missingFloor + "块");
        String prefix = missingRoof > 0 ? "未封顶" : "已封顶";
        return prefix + "(" + String.join("、", parts) + ")";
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

    /** Delegates to single source of truth {@link ItemValuationService#itemRarityValue(ItemStack)}. */
    public static double itemRarityValue(ItemStack stack) {
        return ItemValuationService.itemRarityValue(stack);
    }

    /** Delegates to single source of truth {@link ItemValuationService#evaluateDepositUtility}. */
    public static double evaluateDepositUtility(ItemStack stack, double invFullness, double trustDeficit) {
        return ItemValuationService.evaluateDepositUtility(stack, invFullness, trustDeficit);
    }

    /**
     * Commute-cost-coupled inventory fullness threshold for returning home to store surplus:
     * ~0.44 right outside home (5m) -> ~0.56 mid-range (35m) -> ~0.81 on 200m expeditions.
     */
    public static double computeDistanceCoupledStoreThreshold(double distToHome) {
        double d = Math.max(0.0, distToHome);
        return 0.42 + 0.44 * (1.0 - Math.exp(-d / 95.0));
    }

    /** Combined homestead insecurity risk blending site physical damage/theft with storage trust deficit. */
    public static double computeCombinedHomesteadRisk(double siteInsecurity, double storageTrustDeficit) {
        return 0.70 * Math.max(0.0, siteInsecurity) + 0.30 * Math.max(0.0, storageTrustDeficit);
    }

    public synchronized boolean hasValuableSurplusWorthStoring(AgentPlayer bot) {
        BlockPos chestPos = getOwnedChestPos();
        if (!hasHomestead() || chestPos == null) return false;
        double fullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        boolean sameDim = DATA.activeSite != null
            && bot.serverLevel().dimension().location().toString().equals(DATA.activeSite.dimension);
        double distToHome = sameDim ? Math.sqrt(bot.blockPosition().distSqr(chestPos)) : 500.0;
        // Couple storage threshold to real subterranean commute friction (not flat Euclidean distance!)
        double commuteFriction = sameDim ? TechTreePlanner.estimateL3CommuteCost(bot, this) : 18.0;
        double effectiveCommuteDist = Math.max(distToHome, commuteFriction * 35.0);
        double storeThreshold = computeDistanceCoupledStoreThreshold(effectiveCommuteDist);
        if (fullness < storeThreshold) return false;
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

    /** Delegates to single source of truth {@link ItemValuationService#computeEssentialCarrySlots}. */
    public static Set<Integer> computeEssentialCarrySlots(AgentPlayer bot) {
        return ItemValuationService.computeEssentialCarrySlots(bot);
    }

    /** Delegates to single source of truth {@link ItemValuationService#ensureL2CapacityFor}. */
    public static boolean ensureL2CapacityFor(AgentPlayer bot, @Nullable ItemStack neededOrIncoming) {
        return ItemValuationService.ensureL2CapacityFor(bot, neededOrIncoming);
    }

    /** Delegates to single source of truth {@link ItemValuationService#isSafeQualityFood}. */
    public static boolean isSafeQualityFood(ServerLevel level, ItemStack st) {
        return ItemValuationService.isSafeQualityFood(level, st);
    }

    /** Delegates to single source of truth {@link ItemValuationService#isCookableRawFood}. */
    public static boolean isCookableRawFood(ServerLevel level, ItemStack st) {
        return ItemValuationService.isCookableRawFood(level, st);
    }

    /** Delegates to single source of truth {@link ItemValuationService#isLowValueClutter}. */
    public static boolean isLowValueClutter(ItemStack st) {
        return ItemValuationService.isLowValueClutter(st);
    }

    /** Delegates to single source of truth {@link ItemValuationService#toolTierScore}. */
    public static double toolTierScore(ItemStack st) {
        return ItemValuationService.toolTierScore(st);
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
     * Unified declarative Homestead Capability Restore urgency in [0, 0.68]:
     * Replaces scattered ad-hoc boolean checks with a single continuous deficit urgency across
     * STORAGE, CRAFTING, SMELTING, DOOR, enclosure, expansion, and topology obstructions.
     */
    public static double computeHomesteadRestoreUrgency(
        boolean missingStorage,
        boolean missingCrafting,
        boolean missingSmelting,
        boolean missingDoor,
        boolean needStorageExp,
        boolean hasUnplacedStation,
        int missingEnclosure,
        boolean hasTopologyObstruction
    ) {
        double base = 0.0;
        if (hasTopologyObstruction) base = Math.max(base, 0.64);
        if (missingStorage) base = Math.max(base, 0.64);
        if (missingEnclosure > 0) base = Math.max(base, 0.62);
        if (needStorageExp) base = Math.max(base, 0.60);
        if (missingCrafting) base = Math.max(base, 0.58);
        if (missingDoor || hasUnplacedStation) base = Math.max(base, 0.56);
        if (missingSmelting) base = Math.max(base, 0.54);
        if (base <= 0.0) return 0.0;
        int deficitCount = (missingStorage ? 1 : 0)
            + (missingCrafting ? 1 : 0)
            + (missingSmelting ? 1 : 0)
            + (missingDoor ? 1 : 0);
        double multiBonus = deficitCount > 1 ? Math.min(0.08, 0.025 * (deficitCount - 1)) : 0.0;
        return Math.min(0.68, base + multiBonus);
    }

    /**
     * Reconciles the station/door ledger when the bot herself intentionally broke a block (e.g. via break_block),
     * removing any stale StationRecord WITHOUT triggering external-vandalism siteInsecurity spikes!
     */
    public synchronized void onSelfBrokeBlock(BlockPos pos) {
        if (pos == null || !hasHomestead()) return;
        SiteSnapshot site = DATA.activeSite;
        site.ensureDefaultsAndMigrate();
        boolean changed = false;
        boolean wasStation = false;
        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr != null && sr.occupies(pos)) {
                wasStation = true;
                break;
            }
        }
        if (wasStation) {
            site.removeStationAt(pos);
            String pk = HomesteadLayout.posKey(pos);
            DATA.containerBeliefs.remove(pk);
            DATA.furnaceBeliefs.remove(pk);
            rebuildAggregateBelievedStock();
            changed = true;
        }
        if (site.doorPos != null) {
            BlockPos dp = site.doorPos.toPos();
            if (dp.equals(pos) || dp.above().equals(pos)) {
                site.doorPos = null;
                changed = true;
            }
        }
        if (changed) {
            AgentTelemetryProbe.record("HOMESTEAD", "SELF_BROKE_STATION", 0L, "pos=" + pos.toShortString());
            saveAsync();
        }
    }

    /**
     * Zero-X-Ray visual integrity reconciliation across ALL registered Homestead stations (STORAGE, CRAFTING,
     * SMELTING, SLEEP, CAMPFIRE, UTILITY) and door: removes any ghost StationRecord as soon as its missing
     * block enters the bot's vision cone with clear LOS, enabling full autonomous self-healing!
     */
    public synchronized void checkVisualBaseIntegrity(AgentPlayer bot) {
        if (!hasHomestead() || isRelocating()) return;
        // Throttle visual integrity sweep to 2Hz (zero gameplay difference; saves 90% of station raycasts!)
        if ((bot.tickCount % 10) != 0) return;
        ServerLevel level = bot.serverLevel();
        SiteSnapshot site = DATA.activeSite;
        if (!site.dimension.equals(level.dimension().location().toString())) return;
        site.ensureDefaultsAndMigrate();

        boolean changed = false;
        boolean insecurityRaised = false;
        List<HomesteadLayout.StationRecord> snapshot = new ArrayList<>(site.stations);

        for (HomesteadLayout.StationRecord sr : snapshot) {
            if (sr == null || sr.pos == null) continue;
            BlockPos sp = sr.pos.toPos();
            if (bot.blockPosition().distSqr(sp) > 10.0 * 10.0) continue;
            if (SubjectiveWorldView.classifyVisionCone(bot, Vec3.atCenterOf(sp)) <= 0) continue;
            if (!SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(sp))) continue;

            HomesteadLayout.StationCapability cap = sr.capabilityEnum();
            Block curBlock = level.getBlockState(sp).getBlock();
            if (HomesteadLayout.classifyBlock(curBlock) == cap) continue;

            // Missing or replaced station visually confirmed -> evict ghost record from ledger!
            site.removeStationAt(sp);
            String pk = HomesteadLayout.posKey(sp);
            DATA.containerBeliefs.remove(pk);
            DATA.furnaceBeliefs.remove(pk);
            changed = true;

            if (cap == HomesteadLayout.StationCapability.STORAGE) {
                boolean hadLoot = !DATA.believedChestStock.isEmpty();
                String stolenSummary = summarizeStockTopItems(DATA.believedChestStock);
                rebuildAggregateBelievedStock();
                DATA.storageTrustDeficit = Math.min(1.0, DATA.storageTrustDeficit + 0.78);
                DATA.siteInsecurity = Math.min(1.0, DATA.siteInsecurity + 0.52);
                insecurityRaised = true;
                String suspectNote = buildWitnessedSuspectClause();
                DATA.witnessedVisitorsSinceAudit.clear();

                long now = System.currentTimeMillis();
                if (now - lastIntegrityWarnMs > 25_000L) {
                    lastIntegrityWarnMs = now;
                    AgentTelemetryProbe.record("HOMESTEAD", "CHEST_DESTROYED", 0L,
                        "pos=" + sp.toShortString() + " hadLoot=" + hadLoot + " distrust=" + String.format("%.2f", DATA.storageTrustDeficit));
                    BridgeServer.emitActionEvent(bot, "chest_theft_discovered",
                        String.format("基地储物箱 (%d,%d,%d) 已被破坏消失，%s（账本记录：%s）；%s",
                            sp.getX(), sp.getY(), sp.getZ(),
                            hadLoot ? "原记录物资已不在" : "箱体缺失",
                            stolenSummary.isBlank() ? "空/杂物" : stolenSummary,
                            suspectNote));
                }
            } else {
                double inc = switch (cap) {
                    case SLEEP -> 0.25;
                    case CRAFTING, SMELTING -> 0.20;
                    default -> 0.12;
                };
                DATA.siteInsecurity = Math.min(1.0, DATA.siteInsecurity + inc);
                insecurityRaised = true;
                AgentTelemetryProbe.record("HOMESTEAD", "STATION_MISSING_OBSERVED", 0L,
                    "cap=" + cap.name() + " pos=" + sp.toShortString() + " blockId=" + sr.blockId);
            }
        }

        // Also reconcile door ledger visually
        if (site.doorPos != null) {
            BlockPos dp = site.doorPos.toPos();
            if (bot.blockPosition().distSqr(dp) <= 10.0 * 10.0
                && SubjectiveWorldView.classifyVisionCone(bot, Vec3.atCenterOf(dp)) > 0
                && SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(dp))
                && !(level.getBlockState(dp).getBlock() instanceof DoorBlock)) {
                site.doorPos = null;
                DATA.siteInsecurity = Math.min(1.0, DATA.siteInsecurity + 0.15);
                insecurityRaised = true;
                changed = true;
                AgentTelemetryProbe.record("HOMESTEAD", "DOOR_MISSING_OBSERVED", 0L, "pos=" + dp.toShortString());
            }
        }

        if (changed) {
            saveAsync();
        }
        if (insecurityRaised) {
            maybeEmitInsecurityAlert(bot);
        }
    }

    /**
     * Opens & reconciles the primary owned L3 container (legacy compatibility wrapper).
     */
    @Nullable
    public synchronized Container openAndAuditOwnedChest(AgentPlayer bot) {
        BlockPos cp = getOwnedChestPos();
        return cp != null ? openAndAuditOwnedStorage(bot, cp) : null;
    }

    /**
     * Reconciles an already-opened owned L3 STORAGE container against its private {@link HomesteadLayout.ContainerBelief}.
     * Enforces zero-X-Ray & zero-through-wall invariant: requires either a live open vanilla container menu
     * ({@code bot.containerMenu != bot.inventoryMenu}) or an unobstructed {@link WorkstationSession#raycastBlockHit}.
     */
    @Nullable
    public synchronized Container openAndAuditOwnedStorage(AgentPlayer bot, BlockPos cp) {
        if (cp == null || !isOwnedContainerPos(cp)) return null;
        ServerLevel level = bot.serverLevel();
        boolean menuOpen = bot.containerMenu != bot.inventoryMenu;
        if (!menuOpen && WorkstationSession.raycastBlockHit(level, bot, cp, 4.0) == null) return null;
        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(cp)) > 4.2) return null;

        if (level.getBlockState(cp).getBlock() instanceof ChestBlock && ChestBlock.isChestBlockedAt(level, cp)) {
            AgentTelemetryProbe.record("HOMESTEAD", "CHEST_BLOCKED_ABOVE", 5_000L, "pos=" + cp.toShortString());
            return null;
        }
        Container container = resolveAccessibleOwnedContainer(level, cp);
        if (container == null) return null;

        String key = HomesteadLayout.posKey(cp);
        HomesteadLayout.ContainerBelief prevBelief = DATA.containerBeliefs.get(key);
        Map<String, Integer> actual = snapshotContainerCounts(container);

        if (prevBelief != null && prevBelief.lastAuditedMs > 0L) {
            double lossScore = 0.0;
            double gainScore = 0.0;
            List<String> missingList = new ArrayList<>();
            List<String> giftedList = new ArrayList<>();

            Set<String> allKeys = new HashSet<>(prevBelief.items.keySet());
            allKeys.addAll(actual.keySet());

            for (String itemKey : allKeys) {
                int exp = prevBelief.items.getOrDefault(itemKey, 0);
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
                    String.format("基地储物容器 (%d,%d,%d) 对账发现物资减少：%s；%s；信任赤字=%.2f，基地不安全度=%.2f",
                        cp.getX(), cp.getY(), cp.getZ(),
                        String.join(", ", missingList), suspectClause, DATA.storageTrustDeficit, DATA.siteInsecurity));

                rescueValuablesFromCompromisedChest(bot, container);
                actual = snapshotContainerCounts(container);
                maybeEmitInsecurityAlert(bot);
            } else if (gainScore >= 5.0) {
                DATA.storageTrustDeficit = Math.max(0.0, DATA.storageTrustDeficit - 0.15);
                String visitorClause = buildWitnessedVisitorFriendlyClause();
                AgentTelemetryProbe.record("HOMESTEAD", "CHEST_GIFT_SURPRISE", 0L,
                    "gainScore=" + String.format("%.1f", gainScore) + " gifted=" + giftedList);
                BridgeServer.emitActionEvent(bot, "chest_gift_discovered",
                    String.format("基地储物容器 (%d,%d,%d) 对账发现新增物品：%s；%s",
                        cp.getX(), cp.getY(), cp.getZ(),
                        String.join(", ", giftedList), visitorClause));
            }
        }

        updateContainerBeliefAndAggregate(cp, container, actual);
        DATA.witnessedVisitorsSinceAudit.clear();
        saveAsync();
        return container;
    }

    public synchronized void syncOpenedChestLedger(Container container) {
        BlockPos cp = getOwnedChestPos();
        if (cp != null) {
            syncOpenedStorageLedger(cp, container);
        } else {
            DATA.believedChestStock = snapshotContainerCounts(container);
            DATA.lastChestAuditMs = System.currentTimeMillis();
            saveAsync();
        }
    }

    public synchronized void syncOpenedStorageLedger(BlockPos cp, Container container) {
        updateContainerBeliefAndAggregate(cp, container, snapshotContainerCounts(container));
        saveAsync();
    }

    synchronized void updateContainerBeliefAndAggregate(BlockPos cp, Container container) {
        updateContainerBeliefAndAggregate(cp, container, snapshotContainerCounts(container));
    }

    synchronized void updateContainerBeliefAndAggregate(BlockPos cp, Container container, Map<String, Integer> counts) {
        long now = System.currentTimeMillis();
        int total = Math.max(1, container.getContainerSize());
        int used = 0;
        for (int i = 0; i < total; i++) {
            if (!container.getItem(i).isEmpty()) used++;
        }
        DATA.containerBeliefs.put(HomesteadLayout.posKey(cp), new HomesteadLayout.ContainerBelief(counts, used, total, now));
        DATA.lastChestAuditMs = now;
        rebuildAggregateBelievedStock();
    }

    synchronized void rebuildAggregateBelievedStock() {
        Map<String, Integer> agg = new LinkedHashMap<>();
        for (BlockPos p : getOwnedStoragePositions()) {
            HomesteadLayout.ContainerBelief b = DATA.containerBeliefs.get(HomesteadLayout.posKey(p));
            if (b == null) continue;
            for (var e : b.items.entrySet()) {
                agg.merge(e.getKey(), e.getValue(), Integer::sum);
            }
        }
        DATA.believedChestStock = agg;
    }

    private static void rescueValuablesFromCompromisedChest(AgentPlayer bot, Container container) {
        Inventory inv = bot.getInventory();
        for (int s = 0; s < container.getContainerSize(); s++) {
            ItemStack st = container.getItem(s);
            if (st.isEmpty()) continue;
            if (itemRarityValue(st) >= 2.5) {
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

    /**
     * KLM-GOMS Single-Stack Paced Storage Deposit/Rescue Step (1 stack per 3-tick human Shift-click beat):
     * Returns {@code true} if a stack was shifted and more surplus/valuables may remain; {@code false} when done.
     */
    public synchronized boolean depositOneSurplusStackIntoOpenedStorage(
        AgentPlayer bot, @Nullable BlockPos cp, Container container
    ) {
        Inventory inv = bot.getInventory();
        Set<Integer> keepSlots = computeEssentialCarrySlots(bot);
        double fullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        double distrust = DATA.storageTrustDeficit;

        for (int i = 0; i < 36; i++) {
            if (keepSlots.contains(i)) continue;
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (evaluateDepositUtility(st, Math.max(0.55, fullness), distrust) <= 0.15) continue;
            if (insertIntoContainer(container, st)) {
                container.setChanged();
                return true;
            }
        }
        if (distrust >= 0.45) {
            for (int s = 0; s < container.getContainerSize(); s++) {
                ItemStack st = container.getItem(s);
                if (st.isEmpty()) continue;
                if (itemRarityValue(st) >= 2.5) {
                    ItemStack copy = st.copy();
                    int before = copy.getCount();
                    if (inv.add(copy)) {
                        container.setItem(s, ItemStack.EMPTY);
                        container.setChanged();
                        return true;
                    } else if (copy.getCount() < before) {
                        container.setItem(s, copy);
                        container.setChanged();
                        return false;
                    }
                    break;
                }
            }
        }
        return false;
    }

    /** Finalizes a paced storage deposit session: syncs L3 belief ledger and overflow telemetry before closing menu. */
    public synchronized void finishPacedStorageDepositSession(
        AgentPlayer bot, @Nullable BlockPos cp, Container container
    ) {
        container.setChanged();
        if (cp != null) {
            syncOpenedStorageLedger(cp, container);
        } else {
            syncOpenedChestLedger(container);
        }
        boolean hitFullOnSurplus = hasValuableSurplusWorthStoring(bot)
            && container.getContainerSize() > 0
            && isContainerFull(container);
        if (hitFullOnSurplus && selectBestDepositStoragePos(cp != null ? Set.of(cp) : Set.of()) == null) {
            storageOverflowDetected = true;
        } else if (!hitFullOnSurplus && getBelievedStorageOccupancy() < 0.78) {
            storageOverflowDetected = false;
        }
        AgentTelemetryProbe.record("HOMESTEAD", "L3_DEPOSIT", 500L,
            "occ=" + String.format("%.2f", getBelievedStorageOccupancy()) + " distrust=" + String.format("%.2f", DATA.storageTrustDeficit));
    }

    private static boolean isContainerFull(Container container) {
        for (int s = 0; s < container.getContainerSize(); s++) {
            if (container.getItem(s).isEmpty()) return false;
        }
        return true;
    }

    public synchronized int withdrawItemFromOpenedChest(AgentPlayer bot, Container container, Item target, int countNeeded) {
        return withdrawItemFromOpenedStorage(bot, getOwnedChestPos(), container, target, countNeeded);
    }

    public synchronized int withdrawItemFromOpenedStorage(
        AgentPlayer bot, @Nullable BlockPos cp, Container container, Item target, int countNeeded
    ) {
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
        if (cp != null) {
            syncOpenedStorageLedger(cp, container);
        } else {
            syncOpenedChestLedger(container);
        }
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
        double combinedRisk = computeCombinedHomesteadRisk(DATA.siteInsecurity, DATA.storageTrustDeficit);
        if (combinedRisk < 0.68 || isRelocating() || !hasHomestead()) return;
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
    // Delegated Facade: Scout/Expansion, Construction, Relocation & Placement
    // =========================================================================

    public static BlockPos localToWorld(BlockPos centerFloorAir, Direction outward, int u, int dy, int v) {
        return HomesteadScoutAndExpander.localToWorld(centerFloorAir, outward, u, dy, v);
    }

    public static Set<BlockPos> computeReservedWalkways(SiteSnapshot site) {
        return HomesteadScoutAndExpander.computeReservedWalkways(site);
    }

    private static boolean isSoftNaturalSoilBlock(BlockState st) {
        return HomesteadScoutAndExpander.isSoftNaturalSoilBlock(st);
    }

    static boolean isReusableNaturalWall(ServerLevel level, BlockPos pos, BlockState st) {
        return HomesteadScoutAndExpander.isReusableNaturalWall(level, pos, st);
    }

    public synchronized boolean tryPlanInPlaceExpansion(AgentPlayer bot) {
        if (!hasHomestead() || isRelocating()) return false;
        boolean expanded = HomesteadScoutAndExpander.tryPlanInPlaceExpansion(this, bot, DATA.activeSite);
        if (expanded) {
            storageOverflowDetected = false;
            saveAsync();
        }
        return expanded;
    }

    public synchronized boolean tryExpandOrRelocateForSpace(AgentPlayer bot, String reason) {
        if (tryPlanInPlaceExpansion(bot)) return true;
        if (!hasHomestead() || isRelocating()) return false;
        if (!DATA.activeSite.pendingPartitionClear.isEmpty()) return false;
        String res = startRelocation(bot, null, reason);
        return "relocation_started".equals(res);
    }

    public synchronized boolean hasObservedTopologyCompromise(ServerLevel level, AgentPlayer bot) {
        if (!hasHomestead() || isRelocating()) return false;
        SiteSnapshot site = DATA.activeSite;
        if (!site.dimension.equals(level.dimension().location().toString())) return false;
        BlockPos anchor = site.anchorPos();
        if (!level.hasChunkAt(anchor) || bot.blockPosition().distSqr(anchor) > 24.0 * 24.0) return false;

        if (HomesteadBuilder.findOwnedCorridorBlockerToRelocate(level, site) != null) {
            return true;
        }
        HomesteadTopology.BreakCostEvaluator costEval = HomesteadTopology.territorialLiveEvaluator(level, bot, this, true);
        HomesteadTopology.ObstructionFinding obs = HomesteadTopology.findForeignObstruction(
            level, site.envelope(), anchor, site.outwardDir(),
            this::isOwnedBlockPos, HomesteadScoutAndExpander.collectLiveStationPositions(level, site), costEval
        );
        return obs != null && obs.affordable();
    }

    public synchronized void abandonUnreachableAndRelocate(AgentPlayer bot, String barrierBlockId, String reason) {
        if (!hasHomestead() || isRelocating()) return;
        BlockPos oldAnchor = DATA.activeSite.anchorPos();
        String mat = (barrierBlockId == null || barrierBlockId.isBlank()) ? "unknown_barrier" : barrierBlockId;
        BridgeServer.emitActionEvent(bot, "homestead_compromised",
            "Homestead at " + oldAnchor.toShortString() + " is sealed/unreachable (" + reason
                + ", barrier=" + mat + "); abandoning sealed site to relocate.");
        AgentTelemetryProbe.record("HOMESTEAD", "SITE_SEALED_ABANDON", 0L,
            "anchor=" + oldAnchor.toShortString() + " barrier=" + mat + " reason=" + reason);
        DATA.oldSiteToMigrate = null;
        DATA.oldBelievedStock = new LinkedHashMap<>();
        DATA.activeContainerMigration = null;
        DATA.activeSite = new SiteSnapshot();
        DATA.believedChestStock = new LinkedHashMap<>();
        DATA.containerBeliefs = new LinkedHashMap<>();
        DATA.furnaceBeliefs = new LinkedHashMap<>();
        DATA.relocateHintPos = null;
        DATA.relocateReason = "原庇护所被 " + mat + " 封堵(" + reason + ")，异地重建";
        DATA.relocatePhase = RelocatePhase.SCOUT_NEW_SITE;
        saveAsync();
    }

    @Nullable
    public static AgentConfig.HomeNode findPrimaryOverworldHome() {
        return HomesteadScoutAndExpander.findPrimaryOverworldHome();
    }

    @Nullable
    public static BlockPos computeSuburbanReturnWaypoint(AgentPlayer bot) {
        return HomesteadScoutAndExpander.computeSuburbanReturnWaypoint(bot);
    }

    @Nullable
    public static SiteSnapshot scoutHomesteadSite(
        AgentPlayer bot, @Nullable BlockPos centerHint, @Nullable BlockPos avoidOldAnchor
    ) {
        return HomesteadScoutAndExpander.scoutHomesteadSite(bot, centerHint, avoidOldAnchor);
    }

    public synchronized boolean tickBuildSiteStep(
        AgentPlayer bot, SiteSnapshot site, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter, boolean shellOptional
    ) {
        return builder.tickBuildSiteStep(this, bot, site, moveExec, fallMit, arbiter, shellOptional);
    }

    public synchronized String startRelocation(AgentPlayer bot, @Nullable BlockPos targetHint, String reason) {
        return relocationController.startRelocation(this, DATA, bot, targetHint, reason);
    }

    public synchronized boolean tickRelocation(
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        return relocationController.tickRelocation(this, DATA, bot, moveExec, fallMit, arbiter);
    }

    public synchronized boolean tickContainerMigration(
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        return relocationController.tickContainerMigration(this, DATA, bot, moveExec, fallMit, arbiter);
    }

    static void removePlacedRecord(SiteSnapshot site, BlockPos pos) {
        site.placedBlocks.removeIf(r -> r.x == pos.getX() && r.y == pos.getY() && r.z == pos.getZ());
        site.invalidatePlacedIndex();
    }

    void recordSitePlacement(SiteSnapshot site, BlockPos pos, Block block, String role) {
        removePlacedRecord(site, pos);
        site.placedBlocks.add(new PlacedBlockRecord(pos, BuiltInRegistries.BLOCK.getKey(block).getPath(), role));
        site.invalidatePlacedIndex();
        cachedMissingEnclosureTick = Long.MIN_VALUE;
        saveAsync();
    }

    public synchronized void commitActiveSite(SiteSnapshot site) {
        site.ensureDefaultsAndMigrate();
        site.invalidatePlacedIndex();
        cachedMissingEnclosureTick = Long.MIN_VALUE;
        DATA.activeSite = site;
        HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", site.anchorPos(), 28.0, 1.8);
        saveAsync();
    }

    @FunctionalInterface
    public interface StackPred {
        boolean test(ItemStack s);
    }

    public static int findItemInInventory(Inventory inv, StackPred pred) {
        return HomesteadPlacementUtil.findItemInInventory(inv, pred);
    }

    public static int promoteToHotbar(Inventory inv, int slot) {
        return HomesteadPlacementUtil.promoteToHotbar(inv, slot);
    }

    public static int countEmptyMainSlots(Inventory inv) {
        return ItemValuationService.countEmptyMainSlots(inv);
    }

    public static int findShellBlockSlot(Inventory inv) {
        return HomesteadPlacementUtil.findShellBlockSlot(inv);
    }

    public static int countShellBlocks(Inventory inv) {
        return HomesteadPlacementUtil.countShellBlocks(inv);
    }

    static boolean tryVanillaPlaceViaUseItemOn(
        AgentPlayer bot, ServerLevel level, BlockPos targetPos, ItemStack stack, boolean allowAttachSide
    ) {
        return HomesteadPlacementUtil.tryVanillaPlaceViaUseItemOn(bot, level, targetPos, stack, allowAttachSide);
    }
}
