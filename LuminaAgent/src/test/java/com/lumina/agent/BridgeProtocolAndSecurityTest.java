package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Security, wire-protocol, malformed-JSON/NaN fuzz, and atomic persistence invariants for BridgeServer & AtomicJsonStore.
 */
class BridgeProtocolAndSecurityTest {

    @Test
    void urgentBypassMatchesExactWireCommandNames() {
        assertTrue(BridgeServer.isUrgentCommand("update_blackboard"),
            "Wire command update_blackboard MUST bypass heavy budgeted lane");
        assertTrue(BridgeServer.isUrgentCommand("cancel_goal"),
            "Wire command cancel_goal MUST bypass heavy budgeted lane");
        assertTrue(BridgeServer.isUrgentCommand("stop"));
        assertTrue(BridgeServer.isUrgentCommand("tactical_intent"));
        assertFalse(BridgeServer.isUrgentCommand("find_blocks"));
        assertFalse(BridgeServer.isUrgentCommand("goto"));
        assertEquals(0.0, BridgeServer.commandBudgetCost("update_blackboard"), 1e-6);
        assertEquals(0.0, BridgeServer.commandBudgetCost("cancel_goal"), 1e-6);
        assertEquals(1.0, BridgeServer.commandBudgetCost("find_blocks"), 1e-6);
    }

    @Test
    void safeJsonAccessorsRejectNullObjectsArraysAndNaNWithoutThrowing() {
        JsonObject bad = new JsonObject();
        bad.add("dNull", JsonNull.INSTANCE);
        bad.add("dObj", new JsonObject());
        bad.add("dArr", new JsonArray());
        bad.addProperty("dNan", "NaN");
        bad.addProperty("dInf", "Infinity");
        bad.addProperty("dBadStr", "not_a_number");
        bad.addProperty("dValid", 3.5);
        bad.add("bObj", new JsonObject());
        bad.addProperty("bTrue", true);

        assertEquals(1.8, BridgeServer.getFiniteDouble(bad, "dNull", 1.8), 1e-6);
        assertEquals(1.8, BridgeServer.getFiniteDouble(bad, "dObj", 1.8), 1e-6);
        assertEquals(1.8, BridgeServer.getFiniteDouble(bad, "dArr", 1.8), 1e-6);
        assertEquals(1.8, BridgeServer.getFiniteDouble(bad, "dNan", 1.8), 1e-6);
        assertEquals(1.8, BridgeServer.getFiniteDouble(bad, "dInf", 1.8), 1e-6);
        assertEquals(1.8, BridgeServer.getFiniteDouble(bad, "dBadStr", 1.8), 1e-6);
        assertEquals(3.5, BridgeServer.getFiniteDouble(bad, "dValid", 1.8), 1e-6);
        assertFalse(BridgeServer.getBool(bad, "bObj", false));
        assertTrue(BridgeServer.getBool(bad, "bTrue", false));

        // validateAndApplyDirective with malformed minDist/maxDist/guardYaw must never throw or NaN-poison
        CompanionDirector cd = new CompanionDirector();
        AgentBlackboard bb = new AgentBlackboard();
        JsonObject dirMsg = new JsonObject();
        dirMsg.add("minDist", JsonNull.INSTANCE);
        dirMsg.addProperty("maxDist", "NaN");
        dirMsg.add("guardYaw", new JsonArray());
        List<String> errs = BridgeServer.validateAndApplyDirective(cd, bb, dirMsg);
        assertTrue(errs.isEmpty());
        assertTrue(Double.isFinite(cd.orbitMinDist) && cd.orbitMinDist >= 1.8);
        assertTrue(Double.isFinite(cd.orbitMaxDist) && cd.orbitMaxDist > cd.orbitMinDist);
        assertTrue(Float.isFinite(cd.guardSectorYaw));

        // parsePredicate with non-primitive fields must stay finite and non-throwing
        JsonObject pred = new JsonObject();
        pred.addProperty("type", "ITEM_COUNT");
        pred.add("radius", new JsonObject());
        pred.addProperty("value", "NaN");
        pred.add("minValue", JsonNull.INSTANCE);
        var parsed = BridgeServer.parsePredicate(pred);
        assertTrue(Double.isFinite(parsed.radius) && Double.isFinite(parsed.value) && Double.isFinite(parsed.minValue));
    }

    @Test
    void adminCommandAllowlistBlocksMassSelectorsAndDangerousSubcommands() {
        List<String> allowed = AgentConfig.DEFAULT_ALLOWED_ADMIN_COMMANDS;
        assertTrue(BridgeServer.isAllowedAdminCommand("weather clear", allowed));
        assertTrue(BridgeServer.isAllowedAdminCommand("/time set day", allowed));
        assertTrue(BridgeServer.isAllowedAdminCommand("tp Deepseek 10 64 20", allowed));

        assertFalse(BridgeServer.isAllowedAdminCommand("execute run kill @a", allowed));
        assertFalse(BridgeServer.isAllowedAdminCommand("tp @a 0 100 0", allowed),
            "Mass @a selector must be blocked even under allowlisted root");
        assertFalse(BridgeServer.isAllowedAdminCommand("clear @e", allowed),
            "Mass @e selector must be blocked");
        assertFalse(BridgeServer.isAllowedAdminCommand("summon command_block_minecart", allowed),
            "Dangerous command_block entities must be blocked");
        assertFalse(BridgeServer.isAllowedAdminCommand("mv delete world", allowed),
            "Destructive mv delete subcommand must be blocked");
    }

    @Test
    void adminTurnGrantSupportsMultiOpTurnWithHardQuotaAndExpiry() {
        long future = System.currentTimeMillis() + 10_000L;
        BridgeServer.registerAdminTurnForTest("turn-multi-1", future, 2);
        assertTrue(BridgeServer.consumeOrValidateAdminTurn("turn-multi-1"), "1st op in admin turn should succeed");
        assertTrue(BridgeServer.consumeOrValidateAdminTurn("turn-multi-1"), "2nd op in same admin turn should succeed");
        assertFalse(BridgeServer.consumeOrValidateAdminTurn("turn-multi-1"), "3rd op exceeding quota must fail");

        BridgeServer.registerAdminTurnForTest("turn-expired", System.currentTimeMillis() - 1000L, 4);
        assertFalse(BridgeServer.consumeOrValidateAdminTurn("turn-expired"), "Expired turn grant must fail");
    }

    @Test
    void atomicJsonStorePersistsWithoutLeavingTempFiles() throws Exception {
        Path tmpDir = Files.createTempDirectory("lumina_atomic_store_");
        try {
            Path target = tmpDir.resolve("state.json");
            AtomicJsonStore.writeSync(target, "{\"v\":1}", "state.json");
            assertEquals("{\"v\":1}", Files.readString(target));
            AtomicJsonStore.writeSync(target, "{\"v\":2}", "state.json");
            assertEquals("{\"v\":2}", Files.readString(target));
            try (var stream = Files.list(tmpDir)) {
                assertEquals(0, stream.filter(p -> p.getFileName().toString().endsWith(".tmp")).count(),
                    "AtomicJsonStore must leave zero stray .tmp files");
            }
        } finally {
            Files.deleteIfExists(tmpDir.resolve("state.json"));
            Files.deleteIfExists(tmpDir);
        }
    }
}
