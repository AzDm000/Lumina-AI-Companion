package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Non-Omniscient Exposed-Surface Block Scanner (v2.0):
 * - Completely abolishes underground X-Ray scanning of sealed ores, caves, and hidden player chests!
 * - Only returns blocks that are BOTH exposed on an air/water cavity surface AND inside SubjectiveWorldView's
 *   observed/open-sky region (or directly within visual line-of-sight).
 */
public final class BlockScanner {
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
        if (bot == null || wv == null) {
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

        List<BlockPos> matches = new ArrayList<>();
        int totalFound = 0;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -Math.min(r, 8); dy <= Math.min(r, 8); dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    // Anti-X-Ray Gate 1 (MUST run BEFORE reading real level state!): observed sector, open sky, or LOS!
                    if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                        && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                        continue;
                    }
                    // Anti-X-Ray Gate 2: Must be an exposed surface block using believed subjective state!
                    if (!isExposedSurface(level, wv, p)) continue;

                    BlockState st = wv.getBelievedState(level, p);
                    if (st.isAir()) continue;
                    String path = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    if (path.equals(needle) || path.contains(needle)) {
                        totalFound++;
                        matches.add(p.immutable());
                    }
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
            JsonObject o = new JsonObject();
            o.addProperty("block", BuiltInRegistries.BLOCK.getKey(believed.getBlock()).getPath());
            o.addProperty("x", p.getX());
            o.addProperty("y", p.getY());
            o.addProperty("z", p.getZ());
            o.addProperty("dist", Math.round(Math.sqrt(p.distSqr(center)) * 10.0) / 10.0);
            arr.add(o);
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
        if (bot == null || wv == null) {
            JsonObject empty = new JsonObject();
            empty.addProperty("radius", r);
            empty.addProperty("surfaceTypes", 0);
            empty.addProperty("truncated", false);
            empty.add("surface", new JsonArray());
            return empty;
        }
        Map<String, Integer> counts = new HashMap<>();
        Map<String, BlockPos> nearest = new HashMap<>();

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -4; dy <= 5; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())) continue;
                    if (!isExposedSurface(level, wv, p)) continue;

                    BlockState st = wv.getBelievedState(level, p);
                    if (st.isAir()) continue;

                    String name = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    counts.merge(name, 1, Integer::sum);
                    BlockPos prev = nearest.get(name);
                    if (prev == null || p.distSqr(center) < prev.distSqr(center)) {
                        nearest.put(name, p.immutable());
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
        int r = Math.max(4, Math.min(radius, 32));
        SubjectiveWorldView wv = bot != null ? bot.getController().getWorldView() : null;
        if (bot == null || wv == null) {
            return null;
        }
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -8; dy <= 8; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                        && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                        continue;
                    }
                    if (!isExposedSurface(level, wv, p)) continue;
                    BlockState st = wv.getBelievedState(level, p);
                    if (st.is(Blocks.NETHER_PORTAL) || st.is(Blocks.END_PORTAL)) {
                        double d = p.distSqr(center);
                        if (d < bestDistSq) {
                            bestDistSq = d;
                            best = p.immutable();
                        }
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
        for (Direction d : Direction.values()) {
            BlockPos nb = pos.relative(d);
            BlockState adj = wv.getBelievedState(level, nb);
            if (adj.isAir() || adj.is(Blocks.WATER) || !adj.canOcclude()) {
                return true;
            }
        }
        return false;
    }
}
