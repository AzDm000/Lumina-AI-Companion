package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Domain ExecutionSession for Nighttime Homestead Bed Sleep (door-close + vanilla bed interaction + wake-up).
 * Extracted out of {@link AutonomyEngine} with clean pause/cancel lifecycle handling.
 */
public final class SleepSession implements ExecutionSession {

    public interface Host {
        HomesteadManager homesteadOf(AgentPlayer bot);
        void markProgress();
        void navigateWithProgress(
            AgentPlayer bot, MovementExecutor moveExec, NavigationGoal goal,
            boolean sprint, boolean allowPlace, boolean allowMine,
            double returnProb, boolean allowParkour, FallMitigation fallMit, ChannelArbiter arbiter
        );
        void completeProject(AgentPlayer bot, double satiation);
        void abortProject(AgentPlayer bot, String reason, boolean applyCooldown);
    }

    private final Host host;
    private int sleepingTicks = 0;
    private int bedInteractWaitTicks = 0;
    private long lastNightSleepAttemptDay = -1L;
    private boolean completed = false;

    public SleepSession(Host host) {
        this.host = host;
    }

    @Override
    public String sessionName() {
        return "sleep_at_homestead";
    }

    @Override
    public boolean isActive() {
        return sleepingTicks > 0 || bedInteractWaitTicks > 0;
    }

    @Override
    public boolean isCompleted() {
        return completed;
    }

    public boolean canAttemptSleepToday(long dayNumber) {
        return dayNumber != lastNightSleepAttemptDay;
    }

    @Override
    public void onPause() {
        sleepingTicks = 0;
        bedInteractWaitTicks = 0;
    }

    @Override
    public void onCancel(@Nullable AgentPlayer bot) {
        sleepingTicks = 0;
        bedInteractWaitTicks = 0;
        completed = false;
        if (bot != null && bot.isSleeping()) {
            bot.stopSleepInBed(true, true);
        }
    }

    @Override
    public void tick(SessionContext ctx) {
        ServerLevel level = ctx.level();
        AgentPlayer bot = ctx.bot();
        MovementExecutor moveExec = ctx.moveExec();
        FallMitigation fallMit = ctx.fallMit();
        ChannelArbiter arbiter = ctx.arbiter();

        HomesteadManager hm = host.homesteadOf(bot);
        BlockPos bedHead = hm.getOwnedBedHeadPos();
        if (bedHead == null || (level.hasChunkAt(bedHead) && !(level.getBlockState(bedHead).getBlock() instanceof BedBlock))) {
            host.abortProject(bot, "bed_missing", false);
            return;
        }

        if (bot.isSleeping()) {
            sleepingTicks++;
            bedInteractWaitTicks = 0;
            host.markProgress();
            long tod = level.getDayTime() % 24000L;
            boolean morning = !level.isThundering() && (tod < 12500L || tod > 23450L);
            if (morning || sleepingTicks >= 280) {
                bot.stopSleepInBed(true, true);
                lastNightSleepAttemptDay = level.getDayTime() / 24000L;
                sleepingTicks = 0;
                completed = true;
                host.completeProject(bot, 0.65);
            }
            return;
        }

        WorkstationSession ws = bot.getController().getWorkstationSession();
        BlockPos doorPos = hm.hasHomestead() ? findNearbyDoor(level, bedHead, 4) : null;
        if (doorPos != null) {
            BlockState ds = level.getBlockState(doorPos);
            if (ds.getBlock() instanceof DoorBlock db && db.isOpen(ds)
                && bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(doorPos)) <= 14.0) {
                WorkstationSession.Status doorSt = ws.tickDirectUseBlock(
                    level, bot, doorPos, bot.getController().getGaze(), arbiter, "close_cabin_door", 3.6, null
                );
                if (doorSt == WorkstationSession.Status.IN_PROGRESS) {
                    return;
                }
            }
        }

        WorkstationSession.Status bedSt = bot.position().distanceToSqr(Vec3.atBottomCenterOf(bedHead)) <= 12.25
            ? ws.tickDirectUseBlock(
                level, bot, bedHead, bot.getController().getGaze(), arbiter, "sleep_bed", 3.5,
                () -> {
                    if (bot.isSleeping()) {
                        sleepingTicks = 1;
                        bedInteractWaitTicks = 0;
                        completed = false;
                        host.markProgress();
                        AgentTelemetryProbe.record("AUTONOMY", "BED_SLEEP_START", 0L, "bed=" + bedHead.toShortString());
                    }
                }
            )
            : WorkstationSession.Status.NEED_APPROACH;

        if (bedSt == WorkstationSession.Status.NEED_APPROACH) {
            bedInteractWaitTicks = 0;
            host.navigateWithProgress(
                bot, moveExec, NavigationGoal.StandPoint.near(bedHead, 1.8),
                false, true, true, 0.88, true, fallMit, arbiter
            );
            return;
        }
        if (!bot.isSleeping() && ++bedInteractWaitTicks > 28) {
            bedInteractWaitTicks = 0;
            lastNightSleepAttemptDay = level.getDayTime() / 24000L;
            host.abortProject(bot, "cannot_sleep_now", false);
        }
    }

    @Nullable
    private static BlockPos findNearbyDoor(ServerLevel level, BlockPos center, int r) {
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (level.getBlockState(p).getBlock() instanceof DoorBlock) return p;
                }
            }
        }
        return null;
    }
}
