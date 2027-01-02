package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Non-Omniscient Exposed-Surface Block Scanner (v2.1 — Zero-Raycast Cache-Only):
 * - Completely abolishes underground X-Ray scanning of sealed ores, caves, and hidden player chests!
 * - Strictly queries SubjectiveWorldView's observed voxel/sector cache and O(1) column open-sky heightmap
 *   with reusable MutableBlockPos (zero per-voxel level.clip() raycasts, zero per-voxel BlockPos allocation).
 */
public final class BlockScanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final long SLOW_SCAN_WARN_MS = 20L;

    private BlockScanner() {}

    public static JsonObject findBlocksByType(
        ServerLevel level, BlockPos center, String query, int radius, int maxResults
    ) {
        return findBlocksByType(level, null, center, query, radius, maxResults);
    }

    public static JsonObject findBlocksByType(
        ServerLevel level, @Nullable AgentPlayer bot, BlockPos center, String query, int radius, int maxResults
    ) {
        int r = Math.max(2, Math.min(radius, 20));
        int cap = Math.max(1, Math.min(maxResults, 12));
        String needle = query == null ? "" : query.trim().toLowerCase().replace("minecraft:", "");
        SubjectiveWorldView wv = bot != null ? bot.getController().getWorldView() : null;
        if (level == null || bot == null || wv == null) {
            // Fail-closed non-omniscience: NEVER silently degrade to raw level.getBlockState() when SubjectiveWorldView is absent!
            JsonObject empty = new JsonObject();
            empty.addProperty("query", needle);
            empty.addProperty("radius", r);
            empty.addProperty("exposedOnly", true);
            empty.addProperty("totalFound", 0);
            empty.addProperty("truncated", false);
            empty.add("blocks", new JsonArray());
            return empty;
        }

        long t0 = System.nanoTime();
        List<BlockPos> matches = new ArrayList<>();
        int totalFound = 0;
        int minDy = -Math.min(r, 8);
        int maxDy = Math.min(r, 8);
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        IdentityHashMap<Block, Boolean> matchCache = new IdentityHashMap<>(32);

        for (int dx = -r; dx <= r; dx++) {
            int wx = cx + dx;
            for (int dz = -r; dz <= r; dz++) {
                int wz = cz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int colSkyY = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                for (int dy = minDy; dy <= maxDy; dy++) {
                    int wy = cy + dy;
                    // Anti-X-Ray Gate 1 (O(1), zero raycast, zero allocation): observed voxel/sector or open-sky column!
                    if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;

                    mp.set(wx, wy, wz);
                    BlockState st = wv.getBelievedState(level, mp);
                    if (st.isAir()) continue;

                    Block blk = st.getBlock();
                    Boolean isMatch = matchCache.get(blk);
                    if (isMatch == null) {
                        String path = BuiltInRegistries.BLOCK.getKey(blk).getPath();
                        isMatch = path.equals(needle) || path.contains(needle);
                        matchCache.put(blk, isMatch);
                    }
                    if (!isMatch) continue;

                    // Anti-X-Ray Gate 2 (only run on matching blocks): must be an exposed cavity/surface block!
                    if (!isExposedSurfaceMutable(level, wv, mp, nb)) continue;

                    totalFound++;
                    matches.add(mp.immutable());
                }
            }
        }

        matches.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
        boolean truncated = matches.size() > cap;
        int limit = Math.min(matches.size(), cap);

        JsonArray arr = new JsonArray();
        for (int i = 0; i < limit; i++) {
            BlockPos p = matches.get(i);
            BlockState believed = wv.getBelievedState(level, p);
            MovementPhysics.MiningOption mineOpt = MovementPhysics.evaluateBestMiningTool(bot, level, p, believed);
            boolean canHarvest = MovementPhysics.canSafelyBreakWithoutDestroyingOre(believed, mineOpt);
            JsonObject o = new JsonObject();
            o.addProperty("block", BuiltInRegistries.BLOCK.getKey(believed.getBlock()).getPath());
            o.addProperty("x", p.getX());
            o.addProperty("y", p.getY());
            o.addProperty("z", p.getZ());
            o.addProperty("dist", Math.round(Math.sqrt(p.distSqr(center)) * 10.0) / 10.0);
            o.addProperty("canHarvest", canHarvest);
            if (!canHarvest) {
                o.addProperty("needsBetterTool", true);
            }
            arr.add(o);
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        if (elapsedMs >= SLOW_SCAN_WARN_MS) {
            LOGGER.warn("[LuminaAgent][Perf] BlockScanner.findBlocksByType(query={}, r={}) took {}ms (found={})",
                needle, r, elapsedMs, totalFound);
        }

        JsonObject res = new JsonObject();
        res.addProperty("query", needle);
        res.addProperty("radius", r);
        res.addProperty("exposedOnly", true);
        res.addProperty("totalFound", totalFound);
        res.addProperty("truncated", truncated);
        res.add("blocks", arr);
        return res;
    }

    public static JsonObject scanSurfaceArea(ServerLevel level, BlockPos center, int radius) {
        return scanSurfaceArea(level, null, center, radius);
    }

    public static JsonObject scanSurfaceArea(ServerLevel level, @Nullable AgentPlayer bot, int radius) {
        return scanSurfaceArea(level, bot, bot != null ? bot.blockPosition() : BlockPos.ZERO, radius);
    }

    public static JsonObject scanSurfaceArea(
        ServerLevel level, @Nullable AgentPlayer bot, BlockPos center, int radius
    ) {
        int r = Math.max(2, Math.min(radius, 10));
        SubjectiveWorldView wv = bot != null ? bot.getController().getWorldView() : null;
        if (level == null || bot == null || wv == null) {
            JsonObject empty = new JsonObject();
            empty.addProperty("radius", r);
            empty.addProperty("surfaceTypes", 0);
            empty.addProperty("truncated", false);
            empty.add("surface", new JsonArray());
            return empty;
        }

        long t0 = System.nanoTime();
        Map<String, Integer> counts = new HashMap<>();
        Map<String, BlockPos> nearest = new HashMap<>();
        IdentityHashMap<Block, String> nameCache = new IdentityHashMap<>(32);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        for (int dx = -r; dx <= r; dx++) {
            int wx = cx + dx;
            for (int dz = -r; dz <= r; dz++) {
                int wz = cz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int colSkyY = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                for (int dy = -4; dy <= 5; dy++) {
                    int wy = cy + dy;
                    if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;

                    mp.set(wx, wy, wz);
                    BlockState st = wv.getBelievedState(level, mp);
                    if (st.isAir()) continue;
                    if (!isExposedSurfaceMutable(level, wv, mp, nb)) continue;

                    Block blk = st.getBlock();
                    String name = nameCache.get(blk);
                    if (name == null) {
                        name = BuiltInRegistries.BLOCK.getKey(blk).getPath();
                        nameCache.put(blk, name);
                    }
                    counts.merge(name, 1, Integer::sum);
                    BlockPos prev = nearest.get(name);
                    if (prev == null || mp.distSqr(center) < prev.distSqr(center)) {
                        nearest.put(name, mp.immutable());
                    }
                }
            }
        }

        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));

        int cap = Math.min(sorted.size(), 18);
        JsonArray arr = new JsonArray();
        for (int i = 0; i < cap; i++) {
            String name = sorted.get(i).getKey();
            int count = sorted.get(i).getValue();
            BlockPos np = nearest.get(name);
            JsonObject o = new JsonObject();
            o.addProperty("block", name);
            o.addProperty("count", count);
            if (np != null) {
                o.addProperty("nearestX", np.getX());
                o.addProperty("nearestY", np.getY());
                o.addProperty("nearestZ", np.getZ());
            }
            arr.add(o);
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        if (elapsedMs >= SLOW_SCAN_WARN_MS) {
            LOGGER.warn("[LuminaAgent][Perf] BlockScanner.scanSurfaceArea(r={}) took {}ms (types={})",
                r, elapsedMs, counts.size());
        }

        JsonObject res = new JsonObject();
        res.addProperty("radius", r);
        res.addProperty("surfaceTypes", counts.size());
        res.addProperty("truncated", sorted.size() > cap);
        res.add("surface", arr);
        return res;
    }

    public static BlockPos findNearestPortal(ServerLevel level, BlockPos center, int radius) {
        return findNearestPortal(level, null, center, radius);
    }

    public static BlockPos findNearestPortal(ServerLevel level, @Nullable AgentPlayer bot, BlockPos center, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        int r = Math.max(4, Math.min(radius, 24));
        SubjectiveWorldView wv = bot != null ? bot.getController().getWorldView() : null;
        if (level == null || bot == null || wv == null) {
            return null;
        }
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        for (int dx = -r; dx <= r; dx++) {
            int wx = cx + dx;
            for (int dz = -r; dz <= r; dz++) {
                int wz = cz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int colSkyY = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                for (int dy = -6; dy <= 6; dy++) {
                    int wy = cy + dy;
                    if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;

                    mp.set(wx, wy, wz);
                    BlockState st = wv.getBelievedState(level, mp);
                    if (!st.is(Blocks.NETHER_PORTAL) && !st.is(Blocks.END_PORTAL)) continue;
                    if (!isExposedSurfaceMutable(level, wv, mp, nb)) continue;

                    double d = mp.distSqr(center);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = mp.immutable();
                    }
                }
            }
        }
        return best;
    }

    public static boolean isExposedSurface(ServerLevel level, BlockPos pos) {
        return false; // Fail-closed without SubjectiveWorldView
    }

    public static boolean isExposedSurface(ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos) {
        if (wv == null || level == null || pos == null) return false;
        return isExposedSurfaceMutable(level, wv, pos, new BlockPos.MutableBlockPos());
    }

    private static final Direction[] DIRS = Direction.values();

    private static boolean isExposedSurfaceMutable(
        ServerLevel level, SubjectiveWorldView wv, BlockPos pos, BlockPos.MutableBlockPos nb
    ) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        for (Direction d : DIRS) {
            nb.set(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
            BlockState adj = wv.getBelievedState(level, nb);
            if (adj.isAir() || adj.is(Blocks.WATER) || !adj.canOcclude()) {
                return true;
            }
        }
        return false;
    }
}
