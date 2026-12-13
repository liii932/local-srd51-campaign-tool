package com.dndtool.service;

import com.dndtool.module.composition.ProductionRuleArtifact;
import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2RulesBinding;
import com.dndtool.service.Schema2CharacterRuntime.HealthState;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatState.*;
import com.dndtool.service.storage.CampaignRuleContext;
import com.dndtool.service.storage.CampaignRuleSupport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static com.dndtool.module.composition.Schema2CompositionKernel.GOBLIN_MONSTER;
import static com.dndtool.service.Schema2CheckTestFixture.equipment;
import static org.junit.jupiter.api.Assertions.*;

class Schema2KnockoutRulesTest {
    private static final CampaignRuleContext CATALOG = productionCatalog();
    private final CampaignRuleContext catalog = CATALOG;
    private final UUID campaign = UUID.randomUUID(), combat = UUID.randomUUID();
    private final Schema2CombatRules rules = new Schema2CombatRules();
    private final Map<UUID, Context> roster = new HashMap<>();
    private final List<Schema2CombatHistory.Event> events = new ArrayList<>();
    private Battle battle;

    @Test void positiveHpDropRetainsDamageUntilTheAttackerChoosesAndStabilizesDespiteMassiveDamage() {
        UUID attacker = character("fighter"), target = character("fighter");
        UUID sword = hold(attacker, "item.longsword");
        UUID targetWeapon = hold(target, "item.longsword");
        lowerHealth(target, 1, 3);
        startTwoCharacters(attacker, target);
        apply(Command.action(Kind.BEGIN_ATTACK, attacker));
        var pending = apply(Command.attack(attacker, target, sword), 20, 8, 8);
        var attack = currentAttack();
        assertEquals(AttackStatus.DAMAGE_PENDING_OUTCOME, attack.status());
        assertEquals(new KnockoutEvidence(KnockoutDisposition.PENDING, null), attack.knockout());
        assertEquals(List.of(8, 8), attack.damageDice());
        assertEquals(0, actor(attacker).sequence().performed());
        assertTrue(pending.healthChanges().isEmpty());
        assertEquals(1, roster.get(target).character().hitPoints());
        assertEquals(3, roster.get(target).character().health().temporaryHitPoints());

        reject(choice(Kind.KNOCK_OUT, target), "ACTION_FLOW_TARGET_MISMATCH");
        reject(Command.knockout(Kind.KNOCK_OUT, attacker, battle.activeFlow().flowKey(), UUID.randomUUID()),
                "ACTION_FLOW_TARGET_MISMATCH");
        reject(Command.action(Kind.END_TURN, attacker), "ACTION_FLOW_BUSY");

        var result = apply(choice(Kind.KNOCK_OUT, attacker), 3);
        assertEquals(List.of(new Roll(Schema2KnockoutRules.RECOVERY_ROLL, target, 4, 3)), result.rolls());
        assertEquals(new KnockoutEvidence(KnockoutDisposition.KNOCKED_OUT, 3), currentAttack().knockout());
        assertEquals(attack.damageDice(), currentAttack().damageDice());
        assertEquals(attack.selectedD20(), currentAttack().selectedD20());
        var change = result.healthChanges().getFirst();
        assertEquals(4, change.healthResult().appliedAmount());
        assertEquals(0, change.after().hitPoints());
        assertTrue(change.after().health().stable());
        assertFalse(change.after().health().dead());
        assertEquals(0, change.after().health().temporaryHitPoints());
        assertTrue(actor(target).prone());
        assertFalse(Schema2MonsterRules.living(roster, battle, target));
        assertTrue(change.after().equipment().stream().anyMatch(e -> e.itemId().equals(targetWeapon)
                && e.location().equals("GROUND") && e.groundCombatId().equals(combat)));
        assertEquals(1, actor(attacker).sequence().performed());
        assertNull(battle.activeFlow());

        var afterClock = Schema2CombatTimeRules.advanceExplorationSeconds(catalog.projection(), change.after(), 10800);
        assertEquals(1, afterClock.hitPoints());
        assertFalse(afterClock.health().stable());
        var members = historyMembers();
        Schema2CombatHistory.validate(new Schema2CombatHistory.History(battle, members, events));
    }

    @Test void decliningAppliesTheOriginalDamageAndTheCharactersTurnStillRequiresADeathSave() {
        UUID attacker = character("fighter"), target = character("fighter");
        UUID sword = hold(attacker, "item.longsword");
        lowerHealth(target, 2, 0);
        startTwoCharacters(attacker, target);
        apply(Command.action(Kind.BEGIN_ATTACK, attacker));
        apply(Command.attack(attacker, target, sword), 20, 1, 1);
        var result = apply(choice(Kind.DECLINE_KNOCKOUT, attacker));
        assertTrue(result.rolls().isEmpty());
        assertEquals(new KnockoutEvidence(KnockoutDisposition.DECLINED, null), currentAttack().knockout());
        var down = result.healthChanges().getFirst().after();
        assertEquals(0, down.hitPoints());
        assertFalse(down.health().stable());
        assertFalse(down.health().dead());
        apply(Command.action(Kind.END_TURN, attacker), 20);
        assertEquals(1, roster.get(target).character().hitPoints());
        assertTrue(actor(target).prone());
        Schema2CombatHistory.validate(new Schema2CombatHistory.History(battle, historyMembers(), events));
    }

    @Test void anOpportunityAttackKnocksTheMonsterOutBeforeTheInterruptedMovementResumes() {
        UUID attacker = character("fighter"), goblin = UUID.randomUUID();
        UUID sword = hold(attacker, "item.longsword");
        apply(Command.start(List.of(new Deployment(attacker, new Position(0, 0), 0)),
                List.of(new MonsterDeployment(goblin, GOBLIN_MONSTER, new Position(1, 0), 1)),
                List.of(goblin, attacker)), 1, 20);
        apply(Command.move(goblin, List.of(new Position(2, 0))));
        var flow = battle.activeFlow();
        var window = flow.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        assertEquals(attacker, opportunity.actorId());
        apply(Command.reaction(Kind.DECLARE_OPPORTUNITY_ATTACK, attacker, sword, flow.flowKey(),
                flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey()), 20, 4, 4);
        assertEquals(7, Schema2MonsterRules.instance(battle, goblin).hitPoints());
        assertFalse(actor(attacker).reactionAvailable());
        assertEquals(KnockoutDisposition.PENDING, currentAttack().knockout().disposition());
        assertTrue(currentAttack().opportunityAttack());

        apply(choice(Kind.KNOCK_OUT, attacker), 2);
        var down = Schema2MonsterRules.instance(battle, goblin);
        assertEquals(0, down.hitPoints());
        assertTrue(down.stable());
        assertEquals(7200L, down.stableRecoverySecond());
        assertFalse(down.dead());
        assertFalse(Schema2MonsterRules.living(roster, battle, goblin));
        assertEquals(down, Schema2MonsterRules.afterDamage(down, 0));
        assertTrue(Schema2MonsterRules.afterDamage(down, 1).dead());
        var parent = battle.activeFlow();
        apply(Command.continuation(goblin, parent.flowKey(), parent.leafFrameKey(), window.windowKey()));
        assertNull(battle.activeFlow());
        assertEquals(new Position(1, 0), actor(goblin).position());

        var facts = new ArrayList<CombatFact>();
        assertSame(battle, Schema2MonsterRules.recoverStable(battle, 7199, facts));
        var recovered = Schema2MonsterRules.recoverStable(battle, 7200, facts);
        assertEquals(1, Schema2MonsterRules.instance(recovered, goblin).hitPoints());
        assertEquals(List.of("MONSTER_STABLE_RECOVERED"), facts.stream().map(CombatFact::kind).toList());
    }

    @Test void monstersCanChooseAfterMeleeButRangedDamageUsesTheNormalOutcome() {
        UUID target = character("fighter"), goblin = UUID.randomUUID();
        lowerHealth(target, 2, 0);
        apply(Command.start(List.of(new Deployment(target, new Position(0, 0), 0)),
                List.of(new MonsterDeployment(goblin, GOBLIN_MONSTER, new Position(1, 0), 1)),
                List.of(goblin, target)), 1, 20);
        var attack = Command.monsterAttack(goblin, target, new EntryIdentity(GOBLIN_MONSTER, "actions",
                GOBLIN_MONSTER.moduleKey(), "scimitar"));
        apply(attack, 20, 1, 1);
        assertEquals(AttackStatus.DAMAGE_PENDING_OUTCOME, currentAttack().status());
        apply(choice(Kind.KNOCK_OUT, goblin), 1);
        assertTrue(roster.get(target).character().health().stable());

        battle = null;
        events.clear();
        lowerHealth(target, 2, 0);
        apply(Command.start(List.of(new Deployment(target, new Position(0, 0), 0)),
                List.of(new MonsterDeployment(goblin, GOBLIN_MONSTER, new Position(3, 0), 1)),
                List.of(goblin, target)), 1, 20);
        apply(Command.monsterAttack(goblin, target, new EntryIdentity(GOBLIN_MONSTER, "actions",
                GOBLIN_MONSTER.moduleKey(), "shortbow")), 20, 1, 1);
        assertNull(battle.activeFlow());
        assertNull(currentAttack().knockout());
        assertEquals(0, roster.get(target).character().hitPoints());
        assertFalse(roster.get(target).character().health().stable());
    }

    @Test void readiedSneakAttackRollsOnceBeforeItsSeparateKnockoutChoice() {
        UUID rogue = character("rogue"), target = character("fighter"), ally = character("fighter");
        UUID rapier = hold(rogue, "item.rapier");
        lowerHealth(target, 5, 0);
        apply(Command.start(List.of(new Deployment(rogue, new Position(0, 0), 0),
                new Deployment(target, new Position(2, 0), 1), new Deployment(ally, new Position(2, 1), 0)),
                List.of(rogue, target, ally)), 20, 12, 1);
        var entry = new Position(1, 0);
        var trigger = new ReadyTrigger(TriggerKind.CREATURE_ENTER_CELL_AFTER, target, entry);
        apply(Command.ready(rogue, new ReadyInput(trigger, ReadyResponseKind.ATTACK, target, rapier, List.of(), null)));
        UUID ready = battle.readyPreparations().getFirst().readyKey();
        apply(Command.action(Kind.END_TURN, rogue));
        apply(Command.move(target, List.of(entry)));
        var moving = battle.activeFlow();
        var window = moving.windows().getLast();
        apply(Command.releaseReady(rogue, ready, moving.flowKey(), moving.leafFrameKey(), window.windowKey(),
                window.opportunities().getFirst().opportunityKey()), 15);

        var sneak = battle.activeFlow();
        assertEquals(SneakAttackStatus.PENDING, currentAttack().sneakAttack().status());
        assertEquals(ally, currentAttack().sneakAttack().nearbyEnemyId());
        var damage = apply(Command.sneakAttack(Kind.USE_SNEAK_ATTACK, rogue, sneak.flowKey(), sneak.leafFrameKey()), 2, 4);
        assertTrue(damage.healthChanges().isEmpty());
        assertEquals(List.of(new Roll("DAMAGE", rogue, 8, 2), new Roll("SNEAK_ATTACK_DAMAGE", rogue, 6, 4)),
                damage.rolls());
        assertEquals(KnockoutDisposition.PENDING, currentAttack().knockout().disposition());
        assertFalse(battle.activeFlow().readyReleases().getLast().completed());

        var knockedOut = apply(choice(Kind.KNOCK_OUT, rogue), 2);
        assertEquals(List.of(new Roll(Schema2KnockoutRules.RECOVERY_ROLL, target, 4, 2)), knockedOut.rolls());
        assertEquals(List.of(2), currentAttack().damageDice());
        assertEquals(List.of(4), currentAttack().sneakAttack().damageDice());
        assertTrue(knockedOut.healthChanges().getFirst().after().health().stable());
        var resumed = battle.activeFlow();
        assertTrue(resumed.readyReleases().getLast().completed());
        apply(Command.continuation(target, resumed.flowKey(), resumed.leafFrameKey(), window.windowKey()));
        assertNull(battle.activeFlow());
        Schema2CombatHistory.validate(new Schema2CombatHistory.History(battle, historyMembers(), events));
    }

    private static CampaignRuleContext productionCatalog() {
        var directory = Path.of("src/main/resources/storage/rules");
        try {
            var artifacts = new ArrayList<ProductionRuleArtifact>();
            for (String file : List.of("srd51-runtime.zip", "srd51-characters.zip", "srd51-magic.zip", "dm-runtime-house-rules.zip"))
                artifacts.add(ProductionRuleArtifact.read(Files.readAllBytes(directory.resolve(file))));
            return CampaignRuleSupport.validate(ProductionSchema2Projection.compose(artifacts));
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private UUID character(String kind) {
        UUID id = UUID.randomUUID();
        var initial = catalog.initialPlan(campaign, id, Schema2PreparationIdentity.random(), kind, "acolyte");
        var state = new Schema2CharacterProgressionRules().initial(catalog.projection(), initial, UUID.randomUUID(),
                catalog.initialAbilities(kind), catalog.initialChoices(kind));
        roster.put(id, new Context(catalog.projection(), initial, state));
        return id;
    }

    private UUID hold(UUID actor, String itemKey) {
        var context = roster.get(actor);
        var items = new Schema2CharacterEquipmentRules();
        var id = UUID.randomUUID();
        var rule = catalog.rule("equipment.item", itemKey);
        var carried = items.apply(catalog.projection(), context.character(), equipment("ITEM_ACQUIRED", id, rule, "CARRIED"), id);
        var held = items.apply(catalog.projection(), carried, equipment("ITEM_EQUIPPED", id, null, "MAIN_HAND"), UUID.randomUUID());
        roster.put(actor, context.after(held, 0));
        return id;
    }

    private void lowerHealth(UUID actor, int hitPoints, int temporary) {
        var context = roster.get(actor);
        var health = new HealthState(temporary, 0, 0, false, false, null);
        roster.put(actor, context.after(Schema2CombatTestFixture.withHealth(context.character(), hitPoints, health), 0));
    }

    private void startTwoCharacters(UUID attacker, UUID target) {
        apply(Command.start(List.of(new Deployment(attacker, new Position(0, 0), 0),
                new Deployment(target, new Position(1, 0), 1)), List.of(attacker, target)), 20, 10);
    }

    private AttackAttempt currentAttack() {
        return battle.flows().getLast().attacks().getLast();
    }

    private Combatant actor(UUID id) {
        return Schema2CombatRules.combatant(battle, id);
    }

    private Command choice(Kind kind, UUID actor) {
        var flow = battle.activeFlow();
        return Command.knockout(kind, actor, flow.flowKey(), flow.leafFrameKey());
    }

    private void reject(Command command, String expected) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> rules.preflight(UUID.randomUUID(), combat, campaign, roster, battle, command));
        assertEquals(expected, error.getMessage());
    }

    private List<Schema2CombatHistory.Member> historyMembers() {
        return roster.values().stream().map(Context::character).map(state -> new Schema2CombatHistory.Member(
                state.characterId(), state.identity(), state.preparationOperationId()))
                .sorted(Comparator.comparing(Schema2CombatHistory.Member::characterId, Schema2CombatHistory.UUID_ORDER)).toList();
    }

    private Resolution apply(Command command, int... dice) {
        UUID operation = UUID.randomUUID();
        var prepared = rules.preflight(operation, combat, campaign, roster, battle, command);
        var cursor = new AtomicInteger();
        var result = rules.resolve(prepared, sides -> {
            assertTrue(cursor.get() < dice.length, "Unexpected d" + sides);
            return dice[cursor.getAndIncrement()];
        });
        assertEquals(dice.length, cursor.get());
        rules.verify(operation, combat, campaign, roster, battle, command, result);
        if (roster.size() >= 2) {
            var members = historyMembers();
            var versions = new LinkedHashMap<UUID, Long>();
            members.forEach(member -> versions.put(member.characterId(), roster.get(member.characterId()).character().version()));
            var request = new Schema2CombatRequest(operation, combat, campaign, Schema2RulesBinding.from(catalog.projection()),
                    members, battle == null ? -1 : battle.version(), versions, command);
            var children = new ArrayList<UUID>();
            for (int index = 0; index < result.healthChanges().size() + result.ammunitionUses().size(); index++)
                children.add(UUID.randomUUID());
            events.add(new Schema2CombatHistory.Event(operation, request.digest(), command, versions.entrySet().stream()
                    .map(entry -> new Schema2CombatHistory.Dependency(entry.getKey(), entry.getValue())).toList(), children, battle, result));
        }
        for (var change : result.healthChanges())
            roster.computeIfPresent(change.characterId(), (id, context) -> context.after(change.after(), change.seconds()));
        battle = result.after();
        return result;
    }
}
