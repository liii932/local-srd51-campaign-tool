package com.dndtool.service.storage;

import com.dndtool.service.HistorySequence;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.dndtool.service.storage.CampaignData.Snapshot;
import static com.dndtool.service.storage.CampaignDomainData.*;
import static com.dndtool.service.storage.CampaignJson.bad;

/** One private replay session. A failed suffix must not publish intermediate checkpoints. */
final class CampaignReplay {
    static final class Source {
        private final String campaignId, name;
        private final Material material;
        private final List<Volume> volumes;
        private final List<Root> tail;
        private final boolean requireCuts;
        private Volume opened;
        private List<Root> rows;

        Source(Snapshot snapshot) {
            this(snapshot.campaignId(), snapshot.name(), snapshot.domains().material(),
                    CampaignJournal.volumes(snapshot.history()), HistorySequence.active(snapshot.history()), false);
        }

        // Persisted histories must already contain every completed cut. Only a live snapshot
        // can reach a cut during validation of its latest command.
        Source(String campaignId, String name, Material material, List<Volume> volumes, List<Root> tail) {
            this(campaignId, name, material, volumes, tail, true);
        }

        private Source(String campaignId, String name, Material material, List<Volume> volumes, List<Root> tail,
                boolean requireCuts) {
            this.campaignId = CampaignJson.uuid(campaignId);
            this.name = CampaignJson.name(name);
            this.material = material;
            this.volumes = List.copyOf(volumes);
            this.tail = HistorySequence.snapshot(tail);
            this.requireCuts = requireCuts;
            if (requireCuts) CampaignVolumes.checkManifest(volumes, tail.size());
            if (tail.size() > CampaignVolumes.MAX_ROOTS - (volumes.isEmpty() ? 0 : volumes.getLast().last()))
                throw bad("Campaign root capacity exceeded");
        }

        // Count identical, complete volume documents. A claimed digest alone never certifies a match.
        int commonVolumes(Snapshot prefix) {
            if (!campaignId.equals(prefix.campaignId()) || !name.equals(prefix.name())
                    || !material.equals(prefix.domains().material())) return -1;
            var sealed = CampaignJournal.volumes(prefix.history());
            int count = 0;
            while (count < sealed.size() && count < volumes.size()
                    && sealed.get(count).equals(volumes.get(count))) count++;
            return count;
        }

        boolean extendsPrefix(Snapshot prefix) {
            int count = commonVolumes(prefix);
            if (count < 0) return false;
            if (count != HistorySequence.sections(prefix.history()).size()) return false;
            var active = HistorySequence.active(prefix.history());
            if (active.isEmpty()) return true;
            if (count == volumes.size()) return HistorySequence.startsWith(tail, active);
            // The old open tail has since been sealed. At least one new root must remain to
            // trigger and verify that cut, including its actual framing, digest and result.
            Volume next = volumes.get(count);
            return prefix.history().size() < next.last() && HistorySequence.startsWith(open(next), active);
        }

        private List<Root> open(Volume volume) {
            if (opened != volume) {
                rows = CampaignVolumes.open(volume);
                opened = volume;
            }
            return rows;
        }

        Snapshot snapshot(State state) { return new Snapshot(campaignId, name, state); }
    }

    final CampaignCheckpointIndex cuts = new CampaignCheckpointIndex();
    final Source source;
    final CampaignResultProof proof;
    private final CampaignDomainCommands.Replay commands;
    private State current;
    private State beforeFinalCut;

    CampaignReplay(Source source, State prefix, CampaignDomainCommands executor, CampaignResultProof proof,
            CampaignResultProof previous) {
        this.source = source;
        this.proof = proof;
        if (prefix == null) {
            prefix = State.initial(source.material.restore().projection());
            if (!source.material.equals(prefix.material())) throw bad("Restored material differs");
            CampaignDomainValidation.validateSpace(prefix);
        }
        current = prefix;
        proof.seed(current, previous);
        int length = source.tail.size() + (source.volumes.isEmpty() ? 0 : source.volumes.getLast().last());
        commands = length == current.roots().size() ? null : executor.new Replay(source.snapshot(current));
    }

    Snapshot run() {
        if (commands == null) {
            proof.finish(current, null);
            return source.snapshot(current);
        }
        int sealed = HistorySequence.sections(current.roots()).size();
        for (int i = sealed; i < source.volumes.size(); i++) {
            Volume expected = source.volumes.get(i);
            var roots = source.open(expected);
            int matched = HistorySequence.active(current.roots()).size();
            for (int j = matched; j < roots.size(); j++) advance(roots.get(j), expected);
            if (HistorySequence.archivedSize(current.roots()) != expected.last())
                throw bad("Missing history checkpoint");
        }
        int offset = HistorySequence.active(current.roots()).size();
        for (Root root : source.tail.subList(offset, source.tail.size())) advance(root, null);
        checkState();
        proof.finish(current, null);
        return source.snapshot(current);
    }

    boolean matches(State candidate) {
        // Compare a just-executed candidate to the same full replay before dropping the hot rows.
        // Reading the newly encoded pages back here would undo lazy loading at every cut.
        return (beforeFinalCut != null ? beforeFinalCut : current).equals(candidate);
    }

    private void advance(Root root, Volume expected) {
        if (root.sequence() != current.roots().size() + 1L) throw bad("Non-contiguous root history");
        var input = CampaignJson.read(root.space().request().getBytes(StandardCharsets.UTF_8));
        ArrayDeque<CampaignSpaceData.Die> original = new ArrayDeque<>(root.rolls());
        try {
            State after = commands.advance(root, input, sides -> {
                var die = original.pollFirst();
                if (die == null || die.sides() != sides) throw bad("Retained root dice do not match this stage");
                return die.value();
            });
            if (!original.isEmpty()) throw bad("Unused retained root dice");
            proof.account(current, after);
            CampaignDomainValidation.validateSpatialFacts(after, current);
            current = after;
            if (!proof.full()) return;
            if (expected == null && source.requireCuts) throw bad("Unsealed complete history volume");
            checkState();
            if (expected == null && root == source.tail.getLast()) beforeFinalCut = current;
            current = CampaignJournal.seal(source.campaignId, source.name, current, proof, expected);
            proof.restart(current);
            var cut = source.snapshot(current);
            commands.checkpoint(cut);
            cuts.add(cut);
        } catch (StorageException | IllegalArgumentException | ArithmeticException invalid) {
            if (invalid instanceof StorageException failure && failure.code().equals("REPLAY_CAPACITY")) throw failure;
            throw new StorageException("INVALID_FILE", "Retained campaign root is invalid", invalid);
        }
    }

    private void checkState() {
        if (current.characters().size() > 16 || current.combats().size() > 128
                || current.nodes().size() > 10000 || current.items().size() > 10000 || current.space().monsters().size() > 1024)
            throw bad("Campaign domain capacity exceeded");
        CampaignDomainValidation.validateEventIdentities(current);
    }
}
