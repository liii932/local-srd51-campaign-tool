package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.service.Schema2CharacterRuntime.HealthState;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatRules.SceneGrid;
import com.dndtool.service.storage.BundledCampaignRules;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static com.dndtool.module.composition.Schema2CompositionKernel.GOBLIN_MONSTER;
import static com.dndtool.service.Schema2CombatState.*;
import static com.dndtool.service.Schema2CombatTestFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class Schema2CombatHandoffRulesTest {
    @Test void paidMovementRespectsCollisionAndOpportunityBeforeWithdrawalAndLeavesAnEmptyScene() {
        var scene = new Scene();
        UUID first = scene.first, second = scene.second;
        var exit = new Position(2, 0);
        scene.start(new Position(0, 0), new Position(0, 1), first);
        var withdraw = Command.action(Kind.WITHDRAW, first);
        scene.reject("S2_COMBAT_EXIT_NOT_REACHED", withdraw);
        scene.reject("S2_COMBAT_EXIT_CELL", Command.setSceneExit(new Position(10, 0)));
        scene.apply(Command.setSceneExit(exit));
        scene.reject("S2_COMBAT_PATH", Command.move(first, List.of(new Position(0, 1), new Position(1, 0), exit)));
        var tooFar = List.of(new Position(1, 0), new Position(2, 0), new Position(3, 0), new Position(4, 0),
                new Position(3, 0), new Position(2, 0), new Position(1, 0), exit);
        scene.reject("S2_COMBAT_MOVEMENT_ALLOWANCE", Command.move(first, tooFar));
        scene.apply(Command.move(first, List.of(new Position(1, 0), exit)));
        assertEquals(new Position(1, 0), scene.actor(first).position());
        assertEquals(10, scene.actor(first).movementSpentHalfFeet());
        assertTrue(scene.battle.handoff().arrivals().isEmpty());
        scene.reject("ACTION_FLOW_BUSY", withdraw);
        scene.reject("ACTION_FLOW_BUSY", Command.action(Kind.CONFIRM_CEASEFIRE, null));

        Command pass = scene.passReaction();
        scene.apply(pass);
        scene.reject("ACTION_FLOW_BUSY", withdraw);
        scene.apply(scene.resumeMovement());
        assertEquals(20, scene.actor(first).movementSpentHalfFeet());
        assertEquals(List.of(first), scene.battle.handoff().arrivals());
        var firstState = scene.roster.get(first).character();
        var receipt = scene.apply(withdraw);
        assertEquals(second, scene.battle.activeActor());
        assertEquals(exit, scene.battle.handoff().withdrawals().getFirst().position());
        assertEquals(first, scene.battle.handoff().withdrawals().getFirst().actorId());
        assertTrue(receipt.healthChanges().isEmpty());
        assertEquals(firstState, scene.roster.get(first).character());
        assertEquals(List.of(second), scene.battle.combatants().stream().map(Combatant::characterId).toList());
        scene.reject("S2_COMBAT_CHARACTER_NOT_FOUND", withdraw);
        scene.reject("ACTION_FLOW_TARGET_MISMATCH", pass);

        scene.apply(Command.move(second, List.of(new Position(1, 1), exit)));
        scene.apply(Command.action(Kind.WITHDRAW, second));
        assertEquals(Status.ACTIVE, scene.battle.status());
        assertNull(scene.battle.activeActor());
        assertTrue(scene.battle.combatants().isEmpty());
        var close = scene.apply(Command.action(Kind.CONFIRM_CEASEFIRE, null));
        assertEquals(Status.EXPLORATION, scene.battle.status());
        assertEquals(6, scene.secondOfScene);
        assertTrue(close.rolls().isEmpty());
        assertEquals(List.of(first, second), scene.battle.handoff().withdrawals().stream().map(Withdrawal::actorId).toList());
    }

    @Test void changingTheExitClearsEarlierArrivalAndReadyWindowBlocksExitUntilAnswered() {
        var scene = new Scene();
        UUID first = scene.first, second = scene.second;
        var firstExit = new Position(0, 0);
        var revisedExit = new Position(2, 0);
        scene.start(firstExit, new Position(2, 1), second);
        scene.apply(Command.setSceneExit(firstExit));
        var item = scene.roster.get(second).character().equipment().getFirst().itemId();
        var ready = new ReadyInput(new ReadyTrigger(TriggerKind.CREATURE_ENTER_CELL_AFTER, first, revisedExit),
                ReadyResponseKind.ATTACK, first, item, List.of(), null);
        scene.apply(Command.ready(second, ready));
        scene.apply(Command.action(Kind.END_TURN, second));
        var withdraw = Command.action(Kind.WITHDRAW, first);
        scene.reject("S2_COMBAT_EXIT_NOT_REACHED", withdraw);
        scene.apply(Command.move(first, List.of(new Position(0, 1), firstExit)));
        assertEquals(List.of(first), scene.battle.handoff().arrivals());
        scene.apply(Command.setSceneExit(revisedExit));
        assertTrue(scene.battle.handoff().arrivals().isEmpty());
        scene.reject("S2_COMBAT_EXIT_NOT_REACHED", withdraw);
        scene.apply(Command.move(first, List.of(new Position(1, 0), revisedExit)));
        assertEquals(revisedExit, scene.actor(first).position());
        assertEquals(40, scene.actor(first).movementSpentHalfFeet());
        scene.reject("ACTION_FLOW_BUSY", withdraw);
        scene.apply(scene.passReaction());
        scene.apply(scene.resumeMovement());
        scene.apply(withdraw);
        assertEquals(ReadyStatus.LOST, scene.battle.readyPreparations().getFirst().status());
        assertEquals("CREATURE_WITHDRAWN", scene.battle.readyPreparations().getFirst().endReason());
        assertEquals(revisedExit, scene.battle.handoff().withdrawals().getFirst().position());
    }

    @Test void explicitCeasefireRetainsPositionsStableHealthAndGearInASeparateScene() {
        var scene = new Scene();
        UUID first = scene.first, second = scene.second;
        var firstCell = new Position(4, 5);
        var secondCell = new Position(4, 7);
        var context = scene.roster.get(second);
        var stable = withHealth(context.character(), 0, new HealthState(0, 0, 0, true, false, 60L, 0));
        stable = Schema2CombatEquipmentFacts.drop(stable, scene.id, secondCell);
        scene.roster.put(second, withState(context, stable));
        scene.start(firstCell, secondCell, first);
        scene.apply(Command.setSceneExit(new Position(4, 9)));
        var close = scene.apply(Command.action(Kind.CONFIRM_CEASEFIRE, null));
        assertEquals(Status.EXPLORATION, scene.battle.status());
        assertEquals(firstCell, scene.actor(first).position());
        assertEquals(secondCell, scene.actor(second).position());
        assertTrue(scene.actor(second).prone());
        assertEquals(stable.health(), scene.roster.get(second).character().health());
        assertEquals(stable.equipment(), scene.roster.get(second).character().equipment());
        assertEquals(0, scene.roster.get(second).character().hitPoints());
        assertTrue(close.healthChanges().stream().allMatch(HealthChange::timeAdvance));
        assertTrue(close.rolls().isEmpty());
        assertTrue(scene.battle.handoff().withdrawals().isEmpty());
    }

    @Test void monsterOnlyExplorationAdvancesTheRealSceneClockAndAppliesStableRecovery() {
        var engine = new CampaignDomainEngine();
        var material = BundledCampaignRules.projection();
        UUID campaign = UUID.randomUUID(), id = UUID.randomUUID(), monster = UUID.randomUUID();
        var deployment = new MonsterDeployment(monster, GOBLIN_MONSTER, new Position(5, 6), 0);
        var stable = Schema2MonsterRules.initial(material, deployment).knockedOut(37);
        var opened = engine.executeScene(material, List.of(), null, campaign, id, 0, id,
                Command.openScene(List.of(), List.of(deployment)),
                Map.of(monster, new CampaignDomainEngine.MonsterArrival(stable, true)),
                sides -> fail("unexpected die d" + sides));
        var before = opened.history().current();
        assertTrue(before.monsters().getFirst().stable());
        var advanced = engine.executeScene(material, List.of(), opened.history(), campaign, id, 0, UUID.randomUUID(),
                Command.advanceTime(monster, 37), sides -> fail("unexpected die d" + sides));
        var after = advanced.history().current();
        assertEquals(37, advanced.elapsedSeconds());
        assertTrue(advanced.characters().isEmpty());
        assertTrue(advanced.history().events().getLast().resolution().healthChanges().isEmpty());
        assertEquals(before.combatants(), after.combatants());
        assertEquals(1, after.monsters().getFirst().hitPoints());
        assertFalse(after.monsters().getFirst().stable());
    }

    private static final class Scene {
        private final Schema2CombatRules rules = new Schema2CombatRules();
        private final UUID campaign = UUID.randomUUID(), id = UUID.randomUUID();
        private final UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        private final ProductionSchema2Projection material = material();
        private final Map<UUID, Context> roster = new HashMap<>(Map.of(
                first, context(material, campaign, first), second, context(material, campaign, second)));
        private final SceneGrid grid = new SceneGrid(10, 10);
        private Battle battle;
        private long secondOfScene;

        void start(Position firstCell, Position secondCell, UUID goesFirst) {
            UUID goesSecond = goesFirst.equals(first) ? second : first;
            apply(Command.start(List.of(new Deployment(first, firstCell, 0), new Deployment(second, secondCell, 1)),
                    List.of(goesFirst, goesSecond)), 10, 10);
            assertEquals(goesFirst, battle.activeActor());
        }

        Map<UUID, Context> dependencies() {
            Map<UUID, Context> placed = new HashMap<>();
            roster.forEach((actor, context) -> {
                if (battle == null || battle.combatants().stream().anyMatch(c -> actor.equals(c.characterId())))
                    placed.put(actor, new Context(material, context.initial(), context.character(), secondOfScene, grid));
            });
            return new Schema2SceneRoster(placed, material, secondOfScene, grid);
        }

        Resolution apply(Command command, int... dice) {
            UUID operation = UUID.randomUUID();
            Map<UUID, Context> dependencies = dependencies();
            var prepared = rules.preflight(operation, id, campaign, dependencies, battle, command);
            var cursor = new AtomicInteger();
            var result = rules.resolve(prepared, sides -> {
                assertTrue(cursor.get() < dice.length, "unexpected die d" + sides);
                return dice[cursor.getAndIncrement()];
            });
            assertEquals(dice.length, cursor.get());
            rules.verify(operation, id, campaign, dependencies, battle, command, result);
            for (HealthChange change : result.healthChanges())
                roster.put(change.characterId(), withState(roster.get(change.characterId()), change.after()));
            if (result.facts().stream().anyMatch(fact -> fact.kind().equals("ROUND_TIME_ADVANCED"))) secondOfScene += 6;
            battle = result.after();
            return result;
        }

        void reject(String code, Command command) {
            var before = battle;
            var error = assertThrows(IllegalArgumentException.class,
                    () -> rules.preflight(UUID.randomUUID(), id, campaign, dependencies(), battle, command));
            assertEquals(code, error.getMessage());
            assertSame(before, battle);
        }

        Combatant actor(UUID id) { return Schema2CombatRules.combatant(battle, id); }

        Command passReaction() {
            Flow flow = battle.activeFlow();
            Window window = flow.windows().getLast();
            Opportunity opportunity = window.opportunities().stream().filter(o -> o.status() == OpportunityStatus.PENDING)
                    .findFirst().orElseThrow();
            return Command.reaction(Kind.PASS_REACTION, opportunity.actorId(), null, flow.flowKey(),
                    flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
        }

        Command resumeMovement() {
            Flow flow = battle.activeFlow();
            return Command.continuation(flow.movement().actorId(), flow.flowKey(), flow.leafFrameKey(), flow.windows().getLast().windowKey());
        }
    }
}
