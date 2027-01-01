package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

/**
 * Unified Navigation Goal Contract shared identically by {@link MovementExecutor} and
 * {@link Pathfinder.IncrementalSearch}.
 *
 * <p>Eliminates the 0.45m-1.20m arrival/pathfinding deadzone by guaranteeing a single mathematical
 * satisfaction predicate ({@link #isSatisfied}) for both outer arrival checks and A* goal termination,
 * using foot-center cylindrical coordinates instead of block-center 3D spheres.</p>
 */
public sealed interface NavigationGoal permits NavigationGoal.StandPoint, NavigationGoal.InteractTarget {

    /** Heuristic anchor block used for A* distance estimates and macro-detour tracking. */
    BlockPos anchorPos();

    /** True iff a bot whose feet are at {@code (botX, botY, botZ)} has satisfied this goal. */
    boolean isSatisfied(@Nullable ServerLevel level, double botX, double botY, double botZ);

    /**
     * Live-bot satisfaction check using the bot's actual current eye position and {@code CollisionContext.of(bot)}.
     * Guarantees 100% mathematical parity between {@link MovementExecutor#tickNavigate} arrival and outer mining gates.
     */
    default boolean isSatisfiedByBot(@Nullable ServerLevel level, AgentPlayer bot) {
        return isSatisfied(level, bot.getX(), bot.getY(), bot.getZ());
    }

    /**
     * Evaluates whether an A* node standing at tile center {@code (nodeX + 0.5, surfaceY, nodeZ + 0.5)}
     * satisfies this goal.
     */
    default boolean isSatisfiedAtNode(@Nullable ServerLevel level, int nodeX, double surfaceY, int nodeZ) {
        return isSatisfied(level, nodeX + 0.5, surfaceY, nodeZ + 0.5);
    }

    /** Exact or bounded cylindrical foot-position target centered on {@code (footPos.x + 0.5, footPos.y, footPos.z + 0.5)}. */
    record StandPoint(BlockPos footPos, double horizontalTol, double verticalTol) implements NavigationGoal {
        public static final double DEFAULT_EXACT_H_TOL = 0.55;
        public static final double DEFAULT_EXACT_Y_TOL = 0.65;

        public StandPoint {
            footPos = footPos.immutable();
            horizontalTol = Math.max(0.48, horizontalTol);
            verticalTol = Math.max(0.65, verticalTol);
        }

        public static StandPoint exact(BlockPos footPos) {
            return new StandPoint(footPos, DEFAULT_EXACT_H_TOL, DEFAULT_EXACT_Y_TOL);
        }

        public static StandPoint near(BlockPos footPos, double radius) {
            double h = Math.max(DEFAULT_EXACT_H_TOL, radius);
            double y = Math.max(DEFAULT_EXACT_Y_TOL, Math.min(2.5, radius));
            return new StandPoint(footPos, h, y);
        }

        @Override
        public BlockPos anchorPos() {
            return footPos;
        }

        @Override
        public boolean isSatisfied(@Nullable ServerLevel level, double botX, double botY, double botZ) {
            double dx = botX - (footPos.getX() + 0.5);
            double dz = botZ - (footPos.getZ() + 0.5);
            double dy = Math.abs(botY - footPos.getY());
            return (dx * dx + dz * dz) <= horizontalTol * horizontalTol && dy <= verticalTol;
        }
    }

    /** Block-interaction target satisfied once bot eye position has unobstructed OUTLINE sightline within maxReach. */
    record InteractTarget(
        BlockPos targetPos,
        double maxReach,
        @Nullable BlockPos preferredStandPos
    ) implements NavigationGoal {
        public InteractTarget {
            targetPos = targetPos.immutable();
            maxReach = Math.max(1.5, Math.min(MovementPhysics.BLOCK_INTERACT_REACH, maxReach));
            preferredStandPos = preferredStandPos != null ? preferredStandPos.immutable() : null;
        }

        public static InteractTarget of(BlockPos targetPos, @Nullable BlockPos preferredStandPos) {
            // Target 0.20m strictly inside WorkstationSession's INTERACT_REACH envelope so arrival NEVER stalls on edge!
            return new InteractTarget(targetPos, MovementPhysics.INTERACT_REACH - 0.20, preferredStandPos);
        }

        @Override
        public BlockPos anchorPos() {
            return preferredStandPos != null ? preferredStandPos : targetPos;
        }

        @Override
        public boolean isSatisfied(@Nullable ServerLevel level, double botX, double botY, double botZ) {
            Vec3 eye = new Vec3(botX, botY + MovementPhysics.entityEyeHeight(), botZ);
            if (BlockPos.containing(eye).equals(targetPos)) {
                return true;
            }
            Vec3 center = Vec3.atCenterOf(targetPos);
            double maxCheck = maxReach + 0.85;
            if (eye.distanceToSqr(center) > maxCheck * maxCheck) {
                return false;
            }
            if (level == null) {
                return eye.distanceToSqr(center) <= maxReach * maxReach;
            }
            BlockHitResult hit = WorkstationSession.raycastBlockHitFromEye(
                level, eye, targetPos, maxReach, null, CollisionContext.empty()
            );
            return hit != null;
        }

        @Override
        public boolean isSatisfiedByBot(@Nullable ServerLevel level, AgentPlayer bot) {
            if (level == null) {
                return isSatisfied(null, bot.getX(), bot.getY(), bot.getZ());
            }
            return MovementExecutor.canMineFromEye(level, bot, targetPos, maxReach);
        }
    }

    /** Converts legacy {@code (BlockPos, arriveDist)} calls into a deadzone-free cylindrical {@link StandPoint}. */
    static StandPoint fromLegacy(BlockPos dest, double arriveDist) {
        return StandPoint.near(dest, arriveDist);
    }
}
