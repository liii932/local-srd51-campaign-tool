package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.MonsterCreatureType;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2FeatureSupport.ChannelDivinity;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.dndtool.service.Schema2CombatState.*;

/** One ordinary action and one shared class resource fund either Life cleric feature. */
public final class Schema2ChannelDivinityRules {
    public static final int MAX_HEALING_POOL = 10;
    private static final int RANGE_FEET = 30;

    private Schema2ChannelDivinityRules() { }

    record Plan(Battle battle, List<HealthChange> changes, Schema2TurnUndeadRules.Plan turnUndead) {
        Plan { changes = List.copyOf(changes); }
    }

    static boolean handles(Kind kind) {
        return kind == Kind.PRESERVE_LIFE || kind == Kind.TURN_UNDEAD;
    }

    static boolean validCommand(Command command) {
        if (command.actorId() == null) return false;
        return switch (command.kind()) {
            case PRESERVE_LIFE -> command.equals(Command.preserveLife(command.actorId(), command.healingAllocations()));
            case TURN_UNDEAD -> command.equals(Command.action(Kind.TURN_UNDEAD, command.actorId()));
            default -> false;
        };
    }

    static UUID reference(UUID operation) {
        return Schema2CombatRules.key(operation, "channel-divinity");
    }

    private static ChannelDivinity available(Map<UUID, Context> roster, Battle battle, UUID actor) {
        if (battle == null || battle.status() != Status.ACTIVE || battle.activeFlow() != null
                || !battle.activeActor().equals(actor) || battle.surprised(actor)
                || !Schema2CombatRules.combatant(battle, actor).actionAvailable()) return null;
        Context source = roster.get(actor);
        if (source == null || source.character().hitPoints() == 0 || source.character().health().dead()) return null;
        ChannelDivinity feature = Schema2FeatureSupport.channelDivinity(source.material(), source.character());
        if (feature == null || !feature.holdsHolySymbol(source.character())) return null;
        return source.character().resources().stream().anyMatch(resource ->
                resource.identity().equals(feature.resource()) && resource.current() > 0) ? feature : null;
    }

    public static Map<UUID, Integer> preserveLifeTargets(Map<UUID, Context> roster, Battle battle, UUID actor) {
        ChannelDivinity feature = available(roster, battle, actor);
        return feature == null ? Map.of() : capacities(roster, battle, actor, feature.healingPool());
    }

    private static Map<UUID, Integer> capacities(Map<UUID, Context> roster, Battle battle, UUID actor, int pool) {
        var origin = Schema2CombatRules.combatant(battle, actor).position();
        Map<UUID, Integer> targets = new LinkedHashMap<>();
        for (Combatant subject : battle.combatParticipants()) {
            if (origin.distanceFeet(subject.position()) > RANGE_FEET) continue;
            UUID id = subject.characterId();
            Context character = roster.get(id);
            long missing;
            if (character != null) {
                var card = character.character();
                if (card.health().dead()) continue;
                missing = card.maximumHitPoints() / 2 - card.hitPoints();
            } else {
                var monster = Schema2MonsterRules.instance(battle, id);
                var block = Schema2MonsterRules.definition(roster, monster.monster()).statBlock();
                if (monster.dead() || block.creatureType() == MonsterCreatureType.UNDEAD
                        || block.creatureType() == MonsterCreatureType.CONSTRUCT) continue;
                missing = block.hitPoints() / 2 - monster.hitPoints();
            }
            if (missing > 0) targets.put(id, (int) Math.min(pool, missing));
        }
        return Map.copyOf(targets);
    }

    static Plan prepare(UUID operation, Map<UUID, Context> roster, Battle before,
            Command command, Set<UUID> knownPositions) {
        UUID actor = command.actorId();
        ChannelDivinity feature = available(roster, before, actor);
        if (feature == null) throw invalid("S2_CHANNEL_DIVINITY_UNAVAILABLE");
        var caster = roster.get(actor);
        var allocations = command.healingAllocations();
        Schema2TurnUndeadRules.Plan turn = null;
        if (command.kind() == Kind.PRESERVE_LIFE) {
            var limits = capacities(roster, before, actor, feature.healingPool());
            int total = 0;
            for (var allocation : allocations) {
                total += allocation.amount();
                if (!Schema2CombatRules.positionKnown(knownPositions, allocation.targetId())
                        || allocation.amount() > limits.getOrDefault(allocation.targetId(), 0)
                        || total > feature.healingPool()) throw invalid("S2_PRESERVE_LIFE_ALLOCATION");
            }
        } else turn = Schema2TurnUndeadRules.prepare(roster, before, actor, feature.saveDc());

        var paid = new Schema2CharacterProgressionRules().spend(caster.material(), caster.character(), feature.resource(), 1);
        UUID frame = reference(operation);
        var changes = new ArrayList<HealthChange>();
        changes.add(new HealthChange(actor, caster.character(), paid, frame, 0, false, null, false,
                false, 0, feature.resource(), 1, false));
        Battle battle = Schema2CombatRules.replaceActor(before, Schema2CombatRules.combatant(before, actor).spendAction());
        var health = new Schema2CharacterHealthRules();
        for (var allocation : allocations) {
            UUID target = allocation.targetId();
            Context character = roster.get(target);
            if (character == null) {
                var monster = Schema2MonsterRules.instance(battle, target);
                battle = Schema2MonsterRules.replace(battle, monster.withHitPoints(monster.hitPoints() + allocation.amount()));
            } else {
                var prior = target.equals(actor) ? paid : character.character();
                var healed = health.applyHealing(prior, allocation.amount());
                changes.add(new HealthChange(target, prior, healed.state(), frame, allocation.amount(), false,
                        healed.result(), false, false, 0, null, 0, true));
            }
        }
        return new Plan(battle, changes, turn);
    }
}
