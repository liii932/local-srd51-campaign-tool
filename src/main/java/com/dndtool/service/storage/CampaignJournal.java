package com.dndtool.service.storage;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.service.HistoryCheckpoints;
import com.dndtool.service.HistorySequence;
import com.dndtool.service.Schema2InitialCharacterPlanService.InitialPlan;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatState.Kind;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.dndtool.service.HistorySequence.*;
import static com.dndtool.service.storage.CampaignDomainData.*;

/**
 * Storage for verified history. Keep only indexes, the next command's boundary facts and
 * independently readable pages. All public domain lists still use absolute version numbers.
 */
public final class CampaignJournal {
    private CampaignJournal() { }

    public record Header(long sequence, long revision, UUID operationId, String kind, UUID subjectId,
            String intent, List<UUID> characterOperations, UUID combatId, CampaignParticipationData.Actor actor,
            boolean transfer, List<UUID> positions, List<UUID> monsters) {
        private Header(Root root) {
            this(root.sequence(), root.revision(), root.operationId(), root.kind(), root.subjectId(), root.intent(),
                    root.characterOperations(), root.combatId(), root.actor(), transfer(root.space()),
                    changed(root.space().beforePositions(), root.space().afterPositions(), Position::characterId),
                    changed(root.space().before().monsters(), root.space().after().monsters(), CampaignSpaceData.Monster::id));
        }

        private static <T> List<UUID> changed(List<T> before, List<T> after, Function<T, UUID> key) {
            if (before.isEmpty() && after.isEmpty()) return List.of();
            return Stream.concat(before.stream(), after.stream()).map(key).distinct().toList();
        }

        // Within-space movement cannot change the membership of a departure.
        private static boolean transfer(CampaignSpaceData.Audit audit) {
            if (audit.beforePositions().size() != audit.afterPositions().size()) return true;
            for (int i = 0; i < audit.beforePositions().size(); i++) {
                var before = audit.beforePositions().get(i);
                var after = audit.afterPositions().get(i);
                if (!before.characterId().equals(after.characterId()) || !before.space().equals(after.space())) return true;
            }
            return false;
        }
    }

    record EventIndex(UUID operationId, String digest, boolean check, boolean health, boolean recovery,
            Kind kind, UUID leaf, boolean separated, List<UUID> frames) {
        static EventIndex of(Object event, String digest) {
            if (event instanceof Schema2CharacterRuntime.Event e) {
                var rest = e.command().restInput();
                return new EventIndex(e.operationId(), digest, e.checkResult() != null, e.healthResult() != null,
                        rest != null && !rest.recoveredSpellSlots().isEmpty(), null, null, false, List.of());
            }
            var e = (Schema2CombatHistory.Event) event;
            boolean separated = e.before() != null && e.before().combatants().size() > e.after().combatants().size();
            var frames = e.after().flows().stream().flatMap(f -> f.attacks().stream()).map(a -> a.frameKey()).toList();
            return new EventIndex(e.operationId(), digest, false, false, false, e.command().kind(),
                    e.command().leafKey(), separated, frames);
        }
    }

    private static final class Roots implements Section<Root> {
        final ColdHistory cache;
        final Volume volume;
        final List<Header> headers;
        final Set<UUID> operations;
        final Root last;
        final CampaignReplayBudget usage;

        Roots(Roots previous, Volume volume, List<Root> tail, CampaignReplayBudget usage) {
            this.cache = previous == null ? new ColdHistory() : previous.cache;
            this.volume = volume;
            this.headers = tail.stream().map(Header::new).toList();
            var ids = new HashSet<UUID>();
            for (var root : tail) {
                ids.add(root.operationId());
                ids.addAll(root.characterOperations());
            }
            this.operations = Set.copyOf(ids);
            this.last = tail.getLast();
            this.usage = usage;
        }

        public int start() { return volume.first() - 1; }
        public int end() { return volume.last(); }
        public Root get(int index) {
            if (index == end() - 1) return last;
            return cache.read(this, () -> CampaignVolumes.open(volume)).get(index - start());
        }
    }

    private abstract static sealed class Events<E> implements Section<E> {
        final ColdHistory cache;
        final List<EventIndex> index;
        final List<ColdHistory.Page<E>> pages;
        final E first, last;
        final int start;
        final Section<E> predecessor;
        // Only useful while the verifier itself still holds the exact pre-cut list.
        // Keeping that list alive here would defeat cold storage.
        final WeakReference<List<?>> source;

        Events(ColdHistory cache, List<E> events, Class<E> type, CampaignResultProof proof,
                Map<UUID, Schema2CharacterRuntime.History> actors) {
            this.cache = cache;
            this.source = new WeakReference<>(events);
            this.predecessor = sections(events).isEmpty() ? null : sections(events).getLast();
            this.start = archivedSize(events);
            var tail = active(events);
            this.index = tail.stream().map(e -> EventIndex.of(e, proof.eventDigest(e))).toList();
            this.pages = ColdHistory.Page.pack(start, tail, type, proof, actors);
            this.first = start == 0 ? tail.getFirst() : null;
            this.last = tail.getLast();
        }

        public int start() { return start; }
        public int end() { return start + index.size(); }
        public E get(int position) {
            if (position == 0) return first;
            if (position == end() - 1) return last;
            int low = 0, high = pages.size();
            while (low + 1 < high) {
                int mid = (low + high) >>> 1;
                if (pages.get(mid).start <= position) low = mid;
                else high = mid;
            }
            return pages.get(low).get(cache, position);
        }
    }

    private static final class CharacterEvents extends Events<Schema2CharacterRuntime.Event> {
        final Material material;
        final InitialPlan plan;

        CharacterEvents(ColdHistory cache, Material material, CampaignDomainData.Character card, CampaignResultProof proof) {
            super(cache, card.history().events(), Schema2CharacterRuntime.Event.class, proof, Map.of());
            this.material = material;
            plan = card.initial();
        }
    }

    private static final class SceneEvents extends Events<Schema2CombatHistory.Event> {
        final HistoryCheckpoints.Scene scene;

        SceneEvents(ColdHistory cache, Schema2CombatHistory.History history, CampaignResultProof proof,
                Map<UUID, Schema2CharacterRuntime.History> actors) {
            super(cache, history.events(), Schema2CombatHistory.Event.class, proof, actors);
            scene = sceneIndex(history);
        }
    }

    /** Only private ranges produced together by verified replay can supply a rule-engine index. */
    static final HistoryCheckpoints CHECKPOINTS = new HistoryCheckpoints() {
        @Override public int sharedPrefix(List<?> checked, List<?> next) {
            var prior = sections(checked);
            var current = sections(next);
            if (current.size() != prior.size() + 1) return HistoryCheckpoints.super.sharedPrefix(checked, next);
            if (!(current.getLast() instanceof Events<?> range) || !range.source.refersTo(checked)) return 0;
            // A section taken from the right branch cannot certify a different earlier directory.
            for (int i = 0; i < prior.size(); i++) if (current.get(i) != prior.get(i)) return 0;
            return checked.size();
        }

        @Override public Set<UUID> character(ProductionSchema2Projection material, InitialPlan plan,
                Schema2CharacterRuntime.History history) {
            if (archivedSize(history.events()) == 0) return null;
            var operations = new HashSet<UUID>();
            Section<?> previous = null;
            for (var section : sections(history.events())) {
                if (!(section instanceof CharacterEvents range) || range.predecessor != previous
                        || range.plan != plan || range.material.restore().projection() != material) return null;
                for (var event : range.index) operations.add(event.operationId());
                previous = section;
            }
            return operations;
        }

        @Override public Scene scene(Schema2CombatHistory.History history) {
            if (archivedSize(history.events()) == 0) return null;
            var operations = new HashSet<UUID>();
            var monsters = new HashMap<UUID, RuleIdentity>();
            Section<?> previous = null;
            List<Schema2CombatHistory.Member> members = List.of();
            for (var section : sections(history.events())) {
                if (!(section instanceof SceneEvents range) || range.predecessor != previous) return null;
                operations.addAll(range.scene.operations());
                monsters.putAll(range.scene.monsters());
                members = range.scene.members();
                previous = section;
            }
            return history.members().containsAll(members) ? new Scene(operations, members, monsters) : null;
        }
    };

    private static HistoryCheckpoints.Scene sceneIndex(Schema2CombatHistory.History history) {
        var operations = new HashSet<UUID>();
        var monsters = new HashMap<UUID, RuleIdentity>();
        for (var event : active(history.events())) {
            operations.add(event.operationId());
            operations.addAll(event.characterOperations());
            for (var monster : event.after().monsters()) monsters.put(monster.monsterId(), monster.monster());
        }
        return new HistoryCheckpoints.Scene(Set.copyOf(operations), history.members(), Map.copyOf(monsters));
    }

    private static Roots latest(List<Root> roots) {
        var ranges = sections(roots);
        return ranges.isEmpty() ? null : (Roots) ranges.getLast();
    }

    public static List<Volume> volumes(List<Root> roots) {
        return sections(roots).stream().map(s -> ((Roots) s).volume).toList();
    }

    /** Fresh claims belong to the current attempt. Sealed ownership never changes across forks. */
    static Set<UUID> operations(List<Root> roots, Set<UUID> active) {
        if (sections(roots).isEmpty()) return active;
        var archived = sections(roots).stream().map(section -> ((Roots) section).operations).toList();
        return new AbstractSet<>() {
            @Override public boolean contains(Object id) {
                if (active.contains(id)) return true;
                if (!(id instanceof UUID)) return false;
                for (var ids : archived) if (ids.contains(id)) return true;
                return false;
            }
            @Override public boolean add(UUID id) {
                return !contains(id) && active.add(id);
            }
            @Override public Iterator<UUID> iterator() {
                return Stream.concat(archived.stream().flatMap(Set::stream), active.stream()).iterator();
            }
            @Override public int size() {
                // Accepted roots and their children cannot belong to two different ranges.
                return archived.stream().mapToInt(Set::size).sum() + active.size();
            }
        };
    }

    public static Header header(List<Root> roots, int index) {
        var range = (Roots) section(roots, index);
        return range == null ? new Header(roots.get(index)) : range.headers.get(index - range.start());
    }

    static List<Header> headers(List<Root> roots) {
        return new AbstractList<>() {
            @Override public int size() { return roots.size(); }
            @Override public Header get(int index) { return header(roots, index); }
        };
    }

    static Root root(List<Root> roots, Header header) {
        return roots.get(Math.toIntExact(header.sequence() - 1));
    }

    static Stream<Root> newestRoots(List<Root> roots, Predicate<Header> include) {
        return headers(roots).reversed().stream().filter(include).map(header -> root(roots, header));
    }

    static EventIndex index(List<?> events, int position) {
        var range = (Events<?>) section(events, position);
        return range == null ? EventIndex.of(events.get(position), null) : range.index.get(position - range.start());
    }

    static <E> Stream<E> matching(List<E> events, Predicate<EventIndex> include) {
        return IntStream.range(0, events.size()).filter(i -> include.test(index(events, i)))
                .mapToObj(events::get);
    }

    static <E> Stream<E> newest(List<E> events, Predicate<EventIndex> include) {
        return IntStream.iterate(events.size() - 1, i -> i >= 0, i -> i - 1)
                .filter(i -> include.test(index(events, i))).mapToObj(events::get);
    }

    static CampaignReplayBudget usage(State state) {
        var prior = latest(state.roots());
        return prior == null ? CampaignReplayBudget.EMPTY : prior.usage;
    }

    static long pageLoads(State state) {
        var prior = latest(state.roots());
        return prior == null ? 0 : prior.cache.loads();
    }

    public static String checkpoint(State state) {
        var prior = latest(state.roots());
        return prior == null ? null : prior.volume.checkpoint();
    }

    static State seal(String campaignId, String name, State state, CampaignResultProof proof, Volume expected) {
        var prior = latest(state.roots());
        var tail = active(state.roots());
        proof.finish(state, null);
        var volume = CampaignVolumes.seal(campaignId, name, state.material(), prior == null ? null : prior.volume,
                tail, proof, expected);
        var range = new Roots(prior, volume, tail, proof.usage());
        var characters = state.characters().stream().map(card -> {
            var history = card.history();
            if (active(history.events()).isEmpty()) return card;
            var events = HistorySequence.seal(history.events(),
                    new CharacterEvents(range.cache, state.material(), card, proof));
            return new CampaignDomainData.Character(card.name(), card.kind(), card.active(), card.initial(),
                    new Schema2CharacterRuntime.History(history.current(), events));
        }).toList();
        // References always point into sealed character ranges. A scene page cannot keep the
        // original hot event lists alive or require the entire earlier scene to be loaded.
        var actors = characters.stream().collect(Collectors.toUnmodifiableMap(
                CampaignDomainData.Character::id, CampaignDomainData.Character::history));
        var combats = state.combats().stream().map(history -> {
            if (active(history.events()).isEmpty()) return history;
            var events = HistorySequence.seal(history.events(), new SceneEvents(range.cache, history, proof, actors));
            return new Schema2CombatHistory.History(history.current(), history.members(), events);
        }).toList();
        return new State(state.material(), characters, combats, state.nodes(), state.positions(), state.items(),
                HistorySequence.seal(state.roots(), range), state.manual(), state.participation(), state.space());
    }
}
