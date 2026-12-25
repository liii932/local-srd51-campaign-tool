package com.dndtool.service.storage;

import com.dndtool.persistence.storage.CampaignDomainRepository;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentInput;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CharacterRuntime.HealthInput;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatRules;
import com.dndtool.service.Schema2CombatState.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.storage.CampaignSpaceData.Ref;
import static org.junit.jupiter.api.Assertions.*;

class CampaignSpacesIntegrationTest {
    @TempDir Path temporary;

    @Test void twoPendingRuleScenesFreezeAndResumeAcrossOneCompleteFile() throws Exception {
        AtomicInteger dice = new AtomicInteger();
        try (var service = new CampaignStorageService(temporary.resolve("rule-spaces"), ignored -> {}, sides -> {
            dice.incrementAndGet();
            return Math.min(sides, 10);
        })) {
            CampaignRuleFixtures.create(service, "并行场景");
            UUID west = node(service, "西城门");
            UUID east = node(service, "东城门");
            focus(service, Ref.world(west));
            send(service, "node-link", object("from", west, "to", east));
            UUID a1 = fighter(service, "甲");
            UUID a2 = fighter(service, "乙");
            UUID b1 = fighter(service, "丙");
            UUID b2 = fighter(service, "丁");
            for (UUID character : List.of(a1, a2, b1, b2)) {
                place(service, character, west);
                equipSword(service, character);
            }
            UUID sceneA = scene(service, west, "西侧庭院", "RULES");
            enter(service, sceneA, a1, a2);
            var beforeMark = service.accessSnapshot();
            int beforeMarkDice = dice.get();
            var outside = Command.setObservationCell(new ObservationCellInput(new Position(8, 7), true, false, Cover.HALF));
            assertEquals("SCENE_GRID_BOUNDS", assertThrows(StorageException.class, () -> combat(service, sceneA, outside)).code());
            assertEquals(beforeMark, service.accessSnapshot());
            assertEquals(beforeMarkDice, dice.get());
            var boundaryCell = new ObservationCellInput(new Position(7, 7), true, false, Cover.HALF);
            combat(service, sceneA, Command.setObservationCell(boundaryCell));
            long placementVersion = CampaignSpaceCommands.position(state(service), a1).version();
            var direct = object("characterId", a1, "placementVersion", placementVersion, "x", 7, "y", 7);
            var ruleExploration = service.accessSnapshot();
            assertEquals("RULE_SCENE_OWNER_REQUIRED", assertThrows(StorageException.class,
                    () -> send(service, "scene-place", direct)).code());
            assertEquals(ruleExploration, service.accessSnapshot());
            combat(service, sceneA, Command.reenter(a1, List.of(a1, a2)));
            Position aDestination = openOpportunity(service, sceneA, a1);
            var rulePending = service.accessSnapshot();
            int beforeDirect = dice.get();
            assertEquals("ACTION_FLOW_BUSY", assertThrows(StorageException.class,
                    () -> send(service, "scene-place", direct)).code());
            assertEquals(rulePending, service.accessSnapshot());
            assertEquals(beforeDirect, dice.get());
            var frozenA = sceneHistory(service, sceneA);
            var frozenAClock = state(service).space().clock(Ref.scene(sceneA));
            var aBefore = character(service, a1).history();
            var stale = combatInput(service, sceneA, pass(frozenA.current()));
            stale.add("focus", CampaignSpaceCommands.focusPayload(state(service)));

            focus(service, Ref.world(west));
            travel(service, east, 3, b1, b2);
            UUID sceneB = scene(service, east, "东侧庭院", "RULES");
            enter(service, sceneB, b1, b2);
            combat(service, sceneB, Command.advanceTime(b1, 6));
            combat(service, sceneB, Command.reenter(b1, List.of(b1, b2)));
            openOpportunity(service, sceneB, b1);
            var frozenB = sceneHistory(service, sceneB);
            assertNotNull(frozenB.current().activeFlow());
            assertEquals(frozenA, sceneHistory(service, sceneA));
            assertEquals(frozenAClock, state(service).space().clock(Ref.scene(sceneA)));
            assertEquals(aBefore, character(service, a1).history());
            assertEquals(0, experiencedSeconds(service, a1));
            assertEquals(186, experiencedSeconds(service, b1));
            assertEquals(180, state(service).space().clock(Ref.world(west)).second());
            assertEquals(0, state(service).space().clock(Ref.world(east)).second());
            assertEquals(6, state(service).space().clock(Ref.scene(sceneB)).second());

            var before = service.current();
            int draws = dice.get();
            assertEquals("STALE_FOCUS", assertThrows(StorageException.class,
                    () -> send(service, "combat-command", stale)).code());
            assertEquals(draws, dice.get());
            assertEquals(before.revision(), service.current().revision());
            assertEquals(before.domain(), service.current().domain());

            String file = service.end(uuid(), before.epoch(), before.revision()).fileKey();
            var opened = service.open(file);
            assertEquals(before.domain(), opened.domain());
            assertEquals(before.history(), opened.history());
            assertEquals(draws, dice.get());
            assertEquals(Ref.scene(sceneB), state(service).space().focus().space());
            assertEquals(frozenA, sceneHistory(service, sceneA));
            assertEquals(frozenB, sceneHistory(service, sceneB));
            assertEquals(List.of(boundaryCell), sceneHistory(service, sceneA).current().observation().cells());
            assertTrue(sceneHistory(service, sceneB).current().observation().cells().isEmpty());

            focus(service, Ref.scene(sceneA));
            Battle pending = sceneHistory(service, sceneA).current();
            combat(service, sceneA, pass(pending));
            Flow closed = sceneHistory(service, sceneA).current().activeFlow();
            combat(service, sceneA, Command.continuation(a1, closed.flowKey(), closed.leafFrameKey(),
                    closed.windows().getLast().windowKey()));
            Battle resumed = sceneHistory(service, sceneA).current();
            assertNull(resumed.activeFlow());
            assertEquals(aDestination, CampaignSpaceCommands.position(state(service), a1).grid());
            assertEquals(frozenB, sceneHistory(service, sceneB));
            assertEquals(6, state(service).space().clock(Ref.scene(sceneB)).second());

            combat(service, sceneA, Command.action(Kind.END_COMBAT, resumed.activeActor()));
            combat(service, sceneA, Command.exploreMove(a1, List.of(new Position(1, 1))));
            assertEquals(Status.EXPLORATION, sceneHistory(service, sceneA).current().status());
            assertEquals(new Position(1, 1), CampaignSpaceCommands.position(state(service), a1).grid());
            var leaving = new JsonObject();
            leaving.add("subjects", subjects(service, a1, a2));
            send(service, "scene-leave", leaving);
            assertEquals(Ref.world(west), state(service).space().focus().space());
            assertEquals(Ref.world(west), CampaignSpaceCommands.position(state(service), a1).space());
            assertTrue(sceneHistory(service, sceneA).current().combatants().isEmpty());
            assertEquals(frozenB, sceneHistory(service, sceneB));
        }
    }

    @Test void aPendingReactionContinuesAcrossTheCutWithItsOriginalDiceAndWindow() throws Exception {
        UUID actor, room;
        Position destination;
        CampaignData.Snapshot snapshot;
        try (var service = new CampaignStorageService(temporary.resolve("window"), ignored -> {}, sides -> Math.min(10, sides))) {
            CampaignRuleFixtures.create(service, "卷末反应");
            UUID world = CampaignSpaceFixtures.world(service, "桥头");
            actor = fighter(service, "甲");
            UUID enemy = fighter(service, "乙");
            for (UUID subject : List.of(actor, enemy)) {
                place(service, subject, world);
                equipSword(service, subject);
            }
            room = scene(service, world, "桥", "RULES");
            enter(service, room, actor, enemy);
            combat(service, room, Command.reenter(actor, List.of(actor, enemy)));
            destination = openOpportunity(service, room, actor);
            snapshot = service.accessSnapshot().snapshot();
        }
        var commands = new CampaignDomainCommands();
        while (snapshot.history().size() < CampaignVolumes.ROOTS) {
            var state = commands.apply(snapshot, "note", object("text", "等待决定"), UUID.randomUUID(),
                    sides -> fail("Unexpected die"));
            snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state);
        }
        var volume = CampaignJournal.volumes(snapshot.history()).getFirst();
        assertTrue(CampaignVolumes.open(volume).stream().anyMatch(root -> !root.rolls().isEmpty()));
        var pending = CampaignSpaceCommands.currentBattle(snapshot.domains()).current();
        var codec = new CampaignCodec();
        var document = new CampaignData.Document(uuid(), snapshot);
        var file = codec.encode(document);
        var replay = new CampaignReplay(new CampaignReplay.Source(snapshot), null,
                new CampaignDomainCommands(), new CampaignResultProof(), null);
        assertEquals(snapshot, replay.run());

        // Format 4 binds the entire derived event sequence. Its old result must survive the new cut.
        var legacy = CampaignJson.read(file);
        legacy.addProperty("formatVersion", 4);
        var flat = CampaignArchiveFixture.archive(CampaignDomainCodec.toJson(snapshot.domains()).getAsJsonObject());
        flat.remove("volumes");
        legacy.add("domains", flat);
        assertEquals(document, codec.decode(CampaignArchiveFixture.seal(legacy)));

        try (var service = new CampaignStorageService(temporary.resolve("window-next"), ignored -> {},
                sides -> fail("Restoring or continuing an accepted reaction must not reroll"))) {
            service.importFile(file);
            service.open(document.fileKey());
            var before = state(service);
            assertEquals(pending, sceneHistory(service, room).current());
            var old = sceneHistory(service, room).events().getFirst().operationId();
            var loads = CampaignJournal.pageLoads(before);
            combat(service, room, pass(pending));
            var closed = sceneHistory(service, room).current().activeFlow();
            combat(service, room, Command.continuation(actor, closed.flowKey(), closed.leafFrameKey(),
                    closed.windows().getLast().windowKey()));
            assertNull(sceneHistory(service, room).current().activeFlow());
            assertEquals(destination, CampaignSpaceCommands.position(state(service), actor).grid());
            assertEquals(loads, CampaignJournal.pageLoads(before));
            assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(StorageException.class,
                    () -> send(service, old.toString(), "note", object("text", "旧卷操作"))).code());
            var after = service.accessSnapshot();
            var key = service.end(uuid(), after.epoch(), after.revision()).fileKey();
            service.open(key);
            assertEquals(after.snapshot(), service.accessSnapshot().snapshot());
            assertEquals(volume, CampaignJournal.volumes(state(service).roots()).getFirst());
        }
    }

    @Test void dmTravelAdvancesSourceAndMixedCardsUseTheSameGrid() throws Exception {
        try (var service = new CampaignStorageService(temporary.resolve("dm-spaces"), ignored -> {},
                sides -> { throw new AssertionError("DM adjudication drew a d" + sides); })) {
            CampaignRuleFixtures.create(service, "旅途和裁定");
            UUID west = node(service, "村口");
            UUID east = node(service, "桥头");
            focus(service, Ref.world(east));
            UUID scene = scene(service, east, "桥上遭遇", "DM");
            focus(service, Ref.scene(scene));
            send(service, "space-time", object("minutes", 2, "adjudication", "守桥人已经等了两分钟"));
            var background = state(service).space().clock(Ref.scene(scene));
            focus(service, Ref.world(west));
            send(service, "node-link", object("from", west, "to", east));
            UUID traveler = fighter(service, "行者");
            UUID witness = fighter(service, "留守者");
            place(service, traveler, west);
            place(service, witness, west);
            travel(service, east, 13, traveler);
            assertEquals(Ref.world(east), CampaignSpaceCommands.position(state(service), traveler).space());
            assertEquals(Ref.world(west), CampaignSpaceCommands.position(state(service), witness).space());
            assertEquals(780, state(service).space().clock(Ref.world(west)).second());
            assertEquals(0, state(service).space().clock(Ref.world(east)).second());
            assertEquals(780, experiencedSeconds(service, traveler));
            assertEquals(780, experiencedSeconds(service, witness));
            assertEquals(background, state(service).space().clock(Ref.scene(scene)));

            UUID manual = send(service, "manual-create", object("name", "向导", "kind", "NPC", "template", "blank"));
            place(service, manual, east);
            enter(service, scene, traveler, manual);
            send(service, "scene-mode", object("mode", "COMBAT"));
            assertEquals("COMBAT", state(service).space().scene(scene).mode());
            assertTrue(state(service).combats().isEmpty());
            var blocked = object("characterId", manual, "version", CampaignSpaceCommands.position(state(service), manual).version(),
                    "minutes", 0, "adjudication", "向导试图穿过行者所在格位");
            blocked.add("path", path(1, 1));
            assertEquals("SCENE_PATH_INVALID", assertThrows(StorageException.class, () -> send(service, "space-move", blocked)).code());
            assertEquals(new Position(2, 1), CampaignSpaceCommands.position(state(service), manual).grid());
            var movement = object("characterId", manual, "version", CampaignSpaceCommands.position(state(service), manual).version(),
                    "minutes", 1, "adjudication", "向导走到桥栏观察");
            movement.add("path", path(2, 2));
            send(service, "space-move", movement);
            assertEquals(new Position(1, 1), CampaignSpaceCommands.position(state(service), traveler).grid());
            assertEquals(new Position(2, 2), CampaignSpaceCommands.position(state(service), manual).grid());
            assertEquals(background.second() + 60, state(service).space().clock(Ref.scene(scene)).second());
            assertEquals(840, experiencedSeconds(service, traveler));
            assertEquals(780, experiencedSeconds(service, witness));
            send(service, "scene-mode", object("mode", "EXPLORATION"));
            assertEquals("EXPLORATION", state(service).space().scene(scene).mode());
        }
    }

    @Test void departureRevisitAndFinalDepartureFitTheExactFileAndNodeMargin() throws Exception {
        try (var service = new CampaignStorageService(temporary.resolve("margin"), ignored -> {},
                sides -> { throw new AssertionError("A transfer requested a die"); })) {
            CampaignRuleFixtures.create(service, "临界交接");
            UUID world = node(service, "渡口");
            focus(service, Ref.world(world));
            UUID scene = scene(service, world, "河岸", "RULES");
            UUID first = fighter(service, "甲"), second = fighter(service, "乙");
            place(service, first, world);
            place(service, second, world);
            enter(service, scene, first, second);
            combat(service, scene, Command.action(Kind.DROP_PRONE, first));
            send(service, "note", object("text", "出发前"));
            var start = service.accessSnapshot().snapshot();
            combat(service, scene, Command.action(Kind.STAND_UP, first));
            leavePair(service, first, second);
            enter(service, scene, first, second);
            leavePair(service, first, second);
            var end = service.accessSnapshot().snapshot();

            var codec = new CampaignCodec();
            var key = uuid();
            byte[] from = codec.encode(new CampaignData.Document(key, start));
            byte[] to = codec.encode(new CampaignData.Document(key, end));
            long bytes = to.length - from.length;
            long nodes = CampaignJson.countNodes(CampaignJson.read(to), 0) - CampaignJson.countNodes(CampaignJson.read(from), 0);
            var proof = new CampaignResultProof();
            proof.finish(start.domains(), null);
            var commands = new CampaignDomainCommands();
            // Handoff is a submission gate, independent of how much of the file was replayed.
            for (var base : new CampaignData.Snapshot[] { null, start }) {
                var candidate = codec.prepare(start, base, commands);
                assertEquals(from.length, candidate.bytes());
                CampaignHandoff.check(candidate, commands);
                CampaignHandoff.check(candidate, commands);
                assertEquals(start, candidate.snapshot());
                assertEquals(from.length, codec.capacity(candidate.snapshot()).fileBytes().used());
            }
            CampaignHandoff.check(start, commands, proof, bytes, nodes);
            var shortBytes = assertThrows(StorageException.class,
                    () -> CampaignHandoff.check(start, commands, proof, bytes - 1, nodes));
            var shortNodes = assertThrows(StorageException.class,
                    () -> CampaignHandoff.check(start, commands, proof, bytes, nodes - 1));
            assertEquals(CampaignLimit.FILE_BYTES, shortBytes.excess().metric());
            assertEquals(CampaignLimit.FILE_NODES, shortNodes.excess().metric());
            for (var failure : List.of(shortBytes, shortNodes)) {
                assertEquals("HANDOFF_CAPACITY", failure.code());
                assertEquals(1, failure.excess().required() - failure.excess().limit());
                assertEquals("SAVE_CAPACITY", assertInstanceOf(StorageException.class, failure.getCause()).code());
            }
            CampaignHandoff.check(end, commands, proof, 0, 0);
            assertEquals(end, service.accessSnapshot().snapshot());
        }
    }

    @Test void denseSceneHistoryCrossesTheRowBudgetAndSealsByBytesBeforeTheEventLimit() throws Exception {
        UUID first, second, room;
        CampaignData.Snapshot snapshot;
        try (var service = new CampaignStorageService(temporary.resolve("terrain-start"))) {
            CampaignRuleFixtures.create(service, "反复修订地形");
            var world = CampaignSpaceFixtures.world(service, "起点");
            first = fighter(service, "甲");
            second = fighter(service, "乙");
            place(service, first, world);
            place(service, second, world);
            room = send(service, "scene-create", object("nodeId", world, "name", "林地",
                    "width", 16, "height", 8, "resolution", "RULES"));
            enter(service, room, first, second);
            snapshot = service.accessSnapshot().snapshot();
        }
        // Replacing the terrain list makes a dense legal event without thousands of movement commands.
        var commands = new CampaignDomainCommands();
        for (int pass = 0; pass < 5; pass++) for (int cell = 0; cell < 128; cell++) {
            var state = snapshot.domains();
            var position = new Position(cell % 16, cell / 16);
            var edit = Command.setObservationCell(new ObservationCellInput(position, true, false,
                    pass % 2 == 0 ? Cover.NONE : Cover.HALF));
            var input = object("combatId", room, "combatVersion", CampaignSpaceCommands.currentBattle(state).current().version());
            input.add("command", CampaignDomainCodec.toJson(edit));
            var next = commands.apply(snapshot, "combat-command", CampaignSpaceFixtures.focused(state, input),
                    UUID.randomUUID(), sides -> fail("Unexpected terrain die"));
            snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), next);
        }
        var scene = CampaignSpaceCommands.currentBattle(snapshot.domains());
        long total = scene.events().stream().mapToLong(Schema2CombatHistory::eventFactCount).sum();
        assertTrue(total > Schema2CombatHistory.MAX_SEGMENT_ROWS);
        var file = new CampaignData.Document(uuid(), snapshot);
        var home = temporary.resolve("terrain-continued");
        try (var service = new CampaignStorageService(home)) {
            service.importFile(new CampaignCodec().encode(file));
            service.open(file.fileKey());
            assertEquals(snapshot, service.accessSnapshot().snapshot());
            var db = home.resolve("runs").resolve(service.status().runId()).resolve("run.db");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                    var sql = connection.createStatement();
                    var result = sql.executeQuery("""
                            SELECT sum(child_rows), max(child_rows), max(last_version-first_version+1),
                                   max(length(CAST(document AS BLOB))) FROM combat_archive
                            """)) {
                assertTrue(result.next());
                assertTrue(result.getLong(1) > 0 && result.getLong(1) < total);
                assertTrue(result.getLong(2) <= Schema2CombatHistory.MAX_SEGMENT_ROWS);
                assertTrue(result.getInt(3) < 256);
                assertTrue(result.getInt(4) <= 1024 * 1024);
            }
            var repository = new CampaignDomainRepository();
            var expected = repository.project(snapshot.domains(), null);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                    var sql = connection.createStatement()) {
                for (var mutation : List.of(
                        "DELETE FROM combat_archive",
                        "UPDATE combat_archive SET child_rows=child_rows-1",
                        "UPDATE combat_archive SET last_version=last_version-1",
                        "UPDATE combat_archive SET document=document||char(10)")) {
                    sql.execute("BEGIN IMMEDIATE");
                    try {
                        assertTrue(sql.executeUpdate(mutation) > 0);
                        assertThrows(SQLException.class, () -> repository.read(connection), mutation);
                        assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class,
                                () -> repository.verify(connection, expected)).code(), mutation);
                    } finally {
                        sql.execute("ROLLBACK");
                    }
                }
            }
            combat(service, room, Command.exploreMove(first, List.of(new Position(1, 2))));
            var continued = sceneHistory(service, room);
            assertEquals(scene.current().version() + 1, continued.current().version());
            assertEquals(scene.events(), continued.events().subList(0, scene.events().size()));
            assertEquals(6, experiencedSeconds(service, second));
        }
    }

    @Test void oneLargeSceneActionGetsOneAllowanceAcrossReplayResumeAndRollover() throws Exception {
        CampaignData.Snapshot start;
        UUID room;
        UUID[] party = new UUID[10];
        try (var service = new CampaignStorageService(temporary.resolve("many-clocks"))) {
            CampaignRuleFixtures.create(service, "多人计时");
            var world = CampaignSpaceFixtures.world(service, "出发点");
            for (int i = 0; i < party.length; i++) {
                party[i] = fighter(service, "同伴" + i);
                place(service, party[i], world);
            }
            room = scene(service, world, "营地", "RULES");
            var selection = subjects(service, party);
            for (int i = 0; i < party.length; i++) {
                var row = selection.get(i).getAsJsonObject();
                row.addProperty("x", Integer.toString(i % 5));
                row.addProperty("y", Integer.toString(i / 5));
                row.addProperty("side", "0");
            }
            var enter = object("sceneId", room);
            enter.add("subjects", selection);
            send(service, "scene-enter", enter);
            start = service.accessSnapshot().snapshot();
        }
        var commands = new CampaignDomainCommands();
        while (start.history().size() < CampaignVolumes.ROOTS - 1) {
            var next = commands.apply(start, "note", object("text", "准备"), UUID.randomUUID(), sides -> fail());
            start = new CampaignData.Snapshot(start.campaignId(), start.name(), next);
        }
        var before = new CampaignResultProof();
        before.finish(start.domains(), null);
        var input = object("combatId", room, "combatVersion", CampaignSpaceCommands.currentBattle(start.domains()).current().version());
        input.add("command", CampaignDomainCodec.toJson(Command.advanceTime(party[0], 6)));
        var next = commands.bind(start, "combat-command", CampaignSpaceFixtures.focused(start.domains(), input),
                UUID.randomUUID(), start.history().getLast().revision() + 1, sides -> fail(), null).execute();
        var root = next.roots().getLast();
        assertEquals(party.length, root.characterOperations().size());
        long deltas = CampaignEventDocument.encode(CampaignSpaceCommands.currentBattle(next).events().getLast()).length;
        for (var card : next.characters()) deltas += CampaignEventDocument.encode(card.history().events().getLast()).length;
        assertTrue(deltas > CampaignReplayBudget.EVENTS_PER_ROOT);
        var expected = before.usage().append(CampaignDomainCodec.encode(root).length + 1, deltas);
        assertEquals(deltas - CampaignReplayBudget.EVENTS_PER_ROOT, expected.extraEvents() - before.usage().extraEvents());
        var extended = before.continuation(next);
        assertEquals(expected, extended.usage());
        var hydrated = new CampaignResultProof();
        assertEquals(extended.finish(next, null), hydrated.finish(next, null));
        assertEquals(expected, hydrated.usage());

        // The engine may carry its operation indexes through the exact cut it just produced.
        var cut = CampaignJournal.seal(start.campaignId(), start.name(), next, extended, null);
        var hotActor = next.characters().getFirst().history().events();
        var hotScene = CampaignSpaceCommands.currentBattle(next).events();
        var sealedActor = cut.characters().getFirst().history();
        assertEquals(hotActor.size(), CampaignJournal.CHECKPOINTS.sharedPrefix(hotActor, sealedActor.events()));
        assertEquals(hotScene.size(), CampaignJournal.CHECKPOINTS.sharedPrefix(hotScene,
                CampaignSpaceCommands.currentBattle(cut).events()));
        assertEquals(Schema2CharacterRuntime.MAX_HISTORY_CHILD_ROWS, sealedActor.remainingRows());
        input.addProperty("combatVersion", Long.toString(CampaignSpaceCommands.currentBattle(cut).current().version()));
        var tick = commands.apply(new CampaignData.Snapshot(start.campaignId(), start.name(), cut),
                "combat-command", CampaignSpaceFixtures.focused(cut, input), UUID.randomUUID(), sides -> fail());
        var advanced = tick.characters().getFirst().history();
        assertEquals(hotActor.size(), CampaignJournal.CHECKPOINTS.sharedPrefix(hotActor, advanced.events()));
        assertEquals(sealedActor.remainingRows() - Schema2CharacterRuntime.CLOCK_ROWS, advanced.remainingRows());
        assertEquals(0, CampaignJournal.pageLoads(tick));

        var source = new CampaignReplay.Source(new CampaignData.Snapshot(start.campaignId(), start.name(), next));
        var replay = new CampaignReplay(source, null, new CampaignDomainCommands(), new CampaignResultProof(), null);
        var sealed = replay.run();
        // Identical root IDs and end states after a separate replay do not certify the cut.
        assertEquals(0, CampaignJournal.CHECKPOINTS.sharedPrefix(hotActor,
                sealed.domains().characters().getFirst().history().events()));
        assertEquals(0, CampaignJournal.CHECKPOINTS.sharedPrefix(hotScene,
                CampaignSpaceCommands.currentBattle(sealed.domains()).events()));
        assertEquals(1, CampaignJournal.volumes(sealed.history()).size());
        assertEquals(expected, replay.proof.usage());
        var resumed = new CampaignResultProof();
        resumed.finish(sealed.domains(), null);
        assertEquals(expected, resumed.usage());
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(StorageException.class,
                () -> commands.apply(sealed, "note", object("text", "重复"),
                        root.characterOperations().getFirst(), sides -> fail())).code());
        assertEquals(0, CampaignJournal.pageLoads(sealed.domains()));
    }

    @Test void longExplorationRetainsEveryClockAndRouteWithoutFillingTheActionQueue() throws Exception {
        UUID first, second, room;
        CampaignData.Snapshot snapshot;
        try (var service = new CampaignStorageService(temporary.resolve("route-start"))) {
            CampaignRuleFixtures.create(service, "连续探索");
            UUID world = CampaignSpaceFixtures.world(service, "起点");
            first = fighter(service, "甲");
            second = fighter(service, "乙");
            place(service, first, world);
            place(service, second, world);
            room = scene(service, world, "石桥", "RULES");
            enter(service, room, first, second);
            snapshot = service.accessSnapshot().snapshot();
        }
        var commands = new CampaignDomainCommands();
        // The next live command will seal the second campaign volume, cutting every history together.
        int steps = 2 * CampaignVolumes.ROOTS - 1 - snapshot.history().size();
        int sceneSize = steps + CampaignSpaceCommands.currentBattle(snapshot.domains()).events().size();
        var codec = new CampaignCodec();
        long baseline = codec.validateFileBudget(snapshot);
        var initialProof = new CampaignResultProof();
        initialProof.finish(snapshot.domains(), null);
        for (int step = 1; step <= steps; step++) {
            var previous = snapshot.domains();
            var history = CampaignSpaceCommands.currentBattle(previous);
            var input = object("combatId", room, "combatVersion", history.current().version());
            var path = List.of(new Position(1, 1 + step % 2));
            input.add("command", CampaignDomainCodec.toJson(Command.exploreMove(first, path)));
            var next = commands.apply(snapshot, "combat-command", CampaignSpaceFixtures.focused(previous, input),
                    UUID.randomUUID(), sides -> fail("Unexpected exploration die"));
            snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), next);
            var current = CampaignSpaceCommands.currentBattle(next);
            assertTrue(current.current().flows().isEmpty());
            assertEquals(path, current.events().getLast().resolution().explorationMovement().path());
            assertEquals(2, current.events().getLast().characterOperations().size());
            var audit = next.roots().getLast().space();
            assertEquals(1, audit.beforePositions().size());
            assertEquals(first, audit.afterPositions().getFirst().characterId());
            assertEquals(1, audit.after().clocks().size());
            assertTrue(audit.after().scenes().isEmpty());
            assertTrue(audit.before().monsters().isEmpty());
        }
        var document = new CampaignData.Document(uuid(), snapshot);
        byte[] file = codec.encode(document);
        assertEquals(file.length, codec.validateFileBudget(snapshot));
        assertTrue(file.length - baseline < steps * 3200L);
        var proof = new CampaignResultProof();
        proof.finish(snapshot.domains(), null);
        assertTrue(proof.expandedBytes() - initialProof.expandedBytes() < steps * 16_384L);
        // Leaving seals the hot tail. Re-entering and leaving again fit even without spare
        // file bytes or JSON nodes, and simulation must not publish the speculative cut.
        assertEquals(2 * CampaignVolumes.ROOTS - 1, snapshot.history().size());
        CampaignHandoff.check(snapshot, commands, proof, 0, 0);
        assertEquals(1, CampaignJournal.volumes(snapshot.history()).size());
        var cardHistory = snapshot.domains().characters().getFirst().history();
        assertEquals(steps + 1, cardHistory.events().size());
        assertEquals((CampaignVolumes.ROOTS - 1) * Schema2CharacterRuntime.CLOCK_ROWS,
                Schema2CharacterRuntime.MAX_HISTORY_CHILD_ROWS - cardHistory.remainingRows());
        var forged = CampaignJson.read(file);
        var delta = forged.getAsJsonObject("domains").getAsJsonArray("roots").asList().getLast()
                .getAsJsonObject().getAsJsonObject("space");
        delta.getAsJsonArray("beforePositions").remove(0);
        assertEquals("INVALID_FILE", assertThrows(StorageException.class,
                () -> codec.decode(CampaignArchiveFixture.seal(forged))).code());
        var home = temporary.resolve("route-continued");
        var afterWrite = new AtomicReference<Runnable>();
        try (var service = new CampaignStorageService(home, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE) {
                var check = afterWrite.getAndSet(null);
                if (check != null) check.run();
            }
        })) {
            service.importFile(file);
            var opened = service.open(document.fileKey());
            assertEquals(snapshot, service.accessSnapshot().snapshot());
            var route = sceneHistory(service, room);
            var openedState = service.accessSnapshot().snapshot().domains();
            long initialLoads = CampaignJournal.pageLoads(openedState);
            service.current();
            assertEquals(initialLoads, CampaignJournal.pageLoads(openedState));
            var host = opened.domain().getAsJsonArray("characters").get(0).getAsJsonObject()
                    .getAsJsonObject("history").getAsJsonArray("events").asList().getLast().getAsJsonObject();
            assertEquals(steps - 1, host.get("before").getAsInt());
            assertEquals(Set.of("characterId", "rest", "version"), host.getAsJsonObject("after").keySet());
            assertEquals(sceneSize, route.events().size());
            assertEquals(8, opened.domain().getAsJsonArray("roots").size());
            assertEquals(snapshot.history().size(), opened.domain().get("eventTail").getAsInt());
            var run = service.status().runId();
            var newer = service.historyPage(run, opened.epoch(), opened.revision(), 0, false);
            assertEquals(100, newer.getAsJsonArray("roots").size());
            var capacity = newer.getAsJsonObject("capacity");
            assertEquals(1, capacity.get("volumes").getAsInt());
            assertEquals(255, capacity.get("openRoots").getAsInt());
            assertEquals(file.length, capacity.getAsJsonObject("fileBytes").get("used").getAsLong());
            long replayBytes = snapshot.history().stream().mapToLong(root -> CampaignDomainCodec.encode(root).length + 1).sum();
            assertEquals(replayBytes, capacity.getAsJsonObject("replayBytes").get("used").getAsLong());
            assertEquals(proof.expandedBytes(), capacity.getAsJsonObject("expandedBytes").get("used").getAsLong());
            long cursor = newer.get("olderBefore").getAsLong();
            assertEquals(snapshot.history().size() - 99, cursor);
            var page = service.historyPage(run, opened.epoch(), opened.revision(), cursor, false);
            assertEquals(capacity, page.get("capacity"));
            assertEquals(cursor - 1, page.getAsJsonArray("roots").asList().getLast().getAsJsonObject().get("sequence").getAsLong());
            var scenePage = page.getAsJsonArray("combats").get(0).getAsJsonObject();
            assertEquals(100, scenePage.getAsJsonArray("events").size());
            for (var entry : scenePage.getAsJsonArray("events")) {
                var event = entry.getAsJsonObject();
                var resolution = event.getAsJsonObject("resolution");
                assertFalse(resolution.getAsJsonObject("explorationMovement").has("path"));
                assertEquals(1, event.getAsJsonObject("command").getAsJsonArray("path").size());
                assertEquals(Set.of(first.toString()), resolution.getAsJsonObject("after").getAsJsonObject("combatants").keySet());
            }
            assertEquals(1, scenePage.getAsJsonObject("bases").size());
            assertEquals(1, page.getAsJsonArray("characters").get(0).getAsJsonObject()
                    .getAsJsonObject("history").getAsJsonObject("bases").size());
            int visited = 100;
            while (cursor != 0) {
                var priorPage = service.historyPage(run, opened.epoch(), opened.revision(), cursor, false);
                for (var root : priorPage.getAsJsonArray("roots").asList().reversed())
                    assertEquals(snapshot.history().get(snapshot.history().size() - ++visited).operationId().toString(),
                            root.getAsJsonObject().get("operationId").getAsString());
                cursor = priorPage.get("olderBefore").getAsLong();
            }
            assertEquals(snapshot.history().size(), visited);
            assertEquals(snapshot, service.accessSnapshot().snapshot());
            assertStoredMovement(home, service, snapshot, room, steps);
            assertEquals(steps, route.events().stream().filter(e -> e.resolution().explorationMovement() != null).count());
            assertEquals(new Position(1, 2), route.events().stream().filter(e -> e.command().kind() == Kind.EXPLORATION_MOVE)
                    .findFirst().orElseThrow().resolution().explorationMovement().path().getFirst());
            for (UUID id : List.of(first, second)) {
                var history = character(service, id).history();
                assertEquals(steps, history.current().version());
                assertEquals(steps * 6, experiencedSeconds(service, id));
                assertEquals(steps, history.events().stream().filter(e -> e.kind().equals("COMBAT_TIME_ADVANCED")).count());
            }
            var destination = new Position(1, 1 + (steps + 1) % 2);
            var stale = combatInput(service, room, Command.exploreMove(first, List.of(destination)));
            var beforeMove = service.accessSnapshot().snapshot().domains();
            long loads = CampaignJournal.pageLoads(beforeMove);
            // The command and SQL cut need no cold pages. The response can then fetch recent feedback.
            afterWrite.set(() -> assertEquals(loads, CampaignJournal.pageLoads(beforeMove)));
            combat(service, room, Command.exploreMove(first, List.of(destination)));
            var accepted = service.accessSnapshot();
            assertNull(afterWrite.get());
            assertEquals("STALE_REVISION", assertThrows(StorageException.class, () ->
                    service.historyPage(run, opened.epoch(), opened.revision(), 0, false)).code());
            var sealed = service.historyPage(run, accepted.epoch(), accepted.revision(), 0, true).getAsJsonObject("capacity");
            assertEquals(2, sealed.get("volumes").getAsInt());
            assertEquals(0, sealed.get("openRoots").getAsInt());
            assertTrue(sealed.getAsJsonObject("fileBytes").get("used").getAsLong() < file.length);
            assertTrue(sealed.getAsJsonObject("replayBytes").get("used").getAsLong() > replayBytes);
            var postCut = new CampaignResultProof();
            postCut.finish(accepted.snapshot().domains(), null);
            assertTrue(postCut.usage().eventBytes() > proof.usage().eventBytes());
            assertEquals(postCut.expandedBytes(), sealed.getAsJsonObject("expandedBytes").get("used").getAsLong());
            assertTrue(sealed.getAsJsonObject("activeBytes").get("used").getAsLong()
                    < capacity.getAsJsonObject("activeBytes").get("used").getAsLong());
            // Browsing a distant page evicts the latest event pages. The visible feedback
            // still belongs to this exact sealed history and must not reload those pages.
            var feedback = service.current().domain();
            long beforeBrowse = CampaignJournal.pageLoads(accepted.snapshot().domains());
            service.historyPage(run, accepted.epoch(), accepted.revision(), 101, false);
            long afterBrowse = CampaignJournal.pageLoads(accepted.snapshot().domains());
            assertTrue(afterBrowse > beforeBrowse);
            assertEquals(feedback, service.current().domain());
            assertEquals(afterBrowse, CampaignJournal.pageLoads(accepted.snapshot().domains()));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + home.resolve("runs").resolve(run).resolve("run.db"));
                    var sql = connection.createStatement();
                    var result = sql.executeQuery("""
                            SELECT count(*), max(last_sequence), (SELECT count(*) FROM combat_event),
                                   (SELECT count(*) FROM characters_runtime_event), (SELECT count(*) FROM history_runtime_root),
                                   (SELECT count(*) FROM combat_archive) FROM history_runtime_volume
                            """)) {
                assertTrue(result.next());
                assertEquals(2, result.getInt(1));
                assertEquals(2 * CampaignVolumes.ROOTS, result.getLong(2));
                assertEquals(0, result.getInt(3));
                assertEquals(0, result.getInt(4));
                assertEquals(0, result.getInt(5));
                assertEquals(0, result.getInt(6));
            }
            assertEquals("STALE_COMBAT", assertThrows(StorageException.class,
                    () -> send(service, "combat-command", stale)).code());
            assertEquals(accepted, service.accessSnapshot());
            snapshot = accepted.snapshot();
        }
        try (var service = new CampaignStorageService(home)) {
            service.recover(service.status().residualRunIds().getFirst());
            assertEquals(snapshot, service.accessSnapshot().snapshot());
            leavePair(service, first, second);
            enter(service, room, first, second);
            combat(service, room, Command.advanceTime(second, 6));
            assertEquals((steps + 2) * 6, experiencedSeconds(service, first));
            var latest = service.accessSnapshot();
            service.open(service.end(uuid(), latest.epoch(), latest.revision()).fileKey());
            assertEquals(latest.snapshot(), service.accessSnapshot().snapshot());
        }
    }

    private static void assertStoredMovement(Path home, CampaignStorageService service, CampaignData.Snapshot snapshot,
            UUID scene, int steps) throws Exception {
        var repository = new CampaignDomainRepository();
        var expected = repository.project(snapshot.domains(), null);
        var db = home.resolve("runs").resolve(service.status().runId()).resolve("run.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var sql = connection.createStatement()) {
            var readback = repository.read(connection);
            assertEquals(snapshot.domains(), readback);
            var input = object("combatId", scene, "combatVersion", CampaignSpaceCommands.currentBattle(readback).current().version());
            input.add("command", CampaignDomainCodec.toJson(Command.exploreMove(
                    CampaignSpaceCommands.currentBattle(readback).events().getLast().command().actorId(),
                    List.of(new Position(1, 1 + (steps + 1) % 2)))));
            var next = new CampaignDomainCommands().apply(snapshot, "combat-command",
                    CampaignSpaceFixtures.focused(readback, input), UUID.randomUUID(), sides -> fail("Unexpected die"));
            var candidate = repository.project(next, expected);
            sql.execute("BEGIN IMMEDIATE");
            try {
                var plan = com.dndtool.persistence.storage.StorageSchemaCatalog.bundled().plan(Set.of("runtime"));
                repository.applyChanges(connection, plan, expected, candidate);
                repository.verify(connection, candidate);
                assertEquals(next, repository.read(connection));
            } finally {
                sql.execute("ROLLBACK");
            }
            repository.verify(connection, expected);
            var event = readback.combats().stream().filter(h -> h.current().combatId().equals(scene))
                    .findFirst().orElseThrow().events().getLast();
            var change = event.resolution().healthChanges().getFirst();
            var events = readback.characters().stream().filter(c -> c.id().equals(change.characterId()))
                    .findFirst().orElseThrow().history().events();
            assertSame(events.get(steps - 1).after(), change.before());
            assertSame(events.get(steps).after(), change.after());
            var row = CampaignJson.read(CampaignEventDocument.encode(event));
            var outcome = row.getAsJsonObject("resolution");
            assertFalse(outcome.getAsJsonObject("explorationMovement").has("path"));
            assertEquals(1, outcome.getAsJsonObject("after").getAsJsonObject("combatants").size());
            assertSame(event.before().combatants().stream().filter(actor -> !actor.characterId().equals(event.command().actorId()))
                    .findFirst().orElseThrow(), event.after().combatants().stream().filter(actor ->
                    !actor.characterId().equals(event.command().actorId())).findFirst().orElseThrow());
            assertEquals(10, Schema2CombatHistory.eventFactCount(event));
            var ref = outcome.getAsJsonArray("healthChanges").get(0).getAsJsonObject();
            assertEquals(Set.of("characterId", "version"), ref.getAsJsonObject("after").keySet());
            var other = readback.characters().stream().map(c -> c.id()).filter(id -> !id.equals(change.characterId()))
                    .findFirst().orElseThrow();
            for (var mutation : List.of(
                    "DELETE FROM history_runtime_volume",
                    "UPDATE history_runtime_head SET event_tail=event_tail+1",
                    "UPDATE history_runtime_volume SET last_sequence=last_sequence-1",
                    "UPDATE history_runtime_volume SET document=document||char(10)",
                    "UPDATE history_runtime_volume SET document=json_set(document,'$.checkpoint',lower(hex(zeroblob(32))))",
                    "UPDATE characters_runtime_event SET document=json_set(document,'$.before','0') WHERE version=" + steps,
                    "UPDATE combat_event SET document=json_set(document,'$.resolution.healthChanges[0].after.characterId','"
                            + other + "') WHERE version=" + event.after().version(),
                    "UPDATE combat_event SET document=json_set(document,'$.resolution.healthChanges[0].after.version','1')"
                            + " WHERE version=" + event.after().version())) {
                sql.execute("BEGIN IMMEDIATE");
                try {
                    assertTrue(sql.executeUpdate(mutation) > 0);
                    assertThrows(SQLException.class, () -> repository.read(connection), mutation);
                    assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class,
                            () -> repository.verify(connection, expected)).code());
                } finally {
                    sql.execute("ROLLBACK");
                }
            }
        }
    }

    @Test void splitHistoriesRejectMissingReorderedAndCrossOwnerRowsOnHotAndColdReads() throws Exception {
        Path home = temporary.resolve("scene-rows");
        try (var service = new CampaignStorageService(home)) {
            CampaignRuleFixtures.create(service, "场景核对");
            UUID world = node(service, "港口");
            focus(service, Ref.world(world));
            UUID firstScene = scene(service, world, "栈桥", "RULES");
            scene(service, world, "栈桥", "RULES");
            UUID first = fighter(service, "甲"), second = fighter(service, "乙");
            place(service, first, world);
            place(service, second, world);
            enter(service, firstScene, first, second);
            leavePair(service, first, second);
            equipSword(service, first);
            var expected = state(service);
            var repository = new CampaignDomainRepository();
            var projection = repository.project(expected, null);
            Path database = home.resolve("runs").resolve(service.status().runId()).resolve("run.db");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                    var sql = connection.createStatement()) {
                assertEquals(expected, repository.read(connection));
                sql.execute("PRAGMA foreign_keys=ON");
                for (var mutation : List.of(
                        "DELETE FROM characters_runtime_event WHERE version=1",
                        "UPDATE characters_runtime_event SET version=3 WHERE version=2",
                        "UPDATE characters_runtime_event SET operation_id=X'00000000000040008000000000000001' WHERE version=1",
                        "UPDATE characters_runtime_event SET document=(SELECT document FROM characters_runtime_event WHERE version=2) WHERE version=1",
                        "UPDATE characters_runtime_event SET character_id=(SELECT character_id FROM characters_runtime_character WHERE version=0) WHERE version=2",
                        "UPDATE characters_runtime_character SET version=1 WHERE version=2",
                        "DELETE FROM combat_event WHERE version=1",
                        "UPDATE combat_event SET version=3 WHERE version=2",
                        "UPDATE combat_event SET operation_id=X'00000000000040008000000000000001' WHERE version=1",
                        "UPDATE combat_event SET document=(SELECT document FROM combat_event WHERE version=2) WHERE version=1",
                        "UPDATE combat_event SET combat_id=(SELECT combat_id FROM combat_scene WHERE version=0) WHERE version=2",
                        "UPDATE combat_scene SET version=1 WHERE version=2",
                        "UPDATE combat_scene SET document=(SELECT document FROM combat_scene WHERE version=0) WHERE version=2")) {
                    sql.execute("BEGIN IMMEDIATE");
                    try {
                        assertEquals(1, sql.executeUpdate(mutation), mutation);
                        assertThrows(SQLException.class, () -> repository.read(connection), mutation);
                        assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class,
                                () -> repository.verify(connection, projection), mutation).code());
                    } finally {
                        sql.execute("ROLLBACK");
                    }
                }
                assertThrows(SQLException.class, () -> sql.execute(
                        "UPDATE combat_event SET operation_id=(SELECT operation_id FROM combat_event WHERE version=2) WHERE version=1"));
                assertThrows(SQLException.class, () -> sql.execute(
                        "UPDATE characters_runtime_event SET operation_id=(SELECT operation_id FROM characters_runtime_event WHERE version=2) WHERE version=1"));
                assertEquals(expected, repository.read(connection));
            }
            assertEquals(expected, state(service));
        }
    }

    @Test void partyChangesScenesAtOneAnchorAndCanReturnWithoutRepeatingAFailedStep() throws Exception {
        try (var service = new CampaignStorageService(temporary.resolve("return"), ignored -> {},
                sides -> { throw new AssertionError("Moving a party unexpectedly rolled d" + sides); })) {
            var startingView = CampaignRuleFixtures.create(service, "沿途回访");
            var admissionLimits = startingView.domain().getAsJsonObject("sceneAdmissionLimits");
            assertEquals(Schema2CombatRules.MAX_COMBATANTS, admissionLimits.get("ruleSubjects").getAsInt());
            assertEquals(Schema2CombatHistory.MAX_CHARACTER_MEMBERS, admissionLimits.get("ruleCharacters").getAsInt());
            assertEquals(CampaignSpaceCommands.MAX_TRANSFER_SUBJECTS, admissionLimits.get("transferSubjects").getAsInt());
            UUID west = node(service, "西岸"), east = node(service, "东岸");
            focus(service, Ref.world(west));
            send(service, "node-link", object("from", west, "to", east));
            UUID first = scene(service, west, "渡口", "RULES");
            UUID a = fighter(service, "行者"), b = fighter(service, "同行者");
            place(service, a, west);
            place(service, b, west);
            focus(service, Ref.world(east));
            send(service, "node-link", object("from", east, "to", west));
            UUID second = scene(service, east, "北桥", "RULES");
            UUID third = scene(service, east, "南桥", "RULES");
            UUID keeper = fighter(service, "守桥人");
            place(service, keeper, east);
            var guard = object("sceneId", second);
            var guardRows = subjects(service, keeper);
            var at = guardRows.get(0).getAsJsonObject();
            at.addProperty("x", "0"); at.addProperty("y", "0"); at.addProperty("side", "1");
            guard.add("subjects", guardRows);
            send(service, "scene-enter", guard);
            var frozen = state(service).positions();
            focus(service, Ref.world(west));
            assertEquals(frozen, state(service).positions());
            assertEquals("SPACE_ANCHOR_MISMATCH", assertThrows(StorageException.class,
                    () -> enter(service, second, a, b)).code());
            enter(service, first, a, b);
            leavePair(service, a, b);
            travel(service, east, 13, a, b);
            var invalid = object("sceneId", second);
            var rows = subjects(service, a, b);
            for (int i = 0; i < 2; i++) {
                var row = rows.get(i).getAsJsonObject();
                row.addProperty("x", Integer.toString(1 - i)); row.addProperty("y", "0"); row.addProperty("side", "0");
            }
            invalid.add("subjects", rows);
            var staleFocus = CampaignSpaceFixtures.focused(state(service), invalid);
            focus(service, Ref.scene(third));
            focus(service, Ref.world(east));
            var refocused = service.accessSnapshot();
            assertEquals("STALE_FOCUS", assertThrows(StorageException.class,
                    () -> service.domainCommand(uuid(), refocused.epoch(), refocused.revision(), "scene-enter", staleFocus)).code());
            assertEquals(refocused, service.accessSnapshot());
            assertEquals("SCENE_CELL_OCCUPIED", assertThrows(StorageException.class,
                    () -> send(service, "scene-enter", invalid)).code());
            assertEquals(refocused, service.accessSnapshot());
            rows.get(1).getAsJsonObject().addProperty("x", "2");
            rows.get(1).getAsJsonObject().addProperty("version", "0");
            assertEquals("STALE_POSITION", assertThrows(StorageException.class,
                    () -> send(service, "scene-enter", invalid)).code());
            assertEquals(refocused, service.accessSnapshot());
            enter(service, second, a, b);
            leavePair(service, a, b);
            enter(service, third, a, b);
            assertEquals(780, experiencedSeconds(service, a));
            assertEquals(0, state(service).space().clock(Ref.world(east)).second());
            assertEquals(new Position(0, 0), CampaignSpaceCommands.position(state(service), keeper).grid());
            leavePair(service, a, b);
            travel(service, west, 7, a, b);
            enter(service, first, a, b);
            assertEquals(Ref.scene(first), state(service).space().focus().space());
            assertEquals(1200, experiencedSeconds(service, b));
            assertEquals(3, state(service).positions().size());
            assertEquals(3, state(service).positions().stream().map(CampaignDomainData.Position::characterId).distinct().count());
            assertEquals(2, state(service).roots().stream().filter(r -> r.kind().equals("travel")).count());
        }
    }

    private static void leavePair(CampaignStorageService service, UUID a, UUID b) {
        var leave = new JsonObject();
        leave.add("subjects", subjects(service, a, b));
        send(service, "scene-leave", leave);
    }

    @Test void campaignOperationOwnershipIsEnforcedBeforeDiceAndOnPortableReopen() throws Exception {
        AtomicInteger dice = new AtomicInteger();
        AtomicInteger commandWrites = new AtomicInteger();
        try (var service = new CampaignStorageService(temporary.resolve("operation-owners"), boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE) commandWrites.incrementAndGet();
        }, sides -> {
            dice.incrementAndGet();
            return 1;
        })) {
            service.create("跨场景操作身份");
            UUID world = node(service, "营地");
            focus(service, Ref.world(world));
            UUID a1 = fighter(service, "甲");
            var creation = state(service).roots().getLast();
            assertEquals(List.of(creation.operationId()), creation.characterOperations());
            assertEquals(creation.operationId(), character(service, a1).history().events().getFirst().operationId());
            UUID a2 = fighter(service, "乙");
            UUID b1 = fighter(service, "丙");
            UUID b2 = fighter(service, "丁");
            for (UUID character : List.of(a1, a2, b1, b2)) place(service, character, world);

            UUID sceneA = scene(service, world, "北侧庭院", "RULES");
            enter(service, sceneA, a1, a2);
            combat(service, sceneA, Command.advanceTime(a1, 6));
            var advance = state(service).roots().getLast();
            var sceneEvent = sceneHistory(service, sceneA).events().getLast();
            assertEquals(advance.operationId(), sceneEvent.operationId());
            assertEquals(2, advance.characterOperations().size());
            assertEquals(2, sceneEvent.characterOperations().size());
            assertEquals(Set.copyOf(advance.characterOperations()), Set.copyOf(sceneEvent.characterOperations()));
            UUID retainedChild = character(service, a1).history().events().getLast().operationId();
            assertNotEquals(advance.operationId(), retainedChild);
            assertTrue(advance.characterOperations().contains(retainedChild));

            UUID healingRoot = UUID.randomUUID();
            UUID occupied = combatChild(healingRoot, b1, 0);
            send(service, occupied.toString(), "note", object("text", "北侧庭院记录"));
            focus(service, Ref.world(world));
            UUID sceneB = scene(service, world, "南侧庭院", "RULES");
            enter(service, sceneB, b1, b2);

            var rules = CampaignRuleFixtures.rules();
            var damage = new HealthInput(rules.rule("adventure.health", "health.srd2014"),
                    rules.rule("adventure.vital_effect", "vital_effect.dm_damage"), null, "DM裁定落石伤害");
            combat(service, sceneB, Command.worldHealth(b1, b1, damage));
            JsonObject reenter = combatInput(service, sceneB, Command.reenter(b1, List.of(b1, b2)));
            assertRejectedWithoutCommandWrites(service, dice, commandWrites, "IDEMPOTENCY_CONFLICT",
                    () -> CampaignSpaceFixtures.command(service, retainedChild.toString(), "combat-command", reenter));
            int beforeInitiative = dice.get();
            CampaignSpaceFixtures.command(service, "combat-command", reenter);
            assertEquals(beforeInitiative + 2, dice.get());
            assertEquals(b1, sceneHistory(service, sceneB).current().activeActor());

            JsonObject healing = combatInput(service, sceneB, Command.action(Kind.SECOND_WIND, b1));
            assertRejectedWithoutCommandWrites(service, dice, commandWrites, "DOMAIN_REJECTED",
                    () -> CampaignSpaceFixtures.command(service, healingRoot.toString(), "combat-command", healing));

            var beforeRetry = service.accessSnapshot();
            JsonObject retry = CampaignSpaceFixtures.focused(beforeRetry.snapshot().domains(), healing);
            String retryId = uuid();
            int beforeDraws = dice.get();
            int beforeWrites = commandWrites.get();
            long hitPoints = character(service, b1).history().current().hitPoints();
            var accepted = service.domainCommand(retryId, beforeRetry.epoch(), beforeRetry.revision(), "combat-command", retry);
            assertFalse(accepted.lastCommand().replayed());
            assertEquals(beforeRetry.revision() + 1, accepted.revision());
            assertEquals(hitPoints + 2, character(service, b1).history().current().hitPoints());
            assertEquals(beforeDraws + 1, dice.get());
            assertEquals(beforeWrites + 1, commandWrites.get());
            var retryRoot = state(service).roots().getLast();
            assertEquals(2, retryRoot.characterOperations().size());
            assertEquals(Set.of(combatChild(retryRoot.operationId(), b1, 0), combatChild(retryRoot.operationId(), b1, 1)),
                    Set.copyOf(retryRoot.characterOperations()));
            assertTrue(service.domainCommand(retryId, beforeRetry.epoch(), beforeRetry.revision(), "combat-command", retry)
                    .lastCommand().replayed());
            assertEquals(beforeDraws + 1, dice.get());
            assertEquals(beforeWrites + 1, commandWrites.get());
            assertEquals(accepted.domain(), service.current().domain());

            send(service, healingRoot.toString(), "note", object("text", "南侧庭院记录"));
            var original = service.current();
            String key = service.end(uuid(), original.epoch(), original.revision()).fileKey();
            byte[] complete = Files.readAllBytes(service.savedFile(key));
            assertEquals(5, CampaignJson.read(complete).get("formatVersion").getAsInt());
            assertPortableOperationOwnership(complete, key, original, advance, sceneA, retainedChild);
        }
    }

    private void assertPortableOperationOwnership(byte[] complete, String key, CampaignStorageService.CampaignView original,
            CampaignDomainData.Root advance, UUID scene, UUID retainedChild) throws Exception {
        AtomicInteger importWrites = new AtomicInteger();
        try (var target = new CampaignStorageService(temporary.resolve("operation-import"), boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_IMPORT_TEMP) importWrites.incrementAndGet();
        }, sides -> { throw new AssertionError("Portable verification drew a d" + sides); })) {
            var empty = target.status();
            assertTrue(empty.saveFiles().isEmpty());

            JsonObject conflict = CampaignJson.read(complete);
            fileRoots(conflict).asList().getLast().getAsJsonObject().addProperty("operationId", retainedChild.toString());
            assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> target.importFile(resign(conflict))).code());

            JsonObject orphan = CampaignArchiveFixture.expand(complete);
            var rootChildren = fileRoot(orphan, advance).getAsJsonArray("characterOperations");
            var sceneEvents = orphan.getAsJsonObject("domains").getAsJsonArray("combats").asList().stream()
                    .map(JsonElement::getAsJsonObject)
                    .filter(history -> history.getAsJsonObject("current").get("combatId").getAsString().equals(scene.toString()))
                    .findFirst().orElseThrow().getAsJsonArray("events");
            var sceneChildren = sceneEvents.asList().getLast().getAsJsonObject().getAsJsonArray("characterOperations");
            assertTrue(rootChildren.asList().removeIf(id -> id.getAsString().equals(retainedChild.toString())));
            assertTrue(sceneChildren.asList().removeIf(id -> id.getAsString().equals(retainedChild.toString())));
            assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> target.importFile(resign(orphan))).code());

            JsonObject forgedTime = CampaignJson.read(complete);
            var clocks = fileRoot(forgedTime, advance).getAsJsonObject("space").getAsJsonObject("after")
                    .getAsJsonArray("clocks");
            var clock = clocks.asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(value -> value.getAsJsonObject("space").get("id").getAsString().equals(scene.toString()))
                    .findFirst().orElseThrow();
            assertEquals("6", clock.get("second").getAsString());
            clock.addProperty("second", "7");
            assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> target.importFile(resign(forgedTime))).code());

            assertEquals(0, importWrites.get());
            assertEquals(empty, target.status());
            assertEquals(key, target.importFile(complete).fileKey());
            var opened = target.open(key);
            assertEquals(original.domain(), opened.domain());
            assertEquals(original.history(), opened.history());
        }
    }

    private static void assertRejectedWithoutCommandWrites(CampaignStorageService service, AtomicInteger dice,
            AtomicInteger writes, String code, Executable command) {
        var before = service.accessSnapshot();
        int draws = dice.get();
        int updates = writes.get();
        assertEquals(code, assertThrows(StorageException.class, command).code());
        assertEquals(draws, dice.get());
        assertEquals(updates, writes.get());
        assertEquals(before, service.accessSnapshot());
    }

    private static UUID combatChild(UUID operation, UUID character, int ordinal) {
        byte[] identity = ("schema2-combat-character/1/" + operation + "/" + character + "/" + ordinal)
                .getBytes(StandardCharsets.US_ASCII);
        UUID derived = UUID.nameUUIDFromBytes(identity);
        return new UUID((derived.getMostSignificantBits() & ~0xf000L) | 0x4000L, derived.getLeastSignificantBits());
    }

    private static JsonArray fileRoots(JsonObject file) {
        return file.getAsJsonObject("domains").getAsJsonArray("roots");
    }

    private static JsonObject fileRoot(JsonObject file, CampaignDomainData.Root root) {
        return fileRoots(file).get(Math.toIntExact(root.sequence() - 1)).getAsJsonObject();
    }

    private static byte[] resign(JsonObject file) {
        return CampaignArchiveFixture.seal(file);
    }

    private static UUID node(CampaignStorageService service, String name) {
        return send(service, "node-create", object("name", name));
    }

    private static UUID fighter(CampaignStorageService service, String name) {
        return send(service, "character-create", object("name", name, "kind", "PC", "classKey", "fighter", "backgroundKey", "acolyte"));
    }

    private static void place(CampaignStorageService service, UUID subject, UUID node) {
        send(service, "position", object("characterId", subject, "nodeId", node));
    }

    private static void focus(CampaignStorageService service, Ref target) {
        var input = new JsonObject();
        input.add("target", CampaignSpaceCommands.refJson(target));
        send(service, "focus-set", input);
    }

    private static UUID scene(CampaignStorageService service, UUID node, String name, String resolution) {
        return send(service, "scene-create", object("nodeId", node, "name", name, "width", 8, "height", 8, "resolution", resolution));
    }

    private static void enter(CampaignStorageService service, UUID scene, UUID first, UUID second) {
        var selection = subjects(service, first, second);
        for (int i = 0; i < selection.size(); i++) {
            var row = selection.get(i).getAsJsonObject();
            row.addProperty("x", Integer.toString(i + 1));
            row.addProperty("y", "1");
            row.addProperty("side", Integer.toString(i));
        }
        var input = object("sceneId", scene);
        input.add("subjects", selection);
        send(service, "scene-enter", input);
    }

    private static void travel(CampaignStorageService service, UUID target, int minutes, UUID... moving) {
        var input = object("targetNodeId", target, "minutes", minutes, "adjudication", "DM按本次路况裁定经过时间");
        input.add("subjects", subjects(service, moving));
        send(service, "travel", input);
    }

    private static JsonArray subjects(CampaignStorageService service, UUID... subjects) {
        var selection = new JsonArray();
        Arrays.stream(subjects).forEach(id -> selection.add(object("id", id,
                "version", CampaignSpaceCommands.position(state(service), id).version())));
        return selection;
    }

    private static JsonArray path(int x, int y) {
        var result = new JsonArray();
        result.add(object("x", x, "y", y));
        return result;
    }

    private static Position openOpportunity(CampaignStorageService service, UUID scene, UUID actor) {
        assertEquals(actor, sceneHistory(service, scene).current().activeActor());
        Position away = new Position(0, 1);
        combat(service, scene, Command.move(actor, List.of(away)));
        assertEquals(WindowStatus.OPEN, sceneHistory(service, scene).current().activeFlow().windows().getLast().status());
        assertEquals(new Position(1, 1), CampaignSpaceCommands.position(state(service), actor).grid());
        return away;
    }

    private static Command pass(Battle battle) {
        Flow pending = battle.activeFlow();
        Window window = pending.windows().getLast();
        Opportunity opportunity = window.opportunities().stream()
                .filter(o -> o.status() == OpportunityStatus.PENDING).findFirst().orElseThrow();
        return Command.reaction(Kind.PASS_REACTION, opportunity.actorId(), null, pending.flowKey(),
                pending.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
    }

    private static void combat(CampaignStorageService service, UUID scene, Command command) {
        send(service, "combat-command", combatInput(service, scene, command));
    }

    private static JsonObject combatInput(CampaignStorageService service, UUID scene, Command command) {
        var input = object("combatId", scene, "combatVersion", sceneHistory(service, scene).current().version());
        input.add("command", CampaignDomainCodec.toJson(command));
        return input;
    }

    private static void equipSword(CampaignStorageService service, UUID character) {
        UUID item = UUID.randomUUID();
        var sword = CampaignRuleFixtures.rules().rule("equipment.item", "item.longsword");
        equipment(service, character, item.toString(), "ITEM_ACQUIRED", new EquipmentInput(item, sword, "CARRIED", "DM确认长剑"));
        equipment(service, character, uuid(), "ITEM_EQUIPPED", new EquipmentInput(item, null, "MAIN_HAND", "DM确认佩戴长剑"));
    }

    private static void equipment(CampaignStorageService service, UUID id, String operation, String kind, EquipmentInput equipment) {
        var input = object("characterId", id, "characterVersion", character(service, id).history().current().version());
        input.add("command", CampaignDomainCodec.toJson(new Schema2CharacterRuntime.Command(kind, null, 0, null, null, null,
                GrowthChoices.EMPTY, null, null, equipment, null)));
        send(service, operation, "character-command", input);
    }

    private static Schema2CombatHistory.History sceneHistory(CampaignStorageService service, UUID id) {
        return state(service).combats().stream().filter(h -> h.current().combatId().equals(id)).findFirst().orElseThrow();
    }

    private static long experiencedSeconds(CampaignStorageService service, UUID id) {
        var rest = character(service, id).history().current().rest();
        return rest.minute() * 60 + rest.second();
    }

    private static CampaignDomainData.Character character(CampaignStorageService service, UUID id) {
        return state(service).characters().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    private static CampaignDomainData.State state(CampaignStorageService service) {
        return service.accessSnapshot().snapshot().domains();
    }

    private static UUID send(CampaignStorageService service, String action, JsonObject input) {
        return send(service, uuid(), action, input);
    }

    private static UUID send(CampaignStorageService service, String operation, String action, JsonObject input) {
        if (!input.has("focus")) input.add("focus", CampaignSpaceCommands.focusPayload(state(service)));
        var before = service.current();
        service.domainCommand(operation, before.epoch(), before.revision(), action, input);
        return state(service).roots().getLast().subjectId();
    }

    private static JsonObject object(Object... pairs) {
        var result = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) result.addProperty((String) pairs[i], pairs[i + 1].toString());
        return result;
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
}
