package com.lumina.agent;

import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Shared State Blackboard bridging the slow async LLM Brain (PIANO)
 * and the fast 20Hz Server-side Utility AI & Behavior executor.
 * Holds concurrent multi-goal directives and utility weights simultaneously.
 */
public final class AgentBlackboard {
    public enum HuntMode {
        PASSIVE,        // Never initiates combat, ignores mobs unless forced
        RETALIATE_ONLY, // Attacks entities that hurt Deepseek or explicit targets
        HOSTILES        // Proactively hunts nearby reachable hostile mobs alongside other goals
    }

    public enum PrimaryIntent {
        WANDER_EXPLORE,       // Default autonomous elastic wandering around homeAnchor
        INTERACT_WITH_PLAYER, // Engaged in conversation/company with a specific player
        EXECUTE_TASK          // Focused on an explicit multi-step or farming/block task
    }

    public PrimaryIntent primaryIntent = PrimaryIntent.WANDER_EXPLORE;
    @Nullable public String interactPlayerName = null;
    public long lastInteractMs = 0;
    public long suppressSoftFollowUntilMs = 0;

    // Concurrent multi-goal targets
    @Nullable public String followTargetName = null;
    @Nullable public UUID followTargetUuid = null;
    public double followDistance = 2.8;

    public HuntMode huntMode = HuntMode.RETALIATE_ONLY;
    public final Set<String> huntTypes = Collections.synchronizedSet(new HashSet<>());
    @Nullable public UUID explicitAttackUuid = null;

    @Nullable public BlockPos gotoPos = null;
    public double gotoTolerance = 1.8;
    public String gotoReason = "";

    // Fair blind area search (Hide-and-Seek / Patrol without reading hidden player coords!)
    public boolean searchActive = false;
    @Nullable public BlockPos searchCenter = null;
    public double searchRadius = 24.0;

    // Utility AI tunable weights (modifiable by LLM Brain at runtime)
    public double wSurvival = 1.0;
    public double wCombat = 1.0;
    public double wFollow = 1.0;
    public double wTask = 1.0;

    // Tactical guardrails
    public float retreatHp = 7.0f;
    public float acceptableHpAfterFall = 10.0f; // Minimum HP allowed after an intentional damaging jump-drop
    public boolean ignoreUnreachableFlying = true;
    public boolean autoIronGolemPillar = true;
    public boolean autoBoatCrossing = true;
    public boolean allowHelperBlocks = true;

    // Sparse LLM style knobs (TTL-bounded 2-4s, overridden by local Hard Safety Veto)
    public String llmPosture = "AUTO";        // AUTO / PRESS / KITE / BREAKOUT / FEINT / HOLD
    public double llmRiskTolerance = 0.55;    // [0.2, 0.9]
    public double llmGambleDiscount = 1.0;    // [0.3, 1.0] TransitToll discount for risky backline dive
    public long llmPolicyExpireMs = 0L;

    public double effectiveRiskTolerance() {
        return System.currentTimeMillis() < llmPolicyExpireMs ? llmRiskTolerance : 0.55;
    }

    public double effectiveGambleDiscount() {
        return System.currentTimeMillis() < llmPolicyExpireMs ? llmGambleDiscount : 1.0;
    }

    public synchronized void clearMovementGoals() {
        this.followTargetName = null;
        this.followTargetUuid = null;
        this.gotoPos = null;
        this.explicitAttackUuid = null;
        this.searchActive = false;
        this.primaryIntent = PrimaryIntent.WANDER_EXPLORE;
        this.interactPlayerName = null;
    }
}
