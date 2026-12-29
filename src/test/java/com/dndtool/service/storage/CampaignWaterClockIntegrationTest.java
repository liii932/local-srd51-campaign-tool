package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatState.*;
import com.dndtool.service.storage.CampaignSpaceData.Ref;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.storage.CampaignSpaceFixtures.target;
import static com.dndtool.service.storage.CampaignWaterClockFixture.JOURNEY;
import static com.dndtool.service.storage.CampaignWaterClockFixture.PACK;
import static org.junit.jupiter.api.Assertions.*;

class CampaignWaterClockIntegrationTest {
    @TempDir Path temporary;

    @Test void newGamesDoNotShareActorsOrLaterPreparations() throws Exception { verify("fresh"); }
    @Test void invalidPreparationsCannotPublishPartialGames() throws Exception { verify("invalid"); }
    @Test void extendTheOriginalPartyAndTakeBothRoutesFromOneSave() throws Exception { verify("continue"); }

    private void verify(String path) throws Exception {
        BundledRuleTestProcess.runPackagedRules(temporary, Probe.class, temporary.resolve("storage").toString(), path);
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            switch (args[1]) {
                case "fresh" -> newGames(root);
                case "invalid" -> invalidPacks(root);
                case "continue" -> continueJourney(root);
                default -> throw new IllegalArgumentException(args[1]);
            }
        }
    }

    private record Save(String key, String runId, CampaignData.Snapshot snapshot) {
        static Save finish(CampaignAdventureRun run) {
            var current = run.host.accessSnapshot();
            var result = run.host.end(UUID.randomUUID().toString(), current.epoch(), current.revision());
            return new Save(result.fileKey(), current.runId(), current.snapshot());
        }

        void open(CampaignAdventureRun run) {
            run.host.open(key);
            var reopened = run.host.accessSnapshot();
            assertEquals(key, run.host.hostState().sourceFileKey());
            assertNotEquals(runId, reopened.runId());
            assertTrue(snapshot.equals(reopened.snapshot()), "The selected file must restore its complete history");
        }
    }

    private static Set<UUID> identities(CampaignDomainData.State state) {
        var ids = new HashSet<UUID>();
        state.nodes().forEach(n -> ids.add(n.id()));
        state.space().scenes().forEach(s -> ids.add(s.id()));
        state.space().monsters().forEach(m -> ids.add(m.id()));
        state.characters().forEach(c -> ids.add(c.id()));
        return ids;
    }

    private static void newGames(Path root) throws Exception {
        try (var run = new CampaignAdventureRun(root, PACK)) {
            var map = new CampaignWaterClockFixture(run);
            map.verifyMaps(false);
            var original = run.state();
            assertEquals(1, run.host.status().saveFiles().size());
            assertEquals(4, original.characters().size());
            assertTrue(original.participation().members().isEmpty());
            assertTrue(original.participation().shares().isEmpty());
            assertEquals(Ref.scene(run.scene), original.space().focus().space());
            assertEquals(30, identities(original).size());
            map.finishSetup();
            run.send("focus-set", target(Ref.scene(run.scene)));
            assertTrue(run.state().positions().containsAll(original.positions()));
            var first = Save.finish(run);
            first.open(run);
            map.verifyMaps(true);
            Save.finish(run);

            run.host.loadPack(Files.readAllBytes(PACK));
            var second = run.host.accessSnapshot().snapshot();
            var fresh = second.domains();
            assertNotEquals(first.snapshot().campaignId(), second.campaignId());
            assertTrue(Collections.disjoint(identities(first.snapshot().domains()), identities(fresh)));
            assertEquals(30, identities(fresh).size());
            assertEquals(16, fresh.space().monsters().size());
            assertTrue(fresh.manual().characters().isEmpty());
            assertEquals(original.material(), fresh.material());
            assertEquals(original.roots().size(), fresh.roots().size());
            assertTrue(fresh.roots().stream().allMatch(rootEvent -> rootEvent.rolls().isEmpty()));
            assertTrue(run.host.status().saveFiles().contains(first.key()));
        }
    }

    private static void invalidPacks(Path root) throws Exception {
        var pack = CampaignJson.read(Files.readAllBytes(PACK));
        var excessive = pack.deepCopy();
        var monsters = excessive.getAsJsonArray("monsters");
        var extra = monsters.get(0).getAsJsonObject().deepCopy();
        extra.addProperty("name", "提灯工");
        extra.addProperty("scene", "archive");
        extra.addProperty("x", 2);
        extra.addProperty("y", 2);
        monsters.add(extra);
        var collision = pack.deepCopy();
        var last = collision.getAsJsonArray("monsters").asList().getLast().getAsJsonObject();
        last.addProperty("x", 8);
        last.addProperty("y", 7);
        var badMarker = pack.deepCopy();
        badMarker.getAsJsonArray("scenes").asList().getLast().getAsJsonObject()
                .getAsJsonObject("withdrawalCell").addProperty("x", 11);
        try (var host = new CampaignStorageService(root, boundary -> fail("Rejected pack started writing"))) {
            var idle = host.status();
            for (var input : List.of(excessive, collision, badMarker)) {
                var bytes = CampaignJson.canonical(input);
                assertEquals("INVALID_CAMPAIGN_PACK", assertThrows(StorageException.class, () -> host.loadPack(bytes)).code());
                assertEquals(idle, host.status());
            }
        }
    }

    private static void continueJourney(Path root) throws Exception {
        try (var run = new CampaignAdventureRun(root, JOURNEY)) {
            var map = new CampaignWaterClockFixture(run);
            var arrival = reachHall(run, map);
            arrival.open(run);
            var before = run.host.accessSnapshot();
            assertEquals("RUN_EXISTS", assertThrows(StorageException.class, () -> run.host.loadPack(Files.readAllBytes(PACK))).code());
            assertEquals(before, run.host.accessSnapshot());
            map.extendAfterInterruption();
            map.finishSetup();
            run.send("focus-set", target(Ref.scene(map.room("hall"))));
            var prepared = Save.finish(run);
            assertNotEquals(arrival.key(), prepared.key());
            prepared.open(run);
            verifyOriginalParty(arrival.snapshot(), run.host.accessSnapshot().snapshot());
            map.verifyMaps(true);

            var west = startAtGallery(run, map);
            prepared.open(run);
            var east = startAtFoundry(run, map);
            assertNotEquals(west.key(), east.key());
            var runner = runnerId(prepared.snapshot().domains(), map.room("sluice"));
            west.open(run);
            assertEquals(Ref.scene(map.room("sluice")), run.place(runner).space());
            long healed = run.card(run.fighter).hitPoints();
            Save.finish(run);
            east.open(run);
            assertEquals(Ref.world(map.hill), run.place(runner).space());
            assertTrue(run.card(run.fighter).hitPoints() < healed);
            Save.finish(run);
            arrival.open(run);
            assertEquals(3, run.state().space().scenes().size());
        }
    }

    private static Save reachHall(CampaignAdventureRun run, CampaignWaterClockFixture map) {
        long healthy = run.card(run.fighter).hitPoints();
        run.openCombat();
        run.turn(run.south);
        run.command(Command.monsterAttack(run.south, run.fighter, run.monsterAction(run.south, "shortbow")), 18, 3);
        run.ceasefire();
        run.leave();
        UUID midway = run.state().nodes().stream().filter(n -> n.adjacent().size() == 2).findFirst().orElseThrow().id();
        run.travel(midway, 10);
        var slot = run.rule("character.resource", "resource.cleric.slot1");
        run.characterCommand(run.cleric, new Schema2CharacterRuntime.Command("RESOURCE_SPENT", slot, 1, null, null));
        run.travel(map.hill, 70);
        run.enter(map.room("approach"));
        run.leave();
        run.enter(map.room("hall"));
        var spent = run.card(run.cleric).resources().stream().filter(r -> r.identity().equals(slot)).findFirst().orElseThrow();
        assertEquals(spent.maximum() - 1, spent.current());
        assertTrue(run.card(run.fighter).hitPoints() < healthy);
        return Save.finish(run);
    }

    private static void verifyOriginalParty(CampaignData.Snapshot arrival, CampaignData.Snapshot prepared) {
        assertEquals(arrival.campaignId(), prepared.campaignId());
        var before = arrival.domains();
        var after = prepared.domains();
        assertEquals(before.material(), after.material());
        assertEquals(before.nodes(), after.nodes());
        assertEquals(before.characters(), after.characters());
        assertEquals(before.items(), after.items());
        assertEquals(before.participation(), after.participation());
        assertEquals(before.space().focus().space(), after.space().focus().space());
        assertTrue(after.space().clocks().containsAll(before.space().clocks()));
        assertTrue(after.space().scenes().containsAll(before.space().scenes()));
        assertTrue(after.combats().containsAll(before.combats()));
        assertTrue(after.positions().containsAll(before.positions()));
        assertTrue(after.space().monsters().containsAll(before.space().monsters()));
        assertTrue(before.roots().equals(after.roots().subList(0, before.roots().size())), "Prior history changed during setup");
        assertTrue(after.roots().stream().skip(before.roots().size()).allMatch(event -> event.rolls().isEmpty()));
    }

    private static void takeInitiative(CampaignAdventureRun run, UUID first) {
        var order = new ArrayList<>(run.battle().combatants().stream().map(Combatant::characterId).toList());
        assertTrue(order.remove(first));
        order.addFirst(first);
        var rolls = new Integer[order.size()];
        Arrays.fill(rolls, 1);
        rolls[0] = 20;
        // A rule character initiates combat even when a monster wins initiative.
        run.command(Command.reenter(run.fighter, order), rolls);
        assertEquals(first, run.battle().activeActor());
    }

    private static void splitAndRegroup(CampaignAdventureRun run, CampaignWaterClockFixture map) {
        var scouts = List.of(run.fighter, run.rogue);
        var rear = List.of(run.cleric, run.wizard);
        var gallery = map.room("gallery");
        var hall = Ref.scene(map.room("hall"));
        var clocks = run.state().space();
        run.leave(scouts);
        var before = run.host.accessSnapshot();
        assertEquals("SCENE_CELL_OCCUPIED", assertThrows(StorageException.class, () -> run.enter(gallery, scouts, 1, 0)).code());
        assertEquals(before, run.host.accessSnapshot());
        run.enter(gallery, scouts, 1, 1);
        run.command(Command.exploreMove(run.rogue, List.of(new Position(3, 4))));
        run.send("focus-set", target(hall));
        run.command(Command.advanceTime(run.cleric, 12));
        run.reopen();
        for (var id : scouts) assertEquals(Ref.scene(gallery), run.place(id).space());
        for (var id : rear) assertEquals(hall, run.place(id).space());
        for (var clock : clocks.clocks()) {
            int elapsed = clock.space().equals(hall) ? 12 : clock.space().equals(Ref.scene(gallery)) ? 6 : 0;
            assertEquals(clock.second() + elapsed, run.state().space().clock(clock.space()).second());
        }
        run.leave(rear);
        run.enter(gallery, rear, 2, 2);
        assertEquals(new Position(3, 4), run.place(run.rogue).grid());
    }

    private static Save startAtGallery(CampaignAdventureRun run, CampaignWaterClockFixture map) {
        splitAndRegroup(run, map);
        assertTrue(run.check(run.rogue, "ability.intelligence", "proficiency.skill.investigation",
                10, "辨认铜管的水尺刻线", 14).success());
        run.leave();
        var archive = map.room("archive");
        var residents = run.state().positions().stream().filter(p -> archive.equals(p.sceneId())).toList();
        assertEquals(7, residents.size());
        run.enter(archive);
        assertEquals(9, run.battle().combatants().size(), "Free NPCs occupy cells but have no automatic turns");
        long injured = run.card(run.fighter).hitPoints();
        var resources = run.card(run.fighter).resources();
        takeInitiative(run, run.fighter);
        run.command(Command.action(Kind.SECOND_WIND, run.fighter), 1);
        assertTrue(run.card(run.fighter).hitPoints() > injured);
        assertNotEquals(resources, run.card(run.fighter).resources());
        run.command(Command.action(Kind.CONFIRM_CEASEFIRE, null));
        run.note("双方停手，已取得水尺读数。");
        run.leave();
        run.enter(archive, 10, -1);
        assertEquals(new Position(10, 4), run.place(run.fighter).grid());
        assertTrue(run.state().positions().containsAll(residents));
        return Save.finish(run);
    }

    private static UUID runnerId(CampaignDomainData.State state, UUID sluice) {
        return state.positions().stream().filter(p -> sluice.equals(p.sceneId()) && p.grid().equals(new Position(5, 4)))
                .findFirst().orElseThrow().characterId();
    }

    private static Save startAtFoundry(CampaignAdventureRun run, CampaignWaterClockFixture map) {
        run.leave();
        run.enter(map.room("foundry"), 9, -1);
        run.leave();
        var sluice = map.room("sluice");
        var runner = runnerId(run.state(), sluice);
        var before = run.host.accessSnapshot();
        assertEquals("SCENE_CELL_OCCUPIED", assertThrows(StorageException.class, () -> run.enter(sluice, 5, 1)).code());
        assertEquals(before, run.host.accessSnapshot());
        run.enter(sluice, 4, -1);
        takeInitiative(run, runner);
        var stop = new Position(5, 5);
        var exit = new Position(5, 6);
        run.command(Command.move(runner, List.of(stop, exit)));
        assertEquals(stop, run.actor(runner).position());
        assertEquals(10, run.actor(runner).movementSpentHalfFeet());
        var flow = run.battle().activeFlow();
        var window = flow.windows().getLast();
        assertEquals(WindowStatus.OPEN, window.status());
        var choice = window.opportunities().stream().filter(o -> o.actorId().equals(run.fighter)).findFirst().orElseThrow();
        run.reopen();
        assertEquals(flow, run.battle().activeFlow());
        run.command(Command.reaction(Kind.PASS_REACTION, run.fighter, null, flow.flowKey(), flow.leafFrameKey(),
                window.windowKey(), choice.opportunityKey()));
        var closed = run.battle().activeFlow();
        assertEquals(WindowStatus.CLOSED, closed.windows().getLast().status());
        run.command(Command.continuation(runner, closed.flowKey(), closed.leafFrameKey(), closed.windows().getLast().windowKey()));
        assertNull(run.battle().activeFlow());
        assertEquals(20, run.actor(runner).movementSpentHalfFeet());
        assertEquals(exit, run.actor(runner).position());
        run.command(Command.action(Kind.WITHDRAW, runner));
        run.command(Command.action(Kind.CONFIRM_CEASEFIRE, null));
        run.leave();
        run.enter(sluice, 12, -1);
        assertEquals(Ref.world(map.hill), run.place(runner).space());
        assertTrue(run.battle().combatants().stream().noneMatch(a -> runner.equals(a.characterId())));
        for (String room : List.of("gallery", "archive", "approach", "hall")) {
            run.leave();
            run.enter(map.room(room));
        }
        assertEquals(21, run.state().space().monsters().size());
        return Save.finish(run);
    }
}
