package com.dndtool.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.dndtool.service.Schema2CombatState.*;

/** A scene's authored exit and the paid movement evidence for leaving through it. */
final class Schema2CombatHandoffRules {
    private Schema2CombatHandoffRules() { }

    static boolean handles(Kind kind) {
        return kind == Kind.SET_SCENE_EXIT || kind == Kind.WITHDRAW || kind == Kind.CONFIRM_CEASEFIRE;
    }

    static boolean validCommand(Command command) {
        return switch (command.kind()) {
            case SET_SCENE_EXIT -> command.path().size() == 1
                    && command.equals(Command.setSceneExit(command.path().getFirst()));
            case WITHDRAW -> command.actorId() != null && command.equals(Command.action(Kind.WITHDRAW, command.actorId()));
            case CONFIRM_CEASEFIRE -> command.equals(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            default -> false;
        };
    }

    static void prepareExit(Battle before, Position exit, Schema2CombatRules.SceneGrid grid) {
        if (!grid.contains(exit)) throw invalid("S2_COMBAT_EXIT_CELL");
        if (exit.equals(before.handoff().exit())) throw invalid("S2_COMBAT_EXIT_UNCHANGED");
    }

    static boolean validState(Battle battle) {
        HandoffState handoff = battle.handoff();
        if (handoff == null || handoff.arrivals().size() > 1
                || handoff.exit() == null && (!handoff.arrivals().isEmpty() || !handoff.withdrawals().isEmpty())
                || handoff.withdrawals().size() > Schema2CombatHistory.MAX_EVENTS)
            return false;
        Set<UUID> operations = new HashSet<>();
        for (Withdrawal withdrawal : handoff.withdrawals()) {
            if (withdrawal.actorId() == null || withdrawal.position() == null || withdrawal.operationId() == null
                    || withdrawal.initiative() == null || withdrawal.turnNumber() < 1
                    || withdrawal.turnNumber() > battle.turnNumber() || withdrawal.side() < 0 || withdrawal.side() >= 16
                    || !withdrawal.actorId().equals(withdrawal.initiative().characterId())
                    || !operations.add(withdrawal.operationId())
                    || withdrawal.monster() != null && !withdrawal.actorId().equals(withdrawal.monster().monsterId()))
                return false;
        }
        return true;
    }

    static Withdrawal previousWithdrawal(Battle battle, UUID actorId) {
        for (Withdrawal withdrawal : battle.handoff().withdrawals().reversed())
            if (withdrawal.actorId().equals(actorId)) return withdrawal;
        return null;
    }

    static long rosterSizeAtTurn(Battle battle, long turnNumber) {
        return battle.initiative().size() + battle.handoff().withdrawals().stream()
                .filter(withdrawal -> withdrawal.turnNumber() >= turnNumber).count();
    }

    static boolean canHaveEmptyInitiative(Battle battle) {
        return battle.activeOrdinal() == 0 && (battle.status() != Status.ACTIVE
                || battle.combatParticipants().isEmpty() && !battle.handoff().withdrawals().isEmpty());
    }

    static boolean prepareWithdraw(Battle battle, Map<UUID, Schema2CombatRules.Context> roster, UUID actorId) {
        Combatant actor = Schema2CombatRules.combatant(battle, actorId);
        if (!actorId.equals(battle.activeActor())) throw invalid("S2_COMBAT_NOT_CURRENT_TURN");
        if (!Schema2MonsterRules.living(roster, battle, actorId)) throw invalid("S2_COMBAT_ACTOR_INACTIVE");
        if (!actor.position().equals(battle.handoff().exit()) || !battle.handoff().arrivals().contains(actorId)
                || battle.flows().stream().noneMatch(flow -> flow.movements().stream().anyMatch(movement ->
                    flow.rootFrameKey().equals(movement.movementKey()) && arrived(movement, actorId, actor.position()))))
            throw invalid("S2_COMBAT_EXIT_NOT_REACHED");
        if (battle.meleeControl().grapples().stream().anyMatch(relation -> relation.active()
                && (actorId.equals(relation.grapplerId()) || actorId.equals(relation.targetId()))))
            throw invalid("S2_COMBAT_GRAPPLE_PENDING");
        var character = roster.get(actorId);
        if (character != null && (actor.prone() || character.character().equipment().stream()
                    .anyMatch(item -> battle.combatId().equals(item.groundCombatId())))
                || battle.ongoingEffects().stream().anyMatch(effect -> effect.status() == EffectStatus.ACTIVE
                && (actorId.equals(effect.casterId()) || effect.targets().contains(actorId)))
                || battle.monsterRests().stream().anyMatch(rest -> actorId.equals(rest.monsterId())
                        && rest.status() == MonsterRestStatus.ACTIVE)
                || !Schema2TurnUndeadRules.departuresSafe(battle, battle.combatants().stream()
                        .map(Combatant::characterId).filter(id -> !actorId.equals(id)).collect(java.util.stream.Collectors.toSet())))
            throw invalid("S2_SCENE_OBLIGATIONS_PENDING");
        return battle.initiative().size() > 1 && battle.activeOrdinal() == battle.initiative().size() - 1;
    }

    static Battle withdraw(Battle before, UUID actorId, UUID operation, List<CombatFact> facts) {
        var actors = before.combatants().stream().filter(actor -> !actorId.equals(actor.characterId())).toList();
        var monsters = before.monsters().stream().filter(monster -> !actorId.equals(monster.monsterId())).toList();
        var initiative = withoutInitiative(before, actorId);
        var ready = new ArrayList<ReadyPreparation>();
        var removedReady = new HashSet<UUID>();
        for (ReadyPreparation preparation : before.readyPreparations()) {
            var input = preparation.input();
            boolean refersToDepartingCreature = actorId.equals(preparation.actorId())
                    || actorId.equals(input.trigger().subjectId()) || actorId.equals(input.targetId())
                    || input.spell() != null && input.spell().targets().contains(actorId);
            if (refersToDepartingCreature && preparation.status() == ReadyStatus.ARMED) {
                preparation = new ReadyPreparation(preparation.readyKey(), preparation.actorId(),
                        preparation.declaredTurnNumber(), preparation.expiresAtTurnNumber(), input, ReadyStatus.LOST,
                        preparation.heldCastFrameKey(), "CREATURE_WITHDRAWN");
                removedReady.add(preparation.readyKey());
                facts.add(new CombatFact("READY_LOST", preparation.actorId(), preparation.readyKey(), "CREATURE_WITHDRAWN"));
            }
            ready.add(preparation);
        }
        List<ConcentrationHolder> holders = new ArrayList<>();
        for (ConcentrationHolder holder : before.concentrationHolders()) {
            if (holder.kind() == ConcentrationKind.READY_SPELL && removedReady.contains(holder.sourceKey())) {
                facts.add(new CombatFact("CONCENTRATION_ENDED", holder.actorId(), holder.sourceKey(), "CREATURE_WITHDRAWN"));
            } else {
                holders.add(holder);
            }
        }
        var shields = before.shields().stream().map(shield -> {
            if (!actorId.equals(shield.actorId()) || shield.status() != EffectStatus.ACTIVE) return shield;
            facts.add(new CombatFact("SHIELD_ENDED", actorId, shield.effectKey(), "CREATURE_WITHDRAWN"));
            return new ShieldEffect(shield.effectKey(), shield.castFrameKey(), shield.actorId(), shield.startedTurnNumber(),
                    shield.expiresAtTurnNumber(), EffectStatus.ENDED, "CREATURE_WITHDRAWN");
        }).toList();
        var handoff = withWithdrawal(before, actorId, operation);
        int ordinal = before.activeOrdinal() < initiative.size() ? before.activeOrdinal() : 0;
        Battle after = new Battle(before.combatId(), before.campaignId(), before.combatRule(), before.status(), before.round(),
                before.turnNumber(), ordinal, before.version(), actors, initiative, before.flows(), before.ongoingEffects(),
                ready, before.triggerFacts(), shields, holders, before.environmentZones(), before.suppressionCauses(), monsters,
                before.saveDamageBatches(), before.monsterRests(), before.meleeControl(), before.observation(), handoff);
        facts.add(new CombatFact("CREATURE_WITHDRAWN", actorId, before.combatId(), null));
        return Schema2ObservationRules.refresh(before, after);
    }

    static List<Initiative> withoutInitiative(Battle before, UUID actorId) {
        List<Initiative> result = new ArrayList<>();
        for (Initiative entry : before.initiative()) if (!actorId.equals(entry.characterId()))
            result.add(new Initiative(entry.characterId(), entry.d20(), entry.dexterityModifier(), entry.total(),
                    result.size(), entry.surprised(), entry.rollSource()));
        return List.copyOf(result);
    }

    private static HandoffState withWithdrawal(Battle before, UUID actorId, UUID operation) {
        Combatant actor = Schema2CombatRules.combatant(before, actorId);
        MonsterInstance monster = before.monsters().stream().filter(value -> actorId.equals(value.monsterId())).findFirst().orElse(null);
        var withdrawals = new ArrayList<>(before.handoff().withdrawals());
        withdrawals.add(new Withdrawal(actorId, actor.position(), operation, before.turnNumber(), before.initiative().get(before.activeOrdinal()),
                actor.side(), monster));
        return new HandoffState(before.handoff().exit(), List.of(), withdrawals);
    }

    static HandoffState transition(Battle before, Battle after, Command command, UUID operation) {
        if (before == null) return HandoffState.EMPTY;
        HandoffState handoff = before.handoff();
        if (command.kind() == Kind.SET_SCENE_EXIT)
            return new HandoffState(command.path().getFirst(), List.of(), handoff.withdrawals());
        if (command.kind() == Kind.WITHDRAW) return withWithdrawal(before, command.actorId(), operation);
        if (handoff.exit() == null) return handoff;
        if (after.status() != Status.ACTIVE || before.status() != Status.ACTIVE)
            return new HandoffState(handoff.exit(), List.of(), handoff.withdrawals());

        // A root MOVE can pause before paying a step or after entering its destination.
        // Only the cursor of that paid root movement, never a push, drag target or readied move,
        // qualifies the creature occupying the designated exit.
        Flow previous = before.activeFlow();
        Flow latest = after.flows().isEmpty() ? null : after.flows().getLast();
        Movement movement = null;
        if (latest != null && (command.kind() == Kind.MOVE || previous != null && previous.flowKey().equals(latest.flowKey())))
            movement = latest.movements().stream().filter(value -> latest.rootFrameKey().equals(value.movementKey()))
                    .findFirst().orElse(null);
        List<UUID> arrivals = List.of();
        for (Combatant actor : after.combatants()) {
            UUID id = actor.characterId();
            if (handoff.exit().equals(actor.position())
                    && (handoff.arrivals().contains(id) || arrived(movement, id, handoff.exit()))) {
                arrivals = List.of(id);
                break;
            }
        }
        return new HandoffState(handoff.exit(), arrivals, handoff.withdrawals());
    }

    private static boolean arrived(Movement movement, UUID actorId, Position cell) {
        return movement != null && !movement.readied() && actorId.equals(movement.actorId())
                && movement.cursor() > 0 && movement.cursor() <= movement.path().size()
                && movement.spent() == 5 * movement.cursor()
                && cell.equals(movement.path().get(movement.cursor() - 1));
    }

    static Battle withHandoff(Battle battle, HandoffState handoff) {
        if (Objects.equals(battle.handoff(), handoff)) return battle;
        return new Battle(battle.combatId(), battle.campaignId(), battle.combatRule(), battle.status(), battle.round(),
                battle.turnNumber(), battle.activeOrdinal(), battle.version(), battle.combatants(), battle.initiative(),
                battle.flows(), battle.ongoingEffects(), battle.readyPreparations(), battle.triggerFacts(), battle.shields(),
                battle.concentrationHolders(), battle.environmentZones(), battle.suppressionCauses(), battle.monsters(),
                battle.saveDamageBatches(), battle.monsterRests(), battle.meleeControl(), battle.observation(), handoff);
    }
}
