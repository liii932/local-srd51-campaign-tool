package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentInput;
import com.dndtool.service.storage.CampaignExtraAttackIntegrationTest.Fixture;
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

class CampaignCombatHandoffIntegrationTest {
    @TempDir Path temporary;

    @Test void sameSavedHitSupportsEitherOutcomeAndWithdrawalCommitsOnlyTheActualMover() throws Exception {
        try (var game = new Fixture(temporary.resolve("crossroads"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "岔路交接");
            UUID fighter = game.character("佩剑战士", "PC"), ally = game.character("警戒者", "PC");
            UUID node = PlayerSpaceFixture.placeAtWorld(game.service, fighter, ally);
            UUID sword = UUID.randomUUID();
            game.equipment(sword.toString(), fighter, "ITEM_ACQUIRED",
                    new EquipmentInput(sword, game.rule("equipment.item", "item.greatsword"), "CARRIED", "取得巨剑"));
            game.equipment(id(), fighter, "ITEM_EQUIPPED", new EquipmentInput(sword, null, "BOTH_HANDS", "双手持剑"));
            UUID goblin = monster(game, "monster.goblin", "守门者");
            var start = new Position(2, 2);
            var guard = new Position(1, 2);
            var exit = new Position(3, 3);
            game.startBattle("岔路", List.of(new Deployment(fighter, start, 0),
                    new Deployment(ally, new Position(7, 7), 0), new Deployment(goblin, guard, 1)), 20, 10, 5);
            var scene = game.battle().combatId();
            game.combat(Command.setSceneExit(exit));
            game.reject(Command.action(Kind.WITHDRAW, fighter), "S2_COMBAT_EXIT_NOT_REACHED");
            game.combat(Command.action(Kind.BEGIN_ATTACK, fighter));
            game.combat(Command.attack(fighter, goblin, sword), 18, 6, 5);
            var hit = lastAttack(game);
            assertEquals(AttackStatus.DAMAGE_PENDING_OUTCOME, hit.status());
            assertEquals(7, monsterState(game, goblin).hitPoints());
            game.reject(Command.action(Kind.CONFIRM_CEASEFIRE, null), "ACTION_FLOW_BUSY");
            String pending = reopen(game);
            assertEquals(hit, lastAttack(game));

            game.combat(choice(game, Kind.DECLINE_KNOCKOUT, fighter));
            assertEquals(KnockoutDisposition.DECLINED, lastAttack(game).knockout().disposition());
            assertTrue(monsterState(game, goblin).dead());
            assertNull(monsterState(game, goblin).stableRecoverySecond());
            assertEquals(hit.damageDice(), lastAttack(game).damageDice());
            reopen(game);
            assertTrue(monsterState(game, goblin).dead());
            game.end();
            game.service.open(pending);

            retryAfterRollback(game, choice(game, Kind.KNOCK_OUT, fighter), 2);
            assertEquals(hit.damageDice(), lastAttack(game).damageDice());
            assertEquals(new KnockoutEvidence(KnockoutDisposition.KNOCKED_OUT, 2), lastAttack(game).knockout());
            var down = monsterState(game, goblin);
            assertEquals(0, down.hitPoints());
            assertTrue(down.prone());
            assertFalse(down.dead());
            assertEquals(7200L, down.stableRecoverySecond());
            var gear = game.card(fighter).equipment();
            long hp = game.card(fighter).hitPoints();
            game.combat(Command.move(fighter, List.of(exit)));
            var atExit = CampaignSpaceCommands.position(game.state(), fighter);
            assertEquals(exit, atExit.grid());
            retryAfterRollback(game, Command.action(Kind.WITHDRAW, fighter));
            var outside = CampaignSpaceCommands.position(game.state(), fighter);
            assertEquals(atExit.version() + 1, outside.version());
            assertEquals(Ref.world(node), outside.space());
            assertNull(outside.grid());
            assertEquals(exit, game.battle().handoff().withdrawals().getFirst().position());
            assertTrue(game.battle().combatants().stream().noneMatch(actor -> actor.characterId().equals(fighter)));
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            reopen(game);
            assertEquals(Status.EXPLORATION, game.battle().status());
            assertEquals(outside, CampaignSpaceCommands.position(game.state(), fighter));
            assertEquals(gear, game.card(fighter).equipment());
            assertEquals(hp, game.card(fighter).hitPoints());
            assertEquals(guard, game.actor(goblin).position());
            assertEquals(down, monsterState(game, goblin));
            assertEquals(Ref.scene(scene), CampaignSpaceCommands.position(game.state(), ally).space());
            long elapsed = game.state().space().clock(Ref.scene(scene)).second();
            game.combat(Command.advanceTime(ally, 60));
            assertEquals(elapsed + 60, game.state().space().clock(Ref.scene(scene)).second());
            assertEquals(down, monsterState(game, goblin));
            reopen(game);
            assertEquals(down.stableRecoverySecond(), monsterState(game, goblin).stableRecoverySecond());
        }
    }

    @Test void losingSideKeepsItsInterruptedCellAndDroppedItemThroughCeasefireAndReopen() throws Exception {
        try (var game = new Fixture(temporary.resolve("bridge"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "桥边交接");
            UUID fighter = game.character("携匕首的战士", "PC");
            PlayerSpaceFixture.placeAtWorld(game.service, fighter);
            UUID dagger = game.equip(fighter);
            UUID hound = monster(game, "monster.hell_hound", "桥边守卫");
            var start = new Position(2, 2);
            var exit = new Position(4, 2);
            game.startBattle("桥边", List.of(new Deployment(fighter, start, 0),
                    new Deployment(hound, new Position(1, 2), 1)), 20, 3);
            var scene = game.battle().combatId();
            game.combat(Command.setSceneExit(exit));
            game.combat(Command.move(fighter, List.of(new Position(3, 2), exit)));
            var flow = game.battle().activeFlow();
            var window = flow.windows().getLast();
            var reaction = window.opportunities().stream().filter(op -> op.actorId().equals(hound)).findFirst().orElseThrow();
            var rule = game.rule("adventure.monster", "monster.hell_hound");
            var bite = new EntryIdentity(rule, "actions", rule.moduleKey(), "bite");
            game.combat(Command.monsterOpportunityAttack(hound, bite, flow.flowKey(), flow.leafFrameKey(),
                    window.windowKey(), reaction.opportunityKey()), 18, 5, 6, 5);
            assertTrue(lastAttack(game).opportunityAttack());
            game.combat(choice(game, Kind.KNOCK_OUT, hound), 1);
            game.continueMovement(fighter);
            assertEquals(start, game.actor(fighter).position());
            assertEquals(0, game.actor(fighter).movementSpentHalfFeet());
            assertTrue(game.battle().handoff().withdrawals().isEmpty());
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            reopen(game);
            var pc = game.card(fighter);
            assertEquals(0, pc.hitPoints());
            assertTrue(pc.health().stable());
            assertFalse(pc.health().dead());
            assertTrue(game.actor(fighter).prone());
            assertEquals(start, CampaignSpaceCommands.position(game.state(), fighter).grid());
            var item = pc.equipment().stream().filter(e -> dagger.equals(e.itemId())).findFirst().orElseThrow();
            assertEquals("GROUND", item.location());
            assertEquals(scene, item.groundCombatId());
            assertEquals(start, new Position(item.groundX(), item.groundY()));
            assertTrue(monsterState(game, hound).hitPoints() > 0);
            assertEquals(new Position(1, 2), game.actor(hound).position());
            assertEquals(Status.EXPLORATION, game.battle().status());
        }
    }

    private static UUID monster(Fixture game, String key, String name) {
        var input = new JsonObject();
        input.addProperty("name", name);
        input.add("monster", CampaignDomainCodec.toJson(game.rule("adventure.monster", key)));
        return UUID.fromString(CampaignSpaceFixtures.command(game.service, "monster-create", input).lastCommand().subjectId());
    }

    private static CampaignSpaceData.Monster monsterState(Fixture game, UUID id) {
        return game.state().space().monsters().stream().filter(monster -> monster.id().equals(id)).findFirst().orElseThrow();
    }

    private static AttackAttempt lastAttack(Fixture game) {
        return game.battle().flows().stream().flatMap(flow -> flow.attacks().stream()).reduce((a, b) -> b).orElseThrow();
    }

    private static Command choice(Fixture game, Kind kind, UUID attacker) {
        var flow = game.battle().activeFlow();
        return Command.knockout(kind, attacker, flow.flowKey(), flow.leafFrameKey());
    }

    private static void retryAfterRollback(Fixture game, Command command, Integer... rolls) {
        var before = game.access();
        var input = game.combatInput(command);
        String request = id();
        game.failure = CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE;
        game.dice.addAll(List.of(rolls));
        assertEquals("injected transaction failure", assertThrows(IllegalStateException.class,
                () -> game.submit(request, before, input, null)).getMessage());
        assertEquals(before, game.access());
        assertTrue(game.dice.isEmpty());
        game.dice.addAll(List.of(rolls));
        var accepted = game.submit(request, before, input, null);
        var replay = game.submit(request, before, input, null);
        assertTrue(replay.lastCommand().replayed());
        assertEquals(accepted.lastCommand().acceptedRevision(), replay.lastCommand().acceptedRevision());
        assertTrue(game.dice.isEmpty());
        assertEquals(1, game.state().roots().stream().filter(root -> root.operationId().toString().equals(request)).count());
    }

    private static String reopen(Fixture game) throws Exception {
        var before = game.access();
        String saved = game.service.save(id(), before.epoch(), before.revision()).fileKey();
        String ended = game.end();
        var codec = new CampaignCodec();
        for (String key : List.of(saved, ended))
            assertEquals(before.snapshot(), codec.decode(Files.readAllBytes(game.service.savedFile(key))).snapshot());
        game.service.open(ended);
        assertNotEquals(before.epoch(), game.access().epoch());
        assertEquals(before.snapshot(), game.access().snapshot());
        return saved;
    }

    private static String id() { return UUID.randomUUID().toString(); }
}
