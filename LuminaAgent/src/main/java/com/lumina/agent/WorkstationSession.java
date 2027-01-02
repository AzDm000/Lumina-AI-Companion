package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Unified Vanilla Workstation & Container Interaction Session (100% Player-Symmetric).
 *
 * <p>Eliminates all "ghost container" / through-wall / 0-tick silent BlockEntity edits across:
 * Chests, Barrels, Furnaces, Smokers, Crafting Tables, Beds, Doors, and future Anvils / Enchanting Tables.
 *
 * <p>Every interaction enforces the exact vanilla player lifecycle:
 * <ol>
 *   <li><b>Strict Unobstructed Sightline</b> ({@link #raycastBlockHit}): {@code level.clip(OUTLINE)} must
 *       physically strike {@code targetPos} itself — never interacts through walls!</li>
 *   <li><b>4-Channel Arbitration & Gaze Alignment</b>: halts movement, clears sneak (so {@code useItemOn}
 *       never accidentally places a held block onto a chest), turns smoothly via {@link GazeController},
 *       and waits for {@code isLookAligned <= 24 deg}.</li>
 *   <li><b>Vanilla {@code useItemOn} Open</b>: opens the real {@link net.minecraft.world.inventory.AbstractContainerMenu}
 *       so nearby players see the chest/barrel lid swing open and hear real open sounds.</li>
 *   <li><b>Realistic Human GUI Dwell & Safe Close</b>: holds the menu open for {@code 10..28} ticks while
 *       executing the transfer/craft action, immediately closing on damage/combat via {@link #cancelIfOpen},
 *       and finishing cleanly with {@code bot.closeContainer()} (real lid-close animation & sound).</li>
 * </ol></p>
 */
public final class WorkstationSession {

    /**
     * Exact Vanilla Minecraft 1.21.4 Exclusive Screen Modal (1-of-3 Mutex):
     * - {@link #WORLD}: No GUI open (locomotion, combat, mining, hotbar 0..8, F-key offhand, Q-drop).
     * - {@link #PLAYER_INVENTORY}: E-key inventory screen (0..35 swaps, armor/offhand, 2x2 craft, drop).
     * - {@link #CONTAINER_MENU}: Block workstation/container screen (Chest/Barrel/Furnace/Crafting/Anvil/etc.),
     *   which is strictly mutually exclusive with E-key while INHERITING 0..35 player-inventory swaps & drops!
     */
    public enum ScreenMode {
        WORLD,
        PLAYER_INVENTORY,
        CONTAINER_MENU
    }

    public enum Status {
        /** Too far or obstructed by a wall/door -> caller should navigate into unobstructed line of sight. */
        NEED_APPROACH,
        /** Aiming, clicking useItemOn, or dwelling inside the open vanilla workstation UI. */
        IN_PROGRESS,
        /** Action completed and vanilla container closed cleanly (or one-shot block interaction succeeded). */
        COMPLETED,
        /** Vanilla open refused (e.g. chest blocked above, claim denied, block vanished) or action failed. */
        FAILED
    }

    private enum Phase {
        IDLE,
        AIMING,
        OPEN_DWELL
    }

    /** Unified KLM-GOMS Human GUI Motor-Time Law: T(n) = T_open (6t) + tau_slot (3t) * n + T_close (4t). */
    public static final int KLM_OPEN_TICKS = 6;
    public static final int KLM_PER_OP_TICKS = 3;
    public static final int KLM_CLOSE_TICKS = 4;

    private ScreenMode screenMode = ScreenMode.WORLD;
    private boolean leasedThisTick = false;
    private String leaseOwner = "";
    private Phase phase = Phase.IDLE;
    @Nullable private BlockPos activePos = null;
    private String activeOwner = "";
    private int aimTimeoutTicks = 0;
    private int totalDwellTicks = 12;
    private int dwellTicksRemaining = 0;
    private boolean actionExecuted = false;
    private boolean actionResult = false;
    private boolean openClicked = false;
    // Per-slot paced container transfer state (eliminates 1-tick bulk container vacuuming!)
    private int openElapsedTicks = 0;
    private int pacedOpsExecuted = 0;
    private int nextOpTick = KLM_OPEN_TICKS;
    private int closeCountdownTicks = -1;

    public ScreenMode getScreenMode() {
        return screenMode;
    }

    /** True if any container/workstation screen session is currently aiming or open. */
    public boolean isActive() {
        return screenMode == ScreenMode.CONTAINER_MENU || phase != Phase.IDLE;
    }

    /** Called at the start of every 20Hz AgentController tick before any behavior or planner runs. */
    public void beginTick() {
        leasedThisTick = false;
    }

    /**
     * Attempts to acquire or renew the exclusive {@link ScreenMode#PLAYER_INVENTORY} (E-key) modal lease.
     * Returns {@code false} if a {@link ScreenMode#CONTAINER_MENU} is currently open (strict mutual exclusion!).
     */
    public boolean tryRenewPlayerInventoryLease(String owner) {
        if (screenMode == ScreenMode.CONTAINER_MENU || phase != Phase.IDLE) {
            return false;
        }
        screenMode = ScreenMode.PLAYER_INVENTORY;
        leasedThisTick = true;
        leaseOwner = owner != null ? owner : "player_inventory";
        return true;
    }

    /** Explicitly releases the {@link ScreenMode#PLAYER_INVENTORY} lease back to {@link ScreenMode#WORLD}. */
    public void releasePlayerInventoryLease() {
        if (screenMode == ScreenMode.PLAYER_INVENTORY) {
            screenMode = ScreenMode.WORLD;
            leasedThisTick = false;
            leaseOwner = "";
        }
    }

    /**
     * End-of-tick zero-whitelist lease reconciler (mirrors ChannelArbiter preemption):
     * If ANY screen modal is open at tick end and no winning behavior renewed its lease this tick
     * (e.g., COMBAT, FLEE, EAT, or task completion preempted it), automatically closes the screen
     * cleanly back to {@link ScreenMode#WORLD}!
     */
    public boolean reconcileEndOfTick(@Nullable AgentPlayer bot, @Nullable LoadoutPrepPlanner loadoutPrep) {
        if (screenMode == ScreenMode.WORLD && phase == Phase.IDLE) {
            return false;
        }
        if (leasedThisTick) {
            return false;
        }
        if (screenMode == ScreenMode.CONTAINER_MENU || phase != Phase.IDLE) {
            cancelIfOpen(bot);
            return true;
        }
        if (screenMode == ScreenMode.PLAYER_INVENTORY) {
            if (loadoutPrep != null) {
                loadoutPrep.cancelGuiIfHit();
            }
            screenMode = ScreenMode.WORLD;
            leaseOwner = "";
            return true;
        }
        return false;
    }

    /** Pure-logic package-private helper for unit testing CONTAINER_MENU lease acquisition without a live level. */
    boolean tryAcquireContainerLeaseForTest(String owner) {
        if (screenMode == ScreenMode.PLAYER_INVENTORY) return false;
        screenMode = ScreenMode.CONTAINER_MENU;
        leasedThisTick = true;
        leaseOwner = owner != null ? owner : "container";
        return true;
    }

    @Nullable
    public BlockPos getActivePos() {
        return activePos;
    }

    /** Unified KLM-GOMS GUI duration law: T(n) = T_open (6t) + tau_slot (3t) * n + T_close (4t). */
    public static int computeKlmGuiTicks(int operationCount) {
        return KLM_OPEN_TICKS + Math.max(0, operationCount) * KLM_PER_OP_TICKS + KLM_CLOSE_TICKS;
    }

    /** Realistic human workstation UI dwell duration in ticks (10..28 ticks for single-action workstations). */
    public static int computeDwellTicks(int estimatedOps) {
        return Math.max(10, Math.min(28, computeKlmGuiTicks(estimatedOps)));
    }

    /** Number of paced slot operations executed so far in the current open session (0 on first beat). */
    public int getPacedOpsExecuted() {
        return pacedOpsExecuted;
    }

    @Nullable private Runnable pendingCancelFinishCallback = null;
    @Nullable private BlockPos directUseCompletedPos = null;
    private String directUseCompletedOwner = "";

    /** Safely closes any open vanilla container menu (triggering real lid-close animation & sound) and resets state. */
    public void cancelIfOpen(AgentPlayer bot) {
        if (pendingCancelFinishCallback != null && phase == Phase.OPEN_DWELL && pacedOpsExecuted > 0) {
            Runnable cb = pendingCancelFinishCallback;
            pendingCancelFinishCallback = null;
            try { cb.run(); } catch (Exception ignored) {}
        }
        if (bot != null && bot.containerMenu != bot.inventoryMenu) {
            bot.closeContainer();
        }
        resetState();
    }

    private void resetState() {
        if (screenMode == ScreenMode.CONTAINER_MENU) {
            screenMode = ScreenMode.WORLD;
            leaseOwner = "";
            leasedThisTick = false;
        }
        phase = Phase.IDLE;
        activePos = null;
        activeOwner = "";
        pendingCancelFinishCallback = null;
        aimTimeoutTicks = 0;
        totalDwellTicks = 12;
        dwellTicksRemaining = 0;
        actionExecuted = false;
        actionResult = false;
        openClicked = false;
        openElapsedTicks = 0;
        pacedOpsExecuted = 0;
        nextOpTick = KLM_OPEN_TICKS;
        closeCountdownTicks = -1;
    }

    /** Dynamic standing eye height bound to MovementPhysics (matches compact 0.9m AgentPlayer hitbox, default 0.75m). */
    public static double standingEyeHeight() {
        return MovementPhysics.entityEyeHeight();
    }

    /**
     * Zero-copy virtual BlockGetter overlay treating {@code virtualSolid} positions as solid full-cube occluders
     * for hypothetical non-occlusion raycasting without mutating the live world.
     */
    public static final class VirtualSolidBlockView implements BlockGetter {
        private final BlockGetter delegate;
        private final Set<BlockPos> virtualSolid;
        private final BlockState solidState;

        public VirtualSolidBlockView(BlockGetter delegate, Set<BlockPos> virtualSolid, BlockState solidState) {
            this.delegate = delegate;
            this.virtualSolid = virtualSolid;
            this.solidState = solidState;
        }

        @Override
        @Nullable
        public BlockEntity getBlockEntity(BlockPos pos) {
            return virtualSolid.contains(pos) ? null : delegate.getBlockEntity(pos);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return virtualSolid.contains(pos) ? solidState : delegate.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return virtualSolid.contains(pos) ? Fluids.EMPTY.defaultFluidState() : delegate.getFluidState(pos);
        }

        @Override
        public int getHeight() {
            return delegate.getHeight();
        }

        @Override
        public int getMinY() {
            return delegate.getMinY();
        }
    }

    /**
     * Single Physical Source of Truth for zero-through-wall interaction sightline:
     * casts vanilla {@link ClipContext.Block#OUTLINE} rays from {@code eye} onto center + 6 inset faces of
     * {@code targetPos}, optionally overlaying {@code virtualSolid} blocks for hypothetical placement simulation.
     */
    @Nullable
    public static BlockHitResult raycastBlockHitFromEye(
        BlockGetter level,
        Vec3 eye,
        BlockPos targetPos,
        double maxReach,
        @Nullable Set<BlockPos> virtualSolid,
        CollisionContext collisionContext
    ) {
        if (level == null || eye == null || targetPos == null) return null;
        Vec3 center = Vec3.atCenterOf(targetPos);
        if (eye.distanceToSqr(center) > (maxReach + 0.85) * (maxReach + 0.85)) return null;

        BlockGetter view = (virtualSolid != null && !virtualSolid.isEmpty())
            ? new VirtualSolidBlockView(level, virtualSolid, Blocks.COBBLESTONE.defaultBlockState())
            : level;

        // Candidate points on target block: center + 6 face surfaces slightly inset so ray ends inside targetPos
        Vec3[] probes = {
            center,
            center.add(0.0, 0.45, 0.0),
            center.add(0.0, -0.45, 0.0),
            center.add(0.45, 0.0, 0.0),
            center.add(-0.45, 0.0, 0.0),
            center.add(0.0, 0.0, 0.45),
            center.add(0.0, 0.0, -0.45)
        };

        BlockHitResult bestHit = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        double maxReachSq = maxReach * maxReach;

        for (Vec3 pt : probes) {
            double dSq = eye.distanceToSqr(pt);
            if (dSq > maxReachSq) continue;
            Vec3 dir = pt.subtract(eye);
            double len = dir.length();
            if (len < 1e-4) continue;
            Vec3 end = eye.add(dir.scale((len + 0.35) / len));
            BlockHitResult hit = view.clip(new ClipContext(
                eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, collisionContext
            ));
            if (hit.getType() == HitResult.Type.BLOCK
                && hit.getBlockPos().equals(targetPos)
                && eye.distanceToSqr(hit.getLocation()) <= maxReachSq) {
                double hitDistSq = eye.distanceToSqr(hit.getLocation());
                if (hitDistSq < bestDistSq) {
                    bestDistSq = hitDistSq;
                    bestHit = hit;
                }
            }
        }
        return bestHit;
    }

    /** Convenience overload using the unified standing eye height ({@code standPos.y + MovementPhysics.entityEyeHeight()}). */
    @Nullable
    public static BlockHitResult raycastBlockHitFromStand(
        BlockGetter level,
        BlockPos standPos,
        BlockPos targetPos,
        double maxReach,
        @Nullable Set<BlockPos> virtualSolid
    ) {
        if (standPos == null) return null;
        Vec3 eye = Vec3.atBottomCenterOf(standPos).add(0.0, standingEyeHeight(), 0.0);
        return raycastBlockHitFromEye(level, eye, targetPos, maxReach, virtualSolid, CollisionContext.empty());
    }

    /**
     * Identifies the first occluding block intercepting the center sightline from {@code eye} to {@code targetPos}
     * (used to diagnose foreign blocking blocks when {@link #raycastBlockHitFromEye} returns {@code null}).
     */
    @Nullable
    public static BlockHitResult firstOccludingHitFromEye(
        BlockGetter level, Vec3 eye, BlockPos targetPos, double maxReach
    ) {
        if (level == null || eye == null || targetPos == null) return null;
        Vec3 center = Vec3.atCenterOf(targetPos);
        if (eye.distanceToSqr(center) > (maxReach + 1.5) * (maxReach + 1.5)) return null;
        BlockHitResult hit = level.clip(new ClipContext(
            eye, center, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, CollisionContext.empty()
        ));
        if (hit.getType() == HitResult.Type.BLOCK && !hit.getBlockPos().equals(targetPos)) {
            return hit;
        }
        return null;
    }

    /**
     * Strict zero-through-wall raycast from {@code bot.getEyePosition()} onto exposed faces of {@code targetPos}.
     * Delegates directly to the unified {@link #raycastBlockHitFromEye} physics model.
     */
    @Nullable
    public static BlockHitResult raycastBlockHit(ServerLevel level, AgentPlayer bot, BlockPos targetPos, double maxReach) {
        if (level == null || bot == null || targetPos == null) return null;
        return raycastBlockHitFromEye(level, bot.getEyePosition(), targetPos, maxReach, null, CollisionContext.of(bot));
    }

    /**
     * Drives a full vanilla Menu/Container workstation session (Chest, Barrel, Furnace, Smoker, Crafting Table, Anvil...):
     * 1. Checks unobstructed sightline ({@link #raycastBlockHit}); returns {@link Status#NEED_APPROACH} if occluded/far.
     * 2. Turns gaze onto the exposed face and opens the real vanilla menu via {@code bot.gameMode.useItemOn}.
     * 3. Holds the container open for {@code dwellTicks}, executes {@code onMenuOpenAction} at midpoint while
     *    the vanilla menu is genuinely open, and closes cleanly with {@code bot.closeContainer()}.
     */
    public Status tickMenuInteraction(
        ServerLevel level,
        AgentPlayer bot,
        BlockPos targetPos,
        GazeController gaze,
        ChannelArbiter arbiter,
        String owner,
        int dwellTicks,
        BooleanSupplier onMenuOpenAction
    ) {
        if (targetPos == null || bot.isDeadOrDying()) {
            cancelIfOpen(bot);
            return Status.FAILED;
        }
        if (bot.hurtTime > 0 || bot.getController().isInTightMeleeCrisis()) {
            cancelIfOpen(bot);
            return Status.FAILED;
        }
        // Strict ScreenMode mutual exclusion: wait cleanly while E-key PLAYER_INVENTORY finishes its batch!
        if (screenMode == ScreenMode.PLAYER_INVENTORY) {
            return Status.IN_PROGRESS;
        }

        // If switching targets mid-session, cleanly close the previous container first
        if (activePos != null && (!activePos.equals(targetPos) || !activeOwner.equals(owner))) {
            cancelIfOpen(bot);
        }

        BlockHitResult hit = raycastBlockHit(level, bot, targetPos, MovementPhysics.INTERACT_REACH);
        if (hit == null) {
            if (phase == Phase.OPEN_DWELL) {
                cancelIfOpen(bot);
            } else {
                resetState();
            }
            return Status.NEED_APPROACH;
        }

        // Renew exclusive CONTAINER_MENU lease for this tick (auto-closed by reconcileEndOfTick if preempted!)
        screenMode = ScreenMode.CONTAINER_MENU;
        leasedThisTick = true;
        leaseOwner = owner != null ? owner : "container";

        final Vec3 aimPoint = hit.getLocation();

        if (phase == Phase.IDLE) {
            phase = Phase.AIMING;
            activePos = targetPos.immutable();
            activeOwner = owner;
            aimTimeoutTicks = 0;
            totalDwellTicks = Math.max(10, Math.min(28, dwellTicks));
            dwellTicksRemaining = totalDwellTicks;
            actionExecuted = false;
            actionResult = false;
            openClicked = false;
        }

        if (phase == Phase.AIMING) {
            // Check if the click submitted on the previous tick already opened the real vanilla container menu!
            if (openClicked) {
                if (bot.containerMenu != bot.inventoryMenu) {
                    phase = Phase.OPEN_DWELL;
                    dwellTicksRemaining = totalDwellTicks;
                    actionExecuted = false;
                    // Fall through immediately to keep gaze locked on the opened workstation
                } else {
                    // Vanilla refused to open menu (chest blocked above, claim denied, or block mutated)
                    resetState();
                    return Status.FAILED;
                }
            }
        }

        if (phase == Phase.AIMING) {
            if (++aimTimeoutTicks > 26) {
                resetState();
                return Status.FAILED;
            }
            arbiter.submit(ChannelArbiter.Channel.LOOK, 64, 1, owner + "_look",
                () -> gaze.trackPoint(bot, aimPoint, 1.15f, false));
            arbiter.submit(ChannelArbiter.Channel.MOVE, 64, 1, owner + "_stand", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
                bot.setShiftKeyDown(false); // Never sneak-click a container (would place held block instead of opening!)
            });
            final BlockHitResult clickHit = hit;
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 66, 2, owner + "_open", true, () -> {
                if (!GazeController.isLookAligned(bot, aimPoint, 24.0f) || bot.isShiftKeyDown()) {
                    return;
                }
                InteractionResult res = bot.gameMode.useItemOn(
                    bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, clickHit
                );
                bot.swing(InteractionHand.MAIN_HAND, true);
                openClicked = true;
                if (bot.containerMenu != bot.inventoryMenu) {
                    phase = Phase.OPEN_DWELL;
                    dwellTicksRemaining = totalDwellTicks;
                    actionExecuted = false;
                    openElapsedTicks = 0;
                    pacedOpsExecuted = 0;
                    nextOpTick = KLM_OPEN_TICKS;
                    closeCountdownTicks = -1;
                } else if (!res.consumesAction()) {
                    openClicked = true; // Next tick will cleanly report FAILED
                }
            });
            return Status.IN_PROGRESS;
        }

        // Phase.OPEN_DWELL: vanilla container menu IS genuinely open (chest/barrel lid open, sound played!)
        if (bot.containerMenu == bot.inventoryMenu) {
            // Vanilla closed menu externally (block broken, pushed out of range)
            resetState();
            return Status.FAILED;
        }

        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, owner + "_dwell_look",
            () -> gaze.trackPoint(bot, aimPoint, 0.85f, false));
        arbiter.submit(ChannelArbiter.Channel.MOVE, 62, 1, owner + "_dwell_stand", () -> {
            bot.zza = 0.0f;
            bot.xxa = 0.0f;
            bot.setSprinting(false);
            bot.setShiftKeyDown(false);
        });

        int executeAt = Math.max(4, totalDwellTicks / 2);
        if (!actionExecuted && dwellTicksRemaining <= executeAt) {
            actionExecuted = true;
            actionResult = onMenuOpenAction.getAsBoolean();
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 0, owner + "_act_swing", false,
                () -> bot.swing(InteractionHand.MAIN_HAND, true));
        }

        dwellTicksRemaining--;
        if (dwellTicksRemaining <= 0) {
            boolean ok = actionResult;
            bot.closeContainer(); // Triggers real vanilla stopOpen() -> lid close animation + close sound!
            resetState();
            return ok ? Status.COMPLETED : Status.FAILED;
        }
        return Status.IN_PROGRESS;
    }

    /**
     * KLM-GOMS Per-Slot Paced Container/Furnace Session (100% human-paced Shift-click cadence):
     * Eliminates 1-tick bulk container vacuuming across chests, barrels, and furnaces!
     * Once the real vanilla container menu opens, waits {@link #KLM_OPEN_TICKS} (6t), then invokes
     * {@code stepSingleSlotOp} at most once every {@link #KLM_PER_OP_TICKS} (3t) until it returns {@code false}
     * (no more slots to shift) or {@code maxOpsPerSession} is reached, waits {@link #KLM_CLOSE_TICKS} (3t),
     * invokes {@code onSessionFinish}, and closes the vanilla menu cleanly.
     */
    public Status tickPacedMenuInteraction(
        ServerLevel level,
        AgentPlayer bot,
        BlockPos targetPos,
        GazeController gaze,
        ChannelArbiter arbiter,
        String owner,
        int maxOpsPerSession,
        BooleanSupplier stepSingleSlotOp,
        @Nullable Runnable onSessionFinish
    ) {
        if (targetPos == null || bot.isDeadOrDying()) {
            cancelIfOpen(bot);
            return Status.FAILED;
        }
        if (bot.hurtTime > 0 || bot.getController().isInTightMeleeCrisis()) {
            cancelIfOpen(bot);
            return Status.FAILED;
        }
        if (screenMode == ScreenMode.PLAYER_INVENTORY) {
            return Status.IN_PROGRESS;
        }
        if (activePos != null && (!activePos.equals(targetPos) || !activeOwner.equals(owner))) {
            cancelIfOpen(bot);
        }

        BlockHitResult hit = raycastBlockHit(level, bot, targetPos, MovementPhysics.INTERACT_REACH);
        if (hit == null) {
            if (phase == Phase.OPEN_DWELL) {
                cancelIfOpen(bot);
            } else {
                resetState();
            }
            return Status.NEED_APPROACH;
        }

        screenMode = ScreenMode.CONTAINER_MENU;
        leasedThisTick = true;
        leaseOwner = owner != null ? owner : "container";
        pendingCancelFinishCallback = onSessionFinish;
        final Vec3 aimPoint = hit.getLocation();

        if (phase == Phase.IDLE) {
            phase = Phase.AIMING;
            activePos = targetPos.immutable();
            activeOwner = owner;
            aimTimeoutTicks = 0;
            openClicked = false;
            openElapsedTicks = 0;
            pacedOpsExecuted = 0;
            nextOpTick = KLM_OPEN_TICKS;
            closeCountdownTicks = -1;
        }

        if (phase == Phase.AIMING && openClicked) {
            if (bot.containerMenu != bot.inventoryMenu) {
                phase = Phase.OPEN_DWELL;
                openElapsedTicks = 0;
                pacedOpsExecuted = 0;
                nextOpTick = KLM_OPEN_TICKS;
                closeCountdownTicks = -1;
            } else {
                resetState();
                return Status.FAILED;
            }
        }

        if (phase == Phase.AIMING) {
            if (++aimTimeoutTicks > 26) {
                resetState();
                return Status.FAILED;
            }
            arbiter.submit(ChannelArbiter.Channel.LOOK, 64, 1, owner + "_look",
                () -> gaze.trackPoint(bot, aimPoint, 1.15f, false));
            arbiter.submit(ChannelArbiter.Channel.MOVE, 64, 1, owner + "_stand", () -> {
                bot.zza = 0.0f;
                bot.xxa = 0.0f;
                bot.setSprinting(false);
                bot.setShiftKeyDown(false);
            });
            final BlockHitResult clickHit = hit;
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 66, 2, owner + "_open", true, () -> {
                if (!GazeController.isLookAligned(bot, aimPoint, 24.0f) || bot.isShiftKeyDown()) {
                    return;
                }
                InteractionResult res = bot.gameMode.useItemOn(
                    bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, clickHit
                );
                bot.swing(InteractionHand.MAIN_HAND, true);
                openClicked = true;
                if (bot.containerMenu != bot.inventoryMenu) {
                    phase = Phase.OPEN_DWELL;
                    openElapsedTicks = 0;
                    pacedOpsExecuted = 0;
                    nextOpTick = KLM_OPEN_TICKS;
                    closeCountdownTicks = -1;
                } else if (!res.consumesAction()) {
                    openClicked = true;
                }
            });
            return Status.IN_PROGRESS;
        }

        if (bot.containerMenu == bot.inventoryMenu) {
            resetState();
            return Status.FAILED;
        }

        arbiter.submit(ChannelArbiter.Channel.LOOK, 62, 1, owner + "_dwell_look",
            () -> gaze.trackPoint(bot, aimPoint, 0.85f, false));
        arbiter.submit(ChannelArbiter.Channel.MOVE, 62, 1, owner + "_dwell_stand", () -> {
            bot.zza = 0.0f;
            bot.xxa = 0.0f;
            bot.setSprinting(false);
            bot.setShiftKeyDown(false);
        });

        openElapsedTicks++;
        if (closeCountdownTicks >= 0) {
            if (--closeCountdownTicks <= 0) {
                pendingCancelFinishCallback = null;
                if (onSessionFinish != null) {
                    onSessionFinish.run();
                }
                bot.closeContainer();
                resetState();
                return Status.COMPLETED;
            }
            return Status.IN_PROGRESS;
        }

        if (openElapsedTicks >= nextOpTick) {
            boolean moreWork = stepSingleSlotOp.getAsBoolean();
            pacedOpsExecuted++;
            nextOpTick = openElapsedTicks + KLM_PER_OP_TICKS;
            arbiter.submit(ChannelArbiter.Channel.MAINHAND, 62, 0, owner + "_slot_swing", false,
                () -> bot.swing(InteractionHand.MAIN_HAND, true));
            if (!moreWork || pacedOpsExecuted >= Math.max(1, maxOpsPerSession)) {
                closeCountdownTicks = KLM_CLOSE_TICKS;
            }
        }
        return Status.IN_PROGRESS;
    }

    /**
     * Drives a one-shot vanilla {@code useItemOn} block interaction (Cabin Door close, Bed sleep, Lever, Campfire):
     * enforces unobstructed {@link #raycastBlockHit}, smooth gaze alignment, zero sneak, and {@link ChannelArbiter}.
     */
    public Status tickDirectUseBlock(
        ServerLevel level,
        AgentPlayer bot,
        BlockPos targetPos,
        GazeController gaze,
        ChannelArbiter arbiter,
        String owner,
        double maxReach,
        @Nullable Runnable onConsumed
    ) {
        if (targetPos == null || bot.isDeadOrDying() || bot.hurtTime > 0) return Status.FAILED;
        if (screenMode == ScreenMode.PLAYER_INVENTORY) return Status.IN_PROGRESS;
        if (directUseCompletedPos != null && directUseCompletedPos.equals(targetPos)
            && directUseCompletedOwner.equals(owner != null ? owner : "")) {
            directUseCompletedPos = null;
            directUseCompletedOwner = "";
            return Status.COMPLETED;
        }
        BlockHitResult hit = raycastBlockHit(level, bot, targetPos, maxReach);
        if (hit == null) return Status.NEED_APPROACH;

        final Vec3 aimPoint = hit.getLocation();
        final BlockHitResult clickHit = hit;
        final BlockPos targetImmutable = targetPos.immutable();
        final String ownerKey = owner != null ? owner : "";

        arbiter.submit(ChannelArbiter.Channel.LOOK, 66, 1, ownerKey + "_look",
            () -> gaze.trackPoint(bot, aimPoint, 1.15f, false));
        arbiter.submit(ChannelArbiter.Channel.MOVE, 64, 1, ownerKey + "_stand", () -> {
            bot.zza = 0.0f;
            bot.xxa = 0.0f;
            bot.setSprinting(false);
            bot.setShiftKeyDown(false);
        });
        arbiter.submit(ChannelArbiter.Channel.MAINHAND, 68, 2, ownerKey + "_use", true, () -> {
            if (!GazeController.isLookAligned(bot, aimPoint, 24.0f) || bot.isShiftKeyDown()) return;
            InteractionResult res = bot.gameMode.useItemOn(
                bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, clickHit
            );
            bot.swing(InteractionHand.MAIN_HAND, true);
            if (res.consumesAction()) {
                directUseCompletedPos = targetImmutable;
                directUseCompletedOwner = ownerKey;
                if (onConsumed != null) onConsumed.run();
            }
        });
        return Status.IN_PROGRESS;
    }
}
