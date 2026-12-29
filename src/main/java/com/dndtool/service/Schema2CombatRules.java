package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2RulesBinding;
import com.dndtool.service.Schema2CharacterRuntime.*;
import com.dndtool.service.Schema2InitialCharacterPlanService.InitialPlan;
import com.dndtool.service.Schema2CombatState.Command;
import com.dndtool.service.Schema2CombatState.Stage;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import static com.dndtool.module.composition.Schema2CompositionKernel.*;
import static com.dndtool.service.Schema2CombatState.*;

/** Ordinary combat consumer. All preflight is pure and precedes the first die. */
public final class Schema2CombatRules {
    static final String SECOND_WIND_ROLL = "SECOND_WIND_HEALING";
    public static final int MAX_COMBATANTS = 64, MAX_FLOWS = 128, MAX_PATH = 64;
    // A full stable recovery and the six seconds needed to stop fighting.
    private static final int COMBAT_HEADROOM_SECONDS = 4 * 3600 + 6;
    private static final Set<String> UNAVAILABLE_MONSTER_ATTACK = Set.of(
            "ACTION_FLOW_LIMIT_EXCEEDED", "ACTION_FLOW_RESERVATION_INSUFFICIENT", "S2_COMBAT_ACTION_UNAVAILABLE",
            "S2_COMBAT_ACTOR_INACTIVE", "S2_COMBAT_TARGET_UNKNOWN", "S2_COMBAT_TOTAL_COVER",
            "S2_COMBAT_OUT_OF_REACH", "S2_COMBAT_OUT_OF_RANGE", "S2_HEALTH_DEAD", "S2_HEALTH_REST_ACTIVE",
            "S2_HEALTH_COMMAND", "S2_HEALTH_TIME_CAPACITY", "S2_TURN_UNDEAD_ACTION");
    public enum RangedDistance { NORMAL, LONG, OUT_OF_RANGE }

    public static RangedDistance rangedDistance(int distanceFeet, int normalRangeFeet, int longRangeFeet) {
        if (distanceFeet <= normalRangeFeet) return RangedDistance.NORMAL;
        return distanceFeet <= longRangeFeet ? RangedDistance.LONG : RangedDistance.OUT_OF_RANGE;
    }
    public record SceneGrid(int width, int height) {
        static final SceneGrid STANDALONE = new SceneGrid(0, 0);
        public SceneGrid {
            if (width < 0 || height < 0 || (width == 0) != (height == 0) || width > 10001 || height > 10001)
                throw invalid("S2_COMBAT_GRID");
        }
        boolean contains(Position position) { return contains(position.x(), position.y()); }
        boolean contains(int x, int y) {
            return width == 0 ? x >= -10000 && x <= 10000 && y >= -10000 && y <= 10000
                    : x >= 0 && x < width && y >= 0 && y < height;
        }
    }
    public record Context(ProductionSchema2Projection material, InitialPlan initial, State character, long sceneSecond,
            SceneGrid sceneGrid) {
        public Context(ProductionSchema2Projection material, InitialPlan initial, State character) {
            this(material, initial, character, Schema2SpellRules.second(character));
        }
        public Context(ProductionSchema2Projection material, InitialPlan initial, State character, long sceneSecond) {
            this(material, initial, character, sceneSecond, SceneGrid.STANDALONE);
        }
        Context after(State state, int seconds) {
            return new Context(material, initial, state, Math.addExact(sceneSecond, seconds), sceneGrid);
        }
    }
    /** Supplies the same scene facts to a view even when the character roster is empty. */
    public static Map<UUID, Context> sceneRoster(Map<UUID, Context> characters, ProductionSchema2Projection material,
            long sceneSecond, SceneGrid grid) {
        Objects.requireNonNull(material);
        Objects.requireNonNull(grid);
        Schema2ExplorationRules.requireSceneTime(sceneSecond, 0);
        return new Schema2SceneRoster(characters, material, sceneSecond, grid);
    }

    /** An action has at most one specialized plan, produced after the common checks. */
    private sealed interface ActionPlan {
        record Melee(Schema2MeleeControlRules.ContestPlan value) implements ActionPlan { }
        record Opening(Schema2EncounterOpeningRules.Plan value) implements ActionPlan { }
        record Channel(Schema2ChannelDivinityRules.Plan value) implements ActionPlan { }
        record Health(Schema2CharacterHealthRules.PreparedHealth value) implements ActionPlan { }
        record Time(Schema2ExplorationRules.TimePlan value) implements ActionPlan { }
    }

    public static final class Prepared {
        private final UUID operationId, combatId, campaignId;
        private final Map<UUID,Context> roster;
        private final Battle before;
        private final Command command;
        private final ActionPlan plan;
        private Prepared(UUID operationId, UUID combatId, UUID campaignId, Map<UUID,Context> roster, Battle before, Command command) {
            this(operationId, combatId, campaignId, roster, before, command, null);
        }
        private Prepared(UUID operationId, UUID combatId, UUID campaignId, Map<UUID,Context> roster, Battle before,
                Command command, ActionPlan plan) {
            this.operationId = operationId; this.combatId = combatId; this.campaignId = campaignId;
            this.roster = roster instanceof Schema2SceneRoster ? roster : Map.copyOf(roster); this.before = before; this.command = command;
            this.plan = plan;
        }
        private Prepared with(ActionPlan plan) {
            return new Prepared(operationId, combatId, campaignId, roster, before, command, plan);
        }
        Schema2ExplorationRules.TimePlan explorationTime() {
            return ((ActionPlan.Time) plan).value();
        }
        /** Only these plans guarantee exactly one clock child per member in roster order. */
        boolean clockChildrenOnly() {
            return plan instanceof ActionPlan.Time || endCombat(command.kind());
        }

        /** Deterministic time known before resolution. A turn change can also finish a round. */
        int plannedSeconds() {
            if (plan instanceof ActionPlan.Time time) return time.value().seconds();
            if (endCombat(command.kind())) return 6;
            if (command.kind() == Kind.COMPLETE_MONSTER_REST)
                return Schema2MonsterRestRules.secondsRemaining(before, command, Schema2SceneRoster.second(roster));
            return 0;
        }

        int elapsedSeconds(Resolution result) {
            return result.healthChanges().stream().filter(HealthChange::timeAdvance)
                    .mapToInt(HealthChange::seconds).max().orElseGet(() ->
                            result.facts().stream().anyMatch(fact -> "ROUND_TIME_ADVANCED".equals(fact.kind()))
                                    ? 6 : plannedSeconds());
        }

        Schema2CharacterHealthRules.PreparedHealth explorationHealth() {
            return ((ActionPlan.Health) plan).value();
        }
        public Battle before() { return before; }
        public Command command() { return command; }
        public int requiredSuffixEvents() {
            if(command.kind()==Kind.BEGIN_MONSTER_REST)return 1;
            if (Schema2MeleeControlRules.replacesAttack(command.kind())
                    || command.kind() == Kind.RELEASE_GRAPPLE && before.activeFlow() != null
                        && before.activeFlow().frames().getFirst().kind() == FrameKind.GRAPPLE_CONTEST) return 1;
            var actions=new Schema2ActionFlowRules(new Schema2CombatRules());
            if (command.kind() == Kind.RELEASE_GRAPPLE && before.activeFlow() != null)
                return actions.mandatorySuffix(roster, before, command) + 1;
            if(Schema2SaveDamageRules.handles(before,command)) {
                var batch=before==null?null:before.saveDamageBatches().stream().filter(v->v.frameKey().equals(command.leafKey())).findFirst().orElse(null);
                return (command.kind()==Kind.MONSTER_BREATH?1:0)+(batch!=null&&batch.spellSource()!=null?actions.spellBatchAfterCost(roster,before,command.actorId()):actions.batchAfterCost(roster,before,command.actorId()));
            }
            return Schema2ActionFlowRules.handles(command.kind())?actions.mandatorySuffix(roster,before,command):0;
        }
        public Set<UUID> possibleHealthTargets() {
            if (command.kind() == Kind.CREATE_ENVIRONMENT_ZONE || command.kind() == Kind.END_ENVIRONMENT_ZONE
                    || command.kind() == Kind.BEGIN_MONSTER_REST) return Set.of();
            if (command.kind() == Kind.EXPLORATION_HEALTH) return Set.of(command.targetId());
            if (plan instanceof ActionPlan.Channel channel) return channel.value().changes().stream().map(HealthChange::characterId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (command.kind() == Kind.SECOND_WIND || command.kind() == Kind.ACTION_SURGE) return Set.of(command.actorId());
            if (clockChildrenOnly() || Schema2SaveDamageRules.handles(before, command)
                    || Schema2ActionFlowRules.handles(command.kind()) || Schema2MonsterRestRules.handles(command.kind())
                    || worldCommand(command.kind())) return Set.copyOf(roster.keySet());
            if (command.kind() == Kind.WITHDRAW) return roster.keySet().stream()
                    .filter(id -> !id.equals(command.actorId())).collect(java.util.stream.Collectors.toUnmodifiableSet());
            if(command.kind()==Kind.START)return roster.entrySet().stream().filter(e->e.getValue().character().hitPoints()==0&&!e.getValue().character().health().dead()&&!e.getValue().character().health().stable()).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toUnmodifiableSet());
            if(command.kind()==Kind.END_TURN)return before.activeOrdinal()+1==before.initiative().size()?Set.copyOf(roster.keySet()):roster.containsKey(before.initiative().get(before.activeOrdinal()+1).characterId())?Set.of(before.initiative().get(before.activeOrdinal()+1).characterId()):Set.of();
            return Set.of();
        }
    }
    private final Schema2CharacterProgressionRules growth = new Schema2CharacterProgressionRules();
    private final Schema2CharacterRestRules rests = new Schema2CharacterRestRules();
    private final Schema2CharacterEquipmentRules equipment = new Schema2CharacterEquipmentRules();
    private final Schema2CharacterHealthRules health = new Schema2CharacterHealthRules();
    private final Schema2SpellRules spells = new Schema2SpellRules();
    private final Schema2MeleeControlRules melee = new Schema2MeleeControlRules();
    private final Predicate<Context> checkedCharacter;

    public Schema2CombatRules() { this(context -> false); }

    Schema2CombatRules(Predicate<Context> checkedCharacter) {
        this.checkedCharacter = Objects.requireNonNull(checkedCharacter);
    }

    static boolean placementCommand(Command command) {
        return command.kind() == Kind.OPEN_SCENE || command.kind() == Kind.SET_SCENE_ROSTER
                || command.kind() == Kind.CLOSE_SCENE && command.actorId() == null;
    }

    Resolution place(ProductionSchema2Projection material, UUID operationId, UUID sceneId, UUID campaignId,
            Map<UUID,Context> dependencies, Battle before, Command command, Map<UUID,CampaignDomainEngine.MonsterArrival> arriving) {
        uuid(operationId); uuid(sceneId); uuid(campaignId);
        if (!placementCommand(command) || operationId.equals(campaignId) || sceneId.equals(campaignId)
                || operationId.equals(sceneId) && command.kind() != Kind.OPEN_SCENE)
            throw invalid("S2_COMBAT_COMMAND");
        boolean opening = command.kind() == Kind.OPEN_SCENE;
        boolean closing = command.kind() == Kind.CLOSE_SCENE;
        Command intent = opening ? Command.openScene(command.deployments(), command.monsterDeployments())
                : closing ? Command.action(Kind.CLOSE_SCENE, null)
                : Command.sceneRoster(command.deployments(), command.monsterDeployments());
        if (!intent.equals(command) || opening != (before == null))
            throw invalid("S2_COMBAT_COMMAND");
        if (before != null) {
            validateState(before);
            if (!before.combatId().equals(sceneId) || !before.campaignId().equals(campaignId))
                throw invalid("ACTION_FLOW_TARGET_MISMATCH");
            Schema2ExplorationRules.requireExploration(before);
            if (closing && (!before.combatants().isEmpty() || !before.concentrationHolders().isEmpty()
                    || before.environmentZones().stream().anyMatch(z -> z.endedOperationId() == null)))
                throw invalid("S2_SCENE_OBLIGATIONS_PENDING");
        }
        validateContexts(campaignId, dependencies);
        var oldActors = new HashMap<UUID,Combatant>();
        var oldMonsters = new HashMap<UUID,MonsterInstance>();
        if (before != null) {
            before.combatants().forEach(actor -> oldActors.put(actor.characterId(), actor));
            before.monsters().forEach(monster -> oldMonsters.put(monster.monsterId(), monster));
        }
        Set<UUID> ids = new HashSet<>(), dependencyIds = new HashSet<>(oldActors.keySet());
        dependencyIds.removeAll(oldMonsters.keySet());
        Set<Position> cells = new HashSet<>();
        List<Combatant> actors = new ArrayList<>();
        List<MonsterInstance> monsters = new ArrayList<>();
        for (Deployment deployment : command.deployments().stream()
                .sorted(Comparator.comparing(Deployment::characterId, Schema2CombatHistory.UUID_ORDER)).toList()) {
            UUID id = deployment.characterId();
            if (!ids.add(id) || !cells.add(deployment.position()) || !dependencies.containsKey(id) || oldMonsters.containsKey(id))
                throw invalid("S2_COMBAT_DEPLOYMENT");
            dependencyIds.add(id);
            actors.add(placedActor(oldActors.get(id), id, deployment.position(), deployment.side(),
                    dependencies.get(id).character().hitPoints() == 0));
        }
        Set<UUID> arrived = new HashSet<>();
        for (MonsterDeployment deployment : command.monsterDeployments().stream()
                .sorted(Comparator.comparing(MonsterDeployment::monsterId, Schema2CombatHistory.UUID_ORDER)).toList()) {
            UUID id = deployment.monsterId();
            if (!ids.add(id) || !cells.add(deployment.position()) || dependencies.containsKey(id))
                throw invalid("S2_COMBAT_DEPLOYMENT");
            MonsterInstance instance = oldMonsters.get(id);
            boolean arrivingProne = false;
            if (instance == null) {
                var arrival = arriving.get(id);
                if (arrival == null) throw invalid("S2_COMBAT_DEPLOYMENT");
                instance = arrival.instance();
                arrivingProne = arrival.prone();
                arrived.add(id);
            }
            MonsterInstance initial = Schema2MonsterRules.initial(material, deployment);
            if (!id.equals(instance.monsterId()) || !deployment.monster().equals(instance.monster())
                    || instance.hitPoints() < 0 || instance.hitPoints() > initial.hitPoints() || !Schema2MonsterRules.validHealth(instance)
                    || !initial.actionUses().stream().map(MonsterActionUse::action).toList()
                        .equals(instance.actionUses().stream().map(MonsterActionUse::action).toList()))
                throw invalid("S2_COMBAT_DEPLOYMENT");
            monsters.add(instance);
            actors.add(placedActor(oldActors.get(id), id, deployment.position(), deployment.side(), arrivingProne));
        }
        if (!arrived.equals(arriving.keySet()) || !dependencyIds.equals(dependencies.keySet())
                || ids.size() > MAX_COMBATANTS || command.deployments().size() > Schema2CombatHistory.MAX_CHARACTER_MEMBERS)
            throw invalid("S2_COMBAT_DEPLOYMENT");
        if (before != null) requireDeparturesSafe(before, ids, dependencies);
        Battle after = opening
                ? new Battle(sceneId, campaignId, combatRule(material), Status.EXPLORATION, 1, 1, 0, 0, actors,
                        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                        List.of(), monsters, List.of(), List.of())
                : new Battle(sceneId, campaignId, before.combatRule(), closing ? Status.ENDED : Status.EXPLORATION,
                        before.round(), before.turnNumber(), 0, before.version() + 1, actors, List.of(), before.flows(),
                        before.ongoingEffects(), before.readyPreparations(), before.triggerFacts(), before.shields(),
                        before.concentrationHolders(), before.environmentZones(), before.suppressionCauses(),
                        monsters, before.saveDamageBatches(), before.monsterRests(),before.meleeControl(),before.observation(), before.handoff());
        after = Schema2ObservationRules.refresh(before, after);
        validateState(after);
        return new Resolution(after, List.of(), List.of(), List.of(new CombatFact(command.kind().name(), null, sceneId, null)));
    }

    private static Combatant placedActor(Combatant existing, UUID id, Position position, int side, boolean prone) {
        if (existing != null) {
            if (!existing.position().equals(position) || existing.side() != side) throw invalid("S2_COMBAT_DEPLOYMENT");
            return existing;
        }
        return new Combatant(id, position, side, 0, 0, true, 0, 0, false, false, null, prone, false);
    }

    private static void requireDeparturesSafe(Battle battle, Set<UUID> remaining, Map<UUID,Context> roster) {
        boolean rosterChanged = !remaining.equals(battle.combatants().stream().map(Combatant::characterId)
                .collect(java.util.stream.Collectors.toSet()));
        if (battle.combatants().stream().anyMatch(actor -> actor.prone() && !remaining.contains(actor.characterId())
                    && roster.containsKey(actor.characterId()) && !roster.get(actor.characterId()).character().health().dead())
                || battle.ongoingEffects().stream().anyMatch(e -> e.status() == EffectStatus.ACTIVE
                    && (!remaining.contains(e.casterId()) || !remaining.containsAll(e.targets())))
                || battle.concentrationHolders().stream().anyMatch(h -> !remaining.contains(h.actorId()))
                || rosterChanged && (battle.shields().stream().anyMatch(s -> s.status() == EffectStatus.ACTIVE)
                    || battle.readyPreparations().stream().anyMatch(r -> Set.of(ReadyStatus.PREPARING, ReadyStatus.ARMED).contains(r.status())))
                || remaining.isEmpty() && battle.environmentZones().stream().anyMatch(z -> z.endedOperationId() == null)
                || battle.monsterRests().stream().anyMatch(r -> r.status() == MonsterRestStatus.ACTIVE && !remaining.contains(r.monsterId())))
            throw invalid("S2_SCENE_OBLIGATIONS_PENDING");
        if (!Schema2TurnUndeadRules.departuresSafe(battle, remaining)) throw invalid("S2_SCENE_OBLIGATIONS_PENDING");
    }

    public Prepared preflight(UUID operationId, UUID combatId, UUID campaignId, Map<UUID,Context> roster, Battle before, Command command) {
        return preflight(operationId, combatId, campaignId, roster, before, command, null, null);
    }

    /** Checks candidate eligibility using the actor's view of positions. It cannot authorize execution. */
    public void preflightCandidate(UUID operationId, Map<UUID,Context> roster, Battle before, Command command,
            Set<UUID> knownPositions) {
        Objects.requireNonNull(knownPositions);
        preflight(operationId, before.combatId(), before.campaignId(), roster, before, command,
                candidatePositions(before, knownPositions), null);
    }

    private static Set<UUID> candidatePositions(Battle battle, Set<UUID> known) {
        return battle.combatants().stream().allMatch(actor -> known.contains(actor.characterId())) ? null : known;
    }

    /** One scene per view. Only the checks independent of the command and audience are shared. */
    public final class SceneCandidates {
        private final Map<UUID, Context> roster;
        private final Battle battle;
        private boolean sceneChecked;

        private SceneCandidates(Map<UUID, Context> roster, Battle battle) {
            this.roster = roster instanceof Schema2SceneRoster
                    ? new Schema2SceneRoster(roster, Schema2SceneRoster.material(roster),
                            Schema2SceneRoster.second(roster), Schema2SceneRoster.grid(roster))
                    : Map.copyOf(roster);
            this.battle = battle;
        }

        public Map<UUID, Context> roster() { return roster; }
        public Battle battle() { return battle; }
        public CastCandidates casts(Set<UUID> known) { return new CastCandidates(this, known); }

        public void check(Command command) { check(command, null); }

        private void check(Command command, Set<UUID> positions) {
            // A projection must never hand a caller an executable plan.
            preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster, battle, command, positions, this);
        }
    }

    public SceneCandidates sceneCandidates(Map<UUID, Context> roster, Battle battle) {
        return new SceneCandidates(roster, battle);
    }

    /** Every spell list retains its own immutable audience, including remembered positions. */
    public final class CastCandidates {
        private final SceneCandidates scene;
        private final Set<UUID> positions;

        private CastCandidates(SceneCandidates scene, Set<UUID> known) {
            this.scene = scene;
            positions = known == null ? null : candidatePositions(scene.battle, Set.copyOf(known));
        }

        public void check(UUID actor, CastInput cast) {
            scene.check(Command.cast(actor, cast), positions);
        }
    }

    public CastCandidates castCandidates(Map<UUID, Context> roster, Battle battle, Set<UUID> knownPositions) {
        return sceneCandidates(roster, battle).casts(knownPositions);
    }

    /** Projects targets from a verified scene using the ordinary monster attack command checks. */
    public List<UUID> monsterAttackTargets(Map<UUID, Context> roster, Battle battle, EntryIdentity action) {
        UUID source = battle.activeActor();
        if (battle.status() != Status.ACTIVE || battle.activeFlow() != null || source == null
                || !Schema2MonsterRules.isMonster(battle, source)) return List.of();
        Combatant attacker = combatant(battle, source);
        var flowRules = new Schema2ActionFlowRules(this);
        List<UUID> targets = new ArrayList<>();
        for (Combatant defender : battle.combatParticipants()) {
            if (defender.side() == attacker.side()) continue;
            Command command = Command.monsterAttack(source, defender.characterId(), action);
            try {
                requireCommandAvailable(roster, battle, command, null);
                flowRules.prepare(roster, battle, command, null);
                targets.add(defender.characterId());
            } catch (IllegalArgumentException unavailable) {
                String code = unavailable.getMessage();
                if (code == null || !UNAVAILABLE_MONSTER_ATTACK.contains(code)) throw unavailable;
            }
        }
        return List.copyOf(targets);
    }

    static boolean positionKnown(Set<UUID> knownPositions, UUID subject) {
        return knownPositions == null || knownPositions.contains(subject);
    }

    private Prepared preflight(UUID operationId, UUID combatId, UUID campaignId, Map<UUID,Context> roster,
            Battle before, Command command, Set<UUID> knownPositions, SceneCandidates candidates) {
        uuid(operationId); uuid(combatId); uuid(campaignId);
        if (operationId.equals(combatId) || operationId.equals(campaignId) || combatId.equals(campaignId)) throw invalid("S2_COMBAT_IDENTITY");
        if (roster == null || command == null || roster.isEmpty() && !(roster instanceof Schema2SceneRoster) && command.kind() != Kind.SET_OBSERVATION_CELL || roster.size() > MAX_COMBATANTS) throw invalid("S2_COMBAT_ROSTER");
        if (placementCommand(command)) throw invalid("S2_COMBAT_COMMAND");
        boolean checkScene = candidates == null || !candidates.sceneChecked;
        if (checkScene) validateContexts(campaignId, roster);
        validateCommand(command);
        if (before != null) {
            if (checkScene) {
                validateState(before);
                if (!before.combatId().equals(combatId) || !before.campaignId().equals(campaignId))
                    throw invalid("ACTION_FLOW_TARGET_MISMATCH");
                if (!roster.isEmpty() || roster instanceof Schema2SceneRoster) {
                    Schema2MonsterRules.validate(roster,before);
                    validateAttackAllowances(roster,before);
                    validateOngoing(roster,before);
                    Schema2MeleeControlRules.validateActive(before, roster);
                    Schema2TurnUndeadRules.validateFrozen(roster, before);
                }
                if (candidates != null) candidates.sceneChecked = true;
            }
            requireCommandAvailable(roster, before, command, knownPositions);
        } else if (command.kind() != Kind.START) throw invalid("S2_COMBAT_NOT_FOUND");
        Prepared prepared = new Prepared(operationId, combatId, campaignId, roster, before, command);
        if (Schema2ChannelDivinityRules.handles(command.kind()))
            return prepared.with(new ActionPlan.Channel(
                    Schema2ChannelDivinityRules.prepare(operationId, roster, before, command, knownPositions)));
        if (Schema2MeleeControlRules.handles(command.kind()))
            return prepared.with(new ActionPlan.Melee(melee.prepare(operationId, roster, before, command, knownPositions)));
        if (command.kind() == Kind.EXPLORATION_HEALTH) {
            requireWorldShape(prepared);
            var direct = Schema2ExplorationRules.prepareHealth(prepared.roster, before, command.targetId(), command.healthInput());
            if (before.flows().size() >= MAX_FLOWS) throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
            return prepared.with(new ActionPlan.Health(direct));
        }
        // The minimum branch checks every deterministic dependency and permitted future boundary.
        if (worldCommand(command.kind()) || explorationPosture(before, command.kind()))
            prepared = prepareWorld(prepared);
        else preflightIntent(prepared, knownPositions);
        if (Schema2ObservationRules.openingHide(command.kind())) {
            Battle basis = before == null ? startingBattle(prepared) : before;
            return prepared.with(new ActionPlan.Opening(
                    Schema2EncounterOpeningRules.prepare(roster, basis, command, operationId)));
        }
        return prepared;
    }

    private void requireCommandAvailable(Map<UUID, Context> roster, Battle battle, Command command, Set<UUID> knownPositions) {
        Kind kind = command.kind();
        if (battle.status() == Status.ENDED) throw invalid("S2_COMBAT_ENDED");
        if (battle.status() == Status.EXPLORATION && kind != Kind.SET_OBSERVATION_CELL && kind != Kind.SET_SCENE_EXIT
                && kind != Kind.RECOVER_DROPPED_ITEM && !Schema2MonsterRules.changesDisposition(kind) && !worldCommand(kind)
                && !explorationPosture(battle, kind) && !Schema2MonsterRestRules.handles(kind)
                && kind != Kind.CAST && kind != Kind.END_CONCENTRATION && !Schema2ActionFlowRules.continuation(kind))
            throw invalid("S2_COMBAT_REQUIRED");
        if (!Schema2CombatHistory.versionFits(battle.version(), 1)) throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
        boolean continuation = Schema2ActionFlowRules.continuation(kind) || kind == Kind.CHOOSE_MELEE_DEFENSE;
        if (battle.activeFlow() != null && !continuation && kind != Kind.RELEASE_GRAPPLE) throw invalid("ACTION_FLOW_BUSY");
        if (battle.activeFlow() == null && continuation) throw invalid("ACTION_FLOW_TARGET_MISMATCH");
        if (kind == Kind.START) throw invalid("S2_COMBAT_EXISTS");
        if (battle.status() == Status.ACTIVE) {
            if (battle.captive(command.actorId())) throw invalid("S2_COMBAT_ACTOR_INACTIVE");
            if (battle.captive(command.targetId())) throw invalid("S2_COMBAT_TARGET_UNKNOWN");
        }
        Schema2TurnUndeadRules.requireCommand(this, roster, battle, command, knownPositions);
    }

    public Resolution resolve(Prepared prepared, IntUnaryOperator dice) {
        Objects.requireNonNull(prepared); Objects.requireNonNull(dice);
        return executeWithHandoff(prepared, new Draws(dice));
    }

    /** Conservative finite command frontier, including explicit opportunity decisions and owner returns. */
    public int requiredSuffixEvents(Prepared prepared) {
        return prepared.requiredSuffixEvents();
    }

    /** Rebuilds from the original dependencies and retained dice; never calls a random source. */
    public void verify(UUID operationId, UUID combatId, UUID campaignId, Map<UUID,Context> roster,
            Battle before, Command command, Resolution saved) {
        if (saved == null) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        Prepared prepared = preflight(operationId,combatId,campaignId,roster,before,command);
        Draws draws = new Draws(saved.rolls());
        Resolution rebuilt = executeWithHandoff(prepared, draws);
        draws.complete();
        if (!rebuilt.equals(saved)) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
    }

    private Resolution executeWithHandoff(Prepared prepared, Draws dice) {
        Resolution result = execute(prepared, dice);
        Battle after = Schema2CombatHandoffRules.withHandoff(result.after(),
                Schema2CombatHandoffRules.transition(prepared.before, result.after(), prepared.command, prepared.operationId));
        if (after == result.after()) return result;
        validateState(after);
        return new Resolution(after, result.healthChanges(), result.rolls(), result.facts(),
                result.ammunitionUses(), result.turnUndeadSaves(), result.explorationMovement());
    }

    private void validateContexts(UUID campaign, Map<UUID,Context> roster) {
        Schema2RulesBinding common = null;
        Long second = null;
        SceneGrid grid = null;
        for (var entry : roster.entrySet()) {
            uuid(entry.getKey()); Context context = Objects.requireNonNull(entry.getValue());
            State character = context.character(); InitialPlan initial = context.initial();
            if (context.material() == null || character == null || initial == null || !entry.getKey().equals(character.characterId())
                    || !campaign.equals(character.campaignId()) || !campaign.equals(initial.campaignId())
                    || !character.characterId().equals(initial.characterId()) || !character.identity().equals(initial.character().identity()))
                throw invalid("S2_COMBAT_CHARACTER_BINDING");
            Schema2RulesBinding binding = Schema2RulesBinding.from(context.material());
            initial.character().binding().verify(context.material());
            if (common != null && !common.equals(binding)) throw invalid("S2_COMBAT_RULE_BINDING");
            common = binding;
            if (context.sceneSecond() < 0 || context.sceneSecond() > Schema2CharacterRestRules.MAX_MINUTE * 60
                    || second != null && second != context.sceneSecond()) throw invalid("S2_COMBAT_CLOCK_MISMATCH");
            second = context.sceneSecond();
            if (context.sceneGrid() == null || grid != null && !grid.equals(context.sceneGrid()))
                throw invalid("S2_COMBAT_GRID");
            grid = context.sceneGrid();
            // Only the same immutable state, initial plan and projection already checked by
            // the history owner can supply these four checks. Scene-specific gates always run.
            if (!checkedCharacter.test(context)) {
                growth.validateState(context.material(), character);
                rests.validateState(context.material(), character);
                equipment.validateState(context.material(), character);
                health.validateState(character);
            }
            Schema2CharacterEquipmentRules.requireCompleteScope(context.material(),character);
            Schema2CharacterEquipmentRules.requireNoUnownedEffects(context.material(),character);
            if (character.rest().active() != null) throw invalid("S2_COMBAT_REST_ACTIVE");
            combatRule(context.material());
            // The roster needs the movement rules to exist. The actual speed depends on the
            // current equipment and is derived when an action needs it.
            var sources = initial.character().sources();
            Schema2CharacterEquipmentRules.validateWalkingSpeed(context.material(), sources.race(), sources.subrace());
            for (EquipmentItem item : character.equipment())
                if (preparedItem(item) && weaponKind(itemDefinition(context, item).kind())) weapon(context, item.itemId());
        }
    }

    private void validateCommand(Command command) {
        if (Schema2MonsterRules.changesDisposition(command.kind())) {
            uuid(command.actorId());
            if (!command.equals(Command.action(command.kind(), command.actorId()))) throw invalid("S2_COMBAT_COMMAND");
            return;
        }
        if (command.kind() == Kind.RECOVER_DROPPED_ITEM) {
            if (!command.equals(Command.recoverDroppedItem(command.actorId(), command.itemId())))
                throw invalid("S2_COMBAT_COMMAND");
            return;
        }
        if (Schema2CombatHandoffRules.handles(command.kind())) {
            if (!Schema2CombatHandoffRules.validCommand(command)) throw invalid("S2_COMBAT_COMMAND");
            if (command.actorId() != null) uuid(command.actorId());
            return;
        }
        if (command.kind() == Kind.SET_OBSERVATION_CELL) {
            if (command.observationCell() == null || !command.equals(Command.setObservationCell(command.observationCell())))
                throw invalid("S2_OBSERVATION_CELL");
            return;
        }
        if (command.observationCell() != null) throw invalid("S2_COMBAT_COMMAND");
        if (command.opening() != null && !Schema2ObservationRules.openingHide(command.kind())) throw invalid("S2_COMBAT_COMMAND");
        for(UUID id:Arrays.asList(command.actorId(),command.targetId(),command.itemId(),command.flowKey(),command.leafKey(),command.windowKey(),command.opportunityKey(),command.readyKey(),command.zoneKey()))if(id!=null)uuid(id);
        if (Schema2ChannelDivinityRules.handles(command.kind())) {
            if (!Schema2ChannelDivinityRules.validCommand(command)) throw invalid("S2_COMBAT_COMMAND");
            return;
        }
        if (Schema2SneakAttackRules.decision(command.kind())) {
            if (!Schema2SneakAttackRules.validCommand(command)) throw invalid("S2_COMBAT_COMMAND");
            return;
        }
        MonsterAttackInput monsterAttack = command.monsterAttackInput();
        if (command.kind() == Kind.MONSTER_ATTACK) {
            if (monsterAttack == null || command.actorId() == null || command.targetId() == null
                    || !command.equals(Command.monsterAttack(command.actorId(), command.targetId(), monsterAttack.action())))
                throw invalid("S2_MONSTER_ATTACK_COMMAND");
        } else if (monsterAttack != null && (command.kind() != Kind.DECLARE_OPPORTUNITY_ATTACK || command.actorId() == null
                || !command.equals(Command.monsterOpportunityAttack(command.actorId(), monsterAttack.action(),
                        command.flowKey(), command.leafKey(), command.windowKey(), command.opportunityKey()))))
            throw invalid("S2_MONSTER_ATTACK_COMMAND");
        if (Schema2MeleeControlRules.handles(command.kind())) {
            Schema2MeleeControlRules.validateCommand(command);
            return;
        }
        if (command.meleeInput() != null || command.dragInput() != null && command.kind() != Kind.MOVE)
            throw invalid("S2_COMBAT_COMMAND");
        if(Schema2SaveDamageRules.handles(null,command)||Schema2MonsterRestRules.handles(command.kind())||Schema2ActionFlowRules.handles(command.kind())||worldCommand(command.kind()))return;
        boolean start=command.kind()==Kind.START;
        if((start?command.actorId()!=null:command.actorId()==null)||command.targetId()!=null||command.itemId()!=null||!command.path().isEmpty()
                ||(start?command.deployments().isEmpty():!command.deployments().isEmpty())||(!start&&!command.tieBreakOrder().isEmpty())
                ||command.flowKey()!=null||command.leafKey()!=null||command.windowKey()!=null||command.opportunityKey()!=null||command.castInput()!=null
                ||command.readyInput()!=null||command.readyKey()!=null||command.zoneInput()!=null||command.zoneKey()!=null||command.healthInput()!=null||command.seconds()!=0||command.breathInput()!=null||command.monsterRestInput()!=null||(!start&&!command.monsterDeployments().isEmpty()))throw invalid("S2_COMBAT_COMMAND");
    }

    /** Checks the rule-only combat dependencies of the current character and deployment entry points. */
    public static void validateFrozenSupport(ProductionSchema2Projection material) {
        combatRule(material);
        for (FinalRule row : material.projection().rules())
            if (row instanceof FinalItem item && item.enabled() && weaponKind(item.definition().kind()))
                weaponProfile(material, item.definition());
        Schema2MonsterRules.validateFrozenSupport(material);
    }

    private static RuleIdentity combatRule(ProductionSchema2Projection material) {
        var rows = material.index().enabled(FinalCombat.class).toList();
        if (rows.size() != 1 || !rows.getFirst().definition().algorithm().equals("SRD_2014_COMBAT_V1")) throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");
        return rows.getFirst().identity();
    }
    int speed(Context context) {
        return equipment.walkingSpeed(context.material(), context.initial(), context.character());
    }
    private static ItemDefinition itemDefinition(Context context, EquipmentItem instance) {
        return itemDefinition(context.material(), instance.item());
    }
    private static ItemDefinition itemDefinition(ProductionSchema2Projection material, RuleIdentity identity) {
        if (!(material.index().rulesByIdentity().get(identity) instanceof FinalItem item) || !item.enabled())
            throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");
        return item.definition();
    }
    public WeaponAttackDefinition weapon(Context context, UUID itemId) {
        EquipmentItem instance = context.character().equipment().stream().filter(item -> item.itemId().equals(itemId) && preparedItem(item))
                .findFirst().orElseThrow(() -> invalid("S2_COMBAT_WEAPON_NOT_PREPARED"));
        ItemDefinition item = itemDefinition(context, instance);
        if (!weaponKind(item.kind()) || item.kind() == EquipmentKind.RANGED_WEAPON && !instance.location().equals("BOTH_HANDS"))
            throw invalid("S2_COMBAT_WEAPON_NOT_PREPARED");
        return weaponProfile(context.material(), item);
    }
    private static boolean weaponKind(EquipmentKind kind) {
        return kind == EquipmentKind.WEAPON || kind == EquipmentKind.RANGED_WEAPON;
    }
    private static WeaponAttackDefinition weaponProfile(ProductionSchema2Projection material, ItemDefinition item) {
        var rows = material.index().enabled(FinalWeaponAttack.class)
                .filter(row -> row.definition().item().equals(item.identity())).toList();
        if (rows.size() != 1) throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");
        WeaponAttackDefinition profile = rows.getFirst().definition();
        if (item.kind() == EquipmentKind.RANGED_WEAPON) {
            if (!RANGED_WEAPON_ATTACK_ALGORITHM.equals(profile.algorithm()) || !profile.ranged()
                    || item.hands() != 2 || profile.abilityPolicy() != WeaponAbilityPolicy.DEXTERITY
                    || itemDefinition(material, profile.ammunition()).kind() != EquipmentKind.AMMUNITION)
                throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");
        } else if (profile.ranged() || !MELEE_WEAPON_ATTACK_ALGORITHM.equals(profile.algorithm())) {
            throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");
        }
        return profile;
    }
    WeaponAttackDefinition meleeWeapon(Context context, UUID itemId) {
        var profile = weapon(context, itemId);
        if (profile.ranged()) throw invalid("S2_COMBAT_MELEE_WEAPON_REQUIRED");
        return profile;
    }
    WeaponAttackDefinition launchedWeapon(Context context, UUID itemId, boolean ranged) {
        EquipmentItem instance = context.character().equipment().stream().filter(item -> item.itemId().equals(itemId))
                .findFirst().orElseThrow(() -> invalid("ACTION_FLOW_FROZEN_DATA_INVALID"));
        var item = itemDefinition(context, instance);
        if (!weaponKind(item.kind())) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        var profile = weaponProfile(context.material(), item);
        if (profile.ranged() != ranged) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        return profile;
    }
    static EquipmentItem ammunition(Context context, WeaponAttackDefinition weapon) {
        return context.character().equipment().stream()
                .filter(item -> item.location().equals("CARRIED") && item.item().equals(weapon.ammunition()))
                .findFirst().orElseThrow(() -> invalid("S2_COMBAT_AMMUNITION_UNAVAILABLE"));
    }
    public int speed(Map<UUID,Context> roster, Battle battle, UUID id) {
        if (battle.surprised(id) || !Schema2MonsterRules.living(roster, battle, id) || Schema2MeleeControlRules.grappled(battle, id)) return 0;
        Context character = roster.get(id);
        if (character != null) return speed(character);
        MonsterInstance monster = Schema2MonsterRules.instance(battle, id);
        return Schema2MonsterRules.definition(roster, monster.monster()).statBlock().walkSpeedFeet();
    }
    private static boolean preparedItem(EquipmentItem item) { return Set.of("MAIN_HAND","OFF_HAND","BOTH_HANDS").contains(item.location()); }

    private void preflightIntent(Prepared p, Set<UUID> knownPositions) {
        Command command = p.command;
        if (Schema2MonsterRules.changesDisposition(command.kind())) {
            if (!(p.roster instanceof Schema2SceneRoster)) throw invalid("S2_EXPLORATION_REQUIRED");
            Schema2MonsterRules.changeDisposition(p.before, command);
            return;
        }
        if (command.kind() == Kind.RECOVER_DROPPED_ITEM) {
            if (!(p.roster instanceof Schema2SceneRoster)) throw invalid("S2_EXPLORATION_REQUIRED");
            Schema2ExplorationRules.prepareRecovery(p.roster, p.before, command.actorId(), command.itemId());
            return;
        }
        if (command.kind() == Kind.SET_SCENE_EXIT) {
            Schema2CombatHandoffRules.prepareExit(p.before, command.path().getFirst(), Schema2SceneRoster.grid(p.roster));
            return;
        }
        if (command.kind() == Kind.CONFIRM_CEASEFIRE) {
            prepareCeasefire(p);
            return;
        }
        if (command.kind() == Kind.WITHDRAW) {
            boolean roundEnds = Schema2CombatHandoffRules.prepareWithdraw(p.before, p.roster, command.actorId());
            if (p.before.initiative().size() > 1) {
                var remaining = Schema2SceneRoster.without(p.roster, command.actorId());
                prepareNextTurn(p.before, remaining, (p.before.activeOrdinal() + 1) % p.before.initiative().size(), roundEnds);
            }
            return;
        }
        if (command.kind() == Kind.SET_OBSERVATION_CELL) {
            Schema2ObservationRules.prepareCell(p.before, command.observationCell());
            return;
        }
        if(Schema2SaveDamageRules.handles(p.before,command)) {new Schema2SaveDamageRules().prepare(p.roster,p.before,command);return;}
        if(Schema2MonsterRestRules.handles(command.kind())) {Schema2MonsterRestRules.prepare(p.roster,p.before,command);return;}
        if(Schema2ActionFlowRules.handles(command.kind())) {new Schema2ActionFlowRules(this).prepare(p.roster,p.before,command,knownPositions);return;}
        if (command.kind() == Kind.START) {
            requireCombatTime(p.roster);
            Set<UUID> ids = new HashSet<>(); Set<Position> positions = new HashSet<>(); Set<Integer> sides = new HashSet<>();
            for (Deployment deployment : command.deployments()) {
                if (!ids.add(deployment.characterId()) || !positions.add(deployment.position())) throw invalid("S2_COMBAT_DEPLOYMENT");
                sides.add(deployment.side());
                Context context = p.roster.get(deployment.characterId());
                if (context == null || context.character().health().dead()) throw invalid("S2_COMBAT_DEPLOYMENT");
                if(context.character().hitPoints()==0 && context.character().equipment().stream().anyMatch(Schema2CombatRules::preparedItem))throw invalid("S2_COMBAT_UNCONSCIOUS_EQUIPMENT");
                prepareTurn(context);
            }
            if(!ids.equals(p.roster.keySet()))throw invalid("S2_COMBAT_DEPLOYMENT");
            for(MonsterDeployment deployment:command.monsterDeployments()) {
                if(!ids.add(deployment.monsterId())||!positions.add(deployment.position()))throw invalid("S2_COMBAT_DEPLOYMENT");
                sides.add(deployment.side());
            }
            if(ids.size()<2||ids.size()>MAX_COMBATANTS||sides.size()<2||command.tieBreakOrder().size()!=ids.size()
                    ||!new HashSet<>(command.tieBreakOrder()).equals(ids))throw invalid("S2_COMBAT_DEPLOYMENT");
            return;
        }
        Combatant actor = combatant(p.before,command.actorId());
        if (command.kind()==Kind.END_CONCENTRATION) {
            if (p.before.concentrationHolders().stream().noneMatch(e -> e.actorId().equals(command.actorId())))
                throw invalid("S2_SPELL_CONCENTRATION_UNAVAILABLE");
            return;
        }
        if (!command.actorId().equals(p.before.activeActor())) throw invalid("S2_COMBAT_NOT_CURRENT_TURN");
        if (command.kind() == Kind.END_TURN) {
            int next = (p.before.activeOrdinal() + 1) % p.before.initiative().size();
            prepareNextTurn(p.before, p.roster, next, next == 0);
            return;
        }
        if (command.kind() == Kind.END_COMBAT) {
            prepareCeasefire(p);
            return;
        }
        if(Schema2MonsterRules.isMonster(p.before,actor.characterId())) {if(!Schema2MonsterRules.living(p.roster,p.before,actor.characterId()))throw invalid("S2_COMBAT_ACTOR_INACTIVE");if(command.kind()==Kind.BEGIN_ATTACK)throw invalid("S2_MONSTER_ACTION_UNSUPPORTED");}
        else active(p.roster.get(actor.characterId()));
        switch (command.kind()) {
            case DASH, DISENGAGE, DODGE -> {
                if (!actor.actionAvailable()) throw invalid("S2_COMBAT_ACTION_UNAVAILABLE");
            }
            case BEGIN_ATTACK -> prepareAttackSequence(actor, p.roster.get(actor.characterId()));
            case CUNNING_DASH, CUNNING_DISENGAGE -> requireCunningAction(p, actor);
            case HIDE, SEARCH, NIMBLE_HIDE, NIMBLE_DISENGAGE, CUNNING_HIDE -> {
                if (command.kind() == Kind.CUNNING_HIDE) requireCunningAction(p, actor);
                if (p.before.observation().checks().stream().anyMatch(check -> check.operationId().equals(p.operationId)))
                    throw invalid("S2_COMBAT_OPERATION_CONFLICT");
                Schema2ObservationRules.prepare(p.roster, p.before, actor, command.kind());
            }
            case FORFEIT_ATTACKS -> { if (actor.sequence() == null || actor.sequence().closed()) throw invalid("S2_COMBAT_SEQUENCE_UNAVAILABLE"); }
            case SECOND_WIND -> {
                Context context = p.roster.get(actor.characterId());
                RuleIdentity resource = secondWindResource(context);
                if (actor.bonusActionsRemaining() == 0) throw invalid("S2_COMBAT_BONUS_ACTION_UNAVAILABLE");
                State paid = growth.spend(context.material(), context.character(), resource, 1);
                health.applyHealing(paid, 1 + paid.level());
            }
            case ACTION_SURGE -> {
                if (p.before.surprised(actor.characterId())) throw invalid("S2_COMBAT_ACTOR_SURPRISED");
                if (actor.actionSurged()) throw invalid("S2_COMBAT_ACTION_SURGE_ALREADY_USED");
                actionSurgeCost(p);
            }
            case DROP_PRONE -> {
                if (p.before.surprised(actor.characterId())) throw invalid("S2_COMBAT_ACTOR_SURPRISED");
                if (!p.roster.containsKey(actor.characterId())) throw invalid("S2_MONSTER_ACTION_UNSUPPORTED");
                if (actor.prone()) throw invalid("S2_COMBAT_ALREADY_PRONE");
            }
            case STAND_UP -> {
                int speed=speed(p.roster,p.before,actor.characterId());
                if (!actor.prone() || speed == 0 || actor.remainingMovementHalfFeet(speed) < speed)
                    throw invalid("S2_COMBAT_CANNOT_STAND");
            }
            default -> throw invalid("S2_COMBAT_COMMAND");
        }
    }

    static boolean endCombat(Kind kind) {
        return kind == Kind.END_COMBAT || kind == Kind.CONFIRM_CEASEFIRE;
    }

    private void prepareCeasefire(Prepared prepared) {
        Battle before = prepared.before;
        if (before.meleeControl().grapples().stream().anyMatch(GrappleRelation::active))
            throw invalid("S2_COMBAT_GRAPPLE_PENDING");
        if (before.shields().stream().anyMatch(shield -> shield.status() == EffectStatus.ACTIVE)
                || before.readyPreparations().stream().anyMatch(ready ->
                    ready.status() == ReadyStatus.ARMED || ready.status() == ReadyStatus.PREPARING))
            throw invalid("S2_COMBAT_TURN_FACTS_PENDING");
        afterRound(prepared.roster);
    }

    private static void requireCombatTime(Map<UUID, Context> roster) {
        Schema2ExplorationRules.requireSceneTime(Schema2SceneRoster.second(roster), COMBAT_HEADROOM_SECONDS);
        for (var context : roster.values()) {
            var clock = context.character().rest();
            Schema2ExplorationRules.requireSceneTime(clock.minute() * 60L + clock.second(), COMBAT_HEADROOM_SECONDS);
        }
    }

    private void prepareNextTurn(Battle before, Map<UUID, Context> roster, int next, boolean roundEnds) {
        if (before.turnNumber() >= 1000000) throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
        Map<UUID, Context> turnRoster = roundEnds ? afterRound(roster) : roster;
        if (roundEnds) requireCombatTime(turnRoster);
        Context incoming = turnRoster.get(before.initiative().get(next).characterId());
        if (incoming == null) return;
        if (incoming.character().hitPoints() == 0 && !incoming.character().health().stable()
                && !incoming.character().health().dead() && Schema2SpellRules.blessing(before, incoming.character().characterId()) != null
                && before.flows().size() >= MAX_FLOWS)
            throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
        prepareTurn(incoming);
    }

    private void prepareTurn(Context context) {
        State character = context.character();
        if (character.hitPoints() == 0 && !character.health().stable() && !character.health().dead()) health.prepare(context.material(),character,deathCommand(context));
    }
    private Schema2CharacterRuntime.Command deathCommand(Context context) {
        var owners = context.material().projection().rules().stream().filter(FinalHealth.class::isInstance).map(FinalHealth.class::cast).filter(FinalHealth::enabled).toList();
        if (owners.size() != 1) throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");
        return new Schema2CharacterRuntime.Command("DEATH_SAVE_RESOLVED",null,0,null,null,null,GrowthChoices.EMPTY,null,null,null,
                new HealthInput(owners.getFirst().identity(),null,null,"Combat turn begins"));
    }

    private static Battle startingBattle(Prepared p) {
        List<Combatant> combatants = new ArrayList<>(p.command.deployments().stream()
                .sorted(Comparator.comparing(Deployment::characterId, Schema2CombatHistory.UUID_ORDER))
                .map(d -> placedActor(null, d.characterId(), d.position(), d.side(),
                        p.roster.get(d.characterId()).character().hitPoints() == 0)).toList());
        List<MonsterInstance> monsters = new ArrayList<>();
        for (MonsterDeployment d : p.command.monsterDeployments().stream()
                .sorted(Comparator.comparing(MonsterDeployment::monsterId, Schema2CombatHistory.UUID_ORDER)).toList()) {
            combatants.add(placedActor(null, d.monsterId(), d.position(), d.side(), false));
            monsters.add(Schema2MonsterRules.initial(p.roster, d));
        }
        return new Battle(p.combatId, p.campaignId, combatRule(Schema2SceneRoster.material(p.roster)), Status.ACTIVE,
                1, 1, 0, 0, combatants, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), monsters, List.of(), List.of());
    }

    private Battle openEncounter(Prepared p, Draws dice, List<HealthChange> changes, List<CombatFact> facts) {
        boolean firstEncounter = p.command.kind() == Kind.START;
        var plan = ((ActionPlan.Opening) p.plan).value();
        Battle basis = plan.basis();
        var opening = Schema2EncounterOpeningRules.resolve(plan, p.operationId, p.command.kind(),
                (purpose, id) -> dice.draw(purpose, id, 20));
        if (!firstEncounter) basis = Schema2MonsterRestRules.interrupt(basis, p.operationId);
        Set<UUID> surprised = new HashSet<>();
        for (Initiative entry : opening.initiative()) if (entry.surprised()) surprised.add(entry.characterId());
        var captives = basis.monsters().stream().filter(MonsterInstance::captured).map(MonsterInstance::monsterId)
                .collect(java.util.stream.Collectors.toSet());
        var actors = basis.combatants().stream().map(actor -> actor.startTurn(false, actor.prone())
                .withReactionAvailable(!captives.contains(actor.characterId()) && !surprised.contains(actor.characterId()))).toList();
        Battle battle = new Battle(basis.combatId(), basis.campaignId(), basis.combatRule(), Status.ACTIVE, 1,
                firstEncounter ? 1 : basis.turnNumber() + 1, 0, basis.version(), actors, opening.initiative(), basis.flows(),
                basis.ongoingEffects(), basis.readyPreparations(), basis.triggerFacts(), basis.shields(), basis.concentrationHolders(),
                basis.environmentZones(), basis.suppressionCauses(), basis.monsters(), basis.saveDamageBatches(), basis.monsterRests(),
                basis.meleeControl(), basis.observation(), basis.handoff());
        battle = Schema2ObservationRules.applyOpeningHides(battle, firstEncounter, opening.openingChecks());
        return beginTurn(p, battle, dice, changes, facts);
    }

    private Resolution execute(Prepared p, Draws dice) {
        if (Schema2MonsterRules.changesDisposition(p.command.kind())) {
            Battle after = Schema2MonsterRules.changeDisposition(p.before, p.command);
            return new Resolution(withVersion(after, p.before.version() + 1), List.of(), List.of(),
                    List.of(new CombatFact(p.command.kind().name(), p.command.actorId(), p.combatId, null)));
        }
        if (p.command.kind() == Kind.RECOVER_DROPPED_ITEM) {
            return new Resolution(withVersion(p.before, p.before.version() + 1), List.of(), List.of(),
                    List.of(new CombatFact(Kind.RECOVER_DROPPED_ITEM.name(), p.command.actorId(), p.command.itemId(), null)));
        }
        if (p.command.kind() == Kind.SET_SCENE_EXIT) {
            Battle after = withVersion(p.before, p.before.version() + 1);
            return new Resolution(after, List.of(), List.of(),
                    List.of(new CombatFact(Kind.SET_SCENE_EXIT.name(), null, p.combatId, null)));
        }
        if (p.command.kind() == Kind.SET_OBSERVATION_CELL) {
            Battle after = Schema2ObservationRules.setCell(p.before, p.command.observationCell());
            after = Schema2ActionFlowRules.rebuild(after, after.combatants(), after.flows(), after.readyPreparations(),
                    after.triggerFacts(), after.shields(), after.concentrationHolders(), p.before.version() + 1);
            validateState(after);
            return new Resolution(after, List.of(), List.of(),
                    List.of(new CombatFact(Kind.SET_OBSERVATION_CELL.name(), null, p.operationId, null)));
        }
        if (p.plan instanceof ActionPlan.Melee contest) {
            List<CombatFact> facts = new ArrayList<>();
            Battle after = melee.resolve(p.operationId, p.before, p.command, contest.value(), dice::draw, facts);
            after = Schema2MeleeControlRules.reconcile(after, p.roster, List.of(), p.operationId, facts);
            var reconciliation = Schema2OngoingEffectRules.reconcile(after, p.operationId);
            facts.addAll(reconciliation.facts());
            after = Schema2OngoingEffectRules.withCauses(after, reconciliation.causes());
            after = Schema2ActionFlowRules.rebuild(after, after.combatants(), after.flows(), after.readyPreparations(),
                    after.triggerFacts(), after.shields(), after.concentrationHolders(), p.before.version() + 1);
            validateState(after);
            return new Resolution(after, List.of(), dice.actual, facts);
        }
        if(Schema2SaveDamageRules.handles(p.before,p.command)) {
            Resolution result=new Schema2SaveDamageRules().execute(p.operationId,p.roster,p.before,p.command,dice::draw);
            List<CombatFact> facts = new ArrayList<>(result.facts());
            Battle after = Schema2MeleeControlRules.reconcile(result.after(), p.roster, result.healthChanges(), p.operationId, facts);
            validateState(after);
            return new Resolution(after,result.healthChanges(),dice.actual,facts);
        }
        if(Schema2MonsterRestRules.handles(p.command.kind()))return Schema2MonsterRestRules.execute(p.operationId,p.roster,p.before,p.command);
        if(worldCommand(p.command.kind()) || explorationPosture(p.before,p.command.kind()))return executeWorld(p,dice);
        if(Schema2ActionFlowRules.handles(p.command.kind())) {
            Resolution result=new Schema2ActionFlowRules(this).execute(p.operationId,p.roster,p.before,p.command,dice::draw);
            List<CombatFact> facts=new ArrayList<>(result.facts());
            var reconciliation=Schema2OngoingEffectRules.reconcile(result.after(),p.operationId);facts.addAll(reconciliation.facts());
            Battle after=Schema2OngoingEffectRules.withCauses(result.after(),reconciliation.causes());
            after = Schema2MeleeControlRules.reconcile(after, p.roster, result.healthChanges(), p.operationId, facts);
            validateState(after);
            return new Resolution(after,result.healthChanges(),dice.actual,facts,result.ammunitionUses());
        }
        List<CombatFact> facts = new ArrayList<>(); List<HealthChange> changes = new ArrayList<>();
        List<TurnUndeadSave> turnUndeadSaves = List.of();
        Battle battle = p.before;
        if (p.command.kind() == Kind.START) {
            battle = openEncounter(p, dice, changes, facts);
            facts.add(new CombatFact("COMBAT_STARTED",battle.activeActor(),p.combatId,null));
        } else {
            Combatant actor = p.command.actorId() == null ? null : combatant(battle, p.command.actorId());
            switch (p.command.kind()) {
                case END_TURN -> {
                    actor = actor.endTurn();
                    if (battle.surprised(actor.characterId())) actor = actor.withReactionAvailable(true);
                    battle = replaceActor(battle, actor);
                    int next = (battle.activeOrdinal() + 1) % battle.initiative().size();
                    battle = advanceTurn(p, battle, next, next == 0, dice, changes, facts);
                }
                case WITHDRAW -> {
                    boolean roundEnds = battle.initiative().size() > 1
                            && battle.activeOrdinal() == battle.initiative().size() - 1;
                    battle = Schema2CombatHandoffRules.withdraw(battle, actor.characterId(), p.operationId, facts);
                    var remaining = Schema2SceneRoster.without(p.roster, actor.characterId());
                    var remainingPlan = new Prepared(p.operationId, p.combatId, p.campaignId, remaining, p.before, p.command);
                    if (!battle.initiative().isEmpty())
                        battle = advanceTurn(remainingPlan, battle, battle.activeOrdinal(), roundEnds, dice, changes, facts);
                }
                case END_COMBAT, CONFIRM_CEASEFIRE -> {
                    Map<UUID,Context> contexts = recordRoundTime(p, changes, facts);
                    battle = expireRoundTime(battle, contexts, facts);
                    battle = reconcileEffects(new Prepared(p.operationId, p.combatId, p.campaignId, contexts, p.before, p.command),
                            battle, changes, facts);
                    Battle ending = battle;
                    var actors = ending.combatants().stream().map(Combatant::endTurn)
                            .map(Combatant::endDodge)
                            .map(member -> ending.surprised(member.characterId()) ? member.withReactionAvailable(true) : member)
                            .toList();
                    battle = copy(battle, Status.EXPLORATION, battle.round(), battle.turnNumber(), battle.activeOrdinal(), actors, battle.flows());
                }
                case BEGIN_ATTACK -> battle = replaceActor(battle,
                        beginAttackSequence(p.operationId, actor, p.roster.get(actor.characterId())));
                case DASH, DISENGAGE, DODGE, CUNNING_DASH, CUNNING_DISENGAGE -> {
                    Kind kind = p.command.kind();
                    Combatant paid = kind == Kind.CUNNING_DASH || kind == Kind.CUNNING_DISENGAGE
                            ? actor.spendBonusAction() : actor.spendAction();
                    int dashBonus = kind == Kind.DASH || kind == Kind.CUNNING_DASH
                            ? speed(p.roster, battle, actor.characterId()) : 0;
                    battle = replaceActor(battle, new Combatant(paid.characterId(), paid.position(), paid.side(),
                            paid.actionsRemaining(), paid.bonusActionsRemaining(), paid.reactionAvailable(), paid.movementSpentHalfFeet(),
                            paid.movementBonus() + dashBonus, paid.disengaged() || kind == Kind.DISENGAGE || kind == Kind.CUNNING_DISENGAGE,
                            paid.dodging() || kind == Kind.DODGE && speed(p.roster, battle, actor.characterId()) > 0,
                            paid.sequence(), paid.prone(), paid.actionSurged()));
                }
                case END_CONCENTRATION -> battle=Schema2SpellRules.end(battle,p.command.actorId(),"VOLUNTARY",facts);
                case HIDE, SEARCH, NIMBLE_HIDE, NIMBLE_DISENGAGE, CUNNING_HIDE -> {
                    var plan = Schema2ObservationRules.prepare(p.roster, battle, actor, p.command.kind());
                    battle = Schema2ObservationRules.resolve(battle, actor, p.command.kind(),
                            p.operationId, plan, (purpose, id) -> dice.draw(purpose, id, 20));
                }
                case PRESERVE_LIFE, TURN_UNDEAD -> {
                    var plan = ((ActionPlan.Channel) p.plan).value();
                    battle = plan.battle();
                    changes.addAll(plan.changes());
                    if (plan.turnUndead() != null) {
                        var turned = Schema2TurnUndeadRules.apply(p.operationId, battle, plan.turnUndead(), dice::draw, facts);
                        battle = turned.battle();
                        turnUndeadSaves = turned.saves();
                    }
                }
                case SECOND_WIND -> {
                    battle = replaceActor(battle, actor.spendBonusAction());
                    applySecondWind(p, dice, changes);
                }
                case ACTION_SURGE -> {
                    battle = replaceActor(battle, actor.grantActionSurge());
                    changes.add(actionSurgeCost(p));
                }
                case DROP_PRONE -> battle = replaceActor(battle, actor.withProne(true));
                case STAND_UP -> battle = replaceActor(battle,
                        actor.withMovement(actor.position(), actor.movementSpentHalfFeet() + speed(p.roster,battle,actor.characterId()), false));
                case FORFEIT_ATTACKS -> battle = replaceActor(battle,actor.closeSequence());
                default -> throw invalid("S2_COMBAT_COMMAND");
            }
            battle = withVersion(battle, p.before.version() + 1);
            Kind kind = p.command.kind();
            UUID reference = switch (kind) {
                case SECOND_WIND -> secondWindReference(p.operationId);
                case ACTION_SURGE -> actionSurgeReference(p.operationId);
                case PRESERVE_LIFE, TURN_UNDEAD -> Schema2ChannelDivinityRules.reference(p.operationId);
                default -> Schema2ObservationRules.checkAction(kind) ? p.operationId : p.combatId;
            };
            String reason = switch (kind) {
                case SECOND_WIND, NIMBLE_HIDE, NIMBLE_DISENGAGE, CUNNING_DASH, CUNNING_DISENGAGE, CUNNING_HIDE -> "BONUS_ACTION";
                case ACTION_SURGE -> "EXTRA_ACTION";
                default -> null;
            };
            facts.add(new CombatFact(kind.name(), p.command.actorId(), reference, reason));
        }
        battle=reconcileEffects(p,battle,changes,facts);
        battle=Schema2MeleeControlRules.reconcile(battle,p.roster,changes,p.operationId,facts);
        var reconciliation=Schema2OngoingEffectRules.reconcile(battle,p.operationId);facts.addAll(reconciliation.facts());battle=Schema2OngoingEffectRules.withCauses(battle,reconciliation.causes());
        validateState(battle);
        return new Resolution(battle,changes,dice.actual,facts,List.of(),turnUndeadSaves);
    }

    private static void requireCunningAction(Prepared prepared, Combatant actor) {
        if (prepared.before.surprised(actor.characterId())) throw invalid("S2_COMBAT_ACTOR_SURPRISED");
        Context context = prepared.roster.get(actor.characterId());
        if (context == null || !Schema2FeatureSupport.hasCunningAction(context.material(), context.character()))
            throw invalid("S2_CUNNING_ACTION_UNAVAILABLE");
        if (actor.bonusActionsRemaining() == 0) throw invalid("S2_COMBAT_BONUS_ACTION_UNAVAILABLE");
    }

    private RuleIdentity secondWindResource(Context context) {
        if (context == null) throw invalid("S2_COMBAT_SECOND_WIND_UNAVAILABLE");
        RuleIdentity resource = Schema2FeatureSupport.secondWindResource(context.material(), context.character());
        if (resource == null) throw invalid("S2_COMBAT_SECOND_WIND_UNAVAILABLE");
        return resource;
    }

    private void applySecondWind(Prepared prepared, Draws dice, List<HealthChange> changes) {
        UUID actor = prepared.command.actorId();
        Context context = prepared.roster.get(actor);
        State before = context.character();
        RuleIdentity resource = secondWindResource(context);
        State paid = growth.spend(context.material(), before, resource, 1);
        UUID reference = secondWindReference(prepared.operationId);
        int roll = dice.draw(SECOND_WIND_ROLL, actor, 10);
        int requested = roll + before.level();
        var healed = health.applyHealing(paid, requested);
        changes.add(new HealthChange(actor, before, paid, reference, 0, false, null, false, false, 0, resource, 1, false));
        var result = new HealthResult(List.of(roll), null, null, requested, healed.result().appliedAmount());
        changes.add(new HealthChange(actor, paid, healed.state(), reference, requested, false, result, false, false, 0, null, 0, true));
    }

    static UUID secondWindReference(UUID operationId) {
        return key(operationId, "second-wind");
    }

    private HealthChange actionSurgeCost(Prepared prepared) {
        UUID actor = prepared.command.actorId();
        Context context = prepared.roster.get(actor);
        if (context == null) throw invalid("S2_COMBAT_ACTION_SURGE_UNAVAILABLE");
        State before = context.character();
        RuleIdentity resource = Schema2FeatureSupport.actionSurgeResource(context.material(), before);
        if (resource == null) throw invalid("S2_COMBAT_ACTION_SURGE_UNAVAILABLE");
        State paid = growth.spend(context.material(), before, resource, 1);
        return new HealthChange(actor, before, paid, actionSurgeReference(prepared.operationId),
                0, false, null, false, false, 0, resource, 1, false);
    }

    static UUID actionSurgeReference(UUID operationId) {
        return key(operationId, "action-surge");
    }

    private static boolean worldCommand(Kind kind) {return Set.of(Kind.CREATE_ENVIRONMENT_ZONE,Kind.END_ENVIRONMENT_ZONE,Kind.EXPLORATION_HEALTH,Kind.EXPLORATION_ADVANCE_TIME,Kind.EXPLORATION_MOVE,Kind.REENTER_COMBAT,Kind.CLOSE_SCENE).contains(kind);}
    private static boolean explorationPosture(Battle battle, Kind kind) {
        return (kind == Kind.DROP_PRONE || kind == Kind.STAND_UP) && battle != null && battle.status() == Status.EXPLORATION;
    }
    private static void requireWorldShape(Prepared p) {
        Command c=p.command;Battle b=p.before;
        boolean monsterTimeActor = (c.kind() == Kind.STAND_UP || c.kind() == Kind.EXPLORATION_ADVANCE_TIME)
                && Schema2MonsterRules.isMonster(b, c.actorId());
        if(c.actorId()==null||(!p.roster.containsKey(c.actorId()) && !monsterTimeActor)||!c.deployments().isEmpty()||c.itemId()!=null||c.flowKey()!=null||c.leafKey()!=null||c.windowKey()!=null||c.opportunityKey()!=null||c.castInput()!=null||c.readyInput()!=null||c.readyKey()!=null||!c.monsterDeployments().isEmpty()||c.breathInput()!=null||c.monsterRestInput()!=null)throw invalid("S2_COMBAT_COMMAND");
        boolean healthCommand=c.kind()==Kind.EXPLORATION_HEALTH,move=c.kind()==Kind.EXPLORATION_MOVE,reenter=c.kind()==Kind.REENTER_COMBAT;
        if((c.targetId()!=null)!=healthCommand||(c.healthInput()!=null)!=healthCommand||(c.zoneInput()!=null)!=(c.kind()==Kind.CREATE_ENVIRONMENT_ZONE)||(c.zoneKey()!=null)!=(c.kind()==Kind.END_ENVIRONMENT_ZONE)||(move?c.path().isEmpty():!c.path().isEmpty())||(!reenter&&!c.tieBreakOrder().isEmpty())||((c.seconds()!=0)!=(c.kind()==Kind.EXPLORATION_ADVANCE_TIME)))throw invalid("S2_COMBAT_COMMAND");
    }
    private Prepared prepareWorld(Prepared p) {
        requireWorldShape(p);
        Command c = p.command;
        Battle b = p.before;
        if(c.kind()==Kind.CREATE_ENVIRONMENT_ZONE) {
            var zone=Schema2OngoingEffectRules.createZone(p.roster,b,p.operationId,c.zoneInput());List<EnvironmentZone> zones=new ArrayList<>(b.environmentZones());zones.add(zone);
            Battle candidate=new Battle(b.combatId(),b.campaignId(),b.combatRule(),b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.version(),b.combatants(),b.initiative(),b.flows(),b.ongoingEffects(),b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),zones,b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());
            Schema2OngoingEffectRules.reconcile(candidate,p.operationId);return p;
        }
        if(c.kind()==Kind.END_ENVIRONMENT_ZONE) {Schema2OngoingEffectRules.endZone(b.environmentZones().stream().filter(z->z.zoneKey().equals(c.zoneKey())).findFirst().orElseThrow(()->invalid("S2_ENVIRONMENT_NOT_FOUND")),p.operationId);return p;}
        Schema2ExplorationRules.requireExploration(b);
        switch(c.kind()) {
            case EXPLORATION_ADVANCE_TIME -> { return prepareTime(p, c.seconds()); }
            case EXPLORATION_MOVE -> {
                var timed = prepareTime(p, 6);
                Schema2ExplorationRules.requireRoute(p.roster, b, c.actorId(), c.path());
                Schema2ActionFlowRules.requireCauseCapacity(p.roster, b, c);
                return timed;
            }
            case DROP_PRONE -> {
                active(p.roster.get(c.actorId()));
                if (combatant(b, c.actorId()).prone()) throw invalid("S2_COMBAT_ALREADY_PRONE");
            }
            case STAND_UP -> {
                if (!Schema2MonsterRules.living(p.roster, b, c.actorId())) throw invalid("S2_COMBAT_ACTOR_INACTIVE");
                if (!combatant(b, c.actorId()).prone() || speed(p.roster, b, c.actorId()) == 0)
                    throw invalid("S2_COMBAT_CANNOT_STAND");
                return prepareTime(p, 6);
            }
            case REENTER_COMBAT -> {
                requireCombatTime(p.roster);
                var participants = b.combatParticipants().stream().map(Combatant::characterId)
                        .collect(java.util.stream.Collectors.toSet());
                if (participants.size() < 2 || c.tieBreakOrder().size() != participants.size()
                        || !new HashSet<>(c.tieBreakOrder()).equals(participants)) throw invalid("S2_COMBAT_DEPLOYMENT");
                if (b.flows().size() >= MAX_FLOWS && p.roster.entrySet().stream().anyMatch(e ->
                        e.getValue().character().hitPoints() == 0 && !e.getValue().character().health().stable()
                        && !e.getValue().character().health().dead() && Schema2SpellRules.blessing(b, e.getKey()) != null))
                    throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
                for (Context context : p.roster.values()) prepareTurn(context);
            }
            case CLOSE_SCENE -> requireDeparturesSafe(b, Set.of(), p.roster);
            default -> throw invalid("S2_COMBAT_COMMAND");
        }
        return p;
    }

    private static Prepared prepareTime(Prepared p, int seconds) {
        var plan = Schema2ExplorationRules.planSceneTime(p.roster, seconds, key(p.operationId, "scene-owner"));
        return p.with(new ActionPlan.Time(plan));
    }
    private Resolution executeWorld(Prepared p,Draws dice) {
        Movement explorationMovement = null;
        Battle b=p.before;Command c=p.command;List<HealthChange> changes=new ArrayList<>();List<CombatFact> facts=new ArrayList<>();UUID owner=key(p.operationId,"scene-owner");
        switch(c.kind()) {
            case DROP_PRONE -> {
                Combatant actor = combatant(b, c.actorId());
                b = replaceActor(b, actor.withProne(true));
            }
            case CREATE_ENVIRONMENT_ZONE,END_ENVIRONMENT_ZONE -> {
                List<EnvironmentZone> zones=new ArrayList<>(b.environmentZones());
                if(c.kind()==Kind.CREATE_ENVIRONMENT_ZONE)zones.add(Schema2OngoingEffectRules.createZone(p.roster,b,p.operationId,c.zoneInput()));
                else for(int i=0;i<zones.size();i++)if(zones.get(i).zoneKey().equals(c.zoneKey()))zones.set(i,Schema2OngoingEffectRules.endZone(zones.get(i),p.operationId));
                b=new Battle(b.combatId(),b.campaignId(),b.combatRule(),b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.version(),b.combatants(),b.initiative(),b.flows(),b.ongoingEffects(),b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),zones,b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());
            }
            case EXPLORATION_ADVANCE_TIME,EXPLORATION_MOVE,STAND_UP -> {
                if (c.kind() == Kind.STAND_UP) {
                    Combatant actor = combatant(b, c.actorId());
                    b = replaceActor(b, actor.withProne(false));
                }
                if(c.kind()==Kind.EXPLORATION_MOVE) {
                    Combatant mover=combatant(b,c.actorId());Position origin=mover.position();int ordinal=0;
                    for(Position step:c.path()) {
                        mover = mover.withPosition(step);
                        b = Schema2ObservationRules.refresh(b, replaceActor(b,mover));
                        var boundary=Schema2OngoingEffectRules.reconcile(b,p.operationId,++ordinal);facts.addAll(boundary.facts());b=Schema2OngoingEffectRules.withCauses(b,boundary.causes());
                    }
                    // There is no continuation. Retain this completed route once in its event.
                    explorationMovement = new Movement(owner, c.actorId(), origin, c.path(), c.path().size(),
                            c.path().size() * 5, MovementStatus.COMPLETED, null, false, 0);
                }
                var plan = p.explorationTime();
                changes.addAll(plan.changes());
                b = Schema2ExplorationRules.expire(b, Schema2SceneRoster.second(p.roster) + plan.seconds(), facts);
            }
            case EXPLORATION_HEALTH -> {
                var prepared = p.explorationHealth();
                List<Integer> rolls = new ArrayList<>();
                for (int i = 0; i < prepared.diceCount(); i++)
                    rolls.add(dice.draw("EXPLORATION_HEALTH", c.targetId(), prepared.diceSides()));
                var result = health.resolve(prepared, rolls, null, null);
                State before = p.roster.get(c.targetId()).character(), after = result.state();
                boolean damage = prepared.effectKind() == VitalEffectKind.DAMAGE;
                if(after.hitPoints()==0)after=Schema2CombatEquipmentFacts.drop(after,b.combatId(),combatant(b,c.targetId()).position());
                changes.add(new HealthChange(c.targetId(),before,after,owner,damage?result.result().rolledAmount():0,false,result.result(),false,false,0,null,0,false,c.healthInput()));
                List<SavingThrowAttempt> saves=new ArrayList<>();if(damage)b=afterDamage(p,b,owner,dice,changes,saves,facts);b=reconcileInactivity(b,changes);
                Frame frame=new Frame(owner,null,FrameKind.HEALTH,owner,Invocation.ROOT,FrameStatus.TERMINAL,Stage.HEALTH_RESOLVED,null,null);
                b=appendFlow(b,new Flow(key(p.operationId,"scene-flow"),owner,null,FlowStatus.COMPLETED,List.of(frame),List.of(),List.of(),List.of(),List.of(),saves,List.of(),List.of()));
            }
            case REENTER_COMBAT -> b = openEncounter(p, dice, changes, facts);
            case CLOSE_SCENE -> b=copy(b,Status.ENDED,b.round(),b.turnNumber(),b.activeOrdinal(),b.combatants(),b.flows());
            default -> throw invalid("S2_COMBAT_COMMAND");
        }
        b=reconcileEffects(p,b,changes,facts);var reconciliation=Schema2OngoingEffectRules.reconcile(b,p.operationId);facts.addAll(reconciliation.facts());b=Schema2OngoingEffectRules.withCauses(b,reconciliation.causes());
        b=Schema2ActionFlowRules.rebuild(b,b.combatants(),b.flows(),b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),p.before.version()+1);
        facts.add(new CombatFact(c.kind().name(),c.actorId(),owner,null));
        validateState(b);
        return new Resolution(b, changes, dice.actual, facts, List.of(), List.of(), explorationMovement);
    }

    private Battle advanceTurn(Prepared prepared, Battle battle, int next, boolean roundEnds, Draws dice,
            List<HealthChange> changes, List<CombatFact> facts) {
        battle = copy(battle, battle.status(), battle.round() + (roundEnds ? 1 : 0), battle.turnNumber() + 1,
                next, battle.combatants(), battle.flows());
        if (roundEnds) {
            Map<UUID, Context> contexts = recordRoundTime(prepared, changes, facts);
            battle = expireRoundTime(battle, contexts, facts);
            prepared = new Prepared(prepared.operationId, prepared.combatId, prepared.campaignId, contexts,
                    prepared.before, prepared.command);
        }
        battle = reconcileEffects(prepared, battle, changes, facts);
        return beginTurn(prepared, battle, dice, changes, facts);
    }

    private static Battle expireRoundTime(Battle battle, Map<UUID, Context> contexts, List<CombatFact> facts) {
        long second = Schema2SceneRoster.second(contexts);
        return Schema2MonsterRules.recoverStable(Schema2TurnUndeadRules.expire(battle, second, facts), second, facts);
    }

    private Battle beginTurn(Prepared p, Battle battle, Draws dice, List<HealthChange> changes, List<CombatFact> facts) {
        boolean surprised = battle.surprised(battle.activeActor());
        battle=Schema2CombatStateValidator.expireTurnFacts(battle,facts);
        if(Schema2MonsterRules.isMonster(battle,battle.activeActor())) {
            var monster=Schema2MonsterRules.instance(battle,battle.activeActor());List<MonsterActionUse> uses=new ArrayList<>();
            for(var use:monster.actionUses()) {
                boolean available=use.available();var profile=Schema2MonsterRules.action(p.roster,use.action());
                if(!available&&battle.turnNumber()>1&&monster.hitPoints()>0) {int roll=dice.draw("MONSTER_RECHARGE",monster.monsterId(),profile.recharge().diceSides());available=roll>=profile.recharge().minimumRoll();facts.add(new CombatFact("MONSTER_RECHARGE_ROLLED",monster.monsterId(),key(p.operationId,"recharge-"+use.action().moduleKey()+":"+use.action().entryKey()),available?"RECHARGED":"NOT_RECHARGED"));}
                uses.add(new MonsterActionUse(use.action(),available));
            }
            battle=Schema2MonsterRules.replace(battle,monster.withActionUses(uses));
            Combatant actor = combatant(battle, monster.monsterId());
            return replaceActor(battle, actor.startTurn(!surprised && monster.hitPoints() > 0, actor.prone() || monster.hitPoints() == 0)
                    .withReactionAvailable(!surprised));
        }
        Combatant actor = combatant(battle,battle.activeActor()); Context context = p.roster.get(actor.characterId()); State current = context.character();
        if (current.hitPoints() == 0 && !current.health().dead() && !current.health().stable()) {
            var prepared = health.prepare(context.material(),current,deathCommand(context));
            int d20 = dice.draw("TURN_DEATH_SAVE",actor.characterId(),20);
            OngoingEffect blessing=Schema2SpellRules.blessing(battle,actor.characterId());
            Integer d4=blessing==null?null:dice.draw("BLESS_DEATH_SAVE",actor.characterId(),4);
            Integer recovery = prepared.needsRecoveryD4(d20,d4==null?0:d4) ? dice.draw("STABLE_RECOVERY",actor.characterId(),4) : null;
            var resolved = health.resolveDeathSave(prepared,d20,d4==null?0:d4,recovery);
            UUID turnKey = key(p.operationId,"turn-start");
            if (blessing!=null) {
                UUID frameKey=turnKey;
                SavingThrowAttempt save=new SavingThrowAttempt(frameKey,actor.characterId(),"DEATH",null,d20,0,0,blessing.effectKey(),d4,10,d20+d4,d20+d4>=10);
                Frame frame=new Frame(frameKey,null,FrameKind.SAVING_THROW,frameKey,Invocation.ROOT,FrameStatus.TERMINAL,Stage.SAVING_THROW_RESOLVED,null,null);
                battle=appendFlow(battle,new Flow(key(p.operationId,"death-save-flow"),frameKey,null,FlowStatus.COMPLETED,List.of(frame),List.of(),null,List.of(),List.of(),List.of(save)));
            }
            changes.add(new HealthChange(actor.characterId(),current,resolved.state(),turnKey,0,false,resolved.result(),true));
            current = resolved.state(); facts.add(new CombatFact("TURN_DEATH_SAVE_RESOLVED",actor.characterId(),turnKey,null));
        }
        return replaceActor(battle, actor.startTurn(!surprised && current.hitPoints() > 0 && !current.health().dead(),
                actor.prone() || current.hitPoints() == 0).withReactionAvailable(!surprised));
    }
    private static Map<UUID,Context> afterRound(Map<UUID,Context> roster) {
        Schema2ExplorationRules.requireSceneTime(Schema2SceneRoster.second(roster), 6);
        Map<UUID, Context> result = new HashMap<>();
        for (var entry : roster.entrySet()) {
            Context context = entry.getValue();
            result.put(entry.getKey(), context.after(Schema2CombatTimeRules.advanceSeconds(context.material(), context.character(), 6), 6));
        }
        return Schema2SceneRoster.advanced(roster, result, 6);
    }
    private static Map<UUID,Context> recordRoundTime(Prepared p,List<HealthChange> changes,List<CombatFact> facts) {
        Map<UUID,Context> contexts=afterRound(p.roster);
        for(UUID memberId:p.roster.keySet().stream().sorted(Comparator.comparing(UUID::toString)).toList()) {
            State before=p.roster.get(memberId).character(),after=contexts.get(memberId).character();
            UUID timeKey=key(p.operationId,"round-time-"+memberId);
            changes.add(new HealthChange(memberId,before,after,timeKey,0,false,
                    new HealthResult(List.of(),null,null,0,(int)Math.max(0,after.hitPoints()-before.hitPoints())),false,true,6));
        }
        facts.add(new CombatFact("ROUND_TIME_ADVANCED",null,p.combatId,null));return contexts;
    }

    private Battle afterDamage(Prepared p,Battle battle,UUID frameKey,Draws dice,List<HealthChange> changes,
            List<SavingThrowAttempt> saves,List<CombatFact> facts) {
        for (HealthChange change:changes) {
            if (!change.frameKey().equals(frameKey) || change.damageAmount()==0 || change.healing() || change.resource()!=null) continue;
            UUID subject=change.characterId();
            if (battle.concentrationHolders().stream().noneMatch(e -> e.actorId().equals(subject))) continue;
            if (change.after().hitPoints()==0 || change.after().health().dead()) {
                battle=Schema2SpellRules.end(battle,subject,"INCAPACITATED",facts); continue;
            }
            int dc=Math.max(10,change.damageAmount()/2),mod=modifier(change.after(),"ability.constitution");
            int d20=dice.draw("CONCENTRATION_D20",subject,20);
            OngoingEffect blessing=Schema2SpellRules.blessing(battle,subject);
            Integer d4=blessing==null?null:dice.draw("BLESS_CONCENTRATION",subject,4);
            int pb=Schema2SavingThrowRules.proficiency(p.roster.get(subject),"ability.constitution");int total=d20+mod+pb+(d4==null?0:d4); boolean success=total>=dc;
            saves.add(new SavingThrowAttempt(frameKey,subject,"CONCENTRATION","ability.constitution",d20,mod,pb,
                    blessing==null?null:blessing.effectKey(),d4,dc,total,success));
            if (!success) battle=Schema2SpellRules.end(battle,subject,"CONCENTRATION_SAVE_FAILED",facts);
        }
        return battle;
    }

    private Battle reconcileEffects(Prepared p,Battle battle,List<HealthChange> changes,List<CombatFact> facts) {
        for (OngoingEffect effect:List.copyOf(battle.ongoingEffects())) if (effect.status()==EffectStatus.ACTIVE) {
            Context context=p.roster.get(effect.casterId());
            State current=context.character();
            for (HealthChange change:changes) if (change.characterId().equals(effect.casterId())) current=change.after();
            long now = Math.addExact(context.sceneSecond(), Schema2SpellRules.second(current)
                    - Schema2SpellRules.second(context.character()));
            if (current.hitPoints()==0 || current.health().dead()) battle=Schema2SpellRules.end(battle,effect.casterId(),"INCAPACITATED",facts);
            else if (now>=effect.expiresAtSecond()) battle=Schema2SpellRules.end(battle,effect.casterId(),"DURATION_EXPIRED",facts);
        }
        return battle;
    }

    static Combatant combatant(Battle battle,UUID id) { return battle.combatants().stream().filter(a->a.characterId().equals(id)).findFirst().orElseThrow(()->invalid("S2_COMBAT_CHARACTER_NOT_FOUND")); }
    private static void active(Context context) {if(context.character().hitPoints()==0 || context.character().health().dead())throw invalid("S2_COMBAT_ACTOR_INACTIVE");}
    private static int modifier(State state,String ability) {return Math.floorDiv(state.abilities().get(ability)-10,2);}
    private static Battle reconcileInactivity(Battle b,List<HealthChange> changes) {
        for(HealthChange c:changes)if(c.after().hitPoints()==0 || c.after().health().dead()) {
            b = replaceActor(b, combatant(b, c.characterId()).incapacitated());
        }return b;
    }
    static Battle copy(Battle b,Status status,int round,long turn,int ordinal,List<Combatant> actors,List<Flow> flows) {return new Battle(b.combatId(),b.campaignId(),b.combatRule(),status,round,turn,ordinal,b.version(),actors,b.initiative(),flows,b.ongoingEffects(),b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),b.environmentZones(),b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());}
    static Battle withVersion(Battle battle, long version) {
        return Schema2ActionFlowRules.rebuild(battle, battle.combatants(), battle.flows(), battle.readyPreparations(),
                battle.triggerFacts(), battle.shields(), battle.concentrationHolders(), version);
    }
    static Battle replaceActor(Battle b,Combatant actor) {return copy(b,b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.combatants().stream().map(a->a.characterId().equals(actor.characterId())?actor:a).toList(),b.flows());}
    static Battle appendFlow(Battle b,Flow flow) {var flows=new ArrayList<>(b.flows());flows.add(flow);return copy(b,b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.combatants(),flows);}

    public void validateState(Battle state) { Schema2CombatStateValidator.validate(state); }

    static int prepareAttackSequence(Combatant actor, Context context) {
        if (!actor.actionAvailable()) throw invalid("S2_COMBAT_ACTION_UNAVAILABLE");
        if (actor.hasOpenAttackSequence()) throw invalid("S2_COMBAT_SEQUENCE_ACTIVE");
        return attackAllowance(context);
    }

    static Combatant beginAttackSequence(UUID operation, Combatant actor, Context context) {
        int limit = prepareAttackSequence(actor, context);
        return actor.spendAction().withSequence(new AttackSequence(key(operation, "sequence"), limit, 0, 0, false));
    }

    private static int attackAllowance(Context context) {
        return Schema2FeatureSupport.attacksPerAttackAction(context.material(),context.character());
    }
    private static void validateAttackAllowances(Map<UUID,Context> roster,Battle battle) {
        for (Combatant actor : battle.combatants()) {
            AttackSequence sequence = actor.sequence();
            if (sequence == null || sequence.closed()) continue;
            Context context = roster.get(actor.characterId());
            if (context == null || sequence.limit() != attackAllowance(context))
                throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        }
    }
    private void validateOngoing(Map<UUID,Context> roster,Battle battle) {
        Schema2OngoingEffectRules.validate(roster,battle);
        for(Flow flow:battle.flows())for(CastAttempt cast:flow.casts()) {
            Context source=roster.get(cast.actorId());
            if (source == null) {
                if (flow.status() == FlowStatus.ACTIVE || cast.status() == CastStatus.HELD
                        && battle.readyPreparations().stream().anyMatch(ready -> ready.readyKey().equals(cast.readyKey())
                            && (ready.status() == ReadyStatus.ARMED || ready.status() == ReadyStatus.PREPARING)))
                    throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                continue;
            }
            Schema2FeatureSupport.requireSupportedFeatures(source.material(),source.character(),"ACTION_FLOW_FROZEN_DATA_INVALID");
            var definitions=source.material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).filter(r->r.enabled()&&r.identity().equals(cast.spell())).toList();
            if(definitions.size()!=1)throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");String algorithm=definitions.getFirst().definition().algorithm();
            if (cast.slotLevel() == 0) {
                Schema2SpellRules.knownCantrip(source,cast.castingRule(),cast.spell(),"ACTION_FLOW_FROZEN_DATA_INVALID");
                var attacks = flow.attacks().stream().filter(attack -> attack.spellAttack() != null
                        && attack.spellAttack().castFrameKey().equals(cast.frameKey())).toList();
                boolean resolved = cast.status() == CastStatus.RESOLVED;
                if (FIRE_BOLT_ALGORITHM.equals(algorithm)) {
                    if (cast.sacredFlame()!=null || attacks.size()>1 || resolved && attacks.size()!=1)
                        throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                } else if (!attacks.isEmpty() || resolved != (cast.sacredFlame()!=null)) {
                    throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                }
                continue;
            }
            if(cast.castingRule().ruleType().equals("character.spellcasting")) {
                var profiles=source.material().projection().rules().stream().filter(FinalSpellcasting.class::isInstance).map(FinalSpellcasting.class::cast).filter(r->r.enabled()&&r.identity().equals(cast.castingRule())).toList();
                if(profiles.size()!=1)throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");var profile=profiles.getFirst().definition();
                if(cast.slotLevel()!=1||!cast.slotResource().equals(profile.slotResource())||!(Schema2SpellRules.BLESS.equals(algorithm)&&cast.spell().equals(profile.bless())||Schema2SpellRules.CURE_WOUNDS.equals(algorithm)&&cast.spell().equals(profile.cureWounds())))throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
            } else {
                var profiles=source.material().projection().rules().stream().filter(FinalWizardSpellcasting.class::isInstance).map(FinalWizardSpellcasting.class::cast).filter(r->r.enabled()&&r.identity().equals(cast.castingRule())).toList();
                if(profiles.size()!=1)throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");var profile=profiles.getFirst().definition();
                boolean burning=Schema2SpellRules.BURNING_HANDS.equals(algorithm);
                if(!(Schema2SpellRules.SHIELD.equals(algorithm)&&cast.slotLevel()==1&&cast.slotResource().equals(profile.slotResource())||Schema2SpellRules.COUNTERSPELL.equals(algorithm)&&cast.slotLevel()==3&&cast.slotResource().equals(profile.rank3SlotResource())
                        ||burning&&cast.slotLevel()>=1&&cast.slotLevel()<=3&&cast.slotResource().equals(Schema2SpellRules.slotResource(profile,cast.slotLevel()))))throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
            }
            if (cast.sculptSpells() != null && (!Schema2SpellRules.BURNING_HANDS.equals(algorithm)
                    || !Schema2FeatureSupport.sculptSpellsSource(source.material(),source.character())
                            .filter(cast.sculptSpells().feature()::equals).isPresent()))
                throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
            if((cast.coneDirection()!=null)!=Schema2SpellRules.BURNING_HANDS.equals(algorithm))throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        }
        for(var batch:battle.saveDamageBatches())
            if(batch.spellSource()!=null && (batch.status()==BatchStatus.ROLLED || roster.containsKey(batch.sourceId())))
                Schema2SaveDamageRules.validateSpellSource(roster,battle,batch);
        for(OngoingEffect effect:battle.ongoingEffects()) {
            Context source=roster.get(effect.casterId());
            if (source == null) {
                if (effect.status() == EffectStatus.ACTIVE) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                continue;
            }
            var spells=source.material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).filter(r->r.enabled()&&r.identity().equals(effect.spell())&&Schema2SpellRules.BLESS.equals(r.definition().algorithm())).toList();
            if(spells.size()!=1||battle.flows().stream().flatMap(f->f.casts().stream()).noneMatch(c->Objects.equals(c.effectKey(),effect.effectKey())&&c.targets().equals(effect.targets()))||effect.startedAtSecond()>source.sceneSecond()||effect.status()==EffectStatus.ACTIVE&&(effect.expiresAtSecond()<=source.sceneSecond()||source.character().hitPoints()==0||source.character().health().dead()))throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        }
        for(ShieldEffect effect:battle.shields()) {
            CastAttempt cast=Schema2SpellRules.findCast(battle,effect.castFrameKey());Context source=roster.get(effect.actorId());
            if (source == null) {
                if (effect.status() == EffectStatus.ACTIVE) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                continue;
            }
            if(cast==null||!cast.targets().equals(List.of(effect.actorId()))||source.material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).noneMatch(r->r.enabled()&&r.identity().equals(cast.spell())&&Schema2SpellRules.SHIELD.equals(r.definition().algorithm()))||effect.status()==EffectStatus.ACTIVE&&effect.expiresAtTurnNumber()<=battle.turnNumber())throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
        }
        for(ReadyPreparation ready:battle.readyPreparations())if(Set.of(ReadyStatus.ARMED,ReadyStatus.PREPARING).contains(ready.status())&&ready.expiresAtTurnNumber()<=battle.turnNumber())throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
    }

    static UUID key(UUID operation, String role) {
        UUID value = UUID.nameUUIDFromBytes((operation + ":" + role).getBytes(StandardCharsets.UTF_8));
        return new UUID((value.getMostSignificantBits() & ~0xF000L) | 0x4000L,value.getLeastSignificantBits());
    }
    private static final class Draws {
        private final IntUnaryOperator source;
        private final List<Roll> saved;
        private final List<Roll> actual = new ArrayList<>();
        private int cursor;
        Draws(IntUnaryOperator source) { this.source = source; this.saved = null; }
        Draws(List<Roll> saved) { this.source = null; this.saved = List.copyOf(saved); }
        int draw(String purpose, UUID subject, int sides) {
            int value;
            if (saved == null) value = source.applyAsInt(sides);
            else {
                if (cursor >= saved.size()) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                Roll roll = saved.get(cursor++);
                if (!roll.purpose().equals(purpose) || !roll.subjectId().equals(subject) || roll.sides() != sides) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID");
                value = roll.value();
            }
            if (value < 1 || value > sides) throw invalid("S2_COMBAT_RANDOM_RESULT");
            actual.add(new Roll(purpose,subject,sides,value)); return value;
        }
        void complete() { if (saved != null && cursor != saved.size()) throw invalid("ACTION_FLOW_FROZEN_DATA_INVALID"); }
    }
}
