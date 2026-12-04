package com.jujin.freeway.commons.validation;
import java.util.ArrayList;
import java.util.Map;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BeanValidatorTest {

    // --- Test POJOs ---

    static class LoginRequest {
        @NotBlank
        String username;

        @NotNull
        @Size(min = 6, max = 64)
        String password;
    }

    static class CreateUserRequest {
        @NotBlank
        String name;

        @NotNull
        @Min(1)
        @Max(150)
        Integer age;

        @Size(max = 10)
        String tag;

        @Valid
        Address address;
    }

    static class Address {
        @NotBlank
        String city;
    }

    static class CyclicNode {
        @NotBlank
        String name;

        @Valid
        CyclicNode next;
    }

    static class SizeBean {
        @Size(min = 2)
        String name;
    }

    // ====================== regression fixes ======================

    static class OptionalHolder {
        @Valid
        Optional<Address> address;
    }

    static class IterableHolder {
        @Valid
        Iterable<Address> addresses;
    }

    static class DeepNode {
        @NotBlank
        String name;

        @Valid
        DeepNode child;
    }

    static class NonMeasurableHolder {
        @Size(min = 2)
        Integer count;
    }

    @Test
    void sizeIgnoredForNonMeasurableTypes() {
        // @Size on an Integer (no length) must skip, mirroring @Min/@Max's
        // silent skip on non-Number — not always fail the min bound.
        NonMeasurableHolder holder = new NonMeasurableHolder();
        holder.count = 1;
        assertFalse(BeanValidator.validate(holder).hasErrors());
    }

    static class NodeList {
        @Valid
        List<CyclicNode> nodes;
    }

    @Test
    void manyCycleCutsDoNotInflateDepthCounter() {
        // Regression: enter() incremented the depth counter even when the
        // cycle guard cut the recursion, and the cut path never decremented —
        // 100+ cyclic siblings would push the counter past MAX_DEPTH and
        // spuriously reject a later sibling with a depth error.
        NodeList root = new NodeList();
        root.nodes = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            CyclicNode node = new CyclicNode();
            node.name = "n" + i;
            node.next = node; // self-loop — cut on revisit
            root.nodes.add(node);
        }
        assertFalse(BeanValidator.validate(root).hasErrors(),
            "cycle cuts must not inflate the depth counter");
    }

    @Test
    void validUnwrapsOptional() {
        OptionalHolder holder = new OptionalHolder();
        holder.address = Optional.of(new Address());  // city is @NotBlank null
        ValidationResult result = BeanValidator.validate(holder);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream()
            .anyMatch(e -> e.field().equals("address.city")));
    }

    @Test
    void validValidatesCustomIterableElements() {
        IterableHolder holder = new IterableHolder();
        Address bad = new Address();  // city is @NotBlank null
        Address good = new Address();
        good.city = "Shanghai";
        holder.addresses = List.of(good, bad);
        ValidationResult result = BeanValidator.validate(holder);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream()
            .anyMatch(e -> e.field().equals("addresses[1].city")));
        assertTrue(result.errors().stream()
            .noneMatch(e -> e.field().equals("addresses[0].city")));
    }

    @Test
    void deepNestingFailsWithErrorInsteadOfStackOverflow() {
        DeepNode root = new DeepNode();
        root.name = "root";
        DeepNode current = root;
        for (int i = 0; i < 500; i++) {
            DeepNode child = new DeepNode();
            child.name = "node-" + i;
            current.child = child;
            current = child;
        }
        ValidationResult result = BeanValidator.validate(root);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream()
            .anyMatch(e -> e.message().contains("depth")));
    }

    // --- Tests ---

    @Test
    void validObject() {
        var req = new LoginRequest();
        req.username = "alice";
        req.password = "secure123";
        var result = BeanValidator.validate(req);
        assertFalse(result.hasErrors());
    }

    @Test
    void notBlankViolation() {
        var req = new LoginRequest();
        req.username = "   ";
        req.password = "secure123";
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertEquals(1, result.errors().size());
        assertEquals("username", result.errors().get(0).field());
        assertTrue(result.errors().get(0).message().contains("blank"));
    }

    @Test
    void notNullViolation() {
        var result = BeanValidator.validate(new LoginRequest());
        assertTrue(result.hasErrors());
        // null username -> NotBlank fires; null password -> NotNull fires;
        // @Size ignores null (Bean Validation convention)
        assertEquals(2, result.errors().size());
    }

    @Test
    void sizeIgnoresNull() {
        var result = BeanValidator.validate(new SizeBean());
        assertFalse(result.hasErrors(),
            "@Size must ignore null — nullness belongs to @NotNull");
    }

    @Test
    void sizeStillValidatesNonNullValues() {
        var bean = new SizeBean();
        bean.name = "a";
        var result = BeanValidator.validate(bean);
        assertTrue(result.hasErrors());
        assertEquals(1, result.errors().size());
        assertEquals("name", result.errors().get(0).field());
    }

    @Test
    void sizeViolationTooShort() {
        var req = new LoginRequest();
        req.username = "bob";
        req.password = "123";
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertEquals("password", result.errors().get(0).field());
    }

    @Test
    void sizeViolationTooLong() {
        var req = new LoginRequest();
        req.username = "bob";
        req.password = "a".repeat(65);
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
    }

    @Test
    void minViolation() {
        var req = new CreateUserRequest();
        req.name = "Alice";
        req.age = 0;
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().equals("age")));
    }

    @Test
    void maxViolation() {
        var req = new CreateUserRequest();
        req.name = "Alice";
        req.age = 200;
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
    }

    @Test
    void nestedValid() {
        var req = new CreateUserRequest();
        req.name = "Alice";
        req.age = 25;
        req.address = new Address();
        req.address.city = "";
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().equals("address.city")));
    }

    @Test
    void cyclicGraphDoesNotOverflow() {
        var node = new CyclicNode();
        node.name = "root";
        node.next = node;

        var result = BeanValidator.validate(node);

        assertFalse(result.hasErrors());
    }

    @Test
    void sizeMaxOnCollection() {
        var req = new CreateUserRequest();
        req.name = "Alice";
        req.age = 25;
        req.tag = "too-long-tag-value";
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().equals("tag")));
    }

    @Test
    void isAnnotated() {
        assertTrue(BeanValidator.isAnnotated(LoginRequest.class));
        assertTrue(BeanValidator.isAnnotated(CreateUserRequest.class));
        assertFalse(BeanValidator.isAnnotated(String.class));
    }

    @Test
    void nullBean() {
        var result = BeanValidator.validate(null);
        assertTrue(result.hasErrors());
        assertEquals(1, result.errors().size());
        assertEquals("(root)", result.errors().get(0).field());
    }

    // --- Record tests (BeanPlan introspection path) ---

    record LoginRecord(@NotBlank String username, @NotNull @Size(min = 6, max = 64) String password) {}

    record UserRecord(@NotBlank String name, @NotNull @Min(1) @Max(150) int age) {}

    record AddressRecord(@NotBlank String city) {}

    record NestedRecord(@Valid AddressRecord address) {}

    @Test
    void recordValid() {
        var req = new LoginRecord("alice", "secure123");
        assertFalse(BeanValidator.validate(req).hasErrors());
    }

    @Test
    void recordNotBlankViolation() {
        var req = new LoginRecord("   ", "secure123");
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertEquals(1, result.errors().size());
        assertEquals("username", result.errors().get(0).field());
    }

    @Test
    void recordNotNullAndSizeViolation() {
        var req = new LoginRecord(null, null);
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertEquals(2, result.errors().size()); // null username → NotBlank + null password → NotNull; @Size ignores null
    }

    @Test
    void recordMinViolation() {
        var result = BeanValidator.validate(new UserRecord("Alice", 0));
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().equals("age")));
    }

    @Test
    void recordNestedValid() {
        var req = new NestedRecord(new AddressRecord(""));
        var result = BeanValidator.validate(req);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().equals("address.city")));
    }

    @Test
    void recordIsAnnotated() {
        assertTrue(BeanValidator.isAnnotated(LoginRecord.class));
        assertTrue(BeanValidator.isAnnotated(UserRecord.class));
    }

    // --- @Valid with containers ---

    static class OrderItem {
        @NotBlank String name;
        @Min(1) int quantity;
    }

    static class Order {
        @Valid List<OrderItem> items;
    }

    static class MapOrder {
        @Valid Map<String, OrderItem> entries;
    }

    static class ArrayOrder {
        @Valid OrderItem[] tags;
    }

    static class OrderWithNullItems {
        @Valid List<OrderItem> items;
    }

    @Test
    void validatesCollectionElements() {
        Order order = new Order();
        order.items = List.of(new OrderItem() {{ name = ""; quantity = 0; }});

        var result = BeanValidator.validate(order);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().startsWith("items[0]")));
    }

    @Test
    void validatesMapValues() {
        MapOrder order = new MapOrder();
        order.entries = Map.of("a", new OrderItem() {{ name = ""; quantity = 0; }});

        var result = BeanValidator.validate(order);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().contains(".a")));
    }

    @Test
    void validatesArrayElements() {
        ArrayOrder order = new ArrayOrder();
        order.tags = new OrderItem[]{new OrderItem() {{ name = ""; quantity = 0; }}};

        var result = BeanValidator.validate(order);
        assertTrue(result.hasErrors());
        assertTrue(result.errors().stream().anyMatch(e -> e.field().startsWith("tags[0]")));
    }

    static class MapSized {
        @Size(min = 1, max = 3)
        Map<String, String> entries;
    }

    static class NonFiniteMinMax {
        @Min(0)
        double score;
        @Max(100)
        float ratio;
    }

    @Test
    void minMaxNonFiniteDoesNotThrow() {
        NonFiniteMinMax bean = new NonFiniteMinMax();
        bean.score = Double.NaN;
        bean.ratio = Float.POSITIVE_INFINITY;

        assertDoesNotThrow(() -> BeanValidator.validate(bean),
            "NaN/Infinity must not crash @Min/@Max validation");
    }

    @Test
    void sizeValidatesMapSize() {
        MapSized obj = new MapSized();
        obj.entries = Map.of();

        var result = BeanValidator.validate(obj);
        assertTrue(result.hasErrors(),
                "empty Map should fail @Size(min=1): " + result.errors());

        obj.entries = Map.of("a", "1", "b", "2", "c", "3", "d", "4");
        result = BeanValidator.validate(obj);
        assertTrue(result.hasErrors(),
                "4-entry Map should fail @Size(max=3): " + result.errors());
    }

    @Test
    void skipsNullElementsInContainers() {
        OrderWithNullItems order = new OrderWithNullItems();
        order.items = new ArrayList<>();
        order.items.add(null);
        order.items.add(new OrderItem() {{ name = "ok"; quantity = 1; }});

        var result = BeanValidator.validate(order);
        assertFalse(result.hasErrors(), "null elements should be skipped: " + result.errors());
    }

    @Test
    void validatesOnlyConstrainedProperties() {
        record Form(@NotBlank String title, String computed) {
            public String computed() { throw new IllegalStateException("not loaded"); }
        }
        assertFalse(BeanValidator.validate(new Form("ready", null)).hasErrors());
    }

    @Test
    void notBlankRecognizesUnicodeWhitespace() {
        record Label(@NotBlank String title) {}
        assertTrue(BeanValidator.validate(new Label("\u3000")).hasErrors());
    }
}
