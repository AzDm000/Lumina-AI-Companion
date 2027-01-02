package com.lumina.agent.bridge;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure security, epoch-fencing, command-budget classification, and least-privilege admin-command
 * validation guard for the S1 <-> S2 bridge protocol.
 */
public final class BridgeAuthGuard {

    public static final int MAX_ADMIN_OPS_PER_TURN = 4;
    public static final long ADMIN_TURN_TTL_MS = 35_000L;
    public static final double MAX_HEAVY_COST_PER_TICK = 1.0;
    public static final long TICK_COMMAND_BUDGET_NS = 5_000_000L; // 5ms soft budget per 50ms tick

    private record AdminTurnGrant(long expiresAtMs, AtomicInteger remainingOps) {}

    private static final Map<String, AdminTurnGrant> VALID_ADMIN_TURNS = new ConcurrentHashMap<>();

    private static final Set<String> EPOCH_FENCED_COMMANDS = Set.of(
        "goto", "follow", "attack", "tactical_intent", "break_block", "place_block",
        "interact_block", "use_item", "pillar_up", "ride_entity", "dismount",
        "drop_item", "pursue_project", "set_directive", "travel_dimension",
        "update_blackboard", "register_goal", "relocate_homestead", "set_gamemode", "run_command"
    );

    /** High-priority lightweight lane: NEVER delayed behind heavy scans (find_blocks / scan_surface / goto). */
    private static final Set<String> URGENT_BYPASS_COMMANDS = Set.of(
        "stop", "tactical_intent", "say", "get_state", "update_blackboard",
        "set_directive", "cancel_goal", "dismount", "set_gamemode"
    );

    /** Heavy spatial/pathfinding/command operations capped to at most 1 per server tick (cost = 1.0). */
    private static final Set<String> HEAVY_COST_COMMANDS = Set.of(
        "find_blocks", "scan_surface", "goto", "relocate_homestead", "run_command"
    );

    private BridgeAuthGuard() {}

    public static boolean isUrgentCommand(@Nullable String type) {
        return type != null && URGENT_BYPASS_COMMANDS.contains(type);
    }

    public static double commandBudgetCost(@Nullable String type) {
        if (type == null) return 0.35;
        if (URGENT_BYPASS_COMMANDS.contains(type)) return 0.0;
        return HEAVY_COST_COMMANDS.contains(type) ? 1.0 : 0.35;
    }

    /**
     * Unified cost-time tick drain predicate: guarantees forward progress on at least 1 budgeted command
     * per tick, then continues only while cumulative cost < maxCostPerTick AND wall-clock < maxBudgetNs.
     */
    public static boolean shouldContinueHeavyDrain(double usedCost, long elapsedNs, double maxCostPerTick, long maxBudgetNs) {
        if (usedCost <= 0.0) return true;
        return usedCost < maxCostPerTick && elapsedNs < maxBudgetNs;
    }

    public static boolean isCommandEpochValid(String type, @Nullable Long reqEpoch, long currentEpoch) {
        if (!EPOCH_FENCED_COMMANDS.contains(type) || reqEpoch == null) {
            return true;
        }
        return reqEpoch == currentEpoch;
    }

    public static String issueAdminTurn() {
        pruneExpiredAdminTurns();
        String turnId = UUID.randomUUID().toString();
        VALID_ADMIN_TURNS.put(turnId, new AdminTurnGrant(
            System.currentTimeMillis() + ADMIN_TURN_TTL_MS,
            new AtomicInteger(MAX_ADMIN_OPS_PER_TURN)
        ));
        return turnId;
    }

    public static void registerAdminTurn(String turnId, long expiresAtMs, int maxOps) {
        VALID_ADMIN_TURNS.put(turnId, new AdminTurnGrant(expiresAtMs, new AtomicInteger(maxOps)));
    }

    public static boolean consumeOrValidateAdminTurn(@Nullable String turnId) {
        if (turnId == null || turnId.isBlank()) return false;
        AdminTurnGrant grant = VALID_ADMIN_TURNS.get(turnId);
        if (grant == null) return false;
        if (System.currentTimeMillis() > grant.expiresAtMs()) {
            VALID_ADMIN_TURNS.remove(turnId, grant);
            return false;
        }
        int rem = grant.remainingOps().decrementAndGet();
        if (rem <= 0) {
            VALID_ADMIN_TURNS.remove(turnId, grant);
        }
        return rem >= 0;
    }

    public static void pruneExpiredAdminTurns() {
        long now = System.currentTimeMillis();
        VALID_ADMIN_TURNS.entrySet().removeIf(e -> e.getValue().expiresAtMs() < now);
    }

    /**
     * Least-privilege admin command allowlist validator:
     * Strips leading '/' and optional 'minecraft:' namespace, rejects control chars & command-chaining roots
     * ('execute'/'function'), blocks mass selectors (@a/@e/@r) & dangerous entities/subcommands,
     * and requires an exact root match against {@code allowedRoots}.
     */
    public static boolean isAllowedAdminCommand(@Nullable String rawCmd, @Nullable Collection<String> allowedRoots) {
        if (rawCmd == null || allowedRoots == null || allowedRoots.isEmpty()) return false;
        String trimmed = rawCmd.trim();
        if (trimmed.startsWith("/")) trimmed = trimmed.substring(1).trim();
        if (trimmed.isEmpty()) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        int sp = trimmed.indexOf(' ');
        String root = (sp >= 0 ? lower.substring(0, sp) : lower);
        if (root.startsWith("minecraft:")) {
            root = root.substring("minecraft:".length());
        }
        if (root.isEmpty() || "execute".equals(root) || "function".equals(root)) return false;
        if (lower.contains("@a") || lower.contains("@e") || lower.contains("@r")) return false;
        if (lower.contains("command_block") || lower.contains("tnt_minecart")) return false;
        if ("mv".equals(root) && (lower.contains(" delete") || lower.contains(" remove") || lower.contains(" regen"))) {
            return false;
        }
        for (String allowed : allowedRoots) {
            if (allowed != null && root.equals(allowed.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
