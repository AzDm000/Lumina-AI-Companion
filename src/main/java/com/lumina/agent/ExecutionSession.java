package com.lumina.agent;

import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Unified Lifecycle Contract for Autonomous Execution Sessions (Fishing, Sleep, Tree Harvest, Cave, etc.).
 *
 * <p>Replaces ad-hoc boolean flags and whitelist cleanup inside {@link AutonomyEngine} and
 * {@link AgentController}: the owning engine automatically invokes {@link #onPause()} on priority
 * preemption and {@link #onCancel(AgentPlayer)} on hard stop / project reset.</p>
 */
public interface ExecutionSession {

    record SessionContext(
        ServerLevel level,
        AgentPlayer bot,
        MovementExecutor moveExec,
        FallMitigation fallMit,
        GazeController gaze,
        ChannelArbiter arbiter
    ) {}

    String sessionName();

    boolean isActive();

    void tick(SessionContext ctx);

    /** Called when higher-priority behavior (COMBAT/FLEE/GOTO/FOLLOW/etc.) preempts Autonomy. */
    void onPause();

    /** Called on hard stop or project abort/completion; releases any transient entities/hooks/state. */
    void onCancel(@Nullable AgentPlayer bot);

    boolean isCompleted();
}
