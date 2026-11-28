package com.dndtool.service;

import com.dndtool.module.composition.Schema2MonsterFixtures;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatRules.SceneGrid;
import com.dndtool.service.storage.CampaignDomainCodec;
import java.util.*;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;

import static com.dndtool.module.composition.Schema2MonsterFixtures.COMMONER;
import static com.dndtool.module.composition.Schema2MonsterFixtures.MUMMY;
import static com.dndtool.module.composition.Schema2SpellFixtures.BLESS;
import static com.dndtool.service.Schema2CombatState.*;
import static org.junit.jupiter.api.Assertions.*;

class Schema2TurnUndeadRulesTest {
    private static final UUID CASTER = id(1), FAILED = id(2), SAVED = id(3), FAR = id(4), LIVING = id(5), DEAD = id(6);

    @Test void resolvesEveryLivingUndeadIncludingHearingOnlyAndTheExactRangeBoundary() {
        var game = new Fixture(new SceneGrid(10, 10), List.of(
                mummy(FAILED, 2, 0), new MonsterDeployment(SAVED, MUMMY, cell(6, 6), 0), mummy(FAR, 7, 0), mummy(DEAD, 1, 3),
                new MonsterDeployment(LIVING, COMMONER, cell(1, 1), 1)));
        game.battle = Schema2MonsterRules.replace(game.battle, game.monster(DEAD).withHitPoints(0));
        game.apply(Command.setObservationCell(new ObservationCellInput(cell(1, 0), false, true, Cover.TOTAL)), die -> fail());
        assertFalse(Schema2ObservationRules.visible(game.battle, FAILED, CASTER));
        assertTrue(Schema2ObservationRules.visible(game.battle, SAVED, CASTER));

        Battle before = game.battle;
        var plan = Schema2TurnUndeadRules.prepare(game.roster, before, CASTER, 13);
        assertEquals(List.of(FAILED, SAVED), plan.targets().stream().map(Schema2TurnUndeadRules.Target::id).toList());
        var rolls = new ArrayList<Roll>();
        var facts = new ArrayList<CombatFact>();
        var operation = id(7);
        var result = Schema2TurnUndeadRules.apply(operation, before, plan, (purpose, target, sides) -> {
            int value = target.equals(FAILED) ? 10 : 11;
            rolls.add(new Roll(purpose, target, sides, value));
            return value;
        }, facts);
        assertEquals(List.of(new Roll("TURN_UNDEAD_WIS_D20", FAILED, 20, 10),
                new Roll("TURN_UNDEAD_WIS_D20", SAVED, 20, 11)), rolls);
        var failed = result.saves().getFirst();
        assertFalse(failed.sawCaster());
        assertTrue(failed.heardCaster());
        assertEquals(2, failed.check().proficiencyBonus());
        assertEquals(12, failed.check().total());
        assertTrue(result.saves().getLast().check().success());
        assertNull(Schema2TurnUndeadRules.active(result.battle(), SAVED));
        assertEquals(new TurnedEffect(operation, CASTER, 0, 60), Schema2TurnUndeadRules.active(result.battle(), FAILED));
        var resolution = new Resolution(result.battle(), List.of(), rolls, facts, List.of(), result.saves());
        assertEquals(resolution, CampaignDomainCodec.decode(CampaignDomainCodec.encode(resolution), Resolution.class));
        assertDoesNotThrow(() -> Schema2TurnUndeadRules.validateTransition(new Schema2CombatHistory.Event(
                operation, "", Command.action(Kind.TURN_UNDEAD, CASTER), List.of(), List.of(), before, resolution)));
        var tampered = new Resolution(result.battle(), List.of(), rolls, facts, List.of(), List.of(result.saves().getLast()));
        assertThrows(Schema2RuntimeFactsException.class, () -> Schema2TurnUndeadRules.validateTransition(new Schema2CombatHistory.Event(
                operation, "", Command.action(Kind.TURN_UNDEAD, CASTER), List.of(), List.of(), before, tampered)));
    }

    @Test void suppressesOpportunityAttacksAndRequiresTheMonsterToFleeThroughItsAvailableDash() {
        var gateway = new Fixture(new SceneGrid(8, 2), List.of(mummy(FAILED, 1, 0)));
        gateway.turnMonster();
        assertDoesNotThrow(() -> gateway.apply(Command.move(CASTER, List.of(cell(0, 1), cell(1, 1), cell(2, 1), cell(3, 1))), die -> fail()));
        assertNull(gateway.battle.activeFlow());

        var game = new Fixture(new SceneGrid(8, 1), List.of(mummy(FAILED, 2, 0)));
        game.turnMonster();
        game.apply(Command.action(Kind.END_TURN, CASTER), die -> fail());
        game.reject(Command.action(Kind.DISENGAGE, FAILED), "S2_TURN_UNDEAD_ACTION");
        game.reject(Command.action(Kind.DODGE, FAILED), "S2_TURN_UNDEAD_MUST_FLEE");
        game.reject(Command.action(Kind.END_TURN, FAILED), "S2_TURN_UNDEAD_MUST_FLEE");
        game.reject(Command.move(FAILED, List.of(cell(1, 0))), "S2_TURN_UNDEAD_PATH");
        game.apply(Command.action(Kind.DASH, FAILED), die -> fail());
        game.apply(Command.move(FAILED, List.of(cell(3, 0), cell(4, 0), cell(5, 0), cell(6, 0), cell(7, 0))), die -> fail());
        game.reject(Command.move(FAILED, List.of(cell(6, 0))), "S2_TURN_UNDEAD_PATH");
        assertEquals(cell(7, 0), Schema2CombatRules.combatant(game.battle, FAILED).position());
        game.apply(Command.action(Kind.END_TURN, FAILED), die -> fail());
        assertEquals(CASTER, game.battle.activeActor());
    }

    @Test void aContributingBlessUsesASeparateD4InTheWisdomSave() {
        var game = new Fixture(new SceneGrid(5, 1), List.of(mummy(FAILED, 1, 0)));
        var blessing = new OngoingEffect(id(8), BLESS, CASTER, List.of(FAILED), 0, 60, EffectStatus.ACTIVE, null);
        var battle = Schema2SpellRules.withEffects(game.battle, List.of(blessing));
        var rolls = new ArrayList<Roll>();
        var plan = Schema2TurnUndeadRules.prepare(game.roster, battle, CASTER, 13);
        var applied = Schema2TurnUndeadRules.apply(id(7), battle, plan, (purpose, target, sides) -> {
            int value = sides == 20 ? 8 : 3;
            rolls.add(new Roll(purpose, target, sides, value));
            return value;
        }, new ArrayList<>());
        var check = applied.saves().getFirst().check();
        assertEquals(id(8), check.blessingEffectKey());
        assertEquals(13, check.total());
        assertTrue(check.success());
        assertEquals(List.of(new Roll("TURN_UNDEAD_WIS_D20", FAILED, 20, 8),
                new Roll("TURN_UNDEAD_WIS_BLESS_D4", FAILED, 4, 3)), rolls);
    }

    @Test void fleeingCannotConsumeItsBudgetOnALoopOrTakeAnInferiorDirection() {
        var game = new Fixture(new SceneGrid(20, 20), List.of(mummy(FAILED, 2, 0)));
        game.turnMonster();
        game.apply(Command.action(Kind.END_TURN, CASTER), die -> fail());
        game.apply(Command.action(Kind.DASH, FAILED), die -> fail());
        game.reject(Command.move(FAILED, List.of(cell(2, 1), cell(2, 0), cell(2, 1), cell(2, 0),
                cell(2, 1), cell(2, 0), cell(3, 0), cell(4, 0))), "S2_TURN_UNDEAD_PATH");
        game.reject(Command.move(FAILED, List.of(cell(2, 1))), "S2_TURN_UNDEAD_PATH");
        game.apply(Command.move(FAILED, List.of(cell(3, 0))), die -> fail());
        game.reject(Command.action(Kind.END_TURN, FAILED), "S2_TURN_UNDEAD_MUST_FLEE");
    }

    @Test void aNecessaryEqualDistanceDetourCanBeSubmittedInSegments() {
        var game = new Fixture(new SceneGrid(8, 3), List.of(mummy(FAILED, 2, 0),
                new MonsterDeployment(LIVING, COMMONER, cell(3, 0), 1),
                new MonsterDeployment(DEAD, COMMONER, cell(3, 1), 1)));
        game.turnMonster();
        for (int i = 0; i < 3; i++) game.apply(Command.action(Kind.END_TURN, game.battle.activeActor()), die -> fail());
        assertEquals(FAILED, game.battle.activeActor());
        game.reject(Command.action(Kind.DODGE, FAILED), "S2_TURN_UNDEAD_MUST_FLEE");
        game.apply(Command.move(FAILED, List.of(cell(2, 1))), die -> fail());
        game.apply(Command.action(Kind.DASH, FAILED), die -> fail());
        game.apply(Command.move(FAILED, List.of(cell(2, 2), cell(3, 2), cell(4, 2), cell(5, 2), cell(6, 2), cell(7, 2))), die -> fail());
        game.apply(Command.action(Kind.END_TURN, FAILED), die -> fail());
        assertEquals(cell(7, 2), Schema2CombatRules.combatant(game.battle, FAILED).position());
    }

    @Test void fleeingStillOpensAnOpportunityAttackForAnEligibleEnemy() {
        var game = new Fixture(new SceneGrid(4, 1), List.of(mummy(FAILED, 1, 0)));
        game.turnMonster();
        game.apply(Command.action(Kind.END_TURN, CASTER), die -> fail());
        game.apply(Command.move(FAILED, List.of(cell(2, 0), cell(3, 0))), die -> fail());
        var flow = game.battle.activeFlow();
        assertNotNull(flow);
        var window = flow.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        assertEquals(CASTER, opportunity.actorId());
        assertEquals(cell(1, 0), Schema2CombatRules.combatant(game.battle, FAILED).position());
        game.apply(Command.reaction(Kind.PASS_REACTION, CASTER, null, flow.flowKey(), flow.leafFrameKey(),
                window.windowKey(), opportunity.opportunityKey()), die -> fail());
        flow = game.battle.activeFlow();
        game.apply(Command.continuation(FAILED, flow.flowKey(), flow.leafFrameKey(), window.windowKey()), die -> fail());
        assertEquals(cell(3, 0), Schema2CombatRules.combatant(game.battle, FAILED).position());
        game.apply(Command.action(Kind.END_TURN, FAILED), die -> fail());
    }

    @Test void mapEdgesPermitDodgeAndTheSceneClockKeepsTheEffectThroughReentry() {
        var game = new Fixture(new SceneGrid(3, 1), List.of(mummy(FAILED, 2, 0)));
        game.turnMonster();
        game.apply(Command.action(Kind.END_TURN, CASTER), die -> fail());
        game.apply(Command.action(Kind.DODGE, FAILED), die -> fail());
        assertTrue(Schema2CombatRules.combatant(game.battle, FAILED).dodging());
        game.apply(Command.action(Kind.END_COMBAT, FAILED), die -> fail());
        assertEquals(Status.EXPLORATION, game.battle.status());
        assertFalse(Schema2TurnUndeadRules.departuresSafe(game.battle, Set.of(CASTER)));
        assertFalse(Schema2TurnUndeadRules.departuresSafe(game.battle, Set.of(FAILED)));
        game.apply(Command.advanceTime(CASTER, 47), die -> fail());
        game.apply(Command.reenter(CASTER, List.of(CASTER, FAILED)), die -> 10);
        assertNotNull(game.monster(FAILED).turned());
        game.apply(Command.action(Kind.END_COMBAT, CASTER), die -> fail());
        assertEquals(59, game.roster.get(CASTER).sceneSecond());
        assertNotNull(game.monster(FAILED).turned());
        var expiry = game.apply(Command.advanceTime(CASTER, 1), die -> fail());
        assertNull(game.monster(FAILED).turned());
        assertTrue(Schema2TurnUndeadRules.departuresSafe(game.battle, Set.of(FAILED)));
        assertTrue(expiry.facts().contains(new CombatFact("TURN_UNDEAD_ENDED", FAILED, id(7), "DURATION_EXPIRED")));
    }

    @Test void damageEndsTheStatusAndZeroDamagePreservesIt() {
        var game = new Fixture(new SceneGrid(5, 1), List.of(mummy(FAILED, 1, 0)));
        game.turnMonster();
        var facts = new ArrayList<CombatFact>();
        var effect = game.monster(FAILED).turned();
        game.battle = Schema2MonsterRules.damage(game.battle, FAILED, 0, facts);
        assertEquals(effect, game.monster(FAILED).turned());
        assertTrue(facts.isEmpty());
        game.apply(Command.action(Kind.BEGIN_ATTACK, CASTER), die -> fail());
        UUID weapon = game.roster.get(CASTER).character().equipment().getFirst().itemId();
        var result = game.apply(Command.attack(CASTER, FAILED, weapon), die -> die);
        assertNull(game.monster(FAILED).turned());
        assertTrue(result.facts().contains(new CombatFact("TURN_UNDEAD_ENDED", FAILED, id(7), "DAMAGED")));
    }

    @Test void combatRoundWrapExpiresAtTheTenthSixSecondInterval() {
        var game = new Fixture(new SceneGrid(3, 1), List.of(mummy(FAILED, 2, 0)));
        game.turnMonster();
        for (int round = 1; round <= 10; round++) {
            game.apply(Command.action(Kind.END_TURN, CASTER), die -> fail());
            assertNotNull(game.monster(FAILED).turned());
            var advanced = game.apply(Command.action(Kind.END_TURN, FAILED), die -> fail());
            assertEquals(round * 6, game.roster.get(CASTER).sceneSecond());
            if (round == 10) {
                assertNull(game.monster(FAILED).turned());
                assertTrue(advanced.facts().contains(new CombatFact("TURN_UNDEAD_ENDED", FAILED, id(7), "DURATION_EXPIRED")));
            } else assertNotNull(game.monster(FAILED).turned());
        }
    }

    private static UUID id(int last) { return new UUID(0x4000, Long.MIN_VALUE | last); }
    private static Position cell(int x, int y) { return new Position(x, y); }
    private static MonsterDeployment mummy(UUID id, int x, int y) { return new MonsterDeployment(id, MUMMY, cell(x, y), 1); }

    private static final class Fixture {
        private final Schema2CombatRules rules = new Schema2CombatRules();
        private final UUID campaign = UUID.randomUUID(), combat = UUID.randomUUID();
        private final Map<UUID, Context> roster = new HashMap<>();
        private Battle battle;

        private Fixture(SceneGrid grid, List<MonsterDeployment> monsters) {
            Context context = Schema2CombatTestFixture.context(Schema2MonsterFixtures.projection(), campaign, CASTER);
            roster.put(CASTER, new Context(context.material(), context.initial(), context.character(), 0, grid));
            List<UUID> ties = new ArrayList<>(List.of(CASTER));
            monsters.forEach(m -> ties.add(m.monsterId()));
            apply(Command.start(List.of(new Deployment(CASTER, cell(0, 0), 0)), monsters, ties), die -> 10);
            assertEquals(CASTER, battle.activeActor());
        }

        private void turnMonster() {
            var plan = Schema2TurnUndeadRules.prepare(roster, battle, CASTER, 13);
            battle = Schema2TurnUndeadRules.apply(id(7), battle, plan, (purpose, target, sides) -> 1, new ArrayList<>()).battle();
        }

        private MonsterInstance monster(UUID id) { return Schema2MonsterRules.instance(battle, id); }

        private Resolution apply(Command command, IntUnaryOperator roller) {
            var operation = UUID.randomUUID();
            var plan = rules.preflight(operation, combat, campaign, roster, battle, command);
            Resolution result = rules.resolve(plan, roller);
            rules.verify(operation, combat, campaign, roster, battle, command, result);
            for (HealthChange change : result.healthChanges())
                roster.compute(change.characterId(), (id, old) -> old.after(change.after(), change.seconds()));
            battle = result.after();
            return result;
        }

        private void reject(Command command, String code) {
            assertEquals(code, assertThrows(IllegalArgumentException.class,
                    () -> rules.preflight(UUID.randomUUID(), combat, campaign, roster, battle, command)).getMessage());
        }
    }
}
