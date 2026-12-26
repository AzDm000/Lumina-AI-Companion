package com.lumina.agent;

import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Unified Human Gaze & Mouse Kinematics Controller:
 * - True 2nd-order underdamped spring-damper (zeta ~ 0.74): large saccades (>45 deg) exhibit slight
 *   3-6 deg natural overshoot followed by smooth micro-correction instead of robotic 1-order clamping.
 * - Fitts's Law continuous Ornstein-Uhlenbeck (OU) drift: low-frequency physiological aim dispersion
 *   scaled by target angular velocity, distance, and adrenaline/composure (zero white-noise jitter).
 * - Eliminates all 1-tick instant head snaps across combat, navigation, block tasks, and MLG.
 */
public final class GazeController {

    private float yawVel = 0.0f;
    private float pitchVel = 0.0f;
    private int stableTicks = 0;

    // Ornstein-Uhlenbeck correlated physiological drift state (degrees)
    private float ouYaw = 0.0f;
    private float ouPitch = 0.0f;
    private float prevGoalYaw = Float.NaN;
    private float prevGoalPitch = Float.NaN;

    // Composure in [0.2, 1.0]: 1.0 = calm & steady, lower = startled / low-HP adrenaline rush (more overshoot & drift)
    private float composure = 0.85f;

    public void setComposure(double value) {
        this.composure = (float) Math.max(0.20, Math.min(1.0, value));
    }

    public float getComposure() {
        return composure;
    }

    public int getStableTicks() {
        return stableTicks;
    }

    /**
     * Checks whether the bot's actual current view angles (yaw/pitch) are aligned within {@code maxErrorDeg}
     * of the 3D world point. Enforces physical look-before-interact symmetry (no placing/mining behind back).
     */
    public static boolean isLookAligned(AgentPlayer bot, Vec3 targetPoint, float maxErrorDeg) {
        Vec3 eye = bot.getEyePosition();
        double dx = targetPoint.x - eye.x;
        double dy = targetPoint.y - eye.y;
        double dz = targetPoint.z - eye.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq < 0.04) return true;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float goalYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float goalPitch = (float) (-(Mth.atan2(dy, Math.max(1e-5, horiz)) * (180.0 / Math.PI)));
        float yawErr = Math.abs(Mth.wrapDegrees(goalYaw - bot.getYRot()));
        float pitchErr = Math.abs(goalPitch - bot.getXRot());
        // Near vertical poles (+/-80 deg pitch), yaw is geometrically degenerate; weight by cos(pitch)
        double cosPitch = Math.max(0.15, Math.cos(Math.toRadians(Math.abs(goalPitch))));
        float effectiveErr = (float) Math.hypot(yawErr * cosPitch, pitchErr);
        return effectiveErr <= maxErrorDeg;
    }

    public void reset() {
        yawVel = 0.0f;
        pitchVel = 0.0f;
        stableTicks = 0;
        ouYaw = 0.0f;
        ouPitch = 0.0f;
        prevGoalYaw = Float.NaN;
        prevGoalPitch = Float.NaN;
    }

    /** Smoothly tracks a 3D world point with urgency-scaled human mouse dynamics. */
    public float trackPoint(AgentPlayer bot, Vec3 targetPos, float speedScale, boolean applyFittsDrift) {
        Vec3 eye = bot.getEyePosition();
        double dx = targetPos.x - eye.x;
        double dy = targetPos.y - eye.y;
        double dz = targetPos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float goalYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float goalPitch = (float) (-(Mth.atan2(dy, Math.max(1e-5, horiz)) * (180.0 / Math.PI)));
        return trackAngles(bot, goalYaw, goalPitch, speedScale, applyFittsDrift, (float) horiz);
    }

    /**
     * Advances 2nd-order underdamped spring-damper gaze dynamics for 1 tick (dt = 0.05s).
     *
     * @param speedScale      0.45 for casual idle gaze, 1.0 for active combat, 1.45 for emergency MLG flick
     * @param applyFittsDrift true during combat/ranged tracking to add realistic Fitts's Law drift
     * @param targetDist      distance in blocks (modulates angular dispersion)
     * @return remaining true angular error (degrees) to raw un-drifted goal
     */
    public float trackAngles(
        AgentPlayer bot,
        float rawGoalYaw,
        float rawGoalPitch,
        float speedScale,
        boolean applyFittsDrift,
        float targetDist
    ) {
        float clampedGoalPitch = Mth.clamp(rawGoalPitch, -89.2f, 89.2f);

        // Estimate target angular velocity (deg/tick) for Fitts's Law difficulty index
        float targetAngSpeed = 0.0f;
        if (!Float.isNaN(prevGoalYaw)) {
            float dYaw = Mth.wrapDegrees(rawGoalYaw - prevGoalYaw);
            float dPitch = clampedGoalPitch - prevGoalPitch;
            targetAngSpeed = (float) Math.hypot(dYaw, dPitch);
        }
        prevGoalYaw = rawGoalYaw;
        prevGoalPitch = clampedGoalPitch;

        float effectiveGoalYaw = rawGoalYaw;
        float effectiveGoalPitch = clampedGoalPitch;

        if (applyFittsDrift) {
            // Correlated OU process: dx = -theta * x + sigma * N(0,1)
            float stress = 1.0f + (1.0f - composure) * 1.35f;
            float distFactor = Mth.clamp(targetDist / 14.0f, 0.25f, 1.8f);
            float motionFactor = 0.35f + Mth.clamp(targetAngSpeed / 6.0f, 0.0f, 1.6f);
            float sigma = 0.42f * stress * distFactor * motionFactor;
            ouYaw = ouYaw * 0.84f + (float) bot.getRandom().nextGaussian() * sigma;
            ouPitch = ouPitch * 0.84f + (float) bot.getRandom().nextGaussian() * (sigma * 0.72f);
            ouYaw = Mth.clamp(ouYaw, -4.8f, 4.8f);
            ouPitch = Mth.clamp(ouPitch, -3.5f, 3.5f);
            effectiveGoalYaw = Mth.wrapDegrees(rawGoalYaw + ouYaw);
            effectiveGoalPitch = Mth.clamp(clampedGoalPitch + ouPitch, -89.2f, 89.2f);
        } else {
            ouYaw *= 0.7f;
            ouPitch *= 0.7f;
        }

        float yawErr = Mth.wrapDegrees(effectiveGoalYaw - bot.getYRot());
        float pitchErr = effectiveGoalPitch - bot.getXRot();

        // 2nd-order underdamped discrete spring:
        // Lower composure reduces damping slightly -> visibly sharper flicks with natural 3-6 deg overshoot!
        float scale = Mth.clamp(speedScale, 0.25f, 1.65f);
        float kp = 0.34f * scale;
        float damping = Mth.clamp(0.56f + (1.0f - composure) * 0.14f, 0.48f, 0.74f);

        yawVel = yawVel * damping + yawErr * kp;
        pitchVel = pitchVel * damping + pitchErr * (kp * 0.92f);

        float maxYawStep = 38.0f * scale;
        float maxPitchStep = 30.0f * scale;
        float stepYaw = Mth.clamp(yawVel, -maxYawStep, maxYawStep);
        float stepPitch = Mth.clamp(pitchVel, -maxPitchStep, maxPitchStep);

        float nextYaw = bot.getYRot() + stepYaw;
        float nextPitch = Mth.clamp(bot.getXRot() + stepPitch, -89.5f, 89.5f);

        bot.setYRot(nextYaw);
        bot.setYHeadRot(nextYaw);
        bot.yBodyRot = Mth.approachDegrees(bot.yBodyRot, nextYaw, 24.0f * scale);
        bot.setXRot(nextPitch);

        float trueRemErr = (float) Math.hypot(Mth.wrapDegrees(rawGoalYaw - nextYaw), clampedGoalPitch - nextPitch);
        if (trueRemErr <= 2.4f && Math.hypot(yawVel, pitchVel) <= 3.2f) {
            stableTicks++;
        } else {
            stableTicks = 0;
        }
        return trueRemErr;
    }
}
