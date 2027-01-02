package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SmithingTableBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Private Subjective World View & Non-Omniscient Anthropic Potential Field (< 64 KB RAM, O(1) lookup).
 *
 * <p>Architecture:
 * 1. Coarse 8x8x8 SeenSectorMap with exponential staleness decay: enclosed indoor/underground sectors
 *    remain in Fog-of-War until swept by the bot's FOV cone (Frontier-Horizon A*).
 * 2. SparseBeliefOverlay: records blocks mutated OUTSIDE the bot's FOV so pathfinding believes the
 *    remembered old state until visually discovered (triggering SURPRISE_BLOCKED / SURPRISE_TRAP).
 * 3. AcousticSuspicionZone: muffled block mutations heard behind walls slow the bot down to cautious
 *    non-sprint peeking around corners.
 * 4. Non-X-Ray Continuous Anthropic Potential Field Phi in [0, 1]: evaluates craftedness, functional
 *    anchor Gaussian kernels (including +4m roof air envelope), and thin-wall enclosure strictly over
 *    known/observed space without peeking into sealed underground bunkers.</p>
 */
public final class SubjectiveWorldView {

    public enum SurpriseKind {
        NONE,
        SURPRISE_BLOCKED,   // Remembered passable doorway/path was secretly walled off
        SURPRISE_TRAP,      // Remembered solid floor was secretly dug out or turned into a hazard
        SURPRISE_INTRUSION  // Mining accidentally exposed an unseen artificial room interior
    }

    public record SurpriseEvent(SurpriseKind kind, BlockPos pos, BlockState expected, BlockState actual) {}

    private record OverlayEntry(BlockState believedOldState, long recordedAtMs) {}

    @Nullable private HomesteadManager homesteadManager = null;

    public void bindHomestead(@Nullable HomesteadManager hm) {
        this.homesteadManager = hm;
    }

    private boolean isOwnedHomesteadBlock(BlockPos pos) {
        return homesteadManager != null
            && (homesteadManager.isOwnedBlockPos(pos) || homesteadManager.isInsideOwnedEnvelope(pos));
    }

    /** True if a HomeGravityField node represents Deepseek's own homestead (home gravity, NOT another player's claim). */
    public static boolean isSelfHomesteadHomeNode(@Nullable AgentConfig.HomeNode node) {
        return node != null && node.name != null && "homestead".equalsIgnoreCase(node.name);
    }

    /** Invalidates cached 4x4x4 anthropic potential cells around a modified homestead footprint. */
    public void invalidateAnthropicCacheNear(BlockPos center, int radius) {
        int r = Math.max(4, Math.min(24, radius));
        for (int dx = -r; dx <= r; dx += 4) {
            for (int dy = -8; dy <= 8; dy += 4) {
                for (int dz = -r; dz <= r; dz += 4) {
                    anthropicCache.remove(packGrid4(center.getX() + dx, center.getY() + dy, center.getZ() + dz));
                }
            }
        }
    }

    public record SuspicionZone(BlockPos center, double radius, long expireAtMs) {}

    private static final long SECTOR_DECAY_TAU_MS = 15 * 60 * 1000L; // 15 min characteristic memory decay
    private static final long SECTOR_FORGET_MS = 35 * 60 * 1000L;
    private static final long OVERLAY_TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_SECTORS = 2048;
    private static final int MAX_OVERLAY_CELLS = 512;

    // 8x8x8 coarse sector key -> lastSeenTimestampMs
    private final Map<Long, Long> seenSectors = new ConcurrentHashMap<>();
    // BlockPos.asLong() -> believed old BlockState (for mutations that happened outside FOV)
    private final Map<Long, OverlayEntry> unobservedOverlay = new ConcurrentHashMap<>();
    // Coarse 4x4x4 cached anthropic potential -> packed (score * 1000) | timestamp
    private final Map<Long, Double> anthropicCache = new ConcurrentHashMap<>();
    private static final Map<Block, Double> CRAFTEDNESS_CACHE = new ConcurrentHashMap<>();
    private static final float[] DDA_YAW_COLS = {-54.0f, -32.0f, -11.0f, 11.0f, 32.0f, 54.0f};
    private static final float[] DDA_PITCH_ROWS = {-30.0f, -10.0f, 10.0f, 30.0f};
    private double lastSweepX = Double.NaN, lastSweepY = Double.NaN, lastSweepZ = Double.NaN;
    private float lastSweepYaw = Float.NaN, lastSweepPitch = Float.NaN;
    private long lastAnthropicPruneMs = 0L;
    private final Map<Long, SuspicionZone> suspicionZones = new ConcurrentHashMap<>();
    // Ecological harvest-depletion repulsion field (prevents clear-cutting local sectors!)
    private final Map<Long, Long> harvestedSectorMs = new ConcurrentHashMap<>();
    private static final long HARVEST_DEPLETION_TAU_MS = 12 * 60 * 1000L;

    // Lightweight Online Bellman Return-Time Field (16x16 horizontal sectors, zero X-ray, O(1) update)
    private record ReturnTimeEntry(double seconds, long updatedAtMs) {}
    private static final long RETURN_TIME_TAU_MS = 12 * 60 * 1000L;
    private static final int MAX_RETURN_TIME_SECTORS = 512;
    private final Map<Long, ReturnTimeEntry> returnTimeField = new ConcurrentHashMap<>();
    @Nullable private BlockPos returnTimeHomeAnchor = null;
    private String returnTimeDim = "";
    private long lastWalkSectorKey = Long.MIN_VALUE;
    private long lastWalkSectorEnterMs = 0L;

    private final LocalVoxelGrid voxelGrid = new LocalVoxelGrid();
    private final CaveTopologyGraph topologyGraph = new CaveTopologyGraph();
    private LocalVoxelGrid.NbvResult lastNbv = LocalVoxelGrid.NbvResult.EMPTY;
    private int ddaTickPhase = 0;
    private String activeDimension = "";
    @Nullable private BlockPos lastIntrusionAlertPos = null;
    private long lastIntrusionAlertMs = 0L;

    public LocalVoxelGrid getVoxelGrid() {
        return voxelGrid;
    }

    public CaveTopologyGraph getTopologyGraph() {
        return topologyGraph;
    }

    public LocalVoxelGrid.NbvResult getLastNbv() {
        return lastNbv;
    }

    /** Updates the local 1x1x1 voxel grid immediately when the bot observes a block mutation. */
    public void onObservedBlockMutated(ServerLevel level, BlockPos pos) {
        onObservedBlockMutated(level, pos, false);
    }

    /**
     * Updates the local 1x1x1 voxel grid when a block mutates.
     * When {@code revealCavityWalls} is {@code true} (e.g. immediately after the bot breaks a block right in front
     * of her eyes) and {@code pos} is now a passable cavity, propagates visibility strictly 1-hop to the 6 exposed
     * boundary faces of that cavity (100% player-symmetric zero X-Ray — never sees past solid rock!).
     */
    public void onObservedBlockMutated(ServerLevel level, BlockPos pos, boolean revealCavityWalls) {
        if (pos == null) return;
        unobservedOverlay.remove(pos.asLong());
        BlockState newState = level.getBlockState(pos);
        if (voxelGrid.inBounds(pos.getX(), pos.getY(), pos.getZ())) {
            int cls = classifyBlockForVoxelGrid(level, pos, newState);
            voxelGrid.setState(pos.getX(), pos.getY(), pos.getZ(), toGridState(cls));
        }
        if (revealCavityWalls && newState.getCollisionShape(level, pos).isEmpty()) {
            long now = System.currentTimeMillis();
            revealCavityNeighborsInGrid(voxelGrid, pos, nb -> {
                if (!level.hasChunkAt(nb)) return -1;
                markSectorSeen(nb.getX(), nb.getY(), nb.getZ(), now);
                return toGridState(classifyBlockForVoxelGrid(level, nb, level.getBlockState(nb)));
            });
        }
        invalidateAnthropicAround(pos);
        if (homesteadManager != null) {
            homesteadManager.getBeliefStore().onObservedBlockMutated(pos, newState);
        }
    }

    /** Pure 1-hop cavity-wall visibility propagation (strictly face-adjacent walls of a newly opened air voxel). */
    static void revealCavityNeighborsInGrid(
        LocalVoxelGrid grid, BlockPos cavityPos, java.util.function.ToIntFunction<BlockPos> stateClassifier
    ) {
        if (grid == null || cavityPos == null || stateClassifier == null) return;
        for (Direction d : Direction.values()) {
            BlockPos nb = cavityPos.relative(d);
            if (!grid.inBounds(nb.getX(), nb.getY(), nb.getZ())) continue;
            int st = stateClassifier.applyAsInt(nb);
            if (st >= 0) {
                grid.setState(nb.getX(), nb.getY(), nb.getZ(), st);
            }
        }
    }

    public void recordSustainableHarvest(BlockPos pos) {
        if (pos == null) return;
        harvestedSectorMs.put(packSector8(pos.getX(), 0, pos.getZ()), System.currentTimeMillis());
        if (harvestedSectorMs.size() > 512) {
            long now = System.currentTimeMillis();
            harvestedSectorMs.entrySet().removeIf(e -> now - e.getValue() > HARVEST_DEPLETION_TAU_MS * 2);
        }
    }

    public double getHarvestDepletion(BlockPos pos) {
        if (pos == null) return 0.0;
        Long ts = harvestedSectorMs.get(packSector8(pos.getX(), 0, pos.getZ()));
        if (ts == null) return 0.0;
        double age = Math.max(0.0, System.currentTimeMillis() - ts);
        return Math.exp(-age / HARVEST_DEPLETION_TAU_MS);
    }

    public void ensureDimension(String dimKey) {
        if (!dimKey.equals(activeDimension)) {
            activeDimension = dimKey;
            seenSectors.clear();
            unobservedOverlay.clear();
            anthropicCache.clear();
            suspicionZones.clear();
            voxelGrid.clear();
            topologyGraph.clear();
            lastNbv = LocalVoxelGrid.NbvResult.EMPTY;
        }
    }

    public void clearAll() {
        seenSectors.clear();
        unobservedOverlay.clear();
        anthropicCache.clear();
        suspicionZones.clear();
        voxelGrid.clear();
        topologyGraph.clear();
        lastNbv = LocalVoxelGrid.NbvResult.EMPTY;
    }

    public static long packSector8(int blockX, int blockY, int blockZ) {
        long sx = (blockX >> 3) & 0x3FFFFFL;
        long sz = (blockZ >> 3) & 0x3FFFFFL;
        long sy = ((blockY >> 3) + 512) & 0xFFFL;
        return (sx << 34) | (sz << 12) | sy;
    }

    private static long packGrid4(int blockX, int blockY, int blockZ) {
        long gx = (blockX >> 2) & 0x3FFFFFL;
        long gz = (blockZ >> 2) & 0x3FFFFFL;
        long gy = ((blockY >> 2) + 1024) & 0xFFFL;
        return (gx << 34) | (gz << 12) | gy;
    }

    /**
     * Dual-cone human FOV test with multi-point COLLIDER raycast to block slab/stair seam leaks.
     * - Foveal cone: dot >= 0.35 (~139 deg full angle / +-69.5 deg)
     * - Peripheral cone: dot >= -0.25 (~104 deg peripheral band up to +-104.5 deg; >105 deg is blind rear)
     */
    public static int classifyVisionCone(AgentPlayer bot, Vec3 targetPoint) {
        Vec3 eye = bot.getEyePosition();
        Vec3 toTarget = targetPoint.subtract(eye);
        double dist = toTarget.length();
        if (dist < 0.35) return 2; // Touching body = immediate proprioception
        double dot = bot.getLookAngle().dot(toTarget.scale(1.0 / dist));
        if (dot >= 0.32) return 2;  // Foveal
        if (dot >= -0.26) return 1; // Peripheral
        return 0;                   // Rear blind spot
    }

    /**
     * Seam-proof visual raycast: uses COLLIDER for opaque slabs/stairs/floors (eliminates 2nd-floor slab X-ray!),
     * while allowing genuine transparent blocks (glass, iron bars, open fences/gates) to pass sightlines.
     */
    public static boolean hasTrueVisualLine(AgentPlayer bot, Vec3 targetPoint) {
        ServerLevel level = bot.serverLevel();
        Vec3 eye = bot.getEyePosition();
        if (eye.distanceToSqr(targetPoint) > 64.0 * 64.0) return false;

        BlockHitResult hit = level.clip(new ClipContext(eye, targetPoint, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
        if (hit.getType() == HitResult.Type.MISS) return true;

        // If collider hit a genuinely transparent window (glass / bars), step past up to 2 panes
        BlockPos hitPos = hit.getBlockPos();
        if (hitPos.distSqr(BlockPos.containing(targetPoint)) <= 1.0) return true;
        BlockState hitState = level.getBlockState(hitPos);
        if (isVisuallyTransparentBarrier(hitState)) {
            Vec3 dir = targetPoint.subtract(eye).normalize();
            Vec3 resume = hit.getLocation().add(dir.scale(0.85));
            if (resume.distanceToSqr(eye) >= targetPoint.distanceToSqr(eye)) return true;
            BlockHitResult hit2 = level.clip(new ClipContext(resume, targetPoint, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
            return hit2.getType() == HitResult.Type.MISS
                || hit2.getBlockPos().distSqr(BlockPos.containing(targetPoint)) <= 1.0;
        }
        return false;
    }

    private static boolean isVisuallyTransparentBarrier(BlockState st) {
        if (st.isAir()) return true;
        Block b = st.getBlock();
        if (b instanceof SlabBlock || b instanceof StairBlock) return false; // Never see through slab/stair floors!
        if (b instanceof TransparentBlock) return true;
        String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
        return id.contains("glass") || id.contains("iron_bars") || id.contains("chain");
    }

    /**
     * Called when a block mutates in the world. If outside Deepseek's FOV/LOS, keeps the old state in her
     * private memory overlay and creates an acoustic suspicion hotspot if within audible distance.
     */
    public void onExternalBlockChanged(ServerLevel level, AgentPlayer bot, BlockPos pos, BlockState oldState, BlockState newState) {
        ensureDimension(level.dimension().location().toString());
        long now = System.currentTimeMillis();
        Vec3 center = Vec3.atCenterOf(pos);
        double distSq = bot.position().distanceToSqr(center);
        if (distSq > 64.0 * 64.0) return;

        int cone = classifyVisionCone(bot, center);
        boolean seenNow = cone > 0 && hasTrueVisualLine(bot, center);
        if (seenNow) {
            unobservedOverlay.remove(pos.asLong());
            markSectorSeen(pos.getX(), pos.getY(), pos.getZ(), now);
            onObservedBlockMutated(level, pos);
            return;
        }

        // Unseen mutation! Only form a cognitive prior belief if Deepseek had ALREADY seen this sector earlier,
        // and the block's physical passability or hazard state actually changed!
        boolean knewSectorBefore = isSectorKnown(pos.getX(), pos.getY(), pos.getZ());
        boolean collisionChanged = oldState.getCollisionShape(level, pos).isEmpty()
            != newState.getCollisionShape(level, pos).isEmpty()
            || Pathfinder.isHazard(level, pos);
        if (knewSectorBefore && collisionChanged && unobservedOverlay.size() < MAX_OVERLAY_CELLS) {
            unobservedOverlay.putIfAbsent(pos.asLong(), new OverlayEntry(oldState, now));
        }

        // Audible block break/place sound behind walls (<= 13 blocks) -> raise suspicion around that corner!
        if (distSq <= 13.0 * 13.0) {
            long zk = packSector8(pos.getX(), pos.getY(), pos.getZ());
            suspicionZones.put(zk, new SuspicionZone(pos.immutable(), 5.5, now + 18_000L));
        }
    }

    /**
     * 20Hz Amortized 3D Amanatides-Woo DDA Voxel Perception & Surprise Reconciliation (< 0.4ms/tick):
     * - Maintains a 33x25x33 2-bit sliding occupancy grid (UNKNOWN / FREE / OCCUPIED / HAZARD) via 32 zero-GC
     *   3D DDA rays per tick across full [-85, 85] pitch range.
     * - Every 4th tick (5Hz), updates coarse far-field sectors, reconciles unobservedOverlay cognitive surprises,
     *   and refreshes Next-Best-View (NBV) Optical Frontier angular gain.
     */
    @Nullable
    public SurpriseEvent tickVisualSweep(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        ensureDimension(level.dimension().location().toString());
        long now = System.currentTimeMillis();

        BlockPos selfBp = bot.blockPosition();
        voxelGrid.recenter(selfBp.getX(), selfBp.getY(), selfBp.getZ());

        // Always know immediate proprioceptive cells around own 0.9m body
        markSectorSeen(selfBp.getX(), selfBp.getY(), selfBp.getZ(), now);
        markSectorSeen(selfBp.getX(), selfBp.getY() + 2, selfBp.getZ(), now);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int dy = -1; dy <= 1; dy++) {
            mp.set(selfBp.getX(), selfBp.getY() + dy, selfBp.getZ());
            voxelGrid.setState(mp.getX(), mp.getY(), mp.getZ(), toGridState(classifyBlockForVoxelGrid(level, mp, level.getBlockState(mp))));
        }

        // 32 amortized 3D DDA rays/tick when moving/rotating; throttled to 8 dome rays + 5Hz full sweep when stationary!
        int tickSeq = ddaTickPhase++;
        int phase = tickSeq & 3;
        float baseYaw = bot.getYRot();
        float basePitch = MthClamp(bot.getXRot(), -85.0f, 85.0f);
        Vec3 eye = bot.getEyePosition();
        boolean stationary = Math.abs(eye.x - lastSweepX) < 0.05 && Math.abs(eye.y - lastSweepY) < 0.05
            && Math.abs(eye.z - lastSweepZ) < 0.05
            && Math.abs(baseYaw - lastSweepYaw) < 1.5f && Math.abs(basePitch - lastSweepPitch) < 1.5f;
        lastSweepX = eye.x;
        lastSweepY = eye.y;
        lastSweepZ = eye.z;
        lastSweepYaw = baseYaw;
        lastSweepPitch = basePitch;

        LocalVoxelGrid.VoxelClassifier classifier = (wx, wy, wz) -> {
            mp.set(wx, wy, wz);
            if (!level.hasChunkAt(mp)) return LocalVoxelGrid.CLASSIFY_OPAQUE_OCCUPIED;
            BlockState st = level.getBlockState(mp);
            if (homesteadManager != null) {
                Block b = st.getBlock();
                if (b instanceof CraftingTableBlock
                    || b instanceof net.minecraft.world.level.block.AbstractFurnaceBlock
                    || b instanceof net.minecraft.world.level.block.CampfireBlock) {
                    homesteadManager.getBeliefStore().recordObservedWorkstation(mp, st);
                }
            }
            return classifyBlockForVoxelGrid(level, mp, st);
        };

        // 24 foveal/mid-FOV rays (6 yaw columns x 4 pitch rows, jittered across 4 phases -> 96 rays per 0.2s)
        double underwaterVisRange = (bot.hasEffect(net.minecraft.world.effect.MobEffects.NIGHT_VISION)
            || bot.hasEffect(net.minecraft.world.effect.MobEffects.CONDUIT_POWER)) ? 14.0 : 10.0;
        if (!stationary || phase == 0) {
            float yawJitter = (phase - 1.5f) * 4.5f;
            float pitchJitter = ((phase & 1) == 0 ? -3.5f : 3.5f);
            for (float yo : DDA_YAW_COLS) {
                for (float po : DDA_PITCH_ROWS) {
                    float p = MthClamp(basePitch + po + pitchJitter, -87.0f, 87.0f);
                    float y = baseYaw + yo + yawJitter;
                    Vec3 dir = Vec3.directionFromRotation(p, y);
                    voxelGrid.castRayDDA(eye.x, eye.y, eye.z, dir.x, dir.y, dir.z, 15.8, underwaterVisRange, classifier);
                }
            }
        }

        // 8 close-range vertical/peripheral dome rays (detects overhead shafts, pits, and adjacent ledges up to 8m)
        float domeYawBase = baseYaw + phase * 22.5f;
        for (int i = 0; i < 4; i++) {
            float y = domeYawBase + i * 90.0f;
            Vec3 upDir = Vec3.directionFromRotation(-68.0f, y);
            voxelGrid.castRayDDA(eye.x, eye.y, eye.z, upDir.x, upDir.y, upDir.z, 9.5, underwaterVisRange, classifier);
            Vec3 downDir = Vec3.directionFromRotation(64.0f, y + 45.0f);
            voxelGrid.castRayDDA(eye.x, eye.y, eye.z, downDir.x, downDir.y, downDir.z, 8.5, underwaterVisRange, classifier);
        }

        // Stagger heavier periodic tasks across distinct phases to keep ARM tick spikes < 0.5ms:
        // - 1Hz (tickSeq % 20 == 1, phase 1): NBV frontier angular gain over radius 8 (4,913 voxels -> ~90% cheaper!)
        if ((tickSeq % 20) == 1) {
            lastNbv = voxelGrid.computeNextBestView(eye.x, eye.y, eye.z, 8);
            return null;
        }
        // - ~1.67Hz (tickSeq % 12 == 2, phase 2): shared Global Cave Topology Graph observation
        if ((tickSeq % 12) == 2) {
            boolean openSkyRim = isOnTrueOpenSurface(level, selfBp);
            float localPhi = (float) sampleAnthropicPotential(level, selfBp);
            boolean activeMut = bot.getController().getMovementExecutor().isMiningBlock();
            topologyGraph.observePosition(selfBp, openSkyRim, lastNbv.opticalFrontierCount(), localPhi, activeMut, now);
            return null;
        }

        // Every 4th tick (5Hz, phase 0): coarse far-field sector sweep (16..24m) & surprise reconciliation
        if (phase != 0) {
            return null;
        }

        float[] farYaw = {0.0f, -28.0f, 28.0f, -14.0f, 14.0f};
        float[] farPitch = {0.0f, -8.0f, -8.0f, 18.0f, -18.0f};
        for (int i = 0; i < farYaw.length; i++) {
            Vec3 dir = Vec3.directionFromRotation(MthClamp(basePitch + farPitch[i], -85.0f, 85.0f), baseYaw + farYaw[i]);
            Vec3 end = eye.add(dir.scale(24.0));
            BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
            double maxDist = hit.getType() == HitResult.Type.MISS
                ? 24.0
                : Math.max(0.0, eye.distanceTo(hit.getLocation()) - 0.15);
            for (double d = 4.0; d <= maxDist; d += 5.0) {
                Vec3 sample = eye.add(dir.scale(d));
                markSectorSeen((int) Math.floor(sample.x), (int) Math.floor(sample.y), (int) Math.floor(sample.z), now);
            }
            if (hit.getType() == HitResult.Type.BLOCK) {
                BlockPos hp = hit.getBlockPos();
                markSectorSeen(hp.getX(), hp.getY(), hp.getZ(), now);
            }
        }

        // Reconcile unobservedOverlay entries that are now directly visible -> detect cognitive surprise!
        SurpriseEvent firstSurprise = null;
        if (!unobservedOverlay.isEmpty()) {
            Iterator<Map.Entry<Long, OverlayEntry>> it = unobservedOverlay.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Long, OverlayEntry> e = it.next();
                if (now - e.getValue().recordedAtMs() > OVERLAY_TTL_MS) {
                    it.remove();
                    continue;
                }
                BlockPos p = BlockPos.of(e.getKey());
                if (p.distSqr(selfBp) > 22.0 * 22.0) continue;
                Vec3 c = Vec3.atCenterOf(p);
                if (p.distSqr(selfBp) <= 2.5 || (classifyVisionCone(bot, c) > 0 && hasTrueVisualLine(bot, c))) {
                    BlockState believed = e.getValue().believedOldState();
                    BlockState actual = level.getBlockState(p);
                    it.remove();
                    onObservedBlockMutated(level, p);
                    if (firstSurprise == null && !believed.equals(actual)) {
                        boolean wasPassable = believed.getCollisionShape(level, p).isEmpty();
                        boolean nowSolid = !actual.getCollisionShape(level, p).isEmpty();
                        boolean wasSolid = !believed.getCollisionShape(level, p).isEmpty();
                        boolean nowTrap = actual.isAir() || Pathfinder.isHazard(level, p);
                        if (wasPassable && nowSolid) {
                            firstSurprise = new SurpriseEvent(SurpriseKind.SURPRISE_BLOCKED, p, believed, actual);
                        } else if (wasSolid && nowTrap) {
                            firstSurprise = new SurpriseEvent(SurpriseKind.SURPRISE_TRAP, p, believed, actual);
                        }
                    }
                }
            }
        }

        // Prune expired suspicion zones & stale sectors periodically
        suspicionZones.entrySet().removeIf(e -> e.getValue().expireAtMs() <= now);
        if (now - lastAnthropicPruneMs > 30_000L) {
            lastAnthropicPruneMs = now;
            seenSectors.entrySet().removeIf(e -> now - e.getValue() > SECTOR_FORGET_MS);
            if (anthropicCache.size() > 4096) anthropicCache.clear();
        }
        return firstSurprise;
    }

    private static int classifyBlockForVoxelGrid(ServerLevel level, BlockPos pos, BlockState st) {
        if (st.isAir()) return LocalVoxelGrid.CLASSIFY_AIR;
        var fluid = st.getFluidState();
        if (fluid.is(net.minecraft.tags.FluidTags.LAVA)) {
            return LocalVoxelGrid.CLASSIFY_OPAQUE_HAZARD;
        }
        if (st.is(Blocks.FIRE) || st.is(Blocks.SOUL_FIRE) || st.is(Blocks.CACTUS)
            || st.is(Blocks.CAMPFIRE) || st.is(Blocks.SOUL_CAMPFIRE)
            || st.is(Blocks.WITHER_ROSE) || st.is(Blocks.SWEET_BERRY_BUSH)) {
            return LocalVoxelGrid.CLASSIFY_TRANSPARENT_HAZARD;
        }
        if (st.is(Blocks.MAGMA_BLOCK)) {
            return LocalVoxelGrid.CLASSIFY_OPAQUE_HAZARD;
        }
        if (st.is(Blocks.BUBBLE_COLUMN)) {
            return LocalVoxelGrid.CLASSIFY_BUBBLE_AIR;
        }
        if (st.getCollisionShape(level, pos).isEmpty()) {
            if (fluid.is(net.minecraft.tags.FluidTags.WATER)) {
                return LocalVoxelGrid.CLASSIFY_WATER;
            }
            return LocalVoxelGrid.CLASSIFY_AIR;
        }
        if (isVisuallyTransparentBarrier(st)) {
            return LocalVoxelGrid.CLASSIFY_TRANSPARENT_OCCUPIED;
        }
        return LocalVoxelGrid.CLASSIFY_OPAQUE_OCCUPIED;
    }

    private static int toGridState(int classifyCode) {
        return switch (classifyCode) {
            case LocalVoxelGrid.CLASSIFY_AIR -> LocalVoxelGrid.STATE_AIR;
            case LocalVoxelGrid.CLASSIFY_WATER -> LocalVoxelGrid.STATE_WATER;
            case LocalVoxelGrid.CLASSIFY_BUBBLE_AIR -> LocalVoxelGrid.STATE_BUBBLE_AIR;
            case LocalVoxelGrid.CLASSIFY_OPAQUE_HAZARD, LocalVoxelGrid.CLASSIFY_TRANSPARENT_HAZARD -> LocalVoxelGrid.STATE_HAZARD;
            default -> LocalVoxelGrid.STATE_OCCUPIED;
        };
    }

    /**
     * Player-symmetric mining intrusion check (ZERO 5x4x5 solid-box X-ray!):
     * Only inspects blocks genuinely exposed on the surface of a newly opened air cavity
     * directly contiguous with {@code brokenPos} (BFS through open/passable air <= 4 blocks, max 16 cells).
     * Never falsely triggers through solid earth walls or on natural bee nests / dungeons / mineshafts!
     */
    public boolean checkMiningIntrusion(ServerLevel level, BlockPos brokenPos) {
        java.util.ArrayDeque<BlockPos> airQueue = new java.util.ArrayDeque<>();
        java.util.Set<BlockPos> visitedAir = new java.util.HashSet<>();
        java.util.Set<BlockPos> exposedSolids = new java.util.HashSet<>();

        // Only expand into contiguous air pockets newly exposed through brokenPos (not solid walls!)
        visitedAir.add(brokenPos.immutable());
        for (Direction d : Direction.values()) {
            BlockPos nb = brokenPos.relative(d);
            BlockState nbState = level.getBlockState(nb);
            if (nbState.isAir() || nbState.getCollisionShape(level, nb).isEmpty()) {
                // Skip open sky air above surface; intrusion only applies to enclosed/semi-enclosed interiors
                if (!level.canSeeSky(nb)) {
                    visitedAir.add(nb.immutable());
                    airQueue.addLast(nb.immutable());
                }
            } else {
                exposedSolids.add(nb.immutable());
            }
        }

        int airExpanded = 0;
        while (!airQueue.isEmpty() && airExpanded < 16) {
            BlockPos cur = airQueue.pollFirst();
            airExpanded++;
            for (Direction d : Direction.values()) {
                BlockPos next = cur.relative(d);
                if (next.distManhattan(brokenPos) > 4) continue;
                BlockState st = level.getBlockState(next);
                if (st.isAir() || st.getCollisionShape(level, next).isEmpty()) {
                    if (!level.canSeeSky(next) && visitedAir.add(next.immutable())) {
                        airQueue.addLast(next.immutable());
                    }
                } else {
                    exposedSolids.add(next.immutable());
                }
            }
        }

        int craftedCount = 0;
        BlockPos foundAnchor = null;
        long now = System.currentTimeMillis();
        for (BlockPos p : exposedSolids) {
            if (p.equals(brokenPos)) continue;
            if (EphemeralBlockTracker.isSelfPlaced(level, p) || isOwnedHomesteadBlock(p)) continue;
            BlockState st = level.getBlockState(p);
            if (st.isAir()) continue;
            if (isStrictIndoorFixture(st)) {
                markSectorSeen(p.getX(), p.getY(), p.getZ(), now);
                invalidateAnthropicAround(brokenPos);
                return true;
            }
            if (craftednessPrior(st) >= 0.85
                && !(st.getBlock() instanceof TorchBlock)
                && !st.is(BlockTags.RAILS)
                && !st.is(BlockTags.FENCES)) {
                craftedCount++;
                foundAnchor = p;
            }
        }
        if (craftedCount >= 4 && foundAnchor != null && airExpanded >= 2) {
            markSectorSeen(foundAnchor.getX(), foundAnchor.getY(), foundAnchor.getZ(), now);
            invalidateAnthropicAround(brokenPos);
            return true;
        }
        return false;
    }

    /** Spatial + temporal cooldown (90s within 10 blocks) preventing repetitive intrusion alerts. */
    public boolean shouldEmitIntrusionAlert(BlockPos pos, long nowMs) {
        if (lastIntrusionAlertPos != null
            && lastIntrusionAlertPos.distSqr(pos) <= 100.0
            && (nowMs - lastIntrusionAlertMs) < 90_000L) {
            return false;
        }
        lastIntrusionAlertPos = pos.immutable();
        lastIntrusionAlertMs = nowMs;
        return true;
    }

    /** True ONLY for unambiguous indoor player furniture/containers/doors (never natural worldgen structures). */
    private static boolean isStrictIndoorFixture(BlockState state) {
        Block b = state.getBlock();
        if (b instanceof DoorBlock || b instanceof BedBlock || b instanceof CraftingTableBlock
            || b instanceof AnvilBlock || b instanceof GrindstoneBlock || b instanceof StonecutterBlock
            || b instanceof LoomBlock || b instanceof CartographyTableBlock || b instanceof SmithingTableBlock) {
            return true;
        }
        if (state.hasBlockEntity()) {
            String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
            if (path.contains("spawner") || path.contains("sculk") || path.contains("suspicious")
                || path.contains("vault") || path.contains("bee_nest") || path.contains("decorated_pot")
                || path.contains("trial") || path.contains("end_portal") || path.contains("conduit")) {
                return false;
            }
            return true;
        }
        return false;
    }

    public void markSectorSeen(int blockX, int blockY, int blockZ, long nowMs) {
        if (seenSectors.size() >= MAX_SECTORS) {
            long cutoff = nowMs - SECTOR_DECAY_TAU_MS;
            seenSectors.entrySet().removeIf(e -> e.getValue() < cutoff);
        }
        seenSectors.put(packSector8(blockX, blockY, blockZ), nowMs);
    }

    /** Returns memory staleness in [0, 1]: 0.0 = freshly observed, 1.0 = completely unknown/forgotten. */
    public double sectorStaleness(int blockX, int blockY, int blockZ, long nowMs) {
        Long seenAt = seenSectors.get(packSector8(blockX, blockY, blockZ));
        if (seenAt == null) return 1.0;
        double age = Math.max(0.0, nowMs - seenAt);
        return 1.0 - Math.exp(-age / (double) SECTOR_DECAY_TAU_MS);
    }

    public boolean isSectorKnown(int blockX, int blockY, int blockZ) {
        return seenSectors.containsKey(packSector8(blockX, blockY, blockZ));
    }

    /**
     * Pure O(1) zero-allocation cache check (LocalVoxelGrid in near field, decaying 8x8x8 sectors in far field).
     * Never allocates BlockPos or queries world lighting.
     */
    public boolean isKnownInCache(int blockX, int blockY, int blockZ) {
        if (voxelGrid.inBounds(blockX, blockY, blockZ)) {
            return voxelGrid.isKnown(blockX, blockY, blockZ);
        }
        return isSectorKnown(blockX, blockY, blockZ);
    }

    /**
     * Column-cached zero-allocation Frontier-Horizon check: caller computes {@code columnSkyY}
     * once per (x, z) column via {@code level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z)}.
     */
    public boolean isKnownOrOpenSky(int blockX, int blockY, int blockZ, int columnSkyY) {
        return isKnownInCache(blockX, blockY, blockZ) || (blockY + 1) >= columnSkyY;
    }

    /**
     * Frontier-Horizon Gate (1x1x1 Near-Field Voxel Precision + Far-Field Sector Fallback + O(1) Column Sky Check):
     * - Inside the 33x25x33 local sliding voxel grid, strictly requires voxel-level observation
     *   (or open sky above), completely eliminating 8x8x8 coarse-sector wall-piercing leaks!
     * - Outside the local window, falls back to decaying 8x8x8 memory sectors or open sky.
     * - Uses O(1) Heightmap column lookup instead of allocating new BlockPos + sky-light engine lookup per voxel.
     */
    public boolean isKnownOrOpenSky(ServerLevel level, int blockX, int blockY, int blockZ) {
        if (isKnownInCache(blockX, blockY, blockZ)) return true;
        if (!level.hasChunk(blockX >> 4, blockZ >> 4)) return false;
        return (blockY + 1) >= level.getHeight(Heightmap.Types.WORLD_SURFACE, blockX, blockZ);
    }

    /** True if the bot recently heard muffled block mutations near {@code pos} and should approach cautiously. */
    public boolean isInAcousticSuspicionZone(BlockPos pos) {
        if (suspicionZones.isEmpty()) return false;
        long now = System.currentTimeMillis();
        for (SuspicionZone z : suspicionZones.values()) {
            if (z.expireAtMs() > now && z.center().distSqr(pos) <= z.radius() * z.radius()) {
                return true;
            }
        }
        return false;
    }

    /** Subjective block query used by Pathfinder: returns remembered state if an unseen mutation occurred. */
    public BlockState getBelievedState(ServerLevel level, BlockPos pos) {
        OverlayEntry entry = unobservedOverlay.get(pos.asLong());
        if (entry != null) {
            if (System.currentTimeMillis() - entry.recordedAtMs() <= OVERLAY_TTL_MS) {
                return entry.believedOldState();
            }
            unobservedOverlay.remove(pos.asLong());
        }
        return level.getBlockState(pos);
    }

    /**
     * Online O(1) Bellman/TD(0) Return-Time Field (16x16 horizontal sectors, zero X-ray).
     * Learns empirical terrain-aware travel times back to homestead from lived locomotion transitions
     * and smoothly decays back to the staleness-inflated Euclidean prior when unvisited.
     */
    public void recordLocomotionReturnTime(
        String dimKey, BlockPos curPos, @Nullable BlockPos homeAnchor, long nowMs
    ) {
        if (homeAnchor == null || dimKey == null) return;
        if (!dimKey.equals(returnTimeDim)
            || returnTimeHomeAnchor == null
            || returnTimeHomeAnchor.distSqr(homeAnchor) > 256.0) {
            returnTimeField.clear();
            returnTimeDim = dimKey;
            returnTimeHomeAnchor = homeAnchor.immutable();
            lastWalkSectorKey = Long.MIN_VALUE;
            lastWalkSectorEnterMs = nowMs;
        }

        long homeKey = packSector16(homeAnchor.getX(), homeAnchor.getZ());
        returnTimeField.put(homeKey, new ReturnTimeEntry(0.0, nowMs));

        long curKey = packSector16(curPos.getX(), curPos.getZ());
        if (lastWalkSectorKey == Long.MIN_VALUE) {
            lastWalkSectorKey = curKey;
            lastWalkSectorEnterMs = nowMs;
            return;
        }
        if (curKey == lastWalkSectorKey) return;

        double elapsedSec = (nowMs - lastWalkSectorEnterMs) / 1000.0;
        long prevKey = lastWalkSectorKey;
        lastWalkSectorKey = curKey;
        lastWalkSectorEnterMs = nowMs;

        // Ignore teleports / stalls / pauses outside plausible 16m sector transit bounds
        if (elapsedSec < 0.25 || elapsedSec > 65.0) return;

        relaxReturnTimeEdge(prevKey, curKey, elapsedSec, nowMs);
        relaxReturnTimeEdge(curKey, prevKey, elapsedSec, nowMs);
    }

    /** Direct edge-relaxation hook (also unit-testable) for Bellman update between two 16x16 sectors. */
    public void relaxReturnTimeBetween(BlockPos fromPos, BlockPos toPos, BlockPos homeAnchor, double elapsedSec, long nowMs) {
        if (homeAnchor == null || elapsedSec <= 0.0) return;
        if (returnTimeHomeAnchor == null || returnTimeHomeAnchor.distSqr(homeAnchor) > 256.0) {
            returnTimeField.clear();
            returnTimeHomeAnchor = homeAnchor.immutable();
        }
        long homeKey = packSector16(homeAnchor.getX(), homeAnchor.getZ());
        returnTimeField.put(homeKey, new ReturnTimeEntry(0.0, nowMs));
        long u = packSector16(fromPos.getX(), fromPos.getZ());
        long v = packSector16(toPos.getX(), toPos.getZ());
        if (u != v) {
            relaxReturnTimeEdge(u, v, elapsedSec, nowMs);
            relaxReturnTimeEdge(v, u, elapsedSec, nowMs);
        }
    }

    private void relaxReturnTimeEdge(long fromKey, long viaKey, double edgeSec, long nowMs) {
        ReturnTimeEntry via = returnTimeField.get(viaKey);
        if (via == null) return;
        double candidate = Math.min(360.0, edgeSec + via.seconds());
        ReturnTimeEntry existing = returnTimeField.get(fromKey);
        double updated;
        if (existing == null) {
            updated = candidate;
        } else if (candidate < existing.seconds()) {
            // Fast relaxation when discovering a faster real-world route
            updated = 0.45 * candidate + 0.55 * existing.seconds();
        } else {
            // Gentle upward adaptation if terrain became slower (e.g. water/detour)
            updated = 0.15 * candidate + 0.85 * existing.seconds();
        }
        if (returnTimeField.size() >= MAX_RETURN_TIME_SECTORS) {
            long cutoff = nowMs - RETURN_TIME_TAU_MS * 2L;
            returnTimeField.entrySet().removeIf(e -> e.getValue().updatedAtMs() < cutoff);
        }
        returnTimeField.put(fromKey, new ReturnTimeEntry(updated, nowMs));
    }

    /**
     * Estimates one-way return travel time in seconds from {@code from} to {@code homeAnchor},
     * coupling empirical Bellman {@code returnTimeField} with time-decaying {@link #sectorStaleness}
     * uncertainty inflation along the route (zero X-ray).
     */
    public double estimateOneWayReturnTimeSec(BlockPos from, BlockPos homeAnchor, long nowMs) {
        if (from == null || homeAnchor == null) return 0.0;
        double dist = Math.sqrt(from.distSqr(homeAnchor));
        if (dist <= 2.5) return 0.0;

        // Sample 5 points along straight bearing to measure route familiarity via decaying sector memory
        double stalenessSum = 0.0;
        final int samples = 5;
        for (int i = 1; i <= samples; i++) {
            double t = i / (double) (samples + 1);
            int sx = (int) Math.round(from.getX() + (homeAnchor.getX() - from.getX()) * t);
            int sy = (int) Math.round(from.getY() + (homeAnchor.getY() - from.getY()) * t);
            int sz = (int) Math.round(from.getZ() + (homeAnchor.getZ() - from.getZ()) * t);
            stalenessSum += sectorStaleness(sx, sy, sz, nowMs);
        }
        double avgStaleness = stalenessSum / samples;
        double priorSec = (dist / 4.3) * (1.0 + 0.65 * avgStaleness);

        if (returnTimeHomeAnchor != null && returnTimeHomeAnchor.distSqr(homeAnchor) <= 256.0) {
            ReturnTimeEntry learned = returnTimeField.get(packSector16(from.getX(), from.getZ()));
            if (learned != null) {
                double ageMs = Math.max(0.0, nowMs - learned.updatedAtMs());
                double freshness = Math.exp(-ageMs / (double) RETURN_TIME_TAU_MS);
                double blended = freshness * learned.seconds() + (1.0 - freshness) * priorSec;
                return Math.max(dist / 5.6, Math.min(360.0, blended));
            }
        }
        return Math.min(360.0, priorSec);
    }

    /**
     * Weber-Fechner logarithmic round-trip commute friction for economic/planning decisions.
     * Eliminates magic distance thresholds while remaining smoothly bounded across extreme distances.
     * (Hard physical survival margins such as oxygen remain strictly linear!)
     */
    public static double computeLogCommuteCost(double oneWaySec) {
        double roundTripSec = Math.max(0.0, 2.0 * oneWaySec);
        return 1.6 * Math.log1p(roundTripSec / 10.0);
    }

    private static long packSector16(int blockX, int blockZ) {
        long sx = ((long) (blockX >> 4)) & 0xFFFFFFFFL;
        long sz = ((long) (blockZ >> 4)) & 0xFFFFFFFFL;
        return (sx << 32) | sz;
    }

    public void invalidateAnthropicAround(BlockPos center) {
        for (int dx = -8; dx <= 8; dx += 4) {
            for (int dy = -4; dy <= 4; dy += 4) {
                for (int dz = -8; dz <= 8; dz += 4) {
                    anthropicCache.remove(packGrid4(center.getX() + dx, center.getY() + dy, center.getZ() + dz));
                }
            }
        }
    }

    /**
     * Player-symmetric open-surface check (replaces SubterraneanNavigator.isOnTrueOpenSurface):
     * Requires sky visibility/high sky light AND at least 2 open cardinal sightlines out 2..3 blocks
     * (so a narrow skylight shaft is NOT mistaken for open surface terrain).
     */
    public boolean isOnTrueOpenSurface(ServerLevel level, BlockPos pos) {
        boolean skyOpen = level.canSeeSky(pos) || level.canSeeSky(pos.above());
        int skyLight = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos);
        if (!skyOpen && skyLight < 13) return false;
        int openSides = 0;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos out1 = pos.relative(d, 2);
            BlockPos out2 = pos.relative(d, 3);
            boolean skyOut = level.canSeeSky(out1.above())
                || level.getBrightness(net.minecraft.world.level.LightLayer.SKY, out1.above()) >= 12;
            boolean passableOut = level.getBlockState(out1.above()).getCollisionShape(level, out1.above()).isEmpty()
                || level.getBlockState(out2.above(2)).getCollisionShape(level, out2.above(2)).isEmpty();
            if (skyOut && passableOut) openSides++;
        }
        return openSides >= 2;
    }

    /**
     * General terrain-agnostic subterranean/deep-pit check (replaces hardcoded y < 56 & 4-ray heuristics).
     * Combines observable sky exposure, sky-light attenuation, and local voxel-grid openness.
     */
    public boolean isSubterranean(ServerLevel level, BlockPos pos) {
        if (isOnTrueOpenSurface(level, pos)) {
            return false;
        }
        int sky = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos);
        int skyAbove = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos.above());
        if (!level.canSeeSky(pos) && Math.max(sky, skyAbove) <= 8) {
            return true;
        }
        // Narrow skylight pit / vertical shaft: sky visible directly overhead, yet observed local openness is low
        return voxelGrid.isInitialized()
            && lastNbv.observedFreeCount() + lastNbv.observedOccupiedCount() >= 40
            && lastNbv.opennessRatio() < 0.30;
    }

    /**
     * Continuous Anthropic Potential Field Phi(pos) in [0, 1] (0 LLM tokens, 0 Ledger dependency, 0 underground X-ray).
     * Combines:
     * 1. Block Craftedness Prior (natural dirt/stone = 0.05 vs planks/bricks/glass = 0.90)
     * 2. Functional Anchor Gaussian Kernel (doors, beds, workstations, lights, chests, Flan claims, /fish home)
     *    including a +4m vertical air envelope over roofs so she NEVER bridges over player roofs!
     * 3. Point-local Geometric Thin-Wall Enclosure (computed uncached so 1 point never pollutes a 64-block packGrid4 cell!).
     */
    public double sampleAnthropicPotential(ServerLevel level, BlockPos pos) {
        long gk = packGrid4(pos.getX(), pos.getY(), pos.getZ());
        Double cached = anthropicCache.get(gk);
        double basePhi;
        if (cached != null) {
            basePhi = cached;
        } else {
            basePhi = computeAnthropicPotentialUncached(level, pos);
            anthropicCache.put(gk, basePhi);
        }
        double thinWall = computeLocalThinPartitionScore(level, pos);
        return UtilityCurves.clamp01(Math.max(basePhi, thinWall));
    }

    private double computeAnthropicPotentialUncached(ServerLevel level, BlockPos pos) {
        double score = 0.0;

        // 1. Flan claim presence & Overworld /fish home proximity (vertical building envelope, NOT a 3D sphere locking caves below!)
        if (CompatBridge.isInsideAnyClaim(level, pos)) {
            score = Math.max(score, 0.85);
        }
        String dimKey = level.dimension().location().toString();
        List<AgentConfig.HomeNode> homes = HomeGravityField.list(dimKey);
        for (AgentConfig.HomeNode h : homes) {
            // Strip Deepseek's own homestead node: self-gravity is NOT another player's anthropic territory!
            if (isSelfHomesteadHomeNode(h)) continue;
            double dx = pos.getX() - h.x;
            double dz = pos.getZ() - h.z;
            double horizSq = dx * dx + dz * dz;
            int dy = pos.getY() - h.y;
            if (horizSq <= h.radius * h.radius && dy >= -8 && dy <= 18) {
                score = Math.max(score, 0.78);
            }
        }

        // 2. Local observed neighborhood scan (step 2 within R=8 horizontally, -4..+2 vertically for roof envelope!)
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        double maxAnchorGauss = 0.0;
        double craftedAccum = 0.0;
        int solidSamples = 0;

        for (int dx = -8; dx <= 8; dx += 2) {
            for (int dz = -8; dz <= 8; dz += 2) {
                for (int dy = -4; dy <= 3; dy += 2) {
                    int sx = pos.getX() + dx;
                    int sy = pos.getY() + dy;
                    int sz = pos.getZ() + dz;
                    // Strictly respect non-X-ray rule: skip unseen underground sectors!
                    if (!isKnownOrOpenSky(level, sx, sy, sz)) continue;

                    mp.set(sx, sy, sz);
                    if (EphemeralBlockTracker.isSelfPlaced(level, mp) || isOwnedHomesteadBlock(mp)) continue;
                    BlockState st = getBelievedState(level, mp);
                    if (st.isAir()) continue;

                    double prior = craftednessPrior(st);
                    if (Math.abs(dx) <= 4 && Math.abs(dz) <= 4) {
                        craftedAccum += prior;
                        solidSamples++;
                    }
                    if (isFunctionalAnchorBlock(st) || prior >= 0.85) {
                        // Asymmetric vertical sigma: dy < 0 means anchor is BELOW pos (protects roof air envelope!)
                        double horizSq = dx * dx + dz * dz;
                        double vertWeight = (dy < 0) ? 0.55 : 1.4;
                        double dist2 = horizSq + (dy * dy * vertWeight);
                        double g = Math.exp(-dist2 / 42.0) * (isFunctionalAnchorBlock(st) ? 0.95 : 0.78);
                        if (g > maxAnchorGauss) maxAnchorGauss = g;
                    }
                }
            }
        }

        score = Math.max(score, maxAnchorGauss);
        if (solidSamples > 0) {
            score = Math.max(score, Math.min(0.88, (craftedAccum / solidSamples) * 1.15));
        }

        return UtilityCurves.clamp01(score);
    }

    /**
     * Point-local thin-wall check (never written into 4x4x4 packGrid4 cache, strictly gated by isKnownOrOpenSky,
     * and excludes raw natural stone/deepslate/dirt cave pillars unless paired with an artificial roof/wall).
     */
    private double computeLocalThinPartitionScore(ServerLevel level, BlockPos pos) {
        if (!isKnownOrOpenSky(level, pos.getX(), pos.getY(), pos.getZ())) return 0.0;
        if (EphemeralBlockTracker.isSelfPlaced(level, pos) || isOwnedHomesteadBlock(pos)) return 0.0;
        BlockState here = getBelievedState(level, pos);
        if (here.isAir() || here.getCollisionShape(level, pos).isEmpty()) return 0.0;

        BlockPos n = pos.north();
        BlockPos s = pos.south();
        BlockPos e = pos.east();
        BlockPos w = pos.west();
        BlockPos up = pos.above();
        if (!isKnownOrOpenSky(level, up.getX(), up.getY(), up.getZ())) return 0.0;

        boolean openN = isKnownOrOpenSky(level, n.getX(), n.getY(), n.getZ()) && getBelievedState(level, n).isAir();
        boolean openS = isKnownOrOpenSky(level, s.getX(), s.getY(), s.getZ()) && getBelievedState(level, s).isAir();
        boolean openE = isKnownOrOpenSky(level, e.getX(), e.getY(), e.getZ()) && getBelievedState(level, e).isAir();
        boolean openW = isKnownOrOpenSky(level, w.getX(), w.getY(), w.getZ()) && getBelievedState(level, w).isAir();
        boolean isThinPartition = (openN && openS) || (openE && openW);
        if (!isThinPartition || getBelievedState(level, up).isAir()) return 0.0;

        // Avoid misclassifying natural cave rock pillars/ridges as artificial walls
        double prior = Math.max(craftednessPrior(here), craftednessPrior(getBelievedState(level, up)));
        if (prior >= 0.30) {
            return 0.68;
        }
        // Pure-dirt/earth matchbox wall: require flat sky-blocking roof or horizontal wall continuity
        if (!level.canSeeSky(pos) && (here.is(Blocks.DIRT) || here.is(Blocks.COARSE_DIRT))) {
            BlockPos sideA = (openN && openS) ? e : n;
            BlockPos sideB = (openN && openS) ? w : s;
            boolean flatWall = isKnownOrOpenSky(level, sideA.getX(), sideA.getY(), sideA.getZ())
                && isKnownOrOpenSky(level, sideB.getX(), sideB.getY(), sideB.getZ())
                && getBelievedState(level, sideA).is(here.getBlock())
                && getBelievedState(level, sideB).is(here.getBlock());
            if (flatWall) return 0.56;
        }
        return 0.0;
    }

    public static double craftednessPrior(BlockState state) {
        if (state.isAir()) return 0.0;
        Block b = state.getBlock();
        Double cached = CRAFTEDNESS_CACHE.get(b);
        if (cached != null) return cached;
        double val = computeCraftednessPrior(state, b);
        CRAFTEDNESS_CACHE.put(b, val);
        return val;
    }

    private static double computeCraftednessPrior(BlockState state, Block b) {
        if (isFunctionalAnchorBlock(state)) return 1.0;
        // A lone torch in a cave is a weak explorer trace, NOT a standalone player residence!
        if (b instanceof TorchBlock) return 0.15;
        if (b instanceof SlabBlock || b instanceof StairBlock || b instanceof TrapDoorBlock || b instanceof FenceGateBlock) {
            return 0.92;
        }
        if (state.is(BlockTags.PLANKS) || state.is(BlockTags.WOOL) || state.is(BlockTags.TERRACOTTA)
            || state.is(BlockTags.WALLS) || state.is(BlockTags.FENCES) || state.is(BlockTags.RAILS)) {
            return 0.92;
        }
        String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
        if (id.contains("brick") || id.contains("concrete") || id.contains("glass") || id.contains("quartz")
            || id.contains("polished") || id.contains("chiseled") || id.contains("tiles") || id.contains("copper")) {
            return 0.90;
        }
        if (b == Blocks.COBBLESTONE || b == Blocks.COBBLED_DEEPSLATE || state.is(BlockTags.LOGS)) {
            return 0.32;
        }
        return 0.04; // Natural dirt, grass, stone, deepslate, sand, gravel, leaves
    }

    public static boolean isFunctionalAnchorBlock(BlockState state) {
        if (state.isAir()) return false;
        if (state.hasBlockEntity()) return true;
        Block b = state.getBlock();
        return b instanceof CraftingTableBlock
            || b instanceof AnvilBlock
            || b instanceof GrindstoneBlock
            || b instanceof StonecutterBlock
            || b instanceof LoomBlock
            || b instanceof CartographyTableBlock
            || b instanceof SmithingTableBlock
            || b instanceof NoteBlock
            || b instanceof DoorBlock
            || b instanceof BedBlock
            || b instanceof TrapDoorBlock
            || b instanceof LanternBlock
            || b instanceof RedstoneLampBlock
            || b instanceof ButtonBlock
            || b instanceof LeverBlock
            || b instanceof BellBlock
            || b instanceof ComposterBlock;
    }

    private static float MthClamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
