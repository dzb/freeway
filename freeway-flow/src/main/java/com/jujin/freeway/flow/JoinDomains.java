package com.jujin.freeway.flow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Graph-shape checks made once, where the graph is built.
 *
 * <p>The one check today: a join whose branches are repeated by different
 * iteration domains. A join waits for {@code prevLinks().size()} arrivals — a
 * count that is right only when every branch arrives once per activation unit.
 * A LOOP upstream of one branch but not another repeats that branch per
 * iteration, and a nested loop that repeats one side of a join repeats it per
 * inner iteration while the outer-loop sibling arrives once per outer
 * iteration. No reset policy satisfies the count, so the graph is refused when
 * it is built, with the join and its branches named.
 *
 * <p><b>Why this lives here and not in {@code FlowEngine.load}.</b> Validation
 * on one entry point is a fact that holds only while every caller goes through
 * that entry point; {@code eval(Graph)} and {@code eval(GraphSpec)} do not.
 * The fact belongs to the graph, so it is stated once, in the constructor
 * every graph goes through.
 *
 * <p><b>The expected model</b> is intentionally narrow: all branches of a join
 * must be repeated by exactly the same set of iterating loops (all inside the
 * same loop nesting chain, or all outside every loop). A branch directly off
 * a LOOP node counts as inside that loop, since {@code loopRun} walks the
 * loop's matching successors once per item. A LOOP without {@code $for} fans
 * out once, so it counts as no loop at all. Duplicate token arrivals and
 * joins spanning nesting levels are outside the supported model.
 */
final class JoinDomains {

    private JoinDomains() {}

    /** Refuses a join fed from more than one iteration domain. */
    static void rejectMixed(Graph graph) {
        Domains domains = domains(graph);
        for (Node node : graph.nodes().values()) {
            if (node.type() != NodeType.INCLUSIVE && node.type() != NodeType.PARALLEL) continue;
            if (node.prevLinks().size() < 2) continue;
            List<String> domain = null;
            boolean mixed = false;
            for (Link link : node.prevLinks()) {
                String branchId = link.prevNode().id();
                List<String> owners = domains.owners().getOrDefault(branchId, List.of());
                if (domain == null) {
                    domain = owners;
                } else if (!domain.equals(owners)) {
                    mixed = true;
                }
                // A branch that two loops repeat without either containing the
                // other belongs to neither exclusively, so no nesting chain can
                // describe it: the arrival count is wrong whichever way it is
                // read, and that is a rejection no matter what the other
                // branches say.
                if (domains.ambiguous().contains(branchId)) {
                    mixed = true;
                }
            }
            if (mixed) {
                throw new IllegalArgumentException(
                    "Join '" + node.id() + "' in graph '" + graph.id() + "' is fed from "
                        + "different iteration domains (" + describe(node, domains)
                        + "): a join waits for " + node.prevLinks().size() + " arrivals, "
                        + "but branches repeated by different loops — including a nested "
                        + "loop that repeats only one side — arrive a different number of "
                        + "times, so that count lines up with neither one iteration nor "
                        + "the whole run. Give every branch the same iteration domain — "
                        + "all repeated by the same loops, or all downstream of them."
                );
            }
        }
    }

    /** The domains a join's branches come from, named, for the error message. */
    private static String describe(Node join, Domains domains) {
        List<String> seen = new ArrayList<>();
        for (Link link : join.prevLinks()) {
            String id = link.prevNode().id();
            List<String> owning = domains.owners().get(id);
            String label;
            if (owning == null || owning.isEmpty()) {
                label = "'" + id + "' runs once";
            } else if (owning.size() == 1) {
                label = "'" + id + "' repeats per iteration of '" + owning.get(0) + "'";
            } else {
                label = "'" + id + "' repeats per iteration of "
                    + String.join(" and ", owning.stream().map(loop -> "'" + loop + "'").toList());
            }
            if (!seen.contains(label)) {
                seen.add(label);
            }
        }
        return String.join(", ", seen);
    }

    /**
     * Which iterating loops repeat each join branch, and where no nesting
     * chain can describe them.
     *
     * <p>A branch's owner list is every iterating loop that can reach it,
     * ordered by id for a deterministic verdict and message (never declaration
     * order). Two branches are in the same domain only when those lists are
     * identical: a nested loop upstream of one branch and not the other makes
     * the lists differ, because the inner loop repeats its side per inner
     * iteration while the outer sibling arrives once. Ownership is never
     * awarded to the first loop examined; a node repeated by two loops where
     * neither contains the other has no nesting chain and is reported as
     * ambiguous rather than awarded to whichever loop came first.
     *
     * <p>Only join branches are asked, not every node: the walk is over the
     * branch's ancestors, so the cost is bounded by the shape that is actually
     * being validated rather than by loops x downstream. The straightforward
     * "every loop walks everything it reaches" version measured 1 651 ms on
     * 500 sibling loops over a 20 000-node shared tail; this way is 106 ms on
     * that graph, 38 ms on the 5 000-node one, and flat in the number of loops.
     */
    private static Domains domains(Graph graph) {
        Map<String, List<Node>> loopCache = new HashMap<>();
        Set<String> branches = new HashSet<>();
        for (Node node : graph.nodes().values()) {
            if (node.type() != NodeType.INCLUSIVE && node.type() != NodeType.PARALLEL) continue;
            if (node.prevLinks().size() < 2) continue;
            for (Link link : node.prevLinks()) {
                branches.add(link.prevNode().id());
            }
        }

        Map<String, List<String>> owners = new HashMap<>();
        for (String branch : branches) {
            List<Node> loops = loopsReaching(graph, branch, loopCache);
            if (loops.isEmpty()) continue;
            // Deterministic, and deliberately not declaration order: the loop
            // id is what the message names, so ties cannot reach the verdict.
            loops.sort(Comparator.comparing(Node::id));
            owners.put(branch, loops.stream().map(Node::id).toList());
        }

        Set<String> ambiguous = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : owners.entrySet()) {
            List<String> owning = entry.getValue();
            for (int i = 0; i < owning.size(); i++) {
                for (int j = i + 1; j < owning.size(); j++) {
                    String left = owning.get(i);
                    String right = owning.get(j);
                    // Nested either way is one chain; two independent loops
                    // repeating the same node have no single domain.
                    if (!reachesLoop(graph, left, right, loopCache)
                            && !reachesLoop(graph, right, left, loopCache)) {
                        ambiguous.add(entry.getKey());
                    }
                }
            }
        }
        return new Domains(ambiguous, owners);
    }

    /** Whether {@code ancestor}'s body contains the loop {@code nodeId}. */
    private static boolean reachesLoop(Graph graph, String ancestor, String nodeId,
                                       Map<String, List<Node>> loopCache) {
        return loopsReaching(graph, nodeId, loopCache).stream()
            .anyMatch(loop -> loop.id().equals(ancestor));
    }

    /**
     * The iterating loops that can reach {@code nodeId} — its own Loop ancestors,
     * found by walking links backwards. The node counts as its own owner when it
     * <em>is</em> a loop, since {@code loopRun} walks a loop's successors once per
     * item and a join that branches straight off the loop node is inside it.
     */
    private static List<Node> loopsReaching(Graph graph, String nodeId,
                                             Map<String, List<Node>> loopCache) {
        List<Node> cached = loopCache.get(nodeId);
        if (cached != null) {
            return cached;
        }
        List<Node> loops = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        Deque<Node> pending = new ArrayDeque<>();
        Node start = graph.nodes().get(nodeId);
        if (start != null) {
            pending.push(start);
        }
        while (!pending.isEmpty()) {
            Node node = pending.pop();
            if (!visited.add(node.id())) {
                continue;
            }
            if (node.iterates()) {
                loops.add(node);
            }
            for (Link link : node.prevLinks()) {
                pending.push(link.prevNode());
            }
        }
        loopCache.put(nodeId, loops);
        return loops;
    }

    /** Which loops repeat each node, and where that is not a single chain. */
    private record Domains(
        Set<String> ambiguous,
        Map<String, List<String>> owners
    ) {
    }
}
