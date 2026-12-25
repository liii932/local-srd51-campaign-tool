package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.service.Schema2InitialCharacterPlanService.InitialPlan;
import java.util.*;

/**
 * Trusted indexes of immutable prefixes previously verified by this application. Providers
 * must bind the exact ordered history and rule context. Standalone callers verify from zero.
 */
public interface HistoryCheckpoints {
    HistoryCheckpoints NONE = new HistoryCheckpoints() { };

    record Scene(Set<UUID> operations, List<Schema2CombatHistory.Member> members, Map<UUID, RuleIdentity> monsters) { }

    /** The default can rewind a hot suffix sharing exactly the same archive. A storage provider
     * can also recognize the exact checked list it just sealed, never a sibling with equal IDs. */
    default int sharedPrefix(List<?> checked, List<?> next) {
        return HistorySequence.sameArchive(checked, next) ? HistorySequence.commonPrefix(checked, next) : 0;
    }

    default Set<UUID> character(ProductionSchema2Projection material, InitialPlan plan,
            Schema2CharacterRuntime.History history) { return null; }

    default Scene scene(Schema2CombatHistory.History history) { return null; }
}
