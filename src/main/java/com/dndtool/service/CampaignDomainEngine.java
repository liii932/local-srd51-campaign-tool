package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2RulesBinding;
import com.dndtool.module.composition.Schema2CompositionKernel.ProgressionScope;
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
import static com.dndtool.service.Schema2CombatTimeRules.seconds;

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
    private final Schema2CombatCapacity capacity = new Schema2CombatCapacity(combatRules, health);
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
            try { capacity.reserveStationaryRecovery(scene.battle(), occupants, projected, at); }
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
        int elapsed;
        boolean measureDeparture;
        if (Schema2CombatRules.placementCommand(command)) {
            resolution = combatRules.place(material, operationId, combatId, campaign, contexts, beforeBattle, command, arrivingMonsters);
            elapsed = 0;
            measureDeparture = capacity.reservePlacement(previous, resolution.after(), contexts, histories, sceneSecond);
        } else {
            if (!arrivingMonsters.isEmpty()) throw rejected("S2_COMBAT_DEPLOYMENT");
            if (command.kind() == Kind.CLOSE_SCENE) throw rejected("S2_COMBAT_COMMAND");
            var prepared = combatRules.preflight(operationId, combatId, campaign, contexts, beforeBattle, command);
            var healthTargets = prepared.possibleHealthTargets();
            measureDeparture = capacity.reserveAction(previous, prepared, histories, contexts, healthTargets);
            if (command.kind() == Kind.RECOVER_DROPPED_ITEM && !claim.test(
                    Schema2CombatCharacterFacts.childOperation(operationId, command.actorId(), 0)))
                throw rejected("S2_COMBAT_OPERATION_CONFLICT");
            if (prepared.clockChildrenOnly()) {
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
            elapsed = prepared.elapsedSeconds(resolution);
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
        return new CombatResult(combat, updated, elapsed);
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

    private static IllegalArgumentException rejected(String code) { return new IllegalArgumentException(code); }
}
