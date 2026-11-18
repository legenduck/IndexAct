package org.indexact.state;

import java.util.Map;

/** SHA-256 keys live once, as the node's32-byte digest; wire hex strings are temporary. */
public final class LineageTable extends CompactTable<CanonicalLineageNode> {
    public LineageTable(Map<String, CanonicalLineageNode> source) { super(source); }
    @Override String key(CanonicalLineageNode value) { return value.id(); }
    @Override int hash(CanonicalLineageNode value) { return value.idHash(); }
    @Override int hashKey(String key) { return CanonicalLineageNode.idHash(key); }
    @Override boolean matches(CanonicalLineageNode value, String key) { return value.matchesId(key); }
}
