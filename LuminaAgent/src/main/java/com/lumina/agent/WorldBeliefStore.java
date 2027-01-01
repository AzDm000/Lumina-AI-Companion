package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BlastFurnaceBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;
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

    private static final long DEFAULT_OCCUPIED_TTL_MS = 180_000L;

    private final HomesteadManager homesteadManager;
    private final Map<BlockPos, Long> occupiedByOtherFurnaces = new ConcurrentHashMap<>();

    public WorldBeliefStore(HomesteadManager homesteadManager) {
        this.homesteadManager = homesteadManager;
    }

    /** AVAILABLE_STOCK: believed count of {@code item} stored in owned L3 chests/barrels. */
    public int countAvailable(Item item) {
        if (item == null || homesteadManager == null) return 0;
        return homesteadManager.getBelievedItemCount(item);
    }

    /** Believed count of {@code item} currently inside any owned home furnace (output, input, or fuel). */
    public int countInOwnedFurnaces(Item item) {
        if (item == null || homesteadManager == null) return 0;
        String id = BuiltInRegistries.ITEM.getKey(item).getPath();
        return homesteadManager.getBelievedFurnaceStockSnapshot().getOrDefault(id, 0);
    }

    /**
     * IN_TRANSIT_SMELTING: summarizes finished outputs AND raw inputs currently believed to be inside
     * owned home furnaces for a given smelting recipe, along with estimated cook ETA in ticks.
     */
    public SmeltTransitSummary inspectPendingSmelt(Item outputItem, @Nullable Collection<Item> acceptedInputs) {
        if (outputItem == null || homesteadManager == null || !homesteadManager.hasHomestead()) {
            return new SmeltTransitSummary(0, 0, 0);
        }
        return summarizeFurnaceTransit(homesteadManager.getBelievedFurnaceStockSnapshot(), outputItem, acceptedInputs);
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
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        // Max acceptable J(w) before crafting a brand-new temporary workstation becomes cheaper than commuting back
        double maxAcceptableCost = (kind == WorkstationKind.CRAFTING_TABLE) ? 24.0 : 48.0;

        // 1. Episodic Recall of self-placed field workstations (zero X-Ray: bot physically placed them!)
        double episodicRadius = Math.max(radius, kind == WorkstationKind.CRAFTING_TABLE ? 28.0 : 38.0);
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

        // 2. Zero-raycast, column-sky-cached O(1) 3D subjective scan (dyRange=+-12 matches natural cavern ledges!)
        int dyRange = (kind == WorkstationKind.LIT_CAMPFIRE) ? 6 : 12;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            int wx = ox + dx;
            for (int dz = -radius; dz <= radius; dz++) {
                int wz = oz + dz;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int colSkyY = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, wx, wz);
                for (int dy = -dyRange; dy <= dyRange; dy++) {
                    int wy = oy + dy;
                    // Strict Zero-X-Ray O(1) subjective gate BEFORE reading any block state!
                    if (!wv.isKnownOrOpenSky(wx, wy, wz, colSkyY)) continue;
                    mp.set(wx, wy, wz);
                    BlockState st = wv.getBelievedState(level, mp);
                    if (!matchesKind(st, kind)) continue;

                    BlockPos p = mp.immutable();
                    BlockState live = level.getBlockState(p);
                    if (!matchesKind(live, kind)) continue;
                    if (!hasClaimPermission(bot, kind, p)) continue;

                    boolean isOwned = (ownedSessionPos != null && p.equals(ownedSessionPos))
                        || homesteadManager.isOwnedSmeltingPos(p)
                        || p.equals(homesteadManager.getOwnedCraftingTablePos())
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
            }
        }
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

    /** Unifies furnace-stock visibility for planning across a list of candidate items. */
    public int countAvailableOrSmelting(Item item, @Nullable List<TechTreePlanner.SmeltRule> smeltRules) {
        int total = countAvailable(item) + countInOwnedFurnaces(item);
        if (smeltRules != null) {
            for (TechTreePlanner.SmeltRule r : smeltRules) {
                total += inspectPendingSmelt(item, r.acceptedInputs()).rawInputCount();
            }
        }
        return total;
    }
}
