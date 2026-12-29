package com.dndtool.service.storage;

import com.dndtool.service.HistorySequence;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatState;
import com.google.gson.*;
import java.util.*;

import static com.dndtool.service.storage.CampaignDomainData.*;
import static com.dndtool.service.Schema2CombatState.Kind;

/** DM-only read model. A page carries its own predecessors, never a chain back to version zero. */
final class CampaignHistoryView {
    static final int PAGE_SIZE = 100;
    private static final int FEEDBACK_ROOTS = 8;
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final Set<String> CREATED = Set.of("character-create", "manual-create", "monster-create",
            "node-create", "scene-create", "member-add");
    private static final Set<Kind> PINNED = Set.of(Kind.SECOND_WIND, Kind.TURN_UNDEAD,
            Kind.PRESERVE_LIFE, Kind.CONFIRM_CEASEFIRE, Kind.REENTER_COMBAT, Kind.START);

    private final State state;
    private final boolean workspace;
    private final Window window;
    private final Feedback feedback;
    private final Set<UUID> sceneOperations = new HashSet<>(), children = new HashSet<>();

    /** One run's DM feedback can span more cold pages than the page cache, especially
     * just after a cut. Keep only the immutable rows selected for consecutive views.
     * Keys are private sealed sections and absolute indexes, never operation IDs alone. */
    static final class Feedback {
        private record Slot(HistorySequence.Section<?> section, int index) { }
        private Map<Slot, Object> previous = Map.of(), visible = Map.of();

        private void begin() {
            previous = visible;
            visible = new HashMap<>();
        }

        @SuppressWarnings("unchecked")
        private <E> E read(List<E> history, int index) {
            var section = HistorySequence.section(history, index);
            if (section == null) return history.get(index);
            var slot = new Slot(section, index);
            // Each sealed section owns exactly one element type.
            return (E) visible.computeIfAbsent(slot, key -> {
                var known = previous.get(key);
                return known == null ? history.get(index) : known;
            });
        }
    }

    /** One lazy index per verified snapshot. Local version i belongs to root numbers[i].
     * Several children of the same root can be consecutive versions of a single character. */
    static final class Pages {
        private final State state;
        private Map<List<?>, int[]> sequences;

        Pages(State state) { this.state = state; }

        JsonObject read(long before, boolean notes) {
            return page(this, before, notes);
        }

        private Window window(List<Root> roots) {
            if (sequences == null) {
                var positions = new HashMap<UUID, Integer>();
                for (var root : CampaignJournal.headers(state.roots())) {
                    int sequence = Math.toIntExact(root.sequence());
                    if (root.combatId() != null) positions.put(root.operationId(), sequence);
                    for (var child : root.characterOperations()) positions.put(child, sequence);
                }
                var order = new IdentityHashMap<List<?>, int[]>();
                for (var card : state.characters()) {
                    var events = card.history().events();
                    order.put(events, orderOf(events, positions));
                }
                for (var scene : state.combats()) {
                    var events = scene.events();
                    order.put(events, orderOf(events, positions));
                }
                sequences = order;
            }
            return new Window(sequences, roots.getFirst().sequence(), roots.getLast().sequence() + 1);
        }

        private static int[] orderOf(List<?> events, Map<UUID, Integer> positions) {
            int[] order = new int[events.size()];
            for (int i = 0; i < order.length; i++) order[i] = positions.get(CampaignJournal.index(events, i).operationId());
            return order;
        }
    }

    private record Window(Map<List<?>, int[]> sequences, long from, long until) {
        <T> List<T> slice(List<T> events) {
            int[] order = sequences.get(events);
            return events.subList(lowerBound(order, from), lowerBound(order, until));
        }

        private static int lowerBound(int[] order, long sequence) {
            int low = 0, high = order.length;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (order[mid] < sequence) low = mid + 1;
                else high = mid;
            }
            return low;
        }
    }

    static <T> List<T> recent(List<T> roots) {
        return roots.subList(Math.max(0, roots.size() - FEEDBACK_ROOTS), roots.size());
    }

    static CampaignHistoryView workspace(State state, JsonObject result, long receipt) {
        return workspace(state, result, receipt, new Feedback());
    }

    static CampaignHistoryView workspace(State state, JsonObject result, long receipt, Feedback feedback) {
        feedback.begin();
        var view = new CampaignHistoryView(state, null, feedback);
        var headers = CampaignJournal.headers(state.roots());
        var roots = recent(headers).stream().map(view::root).toList();
        roots.forEach(view::include);
        var additional = new ArrayList<Root>();
        if (receipt > 0 && receipt <= state.roots().size() - roots.size()) {
            var prior = feedback.read(state.roots(), Math.toIntExact(receipt - 1));
            additional.add(prior);
            view.include(prior);
        }
        var creations = new JsonObject();
        var latest = new LinkedHashMap<String, CampaignJournal.Header>();
        var focus = state.space().focus().space();
        for (var root : headers) {
            if (CREATED.contains(root.kind())) creations.addProperty(root.subjectId().toString(), root.sequence());
            if (focus != null && root.subjectId().equals(focus.id())
                    && (root.kind().equals("group-check") || root.kind().equals("contest-check")))
                latest.put(root.kind(), root);
        }
        var checks = new LinkedHashMap<String, Root>();
        latest.forEach((kind, header) -> checks.put(kind, view.root(header)));
        checks.values().forEach(view::include);
        additional.addAll(roots);
        result.addProperty("eventTail", state.roots().size());
        result.add("roots", JSON.toJsonTree(additional));
        result.add("latestChecks", JSON.toJsonTree(checks));
        result.add("creationNumbers", creations);
        for (var scene : state.combats()) view.pinFeedback(scene);
        return view;
    }

    private static JsonObject page(Pages pages, long before, boolean notes) {
        var state = pages.state;
        var roots = state.roots();
        if (before < 0 || before > roots.size()) throw new IllegalArgumentException("Invalid history cursor");
        var page = new ArrayList<Root>();
        boolean older = false;
        int end = before == 0 ? roots.size() : Math.toIntExact(before - 1);
        for (int i = end - 1; i >= 0; i--) {
            if (notes && !CampaignJournal.header(roots, i).kind().equals("note")) continue;
            if (page.size() == PAGE_SIZE) { older = true; break; }
            page.add(roots.get(i));
        }
        Collections.reverse(page);
        var result = new JsonObject();
        result.addProperty("eventTail", roots.size());
        result.addProperty("olderBefore", older ? page.getFirst().sequence() : 0);
        result.add("roots", JSON.toJsonTree(page));
        var characters = new JsonArray();
        var combats = new JsonArray();
        if (!notes && !page.isEmpty()) {
            var view = new CampaignHistoryView(state, pages.window(page), null);
            for (var card : state.characters()) {
                var character = new JsonObject();
                character.addProperty("id", card.id().toString());
                character.add("history", view.character(card.history()));
                characters.add(character);
            }
            for (var history : state.combats()) {
                JsonObject scene = view.scene(history);
                if (!scene.getAsJsonArray("events").isEmpty()) combats.add(scene);
            }
        }
        result.add("characters", characters);
        result.add("combats", combats);
        return result;
    }

    private CampaignHistoryView(State state, Window window, Feedback feedback) {
        this.state = state;
        this.window = window;
        this.feedback = feedback;
        this.workspace = window == null;
    }

    private Root root(CampaignJournal.Header header) {
        return workspace ? feedback.read(state.roots(), Math.toIntExact(header.sequence() - 1))
                : CampaignJournal.root(state.roots(), header);
    }

    private <E> List<E> select(List<E> events, Set<UUID> operations) {
        if (!workspace) return window.slice(events);
        var selected = new ArrayList<E>();
        for (int i = 0; i < events.size(); i++) {
            if (operations.contains(CampaignJournal.index(events, i).operationId()))
                selected.add(feedback.read(events, i));
        }
        return selected;
    }

    private void include(Root root) {
        if (root.combatId() != null) sceneOperations.add(root.operationId());
        children.addAll(root.characterOperations());
    }

    // Keep the first roll for each displayed attack, even when the final decision came on a later page.
    private void pinFeedback(Schema2CombatHistory.History history) {
        var latest = new EnumMap<Kind, Integer>(Kind.class);
        var frames = new HashSet<UUID>();
        var recent = new HashMap<String, UUID>();
        for (var flow : history.current().flows()) for (var attack : flow.attacks()) {
            if (attack.monsterAttack() != null) recent.put("monster", attack.frameKey());
            else if (attack.spellAttack() != null) {
                // A new attack waiting on a reaction must not replace the last resolved spell's roll.
                if (attack.status() == Schema2CombatState.AttackStatus.RESOLVED) recent.put("spell", attack.frameKey());
            } else if (attack.rangedAttack() != null) recent.put("shot", attack.frameKey());
            if (attack.sneakAttack() != null && attack.status() == Schema2CombatState.AttackStatus.RESOLVED) recent.put("sneak", attack.frameKey());
        }
        frames.addAll(recent.values());
        for (int i = 0; i < history.events().size(); i++) {
            var index = CampaignJournal.index(history.events(), i);
            if (PINNED.contains(index.kind())) latest.put(index.kind(), i);
            if (!frames.isEmpty() && frames.removeAll(index.frames())) pin(feedback.read(history.events(), i));
        }
        pin(history.events().getLast());
        latest.values().forEach(i -> pin(feedback.read(history.events(), i)));
    }

    private void pin(Schema2CombatHistory.Event event) {
        sceneOperations.add(event.operationId());
        children.addAll(event.characterOperations());
    }

    JsonObject character(Schema2CharacterRuntime.History history) {
        var result = new JsonObject();
        if (workspace) {
            result.add("current", JSON.toJsonTree(history.current()));
            var events = history.events();
            children.add(events.getLast().operationId());
            boolean check = false, health = false, recovery = false;
            for (int i = events.size() - 1; i >= 0; i--) {
                var event = CampaignJournal.index(events, i);
                if (!check && event.check()) { children.add(event.operationId()); check = true; }
                if (!health && event.health()) { children.add(event.operationId()); health = true; }
                if (!recovery && event.recovery()) {
                    children.add(event.operationId());
                    recovery = true;
                }
                if (check && health && recovery) break;
            }
        }
        var events = new JsonArray();
        var bases = new JsonObject();
        long previous = -1;
        for (var event : select(history.events(), children)) {
            if (event.before() != null && previous != event.before().version())
                bases.add(Long.toString(event.before().version()), JSON.toJsonTree(event.before()));
            events.add(CampaignEventDocument.HOST.toJsonTree(event));
            previous = event.after().version();
        }
        result.addProperty("eventCount", history.events().size());
        result.add("events", events);
        result.add("bases", bases);
        return result;
    }

    JsonObject scene(Schema2CombatHistory.History history) {
        var result = new JsonObject();
        var events = new JsonArray();
        var bases = new JsonObject();
        var totals = new JsonObject();
        long previous = -1;
        for (var event : select(history.events(), sceneOperations)) {
            var kind = event.command().kind();
            if (event.before() != null && previous != event.before().version())
                bases.add(Long.toString(event.before().version()), JSON.toJsonTree(event.before()));
            var row = CampaignEventDocument.HOST.toJsonTree(event).getAsJsonObject();
            CampaignCombatView.addAttackTotals(totals, event.after());
            if (kind == Kind.CONFIRM_CEASEFIRE) {
                var fact = ceasefire(event, withdrawals(history, event));
                row.add("ceasefire", fact);
            }
            events.add(row);
            previous = event.after().version();
        }
        result.add("attackTotals", totals);
        if (workspace) {
            result.add("current", JSON.toJsonTree(history.current()));
            result.add("members", JSON.toJsonTree(history.members()));
            result.add("withdrawals", JSON.toJsonTree(withdrawals(history, history.events().getLast())));
        }
        result.addProperty("eventCount", history.events().size());
        result.add("events", events);
        result.add("bases", bases);
        return result;
    }

    // Withdrawals are cumulative. The opening may precede both this page and this storage segment.
    private static List<Schema2CombatState.Withdrawal> withdrawals(Schema2CombatHistory.History history,
            Schema2CombatHistory.Event event) {
        var all = event.after().handoff().withdrawals();
        if (all.isEmpty()) return all;
        for (int i = Math.toIntExact(event.after().version()); i >= 0; i--) {
            var kind = CampaignJournal.index(history.events(), i).kind();
            if (kind == Kind.START || kind == Kind.REENTER_COMBAT)
                return all.subList(history.events().get(i).after().handoff().withdrawals().size(), all.size());
        }
        return all;
    }

    // Project the facts at the ceasefire, including allies who withdrew before it.
    private JsonObject ceasefire(Schema2CombatHistory.Event event, List<Schema2CombatState.Withdrawal> withdrawals) {
        Set<UUID> ids = new HashSet<>();
        withdrawals.forEach(w -> ids.add(w.actorId()));
        event.after().combatants().forEach(actor -> ids.add(actor.characterId()));
        var positions = new LinkedHashMap<UUID, Position>();
        var monsters = new LinkedHashMap<UUID, CampaignSpaceData.Monster>();
        var operations = new HashSet<UUID>();
        var lastPosition = new LinkedHashMap<UUID, CampaignJournal.Header>();
        var lastMonster = new LinkedHashMap<UUID, CampaignJournal.Header>();
        for (var header : CampaignJournal.headers(state.roots())) {
            for (var id : header.positions()) if (ids.contains(id)) lastPosition.put(id, header);
            for (var id : header.monsters()) if (ids.contains(id)) lastMonster.put(id, header);
            operations.addAll(header.characterOperations());
            if (header.operationId().equals(event.operationId())) break;
        }
        lastPosition.forEach((id, header) -> root(header).space().afterPositions()
                .stream().filter(p -> p.characterId().equals(id)).findFirst().ifPresent(p -> positions.put(id, p)));
        lastMonster.forEach((id, header) -> root(header).space().after().monsters()
                .stream().filter(m -> m.id().equals(id)).findFirst().ifPresent(m -> monsters.put(id, m)));
        var cards = new JsonObject();
        for (var card : state.characters()) if (ids.contains(card.id())) {
            var change = CampaignJournal.newest(card.history().events(), e -> operations.contains(e.operationId())).findFirst().orElse(null);
            if (change != null) {
                var actor = change.after();
                var health = new JsonObject();
                health.addProperty("hitPoints", actor.hitPoints());
                health.addProperty("maximumHitPoints", actor.maximumHitPoints());
                health.add("health", JSON.toJsonTree(actor.health()));
                health.add("equipment", JSON.toJsonTree(actor.equipment()));
                cards.add(card.id().toString(), health);
            }
        }
        var facts = new JsonObject();
        facts.add("positions", JSON.toJsonTree(positions));
        facts.add("monsters", JSON.toJsonTree(monsters));
        facts.add("characters", cards);
        facts.add("withdrawals", JSON.toJsonTree(withdrawals));
        return facts;
    }
}
