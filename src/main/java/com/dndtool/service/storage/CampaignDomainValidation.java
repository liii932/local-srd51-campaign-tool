package com.dndtool.service.storage;

import com.dndtool.service.CampaignDomainEngine;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.HistorySequence;
import com.dndtool.service.storage.CampaignReplay.Source;
import java.util.*;
import static com.dndtool.service.storage.CampaignDomainData.*;
import static com.dndtool.service.storage.CampaignSpaceData.Ref;

/** Pure verification of retained prefixes and results. No live randomness, writes or resumed actions. */
public final class CampaignDomainValidation {
    private CampaignDomainValidation() { }
    // Keep live tails and sealed snapshots separate. Uploaded state is never a checkpoint.
    private static final Deque<CampaignData.Snapshot> recent = new ArrayDeque<>();
    private static final CampaignCheckpointIndex checkpoints = new CampaignCheckpointIndex();

    static State verifiedPrefix(CampaignData.Snapshot snapshot) {
        return verifiedPrefix(new Source(snapshot));
    }

    private static State verifiedPrefix(Source source) {
        List<CampaignData.Snapshot> candidates;
        CampaignData.Snapshot boundary;
        synchronized (CampaignDomainValidation.class) {
            boundary = checkpoints.match(source);
            candidates = List.copyOf(recent);
        }
        // Comparing a previous hot tail to a newly sealed volume can require decompression.
        State best = boundary == null ? null : boundary.domains();
        for (var candidate : candidates) {
            if ((best == null || candidate.history().size() > best.roots().size()) && source.extendsPrefix(candidate))
                best = candidate.domains();
        }
        return best;
    }

    private static synchronized void remember(CampaignData.Snapshot snapshot, CampaignReplay replay) {
        checkpoints.publish(replay.cuts);
        recent.removeIf(old -> old.domains() == snapshot.domains());
        recent.addFirst(snapshot);
        if (recent.size() > 2) recent.removeLast();
    }

    public static List<CampaignDomainEngine.CharacterRecord> records(State state) {
        return state.characters().stream().map(c -> new CampaignDomainEngine.CharacterRecord(c.name(), c.kind(), c.initial(), c.history())).toList();
    }

    static Set<UUID> retainedEventOperations(State state) {
        Set<UUID> existing = new HashSet<>();
        for (var root : HistorySequence.active(state.roots())) {
            existing.add(root.operationId());
            existing.addAll(root.characterOperations());
        }
        for (var character : state.characters()) for (var event : HistorySequence.active(character.history().events()))
            existing.add(event.operationId());
        for (var history : state.combats()) for (var event : HistorySequence.active(history.events())) {
            existing.add(event.operationId());
            existing.addAll(event.characterOperations());
        }
        return CampaignJournal.operations(state.roots(), existing);
    }

    /** Joins recorded ownership to actual histories before a cached or replayed prefix is used. */
    static void validateEventIdentities(State state) {
        Map<UUID, Root> roots = new HashMap<>();
        Map<UUID, Root> characterOwners = new HashMap<>();
        Set<UUID> missingScenes = new HashSet<>(), sceneOperations = new HashSet<>();
        for (Root root : HistorySequence.active(state.roots())) {
            if (roots.putIfAbsent(root.operationId(), root) != null)
                throw CampaignJson.bad("Duplicate campaign root operation");
            if (root.combatId() != null) missingScenes.add(root.operationId());
            for (UUID child : root.characterOperations()) if (characterOwners.putIfAbsent(child, root) != null)
                throw CampaignJson.bad("Character operation belongs to more than one root occurrence");
        }
        for (var history : state.combats()) {
            if (history.current() == null || history.current().combatId() == null)
                throw CampaignJson.bad("Scene history has no identity");
            UUID scene = history.current().combatId();
            for (var event : HistorySequence.active(history.events())) {
                Root root = roots.get(event.operationId());
                if (root == null || !scene.equals(root.combatId()) || !sceneOperations.add(event.operationId()))
                    throw CampaignJson.bad("Scene operation has no unique campaign root");
                if (event.characterOperations().size() != root.characterOperations().size()
                        || !new HashSet<>(event.characterOperations()).equals(new HashSet<>(root.characterOperations())))
                    throw CampaignJson.bad("Scene operation children differ from its campaign root");
                missingScenes.remove(event.operationId());
            }
        }
        if (!missingScenes.isEmpty()) throw CampaignJson.bad("Campaign root has no scene operation");
        for (var character : state.characters()) for (var event : HistorySequence.active(character.history().events())) {
            UUID operation = event.operationId();
            Root owner = characterOwners.remove(operation), root = roots.get(operation);
            // An INITIALIZED or direct character event can carry its own root's ID.
            if (owner == null || (root != null && root != owner) || sceneOperations.contains(operation)
                    || event.command() == null)
                throw CampaignJson.bad("Character operation has no unique campaign root");
            var combat = event.command().combatInput();
            if (owner.combatId() == null ? combat != null : combat == null
                    || !owner.combatId().equals(combat.combatId()) || !owner.operationId().equals(combat.combatOperationId()))
                throw CampaignJson.bad("Combat character operation has a different scene or root");
        }
        if (!characterOwners.isEmpty()) throw CampaignJson.bad("Campaign root has no character operation");
    }

    public static CampaignData.Snapshot validate(CampaignData.Snapshot snapshot) {
        return validate(snapshot, null);
    }

    /** Recovery can supply a fully verified checkpoint from the same operation. */
    static CampaignData.Snapshot validate(CampaignData.Snapshot snapshot, CampaignData.Snapshot verifiedBase) {
        return validate(snapshot, verifiedBase, new CampaignDomainCommands());
    }

    static CampaignData.Snapshot validate(CampaignData.Snapshot snapshot, CampaignData.Snapshot verifiedBase,
            CampaignDomainCommands commands) {
        return validate(snapshot, verifiedBase, commands, new CampaignResultProof(), null);
    }

    static CampaignData.Snapshot validate(CampaignData.Snapshot snapshot, CampaignData.Snapshot verifiedBase,
            CampaignDomainCommands commands, CampaignResultProof proof, CampaignResultProof previous) {
        var replay = session(new Source(snapshot), verifiedBase, commands, proof, previous);
        var checked = replay.run();
        if (!replay.matches(snapshot.domains()))
            throw CampaignJson.bad("Complete facts differ from retained root consequences");
        remember(checked, replay);
        return checked;
    }

    /** Files omit derived projections. Verify their independent digest before publishing a new prefix. */
    static CampaignData.Snapshot restore(String id, String name, Archive archive, boolean legacy,
            CampaignData.Snapshot verifiedBase, CampaignResultProof proof, CampaignResultProof previous) {
        var source = new Source(id, name, archive.material(), archive.volumes(), archive.roots(), !legacy);
        var replay = session(source, verifiedBase, new CampaignDomainCommands(), proof, previous);
        var checked = replay.run();
        String digest = legacy ? proof.legacy(checked.domains()) : proof.finish(checked.domains(), previous);
        if (!archive.resultDigest().equals(digest))
            throw CampaignJson.bad("Complete facts differ from retained root consequences");
        remember(checked, replay);
        return checked;
    }

    @FunctionalInterface
    public interface ProjectionCheck<T, E extends Exception> {
        T verify(State replayed) throws E;
    }

    /** The local copy also has to match every physical projection before a checkpoint is reusable. */
    public static <T, E extends Exception> T restoreLocal(String id, String name, Material material, List<Volume> volumes,
            List<Root> tail, ProjectionCheck<T, E> check) throws E {
        var source = new Source(id, name, material, volumes, tail, true);
        var replay = session(source, null, new CampaignDomainCommands(), new CampaignResultProof(), null);
        var checked = replay.run();
        T verified = check.verify(checked.domains());
        remember(checked, replay);
        return verified;
    }

    private static CampaignReplay session(Source source, CampaignData.Snapshot verifiedBase, CampaignDomainCommands commands,
            CampaignResultProof proof, CampaignResultProof previous) {
        State prefix = verifiedPrefix(source);
        if (verifiedBase != null && (prefix == null || verifiedBase.history().size() > prefix.roots().size())
                && source.extendsPrefix(verifiedBase)) {
            var candidate = validate(verifiedBase, null, commands);
            if (source.extendsPrefix(candidate)) prefix = candidate.domains();
        }
        return new CampaignReplay(source, prefix, commands, proof, previous);
    }

    /** Independent joins verify every current spatial projection, including inactive retained scenes. */
    public static void validateSpace(State state) {
        validateSpatialFacts(state, null);
        CampaignParticipationCommands.validateCurrent(state);
    }

    static void validateSpatialFacts(State state, State verified) {
        Set<UUID> nodes = new HashSet<>(), scenes = new HashSet<>(), subjects = new HashSet<>(), placed = new HashSet<>();
        Set<Ref> clocks = new HashSet<>(), expectedClocks = new HashSet<>();
        for (Node node : state.nodes()) { if (!nodes.add(node.id())) throw CampaignJson.bad("Duplicate world node"); expectedClocks.add(Ref.world(node.id())); }
        for (Node node : state.nodes()) if (new HashSet<>(node.adjacent()).size() != node.adjacent().size()
                || node.adjacent().contains(node.id()) || !nodes.containsAll(node.adjacent())) throw CampaignJson.bad("Invalid world route graph");
        for (var scene : state.space().scenes()) {
            if (!scenes.add(scene.id()) || nodes.contains(scene.id()) || !nodes.contains(scene.nodeId())) throw CampaignJson.bad("Invalid scene anchor or identity");
            expectedClocks.add(Ref.scene(scene.id()));
        }
        for (var clock : state.space().clocks()) if (!clocks.add(clock.space())) throw CampaignJson.bad("Duplicate clock authority");
        if (!clocks.equals(expectedClocks)) throw CampaignJson.bad("Missing or orphan space clock");
        for (var c : state.characters()) if (!subjects.add(c.id())) throw CampaignJson.bad("Duplicate character");
        for (var c : state.manual().characters()) if (!subjects.add(c.id())) throw CampaignJson.bad("Duplicate free card");
        for (var m : state.space().monsters()) if (!subjects.add(m.id())) throw CampaignJson.bad("Duplicate monster");
        for (Position p : state.positions()) {
            if (!placed.add(p.characterId()) || !subjects.contains(p.characterId()) || !clocks.contains(p.space())) throw CampaignJson.bad("Invalid unique placement");
            if (p.grid() != null) {
                var scene = state.space().scene(p.space().id());
                if (scene.mode().equals("CLOSED")) throw CampaignJson.bad("Closed scene retains an occupant");
                CampaignSpaceCommands.checkCell(scene, p.grid());
            }
        }
        CampaignSpaceCommands.uniqueCells(state.positions());
        Ref focus = state.space().focus().space();
        if (focus == null ? !state.positions().isEmpty() : !clocks.contains(focus)
                || focus.kind().equals("SCENE") && state.space().scene(focus.id()).mode().equals("CLOSED")) throw CampaignJson.bad("Invalid campaign focus");
        Set<UUID> actualScenes = new HashSet<>();
        for (var history : state.combats()) {
            var battle = history.current(); UUID id = battle.combatId();
            if (!actualScenes.add(id) || !scenes.contains(id)) throw CampaignJson.bad("Orphan rule scene");
            var scene = state.space().scene(id);
            // The replay engine appends at most one scene event per root. Recheck all old
            // cells on standalone reads or a changed grid. A mode change preserves the grid.
            int start = 0;
            if (verified != null) {
                var prior = verified.space().scenes().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
                if (prior != null && prior.width() == scene.width() && prior.height() == scene.height())
                    start = history.events().size() - (id.equals(state.roots().getLast().combatId()) ? 1 : 0);
            }
            for (int i = start; i < history.events().size(); i++) {
                var event = history.events().get(i);
                var cell = event.command().observationCell();
                if (cell != null) CampaignSpaceCommands.checkCell(scene, cell.position());
                if (event.command().kind() == Schema2CombatState.Kind.SET_SCENE_EXIT)
                    event.command().path().forEach(exit -> CampaignSpaceCommands.checkCell(scene, exit));
            }
            String mode = switch (battle.status()) { case ACTIVE -> "COMBAT"; case EXPLORATION -> "EXPLORATION"; case ENDED -> "CLOSED"; };
            if (!scene.resolution().equals("RULES") || !scene.mode().equals(mode)) throw CampaignJson.bad("Scene and combat mode disagree");
            Set<UUID> expected = new HashSet<>(), actual = new HashSet<>();
            for (Position p : state.positions()) if (p.space().equals(Ref.scene(id))
                    && state.manual().characters().stream().noneMatch(c -> c.id().equals(p.characterId()))) expected.add(p.characterId());
            for (var c : battle.combatants()) {
                Position p = CampaignSpaceCommands.position(state, c.characterId());
                if (!actual.add(c.characterId()) || p == null || !p.space().equals(Ref.scene(id))
                        || !p.grid().equals(c.position()) || p.side() != c.side()) throw CampaignJson.bad("Battle roster differs from unique placements");
            }
            if (!actual.equals(expected)) throw CampaignJson.bad("Rule scene roster is incomplete");
            for (var m : battle.monsters()) {
                var canonical = state.space().monsters().stream().filter(v -> v.id().equals(m.monsterId())).findFirst().orElseThrow(() -> CampaignJson.bad("Unknown battle monster"));
                var actor = battle.combatants().stream().filter(c -> c.characterId().equals(m.monsterId())).findFirst()
                        .orElseThrow(() -> CampaignJson.bad("Missing battle monster posture"));
                if (!canonical.rule().equals(m.monster()) || canonical.hitPoints() != m.hitPoints()
                        || canonical.dead() != m.dead() || canonical.prone() != actor.prone()
                        || !Objects.equals(canonical.stableRecoverySecond(), m.stableRecoverySecond())
                        || !canonical.actions().equals(m.actionUses()) || canonical.disposition() != m.disposition())
                    throw CampaignJson.bad("Monster facts differ from their campaign owner");
            }
        }
        for (var scene : state.space().scenes()) if (scene.resolution().equals("RULES") && !actualScenes.contains(scene.id())) throw CampaignJson.bad("Rule scene lacks process history");
        for (var c : state.characters()) if (c.history().current().health().stable()) {
            Position p = CampaignSpaceCommands.position(state, c.id()); if (p == null) throw CampaignJson.bad("Timed health obligation lacks a time domain");
            var value = c.history().current(); long now = value.rest().minute() * 60 + value.rest().second();
            long due = value.health().stableRecoveryMinute() * 60 + value.health().stableRecoverySecond();
            if (due <= now || Math.addExact(state.space().clock(p.space()).second(), due - now) > CampaignSpaceData.MAX_SECOND) throw CampaignJson.bad("Invalid derived spatial health deadline");
        }
        for (var monster : state.space().monsters()) if (monster.stableRecoverySecond() != null) {
            Position position = CampaignSpaceCommands.position(state, monster.id());
            if (position == null || monster.stableRecoverySecond() <= state.space().clock(position.space()).second())
                throw CampaignJson.bad("Invalid monster recovery deadline in its current space");
        }
    }
}
