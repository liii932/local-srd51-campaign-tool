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
import java.util.function.IntUnaryOperator;

import static com.dndtool.service.Schema2CombatState.*;

/** Pure campaign domain execution and retained-fact verification; never borrows a connection. */
public final class CampaignDomainEngine {
    private static final int CHARACTER_CLOSURE_EVENTS = 3;

    public record SceneRecovery(Battle battle, long second, Schema2CombatRules.SceneGrid grid) { }

    private final Schema2CharacterProgressionRules rules = new Schema2CharacterProgressionRules();
    private final Schema2CharacterRestRules rests = new Schema2CharacterRestRules();
    private final Schema2CharacterCheckRules checks = new Schema2CharacterCheckRules();
    private final Schema2CharacterEquipmentRules equipment = new Schema2CharacterEquipmentRules();
    private final Schema2WizardSpellbookRules spellbooks = new Schema2WizardSpellbookRules();
    private final Schema2CharacterHealthRules health = new Schema2CharacterHealthRules();
    private final Schema2CombatRules combatRules = new Schema2CombatRules();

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
        Event event = characterEvent(new Schema2CharacterMaterial(material, initial), null, request,
                sides -> { throw rejected("CAMPAIGN_INITIAL_RANDOMNESS"); });
        return append(null, event);
    }

    public History executeCharacter(ProductionSchema2Projection material, InitialPlan initial, History history,
            Schema2CharacterRuntime.Command command, UUID operationId, IntUnaryOperator dice) {
        validateCharacter(material, initial, history);
        State state = history.current();
        Schema2CharacterRequest request = new Schema2CharacterRequest(operationId, state.identity(), state.campaignId(), state.characterId(),
                state.preparationOperationId(), Schema2RulesBinding.from(material), state.version(), command, Map.of());
        if (history.events().stream().anyMatch(e -> e.operationId().equals(operationId)))
            throw rejected("S2_CHARACTER_OPERATION_CONFLICT");
        History result = append(history, characterEvent(new Schema2CharacterMaterial(material, initial), history, request, dice));
        validateCharacter(material, initial, result);
        return result;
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
        var all = records(material, supplied); var target = all.get(targetId);
        if (target == null) throw rejected("S2_CHARACTER_NOT_FOUND");
        long beforeSecond = seconds(target.history().current());
        Set<UUID> existing = new HashSet<>(reservedOperations);
        for (var record : supplied) for (var event : record.history().events()) existing.add(event.operationId());
        if (!existing.add(operationId)) throw rejected("S2_CHARACTER_OPERATION_CONFLICT");
        // This retained-rule minimum branch proves all time/capacity obligations before real RNG.
        History candidate = executeCharacter(material, target.initial(), target.history(), command, operationId, sides -> 1);
        long delta = seconds(candidate.current()) - beforeSecond;
        int preparation = supplied.stream().map(CharacterRecord::history).map(History::current)
                .map(owner -> owner.characterId().equals(targetId) ? candidate.current() : owner)
                .filter(owner -> !owner.health().dead() && owner.equipment().stream().anyMatch(item -> item.groundCombatId() != null))
                .mapToInt(owner -> owner.hitPoints() == 0 ? 2 : 1).sum();
        if (preparation > 0) {
            int ownPickups = (int) candidate.current().equipment().stream().filter(item -> item.groundCombatId() != null).count();
            try { Schema2CharacterRuntime.checkCombatCapacity(candidate, ownPickups + preparation + CHARACTER_CLOSURE_EVENTS); }
            catch (Schema2RuntimeFactsException exhausted) { throw rejected("S2_CHARACTER_CAPACITY"); }
        }
        if (scene != null && preparation > 0) {
            var projected = histories(all);
            projected.put(targetId, candidate);
            Map<UUID, Schema2CombatRules.Context> occupants = new LinkedHashMap<>();
            for (var entry : all.entrySet()) occupants.put(entry.getKey(), new Schema2CombatRules.Context(
                    material, entry.getValue().initial(), projected.get(entry.getKey()).current(), scene.second(), scene.grid()));
            try { reserveStationaryRecovery(scene.battle(), occupants, projected, scene.second()); }
            catch (Schema2RuntimeFactsException | IllegalArgumentException exhausted) { throw rejected("S2_CHARACTER_CAPACITY"); }
        }
        if (delta < 0 || delta % 60 != 0 || delta > 1440L * 60) throw rejected("S2_REST_TIME_CAPACITY");
        Map<UUID,History> synchronizedHistories = new LinkedHashMap<>();
        if (delta > 0) for (var record : supplied) {
            UUID id = record.history().current().characterId(); if (id.equals(targetId)) continue;
            UUID child = campaignTimeChildOperation(operationId, id);
            if (!existing.add(child)) throw rejected("S2_CHARACTER_OPERATION_CONFLICT");
            var time = spaceTimeCommand(record.history().current(), delta / 60);
            synchronizedHistories.put(id, executeCharacter(material, record.initial(), record.history(), time, child,
                    sides -> { throw rejected("CAMPAIGN_TIME_RANDOMNESS"); }));
        }
        History actual = executeCharacter(material, target.initial(), target.history(), command, operationId, dice);
        if (seconds(actual.current()) != seconds(candidate.current())) throw rejected("S2_COMBAT_CLOCK_MISMATCH");
        synchronizedHistories.put(targetId, actual);
        return supplied.stream().map(record -> new CharacterRecord(record.name(), record.kind(), record.initial(),
                synchronizedHistories.getOrDefault(record.history().current().characterId(), record.history()))).toList();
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
        var events = new ArrayList<Event>(previous == null ? List.of() : previous.events());
        events.add(event);
        return new History(event.after(), events);
    }

    Event characterEvent(Schema2CharacterMaterial material, History history, Schema2CharacterRequest request, IntUnaryOperator dice) {
        Objects.requireNonNull(dice);
        if (Schema2CharacterRuntime.combatKind(request.command().kind()))
            throw rejected("S2_CHARACTER_COMBAT_OWNER_REQUIRED");
        State before = history == null ? null : history.current();
        health.requireCommand(before, request.command());
        Integer roll = null;
        CheckResult checkResult = null;
        HealthResult healthResult = null;
        State after;
        if (Schema2CharacterHealthRules.handles(request.command())) {
            var prepared = health.prepare(material.projection(), before, request.command());
            checkCapacity(history, prepared.capacityState(), request.command());
            List<Integer> drawn = new ArrayList<>();
            for (int i = 0; i < prepared.diceCount(); i++) drawn.add(dice.applyAsInt(prepared.diceSides()));
            Integer deathD20 = prepared.deathSave() ? dice.applyAsInt(20) : null;
            Integer recoveryD4 = prepared.needsRecoveryD4(deathD20) ? dice.applyAsInt(4) : null;
            var resolution = health.resolve(prepared, drawn, deathD20, recoveryD4);
            healthResult = resolution.result(); after = resolution.state();
        } else if (Schema2CharacterRuntime.checkKind(request.command().kind())) {
            var prepared = checks.prepare(material.projection(), material.initial(), before, request.command());
            checkCapacity(history, prepared.capacityState(), request.command());
            if (prepared.isPassive()) {
                checkResult = checks.resolvePassive(prepared);
            } else {
                int firstD20 = dice.applyAsInt(20);
                Integer secondD20 = prepared.secondDieRequired() ? dice.applyAsInt(20) : null;
                checkResult = checks.resolve(prepared, firstD20, secondD20);
            }
            after = prepared.capacityState();
        } else if (isAdvancement(request.command())) {
            var prepared = prepareAdvance(material, before, request.command());
            checkCapacity(history, prepared.capacityState(), request.command());
            if (request.command().hpChoice().equals("SERVER_ROLL")) roll = dice.applyAsInt(prepared.hitDieSides());
            after = rules.advance(material.projection(), prepared, roll);
        } else if (request.command().kind().equals("HIT_DIE_SPENT")) {
            // A deterministic minimum result proves the full transition and capacity before
            // calling the random source. Only the actual result is retained in the event.
            State capacity = health.afterRest(before, rests.apply(material.projection(), before, request.command(), 1), request.command());
            checkCapacity(history, capacity, request.command());
            roll = dice.applyAsInt(request.command().restInput().hitDieSides());
            after = health.afterRest(before, rests.apply(material.projection(), before, request.command(), roll), request.command());
        } else {
            after = calculate(material, request, before, null, null, null);
            checkCapacity(history, after, request.command());
        }
        Event event = new Event(request.operationId(), request.digest(), request.command(), roll, before, after, checkResult, healthResult);
        History result = append(history, event);
        try { validateCharacterHistory(material, result); }
        catch (Schema2RuntimeFactsException invalid) { throw new IllegalArgumentException("S2_CHARACTER_HISTORY_CORRUPT", invalid); }
        return event;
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
        List<Member> members = supplied.stream().map(record -> new Member(record.history().current().characterId(),
                record.history().current().identity(), record.history().current().preparationOperationId()))
                .sorted(Comparator.comparing(Member::characterId, Schema2CombatHistory.UUID_ORDER)).toList();
        Map<UUID,Member> retainedMembers = new TreeMap<>(Schema2CombatHistory.UUID_ORDER);
        if (previous != null) previous.members().forEach(member -> retainedMembers.put(member.characterId(), member));
        for (Member member : members) {
            Member old = retainedMembers.putIfAbsent(member.characterId(), member);
            if (old != null && !old.equals(member)) throw rejected("S2_COMBAT_BINDING");
        }
        var histories = histories(all); var materials = materials(material, all);
        Set<UUID> retainedOperations = new HashSet<>(reservedOperations);
        for (var history : histories.values()) for (var event : history.events()) retainedOperations.add(event.operationId());
        if (previous != null) for (var event : previous.events()) retainedOperations.add(event.operationId());
        if (!retainedOperations.add(operationId)) throw rejected("S2_COMBAT_OPERATION_CONFLICT");
        Map<UUID,Long> versions = new LinkedHashMap<>();
        all.forEach((id, record) -> versions.put(id, record.history().current().version()));
        var request = new Schema2CombatRequest(operationId, combatId, campaign, Schema2RulesBinding.from(material),
                members, previous == null ? -1 : previous.current().version(), versions, command, true);
        Map<UUID, Schema2CombatRules.Context> contexts = new Schema2SceneRoster(
                contexts(members, histories, versions, materials, sceneSecond, grid), material, sceneSecond, grid);
        Battle beforeBattle = previous == null ? null : previous.current();
        Resolution resolution;
        if (Schema2CombatRules.placementCommand(command)) {
            resolution = combatRules.place(material, operationId, combatId, campaign, contexts, beforeBattle, command, arrivingMonsters);
            if (command.kind() != Kind.CLOSE_SCENE) {
                int closeEvents = resolution.after().combatants().isEmpty() ? 1 : 2;
                long priorObservation = beforeBattle == null ? 0 : Schema2ObservationRules.factCount(beforeBattle.observation());
                long observationGrowth = Schema2ObservationRules.factCount(resolution.after().observation()) - priorObservation;
                try {
                    closeEvents += reserveStationaryRecovery(resolution.after(), contexts, histories, sceneSecond);
                    Schema2CombatHistory.checkReservedCapacity(previous, beforeBattle, closeEvents,
                            resolution.after().combatants().size(), 0, Math.max(0, observationGrowth));
                } catch (Schema2RuntimeFactsException | IllegalArgumentException exhausted) {
                    throw rejected("S2_COMBAT_CAPACITY");
                }
            }
        } else {
            if (!arrivingMonsters.isEmpty()) throw rejected("S2_COMBAT_DEPLOYMENT");
            if (command.kind() == Kind.CLOSE_SCENE) throw rejected("S2_COMBAT_COMMAND");
            var prepared = combatRules.preflight(operationId, combatId, campaign, contexts, beforeBattle, command);
            reserve(previous, prepared, histories, contexts, request);
            if (command.kind() == Kind.RECOVER_DROPPED_ITEM && !retainedOperations.add(
                    Schema2CombatCharacterFacts.childOperation(operationId, command.actorId(), 0)))
                throw rejected("S2_COMBAT_OPERATION_CONFLICT");
            for (UUID target : prepared.possibleHealthTargets()) for (int ordinal = 0; ordinal < Schema2CombatRules.MAX_COMBATANTS * 2; ordinal++)
                if (!retainedOperations.add(Schema2CombatCharacterFacts.childOperation(operationId, target, ordinal)))
                    throw rejected("S2_COMBAT_OPERATION_CONFLICT");
            resolution = combatRules.resolve(prepared, Objects.requireNonNull(dice));
        }
        List<UUID> children = new ArrayList<>();
        if (command.kind() == Kind.RECOVER_DROPPED_ITEM) {
            State owner = contexts.get(command.actorId()).character();
            var item = Schema2CombatEquipmentFacts.droppedItem(owner, combatId, command.itemId());
            var childCommand = Schema2CombatCharacterFacts.recoveryCommand(combatId, operationId, item, owner.characterId());
            State carried = Schema2CombatEquipmentFacts.recoverDroppedItem(owner, combatId, item.itemId());
            appendCombatChild(material, campaign, operationId, histories, children, childCommand, owner, carried, null);
        }
        for (var use : resolution.ammunitionUses()) {
            var childCommand = Schema2CombatCharacterFacts.ammunitionCommand(combatId, operationId, use);
            appendCombatChild(material, campaign, operationId, histories, children, childCommand, use.before(), use.after(), null);
        }
        for (var change : resolution.healthChanges()) {
            var childCommand = Schema2CombatCharacterFacts.command(material, combatId, operationId,
                    command.actorId() == null ? change.characterId() : command.actorId(), change);
            appendCombatChild(material, campaign, operationId, histories, children, childCommand, change.before(),
                    change.after(), change.healthResult());
        }
        var dependencies = members.stream().map(m -> new Dependency(m.characterId(), versions.get(m.characterId()))).toList();
        var event = new Schema2CombatHistory.Event(operationId, request.digest(), command,
                dependencies, children, previous == null ? null : previous.current(), resolution);
        var events = new ArrayList<Schema2CombatHistory.Event>(previous == null ? List.of() : previous.events());
        events.add(event);
        var combat = new Schema2CombatHistory.History(resolution.after(), List.copyOf(retainedMembers.values()), events);
        var updated = supplied.stream().map(record -> new CharacterRecord(record.name(), record.kind(), record.initial(),
                histories.get(record.history().current().characterId()))).toList();
        try { Schema2CombatHistory.validate(combat); }
        catch (Schema2RuntimeFactsException invalid) { throw rejected(invalid.getMessage()); }
        return new CombatResult(combat, updated, elapsedSeconds(resolution, command, beforeBattle, sceneSecond));
    }

    private void appendCombatChild(ProductionSchema2Projection material, UUID campaign, UUID operationId,
            Map<UUID, History> histories, List<UUID> children, Schema2CharacterRuntime.Command command,
            State before, State after, HealthResult result) {
        UUID character = before.characterId();
        UUID child = Schema2CombatCharacterFacts.childOperation(operationId, character, children.size());
        var request = new Schema2CharacterRequest(child, before.identity(), campaign, character, before.preparationOperationId(),
                Schema2RulesBinding.from(material), before.version(), command, Map.of());
        if (!Schema2CombatCharacterFacts.verify(material, before, command, result, after).equals(after))
            throw rejected(command.equipmentInput() != null
                    ? "S2_COMBAT_CHARACTER_FACT" : "S2_COMBAT_HEALTH_RESULT");
        var history = histories.get(character);
        if (history == null || !history.current().equals(before)) throw rejected("S2_COMBAT_CHARACTER_REFERENCE");
        histories.put(character, append(history, new Event(child, request.digest(), command, null, before, after, null, result)));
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
        if (supplied.isEmpty()) Schema2RulesBinding.from(Objects.requireNonNull(material)).verify(material);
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
    private static Map<UUID,Schema2CharacterMaterial> materials(ProductionSchema2Projection material, Map<UUID,CharacterRecord> records) {
        Map<UUID,Schema2CharacterMaterial> result = new LinkedHashMap<>(); records.forEach((id, r) -> result.put(id, new Schema2CharacterMaterial(material, r.initial()))); return result;
    }
    void validateCharacterHistory(Schema2CharacterMaterial material, History history) throws Schema2RuntimeFactsException {
        try {
            Schema2CharacterRuntime.validate(history);
            for (Event event : history.events()) {
                State after = event.after(); rules.validateState(material.projection(), after); rests.validateState(material.projection(), after);
                equipment.validateState(material.projection(), after); health.validateState(after); spellbooks.validateState(material.projection(),after);
                Schema2CharacterRequest request = new Schema2CharacterRequest(event.operationId(), after.identity(), after.campaignId(), after.characterId(),
                        after.preparationOperationId(), Schema2RulesBinding.from(material.projection()),
                        event.before() == null ? -1 : event.before().version(), event.command(),
                        event.before() == null ? after.abilities() : Map.of());
                if (!request.digest().equals(event.requestDigest())
                        || !after.equals(Schema2CharacterRuntime.combatKind(event.kind())
                            ? Schema2CombatCharacterFacts.verify(material.projection(),event.before(),event.command(),event.healthResult(),event.after())
                            : calculate(material, request, event.before(), event.hitDieRoll(), event.checkResult(), event.healthResult())))
                    throw new Schema2RuntimeFactsException("S2_CHARACTER_HISTORY_CORRUPT");
            }
        } catch (IllegalArgumentException malformed) { throw new Schema2RuntimeFactsException("S2_CHARACTER_HISTORY_CORRUPT", malformed); }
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

    Map<UUID,Schema2CombatRules.Context> contexts(List<Member> members,
            Map<UUID,Schema2CharacterRuntime.History> histories,Map<UUID,Long> versions,
            Map<UUID,Schema2CharacterMaterial> materials) {
        return contexts(members, histories, versions, materials, null, Schema2CombatRules.SceneGrid.STANDALONE);
    }

    private Map<UUID,Schema2CombatRules.Context> contexts(List<Member> members,
            Map<UUID,Schema2CharacterRuntime.History> histories,Map<UUID,Long> versions,
            Map<UUID,Schema2CharacterMaterial> materials, Long sceneSecond, Schema2CombatRules.SceneGrid grid) {
        Map<UUID,Schema2CombatRules.Context> result=new LinkedHashMap<>();
        for (Member member:members) {
            var history=histories.get(member.characterId()); Long version=versions.get(member.characterId());
            if (history==null||version==null||version<0||version>=history.events().size()) throw rejected("S2_COMBAT_STALE_CHARACTER");
            var state=history.events().get(Math.toIntExact(version)).after();
            var material=materials.get(member.characterId());
            result.put(member.characterId(),new Schema2CombatRules.Context(material.projection(),material.initial(),state,
                    sceneSecond == null ? seconds(state) : sceneSecond, grid));
        }
        return result;
    }
    void validateCombatEvents(Schema2CombatHistory.History history,Map<UUID,Schema2CharacterRuntime.History> all,
            Map<UUID,Schema2CharacterMaterial> materials) throws Schema2RuntimeFactsException {
        try {
            if (Schema2CombatHistory.spatial(history)) throw rejected("S2_COMBAT_BINDING");
            Map<UUID,Long> preceding=null;
            for (Schema2CombatHistory.Event event:history.events()) {
                Map<UUID,Long> versions=new LinkedHashMap<>(); event.dependencies().forEach(d->versions.put(d.characterId(),d.version()));
                if (preceding!=null&&!preceding.equals(versions)) throw rejected("S2_COMBAT_DEPENDENCY_HISTORY");
                // Materials were physically verified for this validation call. Only character state varies by event.
                var roster=contexts(history.members(),all,versions,materials);
                verifyCombatEvent(history, event, all, roster, history.members(), versions,
                        roster.values().iterator().next().material());
                preceding=versions;
            }
            if (history.current().status()!=Schema2CombatState.Status.ENDED) for (var entry:all.entrySet())
                if (entry.getValue().current().version()!=preceding.get(entry.getKey())) throw rejected("S2_COMBAT_DEPENDENCY_HISTORY");
        } catch (IllegalArgumentException|IndexOutOfBoundsException invalid) { throw new Schema2RuntimeFactsException("S2_COMBAT_HISTORY_CORRUPT",invalid); }
    }

    private void verifyCombatEvent(Schema2CombatHistory.History history, Schema2CombatHistory.Event event,
            Map<UUID,History> histories, Map<UUID,Schema2CombatRules.Context> roster, List<Member> members,
            Map<UUID,Long> versions, ProductionSchema2Projection material) {
        var request = new Schema2CombatRequest(event.operationId(), history.current().combatId(),
                history.current().campaignId(), Schema2RulesBinding.from(material), members,
                event.before() == null ? -1 : event.before().version(), versions, event.command());
        if (!request.digest().equals(event.requestDigest())) throw rejected("S2_COMBAT_REQUEST_HISTORY");
        combatRules.verify(event.operationId(), request.combatId(), request.campaignId(), roster, event.before(),
                event.command(), event.resolution());
        int ordinal = 0;
        for (var use : event.resolution().ammunitionUses()) {
            var childCommand = Schema2CombatCharacterFacts.ammunitionCommand(request.combatId(), event.operationId(), use);
            verifyCombatChild(event, histories, versions, ordinal++, childCommand, use.before(), use.after(), null);
        }
        for (var change : event.resolution().healthChanges()) {
            var childCommand=Schema2CombatCharacterFacts.command(material,request.combatId(),event.operationId(),
                    event.command().actorId()==null?change.characterId():event.command().actorId(),change);
            verifyCombatChild(event, histories, versions, ordinal++, childCommand, change.before(), change.after(),
                    change.healthResult());
        }
    }
    private static void verifyCombatChild(Schema2CombatHistory.Event event, Map<UUID, History> histories,
            Map<UUID, Long> versions, int ordinal, Schema2CharacterRuntime.Command command, State before, State after,
            HealthResult result) {
        UUID character = before.characterId();
        UUID child = Schema2CombatCharacterFacts.childOperation(event.operationId(), character, ordinal);
        var actual = histories.get(character).events().get(Math.toIntExact(after.version()));
        if (!event.characterOperations().get(ordinal).equals(child) || !actual.operationId().equals(child)
                || !actual.command().equals(command) || !actual.before().equals(before) || !actual.after().equals(after)
                || !Objects.equals(actual.healthResult(), result))
            throw rejected("S2_COMBAT_CHARACTER_REFERENCE");
        versions.put(character, after.version());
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
        if (events == 0) return 0;
        int returns = plans.values().stream().mapToInt(GroundRecovery::returnMoves).sum();
        int preparations = plans.values().stream().mapToInt(GroundRecovery::preparations).sum();
        int rests = activeMonsterRests(battle);
        if (returns > 0) {
            var occupants = plans.keySet().stream().map(contexts::get).toList();
            requireGroundReturnTime(occupants, sceneSecond, 6 * returns);
        }
        for (var entry : plans.entrySet()) {
            int needed = entry.getValue().pickups() + returns + preparations + rests;
            if (needed > 0) Schema2CharacterRuntime.checkCombatCapacity(histories.get(entry.getKey()), needed);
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
        if (pickups == 0) return new GroundRecovery(0, 0, 0);
        UUID id = owner.characterId();
        boolean recovered = id.equals(healed) || recoversWithin(owner, elapsed);
        boolean needsCare = mayDrop || owner.hitPoints() == 0 && !recovered;
        Combatant actor = Schema2CombatRules.combatant(battle, id);
        boolean prone = actor.prone();
        if (command != null && id.equals(command.actorId()) && command.kind() == Kind.STAND_UP) prone = false;
        if (command != null && (id.equals(command.actorId()) && command.kind() == Kind.DROP_PRONE
                || id.equals(command.targetId()) && command.kind() == Kind.SHOVE_PRONE)
                || battle.meleeControl().contests().stream().anyMatch(contest -> contest.kind() == Kind.SHOVE_PRONE
                        && contest.outcome() == null && id.equals(contest.targetId()))) prone = true;
        boolean needsStanding = mayDrop || prone;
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

    void reserve(Schema2CombatHistory.History previous,Schema2CombatRules.Prepared prepared,
            Map<UUID,Schema2CharacterRuntime.History> histories,Map<UUID,Schema2CombatRules.Context> contexts,Schema2CombatRequest request) {
        try {
            Battle before=prepared.before(); Schema2CombatState.Command command=request.command();
            int suffix=prepared.requiredSuffixEvents(); boolean closing=command.kind()==Kind.CLOSE_SCENE;
            boolean completingMonsterRest = command.kind() == Kind.COMPLETE_MONSTER_REST;
            int remainingRests = activeMonsterRests(before) - (completingMonsterRest ? 1 : 0);
            int closeEvents=closing?0:1; // explicit terminal scene close
            if (!closing && request.spaceOwned()) closeEvents++; // explicit departure before close
            if (!closing && request.spaceOwned() && (command.kind() == Kind.TURN_UNDEAD
                    || before != null && before.monsters().stream().anyMatch(monster -> monster.turned() != null))) closeEvents++;
            if(!closing && !Schema2CombatRules.endCombat(command.kind()) && (before==null || before.status()==Schema2CombatState.Status.ACTIVE
                    || command.kind()==Kind.REENTER_COMBAT))closeEvents++;
            if(!closing && before!=null) {
                closeEvents += remainingRests;
                closeEvents+=(int)before.concentrationHolders().stream().map(ConcentrationHolder::actorId).distinct().count();
                closeEvents+=(int)before.environmentZones().stream().filter(z->z.endedOperationId()==null).count();
                closeEvents += (int) before.meleeControl().grapples().stream().filter(GrappleRelation::active).count();
                if (command.kind() == Kind.RELEASE_GRAPPLE) closeEvents--;
                if (command.kind() == Kind.GRAPPLE || before.meleeControl().contests().stream()
                        .anyMatch(contest -> contest.kind() == Kind.GRAPPLE && contest.outcome() == null)) closeEvents++;
                if(before.shields().stream().anyMatch(e->e.status()==EffectStatus.ACTIVE)
                        || before.readyPreparations().stream().anyMatch(r->r.status()==ReadyStatus.ARMED||r.status()==ReadyStatus.PREPARING))closeEvents+=histories.size();
            }
            if(Set.of(Kind.CAST,Kind.READY_SPELL,Kind.CREATE_ENVIRONMENT_ZONE,Kind.BEGIN_MONSTER_REST).contains(command.kind()))closeEvents++;
            if(Set.of(Kind.READY_ATTACK,Kind.READY_MOVE,Kind.READY_SPELL,Kind.DECLARE_SHIELD).contains(command.kind()))closeEvents+=histories.size();
            int remaining=command.kind()==Kind.MOVE?command.path().size():before==null||before.activeFlow()==null?0:
                    before.activeFlow().movements().stream().filter(m->m.status()==MovementStatus.PENDING).mapToInt(m->m.path().size()-m.cursor()).sum();
            var healthTargets = prepared.possibleHealthTargets();
            Map<UUID,GroundRecovery> recovery = new HashMap<>();
            int returnMovesBefore = 0;
            boolean preparingRecovery = false;
            UUID healed = null;
            int elapsed = command.kind() == Kind.EXPLORATION_ADVANCE_TIME ? command.seconds()
                    : command.kind() == Kind.EXPLORATION_MOVE || command.kind() == Kind.STAND_UP && before.status() == Status.EXPLORATION
                        || Schema2CombatRules.endCombat(command.kind()) ? 6 : 0;
            if (completingMonsterRest)
                elapsed = Schema2MonsterRestRules.secondsRemaining(before, command, Schema2SceneRoster.second(contexts));
            if (request.spaceOwned() && !closing && before != null) {
                VitalEffectKind healthKind = null;
                if (command.kind() == Kind.EXPLORATION_HEALTH) {
                    var direct = Schema2ExplorationRules.prepareHealth(contexts, before, command.targetId(), command.healthInput());
                    healthKind = direct.kind();
                    if (healthKind == VitalEffectKind.HEALING && health.resolve(direct.prepared(),
                            Collections.nCopies(direct.prepared().diceCount(), 1), null, null).state().hitPoints() > 0)
                        healed = command.targetId();
                }
                var potential = possibleDropOwners(before, command, contexts, healthKind);
                for (var entry : contexts.entrySet()) {
                    UUID id = entry.getKey();
                    var context = entry.getValue();
                    var plan = groundRecovery(before, context, command, elapsed, healed, potential.contains(id));
                    recovery.put(id, plan);
                    if (command.kind() == Kind.EXPLORATION_MOVE && plan.pickups() > 0)
                        returnMovesBefore += groundReturnMoves(before, context, null, null);
                    if (before.status() == Status.EXPLORATION && plan.pickups() > 0
                            && (command.kind() == Kind.STAND_UP && id.equals(command.actorId())
                            || command.kind() == Kind.EXPLORATION_HEALTH && id.equals(healed)
                                && context.character().hitPoints() == 0
                            || command.kind() == Kind.EXPLORATION_ADVANCE_TIME && recoversWithin(context.character(), elapsed)))
                        preparingRecovery = true;
                }
                closeEvents += recovery.values().stream().mapToInt(GroundRecovery::totalEvents).sum();
                // The current event accounts for the item it returns.
                if (command.kind() == Kind.RECOVER_DROPPED_ITEM) closeEvents--;
            }
            Schema2CombatHistory.checkReservedCapacity(previous,before,suffix+closeEvents,before==null?command.deployments().size()+command.monsterDeployments().size():before.combatants().size(),remaining,
                    Schema2ObservationRules.potentialGrowth(before, command, remaining));
            // The mandatory path may pass all optional reactions. Already accepted attacks/casts
            // still need their damage/healing and root exploration-time children before returning.
            Map<UUID,Integer> required=new HashMap<>();for(UUID id:histories.keySet())required.put(id,0);
            if(before!=null && before.activeFlow()!=null) {
                for(var attack:before.activeFlow().attacks())if(attack.status()!=AttackStatus.RESOLVED)required.merge(attack.targetId(),1,Integer::sum);
                for(var cast:before.activeFlow().casts())if(cast.status()==CastStatus.PENDING)for(UUID target:cast.targets())required.merge(target,1,Integer::sum);
                if(before.status()==Schema2CombatState.Status.EXPLORATION)for(UUID id:histories.keySet())required.merge(id,1,Integer::sum);
            }
            if (elapsed > 0) {
                for (UUID id : healthTargets) required.merge(id, 1, Integer::sum);
            } else if (command.kind() == Kind.EXPLORATION_HEALTH) {
                required.merge(command.targetId(), 1, Integer::sum);
            } else if (!completingMonsterRest) {
                for (UUID id : healthTargets) required.merge(id, 2, Integer::sum);
            }
            recovery.forEach((id, plan) -> required.merge(id, plan.pickups(), Integer::sum));
            // Time and standing write one clock child for every rule character in the scene.
            int recoveryPreparations = recovery.values().stream().mapToInt(GroundRecovery::preparations).sum();
            int returnMoves = recovery.values().stream().mapToInt(GroundRecovery::returnMoves).sum();
            boolean settlingRecovery = completingMonsterRest || preparingRecovery || command.kind() == Kind.RECOVER_DROPPED_ITEM
                    || command.kind() == Kind.EXPLORATION_MOVE && returnMoves < returnMovesBefore;
            if (returnMoves > 0) {
                requireGroundReturnTime(contexts.values(), Schema2SceneRoster.second(contexts), elapsed + 6 * returnMoves);
            }
            boolean stillNeedsCeasefire = !Schema2CombatRules.endCombat(command.kind())
                    && (before == null || before.status() == Status.ACTIVE || command.kind() == Kind.REENTER_COMBAT);
            int movementAndCeasefire = returnMoves + (stillNeedsCeasefire ? 1 : 0);
            for(var entry:histories.entrySet()) {
                // In exploration, recovery can use the generic combat headroom. Leaving and
                // closing write scene events only, and ongoing monster rests keep their own headroom.
                int closure=closing?0:Math.max(settlingRecovery ? 0 : CHARACTER_CLOSURE_EVENTS, movementAndCeasefire)
                        +remainingRests
                        +(command.kind()==Kind.BEGIN_MONSTER_REST?1:0);
                Schema2CharacterRuntime.checkCombatCapacity(entry.getValue(),required.get(entry.getKey())+closure+recoveryPreparations);
            }
        } catch (Schema2RuntimeFactsException|IllegalArgumentException exhausted) { throw rejected("S2_COMBAT_CAPACITY"); }
    }

    private static IllegalArgumentException rejected(String code) { return new IllegalArgumentException(code); }
}
