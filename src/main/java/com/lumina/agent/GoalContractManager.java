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
 * v4.0 Declarative Goal Contract + 20Hz Condition Watcher Engine.
 * Evaluates concurrent multi-goal success/abort predicates every tick at 0 token cost,
 * performs instant 50ms safe cleanup on resolution, and fires a P0 callback to LuminaBrain.
 */
public final class GoalContractManager {
    public static final class PredicateSpec {
        public String type = "";
        public String target = "";
        public String item = "";
        public String valueStr = "";
        public double radius = 3.0;
        public double value = 0.0;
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
        public String onSuccessHint = "";
        public String onAbortHint = "";
        public long createdAtMs = System.currentTimeMillis();
        @Nullable public Vec3 playerStartPos = null; // Baseline for PLAYER_MOVED
    }

    private final List<GoalContract> activeGoals = new CopyOnWriteArrayList<>();

    public void register(AgentPlayer bot, GoalContract contract) {
        if (contract == null || contract.id == null || contract.id.isBlank()) return;
        activeGoals.removeIf(g -> g.id.equalsIgnoreCase(contract.id));

        // Snapshot baseline player position if success/abort uses PLAYER_MOVED
        if (contract.successWhen != null && "PLAYER_MOVED".equalsIgnoreCase(contract.successWhen.type)) {
            Entity t = findTargetEntity(bot, contract.successWhen.target);
            if (t != null) contract.playerStartPos = t.position();
        } else if (contract.abortWhen != null && "PLAYER_MOVED".equalsIgnoreCase(contract.abortWhen.type)) {
            Entity t = findTargetEntity(bot, contract.abortWhen.target);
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
            // 1. Check success condition
            if (g.successWhen != null && evaluatePredicate(bot, g, g.successWhen)) {
                resolve(bot, g, "ACHIEVED", "condition_met:" + g.successWhen.type, g.onSuccessHint);
                continue;
            }
            // 2. Check explicit abort condition
            if (g.abortWhen != null && evaluatePredicate(bot, g, g.abortWhen)) {
                resolve(bot, g, "ABORTED", "abort_triggered:" + g.abortWhen.type, g.onAbortHint);
                continue;
            }
            // 3. Check universal timeout guard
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
            bb.searchActive = false;
            bb.gotoPos = null;
            bb.followTargetName = null;
            bb.followTargetUuid = null;
            bb.huntTypes.clear();
            ctrl.forgiveEntity(null);
            // Face the target entity if one was referenced so the wrap-up looks natural!
            String targetName = g.successWhen != null && !g.successWhen.target.isBlank() ? g.successWhen.target : "";
            Entity target = findTargetEntity(bot, targetName);
            if (target != null && target.level() == bot.level()) {
                ctrl.facePosition(target.getEyePosition());
            }
        }
        BridgeServer.emitGoalResolvedEvent(bot, g.id, g.desc, status, reason, hint);
    }

    private boolean evaluatePredicate(AgentPlayer bot, GoalContract contract, PredicateSpec p) {
        if (p == null || p.type == null) return false;
        String type = p.type.trim().toUpperCase();
        ServerLevel level = bot.serverLevel();

        return switch (type) {
            case "SPOTTED_ENTITY" -> {
                Entity e = findTargetEntity(bot, p.target);
                if (e == null || !e.isAlive() || e.level() != level) yield false;
                double maxDist = p.radius > 0 ? p.radius : 14.0;
                if (bot.distanceTo(e) > maxDist) yield false;
                if (!bot.hasLineOfSight(e)) yield false;
                // Genuine eyesight cone check (must be looking roughly toward the entity, not behind back!)
                Vec3 look = bot.getLookAngle();
                Vec3 toTarget = e.getEyePosition().subtract(bot.getEyePosition()).normalize();
                yield look.dot(toTarget) > 0.30;
            }
            case "NEAR_VISIBLE" -> {
                Entity e = findTargetEntity(bot, p.target);
                if (e == null || !e.isAlive() || e.level() != level) yield false;
                double r = p.radius > 0 ? p.radius : 3.2;
                yield bot.distanceTo(e) <= r && bot.hasLineOfSight(e);
            }
            case "REACH_POS" -> {
                double r = p.radius > 0 ? p.radius : 2.5;
                yield bot.position().distanceTo(Vec3.atBottomCenterOf(new BlockPos(p.x, p.y, p.z))) <= r;
            }
            case "PLAYER_MOVED" -> {
                Entity e = findTargetEntity(bot, p.target);
                if (e == null || !e.isAlive() || e.level() != level) yield false;
                if (contract.playerStartPos == null) {
                    contract.playerStartPos = e.position();
                    yield false;
                }
                double threshold = p.radius > 0 ? p.radius : 1.0;
                yield e.position().distanceTo(contract.playerStartPos) >= threshold;
            }
            case "PLAYER_HOLDING" -> {
                Entity e = findTargetEntity(bot, p.target);
                if (!(e instanceof LivingEntity le) || !le.isAlive() || le.level() != level) yield false;
                ItemStack main = le.getMainHandItem();
                if (main.isEmpty()) yield false;
                String id = BuiltInRegistries.ITEM.getKey(main.getItem()).getPath().toLowerCase();
                String wanted = p.item.trim().toLowerCase().replace("minecraft:", "");
                yield !wanted.isBlank() && (id.equals(wanted) || id.contains(wanted));
            }
            case "HP_BELOW" -> {
                double threshold = p.value > 0 ? p.value : 6.0;
                if (p.target == null || p.target.isBlank() || "self".equalsIgnoreCase(p.target) || "deepseek".equalsIgnoreCase(p.target)) {
                    yield bot.getHealth() <= threshold;
                }
                Entity e = findTargetEntity(bot, p.target);
                if (e instanceof LivingEntity le && le.isAlive()) {
                    TacticalBlackboard.EntityBelief b = bot.getController().getTacticalBlackboard().getBelief(le.getUUID());
                    if (b != null) {
                        double estHp = b.estimatedHpRatio() * 20.0;
                        yield estHp <= threshold;
                    }
                    yield false;
                }
                yield false;
            }
            case "ENTITY_DEFEATED" -> {
                Entity e = findTargetEntity(bot, p.target);
                yield e == null || !e.isAlive();
            }
            case "NO_HOSTILES_NEAR" -> {
                double r = p.radius > 0 ? p.radius : 14.0;
                List<LivingEntity> hostiles = level.getEntitiesOfClass(
                    LivingEntity.class, bot.getBoundingBox().inflate(r, 6.0, r),
                    e -> e.isAlive() && e instanceof Enemy && bot.hasLineOfSight(e)
                );
                yield hostiles.isEmpty();
            }
            case "ITEM_COUNT" -> {
                int needed = (int) Math.max(1, p.value);
                String wanted = p.item.trim().toLowerCase().replace("minecraft:", "");
                int total = 0;
                for (Map.Entry<String, Integer> entry : InventoryManager.summarizeAllItems(bot).entrySet()) {
                    if (entry.getKey().equals(wanted) || entry.getKey().contains(wanted)) {
                        total += entry.getValue();
                    }
                }
                yield total >= needed;
            }
            case "TIME_OF_DAY" -> {
                long dayTime = level.getDayTime() % 24000L;
                if ("night".equalsIgnoreCase(p.valueStr)) yield dayTime >= 12500L && dayTime <= 23500L;
                yield dayTime < 12500L || dayTime > 23500L;
            }
            case "DIM_MISMATCH" -> {
                ServerPlayer sp = bot.getServer().getPlayerList().getPlayerByName(p.target);
                yield sp != null && sp.level() != bot.level();
            }
            default -> false;
        };
    }

    @Nullable
    private Entity findTargetEntity(AgentPlayer bot, String name) {
        if (name == null || name.isBlank()) return null;
        ServerPlayer sp = bot.getServer().getPlayerList().getPlayerByName(name);
        if (sp != null) return sp;
        List<Entity> nearby = bot.serverLevel().getEntities(bot, bot.getBoundingBox().inflate(32.0),
            e -> e.isAlive() && (e.getName().getString().equalsIgnoreCase(name)
                || BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equalsIgnoreCase(name)));
        return nearby.isEmpty() ? null : nearby.get(0);
    }
}
