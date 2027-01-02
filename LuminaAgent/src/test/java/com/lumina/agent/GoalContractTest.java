package com.lumina.agent;

import com.google.gson.JsonArray;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure unit tests for {@link GoalContractManager} priority ordering, cap enforcement, cancellation,
 * explicit {@code isSpar} detection, and JSON summary output.
 */
class GoalContractTest {

    @Test
    void registerSortsByPriorityDescendingCapsAtFiveAndCancelsCleanly() {
        GoalContractManager mgr = new GoalContractManager();
        for (int i = 1; i <= 7; i++) {
            GoalContractManager.GoalContract g = new GoalContractManager.GoalContract();
            g.id = "goal_" + i;
            g.priority = i * 5;
            g.desc = "task " + i;
            g.maxSec = 60;
            mgr.register(null, g);
        }

        JsonArray summary = mgr.toJsonSummary();
        assertEquals(5, summary.size(), "Active goal contracts must be capped at 5 highest-priority entries");
        assertEquals("goal_7", summary.get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("goal_3", summary.get(4).getAsJsonObject().get("id").getAsString());

        assertTrue(mgr.cancel("goal_7"));
        assertFalse(mgr.cancel("goal_nonexistent"));
        assertEquals(4, mgr.toJsonSummary().size());

        assertTrue(mgr.cancel("*"));
        assertEquals(0, mgr.toJsonSummary().size());
        assertFalse(mgr.cancel("all"));
    }

    @Test
    void sparDetectionSupportsExplicitFlagAndLegacyFallback() {
        GoalContractManager mgr = new GoalContractManager();

        GoalContractManager.GoalContract nonSpar = new GoalContractManager.GoalContract();
        nonSpar.id = "gather_wood";
        nonSpar.desc = "collect 16 logs";
        mgr.register(null, nonSpar);
        assertFalse(mgr.hasActiveSparGoal());

        GoalContractManager.GoalContract explicitSpar = new GoalContractManager.GoalContract();
        explicitSpar.id = "match_42";
        explicitSpar.desc = "friendly bout";
        explicitSpar.isSpar = true;
        mgr.register(null, explicitSpar);
        assertTrue(mgr.hasActiveSparGoal(), "Explicit isSpar=true must activate spar mode");

        mgr.clearAll();
        assertFalse(mgr.hasActiveSparGoal());

        GoalContractManager.GoalContract legacySpar = new GoalContractManager.GoalContract();
        legacySpar.id = "spar_duel";
        legacySpar.desc = "切磋一下";
        mgr.register(null, legacySpar);
        assertTrue(mgr.hasActiveSparGoal(), "Legacy keyword fallback must still work for older prompts");
    }
}
