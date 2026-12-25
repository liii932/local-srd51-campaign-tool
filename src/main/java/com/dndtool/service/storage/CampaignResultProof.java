package com.dndtool.service.storage;

import com.dndtool.service.HistorySequence;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonPrimitive;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.dndtool.service.storage.CampaignDomainData.*;

/** Binds all derived facts without embedding the historical state of every combatant in the file. */
final class CampaignResultProof {
    private record Stamp(String digest, byte[] delta) { }
    private final CampaignDomainCodec.EventEncoder encoder = new CampaignDomainCodec.EventEncoder();
    private final Map<Object, Stamp> events = new IdentityHashMap<>();
    private final Map<Root, byte[]> inputs = new IdentityHashMap<>();
    private CampaignReplayBudget usage = CampaignReplayBudget.EMPTY;
    private long windowBytes, inputBytes;
    private int projectionBytes;
    private State state;
    private String digest;

    // Charge newly produced events during untrusted replay, before expanding the next request.
    void account(State before, State after) {
        if (before != state) throw new IllegalStateException("Replay measurement lost its predecessor");
        long prior = windowBytes;
        projectionBytes = 0;
        digest = null;
        for (int i = 0; i < after.characters().size(); i++) {
            var character = after.characters().get(i);
            if (i < before.characters().size() && before.characters().get(i) == character) continue;
            // Replay.advance only appends. A single root can add several children for one actor,
            // and inserting a new actor can change the sort position of every other character.
            for (var event : HistorySequence.active(character.history().events()).reversed()) {
                if (events.containsKey(event)) break;
                charge(event, null);
            }
        }
        var scene = after.roots().getLast().combatId();
        if (scene != null) for (var history : after.combats()) {
            if (history.current().combatId().equals(scene)) charge(history.events().getLast(), null);
        }
        input(after.roots().getLast(), windowBytes - prior, null);
        state = after;
    }

    void seed(State prefix, CampaignResultProof previous) {
        if (state == prefix) return;
        restart(prefix);
        if (previous != null && previous.state == prefix) {
            usage = previous.usage;
            inputs.putAll(previous.inputs);
            events.putAll(previous.events);
            inputBytes = previous.inputBytes;
            windowBytes = previous.windowBytes;
            projectionBytes = previous.projectionBytes;
            digest = previous.digest;
            return;
        }
        // A snapshot lists events by owner. Rejoin just the open tail by operation so each
        // command gets one allowance, including when it produced several children for one actor.
        Map<UUID, Integer> deltas = new HashMap<>();
        for (var character : prefix.characters())
            for (var event : HistorySequence.active(character.history().events()))
                deltas.put(event.operationId(), charge(event, previous).delta().length);
        for (var history : prefix.combats())
            for (var event : HistorySequence.active(history.events()))
                deltas.put(event.operationId(), charge(event, previous).delta().length);
        for (var root : HistorySequence.active(prefix.roots())) {
            long bytes = root.combatId() == null ? 0 : delta(deltas, root.operationId());
            for (var child : root.characterOperations()) bytes += delta(deltas, child);
            input(root, bytes, previous);
        }
        if (!deltas.isEmpty()) throw CampaignJson.bad("Unowned event delta");
    }

    private static int delta(Map<UUID, Integer> deltas, UUID id) {
        var length = deltas.remove(id);
        if (length == null) throw CampaignJson.bad("Missing event delta");
        return length;
    }

    private void input(Root root, long eventBytes, CampaignResultProof previous) {
        byte[] bytes = previous == null ? null : previous.inputs.get(root);
        if (bytes == null) bytes = CampaignDomainCodec.encode(root);
        inputs.put(root, bytes);
        inputBytes += bytes.length + 1;
        usage = usage.append(bytes.length + 1L, eventBytes);
    }

    boolean full() {
        return CampaignVolumes.full(inputs.size(), inputBytes);
    }

    /** Handoff commands extend this exact candidate privately, one complete root at a time. */
    CampaignResultProof continuation(State next) {
        var result = new CampaignResultProof();
        result.seed(state, this);
        result.account(state, next);
        return result;
    }

    void restart(State sealed) {
        state = sealed;
        digest = null;
        encoder.clear();
        events.clear();
        inputs.clear();
        windowBytes = inputBytes = projectionBytes = 0;
        usage = CampaignJournal.usage(sealed);
    }

    private Stamp charge(Object event, CampaignResultProof previous) {
        var stamp = events.get(event);
        if (stamp != null) return stamp;
        if (previous != null) stamp = previous.events.get(event);
        if (stamp == null) {
            // The digest still covers every field of the full logical event, including resolved references.
            String digest = CampaignJson.digest("DND-CAMPAIGN-EVENT", encoder.encode(event));
            stamp = new Stamp(digest, CampaignEventDocument.encode(event));
        }
        windowBytes += stamp.delta().length;
        CampaignReplayBudget.requireWindow(windowBytes);
        events.put(event, stamp);
        return stamp;
    }

    String finish(State checked, CampaignResultProof previous) {
        seed(checked, previous);
        if (digest != null) return digest;
        byte[] projection = projection(checked, false);
        projectionBytes = projection.length;
        CampaignReplayBudget.requireWindow(activeBytes());
        String result = CampaignJson.digest("DND-CAMPAIGN-RESULT", projection);
        String prior = CampaignJournal.checkpoint(checked);
        digest = prior == null ? result : CampaignJson.digest("DND-CAMPAIGN-RESULT-TAIL",
                CampaignDomainCodec.encode(List.of(prior, result)));
        encoder.clear();
        return digest;
    }

    /** The format 4 reader must still check its original, unsegmented result projection. */
    String legacy(State checked) {
        byte[] projection = projection(checked, true);
        if (usage.eventBytes() + projection.length > CampaignReplayBudget.MAX_WINDOW)
            throw CampaignJson.bad("Legacy replay exceeds budget");
        return CampaignJson.digest("DND-CAMPAIGN-RESULT", projection);
    }

    private byte[] projection(State checked, boolean legacy) {
        Map<Object, JsonElement> substituted = new IdentityHashMap<>();
        substituted.put(checked.material(), JsonNull.INSTANCE);
        substituted.put(checked.roots(), new JsonArray());
        for (var card : checked.characters()) signatures(substituted, card.history().events(), legacy);
        for (var battle : checked.combats()) signatures(substituted, battle.events(), legacy);
        return CampaignJson.canonical(CampaignDomainCodec.toJson(checked, substituted::get));
    }

    private void signatures(Map<Object, JsonElement> substituted, List<?> history, boolean legacy) {
        var array = new JsonArray();
        if (legacy) for (int i = 0; i < HistorySequence.archivedSize(history); i++)
            array.add(CampaignJournal.index(history, i).digest());
        for (var event : HistorySequence.active(history)) array.add(new JsonPrimitive(eventDigest(event)));
        substituted.put(history, array);
    }

    String eventDigest(Object event) { return events.get(event).digest(); }
    byte[] rootDocument(Root root) { return inputs.get(root); }
    byte[] eventDocument(Object event) { return events.get(event).delta(); }
    String digest() { return java.util.Objects.requireNonNull(digest); }
    CampaignReplayBudget usage() { return usage; }
    long replayBytes() { return usage.inputBytes(); }
    long activeBytes() { return windowBytes + projectionBytes; }
    long expandedBytes() { return usage.eventBytes() + projectionBytes; }
}
