package com.lumina.agent;

import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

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
    public static final double MAX_DROP_LINK_RADIUS = 28.0;
    public static final int MAX_NODES = 512;

    /** Summary of the shortest directed homing path from a cave node to any sky-accessible exit. */
    public record HomingEstimate(boolean reachable, double directedCost, double estimatedMutationDurability) {
        public static final HomingEstimate UNREACHABLE = new HomingEstimate(false, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
    }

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

    /**
     * Pure continuous natural-cave openness/scale productivity prior G_cave in [0, 1]:
     * Larger connected subterranean caverns expose orders of magnitude more free ore wall surface per pickaxe
     * durability than blind shaft digging, acting as an MVT patch-productivity prior (100% zero-X-Ray).
     */
    public static double computeCaveScalePrior(
        boolean subterranean, int connectedSubterraneanNodes, int connectedOpenFrontiers
    ) {
        if (!subterranean || connectedSubterraneanNodes <= 0) return 0.0;
        double fTerm = UtilityCurves.saturate(Math.max(0, connectedOpenFrontiers), 18.0);
        double nTerm = UtilityCurves.saturate(Math.max(0, connectedSubterraneanNodes), 8.0);
        return UtilityCurves.clamp01(0.55 * fTerm + 0.45 * nTerm);
    }

    /**
     * Computes G_cave strictly over the currently connected subterranean component around {@code origin}
     * (prevents distant old caves from polluting a newly dug 1-block pit; O(V+E) < 5us over sparse nodes).
     */
    public double computeObservedCaveScalePrior(BlockPos origin, boolean subterranean, long nowMs) {
        if (!subterranean || origin == null || nodes.isEmpty()) return 0.0;
        CaveNode start = findNearestNode(origin, 24.0, 12);
        if (start == null) return 0.0;

        Set<Integer> visited = new HashSet<>(32);
        java.util.ArrayDeque<CaveNode> queue = new java.util.ArrayDeque<>(16);
        visited.add(start.id);
        queue.add(start);
        int compSubNodes = 0;
        int compFrontiers = 0;

        while (!queue.isEmpty()) {
            CaveNode cur = queue.poll();
            if (!cur.hasSkyAccess) {
                compSubNodes++;
                compFrontiers += Math.max(0, cur.residualFrontiers);
            }
            for (CaveEdge e : cur.edges) {
                if (e.blockedUntilMs > nowMs) continue;
                if (!visited.add(e.toId)) continue;
                CaveNode nb = nodes.get(e.toId);
                if (nb != null && !nb.hasSkyAccess) {
                    queue.add(nb);
                }
            }
        }
        return computeCaveScalePrior(true, compSubNodes, compFrontiers);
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

        // Link to previous active node (temporal trajectory continuity + deep ravine drop-off safety!)
        if (activeNodeId >= 0) {
            CaveNode prev = nodes.get(activeNodeId);
            if (prev != null) {
                double distSq = prev.pos.distSqr(created.pos);
                boolean isNormalLink = distSq <= MAX_EDGE_LINK_RADIUS * MAX_EDGE_LINK_RADIUS;
                boolean isDropLink = created.pos.getY() < prev.pos.getY() - 3
                    && distSq <= MAX_DROP_LINK_RADIUS * MAX_DROP_LINK_RADIUS;
                if (isNormalLink || isDropLink) {
                    linkDirected(prev, created, traversedWithMutation, isDropLink);
                }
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

    /** Temporarily penalizes ONLY the directed edge from -> to when traversal fails (never seals return-to-sky!). */
    public void markEdgeFailed(BlockPos from, BlockPos to, long cooldownMs, long nowMs) {
        CaveNode a = findNearestNode(from, MAX_EDGE_LINK_RADIUS, 10);
        CaveNode b = findNearestNode(to, MAX_EDGE_LINK_RADIUS, 10);
        if (a == null || b == null || a.id == b.id) return;
        for (CaveEdge e : a.edges) {
            if (e.toId == b.id) e.blockedUntilMs = nowMs + cooldownMs;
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
     * Estimates directed homing cost and required pickaxe mutation durability from {@code from} back to the
     * nearest sky-accessible exit (zero when a clear walkable cave exit route exists!).
     */
    public HomingEstimate estimateHomingCost(BlockPos from, long nowMs) {
        CaveNode start = findNearestNode(from, MAX_EDGE_LINK_RADIUS, 10);
        if (start == null) return HomingEstimate.UNREACHABLE;
        if (start.hasSkyAccess) return new HomingEstimate(true, 0.0, 0.0);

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
        if (bestTarget == null) return HomingEstimate.UNREACHABLE;

        // Sum mutation durability strictly on edges along the homing path requiring excavation/climbing
        double mutDur = 0.0;
        Integer cur = bestTarget.id;
        int guard = 0;
        while (cur != null && cur != start.id && guard++ < MAX_NODES) {
            Integer prevId = res.prev.get(cur);
            if (prevId == null) break;
            CaveNode pNode = nodes.get(prevId);
            CaveNode cNode = nodes.get(cur);
            if (pNode != null && cNode != null) {
                for (CaveEdge e : pNode.edges) {
                    if (e.toId == cur) {
                        if (e.requiresMutation) {
                            int dyUp = Math.max(1, cNode.pos.getY() - pNode.pos.getY());
                            mutDur += 2.2 * dyUp + 4.0;
                        }
                        break;
                    }
                }
            }
            cur = prevId;
        }
        return new HomingEstimate(true, bestDist, mutDur);
    }

    /**
     * Finds the highest-value unexplored Optical Frontier node reachable on the global topology graph.
     * Balances frontier information gain against Dijkstra travel cost (and elevation gain when escaping).
     */
    public List<BlockPos> findRouteToBestFrontier(BlockPos from, long nowMs, boolean preferHigher) {
        return findRouteToBestFrontier(from, nowMs, preferHigher, Double.POSITIVE_INFINITY);
    }

    /**
     * GBPlanner2 Endurance-Constrained Frontier Selection:
     * Rejects frontiers whose round-trip cost {@code cost(cur -> f) + cost_home(f -> sky)} exceeds {@code maxRoundTripCost}.
     */
    public List<BlockPos> findRouteToBestFrontier(
        BlockPos from, long nowMs, boolean preferHigher, double maxRoundTripCost
    ) {
        CaveNode start = findNearestNode(from, MAX_EDGE_LINK_RADIUS, 10);
        if (start == null) return List.of();

        DijkstraResult res = runDijkstra(start.id, nowMs);
        boolean checkRoundTrip = Double.isFinite(maxRoundTripCost);
        Map<Integer, Double> homingDistByNode = checkRoundTrip ? computeReverseSkyDistances(nowMs) : Map.of();

        CaveNode bestTarget = null;
        double bestScore = 0.0;
        for (CaveNode n : nodes.values()) {
            if (n.id == start.id || n.residualFrontiers <= 0) continue;
            Double cost = res.dist.get(n.id);
            if (cost == null || cost > 180.0) continue;
            if (checkRoundTrip) {
                Double homeCost = homingDistByNode.get(n.id);
                if (homeCost != null && (cost + homeCost) > maxRoundTripCost) continue;
            }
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

    /**
     * Asymmetric directed edge cost model:
     * Climbing up incurs steep vertical & mutation cost (alpha_up = 2.4 >> alpha_down = 0.35),
     * capturing Minecraft's jump-down vs stair/pillar-up physics accurately.
     */
    public static double computeDirectedEdgeCost(BlockPos from, BlockPos to, boolean requiresMutation) {
        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double vertCost = dy > 0.0 ? (dy * 2.4) : (Math.abs(dy) * 0.35);
        double mutCost = requiresMutation ? (dy > 0.0 ? 8.0 : 5.0) : 0.0;
        return Math.max(1.0, dist + vertCost + mutCost);
    }

    private void linkBidirectional(CaveNode a, CaveNode b, boolean requiresMutation) {
        linkDirected(a, b, requiresMutation, false);
    }

    private void linkDirected(CaveNode from, CaveNode to, boolean traversedWithMutation, boolean steepDropReverseMutation) {
        double fwdCost = computeDirectedEdgeCost(from.pos, to.pos, traversedWithMutation);
        boolean revNeedsMut = traversedWithMutation || steepDropReverseMutation || (from.pos.getY() - to.pos.getY() >= 4);
        double revCost = computeDirectedEdgeCost(to.pos, from.pos, revNeedsMut);
        addEdgeIfAbsent(from, to.id, fwdCost, traversedWithMutation);
        addEdgeIfAbsent(to, from.id, revCost, revNeedsMut);
    }

    private static void addEdgeIfAbsent(CaveNode from, int toId, double cost, boolean requiresMutation) {
        for (CaveEdge e : from.edges) {
            if (e.toId == toId) return;
        }
        from.edges.add(new CaveEdge(toId, cost, requiresMutation));
    }

    /**
     * Multi-source reverse Dijkstra from all sky-access nodes:
     * returns both {@code dist[u] = cost_home(u -> sky)} AND {@code nextTowardSky[u]} forming the global
     * Homing Shortest-Path Tree (SPT) rooted at all sky-access exits!
     */
    private record ReverseSkySpt(Map<Integer, Double> dist, Map<Integer, Integer> nextTowardSky) {}

    private Map<Integer, Double> computeReverseSkyDistances(long nowMs) {
        return computeReverseSkySpt(nowMs).dist();
    }

    private ReverseSkySpt computeReverseSkySpt(long nowMs) {
        Map<Integer, List<CaveEdge>> revAdj = new HashMap<>(nodes.size());
        for (CaveNode u : nodes.values()) {
            for (CaveEdge e : u.edges) {
                if (e.blockedUntilMs > nowMs) continue;
                revAdj.computeIfAbsent(e.toId, k -> new ArrayList<>(4))
                    .add(new CaveEdge(u.id, e.cost, e.requiresMutation));
            }
        }
        Map<Integer, Double> dist = new HashMap<>(nodes.size());
        Map<Integer, Integer> nextTowardSky = new HashMap<>(nodes.size());
        PriorityQueue<DijkstraEntry> pq = new PriorityQueue<>();
        for (CaveNode n : nodes.values()) {
            if (n.hasSkyAccess) {
                dist.put(n.id, 0.0);
                pq.add(new DijkstraEntry(n.id, 0.0));
            }
        }
        while (!pq.isEmpty()) {
            DijkstraEntry cur = pq.poll();
            Double known = dist.get(cur.id);
            if (known == null || cur.dist > known + 1e-6) continue;
            List<CaveEdge> incoming = revAdj.get(cur.id);
            if (incoming == null) continue;
            for (CaveEdge rev : incoming) {
                double nd = cur.dist + rev.cost;
                Double prevD = dist.get(rev.toId);
                if (prevD == null || nd < prevD) {
                    dist.put(rev.toId, nd);
                    nextTowardSky.put(rev.toId, cur.id);
                    pq.add(new DijkstraEntry(rev.toId, nd));
                }
            }
        }
        return new ReverseSkySpt(dist, nextTowardSky);
    }

    /**
     * Computes ALL pinned Homing Backbone nodes via the global Reverse-Sky Shortest-Path Tree (SPT):
     * every internal SPT node (any node relied upon as {@code nextTowardSky} by a deeper node) plus
     * {@code activeNodeId} and all sky exits is protected — evicting only SPT leaves mathematically
     * guarantees zero connectivity loss for every remaining node in the graph!
     */
    Set<Integer> computeHomingBackboneNodeIds(long nowMs) {
        Set<Integer> pinned = new HashSet<>();
        if (activeNodeId >= 0 && nodes.containsKey(activeNodeId)) {
            pinned.add(activeNodeId);
        }
        ReverseSkySpt spt = computeReverseSkySpt(nowMs);
        // Pin every internal bridge node in the global Homing SPT (has >= 1 deeper dependent child!)
        pinned.addAll(spt.nextTowardSky().values());
        for (CaveNode n : nodes.values()) {
            if (n.hasSkyAccess) pinned.add(n.id);
        }
        return pinned;
    }

    /**
     * GBPlanner2 Global Homing-SPT Leaf-Only Eviction:
     * Never evicts sky-access exits OR any internal Homing-SPT bridge node!
     * Prefers evicting disconnected or exhausted leaf nodes (residualFrontiers == 0, not on any homing path).
     */
    private void evictOldestNonSkyNode(BlockPos currentPos) {
        long nowMs = System.currentTimeMillis();
        Set<Integer> backbone = computeHomingBackboneNodeIds(nowMs);
        CaveNode victim = null;
        double worstScore = Double.POSITIVE_INFINITY;
        for (CaveNode n : nodes.values()) {
            if (n.id == activeNodeId || n.hasSkyAccess || backbone.contains(n.id)) continue;
            double frontierProtect = n.residualFrontiers > 0 ? 600_000.0 : 0.0;
            double bridgeProtect = n.edges.size() >= 2 ? 300_000.0 : 0.0;
            double distPenalty = -Math.sqrt(n.pos.distSqr(currentPos)) * 100.0;
            double score = n.lastVisitedMs + frontierProtect + bridgeProtect + distPenalty;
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
