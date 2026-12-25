package com.dndtool.service.storage;

import com.dndtool.service.HistorySequence;
import java.util.NavigableMap;
import java.util.TreeMap;

import static com.dndtool.service.storage.CampaignData.Snapshot;

/**
 * A bounded directory for one verified chain. A cut shares immutable history sections and
 * has no open events. Keep the tip and evenly spaced older cuts, thinning as the chain grows.
 * Each replay stages its own directory until the final result and any local rows match.
 */
final class CampaignCheckpointIndex {
    static final int SAMPLES = 64;
    private final NavigableMap<Integer, Snapshot> cuts = new TreeMap<>();

    void add(Snapshot cut) {
        int count = HistorySequence.sections(cut.history()).size();
        cuts.put(count, cut);
        thin(count);
    }

    private void thin(int count) {
        // Powers of two ensure that thinning never needs a previously discarded checkpoint.
        int stride = 1;
        while (count / stride > SAMPLES) stride *= 2;
        if (stride == 1) return;
        int spacing = stride;
        cuts.keySet().removeIf(index -> index != count && index % spacing != 0);
    }

    int size() { return cuts.size(); }

    Snapshot match(CampaignReplay.Source source) {
        if (cuts.isEmpty()) return null;
        int common = source.commonVolumes(cuts.lastEntry().getValue());
        var found = cuts.floorEntry(common);
        return found == null ? null : found.getValue();
    }

    void publish(CampaignCheckpointIndex suffix) {
        if (suffix.cuts.isEmpty()) return;
        int end = suffix.cuts.lastKey();
        if (!cuts.isEmpty()) {
            var incoming = new CampaignReplay.Source(suffix.cuts.lastEntry().getValue());
            int shared = incoming.commonVolumes(cuts.lastEntry().getValue());
            if (shared == end) return; // Visiting an older save cannot discard its later checkpoints.
            cuts.tailMap(shared, false).clear();
        }
        cuts.putAll(suffix.cuts);
        thin(end);
    }
}
