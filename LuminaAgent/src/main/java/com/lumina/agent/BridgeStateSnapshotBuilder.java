package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.lumina.agent.bridge.BridgeJson;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Perceptually-symmetric S1 -> S2 state snapshot builder with short-TTL invalidation cache.
 * Reuses {@link TacticalBlackboard}'s 20Hz perception cache (zero 128x48x128 full-world scans)
 * and caps raycasts on nearby vehicles/dropped items to protect the 50ms server tick budget.
 */
final class BridgeStateSnapshotBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    static final long SNAPSHOT_CACHE_TTL_MS = 200L; // ~4 ticks short-window snapshot reuse
    private static final long SLOW_OP_WARN_MS = 20L;

    @Nullable private static volatile BridgeServer.SnapshotCacheKey cachedSnapshotKey = null;
    @Nullable private static volatile JsonObject cachedSnapshotPayload = null;
    private static volatile long cachedSnapshotAtMs = 0L;

    private BridgeStateSnapshotBuilder() {}

    static boolean isSnapshotCacheValid(
        @Nullable BridgeServer.SnapshotCacheKey cachedKey, BridgeServer.SnapshotCacheKey curKey, long cachedAtMs, long nowMs, long ttlMs
    ) {
        return cachedKey != null && cachedKey.equals(curKey)
            && nowMs >= cachedAtMs && (nowMs - cachedAtMs) <= ttlMs;
    }

    static void invalidate() {
        cachedSnapshotKey = null;
        cachedSnapshotPayload = null;
        cachedSnapshotAtMs = 0L;
    }

    static JsonObject build(MinecraftServer server, long lifeEpoch, long stateSeq) {
        long t0 = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        AgentPlayer bot = AgentLifecycleManager.getBot();
        boolean online = bot != null && !bot.isRemoved();
        BridgeServer.SnapshotCacheKey curKey = online
            ? new BridgeServer.SnapshotCacheKey(
                lifeEpoch,
                stateSeq,
                bot.serverLevel().dimension().location().toString(),
                bot.getId(),
                Math.round(bot.getHealth() * 10.0f),
                bot.hurtTime > 0,
                bot.getFoodData().getFoodLevel(),
                true
            )
            : new BridgeServer.SnapshotCacheKey(lifeEpoch, stateSeq, "", -1, 0, false, 0, false);

        JsonObject cached = cachedSnapshotPayload;
        if (cached != null && isSnapshotCacheValid(cachedSnapshotKey, curKey, cachedSnapshotAtMs, nowMs, SNAPSHOT_CACHE_TTL_MS)) {
            return cached.deepCopy();
        }

        JsonObject root = new JsonObject();
        root.addProperty("type", "state");
        root.addProperty("lifeEpoch", curKey.lifeEpoch());
        root.addProperty("stateSeq", curKey.stateSeq());
        if (!online) {
            root.addProperty("online", false);
            root.addProperty("alive", false);
            root.addProperty("respawning", false);
            cachedSnapshotKey = curKey;
            cachedSnapshotPayload = root;
            cachedSnapshotAtMs = nowMs;
            return root.deepCopy();
        }
        boolean alive = bot.isAlive() && !bot.isDeadOrDying();
        root.addProperty("online", true);
        root.addProperty("alive", alive);
        root.addProperty("respawning", !alive);
        root.addProperty("dimension", bot.serverLevel().dimension().location().toString());
        root.addProperty("x", Math.round(bot.getX() * 10.0) / 10.0);
        root.addProperty("y", Math.round(bot.getY() * 10.0) / 10.0);
        root.addProperty("z", Math.round(bot.getZ() * 10.0) / 10.0);
        root.addProperty("hp", Math.round(bot.getHealth() * 10.0) / 10.0);
        root.addProperty("maxHp", bot.getMaxHealth());
        root.addProperty("food", bot.getFoodData().getFoodLevel());
        root.addProperty("gameMode", bot.gameMode.getGameModeForPlayer().getName());
        root.addProperty("goal", bot.getController().getGoalName());
        root.addProperty("riding", bot.isPassenger() ? bot.getVehicle().getType().toShortString() : "");
        AgentBlackboard bb = bot.getController().getBlackboard();
        root.addProperty("followTarget", bb.followTargetName != null ? bb.followTargetName : "");
        root.addProperty("huntMode", bb.huntMode.name());
        root.addProperty("primaryIntent", bb.primaryIntent.name());
        root.addProperty("mood", Math.round(bot.getController().getCompanion().getMoodWanderlust() * 100.0) / 100.0);
        root.add("activeGoals", bot.getController().getGoalContracts().toJsonSummary());
        root.addProperty("solidBlocks", bot.getController().countSolidBlocksInHotbar());
        root.addProperty("hasFood", bot.getController().findEdibleSlot() >= 0);

        HomesteadManager hm = bot.getController().getHomesteadManager();
        root.addProperty("homestead", hm.describeStatus());
        root.addProperty("siteInsecurity", Math.round(hm.getSiteInsecurity() * 100.0) / 100.0);
        root.addProperty("activeProject", bot.getController().getAutonomyEngine().describeActiveProject());
        String recentAbort = bot.getController().getAutonomyEngine().getRecentProjectAbort(nowMs);
        if (recentAbort != null) {
            root.addProperty("recentProjectAbort", recentAbort);
        }
        root.addProperty("pendingBlockTasks", bot.getController().getPendingBlockTaskCount());
        root.addProperty("activeBlockTask", bot.getController().describeActiveBlockTask());

        appendSpatialAndHomestead(root, bot, hm);
        appendInventoryAndEquipment(root, bot);
        int nearbyCount = appendPerceivedEntities(root, bot, nowMs);
        int itemCandCount = appendVisibleDroppedItems(root, bot);
        appendCombatTelemetry(root, bot, bb);

        cachedSnapshotKey = curKey;
        cachedSnapshotPayload = root;
        cachedSnapshotAtMs = nowMs;

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        if (elapsedMs >= SLOW_OP_WARN_MS) {
            LOGGER.warn("[LuminaAgent][Perf] BridgeStateSnapshotBuilder.build took {}ms (nearby={}, itemCand={})",
                elapsedMs, nearbyCount, itemCandCount);
        }
        return root.deepCopy();
    }

    private static void appendSpatialAndHomestead(JsonObject root, AgentPlayer bot, HomesteadManager hm) {
        SubjectiveWorldView wv = bot.getController().getWorldView();
        LocalVoxelGrid.NbvResult nbv = wv.getLastNbv();
        BlockPos botBp = bot.blockPosition();
        JsonObject spatial = new JsonObject();
        spatial.addProperty("skyExposed", wv.isOnTrueOpenSurface(bot.serverLevel(), botBp));
        spatial.addProperty("isSubterranean", wv.isSubterranean(bot.serverLevel(), botBp));
        spatial.addProperty("opticalFrontierCount", nbv.opticalFrontierCount());
        spatial.addProperty("opennessRatio", Math.round(nbv.opennessRatio() * 100.0) / 100.0);
        double skyExitDist = wv.getTopologyGraph().getNearestSkyNodeDistance(botBp);
        spatial.addProperty("nearestSkyExitDist", skyExitDist >= 0.0 ? Math.round(skyExitDist * 10.0) / 10.0 : -1.0);
        spatial.addProperty("topologyNodes", wv.getTopologyGraph().getNodeCount());
        root.add("spatialContext", spatial);

        if (hm.hasHomestead() && !hm.getBelievedStockSnapshot().isEmpty()) {
            JsonObject l3Obj = new JsonObject();
            for (var e : hm.getPrioritizedBelievedStock(36).entrySet()) {
                l3Obj.addProperty(e.getKey(), e.getValue());
            }
            root.add("believedHomeChest", l3Obj);
        }
        if (hm.hasHomestead() && !hm.getBelievedFurnaceStockSnapshot().isEmpty()) {
            JsonObject furnObj = new JsonObject();
            for (var e : hm.getBelievedFurnaceStockSnapshot().entrySet()) {
                furnObj.addProperty(e.getKey(), e.getValue());
            }
            root.add("believedHomeFurnace", furnObj);
        }
        List<EphemeralBlockTracker.FootprintEntry> fieldWs = EphemeralBlockTracker.listTrackedWorkstations(
            bot.serverLevel(), botBp, 64.0
        );
        if (!fieldWs.isEmpty()) {
            fieldWs.sort(Comparator.<EphemeralBlockTracker.FootprintEntry, Boolean>comparing(
                    EphemeralBlockTracker.FootprintEntry::isFurnace).reversed()
                .thenComparingDouble(e -> botBp.distSqr(e.pos())));
            JsonArray wsArr = new JsonArray();
            int cap = Math.min(8, fieldWs.size());
            for (int i = 0; i < cap; i++) {
                EphemeralBlockTracker.FootprintEntry fe = fieldWs.get(i);
                BlockPos fp = fe.pos();
                JsonObject wo = new JsonObject();
                wo.addProperty("type", fe.blockId);
                wo.addProperty("x", fp.getX());
                wo.addProperty("y", fp.getY());
                wo.addProperty("z", fp.getZ());
                wo.addProperty("dist", Math.round(Math.sqrt(botBp.distSqr(fp)) * 10.0) / 10.0);
                if (fe.isFurnace()) {
                    boolean lit = bot.serverLevel().isLoaded(fp)
                        && bot.serverLevel().getBlockState(fp)
                            .getOptionalValue(AbstractFurnaceBlock.LIT).orElse(false);
                    wo.addProperty("lit", lit);
                }
                wo.addProperty("released", fe.scopeReleased);
                wsArr.add(wo);
            }
            root.add("fieldWorkstations", wsArr);
        }
    }

    private static void appendInventoryAndEquipment(JsonObject root, AgentPlayer bot) {
        JsonObject equipped = new JsonObject();
        equipped.addProperty("mainHand", itemIdOrNone(bot.getMainHandItem()));
        equipped.addProperty("offhand", itemIdOrNone(bot.getOffhandItem()));
        equipped.addProperty("head", itemIdOrNone(bot.getItemBySlot(EquipmentSlot.HEAD)));
        equipped.addProperty("chest", itemIdOrNone(bot.getItemBySlot(EquipmentSlot.CHEST)));
        equipped.addProperty("legs", itemIdOrNone(bot.getItemBySlot(EquipmentSlot.LEGS)));
        equipped.addProperty("feet", itemIdOrNone(bot.getItemBySlot(EquipmentSlot.FEET)));
        root.add("equipped", equipped);

        JsonArray hotbar = new JsonArray();
        for (int i = 0; i < 9; i++) {
            ItemStack st = bot.getInventory().getItem(i);
            if (!st.isEmpty()) {
                JsonObject item = new JsonObject();
                item.addProperty("slot", i);
                item.addProperty("id", BuiltInRegistries.ITEM.getKey(st.getItem()).getPath());
                item.addProperty("count", st.getCount());
                hotbar.add(item);
            }
        }
        root.add("hotbar", hotbar);

        JsonObject allInv = new JsonObject();
        for (var entry : InventoryManager.summarizeAllItems(bot).entrySet()) {
            allInv.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("inventory", allInv);

        // Tool harvest-tier capabilities so S2 Brain knows exactly which ores are harvestable without trial-and-error!
        int bestPickTier = 0;
        String bestPickId = "none";
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.getItem() instanceof net.minecraft.world.item.PickaxeItem) {
                int tier = ItemValuationService.toolTierInt(st);
                if (tier > bestPickTier) {
                    bestPickTier = tier;
                    bestPickId = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                }
            }
        }
        JsonObject toolCaps = new JsonObject();
        toolCaps.addProperty("bestPickaxe", bestPickId);
        toolCaps.addProperty("pickaxeTier", bestPickTier);
        toolCaps.addProperty("canMineIron", bestPickTier >= 2);
        toolCaps.addProperty("canMineDiamond", bestPickTier >= 3);
        root.add("toolCaps", toolCaps);
    }

    private static int appendPerceivedEntities(JsonObject root, AgentPlayer bot, long nowMs) {
        TacticalBlackboard tbb = bot.getController().getTacticalBlackboard();
        Vec3 botLook = bot.getLookAngle().normalize();
        var level = bot.serverLevel();
        JsonArray entities = new JsonArray();
        List<Entity> nearby = new ArrayList<>(16);
        Set<UUID> seenEntityIds = new HashSet<>(24);

        for (ServerPlayer sp : level.players()) {
            if (sp == bot || !sp.isAlive()) continue;
            if (bot.distanceToSqr(sp) > 64.0 * 64.0) continue;
            TacticalBlackboard.EntityBelief pb = tbb.getBelief(sp.getUUID());
            boolean perceived = (pb != null && (pb.visibleNow || pb.nametagSeenNow))
                || TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, sp);
            if (perceived && seenEntityIds.add(sp.getUUID())) {
                nearby.add(sp);
            }
        }

        for (TacticalBlackboard.EntityBelief b : tbb.getAllBeliefs()) {
            if (!b.visibleNow || b.isPlayer) continue;
            if (!seenEntityIds.add(b.uuid)) continue;
            Entity ent = level.getEntity(b.uuid);
            if (ent instanceof LivingEntity le && le.isAlive() && bot.distanceToSqr(le) <= 28.0 * 28.0) {
                nearby.add(le);
            }
        }

        List<Entity> vehicleCandidates = level.getEntities(bot, bot.getBoundingBox().inflate(18.0, 8.0, 18.0),
            e -> {
                if (!e.isAlive() || !(e instanceof AbstractBoat || e instanceof AbstractMinecart)) return false;
                Vec3 delta = e.position().subtract(bot.getEyePosition());
                double dSq = delta.lengthSqr();
                return dSq <= 16.0 || (dSq > 1e-4 && botLook.dot(delta.normalize()) > 0.05);
            });
        if (vehicleCandidates.size() > 1) {
            vehicleCandidates.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        }
        int vehicleRayCap = Math.min(vehicleCandidates.size(), 6);
        for (int i = 0; i < vehicleRayCap; i++) {
            Entity veh = vehicleCandidates.get(i);
            if (SubjectiveWorldView.hasTrueVisualLine(bot, veh.position().add(0, 0.4, 0))
                && seenEntityIds.add(veh.getUUID())) {
                nearby.add(veh);
            }
        }

        nearby.sort((a, b) -> {
            TacticalBlackboard.EntityBelief ba = tbb.getBelief(a.getUUID());
            TacticalBlackboard.EntityBelief bb2 = tbb.getBelief(b.getUUID());
            double da = ba != null ? bot.position().distanceToSqr(ba.laggedPos) : bot.distanceToSqr(a);
            double db = bb2 != null ? bot.position().distanceToSqr(bb2.laggedPos) : bot.distanceToSqr(b);
            return Double.compare(da, db);
        });
        int limit = Math.min(nearby.size(), 16);
        for (int i = 0; i < limit; i++) {
            Entity e = nearby.get(i);
            JsonObject eo = new JsonObject();
            eo.addProperty("uuid", e.getUUID().toString());
            eo.addProperty("name", e.getName().getString());
            eo.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath());

            TacticalBlackboard.EntityBelief belief = tbb.getBelief(e.getUUID());
            if (e instanceof ServerPlayer sp) {
                boolean nametagOnly = (belief != null && (belief.visibleNow || belief.nametagSeenNow))
                    ? (!belief.visibleNow && belief.nametagSeenNow)
                    : TacticalBlackboard.canPerceiveEntityVisually(bot, sp) == 0;
                eo.addProperty("isPlayer", true);
                if (nametagOnly) {
                    eo.addProperty("nametagThroughWall", true);
                    eo.addProperty("sector", BridgeJson.coarseDirectionSector(e.getX() - bot.getX(), e.getZ() - bot.getZ()));
                    entities.add(eo);
                    continue;
                }
                eo.addProperty("isAdmin", CompatBridge.isAdmin(sp));
            }

            Vec3 perceivedPos = (belief != null && belief.laggedPos != null) ? belief.laggedPos : e.position();
            eo.addProperty("dist", Math.round(bot.position().distanceTo(perceivedPos) * 10.0) / 10.0);
            eo.addProperty("x", Math.round(perceivedPos.x));
            eo.addProperty("y", Math.round(perceivedPos.y));
            eo.addProperty("z", Math.round(perceivedPos.z));

            if (e instanceof LivingEntity le) {
                if (belief != null) {
                    eo.addProperty("hpBand", belief.estimatedHpBand());
                    if (e instanceof ServerPlayer) {
                        if (belief.habits.samples >= 6) {
                            eo.addProperty("habits", belief.habits.toCompactSummary());
                        }
                        String socialSummary = belief.social.toCompactSummary(nowMs);
                        if (!socialSummary.isEmpty()) {
                            eo.addProperty("social", socialSummary);
                        }
                    }
                    if (belief.profile.isImminentExplosion(le)) {
                        eo.addProperty("imminentExplosion", true);
                    }
                    if (belief.isHostile() && !(e instanceof ServerPlayer)) {
                        boolean hasLine = belief.visibleNow && CombatBehavior.hasPhysicalAttackLine(bot, le);
                        double rEff = TacticalBlackboard.computeEffectiveThreatReachability(bot, le, belief, hasLine);
                        eo.addProperty("rEff", Math.round(rEff * 100.0) / 100.0);
                        if (rEff < 0.20) {
                            eo.addProperty("unreachable", true);
                        }
                    }
                } else {
                    eo.addProperty("hpBand", "healthy");
                }
                boolean faintInvisible = belief != null && belief.uncertaintyRadius > 0.0;
                ItemStack main = faintInvisible ? ItemStack.EMPTY : le.getMainHandItem();
                if (!main.isEmpty()) {
                    eo.addProperty("mainHand", BuiltInRegistries.ITEM.getKey(main.getItem()).getPath());
                }
                if (le.isCrouching()) eo.addProperty("crouching", true);
                if (tbb.perceptionQueue.didPerceiveSwingRecently(le.getUUID(), nowMs, 600L)) eo.addProperty("swinging", true);
                if (!faintInvisible && le.isUsingItem() && !le.getUseItem().isEmpty()) {
                    eo.addProperty("usingItem", BuiltInRegistries.ITEM.getKey(le.getUseItem().getItem()).getPath());
                }
                if (le.isPassenger() && le.getVehicle() != null) {
                    eo.addProperty("riding", BuiltInRegistries.ENTITY_TYPE.getKey(le.getVehicle().getType()).getPath());
                }
                if (belief != null && belief.social.isBeingWatched()) {
                    eo.addProperty("lookingAtMe", true);
                }
            }
            if (e instanceof AbstractBoat || e instanceof AbstractMinecart || e instanceof AbstractHorse) {
                eo.addProperty("rideable", true);
            }
            entities.add(eo);
        }
        root.add("nearby", entities);
        return entities.size();
    }

    private static int appendVisibleDroppedItems(JsonObject root, AgentPlayer bot) {
        Vec3 botLook = bot.getLookAngle().normalize();
        var level = bot.serverLevel();
        JsonArray dropped = new JsonArray();
        List<ItemEntity> itemCandidates = level.getEntitiesOfClass(
            ItemEntity.class, bot.getBoundingBox().inflate(14.0),
            e -> {
                if (!e.isAlive() || e.getItem().isEmpty()) return false;
                Vec3 delta = e.position().subtract(bot.getEyePosition());
                double dSq = delta.lengthSqr();
                return dSq <= 16.0 || (dSq > 1e-4 && botLook.dot(delta.normalize()) > 0.05);
            }
        );
        if (itemCandidates.size() > 1) {
            itemCandidates.sort((a, b) -> Double.compare(bot.distanceToSqr(a), bot.distanceToSqr(b)));
        }
        int maxItemRays = Math.min(itemCandidates.size(), 16);
        int collectedItems = 0;
        for (int i = 0; i < maxItemRays && collectedItems < 10; i++) {
            ItemEntity ie = itemCandidates.get(i);
            if (!SubjectiveWorldView.hasTrueVisualLine(bot, ie.position().add(0, 0.25, 0))) continue;
            JsonObject io = new JsonObject();
            io.addProperty("item", BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).getPath());
            io.addProperty("count", ie.getItem().getCount());
            io.addProperty("dist", Math.round(bot.distanceTo(ie) * 10.0) / 10.0);
            io.addProperty("x", Math.round(ie.getX()));
            io.addProperty("y", Math.round(ie.getY()));
            io.addProperty("z", Math.round(ie.getZ()));
            dropped.add(io);
            collectedItems++;
        }
        root.add("droppedItems", dropped);
        return itemCandidates.size();
    }

    private static void appendCombatTelemetry(JsonObject root, AgentPlayer bot, AgentBlackboard bb) {
        root.addProperty("combatStance", bot.getController().getTacticalCombat().getCurrentStance().name());
        root.addProperty("opponentIntent", bot.getController().getTacticalCombat().getCurrentIntent().name());
        root.addProperty("encirclement", Math.round(bot.getController().getTacticalCombat().getEncirclementIndex() * 100.0) / 100.0);
        root.addProperty("blindRatio", Math.round(bot.getController().getTacticalBlackboard().getBlindRatio() * 100.0) / 100.0);
        root.addProperty("weakestDir", bot.getController().getTacticalCombat().getWeakestDirectionName());
        root.addProperty("llmPosture", bb.effectivePosture());
        AgentController.ActiveBehavior ab = bot.getController().getActiveBehavior();
        if (ab == AgentController.ActiveBehavior.COMBAT || ab == AgentController.ActiveBehavior.FLEE
            || ab == AgentController.ActiveBehavior.SEEK_LOS) {
            root.addProperty("egocentricGrid", TacticalCombatSystem.buildEgocentricGrid(bot, bot.getController().getActiveCombatEntity()));
        }
    }

    private static String itemIdOrNone(ItemStack st) {
        if (st == null || st.isEmpty()) return "none";
        return BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
    }
}
