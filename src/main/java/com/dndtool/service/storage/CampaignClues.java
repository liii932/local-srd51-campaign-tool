package com.dndtool.service.storage;

import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.Schema2ObservationRules;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import static com.dndtool.service.storage.CampaignParticipationData.ShareKind;

/** Departure memories come from committed, replay-validated facts. A retelling is its own DM command. */
public final class CampaignClues {
    static final String RETELL = "retell-clue";
    static final String WITHDRAW = "withdraw-clue";
    private static final Set<String> AUDIENCE_EVENTS = Set.of("member-add", "member-update", "control-set", "share-set");

    public record Retelling(UUID departureId, UUID sceneId, UUID monsterId, List<UUID> memberIds, String text) {
        public Retelling {
            CampaignManualData.uuid(departureId);
            CampaignManualData.uuid(sceneId);
            CampaignManualData.uuid(monsterId);
            memberIds = List.copyOf(memberIds);
            if (memberIds.isEmpty() || memberIds.size() > 64 || memberIds.stream().distinct().count() != memberIds.size()
                    || text == null || text.isBlank()) throw CampaignJson.bad("A clue requires explicit recipients and text");
            memberIds.forEach(CampaignManualData::uuid);
            text = CampaignManualData.text(text, 1, 500);
        }
    }
    record Departure(UUID id, long sequence, UUID scene, List<UUID> subjects, List<UUID> monsters) { }
    record Retold(UUID id, Retelling retelling) { }
    record Observation(UUID departure, UUID monster, String observer, Schema2CombatState.Position position,
                       String condition, boolean captured) { }
    private record Pair(UUID observer, UUID monster) { }
    private record Sighting(String observer, Schema2CombatState.Position position, String condition, boolean captured) { }

    private CampaignClues() { }

    static Retelling retell(CampaignDomainData.State state, JsonObject input) {
        CampaignJson.fields(input, "departureId", "monsterId", "memberIds", "text");
        UUID departureId = uuid(input, "departureId"), monster = uuid(input, "monsterId");
        Departure departure = departures(state).stream().filter(row -> row.id().equals(departureId)).findFirst().orElse(null);
        if (departure == null || !departure.monsters().contains(monster))
            throw new StorageException("CLUE_SOURCE_INVALID", "Choose a committed departure with this monster at its source");
        JsonArray audience = CampaignJson.array(input, "memberIds");
        if (audience.isEmpty() || audience.size() > 64) throw CampaignJson.bad("A clue requires explicit recipients");
        List<UUID> members = new ArrayList<>();
        for (var candidate : audience) {
            if (!candidate.isJsonPrimitive() || !candidate.getAsJsonPrimitive().isString()) throw CampaignJson.bad("Expected member UUID");
            members.add(UUID.fromString(CampaignJson.uuid(candidate.getAsString())));
        }
        for (UUID member : members) {
            if (!state.participation().member(member).active()
                    || !canReceive(state.participation(), member, departure.scene(), monster))
                throw new StorageException("CLUE_AUDIENCE_INVALID", "Each recipient needs active scene and monster grants");
        }
        members.sort(Comparator.naturalOrder());
        return new Retelling(departureId, departure.scene(), monster, members, CampaignJson.string(input, "text"));
    }

    static UUID withdraw(CampaignDomainData.State state, JsonObject input) {
        CampaignJson.fields(input, "clueId");
        UUID clue = uuid(input, "clueId");
        if (retellings(state).stream().noneMatch(retold -> retold.id().equals(clue)))
            throw new StorageException("CLUE_UNAVAILABLE", "Choose an active retelling");
        return clue;
    }

    static List<Retold> retellings(CampaignDomainData.State state) {
        List<Retold> result = new ArrayList<>();
        Set<UUID> withdrawn = new HashSet<>();
        for (var header : CampaignJournal.headers(state.roots()).reversed()) {
            if (!header.kind().equals(WITHDRAW) && !header.kind().equals(RETELL)) continue;
            var root = CampaignJournal.root(state.roots(), header);
            if (root.kind().equals(WITHDRAW)) withdrawn.add(root.subjectId());
            if (root.kind().equals(RETELL) && !withdrawn.contains(root.operationId()))
                result.add(new Retold(root.operationId(), read(root, Retelling.class)));
        }
        return result;
    }

    static boolean canReceive(CampaignParticipationData.State facts, UUID member, UUID scene, UUID monster) {
        return facts.shared(member, ShareKind.SCENE, scene) && facts.shared(member, ShareKind.MONSTER, monster);
    }

    static List<Departure> departures(CampaignDomainData.State state) {
        var monsters = state.space().monsters().stream().map(CampaignSpaceData.Monster::id).collect(Collectors.toSet());
        if (monsters.isEmpty()) return List.of();
        // Rewind only changed placements. A monster that stayed put has no row on a departure.
        var positions = new TreeMap<UUID, CampaignDomainData.Position>(Schema2CombatHistory.UUID_ORDER);
        for (var p : state.positions()) positions.put(p.characterId(), p);
        List<Departure> result = new ArrayList<>();
        for (var header : CampaignJournal.headers(state.roots()).reversed()) {
            if (!header.transfer()) continue;
            var root = CampaignJournal.root(state.roots(), header);
            for (var p : root.space().afterPositions()) positions.remove(p.characterId());
            for (var p : root.space().beforePositions()) positions.put(p.characterId(), p);
            var departure = departure(root, monsters, positions.values());
            if (departure != null) result.add(departure);
        }
        return List.copyOf(result);
    }

    private static Departure departure(CampaignDomainData.Root root, Set<UUID> monsters,
            Collection<CampaignDomainData.Position> before) {
        UUID scene = root.space().before().focus().space() == null ? null : root.space().before().focus().space().id();
        if (scene == null || !(root.kind().equals("scene-leave") || root.kind().equals("combat-command"))
                || root.space().beforePositions().equals(root.space().afterPositions())) return null;
        Map<UUID, UUID> remaining = new HashMap<>();
        for (var position : root.space().afterPositions()) remaining.put(position.characterId(), position.sceneId());
        List<UUID> subjects = new ArrayList<>();
        for (var position : root.space().beforePositions()) {
            if (!scene.equals(position.sceneId())) continue;
            UUID subject = position.characterId();
            if (!scene.equals(remaining.get(subject))) subjects.add(subject);
        }
        if (subjects.isEmpty()) return null;
        var presentMonsters = before.stream().filter(p -> scene.equals(p.sceneId()))
                .map(CampaignDomainData.Position::characterId).filter(monsters::contains).toList();
        return presentMonsters.isEmpty() ? null
                : new Departure(root.operationId(), root.sequence(), scene, List.copyOf(subjects), presentMonsters);
    }

    static Map<UUID, List<Observation>> observations(CampaignDomainData.State state, UUID member) {
        var current = state.participation();
        Set<UUID> monsters = state.space().monsters().stream().map(CampaignSpaceData.Monster::id)
                .filter(id -> current.shared(member, ShareKind.MONSTER, id)).collect(Collectors.toSet());
        if (monsters.isEmpty()) return Map.of();
        Map<UUID, SceneMemory> scenes = new LinkedHashMap<>();
        Map<UUID, Iterator<Schema2CombatHistory.Event>> events = new HashMap<>();
        for (var history : state.combats()) {
            UUID id = history.current().combatId();
            if (!current.shared(member, ShareKind.SCENE, id)) continue;
            for (int i = history.events().size() - 1; i >= 0; i--) if (CampaignJournal.index(history.events(), i).separated()) {
                scenes.put(id, new SceneMemory());
                events.put(id, history.events().subList(0, i + 1).iterator());
                break;
            }
        }
        if (scenes.isEmpty()) return Map.of();
        var audience = CampaignParticipationData.State.empty();
        Map<UUID, String> names = new HashMap<>();
        for (var header : CampaignJournal.headers(state.roots())) {
            if (AUDIENCE_EVENTS.contains(header.kind())) {
                var root = CampaignJournal.root(state.roots(), header);
                audience = read(root, CampaignParticipationCommands.Audit.class).after();
                for (var memory : scenes.values()) memory.observe(audience, member, monsters, names);
            } else if (header.kind().equals("character-create") || header.kind().equals("character-profile")) {
                var root = CampaignJournal.root(state.roots(), header);
                var profile = read(root, CampaignDomainData.Profile.class);
                names.put(profile.characterId(), profile.name());
                for (var memory : scenes.values()) memory.observe(audience, member, monsters, names);
            }
            var history = events.get(header.combatId());
            if (history != null) {
                var memory = scenes.get(header.combatId());
                memory.advance(history.next());
                if (!history.hasNext()) events.remove(header.combatId());
                memory.observe(audience, member, monsters, names);
            }
            if (events.isEmpty()) break;
        }
        Map<UUID, List<Observation>> result = new LinkedHashMap<>();
        scenes.forEach((id, memory) -> {
            var observations = memory.departedObservations();
            if (!observations.isEmpty()) result.put(id, observations);
        });
        return result;
    }

    private static boolean separated(Schema2CombatState.Battle before, Schema2CombatState.Battle after) {
        return before != null && before.combatants().size() > after.combatants().size();
    }

    private static final class SceneMemory {
        private final Map<Pair, Sighting> sightings = new LinkedHashMap<>();
        private final List<Observation> departures = new ArrayList<>();
        private Schema2CombatState.Battle battle;

        void advance(Schema2CombatHistory.Event event) {
            battle = event.after();
            if (!separated(event.before(), battle)) return;
            Set<UUID> present = battle.combatants().stream().map(Schema2CombatState.Combatant::characterId).collect(Collectors.toSet());
            for (var it = sightings.entrySet().iterator(); it.hasNext();) {
                var row = it.next();
                var pair = row.getKey();
                if (present.contains(pair.observer()) && present.contains(pair.monster())) continue;
                var seen = row.getValue();
                departures.add(new Observation(event.operationId(), pair.monster(), seen.observer(), seen.position(), seen.condition(), seen.captured()));
                it.remove();
            }
        }

        void observe(CampaignParticipationData.State facts, UUID member, Set<UUID> monsters, Map<UUID, String> names) {
            if (battle == null || !facts.shared(member, ShareKind.SCENE, battle.combatId())
                    || facts.members().stream().noneMatch(m -> m.id().equals(member) && m.active())) return;
            for (var viewer : battle.combatants()) {
                UUID observer = viewer.characterId();
                if (!member.equals(facts.controller(observer)) || !names.containsKey(observer)) continue;
                for (var monster : battle.monsters()) {
                    UUID target = monster.monsterId();
                    if (!monsters.contains(target) || !facts.shared(member, ShareKind.MONSTER, target)
                            || !Schema2ObservationRules.visible(battle, observer, target)) continue;
                    var position = Schema2ObservationRules.knownPosition(battle, observer, target);
                    sightings.put(new Pair(observer, target),
                            new Sighting(names.get(observer), position, monsterCondition(monster), monster.captured()));
                }
            }
        }

        List<Observation> departedObservations() {
            return List.copyOf(departures.reversed());
        }
    }

    static String monsterCondition(Schema2CombatState.MonsterInstance monster) {
        if (monster.dead()) return "DEAD";
        return monster.hitPoints() == 0 ? "STABLE" : null;
    }

    private static UUID uuid(JsonObject input, String key) {
        return UUID.fromString(CampaignJson.uuid(CampaignJson.string(input, key)));
    }

    private static <T> T read(CampaignDomainData.Root root, Class<T> type) {
        return CampaignDomainCodec.decode(root.after().getBytes(StandardCharsets.UTF_8), type);
    }
}
