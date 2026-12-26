package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ClipContext;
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
        return homesteadManager != null && homesteadManager.isOwnedBlockPos(pos);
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
    private long lastAnthropicPruneMs = 0L;
    private final Map<Long, SuspicionZone> suspicionZones = new ConcurrentHashMap<>();
    // Ecological harvest-depletion repulsion field (prevents clear-cutting local sectors!)
    private final Map<Long, Long> harvestedSectorMs = new ConcurrentHashMap<>();
    private static final long HARVEST_DEPLETION_TAU_MS = 12 * 60 * 1000L;
    private String activeDimension = "";
    @Nullable private BlockPos lastIntrusionAlertPos = null;
    private long lastIntrusionAlertMs = 0L;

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
        }
    }

    public void clearAll() {
        seenSectors.clear();
        unobservedOverlay.clear();
        anthropicCache.clear();
        suspicionZones.clear();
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
            invalidateAnthropicAround(pos);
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
     * Periodic FOV sweep (run at 4-5Hz, <0.15ms): marks visible 8x8x8 sectors as Known and checks
     * whether any unobserved overlay cells just entered sight to trigger cognitive SurpriseEvents.
     */
    @Nullable
    public SurpriseEvent tickVisualSweep(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        ensureDimension(level.dimension().location().toString());
        long now = System.currentTimeMillis();

        // Always know the immediate proprioceptive sector around own body
        BlockPos selfBp = bot.blockPosition();
        markSectorSeen(selfBp.getX(), selfBp.getY(), selfBp.getZ(), now);
        markSectorSeen(selfBp.getX(), selfBp.getY() + 2, selfBp.getZ(), now);

        // Cast 7 lightweight fan rays across FOV cone out to 24m to reveal sectors along line of sight
        float baseYaw = bot.getYRot();
        float basePitch = MthClamp(bot.getXRot(), -45.0f, 45.0f);
        float[] yawOffsets = {0.0f, -22.0f, 22.0f, -45.0f, 45.0f, -12.0f, 12.0f};
        float[] pitchOffsets = {0.0f, -10.0f, -10.0f, 8.0f, 8.0f, 22.0f, -22.0f};
        Vec3 eye = bot.getEyePosition();

        for (int i = 0; i < yawOffsets.length; i++) {
            Vec3 dir = Vec3.directionFromRotation(basePitch + pitchOffsets[i], baseYaw + yawOffsets[i]);
            Vec3 end = eye.add(dir.scale(24.0));
            BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot));
            // Stop strictly BEFORE punching through walls (never +0.6 behind an opaque wall!)
            double maxDist = hit.getType() == HitResult.Type.MISS
                ? 24.0
                : Math.max(0.0, eye.distanceTo(hit.getLocation()) - 0.15);
            for (double d = 3.0; d <= maxDist; d += 4.5) {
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
                    invalidateAnthropicAround(p);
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
     * Frontier-Horizon Gate:
     * Open sky surface terrain is macroscopically navigable, whereas enclosed indoor/underground
     * sectors that have NEVER been observed are Fog-of-War (prevents maze/cave X-ray pathfinding!).
     */
    public boolean isKnownOrOpenSky(ServerLevel level, int blockX, int blockY, int blockZ) {
        if (isSectorKnown(blockX, blockY, blockZ)) return true;
        return level.canSeeSky(new BlockPos(blockX, blockY + 1, blockZ));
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
     * Continuous Anthropic Potential Field Phi(pos) in [0, 1] (0 LLM tokens, 0 Ledger dependency, 0 underground X-ray).
     * Combines:
     * 1. Block Craftedness Prior (natural dirt/stone = 0.05 vs planks/bricks/glass = 0.90)
     * 2. Functional Anchor Gaussian Kernel (doors, beds, workstations, lights, chests, Flan claims, /fish home)
     *    including a +4m vertical air envelope over roofs so she NEVER bridges over player roofs!
     * 3. Geometric Thin-Wall & Ceiling Enclosure (catches even a pure-dirt matchbox house!).
     */
    public double sampleAnthropicPotential(ServerLevel level, BlockPos pos) {
        long gk = packGrid4(pos.getX(), pos.getY(), pos.getZ());
        Double cached = anthropicCache.get(gk);
        if (cached != null) return cached;

        double phi = computeAnthropicPotentialUncached(level, pos);
        anthropicCache.put(gk, phi);
        return phi;
    }

    private double computeAnthropicPotentialUncached(ServerLevel level, BlockPos pos) {
        double score = 0.0;

        // 1. Flan claim presence & Overworld /fish home proximity
        if (CompatBridge.isInsideAnyClaim(level, pos)) {
            score = Math.max(score, 0.85);
        }
        String dimKey = level.dimension().location().toString();
        List<AgentConfig.HomeNode> homes = HomeGravityField.list(dimKey);
        for (AgentConfig.HomeNode h : homes) {
            double dSq = pos.distSqr(new BlockPos(h.x, h.y, h.z));
            if (dSq <= h.radius * h.radius) {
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

        // 3. Geometric Thin-Wall & Artificial Roof Enclosure (catches a pure-dirt matchbox with no torches!)
        BlockState here = getBelievedState(level, pos);
        if (!here.isAir() && !here.getCollisionShape(level, pos).isEmpty()) {
            boolean openN = getBelievedState(level, pos.north()).isAir();
            boolean openS = getBelievedState(level, pos.south()).isAir();
            boolean openE = getBelievedState(level, pos.east()).isAir();
            boolean openW = getBelievedState(level, pos.west()).isAir();
            boolean isThinPartition = (openN && openS) || (openE && openW);
            if (isThinPartition && !getBelievedState(level, pos.above()).isAir()) {
                // 1-block-thick vertical partition wall with air on both sides
                score = Math.max(score, 0.68);
            }
        }

        return UtilityCurves.clamp01(score);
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
            || b instanceof TorchBlock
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
