package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Capability-driven, 100% vanilla-fair fall mitigation planner & executor.
 * - Protects building areas: checks Flan permissions & nearby water-fragile blocks (redstone, carpets,
 *   torches, rails, crops) so she prefers Boat / Powder Snow / Slime / Hay / Wind Charge over flooding redstone!
 * - Uses GazeController smooth high-urgency flicks instead of 1-tick teleport head snaps.
 * - Registers placed soft blocks / fluids into EphemeralBlockTracker for Leave-No-Trace cleanup.
 */
public final class FallMitigation {

    public enum Strategy {
        NONE,
        NATURAL_SAFE,
        WATER_BUCKET,
        POWDER_SNOW_BUCKET,
        BOAT_CLUTCH,
        SOFT_BLOCK_CLUTCH,
        WIND_CHARGE
    }

    public record Plan(Strategy strategy, double expectedDamage, double extraTickCost, int hotbarSlot) {
        public boolean isViable() {
            return strategy != Strategy.NONE;
        }
    }

    /** Exact discrete drag-gravity 3D ballistic landing prediction (unifies vertical drops & sprint/knockback arcs). */
    public record BallisticImpact(
        BlockPos groundBlock,
        BlockPos landingAir,
        Vec3 hitVec,
        double ticksToImpact,
        double verticalDrop
    ) {}

    /**
     * Integrates vanilla Minecraft air kinematics (p_{k+1} = p_k + v_k; v_{y,k+1} = (v_{y,k} - 0.08) * 0.98;
     * v_{xz,k+1} = v_{xz,k} * 0.91) along piecewise tick chords to locate the 3D landing surface and exact
     * time-to-impact in ticks. Reduces identically to a vertical ray when horizontal speed is zero.
     */
    @Nullable
    public static BallisticImpact predictBallisticImpact(
        BlockGetter level,
        Vec3 feetPos,
        Vec3 velocity,
        int maxTicks,
        CollisionContext collisionContext
    ) {
        if (level == null || feetPos == null || velocity == null) return null;
        int steps = Math.max(1, Math.min(maxTicks, 32));
        Vec3 cur = feetPos;
        double vx = velocity.x;
        double vy = velocity.y;
        double vz = velocity.z;

        for (int k = 0; k < steps; k++) {
            Vec3 next = new Vec3(cur.x + vx, cur.y + vy, cur.z + vz);
            if (cur.distanceToSqr(next) > 1e-8) {
                BlockHitResult hit = level.clip(new ClipContext(
                    cur, next, ClipContext.Block.COLLIDER, ClipContext.Fluid.ANY, collisionContext
                ));
                if (hit.getType() == HitResult.Type.BLOCK) {
                    // Side-wall graze during horizontal knockback: zero horizontal drift and continue vertical drop trace
                    // instead of misreading the vertical wall top as our landing floor!
                    if (hit.getDirection() != Direction.UP && hit.getDirection() != Direction.DOWN
                        && Math.abs(vx) + Math.abs(vz) > 1e-3) {
                        Vec3 nudged = hit.getLocation().add(
                            hit.getDirection().getStepX() * 0.12,
                            0.0,
                            hit.getDirection().getStepZ() * 0.12
                        );
                        cur = nudged;
                        vx = 0.0;
                        vz = 0.0;
                        vy = (vy - 0.08) * 0.98;
                        continue;
                    }
                    double segLen = cur.distanceTo(next);
                    double hitDist = cur.distanceTo(hit.getLocation());
                    double frac = segLen > 1e-6 ? Math.max(0.0, Math.min(1.0, hitDist / segLen)) : 0.0;
                    double ticksToImpact = k + frac;
                    double verticalDrop = Math.max(0.0, feetPos.y - hit.getLocation().y);
                    BlockPos ground = hit.getBlockPos();
                    BlockPos landingAir = ground.above();
                    Vec3 hitVec = new Vec3(ground.getX() + 0.5, ground.getY() + 1.0, ground.getZ() + 0.5);
                    return new BallisticImpact(ground, landingAir, hitVec, ticksToImpact, verticalDrop);
                }
            }
            cur = next;
            vx *= 0.91;
            vz *= 0.91;
            vy = (vy - 0.08) * 0.98;
        }
        return null;
    }

    /** True if {@code pos} currently holds a scoopable water source or powder snow block. */
    public static boolean isFluidSourcePresent(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return (state.is(Blocks.WATER) && state.getFluidState().isSource()) || state.is(Blocks.POWDER_SNOW);
    }

    /**
     * Unified Verified Fluid Scoop Primitive (shared by MLG recovery, fire-douse pickup, and ephemeral cleanup):
     * Enforces eye-position reach, physical gaze alignment, fluid-appropriate vanilla interaction, and
     * post-condition world-state verification (never reports success if interaction was swallowed or missed!).
     */
    public static boolean tryScoopFluidSource(
        AgentPlayer bot,
        ServerLevel level,
        BlockPos target,
        int emptyBucketHotbarSlot
    ) {
        if (emptyBucketHotbarSlot < 0 || emptyBucketHotbarSlot >= 9) return false;
        if (!bot.getInventory().getItem(emptyBucketHotbarSlot).is(Items.BUCKET)) return false;
        Vec3 targetCenter = Vec3.atCenterOf(target);
        double reachSq = MovementPhysics.BLOCK_INTERACT_REACH * MovementPhysics.BLOCK_INTERACT_REACH;
        if (bot.getEyePosition().distanceToSqr(targetCenter) > reachSq) return false;
        if (!GazeController.isLookAligned(bot, targetCenter, 16.0f)) return false;

        BlockState before = level.getBlockState(target);
        boolean isWaterSource = before.is(Blocks.WATER) && before.getFluidState().isSource();
        boolean isPowderSnow = before.is(Blocks.POWDER_SNOW);
        if (!isWaterSource && !isPowderSnow) {
            return true; // Already vanished externally
        }

        bot.getInventory().selected = emptyBucketHotbarSlot;
        if (isWaterSource) {
            bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
        } else {
            BlockHitResult hit = new BlockHitResult(targetCenter, Direction.UP, target, false);
            bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
        }
        bot.swing(InteractionHand.MAIN_HAND, true);

        // Strict post-condition verification: only succeed if the fluid source was genuinely removed!
        return !isFluidSourcePresent(level, target);
    }

    private Strategy activeStrategy = Strategy.NONE;
    private BlockPos placedBlockPos = null;
    private int pickupWaitTicks = 0;
    private int recoveryElapsedTicks = 0;
    private int boatDismountTicks = 0;
    private int lastWindChargeTick = -100;

    public static Plan selectBestPlan(
        ServerLevel level,
        @Nullable AgentPlayer bot,
        double dropBlocks,
        BlockPos landingAirPos,
        double maxAcceptableDamage,
        boolean allowMlgTools
    ) {
        double naturalDmg = MovementPhysics.predictFallDamage(level, bot, dropBlocks, landingAirPos);
        if (naturalDmg <= maxAcceptableDamage) {
            return new Plan(Strategy.NATURAL_SAFE, naturalDmg, naturalDmg * 2.5, -1);
        }
        if (!allowMlgTools || bot == null) {
            return new Plan(Strategy.NONE, naturalDmg, Double.POSITIVE_INFINITY, -1);
        }

        Inventory inv = bot.getInventory();
        boolean ultraWarm = level.dimensionType().ultraWarm();
        boolean canPlaceClaim = CompatBridge.canPlaceInClaim(bot, landingAirPos);
        boolean canBucketClaim = CompatBridge.canUseBucketInClaim(bot, landingAirPos);
        boolean canPlaceAtLanding = canPlaceClaim
            && level.getBlockState(landingAirPos).canBeReplaced()
            && Pathfinder.isFullSolidTop(level, landingAirPos.below());

        // Check if water at landingAirPos would destroy redstone, carpets, torches, or crops within 2 blocks!
        boolean waterWouldGriefFragile = MovementPhysics.hasWaterFragileNearby(level, landingAirPos, 2);

        // Unified Cost-Risk Evaluation across ALL viable hotbar fall-mitigation affordances (zero rigid priority cascade!):
        // Each candidate computes totalCost = expectedDamage * 25.0 + griefPenalty + executionRiskCost.
        Plan best = new Plan(Strategy.NONE, naturalDmg, Double.POSITIVE_INFINITY, -1);
        double bestTotalCost = Double.POSITIVE_INFINITY;

        for (int slot = 0; slot < 9; slot++) {
            ItemStack st = inv.getItem(slot);
            if (st.isEmpty()) continue;

            Plan cand = null;
            double griefPenalty = 0.0;

            if (!ultraWarm && st.is(Items.WATER_BUCKET) && canPlaceAtLanding && canBucketClaim) {
                if (!waterWouldGriefFragile) {
                    cand = new Plan(Strategy.WATER_BUCKET, 0.0, MovementPhysics.MLG_RISK_PENALTY, slot);
                } else if (naturalDmg >= bot.getHealth() - 1.0f) {
                    griefPenalty = 90.0;
                    cand = new Plan(Strategy.WATER_BUCKET, 0.0, MovementPhysics.MLG_RISK_PENALTY + griefPenalty, slot);
                }
            } else if (st.is(Items.POWDER_SNOW_BUCKET) && canPlaceAtLanding && canBucketClaim) {
                cand = new Plan(Strategy.POWDER_SNOW_BUCKET, 0.0, MovementPhysics.MLG_RISK_PENALTY + 2.0, slot);
            } else if (st.getItem() instanceof BoatItem && hasBoatLandingClearance(level, landingAirPos)) {
                cand = new Plan(Strategy.BOAT_CLUTCH, 0.0, MovementPhysics.MLG_RISK_PENALTY + 4.5, slot);
            } else if (st.is(Items.WIND_CHARGE) && !bot.getCooldowns().isOnCooldown(st)) {
                cand = new Plan(Strategy.WIND_CHARGE, 0.0, MovementPhysics.MLG_RISK_PENALTY + 6.5, slot);
            } else if (canPlaceAtLanding && st.getItem() instanceof net.minecraft.world.item.BlockItem bi) {
                double dmgMult = estimateBlockFallDamageMultiplier(bi.getBlock());
                if (dmgMult < 0.99) {
                    double residual = naturalDmg * dmgMult;
                    if (residual <= Math.max(maxAcceptableDamage, bot.getHealth() * 0.25)) {
                        double extraCost = MovementPhysics.MLG_RISK_PENALTY + (dmgMult <= 0.01 ? 3.0 : 4.5) + residual * 2.0;
                        cand = new Plan(Strategy.SOFT_BLOCK_CLUTCH, residual, extraCost, slot);
                    }
                }
            }

            if (cand != null) {
                double totalCost = cand.expectedDamage() * 25.0 + cand.extraTickCost();
                if (totalCost < bestTotalCost) {
                    bestTotalCost = totalCost;
                    best = cand;
                }
            }
        }
        return best;
    }

    /** Derives fall-damage multiplier polymorphically from block physical behavior (Slime/Cobweb/Hay/Honey/Bed). */
    private static double estimateBlockFallDamageMultiplier(net.minecraft.world.level.block.Block block) {
        if (block instanceof net.minecraft.world.level.block.SlimeBlock
            || block instanceof net.minecraft.world.level.block.WebBlock) {
            return 0.0;
        }
        if (block instanceof net.minecraft.world.level.block.HayBlock
            || block instanceof net.minecraft.world.level.block.HoneyBlock) {
            return 0.20;
        }
        if (block instanceof net.minecraft.world.level.block.BedBlock) {
            return 0.50;
        }
        return 1.0;
    }

    public static boolean hasBoatLandingClearance(ServerLevel level, BlockPos landingAirPos) {
        if (!Pathfinder.isFullSolidTop(level, landingAirPos.below())) return false;
        double cx = landingAirPos.getX() + 0.5;
        double cy = landingAirPos.getY();
        double cz = landingAirPos.getZ() + 0.5;
        double half = MovementPhysics.BOAT_WIDTH * 0.5 + 0.05;
        AABB boatBox = new AABB(cx - half, cy + 0.02, cz - half, cx + half, cy + MovementPhysics.BOAT_HEIGHT + 0.2, cz + half);
        if (!level.noCollision(boatBox)) return false;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (Pathfinder.isHazard(level, landingAirPos.offset(dx, 0, dz))) return false;
            }
        }
        return true;
    }

    public boolean isBusy() {
        return placedBlockPos != null || boatDismountTicks > 0;
    }

    public void reset() {
        activeStrategy = Strategy.NONE;
        placedBlockPos = null;
        pickupWaitTicks = 0;
        recoveryElapsedTicks = 0;
        boatDismountTicks = 0;
    }

    public boolean tick(AgentPlayer bot, ChannelArbiter arbiter, GazeController gaze) {
        ServerLevel level = bot.serverLevel();

        // Phase A: Post-landing Boat dismount
        if (boatDismountTicks > 0) {
            boatDismountTicks--;
            if (bot.isPassenger() && bot.getVehicle() instanceof AbstractBoat boat) {
                if (boat.onGround() || boatDismountTicks == 0) {
                    bot.stopRiding();
                    boatDismountTicks = 0;
                }
            } else {
                boatDismountTicks = 0;
            }
        }

        // Phase B: Immediate post-landing Water / Powder Snow bucket recovery (eye-reach + verified post-condition!)
        if (placedBlockPos != null) {
            if (pickupWaitTicks > 0) {
                pickupWaitTicks--;
                return false;
            }
            if (bot.onGround() || bot.isInWater() || bot.isInPowderSnow) {
                BlockPos target = placedBlockPos;
                boolean isRecoverable = isFluidSourcePresent(level, target);
                double eyeDistSq = bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(target));
                double reachSq = MovementPhysics.BLOCK_INTERACT_REACH * MovementPhysics.BLOCK_INTERACT_REACH;
                if (isRecoverable && eyeDistSq <= reachSq) {
                    int emptySlot = findHotbarItem(bot.getInventory(), Items.BUCKET);
                    if (emptySlot >= 0) {
                        arbiter.submit(ChannelArbiter.Channel.LOOK, 92, 2, "mlg_pickup",
                            () -> gaze.trackPoint(bot, Vec3.atCenterOf(target), 1.45f, false));
                        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 92, 2, "mlg_pickup", true, () -> {
                            if (tryScoopFluidSource(bot, level, target, emptySlot)) {
                                EphemeralBlockTracker.markRemoved(level, target);
                                placedBlockPos = null;
                                recoveryElapsedTicks = 0;
                                activeStrategy = Strategy.NONE;
                            }
                        });
                        if (++recoveryElapsedTicks > 25) {
                            // Do NOT markRemoved on timeout if fluid is still in world — Leave-No-Trace retains it!
                            placedBlockPos = null;
                            recoveryElapsedTicks = 0;
                            activeStrategy = Strategy.NONE;
                        }
                        return true;
                    }
                }
                if (!isRecoverable) {
                    EphemeralBlockTracker.markRemoved(level, target);
                    placedBlockPos = null;
                    recoveryElapsedTicks = 0;
                    activeStrategy = Strategy.NONE;
                } else if (eyeDistSq > reachSq || ++recoveryElapsedTicks > 25) {
                    // Outside eye reach or timed out: release immediate clutch loop, keep EphemeralBlockTracker intact!
                    placedBlockPos = null;
                    recoveryElapsedTicks = 0;
                    activeStrategy = Strategy.NONE;
                }
            }
            return false;
        }

        // Phase C: Midair 3D Ballistic Fall Prediction & Pre-Aiming + Clutch Execution
        if (bot.gameMode.getGameModeForPlayer() == GameType.CREATIVE) return false;
        if (bot.onGround() || bot.isInWater() || bot.isPassenger() || bot.isFallFlying() || bot.isNoGravity()) {
            return false;
        }
        Vec3 vel = bot.getDeltaMovement();
        if (vel.y >= -0.35) return false;

        BallisticImpact impact = predictBallisticImpact(level, bot.position(), vel, 16, CollisionContext.of(bot));
        if (impact == null) return false;

        double distFeetToGround = impact.verticalDrop();
        double projectedFall = bot.fallDistance + distFeetToGround;
        BlockPos groundBlock = impact.groundBlock();
        BlockPos landingAir = impact.landingAir();
        Plan plan = selectBestPlan(level, bot, projectedFall, landingAir, 2.0, true);
        if (!plan.isViable() || plan.strategy() == Strategy.NATURAL_SAFE) {
            return false;
        }

        Vec3 hitVec = impact.hitVec();
        double leadDist = MovementPhysics.mlgTriggerLeadDistance(vel.y);
        if (impact.ticksToImpact() > 2.6 && distFeetToGround > leadDist) {
            // Early 3D ballistic pre-aim during descent: smoothly track predicted landing spot!
            arbiter.submit(ChannelArbiter.Channel.LOOK, 91, 1, "mlg_preaim",
                () -> gaze.trackPoint(bot, hitVec, 1.45f, false));
            return false;
        }

        return executePlan(bot, level, arbiter, gaze, plan, groundBlock, landingAir, hitVec, distFeetToGround);
    }

    private boolean executePlan(
        AgentPlayer bot,
        ServerLevel level,
        ChannelArbiter arbiter,
        GazeController gaze,
        Plan plan,
        BlockPos groundBlock,
        BlockPos landingAir,
        Vec3 hitVec,
        double distFeetToGround
    ) {
        double reachSq = bot.getEyePosition().distanceToSqr(hitVec);
        if (reachSq > MovementPhysics.BLOCK_INTERACT_REACH * MovementPhysics.BLOCK_INTERACT_REACH) {
            arbiter.submit(ChannelArbiter.Channel.LOOK, 94, 1, "mlg_preaim",
                () -> gaze.trackPoint(bot, hitVec, 1.55f, false));
            return false;
        }

        switch (plan.strategy()) {
            case WATER_BUCKET, POWDER_SNOW_BUCKET, SOFT_BLOCK_CLUTCH -> {
                arbiter.submit(ChannelArbiter.Channel.LOOK, 96, 2, "mlg_catch",
                    () -> gaze.trackPoint(bot, hitVec, 1.60f, false));
                arbiter.submit(ChannelArbiter.Channel.MOVE, 94, 2, "mlg_catch_posture",
                    () -> bot.setSprinting(false));
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 96, 2, "mlg_catch", true, () -> {
                    if (!GazeController.isLookAligned(bot, hitVec, 18.0f)) {
                        return; // Physical gaze gate: must pitch down onto landing spot before placing MLG block/water
                    }
                    arbiter.selectHotbarSlot(bot, plan.hotbarSlot());
                    BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, groundBlock, false);
                    InteractionResult res = bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                    if (!res.consumesAction() && plan.strategy() == Strategy.WATER_BUCKET) {
                        bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                    }
                    arbiter.swingMainHand(bot);
                    BlockState after = level.getBlockState(landingAir);
                    if (!after.isAir()) {
                        EphemeralBlockTracker.recordPlacedBlock(level, landingAir, after, "mlg_save");
                    }
                    if (plan.strategy() == Strategy.WATER_BUCKET || plan.strategy() == Strategy.POWDER_SNOW_BUCKET) {
                        this.placedBlockPos = landingAir;
                        this.activeStrategy = plan.strategy();
                        this.pickupWaitTicks = 3;
                    }
                });
                return true;
            }
            case BOAT_CLUTCH -> {
                if (distFeetToGround > 3.2) {
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 94, 1, "mlg_boat_aim",
                        () -> gaze.trackPoint(bot, hitVec, 1.55f, false));
                    return false;
                }
                arbiter.submit(ChannelArbiter.Channel.LOOK, 96, 2, "mlg_boat",
                    () -> gaze.trackPoint(bot, hitVec, 1.60f, false));
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 96, 2, "mlg_boat", true, () -> {
                    if (!GazeController.isLookAligned(bot, hitVec, 18.0f)) {
                        return;
                    }
                    java.util.Set<java.util.UUID> existingBoats = new java.util.HashSet<>();
                    for (AbstractBoat b : level.getEntitiesOfClass(AbstractBoat.class, bot.getBoundingBox().inflate(3.0, 3.5, 3.0))) {
                        existingBoats.add(b.getUUID());
                    }
                    arbiter.selectHotbarSlot(bot, plan.hotbarSlot());
                    bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                    arbiter.swingMainHand(bot);
                    List<AbstractBoat> boats = level.getEntitiesOfClass(
                        AbstractBoat.class,
                        bot.getBoundingBox().inflate(2.4, 3.2, 2.4),
                        b -> b.isAlive() && b.getPassengers().isEmpty() && !existingBoats.contains(b.getUUID())
                    );
                    if (!boats.isEmpty()) {
                        // Vanilla right-click interaction strictly on our freshly placed boat (never hijacks a player's boat!)
                        bot.interactOn(boats.get(0), InteractionHand.MAIN_HAND);
                        this.boatDismountTicks = 6;
                        this.activeStrategy = Strategy.BOAT_CLUTCH;
                    }
                });
                return true;
            }
            case WIND_CHARGE -> {
                if (distFeetToGround > 3.2 || bot.tickCount - lastWindChargeTick < 12) return false;
                arbiter.submit(ChannelArbiter.Channel.LOOK, 96, 2, "mlg_wind",
                    () -> gaze.trackAngles(bot, bot.getYRot(), 88.5f, 1.60f, false, 2.0f));
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 96, 2, "mlg_wind", true, () -> {
                    if (bot.getXRot() < 60.0f) {
                        return; // Must actually look downward before firing wind charge at feet
                    }
                    arbiter.selectHotbarSlot(bot, plan.hotbarSlot());
                    bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                    arbiter.swingMainHand(bot);
                    this.lastWindChargeTick = bot.tickCount;
                });
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    public static int findHotbarItem(Inventory inv, Item target) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(target)) return i;
        }
        return -1;
    }

    public static int findHotbarBoat(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).getItem() instanceof BoatItem) return i;
        }
        return -1;
    }
}
