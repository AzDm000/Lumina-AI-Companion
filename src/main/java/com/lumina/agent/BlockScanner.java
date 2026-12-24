package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded, token-efficient block perception with two explicit modes:
 * 1. findBlocksByType: active search by block name/keyword with hard result truncation.
 * 2. scanSurfaceArea: active area scan returning ONLY exposed surface blocks (adjacent to air/water).
 */
public final class BlockScanner {
    private BlockScanner() {}

    /**
     * Mode 1: Find blocks matching a type keyword (e.g. "iron_ore", "door", "chest", "nether_portal")
     * within bounded radius, sorted by distance and strictly truncated at maxResults.
     */
    public static JsonObject findBlocksByType(ServerLevel level, BlockPos center, String query, int radius, int maxResults) {
        int r = Math.max(2, Math.min(radius, 20));
        int cap = Math.max(1, Math.min(maxResults, 12));
        String needle = query == null ? "" : query.trim().toLowerCase().replace("minecraft:", "");

        List<BlockPos> matches = new ArrayList<>();
        int totalFound = 0;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -Math.min(r, 8); dy <= Math.min(r, 8); dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(p);
                    if (st.isAir()) continue;
                    String path = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    if (path.equals(needle) || path.contains(needle)) {
                        totalFound++;
                        matches.add(p);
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
            JsonObject o = new JsonObject();
            o.addProperty("block", BuiltInRegistries.BLOCK.getKey(level.getBlockState(p).getBlock()).getPath());
            o.addProperty("x", p.getX());
            o.addProperty("y", p.getY());
            o.addProperty("z", p.getZ());
            o.addProperty("dist", Math.round(Math.sqrt(p.distSqr(center)) * 10.0) / 10.0);
            arr.add(o);
        }

        JsonObject res = new JsonObject();
        res.addProperty("query", needle);
        res.addProperty("radius", r);
        res.addProperty("totalFound", totalFound);
        res.addProperty("truncated", truncated);
        res.add("blocks", arr);
        return res;
    }

    /**
     * Mode 2: Scan an area and return ONLY exposed surface blocks (blocks with at least one face
     * touching air/water), grouped by block type with count and nearest sample coordinates.
     */
    public static JsonObject scanSurfaceArea(ServerLevel level, BlockPos center, int radius) {
        int r = Math.max(2, Math.min(radius, 10));
        Map<String, Integer> counts = new HashMap<>();
        Map<String, BlockPos> nearest = new HashMap<>();

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -4; dy <= 5; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(p);
                    if (st.isAir()) continue;
                    if (!isExposedSurface(level, p)) continue;

                    String name = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                    counts.merge(name, 1, Integer::sum);
                    BlockPos prev = nearest.get(name);
                    if (prev == null || p.distSqr(center) < prev.distSqr(center)) {
                        nearest.put(name, p);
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
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        int r = Math.max(4, Math.min(radius, 32));
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -8; dy <= 8; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(p);
                    if (st.is(Blocks.NETHER_PORTAL) || st.is(Blocks.END_PORTAL)) {
                        double d = p.distSqr(center);
                        if (d < bestDistSq) {
                            bestDistSq = d;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static boolean isExposedSurface(ServerLevel level, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockState adj = level.getBlockState(pos.relative(d));
            if (adj.isAir() || adj.is(Blocks.WATER) || !adj.canOcclude()) {
                return true;
            }
        }
        return false;
    }
}
