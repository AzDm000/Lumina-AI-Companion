package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Engine-Polymorphic Aquatic & 3D Volumetric Medium Physics Model (Minecraft 1.21.4 Vanilla Fidelity).
 *
 * <p>Unifies:
 * 1. Enchantment & status-effect capability profiling ({@link AquaticProfile}: Depth Strider, Respiration,
 *    Aqua Affinity, Riptide, Water Breathing, Conduit Power, Dolphin's Grace).
 * 2. Round-Trip Oxygen Safety Invariant for 3D underwater pathfinding, mining, and combat.
 * 3. Vanilla underwater (5x) & ungrounded/floating (5x, combined 25x) mining slowdown prediction without
 *    double-counting when already submerged/floating.
 * 4. Swim speed & vertical travel tick models for Pathfinder cost heuristics.</p>
 */
public final class AquaticPhysics {

    public static final int INFINITE_BREATH_TICKS = 100_000;
    public static final int DEFAULT_MAX_AIR_SUPPLY = 300; // 15 seconds vanilla air bar
    /** Vanilla terminal horizontal water flow drift (~0.014 / (1 - 0.80) blocks/tick) for unit getFlow(). */
    public static final double BASE_WATER_FLOW_DRIFT_PER_TICK = 0.070;
    /** Vanilla downward push in a falling waterfall column (blocks/tick). */
    public static final double FALLING_WATER_SINK_PER_TICK = 0.055;
    /** Minimum viable net ground-track speed (blocks/tick) before an upstream edge is treated as stalled. */
    public static final double MIN_UPSTREAM_GROUND_SPEED = 0.025;

    private AquaticPhysics() {}

    /**
     * Snapshot of the bot's aquatic physical capabilities derived polymorphically from vanilla
     * {@link DataComponents#ENCHANTMENTS}, {@link MobEffects}, and current air supply.
     */
    public record AquaticProfile(
        int depthStrider,
        int respiration,
        boolean aquaAffinity,
        int riptideLevel,
        boolean infiniteBreath,
        boolean dolphinsGrace,
        int airSupply,
        int maxAirSupply
    ) {
        public static final AquaticProfile UNENCHANTED_FULL_AIR = new AquaticProfile(
            0, 0, false, 0, false, false, DEFAULT_MAX_AIR_SUPPLY, DEFAULT_MAX_AIR_SUPPLY
        );

        public static AquaticProfile fromBot(@Nullable AgentPlayer bot) {
            if (bot == null) return UNENCHANTED_FULL_AIR;

            int depthStrider = 0;
            int respiration = 0;
            boolean aquaAffinity = false;
            int riptide = 0;

            ItemStack feet = bot.getItemBySlot(EquipmentSlot.FEET);
            if (!feet.isEmpty()) {
                depthStrider = getEnchantmentLevel(feet, "depth_strider");
            }
            ItemStack head = bot.getItemBySlot(EquipmentSlot.HEAD);
            if (!head.isEmpty()) {
                respiration = getEnchantmentLevel(head, "respiration");
                aquaAffinity = getEnchantmentLevel(head, "aqua_affinity") > 0;
            }

            // Scan mainhand, offhand, and hotbar for Riptide trident capability
            riptide = Math.max(riptide, getEnchantmentLevel(bot.getMainHandItem(), "riptide"));
            riptide = Math.max(riptide, getEnchantmentLevel(bot.getOffhandItem(), "riptide"));
            var inv = bot.getInventory();
            for (int i = 0; i < 9; i++) {
                ItemStack st = inv.getItem(i);
                if (!st.isEmpty()) {
                    riptide = Math.max(riptide, getEnchantmentLevel(st, "riptide"));
                }
            }

            boolean infBreath = bot.hasEffect(MobEffects.WATER_BREATHING)
                || bot.hasEffect(MobEffects.CONDUIT_POWER);
            boolean dolphins = bot.hasEffect(MobEffects.DOLPHINS_GRACE);
            int maxAir = Math.max(1, bot.getMaxAirSupply());
            int curAir = Math.max(0, Math.min(maxAir, bot.getAirSupply()));

            return new AquaticProfile(
                Math.min(3, Math.max(0, depthStrider)),
                Math.min(3, Math.max(0, respiration)),
                aquaAffinity,
                Math.min(3, Math.max(0, riptide)),
                infBreath,
                dolphins,
                curAir,
                maxAir
            );
        }

        /**
         * Expected remaining breathable ticks before drowning damage starts.
         * Vanilla Respiration r gives r/(r+1) chance per tick not to lose 1 air -> expected (r+1) ticks per air point.
         */
        public int remainingBreathTicks() {
            if (infiniteBreath) return INFINITE_BREATH_TICKS;
            return Math.max(0, airSupply) * (Math.max(0, respiration) + 1);
        }

        public int maxBreathTicks() {
            if (infiniteBreath) return INFINITE_BREATH_TICKS;
            return Math.max(1, maxAirSupply) * (Math.max(0, respiration) + 1);
        }

        /** Approximate horizontal swim speed in blocks/tick based on Depth Strider, sprint-swim, and Dolphin's Grace. */
        public double horizontalSwimBlocksPerTick(boolean sprintSwim) {
            double ds = Math.min(3, Math.max(0, depthStrider)) / 3.0;
            // Base water movement: ~0.10 b/tick wading, ~0.175 b/tick sprint-swimming; Depth Strider III approaches land walk/sprint
            double base = sprintSwim ? (0.175 + 0.105 * ds) : (0.10 + 0.11 * ds);
            if (dolphinsGrace) {
                base = Math.min(0.48, base * 1.75);
            }
            return Math.max(0.08, base);
        }

        public double horizontalSwimTicksPerBlock(boolean sprintSwim) {
            return 1.0 / horizontalSwimBlocksPerTick(sprintSwim);
        }

        /** Approximate ticks to ascend 1 block vertically in water (holding jump). */
        public double ascendTicksPerBlock() {
            return dolphinsGrace ? 5.5 : 7.5;
        }

        /** Approximate ticks to descend 1 block vertically in water (shift/dive swim). */
        public double descendTicksPerBlock() {
            return dolphinsGrace ? 4.2 : 5.5;
        }

        /** Minimum remaining breath ticks needed to safely surface from {@code depthBelowBreathSource} blocks below breath. */
        public int emergencyAscentMarginTicks(double depthBelowBreathSource) {
            return (int) Math.ceil(Math.max(0.0, depthBelowBreathSource) * ascendTicksPerBlock()) + 45;
        }

        /** True when the bot must immediately interrupt non-critical underwater work and surface to breathe. */
        public boolean needsEmergencySurface(double depthBelowBreathSource) {
            if (infiniteBreath) return false;
            return remainingBreathTicks() <= emergencyAscentMarginTicks(depthBelowBreathSource);
        }
    }

    /**
     * Round-Trip Oxygen Safety Invariant:
     * {@code swimToTargetTicks + expectedWorkTicks + ascendToBreathSourceTicks + safetyMargin <= remainingBreathTicks}.
     */
    public static boolean canSafelyExecuteUnderwater(
        AquaticProfile profile,
        double swimToTargetBlocks,
        int expectedWorkTicks,
        double depthBelowBreathSource
    ) {
        if (profile == null) return false;
        if (profile.infiniteBreath()) return true;
        double approachTicks = Math.max(0.0, swimToTargetBlocks) * profile.horizontalSwimTicksPerBlock(true);
        double returnTicks = Math.max(0.0, depthBelowBreathSource) * profile.ascendTicksPerBlock();
        double safetyMargin = 55.0; // 2.75s reserve margin
        return (approachTicks + Math.max(0, expectedWorkTicks) + returnTicks + safetyMargin) <= profile.remainingBreathTicks();
    }

    /**
     * Vanilla Minecraft 1.21.4 mining slowdown multiplier relative to dry grounded mining:
     * - Eye submerged in water without Aqua Affinity -> 5.0x slower
     * - Floating / not on ground -> 5.0x slower
     * - Both together -> 25.0x slower!
     */
    public static double miningPenaltyMultiplier(AquaticProfile profile, boolean eyeSubmerged, boolean grounded) {
        double mult = 1.0;
        boolean hasAqua = profile != null && profile.aquaAffinity();
        if (eyeSubmerged && !hasAqua) mult *= 5.0;
        if (!grounded) mult *= 5.0;
        return mult;
    }

    /** Pure-math mining tick predictor from known dry-grounded baseline ticks (deterministic for unit tests). */
    public static int predictMiningTicksFromDryGrounded(
        int dryGroundedTicks,
        AquaticProfile profile,
        boolean targetEyeSubmerged,
        boolean targetGrounded
    ) {
        if (dryGroundedTicks >= 999999) return 999999;
        if (dryGroundedTicks <= 0) return 1;
        double mult = miningPenaltyMultiplier(profile, targetEyeSubmerged, targetGrounded);
        return Math.max(1, (int) Math.ceil(dryGroundedTicks * mult));
    }

    /**
     * Context-aware mining tick predictor that normalizes out the bot's CURRENT submerged/grounded state
     * from vanilla {@code BlockState.getDestroyProgress} before applying the TARGET context multiplier.
     * Prevents both blind underestimation from dry land AND double-penalization while already underwater.
     */
    public static int predictMiningTicksInContext(
        AgentPlayer bot,
        ServerLevel level,
        BlockPos targetPos,
        BlockState targetState,
        AquaticProfile profile,
        boolean targetEyeSubmerged,
        boolean targetGrounded
    ) {
        MovementPhysics.MiningOption opt = MovementPhysics.evaluateBestMiningTool(bot, level, targetPos, targetState);
        if (opt.mineTicks() >= 9999) return opt.mineTicks();
        boolean curSubmerged = bot.isEyeInFluid(FluidTags.WATER);
        boolean curGrounded = bot.onGround();
        double curMult = miningPenaltyMultiplier(profile, curSubmerged, curGrounded);
        double tgtMult = miningPenaltyMultiplier(profile, targetEyeSubmerged, targetGrounded);
        return Math.max(1, (int) Math.ceil(opt.mineTicks() * (tgtMult / curMult)));
    }

    /**
     * Estimates vertical distance (blocks) from {@code pos} up to the nearest observed breath source
     * strictly respecting zero X-Ray visibility (never peeks through unobserved ceilings).
     */
    public static double estimateObservedDepthToBreath(
        @Nullable LocalVoxelGrid grid,
        @Nullable ServerLevel level,
        @Nullable SubjectiveWorldView wv,
        BlockPos pos
    ) {
        if (pos == null) return 0.0;
        if (grid != null && grid.isInitialized()) {
            BlockPos breath = grid.findNearestBreathSource(pos, 14);
            if (breath != null) {
                double horiz = Math.hypot(breath.getX() - pos.getX(), breath.getZ() - pos.getZ());
                double vert = Math.max(0.0, breath.getY() - pos.getY());
                return vert + horiz * 0.55;
            }
        }
        if (level != null) {
            BlockPos.MutableBlockPos mp = pos.mutable();
            for (int dy = 0; dy <= 16; dy++) {
                mp.set(pos.getX(), pos.getY() + dy, pos.getZ());
                if (wv != null && !wv.isKnownOrOpenSky(level, mp.getX(), mp.getY(), mp.getZ())) {
                    // Unobserved ceiling/water column: conservatively assume deeper ascent needed
                    return Math.max(dy + 4.0, 8.0);
                }
                BlockState st = level.getBlockState(mp);
                if (st.is(Blocks.BUBBLE_COLUMN)) return dy;
                if (!st.getFluidState().is(FluidTags.WATER)) {
                    if (st.getCollisionShape(level, mp).isEmpty()) {
                        return dy; // Found air surface!
                    }
                    // Hit solid ceiling underwater (submerged cave roof) -> conservative horizontal detour estimate
                    return Math.max(dy + 6.0, 10.0);
                }
            }
            return 16.0;
        }
        return 6.0;
    }

    /** True if {@code pos} is inside water (including submerged non-solid plants / bubble column). */
    public static boolean isWaterPassable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.getFluidState().is(FluidTags.WATER) && st.getCollisionShape(level, pos).isEmpty();
    }

    /** True if {@code pos} is a water cell with breathable air directly above OR a bubble column. */
    public static boolean isLiveBreathSource(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.is(Blocks.BUBBLE_COLUMN)) return true;
        if (st.getCollisionShape(level, pos).isEmpty() && !st.getFluidState().is(FluidTags.WATER)) {
            return true; // Dry breathable air
        }
        if (st.getFluidState().is(FluidTags.WATER)) {
            BlockState above = level.getBlockState(pos.above());
            return above.getCollisionShape(level, pos.above()).isEmpty()
                && !above.getFluidState().is(FluidTags.WATER);
        }
        return false;
    }

    /**
     * Converts vanilla {@link FluidState#getFlow} and {@link FlowingFluid#FALLING} into physical drift velocity
     * (blocks/tick), discounted smoothly by Depth Strider enchantment level.
     */
    public static Vec3 computeFluidDriftVelocity(Vec3 vanillaFlow, boolean fallingWater, int depthStrider) {
        if (vanillaFlow == null) vanillaFlow = Vec3.ZERO;
        double dsScale = 1.0 - 0.18 * Math.min(3, Math.max(0, depthStrider));
        double vx = vanillaFlow.x * BASE_WATER_FLOW_DRIFT_PER_TICK * dsScale;
        double vz = vanillaFlow.z * BASE_WATER_FLOW_DRIFT_PER_TICK * dsScale;
        double vy = (fallingWater ? -FALLING_WATER_SINK_PER_TICK : vanillaFlow.y * BASE_WATER_FLOW_DRIFT_PER_TICK) * dsScale;
        return new Vec3(vx, vy, vz);
    }

    /** Zero-X-Ray fluid drift sampler for Pathfinder & MovementExecutor (only inspects known/open-sky water cells). */
    public static Vec3 sampleObservedFluidDrift(
        ServerLevel level, @Nullable SubjectiveWorldView wv, BlockPos pos, int depthStrider
    ) {
        if (level == null || pos == null) return Vec3.ZERO;
        if (wv != null && !wv.isKnownOrOpenSky(level, pos.getX(), pos.getY(), pos.getZ())) {
            return Vec3.ZERO;
        }
        FluidState fs = level.getFluidState(pos);
        if (!fs.is(FluidTags.WATER)) return Vec3.ZERO;
        Vec3 rawFlow = fs.getFlow(level, pos);
        boolean falling = fs.hasProperty(FlowingFluid.FALLING) && fs.getValue(FlowingFluid.FALLING);
        if (rawFlow.lengthSqr() < 1e-6 && !falling) return Vec3.ZERO;
        return computeFluidDriftVelocity(rawFlow, falling, depthStrider);
    }

    /**
     * Exact Zermelo river-crossing travel-time model (ticks to traverse {@code stepDelta} in flowing water):
     * {@code v_eff(u) = v_swim * sqrt(1 - (||v_flow_perp|| / v_swim)^2) + (v_flow . u)}.
     * Returns {@link Double#POSITIVE_INFINITY} when opposing/cross current stalls or reverses forward progress.
     */
    public static double computeFlowAwareSwimTicks(double baseSwimSpeed, Vec3 stepDelta, Vec3 flowDrift) {
        if (stepDelta == null) return 1.0;
        double dist = stepDelta.length();
        if (dist < 1e-5) return 1.0;
        double vSwim = Math.max(0.05, baseSwimSpeed);
        if (flowDrift == null || flowDrift.lengthSqr() < 1e-8) {
            return dist / vSwim;
        }
        Vec3 u = stepDelta.scale(1.0 / dist);
        double vAlong = flowDrift.dot(u);
        Vec3 vPerp = flowDrift.subtract(u.scale(vAlong));
        double perpRatioSq = vPerp.lengthSqr() / (vSwim * vSwim);
        if (perpRatioSq >= 1.0) {
            return Double.POSITIVE_INFINITY;
        }
        double vEff = vSwim * Math.sqrt(1.0 - perpRatioSq) + vAlong;
        if (vEff <= MIN_UPSTREAM_GROUND_SPEED) {
            return Double.POSITIVE_INFINITY;
        }
        return dist / vEff;
    }

    /**
     * Zermelo Crab-Angle Feedforward Heading:
     * Cancels perpendicular lateral current drift {@code v_flow_perp} while preserving >=0.626 forward alignment
     * (so sprint-swim {@code forwardInput > 0.55} stays engaged and river-bank exits hit cleanly without overshooting).
     */
    public static Vec3 computeZermeloHeading(Vec3 worldDelta, Vec3 flowDrift, double swimSpeed) {
        if (worldDelta == null) return Vec3.ZERO;
        double hLen = Math.hypot(worldDelta.x, worldDelta.z);
        if (hLen < 1e-4) return worldDelta;
        double ux = worldDelta.x / hLen;
        double uz = worldDelta.z / hLen;
        if (flowDrift == null) {
            return new Vec3(ux, 0.0, uz);
        }
        double fx = flowDrift.x;
        double fz = flowDrift.z;
        double along = fx * ux + fz * uz;
        double px = fx - along * ux;
        double pz = fz - along * uz;
        double pLen = Math.hypot(px, pz);
        if (pLen < 1e-4) {
            return new Vec3(ux, 0.0, uz);
        }
        double vSwim = Math.max(0.08, swimSpeed);
        double sinPhi = Math.min(0.78, pLen / vSwim);
        double cosPhi = Math.sqrt(Math.max(0.0, 1.0 - sinPhi * sinPhi));
        double cx = cosPhi * ux - sinPhi * (px / pLen);
        double cz = cosPhi * uz - sinPhi * (pz / pLen);
        return new Vec3(cx, 0.0, cz);
    }

    /**
     * Shallow-Water Anti-Bounce Invariant:
     * Never hold jump in shallow flowing streams (<0.55m deep, eye dry, flat floor, unobstructed) —
     * leaving ground drops riverbed traction and causes the current to flush the bot backward!
     */
    public static boolean shouldKeepAfloatInSurfaceWater(
        boolean eyeInWater, double fluidHeight, boolean horizontalCollision, boolean stepHigher
    ) {
        return eyeInWater || fluidHeight > 0.55 || horizontalCollision || stepHigher;
    }

    /**
     * Physics-driven upstream sprint-swim engagement:
     * Automatically activates sprint-swim (~2x thrust via vanilla 0.90 vs 0.80 water drag) whenever swimming
     * against a measurable opposing current in swimmable water with sufficient hunger.
     */
    public static boolean shouldAutoSprintUpstream(
        double fluidHeight, Vec3 stepDeltaHoriz, Vec3 flowDrift, int foodLevel
    ) {
        if (foodLevel <= 6 || fluidHeight < 0.35 || stepDeltaHoriz == null || flowDrift == null) return false;
        double hLen = Math.hypot(stepDeltaHoriz.x, stepDeltaHoriz.z);
        if (hLen < 1e-4) return false;
        double opposing = -(flowDrift.x * (stepDeltaHoriz.x / hLen) + flowDrift.z * (stepDeltaHoriz.z / hLen));
        return opposing >= 0.015;
    }

    private static int getEnchantmentLevel(ItemStack stack, String pathName) {
        if (stack == null || stack.isEmpty()) return 0;
        ItemEnchantments ench = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        if (ench.isEmpty()) return 0;
        for (var entry : ench.entrySet()) {
            String path = entry.getKey().unwrapKey().map(k -> k.location().getPath()).orElse("");
            if (pathName.equals(path)) {
                return entry.getIntValue();
            }
        }
        return 0;
    }
}
