package com.dndtool.service.storage;

import com.dndtool.service.Schema2CombatState.*;
import com.dndtool.service.storage.CampaignSpaceData.Ref;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.dndtool.service.storage.CampaignAdventureRun.fields;
import static com.dndtool.service.storage.CampaignSpaceFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Follow the DM's setup sheet through ordinary commands. The pack is never imported into a running game. */
final class CampaignWaterClockFixture {
    static final Path PACK = Path.of("docs/examples/water-clock.json");
    static final Path JOURNEY = Path.of("docs/examples/journey.json");
    private static final List<String> ADDITIONS = List.of("gallery", "archive", "sluice", "foundry");
    private record Resident(String name, String rule, Position cell) { }
    private static final List<Resident> STOREKEEPERS = List.of(
            new Resident("提灯工", "monster.goblin", new Position(2, 2)),
            new Resident("点尺工", "monster.goblin", new Position(7, 2)),
            new Resident("库门卫", "monster.goblin", new Position(9, 3)),
            new Resident("搬尺工", "monster.goblin", new Position(4, 6)),
            new Resident("库尾卫", "monster.goblin", new Position(8, 7)));
    private record Guest(String name, String room, Position cell) { }
    private static final List<Guest> GUESTS = List.of(
            new Guest("修钟匠禾舟", "archive", new Position(2, 7)),
            new Guest("巡渠人栎青", "archive", new Position(7, 6)),
            new Guest("山脚信使", "foundry", new Position(7, 3)));

    private final CampaignAdventureRun run;
    private final JsonObject pack;
    private final Map<String, UUID> rooms = new LinkedHashMap<>();
    final UUID hill;

    CampaignWaterClockFixture(CampaignAdventureRun run) throws IOException {
        this.run = run;
        pack = CampaignJson.read(Files.readAllBytes(PACK));
        var original = CampaignJson.read(Files.readAllBytes(JOURNEY));
        for (String key : List.of("nodes", "links", "characters", "openingScene")) assertEquals(original.get(key), pack.get(key));
        for (String key : List.of("scenes", "monsters")) {
            var base = original.getAsJsonArray(key).asList();
            assertEquals(base, pack.getAsJsonArray(key).asList().subList(0, base.size()));
        }
        assertEquals(7, pack.getAsJsonArray("scenes").size());
        assertEquals(16, pack.getAsJsonArray("monsters").size());
        assertEquals(run.state().space().scenes().size(), run.packedScenes.size());
        for (int i = 0; i < run.packedScenes.size(); i++) {
            var scene = pack.getAsJsonArray("scenes").get(i).getAsJsonObject();
            assertNull(rooms.put(scene.get("key").getAsString(), run.packedScenes.get(i)));
        }
        assertEquals(run.scene, room(pack.get("openingScene").getAsString()));
        hill = run.state().space().scene(room("hall")).nodeId();
        assertEquals(hill, run.state().space().scene(room("approach")).nodeId());
        assertNotEquals(run.anchor, hill);
    }

    UUID room(String key) { return Objects.requireNonNull(rooms.get(key), key); }

    private JsonObject description(String key) {
        return pack.getAsJsonArray("scenes").asList().stream().map(e -> e.getAsJsonObject())
                .filter(s -> s.get("key").getAsString().equals(key)).findFirst().orElseThrow();
    }

    private static Position cell(JsonObject row) {
        return new Position(row.get("x").getAsInt(), row.get("y").getAsInt());
    }

    private List<Resident> residents(String key) {
        return pack.getAsJsonArray("monsters").asList().stream().map(e -> e.getAsJsonObject())
                .filter(m -> m.get("scene").getAsString().equals(key))
                .map(m -> new Resident(m.get("name").getAsString(), m.get("ruleKey").getAsString(), cell(m))).toList();
    }

    private List<ObservationCellInput> markers(String key) {
        return description(key).getAsJsonArray("observationCells").asList().stream().map(e -> e.getAsJsonObject())
                .map(c -> new ObservationCellInput(cell(c), c.get("hideAllowed").getAsBoolean(),
                        c.get("blocksSight").getAsBoolean(), Cover.valueOf(c.get("cover").getAsString()))).toList();
    }

    private JsonObject sceneInput(String key) {
        var spec = description(key);
        assertEquals("hill", spec.get("node").getAsString());
        return fields("nodeId", hill.toString(), "resolution", "RULES", "name", spec.get("name").getAsString(),
                "width", spec.get("width").getAsString(), "height", spec.get("height").getAsString());
    }

    void extendAfterInterruption() throws IOException {
        run.send("focus-set", target(Ref.world(run.anchor)));
        var wrongNode = run.host.accessSnapshot();
        assertEquals("SPACE_ANCHOR_MISMATCH", assertThrows(StorageException.class,
                () -> run.send("scene-create", sceneInput("gallery"))).code());
        assertEquals(wrongNode, run.host.accessSnapshot());
        run.send("focus-set", target(Ref.world(hill)));
        build("gallery");
        var beforeSecond = run.host.accessSnapshot();
        var input = focused(beforeSecond.snapshot().domains(), sceneInput("archive"));
        var second = build("archive");
        var beforeFailure = run.host.accessSnapshot();
        var invalid = sceneInput("sluice");
        invalid.addProperty("width", "0");
        assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> run.send("scene-create", invalid)).code());
        assertEquals(beforeFailure, run.host.accessSnapshot());
        run.interruptAndRecover();
        assertEquals(5, run.state().space().scenes().size());
        var restored = run.host.accessSnapshot();
        var replay = run.host.domainCommand(second.requestId(), restored.epoch(), beforeSecond.revision(),
                "scene-create", input).lastCommand();
        assertTrue(replay.replayed());
        assertEquals(second.requestId(), replay.requestId());
        assertEquals(second.subjectId(), replay.subjectId());
        assertEquals(second.sequence(), replay.sequence());
        assertEquals(second.acceptedRevision(), replay.acceptedRevision());
        assertEquals(restored, run.host.accessSnapshot());
        build("sluice");
        build("foundry");
        verifyMaps(false);
    }

    private CampaignStorageService.CommandResult build(String key) {
        var result = command(run.host, "scene-create", sceneInput(key)).lastCommand();
        assertFalse(result.replayed());
        UUID id = UUID.fromString(result.subjectId());
        assertNull(rooms.put(key, id));
        run.send("focus-set", target(Ref.scene(id)));
        for (var marker : markers(key)) run.command(Command.setObservationCell(marker));
        run.command(Command.setSceneExit(cell(description(key).getAsJsonObject("withdrawalCell"))));
        run.send("focus-set", target(Ref.world(hill)));
        var actors = residents(key);
        if (!actors.isEmpty()) placeResidents(key, actors);
        return result;
    }

    private void placeResidents(String key, List<Resident> actors) {
        var subjects = new JsonArray();
        for (var resident : actors) {
            var input = fields("name", resident.name());
            input.add("monster", CampaignDomainCodec.toJson(run.rule("adventure.monster", resident.rule())));
            var id = command(run.host, "monster-create", input).lastCommand().subjectId();
            subjects.add(entry(UUID.fromString(id), resident.cell(), "1"));
        }
        admit(key, subjects);
    }

    private JsonObject entry(UUID id, Position cell, String side) {
        return fields("id", id.toString(), "version", Long.toString(run.place(id).version()), "side", side,
                "x", Integer.toString(cell.x()), "y", Integer.toString(cell.y()));
    }

    private void admit(String key, JsonArray subjects) {
        var placement = fields("sceneId", room(key).toString());
        placement.add("subjects", subjects);
        run.send("scene-enter", placement);
        run.send("focus-set", target(Ref.world(hill)));
    }

    void finishSetup() {
        run.send("focus-set", target(Ref.world(hill)));
        placeResidents("archive", STOREKEEPERS);
        var visits = new LinkedHashMap<String, JsonArray>();
        for (var guest : GUESTS) {
            var input = fields("kind", "NPC", "template", "blank", "name", guest.name());
            var id = UUID.fromString(command(run.host, "manual-create", input).lastCommand().subjectId());
            assertNull(run.place(id));
            place(run.host, id, hill);
            visits.computeIfAbsent(guest.room(), ignored -> new JsonArray()).add(entry(id, guest.cell(), "0"));
        }
        visits.forEach(this::admit);
        verifyMaps(true);
    }

    void verifyMaps(boolean staffed) {
        var state = run.state();
        assertEquals(3, state.nodes().size());
        assertEquals(7, state.space().scenes().size());
        assertEquals(10, state.space().clocks().size());
        assertEquals(staffed ? 28 : 20, state.positions().size());
        assertEquals(staffed ? GUESTS.size() : 0, state.manual().characters().size());
        for (var card : state.manual().characters()) {
            assertEquals("NPC", card.current().kind());
            var guest = GUESTS.stream().filter(g -> g.name().equals(card.current().name())).findFirst().orElseThrow();
            assertEquals(Ref.scene(room(guest.room())), run.place(card.id()).space());
            assertEquals(guest.cell(), run.place(card.id()).grid());
        }
        assertEquals(7, new HashSet<>(rooms.values()).size());
        assertEquals(staffed ? 21 : 16, state.space().monsters().size());
        assertEquals(28, state.combats().stream().mapToInt(h -> h.current().observation().cells().size()).sum());
        for (String key : ADDITIONS) {
            UUID id = room(key);
            var scene = state.space().scene(id);
            var spec = description(key);
            assertEquals(hill, scene.nodeId());
            assertEquals(spec.get("name").getAsString(), scene.name());
            assertEquals(spec.get("width").getAsInt(), scene.width());
            assertEquals(spec.get("height").getAsInt(), scene.height());
            var battle = state.combats().stream().map(h -> h.current()).filter(b -> b.combatId().equals(id)).findFirst().orElseThrow();
            assertEquals(Status.EXPLORATION, battle.status());
            assertEquals(Set.copyOf(markers(key)), Set.copyOf(battle.observation().cells()));
            assertEquals(cell(spec.getAsJsonObject("withdrawalCell")), battle.handoff().exit());
            var expected = key.equals("archive") && staffed ? STOREKEEPERS : residents(key);
            assertEquals(expected.size(), battle.combatants().size());
            var actual = new HashSet<Resident>();
            for (var actor : battle.combatants()) {
                var resident = state.space().monsters().stream().filter(m -> m.id().equals(actor.characterId())).findFirst().orElseThrow();
                actual.add(new Resident(resident.name(), resident.rule().ruleKey(), actor.position()));
            }
            assertEquals(Set.copyOf(expected), actual);
            for (int i = 1; i <= 4; i++) {
                assertFalse(CampaignSpaceCommands.occupied(state.positions(), Ref.scene(id), new Position(i, 4), null));
                assertFalse(CampaignSpaceCommands.occupied(state.positions(), Ref.scene(id), new Position(scene.width() - 1 - i, 4), null));
            }
        }
    }
}
