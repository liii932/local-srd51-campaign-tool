package com.dndtool.module.composition;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.dndtool.module.composition.Schema2CompositionKernel.*;

/** Read-only lookups over one fully composed or restored projection. The ordered source
 * rows remain authoritative for encoding. A lookup never grants support for a mechanic. */
public final class Schema2RuleIndex {
    private final Map<RuleIdentity, FinalRule> rules;
    private final Map<Class<?>, List<FinalRule>> enabled;
    private final Map<EntryIdentity, Entry> slots;
    private final Map<RuleIdentity, List<FinalEntry>> owners;

    Schema2RuleIndex(Projection projection) {
        rules = Collections.unmodifiableMap(projection.rules().stream()
                .collect(Collectors.toMap(FinalRule::identity, row -> row)));
        enabled = projection.rules().stream().filter(FinalRule::enabled)
                .collect(Collectors.groupingBy(Object::getClass, Collectors.toUnmodifiableList()));
        var entries = projection.entries().stream().filter(FinalEntry::enabled).toList();
        slots = entries.stream().map(FinalEntry::entry)
                .collect(Collectors.toUnmodifiableMap(Entry::identity, value -> value));
        owners = entries.stream().collect(Collectors.groupingBy(row -> row.entry().identity().rule(),
                Collectors.toUnmodifiableList()));
    }

    /** Includes disabled rows so callers can distinguish them from absent identities. */
    public Map<RuleIdentity, FinalRule> rulesByIdentity() { return rules; }

    /** Enabled rows of a concrete rule type, in the original projection order. */
    public <R extends FinalRule> Stream<R> enabled(Class<R> type) {
        return enabled.getOrDefault(type, List.of()).stream().map(type::cast);
    }

    public Entry enabledEntry(EntryIdentity id) { return slots.get(id); }

    public List<FinalEntry> enabledEntries(RuleIdentity owner) {
        return owners.getOrDefault(owner, List.of());
    }
}
