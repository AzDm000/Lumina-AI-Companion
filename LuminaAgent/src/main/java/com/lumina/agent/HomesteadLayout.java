package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.EnchantingTableBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.SmithingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * First-Principles Mutable Homestead Envelope & Vanilla-Physics Station Model.
 *
 * <p>Replaces rigid 5x5 blueprints and multi-room annex wings with three minimal, orthogonal invariants:
 * <ol>
 *   <li><b>Single Mutable Axis-Aligned Envelope</b> ({@link RoomVolume}): supports free-aspect initial
 *       planar footprints (e.g. 5x5, 5x7, 7x5, 7x7) and seamless in-place length/width/height expansion
 *       with build-outer-shell-first / carve-old-partition-wall-second safety.</li>
 *   <li><b>Vanilla-Exact Storage Column Physics</b> ({@link #canPlaceBlockAtColumn}): derives vertical
 *       {@code 1 x 1 x H} storage stacking directly from Minecraft 1.21.4's own
 *       {@code BlockState.isRedstoneConductor} — automatically allowing Chest-on-Chest up to {@code H-1}
 *       under a solid roof, full-height {@code H}-layer Barrel columns flush against a solid ceiling,
 *       and forbidding Barrel-on-Chest which would lock the lower Chest!</li>
 *   <li><b>Polymorphic Capability Registry & Subjective L3 Beliefs</b>: zero-X-ray container accounting
 *       that plugs in arbitrary vanilla workstations with zero bespoke fields.</li>
 * </ol></p>
 */
public final class HomesteadLayout {
    private HomesteadLayout() {}

    /** Maximum outer horizontal span (e.g. 13 blocks outer = 11 blocks interior width/length). */
    public static final int MAX_ENVELOPE_SPAN = 12;
    /** Maximum interior ceiling height (dyMax - dyMin <= 4). */
    public static final int MAX_INTERIOR_HEIGHT = 4;

    public enum StationCapability {
        STORAGE,
        CRAFTING,
        SMELTING,
        SLEEP,
        CAMPFIRE,
        UTILITY
    }

    public enum CellRole {
        OUTSIDE,
        INTERIOR,
        DOORWAY,
        FLOOR,
        WALL,
        ROOF
    }

    public record StationFootprint(
        int width,
        int length,
        boolean needsOpenLidAbove,
        boolean allowStackVertical,
        int minDy,
        int maxDy
    ) {}

    public record LocalBounds(int uMin, int uMax, int dyMin, int dyMax, int vMin, int vMax) {}

    /**
     * In-place expansion candidate for the single mutable homestead envelope.
     * {@code oldPartitionCells} lists local {@code (u, dy, v)} cells of the old exterior wall/roof
     * that become interior once the new outer shell closes and should be carved away ONLY AFTER closure.
     */
    public record ExpansionCandidate(
        String label,
        RoomVolume expanded,
        List<int[]> oldPartitionCells,
        boolean shiftsDoorway
    ) {}

    public static final class RoomVolume {
        public String id = "core";
        public String role = "CORE_LIVING";
        public int uMin = -2;
        public int uMax = 2;
        public int dyMin = 0;
        public int dyMax = 3;
        public int vMin = -2;
        public int vMax = 2;

        public RoomVolume() {}

        public RoomVolume(String id, String role, int uMin, int uMax, int dyMin, int dyMax, int vMin, int vMax) {
            this.id = id;
            this.role = role;
            this.uMin = uMin;
            this.uMax = uMax;
            this.dyMin = dyMin;
            this.dyMax = dyMax;
            this.vMin = vMin;
            this.vMax = vMax;
        }

        public int outerWidthU() { return uMax - uMin + 1; }
        public int outerLengthV() { return vMax - vMin + 1; }
        public int interiorHeight() { return dyMax - dyMin; }

        public boolean isWithinEnvelope(int u, int dy, int v) {
            return u >= uMin && u <= uMax && v >= vMin && v <= vMax && dy >= dyMin - 1 && dy <= dyMax;
        }

        public boolean isStrictlyInterior(int u, int dy, int v) {
            return u > uMin && u < uMax && v > vMin && v < vMax && dy >= dyMin && dy < dyMax;
        }

        public boolean isOnFloor(int u, int dy, int v) {
            return dy == dyMin - 1 && u >= uMin && u <= uMax && v >= vMin && v <= vMax;
        }

        public boolean isOnRoof(int u, int dy, int v) {
            return dy == dyMax && u >= uMin && u <= uMax && v >= vMin && v <= vMax;
        }

        public boolean isOnWall(int u, int dy, int v) {
            if (dy < dyMin || dy >= dyMax) return false;
            if (u < uMin || u > uMax || v < vMin || v > vMax) return false;
            return u == uMin || u == uMax || v == vMin || v == vMax;
        }
    }

    public static final class StationRecord {
        public String id = "";
        public HomesteadManager.PosDto pos;
        @Nullable public HomesteadManager.PosDto secondaryPos;
        public String capability = StationCapability.UTILITY.name();
        public String blockId = "";

        public StationRecord() {}

        public StationRecord(
            String id, BlockPos pos, @Nullable BlockPos secondaryPos, StationCapability cap, String blockId
        ) {
            this.id = id;
            this.pos = new HomesteadManager.PosDto(pos);
            this.secondaryPos = secondaryPos != null ? new HomesteadManager.PosDto(secondaryPos) : null;
            this.capability = cap.name();
            this.blockId = blockId;
        }

        public StationCapability capabilityEnum() {
            try {
                return StationCapability.valueOf(capability);
            } catch (Exception ignored) {
                return StationCapability.UTILITY;
            }
        }

        public boolean occupies(BlockPos p) {
            if (pos != null && pos.x == p.getX() && pos.y == p.getY() && pos.z == p.getZ()) return true;
            return secondaryPos != null && secondaryPos.x == p.getX() && secondaryPos.y == p.getY() && secondaryPos.z == p.getZ();
        }
    }

    public static final class ContainerBelief {
        public Map<String, Integer> items = new LinkedHashMap<>();
        public int usedSlots = 0;
        public int totalSlots = 27;
        public long lastAuditedMs = 0L;

        public ContainerBelief() {}

        public ContainerBelief(Map<String, Integer> items, int usedSlots, int totalSlots, long lastAuditedMs) {
            this.items = new LinkedHashMap<>(items);
            this.usedSlots = usedSlots;
            this.totalSlots = Math.max(1, totalSlots);
            this.lastAuditedMs = lastAuditedMs;
        }

        public int freeSlots() {
            return Math.max(0, totalSlots - usedSlots);
        }

        public double occupancy() {
            return totalSlots > 0 ? (double) usedSlots / totalSlots : 1.0;
        }
    }

    /** Polymorphically classifies a Minecraft Block into a homestead capability (null if not a functional station). */
    @Nullable
    public static StationCapability classifyBlock(Block b) {
        if (b instanceof ChestBlock || b instanceof BarrelBlock) return StationCapability.STORAGE;
        if (b instanceof CraftingTableBlock) return StationCapability.CRAFTING;
        if (b instanceof AbstractFurnaceBlock) return StationCapability.SMELTING;
        if (b instanceof BedBlock) return StationCapability.SLEEP;
        if (b instanceof CampfireBlock) return StationCapability.CAMPFIRE;
        if (b instanceof AnvilBlock
            || b instanceof GrindstoneBlock
            || b instanceof StonecutterBlock
            || b instanceof SmithingTableBlock
            || b instanceof LoomBlock
            || b instanceof CartographyTableBlock
            || b instanceof EnchantingTableBlock
            || b instanceof BrewingStandBlock
            || b instanceof ComposterBlock) {
            return StationCapability.UTILITY;
        }
        return null;
    }

    /**
     * Polymorphic spatial placement constraints derived directly from the block type.
     * Note: Both Chests and Barrels allow vertical stacking — exact legal column stacking is enforced
     * physically by {@link #canPlaceBlockAtColumn} using Minecraft's own {@code isRedstoneConductor}!
     */
    public static StationFootprint footprintOf(Block b) {
        if (b instanceof ChestBlock) {
            // Chests can stack Chest-on-Chest up to dyMax-2 under solid roofs (or dyMax-1 under slab/glass roofs)
            return new StationFootprint(1, 1, true, true, 0, MAX_INTERIOR_HEIGHT - 1);
        }
        if (b instanceof BarrelBlock) {
            // Barrels open beneath solid ceilings (full 1 x 1 x H column flush to roof)
            return new StationFootprint(1, 1, false, true, 0, MAX_INTERIOR_HEIGHT - 1);
        }
        if (b instanceof AbstractFurnaceBlock) {
            return new StationFootprint(1, 1, false, true, 0, 1);
        }
        if (b instanceof BedBlock) {
            return new StationFootprint(1, 2, true, false, 0, 0);
        }
        return new StationFootprint(1, 1, false, false, 0, 0);
    }

    /**
     * Exact Vanilla Minecraft 1.21.4 Vertical Column Stacking Invariant (verified from ChestBlock bytecode):
     * <ol>
     *   <li><b>Self-Openable</b>: if {@code candidate} requires an open lid ({@code ChestBlock}),
     *       {@code aboveState} (whether world block OR planned roof shell) MUST satisfy
     *       {@code !aboveState.isRedstoneConductor(...)}.</li>
     *   <li><b>Below-Preservation</b>: if {@code belowState} requires an open lid ({@code ChestBlock}),
     *       {@code candidate} itself MUST satisfy {@code !candidateState.isRedstoneConductor(...)}.
     *       (Allows Chest-on-Chest; strictly forbids Barrel-on-Chest which would lock the lower Chest!)</li>
     * </ol>
     */
    public static boolean canPlaceBlockAtColumn(
        BlockGetter level, BlockPos pos, BlockState candidateState,
        @Nullable BlockState belowState, @Nullable BlockState aboveState
    ) {
        Block candBlock = candidateState.getBlock();
        // 1. Self-openable check (ChestBlock.isBlockedChestByBlock == above.isRedstoneConductor)
        if (candBlock instanceof ChestBlock && aboveState != null && !aboveState.isAir()) {
            if (aboveState.isRedstoneConductor(level, pos.above())) {
                return false;
            }
        }
        // 2. Below-preservation check:
        //    - Never place a redstone-conducting block (Barrel, Furnace, Planks) directly on top of a Chest!
        //    - Never stack ANY block directly on top of a Bed (or other non-Chest block requiring open headroom above)!
        if (belowState != null && !belowState.isAir()) {
            Block belowBlock = belowState.getBlock();
            if (belowBlock instanceof ChestBlock) {
                if (candidateState.isRedstoneConductor(level, pos)) {
                    return false;
                }
            } else if (footprintOf(belowBlock).needsOpenLidAbove()) {
                return false;
            }
        }
        return true;
    }

    /** Convenience overload for pure unit testing without a live ServerLevel. */
    public static boolean canPlaceBlockAtColumn(
        Block candidate, @Nullable Block belowBlock, @Nullable Block aboveBlock
    ) {
        return canPlaceBlockAtColumn(
            EmptyBlockGetter.INSTANCE,
            BlockPos.ZERO,
            candidate.defaultBlockState(),
            belowBlock != null ? belowBlock.defaultBlockState() : Blocks.AIR.defaultBlockState(),
            aboveBlock != null ? aboveBlock.defaultBlockState() : Blocks.AIR.defaultBlockState()
        );
    }

    public static String posKey(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    public static RoomVolume defaultCoreRoom(int hw, int fd, int bd, int rd) {
        return new RoomVolume("core", "CORE_LIVING", -hw, hw, 0, rd, -fd, bd);
    }

    /** Collapses any legacy multi-room list into one canonical mutable envelope. */
    public static RoomVolume collapseToSingleEnvelope(List<RoomVolume> rooms) {
        if (rooms == null || rooms.isEmpty()) {
            return defaultCoreRoom(2, 2, 2, 3);
        }
        if (rooms.size() == 1) {
            return rooms.get(0);
        }
        int uMin = Integer.MAX_VALUE, uMax = Integer.MIN_VALUE;
        int dyMin = Integer.MAX_VALUE, dyMax = Integer.MIN_VALUE;
        int vMin = Integer.MAX_VALUE, vMax = Integer.MIN_VALUE;
        for (RoomVolume r : rooms) {
            if (r == null) continue;
            if (r.uMin < uMin) uMin = r.uMin;
            if (r.uMax > uMax) uMax = r.uMax;
            if (r.dyMin < dyMin) dyMin = r.dyMin;
            if (r.dyMax > dyMax) dyMax = r.dyMax;
            if (r.vMin < vMin) vMin = r.vMin;
            if (r.vMax > vMax) vMax = r.vMax;
        }
        return new RoomVolume("core", "CORE_LIVING", uMin, uMax, Math.max(0, dyMin), Math.max(3, dyMax), vMin, vMax);
    }

    public static LocalBounds computeUnionBounds(List<RoomVolume> rooms) {
        RoomVolume env = collapseToSingleEnvelope(rooms);
        return new LocalBounds(env.uMin, env.uMax, env.dyMin - 1, env.dyMax, env.vMin, env.vMax);
    }

    /** Classifies any local cell {@code (u, dy, v)} against the single mutable homestead envelope. */
    public static CellRole classifyLocalCell(List<RoomVolume> rooms, int u, int dy, int v) {
        if (rooms == null || rooms.isEmpty()) return CellRole.OUTSIDE;
        return classifyLocalCell(rooms.get(0), u, dy, v);
    }

    public static CellRole classifyLocalCell(RoomVolume env, int u, int dy, int v) {
        if (env == null) return CellRole.OUTSIDE;
        // Doorway stays aligned at u = clamp(0, uMin+1..uMax-1) on the front wall v = env.vMin
        int doorU = Math.max(env.uMin + 1, Math.min(env.uMax - 1, 0));
        if (u == doorU && v == env.vMin && dy >= env.dyMin && dy <= env.dyMin + 1) {
            return CellRole.DOORWAY;
        }
        if (env.isStrictlyInterior(u, dy, v)) return CellRole.INTERIOR;
        if (env.isOnFloor(u, dy, v)) return CellRole.FLOOR;
        if (env.isOnRoof(u, dy, v)) return CellRole.ROOF;
        if (env.isOnWall(u, dy, v)) return CellRole.WALL;
        return CellRole.OUTSIDE;
    }

    /**
     * Generates in-place length/width/height expansion candidates for the single mutable envelope:
     * - Horizontal +2 outward along -U (left), +U (right), +V (back), and -V (front as lower-priority fallback);
     * - Vertical +1 roof raise (up to MAX_INTERIOR_HEIGHT=4) unlocking an extra full layer on every storage column.
     * Each candidate carries the exact list of old partition wall/roof cells to carve AFTER the new outer shell closes.
     */
    public static List<ExpansionCandidate> generateInPlaceExpansions(RoomVolume env) {
        if (env == null) return List.of();
        List<ExpansionCandidate> out = new ArrayList<>();
        int step = 2;

        // 1. Expand Left (-U)
        if ((env.uMax - (env.uMin - step)) <= MAX_ENVELOPE_SPAN) {
            RoomVolume exp = new RoomVolume(env.id, env.role, env.uMin - step, env.uMax, env.dyMin, env.dyMax, env.vMin, env.vMax);
            List<int[]> oldWall = new ArrayList<>();
            for (int dy = env.dyMin; dy < env.dyMax; dy++) {
                for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                    oldWall.add(new int[]{env.uMin, dy, v});
                }
            }
            out.add(new ExpansionCandidate("EXPAND_LEFT", exp, oldWall, false));
        }

        // 2. Expand Right (+U)
        if (((env.uMax + step) - env.uMin) <= MAX_ENVELOPE_SPAN) {
            RoomVolume exp = new RoomVolume(env.id, env.role, env.uMin, env.uMax + step, env.dyMin, env.dyMax, env.vMin, env.vMax);
            List<int[]> oldWall = new ArrayList<>();
            for (int dy = env.dyMin; dy < env.dyMax; dy++) {
                for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                    oldWall.add(new int[]{env.uMax, dy, v});
                }
            }
            out.add(new ExpansionCandidate("EXPAND_RIGHT", exp, oldWall, false));
        }

        // 3. Expand Back (+V)
        if (((env.vMax + step) - env.vMin) <= MAX_ENVELOPE_SPAN) {
            RoomVolume exp = new RoomVolume(env.id, env.role, env.uMin, env.uMax, env.dyMin, env.dyMax, env.vMin, env.vMax + step);
            List<int[]> oldWall = new ArrayList<>();
            for (int dy = env.dyMin; dy < env.dyMax; dy++) {
                for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                    oldWall.add(new int[]{u, dy, env.vMax});
                }
            }
            out.add(new ExpansionCandidate("EXPAND_BACK", exp, oldWall, false));
        }

        // 4. Expand Front (-V, shifts doorway outward cleanly after new front wall is sealed)
        if ((env.vMax - (env.vMin - step)) <= MAX_ENVELOPE_SPAN) {
            RoomVolume exp = new RoomVolume(env.id, env.role, env.uMin, env.uMax, env.dyMin, env.dyMax, env.vMin - step, env.vMax);
            List<int[]> oldWall = new ArrayList<>();
            for (int dy = env.dyMin; dy < env.dyMax; dy++) {
                for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                    oldWall.add(new int[]{u, dy, env.vMin});
                }
            }
            out.add(new ExpansionCandidate("EXPAND_FRONT", exp, oldWall, true));
        }

        // 5. Raise Roof (+Y up to MAX_INTERIOR_HEIGHT) — unlocks 1 extra vertical storage layer on every wall column!
        if (env.interiorHeight() < MAX_INTERIOR_HEIGHT) {
            RoomVolume exp = new RoomVolume(env.id, env.role, env.uMin, env.uMax, env.dyMin, env.dyMax + 1, env.vMin, env.vMax);
            List<int[]> oldRoof = new ArrayList<>();
            for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                    oldRoof.add(new int[]{u, env.dyMax, v});
                }
            }
            out.add(new ExpansionCandidate("RAISE_ROOF", exp, oldRoof, false));
        }

        return out;
    }

    /** True if {@code (u, v)} is along an interior wall face of {@code room} (optimal for compact wall-hugging columns). */
    public static boolean isWallHuggingInterior(RoomVolume room, int u, int v) {
        return u == room.uMin + 1 || u == room.uMax - 1 || v == room.vMin + 1 || v == room.vMax - 1;
    }

    /** Finds a solid adjacent wall face suitable for mounting a wall torch at {@code (u, dy, v)} inside {@code rooms}. */
    @Nullable
    public static Direction findWallTorchSupportDir(List<RoomVolume> rooms, Direction outward, int u, int dy, int v) {
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        Direction right = outward.getClockWise();
        Direction back = outward.getOpposite();
        Direction[] worldDirs = {right, right.getOpposite(), back, outward};
        for (int i = 0; i < 4; i++) {
            CellRole adjRole = classifyLocalCell(rooms, u + offsets[i][0], dy, v + offsets[i][1]);
            if (adjRole == CellRole.WALL) {
                return worldDirs[i];
            }
        }
        return null;
    }
}
