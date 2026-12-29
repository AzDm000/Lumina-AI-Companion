package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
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
        WANDER_EXPLORE,       // Default autonomous wandering biased by the home gravity field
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
    public boolean allowVerticalCombatPillar = true;
    public boolean autoBoatCrossing = true;
    public boolean allowHelperBlocks = true;

    // Sparse LLM style knobs / Continuous TacticalIntent (TTL-bounded 2-5s, overridden by local Hard Safety Veto)
    public String llmPosture = "AUTO";        // AUTO / PRESS / KITE / BREAKOUT / FEINT / HOLD
    public double llmRiskTolerance = 0.55;    // [0.2, 0.9]
    public double llmGambleDiscount = 1.0;    // [0.3, 1.0] TransitToll discount for risky backline dive
    public double llmAnchorDx = 0.0;          // Relative spatial anchor offset X (debug / legacy)
    public double llmAnchorDz = 0.0;          // Relative spatial anchor offset Z (debug / legacy)
    /** Frozen world-space anchor received from the Brain; null when no anchor is active. */
    @Nullable public Vec3 llmAnchorWorldPos = null;
    public double llmAnchorWeight = 0.0;      // [0.0, 1.5]
    public double llmAggression = 0.5;        // [0.0, 1.0] smooth modulation for offensive stance utility
    public double llmSpacingBias = 0.0;       // [-2.0, +4.0] shift to desired engagement distance
    public double llmCoverBias = 0.0;         // [0.0, 1.0] extra weight on LOS cover sectors
    public long llmPolicyStartMs = 0L;
    public long llmPolicyExpireMs = 0L;

    /** Linear decay factor in [0, 1] as TTL expires (1.0 during first 60%, decays smoothly to 0.0 at expiry). */
    public double llmIntentStrength() {
        long now = System.currentTimeMillis();
        if (now >= llmPolicyExpireMs || llmPolicyExpireMs <= llmPolicyStartMs) return 0.0;
        double dur = llmPolicyExpireMs - llmPolicyStartMs;
        double rem = llmPolicyExpireMs - now;
        double ratio = rem / dur;
        return ratio >= 0.4 ? 1.0 : Math.max(0.0, ratio / 0.4);
    }

    public String effectivePosture() {
        return llmIntentStrength() > 0.15 ? llmPosture : "AUTO";
    }

    public double effectiveRiskTolerance() {
        double s = llmIntentStrength();
        return 0.55 + (llmRiskTolerance - 0.55) * s;
    }

    public double effectiveGambleDiscount() {
        double s = llmIntentStrength();
        return 1.0 + (llmGambleDiscount - 1.0) * s;
    }

    public double effectiveAggression() {
        double s = llmIntentStrength();
        return 0.5 + (llmAggression - 0.5) * s;
    }

    public double effectiveSpacingBias() {
        return llmSpacingBias * llmIntentStrength();
    }

    public double effectiveCoverBias() {
        return llmCoverBias * llmIntentStrength();
    }

    public double effectiveAnchorWeight() {
        return llmAnchorWeight * llmIntentStrength();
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
