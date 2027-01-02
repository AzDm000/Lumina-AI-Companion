package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Fair Sensory-Gated Declarative Goal Contract & Satisficing Watcher Engine (v2.0):
 * - All entity/player predicates (SPOTTED_ENTITY, NEAR_VISIBLE, PLAYER_MOVED, PLAYER_HOLDING, NO_HOSTILES_NEAR)
 *   strictly pass through TacticalBlackboard / SubjectiveWorldView FOV+LOS checks (zero wallhack triggers!).
 * - ITEM_COUNT supports Herbert Simon Satisficing Decay: if minValue > 0 is specified (or inferred at ~40% of value),
 *   as elapsed time approaches maxSec, the aspiration threshold decays smoothly from ideal -> minValue!
 */
public final class GoalContractManager {
    public static final class PredicateSpec {
        public String type = "";
        public String target = "";
        public String item = "";
        public String valueStr = "";
        public double radius = 3.0;
        public double value = 0.0;
        public double minValue = 0.0;
        public int x = 0, y = 0, z = 0;
    }

    public static final class GoalContract {
        public String id;
        public int priority = 10;
        public String desc = "";
        @Nullable public PredicateSpec successWhen;
        @Nullable public PredicateSpec abortWhen;
        public int maxSec = 90;
        public boolean autoStopOnResolve = true;
        public boolean isSpar = false;
        public String onSuccessHint = "";
        public String onAbortHint = "";
        public long createdAtMs = System.currentTimeMillis();
        @Nullable public Vec3 playerStartPos = null;
    }

    private final List<GoalContract> activeGoals = new CopyOnWriteArrayList<>();

    public void register(AgentPlayer bot, GoalContract contract) {
        if (contract == null || contract.id == null || contract.id.isBlank()) return;
        activeGoals.removeIf(g -> g.id.equalsIgnoreCase(contract.id));

        if (contract.successWhen != null && "PLAYER_MOVED".equalsIgnoreCase(contract.successWhen.type)) {
            Entity t = findPerceivedTargetEntity(bot, contract.successWhen.target);
            if (t != null) contract.playerStartPos = t.position();
        } else if (contract.abortWhen != null && "PLAYER_MOVED".equalsIgnoreCase(contract.abortWhen.type)) {
            Entity t = findPerceivedTargetEntity(bot, contract.abortWhen.target);
            if (t != null) contract.playerStartPos = t.position();
        }

        activeGoals.add(contract);
        activeGoals.sort(Comparator.comparingInt((GoalContract g) -> g.priority).reversed());
        while (activeGoals.size() > 5) {
            activeGoals.remove(activeGoals.size() - 1);
        }
    }

    public boolean cancel(String id) {
        if (id == null || id.isBlank() || "*".equals(id) || "all".equalsIgnoreCase(id)) {
            boolean had = !activeGoals.isEmpty();
            activeGoals.clear();
            return had;
        }
        return activeGoals.removeIf(g -> g.id.equalsIgnoreCase(id));
    }

    public void clearAll() {
        activeGoals.clear();
    }

    public boolean hasActiveSparGoal() {
        for (GoalContract g : activeGoals) {
            if (g.isSpar) return true;
            String low = (g.id + " " + g.desc).toLowerCase();
            if (low.contains("spar") || low.contains("pvp") || low.contains("切磋") || low.contains("duel")) {
                return true;
            }
        }
        return false;
    }

    public JsonArray toJsonSummary() {
        JsonArray arr = new JsonArray();
        long now = System.currentTimeMillis();
        for (GoalContract g : activeGoals) {
            JsonObject o = new JsonObject();
            o.addProperty("id", g.id);
            o.addProperty("priority", g.priority);
            o.addProperty("desc", g.desc);
            o.addProperty("elapsedSec", Math.round((now - g.createdAtMs) / 1000.0));
            o.addProperty("maxSec", g.maxSec);
            arr.add(o);
        }
        return arr;
    }

    public void tick(AgentPlayer bot) {
        if (activeGoals.isEmpty()) return;
        long now = System.currentTimeMillis();

        for (GoalContract g : activeGoals) {
            if (g.successWhen != null && evaluatePredicate(bot, g, g.successWhen, now)) {
                resolve(bot, g, "ACHIEVED", "condition_met:" + g.successWhen.type, g.onSuccessHint);
                continue;
            }
            if (g.abortWhen != null && evaluatePredicate(bot, g, g.abortWhen, now)) {
                resolve(bot, g, "ABORTED", "abort_triggered:" + g.abortWhen.type, g.onAbortHint);
                continue;
            }
            if (g.maxSec > 0 && (now - g.createdAtMs) >= g.maxSec * 1000L) {
                resolve(bot, g, "ABORTED", "timeout_" + g.maxSec + "s", g.onAbortHint);
            }
        }
    }

    private void resolve(AgentPlayer bot, GoalContract g, String status, String reason, String hint) {
        activeGoals.remove(g);
        if (g.autoStopOnResolve) {
            AgentController ctrl = bot.getController();
            AgentBlackboard bb = ctrl.getBlackboard();
            String predType = g.successWhen != null && g.successWhen.type != null
                ? g.successWhen.type.trim().toUpperCase() : "";
            String targetName = g.successWhen != null && !g.successWhen.target.isBlank() ? g.successWhen.target : "";

            // Scope cleanup strictly to the contract's own predicate instead of wiping unrelated global state!
            switch (predType) {
                case "SPOTTED_ENTITY", "NEAR_VISIBLE" -> bb.searchActive = false;
                case "REACH_POS", "REACHED_POS" -> bb.gotoPos = null;
                case "ENTITY_DEFEATED", "HP_BELOW" -> {
                    if (!targetName.isBlank()) {
                        Entity target = findPerceivedTargetEntity(bot, targetName);
                        if (target != null) {
                            ctrl.forgiveEntity(target.getUUID());
                        }
                        bb.huntTypes.remove(targetName.toLowerCase());
                    }
                }
                default -> {
                    bb.searchActive = false;
                    bb.gotoPos = null;
                }
            }
            if (!targetName.isBlank()) {
                TacticalBlackboard.EntityBelief belief = findPerceivedBelief(bot, targetName);
                if (belief != null && (belief.visibleNow || belief.nametagSeenNow)) {
                    ctrl.facePosition(belief.laggedPos.add(0.0, 1.5, 0.0));
                }
            }
        }
        BridgeServer.bumpStateSeq();
        BridgeServer.emitGoalResolvedEvent(bot, g.id, g.desc, status, reason, hint);
    }

    private boolean evaluatePredicate(AgentPlayer bot, GoalContract contract, PredicateSpec p, long nowMs) {
        if (p == null || p.type == null) return false;
        String type = p.type.trim().toUpperCase();
        ServerLevel level = bot.serverLevel();

        return switch (type) {
            case "SPOTTED_ENTITY" -> {
                Entity e = findTargetEntityRaw(bot, p.target);
                if (!(e instanceof LivingEntity le) || !le.isAlive() || le.level() != level) yield false;
                double maxDist = p.radius > 0 ? p.radius : 14.0;
                yield bot.distanceTo(le) <= maxDist && TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0;
            }
            case "NEAR_VISIBLE" -> {
                Entity e = findTargetEntityRaw(bot, p.target);
                if (!(e instanceof LivingEntity le) || !le.isAlive() || le.level() != level) yield false;
                double r = p.radius > 0 ? p.radius : 3.2;
                yield bot.distanceTo(le) <= r && TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0;
            }
            case "HEARD_SOUND" -> {
                yield bot.getController().getWorldView().isInAcousticSuspicionZone(bot.blockPosition())
                    || bot.getController().getTacticalBlackboard().sampleAlertLookTarget(bot, nowMs) != null;
            }
            case "REACH_POS", "REACHED_POS" -> {
                double r = p.radius > 0 ? p.radius : 2.5;
                yield bot.position().distanceTo(Vec3.atBottomCenterOf(new BlockPos(p.x, p.y, p.z))) <= r;
            }
            case "PLAYER_MOVED", "PLAYER_STARTED_MOVING" -> {
                TacticalBlackboard.EntityBelief b = findPerceivedBelief(bot, p.target);
                if (b == null || (!b.visibleNow && !b.nametagSeenNow)) yield false;
                if (contract.playerStartPos == null) {
                    contract.playerStartPos = b.laggedPos;
                    yield false;
                }
                double threshold = p.radius > 0 ? p.radius : 1.0;
                yield b.laggedPos.distanceTo(contract.playerStartPos) >= threshold;
            }
            case "PLAYER_HOLDING", "PLAYER_HOLDING_VISIBLE" -> {
                Entity e = findPerceivedTargetEntity(bot, p.target);
                if (!(e instanceof LivingEntity le) || !le.isAlive() || le.level() != level) yield false;
                if (TacticalBlackboard.canPerceiveEntityVisually(bot, le) == 0) yield false; // Strictly requires visual sight!
                ItemStack main = le.getMainHandItem();
                if (main.isEmpty()) yield false;
                String id = BuiltInRegistries.ITEM.getKey(main.getItem()).getPath().toLowerCase();
                String wanted = p.item.trim().toLowerCase().replace("minecraft:", "");
                yield !wanted.isBlank() && (id.equals(wanted) || id.contains(wanted));
            }
            case "HP_BELOW" -> {
                double threshold = p.value > 0 ? p.value : 6.0;
                String botName = AgentConfig.get().botName;
                if (p.target == null || p.target.isBlank() || "self".equalsIgnoreCase(p.target)
                    || (botName != null && botName.equalsIgnoreCase(p.target))) {
                    yield bot.getHealth() <= threshold;
                }
                Entity e = findPerceivedTargetEntity(bot, p.target);
                if (e instanceof LivingEntity le && le.isAlive()) {
                    TacticalBlackboard.EntityBelief b = bot.getController().getTacticalBlackboard().getBelief(le.getUUID());
                    if (b != null) {
                        double estHp = b.estimatedHpRatio() * Math.max(1.0, le.getMaxHealth());
                        yield estHp <= threshold;
                    }
                }
                yield false;
            }
            case "ENTITY_DEFEATED" -> {
                // Zero-wallhack defeat confirmation: only resolves once TacticalBlackboard visually confirmed defeat!
                yield bot.getController().getTacticalBlackboard().wasRecentlyConfirmedDefeated(p.target, contract.createdAtMs);
            }
            case "NO_HOSTILES_NEAR", "NO_VISIBLE_HOSTILES" -> {
                double r = p.radius > 0 ? p.radius : 14.0;
                List<LivingEntity> hostiles = level.getEntitiesOfClass(
                    LivingEntity.class, bot.getBoundingBox().inflate(r, 6.0, r),
                    e -> e.isAlive() && e instanceof Enemy && TacticalBlackboard.canPerceiveEntityVisually(bot, e) > 0
                );
                yield hostiles.isEmpty();
            }
            case "ITEM_COUNT", "INVENTORY_COUNT" -> {
                double ideal = Math.max(1.0, p.value);
                double floor = p.minValue > 0 ? Math.min(ideal, p.minValue) : Math.max(1.0, Math.floor(ideal * 0.45));
                // Satisficing Aspiration Decay: as time & fatigue accumulate past 50% of maxSec, threshold decays smoothly toward floor!
                double elapsedRatio = contract.maxSec > 0 ? Math.min(1.0, (nowMs - contract.createdAtMs) / (contract.maxSec * 1000.0)) : 0.0;
                double fatigue = UtilityCurves.clamp01(Math.max(0.0, elapsedRatio - 0.45) / 0.50 + (1.0 - bot.getHealth() / 20.0) * 0.35);
                int satisfiedCount = (int) Math.ceil(ideal - fatigue * (ideal - floor));

                String wanted = p.item.trim().toLowerCase().replace("minecraft:", "");
                int total = 0;
                for (Map.Entry<String, Integer> entry : InventoryManager.summarizeAllItems(bot).entrySet()) {
                    if (entry.getKey().equals(wanted) || entry.getKey().contains(wanted)) {
                        total += entry.getValue();
                    }
                }
                yield total >= satisfiedCount;
            }
            case "TIME_OF_DAY", "WEATHER_OR_TIME" -> {
                if ("rain".equalsIgnoreCase(p.valueStr)) yield level.isRaining();
                long dayTime = level.getDayTime() % 24000L;
                if ("night".equalsIgnoreCase(p.valueStr)) yield dayTime >= 12500L && dayTime <= 23500L;
                yield dayTime < 12500L || dayTime > 23500L;
            }
            case "DIM_MISMATCH" -> {
                // Avoid instant wallhack trigger: require target to have disappeared from local perception for >= 6s
                TacticalBlackboard.EntityBelief b = findPerceivedBelief(bot, p.target);
                if (b != null && (b.visibleNow || b.nametagSeenNow || (nowMs - b.lastObservedMs) < 6_000L)) {
                    yield false;
                }
                ServerPlayer sp = bot.getServer().getPlayerList().getPlayerByName(p.target);
                yield sp != null && sp.level() != bot.level() && (nowMs - contract.createdAtMs) >= 6_000L;
            }
            default -> false;
        };
    }

    @Nullable
    private TacticalBlackboard.EntityBelief findPerceivedBelief(AgentPlayer bot, String name) {
        if (name == null || name.isBlank()) return null;
        String needle = name.trim().toLowerCase();
        long now = System.currentTimeMillis();
        for (TacticalBlackboard.EntityBelief b : bot.getController().getTacticalBlackboard().getAllBeliefs()) {
            if (b.name.equalsIgnoreCase(needle)
                || (b.archetype != null && b.archetype.equalsIgnoreCase(needle))) {
                if (b.visibleNow || b.nametagSeenNow || (now - b.lastObservedMs) <= 6_000L) {
                    return b;
                }
            }
        }
        return null;
    }

    @Nullable
    private Entity findPerceivedTargetEntity(AgentPlayer bot, String name) {
        Entity raw = findTargetEntityRaw(bot, name);
        if (raw instanceof LivingEntity le) {
            if (TacticalBlackboard.canPerceiveEntityVisually(bot, le) > 0) return le;
            TacticalBlackboard.EntityBelief b = bot.getController().getTacticalBlackboard().getBelief(le.getUUID());
            if (b != null && (b.visibleNow || System.currentTimeMillis() - b.lastObservedMs <= 6_000L)) return le;
            return null;
        }
        return raw;
    }

    @Nullable
    private Entity findTargetEntityRaw(AgentPlayer bot, String name) {
        if (name == null || name.isBlank()) return null;
        ServerPlayer sp = bot.getServer().getPlayerList().getPlayerByName(name);
        if (sp != null) return sp;
        List<Entity> nearby = bot.serverLevel().getEntities(bot, bot.getBoundingBox().inflate(32.0),
            e -> e.isAlive() && (e.getName().getString().equalsIgnoreCase(name)
                || BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equalsIgnoreCase(name)));
        return nearby.isEmpty() ? null : nearby.get(0);
    }
}
