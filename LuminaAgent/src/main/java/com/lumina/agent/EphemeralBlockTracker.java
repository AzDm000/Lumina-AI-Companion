package com.lumina.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Persistent Leave-No-Trace Footprint Ledger (EphemeralBlockTracker):
 * Records temporary blocks & fluids placed autonomously during PvP, pillaring, bridging, MLG, or unstucking
 * (distinct from explicit player construction orders), and drives Top-Down LIFO post-combat/idle cleanup.
 * Saved asynchronously to ephemeral_blocks.json so 0-token sleep or restarts never orphan pillars/cobwebs.
 */
public final class EphemeralBlockTracker {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long MAX_AGE_MS = 25 * 60 * 1000L; // 25 min safety expiry
    private static final ExecutorService SAVE_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LuminaAgent-EphemeralSave");
        t.setDaemon(true);
        return t;
    });

    public enum ReclaimClass {
        TERRAIN,
        WORKSTATION
    }

    public static final class FootprintEntry {
        public String dimension;
        public int x, y, z;
        public String blockId;
        public boolean isFluidSource;
        public long placedAtMs;
        public String reason;
        /** RAII owning scope identifier (e.g. "project:craft_iron_chestplate:4" or "maneuver"). */
        public String ownerScope = "maneuver";
        /** False while an owning project scope is active; set true automatically on scope exit (destructor trigger). */
        public boolean scopeReleased = true;
        /** Resource value class governing recall distance and destructor ordering. */
        public String reclaimClass = ReclaimClass.TERRAIN.name();
        /** Transient per-entry retry backoff when a footprint is temporarily occluded/unreachable. */
        public transient long retryAfterMs = 0L;

        public BlockPos pos() {
            return new BlockPos(x, y, z);
        }

        public boolean isWorkstation() {
            return ReclaimClass.WORKSTATION.name().equals(reclaimClass);
        }

        public boolean isFurnace() {
            return "furnace".equals(blockId) || "blast_furnace".equals(blockId) || "smoker".equals(blockId);
        }
    }

    private static final List<FootprintEntry> ENTRIES = new CopyOnWriteArrayList<>();
    /** Fast O(1) lookup of all blocks placed by Deepseek (both ephemeral steps/pillars and permanent cave torches). */
    private static final Map<String, Set<Long>> SELF_PLACED_INDEX = new ConcurrentHashMap<>();
    private static final Map<String, Deque<Long>> SELF_PLACED_FIFO = new ConcurrentHashMap<>();
    private static final int MAX_SELF_PLACED_PER_DIM = 512;
    // Short cooldown map to prevent oscillate-placing & immediately tearing down an active bridge underfoot
    private static volatile long holdCleanupUntilMs = 0L;

    private EphemeralBlockTracker() {}

    private static Path storeFile() {
        return AgentConfig.configDir().resolve("ephemeral_blocks.json");
    }

    private static Path selfPlacedStoreFile() {
        return AgentConfig.configDir().resolve("self_placed_blocks.json");
    }

    public static void load() {
        loadFromFiles(storeFile(), selfPlacedStoreFile(), System.currentTimeMillis());
    }

    /**
     * Decoupled persistence loader:
     * 1) Restores permanent self-placed block identity ({@code self_placed_blocks.json}, LRU 512/dim, NEVER expired
     *    by {@code MAX_AGE_MS}) so overnight cave torches, pillars, and field furnaces are never misclassified as
     *    foreign player builds ({@code Phi_anthro >= 0.42}).
     * 2) Restores active RAII cleanup footprints ({@code ephemeral_blocks.json}, expired after {@code MAX_AGE_MS})
     *    while preserving any legacy footprint's self-placed identity even after cleanup expiry.
     */
    static void loadFromFiles(Path ephemeralPath, Path selfPlacedPath, long nowMs) {
        ENTRIES.clear();
        SELF_PLACED_INDEX.clear();
        SELF_PLACED_FIFO.clear();

        if (selfPlacedPath != null && Files.exists(selfPlacedPath)) {
            try {
                String json = Files.readString(selfPlacedPath, StandardCharsets.UTF_8);
                Type t = new TypeToken<Map<String, List<Long>>>() {}.getType();
                Map<String, List<Long>> loadedSelf = GSON.fromJson(json, t);
                if (loadedSelf != null) {
                    for (var entry : loadedSelf.entrySet()) {
                        String dim = entry.getKey();
                        List<Long> packedList = entry.getValue();
                        if (dim == null || packedList == null) continue;
                        for (Long packed : packedList) {
                            if (packed != null) indexSelfPlaced(dim, packed);
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("[LuminaAgent] Failed loading self_placed_blocks.json: {}", e.toString());
            }
        }

        if (ephemeralPath != null && Files.exists(ephemeralPath)) {
            try {
                String json = Files.readString(ephemeralPath, StandardCharsets.UTF_8);
                Type t = new TypeToken<List<FootprintEntry>>() {}.getType();
                List<FootprintEntry> loaded = GSON.fromJson(json, t);
                if (loaded != null) {
                    for (FootprintEntry e : loaded) {
                        if (e == null) continue;
                        if (e.dimension != null) {
                            // Preserve self-placed identity even if RAII cleanup window expired overnight!
                            indexSelfPlaced(e.dimension, e.pos().asLong());
                        }
                        if (nowMs - e.placedAtMs <= MAX_AGE_MS) {
                            ENTRIES.add(e);
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("[LuminaAgent] Failed loading ephemeral_blocks.json: {}", e.toString());
            }
        }
    }

    private static void saveAsync() {
        final List<FootprintEntry> copy = new ArrayList<>(ENTRIES);
        final Map<String, List<Long>> selfCopy = snapshotSelfPlacedMap();
        SAVE_EXEC.execute(() -> writeFilesAtomic(storeFile(), copy, selfPlacedStoreFile(), selfCopy));
    }

    static void saveToFilesSync(Path ephemeralPath, Path selfPlacedPath) {
        writeFilesAtomic(ephemeralPath, new ArrayList<>(ENTRIES), selfPlacedPath, snapshotSelfPlacedMap());
    }

    private static Map<String, List<Long>> snapshotSelfPlacedMap() {
        Map<String, List<Long>> out = new LinkedHashMap<>();
        for (var e : SELF_PLACED_FIFO.entrySet()) {
            List<Long> list = new ArrayList<>(e.getValue());
            if (!list.isEmpty()) out.put(e.getKey(), list);
        }
        return out;
    }

    private static void writeFilesAtomic(
        @Nullable Path ephemeralPath, List<FootprintEntry> entriesCopy,
        @Nullable Path selfPlacedPath, Map<String, List<Long>> selfCopy
    ) {
        if (ephemeralPath != null) {
            writeJsonAtomic(ephemeralPath, GSON.toJson(entriesCopy), "ephemeral_blocks.json");
        }
        if (selfPlacedPath != null) {
            writeJsonAtomic(selfPlacedPath, GSON.toJson(selfCopy), "self_placed_blocks.json");
        }
    }

    private static void writeJsonAtomic(Path target, String json, String label) {
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Failed saving {}: {}", label, e.toString());
        }
    }

    /** Defers cleanup while an active bridge/pillar/combat maneuver is still underway. */
    public static void deferCleanup(long durationMs) {
        holdCleanupUntilMs = Math.max(holdCleanupUntilMs, System.currentTimeMillis() + durationMs);
    }

    public static void recordPlacedBlock(ServerLevel level, BlockPos pos, BlockState state, String reason) {
        recordPlacedBlock(level, pos, state, reason, "maneuver", ReclaimClass.TERRAIN);
    }

    /**
     * RAII Scoped Resource Registration:
     * Associates a temporary placed block with an {@code ownerScope}. Project-owned scopes hold the block live
     * ({@code scopeReleased = false}) until {@link #releaseScope(String)} is invoked on project completion/abort,
     * guaranteeing automatic polymorphic teardown (drain-before-break for furnaces/containers) without timers.
     */
    public static void recordPlacedBlock(
        ServerLevel level, BlockPos pos, BlockState state, String reason,
        @Nullable String ownerScope, ReclaimClass reclaimClass
    ) {
        if (state.isAir()) return;
        String dim = level.dimension().location().toString();
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        boolean isFluid = state.getFluidState().is(FluidTags.WATER) || state.is(Blocks.POWDER_SNOW);
        recordEntryInternal(dim, pos, id, isFluid, reason, ownerScope, reclaimClass);
        saveAsync();
    }

    static void recordEntryInternal(
        String dim, BlockPos pos, String blockId, boolean isFluidSource, String reason,
        @Nullable String ownerScope, ReclaimClass reclaimClass
    ) {
        ENTRIES.removeIf(e -> e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ() && dim.equals(e.dimension));

        String scope = (ownerScope == null || ownerScope.isBlank()) ? "maneuver" : ownerScope;
        boolean releasedNow = "maneuver".equals(scope);

        FootprintEntry entry = new FootprintEntry();
        entry.dimension = dim;
        entry.x = pos.getX();
        entry.y = pos.getY();
        entry.z = pos.getZ();
        entry.blockId = blockId;
        entry.isFluidSource = isFluidSource;
        entry.placedAtMs = System.currentTimeMillis();
        entry.reason = reason != null ? reason : "temp";
        entry.ownerScope = scope;
        entry.scopeReleased = releasedNow;
        entry.reclaimClass = (reclaimClass != null ? reclaimClass : ReclaimClass.TERRAIN).name();
        ENTRIES.add(entry);
        indexSelfPlaced(dim, pos.asLong());
        while (ENTRIES.size() > 96) {
            ENTRIES.remove(0);
        }
        if (releasedNow) {
            deferCleanup(4_000L);
        }
    }

    /**
     * RAII Scope Destructor Trigger:
     * Releases all ephemeral resources acquired by {@code ownerScope} so the polymorphic destructor
     * drains and reclaims them cleanly once the owning project finishes or aborts.
     */
    public static int releaseScope(@Nullable String ownerScope) {
        if (ownerScope == null || ownerScope.isBlank()) return 0;
        int released = 0;
        for (FootprintEntry e : ENTRIES) {
            if (ownerScope.equals(e.ownerScope) && !e.scopeReleased) {
                e.scopeReleased = true;
                released++;
            }
        }
        if (released > 0) {
            // Allow immediate workstation teardown once its owning project explicitly exits
            holdCleanupUntilMs = Math.min(holdCleanupUntilMs, System.currentTimeMillis());
            saveAsync();
        }
        return released;
    }

    static void clearForTest() {
        ENTRIES.clear();
        SELF_PLACED_INDEX.clear();
        SELF_PLACED_FIFO.clear();
        holdCleanupUntilMs = 0L;
    }

    static List<FootprintEntry> snapshotEntriesForTest() {
        return new ArrayList<>(ENTRIES);
    }

    private static boolean indexSelfPlaced(String dim, long packedPos) {
        Set<Long> set = SELF_PLACED_INDEX.computeIfAbsent(dim, k -> ConcurrentHashMap.newKeySet());
        Deque<Long> fifo = SELF_PLACED_FIFO.computeIfAbsent(dim, k -> new ConcurrentLinkedDeque<>());
        if (set.add(packedPos)) {
            fifo.addLast(packedPos);
            while (set.size() > MAX_SELF_PLACED_PER_DIM) {
                Long oldest = fifo.pollFirst();
                if (oldest == null) break;
                set.remove(oldest);
            }
            return true;
        }
        return false;
    }

    /**
     * Records a permanent self-placed block (e.g. cave torches) in the persistent identity ledger WITHOUT
     * scheduling RAII teardown, preventing next-day false foreign-build detection ({@code Phi_anthro}).
     */
    public static void markSelfPlaced(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return;
        if (indexSelfPlaced(level.dimension().location().toString(), pos.asLong())) {
            saveAsync();
        }
    }

    static boolean markSelfPlacedRaw(String dim, BlockPos pos) {
        return dim != null && pos != null && indexSelfPlaced(dim, pos.asLong());
    }

    static boolean isSelfPlacedRaw(String dim, BlockPos pos) {
        if (dim == null || pos == null) return false;
        Set<Long> set = SELF_PLACED_INDEX.get(dim);
        return set != null && set.contains(pos.asLong());
    }

    public static boolean isSelfPlaced(ServerLevel level, BlockPos pos) {
        Set<Long> set = SELF_PLACED_INDEX.get(level.dimension().location().toString());
        return set != null && set.contains(pos.asLong());
    }

    public static void markRemoved(ServerLevel level, BlockPos pos) {
        String dim = level.dimension().location().toString();
        long packed = pos.asLong();
        Set<Long> set = SELF_PLACED_INDEX.get(dim);
        boolean selfRemoved = set != null && set.remove(packed);
        if (selfRemoved) {
            Deque<Long> fifo = SELF_PLACED_FIFO.get(dim);
            if (fifo != null) fifo.remove(packed);
        }
        boolean entryRemoved = ENTRIES.removeIf(
            e -> e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ() && dim.equals(e.dimension)
        );
        if (selfRemoved || entryRemoved) saveAsync();
    }

    /** Temporarily defers a stuck/occluded cleanup footprint without erasing it from tracking. */
    public static void deferEntry(ServerLevel level, BlockPos pos, long durationMs) {
        String dim = level.dimension().location().toString();
        long until = System.currentTimeMillis() + Math.max(5_000L, durationMs);
        for (FootprintEntry e : ENTRIES) {
            if (e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ() && dim.equals(e.dimension)) {
                e.retryAfterMs = Math.max(e.retryAfterMs, until);
            }
        }
    }

    public static boolean isEmpty() {
        return ENTRIES.isEmpty();
    }

    /**
     * Selects the next safe Top-Down / LIFO temporary block to reclaim when out of combat & idle.
     * Automatically prunes entries that vanished, expired, are too far (>40m), or had player blocks built on top.
     */
    @Nullable
    public static FootprintEntry selectNextCleanupTarget(AgentPlayer bot) {
        if (ENTRIES.isEmpty()) return null;
        long now = System.currentTimeMillis();
        if (now < holdCleanupUntilMs) return null;

        ServerLevel level = bot.serverLevel();
        String dim = level.dimension().location().toString();
        List<FootprintEntry> toDrop = null;
        List<FootprintEntry> candidates = new ArrayList<>();

        for (FootprintEntry e : ENTRIES) {
            // Never tear down a scoped resource while its owning project is still active!
            if (!e.scopeReleased) continue;
            if (now < e.retryAfterMs) continue;
            if (now - e.placedAtMs > MAX_AGE_MS) {
                if (toDrop == null) toDrop = new ArrayList<>();
                toDrop.add(e);
                continue;
            }
            if (!dim.equals(e.dimension)) continue;

            BlockPos p = e.pos();
            double maxRecallDist = e.isWorkstation() ? 56.0 : 40.0;
            double distSq = bot.blockPosition().distSqr(p);
            if (distSq > maxRecallDist * maxRecallDist) {
                if (!e.isWorkstation() && now - e.placedAtMs > 90_000L) {
                    if (toDrop == null) toDrop = new ArrayList<>();
                    toDrop.add(e);
                }
                continue;
            }

            // Loaded-Chunk Gate: never inspect or falsely drop an entry in an unloaded chunk!
            if (!level.hasChunkAt(p)) continue;

            BlockState cur = level.getBlockState(p);
            String curId = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).getPath();
            boolean stillPresent = e.isFluidSource
                ? (cur.getFluidState().isSource() || cur.is(Blocks.POWDER_SNOW))
                : (!cur.isAir() && curId.equals(e.blockId));

            if (!stillPresent) {
                if (toDrop == null) toDrop = new ArrayList<>();
                toDrop.add(e);
                continue;
            }

            // Never select an unscoopable fluid source if carrying zero empty buckets (defer cleanly, NEVER erase!).
            if (e.isFluidSource && !hasAnyEmptyBucket(bot)) {
                continue;
            }

            // Never break a temporary block directly underneath our own feet if it would drop us into a pit!
            if (p.equals(bot.blockPosition().below())) {
                if (isUnsafeDropBelow(level, p)) {
                    continue;
                }
            }

            // Never break a temporary block if a player subsequently built a non-ephemeral block on top of it!
            BlockPos above = p.above();
            BlockState aboveState = level.getBlockState(above);
            if (!aboveState.isAir() && !isTrackedAt(dim, above)) {
                if (toDrop == null) toDrop = new ArrayList<>();
                toDrop.add(e);
                continue;
            }

            candidates.add(e);
        }

        if (toDrop != null && !toDrop.isEmpty()) {
            ENTRIES.removeAll(toDrop);
            saveAsync();
        }
        if (candidates.isEmpty()) return null;

        // Reclaim released WORKSTATION resources first (field furnaces before crafting tables so smelted iron
        // is drained & recovered immediately!), then Top-Down (highest Y first) LIFO for terrain pillars/bridges!
        candidates.sort(Comparator.<FootprintEntry, Boolean>comparing(FootprintEntry::isFurnace).reversed()
            .thenComparing(Comparator.<FootprintEntry, Boolean>comparing(FootprintEntry::isWorkstation).reversed())
            .thenComparing(Comparator.<FootprintEntry>comparingInt(a -> a.y).reversed())
            .thenComparing(Comparator.comparingLong((FootprintEntry a) -> a.placedAtMs).reversed()));
        return candidates.get(0);
    }

    /**
     * Episodic Recall of self-placed field workstations (furnaces, crafting tables) still physically present
     * in loaded chunks within {@code maxDist} of {@code origin}. Zero X-Ray: only returns blocks the bot placed herself.
     */
    public static List<FootprintEntry> listTrackedWorkstations(ServerLevel level, BlockPos origin, double maxDist) {
        if (level == null || origin == null || ENTRIES.isEmpty()) return List.of();
        String dim = level.dimension().location().toString();
        double maxDistSq = maxDist * maxDist;
        List<FootprintEntry> out = new ArrayList<>();
        for (FootprintEntry e : ENTRIES) {
            if (!e.isWorkstation() || !dim.equals(e.dimension)) continue;
            BlockPos p = e.pos();
            if (origin.distSqr(p) > maxDistSq) continue;
            if (!level.hasChunkAt(p)) continue;
            BlockState cur = level.getBlockState(p);
            if (cur.isAir()) continue;
            String curId = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).getPath();
            if (!curId.equals(e.blockId)) continue;
            out.add(e);
        }
        return out;
    }

    private static boolean isUnsafeDropBelow(ServerLevel level, BlockPos footBlock) {
        BlockPos below = footBlock.below();
        if (level.getBlockState(below).getCollisionShape(level, below).isEmpty()) {
            return true;
        }
        // Check if stepping out from footBlock level is boxed in on all 4 sides
        int blockedSides = 0;
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockPos adj = footBlock.relative(d);
            if (!level.getBlockState(adj).getCollisionShape(level, adj).isEmpty()
                && !level.getBlockState(adj.above()).getCollisionShape(level, adj.above()).isEmpty()) {
                blockedSides++;
            }
        }
        return blockedSides >= 4;
    }

    private static boolean hasAnyEmptyBucket(AgentPlayer bot) {
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).is(net.minecraft.world.item.Items.BUCKET)) return true;
        }
        return false;
    }

    public static boolean isTrackedAt(String dim, BlockPos pos) {
        for (FootprintEntry e : ENTRIES) {
            if (e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ() && dim.equals(e.dimension)) {
                return true;
            }
        }
        return false;
    }
}
