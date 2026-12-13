package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentInput;
import com.dndtool.service.Schema2ObservationRules;
import com.dndtool.service.storage.CampaignExtraAttackIntegrationTest.Fixture;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.Schema2CombatState.*;
import static com.dndtool.service.storage.CampaignSpaceData.Ref;
import static org.junit.jupiter.api.Assertions.*;

class CampaignCaptiveIntegrationTest {
    @TempDir Path temporary;

    @Test void capturedOccupantBlocksMovementButCannotActBeTargetedOrChangeOpening() throws Exception {
        try (var game = new Fixture(temporary.resolve("captive-opening"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "护送俘虏");
            UUID fighter = game.character("护卫", "PC"), weapon = game.equip(fighter);
            PlayerSpaceFixture.placeAtWorld(game.service, fighter);
            UUID captive = monster(game, "monster.hell_hound", "被俘猎犬");
            UUID first = monster(game, "monster.hell_hound", "林间猎犬");
            UUID second = monster(game, "monster.hell_hound", "路口猎犬");
            var cell = new Position(4, 2);
            game.startBattle("护送途中", List.of(new Deployment(fighter, new Position(5, 1), 0),
                    new Deployment(captive, cell, 1), new Deployment(first, new Position(3, 2), 1),
                    new Deployment(second, new Position(8, 8), 1)), 20, 10, 6, 4);
            Command capture = Command.action(Kind.EXPLORATION_CAPTURE_MONSTER, captive);
            game.reject(capture, "S2_EXPLORATION_REQUIRED");
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            game.reject(Command.action(Kind.EXPLORATION_RELEASE_MONSTER, captive), "S2_MONSTER_DISPOSITION");
            var before = game.access();
            var original = monster(game, captive);
            var placement = CampaignSpaceCommands.position(game.state(), captive);
            var input = game.combatInput(capture);
            String request = UUID.randomUUID().toString();
            game.failure = CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE;
            assertEquals("injected transaction failure",
                    assertThrows(IllegalStateException.class, () -> game.submit(request, before, input, null)).getMessage());
            assertEquals(before, game.access());

            var accepted = game.submit(request, before, input, null).lastCommand();
            var replay = game.submit(request, before, input, null).lastCommand();
            assertTrue(replay.replayed());
            assertEquals(accepted.sequence(), replay.sequence());
            assertEquals(accepted.acceptedRevision(), replay.acceptedRevision());
            assertEquals(placement, CampaignSpaceCommands.position(game.state(), captive));
            var captured = monster(game, captive);
            assertEquals(MonsterDisposition.CAPTURED, captured.disposition());
            assertEquals(original.id(), captured.id());
            assertEquals(original.rule(), captured.rule());
            assertEquals(original.hitPoints(), captured.hitPoints());
            assertEquals(original.actions(), captured.actions());
            assertEquals(original.version() + 1, captured.version());
            assertTrue(lastEvent(game).resolution().rolls().isEmpty());
            game.reject(capture, "S2_MONSTER_DISPOSITION");

            game.reject(Command.reenter(fighter, List.of(fighter, captive, first, second)), "S2_COMBAT_DEPLOYMENT");
            var opening = Command.reenter(fighter, List.of(fighter, second, first));
            game.reject(opening.withOpening(new OpeningInput(List.of(), List.of(new OpeningGroup(List.of(first, captive))))),
                    "S2_COMBAT_OPENING_MEMBER");
            game.reject(opening.withOpening(new OpeningInput(List.of(new OpeningGroup(List.of(captive))), List.of())),
                    "S2_COMBAT_OPENING_MEMBER");
            game.combat(opening.withOpening(new OpeningInput(List.of(), List.of(new OpeningGroup(List.of(first, second))))),
                    20, 8);
            assertEquals(List.of(fighter, second, first), game.battle().initiative().stream().map(Initiative::characterId).toList());
            assertEquals(List.of(fighter, first), lastEvent(game).resolution().rolls().stream().map(Roll::subjectId).toList());
            assertFalse(game.actor(captive).reactionAvailable());
            assertTrue(Schema2ObservationRules.visible(game.battle(), fighter, captive));
            assertEquals(cell, game.actor(captive).position());

            game.reject(Command.action(Kind.END_TURN, captive), "S2_COMBAT_ACTOR_INACTIVE");
            game.reject(Command.attack(fighter, captive, weapon), "S2_COMBAT_TARGET_UNKNOWN");
            var firstAttack = new ReadyTrigger(TriggerKind.ATTACK_COMPLETED, first, null);
            game.reject(Command.ready(fighter, new ReadyInput(firstAttack, ReadyResponseKind.ATTACK,
                    captive, weapon, List.of(), null)), "S2_COMBAT_TARGET_UNKNOWN");
            var captiveAttack = new ReadyTrigger(TriggerKind.ATTACK_COMPLETED, captive, null);
            game.reject(Command.ready(fighter, new ReadyInput(captiveAttack, ReadyResponseKind.ATTACK,
                    first, weapon, List.of(), null)), "S2_READY_TRIGGER");
            long readyTurn = game.battle().turnNumber();
            game.combat(Command.ready(fighter, new ReadyInput(firstAttack, ReadyResponseKind.ATTACK,
                    first, weapon, List.of(), null)));
            assertEquals(readyTurn + 3, game.battle().readyPreparations().getLast().expiresAtTurnNumber());
            var collision = assertThrows(StorageException.class,
                    () -> game.submit(UUID.randomUUID().toString(), game.access(),
                            game.combatInput(Command.move(fighter, List.of(cell))), null));
            assertEquals("SCENE_CELL_OCCUPIED", collision.code());
            game.combat(Command.move(fighter, List.of(new Position(5, 0))));
            assertNull(game.battle().activeFlow(), "Leaving the captive's reach creates no reaction window");
            game.combat(Command.action(Kind.END_TURN, fighter));
            game.combat(Command.action(Kind.END_TURN, second));
            var hound = monster(game, first).rule();
            game.combat(Command.breath(first, new EntryIdentity(hound, "actions", hound.moduleKey(), "fire_breath"), 0));
            var batch = game.battle().saveDamageBatches().getLast();
            assertEquals(BatchStatus.NO_TARGETS, batch.status());
            var captiveProof = batch.targetProof().candidates().stream()
                    .filter(candidate -> candidate.creature().creatureId().equals(captive)).findFirst().orElseThrow();
            assertFalse(captiveProof.included());
            assertEquals("CAPTURED_BYSTANDER", captiveProof.reason());
            assertTrue(lastEvent(game).resolution().rolls().isEmpty());
            assertEquals(captured, monster(game, captive));
            reopen(game);
            assertEquals(captured, monster(game, captive));
            assertFalse(game.actor(captive).reactionAvailable());
            game.combat(Command.action(Kind.END_TURN, first));
            assertEquals(fighter, game.battle().activeActor());
            assertEquals(ReadyStatus.EXPIRED, game.battle().readyPreparations().getLast().status());
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            game.combat(Command.action(Kind.EXPLORATION_RELEASE_MONSTER, captive));
            assertEquals(MonsterDisposition.FREE, monster(game, captive).disposition());
            assertEquals(captured.hitPoints(), monster(game, captive).hitPoints());
            game.combat(Command.reenter(fighter, List.of(fighter, captive, first, second)), 20, 1, 3, 4);
            assertTrue(game.battle().initiative().stream().anyMatch(turn -> turn.characterId().equals(captive)));
        }
    }

    @Test void fireBoltCannotTargetACaptiveAtItsKnownPosition() throws Exception {
        try (var game = new Fixture(temporary.resolve("captive-cantrip"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "俘虏与火焰箭");
            var wizardProfile = new JsonObject();
            wizardProfile.addProperty("name", "法师");
            wizardProfile.addProperty("kind", "PC");
            wizardProfile.addProperty("classKey", "wizard");
            wizardProfile.addProperty("backgroundKey", "acolyte");
            UUID wizard = UUID.fromString(CampaignSpaceFixtures.command(game.service, "character-create", wizardProfile)
                    .lastCommand().subjectId());
            PlayerSpaceFixture.placeAtWorld(game.service, wizard);
            UUID prisoner = monster(game, "monster.hell_hound", "俘虏");
            UUID opponent = monster(game, "monster.goblin", "对手");
            game.startBattle("火焰箭目标", List.of(new Deployment(wizard, new Position(1, 1), 0),
                    new Deployment(prisoner, new Position(2, 1), 1), new Deployment(opponent, new Position(3, 1), 1)),
                    20, 10, 1);
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            game.combat(Command.action(Kind.EXPLORATION_CAPTURE_MONSTER, prisoner));
            game.combat(Command.reenter(wizard, List.of(wizard, opponent)), 20, 1);

            var casting = game.rule("character.class_cantrips", "cantrips.wizard");
            var spell = game.rule("adventure.spell", "spell.fire_bolt");
            var view = game.service.current().domain().getAsJsonArray("combats").get(0).getAsJsonObject();
            var fireBoltTargets = view.getAsJsonArray("cantripChoices").asList().stream().map(row -> row.getAsJsonObject())
                    .filter(row -> "spell.fire_bolt".equals(row.getAsJsonObject("spell").get("ruleKey").getAsString()))
                    .map(row -> row.get("target").getAsString()).toList();
            assertTrue(fireBoltTargets.contains(opponent.toString()));
            assertFalse(fireBoltTargets.contains(prisoner.toString()));
            game.reject(Command.cast(wizard, new CastInput(casting, spell, List.of(prisoner), null, 0, null)),
                    "S2_SPELL_TARGET");
            assertTrue(game.actor(wizard).actionAvailable());
        }
    }

    @Test void soleCaptiveRecoversAtTheFourHourDeadlineAndRetainsItsDispositionOnTransfer() throws Exception {
        try (var game = new Fixture(temporary.resolve("captive-recovery"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "四小时恢复");
            UUID fighter = game.character("守卫", "PC");
            UUID world = PlayerSpaceFixture.placeAtWorld(game.service, fighter);
            UUID sword = UUID.randomUUID();
            game.equipment(sword.toString(), fighter, "ITEM_ACQUIRED",
                    new EquipmentInput(sword, game.rule("equipment.item", "item.greatsword"), "CARRIED", "取得巨剑"));
            game.equipment(UUID.randomUUID().toString(), fighter, "ITEM_EQUIPPED",
                    new EquipmentInput(sword, null, "BOTH_HANDS", "持巨剑"));
            UUID captive = monster(game, "monster.goblin", "地精");
            game.startBattle("交战处", List.of(new Deployment(fighter, new Position(1, 1), 0),
                    new Deployment(captive, new Position(2, 1), 1)), 20, 1);
            game.combat(Command.action(Kind.BEGIN_ATTACK, fighter));
            game.combat(Command.attack(fighter, captive, sword), 18, 5, 5);
            var flow = game.battle().activeFlow();
            game.combat(Command.knockout(Kind.KNOCK_OUT, fighter, flow.flowKey(), flow.leafFrameKey()), 4);
            assertEquals(List.of(new Roll("KNOCKOUT_RECOVERY_D4", captive, 4, 4)), lastEvent(game).resolution().rolls());
            assertEquals(14_400L, monster(game, captive).stableRecoverySecond());
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            game.combat(Command.action(Kind.EXPLORATION_CAPTURE_MONSTER, captive));
            game.reject(Command.reenter(fighter, List.of(fighter)), "S2_COMBAT_DEPLOYMENT");

            var departed = new JsonObject();
            departed.add("subjects", select(game, fighter, captive));
            CampaignSpaceFixtures.command(game.service, "scene-leave", departed);
            assertEquals(Ref.world(world), CampaignSpaceCommands.position(game.state(), captive).space());
            UUID destination = PlayerSpaceFixture.node(game.service, "窝棚");
            CampaignSpaceFixtures.command(game.service, "node-link", object("from", world, "to", destination));
            JsonObject travel = object("targetNodeId", destination, "minutes", 5, "adjudication", "押送地精");
            travel.add("subjects", select(game, captive));
            CampaignSpaceFixtures.command(game.service, "travel", travel);
            var scene = CampaignSpaceFixtures.command(game.service, "scene-create", object("name", "窝棚内",
                    "nodeId", destination, "width", 6, "height", 6, "resolution", "RULES")).lastCommand().subjectId();
            var entry = object("sceneId", scene);
            var occupants = select(game, captive);
            occupants.get(0).getAsJsonObject().addProperty("x", "2");
            occupants.get(0).getAsJsonObject().addProperty("y", "2");
            occupants.get(0).getAsJsonObject().addProperty("side", "1");
            entry.add("subjects", occupants);
            CampaignSpaceFixtures.command(game.service, "scene-enter", entry);
            assertEquals(1, game.battle().combatants().size());
            assertTrue(game.battle().combatParticipants().isEmpty());
            assertEquals(14_094L, monster(game, captive).stableRecoverySecond());
            assertEquals(0, monster(game, captive).hitPoints());
            assertTrue(monster(game, captive).captured());

            game.reject(Command.advanceTime(captive, 28_801), "S2_EXPLORATION_TIME_INPUT");
            game.combat(Command.advanceTime(captive, 14_093));
            assertEquals(14_093L, game.state().space().clock(Ref.scene(UUID.fromString(scene))).second());
            assertEquals(0, monster(game, captive).hitPoints());
            reopen(game);
            game.combat(Command.advanceTime(captive, 1));
            assertEquals(List.of(new CombatFact("MONSTER_STABLE_RECOVERED", captive, UUID.fromString(scene), null)),
                    lastEvent(game).resolution().facts().stream().filter(f -> f.kind().equals("MONSTER_STABLE_RECOVERED")).toList());
            var recovered = monster(game, captive);
            assertNull(recovered.stableRecoverySecond());
            assertEquals(1, recovered.hitPoints());
            assertTrue(recovered.captured());
            assertTrue(recovered.prone());
            assertTrue(lastEvent(game).resolution().rolls().isEmpty());
            game.combat(Command.advanceTime(captive, 28_800));
            assertEquals(recovered, monster(game, captive));
            assertTrue(lastEvent(game).resolution().facts().stream().noneMatch(f -> f.kind().equals("MONSTER_STABLE_RECOVERED")));
            reopen(game);
            assertEquals(recovered, monster(game, captive));
        }
    }

    private static com.dndtool.service.Schema2CombatHistory.Event lastEvent(Fixture game) {
        return CampaignSpaceCommands.currentBattle(game.state()).events().getLast();
    }

    private static void reopen(Fixture game) throws Exception {
        var before = game.access();
        var file = game.end();
        assertEquals(before.snapshot(), new CampaignCodec().decode(Files.readAllBytes(game.service.savedFile(file))).snapshot());
        game.service.open(file);
        assertEquals(before.snapshot(), game.access().snapshot());
    }

    private static CampaignSpaceData.Monster monster(Fixture game, UUID id) {
        return game.state().space().monsters().stream().filter(monster -> monster.id().equals(id)).findFirst().orElseThrow();
    }

    private static UUID monster(Fixture game, String key, String name) {
        var input = object("name", name);
        input.add("monster", CampaignDomainCodec.toJson(game.rule("adventure.monster", key)));
        return UUID.fromString(CampaignSpaceFixtures.command(game.service, "monster-create", input).lastCommand().subjectId());
    }

    private static JsonArray select(Fixture game, UUID... ids) {
        var subjects = new JsonArray();
        for (UUID id : ids) subjects.add(object("id", id, "version", CampaignSpaceCommands.position(game.state(), id).version()));
        return subjects;
    }

    private static JsonObject object(Object... pairs) {
        var input = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) input.addProperty((String) pairs[i], pairs[i + 1].toString());
        return input;
    }
}
