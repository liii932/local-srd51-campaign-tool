package com.dndtool.service;

import com.dndtool.service.Schema2CharacterRuntime.HealthInput;
import com.dndtool.service.Schema2CharacterRuntime.HealthResult;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CombatRules.Context;
import java.util.*;

import static com.dndtool.module.composition.Schema2CompositionKernel.*;
import static com.dndtool.service.Schema2CombatState.*;

/** Finite scene-owner plans; the scene clock determines effect deadlines and each character retains experienced time. */
public final class Schema2ExplorationRules {
    public record TimePlan(int seconds,List<HealthChange> changes,Map<UUID,Context> after) {
        public TimePlan {changes=List.copyOf(changes);after=Map.copyOf(after);}
    }
    public record MoveBudget(Position start, int maxSteps, int stepCostFeet) { }
    public record PreparedHealth(Schema2CharacterHealthRules.PreparedHealth prepared,VitalEffectKind kind) { }
    private Schema2ExplorationRules() { }

    public static void requireExploration(Battle battle) {
        if(battle==null || battle.status()!=Status.EXPLORATION) throw invalid("S2_EXPLORATION_REQUIRED");
        if(battle.activeFlow()!=null) throw invalid("ACTION_FLOW_BUSY");
    }

    /** No fabricated turns: an unstable zero-HP character must receive care or enter a real turn order. */
    public static void requireTimeSafe(Map<UUID,Context> roster,int seconds) {
        if (seconds < 1 || seconds > Schema2CombatTimeRules.MAX_EXPLORATION_SECONDS || roster.isEmpty() && !(roster instanceof Schema2SceneRoster))
            throw invalid("S2_EXPLORATION_TIME_INPUT");
        if (roster.isEmpty()) requireSceneTime(Schema2SceneRoster.second(roster), seconds);
        Long now=null;
        for(Context context:roster.values()) {
            var state=context.character();long value=context.sceneSecond();
            if(now!=null&&value!=now) throw invalid("S2_COMBAT_CLOCK_MISMATCH");now=value;
            requireSceneTime(value,seconds);
            if(state.hitPoints()==0&&!state.health().stable()&&!state.health().dead()) throw invalid("S2_EXPLORATION_UNSTABLE_CHARACTER");
            Schema2CombatTimeRules.advanceExplorationSeconds(context.material(),state,seconds);
        }
    }

    static void requireSceneTime(long before, int seconds) {
        if (before < 0 || before > Schema2CharacterRestRules.MAX_MINUTE * 60 - seconds)
            throw invalid("S2_COMBAT_TIME_CAPACITY");
    }

    public static TimePlan advanceTime(Map<UUID,Context> roster,int seconds,UUID frameKey) {
        uuid(frameKey);requireTimeSafe(roster,seconds);
        List<HealthChange> changes=new ArrayList<>();Map<UUID,Context> after=new LinkedHashMap<>();
        for(UUID id:roster.keySet().stream().sorted(Comparator.comparing(UUID::toString)).toList()) {
            Context context=roster.get(id);var before=context.character();
            var next=Schema2CombatTimeRules.advanceExplorationSeconds(context.material(),before,seconds);
            changes.add(new HealthChange(id,before,next,frameKey,0,false,
                    new HealthResult(List.of(),null,null,0,(int)Math.max(0,next.hitPoints()-before.hitPoints())),false,true,seconds));
            after.put(id,context.after(next,seconds));
        }
        return new TimePlan(seconds,changes,after);
    }

    /** The shared six-second movement budget, independent of the route's occupancy. */
    public static MoveBudget moveBudget(Map<UUID,Context> roster,Battle battle,UUID actor) {
        requireExploration(battle);
        if (battle.flows().size() >= Schema2CombatRules.MAX_FLOWS) throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
        requireTimeSafe(roster,6);
        Context context=roster.get(actor);
        if(context==null||context.character().hitPoints()==0||context.character().health().dead()) throw invalid("S2_COMBAT_ACTOR_INACTIVE");
        Combatant mover=battle.combatants().stream().filter(c->c.characterId().equals(actor)).findFirst()
                .orElseThrow(()->invalid("S2_COMBAT_CHARACTER_NOT_FOUND"));
        int speed = new Schema2CharacterEquipmentRules().walkingSpeed(context.material(), context.initial(), context.character());
        int stepCostFeet=mover.prone()?10:5;
        return new MoveBudget(mover.position(), Math.min(Schema2CombatRules.MAX_PATH, speed / stepCostFeet), stepCostFeet);
    }

    /** One interval preserves each cell boundary for zone reconciliation. */
    public static void prepareMove(Map<UUID,Context> roster,Battle battle,UUID actor,List<Position> path) {
        MoveBudget budget = moveBudget(roster, battle, actor);
        if(path==null||path.isEmpty()||path.size()>budget.maxSteps()) throw invalid("S2_EXPLORATION_PATH");
        Set<Position> occupied=new HashSet<>();
        for(Combatant other:battle.combatants()) if(!other.characterId().equals(actor)) occupied.add(other.position());
        Position from=budget.start();
        for(Position step:path) {
            if(step==null||from.distanceFeet(step)!=5||occupied.contains(step)) throw invalid("S2_EXPLORATION_PATH");
            from=step;
        }
    }

    public static PreparedHealth prepareHealth(Map<UUID,Context> roster,Battle battle,UUID target,HealthInput input) {
        requireExploration(battle);
        Context context=roster.get(target);
        if(context==null||input==null||input.effect()==null) throw invalid("S2_EXPLORATION_HEALTH_INPUT");
        var command=new Schema2CharacterRuntime.Command("HEALTH_EFFECT_RESOLVED",null,0,null,null,null,
                GrowthChoices.EMPTY,null,null,null,input);
        var prepared=new Schema2CharacterHealthRules().prepare(context.material(),context.character(),command);
        var effects=context.material().projection().rules().stream().filter(FinalVitalEffect.class::isInstance).map(FinalVitalEffect.class::cast)
                .filter(r->r.enabled()&&r.identity().equals(input.effect())).toList();
        if(effects.size()!=1) throw invalid("S2_HEALTH_EFFECT_UNSUPPORTED");
        return new PreparedHealth(prepared,effects.getFirst().definition().kind());
    }

    /** Minimum return length with the current occupancy in the same eight-direction movement grid. */
    static int groundReturnSteps(Schema2CombatRules.SceneGrid grid, Position from, Position to, Set<Position> occupied) {
        int direct = from.distanceFeet(to) / 5;
        if (direct == 0 || occupied.isEmpty()) return direct;
        record Step(Position cell, int distance, int remaining) {
            int total() { return distance + remaining; }
        }
        // In an open grid only the finitely many occupied cells can add detours. A cut-off
        // destination needs a separate occupancy change before the owner can move there.
        int detourLimit = direct + 2 * occupied.size();
        var open = new PriorityQueue<>(Comparator.comparingInt(Step::total).thenComparingInt(Step::remaining));
        Map<Position, Integer> best = new HashMap<>();
        best.put(from, 0);
        open.add(new Step(from, 0, direct));
        while (!open.isEmpty()) {
            Step step = open.remove();
            if (step.remaining() == 0) return step.distance();
            if (step.distance() > best.get(step.cell())) continue;
            int nextDistance = step.distance() + 1;
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
                int x = step.cell().x() + dx, y = step.cell().y() + dy;
                if (dx == 0 && dy == 0 || !grid.contains(x, y)) continue;
                Position next = new Position(x, y);
                int remaining = next.distanceFeet(to) / 5;
                if (nextDistance + remaining > detourLimit || occupied.contains(next)
                        || nextDistance >= best.getOrDefault(next, Integer.MAX_VALUE)) continue;
                best.put(next, nextDistance);
                open.add(new Step(next, nextDistance, remaining));
            }
        }
        return detourLimit;
    }

    static void prepareRecovery(Map<UUID, Context> roster, Battle battle, UUID actor, UUID itemId) {
        requireExploration(battle);
        Context context = roster.get(actor);
        if (context == null) throw invalid("S2_COMBAT_CHARACTER_NOT_FOUND");
        var item = Schema2CombatEquipmentFacts.droppedItem(context.character(), battle.combatId(), itemId);
        Combatant owner = battle.combatants().stream().filter(combatant -> combatant.characterId().equals(actor)).findFirst()
                .orElseThrow(() -> invalid("S2_COMBAT_CHARACTER_NOT_FOUND"));
        if (owner.prone()) throw invalid("S2_EXPLORATION_DROPPED_ITEM_PRONE");
        if (!owner.position().equals(new Position(item.groundX(), item.groundY())))
            throw invalid("S2_EXPLORATION_DROPPED_ITEM_WRONG_CELL");
    }

    /** Bless has no end callback; one accepted time interval can end its complete deadline set atomically. */
    public static Battle expire(Battle battle,long second,List<CombatFact> facts) {
        battle = Schema2TurnUndeadRules.expire(battle, second, facts);
        List<OngoingEffect> effects=new ArrayList<>();Set<UUID> ended=new HashSet<>();
        for(OngoingEffect effect:battle.ongoingEffects()) {
            if(effect.status()==EffectStatus.ACTIVE&&effect.expiresAtSecond()<=second) {
                ended.add(effect.effectKey());
                effect=new OngoingEffect(effect.effectKey(),effect.spell(),effect.casterId(),effect.targets(),effect.startedAtSecond(),
                        effect.expiresAtSecond(),EffectStatus.ENDED,"DURATION_EXPIRED");
                facts.add(new CombatFact("CONCENTRATION_ENDED",effect.casterId(),effect.effectKey(),"DURATION_EXPIRED"));
            }
            effects.add(effect);
        }
        var holders=battle.concentrationHolders().stream().filter(h->h.kind()!=ConcentrationKind.BLESS_EFFECT||!ended.contains(h.sourceKey())).toList();
        Battle expired = new Battle(battle.combatId(),battle.campaignId(),battle.combatRule(),battle.status(),battle.round(),battle.turnNumber(),
                battle.activeOrdinal(),battle.version(),battle.combatants(),battle.initiative(),battle.flows(),effects,battle.readyPreparations(),
                battle.triggerFacts(),battle.shields(),holders,battle.environmentZones(),battle.suppressionCauses(),battle.monsters(),battle.saveDamageBatches(),battle.monsterRests(),battle.meleeControl(),battle.observation(), battle.handoff());
        return Schema2MonsterRules.recoverStable(expired, second, facts);
    }
}
