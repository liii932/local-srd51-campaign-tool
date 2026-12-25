package com.dndtool.service;

import java.util.*;

/**
 * Immutable history with a directory of sealed ranges and a block-based writable tail.
 * Branches share the directory and complete blocks. Local versions never restart at a cut.
 */
public sealed class HistorySequence<E> extends AbstractList<E> implements RandomAccess
        permits Schema2CharacterRuntime.CharacterEvents {
    private static final int BLOCK_SIZE = 128;
    private final List<Section<E>> sections;
    private final int archived;
    private final Object[][] blocks;
    private final int size;

    /** Immutable backing store for a contiguous range. Indexes are absolute, end is exclusive. */
    public interface Section<E> {
        int start();
        int end();
        E get(int index);
    }

    public static <E> List<Section<E>> sections(List<E> events) {
        return events instanceof HistorySequence<E> sequence ? sequence.sections : List.of();
    }

    public static int archivedSize(List<?> events) {
        return events instanceof HistorySequence<?> sequence ? sequence.archived : 0;
    }

    static boolean sameArchive(List<?> left, List<?> right) {
        return sections(left) == sections(right);
    }

    public static <E> List<E> active(List<E> events) {
        int start = archivedSize(events);
        return start == 0 ? events : events.subList(start, events.size());
    }

    public static <E> List<E> seal(List<E> events, Section<E> section) {
        if (section.start() != archivedSize(events) || section.end() != events.size() || section.end() <= section.start())
            throw new IllegalArgumentException("History section must cover the entire nonempty tail");
        var directory = new ArrayList<>(sections(events));
        directory.add(section);
        return new HistorySequence<>(directory);
    }

    private HistorySequence(List<Section<E>> directory) {
        sections = List.copyOf(directory);
        archived = size = sections.getLast().end();
        blocks = new Object[0][];
    }

    public static <E> List<E> snapshot(List<E> source) {
        return source instanceof HistorySequence<?> ? source : List.copyOf(source);
    }

    public static <E> List<E> append(List<E> prefix, E next) {
        return new HistorySequence<>(prefix, next);
    }

    HistorySequence(List<E> prefix, E next) {
        size = Math.addExact(prefix.size(), 1);
        sections = sections(prefix);
        archived = archivedSize(prefix);
        int last = (prefix.size() - archived) / BLOCK_SIZE;
        int offset = (prefix.size() - archived) % BLOCK_SIZE;
        if (prefix instanceof HistorySequence<?> prior) {
            blocks = Arrays.copyOf(prior.blocks, last + 1);
            blocks[last] = offset == 0 ? new Object[1] : Arrays.copyOf(prior.blocks[last], offset + 1);
        } else {
            // Only the first append to an externally constructed history needs a full copy.
            blocks = new Object[last + 1][];
            for (int i = 0; i <= last; i++) blocks[i] = new Object[i == last ? offset + 1 : BLOCK_SIZE];
            int i = 0;
            for (E event : prefix) {
                blocks[i / BLOCK_SIZE][i % BLOCK_SIZE] = Objects.requireNonNull(event);
                i++;
            }
            if (i != size - 1) throw new ConcurrentModificationException();
        }
        blocks[last][offset] = Objects.requireNonNull(next);
    }

    @Override public final int size() { return size; }

    public static <E> Section<E> section(List<E> events, int index) {
        if (index >= archivedSize(events)) return null;
        var directory = sections(events);
        int low = 0, high = directory.size() - 1;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (directory.get(mid).end() <= index) low = mid + 1;
            else high = mid;
        }
        return directory.get(low);
    }

    @Override @SuppressWarnings("unchecked") public final E get(int index) {
        Objects.checkIndex(index, size);
        if (index < archived) return section(this, index).get(index);
        int offset = index - archived;
        return (E) blocks[offset / BLOCK_SIZE][offset % BLOCK_SIZE];
    }

    public static boolean startsWith(List<?> events, List<?> prefix) {
        if (events.size() < prefix.size()) return false;
        for (int i = commonPrefix(events, prefix); i < prefix.size(); i++)
            if (!Objects.equals(events.get(i), prefix.get(i))) return false;
        return true;
    }

    @Override public final boolean equals(Object other) {
        return other == this || other instanceof List<?> list && size == list.size() && startsWith(this, list);
    }

    /** Equality of operation IDs or final states cannot certify an event prefix. */
    static int commonPrefix(List<?> events, List<?> prefix) {
        int length = Math.min(events.size(), prefix.size());
        if (events == prefix) return length;
        int i = 0;
        if (events instanceof HistorySequence<?> current && prefix instanceof HistorySequence<?> prior) {
            if (current.sections == prior.sections) i = current.archived;
            else {
                int n = Math.min(current.sections.size(), prior.sections.size());
                for (int k = 0; k < n && current.sections.get(k) == prior.sections.get(k); k++)
                    i = current.sections.get(k).end();
            }
            if (i == current.archived && i == prior.archived) {
                int block = 0;
                while (i + BLOCK_SIZE <= length && current.blocks[block] == prior.blocks[block]) {
                    i += BLOCK_SIZE;
                    block++;
                }
            }
        }
        while (i < length && events.get(i) == prefix.get(i)) i++;
        return i;
    }
}
