package com.lumina.agent;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit tests for LuminaAgent's generalized subterranean perception & topology layer:
 * - LocalVoxelGrid 33x25x33 2-bit packing & zero-copy toroidal sliding window
 * - 3D Amanatides-Woo DDA strict zero-X-Ray ray termination
 * - Optical Frontier extraction & Next-Best-View (NBV) angular gain (including vertical shafts)
 * - CaveTopologyGraph sparse node merging, loop closure, Dijkstra sky backtracking & edge cooldown rerouting
 */
public class SubterraneanPerceptionTest {

    @Test
    void voxelGridToroidalSlidingPreservesOverlapAndClearsNewSlices() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(100, 40, -50);

        // Populate a cell that remains inside the window after shifting (+3, -2, +4)
        grid.setState(102, 39, -48, LocalVoxelGrid.STATE_FREE);
        // Populate a cell on the trailing edge that exits the window after shifting +3 in X
        grid.setState(84, 40, -50, LocalVoxelGrid.STATE_OCCUPIED);
        // Populate a hazard cell inside overlap
        grid.setState(105, 42, -46, LocalVoxelGrid.STATE_HAZARD);

        grid.recenter(103, 38, -46);

        assertTrue(grid.inBounds(102, 39, -48));
        assertEquals(LocalVoxelGrid.STATE_FREE, grid.getState(102, 39, -48), "Retained FREE voxel must survive slide");
        assertEquals(LocalVoxelGrid.STATE_HAZARD, grid.getState(105, 42, -46), "Retained HAZARD voxel must survive slide");
        assertFalse(grid.inBounds(84, 40, -50), "Exited trailing voxel must be out of bounds");
        // The newly entered leading-edge coordinate shares the toroidal ring slot with exited 84 -> must be cleared to UNKNOWN!
        assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(117, 40, -50), "Newly entered slice must be reset to UNKNOWN");

        // Large teleport >= window size resets entire grid
        grid.recenter(200, 40, -50);
        assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(200, 40, -50));
    }

    @Test
    void ddaRayStrictlyTerminatesOnOpaqueWallZeroXRay() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, 64, 0);

        Set<BlockPos> queried = new HashSet<>();
        // Solid opaque wall at x = 4; hidden cave/ore at x = 5..10 MUST NEVER be queried or revealed!
        LocalVoxelGrid.VoxelClassifier wallAtX4 = (wx, wy, wz) -> {
            queried.add(new BlockPos(wx, wy, wz));
            if (wx == 4) return LocalVoxelGrid.CLASSIFY_OPAQUE_OCCUPIED;
            return LocalVoxelGrid.CLASSIFY_FREE;
        };

        grid.castRayDDA(0.5, 64.75, 0.5, 1.0, 0.0, 0.0, 14.0, wallAtX4);

        for (int x = 0; x <= 3; x++) {
            assertEquals(LocalVoxelGrid.STATE_FREE, grid.getState(x, 64, 0), "Air before wall should be FREE at x=" + x);
        }
        assertEquals(LocalVoxelGrid.STATE_OCCUPIED, grid.getState(4, 64, 0), "Wall face at x=4 should be OCCUPIED");
        for (int x = 5; x <= 12; x++) {
            assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(x, 64, 0), "Space behind wall must remain UNKNOWN at x=" + x);
            assertFalse(queried.contains(new BlockPos(x, 64, 0)), "Zero-X-Ray: classifier must NEVER be called behind opaque wall at x=" + x);
        }
    }

    @Test
    void ddaPassesThroughUpToTwoGlassPanesAndStopsOnLava() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, 64, 0);

        LocalVoxelGrid.VoxelClassifier glassAndLava = (wx, wy, wz) -> {
            if (wx == 2 || wx == 4) return LocalVoxelGrid.CLASSIFY_TRANSPARENT_OCCUPIED;
            if (wx == 6) return LocalVoxelGrid.CLASSIFY_OPAQUE_HAZARD;
            return LocalVoxelGrid.CLASSIFY_FREE;
        };

        grid.castRayDDA(0.5, 64.5, 0.5, 1.0, 0.0, 0.0, 12.0, glassAndLava);

        assertEquals(LocalVoxelGrid.STATE_OCCUPIED, grid.getState(2, 64, 0));
        assertEquals(LocalVoxelGrid.STATE_FREE, grid.getState(3, 64, 0));
        assertEquals(LocalVoxelGrid.STATE_OCCUPIED, grid.getState(4, 64, 0));
        assertEquals(LocalVoxelGrid.STATE_FREE, grid.getState(5, 64, 0));
        assertEquals(LocalVoxelGrid.STATE_HAZARD, grid.getState(6, 64, 0));
        assertEquals(LocalVoxelGrid.STATE_UNKNOWN, grid.getState(7, 64, 0), "Ray must terminate on opaque lava");
    }

    @Test
    void nbvDetectsUpwardChimneyOpticalFrontierAndStandableFrontiers() {
        LocalVoxelGrid grid = new LocalVoxelGrid();
        grid.recenter(0, 30, 0);

        // Enclose horizontal walls around (0, 30, 0) while leaving vertical shaft open upwards (y=30..35)
        for (int y = 30; y <= 34; y++) {
            grid.setState(0, y, 0, LocalVoxelGrid.STATE_FREE);
            grid.setState(1, y, 0, LocalVoxelGrid.STATE_OCCUPIED);
            grid.setState(-1, y, 0, LocalVoxelGrid.STATE_OCCUPIED);
            grid.setState(0, y, 1, LocalVoxelGrid.STATE_OCCUPIED);
            grid.setState(0, y, -1, LocalVoxelGrid.STATE_OCCUPIED);
        }
        grid.setState(0, 29, 0, LocalVoxelGrid.STATE_OCCUPIED);
        // Leave y=35..38 UNKNOWN directly above (0, 34, 0) -> pure upward Optical Frontier!
        assertTrue(grid.isOpticalFrontier(0, 34, 0));
        assertFalse(grid.isOpticalFrontier(0, 31, 0), "Fully enclosed shaft interior is not a frontier");

        LocalVoxelGrid.NbvResult nbv = grid.computeNextBestView(0.5, 30.75, 0.5, 8);
        assertTrue(nbv.opticalFrontierCount() >= 1);
        assertTrue(nbv.bestPitchDeg() < -25.0f, "NBV should look UP toward chimney opening, got pitch=" + nbv.bestPitchDeg());

        // Also place a standable horizontal cave ledge opening at (3, 30, 0) with floor at y=29 and UNKNOWN beyond
        grid.setState(3, 29, 0, LocalVoxelGrid.STATE_OCCUPIED);
        grid.setState(3, 30, 0, LocalVoxelGrid.STATE_FREE);
        List<BlockPos> standable = grid.extractStandableOpticalFrontiers(new BlockPos(0, 30, 0), 8, 4, true);
        assertFalse(standable.isEmpty());
        assertEquals(new BlockPos(3, 30, 0), standable.get(0));
    }

    @Test
    void caveTopologyGraphBacktracksToSkyAndReroutesAroundFailedEdge() {
        CaveTopologyGraph graph = new CaveTopologyGraph();
        long t = 1_000L;

        // Build a diamond loop: SkyExit (0,64,0) -> A (8,60,0) -> Deep (16,56,0) and alternate SkyExit -> B (8,60,8) -> Deep
        graph.observePosition(new BlockPos(0, 64, 0), true, 4, 0.05f, false, t);
        graph.observePosition(new BlockPos(8, 60, 0), false, 2, 0.05f, false, t + 100);
        graph.observePosition(new BlockPos(16, 56, 0), false, 0, 0.05f, false, t + 200);
        // Walk back via alternate branch B
        graph.observePosition(new BlockPos(8, 60, 8), false, 18, 0.05f, false, t + 300);
        graph.observePosition(new BlockPos(0, 64, 0), true, 2, 0.05f, false, t + 400);

        List<BlockPos> exitRoute = graph.findRouteToNearestSkyAccess(new BlockPos(16, 56, 0), t + 500);
        assertFalse(exitRoute.isEmpty(), "Should find route back to sky exit");
        assertEquals(new BlockPos(0, 64, 0), exitRoute.get(exitRoute.size() - 1));

        // Block direct edge Deep <-> A -> Dijkstra must smoothly reroute via B!
        graph.markEdgeFailed(new BlockPos(16, 56, 0), new BlockPos(8, 60, 0), 60_000L, t + 500);
        List<BlockPos> rerouted = graph.findRouteToNearestSkyAccess(new BlockPos(16, 56, 0), t + 600);
        assertEquals(2, rerouted.size());
        assertEquals(new BlockPos(8, 60, 8), rerouted.get(0), "Must reroute via alternate branch B");
        assertEquals(new BlockPos(0, 64, 0), rerouted.get(1));

        // Best residual frontier query from Deep should point to high-frontier node B (18 frontiers)
        List<BlockPos> frontierRoute = graph.findRouteToBestFrontier(new BlockPos(16, 56, 0), t + 600, true);
        assertFalse(frontierRoute.isEmpty());
        assertEquals(new BlockPos(8, 60, 8), frontierRoute.get(frontierRoute.size() - 1));
    }

    @Test
    void compactHitboxPhysicsMathConfirmsTwoBlockStairAndSingleCeilingPillar() {
        double compactHeight = Pathfinder.ENTITY_HEIGHT; // 0.90m
        assertEquals(0.90, compactHeight, 1e-6);
        // Standing at y=0, clearing y+1 gives [0.0, 2.0) = 2.0m headroom.
        // Jumping to feet=1.05 puts head at 1.95 < 2.0, clearing a full 1.0m block placement beneath feet without breaking y+2!
        double requiredFeetY = 1.05;
        assertTrue(requiredFeetY + compactHeight < 2.0, "0.90m hitbox must clear y+1.05 inside 2-block vertical envelope");
    }
}
