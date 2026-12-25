package com.dndtool.service;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HistorySequenceTest {
    private record Range(int start, List<String> values, List<Integer> reads)
            implements HistorySequence.Section<String> {
        public int end() { return start + values.size(); }
        public String get(int index) {
            reads.add(index);
            return values.get(index - start);
        }
    }

    @Test void cutsRequireAContiguousTailAndSharedArchivesStayColdAcrossForks() {
        var reads = new ArrayList<Integer>();
        var facts = List.of("first", "second");
        var first = HistorySequence.seal(facts, new Range(0, facts, reads));
        var tail = HistorySequence.append(first, "third");
        assertThrows(IllegalArgumentException.class, () -> HistorySequence.seal(first, new Range(2, List.of(), reads)));
        assertThrows(IllegalArgumentException.class, () -> HistorySequence.seal(tail, new Range(1, facts, reads)));
        assertThrows(IllegalArgumentException.class, () -> HistorySequence.seal(tail, new Range(2, facts, reads)));
        var second = HistorySequence.seal(tail, new Range(2, List.of("third"), reads));
        var left = HistorySequence.append(second, "left");
        var right = HistorySequence.append(second, "right");
        assertEquals(3, HistorySequence.archivedSize(left));
        assertEquals(List.of("right"), HistorySequence.active(right));
        assertEquals(3, HistorySequence.commonPrefix(left, right));
        assertTrue(HistorySequence.startsWith(left, first));
        assertFalse(HistorySequence.startsWith(right, left));
        assertTrue(reads.isEmpty());
        assertEquals("second", left.get(1));
        assertEquals("third", left.get(2));
        assertEquals(List.of(1, 2), reads);
        assertEquals(List.of("first", "second", "third", "left"), left);
        assertThrows(UnsupportedOperationException.class, () -> HistorySequence.sections(left).clear());
        assertThrows(UnsupportedOperationException.class, () -> HistorySequence.active(right).clear());
    }

    @Test void appendsAndForksKeepExactEventIdentityAcrossBlocks() {
        var mutable = new ArrayList<String>();
        for (int i = 0; i < 256; i++) mutable.add("event" + i);
        var prefix = HistorySequence.snapshot(mutable);
        var left = HistorySequence.append(mutable, "left");
        var right = HistorySequence.append(left.subList(0, 256), "right");
        mutable.clear();
        assertEquals(prefix, left.subList(0, 256));
        assertEquals(256, HistorySequence.commonPrefix(left, right));
        assertEquals(256, HistorySequence.commonPrefix(prefix, left));
        assertEquals(256, HistorySequence.commonPrefix(left, prefix));
        assertEquals("left", left.getLast());
        assertEquals("right", right.getLast());
        var equal = new ArrayList<>(left);
        equal.set(24, new String(equal.get(24)));
        assertEquals(left, equal);
        assertEquals(24, HistorySequence.commonPrefix(left, equal));
        assertThrows(UnsupportedOperationException.class, () -> left.set(0, "edited"));
        assertThrows(UnsupportedOperationException.class, () -> left.subList(128, 130).clear());
        assertThrows(NullPointerException.class, () -> HistorySequence.append(left, null));
    }

    @Test void onlyIdenticalObjectsCertifyThePrefixOfASiblingBranch() {
        List<Object> sequence = List.of();
        for (int n = 0; n < 514; n++) {
            var prior = sequence;
            var next = new Object();
            sequence = HistorySequence.append(prior, next);
            var other = HistorySequence.append(prior, new Object());
            assertEquals(n, HistorySequence.commonPrefix(other, sequence));
            assertEquals(n, HistorySequence.commonPrefix(sequence, prior));
            assertSame(next, sequence.get(n));
            assertEquals(n, prior.size());
            assertSame(sequence, HistorySequence.snapshot(sequence));
        }
    }
}
