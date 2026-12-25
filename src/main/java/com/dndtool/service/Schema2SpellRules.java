package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel;
import com.dndtool.service.Schema2CharacterRuntime.*;
import com.dndtool.service.Schema2CombatRules.Context;
import java.util.*;

import static com.dndtool.module.composition.Schema2CompositionKernel.*;
import static com.dndtool.service.Schema2CombatState.*;

/** Finite Life Domain and Wizard execution owner. Knowledge, costs and effects come from frozen and acquired facts. */
public final class Schema2SpellRules {
    public static final String CLASS_CANTRIPS = "character.class_cantrips";
    public static final String CASTING_ALGORITHM = "LIFE_DOMAIN_LEVEL1_V1";
    public static final String BLESS = "SRD_2014_BLESS_V1", CURE_WOUNDS = "SRD_2014_CURE_WOUNDS_V1", SHIELD="SRD_2014_SHIELD_V1", COUNTERSPELL="SRD_2014_COUNTERSPELL_V1";
    public static final String BURNING_HANDS="SRD_2014_BURNING_HANDS_V1";
    public static final int MAX_ONGOING_EFFECTS = 128;
    public static final class Prepared {
        private final SpellcastingDefinition casting;
        private final RuleIdentity castingIdentity,slotResource;
        private final String abilityKey;
        private final SpellDefinition spell;
        private final CastInput input;
        private final State caster;
        private final int healingModifier;
        private final boolean concentration;
        private final SculptSpellSelection sculptSpells;
        private Prepared(SpellcastingDefinition casting,SpellDefinition spell,CastInput input,State caster,int healingModifier,boolean concentration) {
            this.casting=casting;this.castingIdentity=casting.identity();this.slotResource=casting.slotResource();this.abilityKey=casting.abilityKey();this.spell=spell;this.input=input;this.caster=caster;this.healingModifier=healingModifier;this.concentration=concentration;
            this.sculptSpells=null;
        }
        private Prepared(RuleIdentity castingIdentity,RuleIdentity slotResource,String abilityKey,SpellDefinition spell,CastInput input,State caster,int healingModifier,boolean concentration) {
            this(castingIdentity,slotResource,abilityKey,spell,input,caster,healingModifier,concentration,null);
        }
        private Prepared(RuleIdentity castingIdentity, RuleIdentity slotResource, String abilityKey, SpellDefinition spell,
                CastInput input, State caster, int healingModifier, boolean concentration, SculptSpellSelection sculptSpells) {
            this.casting=null;this.castingIdentity=castingIdentity;this.slotResource=slotResource;this.abilityKey=abilityKey;this.spell=spell;this.input=input;this.caster=caster;this.healingModifier=healingModifier;this.concentration=concentration;
            this.sculptSpells=sculptSpells;
        }
        public SpellcastingDefinition casting() {return casting;}
        public RuleIdentity castingIdentity() {return castingIdentity;}
        public RuleIdentity slotResource() {return slotResource;}
        public String abilityKey() {return abilityKey;}
        public SpellDefinition spell() {return spell;}
        public CastInput input() {return input;}
        public State caster() {return caster;}
        public int healingModifier() {return healingModifier;}
        public boolean concentration() {return concentration;}
        SculptSpellSelection sculptSpells() {return sculptSpells;}
    }

    /** Applies the finite casting-owner constraints to resolved spell-related features. */
    static void requireSupportedCastingFeatures(ProductionSchema2Projection material, State state,
            List<FeatureDefinition> features, String code) {
        var life=material.projection().rules().stream().filter(FinalSpellcasting.class::isInstance).map(FinalSpellcasting.class::cast).filter(FinalSpellcasting::enabled).filter(p->owns(p.definition(),state)).toList();
        var wizard=material.projection().rules().stream().filter(FinalWizardSpellcasting.class::isInstance).map(FinalWizardSpellcasting.class::cast).filter(FinalWizardSpellcasting::enabled).filter(p->ownsWizard(p.definition(),state)).toList();
        if(life.size()+wizard.size()!=1)throw invalid(code);
        RuleIdentity required=life.isEmpty()?wizard.getFirst().definition().requiredFeature():life.getFirst().definition().requiredFeature();
        if(!life.isEmpty() && features.size()!=1)throw invalid(code);
        for(FeatureDefinition feature:features) {
            if(feature.identity().equals(required)) {
                if(feature.executionMode()!=FeatureExecution.AUTOMATIC || !Set.of(CASTING_ALGORITHM,"SRD_2014_WIZARD_SPELLCASTING_V1").contains(feature.executionAlgorithm()))throw invalid(code);
            } else {
                if(wizard.isEmpty())throw invalid(code);
                var profile=wizard.getFirst().definition();
                if(feature.executionAlgorithm().equals("SRD_2014_WIZARD_ARCANE_RECOVERY_V1")) {
                    if(!feature.owner().equals(profile.ownerClass()) || feature.level()!=1
                            ||!Set.of(FeatureExecution.BLOCKED,FeatureExecution.AUTOMATIC).contains(feature.executionMode()))throw invalid(code);
                } else if("SRD_2014_EVOCATION_SAVANT_V1".equals(feature.executionAlgorithm())) {
                    var subclasses=material.projection().rules().stream().filter(FinalSubclass.class::isInstance).map(FinalSubclass.class::cast).filter(r->r.enabled()&&r.identity().equals(feature.owner())&&r.definition().ownerClass().equals(profile.ownerClass())&&r.definition().selectionLevel()==2).toList();
                    if(feature.executionMode()!=FeatureExecution.BLOCKED || feature.level()!=2 || subclasses.size()!=1 || state.subclasses().stream().noneMatch(r->r.characterClass().equals(profile.ownerClass())&&r.subclass().equals(feature.owner())&&r.acquiredAtClassLevel()==2))throw invalid(code);
                } else throw invalid(code);
            }
        }
    }
    private static boolean ownsWizard(WizardSpellcastingDefinition p,State state) {
        return "SRD_2014_WIZARD_PREPARED_V1".equals(p.algorithm()) && "ability.intelligence".equals(p.abilityKey())
                && state.level()>=1 && state.level()<=5 && state.classes().size()==1 && state.classes().getFirst().level()==state.level()
                && state.classes().getFirst().characterClass().equals(p.ownerClass())
                && state.features().stream().anyMatch(f->f.feature().equals(p.requiredFeature())&&f.owner().equals(p.ownerClass())&&f.acquiredAtClassLevel()==1);
    }
    static boolean owns(SpellcastingDefinition p, State state) {
        return CASTING_ALGORITHM.equals(p.algorithm()) && "ability.wisdom".equals(p.abilityKey())
                && state.level()>=1 && state.level()<=2 && state.classes().size()==1 && state.classes().getFirst().level()==state.level()
                && state.classes().getFirst().characterClass().equals(p.ownerClass())
                && state.subclasses().size()==1 && state.subclasses().getFirst().characterClass().equals(p.ownerClass())
                && state.subclasses().getFirst().subclass().equals(p.requiredSubclass())
                && state.subclasses().getFirst().acquiredAtClassLevel()==1
                && state.features().stream().anyMatch(f -> f.feature().equals(p.requiredFeature())
                    && f.owner().equals(p.requiredSubclass()) && f.acquiredAtClassLevel()==1);
    }

    public Prepared prepare(Map<UUID,Context> roster, Battle battle, UUID actor, CastInput input) {
        return prepare(roster,battle,actor,input,false);
    }
    public Prepared prepare(Map<UUID,Context> roster, Battle battle, UUID actor, CastInput input, boolean reaction) {
        return prepare(roster,battle,actor,input,reaction,null);
    }
    Prepared prepare(Map<UUID,Context> roster, Battle battle, UUID actor, CastInput input, boolean reaction,
            Set<UUID> knownPositions) {
        Context context = roster.get(actor);
        if (context==null || input==null) throw invalid("S2_SPELL_COMMAND");
        if (!input.sculptedTargets().isEmpty() && !isFirstRankBurningHands(context,input))
            throw invalid("S2_SPELL_SCULPT_UNAVAILABLE");
        State caster=context.character(); Schema2FeatureSupport.requireSupportedFeatures(context.material(),caster,"S2_SPELL_EFFECT_UNSUPPORTED");
        Schema2OngoingEffectRules.requireCastingAllowed(roster,battle,actor);
        if (input.slotLevel() == 0 || CLASS_CANTRIPS.equals(input.castingRule().ruleType())) {
            if (reaction || battle.status() != Status.ACTIVE || input.slotLevel() != 0 || input.coneDirection() != null
                    || input.targetCastFrameKey() != null || input.targets().size() != 1)
                throw invalid("S2_SPELL_UNAVAILABLE");
            var source = knownCantrip(context, input.castingRule(), input.spell(), "S2_SPELL_UNAVAILABLE");
            if (caster.hitPoints() == 0 || caster.health().dead()) throw invalid("S2_COMBAT_ACTOR_INACTIVE");
            if (new Schema2CharacterEquipmentRules().derive(context.material(), caster).castingForbidden())
                throw invalid("S2_SPELL_ARMOR");
            if (input.materialItemId() != null || !anyHandFree(battle, caster)) throw invalid("S2_SPELL_COMPONENT");
            return new Prepared(input.castingRule(), null, source.abilityKey(), source.spell(), input, caster, 0, false);
        }
        if(input.castingRule().ruleType().equals("character.wizard_spellcasting"))return prepareWizard(roster,battle,actor,input,reaction,knownPositions);
        if(reaction || input.slotLevel()!=1 || input.targetCastFrameKey()!=null || input.coneDirection()!=null)throw invalid("S2_SPELL_UNAVAILABLE");
        var profiles=context.material().projection().rules().stream().filter(FinalSpellcasting.class::isInstance)
                .map(FinalSpellcasting.class::cast).filter(p -> p.enabled() && p.identity().equals(input.castingRule())).toList();
        if (profiles.size()!=1 || !owns(profiles.getFirst().definition(),caster)) throw invalid("S2_SPELL_CASTER_UNSUPPORTED");
        SpellcastingDefinition profile=profiles.getFirst().definition();
        var spells=context.material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast)
                .filter(s -> s.enabled() && s.identity().equals(input.spell())).toList();
        if (spells.size()!=1) throw invalid("S2_SPELL_UNAVAILABLE");
        SpellDefinition spell=spells.getFirst().definition();
        boolean bless=profile.bless().equals(input.spell()) && BLESS.equals(spell.algorithm());
        boolean cure=profile.cureWounds().equals(input.spell()) && CURE_WOUNDS.equals(spell.algorithm());
        if (!bless && !cure) throw invalid("S2_SPELL_UNAVAILABLE");
        var resources=caster.resources().stream().filter(r -> r.identity().equals(profile.slotResource())).toList();
        if (resources.size()!=1 || resources.getFirst().unlimited() || resources.getFirst().maximum()!=caster.level()+1
                || resources.getFirst().current()<1 || resources.getFirst().current()>resources.getFirst().maximum())
            throw invalid("S2_SPELL_SLOT_UNAVAILABLE");
        if (caster.hitPoints()==0 || caster.health().dead()) throw invalid("S2_COMBAT_ACTOR_INACTIVE");
        if (new Schema2CharacterEquipmentRules().derive(context.material(),caster).castingForbidden()) throw invalid("S2_SPELL_ARMOR");
        boolean free = anyHandFree(battle, caster);
        if (bless) {
            if (input.materialItemId()==null || caster.equipment().stream().noneMatch(i -> i.itemId().equals(input.materialItemId())
                    && i.item().equals(profile.materialItem()) && Set.of("MAIN_HAND","OFF_HAND").contains(i.location())))
                throw invalid("S2_SPELL_COMPONENT");
            if (battle.ongoingEffects().size()>=MAX_ONGOING_EFFECTS) throw invalid("ACTION_FLOW_LIMIT_EXCEEDED");
            if (context.sceneSecond()>Schema2CharacterRestRules.MAX_MINUTE*60-(battle.status()==Status.EXPLORATION?66:60)) throw invalid("S2_SPELL_TIME_CAPACITY");
        } else if (!free || input.materialItemId()!=null) throw invalid("S2_SPELL_COMPONENT");
        if (input.targets().isEmpty() || input.targets().size()>(bless?3:1) || new HashSet<>(input.targets()).size()!=input.targets().size())
            throw invalid("S2_SPELL_TARGET");
        for (UUID id:input.targets()) {
            Context destination=roster.get(id);
            if (destination==null || !directTargetAvailable(battle,actor,id,bless?30:5)) throw invalid("S2_SPELL_TARGET");
            if (cure && destination.character().health().dead()) throw invalid("S2_HEALTH_DEAD");
            if (cure) {
                Schema2FeatureSupport.requireSupportedFeatures(destination.material(),destination.character(),"S2_HEALTH_EFFECT_UNSUPPORTED");
                if (!Schema2CharacterRuntime.versionFits(destination.character().version(), id.equals(actor) ? 2 : 1))
                    throw invalid("ACTION_FLOW_RESERVATION_INSUFFICIENT");
            }
        }
        if (!Schema2CharacterRuntime.versionFits(caster.version(), 1)) throw invalid("ACTION_FLOW_RESERVATION_INSUFFICIENT");
        return new Prepared(profile,spell,input,caster,Math.floorDiv(caster.abilities().get(profile.abilityKey())-10,2)+3,bless);
    }
    private Prepared prepareWizard(Map<UUID,Context> roster,Battle battle,UUID actor,CastInput input,boolean reaction,
            Set<UUID> knownPositions) {
        Context context=roster.get(actor);State caster=context.character();new Schema2WizardSpellbookRules().validateState(context.material(),caster);
        var profiles=context.material().projection().rules().stream().filter(FinalWizardSpellcasting.class::isInstance).map(FinalWizardSpellcasting.class::cast).filter(p->p.enabled()&&p.identity().equals(input.castingRule())&&ownsWizard(p.definition(),caster)).toList();
        if(profiles.size()!=1)throw invalid("S2_SPELL_CASTER_UNSUPPORTED");
        var profile=profiles.getFirst().definition();
        var spells=context.material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).filter(s->s.enabled()&&s.identity().equals(input.spell())).toList();
        if(spells.size()!=1)throw invalid("S2_SPELL_UNAVAILABLE");
        String algorithm=spells.getFirst().definition().algorithm();boolean burning=BURNING_HANDS.equals(algorithm);
        if(!(burning?!reaction:reaction&&Set.of(SHIELD,COUNTERSPELL).contains(algorithm)))throw invalid("S2_SPELL_UNAVAILABLE");
        var book=caster.spellbook();
        if(book==null || !book.castingRule().equals(input.castingRule()) || book.learnedThroughLevel()!=caster.level()
                || book.learned().stream().noneMatch(s->s.spell().equals(input.spell())) || !book.prepared().contains(input.spell()))throw invalid("S2_SPELL_UNAVAILABLE");
        boolean shield=SHIELD.equals(spells.getFirst().definition().algorithm());
        if(burning?(input.slotLevel()>3||input.slotLevel()>1&&caster.level()<2*input.slotLevel()-1):input.slotLevel()!=(shield?1:3)||!shield&&caster.level()<5)throw invalid("S2_SPELL_SLOT_UNAVAILABLE");
        RuleIdentity resource=burning?slotResource(profile,input.slotLevel()):shield?profile.slotResource():profile.rank3SlotResource();
        var resources=caster.resources().stream().filter(r->r.identity().equals(resource)).toList();
        if(resources.size()!=1 || resources.getFirst().unlimited() || resources.getFirst().current()<1)throw invalid("S2_SPELL_SLOT_UNAVAILABLE");
        if(caster.hitPoints()==0 || caster.health().dead())throw invalid("S2_COMBAT_ACTOR_INACTIVE");
        if(new Schema2CharacterEquipmentRules().derive(context.material(),caster).castingForbidden())throw invalid("S2_SPELL_ARMOR");
        boolean free = anyHandFree(battle, caster);
        if(!free || input.materialItemId()!=null)throw invalid("S2_SPELL_COMPONENT");
        SculptSpellSelection sculptSpells = null;
        if(burning) {
            if (!Schema2MeleeControlRules.handFree(battle, caster, HandSlot.MAIN_HAND)
                    || !Schema2MeleeControlRules.handFree(battle, caster, HandSlot.OFF_HAND)) throw invalid("S2_SPELL_COMPONENT");
            if(input.coneDirection()==null || !input.targets().isEmpty() || input.targetCastFrameKey()!=null)throw invalid("S2_SPELL_TARGET");
            var proof = Schema2SaveDamageRules.prepareSpellArea(roster,battle,actor,input.coneDirection(),knownPositions);
            if (!input.sculptedTargets().isEmpty()) {
                var feature = Schema2FeatureSupport.sculptSpellsSource(context.material(),caster)
                        .orElseThrow(() -> invalid("S2_SPELL_SCULPT_UNAVAILABLE"));
                if (!visibleConeTargets(battle,actor,proof).containsAll(input.sculptedTargets()))
                    throw invalid("S2_SPELL_SCULPT_TARGET");
                sculptSpells = new SculptSpellSelection(feature,input.sculptedTargets());
            }
        } else if(input.coneDirection()!=null)throw invalid("S2_SPELL_TARGET");
        else if(shield) {
            if(!input.targets().equals(List.of(actor)) || input.targetCastFrameKey()!=null)throw invalid("S2_SPELL_TARGET");
        } else {
            CastAttempt target=findCast(battle,input.targetCastFrameKey());
            if(target==null || target.status()!=CastStatus.PENDING || target.actorId().equals(actor) || !input.targets().equals(List.of(target.actorId())) || !directTargetAvailable(battle,actor,target.actorId(),60))throw invalid("S2_SPELL_TARGET");
        }
        if(!Schema2CharacterRuntime.versionFits(caster.version(), 1))throw invalid("ACTION_FLOW_RESERVATION_INSUFFICIENT");
        return new Prepared(input.castingRule(),resource,profile.abilityKey(),spells.getFirst().definition(),input,caster,0,false,sculptSpells);
    }

    record KnownCantripSource(String abilityKey, SpellDefinition spell) { }

    static KnownCantripSource knownCantrip(Context context, RuleIdentity castingRule, RuleIdentity spell, String error) {
        State caster = context.character();
        var classCantrips = context.material().classCantrips(caster.characterClass()).orElseThrow(() -> invalid(error));
        var profile = classCantrips.definition();
        if (!profile.identity().equals(castingRule) || caster.classes().size() != 1
                || !caster.classes().getFirst().characterClass().equals(profile.ownerClass())
                || caster.knownCantrips().stream().noneMatch(known -> known.spell().equals(spell)
                    && known.characterClass().equals(profile.ownerClass()) && known.cantripProfile().equals(castingRule)))
            throw invalid(error);
        var definitions = classCantrips.options().stream()
                .filter(definition -> definition.identity().equals(spell)).toList();
        if (definitions.size() != 1) throw invalid(error);
        var definition = definitions.getFirst();
        var effect = definition.cantripProfile();
        if (effect == null || !Set.of(FIRE_BOLT_ALGORITHM, SACRED_FLAME_ALGORITHM).contains(definition.algorithm())
                || effect.ignoresSaveCover() != SACRED_FLAME_ALGORITHM.equals(definition.algorithm()))
            throw invalid(error);
        return new KnownCantripSource(profile.abilityKey(), definition);
    }

    static boolean directTargetAvailable(Battle battle, UUID caster, UUID target, int rangeFeet) {
        return !battle.captive(target) && Schema2ObservationRules.visible(battle,caster,target)
                && member(battle,caster).position().distanceFeet(member(battle,target).position())<=rangeFeet;
    }

    private static boolean anyHandFree(Battle battle, State caster) {
        return Schema2MeleeControlRules.handFree(battle, caster, HandSlot.MAIN_HAND)
                || Schema2MeleeControlRules.handFree(battle, caster, HandSlot.OFF_HAND);
    }
    static RuleIdentity slotResource(WizardSpellcastingDefinition p,int level) {
        return switch(level) {case 1->p.slotResource();case 2->p.rank2SlotResource();case 3->p.rank3SlotResource();default->throw invalid("S2_SPELL_SLOT_UNAVAILABLE");};
    }
    /** Projectable protection options for a cast candidate, using the acting creature's current sight. */
    public static List<UUID> sculptSpellTargets(Map<UUID,Context> roster, Battle battle, UUID caster, CastInput input) {
        Context context = roster.get(caster);
        if (context == null || battle.status() != Status.ACTIVE || !isFirstRankBurningHands(context,input)
                || Schema2FeatureSupport.sculptSpellsSource(context.material(),context.character()).isEmpty())
            return List.of();
        return visibleConeTargets(battle,caster,Schema2SaveDamageRules.targets(roster,battle,caster,input.coneDirection(),battle.version()));
    }

    private static boolean isFirstRankBurningHands(Context context, CastInput input) {
        return input.slotLevel() == 1 && input.coneDirection() != null
                && "character.wizard_spellcasting".equals(input.castingRule().ruleType())
                && context.material().projection().rules().stream().anyMatch(rule -> rule instanceof FinalSpell spell
                    && spell.enabled() && spell.identity().equals(input.spell()) && BURNING_HANDS.equals(spell.definition().algorithm()));
    }

    private static List<UUID> visibleConeTargets(Battle battle, UUID caster, TargetSetProof proof) {
        return proof.targets().stream().map(CreatureRef::creatureId)
                .filter(target -> Schema2ObservationRules.visible(battle,caster,target)).toList();
    }
    public List<ReactionOption> reactionOptions(Map<UUID,Context> roster,Battle battle,UUID actor,ReactionKind kind,UUID targetCast) {
        Context c=roster.get(actor);List<ReactionOption> result=new ArrayList<>();
        for(var rule:c.material().projection().rules())if(rule instanceof FinalWizardSpellcasting p && p.enabled() && ownsWizard(p.definition(),c.character())) {
            for(var candidate:c.material().projection().rules())if(candidate instanceof FinalSpell s && s.enabled() && (kind==ReactionKind.SHIELD?SHIELD:COUNTERSPELL).equals(s.definition().algorithm())) {
                CastAttempt target=targetCast==null?null:findCast(battle,targetCast);
                var input=new CastInput(p.identity(),s.identity(),List.of(target==null?actor:target.actorId()),null,kind==ReactionKind.SHIELD?1:3,targetCast);
                try {prepare(roster,battle,actor,input,true);result.add(new ReactionOption(kind,null,p.identity(),s.identity(),input.slotLevel(),null));}
                catch(IllegalArgumentException unavailable) { if(!Set.of("S2_SPELL_UNAVAILABLE","S2_SPELL_SLOT_UNAVAILABLE","S2_COMBAT_ACTOR_INACTIVE","S2_SPELL_ARMOR","S2_SPELL_COMPONENT","S2_SPELL_TARGET","S2_SPELL_ANTIMAGIC_ZONE").contains(unavailable.getMessage()))throw unavailable; }
            }
        }
        return List.copyOf(result);
    }
    public static CastAttempt findCast(Battle battle,UUID frame) {
        if(frame==null)return null;
        return battle.flows().stream().flatMap(f->f.casts().stream()).filter(c->c.frameKey().equals(frame)).findFirst().orElse(null);
    }
    public static int spellLevel(Context context,RuleIdentity spell) {
        var s=context.material().projection().rules().stream().filter(FinalSpell.class::isInstance).map(FinalSpell.class::cast).filter(r->r.enabled()&&r.identity().equals(spell)).toList();
        if(s.size()!=1)throw invalid("S2_SPELL_UNAVAILABLE");
        return Schema2CompositionKernel.spellLevel(s.getFirst().definition().algorithm());
    }
    public State spend(Prepared p) {
        if (p.slotResource() == null) return p.caster();
        List<ResourceState> resources=p.caster().resources().stream().map(r -> r.identity().equals(p.slotResource())
                ?new ResourceState(r.identity(),r.current()-1,r.maximum(),r.unlimited()):r).toList();
        return copy(p.caster(),p.caster().hitPoints(),p.caster().health(),p.caster().version()+1,resources);
    }
    public static State copy(State s,long hp,HealthState health,long version,List<ResourceState> resources) {
        return new State(s.identity(),s.campaignId(),s.characterId(),s.preparationOperationId(),s.characterClass(),s.abilities(),s.level(),
                s.proficiencyBonus(),hp,s.maximumHitPoints(),s.classes(),s.hitDicePools(),s.subclasses(),s.features(),s.feats(),s.proficiencies(),
                version,resources,s.rest(),s.equipment(),health,s.spellbook(),s.knownCantrips());
    }
    public static long second(State state) { return state.rest().minute()*60+state.rest().second(); }
    public static OngoingEffect blessing(Battle battle, UUID target) {
        // This execution slice accepts one complete Bless identity. Append order is the source-creation event order;
        // tied potency selects the earliest source without deleting or restarting SHADOWED instances.
        return Schema2OngoingEffectRules.blessing(battle,target);
    }
    public static Battle end(Battle b, UUID caster,String reason,List<CombatFact> facts) {
        ConcentrationHolder holder=b.concentrationHolders().stream().filter(h->h.actorId().equals(caster)).findFirst().orElse(null);
        if(holder==null)return b;
        List<OngoingEffect> effects=new ArrayList<>();
        for(OngoingEffect e:b.ongoingEffects()) {
            if(holder.kind()==ConcentrationKind.BLESS_EFFECT && e.effectKey().equals(holder.sourceKey()) && e.status()==EffectStatus.ACTIVE) {
                e=new OngoingEffect(e.effectKey(),e.spell(),e.casterId(),e.targets(),e.startedAtSecond(),e.expiresAtSecond(),EffectStatus.ENDED,reason);
                facts.add(new CombatFact("CONCENTRATION_ENDED",caster,e.effectKey(),reason));
            }
            effects.add(e);
        }
        List<ReadyPreparation> ready=b.readyPreparations().stream().map(r->holder.kind()==ConcentrationKind.READY_SPELL && r.readyKey().equals(holder.sourceKey()) && Set.of(ReadyStatus.PREPARING,ReadyStatus.ARMED).contains(r.status())?new ReadyPreparation(r.readyKey(),r.actorId(),r.declaredTurnNumber(),r.expiresAtTurnNumber(),r.input(),ReadyStatus.LOST,r.heldCastFrameKey(),reason):r).toList();
        return new Battle(b.combatId(),b.campaignId(),b.combatRule(),b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.version(),b.combatants(),b.initiative(),b.flows(),effects,ready,b.triggerFacts(),b.shields(),b.concentrationHolders().stream().filter(h->!h.actorId().equals(caster)).toList(),b.environmentZones(),b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());
    }
    public static Battle withEffects(Battle b,List<OngoingEffect> effects) {
        return new Battle(b.combatId(),b.campaignId(),b.combatRule(),b.status(),b.round(),b.turnNumber(),b.activeOrdinal(),b.version(),b.combatants(),b.initiative(),b.flows(),effects,b.readyPreparations(),b.triggerFacts(),b.shields(),b.concentrationHolders(),b.environmentZones(),b.suppressionCauses(),b.monsters(),b.saveDamageBatches(),b.monsterRests(),b.meleeControl(),b.observation(), b.handoff());
    }
    private static Combatant member(Battle b,UUID id) {return b.combatants().stream().filter(c -> c.characterId().equals(id)).findFirst().orElseThrow(() -> invalid("S2_SPELL_TARGET"));}
    private static IllegalArgumentException invalid(String code) {return new IllegalArgumentException(code);}
}
