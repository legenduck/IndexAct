package org.indexact.state;

import java.util.List;
import java.util.Objects;
import org.indexact.execution.RankedState;
import org.indexact.execution.SetState;
import org.indexact.execution.StateValue;

/** Immutable logical state with an evictable, deterministically recomputable physical value. */
public final class StateRecord {
    @FunctionalInterface
    public interface Recipe {
        StateValue compute() throws Exception;
    }

    @FunctionalInterface
    public interface Computer { StateValue compute(StateRecord record) throws Exception; }

    private final String identity;
    private final StateMetadata legacyMetadata;
    private final CanonicalLineageNode lineage;
    private final String snapshotId;
    private final long internalOrdinal;
    private final long handleOrdinal;
    private final long cardinality;
    private final boolean ranked;
    private final long creationSequence;
    private final StateRecord firstDependency;
    private final Object dependencyTail;
    private final Object recipe;
    private volatile StateValue physicalValue;

    public StateRecord(
            String internalStateId,
            StateMetadata metadata,
            StateValue physicalValue,
            long creationSequence,
            List<StateRecord> dependencies,
            Recipe recipe) {
        this.identity = Objects.requireNonNull(internalStateId, "internalStateId");
        this.legacyMetadata = Objects.requireNonNull(metadata, "metadata");
        this.lineage = null;
        this.snapshotId = metadata.snapshotId();
        this.internalOrdinal = -1;
        this.handleOrdinal = parseHandle(metadata.handle());
        this.cardinality = metadata.cardinality();
        this.ranked = metadata.stateType().equals("ranked");
        this.physicalValue = requireMatching(physicalValue);
        this.creationSequence = creationSequence;
        List<StateRecord> checked = List.copyOf(dependencies);
        this.firstDependency = checked.isEmpty() ? null : checked.getFirst();
        this.dependencyTail = checked.size() < 2 ? null : checked.size() == 2 ? checked.get(1) : checked;
        this.recipe = Objects.requireNonNull(recipe, "recipe");
    }

    public StateRecord(String sessionId, long internalOrdinal, long handleOrdinal, long creationSequence,
            CanonicalLineageNode lineage, StateValue physicalValue, List<StateRecord> dependencies, Recipe recipe) {
        this(sessionId, internalOrdinal, handleOrdinal, creationSequence, lineage, physicalValue, dependencies, (Object) recipe);
    }

    public StateRecord(String sessionId, long internalOrdinal, long handleOrdinal, long creationSequence,
            CanonicalLineageNode lineage, StateValue physicalValue, List<StateRecord> dependencies, Computer computer) {
        this(sessionId, internalOrdinal, handleOrdinal, creationSequence, lineage, physicalValue, dependencies, (Object) computer);
    }

    private StateRecord(String sessionId, long internalOrdinal, long handleOrdinal, long creationSequence,
            CanonicalLineageNode lineage, StateValue physicalValue, List<StateRecord> dependencies, Object recipe) {
        this.identity = Objects.requireNonNull(sessionId, "sessionId");
        this.legacyMetadata = null;
        this.lineage = Objects.requireNonNull(lineage, "lineage");
        this.snapshotId = physicalValue.snapshotId();
        this.internalOrdinal = internalOrdinal;
        this.handleOrdinal = handleOrdinal;
        this.creationSequence = creationSequence;
        this.cardinality = physicalValue.cardinality();
        this.ranked = physicalValue instanceof RankedState;
        List<StateRecord> checked = List.copyOf(dependencies);
        this.firstDependency = checked.isEmpty() ? null : checked.getFirst();
        this.dependencyTail = checked.size() < 2 ? null : checked.size() == 2 ? checked.get(1) : checked;
        this.recipe = Objects.requireNonNull(recipe, "recipe");
        this.physicalValue = requireMatching(physicalValue);
    }

    public String internalStateId() {
        return internalOrdinal < 0 ? identity : "istate-" + identity.substring(5) + "-" + internalOrdinal;
    }
    public String handle() {
        return legacyMetadata != null ? legacyMetadata.handle()
                : handleOrdinal == 0 ? "CORPUS" : (ranked ? "r" : "s") + handleOrdinal;
    }
    public long handleOrdinal() { return handleOrdinal; }
    public String stateType() { return ranked ? "ranked" : "set"; }
    public long cardinality() { return cardinality; }
    public String snapshotId() { return snapshotId; }
    public String lineageId() { return lineage == null ? legacyMetadata.lineageId() : lineage.id(); }
    public CanonicalLineageNode lineageNode() { return lineage; }
    public boolean matchesHandle(String key) {
        if (legacyMetadata != null) return legacyMetadata.handle().equals(key);
        return handleOrdinal == 0 ? "CORPUS".equals(key)
                : key != null && key.length() > 1 && key.charAt(0) == (ranked ? 'r' : 's')
                        && parseHandle(key) == handleOrdinal;
    }
    static long parseHandle(String key) {
        if ("CORPUS".equals(key)) return 0;
        if (key == null || key.length() < 2 || key.length() > 17
                || (key.charAt(0) != 's' && key.charAt(0) != 'r') || key.charAt(1) == '0') return -1;
        long ordinal = 0;
        for (int i = 1; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < '0' || c > '9') return -1;
            ordinal = ordinal * 10 + c - '0';
        }
        return ordinal;
    }
    public StateMetadata metadata() {
        return legacyMetadata != null ? legacyMetadata
                : new StateMetadata(handle(), stateType(), snapshotId, cardinality, lineage.id(), lineage.op());
    }
    public long creationSequence() { return creationSequence; }
    @SuppressWarnings("unchecked")
    public List<StateRecord> dependencies() {
        if (firstDependency == null) return List.of();
        if (dependencyTail == null) return List.of(firstDependency);
        if (dependencyTail instanceof StateRecord second) return List.of(firstDependency, second);
        return (List<StateRecord>) dependencyTail;
    }
    public List<String> dependencyInternalIds() {
        return dependencies().stream().map(StateRecord::internalStateId).toList();
    }

    public StateValue value() throws Exception {
        StateValue current = physicalValue;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            current = physicalValue;
            if (current == null) {
                current = requireMatching(recipe instanceof Computer computer
                        ? computer.compute(this) : ((Recipe) recipe).compute());
                physicalValue = current;
            }
            return current;
        }
    }

    public boolean physicalResident() {
        return physicalValue != null;
    }

    /** Logical identity and handle lifetime are unaffected by physical eviction. */
    public synchronized void evictPhysical() {
        physicalValue = null;
    }

    private StateValue requireMatching(StateValue value) {
        Objects.requireNonNull(value, "physicalValue");
        boolean expectedSet = !ranked;
        if (!snapshotId.equals(value.snapshotId())
                || cardinality != value.cardinality()
                || expectedSet && !(value instanceof SetState)
                || !expectedSet && !(value instanceof RankedState)) {
            throw new IllegalStateException("recomputed physical state violates immutable metadata");
        }
        return value;
    }
}
