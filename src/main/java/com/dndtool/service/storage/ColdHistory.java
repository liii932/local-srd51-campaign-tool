package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatHistory;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.function.Supplier;

/**
 * A bounded, process-local read cache. Each page starts at an immutable predecessor, then
 * uses the same event deltas and adjacent character references as the SQLite projection.
 * Pages never enter a save or depend on the original upload still existing.
 */
final class ColdHistory {
    private static final int MAX_PAGES = 8;
    private static final int PAGE_EVENTS = 32;
    private static final int PAGE_BYTES = 1 << 20;
    private final Map<Object, List<?>> pages = new LinkedHashMap<>(MAX_PAGES, .75f, true);
    private long loads;

    @SuppressWarnings("unchecked")
    synchronized <E> List<E> read(Object key, Supplier<List<E>> fetch) {
        // Each private key has exactly one element type for its entire lifetime.
        var found = pages.get(key);
        if (found != null) return (List<E>) found;
        var values = fetch.get();
        loads++;
        if (pages.size() == MAX_PAGES) pages.remove(pages.keySet().iterator().next());
        pages.put(key, values);
        return values;
    }

    synchronized long loads() { return loads; }

    /** Only the requested page and its referenced character versions need to be decoded. */
    static final class Page<E> {
        final int start;
        private final Class<E> type;
        private final Object predecessor;
        private final Map<UUID, Schema2CharacterRuntime.History> characters;
        private final int[] offsets;
        private final byte[] packed;

        private Page(int start, Class<E> type, E first, Map<UUID, Schema2CharacterRuntime.History> characters,
                int[] offsets, byte[] packed) {
            this.start = start;
            this.type = type;
            this.predecessor = first instanceof Schema2CharacterRuntime.Event event
                    ? event.before() : ((Schema2CombatHistory.Event) first).before();
            this.characters = characters;
            this.offsets = offsets;
            this.packed = packed;
        }

        static <E> List<Page<E>> pack(int start, List<E> tail, Class<E> type, CampaignResultProof proof,
                Map<UUID, Schema2CharacterRuntime.History> characters) {
            var pages = new ArrayList<Page<E>>();
            int index = 0;
            while (index < tail.size()) {
                var raw = new ByteArrayOutputStream();
                int[] offsets = new int[PAGE_EVENTS + 1];
                int first = index;
                while (index < tail.size() && index - first < PAGE_EVENTS) {
                    byte[] bytes = proof.eventDocument(tail.get(index));
                    if (index > first && raw.size() + bytes.length > PAGE_BYTES) break;
                    raw.writeBytes(bytes);
                    offsets[++index - first] = raw.size();
                }
                pages.add(new Page<>(start + first, type, tail.get(first), characters,
                        Arrays.copyOf(offsets, index - first + 1), CampaignVolumes.compress(raw.toByteArray())));
            }
            return List.copyOf(pages);
        }

        E get(ColdHistory cache, int index) {
            return cache.read(this, this::decode).get(index - start);
        }

        private List<E> decode() {
            byte[] bytes = CampaignVolumes.expand(packed, offsets[offsets.length - 1]);
            var events = new ArrayList<E>(offsets.length - 1);
            Object previous = predecessor;
            for (int i = 1; i < offsets.length; i++) {
                E next = CampaignEventDocument.decode(Arrays.copyOfRange(bytes, offsets[i - 1], offsets[i]),
                        type, previous, characters);
                events.add(next);
                previous = next instanceof Schema2CharacterRuntime.Event event
                        ? event.after() : ((Schema2CombatHistory.Event) next).after();
            }
            return List.copyOf(events);
        }
    }
}
