package com.lumina.agent;

import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Perceptual Latency Queue:
 * Every observable combat event (bow draw, axe swap, shield raise, LOS enter/exit, hit taken)
 * enters a jittered delay buffer before reaching System 1 combat decisions:
 *   - Frontal cone (dot > 0.35): 120-180ms (3-4 ticks)
 *   - Peripheral / blind-side:   250-380ms (5-8 ticks)
 * Eliminates superhuman 0-tick command-reading while staying responsive.
 */
public final class PerceptionQueue {
    public enum EventType {
        ENEMY_ENTER_LOS,
        ENEMY_EXIT_LOS,
        ENEMY_AIM_RANGED,
        ENEMY_HOLD_AXE,
        ENEMY_RAISE_SHIELD,
        ENEMY_SWING,
        /** Legacy generic stop: kept for compatibility, no longer emitted by TacticalBlackboard. */
        ENEMY_STOP_ACTION,
        ENEMY_STOP_RANGED,
        ENEMY_LOWER_SHIELD,
        ENEMY_UNHOLD_AXE,
        TOOK_DAMAGE,
        FISHING_BOBBER_BITE
    }

    private static final long STATE_EXPIRY_MS = 2500L;

    public record PerceivedEvent(
        EventType type,
        UUID entityUuid,
        Vec3 pos,
        long observedAtMs,
        long deliverAtMs,
        boolean frontal,
        float value
    ) {}

    private final Deque<PerceivedEvent> queue = new ArrayDeque<>();
    private final Map<UUID, Map<EventType, Boolean>> activeStates = new java.util.HashMap<>();
    private final Map<UUID, Long> lastAimSeenMs = new java.util.HashMap<>();
    private final Map<UUID, Long> lastAxeSeenMs = new java.util.HashMap<>();
    private final Map<UUID, Long> lastShieldSeenMs = new java.util.HashMap<>();
    private final Map<UUID, Long> lastSwingSeenMs = new java.util.HashMap<>();
    // Observation-time high-water marks prevent an old, delayed stop event from clearing a newer start event.
    private final Map<UUID, Long> lastAimStartObservedMs = new java.util.HashMap<>();
    private final Map<UUID, Long> lastAxeStartObservedMs = new java.util.HashMap<>();
    private final Map<UUID, Long> lastShieldStartObservedMs = new java.util.HashMap<>();
    private long lastBobberBiteDeliveredMs = 0L;
    private final Random rng = new Random();

    public void observe(EventType type, UUID entityUuid, Vec3 pos, boolean frontal, float value, long nowMs) {
        int delayMs = frontal
            ? (120 + rng.nextInt(61))   // 120-180ms
            : (250 + rng.nextInt(131)); // 250-380ms
        queue.addLast(new PerceivedEvent(type, entityUuid, pos, nowMs, nowMs + delayMs, frontal, value));
        // Bound memory under extreme swarms
        while (queue.size() > 256) queue.removeFirst();
    }

    /** Drains all events whose perceptual latency has elapsed and updates perceived state cache. */
    public List<PerceivedEvent> drainReady(long nowMs) {
        List<PerceivedEvent> ready = null;
        while (!queue.isEmpty() && queue.peekFirst().deliverAtMs() <= nowMs) {
            // Note: queue may be slightly out of order due to frontal vs blind delays; scan cleanly
            break;
        }
        if (!queue.isEmpty()) {
            var it = queue.iterator();
            while (it.hasNext()) {
                PerceivedEvent ev = it.next();
                if (ev.deliverAtMs() <= nowMs) {
                    it.remove();
                    applyEvent(ev);
                    if (ready == null) ready = new ArrayList<>();
                    ready.add(ev);
                }
            }
        }
        return ready == null ? List.of() : ready;
    }

    private static void clearIfNotNewer(
        Map<EventType, Boolean> map,
        PerceivedEvent ev,
        EventType type,
        Map<UUID, Long> startObservedMs
    ) {
        long started = startObservedMs.getOrDefault(ev.entityUuid(), Long.MIN_VALUE);
        if (ev.observedAtMs() >= started) {
            map.put(type, false);
        }
    }

    private void applyEvent(PerceivedEvent ev) {
        Map<EventType, Boolean> map = activeStates.computeIfAbsent(ev.entityUuid(), k -> new EnumMap<>(EventType.class));
        switch (ev.type()) {
            case ENEMY_AIM_RANGED -> {
                map.put(EventType.ENEMY_AIM_RANGED, true);
                lastAimSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
                lastAimStartObservedMs.merge(ev.entityUuid(), ev.observedAtMs(), Math::max);
            }
            case ENEMY_HOLD_AXE -> {
                map.put(EventType.ENEMY_HOLD_AXE, true);
                lastAxeSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
                lastAxeStartObservedMs.merge(ev.entityUuid(), ev.observedAtMs(), Math::max);
            }
            case ENEMY_RAISE_SHIELD -> {
                map.put(EventType.ENEMY_RAISE_SHIELD, true);
                lastShieldSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
                lastShieldStartObservedMs.merge(ev.entityUuid(), ev.observedAtMs(), Math::max);
            }
            case ENEMY_SWING -> {
                map.put(EventType.ENEMY_SWING, true);
                lastSwingSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
            }
            case ENEMY_STOP_ACTION -> {
                // Legacy event: clear only states whose latest start was observed before this stop.
                clearIfNotNewer(map, ev, EventType.ENEMY_AIM_RANGED, lastAimStartObservedMs);
                clearIfNotNewer(map, ev, EventType.ENEMY_RAISE_SHIELD, lastShieldStartObservedMs);
                clearIfNotNewer(map, ev, EventType.ENEMY_HOLD_AXE, lastAxeStartObservedMs);
            }
            case ENEMY_STOP_RANGED -> clearIfNotNewer(map, ev, EventType.ENEMY_AIM_RANGED, lastAimStartObservedMs);
            case ENEMY_LOWER_SHIELD -> clearIfNotNewer(map, ev, EventType.ENEMY_RAISE_SHIELD, lastShieldStartObservedMs);
            case ENEMY_UNHOLD_AXE -> clearIfNotNewer(map, ev, EventType.ENEMY_HOLD_AXE, lastAxeStartObservedMs);
            case ENEMY_EXIT_LOS -> {
                map.put(EventType.ENEMY_ENTER_LOS, false);
                clearIfNotNewer(map, ev, EventType.ENEMY_AIM_RANGED, lastAimStartObservedMs);
            }
            case ENEMY_ENTER_LOS -> map.put(EventType.ENEMY_ENTER_LOS, true);
            case TOOK_DAMAGE -> {}
            case FISHING_BOBBER_BITE -> lastBobberBiteDeliveredMs = Math.max(lastBobberBiteDeliveredMs, ev.deliverAtMs());
        }
    }

    /** Consumes a perceptually delayed fishing bobber plunge event once latency has elapsed. */
    public boolean consumePerceivedBobberBite(long nowMs, long maxAgeMs) {
        if (lastBobberBiteDeliveredMs > 0L && (nowMs - lastBobberBiteDeliveredMs) <= maxAgeMs) {
            lastBobberBiteDeliveredMs = 0L;
            return true;
        }
        return false;
    }

    public boolean isPerceivedAimingRanged(@Nullable UUID uuid, long nowMs) {
        if (uuid == null) return false;
        Long ts = lastAimSeenMs.get(uuid);
        if (ts == null || nowMs - ts > STATE_EXPIRY_MS) return false;
        return Boolean.TRUE.equals(activeStates.getOrDefault(uuid, Map.of()).get(EventType.ENEMY_AIM_RANGED));
    }

    public boolean isPerceivedHoldingAxe(@Nullable UUID uuid, long nowMs) {
        if (uuid == null) return false;
        Long ts = lastAxeSeenMs.get(uuid);
        if (ts == null || nowMs - ts > STATE_EXPIRY_MS) return false;
        return Boolean.TRUE.equals(activeStates.getOrDefault(uuid, Map.of()).get(EventType.ENEMY_HOLD_AXE));
    }

    public boolean isPerceivedRaisingShield(@Nullable UUID uuid, long nowMs) {
        if (uuid == null) return false;
        Long ts = lastShieldSeenMs.get(uuid);
        if (ts == null || nowMs - ts > STATE_EXPIRY_MS) return false;
        return Boolean.TRUE.equals(activeStates.getOrDefault(uuid, Map.of()).get(EventType.ENEMY_RAISE_SHIELD));
    }

    public boolean didPerceiveSwingRecently(@Nullable UUID uuid, long nowMs, long windowMs) {
        if (uuid == null) return false;
        Long ts = lastSwingSeenMs.get(uuid);
        return ts != null && (nowMs - ts) <= windowMs;
    }

    public void prune(UUID uuid) {
        activeStates.remove(uuid);
        lastAimSeenMs.remove(uuid);
        lastAxeSeenMs.remove(uuid);
        lastShieldSeenMs.remove(uuid);
        lastSwingSeenMs.remove(uuid);
        lastAimStartObservedMs.remove(uuid);
        lastAxeStartObservedMs.remove(uuid);
        lastShieldStartObservedMs.remove(uuid);
    }

    public void clear() {
        queue.clear();
        activeStates.clear();
        lastAimSeenMs.clear();
        lastAxeSeenMs.clear();
        lastShieldSeenMs.clear();
        lastSwingSeenMs.clear();
        lastAimStartObservedMs.clear();
        lastAxeStartObservedMs.clear();
        lastShieldStartObservedMs.clear();
        lastBobberBiteDeliveredMs = 0L;
    }
}
