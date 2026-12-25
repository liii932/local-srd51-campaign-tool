package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentInput;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CharacterRuntime.HealthInput;
import com.dndtool.service.Schema2CharacterRuntime.RestInput;
import com.dndtool.service.storage.CampaignExtraAttackIntegrationTest.Fixture;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.Schema2CombatState.*;
import static org.junit.jupiter.api.Assertions.*;

class CampaignChannelDivinityIntegrationTest {
    @TempDir Path temporary;
    private static final String CHANNEL = "resource.channel_divinity";
    private static final String SLOT = "resource.cleric.slot1";

    @Test void healingCostsOneSharedUseAndCommitsEveryTargetOnceEvenAcrossRetryAndReopen() throws Exception {
        try (var game = new Fixture(temporary)) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "生命领域的分配");
            UUID cleric = cleric(game), guard = game.character("卫士", "NPC");
            PlayerSpaceFixture.placeAtWorld(game.service, cleric, guard);
            game.characterCommand(id(), cleric, new Schema2CharacterRuntime.Command("RESOURCE_SPENT",
                    game.rule("character.resource", SLOT), 1, null, null));
            advance(game, cleric);
            assertEquals(3, resource(game, cleric, SLOT).maximum());
            assertEquals(2, resource(game, cleric, SLOT).current());
            var rejected = assertThrows(StorageException.class, () -> game.characterCommand(id(), cleric,
                    new Schema2CharacterRuntime.Command("RESOURCE_SPENT", game.rule("character.resource", CHANNEL), 1, null, null)));
            assertEquals("S2_RESOURCE_FEATURE_OWNER_REQUIRED", rejected.getMessage());
            for (UUID target : List.of(cleric, guard)) { damage(game, target); damage(game, target); }
            holySymbol(game, cleric);
            game.startBattle("庭院", List.of(new Deployment(cleric,new Position(1,1),0),
                    new Deployment(guard,new Position(7,1),1)),20,1);
            int self = (int)(game.card(cleric).maximumHitPoints() / 2 - game.card(cleric).hitPoints());
            int other = (int)(game.card(guard).maximumHitPoints() / 2 - game.card(guard).hitPoints());
            assertTrue(self > 0 && other > 0 && self + other <= 10);
            var invalid = Command.preserveLife(cleric,List.of(new HealingAllocation(cleric,self),new HealingAllocation(guard,other+1)));
            game.reject(invalid,"S2_PRESERVE_LIFE_ALLOCATION");
            var command = Command.preserveLife(cleric,List.of(new HealingAllocation(guard,other),new HealingAllocation(cleric,self)));
            String request = id();
            var at = game.access();
            var input = game.combatInput(command);
            game.failure = CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE;
            assertThrows(IllegalStateException.class, () -> game.submit(request, at, input, null));
            assertEquals(at, game.access());
            var accepted = game.submit(request, at, input, null);
            var after = game.access();
            assertEquals(0, resource(game, cleric, CHANNEL).current());
            assertEquals(2, resource(game, cleric, SLOT).current());
            assertEquals(0, game.actor(cleric).actionsRemaining());
            assertEquals(3, latest(game).healthChanges().size());
            assertTrue(latest(game).rolls().isEmpty());
            for (UUID target : List.of(guard, cleric)) assertEquals(game.card(target).maximumHitPoints() / 2, game.card(target).hitPoints());
            var replay = game.submit(request,at,input,null);
            assertTrue(replay.lastCommand().replayed());
            assertEquals(accepted.lastCommand().acceptedRevision(), replay.lastCommand().acceptedRevision());
            assertEquals(after, game.access());
            String ended = game.end();
            game.service.open(ended);
            assertEquals(after.snapshot(), game.access().snapshot());
            game.combat(Command.action(Kind.END_TURN, cleric));
            assertEquals(guard, game.battle().activeActor());
            assertTrue(game.actor(guard).prone());
            game.combat(Command.action(Kind.STAND_UP, guard));
            game.combat(Command.action(Kind.END_TURN, guard));
            assertTrue(game.actor(cleric).actionAvailable());
            game.reject(Command.action(Kind.TURN_UNDEAD, cleric), "S2_CHANNEL_DIVINITY_UNAVAILABLE");
            game.leaveBattle(cleric, guard);
            rest(game,cleric,"REST_STARTED","SHORT_REST",null,0);
            rest(game,cleric,"TIME_ADVANCED",null,"LIGHT",60);
            assertEquals(0,resource(game,cleric,CHANNEL).current());
            rest(game,cleric,"REST_COMPLETED",null,null,0);
            assertEquals(1,resource(game,cleric,CHANNEL).current());
            assertEquals(2,resource(game,cleric,SLOT).current());
        }
    }

    @Test void capturedCreatureRemainsAnOccupantAndBecomesATargetAgainAfterRelease() throws Exception {
        try (var game = new Fixture(temporary)) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "生命领域与俘虏");
            UUID cleric = cleric(game), guard = game.character("卫士", "PC");
            advance(game, cleric);
            holySymbol(game, cleric);
            UUID sword = UUID.randomUUID();
            game.equipment(sword.toString(), guard, "ITEM_ACQUIRED", new EquipmentInput(sword,
                    game.rule("equipment.item", "item.greatsword"), "CARRIED", "取得巨剑"));
            game.equipment(id(), guard, "ITEM_EQUIPPED", new EquipmentInput(sword, null, "BOTH_HANDS", "持巨剑"));
            UUID prisoner = UUID.randomUUID();
            game.dice.addAll(List.of(20, 10, 1));
            CampaignDomainsCombatIntegrationTest.startScene(game.service,
                    List.of(new Deployment(guard, new Position(1, 1), 0), new Deployment(cleric, new Position(1, 2), 0)),
                    List.of(new MonsterDeployment(prisoner, game.rule("adventure.monster", "monster.goblin"), new Position(2, 1), 1)));
            game.combat(Command.action(Kind.BEGIN_ATTACK, guard));
            game.combat(Command.attack(guard, prisoner, sword), 18, 5, 5);
            var flow = game.battle().activeFlow();
            game.combat(Command.knockout(Kind.KNOCK_OUT, guard, flow.flowKey(), flow.leafFrameKey()), 4);
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            game.combat(Command.action(Kind.EXPLORATION_CAPTURE_MONSTER, prisoner));
            game.combat(Command.reenter(cleric, List.of(cleric, guard)), 20, 1);

            var view = game.service.current().domain().getAsJsonArray("combats").get(0).getAsJsonObject();
            assertEquals(3, view.getAsJsonObject("current").getAsJsonArray("combatants").size());
            assertFalse(view.getAsJsonObject("turnBudgets").has(prisoner.toString()));
            assertTrue(view.getAsJsonArray("weaponTargets").isEmpty());
            assertTrue(view.getAsJsonObject("preserveLifeTargets").isEmpty());
            var allocation = Command.preserveLife(cleric, List.of(new HealingAllocation(prisoner, 1)));
            game.reject(allocation, "S2_PRESERVE_LIFE_ALLOCATION");
            assertEquals(1, resource(game, cleric, CHANNEL).current());
            assertEquals(0, monster(game, prisoner).hitPoints());

            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            game.combat(Command.action(Kind.EXPLORATION_RELEASE_MONSTER, prisoner));
            game.combat(Command.reenter(cleric, List.of(cleric, guard, prisoner)), 20, 10, 1);
            view = game.service.current().domain().getAsJsonArray("combats").get(0).getAsJsonObject();
            assertTrue(view.getAsJsonObject("turnBudgets").has(prisoner.toString()));
            assertEquals(prisoner.toString(), view.getAsJsonArray("weaponTargets").get(0).getAsString());
            assertTrue(view.getAsJsonObject("preserveLifeTargets").has(prisoner.toString()));
            game.combat(allocation);
            assertEquals(1, monster(game, prisoner).hitPoints());
        }
    }

    @Test void hearingAtThirtyFeetPersistsAndDamageEndsOnlyTheFailedSave() throws Exception {
        try (var game = new Fixture(temporary)) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "驱散亡灵的范围");
            UUID cleric = cleric(game), guard = game.character("护卫","PC");
            advance(game,cleric);
            holySymbol(game,cleric);
            UUID dagger = game.equip(guard);
            UUID near = UUID.fromString("10000000-0000-4000-8000-000000000001");
            UUID seen = UUID.fromString("20000000-0000-4000-8000-000000000002");
            UUID far = UUID.fromString("30000000-0000-4000-8000-000000000003");
            var skeleton = game.rule("adventure.monster","monster.skeleton");
            game.dice.addAll(List.of(20,17,3,2,1));
            CampaignDomainsCombatIntegrationTest.startScene(game.service,
                    List.of(new Deployment(cleric,new Position(1,1),0),new Deployment(guard,new Position(6,1),0)),
                    List.of(new MonsterDeployment(near,skeleton,new Position(7,1),1),
                            new MonsterDeployment(seen,skeleton,new Position(1,3),1),
                            new MonsterDeployment(far,skeleton,new Position(8,1),1)));
            assertTrue(game.dice.isEmpty());
            game.combat(Command.setObservationCell(new ObservationCellInput(new Position(4,1),false,true,Cover.NONE)));
            game.combat(Command.action(Kind.TURN_UNDEAD,cleric),1,20);
            var saves = latest(game).turnUndeadSaves();
            assertEquals(List.of(near,seen),saves.stream().map(TurnUndeadSave::targetId).toList());
            assertFalse(saves.getFirst().sawCaster());
            assertTrue(saves.getFirst().heardCaster());
            assertFalse(saves.getFirst().check().success());
            assertTrue(saves.getLast().check().success());
            var effect = monster(game,near).turned();
            assertEquals(60, effect.expiresAtSecond()-effect.startedAtSecond());
            assertNull(monster(game,seen).turned());
            assertNull(monster(game,far).turned());
            var beforeSave = game.access();
            String file = game.end();
            byte[] bytes = Files.readAllBytes(game.service.savedFile(file));
            var forged = CampaignArchiveFixture.expand(bytes);
            var history = forged.getAsJsonObject("domains").getAsJsonArray("combats").asList().getLast().getAsJsonObject();
            var record = history.getAsJsonArray("events").asList().getLast().getAsJsonObject().getAsJsonObject("resolution");
            record.getAsJsonArray("turnUndeadSaves").get(0).getAsJsonObject().addProperty("heardCaster",false);
            assertEquals("INVALID_FILE",assertThrows(StorageException.class,
                    () -> game.service.importFile(CampaignExtraAttackIntegrationTest.resign(forged))).code());
            game.service.open(file);
            assertEquals(beforeSave.snapshot(),game.access().snapshot());
            assertEquals(effect,monster(game,near).turned());
            assertEquals(0,resource(game,cleric,CHANNEL).current());
            game.combat(Command.action(Kind.END_TURN,cleric));
            assertEquals(guard,game.battle().activeActor());
            game.combat(Command.action(Kind.BEGIN_ATTACK,guard));
            game.combat(Command.attack(guard,near,dagger),17,2);
            assertNull(monster(game,near).turned());
        }
    }

    private static UUID cleric(Fixture game) {
        var input = new JsonObject();
        input.addProperty("name","生命牧师"); input.addProperty("kind","PC");
        input.addProperty("classKey","cleric"); input.addProperty("backgroundKey","acolyte");
        return UUID.fromString(CampaignSpaceFixtures.command(game.service,"character-create",input).lastCommand().subjectId());
    }
    private static void advance(Fixture game, UUID cleric) {
        game.characterCommand(id(),cleric,new Schema2CharacterRuntime.Command("CHARACTER_ADVANCED",null,0,null,
                "FIXED_AVERAGE",game.rule("character.class","class.cleric"),GrowthChoices.EMPTY));
    }
    private static void holySymbol(Fixture game, UUID cleric) {
        UUID item = UUID.randomUUID();
        game.equipment(item.toString(),cleric,"ITEM_ACQUIRED",new EquipmentInput(item,game.rule("equipment.item","item.holy_symbol"),"CARRIED","取得圣徽"));
        game.equipment(id(),cleric,"ITEM_EQUIPPED",new EquipmentInput(item,null,"OFF_HAND","持用圣徽"));
    }
    private static void damage(Fixture game, UUID target) {
        var hit = new HealthInput(game.rule("adventure.health","health.srd2014"),
                game.rule("adventure.vital_effect","vital_effect.dm_damage"),null,"固定伤害");
        game.characterCommand(id(),target,new Schema2CharacterRuntime.Command("HEALTH_EFFECT_RESOLVED",null,0,
                null,null,null,GrowthChoices.EMPTY,null,null,null,hit));
    }
    private static void rest(Fixture game, UUID target, String kind, String type, String activity, int minutes) {
        game.characterCommand(id(),target,new Schema2CharacterRuntime.Command(kind,null,0,null,null,null,
                GrowthChoices.EMPTY,new RestInput(type,activity,minutes,0,Map.of())));
    }
    private static Schema2CharacterRuntime.ResourceState resource(Fixture game, UUID actor, String name) {
        return game.card(actor).resources().stream().filter(row -> row.identity().ruleKey().equals(name)).findFirst().orElseThrow();
    }
    private static Resolution latest(Fixture game) {
        return CampaignSpaceCommands.currentBattle(game.state()).events().getLast().resolution();
    }
    private static MonsterInstance monster(Fixture game, UUID subject) {
        return game.battle().monsters().stream().filter(row -> row.monsterId().equals(subject)).findFirst().orElseThrow();
    }
    private static String id() { return UUID.randomUUID().toString(); }
}
