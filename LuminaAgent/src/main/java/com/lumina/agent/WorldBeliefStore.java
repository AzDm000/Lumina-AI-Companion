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
     * Single Zero-X-Ray Workstation Finder: strictly requires voxel/sector perception
     * ({@link SubjectiveWorldView#isKnownOrOpenSky} or direct LOS), claim permission, and shared
     * {@link #isFurnaceOccupiedByOther} filtering.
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
        int dyRange = (kind == WorkstationKind.CRAFTING_TABLE) ? 3 : 4;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();

        // Zero-raycast, column-sky-cached O(1) subjective scan (eliminates 30k+ level.clip/tick cave spikes!):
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
                    // Re-verify live state only on rare matched candidates
                    BlockState live = level.getBlockState(p);
                    if (!matchesKind(live, kind)) continue;

                    boolean claimOk = switch (kind) {
                        case CRAFTING_TABLE, LIT_CAMPFIRE -> CompatBridge.canInteractBlockInClaim(bot, p);
                        case FURNACE_ANY -> CompatBridge.canEditClaim(bot, p);
                        case FURNACE_FOOD -> CompatBridge.canOpenContainerInClaim(bot, p);
                    };
                    if (!claimOk) continue;

                    boolean isOwned = (ownedSessionPos != null && p.equals(ownedSessionPos))
                        || homesteadManager.isOwnedSmeltingPos(p)
                        || p.equals(homesteadManager.getOwnedCraftingTablePos())
                        || EphemeralBlockTracker.isSelfPlaced(level, p);

                    if (kind == WorkstationKind.FURNACE_ANY || kind == WorkstationKind.FURNACE_FOOD) {
                        if (!isOwned && isFurnaceOccupiedByOther(p, nowMs)) continue;
                        boolean litExterior = live.getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
                        if (!isOwned && litExterior) continue;
                    }

                    double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    double bonus = isOwned ? -8.0 : 0.0;
                    if (kind == WorkstationKind.FURNACE_FOOD) {
                        String id = BuiltInRegistries.BLOCK.getKey(live.getBlock()).getPath();
                        if (id.contains("smoker")) bonus -= 4.0;
                    }
                    double score = dist + bonus;
                    if (score < bestScore) {
                        bestScore = score;
                        best = p.immutable();
                    }
                }
            }
        }
        return best;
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
