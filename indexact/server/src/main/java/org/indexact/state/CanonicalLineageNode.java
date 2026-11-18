package org.indexact.state;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One immutable content-addressed lineage DAG node. */
public final class CanonicalLineageNode {
    private static final Set<String> CREATORS = Set.of(
            "CORPUS", "FILTER", "INTERSECT", "UNION", "DIFFERENCE",
            "RANK", "TOPK", "RESTRICT", "AS_SET");

    private final byte[] id;
    private final String op;
    private final Object parent0;
    private final Object parent1;
    private final byte[] argumentBytes;
    private final int argumentLength;
    private final int nodeLength;

    public CanonicalLineageNode(String op, List<String> parents, Object args) {
        this(op, parents == null ? null : parents.toArray(), args);
    }

    public static CanonicalLineageNode withParents(String op, List<CanonicalLineageNode> parents, Object args) {
        return new CanonicalLineageNode(op, parents.toArray(), args);
    }

    private CanonicalLineageNode(String op, Object[] parents, Object args) {
        if (!CREATORS.contains(op)) {
            throw new IllegalArgumentException("unknown StateCreator: " + op);
        }
        if (parents == null) {
            throw new NullPointerException("parents");
        }
        for (Object parent : parents) {
            if (!(parent instanceof CanonicalLineageNode)
                    && (!(parent instanceof String text) || !text.matches("lin-[0-9a-f]{64}"))) {
                throw new IllegalArgumentException("lineage parents must be LineageId values");
            }
        }
        int expectedParents = switch (op) {
            case "CORPUS" -> 0;
            case "FILTER", "RANK", "TOPK", "AS_SET" -> 1;
            case "INTERSECT", "UNION", "DIFFERENCE", "RESTRICT" -> 2;
            default -> throw new AssertionError(op);
        };
        if (parents.length != expectedParents) {
            throw new IllegalArgumentException(
                    op + " lineage requires " + expectedParents + " parent(s)");
        }
        this.op = op.intern(); // finite validated operation vocabulary only
        this.parent0 = parents.length > 0 ? parents[0] : null;
        this.parent1 = parents.length > 1 ? parents[1] : null;
        Object frozen = freeze(args);
        byte[] encoded = org.indexact.protocol.json.CompactWireJson.encode(frozen);
        this.argumentLength = encoded.length;
        this.argumentBytes = pack(encoded);

        LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
        payload.put("op", op);
        payload.put("parents", parents());
        payload.put("args", frozen);
        this.id = sha256(Jcs.encode(payload));
        this.nodeLength = Jcs.encode(toWire()).length;
    }

    public String id() { return "lin-" + HexFormat.of().formatHex(id); }

    public int idHash() { return java.util.Arrays.hashCode(id); }

    static int idHash(String key) {
        if (key == null || key.length() != 68 || !key.startsWith("lin-")) return 0;
        int hash = 1;
        for (int i = 4; i < key.length(); i += 2) {
            int a = hex(key.charAt(i)), b = hex(key.charAt(i + 1));
            if (a < 0 || b < 0) return 0;
            hash = 31 * hash + (byte) ((a << 4) | b);
        }
        return hash;
    }

    public boolean matchesId(String key) {
        if (key == null || key.length() != 68 || !key.startsWith("lin-")) return false;
        for (int i = 0; i < id.length; i++) {
            int a = hex(key.charAt(4 + 2 * i)), b = hex(key.charAt(5 + 2 * i));
            if (a < 0 || b < 0 || id[i] != (byte) ((a << 4) | b)) return false;
        }
        return true;
    }

    private static int hex(char c) {
        return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
    }

    public String op() {
        return op;
    }

    public List<String> parents() {
        if (parent0 == null) return List.of();
        String first = parent0 instanceof CanonicalLineageNode node ? node.id() : (String) parent0;
        if (parent1 == null) return List.of(first);
        return List.of(first, parent1 instanceof CanonicalLineageNode node ? node.id() : (String) parent1);
    }

    public Object args() {
        try {
            byte[] decoded = argumentBytes;
            if (argumentBytes.length != argumentLength) {
                java.util.zip.Inflater inflater = new java.util.zip.Inflater();
                try {
                    inflater.setInput(argumentBytes);
                    decoded = new byte[argumentLength];
                    int offset = 0;
                    while (!inflater.finished() && offset < decoded.length) {
                        int count = inflater.inflate(decoded, offset, decoded.length - offset);
                        if (count == 0) throw new IllegalStateException("corrupt compact lineage arguments");
                        offset += count;
                    }
                    if (offset != argumentLength || !inflater.finished()) {
                        throw new IllegalStateException("corrupt compact lineage argument length");
                    }
                } finally {
                    inflater.end();
                }
            }
            return thaw(org.indexact.protocol.json.StrictJsonParser.parse(decoded));
        } catch (Exception error) {
            throw new IllegalStateException("cannot restore admitted lineage arguments", error);
        }
    }

    public byte[] payloadBytes() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("op", op);
        payload.put("parents", parents());
        payload.put("args", args());
        return Jcs.encode(payload);
    }

    public byte[] nodeBytes() {
        return Jcs.encode(toWire());
    }

    public int lineageNodeBytes() {
        return nodeLength;
    }

    public Map<String, Object> toWire() {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("id", id());
        result.put("op", op);
        result.put("parents", parents());
        result.put("args", args());
        return result;
    }

    private static Object freeze(Object value) {
        record Frame(Object value, boolean expanded) {}
        java.util.ArrayDeque<Frame> work = new java.util.ArrayDeque<>();
        java.util.IdentityHashMap<Object, Boolean> active = new java.util.IdentityHashMap<>();
        ArrayList<Object> built = new ArrayList<>();
        work.push(new Frame(value, false));
        while (!work.isEmpty()) {
            Frame frame = work.pop();
            Object current = frame.value();
            if (!frame.expanded() && (current instanceof List<?> || current instanceof Map<?, ?>)) {
                if (active.put(current, Boolean.TRUE) != null) {
                    throw new IllegalArgumentException("lineage args must not contain a cycle");
                }
                work.push(new Frame(current, true));
                List<?> children = current instanceof List<?> list
                        ? list : new ArrayList<>(((Map<?, ?>) current).values());
                for (int index = children.size() - 1; index >= 0; index--) {
                    work.push(new Frame(children.get(index), false));
                }
                continue;
            }
            if (frame.expanded()) {
                active.remove(current);
            }
            if (current instanceof List<?> list) {
                int start = built.size() - list.size();
                List<Object> children = new ArrayList<>(built.subList(start, built.size()));
                built.subList(start, built.size()).clear();
                built.add(Collections.unmodifiableList(children));
            } else if (current instanceof Map<?, ?> map) {
                int start = built.size() - map.size();
                List<Object> children = new ArrayList<>(built.subList(start, built.size()));
                built.subList(start, built.size()).clear();
                LinkedHashMap<String, Object> result = new LinkedHashMap<>();
                int index = 0;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) {
                        throw new IllegalArgumentException("lineage object keys must be strings");
                    }
                    if (result.containsKey(key)) {
                        throw new IllegalArgumentException("duplicate lineage object property");
                    }
                    result.put(key, children.get(index++));
                }
                built.add(Collections.unmodifiableMap(result));
            } else if (current == null || current instanceof Boolean || current instanceof String
                    || current instanceof Byte || current instanceof Short
                    || current instanceof Integer || current instanceof Long
                    || current instanceof Float || current instanceof Double) {
                Jcs.encode(current);
                boolean zero = current instanceof Double doubleValue && doubleValue == 0.0
                        || current instanceof Float floatValue && floatValue == 0.0f;
                if (zero) {
                    built.add(0.0);
                } else {
                    built.add(current);
                }
            } else {
                throw new IllegalArgumentException("args is outside the lineage JSON domain");
            }
        }
        return built.getFirst();
    }

    private static Object thaw(Object value) {
        record Frame(Object value, boolean expanded) {}
        java.util.ArrayDeque<Frame> work = new java.util.ArrayDeque<>();
        ArrayList<Object> built = new ArrayList<>();
        work.push(new Frame(value, false));
        while (!work.isEmpty()) {
            Frame frame = work.pop();
            Object current = frame.value();
            if (!frame.expanded() && (current instanceof List<?> || current instanceof Map<?, ?>)) {
                work.push(new Frame(current, true));
                List<?> children = current instanceof List<?> list
                        ? list : new ArrayList<>(((Map<?, ?>) current).values());
                for (int index = children.size() - 1; index >= 0; index--) {
                    work.push(new Frame(children.get(index), false));
                }
                continue;
            }
            if (current instanceof List<?> list) {
                int start = built.size() - list.size();
                List<Object> children = new ArrayList<>(built.subList(start, built.size()));
                built.subList(start, built.size()).clear();
                built.add(children);
            } else if (current instanceof Map<?, ?> map) {
                int start = built.size() - map.size();
                List<Object> children = new ArrayList<>(built.subList(start, built.size()));
                built.subList(start, built.size()).clear();
                LinkedHashMap<String, Object> result = new LinkedHashMap<>();
                int index = 0;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    result.put((String) entry.getKey(), children.get(index++));
                }
                built.add(result);
            } else if (current instanceof org.indexact.protocol.json.JsonNumber number) {
                if (number.isIntegerSyntax() && number.exactInteger().abs().compareTo(
                        java.math.BigInteger.valueOf(9_007_199_254_740_991L)) <= 0) {
                    built.add(number.exactInteger().longValueExact());
                } else {
                    built.add(number.binary64());
                }
            } else {
                built.add(current);
            }
        }
        return built.getFirst();
    }

    private static byte[] pack(byte[] input) {
        if (input.length < 64) return input;
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION);
        try {
            deflater.setInput(input);
            deflater.finish();
            byte[] buffer = new byte[input.length];
            int length = deflater.deflate(buffer);
            return deflater.finished() && length < input.length
                    ? java.util.Arrays.copyOf(buffer, length) : input;
        } finally {
            deflater.end();
        }
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError("SHA-256 is required by Java", error);
        }
    }
}
