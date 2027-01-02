package com.lumina.agent.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;

/**
 * Pure, exception-safe Gson accessors and bounded NDJSON framing utilities for the S1 <-> S2 TCP bridge.
 * Rejects non-primitive JSON values (JsonNull/JsonObject/JsonArray) and non-finite doubles (NaN/Infinity)
 * without throwing unchecked exceptions.
 */
public final class BridgeJson {

    public static final int MAX_LINE_CHARS = 65_536;

    private BridgeJson() {}

    /** Bounded NDJSON line reader preventing unbounded memory growth from malformed/missing-newline streams. */
    public static @Nullable String readBoundedLine(BufferedReader in, int maxChars) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            if (sb.length() >= maxChars) {
                throw new IOException("Bridge line exceeded max length (" + maxChars + " chars)");
            }
            sb.append((char) ch);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /** Safely parses an NDJSON frame line; returns {@code null} for blank/non-object/malformed JSON. */
    public static @Nullable JsonObject parseBridgeFrame(@Nullable String line) {
        if (line == null || line.isBlank()) return null;
        try {
            var parsed = JsonParser.parseString(line);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static String getStr(@Nullable JsonObject obj, String key, String def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsString();
        } catch (Exception e) {
            return def;
        }
    }

    public static int getInt(@Nullable JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    public static long getLong(@Nullable JsonObject obj, String key, long def) {
        Long v = getLongOrNull(obj, key);
        return v != null ? v : def;
    }

    public static @Nullable Long getLongOrNull(@Nullable JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsLong();
        } catch (Exception e) {
            return null;
        }
    }

    public static double getFiniteDouble(@Nullable JsonObject obj, String key, double def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            double v = el.getAsDouble();
            return Double.isFinite(v) ? v : def;
        } catch (Exception e) {
            return def;
        }
    }

    public static boolean getBool(@Nullable JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key)) return def;
        var el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }

    public static double clampWeight(double v) {
        if (!Double.isFinite(v)) return 1.0;
        return Math.max(0.0, Math.min(3.0, v));
    }

    public static String coarseDirectionSector(double dx, double dz) {
        if (Math.hypot(dx, dz) < 1.0) return "NEAR";
        // MC coordinates: -Z = N, +X = E, +Z = S, -X = W
        double deg = Math.toDegrees(Math.atan2(dx, -dz));
        if (deg < 0) deg += 360.0;
        String[] sectors = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return sectors[(int) Math.round(deg / 45.0) % 8];
    }
}
