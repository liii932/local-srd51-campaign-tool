package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.module.composition.Schema2SpellSaveDamageFixtures;
import com.dndtool.service.Schema2CharacterRuntime.SpellbookInput;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatState.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static com.dndtool.module.composition.Schema2MonsterFixtures.*;
import static com.dndtool.module.composition.Schema2WizardFixtures.*;
import static com.dndtool.service.Schema2CheckTestFixture.ITEM_WEAPON;
import static com.dndtool.service.Schema2CheckTestFixture.equipment;
import static com.dndtool.service.Schema2MonsterBreathRulesTest.id;
import static org.junit.jupiter.api.Assertions.*;

class Schema2SculptSpellsRulesTest {
    private static final UUID CASTER=id(1), ALLY=id(2), HIDDEN=id(3), MONSTER=id(4);

    @Test void characterAndMonsterAutoSaveWhileAnUnseenCreatureStillRollsAndTakesDamage() {
        var f = new Fixture(2);
        f.addWizard(ALLY,1,SHIELD);
        f.addWizard(HIDDEN,1,SHIELD);
        f.start(List.of(f.at(ALLY,1,0),f.at(HIDDEN,3,0)),
                List.of(new MonsterDeployment(MONSTER,MUMMY,new Position(2,1),1)),20,10,5,2);
        f.apply(Command.setObservationCell(new ObservationCellInput(new Position(2,0),true,true,Cover.NONE)));
        assertFalse(Schema2ObservationRules.visible(f.battle,CASTER,HIDDEN));
        var cast = f.burning(1,0,List.of(MONSTER,ALLY));
        assertEquals(List.of(ALLY,MONSTER), Schema2SpellRules.sculptSpellTargets(f.roster,f.battle,CASTER,cast));
        assertDoesNotThrow(() -> f.rules.preflightCandidate(UUID.randomUUID(),f.roster,f.battle,Command.cast(CASTER,cast),
                Set.of(CASTER,ALLY,MONSTER)));
        long slots = f.firstRankSlots();
        var released = f.apply(Command.cast(CASTER,cast),3,4,5);
        assertEquals(slots-1,f.firstRankSlots());
        assertEquals(1,released.healthChanges().size());
        var active = f.battle.activeFlow();
        var declared = active.casts().getFirst().sculptSpells();
        assertEquals(SCULPT_SPELLS,declared.feature());
        assertEquals(List.of(ALLY,MONSTER),declared.targets());
        var pending = f.batch();
        assertEquals(List.of(ALLY,HIDDEN,MONSTER),pending.targetProof().targets().stream().map(CreatureRef::creatureId).toList());
        assertEquals(List.of(ALLY,MONSTER),pending.spellSource().sculptedTargets());
        assertEquals(List.of(3,4,5),pending.sharedRoll().dice());
        f.rejectForgedSaveRoll(ALLY);
        var completed = f.apply(f.continueBatch(),20);
        assertEquals(List.of(new Roll("SPELL_DEX_D20",HIDDEN,20,20)),completed.rolls());
        assertEquals(List.of(0,6,0),f.batch().packets().stream().map(DamagePacket::damageAmount).toList());
        assertEquals(List.of(HIDDEN),completed.healthChanges().stream().map(HealthChange::characterId).toList());
        for (int ordinal : List.of(0,2)) {
            var check = f.batch().checks().get(ordinal);
            assertEquals(CheckMode.AUTO_SUCCESS,check.mode());
            assertTrue(check.success());
            assertNull(check.firstD20());
            assertNull(check.secondD20());
            assertNull(check.blessingD4());
        }
        assertNull(f.battle.activeFlow());
    }

    @Test void unsupportedSelectionsFailBeforeTheCastSpendsAnything() {
        var f = new Fixture(3);
        f.addWizard(ALLY,1,SHIELD);
        f.addWizard(HIDDEN,1,SHIELD);
        f.start(List.of(f.at(ALLY,1,0),f.at(HIDDEN,3,0)),List.of(),20,10,5);
        f.apply(Command.setObservationCell(new ObservationCellInput(new Position(2,0),true,true,Cover.NONE)));
        var before = f.battle;
        long slots = f.firstRankSlots();
        f.reject("S2_SPELL_SCULPT_TARGET",f.burning(1,0,List.of(CASTER)));
        f.reject("S2_SPELL_SCULPT_TARGET",f.burning(1,0,List.of(HIDDEN)));
        f.reject("S2_SPELL_SCULPT_TARGET",f.burning(1,4,List.of(ALLY)));
        f.reject("S2_SPELL_SCULPT_UNAVAILABLE",f.burning(2,0,List.of(ALLY)));
        f.reject("S2_SPELL_SCULPT_UNAVAILABLE",new CastInput(CASTING,SHIELD,List.of(CASTER),null,1,null,null,List.of(ALLY)));
        for (var bad : List.of(List.of(ALLY,ALLY),List.of(ALLY,HIDDEN,MONSTER)))
            assertEquals("S2_SPELL_SCULPT_TARGET",assertThrows(IllegalArgumentException.class,() -> f.burning(1,0,bad)).getMessage());
        assertSame(before,f.battle);
        assertEquals(slots,f.firstRankSlots());
        assertTrue(f.battle.combatants().getFirst().actionAvailable());

        var withoutFeature = new Fixture(1);
        withoutFeature.addWizard(ALLY,1,SHIELD);
        withoutFeature.start(List.of(withoutFeature.at(ALLY,1,0)),List.of(),20,5);
        var selection = withoutFeature.burning(1,0,List.of(ALLY));
        assertTrue(Schema2SpellRules.sculptSpellTargets(withoutFeature.roster,withoutFeature.battle,CASTER,selection).isEmpty());
        withoutFeature.reject("S2_SPELL_SCULPT_UNAVAILABLE",selection);
    }

    @Test void emptyConeUsesTheSameContinuationWithoutRollingAndUnsculptedUpcastIsUnchanged() {
        var empty = new Fixture(2);
        empty.addWizard(ALLY,1,SHIELD);
        empty.start(List.of(empty.at(ALLY,1,0)),List.of(),20,5);
        assertTrue(empty.apply(Command.cast(CASTER,empty.burning(1,4,List.of()))).rolls().isEmpty());
        assertEquals(BatchStatus.ROLLED,empty.batch().status());
        assertNull(empty.batch().sharedRoll());
        assertTrue(empty.apply(empty.continueBatch()).rolls().isEmpty());
        assertEquals(BatchStatus.NO_TARGETS,empty.batch().status());
        assertTrue(empty.batch().checks().isEmpty());
        assertNull(empty.battle.activeFlow());

        var upcast = new Fixture(3);
        upcast.addWizard(ALLY,1,SHIELD);
        upcast.start(List.of(upcast.at(ALLY,1,0)),List.of(),20,5);
        upcast.apply(Command.cast(CASTER,upcast.burning(2,0,List.of())),1,1,1,1);
        upcast.apply(upcast.continueBatch(),1);
        assertEquals(2,upcast.batch().spellSource().slotLevel());
        assertEquals(CheckMode.ROLL,upcast.batch().checks().getFirst().mode());
        assertEquals(4,upcast.batch().packets().getFirst().damageAmount());
    }

    @Test void counteredDeclarationRetainsTheChoiceWithoutCreatingARollOrBatch() {
        var f = new Fixture(2);
        f.addWizard(ALLY,5,COUNTERSPELL);
        f.start(List.of(f.at(ALLY,1,0)),List.of(),20,5);
        var declared = f.apply(Command.cast(CASTER,f.burning(1,0,List.of(ALLY))));
        assertTrue(declared.rolls().isEmpty());
        var flow = f.battle.activeFlow();
        var window = flow.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        var reaction = new CastInput(CASTING,COUNTERSPELL,List.of(CASTER),null,3,flow.rootFrameKey());
        f.apply(Command.reactionSpell(Kind.DECLARE_COUNTERSPELL,ALLY,reaction,flow.flowKey(),flow.leafFrameKey(),
                window.windowKey(),opportunity.opportunityKey()));
        flow = f.battle.activeFlow();
        var finished = f.apply(Command.reaction(Kind.CONTINUE_FLOW,CASTER,null,flow.flowKey(),flow.leafFrameKey(),
                window.windowKey(),null));
        assertTrue(finished.rolls().isEmpty());
        assertNull(f.battle.activeFlow());
        var cast = f.battle.flows().getLast().casts().getFirst();
        assertEquals(CastStatus.COUNTERED,cast.status());
        assertEquals(List.of(ALLY),cast.sculptSpells().targets());
        assertTrue(f.battle.saveDamageBatches().isEmpty());
    }

    @Test void nestedReadyAttackCanRemoveASelectedCreatureFromTheFinalCone() {
        var f = new Fixture(5,spell("burning_hands"),COUNTERSPELL);
        f.addWizard(ALLY,5,COUNTERSPELL);
        f.addWizard(HIDDEN,1,SHIELD);
        UUID weapon = f.equipWeapon(HIDDEN);
        f.start(List.of(f.at(ALLY,-1,0),f.at(HIDDEN,1,1)),
                List.of(new MonsterDeployment(MONSTER,COMMONER,new Position(1,0),2)),15,8,20,5);
        f.apply(Command.ready(HIDDEN,new ReadyInput(new ReadyTrigger(TriggerKind.CAST_COMPLETED,ALLY,null),
                ReadyResponseKind.ATTACK,MONSTER,weapon,List.of(),null)));
        f.apply(Command.action(Kind.END_TURN,HIDDEN));
        f.apply(Command.cast(CASTER,f.burning(1,0,List.of(MONSTER))));
        f.apply(f.counterspell(ALLY,CASTER));
        f.apply(f.counterspell(CASTER,ALLY));
        f.apply(f.resumeCastWindow(ALLY));
        var flow = f.battle.activeFlow();
        var window = f.currentWindow();
        var option = window.opportunities().getFirst();
        f.apply(Command.releaseReady(HIDDEN,option.options().getFirst().readyKey(),flow.flowKey(),flow.leafFrameKey(),
                window.windowKey(),option.opportunityKey()),20,8,8);
        assertTrue(Schema2MonsterRules.instance(f.battle,MONSTER).dead());
        f.apply(f.resumeCastWindow(ALLY));
        var release = f.apply(f.resumeCastWindow(CASTER));
        assertTrue(release.rolls().isEmpty());
        assertEquals(List.of(MONSTER),f.battle.activeFlow().casts().getFirst().sculptSpells().targets());
        assertTrue(f.batch().targetProof().targets().isEmpty());
        assertTrue(f.batch().spellSource().sculptedTargets().isEmpty());
        assertEquals("CORPSE_NOT_CREATURE",f.batch().targetProof().candidates().stream()
                .filter(c -> c.creature().creatureId().equals(MONSTER)).findFirst().orElseThrow().reason());
        f.apply(f.continueBatch());
        assertEquals(BatchStatus.NO_TARGETS,f.batch().status());
    }

    private static final class Fixture {
        final Schema2CombatRules rules = new Schema2CombatRules();
        final ProductionSchema2Projection material = Schema2SpellSaveDamageFixtures.projection();
        final UUID campaign = UUID.randomUUID(), combat = UUID.randomUUID();
        final Map<UUID,Context> roster = new LinkedHashMap<>();
        Battle battle;

        Fixture(int level) {
            this(level,spell("burning_hands"));
        }

        Fixture(int level, RuleIdentity... prepared) {
            addWizard(CASTER,level,prepared);
        }

        void addWizard(UUID actor, int level, RuleIdentity... prepared) {
            Context context = learnedContext(material,campaign,actor,level);
            var state = longRest(material,context.character());
            state = new Schema2WizardSpellbookRules().apply(material,state,Schema2CharacterRuntime.Command.spellbook(
                    "SPELLBOOK_PREPARED",new SpellbookInput(CASTING,List.of(),List.of(prepared))));
            roster.put(actor,new Context(material,context.initial(),state,30_000));
        }

        UUID equipWeapon(UUID actor) {
            Context context = roster.get(actor);
            UUID weapon = UUID.randomUUID();
            var equipmentRules = new Schema2CharacterEquipmentRules();
            var state = equipmentRules.apply(material,context.character(),equipment("ITEM_ACQUIRED",weapon,ITEM_WEAPON,"CARRIED"),weapon);
            state = equipmentRules.apply(material,state,equipment("ITEM_EQUIPPED",weapon,null,"MAIN_HAND"),UUID.randomUUID());
            roster.put(actor,context.after(state,0));
            return weapon;
        }

        Deployment at(UUID actor, int x, int y) {
            return new Deployment(actor,new Position(x,y),1);
        }

        void start(List<Deployment> others, List<MonsterDeployment> monsters, int... dice) {
            var deployments = new ArrayList<>(List.of(new Deployment(CASTER,new Position(0,0),0)));
            deployments.addAll(others);
            var ties = new ArrayList<>(deployments.stream().map(Deployment::characterId).toList());
            monsters.forEach(monster -> ties.add(monster.monsterId()));
            apply(Command.start(deployments,monsters,ties),dice);
        }

        CastInput burning(int level, int direction, List<UUID> selected) {
            return new CastInput(CASTING,spell("burning_hands"),List.of(),null,level,null,direction,selected);
        }

        long firstRankSlots() {
            return roster.get(CASTER).character().resources().stream().filter(r -> r.identity().equals(SLOT1))
                    .findFirst().orElseThrow().current();
        }

        SaveDamageBatch batch() { return battle.saveDamageBatches().getLast(); }

        Command continueBatch() {
            var flow = battle.activeFlow();
            return Command.continueBreath(CASTER,flow.flowKey(),flow.leafFrameKey());
        }

        Window currentWindow() {
            var flow = battle.activeFlow();
            var leaf = flow.frames().stream().filter(frame -> frame.frameKey().equals(flow.leafFrameKey())).findFirst().orElseThrow();
            return flow.windows().stream().filter(window -> window.windowKey().equals(leaf.windowKey())).findFirst().orElseThrow();
        }

        Command counterspell(UUID actor, UUID target) {
            var flow = battle.activeFlow();
            var window = currentWindow();
            var pending = window.opportunities().stream().filter(o -> o.status()==OpportunityStatus.PENDING).findFirst().orElseThrow();
            assertEquals(actor,pending.actorId());
            var cast = new CastInput(CASTING,COUNTERSPELL,List.of(target),null,3,window.ownerFrameKey());
            return Command.reactionSpell(Kind.DECLARE_COUNTERSPELL,actor,cast,flow.flowKey(),flow.leafFrameKey(),
                    window.windowKey(),pending.opportunityKey());
        }

        Command resumeCastWindow(UUID actor) {
            var flow = battle.activeFlow();
            return Command.reaction(Kind.CONTINUE_FLOW,actor,null,flow.flowKey(),flow.leafFrameKey(),currentWindow().windowKey(),null);
        }

        void rejectForgedSaveRoll(UUID protectedTarget) {
            UUID operation = UUID.randomUUID();
            Command command = continueBatch();
            var prepared = rules.preflight(operation,combat,campaign,roster,battle,command);
            var valid = rules.resolve(prepared,sides -> 20);
            var rolls = new ArrayList<>(valid.rolls());
            rolls.add(new Roll("SPELL_DEX_D20",protectedTarget,20,20));
            var forged = new Resolution(valid.after(),valid.healthChanges(),rolls,valid.facts());
            assertThrows(IllegalArgumentException.class,
                    () -> rules.verify(operation,combat,campaign,roster,battle,command,forged));
        }

        void reject(String code, CastInput cast) {
            var error = assertThrows(IllegalArgumentException.class,() ->
                    rules.preflight(UUID.randomUUID(),combat,campaign,roster,battle,Command.cast(CASTER,cast)));
            assertEquals(code,error.getMessage());
        }

        Resolution apply(Command command, int... rolls) {
            UUID operation = UUID.randomUUID();
            var prepared = rules.preflight(operation,combat,campaign,roster,battle,command);
            var index = new AtomicInteger();
            var result = rules.resolve(prepared,sides -> {
                int i = index.getAndIncrement();
                assertTrue(i<rolls.length,"unexpected d"+sides+" at index "+i);
                return rolls[i];
            });
            assertEquals(rolls.length,index.get());
            rules.verify(operation,combat,campaign,roster,battle,command,result);
            for (var change : result.healthChanges())
                roster.put(change.characterId(),roster.get(change.characterId()).after(change.after(),0));
            battle = result.after();
            return result;
        }
    }
}
