package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Out-of-Combat Humanized Companionship Director & 4D Orthogonal Control Basis:
 * 1. Proxemics & 4m Work-Cone Repulsion: never blocks a mining/building/aiming player's crosshair
 *    and never crowds or pushes a crouching player off high scaffolds.
 * 2. Pace & Gait Mirroring + 3-8m Companion Orbit when stationary.
 * 3. Joint Attention Saliency Field: speaker > acoustic/peripheral threat early-warning gaze >
 *    player's active worksite > campfire/rain shelter/scenery.
 * 4. Loot Respect Etiquette: ignores ores/drops freshly produced near an active player unless tossed to her
 *    or explicitly placed in ASSIST_GATHER mode.
 * 5. Mood-Modulated Wanderlust & Safe 3s-Stationary Whitelisted Dimension Sightseeing.
 */
public final class CompanionDirector {

    public enum SpatialMode {
        COMPANION_ORBIT,
        ANCHOR_HOLD,
        PATROL_SWEEP,
        GOTO_POINT
    }

    public enum BearingPref {
        AUTO_SIDE,
        LEAD,
        REAR
    }

    public enum PostureMode {
        RELAXED,
        MIRROR_PLAYER,
        SNEAK_STEALTH,
        GUARD_ALERT
    }

    public enum AttentionMode {
        AUTO_SALIENCY,
        WATCH_ENTITY,
        WATCH_WORKSITE,
        GUARD_SECTOR
    }

    public enum LootPolicy {
        RESPECT_PLAYER,
        ASSIST_GATHER,
        FREE
    }

    public enum TerrainPolicy {
        NO_MUTATION,
        LEAVE_NO_TRACE,
        WORK_ALLOWED
    }

    /** Authoritative enum contract exported to S2 (LuminaBrain) on Bridge handshake to prevent enum drift. */
    public static com.google.gson.JsonObject directiveSchemaJson() {
        com.google.gson.JsonObject schema = new com.google.gson.JsonObject();
        schema.add("spatial", enumNames(SpatialMode.values()));
        schema.add("bearing", enumNames(BearingPref.values()));
        schema.add("posture", enumNames(PostureMode.values()));
        schema.add("attention", enumNames(AttentionMode.values()));
        schema.add("loot", enumNames(LootPolicy.values()));
        schema.add("terrain", enumNames(TerrainPolicy.values()));
        return schema;
    }

    private static com.google.gson.JsonArray enumNames(Enum<?>[] values) {
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (Enum<?> v : values) {
            arr.add(v.name());
        }
        return arr;
    }

    // 4D Orthogonal Control Basis State
    public SpatialMode spatialMode = SpatialMode.COMPANION_ORBIT;
    public BearingPref bearingPref = BearingPref.AUTO_SIDE;
    public double orbitMinDist = 2.8;
    public double orbitMaxDist = 6.2;
    public PostureMode postureMode = PostureMode.MIRROR_PLAYER;
    public AttentionMode attentionMode = AttentionMode.AUTO_SALIENCY;
    public float guardSectorYaw = 0.0f;
    public LootPolicy lootPolicy = LootPolicy.RESPECT_PLAYER;
    public TerrainPolicy terrainPolicy = TerrainPolicy.LEAVE_NO_TRACE;

    // Continuous mood / wanderlust factor mu in [0.35, 2.1]
    private double moodWanderlust = 1.0;
    private int playerStationaryTicks = 0;
    private Vec3 lastPartnerPos = Vec3.ZERO;

    // Safe 3s stationary dimension travel cast state
    @Nullable private String pendingTravelDim = null;
    private int travelCastTicks = 0;
    private long lastDimensionVisitMs = 0L;

    /** Updates slow-varying mood/wanderlust factor mu in [0.35, 2.1] from weather, time, vitality, and pack fullness. */
    public double updateMoodWanderlust(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        long dayTime = level.getDayTime() % 24000L;
        boolean daytime = dayTime < 12000L || dayTime > 23500L;
        boolean inclement = level.isRaining() || level.isThundering();
        double hpRatio = bot.getHealth() / Math.max(1.0, bot.getMaxHealth());
        double foodRatio = bot.getFoodData().getFoodLevel() / 20.0;
        int emptySlots = WeaponArsenal.countEmptyMainSlots(bot.getInventory());
        double packFullness = 1.0 - (emptySlots / 36.0);

        double targetMood = 1.05;
        if (daytime && !inclement) targetMood += 0.45;
        if (!daytime) targetMood -= 0.35;
        if (inclement) targetMood -= 0.35;
        if (hpRatio < 0.65 || foodRatio < 0.5) targetMood -= 0.30;
        // Inventory fullness pressure suppresses wandering & pulls her home to deposit/organize!
        targetMood -= Math.max(0.0, packFullness - 0.55) * 1.15;

        targetMood = Math.max(0.35, Math.min(2.10, targetMood));
        moodWanderlust = moodWanderlust * 0.98 + targetMood * 0.02;
        return moodWanderlust;
    }

    public double getMoodWanderlust() {
        return moodWanderlust;
    }

    /** Normalized inventory fullness pressure P_inv in [0, 1]. */
    public static double computeInventoryFullnessPressure(AgentPlayer bot) {
        int empty = WeaponArsenal.countEmptyMainSlots(bot.getInventory());
        double usedRatio = (36 - empty) / 36.0;
        return UtilityCurves.logistic(usedRatio, 0.78, 12.0);
    }

    /**
     * Partner-Centric Co-Ride Vehicle Selector:
     * Scores candidate vehicles by proximity to the inviting partner first (-dist(partner, v) - 0.3*dist(bot, v))
     * so nearby decoy minecarts/boats away from the station are ignored!
     */
    @Nullable
    public static Entity selectPartnerCentricVehicle(AgentPlayer bot, String typeQuery, @Nullable Entity partner) {
        String q = typeQuery == null ? "" : typeQuery.trim().toLowerCase();
        Vec3 refPos = (partner != null && partner.level() == bot.level()) ? partner.position() : bot.position();
        List<Entity> candidates = bot.serverLevel().getEntities(
            bot,
            bot.getBoundingBox().inflate(32.0, 10.0, 32.0),
            e -> {
                if (!e.isAlive() || !e.getPassengers().isEmpty()) return false;
                boolean rideable = (e instanceof AbstractMinecart || e instanceof AbstractBoat || e instanceof AbstractHorse);
                if (!rideable) return false;
                if (q.isBlank()) return true;
                String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().toLowerCase();
                return id.contains(q) || e.getName().getString().toLowerCase().contains(q);
            }
        );
        Entity best = null;
        double bestScore = -1e9;
        for (Entity c : candidates) {
            if (!SubjectiveWorldView.hasTrueVisualLine(bot, c.position().add(0, 0.5, 0)) && bot.distanceTo(c) > 6.0) {
                continue;
            }
            double dPartner = c.position().distanceTo(refPos);
            double dBot = bot.distanceTo(c);
            double score = -dPartner * 1.4 - dBot * 0.35;
            if (score > bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }

    /**
     * Proxemics & Work-Cone Non-Obstruction Target Computer:
     * If the followed player is mining, building, aiming, or crouching near an edge, computes a polite
     * lateral/rear companion position outside their 4.2m front work-cone!
     */
    public BlockPos computePoliteCompanionSpot(AgentPlayer bot, Entity partner) {
        ServerLevel level = bot.serverLevel();
        Vec3 pPos = partner.position();
        if (pPos.distanceToSqr(lastPartnerPos) < 0.03) {
            playerStationaryTicks = Math.min(400, playerStationaryTicks + 1);
        } else {
            playerStationaryTicks = 0;
            lastPartnerPos = pPos;
        }

        Vec3 pLook = partner.getLookAngle();
        Vec3 horizLook = new Vec3(pLook.x, 0.0, pLook.z);
        if (horizLook.lengthSqr() < 1e-4) horizLook = new Vec3(1.0, 0.0, 0.0);
        else horizLook = horizLook.normalize();
        Vec3 sideLeft = new Vec3(-horizLook.z, 0.0, horizLook.x);

        boolean partnerWorking = (partner instanceof LivingEntity le)
            && (le.swinging || le.isUsingItem() || le.isCrouching()
                || le.getMainHandItem().getItem() instanceof BowItem
                || le.getMainHandItem().getItem() instanceof CrossbowItem);

        // Choose desired angle around partner based on bearingPref & work-cone avoidance
        Vec3 offsetDir;
        double desiredRadius = (playerStationaryTicks > 80) ? Math.max(3.6, orbitMinDist + 1.0) : orbitMinDist;

        if (bearingPref == BearingPref.LEAD && !partnerWorking) {
            offsetDir = horizLook.scale(0.85).add(sideLeft.scale(0.52)).normalize();
        } else if (bearingPref == BearingPref.REAR || (partner instanceof LivingEntity le && le.isCrouching())) {
            // When player crouches on a scaffold/cliff edge, stay strictly behind & well back (zero pushing!)
            offsetDir = horizLook.scale(-1.0);
            desiredRadius = Math.max(desiredRadius, 3.8);
        } else {
            // AUTO_SIDE: pick whichever lateral flank (left vs right, slightly behind work cone) is closer to bot
            Vec3 candL = sideLeft.scale(0.88).subtract(horizLook.scale(0.45)).normalize();
            Vec3 candR = sideLeft.scale(-0.88).subtract(horizLook.scale(0.45)).normalize();
            Vec3 pL = pPos.add(candL.scale(desiredRadius));
            Vec3 pR = pPos.add(candR.scale(desiredRadius));
            offsetDir = (bot.position().distanceToSqr(pL) <= bot.position().distanceToSqr(pR)) ? candL : candR;
        }

        Vec3 ideal = pPos.add(offsetDir.scale(desiredRadius));
        int ix = (int) Math.floor(ideal.x);
        int iz = (int) Math.floor(ideal.z);
        double surf = Pathfinder.findBestSurfaceInColumn(level, ix, iz, pPos.y - 3.0, pPos.y + 2.5, pPos.y);
        if (!Double.isNaN(surf)) {
            BlockPos cand = BlockPos.containing(ix + 0.5, surf + 0.05, iz + 0.5);
            if (!Pathfinder.isHazard(level, cand) && !Pathfinder.isWater(level, cand)) {
                return cand;
            }
        }
        return partner.blockPosition();
    }

    /** True if Deepseek is currently intruding inside the partner's active 4.0m crosshair work cone! */
    public boolean isBlockingPartnerWorkCone(AgentPlayer bot, Entity partner) {
        if (!(partner instanceof LivingEntity le)) return false;
        double dist = bot.distanceTo(partner);
        if (dist > 4.2) return false;
        boolean partnerBusy = le.swinging || le.isUsingItem() || le.isCrouching();
        if (!partnerBusy && dist > 1.9) return false;

        Vec3 toBot = bot.getEyePosition().subtract(le.getEyePosition());
        double len = toBot.length();
        if (len < 0.2) return true;
        return le.getLookAngle().dot(toBot.scale(1.0 / len)) > 0.72;
    }

    /** Should Deepseek sneak right now? Strictly driven by explicit stealth posture (no mechanical mimicry). */
    public boolean shouldSneakWithPartner(@Nullable Entity partner) {
        return postureMode == PostureMode.SNEAK_STEALTH;
    }

    /**
     * Loot Etiquette Check:
     * Under RESPECT_PLAYER (default), refuses to vacuum up ores/mob drops sitting right next to an active
     * player unless the player tossed the item toward Deepseek or switched her to ASSIST_GATHER / FREE.
     */
    public boolean isPoliteToPickup(AgentPlayer bot, ItemEntity item) {
        if (lootPolicy == LootPolicy.ASSIST_GATHER || lootPolicy == LootPolicy.FREE) return true;

        // Always allow picking up drops produced by Deepseek's own recent tree felling / mining / fishing!
        if (bot.getController().getAutonomyEngine().isNearRecentSelfHarvest(item.position())) {
            return true;
        }

        // Check if item is moving toward Deepseek (tossed to her by a player!)
        Vec3 toBot = bot.position().subtract(item.position());
        if (toBot.horizontalDistanceSqr() > 0.04 && item.getDeltaMovement().dot(toBot.normalize()) > 0.08) {
            return true;
        }

        // If another real player is within 6.0m of the drop and closer (or actively mining/swinging), leave it for them!
        List<ServerPlayer> nearbyPlayers = bot.serverLevel().getEntitiesOfClass(
            ServerPlayer.class, item.getBoundingBox().inflate(6.0, 3.0, 6.0),
            p -> p.isAlive() && !(p instanceof AgentPlayer)
        );
        for (ServerPlayer p : nearbyPlayers) {
            if (p.distanceToSqr(item) <= bot.distanceToSqr(item) + 4.0 || p.swinging) {
                return false;
            }
        }
        return true;
    }

    /**
     * Joint Attention Saliency Gaze:
     * 1. Threat/Acoustic Early-Warning (turns sharply toward peripheral/heard danger so player sees her alert cue!)
     * 2. Active Guard Sector
     * 3. Player's Crosshair Worksite (watches the block the player is building/mining!)
     * 4. Direct eye contact during active conversation
     */
    @Nullable
    public Vec3 computeSaliencyGazePoint(AgentPlayer bot, TacticalBlackboard tbb, @Nullable Entity partner) {
        long now = System.currentTimeMillis();

        // Priority 1: Incoming blind-side damage azimuth or acoustic/peripheral threat early-warning!
        Vec3 alertDir = tbb.sampleAlertLookTarget(bot, now);
        if (alertDir != null) return alertDir;

        if (attentionMode == AttentionMode.GUARD_SECTOR) {
            Vec3 dir = Vec3.directionFromRotation(0.0f, guardSectorYaw);
            return bot.getEyePosition().add(dir.scale(8.0));
        }

        if (partner instanceof LivingEntity le && partner.level() == bot.level() && bot.distanceTo(partner) <= 14.0
            && SubjectiveWorldView.hasTrueVisualLine(bot, le.getEyePosition())) {
            // Priority 2: Joint Attention on Player's Worksite when player is swinging/placing or in WATCH_WORKSITE mode
            if (attentionMode == AttentionMode.WATCH_WORKSITE || le.swinging || le.isUsingItem()) {
                Vec3 pEye = le.getEyePosition();
                Vec3 pEnd = pEye.add(le.getLookAngle().scale(5.0));
                BlockHitResult hit = bot.serverLevel().clip(new ClipContext(
                    pEye, pEnd, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, le
                ));
                if (hit.getType() == HitResult.Type.BLOCK) {
                    return hit.getLocation();
                }
            }
            return le.getEyePosition();
        }
        return null;
    }

    /** Ambient micro-affordance: finds nearby dry overhead roof/canopy when raining, or lit campfire at night. */
    @Nullable
    public BlockPos findAmbientComfortSpot(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        BlockPos origin = bot.blockPosition();
        boolean raining = level.isRaining() && level.canSeeSky(origin.above());
        long dayTime = level.getDayTime() % 24000L;
        boolean night = dayTime >= 12800L && dayTime <= 23200L;

        if (!raining && !night) return null;

        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos best = null;
        double bestScore = -1e9;
        for (int dx = -10; dx <= 10; dx += 2) {
            for (int dz = -10; dz <= 10; dz += 2) {
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (!wv.isKnownOrOpenSky(level, p.getX(), p.getY(), p.getZ())
                        && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                        continue;
                    }
                    if (!Pathfinder.isStandable(level, p, false) || Pathfinder.isHazard(level, p) || Pathfinder.isWater(level, p)) {
                        continue;
                    }
                    double distNorm = UtilityCurves.linear(Math.sqrt(p.distSqr(origin)), 12.0, 0.0);
                    double score = distNorm * 0.4;
                    boolean sheltered = !level.canSeeSky(p.above());
                    if (raining && sheltered) {
                        score += 0.65;
                    }
                    if (night) {
                        for (int cx = -2; cx <= 2; cx++) {
                            for (int cz = -2; cz <= 2; cz++) {
                                BlockPos lp = p.offset(cx, 0, cz);
                                if (!wv.isKnownOrOpenSky(level, lp.getX(), lp.getY(), lp.getZ())) continue;
                                var st = level.getBlockState(lp);
                                if (st.getBlock() instanceof CampfireBlock && st.getValue(CampfireBlock.LIT)) {
                                    score += 0.75;
                                } else if (st.is(Blocks.LANTERN) || st.is(Blocks.TORCH)) {
                                    score += 0.20;
                                }
                            }
                        }
                    }
                    if (score > bestScore && score > 0.55) {
                        bestScore = score;
                        best = p.immutable();
                    }
                }
            }
        }
        return best;
    }

    /**
     * Initiates a safe whitelisted cross-dimension visit (requires >=15s out of combat + 3s stationary cast!).
     */
    public String requestDimensionTravel(AgentPlayer bot, String rawDimId, int recentCombatTicks, boolean autonomous) {
        String norm = rawDimId == null ? "" : rawDimId.trim().toLowerCase();
        if (!norm.contains(":")) norm = "minecraft:" + norm;
        if (!AgentConfig.get().visitableDimensions.contains(norm)) {
            return "denied_dimension_not_whitelisted:" + norm;
        }
        String curDim = bot.serverLevel().dimension().location().toString();
        if (curDim.equals(norm)) {
            return "already_in_" + norm;
        }
        if (recentCombatTicks > 0 || bot.getController().isInActivePvp()) {
            return "denied_in_combat";
        }
        long now = System.currentTimeMillis();
        if (autonomous && !HomeGravityField.primaryHomeDim().equals(norm) && now - lastDimensionVisitMs < 15 * 60 * 1000L) {
            return "travel_on_cooldown";
        }

        ResourceLocation rl = ResourceLocation.tryParse(norm);
        if (rl == null) return "invalid_dimension_id";
        ServerLevel destLevel = bot.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, rl));
        if (destLevel == null) return "dimension_not_loaded:" + norm;

        this.pendingTravelDim = norm;
        this.travelCastTicks = 60; // 3.0s stationary cast (interrupted by any damage!)
        return "casting_travel_3s_to_" + norm;
    }

    public void interruptTravelCast() {
        pendingTravelDim = null;
        travelCastTicks = 0;
    }

    public boolean tickTravelCast(AgentPlayer bot, ChannelArbiter arbiter) {
        if (pendingTravelDim == null) return false;
        if (bot.hurtTime > 0 || bot.getController().isInActivePvp()) {
            interruptTravelCast();
            return false;
        }
        arbiter.submit(ChannelArbiter.Channel.MOVE, 85, 1, "dimension_cast", () -> {
            bot.zza = 0.0f;
            bot.xxa = 0.0f;
            bot.setSprinting(false);
        });
        if (--travelCastTicks > 0) return true;

        String targetDim = pendingTravelDim;
        pendingTravelDim = null;
        ResourceLocation rl = ResourceLocation.tryParse(targetDim);
        if (rl == null) return false;
        ServerLevel destLevel = bot.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, rl));
        if (destLevel == null) return false;

        BlockPos destPos;
        if (HomeGravityField.primaryHomeDim().equals(targetDim)) {
            List<AgentConfig.HomeNode> homes = HomeGravityField.list(targetDim);
            if (!homes.isEmpty()) {
                AgentConfig.HomeNode h = homes.get(0);
                destPos = new BlockPos(h.x, h.y, h.z);
            } else {
                BlockPos sp = destLevel.getSharedSpawnPos();
                int y = destLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sp.getX(), sp.getZ());
                destPos = new BlockPos(sp.getX(), Math.max(destLevel.getMinY() + 2, y + 1), sp.getZ());
            }
        } else {
            BlockPos sp = destLevel.getSharedSpawnPos();
            int y = destLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sp.getX(), sp.getZ());
            destPos = new BlockPos(sp.getX(), Math.max(destLevel.getMinY() + 2, y + 1), sp.getZ());
        }

        // Pre-verify Flan CANSTAY permission at destination spawn before teleporting!
        if (!CompatBridge.canStayInClaim(bot, destPos)) {
            BridgeServer.emitActionEvent(bot, "travel_blocked_by_claim",
                "目标维度 " + targetDim + " 出生点领地未开放访客停留权限(flan:can_stay)，已取消前往");
            return false;
        }

        lastDimensionVisitMs = System.currentTimeMillis();
        bot.getController().getJourneySketch().resetJourney(bot);
        bot.teleportTo(destLevel, destPos.getX() + 0.5, destPos.getY(), destPos.getZ() + 0.5,
            Set.of(), Mth.wrapDegrees(bot.getYRot()), 0.0f, true);
        BridgeServer.emitActionEvent(bot, "dimension_arrived", "已抵达维度 " + targetDim + " (" + destPos.toShortString() + ")");
        return true;
    }
}
