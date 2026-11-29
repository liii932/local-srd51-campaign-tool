package com.dndtool.service;

import com.dndtool.service.Schema2CombatRules.Context;
import java.util.Map;
import java.util.UUID;

import static com.dndtool.service.Schema2CombatState.*;

/** The supported melee-damage outcome choice belongs to the attacking creature. */
final class Schema2KnockoutRules {
    static final String RECOVERY_ROLL = "KNOCKOUT_RECOVERY_D4";
    static final int RECOVERY_SECONDS_PER_HOUR = 3600;

    private Schema2KnockoutRules() { }

    static boolean decision(Kind kind) {
        return kind == Kind.KNOCK_OUT || kind == Kind.DECLINE_KNOCKOUT;
    }

    static boolean validCommand(Command command) {
        return command.actorId() != null && command.flowKey() != null && command.leafKey() != null
                && command.equals(Command.knockout(command.kind(), command.actorId(), command.flowKey(), command.leafKey()));
    }

    static boolean melee(AttackAttempt attack) {
        return attack.rangedAttack() == null && attack.spellAttack() == null;
    }

    static boolean possible(Map<UUID, Context> roster, Battle battle, UUID target, boolean melee) {
        if (!melee || battle.status() != Status.ACTIVE || !Schema2MonsterRules.living(roster, battle, target)
                || !Schema2CombatCharacterFacts.allowsMeleeKnockout(Schema2SceneRoster.material(roster))) return false;
        return roster.containsKey(target) || !Schema2MonsterRules.definition(roster,
                Schema2MonsterRules.instance(battle, target).monster()).statBlock().conditionImmunities().contains("unconscious");
    }

    static boolean offer(Map<UUID, Context> roster, Battle battle, AttackAttempt attack) {
        return attack.hit() && possible(roster, battle, attack.targetId(), melee(attack))
                && dropsToZero(roster, battle, attack.targetId(), attack.damageAmount());
    }

    static boolean dropsToZero(Map<UUID, Context> roster, Battle battle, UUID id, int damage) {
        Context target = roster.get(id);
        long effectiveHitPoints = target == null ? Schema2MonsterRules.instance(battle, id).hitPoints()
                : target.character().hitPoints() + target.character().health().temporaryHitPoints();
        return damage >= effectiveHitPoints;
    }

    static void requireRecoveryCapacity(Map<UUID, Context> roster, UUID target) {
        Context context = roster.get(target);
        long now = context == null ? Schema2SceneRoster.second(roster)
                : Schema2SpellRules.second(context.character());
        if (now > Schema2CharacterRestRules.MAX_MINUTE * 60 - 4 * RECOVERY_SECONDS_PER_HOUR)
            throw new IllegalArgumentException("S2_HEALTH_TIME_CAPACITY");
    }

    static boolean validEvidence(Flow flow, Frame frame, AttackAttempt attack) {
        var evidence = attack.knockout();
        boolean choiceStage = frame.stage() == Stage.KNOCKOUT_CHOICE;
        boolean pending = attack.status() == AttackStatus.DAMAGE_PENDING_OUTCOME;
        if (evidence == null) return !choiceStage && !pending;
        if (!melee(attack) || !attack.hit() || attack.damageAmount() <= 0
                || attack.monsterAttack() == null && attack.damageDice().isEmpty()
                || evidence.disposition() == null) return false;
        var recovery = evidence.recoveryD4();
        return switch (evidence.disposition()) {
            case PENDING -> pending && choiceStage && recovery == null
                    && (attack.monsterAttack() == null || attack.monsterAttack().onHit() == null)
                    && frame.status() == FrameStatus.WAITING_CHOICE && frame.frameKey().equals(flow.leafFrameKey())
                    && frame.frameKey().equals(frame.ownerKey()) && flow.status() == FlowStatus.ACTIVE
                    && frame.windowKey() == null && frame.opportunityKey() == null;
            case KNOCKED_OUT -> !choiceStage && attack.status() == AttackStatus.RESOLVED
                    && recovery != null && recovery >= 1 && recovery <= 4;
            case DECLINED -> !choiceStage && attack.status() == AttackStatus.RESOLVED && recovery == null;
        };
    }
}
