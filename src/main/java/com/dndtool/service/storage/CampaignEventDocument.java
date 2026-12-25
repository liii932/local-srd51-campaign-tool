package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.State;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatState.Battle;
import com.dndtool.service.Schema2CombatState.Combatant;
import com.google.gson.*;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/** One immutable local version. Only a validated predecessor may supply omitted state fields. */
public final class CampaignEventDocument {
    private CampaignEventDocument() { }

    private static JsonObject reference(State state) {
        var ref = new JsonObject();
        ref.addProperty("characterId", state.characterId().toString());
        ref.addProperty("version", Long.toString(state.version()));
        return ref;
    }

    public static byte[] encode(Object event) {
        JsonElement document;
        if (event instanceof Schema2CharacterRuntime.Event e) {
            document = CampaignDomainCodec.toJson(e, value -> {
                if (value == e.before()) return new JsonPrimitive(Long.toString(e.before().version()));
                if (value == e.after()) return CampaignDomainCodec.changedFields(e.before(), e.after(), CampaignDomainCodec::toJson);
                return null;
            });
        } else if (event instanceof Schema2CombatHistory.Event e) {
            document = CampaignDomainCodec.toJson(e, value -> {
                if (value == e.before()) return new JsonPrimitive(Long.toString(e.before().version()));
                if (value == e.after()) return sceneChanges(e, CampaignDomainCodec::toJson);
                if (value instanceof State state) return reference(state);
                return null;
            });
            sharePath(e, document.getAsJsonObject().getAsJsonObject("resolution"));
        } else throw new IllegalArgumentException("Expected a character or scene event");
        return CampaignJson.canonical(document);
    }

    private static void sharePath(Schema2CombatHistory.Event event, JsonObject resolution) {
        var movement = event.resolution().explorationMovement();
        if (movement == null) return;
        if (!event.command().path().equals(movement.path())) throw CampaignJson.bad("Exploration paths differ");
        resolution.getAsJsonObject("explorationMovement").remove("path");
    }

    private static JsonObject sceneChanges(Schema2CombatHistory.Event e, Function<Object, JsonElement> encode) {
        Battle before = e.before(), after = e.after();
        return CampaignDomainCodec.changedFields(before, after, value -> {
            if (value != after.combatants() || after.combatants().isEmpty() || !Schema2CombatHistory.sameRoster(before, after))
                return encode.apply(value);
            var updates = new JsonObject();
            for (int i = 0; i < after.combatants().size(); i++) {
                Combatant actor = after.combatants().get(i);
                if (!actor.equals(before.combatants().get(i)))
                    updates.add(actor.characterId().toString(), encode.apply(actor));
            }
            return updates;
        });
    }

    private static void restoreScene(JsonObject document, JsonObject result, JsonObject changes, Battle before,
            Map<JsonElement, Object> bindings) {
        var command = CampaignJson.object(document, "command");
        boolean explored = "EXPLORATION_MOVE".equals(CampaignJson.string(command, "kind"));
        if (explored != (result.has("explorationMovement") && !result.get("explorationMovement").isJsonNull()))
            throw CampaignJson.bad("Exploration result belongs to another command");
        if (explored) {
            var movement = CampaignJson.object(result, "explorationMovement");
            if (movement.has("path")) throw CampaignJson.bad("Repeated exploration path");
            movement.add("path", CampaignJson.array(command, "path"));
        }
        if (!changes.has("combatants") || !changes.get("combatants").isJsonObject()) return;
        if (before == null) throw CampaignJson.bad("Roster delta without predecessor");
        var updates = CampaignJson.object(changes, "combatants");
        var roster = new JsonArray();
        for (Combatant actor : before.combatants()) {
            String id = actor.characterId().toString();
            if (updates.has(id)) {
                var changed = CampaignJson.object(updates, id);
                if (!id.equals(CampaignJson.string(changed, "characterId"))) throw CampaignJson.bad("Changed actor identity");
                roster.add(updates.remove(id));
            } else {
                var retained = new JsonPrimitive(id);
                bindings.put(retained, actor);
                roster.add(retained);
            }
        }
        if (!updates.isEmpty()) throw CampaignJson.bad("Unknown actor in roster delta");
        changes.add("combatants", roster);
    }

    public static <T> T decode(byte[] bytes, Class<T> type, Object previous,
            Map<UUID, Schema2CharacterRuntime.History> characters) {
        var document = CampaignJson.read(bytes);
        var bindings = new IdentityHashMap<JsonElement, Object>();
        boolean scene = type == Schema2CombatHistory.Event.class;
        if (!scene && type != Schema2CharacterRuntime.Event.class)
            throw new IllegalArgumentException("Expected a character or scene event");
        if (previous != null) {
            long version = scene ? ((Battle) previous).version() : ((State) previous).version();
            if (CampaignJson.integer(document, "before") != version) throw CampaignJson.bad("Discontinuous event predecessor");
            bindings.put(document.get("before"), previous);
        } else if (!document.has("before") || !document.get("before").isJsonNull())
            throw CampaignJson.bad("Unexpected initial predecessor");
        JsonObject result = scene ? CampaignJson.object(document, "resolution") : document;
        var changes = CampaignJson.object(result, "after");
        if (scene) restoreScene(document, result, changes, (Battle) previous, bindings);
        bindings.put(changes, CampaignDomainCodec.applyChanges(changes, scene ? Battle.class : State.class, previous, bindings));
        if (scene) {
            bindChildren(CampaignJson.array(result, "healthChanges"), characters, bindings);
            bindChildren(CampaignJson.array(result, "ammunitionUses"), characters, bindings);
        }
        return CampaignDomainCodec.fromJson(document, type, bindings);
    }

    private static void bindChildren(JsonArray rows, Map<UUID, Schema2CharacterRuntime.History> characters,
            Map<JsonElement, Object> bindings) {
        for (var row : rows) {
            if (!row.isJsonObject()) throw CampaignJson.bad("Missing character transition");
            var change = row.getAsJsonObject();
            String owner = CampaignJson.uuid(CampaignJson.string(change, "characterId"));
            var history = characters.get(UUID.fromString(owner));
            var from = bindState(CampaignJson.object(change, "before"), history, owner, bindings);
            var to = bindState(CampaignJson.object(change, "after"), history, owner, bindings);
            if (to != from + 1) throw CampaignJson.bad("Non-adjacent character versions");
        }
    }

    private static long bindState(JsonObject ref, Schema2CharacterRuntime.History history, String owner,
            Map<JsonElement, Object> bindings) {
        CampaignJson.fields(ref, "characterId", "version");
        long version = CampaignJson.integer(ref, "version");
        if (history == null || version >= history.events().size() || !owner.equals(CampaignJson.string(ref, "characterId")))
            throw CampaignJson.bad("Invalid character state reference");
        State state = history.events().get((int) version).after();
        if (state.version() != version || !owner.equals(state.characterId().toString()))
            throw CampaignJson.bad("Character state reference differs");
        bindings.put(ref, state);
        return version;
    }

    // The host API uses native JSON numbers and plain records. Keep the same predecessor and
    // character references without serializing a full history just to discard repeated fields.
    private static final Gson PLAIN = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final Gson REFERENCES = new GsonBuilder().serializeNulls().disableHtmlEscaping()
            .registerTypeAdapter(State.class, (JsonSerializer<State>) (value, type, context) -> reference(value))
            .registerTypeAdapter(Battle.class, (JsonSerializer<Battle>) (value, type, context) -> new JsonPrimitive(value.version()))
            .create();
    static final Gson HOST = new GsonBuilder().serializeNulls().disableHtmlEscaping()
            .registerTypeAdapter(Schema2CharacterRuntime.Event.class,
                    (JsonSerializer<Schema2CharacterRuntime.Event>) (event, type, context) -> {
                        var document = REFERENCES.toJsonTree(event).getAsJsonObject();
                        if (event.before() != null) document.addProperty("before", event.before().version());
                        document.add("after", CampaignDomainCodec.changedFields(event.before(), event.after(), PLAIN::toJsonTree));
                        return document;
                    })
            .registerTypeAdapter(Schema2CombatHistory.Event.class,
                    (JsonSerializer<Schema2CombatHistory.Event>) (event, type, context) -> {
                        var document = REFERENCES.toJsonTree(event).getAsJsonObject();
                        var resolution = document.getAsJsonObject("resolution");
                        resolution.add("after", sceneChanges(event, PLAIN::toJsonTree));
                        sharePath(event, resolution);
                        return document;
                    }).create();
}
