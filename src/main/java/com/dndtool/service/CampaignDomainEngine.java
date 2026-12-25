package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2RulesBinding;
import com.dndtool.module.composition.Schema2CompositionKernel.ProgressionScope;
import com.dndtool.module.composition.Schema2CompositionKernel.VitalEffectKind;
import com.dndtool.service.Schema2CharacterRuntime.*;
import com.dndtool.service.Schema2CombatHistory.Member;
import com.dndtool.service.Schema2CombatHistory.Dependency;
import com.dndtool.service.Schema2InitialCharacterPlanService.InitialPlan;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import static com.dndtool.service.Schema2CombatState.*;

/** Pure campaign domain execution and retained-fact verification; never borrows a connection. */
public final class CampaignDomainEngine {
    public record SceneRecovery(Battle battle, long second, Schema2CombatRules.SceneGrid grid) { }

    private final Schema2CharacterProgressionRules rules = new Schema2CharacterProgressionRules();
    private final Schema2CharacterRestRules rests = new Schema2CharacterRestRules();
    private final Schema2CharacterCheckRules checks = new Schema2CharacterCheckRules();
    private final Schema2CharacterEquipmentRules equipment = new Schema2CharacterEquipmentRules();
    private final Schema2WizardSpellbookRules spellbooks = new Schema2WizardSpellbookRules();
    private final Schema2CharacterHealthRules health = new Schema2CharacterHealthRules();
    private final Schema2CombatRules combatRules = new Schema2CombatRules(this::checkedCharacter);
    private final HistoryCheckpoints checkpoints;
    private final Schema2CombatHistory.Verifier combatHistory;

    public CampaignDomainEngine() { this(HistoryCheckpoints.NONE); }

    public CampaignDomainEngine(HistoryCheckpoints checkpoints) {
        this.checkpoints = Objects.requireNonNull(checkpoints);
        this.combatHistory = new Schema2CombatHistory.Verifier(checkpoints);
    }

    // An active run or a standalone replay owns this engine. Reuse only immutable event objects under the
    // identical initial plan and projection. Keep at most one history per roster member.
    private record CheckedCharacter(History history, Set<UUID> operations) { }
    private final Map<InitialPlan, CheckedCharacter> checkedHistories = new IdentityHashMap<>();
    private ProductionSchema2Projection checkedRules;

    private synchronized boolean checkedCharacter(Schema2CombatRules.Context context) {
        if (checkedRules != context.material()) return false;
        var previous = checkedHistories.get(context.initial());
        return previous != null && previous.history().current() == context.character();
    }

    /** A minimum result proves the branch and its capacity before a caller supplies live dice. */
    public static final class Prepared<T> {
        private final T minimum;
        private final Function<IntUnaryOperator, T> resolve;

        private Prepared(T minimum, Function<IntUnaryOperator, T> resolve) {
            this.minimum = minimum;
            this.resolve = resolve;
        }
        public T minimum() { return minimum; }
        public T resolve(IntUnaryOperator dice) { return resolve.apply(Objects.requireNonNull(dice)); }

        private static <T> Prepared<T> preflight(Function<IntUnaryOperator, T> step) {
            class Minimum implements IntUnaryOperator {
                boolean drawn;
                public int applyAsInt(int sides) { drawn = true; return 1; }
            }
            Minimum dice = new Minimum();
            T candidate = step.apply(dice);
            return new Prepared<>(candidate, dice.drawn ? step : ignored -> candidate);
        }
    }

    public record CharacterRecord(String name, String kind, InitialPlan initial, History history) {
        public CharacterRecord {
            name = CharacterNamePolicy.normalize(name);
            if (!Set.of("PC", "NPC").contains(kind) || initial == null || history == null)
                throw rejected("CAMPAIGN_CHARACTER_RECORD");
        }
    }
    /** Scene admission restores the campaign monster and its last authoritative posture together. */
    public record MonsterArrival(MonsterInstance instance, boolean prone) {
        public MonsterArrival { Objects.requireNonNull(instance); }
    }

    public record CombatResult(Schema2CombatHistory.History history, List<CharacterRecord> characters, int elapsedSeconds) {
        public CombatResult { characters = List.copyOf(characters); }
    }

    public History initial(ProductionSchema2Projection material, InitialPlan initial, UUID preparationOperationId,
            Map<String,Integer> abilities, GrowthChoices choices, UUID operationId) {
        Objects.requireNonNull(initial);
        var command = new Schema2CharacterRuntime.Command("INITIALIZED", null, 0, null, null, null, choices, null);
        Schema2CharacterRequest request = new Schema2CharacterRequest(operationId, initial.character().identity(), initial.campaignId(), initial.characterId(),
                preparationOperationId, Schema2RulesBinding.from(material), -1, command, abilities);
        return prepareEvent(new Schema2CharacterMaterial(material, initial), null, request)
                .apply(sides -> { throw rejected("CAMPAIGN_INITIAL_RANDOMNESS"); });
    }

    public History executeCharacter(ProductionSchema2Projection material, InitialPlan initial, History history,
            Schema2CharacterRuntime.Command command, UUID operationId, IntUnaryOperator dice) {
        validateCharacter(material, initial, history);
        return prepareNext(material, initial, history, command, operationId).apply(Objects.requireNonNull(dice));
    }

    public Prepared<History> prepareCheck(ProductionSchema2Projection material, InitialPlan initial, History history,
            Schema2CharacterRuntime.Command command, UUID operationId) {
        if (!Schema2CharacterRuntime.checkKind(command.kind())) throw rejected("S2_CHECK_COMMAND");
        validateCharacter(material, initial, history);
        return Prepared.preflight(prepareNext(material, initial, history, command, operationId));
    }

    private Function<IntUnaryOperator, History> prepareNext(ProductionSchema2Projection material, InitialPlan initial,
            History history, Schema2CharacterRuntime.Command command, UUID operationId) {
        State state = history.current();
        Schema2CharacterRequest request = new Schema2CharacterRequest(operationId, state.identity(), state.campaignId(), state.characterId(),
                state.preparationOperationId(), Schema2RulesBinding.from(material), state.version(), command, Map.of());
        if (contains(initial, history, operationId))
            throw rejected("S2_CHARACTER_OPERATION_CONFLICT");
        return prepareEvent(new Schema2CharacterMaterial(material, initial), history, request);
    }

    public void validateCharacter(ProductionSchema2Projection material, InitialPlan initial, History history) {
        Objects.requireNonNull(material); Objects.requireNonNull(initial);
        try { validateCharacterHistory(new Schema2CharacterMaterial(material, initial), history); }
        catch (Schema2RuntimeFactsException invalid) { throw new IllegalArgumentException("S2_CHARACTER_HISTORY_CORRUPT", invalid); }
    }

    /** Only occupants of the executing space accrue the accepted elapsed time. */
    public List<CharacterRecord> executeSpaceCharacter(ProductionSchema2Projection material,
            List<CharacterRecord> supplied, UUID targetId, Schema2CharacterRuntime.Command command,
            UUID operationId, IntUnaryOperator dice) {
        return executeSpaceCharacter(material, supplied, targetId, command, operationId, dice, Set.of());
    }

    public List<CharacterRecord> executeSpaceCharacter(ProductionSchema2Projection material,
            List<CharacterRecord> supplied, UUID targetId, Schema2CharacterRuntime.Command command,
            UUID operationId, IntUnaryOperator dice, Set<UUID> reservedOperations) {
        return executeSpaceCharacter(material, supplied, targetId, command, operationId, dice, reservedOperations, null);
    }

    public List<CharacterRecord> executeSpaceCharacter(ProductionSchema2Projection material,
            List<CharacterRecord> supplied, UUID targetId, Schema2CharacterRuntime.Command command,
            UUID operationId, IntUnaryOperator dice, Set<UUID> reservedOperations, SceneRecovery scene) {
        return prepareSpaceCharacter(material, supplied, targetId, command, operationId, reservedOperations, scene).resolve(dice);
    }

    public Prepared<List<CharacterRecord>> prepareSpaceCharacter(ProductionSchema2Projection material,
            List<CharacterRecord> supplied, UUID targetId, Schema2CharacterRuntime.Command command,
            UUID operationId, Set<UUID> reservedOperations, SceneRecovery scene) {
        var all = records(material, supplied); var target = all.get(targetId);
        if (target == null) throw rejected("S2_CHARACTER_NOT_FOUND");
        long beforeSecond = seconds(target.history().current());
        var claim = operationClaims(reservedOperations, all.values(), null);
        if (!claim.test(operationId)) throw rejected("S2_CHARACTER_OPERATION_CONFLICT");
        // This retained-rule minimum branch proves all time/capacity obligations before real RNG.
        var step = Prepared.preflight(prepareNext(material, target.initial(), target.history(), command, operationId));
        History candidate = step.minimum();
        long delta = seconds(candidate.current()) - beforeSecond;
        if (delta < 0 || delta % 60 != 0 || delta > 1440L * 60) throw rejected("S2_REST_TIME_CAPACITY");
        Map<UUID,History> synchronizedHistories = new LinkedHashMap<>();
        if (delta > 0) for (var record : supplied) {
            UUID id = record.history().current().characterId(); if (id.equals(targetId)) continue;
            UUID child = campaignTimeChildOperation(operationId, id);
            if (!claim.test(child)) throw rejected("S2_CHARACTER_OPERATION_CONFLICT");
            var time = spaceTimeCommand(record.history().current(), delta / 60);
            synchronizedHistories.put(id, prepareNext(material, record.initial(), record.history(), time, child)
                    .apply(sides -> { throw rejected("CAMPAIGN_TIME_RANDOMNESS"); }));
        }
        synchronizedHistories.put(targetId, candidate);
        if (scene != null) {
            var projected = histories(all);
            projected.putAll(synchronizedHistories);
            Map<UUID, Schema2CombatRules.Context> occupants = new LinkedHashMap<>();
            long at = scene.second() + delta;
            for (var entry : all.entrySet()) occupants.put(entry.getKey(), new Schema2CombatRules.Context(
                    material, entry.getValue().initial(), projected.get(entry.getKey()).current(), at, scene.grid()));
            try { reserveStationaryRecovery(scene.battle(), occupants, projected, at); }
            catch (Schema2RuntimeFactsException | IllegalArgumentException exhausted) { throw rejected("S2_CHARACTER_CAPACITY"); }
        } else {
            // Callers without a grid can only account for the known ground items and their owners.
            int preparation = supplied.stream().map(record -> synchronizedHistories
                            .getOrDefault(record.history().current().characterId(), record.history()).current())
                    .filter(owner -> !owner.health().dead() && owner.equipment().stream().anyMatch(item -> item.groundCombatId() != null))
                    .mapToInt(owner -> owner.hitPoints() == 0 ? 2 : 1).sum();
            if (preparation > 0) for (History changed : synchronizedHistories.values()) {
                int pickups = (int) changed.current().equipment().stream().filter(item -> item.groundCombatId() != null).count();
                try { Schema2CharacterRuntime.checkCombatCapacity(changed, preparation, pickups, 0); }
                catch (Schema2RuntimeFactsException exhausted) { throw rejected("S2_CHARACTER_CAPACITY"); }
            }
        }
        var minimum = all.entrySet().stream().map(entry -> {
            var record = entry.getValue();
            History history = synchronizedHistories.get(entry.getKey());
            return history == null ? record : new CharacterRecord(record.name(), record.kind(), record.initial(), history);
        }).toList();
        return new Prepared<>(minimum, dice -> {
            History actual = step.resolve(dice);
            if (actual == candidate) return minimum;
            if (seconds(actual.current()) != seconds(candidate.current())) throw rejected("S2_COMBAT_CLOCK_MISMATCH");
            return minimum.stream().map(record -> record.history() == candidate
                    ? new CharacterRecord(record.name(), record.kind(), record.initial(), actual) : record).toList();
        });
    }

    public static Schema2CharacterRuntime.Command spaceTimeCommand(State state, long minutes) {
        String activity = state.rest().active() == null ? "NONE" : "LIGHT";
        return new Schema2CharacterRuntime.Command("TIME_ADVANCED", null, 0, null, null, null,
                GrowthChoices.EMPTY, new RestInput(null, activity, minutes, 0, Map.of()));
    }

    /** Stable causal key; the campaign root records this child together with the target operation. */
    public static UUID campaignTimeChildOperation(UUID rootOperation, UUID characterId) {
        UUID derived = UUID.nameUUIDFromBytes(("campaign-character-time/1/" + rootOperation + "/" + characterId)
                .getBytes(StandardCharsets.US_ASCII));
        return new UUID((derived.getMostSignificantBits() & ~0xf000L) | 0x4000L,
                (derived.getLeastSignificantBits() & 0x3fffffffffffffffL) | 0x8000000000000000L);
    }

    private static long seconds(State state) { return state.rest().minute() * 60L + state.rest().second(); }

    private static History append(History previous, Event event) {
        return new History(event.after(), new CharacterEvents(previous, event));
    }

    private Function<IntUnaryOperator, History> prepareEvent(Schema2CharacterMaterial material, History history,
            Schema2CharacterRequest request) {
        if (Schema2CharacterRuntime.combatKind(request.command().kind()))
            throw rejected("S2_CHARACTER_COMBAT_OWNER_REQUIRED");
        State before = history == null ? null : history.current();
        health.requireCommand(before, request.command());
        if (Schema2CharacterHealthRules.handles(request.command())) {
            var prepared = health.prepare(material.projection(), before, request.command());
            checkCapacity(history, prepared.capacityState(), request.command());
            return dice -> {
                List<Integer> drawn = new ArrayList<>();
                for (int i = 0; i < prepared.diceCount(); i++) drawn.add(dice.applyAsInt(prepared.diceSides()));
                Integer deathD20 = prepared.deathSave() ? dice.applyAsInt(20) : null;
                Integer recoveryD4 = prepared.needsRecoveryD4(deathD20) ? dice.applyAsInt(4) : null;
                var result = health.resolve(prepared, drawn, deathD20, recoveryD4);
                return finishEvent(material, history, request, result.state(), null, null, result.result());
            };
        }
        if (Schema2CharacterRuntime.checkKind(request.command().kind())) {
            var prepared = checks.prepare(material.projection(), material.initial(), before, request.command());
            checkCapacity(history, prepared.capacityState(), request.command());
            return dice -> {
                CheckResult result = prepared.isPassive() ? checks.resolvePassive(prepared)
                        : checks.resolve(prepared, dice.applyAsInt(20), prepared.secondDieRequired() ? dice.applyAsInt(20) : null);
                return finishEvent(material, history, request, prepared.capacityState(), null, result, null);
            };
        }
        if (isAdvancement(request.command())) {
            var prepared = prepareAdvance(material, before, request.command());
            checkCapacity(history, prepared.capacityState(), request.command());
            return dice -> {
                Integer roll = request.command().hpChoice().equals("SERVER_ROLL") ? dice.applyAsInt(prepared.hitDieSides()) : null;
                return finishEvent(material, history, request, rules.advance(material.projection(), prepared, roll), roll, null, null);
            };
        }
        if (request.command().kind().equals("HIT_DIE_SPENT")) {
            State capacity = health.afterRest(before, rests.apply(material.projection(), before, request.command(), 1), request.command());
            checkCapacity(history, capacity, request.command());
            return dice -> {
                int roll = dice.applyAsInt(request.command().restInput().hitDieSides());
                State after = roll == 1 ? capacity : health.afterRest(before,
                        rests.apply(material.projection(), before, request.command(), roll), request.command());
                return finishEvent(material, history, request, after, roll, null, null);
            };
        }
        State after = calculate(material, request, before, null, null, null);
        checkCapacity(history, after, request.command());
        return ignored -> finishEvent(material, history, request, after, null, null, null);
    }

    private History finishEvent(Schema2CharacterMaterial material, History history, Schema2CharacterRequest request,
            State after, Integer roll, CheckResult checkResult, HealthResult healthResult) {
        State before = history == null ? null : history.current();
        Event event = new Event(request.operationId(), request.digest(), request.command(), roll, before, after, checkResult, healthResult);
        History result = append(history, event);
        validateCharacter(material.projection(), material.initial(), result);
        return result;
    }

    public CombatResult executeScene(ProductionSchema2Projection material, List<CharacterRecord> supplied,
            Schema2CombatHistory.History previous, UUID campaignId, UUID sceneId, long sceneSecond, UUID operationId,
            Schema2CombatState.Command command, IntUnaryOperator dice) {
        return executeScene(material, supplied, previous, campaignId, sceneId, sceneSecond, operationId, command, Map.of(), dice);
    }

    public CombatResult executeScene(ProductionSchema2Projection material, List<CharacterRecord> supplied,
            Schema2CombatHistory.History previous, UUID campaignId, UUID sceneId, long sceneSecond, UUID operationId,
            Schema2CombatState.Command command, Map<UUID,MonsterArrival> arrivingMonsters, IntUnaryOperator dice) {
        return executeScene(material, supplied, previous, campaignId, sceneId, sceneSecond, operationId,
                command, arrivingMonsters, dice, Set.of());
    }

    public CombatResult executeScene(ProductionSchema2Projection material, List<CharacterRecord> supplied,
            Schema2CombatHistory.History previous, UUID campaignId, UUID sceneId, long sceneSecond, UUID operationId,
            Schema2CombatState.Command command, Map<UUID,MonsterArrival> arrivingMonsters, IntUnaryOperator dice,
            Set<UUID> reservedOperations) {
        return executeScene(material, supplied, previous, campaignId, sceneId, sceneSecond, operationId,
                command, arrivingMonsters, dice, reservedOperations, Schema2CombatRules.SceneGrid.STANDALONE);
    }

    public CombatResult executeScene(ProductionSchema2Projection material, List<CharacterRecord> supplied,
            Schema2CombatHistory.History previous, UUID campaignId, UUID sceneId, long sceneSecond, UUID operationId,
            Schema2CombatState.Command command, Map<UUID,MonsterArrival> arrivingMonsters, IntUnaryOperator dice,
            Set<UUID> reservedOperations, Schema2CombatRules.SceneGrid grid) {
        Schema2ExplorationRules.requireSceneTime(sceneSecond, 0);
        if (previous == null ? command.kind() != Kind.OPEN_SCENE : !Schema2CombatHistory.spatial(previous))
            throw rejected("S2_COMBAT_BINDING");
        return executeCombat(material, supplied, previous, campaignId, sceneId, sceneSecond, operationId,
                command, arrivingMonsters, dice, reservedOperations, grid);
    }

    public MonsterInstance initialMonster(ProductionSchema2Projection material, MonsterDeployment deployment) {
        return Schema2MonsterRules.initial(material, deployment);
    }

    private CombatResult executeCombat(ProductionSchema2Projection material, List<CharacterRecord> supplied,
            Schema2CombatHistory.History previous, UUID campaign, UUID combatId, long sceneSecond, UUID operationId,
            Schema2CombatState.Command command, Map<UUID,MonsterArrival> arrivingMonsters, IntUnaryOperator dice,
            Set<UUID> reservedOperations, Schema2CombatRules.SceneGrid grid) {
        var all = records(material, supplied);
        if (previous != null) {
            try { combatHistory.verify(previous); }
            catch (Schema2RuntimeFactsException invalid) { throw rejected(invalid.getMessage()); }
        }
        List<Member> members = supplied.stream().map(record -> new Member(record.history().current().characterId(),
                record.history().current().identity(), record.history().current().preparationOperationId()))
                .sorted(Comparator.comparing(Member::characterId, Schema2CombatHistory.UUID_ORDER)).toList();
        Map<UUID,Member> retainedMembers = new TreeMap<>(Schema2CombatHistory.UUID_ORDER);
        if (previous != null) previous.members().forEach(member -> retainedMembers.put(member.characterId(), member));
        for (Member member : members) {
            Member old = retainedMembers.putIfAbsent(member.characterId(), member);
            if (old != null && !old.equals(member)) throw rejected("S2_COMBAT_BINDING");
        }
        var histories = histories(all);
        var claim = operationClaims(reservedOperations, all.values(), previous);
        if (!claim.test(operationId)) throw rejected("S2_COMBAT_OPERATION_CONFLICT");
        Map<UUID,Long> versions = new LinkedHashMap<>();
        Map<UUID,Schema2CombatRules.Context> occupants = new LinkedHashMap<>();
        for (Member member : members) {
            var record = all.get(member.characterId());
            var current = record.history().current();
            versions.put(member.characterId(), current.version());
            occupants.put(member.characterId(), new Schema2CombatRules.Context(
                    material, record.initial(), current, sceneSecond, grid));
        }
        var request = new Schema2CombatRequest(operationId, combatId, campaign, Schema2RulesBinding.from(material),
                members, previous == null ? -1 : previous.current().version(), versions, command, true);
        Map<UUID, Schema2CombatRules.Context> contexts = new Schema2SceneRoster(occupants, material, sceneSecond, grid);
        Battle beforeBattle = previous == null ? null : previous.current();
        Resolution resolution;
        boolean measureDeparture;
        if (Schema2CombatRules.placementCommand(command)) {
            resolution = combatRules.place(material, operationId, combatId, campaign, contexts, beforeBattle, command, arrivingMonsters);
            measureDeparture = command.kind() == Kind.CLOSE_SCENE;
            if (command.kind() != Kind.CLOSE_SCENE) {
                try {
                    int recovery = reserveStationaryRecovery(resolution.after(), contexts, histories, sceneSecond);
                    measureDeparture = recovery == 0 && freeToDepart(resolution.after());
                    if (!measureDeparture) {
                        int closeEvents = recovery + (resolution.after().combatants().isEmpty() ? 1 : 2);
                        long prior = beforeBattle == null ? 0 : Schema2ObservationRules.factCount(beforeBattle.observation());
                        long growth = Schema2ObservationRules.factCount(resolution.after().observation()) - prior;
                        Schema2CombatHistory.checkReservedCapacity(previous, beforeBattle, closeEvents,
                                resolution.after().combatants().size(), 0, Math.max(0, growth));
                    }
                } catch (Schema2RuntimeFactsException | IllegalArgumentException exhausted) {
                    throw rejected("S2_COMBAT_CAPACITY");
                }
            }
        } else {
            if (!arrivingMonsters.isEmpty()) throw rejected("S2_COMBAT_DEPLOYMENT");
            if (command.kind() == Kind.CLOSE_SCENE) throw rejected("S2_COMBAT_COMMAND");
            var prepared = combatRules.preflight(operationId, combatId, campaign, contexts, beforeBattle, command);
            var healthTargets = prepared.possibleHealthTargets();
            measureDeparture = reserve(previous, prepared, histories, contexts, healthTargets);
            if (command.kind() == Kind.RECOVER_DROPPED_ITEM && !claim.test(
                    Schema2CombatCharacterFacts.childOperation(operationId, command.actorId(), 0)))
                throw rejected("S2_COMBAT_OPERATION_CONFLICT");
            if (command.kind() == Kind.EXPLORATION_MOVE || command.kind() == Kind.EXPLORATION_ADVANCE_TIME
                    || command.kind() == Kind.STAND_UP && beforeBattle.status() == Status.EXPLORATION
                    || Schema2CombatRules.endCombat(command.kind())) {
                // The clock owner always emits exactly one child in sorted character order.
                int ordinal = 0;
                for (Member member : members)
                    if (!claim.test(Schema2CombatCharacterFacts.childOperation(
                            operationId, member.characterId(), ordinal++))) throw rejected("S2_COMBAT_OPERATION_CONFLICT");
            } else {
                for (UUID target : healthTargets) for (int ordinal = 0; ordinal < Schema2CombatRules.MAX_COMBATANTS * 2; ordinal++)
                    if (!claim.test(Schema2CombatCharacterFacts.childOperation(operationId, target, ordinal)))
                        throw rejected("S2_COMBAT_OPERATION_CONFLICT");
            }
            resolution = combatRules.resolve(prepared, measureDeparture ? sides -> {
                throw new IllegalStateException("Deterministic exploration requested a die");
            } : Objects.requireNonNull(dice));
        }
        List<UUID> children = new ArrayList<>();
        if (command.kind() == Kind.RECOVER_DROPPED_ITEM) {
            State owner = contexts.get(command.actorId()).character();
            var item = Schema2CombatEquipmentFacts.droppedItem(owner, combatId, command.itemId());
            var childCommand = Schema2CombatCharacterFacts.recoveryCommand(combatId, operationId, item, owner.characterId());
            State carried = Schema2CombatEquipmentFacts.recoverDroppedItem(owner, combatId, item.itemId());
            appendCombatChild(material, campaign, operationId, all, histories, children, childCommand, owner, carried, null);
        }
        for (var use : resolution.ammunitionUses()) {
            var childCommand = Schema2CombatCharacterFacts.ammunitionCommand(combatId, operationId, use);
            appendCombatChild(material, campaign, operationId, all, histories, children, childCommand, use.before(), use.after(), null);
        }
        for (var change : resolution.healthChanges()) {
            var childCommand = Schema2CombatCharacterFacts.command(material, combatId, operationId,
                    command.actorId() == null ? change.characterId() : command.actorId(), change);
            appendCombatChild(material, campaign, operationId, all, histories, children, childCommand, change.before(),
                    change.after(), change.healthResult());
        }
        var dependencies = members.stream().map(m -> new Dependency(m.characterId(), versions.get(m.characterId()))).toList();
        var event = new Schema2CombatHistory.Event(operationId, request.digest(), command,
                dependencies, children, previous == null ? null : previous.current(), resolution);
        if (measureDeparture) {
            try { Schema2CombatHistory.checkDepartureCapacity(previous, event); }
            catch (Schema2RuntimeFactsException exhausted) { throw rejected("S2_COMBAT_CAPACITY"); }
        }
        var events = HistorySequence.append(previous == null ? List.<Schema2CombatHistory.Event>of() : previous.events(), event);
        var combat = new Schema2CombatHistory.History(resolution.after(), List.copyOf(retainedMembers.values()), events);
        var updated = supplied.stream().map(record -> new CharacterRecord(record.name(), record.kind(), record.initial(),
                histories.get(record.history().current().characterId()))).toList();
        try { combatHistory.verify(combat); }
        catch (Schema2RuntimeFactsException invalid) { throw rejected(invalid.getMessage()); }
        return new CombatResult(combat, updated, elapsedSeconds(resolution, command, beforeBattle, sceneSecond));
    }

    private void appendCombatChild(ProductionSchema2Projection material, UUID campaign, UUID operationId,
            Map<UUID, CharacterRecord> characters, Map<UUID, History> histories, List<UUID> children,
            Schema2CharacterRuntime.Command command,
            State before, State after, HealthResult result) {
        UUID character = before.characterId();
        UUID child = Schema2CombatCharacterFacts.childOperation(operationId, character, children.size());
        var request = new Schema2CharacterRequest(child, before.identity(), campaign, character, before.preparationOperationId(),
                Schema2RulesBinding.from(material), before.version(), command, Map.of());
        var history = histories.get(character);
        if (history == null || !history.current().equals(before)) throw rejected("S2_COMBAT_CHARACTER_REFERENCE");
        var next = append(history, new Event(child, request.digest(), command, null, before, after, null, result));
        // Verify the actual appended child once, including its digest and causal transition.
        // The next command can then use the same checked history, even at a volume boundary.
        try {
            validateCharacterHistory(new Schema2CharacterMaterial(material, characters.get(character).initial()), next);
        } catch (Schema2RuntimeFactsException invalid) {
            throw rejected(command.equipmentInput() != null
                    ? "S2_COMBAT_CHARACTER_FACT" : "S2_COMBAT_HEALTH_RESULT");
        }
        histories.put(character, next);
        children.add(child);
    }

    private static int elapsedSeconds(Resolution resolution, Schema2CombatState.Command command,
            Battle before, long sceneSecond) {
        return resolution.healthChanges().stream().filter(HealthChange::timeAdvance)
                .mapToInt(HealthChange::seconds).max().orElseGet(() -> switch (command.kind()) {
                    case EXPLORATION_ADVANCE_TIME -> command.seconds();
                    case STAND_UP -> before.status() == Status.EXPLORATION ? 6 : 0;
                    case COMPLETE_MONSTER_REST -> Schema2MonsterRestRules.secondsRemaining(before, command, sceneSecond);
                    default -> resolution.facts().stream().anyMatch(fact -> "ROUND_TIME_ADVANCED".equals(fact.kind())) ? 6 : 0;
                });
    }

    private Map<UUID,CharacterRecord> records(ProductionSchema2Projection material, List<CharacterRecord> supplied) {
        if (supplied == null) throw rejected("S2_COMBAT_ROSTER");
        Objects.requireNonNull(material);
        Map<UUID,CharacterRecord> all = new LinkedHashMap<>(); UUID campaign = null;
        for (var record : supplied) {
            if (record == null) throw rejected("CAMPAIGN_CHARACTER_RECORD");
            validateCharacter(material, record.initial(), record.history());
            State state = record.history().current();
            if (campaign != null && !campaign.equals(state.campaignId())) throw rejected("S2_COMBAT_BINDING");
            campaign = state.campaignId();
            if (all.putIfAbsent(state.characterId(), record) != null) throw rejected("S2_COMBAT_ROSTER");
        }
        return all;
    }
    private static Map<UUID,History> histories(Map<UUID,CharacterRecord> records) {
        Map<UUID,History> result = new LinkedHashMap<>(); records.forEach((id, r) -> result.put(id, r.history())); return result;
    }
    /** Only new IDs belong to this attempt. Consult each verified prefix without copying its IDs. */
    private Predicate<UUID> operationClaims(Set<UUID> reserved, Collection<CharacterRecord> characters,
            Schema2CombatHistory.History battle) {
        Set<UUID> claimed = new HashSet<>();
        return id -> {
            if (!claimed.add(id) || reserved.contains(id) || battle != null && combatHistory.contains(battle, id)) return false;
            for (var character : characters) if (contains(character.initial(), character.history(), id)) return false;
            return true;
        };
    }

    private synchronized boolean contains(InitialPlan plan, History history, UUID operation) {
        var checked = checkedHistories.get(plan);
        if (checked != null && checked.history() == history) return checked.operations().contains(operation);
        return history.events().stream().anyMatch(event -> event.operationId().equals(operation));
    }

    synchronized void validateCharacterHistory(Schema2CharacterMaterial material, History history) throws Schema2RuntimeFactsException {
        try {
            var prior = checkedRules == material.projection() ? checkedHistories.get(material.initial()) : null;
            if (prior != null && prior.history() == history) return;
            int shared = prior != null && history != null
                    ? checkpoints.sharedPrefix(prior.history().events(), history.events()) : 0;
            History checked = shared == 0 ? null : prior.history();
            Set<UUID> operations;
            if (checked != null) operations = prior.operations();
            else {
                var archived = history == null ? null : checkpoints.character(material.projection(), material.initial(), history);
                operations = archived == null ? new HashSet<>() : new HashSet<>(archived);
                if (archived != null) shared = HistorySequence.archivedSize(history.events());
            }
            // Detach before extending the index. Publish only after every rule and digest matched.
            if (shared > 0) checkedHistories.remove(material.initial());
            Schema2CharacterRuntime.validate(history, checked, shared, operations,
                    (event, profileUnchanged) -> verifyEvent(material, event, profileUnchanged));
            if (checkedRules != material.projection() || prior == null && checkedHistories.size() >= Schema2CombatHistory.MAX_CHARACTER_MEMBERS)
                checkedHistories.clear();
            checkedRules = material.projection();
            checkedHistories.put(material.initial(), new CheckedCharacter(history, operations));
        } catch (IllegalArgumentException malformed) { throw new Schema2RuntimeFactsException("S2_CHARACTER_HISTORY_CORRUPT", malformed); }
    }

    private void verifyEvent(Schema2CharacterMaterial material, Event event, boolean profileUnchanged) {
        State after = event.after();
        var projection = material.projection();
        if (!profileUnchanged) {
            rules.validateState(projection, after);
            equipment.validateState(projection, after);
        }
        rests.validateState(projection, after);
        health.validateState(after);
        // Spell preparation and recovery also depend on the clock.
        spellbooks.validateState(projection, after);
        var request = new Schema2CharacterRequest(event.operationId(), after.identity(), after.campaignId(), after.characterId(),
                after.preparationOperationId(), Schema2RulesBinding.from(projection),
                event.before() == null ? -1 : event.before().version(), event.command(),
                event.before() == null ? after.abilities() : Map.of());
        if (!request.digest().equals(event.requestDigest())
                || !after.equals(Schema2CharacterRuntime.combatKind(event.kind())
                    ? Schema2CombatCharacterFacts.verify(projection, event.before(), event.command(), event.healthResult(), after)
                    : calculate(material, request, event.before(), event.hitDieRoll(), event.checkResult(), event.healthResult())))
            throw new Schema2RuntimeFactsException("S2_CHARACTER_HISTORY_CORRUPT");
    }

    private State calculate(Schema2CharacterMaterial material, Schema2CharacterRequest request, State before, Integer roll, CheckResult checkResult, HealthResult healthResult) {
        Schema2CharacterRuntime.Command command = request.command();
        health.requireCommand(before, command);
        if (Schema2CharacterRuntime.combatKind(command.kind())) {
            if (roll != null || checkResult != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
            throw rejected("S2_CHARACTER_COMBAT_OWNER_REQUIRED");
        }
        if (Schema2CharacterHealthRules.handles(command)) {
            if (roll != null || checkResult != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
            return health.verify(material.projection(), before, command, healthResult);
        }
        if (healthResult != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
        if (Schema2CharacterRuntime.checkKind(command.kind())) {
            if (roll != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
            return checks.verify(material.projection(), material.initial(), before, command, checkResult);
        }
        if (checkResult != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
        if (Schema2WizardSpellbookRules.handles(command)) {
            if (roll!=null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
            return spellbooks.apply(material.projection(),before,command);
        }
        if (Schema2CharacterEquipmentRules.handles(command)) {
            if (roll != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
            return equipment.apply(material.projection(), before, command, request.operationId());
        }
        if (Schema2CharacterRestRules.handles(command))
            return health.afterRest(before, rests.apply(material.projection(), before, command, roll), command);
        if (!isAdvancement(command) && roll != null) throw rejected("S2_CHARACTER_HISTORY_CORRUPT");
        return switch (command.kind()) {
            case "INITIALIZED" -> rules.initial(material.projection(), material.initial(), request.preparationOperationId(),
                    request.initialAbilities(), command.growthChoices());
            case "STATISTICS_ADVANCED", "CHARACTER_ADVANCED" -> rules.advance(material.projection(), prepareAdvance(material, before, command), roll);
            case "RESOURCE_SPENT" -> rules.spendOrdinary(material.projection(), before, command.resource(), command.amount());
            case "RESOURCES_RECOVERED" -> rules.recoverResources(material.projection(), before, command.recoveryTrigger());
            default -> throw rejected("S2_CHARACTER_COMMAND_UNSUPPORTED");
        };
    }

    private static boolean isAdvancement(Schema2CharacterRuntime.Command command) {
        return command.kind().equals("STATISTICS_ADVANCED") || command.kind().equals("CHARACTER_ADVANCED");
    }

    private static void checkCapacity(History history, State candidate, Schema2CharacterRuntime.Command command) {
        try { Schema2CharacterRuntime.checkCandidateCapacity(history, candidate, command); }
        catch (Schema2RuntimeFactsException exhausted) { throw new IllegalArgumentException("S2_CHARACTER_CAPACITY", exhausted); }
    }

    private Schema2CharacterProgressionRules.PreparedAdvance prepareAdvance(Schema2CharacterMaterial material, State before, Schema2CharacterRuntime.Command command) {
        if (command.growthChoices().feat() != null) throw rejected("S2_GROWTH_FEAT_UNSUPPORTED");
        spellbooks.requireLearningCompleteBeforeAdvance(material.projection(),before);
        var prepared = rules.prepareAdvance(material.projection(), material.initial(), before,
                command.kind().equals("CHARACTER_ADVANCED") ? command.targetClass() : before.characterClass(),
                before.level() + 1, command.hpChoice(), command.growthChoices());
        ProgressionScope required = command.kind().equals("CHARACTER_ADVANCED")
                ? ProgressionScope.CHARACTER_ADVANCEMENT : ProgressionScope.STATISTICS_AND_RESOURCES_ONLY;
        if (prepared.scope() != required) throw rejected("S2_CHARACTER_ADVANCEMENT_SCOPE");
        return prepared;
    }

    private record GroundRecovery(int pickups, int preparations, int returnMoves) {
        int totalEvents() { return pickups + preparations + returnMoves; }
    }

    private int reserveStationaryRecovery(Battle battle, Map<UUID, Schema2CombatRules.Context> contexts,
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

    // Only roll-free commands with no pending work can measure the actual event after resolution.
    private boolean reserve(Schema2CombatHistory.History previous, Schema2CombatRules.Prepared prepared,
            Map<UUID, History> histories, Map<UUID, Schema2CombatRules.Context> contexts, Set<UUID> healthTargets) {
        try {
            Battle before = prepared.before();
            var command = prepared.command();
            int suffix = prepared.requiredSuffixEvents();
            boolean completingMonsterRest = command.kind() == Kind.COMPLETE_MONSTER_REST;
            int remainingRests = activeMonsterRests(before) - (completingMonsterRest ? 1 : 0);
            boolean needsCeasefire = !Schema2CombatRules.endCombat(command.kind())
                    && (before.status() == Status.ACTIVE || command.kind() == Kind.REENTER_COMBAT);
            int closeEvents = before.combatants().isEmpty() ? 1 : 2;
            if (command.kind() == Kind.TURN_UNDEAD || before.monsters().stream().anyMatch(m -> m.turned() != null))
                closeEvents++;
            if (needsCeasefire) closeEvents++;
            closeEvents += remainingRests;
            closeEvents+=(int)before.concentrationHolders().stream().map(ConcentrationHolder::actorId).distinct().count();
            closeEvents+=(int)before.environmentZones().stream().filter(z->z.endedOperationId()==null).count();
            closeEvents += (int) before.meleeControl().grapples().stream().filter(GrappleRelation::active).count();
            if (command.kind() == Kind.RELEASE_GRAPPLE) closeEvents--;
            if (command.kind() == Kind.GRAPPLE || before.meleeControl().contests().stream()
                    .anyMatch(contest -> contest.kind() == Kind.GRAPPLE && contest.outcome() == null)) closeEvents++;
            if(before.shields().stream().anyMatch(e->e.status()==EffectStatus.ACTIVE)
                    || before.readyPreparations().stream().anyMatch(r->r.status()==ReadyStatus.ARMED||r.status()==ReadyStatus.PREPARING))closeEvents+=histories.size();
            if(Set.of(Kind.CAST,Kind.READY_SPELL,Kind.CREATE_ENVIRONMENT_ZONE,Kind.BEGIN_MONSTER_REST).contains(command.kind()))closeEvents++;
            if(Set.of(Kind.READY_ATTACK,Kind.READY_MOVE,Kind.READY_SPELL,Kind.DECLARE_SHIELD).contains(command.kind()))closeEvents+=histories.size();
            int remaining=command.kind()==Kind.MOVE?command.path().size():before.activeFlow()==null?0:
                    before.activeFlow().movements().stream().filter(m->m.status()==MovementStatus.PENDING).mapToInt(m->m.path().size()-m.cursor()).sum();
            Map<UUID,GroundRecovery> recovery = new HashMap<>();
            UUID healed = null;
            int elapsed = command.kind() == Kind.EXPLORATION_ADVANCE_TIME ? command.seconds()
                    : command.kind() == Kind.EXPLORATION_MOVE || command.kind() == Kind.STAND_UP && before.status() == Status.EXPLORATION
                        || Schema2CombatRules.endCombat(command.kind()) ? 6 : 0;
            if (completingMonsterRest)
                elapsed = Schema2MonsterRestRules.secondsRemaining(before, command, Schema2SceneRoster.second(contexts));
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
                Schema2CombatHistory.checkReservedCapacity(previous,before,suffix+closeEvents,before.combatants().size(),remaining,
                        Schema2ObservationRules.potentialGrowth(before, command, remaining));
            // The mandatory path may pass all optional reactions. Already accepted attacks/casts
            // still need their damage/healing and root exploration-time children before returning.
            Map<UUID,Integer> required = new HashMap<>();
            int clocks = elapsed > 0 ? 1 : 0;
            if (before.activeFlow() != null) {
                for(var attack:before.activeFlow().attacks())if(attack.status()!=AttackStatus.RESOLVED)required.merge(attack.targetId(),1,Integer::sum);
                for(var cast:before.activeFlow().casts())if(cast.status()==CastStatus.PENDING)for(UUID target:cast.targets())required.merge(target,1,Integer::sum);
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
        } catch (Schema2RuntimeFactsException|IllegalArgumentException exhausted) { throw rejected("S2_COMBAT_CAPACITY"); }
    }

    private static IllegalArgumentException rejected(String code) { return new IllegalArgumentException(code); }
}
