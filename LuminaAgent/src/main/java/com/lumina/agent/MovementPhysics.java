package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.DirectionalPlaceContext;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BigDripleafBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FrostedIceBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Tilt;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

/**
 * Engine-Polymorphic Minecraft 1.21.4 Physics, Surface Spatiotemporal Contracts & Material Economics.
 * Queries vanilla Block/BlockState polymorphism directly (getSpeedFactor, getJumpFactor, getFriction,
 * DirectionalPlaceContext, isCorrectToolForDrops) instead of hardcoded block-ID patch lists.
 */
public final class MovementPhysics {
    private MovementPhysics() {}

    // ===== Tick-based Action Costs (unit = ticks) =====
    public static final double WALK_ONE_BLOCK_COST = 4.633;       // 20 / 4.317 b/s
    public static final double SPRINT_ONE_BLOCK_COST = 3.564;     // 20 / 5.612 b/s
    public static final double SNEAK_ONE_BLOCK_COST = 15.385;     // 20 / 1.30 b/s
    public static final double WALK_OFF_BLOCK_COST = 3.706;
    public static final double WALK_ONE_IN_WATER_COST = 9.091;
    public static final double WALK_ONE_OVER_SOUL_SAND = 9.266;
    public static final double LADDER_UP_ONE_COST = 8.511;
    public static final double LADDER_DOWN_ONE_COST = 6.667;
    public static final double JUMP_ONE_BLOCK_COST = 6.0;
    public static final double DIAGONAL_FACTOR = 1.41421356;
    public static final double HEURISTIC_BASE_COST = 3.563;       // strictly admissible
    public static final double HEURISTIC_GREEDY_WEIGHT = 1.05;

    // Deliberate human mode-switch & tactical penalties (prevents TAS speed-bridging!)
    public static final double MUTATION_MODE_STARTUP_PENALTY = 46.0; // Psychological barrier to start building/mining
    public static final double PLACE_BRIDGE_PENALTY = 18.0;
    public static final double PILLAR_STEP_PENALTY = 14.0;
    public static final double DOOR_INTERACT_PENALTY = 5.0;
    public static final double PARKOUR_BASE_PENALTY = 3.5;
    public static final double MLG_RISK_PENALTY = 16.0;
    public static final double FAILED_WAYPOINT_PENALTY = 85.0;

    public static final double BLOCK_INTERACT_REACH = 4.4;
    /** Unified safe interaction reach shared by WorkstationSession, HomesteadTopology, and NavigationGoal. */
    public static final double INTERACT_REACH = 4.25;
    public static final double MAX_AUTO_STEP = 0.60;
    public static final double BOAT_WIDTH = 1.375;
    public static final double BOAT_HEIGHT = 0.5625;

    public static final int MAX_FALL_TABLE = 64;
    public static final double[] FALL_N_BLOCKS_COST = new double[MAX_FALL_TABLE + 1];
    public static final double[] FALL_IMPACT_SPEED = new double[MAX_FALL_TABLE + 1];

    static {
        double y = 0.0;
        double vy = 0.0;
        int tick = 0;
        FALL_N_BLOCKS_COST[0] = 0.0;
        FALL_IMPACT_SPEED[0] = 0.0;
        for (int n = 1; n <= MAX_FALL_TABLE; n++) {
            while (-y < n) {
                tick++;
                y += vy;
                vy = (vy - 0.08) * 0.98;
            }
            FALL_N_BLOCKS_COST[n] = tick;
            FALL_IMPACT_SPEED[n] = -vy;
        }
    }

    /**
     * 4D Spatiotemporal Contract of a support surface:
     * - speedFactor / jumpFactor / friction from vanilla Block polymorphism
     * - maxDwellTicks < INF for transient single-pass blocks (Big Dripleaf, Frosted Ice)
     * - requiresSneak for Magma Block (0 damage while sneaking!)
     */
    public record SurfaceContract(
        float speedFactor,
        float jumpFactor,
        float friction,
        int maxDwellTicks,
        boolean requiresSneak,
        boolean passableSupport
    ) {
        public boolean isTransient() {
            return maxDwellTicks < Integer.MAX_VALUE;
        }
    }

    public record PillarPlacementOption(
        int inventorySlot,
        ItemStack stack,
        BlockPos placePos,
        BlockState placedState,
        double newSurfaceY,
        double totalTickCost
    ) {}

    public record MiningOption(
        int bestToolSlot,
        int mineTicks,
        boolean willDrop
    ) {}

    /** True for valuable ore blocks whose vanilla loot table requires a minimum tool tier to drop anything. */
    public static boolean isTierGatedValuableOre(BlockState state) {
        return state != null && !state.isAir()
            && state.requiresCorrectToolForDrops()
            && LogicalRoleCatalog.isFortuneValuableBlock(state);
    }

    /**
     * Unified Ore Value-Conservation Invariant:
     * Forbids autonomous excavation or obstacle-clearing from breaking tier-gated valuable ores
     * (diamond, emerald, gold, iron, lapis, redstone, ancient_debris, etc.) when the best available tool
     * yields zero drops ({@code !opt.willDrop()}).
     */
    public static boolean canSafelyBreakWithoutDestroyingOre(BlockState state, @Nullable MiningOption opt) {
        if (!isTierGatedValuableOre(state)) return true;
        return opt != null && opt.willDrop();
    }

    public static double entityWidth() {
        return Math.max(0.40, AgentConfig.get().hitboxWidth);
    }

    public static double entityHeight() {
        return Math.max(0.60, AgentConfig.get().hitboxHeight);
    }

    /** Single authoritative eye height matching AgentPlayer's compact 0.9m hitbox (default 0.75m). */
    public static double entityEyeHeight() {
        return Math.max(0.45, Math.min(entityHeight() - 0.05, AgentConfig.get().eyeHeight));
    }

    public static int getJumpBoostLevel(@Nullable LivingEntity entity) {
        if (entity == null) return 0;
        MobEffectInstance eff = entity.getEffect(MobEffects.JUMP);
        return eff != null ? eff.getAmplifier() + 1 : 0;
    }

    public static double jumpApexHeight(int jumpBoostLevel) {
        return jumpApexHeight(jumpBoostLevel, 1.0f);
    }

    /** Exact discrete vertical jump apex incorporating both Jump Boost AND Block.getJumpFactor() (e.g. Honey = 0.5f). */
    public static double jumpApexHeight(int jumpBoostLevel, float blockJumpFactor) {
        if (Math.abs(blockJumpFactor - 1.0f) < 1e-4f) {
            if (jumpBoostLevel <= 0) return 1.2522;
            if (jumpBoostLevel == 1) return 1.8361;
            if (jumpBoostLevel == 2) return 2.5168;
        }
        double vy = 0.42 * blockJumpFactor + 0.1 * Math.max(0, jumpBoostLevel);
        double y = 0.0;
        double maxY = 0.0;
        for (int t = 0; t < 40; t++) {
            y += vy;
            vy = (vy - 0.08) * 0.98;
            if (y > maxY) maxY = y;
            if (vy < 0 && y < maxY - 0.5) break;
        }
        return maxY;
    }

    public static double maxPlannableJumpHeight(int jumpBoostLevel) {
        return maxPlannableJumpHeight(jumpBoostLevel, 1.0f);
    }

    public static double maxPlannableJumpHeight(int jumpBoostLevel, float blockJumpFactor) {
        return Math.max(0.35, jumpApexHeight(jumpBoostLevel, blockJumpFactor) - 0.032);
    }

    /**
     * Extracts the polymorphic SurfaceContract for standing on top of {@code supportPos}.
     */
    public static SurfaceContract profileSupportSurface(
        ServerLevel level, BlockPos supportPos, BlockState supportState, @Nullable LivingEntity entity
    ) {
        if (supportState.isAir()) {
            return new SurfaceContract(1.0f, 1.0f, 0.6f, Integer.MAX_VALUE, false, false);
        }
        Block block = supportState.getBlock();

        // Powder Snow: solid walkable surface ONLY when wearing Leather Boots!
        if (block instanceof PowderSnowBlock) {
            boolean hasLeatherBoots = entity != null && entity.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS);
            return new SurfaceContract(0.9f, 1.0f, 0.6f, Integer.MAX_VALUE, false, hasLeatherBoots);
        }

        // Big Dripleaf: transient single-pass platform! Collapses after ~20 ticks unless redstone-powered.
        if (block instanceof BigDripleafBlock) {
            Tilt tilt = supportState.hasProperty(BlockStateProperties.TILT)
                ? supportState.getValue(BlockStateProperties.TILT)
                : Tilt.NONE;
            if (tilt == Tilt.FULL) {
                return new SurfaceContract(1.0f, 1.0f, 0.6f, 0, false, false);
            }
            boolean powered = level.hasNeighborSignal(supportPos);
            int dwell = powered ? Integer.MAX_VALUE : (tilt == Tilt.PARTIAL ? 5 : 12);
            return new SurfaceContract(1.0f, 1.0f, 0.6f, dwell, false, dwell >= 8);
        }

        // Frosted Ice: transient melting surface
        if (block instanceof FrostedIceBlock) {
            return new SurfaceContract(1.0f, 1.0f, block.getFriction(), 24, false, true);
        }

        // Magma Block: 100% safe when sneaking or with Fire Resistance!
        boolean magmaSneak = (block instanceof MagmaBlock)
            && (entity == null || !entity.hasEffect(MobEffects.FIRE_RESISTANCE));

        return new SurfaceContract(
            Math.max(0.15f, block.getSpeedFactor()),
            Math.max(0.15f, block.getJumpFactor()),
            block.getFriction(),
            Integer.MAX_VALUE,
            magmaSneak,
            true
        );
    }

    /** Friction-aware cliff braking distance (prevents sliding off ice/blue-ice ledges!). */
    public static double safeBrakingProbeDistance(ServerLevel level, BlockPos belowFeet, boolean sprinting) {
        float friction = level.getBlockState(belowFeet).getBlock().getFriction();
        // Normal block friction = 0.6 -> ground drag 0.546; Blue Ice = 0.989 -> ground drag 0.899!
        double slipMultiplier = friction > 0.75f ? (1.0 + (friction - 0.6f) * 4.2) : 1.0;
        return (sprinting ? 1.15 : 0.85) * slipMultiplier;
    }

    /**
     * Generalized Pillar Feasibility & Material Optimizer:
     * Uses vanilla DirectionalPlaceContext + getStateForPlacement to evaluate every candidate block item
     * (automatically discovers slab-on-slab merging -> full block transition, blocks carpet/slab->full-block
     * impossible jumps, blocks midair FallingBlock, and picks minimum Expected Irreversible Loss!).
     */
    @Nullable
    public static PillarPlacementOption selectBestPillarOption(
        ServerLevel level,
        AgentPlayer bot,
        BlockPos footCell,
        double currentFootY,
        double returnProbability
    ) {
        return selectBestPillarOption(level, bot, footCell, currentFootY, returnProbability, false, 0);
    }

    /**
     * Multi-block-aware pillar option selector:
     * - {@code virtualSupportBelow = true} models standing atop an already-planned virtual pillar block in A*;
     * - {@code alreadyPlannedBlocks} enforces real inventory capacity (counting DAG-amplified equivalents);
     * - DAG-upgradable parents (e.g. Log -> 4x Planks) are priced at expanded output cost + small craft overhead
     *   in non-crisis planning so cheap rocks & ready planks always win first, while Logs remain usable via JIT expansion.
     */
    @Nullable
    public static PillarPlacementOption selectBestPillarOption(
        ServerLevel level,
        AgentPlayer bot,
        BlockPos footCell,
        double currentFootY,
        double returnProbability,
        boolean virtualSupportBelow,
        int alreadyPlannedBlocks
    ) {
        SurfaceContract contract;
        if (virtualSupportBelow) {
            contract = new SurfaceContract(1.0f, 1.0f, 0.6f, Integer.MAX_VALUE, false, false);
        } else {
            // Vanilla water drag caps jumpFromGround() well below 1.04m: never plan dry jump-pillars inside water!
            if (level.getFluidState(footCell).is(FluidTags.WATER)) return null;
            BlockPos supportPos = BlockPos.containing(footCell.getX() + 0.5, currentFootY - 0.08, footCell.getZ() + 0.5);
            BlockState supportState = level.getBlockState(supportPos);
            contract = profileSupportSurface(level, supportPos, supportState, bot);
            if (contract.isTransient()) return null; // Never pillar on a collapsing Big Dripleaf!
        }

        var inv = bot.getInventory();
        if (alreadyPlannedBlocks > 0 && LogicalRoleCatalog.countEffectiveScaffoldBlocks(inv) <= alreadyPlannedBlocks) {
            return null;
        }

        int jb = getJumpBoostLevel(bot);
        double maxApexFootY = currentFootY + jumpApexHeight(jb, contract.jumpFactor());
        double w = entityWidth();
        double h = entityHeight();

        PillarPlacementOption best = null;
        double bestCost = Double.POSITIVE_INFINITY;

        boolean inTightCrisis = bot.getController().isInTightMeleeCrisis();
        double lambdaWood = estimateCarriedWoodShadowPrice(inv);
        Set<Item> seenBlockItems = new HashSet<>();
        for (int slot = 0; slot < 36; slot++) {
            ItemStack st = inv.getItem(slot);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
            if (!seenBlockItems.add(st.getItem())) continue;
            Block candidateBlock = bi.getBlock();
            if (SensitiveAuditManager.isFragileOrRedstoneFixture(candidateBlock.defaultBlockState())) continue;

            // Ask vanilla engine where and how this item places when clicking DOWN onto supportPos/footCell!
            BlockPos targetCell = footCell;
            DirectionalPlaceContext ctx = new DirectionalPlaceContext(level, targetCell, Direction.DOWN, st.copy(), Direction.UP);
            if (!level.getBlockState(targetCell).canBeReplaced(ctx)) {
                targetCell = footCell.above();
                ctx = new DirectionalPlaceContext(level, targetCell, Direction.DOWN, st.copy(), Direction.UP);
                if (!level.getBlockState(targetCell).canBeReplaced(ctx)) continue;
            }
            if (!CompatBridge.canPlaceInClaim(bot, targetCell)) continue;

            // FallingBlock (sand/gravel) requires solid support directly underneath targetCell (virtual pillar counts!)
            if (!virtualSupportBelow && candidateBlock instanceof FallingBlock
                && level.getBlockState(targetCell.below()).getCollisionShape(level, targetCell.below()).isEmpty()) {
                continue;
            }

            BlockState placedState = candidateBlock.getStateForPlacement(ctx);
            if (placedState == null) continue;
            VoxelShape shape = placedState.getCollisionShape(level, targetCell);
            if (shape.isEmpty()) continue;

            double maxLocalY = shape.max(Direction.Axis.Y);
            double spanX = shape.max(Direction.Axis.X) - shape.min(Direction.Axis.X);
            double spanZ = shape.max(Direction.Axis.Z) - shape.min(Direction.Axis.Z);
            if (spanX < 0.5 || spanZ < 0.5) continue;

            double newTopY = targetCell.getY() + maxLocalY;
            double gainY = newTopY - currentFootY;
            if (gainY < 0.35) continue;

            // Exact Pillar Inequality: jump apex MUST clear newTopY + 0.04 margin!
            if (maxApexFootY < newTopY + 0.04) continue;

            // Continuous swept-volume headroom check from currentFootY to required clearance height above newTopY
            // (feet only need newTopY + 0.05 to place beneath; avoids false 0.15m apex bonk inside 2-high shafts!)
            double sweepTop = Math.min(maxApexFootY, newTopY + 0.05) + h;
            if (!hasSweptVerticalClearance(level, footCell.getX() + 0.5, currentFootY + 0.02, sweepTop, footCell.getZ() + 0.5, w)) {
                continue;
            }

            // Unified Shadow-Priced Scaffold SSOT across ALL 36 slots (NEVER blind to L2 cobble!)
            double actionTicks = PILLAR_STEP_PENALTY / Math.min(1.0, gainY);
            TechTreePlanner.ScaffoldUpgradeRule scafUpg = TechTreePlanner.getScaffoldUpgrade(level, st.getItem());
            double econTicks;
            if (!inTightCrisis && scafUpg != null && scafUpg.rule().outputItem() instanceof BlockItem outBi) {
                BlockState expandedState = outBi.getBlock().defaultBlockState();
                MiningOption outMine = evaluateBestMiningTool(bot, level, targetCell, expandedState);
                double vOut = computeEffectiveScaffoldMaterialValue(expandedState, lambdaWood, null);
                econTicks = computeUnifiedScaffoldCost(
                    vOut + 6.0, outMine.mineTicks(), outMine.willDrop(), returnProbability, slot >= 9, false
                ) + 6.0;
            } else {
                MiningOption mine = evaluateBestMiningTool(bot, level, targetCell, placedState);
                double vEff = computeEffectiveScaffoldMaterialValue(placedState, lambdaWood, scafUpg);
                econTicks = computeUnifiedScaffoldCost(
                    vEff, mine.mineTicks(), mine.willDrop(), returnProbability, slot >= 9, inTightCrisis
                );
            }
            double totalCost = actionTicks + econTicks;
            if (totalCost < bestCost) {
                bestCost = totalCost;
                best = new PillarPlacementOption(slot, st, targetCell.immutable(), placedState, newTopY, totalCost);
            }
        }
        return best;
    }

    /**
     * Evaluates the best TERRAIN_BLOCK slot across ALL 36 slots (L1+L2; crisis pays higher swap cost
     * instead of blinding L2 cobble!), factoring in FallingBlock gravity failure & Shadow-Priced SSOT.
     */
    public static int selectBestBridgeBlockSlot(
        ServerLevel level, AgentPlayer bot, BlockPos airSupportCell, double returnProbability
    ) {
        if (!CompatBridge.canPlaceInClaim(bot, airSupportCell)) return -1;
        var inv = bot.getInventory();
        boolean inTightCrisis = bot.getController().isInTightMeleeCrisis();
        double lambdaWood = estimateCarriedWoodShadowPrice(inv);
        int bestSlot = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        Set<Item> seenBlockItems = new HashSet<>();
        for (int slot = 0; slot < 36; slot++) {
            ItemStack st = inv.getItem(slot);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
            if (!seenBlockItems.add(st.getItem())) continue;
            Block b = bi.getBlock();
            if (b instanceof FallingBlock) continue; // Sand/gravel falls into the abyss!
            BlockState def = b.defaultBlockState();
            if (SensitiveAuditManager.isFragileOrRedstoneFixture(def) || def.hasBlockEntity()) continue;
            if (!def.isCollisionShapeFullBlock(level, airSupportCell)) continue;

            TechTreePlanner.ScaffoldUpgradeRule scafUpg = TechTreePlanner.getScaffoldUpgrade(level, st.getItem());
            double cost;
            if (!inTightCrisis && scafUpg != null && scafUpg.rule().outputItem() instanceof BlockItem outBi) {
                BlockState expandedDef = outBi.getBlock().defaultBlockState();
                MiningOption outMine = evaluateBestMiningTool(bot, level, airSupportCell, expandedDef);
                double vOut = computeEffectiveScaffoldMaterialValue(expandedDef, lambdaWood, null);
                cost = computeUnifiedScaffoldCost(
                    vOut + 6.0, outMine.mineTicks(), outMine.willDrop(), returnProbability, slot >= 9, false
                ) + 6.0;
            } else {
                MiningOption mine = evaluateBestMiningTool(bot, level, airSupportCell, def);
                double vEff = computeEffectiveScaffoldMaterialValue(def, lambdaWood, scafUpg);
                cost = computeUnifiedScaffoldCost(
                    vEff, mine.mineTicks(), mine.willDrop(), returnProbability, slot >= 9, inTightCrisis
                );
            }
            if (cost < bestCost) {
                bestCost = cost;
                bestSlot = slot;
            }
        }
        return bestSlot;
    }

    /** Fast O(36) carried wood shadow price lambda_wood in [0, 0.85] for zero-allocation scaffold pricing. */
    static double estimateCarriedWoodShadowPrice(net.minecraft.world.entity.player.Inventory inv) {
        double plankEq = 0.0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (st.is(net.minecraft.tags.ItemTags.LOGS)) plankEq += st.getCount() * 4.0;
            else if (st.is(net.minecraft.tags.ItemTags.PLANKS)) plankEq += st.getCount();
        }
        if (plankEq <= 18.0) return 0.85;
        return UtilityCurves.clamp01(0.85 * Math.exp(-(plankEq - 18.0) / 28.0));
    }

    /**
     * Shadow-priced effective scaffold material value V_eff:
     * - Cave rocks / cobble / dirt: 1.0
     * - Planks: 10.0 + 18.0 * lambdaWood (always strictly pricier than cobble even across L2 swap!)
     * - Direct unexpanded DAG-amplifiable parent (e.g. raw Log): r * V_out + 120.0 (never placed over rocks/planks!)
     */
    static double computeEffectiveScaffoldMaterialValue(
        BlockState state, double lambdaWood, @Nullable TechTreePlanner.ScaffoldUpgradeRule directUnexpandedRule
    ) {
        double lam = UtilityCurves.clamp01(lambdaWood);
        double raw = rawIntrinsicMaterialValue(state);
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        boolean isPlank = state.is(BlockTags.PLANKS) || id.endsWith("_planks");
        boolean isLog = state.is(BlockTags.LOGS) || id.endsWith("_log") || id.endsWith("_stem") || id.equals("bamboo_block");
        if (isPlank) {
            return 10.0 + 18.0 * lam;
        }
        if (directUnexpandedRule != null && directUnexpandedRule.rule().outputItem() instanceof BlockItem outBi) {
            double vOut = computeEffectiveScaffoldMaterialValue(outBi.getBlock().defaultBlockState(), lam, null);
            return Math.max(raw, directUnexpandedRule.amplificationRatio() * vOut + 120.0);
        }
        if (isLog) {
            double vPlank = 10.0 + 18.0 * lam;
            return 4.0 * vPlank + 120.0;
        }
        return raw;
    }

    /**
     * Unified Shadow-Priced Placement Cost (SSOT):
     * C = V_eff * (1 - pDrop * min(0.65, pRet)) + 0.08 * min(160, mineTicks) * min(0.65, pRet) + C_swap.
     * Bounds expected recovery at <=0.65 and reclaim time weight at 0.08 so fast-axe mining on planks
     * NEVER overrides cobblestone/cave-rock material economics!
     */
    static double computeUnifiedScaffoldCost(
        double vEff, double mineTicks, boolean willDrop, double returnProbability, boolean isL2, boolean isCrisis
    ) {
        double gammaRet = Math.max(0.0, Math.min(0.65, returnProbability));
        double pDrop = willDrop ? 1.0 : 0.0;
        double irreversibleLoss = vEff * (1.0 - pDrop * gammaRet);
        double reclaimEffort = Math.min(160.0, Math.max(0.0, mineTicks)) * gammaRet * 0.08;
        double swapCost = isL2 ? (isCrisis ? 4.0 : 1.5) : 0.0;
        return irreversibleLoss + reclaimEffort + swapCost;
    }

    /**
     * Expected Irreversible Material Loss (in equivalent tick units), backed by {@link #computeUnifiedScaffoldCost}.
     */
    public static double expectedPlacementMaterialCost(
        AgentPlayer bot, ServerLevel level, BlockPos pos, ItemStack stack, BlockState placedState, double returnProbability
    ) {
        double lam = estimateCarriedWoodShadowPrice(bot.getInventory());
        TechTreePlanner.ScaffoldUpgradeRule upg = TechTreePlanner.getScaffoldUpgrade(level, stack.getItem());
        double vEff = computeEffectiveScaffoldMaterialValue(placedState, lam, upg);
        MiningOption mine = evaluateBestMiningTool(bot, level, pos, placedState);
        return computeUnifiedScaffoldCost(vEff, mine.mineTicks(), mine.willDrop(), returnProbability, false, false);
    }

    private static double rawIntrinsicMaterialValue(BlockState state) {
        Block b = state.getBlock();
        if (b == Blocks.NETHERITE_BLOCK || b == Blocks.BEACON) return 2400.0;
        if (b == Blocks.DIAMOND_BLOCK || b == Blocks.EMERALD_BLOCK) return 900.0;
        if (b == Blocks.GOLD_BLOCK || b == Blocks.IRON_BLOCK || b == Blocks.LAPIS_BLOCK || b == Blocks.REDSTONE_BLOCK) {
            return 260.0;
        }
        if (state.hasBlockEntity() || b == Blocks.OBSIDIAN || b == Blocks.CRYING_OBSIDIAN) return 350.0;
        String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
        if (b instanceof TransparentBlock || id.contains("glass") || id.contains("ice") || b == Blocks.GLOWSTONE) {
            return 45.0;
        }
        if (state.is(BlockTags.LOGS) || id.endsWith("_log") || id.endsWith("_stem") || id.equals("bamboo_block")) {
            return 24.0;
        }
        if (state.is(BlockTags.PLANKS) || id.endsWith("_planks") || id.contains("slab") || id.contains("stairs") || id.contains("brick")) {
            return 4.0;
        }
        if (b == Blocks.COBBLESTONE || b == Blocks.COBBLED_DEEPSLATE || b == Blocks.DIRT
            || b == Blocks.NETHERRACK || b == Blocks.STONE || b == Blocks.DEEPSLATE
            || b == Blocks.ANDESITE || b == Blocks.DIORITE || b == Blocks.GRANITE || b == Blocks.TUFF) {
            return 1.0;
        }
        return 8.0;
    }

    /**
     * Value-conserving material placement value:
     * - Aligns all cave rocks (Diorite, Andesite, Granite, Tuff) with Cobble/Dirt at 1.0;
     * - Automatically prices any 2x2 DAG-amplifiable parent (e.g. Log -> 4x Planks, BambooBlock -> 2x Planks)
     *   at {@code >= amplificationRatio * V(output) + 8.0} so raw compressed materials never beat rocks or planks!
     */
    public static double intrinsicMaterialValue(BlockState state) {
        double raw = rawIntrinsicMaterialValue(state);
        TechTreePlanner.ScaffoldUpgradeRule upg = TechTreePlanner.getScaffoldUpgrade(state.getBlock().asItem());
        if (upg != null && upg.rule().outputItem() instanceof BlockItem outBi) {
            double outVal = rawIntrinsicMaterialValue(outBi.getBlock().defaultBlockState());
            return Math.max(raw, upg.amplificationRatio() * outVal + 8.0);
        }
        return raw;
    }

    /**
     * Evaluates optimal mining tool across L1+L2 (0..35; 0..8 only in tight melee crisis) using vanilla
     * destroy progress + {@link LogicalRoleCatalog} durability/enchantment/Mending amortization economics.
     * Automatically preserves combat-enchanted Diamond Axes and Fortune/Silk tools when cheaper utility tools exist,
     * while revoking wear penalties when Mending is present on healthy tools!
     */
    public static MiningOption evaluateBestMiningTool(AgentPlayer bot, ServerLevel level, BlockPos pos, BlockState state) {
        return evaluateBestMiningTool(bot, level, pos, state, bot.getController().isInTightMeleeCrisis());
    }

    /** Evaluates optimal mining tool restricted strictly to L1 hotbar slots 0..8 (zero L2 backpack access). */
    public static MiningOption evaluateBestHotbarMiningTool(AgentPlayer bot, ServerLevel level, BlockPos pos, BlockState state) {
        return evaluateBestMiningTool(bot, level, pos, state, true);
    }

    private static MiningOption evaluateBestMiningTool(
        AgentPlayer bot, ServerLevel level, BlockPos pos, BlockState state, boolean hotbarOnly
    ) {
        float hardness = state.getDestroySpeed(level, pos);
        if (hardness < 0.0f) return new MiningOption(-1, 999999, false);
        if (hardness == 0.0f) return new MiningOption(bot.getInventory().selected, 1, true);

        boolean fragileNeedsSilk = isShatterWithoutSilkTouch(state);
        boolean fortuneValuable = LogicalRoleCatalog.isFortuneValuableBlock(state);
        boolean silkBeneficial = LogicalRoleCatalog.isSilkTouchBeneficialBlock(state);
        var inv = bot.getInventory();
        int maxSlot = hotbarOnly ? 9 : 36;
        int savedSlot = inv.selected;

        int bestSlot = savedSlot;
        int bestTicks = 9999;
        boolean bestDrops = false;
        double bestEffectiveCost = Double.POSITIVE_INFINITY;

        // Hoist potion effect lookups once per block evaluation instead of repeating up to 36 times.
        MobEffectInstance haste = bot.getEffect(MobEffects.DIG_SPEED);
        MobEffectInstance conduit = bot.getEffect(MobEffects.CONDUIT_POWER);
        int hasteAmp = -1;
        if (haste != null) hasteAmp = Math.max(hasteAmp, haste.getAmplifier());
        if (conduit != null) hasteAmp = Math.max(hasteAmp, conduit.getAmplifier());
        MobEffectInstance fatigue = bot.getEffect(MobEffects.DIG_SLOWDOWN);
        int fatigueAmp = fatigue != null ? fatigue.getAmplifier() : -1;
        boolean requiresTool = state.requiresCorrectToolForDrops();

        // Pure read-only destroy-progress calculation: NEVER mutates inv.selected or slot 0!
        // Deduplicate baseline hand/non-tool slots so O(36) drops to ~3-5 real tool evaluations.
        boolean evaluatedHotbarBaseline = false;
        for (int i = 0; i < maxSlot; i++) {
            ItemStack tool = inv.getItem(i);
            float speed = tool.isEmpty() ? 1.0f : tool.getDestroySpeed(state);
            boolean correctTool = !tool.isEmpty() && tool.isCorrectToolForDrops(state);
            boolean isBaselineHand = tool.isEmpty()
                || (speed <= 1.0f && !correctTool && (!fragileNeedsSilk || !hasSilkTouch(tool)));
            if (isBaselineHand) {
                if (evaluatedHotbarBaseline && i != savedSlot) continue;
                if (i < 9) evaluatedHotbarBaseline = true;
            }
            int eff = (speed > 1.0f && !tool.isEmpty()) ? getEnchantmentLevel(tool, Enchantments.EFFICIENCY) : 0;
            boolean tierOk = !requiresTool || correctTool;
            float prog = computeDryGroundedDestroyProgress(hardness, speed, eff, hasteAmp, fatigueAmp, tierOk);
            if (prog <= 1e-5f) continue;

            int ticks = Math.max(1, (int) Math.ceil(1.0f / prog));
            boolean drops = tierOk && (!fragileNeedsSilk || hasSilkTouch(tool));

            LogicalRoleCatalog.ToolWearProfile wearProfile = LogicalRoleCatalog.ToolWearProfile.fromStack(tool);
            double effCost = LogicalRoleCatalog.evaluateEffectiveWorkCostTicks(
                ticks, wearProfile, fortuneValuable, silkBeneficial, i >= 9
            );
            // Strongly prefer tools that actually yield drops when drops are required
            if (!drops && requiresTool) {
                effCost += 250.0;
            }
            if (effCost < bestEffectiveCost) {
                bestEffectiveCost = effCost;
                bestSlot = i;
                bestTicks = ticks;
                bestDrops = drops;
            }
        }

        return new MiningOption(bestSlot, bestTicks, bestDrops);
    }

    /**
     * Pure read-only dry-grounded planning-layer replica of vanilla MC 1.21.4 {@code BlockState.getDestroyProgress}:
     * Computes intrinsic tool + Efficiency + Haste/Conduit + Mining Fatigue speed WITHOUT polling transient
     * instantaneous {@code !bot.onGround()} or {@code bot.isEyeInFluid(WATER)} posture (preventing 5x/25x false
     * rejection of deepslate/ores during jumps or cave splashes; target-node water penalties are applied explicitly
     * by {@link AquaticPhysics#predictMiningTicksFromDryGrounded}).
     */
    public static float computeDestroyProgressReadOnly(
        AgentPlayer bot, ServerLevel level, BlockPos pos, BlockState state, float hardness, ItemStack tool
    ) {
        if (hardness < 0.0f) return 0.0f;
        if (hardness == 0.0f) return 1.0f;

        float speed = tool.getDestroySpeed(state);
        int eff = (speed > 1.0f && !tool.isEmpty()) ? getEnchantmentLevel(tool, Enchantments.EFFICIENCY) : 0;
        MobEffectInstance haste = bot.getEffect(MobEffects.DIG_SPEED);
        MobEffectInstance conduit = bot.getEffect(MobEffects.CONDUIT_POWER);
        int hasteAmp = -1;
        if (haste != null) hasteAmp = Math.max(hasteAmp, haste.getAmplifier());
        if (conduit != null) hasteAmp = Math.max(hasteAmp, conduit.getAmplifier());
        MobEffectInstance fatigue = bot.getEffect(MobEffects.DIG_SLOWDOWN);
        int fatigueAmp = fatigue != null ? fatigue.getAmplifier() : -1;
        boolean canHarvest = !state.requiresCorrectToolForDrops() || tool.isCorrectToolForDrops(state);
        return computeDryGroundedDestroyProgress(hardness, speed, eff, hasteAmp, fatigueAmp, canHarvest);
    }

    /** Pure deterministic dry-grounded vanilla destroy progress per tick (posture-invariant for planning & tests). */
    static float computeDryGroundedDestroyProgress(
        float hardness, float baseToolSpeed, int efficiencyLevel,
        int hasteAmplifier, int miningFatigueAmplifier, boolean canHarvest
    ) {
        if (hardness < 0.0f) return 0.0f;
        if (hardness == 0.0f) return 1.0f;
        float speed = baseToolSpeed;
        if (speed > 1.0f && efficiencyLevel > 0) {
            speed += (float) (efficiencyLevel * efficiencyLevel + 1);
        }
        if (hasteAmplifier >= 0) {
            speed *= 1.0f + (hasteAmplifier + 1) * 0.2f;
        }
        if (miningFatigueAmplifier >= 0) {
            float mult = switch (miningFatigueAmplifier) {
                case 0 -> 0.3f;
                case 1 -> 0.09f;
                case 2 -> 0.0027f;
                default -> 0.00081f;
            };
            speed *= mult;
        }
        return speed / hardness / (canHarvest ? 30.0f : 100.0f);
    }

    private static int getEnchantmentLevel(ItemStack stack, net.minecraft.resources.ResourceKey<Enchantment> key) {
        if (stack == null || stack.isEmpty()) return 0;
        ItemEnchantments ench = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        for (Holder<Enchantment> holder : ench.keySet()) {
            if (holder.is(key)) {
                return ench.getLevel(holder);
            }
        }
        return 0;
    }

    private static boolean isShatterWithoutSilkTouch(BlockState state) {
        Block b = state.getBlock();
        if (b instanceof TransparentBlock || b == Blocks.GLOWSTONE || b == Blocks.SEA_LANTERN
            || b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.BOOKSHELF) {
            return true;
        }
        String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
        return id.contains("glass");
    }

    public static boolean hasSilkTouch(ItemStack stack) {
        if (stack.isEmpty()) return false;
        ItemEnchantments ench = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        for (var entry : ench.entrySet()) {
            if (entry.getKey().is(Enchantments.SILK_TOUCH) && entry.getIntValue() > 0) return true;
        }
        return false;
    }

    /** True if placing a water bucket at {@code landingAir} would wash away nearby redstone, carpets, torches, or crops! */
    public static boolean hasWaterFragileNearby(ServerLevel level, BlockPos landingAir, int radius) {
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 0; dy++) {
                    mp.set(landingAir.getX() + dx, landingAir.getY() + dy, landingAir.getZ() + dz);
                    if (SensitiveAuditManager.isFragileOrRedstoneFixture(level.getBlockState(mp))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Swept-Volume Vertical Union AABB test: verifies EVERY voxel intersecting [minY, maxY]
     * is completely clear of solid colliders and lava (eliminates slab/trapdoor ceiling skip bugs!).
     */
    public static boolean hasSweptVerticalClearance(
        ServerLevel level, double cx, double minY, double maxY, double cz, double width
    ) {
        double half = width * 0.5 - 0.01;
        AABB sweptBox = new AABB(cx - half, minY, cz - half, cx + half, maxY, cz + half);
        int bx0 = (int) Math.floor(sweptBox.minX);
        int bx1 = (int) Math.floor(sweptBox.maxX);
        int by0 = (int) Math.floor(sweptBox.minY);
        int by1 = (int) Math.floor(sweptBox.maxY);
        int bz0 = (int) Math.floor(sweptBox.minZ);
        int bz1 = (int) Math.floor(sweptBox.maxZ);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int x = bx0; x <= bx1; x++) {
            for (int y = by0; y <= by1; y++) {
                for (int z = bz0; z <= bz1; z++) {
                    mp.set(x, y, z);
                    BlockState st = level.getBlockState(mp);
                    if (st.isAir()) continue;
                    if (st.getFluidState().is(FluidTags.LAVA)) return false;
                    if (Pathfinder.isInteractiveDoorOrGate(level, mp) || Pathfinder.isClimbable(level, mp)) continue;
                    VoxelShape shape = st.getCollisionShape(level, mp);
                    if (shape.isEmpty()) continue;
                    for (AABB bb : shape.toAabbs()) {
                        if (bb.move(x, y, z).intersects(sweptBox)) return false;
                    }
                }
            }
        }
        return true;
    }

    public static double fallCost(double dropBlocks) {
        if (dropBlocks <= 0.0) return 0.0;
        int idx = (int) Math.min(MAX_FALL_TABLE, Math.ceil(dropBlocks));
        return FALL_N_BLOCKS_COST[idx];
    }

    public static double mlgTriggerLeadDistance(double currentVy) {
        double downSpeed = Math.max(0.0, -currentVy);
        return Math.min(4.2, Math.max(2.1, downSpeed * 2.2 + 1.1));
    }

    public static int maxSafeParkourGap(double dy, boolean hasRunup, int jumpBoost, float blockJumpFactor) {
        double maxUp = maxPlannableJumpHeight(jumpBoost, blockJumpFactor);
        if (dy > maxUp || dy < -2.2 || blockJumpFactor < 0.85f) return 0;
        if (dy > 0.55) {
            return hasRunup ? 2 : 1;
        }
        if (dy >= -0.05) {
            return hasRunup ? 3 : 2;
        }
        return 3;
    }

    public static int maxSafeParkourGap(double dy, boolean hasRunup, int jumpBoost) {
        return maxSafeParkourGap(dy, hasRunup, jumpBoost, 1.0f);
    }

    public static double fallEnchantDamageMultiplier(LivingEntity entity) {
        if (entity == null) return 1.0;
        int epf = 0;
        for (EquipmentSlot slot : new EquipmentSlot[]{
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
        }) {
            ItemStack armor = entity.getItemBySlot(slot);
            if (armor.isEmpty()) continue;
            ItemEnchantments ench = armor.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
            for (var entry : ench.entrySet()) {
                Holder<Enchantment> holder = entry.getKey();
                int lvl = entry.getIntValue();
                if (holder.is(Enchantments.FEATHER_FALLING)) {
                    epf += 3 * lvl;
                } else if (holder.is(Enchantments.PROTECTION)) {
                    epf += lvl;
                }
            }
        }
        epf = Math.min(20, epf);
        return 1.0 - (epf * 0.04);
    }

    public static double blockFallDamageMultiplier(ServerLevel level, BlockPos landingAirPos) {
        BlockState inState = level.getBlockState(landingAirPos);
        if (inState.is(Blocks.WATER) || inState.is(Blocks.POWDER_SNOW)
            || inState.is(Blocks.COBWEB) || inState.is(Blocks.SWEET_BERRY_BUSH)) {
            return 0.0;
        }
        BlockState below = level.getBlockState(landingAirPos.below());
        if (below.is(Blocks.WATER) || below.is(Blocks.SLIME_BLOCK) || below.is(Blocks.POWDER_SNOW)) {
            return 0.0;
        }
        if (below.is(Blocks.HAY_BLOCK) || below.is(Blocks.HONEY_BLOCK)) {
            return 0.20;
        }
        if (below.getBlock() instanceof BedBlock) {
            return 0.50;
        }
        return 1.0;
    }

    public static double predictFallDamage(ServerLevel level, LivingEntity entity, double dropBlocks, BlockPos landingAirPos) {
        if (dropBlocks <= 3.0) return 0.0;
        if (entity != null && entity.hasEffect(MobEffects.SLOW_FALLING)) return 0.0;
        int jumpBoost = getJumpBoostLevel(entity);
        double effectiveDrop = Math.max(0.0, dropBlocks - 3.0 - jumpBoost);
        if (effectiveDrop <= 0.0) return 0.0;
        double blockMult = blockFallDamageMultiplier(level, landingAirPos);
        if (blockMult <= 0.0) return 0.0;
        double enchMult = fallEnchantDamageMultiplier(entity);
        return Math.ceil(effectiveDrop) * blockMult * enchMult;
    }

    /**
     * Measures how many meters of WATER fluid lie along the ballistic line of sight from muzzle to target.
     * Used to model vanilla AbstractArrow water drag (0.60^t per tick) vs ThrownTrident (0.99^t).
     */
    public static double measureWaterDepthAlongRay(ServerLevel level, Vec3 from, Vec3 to) {
        Vec3 delta = to.subtract(from);
        double totalLen = delta.length();
        if (totalLen < 0.05) return 0.0;
        double step = 0.70;
        int samples = Math.min(40, Math.max(1, (int) Math.ceil(totalLen / step)));
        double waterMeters = 0.0;
        double ds = totalLen / samples;
        for (int i = 1; i <= samples; i++) {
            Vec3 p = from.add(delta.scale((double) i / samples));
            BlockPos bp = BlockPos.containing(p);
            if (level.getFluidState(bp).is(FluidTags.WATER)) {
                waterMeters += ds;
            }
        }
        return waterMeters;
    }

    /**
     * Continuous arrow ballistic fluid transmission factor in [0.04, 1.0]:
     * Arrows lose 40% velocity EVERY tick in water (stopping dead within ~3.5 blocks), whereas Tridents
     * retain 99% velocity. Collapses Bow/Crossbow utility cleanly when shooter or target is submerged.
     */
    public static double arrowFluidTransmissionFactor(ServerLevel level, AgentPlayer shooter, LivingEntity target) {
        Vec3 muzzle = shooter.getEyePosition();
        Vec3 aim = target.position().add(0.0, target.getBbHeight() * 0.55, 0.0);
        double waterMeters = measureWaterDepthAlongRay(level, muzzle, aim);
        if (shooter.isEyeInFluid(FluidTags.WATER)) {
            waterMeters += 2.6;
        }
        if (target.isEyeInFluid(FluidTags.WATER)) {
            waterMeters += 0.9;
        } else if (target.isInWater()) {
            waterMeters += 0.45;
        }
        if (waterMeters <= 0.05) return 1.0;
        return Math.max(0.04, Math.min(1.0, Math.pow(0.60, waterMeters * 1.65)));
    }
}
