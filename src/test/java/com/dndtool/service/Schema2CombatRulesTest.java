package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.service.Schema2CharacterRuntime.HealthState;
import com.dndtool.service.Schema2CharacterRuntime.RestState;
import com.dndtool.service.Schema2CharacterRuntime.State;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatState.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.dndtool.service.Schema2CombatTestFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class Schema2CombatRulesTest {
    private final Schema2CombatRules rules=new Schema2CombatRules();
    private final UUID campaign=UUID.randomUUID(),combat=UUID.randomUUID(),a=UUID.randomUUID(),b=UUID.randomUUID();
    private final ProductionSchema2Projection material=material();
    private final Map<UUID,Context> roster=new HashMap<>(Map.of(a,context(material,campaign,a),b,context(material,campaign,b)));
    private Battle battle;
    private Resolution apply(Command command,int...values) {
        UUID operation=UUID.randomUUID();var prepared=rules.preflight(operation,combat,campaign,roster,battle,command);
        AtomicInteger cursor=new AtomicInteger();
        Resolution result=rules.resolve(prepared,sides->{assertTrue(cursor.get()<values.length,"unexpected die d"+sides);return values[cursor.getAndIncrement()];});
        assertEquals(values.length,cursor.get());rules.verify(operation,combat,campaign,roster,battle,command,result);
        for(HealthChange change:result.healthChanges())roster.put(change.characterId(),withState(roster.get(change.characterId()),change.after()));
        battle=result.after();return result;
    }
    private void start(Position first,Position second) {
        apply(Command.start(List.of(new Deployment(a,first,0),new Deployment(b,second,1)),List.of(a,b)),20,10);
        assertEquals(a,battle.activeActor());
    }
    private UUID item(UUID actor) {return roster.get(actor).character().equipment().getFirst().itemId();}
    private Combatant actor(UUID id) {return battle.combatants().stream().filter(x->x.characterId().equals(id)).findFirst().orElseThrow();}
    private Command pending(Kind kind,UUID item) {
        Flow flow=battle.activeFlow();Window window=flow.windows().getLast();Opportunity opportunity=window.opportunities().stream().filter(o->o.status()==OpportunityStatus.PENDING).findFirst().orElseThrow();
        return Command.reaction(kind,opportunity.actorId(),item,flow.flowKey(),flow.leafFrameKey(),window.windowKey(),opportunity.opportunityKey());
    }
    private Command resume() {Flow f=battle.activeFlow();return Command.continuation(f.movement().actorId(),f.flowKey(),f.leafFrameKey(),f.windows().getLast().windowKey());}

    @Test void initiativeAndRealAttackConsumeOneActionAndOneHealthPacket() {
        start(new Position(0,0),new Position(1,0));
        assertEquals(1, actor(a).actionsRemaining());
        assertEquals(1, actor(a).bonusActionsRemaining());
        assertEquals(0, actor(b).actionsRemaining());
        assertEquals(0, actor(b).bonusActionsRemaining());
        apply(Command.action(Kind.BEGIN_ATTACK,a));
        assertEquals(0, actor(a).actionsRemaining());
        assertEquals(1, actor(a).bonusActionsRemaining());
        var result=apply(Command.attack(a,b,item(a)),20,3,4);
        AttackAttempt attack=battle.flows().getLast().attacks().getFirst();
        assertTrue(attack.critical());assertEquals(List.of(3,4),attack.damageDice());assertEquals(9,attack.damageAmount());
        assertEquals(2,roster.get(b).character().hitPoints());assertEquals(1,result.healthChanges().size());
        assertEquals(1,actor(a).sequence().performed());assertTrue(actor(a).sequence().closed());assertNull(battle.activeFlow());
        assertEquals(0, actor(a).actionsRemaining());
        assertEquals(1, actor(a).bonusActionsRemaining());
        assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,Command.attack(a,b,item(a))));
    }
    @Test void naturalOneMissHasNoDamageAndNoHealthMutation() {
        start(new Position(0,0),new Position(1,0));apply(Command.action(Kind.BEGIN_ATTACK,a));
        var result=apply(Command.attack(a,b,item(a)),1);assertTrue(result.healthChanges().isEmpty());
        assertFalse(battle.flows().getLast().attacks().getFirst().hit());assertEquals(11,roster.get(b).character().hitPoints());
    }
    @Test void fullInvalidSuffixRejectsBeforeAnyPrefixOrRandomness() {
        start(new Position(0,0),new Position(0,1));Battle original=battle;
        var bad=Command.move(a,List.of(new Position(1,0),new Position(4,0)));
        assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,bad));
        assertSame(original,battle);assertEquals(0,actor(a).movementSpentHalfFeet());
    }
    @Test void opportunityOccursAtLeavingBoundaryAndPassDoesNotSpendReaction() {
        start(new Position(0,0),new Position(0,1));apply(Command.move(a,List.of(new Position(1,0),new Position(2,0))));
        assertEquals(new Position(1,0),actor(a).position());assertEquals(10,actor(a).movementSpentHalfFeet());
        assertEquals(1,battle.activeFlow().movement().cursor());assertTrue(actor(b).reactionAvailable());
        assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,Command.action(Kind.END_TURN,a)));
        apply(pending(Kind.PASS_REACTION,null));assertTrue(actor(b).reactionAvailable());
        assertEquals(WindowStatus.CLOSED,battle.activeFlow().windows().getLast().status());
        apply(resume());assertEquals(new Position(2,0),actor(a).position());assertEquals(20,actor(a).movementSpentHalfFeet());assertNull(battle.activeFlow());
    }
    @Test void opportunityDamageStopsOriginalSuffixWithoutReturningToOrigin() {
        start(new Position(0,0),new Position(0,1));apply(Command.move(a,List.of(new Position(1,0),new Position(2,0))));
        apply(pending(Kind.DECLARE_OPPORTUNITY_ATTACK,item(b)),20,5,5);
        assertEquals(0,roster.get(a).character().hitPoints());assertFalse(actor(b).reactionAvailable());assertEquals(new Position(1,0),actor(a).position());
        assertEquals(0, actor(a).actionsRemaining());
        assertEquals(0, actor(a).bonusActionsRemaining());
        assertEquals(0, actor(a).remainingMovementHalfFeet(rules.speed(roster, battle, a)));
        apply(resume());assertNull(battle.activeFlow());assertEquals(new Position(1,0),actor(a).position());assertEquals(10,actor(a).movementSpentHalfFeet());
        assertEquals(MovementStatus.STOPPED,battle.flows().getLast().movement().status());assertEquals(1,battle.flows().getLast().attacks().size());
        assertTrue(actor(a).prone());assertEquals("GROUND",roster.get(a).character().equipment().getFirst().location());
        assertEquals(combat,roster.get(a).character().equipment().getFirst().groundCombatId());assertEquals(1,roster.get(a).character().equipment().getFirst().groundX());
    }
    @Test void disengageSuppressesEveryBoundaryAndDashExtendsExistingPool() {
        start(new Position(0,0),new Position(0,1));apply(Command.action(Kind.DISENGAGE,a));
        apply(Command.move(a,List.of(new Position(1,0),new Position(2,0))));assertNull(battle.activeFlow());assertTrue(actor(b).reactionAvailable());
        apply(Command.action(Kind.END_TURN,a));apply(Command.action(Kind.END_TURN,b));assertEquals(a,battle.activeActor());
        apply(Command.action(Kind.DASH,a));assertEquals(30,actor(a).movementBonus());
        apply(Command.move(a,List.of(new Position(3,0),new Position(4,0),new Position(5,0),new Position(6,0),new Position(7,0),new Position(8,0),new Position(9,0))));
        assertEquals(70,actor(a).movementSpentHalfFeet());
    }
    @Test void zeroHpTargetGrantsAdvantageAndCriticalCountsTwoFailures() {
        Context target=roster.get(b);roster.put(b,withState(target,Schema2CombatEquipmentFacts.drop(withHealth(target.character(),0,new HealthState(20,0,0,false,false,null)),combat,new Position(1,0))));
        start(new Position(0,0),new Position(1,0));apply(Command.action(Kind.BEGIN_ATTACK,a));
        var result=apply(Command.attack(a,b,item(a)),2,12,1,1);
        AttackAttempt attack=battle.flows().getLast().attacks().getFirst();assertTrue(attack.advantage());assertTrue(attack.critical());
        assertEquals(2,roster.get(b).character().health().deathFailures());assertEquals(16,roster.get(b).character().health().temporaryHitPoints());
        assertEquals(4,result.healthChanges().getFirst().damageAmount());
    }
    @Test void automaticDeathSaveHappensOnlyOnTheActualIncomingTurn() {
        Context target=roster.get(b);roster.put(b,withState(target,Schema2CombatEquipmentFacts.drop(withHealth(target.character(),0,new HealthState(0,2,0,false,false,null)),combat,new Position(2,0))));
        start(new Position(0,0),new Position(2,0));
        var result=apply(Command.action(Kind.END_TURN,a),10,3);assertEquals(b,battle.activeActor());
        assertTrue(result.healthChanges().getFirst().deathSave());assertTrue(roster.get(b).character().health().stable());assertEquals(180L,roster.get(b).character().health().stableRecoveryMinute());
        apply(Command.action(Kind.END_TURN,b));apply(Command.action(Kind.END_TURN,a));assertTrue(roster.get(b).character().health().stable());
    }
    @Test void dodgeUsesActualSecondDieAndExpiresAtTheActorsNextTurnStart() {
        start(new Position(0,0),new Position(1,0));apply(Command.action(Kind.END_TURN,a));apply(Command.action(Kind.DODGE,b));apply(Command.action(Kind.END_TURN,b));
        apply(Command.action(Kind.BEGIN_ATTACK,a));apply(Command.attack(a,b,item(a)),20,1);
        var attempt=battle.flows().getLast().attacks().getFirst();assertTrue(attempt.disadvantage());assertEquals(1,attempt.selectedD20());assertFalse(attempt.hit());
        apply(Command.action(Kind.END_TURN,a));assertFalse(actor(b).dodging());
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"END_COMBAT", "CONFIRM_CEASEFIRE"})
    void combatHandoffClearsDodgeForEveryParticipant(Kind kind) {
        start(new Position(0, 0), new Position(1, 0));
        apply(Command.action(Kind.DODGE, a));
        apply(Command.action(Kind.END_TURN, a));
        apply(Command.action(Kind.DODGE, b));
        Combatant first = actor(a), second = actor(b);
        assertTrue(first.dodging());
        assertTrue(second.dodging());
        var subject = new CreatureRef(CreatureKind.CHARACTER, a);
        var dice = new ArrayDeque<>(List.of(1, 20, 1));
        var rolls = new ArrayList<Roll>();
        Schema2ActionFlowRules.Roller roller = (purpose, id, sides) -> {
            int value = dice.removeFirst();
            rolls.add(new Roll(purpose, id, sides, value));
            return value;
        };
        var dodging = Schema2SavingThrowRules.prepare(roster, battle, subject, "ability.dexterity");
        var combatSave = Schema2SavingThrowRules.resolve(dodging, 0, "DEX_SAVE", a, 10, roller);
        assertTrue(combatSave.advantage());
        assertEquals(20, Schema2SavingThrowRules.selectedD20(combatSave));
        assertTrue(combatSave.success());

        var handoff = apply(Command.action(kind, kind == Kind.END_COMBAT ? b : null));
        assertEquals(Status.EXPLORATION, battle.status());
        assertEquals(List.of(), handoff.rolls());
        assertFalse(actor(a).dodging());
        assertFalse(actor(b).dodging());
        assertEquals(List.of(first.position(), second.position()), List.of(actor(a).position(), actor(b).position()));
        assertEquals(List.of(0, 0), List.of(actor(a).actionsRemaining(), actor(b).actionsRemaining()));
        var exploring = Schema2SavingThrowRules.prepare(roster, battle, subject, "ability.dexterity");
        var explorationSave = Schema2SavingThrowRules.resolve(exploring, 0, "DEX_SAVE", a, 10, roller);
        assertFalse(explorationSave.advantage());
        assertFalse(explorationSave.disadvantage());
        assertNull(explorationSave.secondD20());
        assertEquals(1, Schema2SavingThrowRules.selectedD20(explorationSave));
        assertEquals(1 + explorationSave.abilityModifier() + explorationSave.proficiencyBonus(), explorationSave.total());
        assertFalse(explorationSave.success());
        assertEquals(List.of(new Roll("DEX_SAVE_D20", a, 20, 1), new Roll("DEX_SAVE_SECOND_D20", a, 20, 20),
                new Roll("DEX_SAVE_D20", a, 20, 1)), rolls);
        assertTrue(dice.isEmpty());
        var malformed = Schema2CombatRules.replaceActor(battle, first);
        assertEquals("ACTION_FLOW_FROZEN_DATA_INVALID", assertThrows(IllegalArgumentException.class,
                () -> Schema2CombatStateValidator.validate(malformed)).getMessage());
    }

    @Test void savedDiceAndDomainOutcomeAreVerifiedWithoutAnyRng() {
        UUID operation=UUID.randomUUID();Command command=Command.start(List.of(new Deployment(a,new Position(0,0),0),new Deployment(b,new Position(2,0),1)),List.of(a,b));
        var prepared=rules.preflight(operation,combat,campaign,roster,null,command);var saved=rules.resolve(prepared,sides->10);
        rules.verify(operation,combat,campaign,roster,null,command,saved);
        var wrong=new Resolution(saved.after(),saved.healthChanges(),List.of(new Roll("INITIATIVE",a,20,1)),saved.facts());
        assertThrows(IllegalArgumentException.class,()->rules.verify(operation,combat,campaign,roster,null,command,wrong));
    }
    @Test void naturalTwentyWakesButDoesNotStandAndHalfFootBudgetKeepsTwelveAndAHalfFeet() {
        var slower=material(25,5);roster.put(a,context(slower,campaign,a));Context target=context(slower,campaign,b);
        roster.put(b,withState(target,Schema2CombatEquipmentFacts.drop(withHealth(target.character(),0,HealthState.INITIAL),combat,new Position(2,0))));
        start(new Position(0,0),new Position(2,0));apply(Command.action(Kind.END_TURN,a),20);
        assertEquals(1,roster.get(b).character().hitPoints());assertTrue(actor(b).prone());
        apply(Command.action(Kind.STAND_UP,b));assertFalse(actor(b).prone());assertEquals(25,actor(b).movementSpentHalfFeet());
        apply(Command.move(b,List.of(new Position(3,0))));assertEquals(35,actor(b).movementSpentHalfFeet());
    }
    @Test void proneAtTenFeetCancelsUnconsciousAdvantageAndDoesNotGrantAutomaticCritical() {
        var longer=material(30,10);roster.put(a,context(longer,campaign,a));Context target=context(longer,campaign,b);
        roster.put(b,withState(target,Schema2CombatEquipmentFacts.drop(withHealth(target.character(),0,new HealthState(20,0,0,false,false,null)),combat,new Position(2,0))));
        start(new Position(0,0),new Position(2,0));apply(Command.action(Kind.BEGIN_ATTACK,a));apply(Command.attack(a,b,item(a)),12,3);
        var attack=battle.flows().getLast().attacks().getFirst();assertTrue(attack.advantage());assertTrue(attack.disadvantage());assertNull(attack.secondD20());assertFalse(attack.critical());
        assertEquals(1,roster.get(b).character().health().deathFailures());
    }
    @Test void multipleOpportunitiesUseFrozenInitiativeOrderAndOnlyCreateTheCurrentSelection() {
        UUID c=UUID.randomUUID();roster.put(c,context(material,campaign,c));
        apply(Command.start(List.of(new Deployment(a,new Position(0,0),0),new Deployment(b,new Position(0,1),1),new Deployment(c,new Position(0,-1),1)),List.of(a,b,c)),20,15,10);
        apply(Command.move(a,List.of(new Position(1,0),new Position(2,0))));Flow flow=battle.activeFlow();Window window=flow.windows().getLast();
        assertEquals(List.of(b,c),window.opportunities().stream().map(Opportunity::actorId).toList());assertNull(window.opportunities().get(1).selectionFrameKey());
        var late=Command.reaction(Kind.PASS_REACTION,c,null,flow.flowKey(),flow.leafFrameKey(),window.windowKey(),window.opportunities().get(1).opportunityKey());
        assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,late));
        apply(pending(Kind.PASS_REACTION,null));apply(pending(Kind.PASS_REACTION,null));apply(resume());assertNull(battle.activeFlow());
        assertEquals(3,battle.flows().getLast().frames().size());
    }
    @Test void reactionUsedAfterOwnTurnIsNotRestoredByTheRoundBoundary() {
        UUID c=UUID.randomUUID();roster.put(c,context(material,campaign,c));
        apply(Command.start(List.of(new Deployment(a,new Position(10,10),0),new Deployment(b,new Position(0,1),0),new Deployment(c,new Position(0,0),1)),List.of(a,b,c)),20,15,10);
        apply(Command.action(Kind.END_TURN,a));apply(Command.action(Kind.END_TURN,b));apply(Command.move(c,List.of(new Position(1,0),new Position(2,0))));
        apply(pending(Kind.DECLARE_OPPORTUNITY_ATTACK,item(b)),1);apply(resume());assertFalse(actor(b).reactionAvailable());
        apply(Command.action(Kind.END_TURN,c));assertEquals(a,battle.activeActor());assertFalse(actor(b).reactionAvailable());
        for(Context context:roster.values())assertEquals(6,context.character().rest().second());
        apply(Command.action(Kind.END_TURN,a));
        assertTrue(actor(b).reactionAvailable());
        assertEquals(1, actor(b).actionsRemaining());
        assertEquals(1, actor(b).bonusActionsRemaining());
    }

    @Test void malformedActionCountsAreRejectedAsFrozenData() {
        start(new Position(0,0),new Position(2,0));
        Combatant current = actor(a);
        for (int[] counts : new int[][] { {-1, 1}, {2, 1}, {1, -1}, {1, 2} }) {
            var invalidActor = new Combatant(a, current.position(), current.side(), counts[0], counts[1],
                    current.reactionAvailable(), 0, 0, false, false, null, false, false);
            Battle malformed = Schema2CombatRules.replaceActor(battle, invalidActor);
            var rejected = assertThrows(IllegalArgumentException.class, () ->
                    rules.preflight(UUID.randomUUID(), combat, campaign, roster, malformed, Command.action(Kind.DASH, a)));
            assertEquals("ACTION_FLOW_FROZEN_DATA_INVALID", rejected.getMessage());
        }
    }
    @Test void explicitAdvanceRecordsLostEligibilityAfterEarlierOpportunityIncapacitatesMover() {
        UUID c=UUID.randomUUID();roster.put(c,context(material,campaign,c));
        apply(Command.start(List.of(new Deployment(a,new Position(0,0),0),new Deployment(b,new Position(0,1),1),new Deployment(c,new Position(0,-1),1)),List.of(a,b,c)),20,15,10);
        apply(Command.move(a,List.of(new Position(1,0),new Position(2,0))));
        assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,pending(Kind.ADVANCE_WINDOW,null)));
        apply(pending(Kind.DECLARE_OPPORTUNITY_ATTACK,item(b)),20,5,5);assertEquals(0,roster.get(a).character().hitPoints());
        apply(pending(Kind.ADVANCE_WINDOW,null));assertTrue(actor(c).reactionAvailable());
        assertEquals(OpportunityStatus.INELIGIBLE,battle.activeFlow().windows().getLast().opportunities().get(1).status());
        apply(resume());assertEquals(MovementStatus.STOPPED,battle.flows().getLast().movement().status());assertEquals(new Position(1,0),actor(a).position());
    }
    @Test void mandatorySuffixBoundDecreasesForEachDecisionAndClosedWindowReturn() {
        start(new Position(0,0),new Position(0,1));Command move=Command.move(a,List.of(new Position(1,0),new Position(2,0)));
        int opening=rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,move).requiredSuffixEvents();
        apply(move);Command pass=pending(Kind.PASS_REACTION,null);
        int decision=rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,pass).requiredSuffixEvents();assertTrue(decision<opening);
        apply(pass);int returning=rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,resume()).requiredSuffixEvents();
        assertEquals(decision-1,returning);apply(resume());assertNull(battle.activeFlow());
    }
    @Test void missingHeldWeaponConsumerRejectsWholeCombatBeforeInitiative() {
        var files=Schema2CombatTestFixture.packages();var rows=com.dndtool.module.composition.Schema2GrantFixtures.json(files.getFirst().get("rules.json")).getAsJsonArray();
        for(int i=rows.size()-1;i>=0;i--)if(rows.get(i).getAsJsonObject().getAsJsonObject("identity").get("rule_key").getAsString().equals("weapon_attack.ordinary"))rows.remove(i);
        files.getFirst().put("rules.json",rows.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var incomplete=com.dndtool.module.composition.ProductionSchema2Projection.compose(com.dndtool.module.composition.Schema2GrantFixtures.artifacts(files));
        roster.put(a,context(incomplete,campaign,a));roster.put(b,context(incomplete,campaign,b));
        var command=Command.start(List.of(new Deployment(a,new Position(0,0),0),new Deployment(b,new Position(1,0),1)),List.of(a,b));
        var failure=assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,null,command));
        assertEquals("ACTION_FLOW_RULE_UNSUPPORTED",failure.getMessage());
    }
    @Test void endingCombatMidRoundEntersExplorationWithoutStartingAnotherTurn() {
        start(new Position(0,0),new Position(2,0));
        var result=apply(Command.action(Kind.END_COMBAT,a));assertEquals(Status.EXPLORATION,battle.status());
        assertEquals(1,battle.turnNumber());assertEquals(a,battle.activeActor());assertTrue(result.rolls().isEmpty());
        for(Context context:roster.values())assertEquals(6,context.character().rest().second());
        apply(Command.action(Kind.CLOSE_SCENE,a));assertEquals(Status.ENDED,battle.status());
        for(Context context:roster.values())assertEquals(6,context.character().rest().second());
    }
    @Test void endingTheFinalTurnClosesItsSequenceAndSettlesSixSecondsWithoutStartingAnotherTurn() {
        start(new Position(0,0),new Position(0,1));apply(Command.move(a,List.of(new Position(1,0),new Position(2,0))));
        apply(pending(Kind.DECLARE_OPPORTUNITY_ATTACK,item(b)),20,5,5);apply(resume());apply(Command.action(Kind.END_TURN,a));
        assertEquals(0,roster.get(a).character().hitPoints());apply(Command.action(Kind.BEGIN_ATTACK,b));
        var prepared=rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,Command.action(Kind.END_COMBAT,b));
        assertEquals(Set.of(a,b),prepared.possibleHealthTargets());assertEquals(0,prepared.requiredSuffixEvents());
        var ended=apply(Command.action(Kind.END_COMBAT,b));assertEquals(Status.EXPLORATION,battle.status());
        assertEquals(1,battle.round());assertEquals(2,battle.turnNumber());assertEquals(b,battle.activeActor());
        assertTrue(actor(b).sequence().closed());assertEquals(1,actor(b).sequence().forfeited());
        assertTrue(ended.rolls().isEmpty());assertEquals(2,ended.healthChanges().size());
        assertTrue(ended.healthChanges().stream().allMatch(change->change.timeAdvance() && change.seconds()==6 && !change.deathSave()));
        for(Context context:roster.values())assertEquals(6,context.character().rest().second());
        assertEquals(0,roster.get(a).character().health().deathFailures());
        Battle beforeClose = battle;
        Map<UUID, Context> beforeRoster = Map.copyOf(roster);
        var failure = assertThrows(IllegalArgumentException.class, () -> rules.preflight(UUID.randomUUID(), combat,
                campaign, roster, battle, Command.action(Kind.CLOSE_SCENE, b)));
        assertEquals("S2_SCENE_OBLIGATIONS_PENDING", failure.getMessage());
        assertEquals(beforeClose, battle);
        assertEquals(beforeRoster, roster);
    }
    @Test void eachRoundKeepsRoomForCeasefireAndMaximumStableRecovery() {
        long boundary = Schema2CharacterRestRules.MAX_MINUTE - 241;
        setClock(boundary,55);
        var command=Command.start(List.of(new Deployment(a,new Position(0,0),0),new Deployment(b,new Position(2,0),1)),List.of(a,b));
        var failure=assertThrows(IllegalArgumentException.class,()->rules.preflight(UUID.randomUUID(),combat,campaign,roster,null,command));
        assertEquals("S2_COMBAT_TIME_CAPACITY",failure.getMessage());assertNull(battle);
        setClock(boundary,48);start(new Position(0,0),new Position(2,0));
        apply(Command.action(Kind.END_TURN,a));apply(Command.action(Kind.END_TURN,b));
        for(Context context:roster.values()) {assertEquals(boundary,context.character().rest().minute());assertEquals(54,context.character().rest().second());}
        apply(Command.action(Kind.END_TURN,a));
        assertEquals("S2_COMBAT_TIME_CAPACITY", assertThrows(IllegalArgumentException.class,
                () -> rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,Command.action(Kind.END_TURN,b))).getMessage());
        apply(Command.action(Kind.END_COMBAT,b));
        assertEquals(Status.EXPLORATION,battle.status());
        apply(Command.action(Kind.CLOSE_SCENE,b));assertEquals(Status.ENDED,battle.status());
        for(Context context:roster.values())assertEquals(0,context.character().rest().second());
    }
    private void setClock(long minute,int second) {
        for(var entry:Map.copyOf(roster).entrySet()) {
            State s=entry.getValue().character();State next=new State(s.identity(),s.campaignId(),s.characterId(),s.preparationOperationId(),s.characterClass(),s.abilities(),s.level(),s.proficiencyBonus(),s.hitPoints(),s.maximumHitPoints(),s.classes(),s.hitDicePools(),s.subclasses(),s.features(),s.feats(),s.proficiencies(),s.version(),s.resources(),new RestState(minute,second,null,null,null),s.equipment(),s.health());
            roster.put(entry.getKey(),withState(entry.getValue(),next));
        }
    }
}
