package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatRules;
import com.dndtool.service.Schema2CombatState.Command;
import com.dndtool.service.Schema2CombatState.Cover;
import com.dndtool.service.Schema2CombatState.ObservationCellInput;
import com.dndtool.service.Schema2CombatState.Position;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** Bounded starting facts, converted to ordinary replayable campaign roots before local publication. */
public final class CampaignPack {
    public static final int MAX_BYTES = 64 * 1024;
    private static final String BUNDLED_KEY = "phandelver-kennel";
    private static final String EQUIPMENT_SOURCE = "Starting equipment from the campaign pack";
    private static final int MAX_OBSERVATION_CELLS_PER_SCENE = 32;
    private static final int MAX_OBSERVATION_CELLS_PER_PACK = 128;

    private record Node(String key, String name) { }
    private record Link(String from, String to) { }
    private record Scene(String key, String name, String node, int width, int height,
                         List<ObservationCellInput> observationCells, Position withdrawalCell) { }
    private record Character(String name, String classKey, String background, String race, String subrace,
                             String scene, Position cell) { }
    private record Monster(String name, String ruleKey, String scene, Position cell) { }
    private record Placement(UUID subject, Position cell, int side) { }
    private record Equipment(String key, String slot) { }
    private record Manifest(String name, List<Node> nodes, List<Link> links, List<Scene> scenes, String openingScene,
                            List<Character> characters, List<Monster> monsters) { }

    private CampaignPack() { }

    static byte[] bundled(String key) {
        if (!BUNDLED_KEY.equals(key)) throw new StorageException("CAMPAIGN_PACK_UNAVAILABLE", "Unknown bundled campaign pack");
        try (var source = CampaignPack.class.getResourceAsStream("/campaign-packs/" + BUNDLED_KEY + ".json")) {
            if (source == null) throw new StorageException("CAMPAIGN_PACK_UNAVAILABLE", "Bundled campaign pack is missing");
            return source.readNBytes(MAX_BYTES + 1);
        } catch (IOException e) {
            throw new StorageException("CAMPAIGN_PACK_UNAVAILABLE", "Cannot read bundled campaign pack", e);
        }
    }

    static CampaignData.Snapshot instantiate(byte[] bytes) {
        Manifest manifest;
        try { manifest = decode(bytes); }
        catch (StorageException | IllegalArgumentException e) { throw invalid(e); }
        var initial = CampaignDomainData.State.initial(BundledCampaignRules.projection());
        try {
            var snapshot = new Builder(initial, manifest).build();
            new CampaignCodec().validateFileBudget(snapshot);
            return snapshot;
        } catch (StorageException | IllegalArgumentException e) {
            throw invalid(e);
        }
    }

    private static StorageException invalid(RuntimeException cause) {
        return new StorageException("INVALID_CAMPAIGN_PACK", "Campaign pack contains an unsupported starting configuration", cause);
    }

    private static Manifest decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) throw CampaignJson.bad("Campaign pack size exceeds its budget");
        JsonObject root = CampaignJson.read(bytes);
        CampaignJson.protocol(root, "format", 2);
        CampaignJson.fields(root, "format", "name", "nodes", "links", "scenes", "openingScene", "characters", "monsters");
        var nodes = rows(root, "nodes", 1, 16, row -> {
            CampaignJson.fields(row, "key", "name");
            return new Node(packKey(row, "key"), name(row));
        });
        Set<String> nodeKeys = new HashSet<>();
        for (Node node : nodes) if (!nodeKeys.add(node.key())) throw CampaignJson.bad("Duplicate campaign pack node key");
        Set<Link> edges = new HashSet<>();
        var links = rows(root, "links", 0, 32, row -> {
            CampaignJson.fields(row, "from", "to");
            String from = packKey(row, "from"), to = packKey(row, "to");
            var edge = from.compareTo(to) < 0 ? new Link(from, to) : new Link(to, from);
            if (from.equals(to) || !nodeKeys.containsAll(List.of(from, to)) || !edges.add(edge))
                throw CampaignJson.bad("Invalid or duplicate campaign pack link");
            return new Link(from, to);
        });
        Map<String, Scene> scenesByKey = new LinkedHashMap<>();
        var scenes = rows(root, "scenes", 1, 16, row -> {
            var scene = scene(row, nodeKeys);
            if (scenesByKey.putIfAbsent(scene.key(), scene) != null) throw CampaignJson.bad("Duplicate campaign pack scene key");
            return scene;
        });
        if (scenes.stream().mapToInt(scene -> scene.observationCells().size()).sum() > MAX_OBSERVATION_CELLS_PER_PACK)
            throw CampaignJson.bad("Campaign pack observation cells exceed the total budget");
        String opening = sceneReference(root, "openingScene", scenesByKey).key();
        Map<String, Set<Position>> occupied = new LinkedHashMap<>();
        var characters = rows(root, "characters", 1, 16, row -> {
            List<String> fields = new ArrayList<>(List.of("name", "classKey", "backgroundKey", "scene", "x", "y"));
            if (row.has("raceKey")) fields.add("raceKey");
            if (row.has("subraceKey")) fields.add("subraceKey");
            CampaignJson.fields(row, fields.toArray(String[]::new));
            String race = row.has("raceKey") ? ruleKey(row, "raceKey") : "human";
            String subrace = row.has("subraceKey") ? ruleKey(row, "subraceKey") : null;
            Scene scene = sceneReference(row, "scene", scenesByKey);
            return new Character(name(row), ruleKey(row, "classKey"), ruleKey(row, "backgroundKey"),
                    race, subrace, scene.key(), placementCell(row, scene, occupied));
        });
        var monsters = rows(root, "monsters", 0, 16, row -> {
            CampaignJson.fields(row, "name", "ruleKey", "scene", "x", "y");
            Scene scene = sceneReference(row, "scene", scenesByKey);
            return new Monster(name(row), ruleKey(row, "ruleKey"), scene.key(), placementCell(row, scene, occupied));
        });
        return new Manifest(name(root), nodes, links, scenes, opening, characters, monsters);
    }

    private static Scene scene(JsonObject row, Set<String> nodeKeys) {
        List<String> fields = new ArrayList<>(List.of("key", "name", "node", "width", "height"));
        if (row.has("observationCells")) fields.add("observationCells");
        if (row.has("withdrawalCell")) fields.add("withdrawalCell");
        CampaignJson.fields(row, fields.toArray(String[]::new));
        String anchor = packKey(row, "node");
        if (!nodeKeys.contains(anchor)) throw CampaignJson.bad("Unknown campaign pack scene anchor");
        int max = CampaignSpaceData.Scene.MAX_DIMENSION;
        int width = number(row, "width", 1, max), height = number(row, "height", 1, max);
        List<ObservationCellInput> observation = List.of();
        if (row.has("observationCells")) {
            Set<Position> marked = new HashSet<>();
            observation = rows(row, "observationCells", 0, MAX_OBSERVATION_CELLS_PER_SCENE, cell -> {
                CampaignJson.fields(cell, "x", "y", "hideAllowed", "blocksSight", "cover");
                var marker = new ObservationCellInput(cell(cell, width, height), bool(cell, "hideAllowed"),
                        bool(cell, "blocksSight"), Cover.valueOf(CampaignJson.string(cell, "cover")));
                if (marker.isDefault() || !marked.add(marker.position()))
                    throw CampaignJson.bad("Campaign pack observation cells must be nondefault and unique");
                return marker;
            });
        }
        Position withdrawal = null;
        if (row.has("withdrawalCell")) {
            JsonObject exit = CampaignJson.object(row, "withdrawalCell");
            CampaignJson.fields(exit, "x", "y");
            withdrawal = cell(exit, width, height);
        }
        return new Scene(packKey(row, "key"), name(row), anchor, width, height, observation, withdrawal);
    }

    private static <T> List<T> rows(JsonObject root, String key, int min, int max, Function<JsonObject, T> read) {
        JsonArray array = CampaignJson.array(root, key);
        if (array.size() < min || array.size() > max) throw CampaignJson.bad("Campaign pack collection size is outside its budget");
        return array.asList().stream().map(row -> {
            if (!row.isJsonObject()) throw CampaignJson.bad("Expected a campaign pack record");
            return read.apply(row.getAsJsonObject());
        }).toList();
    }

    private static String name(JsonObject row) { return CampaignJson.name(CampaignJson.string(row, "name")); }

    private static String packKey(JsonObject row, String field) {
        String key = CampaignJson.string(row, field);
        if (!key.matches("[a-z][a-z0-9-]{0,39}")) throw CampaignJson.bad("Invalid campaign pack key");
        return key;
    }

    private static Scene sceneReference(JsonObject row, String field, Map<String, Scene> scenes) {
        Scene scene = scenes.get(packKey(row, field));
        if (scene == null) throw CampaignJson.bad("Unknown campaign pack scene key");
        return scene;
    }

    private static String ruleKey(JsonObject row, String field) {
        String key = CampaignJson.string(row, field);
        if (key.length() > 80 || !key.matches("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)?")) throw CampaignJson.bad("Invalid campaign pack rule key");
        return key;
    }

    private static int number(JsonObject row, String field, int min, int max) {
        JsonElement value = row.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw CampaignJson.bad("Expected a campaign pack integer");
        int result = value.getAsInt();
        if (result < min || result > max) throw CampaignJson.bad("Campaign pack integer is out of bounds");
        return result;
    }

    private static boolean bool(JsonObject row, String field) {
        JsonElement value = row.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
            throw CampaignJson.bad("Expected a campaign pack boolean");
        return value.getAsBoolean();
    }

    private static Position cell(JsonObject row, int width, int height) {
        return new Position(number(row, "x", 0, width - 1), number(row, "y", 0, height - 1));
    }

    private static Position placementCell(JsonObject row, Scene scene, Map<String, Set<Position>> occupied) {
        var cell = cell(row, scene.width(), scene.height());
        Set<Position> cells = occupied.computeIfAbsent(scene.key(), key -> new HashSet<>());
        if (cells.size() >= Schema2CombatRules.MAX_COMBATANTS || !cells.add(cell))
            throw CampaignJson.bad("Campaign pack scene occupants exceed capacity or share a cell");
        return cell;
    }

    private static final class Builder {
        private final Manifest manifest;
        private final CampaignRuleContext rules;
        private final CampaignDomainCommands commands = new CampaignDomainCommands();
        private CampaignData.Snapshot snapshot;

        private Builder(CampaignDomainData.State initial, Manifest manifest) {
            this.manifest = manifest;
            this.rules = initial.material().restore();
            this.snapshot = new CampaignData.Snapshot(UUID.randomUUID().toString(), manifest.name(), initial);
        }

        private CampaignData.Snapshot build() {
            Map<String, UUID> nodes = new LinkedHashMap<>();
            for (Node node : manifest.nodes()) nodes.put(node.key(), apply("node-create", fields("name", node.name())));
            for (Link link : manifest.links()) {
                UUID from = nodes.get(link.from()), to = nodes.get(link.to());
                focus(CampaignSpaceData.Ref.world(from));
                apply("node-link", fields("from", from.toString(), "to", to.toString()));
                focus(CampaignSpaceData.Ref.world(to));
                apply("node-link", fields("from", to.toString(), "to", from.toString()));
            }
            Map<String, UUID> scenes = new LinkedHashMap<>();
            for (Scene scene : manifest.scenes()) scenes.put(scene.key(), buildScene(scene, nodes.get(scene.node())));
            focus(CampaignSpaceData.Ref.scene(scenes.get(manifest.openingScene())));
            return snapshot;
        }

        private UUID buildScene(Scene scene, UUID anchor) {
            focus(CampaignSpaceData.Ref.world(anchor));
            UUID sceneId = apply("scene-create", fields("name", scene.name(), "nodeId", anchor.toString(),
                    "width", Integer.toString(scene.width()), "height", Integer.toString(scene.height()), "resolution", "RULES"));

            List<Placement> positions = new ArrayList<>();
            for (Character character : manifest.characters()) {
                if (!character.scene().equals(scene.key())) continue;
                UUID subject = create(character);
                apply("position", fields("characterId", subject.toString(), "nodeId", anchor.toString()));
                positions.add(new Placement(subject, character.cell(), 0));
            }
            for (Monster monster : manifest.monsters()) {
                if (!monster.scene().equals(scene.key())) continue;
                var input = fields("name", monster.name());
                input.add("monster", CampaignDomainCodec.toJson(rules.rule("adventure.monster", monster.ruleKey())));
                positions.add(new Placement(apply("monster-create", input), monster.cell(), 1));
            }
            if (!scene.observationCells().isEmpty() || scene.withdrawalCell() != null) {
                focus(CampaignSpaceData.Ref.scene(sceneId));
                for (var marker : scene.observationCells()) combat(Command.setObservationCell(marker));
                if (scene.withdrawalCell() != null) combat(Command.setSceneExit(scene.withdrawalCell()));
            }
            if (!positions.isEmpty()) {
                focus(CampaignSpaceData.Ref.world(anchor));
                admit(sceneId, positions);
            }
            return sceneId;
        }

        private void combat(Command command) {
            var battle = CampaignSpaceCommands.currentBattle(snapshot.domains()).current();
            var input = fields("combatId", battle.combatId().toString(), "combatVersion", Long.toString(battle.version()));
            input.add("command", CampaignDomainCodec.toJson(command));
            apply("combat-command", input);
        }

        private void admit(UUID sceneId, List<Placement> positions) {
            var subjects = new JsonArray();
            for (Placement position : positions) {
                var version = CampaignSpaceCommands.position(snapshot.domains(), position.subject()).version();
                subjects.add(fields("id", position.subject().toString(), "version", Long.toString(version),
                        "x", Integer.toString(position.cell().x()), "y", Integer.toString(position.cell().y()),
                        "side", Integer.toString(position.side())));
            }
            var admission = fields("sceneId", sceneId.toString());
            admission.add("subjects", subjects);
            apply("scene-enter", admission);
        }

        private UUID create(Character character) {
            String classKey = character.classKey().startsWith("class.") ? character.classKey().substring(6) : character.classKey();
            var choices = rules.initialChoices(classKey);
            var input = fields("name", character.name(), "kind", "PC", "classKey", classKey,
                    "backgroundKey", character.background(), "raceKey", character.race());
            if (character.subrace() != null) input.addProperty("subraceKey", character.subrace());
            if (choices.fightingStyle() != null) input.addProperty("fightingStyleKey", choices.fightingStyle().ruleKey());
            if (classKey.equals("rogue")) {
                input.add("skillKeys", CampaignDomainCodec.toJson(choices.proficiencyChoices().values().iterator().next()
                        .stream().map(skill -> skill.ruleKey()).toList()));
                input.add("expertiseKeys", CampaignDomainCodec.toJson(choices.expertise().stream().map(expertise -> expertise.ruleKey()).toList()));
            }
            UUID subject = apply("character-create", input);
            for (var item : equipment(classKey)) equip(subject, item);
            if (classKey.equals("wizard")) {
                var casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
                characterCommand(subject, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                        new Schema2CharacterRuntime.SpellbookInput(casting, rules.initialWizardBook(), rules.initialWizardPrepared())));
            }
            return subject;
        }

        private static List<Equipment> equipment(String classKey) {
            return switch (classKey) {
                case "rogue" -> List.of(new Equipment("item.rapier", "MAIN_HAND"), new Equipment("item.leather", "WORN"));
                case "cleric" -> List.of(new Equipment("item.mace", "MAIN_HAND"), new Equipment("item.chain_mail", "WORN"));
                case "fighter" -> List.of(new Equipment("item.longsword", "MAIN_HAND"),
                        new Equipment("item.chain_mail", "WORN"), new Equipment("item.shield", "OFF_HAND"));
                case "wizard" -> List.of(new Equipment("item.dagger", "MAIN_HAND"));
                default -> throw CampaignJson.bad("Unknown campaign pack class template");
            };
        }

        private void equip(UUID subject, Equipment item) {
            var rule = rules.rule("equipment.item", item.key());
            UUID instance = characterCommand(subject, equipmentCommand("ITEM_ACQUIRED",
                    new Schema2CharacterRuntime.EquipmentInput(UUID.randomUUID(), rule, "CARRIED", EQUIPMENT_SOURCE)));
            characterCommand(subject, equipmentCommand("ITEM_EQUIPPED",
                    new Schema2CharacterRuntime.EquipmentInput(instance, null, item.slot(), EQUIPMENT_SOURCE)));
        }

        private static Schema2CharacterRuntime.Command equipmentCommand(String kind, Schema2CharacterRuntime.EquipmentInput item) {
            return new Schema2CharacterRuntime.Command(kind, null, 0, null, null, null,
                    Schema2CharacterRuntime.GrowthChoices.EMPTY, null, null, item, null);
        }

        private UUID characterCommand(UUID subject, Schema2CharacterRuntime.Command command) {
            var character = snapshot.domains().characters().stream().filter(row -> row.id().equals(subject)).findFirst().orElseThrow();
            var input = fields("characterId", subject.toString(), "characterVersion", Long.toString(character.history().current().version()));
            input.add("command", CampaignDomainCodec.toJson(command));
            apply("character-command", input);
            return snapshot.history().getLast().operationId();
        }

        private void focus(CampaignSpaceData.Ref target) {
            if (target.equals(snapshot.domains().space().focus().space())) return;
            var input = new JsonObject();
            input.add("target", CampaignSpaceCommands.refJson(target));
            apply("focus-set", input);
        }

        private UUID apply(String action, JsonObject input) {
            var before = snapshot.domains();
            input.add("focus", CampaignSpaceCommands.focusPayload(before));
            var actor = CampaignParticipationCommands.actualActor(before, action, input);
            UUID operation = UUID.randomUUID();
            String intent = CampaignStorageService.domainIntent(snapshot.history().size(), action, input, actor);
            var after = commands.apply(snapshot, action, input, operation, intent, sides -> {
                throw new IllegalStateException("Campaign pack preparation asked for a roll");
            }, actor);
            snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), after);
            return after.roots().getLast().subjectId();
        }
    }

    private static JsonObject fields(String... entries) {
        var object = new JsonObject();
        for (int i = 0; i < entries.length; i += 2) object.addProperty(entries[i], entries[i + 1]);
        return object;
    }
}
