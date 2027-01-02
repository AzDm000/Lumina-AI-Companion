package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Overworld-Sovereign Multi-Node Home Table & Mood-Modulated Home Gravity Field (v2.0):
 * - Strictly treats minecraft:overworld as the ONLY true Home dimension.
 * - Wandering in non-Overworld dimensions (e.g. sightseeing in minecraft:mainland) never resets
 *   awayFromHomeTicks and never creates a fake local home; instead cross-dimension homesickness
 *   accumulates at 1.3x rate until she returns to Overworld!
 * - Mood/Wanderlust factor mu in [0.35, 2.1] dynamically scales effective stiffness (beta / mu)
 *   and comfort radius (radius * sqrt(mu)) so sunny curious days expand her roam scale naturally.
 */
public final class HomeGravityField {
    private HomeGravityField() {}

    public static final String OVERWORLD_DIM = "minecraft:overworld";

    public static String primaryHomeDim() {
        String cfg = AgentConfig.get().primaryHomeDimension;
        return (cfg != null && !cfg.isBlank()) ? cfg : OVERWORLD_DIM;
    }
    public static final double TAU = 48.0;
    public static final double EXTENT_NORMALIZATION = 40.0;
    public static final double BETA = 1.8;
    public static final int AWAY_FULL_TICKS = 4800;
    public static final int AWAY_CAP_TICKS = 8400;
    public static final double TIME_MIN = 0.25;
    public static final double TIME_MAX = 2.6;
    public static final double DEFAULT_RADIUS = 24.0;
    public static final double DEFAULT_WEIGHT = 1.0;
    public static final String SESSION_FALLBACK_NAME = "overworld_fallback";

    public record GravitySample(
        boolean inAnyComfortZone,
        boolean inNonHomeDimension,
        double nearestDist,
        double pullStrength,
        double dirX,
        double dirZ,
        double timeMultiplier,
        double moodWanderlust,
        @Nullable String dominantHomeName
    ) {
        public boolean shouldReturnToOverworld() {
            return inNonHomeDimension && timeMultiplier >= 1.85;
        }
    }

    public static List<AgentConfig.HomeNode> list(String dimKey) {
        String homeDim = primaryHomeDim();
        List<AgentConfig.HomeNode> nodes = dimensionMap().get(homeDim);
        if (!homeDim.equals(dimKey) || nodes == null || nodes.isEmpty()) return List.of();
        List<AgentConfig.HomeNode> out = new ArrayList<>();
        for (AgentConfig.HomeNode node : nodes) {
            if (node != null && node.name != null && !node.name.isBlank()) out.add(node);
        }
        return out;
    }

    public static void upsert(String dimKey, String name, BlockPos pos, double radius, double weight) {
        if (name == null || name.isBlank() || pos == null) return;
        String homeDim = primaryHomeDim();
        if (dimKey != null && !homeDim.equals(dimKey)) return;
        List<AgentConfig.HomeNode> nodes = dimensionMap().computeIfAbsent(homeDim, ignored -> new ArrayList<>());
        AgentConfig.HomeNode target = null;
        for (AgentConfig.HomeNode node : nodes) {
            if (node != null && node.name != null && node.name.equalsIgnoreCase(name)) {
                target = node;
                break;
            }
        }
        if (target == null) {
            target = new AgentConfig.HomeNode();
            target.name = name;
            nodes.add(target);
        }
        target.name = name;
        target.x = pos.getX();
        target.y = pos.getY();
        target.z = pos.getZ();
        target.radius = Math.max(4.0, Math.min(128.0, radius));
        target.weight = Math.max(0.2, Math.min(5.0, weight));
        AgentConfig.save();
    }

    public static boolean remove(String dimKey, String name) {
        if (name == null) return false;
        String key = (dimKey == null || dimKey.isBlank()) ? primaryHomeDim() : dimKey;
        List<AgentConfig.HomeNode> nodes = dimensionMap().get(key);
        if (nodes == null) return false;
        boolean removed = nodes.removeIf(node -> node != null && node.name != null && node.name.equalsIgnoreCase(name));
        if (removed) AgentConfig.save();
        return removed;
    }

    public static int clear(String dimKey) {
        String key = (dimKey == null || dimKey.isBlank()) ? primaryHomeDim() : dimKey;
        List<AgentConfig.HomeNode> nodes = dimensionMap().get(key);
        if (nodes == null) return 0;
        int count = nodes.size();
        nodes.clear();
        if (count > 0) AgentConfig.save();
        return count;
    }

    @Nullable
    public static AgentConfig.HomeNode find(String dimKey, String name) {
        if (name == null) return null;
        String key = (dimKey == null || dimKey.isBlank()) ? primaryHomeDim() : dimKey;
        List<AgentConfig.HomeNode> nodes = dimensionMap().get(key);
        if (nodes == null) return null;
        for (AgentConfig.HomeNode node : nodes) {
            if (node != null && node.name != null && node.name.equalsIgnoreCase(name)) return node;
        }
        return null;
    }

    public static GravitySample evaluate(
        String dimKey, Vec3 botPos, @Nullable BlockPos overworldFallbackAnchor, int awayTicks
    ) {
        return evaluate(dimKey, botPos, overworldFallbackAnchor, awayTicks, 1.0);
    }

    public static GravitySample evaluate(
        String dimKey, Vec3 botPos, @Nullable BlockPos overworldFallbackAnchor, int awayTicks, double moodWanderlust
    ) {
        double mu = Math.max(0.35, Math.min(2.2, moodWanderlust));
        double timeMultiplier = TIME_MIN + (TIME_MAX - TIME_MIN) * clamp01(awayTicks / (double) AWAY_FULL_TICKS);

        // Visiting any non-primary-home dimension: never in comfort zone, accumulates homesickness to return!
        String homeDim = primaryHomeDim();
        if (!homeDim.equals(dimKey)) {
            List<AgentConfig.HomeNode> owHomes = list(homeDim);
            String homeName = !owHomes.isEmpty() ? owHomes.get(0).name : SESSION_FALLBACK_NAME;
            return new GravitySample(false, true, 999.0, 0.0, 0.0, 0.0, timeMultiplier, mu, homeName);
        }

        List<AgentConfig.HomeNode> active = new ArrayList<>(list(homeDim));
        if (active.isEmpty()) {
            if (overworldFallbackAnchor == null) {
                return new GravitySample(false, false, 0.0, 0.0, 0.0, 0.0, timeMultiplier, mu, null);
            }
            AgentConfig.HomeNode fallback = new AgentConfig.HomeNode();
            fallback.name = SESSION_FALLBACK_NAME;
            fallback.x = overworldFallbackAnchor.getX();
            fallback.y = overworldFallbackAnchor.getY();
            fallback.z = overworldFallbackAnchor.getZ();
            fallback.radius = DEFAULT_RADIUS;
            fallback.weight = DEFAULT_WEIGHT;
            active.add(fallback);
        }

        double radiusScale = Math.sqrt(mu); // High wanderlust widens her comfort zone!
        int count = active.size();
        double[] distances = new double[count];
        double minDist = Double.POSITIVE_INFINITY;
        boolean inAnyComfortZone = false;
        for (int i = 0; i < count; i++) {
            AgentConfig.HomeNode home = active.get(i);
            double dx = botPos.x - (home.x + 0.5);
            double dz = botPos.z - (home.z + 0.5);
            distances[i] = Math.sqrt(dx * dx + dz * dz);
            minDist = Math.min(minDist, distances[i]);
            if (distances[i] <= Math.max(0.0, home.radius * radiusScale)) {
                inAnyComfortZone = true;
            }
        }

        double rawSum = 0.0;
        double[] rawWeights = new double[count];
        int dominantIndex = 0;
        for (int i = 0; i < count; i++) {
            AgentConfig.HomeNode home = active.get(i);
            double weight = Math.max(0.0, home.weight);
            rawWeights[i] = weight * Math.exp(-(distances[i] - minDist) / TAU);
            rawSum += rawWeights[i];
            if (i == 0 || rawWeights[i] > rawWeights[dominantIndex]) {
                dominantIndex = i;
            }
        }

        String dominantName = active.get(dominantIndex).name;
        if (inAnyComfortZone) {
            return new GravitySample(true, false, minDist, 0.0, 0.0, 0.0, timeMultiplier, mu, dominantName);
        }

        double gx = 0.0;
        double gz = 0.0;
        if (rawSum > 1e-12) {
            for (int i = 0; i < count; i++) {
                AgentConfig.HomeNode home = active.get(i);
                double alpha = rawWeights[i] / rawSum;
                double outside = Math.max(0.0, distances[i] - Math.max(0.0, home.radius * radiusScale));
                double extent = clamp01(outside / (EXTENT_NORMALIZATION * radiusScale));
                double invDist = 1.0 / Math.max(1.0, distances[i]);
                double toHomeX = ((home.x + 0.5) - botPos.x) * invDist;
                double toHomeZ = ((home.z + 0.5) - botPos.z) * invDist;
                gx += alpha * extent * toHomeX;
                gz += alpha * extent * toHomeZ;
            }
        }

        double pullStrength = Math.sqrt(gx * gx + gz * gz);
        double dirX = pullStrength > 1e-9 ? gx / pullStrength : 0.0;
        double dirZ = pullStrength > 1e-9 ? gz / pullStrength : 0.0;
        return new GravitySample(false, false, minDist, pullStrength, dirX, dirZ, timeMultiplier, mu, dominantName);
    }

    /** Mood-modulated directional bias: effective stiffness beta_eff = BETA / moodWanderlust. */
    public static double sectorMultiplier(GravitySample sample, double candDirX, double candDirZ) {
        if (sample == null || sample.inAnyComfortZone() || sample.pullStrength() < 1e-4) return 1.0;
        double len = Math.sqrt(candDirX * candDirX + candDirZ * candDirZ);
        if (len < 1e-9) return 1.0;
        double align = (candDirX / len) * sample.dirX() + (candDirZ / len) * sample.dirZ();
        double betaEff = BETA / Math.max(0.35, sample.moodWanderlust());
        double exponent = betaEff * sample.pullStrength() * sample.timeMultiplier() * align;
        exponent = Math.max(-4.5, Math.min(4.5, exponent));
        return Math.exp(exponent);
    }

    private static Map<String, List<AgentConfig.HomeNode>> dimensionMap() {
        if (AgentConfig.get().dimensionHomes == null) {
            AgentConfig.get().dimensionHomes = new LinkedHashMap<>();
        }
        return AgentConfig.get().dimensionHomes;
    }

    private static double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }
}
