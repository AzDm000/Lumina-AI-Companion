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
    private long lastIntegrityWarnMs = 0L;
    private long lastInsecurityAlertMs = 0L;
    private long lastTopologyAuditMs = 0L;
    private long lastTrappedAlertMs = 0L;
    private long lastOldSiteAuditMs = 0L;
    private int actionCooldownTicks = 0;
    private boolean lastBuildStepMadeRealProgress = false;
    private volatile int cachedMissingEnclosure = 0;
    private volatile int cachedMissingFloor = 0;
    private volatile int cachedMissingWall = 0;
    private volatile int cachedMissingRoof = 0;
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

    /** Counts missing floor, outer wall, and roof blocks across ALL rooms in the site's volumetric union. */
    public synchronized int countMissingEnclosureBlocks(ServerLevel level) {
        if (!hasHomestead()) return 0;
        SiteSnapshot site = DATA.activeSite;
        if (!site.dimension.equals(level.dimension().location().toString())) return 0;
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
        return cachedMissingEnclosure;
    }

    private static boolean isDecorativeWindowCell(SiteSnapshot site, int u, int dy, int v) {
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
        if (site.placedBlocks != null) {
            for (PlacedBlockRecord r : site.placedBlocks) {
                if (r.x == pos.getX() && r.y == pos.getY() && r.z == pos.getZ()) return true;
            }
        }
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

        // 3. Key survival, storage & compact mineral resources via ItemTags / DataComponents
        if (stack.is(Items.NETHERITE_BLOCK)) val = Math.max(val, 60.0);
        else if (stack.is(Items.DIAMOND_BLOCK)) val = Math.max(val, 45.0);
        else if (stack.is(Items.EMERALD_BLOCK)) val = Math.max(val, 32.0);
        else if (stack.is(Items.IRON_BLOCK) || stack.is(Items.GOLD_BLOCK) || stack.is(Items.SHULKER_BOX)
            || BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_shulker_box")) val = Math.max(val, 18.0);
        else if (stack.is(Items.NETHERITE_INGOT) || stack.is(Items.NETHERITE_SCRAP) || stack.is(Items.ANCIENT_DEBRIS)) val = Math.max(val, 22.0);
        else if (stack.is(Items.DIAMOND)) val = Math.max(val, 12.0);
        else if (stack.is(Items.TOTEM_OF_UNDYING) || stack.is(Items.GOLDEN_APPLE)) val = Math.max(val, 9.0);
        else if (stack.is(Items.EMERALD) || stack.is(Items.ENDER_PEARL) || stack.is(Items.BLAZE_ROD)
            || stack.is(Items.GHAST_TEAR) || stack.is(Items.OBSIDIAN)) val = Math.max(val, 5.0);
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
        double rarity = itemRarityValue(stack);
        double rarityNorm = Math.min(1.8, rarity / 7.5);
        boolean bulkMaterial = rarity < 2.0 && (stack.getItem() instanceof BlockItem
            || stack.is(Items.COBBLESTONE) || stack.is(Items.COBBLED_DEEPSLATE)
            || stack.is(Items.DIRT) || stack.is(ItemTags.PLANKS) || stack.is(ItemTags.LOGS));
        double bulkWeight = bulkMaterial ? 0.85 : 0.45;
        double stackFill = (double) stack.getCount() / Math.max(1, stack.getMaxStackSize());
        return invFullness * bulkWeight + 0.22 * stackFill - trustDeficit * rarityNorm * 1.15;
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
        double storeThreshold = computeDistanceCoupledStoreThreshold(distToHome);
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

    /** Protects active L1 weapons, best tools, shield, MLG bucket, torches, and personal rations from L3 eviction. */
    public static Set<Integer> computeEssentialCarrySlots(AgentPlayer bot) {
        Inventory inv = bot.getInventory();
        Set<Integer> keep = new HashSet<>();
        int bestSword = -1, bestAxe = -1, bestPick = -1, bestShovel = -1, bestRanged = -1, bestTrident = -1, shield = -1, waterBucket = -1, emptyBucket = -1, rod = -1;
        double swordScore = -1, axeScore = -1, pickScore = -1, shovelScore = -1, rangedScore = -1, tridentScore = -1, shieldScore = -1, rodScore = -1;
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
                double sc = toolTierScore(st) * 10.0 + (st.isEnchanted() ? 3.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 0.0);
                if (sc > pickScore) { pickScore = sc; bestPick = i; }
            } else if (it instanceof net.minecraft.world.item.ShovelItem) {
                double sc = toolTierScore(st) * 10.0 + (st.isEnchanted() ? 3.0 : 0.0);
                if (sc > shovelScore) { shovelScore = sc; bestShovel = i; }
            } else if (it instanceof BowItem || it instanceof CrossbowItem) {
                double sc = (it instanceof BowItem ? 10.0 : 9.5) + (st.isEnchanted() ? 5.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 0.0);
                if (sc > rangedScore) { rangedScore = sc; bestRanged = i; }
            } else if (it instanceof ShieldItem) {
                double sc = (st.isEnchanted() ? 5.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 1.0);
                if (sc > shieldScore) { shieldScore = sc; shield = i; }
            } else if (st.is(Items.WATER_BUCKET) && waterBucket < 0) {
                waterBucket = i;
            } else if (st.is(Items.BUCKET) && emptyBucket < 0) {
                emptyBucket = i;
            } else if (it instanceof FishingRodItem) {
                double sc = (st.isEnchanted() ? 5.0 : 0.0)
                    + (st.getMaxDamage() > 0 ? (double) (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage() : 1.0);
                if (sc > rodScore) { rodScore = sc; rod = i; }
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
        if (bestShovel >= 0) keep.add(bestShovel);
        if (bestRanged >= 0) keep.add(bestRanged);
        if (shield >= 0) keep.add(shield);
        if (waterBucket >= 0) keep.add(waterBucket);
        else if (emptyBucket >= 0) keep.add(emptyBucket);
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
            if (st.getItem() instanceof net.minecraft.world.item.ShearsItem) return 1.5;
            boolean canHarvestObsidian = st.isCorrectToolForDrops(Blocks.OBSIDIAN.defaultBlockState());
            boolean canHarvestDiamond = st.isCorrectToolForDrops(Blocks.DIAMOND_ORE.defaultBlockState());
            boolean canHarvestIron = st.isCorrectToolForDrops(Blocks.IRON_ORE.defaultBlockState());
            if (canHarvestObsidian || maxDmg >= 1800) {
                return maxDmg >= 1800 ? 5.0 : 4.0;
            }
            if (canHarvestDiamond || maxDmg >= 1200) return maxDmg >= 1200 ? 4.0 : 3.0;
            // Stone pickaxe harvests iron_ore (tier 2.0, maxDmg=131), whereas Iron tools have maxDmg >= 250!
            if (canHarvestIron) return maxDmg >= 245 ? 3.0 : 2.0;

            float maxRuleSpeed = tool.defaultMiningSpeed();
            for (Tool.Rule r : tool.rules()) {
                if (r.speed().isPresent()) maxRuleSpeed = Math.max(maxRuleSpeed, r.speed().get());
            }
            if (maxDmg >= 1800) return 5.0;
            if (maxDmg >= 1200) return 4.0;
            if (maxDmg >= 245) return 3.0;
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

    private void updateContainerBeliefAndAggregate(BlockPos cp, Container container, Map<String, Integer> counts) {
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

    private void rebuildAggregateBelievedStock() {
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

    public synchronized int depositSurplusIntoOpenedChest(AgentPlayer bot, Container container) {
        BlockPos cp = getOwnedChestPos();
        return depositSurplusIntoOpenedStorage(bot, cp, container);
    }

    public synchronized int depositSurplusIntoOpenedStorage(AgentPlayer bot, @Nullable BlockPos cp, Container container) {
        Inventory inv = bot.getInventory();
        Set<Integer> keepSlots = computeEssentialCarrySlots(bot);
        double fullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        double distrust = DATA.storageTrustDeficit;
        int movedStacks = 0;
        boolean hitFullOnSurplus = false;

        for (int i = 0; i < 36; i++) {
            if (keepSlots.contains(i)) continue;
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (evaluateDepositUtility(st, Math.max(0.55, fullness), distrust) <= 0.15) continue;
            if (insertIntoContainer(container, st)) {
                movedStacks++;
            }
            if (!st.isEmpty()) {
                hitFullOnSurplus = true;
            }
        }
        if (distrust >= 0.45) {
            rescueValuablesFromCompromisedChest(bot, container);
        }
        container.setChanged();
        if (cp != null) {
            syncOpenedStorageLedger(cp, container);
        } else {
            syncOpenedChestLedger(container);
        }
        if (hitFullOnSurplus && selectBestDepositStoragePos(cp != null ? Set.of(cp) : Set.of()) == null) {
            storageOverflowDetected = true;
        } else if (!hitFullOnSurplus && getBelievedStorageOccupancy() < 0.78) {
            storageOverflowDetected = false;
        }
        if (movedStacks > 0) {
            AgentTelemetryProbe.record("HOMESTEAD", "L3_DEPOSIT", 500L,
                "stacks=" + movedStacks + " occ=" + String.format("%.2f", getBelievedStorageOccupancy()) + " distrust=" + String.format("%.2f", distrust));
        }
        return movedStacks;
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
    // Topological Homestead Layout, Accessibility Verifier & Builder
    // =========================================================================

    public static BlockPos localToWorld(BlockPos centerFloorAir, Direction outward, int u, int dy, int v) {
        Direction back = outward.getOpposite();
        Direction right = outward.getClockWise();
        return centerFloorAir.relative(right, u).relative(back, v).offset(0, dy, 0);
    }

    public static Set<BlockPos> computeReservedWalkways(SiteSnapshot site) {
        HomesteadLayout.RoomVolume env = site.envelope();
        Set<BlockPos> set = new HashSet<>();
        BlockPos c = site.anchorPos();
        Direction out = site.outwardDir();
        int doorU = Math.max(env.uMin + 1, Math.min(env.uMax - 1, 0));
        int headTop = Math.min(env.dyMax - 1, env.dyMin + 1);
        // Reserve doorway porch + central interior access aisle (dyMin..dyMin+1 for 0.9m bot + headroom)
        for (int v = env.vMin - 1; v <= env.vMax - 1; v++) {
            for (int dy = env.dyMin; dy <= headTop; dy++) {
                set.add(localToWorld(c, out, doorU, dy, v));
            }
        }
        // When expanded laterally (interior width >= 4), also reserve a cross-corridor right inside the front door
        // so lateral wings always keep a continuous floor walkway from the doorway!
        if (env.uMax - env.uMin >= 5 && env.vMin + 1 <= env.vMax - 1) {
            int crossV = env.vMin + 1;
            for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                for (int dy = env.dyMin; dy <= headTop; dy++) {
                    set.add(localToWorld(c, out, u, dy, crossV));
                }
            }
        }
        return set;
    }

    /** True for soft natural soil/dirt/grass blocks that should be replaced with proper wall blocks rather than reused. */
    private static boolean isSoftNaturalSoilBlock(BlockState st) {
        return st.is(BlockTags.DIRT)
            || st.is(Blocks.CLAY)
            || st.is(Blocks.FARMLAND)
            || st.is(Blocks.DIRT_PATH)
            || st.is(Blocks.SNOW_BLOCK)
            || st.is(Blocks.SOUL_SOIL);
    }

    /** True ONLY for hard natural stone/rock/mineral blocks (never soft dirt/grass/clay/sand) reusable as sturdy walls! */
    static boolean isReusableNaturalWall(ServerLevel level, BlockPos pos, BlockState st) {
        if (st.isAir() || st.canBeReplaced()) return false;
        if (st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return false;
        if (st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES) || st.is(BlockTags.ICE)) return false;
        if (isSoftNaturalSoilBlock(st)) return false;
        if (SubjectiveWorldView.isFunctionalAnchorBlock(st) || SubjectiveWorldView.craftednessPrior(st) >= 0.5) return false;
        return st.isFaceSturdy(level, pos, Direction.UP);
    }

    private static boolean isOccupiedByOtherStation(SiteSnapshot site, BlockPos pos) {
        site.ensureDefaultsAndMigrate();
        if (site.hasStationAt(pos)) return true;
        return site.doorPos != null && site.doorPos.toPos().equals(pos);
    }

    /**
     * First-Principles Storage Column & Station Placement Solver:
     * Searches all interior cells of the single mutable envelope across legal heights ({@code footprint.minDy..maxDy}),
     * enforcing Minecraft 1.21.4's exact {@code isRedstoneConductor} vertical stacking invariants via
     * {@link HomesteadLayout#canPlaceBlockAtColumn}:
     * - Chests stack Chest-on-Chest up to {@code dyMax - 2} under a solid roof (or {@code dyMax - 1} under non-conductor roof);
     * - Barrels stack flush up to the solid ceiling ({@code 1 x 1 x H} dense column), NEVER on top of a Chest;
     * - Column-cohesion scoring packs storage neatly into vertical wall-hugging columns before eating floor area!
     */
    private static List<BlockPos> collectLiveStationPositions(ServerLevel level, SiteSnapshot site) {
        site.ensureDefaultsAndMigrate();
        List<BlockPos> out = new ArrayList<>();
        if (site.stations == null) return out;
        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr == null || sr.pos == null) continue;
            BlockPos p = sr.pos.toPos();
            if (level.hasChunkAt(p) && !level.getBlockState(p).isAir()) {
                out.add(p);
            }
            if (sr.secondaryPos != null) {
                BlockPos ep = sr.secondaryPos.toPos();
                if (level.hasChunkAt(ep) && !level.getBlockState(ep).isAir()) {
                    out.add(ep);
                }
            }
        }
        return out;
    }

    @Nullable
    private static BlockPos solveAccessibleStationSlot(
        ServerLevel level, SiteSnapshot site, Block stationBlock, @Nullable Direction bedFacing,
        int preferredU, int preferredV
    ) {
        HomesteadLayout.RoomVolume env = site.envelope();
        HomesteadLayout.StationFootprint fp = HomesteadLayout.footprintOf(stationBlock);
        boolean isBed = stationBlock instanceof BedBlock;
        boolean isStorage = stationBlock instanceof ChestBlock || stationBlock instanceof BarrelBlock;
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        List<BlockPos> existingStations = collectLiveStationPositions(level, site);
        BlockPos best = null;
        double bestScore = -1e9;

        int dyLo = env.dyMin + fp.minDy();
        int dyHi = Math.min(env.dyMax - 1, env.dyMin + fp.maxDy());
        BlockState candidateState = stationBlock.defaultBlockState();

        for (int dy = dyLo; dy <= dyHi; dy++) {
            for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                    BlockPos cand = localToWorld(center, out, u, dy, v);
                    if (isOccupiedByOtherStation(site, cand)
                        || site.isPendingPartitionPos(cand)
                        || site.isPendingPartitionPos(cand.below())) continue;
                    if (!isClearOrReplaceable(level, cand)) continue;
                    BlockState belowSt = level.getBlockState(cand.below());
                    if (belowSt.getCollisionShape(level, cand.below()).isEmpty()) continue;

                    // Account for both current world state above AND planned solid roof shell at dy == env.dyMax - 1
                    BlockState liveAbove = level.getBlockState(cand.above());
                    BlockState effectiveAbove = (dy == env.dyMax - 1 && (liveAbove.isAir() || liveAbove.canBeReplaced()))
                        ? Blocks.OAK_PLANKS.defaultBlockState()
                        : liveAbove;
                    if (!HomesteadLayout.canPlaceBlockAtColumn(level, cand, candidateState, belowSt, effectiveAbove)) {
                        continue;
                    }

                    BlockPos bedHead = (isBed && bedFacing != null) ? cand.relative(bedFacing) : null;
                    if (bedHead != null) {
                        if (isOccupiedByOtherStation(site, bedHead) || site.isPendingPartitionPos(bedHead)) continue;
                    }
                    if (!verifyFunctionalSlotAccessible(level, site, cand, fp, isBed ? bedFacing : null)) continue;

                    // Global Non-Occlusion & Walkable Connectivity Invariant (I_reach):
                    // Placing cand MUST keep G_walk connected to doorway AND preserve unobstructed sightlines
                    // (eye 1.62 + OUTLINE) to EVERY existing live station + cand itself!
                    if (!HomesteadTopology.verifyGlobalPlacementInvariants(
                        level, env, center, out, existingStations, cand, candidateState, bedHead
                    )) {
                        continue;
                    }

                    boolean hugsWall = HomesteadLayout.isWallHuggingInterior(env, u, v);
                    double prefDist = Math.hypot(u - preferredU, v - preferredV);
                    // Column-cohesion bonus: stack storage vertically on an existing compatible storage column!
                    boolean stacksOnStorage = isStorage
                        && (belowSt.getBlock() instanceof ChestBlock || belowSt.getBlock() instanceof BarrelBlock);
                    double columnBonus = stacksOnStorage ? 3.5 : 0.0;
                    double ceilingBarrelBonus = (stationBlock instanceof BarrelBlock && dy == env.dyMax - 1) ? 1.0 : 0.0;
                    double heightCost = (dy - env.dyMin) * 0.35;
                    double score = (hugsWall ? 4.0 : 0.0) + columnBonus + ceilingBarrelBonus - heightCost - prefDist * 0.40;
                    if (score > bestScore) {
                        bestScore = score;
                        best = cand.immutable();
                    }
                }
            }
        }
        return best;
    }

    /**
     * Topological Accessibility Invariant Check driven by {@link HomesteadLayout.StationFootprint}:
     * 1. Never overlaps reserved doorways or central aisle;
     * 2. Respects {@code footprint.needsOpenLidAbove} (chests need non-redstone-conductor above);
     * 3. Beds verify 2 horizontal cells + headroom + sturdy floors;
     * 4. Uses the unified {@link HomesteadTopology#findUnobstructedStandPos} (eye 1.62 + OUTLINE).
     */
    public static boolean verifyFunctionalSlotAccessible(
        ServerLevel level, SiteSnapshot site, BlockPos pos, HomesteadLayout.StationFootprint fp, @Nullable Direction bedFacing
    ) {
        Set<BlockPos> walkways = computeReservedWalkways(site);
        if (walkways.contains(pos)) return false;

        if (fp.needsOpenLidAbove()) {
            BlockPos above = pos.above();
            BlockState aboveSt = level.getBlockState(above);
            if (!aboveSt.isAir() && aboveSt.isRedstoneConductor(level, above)) return false;
        }
        if (bedFacing != null) {
            BlockPos head = pos.relative(bedFacing);
            if (walkways.contains(head)) return false;
            if (!isClearOrReplaceable(level, pos) || !isClearOrReplaceable(level, head)) return false;
            if (!isClearOrReplaceable(level, pos.above()) || !isClearOrReplaceable(level, head.above())) return false;
            if (!level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)
                || !level.getBlockState(head.below()).isFaceSturdy(level, head.below(), Direction.UP)) {
                return false;
            }
        }

        return HomesteadTopology.findUnobstructedStandPos(level, pos, site.anchorPos(), null) != null;
    }

    /**
     * Self-Stripped Anthropic In-Place Length / Width / Height Envelope Expansion:
     * Expands the single mutable homestead envelope outward along -U / +U / +V / -V (or raises roof +Y)
     * wherever the external Anthropic Potential Field (computed AFTER stripping Deepseek's own shelter &
     * homestead node!) permits it. Schedules old exterior partition walls into {@code pendingPartitionClear}
     * so the builder seals the NEW outer shell FIRST before carving the old interior wall (Zero-Exposure Invariant!).
     */
    public synchronized boolean tryPlanInPlaceExpansion(AgentPlayer bot) {
        if (!hasHomestead()) return false;
        SiteSnapshot site = DATA.activeSite;
        HomesteadLayout.RoomVolume curEnv = site.envelope();
        ServerLevel level = bot.serverLevel();
        if (!site.dimension.equals(level.dimension().location().toString())) return false;
        // Wait until any previous expansion's partition wall has been cleared before expanding again
        if (!site.pendingPartitionClear.isEmpty()) return false;

        List<HomesteadLayout.ExpansionCandidate> candidates = HomesteadLayout.generateInPlaceExpansions(curEnv);
        if (candidates.isEmpty()) return false;

        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        // Flush any stale cached Phi_anthro entries near our own shelter before scoring expansion faces
        wv.invalidateAnthropicCacheNear(center, 16);

        HomesteadTopology.BreakCostEvaluator costEval = HomesteadTopology.liveEvaluator(level, bot, this, true);
        HomesteadLayout.ExpansionCandidate bestCand = null;
        double bestScore = -1e9;

        for (HomesteadLayout.ExpansionCandidate cand : candidates) {
            HomesteadLayout.RoomVolume exp = cand.expanded();
            boolean valid = true;
            double prepCost = 0.0;
            int naturalWallReuse = 0;
            double maxAnthro = 0.0;

            // Verify every old partition wall/roof cell to be carved is actually breakable within affordable cost!
            for (int[] c : cand.oldPartitionCells()) {
                BlockPos p = localToWorld(center, out, c[0], c[1], c[2]);
                if (!level.hasChunkAt(p)) continue;
                BlockState pSt = level.getBlockState(p);
                if (pSt.isAir() || pSt.canBeReplaced()) continue;
                int breakTicks = costEval.breakTicks(p, pSt);
                if (breakTicks > HomesteadTopology.AFFORDABLE_CLEAR_TICKS) {
                    valid = false;
                    break;
                }
                prepCost += breakTicks / 25.0;
            }
            if (!valid) continue;

            for (int dy = exp.dyMin - 1; dy <= exp.dyMax && valid; dy++) {
                for (int u = exp.uMin; u <= exp.uMax && valid; u++) {
                    for (int v = exp.vMin; v <= exp.vMax; v++) {
                        // Only inspect NEW footprint cells strictly outside the current envelope
                        if (curEnv.isWithinEnvelope(u, dy, v)) continue;
                        BlockPos wp = localToWorld(center, out, u, dy, v);
                        if (!CompatBridge.canEditClaim(bot, wp)) {
                            valid = false;
                            break;
                        }
                        if (!wv.isKnownOrOpenSky(level, wp.getX(), wp.getY(), wp.getZ())) {
                            prepCost += 1.0;
                            continue;
                        }
                        BlockState st = level.getBlockState(wp);
                        if (Pathfinder.isWater(level, wp) || Pathfinder.isHazard(level, wp)) {
                            valid = false;
                            break;
                        }
                        if (SubjectiveWorldView.isFunctionalAnchorBlock(st)
                            || SubjectiveWorldView.craftednessPrior(st) >= 0.85) {
                            if (!isOwnedBlockPos(wp)) {
                                valid = false;
                                break;
                            }
                        }
                        if (!isOwnedBlockPos(wp) && SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, wp, st)) {
                            valid = false;
                            break;
                        }
                        maxAnthro = Math.max(maxAnthro, wv.sampleAnthropicPotential(level, wp));
                        if (maxAnthro >= 0.38) {
                            valid = false;
                            break;
                        }
                        boolean isInterior = exp.isStrictlyInterior(u, dy, v);
                        boolean isWall = exp.isOnWall(u, dy, v);
                        if (isInterior && !st.isAir() && !st.canBeReplaced()) {
                            int breakTicks = costEval.breakTicks(wp, st);
                            if (breakTicks > HomesteadTopology.AFFORDABLE_CLEAR_TICKS) {
                                valid = false;
                                break;
                            }
                            prepCost += Math.max(0.5, breakTicks / 25.0);
                        }
                        if (isWall && isReusableNaturalWall(level, wp, st)) naturalWallReuse++;
                    }
                }
            }
            if (!valid) continue;

            double dirBias = "RAISE_ROOF".equals(cand.label()) ? -2.0 : (cand.shiftsDoorway() ? -3.5 : 2.5);
            // Prefer expansion directions that immediately connect floor-to-floor with the front doorway aisle
            // (instead of expanding across a wall-to-wall row of furniture that traps the new wing!).
            double corridorBonus = 0.0;
            if (!"RAISE_ROOF".equals(cand.label())) {
                Set<BlockPos> virtualOpen = new HashSet<>();
                for (int[] c : cand.oldPartitionCells()) {
                    virtualOpen.add(localToWorld(center, out, c[0], c[1], c[2]));
                }
                for (int u = exp.uMin + 1; u <= exp.uMax - 1; u++) {
                    for (int v = exp.vMin + 1; v <= exp.vMax - 1; v++) {
                        if (!curEnv.isWithinEnvelope(u, exp.dyMin, v)) {
                            virtualOpen.add(localToWorld(center, out, u, exp.dyMin, v));
                        }
                    }
                }
                Set<BlockPos> walkWithNewWing = HomesteadTopology.computeFloorWalkableGraph(
                    level, exp, center, out, null, virtualOpen
                );
                int connectedNewFloor = 0;
                for (int u = exp.uMin + 1; u <= exp.uMax - 1; u++) {
                    for (int v = exp.vMin + 1; v <= exp.vMax - 1; v++) {
                        if (!curEnv.isWithinEnvelope(u, exp.dyMin, v)
                            && walkWithNewWing.contains(localToWorld(center, out, u, exp.dyMin, v))) {
                            connectedNewFloor++;
                        }
                    }
                }
                corridorBonus = connectedNewFloor > 0 ? 5.0 : -4.5;
            }
            double score = 12.0 + dirBias + corridorBonus + Math.min(8.0, naturalWallReuse * 0.45) - prepCost * 0.22 - maxAnthro * 18.0;
            if (score > bestScore) {
                bestScore = score;
                bestCand = cand;
            }
        }

        if (bestCand == null) return false;
        HomesteadLayout.RoomVolume exp = bestCand.expanded();
        site.rooms.clear();
        site.rooms.add(exp);
        site.roofDy = exp.dyMax;
        for (int[] c : bestCand.oldPartitionCells()) {
            BlockPos wp = localToWorld(center, out, c[0], c[1], c[2]);
            if (!level.getBlockState(wp).isAir() && !site.isPendingPartitionPos(wp)) {
                site.pendingPartitionClear.add(new PosDto(wp));
            }
        }
        if (bestCand.shiftsDoorway()) {
            // Old doorway becomes interior; new doorway will be mounted on the new front wall
            if (site.doorPos != null) {
                BlockPos oldDoor = site.doorPos.toPos();
                if (!site.isPendingPartitionPos(oldDoor)) site.pendingPartitionClear.add(new PosDto(oldDoor));
                site.doorPos = null;
            }
        }
        storageOverflowDetected = false;
        wv.invalidateAnthropicCacheNear(center, 16);
        saveAsync();
        AgentTelemetryProbe.record("HOMESTEAD", "ENVELOPE_EXPANDED", 0L,
            "dir=" + bestCand.label() + " spanU=" + exp.outerWidthU() + " spanV=" + exp.outerLengthV()
                + " h=" + exp.interiorHeight() + " oldPartition=" + site.pendingPartitionClear.size());
        return true;
    }

    /**
     * Natural Space Escalation Ladder:
     * 1. Attempts in-place envelope expansion first;
     * 2. If all expansion faces are blocked (external anthropic potential, claims, water/lava, max span,
     *    or unbreakable/prohibitive barriers), escalates cleanly to autonomous relocation instead of looping!
     */
    public synchronized boolean tryExpandOrRelocateForSpace(AgentPlayer bot, String reason) {
        if (tryPlanInPlaceExpansion(bot)) return true;
        if (!hasHomestead() || isRelocating()) return false;
        if (!DATA.activeSite.pendingPartitionClear.isEmpty()) return false;
        String res = startRelocation(bot, null, reason);
        return "relocation_started".equals(res);
    }

    /**
     * Zero-X-Ray check: returns true if the loaded, nearby homestead has an affordable foreign obstruction inside
     * its interior/doorway/station sightline OR is sealed behind an obstructing barrier.
     */
    public synchronized boolean hasObservedTopologyCompromise(ServerLevel level, AgentPlayer bot) {
        if (!hasHomestead() || isRelocating()) return false;
        SiteSnapshot site = DATA.activeSite;
        if (!site.dimension.equals(level.dimension().location().toString())) return false;
        BlockPos anchor = site.anchorPos();
        if (!level.hasChunkAt(anchor) || bot.blockPosition().distSqr(anchor) > 24.0 * 24.0) return false;

        if (findOwnedCorridorBlockerToRelocate(level, site) != null) {
            return true;
        }
        HomesteadTopology.BreakCostEvaluator costEval = HomesteadTopology.territorialLiveEvaluator(level, bot, this, true);
        HomesteadTopology.ObstructionFinding obs = HomesteadTopology.findForeignObstruction(
            level, site.envelope(), anchor, site.outwardDir(),
            this::isOwnedBlockPos, collectLiveStationPositions(level, site), costEval
        );
        return obs != null && obs.affordable();
    }

    /**
     * Abandons a shelter proven topologically unreachable (e.g. 6-sided bedrock cage or obsidian tomb without
     * diamond pickaxe), notifies System 2 with the observed barrier material, and starts a fresh build elsewhere
     * without deadlocking in SHUTTLE_TRANSFER on the sealed vault.
     */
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
        // Free-aspect planar footprint growth under Phi_anthro & flat terrain constraints (e.g. 5x5, 5x7, 7x5, 6x7, 7x7)
        HomesteadLayout.RoomVolume chosenEnv = growFreeAspectInitialEnvelope(level, bot, wv, bestPos, bestOut);
        SiteSnapshot snap = new SiteSnapshot();
        snap.established = true;
        snap.dimension = HomeGravityField.primaryHomeDim();
        snap.anchorX = bestPos.getX();
        snap.anchorY = bestPos.getY();
        snap.anchorZ = bestPos.getZ();
        snap.facing = bestOut.getName().toUpperCase();
        snap.halfWidthU = Math.max(Math.abs(chosenEnv.uMin), Math.abs(chosenEnv.uMax));
        snap.frontDepthV = Math.abs(chosenEnv.vMin);
        snap.backDepthV = chosenEnv.vMax;
        snap.roofDy = chosenEnv.dyMax;
        snap.reuseNaturalWalls = true;
        snap.rooms.clear();
        snap.rooms.add(chosenEnv);
        snap.ensureDefaultsAndMigrate();
        return snap;
    }

    /**
     * Freely grows a planar (W x L) homestead footprint from the minimum viable 5x5 core up to 7x7 along
     * -U, +U, +V wherever local terrain is flat/low-prep and external Phi_anthro < 0.22 (no forced square!).
     */
    private static HomesteadLayout.RoomVolume growFreeAspectInitialEnvelope(
        ServerLevel level, AgentPlayer bot, SubjectiveWorldView wv, BlockPos anchor, Direction out
    ) {
        int uMin = -2, uMax = 2, vMin = -2, vMax = 2;
        int maxInitialSpan = 6; // up to 7 blocks outer (5 interior) in either axis freely!
        boolean grew = true;
        while (grew) {
            grew = false;
            // Try expanding -U, +U, +V by 1 block if the newly added strip is clean & flat
            int[][] proposals = {
                {uMin - 1, uMax, vMin, vMax},
                {uMin, uMax + 1, vMin, vMax},
                {uMin, uMax, vMin, vMax + 1}
            };
            int bestIdx = -1;
            int bestCost = 5; // Only grow naturally when terrain prep cost for the extra strip is low (<=4 blocks)
            for (int i = 0; i < proposals.length; i++) {
                int nuMin = proposals[i][0], nuMax = proposals[i][1];
                int nvMin = proposals[i][2], nvMax = proposals[i][3];
                if (nuMax - nuMin > maxInitialSpan || nvMax - nvMin > maxInitialSpan) continue;
                int stripCost = scoreFreeStrip(level, bot, wv, anchor, out, uMin, uMax, vMin, vMax, nuMin, nuMax, nvMin, nvMax);
                if (stripCost >= 0 && stripCost < bestCost) {
                    bestCost = stripCost;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                uMin = proposals[bestIdx][0];
                uMax = proposals[bestIdx][1];
                vMin = proposals[bestIdx][2];
                vMax = proposals[bestIdx][3];
                grew = true;
            }
        }
        return new HomesteadLayout.RoomVolume("core", "CORE_LIVING", uMin, uMax, 0, 3, vMin, vMax);
    }

    private static int scoreFreeStrip(
        ServerLevel level, AgentPlayer bot, SubjectiveWorldView wv, BlockPos anchor, Direction out,
        int oldUMin, int oldUMax, int oldVMin, int oldVMax,
        int newUMin, int newUMax, int newVMin, int newVMax
    ) {
        int prepCost = 0;
        for (int u = newUMin; u <= newUMax; u++) {
            for (int v = newVMin; v <= newVMax; v++) {
                if (u >= oldUMin && u <= oldUMax && v >= oldVMin && v <= oldVMax) continue;
                BlockPos ground = localToWorld(anchor, out, u, -1, v);
                BlockPos a0 = localToWorld(anchor, out, u, 0, v);
                BlockPos a1 = localToWorld(anchor, out, u, 1, v);
                if (!CompatBridge.canEditClaim(bot, a0)
                    || Pathfinder.isWater(level, ground) || Pathfinder.isWater(level, a0)
                    || Pathfinder.isHazard(level, ground) || Pathfinder.isHazard(level, a0)) {
                    return -1;
                }
                if (wv.sampleAnthropicPotential(level, a0) >= 0.22) return -1;
                BlockState gs = level.getBlockState(ground);
                BlockState s0 = level.getBlockState(a0);
                BlockState s1 = level.getBlockState(a1);
                if (SubjectiveWorldView.isFunctionalAnchorBlock(s0) || SubjectiveWorldView.isFunctionalAnchorBlock(s1)
                    || SubjectiveWorldView.craftednessPrior(s0) >= 0.85 || SubjectiveWorldView.craftednessPrior(s1) >= 0.85) {
                    return -1;
                }
                if (gs.isAir() || gs.canBeReplaced()) prepCost++;
                boolean isOuterWall = (u == newUMin || u == newUMax || v == newVMin || v == newVMax);
                if (isOuterWall && isReusableNaturalWall(level, a0, s0)) continue;
                if (!s0.isAir() && !s0.canBeReplaced()) {
                    if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, a0, s0)) return -1;
                    prepCost++;
                }
                if (!s1.isAir() && !s1.canBeReplaced()) {
                    if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, a1, s1)) return -1;
                    prepCost++;
                }
            }
        }
        return prepCost;
    }

    /**
     * Generalized Multi-Room Volumetric Builder & Polymorphic Station Installer:
     * 0. Clears interior, doorway, AND newly opened shared-wall connecting archways across all rooms;
     * 1. Grades floor across the volumetric union + front porch;
     * 2. Installs core stations, overflow storage (Chests / stacked Barrels), Beds, and any carried Utility workstations;
     *    automatically triggers {@link #tryPlanAnnexExpansion} if existing rooms have zero available slots!
     * 3-6. Closes exterior walls, front door, wall-mounted lighting (dy=1..2 freeing floor space!), and roof across all rooms.
     */
    public synchronized boolean tickBuildSiteStep(
        AgentPlayer bot, SiteSnapshot site, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter, boolean shellOptional
    ) {
        site.ensureDefaultsAndMigrate();
        ServerLevel level = bot.serverLevel();
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        HomesteadLayout.RoomVolume core = site.rooms.get(0);
        HomesteadLayout.LocalBounds bounds = HomesteadLayout.computeUnionBounds(site.rooms);
        int hw = site.hw(), fd = site.fd(), bd = site.bd();

        // Walk near construction site first (allow sprint + terrain traversal when commuting from >6.5m away!)
        if (bot.position().distanceTo(Vec3.atBottomCenterOf(localToWorld(center, out, 0, 0, core.vMin - 1))) > 6.5
            && bot.position().distanceTo(Vec3.atBottomCenterOf(center)) > 6.5) {
            moveExec.tickNavigate(bot, localToWorld(center, out, 0, 0, core.vMin - 1), 2.2, true, true, true, 0.90, true, fallMit, arbiter);
            return true;
        }
        if (actionCooldownTicks > 0) {
            lastBuildStepMadeRealProgress = true;
            return true;
        }

        // 0a. Active Foreign Obstruction Clearing (territorial defense ONLY against blocks that actually block
        //     doorway/porch/aisle/corridor/chest-lid/station sightline; harmless foreign decor/beds are preserved!)
        GazeController gaze = bot.getController().getGaze();
        HomesteadTopology.BreakCostEvaluator costEval = HomesteadTopology.liveEvaluator(level, bot, this, true);
        HomesteadTopology.BreakCostEvaluator territorialEval = HomesteadTopology.territorialLiveEvaluator(level, bot, this, true);
        HomesteadTopology.ObstructionFinding foreignObs = HomesteadTopology.findForeignObstruction(
            level, core, center, out, this::isOwnedBlockPos, collectLiveStationPositions(level, site), territorialEval
        );
        if (foreignObs != null && foreignObs.affordable()) {
            BlockPos obsPos = foreignObs.pos();
            BlockState obsSt = level.getBlockState(obsPos);
            if (!obsSt.isAir() && !obsSt.canBeReplaced()) {
                if (!MovementExecutor.canMineFromEye(level, bot, obsPos, MovementPhysics.INTERACT_REACH)) {
                    BlockPos stand = findAccessibleStandPosFor(level, obsPos, bot.blockPosition());
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(obsPos, stand),
                        false, false, false, 0.90, true, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    if (bot.getController().getAutonomyEngine().tryBootstrapToolForBlock(
                        level, bot, obsSt, moveExec, fallMit, gaze, arbiter)) {
                        lastBuildStepMadeRealProgress = true;
                        return true;
                    }
                    // territorialEval already verified claim safety & non-container protection -> autonomous=false lets
                    // her clear an interfering foreign bed/lantern blocking her doorway/chest-lid cleanly!
                    moveExec.tickProgressiveMineBlock(bot, level, gaze, obsPos, arbiter, "homestead_clear_obstruction", false, true);
                    lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(obsPos, level.getGameTime());
                }
                return true;
            }
        }

        // 0b. Bounded 3D Weighted Siege / Enclosure Connectivity Audit (throttled every 2s — zero steady-state overhead!)
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastTopologyAuditMs >= 2_000L && site == DATA.activeSite) {
            lastTopologyAuditMs = nowMs;
            boolean botInside = isInsideOwnedEnvelope(bot.blockPosition());
            boolean hasPillarBlocks = LogicalRoleCatalog.findBestTerrainBlockSlot(bot.getInventory()) >= 0;
            HomesteadTopology.BreachPlan plan;
            if (botInside) {
                int[] wb = HomesteadTopology.envelopeWorldBounds(core, center, out);
                plan = HomesteadTopology.solveEscapeFromBox(
                    level, bot.blockPosition(), wb[0], wb[1], wb[2], wb[3], wb[4], wb[5], costEval, hasPillarBlocks
                );
            } else if (bot.blockPosition().distSqr(center) <= 14.0 * 14.0) {
                plan = HomesteadTopology.solveEntryIntoHomestead(
                    level, bot.blockPosition(), core, center, out, costEval, hasPillarBlocks
                );
            } else {
                plan = null;
            }

            if (plan != null) {
                if (plan.outcome() == HomesteadTopology.BreachOutcome.AFFORDABLE_BREACH && plan.firstBlockToMine() != null) {
                    BlockPos bp = plan.firstBlockToMine();
                    if (!MovementExecutor.canMineFromEye(level, bot, bp, MovementPhysics.INTERACT_REACH)) {
                        BlockPos stand = findAccessibleStandPosFor(level, bp, bot.blockPosition());
                        moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(bp, stand),
                            false, false, false, 0.90, true, fallMit, arbiter);
                    } else {
                        moveExec.clearPathOnly();
                        moveExec.tickProgressiveMineBlock(bot, level, gaze, bp, arbiter,
                            botInside ? "homestead_breach_escape" : "homestead_breach_entry", true, true);
                        lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(bp, level.getGameTime());
                    }
                    return true;
                }
                if (plan.outcome() == HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE
                    || plan.outcome() == HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT) {
                    if (!botInside && !isRelocating()) {
                        abandonUnreachableAndRelocate(bot, plan.dominantBarrierBlockId(), plan.outcome().name().toLowerCase());
                        return true;
                    }
                    if (botInside) {
                        // Vanilla teleport escape check: Chorus Fruit (arbitrated via MAINHAND channel!)
                        int chorusSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CHORUS_FRUIT));
                        if (chorusSlot >= 0) {
                            if (chorusSlot < 9) {
                                final int useChorus = chorusSlot;
                                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 88, 6, "chorus_escape", true, () -> {
                                    if (arbiter.selectHotbarSlot(bot, useChorus)) {
                                        bot.startUsingItem(InteractionHand.MAIN_HAND);
                                    }
                                });
                                lastBuildStepMadeRealProgress = true;
                            } else {
                                bot.getController().getLoadoutPrep().requestSlotFetch(chorusSlot);
                            }
                            return true;
                        }
                        if (nowMs - lastTrappedAlertMs >= 60_000L) {
                            lastTrappedAlertMs = nowMs;
                            String barrier = plan.dominantBarrierBlockId().isEmpty() ? "solid_barrier" : plan.dominantBarrierBlockId();
                            BridgeServer.emitActionEvent(bot, "trapped_in_enclosure",
                                "Trapped inside enclosure at " + bot.blockPosition().toShortString()
                                    + " (outcome=" + plan.outcome().name().toLowerCase()
                                    + ", barrier=" + barrier + ", minBreakTicks=" + plan.totalBreakTicks() + ")");
                        }
                        lastBuildStepMadeRealProgress = false;
                        return false;
                    }
                }
            }
        }

        // 0c. Terrain-Adaptive Clearing across the single envelope (Zero-Exposure Invariant: NEVER clear
        //     pendingPartitionClear blocks until the new expanded outer shell is 100% sealed!)
        int doorU = Math.max(core.uMin + 1, Math.min(core.uMax - 1, 0));
        for (int dy = Math.max(bounds.dyMin() + 1, core.dyMin); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = Math.min(bounds.vMin(), core.vMin - 1); v <= bounds.vMax(); v++) {
                    boolean isFrontApproach = (v == core.vMin - 1 && u == doorU && dy >= core.dyMin && dy <= core.dyMin + 1);
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v);
                    if (!isFrontApproach && role == HomesteadLayout.CellRole.OUTSIDE) continue;
                    if (role == HomesteadLayout.CellRole.FLOOR) continue;

                    BlockPos clearPos = localToWorld(center, out, u, dy, v);
                    if (isOwnedBlockPos(clearPos) || site.isPendingPartitionPos(clearPos)) continue;
                    BlockState cur = level.getBlockState(clearPos);
                    if (cur.isAir() || cur.canBeReplaced()) continue;
                    boolean isPerimeterOrRoof = role == HomesteadLayout.CellRole.WALL || role == HomesteadLayout.CellRole.ROOF;
                    if (site.reuseNaturalWalls && isPerimeterOrRoof && isReusableNaturalWall(level, clearPos, cur)) {
                        continue;
                    }
                    if (cur.getBlock() instanceof DoorBlock || cur.getBlock() instanceof BedBlock
                        || SubjectiveWorldView.isFunctionalAnchorBlock(cur)
                        || SubjectiveWorldView.craftednessPrior(cur) >= 0.85) {
                        continue; // Preserve non-interfering player furniture/decor; real obstructions are cleared in Step 0a!
                    }
                    if (!CompatBridge.canEditClaim(bot, clearPos)
                        || SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, clearPos, cur)) {
                        continue;
                    }
                    int clearCost = costEval.breakTicks(clearPos, cur);
                    if (clearCost > HomesteadTopology.AFFORDABLE_CLEAR_TICKS) {
                        continue;
                    }
                    if (!MovementExecutor.canMineFromEye(level, bot, clearPos, MovementPhysics.INTERACT_REACH)) {
                        moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(clearPos, null),
                            false, false, false, 0.88, true, fallMit, arbiter);
                    } else {
                        moveExec.clearPathOnly();
                        if (bot.getController().getAutonomyEngine().tryBootstrapToolForBlock(
                            level, bot, cur, moveExec, fallMit, gaze, arbiter)) {
                            lastBuildStepMadeRealProgress = true;
                            return true;
                        }
                        moveExec.tickProgressiveMineBlock(bot, level, gaze, clearPos, arbiter, "homestead_site_grade", true, true);
                        lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(clearPos, level.getGameTime());
                    }
                    return true;
                }
            }
        }

        // 1. Ensure sturdy FLOOR across all rooms + front threshold
        for (int dy = bounds.dyMin(); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    if (HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v) != HomesteadLayout.CellRole.FLOOR) continue;
                    BlockPos floorPos = localToWorld(center, out, u, dy, v);
                    BlockState st = level.getBlockState(floorPos);
                    if (st.isAir() || st.canBeReplaced() || !st.isFaceSturdy(level, floorPos, Direction.UP)) {
                        int slot = findFoundationFillSlot(bot.getInventory());
                        if (slot >= 0 && placeSiteBlock(bot, site, floorPos, slot, "FLOOR", moveExec, fallMit, arbiter)) {
                            return true;
                        }
                    }
                }
            }
        }
        BlockPos porchFloor = localToWorld(center, out, 0, core.dyMin - 1, core.vMin - 1);
        if (!level.getBlockState(porchFloor).isFaceSturdy(level, porchFloor, Direction.UP)) {
            int slot = findFoundationFillSlot(bot.getInventory());
            if (slot >= 0 && placeSiteBlock(bot, site, porchFloor, slot, "FLOOR", moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // Clear replaceable tall grass/snow inside interior & doorway via vanilla progressive break
        for (int dy = bounds.dyMin() + 1; dy < bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    HomesteadLayout.CellRole role = HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v);
                    if (role != HomesteadLayout.CellRole.INTERIOR
                        && role != HomesteadLayout.CellRole.DOORWAY) continue;
                    BlockPos ip = localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(ip);
                    if (!cur.isAir() && cur.canBeReplaced() && !(cur.getBlock() instanceof DoorBlock)) {
                        if (!MovementExecutor.canMineFromEye(level, bot, ip, MovementPhysics.INTERACT_REACH)) {
                            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(ip, null),
                                false, false, false, 0.88, true, fallMit, arbiter);
                        } else {
                            moveExec.clearPathOnly();
                            moveExec.tickProgressiveMineBlock(
                                bot, level, bot.getController().getGaze(), ip, arbiter, "homestead_clear_veg", true, false
                            );
                            lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(ip, level.getGameTime());
                        }
                        return true;
                    }
                }
            }
        }

        // 2. Vanilla-Physics Storage Columns & Functional Station Placement (auto-expands envelope in-place if full!)
        // Strict phase invariant: NEVER place new containers/stations while old expansion partition walls are
        // still awaiting demolition (prevents placing chests on top of soon-to-be-removed walls!).
        if (site.pendingPartitionClear.isEmpty()) {
        // 2a. Primary OR Overflow Storage: tries Barrel first (full 1x1xH ceiling-flush column), then Chest (C-on-C up to H-1)
        boolean needStorageNow = getOwnedStoragePositions().isEmpty() || needsStorageExpansion();
        if (needStorageNow) {
            int bSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.BARREL));
            int cSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CHEST));
            int chosenSlot = -1;
            BlockPos storageSlotPos = null;
            if (bSlot >= 0) {
                storageSlotPos = solveAccessibleStationSlot(level, site, Blocks.BARREL, null, hw - 1, bd - 1);
                if (storageSlotPos != null) chosenSlot = bSlot;
            }
            if (storageSlotPos == null && cSlot >= 0) {
                storageSlotPos = solveAccessibleStationSlot(level, site, Blocks.CHEST, null, hw - 1, bd - 1);
                if (storageSlotPos != null) chosenSlot = cSlot;
            }
            if (storageSlotPos != null && chosenSlot >= 0) {
                if (placeContainerAt(bot, site, storageSlotPos, chosenSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                    return true;
                }
            } else if ((bSlot >= 0 || cSlot >= 0) && tryExpandOrRelocateForSpace(bot, "仓库空间饱和且无法原地扩建，自动搬家")) {
                return true;
            }
        }

        // 2b. Crafting Table
        if (!hasLiveStation(level, site, HomesteadLayout.StationCapability.CRAFTING)) {
            int tSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CRAFTING_TABLE));
            if (tSlot >= 0) {
                BlockPos tablePos = solveAccessibleStationSlot(level, site, Blocks.CRAFTING_TABLE, null, hw - 1, -(fd - 1));
                if (tablePos != null) {
                    if (placeSiteBlock(bot, site, tablePos, tSlot, "FUNCTIONAL", moveExec, fallMit, arbiter)) {
                        if (level.getBlockState(tablePos).getBlock() instanceof CraftingTableBlock) {
                            site.registerStation(tablePos, null, HomesteadLayout.StationCapability.CRAFTING, Blocks.CRAFTING_TABLE);
                            saveAsync();
                        }
                        return true;
                    }
                } else if (tryExpandOrRelocateForSpace(bot, "空间不足安放工作台且无法原地扩建，自动搬家")) {
                    return true;
                }
            }
        }

        // 2c. Furnace / Blast Furnace / Smoker
        if (!hasLiveStation(level, site, HomesteadLayout.StationCapability.SMELTING)) {
            int fSlot = findItemInInventory(bot.getInventory(),
                s -> s.is(Items.FURNACE) || s.is(Items.BLAST_FURNACE) || s.is(Items.SMOKER));
            if (fSlot >= 0) {
                Block fBlock = ((BlockItem) bot.getInventory().getItem(fSlot).getItem()).getBlock();
                BlockPos furnacePos = solveAccessibleStationSlot(level, site, fBlock, null, hw - 1, 0);
                if (furnacePos != null) {
                    if (placeDirectionalFunctionalAt(bot, site, furnacePos, fSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                        return true;
                    }
                } else if (tryExpandOrRelocateForSpace(bot, "空间不足安放熔炉且无法原地扩建，自动搬家")) {
                    return true;
                }
            }
        }

        // 2d. Bed (solves 2-cell + vanilla respawn dismount legality; expands or relocates if full!)
        Direction backDir = out.getOpposite();
        if (!hasLiveStation(level, site, HomesteadLayout.StationCapability.SLEEP)) {
            int bSlot = findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof BedItem);
            if (bSlot >= 0) {
                Block bedBlock = ((BedItem) bot.getInventory().getItem(bSlot).getItem()).getBlock();
                BlockPos bedFoot = solveAccessibleStationSlot(level, site, bedBlock, backDir, -(hw - 1), 0);
                if (bedFoot != null) {
                    if (placeBedAt(bot, site, bedFoot, bedFoot.relative(backDir), backDir, bSlot, moveExec, fallMit, arbiter)) {
                        return true;
                    }
                } else if (tryExpandOrRelocateForSpace(bot, "空间不足安放床铺且无法原地扩建，自动搬家")) {
                    return true;
                }
            }
        }

        // 2e. Generic Extensible Utility Workstations (Anvil, Grindstone, Stonecutter, SmithingTable, EnchantingTable, BrewingStand, etc.)
        int utilSlot = findCarriedUnplacedUtilitySlot(bot.getInventory(), site);
        if (utilSlot >= 0) {
            Block utilBlock = ((BlockItem) bot.getInventory().getItem(utilSlot).getItem()).getBlock();
            BlockPos utilPos = solveAccessibleStationSlot(level, site, utilBlock, null, 0, bd - 1);
            if (utilPos != null) {
                if (placeDirectionalFunctionalAt(bot, site, utilPos, utilSlot, out.getCounterClockWise(), moveExec, fallMit, arbiter)) {
                    return true;
                }
            } else if (tryExpandOrRelocateForSpace(bot, "空间不足安放新工作站且无法原地扩建，自动搬家")) {
                return true;
            }
        }

        // 2f. Outdoor Porch Campfire
        BlockPos campPos = localToWorld(center, out, hw, core.dyMin, core.vMin - 1);
        if (level.getBlockState(campPos).getBlock() instanceof CampfireBlock) {
            if (!site.hasStationAt(campPos)) {
                site.registerStation(campPos, null, HomesteadLayout.StationCapability.CAMPFIRE, level.getBlockState(campPos).getBlock());
                saveAsync();
            }
        } else {
            int cfSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.CAMPFIRE));
            if (cfSlot >= 0 && level.getBlockState(campPos.below()).isFaceSturdy(level, campPos.below(), Direction.UP)
                && isClearOrReplaceable(level, campPos) && isClearOrReplaceable(level, campPos.above())) {
                if (placeSiteBlock(bot, site, campPos, cfSlot, "FUNCTIONAL", moveExec, fallMit, arbiter)) {
                    if (level.getBlockState(campPos).getBlock() instanceof CampfireBlock) {
                        site.registerStation(campPos, null, HomesteadLayout.StationCapability.CAMPFIRE, Blocks.CAMPFIRE);
                        saveAsync();
                    }
                    return true;
                }
            }
        }

        if (shellOptional && countShellBlocks(bot.getInventory()) < 6) {
            return false;
        }
        } // end if (site.pendingPartitionClear.isEmpty())

        // 3. Adaptive Incremental Exterior Wall Closure across ALL rooms in the union
        for (int dy = bounds.dyMin() + 1; dy < bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    if (HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v) != HomesteadLayout.CellRole.WALL) continue;
                    BlockPos wp = localToWorld(center, out, u, dy, v);
                    BlockState cur = level.getBlockState(wp);
                    if (isDecorativeWindowCell(site, u, dy, v)) {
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

        // 4. Wooden Door at front doorway (doorU, core.dyMin..+1, core.vMin)
        BlockPos doorLower = localToWorld(center, out, doorU, core.dyMin, core.vMin);
        if (level.getBlockState(doorLower).getBlock() instanceof DoorBlock) {
            site.doorPos = new PosDto(doorLower);
        } else {
            int dSlot = findItemInInventory(bot.getInventory(),
                s -> s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof DoorBlock && !s.is(Items.IRON_DOOR));
            if (dSlot >= 0 && placeDoorAt(bot, site, doorLower, out, dSlot, moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // 5. Elevated Wall-Mounted Indoor Lighting (dy=1..2 on walls so dy=0 floor stays 100% free for beds & stations!)
        for (HomesteadLayout.RoomVolume r : site.rooms) {
            BlockPos roomMid = localToWorld(center, out, (r.uMin + r.uMax) / 2, r.dyMin, (r.vMin + r.vMax) / 2);
            if (level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, roomMid) >= 9) continue;
            int trSlot = findItemInInventory(bot.getInventory(), s -> s.is(Items.TORCH) || s.is(Items.LANTERN));
            if (trSlot < 0) break;
            BlockPos wallLightPos = findElevatedWallLightSlot(level, site, r);
            if (wallLightPos != null && placeSiteBlock(bot, site, wallLightPos, trSlot, "TORCH", moveExec, fallMit, arbiter)) {
                return true;
            }
        }

        // 6. Roof closure across the envelope
        for (int dy = bounds.dyMin(); dy <= bounds.dyMax(); dy++) {
            for (int u = bounds.uMin(); u <= bounds.uMax(); u++) {
                for (int v = bounds.vMin(); v <= bounds.vMax(); v++) {
                    if (HomesteadLayout.classifyLocalCell(site.rooms, u, dy, v) != HomesteadLayout.CellRole.ROOF) continue;
                    BlockPos rp = localToWorld(center, out, u, dy, v);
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
        }

        // 7. Zero-Exposure Partition Clearing: ONLY AFTER the new expanded outer shell is 100% sealed,
        //    carve away the old interior wall/roof top-down so the shelter merges into one spacious open hall!
        if (!site.pendingPartitionClear.isEmpty() && countMissingEnclosureBlocks(level) == 0) {
            site.pendingPartitionClear.removeIf(d -> d == null || level.getBlockState(d.toPos()).isAir());
            if (!site.pendingPartitionClear.isEmpty()) {
                site.pendingPartitionClear.sort(Comparator.comparingInt((PosDto d) -> d.y).reversed());
                final BlockPos partPos = site.pendingPartitionClear.get(0).toPos().immutable();
                if (!MovementExecutor.canMineFromEye(level, bot, partPos, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(partPos, null),
                        false, false, false, 0.88, true, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    moveExec.tickProgressiveMineBlock(
                        bot, level, bot.getController().getGaze(), partPos, arbiter, "homestead_clear_old_partition", false, true, -1, () -> {
                            pickupNearbyDropsImmediate(level, bot, partPos);
                            removePlacedRecord(site, partPos);
                            site.pendingPartitionClear.removeIf(d -> d != null && d.toPos().equals(partPos));
                            saveAsync();
                        }
                    );
                    lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(partPos, level.getGameTime());
                }
                return true;
            }
            saveAsync();
        }

        // 7b. Interior Wing Floor-Corridor Reconnection:
        // If an expanded wing has standable floor cells unreachable from the front doorway at floor level (dy == dyMin),
        // relocate ONE cheapest owned movable workstation (crafting_table first, then empty furnace) blocking the seam
        // so Step 2b/2c re-places it cleanly inside the newly opened wing and establishes a continuous interior road!
        if (site.pendingPartitionClear.isEmpty() && countMissingEnclosureBlocks(level) == 0) {
            BlockPos blocker = findOwnedCorridorBlockerToRelocate(level, site);
            if (blocker != null) {
                final BlockPos blockerPos = blocker.immutable();
                if (!MovementExecutor.canMineFromEye(level, bot, blockerPos, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(blockerPos, null),
                        false, false, false, 0.88, true, fallMit, arbiter);
                } else {
                    moveExec.clearPathOnly();
                    moveExec.tickProgressiveMineBlock(
                        bot, level, bot.getController().getGaze(), blockerPos, arbiter, "homestead_open_corridor", false, true, -1, () -> {
                            pickupNearbyDropsImmediate(level, bot, blockerPos);
                            removePlacedRecord(site, blockerPos);
                            site.stations.removeIf(sr -> sr == null || sr.occupies(blockerPos));
                            if (site.craftingTablePos != null && site.craftingTablePos.toPos().equals(blockerPos)) {
                                site.craftingTablePos = null;
                            }
                            if (site.furnacePos != null && site.furnacePos.toPos().equals(blockerPos)) {
                                site.furnacePos = null;
                            }
                            DATA.furnaceBeliefs.remove(HomesteadLayout.posKey(blockerPos));
                            saveAsync();
                            AgentTelemetryProbe.record("HOMESTEAD", "CORRIDOR_RELOCATE_STATION", 0L,
                                "freed=" + blockerPos.toShortString());
                        }
                    );
                    lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(blockerPos, level.getGameTime());
                }
                return true;
            }
        }

        return false;
    }

    /**
     * Finds a single owned, safely relocatable floor-level workstation ({@code crafting_table} or empty furnace)
     * whose removal connects doorway-unreachable interior floor cells into the main doorway floor graph {@code G_walk}.
     */
    @Nullable
    private static BlockPos findOwnedCorridorBlockerToRelocate(ServerLevel level, SiteSnapshot site) {
        HomesteadLayout.RoomVolume env = site.envelope();
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        Set<BlockPos> floorWalk = HomesteadTopology.computeFloorWalkableGraph(level, env, center, out, null, null);
        if (floorWalk.isEmpty()) return null;

        // Check whether any standable interior floor cell is currently disconnected from the front doorway!
        boolean hasDisconnectedFloor = false;
        for (int u = env.uMin + 1; u <= env.uMax - 1 && !hasDisconnectedFloor; u++) {
            for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                BlockPos fp = localToWorld(center, out, u, env.dyMin, v);
                if (!floorWalk.contains(fp) && HomesteadTopology.isVirtuallyStandable(level, fp, null, null)) {
                    hasDisconnectedFloor = true;
                    break;
                }
            }
        }
        if (!hasDisconnectedFloor) return null;

        int floorY = center.getY() + env.dyMin;
        BlockPos best = null;
        int bestPriority = Integer.MAX_VALUE;
        int bestGain = 0;

        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr == null || sr.pos == null) continue;
            BlockPos p = sr.pos.toPos();
            if (p.getY() != floorY) continue;
            if (!level.hasChunkAt(p)) continue;
            BlockState st = level.getBlockState(p);
            int prio;
            if (st.getBlock() instanceof CraftingTableBlock) {
                prio = 1;
            } else if (st.getBlock() instanceof net.minecraft.world.level.block.AbstractFurnaceBlock) {
                if (level.getBlockEntity(p) instanceof Container c) {
                    boolean empty = true;
                    for (int s = 0; s < c.getContainerSize(); s++) {
                        if (!c.getItem(s).isEmpty()) { empty = false; break; }
                    }
                    if (!empty) continue;
                }
                prio = 2;
            } else {
                continue; // Never break chests/barrels/beds for corridor carving
            }
            Set<BlockPos> afterWalk = HomesteadTopology.computeFloorWalkableGraph(
                level, env, center, out, null, Set.of(p)
            );
            int gain = afterWalk.size() - floorWalk.size();
            // Must connect >= 2 new tiles (the freed cell itself + at least 1 previously isolated wing tile!)
            if (gain >= 2 && (prio < bestPriority || (prio == bestPriority && gain > bestGain))) {
                bestPriority = prio;
                bestGain = gain;
                best = p.immutable();
            }
        }
        return best;
    }

    private static boolean hasLiveStation(ServerLevel level, SiteSnapshot site, HomesteadLayout.StationCapability cap) {
        site.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr == null || sr.pos == null || sr.capabilityEnum() != cap) continue;
            Block b = level.getBlockState(sr.pos.toPos()).getBlock();
            if (HomesteadLayout.classifyBlock(b) == cap) return true;
        }
        return false;
    }

    private static int findCarriedUnplacedUtilitySlot(Inventory inv, SiteSnapshot site) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
            HomesteadLayout.StationCapability cap = HomesteadLayout.classifyBlock(bi.getBlock());
            if (cap != HomesteadLayout.StationCapability.UTILITY && cap != HomesteadLayout.StationCapability.SMELTING) continue;
            String blockId = BuiltInRegistries.BLOCK.getKey(bi.getBlock()).getPath();
            boolean alreadyHave = false;
            for (HomesteadLayout.StationRecord sr : site.stations) {
                if (sr != null && blockId.equals(sr.blockId)) { alreadyHave = true; break; }
            }
            if (!alreadyHave) return i;
        }
        return -1;
    }

    @Nullable
    private static BlockPos findElevatedWallLightSlot(ServerLevel level, SiteSnapshot site, HomesteadLayout.RoomVolume r) {
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        int[] prefDys = {r.dyMin + 1, r.dyMin + 2};
        for (int dy : prefDys) {
            if (dy >= r.dyMax) continue;
            for (int u = r.uMin + 1; u <= r.uMax - 1; u++) {
                for (int v = r.vMin + 1; v <= r.vMax - 1; v++) {
                    if (!HomesteadLayout.isWallHuggingInterior(r, u, v)) continue;
                    Direction wallDir = HomesteadLayout.findWallTorchSupportDir(site.rooms, out, u, dy, v);
                    if (wallDir == null) continue;
                    BlockPos p = localToWorld(center, out, u, dy, v);
                    if (!isClearOrReplaceable(level, p)) continue;
                    if (!level.getBlockState(p.relative(wallDir)).isFaceSturdy(level, p.relative(wallDir), wallDir.getOpposite())) {
                        continue;
                    }
                    return p.immutable();
                }
            }
        }
        return null;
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
                // Long-Distance Relocation Invariant:
                // Build the NEW shelter FIRST (complete floor/walls/roof + at least 1 receiving storage container)
                // BEFORE migrating a single item from the old site!
                Inventory inv = bot.getInventory();
                int missingShell = countMissingEnclosureBlocks(level);
                boolean hasNewStorage = !getOwnedStoragePositions().isEmpty();
                boolean carryingStorage = findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST)) >= 0;

                if (!hasNewStorage && !carryingStorage) {
                    TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
                    carryingStorage = findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST)) >= 0;
                    if (!carryingStorage) {
                        bot.getController().getAutonomyEngine().tickSustainableWoodHarvestExternal(
                            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
                        );
                        return true;
                    }
                }
                if (missingShell > 0 && countShellBlocks(inv) < Math.min(12, missingShell)) {
                    TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot);
                    if (countShellBlocks(inv) < Math.min(12, missingShell)) {
                        bot.getController().getAutonomyEngine().tickSustainableWoodHarvestExternal(
                            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
                        );
                        return true;
                    }
                }

                boolean building = tickBuildSiteStep(bot, DATA.activeSite, moveExec, fallMit, arbiter, false);
                if (!building && countMissingEnclosureBlocks(level) == 0 && !getOwnedStoragePositions().isEmpty()) {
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

    /**
     * Unified Crash / Preemption-Resilient Atomic Container Migration Primitive:
     * Shared identically by in-place storage reorganization AND long-distance base relocation.
     *
     * <p>Enforces all 4 idempotent self-healing invariants on EVERY tick:
     * 1. Declarative persisted intent only (srcPos -> dstPos, requiredBlock) — zero volatile batch counters;
     * 2. Loaded-chunk & proximity gate (<=16m & hasChunkAt) before inspecting or judging either container;
     * 3. Full-backpack first-unload into dstPos (with automatic overflow routing to another free owned container);
     * 4. Reclaim srcPos ONLY after live WorkstationSession confirms 0 remaining items (or gracefully closes if destroyed).</p>
     */
    public synchronized boolean tickContainerMigration(
        AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (!hasPendingContainerMigration()) return false;
        ServerLevel level = bot.serverLevel();
        SiteSnapshot newSite = DATA.activeSite;
        if (newSite == null || !newSite.established) {
            DATA.activeContainerMigration = null;
            saveAsync();
            return false;
        }
        ContainerMigrationTask task = DATA.activeContainerMigration;
        BlockPos srcPos = task.srcPos.toPos();
        BlockPos dstPos = task.dstPos.toPos();
        Inventory inv = bot.getInventory();
        int freeSlots = countEmptyMainSlots(inv);

        // Step A: Decide whether we MUST visit dstPos first (either to prepare/place target container OR to unload full backpack!)
        boolean dstLoadedAndNear = level.hasChunkAt(dstPos) && bot.blockPosition().distSqr(dstPos) <= 16.0 * 16.0;
        boolean dstConfirmedReady = dstLoadedAndNear && resolveAccessibleOwnedContainer(level, dstPos) != null;

        // If backpack is nearly full (<=2 empty slots) OR target container isn't confirmed ready yet -> go to dstPos first!
        if (!dstConfirmedReady || freeSlots <= 2) {
            if (!dstLoadedAndNear) {
                BlockPos nav = findAccessibleStandPosFor(level, dstPos, bot.blockPosition());
                moveExec.tickNavigate(bot, nav != null ? nav : dstPos, 2.0, false, true, true, 0.92, true, fallMit, arbiter);
                if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) lastBuildStepMadeRealProgress = true;
                return true;
            }

            // Now within 16m & chunk loaded at dstPos: verify or prepare target storage block!
            Container dstCont = resolveAccessibleOwnedContainer(level, dstPos);
            if (dstCont == null) {
                BlockState dstState = level.getBlockState(dstPos);
                // If dstPos is blocked by a protected external block or locked above -> re-solve a fresh legal slot!
                Block preferredBlock = "chest".equals(task.blockId) ? Blocks.CHEST : Blocks.BARREL;
                BlockState aboveSt = level.getBlockState(dstPos.above());
                boolean lockedAbove = (dstState.getBlock() instanceof ChestBlock && ChestBlock.isChestBlockedAt(level, dstPos))
                    || !HomesteadLayout.canPlaceBlockAtColumn(level, dstPos, preferredBlock.defaultBlockState(), level.getBlockState(dstPos.below()), aboveSt);
                boolean blockedExternal = !dstState.isAir() && !dstState.canBeReplaced()
                    && !isOwnedBlockPos(dstPos)
                    && SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, dstPos, dstState);

                if (lockedAbove || blockedExternal) {
                    BlockPos replacement = solveAccessibleStationSlot(level, newSite, preferredBlock, null, 1, 1);
                    if (replacement == null) {
                        Block alt = (preferredBlock == Blocks.CHEST) ? Blocks.BARREL : Blocks.CHEST;
                        replacement = solveAccessibleStationSlot(level, newSite, alt, null, 1, 1);
                    }
                    if (replacement != null) {
                        task.dstPos = new PosDto(replacement);
                        saveAsync();
                        return true;
                    }
                    if (tryPlanInPlaceExpansion(bot)) {
                        return true;
                    }
                    // Cannot place target safely right now; abort cleanly without touching srcPos!
                    DATA.activeContainerMigration = null;
                    saveAsync();
                    return false;
                }

                // Clear replaceable/non-protected obstacle at dstPos first
                if (!dstState.isAir() && !dstState.canBeReplaced()) {
                    if (!MovementExecutor.canMineFromEye(level, bot, dstPos, MovementPhysics.INTERACT_REACH)) {
                        moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(dstPos, null),
                            false, true, true, 0.90, true, fallMit, arbiter);
                    } else {
                        moveExec.clearPathOnly();
                        moveExec.tickProgressiveMineBlock(bot, level, bot.getController().getGaze(), dstPos, arbiter, "migration_clear_dst", true, true);
                        lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(dstPos, level.getGameTime());
                    }
                    return true;
                }

                // Place equivalent storage block at dstPos (prefer matching blockId, fallback to other storage block)
                int placeSlot = "chest".equals(task.blockId)
                    ? findItemInInventory(inv, s -> s.is(Items.CHEST))
                    : findItemInInventory(inv, s -> s.is(Items.BARREL));
                if (placeSlot < 0) {
                    placeSlot = findItemInInventory(inv, s -> s.is(Items.BARREL) || s.is(Items.CHEST));
                }
                if (placeSlot < 0) {
                    if (!TechTreePlanner.tryQuickCraftChestOrPlanks(level, bot)) {
                        bot.getController().getAutonomyEngine().tickSustainableWoodHarvestExternal(
                            level, bot, moveExec, fallMit, bot.getController().getGaze(), arbiter
                        );
                    }
                    return true;
                }
                placeContainerAt(bot, newSite, dstPos, placeSlot, newSite.outwardDir().getCounterClockWise(), moveExec, fallMit, arbiter);
                return true;
            }

            // Target container exists & is openable! If backpack has cargo/low free slots, unload into dstPos (or overflow sibling)!
            if (freeSlots <= 2 || hasValuableSurplusWorthStoring(bot)) {
                BlockPos sinkPos = dstPos;
                HomesteadLayout.ContainerBelief dstBelief = DATA.containerBeliefs.get(HomesteadLayout.posKey(dstPos));
                if (dstBelief != null && dstBelief.freeSlots() <= 0) {
                    BlockPos overflow = selectBestDepositStoragePos(Set.of(dstPos));
                    if (overflow != null) {
                        sinkPos = overflow;
                    } else if (tryPlanInPlaceExpansion(bot)) {
                        return true;
                    }
                }
                final BlockPos activeSink = sinkPos;
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status wsSt = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(activeSink)) <= reachSq
                    ? ws.tickPacedMenuInteraction(
                        level, bot, activeSink, bot.getController().getGaze(), arbiter, "migration_unload_dst", 27,
                        () -> {
                            Container c = ws.getPacedOpsExecuted() == 0
                                ? openAndAuditOwnedStorage(bot, activeSink)
                                : resolveAccessibleOwnedContainer(level, activeSink);
                            if (c == null) return false;
                            return depositOneSurplusStackIntoOpenedStorage(bot, activeSink, c);
                        },
                        () -> {
                            Container c = resolveAccessibleOwnedContainer(level, activeSink);
                            if (c != null) finishPacedStorageDepositSession(bot, activeSink, c);
                        }
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (wsSt == WorkstationSession.Status.NEED_APPROACH) {
                    BlockPos nav = findAccessibleStandPosFor(level, activeSink, bot.blockPosition());
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(activeSink, nav),
                        false, true, true, 0.90, true, fallMit, arbiter);
                    return true;
                }
                if (wsSt == WorkstationSession.Status.IN_PROGRESS || wsSt == WorkstationSession.Status.COMPLETED) {
                    lastBuildStepMadeRealProgress = true;
                    // If still full after attempting unload into activeSink, redirect dstPos or expand!
                    if (wsSt == WorkstationSession.Status.COMPLETED && countEmptyMainSlots(inv) <= 2) {
                        BlockPos altSink = selectBestDepositStoragePos(Set.of(activeSink));
                        if (altSink != null) {
                            task.dstPos = new PosDto(altSink);
                            saveAsync();
                        } else {
                            tryPlanInPlaceExpansion(bot);
                        }
                    }
                    return true;
                }
            }
        }

        // Step B: Approach srcPos under strict Loaded-Chunk & Proximity Gate (<=16m & hasChunkAt)
        boolean srcLoadedAndNear = level.hasChunkAt(srcPos) && bot.blockPosition().distSqr(srcPos) <= 16.0 * 16.0;
        if (!srcLoadedAndNear) {
            BlockPos nav = findAccessibleStandPosFor(level, srcPos, bot.blockPosition());
            moveExec.tickNavigate(bot, nav != null ? nav : srcPos, 2.0, false, true, true, 0.92, true, fallMit, arbiter);
            if (bot.getDeltaMovement().horizontalDistanceSqr() > 0.002) lastBuildStepMadeRealProgress = true;
            return true;
        }

        // Step C: Inspect srcPos live once within visual proximity
        BlockState srcState = level.getBlockState(srcPos);
        if (!(srcState.getBlock() instanceof ChestBlock || srcState.getBlock() instanceof BarrelBlock)) {
            // External destruction while away (creeper/player): salvage any surviving drops and close cleanly!
            pickupNearbyDropsImmediate(level, bot, srcPos);
            SiteSnapshot ownerSite = task.fromOldSite ? DATA.oldSiteToMigrate : DATA.activeSite;
            if (ownerSite != null) {
                ownerSite.removeStationAt(srcPos);
                removePlacedRecord(ownerSite, srcPos);
            }
            DATA.containerBeliefs.remove(HomesteadLayout.posKey(srcPos));
            rebuildAggregateBelievedStock();
            DATA.activeContainerMigration = null;
            saveAsync();
            AgentTelemetryProbe.record("HOMESTEAD", "CONTAINER_MIGRATION_SRC_GONE", 0L, "src=" + srcPos.toShortString());
            return true;
        }

        Container srcCont = resolveAccessibleOwnedContainer(level, srcPos);
        if (srcCont == null) {
            // Chest lid temporarily blocked: NEVER fall through into Phase 3 and smash a full chest!
            BlockPos aboveLid = srcPos.above();
            BlockState aboveSt = level.getBlockState(aboveLid);
            if (!aboveSt.isAir() && !aboveSt.getCollisionShape(level, aboveLid).isEmpty()
                && CompatBridge.canEditClaim(bot, aboveLid)
                && !SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, aboveLid, aboveSt)) {
                if (MovementExecutor.canMineFromEye(level, bot, aboveLid, MovementPhysics.INTERACT_REACH)) {
                    moveExec.tickProgressiveMineBlock(bot, level, bot.getController().getGaze(), aboveLid, arbiter, "migration_unblock_lid", false, true);
                } else {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(aboveLid, null), false, true, true, 0.90, true, fallMit, arbiter);
                }
            }
            return true;
        }
        boolean hasItemsInSrc = false;
        for (int s = 0; s < srcCont.getContainerSize(); s++) {
            if (!srcCont.getItem(s).isEmpty()) {
                hasItemsInSrc = true;
                break;
            }
        }

        // Phase 2: Pull batch from srcPos via real vanilla WorkstationSession
        if (hasItemsInSrc) {
            WorkstationSession ws = bot.getController().getWorkstationSession();
            double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
            WorkstationSession.Status wsSt = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(srcPos)) <= reachSq
                ? ws.tickMenuInteraction(
                    level, bot, srcPos, bot.getController().getGaze(), arbiter, "migration_pull_src",
                    WorkstationSession.computeDwellTicks(3),
                    () -> {
                        Container c = resolveAccessibleOwnedContainer(level, srcPos);
                        if (c == null) return false;
                        for (int s = 0; s < c.getContainerSize(); s++) {
                            ItemStack st = c.getItem(s);
                            if (st.isEmpty()) continue;
                            if (countEmptyMainSlots(inv) <= 1) break;
                            ItemStack copy = st.copy();
                            if (inv.add(copy)) {
                                c.setItem(s, ItemStack.EMPTY);
                            } else {
                                c.setItem(s, copy);
                                break;
                            }
                        }
                        c.setChanged();
                        updateContainerBeliefAndAggregate(srcPos, c, snapshotContainerCounts(c));
                        return true;
                    }
                )
                : WorkstationSession.Status.NEED_APPROACH;
            if (wsSt == WorkstationSession.Status.NEED_APPROACH) {
                BlockPos nav = findAccessibleStandPosFor(level, srcPos, bot.blockPosition());
                moveExec.tickNavigate(bot, nav != null ? nav : srcPos, nav != null ? 0.45 : 1.5,
                    false, true, true, 0.92, true, fallMit, arbiter);
                return true;
            }
            if (wsSt == WorkstationSession.Status.IN_PROGRESS || wsSt == WorkstationSession.Status.COMPLETED) {
                lastBuildStepMadeRealProgress = true;
            }
            return true;
        }

        // Phase 3: srcPos is verified 100% empty -> progressively mine & reclaim the source storage block!
        if (!MovementExecutor.canMineFromEye(level, bot, srcPos, MovementPhysics.INTERACT_REACH)) {
            BlockPos nav = findAccessibleStandPosFor(level, srcPos, bot.blockPosition());
            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(srcPos, nav),
                false, true, true, 0.90, true, fallMit, arbiter);
            return true;
        }
        moveExec.clearPathOnly();
        final BlockPos reclaimSrcPos = srcPos.immutable();
        final BlockPos reclaimDstPos = dstPos.immutable();
        moveExec.tickProgressiveMineBlock(
            bot, level, bot.getController().getGaze(), reclaimSrcPos, arbiter, "migration_reclaim_src", false, true, -1, () -> {
                pickupNearbyDropsImmediate(level, bot, reclaimSrcPos);
                SiteSnapshot ownerSite = task.fromOldSite ? DATA.oldSiteToMigrate : DATA.activeSite;
                if (ownerSite != null) {
                    ownerSite.removeStationAt(reclaimSrcPos);
                    removePlacedRecord(ownerSite, reclaimSrcPos);
                }
                DATA.containerBeliefs.remove(HomesteadLayout.posKey(reclaimSrcPos));
                rebuildAggregateBelievedStock();
                DATA.activeContainerMigration = null;
                saveAsync();
                AgentTelemetryProbe.record("HOMESTEAD", "CONTAINER_MIGRATION_DONE", 0L,
                    "src=" + reclaimSrcPos.toShortString() + " dst=" + reclaimDstPos.toShortString());
            }
        );
        lastBuildStepMadeRealProgress = moveExec.hasRecentMiningAdvance(reclaimSrcPos, level.getGameTime());
        return true;
    }

    private boolean tickShuttleTransfer(
        AgentPlayer bot, ServerLevel level, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        // 1. If a persisted storage container migration is active, drive it cleanly to completion first!
        if (hasPendingContainerMigration()) {
            return tickContainerMigration(bot, moveExec, fallMit, arbiter);
        }

        SiteSnapshot oldSite = DATA.oldSiteToMigrate;
        SiteSnapshot newSite = DATA.activeSite;
        Inventory inv = bot.getInventory();
        int freeSlots = countEmptyMainSlots(inv);

        // 1b. Guard against old site being sealed behind unbreakable/prohibitive barriers during relocation!
        long nowMs = System.currentTimeMillis();
        if (oldSite != null && oldSite.anchorPos() != null && level.hasChunkAt(oldSite.anchorPos())
            && bot.blockPosition().distSqr(oldSite.anchorPos()) <= 16.0 * 16.0
            && nowMs - lastOldSiteAuditMs >= 3_000L) {
            lastOldSiteAuditMs = nowMs;
            HomesteadTopology.BreakCostEvaluator eval = HomesteadTopology.liveEvaluator(level, bot, this, true);
            HomesteadTopology.BreachPlan oldPlan = HomesteadTopology.solveEntryIntoHomestead(
                level, bot.blockPosition(), oldSite.envelope(), oldSite.anchorPos(), oldSite.outwardDir(),
                eval, LogicalRoleCatalog.findBestTerrainBlockSlot(inv) >= 0
            );
            if (oldPlan.outcome() == HomesteadTopology.BreachOutcome.SEALED_UNBREAKABLE
                || oldPlan.outcome() == HomesteadTopology.BreachOutcome.TOOL_INSUFFICIENT) {
                BridgeServer.emitActionEvent(bot, "homestead_compromised",
                    "Old homestead at " + oldSite.anchorPos().toShortString()
                        + " is sealed (" + oldPlan.outcome().name().toLowerCase()
                        + ", barrier=" + oldPlan.dominantBarrierBlockId() + "); completing relocation to new base.");
                DATA.activeContainerMigration = null;
                finishRelocation(bot);
                return false;
            }
        }

        // 2. Check if any old STORAGE station remains -> launch unified atomic ContainerMigrationTask!
        HomesteadLayout.StationRecord nextOldStorage = pickNextOldStorageRecord(level, oldSite);
        if (nextOldStorage != null && nextOldStorage.pos != null) {
            BlockPos srcPos = nextOldStorage.pos.toPos();
            BlockPos dstPos = selectBestDepositStoragePos(Set.of());
            if (dstPos == null) {
                Block prefBlock = "chest".equals(nextOldStorage.blockId) ? Blocks.CHEST : Blocks.BARREL;
                dstPos = solveAccessibleStationSlot(level, newSite, prefBlock, null, 1, 1);
            }
            if (dstPos != null) {
                startContainerMigration(srcPos, dstPos, nextOldStorage.blockId, true);
                return tickContainerMigration(bot, moveExec, fallMit, arbiter);
            }
        }

        boolean carryingTransferredStations = findItemInInventory(inv,
            s -> s.is(Items.CHEST) || s.is(Items.BARREL) || s.is(Items.FURNACE)
                || s.is(Items.CRAFTING_TABLE) || s.getItem() instanceof BedItem) >= 0;

        // 3. Deliver hauled non-storage stations / cargo to newSite when backpack is full or old stations done!
        boolean oldHasRemainingStations = hasRemainingOldStations(level, oldSite);
        if (freeSlots <= 2 || (!oldHasRemainingStations && (carryingTransferredStations || freeSlots < 26))) {
            BlockPos newCenter = newSite.anchorPos();
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(newCenter)) > 3.6) {
                moveExec.tickNavigate(bot, newCenter, 2.2, false, false, false, 0.92, true, fallMit, arbiter);
                return true;
            }
            if (tickBuildSiteStep(bot, newSite, moveExec, fallMit, arbiter, false)) {
                return true;
            }
            BlockPos sink = selectBestDepositStoragePos(Set.of());
            if (sink != null) {
                WorkstationSession ws = bot.getController().getWorkstationSession();
                double reachSq = MovementPhysics.INTERACT_REACH * MovementPhysics.INTERACT_REACH;
                WorkstationSession.Status wsSt = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(sink)) <= reachSq
                    ? ws.tickPacedMenuInteraction(
                        level, bot, sink, bot.getController().getGaze(), arbiter, "relocate_deposit_new", 27,
                        () -> {
                            Container newCont = ws.getPacedOpsExecuted() == 0
                                ? openAndAuditOwnedStorage(bot, sink)
                                : resolveAccessibleOwnedContainer(level, sink);
                            if (newCont == null) return false;
                            return depositOneSurplusStackIntoOpenedStorage(bot, sink, newCont);
                        },
                        () -> {
                            Container newCont = resolveAccessibleOwnedContainer(level, sink);
                            if (newCont != null) finishPacedStorageDepositSession(bot, sink, newCont);
                        }
                    )
                    : WorkstationSession.Status.NEED_APPROACH;
                if (wsSt == WorkstationSession.Status.NEED_APPROACH) {
                    BlockPos nav = findAccessibleStandPosFor(level, sink, bot.blockPosition());
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(sink, nav),
                        false, true, true, 0.90, true, fallMit, arbiter);
                    return true;
                }
                if (wsSt == WorkstationSession.Status.IN_PROGRESS) return true;
            }
            if (!oldHasRemainingStations) {
                DATA.relocatePhase = RelocatePhase.DISMANTLE_OLD_SHELL;
                saveAsync();
            }
            return true;
        }

        if (!oldHasRemainingStations) {
            DATA.relocatePhase = RelocatePhase.DISMANTLE_OLD_SHELL;
            saveAsync();
            return true;
        }

        // 4. Reclaim remaining non-storage old stations (furnace -> drain slots first, crafting table, bed, campfire)
        BlockPos oldTarget = pickNextOldStationPos(level, oldSite);
        if (oldTarget == null) {
            DATA.relocatePhase = RelocatePhase.DISMANTLE_OLD_SHELL;
            saveAsync();
            return true;
        }
        if (!level.hasChunkAt(oldTarget)
            || !MovementExecutor.canMineFromEye(level, bot, oldTarget, MovementPhysics.INTERACT_REACH)) {
            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(oldTarget, null),
                false, false, false, 0.92, true, fallMit, arbiter);
            return true;
        }

        BlockEntity be = level.getBlockEntity(oldTarget);
        if (be instanceof AbstractFurnaceBlockEntity fbe) {
            boolean hasItems = !fbe.getItem(0).isEmpty() || !fbe.getItem(1).isEmpty() || !fbe.getItem(2).isEmpty();
            if (hasItems) {
                WorkstationSession ws = bot.getController().getWorkstationSession();
                WorkstationSession.Status wsStatus = ws.tickMenuInteraction(
                    level, bot, oldTarget, bot.getController().getGaze(), arbiter, "relocate_empty_furnace",
                    WorkstationSession.computeDwellTicks(2),
                    () -> {
                        BlockEntity curBe = level.getBlockEntity(oldTarget);
                        if (!(curBe instanceof AbstractFurnaceBlockEntity curFbe)) return false;
                        for (int s = 0; s < 3; s++) {
                            ItemStack st = curFbe.getItem(s);
                            if (!st.isEmpty() && inv.add(st.copy())) {
                                curFbe.setItem(s, ItemStack.EMPTY);
                            }
                        }
                        curFbe.setChanged();
                        return true;
                    }
                );
                if (wsStatus == WorkstationSession.Status.NEED_APPROACH) {
                    moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(oldTarget, null),
                        false, true, true, 0.92, true, fallMit, arbiter);
                    return true;
                }
                if (wsStatus == WorkstationSession.Status.IN_PROGRESS || wsStatus == WorkstationSession.Status.COMPLETED) {
                    return true;
                }
            }
        }

        moveExec.clearPathOnly();
        final BlockPos reclaimOldPos = oldTarget.immutable();
        moveExec.tickProgressiveMineBlock(
            bot, level, bot.getController().getGaze(), reclaimOldPos, arbiter, "homestead_reclaim_station", false, true, -1, () -> {
                pickupNearbyDropsImmediate(level, bot, reclaimOldPos);
                oldSite.removeStationAt(reclaimOldPos);
                removePlacedRecord(oldSite, reclaimOldPos);
                saveAsync();
            }
        );
        return true;
    }

    @Nullable
    private static HomesteadLayout.StationRecord pickNextOldStorageRecord(ServerLevel level, SiteSnapshot old) {
        old.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : old.stations) {
            if (sr != null && sr.pos != null && sr.capabilityEnum() == HomesteadLayout.StationCapability.STORAGE) {
                BlockPos p = sr.pos.toPos();
                if (!level.hasChunkAt(p) || !level.getBlockState(p).isAir()) {
                    return sr;
                }
            }
        }
        return null;
    }

    private boolean tickDismantleOldShell(
        AgentPlayer bot, ServerLevel level, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        SiteSnapshot oldSite = DATA.oldSiteToMigrate;
        // Sort placed blocks Top-Down (highest Y first, TORCH/DOOR before WALL/FLOOR)
        oldSite.placedBlocks.removeIf(r -> level.hasChunkAt(r.pos()) && level.getBlockState(r.pos()).isAir());
        if (oldSite.placedBlocks.isEmpty()) {
            finishRelocation(bot);
            return false;
        }

        oldSite.placedBlocks.sort(Comparator
            .<PlacedBlockRecord>comparingInt(r -> "TORCH".equals(r.role) || "DOOR".equals(r.role) ? 1000 : r.y)
            .reversed());

        PlacedBlockRecord next = oldSite.placedBlocks.get(0);
        final BlockPos p = next.pos().immutable();
        if (!MovementExecutor.canMineFromEye(level, bot, p, MovementPhysics.INTERACT_REACH)) {
            moveExec.tickNavigate(bot, NavigationGoal.InteractTarget.of(p, null),
                false, false, false, 0.90, true, fallMit, arbiter);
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

        moveExec.clearPathOnly();
        moveExec.tickProgressiveMineBlock(
            bot, level, bot.getController().getGaze(), p, arbiter, "homestead_dismantle", false, true, -1, () -> {
                pickupNearbyDropsImmediate(level, bot, p);
                oldSite.placedBlocks.removeIf(r -> r.pos().equals(p));
                actionCooldownTicks = 2;
                saveAsync();
            }
        );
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
        old.ensureDefaultsAndMigrate();
        for (HomesteadLayout.StationRecord sr : old.stations) {
            if (sr != null && sr.pos != null
                && sr.capabilityEnum() != HomesteadLayout.StationCapability.STORAGE) {
                BlockPos p = sr.pos.toPos();
                if (!level.hasChunkAt(p) || !level.getBlockState(p).isAir()) {
                    return p;
                }
            }
        }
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

            // Strictly vanilla useItemOn against an adjacent solid support face (zero level.setBlock cheats!)
            boolean placed = tryVanillaPlaceViaUseItemOn(bot, level, pos, stack, false);
            if (placed) {
                bot.swing(InteractionHand.MAIN_HAND, true);
                recordSitePlacement(site, pos, block, role);
                actionCooldownTicks = 5;
                lastBuildStepMadeRealProgress = true;
            }
        });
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
            // Sneak-place via vanilla useItemOn so chests place cleanly as single chests without level.setBlock
            if (!tryVanillaPlaceViaUseItemOn(bot, level, pos, stack, true)) return;
            BlockState placedState = level.getBlockState(pos);
            if (!(placedState.getBlock() instanceof ChestBlock || placedState.getBlock() instanceof BarrelBlock)) return;
            bot.swing(InteractionHand.MAIN_HAND, true);
            site.registerStation(pos, null, HomesteadLayout.StationCapability.STORAGE, placedState.getBlock());
            DATA.containerBeliefs.put(HomesteadLayout.posKey(pos), new HomesteadLayout.ContainerBelief(Map.of(), 0, 27, System.currentTimeMillis()));
            storageOverflowDetected = false;
            recordSitePlacement(site, pos, block, "FUNCTIONAL");
            actionCooldownTicks = 6;
            lastBuildStepMadeRealProgress = true;
            AgentTelemetryProbe.record("HOMESTEAD", "PLACE_CONTAINER", 0L,
                "pos=" + pos.toShortString() + " totalStorage=" + getOwnedStoragePositions().size());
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
            if (!tryVanillaPlaceViaUseItemOn(bot, level, pos, stack, false)) return;
            bot.swing(InteractionHand.MAIN_HAND, true);
            HomesteadLayout.StationCapability cap = HomesteadLayout.classifyBlock(block);
            if (cap != null) {
                site.registerStation(pos, null, cap, block);
            }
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
        if (!ensureReachOrStepAside(bot, headPos, moveExec, fallMit, arbiter)) return true;
        ServerLevel level = bot.serverLevel();
        if (!CompatBridge.canEditClaim(bot, footPos) || !CompatBridge.canEditClaim(bot, headPos)) return false;

        // Stand on the foot-end side when possible so vanilla horizontal direction aligns bed FOOT -> HEAD cleanly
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
            recordSitePlacement(site, footPos, bedBlock, "FUNCTIONAL");
            recordSitePlacement(site, actualHead, bedBlock, "FUNCTIONAL");

            // Bind respawn via vanilla bed interaction when feasible (falls back cleanly if obstructed)
            BlockHitResult bedClick = new BlockHitResult(Vec3.atCenterOf(actualHead), Direction.UP, actualHead, false);
            bot.gameMode.useItemOn(bot, level, ItemStack.EMPTY, InteractionHand.MAIN_HAND, bedClick);
            HomeGravityField.upsert(HomeGravityField.primaryHomeDim(), "homestead", site.anchorPos(), 28.0, 1.8);
            actionCooldownTicks = 8;
            lastBuildStepMadeRealProgress = true;
            AgentTelemetryProbe.record("HOMESTEAD", "PLACE_BED_AND_BIND_SPAWN", 0L, "head=" + actualHead.toShortString());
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
        site.ensureDefaultsAndMigrate();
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
