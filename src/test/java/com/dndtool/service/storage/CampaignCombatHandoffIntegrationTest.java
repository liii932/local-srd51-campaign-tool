package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.service.CampaignDomainEngine;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CharacterRuntime.CheckInput;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentItem;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentInput;
import com.dndtool.service.Schema2CharacterRuntime.HealthInput;
import com.dndtool.service.storage.CampaignExtraAttackIntegrationTest.Fixture;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.Schema2CombatState.*;
import static com.dndtool.service.Schema2CharacterRuntime.SCENE_DROPPED_ITEM_RECOVERED;
import static com.dndtool.service.storage.CampaignSpaceData.Ref;
import static com.dndtool.service.storage.CampaignRuleFixtures.fillChecks;
import static org.junit.jupiter.api.Assertions.*;

class CampaignCombatHandoffIntegrationTest {
    private final CampaignSpaceCommands spaces = new CampaignSpaceCommands(new CampaignDomainEngine());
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
            var pages = CampaignHistoryViewTest.startPageAtLastOperation(game.service.accessSnapshot().snapshot());
            var latest = pages.read(0, false);
            var events = latest.getAsJsonArray("combats").get(0).getAsJsonObject().getAsJsonArray("events");
            assertEquals(1, events.size());
            var ceasefire = events.get(0).getAsJsonObject().getAsJsonObject("ceasefire");
            assertEquals(fighter.toString(), ceasefire.getAsJsonArray("withdrawals").get(0)
                    .getAsJsonObject().get("actorId").getAsString());
            assertEquals(node.toString(), ceasefire.getAsJsonObject("positions").getAsJsonObject(fighter.toString())
                    .getAsJsonObject("space").get("id").getAsString());
            assertEquals(hp, ceasefire.getAsJsonObject("characters").getAsJsonObject(fighter.toString()).get("hitPoints").getAsLong());
            var earlier = pages.read(latest.get("olderBefore").getAsLong(), false);
            var battle = earlier.getAsJsonArray("combats").get(0).getAsJsonObject();
            assertEquals(CampaignCombatView.weaponAttackTotal(hit), battle.getAsJsonObject("attackTotals")
                    .get(hit.frameKey().toString()).getAsInt());
            assertEquals(latest, pages.read(0, false));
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

    @Test void losingSideRecoversItsOriginalDroppedItemsOneAtATimeAfterCeasefireAndReopen() throws Exception {
        try (var game = new Fixture(temporary.resolve("bridge"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "桥边交接");
            UUID fighter = game.character("携匕首的战士", "PC");
            UUID ally = game.character("同行护卫", "PC"), member = game.player(fighter);
            UUID node = PlayerSpaceFixture.placeAtWorld(game.service, fighter, ally);
            var other = new JsonObject();
            other.addProperty("nodeId", node.toString()); other.addProperty("name", "下游空地");
            other.addProperty("width", "8"); other.addProperty("height", "8"); other.addProperty("resolution", "RULES");
            UUID otherScene = UUID.fromString(CampaignSpaceFixtures.command(game.service, "scene-create", other).lastCommand().subjectId());
            UUID dagger = game.equip(fighter);
            UUID shield = UUID.randomUUID();
            game.equipment(shield.toString(), fighter, "ITEM_ACQUIRED",
                    new EquipmentInput(shield, game.rule("equipment.item", "item.shield"), "CARRIED", "取得盾牌"));
            game.equipment(id(), fighter, "ITEM_EQUIPPED", new EquipmentInput(shield, null, "OFF_HAND", "副手持盾"));
            var original = game.card(fighter).equipment();
            UUID hound = monster(game, "monster.hell_hound", "桥边守卫");
            var start = new Position(2, 2);
            var exit = new Position(4, 2);
            game.startBattle("桥边", List.of(new Deployment(fighter, start, 0),
                    new Deployment(ally, new Position(7, 7), 0), new Deployment(hound, new Position(1, 2), 1)), 20, 10, 3);
            var scene = game.battle().combatId();
            pickupsRemainPossibleNearOwnerCapacity(game, fighter, ally, hound, List.of(dagger, shield));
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
            assertNotNull(game.battle().activeFlow());
            rejectRecovery(game, recovery(game, fighter, dagger), "ACTION_FLOW_BUSY", null);
            game.continueMovement(fighter);
            rejectRecovery(game, recovery(game, fighter, dagger), "DOMAIN_REJECTED", "S2_EXPLORATION_REQUIRED");
            assertEquals(start, game.actor(fighter).position());
            assertEquals(0, game.actor(fighter).movementSpentHalfFeet());
            assertTrue(game.battle().handoff().withdrawals().isEmpty());
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            pickupsRemainPossibleAcrossArchiveBoundary(game, fighter, List.of(dagger, shield), List.of(fighter, ally, hound));
            reopen(game);
            var pc = game.card(fighter);
            assertEquals(0, pc.hitPoints());
            assertTrue(pc.health().stable());
            assertFalse(pc.health().dead());
            assertTrue(game.actor(fighter).prone());
            assertEquals(start, CampaignSpaceCommands.position(game.state(), fighter).grid());
            for (EquipmentItem item : pc.equipment()) {
                assertEquals("GROUND", item.location());
                assertEquals(scene, item.groundCombatId());
                assertEquals(start, new Position(item.groundX(), item.groundY()));
            }
            assertEquals(2, pc.equipment().size());
            assertTrue(monsterState(game, hound).hitPoints() > 0);
            assertEquals(new Position(1, 2), game.actor(hound).position());
            assertEquals(Status.EXPLORATION, game.battle().status());

            rejectRecovery(game, recovery(game, fighter, dagger), "DOMAIN_REJECTED", "S2_COMBAT_ACTOR_INACTIVE");
            var healing = new HealthInput(game.rule("adventure.health", "health.srd2014"),
                    game.rule("adventure.vital_effect", "vital_effect.dm_healing"), null, "治疗倒地战士");
            game.combat(Command.worldHealth(ally, fighter, healing));
            assertTrue(game.card(fighter).hitPoints() > 0);
            rejectRecovery(game, recovery(game, fighter, dagger), "DOMAIN_REJECTED", "S2_EXPLORATION_DROPPED_ITEM_PRONE");
            game.combat(Command.action(Kind.STAND_UP, fighter));
            game.combat(Command.exploreMove(fighter, List.of(new Position(3, 2))));
            reopen(game);
            assertEquals(new Position(3, 2), game.actor(fighter).position());
            rejectRecovery(game, recovery(game, fighter, dagger), "DOMAIN_REJECTED", "S2_EXPLORATION_DROPPED_ITEM_WRONG_CELL");
            game.combat(Command.exploreMove(fighter, List.of(start)));
            rejectRecovery(game, recovery(game, ally, dagger), "DOMAIN_REJECTED", "S2_EXPLORATION_DROPPED_ITEM_UNAVAILABLE");

            PlayerSpaceFixture.focus(game.service, Ref.scene(otherScene));
            rejectRecovery(game, recovery(game, fighter, dagger), "SPACE_FROZEN", null);
            PlayerSpaceFixture.focus(game.service, Ref.scene(scene));
            var ordinary = new EquipmentInput(dagger, null, null, "试图卸下地面物品");
            rejected(game, "RULE_SCENE_OWNER_REQUIRED", null,
                    () -> game.equipment(id(), fighter, "ITEM_UNEQUIPPED", ordinary));

            var input = recovery(game, fighter, dagger);
            var oldScene = input.deepCopy(); oldScene.addProperty("combatVersion", Long.toString(game.battle().version() - 1));
            rejectRecovery(game, oldScene, "STALE_COMBAT", null);
            var oldOwner = input.deepCopy(); oldOwner.addProperty("characterVersion", Long.toString(game.card(fighter).version() - 1));
            rejectRecovery(game, oldOwner, "STALE_CHARACTER", null);
            rejected(game, "PLAYER_COMMAND_FORBIDDEN", null, () -> game.submit(id(), game.access(), input,
                    CampaignParticipationData.Actor.player(member, fighter)));

            var before = game.access();
            var startCard = game.card(fighter);
            var startBattle = game.battle();
            String request = id();
            var actor = CampaignParticipationCommands.actualActor(game.state(), "combat-command", input);
            game.failure = CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE;
            assertEquals("injected transaction failure", assertThrows(IllegalStateException.class,
                    () -> game.submit(request, before, input, null)).getMessage());
            assertEquals(before, game.access());
            assertTrue(game.service.exactDomainReceipt(request, before.runId(), before.revision(), "combat-command", input,
                    actor, ignored -> { }).isEmpty());

            var first = game.submit(request, before, input, null).lastCommand();
            var after = game.access();
            var replay = game.submit(request, before, input, null).lastCommand();
            assertFalse(first.replayed());
            assertTrue(replay.replayed());
            assertEquals(before.revision() + 1, replay.acceptedRevision());
            assertEquals(first.sequence(), replay.sequence());
            assertEquals(after, game.access());
            var changed = input.deepCopy(); changed.getAsJsonObject("command").addProperty("itemId", shield.toString());
            rejected(game, "IDEMPOTENCY_CONFLICT", null, () -> game.submit(request, before, changed, null));
            var root = game.state().roots().getLast();
            var sceneEvent = CampaignSpaceCommands.currentBattle(game.state()).events().getLast();
            var ownerEvent = game.characterHistory(fighter).events().getLast();
            assertEquals(UUID.fromString(request), root.operationId());
            assertEquals(root, game.service.exactDomainReceipt(request, before.runId(), before.revision(), "combat-command", input,
                    actor, ignored -> { }).orElseThrow());
            assertEquals(root.operationId(), sceneEvent.operationId());
            assertEquals(List.of(ownerEvent.operationId()), root.characterOperations());
            assertEquals(root.characterOperations(), sceneEvent.characterOperations());
            assertEquals(SCENE_DROPPED_ITEM_RECOVERED, ownerEvent.kind());
            assertEquals(startCard.version() + 1, game.card(fighter).version());
            assertEquals(startBattle.version() + 1, game.battle().version());
            assertEquals(root.space().before(), root.space().after());
            assertEquals(root.space().beforePositions(), root.space().afterPositions());
            assertTrue(root.rolls().isEmpty());
            assertTrue(game.dice.isEmpty());
            rejected(game, "SPACE_OBLIGATION_PENDING", "Resolve scene-bound equipment before transferring",
                    () -> leave(game, fighter, ally));

            String firstSaved = reopen(game);
            var equipped = original.stream().filter(item -> item.itemId().equals(dagger)).findFirst().orElseThrow();
            var droppedShield = pc.equipment().stream().filter(item -> item.itemId().equals(shield)).findFirst().orElseThrow();
            assertEquals(new EquipmentItem(dagger, equipped.item(), "CARRIED"), equipment(game, fighter, dagger));
            assertEquals(droppedShield, equipment(game, fighter, shield));
            rejectRecovery(game, recovery(game, fighter, dagger), "DOMAIN_REJECTED", "S2_EXPLORATION_DROPPED_ITEM_UNAVAILABLE");

            var tampered = CampaignJson.read(Files.readAllBytes(game.service.savedFile(firstSaved)));
            var savedRoot = tampered.getAsJsonObject("domains").getAsJsonArray("roots").asList().getLast().getAsJsonObject();
            var audit = savedRoot.getAsJsonObject("space");
            var requestJson = CampaignJson.read(audit.get("request").getAsString().getBytes(StandardCharsets.UTF_8));
            requestJson.addProperty("characterVersion", Long.toString(startCard.version() - 1));
            audit.addProperty("request", new String(CampaignJson.canonical(requestJson), StandardCharsets.UTF_8));
            var wrongIntent = assertThrows(StorageException.class,
                    () -> new CampaignCodec().decode(CampaignExtraAttackIntegrationTest.resign(tampered.deepCopy())));
            assertEquals("Root intent differs from the original request", wrongIntent.getCause().getMessage());
            savedRoot.addProperty("intent", CampaignDomainCommands.domainIntent(root.revision(), root.kind(), requestJson, root.actor()));
            var invalid = assertThrows(StorageException.class,
                    () -> new CampaignCodec().decode(CampaignExtraAttackIntegrationTest.resign(tampered)));
            assertEquals("INVALID_FILE", invalid.code());
            assertEquals("STALE_CHARACTER", assertInstanceOf(StorageException.class, invalid.getCause()).code());

            game.submit(id(), game.access(), recovery(game, fighter, shield), null);
            var expected = original.stream().map(item -> new EquipmentItem(item.itemId(), item.item(), "CARRIED")).toList();
            assertEquals(expected, game.card(fighter).equipment());
            leave(game, fighter, ally);
            assertEquals(Ref.world(node), CampaignSpaceCommands.position(game.state(), fighter).space());
            assertEquals(Ref.world(node), CampaignSpaceCommands.position(game.state(), ally).space());
            assertEquals(expected, game.card(fighter).equipment());
            game.equipment(id(), fighter, "ITEM_EQUIPPED", new EquipmentInput(dagger, null, "MAIN_HAND", "重新整备匕首"));
            assertEquals("MAIN_HAND", equipment(game, fighter, dagger).location());
            reopen(game);
            assertEquals("MAIN_HAND", equipment(game, fighter, dagger).location());
        }
    }

    @Test void investigationsAndArrivalsPreserveTheWholeLongEquipmentReturn() throws Exception {
        try (var game = new Fixture(temporary.resolve("long-equipment-return"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "长桥交接");
            UUID owner = game.character("持刀守卫", "PC"), ally = game.character("调查队友", "PC");
            UUID entrant = game.character("候补守卫", "PC");
            UUID world = PlayerSpaceFixture.placeAtWorld(game.service, owner, ally, entrant);
            UUID item = game.equip(owner);
            UUID hound = monster(game, "monster.hell_hound", "拦路守卫");
            var sceneInput = new JsonObject();
            sceneInput.addProperty("name", "长桥"); sceneInput.addProperty("nodeId", world.toString());
            sceneInput.addProperty("width", "36"); sceneInput.addProperty("height", "8");
            sceneInput.addProperty("resolution", "RULES");
            UUID scene = UUID.fromString(PlayerSpaceFixture.send(game.service, "scene-create", sceneInput).lastCommand().subjectId());
            var original = new Position(2, 2);
            PlayerSpaceFixture.send(game.service, "scene-enter", enterPayload(game.state(), scene,
                    new Deployment(owner, original, 0), new Deployment(ally, new Position(7, 7), 0),
                    new Deployment(hound, new Position(1, 2), 1)));
            game.combat(Command.reenter(owner, List.of(owner, ally, hound)), 20, 10, 3);
            game.combat(Command.action(Kind.END_TURN, owner));
            game.combat(Command.action(Kind.END_TURN, ally));
            var monster = game.rule("adventure.monster", "monster.hell_hound");
            game.combat(Command.monsterAttack(hound, owner, new EntryIdentity(monster, "actions", monster.moduleKey(), "bite")), 18, 5, 6, 5);
            game.combat(choice(game, Kind.KNOCK_OUT, hound), 1);
            game.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            var snapshot = game.access().snapshot();
            var readyAtOrigin = waitAndStand(snapshot, snapshot.domains(), scene, owner);
            var state = readyAtOrigin;
            for (int step = 0; step < 5; step++)
                state = runCommand(snapshot, state, scene, Command.exploreMove(owner, straightLeg(original.x() + 6 * step, 1)));

            var check = new CheckInput(game.rule("adventure.check", "check.srd2014"), "ABILITY", "ability.wisdom",
                    null, 10, false, false, "调查桥面");
            var command = new Schema2CharacterRuntime.Command("CHECK_RESOLVED", null, 0, null, null, null,
                    Schema2CharacterRuntime.GrowthChoices.EMPTY, null, check);
            var beforeLastCheck = fillChecks(state, ally, command, 5, 1);
            var oneCheckFits = directCheck(snapshot, beforeLastCheck, ally, command, sides -> 10);
            IntUnaryOperator noDice = sides -> { throw new AssertionError("Unexpected d" + sides); };
            assertEquals("S2_CHARACTER_CAPACITY", assertThrows(IllegalArgumentException.class,
                    () -> directCheck(snapshot, oneCheckFits, ally, command, noDice)).getMessage());
            var branch = new CampaignCheckEffects.Branch(ally, null, null, 0, "记录桥面情况", null);
            var decision = new CampaignCheckEffects.Input(ally, ownerState(oneCheckFits, ally).version(), command, branch, branch);
            assertEquals("S2_CHARACTER_CAPACITY", assertThrows(IllegalArgumentException.class,
                    () -> CampaignCheckEffects.resolveAdjudication(oneCheckFits, decision, UUID.randomUUID(), noDice)).getMessage());

            var nearFullEntrant = fillChecks(oneCheckFits, entrant, command, 4, 0);
            var focus = new JsonObject(); focus.add("target", CampaignSpaceCommands.refJson(Ref.world(world)));
            var atAnchor = spaceCommand(snapshot, nearFullEntrant, "focus-set", focus);
            var enter = enterPayload(atAnchor, scene, new Deployment(entrant, new Position(8, 7), 0));
            assertEquals("S2_COMBAT_CAPACITY", assertThrows(IllegalArgumentException.class,
                    () -> spaceCommand(snapshot, atAnchor, "scene-enter", enter)).getMessage());
            assertEquals(Ref.world(world), CampaignSpaceCommands.position(atAnchor, entrant).space());

            state = oneCheckFits;
            for (int step = 5; step > 0; step--)
                state = runCommand(snapshot, state, scene, Command.exploreMove(owner, straightLeg(original.x() + 6 * step, -1)));
            assertEquals(ownerState(oneCheckFits, ally).version() + 5, ownerState(state, ally).version());
            assertEquals(0, clocksLeft(state, ally));
            assertEquals(original, CampaignSpaceCommands.position(state, owner).grid());
            state = recoverItems(snapshot, state, scene, owner, List.of(item));
            var leave = new JsonObject(); var subjects = new JsonArray();
            for (UUID id : List.of(owner, ally, hound)) subjects.add(transferSubject(state, id));
            leave.add("subjects", subjects);
            state = spaceCommand(snapshot, state, "scene-leave", leave);
            assertEquals(Ref.world(world), CampaignSpaceCommands.position(state, owner).space());
            assertEquals(Ref.world(world), CampaignSpaceCommands.position(state, ally).space());

            var resting = runCommand(snapshot, readyAtOrigin, scene,
                    Command.monsterRest(Kind.BEGIN_MONSTER_REST, hound, null, MonsterRestKind.SHORT));
            var rest = CampaignSpaceCommands.currentBattle(resting).current().monsterRests().getLast();
            var lastClockEvent = fillChecks(resting, ally, command, 1, 0);
            var completed = runCommand(snapshot, lastClockEvent, scene,
                    Command.monsterRest(Kind.COMPLETE_MONSTER_REST, hound, rest.restKey(), MonsterRestKind.SHORT));
            assertEquals(MonsterRestStatus.COMPLETED,
                    CampaignSpaceCommands.currentBattle(completed).current().monsterRests().getLast().status());
            assertEquals(0, clocksLeft(completed, ally));
            assertEquals(rest.completesAtSecond(), completed.space().clock(Ref.scene(scene)).second());
            recoverItems(snapshot, completed, scene, owner, List.of(item));
        }
    }

    @Test void reopenedPlayerOpportunityReservesEquipmentRecoveryOnlyForTheMovingTarget() throws Exception {
        try (var game = new Fixture(temporary.resolve("opportunity-capacity"))) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "林道借机攻击");
            UUID fighter = game.character("守路战士", "PC");
            UUID scout = game.character("斥候", "PC"), healer = game.character("医师", "PC");
            var clericInput = new JsonObject();
            clericInput.addProperty("name", "生命牧师");
            clericInput.addProperty("kind", "PC");
            clericInput.addProperty("classKey", "cleric");
            clericInput.addProperty("backgroundKey", "acolyte");
            UUID cleric = UUID.fromString(CampaignSpaceFixtures.command(game.service, "character-create", clericInput)
                    .lastCommand().subjectId());
            var party = List.of(fighter, scout, healer, cleric);
            PlayerSpaceFixture.placeAtWorld(game.service, party.toArray(UUID[]::new));
            UUID weapon = null;
            UUID symbol = UUID.randomUUID();
            for (UUID pc : party) {
                UUID equipped = game.equip(pc);
                if (pc.equals(fighter)) weapon = equipped;
                boolean isCleric = cleric.equals(pc);
                UUID item = isCleric ? symbol : UUID.randomUUID();
                String itemKey = isCleric ? "item.holy_symbol" : "item.shield";
                game.equipment(item.toString(), pc, "ITEM_ACQUIRED",
                        new EquipmentInput(item, game.rule("equipment.item", itemKey), "CARRIED", "取得装备"));
                game.equipment(id(), pc, "ITEM_EQUIPPED", new EquipmentInput(item, null, "OFF_HAND", "持用装备"));
            }
            UUID member = game.player(fighter);
            UUID wolf = monster(game, "monster.wolf", "林狼");
            game.startBattle("林间路口", List.of(new Deployment(fighter, new Position(1, 1), 0),
                    new Deployment(scout, new Position(5, 3), 0), new Deployment(healer, new Position(7, 6), 0),
                    new Deployment(cleric, new Position(6, 5), 0), new Deployment(wolf, new Position(0, 0), 1)),
                    20, 16, 12, 8, 1);
            share(game, member, CampaignParticipationData.ShareKind.SCENE, game.battle().combatId());
            share(game, member, CampaignParticipationData.ShareKind.MONSTER, wolf);
            var opening = game.access();
            String beforeMovement = game.service.save(id(), opening.epoch(), opening.revision()).fileKey();
            for (UUID actor : party) game.combat(Command.action(Kind.END_TURN, actor));
            var first = new Position(1, 0);
            var end = new Position(4, 0);
            var path = List.of(first, new Position(2, 0), new Position(3, 0), end);
            game.combat(Command.move(wolf, path));
            var pending = game.battle().activeFlow();
            var window = pending.windows().getLast();
            var option = window.opportunities().getFirst();
            assertEquals(fighter, option.actorId());
            assertEquals(weapon, option.options().getFirst().itemId());
            assertEquals(wolf, window.trigger().subjectId());
            assertEquals(2, pending.movements().getFirst().cursor());
            assertEquals(4, pending.movements().getFirst().path().size());
            reopen(game);
            assertEquals(pending, game.battle().activeFlow());

            game.dice.add(1);
            submitReaction(game, member, fighter, Kind.DECLARE_OPPORTUNITY_ATTACK);
            assertTrue(game.dice.isEmpty());
            var attack = lastAttack(game);
            assertTrue(attack.opportunityAttack());
            assertEquals(wolf, attack.targetId());
            assertFalse(attack.hit());
            assertEquals(1, attack.selectedD20());
            game.continueMovement(wolf);
            assertEquals(end, game.actor(wolf).position());

            game.end();
            game.service.open(beforeMovement);
            var destination = new Position(2, 1);
            game.combat(Command.ready(fighter, new ReadyInput(new ReadyTrigger(TriggerKind.CREATURE_ENTER_CELL_AFTER,
                    wolf, first), ReadyResponseKind.MOVE, null, null, List.of(destination), null)));
            for (UUID actor : party) game.combat(Command.action(Kind.END_TURN, actor));
            var readyPath = path.subList(0, 3);
            game.combat(Command.move(wolf, readyPath));
            assertEquals(1, game.battle().activeFlow().movements().getFirst().cursor());
            reopen(game);
            submitReaction(game, member, fighter, Kind.RELEASE_READY);
            assertEquals(destination, game.actor(fighter).position());
            assertFalse(game.actor(fighter).reactionAvailable());
            game.continueMovement(wolf);
            assertEquals(readyPath.getLast(), game.actor(wolf).position());

            game.end();
            game.service.open(beforeMovement);
            game.combat(Command.action(Kind.DISENGAGE, fighter));
            game.combat(Command.move(fighter, List.of(destination)));
            var allies = List.of(fighter, scout, healer);
            for (UUID actor : allies) game.combat(Command.action(Kind.END_TURN, actor));
            var blessing = new CastInput(game.rule("character.spellcasting", "spellcasting.life_domain"),
                    game.rule("adventure.spell", "spell.bless"), allies, symbol);
            var trigger = new ReadyTrigger(TriggerKind.CREATURE_ENTER_CELL_AFTER, wolf, first);
            game.combat(Command.ready(cleric, new ReadyInput(trigger, ReadyResponseKind.SPELL, null, null, List.of(), blessing)));
            var ready = game.battle().readyPreparations().getLast();
            assertEquals(ReadyStatus.ARMED, ready.status());
            var slotsAfterPreparation = game.card(cleric).resources();
            game.combat(Command.action(Kind.END_TURN, cleric));
            game.combat(Command.move(wolf, readyPath));
            var spellFlow = game.battle().activeFlow();
            assertEquals(1, spellFlow.movements().getFirst().cursor());
            var spellWindow = spellFlow.windows().getLast();
            assertEquals(cleric, spellWindow.opportunities().getFirst().actorId());
            reopen(game);
            game.combat(Command.releaseReady(cleric, ready.readyKey(), spellFlow.flowKey(), spellFlow.leafFrameKey(),
                    spellWindow.windowKey(), spellWindow.opportunities().getFirst().opportunityKey()));
            assertEquals(allies, game.battle().ongoingEffects().getLast().targets());
            assertEquals(slotsAfterPreparation, game.card(cleric).resources());
            assertTrue(allies.stream().allMatch(actor -> game.card(actor).equipment().stream()
                    .noneMatch(item -> item.groundCombatId() != null)));
            game.continueMovement(wolf);
            assertEquals(readyPath.getLast(), game.actor(wolf).position());
        }
    }

    private static void submitReaction(Fixture game, UUID member, UUID owner, Kind kind) {
        var candidate = PlayerCandidateFactory.candidates(game.access(), member).stream()
                .filter(choice -> choice.action().equals("combat-command"))
                .filter(choice -> choice.input().getAsJsonObject("command").get("kind").getAsString().equals(kind.name()))
                .findFirst().orElseThrow();
        game.submit(id(), game.access(), candidate.input(), CampaignParticipationData.Actor.player(member, owner));
    }

    private void pickupsRemainPossibleAcrossArchiveBoundary(Fixture game, UUID owner, List<UUID> items, List<UUID> roster) {
        var snapshot = game.access().snapshot();
        var state = snapshot.domains();
        UUID scene = game.battle().combatId();
        // Leave the pending recovery on the other side of a sealed scene segment.
        for (int edits = 0; edits < 260; edits++)
            state = runCommand(snapshot, state, scene, Command.setSceneExit(new Position(edits % 2, 0)));
        state = waitStandAndRecover(snapshot, state, scene, owner, items);
        var leave = new JsonObject();
        var subjects = new JsonArray();
        for (UUID id : roster) {
            var position = CampaignSpaceCommands.position(state, id);
            var selected = new JsonObject();
            selected.addProperty("id", id.toString());
            selected.addProperty("version", Long.toString(position.version()));
            subjects.add(selected);
        }
        leave.add("subjects", subjects);
        state = spaceCommand(snapshot, state, "scene-leave", leave);
        assertTrue(state.positions().stream().noneMatch(position -> position.space().equals(Ref.scene(scene))));
        var focus = new JsonObject();
        focus.add("target", CampaignSpaceCommands.refJson(Ref.scene(scene)));
        state = spaceCommand(snapshot, state, "focus-set", focus);
        state = spaceCommand(snapshot, state, "scene-close", new JsonObject());
        assertEquals("CLOSED", state.space().scene(scene).mode());
        var history = state.combats().stream().filter(combat -> scene.equals(combat.current().combatId())).findFirst().orElseThrow();
        assertEquals(Kind.SET_SCENE_ROSTER, history.events().get(history.events().size() - 2).command().kind());
        assertEquals(Kind.CLOSE_SCENE, history.events().getLast().command().kind());
        assertEquals(Status.ENDED, history.current().status());
    }

    private void pickupsRemainPossibleNearOwnerCapacity(Fixture game, UUID owner, UUID ally, UUID hound,
            List<UUID> items) {
        var snapshot = game.access().snapshot();
        var state = snapshot.domains();
        var check = new CheckInput(game.rule("adventure.check", "check.srd2014"), "ABILITY", "ability.wisdom",
                null, 10, false, false, "观察桥头");
        var command = new Schema2CharacterRuntime.Command("CHECK_RESOLVED", null, 0, null, null, null,
                Schema2CharacterRuntime.GrowthChoices.EMPTY, null, check);
        // A possible bite must still have space for damage dice and the equipment change.
        int headroom = 30;
        state = fillChecks(state, owner, command, headroom, 0);
        UUID scene = game.battle().combatId();
        state = runCommand(snapshot, state, scene, Command.action(Kind.END_TURN, owner));
        state = runCommand(snapshot, state, scene, Command.action(Kind.END_TURN, ally));
        var rule = game.rule("adventure.monster", "monster.hell_hound");
        var bite = new EntryIdentity(rule, "actions", rule.moduleKey(), "bite");
        state = runCommand(snapshot, state, scene, Command.monsterAttack(hound, owner, bite), 18, 5, 6, 5);
        var flow = CampaignSpaceCommands.currentBattle(state).current().activeFlow();
        state = runCommand(snapshot, state, scene, Command.knockout(Kind.KNOCK_OUT, hound, flow.flowKey(), flow.leafFrameKey()), 4);
        state = runCommand(snapshot, state, scene, Command.action(Kind.CONFIRM_CEASEFIRE, null));
        int intervals = 0;
        var beforeLastInterval = state;
        var beforeTwoIntervals = state;
        for (; intervals < headroom; intervals++) {
            try {
                var after = runCommand(snapshot, state, scene, Command.advanceTime(ally, 1));
                beforeTwoIntervals = beforeLastInterval;
                beforeLastInterval = state;
                state = after;
            } catch (IllegalArgumentException exhausted) {
                assertEquals("S2_COMBAT_CAPACITY", exhausted.getMessage());
                break;
            }
        }
        assertTrue(intervals >= 2 && intervals < headroom);
        assertTrue(ownerState(state, owner).health().stable());
        var atCapacity = waitAndStand(snapshot, state, scene, owner);
        var original = CampaignSpaceCommands.position(state, owner).grid();
        var away = new Position(original.x() + 1, original.y());
        var leaveCell = Command.exploreMove(owner, List.of(away));
        assertEquals("S2_COMBAT_CAPACITY", assertThrows(IllegalArgumentException.class,
                () -> runCommand(snapshot, atCapacity, scene, leaveCell)).getMessage());
        state = recoverItems(snapshot, atCapacity, scene, owner, items);
        assertEquals(0, clocksLeft(state, owner));

        var ready = waitAndStand(snapshot, beforeTwoIntervals, scene, owner);
        var readyHistory = ready.characters().stream().filter(c -> owner.equals(c.id())).findFirst().orElseThrow().history();
        assertEquals(2, (readyHistory.remainingRows() - items.size() * Schema2CharacterRuntime.pickupRows(readyHistory.current()))
                / Schema2CharacterRuntime.CLOCK_ROWS);
        var moved = runCommand(snapshot, ready, scene, leaveCell);
        assertEquals(away, CampaignSpaceCommands.position(moved, owner).grid());
        var further = Command.exploreMove(owner, List.of(new Position(away.x() + 1, away.y())));
        assertEquals("S2_COMBAT_CAPACITY", assertThrows(IllegalArgumentException.class,
                () -> runCommand(snapshot, moved, scene, further)).getMessage());
        assertEquals("S2_EXPLORATION_DROPPED_ITEM_WRONG_CELL", assertThrows(IllegalArgumentException.class,
                () -> runCommand(snapshot, moved, scene, Command.recoverDroppedItem(owner, items.getFirst()))).getMessage());
        var returned = runCommand(snapshot, moved, scene, Command.exploreMove(owner, List.of(original)));
        assertEquals(original, CampaignSpaceCommands.position(returned, owner).grid());
        assertEquals(ready.space().clock(Ref.scene(scene)).second() + 12, returned.space().clock(Ref.scene(scene)).second());
        for (UUID character : List.of(owner, ally)) {
            var before = ownerState(ready, character).rest();
            var after = ownerState(returned, character).rest();
            assertEquals(before.minute() * 60 + before.second() + 12, after.minute() * 60 + after.second());
        }
        state = recoverItems(snapshot, returned, scene, owner, items);
        assertEquals(0, clocksLeft(state, owner));
    }

    private CampaignDomainData.State waitStandAndRecover(CampaignData.Snapshot snapshot, CampaignDomainData.State state,
            UUID scene, UUID owner, List<UUID> items) {
        return recoverItems(snapshot, waitAndStand(snapshot, state, scene, owner), scene, owner, items);
    }

    private CampaignDomainData.State waitAndStand(CampaignData.Snapshot snapshot, CampaignDomainData.State state,
            UUID scene, UUID owner) {
        var unconscious = ownerState(state, owner);
        assertTrue(unconscious.health().stable());
        var deadline = unconscious.health().stableRecoveryMinute() * 60 + unconscious.health().stableRecoverySecond();
        var now = unconscious.rest().minute() * 60 + unconscious.rest().second();
        state = runCommand(snapshot, state, scene, Command.advanceTime(owner, Math.toIntExact(deadline - now)));
        assertEquals(1, ownerState(state, owner).hitPoints());
        return runCommand(snapshot, state, scene, Command.action(Kind.STAND_UP, owner));
    }

    private CampaignDomainData.State recoverItems(CampaignData.Snapshot snapshot, CampaignDomainData.State state,
            UUID scene, UUID owner, List<UUID> items) {
        for (UUID item : items) state = runCommand(snapshot, state, scene, Command.recoverDroppedItem(owner, item));
        var equipment = ownerState(state, owner).equipment();
        for (UUID item : items)
            assertTrue(equipment.stream().anyMatch(entry -> entry.itemId().equals(item) && entry.location().equals("CARRIED")));
        return state;
    }

    private CampaignDomainData.State runCommand(CampaignData.Snapshot snapshot, CampaignDomainData.State state,
            UUID scene, Command command, Integer... dice) {
        var expected = new ArrayDeque<>(List.of(dice));
        var changed = spaces.sceneCommand(snapshot.campaignId(), state, scene, UUID.randomUUID(), command, sides -> {
            Integer value = expected.poll();
            assertNotNull(value, () -> "Unexpected d" + sides);
            assertTrue(value >= 1 && value <= sides);
            return value;
        }, CampaignDomainValidation.retainedEventOperations(state));
        assertTrue(expected.isEmpty());
        return changed;
    }

    private CampaignDomainData.State spaceCommand(CampaignData.Snapshot snapshot, CampaignDomainData.State state,
            String action, JsonObject input) {
        var candidate = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state);
        return spaces.resolve(candidate, action, input, UUID.randomUUID(), sides -> {
            throw new AssertionError("Unexpected d" + sides);
        }, CampaignDomainValidation.retainedEventOperations(state)).state();
    }

    private static List<Position> straightLeg(int startX, int direction) {
        return IntStream.rangeClosed(1, 6).mapToObj(step -> new Position(startX + step * direction, 2)).toList();
    }

    private static JsonObject transferSubject(CampaignDomainData.State state, UUID id) {
        var subject = new JsonObject();
        subject.addProperty("id", id.toString());
        subject.addProperty("version", Long.toString(CampaignSpaceCommands.position(state, id).version()));
        return subject;
    }

    private static JsonObject enterPayload(CampaignDomainData.State state, UUID scene, Deployment... placements) {
        var input = new JsonObject(); input.addProperty("sceneId", scene.toString());
        var subjects = new JsonArray();
        for (Deployment deployment : placements) {
            var subject = transferSubject(state, deployment.characterId());
            subject.addProperty("x", Integer.toString(deployment.position().x()));
            subject.addProperty("y", Integer.toString(deployment.position().y()));
            subject.addProperty("side", Integer.toString(deployment.side()));
            subjects.add(subject);
        }
        input.add("subjects", subjects);
        return input;
    }

    private static long clocksLeft(CampaignDomainData.State state, UUID id) {
        var history = state.characters().stream().filter(c -> id.equals(c.id())).findFirst().orElseThrow().history();
        return history.remainingRows() / Schema2CharacterRuntime.CLOCK_ROWS;
    }

    private static CampaignDomainData.State directCheck(CampaignData.Snapshot snapshot, CampaignDomainData.State state,
            UUID actor, Schema2CharacterRuntime.Command command, IntUnaryOperator dice) {
        var input = new JsonObject();
        input.addProperty("characterId", actor.toString());
        input.addProperty("characterVersion", Long.toString(ownerState(state, actor).version()));
        input.add("focus", CampaignSpaceCommands.focusPayload(state));
        input.add("command", CampaignDomainCodec.toJson(command));
        return new CampaignDomainCommands().apply(new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state),
                "character-command", input, UUID.randomUUID(), dice);
    }

    private static Schema2CharacterRuntime.State ownerState(CampaignDomainData.State state, UUID owner) {
        return state.characters().stream().filter(card -> owner.equals(card.id())).findFirst().orElseThrow().history().current();
    }

    private static JsonObject recovery(Fixture game, UUID owner, UUID item) {
        var input = game.combatInput(Command.recoverDroppedItem(owner, item));
        input.addProperty("characterVersion", Long.toString(game.card(owner).version()));
        return input;
    }

    private static void rejectRecovery(Fixture game, JsonObject input, String code, String reason) {
        rejected(game, code, reason, () -> game.submit(id(), game.access(), input, null));
    }

    private static void rejected(Fixture game, String code, String reason, Runnable command) {
        var before = game.access();
        var failure = assertThrows(StorageException.class, command::run);
        assertEquals(code, failure.code(), failure.getMessage());
        if (reason != null) assertEquals(reason, failure.getMessage());
        assertEquals(before, game.access());
    }

    private static void share(Fixture game, UUID member, CampaignParticipationData.ShareKind kind, UUID subject) {
        var input = new JsonObject();
        input.add("shareId", JsonNull.INSTANCE);
        input.addProperty("shareVersion", "0");
        input.addProperty("kind", kind.name());
        input.addProperty("subjectId", subject.toString());
        input.add("audience", CampaignDomainCodec.toJson(new CampaignParticipationData.Audience(
                CampaignParticipationData.AudienceKind.SPECIFIC, List.of(member))));
        input.addProperty("active", true);
        CampaignSpaceFixtures.command(game.service, "share-set", input);
    }

    private static EquipmentItem equipment(Fixture game, UUID owner, UUID item) {
        return game.card(owner).equipment().stream().filter(entry -> item.equals(entry.itemId())).findFirst().orElseThrow();
    }

    private static void leave(Fixture game, UUID... team) {
        var subjects = new JsonArray();
        for (UUID member : team) {
            var row = new JsonObject();
            row.addProperty("id", member.toString());
            row.addProperty("version", Long.toString(CampaignSpaceCommands.position(game.state(), member).version()));
            subjects.add(row);
        }
        var input = new JsonObject(); input.add("subjects", subjects);
        CampaignSpaceFixtures.command(game.service, "scene-leave", input);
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
