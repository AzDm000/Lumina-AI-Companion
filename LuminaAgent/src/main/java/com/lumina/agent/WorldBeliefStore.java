package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BlastFurnaceBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified Single Source of Truth for Resource Beliefs, In-Transit Smelting, External Furnace Occupancy,
 * and Zero-X-Ray Workstation Discovery.
 *
 * <p>Replaces fragmented belief queries and duplicated {@code knownOccupiedFurnaces} / {@code findNearbyBlock}
 * copies across {@link HomesteadManager}, {@link TechTreePlanner}, {@link FoodProvisioner}, and
 * {@link AutonomyEngine}.</p>
 */
public final class WorldBeliefStore {

    public enum StockState {
        AVAILABLE_STOCK,
        IN_TRANSIT_SMELTING,
        OCCUPIED_BY_OTHER
    }

    public enum WorkstationKind {
        CRAFTING_TABLE,
        FURNACE_ANY,
        FURNACE_FOOD,
        LIT_CAMPFIRE
    }

    public record SmeltTransitSummary(
        int finishedOutputCount,
        int rawInputCount,
        int estimatedEtaTicks
    ) {
        public int totalAvailableOrPending() {
            return finishedOutputCount + rawInputCount;
        }
    }

    /** Physically observed contents of an active field furnace (zero X-Ray: only updated while menu is open). */
    public record FieldFurnaceBelief(
        String dimension,
        BlockPos pos,
        Map<String, Integer> items,
        boolean lit,
        long updatedAtMs
    ) {}

    /** Minimum-cost in-transit smelting site across active field furnaces and owned home furnaces. */
    public record PendingSmeltChoice(
        SmeltTransitSummary summary,
        @Nullable BlockPos furnacePos,
        boolean isHomeFurnace,
        double accessCost
    ) {}

    private record WorkstationCacheKey(WorkstationKind kind, int radius) {}

    private record WorkstationCacheEntry(
        String dim,
        int ox,
        int oy,
        int oz,
        long gameTick,
        @Nullable BlockPos ownedSessionPos,
        @Nullable BlockPos result
    ) {}

    private static final long DEFAULT_OCCUPIED_TTL_MS = 180_000L;
    private static final long WORKSTATION_CACHE_TTL_TICKS = 10L;
    private static final double FIELD_SMELT_MAX_TRAVEL = 56.0;

    private final HomesteadManager homesteadManager;
    private final Map<BlockPos, Long> occupiedByOtherFurnaces = new ConcurrentHashMap<>();
    private final Map<BlockPos, FieldFurnaceBelief> fieldFurnaceBeliefs = new ConcurrentHashMap<>();
    private final Map<WorkstationCacheKey, WorkstationCacheEntry> workstationCache = new ConcurrentHashMap<>();

    public WorldBeliefStore(HomesteadManager homesteadManager) {
        this.homesteadManager = homesteadManager;
    }

    /** Invalidates cached 3D workstation discovery entries whenever blocks mutate or workstations change. */
    public void invalidateWorkstationCache() {
        workstationCache.clear();
    }

    // Event-driven Zero-X-Ray spatial index of visually observed workstations (replaces 63,878-voxel decide scan!)
    private final Map<BlockPos, WorkstationKind> observedWorkstations = new java.util.concurrent.ConcurrentHashMap<>();

    /** Records or removes a visually observed workstation block (invoked by SubjectiveWorldView DDA & mutations). */
    public void recordObservedWorkstation(@Nullable BlockPos pos, @Nullable BlockState st) {
        if (pos == null) return;
        WorkstationKind detected = classifyObservedWorkstation(st);
        if (detected != null) {
            if (observedWorkstations.size() >= 128 && !observedWorkstations.containsKey(pos)) {
                var it = observedWorkstations.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
            }
            observedWorkstations.put(pos.immutable(), detected);
        } else {
            observedWorkstations.remove(pos);
        }
    }

    @Nullable
    private static WorkstationKind classifyObservedWorkstation(@Nullable BlockState st) {
        if (st == null || st.isAir()) return null;
        var b = st.getBlock();
        if (b instanceof CraftingTableBlock) return WorkstationKind.CRAFTING_TABLE;
        if (b instanceof AbstractFurnaceBlock) return WorkstationKind.FURNACE_ANY;
        if (b instanceof CampfireBlock) return WorkstationKind.LIT_CAMPFIRE;
        return null;
    }

    /** Hook invoked on observed block mutation to invalidate workstation cache and drop broken field furnaces. */
    public void onObservedBlockMutated(@Nullable BlockPos pos, @Nullable BlockState newState) {
        workstationCache.clear();
        recordObservedWorkstation(pos, newState);
        if (pos != null && (newState == null || !(newState.getBlock() instanceof AbstractFurnaceBlock))) {
            fieldFurnaceBeliefs.remove(pos);
        }
    }

    /**
     * Unified Zero-X-Ray Furnace Belief Sync (Home + Field):
     * Immediately persists physically observed slot contents during paced furnace interactions (right after
     * inserting raw ore in Op 2, before Op 3 loads fuel!) so inventory conservation never drops to zero mid-session.
     */
    public void syncOpenedFurnaceBelief(@Nullable ServerLevel level, @Nullable BlockPos pos, @Nullable AbstractFurnaceBlockEntity fbe) {
        if (pos == null || fbe == null) return;
        if (homesteadManager != null && homesteadManager.isOwnedSmeltingPos(pos)) {
            homesteadManager.syncOpenedFurnaceBelief(pos, fbe);
            fieldFurnaceBeliefs.remove(pos);
            return;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int s = 0; s < 3; s++) {
            ItemStack st = fbe.getItem(s);
            if (!st.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                counts.merge(id, st.getCount(), Integer::sum);
            }
        }
        boolean lit = level != null && level.hasChunkAt(pos)
            && level.getBlockState(pos).getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
        String dim = level != null ? level.dimension().location().toString() : "minecraft:overworld";
        syncFieldFurnaceCounts(dim, pos, counts, lit, System.currentTimeMillis());
    }

    /** Pure-logic setter for unit tests and internal sync of field furnace slot counts. */
    void syncFieldFurnaceCounts(
        String dim, BlockPos pos, @Nullable Map<String, Integer> counts, boolean lit, long nowMs
    ) {
        if (pos == null) return;
        if (counts == null || counts.isEmpty()) {
            fieldFurnaceBeliefs.remove(pos);
            return;
        }
        fieldFurnaceBeliefs.put(pos.immutable(),
            new FieldFurnaceBelief(dim, pos.immutable(), Map.copyOf(counts), lit, nowMs));
    }

    /** Removes a field furnace's in-transit belief when reclaimed, destroyed, or invalidated. */
    public void forgetFieldFurnace(@Nullable BlockPos pos) {
        if (pos != null) {
            fieldFurnaceBeliefs.remove(pos);
            workstationCache.clear();
        }
    }

    /** AVAILABLE_STOCK: believed count of {@code item} stored in owned L3 chests/barrels. */
    public int countAvailable(Item item) {
        if (item == null || homesteadManager == null) return 0;
        return homesteadManager.getBelievedItemCount(item);
    }

    /** Believed count of {@code item} currently inside any owned home or tracked field furnace. */
    public int countInOwnedFurnaces(Item item) {
        if (item == null) return 0;
        String id = BuiltInRegistries.ITEM.getKey(item).getPath();
        int total = (homesteadManager != null)
            ? homesteadManager.getBelievedFurnaceStockSnapshot().getOrDefault(id, 0)
            : 0;
        for (FieldFurnaceBelief fb : fieldFurnaceBeliefs.values()) {
            total += fb.items().getOrDefault(id, 0);
        }
        return total;
    }

    /**
     * IN_TRANSIT_SMELTING: summarizes finished outputs AND raw inputs currently believed to be inside
     * owned home furnaces AND active field furnaces for a given smelting recipe.
     */
    public SmeltTransitSummary inspectPendingSmelt(Item outputItem, @Nullable Collection<Item> acceptedInputs) {
        if (outputItem == null) {
            return new SmeltTransitSummary(0, 0, 0);
        }
        Map<String, Integer> merged = new LinkedHashMap<>();
        if (homesteadManager != null && homesteadManager.hasHomestead()) {
            for (var e : homesteadManager.getBelievedFurnaceStockSnapshot().entrySet()) {
                merged.merge(e.getKey(), e.getValue(), Integer::sum);
            }
        }
        for (FieldFurnaceBelief fb : fieldFurnaceBeliefs.values()) {
            for (var e : fb.items().entrySet()) {
                merged.merge(e.getKey(), e.getValue(), Integer::sum);
            }
        }
        return summarizeFurnaceTransit(merged, outputItem, acceptedInputs);
    }

    /** Pure-logic spatial access cost for an active field furnace in DAG cost units (comparable to SMELT_IN_FURNACE=2.0). */
    static double computeFieldSmeltAccessCost(double horizDist, double dyUp, double dyDown) {
        double travel = Math.max(0.0, horizDist) + 2.2 * Math.max(0.0, dyUp) + 0.8 * Math.max(0.0, dyDown);
        return 0.8 + 0.08 * travel;
    }

    /**
     * Selects the minimum-cost in-transit smelting site across active field furnaces AND owned home furnaces,
     * eliminating both mid-session GUI hijacks and distant-home vs local-cave misrouting.
     */
    @Nullable
    public PendingSmeltChoice inspectBestPendingSmelt(
        @Nullable ServerLevel level,
        @Nullable AgentPlayer bot,
        Item outputItem,
        @Nullable Collection<Item> acceptedInputs,
        boolean allowL3Home
    ) {
        if (outputItem == null) return null;
        PendingSmeltChoice best = null;
        String dim = level != null ? level.dimension().location().toString() : null;
        BlockPos origin = bot != null ? bot.blockPosition() : BlockPos.ZERO;

        for (FieldFurnaceBelief fb : fieldFurnaceBeliefs.values()) {
            if (dim != null && !dim.equals(fb.dimension())) continue;
            if (level != null && level.hasChunkAt(fb.pos())
                && !(level.getBlockState(fb.pos()).getBlock() instanceof AbstractFurnaceBlock)) {
                fieldFurnaceBeliefs.remove(fb.pos());
                continue;
            }
            SmeltTransitSummary s = summarizeFurnaceTransit(fb.items(), outputItem, acceptedInputs);
            if (s.totalAvailableOrPending() <= 0) continue;
            double horiz = Math.hypot(fb.pos().getX() - origin.getX(), fb.pos().getZ() - origin.getZ());
            double dy = fb.pos().getY() - origin.getY();
            double travel = horiz + 2.2 * Math.max(0.0, dy) + 0.8 * Math.max(0.0, -dy);
            if (travel > FIELD_SMELT_MAX_TRAVEL) continue;
            double cost = computeFieldSmeltAccessCost(horiz, Math.max(0.0, dy), Math.max(0.0, -dy));
            if (best == null || cost < best.accessCost()) {
                best = new PendingSmeltChoice(s, fb.pos(), false, cost);
            }
        }

        if (allowL3Home && homesteadManager != null && homesteadManager.hasHomestead()
            && homesteadManager.getOwnedFurnacePos() != null) {
            SmeltTransitSummary homeSummary = summarizeFurnaceTransit(
                homesteadManager.getBelievedFurnaceStockSnapshot(), outputItem, acceptedInputs
            );
            if (homeSummary.totalAvailableOrPending() > 0) {
                double homeCost = 1.2 + (bot != null ? TechTreePlanner.estimateL3CommuteCost(bot, homesteadManager) : 0.0);
                if (best == null || homeCost < best.accessCost()) {
                    best = new PendingSmeltChoice(homeSummary, homesteadManager.getOwnedFurnacePos(), true, homeCost);
                }
            }
        }
        return best;
    }

    /** Pure-logic helper for unit testing furnace transit summaries without a live Minecraft server. */
    static SmeltTransitSummary summarizeFurnaceTransit(
        Map<String, Integer> furnaceStock, Item outputItem, @Nullable Collection<Item> acceptedInputs
    ) {
        if (furnaceStock == null || furnaceStock.isEmpty() || outputItem == null) {
            return new SmeltTransitSummary(0, 0, 0);
        }
        String outId = BuiltInRegistries.ITEM.getKey(outputItem).getPath();
        int finished = Math.max(0, furnaceStock.getOrDefault(outId, 0));
        int raw = 0;
        if (acceptedInputs != null) {
            for (Item in : acceptedInputs) {
                if (in == null || in == outputItem) continue;
                String inId = BuiltInRegistries.ITEM.getKey(in).getPath();
                raw += Math.max(0, furnaceStock.getOrDefault(inId, 0));
            }
        }
        int etaTicks = raw * TechTreePlanner.FURNACE_COOK_TICKS_PER_ITEM;
        return new SmeltTransitSummary(finished, raw, etaTicks);
    }

    /** Convenience total of finished + in-transit smelted outputs believed in owned home furnaces. */
    public int countInFurnaceForRule(Item outputItem, @Nullable Collection<Item> acceptedInputs) {
        return inspectPendingSmelt(outputItem, acceptedInputs).totalAvailableOrPending();
    }

    /** OCCUPIED_BY_OTHER: records an external furnace physically observed to contain another player's items. */
    public void markFurnaceOccupiedByOther(BlockPos pos) {
        markFurnaceOccupiedByOther(pos, System.currentTimeMillis(), DEFAULT_OCCUPIED_TTL_MS);
    }

    public void markFurnaceOccupiedByOther(BlockPos pos, long nowMs, long ttlMs) {
        if (pos == null) return;
        pruneOccupied(nowMs);
        occupiedByOtherFurnaces.put(pos.immutable(), nowMs + Math.max(1_000L, ttlMs));
    }

    public boolean isFurnaceOccupiedByOther(BlockPos pos) {
        return isFurnaceOccupiedByOther(pos, System.currentTimeMillis());
    }

    public boolean isFurnaceOccupiedByOther(BlockPos pos, long nowMs) {
        if (pos == null) return false;
        Long until = occupiedByOtherFurnaces.get(pos);
        if (until == null) return false;
        if (until <= nowMs) {
            occupiedByOtherFurnaces.remove(pos);
            return false;
        }
        return true;
    }

    public void clearOccupancy() {
        occupiedByOtherFurnaces.clear();
    }

    private void pruneOccupied(long nowMs) {
        occupiedByOtherFurnaces.entrySet().removeIf(e -> e.getValue() <= nowMs);
    }

    /**
     * Unified 3D Workstation Commute-vs-Rebuild Marginal Cost J(w):
     * Accounts for asymmetric vertical climbing friction (2.2x up, 0.8x down) and sunk-asset credit
     * for self-placed/lit field workstations so stepping down a 5-block cavern ledge never causes duplicate crafting.
     */
    static double computeWorkstation3DCost(
        double horizDist, double dyUp, double dyDown, boolean isOwned, boolean isLitOwnedFurnace, boolean isSmokerFood
    ) {
        double travel = Math.max(0.0, horizDist) + 2.2 * Math.max(0.0, dyUp) + 0.8 * Math.max(0.0, dyDown);
        double ownedCredit = isLitOwnedFurnace ? 28.0 : (isOwned ? 14.0 : 0.0);
        double smokerBonus = isSmokerFood ? 4.0 : 0.0;
        return travel - ownedCredit - smokerBonus;
    }

    /**
     * Single Zero-X-Ray 3D Workstation Finder:
     * 1) Episodic Recall of self-placed field workstations from {@link EphemeralBlockTracker} (survives cavern
     *    elevation changes & restarts up to 36m in loaded chunks);
     * 2) O(1) column-sky-cached 3D subjective scan ({@code dyRange = ±12}) with shared claim & occupancy filtering;
     * 3) Unified 3D commute-vs-rebuild marginal cost {@link #computeWorkstation3DCost}.
     */
    @Nullable
    public BlockPos findUsableWorkstation(
        ServerLevel level,
        AgentPlayer bot,
        WorkstationKind kind,
        int radius,
        @Nullable BlockPos ownedSessionPos
    ) {
        if (level == null || bot == null) return null;
        long nowMs = System.currentTimeMillis();
        pruneOccupied(nowMs);

        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos origin = bot.blockPosition();
        int ox = origin.getX();
        int oy = origin.getY();
        int oz = origin.getZ();
        String dim = level.dimension().location().toString();
        long gameTick = level.getGameTime();
        WorkstationCacheKey cacheKey = new WorkstationCacheKey(kind, radius);
        WorkstationCacheEntry cached = workstationCache.get(cacheKey);
        if (cached != null
            && cached.dim().equals(dim)
            && Math.abs(gameTick - cached.gameTick()) <= WORKSTATION_CACHE_TTL_TICKS
            && Objects.equals(cached.ownedSessionPos(), ownedSessionPos)) {
            int ddx = ox - cached.ox();
            int ddy = oy - cached.oy();
            int ddz = oz - cached.oz();
            if (ddx * ddx + ddy * ddy + ddz * ddz <= 4) {
                BlockPos cachedPos = cached.result();
                if (cachedPos == null) return null;
                boolean occupiedConflict = (kind == WorkstationKind.FURNACE_ANY || kind == WorkstationKind.FURNACE_FOOD)
                    && isFurnaceOccupiedByOther(cachedPos, nowMs)
                    && (ownedSessionPos == null || !cachedPos.equals(ownedSessionPos));
                if (!occupiedConflict && level.hasChunkAt(cachedPos)
                    && matchesKind(level.getBlockState(cachedPos), kind)
                    && hasClaimPermission(bot, kind, cachedPos)) {
                    return cachedPos;
                }
            }
        }

        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        // Max acceptable J(w) before crafting a brand-new temporary workstation becomes cheaper than commuting back
        double maxAcceptableCost = (kind == WorkstationKind.CRAFTING_TABLE) ? 34.0 : 48.0;

        // 1. Episodic Recall of self-placed field workstations (zero X-Ray: bot physically placed them!)
        double episodicRadius = Math.max(radius, kind == WorkstationKind.CRAFTING_TABLE ? 40.0 : 44.0);
        for (EphemeralBlockTracker.FootprintEntry fe : EphemeralBlockTracker.listTrackedWorkstations(level, origin, episodicRadius)) {
            BlockPos p = fe.pos();
            BlockState live = level.getBlockState(p);
            if (!matchesKind(live, kind)) continue;
            if (!hasClaimPermission(bot, kind, p)) continue;
            boolean lit = live.getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
            boolean isLitFurnace = (kind == WorkstationKind.FURNACE_ANY || kind == WorkstationKind.FURNACE_FOOD) && lit;
            boolean isSmokerFood = kind == WorkstationKind.FURNACE_FOOD
                && BuiltInRegistries.BLOCK.getKey(live.getBlock()).getPath().contains("smoker");
            double horiz = Math.hypot(p.getX() - ox, p.getZ() - oz);
            double dy = p.getY() - oy;
            double score = computeWorkstation3DCost(horiz, Math.max(0.0, dy), Math.max(0.0, -dy), true, isLitFurnace, isSmokerFood);
            if (score <= maxAcceptableCost && score < bestScore) {
                bestScore = score;
                best = p.immutable();
            }
        }

        // Exact Lower-Bound Pruning: no unowned workstation can ever score below unownedLowerBound (0.0, or -4.0 for smoker).
        // When an owned episodic workstation already beats that lower bound, skip the 42,000-voxel 3D scan completely!
        double unownedLowerBound = (kind == WorkstationKind.FURNACE_FOOD) ? -4.0 : 0.0;
        if (best != null && bestScore <= unownedLowerBound) {
            workstationCache.put(cacheKey, new WorkstationCacheEntry(dim, ox, oy, oz, gameTick, ownedSessionPos, best));
            return best;
        }

        // 2. O(K) Event-Driven Observed Workstation Index + tiny r<=3 proprioceptive ring (replaces 63,878-voxel scan!)
        int dyRange = (kind == WorkstationKind.LIT_CAMPFIRE) ? 6 : 12;
        double rSqMax = (double) radius * radius;
        java.util.Set<BlockPos> candidates = new java.util.HashSet<>(16);
        for (BlockPos p : observedWorkstations.keySet()) {
            int dx = p.getX() - ox, dy = p.getY() - oy, dz = p.getZ() - oz;
            if (Math.abs(dy) <= dyRange && dx * dx + dz * dz <= rSqMax) {
                candidates.add(p);
            }
        }
        if (ownedSessionPos != null) candidates.add(ownedSessionPos);
        if (homesteadManager != null) {
            BlockPos hc = homesteadManager.getOwnedCraftingTablePos();
            if (hc != null) candidates.add(hc);
            BlockPos hf = homesteadManager.getOwnedFurnacePos();
            if (hf != null) candidates.add(hf);
        }
        // Immediate proprioceptive 3-block arm's-reach check (catches newly placed/encountered benches before next DDA tick)
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (dx * dx + dz * dz > 9) continue;
                int wx = ox + dx, wz = oz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                for (int dy = -2; dy <= 2; dy++) {
                    mp.set(wx, oy + dy, wz);
                    BlockState nearSt = wv.getBelievedState(level, mp);
                    if (matchesKind(nearSt, kind)) {
                        BlockPos im = mp.immutable();
                        recordObservedWorkstation(im, nearSt);
                        candidates.add(im);
                    }
                }
            }
        }

        for (BlockPos p : candidates) {
            int dx = p.getX() - ox, dy = p.getY() - oy, dz = p.getZ() - oz;
            if (Math.abs(dy) > dyRange || dx * dx + dz * dz > rSqMax) continue;
            if (!level.hasChunkAt(p)) continue;
            BlockState live = level.getBlockState(p);
            if (!matchesKind(live, kind)) {
                if (classifyObservedWorkstation(live) == null) observedWorkstations.remove(p);
                continue;
            }
            if (!hasClaimPermission(bot, kind, p)) continue;

            boolean isOwned = (ownedSessionPos != null && p.equals(ownedSessionPos))
                || (homesteadManager != null && (homesteadManager.isOwnedSmeltingPos(p)
                    || p.equals(homesteadManager.getOwnedCraftingTablePos())))
                || EphemeralBlockTracker.isSelfPlaced(level, p);

            boolean litExterior = live.getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
            if (kind == WorkstationKind.FURNACE_ANY || kind == WorkstationKind.FURNACE_FOOD) {
                if (!isOwned && isFurnaceOccupiedByOther(p, nowMs)) continue;
                if (!isOwned && litExterior) continue;
            }

            boolean isLitOwnedFurnace = isOwned && litExterior
                && (kind == WorkstationKind.FURNACE_ANY || kind == WorkstationKind.FURNACE_FOOD);
            boolean isSmokerFood = kind == WorkstationKind.FURNACE_FOOD
                && BuiltInRegistries.BLOCK.getKey(live.getBlock()).getPath().contains("smoker");
            double horiz = Math.hypot(dx, dz);
            double score = computeWorkstation3DCost(
                horiz, Math.max(0.0, dy), Math.max(0.0, -dy), isOwned, isLitOwnedFurnace, isSmokerFood
            );
            if (score <= maxAcceptableCost && score < bestScore) {
                bestScore = score;
                best = p;
            }
        }
        workstationCache.put(cacheKey, new WorkstationCacheEntry(dim, ox, oy, oz, gameTick, ownedSessionPos, best));
        return best;
    }

    private static boolean hasClaimPermission(AgentPlayer bot, WorkstationKind kind, BlockPos p) {
        return switch (kind) {
            case CRAFTING_TABLE, LIT_CAMPFIRE -> CompatBridge.canInteractBlockInClaim(bot, p);
            case FURNACE_ANY -> CompatBridge.canEditClaim(bot, p);
            case FURNACE_FOOD -> CompatBridge.canOpenContainerInClaim(bot, p);
        };
    }

    private static boolean matchesKind(BlockState st, WorkstationKind kind) {
        return switch (kind) {
            case CRAFTING_TABLE -> st.getBlock() instanceof CraftingTableBlock;
            case FURNACE_ANY -> st.getBlock() instanceof AbstractFurnaceBlock;
            case FURNACE_FOOD -> st.getBlock() instanceof AbstractFurnaceBlock
                && !(st.getBlock() instanceof BlastFurnaceBlock);
            case LIT_CAMPFIRE -> st.getBlock() instanceof CampfireBlock
                && st.getOptionalValue(CampfireBlock.LIT).orElse(false);
        };
    }
}
