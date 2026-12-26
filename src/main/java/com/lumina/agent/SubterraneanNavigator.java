package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Spatial Geological Prior Excavation & Multi-Stage Subterranean Escape Engine (v2.2.2):
 *
 * <p>Human-Centric Escape Hierarchy (Zero X-Ray, Zero Self-Clipping, 100% Vanilla Fair):
 * - True Surface Criterion ({@link #isOnTrueOpenSurface}): sky visibility/canopy height + >=62.5% open-rim
 *   consistency across surrounding 8 columns + non-enclosed horizon (never fooled by a narrow vertical skylight pit!).
 * - Stage 0 (GREEDY_CAVE_CLIMB): observes visible/known cave ledges and greedily climbs/parkours upward;
 *   when building blocks are scarce (<12), dynamically prefers digging simple dirt/stone steps over spending blocks!
 * - Stage 1 (VERTICAL_DIG_PILLAR + LOCAL_QUARRY_BLOCKS): fastest direct exit — breaks overhead ceiling & pillars
 *   cleanly under feet ONLY when {@code bot.getY() >= placePos.getY() + 1.01} and zero AABB overlap! When cheap
 *   blocks drop below 8, automatically pulls up a local side-wall quarry sub-task to mine 12-16 blocks right beside her.
 * - Stage 2 (STAIR_UP_PIPELINE): anchored deterministic volumetric tunnel pipeline (interior solid -> dig;
 *   under-support missing -> fill with strict AABB self-collision guard; blocked step -> rotate remaining headings).
 * - Stage 3-5 (All-Around-Lava Fallback): Cave Reposition -> Water-Bucket Quench Casting -> Ender Pearl /
 *   Fire Resistance -> Underpass Bypass (STAIR_DOWN 4 -> HORIZ 6 -> climb) -> Level 4 Honest trapped_distress.</p>
 */
public final class SubterraneanNavigator {

    public enum Mode {
        IDLE,
        STAIR_DOWN_EXCAVATE,
        ESCAPE_TO_SURFACE
    }

    private enum EscapePhase {
        GREEDY_CAVE_CLIMB,
        LOCAL_QUARRY_BLOCKS,
        VERTICAL_DIG_PILLAR,
        STAIR_UP_PIPELINE,
        REPOSITION_ORIGIN,
        WATER_QUENCH_BREACH,
        UTILITY_ESCAPE,
        UNDERPASS_DOWN,
        UNDERPASS_HORIZ,
        EXHAUSTED_WAIT
    }

    private Mode mode = Mode.IDLE;
    private EscapePhase escapePhase = EscapePhase.GREEDY_CAVE_CLIMB;
    private EscapePhase resumePhaseAfterQuarry = EscapePhase.VERTICAL_DIG_PILLAR;

    // Greedy cave climb state
    @Nullable private BlockPos greedyClimbTarget = null;
    private int greedyClimbStallTicks = 0;
    private int greedyClimbBestY = Integer.MIN_VALUE;

    // Local side-wall block quarry sub-task state
    @Nullable private BlockPos quarryBlockPos = null;
    private int quarryTicks = 0;

    // Vertical dig-pillar chimney state
    private int pillarColX = 0;
    private int pillarColZ = 0;
    private int pillarBaseY = 0;
    private boolean pillarJumping = false;
    private int pillarJumpTicks = 0;
    private int pillarGainedSteps = 0;

    // Anchored Volumetric Pipeline state (for STAIR_UP_PIPELINE & STAIR_DOWN_EXCAVATE)
    private Direction activeHeading = Direction.NORTH;
    private final Set<Direction> blockedHeadings = EnumSet.noneOf(Direction.class);
    @Nullable private BlockPos pipelineOrigin = null;
    private int pipelineStepIndex = 1;
    @Nullable private TechTreePlanner.MineResource excavateTarget = null;
    private int stepsTaken = 0;
    private int phaseTicks = 0;
    private int totalModeTicks = 0;
    private int downwardPivotsThisSession = 0;
    private boolean realProgressMadeSincePoll = false;
    private int consecutiveStairResetsSameSpot = 0;
    @Nullable private BlockPos lastExcavateOrigin = null;
    @Nullable private BlockPos lastBrokenValuablePos = null;
    private boolean escapeTriggeredByExcavation = false;
    private boolean escapeJustFinishedFromExcavation = false;

    // Unified Cost/Risk Graph Planner state (replaces rigid 10-stage waterfall!)
    private final EnumMap<EscapePhase, Integer> actionFailureCounts = new EnumMap<>(EscapePhase.class);
    private int lastProgressDecayY = Integer.MIN_VALUE;
    private int repositionAttempts = 0;
    private int underpassSteps = 0;
    @Nullable private BlockPos repositionGoal = null;
    @Nullable private BlockPos waterQuenchPlacedPos = null;
    private int waterQuenchTicks = 0;

    // Level 4 Honest Entrapment Terminal State
    private long escapeExhaustedUntilMs = 0L;
    private boolean distressSentThisEpisode = false;
    private int exhaustionRecheckTicks = 0;
    @Nullable private BlockPos exhaustedStartPos = null;

    public boolean consumeRealProgress() {
        boolean v = realProgressMadeSincePoll;
        realProgressMadeSincePoll = false;
        return v;
    }

    @Nullable
    public BlockPos consumeLastBrokenValuablePos() {
        BlockPos p = lastBrokenValuablePos;
        lastBrokenValuablePos = null;
        return p;
    }

    public boolean consumeEscapeFinishedFromExcavation() {
        boolean v = escapeJustFinishedFromExcavation;
        escapeJustFinishedFromExcavation = false;
        return v;
    }

    private static boolean isValuableMineBlock(BlockState st, @Nullable TechTreePlanner.MineResource wanted) {
        if (st.is(BlockTags.IRON_ORES) || st.is(BlockTags.COAL_ORES) || st.is(BlockTags.DIAMOND_ORES)
            || st.is(BlockTags.GOLD_ORES) || st.is(BlockTags.EMERALD_ORES) || st.is(BlockTags.LAPIS_ORES)
            || st.is(BlockTags.REDSTONE_ORES) || st.is(BlockTags.COPPER_ORES)) {
            return true;
        }
        return wanted == TechTreePlanner.MineResource.COBBLESTONE
            && (st.is(Blocks.STONE) || st.is(Blocks.DEEPSLATE) || st.is(Blocks.COBBLESTONE));
    }

    public void onMiningIntrusionAt(AgentPlayer bot, BlockPos breachedPos) {
        if (mode == Mode.IDLE) return;
        blockedHeadings.add(activeHeading);
        int dx = breachedPos.getX() - bot.blockPosition().getX();
        int dz = breachedPos.getZ() - bot.blockPosition().getZ();
        if (Math.abs(dx) >= Math.abs(dz) && dx != 0) {
            blockedHeadings.add(dx > 0 ? Direction.EAST : Direction.WEST);
        } else if (dz != 0) {
            blockedHeadings.add(dz > 0 ? Direction.SOUTH : Direction.NORTH);
        }
        if (mode == Mode.STAIR_DOWN_EXCAVATE) {
            reset();
        } else if (mode == Mode.ESCAPE_TO_SURFACE) {
            if (escapePhase == EscapePhase.UNDERPASS_DOWN || escapePhase == EscapePhase.UNDERPASS_HORIZ
                || escapePhase == EscapePhase.STAIR_UP_PIPELINE) {
                pipelineOrigin = bot.blockPosition().immutable();
                pipelineStepIndex = 1;
                phaseTicks = 0;
                if (pickBestPipelineDirection(bot.serverLevel(), bot, bot.blockPosition(), escapePhase == EscapePhase.UNDERPASS_DOWN) == null) {
                    escalateToExhausted(bot.serverLevel(), bot, "intrusion_blocked_all_headings");
                }
            }
        }
    }

    public Mode getMode() {
        return mode;
    }

    public boolean isBusy() {
        return mode != Mode.IDLE && escapePhase != EscapePhase.EXHAUSTED_WAIT;
    }

    public boolean isEscapeExhausted() {
        return mode == Mode.ESCAPE_TO_SURFACE && escapePhase == EscapePhase.EXHAUSTED_WAIT
            && System.currentTimeMillis() < escapeExhaustedUntilMs;
    }

    public void reset() {
        mode = Mode.IDLE;
        escapePhase = EscapePhase.GREEDY_CAVE_CLIMB;
        resumePhaseAfterQuarry = EscapePhase.VERTICAL_DIG_PILLAR;
        greedyClimbTarget = null;
        greedyClimbStallTicks = 0;
        greedyClimbBestY = Integer.MIN_VALUE;
        quarryBlockPos = null;
        quarryTicks = 0;
        pillarJumping = false;
        pillarJumpTicks = 0;
        pillarGainedSteps = 0;
        blockedHeadings.clear();
        pipelineOrigin = null;
        pipelineStepIndex = 1;
        excavateTarget = null;
        stepsTaken = 0;
        phaseTicks = 0;
        totalModeTicks = 0;
        repositionAttempts = 0;
        actionFailureCounts.clear();
        lastProgressDecayY = Integer.MIN_VALUE;
        underpassSteps = 0;
        repositionGoal = null;
        waterQuenchPlacedPos = null;
        waterQuenchTicks = 0;
        escapeExhaustedUntilMs = 0L;
        distressSentThisEpisode = false;
    }

    // =========================================================================
    // Three-Zone Anthropic Policy, True Surface Criterion & Fair Perception
    // =========================================================================

    public static boolean isWildernessEditable(ServerLevel level, AgentPlayer bot, BlockPos pos) {
        if (!CompatBridge.canEditClaim(bot, pos) || bot.getController().getHomesteadManager().isOwnedBlockPos(pos)) return false;
        if (EphemeralBlockTracker.isSelfPlaced(level, pos)) return true;
        BlockState st = level.getBlockState(pos);
        if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, pos, st)) return false;
        double phi = bot.getController().getWorldView().sampleAnthropicPotential(level, pos);
        return phi < 0.15;
    }

    public static boolean isSuburbanReversibleEscapeAllowed(ServerLevel level, AgentPlayer bot, BlockPos pos) {
        if (!CompatBridge.canEditClaim(bot, pos) || bot.getController().getHomesteadManager().isOwnedBlockPos(pos)) return false;
        double phi = bot.getController().getWorldView().sampleAnthropicPotential(level, pos);
        return phi < 0.42;
    }

    /**
     * Player-symmetric "True Open Surface" Criterion (ZERO underground Heightmap X-ray!):
     * Relies purely on observable sky exposure, sky brightness, and local horizontal openness.
     */
    public static boolean isOnTrueOpenSurface(ServerLevel level, BlockPos pos) {
        boolean skyOpen = level.canSeeSky(pos) || level.canSeeSky(pos.above());
        int skyLight = level.getBrightness(LightLayer.SKY, pos);
        if (!skyOpen && skyLight < 13) return false;
        if (isHorizontallyEnclosed(level, pos)) return false;

        // Ensure surrounding 4-cardinal short rays (2..3 blocks out) aren't boxed into a narrow skylight chimney
        int openSides = 0;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos out1 = pos.relative(d, 2);
            BlockPos out2 = pos.relative(d, 3);
            if ((level.canSeeSky(out1.above()) || level.getBrightness(LightLayer.SKY, out1.above()) >= 12)
                && (level.getBlockState(out1.above()).getCollisionShape(level, out1.above()).isEmpty()
                    || level.getBlockState(out2.above(2)).getCollisionShape(level, out2.above(2)).isEmpty())) {
                openSides++;
            }
        }
        return openSides >= 2;
    }

    public static boolean isUndergroundOrDeepPit(ServerLevel level, AgentPlayer bot) {
        BlockPos feet = bot.blockPosition();
        if (isOnTrueOpenSurface(level, feet)) return false;
        if (!level.canSeeSky(feet) && level.getBrightness(LightLayer.SKY, feet) <= 8) return true;
        return isHorizontallyEnclosed(level, feet);
    }

    public static boolean isHorizontallyEnclosed(ServerLevel level, BlockPos feet) {
        int blockedTightPit = 0;
        int blockedCave = 0;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            // A >= 2-block-high wall within 2 blocks on all 4 sides exceeds vanilla 1.25-block jump height -> trapped in a pit!
            boolean tightWall = false;
            boolean tallWall = false;
            for (int dist = 1; dist <= 5; dist++) {
                BlockPos check = feet.relative(d, dist);
                boolean solidLower = !level.getBlockState(check).getCollisionShape(level, check).isEmpty();
                boolean solidUpper = !level.getBlockState(check.above()).getCollisionShape(level, check.above()).isEmpty();
                boolean solidHigh = !level.getBlockState(check.above(2)).getCollisionShape(level, check.above(2)).isEmpty();
                if (dist <= 2 && solidLower && solidUpper) {
                    tightWall = true;
                }
                if (solidLower && solidUpper && solidHigh) {
                    tallWall = true;
                    break;
                }
            }
            if (tightWall) blockedTightPit++;
            if (tallWall) blockedCave++;
        }
        return blockedTightPit >= 4 || blockedCave >= 4;
    }

    /** Observable lava hazard check (no X-ray peeking above opaque solid ceilings). */
    public static boolean hasVanillaCeilingLavaDrip(ServerLevel level, BlockPos ceilingBlock) {
        BlockState st = level.getBlockState(ceilingBlock);
        if (st.getFluidState().is(FluidTags.LAVA)) return true;
        // Only treat lava above as known if the ceiling block itself is non-occluding / already exposed
        if (!st.canOcclude()) {
            return level.getFluidState(ceilingBlock.above()).is(FluidTags.LAVA);
        }
        return false;
    }

    /**
     * Physical stability check for FallingBlock (sand/gravel/concrete powder) & shoreline water columns.
     * Prevents digging downward shafts into unstable beach/ocean sand where overhead gravity blocks collapse!
     */
    public static boolean isUnstableGravityOrFluidColumn(ServerLevel level, BlockPos foot, BlockPos head, BlockPos top) {
        BlockPos[] cells = {foot, head, top, top.above()};
        for (BlockPos p : cells) {
            BlockState st = level.getBlockState(p);
            if (st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return true;
            var fs = st.getFluidState();
            if (fs.is(FluidTags.WATER) || fs.is(FluidTags.LAVA)) return true;
        }
        return hasExposedFluidAdjacent(level, head, true, true) || hasExposedFluidAdjacent(level, top, true, true);
    }

    public static boolean hasExposedFluidAdjacent(ServerLevel level, BlockPos openPos, boolean checkLava, boolean checkWater) {
        for (Direction d : Direction.values()) {
            var fs = level.getFluidState(openPos.relative(d));
            if (checkLava && fs.is(FluidTags.LAVA)) return true;
            if (checkWater && fs.is(FluidTags.WATER)) return true;
        }
        return false;
    }

    // =========================================================================
    // Geological Prior Excavation (Anchored Volumetric STAIR_DOWN — Zero X-Ray)
    // =========================================================================

    public boolean beginGeologicalExcavation(
        ServerLevel level, AgentPlayer bot, TechTreePlanner.MineResource wanted
    ) {
        BlockPos feet = bot.blockPosition();
        if (!isWildernessEditable(level, bot, feet) || !isWildernessEditable(level, bot, feet.below())) {
            return false;
        }
        if (bot.isInWater() || bot.isInLava()) return false;
        // Never start digging a downward mine shaft on sand/gravel beaches or shoreline!
        if (level.getBlockState(feet.below()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock
            || isUnstableGravityOrFluidColumn(level, feet.below(), feet, feet.above())) {
            return false;
        }
        if (lastExcavateOrigin != null && lastExcavateOrigin.distSqr(feet) <= 4.0) {
            if (++consecutiveStairResetsSameSpot >= 2) {
                return false; // Refuse to spin in the same hole after zero-progress resets!
            }
        } else {
            consecutiveStairResetsSameSpot = 0;
        }
        lastExcavateOrigin = feet.immutable();

        blockedHeadings.clear();
        Direction chosen = pickBestPipelineDirection(level, bot, feet, true);
        if (chosen == null) return false;

        mode = Mode.STAIR_DOWN_EXCAVATE;
        activeHeading = chosen;
        pipelineOrigin = feet.immutable();
        pipelineStepIndex = 1;
        excavateTarget = wanted;
        stepsTaken = 0;
        phaseTicks = 0;
        totalModeTicks = 0;
        downwardPivotsThisSession = 0;
        realProgressMadeSincePoll = false;
        AgentTelemetryProbe.record("AUTONOMY", "GEOLOGICAL_STAIR_DOWN_START", 0L,
            "target=" + wanted.name() + " dir=" + chosen.getName() + " origin=" + feet.toShortString());
        return true;
    }

    public boolean tickGeologicalExcavation(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit,
        GazeController gaze, ChannelArbiter arbiter
    ) {
        if (mode != Mode.STAIR_DOWN_EXCAVATE || excavateTarget == null || pipelineOrigin == null) return false;
        if (++totalModeTicks > 420 || ++phaseTicks > 140) {
            reset();
            return false;
        }

        maybePlaceLocalTorch(level, bot);

        int maxSteps = excavateTarget == TechTreePlanner.MineResource.COBBLESTONE ? 9 : 24;
        int minY = excavateTarget == TechTreePlanner.MineResource.COBBLESTONE ? 32 : 16;
        if (stepsTaken >= maxSteps || bot.blockPosition().getY() <= minY) {
            reset();
            return false;
        }

        if (excavateTarget != TechTreePlanner.MineResource.COBBLESTONE
            && bot.blockPosition().getY() < 54 && countNearbyOpenAir(level, bot.blockPosition(), 3) >= 26) {
            AgentTelemetryProbe.record("AUTONOMY", "STAIR_DOWN_BROKE_INTO_CAVE", 0L,
                "pos=" + bot.blockPosition().toShortString());
            reset();
            return false;
        }

        // Anchored downward pipeline cells for step k
        BlockPos prevFoot = pipelineOrigin.relative(activeHeading, pipelineStepIndex - 1).below(pipelineStepIndex - 1);
        BlockPos curFoot = pipelineOrigin.relative(activeHeading, pipelineStepIndex).below(pipelineStepIndex);
        BlockPos curHead = curFoot.above(1);
        BlockPos curTop = curFoot.above(2);
        BlockPos curSupport = curFoot.below(1);

        if (!isWildernessEditable(level, bot, curFoot)
            || !isWildernessEditable(level, bot, curHead)
            || !isWildernessEditable(level, bot, curTop)
            || isUnstableGravityOrFluidColumn(level, curFoot, curHead, curTop)) {
            blockedHeadings.add(activeHeading);
            if (!pivotDownwardPipeline(level, bot)) {
                reset();
                return false;
            }
            return true;
        }

        if (hasVanillaCeilingLavaDrip(level, curTop)
            || level.getFluidState(curHead).is(FluidTags.LAVA)
            || level.getFluidState(curFoot).is(FluidTags.LAVA)
            || level.getFluidState(curHead).is(FluidTags.WATER)) {
            blockedHeadings.add(activeHeading);
            if (!pivotDownwardPipeline(level, bot)) {
                reset();
                return false;
            }
            return true;
        }

        // 1. Interior solid -> dig (top-down: curTop -> curHead -> curFoot)
        BlockPos toBreak = !isPassable(level, curTop) ? curTop
            : (!isPassable(level, curHead) ? curHead
                : (!isPassable(level, curFoot) ? curFoot : null));
        if (toBreak != null) {
            BlockState st = level.getBlockState(toBreak);
            if (st.getDestroySpeed(level, toBreak) < 0.0f
                || st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) {
                blockedHeadings.add(activeHeading);
                if (!pivotDownwardPipeline(level, bot)) {
                    reset();
                    return false;
                }
                return true;
            }
            equipBestToolForBlock(bot, st);
            moveExec.tickProgressiveMineBlock(bot, level, gaze, toBreak, arbiter, "geological_stair_down", true, true);
            if (level.getBlockState(toBreak).isAir()) {
                phaseTicks = 0;
                realProgressMadeSincePoll = true;
                if (isValuableMineBlock(st, excavateTarget)) {
                    lastBrokenValuablePos = toBreak.immutable();
                }
                if (hasExposedFluidAdjacent(level, toBreak, true, false)) {
                    reactivelyPlugLavaBreach(level, bot, toBreak);
                    blockedHeadings.add(activeHeading);
                    if (!pivotDownwardPipeline(level, bot)) {
                        reset();
                        return false;
                    }
                    return true;
                }
                if (hasExposedFluidAdjacent(level, toBreak, false, true)) {
                    blockedHeadings.add(activeHeading);
                    if (!pivotDownwardPipeline(level, bot)) {
                        reset();
                        return false;
                    }
                    return true;
                }
            }
            return true;
        }

        // 2. Under-support missing -> fill safely (never inside own AABB!)
        if (level.getFluidState(curSupport).is(FluidTags.LAVA)) {
            placeCheapSolidBlockSafe(level, bot, curFoot);
            blockedHeadings.add(activeHeading);
            if (!pivotDownwardPipeline(level, bot)) {
                reset();
                return false;
            }
            return true;
        }
        if (isPassable(level, curSupport)) {
            if (countNearbyOpenAir(level, curSupport, 2) >= 12) {
                reset(); // Opened directly into a natural cavern!
                return false;
            }
            if (bot.getBoundingBox().intersects(new AABB(curSupport))) {
                steerSmoothlyToward(bot, gaze, Vec3.atBottomCenterOf(prevFoot), arbiter, "stair_down_back", true);
                return true;
            }
            if (!placeCheapSolidBlockSafe(level, bot, curSupport)) {
                reset();
                return false;
            }
        }

        // 3. Step cleanly onto curFoot (DO NOT hold Shift sneak! curSupport is verified solid & safe, and Shift blocks 1-block descent!)
        if (bot.position().distanceTo(Vec3.atBottomCenterOf(curFoot)) <= 0.65 && bot.blockPosition().getY() <= curFoot.getY()) {
            pipelineStepIndex++;
            stepsTaken++;
            phaseTicks = 0;
            realProgressMadeSincePoll = true;
            consecutiveStairResetsSameSpot = 0;
        } else {
            steerSmoothlyToward(bot, gaze, Vec3.atBottomCenterOf(curFoot), arbiter, "stair_down_step", false);
        }
        return true;
    }

    // =========================================================================
    // Multi-Stage Human Subterranean Escape Engine
    // =========================================================================

    public void beginEscapeToSurface(AgentPlayer bot, String reason) {
        if (mode == Mode.ESCAPE_TO_SURFACE && escapePhase != EscapePhase.EXHAUSTED_WAIT) return;
        if (isEscapeExhausted()) return;

        mode = Mode.ESCAPE_TO_SURFACE;
        escapePhase = EscapePhase.GREEDY_CAVE_CLIMB;
        resumePhaseAfterQuarry = EscapePhase.VERTICAL_DIG_PILLAR;
        greedyClimbTarget = null;
        greedyClimbStallTicks = 0;
        greedyClimbBestY = bot.blockPosition().getY();
        quarryBlockPos = null;
        quarryTicks = 0;
        pillarJumping = false;
        pillarJumpTicks = 0;
        pillarGainedSteps = 0;
        blockedHeadings.clear();
        pipelineOrigin = bot.blockPosition().immutable();
        pipelineStepIndex = 1;
        stepsTaken = 0;
        phaseTicks = 0;
        totalModeTicks = 0;
        repositionAttempts = 0;
        actionFailureCounts.clear();
        lastProgressDecayY = bot.blockPosition().getY();
        underpassSteps = 0;
        repositionGoal = null;
        waterQuenchPlacedPos = null;
        waterQuenchTicks = 0;
        distressSentThisEpisode = false;
        escapeTriggeredByExcavation = reason != null && reason.startsWith("excavation_");
        escapeJustFinishedFromExcavation = false;

        selectBestEscapeAction(bot.serverLevel(), bot, null, reason);
        AgentTelemetryProbe.record("AUTONOMY", "SUBTERRANEAN_ESCAPE_START", 0L,
            "phase=" + escapePhase.name() + " pos=" + bot.blockPosition().toShortString() + " reason=" + reason);
    }

    public boolean tickEscapeToSurface(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit,
        GazeController gaze, ChannelArbiter arbiter
    ) {
        if (mode != Mode.ESCAPE_TO_SURFACE) return false;

        BlockPos feet = bot.blockPosition();
        if (isOnTrueOpenSurface(level, feet)) {
            AgentTelemetryProbe.record("AUTONOMY", "SUBTERRANEAN_ESCAPE_SUCCESS", 0L,
                "pos=" + feet.toShortString() + " phase=" + escapePhase.name() + " steps=" + stepsTaken);
            if (escapeTriggeredByExcavation) {
                escapeJustFinishedFromExcavation = true;
                escapeTriggeredByExcavation = false;
            }
            reset();
            return false;
        }

        if (escapePhase == EscapePhase.EXHAUSTED_WAIT) {
            if (System.currentTimeMillis() >= escapeExhaustedUntilMs) {
                reset();
                return false;
            }
            if (++exhaustionRecheckTicks >= 40) {
                exhaustionRecheckTicks = 0;
                // Only count as rescued when actually displaced upward/outward or open surface reached (never repeated unreachable ledge sight!)
                boolean movedUp = exhaustedStartPos != null
                    && (feet.getY() >= exhaustedStartPos.getY() + 2 || feet.distSqr(exhaustedStartPos) >= 12.0);
                if (movedUp || isOnTrueOpenSurface(level, feet)) {
                    AgentTelemetryProbe.record("AUTONOMY", "SUBTERRANEAN_RESCUE_DETECTED", 0L,
                        "pos=" + feet.toShortString());
                    reset();
                    return false;
                }
            }
            return true;
        }

        if (++totalModeTicks > 1200) {
            escalateToExhausted(level, bot, "escape_timeout_all_routes");
            return true;
        }

        if (waterQuenchPlacedPos != null && --waterQuenchTicks <= 0) {
            tryScoopWaterBucket(level, bot, waterQuenchPlacedPos);
            waterQuenchPlacedPos = null;
        }

        // Meaningful elevation gain decays previous maneuver failure penalties so newly-reached caverns re-enable all primitives!
        if (feet.getY() >= lastProgressDecayY + 2) {
            lastProgressDecayY = feet.getY();
            actionFailureCounts.replaceAll((k, v) -> Math.max(0, v - 1));
        }

        maybePlaceLocalTorch(level, bot);

        switch (escapePhase) {
            case GREEDY_CAVE_CLIMB -> tickGreedyCaveClimb(level, bot, moveExec, fallMit, arbiter);
            case LOCAL_QUARRY_BLOCKS -> tickLocalQuarryBlocks(level, bot, moveExec, gaze, arbiter);
            case VERTICAL_DIG_PILLAR -> tickVerticalDigPillar(level, bot, moveExec, gaze, arbiter);
            case STAIR_UP_PIPELINE -> tickStairUpPipeline(level, bot, moveExec, gaze, arbiter);
            case REPOSITION_ORIGIN -> tickRepositionOrigin(level, bot, moveExec, fallMit, arbiter);
            case WATER_QUENCH_BREACH -> tickWaterQuenchBreach(level, bot);
            case UTILITY_ESCAPE -> tickUtilityEscape(level, bot, gaze, arbiter);
            case UNDERPASS_DOWN -> tickUnderpassDown(level, bot, moveExec, gaze, arbiter);
            case UNDERPASS_HORIZ -> tickUnderpassHoriz(level, bot, moveExec, gaze, arbiter);
            default -> escalateToExhausted(level, bot, "unknown_phase");
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Stage 0: Greedy Natural-Cave Elevation Climb (Parkour + Dig-over-Pillar when scarce!)
    // -------------------------------------------------------------------------
    private void tickGreedyCaveClimb(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        int curY = bot.blockPosition().getY();
        if (curY > greedyClimbBestY) {
            greedyClimbBestY = curY;
            greedyClimbStallTicks = 0;
            stepsTaken++;
        }

        if (greedyClimbTarget == null
            || bot.position().distanceTo(Vec3.atBottomCenterOf(greedyClimbTarget)) <= 1.6
            || ++greedyClimbStallTicks > 55) {
            BlockPos nextLedge = findHighestVisibleCaveLedge(level, bot);
            if (nextLedge == null || (greedyClimbTarget != null && greedyClimbStallTicks > 55 && nextLedge.equals(greedyClimbTarget))) {
                // Reached local peak or ledge stalled -> invoke unified cost/risk action planner!
                selectBestEscapeAction(level, bot, EscapePhase.GREEDY_CAVE_CLIMB, "cave_climb_peak");
                return;
            }
            greedyClimbTarget = nextLedge;
            greedyClimbStallTicks = 0;
            AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_GREEDY_CLIMB", 1_500L,
                "fromY=" + curY + " ledge=" + nextLedge.toShortString());
        }

        // Dynamic dig-vs-pillar preference: when blocks are scarce (<12), prefer digging simple steps over placing!
        boolean plentyBlocks = countCheapSolidBlocks(bot.getInventory()) >= 12;
        moveExec.tickNavigate(bot, greedyClimbTarget, 1.3, false, plentyBlocks, true, 0.88, true, fallMit, arbiter);
    }

    @Nullable
    private BlockPos findHighestVisibleCaveLedge(ServerLevel level, AgentPlayer bot) {
        BlockPos origin = bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        BlockPos best = null;
        double bestScore = -1e9;

        for (int dx = -12; dx <= 12; dx += 2) {
            for (int dz = -12; dz <= 12; dz += 2) {
                for (int dy = 10; dy >= 1; dy--) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (!level.hasChunkAt(p)) continue;
                    if (!Pathfinder.isStandable(level, p, false) || Pathfinder.isHazard(level, p) || Pathfinder.isWater(level, p)) {
                        continue;
                    }
                    // Strictly zero X-ray: must be directly visible or already observed!
                    if (!wv.isSectorKnown(p.getX(), p.getY(), p.getZ())
                        && !SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) {
                        continue;
                    }
                    if (!CompatBridge.canStayInClaim(bot, p)) continue;

                    double dist = Math.sqrt(p.distSqr(origin));
                    int sky = level.getBrightness(LightLayer.SKY, p);
                    double surfBonus = isOnTrueOpenSurface(level, p) ? 35.0 : 0.0;
                    double score = (p.getY() - origin.getY()) * 6.0 + sky * 2.2 + surfBonus - dist * 0.55;
                    if (score > bestScore) {
                        bestScore = score;
                        best = p.immutable();
                    }
                    break; // Highest standable ledge in this column found
                }
            }
        }
        return best;
    }

    // -------------------------------------------------------------------------
    // On-Demand Local Side-Wall Quarry Sub-Task (when cheap solid blocks < 8!)
    // -------------------------------------------------------------------------
    private void startLocalQuarryIfNeeded(EscapePhase resumePhase) {
        resumePhaseAfterQuarry = resumePhase;
        quarryBlockPos = null;
        quarryTicks = 0;
        escapePhase = EscapePhase.LOCAL_QUARRY_BLOCKS;
        AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_LOCAL_QUARRY_START", 0L,
            "resume=" + resumePhase.name());
    }

    private void tickLocalQuarryBlocks(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, GazeController gaze, ChannelArbiter arbiter
    ) {
        pickupDropsAtFeet(level, bot, 3.2);
        if (countCheapSolidBlocks(bot.getInventory()) >= 14 || ++quarryTicks > 180) {
            quarryBlockPos = null;
            escapePhase = resumePhaseAfterQuarry;
            phaseTicks = 0;
            AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_LOCAL_QUARRY_DONE", 0L,
                "blocks=" + countCheapSolidBlocks(bot.getInventory()) + " resume=" + resumePhaseAfterQuarry.name());
            return;
        }

        if (quarryBlockPos == null || isPassable(level, quarryBlockPos)) {
            quarryBlockPos = findSafeSideWallQuarryBlock(level, bot);
            if (quarryBlockPos == null) {
                // No safe side-wall rock to quarry -> resume immediately (fallback pipeline handles scarce blocks)
                escapePhase = resumePhaseAfterQuarry;
                phaseTicks = 0;
                return;
            }
        }

        if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(quarryBlockPos)) > 4.0) {
            steerSmoothlyToward(bot, gaze, Vec3.atCenterOf(quarryBlockPos), arbiter, "quarry_approach");
            return;
        }

        BlockState st = level.getBlockState(quarryBlockPos);
        equipBestToolForBlock(bot, st);
        moveExec.tickProgressiveMineBlock(bot, level, gaze, quarryBlockPos, arbiter, "escape_side_quarry", true, true);
        if (level.getBlockState(quarryBlockPos).isAir()) {
            if (hasExposedFluidAdjacent(level, quarryBlockPos, true, false)) {
                reactivelyPlugLavaBreach(level, bot, quarryBlockPos);
            }
            pickupDropsAtFeet(level, bot, 3.2);
            quarryBlockPos = null;
        }
    }

    @Nullable
    private BlockPos findSafeSideWallQuarryBlock(ServerLevel level, AgentPlayer bot) {
        BlockPos feet = bot.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dy = 0; dy <= 1; dy++) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                for (int dist = 1; dist <= 2; dist++) {
                    BlockPos p = feet.relative(d, dist).above(dy);
                    BlockState st = level.getBlockState(p);
                    if (!isNaturalQuarryableBlock(st)) continue;
                    if (!isWildernessEditable(level, bot, p)) continue;
                    if (hasExposedFluidAdjacent(level, p, true, true)) continue;
                    double ds = p.distSqr(feet);
                    if (ds < bestDist) {
                        bestDist = ds;
                        best = p.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static boolean isNaturalQuarryableBlock(BlockState st) {
        return st.is(Blocks.STONE) || st.is(Blocks.COBBLESTONE) || st.is(Blocks.DEEPSLATE)
            || st.is(Blocks.COBBLED_DEEPSLATE) || st.is(Blocks.DIRT) || st.is(Blocks.GRASS_BLOCK)
            || st.is(Blocks.ANDESITE) || st.is(Blocks.DIORITE) || st.is(Blocks.GRANITE)
            || st.is(Blocks.TUFF) || st.is(Blocks.NETHERRACK);
    }

    // -------------------------------------------------------------------------
    // Unified Cost/Risk Subterranean Action Planner (replaces 10-stage macro waterfall!)
    // Evaluates ALL feasible escape primitives on one common currency:
    //   Score(a) = elevGain + opennessGain - timeCost - materialRisk - gravityRisk - fluidRisk - anthroRisk - failPenalty
    // -------------------------------------------------------------------------
    private void selectBestEscapeAction(
        ServerLevel level, AgentPlayer bot, @Nullable EscapePhase justFailed, String reason
    ) {
        if (justFailed != null) {
            actionFailureCounts.merge(justFailed, 1, Integer::sum);
        }
        BlockPos feet = bot.blockPosition();
        int cheapBlocks = countCheapSolidBlocks(bot.getInventory());
        double localAnthro = bot.getController().getWorldView().sampleAnthropicPotential(level, feet);
        boolean nearLava = hasExposedFluidAdjacent(level, feet, true, false)
            || hasExposedFluidAdjacent(level, feet.above(), true, false)
            || hasVanillaCeilingLavaDrip(level, feet.above(1));

        EscapePhase bestPhase = EscapePhase.EXHAUSTED_WAIT;
        double bestScore = 0.05;
        BlockPos bestClimbLedge = null;
        Direction bestStairDir = null;
        BlockPos bestRepos = null;
        Direction bestUnderDir = null;

        // 1. CLIMB_VISIBLE_LEDGE: zero material cost, highest natural openness gain
        int climbFails = actionFailureCounts.getOrDefault(EscapePhase.GREEDY_CAVE_CLIMB, 0);
        if (climbFails < 2) {
            BlockPos ledge = findHighestVisibleCaveLedge(level, bot);
            if (ledge != null) {
                double dy = Math.max(1.0, ledge.getY() - feet.getY());
                double sky = level.getBrightness(LightLayer.SKY, ledge) / 15.0;
                double sc = 0.72 + 0.25 * UtilityCurves.saturate(dy, 4.0) + 0.25 * sky - climbFails * 0.45;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestPhase = EscapePhase.GREEDY_CAVE_CLIMB;
                    bestClimbLedge = ledge;
                }
            }
        }

        // 2. VERTICAL_DIG_PILLAR: fastest vertical climb when overhead is stable solid rock & non-fluid
        int pillarFails = actionFailureCounts.getOrDefault(EscapePhase.VERTICAL_DIG_PILLAR, 0);
        if (pillarFails < 2
            && isWildernessEditable(level, bot, feet.above(1))
            && isWildernessEditable(level, bot, feet.above(2))
            && !hasVanillaCeilingLavaDrip(level, feet.above(1))
            && !hasVanillaCeilingLavaDrip(level, feet.above(2))) {
            boolean sandAbove = level.getBlockState(feet.above(2)).getBlock() instanceof net.minecraft.world.level.block.FallingBlock
                || level.getBlockState(feet.above(3)).getBlock() instanceof net.minecraft.world.level.block.FallingBlock;
            boolean waterAbove = hasExposedFluidAdjacent(level, feet.above(2), false, true);
            boolean canQuarry = cheapBlocks >= 6 || findSafeSideWallQuarryBlock(level, bot) != null;
            if (canQuarry) {
                double gravRisk = sandAbove ? 0.55 : 0.0;
                double fluidRisk = waterAbove ? 0.40 : 0.0;
                double matRisk = cheapBlocks < 6 ? 0.22 : 0.0;
                double sc = 0.80 - gravRisk - fluidRisk - matRisk - localAnthro * 0.45 - pillarFails * 0.50;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestPhase = EscapePhase.VERTICAL_DIG_PILLAR;
                }
            }
        }

        // 3. DIAGONAL_STAIR_UP: resilient upward climb that works even under sandy/wet roofs or low blocks
        int stairFails = actionFailureCounts.getOrDefault(EscapePhase.STAIR_UP_PIPELINE, 0);
        if (stairFails < 4) {
            Direction dir = pickBestPipelineDirection(level, bot, feet, false);
            if (dir != null) {
                double sc = 0.74 - localAnthro * 0.35 - stairFails * 0.18;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestPhase = EscapePhase.STAIR_UP_PIPELINE;
                    bestStairDir = dir;
                }
            }
        }

        // 4. REPOSITION_ORIGIN: move to another observed open cavern tile when local spot is pinched
        int reposFails = actionFailureCounts.getOrDefault(EscapePhase.REPOSITION_ORIGIN, 0);
        if (repositionAttempts < 2 && reposFails < 2) {
            BlockPos alt = findAlternativeCaveOrigin(level, bot);
            if (alt != null) {
                double sc = 0.52 - reposFails * 0.30;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestPhase = EscapePhase.REPOSITION_ORIGIN;
                    bestRepos = alt;
                }
            }
        }

        // 5. WATER_QUENCH_BREACH: cast water against surrounding lava when carrying water bucket
        int quenchFails = actionFailureCounts.getOrDefault(EscapePhase.WATER_QUENCH_BREACH, 0);
        if (quenchFails < 1 && nearLava && !level.dimensionType().ultraWarm()
            && isWildernessEditable(level, bot, feet)
            && HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.WATER_BUCKET)) >= 0) {
            double sc = 0.46;
            if (sc > bestScore) {
                bestScore = sc;
                bestPhase = EscapePhase.WATER_QUENCH_BREACH;
            }
        }

        // 6. UTILITY_ESCAPE: Ender Pearl to visible higher ledge or Fire Resistance potion under lava threat
        int utilFails = actionFailureCounts.getOrDefault(EscapePhase.UTILITY_ESCAPE, 0);
        if (utilFails < 1) {
            boolean hasPearlLedge = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.ENDER_PEARL)) >= 0
                && findVisibleEscapePearlLedge(level, bot) != null;
            boolean hasFireRes = nearLava && !bot.hasEffect(MobEffects.FIRE_RESISTANCE)
                && findFireResistancePotionSlot(bot.getInventory()) >= 0;
            if (hasPearlLedge || hasFireRes) {
                double sc = hasPearlLedge ? 0.48 : 0.42;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestPhase = EscapePhase.UTILITY_ESCAPE;
                }
            }
        }

        // 7. UNDERPASS_DOWN: dig beneath a lava ceiling only when all upward routes are blocked/high-risk
        int underFails = actionFailureCounts.getOrDefault(EscapePhase.UNDERPASS_DOWN, 0);
        if (underFails < 1 && feet.getY() > -48) {
            blockedHeadings.clear();
            Direction uDir = pickBestPipelineDirection(level, bot, feet, true);
            if (uDir != null) {
                double sc = 0.28 - localAnthro * 0.30;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestPhase = EscapePhase.UNDERPASS_DOWN;
                    bestUnderDir = uDir;
                }
            }
        }

        phaseTicks = 0;
        switch (bestPhase) {
            case GREEDY_CAVE_CLIMB -> {
                escapePhase = EscapePhase.GREEDY_CAVE_CLIMB;
                greedyClimbTarget = bestClimbLedge;
                greedyClimbStallTicks = 0;
                greedyClimbBestY = feet.getY();
            }
            case VERTICAL_DIG_PILLAR -> {
                pillarColX = feet.getX();
                pillarColZ = feet.getZ();
                pillarBaseY = feet.getY();
                pillarJumping = false;
                pillarJumpTicks = 0;
                pillarGainedSteps = 0;
                if (cheapBlocks < 6) {
                    startLocalQuarryIfNeeded(EscapePhase.VERTICAL_DIG_PILLAR);
                } else {
                    escapePhase = EscapePhase.VERTICAL_DIG_PILLAR;
                }
                AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_PLAN_CHIMNEY", 0L,
                    String.format("score=%.2f col=%d,%d,%d", bestScore, pillarColX, pillarBaseY, pillarColZ));
            }
            case STAIR_UP_PIPELINE -> {
                activeHeading = bestStairDir;
                pipelineOrigin = feet.immutable();
                pipelineStepIndex = 1;
                escapePhase = EscapePhase.STAIR_UP_PIPELINE;
                AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_PLAN_STAIR_UP", 0L,
                    String.format("score=%.2f dir=%s pos=%s", bestScore, bestStairDir.getName(), feet.toShortString()));
            }
            case REPOSITION_ORIGIN -> {
                repositionAttempts++;
                repositionGoal = bestRepos;
                escapePhase = EscapePhase.REPOSITION_ORIGIN;
                AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_PLAN_REPOS", 0L,
                    String.format("score=%.2f dest=%s", bestScore, bestRepos.toShortString()));
            }
            case WATER_QUENCH_BREACH -> {
                escapePhase = EscapePhase.WATER_QUENCH_BREACH;
                AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_PLAN_WATER_QUENCH", 0L, "pos=" + feet.toShortString());
            }
            case UTILITY_ESCAPE -> {
                escapePhase = EscapePhase.UTILITY_ESCAPE;
                AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_PLAN_UTILITY", 0L, "pos=" + feet.toShortString());
            }
            case UNDERPASS_DOWN -> {
                activeHeading = bestUnderDir;
                pipelineOrigin = feet.immutable();
                pipelineStepIndex = 1;
                underpassSteps = 0;
                escapePhase = EscapePhase.UNDERPASS_DOWN;
                AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_PLAN_UNDERPASS", 0L,
                    "dir=" + bestUnderDir.getName() + " pos=" + feet.toShortString());
            }
            default -> escalateToExhausted(level, bot, reason);
        }
    }

    private void transitionToVerticalDigPillarOrPipeline(ServerLevel level, AgentPlayer bot) {
        selectBestEscapeAction(level, bot, null, "replan_after_reposition");
    }

    private void tickVerticalDigPillar(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, GazeController gaze, ChannelArbiter arbiter
    ) {
        pickupDropsAtFeet(level, bot, 2.8);

        // If we dropped off the pillar or got pushed, sync pillarBaseY cleanly
        if (bot.onGround()) {
            pillarBaseY = bot.blockPosition().getY();
            pillarJumping = false;
        }

        // Pull up local side-wall quarry if cheap blocks run critically low!
        if (countCheapSolidBlocks(bot.getInventory()) < 3 && bot.onGround()) {
            if (findSafeSideWallQuarryBlock(level, bot) != null) {
                startLocalQuarryIfNeeded(EscapePhase.VERTICAL_DIG_PILLAR);
                return;
            }
            selectBestEscapeAction(level, bot, EscapePhase.VERTICAL_DIG_PILLAR, "chimney_low_blocks");
            return;
        }

        if (++phaseTicks > 120) {
            selectBestEscapeAction(level, bot, EscapePhase.VERTICAL_DIG_PILLAR, "chimney_timeout");
            return;
        }

        BlockPos colFeet = new BlockPos(pillarColX, pillarBaseY, pillarColZ);
        BlockPos head1 = colFeet.above(1);
        BlockPos head2 = colFeet.above(2);

        // 1. Center cleanly on the column (prevents slipping off pillar or clipping adjacent wall!)
        Vec3 colCenter = new Vec3(pillarColX + 0.5, bot.getY(), pillarColZ + 0.5);
        double offSq = (colCenter.x - bot.getX()) * (colCenter.x - bot.getX())
            + (colCenter.z - bot.getZ()) * (colCenter.z - bot.getZ());
        if (!pillarJumping && offSq > 0.05) {
            steerSmoothlyToward(bot, gaze, colCenter, arbiter, "chimney_center");
            return;
        }

        // 2. Overhead hazard & editability check BEFORE mining
        if (hasVanillaCeilingLavaDrip(level, head1)
            || hasVanillaCeilingLavaDrip(level, head2)
            || level.getFluidState(head1).is(FluidTags.WATER)
            || level.getFluidState(head2).is(FluidTags.WATER)
            || !isWildernessEditable(level, bot, head1)
            || !isWildernessEditable(level, bot, head2)) {
            AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_CHIMNEY_BLOCKED_OVERHEAD", 0L,
                "pos=" + head2.toShortString());
            switchToStairUpPipeline(level, bot);
            return;
        }

        // 3. Dig directly overhead (head1 -> head2) so there is 2-block jump headroom
        BlockPos toDig = !isPassable(level, head1) ? head1 : (!isPassable(level, head2) ? head2 : null);
        if (toDig != null) {
            BlockState st = level.getBlockState(toDig);
            if (st.getDestroySpeed(level, toDig) < 0.0f || st.is(Blocks.OBSIDIAN)) {
                switchToStairUpPipeline(level, bot);
                return;
            }
            equipBestToolForBlock(bot, st);
            moveExec.tickProgressiveMineBlock(bot, level, gaze, toDig, arbiter, "escape_chimney_dig", true, true);
            if (level.getBlockState(toDig).isAir()) {
                phaseTicks = 0;
                if (hasExposedFluidAdjacent(level, toDig, true, false)) {
                    reactivelyPlugLavaBreach(level, bot, toDig);
                    AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_CHIMNEY_LAVA_PLUGGED", 0L,
                        "pos=" + toDig.toShortString());
                    switchToStairUpPipeline(level, bot);
                    return;
                }
            }
            return;
        }

        // 4. Jump & place block strictly BELOW feet ONLY when bot.getY() >= colFeet.y + 1.01 and ZERO AABB overlap!
        if (!pillarJumping) {
            if (bot.onGround()) {
                pillarJumping = true;
                pillarJumpTicks = 0;
                arbiter.submit(ChannelArbiter.Channel.LOOK, 80, 1, "chimney_look_down",
                    () -> gaze.trackPoint(bot, Vec3.atCenterOf(colFeet), 1.3f, false));
                arbiter.submit(ChannelArbiter.Channel.MOVE, 82, 2, "chimney_jump", () -> {
                    MovementExecutor.projectWorldMoveToInputs(bot, colCenter.subtract(bot.position()), false, false);
                    bot.jumpFromGround();
                });
            }
            return;
        }

        pillarJumpTicks++;
        arbiter.submit(ChannelArbiter.Channel.MOVE, 80, 1, "chimney_balance",
            () -> MovementExecutor.projectWorldMoveToInputs(bot, colCenter.subtract(bot.position()), false, false));

        if (bot.getY() >= colFeet.getY() + 1.01 && !bot.getBoundingBox().intersects(new AABB(colFeet))) {
            if (placeCheapSolidBlockSafe(level, bot, colFeet)) {
                pillarBaseY = colFeet.getY() + 1;
                pillarGainedSteps++;
                stepsTaken++;
                phaseTicks = 0;
                pillarJumping = false;
                // Every 4 blocks gained, check if an open upper cavern ledge appeared to walk out even faster!
                if (pillarGainedSteps % 4 == 0 && !isOnTrueOpenSurface(level, new BlockPos(pillarColX, pillarBaseY, pillarColZ))) {
                    BlockPos upperLedge = findHighestVisibleCaveLedge(level, bot);
                    if (upperLedge != null && isOnTrueOpenSurface(level, upperLedge)) {
                        greedyClimbTarget = upperLedge;
                        greedyClimbStallTicks = 0;
                        escapePhase = EscapePhase.GREEDY_CAVE_CLIMB;
                    }
                }
            } else {
                pillarJumping = false;
            }
            return;
        }

        if (pillarJumpTicks > 14) {
            pillarJumping = false;
        }
    }

    // -------------------------------------------------------------------------
    // Stage 2: Anchored Volumetric Tunnel Pipeline (STAIR_UP_PIPELINE — Zero Self-Clipping!)
    //   Interior [prevFoot+1, prevFoot+2, curFoot, curFoot+1] -> solid then DIG
    //   Under-support [curFoot-1] -> missing then FILL (with strict AABB check!)
    //   Any invalid step -> rotate immediately to remaining unblocked pipeline headings!
    // -------------------------------------------------------------------------
    private void switchToStairUpPipeline(ServerLevel level, AgentPlayer bot) {
        escapePhase = EscapePhase.STAIR_UP_PIPELINE;
        phaseTicks = 0;
        pipelineOrigin = bot.blockPosition().immutable();
        pipelineStepIndex = 1;
        Direction d = pickBestPipelineDirection(level, bot, pipelineOrigin, false);
        if (d != null) {
            activeHeading = d;
        } else {
            advanceAfterBlockedPipeline(level, bot, "no_pipeline_heading");
        }
    }

    private void tickStairUpPipeline(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (pipelineOrigin == null) {
            switchToStairUpPipeline(level, bot);
            return;
        }
        if (++phaseTicks > 140) {
            blockedHeadings.add(activeHeading);
            advanceAfterBlockedPipeline(level, bot, "pipeline_step_stall");
            return;
        }

        BlockPos prevFoot = pipelineOrigin.relative(activeHeading, pipelineStepIndex - 1).above(pipelineStepIndex - 1);
        BlockPos curFoot = pipelineOrigin.relative(activeHeading, pipelineStepIndex).above(pipelineStepIndex);
        BlockPos prevHead1 = prevFoot.above(1);
        BlockPos prevHead2 = prevFoot.above(2);
        BlockPos curHead1 = curFoot.above(1);
        BlockPos curSupport = curFoot.below(1);

        // 1. Validate pipeline step envelope (editability + fair lava-drip warnings)
        if (!isWildernessEditable(level, bot, curFoot)
            || !isWildernessEditable(level, bot, curHead1)
            || hasVanillaCeilingLavaDrip(level, prevHead2)
            || hasVanillaCeilingLavaDrip(level, curHead1)
            || level.getFluidState(curFoot).is(FluidTags.LAVA)
            || level.getFluidState(curSupport).is(FluidTags.LAVA)) {
            blockedHeadings.add(activeHeading);
            advanceAfterBlockedPipeline(level, bot, "pipeline_blocked_or_lava_drip");
            return;
        }

        // 2. Pipeline INTERIOR solid -> dig cleanly from prevFoot!
        BlockPos toBreak = !isPassable(level, prevHead1) ? prevHead1
            : (!isPassable(level, prevHead2) ? prevHead2
                : (!isPassable(level, curFoot) ? curFoot
                    : (!isPassable(level, curHead1) ? curHead1 : null)));

        if (toBreak != null) {
            BlockState st = level.getBlockState(toBreak);
            if (st.getDestroySpeed(level, toBreak) < 0.0f || st.is(Blocks.OBSIDIAN)) {
                blockedHeadings.add(activeHeading);
                advanceAfterBlockedPipeline(level, bot, "unbreakable_in_pipeline");
                return;
            }
            if (bot.getEyePosition().distanceTo(Vec3.atCenterOf(toBreak)) > 4.2) {
                steerSmoothlyToward(bot, gaze, Vec3.atBottomCenterOf(prevFoot), arbiter, "pipeline_recenter");
                return;
            }
            equipBestToolForBlock(bot, st);
            moveExec.tickProgressiveMineBlock(bot, level, gaze, toBreak, arbiter, "escape_pipeline_dig", true, true);
            if (level.getBlockState(toBreak).isAir()) {
                phaseTicks = 0;
                if (hasExposedFluidAdjacent(level, toBreak, true, false)) {
                    reactivelyPlugLavaBreach(level, bot, toBreak);
                    blockedHeadings.add(activeHeading);
                    AgentTelemetryProbe.record("AUTONOMY", "PIPELINE_LAVA_PLUGGED", 0L,
                        "pos=" + toBreak.toShortString() + " dir=" + activeHeading.getName());
                    advanceAfterBlockedPipeline(level, bot, "lava_behind_pipeline");
                    return;
                }
            }
            return;
        }

        // 3. Pipeline UNDER-SUPPORT missing -> fill ONLY after verifying zero AABB self-overlap!
        if (isPassable(level, curSupport)) {
            if (countCheapSolidBlocks(bot.getInventory()) < 2) {
                if (findSafeSideWallQuarryBlock(level, bot) != null) {
                    startLocalQuarryIfNeeded(EscapePhase.STAIR_UP_PIPELINE);
                    return;
                }
                blockedHeadings.add(activeHeading);
                advanceAfterBlockedPipeline(level, bot, "no_pipeline_support_blocks");
                return;
            }
            if (bot.getBoundingBox().intersects(new AABB(curSupport))) {
                // Step cleanly back onto prevFoot center so we NEVER place a block inside our own body!
                steerSmoothlyToward(bot, gaze, Vec3.atBottomCenterOf(prevFoot), arbiter, "pipeline_step_back");
                return;
            }
            if (!placeCheapSolidBlockSafe(level, bot, curSupport)) {
                blockedHeadings.add(activeHeading);
                advanceAfterBlockedPipeline(level, bot, "support_place_failed");
                return;
            }
        }

        // 4. Advance cleanly onto curFoot center, then increment pipelineStepIndex!
        Vec3 curFootCenter = Vec3.atBottomCenterOf(curFoot);
        if (bot.position().distanceTo(curFootCenter) <= 0.65 && bot.blockPosition().getY() >= curFoot.getY()) {
            pipelineStepIndex++;
            stepsTaken++;
            phaseTicks = 0;
            blockedHeadings.clear();
        } else {
            Vec3 toStep = curFootCenter.subtract(bot.position());
            arbiter.submit(ChannelArbiter.Channel.MOVE, 72, 0, "pipeline_step_up", () -> {
                MovementExecutor.projectWorldMoveToInputs(bot, toStep, false, false);
                if (bot.onGround()) bot.setJumping(true);
            });
            arbiter.submit(ChannelArbiter.Channel.LOOK, 56, 0, "pipeline_look",
                () -> gaze.trackPoint(bot, Vec3.atCenterOf(curFoot), 0.75f, false));
        }
    }

    private void advanceAfterBlockedPipeline(ServerLevel level, AgentPlayer bot, String reason) {
        selectBestEscapeAction(level, bot, escapePhase, reason);
    }

    private void tickRepositionOrigin(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, FallMitigation fallMit, ChannelArbiter arbiter
    ) {
        if (repositionGoal == null || ++phaseTicks > 100
            || bot.position().distanceTo(Vec3.atBottomCenterOf(repositionGoal)) <= 1.6) {
            repositionGoal = null;
            blockedHeadings.clear();
            actionFailureCounts.put(EscapePhase.VERTICAL_DIG_PILLAR, 0);
            selectBestEscapeAction(level, bot, null, "repositioned_replan");
            return;
        }
        moveExec.tickNavigate(bot, repositionGoal, 1.4, false, true, false, 0.85, true, fallMit, arbiter);
    }

    private void tickWaterQuenchBreach(ServerLevel level, AgentPlayer bot) {
        BlockPos feet = bot.blockPosition();
        int wbSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.WATER_BUCKET));
        if (wbSlot < 0 || !isWildernessEditable(level, bot, feet)) {
            selectBestEscapeAction(level, bot, EscapePhase.WATER_QUENCH_BREACH, "no_water_for_quench");
            return;
        }
        if (waterQuenchPlacedPos == null && level.getBlockState(feet).canBeReplaced()) {
            int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), wbSlot);
            bot.getInventory().selected = hot;
            level.setBlock(feet, Blocks.WATER.defaultBlockState(), 3);
            bot.getInventory().setItem(hot, new ItemStack(Items.BUCKET));
            bot.swing(InteractionHand.MAIN_HAND, true);
            waterQuenchPlacedPos = feet.immutable();
            waterQuenchTicks = 35;
            blockedHeadings.clear();
            selectBestEscapeAction(level, bot, null, "post_quench_replan");
            return;
        }
        selectBestEscapeAction(level, bot, EscapePhase.WATER_QUENCH_BREACH, "quench_spot_blocked");
    }

    private void tickUtilityEscape(ServerLevel level, AgentPlayer bot, GazeController gaze, ChannelArbiter arbiter) {
        int pearlSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.ENDER_PEARL));
        if (pearlSlot >= 0 && !bot.getCooldowns().isOnCooldown(bot.getInventory().getItem(pearlSlot))) {
            BlockPos ledge = findVisibleEscapePearlLedge(level, bot);
            if (ledge != null) {
                Vec3 aim = Vec3.atCenterOf(ledge).add(0.0, 0.4, 0.0);
                arbiter.submit(ChannelArbiter.Channel.LOOK, 78, 1, "escape_pearl_look",
                    () -> gaze.trackPoint(bot, aim, 1.25f, false));
                arbiter.submit(ChannelArbiter.Channel.MAINHAND, 78, 1, "escape_pearl_throw", true, () -> {
                    if (!GazeController.isLookAligned(bot, aim, 24.0f)) return;
                    int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), pearlSlot);
                    bot.getInventory().selected = hot;
                    bot.gameMode.useItem(bot, level, bot.getInventory().getItem(hot), InteractionHand.MAIN_HAND);
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_L2_ENDER_PEARL", 0L, "ledge=" + ledge.toShortString());
                    blockedHeadings.clear();
                    actionFailureCounts.clear();
                    selectBestEscapeAction(level, bot, null, "post_pearl_replan");
                });
                return;
            }
        }

        if (!bot.hasEffect(MobEffects.FIRE_RESISTANCE)) {
            int frSlot = findFireResistancePotionSlot(bot.getInventory());
            if (frSlot >= 0) {
                int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), frSlot);
                bot.getInventory().selected = hot;
                if (!bot.isUsingItem()) bot.startUsingItem(InteractionHand.MAIN_HAND);
                if (++phaseTicks < 36) return;
            }
        }
        selectBestEscapeAction(level, bot, EscapePhase.UTILITY_ESCAPE, "utility_unavailable");
    }

    private void tickUnderpassDown(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (underpassSteps >= 4) {
            underpassSteps = 0;
            phaseTicks = 0;
            pipelineOrigin = bot.blockPosition().immutable();
            pipelineStepIndex = 1;
            escapePhase = EscapePhase.UNDERPASS_HORIZ;
            return;
        }
        if (++phaseTicks > 120 || pipelineOrigin == null) {
            escalateToExhausted(level, bot, "underpass_down_blocked");
            return;
        }
        BlockPos curFoot = pipelineOrigin.relative(activeHeading, pipelineStepIndex).below(pipelineStepIndex);
        BlockPos curHead = curFoot.above(1);
        BlockPos curTop = curFoot.above(2);
        if (!isWildernessEditable(level, bot, curFoot) || !isWildernessEditable(level, bot, curHead)
            || level.getFluidState(curFoot).is(FluidTags.LAVA) || level.getFluidState(curFoot.below()).is(FluidTags.LAVA)) {
            escalateToExhausted(level, bot, "lava_underneath_too");
            return;
        }
        BlockPos toBreak = !isPassable(level, curTop) ? curTop
            : (!isPassable(level, curHead) ? curHead : (!isPassable(level, curFoot) ? curFoot : null));
        if (toBreak != null) {
            equipBestToolForBlock(bot, level.getBlockState(toBreak));
            moveExec.tickProgressiveMineBlock(bot, level, gaze, toBreak, arbiter, "escape_underpass_down", true, true);
            if (level.getBlockState(toBreak).isAir() && hasExposedFluidAdjacent(level, toBreak, true, false)) {
                reactivelyPlugLavaBreach(level, bot, toBreak);
                escalateToExhausted(level, bot, "lava_in_underpass");
            }
            return;
        }
        if (bot.position().distanceTo(Vec3.atBottomCenterOf(curFoot)) <= 0.70) {
            pipelineStepIndex++;
            underpassSteps++;
            phaseTicks = 0;
        } else {
            steerSmoothlyToward(bot, gaze, Vec3.atBottomCenterOf(curFoot), arbiter, "underpass_step");
        }
    }

    private void tickUnderpassHoriz(
        ServerLevel level, AgentPlayer bot, MovementExecutor moveExec, GazeController gaze, ChannelArbiter arbiter
    ) {
        if (underpassSteps >= 6) {
            blockedHeadings.clear();
            actionFailureCounts.put(EscapePhase.VERTICAL_DIG_PILLAR, 0);
            selectBestEscapeAction(level, bot, null, "underpass_complete_replan");
            return;
        }
        if (++phaseTicks > 120 || pipelineOrigin == null) {
            escalateToExhausted(level, bot, "underpass_horiz_blocked");
            return;
        }
        BlockPos curFoot = pipelineOrigin.relative(activeHeading, pipelineStepIndex);
        BlockPos curHead = curFoot.above(1);
        if (!isWildernessEditable(level, bot, curFoot) || !isWildernessEditable(level, bot, curHead)
            || hasVanillaCeilingLavaDrip(level, curHead) || level.getFluidState(curFoot).is(FluidTags.LAVA)) {
            escalateToExhausted(level, bot, "lava_in_underpass_tunnel");
            return;
        }
        BlockPos toBreak = !isPassable(level, curHead) ? curHead : (!isPassable(level, curFoot) ? curFoot : null);
        if (toBreak != null) {
            equipBestToolForBlock(bot, level.getBlockState(toBreak));
            moveExec.tickProgressiveMineBlock(bot, level, gaze, toBreak, arbiter, "escape_underpass_horiz", true, true);
            if (level.getBlockState(toBreak).isAir() && hasExposedFluidAdjacent(level, toBreak, true, false)) {
                reactivelyPlugLavaBreach(level, bot, toBreak);
                escalateToExhausted(level, bot, "lava_in_underpass_tunnel");
            }
            return;
        }
        if (isPassable(level, curFoot.below())) {
            placeCheapSolidBlockSafe(level, bot, curFoot.below());
        }
        if (bot.position().distanceTo(Vec3.atBottomCenterOf(curFoot)) <= 0.70) {
            pipelineStepIndex++;
            underpassSteps++;
            phaseTicks = 0;
        } else {
            steerSmoothlyToward(bot, gaze, Vec3.atBottomCenterOf(curFoot), arbiter, "underpass_horiz_step");
        }
    }

    private void escalateToExhausted(ServerLevel level, AgentPlayer bot, String reason) {
        escapePhase = EscapePhase.EXHAUSTED_WAIT;
        escapeExhaustedUntilMs = System.currentTimeMillis() + 90_000L;
        exhaustionRecheckTicks = 0;
        BlockPos p = bot.blockPosition();
        exhaustedStartPos = p.immutable();
        AgentTelemetryProbe.record("AUTONOMY", "ESCAPE_L4_TRAPPED_DISTRESS", 0L,
            "pos=" + p.toShortString() + " reason=" + reason);
        if (!distressSentThisEpisode) {
            distressSentThisEpisode = true;
            String detail = "地下脱困所有可行路径均受阻，当前坐标 (" + p.getX() + ", " + p.getY() + ", " + p.getZ()
                + ")，原因=" + reason + "，已暂停原地等待脱困条件改善";
            BridgeServer.emitActionEvent(bot, "trapped_distress", detail);
        }
    }

    // =========================================================================
    // Helper Primitives (Strict AABB Self-Collision Guard on ALL Placements!)
    // =========================================================================

    private boolean pivotDownwardPipeline(ServerLevel level, AgentPlayer bot) {
        if (++downwardPivotsThisSession > 3) return false;
        BlockPos feet = bot.blockPosition();
        Direction next = pickBestPipelineDirection(level, bot, feet, true);
        if (next == null) return false;
        activeHeading = next;
        pipelineOrigin = feet.immutable();
        pipelineStepIndex = 1;
        phaseTicks = 0;
        return true;
    }

    @Nullable
    private Direction pickBestPipelineDirection(ServerLevel level, AgentPlayer bot, BlockPos origin, boolean downward) {
        Direction best = null;
        double bestScore = -1e9;
        SubjectiveWorldView wv = bot.getController().getWorldView();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (blockedHeadings.contains(d)) continue;
            BlockPos foot = downward ? origin.relative(d).below() : origin.relative(d).above();
            BlockPos head = foot.above(1);
            BlockPos top = foot.above(2);
            if (!isWildernessEditable(level, bot, foot)
                || !isWildernessEditable(level, bot, head)
                || (downward && !isWildernessEditable(level, bot, top))) {
                continue;
            }
            if (downward && isUnstableGravityOrFluidColumn(level, foot, head, top)) {
                continue;
            }
            if (level.getFluidState(foot).is(FluidTags.LAVA) || level.getFluidState(head).is(FluidTags.LAVA)) {
                continue;
            }
            if (!downward && hasVanillaCeilingLavaDrip(level, top)) continue;
            double anthro = wv.sampleAnthropicPotential(level, origin.relative(d, 3));
            double score = 10.0 - anthro * 30.0 + (d == activeHeading ? 2.0 : 0.0);
            if (!downward && level.getBrightness(LightLayer.SKY, foot) > 0) score += 6.0;
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    @Nullable
    private BlockPos findAlternativeCaveOrigin(ServerLevel level, AgentPlayer bot) {
        BlockPos origin = bot.blockPosition();
        BlockPos best = null;
        double bestScore = -1e9;
        for (int i = 0; i < 24; i++) {
            int dx = bot.getRandom().nextInt(15) - 7;
            int dz = bot.getRandom().nextInt(15) - 7;
            if (dx * dx + dz * dz < 16) continue;
            for (int dy = 4; dy >= -2; dy--) {
                BlockPos p = origin.offset(dx, dy, dz);
                if (!Pathfinder.isStandable(level, p, false) || Pathfinder.isHazard(level, p)) continue;
                if (hasExposedFluidAdjacent(level, p, true, false)) continue;
                double score = (p.getY() - origin.getY()) * 3.0 + Math.sqrt(p.distSqr(origin)) * 0.5;
                if (score > bestScore) {
                    bestScore = score;
                    best = p.immutable();
                }
            }
        }
        return best;
    }

    @Nullable
    private BlockPos findVisibleEscapePearlLedge(ServerLevel level, AgentPlayer bot) {
        BlockPos origin = bot.blockPosition();
        BlockPos best = null;
        double bestScore = -1e9;
        for (int i = 0; i < 28; i++) {
            int dx = bot.getRandom().nextInt(33) - 16;
            int dz = bot.getRandom().nextInt(33) - 16;
            if (dx * dx + dz * dz < 36) continue;
            for (int dy = 14; dy >= 2; dy -= 2) {
                BlockPos p = origin.offset(dx, dy, dz);
                if (!level.hasChunkAt(p)) continue;
                if (!Pathfinder.isStandable(level, p, false) || Pathfinder.isHazard(level, p) || Pathfinder.isWater(level, p)) continue;
                if (!SubjectiveWorldView.hasTrueVisualLine(bot, Vec3.atCenterOf(p))) continue;
                double score = (p.getY() - origin.getY()) * 2.5 + (isOnTrueOpenSurface(level, p) ? 24.0 : 0.0);
                if (score > bestScore) {
                    bestScore = score;
                    best = p.immutable();
                }
            }
        }
        return best;
    }

    private static void reactivelyPlugLavaBreach(ServerLevel level, AgentPlayer bot, BlockPos breachPos) {
        if (!placeCheapSolidBlockSafe(level, bot, breachPos)) {
            if (bot.getBoundingBox().intersects(new AABB(breachPos))) return;
            Inventory inv = bot.getInventory();
            int slot = HomesteadManager.findItemInInventory(inv, st -> st.getItem() instanceof BlockItem bi
                && bi.getBlock().defaultBlockState().isSolidRender()
                && !st.is(ItemTags.PLANKS) && !st.is(ItemTags.LOGS));
            if (slot >= 0) {
                int hot = HomesteadManager.promoteToHotbar(inv, slot);
                ItemStack st = inv.getItem(hot);
                if (st.getItem() instanceof BlockItem bi && level.getBlockState(breachPos).canBeReplaced()) {
                    BlockState placed = bi.getBlock().defaultBlockState();
                    level.setBlock(breachPos, placed, 3);
                    st.shrink(1);
                    bot.swing(InteractionHand.MAIN_HAND, true);
                    EphemeralBlockTracker.recordPlacedBlock(level, breachPos, placed, "lava_plug");
                }
            }
        }
    }

    /**
     * Strict Self-Collision-Safe Placement:
     * NEVER places a solid block intersecting Deepseek's own hitbox, and registers every placed block
     * in EphemeralBlockTracker so her own steps/pillars NEVER inflate Phi_anthro or trigger hidden-room alerts!
     */
    private static boolean placeCheapSolidBlockSafe(ServerLevel level, AgentPlayer bot, BlockPos pos) {
        if (!level.getBlockState(pos).canBeReplaced() || !CompatBridge.canEditClaim(bot, pos)) return false;
        if (bot.getBoundingBox().intersects(new AABB(pos))) return false;
        Inventory inv = bot.getInventory();
        int slot = HomesteadManager.findItemInInventory(inv, st ->
            st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE) || st.is(Items.DIRT)
                || st.is(Items.STONE) || st.is(Items.DEEPSLATE) || st.is(Items.NETHERRACK)
                || st.is(Items.ANDESITE) || st.is(Items.DIORITE) || st.is(Items.GRANITE) || st.is(Items.TUFF));
        if (slot < 0) {
            slot = HomesteadManager.findItemInInventory(inv, st -> st.is(ItemTags.PLANKS));
        }
        if (slot < 0) return false;
        int hot = HomesteadManager.promoteToHotbar(inv, slot);
        bot.getInventory().selected = hot;
        ItemStack st = inv.getItem(hot);
        if (st.getItem() instanceof BlockItem bi) {
            BlockState placed = bi.getBlock().defaultBlockState();
            level.setBlock(pos, placed, 3);
            st.shrink(1);
            bot.swing(InteractionHand.MAIN_HAND, true);
            EphemeralBlockTracker.recordPlacedBlock(level, pos, placed, "subterranean_step");
            return true;
        }
        return false;
    }

    private static int countCheapSolidBlocks(Inventory inv) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(Items.COBBLESTONE) || st.is(Items.COBBLED_DEEPSLATE) || st.is(Items.DIRT)
                || st.is(Items.STONE) || st.is(Items.DEEPSLATE) || st.is(Items.NETHERRACK)
                || st.is(Items.ANDESITE) || st.is(Items.DIORITE) || st.is(Items.GRANITE)
                || st.is(Items.TUFF) || st.is(ItemTags.PLANKS)) {
                total += st.getCount();
            }
        }
        return total;
    }

    private static void pickupDropsAtFeet(ServerLevel level, AgentPlayer bot, double r) {
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, bot.getBoundingBox().inflate(r, 2.5, r));
        for (ItemEntity ie : drops) {
            if (ie.isAlive() && !ie.hasPickUpDelay() && bot.distanceTo(ie) <= 2.6
                && !InventoryManager.wasRecentlyDroppedBySelf(ie.getUUID())) {
                if (!AutonomyEngine.canInventoryAccept(bot.getInventory(), ie.getItem())) {
                    HomesteadManager.ensureL2CapacityFor(bot, ie.getItem());
                }
                ie.playerTouch(bot);
            }
        }
    }

    private static void steerSmoothlyToward(
        AgentPlayer bot, GazeController gaze, Vec3 target, ChannelArbiter arbiter, String owner
    ) {
        steerSmoothlyToward(bot, gaze, target, arbiter, owner, false);
    }

    private static void steerSmoothlyToward(
        AgentPlayer bot, GazeController gaze, Vec3 target, ChannelArbiter arbiter, String owner, boolean sneak
    ) {
        Vec3 delta = target.subtract(bot.position());
        arbiter.submit(ChannelArbiter.Channel.MOVE, 68, 0, owner,
            () -> MovementExecutor.projectWorldMoveToInputs(bot, delta, false, sneak));
        arbiter.submit(ChannelArbiter.Channel.LOOK, 52, 0, owner + "_look",
            () -> gaze.trackPoint(bot, target.add(0, 0.4, 0), 0.7f, false));
    }

    private static void tryScoopWaterBucket(ServerLevel level, AgentPlayer bot, BlockPos waterPos) {
        if (!level.getFluidState(waterPos).isSource() || !level.getFluidState(waterPos).is(FluidTags.WATER)) return;
        if (bot.position().distanceTo(Vec3.atCenterOf(waterPos)) > 4.5) return;
        int bSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.BUCKET));
        if (bSlot < 0) return;
        int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), bSlot);
        bot.getInventory().selected = hot;
        level.setBlock(waterPos, Blocks.AIR.defaultBlockState(), 3);
        bot.getInventory().setItem(hot, new ItemStack(Items.WATER_BUCKET));
        bot.swing(InteractionHand.MAIN_HAND, true);
    }

    private static int findFireResistancePotionSlot(Inventory inv) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.is(Items.POTION)) continue;
            PotionContents pc = st.get(DataComponents.POTION_CONTENTS);
            if (pc == null) continue;
            for (var eff : pc.getAllEffects()) {
                if (eff.is(MobEffects.FIRE_RESISTANCE)) return i;
            }
        }
        return -1;
    }

    private static void equipBestToolForBlock(AgentPlayer bot, BlockState st) {
        Inventory inv = bot.getInventory();
        int slot = -1;
        if (st.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
            slot = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof PickaxeItem);
        } else if (st.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
            slot = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof ShovelItem);
        }
        if (slot >= 0) {
            inv.selected = HomesteadManager.promoteToHotbar(inv, slot);
        }
    }

    private static void maybePlaceLocalTorch(ServerLevel level, AgentPlayer bot) {
        BlockPos feet = bot.blockPosition();
        if (level.canSeeSky(feet)) return;
        if (Math.max(level.getBrightness(LightLayer.SKY, feet), level.getBrightness(LightLayer.BLOCK, feet)) >= 5) return;
        if (!level.getBlockState(feet).isAir()
            || !level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
            || !CompatBridge.canEditClaim(bot, feet)) return;
        int tSlot = HomesteadManager.findItemInInventory(bot.getInventory(), s -> s.is(Items.TORCH));
        if (tSlot < 0) return;
        int hot = HomesteadManager.promoteToHotbar(bot.getInventory(), tSlot);
        bot.getInventory().selected = hot;
        level.setBlock(feet, Blocks.TORCH.defaultBlockState(), 3);
        EphemeralBlockTracker.recordSelfCaveTorch(level, feet);
        bot.getInventory().getItem(hot).shrink(1);
        bot.swing(InteractionHand.MAIN_HAND, true);
    }

    private static boolean isPassable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.isAir() || st.getCollisionShape(level, pos).isEmpty();
    }

    private static int countNearbyOpenAir(ServerLevel level, BlockPos center, int r) {
        int air = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (level.getBlockState(center.offset(dx, dy, dz)).isAir()) air++;
                }
            }
        }
        return air;
    }
}
