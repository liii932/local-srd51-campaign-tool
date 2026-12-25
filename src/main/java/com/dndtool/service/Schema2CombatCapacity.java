package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.VitalEffectKind;
import com.dndtool.service.Schema2CharacterRuntime.History;
import com.dndtool.service.Schema2CharacterRuntime.State;
import java.util.*;

import static com.dndtool.service.Schema2CombatState.*;
import static com.dndtool.service.Schema2CombatTimeRules.seconds;

/**
 * Reserves scene events, time and character facts needed to finish accepted actions.
 * File size and campaign-wide limits belong to the storage submission, not these rules.
 */
final class Schema2CombatCapacity {
    private final Schema2CombatRules combatRules;
    private final Schema2CharacterHealthRules health;

    Schema2CombatCapacity(Schema2CombatRules combatRules, Schema2CharacterHealthRules health) {
        this.combatRules = combatRules;
        this.health = health;
    }

    /** A finished placement or an unobstructed departure can use the actual event size. */
    boolean reservePlacement(Schema2CombatHistory.History previous, Battle scene,
            Map<UUID, Schema2CombatRules.Context> contexts, Map<UUID, History> histories, long sceneSecond) {
        if (scene.status() == Status.ENDED) return true;
        try {
            int recovery = reserveStationaryRecovery(scene, contexts, histories, sceneSecond);
            if (recovery == 0 && freeToDepart(scene)) return true;
            Battle before = previous == null ? null : previous.current();
            long prior = before == null ? 0 : Schema2ObservationRules.factCount(before.observation());
            long growth = Schema2ObservationRules.factCount(scene.observation()) - prior;
            int closeEvents = recovery + (scene.combatants().isEmpty() ? 1 : 2);
            Schema2CombatHistory.checkReservedCapacity(previous, before, closeEvents,
                    scene.combatants().size(), 0, Math.max(0, growth));
            return false;
        } catch (Schema2RuntimeFactsException | IllegalArgumentException exhausted) {
            throw new IllegalArgumentException("S2_COMBAT_CAPACITY", exhausted);
        }
    }

    private record GroundRecovery(int pickups, int preparations, int returnMoves) {
        int totalEvents() { return pickups + preparations + returnMoves; }
    }

    int reserveStationaryRecovery(Battle battle, Map<UUID, Schema2CombatRules.Context> contexts,
            Map<UUID, History> histories, long sceneSecond) {
        Map<UUID, GroundRecovery> plans = new LinkedHashMap<>();
        for (Combatant occupant : battle.combatants()) {
            UUID id = occupant.characterId();
            var context = contexts.get(id);
            if (context != null) plans.put(id, groundRecovery(battle, context, null, 0, null, false));
        }
        int events = plans.values().stream().mapToInt(GroundRecovery::totalEvents).sum();
        int rests = activeMonsterRests(battle);
        if (events == 0 && rests == 0) return 0;
        int returns = plans.values().stream().mapToInt(GroundRecovery::returnMoves).sum();
        int preparations = plans.values().stream().mapToInt(GroundRecovery::preparations).sum();
        if (returns > 0) {
            var occupants = plans.keySet().stream().map(contexts::get).toList();
            requireGroundReturnTime(occupants, sceneSecond, 6 * returns);
        }
        for (var entry : plans.entrySet()) {
            int clocks = returns + preparations + rests;
            int pickups = entry.getValue().pickups();
            if (clocks + pickups > 0)
                Schema2CharacterRuntime.checkCombatCapacity(histories.get(entry.getKey()), clocks, pickups, 0);
        }
        return events + rests;
    }

    private static int activeMonsterRests(Battle battle) {
        return battle == null ? 0 : (int) battle.monsterRests().stream()
                .filter(rest -> rest.status() == MonsterRestStatus.ACTIVE).count();
    }

    private static void requireGroundReturnTime(Collection<Schema2CombatRules.Context> contexts, long sceneSecond, int elapsed) {
        Schema2ExplorationRules.requireSceneTime(sceneSecond, elapsed);
        for (var context : contexts) Schema2ExplorationRules.requireSceneTime(seconds(context.character()), elapsed);
    }

    private GroundRecovery groundRecovery(Battle battle, Schema2CombatRules.Context context, Schema2CombatState.Command command,
            int elapsed, UUID healed, boolean mayDrop) {
        State owner = context.character();
        if (owner.health().dead()) return new GroundRecovery(0, 0, 0);
        int pickups = (int) owner.equipment().stream()
                .filter(item -> battle.combatId().equals(item.groundCombatId())
                        || mayDrop && Set.of("MAIN_HAND", "OFF_HAND", "BOTH_HANDS").contains(item.location())).count();
        UUID id = owner.characterId();
        boolean recovered = id.equals(healed) || recoversWithin(owner, elapsed);
        Combatant actor = Schema2CombatRules.combatant(battle, id);
        boolean prone = actor.prone();
        if (command != null && id.equals(command.actorId()) && command.kind() == Kind.STAND_UP) prone = false;
        if (command != null && (id.equals(command.actorId()) && command.kind() == Kind.DROP_PRONE
                || id.equals(command.targetId()) && command.kind() == Kind.SHOVE_PRONE)
                || battle.meleeControl().contests().stream().anyMatch(contest -> contest.kind() == Kind.SHOVE_PRONE
                        && contest.outcome() == null && id.equals(contest.targetId()))) prone = true;
        boolean needsStanding = mayDrop || prone;
        if (!needsStanding && pickups == 0) return new GroundRecovery(0, 0, 0);
        boolean needsCare = mayDrop || owner.hitPoints() == 0 && !recovered;
        UUID mover = command != null && command.kind() == Kind.EXPLORATION_MOVE ? command.actorId() : null;
        Position destination = mover == null ? null : command.path().getLast();
        return new GroundRecovery(pickups, (needsCare ? 1 : 0) + (needsStanding ? 1 : 0),
                groundReturnMoves(battle, context, mover, destination));
    }

    private static boolean recoversWithin(State owner, int elapsed) {
        return owner.health().stable() && seconds(owner) + elapsed
                >= owner.health().stableRecoveryMinute() * 60L + owner.health().stableRecoverySecond();
    }

    private int groundReturnMoves(Battle battle, Schema2CombatRules.Context context, UUID mover, Position destination) {
        var cells = context.character().equipment().stream()
                .filter(item -> battle.combatId().equals(item.groundCombatId()))
                .map(item -> new Position(item.groundX(), item.groundY())).distinct().toList();
        if (cells.isEmpty()) return 0;
        UUID owner = context.character().characterId();
        Position from = owner.equals(mover) ? destination : Schema2CombatRules.combatant(battle, owner).position();
        Set<Position> occupied = new HashSet<>();
        for (Combatant other : battle.combatants()) {
            UUID id = other.characterId();
            if (!owner.equals(id)) occupied.add(id.equals(mover) ? destination : other.position());
        }
        int stepsPerMove = Math.max(1, Math.min(Schema2CombatRules.MAX_PATH, combatRules.speed(context) / 5));
        int moves = 0;
        for (Position cell : cells) {
            if (occupied.remove(cell)) moves++;
            int steps = Schema2ExplorationRules.groundReturnSteps(context.sceneGrid(), from, cell, occupied);
            moves += (steps + stepsPerMove - 1) / stepsPerMove;
            from = cell;
        }
        return moves;
    }

    private static Set<UUID> possibleDropOwners(Battle battle, Schema2CombatState.Command command,
            Map<UUID, Schema2CombatRules.Context> contexts, VitalEffectKind healthKind) {
        Set<UUID> owners = new HashSet<>();
        switch (command.kind()) {
            case ATTACK, MONSTER_ATTACK -> owners.add(command.targetId());
            case EXPLORATION_HEALTH -> {
                if (healthKind == VitalEffectKind.DAMAGE) owners.add(command.targetId());
            }
            case DECLARE_OPPORTUNITY_ATTACK -> {
                var window = battle.activeFlow().windows().stream()
                        .filter(candidate -> candidate.windowKey().equals(command.windowKey())).findFirst().orElseThrow();
                owners.add(window.trigger().subjectId());
            }
            case RELEASE_READY -> {
                var ready = battle.readyPreparations().stream()
                        .filter(preparation -> preparation.readyKey().equals(command.readyKey())).findFirst().orElseThrow();
                switch (ready.input().responseKind()) {
                    case ATTACK -> owners.add(ready.input().targetId());
                    case SPELL -> {
                        var cast = Schema2SpellRules.findCast(battle, ready.heldCastFrameKey());
                        owners.addAll(spellDamageTargets(contexts, battle, cast.actorId(), cast.slotLevel(),
                                cast.coneDirection(), cast.targets()));
                    }
                    case MOVE -> { }
                }
            }
            case MONSTER_BREATH -> Schema2SaveDamageRules.targets(contexts, battle, command.actorId(),
                    command.breathInput().direction(), battle.version()).targets().forEach(target -> owners.add(target.creatureId()));
            case CAST -> {
                var cast = command.castInput();
                owners.addAll(spellDamageTargets(contexts, battle, command.actorId(), cast.slotLevel(),
                        cast.coneDirection(), cast.targets()));
            }
            default -> { }
        }
        if (battle != null && battle.activeFlow() != null) {
            for (var attack : battle.activeFlow().attacks())
                if (attack.status() != AttackStatus.RESOLVED) owners.add(attack.targetId());
            for (var cast : battle.activeFlow().casts()) {
                if (cast.status() != CastStatus.PENDING) continue;
                owners.addAll(spellDamageTargets(contexts, battle, cast.actorId(), cast.slotLevel(),
                        cast.coneDirection(), cast.targets()));
            }
            for (var batch : battle.saveDamageBatches())
                if (batch.status() == BatchStatus.ROLLED)
                    batch.targetProof().targets().forEach(target -> owners.add(target.creatureId()));
        }
        return owners;
    }

    private static List<UUID> spellDamageTargets(Map<UUID, Schema2CombatRules.Context> contexts, Battle battle,
            UUID caster, int slotLevel, Integer coneDirection, List<UUID> targets) {
        if (coneDirection != null)
            return Schema2SaveDamageRules.targets(contexts, battle, caster, coneDirection, battle.version()).targets()
                    .stream().map(CreatureRef::creatureId).toList();
        // The supported non-area damage spells are cantrips. Bless and Cure Wounds do not drop equipment.
        return slotLevel == 0 ? targets : List.of();
    }

    private static boolean freeToDepart(Battle scene) {
        return scene.status() == Status.EXPLORATION && scene.activeFlow() == null
                && scene.concentrationHolders().isEmpty() && activeMonsterRests(scene) == 0
                && scene.environmentZones().stream().noneMatch(zone -> zone.endedOperationId() == null)
                && scene.ongoingEffects().stream().noneMatch(effect -> effect.status() == EffectStatus.ACTIVE)
                && scene.shields().stream().noneMatch(shield -> shield.status() == EffectStatus.ACTIVE)
                && scene.readyPreparations().stream().noneMatch(r -> r.status() == ReadyStatus.ARMED || r.status() == ReadyStatus.PREPARING)
                && scene.meleeControl().grapples().stream().noneMatch(GrappleRelation::active)
                && scene.monsters().stream().noneMatch(m -> m.turned() != null);
    }

    private static int closingEvents(Battle before, Command command, int remainingRests,
            boolean needsCeasefire, int characters) {
        int events = before.combatants().isEmpty() ? 1 : 2;
        if (command.kind() == Kind.TURN_UNDEAD || before.monsters().stream().anyMatch(m -> m.turned() != null)) events++;
        if (needsCeasefire) events++;
        events += remainingRests;
        events += (int) before.concentrationHolders().stream().map(ConcentrationHolder::actorId).distinct().count();
        events += (int) before.environmentZones().stream().filter(z -> z.endedOperationId() == null).count();
        events += (int) before.meleeControl().grapples().stream().filter(GrappleRelation::active).count();
        if (command.kind() == Kind.RELEASE_GRAPPLE) events--;
        if (command.kind() == Kind.GRAPPLE || before.meleeControl().contests().stream()
                .anyMatch(contest -> contest.kind() == Kind.GRAPPLE && contest.outcome() == null)) events++;
        if (before.shields().stream().anyMatch(e -> e.status() == EffectStatus.ACTIVE)
                || before.readyPreparations().stream().anyMatch(r -> r.status() == ReadyStatus.ARMED
                    || r.status() == ReadyStatus.PREPARING)) events += characters;
        if (Set.of(Kind.CAST, Kind.READY_SPELL, Kind.CREATE_ENVIRONMENT_ZONE, Kind.BEGIN_MONSTER_REST)
                .contains(command.kind())) events++;
        if (Set.of(Kind.READY_ATTACK, Kind.READY_MOVE, Kind.READY_SPELL, Kind.DECLARE_SHIELD)
                .contains(command.kind())) events += characters;
        return events;
    }

    private static int remainingPath(Battle before, Command command) {
        if (command.kind() == Kind.MOVE) return command.path().size();
        if (before.activeFlow() == null) return 0;
        return before.activeFlow().movements().stream().filter(m -> m.status() == MovementStatus.PENDING)
                .mapToInt(m -> m.path().size() - m.cursor()).sum();
    }

    // Only roll-free commands with no pending work can measure the actual event after resolution.
    boolean reserveAction(Schema2CombatHistory.History previous, Schema2CombatRules.Prepared prepared,
            Map<UUID, History> histories, Map<UUID, Schema2CombatRules.Context> contexts, Set<UUID> healthTargets) {
        try {
            Battle before = prepared.before();
            var command = prepared.command();
            int suffix = prepared.requiredSuffixEvents();
            boolean completingMonsterRest = command.kind() == Kind.COMPLETE_MONSTER_REST;
            int remainingRests = activeMonsterRests(before) - (completingMonsterRest ? 1 : 0);
            boolean needsCeasefire = !Schema2CombatRules.endCombat(command.kind())
                    && (before.status() == Status.ACTIVE || command.kind() == Kind.REENTER_COMBAT);
            int closeEvents = closingEvents(before, command, remainingRests, needsCeasefire, histories.size());
            int remaining = remainingPath(before, command);
            Map<UUID, GroundRecovery> recovery = new HashMap<>();
            UUID healed = null;
            int elapsed = prepared.plannedSeconds();
            VitalEffectKind healthKind = null;
            if (command.kind() == Kind.EXPLORATION_HEALTH) {
                var direct = prepared.explorationHealth();
                healthKind = direct.effectKind();
                if (healthKind == VitalEffectKind.HEALING && health.resolve(direct,
                        Collections.nCopies(direct.diceCount(), 1), null, null).state().hitPoints() > 0)
                    healed = command.targetId();
            }
            var potential = possibleDropOwners(before, command, contexts, healthKind);
            for (var entry : contexts.entrySet()) {
                UUID id = entry.getKey();
                var context = entry.getValue();
                var plan = groundRecovery(before, context, command, elapsed, healed, potential.contains(id));
                recovery.put(id, plan);
            }
            closeEvents += recovery.values().stream().mapToInt(GroundRecovery::totalEvents).sum();
            // The current event accounts for the item it returns.
            if (command.kind() == Kind.RECOVER_DROPPED_ITEM) closeEvents--;
            boolean measureDeparture = suffix == 0 && closeEvents == (before.combatants().isEmpty() ? 1 : 2)
                    && switch (command.kind()) {
                        case EXPLORATION_MOVE, EXPLORATION_ADVANCE_TIME, SET_SCENE_EXIT -> freeToDepart(before);
                        default -> false;
                    };
            if (!measureDeparture)
                Schema2CombatHistory.checkReservedCapacity(previous, before, suffix + closeEvents, before.combatants().size(), remaining,
                        Schema2ObservationRules.potentialGrowth(before, command, remaining));
            // The mandatory path may pass all optional reactions. Already accepted attacks/casts
            // still need their damage/healing and root exploration-time children before returning.
            Map<UUID, Integer> required = new HashMap<>();
            int clocks = elapsed > 0 ? 1 : 0;
            if (before.activeFlow() != null) {
                for (var attack : before.activeFlow().attacks())
                    if (attack.status() != AttackStatus.RESOLVED) required.merge(attack.targetId(), 1, Integer::sum);
                for (var cast : before.activeFlow().casts())
                    if (cast.status() == CastStatus.PENDING)
                        for (UUID target : cast.targets()) required.merge(target, 1, Integer::sum);
                if (before.status() == Status.EXPLORATION) clocks++;
            }
            boolean turnChange = command.kind() == Kind.END_TURN || command.kind() == Kind.WITHDRAW;
            // The pending attack above already owns this damage. Choosing its outcome starts no new attack.
            boolean damageChoice = Schema2KnockoutRules.decision(command.kind()) || Schema2SneakAttackRules.decision(command.kind());
            if (turnChange && before.activeOrdinal() + 1 == before.initiative().size()
                    && (command.kind() != Kind.WITHDRAW || before.initiative().size() > 1)) clocks++;
            if (turnChange || command.kind() == Kind.REENTER_COMBAT) {
                // Only an incoming unstable character can produce a death save. Initiative
                // is unknown on re-entry, while a normal turn has an exact successor.
                UUID incoming = turnChange ? before.initiative().get(
                        (before.activeOrdinal() + 1) % before.initiative().size()).characterId() : null;
                for (UUID id : healthTargets) {
                    var owner = histories.get(id).current();
                    if ((incoming == null || incoming.equals(id)) && owner.hitPoints() == 0
                            && !owner.health().stable() && !owner.health().dead()) required.merge(id, 1, Integer::sum);
                }
            } else if (command.kind() == Kind.EXPLORATION_HEALTH) {
                required.merge(command.targetId(), 1, Integer::sum);
            } else if (!damageChoice && elapsed == 0 && !completingMonsterRest && command.kind() != Kind.BEGIN_MONSTER_REST
                    && command.kind() != Kind.CREATE_ENVIRONMENT_ZONE && command.kind() != Kind.END_ENVIRONMENT_ZONE) {
                for (UUID id : healthTargets) required.merge(id, 2, Integer::sum);
            }
            // Time and standing write one clock child for every rule character in the scene.
            int recoveryPreparations = recovery.values().stream().mapToInt(GroundRecovery::preparations).sum();
            int returnMoves = recovery.values().stream().mapToInt(GroundRecovery::returnMoves).sum();
            if (returnMoves > 0) {
                requireGroundReturnTime(contexts.values(), Schema2SceneRoster.second(contexts), elapsed + 6 * returnMoves);
            }
            // Reserve actual shared clocks and only the owner's pickups. The current pickup
            // already belongs to its plan. Leaving an exploration scene costs no clock.
            clocks += returnMoves + recoveryPreparations + (needsCeasefire ? 1 : 0)
                    + remainingRests + (command.kind() == Kind.BEGIN_MONSTER_REST ? 1 : 0);
            for (var entry : histories.entrySet()) {
                UUID id = entry.getKey();
                if (command.kind() == Kind.WITHDRAW && id.equals(command.actorId())) continue;
                int pickups = recovery.get(id).pickups();
                int variable = required.getOrDefault(id, 0);
                if (clocks + pickups + variable > 0)
                    Schema2CharacterRuntime.checkCombatCapacity(entry.getValue(), clocks, pickups, variable);
            }
            return measureDeparture;
        } catch (Schema2RuntimeFactsException | IllegalArgumentException exhausted) {
            throw new IllegalArgumentException("S2_COMBAT_CAPACITY", exhausted);
        }
    }
}
