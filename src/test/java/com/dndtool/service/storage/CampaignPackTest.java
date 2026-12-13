package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.Schema2ObservationRules;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CampaignPackTest {
    private static final String BUNDLED = "phandelver-kennel";
    @TempDir Path temporary;

    @Test void packagedStartingFactsAndPublicationBoundaries() throws Exception {
        BundledRuleTestProcess.runPackagedRules(temporary, PackProbe.class, temporary.toString());
    }

    public static final class PackProbe {
        public static void main(String[] args) throws Exception {
            var root = Path.of(args[0]);
            startingFactsOpenAsAnIndependentCampaignAndCanStartRuleCombat(root.resolve("playable"));
            multipleScenesKeepIndependentPlacementsAndReopenWithoutTheSource(root.resolve("multiple"));
            rejectsUntrustedDataAndUnsupportedRulesBeforeWritingARunOrSave(root.resolve("rejected"));
            anInterruptedFirstSaveRemainsHiddenUntilTheWholePackIsRecovered(root.resolve("bundled-recovery"), false);
            anInterruptedFirstSaveRemainsHiddenUntilTheWholePackIsRecovered(root.resolve("upload-recovery"), true);
            authoredCellsStayWithTheirScenesAndSupportCombatWithdrawal(root.resolve("authored-cells"));
            rejectsMalformedAuthoredCellsAndExcessivePreparation(root.resolve("rejected-cells"));
        }
    }

    private static void startingFactsOpenAsAnIndependentCampaignAndCanStartRuleCombat(Path root) throws Exception {
        var draws = new AtomicInteger();
        var resolvingAttack = new AtomicBoolean();
        try (var host = new CampaignStorageService(root, boundary -> { }, sides -> {
            draws.incrementAndGet();
            if (!resolvingAttack.get()) return sides;
            return sides == 20 ? 17 : 2;
        })) {
            var first = host.loadBundledPack(BUNDLED);
            assertEquals(0, first.revision());
            assertEquals(0, draws.get());
            var snapshot = host.accessSnapshot().snapshot();
            var state = snapshot.domains();
            assertStartingFacts(state);
            assertEquals(snapshot, new CampaignCodec().decode(Files.readAllBytes(host.savedFile(host.savedCampaigns().getFirst().fileKey()))).snapshot());
            assertCode("RUN_EXISTS", () -> host.loadPack(CampaignPack.bundled(BUNDLED)));
            assertEquals(snapshot, host.accessSnapshot().snapshot());

            var ties = state.positions().stream().map(CampaignDomainData.Position::characterId).toList();
            var active = combat(host, first, Schema2CombatState.Command.reenter(state.characters().getFirst().id(), ties));
            var battle = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
            assertEquals(Schema2CombatState.Status.ACTIVE, battle.status());
            assertEquals(5, battle.initiative().size());
            assertEquals(5, draws.get());

            var wolf = state.space().monsters().getFirst();
            for (int i = 0; i < battle.initiative().size() && !wolf.id().equals(battle.activeActor()); i++) {
                assertTrue(attackChoices(active).isEmpty());
                active = combat(host, active, Schema2CombatState.Command.action(Schema2CombatState.Kind.END_TURN, battle.activeActor()));
                battle = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
            }
            assertEquals(wolf.id(), battle.activeActor());
            var fighter = state.characters().stream().filter(character -> character.name().equals("石盾")).findFirst().orElseThrow();
            var distant = state.characters().stream().filter(character -> character.name().equals("苔影")).findFirst().orElseThrow();
            var choices = attackChoices(active);
            assertEquals(1, choices.size());
            var choice = choices.get(0).getAsJsonObject();
            var bite = new EntryIdentity(wolf.rule(), "actions", wolf.rule().moduleKey(), "bite");
            var json = new Gson();
            assertEquals(bite, json.fromJson(choice.get("action"), EntryIdentity.class));
            assertEquals(json.toJsonTree(List.of(fighter.id())), choice.get("targets"));

            var beforeAttack = active;
            var rejected = assertThrows(StorageException.class, () -> combat(host, beforeAttack,
                    Schema2CombatState.Command.monsterAttack(wolf.id(), distant.id(), bite)));
            assertEquals("DOMAIN_REJECTED", rejected.code());
            assertEquals("S2_COMBAT_OUT_OF_REACH", rejected.getMessage());
            assertEquals(beforeAttack.history(), host.current().history());
            assertEquals(5, draws.get());

            resolvingAttack.set(true);
            active = combat(host, active, Schema2CombatState.Command.monsterAttack(wolf.id(), fighter.id(), bite));
            var afterAttack = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
            var shot = afterAttack.flows().getLast().attacks().getFirst();
            assertEquals(fighter.id(), shot.targetId());
            assertEquals(bite, shot.monsterAttack().action());
            assertTrue(shot.hit());
            assertEquals(6, shot.damageAmount());
            assertTrue(attackChoices(active).get(0).getAsJsonObject().getAsJsonArray("targets").isEmpty());
            assertEquals(9, draws.get());

            String finalKey = host.end(id(), active.epoch(), active.revision()).fileKey();
            var second = host.loadPack(CampaignPack.bundled(BUNDLED));
            var secondState = host.accessSnapshot().snapshot().domains();
            assertStartingFacts(secondState);
            assertEquals(first.name(), second.name());
            assertNotEquals(first.campaignId(), second.campaignId());
            Set<UUID> firstIds = subjects(state);
            assertTrue(subjects(secondState).stream().noneMatch(firstIds::contains));
            assertEquals(9, draws.get());
            host.end(id(), second.epoch(), second.revision());
            var reopened = host.open(finalKey);
            assertEquals(active.history(), reopened.history());
            assertEquals(active.domain(), reopened.domain());
        }
    }

    private static CampaignStorageService.CampaignView combat(CampaignStorageService host,
            CampaignStorageService.CampaignView view, Schema2CombatState.Command command) {
        var state = host.accessSnapshot().snapshot().domains();
        var battle = CampaignSpaceCommands.currentBattle(state).current();
        var input = new JsonObject();
        input.addProperty("combatId", battle.combatId().toString());
        input.addProperty("combatVersion", Long.toString(battle.version()));
        input.add("focus", CampaignSpaceCommands.focusPayload(state));
        input.add("command", CampaignDomainCodec.toJson(command));
        return host.domainCommand(id(), view.epoch(), view.revision(), "combat-command", input);
    }

    private static JsonArray attackChoices(CampaignStorageService.CampaignView view) {
        return view.domain().getAsJsonArray("combats").get(0).getAsJsonObject().getAsJsonArray("monsterAttackChoices");
    }

    private static void multipleScenesKeepIndependentPlacementsAndReopenWithoutTheSource(Path root) throws Exception {
        try (var host = new CampaignStorageService(root, boundary -> { }, sides -> fail("Pack preparation rolled dice"))) {
            Path source = Files.write(root.resolve("portable.json"), CampaignJson.canonical(multipleScenes()));
            var first = host.loadPack(Files.readAllBytes(source));
            var snapshot = host.accessSnapshot().snapshot();
            assertMultipleScenes(snapshot);
            String firstFile = host.end(id(), first.epoch(), first.revision()).fileKey();

            var second = host.loadPack(Files.readAllBytes(source));
            var secondSnapshot = host.accessSnapshot().snapshot();
            assertMultipleScenes(secondSnapshot);
            assertNotEquals(first.campaignId(), second.campaignId());
            assertTrue(Collections.disjoint(subjects(snapshot.domains()), subjects(secondSnapshot.domains())));
            host.end(id(), second.epoch(), second.revision());

            Files.delete(source);
            host.open(firstFile);
            assertEquals(snapshot, host.accessSnapshot().snapshot());
        }
    }

    private static JsonObject multipleScenes() {
        var pack = CampaignJson.read(CampaignPack.bundled(BUNDLED));
        var scenes = pack.getAsJsonArray("scenes");
        scenes.add(JsonParser.parseString("""
                {"key":"empty","name":"Empty crossing","node":"trail","width":3,"height":3}
                """));
        scenes.add(JsonParser.parseString("""
                {"key":"guard","name":"Guard post","node":"trail","width":6,"height":6}
                """));
        var monster = pack.getAsJsonArray("monsters").get(0).getAsJsonObject().deepCopy();
        monster.addProperty("scene", "guard");
        pack.getAsJsonArray("monsters").add(monster);
        return pack;
    }

    private static void assertMultipleScenes(CampaignData.Snapshot snapshot) {
        var state = snapshot.domains();
        assertEquals(2, state.nodes().size());
        assertEquals(Set.of(state.nodes().get(1).id()), Set.copyOf(state.nodes().getFirst().adjacent()));
        assertEquals(Set.of(state.nodes().getFirst().id()), Set.copyOf(state.nodes().get(1).adjacent()));
        assertEquals(3, state.space().scenes().size());
        var opening = state.space().scene(state.space().focus().space().id());
        assertEquals("洞口狼舍", opening.name());
        var otherScenes = state.space().scenes().stream().filter(scene -> !scene.equals(opening)).toList();
        assertEquals(Set.of("Empty crossing", "Guard post"), otherScenes.stream()
                .map(CampaignSpaceData.Scene::name).collect(Collectors.toSet()));
        assertTrue(otherScenes.stream().allMatch(scene -> !opening.nodeId().equals(scene.nodeId())));
        assertEquals(1, otherScenes.stream().map(CampaignSpaceData.Scene::nodeId).distinct().count());
        assertTrue(state.space().scenes().stream().allMatch(scene -> scene.mode().equals("EXPLORATION")
                && scene.resolution().equals("RULES")));
        assertTrue(state.combats().stream().allMatch(history ->
                history.current().status() == Schema2CombatState.Status.EXPLORATION && history.current().initiative().isEmpty()));
        assertTrue(state.roots().stream().allMatch(root -> root.rolls().isEmpty()));
        assertEquals(4, state.characters().size());
        for (var character : state.characters()) {
            var positions = state.positions().stream().filter(position -> position.characterId().equals(character.id())).toList();
            assertEquals(1, positions.size());
            assertEquals(CampaignSpaceData.Ref.scene(opening.id()), positions.getFirst().space());
        }
        var guard = otherScenes.stream().filter(scene -> scene.name().equals("Guard post")).findFirst().orElseThrow();
        var empty = otherScenes.stream().filter(scene -> scene.name().equals("Empty crossing")).findFirst().orElseThrow();
        assertTrue(state.positions().stream().noneMatch(position -> position.space().id().equals(empty.id())));
        var monsterPositions = state.space().monsters().stream().map(monster -> CampaignSpaceCommands.position(state, monster.id())).toList();
        assertEquals(Set.of(opening.id(), guard.id()), monsterPositions.stream()
                .map(position -> position.space().id()).collect(Collectors.toSet()));
        assertEquals(List.of(new Schema2CombatState.Position(5, 3), new Schema2CombatState.Position(5, 3)),
                monsterPositions.stream().map(CampaignDomainData.Position::grid).toList());
    }

    private static void rejectsUntrustedDataAndUnsupportedRulesBeforeWritingARunOrSave(Path root) throws Exception {
        try (var host = new CampaignStorageService(root, boundary -> fail("Rejected package began persistent initialization"))) {
            assertCode("CAMPAIGN_PACK_UNAVAILABLE", () -> host.loadBundledPack("../phandelver-kennel"));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(new byte[CampaignPack.MAX_BYTES + 1]));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(new byte[] {(byte) 0xc0, (byte) 0xaf}));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(bytes("{\"format\":2,\"format\":2}")));
            var valid = multipleScenes();
            var duplicatePlacement = new String(CampaignJson.canonical(valid), StandardCharsets.UTF_8)
                    .replace("\"scene\":\"guard\"", "\"scene\":\"guard\",\"scene\":\"kennel\"");
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(bytes(duplicatePlacement)));
            String validJson = new String(CampaignJson.canonical(valid), StandardCharsets.UTF_8);
            for (String invalidNumber : List.of("1.2", "4294967296"))
                assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(bytes(validJson
                        .replace("\"width\":6", "\"width\":" + invalidNumber))));
            var unsupportedFormat = valid.deepCopy();
            unsupportedFormat.addProperty("format", 1);
            var wrongRule = valid.deepCopy();
            wrongRule.getAsJsonArray("monsters").get(1).getAsJsonObject().addProperty("ruleKey", "monster.missing");
            var cellOverlap = valid.deepCopy();
            var pc = cellOverlap.getAsJsonArray("characters").get(0).getAsJsonObject();
            var monster = cellOverlap.getAsJsonArray("monsters").get(0).getAsJsonObject();
            monster.add("x", pc.get("x")); monster.add("y", pc.get("y"));
            var path = valid.deepCopy();
            path.getAsJsonArray("scenes").get(2).getAsJsonObject().addProperty("path", "../../run.db");
            var duplicateKey = valid.deepCopy();
            duplicateKey.getAsJsonArray("scenes").get(2).getAsJsonObject().addProperty("key", "empty");
            var badNode = valid.deepCopy();
            badNode.getAsJsonArray("scenes").get(2).getAsJsonObject().addProperty("node", "missing");
            var badOpening = valid.deepCopy();
            badOpening.addProperty("openingScene", "missing");
            var badPlacement = valid.deepCopy();
            badPlacement.getAsJsonArray("monsters").get(1).getAsJsonObject().addProperty("scene", "missing");
            var outOfBounds = valid.deepCopy();
            outOfBounds.getAsJsonArray("monsters").get(1).getAsJsonObject().addProperty("x", 6);
            var tooManyScenes = valid.deepCopy();
            var scenes = tooManyScenes.getAsJsonArray("scenes");
            for (int i = 3; i <= 16; i++) {
                var scene = scenes.get(1).getAsJsonObject().deepCopy();
                scene.addProperty("key", "scene-" + i);
                scenes.add(scene);
            }
            var existingIdentity = valid.deepCopy();
            existingIdentity.addProperty("campaignId", id());
            for (var malformed : List.of(unsupportedFormat, wrongRule, cellOverlap, path, duplicateKey, badNode,
                    badOpening, badPlacement, outOfBounds, tooManyScenes, existingIdentity))
                assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(CampaignJson.canonical(malformed)));
            assertEquals("IDLE", host.status().state());
            try (var runs = Files.list(root.resolve("runs")); var saves = Files.list(root.resolve("saves"))) {
                assertEquals(0, runs.count());
                assertEquals(0, saves.count());
            }
        }
    }

    private static void anInterruptedFirstSaveRemainsHiddenUntilTheWholePackIsRecovered(Path root, boolean upload) throws Exception {
        var interrupted = new AtomicBoolean();
        String run;
        try (var host = new CampaignStorageService(root, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_P2 && interrupted.compareAndSet(false, true))
                throw new IllegalStateException("Test interruption before first save acceptance");
        })) {
            assertThrows(IllegalStateException.class, () -> {
                if (upload) host.loadPack(CampaignJson.canonical(multipleScenes()));
                else host.loadBundledPack(BUNDLED);
            });
            assertTrue(interrupted.get());
            assertEquals("BLOCKED", host.status().state());
            assertTrue(host.savedCampaigns().isEmpty());
            run = host.status().runId();
        }
        try (var host = new CampaignStorageService(root)) {
            assertEquals("RESIDUAL", host.status().state());
            assertTrue(host.savedCampaigns().isEmpty());
            assertCode("RESIDUAL_RUN", () -> host.loadBundledPack(BUNDLED));
            assertEquals(0, host.recover(run).revision());
            var snapshot = host.accessSnapshot().snapshot();
            if (upload) assertMultipleScenes(snapshot);
            else assertStartingFacts(snapshot.domains());
            assertEquals(1, host.savedCampaigns().size());
            assertEquals(snapshot, new CampaignCodec().decode(
                    Files.readAllBytes(host.savedFile(host.savedCampaigns().getFirst().fileKey()))).snapshot());
        }
    }

    private static JsonObject markedScenes() {
        return JsonParser.parseString("""
                {
                  "format": 2,
                  "name": "Two sentry posts",
                  "nodes": [{"key":"west","name":"West path"},{"key":"east","name":"East path"}],
                  "links": [{"from":"west","to":"east"}],
                  "openingScene": "west-post",
                  "scenes": [
                    {"key":"west-post","name":"West post","node":"west","width":8,"height":8,
                     "observationCells":[{"x":2,"y":2,"hideAllowed":true,"blocksSight":true,"cover":"HALF"}],
                     "withdrawalCell":{"x":2,"y":2}},
                    {"key":"east-post","name":"East post","node":"east","width":8,"height":8,
                     "observationCells":[{"x":2,"y":2,"hideAllowed":false,"blocksSight":false,"cover":"THREE_QUARTERS"}]},
                    {"key":"empty-post","name":"Empty post","node":"east","width":8,"height":8,
                     "observationCells":[{"x":2,"y":2,"hideAllowed":false,"blocksSight":false,"cover":"TOTAL"}],
                     "withdrawalCell":{"x":0,"y":0}}
                  ],
                  "characters": [
                    {"name":"West sentry","classKey":"fighter","backgroundKey":"acolyte","scene":"west-post","x":2,"y":2},
                    {"name":"Lookout","classKey":"fighter","backgroundKey":"acolyte","scene":"west-post","x":6,"y":6},
                    {"name":"East sentry","classKey":"rogue","backgroundKey":"acolyte","scene":"east-post","x":2,"y":2}
                  ],
                  "monsters": [
                    {"name":"West wolf","ruleKey":"monster.wolf","scene":"west-post","x":1,"y":2},
                    {"name":"East wolf","ruleKey":"monster.wolf","scene":"east-post","x":1,"y":2}
                  ]
                }
                """).getAsJsonObject();
    }

    private static void authoredCellsStayWithTheirScenesAndSupportCombatWithdrawal(Path root) throws Exception {
        var draws = new AtomicInteger();
        try (var host = new CampaignStorageService(root, boundary -> { }, sides -> {
            draws.incrementAndGet();
            return sides;
        })) {
            host.loadPack(CampaignJson.canonical(markedScenes()));
            var initial = host.accessSnapshot().snapshot().domains();
            var west = namedScene(initial, "West post");
            var east = namedScene(initial, "East post");
            var empty = namedScene(initial, "Empty post");
            var westRef = CampaignSpaceData.Ref.scene(west.id());
            var eastRef = CampaignSpaceData.Ref.scene(east.id());
            assertEquals(westRef, initial.space().focus().space());
            assertEquals(0, draws.get());
            assertEquals(3, initial.combats().stream().flatMap(history -> history.events().stream())
                    .filter(event -> event.command().kind() == Schema2CombatState.Kind.SET_OBSERVATION_CELL).count());
            assertEquals(2, initial.combats().stream().flatMap(history -> history.events().stream())
                    .filter(event -> event.command().kind() == Schema2CombatState.Kind.SET_SCENE_EXIT).count());
            assertEquals(4, initial.combats().stream().filter(history -> history.current().combatId().equals(west.id()))
                    .findFirst().orElseThrow().events().size());
            var emptyBattle = initial.combats().stream().map(history -> history.current())
                    .filter(battle -> battle.combatId().equals(empty.id())).findFirst().orElseThrow();
            assertTrue(emptyBattle.combatants().isEmpty());
            assertEquals(Schema2CombatState.Cover.TOTAL, emptyBattle.observation().cells().getFirst().cover());
            assertEquals(new Schema2CombatState.Position(0, 0), emptyBattle.handoff().exit());

            var exit = new Schema2CombatState.Position(2, 2);
            UUID sentry = namedCharacter(initial, "West sentry");
            UUID lookout = namedCharacter(initial, "Lookout");
            UUID westWolf = initial.space().monsters().stream().filter(monster -> monster.name().equals("West wolf"))
                    .findFirst().orElseThrow().id();
            UUID eastWolf = initial.space().monsters().stream().filter(monster -> monster.name().equals("East wolf"))
                    .findFirst().orElseThrow().id();
            UUID eastSentry = namedCharacter(initial, "East sentry");
            var westBattle = focusedBattle(host);
            assertEquals(exit, westBattle.handoff().exit());
            assertTrue(westBattle.handoff().arrivals().isEmpty());
            assertEquals(List.of(new Schema2CombatState.ObservationCellInput(exit, true, true, Schema2CombatState.Cover.HALF)),
                    westBattle.observation().cells());
            assertFalse(Schema2ObservationRules.visible(westBattle, westWolf, sentry));
            assertNull(Schema2ObservationRules.knownPosition(westBattle, westWolf, sentry));
            assertTrue(Schema2ObservationRules.hideAvailable(westBattle, sentry));

            CampaignSpaceFixtures.command(host, "focus-set", CampaignSpaceFixtures.target(eastRef));
            var eastBattle = focusedBattle(host);
            assertTrue(Schema2ObservationRules.visible(eastBattle, eastWolf, eastSentry));
            assertEquals(Schema2CombatState.Cover.THREE_QUARTERS, Schema2ObservationRules.cover(eastBattle, eastWolf, eastSentry));

            var westView = CampaignSpaceFixtures.command(host, "focus-set", CampaignSpaceFixtures.target(westRef));
            var edited = new Schema2CombatState.ObservationCellInput(exit, true, false, Schema2CombatState.Cover.NONE);
            westView = combat(host, westView, Schema2CombatState.Command.setObservationCell(edited));
            assertTrue(Schema2ObservationRules.visible(focusedBattle(host), westWolf, sentry));
            var ties = focusedBattle(host).combatants().stream().map(Schema2CombatState.Combatant::characterId).toList();
            westView = combat(host, westView, Schema2CombatState.Command.reenter(sentry, ties));
            assertEquals(3, draws.get());
            for (int i = 0; i < ties.size() && !sentry.equals(focusedBattle(host).activeActor()); i++) {
                westView = combat(host, westView, Schema2CombatState.Command.action(
                        Schema2CombatState.Kind.END_TURN, focusedBattle(host).activeActor()));
            }
            assertEquals(sentry, focusedBattle(host).activeActor());
            var withdraw = Schema2CombatState.Command.action(Schema2CombatState.Kind.WITHDRAW, sentry);
            var beforeWithdrawal = westView;
            assertEquals("S2_COMBAT_EXIT_NOT_REACHED", assertThrows(StorageException.class,
                    () -> combat(host, beforeWithdrawal, withdraw)).getMessage());
            westView = combat(host, westView, Schema2CombatState.Command.move(sentry,
                    List.of(new Schema2CombatState.Position(2, 3), new Schema2CombatState.Position(3, 3))));
            var flow = focusedBattle(host).activeFlow();
            assertNotNull(flow);
            var window = flow.windows().getLast();
            var opportunity = window.opportunities().stream().filter(option -> westWolf.equals(option.actorId()))
                    .findFirst().orElseThrow();
            westView = combat(host, westView, Schema2CombatState.Command.reaction(Schema2CombatState.Kind.PASS_REACTION,
                    westWolf, null, flow.flowKey(), flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey()));
            flow = focusedBattle(host).activeFlow();
            window = flow.windows().getLast();
            assertEquals(Schema2CombatState.WindowStatus.CLOSED, window.status());
            westView = combat(host, westView, Schema2CombatState.Command.continuation(
                    sentry, flow.flowKey(), flow.leafFrameKey(), window.windowKey()));
            assertNull(focusedBattle(host).activeFlow());
            westView = combat(host, westView, Schema2CombatState.Command.move(sentry, List.of(exit)));
            assertTrue(focusedBattle(host).handoff().arrivals().contains(sentry));
            combat(host, westView, withdraw);
            var state = host.accessSnapshot().snapshot().domains();
            var world = CampaignSpaceData.Ref.world(west.nodeId());
            assertEquals(world, CampaignSpaceCommands.position(state, sentry).space());
            assertEquals(List.of(sentry), focusedBattle(host).handoff().withdrawals().stream()
                    .map(Schema2CombatState.Withdrawal::actorId).toList());

            combat(host, host.current(), Schema2CombatState.Command.action(Schema2CombatState.Kind.CONFIRM_CEASEFIRE, null));
            var lookoutPosition = CampaignSpaceCommands.position(host.accessSnapshot().snapshot().domains(), lookout);
            assertNotEquals(exit, lookoutPosition.grid());
            var input = new JsonObject();
            input.add("subjects", JsonParser.parseString("""
                    [{"id":"%s","version":"%d"}]
                    """.formatted(lookout, lookoutPosition.version())));
            var afterLeave = CampaignSpaceFixtures.command(host, "scene-leave", input);
            var saved = host.save(id(), afterLeave.epoch(), afterLeave.revision());
            host.end(id(), afterLeave.epoch(), afterLeave.revision());
            host.open(saved.fileKey());
            assertEquals(world, CampaignSpaceCommands.position(host.accessSnapshot().snapshot().domains(), lookout).space());
            CampaignSpaceFixtures.command(host, "focus-set", CampaignSpaceFixtures.target(eastRef));
            assertEquals(eastBattle, focusedBattle(host));
            CampaignSpaceFixtures.command(host, "focus-set", CampaignSpaceFixtures.target(westRef));
            assertEquals(Schema2CombatState.Status.EXPLORATION, focusedBattle(host).status());
            assertEquals(List.of(edited), focusedBattle(host).observation().cells());
            assertEquals(3, draws.get());
        }
    }

    private static CampaignSpaceData.Scene namedScene(CampaignDomainData.State state, String name) {
        return state.space().scenes().stream().filter(scene -> scene.name().equals(name)).findFirst().orElseThrow();
    }

    private static UUID namedCharacter(CampaignDomainData.State state, String name) {
        return state.characters().stream().filter(character -> character.name().equals(name)).findFirst().orElseThrow().id();
    }

    private static Schema2CombatState.Battle focusedBattle(CampaignStorageService host) {
        return CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
    }

    private static void rejectsMalformedAuthoredCellsAndExcessivePreparation(Path root) throws Exception {
        try (var host = new CampaignStorageService(root, boundary -> fail("Rejected pack began persistent initialization"))) {
            for (String invalid : List.of(
                    "\"observationCells\":[{\"x\":8,\"y\":2,\"hideAllowed\":true,\"blocksSight\":true,\"cover\":\"HALF\"}]",
                    "\"observationCells\":[{\"x\":2,\"y\":2,\"hideAllowed\":\"true\",\"blocksSight\":true,\"cover\":\"HALF\"}]",
                    "\"observationCells\":[{\"x\":2,\"y\":2,\"hideAllowed\":true,\"blocksSight\":true,\"cover\":\"SHIELD\"}]",
                    "\"observationCells\":[{\"x\":2,\"y\":2,\"hideAllowed\":false,\"blocksSight\":false,\"cover\":\"NONE\"}]",
                    "\"withdrawalCell\":[{\"x\":0,\"y\":0},{\"x\":1,\"y\":0}]",
                    "\"withdrawalCell\":{\"x\":0,\"y\":0},\"withdrawalCell\":{\"x\":1,\"y\":0}",
                    "\"withdrawalCell\":{\"x\":0,\"y\":8}")) {
                String json = markedScenes().toString();
                String source = invalid.startsWith("\"withdrawalCell\"") ? "\"withdrawalCell\":{\"x\":0,\"y\":0}"
                        : "\"observationCells\":[{\"x\":2,\"y\":2,\"hideAllowed\":false,\"blocksSight\":false,\"cover\":\"TOTAL\"}]";
                assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(bytes(json.replace(source, invalid))));
            }
            var duplicate = markedScenes();
            var duplicateCells = duplicate.getAsJsonArray("scenes").get(2).getAsJsonObject().getAsJsonArray("observationCells");
            duplicateCells.add(duplicateCells.get(0).deepCopy());
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(CampaignJson.canonical(duplicate)));

            var excessiveScene = markedScenes();
            var scene = excessiveScene.getAsJsonArray("scenes").get(2).getAsJsonObject();
            scene.add("observationCells", authoredCells(33));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(CampaignJson.canonical(excessiveScene)));
            var scenes = excessiveScene.getAsJsonArray("scenes");
            for (var entry : scenes) entry.getAsJsonObject().add("observationCells", authoredCells(32));
            for (int i = 3; i <= 4; i++) {
                var extraScene = scene.deepCopy();
                extraScene.addProperty("key", "extra-" + i);
                extraScene.add("observationCells", authoredCells(i == 3 ? 32 : 1));
                scenes.add(extraScene);
            }
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(CampaignJson.canonical(excessiveScene)));
            assertEquals("IDLE", host.status().state());
            assertTrue(host.savedCampaigns().isEmpty());
            try (var runs = Files.list(root.resolve("runs"))) {
                assertEquals(0, runs.count());
            }
        }
    }

    private static JsonArray authoredCells(int count) {
        var cells = new JsonArray();
        for (int i = 0; i < count; i++) cells.add(JsonParser.parseString("""
                {"x":%d,"y":%d,"hideAllowed":true,"blocksSight":false,"cover":"NONE"}
                """.formatted(i % 8, i / 8)));
        return cells;
    }

    private static void assertStartingFacts(CampaignDomainData.State state) {
        assertEquals(2, state.nodes().size());
        assertEquals(Set.of("三猪小径", "克拉格莫藏身处"),
                state.nodes().stream().map(CampaignDomainData.Node::name).collect(Collectors.toSet()));
        assertEquals(state.nodes().get(1).id(), state.nodes().getFirst().adjacent().getFirst());
        assertEquals(state.nodes().getFirst().id(), state.nodes().get(1).adjacent().getFirst());
        assertEquals(1, state.space().scenes().size());
        assertEquals("RULES", state.space().scenes().getFirst().resolution());
        assertEquals("SCENE", state.space().focus().space().kind());
        assertEquals(5, state.positions().size());
        assertEquals(1, state.space().monsters().size());
        assertEquals("monster.wolf", state.space().monsters().getFirst().rule().ruleKey());
        assertEquals(11, state.space().monsters().getFirst().hitPoints());
        assertEquals(4, state.characters().size());
        assertEquals(Set.of("class.rogue", "class.cleric", "class.wizard", "class.fighter"), state.characters().stream()
                .map(c -> c.history().current().characterClass().ruleKey()).collect(Collectors.toSet()));
        for (var character : state.characters()) {
            assertEquals("PC", character.kind());
            var current = character.history().current();
            assertEquals(1, current.level());
            assertEquals(current.maximumHitPoints(), current.hitPoints());
            assertTrue(current.equipment().stream().anyMatch(item -> item.location().equals("MAIN_HAND")));
            if (current.characterClass().ruleKey().equals("class.cleric")) assertEquals(3, current.knownCantrips().size());
            if (current.characterClass().ruleKey().equals("class.wizard")) {
                assertEquals(3, current.knownCantrips().size());
                assertEquals(2, current.spellbook().prepared().size());
            }
        }
    }

    private static Set<UUID> subjects(CampaignDomainData.State state) {
        Set<UUID> ids = new HashSet<>();
        state.positions().forEach(position -> ids.add(position.characterId()));
        state.nodes().forEach(node -> ids.add(node.id()));
        state.space().scenes().forEach(scene -> ids.add(scene.id()));
        return ids;
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String id() { return UUID.randomUUID().toString(); }

    private static void assertCode(String code, Runnable action) {
        assertEquals(code, assertThrows(StorageException.class, action::run).code());
    }
}
