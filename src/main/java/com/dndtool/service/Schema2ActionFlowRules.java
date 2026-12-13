package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.*;
import com.dndtool.service.Schema2CharacterRuntime.State;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentItem;
import com.dndtool.service.Schema2CharacterRuntime.HealthResult;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatState.Stage;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.dndtool.module.composition.Schema2CompositionKernel.FIRE_BOLT_ALGORITHM;
import static com.dndtool.service.Schema2CombatState.*;

/** The single typed continuation graph for attack, movement, casting and prepared reactions. */
final class Schema2ActionFlowRules {
    private static final String MOVEMENT_INTERRUPTED = "ACTOR_INACTIVE_OR_NO_MOVEMENT";
    private static final String DRAG_ENDED = "GRAPPLE_ENDED";
    static final String MONSTER_HIT_STR = "MONSTER_HIT_STR";
    static final String SACRED_FLAME_DEX = "SACRED_FLAME_DEX";
    interface Roller { int draw(String purpose,UUID subject,int sides); }
    private final Schema2CombatRules combat;
    private final Schema2SpellRules spells=new Schema2SpellRules();
    private final Schema2CharacterEquipmentRules equipment=new Schema2CharacterEquipmentRules();
    private final Schema2CharacterHealthRules health=new Schema2CharacterHealthRules();
    Schema2ActionFlowRules(Schema2CombatRules combat) { this.combat=combat; }
    static boolean continuation(Kind k) { return Schema2SneakAttackRules.decision(k)||Schema2KnockoutRules.decision(k)||Set.of(Kind.PASS_REACTION,Kind.DECLARE_OPPORTUNITY_ATTACK,Kind.DECLARE_SHIELD,Kind.DECLARE_COUNTERSPELL,Kind.RELEASE_READY,Kind.ADVANCE_WINDOW,Kind.CONTINUE_FLOW,Kind.CONTINUE_MOVEMENT).contains(k); }
    static boolean handles(Kind k) { return continuation(k)||Set.of(Kind.ATTACK,Kind.MONSTER_ATTACK,Kind.MOVE,Kind.CAST,Kind.READY_ATTACK,Kind.READY_MOVE,Kind.READY_SPELL).contains(k); }
    void prepare(Map<UUID,Context> roster,Battle b,Command c,Set<UUID> knownPositions) {
        require(c.actorId()!=null && c.deployments().isEmpty() && c.tieBreakOrder().isEmpty() && c.zoneInput()==null && c.zoneKey()==null && c.healthInput()==null && c.seconds()==0 && c.monsterDeployments().isEmpty() && c.breathInput()==null && c.monsterRestInput()==null,"S2_COMBAT_COMMAND");
        require(c.meleeInput()==null&&(c.dragInput()==null||c.kind()==Kind.MOVE),"S2_COMBAT_COMMAND");
        if(b.activeFlow()!=null)for(CastAttempt cast:b.activeFlow().casts())if(cast.status()==CastStatus.PENDING&&cast.coneDirection()!=null
                &&areaInterruption(roster,b,cast)==null&&b.saveDamageBatches().stream().noneMatch(v->v.spellSource()!=null&&v.spellSource().castFrameKey().equals(cast.frameKey())))
            Schema2SaveDamageRules.prepareSpellArea(roster,b,cast.actorId(),cast.coneDirection(),knownPositions);
        if (b.activeFlow() != null) for (CastAttempt cast : b.activeFlow().casts()) {
            if (cast.status() != CastStatus.PENDING || cast.slotLevel() != 0
                    || spellAttackStarted(b.activeFlow(), cast.frameKey())) continue;
            var source = Schema2SpellRules.knownCantrip(roster.get(cast.actorId()), cast.castingRule(), cast.spell(),
                    "ACTION_FLOW_FROZEN_DATA_INVALID");
            if (cantripInterruption(roster, b, cast, source.spell()) == null)
                prepareCantripTarget(roster, b, cast.actorId(), cast.targets().getFirst(), source.spell());
        }
        if(continuation(c.kind())) {
            Flow f=b.activeFlow(); require(f!=null&&f.flowKey().equals(c.flowKey())&&Objects.equals(f.leafFrameKey(),c.leafKey()),"ACTION_FLOW_TARGET_MISMATCH");
            for (AttackAttempt attack : f.attacks()) {
                if (attack.status() != AttackStatus.HIT_PENDING_DAMAGE) continue;
                if (attack.monsterAttack() != null) {
                    var profile = Schema2MonsterRules.attack(roster, b, attack.actorId(), attack.monsterAttack().action(), attack.opportunityAttack());
                    validateRetainedRange(attack, profile.normalRangeFeet(), profile.longRangeFeet());
                    prepareMonsterOnHit(roster, b, attack.targetId(), profile.onHit());
                } else if (attack.spellAttack()!=null) {
                    var cast=Schema2SpellRules.findCast(b,attack.spellAttack().castFrameKey());
                    var source=Schema2SpellRules.knownCantrip(roster.get(cast.actorId()),cast.castingRule(),cast.spell(),
                            "ACTION_FLOW_FROZEN_DATA_INVALID");
                    int range=source.spell().cantripProfile().rangeFeet();
                    validateRetainedRange(attack,range,range);
                    if (!targetDead(roster,b,attack.targetId())) prepareTargetHealth(roster,b,attack.targetId());
                } else {
                    var profile = retainedWeapon(roster, attack);
                    if (profile.ranged()) validateRetainedRange(attack, profile.normalRangeFeet(), profile.longRangeFeet());
                }
            }
            Frame leaf=frame(f,c.leafKey());
            if (Schema2KnockoutRules.decision(c.kind())) {
                require(Schema2KnockoutRules.validCommand(c), "S2_COMBAT_COMMAND");
                require(leaf.stage() == Stage.KNOCKOUT_CHOICE && leaf.kind() == FrameKind.ATTACK
                        && leaf.status() == FrameStatus.WAITING_CHOICE, "ACTION_FLOW_STAGE_INVALID");
                require(ownerActor(f, leaf).equals(c.actorId()), "ACTION_FLOW_TARGET_MISMATCH");
                AttackAttempt attack = f.attacks().stream().filter(a -> a.frameKey().equals(leaf.frameKey()))
                        .findFirst().orElseThrow();
                require(Schema2KnockoutRules.validEvidence(f, leaf, attack)
                        && Schema2KnockoutRules.offer(roster, b, attack), "ACTION_FLOW_FROZEN_DATA_INVALID");
                if (attack.monsterAttack() != null) {
                    var profile = Schema2MonsterRules.attack(roster, b, attack.actorId(), attack.monsterAttack().action(),
                            attack.opportunityAttack());
                    require(!profile.ranged(), "ACTION_FLOW_FROZEN_DATA_INVALID");
                    prepareMonsterOnHit(roster, b, attack.targetId(), profile.onHit());
                } else require(!retainedWeapon(roster, attack).ranged(), "ACTION_FLOW_FROZEN_DATA_INVALID");
                prepareTargetHealth(roster, b, attack.targetId());
                Schema2KnockoutRules.requireRecoveryCapacity(roster, attack.targetId());
                requireCapacity(roster, b, c, knownPositions);
                return;
            }
            if (Schema2SneakAttackRules.decision(c.kind())) {
                require(leaf.stage() == Stage.SNEAK_ATTACK_CHOICE && leaf.kind() == FrameKind.ATTACK
                        && leaf.status() == FrameStatus.WAITING_CHOICE, "ACTION_FLOW_STAGE_INVALID");
                require(ownerActor(f, leaf).equals(c.actorId()), "ACTION_FLOW_TARGET_MISMATCH");
                AttackAttempt attack = f.attacks().stream().filter(a -> a.frameKey().equals(leaf.frameKey()))
                        .findFirst().orElseThrow();
                var expected = sneakAttackOffer(roster, b, attack, retainedWeapon(roster, attack));
                require(expected != null && expected.equals(attack.sneakAttack()), "ACTION_FLOW_FROZEN_DATA_INVALID");
                prepareTargetHealth(roster, b, attack.targetId());
                requireCapacity(roster, b, c, knownPositions);
                return;
            }
            require(leaf.stage() != Stage.SNEAK_ATTACK_CHOICE && leaf.stage() != Stage.KNOCKOUT_CHOICE,
                    "ACTION_FLOW_STAGE_INVALID");
            Window w=window(f,c.windowKey());
            require(Objects.equals(leaf.windowKey(),w.windowKey()),"ACTION_FLOW_TARGET_MISMATCH");
            if(c.kind()==Kind.CONTINUE_FLOW||c.kind()==Kind.CONTINUE_MOVEMENT) {
                require(w.status()==WindowStatus.CLOSED&&w.ownerFrameKey().equals(leaf.frameKey())&&(leaf.kind()==FrameKind.SAVE_DAMAGE?b.saveDamageBatches().stream().filter(v->v.frameKey().equals(leaf.frameKey())).findFirst().orElseThrow().sourceId():ownerActor(f,leaf)).equals(c.actorId())&&c.opportunityKey()==null,"ACTION_FLOW_STAGE_INVALID");
                require(c.itemId()==null&&c.targetId()==null&&c.castInput()==null&&c.readyInput()==null&&c.readyKey()==null&&c.path().isEmpty(),"S2_COMBAT_COMMAND");return;
            }
            require(w.status()==WindowStatus.OPEN&&leaf.kind()==FrameKind.REACTION_SELECTION,"ACTION_FLOW_STAGE_INVALID");
            Opportunity o=current(w);require(o.opportunityKey().equals(c.opportunityKey())&&o.actorId().equals(c.actorId())&&o.selectionFrameKey().equals(leaf.frameKey()),"REACTION_NOT_CURRENT");
            require(c.targetId()==null&&c.path().isEmpty()&&c.readyInput()==null,"S2_COMBAT_COMMAND");
            List<ReactionOption> eligible = eligibleOptions(roster,b,f,w,o,knownPositions);
            if(c.kind()==Kind.PASS_REACTION||c.kind()==Kind.ADVANCE_WINDOW) {
                require(c.itemId()==null&&c.castInput()==null&&c.readyKey()==null,"S2_COMBAT_COMMAND");
                if(c.kind()==Kind.ADVANCE_WINDOW)require(eligible.isEmpty(),"REACTION_OPTION_INVALID");return;
            }
            ReactionOption option=select(o,c);require(option!=null&&eligible.contains(option),"REACTION_OPTION_INVALID");
            if(option.kind()==ReactionKind.OPPORTUNITY_ATTACK) {
                if (option.monsterAttack() == null) prepareAttack(roster,b,c.actorId(),w.trigger().subjectId(),c.itemId(),true);
                else prepareMonsterAttack(roster,b,c.actorId(),w.trigger().subjectId(),option.monsterAttack(),true);
            }
            else if(option.kind()==ReactionKind.READY_RELEASE) {
                ReadyPreparation ready=ready(b,c.readyKey());require(ready.status()==ReadyStatus.ARMED,"REACTION_OPTION_INVALID");
                prepareReadyResponse(roster,b,ready,knownPositions);
            } else {if(option.kind()==ReactionKind.COUNTERSPELL)require(Objects.equals(c.castInput().targetCastFrameKey(),w.trigger().sourceFrameKey()),"REACTION_OPTION_INVALID");spells.prepare(roster,b,c.actorId(),c.castInput(),true);}
            int depth=0,chain=0;Frame cursor=frame(f,w.ownerFrameKey());
            while(cursor!=null) {chain++;if(cursor.invocation()==Invocation.REACTION)depth++;cursor=cursor.parentFrameKey()==null?null:frame(f,cursor.parentFrameKey());}
            require(depth<8,"REACTION_DEPTH_LIMIT");require(chain+4<=32&&f.frames().size()+4<=1024&&f.windows().size()+3<=1024,"ACTION_FLOW_LIMIT_EXCEEDED");requireCapacity(roster,b,c,knownPositions);return;
        }
        require(c.flowKey()==null&&c.leafKey()==null&&c.windowKey()==null&&c.opportunityKey()==null&&c.readyKey()==null,"S2_COMBAT_COMMAND");
        require(b.status()==Status.EXPLORATION&&c.kind()==Kind.CAST||c.actorId().equals(b.activeActor()),"S2_COMBAT_NOT_CURRENT_TURN");
        require(b.flows().size()<Schema2CombatRules.MAX_FLOWS,"ACTION_FLOW_LIMIT_EXCEEDED");Combatant actor=actor(b,c.actorId());
        if (c.kind() != Kind.MONSTER_ATTACK && c.kind() != Kind.MOVE) {
            require(roster.containsKey(c.actorId()), "S2_MONSTER_ACTION_UNSUPPORTED");
            active(roster.get(c.actorId()).character());
        }
        switch(c.kind()) {
            case ATTACK -> {
                require(c.targetId()!=null&&c.itemId()!=null&&c.path().isEmpty()&&c.castInput()==null&&c.readyInput()==null,"S2_COMBAT_COMMAND");
                if (!actor.hasOpenAttackSequence()) Schema2CombatRules.prepareAttackSequence(actor, roster.get(c.actorId()));
                prepareAttack(roster,b,c.actorId(),c.targetId(),c.itemId(),false);
            }
            case MONSTER_ATTACK -> {
                require(actor.actionAvailable(), "S2_COMBAT_ACTION_UNAVAILABLE");
                prepareMonsterAttack(roster, b, c.actorId(), c.targetId(), c.monsterAttackInput().action(), false);
            }
            case MOVE -> {require(c.targetId()==null&&c.itemId()==null&&c.castInput()==null&&c.readyInput()==null,"S2_COMBAT_COMMAND");prepareMove(roster,b,c.actorId(),c.path(),false,dragPlan(b,c),knownPositions);}
            case CAST -> {
                require(c.targetId()==null&&c.itemId()==null&&c.path().isEmpty()&&c.castInput()!=null&&c.readyInput()==null,"S2_COMBAT_COMMAND");
                require(b.status()==Status.EXPLORATION||actor.actionAvailable(),"S2_COMBAT_ACTION_UNAVAILABLE");
                var prepared = spells.prepare(roster,b,c.actorId(),c.castInput(),false,knownPositions);
                if (prepared.spell().cantripProfile() != null)
                    prepareCantripTarget(roster, b, c.actorId(), c.castInput().targets().getFirst(), prepared.spell());
                if(b.status()==Status.EXPLORATION)Schema2ExplorationRules.requireTimeSafe(roster,6);
            }
            case READY_ATTACK,READY_MOVE,READY_SPELL -> {
                require(c.targetId()==null&&c.itemId()==null&&c.path().isEmpty()&&c.castInput()==null&&c.readyInput()!=null,"S2_COMBAT_COMMAND");
                require(actor.actionAvailable(),"S2_COMBAT_ACTION_UNAVAILABLE");ReadyInput r=c.readyInput();validateTrigger(b,r.trigger());
                require(b.readyPreparations().stream().noneMatch(v->v.actorId().equals(c.actorId())&&Set.of(ReadyStatus.PREPARING,ReadyStatus.ARMED).contains(v.status())),"S2_READY_ALREADY_ARMED");
                if (c.kind() == Kind.READY_ATTACK) {
                    require(r.responseKind()==ReadyResponseKind.ATTACK&&r.spell()==null&&r.path().isEmpty()
                            &&r.targetId()!=null&&r.itemId()!=null,"S2_READY_COMMAND");
                    require(!b.captive(r.targetId()), "S2_COMBAT_TARGET_UNKNOWN");
                    require(!c.actorId().equals(r.targetId())&&actor.side()!=actor(b,r.targetId()).side(),"S2_COMBAT_TARGET");
                    require(Schema2ObservationRules.knownPosition(b,c.actorId(),r.targetId())!=null,"S2_COMBAT_TARGET_UNKNOWN");
                    combat.meleeWeapon(roster.get(c.actorId()),r.itemId());
                    if(targetAtAim(b,c.actorId(),r.targetId()))prepareTargetHealth(roster,b,r.targetId());
                }
                if(c.kind()==Kind.READY_MOVE) {require(r.responseKind()==ReadyResponseKind.MOVE&&r.spell()==null&&r.targetId()==null&&r.itemId()==null,"S2_READY_COMMAND");prepareMove(roster,b,c.actorId(),r.path(),true,null,knownPositions);}
                if(c.kind()==Kind.READY_SPELL) {
                    require(r.responseKind()==ReadyResponseKind.SPELL&&r.spell()!=null&&r.targetId()==null&&r.itemId()==null&&r.path().isEmpty(),"S2_READY_COMMAND");
                    require(r.spell().slotLevel()!=0,"S2_SPELL_READY_CANTRIP_UNSUPPORTED");
                    require(r.spell().coneDirection()==null,"S2_SPELL_READY_AREA_UNSUPPORTED");
                    spells.prepare(roster,b,c.actorId(),r.spell());
                }
            }
            default -> throw invalid("S2_COMBAT_COMMAND");
        }
        requireCapacity(roster,b,c,knownPositions);
    }
    private void prepareTargetHealth(Map<UUID,Context> roster,Battle b,UUID target) {
        if(roster.containsKey(target))health.prepareDamage(roster.get(target).material(),roster.get(target).character());
        else {var m=Schema2MonsterRules.instance(b,target);Schema2MonsterRules.definition(roster,m.monster());if(m.dead())throw invalid("S2_HEALTH_DEAD");}
    }
    private WeaponAttackDefinition retainedWeapon(Map<UUID, Context> roster, AttackAttempt attack) {
        return combat.launchedWeapon(roster.get(attack.actorId()), attack.itemId(), attack.rangedAttack() != null);
    }
    private static SneakAttackEvidence sneakAttackOffer(Map<UUID,Context> roster,Battle battle,
            AttackAttempt attack,WeaponAttackDefinition weapon) {
        return targetDead(roster,battle,attack.targetId()) ? null : Schema2SneakAttackRules.offer(roster,battle,attack,weapon);
    }
    private void prepareCantripTarget(Map<UUID,Context> roster, Battle battle, UUID source, UUID target,
            SpellDefinition spell) {
        require(!battle.captive(target), "S2_SPELL_TARGET");
        int range = spell.cantripProfile().rangeFeet();
        if (FIRE_BOLT_ALGORITHM.equals(spell.algorithm())) {
            Combatant attacker = actor(battle, source);
            AttackAim aim = attackAim(battle, attacker, actor(battle, target));
            require(attacker.position().distanceFeet(aim.position()) <= range, "S2_COMBAT_OUT_OF_RANGE");
            if (!aim.targetAtPosition() || unseenDeadAtAim(roster,battle,target,aim)) return;
            Context defender = roster.get(target);
            if (defender != null) equipment.derive(defender.material(), defender.character());
        } else {
            require(Schema2SpellRules.directTargetAvailable(battle, source, target, range), "S2_SPELL_TARGET");
            Schema2SavingThrowRules.prepare(roster, battle, creatureRef(roster, target), "ability.dexterity");
        }
        prepareTargetHealth(roster, battle, target);
    }

    private static boolean spellAttackStarted(Flow flow, UUID castFrame) {
        return flow.attacks().stream().anyMatch(attack -> attack.spellAttack() != null
                && attack.spellAttack().castFrameKey().equals(castFrame));
    }

    private static String cantripInterruption(Map<UUID,Context> roster, Battle battle, CastAttempt cast,
            SpellDefinition spell) {
        UUID source = cast.actorId(), target = cast.targets().getFirst();
        if (!Schema2MonsterRules.living(roster, battle, source)) return "CASTER_INCAPACITATED";
        var attacker = actor(battle, source);
        var defender = actor(battle, target);
        boolean fireBolt = FIRE_BOLT_ALGORITHM.equals(spell.algorithm());
        Position aim = fireBolt ? Schema2ObservationRules.knownPosition(battle, source, target) : defender.position();
        if (aim == null || attacker.position().distanceFeet(aim) > spell.cantripProfile().rangeFeet()
                || Schema2ObservationRules.cover(battle, attacker.position(), aim) == Cover.TOTAL
                || !fireBolt && !Schema2ObservationRules.visible(battle, source, target))
            return "TARGET_UNAVAILABLE";
        if (aim.equals(defender.position()) && Schema2ObservationRules.visible(battle,source,target)
                && targetDead(roster,battle,target))
            return "TARGET_UNAVAILABLE";
        return null;
    }

    private static boolean unseenDeadAtAim(Map<UUID,Context> roster, Battle battle, UUID target, AttackAim aim) {
        return aim.targetAtPosition() && !aim.attackerSeesTarget() && targetDead(roster,battle,target);
    }

    private static boolean targetDead(Map<UUID,Context> roster, Battle battle, UUID target) {
        Context defender = roster.get(target);
        return defender!=null ? defender.character().health().dead() : Schema2MonsterRules.instance(battle,target).dead();
    }
    int batchAfterCost(Map<UUID,Context> roster,Battle b,UUID source) {return b==null?0:readyCost(roster,b,TriggerKind.MONSTER_ACTION_COMPLETED,source,null);}
    Resolution afterBatch(UUID operation,Map<UUID,Context> roster,Battle b,UUID source,UUID frame,Roller dice) {
        Work w=new Work(operation,roster,b,dice);if(!w.open(frame,TriggerKind.MONSTER_ACTION_COMPLETED,source,null,null,0,0))w.finish(frame,Stage.SAVE_DAMAGE_COMPLETED);
        return new Resolution(w.snapshot(),w.changes,List.of(),w.facts);
    }
    Resolution afterSpellBatch(UUID operation,Map<UUID,Context> roster,Battle b,SaveDamageBatch batch,Roller dice) {
        Work w=new Work(operation,roster,b,dice);w.finishSpellBatch(batch);
        return new Resolution(w.snapshot(),w.changes,List.of(),w.facts);
    }
    int spellBatchAfterCost(Map<UUID,Context> roster,Battle b,UUID source) {return readyCost(roster,b,TriggerKind.CAST_COMPLETED,source,null);}
    private void prepareAttack(Map<UUID,Context> roster,Battle b,UUID source,UUID target,UUID item,boolean meleeOnly) {
        require(!b.captive(target), "S2_COMBAT_TARGET_UNKNOWN");
        Combatant a=actor(b,source),t=actor(b,target);require(!source.equals(target)&&a.side()!=t.side(),"S2_COMBAT_TARGET");active(roster.get(source).character());
        Context context = roster.get(source);
        var weapon = meleeOnly ? combat.meleeWeapon(context, item) : combat.weapon(context, item);
        var aim = attackAim(b, a, t);
        requireAttackDistance(a.position().distanceFeet(aim.position()), weapon.reachFeet(), weapon.normalRangeFeet(), weapon.longRangeFeet());
        if (weapon.ranged()) Schema2CombatRules.ammunition(context, weapon);
        if (aim.targetAtPosition()) {
            prepareTargetHealth(roster,b,target);
            if (weaponCouldKnockOut(roster, b, source, target, weapon))
                Schema2KnockoutRules.requireRecoveryCapacity(roster, target);
            if(roster.containsKey(target))equipment.derive(roster.get(target).material(),roster.get(target).character());
        }
    }
    private void prepareMonsterAttack(Map<UUID, Context> roster, Battle battle, UUID source, UUID target, EntryIdentity action,
            boolean opportunity) {
        Combatant attacker = actor(battle, source), defender = actor(battle, target);
        require(!source.equals(target) && attacker.side() != defender.side(), "S2_COMBAT_TARGET");
        require(Schema2MonsterRules.isMonster(battle, source), "S2_MONSTER_ACTION_UNSUPPORTED");
        require(Schema2MonsterRules.living(roster, battle, source), "S2_COMBAT_ACTOR_INACTIVE");
        var profile = Schema2MonsterRules.attack(roster, battle, source, action, opportunity);
        var aim = attackAim(battle, attacker, defender);
        requireAttackDistance(attacker.position().distanceFeet(aim.position()), profile.reachFeet(), profile.normalRangeFeet(), profile.longRangeFeet());
        if (aim.targetAtPosition()) {
            prepareTargetHealth(roster, battle, target);
            if (monsterCouldKnockOut(roster, battle, target, profile))
                Schema2KnockoutRules.requireRecoveryCapacity(roster, target);
            Context context = roster.get(target);
            if (context != null) equipment.derive(context.material(), context.character());
            prepareMonsterOnHit(roster, battle, target, profile.onHit());
        }
    }
    private record AttackAim(Position position, Cover cover, boolean attackerSeesTarget, boolean targetSeesAttacker,
            boolean targetAtPosition) { }

    private static AttackAim attackAim(Battle battle, Combatant attacker, Combatant target) {
        UUID sourceId = attacker.characterId(), targetId = target.characterId();
        Position position = Schema2ObservationRules.knownPosition(battle, sourceId, targetId);
        require(position != null, "S2_COMBAT_TARGET_UNKNOWN");
        Cover cover = Schema2ObservationRules.cover(battle, attacker.position(), position);
        require(cover != Cover.TOTAL, "S2_COMBAT_TOTAL_COVER");
        boolean present = position.equals(target.position());
        return new AttackAim(position, cover, present && Schema2ObservationRules.visible(battle, sourceId, targetId),
                present && Schema2ObservationRules.visible(battle, targetId, sourceId), present);
    }

    private static boolean targetAtAim(Battle battle, UUID source, UUID target) {
        return actor(battle, target).position().equals(Schema2ObservationRules.knownPosition(battle, source, target));
    }

    private static void requireAttackDistance(int distance, int reach, int normalRange, int longRange) {
        if (reach > 0) require(distance <= reach, "S2_COMBAT_OUT_OF_REACH");
        else require(Schema2CombatRules.rangedDistance(distance, normalRange, longRange) != Schema2CombatRules.RangedDistance.OUT_OF_RANGE,
                "S2_COMBAT_OUT_OF_RANGE");
    }
    private static void validateRetainedRange(AttackAttempt attack, int normalRange, int longRange) {
        var ranged = attack.rangedAttack();
        require(ranged == null ? normalRange == 0
                : ranged.normalRangeFeet() == normalRange && ranged.longRangeFeet() == longRange,
                "ACTION_FLOW_FROZEN_DATA_INVALID");
    }
    private static void prepareMonsterOnHit(Map<UUID, Context> roster, Battle battle, UUID target, MonsterOnHitSave onHit) {
        if (onHit != null) Schema2SavingThrowRules.prepare(roster, battle, creatureRef(roster, target), onHit.abilityKey());
    }
    private static CreatureRef creatureRef(Map<UUID, Context> roster, UUID target) {
        return new CreatureRef(roster.containsKey(target) ? CreatureKind.CHARACTER : CreatureKind.MONSTER, target);
    }
    private static DragPlan dragPlan(Battle battle, Command command) {
        DragInput input = command.dragInput();
        if (input == null) return null;
        GrappleRelation relation = Schema2MeleeControlRules.activeGrapple(battle, command.actorId(), input.grappleKey());
        require(relation != null, "S2_COMBAT_GRAPPLE_UNAVAILABLE");
        require(command.path().size() == input.path().size(), "S2_COMBAT_PATH");
        return new DragPlan(relation.grappleKey(), relation.targetId(), actor(battle, relation.targetId()).position(), input.path(), 0);
    }
    private void prepareMove(Map<UUID,Context> roster,Battle b,UUID source,List<Position> path,boolean readied,DragPlan drag,
            Set<UUID> knownPositions) {
        Combatant a=actor(b,source);
        require(Schema2MonsterRules.living(roster,b,source), "S2_COMBAT_ACTOR_INACTIVE");
        // Every potentially reacting monster needs a complete reach and attack reader before any path prefix.
        for (MonsterInstance monster : b.monsters()) {
            Combatant candidate = actor(b, monster.monsterId());
            if (!a.disengaged() && monster.hitPoints() > 0 && monster.turned() == null && candidate.side() != a.side() && candidate.reactionAvailable()) {
                for (MonsterActionEntry entry : Schema2MonsterRules.opportunityAttacks(roster, monster))
                    prepareMonsterOnHit(roster, b, source, entry.actionProfile().attackProfile().onHit());
            }
        }
        require(!path.isEmpty()&&path.size()<=64,"S2_COMBAT_PATH");
        int speed = combat.speed(roster,b,source);
        int allowance = readied ? 2 * speed : turnMovementRemaining(roster, a, speed, drag);
        int pathCost = movementCost(a, path.size() * 5);
        require(pathCost <= allowance, "S2_COMBAT_MOVEMENT_ALLOWANCE");
        require(pathAvailable(b, source, path, drag, 0, knownPositions), "S2_COMBAT_PATH");
        require(Schema2TurnUndeadRules.pathAllowed(combat, roster, b, source, path, pathCost, knownPositions),
                "S2_TURN_UNDEAD_PATH");
        // Every currently equipped weapon and every acquisition feature was exhaustively checked by the shared root preflight.
        prepareTargetHealth(roster,b,source);
    }
    private static boolean pathAvailable(Battle battle, UUID source, List<Position> path, DragPlan drag, int cursor,
            Set<UUID> knownPositions) {
        Combatant a = actor(battle, source);
        UUID target = drag == null ? null : drag.targetId();
        Position carried = drag == null ? null : actor(battle, target).position();
        Set<Position> occupied = new HashSet<>();
        for (Combatant other : battle.combatants())
            if (!other.characterId().equals(source) && !other.characterId().equals(target)
                    && Schema2CombatRules.positionKnown(knownPositions, other.characterId())) occupied.add(other.position());
        Position previous=a.position();
        GrappleRelation relation = drag == null ? null : Schema2MeleeControlRules.activeGrapple(battle, source, drag.grappleKey());
        for (int index = cursor; index < path.size(); index++) {
            Position next = path.get(index);
            if (previous.distanceFeet(next) != 5 || occupied.contains(next)) return false;
            if (drag != null) {
                Position carriedNext = drag.path().get(index);
                if (occupied.contains(carriedNext) || !validDragStep(previous, next, carried, carriedNext, relation.reachFeet()))
                    return false;
                carried = carriedNext;
            }
            previous = next;
        }
        return true;
    }
    static boolean validDragStep(Position origin, Position next, Position targetOrigin, Position targetNext, int reachFeet) {
        // On a unit grid, simultaneous swaps and diagonal crossings share the same midpoint.
        boolean cross = origin.x() + next.x() == targetOrigin.x() + targetNext.x()
                && origin.y() + next.y() == targetOrigin.y() + targetNext.y();
        return !cross && !next.equals(targetNext) && targetOrigin.distanceFeet(targetNext) == 5
                && next.distanceFeet(targetNext) <= reachFeet;
    }
    private static int movementCost(Combatant actor, int distanceFeet) {
        return distanceFeet * (actor.prone() ? 4 : 2);
    }
    private static int turnMovementRemaining(Map<UUID,Context> roster, Combatant actor, int speed, DragPlan drag) {
        if (drag == null) return actor.remainingMovementHalfFeet(speed);
        if (speed == 0) return 0;
        int feet = speed + actor.movementBonus();
        int allowance = dragAllowanceHalfFeet(feet,
                Schema2MeleeControlRules.size(roster.get(actor.characterId())),
                Schema2MeleeControlRules.size(roster.get(drag.targetId())));
        return allowance - actor.movementSpentHalfFeet();
    }
    static int dragAllowanceHalfFeet(int feet, CreatureSize mover, CreatureSize carried) {
        return mover.ordinal() - carried.ordinal() >= 2 ? 2 * feet : feet;
    }
    private void prepareReadyResponse(Map<UUID,Context> roster,Battle battle,ReadyPreparation ready,Set<UUID> knownPositions) {
        ReadyInput input=ready.input();
        if(input.responseKind()==ReadyResponseKind.ATTACK)prepareAttack(roster,battle,ready.actorId(),input.targetId(),input.itemId(),true);
        else if(input.responseKind()==ReadyResponseKind.MOVE)prepareMove(roster,battle,ready.actorId(),input.path(),true,null,knownPositions);
        else {
            require(battle.concentrationHolders().stream().anyMatch(h->h.actorId().equals(ready.actorId())&&h.kind()==ConcentrationKind.READY_SPELL&&h.sourceKey().equals(ready.readyKey())),"S2_SPELL_CONCENTRATION_UNAVAILABLE");
            CastAttempt held=Schema2SpellRules.findCast(battle,ready.heldCastFrameKey());require(held!=null&&held.status()==CastStatus.HELD,"S2_READY_HELD_SPELL_INVALID");
            Schema2OngoingEffectRules.requireCastingAllowed(roster,battle,ready.actorId());boolean bless=isBless(roster,ready.actorId(),held.spell());
            if(bless)require(roster.get(ready.actorId()).sceneSecond()<=Schema2CharacterRestRules.MAX_MINUTE*60-60,"S2_SPELL_TIME_CAPACITY");
            for(UUID target:held.targets()) {
                require(Schema2SpellRules.directTargetAvailable(battle,ready.actorId(),target,bless?30:5),"S2_SPELL_TARGET");
                if(!bless)require(!roster.get(target).character().health().dead(),"S2_HEALTH_DEAD");
            }
        }
    }
    private boolean readyAvailable(Map<UUID,Context> roster,Battle battle,ReadyPreparation ready,Set<UUID> knownPositions) {
        try {prepareReadyResponse(roster,battle,ready,knownPositions);return true;}
        catch(IllegalArgumentException unavailable) {
            if(Set.of("S2_COMBAT_OUT_OF_REACH","S2_COMBAT_WEAPON_NOT_PREPARED","S2_COMBAT_MOVEMENT_ALLOWANCE","S2_COMBAT_PATH","S2_SPELL_TARGET","S2_HEALTH_DEAD","S2_SPELL_ANTIMAGIC_ZONE","S2_COMBAT_TARGET_UNKNOWN","S2_COMBAT_TOTAL_COVER").contains(unavailable.getMessage()))return false;
            throw unavailable;
        }
    }
    private static void validateTrigger(Battle b,ReadyTrigger trigger) {
        require(trigger!=null&&trigger.subjectId()!=null&&b.combatParticipants().stream().anyMatch(a->a.characterId().equals(trigger.subjectId())),"S2_READY_TRIGGER");
        require(Set.of(TriggerKind.CREATURE_ENTER_CELL_AFTER,TriggerKind.ATTACK_COMPLETED,TriggerKind.CAST_COMPLETED,TriggerKind.MONSTER_ACTION_COMPLETED).contains(trigger.kind()),"S2_READY_TRIGGER");
        require((trigger.position()!=null)==(trigger.kind()==TriggerKind.CREATURE_ENTER_CELL_AFTER),"S2_READY_TRIGGER");
    }
    private void requireCharacterCapacity(Map<UUID,Context> roster,Battle b,Command command) {
        Map<UUID,Integer> needed=new HashMap<>();for(UUID actor:roster.keySet())needed.put(actor,0);
        Flow active=b.activeFlow();if(active!=null) {
            for(AttackAttempt attack:active.attacks())if(attack.status()!=AttackStatus.RESOLVED)needed.merge(attack.targetId(),1,Integer::sum);
            for(CastAttempt cast:active.casts())if(cast.status()==CastStatus.PENDING&&cast.readyKey()==null
                    && (cast.slotLevel()==0 ? !spellAttackStarted(active,cast.frameKey())
                            : isAlgorithm(roster,cast.actorId(),cast.spell(),Schema2SpellRules.CURE_WOUNDS)))
                needed.merge(cast.targets().getFirst(),1,Integer::sum);
            if(b.status()==Status.EXPLORATION) {
                var root=active.casts().stream().filter(c->c.frameKey().equals(active.rootFrameKey())).findFirst();if(root.isPresent()&&Set.of(CastStatus.PENDING,CastStatus.COUNTERED).contains(root.get().status()))for(UUID actor:roster.keySet())needed.merge(actor,1,Integer::sum);
            }
        }
        switch(command.kind()) {
            case CAST,READY_SPELL,DECLARE_SHIELD,DECLARE_COUNTERSPELL -> {
                CastInput input=command.kind()==Kind.READY_SPELL?command.readyInput().spell():command.castInput();
                if (input.slotLevel()!=0) needed.merge(command.actorId(),1,Integer::sum);
                if(command.kind()==Kind.CAST&&(input.slotLevel()==0 || isAlgorithm(roster,command.actorId(),input.spell(),Schema2SpellRules.CURE_WOUNDS)))needed.merge(input.targets().getFirst(),1,Integer::sum);
                if(command.kind()==Kind.CAST&&b.status()==Status.EXPLORATION)for(UUID actor:roster.keySet())needed.merge(actor,1,Integer::sum);
            }
            case ATTACK -> {
                if (combat.weapon(roster.get(command.actorId()), command.itemId()).ranged())
                    needed.merge(command.actorId(), 1, Integer::sum);
                if(targetAtAim(b,command.actorId(),command.targetId()))needed.merge(command.targetId(), 1, Integer::sum);
            }
            case MONSTER_ATTACK -> {if(targetAtAim(b,command.actorId(),command.targetId()))needed.merge(command.targetId(),1,Integer::sum);}
            case DECLARE_OPPORTUNITY_ATTACK -> needed.merge(window(active,command.windowKey()).trigger().subjectId(),1,Integer::sum);
            case RELEASE_READY -> {ReadyPreparation ready=ready(b,command.readyKey());if(ready.input().responseKind()==ReadyResponseKind.ATTACK&&targetAtAim(b,ready.actorId(),ready.input().targetId()))needed.merge(ready.input().targetId(),1,Integer::sum);if(ready.input().responseKind()==ReadyResponseKind.SPELL&&isAlgorithm(roster,ready.actorId(),ready.input().spell().spell(),Schema2SpellRules.CURE_WOUNDS))needed.merge(ready.input().spell().targets().getFirst(),1,Integer::sum);}
            default -> { }
        }
        for(var entry:needed.entrySet())if(roster.containsKey(entry.getKey()))require(roster.get(entry.getKey()).character().version()+entry.getValue()<com.dndtool.service.Schema2CharacterRuntime.MAX_EVENTS,"ACTION_FLOW_RESERVATION_INSUFFICIENT");
    }
    private static boolean isAlgorithm(Map<UUID,Context> roster,UUID actor,RuleIdentity spell,String algorithm) {return roster.get(actor).material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).anyMatch(s->s.enabled()&&s.identity().equals(spell)&&algorithm.equals(s.definition().algorithm()));}
    private void requireCapacity(Map<UUID,Context> roster,Battle battle,Command command,Set<UUID> knownPositions) {
        // Full movement projections require an empty path and can depend on unseen reactors.
        boolean projectedMovement = command.kind()==Kind.MOVE
                || command.kind()==Kind.RELEASE_READY && ready(battle,command.readyKey()).input().responseKind()==ReadyResponseKind.MOVE
                || battle.activeFlow()!=null && battle.activeFlow().movements().stream().anyMatch(m -> m.status()==MovementStatus.PENDING);
        if (knownPositions == null || !projectedMovement) {
            requireCauseCapacity(roster,battle,command);
            requireStructureCapacity(roster,battle,command);
        }
        requireCharacterCapacity(roster,battle,command);
    }
    private void requireStructureCapacity(Map<UUID,Context> roster,Battle b,Command command) {
        Flow flow=b.activeFlow();int suffix=mandatorySuffix(roster,b,command,false);
        int created=Set.of(Kind.DECLARE_OPPORTUNITY_ATTACK,Kind.DECLARE_SHIELD,Kind.DECLARE_COUNTERSPELL).contains(command.kind())?1:command.kind()==Kind.RELEASE_READY?2:flow==null&&Set.of(Kind.ATTACK,Kind.MONSTER_ATTACK,Kind.MOVE,Kind.CAST,Kind.READY_SPELL).contains(command.kind())?1:0;
        if (flow == null && command.kind() == Kind.CAST
                && isAlgorithm(roster,command.actorId(),command.castInput().spell(),FIRE_BOLT_ALGORITHM)) created++;
        if (flow != null) created += (int) flow.casts().stream().filter(cast -> cast.status() == CastStatus.PENDING
                && !spellAttackStarted(flow, cast.frameKey())
                && isAlgorithm(roster,cast.actorId(),cast.spell(),FIRE_BOLT_ALGORITHM)).count();
        require((flow==null?0:flow.frames().size())+created+suffix<=1024&&(flow==null?0:flow.windows().size())+suffix<=1024,"ACTION_FLOW_LIMIT_EXCEEDED");
    }
    /** Complete suppression-episode frontier, proved without consuming dice or mutating a persisted graph. */
    static void requireCauseCapacity(Map<UUID,Context> roster,Battle b,Command command) {
        if(b.environmentZones().stream().noneMatch(z->z.endedOperationId()==null))return;
        UUID proof=key(b.combatId(),"cause-capacity-"+b.version());List<OngoingEffect> effects=new ArrayList<>(b.ongoingEffects());List<ShieldEffect> shields=new ArrayList<>(b.shields());
        List<CastAttempt> pending=b.flows().stream().flatMap(f->f.casts().stream()).filter(c->c.status()==CastStatus.PENDING).toList();
        for(CastAttempt c:pending)if(isBless(roster,c.actorId(),c.spell()))addProspectiveBless(effects,c.frameKey(),c.actorId(),c.spell(),c.targets(),roster);
        CastInput input=command.kind()==Kind.CAST?command.castInput():null;
        if(command.kind()==Kind.RELEASE_READY) {ReadyPreparation r=ready(b,command.readyKey());if(r.input().responseKind()==ReadyResponseKind.SPELL)input=r.input().spell();}
        if(input!=null&&isBless(roster,command.actorId(),input.spell()))addProspectiveBless(effects,proof,command.actorId(),input.spell(),input.targets(),roster);
        if(command.kind()==Kind.DECLARE_SHIELD)shields.add(new ShieldEffect(key(proof,"shield"),proof,command.actorId(),b.turnNumber(),b.turnNumber()+b.initiative().size(),EffectStatus.ACTIVE,null));
        Battle base=new Battle(b.combatId(),b.campaignId(),b.combatRule(),b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.version(),b.combatants(),b.initiative(),b.flows(),effects,b.readyPreparations(),b.triggerFacts(),shields,b.concentrationHolders(),b.environmentZones(),b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());
        var initial=Schema2OngoingEffectRules.reconcile(base,proof,0);base=Schema2OngoingEffectRules.withCauses(base,initial.causes());int bound=initial.causes().size();
        record Route(UUID actor,List<Position> path,DragPlan drag,int cursor) { }
        List<Route> routes=new ArrayList<>();for(Flow f:b.flows())if(f.status()==FlowStatus.ACTIVE)for(Movement m:f.movements())if(m.status()==MovementStatus.PENDING)routes.add(new Route(m.actorId(),m.path(),m.drag(),m.cursor()));
        if(command.kind()==Kind.MOVE||command.kind()==Kind.EXPLORATION_MOVE)routes.add(new Route(command.actorId(),command.path(),dragPlan(b,command),0));
        if(command.kind()==Kind.RELEASE_READY) {ReadyPreparation r=ready(b,command.readyKey());if(r.input().responseKind()==ReadyResponseKind.MOVE)routes.add(new Route(r.actorId(),r.input().path(),null,0));}
        int ordinal=0;for(Route route:routes) {
            Battle trial=base;
            for(int index=route.cursor();index<route.path().size();index++) {
                trial=moveActors(trial,route.actor(),route.path().get(index),route.drag(),index,0);
                var result=Schema2OngoingEffectRules.reconcile(trial,proof,++ordinal);trial=Schema2OngoingEffectRules.withCauses(trial,result.causes());
            }
            bound+=trial.suppressionCauses().size()-base.suppressionCauses().size();
        }
        require(bound<=Schema2OngoingEffectRules.MAX_CAUSES,"ACTION_FLOW_LIMIT_EXCEEDED");
    }
    private static void addProspectiveBless(List<OngoingEffect> effects,UUID owner,UUID actor,RuleIdentity spell,List<UUID> targets,Map<UUID,Context> roster) {
        UUID effect=key(owner,"ongoing-effect");if(effects.stream().anyMatch(e->e.effectKey().equals(effect)))return;long now=roster.get(actor).sceneSecond();effects.add(new OngoingEffect(effect,spell,actor,targets,now,now+60,EffectStatus.ACTIVE,null));
    }
    private static boolean isBless(Map<UUID,Context> roster,UUID actor,RuleIdentity spell) {return roster.get(actor).material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).anyMatch(s->s.enabled()&&s.identity().equals(spell)&&Schema2SpellRules.BLESS.equals(s.definition().algorithm()));}
    /** Commands needed to finish by passing every still optional opportunity; each new child reserves its own suffix before acceptance. */
    int mandatorySuffix(Map<UUID,Context> roster,Battle b,Command command) {
        return mandatorySuffix(roster,b,command,true);
    }
    private int mandatorySuffix(Map<UUID,Context> roster,Battle b,Command command,boolean includeAttackChoices) {
        Flow flow=b==null?null:b.activeFlow();int result=0;
        if(flow!=null) {
            for(Window w:flow.windows())if(w.status()!=WindowStatus.CONSUMED)result+=1+(int)w.opportunities().stream().filter(o->o.status()==OpportunityStatus.PENDING).count();
            for(Frame frame:flow.frames())if(frame.status()!=FrameStatus.TERMINAL&&frame.kind()!=FrameKind.REACTION_SELECTION) {
                if(frame.kind()==FrameKind.ATTACK) {
                    AttackAttempt attack=flow.attacks().stream().filter(v->v.frameKey().equals(frame.frameKey())).findFirst().orElseThrow();
                    if (includeAttackChoices && attack.status() == AttackStatus.HIT_PENDING_DAMAGE
                            && attack.itemId() != null && !(attack.disadvantage() && !attack.advantage())
                            && Schema2SneakAttackRules.available(b, roster.get(attack.actorId()), retainedWeapon(roster, attack)))
                        result++;
                    if (includeAttackChoices && (attack.status() == AttackStatus.DAMAGE_PENDING_OUTCOME
                            || attack.status() == AttackStatus.HIT_PENDING_DAMAGE && attackCouldKnockOut(roster, b, attack)))
                        result++;
                    if(frame.stage()!=Stage.READY_TRIGGER_AFTER)
                        result+=readyCost(roster,b,TriggerKind.ATTACK_COMPLETED,attack.actorId(),null);
                    if(monsterRootAttack(attack)&&flow.windows().stream().noneMatch(window -> window.ownerFrameKey().equals(frame.frameKey())
                            && window.trigger().kind()==TriggerKind.MONSTER_ACTION_COMPLETED))
                        result+=readyCost(roster,b,TriggerKind.MONSTER_ACTION_COMPLETED,attack.actorId(),null);
                } else if(frame.kind()==FrameKind.CAST&&frame.stage()!=Stage.READY_TRIGGER_AFTER) {
                    CastAttempt cast=flow.casts().stream().filter(v->v.frameKey().equals(frame.frameKey())).findFirst().orElseThrow();result+=readyCost(roster,b,TriggerKind.CAST_COMPLETED,cast.actorId(),null);
                    if(cast.coneDirection()!=null&&cast.status()==CastStatus.PENDING)result++;
                    if(cast.status()==CastStatus.PENDING&&!spellAttackStarted(flow,cast.frameKey()))
                        result+=pendingFireBoltCost(roster,b,cast.actorId(),cast.spell(),cast.targets());
                } else if(frame.kind()==FrameKind.MOVEMENT) {
                    Movement move=flow.movements().stream().filter(v->v.movementKey().equals(frame.ownerKey())).findFirst().orElseThrow();
                    if (move.drag()!=null && flow.windows().stream().anyMatch(window -> window.status()!=WindowStatus.CONSUMED
                            && window.ownerFrameKey().equals(move.movementKey()) && moverEntry(window.trigger(),move)))
                        result+=readyCost(roster,b,TriggerKind.CREATURE_ENTER_CELL_AFTER,move.drag().targetId(),move.drag().path().get(move.cursor()-1));
                    boolean releasingDrag=move.drag()!=null && command.kind()==Kind.RELEASE_GRAPPLE
                            && move.drag().grappleKey().equals(command.meleeInput().grappleKey());
                    if (move.status()==MovementStatus.PENDING && !releasingDrag && dragStillActive(b,move))
                        result+=movementFrontier(roster,b,flow,frame.frameKey(),move.actorId(),move.path(),move.drag(),move.cursor());
                }
            }
            // The command itself is accounted by the service separately.
            result=Math.max(0,result-1);
        }
        if(command.kind()==Kind.MOVE)result+=movementFrontier(roster,b,null,null,command.actorId(),command.path(),dragPlan(b,command),0);
        else if(command.kind()==Kind.ATTACK||command.kind()==Kind.MONSTER_ATTACK) {
            if(targetAtAim(b,command.actorId(),command.targetId()))result+=windowCost(shieldCandidates(roster,b,command.targetId()));
            result+=readyCost(roster,b,TriggerKind.ATTACK_COMPLETED,command.actorId(),null);
            if(command.kind()==Kind.MONSTER_ATTACK)result+=readyCost(roster,b,TriggerKind.MONSTER_ACTION_COMPLETED,command.actorId(),null);
            else if (includeAttackChoices && prospectiveSneakAttack(roster,b,command.actorId(),command.itemId())) result++;
            if (includeAttackChoices && targetAtAim(b, command.actorId(), command.targetId())) {
                boolean canKnockOut = command.kind() == Kind.ATTACK
                        ? weaponCouldKnockOut(roster, b, command.actorId(), command.targetId(),
                                combat.weapon(roster.get(command.actorId()), command.itemId()))
                        : monsterCouldKnockOut(roster, b, command.targetId(),
                                Schema2MonsterRules.attack(roster, b, command.actorId(), command.monsterAttackInput().action(), false));
                if (canKnockOut) result++;
            }
        }
        else if(command.kind()==Kind.CAST||command.kind()==Kind.READY_SPELL) {
            result+=windowCost(counterCandidates(roster,b,command.actorId()))+readyCost(roster,b,TriggerKind.CAST_COMPLETED,command.actorId(),null);
            if (command.castInput()!=null) {
                if (command.castInput().coneDirection()!=null) result++;
                result+=pendingFireBoltCost(roster,b,command.actorId(),command.castInput().spell(),command.castInput().targets());
            }
        }
        else if(command.kind()==Kind.DECLARE_OPPORTUNITY_ATTACK) {
            Window w=window(flow,command.windowKey());result+=windowCost(shieldCandidates(roster,b,w.trigger().subjectId()))+readyCost(roster,b,TriggerKind.ATTACK_COMPLETED,command.actorId(),null);
            if (includeAttackChoices) {
                if (command.itemId() != null && prospectiveSneakAttack(roster,b,command.actorId(),command.itemId())) result++;
                UUID target = w.trigger().subjectId();
                boolean canKnockOut = command.monsterAttackInput() == null
                        ? weaponCouldKnockOut(roster, b, command.actorId(), target,
                                combat.meleeWeapon(roster.get(command.actorId()), command.itemId()))
                        : monsterCouldKnockOut(roster, b, target,
                                Schema2MonsterRules.attack(roster, b, command.actorId(), command.monsterAttackInput().action(), true));
                if (canKnockOut) result++;
            }
        } else if(command.kind()==Kind.DECLARE_SHIELD||command.kind()==Kind.DECLARE_COUNTERSPELL)result+=windowCost(counterCandidates(roster,b,command.actorId()))+readyCost(roster,b,TriggerKind.CAST_COMPLETED,command.actorId(),null);
        else if(command.kind()==Kind.RELEASE_READY) {
            ReadyPreparation r=ready(b,command.readyKey());if(r.input().responseKind()==ReadyResponseKind.MOVE)result+=movementFrontier(roster,b,null,null,r.actorId(),r.input().path(),null,0);
            if(r.input().responseKind()==ReadyResponseKind.ATTACK) {
                if(targetAtAim(b,r.actorId(),r.input().targetId()))result+=windowCost(shieldCandidates(roster,b,r.input().targetId()));
                result+=readyCost(roster,b,TriggerKind.ATTACK_COMPLETED,r.actorId(),null);
                if (includeAttackChoices) {
                    if (prospectiveSneakAttack(roster,b,r.actorId(),r.input().itemId())) result++;
                    if (weaponCouldKnockOut(roster, b, r.actorId(), r.input().targetId(),
                            combat.meleeWeapon(roster.get(r.actorId()), r.input().itemId()))) result++;
                }
            }
        }
        return result;
    }
    private boolean attackCouldKnockOut(Map<UUID, Context> roster, Battle battle, AttackAttempt attack) {
        if (!Schema2KnockoutRules.melee(attack)) return false;
        if (attack.monsterAttack() != null)
            return monsterCouldKnockOut(roster, battle, attack.targetId(), Schema2MonsterRules.attack(roster, battle,
                    attack.actorId(), attack.monsterAttack().action(), attack.opportunityAttack()));
        return weaponCouldKnockOut(roster, battle, attack.actorId(), attack.targetId(), retainedWeapon(roster, attack));
    }
    private static boolean weaponCouldKnockOut(Map<UUID, Context> roster, Battle battle, UUID source, UUID target,
            WeaponAttackDefinition weapon) {
        if (!Schema2KnockoutRules.possible(roster, battle, target, !weapon.ranged())) return false;
        Context attacker = roster.get(source);
        int sneak = Schema2SneakAttackRules.available(battle, attacker, weapon) ? 2 * Schema2SneakAttackRules.DAMAGE_DIE : 0;
        int raw = Math.max(0, 2 * weapon.diceCount() * weapon.diceSides() + weaponAbility(attacker.character(), weapon) + sneak);
        return Schema2KnockoutRules.dropsToZero(roster, battle, target,
                Schema2MonsterRules.effectiveDamage(roster, battle, target, weapon.damageType(), true, raw));
    }
    private static boolean monsterCouldKnockOut(Map<UUID, Context> roster, Battle battle, UUID target,
            MonsterAttackProfile profile) {
        if (!Schema2KnockoutRules.possible(roster, battle, target, !profile.ranged())) return false;
        int damage = 0;
        for (var part : profile.damage()) {
            int raw = Math.max(0, 2 * part.diceCount() * part.diceSides() + part.modifier());
            damage += Schema2MonsterRules.effectiveDamage(roster, battle, target, part.damageType(), true, raw);
        }
        return Schema2KnockoutRules.dropsToZero(roster, battle, target, damage);
    }
    private static int weaponAbility(State attacker, WeaponAttackDefinition profile) {
        int strength = mod(attacker, "ability.strength"), dexterity = mod(attacker, "ability.dexterity");
        return switch (profile.abilityPolicy()) {
            case STRENGTH -> strength;
            case FINESSE -> Math.max(strength, dexterity);
            case DEXTERITY -> dexterity;
        };
    }
    private boolean prospectiveSneakAttack(Map<UUID, Context> roster, Battle battle, UUID actor, UUID item) {
        Context source = roster.get(actor);
        return Schema2SneakAttackRules.available(battle, source, combat.weapon(source, item));
    }
    private int pendingFireBoltCost(Map<UUID,Context> roster, Battle battle, UUID caster, RuleIdentity spell,
            List<UUID> targets) {
        if (!isAlgorithm(roster,caster,spell,FIRE_BOLT_ALGORITHM)) return 0;
        return windowCost(shieldCandidates(roster,battle,targets.getFirst()))
                + readyCost(roster,battle,TriggerKind.ATTACK_COMPLETED,caster,null);
    }
    private int readyCost(Map<UUID,Context> roster,Battle b,TriggerKind kind,UUID subject,Position position) {
        TriggerFact t=new TriggerFact(key(subject,"frontier-trigger"),kind,subject,subject,null,position,0);
        // An earlier Ready release can heal an unconscious reactor before this trigger opens.
        return windowCost((int)b.readyPreparations().stream()
                .filter(r -> r.status() == ReadyStatus.ARMED && actor(b,r.actorId()).reactionAvailable()
                        && !roster.get(r.actorId()).character().health().dead() && matches(r.input().trigger(),t))
                .map(ReadyPreparation::actorId).distinct().count());
    }
    private int shieldCandidates(Map<UUID,Context> roster,Battle b,UUID target) {if(!roster.containsKey(target))return 0;if(!actor(b,target).reactionAvailable()||roster.get(target).character().hitPoints()==0)return 0;return spells.reactionOptions(roster,b,target,ReactionKind.SHIELD,null).isEmpty()?0:1;}
    private int counterCandidates(Map<UUID,Context> roster,Battle b,UUID caster) {
        int count=0;for(var entry:roster.entrySet()) {
            UUID id=entry.getKey();State state=entry.getValue().character();if(id.equals(caster)||!actor(b,id).reactionAvailable()||state.hitPoints()==0||state.spellbook()==null||actor(b,id).position().distanceFeet(actor(b,caster).position())>60)continue;
            boolean available=entry.getValue().material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).anyMatch(s->s.enabled()&&Schema2SpellRules.COUNTERSPELL.equals(s.definition().algorithm())&&state.spellbook().prepared().contains(s.identity()));
            if(available&&state.resources().stream().anyMatch(r->r.current()>0&&entry.getValue().material().projection().rules().stream().filter(FinalWizardSpellcasting.class::isInstance).map(FinalWizardSpellcasting.class::cast).anyMatch(p->p.enabled()&&p.definition().rank3SlotResource().equals(r.identity()))))count++;
        }return count;
    }
    private int movementFrontier(Map<UUID,Context> roster,Battle b,Flow flow,UUID owner,UUID subject,List<Position> path,DragPlan drag,int initialCursor) {
        Battle projected=b;int result=0;
        for(int index=initialCursor;index<path.size();index++) {
            Position next=path.get(index);
            TriggerFact leave=new TriggerFact(key(subject,"frontier-leave-"+index),TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE,subject,subject,drag==null?null:drag.targetId(),next,index);
            int ordinal=index;boolean already=flow!=null&&flow.windows().stream().anyMatch(w->w.ownerFrameKey().equals(owner)&&w.trigger().kind()==TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE&&w.trigger().ordinal()==ordinal);
            // Earlier reactions can change what each reactor sees before reaching this boundary.
            if(!already)result+=windowCost(candidates(roster,projected,null,leave,null,false).size());
            projected=moveActors(projected,subject,next,drag,index,0);
            result+=readyCost(roster,projected,TriggerKind.CREATURE_ENTER_CELL_AFTER,subject,next);
            if(drag!=null)result+=readyCost(roster,projected,TriggerKind.CREATURE_ENTER_CELL_AFTER,drag.targetId(),drag.path().get(index));
        }return result;
    }
    private static Battle moveActors(Battle battle, UUID mover, Position destination, DragPlan drag, int segment, int cost) {
        List<Combatant> actors = battle.combatants().stream().map(a -> {
            if (a.characterId().equals(mover)) return movedActor(a, destination, cost);
            if (drag != null && a.characterId().equals(drag.targetId())) return movedActor(a, drag.path().get(segment), 0);
            return a;
        }).toList();
        return rebuild(battle,actors,battle.flows(),battle.readyPreparations(),battle.triggerFacts(),battle.shields(),battle.concentrationHolders(),battle.version());
    }
    private static Combatant movedActor(Combatant a, Position destination, int cost) {
        return a.withMovement(destination,a.movementSpentHalfFeet()+cost,a.prone());
    }
    private static boolean dragStillActive(Battle battle, Movement move) {
        if (move.drag() == null) return true;
        return Schema2MeleeControlRules.activeGrapple(battle, move.actorId(), move.drag().grappleKey()) != null;
    }
    private static boolean moverEntry(TriggerFact trigger, Movement move) {
        return trigger.kind()==TriggerKind.CREATURE_ENTER_CELL_AFTER && trigger.subjectId().equals(move.actorId())
                && trigger.ordinal()==move.cursor()-1;
    }
    private static boolean monsterRootAttack(AttackAttempt attack) {
        return attack.monsterAttack()!=null&&!attack.opportunityAttack();
    }
    private static int windowCost(int candidates) {return candidates==0?0:candidates+1;}
    Resolution execute(UUID operation,Map<UUID,Context> roster,Battle b,Command c,Roller roller) {
        Work w=new Work(operation,roster,b,roller);
        if(continuation(c.kind()))w.decide(c);
        else if(c.kind()==Kind.READY_ATTACK||c.kind()==Kind.READY_MOVE||c.kind()==Kind.READY_SPELL)w.prepareReady(c);
        else if (c.kind() == Kind.ATTACK) {
            Combatant actor = actor(b, c.actorId());
            if (!actor.hasOpenAttackSequence())
                w.actor(Schema2CombatRules.beginAttackSequence(operation, actor, roster.get(c.actorId())));
            w.beginAttack(c.actorId(), c.targetId(), c.itemId(), null, Invocation.ROOT, false, false);
        }
        else if(c.kind()==Kind.MONSTER_ATTACK) {
            w.spendAction(c.actorId());
            w.beginMonsterAttack(c.actorId(),c.targetId(),c.monsterAttackInput().action(),null,Invocation.ROOT);
        }
        else if(c.kind()==Kind.MOVE)w.beginMovement(c.actorId(),c.path(),null,Invocation.ROOT,false,dragPlan(b,c));
        else w.beginCast(c.actorId(),c.castInput(),null,Invocation.ROOT,null);
        Battle after=w.snapshot();after=rebuild(after,after.combatants(),after.flows(),after.readyPreparations(),after.triggerFacts(),after.shields(),after.concentrationHolders(),b.version()+1);
        w.facts.add(new CombatFact(c.kind().name(),c.actorId(),b.combatId(),null));
        return new Resolution(after,w.changes,List.of(),w.facts,w.ammunitionUses);
    }
    private final class Work {
        final UUID operation;final Map<UUID,Context> roster;Battle b;Flow f;final Roller dice;
        final List<HealthChange> changes=new ArrayList<>();final List<CombatFact> facts=new ArrayList<>();
        final List<AmmunitionUse> ammunitionUses = new ArrayList<>();
        final List<Frame> frames=new ArrayList<>();final List<Window> windows=new ArrayList<>();final List<Movement> moves=new ArrayList<>();final List<AttackAttempt> attacks=new ArrayList<>();final List<CastAttempt> casts=new ArrayList<>();final List<SavingThrowAttempt> saves=new ArrayList<>();final List<ReadyRelease> releases=new ArrayList<>();final List<AbilityCheckAttempt> checks=new ArrayList<>();
        UUID flowKey,root,leaf;FlowStatus flowStatus;int serial,boundarySerial;
        Work(UUID operation,Map<UUID,Context> contexts,Battle before,Roller dice) {
            this.operation=operation;this.roster=Schema2SceneRoster.mutableCopy(contexts);this.b=before;this.dice=dice;f=before.activeFlow();
            if(f!=null) {flowKey=f.flowKey();root=f.rootFrameKey();leaf=f.leafFrameKey();flowStatus=f.status();frames.addAll(f.frames());windows.addAll(f.windows());moves.addAll(f.movements());attacks.addAll(f.attacks());casts.addAll(f.casts());saves.addAll(f.savingThrows());releases.addAll(f.readyReleases());checks.addAll(f.abilityChecks());}
        }
        UUID next(String role) {return key(operation,role+"-"+serial++);}
        Frame get(UUID id) {return frames.stream().filter(v->v.frameKey().equals(id)).findFirst().orElseThrow(()->invalid("ACTION_FLOW_TARGET_MISMATCH"));}
        void set(Frame frame) {for(int i=0;i<frames.size();i++)if(frames.get(i).frameKey().equals(frame.frameKey())) {frames.set(i,frame);return;}frames.add(frame);}
        void stage(UUID id,FrameStatus status,Stage stage,UUID window,UUID opportunity) {Frame old=get(id);set(new Frame(id,old.parentFrameKey(),old.kind(),old.ownerKey(),old.invocation(),status,stage,window,opportunity));}
        Flow flow() {return new Flow(flowKey,root,leaf,flowStatus,frames,windows,moves,attacks,casts,saves,releases,checks);}
        Battle snapshot() {
            if(flowKey==null)return b;Flow updated=flow();List<Flow> all=new ArrayList<>(b.flows());int i=0;while(i<all.size()&&!all.get(i).flowKey().equals(flowKey))i++;
            if(i==all.size())all.add(updated);else all.set(i,updated);
            b=rebuild(b,b.combatants(),all,b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),b.version());return b;
        }
        void actor(Combatant value) {
            Battle before = b;
            boolean moved = !Schema2ActionFlowRules.actor(b,value.characterId()).position().equals(value.position());
            b=rebuild(b,b.combatants().stream().map(a->a.characterId().equals(value.characterId())?value:a).toList(),
                    b.flows(),b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),b.version());
            if(moved) {
                b=Schema2ObservationRules.refresh(before,b);
                reconcileBoundary();
            }
        }
        void reconcileBoundary() {
            b=Schema2MeleeControlRules.reconcile(snapshot(),roster,List.of(),operation,facts);
            var result=Schema2OngoingEffectRules.reconcile(b,operation,++boundarySerial);
            b=Schema2OngoingEffectRules.withCauses(b,result.causes());facts.addAll(result.facts());
        }
        void change(HealthChange value) {
            changes.add(value);
            Context old = roster.get(value.characterId());
            roster.put(value.characterId(), old.after(value.after(), value.timeAdvance() ? value.seconds() : 0));
            if (value.before().hitPoints() > 0 && value.after().hitPoints() == 0)
                interruptMovement(value.characterId());
            b=Schema2MeleeControlRules.reconcile(b,roster,List.of(value),operation,facts);
        }
        void interruptMovement(UUID subject) {
            // Keep the interruption while the reaction stack unwinds, even if a later reaction heals the mover.
            moves.replaceAll(move -> move.status() == MovementStatus.PENDING && move.actorId().equals(subject)
                    ? move.stopped(MOVEMENT_INTERRUPTED) : move);
        }
        void ready(ReadyPreparation value) {List<ReadyPreparation> all=new ArrayList<>(b.readyPreparations());int i=0;while(i<all.size()&&!all.get(i).readyKey().equals(value.readyKey()))i++;if(i==all.size())all.add(value);else all.set(i,value);b=rebuild(b,b.combatants(),b.flows(),all,b.triggerFacts(),b.shields(),b.concentrationHolders(),b.version());}
        void holder(ConcentrationHolder value) {List<ConcentrationHolder> all=new ArrayList<>(b.concentrationHolders().stream().filter(h->!h.actorId().equals(value.actorId())).toList());all.add(value);b=rebuild(b,b.combatants(),b.flows(),b.readyPreparations(),b.triggerFacts(),b.shields(),all,b.version());}
        void endConcentration(UUID subject,String reason) {b=Schema2SpellRules.end(snapshot(),subject,reason,facts);}
        UUID addFrame(FrameKind kind,UUID owner,UUID parent,Invocation invocation,Stage stage) {
            UUID id=owner; if(flowKey==null) {flowKey=next("flow");root=id;flowStatus=FlowStatus.ACTIVE;}
            Frame frame=new Frame(id,parent,kind,owner,invocation,FrameStatus.RUNNABLE,stage,null,null);frames.add(frame);leaf=id;
            if(parent!=null) {
                Frame prior=get(parent);
                if(prior.kind()==FrameKind.REACTION_SELECTION) {Frame ownerFrame=get(prior.parentFrameKey());stage(ownerFrame.frameKey(),FrameStatus.WAITING_CHILD,ownerFrame.stage(),ownerFrame.windowKey(),ownerFrame.opportunityKey());}
                else stage(parent,FrameStatus.WAITING_CHILD,prior.stage(),prior.windowKey(),prior.opportunityKey());
            }return id;
        }
        void spendReaction(UUID subject) {actor(Schema2ActionFlowRules.actor(b,subject).spendReaction());}
        void spendAction(UUID subject) {actor(Schema2ActionFlowRules.actor(b,subject).spendAction());}
        void beginAttack(UUID subject,UUID target,UUID item,UUID parent,Invocation invocation,boolean oa,boolean readied) {
            Context source=roster.get(subject);
            WeaponAttackDefinition profile = oa || readied ? combat.meleeWeapon(source, item) : combat.weapon(source, item);
            int ability = weaponAbility(source.character(), profile);
            EquipmentItem instance=source.character().equipment().stream().filter(i->i.itemId().equals(item)).findFirst().orElseThrow();
            RuleIdentity proficiency=source.material().projection().rules().stream().filter(FinalItem.class::isInstance).map(FinalItem.class::cast).filter(v->v.enabled()&&v.identity().equals(instance.item())).findFirst().orElseThrow().definition().proficiency();
            int pb=source.character().proficiencies().stream().anyMatch(v->v.target().equals(proficiency))?source.character().proficiencyBonus():0;
            Combatant attacker = Schema2ActionFlowRules.actor(b, subject);
            var aim = attackAim(b, attacker, Schema2ActionFlowRules.actor(b, target));
            AttackSequence sequence=oa||readied?null:attacker.sequence();
            var ranged = profile.ranged() ? rangedEvidence(attacker, aim.position(), profile.normalRangeFeet(), profile.longRangeFeet(),
                    Schema2CombatRules.ammunition(source, profile).itemId()) : null;
            rollAttack(subject,target,item,sequence,parent,invocation,oa,ability,pb,
                    equipment.derive(source.material(),source.character()).physicalCheckDisadvantage(),null,ranged,aim,null);
        }
        void beginMonsterAttack(UUID subject, UUID target, EntryIdentity action, UUID parent, Invocation invocation) {
            boolean opportunity = invocation == Invocation.REACTION;
            var profile = Schema2MonsterRules.attack(roster,b,subject,action,opportunity);
            Combatant attacker = Schema2ActionFlowRules.actor(b, subject);
            var aim = attackAim(b, attacker, Schema2ActionFlowRules.actor(b, target));
            var allies = aim.targetAtPosition() ? Schema2MonsterRules.packTacticsAllies(roster,b,subject,target) : List.<UUID>of();
            var evidence = new MonsterAttackEvidence(action,profile.hitBonus(),profile.reachFeet(),allies,List.of(),null);
            var ranged = profile.ranged()
                    ? rangedEvidence(attacker, aim.position(), profile.normalRangeFeet(), profile.longRangeFeet(), null) : null;
            rollAttack(subject,target,null,null,parent,invocation,opportunity,0,0,false,evidence,ranged,aim,null);
        }
        private RangedAttackEvidence rangedEvidence(Combatant source, Position aim, int normalRange, int longRange, UUID ammunition) {
            boolean closeEnemy = b.combatParticipants().stream().anyMatch(enemy -> enemy.side() != source.side()
                    && source.position().distanceFeet(enemy.position()) <= 5
                    && Schema2MonsterRules.living(roster, b, enemy.characterId())
                    && Schema2ObservationRules.visible(b, enemy.characterId(), source.characterId()));
            return new RangedAttackEvidence(source.position().distanceFeet(aim), normalRange, longRange,
                    closeEnemy, ammunition);
        }
        private void spendAmmunition(UUID subject, UUID attackFrame, UUID ammunition) {
            Context source = roster.get(subject);
            State before = source.character();
            State after = Schema2CombatEquipmentFacts.spendAmmunition(before, ammunition);
            ammunitionUses.add(new AmmunitionUse(subject, before, after, attackFrame, ammunition));
            roster.put(subject, source.after(after, 0));
        }
        private void spendAttackOrdinal(UUID subject) {
            Combatant attacker = Schema2ActionFlowRules.actor(b, subject);
            AttackSequence sequence = attacker.sequence();
            int performed = sequence.performed() + 1;
            actor(attacker.withSequence(new AttackSequence(sequence.sequenceKey(), sequence.limit(), performed,
                    sequence.forfeited(), performed + sequence.forfeited() == sequence.limit())));
        }
        void rollAttack(UUID subject, UUID target, UUID item, AttackSequence sequence, UUID parent, Invocation invocation,
                boolean oa, int ability, int proficiency, boolean equipmentDisadvantage, MonsterAttackEvidence monster,
                RangedAttackEvidence ranged, AttackAim aim, SpellAttackEvidence spellAttack) {
            UUID id=next("attack");addFrame(FrameKind.ATTACK,id,parent,invocation,Stage.ATTACK_HIT_BEFORE_DAMAGE);
            if (ranged != null && ranged.ammunitionItemId() != null) {
                spendAmmunition(subject, id, ranged.ammunitionItemId());
                spendAttackOrdinal(subject);
            }
            Combatant a=Schema2ActionFlowRules.actor(b,subject),t=Schema2ActionFlowRules.actor(b,target);
            int distance=a.position().distanceFeet(aim.position());
            boolean targetDown=aim.targetAtPosition()&&targetHp(target)==0;
            boolean advantage=aim.targetAtPosition()&&(!aim.targetSeesAttacker()||targetDown||t.prone()&&distance<=5
                    ||monster!=null&&!monster.packTacticsAllies().isEmpty());
            boolean rangedDisadvantage = ranged != null && (ranged.closeEnemy() || Schema2CombatRules.rangedDistance(
                    ranged.distanceFeet(), ranged.normalRangeFeet(), ranged.longRangeFeet()) == Schema2CombatRules.RangedDistance.LONG);
            boolean dodging=aim.targetSeesAttacker()&&t.dodging()&&!targetDown&&combat.speed(roster,b,target)>0;
            boolean disadvantage=!aim.attackerSeesTarget()||equipmentDisadvantage||dodging
                    ||aim.targetAtPosition()&&t.prone()&&distance>5||a.prone()||rangedDisadvantage;
            int criticalThreshold=criticalMinimum(subject,monster,spellAttack);
            int first=dice.draw("ATTACK_D20",subject,20);Integer second=advantage!=disadvantage?dice.draw("ATTACK_D20_SECOND",subject,20):null;int selected=second==null?first:advantage?Math.max(first,second):Math.min(first,second);
            OngoingEffect blessing=monster==null?Schema2SpellRules.blessing(snapshot(),subject):null;
            Integer d4=blessing==null?null:dice.draw("BLESS_ATTACK",subject,4);
            int ac=Math.max(1,(aim.targetAtPosition()?armor(target):0)+aim.cover().armorClassBonus());
            boolean criticalRoll=selected>=criticalThreshold;
            boolean hit=aim.targetAtPosition()&&attackHits(selected,criticalRoll,attackBonus(ability,proficiency,d4,monster),ac);
            boolean critical=hit&&(criticalRoll||targetDown&&distance<=5);
            attacks.add(new AttackAttempt(id,subject,target,item,sequence==null?null:sequence.sequenceKey(),sequence==null?0:sequence.performed(),
                    oa,first,second,selected,ability,proficiency,ac,advantage,disadvantage,critical,hit,List.of(),0,
                    blessing==null?null:blessing.effectKey(),d4,hit?AttackStatus.HIT_PENDING_DAMAGE:AttackStatus.RESOLVED,hit,ac,monster,ranged,
                    aim.attackerSeesTarget(),aim.targetSeesAttacker(),aim.cover(),aim.position(),aim.targetAtPosition(),spellAttack));
            b=Schema2ObservationRules.revealAttack(b,subject);
            if(hit&&open(id,TriggerKind.ATTACK_HIT_BEFORE_DAMAGE,subject,target,null,0,0))return;settleAttack(id);
        }
        private int criticalMinimum(UUID subject, MonsterAttackEvidence monster, SpellAttackEvidence spell) {
            if (monster != null || spell != null) return 20;
            Context source=roster.get(subject);
            return Schema2FeatureSupport.weaponCriticalMinimum(source.material(),source.character());
        }
        private static int attackBonus(int ability, int proficiency, Integer blessing, MonsterAttackEvidence monster) {
            return monster == null ? ability + proficiency + (blessing == null ? 0 : blessing) : monster.hitBonus();
        }
        int targetHp(UUID subject) {return roster.containsKey(subject)?Math.toIntExact(roster.get(subject).character().hitPoints()):Schema2MonsterRules.instance(b,subject).hitPoints();}
        int armor(UUID subject) {Context c=roster.get(subject);int ac=c==null?Schema2MonsterRules.definition(roster,Schema2MonsterRules.instance(b,subject).monster()).statBlock().armorClass():equipment.derive(c.material(),c.character()).armorClass();if(b.shields().stream().anyMatch(e->e.actorId().equals(subject)&&e.status()==EffectStatus.ACTIVE&&!Schema2OngoingEffectRules.isSuppressed(b,e.effectKey(),subject)))ac+=5;return ac;}
        AttackAttempt attack(UUID id) {return attacks.stream().filter(a->a.frameKey().equals(id)).findFirst().orElseThrow();}
        void attack(AttackAttempt value) {for(int i=0;i<attacks.size();i++)if(attacks.get(i).frameKey().equals(value.frameKey()))attacks.set(i,value);}
        private static boolean attackHits(int selected, boolean criticalRoll, int bonus, int armorClass) {
            return criticalRoll || selected != 1 && selected + bonus >= armorClass;
        }
        void settleAttack(UUID id) {
            AttackAttempt a=attack(id);
            int ac=a.targetAtAimedPosition()?armor(a.targetId())+a.targetCover().armorClassBonus():a.armorClass();
            MonsterAttackEvidence monster=a.monsterAttack();
            SpellAttackEvidence spellAttack=a.spellAttack();
            boolean criticalRoll=a.selectedD20()>=criticalMinimum(a.actorId(),monster,spellAttack);
            boolean hit=a.initialHit()&&attackHits(a.selectedD20(),criticalRoll,attackBonus(a.abilityModifier(),a.proficiencyBonus(),a.blessingD4(),monster),ac);
            int distance=a.rangedAttack()==null
                    ? Schema2ActionFlowRules.actor(b,a.actorId()).position().distanceFeet(Schema2ActionFlowRules.actor(b,a.targetId()).position())
                    : a.rangedAttack().distanceFeet();
            boolean critical=hit&&(criticalRoll||targetHp(a.targetId())==0&&distance<=5);
            WeaponAttackDefinition weapon = hit && a.itemId() != null ? retainedWeapon(roster,a) : null;
            SneakAttackEvidence sneakAttack = weapon == null ? null : sneakAttackOffer(roster,b,a,weapon);
            if (sneakAttack != null) {
                attack(a.withOutcome(ac,true,critical,List.of(),0,AttackStatus.HIT_PENDING_DAMAGE,monster,spellAttack,sneakAttack));
                stage(id,FrameStatus.WAITING_CHOICE,Stage.SNEAK_ATTACK_CHOICE,null,null);
                leaf=id;
                return;
            }
            finishAttackDamage(a,ac,hit,critical,weapon,false);
        }
        private void finishAttackDamage(AttackAttempt a,int ac,boolean hit,boolean critical,
                WeaponAttackDefinition weapon,boolean useSneakAttack) {
            UUID id = a.frameKey();
            MonsterAttackEvidence monster = a.monsterAttack();
            SpellAttackEvidence spellAttack = a.spellAttack();
            SneakAttackEvidence sneakAttack = a.sneakAttack();
            List<Integer> damage = new ArrayList<>();
            List<AttackDamageComponent> components = List.of();
            MonsterOnHitSave onHit = null;
            int amount = 0;
            if(hit) {
                if (spellAttack != null) {
                    var cast=cast(spellAttack.castFrameKey());
                    var source=Schema2SpellRules.knownCantrip(roster.get(a.actorId()),cast.castingRule(),cast.spell(),
                            "ACTION_FLOW_FROZEN_DATA_INVALID");
                    if (targetDead(roster,b,a.targetId())) {
                        spellAttack=new SpellAttackEvidence(cast.frameKey(),null,false,true);
                    } else {
                        var damageResult=cantripDamage(a.actorId(),a.targetId(),source.spell(),critical,"FIRE_BOLT_DAMAGE");
                        spellAttack=new SpellAttackEvidence(cast.frameKey(),damageResult,false,false);
                        amount=damageResult.effectiveDamage();
                    }
                } else if (monster == null) {
                    for(int i=0;i<weapon.diceCount()*(critical?2:1);i++)damage.add(dice.draw("DAMAGE",a.actorId(),weapon.diceSides()));
                    int raw = damage.stream().mapToInt(Integer::intValue).sum() + a.abilityModifier();
                    if (sneakAttack != null) {
                        List<Integer> extra = new ArrayList<>();
                        if (useSneakAttack) for (int i = 0; i < (critical ? 2 : 1); i++)
                            extra.add(dice.draw(Schema2SneakAttackRules.DAMAGE_ROLL,a.actorId(),Schema2SneakAttackRules.DAMAGE_DIE));
                        raw += extra.stream().mapToInt(Integer::intValue).sum();
                        sneakAttack = new SneakAttackEvidence(useSneakAttack ? SneakAttackStatus.USED : SneakAttackStatus.DECLINED,
                                sneakAttack.turnNumber(),sneakAttack.nearbyEnemyId(),extra);
                    }
                    amount=Math.max(0,raw);
                    amount=Schema2MonsterRules.effectiveDamage(roster,b,a.targetId(),weapon.damageType(),true,amount);
                } else {
                    var profile = Schema2MonsterRules.attack(roster, b, a.actorId(), monster.action(), a.opportunityAttack());
                    components = monsterDamage(a, profile, critical);
                    amount = components.stream().mapToInt(AttackDamageComponent::effectiveDamage).sum();
                    onHit = profile.onHit();
                }
            }
            if (monster != null)
                monster = new MonsterAttackEvidence(monster.action(), monster.hitBonus(), monster.reachFeet(),
                        monster.packTacticsAllies(), components, null);
            var rolled = a.withOutcome(ac, hit, critical, damage, amount, AttackStatus.RESOLVED, monster, spellAttack, sneakAttack);
            if (Schema2KnockoutRules.offer(roster, b, rolled)) {
                attack(rolled.withOutcome(ac, hit, critical, damage, amount, AttackStatus.DAMAGE_PENDING_OUTCOME,
                        monster, spellAttack, sneakAttack, new KnockoutEvidence(KnockoutDisposition.PENDING, null)));
                stage(id, FrameStatus.WAITING_CHOICE, Stage.KNOCKOUT_CHOICE, null, null);
                leaf = id;
            } else completeAttack(rolled, onHit);
        }
        private void completeAttack(AttackAttempt attack, MonsterOnHitSave onHit) {
            UUID id = attack.frameKey();
            Integer recoveryD4 = attack.knockout() == null ? null : attack.knockout().recoveryD4();
            if (attack.damageAmount() > 0)
                applyDamage(id, attack.targetId(), attack.damageAmount(), attack.critical(), recoveryD4);
            if (onHit != null) {
                var monster = attack.monsterAttack();
                var result = resolveMonsterOnHit(attack.targetId(), onHit);
                monster = new MonsterAttackEvidence(monster.action(), monster.hitBonus(), monster.reachFeet(),
                        monster.packTacticsAllies(), monster.damageComponents(), result);
                attack = attack.withOutcome(attack.finalArmorClass(), attack.hit(), attack.critical(), attack.damageDice(),
                        attack.damageAmount(), AttackStatus.RESOLVED, monster, attack.spellAttack(), attack.sneakAttack());
            }
            attack(attack);
            if (attack.sequenceKey() != null && attack.rangedAttack() == null) spendAttackOrdinal(attack.actorId());
            afterAttack(id, null);
        }
        private AttackDamageComponent cantripDamage(UUID actor, UUID target, SpellDefinition spell, boolean critical,
                String purpose) {
            var profile = spell.cantripProfile();
            int count = profile.diceCount(roster.get(actor).character().level());
            var damage = new ArrayList<Integer>();
            for (int i = 0; i < count * (critical ? 2 : 1); i++)
                damage.add(dice.draw(purpose, actor, profile.damageDiceSides()));
            int raw = damage.stream().mapToInt(Integer::intValue).sum();
            var defenses = Schema2MonsterRules.damageDefenses(roster,b,target,profile.damageType(),false);
            return new AttackDamageComponent(profile.damageType(),count,profile.damageDiceSides(),0,damage,raw,
                    Schema2SaveDamageRules.damage(raw,false,defenses),defenses);
        }

        private void applyDamage(UUID frame, UUID target, int amount, boolean critical, Integer recoveryD4) {
            Context destination = roster.get(target);
            if (destination == null) {
                if (recoveryD4 == null) b = Schema2MonsterRules.damage(b, target, amount, facts);
                else {
                    long now = Schema2SceneRoster.second(roster);
                    b = Schema2MonsterRules.knockOut(b, target,
                            now + (long) recoveryD4 * Schema2KnockoutRules.RECOVERY_SECONDS_PER_HOUR, facts);
                }
                if (targetHp(target)==0) interruptMovement(target);
            } else {
                var result = recoveryD4 == null ? health.applyDamage(destination.material(), destination.character(), amount, critical)
                        : health.applyKnockout(destination.material(), destination.character(), amount, critical, recoveryD4);
                State after=result.state().hitPoints()==0 ? Schema2CombatEquipmentFacts.drop(result.state(),b.combatId(),
                        Schema2ActionFlowRules.actor(b,target).position()) : result.state();
                change(new HealthChange(target,destination.character(),after,frame,amount,critical,
                        new HealthResult(List.of(),null,recoveryD4,amount,result.appliedAmount()),false));
                afterDamage(frame,target,amount);
            }
            if(targetHp(target)==0) actor(Schema2ActionFlowRules.actor(b,target).incapacitated());
        }
        private MonsterAttackOnHitEvidence resolveMonsterOnHit(UUID target, MonsterOnHitSave onHit) {
            Combatant defender = Schema2ActionFlowRules.actor(b, target);
            Context context = roster.get(target);
            boolean dead = context == null ? Schema2MonsterRules.instance(b, target).dead() : context.character().health().dead();
            RuleIdentity immunity = Schema2MonsterRules.proneImmunitySource(roster, b, target);
            BatchCheck savingThrow = null;
            Integer selectedD20 = null;
            if (!dead) {
                var basis = Schema2SavingThrowRules.prepare(roster, snapshot(), creatureRef(roster, target), onHit.abilityKey());
                savingThrow = Schema2SavingThrowRules.resolve(basis, 0, MONSTER_HIT_STR, target, onHit.dc(), dice);
                selectedD20 = Schema2SavingThrowRules.selectedD20(savingThrow);
            }
            var outcome = MonsterAttackOnHitEvidence.resolveOutcome(savingThrow, defender.prone(), immunity);
            if (outcome == OnHitOutcome.PRONE_APPLIED) actor(defender.withProne(true));
            return new MonsterAttackOnHitEvidence(onHit.dc(), savingThrow, selectedD20, defender.prone(), immunity, outcome);
        }
        private List<AttackDamageComponent> monsterDamage(AttackAttempt attack, MonsterAttackProfile profile, boolean critical) {
            List<AttackDamageComponent> components = new ArrayList<>();
            for (MonsterAttackDamage spec : profile.damage()) {
                List<Integer> rolls = new ArrayList<>();
                for (int i=0;i<spec.diceCount()*(critical?2:1);i++)
                    rolls.add(dice.draw("MONSTER_ATTACK_DAMAGE_"+spec.damageType().name(),attack.actorId(),spec.diceSides()));
                int raw = Math.max(0,rolls.stream().mapToInt(Integer::intValue).sum()+spec.modifier());
                var defenses = Schema2MonsterRules.damageDefenses(roster,b,attack.targetId(),spec.damageType(),true);
                int effective = Schema2SaveDamageRules.damage(raw,false,defenses);
                components.add(new AttackDamageComponent(spec.damageType(),spec.diceCount(),spec.diceSides(),spec.modifier(),
                        rolls,raw,effective,defenses));
            }
            return components;
        }
        void afterAttack(UUID id, TriggerKind returned) {
            AttackAttempt attack = attack(id);
            if (returned == null && open(id,TriggerKind.ATTACK_COMPLETED,attack.actorId(),attack.targetId(),null,0,0)) return;
            if (returned != TriggerKind.MONSTER_ACTION_COMPLETED && monsterRootAttack(attack)
                    && open(id,TriggerKind.MONSTER_ACTION_COMPLETED,attack.actorId(),attack.targetId(),null,0,0)) return;
            finish(id,Stage.ATTACK_RESOLVED);
        }
        void afterDamage(UUID frame,UUID subject,int amount) {
            if(b.concentrationHolders().stream().noneMatch(h->h.actorId().equals(subject)))return;State state=roster.get(subject).character();
            if(state.hitPoints()==0||state.health().dead()) {endConcentration(subject,"INCAPACITATED");return;}
            int dc=Math.max(10,amount/2),ability=mod(state,"ability.constitution"),d20=dice.draw("CONCENTRATION_D20",subject,20);OngoingEffect blessing=Schema2SpellRules.blessing(snapshot(),subject);Integer d4=blessing==null?null:dice.draw("BLESS_CONCENTRATION",subject,4);int pb=Schema2SavingThrowRules.proficiency(roster.get(subject),"ability.constitution"),total=d20+ability+pb+(d4==null?0:d4);
            saves.add(new SavingThrowAttempt(frame,subject,"CONCENTRATION","ability.constitution",d20,ability,pb,blessing==null?null:blessing.effectKey(),d4,dc,total,total>=dc));if(total<dc)endConcentration(subject,"CONCENTRATION_SAVE_FAILED");
        }
        void beginMovement(UUID subject,List<Position> path,UUID parent,Invocation invocation,boolean readied,DragPlan drag) {
            UUID id=next("movement");
            addFrame(FrameKind.MOVEMENT,id,parent,invocation,Stage.MOVEMENT_CONTINUE);
            Combatant mover=Schema2ActionFlowRules.actor(b,subject);
            if (drag!=null) {
                int allowance=turnMovementRemaining(roster,mover,combat.speed(roster,b,subject),drag);
                drag=new DragPlan(drag.grappleKey(),drag.targetId(),drag.origin(),drag.path(),allowance);
            }
            moves.add(new Movement(id,subject,mover.position(),path,0,0,
                    MovementStatus.PENDING,null,readied,readied?combat.speed(roster,b,subject):0,drag,0));
            driveMovement(id);
        }
        Movement move(UUID id) {return moves.stream().filter(m->m.movementKey().equals(id)).findFirst().orElseThrow();}
        void move(Movement value) {for(int i=0;i<moves.size();i++)if(moves.get(i).movementKey().equals(value.movementKey()))moves.set(i,value);}
        void driveMovement(UUID id) {
            Movement m=move(id);
            if (m.status() == MovementStatus.STOPPED) { stopMovement(id, m.stopReason()); return; }
            if (m.drag()!=null && m.cursor() == m.path().size()) { completeMovement(m); return; }
            Combatant actor=Schema2ActionFlowRules.actor(b,m.actorId());
            if (!Schema2MonsterRules.living(roster,b,m.actorId())) { stopMovement(id, MOVEMENT_INTERRUPTED); return; }
            if (!dragStillActive(b,m)) { stopMovement(id, DRAG_ENDED); return; }
            if (!actor.position().equals(checkpoint(m.origin(),m.path(),m.cursor()))
                    || m.drag()!=null && !Schema2ActionFlowRules.actor(b,m.drag().targetId()).position()
                            .equals(checkpoint(m.drag().origin(),m.drag().path(),m.cursor()))) {
                stopMovement(id,"POSITION_CHANGED");return;
            }
            if (m.drag()!=null && (!pathAvailable(b,m.actorId(),m.path(),m.drag(),m.cursor(),null)
                    || movementCost(actor,5*(m.path().size()-m.cursor())) > movementRemaining(m,actor))) {
                stopMovement(id,"SUFFIX_UNAVAILABLE");return;
            }
            while(m.cursor()<m.path().size()) {
                actor=Schema2ActionFlowRules.actor(b,m.actorId());Position next=m.path().get(m.cursor());
                int allowance = movementRemaining(m,actor);
                int stepCost = movementCost(actor, 5);
                UUID movingActor=m.actorId();
                if(allowance<stepCost || m.drag()==null && (actor.position().distanceFeet(next)!=5
                        || b.combatants().stream().anyMatch(v->!v.characterId().equals(movingActor)&&v.position().equals(next)))) {
                    stopMovement(id,"SUFFIX_UNAVAILABLE");return;
                }
                if (!Schema2TurnUndeadRules.stepAllowed(b, movingActor, actor.position(), next,
                        Schema2SceneRoster.grid(roster))) {
                    stopMovement(id,"SUFFIX_UNAVAILABLE");return;
                }
                UUID carried=m.drag()==null?null:m.drag().targetId();
                if(open(id,TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE,m.actorId(),carried,next,m.cursor(),m.cursor()))return;
                Battle moved=moveActors(b,m.actorId(),next,m.drag(),m.cursor(),m.readied()?0:stepCost);
                b=Schema2ObservationRules.refresh(b,moved);
                m=new Movement(m.movementKey(),m.actorId(),m.origin(),m.path(),m.cursor()+1,m.spent()+5,
                        MovementStatus.PENDING,null,m.readied(),m.allowanceFeet(),m.drag(),m.spentHalfFeet()+stepCost);
                move(m);
                reconcileBoundary();
                int segment=m.cursor()-1;
                TriggerFact moverEntry=movementEntry(m, false);
                registerTrigger(moverEntry);
                if (m.drag()!=null) registerTrigger(movementEntry(m, true));
                if (open(moverEntry,segment) || openCarriedEntry(m)) return;
            }
            completeMovement(m);
        }
        int movementRemaining(Movement m,Combatant actor) {
            int speed=combat.speed(roster,b,m.actorId());
            if (m.readied()) return 2 * Math.min(m.allowanceFeet(),speed) - m.spentHalfFeet();
            int remaining=turnMovementRemaining(roster,actor,speed,m.drag());
            return m.drag()==null?remaining:Math.min(remaining,m.drag().allowanceHalfFeet()-m.spentHalfFeet());
        }
        TriggerFact movementEntry(Movement movement, boolean carried) {
            int segment=movement.cursor()-1;
            UUID owner=movement.movementKey();
            UUID subject=carried?movement.drag().targetId():movement.actorId();
            Position position=(carried?movement.drag().path():movement.path()).get(segment);
            TriggerKind kind=TriggerKind.CREATURE_ENTER_CELL_AFTER;
            return new TriggerFact(key(owner,kind.name()+"-"+segment+(carried?"-carried":"")),kind,owner,subject,null,position,segment);
        }
        boolean openCarriedEntry(Movement movement) {
            return movement.drag()!=null && open(movementEntry(movement,true),movement.cursor()-1);
        }
        void completeMovement(Movement m) {
            move(new Movement(m.movementKey(),m.actorId(),m.origin(),m.path(),m.cursor(),m.spent(),
                    MovementStatus.COMPLETED,null,m.readied(),m.allowanceFeet(),m.drag(),m.spentHalfFeet()));
            facts.add(new CombatFact("MOVEMENT_COMPLETED",m.actorId(),m.movementKey(),null));
            finish(m.movementKey(),Stage.MOVEMENT_COMPLETED);
        }
        void stopMovement(UUID id,String reason) {Movement m=move(id);move(m.stopped(reason));facts.add(new CombatFact("MOVEMENT_STOPPED",m.actorId(),id,reason));finish(id,Stage.MOVEMENT_STOPPED);}
        void beginCast(UUID subject,CastInput input,UUID parent,Invocation invocation,UUID readyKey) {
            var prepared=spells.prepare(roster,snapshot(),subject,input,invocation==Invocation.REACTION);UUID id=next("cast");addFrame(FrameKind.CAST,id,parent,invocation,Stage.CAST_BEFORE_COMPLETION);
            if (prepared.slotResource() != null) {
                State paid=spells.spend(prepared);
                change(new HealthChange(subject,prepared.caster(),paid,id,0,false,null,false,false,0,prepared.slotResource(),1,false));
            }
            if(invocation==Invocation.ROOT&&b.status()==Status.ACTIVE)spendAction(subject);
            if(prepared.concentration()||readyKey!=null)endConcentration(subject,"REPLACED_BY_CONCENTRATION");
            casts.add(new CastAttempt(id,subject,prepared.castingIdentity(),input.spell(),input.targets(),prepared.slotResource(),input.slotLevel(),input.materialItemId(),List.of(),prepared.concentration()?0:prepared.healingModifier(),0,0,null,CastStatus.PENDING,input.targetCastFrameKey(),readyKey,input.coneDirection(),null,prepared.sculptSpells()));
            if(readyKey!=null) {ReadyPreparation r=Schema2ActionFlowRules.ready(b,readyKey);ready(new ReadyPreparation(r.readyKey(),r.actorId(),r.declaredTurnNumber(),r.expiresAtTurnNumber(),r.input(),r.status(),id,null));holder(new ConcentrationHolder(subject,ConcentrationKind.READY_SPELL,readyKey));}
            if(open(id,TriggerKind.CAST_BEFORE_COMPLETION,subject,null,null,0,0))return;completeCast(id,false);
        }
        CastAttempt cast(UUID id) {return casts.stream().filter(c->c.frameKey().equals(id)).findFirst().orElseGet(()->Schema2SpellRules.findCast(snapshot(),id));}
        void cast(CastAttempt value) {
            for(int i=0;i<casts.size();i++)if(casts.get(i).frameKey().equals(value.frameKey())) {casts.set(i,value);return;}
            List<Flow> all=new ArrayList<>();for(Flow old:b.flows())all.add(new Flow(old.flowKey(),old.rootFrameKey(),old.leafFrameKey(),old.status(),old.frames(),old.windows(),old.movements(),old.attacks(),old.casts().stream().map(c->c.frameKey().equals(value.frameKey())?value:c).toList(),old.savingThrows(),old.readyReleases(),old.abilityChecks()));
            b=rebuild(b,b.combatants(),all,b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),b.version());
        }
        CastAttempt castResult(CastAttempt c,CastStatus status,List<Integer> healing,int requested,int applied,UUID effect) {
            return new CastAttempt(c.frameKey(),c.actorId(),c.castingRule(),c.spell(),c.targets(),c.slotResource(),c.slotLevel(),c.materialItemId(),healing,c.healingModifier(),requested,applied,effect,status,c.targetCastFrameKey(),c.readyKey(),c.coneDirection(),null,c.sculptSpells());
        }
        String algorithm(CastAttempt c) {return roster.get(c.actorId()).material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).filter(s->s.enabled()&&s.identity().equals(c.spell())).findFirst().orElseThrow(()->invalid("S2_SPELL_UNAVAILABLE")).definition().algorithm();}
        void completeCast(UUID id,boolean release) {
            CastAttempt c=cast(id);
            if(!release&&get(id).parentFrameKey()==null&&b.status()==Status.EXPLORATION) {
                var time=Schema2ExplorationRules.advanceTime(roster,6,id);for(HealthChange value:time.changes())change(value);
                b=Schema2ExplorationRules.expire(b,roster.get(c.actorId()).sceneSecond(),facts);reconcileBoundary();
                facts.add(new CombatFact("CAST_TIME_ADVANCED",c.actorId(),id,null));
            }
            if(c.status()==CastStatus.COUNTERED) {
                if(c.readyKey()!=null) {ReadyPreparation r=Schema2ActionFlowRules.ready(b,c.readyKey());ready(new ReadyPreparation(r.readyKey(),r.actorId(),r.declaredTurnNumber(),r.expiresAtTurnNumber(),r.input(),ReadyStatus.LOST,r.heldCastFrameKey(),"COUNTERED"));endConcentration(c.actorId(),"COUNTERED");}
            } else if (c.slotLevel() == 0) {
                completeCantrip(c);
                return;
            } else if(c.readyKey()!=null&&!release) {
                ReadyPreparation r=Schema2ActionFlowRules.ready(b,c.readyKey());
                if(r.status()==ReadyStatus.PREPARING) {cast(castResult(c,CastStatus.HELD,List.of(),0,0,null));ready(new ReadyPreparation(r.readyKey(),r.actorId(),r.declaredTurnNumber(),r.expiresAtTurnNumber(),r.input(),ReadyStatus.ARMED,r.heldCastFrameKey(),null));}
                else cast(castResult(c,CastStatus.RESOLVED,List.of(),0,0,null));
            } else if(Schema2SpellRules.BURNING_HANDS.equals(algorithm(c))) {
                String interrupted=areaInterruption(roster,snapshot(),c);
                if(interrupted==null) {beginSpellBatch(c);return;}
                cast(castResult(c,CastStatus.INTERRUPTED,List.of(),0,0,null));facts.add(new CombatFact("CAST_INTERRUPTED",c.actorId(),c.frameKey(),interrupted));
            }
            else applySpell(c,release?id:id);
            if(release)return;
            finishCast(c);
        }
        private void completeCantrip(CastAttempt cast) {
            UUID actorId = cast.actorId(), target = cast.targets().getFirst();
            Context caster = roster.get(actorId);
            var source = Schema2SpellRules.knownCantrip(caster,cast.castingRule(),cast.spell(),"ACTION_FLOW_FROZEN_DATA_INVALID");
            String interrupted = cantripInterruption(roster,snapshot(),cast,source.spell());
            if (interrupted != null) {
                cast(castResult(cast,CastStatus.INTERRUPTED,List.of(),0,0,null));
                facts.add(new CombatFact("CAST_INTERRUPTED",actorId,cast.frameKey(),interrupted));
                finishCast(cast);
                return;
            }
            int modifier = mod(caster.character(),source.abilityKey()), proficiency = caster.character().proficiencyBonus();
            if (FIRE_BOLT_ALGORITHM.equals(source.spell().algorithm())) {
                Combatant attacker = Schema2ActionFlowRules.actor(b,actorId);
                var aim = attackAim(b,attacker,Schema2ActionFlowRules.actor(b,target));
                boolean unseenDead = unseenDeadAtAim(roster,b,target,aim);
                if (unseenDead) aim = new AttackAim(aim.position(),aim.cover(),false,false,false);
                int range = source.spell().cantripProfile().rangeFeet();
                rollAttack(actorId,target,null,null,cast.frameKey(),Invocation.CONTINUATION,false,modifier,proficiency,
                        false,null,rangedEvidence(attacker,aim.position(),range,range,null),aim,
                        new SpellAttackEvidence(cast.frameKey(),null,unseenDead,false));
                return;
            }
            var basis = Schema2SavingThrowRules.prepare(roster,b,creatureRef(roster,target),"ability.dexterity");
            var save = Schema2SavingThrowRules.resolve(basis,0,SACRED_FLAME_DEX,target,8+modifier+proficiency,dice);
            var damage = save.success() ? null : cantripDamage(actorId,target,source.spell(),false,"SACRED_FLAME_DAMAGE");
            if (damage != null && damage.effectiveDamage() > 0)
                applyDamage(cast.frameKey(),target,damage.effectiveDamage(),false,null);
            cast(new CastAttempt(cast.frameKey(),actorId,cast.castingRule(),cast.spell(),cast.targets(),null,0,null,
                    List.of(),0,0,0,null,CastStatus.RESOLVED,null,null,null,new SacredFlameOutcome(save,damage)));
            reconcileBoundary();
            finishCast(cast);
        }
        private void finishCast(CastAttempt cast) {
            UUID id = cast.frameKey();
            if (!open(id,TriggerKind.CAST_COMPLETED,cast.actorId(),null,null,0,0)) finish(id,Stage.CAST_RESOLVED);
        }
        void beginSpellBatch(CastAttempt cast) {
            UUID frame=next("spell-save-damage");
            SaveDamageBatch batch=Schema2SaveDamageRules.rollSpell(operation,roster,snapshot(),cast,frame,dice);
            addFrame(FrameKind.SAVE_DAMAGE,frame,cast.frameKey(),Invocation.CONTINUATION,Stage.SAVE_DAMAGE_ROLLED);
            set(new Frame(frame,cast.frameKey(),FrameKind.SAVE_DAMAGE,batch.batchKey(),Invocation.CONTINUATION,
                    FrameStatus.PENDING,Stage.SAVE_DAMAGE_ROLLED,null,null));
            List<SaveDamageBatch> batches=new ArrayList<>(b.saveDamageBatches());batches.add(batch);b=Schema2MonsterRules.with(b,b.monsters(),batches);
            facts.add(new CombatFact("SPELL_SAVE_DAMAGE_RELEASED",cast.actorId(),batch.batchKey(),null));
        }
        void finishSpellBatch(SaveDamageBatch batch) {
            stage(batch.frameKey(),FrameStatus.TERMINAL,Stage.SAVE_DAMAGE_COMPLETED,null,null);
            CastAttempt cast=cast(batch.spellSource().castFrameKey());cast(castResult(cast,CastStatus.RESOLVED,List.of(),0,0,null));
            leaf=cast.frameKey();stage(cast.frameKey(),FrameStatus.RUNNABLE,Stage.CAST_RESOLVED,null,null);
            if(!open(cast.frameKey(),TriggerKind.CAST_COMPLETED,cast.actorId(),null,null,0,0))finish(cast.frameKey(),Stage.CAST_RESOLVED);
        }
        void applySpell(CastAttempt c,UUID resultFrame) {
            String algorithm=algorithm(c);List<Integer> healing=new ArrayList<>();int requested=0,applied=0;UUID effect=null;
            if(Schema2SpellRules.CURE_WOUNDS.equals(algorithm)) {
                UUID target=c.targets().getFirst();State before=roster.get(target).character();
                if(!before.health().dead()&&Schema2SpellRules.directTargetAvailable(b,c.actorId(),target,5)) {
                    healing.add(dice.draw("CURE_WOUNDS_HEALING",c.actorId(),8));requested=Math.max(0,healing.getFirst()+c.healingModifier());var healed=health.applyHealing(before,requested);applied=healed.result().appliedAmount();
                    change(new HealthChange(target,before,healed.state(),resultFrame,requested,false,new HealthResult(healing,null,null,requested,applied),false,false,0,null,0,true));
                }
                if(c.readyKey()!=null)endConcentration(c.actorId(),"READY_RELEASED");
            } else if(Schema2SpellRules.BLESS.equals(algorithm)) {
                endConcentration(c.actorId(),"REPLACED_BY_CONCENTRATION");effect=key(c.frameKey(),"ongoing-effect");long second=roster.get(c.actorId()).sceneSecond();
                List<OngoingEffect> effects=new ArrayList<>(b.ongoingEffects());effects.add(new OngoingEffect(effect,c.spell(),c.actorId(),c.targets(),second,second+60,EffectStatus.ACTIVE,null));b=Schema2SpellRules.withEffects(b,effects);holder(new ConcentrationHolder(c.actorId(),ConcentrationKind.BLESS_EFFECT,effect));facts.add(new CombatFact("ONGOING_EFFECT_STARTED",c.actorId(),effect,null));
            } else if(Schema2SpellRules.SHIELD.equals(algorithm)) {
                effect=key(c.frameKey(),"shield");List<ShieldEffect> all=new ArrayList<>(b.shields());int ordinal=b.initiative().stream().filter(i->i.characterId().equals(c.actorId())).findFirst().orElseThrow().ordinal();
                long until=b.turnNumber()+(ordinal-b.activeOrdinal()+b.initiative().size())%b.initiative().size();if(until==b.turnNumber())until+=b.initiative().size();
                all.add(new ShieldEffect(effect,c.frameKey(),c.actorId(),b.turnNumber(),until,EffectStatus.ACTIVE,null));b=rebuild(b,b.combatants(),b.flows(),b.readyPreparations(),b.triggerFacts(),all,b.concentrationHolders(),b.version());facts.add(new CombatFact("SHIELD_STARTED",c.actorId(),effect,null));
            } else if(Schema2SpellRules.COUNTERSPELL.equals(algorithm)) {
                CastAttempt target=cast(c.targetCastFrameKey());require(target!=null&&target.status()==CastStatus.PENDING,"ACTION_FLOW_STAGE_INVALID");int level=Math.max(target.slotLevel(),Schema2SpellRules.spellLevel(roster.get(target.actorId()),target.spell()));boolean success=c.slotLevel()>=level;
                if(!success) {
                    String ability="ability.intelligence";int d20=dice.draw("COUNTERSPELL_CHECK",c.actorId(),20),modifier=mod(roster.get(c.actorId()).character(),ability),dc=10+level,total=d20+modifier;
                    checks.add(new AbilityCheckAttempt(resultFrame,c.actorId(),"COUNTERSPELL",ability,d20,modifier,0,dc,total,total>=dc));success=total>=dc;
                }
                if(success)cast(castResult(target,CastStatus.COUNTERED,List.of(),0,0,null));facts.add(new CombatFact(success?"CAST_COUNTERED":"COUNTERSPELL_FAILED",c.actorId(),target.frameKey(),null));
            } else throw invalid("S2_SPELL_UNAVAILABLE");
            cast(castResult(c,CastStatus.RESOLVED,healing,requested,applied,effect));reconcileBoundary();
        }
        void prepareReady(Command c) {
            UUID key=next("ready");ReadyPreparation ready=new ReadyPreparation(key,c.actorId(),b.turnNumber(),b.turnNumber()+b.initiative().size(),c.readyInput(),c.kind()==Kind.READY_SPELL?ReadyStatus.PREPARING:ReadyStatus.ARMED,null,null);ready(ready);
            if(c.kind()==Kind.READY_SPELL)beginCast(c.actorId(),c.readyInput().spell(),null,Invocation.ROOT,key);
            else spendAction(c.actorId());facts.add(new CombatFact("READY_PREPARED",c.actorId(),key,null));
        }
        void beginReadyRelease(UUID readyKey,TriggerFact trigger,UUID parent) {
            ReadyPreparation r=Schema2ActionFlowRules.ready(b,readyKey);ready(new ReadyPreparation(r.readyKey(),r.actorId(),r.declaredTurnNumber(),r.expiresAtTurnNumber(),r.input(),ReadyStatus.RELEASED,r.heldCastFrameKey(),null));
            UUID id=next("ready-release");addFrame(FrameKind.READY_RELEASE,id,parent,Invocation.REACTION,Stage.READY_RELEASE_RESOLVED);releases.add(new ReadyRelease(id,readyKey,trigger.triggerKey(),false,null));
            ReadyInput input=r.input();
            if(input.responseKind()==ReadyResponseKind.ATTACK) {
                beginAttack(r.actorId(),input.targetId(),input.itemId(),id,Invocation.CONTINUATION,false,true);
            } else if(input.responseKind()==ReadyResponseKind.MOVE)beginMovement(r.actorId(),input.path(),id,Invocation.CONTINUATION,true,null);
            else {
                CastAttempt held=cast(r.heldCastFrameKey());require(held!=null&&held.status()==CastStatus.HELD,"S2_READY_HELD_SPELL_INVALID");
                if(input.spell().targets().stream().anyMatch(t->!Schema2SpellRules.directTargetAvailable(b,r.actorId(),t,Schema2SpellRules.BLESS.equals(algorithm(held))?30:5))) {
                    endConcentration(r.actorId(),"READY_RELEASED");cast(castResult(held,CastStatus.RESOLVED,List.of(),0,0,null));finishRelease(id,"TARGET_UNAVAILABLE");return;
                }
                applySpell(held,id);finishRelease(id,"RELEASED");
            }
        }
        void finishRelease(UUID id,String outcome) {for(int i=0;i<releases.size();i++)if(releases.get(i).frameKey().equals(id)) {ReadyRelease old=releases.get(i);releases.set(i,new ReadyRelease(id,old.readyKey(),old.triggerKey(),true,outcome));}finish(id,Stage.READY_RELEASE_RESOLVED);}
        boolean open(UUID owner,TriggerKind kind,UUID subject,UUID target,Position position,int ordinal,int boundary) {
            return open(new TriggerFact(key(owner,kind.name()+"-"+ordinal),kind,owner,subject,target,position,ordinal),boundary);
        }
        void registerTrigger(TriggerFact trigger) {
            if (b.triggerFacts().stream().anyMatch(t->t.triggerKey().equals(trigger.triggerKey()))) return;
            List<TriggerFact> all=new ArrayList<>(b.triggerFacts());
            all.add(trigger);
            b=rebuild(b,b.combatants(),b.flows(),b.readyPreparations(),all,b.shields(),b.concentrationHolders(),b.version());
        }
        boolean open(TriggerFact trigger,int boundary) {
            if(windows.stream().anyMatch(w->w.trigger().triggerKey().equals(trigger.triggerKey())&&w.status()==WindowStatus.CONSUMED))return false;
            registerTrigger(trigger);
            List<Opportunity> options=candidates(roster,snapshot(),flow(),trigger);if(options.isEmpty())return false;
            UUID window=next("window");List<Opportunity> ordered=new ArrayList<>(options);Opportunity first=ordered.getFirst();UUID selection=next("selection");first=new Opportunity(first.opportunityKey(),first.actorId(),first.priority(),first.options(),first.status(),selection,null,null);ordered.set(0,first);
            UUID owner=trigger.sourceFrameKey();
            TriggerKind kind=trigger.kind();
            Stage stage=switch(kind) {case MOVEMENT_LEAVE_REACH_BEFORE->Stage.MOVEMENT_LEAVE_REACH_BEFORE;case ATTACK_HIT_BEFORE_DAMAGE->Stage.ATTACK_HIT_BEFORE_DAMAGE;case CAST_BEFORE_COMPLETION->Stage.CAST_BEFORE_COMPLETION;default->Stage.READY_TRIGGER_AFTER;};
            windows.add(new Window(window,owner,windows.size(),boundary,WindowStatus.OPEN,ordered,trigger));stage(owner,FrameStatus.WAITING_WINDOW,stage,window,null);frames.add(new Frame(selection,owner,FrameKind.REACTION_SELECTION,first.opportunityKey(),Invocation.CONTINUATION,FrameStatus.PENDING,stage,window,first.opportunityKey()));leaf=selection;facts.add(new CombatFact(kind.name(),trigger.subjectId(),trigger.triggerKey(),null));return true;
        }
        void decide(Command command) {
            if (Schema2KnockoutRules.decision(command.kind())) {
                AttackAttempt rolled = attack(command.leafKey());
                boolean knockOut = command.kind() == Kind.KNOCK_OUT;
                Integer recovery = knockOut ? dice.draw(Schema2KnockoutRules.RECOVERY_ROLL, rolled.targetId(), 4) : null;
                var evidence = new KnockoutEvidence(knockOut ? KnockoutDisposition.KNOCKED_OUT : KnockoutDisposition.DECLINED, recovery);
                var onHit = rolled.monsterAttack() == null ? null : Schema2MonsterRules.attack(roster, b, rolled.actorId(),
                        rolled.monsterAttack().action(), rolled.opportunityAttack()).onHit();
                completeAttack(rolled.withOutcome(rolled.finalArmorClass(), rolled.hit(), rolled.critical(), rolled.damageDice(),
                        rolled.damageAmount(), AttackStatus.RESOLVED, rolled.monsterAttack(), rolled.spellAttack(),
                        rolled.sneakAttack(), evidence), onHit);
                return;
            }
            if (Schema2SneakAttackRules.decision(command.kind())) {
                AttackAttempt attack = attack(command.leafKey());
                stage(attack.frameKey(),FrameStatus.RUNNABLE,Stage.ATTACK_HIT_BEFORE_DAMAGE,null,null);
                finishAttackDamage(attack,attack.finalArmorClass(),attack.hit(),attack.critical(),retainedWeapon(roster,attack),
                        command.kind() == Kind.USE_SNEAK_ATTACK);
                return;
            }
            Window w=window(flow(),command.windowKey());
            if(w.status()==WindowStatus.CLOSED) {
                int index=windows.indexOf(w);windows.set(index,new Window(w.windowKey(),w.ownerFrameKey(),w.checkpointOrdinal(),w.boundaryIndex(),WindowStatus.CONSUMED,w.opportunities(),w.trigger()));
                Frame owner=get(w.ownerFrameKey());leaf=owner.frameKey();stage(owner.frameKey(),FrameStatus.RUNNABLE,owner.stage(),null,null);
                if(owner.kind()==FrameKind.MOVEMENT) {
                    Movement movement=move(owner.frameKey());
                    if (!moverEntry(w.trigger(),movement) || !openCarriedEntry(movement)) driveMovement(owner.frameKey());
                }
                else if(owner.stage()==Stage.READY_TRIGGER_AFTER) {
                    if (owner.kind()==FrameKind.ATTACK) afterAttack(owner.frameKey(),w.trigger().kind());
                    else finish(owner.frameKey(),owner.kind()==FrameKind.SAVE_DAMAGE?Stage.SAVE_DAMAGE_COMPLETED:Stage.CAST_RESOLVED);
                }
                else if(owner.kind()==FrameKind.ATTACK)settleAttack(owner.frameKey());else if(owner.kind()==FrameKind.CAST)completeCast(owner.frameKey(),false);else throw invalid("ACTION_FLOW_STAGE_INVALID");return;
            }
            Opportunity o=current(w);
            if(command.kind()==Kind.PASS_REACTION||command.kind()==Kind.ADVANCE_WINDOW) {completeOpportunity(w,o,command.kind()==Kind.PASS_REACTION?OpportunityStatus.PASSED:OpportunityStatus.INELIGIBLE,null,command.kind()==Kind.PASS_REACTION?"PASS":"CURRENT_CONDITIONS_CHANGED");return;}
            ReactionOption option=select(o,command);spendReaction(o.actorId());stage(o.selectionFrameKey(),FrameStatus.DECIDED,get(o.selectionFrameKey()).stage(),w.windowKey(),o.opportunityKey());
            int before=frames.size();
            // The DECLARED edge is committed with the child, even when a nested child pauses before completion.
            if(option.kind()==ReactionKind.OPPORTUNITY_ATTACK) {
                if(option.monsterAttack()==null)
                    beginAttack(o.actorId(),w.trigger().subjectId(),command.itemId(),o.selectionFrameKey(),Invocation.REACTION,true,false);
                else beginMonsterAttack(o.actorId(),w.trigger().subjectId(),option.monsterAttack(),o.selectionFrameKey(),Invocation.REACTION);
            }
            else if(option.kind()==ReactionKind.READY_RELEASE)beginReadyRelease(command.readyKey(),w.trigger(),o.selectionFrameKey());
            else beginCast(o.actorId(),command.castInput(),o.selectionFrameKey(),Invocation.REACTION,null);
            UUID child=frames.get(before).frameKey();Window latest=window(flow(),w.windowKey());Opportunity now=latest.opportunities().get(o.priority());
            if(now.status()==OpportunityStatus.PENDING) {
                List<Opportunity> all=new ArrayList<>(latest.opportunities());all.set(o.priority(),new Opportunity(o.opportunityKey(),o.actorId(),o.priority(),o.options(),OpportunityStatus.DECLARED,o.selectionFrameKey(),child,null));replaceWindow(new Window(latest.windowKey(),latest.ownerFrameKey(),latest.checkpointOrdinal(),latest.boundaryIndex(),latest.status(),all,latest.trigger()));
            }
        }
        void replaceWindow(Window w) {for(int i=0;i<windows.size();i++)if(windows.get(i).windowKey().equals(w.windowKey()))windows.set(i,w);}
        void completeOpportunity(Window w,Opportunity o,OpportunityStatus status,UUID child,String reason) {
            List<Opportunity> all=new ArrayList<>(w.opportunities());all.set(o.priority(),new Opportunity(o.opportunityKey(),o.actorId(),o.priority(),o.options(),status,o.selectionFrameKey(),child,reason));stage(o.selectionFrameKey(),FrameStatus.DECIDED,get(o.selectionFrameKey()).stage(),w.windowKey(),o.opportunityKey());
            Opportunity next=all.stream().filter(v->v.status()==OpportunityStatus.PENDING).findFirst().orElse(null);
            if(next==null) {replaceWindow(new Window(w.windowKey(),w.ownerFrameKey(),w.checkpointOrdinal(),w.boundaryIndex(),WindowStatus.CLOSED,all,w.trigger()));Frame owner=get(w.ownerFrameKey());stage(owner.frameKey(),FrameStatus.WAITING_WINDOW,owner.stage(),w.windowKey(),null);leaf=owner.frameKey();}
            else {UUID selection=next("selection");Opportunity selected=new Opportunity(next.opportunityKey(),next.actorId(),next.priority(),next.options(),next.status(),selection,null,null);all.set(next.priority(),selected);replaceWindow(new Window(w.windowKey(),w.ownerFrameKey(),w.checkpointOrdinal(),w.boundaryIndex(),WindowStatus.OPEN,all,w.trigger()));Frame owner=get(w.ownerFrameKey());frames.add(new Frame(selection,owner.frameKey(),FrameKind.REACTION_SELECTION,next.opportunityKey(),Invocation.CONTINUATION,FrameStatus.PENDING,owner.stage(),w.windowKey(),next.opportunityKey()));leaf=selection;}
            facts.add(new CombatFact(status.name(),o.actorId(),o.opportunityKey(),reason));
        }
        void finish(UUID id,Stage terminal) {
            Frame current=get(id);stage(id,FrameStatus.TERMINAL,terminal,current.windowKey(),current.opportunityKey());
            if(current.parentFrameKey()==null) {leaf=null;flowStatus=FlowStatus.COMPLETED;return;}
            Frame parent=get(current.parentFrameKey());
            if(parent.kind()==FrameKind.REACTION_SELECTION) {Window w=window(flow(),parent.windowKey());Opportunity o=w.opportunities().stream().filter(v->v.opportunityKey().equals(parent.opportunityKey())).findFirst().orElseThrow();completeOpportunity(w,o,OpportunityStatus.COMPLETED,id,null);}
            else if (current.kind()==FrameKind.ATTACK && parent.kind()==FrameKind.CAST
                    && attack(id).spellAttack()!=null && attack(id).spellAttack().castFrameKey().equals(parent.frameKey())) {
                CastAttempt cast=cast(parent.frameKey());
                cast(castResult(cast,CastStatus.RESOLVED,List.of(),0,0,null));
                leaf=parent.frameKey();
                stage(parent.frameKey(),FrameStatus.RUNNABLE,Stage.CAST_RESOLVED,null,null);
                finishCast(cast);
            }
            else if(parent.kind()==FrameKind.READY_RELEASE)finishRelease(parent.frameKey(),"RELEASED");else throw invalid("ACTION_FLOW_STAGE_INVALID");
        }
    }
    private List<Opportunity> candidates(Map<UUID,Context> roster,Battle b,Flow flow,TriggerFact trigger) {
        return candidates(roster,b,flow,trigger,null,true);
    }
    private List<Opportunity> candidates(Map<UUID,Context> roster,Battle b,Flow flow,TriggerFact trigger,Set<UUID> knownPositions,boolean requireObservation) {
        List<Opportunity> all=new ArrayList<>();
        if (trigger.kind()==TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE && flow!=null
                && flow.movements().stream().anyMatch(m -> m.movementKey().equals(trigger.sourceFrameKey())
                    && (m.status()==MovementStatus.STOPPED || !dragStillActive(b,m)))) return all;
        List<UUID> candidateOrder=b.status()==Status.EXPLORATION?b.combatParticipants().stream().map(Combatant::characterId).sorted(Comparator.comparing(UUID::toString)).toList():b.initiative().stream().map(Initiative::characterId).toList();
        for(UUID id:candidateOrder) {
            boolean monster = !roster.containsKey(id);
            if(monster&&trigger.kind()!=TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE)continue;
            Combatant actor=actor(b,id);
            if(!actor.reactionAvailable()||Schema2TurnUndeadRules.active(b,id)!=null||!Schema2MonsterRules.living(roster,b,id))continue;
            List<ReactionOption> options=new ArrayList<>();
            if(trigger.kind()==TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE) {
                if (id.equals(trigger.targetId())) continue;
                Combatant mover=actor(b,trigger.subjectId());
                if(Schema2MonsterRules.living(roster,b,mover.characterId())&&actor.side()!=mover.side()&&!mover.disengaged()
                        &&(!requireObservation||Schema2ObservationRules.visible(b,id,mover.characterId()))) {
                    if (monster) {
                        for (MonsterActionEntry action : Schema2MonsterRules.opportunityAttacks(roster,Schema2MonsterRules.instance(b,id))) {
                            if (leavesReach(actor,mover,trigger.position(),action.actionProfile().attackProfile().reachFeet()))
                                options.add(new ReactionOption(ReactionKind.OPPORTUNITY_ATTACK,null,null,null,0,null,action.identity()));
                        }
                    } else for(EquipmentItem item:roster.get(id).character().equipment())if(Set.of("MAIN_HAND","OFF_HAND","BOTH_HANDS").contains(item.location())) {
                        var definitions=roster.get(id).material().projection().rules().stream().filter(FinalItem.class::isInstance).map(FinalItem.class::cast).filter(v->v.enabled()&&v.identity().equals(item.item())).toList();
                        if(definitions.size()!=1)throw invalid("ACTION_FLOW_RULE_UNSUPPORTED");if(definitions.getFirst().definition().kind()!=EquipmentKind.WEAPON)continue;
                        WeaponAttackDefinition weapon=combat.weapon(roster.get(id),item.itemId());if(leavesReach(actor,mover,trigger.position(),weapon.reachFeet()))options.add(new ReactionOption(ReactionKind.OPPORTUNITY_ATTACK,item.itemId(),null,null,0,null));
                    }
                }
            } else if(trigger.kind()==TriggerKind.ATTACK_HIT_BEFORE_DAMAGE&&id.equals(trigger.targetId()))options.addAll(spells.reactionOptions(roster,b,id,ReactionKind.SHIELD,null));
            else if(trigger.kind()==TriggerKind.CAST_BEFORE_COMPLETION&&!id.equals(trigger.subjectId()))options.addAll(spells.reactionOptions(roster,b,id,ReactionKind.COUNTERSPELL,trigger.sourceFrameKey()));
            else if(Set.of(TriggerKind.CREATURE_ENTER_CELL_AFTER,TriggerKind.ATTACK_COMPLETED,TriggerKind.CAST_COMPLETED,TriggerKind.MONSTER_ACTION_COMPLETED).contains(trigger.kind())) {
                if(Schema2ObservationRules.visible(b,id,trigger.subjectId()))
                    for(ReadyPreparation r:b.readyPreparations())if(r.actorId().equals(id)&&r.status()==ReadyStatus.ARMED&&matches(r.input().trigger(),trigger)&&readyAvailable(roster,b,r,knownPositions))options.add(new ReactionOption(ReactionKind.READY_RELEASE,null,null,null,0,r.readyKey()));
            }
            if(!options.isEmpty())all.add(new Opportunity(key(trigger.triggerKey(),"actor-"+id),id,all.size(),options,OpportunityStatus.PENDING,null,null,null));
        }
        return all;
    }
    private static boolean leavesReach(Combatant reactor, Combatant mover, Position destination, int reachFeet) {
        return reactor.position().distanceFeet(mover.position()) <= reachFeet
                && reactor.position().distanceFeet(destination) > reachFeet;
    }
    private List<ReactionOption> eligibleOptions(Map<UUID,Context> roster,Battle b,Flow f,Window w,Opportunity o,Set<UUID> knownPositions) {
        return candidates(roster,b,f,w.trigger(),knownPositions,true).stream().filter(v->v.actorId().equals(o.actorId())).findFirst()
                .map(live -> live.options().stream().filter(o.options()::contains).toList()).orElse(List.of());
    }
    private static ReactionOption select(Opportunity opportunity,Command command) {
        ReactionKind kind=switch(command.kind()) {case DECLARE_OPPORTUNITY_ATTACK->ReactionKind.OPPORTUNITY_ATTACK;case DECLARE_SHIELD->ReactionKind.SHIELD;case DECLARE_COUNTERSPELL->ReactionKind.COUNTERSPELL;case RELEASE_READY->ReactionKind.READY_RELEASE;default->null;};
        EntryIdentity monsterAction=command.monsterAttackInput()==null?null:command.monsterAttackInput().action();
        return opportunity.options().stream().filter(o->o.kind()==kind).filter(o->kind==ReactionKind.OPPORTUNITY_ATTACK?Objects.equals(o.itemId(),command.itemId())&&Objects.equals(o.monsterAttack(),monsterAction)&&command.castInput()==null&&command.readyKey()==null:kind==ReactionKind.READY_RELEASE?Objects.equals(o.readyKey(),command.readyKey())&&command.itemId()==null&&command.castInput()==null:command.castInput()!=null&&command.itemId()==null&&command.readyKey()==null&&o.castingRule().equals(command.castInput().castingRule())&&o.spell().equals(command.castInput().spell())&&o.slotLevel()==command.castInput().slotLevel()).findFirst().orElse(null);
    }
    private static boolean matches(ReadyTrigger ready,TriggerFact fact) {return ready.kind()==fact.kind()&&ready.subjectId().equals(fact.subjectId())&&(ready.position()==null||ready.position().equals(fact.position()));}
    private static String areaInterruption(Map<UUID,Context> roster,Battle b,CastAttempt cast) {
        if(cast.coneDirection()==null)return null;
        var state=roster.get(cast.actorId()).character();return state.hitPoints()==0||state.health().dead()?"CASTER_INCAPACITATED":null;
    }
    private static UUID ownerActor(Flow f,Frame owner) {return switch(owner.kind()) {case ATTACK->f.attacks().stream().filter(a->a.frameKey().equals(owner.frameKey())).findFirst().orElseThrow().actorId();case CAST->f.casts().stream().filter(a->a.frameKey().equals(owner.frameKey())).findFirst().orElseThrow().actorId();case MOVEMENT->f.movements().stream().filter(a->a.movementKey().equals(owner.ownerKey())).findFirst().orElseThrow().actorId();default->throw invalid("ACTION_FLOW_TARGET_MISMATCH");};}
    private static Frame frame(Flow f,UUID id) {return f.frames().stream().filter(v->v.frameKey().equals(id)).findFirst().orElseThrow(()->invalid("ACTION_FLOW_TARGET_MISMATCH"));}
    private static Window window(Flow f,UUID id) {return f.windows().stream().filter(v->v.windowKey().equals(id)).findFirst().orElseThrow(()->invalid("ACTION_FLOW_TARGET_MISMATCH"));}
    private static Opportunity current(Window w) {return w.opportunities().stream().filter(v->v.status()==OpportunityStatus.PENDING).findFirst().orElseThrow(()->invalid("REACTION_NOT_CURRENT"));}
    private static Combatant actor(Battle b,UUID id) {return b.combatants().stream().filter(a->a.characterId().equals(id)).findFirst().orElseThrow(()->invalid("S2_COMBAT_CHARACTER_NOT_FOUND"));}
    private static ReadyPreparation ready(Battle b,UUID id) {return b.readyPreparations().stream().filter(r->r.readyKey().equals(id)).findFirst().orElseThrow(()->invalid("S2_READY_NOT_FOUND"));}
    private static void active(State state) {require(state!=null&&state.hitPoints()>0&&!state.health().dead(),"S2_COMBAT_ACTOR_INACTIVE");}
    private static int mod(State state,String ability) {return Math.floorDiv(state.abilities().get(ability)-10,2);}
    static Battle rebuild(Battle b,List<Combatant> actors,List<Flow> flows,List<ReadyPreparation> ready,List<TriggerFact> triggers,List<ShieldEffect> shields,List<ConcentrationHolder> holders,long version) {
        return new Battle(b.combatId(),b.campaignId(),b.combatRule(),b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),version,actors,b.initiative(),flows,b.ongoingEffects(),ready,triggers,shields,holders,b.environmentZones(),b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());
    }
    private static Position checkpoint(Position origin,List<Position> path,int cursor) {
        return cursor==0?origin:path.get(cursor-1);
    }
    private static UUID key(UUID operation,String role) {UUID value=UUID.nameUUIDFromBytes((operation+":"+role).getBytes(StandardCharsets.UTF_8));return new UUID((value.getMostSignificantBits()&~0xF000L)|0x4000L,value.getLeastSignificantBits());}
    private static void require(boolean valid,String code) {if(!valid)throw invalid(code);}
    private static IllegalArgumentException invalid(String code) {return new IllegalArgumentException(code);}
}
