package org.indexact.execution;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.PrimitiveIterator;
import java.util.NoSuchElementException;
import java.util.stream.IntStream;
import org.apache.lucene.util.FixedBitSet;
import org.indexact.index.Snapshot;

/** Immutable density-adaptive global Lucene-document membership with leaf-relative access. */
public final class StateMembership {
    public enum Representation {
        DENSE,
        SPARSE,
        ROARING
    }

    private sealed interface LeafMembership permits DenseLeaf, SparseLeaf, FullLeaf, RoaringLeaf {
        int cardinality();

        boolean contains(int localDocument);

        int[] documents();

        PrimitiveIterator.OfInt iterator();

        Representation representation();
    }

    /** Deletion-free CORPUS: immutable range, no per-session array or bitmap build. */
    private record FullLeaf(int cardinality) implements LeafMembership {
        @Override
        public boolean contains(int document) {
            return document >= 0 && document < cardinality;
        }

        @Override
        public int[] documents() {
            return IntStream.range(0, cardinality).toArray();
        }

        @Override
        public PrimitiveIterator.OfInt iterator() {
            return IntStream.range(0, cardinality).iterator();
        }

        @Override
        public Representation representation() {
            return Representation.DENSE;
        }
    }

    private record DenseLeaf(FixedBitSet bits, int cardinality) implements LeafMembership {
        @Override
        public PrimitiveIterator.OfInt iterator() {
            return new PrimitiveIterator.OfInt() {
                private int remaining = cardinality;
                private int from;

                public boolean hasNext() { return remaining > 0; }

                public int nextInt() {
                    if (!hasNext()) { throw new NoSuchElementException(); }
                    int next = bits.nextSetBit(from);
                    from = next + 1;
                    remaining--;
                    return next;
                }
            };
        }

        @Override
        public boolean contains(int localDocument) {
            return localDocument >= 0 && localDocument < bits.length() && bits.get(localDocument);
        }

        @Override
        public int[] documents() {
            int[] result = new int[cardinality];
            int cursor = 0;
            for (int document = 0; document < bits.length(); document++) {
                if (bits.get(document)) {
                    result[cursor++] = document;
                }
            }
            return result;
        }

        @Override
        public Representation representation() {
            return Representation.DENSE;
        }
    }

    private record SparseLeaf(int[] sortedDocuments) implements LeafMembership {
        SparseLeaf {
            sortedDocuments = sortedDocuments.clone();
        }

        @Override
        public PrimitiveIterator.OfInt iterator() {
            return Arrays.stream(sortedDocuments).iterator();
        }

        @Override
        public int cardinality() {
            return sortedDocuments.length;
        }

        @Override
        public boolean contains(int localDocument) {
            return Arrays.binarySearch(sortedDocuments, localDocument) >= 0;
        }

        @Override
        public int[] documents() {
            return sortedDocuments.clone();
        }

        @Override
        public Representation representation() {
            return Representation.SPARSE;
        }
    }

    /** Lucene's immutable Roaring container; no additional library or index is required. */
    private record RoaringLeaf(org.apache.lucene.util.RoaringDocIdSet data) implements LeafMembership {
        public int cardinality() { return data.cardinality(); }
        public boolean contains(int document) {
            if (document < 0 || document == Integer.MAX_VALUE) return false;
            try {
                org.apache.lucene.search.DocIdSetIterator cursor = data.iterator();
                return cursor != null && cursor.advance(document) == document;
            } catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
        }
        public int[] documents() {
            int[] result = new int[cardinality()];
            PrimitiveIterator.OfInt cursor = iterator();
            for (int i = 0; i < result.length; i++) result[i] = cursor.nextInt();
            return result;
        }
        public PrimitiveIterator.OfInt iterator() {
            try {
                org.apache.lucene.search.DocIdSetIterator cursor = data.iterator();
                return new PrimitiveIterator.OfInt() {
                    private int next = advance();
                    private int advance() {
                        try { return cursor == null ? Integer.MAX_VALUE : cursor.nextDoc(); }
                        catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                    }
                    public boolean hasNext() { return next != Integer.MAX_VALUE; }
                    public int nextInt() {
                        if (!hasNext()) throw new NoSuchElementException();
                        int value = next;
                        next = advance();
                        return value;
                    }
                };
            } catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
        }
        public Representation representation() { return Representation.ROARING; }
    }

    private static final LeafMembership EMPTY_LEAF = new FullLeaf(0);

    private final Snapshot snapshot;
    private final LeafMembership data;
    private volatile long docKeyMaterializations;
    private static final java.lang.invoke.VarHandle DOC_KEY_COUNT;
    static {
        try {
            DOC_KEY_COUNT = java.lang.invoke.MethodHandles.lookup().findVarHandle(
                    StateMembership.class, "docKeyMaterializations", long.class);
        } catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
    }

    private StateMembership(Snapshot snapshot, LeafMembership data) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.data = data;
    }

    public static StateMembership all(Snapshot snapshot) {
        return new StateMembership(snapshot, new FullLeaf(snapshot.maxDocumentId()));
    }

    public boolean belongsTo(Snapshot candidate) { return snapshot == candidate; }
    public String snapshotId() { return snapshot.snapshotId(); }
    public long cardinality() { return data.cardinality(); }
    public int leafCount() { return snapshot.leafCount(); }
    public Representation representation(int leafOrdinal) {
        snapshot.leafMaxDoc(leafOrdinal);
        return data.representation();
    }
    public PrimitiveIterator.OfInt iterator() { return data.iterator(); }

    public static StateMembership fromDocKeys(Snapshot snapshot, Collection<String> docKeys) {
        Objects.requireNonNull(docKeys, "docKeys");
        final int[] documents;
        try {
            documents = docKeys.stream().mapToInt(snapshot::internalDocumentId).sorted().distinct().toArray();
        } catch (NoSuchElementException error) {
            throw new IllegalArgumentException("membership contains an unknown DocKey", error);
        }
        if (documents.length != docKeys.size()) throw new IllegalArgumentException("membership contains duplicate DocKeys");
        return new StateMembership(snapshot, buildLeaf(snapshot.maxDocumentId(), documents));
    }

    public static StateMembership fromGlobalDocuments(Snapshot snapshot, int[] globalDocuments) {
        Objects.requireNonNull(snapshot, "snapshot");
        int[] documents = globalDocuments.clone();
        for (int document : documents) snapshot.leafOrdinal(document);
        Arrays.sort(documents);
        int unique = 0;
        for (int document : documents) {
            if (unique == 0 || documents[unique - 1] != document) documents[unique++] = document;
        }
        if (unique != documents.length) documents = Arrays.copyOf(documents, unique);
        return new StateMembership(snapshot, buildLeaf(snapshot.maxDocumentId(), documents));
    }

    public boolean contains(int leafOrdinal, int localDocument) {
        int maxDoc = snapshot.leafMaxDoc(leafOrdinal);
        return localDocument >= 0 && localDocument < maxDoc
                && data.contains(snapshot.leafDocumentBase(leafOrdinal) + localDocument);
    }
    public boolean containsGlobal(int globalDocument) {
        snapshot.leafOrdinal(globalDocument);
        return data.contains(globalDocument);
    }
    public int[] globalDocuments() { return data.documents(); }

    /** Seek directly into the global container; never rescan preceding leaves. */
    public int[] documents(int leafOrdinal) {
        int start = snapshot.leafDocumentBase(leafOrdinal);
        int end = start + snapshot.leafMaxDoc(leafOrdinal);
        PrimitiveIterator.OfInt cursor = iteratorFrom(start);
        return java.util.stream.StreamSupport.intStream(
                java.util.Spliterators.spliteratorUnknownSize(cursor, java.util.Spliterator.ORDERED), false)
                .takeWhile(document -> document < end).map(document -> document - start).toArray();
    }

    private PrimitiveIterator.OfInt iteratorFrom(int start) {
        if (data instanceof FullLeaf full) return IntStream.range(Math.min(start, full.cardinality()), full.cardinality()).iterator();
        if (data instanceof SparseLeaf sparse) {
            int index = Arrays.binarySearch(sparse.sortedDocuments(), start);
            int begin = index >= 0 ? index : -index - 1;
            return Arrays.stream(sparse.sortedDocuments(), begin, sparse.sortedDocuments().length).iterator();
        }
        if (data instanceof DenseLeaf dense) {
            return new PrimitiveIterator.OfInt() {
                private int next = seek(start);
                private int seek(int from) {
                    if (from >= dense.bits().length()) return Integer.MAX_VALUE;
                    int found = dense.bits().nextSetBit(from);
                    return found < 0 || found >= dense.bits().length() ? Integer.MAX_VALUE : found;
                }
                public boolean hasNext() { return next != Integer.MAX_VALUE; }
                public int nextInt() {
                    if (!hasNext()) throw new NoSuchElementException();
                    int result = next; next = seek(result + 1); return result;
                }
            };
        }
        try {
            org.apache.lucene.search.DocIdSetIterator cursor = ((RoaringLeaf) data).data().iterator();
            int first = cursor == null ? Integer.MAX_VALUE : cursor.advance(start);
            return new PrimitiveIterator.OfInt() {
                private int next = first;
                public boolean hasNext() { return next != Integer.MAX_VALUE; }
                public int nextInt() {
                    if (!hasNext()) throw new NoSuchElementException();
                    int result = next;
                    try { next = cursor.nextDoc(); }
                    catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                    return result;
                }
            };
        } catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
    }

    public java.util.Set<String> docKeys() {
        DOC_KEY_COUNT.getAndAdd(this, 1L);
        java.util.HashSet<String> result = new java.util.HashSet<>();
        PrimitiveIterator.OfInt cursor = iterator();
        while (cursor.hasNext()) result.add(snapshot.docKeyForInternalDocument(cursor.nextInt()));
        return java.util.Set.copyOf(result);
    }
    public long docKeyMaterializationCount() { return docKeyMaterializations; }
    public List<String> orderedDocKeys() {
        if (cardinality() == snapshot.maxDocumentId()) return snapshot.docKeys();
        List<String> result = new ArrayList<>(Math.toIntExact(cardinality()));
        PrimitiveIterator.OfInt documents = iterator();
        while (documents.hasNext()) result.add(snapshot.docKeyForInternalDocument(documents.nextInt()));
        result.sort(org.indexact.index.SnapshotBuilder.CODE_POINT_ORDER);
        return List.copyOf(result);
    }
    public StateMembership intersect(StateMembership other) { requireCompatible(other); return combine(other, 0); }
    public StateMembership union(StateMembership other) { requireCompatible(other); return combine(other, 1); }
    public StateMembership difference(StateMembership other) { requireCompatible(other); return combine(other, 2); }

    private StateMembership combine(StateMembership other, int operation) {
        if (this == other || data == other.data) {
            return operation == 2 ? new StateMembership(snapshot, EMPTY_LEAF) : this;
        }
        if (other.cardinality() == 0) return operation == 0 ? other : this;
        if (cardinality() == 0) return operation == 1 ? other : this;
        if (operation == 0 && cardinality() == snapshot.maxDocumentId()) return other;
        if (operation == 0 && other.cardinality() == snapshot.maxDocumentId()) return this;
        if (operation == 1 && cardinality() == snapshot.maxDocumentId()) return this;
        if (operation == 1 && other.cardinality() == snapshot.maxDocumentId()) return other;
        int[] merged;
        if (data instanceof DenseLeaf left && other.data instanceof DenseLeaf right) {
            FixedBitSet bits = left.bits().clone();
            switch (operation) {
                case 0 -> bits.and(right.bits());
                case 1 -> bits.or(right.bits());
                case 2 -> bits.andNot(right.bits());
                default -> throw new AssertionError(operation);
            }
            merged = new DenseLeaf(bits, Math.toIntExact(bits.cardinality())).documents();
        } else merged = mergeSorted(data.documents(), other.data.documents(), operation);
        if (merged.length == cardinality()) return this;
        if (operation != 2 && merged.length == other.cardinality()) return other;
        return new StateMembership(snapshot, buildLeaf(snapshot.maxDocumentId(), merged));
    }

    private static LeafMembership buildLeaf(int maxDoc, int[] sortedDocuments) {
        if (sortedDocuments.length == 0) return EMPTY_LEAF;
        if (sortedDocuments.length == maxDoc) return new FullLeaf(maxDoc);
        org.apache.lucene.util.RoaringDocIdSet.Builder builder =
                new org.apache.lucene.util.RoaringDocIdSet.Builder(maxDoc);
        for (int document : sortedDocuments) builder.add(document);
        org.apache.lucene.util.RoaringDocIdSet roaring = builder.build();
        // Representation selection affects storage only. Heap is independently instrumented.
        long arrayBytes = 16L + 4L * sortedDocuments.length;
        long bitmapBytes = 40L + 8L * ((maxDoc + 63L) / 64L);
        if (roaring.ramBytesUsed() < Math.min(arrayBytes, bitmapBytes)) return new RoaringLeaf(roaring);
        if (bitmapBytes < arrayBytes) {
            FixedBitSet bits = new FixedBitSet(maxDoc);
            for (int document : sortedDocuments) bits.set(document);
            return new DenseLeaf(bits, sortedDocuments.length);
        }
        return new SparseLeaf(sortedDocuments);
    }

    private static int[] mergeSorted(int[] left, int[] right, int operation) {
        int[] output = new int[operation == 1 ? left.length + right.length : left.length];
        int l = 0;
        int r = 0;
        int out = 0;
        while (l < left.length || r < right.length) {
            int comparison = l >= left.length
                    ? 1
                    : r >= right.length ? -1 : Integer.compare(left[l], right[r]);
            if (comparison == 0) {
                if (operation != 2) {
                    output[out++] = left[l];
                }
                l++;
                r++;
            } else if (comparison < 0) {
                if (operation != 0) {
                    output[out++] = left[l];
                }
                l++;
            } else {
                if (operation == 1) {
                    output[out++] = right[r];
                }
                r++;
            }
        }
        return Arrays.copyOf(output, out);
    }

    private void requireCompatible(StateMembership other) {
        Objects.requireNonNull(other, "other");
        if (snapshot != other.snapshot) {
            throw new IllegalArgumentException("memberships belong to different snapshot instances");
        }
    }
}
