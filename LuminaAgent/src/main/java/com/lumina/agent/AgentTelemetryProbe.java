package com.lumina.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight Runtime Diagnostic & Performance Telemetry Probe:
 * - Maintains an in-memory 80-event ring buffer inspectable in-game via `/fish probe`.
 * - Emits rate-limited structured `[LuminaProbe:<CATEGORY>]` lines to server logs on behavioral
 *   transitions, anomalies, and >3.0ms tick spikes so live testing has 100% ground-truth visibility.
 */
public final class AgentTelemetryProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaProbe");
    private static final int MAX_RING_EVENTS = 80;
    private static final Deque<String> RING = new ArrayDeque<>(MAX_RING_EVENTS);
    private static final Map<String, Long> RATE_LIMIT_MS = new ConcurrentHashMap<>();

    private static long maxTickMicros = 0L;
    private static long slowTickCount = 0L;

    private AgentTelemetryProbe() {}

    public static void record(String category, String key, long minIntervalMs, String detail) {
        long now = System.currentTimeMillis();
        if (minIntervalMs > 0L) {
            String dedup = category + ":" + key;
            Long prev = RATE_LIMIT_MS.get(dedup);
            if (prev != null && (now - prev) < minIntervalMs) return;
            RATE_LIMIT_MS.put(dedup, now);
            if (RATE_LIMIT_MS.size() > 128) {
                RATE_LIMIT_MS.entrySet().removeIf(e -> (now - e.getValue()) > 120_000L);
            }
        }
        String line = String.format("[%tT] [%s] %s | %s", now, category, key, detail);
        synchronized (RING) {
            if (RING.size() >= MAX_RING_EVENTS) {
                RING.pollFirst();
            }
            RING.addLast(line);
        }
        LOGGER.info("[{}] {} | {}", category, key, detail);
    }

    public static void recordTickTiming(
        long totalMicros, long senseMicros, long sweepMicros, long decisionMicros, long commitMicros,
        String activeBehavior, boolean hasInflightPath
    ) {
        recordTickTiming(totalMicros, senseMicros, sweepMicros, 0L, decisionMicros, commitMicros, activeBehavior, hasInflightPath);
    }

    public static void recordTickTiming(
        long totalMicros, long senseMicros, long sweepMicros, long prepMicros, long decisionMicros, long commitMicros,
        String activeBehavior, boolean hasInflightPath
    ) {
        if (totalMicros > maxTickMicros) {
            maxTickMicros = totalMicros;
        }
        if (totalMicros >= 3_000L) {
            slowTickCount++;
            record(
                "SLOW_TICK",
                activeBehavior,
                1_500L,
                String.format(
                    "total=%dus (sense=%d, sweep=%d, prep=%d, decide=%d, commit=%d) inflightPath=%s slowCount=%d max=%dus",
                    totalMicros, senseMicros, sweepMicros, prepMicros, decisionMicros, commitMicros,
                    hasInflightPath, slowTickCount, maxTickMicros
                )
            );
        }
    }

    public static List<String> recentEvents(int limit) {
        synchronized (RING) {
            int n = Math.max(1, Math.min(limit, RING.size()));
            List<String> all = new ArrayList<>(RING);
            return all.isEmpty() ? List.of() : all.subList(Math.max(0, all.size() - n), all.size());
        }
    }

    public static String summaryHeader() {
        synchronized (RING) {
            return String.format("events=%d slowTicks(>=3ms)=%d peakTick=%dus", RING.size(), slowTickCount, maxTickMicros);
        }
    }
}
