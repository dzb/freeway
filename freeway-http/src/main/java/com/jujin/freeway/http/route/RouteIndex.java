package com.jujin.freeway.http.route;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Trie-based HTTP route index.
 * <p>
 * Paths are split by "/" into segments and inserted segment-by-segment into a tree.
 * Supports literal segments, path parameters ({name}), regex-constrained parameters
 * ({name:\\d+}), and wildcards ({path:.*}).
 * <p>
 * Match complexity is O(L) where L = the number of segments in the request path,
 * independent of the total route count.
 * <p>
 * Registration is strict: two routes with the same method and path — a group
 * route and an explicitly declared one included — fail with
 * {@link IllegalStateException} instead of one silently winning. The route
 * count and the failure are startup-visible.
 */
public final class RouteIndex {

    private final Map<String, TrieNode> methodRoots = new ConcurrentHashMap<>();
    // Fast path: exact match cache for routes without path variables
    private final Map<String, RouteMatch> exactCache = new ConcurrentHashMap<>();
    /** Registration metadata in declaration order — also the route count. */
    private final List<RouteDescription> descriptions = new ArrayList<>();

    /**
     * Routes ready for matching: callers expand groups and resolve class-based
     * handlers before construction, so this index owns no contribution or
     * container vocabulary. {@code HttpModule} is that assembly point; a
     * standalone caller uses the same two steps
     * ({@link RouteGroup#expand()}, {@link PendingHandler#resolve}).
     */
    public RouteIndex(List<Route> routes) {
        List<Route> all = routes == null ? List.of() : List.copyOf(routes);
        // A class-based route must already carry its instance. HttpModule
        // resolves those while assembling the final route list, so an
        // unresolved one means the index was built without that step. Catching
        // it here names the cause at assembly, where the whole route set is in
        // hand, instead of on the first matching request.
        for (Route route : all) {
            if (route.handler() instanceof PendingHandler h && !h.isResolved()) {
                throw new IllegalStateException(
                    "Route " + route.method() + " " + route.path()
                        + " uses handler class " + h.handlerType().getName()
                        + " but it was never resolved — expand groups and resolve "
                        + "class handlers before building the index; HttpModule does "
                        + "both, or declare the route with a handler instance");
            }
        }
        Map<String, String> declaredShapes = new java.util.HashMap<>();
        for (Route route : all) {
            String methodKey = route.method() == null ? "" : route.method().toUpperCase(Locale.ROOT);
            String previous = declaredShapes.putIfAbsent(
                methodKey + " " + shapeOf(route.path()), route.path());
            if (previous != null) {
                throw new IllegalStateException("Routes " + methodKey + " " + previous
                    + " and " + route.path() + " have the same matching shape: path-parameter"
                    + " names do not affect matching, so the later route could never be reached");
            }
        }
        for (Route route : all) {
            addRoute(route.method(), route.path(), route.handler());
        }
        for (TrieNode root : methodRoots.values()) {
            root.freeze();
        }
    }

    public int routeCount() {
        return descriptions.size();
    }

    /** Registered routes in declaration order, without exposing handlers. */
    public List<RouteDescription> descriptions() {
        return List.copyOf(descriptions);
    }

    /** The path's matching shape: parameter names replaced by {} so two
     *  templates that differ only by name (and thus match identically) collide. */
    private static String shapeOf(String path) {
        PathPattern template = new PathPattern(path);
        String[] segments = template.segments();
        String[] names = template.paramNames();
        Pattern[] patterns = template.paramPatterns();
        StringBuilder shape = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            shape.append('/');
            if (names[i] != null) {
                shape.append("{}");
                if (patterns[i] != null) shape.append(':').append(patterns[i].pattern());
            } else {
                shape.append(segments[i]);
            }
        }
        if (template.wildcard()) shape.append("/**");
        return shape.toString();
    }

    private void addRoute(String method, String path, RouteHandler handler) {
        String key = method == null ? "" : method.toUpperCase(Locale.ROOT);
        TrieNode root = methodRoots.computeIfAbsent(key, k -> new TrieNode());
        // Parse the template once through PathPattern: parameter/regex/wildcard
        // extraction, regex-length validation and compilation are all shared
        // with the single-template matcher, so the two cannot drift.
        PathPattern template = new PathPattern(path);
        String[] segments = template.segments();
        String[] paramNames = template.paramNames();
        Pattern[] paramPatterns = template.paramPatterns();
        boolean wildcard = template.wildcard();
        // Literal segments are stored percent-decoded so registration agrees
        // with matching (requests decode each segment before the trie lookup).
        // An encoded slash (%2F) decodes to '/' but stays inside its original
        // segment — it is never re-split into path structure, so routes whose
        // decoded segments contain '/' are excluded from the exact cache
        // (whose decoded key could otherwise collide with a differently
        // segmented plain request path).
        String[] stored = new String[segments.length];
        boolean hasVariables = false;
        boolean exactCacheable = true;
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (paramNames[i] != null) {
                hasVariables = true;
                stored[i] = seg;
                continue;
            }
            String decoded = PathPattern.decodeSegment(seg);
            if (decoded == null || decoded.isEmpty()
                    || PathPattern.isPathTraversalSegment(decoded)
                    || PathPattern.containsPathTraversal(decoded)) {
                throw new IllegalArgumentException(
                    "Invalid literal segment '" + seg + "' in route path: " + path);
            }
            if (decoded.contains("/")) {
                exactCacheable = false;
            }
            stored[i] = decoded;
        }
        // Populate exact cache for routes without path variables; the key
        // uses the decoded path so an encoded registration matches a plain
        // request (e.g. /hello%20world ↔ /hello world) on the fast path too.
        if (!hasVariables && exactCacheable) {
            exactCache.put(key + ":" + "/" + String.join("/", stored),
                new RouteMatch(handler, Map.of(), path));
        }
        TrieNode current = root;
        for (int i = 0; i < segments.length; i++) {
            if (paramNames[i] != null) {
                boolean isWildcard = wildcard && i == segments.length - 1;
                current = current.getOrCreateParam(
                    paramNames[i], paramPatterns[i], isWildcard);
            } else {
                current = current.getOrCreateLiteral(stored[i]);
            }
        }
        if (current.handler != null) {
            throw new IllegalStateException(
                "Duplicate route detected: " + key + " " + path
            );
        }
        current.handler = handler;
        current.routePath = path;
        descriptions.add(new RouteDescription(key, path));
    }

    public RouteMatch match(String method, String path) {
        String key = method == null ? "" : method.toUpperCase(Locale.ROOT);
        // Split the raw path before decoding. An encoded slash belongs to its
        // original segment and must not create a new route segment.
        String rawPath = path;
        // Fast path: exact match cache bypasses trie for routes without variables
        if (rawPath.indexOf('%') < 0 && rawPath.indexOf('+') < 0) {
            String cacheKey = key.concat(":").concat(rawPath);
            RouteMatch exact = exactCache.get(cacheKey);
            if (exact != null) return exact;
        }
        TrieNode root = methodRoots.get(key);
        RouteMatch result = matchTrie(root, rawPath);
        if (result != null || !"HEAD".equals(key)) return result;
        // HEAD's exact-method trie missed; only now may the GET fallback win.
        if (rawPath.indexOf('%') < 0 && rawPath.indexOf('+') < 0) {
            RouteMatch exact = exactCache.get("GET:".concat(rawPath));
            if (exact != null) return exact;
        }
        return matchTrie(methodRoots.get("GET"), rawPath);
    }

    /**
     * Methods whose tries recognize {@code path} — the {@code Allow} data for
     * a 405 when {@link #match} missed on the method. Empty means a plain
     * 404. {@code HEAD} rides along with {@code GET}, mirroring match();
     * sorted for a stable header, walked only on the miss path.
     */
    public Set<String> methods(String path) {
        TreeSet<String> allowed = new TreeSet<>();
        for (Map.Entry<String, TrieNode> root : methodRoots.entrySet()) {
            if (matchTrie(root.getValue(), path) != null) {
                allowed.add(root.getKey());
            }
        }
        if (allowed.contains("GET")) {
            allowed.add("HEAD");
        }
        return allowed;
    }

    /** Matches raw path segments after decoding each segment independently. */
    private RouteMatch matchTrie(TrieNode root, String path) {
        if (root == null) {
            return null;
        }
        String[] segments = PathPattern.splitPath(path);
        return matchFrom(root, segments, 0, new LinkedHashMap<>());
    }

    private RouteMatch matchFrom(TrieNode node, String[] rawSegments, int index,
                                 Map<String, String> vars) {
        if (index == rawSegments.length) {
            return node.handler == null ? null
                : new RouteMatch(node.handler, Map.copyOf(vars), node.routePath);
        }
        String seg = PathPattern.decodeSegment(rawSegments[index]);
        if (seg == null || seg.isEmpty()
                || seg.length() > PathPattern.MAX_SEGMENT_LENGTH
                || PathPattern.isPathTraversalSegment(seg)
                || PathPattern.containsPathTraversal(seg)) return null;

        TrieNode literal = node.literals == null ? null : node.literals.get(seg);
        if (literal != null) {
            RouteMatch result = matchFrom(literal, rawSegments, index + 1, vars);
            if (result != null) return result;
        }
        if (node.paramChildren == null) return null;
        // Already specificity-sorted at freeze(); the copy keeps recursion
        // from observing later iterations' mutations of `vars` ordering.
        for (TrieNode param : node.paramChildren) {
            Map<String, String> next = new LinkedHashMap<>(vars);
            if (param.wildcard) {
                StringBuilder remainder = new StringBuilder();
                for (int i = index; i < rawSegments.length; i++) {
                    if (rawSegments[i].isEmpty()) {
                        remainder.setLength(0);
                        break;
                    }
                    String part = PathPattern.decodeSegment(rawSegments[i]);
                    if (part == null || part.isEmpty()) {
                        remainder.setLength(0);
                        break;
                    }
                    if (remainder.length() > 0) remainder.append('/');
                    remainder.append(part);
                }
                String decoded = remainder.toString();
                if (decoded == null || decoded.isEmpty() || PathPattern.containsPathTraversal(decoded)) continue;
                next.put(param.paramName, decoded);
                if (param.handler != null) return new RouteMatch(param.handler, Map.copyOf(next), param.routePath);
                continue;
            }
            if (param.paramPattern != null && !param.paramPattern.matcher(seg).matches()) continue;
            next.put(param.paramName, seg);
            RouteMatch result = matchFrom(param, rawSegments, index + 1, next);
            if (result != null) return result;
        }
        return null;
    }

    private static int parameterSpecificity(TrieNode node) {
        if (node.wildcard) return 0;
        return node.paramPattern == null ? 10 : 20;
    }

    // ---- Trie node ----

    private static final class TrieNode {

        String segment; // literal segment
        String paramName; // non-null for param nodes
        Pattern paramPattern; // regex constraint for param (null = any)
        boolean wildcard; // {path:.*} wildcard
        Map<String, TrieNode> literals; // literal children
        List<TrieNode> paramChildren;
        RouteHandler handler; // non-null if route terminates here
        String routePath; // declared template, for observability
        boolean frozen;

        TrieNode() {}

        TrieNode getOrCreateLiteral(String seg) {
            if (frozen) {
                throw new IllegalStateException("RouteIndex is frozen");
            }
            if (paramChildren != null && paramChildren.stream().anyMatch(n -> n.wildcard)) {
                throw new IllegalArgumentException(
                    "Cannot register literal segment '" + seg
                        + "' under a wildcard — wildcard captures all remaining path segments");
            }
            if (literals == null) {
                literals = new LinkedHashMap<>();
            }
            return literals.computeIfAbsent(seg, k -> {
                TrieNode n = new TrieNode();
                n.segment = k;
                return n;
            });
        }

        TrieNode getOrCreateParam(
            String name,
            Pattern regex,
            boolean isWildcard
        ) {
            if (frozen) {
                throw new IllegalStateException("RouteIndex is frozen");
            }
            if (paramChildren == null) paramChildren = new ArrayList<>();
            for (TrieNode existing : paramChildren) {
                boolean sameRegex = (existing.paramPattern == null && regex == null)
                    || (existing.paramPattern != null && regex != null
                        && existing.paramPattern.pattern().equals(regex.pattern()));
                if (existing.paramName.equals(name) && sameRegex && existing.wildcard == isWildcard) {
                    return existing;
                }
            }
            if (isWildcard && literals != null && !literals.isEmpty()) {
                throw new IllegalArgumentException(
                    "Cannot register wildcard under a node that already has literal children");
            }
            TrieNode paramChild = new TrieNode();
            paramChild.paramName = name;
            paramChild.paramPattern = regex;
            paramChild.wildcard = isWildcard;
            paramChildren.add(paramChild);
            return paramChild;
        }

        void freeze() {
            frozen = true;
            if (literals != null) {
                for (TrieNode child : literals.values()) {
                    child.freeze();
                }
                literals = Map.copyOf(literals);
            }
            if (paramChildren != null) {
                for (TrieNode child : paramChildren) child.freeze();
                // Specificity order is immutable once frozen — precompute it
                // so the hot match path never re-sorts per request.
                paramChildren.sort(
                    Comparator.comparingInt(RouteIndex::parameterSpecificity).reversed());
                paramChildren = List.copyOf(paramChildren);
            }
        }

        @Override
        public String toString() {
            if (segment != null) return segment;
            if (paramName != null) return "{" + paramName + (wildcard ? ":*}" : "}");
            return "/";
        }
    }

    public record RouteMatch(
        RouteHandler handler,
        Map<String, String> pathVariables,
        String routePattern
    ) {
        public RouteMatch {
            routePattern = routePattern == null ? "unmatched" : routePattern;
        }
    }

    /** A registered route's identity; no handler instance is exposed. */
    public record RouteDescription(String method, String path) {
        public RouteDescription {
            java.util.Objects.requireNonNull(method, "method");
            java.util.Objects.requireNonNull(path, "path");
        }
    }
}
