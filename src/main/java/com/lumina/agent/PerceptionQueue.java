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
        ENEMY_STOP_ACTION,
        TOOK_DAMAGE
    }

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

    private void applyEvent(PerceivedEvent ev) {
        Map<EventType, Boolean> map = activeStates.computeIfAbsent(ev.entityUuid(), k -> new EnumMap<>(EventType.class));
        switch (ev.type()) {
            case ENEMY_AIM_RANGED -> {
                map.put(EventType.ENEMY_AIM_RANGED, true);
                lastAimSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
            }
            case ENEMY_HOLD_AXE -> {
                map.put(EventType.ENEMY_HOLD_AXE, true);
                lastAxeSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
            }
            case ENEMY_RAISE_SHIELD -> {
                map.put(EventType.ENEMY_RAISE_SHIELD, true);
                lastShieldSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
            }
            case ENEMY_SWING -> {
                map.put(EventType.ENEMY_SWING, true);
                lastSwingSeenMs.put(ev.entityUuid(), ev.deliverAtMs());
            }
            case ENEMY_STOP_ACTION -> {
                map.put(EventType.ENEMY_AIM_RANGED, false);
                map.put(EventType.ENEMY_RAISE_SHIELD, false);
                map.put(EventType.ENEMY_HOLD_AXE, false);
            }
            case ENEMY_EXIT_LOS -> {
                map.put(EventType.ENEMY_ENTER_LOS, false);
                map.put(EventType.ENEMY_AIM_RANGED, false);
            }
            case ENEMY_ENTER_LOS -> map.put(EventType.ENEMY_ENTER_LOS, true);
            case TOOK_DAMAGE -> {}
        }
    }

    public boolean isPerceivedAimingRanged(@Nullable UUID uuid, long nowMs) {
        if (uuid == null) return false;
        Long ts = lastAimSeenMs.get(uuid);
        if (ts == null || nowMs - ts > 650L) return false;
        return Boolean.TRUE.equals(activeStates.getOrDefault(uuid, Map.of()).get(EventType.ENEMY_AIM_RANGED));
    }

    public boolean isPerceivedHoldingAxe(@Nullable UUID uuid, long nowMs) {
        if (uuid == null) return false;
        Long ts = lastAxeSeenMs.get(uuid);
        if (ts == null || nowMs - ts > 650L) return false;
        return Boolean.TRUE.equals(activeStates.getOrDefault(uuid, Map.of()).get(EventType.ENEMY_HOLD_AXE));
    }

    public boolean isPerceivedRaisingShield(@Nullable UUID uuid, long nowMs) {
        if (uuid == null) return false;
        Long ts = lastShieldSeenMs.get(uuid);
        if (ts == null || nowMs - ts > 650L) return false;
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
    }

    public void clear() {
        queue.clear();
        activeStates.clear();
        lastAimSeenMs.clear();
        lastAxeSeenMs.clear();
        lastShieldSeenMs.clear();
        lastSwingSeenMs.clear();
    }
}
