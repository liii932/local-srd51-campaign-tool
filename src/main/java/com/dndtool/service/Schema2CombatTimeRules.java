package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.service.Schema2CharacterRuntime.*;

/** Advances the existing character clock for a completed combat round; no second time store or dice. */
public final class Schema2CombatTimeRules {
    static final int MAX_EXPLORATION_SECONDS = 28_800;

    private Schema2CombatTimeRules() { }

    static long seconds(State state) { return state.rest().minute() * 60L + state.rest().second(); }

    /** The combat owner supplies the registered duration after proving the full round is complete. */
    public static State advanceSeconds(ProductionSchema2Projection material, State before, int seconds) {
        if(seconds>60)throw invalid("S2_COMBAT_TIME_INPUT");return advance(material,before,seconds);
    }
    /** A validated exploration owner supplies an interval of up to eight hours. */
    static State advanceExplorationSeconds(ProductionSchema2Projection material, State before, int seconds) {
        return advance(material,before,seconds);
    }
    private static State advance(ProductionSchema2Projection material, State before, int seconds) {
        new Schema2CharacterProgressionRules().validateState(material, before);
        var rests = new Schema2CharacterRestRules();
        var health = new Schema2CharacterHealthRules();
        rests.validateState(material, before);
        health.validateState(before);
        var after = advanceClock(before, seconds);
        rests.validateState(material, after);
        health.validateState(after);
        return after;
    }

    /** Pure transition on an already checked predecessor. Growth and equipment are carried unchanged.
     * The only possible HP change is a stable character recovering to one at its deadline. */
    static State advanceClock(State before, int seconds) {
        if (seconds < 1 || seconds > MAX_EXPLORATION_SECONDS || before.rest().active() != null)
            throw invalid("S2_COMBAT_TIME_INPUT");
        if (!Schema2CharacterRuntime.versionFits(before.version(), 1))
            throw invalid("S2_COMBAT_TIME_CAPACITY");
        long totalSeconds = before.rest().second() + (long) seconds;
        long minute = before.rest().minute() + totalSeconds / 60;
        int second = (int) (totalSeconds % 60);
        if (minute > Schema2CharacterRestRules.MAX_MINUTE) throw invalid("S2_COMBAT_TIME_CAPACITY");
        Schema2ExplorationRules.requireSceneTime(minute * 60 + second, 0);
        RestState clock = new RestState(minute, second, before.rest().lastLongRestEndMinute(),
                before.rest().lastLongRestEndSecond(), null);
        long hp = before.hitPoints();
        HealthState health = before.health();
        if (health.stable() && (minute > health.stableRecoveryMinute()
                || minute == health.stableRecoveryMinute() && second >= health.stableRecoverySecond())) {
            hp = 1;
            health = new HealthState(health.temporaryHitPoints(), 0, 0, false, false, null, null);
        }
        return new State(before.identity(), before.campaignId(), before.characterId(), before.preparationOperationId(),
                before.characterClass(), before.abilities(), before.level(), before.proficiencyBonus(), hp,
                before.maximumHitPoints(), before.classes(), before.hitDicePools(), before.subclasses(), before.features(),
                before.feats(), before.proficiencies(), before.version() + 1, before.resources(), clock, before.equipment(), health, before.spellbook(), before.knownCantrips());
    }

    private static IllegalArgumentException invalid(String code) { return new IllegalArgumentException(code); }
}
