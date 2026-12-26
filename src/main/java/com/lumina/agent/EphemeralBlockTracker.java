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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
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

    public static final class FootprintEntry {
        public String dimension;
        public int x, y, z;
        public String blockId;
        public boolean isFluidSource;
        public long placedAtMs;
        public String reason;

        public BlockPos pos() {
            return new BlockPos(x, y, z);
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

    public static void load() {
        ENTRIES.clear();
        Path f = storeFile();
        if (!Files.exists(f)) return;
        try {
            String json = Files.readString(f, StandardCharsets.UTF_8);
            Type t = new TypeToken<List<FootprintEntry>>() {}.getType();
            List<FootprintEntry> loaded = GSON.fromJson(json, t);
            if (loaded != null) {
                long now = System.currentTimeMillis();
                for (FootprintEntry e : loaded) {
                    if (e != null && now - e.placedAtMs <= MAX_AGE_MS) {
                        ENTRIES.add(e);
                        if (e.dimension != null) {
                            SELF_PLACED_INDEX.computeIfAbsent(e.dimension, k -> ConcurrentHashMap.newKeySet())
                                .add(e.pos().asLong());
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Failed loading ephemeral_blocks.json: {}", e.toString());
        }
    }

    private static void saveAsync() {
        final List<FootprintEntry> copy = new ArrayList<>(ENTRIES);
        SAVE_EXEC.execute(() -> {
            try {
                Files.createDirectories(AgentConfig.configDir());
                Files.writeString(storeFile(), GSON.toJson(copy), StandardCharsets.UTF_8);
            } catch (Exception e) {
                LOGGER.warn("[LuminaAgent] Failed saving ephemeral_blocks.json: {}", e.toString());
            }
        });
    }

    /** Defers cleanup while an active bridge/pillar/combat maneuver is still underway. */
    public static void deferCleanup(long durationMs) {
        holdCleanupUntilMs = Math.max(holdCleanupUntilMs, System.currentTimeMillis() + durationMs);
    }

    public static void recordPlacedBlock(ServerLevel level, BlockPos pos, BlockState state, String reason) {
        if (state.isAir()) return;
        String dim = level.dimension().location().toString();
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        ENTRIES.removeIf(e -> e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ() && dim.equals(e.dimension));

        FootprintEntry entry = new FootprintEntry();
        entry.dimension = dim;
        entry.x = pos.getX();
        entry.y = pos.getY();
        entry.z = pos.getZ();
        entry.blockId = id;
        entry.isFluidSource = state.getFluidState().is(FluidTags.WATER) || state.is(Blocks.POWDER_SNOW);
        entry.placedAtMs = System.currentTimeMillis();
        entry.reason = reason != null ? reason : "temp";
        ENTRIES.add(entry);
        indexSelfPlaced(dim, pos.asLong());
        while (ENTRIES.size() > 96) {
            ENTRIES.remove(0);
        }
        deferCleanup(4_000L);
        saveAsync();
    }

    /** Records permanent cave torches placed by Deepseek so they NEVER pollute Phi_anthro or trigger hidden-room alerts. */
    public static void recordSelfCaveTorch(ServerLevel level, BlockPos pos) {
        indexSelfPlaced(level.dimension().location().toString(), pos.asLong());
    }

    private static void indexSelfPlaced(String dim, long packedPos) {
        Set<Long> set = SELF_PLACED_INDEX.computeIfAbsent(dim, k -> ConcurrentHashMap.newKeySet());
        Deque<Long> fifo = SELF_PLACED_FIFO.computeIfAbsent(dim, k -> new ConcurrentLinkedDeque<>());
        if (set.add(packedPos)) {
            fifo.addLast(packedPos);
            while (set.size() > MAX_SELF_PLACED_PER_DIM) {
                Long oldest = fifo.pollFirst();
                if (oldest == null) break;
                set.remove(oldest);
            }
        }
    }

    public static boolean isSelfPlaced(ServerLevel level, BlockPos pos) {
        Set<Long> set = SELF_PLACED_INDEX.get(level.dimension().location().toString());
        return set != null && set.contains(pos.asLong());
    }

    public static void markRemoved(ServerLevel level, BlockPos pos) {
        String dim = level.dimension().location().toString();
        Set<Long> set = SELF_PLACED_INDEX.get(dim);
        if (set != null) set.remove(pos.asLong());
        boolean changed = ENTRIES.removeIf(
            e -> e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ() && dim.equals(e.dimension)
        );
        if (changed) saveAsync();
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
            if (now - e.placedAtMs > MAX_AGE_MS) {
                if (toDrop == null) toDrop = new ArrayList<>();
                toDrop.add(e);
                continue;
            }
            if (!dim.equals(e.dimension)) continue;

            BlockPos p = e.pos();
            double distSq = bot.blockPosition().distSqr(p);
            if (distSq > 40.0 * 40.0) {
                if (now - e.placedAtMs > 90_000L) {
                    if (toDrop == null) toDrop = new ArrayList<>();
                    toDrop.add(e);
                }
                continue;
            }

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

            // Never break a temporary block directly underneath our own feet if it would drop us into a deep pit!
            if (p.equals(bot.blockPosition().below())) {
                BlockPos belowTwo = p.below();
                boolean enclosedBelow = SubterraneanNavigator.isHorizontallyEnclosed(level, p)
                    || level.getBlockState(belowTwo).isAir();
                if (enclosedBelow) {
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

        // Sort strictly Top-Down (highest Y first), then LIFO (newest first) so pillars dismantle from top to ground!
        candidates.sort(Comparator.<FootprintEntry>comparingInt(a -> a.y).reversed()
            .thenComparing(Comparator.comparingLong((FootprintEntry a) -> a.placedAtMs).reversed()));
        return candidates.get(0);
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
