package com.lumina.agent;

import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.Map;

/**
 * 4-Channel Arbitration Bus (MOVE / LOOK / MAINHAND / OFFHAND).
 * Behaviors submit prioritized, lock-bounded intents to only the channels they need,
 * allowing natural concurrent actions (e.g. strafing around cover while eating a golden apple
 * and glancing at the enemy's last known position) without single-winner state hacks.
 */
public final class ChannelArbiter {
    public enum Channel {
        MOVE,
        LOOK,
        MAINHAND,
        OFFHAND
    }

    public static final class Intent {
        public final String owner;
        public final int priority;
        public final int lockTicks;
        public final Runnable action;

        public Intent(String owner, int priority, int lockTicks, Runnable action) {
            this.owner = owner;
            this.priority = priority;
            this.lockTicks = Math.max(0, lockTicks);
            this.action = action;
        }
    }

    private static final class LockState {
        String owner;
        int priority;
        int remainingTicks;
    }

    private final Map<Channel, Intent> pending = new EnumMap<>(Channel.class);
    private final Map<Channel, LockState> locks = new EnumMap<>(Channel.class);

    public void beginTick() {
        pending.clear();
        for (var it = locks.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (--e.getValue().remainingTicks <= 0) {
                it.remove();
            }
        }
    }

    /**
     * Submits an intent for a channel. Respects active commitment locks unless strictly higher priority
     * (by at least +10, or emergency priority >= 90) or submitted by the same lock owner.
     */
    public void submit(Channel channel, int priority, int lockTicks, String owner, Runnable action) {
        if (action == null) return;
        LockState activeLock = locks.get(channel);
        int effectivePriority = priority;
        if (activeLock != null) {
            if (activeLock.owner.equals(owner)) {
                effectivePriority += 6; // slight continuity bonus for current owner
            } else if (priority < 90 && priority < activeLock.priority + 10) {
                return; // Respect active MinLockTicks commitment
            }
        }
        Intent cur = pending.get(channel);
        if (cur == null || effectivePriority > cur.priority) {
            pending.put(channel, new Intent(owner, effectivePriority, lockTicks, action));
        }
    }

    /** Executes winning intents across all 4 channels in deterministic order: LOOK -> OFFHAND -> MAINHAND -> MOVE. */
    public void commit() {
        executeChannel(Channel.LOOK);
        executeChannel(Channel.OFFHAND);
        executeChannel(Channel.MAINHAND);
        executeChannel(Channel.MOVE);
    }

    private void executeChannel(Channel ch) {
        Intent winner = pending.get(ch);
        if (winner == null) return;
        if (winner.lockTicks > 0) {
            LockState ls = locks.computeIfAbsent(ch, k -> new LockState());
            ls.owner = winner.owner;
            ls.priority = winner.priority;
            ls.remainingTicks = Math.max(ls.remainingTicks, winner.lockTicks);
        }
        winner.action.run();
    }

    @Nullable
    public String getOwner(Channel ch) {
        Intent i = pending.get(ch);
        return i != null ? i.owner : null;
    }

    public boolean hasIntent(Channel ch) {
        return pending.containsKey(ch);
    }

    public void reset() {
        pending.clear();
        locks.clear();
    }
}
