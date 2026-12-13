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
        var monsters = state.space().monsters().stream().map(CampaignSpaceData.Monster::id).collect(Collectors.toSet());
        Departure departure = state.roots().stream().filter(root -> root.operationId().equals(departureId))
                .map(root -> departure(root, monsters)).filter(Objects::nonNull).findFirst().orElse(null);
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
        for (var root : state.roots().reversed()) {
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
        return state.roots().reversed().stream().map(root -> departure(root, monsters)).filter(Objects::nonNull).toList();
    }

    private static Departure departure(CampaignDomainData.Root root, Set<UUID> monsters) {
        UUID scene = root.space().before().focus().space() == null ? null : root.space().before().focus().space().id();
        if (scene == null || !(root.kind().equals("scene-leave") || root.kind().equals("combat-command"))
                || root.space().beforePositions().equals(root.space().afterPositions())) return null;
        Map<UUID, UUID> remaining = new HashMap<>();
        for (var position : root.space().afterPositions()) remaining.put(position.characterId(), position.sceneId());
        List<UUID> subjects = new ArrayList<>(), presentMonsters = new ArrayList<>();
        for (var position : root.space().beforePositions()) {
            if (!scene.equals(position.sceneId())) continue;
            UUID subject = position.characterId();
            if (!scene.equals(remaining.get(subject))) subjects.add(subject);
            if (monsters.contains(subject)) presentMonsters.add(subject);
        }
        return subjects.isEmpty() || presentMonsters.isEmpty() ? null
                : new Departure(root.operationId(), root.sequence(), scene, List.copyOf(subjects), List.copyOf(presentMonsters));
    }

    static Map<UUID, List<Observation>> observations(CampaignDomainData.State state, UUID member) {
        var current = state.participation();
        Set<UUID> monsters = state.space().monsters().stream().map(CampaignSpaceData.Monster::id)
                .filter(id -> current.shared(member, ShareKind.MONSTER, id)).collect(Collectors.toSet());
        if (monsters.isEmpty()) return Map.of();
        Map<UUID, SceneMemory> scenes = new LinkedHashMap<>();
        Map<UUID, Schema2CombatHistory.Event> events = new HashMap<>();
        for (var history : state.combats()) {
            UUID id = history.current().combatId();
            if (current.shared(member, ShareKind.SCENE, id)
                    && history.events().stream().anyMatch(e -> separated(e.before(), e.after()))) {
                scenes.put(id, new SceneMemory());
                history.events().forEach(e -> events.put(e.operationId(), e));
            }
        }
        if (scenes.isEmpty()) return Map.of();
        var audience = CampaignParticipationData.State.empty();
        Map<UUID, String> names = new HashMap<>();
        for (var root : state.roots()) {
            if (AUDIENCE_EVENTS.contains(root.kind())) {
                audience = read(root, CampaignParticipationCommands.Audit.class).after();
                for (var memory : scenes.values()) memory.observe(audience, member, monsters, names);
            } else if (root.kind().equals("character-create") || root.kind().equals("character-profile")) {
                var profile = read(root, CampaignDomainData.Profile.class);
                names.put(profile.characterId(), profile.name());
                for (var memory : scenes.values()) memory.observe(audience, member, monsters, names);
            }
            var event = events.get(root.operationId());
            if (event != null) {
                var memory = scenes.get(root.combatId());
                memory.advance(event);
                memory.observe(audience, member, monsters, names);
            }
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
