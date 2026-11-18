package org.indexact.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.LongAdder;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.search.DocIdSetIterator;
import org.indexact.analysis.ContractAnalyzer;
import org.indexact.expression.Combine;
import org.indexact.expression.ScoringExpression;
import org.indexact.expression.Term;
import org.indexact.expression.Weight;
import org.indexact.expression.WeightedTerm;
import org.indexact.index.Snapshot;

/** Document RANK arithmetic with the serving process's BM25 parameters. */
public final class ScoringPlan {
    /** Exact order and binary64 scores in primitive arrays; collection views do not retain boxes. */
    public static final class Materialization {
        private final Snapshot snapshot;
        private final String[] detachedKeys;
        private final Object documentIds;
        private final Object scoreValues;

        public Materialization(List<String> order, List<Double> scores) {
            this(null, order, scores);
        }

        Materialization(Snapshot snapshot, List<String> order, List<Double> scores) {
            if (order.size() != scores.size()) throw new IllegalArgumentException("order/score lengths differ");
            this.snapshot = snapshot;
            this.detachedKeys = snapshot == null ? order.toArray(String[]::new) : null;
            this.documentIds = snapshot == null ? null : PackedIntArray.own(order.stream().mapToInt(snapshot::internalDocumentId).toArray());
            this.scoreValues = PackedScores.own(scores);
        }

        long primitivePayloadBytes(java.util.Set<Object> seen) {
            return (documentIds == null ? (seen.add(detachedKeys) ? 8L * detachedKeys.length : 0)
                    : PackedIntArray.payload(documentIds, seen)) + PackedScores.payload(scoreValues, seen);
        }

        private int size() { return documentIds == null ? detachedKeys.length : PackedIntArray.size(documentIds); }

        double scoreFor(String docKey) {
            int wanted = -1;
            if (snapshot != null) {
                try { wanted = snapshot.internalDocumentId(docKey); }
                catch (java.util.NoSuchElementException missing) { /* Match the same public failure below. */ }
            }
            for (int i = 0; i < size(); i++) {
                if (snapshot == null ? detachedKeys[i].equals(docKey) : PackedIntArray.get(documentIds, i) == wanted) {
                    return PackedScores.get(scoreValues, i);
                }
            }
            throw new java.util.NoSuchElementException("document is not ranked: " + docKey);
        }

        StateMembership membership(Snapshot owner) {
            if (snapshot != owner) return StateMembership.fromDocKeys(owner, order());
            return StateMembership.fromGlobalDocuments(owner, PackedIntArray.copy(documentIds));
        }

        public List<String> order() {
            return new java.util.AbstractList<>() {
                public int size() { return Materialization.this.size(); }
                public String get(int index) {
                    java.util.Objects.checkIndex(index, size());
                    return snapshot == null ? detachedKeys[index] : snapshot.docKeyForInternalDocument(PackedIntArray.get(documentIds, index));
                }
            };
        }

        public List<Double> scores() {
            return new java.util.AbstractList<>() {
                public int size() { return Materialization.this.size(); }
                public Double get(int index) { return PackedScores.get(scoreValues, java.util.Objects.checkIndex(index, size())); }
            };
        }
    }

    private record ScoredDocument(String docKey, double score) {}

    @FunctionalInterface
    private interface PostingsAccessor {
        PostingsEnum open() throws IOException;
    }

    public static final class Atom {
        private final String token;
        private final byte[] tokenUtf8;
        private final double weight;
        private final long canonicalWeightBits;
        private final int documentFrequency;
        private final double idf;
        private final PostingsAccessor postingsAccessor;

        Atom(
                String token,
                double weight,
                int documentFrequency,
                double idf,
                PostingsAccessor postingsAccessor) {
            this.token = token;
            this.tokenUtf8 = token.getBytes(StandardCharsets.UTF_8);
            this.weight = weight == 0.0 ? 0.0 : weight;
            this.canonicalWeightBits = Double.doubleToRawLongBits(this.weight);
            this.documentFrequency = documentFrequency;
            this.idf = idf;
            this.postingsAccessor = postingsAccessor;
        }

        public String token() {
            return token;
        }

        public byte[] tokenUtf8() {
            return tokenUtf8.clone();
        }

        public double weight() {
            return weight;
        }

        public long canonicalWeightBits() {
            return canonicalWeightBits;
        }

        public int documentFrequency() {
            return documentFrequency;
        }

        public double idf() {
            return idf;
        }
    }

    private static final Comparator<Atom> ATOM_ORDER = (left, right) -> {
        int tokenOrder = Arrays.compareUnsigned(left.tokenUtf8, right.tokenUtf8);
        return tokenOrder != 0
                ? tokenOrder
                : Long.compareUnsigned(left.canonicalWeightBits, right.canonicalWeightBits);
    };

    private final Snapshot snapshot;
    private final byte[] canonicalAtoms;
    private final Bm25Parameters bm25;
    private final LongAdder postingsCursorOpens = new LongAdder();

    private static final Comparator<ScoredDocument> BEST_FIRST = Comparator
            .comparingDouble(ScoredDocument::score)
            .reversed()
            .thenComparing(ScoredDocument::docKey, org.indexact.index.SnapshotBuilder.CODE_POINT_ORDER);

    private ScoringPlan(Snapshot snapshot, List<Atom> atoms, Bm25Parameters bm25) {
        this.snapshot = snapshot;
        int bytes = 0;
        for (Atom atom : atoms) bytes = Math.addExact(bytes, Math.addExact(12, atom.tokenUtf8.length));
        java.nio.ByteBuffer packed = java.nio.ByteBuffer.allocate(bytes);
        for (Atom atom : atoms) {
            packed.putDouble(atom.weight).putInt(atom.tokenUtf8.length).put(atom.tokenUtf8);
        }
        this.canonicalAtoms = packed.array();
        this.bm25 = java.util.Objects.requireNonNull(bm25, "bm25");
    }

    public static ScoringPlan build(
            Snapshot snapshot, ContractAnalyzer analyzer, ScoringExpression expression)
            throws IOException {
        return build(snapshot, analyzer, expression, Bm25Parameters.WIKIPEDIA_18);
    }

    public static ScoringPlan build(
            Snapshot snapshot, ContractAnalyzer analyzer, ScoringExpression expression,
            Bm25Parameters bm25)
            throws IOException {
        List<WeightedTerm> submitted = submittedAtoms(expression);
        List<Atom> canonical = new ArrayList<>(submitted.size());
        long documentCount = snapshot.manifest().documentCount();
        for (WeightedTerm atom : submitted) {
            String token = analyzer.analyzeTerm(atom.term().surface()).text();
            int df = snapshot.documentFrequency(token);
            canonical.add(new Atom(
                    token,
                    atom.weight(),
                    df,
                    idf(documentCount, df),
                    () -> snapshot.termFrequencyPostings(token)));
        }
        canonical.sort(ATOM_ORDER);
        ScoringPlan result = new ScoringPlan(snapshot, canonical, bm25);
        result.validateFiniteUpperBound(canonical);
        return result;
    }

    public List<Atom> atoms() {
        try { return List.copyOf(restoreAtoms()); }
        catch (IOException error) { throw new java.io.UncheckedIOException(error); }
    }

    /** Compilation is operation-local; only canonical terms and exact weights remain in the state. */
    private List<Atom> restoreAtoms() throws IOException {
        java.nio.ByteBuffer packed = java.nio.ByteBuffer.wrap(canonicalAtoms);
        List<Atom> result = new ArrayList<>();
        long documents = snapshot.manifest().documentCount();
        while (packed.hasRemaining()) {
            double weight = packed.getDouble();
            int length = packed.getInt();
            String term = new String(canonicalAtoms, packed.position(), length, StandardCharsets.UTF_8);
            packed.position(packed.position() + length);
            int df = snapshot.documentFrequency(term);
            result.add(new Atom(term, weight, df, idf(documents, df), () -> snapshot.termFrequencyPostings(term)));
        }
        return result;
    }

    public Materialization materialize(StateMembership membership) throws IOException {
        List<ScoredDocument> scored = scan(membership, -1);
        scored.sort(BEST_FIRST);
        return materialization(scored);
    }

    public Materialization topK(StateMembership membership, int k) throws IOException {
        if (k == 0) {
            return new Materialization(snapshot, List.of(), List.of());
        }
        List<ScoredDocument> scored = postingsTopK(membership, k);
        if (scored == null) {
            scored = scan(membership, k);
        }
        scored.sort(BEST_FIRST);
        return materialization(scored);
    }

    /**
     * Exact TOPK from the atoms' postings instead of every member. A member that is in no atom's
     * postings has every frequency 0 and therefore scores exactly 0.0. When at least k members score
     * above 0.0, the top k under BEST_FIRST (score descending, then DocKey code-point order) are all
     * postings members, so they are found without visiting the zero-score members; scores use the
     * same per-document arithmetic as {@link #scan}. Otherwise (fewer than k positive members, or
     * postings no smaller than the membership) this returns null and the caller runs the full scan,
     * which also supplies the DocKey-ordered zero-score tail.
     */
    private List<ScoredDocument> postingsTopK(StateMembership membership, int k) throws IOException {
        List<Atom> atoms = restoreAtoms();
        if (!snapshot.snapshotId().equals(membership.snapshotId())) {
            throw new IllegalArgumentException("membership belongs to another snapshot");
        }
        long postingsTotal = 0;
        for (Atom atom : atoms) {
            postingsTotal += atom.documentFrequency;
        }
        if (postingsTotal >= membership.cardinality()) {
            return null;
        }
        PostingsEnum[] postings = new PostingsEnum[atoms.size()];
        for (int index = 0; index < atoms.size(); index++) {
            postings[index] = atoms.get(index).postingsAccessor.open();
            postingsCursorOpens.increment();
            if (postings[index] != null) {
                postings[index].nextDoc();
            }
        }
        PriorityQueue<ScoredDocument> heap =
                new PriorityQueue<>(Math.max(1, k), BEST_FIRST.reversed());
        NumericDocValues lengths = snapshot.documentLengths();
        int visited = 0;
        while (true) {
            if ((visited++ & 1023) == 0 && Thread.currentThread().isInterrupted()) {
                throw new java.io.InterruptedIOException("ranking scan interrupted");
            }
            int document = DocIdSetIterator.NO_MORE_DOCS;
            for (PostingsEnum cursor : postings) {
                if (cursor != null) {
                    document = Math.min(document, cursor.docID());
                }
            }
            if (document == DocIdSetIterator.NO_MORE_DOCS) {
                break;
            }
            if (membership.containsGlobal(document)) {
                if (lengths == null || !lengths.advanceExact(document)) {
                    throw new IOException("snapshot is missing len_tokens for internal document");
                }
                double score = scoreAt(atoms, postings, document, lengths.longValue());
                offer(heap, k, snapshot.docKeyForInternalDocument(document), score);
            }
            for (PostingsEnum cursor : postings) {
                if (cursor != null && cursor.docID() == document) {
                    cursor.nextDoc();
                }
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("ranking scan interrupted");
        }
        if (heap.size() < k || heap.peek().score() <= 0.0) {
            return null;
        }
        return new ArrayList<>(heap);
    }

    /** Diagnostic count: one cursor per canonical atom per physical scan. */
    public long postingsCursorOpenCount() {
        return postingsCursorOpens.sum();
    }

    private List<ScoredDocument> scan(StateMembership membership, int heapLimit) throws IOException {
        List<Atom> atoms = restoreAtoms();
        if (!snapshot.snapshotId().equals(membership.snapshotId())) {
            throw new IllegalArgumentException("membership belongs to another snapshot");
        }
        PostingsEnum[] postings = new PostingsEnum[atoms.size()];
        for (int index = 0; index < atoms.size(); index++) {
            postings[index] = atoms.get(index).postingsAccessor.open();
            postingsCursorOpens.increment();
        }
        List<ScoredDocument> all = heapLimit < 0 ? new ArrayList<>() : null;
        PriorityQueue<ScoredDocument> heap = heapLimit < 0
                ? null
                : new PriorityQueue<>(Math.max(1, heapLimit), BEST_FIRST.reversed());
        NumericDocValues lengths = snapshot.documentLengths();
        java.util.PrimitiveIterator.OfInt documents = membership.iterator();
        int visited = 0;
        while (documents.hasNext()) {
            if ((visited++ & 1023) == 0 && Thread.currentThread().isInterrupted()) {
                throw new java.io.InterruptedIOException("ranking scan interrupted");
            }
            int document = documents.nextInt();
            if (lengths == null || !lengths.advanceExact(document)) {
                throw new IOException("snapshot is missing len_tokens for internal document");
            }
            double score = scoreAt(atoms, postings, document, lengths.longValue());
            String docKey = snapshot.docKeyForInternalDocument(document);
            if (heapLimit < 0) {
                all.add(new ScoredDocument(docKey, score));
            } else {
                offer(heap, heapLimit, docKey, score);
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("ranking scan interrupted");
        }
        return heapLimit < 0 ? all : new ArrayList<>(heap);
    }

    /** One document's score; cursors at or before {@code document} are advanced to it. */
    private double scoreAt(List<Atom> atoms, PostingsEnum[] postings, int document, long length) throws IOException {
        double score = 0.0;
        for (int index = 0; index < atoms.size(); index++) {
            PostingsEnum cursor = postings[index];
            int frequency = 0;
            if (cursor != null) {
                int current = cursor.docID();
                if (current < document) {
                    current = cursor.advance(document);
                }
                if (current == document) {
                    frequency = cursor.freq();
                }
            }
            double contribution = atoms.get(index).weight * termScore(atoms.get(index), frequency, length);
            score = score + contribution;
        }
        score = score == 0.0 ? 0.0 : score;
        if (!Double.isFinite(score) || score < 0.0) {
            throw new ArithmeticException("admitted scoring plan produced an invalid score");
        }
        return score;
    }

    /** Bounded top-k admission under BEST_FIRST (score, then DocKey code-point order). */
    private static void offer(
            PriorityQueue<ScoredDocument> heap, int heapLimit, String docKey, double score) {
        if (heap.size() < heapLimit) {
            heap.add(new ScoredDocument(docKey, score));
        } else if (score > heap.peek().score()
                || (score == heap.peek().score()
                    && org.indexact.index.SnapshotBuilder.CODE_POINT_ORDER
                        .compare(docKey, heap.peek().docKey()) < 0)) {
            heap.poll();
            heap.add(new ScoredDocument(docKey, score));
        }
    }

    private Materialization materialization(List<ScoredDocument> documents) {
        return new Materialization(snapshot,
                documents.stream().map(ScoredDocument::docKey).toList(),
                documents.stream().map(ScoredDocument::score).toList());
    }

    private double termScore(Atom atom, int frequency, long documentLength) {
        if (frequency == 0) {
            return 0.0;
        }
        double f64 = (double) frequency;
        double len64 = (double) documentLength;
        double lenRatio = len64 / snapshot.manifest().avgdl();
        double normTail = bm25.b() * lenRatio;
        double norm = (1.0 - bm25.b()) + normTail;
        double satTail = bm25.k1() * norm;
        double denominator = f64 + satTail;
        double numerator = f64 * (bm25.k1() + 1.0);
        double tfPart = numerator / denominator;
        return atom.idf * tfPart;
    }

    private void validateFiniteUpperBound(List<Atom> atoms) {
        double k1Plus1 = bm25.k1() + 1.0;
        double bound = 0.0;
        for (Atom atom : atoms) {
            double contributionBound;
            if (atom.weight == 0.0 || atom.documentFrequency == 0) {
                contributionBound = 0.0;
            } else {
                double termBound = atom.idf * k1Plus1;
                contributionBound = atom.weight * termBound;
            }
            if (!Double.isFinite(contributionBound)) {
                throw new IllegalArgumentException("scoring contribution upper bound is non-finite");
            }
            bound = bound + contributionBound;
            if (!Double.isFinite(bound)) {
                throw new IllegalArgumentException("scoring accumulator upper bound is non-finite");
            }
        }
    }

    static double idf(long documentCount, long documentFrequency) {
        long difference = Math.subtractExact(documentCount, documentFrequency);
        double idfNumerator = (double) difference + 0.5;
        double idfDenominator = (double) documentFrequency + 0.5;
        double idfRatio = idfNumerator / idfDenominator;
        double idfArgument = 1.0 + idfRatio;
        return StrictMath.log(idfArgument);
    }

    private static List<WeightedTerm> submittedAtoms(ScoringExpression expression) {
        if (expression instanceof Term term) {
            return List.of(new WeightedTerm(1.0, term));
        }
        if (expression instanceof Combine combine) {
            return combine.terms().stream().map(term -> new WeightedTerm(1.0, term)).toList();
        }
        if (expression instanceof Weight weight) {
            return weight.atoms();
        }
        throw new IllegalArgumentException("unsupported scoring expression");
    }
}
