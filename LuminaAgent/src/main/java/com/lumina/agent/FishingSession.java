package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Domain ExecutionSession for Open-Water Physics Fishing (Bobber Plunge Observation + Human Reflex).
 * Extracted out of {@link AutonomyEngine} with zero reflection and deterministic pause/cancel cleanup.
 */
public final class FishingSession implements ExecutionSession {

    public record FishingSpotPair(BlockPos shore, BlockPos water, double score) {}

    public interface Host {
        void markProgress();
        void recordSelfHarvestSpot(BlockPos pos, double radius, int sweepTicks);
        void completeProject(AgentPlayer bot, double satiation);
        void abortProject(AgentPlayer bot, String reason, boolean applyCooldown);
    }

    private final Host host;
    @Nullable private FishingSpotPair cachedSpot = null;
    private long cachedAtMs = 0L;

    @Nullable private BlockPos shorePos = null;
    @Nullable private BlockPos waterPos = null;
    private int hookAgeTicks = 0;
    private int fishCaught = 0;
    private int recastCooldown = 0;
    private int consecutiveDryMisses = 0;
    private boolean biteQueuedThisDip = false;
    private boolean completed = false;

    public FishingSession(Host host) {
        this.host = host;
    }

    @Override
    public String sessionName() {
        return "leisure_fishing";
    }

    @Override
    public boolean isActive() {
        return shorePos != null && waterPos != null;
    }

    @Override
    public boolean isCompleted() {
        return completed;
    }

    @Nullable private BlockPos lastScanOrigin = null;

    /** Pure-logic negative-cache-aware TTL check: prevents 57x57 cave rescans every 2s when cachedSpot == null! */
    static boolean shouldRescanFishingSpot(
        long cachedAtMs, @Nullable BlockPos lastScanOrigin, @Nullable FishingSpotPair cachedSpot, BlockPos botPos, long nowMs
    ) {
        if (cachedAtMs == 0L || nowMs - cachedAtMs > 12_000L) return true;
        if (lastScanOrigin != null && lastScanOrigin.distSqr(botPos) > 16.0 * 16.0) return true;
        return cachedSpot != null && cachedSpot.shore().distSqr(botPos) > 42.0 * 42.0;
    }

    @Nullable
    public FishingSpotPair getOrRefreshCachedSpot(ServerLevel level, AgentPlayer bot, long nowMs) {
        BlockPos bp = bot.blockPosition();
        if (shouldRescanFishingSpot(cachedAtMs, lastScanOrigin, cachedSpot, bp, nowMs)) {
            cachedSpot = findBestOpenWaterFishingPair(level, bot, 28);
            cachedAtMs = nowMs;
            lastScanOrigin = bp.immutable();
        }
        return cachedSpot;
    }

    public boolean hasCachedSpot() {
        return cachedSpot != null;
    }

    @Override
    public void onPause() {
        biteQueuedThisDip = false;
    }

    @Override
    public void onCancel(@Nullable AgentPlayer bot) {
        shorePos = null;
        waterPos = null;
        hookAgeTicks = 0;
        fishCaught = 0;
        recastCooldown = 0;
        consecutiveDryMisses = 0;
        biteQueuedThisDip = false;
        completed = false;
        if (bot != null && bot.fishing != null) {
            bot.fishing.discard();
        }
    }

    @Override
    public void tick(SessionContext ctx) {
        ServerLevel level = ctx.level();
        AgentPlayer bot = ctx.bot();
        MovementExecutor moveExec = ctx.moveExec();
        FallMitigation fallMit = ctx.fallMit();
        GazeController gaze = ctx.gaze();
        ChannelArbiter arbiter = ctx.arbiter();

        int rodSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.getItem() instanceof FishingRodItem);
        if (rodSlot < 0) {
            host.abortProject(bot, "missing_fishing_rod", false);
            return;
        }

        if (shorePos == null || waterPos == null) {
            FishingSpotPair pair = cachedSpot != null
                && cachedSpot.shore().distSqr(bot.blockPosition()) <= 36.0 * 36.0
                ? cachedSpot
                : findBestOpenWaterFishingPair(level, bot, 28);
            if (pair == null) {
                host.abortProject(bot, "no_open_water_shore", true);
                return;
            }
            shorePos = pair.shore();
            waterPos = pair.water();
            cachedSpot = pair;
            fishCaught = 0;
            completed = false;
        }

        // Strictly require standing on the dry shoreline bank (!isInWater && onGround) within 0.95m BEFORE casting!
        if (bot.isInWater() || !bot.onGround()
            || bot.position().distanceTo(Vec3.atBottomCenterOf(shorePos)) > 0.95) {
            if (bot.fishing != null) {
                submitReelOrCastRod(level, bot, rodSlot, arbiter, null);
            }
            moveExec.tickNavigate(bot, NavigationGoal.StandPoint.exact(shorePos), false, false, false, 0.86, true, fallMit, arbiter);
            return;
        }
        if (moveExec.getActiveGoal() != null) {
            moveExec.clear();
        }

        double castHorizDist = Math.hypot(waterPos.getX() - shorePos.getX(), waterPos.getZ() - shorePos.getZ());
        Vec3 castAimPoint = Vec3.atCenterOf(waterPos).add(0, Math.max(1.2, castHorizDist * 0.28), 0);
        arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 0, "fishing_watch_bobber", () -> {
            Vec3 aim = bot.fishing != null ? bot.fishing.position().add(0, 0.10, 0) : castAimPoint;
            gaze.trackPoint(bot, aim, 0.58f, false);
        });

        if (recastCooldown > 0) {
            recastCooldown--;
            AutonomyEngine.pickupDropsAroundPublic(level, bot, bot.blockPosition(), 4.2);
            return;
        }

        FishingHook hook = bot.fishing;
        if (hook == null || !hook.isAlive()) {
            Vec3 toWater = castAimPoint.subtract(bot.getEyePosition());
            double hDist = Math.hypot(toWater.x, toWater.z);
            float wantYaw = (float) Math.toDegrees(Math.atan2(-toWater.x, toWater.z));
            float yawDiff = Math.abs(net.minecraft.util.Mth.wrapDegrees(wantYaw - bot.getYRot()));
            if (hDist > 0.5 && yawDiff > 12.0f) {
                return;
            }
            hookAgeTicks = 0;
            biteQueuedThisDip = false;
            final BlockPos shoreSnap = shorePos;
            final BlockPos waterSnap = waterPos;
            submitReelOrCastRod(level, bot, rodSlot, arbiter, () -> {
                recastCooldown = 16;
                host.markProgress();
                AgentTelemetryProbe.record("AUTONOMY", "FISHING_CAST", 2_000L,
                    "shore=" + shoreSnap.toShortString() + " water=" + waterSnap.toShortString());
            });
            return;
        }

        hookAgeTicks++;
        host.markProgress();

        boolean bobberInWater = isHookFloatingInWater(level, hook);
        if ((hookAgeTicks > 55 && !bobberInWater) || hookAgeTicks > 900) {
            submitReelOrCastRod(level, bot, rodSlot, arbiter, () -> {
                recastCooldown = 22;
                if (!bobberInWater && ++consecutiveDryMisses >= 2) {
                    shorePos = null;
                    waterPos = null;
                    cachedSpot = null;
                    cachedAtMs = 0L;
                    consecutiveDryMisses = 0;
                    host.abortProject(bot, "fishing_spot_obstructed", true);
                }
            });
            return;
        }
        if (bobberInWater) {
            consecutiveDryMisses = 0;
        }

        long nowMs = System.currentTimeMillis();
        PerceptionQueue pq = bot.getController().getTacticalBlackboard().perceptionQueue;
        double bobberVy = hook.getDeltaMovement().y;
        boolean bobberPlunging = hookAgeTicks > 25 && bobberInWater && bobberVy < -0.055;
        if (bobberPlunging && !biteQueuedThisDip
            && SubjectiveWorldView.hasTrueVisualLine(bot, hook.position().add(0, 0.12, 0))) {
            boolean frontal = SubjectiveWorldView.classifyVisionCone(bot, hook.position()) >= 2;
            pq.observe(PerceptionQueue.EventType.FISHING_BOBBER_BITE, hook.getUUID(), hook.position(), frontal, (float) Math.abs(bobberVy), nowMs);
            biteQueuedThisDip = true;
            AgentTelemetryProbe.record("AUTONOMY", "FISHING_BITE_OBSERVED", 500L,
                "age=" + hookAgeTicks + " vy=" + String.format("%.3f", bobberVy));
        } else if (bobberVy >= -0.015) {
            biteQueuedThisDip = false;
        }

        if (pq.consumePerceivedBobberBite(nowMs, 1_800L)) {
            Vec3 hookSnapshot = hook.position();
            submitReelOrCastRod(level, bot, rodSlot, arbiter, () -> {
                BlockPos midLootSpot = BlockPos.containing(bot.position().add(hookSnapshot).scale(0.5));
                host.recordSelfHarvestSpot(midLootSpot, 9.5, 75);
                fishCaught++;
                recastCooldown = 28;
                biteQueuedThisDip = false;
                AgentTelemetryProbe.record("AUTONOMY", "FISHING_REEL_CATCH", 0L,
                    "catches=" + fishCaught + " lootCenter=" + midLootSpot.toShortString());
                if (fishCaught >= 3) {
                    completed = true;
                    host.completeProject(bot, 0.70);
                }
            });
        }
    }

    private static boolean isHookFloatingInWater(ServerLevel level, FishingHook hook) {
        BlockPos hp = hook.blockPosition();
        return hook.isInWater()
            || level.getFluidState(hp).is(FluidTags.WATER)
            || level.getFluidState(hp.below()).is(FluidTags.WATER);
    }

    private static void submitReelOrCastRod(
        ServerLevel level, AgentPlayer bot, int rodInvSlot, ChannelArbiter arbiter, @Nullable Runnable onExecuted
    ) {
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 48, 2, "fishing_rod", true, () -> {
            int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), rodInvSlot);
            bot.getInventory().selected = hot;
            ItemStack rod = bot.getInventory().getItem(hot);
            if (rod.getItem() instanceof FishingRodItem) {
                bot.gameMode.useItem(bot, level, rod, InteractionHand.MAIN_HAND);
                bot.swing(InteractionHand.MAIN_HAND, true);
                if (onExecuted != null) onExecuted.run();
            }
        });
    }

    @Nullable
    public static FishingSpotPair findBestOpenWaterFishingPair(ServerLevel level, AgentPlayer bot, int radius) {
        long deadlineNs = System.nanoTime() + 1_300_000L;
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        FishingSpotPair best = null;

        for (int dx = -radius; dx <= radius; dx += 4) {
            for (int dz = -radius; dz <= radius; dz += 4) {
                if (System.nanoTime() > deadlineNs) return best;
                int sx = origin.getX() + dx;
                int sz = origin.getZ() + dz;
                if (!wv.isKnownOrOpenSky(level, sx, origin.getY(), sz)) continue;
                double surfY = Pathfinder.findBestSurfaceInColumn(level, wv, sx, sz, origin.getY() - 6, origin.getY() + 6, origin.getY(), bot);
                if (Double.isNaN(surfY)) continue;
                BlockPos shore = new BlockPos(sx, (int) Math.floor(surfY + 0.01), sz);
                if (!Pathfinder.isStandable(level, shore, false)
                    || Pathfinder.isWater(level, shore) || Pathfinder.isWater(level, shore.below())
                    || Pathfinder.isHazard(level, shore) || !CompatBridge.canStayInClaim(bot, shore)) {
                    continue;
                }
                if (!level.getBlockState(shore.below()).isFaceSturdy(level, shore.below(), Direction.UP)) continue;

                int waterSurfaceY = detectNearbyWaterSurfaceY(level, shore);
                if (waterSurfaceY == Integer.MIN_VALUE) continue;

                int bankHeightAboveWater = shore.getY() - waterSurfaceY;
                if (bankHeightAboveWater < 1 || bankHeightAboveWater > 3) continue;

                double shoreBaseScore = (bankHeightAboveWater == 1 ? 10.0 : (bankHeightAboveWater == 2 ? 2.0 : -11.0))
                    + (level.canSeeSky(shore.above()) ? 5.0 : -4.0)
                    - Math.sqrt(shore.distSqr(origin)) * 0.25;

                for (int b = 0; b < 12; b++) {
                    double ang = b * (Math.PI * 2.0 / 12.0);
                    double cos = Math.cos(ang), sin = Math.sin(ang);
                    for (double dist : new double[]{6.0, 9.0}) {
                        int wx = (int) Math.round(shore.getX() + cos * dist);
                        int wz = (int) Math.round(shore.getZ() + sin * dist);
                        BlockPos w = new BlockPos(wx, waterSurfaceY, wz);
                        if (!level.hasChunkAt(w)) continue;
                        if (!level.getFluidState(w).is(FluidTags.WATER) || !level.getBlockState(w.above()).isAir()) continue;
                        if (!level.canSeeSky(w.above())) continue;

                        int open5x5 = countVanillaOpenWaterCells(level, w);
                        if (open5x5 < 9) continue;
                        int sky3x3 = countSkyExposed3x3(level, w);

                        Vec3 eye = Vec3.atBottomCenterOf(shore).add(0, MovementPhysics.entityEyeHeight(), 0);
                        Vec3 target = Vec3.atCenterOf(w).add(0, 0.55, 0);
                        var hit = level.clip(new net.minecraft.world.level.ClipContext(
                            eye, target, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                            net.minecraft.world.level.ClipContext.Fluid.NONE, bot
                        ));
                        if (hit.getType() != net.minecraft.world.phys.HitResult.Type.MISS
                            && hit.getBlockPos().distSqr(w) > 2.5) continue;

                        double totalScore = shoreBaseScore + open5x5 * 1.15 + sky3x3 * 1.1 + dist * 0.9;
                        if (best == null || totalScore > best.score()) {
                            best = new FishingSpotPair(shore.immutable(), w.immutable(), totalScore);
                        }
                    }
                }
            }
        }
        return best;
    }

    private static int detectNearbyWaterSurfaceY(ServerLevel level, BlockPos shore) {
        for (int r = 1; r <= 2; r++) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos adj = shore.relative(d, r);
                for (int dy = -1; dy >= -3; dy--) {
                    BlockPos wp = adj.offset(0, dy, 0);
                    if (level.getFluidState(wp).is(FluidTags.WATER) && level.getBlockState(wp.above()).isAir()) {
                        return wp.getY();
                    }
                }
            }
        }
        return Integer.MIN_VALUE;
    }

    private static int countVanillaOpenWaterCells(ServerLevel level, BlockPos center) {
        int count = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                BlockPos p = center.offset(dx, 0, dz);
                if (level.getFluidState(p).is(FluidTags.WATER)
                    && level.getFluidState(p.below()).is(FluidTags.WATER)
                    && level.getBlockState(p.above()).isAir()
                    && level.getBlockState(p.above(2)).isAir()) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int countSkyExposed3x3(ServerLevel level, BlockPos w) {
        int count = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (level.canSeeSky(w.offset(dx, 1, dz))) count++;
            }
        }
        return count;
    }
}
