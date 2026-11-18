package org.indexact.state;

import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/** Open-addressed lookup using identities already present in values; no retained key or entry objects. */
abstract class CompactTable<V> extends AbstractMap<String, V> {
    private enum Marker { REMOVED }
    private Object[] values;
    private int size;
    private int occupied;
    private int version;

    CompactTable(Map<String, V> source) {
        int capacity = 8;
        while ((long) capacity < 2L * source.size()) capacity = Math.multiplyExact(capacity, 2);
        values = new Object[capacity];
        for (V value : source.values()) insert(value);
    }

    abstract String key(V value);
    abstract int hash(V value);
    abstract int hashKey(String key);
    abstract boolean matches(V value, String key);

    private static int spread(int hash) { return hash ^ (hash >>> 16); }
    @SuppressWarnings("unchecked") private V value(int slot) { return (V) values[slot]; }
    private boolean active(int slot) { return values[slot] != null && values[slot] != Marker.REMOVED; }
    private int find(String key) {
        int mask = values.length - 1;
        for (int slot = spread(hashKey(key)) & mask; values[slot] != null; slot = (slot + 1) & mask) {
            if (active(slot) && matches(value(slot), key)) return slot;
        }
        return -1;
    }
    private void insert(V value) {
        int mask = values.length - 1;
        int slot = spread(hash(value)) & mask;
        while (values[slot] != null && values[slot] != Marker.REMOVED) slot = (slot + 1) & mask;
        if (values[slot] == null) occupied++;
        values[slot] = value;
        size++;
    }
    private void rehash(int capacity) {
        Object[] old = values;
        values = new Object[capacity];
        size = occupied = 0;
        for (Object item : old) {
            if (item != null && item != Marker.REMOVED) {
                @SuppressWarnings("unchecked") V value = (V) item;
                insert(value);
            }
        }
    }
    @Override public int size() { return size; }
    @Override public boolean containsKey(Object key) { return key instanceof String text && find(text) >= 0; }
    @Override public V get(Object key) {
        int slot = key instanceof String text ? find(text) : -1;
        return slot < 0 ? null : value(slot);
    }
    @Override public V put(String key, V value) {
        java.util.Objects.requireNonNull(value);
        if (!matches(value, key)) throw new IllegalArgumentException("key does not identify the supplied value");
        int slot = find(key);
        if (slot >= 0) {
            V previous = value(slot);
            values[slot] = value;
            return previous;
        }
        if (2L * (size + 1) > values.length) rehash(Math.multiplyExact(values.length, 2));
        else if (4L * (occupied + 1) >= 3L * values.length) rehash(values.length);
        insert(value);
        version++;
        return null;
    }
    private V removeSlot(int slot) {
        V previous = value(slot);
        values[slot] = Marker.REMOVED;
        size--;
        version++;
        return previous;
    }
    @Override public V remove(Object key) {
        int slot = key instanceof String text ? find(text) : -1;
        return slot < 0 ? null : removeSlot(slot);
    }
    @Override public void clear() {
        values = new Object[8];
        size = occupied = 0;
        version++;
    }

    private abstract class Cursor<T> implements Iterator<T> {
        private int next;
        private int last = -1;
        private int expected = version;
        abstract T item(V value);
        private void checkVersion() { if (expected != version) throw new ConcurrentModificationException(); }
        @Override public boolean hasNext() {
            checkVersion();
            while (next < values.length && !active(next)) next++;
            return next < values.length;
        }
        @Override public T next() {
            if (!hasNext()) throw new NoSuchElementException();
            last = next++;
            return item(value(last));
        }
        @Override public void remove() {
            checkVersion();
            if (last < 0) throw new IllegalStateException();
            removeSlot(last);
            last = -1;
            expected = version;
        }
    }
    @Override public Collection<V> values() {
        return new AbstractCollection<>() {
            @Override public int size() { return CompactTable.this.size; }
            @Override public Iterator<V> iterator() { return new Cursor<>() { V item(V value) { return value; } }; }
        };
    }
    @Override public Set<Entry<String, V>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() { return CompactTable.this.size; }
            @Override public Iterator<Entry<String, V>> iterator() {
                return new Cursor<>() {
                    Entry<String, V> item(V value) {
                        return new SimpleEntry<>(key(value), value) {
                            @Override public V setValue(V replacement) {
                                V previous = CompactTable.this.put(getKey(), replacement);
                                super.setValue(replacement);
                                return previous;
                            }
                        };
                    }
                };
            }
        };
    }
}
