package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * Zero-Token Episodic Journey Breadcrumb Buffer & 3-State Co-Ride Lifecycle Monitor:
 * 1. Records biome transitions, elevation peaks, underwater glass tunnels, lava chasms, and named landmarks
 *    during rides, mining trips, dimension tours, and hikes at 0 LLM tokens, condensing into a 1-line memory!
 * 2. Detects Co-Ride Expectation Disconfirmation (sitting on a wrong stationary cart/boat while partner walks away)
 *    and 3-state Ride Arrival (BOARDED -> CRUISING -> HALTED / rail endpoint / loop return / partner dismount).
 */
public final class EpisodicJourneySketch {

    public enum RidePhase {
        NOT_RIDING,
        BOARDED_WAITING, // Just sat down, hasn't traveled > 8m yet
        CRUISING,        // Actively traveling along track/water
        HALTED           // Was cruising, now velocity ~ 0
    }

    public record RideEvent(String eventType, String summary) {}

    private final Deque<String> breadcrumbs = new ArrayDeque<>(10);
    private Vec3 lastSamplePos = Vec3.ZERO;
    private String lastBiomeId = "";
    private String lastFeatureTag = "";
    private long journeyStartMs = 0L;
    private double totalDistanceTraveled = 0.0;

    // Ride lifecycle state
    private RidePhase ridePhase = RidePhase.NOT_RIDING;
    private Vec3 boardingPos = Vec3.ZERO;
    private long boardingTimeMs = 0L;
    private double rideTravelDist = 0.0;
    private Vec3 prevRidePos = Vec3.ZERO;
    private int haltedTicks = 0;
    private int partnerRecedingWhileWaitingTicks = 0;
    private double prevPartnerDist = -1.0;

    public void resetJourney(AgentPlayer bot) {
        breadcrumbs.clear();
        lastSamplePos = bot.position();
        lastBiomeId = "";
        lastFeatureTag = "";
        journeyStartMs = System.currentTimeMillis();
        totalDistanceTraveled = 0.0;
    }

    private void appendCrumb(String text) {
        if (text == null || text.isBlank()) return;
        if (!breadcrumbs.isEmpty() && breadcrumbs.peekLast().equals(text)) return;
        if (breadcrumbs.size() >= 9) {
            breadcrumbs.removeFirst();
        }
        breadcrumbs.addLast(text);
    }

    /** Called every 10 ticks (2Hz, <0.03ms) to sample environmental milestones at 0 LLM token cost. */
    public void tickSample(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        Vec3 cur = bot.position();
        if (journeyStartMs == 0L) {
            resetJourney(bot);
        }
        double step = cur.distanceTo(lastSamplePos);
        if (step < 12.0) return;

        totalDistanceTraveled += step;
        lastSamplePos = cur;
        BlockPos bp = bot.blockPosition();

        // 1. Named Overworld Home Landmarks
        String dimKey = level.dimension().location().toString();
        List<AgentConfig.HomeNode> homes = HomeGravityField.list(dimKey);
        for (AgentConfig.HomeNode h : homes) {
            if (bp.distSqr(new BlockPos(h.x, h.y, h.z)) <= 22.0 * 22.0) {
                appendCrumb("途经地标「" + h.name + "」");
                break;
            }
        }

        // 2. Medium & Elevation Extremes (Underwater Glass Tunnel / High Peak / Deep Cave / Lava Chasm)
        String feature = detectSalientFeature(bot, level, bp);
        if (!feature.isEmpty() && !feature.equals(lastFeatureTag)) {
            lastFeatureTag = feature;
            appendCrumb(feature);
        }

        // 3. Biome transitions
        String biome = level.getBiome(bp).unwrapKey().map(k -> k.location().getPath()).orElse("");
        if (!biome.isEmpty() && !biome.equals(lastBiomeId)) {
            lastBiomeId = biome;
            appendCrumb(formatBiomeLabel(biome) + "(Y=" + bp.getY() + ")");
        }
    }

    /**
     * Objective Vehicle & Journey Telemetry Observer (System 1 only):
     * Reports purely physical kinematics (distance, halt state, biome/altitude/fluid transitions, partner distance trend).
     * Never hardcodes rollercoaster scripts or overrides System 2 dismount/dialogue decisions.
     */
    @Nullable
    public RideEvent tickRideLifecycle(AgentPlayer bot, @Nullable Entity companionPartner) {
        if (!bot.isPassenger() || bot.getVehicle() == null) {
            ridePhase = RidePhase.NOT_RIDING;
            haltedTicks = 0;
            partnerRecedingWhileWaitingTicks = 0;
            return null;
        }

        Entity vehicle = bot.getVehicle();
        Vec3 vPos = vehicle.position();
        long now = System.currentTimeMillis();

        if (ridePhase == RidePhase.NOT_RIDING) {
            ridePhase = RidePhase.BOARDED_WAITING;
            boardingPos = vPos;
            prevRidePos = vPos;
            boardingTimeMs = now;
            rideTravelDist = 0.0;
            haltedTicks = 0;
            partnerRecedingWhileWaitingTicks = 0;
            prevPartnerDist = companionPartner != null ? bot.distanceTo(companionPartner) : -1.0;
            resetJourney(bot);
            appendCrumb("origin=" + bot.blockPosition().toShortString());
            return null;
        }

        double deltaMove = vPos.distanceTo(prevRidePos);
        prevRidePos = vPos;
        rideTravelDist += deltaMove;

        if (ridePhase == RidePhase.BOARDED_WAITING) {
            if (rideTravelDist >= 7.5) {
                ridePhase = RidePhase.CRUISING;
                haltedTicks = 0;
            } else if (companionPartner != null && companionPartner.level() == bot.level()) {
                double pDist = bot.distanceTo(companionPartner);
                boolean partnerMovingAway = prevPartnerDist > 0 && pDist > prevPartnerDist + 0.04 && pDist > 7.5;
                prevPartnerDist = pDist;
                boolean partnerLeft = !companionPartner.isPassenger() && pDist > 9.5 && (now - boardingTimeMs) > 3_500L;
                if ((partnerMovingAway || partnerLeft) && rideTravelDist < 2.2) {
                    partnerRecedingWhileWaitingTicks++;
                } else {
                    partnerRecedingWhileWaitingTicks = Math.max(0, partnerRecedingWhileWaitingTicks - 1);
                }
                if (partnerRecedingWhileWaitingTicks == 40) {
                    return new RideEvent("co_ride_mismatch",
                        String.format("vehicle_stationary dist_moved=%.1fm partner=%s partner_dist=%.1fm partner_riding=%s",
                            rideTravelDist, companionPartner.getName().getString(), pDist, companionPartner.isPassenger()));
                }
            }
            return null;
        }

        boolean nearlyStopped = deltaMove < 0.015 && vehicle.getDeltaMovement().lengthSqr() < 0.0006;
        if (nearlyStopped) {
            haltedTicks++;
            ridePhase = RidePhase.HALTED;
        } else {
            haltedTicks = 0;
            ridePhase = RidePhase.CRUISING;
        }

        boolean backNearOrigin = boardingPos.distanceTo(vPos) <= 6.5 && rideTravelDist >= 24.0;
        boolean atRailTerminal = (vehicle instanceof AbstractMinecart) && isRailEndpointOrUnpoweredStop(bot.serverLevel(), vehicle.blockPosition());

        if (haltedTicks == 50 && (backNearOrigin || atRailTerminal || rideTravelDist >= 16.0)) {
            return new RideEvent("journey_completed", formatJourneySummary(bot, backNearOrigin));
        }
        return null;
    }

    private static boolean isRailEndpointOrUnpoweredStop(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (!(st.getBlock() instanceof BaseRailBlock)) {
            st = level.getBlockState(pos.below());
        }
        if (st.getBlock() instanceof PoweredRailBlock && !st.getValue(PoweredRailBlock.POWERED)) {
            return true; // Unpowered station brake rail!
        }
        // Check if adjacent horizontal blocks only connect to <= 1 rail (dead-end bumper)
        int adjRails = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            BlockPos n = pos.offset(d[0], 0, d[1]);
            if (level.getBlockState(n).getBlock() instanceof BaseRailBlock
                || level.getBlockState(n.below()).getBlock() instanceof BaseRailBlock
                || level.getBlockState(n.above()).getBlock() instanceof BaseRailBlock) {
                adjRails++;
            }
        }
        return adjRails <= 1;
    }

    public String formatJourneySummary(AgentPlayer bot, boolean loopedBack) {
        tickSample(bot);
        long sec = Math.max(1L, (System.currentTimeMillis() - journeyStartMs) / 1000L);
        long dist = Math.round(Math.max(totalDistanceTraveled, rideTravelDist));
        String endTag = loopedBack ? "returned_near_origin" : ("halted_at=" + bot.blockPosition().toShortString());
        String route = breadcrumbs.isEmpty() ? "none" : String.join(" -> ", breadcrumbs);
        return String.format("vehicle_halted duration=%ds distance=%dm %s samples=[%s]", sec, dist, endTag, route);
    }

    private static String detectSalientFeature(AgentPlayer bot, ServerLevel level, BlockPos bp) {
        if (!bot.isInWater()) {
            int waterAround = 0;
            if (level.getFluidState(bp.above(2)).is(FluidTags.WATER)) waterAround++;
            if (level.getFluidState(bp.north(2)).is(FluidTags.WATER)) waterAround++;
            if (level.getFluidState(bp.south(2)).is(FluidTags.WATER)) waterAround++;
            if (level.getFluidState(bp.east(2)).is(FluidTags.WATER)) waterAround++;
            if (level.getFluidState(bp.west(2)).is(FluidTags.WATER)) waterAround++;
            if (waterAround >= 2) return "underwater_enclosed(Y=" + bp.getY() + ")";
        }
        if (bp.getY() >= 122 && level.canSeeSky(bp.above())) {
            return "high_altitude(Y=" + bp.getY() + ")";
        }
        for (int dy = -1; dy >= -5; dy--) {
            if (level.getFluidState(bp.offset(0, dy, 0)).is(FluidTags.LAVA)) {
                return "over_lava(Y=" + bp.getY() + ")";
            }
        }
        if (!level.canSeeSky(bp.above()) && bp.getY() < 48) {
            return "underground(Y=" + bp.getY() + ")";
        }
        if (bot.getController().getWorldView().sampleAnthropicPotential(level, bp) >= 0.80) {
            return "built_area(Y=" + bp.getY() + ")";
        }
        return "";
    }

    private static String formatBiomeLabel(String raw) {
        return switch (raw) {
            case "cherry_grove" -> "樱花林";
            case "snowy_slopes", "jagged_peaks", "frozen_peaks", "snowy_plains" -> "积雪山原";
            case "lush_caves" -> "繁茂洞穴";
            case "dripstone_caves" -> "溶洞";
            case "deep_dark" -> "深暗之域";
            case "plains", "sunflower_plains" -> "平原";
            case "forest", "birch_forest", "dark_forest" -> "森林";
            case "desert" -> "沙漠";
            case "ocean", "deep_ocean", "warm_ocean" -> "海域";
            default -> raw;
        };
    }
}
