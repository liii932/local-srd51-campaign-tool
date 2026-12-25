package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import java.util.*;
import java.util.regex.Pattern;

import static com.dndtool.module.composition.Schema2CompositionKernel.fighterActionSurgeResource;
import static com.dndtool.module.composition.Schema2CompositionKernel.fighterSecondWindResource;
import static com.dndtool.service.Schema2CombatState.*;

/** Typed combat history, structural validation and capacity reservation. */
public final class Schema2CombatHistory {
    private Schema2CombatHistory() { }

    public static final int MAX_COMBATANTS = 64, MAX_CHARACTER_MEMBERS = 16;
    public static final int MAX_SEGMENT_ROWS = 65_536;
    private static final Pattern TOKEN = Pattern.compile("[A-Z][A-Z0-9_]{0,127}");
    private static final Pattern PROOF_TOKEN = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    // Each local version has one distinct campaign root. A segment boundary never resets a version.
    public static final int MAX_EVENTS = 100_000;
    public static boolean versionFits(long version, int advances) {
        return version >= 0 && advances >= 0 && version < MAX_EVENTS - (long) advances;
    }
    public static final Comparator<UUID> UUID_ORDER = Comparator.comparing(UUID::toString);
    public record Member(UUID characterId, Schema2PreparationIdentity identity, UUID preparationOperationId) { }
    public record Dependency(UUID characterId, long version) { }
    public record Event(UUID operationId, String requestDigest, Command command, List<Dependency> dependencies,
            List<UUID> characterOperations, Battle before, Resolution resolution) {
        public Event { dependencies = List.copyOf(dependencies); characterOperations = List.copyOf(characterOperations); }
        public Battle after() { return resolution.after(); }
    }
    public record History(Battle current, List<Member> members, List<Event> events) {
        public History { members = List.copyOf(members); events = HistorySequence.snapshot(events); }
    }

    public static boolean spatial(History history) {
        return history != null && !history.events().isEmpty() && history.events().getFirst().command() != null
                && history.events().getFirst().command().kind() == Kind.OPEN_SCENE;
    }

    public static void validate(History history) {
        validate(history, 0, new Index());
    }

    private static final class Index {
        final Set<UUID> operations = new HashSet<>();
        final Set<UUID> characters = new HashSet<>();
        final Map<UUID,RuleIdentity> monsters = new HashMap<>();
        final Map<UUID,Integer> firstSeen = new HashMap<>();

        void rewind(History history, int shared) {
            if (shared == history.events().size()) return;
            for (int i = shared; i < history.events().size(); i++) {
                Event event = history.events().get(i);
                operations.remove(event.operationId());
                event.characterOperations().forEach(operations::remove);
            }
            // A simulated arrival must not introduce characters or monsters on a sibling branch.
            firstSeen.entrySet().removeIf(entry -> {
                if (entry.getValue() < shared) return false;
                characters.remove(entry.getKey());
                monsters.remove(entry.getKey());
                return true;
            });
        }
    }

    /** Only the last immutable, successfully checked history can certify an identical prefix. */
    static final class Verifier {
        private final HistoryCheckpoints checkpoints;
        private History checked;
        private Index index;

        Verifier() { this(HistoryCheckpoints.NONE); }
        Verifier(HistoryCheckpoints checkpoints) { this.checkpoints = checkpoints; }

        synchronized void verify(History history) {
            if (checked != null && checked == history) return;
            int shared = checked != null && history != null && checked.members().equals(history.members())
                    ? checkpoints.sharedPrefix(checked.events(), history.events()) : 0;
            History prior = checked;
            Index candidate = shared == 0 ? new Index() : index;
            // The index is mutated in place. A failed suffix must not certify any later request.
            checked = null;
            index = null;
            if (shared > 0) candidate.rewind(prior, shared);
            else if (history != null) {
                var base = checkpoints.scene(history);
                if (base != null) {
                    shared = HistorySequence.archivedSize(history.events());
                    candidate.operations.addAll(base.operations());
                    for (var member : base.members()) candidate.characters.add(member.characterId());
                    candidate.monsters.putAll(base.monsters());
                }
            }
            validate(history, shared, candidate);
            checked = history;
            index = candidate;
        }

        synchronized boolean contains(History history, UUID operation) {
            if (history == checked) return index.operations.contains(operation);
            return history.events().stream().anyMatch(event -> event.operationId().equals(operation)
                    || event.characterOperations().contains(operation));
        }
    }

    private static void validate(History history, int shared, Index index) {
        require(history != null && versionFits(history.events().size() - 1L, 0)
                && history.members().size() <= MAX_CHARACTER_MEMBERS);
        boolean spatial=spatial(history);
        require(spatial || history.members().size()>=2);
        List<UUID> members=history.members().stream().map(Member::characterId).toList();require(new HashSet<>(members).size()==members.size()&&members.equals(members.stream().sorted(UUID_ORDER).toList()));
        for(Member m:history.members()) {uuid(m.characterId());uuid(m.identity().runId());uuid(m.identity().snapshotId());uuid(m.preparationOperationId());}
        var operations = index.operations;
        var knownCharacters = index.characters;
        var knownMonsters = index.monsters;
        Battle previous = shared == 0 ? null : history.events().get(shared - 1).after();
        for (int i = shared; i < history.events().size(); i++) {
            Event e = history.events().get(i);
            uuid(e.operationId());
            require(operations.add(e.operationId()) && Schema2FactSyntax.digest(e.requestDigest())
                    && e.command() != null && e.resolution() != null && Objects.equals(previous, e.before()));
            validateCommand(e.command());
            require(e.after().version()==(previous==null?0:previous.version()+1));
            require(previous==null?e.command().kind()==(spatial?Kind.OPEN_SCENE:Kind.START)
                    :e.command().kind()!=Kind.START&&e.command().kind()!=Kind.OPEN_SCENE&&previous.status()!=Status.ENDED
                    &&previous.combatId().equals(e.after().combatId())&&previous.campaignId().equals(e.after().campaignId())&&previous.combatRule().equals(e.after().combatRule()));
            List<UUID> dependencies=e.dependencies().stream().map(Dependency::characterId).toList();
            require(dependencies.equals(members.stream().filter(dependencies::contains).toList()));
            if (!spatial) require(dependencies.equals(members) && !Schema2CombatRules.placementCommand(e.command())
                    && !Schema2CombatHandoffRules.handles(e.command().kind()));
            for (UUID id : dependencies) if (knownCharacters.add(id)) index.firstSeen.put(id, i);
            for (MonsterInstance monster : e.after().monsters()) {
                RuleIdentity rule = knownMonsters.putIfAbsent(monster.monsterId(), monster.monster());
                if (rule == null) index.firstSeen.put(monster.monsterId(), i);
                require(!members.contains(monster.monsterId()) && (rule == null || rule.equals(monster.monster())));
            }
            List<UUID> currentMembers = spatial && Schema2CombatRules.placementCommand(e.command())
                    ? e.command().deployments().stream().map(Deployment::characterId).sorted(UUID_ORDER).toList()
                    : e.command().kind() == Kind.WITHDRAW
                        ? dependencies.stream().filter(id -> !id.equals(e.command().actorId())).toList() : dependencies;
            Set<UUID> expectedDependencies = new HashSet<>(currentMembers);
            if (previous != null) previous.combatants().stream().map(Combatant::characterId)
                    .filter(knownCharacters::contains).forEach(expectedDependencies::add);
            require(expectedDependencies.equals(new HashSet<>(dependencies)));
            validateState(e.after(),currentMembers,knownCharacters,knownMonsters);
            require(Schema2CombatHandoffRules.transition(previous, e.after(), e.command(), e.operationId())
                    .equals(e.after().handoff()));
            if (previous != null && previous.status() == Status.ACTIVE) validateCombatEligibility(previous, e.command());
            for (var batch : e.after().saveDamageBatches()) {
                if (!batch.releaseOperationId().equals(e.operationId())) continue;
                require(!e.after().captive(batch.sourceId()) && batch.targetProof().candidates().stream()
                        .allMatch(candidate -> Schema2SaveDamageRules.validCaptureEvidence(e.after(), candidate)));
            }
            if (e.command().castInput()!=null) {
                CastInput input=e.command().castInput();
                require(input.targets().stream().allMatch(target -> dependencies.contains(target)
                        || input.slotLevel()==0 && e.after().monsters().stream().anyMatch(monster -> monster.monsterId().equals(target))));
            }
            for (Dependency d : e.dependencies()) require(Schema2CharacterRuntime.versionFits(d.version(), 0));
            validateExplorationMovement(e);
            boolean recoveringItem = e.command().kind() == Kind.RECOVER_DROPPED_ITEM;
            require(e.characterOperations().size()==e.resolution().healthChanges().size()+e.resolution().ammunitionUses().size()+(recoveringItem ? 1 : 0)
                    && e.characterOperations().size()<=MAX_COMBATANTS * 2);
            if (recoveringItem) {
                require(spatial && previous.status() == Status.EXPLORATION && previous.activeFlow() == null
                        && dependencies.contains(e.command().actorId())
                        && e.after().equals(Schema2CombatRules.withVersion(previous, previous.version() + 1))
                        && e.resolution().healthChanges().isEmpty() && e.resolution().ammunitionUses().isEmpty()
                        && e.resolution().rolls().isEmpty() && e.resolution().turnUndeadSaves().isEmpty()
                        && e.resolution().facts().equals(List.of(new CombatFact(Kind.RECOVER_DROPPED_ITEM.name(),
                                e.command().actorId(), e.command().itemId(), null))));
            }
            if (Schema2MonsterRules.changesDisposition(e.command().kind())) {
                require(spatial && previous != null && previous.status() == Status.EXPLORATION && previous.activeFlow() == null
                        && e.after().equals(Schema2CombatRules.withVersion(
                                Schema2MonsterRules.changeDisposition(previous, e.command()), previous.version() + 1))
                        && e.resolution().healthChanges().isEmpty() && e.resolution().ammunitionUses().isEmpty()
                        && e.resolution().rolls().isEmpty() && e.resolution().turnUndeadSaves().isEmpty()
                        && e.resolution().facts().equals(List.of(new CombatFact(e.command().kind().name(),
                                e.command().actorId(), previous.combatId(), null))));
            }
            if (e.command().kind() == Kind.EXPLORATION_ADVANCE_TIME) {
                require(previous != null && previous.status() == Status.EXPLORATION && previous.activeFlow() == null
                        && e.resolution().rolls().isEmpty() && e.resolution().ammunitionUses().isEmpty()
                        && e.resolution().turnUndeadSaves().isEmpty() && e.resolution().healthChanges().size() == dependencies.size()
                        && e.resolution().healthChanges().stream().allMatch(change -> change.timeAdvance()
                                && change.seconds() == e.command().seconds()));
            }
            for(UUID child:e.characterOperations()) {uuid(child);require(operations.add(child));}
            for(HealthChange change:e.resolution().healthChanges()) {
                uuid(change.frameKey()); require(dependencies.contains(change.characterId()) && change.before()!=null && change.after()!=null
                        && change.characterId().equals(change.before().characterId()) && change.characterId().equals(change.after().characterId())
                        && change.after().version()==change.before().version()+1 && change.damageAmount()>=0 && change.damageAmount()<=65535);
                require(change.resource()!=null ? change.resource().ruleType().equals("character.resource") && change.resourceAmount()>=1
                        && change.healthResult()==null && change.damageAmount()==0 && !change.critical() && !change.deathSave() && !change.timeAdvance() && !change.healing()
                        : change.resourceAmount()==0 && change.healthResult()!=null);
                require(!change.healing() || !change.critical() && !change.deathSave() && !change.timeAdvance());
                require(!change.timeAdvance() || change.seconds() <= 60 || (e.command().kind() == Kind.COMPLETE_MONSTER_REST
                        || e.command().kind() == Kind.EXPLORATION_ADVANCE_TIME)
                            && change.seconds() <= Schema2CombatTimeRules.MAX_EXPLORATION_SECONDS);
            }
            validateCastResults(e);validateExtendedTransition(e);validateMeleeTransition(e);validateMonsterAttackTransition(e);
            validateSpellBatchTransition(e);
            validateCantripResults(e);
            validateSneakAttackTransition(e);
            validateKnockoutTransition(e);
            validateWeaponAttackStart(e);validateRangedAttackTransition(e);validateOpeningTransition(e);validateObservationTransition(e);validateAttackObservationTransition(e);
            Schema2TurnUndeadRules.validateTransition(e);
            require(e.resolution().rolls().size()<=512&&e.resolution().facts().size()<=512&&e.command().path().size()<=64&&e.command().deployments().size()<=MAX_COMBATANTS&&e.command().tieBreakOrder().size()<=MAX_COMBATANTS);
            for(Roll r:e.resolution().rolls()) {uuid(r.subjectId());require(token(r.purpose())&&r.sides()>=2&&r.sides()<=20&&r.value()>=1&&r.value()<=r.sides());}
            for(CombatFact f:e.resolution().facts())require(token(f.kind())&&(f.reason()==null||token(f.reason())));
            require(eventFactCount(e) <= MAX_SEGMENT_ROWS);
            previous = e.after();
        }
        require(previous.equals(history.current())&&knownCharacters.equals(new HashSet<>(members)));
    }

    private static void validateExplorationMovement(Event event) {
        Command command = event.command();
        Resolution resolution = event.resolution();
        if (command.kind() != Kind.EXPLORATION_MOVE) {
            require(resolution.explorationMovement() == null);
            return;
        }
        Battle before = event.before();
        require(before != null && before.status() == Status.EXPLORATION && before.activeFlow() == null
                && event.after().status() == Status.EXPLORATION && before.flows().equals(event.after().flows())
                && resolution.rolls().isEmpty() && resolution.ammunitionUses().isEmpty()
                && resolution.turnUndeadSaves().isEmpty());
        UUID actor = command.actorId(), owner = Schema2CombatRules.key(event.operationId(), "scene-owner");
        Position origin = member(before, actor).position(), from = origin;
        for (Position to : command.path()) {
            require(from.distanceFeet(to) == 5 && before.combatants().stream()
                    .noneMatch(other -> !actor.equals(other.characterId()) && to.equals(other.position())));
            from = to;
        }
        require(from.equals(member(event.after(), actor).position())
                && new Movement(owner, actor, origin, command.path(), command.path().size(),
                        command.path().size() * 5, MovementStatus.COMPLETED, null, false, 0).equals(resolution.explorationMovement()));
        require(event.dependencies().stream().map(Dependency::characterId).toList()
                .equals(resolution.healthChanges().stream().map(HealthChange::characterId).toList()));
        for (var change : resolution.healthChanges())
            require(change.timeAdvance() && owner.equals(change.frameKey()) && change.seconds() == 6);
    }
    private static void validateCombatEligibility(Battle battle, Command command) {
        require(!battle.captive(command.actorId()) && !battle.captive(command.targetId()));
        if (command.castInput() != null) require(command.castInput().targets().stream().noneMatch(battle::captive));
        var ready = command.readyInput();
        if (ready != null) require(!battle.captive(ready.trigger().subjectId()) && !battle.captive(ready.targetId()));
    }
    private static void validateCastResults(Event event) {
        boolean secondWind = event.command().kind() == Kind.SECOND_WIND;
        boolean actionSurge = event.command().kind() == Kind.ACTION_SURGE;
        boolean channel = Schema2ChannelDivinityRules.handles(event.command().kind());
        if (secondWind) validateSecondWindResults(event);
        if (actionSurge) validateActionSurgeResults(event);
        if (channel) validateChannelDivinityResults(event);
        Map<UUID,CastAttempt> retained=new HashMap<>();
        if(event.before()!=null)for(Flow flow:event.before().flows())for(CastAttempt cast:flow.casts())require(retained.put(cast.frameKey(),cast)==null);
        List<CastAttempt> created=new ArrayList<>(),completedHealing=new ArrayList<>();Set<UUID> seen=new HashSet<>();
        for(Flow flow:event.after().flows())for(CastAttempt cast:flow.casts()) {
            require(seen.add(cast.frameKey()));CastAttempt old=retained.remove(cast.frameKey());
            if(old==null) {
                if (cast.slotLevel()==0) validateCantripDeclaration(event,cast);
                else created.add(cast);
            }
            else {
                require(old.actorId().equals(cast.actorId())&&old.castingRule().equals(cast.castingRule())&&old.spell().equals(cast.spell())&&old.targets().equals(cast.targets())
                        &&Objects.equals(old.slotResource(),cast.slotResource())&&old.slotLevel()==cast.slotLevel()&&Objects.equals(old.materialItemId(),cast.materialItemId())
                        &&old.healingModifier()==cast.healingModifier()&&Objects.equals(old.targetCastFrameKey(),cast.targetCastFrameKey())&&Objects.equals(old.readyKey(),cast.readyKey())&&Objects.equals(old.coneDirection(),cast.coneDirection())
                        &&Objects.equals(old.sculptSpells(),cast.sculptSpells()));
                if(old.status()==CastStatus.RESOLVED||old.status()==CastStatus.COUNTERED||old.status()==CastStatus.INTERRUPTED)require(old.equals(cast));
                else require(cast.status()==old.status()||cast.status()==CastStatus.RESOLVED||cast.status()==CastStatus.COUNTERED||old.status()==CastStatus.PENDING&&(cast.status()==CastStatus.HELD||(cast.coneDirection()!=null||cast.slotLevel()==0)&&cast.status()==CastStatus.INTERRUPTED));
            }
            if(!cast.healingDice().isEmpty()&&(old==null||old.healingDice().isEmpty()))completedHealing.add(cast);
        }
        require(retained.isEmpty());
        List<HealthChange> changes = secondWind || actionSurge || channel ? List.of() : event.resolution().healthChanges();
        List<HealthChange> costs=changes.stream().filter(c->c.resource()!=null).toList();
        require(created.size()==costs.size());Set<UUID> costFrames=new HashSet<>();
        CastInput input=event.command().castInput();
        if(input!=null&&!input.sculptedTargets().isEmpty())
            require(event.command().kind()==Kind.CAST&&created.size()==1&&created.getFirst().sculptSpells()!=null);
        for(CastAttempt cast:created) {
            var matches=costs.stream().filter(c->c.frameKey().equals(cast.frameKey())).toList();require(matches.size()==1&&costFrames.add(cast.frameKey()));
            var cost=matches.getFirst();require(cost.characterId().equals(cast.actorId())&&cost.resource().equals(cast.slotResource())&&cost.resourceAmount()==1);
            if(cast.sculptSpells()!=null)validateSculptDeclaration(event,cast,cost);
        }
        List<HealthChange> healing=changes.stream().filter(HealthChange::healing).toList();
        if(event.command().kind()!=Kind.EXPLORATION_HEALTH)require(healing.size()==completedHealing.size());
        for(CastAttempt cast:completedHealing) {
            Set<UUID> frames=new HashSet<>(Set.of(cast.frameKey()));
            if(cast.readyKey()!=null) {
                var preparation=event.after().readyPreparations().stream().filter(r->r.readyKey().equals(cast.readyKey())&&Objects.equals(r.heldCastFrameKey(),cast.frameKey())).toList();require(preparation.size()==1);
                Set<UUID> earlier=new HashSet<>();if(event.before()!=null)for(Flow flow:event.before().flows())for(ReadyRelease release:flow.readyReleases())earlier.add(release.frameKey());
                for(Flow flow:event.after().flows())for(ReadyRelease release:flow.readyReleases())if(release.readyKey().equals(cast.readyKey())&&release.completed()&&!earlier.contains(release.frameKey()))frames.add(release.frameKey());
            }
            var matches=healing.stream().filter(c->frames.contains(c.frameKey())).toList();require(matches.size()==1&&cast.targets().size()==1);
            var result=matches.getFirst();require(result.characterId().equals(cast.targets().getFirst())&&result.damageAmount()==cast.requestedHealing()
                    &&result.healthResult().dice().equals(cast.healingDice())&&result.healthResult().rolledAmount()==cast.requestedHealing()&&result.healthResult().appliedAmount()==cast.appliedHealing());
        }
    }

    private static void validateSculptDeclaration(Event event, CastAttempt cast, HealthChange cost) {
        var input = event.command().castInput();
        var before = event.before();
        var selection = cast.sculptSpells();
        require(before!=null&&before.status()==Status.ACTIVE&&before.activeFlow()==null&&event.command().kind()==Kind.CAST
                &&cast.actorId().equals(event.command().actorId())&&cast.actorId().equals(before.activeActor())
                &&input!=null&&input.slotLevel()==1&&input.castingRule().equals(cast.castingRule())&&input.spell().equals(cast.spell())
                &&Objects.equals(input.coneDirection(),cast.coneDirection())&&input.sculptedTargets().equals(selection.targets())
                &&cost.before().features().stream().anyMatch(acquired -> acquired.feature().equals(selection.feature())));
        var origin = member(before,cast.actorId()).position();
        for (UUID target : selection.targets()) {
            require(Schema2ObservationRules.visible(before,cast.actorId(),target)
                    &&Schema2SaveDamageRules.inside(origin,member(before,target).position(),cast.coneDirection()));
        }
    }

    private static void validateCantripDeclaration(Event event, CastAttempt cast) {
        Battle before = event.before();
        Command command = event.command();
        CastInput input = command.castInput();
        require(before!=null && before.status()==Status.ACTIVE && before.activeFlow()==null
                && command.kind()==Kind.CAST && cast.actorId().equals(command.actorId())
                && cast.actorId().equals(before.activeActor()) && input!=null && input.slotLevel()==0
                && input.castingRule().equals(cast.castingRule()) && input.spell().equals(cast.spell())
                && input.targets().equals(cast.targets()));
        Combatant prior = member(before,cast.actorId());
        Combatant after = member(event.after(),cast.actorId());
        boolean incapacitated = event.resolution().healthChanges().stream()
                .anyMatch(change -> change.characterId().equals(cast.actorId()) && change.after().hitPoints()==0);
        require(prior.actionAvailable() && after.actionsRemaining()==(incapacitated?0:prior.actionsRemaining()-1)
                && after.bonusActionsRemaining()==(incapacitated?0:prior.bonusActionsRemaining())
                && event.resolution().ammunitionUses().isEmpty());
    }

    private static void validateCantripResults(Event event) {
        Map<UUID,CastAttempt> priorCasts = new HashMap<>();
        Map<UUID,AttackAttempt> priorAttacks = new HashMap<>();
        if (event.before()!=null) for (Flow flow : event.before().flows()) {
            for (CastAttempt cast : flow.casts()) if (cast.slotLevel()==0) priorCasts.put(cast.frameKey(),cast);
            for (AttackAttempt attack : flow.attacks()) if (attack.spellAttack()!=null) priorAttacks.put(attack.frameKey(),attack);
        }
        var expectedRolls = new ArrayList<Roll>();
        int declared = 0;
        for (Flow flow : event.after().flows()) {
            for (CastAttempt cast : flow.casts()) {
                if (cast.slotLevel()!=0) continue;
                var old = priorCasts.get(cast.frameKey());
                if (old==null) declared++;
                if (cast.sacredFlame()==null || old!=null && old.sacredFlame()!=null) continue;
                UUID target = cast.targets().getFirst();
                var outcome = cast.sacredFlame();
                var save = outcome.savingThrow();
                String purpose = Schema2ActionFlowRules.SACRED_FLAME_DEX;
                if (save.firstD20()!=null) expectedRolls.add(new Roll(purpose+"_D20",target,20,save.firstD20()));
                if (save.secondD20()!=null) expectedRolls.add(new Roll(purpose+"_SECOND_D20",target,20,save.secondD20()));
                if (save.blessingD4()!=null) expectedRolls.add(new Roll(purpose+"_BLESS_D4",target,4,save.blessingD4()));
                validateCantripDamage(event,expectedRolls,"SACRED_FLAME_DAMAGE",cast.frameKey(),cast.actorId(),target,outcome.damage(),false);
            }
            for (AttackAttempt attack : flow.attacks()) {
                if (attack.spellAttack()==null || attack.status()!=AttackStatus.RESOLVED) continue;
                var old = priorAttacks.get(attack.frameKey());
                if (old!=null && old.status()==AttackStatus.RESOLVED) continue;
                validateCantripDamage(event,expectedRolls,"FIRE_BOLT_DAMAGE",attack.frameKey(),attack.actorId(),
                        attack.targetId(),attack.spellAttack().damage(),attack.critical());
            }
        }
        require(declared==(event.command().castInput()!=null && event.command().castInput().slotLevel()==0 ? 1 : 0));
        require(event.resolution().rolls().stream().filter(roll -> roll.purpose().equals("FIRE_BOLT_DAMAGE")
                || roll.purpose().startsWith("SACRED_FLAME_")).toList().equals(expectedRolls));
    }

    private static void validateCantripDamage(Event event, List<Roll> expectedRolls, String purpose, UUID frame,
            UUID caster, UUID target, AttackDamageComponent damage, boolean critical) {
        int amount = damage==null ? 0 : damage.effectiveDamage();
        if (damage!=null)
            for (int die : damage.dice()) expectedRolls.add(new Roll(purpose,caster,damage.diceSides(),die));
        var changes = event.resolution().healthChanges().stream()
                .filter(change -> change.frameKey().equals(frame)).toList();
        if (event.dependencies().stream().anyMatch(dependency -> dependency.characterId().equals(target))) {
            require(changes.size()==(amount>0?1:0));
            if (amount>0) {
                var change = changes.getFirst();
                require(change.characterId().equals(target) && change.damageAmount()==amount && change.critical()==critical
                        && change.resource()==null && !change.healing() && !change.deathSave() && !change.timeAdvance());
            }
        } else {
            require(changes.isEmpty() && event.before()!=null);
            var before = Schema2MonsterRules.instance(event.before(),target);
            var after = Schema2MonsterRules.instance(event.after(),target);
            require(after.hitPoints()==Math.max(0,before.hitPoints()-amount));
        }
    }

    private static void validateChannelDivinityResults(Event event) {
        Command command = event.command();
        UUID actor = command.actorId();
        Battle before = event.before();
        Resolution result = event.resolution();
        require(before != null && before.status() == Status.ACTIVE && before.activeFlow() == null
                && actor.equals(before.activeActor()) && !before.surprised(actor)
                && before.flows().equals(event.after().flows()) && before.turnNumber() == event.after().turnNumber()
                && !result.healthChanges().isEmpty() && result.ammunitionUses().isEmpty());
        Combatant caster = member(before, actor);
        require(caster.actionAvailable() && before.combatants().stream()
                .map(c -> c.characterId().equals(actor) ? c.spendAction() : c).toList().equals(event.after().combatants()));
        UUID reference = Schema2ChannelDivinityRules.reference(event.operationId());
        HealthChange cost = result.healthChanges().getFirst();
        require(reference.equals(cost.frameKey()) && actor.equals(cost.characterId()) && cost.before().level() == 2
                && cost.before().hitPoints() > 0 && Schema2FeatureSupport.isClericChannelDivinityResource(cost.resource())
                && cost.resourceAmount() == 1 && result.facts().contains(new CombatFact(command.kind().name(), actor, reference, null)));
        if (command.kind() == Kind.TURN_UNDEAD) {
            require(result.healthChanges().size() == 1);
            return;
        }
        require(result.rolls().isEmpty() && result.turnUndeadSaves().isEmpty()
                && command.healingAllocations().stream().mapToInt(HealingAllocation::amount).sum()
                    <= Schema2ChannelDivinityRules.MAX_HEALING_POOL);
        var expectedMonsters = new ArrayList<>(before.monsters());
        int nextChange = 1;
        for (var allocation : command.healingAllocations()) {
            UUID target = allocation.targetId();
            int amount = allocation.amount();
            require(!before.captive(target) && caster.position().distanceFeet(member(before, target).position()) <= 30);
            if (Schema2MonsterRules.isMonster(before, target)) {
                var monster = Schema2MonsterRules.instance(before, target);
                require(!monster.dead());
                expectedMonsters.set(before.monsters().indexOf(monster), monster.withHitPoints(monster.hitPoints() + amount));
            } else {
                require(nextChange < result.healthChanges().size());
                var change = result.healthChanges().get(nextChange++);
                require(target.equals(change.characterId()) && reference.equals(change.frameKey()) && change.healing()
                        && change.damageAmount() == amount && change.after().hitPoints() == change.before().hitPoints() + amount
                        && change.after().hitPoints() <= change.before().maximumHitPoints() / 2
                        && change.healthResult().equals(new Schema2CharacterRuntime.HealthResult(List.of(), null, null, amount, amount))
                        && (!target.equals(actor) || change.before().equals(cost.after())));
            }
        }
        require(nextChange == result.healthChanges().size() && expectedMonsters.equals(event.after().monsters()));
    }

    private static void validateSecondWindResults(Event event) {
        UUID actor = event.command().actorId();
        Battle before = event.before();
        var resolution = event.resolution();
        require(before != null && before.status() == Status.ACTIVE && before.activeFlow() == null
                && actor.equals(before.activeActor()) && resolution.healthChanges().size() == 2 && resolution.rolls().size() == 1);
        Combatant predecessor = member(before, actor);
        require(predecessor.bonusActionsRemaining() > 0
                && before.combatants().stream().map(a -> a.characterId().equals(actor) ? a.spendBonusAction() : a)
                        .toList().equals(event.after().combatants()));
        HealthChange cost = resolution.healthChanges().getFirst(), healing = resolution.healthChanges().getLast();
        Roll roll = resolution.rolls().getFirst();
        int requested = roll.value() + cost.before().level();
        require(actor.equals(cost.characterId()) && actor.equals(healing.characterId()) && cost.before().hitPoints() > 0
                && fighterSecondWindResource(cost.before().characterClass()).equals(cost.resource()) && cost.resourceAmount() == 1
                && cost.after().equals(healing.before()) && cost.frameKey().equals(healing.frameKey())
                && roll.equals(new Roll(Schema2CombatRules.SECOND_WIND_ROLL, actor, 10, roll.value()))
                && healing.healing() && healing.damageAmount() == requested
                && healing.healthResult().equals(new Schema2CharacterRuntime.HealthResult(List.of(roll.value()), null, null, requested,
                        (int) Math.min(requested, healing.before().maximumHitPoints() - healing.before().hitPoints())))
                && resolution.facts().equals(List.of(new CombatFact(Kind.SECOND_WIND.name(), actor, cost.frameKey(), "BONUS_ACTION"))));
    }

    private static void validateActionSurgeResults(Event event) {
        UUID actor = event.command().actorId();
        Battle before = event.before();
        Resolution resolution = event.resolution();
        require(before != null && before.status() == Status.ACTIVE && before.activeFlow() == null
                && before.activeActor().equals(actor) && !before.surprised(actor)
                && resolution.rolls().isEmpty() && resolution.ammunitionUses().isEmpty()
                && resolution.healthChanges().size() == 1);
        Combatant predecessor = member(before, actor);
        require(!predecessor.actionSurged()
                && before.combatants().stream().map(member -> actor.equals(member.characterId()) ? member.grantActionSurge() : member)
                        .toList().equals(event.after().combatants()));
        HealthChange cost = resolution.healthChanges().getFirst();
        UUID reference = Schema2CombatRules.actionSurgeReference(event.operationId());
        require(actor.equals(cost.characterId()) && cost.before().hitPoints() > 0
                && fighterActionSurgeResource(cost.before().characterClass()).equals(cost.resource())
                && cost.resourceAmount() == 1 && reference.equals(cost.frameKey())
                && resolution.facts().equals(List.of(new CombatFact(Kind.ACTION_SURGE.name(), actor, reference, "EXTRA_ACTION"))));
    }
    /** Every operation can begin a new segment. Only versions and the global budgets span segments. */
    static void checkDepartureCapacity(History previous, Event event) {
        Battle scene = event.after();
        int suffix = scene.status() == Status.ENDED ? 0 : scene.combatants().isEmpty() ? 1 : 2;
        if (!versionFits(previous == null ? 0 : previous.events().size(), suffix)
                || eventFactCount(event) > MAX_SEGMENT_ROWS)
            throw new Schema2RuntimeFactsException("S2_COMBAT_CAPACITY");
    }

    /** Reserves the complete mandatory suffix before an accepted prefix consumes any die. */
    public static void checkReservedCapacity(History previous, Battle before, int suffixEvents,
            int rosterSize, int remainingPath) {
        checkReservedCapacity(previous, before, suffixEvents, rosterSize, remainingPath, 0);
    }

    static void checkReservedCapacity(History previous, Battle before, int suffixEvents,
            int rosterSize, int remainingPath, long observationGrowth) {
        if (suffixEvents < 0 || rosterSize < 0 || rosterSize > MAX_COMBATANTS || remainingPath < 0 || remainingPath > 64
                || observationGrowth < 0 || !versionFits(previous == null ? 0 : previous.events().size(), suffixEvents))
            throw new Schema2RuntimeFactsException("S2_COMBAT_CAPACITY");
        long stateSize = before == null ? 1L + 2L * rosterSize : stateFactCount(null, before);
        // The root allowance includes one ordinary attack flow. Each remaining movement
        // boundary can retain a window, all selection/attack frames, source items and dice.
        // A pending decision may replace every collection in its after-state once.
        long addedState = 64L + 100L * rosterSize * remainingPath + observationGrowth;
        long perEvent = 2048L + stateSize + addedState;
        if (perEvent > MAX_SEGMENT_ROWS)
            throw new Schema2RuntimeFactsException("S2_COMBAT_CAPACITY");
    }
    private static void validateState(Battle b,List<UUID> characterMembers,Set<UUID> knownCharacters,Map<UUID,RuleIdentity> knownMonsters) {
        List<UUID> currentMembers=validateMonsterState(b,characterMembers,knownCharacters,knownMonsters);
        try { Schema2ObservationRules.validate(b); }
        catch (IllegalArgumentException malformed) { throw corrupt(); }
        List<UUID> members=new ArrayList<>(knownCharacters);
        members.addAll(knownMonsters.keySet());
        uuid(b.combatId());uuid(b.campaignId());require(b.combatRule()!=null&&b.combatRule().ruleType().equals("adventure.combat")&&b.status()!=null&&b.round()>=1&&b.turnNumber()>=1&&b.version()>=0);
        require(b.combatants().stream().map(Combatant::characterId).toList().equals(currentMembers)
                && (b.initiative().isEmpty() ? Schema2CombatHandoffRules.canHaveEmptyInitiative(b)
                    : b.activeOrdinal()>=0 && b.activeOrdinal()<b.initiative().size()
                        && b.initiative().size()<=currentMembers.size()
                        && (b.status()!=Status.ACTIVE || b.initiative().size()==b.combatParticipants().size())));
        Set<UUID> initiative=new HashSet<>();for(int i=0;i<b.initiative().size();i++) {Initiative n=b.initiative().get(i);require(initiative.add(n.characterId())&&currentMembers.contains(n.characterId())&&n.ordinal()==i&&n.d20()>=1&&n.d20()<=20&&n.dexterityModifier()>=-5&&n.dexterityModifier()<=10&&n.total()==n.d20()+n.dexterityModifier());}
        require(Schema2CombatStateValidator.validOpeningState(b) && Schema2CombatHandoffRules.validState(b));
        for(Combatant c:b.combatants()) {require(c.position()!=null&&c.side()>=0&&c.side()<=15&&c.movementSpentHalfFeet()>=0&&c.movementBonus()>=0&&Schema2CombatStateValidator.validCombatantTurnState(b,c));if(c.sequence()!=null) {AttackSequence s=c.sequence();uuid(s.sequenceKey());require(s.limit()>=1&&s.limit()<=20&&s.performed()>=0&&s.forfeited()>=0&&s.performed()+s.forfeited()<=s.limit()&&s.closed()==(s.performed()+s.forfeited()==s.limit()));}}
        require(b.ongoingEffects().size()<=128);Set<UUID> effectKeys=new HashSet<>();
        for(OngoingEffect effect:b.ongoingEffects()) {
            uuid(effect.effectKey()); require(effectKeys.add(effect.effectKey()) && ruleType(effect.spell(),"adventure.spell") && members.contains(effect.casterId())
                    && !effect.targets().isEmpty() && effect.targets().size()<=MAX_COMBATANTS && new HashSet<>(effect.targets()).size()==effect.targets().size()
                    && members.containsAll(effect.targets()) && effect.startedAtSecond()>=0 && effect.expiresAtSecond()>effect.startedAtSecond() && effect.expiresAtSecond()<=60000000059L
                    && effect.status()!=null && (effect.status()==EffectStatus.ACTIVE ? effect.endReason()==null : token(effect.endReason())));
        }
        require(b.flows().size()<=Schema2CombatRules.MAX_FLOWS&&b.flows().stream().filter(f->f.status()==FlowStatus.ACTIVE).count()<=1);Set<UUID> keys=new HashSet<>();
        for(Flow f:b.flows()) {
            uuid(f.flowKey());require(keys.add(f.flowKey())&&f.frames().size()>=1&&f.frames().size()<=1024&&f.windows().size()<=1024&&f.attacks().size()<=1024&&f.casts().size()<=1024&&f.savingThrows().size()<=1024);
            Map<UUID,Frame> frames=new HashMap<>();for(Frame r:f.frames()) {uuid(r.frameKey());uuid(r.ownerKey());require(keys.add(r.frameKey())&&frames.put(r.frameKey(),r)==null&&r.kind()!=null&&r.status()!=null&&r.invocation()!=null&&r.stage()!=null);}
            Frame root=frames.get(f.rootFrameKey());require(root!=null&&root.parentFrameKey()==null);require(f.status()==FlowStatus.ACTIVE?frames.containsKey(f.leafFrameKey()):f.leafFrameKey()==null);
            for(Frame r:f.frames()) {Set<UUID> chain=new HashSet<>();Frame cursor=r;while(cursor.parentFrameKey()!=null) {require(chain.add(cursor.frameKey())&&chain.size()<=32);cursor=frames.get(cursor.parentFrameKey());require(cursor!=null);}require(cursor.frameKey().equals(f.rootFrameKey()));}
            Set<UUID> windows=new HashSet<>();for(Window w:f.windows()) {uuid(w.windowKey());require(keys.add(w.windowKey())&&windows.add(w.windowKey())&&frames.containsKey(w.ownerFrameKey())&&w.checkpointOrdinal()>=0&&w.checkpointOrdinal()<64&&w.boundaryIndex()>=0&&w.boundaryIndex()<64&&w.opportunities().size()<=128);Set<UUID>actors=new HashSet<>();
                for(int i=0;i<w.opportunities().size();i++) {Opportunity o=w.opportunities().get(i);uuid(o.opportunityKey());require(keys.add(o.opportunityKey())&&actors.add(o.actorId())&&members.contains(o.actorId())&&o.priority()==i&&o.options().size()>=1&&o.options().size()<=32&&new HashSet<>(o.options()).size()==o.options().size()&&(o.selectionFrameKey()==null?o.status()==OpportunityStatus.PENDING:frames.containsKey(o.selectionFrameKey()))&&(o.attackFrameKey()==null||frames.containsKey(o.attackFrameKey()))&&(o.reason()==null||token(o.reason())));for(ReactionOption option:o.options()) {
                    validateOption(option);
                    if(option.kind()==ReactionKind.OPPORTUNITY_ATTACK)
                        require(option.monsterAttack()==null ? knownCharacters.contains(o.actorId())
                                : option.monsterAttack().rule().equals(knownMonsters.get(o.actorId())));
                }}}
            for(Movement m:f.movements()) {uuid(m.movementKey());require(members.contains(m.actorId())&&m.path().size()>=1&&m.path().size()<=64&&m.cursor()>=0&&m.cursor()<=m.path().size()&&m.spent()>=0&&m.status()!=null&&(m.stopReason()==null||token(m.stopReason())));}
            for(AttackAttempt t:f.attacks())require(frames.containsKey(t.frameKey())&&members.contains(t.actorId())&&members.contains(t.targetId())&&(t.spellAttack()!=null||!t.actorId().equals(t.targetId()))&&t.firstD20()>=1&&t.firstD20()<=20&&(t.secondD20()==null||t.secondD20()>=1&&t.secondD20()<=20)&&t.selectedD20()>=1&&t.selectedD20()<=20&&t.damageDice().size()<=40&&t.damageDice().stream().allMatch(v->v!=null&&v>=1&&v<=12)&&t.damageAmount()>=0&&validBlessing(t.blessingEffectKey(),t.blessingD4()));
            for (AttackAttempt attack : f.attacks()) {
                var source = knownMonsters.get(attack.actorId());
                require(source == null ? (attack.itemId()!=null||attack.spellAttack()!=null) && attack.monsterAttack() == null
                        : attack.monsterAttack() != null && source.equals(attack.monsterAttack().action().rule()));
                require(Schema2CombatStateValidator.validAttackSource(attack));
                if (attack.spellAttack()!=null)
                    require(Schema2CombatStateValidator.validSpellAttackLink(f,frames.get(attack.frameKey()),attack));
            }
            Set<UUID> castFrames=new HashSet<>();
            for(CastAttempt cast:f.casts()) {
                require(frames.containsKey(cast.frameKey()) && frames.get(cast.frameKey()).kind()==FrameKind.CAST && castFrames.add(cast.frameKey()) && members.contains(cast.actorId())
                        && (cast.slotLevel()!=0 || knownCharacters.contains(cast.actorId()))
                        && Schema2CombatStateValidator.validCastSource(cast,frames.get(cast.frameKey())) && ruleType(cast.spell(),"adventure.spell")
                        && (cast.coneDirection()==null?!cast.targets().isEmpty():cast.targets().isEmpty()&&cast.coneDirection()>=0&&cast.coneDirection()<8&&cast.readyKey()==null) && cast.targets().size()<=MAX_COMBATANTS
                        && new HashSet<>(cast.targets()).size()==cast.targets().size() && members.containsAll(cast.targets())
                        && (cast.sculptSpells()==null || members.containsAll(cast.sculptSpells().targets()))
                        && cast.healingDice().size()<=20 && cast.healingDice().stream().allMatch(d->d!=null&&d>=1&&d<=12)
                        && cast.status()!=null && cast.healingModifier()>=-5 && cast.healingModifier()<=10 && cast.requestedHealing()>=0 && cast.requestedHealing()<=65535
                        && cast.appliedHealing()>=0 && cast.appliedHealing()<=cast.requestedHealing()
                        && (cast.healingDice().isEmpty() ? cast.requestedHealing()==0 && cast.appliedHealing()==0
                            : cast.effectKey()==null && cast.requestedHealing()==Math.max(0,cast.healingDice().stream().mapToInt(Integer::intValue).sum()+cast.healingModifier())));
                if(cast.materialItemId()!=null)uuid(cast.materialItemId());if(cast.effectKey()!=null)uuid(cast.effectKey());
            }
            for(SavingThrowAttempt save:f.savingThrows()) {
                require(frames.containsKey(save.frameKey()) && members.contains(save.subjectId()) && token(save.kind())
                        && (save.abilityKey()==null || Schema2CharacterRuntime.ABILITIES.contains(save.abilityKey()))
                        && save.d20()>=1 && save.d20()<=20 && save.abilityModifier()>=-5 && save.abilityModifier()<=10
                        && save.proficiencyBonus()>=0 && save.proficiencyBonus()<=6 && validBlessing(save.blessingEffectKey(),save.blessingD4())
                        && save.difficultyClass()>=0 && save.difficultyClass()<=32767
                        && save.total()==save.d20()+save.abilityModifier()+save.proficiencyBonus()+(save.blessingD4()==null?0:save.blessingD4())
                        && save.success()==(save.total()>=save.difficultyClass()));
            }
        }
        require(Schema2SneakAttackRules.validState(b));
        validateExtendedState(b,members);
        try {
            Schema2MeleeControlRules.validate(b);
        } catch (IllegalArgumentException malformed) {
            throw corrupt();
        }
        for (MeleeContest contest : b.meleeControl().contests())
            require(knownCharacters.contains(contest.actorId()) && knownCharacters.contains(contest.targetId()));
    }
    private static void validateWeaponAttackStart(Event event) {
        Command command = event.command();
        if (command.kind() != Kind.ATTACK) return;
        Battle before = event.before(), after = event.after();
        require(before != null && before.activeFlow() == null && command.actorId().equals(before.activeActor())
                && after.flows().size() == before.flows().size() + 1);
        Flow flow = after.flows().getLast();
        require(flow.attacks().size() == 1);
        AttackAttempt attack = flow.attacks().getFirst();
        require(flow.rootFrameKey().equals(attack.frameKey()) && !attack.opportunityAttack()
                && attack.monsterAttack() == null && attack.spellAttack() == null
                && command.actorId().equals(attack.actorId()) && command.targetId().equals(attack.targetId())
                && command.itemId().equals(attack.itemId()));
        Combatant source = member(before, command.actorId()), next = member(after, command.actorId());
        AttackSequence retained = source.sequence(), sequence = next.sequence();
        require(sequence != null && sequence.sequenceKey().equals(attack.sequenceKey()));
        if (source.hasOpenAttackSequence()) {
            require(next.actionsRemaining() == source.actionsRemaining() && sequence.sequenceKey().equals(retained.sequenceKey())
                    && sequence.limit() == retained.limit() && sequence.forfeited() == retained.forfeited()
                    && attack.attackOrdinal() == retained.performed());
        } else {
            require(source.actionAvailable() && next.actionsRemaining() == source.actionsRemaining() - 1
                    && sequence.sequenceKey().equals(Schema2CombatRules.key(event.operationId(), "sequence"))
                    && sequence.forfeited() == 0 && attack.attackOrdinal() == 0);
        }
        boolean spent = attack.rangedAttack() != null || attack.status() == AttackStatus.RESOLVED;
        require(sequence.performed() == attack.attackOrdinal() + (spent ? 1 : 0));
    }

    private static void validateRangedAttackTransition(Event event) {
        Map<UUID, AttackAttempt> retained = new HashMap<>();
        if (event.before() != null) for (Flow flow : event.before().flows()) for (AttackAttempt attack : flow.attacks())
            if (attack.rangedAttack() != null) require(retained.put(attack.frameKey(), attack) == null);
        List<AmmunitionUse> uses = event.resolution().ammunitionUses();
        require(uses.size() <= 1);
        int spent = 0;
        for (Flow flow : event.after().flows()) for (AttackAttempt attack : flow.attacks()) {
            var ranged = attack.rangedAttack();
            if (ranged == null) continue;
            var old = retained.remove(attack.frameKey());
            if (old != null) {
                require(old.status() == AttackStatus.RESOLVED ? old.equals(attack)
                        : old.rangedAttack().equals(ranged) && old.actorId().equals(attack.actorId())
                            && old.targetId().equals(attack.targetId()) && Objects.equals(old.itemId(), attack.itemId())
                            && Objects.equals(old.sequenceKey(), attack.sequenceKey()) && old.attackOrdinal() == attack.attackOrdinal()
                            && old.firstD20() == attack.firstD20() && Objects.equals(old.secondD20(), attack.secondD20())
                            && old.selectedD20() == attack.selectedD20() && old.advantage() == attack.advantage()
                            && old.disadvantage() == attack.disadvantage() && old.abilityModifier() == attack.abilityModifier()
                            && old.proficiencyBonus() == attack.proficiencyBonus() && old.armorClass() == attack.armorClass()
                            && Objects.equals(old.blessingD4(), attack.blessingD4())
                            && Objects.equals(old.blessingEffectKey(), attack.blessingEffectKey()) && old.initialHit() == attack.initialHit()
                            && (old.spellAttack()==null ? attack.spellAttack()==null : attack.spellAttack()!=null
                                && old.spellAttack().castFrameKey().equals(attack.spellAttack().castFrameKey())));
                continue;
            }
            require(event.before() != null && (attack.spellAttack()!=null || attack.frameKey().equals(flow.rootFrameKey())));
            Combatant source = member(event.before(), attack.actorId());
            require(source.position().distanceFeet(attack.aimedPosition()) == ranged.distanceFeet());
            if (attack.monsterAttack()!=null || attack.spellAttack()!=null) continue;
            require(++spent == 1 && uses.size() == 1 && event.command().kind() == Kind.ATTACK
                    && attack.actorId().equals(event.command().actorId()) && attack.targetId().equals(event.command().targetId())
                    && attack.itemId().equals(event.command().itemId()) && attack.actorId().equals(event.before().activeActor()));
            AmmunitionUse use = uses.getFirst();
            require(attack.actorId().equals(use.characterId()) && attack.frameKey().equals(use.frameKey())
                    && ranged.ammunitionItemId().equals(use.itemId()) && use.before() != null && use.after() != null
                    && use.characterId().equals(use.before().characterId())
                    && event.dependencies().contains(new Dependency(use.characterId(), use.before().version()))
                    && use.before().equipment().stream()
                        .anyMatch(item -> item.itemId().equals(use.itemId()) && "CARRIED".equals(item.location()))
                    && Schema2CombatEquipmentFacts.spendAmmunition(use.before(), use.itemId()).equals(use.after()));
        }
        require(retained.isEmpty() && spent == uses.size());
    }

    private static void validateMonsterAttackTransition(Event event) {
        Map<UUID, AttackAttempt> prior = new HashMap<>();
        if (event.before() != null) for (Flow flow : event.before().flows())
            for (AttackAttempt attack : flow.attacks())
                if (attack.monsterAttack() != null) prior.put(attack.frameKey(), attack);
        int created = 0;
        List<Roll> expectedRolls = new ArrayList<>();
        Set<UUID> monsterAttackers = new HashSet<>();
        Command command = event.command();
        for (Flow flow : event.after().flows()) for (AttackAttempt attack : flow.attacks()) {
            if (attack.monsterAttack() == null) continue;
            monsterAttackers.add(attack.actorId());
            AttackAttempt old = prior.remove(attack.frameKey());
            if (old == null) {
                created++;
                expectedRolls.add(new Roll("ATTACK_D20", attack.actorId(), 20, attack.firstD20()));
                if (attack.secondD20() != null) expectedRolls.add(new Roll("ATTACK_D20_SECOND", attack.actorId(), 20, attack.secondD20()));
                require(command.monsterAttackInput() != null && attack.actorId().equals(command.actorId())
                        && attack.monsterAttack().action().equals(command.monsterAttackInput().action())
                        && attack.opportunityAttack() == (command.kind() == Kind.DECLARE_OPPORTUNITY_ATTACK));
                if (attack.opportunityAttack()) {
                    Window window = event.before().activeFlow().windows().stream()
                            .filter(w -> w.windowKey().equals(command.windowKey())).findFirst().orElseThrow(Schema2CombatHistory::corrupt);
                    require(window.trigger().kind() == TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE
                            && window.trigger().subjectId().equals(attack.targetId())
                            && member(event.before(), attack.actorId()).reactionAvailable()
                            && !member(event.after(), attack.actorId()).reactionAvailable());
                } else {
                    Combatant attacker = member(event.before(), attack.actorId());
                    Combatant successor = member(event.after(), attack.actorId());
                    require(attack.targetId().equals(command.targetId()) && event.before().activeActor().equals(attack.actorId())
                            && attacker.actionAvailable() && successor.actionsRemaining() == attacker.actionsRemaining() - 1
                            && successor.bonusActionsRemaining() == attacker.bonusActionsRemaining());
                }
            } else if (old.status() == AttackStatus.RESOLVED) {
                require(old.equals(attack));
            } else {
                require(old.actorId().equals(attack.actorId()) && old.targetId().equals(attack.targetId())
                        && old.monsterAttack().action().equals(attack.monsterAttack().action())
                        && old.monsterAttack().hitBonus() == attack.monsterAttack().hitBonus()
                        && old.monsterAttack().reachFeet() == attack.monsterAttack().reachFeet()
                        && old.monsterAttack().packTacticsAllies().equals(attack.monsterAttack().packTacticsAllies())
                        && old.advantage() == attack.advantage() && old.disadvantage() == attack.disadvantage()
                        && old.initialHit() == attack.initialHit() && old.firstD20() == attack.firstD20()
                        && Objects.equals(old.secondD20(), attack.secondD20()) && old.selectedD20() == attack.selectedD20());
            }
            if (attack.status() != AttackStatus.HIT_PENDING_DAMAGE
                    && (old == null || old.status() == AttackStatus.HIT_PENDING_DAMAGE)) {
                for (var component : attack.monsterAttack().damageComponents()) for (int die : component.dice())
                    expectedRolls.add(new Roll("MONSTER_ATTACK_DAMAGE_" + component.damageType(), attack.actorId(), component.diceSides(), die));
            }
            if (attack.status() == AttackStatus.RESOLVED && (old == null || old.status() != AttackStatus.RESOLVED)) {
                HealthChange damage = null;
                if (event.dependencies().stream().anyMatch(dep -> dep.characterId().equals(attack.targetId()))) {
                    var applied = event.resolution().healthChanges().stream().filter(change -> change.frameKey().equals(attack.frameKey())
                            && change.characterId().equals(attack.targetId()) && change.resource() == null && !change.healing()).toList();
                    require(applied.size() == (attack.damageAmount() > 0 ? 1 : 0));
                    if (!applied.isEmpty()) {
                        damage = applied.getFirst();
                        require(damage.damageAmount() == attack.damageAmount() && damage.critical() == attack.critical());
                    }
                }
                if (attack.monsterAttack().onHit() != null)
                    validateMonsterOnHitTransition(event, attack, damage, expectedRolls);
            }
        }
        require(prior.isEmpty() && created == (command.monsterAttackInput() == null ? 0 : 1));
        var actualRolls = event.resolution().rolls().stream().filter(r -> r.purpose().startsWith("MONSTER_ATTACK_DAMAGE_")
                || r.purpose().startsWith(Schema2ActionFlowRules.MONSTER_HIT_STR + "_")
                || monsterAttackers.contains(r.subjectId()) && Set.of("ATTACK_D20", "ATTACK_D20_SECOND").contains(r.purpose())).toList();
        require(expectedRolls.equals(actualRolls));
    }

    private static void validateMonsterOnHitTransition(Event event, AttackAttempt attack, HealthChange damage,
            List<Roll> expectedRolls) {
        UUID target = attack.targetId();
        var evidence = attack.monsterAttack().onHit();
        var monster = event.after().monsters().stream().filter(m -> m.monsterId().equals(target)).findFirst().orElse(null);
        boolean dead = monster == null ? damage != null && damage.after().health().dead() : monster.dead();
        boolean droppedToZero = attack.damageAmount() > 0
                && (monster == null ? damage != null && damage.after().hitPoints() == 0 : monster.hitPoints() == 0);
        boolean alreadyProne = member(event.before(), target).prone() || droppedToZero;
        require(dead == (evidence.outcome() == OnHitOutcome.TARGET_DEAD) && alreadyProne == evidence.alreadyProne());
        require(evidence.immunitySource() == null || monster != null && monster.monster().equals(evidence.immunitySource()));
        require(member(event.after(), target).prone() == (alreadyProne || evidence.outcome() == OnHitOutcome.PRONE_APPLIED));
        BatchCheck save = evidence.savingThrow();
        if (save == null || save.mode() == CheckMode.AUTO_FAILURE) return;
        String purpose = Schema2ActionFlowRules.MONSTER_HIT_STR;
        expectedRolls.add(new Roll(purpose + "_D20", target, 20, save.firstD20()));
        if (save.secondD20() != null) expectedRolls.add(new Roll(purpose + "_SECOND_D20", target, 20, save.secondD20()));
        if (save.blessingD4() != null) expectedRolls.add(new Roll(purpose + "_BLESS_D4", target, 4, save.blessingD4()));
    }

    private static void validateOpeningTransition(Event event) {
        Command command = event.command();
        Kind kind = command.kind();
        Battle before = event.before(), after = event.after();
        List<Roll> rolls = event.resolution().rolls();
        if (!Schema2ObservationRules.openingHide(kind)) {
            require(rolls.stream().noneMatch(roll -> openingStealthRoll(roll) || openingInitiativeRoll(roll)));
            if (Schema2CombatRules.placementCommand(command)) require(after.initiative().isEmpty());
            else if (before != null) validateTurnTransition(event);
            return;
        }
        require(after.status() == Status.ACTIVE && after.round() == 1 && after.activeOrdinal() == 0
                && (before == null || before.status() == Status.EXPLORATION)
                && after.turnNumber() == (before == null ? 1 : before.turnNumber() + 1));
        List<UUID> roster = after.combatParticipants().stream().map(Combatant::characterId).toList();
        List<UUID> ties = command.tieBreakOrder();
        require(ties.size() == roster.size() && new HashSet<>(ties).containsAll(roster));
        List<Initiative> expectedOrder = after.initiative().stream().sorted(
                Comparator.comparingInt(Initiative::total).reversed().thenComparingInt(row -> ties.indexOf(row.characterId()))).toList();
        require(expectedOrder.equals(after.initiative()));

        OpeningInput opening = command.opening();
        List<OpeningGroup> initiativeGroups = opening == null ? List.of() : opening.initiativeGroups();
        List<OpeningGroup> stealthGroups = opening == null ? List.of() : opening.stealthGroups();
        List<Roll> stealthRolls = rolls.stream().filter(Schema2CombatHistory::openingStealthRoll).toList();
        List<Roll> initiativeRolls = rolls.stream().filter(Schema2CombatHistory::openingInitiativeRoll).toList();
        int initiativeStart = stealthRolls.size();
        require(rolls.subList(0, initiativeStart).equals(stealthRolls)
                && rolls.subList(initiativeStart, initiativeStart + initiativeRolls.size()).equals(initiativeRolls));
        validateInitiativeDraws(event, initiativeGroups, initiativeRolls);
        validateOpeningStealth(event, stealthGroups, stealthRolls);
    }

    private static void validateTurnTransition(Event event) {
        Battle before = event.before(), after = event.after();
        if (event.command().kind() == Kind.WITHDRAW) {
            UUID departing = event.command().actorId();
            require(before.status() == Status.ACTIVE && after.status() == Status.ACTIVE && before.activeFlow() == null
                    && departing.equals(before.activeActor()) && before.handoff().arrivals().contains(departing)
                    && before.handoff().exit().equals(member(before, departing).position())
                    && after.initiative().equals(Schema2CombatHandoffRules.withoutInitiative(before, departing))
                    && after.combatants().stream().map(Combatant::characterId).toList().equals(before.combatants().stream()
                        .map(Combatant::characterId).filter(id -> !departing.equals(id)).toList())
                    && event.resolution().facts().stream().filter(fact -> "CREATURE_WITHDRAWN".equals(fact.kind())).toList()
                        .equals(List.of(new CombatFact("CREATURE_WITHDRAWN", departing, before.combatId(), null))));
            if (after.initiative().isEmpty()) {
                require(after.turnNumber() == before.turnNumber() && after.round() == before.round());
            } else {
                boolean wrapped = before.activeOrdinal() == before.initiative().size() - 1;
                require(after.turnNumber() == before.turnNumber() + 1 && after.activeOrdinal() == (wrapped ? 0 : before.activeOrdinal())
                        && after.round() == before.round() + (wrapped ? 1 : 0));
            }
            return;
        }
        require(before.initiative().equals(after.initiative()));
        if (event.command().kind() == Kind.END_TURN) {
            require(before.status() == Status.ACTIVE && after.status() == Status.ACTIVE
                    && before.activeActor().equals(event.command().actorId()));
            int next = (before.activeOrdinal() + 1) % before.initiative().size();
            require(after.turnNumber() == before.turnNumber() + 1 && after.activeOrdinal() == next
                    && after.round() == before.round() + (next == 0 ? 1 : 0));
            UUID outgoing = before.activeActor();
            if (before.surprised(outgoing))
                require(!after.surprised(outgoing) && member(after, outgoing).reactionAvailable());
        } else {
            require(before.turnNumber() == after.turnNumber() && before.activeOrdinal() == after.activeOrdinal()
                    && before.round() == after.round());
        }
        if (Schema2CombatRules.endCombat(event.command().kind())) {
            require(before.status() == Status.ACTIVE && after.status() == Status.EXPLORATION);
            for (Combatant actor : after.combatants()) if (before.surprised(actor.characterId()))
                require(actor.reactionAvailable());
        }
    }

    private static boolean openingStealthRoll(Roll roll) {
        return Schema2EncounterOpeningRules.STEALTH_ROLL.equals(roll.purpose())
                || Schema2EncounterOpeningRules.STEALTH_SECOND_ROLL.equals(roll.purpose());
    }

    private static boolean openingInitiativeRoll(Roll roll) {
        return "INITIATIVE".equals(roll.purpose()) || "INITIATIVE_SECOND".equals(roll.purpose());
    }

    private static void validateInitiativeDraws(Event event, List<OpeningGroup> groups, List<Roll> rolls) {
        Command command = event.command();
        List<UUID> drawOrder = new ArrayList<>();
        if (command.kind() == Kind.START) {
            for (Deployment deployment : command.deployments()) drawOrder.add(deployment.characterId());
            for (MonsterDeployment deployment : command.monsterDeployments()) drawOrder.add(deployment.monsterId());
        } else {
            drawOrder.addAll(command.tieBreakOrder());
        }

        Map<UUID, UUID> sourceByActor = new HashMap<>();
        for (OpeningGroup group : groups) for (UUID actor : group.members())
            require(drawOrder.contains(actor) && sourceByActor.put(actor, group.rollSource()) == null);
        Map<UUID, Integer> values = new HashMap<>();
        Deque<Roll> draws = new ArrayDeque<>(rolls);
        for (UUID actor : drawOrder) {
            UUID source = sourceByActor.getOrDefault(actor, actor);
            if (values.containsKey(source)) continue;
            int value = openingDraw(draws, "INITIATIVE", source);
            if (!sourceByActor.containsKey(actor) && draws.peekFirst() != null
                    && "INITIATIVE_SECOND".equals(draws.peekFirst().purpose()))
                value = Math.min(value, openingDraw(draws, "INITIATIVE_SECOND", actor));
            values.put(source, value);
        }
        require(draws.isEmpty());
        for (Initiative entry : event.after().initiative()) {
            UUID source = sourceByActor.getOrDefault(entry.characterId(), entry.characterId());
            require(source.equals(entry.rollSource()) && Objects.equals(values.get(source), entry.d20()));
        }
    }

    private static int openingDraw(Deque<Roll> draws, String purpose, UUID source) {
        Roll roll = draws.pollFirst();
        require(roll != null && purpose.equals(roll.purpose()) && source.equals(roll.subjectId())
                && roll.sides() == 20 && roll.value() >= 1 && roll.value() <= 20);
        return roll.value();
    }

    private static void validateOpeningStealth(Event event, List<OpeningGroup> groups, List<Roll> rolls) {
        Battle before = event.before(), after = event.after();
        ObservationState prior = before == null ? ObservationState.EMPTY : before.observation();
        Deque<Roll> draws = new ArrayDeque<>(rolls);
        Deque<ObservationCheck> checks = new ArrayDeque<>(after.observation().checks());
        for (ObservationCheck check : prior.checks()) require(check.equals(checks.pollFirst()));
        List<ObservationCheck> newChecks = List.copyOf(checks);
        Map<UUID, Integer> passiveScores = new HashMap<>();
        Set<UUID> undetectedThreats = new HashSet<>(), detectedThreats = new HashSet<>(), hiders = new HashSet<>();
        for (OpeningGroup group : groups) {
            UUID source = group.rollSource();
            require(!after.captive(source));
            int side = member(after, source).side();
            int first = openingDraw(draws, Schema2EncounterOpeningRules.STEALTH_ROLL, source);
            Integer second = draws.peekFirst() != null && Schema2EncounterOpeningRules.STEALTH_SECOND_ROLL.equals(draws.peekFirst().purpose())
                    ? openingDraw(draws, Schema2EncounterOpeningRules.STEALTH_SECOND_ROLL, source) : null;
            boolean hasDisadvantage = false;
            for (UUID actor : group.members()) {
                Combatant hider = member(after, actor);
                ObservationCheck check = checks.pollFirst();
                require(!after.captive(actor) && hiders.add(actor) && hider.side() == side && check != null
                        && actor.equals(check.actorId()) && source.equals(check.rollSource())
                        && event.operationId().equals(check.openingOperationId()) && check.kind() == event.command().kind()
                        && Schema2ObservationRules.openingHideKey(event.operationId(), actor).equals(check.operationId())
                        && hider.position().equals(check.position()) && check.roll() != null && check.roll().firstD20() == first);
                if (check.roll().disadvantage()) {
                    require(second != null && second.equals(check.roll().secondD20()));
                    hasDisadvantage = true;
                }
                for (ObservationContest contest : check.contests()) {
                    UUID observer = contest.counterpartId();
                    Integer previousScore = passiveScores.putIfAbsent(observer, contest.opposingScore());
                    UUID priorHide = before == null ? null : Schema2ObservationRules.priorHide(before, observer, actor);
                    require(!after.captive(observer) && member(after, observer).side() != hider.side()
                            && Objects.equals(priorHide, contest.previousHideOperationId())
                            && (previousScore == null || previousScore == contest.opposingScore()));
                    (contest.hiddenAfter() ? undetectedThreats : detectedThreats).add(observer);
                }
            }
            require(hasDisadvantage == (second != null));
        }
        require(draws.isEmpty() && checks.isEmpty());
        for (Initiative entry : after.initiative()) if (entry.surprised())
            require(undetectedThreats.contains(entry.characterId()) && !detectedThreats.contains(entry.characterId()));
        Battle baseline = Schema2ObservationRules.withObservation(after, prior);
        require(Schema2ObservationRules.applyOpeningHides(baseline, before == null, newChecks)
                .observation().equals(after.observation()));
    }

    private static void validateObservationTransition(Event event) {
        Battle before = event.before(), after = event.after();
        Kind kind = event.command().kind();
        if (Schema2ObservationRules.openingHide(kind)) return;
        ObservationState prior = before == null ? ObservationState.EMPTY : before.observation();
        ObservationState current = after.observation();
        if (kind == Kind.SET_OBSERVATION_CELL) {
            require(before != null && before.activeFlow() == null && before.status() == after.status()
                    && before.combatants().equals(after.combatants()) && event.resolution().rolls().isEmpty()
                    && event.resolution().healthChanges().isEmpty() && event.resolution().ammunitionUses().isEmpty()
                    && event.resolution().facts().equals(List.of(new CombatFact(kind.name(), null, event.operationId(), null)))
                    && Schema2ObservationRules.setCell(before, event.command().observationCell()).observation().equals(current));
            return;
        }
        require(prior.cells().equals(current.cells()));
        boolean checkAction = Schema2ObservationRules.checkAction(kind);
        require(current.checks().size() == prior.checks().size() + (checkAction ? 1 : 0)
                && current.checks().subList(0, prior.checks().size()).equals(prior.checks()));
        if (kind == Kind.CUNNING_DASH || kind == Kind.CUNNING_DISENGAGE) validateCunningMovement(event);
        if (!checkAction) return;
        ObservationCheck check = current.checks().getLast();
        UUID actorId = event.command().actorId();
        require(before != null && before.status() == Status.ACTIVE && before.activeFlow() == null && actorId.equals(before.activeActor())
                && check.operationId().equals(event.operationId()) && check.kind() == kind && check.actorId().equals(actorId)
                && event.resolution().healthChanges().isEmpty() && event.resolution().ammunitionUses().isEmpty());
        Combatant actor = member(before, actorId);
        require(actor.position().equals(check.position()));
        boolean bonusAction = Schema2ObservationRules.paysBonusAction(kind);
        require(bonusAction ? actor.bonusActionsRemaining() > 0 : actor.actionAvailable());
        require(kind != Kind.CUNNING_HIDE || !before.surprised(actorId));
        Combatant paid = bonusAction ? actor.spendBonusAction() : actor.spendAction();
        Combatant expected = kind == Kind.NIMBLE_DISENGAGE ? paid.withDisengaged() : paid;
        require(after.combatants().equals(before.combatants().stream().map(a -> a.equals(actor) ? expected : a).toList())
                && event.resolution().facts().contains(new CombatFact(kind.name(), actorId, event.operationId(), bonusAction ? "BONUS_ACTION" : null)));
        List<Roll> rolls = new ArrayList<>();
        if (check.roll() != null) {
            String purpose = Schema2ObservationRules.hiding(kind) ? "OBSERVATION_STEALTH" : "OBSERVATION_PERCEPTION";
            rolls.add(new Roll(purpose, actorId, 20, check.roll().firstD20()));
            if (check.roll().secondD20() != null) rolls.add(new Roll(purpose + "_SECOND", actorId, 20, check.roll().secondD20()));
        }
        require(event.resolution().rolls().equals(rolls));
    }

    private static void validateCunningMovement(Event event) {
        Battle before = event.before(), after = event.after();
        UUID actorId = event.command().actorId();
        Kind kind = event.command().kind();
        Resolution resolution = event.resolution();
        require(before != null && before.status() == Status.ACTIVE && before.activeFlow() == null
                && before.activeActor().equals(actorId) && !before.surprised(actorId)
                && !Schema2MonsterRules.isMonster(before, actorId) && before.observation().equals(after.observation())
                && resolution.rolls().isEmpty() && resolution.healthChanges().isEmpty() && resolution.ammunitionUses().isEmpty()
                && resolution.facts().contains(new CombatFact(kind.name(), actorId, before.combatId(), "BONUS_ACTION")));
        Combatant actor = member(before, actorId), successor = member(after, actorId);
        require(actor.bonusActionsRemaining() > 0);
        Combatant paid = actor.spendBonusAction();
        if (kind == Kind.CUNNING_DASH) {
            int addedFeet = successor.movementBonus() - actor.movementBonus();
            require(addedFeet >= 0 && addedFeet <= 120 && addedFeet % 5 == 0);
        }
        var expected = kind == Kind.CUNNING_DISENGAGE ? paid.withDisengaged()
                : new Combatant(paid.characterId(), paid.position(), paid.side(), paid.actionsRemaining(),
                        paid.bonusActionsRemaining(), paid.reactionAvailable(), paid.movementSpentHalfFeet(), successor.movementBonus(),
                        paid.disengaged(), paid.dodging(), paid.sequence(), paid.prone(), paid.actionSurged());
        require(after.combatants().equals(before.combatants().stream().map(a -> a.equals(actor) ? expected : a).toList()));
    }

    private static void validateAttackObservationTransition(Event event) {
        Battle before = event.before();
        if (before == null) return;
        Map<UUID, AttackAttempt> retained = new HashMap<>();
        for (Flow flow : before.flows()) for (AttackAttempt attack : flow.attacks())
            require(retained.put(attack.frameKey(), attack) == null);
        for (Flow flow : event.after().flows()) for (AttackAttempt attack : flow.attacks()) {
            AttackAttempt old = retained.remove(attack.frameKey());
            if (old != null) {
                require(old.attackerSeesTarget() == attack.attackerSeesTarget() && old.targetSeesAttacker() == attack.targetSeesAttacker()
                        && old.targetCover() == attack.targetCover() && old.aimedPosition().equals(attack.aimedPosition())
                        && old.targetAtAimedPosition() == attack.targetAtAimedPosition());
                if (old.status() == AttackStatus.RESOLVED) require(old.equals(attack));
                continue;
            }
            if (!flow.rootFrameKey().equals(attack.frameKey()) && !attack.opportunityAttack() && attack.spellAttack()==null) continue;
            UUID sourceId = attack.actorId(), targetId = attack.targetId();
            Position aim = Schema2ObservationRules.knownPosition(before, sourceId, targetId);
            boolean present = member(before, targetId).position().equals(aim);
            if (attack.spellAttack()!=null && attack.spellAttack().unseenDeadAtAim()) {
                require(present && !Schema2ObservationRules.visible(before,sourceId,targetId));
                var monster = before.monsters().stream().filter(subject -> subject.monsterId().equals(targetId)).findFirst();
                if (monster.isPresent()) require(monster.orElseThrow().dead());
                present = false;
            }
            require(attack.aimedPosition().equals(aim) && attack.targetAtAimedPosition() == present
                    && attack.targetCover() == Schema2ObservationRules.cover(before, member(before, sourceId).position(), aim)
                    && attack.attackerSeesTarget() == (present && Schema2ObservationRules.visible(before, sourceId, targetId))
                    && attack.targetSeesAttacker() == (present && Schema2ObservationRules.visible(before, targetId, sourceId)));
        }
        require(retained.isEmpty());
    }

    private static void validateSneakAttackTransition(Event event) {
        Battle before = event.before();
        Battle after = event.after();
        Command command = event.command();
        boolean decision = Schema2SneakAttackRules.decision(command.kind());
        var prior = new HashMap<UUID, AttackAttempt>();
        if (before != null) for (Flow flow : before.flows()) for (AttackAttempt attack : flow.attacks())
            if (attack.sneakAttack() != null) prior.put(attack.frameKey(), attack);
        AttackAttempt answered = null;
        for (Flow flow : after.flows()) for (AttackAttempt attack : flow.attacks()) {
            var evidence = attack.sneakAttack();
            if (evidence == null) continue;
            AttackAttempt old = prior.remove(attack.frameKey());
            if (old == null) {
                require(!decision && before != null && evidence.status() == SneakAttackStatus.PENDING
                        && evidence.turnNumber() == before.turnNumber() && after.turnNumber() == before.turnNumber()
                        && event.resolution().healthChanges().stream().noneMatch(change -> change.frameKey().equals(attack.frameKey()))
                        && after.monsters().stream().noneMatch(monster ->
                                monster.monsterId().equals(evidence.nearbyEnemyId()) && monster.hitPoints() == 0));
            } else if (decision && attack.frameKey().equals(command.leafKey())) {
                Flow active = before.activeFlow();
                SneakAttackStatus expected = command.kind() == Kind.USE_SNEAK_ATTACK
                        ? SneakAttackStatus.USED : SneakAttackStatus.DECLINED;
                require(answered == null && active != null && active.flowKey().equals(command.flowKey())
                        && active.leafFrameKey().equals(command.leafKey()) && flow.flowKey().equals(command.flowKey())
                        && old.actorId().equals(command.actorId()) && old.sneakAttack().status() == SneakAttackStatus.PENDING
                        && evidence.equals(new SneakAttackEvidence(expected, old.sneakAttack().turnNumber(),
                                old.sneakAttack().nearbyEnemyId(), evidence.damageDice()))
                        && attack.status() != AttackStatus.HIT_PENDING_DAMAGE
                        && attack.equals(old.withOutcome(old.finalArmorClass(), old.hit(), old.critical(),
                                attack.damageDice(), attack.damageAmount(), attack.status(), null, null, evidence, attack.knockout()))
                        && after.turnNumber() == before.turnNumber());
                validateSneakAttackDamage(event, flow, attack);
                answered = attack;
            } else if (old.status() == AttackStatus.DAMAGE_PENDING_OUTCOME) require(evidence.equals(old.sneakAttack()));
            else require(old.equals(attack));
        }
        require(prior.isEmpty() && decision == (answered != null));
        if (!decision) require(event.resolution().rolls().stream().noneMatch(roll ->
                roll.purpose().equals(Schema2SneakAttackRules.DAMAGE_ROLL)));
    }

    private static void validateSneakAttackDamage(Event event, Flow flow, AttackAttempt attack) {
        var extra = attack.sneakAttack().damageDice();
        var rolls = event.resolution().rolls();
        require(rolls.size() >= attack.damageDice().size());
        UUID actor = attack.actorId();
        int weaponSides = rolls.getFirst().sides();
        List<Roll> expected = new ArrayList<>();
        attack.damageDice().forEach(die -> expected.add(new Roll("DAMAGE", actor, weaponSides, die)));
        extra.forEach(die -> expected.add(new Roll(Schema2SneakAttackRules.DAMAGE_ROLL,
                actor, Schema2SneakAttackRules.DAMAGE_DIE, die)));

        var saves = flow.savingThrows().stream().filter(save -> save.frameKey().equals(attack.frameKey())).toList();
        require(saves.size() <= 1);
        UUID target = attack.targetId();
        int amount = attack.damageAmount();
        for (SavingThrowAttempt save : saves) {
            require(amount > 0 && save.subjectId().equals(target) && save.kind().equals("CONCENTRATION")
                    && save.difficultyClass() == Math.max(10, amount / 2));
            expected.add(new Roll("CONCENTRATION_D20", target, 20, save.d20()));
            if (save.blessingD4() != null) expected.add(new Roll("BLESS_CONCENTRATION", target, 4, save.blessingD4()));
        }
        require(rolls.equals(expected) && event.resolution().ammunitionUses().isEmpty());

        int raw = Math.max(0, attack.abilityModifier() + attack.damageDice().stream().mapToInt(Integer::intValue).sum()
                + extra.stream().mapToInt(Integer::intValue).sum());
        var changes = event.resolution().healthChanges();
        var monster = event.before().monsters().stream().filter(subject -> subject.monsterId().equals(target)).findFirst();
        boolean pending = attack.status() == AttackStatus.DAMAGE_PENDING_OUTCOME;
        if (monster.isPresent()) {
            require(changes.isEmpty() && saves.isEmpty()
                    && (amount == 0 || amount == raw || amount == raw / 2 || amount == raw * 2 || amount == raw / 2 * 2)
                    && event.after().monsters().stream().anyMatch(subject -> subject.monsterId().equals(target)
                            && (pending ? subject.equals(monster.get())
                                    : subject.hitPoints() == Math.max(0, monster.get().hitPoints() - amount))));
        } else {
            require(amount == raw && changes.size() == (!pending && amount > 0 ? 1 : 0));
            for (HealthChange change : changes)
                require(change.frameKey().equals(attack.frameKey()) && change.characterId().equals(target)
                        && change.damageAmount() == amount && change.critical() == attack.critical()
                        && change.resource() == null && !change.healing() && !change.timeAdvance() && !change.deathSave());
        }
    }

    private static void validateKnockoutTransition(Event event) {
        var before = event.before();
        var command = event.command();
        var prior = new HashMap<UUID, AttackAttempt>();
        if (before != null) for (Flow flow : before.flows()) for (AttackAttempt attack : flow.attacks())
            if (attack.knockout() != null) prior.put(attack.frameKey(), attack);
        Roll recovery = null;
        boolean answered = false;
        for (Flow flow : event.after().flows()) for (AttackAttempt attack : flow.attacks()) {
            var evidence = attack.knockout();
            if (evidence == null) continue;
            var old = prior.remove(attack.frameKey());
            List<HealthChange> damage = event.resolution().healthChanges().stream()
                    .filter(change -> change.frameKey().equals(attack.frameKey())).toList();
            if (old == null) {
                require(before != null && evidence.disposition() == KnockoutDisposition.PENDING && damage.isEmpty());
                if (attack.itemId() != null) {
                    var dice = event.resolution().rolls().stream()
                            .filter(roll -> roll.purpose().equals("DAMAGE") && roll.subjectId().equals(attack.actorId()))
                            .map(Roll::value).toList();
                    require(dice.equals(attack.damageDice()));
                }
                continue;
            }
            if (old.status() != AttackStatus.DAMAGE_PENDING_OUTCOME || old.equals(attack)) {
                require(old.equals(attack));
                continue;
            }
            require(!answered && Schema2KnockoutRules.decision(command.kind())
                    && before.activeFlow() != null && before.activeFlow().flowKey().equals(command.flowKey())
                    && before.activeFlow().leafFrameKey().equals(command.leafKey()) && flow.flowKey().equals(command.flowKey())
                    && old.frameKey().equals(command.leafKey()) && old.actorId().equals(command.actorId())
                    && before.turnNumber() == event.after().turnNumber());
            var monster = attack.monsterAttack();
            if (monster != null)
                require(new MonsterAttackEvidence(monster.action(), monster.hitBonus(), monster.reachFeet(),
                        monster.packTacticsAllies(), monster.damageComponents(), null).equals(old.monsterAttack()));
            require(attack.equals(old.withOutcome(old.finalArmorClass(), old.hit(), old.critical(), old.damageDice(),
                    old.damageAmount(), AttackStatus.RESOLVED, monster, old.spellAttack(), old.sneakAttack(), evidence)));
            boolean knockedOut = command.kind() == Kind.KNOCK_OUT;
            require(evidence.disposition() == (knockedOut ? KnockoutDisposition.KNOCKED_OUT : KnockoutDisposition.DECLINED));
            if (knockedOut) recovery = new Roll(Schema2KnockoutRules.RECOVERY_ROLL, attack.targetId(), 4, evidence.recoveryD4());
            if (event.dependencies().stream().anyMatch(dependency -> dependency.characterId().equals(attack.targetId()))) {
                require(damage.size() == 1);
                var change = damage.getFirst();
                require(change.characterId().equals(attack.targetId()) && change.damageAmount() == old.damageAmount()
                        && change.critical() == old.critical() && change.before().hitPoints() > 0
                        && change.after().hitPoints() == 0 && change.after().health().stable() == knockedOut
                        && Objects.equals(change.healthResult().recoveryD4(), evidence.recoveryD4()));
            } else {
                require(damage.isEmpty() && before.monsters().stream().anyMatch(m -> m.monsterId().equals(attack.targetId())
                        && m.hitPoints() > 0 && m.hitPoints() <= old.damageAmount())
                        && event.after().monsters().stream().anyMatch(m -> m.monsterId().equals(attack.targetId())
                            && m.hitPoints() == 0 && m.stable() == knockedOut && m.dead() != knockedOut));
            }
            require(event.resolution().rolls().stream().noneMatch(roll -> Set.of("DAMAGE", "ATTACK_D20", "ATTACK_D20_SECOND",
                    "BLESS_ATTACK", Schema2SneakAttackRules.DAMAGE_ROLL).contains(roll.purpose())));
            answered = true;
        }
        require(prior.isEmpty() && answered == Schema2KnockoutRules.decision(command.kind()));
        require(event.resolution().rolls().stream().filter(roll -> roll.purpose().equals(Schema2KnockoutRules.RECOVERY_ROLL)).toList()
                .equals(recovery == null ? List.of() : List.of(recovery)));
    }

    private static void validateExtendedTransition(Event event) {
        Battle before=event.before(),after=event.after();Map<UUID,EnvironmentZone> zones=new HashMap<>();Map<UUID,SuppressionCause> causes=new HashMap<>();
        if(before!=null) {for(var z:before.environmentZones())zones.put(z.zoneKey(),z);for(var c:before.suppressionCauses())causes.put(c.causeKey(),c);}
        for(var z:after.environmentZones()) {var old=zones.remove(z.zoneKey());
            if(old==null)require(z.createdOperationId().equals(event.operationId())&&z.endedOperationId()==null);
            else {require(old.rule().equals(z.rule())&&old.center().equals(z.center())&&old.createdOperationId().equals(z.createdOperationId()));require(old.endedOperationId()!=null?old.equals(z):z.endedOperationId()==null||z.endedOperationId().equals(event.operationId()));}}
        require(zones.isEmpty());
        for(var c:after.suppressionCauses()) {var old=causes.remove(c.causeKey());
            if(old==null)require(c.establishedOperationId().equals(event.operationId())&&(c.releasedOperationId()==null||c.releasedOperationId().equals(event.operationId())));
            else {require(old.zoneKey().equals(c.zoneKey())&&old.effectKey().equals(c.effectKey())&&old.targetId().equals(c.targetId())&&old.establishedOperationId().equals(c.establishedOperationId()));require(old.releasedOperationId()!=null?old.equals(c):c.releasedOperationId()==null||c.releasedOperationId().equals(event.operationId()));}}
        require(causes.isEmpty());
        if(before!=null) {
            require(after.triggerFacts().size()>=before.triggerFacts().size()&&after.triggerFacts().subList(0,before.triggerFacts().size()).equals(before.triggerFacts()));
            require(after.ongoingEffects().size()>=before.ongoingEffects().size());
            for(int i=0;i<before.ongoingEffects().size();i++) {var old=before.ongoingEffects().get(i);var next=after.ongoingEffects().get(i);
                require(old.effectKey().equals(next.effectKey())&&old.spell().equals(next.spell())&&old.casterId().equals(next.casterId())&&old.targets().equals(next.targets())&&old.startedAtSecond()==next.startedAtSecond()&&old.expiresAtSecond()==next.expiresAtSecond());
                if(old.status()==EffectStatus.ENDED)require(old.equals(next));}
        }
    }

    private static void validateSpellBatchTransition(Event event) {
        Map<UUID,SaveDamageBatch> previous = new HashMap<>();
        if (event.before()!=null) for (var batch : event.before().saveDamageBatches())
            if (batch.spellSource()!=null) previous.put(batch.batchKey(),batch);
        List<Roll> expected = new ArrayList<>();
        boolean settledSpell = false;
        for (var batch : event.after().saveDamageBatches()) {
            if (batch.spellSource()==null) continue;
            var old = previous.remove(batch.batchKey());
            if (old==null) {
                require(batch.status()==BatchStatus.ROLLED&&batch.releaseOperationId().equals(event.operationId()));
                if (batch.sharedRoll()!=null) for (int roll : batch.sharedRoll().dice())
                    expected.add(new Roll("SPELL_SHARED_DAMAGE",batch.sourceId(),6,roll));
            } else if (!old.equals(batch)) {
                settledSpell = true;
                require(old.status()==BatchStatus.ROLLED&&batch.status()!=BatchStatus.ROLLED
                        &&event.command().kind()==Kind.CONTINUE_FLOW&&Objects.equals(event.command().leafKey(),batch.frameKey())
                        &&batch.frameKey().equals(old.frameKey())&&batch.sourceId().equals(old.sourceId())
                        &&batch.releaseOperationId().equals(old.releaseOperationId())&&batch.releasedTurnNumber()==old.releasedTurnNumber()
                        &&batch.targetProof().equals(old.targetProof())&&batch.spellSource().equals(old.spellSource())
                        &&Objects.equals(batch.sharedRoll(),old.sharedRoll()));
                for (var check : batch.checks()) {
                    if (check.mode()!=CheckMode.ROLL) continue;
                    UUID target = batch.targetProof().targets().get(check.targetOrdinal()).creatureId();
                    expected.add(new Roll(check.purpose()+"_D20",target,20,check.firstD20()));
                    if (check.secondD20()!=null) expected.add(new Roll(check.purpose()+"_SECOND_D20",target,20,check.secondD20()));
                    if (check.blessingD4()!=null) expected.add(new Roll(check.purpose()+"_BLESS_D4",target,4,check.blessingD4()));
                }
                for (var packet : batch.packets()) {
                    if (batch.sculpted(packet.targetOrdinal())) {
                        UUID target = batch.targetProof().targets().get(packet.targetOrdinal()).creatureId();
                        require(event.resolution().healthChanges().stream().noneMatch(change ->
                                change.frameKey().equals(batch.frameKey())&&change.characterId().equals(target)));
                    }
                }
            }
        }
        require(previous.isEmpty());
        boolean includeConcentration = settledSpell;
        var actual = event.resolution().rolls().stream().filter(roll -> "SPELL_SHARED_DAMAGE".equals(roll.purpose())
                || roll.purpose().startsWith("SPELL_DEX_")
                || includeConcentration&&roll.purpose().startsWith("CONCENTRATION_CON_")).toList();
        require(expected.equals(actual));
    }

    private static void validateMeleeTransition(Event event) {
        MeleeControl before = event.before() == null ? MeleeControl.EMPTY : event.before().meleeControl();
        MeleeControl after = event.after().meleeControl();
        Command command = event.command();
        Kind kind = command.kind();
        boolean startsContest = Schema2MeleeControlRules.replacesAttack(kind) || kind == Kind.ESCAPE_GRAPPLE;
        boolean selectsSkill = kind == Kind.CHOOSE_MELEE_DEFENSE;
        int retained = before.contests().size();
        require(after.contests().size() == retained + (startsContest ? 1 : 0));
        MeleeContest resolved = null;
        for (int i = 0; i < retained; i++) {
            MeleeContest old = before.contests().get(i), next = after.contests().get(i);
            if (!old.equals(next)) {
                require(selectsSkill && resolved == null && old.outcome() == null && sameContestIntent(old, next)
                        && next.outcome() != null && command.actorId().equals(old.targetId())
                        && command.meleeInput().skill() == next.selectedSkill()
                        && event.before().activeFlow() != null && event.before().activeFlow().rootFrameKey().equals(old.frameKey())
                        && Objects.equals(command.flowKey(), event.before().activeFlow().flowKey())
                        && Objects.equals(command.leafKey(), event.before().activeFlow().leafFrameKey()));
                resolved = next;
            }
        }
        if (selectsSkill) require(resolved != null);

        if (startsContest) {
            MeleeContest contest = after.contests().getLast();
            require(event.before() != null && event.before().status() == Status.ACTIVE && event.before().activeFlow() == null
                    && contest.turnNumber() == event.before().turnNumber() && command.actorId().equals(event.before().activeActor())
                    && contest.actorId().equals(command.actorId()) && contest.kind() == kind
                    && contest.contestKey().equals(Schema2CombatRules.key(event.operationId(), "melee-contest"))
                    && contest.frameKey().equals(Schema2CombatRules.key(event.operationId(), "melee-contest-frame")));
            Combatant actor = member(event.before(), contest.actorId()), target = member(event.before(), contest.targetId());
            require(actor.position().equals(contest.actorPosition()) && target.position().equals(contest.targetPosition()));
            if (kind == Kind.ESCAPE_GRAPPLE) {
                Combatant successor = member(event.after(), contest.actorId());
                require(contest.outcome() != null && contest.selectedSkill() == command.meleeInput().skill()
                        && contest.grappleKey().equals(command.meleeInput().grappleKey())
                        && before.grapples().stream().anyMatch(relation -> relation.active()
                            && relation.grappleKey().equals(contest.grappleKey()))
                        && actor.actionAvailable() && successor.actionsRemaining() == actor.actionsRemaining() - 1
                        && successor.bonusActionsRemaining() == actor.bonusActionsRemaining());
                resolved = contest;
            } else {
                var input = command.meleeInput();
                require(contest.outcome() == null && contest.targetId().equals(command.targetId())
                        && contest.sequenceKey().equals(input.sequenceKey()) && contest.attackOrdinal().equals(input.attackOrdinal())
                        && contest.choiceKey().equals(Schema2CombatRules.key(event.operationId(), "melee-choice"))
                        && contest.hand() == input.hand() && Objects.equals(contest.destination(), input.destination()));
                require(kind != Kind.GRAPPLE || contest.grappleKey().equals(Schema2CombatRules.key(event.operationId(), "grapple")));
                require(actor.sequence() != null && !actor.sequence().closed() && actor.sequence().sequenceKey().equals(contest.sequenceKey())
                        && actor.sequence().performed() == contest.attackOrdinal()
                        && event.before().combatants().equals(event.after().combatants()));
            }
        }

        if (Schema2MeleeControlRules.handles(kind)) {
            List<Roll> recorded = new ArrayList<>();
            if (resolved != null) {
                auditRolls(recorded, "MELEE_CONTEST_INITIATOR", resolved.actorId(), resolved.initiator());
                auditRolls(recorded, "MELEE_CONTEST_RESPONDER", resolved.targetId(), resolved.responder());
            }
            require(recorded.equals(event.resolution().rolls()) && event.resolution().healthChanges().isEmpty());
        }
        if (resolved != null && selectsSkill) {
            AttackSequence predecessor = member(event.before(), resolved.actorId()).sequence();
            AttackSequence successor = member(event.after(), resolved.actorId()).sequence();
            require(predecessor != null && successor != null && predecessor.sequenceKey().equals(resolved.sequenceKey())
                    && predecessor.performed() == resolved.attackOrdinal() && successor.sequenceKey().equals(predecessor.sequenceKey())
                    && successor.limit() == predecessor.limit() && successor.performed() == predecessor.performed() + 1
                    && successor.forfeited() == predecessor.forfeited());
            Combatant target = member(event.after(), resolved.targetId());
            boolean won = resolved.outcome() == Schema2CharacterCheckRules.ContestOutcome.INITIATOR_WINS;
            if (resolved.kind() == Kind.SHOVE_PRONE && won) require(target.prone());
            if (resolved.kind() == Kind.SHOVE_PUSH)
                require(target.position().equals(won ? resolved.destination() : resolved.targetPosition())
                        && target.movementSpentHalfFeet() == member(event.before(), resolved.targetId()).movementSpentHalfFeet());
        }

        boolean established = resolved != null && resolved.kind() == Kind.GRAPPLE
                && resolved.outcome() == Schema2CharacterCheckRules.ContestOutcome.INITIATOR_WINS;
        require(after.grapples().size() == before.grapples().size() + (established ? 1 : 0));
        if (established) require(after.grapples().getLast().originatingContest().equals(resolved.contestKey())
                && after.grapples().getLast().active());
        boolean released = false;
        for (int i = 0; i < before.grapples().size(); i++) {
            GrappleRelation old = before.grapples().get(i), next = after.grapples().get(i);
            if (old.equals(next)) continue;
            require(old.active() && !next.active() && next.endedOperationId().equals(event.operationId())
                    && next.grappleKey().equals(old.grappleKey()) && next.grapplerId().equals(old.grapplerId())
                    && next.targetId().equals(old.targetId()) && next.hand() == old.hand()
                    && next.reachFeet() == old.reachFeet() && next.originatingContest().equals(old.originatingContest()));
            if (next.endReason() == GrappleEndReason.RELEASED) {
                require(!released && kind == Kind.RELEASE_GRAPPLE && command.actorId().equals(old.grapplerId())
                        && command.meleeInput().grappleKey().equals(old.grappleKey()));
                released = true;
            }
            if (next.endReason() == GrappleEndReason.ESCAPED)
                require(kind == Kind.ESCAPE_GRAPPLE && resolved != null
                        && resolved.outcome() == Schema2CharacterCheckRules.ContestOutcome.INITIATOR_WINS
                        && resolved.grappleKey().equals(old.grappleKey()));
        }
        require(released == (kind == Kind.RELEASE_GRAPPLE));
    }

    private static Combatant member(Battle battle, UUID id) {
        return battle.combatants().stream().filter(actor -> actor.characterId().equals(id)).findFirst()
                .orElseThrow(Schema2CombatHistory::corrupt);
    }

    private static boolean sameContestIntent(MeleeContest old, MeleeContest next) {
        return old.contestKey().equals(next.contestKey()) && old.frameKey().equals(next.frameKey())
                && old.choiceKey().equals(next.choiceKey()) && old.kind() == next.kind() && old.actorId().equals(next.actorId())
                && old.targetId().equals(next.targetId()) && old.turnNumber() == next.turnNumber()
                && old.sequenceKey().equals(next.sequenceKey()) && old.attackOrdinal().equals(next.attackOrdinal())
                && Objects.equals(old.grappleKey(), next.grappleKey()) && old.hand() == next.hand()
                && old.actorPosition().equals(next.actorPosition()) && old.targetPosition().equals(next.targetPosition())
                && old.actorSize() == next.actorSize() && old.targetSize() == next.targetSize()
                && Objects.equals(old.destination(), next.destination()) && old.checkRule().equals(next.checkRule())
                && old.minimumWinningMargin() == next.minimumWinningMargin();
    }

    private static void auditRolls(List<Roll> rolls, String purpose, UUID id, Schema2CharacterCheckRules.RolledScore score) {
        rolls.add(new Roll(purpose, id, 20, score.firstD20()));
        if (score.secondD20() != null) rolls.add(new Roll(purpose + "_SECOND", id, 20, score.secondD20()));
    }

    private static void validateExtendedState(Battle b,List<UUID> members) {
        require(b.readyPreparations().size()<=128&&b.triggerFacts().size()<=1024&&b.shields().size()<=128&&b.concentrationHolders().size()<=members.size()&&b.environmentZones().size()<=16&&b.suppressionCauses().size()<=512);
        Map<UUID,ReadyPreparation> readies=new HashMap<>();Map<UUID,TriggerFact> triggers=new HashMap<>();Map<UUID,EnvironmentZone> zones=new HashMap<>();
        Map<UUID,Frame> frames=new HashMap<>();for(var f:b.flows())for(var r:f.frames())frames.put(r.frameKey(),r);
        for(var r:b.readyPreparations()) {uuid(r.readyKey());require(readies.put(r.readyKey(),r)==null&&members.contains(r.actorId())&&r.declaredTurnNumber()>=1&&r.expiresAtTurnNumber()>r.declaredTurnNumber()&&r.status()!=null);validateReadyInput(r.input());if(r.heldCastFrameKey()!=null)require(frames.containsKey(r.heldCastFrameKey()));}
        for(var t:b.triggerFacts()) {uuid(t.triggerKey());require(triggers.put(t.triggerKey(),t)==null&&t.kind()!=null&&frames.containsKey(t.sourceFrameKey())&&members.contains(t.subjectId())&&(t.targetId()==null||members.contains(t.targetId()))&&t.ordinal()>=0&&t.ordinal()<1024);}
        Set<UUID> effects=new HashSet<>();for(var e:b.ongoingEffects())effects.add(e.effectKey());
        for(var sh:b.shields()) {uuid(sh.effectKey());require(effects.add(sh.effectKey())&&frames.containsKey(sh.castFrameKey())&&members.contains(sh.actorId())&&sh.startedTurnNumber()>=1&&sh.expiresAtTurnNumber()>sh.startedTurnNumber()&&sh.status()!=null&&(sh.status()==EffectStatus.ACTIVE?sh.endReason()==null:token(sh.endReason())));}
        Set<UUID> holders=new HashSet<>();
        for(var h:b.concentrationHolders()) {uuid(h.sourceKey());require(holders.add(h.actorId())&&members.contains(h.actorId())&&h.kind()!=null);
            if(h.kind()==ConcentrationKind.BLESS_EFFECT)require(b.ongoingEffects().stream().anyMatch(e->e.effectKey().equals(h.sourceKey())&&e.casterId().equals(h.actorId())&&e.status()==EffectStatus.ACTIVE));
            else {var r=readies.get(h.sourceKey());require(r!=null&&r.actorId().equals(h.actorId())&&r.input().responseKind()==ReadyResponseKind.SPELL&&(r.status()==ReadyStatus.ARMED||r.status()==ReadyStatus.PREPARING));}}
        for(var e:b.ongoingEffects())if(e.status()==EffectStatus.ACTIVE)require(b.concentrationHolders().stream().anyMatch(h->h.kind()==ConcentrationKind.BLESS_EFFECT&&h.actorId().equals(e.casterId())&&h.sourceKey().equals(e.effectKey())));
        for(var z:b.environmentZones()) {uuid(z.zoneKey());uuid(z.createdOperationId());if(z.endedOperationId()!=null)uuid(z.endedOperationId());require(zones.put(z.zoneKey(),z)==null&&ruleType(z.rule(),"adventure.environment")&&z.center()!=null);}
        Set<UUID> causes=new HashSet<>();Set<String> live=new HashSet<>();
        for(var c:b.suppressionCauses()) {uuid(c.causeKey());uuid(c.establishedOperationId());if(c.releasedOperationId()!=null)uuid(c.releasedOperationId());require(causes.add(c.causeKey())&&zones.containsKey(c.zoneKey())&&effects.contains(c.effectKey())&&members.contains(c.targetId())&&(c.releasedOperationId()==null)==(c.releaseReason()==null));if(c.releasedOperationId()==null)require(live.add(c.zoneKey()+":"+c.effectKey()+":"+c.targetId()));}
        try {
            Schema2OngoingEffectRules.validateGraph(b);
        } catch (IllegalArgumentException malformed) {
            throw corrupt();
        }
        for(var f:b.flows()) {
            for(var cast:f.casts()) {if(cast.targetCastFrameKey()!=null)require(frames.containsKey(cast.targetCastFrameKey())&&frames.get(cast.targetCastFrameKey()).kind()==FrameKind.CAST);if(cast.readyKey()!=null)require(readies.containsKey(cast.readyKey()));}
            require(f.movements().size()<=1024&&f.readyReleases().size()<=1024&&f.abilityChecks().size()<=1024);
            for(var w:f.windows())if(w.trigger()!=null)require(w.trigger().equals(triggers.get(w.trigger().triggerKey())));
            for(var r:f.readyReleases())require(frames.containsKey(r.frameKey())&&readies.containsKey(r.readyKey())&&triggers.containsKey(r.triggerKey())&&(r.completed()?token(r.outcome()):r.outcome()==null));
            for(var c:f.abilityChecks())require(frames.containsKey(c.frameKey())&&members.contains(c.subjectId())&&token(c.kind())&&Schema2CharacterRuntime.ABILITIES.contains(c.abilityKey())&&c.d20()>=1&&c.d20()<=20&&c.proficiencyBonus()>=0&&c.proficiencyBonus()<=6&&c.difficultyClass()>=0&&c.difficultyClass()<=32767&&c.total()==c.d20()+c.abilityModifier()+c.proficiencyBonus()&&c.success()==(c.total()>=c.difficultyClass()));
        }
        if(b.status()==Status.ENDED)require(holders.isEmpty()&&b.activeFlow()==null&&b.ongoingEffects().stream().allMatch(e->e.status()==EffectStatus.ENDED)&&b.shields().stream().allMatch(e->e.status()==EffectStatus.ENDED)&&b.readyPreparations().stream().noneMatch(r->r.status()==ReadyStatus.ARMED||r.status()==ReadyStatus.PREPARING)&&b.environmentZones().stream().allMatch(z->z.endedOperationId()!=null)&&b.suppressionCauses().stream().allMatch(c->c.releasedOperationId()!=null));
    }
    private static void validateCommand(Command c) {
        if (Schema2MonsterRules.changesDisposition(c.kind())) {
            uuid(c.actorId());
            require(c.equals(Command.action(c.kind(), c.actorId())));
            return;
        }
        if (c.kind() == Kind.RECOVER_DROPPED_ITEM) {
            uuid(c.actorId()); uuid(c.itemId());
            require(Command.recoverDroppedItem(c.actorId(), c.itemId()).equals(c));
            return;
        }
        if (Schema2CombatHandoffRules.handles(c.kind())) {
            require(Schema2CombatHandoffRules.validCommand(c));
            if (c.actorId() != null) uuid(c.actorId());
            return;
        }
        if (Schema2ChannelDivinityRules.handles(c.kind())) {
            uuid(c.actorId());
            require(Schema2ChannelDivinityRules.validCommand(c));
            return;
        }
        require(c.opening() == null || Schema2ObservationRules.openingHide(c.kind()));
        if (c.kind() == Kind.SET_OBSERVATION_CELL) {
            require(c.observationCell() != null && Command.setObservationCell(c.observationCell()).equals(c)
                    && c.observationCell().position().x() >= 0 && c.observationCell().position().y() >= 0);
            return;
        }
        require(c.observationCell() == null);
        if (Schema2KnockoutRules.decision(c.kind())) {
            require(Schema2KnockoutRules.validCommand(c));
            uuid(c.actorId()); uuid(c.flowKey()); uuid(c.leafKey());
            return;
        }
        if (Schema2SneakAttackRules.decision(c.kind())) {
            require(Schema2SneakAttackRules.validCommand(c));
            uuid(c.actorId()); uuid(c.flowKey()); uuid(c.leafKey());
            return;
        }
        if (c.monsterAttackInput() != null) {
            var action = c.monsterAttackInput().action();
            require(validAction(action) && c.actorId() != null);
            if (c.kind() == Kind.MONSTER_ATTACK) {
                require(c.targetId() != null && Command.monsterAttack(c.actorId(), c.targetId(), action).equals(c));
                return;
            }
            require(c.kind() == Kind.DECLARE_OPPORTUNITY_ATTACK && c.flowKey() != null && c.leafKey() != null
                    && c.windowKey() != null && c.opportunityKey() != null
                    && Command.monsterOpportunityAttack(c.actorId(), action, c.flowKey(), c.leafKey(), c.windowKey(), c.opportunityKey()).equals(c));
            return;
        }
        require(c.kind() != Kind.MONSTER_ATTACK);
        if (Schema2MeleeControlRules.handles(c.kind())) {
            try {
                Schema2MeleeControlRules.validateCommand(c);
            } catch (IllegalArgumentException malformed) {
                throw corrupt();
            }
            return;
        }
        require(c.meleeInput() == null && (c.dragInput() == null || c.kind() == Kind.MOVE
                && c.dragInput().path().size() == c.path().size()));
        if (Schema2CombatRules.placementCommand(c)) {
            Command expected = c.kind()==Kind.OPEN_SCENE ? Command.openScene(c.deployments(), c.monsterDeployments())
                    : c.kind()==Kind.SET_SCENE_ROSTER ? Command.sceneRoster(c.deployments(), c.monsterDeployments())
                    : Command.action(Kind.CLOSE_SCENE, null);
            require(expected.equals(c));
            return;
        }
        require(c.kind()!=null);boolean start=c.kind()==Kind.START,reenter=c.kind()==Kind.REENTER_COMBAT;
        boolean move=c.kind()==Kind.MOVE||c.kind()==Kind.EXPLORATION_MOVE,attack=c.kind()==Kind.ATTACK,health=c.kind()==Kind.EXPLORATION_HEALTH;
        boolean reaction=Set.of(Kind.DECLARE_OPPORTUNITY_ATTACK,Kind.DECLARE_SHIELD,Kind.DECLARE_COUNTERSPELL,Kind.RELEASE_READY,Kind.PASS_REACTION,Kind.ADVANCE_WINDOW).contains(c.kind());
        boolean continuation=c.kind()==Kind.CONTINUE_MOVEMENT||c.kind()==Kind.CONTINUE_FLOW;
        boolean ready=Set.of(Kind.READY_ATTACK,Kind.READY_MOVE,Kind.READY_SPELL).contains(c.kind());
        boolean cast=c.kind()==Kind.CAST||c.kind()==Kind.DECLARE_SHIELD||c.kind()==Kind.DECLARE_COUNTERSPELL;
        require(start?c.actorId()==null:c.actorId()!=null);
        require((c.targetId()!=null)==(attack||health)&&(c.itemId()!=null)==(attack||c.kind()==Kind.DECLARE_OPPORTUNITY_ATTACK)
                &&(c.castInput()!=null)==cast&&(c.readyInput()!=null)==ready&&(c.healthInput()!=null)==health
                &&(c.zoneInput()!=null)==(c.kind()==Kind.CREATE_ENVIRONMENT_ZONE)&&(c.zoneKey()!=null)==(c.kind()==Kind.END_ENVIRONMENT_ZONE)
                &&(c.readyKey()!=null)==(c.kind()==Kind.RELEASE_READY)
                &&(move?!c.path().isEmpty()&&c.path().size()<=64:c.path().isEmpty())
                &&(start?c.deployments().size()>=2&&c.deployments().size()<=MAX_CHARACTER_MEMBERS&&c.deployments().size()+c.monsterDeployments().size()<=MAX_COMBATANTS:c.deployments().isEmpty()&&c.monsterDeployments().isEmpty())
                &&(start||reenter||c.tieBreakOrder().isEmpty())&&(c.flowKey()!=null)==(reaction||continuation)
                &&(c.leafKey()!=null)==(reaction||continuation)&&(reaction?c.windowKey()!=null:continuation?c.kind()==Kind.CONTINUE_FLOW||c.windowKey()!=null:c.windowKey()==null)&&(c.opportunityKey()!=null)==reaction
                &&(c.kind()==Kind.EXPLORATION_ADVANCE_TIME?c.seconds()>=1&&c.seconds()<=Schema2CombatTimeRules.MAX_EXPLORATION_SECONDS:c.seconds()==0));
        for(UUID id:Arrays.asList(c.actorId(),c.targetId(),c.itemId(),c.flowKey(),c.leafKey(),c.windowKey(),c.opportunityKey(),c.readyKey(),c.zoneKey()))if(id!=null)uuid(id);
        require((c.breathInput()!=null)==(c.kind()==Kind.MONSTER_BREATH));
        require((c.monsterRestInput()!=null)==(c.kind()==Kind.BEGIN_MONSTER_REST||c.kind()==Kind.COMPLETE_MONSTER_REST));
        if(c.castInput()!=null)validateCastInput(c.castInput());if(c.readyInput()!=null)validateReadyInput(c.readyInput());
        if(c.zoneInput()!=null)require(ruleType(c.zoneInput().rule(),"adventure.environment")&&c.zoneInput().center()!=null);
    }
    private static void validateCastInput(CastInput input) {
        require(input.sculptedTargets().isEmpty() || input.slotLevel()==1 && input.coneDirection()!=null
                && ruleType(input.castingRule(),"character.wizard_spellcasting"));
        if (input.slotLevel()==0) {
            require(ruleType(input.castingRule(),Schema2SpellRules.CLASS_CANTRIPS) && ruleType(input.spell(),"adventure.spell")
                    && input.targets().size()==1 && input.materialItemId()==null && input.targetCastFrameKey()==null && input.coneDirection()==null);
            uuid(input.targets().getFirst());
            return;
        }
        require(castingType(input.castingRule())&&ruleType(input.spell(),"adventure.spell")&&input.slotLevel()>=1&&input.slotLevel()<=9
                &&(input.coneDirection()==null?!input.targets().isEmpty():input.targets().isEmpty()&&input.coneDirection()>=0&&input.coneDirection()<8)&&input.targets().size()<=MAX_COMBATANTS&&new HashSet<>(input.targets()).size()==input.targets().size());
        for(UUID target:input.targets())uuid(target);if(input.materialItemId()!=null)uuid(input.materialItemId());if(input.targetCastFrameKey()!=null)uuid(input.targetCastFrameKey());
    }
    private static boolean castingType(RuleIdentity rule) {return ruleType(rule,"character.spellcasting")||ruleType(rule,"character.wizard_spellcasting");}
    private static void validateReadyInput(ReadyInput input) {
        require(input.trigger()!=null&&input.trigger().kind()!=null&&input.responseKind()!=null&&input.path().size()<=64);
        if(input.trigger().subjectId()!=null)uuid(input.trigger().subjectId());if(input.targetId()!=null)uuid(input.targetId());if(input.itemId()!=null)uuid(input.itemId());
        require((input.spell()!=null)==(input.responseKind()==ReadyResponseKind.SPELL));if(input.spell()!=null) {validateCastInput(input.spell());require(input.spell().coneDirection()==null&&input.spell().slotLevel()>0);}
    }
    private static void validateOption(ReactionOption option) {
        require(option!=null&&option.kind()!=null && (option.kind()==ReactionKind.OPPORTUNITY_ATTACK || option.monsterAttack()==null));
        switch(option.kind()) {
            case OPPORTUNITY_ATTACK -> {
                require((option.itemId() != null) != (option.monsterAttack() != null));
                if (option.itemId() != null) uuid(option.itemId());
                else require(validAction(option.monsterAttack()));
                require(option.castingRule()==null&&option.spell()==null&&option.slotLevel()==0&&option.readyKey()==null);}
            case SHIELD,COUNTERSPELL -> {require(option.itemId()==null&&castingType(option.castingRule())&&ruleType(option.spell(),"adventure.spell")&&option.slotLevel()>=1&&option.slotLevel()<=9&&option.readyKey()==null);}
            case READY_RELEASE -> {uuid(option.readyKey());require(option.itemId()==null&&option.castingRule()==null&&option.spell()==null&&option.slotLevel()==0);}
        }
    }
    private static boolean validBlessing(UUID effect,Integer die) {
        if(effect==null)return die==null;uuid(effect);return die!=null&&die>=1&&die<=4;
    }
    private static boolean ruleType(RuleIdentity rule,String type) {
        String prefix = switch (type) {
            case "character.spellcasting", "character.wizard_spellcasting" -> "spellcasting";
            case Schema2SpellRules.CLASS_CANTRIPS -> "cantrips";
            case "adventure.environment" -> "environment";
            case "adventure.spell" -> "spell";
            case "character.resource" -> "resource";
            default -> null;
        };
        return prefix != null && Schema2FactSyntax.prefixed(rule, type, prefix);
    }

    private static List<UUID> validateMonsterState(Battle state,List<UUID> characters,Set<UUID> knownCharacters,Map<UUID,RuleIdentity> knownMonsters) {
        Set<UUID> ids=new HashSet<>(characters);require(state.monsters().size()+characters.size()<=MAX_COMBATANTS);
        for(var m:state.monsters()) {
            require(m.monsterId()!=null&&m.monsterId().version()==4&&m.monsterId().variant()==2&&ids.add(m.monsterId())
                    &&Schema2FactSyntax.rule(m.monster(),"adventure.monster")&&m.hitPoints()>=0&&m.hitPoints()<=65535&&Schema2MonsterRules.validHealth(m)&&m.actionUses().size()<=16);
            require(Schema2TurnUndeadRules.validStatus(m, characters));
            Set<EntryIdentity> actions=new HashSet<>();for(var a:m.actionUses())require(validAction(a.action())&&a.action().rule().equals(m.monster())&&actions.add(a.action()));
        }
        require(state.monsterRests().size()<=128);Set<UUID> rests=new HashSet<>(),resting=new HashSet<>();
        for(var r:state.monsterRests()) {
            require(r.restKey()!=null&&r.restKey().version()==4&&rests.add(r.restKey())&&knownMonsters.containsKey(r.monsterId())
                    &&(r.status()!=MonsterRestStatus.ACTIVE||state.monsters().stream().anyMatch(m->m.monsterId().equals(r.monsterId())))
                    &&r.kind()!=null&&r.status()!=null&&r.startedAtSecond()>=0&&r.completesAtSecond()-r.startedAtSecond()==(r.kind()==MonsterRestKind.SHORT?3600:28800)
                    &&(r.status()==MonsterRestStatus.ACTIVE?r.finishedOperationId()==null&&resting.add(r.monsterId()):r.finishedOperationId()!=null));
        }
        Set<UUID> batchKeys=new HashSet<>(),rollKeys=new HashSet<>(),packetKeys=new HashSet<>();require(state.saveDamageBatches().size()<=128);
        for(var batch:state.saveDamageBatches()) {
            require(batch.batchKey()!=null&&batch.batchKey().version()==4&&batchKeys.add(batch.batchKey())&&batch.releasedTurnNumber()>=1
                    &&batch.releaseOperationId()!=null&&batch.releaseOperationId().version()==4&&batch.status()!=null);
            if(batch.spellSource()==null)require(validAction(batch.action())&&batch.action().rule().equals(knownMonsters.get(batch.sourceId())));
            else {
                var source=batch.spellSource();require(batch.action()==null&&Schema2FactSyntax.rule(source.spell(),"adventure.spell")&&source.slotLevel()>=1&&source.slotLevel()<=3&&source.abilityModifier()>=-5&&source.abilityModifier()<=10&&source.proficiencyBonus()>=2&&source.proficiencyBonus()<=3);
                var casts=state.flows().stream().flatMap(f->f.casts().stream()).filter(c->c.frameKey().equals(source.castFrameKey())).toList();require(casts.size()==1);
                var cast=casts.getFirst();require(cast.actorId().equals(batch.sourceId())&&knownCharacters.contains(batch.sourceId())&&cast.spell().equals(source.spell())&&cast.slotLevel()==source.slotLevel()
                        &&Objects.equals(cast.coneDirection(),batch.targetProof().direction())
                        &&source.sculptedTargets().equals(Schema2SaveDamageRules.sculptedInArea(cast,batch.targetProof())));
            }
            List<Frame> frames=state.flows().stream().flatMap(f->f.frames().stream()).filter(f->f.frameKey().equals(batch.frameKey())).toList();
            require(frames.size()==1&&frames.getFirst().kind()==FrameKind.SAVE_DAMAGE&&frames.getFirst().ownerKey().equals(batch.batchKey()));
            var proof=batch.targetProof();require(proof!=null&&proof.policy()!=null&&PROOF_TOKEN.matcher(proof.policy()).matches()&&proof.rosterVersion()>=0&&proof.rosterVersion()<=state.version()
                    &&proof.origin()!=null&&proof.direction()>=0&&proof.direction()<8&&proof.candidates().size()<=MAX_COMBATANTS&&proof.targets().size()<=64
                    &&(batch.status()!=BatchStatus.ROLLED||proof.candidates().size()==ids.size()));
            Set<CreatureRef> candidates=new HashSet<>();List<CreatureRef> included=new ArrayList<>();
            for(var c:proof.candidates()) {
                require(c.creature()!=null&&candidates.add(c.creature())&&(batch.status()!=BatchStatus.ROLLED||ids.contains(c.creature().creatureId()))&&c.position()!=null&&c.reason()!=null&&PROOF_TOKEN.matcher(c.reason()).matches()
                        &&(c.creature().kind()==CreatureKind.CHARACTER?knownCharacters.contains(c.creature().creatureId()):knownMonsters.containsKey(c.creature().creatureId())));
                if(c.included())included.add(c.creature());
            }
            included.sort(Comparator.comparing((CreatureRef c)->c.kind().name()).thenComparing(c->c.creatureId().toString()));
            require(included.equals(proof.targets()));
            if(proof.targets().isEmpty()) require((batch.status()==BatchStatus.NO_TARGETS
                    ||batch.spellSource()!=null&&batch.status()==BatchStatus.ROLLED)
                    &&batch.sharedRoll()==null&&batch.checks().isEmpty()&&batch.packets().isEmpty()&&batch.concentrationObligations().isEmpty());
            else {
                var roll=batch.sharedRoll();require(batch.status()!=BatchStatus.NO_TARGETS&&roll!=null&&roll.rollKey()!=null&&rollKeys.add(roll.rollKey())&&roll.dice().size()==batch.diceCount()
                        &&roll.dice().stream().allMatch(v->v!=null&&v>=1&&v<=6)&&roll.rawTotal()==roll.dice().stream().mapToInt(Integer::intValue).sum()&&roll.effectiveTotal()==roll.rawTotal());
                if(batch.status()==BatchStatus.ROLLED)require(batch.checks().isEmpty()&&batch.packets().isEmpty()&&batch.concentrationObligations().isEmpty());
                else validateCompleted(batch,packetKeys);
            }
        }
        List<UUID> ordered=new ArrayList<>(characters);ordered.addAll(state.monsters().stream().map(MonsterInstance::monsterId).sorted(UUID_ORDER).toList());return List.copyOf(ordered);
    }

    private static void validateCompleted(SaveDamageBatch batch,Set<UUID> packetKeys) {
        var targets=batch.targetProof().targets();require(batch.packets().size()==targets.size()&&batch.checks().size()>=targets.size()&&batch.checks().size()<=2*targets.size());
        for(int i=0;i<batch.checks().size();i++) {
            var c=batch.checks().get(i);
            boolean area = i<targets.size();
            require(c.targetOrdinal()>=0&&c.targetOrdinal()<targets.size()
                    &&(area ? (batch.spellSource()==null?"BREATH_DEX":"SPELL_DEX").equals(c.purpose())
                            &&"ability.dexterity".equals(c.abilityKey()) : "CONCENTRATION_CON".equals(c.purpose())
                            &&"ability.constitution".equals(c.abilityKey()))
                    &&Schema2SaveDamageRules.validCheck(batch,c,area));
        }
        for(int i=0;i<targets.size();i++) {
            var p=batch.packets().get(i);require(p.targetOrdinal()==i&&p.packetKey()!=null&&packetKeys.add(p.packetKey())&&p.sharedRollKey().equals(batch.sharedRoll().rollKey())
                    &&p.saveCheckIndex()==i);
            var save=batch.checks().get(p.saveCheckIndex());require(save.purpose().equals(batch.spellSource()==null?"BREATH_DEX":"SPELL_DEX")&&save.targetOrdinal()==i&&save.difficultyClass()==batch.difficultyClass());
            require(p.maximumHitPoints()>=1&&p.maximumHitPoints()<=65535&&p.beforeHitPoints()>=0&&p.beforeHitPoints()<=p.maximumHitPoints()&&p.beforeTemporaryHitPoints()>=0&&p.beforeTemporaryHitPoints()<=65535&&p.defenses().size()<=32);
            for(var d:p.defenses()) require(d.source()!=null&&Set.of("IMMUNITY","RESISTANCE","VULNERABILITY").contains(d.kind()));
            int damage=Schema2SaveDamageRules.packetDamage(batch,save,p.defenses());
            require(p.damageAmount()==damage&&p.absorbedTemporaryHitPoints()==Math.min(p.beforeTemporaryHitPoints(),damage)
                    &&p.afterTemporaryHitPoints()==p.beforeTemporaryHitPoints()-p.absorbedTemporaryHitPoints()
                    &&p.afterHitPoints()==Math.max(0,p.beforeHitPoints()-(damage-p.absorbedTemporaryHitPoints()))&&(!p.dead()||p.afterHitPoints()==0));
            if (targets.get(i).kind() == CreatureKind.MONSTER && p.damageAmount() > 0)
                require(p.dead() == (p.afterHitPoints() == 0));
        }
        Set<Integer> obligations=new HashSet<>();
        for(var o:batch.concentrationObligations()) {
            require(o.targetOrdinal()>=0&&o.targetOrdinal()<targets.size()&&obligations.add(o.targetOrdinal())&&o.status()!=null);
            var packet=batch.packets().get(o.targetOrdinal());require(o.packetKey().equals(packet.packetKey())&&o.damageAmount()==packet.damageAmount());
            boolean checked=o.status()==ConcentrationDamageStatus.CHECK_SUCCEEDED||o.status()==ConcentrationDamageStatus.CHECK_FAILED;
            require(checked==(o.checkIndex()!=null));
            if(checked) {require(o.holderSourceKey()!=null&&o.damageAmount()>0&&o.difficultyClass()==Math.max(10,o.damageAmount()/2)&&o.checkIndex()>=0&&o.checkIndex()<batch.checks().size());var c=batch.checks().get(o.checkIndex());require(c.purpose().equals("CONCENTRATION_CON")&&c.targetOrdinal()==o.targetOrdinal()&&c.difficultyClass()==o.difficultyClass()&&c.success()==(o.status()==ConcentrationDamageStatus.CHECK_SUCCEEDED));}
        }
    }
    static boolean validAction(EntryIdentity e) {
        return e != null && Schema2FactSyntax.rule(e.rule(), "adventure.monster") && "actions".equals(e.collectionKey())
                && Schema2FactSyntax.identifier(e.moduleKey()) && Schema2FactSyntax.identifier(e.entryKey());
    }


    /** Only identical ordered rosters may inherit individual actors from the preceding version. */
    public static boolean sameRoster(Battle prior, Battle state) {
        if (prior == null || prior.combatants().size() != state.combatants().size()) return false;
        for (int i = 0; i < state.combatants().size(); i++)
            if (!prior.combatants().get(i).characterId().equals(state.combatants().get(i).characterId())) return false;
        return true;
    }

    /** Count the command, outcome and newly retained state fields. Character changes are references. */
    public static long eventFactCount(Event event) {
        Command command = event.command();
        long count = 1L + command.path().size() + command.deployments().size() + command.tieBreakOrder().size()
                + command.monsterDeployments().size() + event.dependencies().size() + event.characterOperations().size()
                + event.resolution().rolls().size() + event.resolution().facts().size()
                + 2L * event.resolution().turnUndeadSaves().size();
        count += command.healingAllocations().size();
        if (event.resolution().explorationMovement() != null) count++; // The command owns its path.
        if (command.castInput() != null) count += 1L + command.castInput().targets().size() + command.castInput().sculptedTargets().size();
        if (command.readyInput() != null) count += readyInputFactCount(command.readyInput());
        if (command.zoneInput() != null) count++;
        if (command.healthInput() != null) count++;
        if (command.breathInput() != null) count++;
        if (command.monsterRestInput() != null) count++;
        if (command.meleeInput() != null) count++;
        if (command.observationCell() != null) count++;
        if (command.dragInput() != null) count += 1L + command.dragInput().path().size();
        if (command.opening() != null) {
            count += 1L + openingGroupFactCount(command.opening().stealthGroups())
                    + openingGroupFactCount(command.opening().initiativeGroups());
        }
        return count + stateFactCount(event.before(), event.after());
    }

    private static long openingGroupFactCount(List<OpeningGroup> groups) {
        return groups.stream().mapToLong(group -> 1L + group.members().size()).sum();
    }

    private static long stateFactCount(Battle prior, Battle state) {
        long count = 1;
        if (prior == null || !state.handoff().equals(prior.handoff()))
            count += state.handoff().arrivals().size() + state.handoff().withdrawals().size();
        if (!sameRoster(prior, state)) count += state.combatants().size();
        else for (int i = 0; i < state.combatants().size(); i++)
            if (!state.combatants().get(i).equals(prior.combatants().get(i))) count++;
        if (prior == null || !state.initiative().equals(prior.initiative())) count += state.initiative().size();
        if (prior == null || !state.triggerFacts().equals(prior.triggerFacts())) count += state.triggerFacts().size();
        if (prior == null || !state.shields().equals(prior.shields())) count += state.shields().size();
        if (prior == null || !state.concentrationHolders().equals(prior.concentrationHolders())) count += state.concentrationHolders().size();
        if (prior == null || !state.environmentZones().equals(prior.environmentZones())) count += state.environmentZones().size();
        if (prior == null || !state.suppressionCauses().equals(prior.suppressionCauses())) count += state.suppressionCauses().size();
        if (prior == null || !state.monsterRests().equals(prior.monsterRests())) count += state.monsterRests().size();
        if (prior == null || !state.meleeControl().equals(prior.meleeControl())) {
            count += state.meleeControl().grapples().size();
            for (MeleeContest contest : state.meleeControl().contests()) count += contest.outcome() == null ? 1 : 3;
        }
        if (prior == null || !state.observation().equals(prior.observation()))
            count += Schema2ObservationRules.factCount(state.observation());
        if (prior == null || !state.ongoingEffects().equals(prior.ongoingEffects()))
            for (OngoingEffect effect : state.ongoingEffects()) count += 1L + effect.targets().size();
        if (prior == null || !state.readyPreparations().equals(prior.readyPreparations()))
            for (ReadyPreparation ready : state.readyPreparations()) count += 1L + readyInputFactCount(ready.input());
        if (prior == null || !state.flows().equals(prior.flows())) count += flowRows(state.flows());
        if (prior == null || !state.monsters().equals(prior.monsters()))
            for (MonsterInstance monster : state.monsters())
                count += 1L + monster.actionUses().size() + (monster.turned() == null ? 0 : 1);
        if (prior == null || !state.saveDamageBatches().equals(prior.saveDamageBatches()))
            count += batchRows(state.saveDamageBatches());
        return count;
    }

    private static long flowRows(List<Flow> flows) {
        long count = 0;
        for (Flow flow : flows) {
            count += 1L + flow.frames().size() + flow.readyReleases().size() + flow.abilityChecks().size() + flow.savingThrows().size();
            for (Window window : flow.windows()) {
                count += window.trigger() == null ? 1 : 2;
                for (Opportunity opportunity : window.opportunities()) count += 1L + opportunity.options().size();
            }
            for (Movement movement : flow.movements()) {
                count += 1L + movement.path().size();
                if (movement.drag() != null) count += 1L + movement.drag().path().size();
            }
            for (AttackAttempt attack : flow.attacks()) {
                count += 1L + attack.damageDice().size();
                if (attack.sneakAttack() != null) count += 1L + attack.sneakAttack().damageDice().size();
                if (attack.knockout() != null) count++;
                if (attack.rangedAttack() != null) count++;
                if (attack.spellAttack()!=null) count += 1L + damageFactCount(attack.spellAttack().damage());
                var monster = attack.monsterAttack();
                if (monster != null) {
                    count += 1L + monster.packTacticsAllies().size();
                    for (var component : monster.damageComponents())
                        count += 1L + component.dice().size() + component.defenses().size();
                    if (monster.onHit() != null) count += monster.onHit().savingThrow() == null ? 1 : 2;
                }
            }
            for (CastAttempt cast : flow.casts()) {
                count += 1L + cast.targets().size() + cast.healingDice().size();
                if (cast.sacredFlame()!=null) count += 2L + damageFactCount(cast.sacredFlame().damage());
                if (cast.sculptSpells()!=null) count += 1L + cast.sculptSpells().targets().size();
            }
        }
        return count;
    }

    private static long batchRows(List<SaveDamageBatch> batches) {
        long count = 0;
        for (SaveDamageBatch batch : batches) {
            count += 1L + batch.targetProof().candidates().size() + batch.targetProof().targets().size()
                    + batch.checks().size() + batch.concentrationObligations().size();
            if (batch.sharedRoll() != null) count += batch.sharedRoll().dice().size();
            if (batch.spellSource() != null) count += 1L + batch.spellSource().sculptedTargets().size();
            for (DamagePacket packet : batch.packets()) count += 1L + packet.defenses().size();
        }
        return count;
    }

    private static long readyInputFactCount(ReadyInput input) {
        return 1L + input.path().size() + (input.spell() == null ? 0 : input.spell().targets().size() + input.spell().sculptedTargets().size());
    }

    private static long damageFactCount(AttackDamageComponent damage) {
        return damage==null ? 0 : 1L+damage.dice().size()+damage.defenses().size();
    }

    private static boolean token(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    private static void uuid(UUID id) {
        require(id != null && id.version() == 4 && id.variant() == 2);
    }

    private static void require(boolean valid) {
        if (!valid) throw corrupt();
    }

    private static Schema2RuntimeFactsException corrupt() {
        return new Schema2RuntimeFactsException("S2_COMBAT_RUNTIME_CORRUPT");
    }
}
