package com.lumina.agent;

import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Far-Field Sparse Global Cave Topology Graph (GBPlanner2 / TARE inspired).
 *
 * <p>Owned by {@link SubjectiveWorldView} so all subsystems (AutonomyEngine, FoodProvisioner,
 * Follow, Combat retreat, BridgeServer telemetry) share a single persistent subterranean spatial memory.
 * Compresses explored 3D space beyond the 33x25x33 {@link LocalVoxelGrid} into sparse nodes (~6.5m spacing)
 * and weighted edges, enabling zero-X-Ray Dijkstra backtracking to sky exits or unexhausted Optical Frontiers.</p>
 */
public final class CaveTopologyGraph {

    public static final double NODE_MERGE_RADIUS = 6.5;
    public static final double LOOP_CLOSURE_RADIUS = 10.5;
    public static final double MAX_EDGE_LINK_RADIUS = 16.0;
    public static final int MAX_NODES = 512;

    public static final class CaveEdge {
        public final int toId;
        public final double cost;
        public final boolean requiresMutation;
        public long blockedUntilMs;

        public CaveEdge(int toId, double cost, boolean requiresMutation) {
            this.toId = toId;
            this.cost = cost;
            this.requiresMutation = requiresMutation;
            this.blockedUntilMs = 0L;
        }
    }

    public static final class CaveNode {
        public final int id;
        public final BlockPos pos;
        public boolean hasSkyAccess;
        public int residualFrontiers;
        public long lastVisitedMs;
        public float avgAnthropicPhi;
        public final List<CaveEdge> edges = new ArrayList<>(4);

        public CaveNode(int id, BlockPos pos, boolean hasSkyAccess, int residualFrontiers, float avgAnthropicPhi, long nowMs) {
            this.id = id;
            this.pos = pos.immutable();
            this.hasSkyAccess = hasSkyAccess;
            this.residualFrontiers = Math.max(0, residualFrontiers);
            this.avgAnthropicPhi = avgAnthropicPhi;
            this.lastVisitedMs = nowMs;
        }
    }

    private final Map<Integer, CaveNode> nodes = new HashMap<>(64);
    private int nextId = 1;
    private int activeNodeId = -1;

    public void clear() {
        nodes.clear();
        nextId = 1;
        activeNodeId = -1;
    }

    public int getNodeCount() {
        return nodes.size();
    }

    public int getSkyNodeCount() {
        int c = 0;
        for (CaveNode n : nodes.values()) {
            if (n.hasSkyAccess) c++;
        }
        return c;
    }

    @Nullable
    public CaveNode getActiveNode() {
        return activeNodeId >= 0 ? nodes.get(activeNodeId) : null;
    }

    /**
     * Records the bot's current observed pose into the sparse topology graph.
     * Merges into an existing nearby node or allocates a new node with automatic loop closure.
     */
    public CaveNode observePosition(
        BlockPos pos, boolean hasSkyAccess, int localOpticalFrontiers, float anthropicPhi, boolean traversedWithMutation, long nowMs
    ) {
        CaveNode nearest = findNearestNode(pos, NODE_MERGE_RADIUS, 3);
        if (nearest != null) {
            nearest.lastVisitedMs = nowMs;
            nearest.hasSkyAccess = nearest.hasSkyAccess || hasSkyAccess;
            nearest.residualFrontiers = Math.max(0, localOpticalFrontiers);
            nearest.avgAnthropicPhi = anthropicPhi;
            if (activeNodeId >= 0 && activeNodeId != nearest.id) {
                CaveNode prev = nodes.get(activeNodeId);
                if (prev != null && prev.pos.distSqr(nearest.pos) <= MAX_EDGE_LINK_RADIUS * MAX_EDGE_LINK_RADIUS) {
                    linkBidirectional(prev, nearest, traversedWithMutation);
                }
            }
            activeNodeId = nearest.id;
            return nearest;
        }

        if (nodes.size() >= MAX_NODES) {
            evictOldestNonSkyNode(pos);
        }

        CaveNode created = new CaveNode(nextId++, pos, hasSkyAccess, localOpticalFrontiers, anthropicPhi, nowMs);
        nodes.put(created.id, created);

        // Link to previous active node (temporal trajectory continuity)
        if (activeNodeId >= 0) {
            CaveNode prev = nodes.get(activeNodeId);
            if (prev != null && prev.pos.distSqr(created.pos) <= MAX_EDGE_LINK_RADIUS * MAX_EDGE_LINK_RADIUS) {
                linkBidirectional(prev, created, traversedWithMutation);
            }
        }

        // Spatial loop closure: connect up to 2 nearby nodes within LOOP_CLOSURE_RADIUS
        List<CaveNode> closeCandidates = new ArrayList<>();
        double loopSq = LOOP_CLOSURE_RADIUS * LOOP_CLOSURE_RADIUS;
        for (CaveNode other : nodes.values()) {
            if (other.id == created.id || other.id == activeNodeId) continue;
            if (other.pos.distSqr(created.pos) <= loopSq && Math.abs(other.pos.getY() - created.pos.getY()) <= 5) {
                closeCandidates.add(other);
            }
        }
        closeCandidates.sort(Comparator.comparingDouble(n -> n.pos.distSqr(created.pos)));
        int closed = 0;
        for (CaveNode other : closeCandidates) {
            linkBidirectional(created, other, false);
            if (++closed >= 2) break;
        }

        activeNodeId = created.id;
        return created;
    }

    /** Temporarily penalizes edges connecting two positions when traversal fails. */
    public void markEdgeFailed(BlockPos from, BlockPos to, long cooldownMs, long nowMs) {
        CaveNode a = findNearestNode(from, 8.0, 5);
        CaveNode b = findNearestNode(to, 8.0, 5);
        if (a == null || b == null || a.id == b.id) return;
        for (CaveEdge e : a.edges) {
            if (e.toId == b.id) e.blockedUntilMs = nowMs + cooldownMs;
        }
        for (CaveEdge e : b.edges) {
            if (e.toId == a.id) e.blockedUntilMs = nowMs + cooldownMs;
        }
    }

    /**
     * Dijkstra shortest path from {@code from} to the nearest known sky-accessible node.
     * Returns ordered waypoint list (excluding starting node if already close), or empty if unreachable.
     */
    public List<BlockPos> findRouteToNearestSkyAccess(BlockPos from, long nowMs) {
        CaveNode start = findNearestNode(from, MAX_EDGE_LINK_RADIUS, 10);
        if (start == null) return List.of();
        if (start.hasSkyAccess) return List.of(start.pos);

        DijkstraResult res = runDijkstra(start.id, nowMs);
        CaveNode bestTarget = null;
        double bestDist = Double.POSITIVE_INFINITY;
        for (CaveNode n : nodes.values()) {
            if (!n.hasSkyAccess) continue;
            Double d = res.dist.get(n.id);
            if (d != null && d < bestDist) {
                bestDist = d;
                bestTarget = n;
            }
        }
        return bestTarget != null ? reconstruct(start.id, bestTarget.id, res.prev) : List.of();
    }

    /**
     * Finds the highest-value unexplored Optical Frontier node reachable on the global topology graph.
     * Balances frontier information gain against Dijkstra travel cost (and elevation gain when escaping).
     */
    public List<BlockPos> findRouteToBestFrontier(BlockPos from, long nowMs, boolean preferHigher) {
        CaveNode start = findNearestNode(from, MAX_EDGE_LINK_RADIUS, 10);
        if (start == null) return List.of();

        DijkstraResult res = runDijkstra(start.id, nowMs);
        CaveNode bestTarget = null;
        double bestScore = 0.0;
        for (CaveNode n : nodes.values()) {
            if (n.id == start.id || n.residualFrontiers <= 0) continue;
            Double cost = res.dist.get(n.id);
            if (cost == null || cost > 180.0) continue;
            double elevBonus = preferHigher ? Math.max(-4.0, (n.pos.getY() - from.getY()) * 0.65) : 0.0;
            double score = (n.residualFrontiers + elevBonus) / (1.0 + 0.08 * cost);
            if (score > bestScore) {
                bestScore = score;
                bestTarget = n;
            }
        }
        return bestTarget != null ? reconstruct(start.id, bestTarget.id, res.prev) : List.of();
    }

    /** Returns Euclidean distance to the nearest remembered sky-access node, or -1 if none recorded. */
    public double getNearestSkyNodeDistance(BlockPos from) {
        double bestSq = Double.POSITIVE_INFINITY;
        for (CaveNode n : nodes.values()) {
            if (!n.hasSkyAccess) continue;
            double dSq = n.pos.distSqr(from);
            if (dSq < bestSq) bestSq = dSq;
        }
        return Double.isFinite(bestSq) ? Math.sqrt(bestSq) : -1.0;
    }

    @Nullable
    public CaveNode findNearestNode(BlockPos pos, double maxHorizDist, int maxDy) {
        CaveNode best = null;
        double bestSq = maxHorizDist * maxHorizDist;
        for (CaveNode n : nodes.values()) {
            if (Math.abs(n.pos.getY() - pos.getY()) > maxDy) continue;
            double dx = n.pos.getX() - pos.getX();
            double dz = n.pos.getZ() - pos.getZ();
            double hSq = dx * dx + dz * dz;
            if (hSq <= bestSq) {
                bestSq = hSq;
                best = n;
            }
        }
        return best;
    }

    private void linkBidirectional(CaveNode a, CaveNode b, boolean requiresMutation) {
        double dx = a.pos.getX() - b.pos.getX();
        double dy = a.pos.getY() - b.pos.getY();
        double dz = a.pos.getZ() - b.pos.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double cost = Math.max(1.0, dist + Math.abs(dy) * 0.45 + (requiresMutation ? 6.0 : 0.0));
        addEdgeIfAbsent(a, b.id, cost, requiresMutation);
        addEdgeIfAbsent(b, a.id, cost, requiresMutation);
    }

    private static void addEdgeIfAbsent(CaveNode from, int toId, double cost, boolean requiresMutation) {
        for (CaveEdge e : from.edges) {
            if (e.toId == toId) return;
        }
        from.edges.add(new CaveEdge(toId, cost, requiresMutation));
    }

    private void evictOldestNonSkyNode(BlockPos currentPos) {
        CaveNode victim = null;
        double worstScore = Double.POSITIVE_INFINITY;
        for (CaveNode n : nodes.values()) {
            if (n.id == activeNodeId) continue;
            // Strongly protect sky-access exits & recently visited nodes
            double skyProtect = n.hasSkyAccess ? 1e9 : 0.0;
            double distPenalty = -Math.sqrt(n.pos.distSqr(currentPos)) * 100.0;
            double score = n.lastVisitedMs + skyProtect + distPenalty;
            if (score < worstScore) {
                worstScore = score;
                victim = n;
            }
        }
        if (victim == null) return;
        int vid = victim.id;
        nodes.remove(vid);
        for (CaveNode other : nodes.values()) {
            other.edges.removeIf(e -> e.toId == vid);
        }
    }

    private record DijkstraEntry(int id, double dist) implements Comparable<DijkstraEntry> {
        @Override
        public int compareTo(DijkstraEntry o) {
            return Double.compare(this.dist, o.dist);
        }
    }

    private record DijkstraResult(Map<Integer, Double> dist, Map<Integer, Integer> prev) {}

    private DijkstraResult runDijkstra(int startId, long nowMs) {
        Map<Integer, Double> dist = new HashMap<>();
        Map<Integer, Integer> prev = new HashMap<>();
        PriorityQueue<DijkstraEntry> pq = new PriorityQueue<>();
        dist.put(startId, 0.0);
        pq.add(new DijkstraEntry(startId, 0.0));

        while (!pq.isEmpty()) {
            DijkstraEntry cur = pq.poll();
            Double known = dist.get(cur.id);
            if (known == null || cur.dist > known + 1e-6) continue;
            CaveNode node = nodes.get(cur.id);
            if (node == null) continue;
            for (CaveEdge e : node.edges) {
                if (e.blockedUntilMs > nowMs) continue;
                double nd = cur.dist + e.cost;
                Double prevD = dist.get(e.toId);
                if (prevD == null || nd < prevD) {
                    dist.put(e.toId, nd);
                    prev.put(e.toId, cur.id);
                    pq.add(new DijkstraEntry(e.toId, nd));
                }
            }
        }
        return new DijkstraResult(dist, prev);
    }

    private List<BlockPos> reconstruct(int startId, int targetId, Map<Integer, Integer> prev) {
        List<BlockPos> path = new ArrayList<>();
        Integer cur = targetId;
        int guard = 0;
        while (cur != null && cur != startId && guard++ < MAX_NODES) {
            CaveNode n = nodes.get(cur);
            if (n != null) path.add(n.pos);
            cur = prev.get(cur);
        }
        Collections.reverse(path);
        return path;
    }
}
