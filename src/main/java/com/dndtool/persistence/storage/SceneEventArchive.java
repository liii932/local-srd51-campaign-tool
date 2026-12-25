package com.dndtool.persistence.storage;

import com.dndtool.service.HistorySequence;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatHistory.Event;
import com.dndtool.service.Schema2CombatState.Status;
import com.dndtool.service.storage.CampaignJson;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.function.Function;

/**
 * A sealed segment holds whole canonical event documents, separated by LF. Canonical JSON
 * never contains an unescaped LF. Decoding still applies the strict limits to each document.
 * A large individual document occupies its own segment without a second encoding envelope.
 */
final class SceneEventArchive {
    static final int PAGE_EVENTS = 256;
    static final int PAGE_BYTES = 1024 * 1024;

    record Block(List<Event> events, long rows, byte[] bytes) {
        boolean matches(List<Event> source, int start) {
            if (start + events.size() > source.size()) return false;
            for (int i = 0; i < events.size(); i++)
                if (events.get(i) != source.get(start + i)) return false;
            return true;
        }
    }

    record Layout(List<Block> archive, List<Event> live) { }

    static Layout split(Schema2CombatHistory.History history, Map<Event, Block> prior,
            Function<Event, byte[]> encode) {
        var events = HistorySequence.active(history.events());
        List<Block> sealed = new ArrayList<>();
        int start = 0;
        while (start < events.size()) {
            Block block = prior.get(events.get(start));
            if (block != null && block.matches(events, start)) {
                sealed.add(block);
                start += block.events().size();
                continue;
            }
            int end = start;
            long rows = 0;
            int length = 0;
            var documents = new ArrayList<byte[]>();
            while (end < events.size() && end - start < PAGE_EVENTS) {
                Event event = events.get(end);
                long cost = Schema2CombatHistory.eventFactCount(event);
                byte[] bytes = encode.apply(event);
                if (cost > Schema2CombatHistory.MAX_SEGMENT_ROWS || bytes.length > CampaignJson.MAX_BYTES)
                    throw CampaignJson.bad("Scene event exceeds segment capacity");
                if (end > start && (rows + cost > Schema2CombatHistory.MAX_SEGMENT_ROWS
                        || length + 1 + bytes.length > PAGE_BYTES)) break;
                rows += cost;
                length += (end == start ? 0 : 1) + bytes.length;
                documents.add(bytes);
                end++;
            }
            if (end == events.size() && history.current().status() != Status.ENDED
                    && end - start < PAGE_EVENTS && length < PAGE_BYTES && rows < Schema2CombatHistory.MAX_SEGMENT_ROWS)
                break;
            var data = new ByteArrayOutputStream(length);
            for (var bytes : documents) {
                if (data.size() != 0) data.write('\n');
                data.writeBytes(bytes);
            }
            sealed.add(new Block(List.copyOf(events.subList(start, end)), rows, data.toByteArray()));
            start = end;
        }
        return new Layout(List.copyOf(sealed), events.subList(start, events.size()));
    }

    private SceneEventArchive() { }
}
