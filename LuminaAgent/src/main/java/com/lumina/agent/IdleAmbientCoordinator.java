package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Overworld-sovereign home gravity tracking, blind area search, idle bucket refill,
 * ambient wandering/saliency gaze, and passive-displacement watchdog.
 * Extracted from {@link AgentController}.
 */
final class IdleAmbientCoordinator {
    private static final long PASSIVE_DAMAGE_WINDOW_MS = 4_000L;
    private static final long PASSIVE_EMIT_COOLDOWN_MS = 20_000L;

    private final AgentController ctrl;
    private final AgentPlayer bot;

    @Nullable private BlockPos overworldFallbackAnchor = null;
    private int awayFromHomeTicks = 0;
    private double awayFromHomeFrac = 0.0;

    @Nullable private BlockPos wanderPos = null;
    @Nullable private UUID wanderFriendUuid = null;
    private int wanderCooldown = 80;
    private int wanderTimeout = 0;
    private int sectorWanderCooldown = 500;
    private int idleLookCooldown = 0;
    private float idleTargetYaw = 0.0f;
    private float idleTargetPitch = 0.0f;

    @Nullable private BlockPos currentSearchWaypoint = null;
    private int searchWaypointTimeout = 0;

    @Nullable private BlockPos bucketRefillWaterPos = null;
    private int bucketRefillTimeout = 0;
    private int bucketRefillCooldown = 0;

    private boolean needReturnHomeAfterForage = false;
    @Nullable private BlockPos returnHomePos = null;
    private int returnHomeTimeout = 0;

    private Vec3 lastIdleAnchorPos = Vec3.ZERO;
    private boolean hasIdleAnchor = false;
    private int recentActiveTicks = 0;
    private long lastPassiveMoveEmitMs = 0L;
    @Nullable private Vec3 pendingPassiveOrigin = null;
    private long pendingPassiveAtMs = 0L;
    private double pendingPassiveDist = 0.0;
    private String pendingPassiveCause = "";

    IdleAmbientCoordinator(AgentController ctrl, AgentPlayer bot) {
        this.ctrl = ctrl;
        this.bot = bot;
    }

    int getAwayFromHomeTicks() {
        return awayFromHomeTicks;
    }

    void markNeedReturnHomeAfterForage() {
        this.needReturnHomeAfterForage = true;
    }

    void clearSearchWaypoint() {
        this.currentSearchWaypoint = null;
    }

    void clearIdleAnchor() {
        this.hasIdleAnchor = false;
    }

    void decrementCooldowns() {
        if (bucketRefillCooldown > 0) bucketRefillCooldown--;
    }

    void expirePendingPassiveOrigin(long now) {
        if (pendingPassiveOrigin != null && (now - pendingPassiveAtMs) > PASSIVE_DAMAGE_WINDOW_MS) {
            pendingPassiveOrigin = null;
        }
    }

    void onBehaviorChosen(AgentController.ActiveBehavior chosen) {
        if (chosen != AgentController.ActiveBehavior.IDLE) {
            hasIdleAnchor = false;
            recentActiveTicks = 35;
            wanderPos = null;
            wanderFriendUuid = null;
        } else if (recentActiveTicks > 0) {
            recentActiveTicks--;
            hasIdleAnchor = false;
        }
    }

    void resetIdleAnchor() {
        hasIdleAnchor = false;
        recentActiveTicks = 35;
        if (HomeGravityField.OVERWORLD_DIM.equals(currentDimKey()) && overworldFallbackAnchor == null) {
            overworldFallbackAnchor = bot.blockPosition();
        }
    }

    void onAuthoritativeServerTeleport() {
        hasIdleAnchor = false;
        pendingPassiveOrigin = null;
        lastIdleAnchorPos = bot.position();
        recentActiveTicks = 60;
    }

    void onDamagedPassiveCheck(String damageType, float amount, long now) {
        if (pendingPassiveOrigin != null && (now - pendingPassiveAtMs) <= PASSIVE_DAMAGE_WINDOW_MS
            && (now - lastPassiveMoveEmitMs) > PASSIVE_EMIT_COOLDOWN_MS) {
            lastPassiveMoveEmitMs = now;
            String cause = pendingPassiveCause;
            double dist = pendingPassiveDist;
            pendingPassiveOrigin = null;
            BridgeServer.emitActionEvent(bot, "passive_move",
                String.format("被动位移 %.1f 格（原因:%s）后受到伤害（%s, %.1f 点），现位于 (%d,%d,%d)",
                    dist, cause, damageType, amount,
                    bot.blockPosition().getX(), bot.blockPosition().getY(), bot.blockPosition().getZ()));
        }
    }

    void tickHomeGravity(AgentController.ActiveBehavior activeBehavior, int recentCombatTicks) {
        String dimKey = currentDimKey();
        String primaryHomeDim = HomeGravityField.primaryHomeDim();
        if (primaryHomeDim.equals(dimKey) && overworldFallbackAnchor == null) {
            overworldFallbackAnchor = bot.blockPosition();
        }
        HomeGravityField.GravitySample sample = currentGravity();
        if (sample.inAnyComfortZone()) {
            awayFromHomeTicks = Math.max(0, awayFromHomeTicks - 4);
            awayFromHomeFrac = 0.0;
        } else {
            awayFromHomeFrac += sample.inNonHomeDimension() ? 1.3 : 1.0;
            int whole = (int) awayFromHomeFrac;
            if (whole > 0) {
                awayFromHomeFrac -= whole;
                awayFromHomeTicks = Math.min(HomeGravityField.AWAY_CAP_TICKS, awayFromHomeTicks + whole);
            }
        }

        if (sample.shouldReturnToOverworld() && activeBehavior == AgentController.ActiveBehavior.IDLE
            && ctrl.getBlackboard().followTargetName == null && recentCombatTicks == 0) {
            ctrl.getCompanion().requestDimensionTravel(bot, primaryHomeDim, recentCombatTicks, true);
        }
    }

    HomeGravityField.GravitySample currentGravity() {
        return HomeGravityField.evaluate(
            currentDimKey(), bot.position(), overworldFallbackAnchor, awayFromHomeTicks, ctrl.getCompanion().getMoodWanderlust()
        );
    }

    BlockPos currentHomeTarget() {
        BlockPos homestead = ctrl.getHomesteadManager().getHomesteadAnchor();
        String primaryHomeDim = HomeGravityField.primaryHomeDim();
        if (homestead != null && primaryHomeDim.equals(currentDimKey())) {
            return homestead;
        }
        HomeGravityField.GravitySample sample = currentGravity();
        if (sample.dominantHomeName() != null) {
            AgentConfig.HomeNode node = HomeGravityField.find(primaryHomeDim, sample.dominantHomeName());
            if (node != null) return new BlockPos(node.x, node.y, node.z);
        }
        return overworldFallbackAnchor != null ? overworldFallbackAnchor : bot.blockPosition();
    }

    private String currentDimKey() {
        return bot.serverLevel().dimension().location().toString();
    }

    void tickSearchArea(ChannelArbiter arbiter) {
        ServerLevel level = bot.serverLevel();
        AgentBlackboard bb = ctrl.getBlackboard();
        BlockPos center = bb.searchCenter != null ? bb.searchCenter : currentHomeTarget();
        double radius = Math.max(8.0, Math.min(bb.searchRadius, 40.0));

        if (currentSearchWaypoint == null || --searchWaypointTimeout <= 0
            || bot.position().distanceTo(Vec3.atBottomCenterOf(currentSearchWaypoint)) <= 2.2) {
            currentSearchWaypoint = pickBlindSearchPoint(level, center, radius);
            searchWaypointTimeout = 140;
            ctrl.getMovementExecutor().clear();
        }
        if (currentSearchWaypoint != null) {
            ctrl.getMovementExecutor().tickNavigate(bot, currentSearchWaypoint, 1.8, false, false, false, 0.85, true, ctrl.getFallMitigation(), arbiter);
            float entropyYaw = pickHighestEntropyLookYaw(10.0);
            arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 0, "search_entropy_scan",
                () -> ctrl.getGaze().trackAngles(bot, entropyYaw, 2.0f, 0.65f, false, 10.0f));
        }
    }

    private float pickHighestEntropyLookYaw(double sampleDist) {
        long now = System.currentTimeMillis();
        float bestYaw = bot.getYRot();
        double bestEntropy = -1.0;
        SubjectiveWorldView worldView = ctrl.getWorldView();
        for (int i = 0; i < 8; i++) {
            float yaw = i * 45.0f;
            double rad = Math.toRadians(yaw);
            int sx = (int) Math.floor(bot.getX() - Math.sin(rad) * sampleDist);
            int sy = (int) Math.floor(bot.getY() + 1.0);
            int sz = (int) Math.floor(bot.getZ() + Math.cos(rad) * sampleDist);
            double staleness = worldView.sectorStaleness(sx, sy, sz, now);
            double turnPenalty = Math.abs(Mth.wrapDegrees(yaw - bot.getYRot())) / 720.0;
            double score = staleness - turnPenalty;
            if (score > bestEntropy) {
                bestEntropy = score;
                bestYaw = yaw;
            }
        }
        return bestYaw;
    }

    void tickIdle(@Nullable Entity partner, boolean hasAnyFoodInInv, ChannelArbiter arbiter) {
        MovementExecutor moveExec = ctrl.getMovementExecutor();
        FallMitigation fallMit = ctrl.getFallMitigation();
        GazeController gaze = ctrl.getGaze();
        CompanionDirector companion = ctrl.getCompanion();

        if (!bot.isPassenger() && !bot.serverLevel().dimensionType().ultraWarm()
            && InventoryManager.findWaterBucketInHotbar(bot.getInventory()) < 0) {
            if (tickIdleBucketRefill(arbiter)) return;
        } else {
            bucketRefillWaterPos = null;
        }

        if (needReturnHomeAfterForage && hasAnyFoodInInv) {
            needReturnHomeAfterForage = false;
            BlockPos homeTarget = currentHomeTarget();
            if (returnHomePos == null && bot.blockPosition().distSqr(homeTarget) > 100.0) {
                returnHomePos = homeTarget;
                returnHomeTimeout = 240;
            }
        }
        if (returnHomePos != null && !bot.isPassenger()) {
            if (bot.position().distanceTo(Vec3.atBottomCenterOf(returnHomePos)) <= 4.0 || --returnHomeTimeout <= 0) {
                returnHomePos = null;
            } else {
                hasIdleAnchor = false;
                boolean allowSubEscape = ctrl.getWorldView().isSubterranean(bot.serverLevel(), bot.blockPosition());
                moveExec.tickNavigate(bot, returnHomePos, 3.0, false, allowSubEscape, allowSubEscape, 0.90, true, fallMit, arbiter);
                return;
            }
        }

        if (partner == null && !bot.isPassenger()) {
            if (wanderFriendUuid != null) {
                Entity friend = bot.serverLevel().getEntity(wanderFriendUuid);
                if (friend instanceof LivingEntity le && TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0
                    && bot.distanceTo(friend) > 3.4 && bot.distanceTo(friend) < 22.0 && --wanderTimeout > 0) {
                    hasIdleAnchor = false;
                    arbiter.submit(ChannelArbiter.Channel.LOOK, 35, 0, "idle_friend_look",
                        () -> gaze.trackPoint(bot, friend.getEyePosition(), 0.55f, false));
                    arbiter.submit(ChannelArbiter.Channel.MOVE, 22, 0, "idle_friend_walk",
                        () -> ctrl.moveAlongWorldVector(friend.position().subtract(bot.position()), false, false));
                    return;
                }
                wanderFriendUuid = null;
                wanderCooldown = 100 + bot.getRandom().nextInt(100);
            } else if (wanderPos != null) {
                if (bot.position().distanceTo(Vec3.atBottomCenterOf(wanderPos)) > 1.8 && --wanderTimeout > 0) {
                    hasIdleAnchor = false;
                    moveExec.tickNavigate(bot, wanderPos, 1.6, false, false, false, 0.85, false, fallMit, arbiter);
                    return;
                }
                wanderPos = null;
                wanderCooldown = 100 + bot.getRandom().nextInt(100);
            } else if (--sectorWanderCooldown <= 0) {
                sectorWanderCooldown = 500 + bot.getRandom().nextInt(400);
                BlockPos comfort = companion.findAmbientComfortSpot(bot);
                if (comfort != null) {
                    wanderPos = comfort;
                    wanderTimeout = 160;
                } else {
                    pickSectorWanderTarget();
                }
            } else if (--wanderCooldown <= 0) {
                pickIdleWanderTarget();
            }
        }

        Vec3 saliency = companion.computeSaliencyGazePoint(bot, ctrl.getTacticalBlackboard(), partner);
        if (saliency != null) {
            arbiter.submit(ChannelArbiter.Channel.LOOK, 38, 0, "idle_saliency",
                () -> gaze.trackPoint(bot, saliency, 0.60f, false));
            idleTargetYaw = bot.getYRot();
            idleTargetPitch = bot.getXRot();
        } else {
            if (--idleLookCooldown <= 0) {
                idleLookCooldown = 70;
                idleTargetYaw = pickHighestEntropyLookYaw(12.0);
                idleTargetPitch = 0.0f;
            }
            arbiter.submit(ChannelArbiter.Channel.LOOK, 20, 0, "idle_entropy_gaze",
                () -> gaze.trackAngles(bot, idleTargetYaw, idleTargetPitch, 0.35f, false, 8.0f));
        }

        checkIdlePassiveDisplacement();
    }

    private void checkIdlePassiveDisplacement() {
        if (recentActiveTicks > 0 || bot.hurtTime > 0) {
            hasIdleAnchor = false;
            return;
        }
        if (!hasIdleAnchor) {
            lastIdleAnchorPos = bot.position();
            hasIdleAnchor = true;
            return;
        }
        double moved = bot.position().distanceTo(lastIdleAnchorPos);
        long now = System.currentTimeMillis();
        if (moved >= 2.2) {
            String cause = bot.isPassenger() ? "乘坐载具移动" : (bot.isInWater() ? "水流推动" : "外力推动");
            ServerLevel lvl = bot.serverLevel();
            BlockPos curBp = bot.blockPosition();
            BlockPos originBp = BlockPos.containing(lastIdleAnchorPos);
            Pathfinder.Capabilities caps = Pathfinder.Capabilities.fromBot(bot, false, false);
            List<Pathfinder.PathStep> returnPath = Pathfinder.findPath(lvl, curBp, originBp, 1.5, caps);
            double dropY = lastIdleAnchorPos.y - bot.getY();
            boolean inHazard = Pathfinder.isHazard(lvl, curBp) || Pathfinder.isHazard(lvl, curBp.below());
            boolean highReturnCost = inHazard || dropY >= 2.5 || (moved >= 2.5 && returnPath.isEmpty())
                || returnPath.size() >= Math.max(8, (int) Math.ceil(moved * 2.2));

            if (highReturnCost && (now - lastPassiveMoveEmitMs) > PASSIVE_EMIT_COOLDOWN_MS) {
                lastPassiveMoveEmitMs = now;
                pendingPassiveOrigin = null;
                String costReason = inHazard ? "落入危险方块"
                    : (dropY >= 2.5 ? String.format("落差 %.1f 格", dropY)
                    : (returnPath.isEmpty() ? "无法自行返回原位" : String.format("返回绕路需 %d 步", returnPath.size())));
                lastIdleAnchorPos = bot.position();
                BridgeServer.emitActionEvent(bot, "passive_move",
                    String.format("待机时发生高代价被动位移 %.1f 格（原因:%s，后果:%s），现位于 (%d,%d,%d)",
                        moved, cause, costReason, curBp.getX(), curBp.getY(), curBp.getZ()));
            } else {
                pendingPassiveOrigin = lastIdleAnchorPos;
                pendingPassiveAtMs = now;
                pendingPassiveDist = moved;
                pendingPassiveCause = cause;
                lastIdleAnchorPos = bot.position();
            }
        }
    }

    private void pickSectorWanderTarget() {
        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        long now = System.currentTimeMillis();
        HomeGravityField.GravitySample gravity = currentGravity();
        double scale = Math.max(0.6, ctrl.getCompanion().getMoodWanderlust());
        SubjectiveWorldView worldView = ctrl.getWorldView();

        List<BlockPos> candidates = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        double totalWeight = 0.0;

        for (int i = 0; i < 12; i++) {
            double ang = (i * (Math.PI * 2.0 / 12.0)) + (bot.getRandom().nextDouble() - 0.5) * 0.45;
            double dist = (9.0 + bot.getRandom().nextDouble() * 14.0) * scale;
            int cx = (int) Math.round(origin.getX() + Math.cos(ang) * dist);
            int cz = (int) Math.round(origin.getZ() + Math.sin(ang) * dist);

            double surfY = Pathfinder.findBestSurfaceInColumn(level, cx, cz, origin.getY() - 5.0, origin.getY() + 6.0, origin.getY());
            if (Double.isNaN(surfY)) continue;
            BlockPos stand = new BlockPos(cx, (int) Math.floor(surfY + 0.01), cz);
            if (Pathfinder.isHazard(level, stand) || Pathfinder.isHazard(level, stand.below())
                || Pathfinder.isWater(level, stand) || !CompatBridge.canStayInClaim(bot, stand)) {
                continue;
            }

            double novelty = 0.20 + 0.80 * worldView.sectorStaleness(cx, stand.getY(), cz, now);
            double anthroInterest = worldView.sampleAnthropicPotential(level, stand) * 0.65;
            double gravityFactor = HomeGravityField.sectorMultiplier(gravity, Math.cos(ang), Math.sin(ang));
            double score = ((0.40 + anthroInterest) * novelty + bot.getRandom().nextDouble() * 0.35) * gravityFactor;

            candidates.add(stand);
            weights.add(score);
            totalWeight += score;
        }

        if (candidates.isEmpty() || totalWeight <= 0.0) {
            pickIdleWanderTarget();
            return;
        }

        double roll = bot.getRandom().nextDouble() * totalWeight;
        double acc = 0.0;
        for (int i = 0; i < candidates.size(); i++) {
            acc += weights.get(i);
            if (roll <= acc) {
                wanderPos = candidates.get(i);
                break;
            }
        }
        wanderTimeout = 160;
        wanderCooldown = 100 + bot.getRandom().nextInt(100);
    }

    private void pickIdleWanderTarget() {
        ServerLevel level = bot.serverLevel();
        HomeGravityField.GravitySample gravity = currentGravity();

        double friendChance = 0.50 / (1.0 + 2.5 * gravity.pullStrength() * gravity.timeMultiplier());
        if (bot.getRandom().nextDouble() < friendChance) {
            List<LivingEntity> friends = level.getEntitiesOfClass(
                LivingEntity.class, bot.getBoundingBox().inflate(20.0, 4.0, 20.0),
                e -> e != bot && !(e instanceof Enemy) && !e.isInWater()
                    && TacticalBlackboard.canPerceiveEntityVisually(bot, e) > 0
            );
            for (LivingEntity f : friends) {
                if (bot.distanceTo(f) > 3.8) {
                    wanderFriendUuid = f.getUUID();
                    wanderPos = null;
                    wanderTimeout = 110;
                    return;
                }
            }
        }

        int stepRange = (int) Math.round((6 + bot.getRandom().nextInt(10)) * Math.max(0.7, ctrl.getCompanion().getMoodWanderlust()));
        for (int attempt = 0; attempt < 10; attempt++) {
            int dx = bot.getRandom().nextInt(stepRange * 2 + 1) - stepRange;
            int dz = bot.getRandom().nextInt(stepRange * 2 + 1) - stepRange;
            if (dx * dx + dz * dz < 16) continue;
            BlockPos cand = bot.blockPosition().offset(dx, 0, dz);
            for (int dy = 2; dy >= -2; dy--) {
                BlockPos test = cand.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test)
                    && !Pathfinder.isWater(level, test) && CompatBridge.canStayInClaim(bot, test)) {
                    wanderPos = test;
                    wanderFriendUuid = null;
                    wanderTimeout = 110;
                    return;
                }
            }
        }
        wanderCooldown = 80;
    }

    private boolean tickIdleBucketRefill(ChannelArbiter arbiter) {
        var inv = bot.getInventory();
        int emptyBucketSlot = InventoryManager.findEmptyBucketInHotbar(inv);
        if (emptyBucketSlot < 0) {
            bucketRefillWaterPos = null;
            return false;
        }
        ServerLevel level = bot.serverLevel();
        if (bucketRefillWaterPos == null) {
            if (bucketRefillCooldown > 0) return false;
            bucketRefillWaterPos = findNearestWaterSource(level, bot.blockPosition(), 12);
            if (bucketRefillWaterPos == null) {
                bucketRefillCooldown = 100;
                return false;
            }
            bucketRefillTimeout = 120;
        }
        if (--bucketRefillTimeout <= 0 || !isSourceWater(level, bucketRefillWaterPos)
            || !CompatBridge.canUseBucketInClaim(bot, bucketRefillWaterPos)) {
            bucketRefillWaterPos = null;
            bucketRefillCooldown = 100;
            return false;
        }

        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(bucketRefillWaterPos)) <= 3.8) {
            BlockPos wp = bucketRefillWaterPos;
            int slot = emptyBucketSlot;
            arbiter.submit(ChannelArbiter.Channel.LOOK, 48, 1, "refill_look",
                () -> ctrl.getGaze().trackPoint(bot, Vec3.atCenterOf(wp), 0.9f, false));
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 48, 1, "refill_bucket", true, () -> {
                arbiter.selectHotbarSlot(bot, slot);
                bot.gameMode.useItem(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                arbiter.swingMainHand(bot);
            });
            bucketRefillWaterPos = null;
            bucketRefillCooldown = 60;
            return true;
        }

        hasIdleAnchor = false;
        ctrl.getMovementExecutor().tickNavigate(bot, bucketRefillWaterPos, 2.5, false, false, false, 0.85, false, ctrl.getFallMitigation(), arbiter);
        return true;
    }

    @Nullable
    private BlockPos pickBlindSearchPoint(ServerLevel level, BlockPos center, double radius) {
        int r = (int) radius;
        for (int attempt = 0; attempt < 10; attempt++) {
            int dx = bot.getRandom().nextInt(r * 2 + 1) - r;
            int dz = bot.getRandom().nextInt(r * 2 + 1) - r;
            if (dx * dx + dz * dz < 25) continue;
            BlockPos cand = center.offset(dx, 0, dz);
            if (cand.distSqr(bot.blockPosition()) < 25.0) continue;
            for (int dy = 4; dy >= -4; dy--) {
                BlockPos test = cand.offset(0, dy, 0);
                if (Pathfinder.isStandable(level, test, false) && !Pathfinder.isHazard(level, test)) return test;
            }
        }
        return center;
    }

    private static boolean isSourceWater(ServerLevel level, BlockPos pos) {
        var fluid = level.getFluidState(pos);
        return fluid.isSource() && fluid.is(FluidTags.WATER);
    }

    @Nullable
    private static BlockPos findNearestWaterSource(ServerLevel level, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = 2; dy >= -3; dy--) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (isSourceWater(level, pos) && !Pathfinder.isHazard(level, pos.above())) {
                        double dSq = pos.distSqr(origin);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = pos.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }
}
