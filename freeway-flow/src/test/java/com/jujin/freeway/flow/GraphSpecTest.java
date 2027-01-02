package com.jujin.freeway.flow;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphSpecTest {

    private static FlowEngine newEngine(FlowDriver driver) {
        return FlowEngine.create(Map.of("default", driver));
    }

    /** A driver that counts every task execution. */
    private static FlowDriver countingDriver(AtomicInteger counter) {
        return new FlowDriver() {
            @Override
            public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition) {
                return true;
            }

            @Override
            public void handleTask(FlowExecution evaluation, TaskDesc task) {
                if (!task.isEmpty()) counter.incrementAndGet();
            }
        };
    }

    @Test
    void alternateInlineConditionsMayLeadToTheSameNode() {
        Graph graph = Graph.create("choices", s -> {
            s.addStart("s").linkTo("route");
            s.addExclusive("route")
                .linkTo("e", link -> link.when(context -> false))
                .linkTo("e", link -> link.when(context -> true));
            s.addEnd("e");
        });
        assertEquals(2, graph.node("route").nextLinks().size());
    }

    @Test
    void nullLinksIsNotAnEmptyEdgeList() {
        String document = """
            {"version":3,"id":"single","nodes":[{"id":"s","type":"START"}],"links":null}
            """;
        assertThrows(IllegalArgumentException.class, () -> GraphSpec.fromText(document));
        assertEquals("s", GraphSpec.fromText(document.replace("null", "[]")).create().start().id());
    }

    @Test
    void aSettledSpecSerializesTheSameUntilItChanges() {
        GraphSpec spec = GraphSpec.create("cached", s -> {
            s.entry("start");
            s.addStart("start").linkTo("a");
            s.addActivity("a").task("@t").linkTo("e");
            s.addEnd("e");
        });

        Map<String, Object> first = spec.toMap();
        assertEquals(first, spec.toMap(),
            "an unchanged spec normalizes to the same document (the cache is real)");

        spec.addActivity("later").task("@t").linkTo("e");
        assertTrue(spec.toMap().toString().contains("later"),
            "a mutation invalidates the snapshot; the next toMap() must see it");
    }

    @Test
    void aConditionalLinkOutOfAParallelForkIsRefusedWhenBuilt() {
        // A fork runs every branch, so a `when` on its edge is never
        // evaluated. Accepting it would compile a guard that silently does
        // nothing; the shape is refused where the author can see why.
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("condfork", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("fork");
                var fork = spec.addParallel("fork").task("@noop");
                fork.linkTo("a", link -> link.when("x > 1"));
                fork.linkTo("b");
                spec.addEnd("a");
                spec.addEnd("b");
            }).create());

        assertTrue(ex.getMessage().contains("PARALLEL node 'fork'"), ex.getMessage());
        assertTrue(ex.getMessage().contains("would be ignored"), ex.getMessage());
    }

    @Test
    void testBlueprintBuildsAndRuns() {
        GraphSpec blueprint = GraphSpec.create("blueprint_v2", bp -> {
            bp.entry("start");
            bp.putMetadata("kind", "demo");
            bp.addStart("start").linkTo("task");
            bp.addActivity("task").task("@counter").linkTo("end");
            bp.addEnd("end");
        });

        assertEquals(3, blueprint.version());
        assertEquals("start", blueprint.entry());

        Graph graph = blueprint.create();
        assertEquals("blueprint_v2", graph.id());
        assertEquals("start", graph.start().id());

        AtomicInteger counter = new AtomicInteger();
        FlowEngine engine = newEngine(countingDriver(counter));

        engine.run(blueprint, FlowContext.of());
        assertEquals(1, counter.get());
    }

    @Test
    void testLegacyLayoutFormatIsRejected() {
        String legacyJson = """
                {
                  "id": "legacy",
                  "layout": [
                    { "id": "s", "type": "start", "link": "a" },
                    { "id": "a", "type": "activity", "task": "@legacyTask", "link": "e" },
                    { "id": "e", "type": "end" }
                  ]
                }
                """;

        // The solon-flow v1 layout format was removed — only the canonical
        // v2 shape (nodes + links) loads.
        assertThrows(IllegalArgumentException.class, () -> Graph.fromText(legacyJson));
    }

    @Test
    void testV3JsonCanLoadThroughGraphApi() {
        GraphSpec blueprint = GraphSpec.create("v2_graph", bp -> {
            bp.entry("start");
            bp.addStart("start").linkTo("task");
            bp.addActivity("task").task("@counter").linkTo("end");
            bp.addEnd("end");
        });

        String json = blueprint.toJson();
        GraphSpec parsed = GraphSpec.fromText(json);
        assertEquals(3, parsed.version());
        assertEquals("start", parsed.entry());
        assertEquals(3, parsed.nodes().size());

        Graph graph = blueprint.create();
        assertEquals("v2_graph", graph.id());
        assertEquals("start", graph.start().id());
        assertEquals(3, graph.nodes().size());
    }

    @Test
    void testGraphFromTextRejectsNonV2Documents() {
        // Graph.fromText must enforce the same version gate as
        // GraphSpec.fromText — a v1 document (or one missing version/nodes/
        // links) fails with a clear IllegalArgumentException instead of
        // parsing through fromDom.
        String v1 = "{\"version\":1,\"nodes\":[],\"links\":[]}";
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> Graph.fromText(v1));
        assertTrue(ex.getMessage().contains("v3"),
            "got: " + ex.getMessage());

        String missingVersion = "{\"nodes\":[],\"links\":[]}";
        assertThrows(IllegalArgumentException.class, () -> Graph.fromText(missingVersion));

        String missingLinks = "{\"id\":\"g\",\"version\":3,\"nodes\":[]}";
        assertThrows(IllegalArgumentException.class, () -> Graph.fromText(missingLinks));

        // Both entry points report the same gate error for the same document.
        assertEquals(
            assertThrows(IllegalArgumentException.class,
                () -> GraphSpec.fromText(v1)).getMessage(),
            ex.getMessage());
    }

    @Test
    void testGraphFromTextAcceptsValidV3Document() {
        // A canonical v2 document still loads through Graph.fromText.
        String json = """
                {
                  "id": "via_graph_api",
                  "version": 3,
                  "entry": "start",
                  "nodes": [
                    { "id": "start", "type": "START" },
                    { "id": "end", "type": "END" }
                  ],
                  "links": [
                    { "from": "start", "to": "end" }
                  ]
                }
                """;
        Graph graph = Graph.fromText(json);
        assertEquals("via_graph_api", graph.id());
        assertEquals("start", graph.start().id());
        assertEquals(2, graph.nodes().size());
    }

    @Test
    void testBlueprintPromotesEntryNodeInRuntimeGraph() {
        GraphSpec blueprint = GraphSpec.create("entry_promote", bp -> {
            bp.entry("task");
            bp.putMetadata("kind", "demo");
            bp.title("entry promote");
            bp.driver("default");
            bp.addActivity("task").task("@counter").linkTo("end", link -> link.priority(7));
            bp.addEnd("end");
        });

        Graph graph = blueprint.create();
        assertEquals("entry_promote", graph.id());
        assertEquals("entry promote", graph.title());
        assertEquals("default", graph.driver());
        assertEquals("demo", graph.metadata("kind"));
        assertEquals("task", graph.start().id());
        assertEquals(NodeType.ACTIVITY, graph.node("task").type());
        assertEquals("@counter", graph.node("task").task().description());
        assertEquals(7, graph.node("task").nextLinks().get(0).priority());
    }

    @Test
    void testBlueprintFromV3JsonReadsCanonicalFields() {
        String json = """
                {
                  "id": "compat",
                  "version": 3,
                  "entry": "start",
                  "nodes": [
                    { "id": "start", "type": "start" },
                    { "id": "task", "type": "activity", "task": "@counter", "when": "score > 0" },
                    { "id": "end", "type": "end" }
                  ],
                  "links": [
                    { "from": "start", "to": "task", "when": "score > 0", "priority": 3 },
                    { "from": "task", "to": "end" }
                  ]
                }
                """;

        GraphSpec blueprint = GraphSpec.fromText(json);
        assertEquals("compat", blueprint.id());
        assertEquals("start", blueprint.entry());
        assertEquals("score > 0", blueprint.node("task").when());
        assertEquals("score > 0", blueprint.links().get(0).when());
        assertEquals(3, blueprint.links().get(0).priority());
        assertEquals("start", blueprint.links().get(0).from());
        assertEquals("task", blueprint.links().get(0).to());
        assertEquals("task", blueprint.links().get(1).from());
        assertEquals("end", blueprint.links().get(1).to());

        Graph graph = blueprint.create();
        assertEquals(2, graph.links().size());
        assertTrue(graph.links().stream().anyMatch(link ->
                "start".equals(link.prevId()) && "task".equals(link.nextId()) && link.priority() == 3));
    }

    @Test
    void testBlueprintCopyPreservesPriority() {
        Graph graph = Graph.create("copy_priority", spec -> {
            spec.addStart("s").linkTo("task", link -> link.priority(5));
            spec.addActivity("task").task("@counter").linkTo("e");
            spec.addEnd("e");
        });

        GraphSpec blueprint = GraphSpec.copy(graph);
        assertEquals("s", blueprint.entry());
        assertEquals(2, blueprint.links().size());
        assertTrue(blueprint.links().stream().anyMatch(link ->
                "s".equals(link.from()) && "task".equals(link.to()) && link.priority() == 5));

        Graph rebuilt = blueprint.create();
        assertTrue(rebuilt.links().stream().anyMatch(link ->
                "s".equals(link.prevId()) && "task".equals(link.nextId()) && link.priority() == 5));
    }

    @Test
    void testBlueprintRejectsMissingEntryNode() {
        GraphSpec blueprint = GraphSpec.create("broken", bp -> {
            bp.entry("missing");
            bp.addStart("start").linkTo("end");
            bp.addEnd("end");
        });

        IllegalStateException ex = assertThrows(IllegalStateException.class, blueprint::create);
        // The message names the entry, the graph and what entry must be —
        // the old "Entry node not found" left the reader to find both.
        assertTrue(ex.getMessage().contains("missing"), ex.getMessage());
        assertTrue(ex.getMessage().contains("broken"), ex.getMessage());
        assertTrue(ex.getMessage().contains("not declared"), ex.getMessage());
    }

    @Test
    void testEngineCanLoadBlueprintDirectly() {
        GraphSpec blueprint = GraphSpec.create("engine_blueprint", bp -> {
            bp.entry("start");
            bp.addStart("start").linkTo("task");
            bp.addActivity("task").task("@counter").linkTo("end");
            bp.addEnd("end");
        });

        AtomicInteger counter = new AtomicInteger();
        FlowEngine engine = newEngine(countingDriver(counter));

        engine.load(blueprint);
        assertNotNull(engine.require("engine_blueprint"));
        engine.run("engine_blueprint", FlowContext.of());
        assertEquals(1, counter.get());
    }

    @Test
    void testToMapDrainsPendingLinks() {
        GraphSpec bp = GraphSpec.create("map_test", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@counter").linkTo("e");
            spec.addEnd("e");
        });
        Map<String, Object> map = bp.toMap();
        assertNotNull(map.get("id"));
        @SuppressWarnings("unchecked")
        var links = (List<?>) map.get("links");
        assertEquals(2, links.size());
    }

    @Test
    void testToMapPreservesUnreachableNodes() {
        GraphSpec bp = GraphSpec.create("round_trip", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").linkTo("e");
            spec.addActivity("x");
            spec.addEnd("e");
        });

        Map<String, Object> map = bp.toMap();
        @SuppressWarnings("unchecked")
        var nodes = (List<Map<String, Object>>) map.get("nodes");

        assertEquals(4, nodes.size());
        assertTrue(nodes.stream().anyMatch(node -> "x".equals(node.get("id"))),
            "unreachable nodes must still be serialized");
    }

    @Test
    void testNodeMutationInvalidatesCompileOrder() {
        GraphSpec bp = GraphSpec.create("mutation_order", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").linkTo("e");
            spec.addActivity("x");
            spec.addEnd("e");
        });

        bp.toMap(); // prime cached normalization/BFS order
        bp.node("s").linkTo("x");

        Map<String, Object> map = bp.toMap();
        @SuppressWarnings("unchecked")
        var nodes = (List<Map<String, Object>>) map.get("nodes");

        assertEquals(
            List.of("s", "a", "x", "e"),
            nodes.stream().map(node -> (String) node.get("id")).toList()
        );
    }

    @Test
    void testThenChainAddsMoreNodes() {
        GraphSpec bp = GraphSpec.create("then_test", spec ->
            spec.entry("s").addStart("s")
        ).then(spec -> {
            spec.addActivity("a").task("@counter");
            spec.link("s", "a");
            spec.link("a", "e");
            spec.addEnd("e");
        });
        Graph g = bp.create();
        assertEquals(3, g.nodes().size());
    }

    @Test
    void testNullLinkAddThrows() {
        GraphSpec bp = GraphSpec.create("null_link", spec -> {});
        var node = bp.addActivity("a");
        assertThrows(NullPointerException.class, () -> node.linkTo(null));
    }

    @Test
    void testNullLinkThrows() {
        GraphSpec bp = GraphSpec.create("null_link", spec -> {});
        assertThrows(NullPointerException.class, () -> bp.link("a", null));
        assertThrows(NullPointerException.class, () -> bp.link(null, "b"));
    }

    @Test
    void testCyclicGraphRejected() {
        // a → b → a forms a cycle; both nodes are reachable from entry 'a'.
        // Cyclic graphs must fail fast at build time — the runtime depth
        // guard is a passive backstop, not validation.
        GraphSpec bp = GraphSpec.create("cycle", spec -> {
            spec.entry("a");
            spec.addActivity("a").task("@t1").linkTo("b");
            spec.addActivity("b").task("@t2").linkTo("a");
            spec.addActivity("c").task("@t3").linkTo("end");
            spec.addEnd("end");
        });
        IllegalStateException ex = assertThrows(IllegalStateException.class, bp::create);
        assertTrue(ex.getMessage().contains("Cycle detected"),
            "expected cycle rejection, got: " + ex.getMessage());
    }

    @Test
    void testSelfLinkRejected() {
        // A node linking to itself is a degenerate cycle and must be rejected.
        GraphSpec bp = GraphSpec.create("self", spec -> {
            spec.entry("a");
            spec.addActivity("a").task("@t1").linkTo("a");
            spec.addEnd("e");
        });
        IllegalStateException ex = assertThrows(IllegalStateException.class, bp::create);
        assertTrue(ex.getMessage().contains("Cycle detected"),
            "expected cycle rejection, got: " + ex.getMessage());
    }

    @Test
    void testToJsonAfterPartialBuild() {
        GraphSpec bp = GraphSpec.create("partial", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@counter");
        });
        String json = bp.toJson();
        assertTrue(json.contains("\"version\":3"));
    }

    @Test
    void testUnknownNodeTypeRejected() {
        // Regression: "UNKNOWN" passed fromDom and the engine switch silently
        // dropped the node (task never ran, links never traversed).
        String json = "{\"id\":\"g\",\"version\":3,\"nodes\":["
            + "{\"id\":\"n\",\"type\":\"UNKNOWN\"}],\"links\":[]}";
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> GraphSpec.fromText(json));
        assertTrue(ex.getMessage().contains("UNKNOWN"),
            "unknown type must be rejected at parse, got: " + ex.getMessage());
    }

    @Test
    void testExplicitEntryCoexistsWithStartNodes() {
        // Regression: an explicit entry plus any START-typed node was
        // rejected, and the error's remedy ("use 'entry'") was impossible
        // because the entry was already set.
        GraphSpec bp = GraphSpec.create("ok", spec -> {
            spec.entry("a");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@t").linkTo("e");
            spec.addEnd("e");
        });
        Graph graph = bp.create();
        assertEquals("a", graph.start().id(),
            "the explicit entry must be the runtime start");
    }

    @Test
    void testNonObjectArrayEntriesRejected() {
        // Regression: scalar entries in nodes/links arrays were silently
        // skipped, building a graph with fewer elements than authored.
        String json = "{\"id\":\"g\",\"version\":3,"
            + "\"nodes\":[42,{\"id\":\"n\",\"type\":\"ACTIVITY\"}],\"links\":[]}";
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> GraphSpec.fromText(json));
        assertTrue(ex.getMessage().contains("must be an object"),
            "got: " + ex.getMessage());
    }

    @Test
    void testUnconditionalDuplicateLinksRejected() {
        // Regression: two identical A->B edges executed B twice.
        GraphSpec bp = GraphSpec.create("dup", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@t")
                .linkTo("e").linkTo("e"); // duplicate unconditional edge
            spec.addEnd("e");
        });
        IllegalStateException ex = assertThrows(IllegalStateException.class, bp::create);
        assertTrue(ex.getMessage().contains("Duplicate unconditional link"),
            "got: " + ex.getMessage());
    }

    @Test
    void testInlineTaskHandlerCannotBeSerialized() {
        // Regression: handler-backed tasks silently vanished from toJson.
        GraphSpec bp = GraphSpec.create("inline", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a")
                .task((TaskHandler) (ctx, node) -> { })
                .linkTo("e");
            spec.addEnd("e");
        });
        IllegalStateException ex = assertThrows(IllegalStateException.class, bp::toJson);
        assertTrue(ex.getMessage().contains("cannot be serialized"),
            "got: " + ex.getMessage());
    }

    @Test
    void multipleStartNodesWithoutExplicitEntryAreRejectedConsistently() {
        GraphSpec spec = GraphSpec.create("two-starts", g -> {
            g.addStart("s1").linkTo("e");
            g.addStart("s2");
            g.addEnd("e");
        });

        IllegalStateException failure = assertThrows(IllegalStateException.class, spec::create);
        assertTrue(failure.getMessage().contains("Multiple START nodes"), failure.getMessage());
    }

    @Test
    void startAndEndNodesRejectTaskWhenAndData() {
        IllegalStateException task = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s");
                s.addStart("s").task("@init").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(task.getMessage().contains("START") && task.getMessage().contains("task"),
            task.getMessage());

        IllegalStateException when = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s");
                s.addStart("s").when("x > 0").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(when.getMessage().contains("when"), when.getMessage());

        IllegalStateException data = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s");
                s.addStart("s").linkTo("e");
                s.addEnd("e").data(Map.of("k", "v"));
            }).create());
        assertTrue(data.getMessage().contains("END") && data.getMessage().contains("data"),
            data.getMessage());
    }

    @Test
    void linksIntoStartAndOutOfEndAreRejected() {
        IllegalStateException intoStart = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s0");
                s.addStart("s0").linkTo("a");
                s.addActivity("a").task("@t").linkTo("s");
                s.addStart("s").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(intoStart.getMessage().contains("START")
                && intoStart.getMessage().contains("incoming"),
            intoStart.getMessage());

        IllegalStateException outOfEnd = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s");
                s.addStart("s").linkTo("e");
                s.addEnd("e").linkTo("a");
                s.addActivity("a").task("@t").linkTo("e2");
                s.addEnd("e2");
            }).create());
        assertTrue(outOfEnd.getMessage().contains("END")
                && outOfEnd.getMessage().contains("outgoing"),
            outOfEnd.getMessage());
    }

    @Test
    void entryJoinWithMultipleIncomingLinksIsRejected() {
        for (NodeType type : List.of(NodeType.INCLUSIVE, NodeType.PARALLEL)) {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> GraphSpec.create("entry_join", s -> {
                    s.entry("j");
                    s.addNode("j", type).task("@noop").linkTo("e");
                    s.addActivity("a").linkTo("j");
                    s.addActivity("b").linkTo("j");
                    s.addEnd("e");
                }).create());
            assertTrue(ex.getMessage().contains("'j'") && ex.getMessage().contains("join")
                    && ex.getMessage().contains("incoming"),
                ex.getMessage());
        }
    }

    @Test
    void loopMetadataIsValidatedAtBuild() {
        IllegalStateException nonLoop = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s");
                s.addStart("s").linkTo("a");
                s.addActivity("a").putMetadata("$for", "item").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(nonLoop.getMessage().contains("LOOP-only"), nonLoop.getMessage());

        IllegalStateException missingIn = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("l");
                s.addLoop("l").putMetadata("$for", "item").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(missingIn.getMessage().contains("$in"), missingIn.getMessage());

        IllegalStateException blankFor = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("l");
                s.addLoop("l").putMetadata("$for", "  ")
                    .putMetadata("$in", List.of(1)).linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(blankFor.getMessage().contains("$for"), blankFor.getMessage());

        IllegalStateException inWithoutFor = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("l");
                s.addLoop("l").putMetadata("$in", List.of(1)).linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(inWithoutFor.getMessage().contains("$for"), inWithoutFor.getMessage());

        IllegalStateException malformedRange = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("l");
                s.addLoop("l").putMetadata("$for", "item")
                    .putMetadata("$in", "a...b").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(malformedRange.getMessage().contains("range"),
            malformedRange.getMessage());

        IllegalStateException malformedIn = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("l");
                s.addLoop("l").putMetadata("$for", "item")
                    .putMetadata("$in", 5).linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(malformedIn.getMessage().contains("$in"), malformedIn.getMessage());

        GraphSpec.create("ok", s -> {
            s.entry("l");
            s.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", "1...3").linkTo("e");
            s.addEnd("e");
        }).create();
    }

    @Test
    void programmaticNodeAndLinkIdsRejectBlankAndNullTypes() {
        GraphSpec spec = GraphSpec.create("validation", s -> { });
        assertThrows(IllegalArgumentException.class,
            () -> spec.addNode("", NodeType.ACTIVITY));
        assertThrows(IllegalArgumentException.class,
            () -> spec.addNode("  ", NodeType.ACTIVITY));
        assertThrows(IllegalArgumentException.class,
            () -> spec.addNode("x", null));
        assertThrows(IllegalArgumentException.class,
            () -> spec.link(" ", "x"));
        assertThrows(NullPointerException.class,
            () -> spec.link(null, "x"));
    }

}
