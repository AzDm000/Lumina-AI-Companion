package com.lumina.agent;

import net.minecraft.world.InteractionHand;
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
        public final int basePriority;
        public final int effectivePriority;
        public final int lockTicks;
        public final boolean claimsUseItem;
        public final Runnable action;

        public Intent(String owner, int basePriority, int effectivePriority, int lockTicks, boolean claimsUseItem, Runnable action) {
            this.owner = owner;
            this.basePriority = basePriority;
            this.effectivePriority = effectivePriority;
            this.lockTicks = Math.max(0, lockTicks);
            this.claimsUseItem = claimsUseItem;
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
    private final Map<Channel, Integer> executedPriority = new EnumMap<>(Channel.class);
    private final Map<Channel, String> executedOwner = new EnumMap<>(Channel.class);
    private boolean committing = false;
    @Nullable private Channel activeExecutingChannel = null;

    public void beginTick() {
        pending.clear();
        executedPriority.clear();
        executedOwner.clear();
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
        submit(channel, priority, lockTicks, owner, false, action);
    }

    /**
     * Submits an intent for a channel. Respects active commitment locks unless strictly higher priority
     * (by at least +10, or emergency priority >= 90) or submitted by the same lock owner.
     * {@code claimsUseItem} marks a MAINHAND/OFFHAND action that occupies the entity's single USE_ITEM slot.
     */
    public void submit(Channel channel, int priority, int lockTicks, String owner, boolean claimsUseItem, Runnable action) {
        if (action == null) return;
        LockState activeLock = locks.get(channel);
        int effectivePriority = priority;
        if (activeLock != null) {
            if (activeLock.owner.equals(owner)) {
                effectivePriority = priority + 6; // continuity bonus for this tick only; never written back to the lock
            } else if (priority < 90 && priority < activeLock.priority + 10) {
                return; // Respect active MinLockTicks commitment
            }
        }
        Intent cur = pending.get(channel);
        if (cur == null || effectivePriority > cur.effectivePriority) {
            pending.put(channel, new Intent(owner, priority, effectivePriority, lockTicks, claimsUseItem, action));
        }
    }

    /** Executes winning intents across all 4 channels in deterministic order: LOOK -> OFFHAND -> MAINHAND -> MOVE. */
    public void commit() {
        committing = true;
        try {
            resolveUseItemConflict();
            executeChannel(Channel.LOOK);
            executeChannel(Channel.OFFHAND);
            executeChannel(Channel.MAINHAND);
            executeChannel(Channel.MOVE);
            pending.clear();
        } finally {
            committing = false;
        }
    }

    /**
     * True while callbacks are executing inside {@link #commit()}. New intents submitted during this
     * window would be discarded by the trailing pending.clear(), so direct-execution helpers (such as
     * MovementExecutor calls made from legacy behavior callbacks) check this flag.
     */
    public boolean isCommitting() {
        return committing;
    }

    /**
     * Minecraft entities can only use one item at a time. If both hands claim the USE_ITEM slot this tick,
     * keep the higher effective-priority winner and cancel the loser before either action runs.
     */
    private void resolveUseItemConflict() {
        Intent main = pending.get(Channel.MAINHAND);
        Intent off = pending.get(Channel.OFFHAND);
        if (main == null || off == null || !main.claimsUseItem || !off.claimsUseItem) return;
        if (main.effectivePriority >= off.effectivePriority) {
            pending.remove(Channel.OFFHAND);
        } else {
            pending.remove(Channel.MAINHAND);
        }
    }

    private void executeChannel(Channel ch) {
        Intent winner = pending.get(ch);
        if (winner == null) return;
        executedPriority.put(ch, winner.effectivePriority);
        executedOwner.put(ch, winner.owner);
        if (winner.lockTicks > 0) {
            LockState ls = locks.computeIfAbsent(ch, k -> new LockState());
            boolean sameOwner = winner.owner.equals(ls.owner);
            ls.owner = winner.owner;
            ls.priority = winner.basePriority;
            // Never inherit a preempted lower-priority owner's remaining lock duration!
            ls.remainingTicks = sameOwner
                ? Math.max(ls.remainingTicks, winner.lockTicks)
                : winner.lockTicks;
        }
        activeExecutingChannel = ch;
        try {
            winner.action.run();
        } finally {
            activeExecutingChannel = null;
        }
    }

    /** Returns the channel currently executing inside {@link #commit()}, or {@code null} outside commit. */
    @Nullable
    public Channel getActiveExecutingChannel() {
        return activeExecutingChannel;
    }

    /** Runtime channel-gated hotbar selector: only mutates {@code inv.selected} when MAINHAND/OFFHAND owns commit. */
    public boolean selectHotbarSlot(AgentPlayer bot, int slot) {
        if (bot == null || slot < 0 || slot >= 9) return false;
        if (activeExecutingChannel != Channel.MAINHAND && activeExecutingChannel != Channel.OFFHAND) {
            return false;
        }
        bot.getInventory().selected = slot;
        return true;
    }

    /** Runtime channel-gated mainhand swing: only swings when MAINHAND owns commit. */
    public boolean swingMainHand(AgentPlayer bot) {
        if (bot == null || activeExecutingChannel != Channel.MAINHAND) {
            return false;
        }
        bot.swing(InteractionHand.MAIN_HAND, true);
        return true;
    }

    /** Runtime channel-gated movement posture actuator: only mutates sprint/sneak when MOVE owns commit. */
    public boolean applyMovePosture(AgentPlayer bot, boolean sprint, boolean sneak) {
        if (bot == null || activeExecutingChannel != Channel.MOVE) {
            return false;
        }
        bot.setShiftKeyDown(sneak);
        bot.setSprinting(sprint && !sneak && !bot.isUsingItem());
        return true;
    }

    @Nullable
    public String getOwner(Channel ch) {
        Intent i = pending.get(ch);
        return i != null ? i.owner : null;
    }

    public boolean hasIntent(Channel ch) {
        return pending.containsKey(ch);
    }

    /** Effective priority of the currently pending intent on a channel, or Integer.MIN_VALUE. */
    public int getPendingPriority(Channel ch) {
        Intent i = pending.get(ch);
        return i != null ? i.effectivePriority : Integer.MIN_VALUE;
    }

    /**
     * Checks whether a channel is already claimed or executed this tick by a higher-priority
     * (or equal-priority different-owner) intent, preventing direct-mode callbacks from hijacking
     * MOVE/LOOK/MAINHAND/OFFHAND after arbitration.
     */
    public boolean isChannelBlocked(Channel ch, int priority, String owner) {
        LockState activeLock = locks.get(ch);
        if (activeLock != null && !activeLock.owner.equals(owner)
            && priority < 90 && priority < activeLock.priority + 10) {
            return true;
        }
        int pendPrio = getPendingPriority(ch);
        String pendOwner = getOwner(ch);
        if (pendOwner != null && !pendOwner.equals(owner) && pendPrio >= priority) {
            return true;
        }
        int execPrio = executedPriority.getOrDefault(ch, Integer.MIN_VALUE);
        String execOwner = executedOwner.get(ch);
        if (execOwner != null && !execOwner.equals(owner) && execPrio >= priority) {
            return true;
        }
        return false;
    }

    public void reset() {
        pending.clear();
        locks.clear();
        executedPriority.clear();
        executedOwner.clear();
    }
}
