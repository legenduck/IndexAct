package org.indexact.state;

import java.util.Map;

/** State handles are synthesized from the record, not duplicated as retained map keys. */
public final class StateTable extends CompactTable<StateRecord> {
    public StateTable(Map<String, StateRecord> source) { super(source); }
    @Override String key(StateRecord value) { return value.handle(); }
    @Override int hash(StateRecord value) { return Long.hashCode(value.handleOrdinal()); }
    @Override int hashKey(String key) { return Long.hashCode(StateRecord.parseHandle(key)); }
    @Override boolean matches(StateRecord value, String key) { return value.matchesHandle(key); }
}
