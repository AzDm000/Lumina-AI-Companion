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

    public static double entityWidth() {
        return Math.max(0.40, AgentConfig.get().hitboxWidth);
    }

    public static double entityHeight() {
        return Math.max(0.60, AgentConfig.get().hitboxHeight);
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
        BlockPos supportPos = BlockPos.containing(footCell.getX() + 0.5, currentFootY - 0.08, footCell.getZ() + 0.5);
        BlockState supportState = level.getBlockState(supportPos);
        SurfaceContract contract = profileSupportSurface(level, supportPos, supportState, bot);
        if (contract.isTransient()) return null; // Never pillar on a collapsing Big Dripleaf!

        int jb = getJumpBoostLevel(bot);
        double maxApexFootY = currentFootY + jumpApexHeight(jb, contract.jumpFactor());
        double w = entityWidth();
        double h = entityHeight();

        PillarPlacementOption best = null;
        double bestCost = Double.POSITIVE_INFINITY;

        var inv = bot.getInventory();
        for (int slot = 0; slot < 9; slot++) {
            ItemStack st = inv.getItem(slot);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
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

            // FallingBlock (sand/gravel) requires solid support directly underneath targetCell
            if (candidateBlock instanceof FallingBlock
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

            // Continuous swept-volume headroom check from currentFootY all the way to newTopY + entityHeight
            double sweepTop = Math.max(maxApexFootY, newTopY) + h + 0.03;
            if (!hasSweptVerticalClearance(level, footCell.getX() + 0.5, currentFootY + 0.02, sweepTop, footCell.getZ() + 0.5, w)) {
                continue;
            }

            // Economic + Time Cost: penalizes 0.5m half-steps per meter climbed so once leveled, full blocks win!
            double actionTicks = PILLAR_STEP_PENALTY / Math.min(1.0, gainY);
            double econTicks = expectedPlacementMaterialCost(bot, level, targetCell, st, placedState, returnProbability);
            double totalCost = actionTicks + econTicks;
            if (totalCost < bestCost) {
                bestCost = totalCost;
                best = new PillarPlacementOption(slot, st, targetCell.immutable(), placedState, newTopY, totalCost);
            }
        }
        return best;
    }

    /**
     * Evaluates the best hotbar block item for horizontal conservative bridging into {@code airSupportCell},
     * factoring in FallingBlock gravity failure and Expected Irreversible Material Cost.
     */
    public static int selectBestBridgeBlockSlot(
        ServerLevel level, AgentPlayer bot, BlockPos airSupportCell, double returnProbability
    ) {
        if (!CompatBridge.canPlaceInClaim(bot, airSupportCell)) return -1;
        var inv = bot.getInventory();
        int bestSlot = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        for (int slot = 0; slot < 9; slot++) {
            ItemStack st = inv.getItem(slot);
            if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) continue;
            Block b = bi.getBlock();
            if (b instanceof FallingBlock) continue; // Sand/gravel falls into the abyss!
            BlockState def = b.defaultBlockState();
            if (SensitiveAuditManager.isFragileOrRedstoneFixture(def) || def.hasBlockEntity()) continue;
            if (!def.isCollisionShapeFullBlock(level, airSupportCell)) continue;

            double cost = expectedPlacementMaterialCost(bot, level, airSupportCell, st, def, returnProbability);
            if (cost < bestCost) {
                bestCost = cost;
                bestSlot = slot;
            }
        }
        return bestSlot;
    }

    /**
     * Expected Irreversible Material Loss (in equivalent tick units):
     * C_econ = V_mat * (1 - P_drop * P_return) + T_reclaim * P_return.
     * Allows placing even a Diamond Block when P_return ~ 0.97 AND an Iron/Diamond Pickaxe is carried,
     * while forbidding it when carrying only a Stone Pickaxe (P_drop = 0) or fleeing over lava (P_return ~ 0.05)!
     */
    public static double expectedPlacementMaterialCost(
        AgentPlayer bot, ServerLevel level, BlockPos pos, ItemStack stack, BlockState placedState, double returnProbability
    ) {
        double vMat = intrinsicMaterialValue(placedState);
        MiningOption mine = evaluateBestMiningTool(bot, level, pos, placedState);
        double pDrop = mine.willDrop() ? 1.0 : 0.0;
        double pRet = Math.max(0.0, Math.min(0.98, returnProbability));
        double irreversibleLoss = vMat * (1.0 - pDrop * pRet);
        double reclaimEffort = Math.min(160.0, mine.mineTicks()) * pRet * 0.35;
        return irreversibleLoss + reclaimEffort;
    }

    public static double intrinsicMaterialValue(BlockState state) {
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
        if (state.is(BlockTags.LOGS)) return 10.0;
        if (state.is(BlockTags.PLANKS) || id.contains("slab") || id.contains("stairs") || id.contains("brick")) {
            return 4.5;
        }
        if (b == Blocks.COBBLESTONE || b == Blocks.COBBLED_DEEPSLATE || b == Blocks.DIRT
            || b == Blocks.NETHERRACK || b == Blocks.STONE || b == Blocks.DEEPSLATE) {
            return 1.0;
        }
        return 8.0;
    }

    /**
     * Evaluates exact mining ticks and drop recoverability across hotbar tools using vanilla tool speed & tier rules.
     */
    public static MiningOption evaluateBestMiningTool(AgentPlayer bot, ServerLevel level, BlockPos pos, BlockState state) {
        float hardness = state.getDestroySpeed(level, pos);
        if (hardness < 0.0f) return new MiningOption(-1, 999999, false);
        if (hardness == 0.0f) return new MiningOption(bot.getInventory().selected, 1, true);

        boolean fragileNeedsSilk = isShatterWithoutSilkTouch(state);
        var inv = bot.getInventory();
        int savedSlot = inv.selected;
        int bestSlot = savedSlot;
        float bestProgress = 0.0f;
        boolean bestDrops = false;

        try {
            for (int i = 0; i < 9; i++) {
                inv.selected = i;
                ItemStack tool = inv.getItem(i);
                float prog = state.getDestroyProgress(bot, level, pos);
                boolean tierOk = !state.requiresCorrectToolForDrops() || tool.isCorrectToolForDrops(state);
                boolean drops = tierOk && (!fragileNeedsSilk || hasSilkTouch(tool));
                if (prog > bestProgress || (Math.abs(prog - bestProgress) < 1e-4f && drops && !bestDrops)) {
                    bestProgress = prog;
                    bestSlot = i;
                    bestDrops = drops;
                }
            }
        } finally {
            inv.selected = savedSlot;
        }

        int ticks = bestProgress <= 1e-5f ? 9999 : Math.max(1, (int) Math.ceil(1.0f / bestProgress));
        return new MiningOption(bestSlot, ticks, bestDrops);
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
