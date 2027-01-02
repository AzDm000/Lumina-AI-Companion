package com.lumina.agent;

import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Near-Field 33x25x33 4-Bit Medium-Aware Occupancy Grid + 3D Amanatides-Woo DDA + Optical Frontier NBV.
 *
 * <p>Architecture (DARPA SubT / UFOMap inspired, Minecraft-voxel & 3D volumetric medium adapted):
 * - Dimensions: 33 (X) x 25 (Y) x 33 (Z) = 27,225 voxels, 4 bits/cell (nibble-packed) = 13,613 bytes (fits in L1 Cache).
 * - Six explicit medium states per voxel:
 *     0 = UNKNOWN     (unobserved; Fog-of-War, strictly blocks wall-piercing queries)
 *     1 = AIR         (observed breathable dry air / non-colliding interior; alias STATE_FREE)
 *     2 = WATER       (observed passable 3D liquid medium; attenuated underwater DDA visibility)
 *     3 = OCCUPIED    (observed solid barrier; terminates DDA rays immediately -> physical zero X-Ray)
 *     4 = HAZARD      (observed lava, fire, cactus, campfire, magma, etc.)
 *     5 = BUBBLE_AIR  (observed bubble column: passable water medium that restores oxygen)
 * - Zero-copy Toroidal Ring Buffer translation: sliding center by 1 block clears ONLY the newly entered
 *   orthogonal slice (~825 cells, < 3 microseconds) with zero array copies or GC allocation.
 * - Pure-math 3D Amanatides-Woo DDA traversal decoupled via {@link VoxelClassifier} for deterministic unit testing.</p>
 */
public final class LocalVoxelGrid {

    public static final int SIZE_X = 33;
    public static final int SIZE_Y = 25;
    public static final int SIZE_Z = 33;
    public static final int HALF_X = SIZE_X / 2; // 16
    public static final int HALF_Y = SIZE_Y / 2; // 12
    public static final int HALF_Z = SIZE_Z / 2; // 16
    public static final int TOTAL_CELLS = SIZE_X * SIZE_Y * SIZE_Z; // 27,225

    public static final int STATE_UNKNOWN = 0;
    public static final int STATE_AIR = 1;
    /** Backward-compatible alias for {@link #STATE_AIR} (strictly breathable dry passable air, NEVER water). */
    public static final int STATE_FREE = STATE_AIR;
    public static final int STATE_WATER = 2;
    public static final int STATE_OCCUPIED = 3;
    public static final int STATE_HAZARD = 4;
    public static final int STATE_BUBBLE_AIR = 5;

    /** Extended classifier return codes controlling DDA ray termination while storing 4-bit states. */
    public static final int CLASSIFY_AIR = 1;
    public static final int CLASSIFY_FREE = CLASSIFY_AIR;
    public static final int CLASSIFY_WATER = 2;
    public static final int CLASSIFY_OPAQUE_OCCUPIED = 3;
    public static final int CLASSIFY_OPAQUE_HAZARD = 4;
    public static final int CLASSIFY_TRANSPARENT_OCCUPIED = 5; // Glass / iron bars: OCCUPIED, ray passes up to 2 panes
    public static final int CLASSIFY_TRANSPARENT_HAZARD = 6;   // Fire / sweet berry / campfire: HAZARD, ray may continue
    public static final int CLASSIFY_BUBBLE_AIR = 7;           // Bubble column: BUBBLE_AIR, passes ray with water attenuation

    @FunctionalInterface
    public interface VoxelClassifier {
        int classify(int wx, int wy, int wz);
    }

    public record NbvResult(
        int opticalFrontierCount,
        int observedFreeCount,
        int observedOccupiedCount,
        float bestYawDeg,
        float bestPitchDeg,
        double bestGain,
        @Nullable BlockPos bestFrontierPos
    ) {
        public static final NbvResult EMPTY = new NbvResult(0, 0, 0, 0.0f, 0.0f, 0.0, null);

        public double opennessRatio() {
            int denom = observedFreeCount + observedOccupiedCount;
            return denom > 0 ? (double) observedFreeCount / denom : 0.0;
        }
    }

    // 4 bits (1 nibble) per voxel -> 2 voxels per byte -> 13,613 bytes (~13.3 KiB, fits in L1 Cache)
    private final byte[] nibbles = new byte[(TOTAL_CELLS + 1) >>> 1];
    private int centerX = 0;
    private int centerY = 0;
    private int centerZ = 0;
    private boolean initialized = false;

    public boolean isInitialized() {
        return initialized;
    }

    public int getCenterX() {
        return centerX;
    }

    public int getCenterY() {
        return centerY;
    }

    public int getCenterZ() {
        return centerZ;
    }

    public void clear() {
        Arrays.fill(nibbles, (byte) 0);
        initialized = false;
    }

    public boolean inBounds(int wx, int wy, int wz) {
        if (!initialized) return false;
        return Math.abs(wx - centerX) <= HALF_X
            && Math.abs(wy - centerY) <= HALF_Y
            && Math.abs(wz - centerZ) <= HALF_Z;
    }

    /**
     * Slides the toroidal 33x25x33 window to {@code (newCx, newCy, newCz)}, clearing ONLY the
     * newly entered slices to {@link #STATE_UNKNOWN}. Full reset if displaced by >= window size.
     */
    public void recenter(int newCx, int newCy, int newCz) {
        if (!initialized) {
            Arrays.fill(nibbles, (byte) 0);
            centerX = newCx;
            centerY = newCy;
            centerZ = newCz;
            initialized = true;
            return;
        }
        int dx = newCx - centerX;
        int dy = newCy - centerY;
        int dz = newCz - centerZ;
        if (dx == 0 && dy == 0 && dz == 0) return;

        if (Math.abs(dx) >= SIZE_X || Math.abs(dy) >= SIZE_Y || Math.abs(dz) >= SIZE_Z) {
            Arrays.fill(nibbles, (byte) 0);
            centerX = newCx;
            centerY = newCy;
            centerZ = newCz;
            return;
        }

        // Because the ring size equals window size, newly entered coordinates map to disjoint ring slices
        // previously occupied only by coordinates that just exited the opposite edge.
        if (dx > 0) {
            int start = centerX + HALF_X + 1;
            int end = newCx + HALF_X;
            for (int wx = start; wx <= end; wx++) clearSliceX(Math.floorMod(wx, SIZE_X));
        } else if (dx < 0) {
            int start = newCx - HALF_X;
            int end = centerX - HALF_X - 1;
            for (int wx = start; wx <= end; wx++) clearSliceX(Math.floorMod(wx, SIZE_X));
        }
        centerX = newCx;

        if (dy > 0) {
            int start = centerY + HALF_Y + 1;
            int end = newCy + HALF_Y;
            for (int wy = start; wy <= end; wy++) clearSliceY(Math.floorMod(wy, SIZE_Y));
        } else if (dy < 0) {
            int start = newCy - HALF_Y;
            int end = centerY - HALF_Y - 1;
            for (int wy = start; wy <= end; wy++) clearSliceY(Math.floorMod(wy, SIZE_Y));
        }
        centerY = newCy;

        if (dz > 0) {
            int start = centerZ + HALF_Z + 1;
            int end = newCz + HALF_Z;
            for (int wz = start; wz <= end; wz++) clearSliceZ(Math.floorMod(wz, SIZE_Z));
        } else if (dz < 0) {
            int start = newCz - HALF_Z;
            int end = centerZ - HALF_Z - 1;
            for (int wz = start; wz <= end; wz++) clearSliceZ(Math.floorMod(wz, SIZE_Z));
        }
        centerZ = newCz;
    }

    public int getState(int wx, int wy, int wz) {
        if (!inBounds(wx, wy, wz)) return STATE_UNKNOWN;
        int idx = ringIndex(wx, wy, wz);
        int b = nibbles[idx >>> 1] & 0xFF;
        return (idx & 1) == 0 ? (b & 0x0F) : (b >>> 4);
    }

    public void setState(int wx, int wy, int wz, int state) {
        if (!inBounds(wx, wy, wz)) return;
        int idx = ringIndex(wx, wy, wz);
        int byteIdx = idx >>> 1;
        int v = state & 0x0F;
        if ((idx & 1) == 0) {
            nibbles[byteIdx] = (byte) ((nibbles[byteIdx] & 0xF0) | v);
        } else {
            nibbles[byteIdx] = (byte) ((nibbles[byteIdx] & 0x0F) | (v << 4));
        }
    }

    public boolean isKnown(int wx, int wy, int wz) {
        return getState(wx, wy, wz) != STATE_UNKNOWN;
    }

    public boolean isWaterMedium(int wx, int wy, int wz) {
        int st = getState(wx, wy, wz);
        return st == STATE_WATER || st == STATE_BUBBLE_AIR;
    }

    public boolean isPassableMedium(int wx, int wy, int wz) {
        int st = getState(wx, wy, wz);
        return st == STATE_AIR || st == STATE_WATER || st == STATE_BUBBLE_AIR;
    }

    /**
     * Zero X-Ray emergent Breath Source test strictly over observed voxels:
     * - Observed {@link #STATE_BUBBLE_AIR} (underwater bubble column)
     * - Observed {@link #STATE_AIR} (dry air pocket / cave ceiling pocket / surface air)
     * - Observed {@link #STATE_WATER} directly beneath observed {@link #STATE_AIR} (water surface!)
     */
    public boolean isBreathSource(int wx, int wy, int wz) {
        int st = getState(wx, wy, wz);
        if (st == STATE_BUBBLE_AIR || st == STATE_AIR) return true;
        return st == STATE_WATER && getState(wx, wy + 1, wz) == STATE_AIR;
    }

    /**
     * Finds the nearest physically swim-reachable observed breath source (water surface, underwater air pocket,
     * or bubble column) within {@code radius} via bounded 3D water BFS strictly over observed voxels.
     * Blocked immediately by {@link #STATE_OCCUPIED} ceilings/walls, {@link #STATE_HAZARD}, and {@link #STATE_UNKNOWN}
     * so an agent beneath an overwater building routes out to the perimeter instead of pushing through a solid floor!
     */
    @Nullable
    public BlockPos findNearestBreathSource(BlockPos origin, int radius) {
        if (!initialized || origin == null || radius <= 0) return null;
        int rH = Math.max(1, Math.min(radius, HALF_X - 1));
        int rY = Math.max(1, Math.min(radius, HALF_Y - 1));

        // Fast vertical check directly above origin (most common open-water ascent path)
        int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
        for (int dy = 0; dy <= rY; dy++) {
            int wy = oy + dy;
            if (!inBounds(ox, wy, oz)) break;
            int st = getState(ox, wy, oz);
            if (st == STATE_OCCUPIED || st == STATE_HAZARD || st == STATE_UNKNOWN) break;
            if (isBreathSource(ox, wy, oz)) {
                return new BlockPos(ox, wy, oz);
            }
        }

        // Bounded 3D BFS through observed passable water cells only (max 512 nodes, < 0.05ms)
        int minX = Math.max(centerX - HALF_X, ox - rH), maxX = Math.min(centerX + HALF_X, ox + rH);
        int minY = Math.max(centerY - HALF_Y, oy - Math.min(4, rY)), maxY = Math.min(centerY + HALF_Y, oy + rY);
        int minZ = Math.max(centerZ - HALF_Z, oz - rH), maxZ = Math.min(centerZ + HALF_Z, oz + rH);

        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>(64);
        java.util.HashSet<Long> visited = new java.util.HashSet<>(128);
        BlockPos start = new BlockPos(ox, oy, oz);
        queue.add(start);
        visited.add(start.asLong());

        // Prioritize UP first, then 4 horizontal directions, then DOWN
        final int[][] dirs = {{0, 1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}};
        int expanded = 0;
        while (!queue.isEmpty() && expanded < 512) {
            BlockPos cur = queue.poll();
            expanded++;
            int cx = cur.getX(), cy = cur.getY(), cz = cur.getZ();
            for (int[] d : dirs) {
                int nx = cx + d[0], ny = cy + d[1], nz = cz + d[2];
                if (nx < minX || nx > maxX || ny < minY || ny > maxY || nz < minZ || nz > maxZ) continue;
                long key = BlockPos.asLong(nx, ny, nz);
                if (!visited.add(key)) continue;
                int st = getState(nx, ny, nz);
                if (st == STATE_OCCUPIED || st == STATE_HAZARD || st == STATE_UNKNOWN) continue;
                if (isBreathSource(nx, ny, nz)) {
                    return new BlockPos(nx, ny, nz);
                }
                if (st == STATE_WATER) {
                    queue.add(new BlockPos(nx, ny, nz));
                }
            }
        }
        return null;
    }

    /**
     * Exact 3D Amanatides-Woo DDA voxel traversal from {@code (ox, oy, oz)} along unit direction
     * {@code (dx, dy, dz)} up to {@code maxDist} with default underwater attenuation ({@code 10.0m}).
     */
    public int castRayDDA(
        double ox, double oy, double oz,
        double dx, double dy, double dz,
        double maxDist,
        VoxelClassifier classifier
    ) {
        return castRayDDA(ox, oy, oz, dx, dy, dz, maxDist, 10.0, classifier);
    }

    /**
     * Exact 3D Amanatides-Woo DDA voxel traversal with realistic underwater optical attenuation.
     * Immediately terminates on opaque solid/hazard hits so voxels behind walls are NEVER read or marked
     * (physical zero X-Ray guarantee), and stops after traversing {@code maxUnderwaterDist} blocks of water.
     *
     * @return number of voxels updated along the ray
     */
    public int castRayDDA(
        double ox, double oy, double oz,
        double dx, double dy, double dz,
        double maxDist,
        double maxUnderwaterDist,
        VoxelClassifier classifier
    ) {
        if (!initialized || maxDist <= 0.0) return 0;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-9) return 0;
        double ndx = dx / len;
        double ndy = dy / len;
        double ndz = dz / len;

        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);

        int stepX = ndx > 0.0 ? 1 : (ndx < 0.0 ? -1 : 0);
        int stepY = ndy > 0.0 ? 1 : (ndy < 0.0 ? -1 : 0);
        int stepZ = ndz > 0.0 ? 1 : (ndz < 0.0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / ndx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / ndy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / ndz) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? ((x + 1.0 - ox) * tDeltaX) : (stepX < 0 ? ((ox - x) * tDeltaX) : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? ((y + 1.0 - oy) * tDeltaY) : (stepY < 0 ? ((oy - y) * tDeltaY) : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? ((z + 1.0 - oz) * tDeltaZ) : (stepZ < 0 ? ((oz - z) * tDeltaZ) : Double.POSITIVE_INFINITY);

        double t = 0.0;
        double waterAccumDist = 0.0;
        double waterCap = Math.max(1.0, maxUnderwaterDist);
        int transparentPanes = 0;
        int updated = 0;
        int maxSteps = (int) Math.ceil(maxDist * 2.2) + 4;

        for (int step = 0; step < maxSteps && t <= maxDist; step++) {
            if (!inBounds(x, y, z)) break;
            int cls = classifier.classify(x, y, z);
            updated++;
            boolean inWaterCell = false;
            if (cls == CLASSIFY_AIR) {
                setState(x, y, z, STATE_AIR);
            } else if (cls == CLASSIFY_WATER) {
                setState(x, y, z, STATE_WATER);
                inWaterCell = true;
            } else if (cls == CLASSIFY_BUBBLE_AIR) {
                setState(x, y, z, STATE_BUBBLE_AIR);
                inWaterCell = true;
            } else if (cls == CLASSIFY_OPAQUE_OCCUPIED) {
                setState(x, y, z, STATE_OCCUPIED);
                break; // Hard opaque occlusion boundary
            } else if (cls == CLASSIFY_OPAQUE_HAZARD) {
                setState(x, y, z, STATE_HAZARD);
                break; // Opaque lava surface observed; stop ray
            } else if (cls == CLASSIFY_TRANSPARENT_OCCUPIED) {
                setState(x, y, z, STATE_OCCUPIED);
                if (++transparentPanes > 2) break;
            } else if (cls == CLASSIFY_TRANSPARENT_HAZARD) {
                setState(x, y, z, STATE_HAZARD);
            }

            double nextT;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                nextT = tMaxX;
                x += stepX;
                tMaxX += tDeltaX;
            } else if (tMaxY <= tMaxZ) {
                nextT = tMaxY;
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                nextT = tMaxZ;
                z += stepZ;
                tMaxZ += tDeltaZ;
            }

            if (inWaterCell) {
                waterAccumDist += Math.max(0.0, nextT - t);
                if (waterAccumDist >= waterCap) break;
            }
            t = nextT;
        }
        return updated;
    }

    /**
     * Returns true if {@code (wx, wy, wz)} is a dry Optical Frontier voxel: observed {@link #STATE_AIR}
     * with at least one 6-connected in-bounds neighbor still {@link #STATE_UNKNOWN}.
     */
    public boolean isOpticalFrontier(int wx, int wy, int wz) {
        if (getState(wx, wy, wz) != STATE_AIR) return false;
        return hasInBoundsUnknownNeighbor(wx, wy, wz);
    }

    /** Counts how many 6-connected in-bounds neighbors of a dry AIR voxel are UNKNOWN. */
    public int countUnknownNeighbors(int wx, int wy, int wz) {
        if (getState(wx, wy, wz) != STATE_AIR) return 0;
        return countUnknownNeighborsRaw(wx, wy, wz);
    }

    /** Counts how many 6-connected in-bounds neighbors of a WATER/BUBBLE_AIR voxel are UNKNOWN. */
    public int countUnknownNeighborsInWater(int wx, int wy, int wz) {
        if (!isWaterMedium(wx, wy, wz)) return 0;
        return countUnknownNeighborsRaw(wx, wy, wz);
    }

    private boolean hasInBoundsUnknownNeighbor(int wx, int wy, int wz) {
        return isInBoundsUnknown(wx + 1, wy, wz)
            || isInBoundsUnknown(wx - 1, wy, wz)
            || isInBoundsUnknown(wx, wy + 1, wz)
            || isInBoundsUnknown(wx, wy - 1, wz)
            || isInBoundsUnknown(wx, wy, wz + 1)
            || isInBoundsUnknown(wx, wy, wz - 1);
    }

    private int countUnknownNeighborsRaw(int wx, int wy, int wz) {
        int c = 0;
        if (isInBoundsUnknown(wx + 1, wy, wz)) c++;
        if (isInBoundsUnknown(wx - 1, wy, wz)) c++;
        if (isInBoundsUnknown(wx, wy + 1, wz)) c++;
        if (isInBoundsUnknown(wx, wy - 1, wz)) c++;
        if (isInBoundsUnknown(wx, wy, wz + 1)) c++;
        if (isInBoundsUnknown(wx, wy, wz - 1)) c++;
        return c;
    }

    /**
     * Computes Next-Best-View (NBV) information gain across 8 horizontal azimuth sectors x 3 pitch bands
     * (UP -52 deg, LEVEL 0 deg, DOWN +52 deg) strictly from observed medium states.
     * On dry land, tracks AIR->UNKNOWN frontiers; when submerged in water, also tracks WATER->UNKNOWN frontiers.
     */
    public NbvResult computeNextBestView(double eyeX, double eyeY, double eyeZ, int scanRadius) {
        if (!initialized) return NbvResult.EMPTY;
        int rH = Math.max(3, Math.min(scanRadius, HALF_X - 1));
        int rY = Math.max(3, Math.min(scanRadius, HALF_Y - 1));

        int eyeSt = getState((int) Math.floor(eyeX), (int) Math.floor(eyeY), (int) Math.floor(eyeZ));
        boolean eyeInWater = (eyeSt == STATE_WATER || eyeSt == STATE_BUBBLE_AIR);

        // 24 directional bins: pitchBand (0=UP, 1=LEVEL, 2=DOWN) * 8 + yawSector (0..7)
        double[] binGain = new double[24];
        int[] binBestX = new int[24];
        int[] binBestY = new int[24];
        int[] binBestZ = new int[24];
        double[] binBestCellScore = new double[24];

        int frontierCount = 0;
        int freeCount = 0;
        int occupiedCount = 0;

        int minX = centerX - rH, maxX = centerX + rH;
        int minY = centerY - rY, maxY = centerY + rY;
        int minZ = centerZ - rH, maxZ = centerZ + rH;

        for (int wy = minY; wy <= maxY; wy++) {
            for (int wx = minX; wx <= maxX; wx++) {
                for (int wz = minZ; wz <= maxZ; wz++) {
                    int st = getState(wx, wy, wz);
                    if (st == STATE_OCCUPIED) {
                        occupiedCount++;
                        continue;
                    }
                    boolean isFrontierCarrier = (st == STATE_AIR)
                        || (eyeInWater && (st == STATE_WATER || st == STATE_BUBBLE_AIR));
                    if (!isFrontierCarrier) continue;
                    freeCount++;

                    int unk = countUnknownNeighborsRaw(wx, wy, wz);
                    if (unk <= 0) continue;
                    frontierCount++;

                    double dx = (wx + 0.5) - eyeX;
                    double dy = (wy + 0.5) - eyeY;
                    double dz = (wz + 0.5) - eyeZ;
                    double horizSq = dx * dx + dz * dz;
                    double distSq = horizSq + dy * dy;
                    if (distSq < 1.2) continue;

                    // Pure algebraic octant & pitch-band bin (zero atan2/toDegrees/sqrt per frontier voxel!)
                    int yawSector = computeYawOctant(dx, dz);
                    int pitchBand = (dy * dy > 0.237882 * horizSq) ? (dy > 0.0 ? 0 : 2) : 1;
                    int bin = pitchBand * 8 + yawSector;

                    // Distance-attenuated volumetric information gain (favor close-mid range unexplored openings)
                    double gain = unk / (1.0 + 0.18 * Math.sqrt(distSq));
                    binGain[bin] += gain;
                    if (gain > binBestCellScore[bin]) {
                        binBestCellScore[bin] = gain;
                        binBestX[bin] = wx;
                        binBestY[bin] = wy;
                        binBestZ[bin] = wz;
                    }
                }
            }
        }

        int bestBin = -1;
        double bestGain = 0.0;
        for (int i = 0; i < 24; i++) {
            if (binGain[i] > bestGain) {
                bestGain = binGain[i];
                bestBin = i;
            }
        }

        if (bestBin < 0) {
            return new NbvResult(frontierCount, freeCount, occupiedCount, 0.0f, 0.0f, 0.0, null);
        }

        int pitchBand = bestBin / 8;
        int yawSector = bestBin & 7;
        float bestYaw = yawSector * 45.0f;
        if (bestYaw > 180.0f) bestYaw -= 360.0f;
        float bestPitch = pitchBand == 0 ? -52.0f : (pitchBand == 2 ? 52.0f : 0.0f);
        BlockPos bestPos = new BlockPos(binBestX[bestBin], binBestY[bestBin], binBestZ[bestBin]);
        return new NbvResult(frontierCount, freeCount, occupiedCount, bestYaw, bestPitch, bestGain, bestPos);
    }

    /**
     * Extracts top-K dry standable Optical Frontier positions (strictly {@link #STATE_AIR} cell with
     * {@link #STATE_OCCUPIED} floor directly below and at least one UNKNOWN neighbor).
     * Submerged riverbed WATER voxels are strictly excluded!
     */
    public List<BlockPos> extractStandableOpticalFrontiers(BlockPos origin, int radius, int limit, boolean preferUpward) {
        if (!initialized || limit <= 0) return List.of();
        int rH = Math.max(2, Math.min(radius, HALF_X - 1));
        int rY = Math.max(2, Math.min(radius, HALF_Y - 1));

        List<ScoredPos> scored = new ArrayList<>();
        int minX = centerX - rH, maxX = centerX + rH;
        int minY = centerY - rY + 1, maxY = centerY + rY;
        int minZ = centerZ - rH, maxZ = centerZ + rH;

        for (int wy = minY; wy <= maxY; wy++) {
            for (int wx = minX; wx <= maxX; wx++) {
                for (int wz = minZ; wz <= maxZ; wz++) {
                    if (getState(wx, wy, wz) != STATE_AIR) continue;
                    // 0.9m hitbox stands cleanly on an observed solid floor below with 1-block dry AIR body cell
                    if (getState(wx, wy - 1, wz) != STATE_OCCUPIED) continue;
                    int unk = countUnknownNeighborsRaw(wx, wy, wz);
                    if (unk <= 0) continue;
                    double dist = Math.sqrt(origin.distSqr(new BlockPos(wx, wy, wz)));
                    if (dist < 1.5) continue;
                    double elevTerm = preferUpward ? (wy - origin.getY()) * 1.4 : (origin.getY() - wy) * 0.4;
                    double score = unk * 2.2 + elevTerm - dist * 0.35;
                    scored.add(new ScoredPos(new BlockPos(wx, wy, wz), score));
                }
            }
        }

        return selectSpacedTopK(scored, limit, 6.0);
    }

    /**
     * Zero-X-Ray upward staircase/exit helper: finds the highest ALREADY-OBSERVED dry standable cell in the
     * local voxel grid strictly above {@code origin.getY()}, strongly preferring cells that can directly see sky.
     * Bridges the gap when a staircase has already been illuminated (unk == 0) so optical frontiers no longer fire.
     */
    @Nullable
    public BlockPos findHighestObservedClimbCell(
        net.minecraft.server.level.ServerLevel level, BlockPos origin, int radius, java.util.function.Predicate<BlockPos> excluded
    ) {
        if (!initialized) return null;
        int rH = Math.max(2, Math.min(radius, HALF_X - 1));
        int rY = Math.max(2, Math.min(radius, HALF_Y - 1));
        int minX = centerX - rH, maxX = centerX + rH;
        int minY = Math.max(centerY - rY + 1, origin.getY() + 1);
        int maxY = centerY + rY;
        int minZ = centerZ - rH, maxZ = centerZ + rH;

        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int wy = minY; wy <= maxY; wy++) {
            for (int wx = minX; wx <= maxX; wx++) {
                for (int wz = minZ; wz <= maxZ; wz++) {
                    if (getState(wx, wy, wz) != STATE_AIR) continue;
                    if (getState(wx, wy - 1, wz) != STATE_OCCUPIED) continue;
                    BlockPos p = new BlockPos(wx, wy, wz);
                    if (excluded != null && excluded.test(p)) continue;
                    double dist = Math.sqrt(origin.distSqr(p));
                    if (dist < 1.2) continue;
                    boolean sky = level != null && level.canSeeSky(p);
                    int chasmGaps = countObservedChasmGaps(origin, wx, wy, wz);
                    double score = (sky ? 30.0 : 0.0) + (wy - origin.getY()) * 3.0 - dist * 0.45 - chasmGaps * 8.0;
                    if (score > bestScore) {
                        bestScore = score;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    /** Counts midair chasm gaps along the observed voxel line from {@code origin} to {@code (tx,ty,tz)}. */
    private int countObservedChasmGaps(BlockPos origin, int tx, int ty, int tz) {
        double horiz = Math.hypot(tx - origin.getX(), tz - origin.getZ());
        int steps = Math.max(2, Math.min(8, (int) Math.ceil(horiz)));
        int gaps = 0;
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            int ix = (int) Math.round(origin.getX() + (tx - origin.getX()) * t);
            int iy = (int) Math.round(origin.getY() + (ty - origin.getY()) * t);
            int iz = (int) Math.round(origin.getZ() + (tz - origin.getZ()) * t);
            boolean hasFloor = false;
            for (int drop = 1; drop <= 3; drop++) {
                if (getState(ix, iy - drop, iz) == STATE_OCCUPIED) {
                    hasFloor = true;
                    break;
                }
            }
            if (!hasFloor) gaps++;
        }
        return gaps;
    }

    /**
     * Extracts top-K aquatic 3D Optical Frontier positions ({@link #STATE_WATER} / {@link #STATE_BUBBLE_AIR}
     * cells bordering {@link #STATE_UNKNOWN}) for oxygen-gated underwater exploration.
     */
    public List<BlockPos> extractAquaticOpticalFrontiers(BlockPos origin, int radius, int limit, boolean preferShallow) {
        if (!initialized || limit <= 0) return List.of();
        int rH = Math.max(2, Math.min(radius, HALF_X - 1));
        int rY = Math.max(2, Math.min(radius, HALF_Y - 1));

        List<ScoredPos> scored = new ArrayList<>();
        int minX = centerX - rH, maxX = centerX + rH;
        int minY = centerY - rY + 1, maxY = centerY + rY;
        int minZ = centerZ - rH, maxZ = centerZ + rH;

        for (int wy = minY; wy <= maxY; wy++) {
            for (int wx = minX; wx <= maxX; wx++) {
                for (int wz = minZ; wz <= maxZ; wz++) {
                    if (!isWaterMedium(wx, wy, wz)) continue;
                    int unk = countUnknownNeighborsRaw(wx, wy, wz);
                    if (unk <= 0) continue;
                    double dist = Math.sqrt(origin.distSqr(new BlockPos(wx, wy, wz)));
                    if (dist < 1.5) continue;
                    double elevTerm = preferShallow ? (wy - origin.getY()) * 1.1 : (origin.getY() - wy) * 0.35;
                    double score = unk * 2.0 + elevTerm - dist * 0.40;
                    scored.add(new ScoredPos(new BlockPos(wx, wy, wz), score));
                }
            }
        }

        return selectSpacedTopK(scored, limit, 6.0);
    }

    private static List<BlockPos> selectSpacedTopK(List<ScoredPos> scored, int limit, double minDistSq) {
        if (scored.isEmpty()) return List.of();
        scored.sort(Comparator.comparingDouble(ScoredPos::score).reversed());

        List<BlockPos> out = new ArrayList<>(Math.min(limit, scored.size()));
        for (ScoredPos sp : scored) {
            boolean tooClose = false;
            for (BlockPos existing : out) {
                if (existing.distSqr(sp.pos) < minDistSq) {
                    tooClose = true;
                    break;
                }
            }
            if (!tooClose) {
                out.add(sp.pos);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

    private record ScoredPos(BlockPos pos, double score) {}

    private boolean isInBoundsUnknown(int wx, int wy, int wz) {
        return inBounds(wx, wy, wz) && getState(wx, wy, wz) == STATE_UNKNOWN;
    }

    private static final double TAN_22_5 = 0.41421356237309503;

    /** Exact algebraic 8-sector MC yaw binning matching atan2(dz, dx)*180/pi - 90 without transcendental calls. */
    static int computeYawOctant(double dx, double dz) {
        double ax = Math.abs(dx);
        double az = Math.abs(dz);
        if (ax <= TAN_22_5 * az) return dz >= 0.0 ? 0 : 4;
        if (az <= TAN_22_5 * ax) return dx < 0.0 ? 2 : 6;
        return dx < 0.0 ? (dz >= 0.0 ? 1 : 3) : (dz < 0.0 ? 5 : 7);
    }

    private static int fastMod(int val, int mod) {
        int r = val % mod;
        return r < 0 ? r + mod : r;
    }

    private int ringIndex(int wx, int wy, int wz) {
        int rx = fastMod(wx, SIZE_X);
        int ry = fastMod(wy, SIZE_Y);
        int rz = fastMod(wz, SIZE_Z);
        return (ry * SIZE_X + rx) * SIZE_Z + rz;
    }

    private void clearCellByIndex(int idx) {
        int byteIdx = idx >>> 1;
        if ((idx & 1) == 0) {
            nibbles[byteIdx] = (byte) (nibbles[byteIdx] & 0xF0);
        } else {
            nibbles[byteIdx] = (byte) (nibbles[byteIdx] & 0x0F);
        }
    }

    private void clearSliceX(int rx) {
        for (int ry = 0; ry < SIZE_Y; ry++) {
            int base = (ry * SIZE_X + rx) * SIZE_Z;
            for (int rz = 0; rz < SIZE_Z; rz++) {
                clearCellByIndex(base + rz);
            }
        }
    }

    private void clearSliceY(int ry) {
        int baseY = ry * SIZE_X * SIZE_Z;
        int count = SIZE_X * SIZE_Z;
        for (int i = 0; i < count; i++) {
            clearCellByIndex(baseY + i);
        }
    }

    private void clearSliceZ(int rz) {
        for (int ry = 0; ry < SIZE_Y; ry++) {
            int baseY = ry * SIZE_X * SIZE_Z + rz;
            for (int rx = 0; rx < SIZE_X; rx++) {
                clearCellByIndex(baseY + rx * SIZE_Z);
            }
        }
    }
}
