package com.dndtool.service;

import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatRules.SceneGrid;
import java.util.*;

import static com.dndtool.module.composition.Schema2CompositionKernel.MonsterCreatureType.UNDEAD;
import static com.dndtool.service.Schema2CombatRules.combatant;
import static com.dndtool.service.Schema2CombatState.*;

/** Turn Undead owns its frozen save set, timed monster status and restrictions on voluntary actions. */
final class Schema2TurnUndeadRules {
    static final String SAVE_PURPOSE = "TURN_UNDEAD_WIS";
    private static final String WISDOM = "ability.wisdom";
    private static final int RANGE_FEET = 30;
    private static final int DURATION_SECONDS = 60;
    private static final String FROZEN = "ACTION_FLOW_FROZEN_DATA_INVALID";
    private static final String ENDED = "TURN_UNDEAD_ENDED";
    private static final String SAVE_FACT = "TURN_UNDEAD_SAVE";

    record Target(UUID id, boolean sawCaster, boolean heardCaster, Schema2SavingThrowRules.Basis basis) { }
    record Plan(UUID caster, long second, int dc, List<Target> targets) {
        Plan { targets = List.copyOf(targets); }
    }
    record Applied(Battle battle, List<TurnUndeadSave> saves) {
        Applied { saves = List.copyOf(saves); }
    }

    private Schema2TurnUndeadRules() { }

    static Plan prepare(Map<UUID, Context> roster, Battle battle, UUID caster, int dc) {
        long second = roster.get(caster).sceneSecond();
        Schema2ExplorationRules.requireSceneTime(second, DURATION_SECONDS);
        Position origin = combatant(battle, caster).position();
        List<Target> targets = new ArrayList<>();
        for (MonsterInstance monster : battle.monsters().stream()
                .sorted(Comparator.comparing(MonsterInstance::monsterId, Schema2CombatHistory.UUID_ORDER)).toList()) {
            UUID target = monster.monsterId();
            if (monster.captured() || monster.hitPoints() == 0 || origin.distanceFeet(combatant(battle, target).position()) > RANGE_FEET
                    || Schema2MonsterRules.definition(roster, monster.monster()).statBlock().creatureType() != UNDEAD)
                continue;
            // The finite scene models sight barriers and hiding. The spoken prayer is audible within range.
            boolean sawCaster = Schema2ObservationRules.visible(battle, target, caster);
            var basis = Schema2SavingThrowRules.prepare(roster, battle, new CreatureRef(CreatureKind.MONSTER, target), WISDOM);
            targets.add(new Target(target, sawCaster, true, basis));
        }
        return new Plan(caster, second, dc, targets);
    }

    static Applied apply(UUID operation, Battle battle, Plan plan, Schema2ActionFlowRules.Roller dice,
            List<CombatFact> facts) {
        var saves = new ArrayList<TurnUndeadSave>();
        var failed = new HashSet<UUID>();
        for (Target target : plan.targets()) {
            BatchCheck check = Schema2SavingThrowRules.resolve(target.basis(), saves.size(), SAVE_PURPOSE,
                    target.id(), plan.dc(), dice);
            saves.add(new TurnUndeadSave(target.id(), target.sawCaster(), target.heardCaster(), check));
            if (!check.success()) failed.add(target.id());
            facts.add(saveFact(operation, target.id(), check.success()));
        }
        var effect = new TurnedEffect(operation, plan.caster(), plan.second(), plan.second() + DURATION_SECONDS);
        var monsters = battle.monsters().stream().map(m -> failed.contains(m.monsterId()) ? m.withTurned(effect) : m).toList();
        return new Applied(Schema2MonsterRules.with(battle, monsters, battle.saveDamageBatches()), saves);
    }

    private static CombatFact saveFact(UUID operation, UUID monster, boolean succeeded) {
        return new CombatFact(SAVE_FACT, monster, operation, succeeded ? "SAVED" : "TURNED");
    }

    static void recordDamage(MonsterInstance before, MonsterInstance after, List<CombatFact> facts) {
        if (before.turned() != null && after.hitPoints() < before.hitPoints())
            facts.add(endedFact(before, "DAMAGED"));
    }

    private static CombatFact endedFact(MonsterInstance monster, String reason) {
        return new CombatFact(ENDED, monster.monsterId(), monster.turned().operationId(), reason);
    }

    static Battle expire(Battle battle, long second, List<CombatFact> facts) {
        List<MonsterInstance> monsters = new ArrayList<>(battle.monsters());
        boolean expired = false;
        for (int i = 0; i < monsters.size(); i++) {
            MonsterInstance monster = monsters.get(i);
            if (monster.turned() != null && second >= monster.turned().expiresAtSecond()) {
                facts.add(endedFact(monster, "DURATION_EXPIRED"));
                monsters.set(i, monster.withTurned(null));
                expired = true;
            }
        }
        return expired ? Schema2MonsterRules.with(battle, monsters, battle.saveDamageBatches()) : battle;
    }

    static TurnedEffect active(Battle battle, UUID actor) {
        for (MonsterInstance monster : battle.monsters())
            if (monster.monsterId().equals(actor)) return monster.turned();
        return null;
    }

    static boolean validStatus(MonsterInstance monster, Collection<UUID> characters) {
        TurnedEffect effect = monster.turned();
        return effect == null || monster.hitPoints() > 0 && characters.contains(effect.casterId())
                && effect.operationId() != null && effect.operationId().version() == 4 && effect.operationId().variant() == 2
                && effect.startedAtSecond() >= 0 && effect.expiresAtSecond() == effect.startedAtSecond() + DURATION_SECONDS
                && effect.expiresAtSecond() <= Schema2CharacterRestRules.MAX_MINUTE * 60;
    }

    static void validateTransition(Schema2CombatHistory.Event event) {
        Battle before = event.before();
        Battle after = event.after();
        UUID caster = event.command().actorId();
        List<TurnUndeadSave> saves = event.resolution().turnUndeadSaves();
        Map<UUID, MonsterInstance> previous = new HashMap<>();
        if (before != null) for (MonsterInstance monster : before.monsters()) previous.put(monster.monsterId(), monster);
        Map<UUID, Boolean> succeeded = new LinkedHashMap<>();
        List<Roll> rolls = new ArrayList<>();
        List<CombatFact> saveFacts = new ArrayList<>();
        boolean turn = event.command().kind() == Kind.TURN_UNDEAD;
        if (!turn && !saves.isEmpty() || turn && (before == null || before.status() != Status.ACTIVE
                || !Objects.equals(caster, before.activeActor()))) throw corrupt();
        UUID last = null;
        for (int i = 0; i < saves.size(); i++) {
            TurnUndeadSave save = saves.get(i);
            UUID target = save.targetId();
            BatchCheck check = save.check();
            MonsterInstance old = previous.get(target);
            if (old == null || old.captured() || old.hitPoints() == 0
                    || last != null && Schema2CombatHistory.UUID_ORDER.compare(last, target) >= 0
                    || combatant(before, caster).position().distanceFeet(combatant(before, target).position()) > RANGE_FEET
                    || !save.heardCaster() || save.sawCaster() != Schema2ObservationRules.visible(before, target, caster)
                    || check == null || !SAVE_PURPOSE.equals(check.purpose()) || !WISDOM.equals(check.abilityKey())
                    || check.targetOrdinal() != i || check.mode() != CheckMode.ROLL || check.advantage() || check.disadvantage()
                    || !Schema2SavingThrowRules.validResult(check)) throw corrupt();
            var bless = Schema2SpellRules.blessing(before, target);
            if (!Objects.equals(check.blessingEffectKey(), bless == null ? null : bless.effectKey())) throw corrupt();
            last = target;
            succeeded.put(target, check.success());
            rolls.add(new Roll(SAVE_PURPOSE + "_D20", target, 20, check.firstD20()));
            if (check.blessingD4() != null) rolls.add(new Roll(SAVE_PURPOSE + "_BLESS_D4", target, 4, check.blessingD4()));
            saveFacts.add(saveFact(event.operationId(), target, check.success()));
        }
        if (!rolls.equals(event.resolution().rolls().stream().filter(r -> Objects.toString(r.purpose(), "").startsWith(SAVE_PURPOSE + "_")).toList())
                || !saveFacts.equals(event.resolution().facts().stream().filter(f -> SAVE_FACT.equals(f.kind())).toList())) throw corrupt();

        List<CombatFact> ended = event.resolution().facts().stream().filter(f -> ENDED.equals(f.kind())).toList();
        Set<CombatFact> expectedEnded = new HashSet<>();
        boolean timeAdvanced = event.resolution().healthChanges().stream().anyMatch(HealthChange::timeAdvance)
                || event.resolution().facts().stream().anyMatch(fact -> "ROUND_TIME_ADVANCED".equals(fact.kind()));
        for (MonsterInstance next : after.monsters()) {
            MonsterInstance old = previous.remove(next.monsterId());
            TurnedEffect beforeEffect = old == null ? null : old.turned();
            TurnedEffect afterEffect = next.turned();
            Boolean saved = succeeded.remove(next.monsterId());
            if (Boolean.FALSE.equals(saved)) {
                if (afterEffect == null || !event.operationId().equals(afterEffect.operationId())
                        || !caster.equals(afterEffect.casterId()) || old.hitPoints() != next.hitPoints()) throw corrupt();
            } else if (beforeEffect != null && next.hitPoints() < old.hitPoints()) {
                if (afterEffect != null) throw corrupt();
                expectedEnded.add(endedFact(old, "DAMAGED"));
            } else if (beforeEffect != null && afterEffect == null && timeAdvanced) {
                expectedEnded.add(endedFact(old, "DURATION_EXPIRED"));
            } else if (!Objects.equals(beforeEffect, afterEffect)) throw corrupt();
        }
        if (!succeeded.isEmpty() || previous.values().stream().anyMatch(m -> m.turned() != null)
                || ended.size() != expectedEnded.size() || !expectedEnded.equals(new HashSet<>(ended))) throw corrupt();
    }

    private static Schema2RuntimeFactsException corrupt() {
        return new Schema2RuntimeFactsException("S2_COMBAT_RUNTIME_CORRUPT");
    }

    static void validateFrozen(Map<UUID, Context> roster, Battle battle) {
        for (MonsterInstance monster : battle.monsters()) {
            TurnedEffect effect = monster.turned();
            if (effect == null) continue;
            Context caster = roster.get(effect.casterId());
            if (caster == null || caster.sceneSecond() < effect.startedAtSecond()
                    || caster.sceneSecond() >= effect.expiresAtSecond()
                    || Schema2MonsterRules.definition(roster, monster.monster()).statBlock().creatureType() != UNDEAD)
                throw invalid(FROZEN);
        }
    }

    static boolean departuresSafe(Battle battle, Set<UUID> remaining) {
        return battle.monsters().stream().allMatch(m -> m.turned() == null
                || remaining.contains(m.monsterId()) && remaining.contains(m.turned().casterId()));
    }

    static void requireCommand(Schema2CombatRules combat, Map<UUID, Context> roster, Battle battle, Command command,
            Set<UUID> knownPositions) {
        UUID actor = command.actorId();
        if (actor == null || active(battle, actor) == null) return;
        if (battle.status() != Status.ACTIVE) {
            if (command.kind() == Kind.BEGIN_MONSTER_REST) throw invalid("S2_TURN_UNDEAD_ACTION");
            return;
        }
        switch (command.kind()) {
            case MOVE, DASH, END_COMBAT, CONTINUE_FLOW, CONTINUE_MOVEMENT -> { }
            case STAND_UP -> {
                Flight flight = flight(combat, roster, battle, actor, knownPositions);
                if (flight.mover().prone() && flight.mover().remainingMovementHalfFeet(flight.speed()) >= flight.speed()
                        && flight.maximumDistance(flight.mover().position(), flight.budget() - flight.speed(), false)
                                < flight.maximumDistance()) throw invalid("S2_TURN_UNDEAD_MUST_FLEE");
            }
            case ESCAPE_GRAPPLE -> {
                if (!Schema2MeleeControlRules.grappled(battle, actor)) throw invalid("S2_TURN_UNDEAD_ACTION");
            }
            case END_TURN, DODGE -> {
                Flight flight = flight(combat, roster, battle, actor, knownPositions);
                if (flight.maximumDistance() > flight.mover().position().distanceFeet(flight.source()))
                    throw invalid("S2_TURN_UNDEAD_MUST_FLEE");
            }
            default -> throw invalid("S2_TURN_UNDEAD_ACTION");
        }
    }

    static boolean stepAllowed(Battle battle, UUID actor, Position from, Position next, SceneGrid grid) {
        TurnedEffect turned = active(battle, actor);
        if (turned == null) return true;
        Position source = combatant(battle, turned.casterId()).position();
        return grid.contains(next) && retreatStep(from.distanceFeet(source), next.distanceFeet(source));
    }

    private static boolean retreatStep(int fromDistance, int nextDistance) {
        return nextDistance >= fromDistance || nextDistance > RANGE_FEET;
    }

    static boolean pathAllowed(Schema2CombatRules combat, Map<UUID, Context> roster, Battle battle, UUID actor,
            List<Position> path, int pathCost, Set<UUID> knownPositions) {
        if (active(battle, actor) == null) return true;
        Flight flight = flight(combat, roster, battle, actor, knownPositions);
        Position origin = flight.mover().position();
        Position previous = origin;
        for (Position step : path) {
            if (!stepAllowed(battle, actor, previous, step, flight.grid())) return false;
            previous = step;
        }
        int best = flight.maximumDistance();
        return best > origin.distanceFeet(flight.source())
                && flight.maximumDistance(previous, flight.budget() - pathCost, flight.mover().prone()) == best;
    }

    private static Flight flight(Schema2CombatRules combat, Map<UUID, Context> roster, Battle battle, UUID actor,
            Set<UUID> knownPositions) {
        int speed = combat.speed(roster, battle, actor);
        Combatant mover = combatant(battle, actor);
        int budget = speed == 0 ? 0 : mover.remainingMovementHalfFeet(speed) + (mover.actionAvailable() ? 2 * speed : 0);
        Set<Position> occupied = new HashSet<>();
        for (Combatant other : battle.combatants())
            if (!other.characterId().equals(actor) && Schema2CombatRules.positionKnown(knownPositions, other.characterId()))
                occupied.add(other.position());
        SceneGrid grid = Schema2SceneRoster.grid(roster);
        Position source = combatant(battle, active(battle, actor).casterId()).position();
        return new Flight(grid, source, occupied, mover, speed, budget);
    }

    private record Flight(SceneGrid grid, Position source, Set<Position> occupied, Combatant mover, int speed, int budget) {
        int maximumDistance() { return maximumDistance(mover.position(), budget, mover.prone()); }

        int maximumDistance(Position start, int halfFeet, boolean prone) {
            // Standing consumes half the base speed. Crawling doubles the cost of each cell.
            int steps = prone ? Math.max(halfFeet / 20, (halfFeet - speed) / 10) : halfFeet / 10;
            int farthest = start.distanceFeet(source);
            int limit = farthest + 5 * steps;
            var visited = new HashSet<>(Set.of(start));
            List<Position> frontier = List.of(start);
            for (int step = 0; step < steps && !frontier.isEmpty(); step++) {
                var nextFrontier = new ArrayList<Position>();
                for (Position from : frontier) {
                    int fromDistance = from.distanceFeet(source);
                    for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
                        int x = from.x() + dx, y = from.y() + dy;
                        if (!grid.contains(x, y)) continue;
                        Position next = new Position(x, y);
                        int nextDistance = next.distanceFeet(source);
                        if (!retreatStep(fromDistance, nextDistance) || occupied.contains(next) || !visited.add(next)) continue;
                        if (nextDistance == limit) return limit;
                        farthest = Math.max(farthest, nextDistance);
                        nextFrontier.add(next);
                    }
                }
                frontier = nextFrontier;
            }
            return farthest;
        }
    }
}
