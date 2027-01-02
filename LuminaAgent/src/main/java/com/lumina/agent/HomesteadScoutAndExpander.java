package com.lumina.agent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Spatial Topology, Station-Slot Solving, In-Place Envelope Expansion, and Terrain-Adaptive Homestead Scouting.
 * Extracted from {@link HomesteadManager} to isolate geometric & anthropic-field reasoning from stateful storage/audit logic.
 */
final class HomesteadScoutAndExpander {

    private HomesteadScoutAndExpander() {}

    static BlockPos localToWorld(BlockPos centerFloorAir, Direction outward, int u, int dy, int v) {
        Direction back = outward.getOpposite();
        Direction right = outward.getClockWise();
        return centerFloorAir.relative(right, u).relative(back, v).offset(0, dy, 0);
    }

    static Set<BlockPos> computeReservedWalkways(HomesteadManager.SiteSnapshot site) {
        HomesteadLayout.RoomVolume env = site.envelope();
        Set<BlockPos> set = new HashSet<>();
        BlockPos c = site.anchorPos();
        Direction out = site.outwardDir();
        int doorU = Math.max(env.uMin + 1, Math.min(env.uMax - 1, 0));
        int headTop = Math.min(env.dyMax - 1, env.dyMin + 1);
        for (int v = env.vMin - 1; v <= env.vMax - 1; v++) {
            for (int dy = env.dyMin; dy <= headTop; dy++) {
                set.add(localToWorld(c, out, doorU, dy, v));
            }
        }
        if (env.uMax - env.uMin >= 5 && env.vMin + 1 <= env.vMax - 1) {
            int crossV = env.vMin + 1;
            for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                for (int dy = env.dyMin; dy <= headTop; dy++) {
                    set.add(localToWorld(c, out, u, dy, crossV));
                }
            }
        }
        return set;
    }

    static boolean isSoftNaturalSoilBlock(BlockState st) {
        return st.is(BlockTags.DIRT)
            || st.is(Blocks.CLAY)
            || st.is(Blocks.FARMLAND)
            || st.is(Blocks.DIRT_PATH)
            || st.is(Blocks.SNOW_BLOCK)
            || st.is(Blocks.SOUL_SOIL);
    }

    static boolean isReusableNaturalWall(ServerLevel level, BlockPos pos, BlockState st) {
        if (st.isAir() || st.canBeReplaced()) return false;
        if (st.getBlock() instanceof FallingBlock) return false;
        if (st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES) || st.is(BlockTags.ICE)) return false;
        if (isSoftNaturalSoilBlock(st)) return false;
        if (SubjectiveWorldView.isFunctionalAnchorBlock(st) || SubjectiveWorldView.craftednessPrior(st) >= 0.5) return false;
        return st.isFaceSturdy(level, pos, Direction.UP);
    }

    private static boolean isOccupiedByOtherStation(HomesteadManager.SiteSnapshot site, BlockPos pos) {
        site.ensureDefaultsAndMigrate();
        if (site.hasStationAt(pos)) return true;
        return site.doorPos != null && site.doorPos.toPos().equals(pos);
    }

    static List<BlockPos> collectLiveStationPositions(ServerLevel level, HomesteadManager.SiteSnapshot site) {
        site.ensureDefaultsAndMigrate();
        List<BlockPos> out = new ArrayList<>();
        if (site.stations == null) return out;
        for (HomesteadLayout.StationRecord sr : site.stations) {
            if (sr == null || sr.pos == null) continue;
            BlockPos p = sr.pos.toPos();
            if (level.hasChunkAt(p) && !level.getBlockState(p).isAir()) {
                out.add(p);
            }
            if (sr.secondaryPos != null) {
                BlockPos ep = sr.secondaryPos.toPos();
                if (level.hasChunkAt(ep) && !level.getBlockState(ep).isAir()) {
                    out.add(ep);
                }
            }
        }
        return out;
    }

    @Nullable
    static BlockPos solveAccessibleStationSlot(
        ServerLevel level, HomesteadManager.SiteSnapshot site, Block stationBlock, @Nullable Direction bedFacing,
        int preferredU, int preferredV
    ) {
        HomesteadLayout.RoomVolume env = site.envelope();
        HomesteadLayout.StationFootprint fp = HomesteadLayout.footprintOf(stationBlock);
        boolean isBed = stationBlock instanceof BedBlock;
        boolean isStorage = stationBlock instanceof ChestBlock || stationBlock instanceof BarrelBlock;
        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        List<BlockPos> existingStations = collectLiveStationPositions(level, site);
        BlockPos best = null;
        double bestScore = -1e9;

        int dyLo = env.dyMin + fp.minDy();
        int dyHi = Math.min(env.dyMax - 1, env.dyMin + fp.maxDy());
        BlockState candidateState = stationBlock.defaultBlockState();

        for (int dy = dyLo; dy <= dyHi; dy++) {
            for (int u = env.uMin + 1; u <= env.uMax - 1; u++) {
                for (int v = env.vMin + 1; v <= env.vMax - 1; v++) {
                    BlockPos cand = localToWorld(center, out, u, dy, v);
                    if (isOccupiedByOtherStation(site, cand)
                        || site.isPendingPartitionPos(cand)
                        || site.isPendingPartitionPos(cand.below())) continue;
                    if (!HomesteadPlacementUtil.isClearOrReplaceable(level, cand)) continue;
                    BlockState belowSt = level.getBlockState(cand.below());
                    if (belowSt.getCollisionShape(level, cand.below()).isEmpty()) continue;

                    BlockState liveAbove = level.getBlockState(cand.above());
                    BlockState effectiveAbove = (dy == env.dyMax - 1 && (liveAbove.isAir() || liveAbove.canBeReplaced()))
                        ? Blocks.OAK_PLANKS.defaultBlockState()
                        : liveAbove;
                    if (!HomesteadLayout.canPlaceBlockAtColumn(level, cand, candidateState, belowSt, effectiveAbove)) {
                        continue;
                    }

                    BlockPos bedHead = (isBed && bedFacing != null) ? cand.relative(bedFacing) : null;
                    if (bedHead != null) {
                        if (isOccupiedByOtherStation(site, bedHead) || site.isPendingPartitionPos(bedHead)) continue;
                    }
                    if (!verifyFunctionalSlotAccessible(level, site, cand, fp, isBed ? bedFacing : null)) continue;

                    if (!HomesteadTopology.verifyGlobalPlacementInvariants(
                        level, env, center, out, existingStations, cand, candidateState, bedHead
                    )) {
                        continue;
                    }

                    boolean hugsWall = HomesteadLayout.isWallHuggingInterior(env, u, v);
                    double prefDist = Math.hypot(u - preferredU, v - preferredV);
                    boolean stacksOnStorage = isStorage
                        && (belowSt.getBlock() instanceof ChestBlock || belowSt.getBlock() instanceof BarrelBlock);
                    double columnBonus = stacksOnStorage ? 3.5 : 0.0;
                    double ceilingBarrelBonus = (stationBlock instanceof BarrelBlock && dy == env.dyMax - 1) ? 1.0 : 0.0;
                    double heightCost = (dy - env.dyMin) * 0.35;
                    double score = (hugsWall ? 4.0 : 0.0) + columnBonus + ceilingBarrelBonus - heightCost - prefDist * 0.40;
                    if (score > bestScore) {
                        bestScore = score;
                        best = cand.immutable();
                    }
                }
            }
        }
        return best;
    }

    static boolean verifyFunctionalSlotAccessible(
        ServerLevel level, HomesteadManager.SiteSnapshot site, BlockPos pos,
        HomesteadLayout.StationFootprint fp, @Nullable Direction bedFacing
    ) {
        Set<BlockPos> walkways = computeReservedWalkways(site);
        if (walkways.contains(pos)) return false;

        if (fp.needsOpenLidAbove()) {
            BlockPos above = pos.above();
            BlockState aboveSt = level.getBlockState(above);
            if (!aboveSt.isAir() && aboveSt.isRedstoneConductor(level, above)) return false;
        }
        if (bedFacing != null) {
            BlockPos head = pos.relative(bedFacing);
            if (walkways.contains(head)) return false;
            if (!HomesteadPlacementUtil.isClearOrReplaceable(level, pos)
                || !HomesteadPlacementUtil.isClearOrReplaceable(level, head)) return false;
            if (!HomesteadPlacementUtil.isClearOrReplaceable(level, pos.above())
                || !HomesteadPlacementUtil.isClearOrReplaceable(level, head.above())) return false;
            if (!level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)
                || !level.getBlockState(head.below()).isFaceSturdy(level, head.below(), Direction.UP)) {
                return false;
            }
        }
        return HomesteadTopology.findUnobstructedStandPos(level, pos, site.anchorPos(), null) != null;
    }

    static boolean tryPlanInPlaceExpansion(HomesteadManager hm, AgentPlayer bot, HomesteadManager.SiteSnapshot site) {
        HomesteadLayout.RoomVolume curEnv = site.envelope();
        ServerLevel level = bot.serverLevel();
        if (!site.dimension.equals(level.dimension().location().toString())) return false;
        if (!site.pendingPartitionClear.isEmpty()) return false;

        List<HomesteadLayout.ExpansionCandidate> candidates = HomesteadLayout.generateInPlaceExpansions(curEnv);
        if (candidates.isEmpty()) return false;

        BlockPos center = site.anchorPos();
        Direction out = site.outwardDir();
        SubjectiveWorldView wv = bot.getController().getWorldView();
        wv.invalidateAnthropicCacheNear(center, 16);

        HomesteadTopology.BreakCostEvaluator costEval = HomesteadTopology.liveEvaluator(level, bot, hm, true);
        HomesteadLayout.ExpansionCandidate bestCand = null;
        double bestScore = -1e9;

        for (HomesteadLayout.ExpansionCandidate cand : candidates) {
            HomesteadLayout.RoomVolume exp = cand.expanded();
            boolean valid = true;
            double prepCost = 0.0;
            int naturalWallReuse = 0;
            double maxAnthro = 0.0;

            for (int[] c : cand.oldPartitionCells()) {
                BlockPos p = localToWorld(center, out, c[0], c[1], c[2]);
                if (!level.hasChunkAt(p)) continue;
                BlockState pSt = level.getBlockState(p);
                if (pSt.isAir() || pSt.canBeReplaced()) continue;
                int breakTicks = costEval.breakTicks(p, pSt);
                if (breakTicks > HomesteadTopology.AFFORDABLE_CLEAR_TICKS) {
                    valid = false;
                    break;
                }
                prepCost += breakTicks / 25.0;
            }
            if (!valid) continue;

            for (int dy = exp.dyMin - 1; dy <= exp.dyMax && valid; dy++) {
                for (int u = exp.uMin; u <= exp.uMax && valid; u++) {
                    for (int v = exp.vMin; v <= exp.vMax; v++) {
                        if (curEnv.isWithinEnvelope(u, dy, v)) continue;
                        BlockPos wp = localToWorld(center, out, u, dy, v);
                        if (!CompatBridge.canEditClaim(bot, wp)) { valid = false; break; }
                        if (!wv.isKnownOrOpenSky(level, wp.getX(), wp.getY(), wp.getZ())) {
                            prepCost += 1.0;
                            continue;
                        }
                        BlockState st = level.getBlockState(wp);
                        if (Pathfinder.isWater(level, wp) || Pathfinder.isHazard(level, wp)) { valid = false; break; }
                        if (SubjectiveWorldView.isFunctionalAnchorBlock(st)
                            || SubjectiveWorldView.craftednessPrior(st) >= 0.85) {
                            if (!hm.isOwnedBlockPos(wp)) { valid = false; break; }
                        }
                        if (!hm.isOwnedBlockPos(wp) && SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, wp, st)) {
                            valid = false;
                            break;
                        }
                        maxAnthro = Math.max(maxAnthro, wv.sampleAnthropicPotential(level, wp));
                        if (maxAnthro >= 0.38) { valid = false; break; }
                        boolean isInterior = exp.isStrictlyInterior(u, dy, v);
                        boolean isWall = exp.isOnWall(u, dy, v);
                        if (isInterior && !st.isAir() && !st.canBeReplaced()) {
                            int breakTicks = costEval.breakTicks(wp, st);
                            if (breakTicks > HomesteadTopology.AFFORDABLE_CLEAR_TICKS) { valid = false; break; }
                            prepCost += Math.max(0.5, breakTicks / 25.0);
                        }
                        if (isWall && isReusableNaturalWall(level, wp, st)) naturalWallReuse++;
                    }
                }
            }
            if (!valid) continue;

            double dirBias = "RAISE_ROOF".equals(cand.label()) ? -2.0 : (cand.shiftsDoorway() ? -3.5 : 2.5);
            double corridorBonus = 0.0;
            if (!"RAISE_ROOF".equals(cand.label())) {
                Set<BlockPos> virtualOpen = new HashSet<>();
                for (int[] c : cand.oldPartitionCells()) {
                    virtualOpen.add(localToWorld(center, out, c[0], c[1], c[2]));
                }
                for (int u = exp.uMin + 1; u <= exp.uMax - 1; u++) {
                    for (int v = exp.vMin + 1; v <= exp.vMax - 1; v++) {
                        if (!curEnv.isWithinEnvelope(u, exp.dyMin, v)) {
                            virtualOpen.add(localToWorld(center, out, u, exp.dyMin, v));
                        }
                    }
                }
                Set<BlockPos> walkWithNewWing = HomesteadTopology.computeFloorWalkableGraph(
                    level, exp, center, out, null, virtualOpen
                );
                int connectedNewFloor = 0;
                for (int u = exp.uMin + 1; u <= exp.uMax - 1; u++) {
                    for (int v = exp.vMin + 1; v <= exp.vMax - 1; v++) {
                        if (!curEnv.isWithinEnvelope(u, exp.dyMin, v)
                            && walkWithNewWing.contains(localToWorld(center, out, u, exp.dyMin, v))) {
                            connectedNewFloor++;
                        }
                    }
                }
                corridorBonus = connectedNewFloor > 0 ? 5.0 : -4.5;
            }
            double score = 12.0 + dirBias + corridorBonus + Math.min(8.0, naturalWallReuse * 0.45) - prepCost * 0.22 - maxAnthro * 18.0;
            if (score > bestScore) {
                bestScore = score;
                bestCand = cand;
            }
        }

        if (bestCand == null) return false;
        HomesteadLayout.RoomVolume exp = bestCand.expanded();
        site.rooms.clear();
        site.rooms.add(exp);
        site.roofDy = exp.dyMax;
        for (int[] c : bestCand.oldPartitionCells()) {
            BlockPos wp = localToWorld(center, out, c[0], c[1], c[2]);
            if (!level.getBlockState(wp).isAir() && !site.isPendingPartitionPos(wp)) {
                site.pendingPartitionClear.add(new HomesteadManager.PosDto(wp));
            }
        }
        if (bestCand.shiftsDoorway() && site.doorPos != null) {
            BlockPos oldDoor = site.doorPos.toPos();
            if (!site.isPendingPartitionPos(oldDoor)) site.pendingPartitionClear.add(new HomesteadManager.PosDto(oldDoor));
            site.doorPos = null;
        }
        wv.invalidateAnthropicCacheNear(center, 16);
        AgentTelemetryProbe.record("HOMESTEAD", "ENVELOPE_EXPANDED", 0L,
            "dir=" + bestCand.label() + " spanU=" + exp.outerWidthU() + " spanV=" + exp.outerLengthV()
                + " h=" + exp.interiorHeight() + " oldPartition=" + site.pendingPartitionClear.size());
        return true;
    }

    @Nullable
    static AgentConfig.HomeNode findPrimaryOverworldHome() {
        List<AgentConfig.HomeNode> homes = HomeGravityField.list(HomeGravityField.OVERWORLD_DIM);
        AgentConfig.HomeNode best = null;
        for (AgentConfig.HomeNode h : homes) {
            if (h == null || h.name == null) continue;
            if ("homestead".equalsIgnoreCase(h.name) || HomeGravityField.SESSION_FALLBACK_NAME.equalsIgnoreCase(h.name)) {
                continue;
            }
            if (best == null || h.weight > best.weight) {
                best = h;
            }
        }
        return best;
    }

    @Nullable
    static BlockPos computeSuburbanReturnWaypoint(AgentPlayer bot) {
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.OVERWORLD_DIM.equals(level.dimension().location().toString())) return null;
        AgentConfig.HomeNode home = findPrimaryOverworldHome();
        if (home == null) return null;

        double minRing = Math.max(home.radius + 10.0, 32.0);
        double idealRing = Math.max(minRing + 22.0, 56.0);
        double maxRing = Math.max(idealRing + 54.0, 110.0);

        double dx = bot.getX() - (home.x + 0.5);
        double dz = bot.getZ() - (home.z + 0.5);
        double dist = Math.hypot(dx, dz);
        if (dist <= maxRing) return null;

        double ux = dx / Math.max(1.0, dist);
        double uz = dz / Math.max(1.0, dist);
        int tx = (int) Math.round((home.x + 0.5) + ux * idealRing);
        int tz = (int) Math.round((home.z + 0.5) + uz * idealRing);
        int ty = home.y;
        if (level.hasChunkAt(new BlockPos(tx, home.y, tz))) {
            double sy = Pathfinder.findBestSurfaceInColumn(level, tx, tz, home.y - 16, home.y + 20, home.y);
            if (!Double.isNaN(sy)) ty = (int) Math.floor(sy + 0.01);
        }
        return new BlockPos(tx, ty, tz);
    }

    @Nullable
    static HomesteadManager.SiteSnapshot scoutHomesteadSite(
        AgentPlayer bot, @Nullable BlockPos centerHint, @Nullable BlockPos avoidOldAnchor
    ) {
        ServerLevel level = bot.serverLevel();
        if (!HomeGravityField.OVERWORLD_DIM.equals(level.dimension().location().toString())) return null;

        AgentConfig.HomeNode primaryHome = findPrimaryOverworldHome();
        double minRing = primaryHome != null ? Math.max(primaryHome.radius + 10.0, 32.0) : 0.0;
        double idealRing = primaryHome != null ? Math.max(minRing + 22.0, 56.0) : 0.0;
        double maxRing = primaryHome != null ? Math.max(idealRing + 54.0, 110.0) : Double.MAX_VALUE;

        BlockPos searchOrigin = centerHint != null ? centerHint : bot.blockPosition();
        SubjectiveWorldView wv = bot.getController().getWorldView();

        BlockPos bestPos = null;
        Direction bestOut = Direction.SOUTH;
        double bestScore = -1e9;

        int minR = centerHint != null ? 0 : 6;
        int maxR = centerHint != null ? 24 : 44;
        long deadlineNs = System.nanoTime() + 1_500_000L; // Hard 1.5ms main-thread ceiling for homestead scouting

        for (int r = minR; r <= maxR; r += 4) {
            if (System.nanoTime() >= deadlineNs) break;
            int samples = r == 0 ? 1 : 12;
            for (int k = 0; k < samples; k++) {
                if ((k & 3) == 3 && System.nanoTime() >= deadlineNs) break;
                double ang = (2.0 * Math.PI * k) / samples;
                int cx = searchOrigin.getX() + (int) Math.round(Math.cos(ang) * r);
                int cz = searchOrigin.getZ() + (int) Math.round(Math.sin(ang) * r);
                if (!level.hasChunkAt(new BlockPos(cx, searchOrigin.getY(), cz))) continue;

                if (avoidOldAnchor != null && avoidOldAnchor.distToCenterSqr(cx + 0.5, avoidOldAnchor.getY(), cz + 0.5) < 24.0 * 24.0) {
                    continue;
                }

                double distToHome = primaryHome != null
                    ? Math.hypot((cx + 0.5) - (primaryHome.x + 0.5), (cz + 0.5) - (primaryHome.z + 0.5))
                    : 0.0;
                if (primaryHome != null && (distToHome < minRing || distToHome > maxRing + 12.0)) {
                    continue;
                }

                double surf = Pathfinder.findBestSurfaceInColumn(level, cx, cz, searchOrigin.getY() - 10, searchOrigin.getY() + 10, searchOrigin.getY());
                if (Double.isNaN(surf)) continue;
                int baseY = (int) Math.floor(surf + 0.01);
                BlockPos cand = new BlockPos(cx, baseY, cz);

                if (!CompatBridge.canEditClaim(bot, cand)) continue;
                double anthro = wv.sampleAnthropicPotential(level, cand);
                if (anthro >= 0.22) continue;

                for (Direction candOut : Direction.Plane.HORIZONTAL) {
                    boolean validPad = true;
                    int prepCost = 0;
                    int naturalWallReuse = 0;
                    for (int u = -2; u <= 2 && validPad; u++) {
                        for (int v = -3; v <= 2; v++) {
                            if (v == -3 && u != 0) continue;
                            BlockPos ground = localToWorld(cand, candOut, u, -1, v);
                            BlockPos air0 = localToWorld(cand, candOut, u, 0, v);
                            BlockPos air1 = localToWorld(cand, candOut, u, 1, v);
                            if (!CompatBridge.canEditClaim(bot, air0)
                                || Pathfinder.isWater(level, ground) || Pathfinder.isWater(level, air0)
                                || Pathfinder.isHazard(level, ground) || Pathfinder.isHazard(level, air0)) {
                                validPad = false;
                                break;
                            }
                            BlockState gs = level.getBlockState(ground);
                            BlockState a0 = level.getBlockState(air0);
                            BlockState a1 = level.getBlockState(air1);
                            if (gs.getBlock() instanceof FallingBlock
                                && level.getBlockState(ground.below()).isAir()) {
                                validPad = false;
                                break;
                            }
                            if (SubjectiveWorldView.isFunctionalAnchorBlock(a0) || SubjectiveWorldView.isFunctionalAnchorBlock(a1)
                                || SubjectiveWorldView.craftednessPrior(a0) >= 0.85 || SubjectiveWorldView.craftednessPrior(a1) >= 0.85) {
                                validPad = false;
                                break;
                            }
                            if (gs.isAir() || gs.canBeReplaced()) prepCost += 1;

                            boolean isPerimeterWall = (Math.abs(u) == 2 || v == 2) && !(u == 0 && v == -2) && v >= -2;
                            if (isPerimeterWall && isReusableNaturalWall(level, air0, a0)) {
                                naturalWallReuse++;
                                if (isReusableNaturalWall(level, air1, a1)) naturalWallReuse++;
                                continue;
                            }
                            if (!a0.isAir() && !a0.canBeReplaced()) {
                                if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, air0, a0)) {
                                    validPad = false;
                                    break;
                                }
                                prepCost += a0.is(BlockTags.LOGS) ? 2 : 1;
                            }
                            if (!a1.isAir() && !a1.canBeReplaced()) {
                                if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, air1, a1)) {
                                    validPad = false;
                                    break;
                                }
                                prepCost += a1.is(BlockTags.LOGS) ? 2 : 1;
                            }
                            if (prepCost > 26) {
                                validPad = false;
                                break;
                            }
                        }
                    }
                    if (!validPad) continue;

                    double homeRingBonus = primaryHome != null
                        ? UtilityCurves.bell(distToHome, idealRing, 28.0) * 14.0
                        : 0.0;
                    double distPenalty = Math.sqrt(cand.distSqr(searchOrigin)) * 0.04;
                    double cliffBonus = Math.min(8.0, naturalWallReuse * 0.55);
                    double score = 14.0 + homeRingBonus + cliffBonus - prepCost * 0.35 - anthro * 15.0 - distPenalty;
                    if (score > bestScore) {
                        bestScore = score;
                        bestPos = cand;
                        bestOut = candOut;
                    }
                }
            }
        }

        if (bestPos == null) return null;
        HomesteadLayout.RoomVolume chosenEnv = growFreeAspectInitialEnvelope(level, bot, wv, bestPos, bestOut);
        HomesteadManager.SiteSnapshot snap = new HomesteadManager.SiteSnapshot();
        snap.established = true;
        snap.dimension = HomeGravityField.primaryHomeDim();
        snap.anchorX = bestPos.getX();
        snap.anchorY = bestPos.getY();
        snap.anchorZ = bestPos.getZ();
        snap.facing = bestOut.getName().toUpperCase();
        snap.halfWidthU = Math.max(Math.abs(chosenEnv.uMin), Math.abs(chosenEnv.uMax));
        snap.frontDepthV = Math.abs(chosenEnv.vMin);
        snap.backDepthV = chosenEnv.vMax;
        snap.roofDy = chosenEnv.dyMax;
        snap.reuseNaturalWalls = true;
        snap.rooms.clear();
        snap.rooms.add(chosenEnv);
        snap.ensureDefaultsAndMigrate();
        return snap;
    }

    private static HomesteadLayout.RoomVolume growFreeAspectInitialEnvelope(
        ServerLevel level, AgentPlayer bot, SubjectiveWorldView wv, BlockPos anchor, Direction out
    ) {
        int uMin = -2, uMax = 2, vMin = -2, vMax = 2;
        int maxInitialSpan = 6;
        boolean grew = true;
        while (grew) {
            grew = false;
            int[][] proposals = {
                {uMin - 1, uMax, vMin, vMax},
                {uMin, uMax + 1, vMin, vMax},
                {uMin, uMax, vMin, vMax + 1}
            };
            int bestIdx = -1;
            int bestCost = 5;
            for (int i = 0; i < proposals.length; i++) {
                int nuMin = proposals[i][0], nuMax = proposals[i][1];
                int nvMin = proposals[i][2], nvMax = proposals[i][3];
                if (nuMax - nuMin > maxInitialSpan || nvMax - nvMin > maxInitialSpan) continue;
                int stripCost = scoreFreeStrip(level, bot, wv, anchor, out, uMin, uMax, vMin, vMax, nuMin, nuMax, nvMin, nvMax);
                if (stripCost >= 0 && stripCost < bestCost) {
                    bestCost = stripCost;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                uMin = proposals[bestIdx][0];
                uMax = proposals[bestIdx][1];
                vMin = proposals[bestIdx][2];
                vMax = proposals[bestIdx][3];
                grew = true;
            }
        }
        return new HomesteadLayout.RoomVolume("core", "CORE_LIVING", uMin, uMax, 0, 3, vMin, vMax);
    }

    private static int scoreFreeStrip(
        ServerLevel level, AgentPlayer bot, SubjectiveWorldView wv, BlockPos anchor, Direction out,
        int oldUMin, int oldUMax, int oldVMin, int oldVMax,
        int newUMin, int newUMax, int newVMin, int newVMax
    ) {
        int prepCost = 0;
        for (int u = newUMin; u <= newUMax; u++) {
            for (int v = newVMin; v <= newVMax; v++) {
                if (u >= oldUMin && u <= oldUMax && v >= oldVMin && v <= oldVMax) continue;
                BlockPos ground = localToWorld(anchor, out, u, -1, v);
                BlockPos a0 = localToWorld(anchor, out, u, 0, v);
                BlockPos a1 = localToWorld(anchor, out, u, 1, v);
                if (!CompatBridge.canEditClaim(bot, a0)
                    || Pathfinder.isWater(level, ground) || Pathfinder.isWater(level, a0)
                    || Pathfinder.isHazard(level, ground) || Pathfinder.isHazard(level, a0)) {
                    return -1;
                }
                if (wv.sampleAnthropicPotential(level, a0) >= 0.22) return -1;
                BlockState gs = level.getBlockState(ground);
                BlockState s0 = level.getBlockState(a0);
                BlockState s1 = level.getBlockState(a1);
                if (SubjectiveWorldView.isFunctionalAnchorBlock(s0) || SubjectiveWorldView.isFunctionalAnchorBlock(s1)
                    || SubjectiveWorldView.craftednessPrior(s0) >= 0.85 || SubjectiveWorldView.craftednessPrior(s1) >= 0.85) {
                    return -1;
                }
                if (gs.isAir() || gs.canBeReplaced()) prepCost++;
                boolean isOuterWall = (u == newUMin || u == newUMax || v == newVMin || v == newVMax);
                if (isOuterWall && isReusableNaturalWall(level, a0, s0)) continue;
                if (!s0.isAir() && !s0.canBeReplaced()) {
                    if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, a0, s0)) return -1;
                    prepCost++;
                }
                if (!s1.isAir() && !s1.canBeReplaced()) {
                    if (SensitiveAuditManager.isProtectedFromAutonomousBreak(level, bot, a1, s1)) return -1;
                    prepCost++;
                }
            }
        }
        return prepCost;
    }
}
