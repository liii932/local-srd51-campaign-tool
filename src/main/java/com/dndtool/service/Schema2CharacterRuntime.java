package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import java.text.Normalizer;
import java.util.*;

import static com.dndtool.module.composition.Schema2CompositionKernel.CLASS_CANTRIPS_TYPE;
import static com.dndtool.module.composition.Schema2CompositionKernel.MAX_PASSIVE_ADVANTAGE_ADJUSTMENT;
import static com.dndtool.module.composition.Schema2CompositionKernel.MAX_PASSIVE_BASE_SCORE;
import static com.dndtool.module.composition.Schema2CompositionKernel.MIN_PASSIVE_BASE_SCORE;
import static com.dndtool.module.composition.Schema2CompositionKernel.STONECUNNING_HISTORY;
import static com.dndtool.module.composition.Schema2CompositionKernel.STONECUNNING_MAX_MULTIPLIER;
import static com.dndtool.module.composition.Schema2CompositionKernel.STONECUNNING_MIN_MULTIPLIER;
import static com.dndtool.service.Schema2FactSyntax.identifier;

/** Typed character state, commands and immutable execution history. */
public final class Schema2CharacterRuntime {
    private Schema2CharacterRuntime() { }

    public static final int MAX_RESOURCES = 32;
    public static final List<String> ABILITIES = List.of("ability.strength", "ability.dexterity", "ability.constitution", "ability.intelligence", "ability.wisdom", "ability.charisma");
    public static final String ROLLED_CHECK = "CHECK_RESOLVED", PASSIVE_CHECK = "PASSIVE_CHECK_RESOLVED";
    public static final String COMBAT_AMMUNITION_SPENT = "COMBAT_AMMUNITION_SPENT";
    public static final String SCENE_DROPPED_ITEM_RECOVERED = "SCENE_DROPPED_ITEM_RECOVERED";
    static final String RANGED_WEAPON_ADJUDICATION = "Ranged weapon attack";
    static final String DROPPED_ITEM_ADJUDICATION = "Recovered in exploration";
    private static final Set<String> KINDS = Set.of("INITIALIZED", "CHARACTER_ADVANCED", "STATISTICS_ADVANCED", "RESOURCE_SPENT", "RESOURCES_RECOVERED", "TIME_ADVANCED", "REST_STARTED", "REST_COMPLETED", "HIT_DIE_SPENT", "REST_ENDED", ROLLED_CHECK, PASSIVE_CHECK, "ITEM_ACQUIRED", "ITEM_REMOVED", "ITEM_EQUIPPED", "ITEM_UNEQUIPPED", "HEALTH_EFFECT_RESOLVED", "DEATH_SAVE_RESOLVED", "COMBAT_DAMAGE_APPLIED", "COMBAT_DEATH_SAVE_RESOLVED", "COMBAT_TIME_ADVANCED", "COMBAT_RESOURCE_SPENT", COMBAT_AMMUNITION_SPENT, SCENE_DROPPED_ITEM_RECOVERED, "COMBAT_HEALING_APPLIED", "COMBAT_ENVIRONMENT_HEALTH", "SPELLBOOK_INITIALIZED", "SPELLBOOK_ADVANCED", "SPELLBOOK_PREPARED");
    private static final Comparator<RuleIdentity> RULE_ORDER = Comparator.comparing(RuleIdentity::moduleKey).thenComparing(RuleIdentity::ruleType).thenComparing(RuleIdentity::ruleKey);
    public static final Comparator<EntryIdentity> SLOT_ORDER = Comparator.comparing(EntryIdentity::rule, RULE_ORDER)
            .thenComparing(EntryIdentity::collectionKey).thenComparing(EntryIdentity::moduleKey).thenComparing(EntryIdentity::entryKey);
    private static final Comparator<ResourceState> RESOURCE_ORDER = Comparator.comparing((ResourceState r) -> r.identity().moduleKey()).thenComparing(r -> r.identity().ruleType()).thenComparing(r -> r.identity().ruleKey());

    public static final int MAX_CLASSES = 20, MAX_HIT_DICE_POOLS = 4, MAX_FEATURES = 64, MAX_FEATS = 20, MAX_GRANTS = 64;
    /** Capacity of one live history window. Version numbers continue across sealed windows. */
    public static final int MAX_HISTORY_CHILD_ROWS = 32768;
    public static final int MAX_EQUIPMENT = 32, MAX_HEALTH_DICE = 20;
    private static final int MAX_CANTRIP_CHOICES = 4, MAX_KNOWN_CANTRIPS = 20;
    private static final Set<String> EQUIPMENT_LOCATIONS = Set.of("CARRIED", "WORN", "MAIN_HAND", "OFF_HAND", "BOTH_HANDS");

    public record EquipmentItem(UUID itemId, RuleIdentity item, String location, UUID groundCombatId, Integer groundX, Integer groundY) {
        public EquipmentItem(UUID itemId,RuleIdentity item,String location) { this(itemId,item,location,null,null,null); }
        public EquipmentItem {
            if (!validUuid(itemId) || !validRule(item, "equipment.item") || location == null || !(EQUIPMENT_LOCATIONS.contains(location)||location.equals("GROUND")))
                throw new IllegalArgumentException("S2_CHARACTER_EQUIPMENT_ITEM");
            if (location.equals("GROUND") ? !validUuid(groundCombatId) || groundX==null || groundY==null
                    || Math.abs((long)groundX)>10000 || Math.abs((long)groundY)>10000
                    : groundCombatId!=null || groundX!=null || groundY!=null) throw new IllegalArgumentException("S2_CHARACTER_EQUIPMENT_ITEM");
        }
    }
    public record HealthState(int temporaryHitPoints, int deathSuccesses, int deathFailures, boolean stable, boolean dead, Long stableRecoveryMinute, Integer stableRecoverySecond) {
        public HealthState(int temporaryHitPoints,int deathSuccesses,int deathFailures,boolean stable,boolean dead,Long stableRecoveryMinute) {
            this(temporaryHitPoints,deathSuccesses,deathFailures,stable,dead,stableRecoveryMinute,stableRecoveryMinute==null?null:0);
        }
        public static final HealthState INITIAL = new HealthState(0, 0, 0, false, false, null);
        public HealthState {
            if ((stableRecoveryMinute==null)!=(stableRecoverySecond==null) || stableRecoverySecond!=null&&(stableRecoverySecond<0||stableRecoverySecond>59)
                    || temporaryHitPoints < 0 || temporaryHitPoints > 65535 || deathSuccesses < 0 || deathSuccesses > 2 || deathFailures < 0 || deathFailures > 2
                    || stableRecoveryMinute != null && (stableRecoveryMinute < 1 || stableRecoveryMinute > 1000000000L))
                throw new IllegalArgumentException("S2_CHARACTER_HEALTH_STATE");
        }
    }
    public record ResourceState(RuleIdentity identity, long current, long maximum, boolean unlimited) { }
    public record ClassLevel(RuleIdentity characterClass, int level) { }
    public record HitDicePool(int sides, int current, int maximum) { }
    public record SubclassState(RuleIdentity characterClass, RuleIdentity subclass, int acquiredAtClassLevel) { }
    public record FeatureState(RuleIdentity feature, RuleIdentity owner, int acquiredAtClassLevel,
            List<RuleIdentity> expertise) {
        public FeatureState(RuleIdentity feature, RuleIdentity owner, int acquiredAtClassLevel) {
            this(feature, owner, acquiredAtClassLevel, List.of());
        }
        public FeatureState { expertise = expertiseChoices(expertise); }
    }
    public record FeatState(RuleIdentity feat, RuleIdentity characterClass, int acquiredAtClassLevel) { }
    public record ProficiencyState(EntryIdentity sourceSlot, RuleIdentity target, int acquiredAtTotalLevel) { }
    public record RestAttempt(RuleIdentity rule, String kind, long startMinute, int hitPointsAtStart,
            long sleepMinutes, long lightMinutes, long strenuousMinutes, String phase, String lastActivity, long consecutiveStrenuousMinutes, boolean interrupted) { }
    public record RestState(long minute, int second, Long lastLongRestEndMinute, Integer lastLongRestEndSecond, RestAttempt active) {
        public RestState(long minute,Long lastLongRestEndMinute,RestAttempt active) { this(minute,0,lastLongRestEndMinute,lastLongRestEndMinute==null?null:0,active); }
        public RestState {
            if(second<0||second>59||(lastLongRestEndMinute==null)!=(lastLongRestEndSecond==null)
                    ||lastLongRestEndSecond!=null&&(lastLongRestEndSecond<0||lastLongRestEndSecond>59)) throw new IllegalArgumentException("S2_CHARACTER_TIME");
        }
        public static final RestState INITIAL = new RestState(0, null, null);
    }
    public record RestInput(String restKind, String activity, long minutes, int hitDieSides,
            Map<Integer, Integer> recoveredHitDice, Map<Integer, Integer> recoveredSpellSlots) {
        public RestInput(String restKind, String activity, long minutes, int hitDieSides, Map<Integer, Integer> recoveredHitDice) {
            this(restKind, activity, minutes, hitDieSides, recoveredHitDice, Map.of());
        }
        public RestInput {
            boolean valid = (restKind == null || restKind.equals("SHORT_REST") || restKind.equals("LONG_REST"))
                    && (activity == null || Set.of("SLEEP", "LIGHT", "STRENUOUS", "NONE").contains(activity))
                    && minutes >= 0 && minutes <= 1440 && (hitDieSides == 0 || Set.of(6, 8, 10, 12).contains(hitDieSides)) && recoveredHitDice != null && recoveredHitDice.size() <= 4;
            var recovered = new TreeMap<Integer, Integer>(); int total = 0;
            if (valid) for (var entry : recoveredHitDice.entrySet()) {
                if (entry.getKey() == null || !Set.of(6, 8, 10, 12).contains(entry.getKey()) || entry.getValue() == null || entry.getValue() < 1 || entry.getValue() > 20) { valid = false; break; }
                recovered.put(entry.getKey(), entry.getValue()); total += entry.getValue();
            }
            if (!valid || total > 20) throw new IllegalArgumentException("S2_CHARACTER_REST_INPUT");
            recoveredHitDice = Collections.unmodifiableMap(recovered);
            if (recoveredSpellSlots == null || recoveredSpellSlots.size() > 5)
                throw new IllegalArgumentException("S2_ARCANE_RECOVERY_CHOICE");
            var slots = new TreeMap<Integer, Integer>();
            for (var entry : recoveredSpellSlots.entrySet()) {
                if (entry.getKey() == null || entry.getKey() < 1 || entry.getKey() > 5
                        || entry.getValue() == null || entry.getValue() < 1 || entry.getValue() > 4)
                    throw new IllegalArgumentException("S2_ARCANE_RECOVERY_CHOICE");
                slots.put(entry.getKey(), entry.getValue());
            }
            recoveredSpellSlots = Collections.unmodifiableMap(slots);
        }
    }
    public record LearnedSpell(RuleIdentity spell, int acquiredAtClassLevel) {
        public LearnedSpell { if (!validRule(spell,"adventure.spell") || acquiredAtClassLevel<1 || acquiredAtClassLevel>5) throw new IllegalArgumentException("S2_SPELLBOOK_STATE"); }
    }
    public record KnownCantrip(RuleIdentity spell, RuleIdentity characterClass, RuleIdentity cantripProfile, int acquiredAtClassLevel) {
        public KnownCantrip {
            if (!validRule(spell, "adventure.spell") || !validRule(characterClass, "character.class")
                    || !validRule(cantripProfile, CLASS_CANTRIPS_TYPE) || acquiredAtClassLevel < 1 || acquiredAtClassLevel > 20)
                throw new IllegalArgumentException("S2_KNOWN_CANTRIP_STATE");
        }
    }
    static final Comparator<KnownCantrip> CANTRIP_ORDER = Comparator.comparing(KnownCantrip::characterClass, RULE_ORDER)
            .thenComparing(KnownCantrip::spell, RULE_ORDER);
    public record SpellbookState(RuleIdentity castingRule, int learnedThroughLevel, List<LearnedSpell> learned,
            List<RuleIdentity> prepared, Long preparedAtRestMinute, Integer preparedAtRestSecond, Long lastArcaneRecoveryDay) {
        public SpellbookState(RuleIdentity castingRule, int learnedThroughLevel, List<LearnedSpell> learned,
                List<RuleIdentity> prepared, Long preparedAtRestMinute, Integer preparedAtRestSecond) {
            this(castingRule, learnedThroughLevel, learned, prepared, preparedAtRestMinute, preparedAtRestSecond, null);
        }
        public SpellbookState {
            if (!validRule(castingRule,"character.wizard_spellcasting") || learnedThroughLevel<1 || learnedThroughLevel>5
                    || learned==null || learned.size()>14 || learned.stream().anyMatch(Objects::isNull)
                    || prepared==null || prepared.size()>15 || prepared.stream().anyMatch(r->!validRule(r,"adventure.spell"))
                    || (preparedAtRestMinute==null)!=(preparedAtRestSecond==null)
                    || preparedAtRestMinute!=null&&(preparedAtRestMinute<0 || preparedAtRestSecond<0 || preparedAtRestSecond>59)
                    || lastArcaneRecoveryDay!=null&&(lastArcaneRecoveryDay<0 || lastArcaneRecoveryDay>1_000_000_000L/1440))
                throw new IllegalArgumentException("S2_SPELLBOOK_STATE");
            learned=List.copyOf(learned); prepared=List.copyOf(prepared);
            if (learned.size()!=4+2*learnedThroughLevel || new HashSet<>(learned.stream().map(LearnedSpell::spell).toList()).size()!=learned.size()
                    || new HashSet<>(prepared).size()!=prepared.size() || prepared.stream().anyMatch(r->!validRule(r,"adventure.spell")))
                throw new IllegalArgumentException("S2_SPELLBOOK_STATE");
        }
    }
    public record SpellbookInput(RuleIdentity castingRule,List<RuleIdentity> learned,List<RuleIdentity> prepared) {
        public SpellbookInput {
            if(!validRule(castingRule,"character.wizard_spellcasting") || learned==null || prepared==null || learned.size()>6 || prepared.size()>15
                    || learned.stream().anyMatch(r->!validRule(r,"adventure.spell")) || prepared.stream().anyMatch(r->!validRule(r,"adventure.spell")))
                throw new IllegalArgumentException("S2_SPELLBOOK_COMMAND");
            learned=learned.stream().sorted(RULE_ORDER).toList(); prepared=prepared.stream().sorted(RULE_ORDER).toList();
            if(new HashSet<>(learned).size()!=learned.size() || new HashSet<>(prepared).size()!=prepared.size()
                    || learned.stream().anyMatch(r->!validRule(r,"adventure.spell")) || prepared.stream().anyMatch(r->!validRule(r,"adventure.spell")))
                throw new IllegalArgumentException("S2_SPELLBOOK_COMMAND");
        }
    }
    public record State(Schema2PreparationIdentity identity, UUID campaignId, UUID characterId, UUID preparationOperationId,
            RuleIdentity characterClass, Map<String, Integer> abilities, int level, int proficiencyBonus,
            long hitPoints, long maximumHitPoints, List<ClassLevel> classes, List<HitDicePool> hitDicePools,
            List<SubclassState> subclasses, List<FeatureState> features, List<FeatState> feats,
            List<ProficiencyState> proficiencies, long version, List<ResourceState> resources, RestState rest,
            List<EquipmentItem> equipment, HealthState health, SpellbookState spellbook, List<KnownCantrip> knownCantrips) {
        public State(Schema2PreparationIdentity identity, UUID campaignId, UUID characterId, UUID preparationOperationId, RuleIdentity characterClass,
                Map<String,Integer> abilities,int level,int proficiencyBonus,long hitPoints,long maximumHitPoints,
                List<ClassLevel> classes,List<HitDicePool> hitDicePools,List<SubclassState> subclasses,List<FeatureState> features,
                List<FeatState> feats,List<ProficiencyState> proficiencies,long version,List<ResourceState> resources,RestState rest,
                List<EquipmentItem> equipment,HealthState health) {
            this(identity,campaignId,characterId,preparationOperationId,characterClass,abilities,level,proficiencyBonus,hitPoints,maximumHitPoints,
                classes,hitDicePools,subclasses,features,feats,proficiencies,version,resources,rest,equipment,health,null,List.of());
        }
        public State(Schema2PreparationIdentity identity, UUID campaignId, UUID characterId, UUID preparationOperationId, RuleIdentity characterClass,
                Map<String, Integer> abilities, int level, int proficiencyBonus, long hitPoints, long maximumHitPoints,
                List<ClassLevel> classes, List<HitDicePool> hitDicePools, List<SubclassState> subclasses, List<FeatureState> features,
                List<FeatState> feats, List<ProficiencyState> proficiencies, long version, List<ResourceState> resources, RestState rest) {
            this(identity, campaignId, characterId, preparationOperationId, characterClass, abilities, level, proficiencyBonus, hitPoints, maximumHitPoints,
                    classes, hitDicePools, subclasses, features, feats, proficiencies, version, resources, rest, List.of(), HealthState.INITIAL);
        }
        public State {
            abilities = Map.copyOf(abilities); classes = List.copyOf(classes); hitDicePools = List.copyOf(hitDicePools);
            subclasses = List.copyOf(subclasses); features = List.copyOf(features); feats = List.copyOf(feats);
            proficiencies = List.copyOf(proficiencies); resources = List.copyOf(resources); equipment = List.copyOf(equipment);
            if (knownCantrips == null || knownCantrips.size() > MAX_KNOWN_CANTRIPS || knownCantrips.stream().anyMatch(Objects::isNull))
                throw new IllegalArgumentException("S2_KNOWN_CANTRIP_STATE");
            knownCantrips = List.copyOf(knownCantrips);
        }
        public int hitDice() { return hitDicePools.stream().mapToInt(HitDicePool::current).sum(); }
        public int maximumHitDice() { return hitDicePools.stream().mapToInt(HitDicePool::maximum).sum(); }
        public List<RuleIdentity> expertise() {
            return features.stream().flatMap(feature -> feature.expertise().stream()).sorted(RULE_ORDER).toList();
        }
    }
    public record GrowthChoices(RuleIdentity subclass, Map<String, Integer> abilityIncreases, RuleIdentity feat,
            Map<EntryIdentity, List<RuleIdentity>> proficiencyChoices, List<RuleIdentity> cantrips,
            RuleIdentity fightingStyle, List<RuleIdentity> expertise) {
        public static final GrowthChoices EMPTY = new GrowthChoices(null, Map.of(), null, Map.of());
        public GrowthChoices(RuleIdentity subclass, Map<String, Integer> abilityIncreases, RuleIdentity feat,
                Map<EntryIdentity, List<RuleIdentity>> proficiencyChoices) {
            this(subclass, abilityIncreases, feat, proficiencyChoices, List.of());
        }
        public GrowthChoices(RuleIdentity subclass, Map<String, Integer> abilityIncreases, RuleIdentity feat,
                Map<EntryIdentity, List<RuleIdentity>> proficiencyChoices, List<RuleIdentity> cantrips) {
            this(subclass, abilityIncreases, feat, proficiencyChoices, cantrips, null);
        }
        public GrowthChoices(RuleIdentity subclass, Map<String, Integer> abilityIncreases, RuleIdentity feat,
                Map<EntryIdentity, List<RuleIdentity>> proficiencyChoices, List<RuleIdentity> cantrips, RuleIdentity fightingStyle) {
            this(subclass, abilityIncreases, feat, proficiencyChoices, cantrips, fightingStyle, List.of());
        }
        public GrowthChoices withFightingStyle(RuleIdentity style) {
            return new GrowthChoices(subclass, abilityIncreases, feat, proficiencyChoices, cantrips, style, expertise);
        }
        public GrowthChoices withExpertise(List<RuleIdentity> choices) {
            return new GrowthChoices(subclass, abilityIncreases, feat, proficiencyChoices, cantrips, fightingStyle, choices);
        }
        public GrowthChoices {
            expertise = expertiseChoices(expertise);
            if (fightingStyle != null && !validRule(fightingStyle, "character.feature"))
                throw new IllegalArgumentException("S2_GROWTH_FIGHTING_STYLE_CHOICE");
            if (abilityIncreases == null || proficiencyChoices == null || subclass != null && !validRule(subclass, "character.subclass")
                    || feat != null && !validRule(feat, "character.feat") || abilityIncreases.size() > 2 || proficiencyChoices.size() > MAX_GRANTS)
                throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
            var increases = new TreeMap<String, Integer>(); int total = 0;
            for (var entry : abilityIncreases.entrySet()) {
                if (entry.getKey() == null || !ABILITIES.contains(entry.getKey()) || entry.getValue() == null || entry.getValue() < 1 || entry.getValue() > 2)
                    throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
                increases.put(entry.getKey(), entry.getValue()); total += entry.getValue();
            }
            if (total != 0 && total != 2 || feat != null && total != 0) throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
            abilityIncreases = Collections.unmodifiableMap(increases);
            var choices = new TreeMap<EntryIdentity, List<RuleIdentity>>(SLOT_ORDER);
            for (var entry : proficiencyChoices.entrySet()) {
                if (!validSlot(entry.getKey()) || entry.getValue() == null || entry.getValue().isEmpty() || entry.getValue().size() > 16)
                    throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
                List<RuleIdentity> targets = new ArrayList<>(entry.getValue());
                for (RuleIdentity target : targets) if (!validProficiency(target)) throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
                targets.sort(RULE_ORDER); if (new HashSet<>(targets).size() != targets.size()) throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
                choices.put(entry.getKey(), List.copyOf(targets));
            }
            if (choices.values().stream().mapToInt(List::size).sum() > MAX_GRANTS) throw new IllegalArgumentException("S2_CHARACTER_CHOICES");
            proficiencyChoices = Collections.unmodifiableMap(choices);
            if (cantrips == null || cantrips.size() > MAX_CANTRIP_CHOICES || cantrips.stream().anyMatch(spell -> !validRule(spell, "adventure.spell"))
                    || new HashSet<>(cantrips).size() != cantrips.size())
                throw new IllegalArgumentException("S2_KNOWN_CANTRIP_CHOICES");
            cantrips = cantrips.stream().sorted(RULE_ORDER).toList();
        }
    }
    private static List<RuleIdentity> expertiseChoices(List<RuleIdentity> expertise) {
        if (expertise == null || expertise.size() > 2 || expertise.stream().anyMatch(target -> !validProficiency(target))
                || new HashSet<>(expertise).size() != expertise.size())
            throw new IllegalArgumentException("S2_ROGUE_EXPERTISE_CHOICES");
        return expertise.stream().sorted(RULE_ORDER).toList();
    }

    public record CheckInput(RuleIdentity rule, String kind, String abilityKey, RuleIdentity proficiency,
            int difficultyClass, boolean advantage, boolean disadvantage, String adjudication, String subject) {
        public static final String GENERAL = "GENERAL", STONEWORK_ORIGIN = "STONEWORK_ORIGIN";

        public CheckInput(RuleIdentity rule, String kind, String abilityKey, RuleIdentity proficiency,
                int difficultyClass, boolean advantage, boolean disadvantage, String adjudication) {
            this(rule, kind, abilityKey, proficiency, difficultyClass, advantage, disadvantage, adjudication, GENERAL);
        }

        public CheckInput {
            boolean valid = validCheckSelection(rule, kind, abilityKey, proficiency)
                    && difficultyClass >= 0 && difficultyClass <= 30 && validAdjudication(adjudication);
            if (!valid || !(GENERAL.equals(subject) || STONEWORK_ORIGIN.equals(subject) && kind.equals("SKILL")
                    && abilityKey.equals("ability.intelligence") && STONECUNNING_HISTORY.equals(proficiency)))
                throw new IllegalArgumentException("S2_CHARACTER_CHECK_INPUT");
        }
    }

    static boolean validCheckSelection(RuleIdentity rule, String kind, String ability, RuleIdentity proficiency) {
        return validRule(rule, "adventure.check") && kind != null && ability != null && ABILITIES.contains(ability)
                && switch (kind) {
                    case "ABILITY" -> proficiency == null;
                    case "SKILL" -> validRule(proficiency, "character.proficiency");
                    case "TOOL" -> Schema2FactSyntax.prefixed(proficiency, "character.tool", "tool");
                    default -> false;
                };
    }

    public record CheckResult(Integer firstD20, Integer secondD20, Integer selectedD20, int abilityModifier,
            int proficiencyBonus, int total, boolean success, boolean effectiveAdvantage, boolean effectiveDisadvantage,
            int baseProficiencyBonus, RuleIdentity stonecunningRule, Integer passiveBaseScore, Integer passiveAdjustment,
            RuleIdentity expertiseRule) {
        public CheckResult(Integer firstD20, Integer secondD20, Integer selectedD20, int abilityModifier,
                int proficiencyBonus, int total, boolean success, boolean effectiveAdvantage, boolean effectiveDisadvantage,
                int baseProficiencyBonus, RuleIdentity stonecunningRule, Integer passiveBaseScore, Integer passiveAdjustment) {
            this(firstD20, secondD20, selectedD20, abilityModifier, proficiencyBonus, total, success, effectiveAdvantage,
                    effectiveDisadvantage, baseProficiencyBonus, stonecunningRule, passiveBaseScore, passiveAdjustment, null);
        }
        public CheckResult(int firstD20, Integer secondD20, int selectedD20, int abilityModifier,
                int proficiencyBonus, int total, boolean success, boolean effectiveAdvantage, boolean effectiveDisadvantage,
                int baseProficiencyBonus, RuleIdentity stonecunningRule) {
            this(firstD20, secondD20, selectedD20, abilityModifier, proficiencyBonus, total, success, effectiveAdvantage,
                    effectiveDisadvantage, baseProficiencyBonus, stonecunningRule, null, null);
        }

        public CheckResult {
            if (abilityModifier < -5 || abilityModifier > 10 || baseProficiencyBonus < 2 || baseProficiencyBonus > 6)
                throw new IllegalArgumentException("S2_CHARACTER_CHECK_RESULT");
            boolean validScore;
            if (passiveBaseScore != null) {
                int advantageDirection = (effectiveAdvantage ? 1 : 0) - (effectiveDisadvantage ? 1 : 0);
                validScore = firstD20 == null && secondD20 == null && selectedD20 == null
                        && passiveBaseScore >= MIN_PASSIVE_BASE_SCORE && passiveBaseScore <= MAX_PASSIVE_BASE_SCORE
                        && passiveAdjustment != null
                        && passiveAdjustment >= Math.min(0, advantageDirection * MAX_PASSIVE_ADVANTAGE_ADJUSTMENT)
                        && passiveAdjustment <= Math.max(0, advantageDirection * MAX_PASSIVE_ADVANTAGE_ADJUSTMENT)
                        && total == passiveBaseScore + passiveAdjustment + abilityModifier + proficiencyBonus;
            } else {
                validScore = passiveAdjustment == null && validD20(firstD20) && validD20(selectedD20)
                        && (secondD20 == null || validD20(secondD20))
                        && total == selectedD20 + abilityModifier + proficiencyBonus;
            }
            if (!validScore)
                throw new IllegalArgumentException("S2_CHARACTER_CHECK_RESULT");
            boolean validProficiency;
            if (stonecunningRule != null) {
                validProficiency = expertiseRule == null && validRule(stonecunningRule, "character.stonecunning")
                        && proficiencyBonus >= baseProficiencyBonus * STONECUNNING_MIN_MULTIPLIER
                        && proficiencyBonus <= baseProficiencyBonus * STONECUNNING_MAX_MULTIPLIER
                        && proficiencyBonus % baseProficiencyBonus == 0;
            } else if (expertiseRule != null) {
                validProficiency = validRule(expertiseRule, "character.feature") && proficiencyBonus == 2 * baseProficiencyBonus;
            } else {
                validProficiency = proficiencyBonus == 0 || proficiencyBonus == baseProficiencyBonus;
            }
            if (!validProficiency)
                throw new IllegalArgumentException("S2_CHARACTER_CHECK_RESULT");
        }

        private static boolean validD20(Integer value) { return value != null && value >= 1 && value <= 20; }
    }

    static int ordinaryCheckProficiency(State state, RuleIdentity proficiency) {
        if (proficiency == null || state.proficiencies().stream().noneMatch(fact -> fact.target().equals(proficiency))) return 0;
        return checkExpertiseSource(state, proficiency) == null ? state.proficiencyBonus() : 2 * state.proficiencyBonus();
    }

    static RuleIdentity checkExpertiseSource(State state, RuleIdentity proficiency) {
        if (proficiency == null) return null;
        return state.features().stream().filter(feature -> feature.expertise().contains(proficiency))
                .map(FeatureState::feature).findFirst().orElse(null);
    }

    public record EquipmentInput(UUID itemId, RuleIdentity item, String location, String adjudication) {
        public EquipmentInput {
            if (!validUuid(itemId) || item != null && !validRule(item, "equipment.item") || location != null && !EQUIPMENT_LOCATIONS.contains(location) || !validAdjudication(adjudication))
                throw new IllegalArgumentException("S2_CHARACTER_EQUIPMENT_INPUT");
        }
    }
    public record HealthInput(RuleIdentity rule, RuleIdentity effect, String temporaryChoice, String adjudication) {
        public HealthInput {
            if (!validRule(rule, "adventure.health") || effect != null && !validRule(effect, "adventure.vital_effect")
                    || temporaryChoice != null && !Set.of("KEEP", "REPLACE").contains(temporaryChoice) || !validAdjudication(adjudication))
                throw new IllegalArgumentException("S2_CHARACTER_HEALTH_INPUT");
        }
    }
    public record HealthResult(List<Integer> dice, Integer deathD20, Integer recoveryD4, int rolledAmount, int appliedAmount) {
        public HealthResult {
            if (dice == null || dice.size() > MAX_HEALTH_DICE || dice.stream().anyMatch(value -> value == null || value < 1 || value > 12)
                    || deathD20 != null && (deathD20 < 1 || deathD20 > 20) || recoveryD4 != null && (recoveryD4 < 1 || recoveryD4 > 4)
                    || rolledAmount < 0 || appliedAmount < 0)
                throw new IllegalArgumentException("S2_CHARACTER_HEALTH_RESULT");
            dice = List.copyOf(dice);
        }
    }
    /** Causal reference to the sole combat owner; never accepted as a public character command. */
    public record CombatInput(UUID combatId, UUID combatOperationId, UUID frameKey, UUID actorId,
            int damageAmount, boolean critical, int secondsAdvanced) {
        public CombatInput(UUID combatId,UUID combatOperationId,UUID frameKey,UUID actorId,int damageAmount,boolean critical) {
            this(combatId,combatOperationId,frameKey,actorId,damageAmount,critical,0);
        }
        public CombatInput {
            if (!validUuid(combatId) || !validUuid(combatOperationId) || !validUuid(frameKey) || !validUuid(actorId)
                    || damageAmount < 0 || damageAmount > 65535 || secondsAdvanced<0 || secondsAdvanced>28800) throw new IllegalArgumentException("S2_CHARACTER_COMBAT_INPUT");
        }
    }
    public record Command(String kind, RuleIdentity resource, long amount, String recoveryTrigger, String hpChoice,
            RuleIdentity targetClass, GrowthChoices growthChoices, RestInput restInput, CheckInput checkInput,
            EquipmentInput equipmentInput, HealthInput healthInput, CombatInput combatInput, SpellbookInput spellbookInput) {
        public Command(String kind, RuleIdentity resource,long amount,String recoveryTrigger,String hpChoice,
                RuleIdentity targetClass,GrowthChoices growthChoices,RestInput restInput,CheckInput checkInput,
                EquipmentInput equipmentInput,HealthInput healthInput,CombatInput combatInput) {
            this(kind,resource,amount,recoveryTrigger,hpChoice,targetClass,growthChoices,restInput,checkInput,equipmentInput,healthInput,combatInput,null);
        }
        public static Command spellbook(String kind,SpellbookInput input) { return new Command(kind,null,0,null,null,null,GrowthChoices.EMPTY,null,null,null,null,null,input); }
        public Command(String kind, RuleIdentity resource, long amount, String recoveryTrigger, String hpChoice,
                RuleIdentity targetClass, GrowthChoices growthChoices, RestInput restInput, CheckInput checkInput,
                EquipmentInput equipmentInput, HealthInput healthInput) {
            this(kind, resource, amount, recoveryTrigger, hpChoice, targetClass, growthChoices, restInput, checkInput,
                    equipmentInput, healthInput, null);
        }
        public Command(String kind, RuleIdentity resource, long amount, String recoveryTrigger, String hpChoice, RuleIdentity targetClass, GrowthChoices growthChoices, RestInput restInput, CheckInput checkInput) {
            this(kind, resource, amount, recoveryTrigger, hpChoice, targetClass, growthChoices, restInput, checkInput, null, null);
        }
        public Command(String kind, RuleIdentity resource, long amount, String recoveryTrigger, String hpChoice, RuleIdentity targetClass, GrowthChoices growthChoices, RestInput restInput) {
            this(kind, resource, amount, recoveryTrigger, hpChoice, targetClass, growthChoices, restInput, null);
        }
        public Command(String kind, RuleIdentity resource, long amount, String recoveryTrigger, String hpChoice, RuleIdentity targetClass, GrowthChoices growthChoices) {
            this(kind, resource, amount, recoveryTrigger, hpChoice, targetClass, growthChoices, null);
        }
        public Command(String kind, RuleIdentity resource, long amount, String recoveryTrigger, String hpChoice) {
            this(kind, resource, amount, recoveryTrigger, hpChoice, null, GrowthChoices.EMPTY, null);
        }
        public Command {
            boolean valid = kind != null && amount >= 0 && amount <= 1000000 && growthChoices != null;
            if (valid) valid = switch (kind) {
                case "INITIALIZED" -> resource == null && amount == 0 && recoveryTrigger == null && hpChoice == null && targetClass == null && growthChoices.feat() == null && growthChoices.abilityIncreases().isEmpty();
                case "CHARACTER_ADVANCED" -> resource == null && amount == 0 && recoveryTrigger == null && ("FIXED_AVERAGE".equals(hpChoice) || "SERVER_ROLL".equals(hpChoice)) && validRule(targetClass, "character.class");
                case "STATISTICS_ADVANCED" -> resource == null && amount == 0 && recoveryTrigger == null && ("FIXED_AVERAGE".equals(hpChoice) || "SERVER_ROLL".equals(hpChoice)) && targetClass == null && growthChoices.equals(GrowthChoices.EMPTY);
                case "RESOURCE_SPENT", "COMBAT_RESOURCE_SPENT" -> validRule(resource, "character.resource") && amount >= 1 && recoveryTrigger == null && hpChoice == null && targetClass == null && growthChoices.equals(GrowthChoices.EMPTY);
                case "RESOURCES_RECOVERED" -> resource == null && amount == 0 && ("SHORT_REST".equals(recoveryTrigger) || "LONG_REST".equals(recoveryTrigger)) && hpChoice == null && targetClass == null && growthChoices.equals(GrowthChoices.EMPTY);
                default -> false;
            };
            if (restKind(kind)) {
                valid = resource == null && amount == 0 && recoveryTrigger == null && hpChoice == null && targetClass == null && GrowthChoices.EMPTY.equals(growthChoices) && restInput != null;
                if (valid) valid = switch (kind) {
                    case "REST_STARTED" -> restInput.restKind() != null && restInput.activity() == null && restInput.minutes() == 0 && restInput.hitDieSides() == 0 && restInput.recoveredHitDice().isEmpty();
                    case "TIME_ADVANCED" -> restInput.restKind() == null && restInput.activity() != null && restInput.minutes() >= 1 && restInput.hitDieSides() == 0 && restInput.recoveredHitDice().isEmpty();
                    case "REST_COMPLETED" -> restInput.restKind() == null && restInput.activity() == null && restInput.minutes() == 0 && restInput.hitDieSides() == 0;
                    case "HIT_DIE_SPENT" -> restInput.restKind() == null && restInput.activity() == null && restInput.minutes() == 0 && restInput.hitDieSides() != 0 && restInput.recoveredHitDice().isEmpty();
                    case "REST_ENDED" -> restInput.restKind() == null && restInput.activity() == null && restInput.minutes() == 0 && restInput.hitDieSides() == 0 && restInput.recoveredHitDice().isEmpty();
                    default -> false;
                };
                if (restInput != null && !"REST_COMPLETED".equals(kind)) valid &= restInput.recoveredSpellSlots().isEmpty();
            } else valid &= restInput == null;
            if (checkKind(kind)) valid = resource == null && amount == 0 && recoveryTrigger == null && hpChoice == null
                    && targetClass == null && GrowthChoices.EMPTY.equals(growthChoices) && restInput == null && checkInput != null;
            else valid &= checkInput == null;
            if (equipmentKind(kind) || COMBAT_AMMUNITION_SPENT.equals(kind) || SCENE_DROPPED_ITEM_RECOVERED.equals(kind)) {
                valid = resource == null && amount == 0 && recoveryTrigger == null && hpChoice == null && targetClass == null
                        && GrowthChoices.EMPTY.equals(growthChoices) && restInput == null && checkInput == null && equipmentInput != null && healthInput == null;
                if (valid) valid = switch (kind) {
                    case "ITEM_ACQUIRED" -> equipmentInput.item() != null && "CARRIED".equals(equipmentInput.location());
                    case "ITEM_EQUIPPED" -> equipmentInput.item() == null && equipmentInput.location() != null && !equipmentInput.location().equals("CARRIED");
                    case "ITEM_REMOVED", "ITEM_UNEQUIPPED" -> equipmentInput.item() == null && equipmentInput.location() == null;
                    case COMBAT_AMMUNITION_SPENT -> equipmentInput.item() != null && "CARRIED".equals(equipmentInput.location())
                            && RANGED_WEAPON_ADJUDICATION.equals(equipmentInput.adjudication());
                    case SCENE_DROPPED_ITEM_RECOVERED -> equipmentInput.item() != null && "CARRIED".equals(equipmentInput.location())
                            && DROPPED_ITEM_ADJUDICATION.equals(equipmentInput.adjudication());
                    default -> false;
                };
            } else valid &= equipmentInput == null;
            if (healthKind(kind)) valid = resource == null && amount == 0 && recoveryTrigger == null && hpChoice == null && targetClass == null
                    && GrowthChoices.EMPTY.equals(growthChoices) && restInput == null && checkInput == null && equipmentInput == null && healthInput != null
                    && (Set.of("HEALTH_EFFECT_RESOLVED","COMBAT_ENVIRONMENT_HEALTH").contains(kind) ? healthInput.effect() != null : healthInput.effect() == null && healthInput.temporaryChoice() == null);
            else valid &= healthInput == null;
            if (combatKind(kind)) valid &= combatInput != null && (!healthKind(kind)
                    ? healthInput == null && combatInput.damageAmount() == 0 && !combatInput.critical()
                    : healthInput != null && (kind.equals("COMBAT_ENVIRONMENT_HEALTH") ? healthInput.effect()!=null && !combatInput.critical() : healthInput.effect() == null && healthInput.temporaryChoice() == null))
                    && (!kind.equals("COMBAT_DEATH_SAVE_RESOLVED") || combatInput.damageAmount() == 0 && !combatInput.critical());
            else valid &= combatInput == null;
            if (combatInput != null) valid &= kind.equals("COMBAT_TIME_ADVANCED")
                    ? combatInput.secondsAdvanced()>=1 && combatInput.secondsAdvanced()<=28800 && combatInput.damageAmount()==0 && !combatInput.critical()
                    : combatInput.secondsAdvanced()==0;
            if (spellbookKind(kind)) valid = resource==null && amount==0 && recoveryTrigger==null && hpChoice==null && targetClass==null
                    && GrowthChoices.EMPTY.equals(growthChoices) && restInput==null && checkInput==null && equipmentInput==null && healthInput==null
                    && combatInput==null && spellbookInput!=null;
            else valid &= spellbookInput==null;
            if (!valid) throw new IllegalArgumentException("S2_CHARACTER_COMMAND");
        }
    }
    public record Event(UUID operationId, String requestDigest, Command command, Integer hitDieRoll, State before, State after, CheckResult checkResult, HealthResult healthResult) {
        public Event(UUID operationId, String requestDigest, Command command, Integer hitDieRoll, State before, State after, CheckResult checkResult) {
            this(operationId, requestDigest, command, hitDieRoll, before, after, checkResult, null);
        }
        public Event(UUID operationId, String requestDigest, Command command, Integer hitDieRoll, State before, State after) {
            this(operationId, requestDigest, command, hitDieRoll, before, after, null);
        }
        public String kind() { return command.kind(); }
    }
    // This cost is derived only by appending a typed event. External lists and database reads
    // always start without a supplied cost, and full validation independently sums the events.
    static final class CharacterEvents extends HistorySequence<Event> {
        private final long remaining;

        CharacterEvents(History previous, Event event) {
            super(previous == null ? List.of() : previous.events(), event);
            remaining = (previous == null ? MAX_HISTORY_CHILD_ROWS : previous.remainingRows()) - retainedRows(event);
        }
    }

    public record History(State current, List<Event> events) {
        public History { events = HistorySequence.snapshot(events); }
        public long remainingRows() {
            if (events instanceof CharacterEvents measured) return measured.remaining;
            long rows = MAX_HISTORY_CHILD_ROWS;
            for (Event event : HistorySequence.active(events)) rows -= retainedRows(event);
            return rows;
        }
    }

    // Each version has one entry in a Java List. The replay budget bounds actual work separately.
    public static boolean versionFits(long version, int advances) {
        return version >= 0 && advances >= 0 && version < Integer.MAX_VALUE - (long) advances;
    }

    private static long retainedRows(Event event) {
        return stateRows(event.before(), event.after()) + eventRows(event);
    }

    public static void checkCandidateCapacity(History previous, State candidate) { checkCandidateCapacity(previous, candidate, null); }
    public static void checkCandidateCapacity(History previous, State candidate, Command command) {
        validateState(candidate);
        long rows = stateRows(previous == null ? null : previous.current(), candidate)
                + (command == null ? MAX_GRANTS + MAX_CANTRIP_CHOICES + 6 : commandRows(command));
        require(rows <= (previous == null ? MAX_HISTORY_CHILD_ROWS : previous.remainingRows()));
    }

    // State header plus combat and health inputs. Rest, HP and stability are scalar header facts.
    public static final long CLOCK_ROWS = 3;
    public static long pickupRows(State state) { return CLOCK_ROWS + state.equipment().size(); }

    static void checkCombatCapacity(History history, int clocks, int pickups, int possibleRolls) {
        require(clocks >= 0 && pickups >= 0 && possibleRolls >= 0);
        State state = history.current();
        long variable = pickupRows(state) + state.resources().size() + MAX_HEALTH_DICE;
        require(CLOCK_ROWS * clocks + pickupRows(state) * pickups + variable * possibleRolls <= history.remainingRows());
    }

    /** The predecessor already owns every equal collection. A changed collection replaces the entire field. */
    private static long stateRows(State prior, State state) {
        long rows = 1;
        if (prior == null || !state.classes().equals(prior.classes())) rows += state.classes().size();
        if (prior == null || !state.hitDicePools().equals(prior.hitDicePools())) rows += state.hitDicePools().size();
        if (prior == null || !state.subclasses().equals(prior.subclasses())) rows += state.subclasses().size();
        if (prior == null || !state.features().equals(prior.features())) {
            rows += state.features().size();
            for (var feature : state.features()) rows += feature.expertise().size();
        }
        if (prior == null || !state.feats().equals(prior.feats())) rows += state.feats().size();
        if (prior == null || !state.proficiencies().equals(prior.proficiencies())) rows += state.proficiencies().size();
        if (prior == null || !state.resources().equals(prior.resources())) rows += state.resources().size();
        if (prior == null || !state.equipment().equals(prior.equipment())) rows += state.equipment().size();
        if (prior == null || !state.knownCantrips().equals(prior.knownCantrips())) rows += state.knownCantrips().size();
        if (state.spellbook() != null && (prior == null || !state.spellbook().equals(prior.spellbook())))
            rows += state.spellbook().learned().size() + state.spellbook().prepared().size();
        return rows;
    }
    private static long commandRows(Command command) {
        return command.growthChoices().abilityIncreases().size() + command.growthChoices().cantrips().size()
                + (command.growthChoices().fightingStyle() == null ? 0 : 1) + command.growthChoices().expertise().size()
                + command.growthChoices().proficiencyChoices().values().stream().mapToInt(List::size).sum()
                + (command.restInput() == null ? 0 : command.restInput().recoveredHitDice().size() + command.restInput().recoveredSpellSlots().size())
                + (command.checkInput() == null ? 0 : 1) + (command.equipmentInput() == null ? 0 : 1)
                + (command.healthInput() == null ? 0 : 1 + MAX_HEALTH_DICE) + (command.combatInput() == null ? 0 : 1)
                + (command.spellbookInput() == null ? 0 : 1 + command.spellbookInput().learned().size() + command.spellbookInput().prepared().size());
    }
    private static long eventRows(Event event) { return commandRows(event.command()) - (event.healthResult() == null ? 0 : MAX_HEALTH_DICE - event.healthResult().dice().size()); }
    public static void validate(History history) {
        validate(history, null, 0, new HashSet<>(), (event, profileUnchanged) -> { });
    }

    @FunctionalInterface
    interface EventCheck {
        void verify(Event event, boolean profileUnchanged);
    }

    static void validate(History history, History checked, int shared, Set<UUID> operations, EventCheck check) {
        require(history != null && versionFits(history.events().size() - 1L, 0));
        State previous = shared == 0 ? null : history.events().get(shared - 1).after();
        int archived = HistorySequence.archivedSize(history.events());
        // A cut preserves operation ownership but starts a fresh window. A sibling in the same
        // window refunds only the discarded suffix.
        long remaining = checked != null && HistorySequence.sameArchive(checked.events(), history.events())
                ? checked.remainingRows() : MAX_HISTORY_CHILD_ROWS;
        if (checked != null) {
            for (int i = shared; i < checked.events().size(); i++) {
                Event discarded = checked.events().get(i);
                operations.remove(discarded.operationId());
                remaining += retainedRows(discarded);
            }
        }
        for (int i = shared; i < history.events().size(); i++) {
            Event event = history.events().get(i);
            require(event != null && Objects.equals(previous, event.before()));
            boolean profileUnchanged = validateEvent(event, previous);
            require(operations.add(event.operationId()));
            previous = event.after();
            // Acquisition IDs inherit operation uniqueness across the entire history.
            if (event.kind().equals("ITEM_ACQUIRED")) require(event.operationId().equals(event.command().equipmentInput().itemId()));
            if (i >= archived) remaining -= retainedRows(event);
            require(remaining >= 0);
            check.verify(event, profileUnchanged);
        }
        require(previous.equals(history.current()));
    }
    public static boolean spellbookKind(String kind) { return kind!=null && Set.of("SPELLBOOK_INITIALIZED","SPELLBOOK_ADVANCED","SPELLBOOK_PREPARED").contains(kind); }
    public static boolean checkKind(String kind) { return ROLLED_CHECK.equals(kind) || PASSIVE_CHECK.equals(kind); }
    public static boolean restKind(String kind) { return kind != null && Set.of("REST_STARTED", "TIME_ADVANCED", "REST_COMPLETED", "HIT_DIE_SPENT", "REST_ENDED").contains(kind); }
    public static boolean equipmentKind(String kind) { return kind != null && Set.of("ITEM_ACQUIRED", "ITEM_REMOVED", "ITEM_EQUIPPED", "ITEM_UNEQUIPPED").contains(kind); }
    public static boolean combatKind(String kind) { return kind != null && Set.of("COMBAT_DAMAGE_APPLIED", "COMBAT_DEATH_SAVE_RESOLVED", "COMBAT_TIME_ADVANCED", "COMBAT_RESOURCE_SPENT", COMBAT_AMMUNITION_SPENT, SCENE_DROPPED_ITEM_RECOVERED, "COMBAT_HEALING_APPLIED", "COMBAT_ENVIRONMENT_HEALTH").contains(kind); }
    public static boolean healthKind(String kind) { return kind != null && Set.of("HEALTH_EFFECT_RESOLVED", "DEATH_SAVE_RESOLVED", "COMBAT_DAMAGE_APPLIED", "COMBAT_DEATH_SAVE_RESOLVED", "COMBAT_TIME_ADVANCED", "COMBAT_HEALING_APPLIED", "COMBAT_ENVIRONMENT_HEALTH").contains(kind); }
    private static boolean advancement(String kind) { return kind.equals("CHARACTER_ADVANCED") || kind.equals("STATISTICS_ADVANCED"); }
    public static void validateEvent(Event event) {
        validateEvent(event, null);
    }
    private static boolean validateEvent(Event event, State verifiedPredecessor) {
        require(event != null && event.command() != null); uuid(event.operationId());
        require(Schema2FactSyntax.digest(event.requestDigest()) && KINDS.contains(event.kind()));
        State after = event.after(), before = event.before();
        Command command = event.command();
        boolean profileUnchanged = validateState(after, verifiedPredecessor);
        require(checkKind(event.kind()) == (event.checkResult() != null));
        require(healthKind(event.kind()) == (event.healthResult() != null));
        require(!Set.of(after.identity().runId(), after.identity().snapshotId(), after.campaignId(), after.characterId(), after.preparationOperationId()).contains(event.operationId()));
        if (before == null) require(event.kind().equals("INITIALIZED") && after.version() == 0 && after.level() == 1 && event.hitDieRoll() == null && after.equipment().isEmpty() && after.health().equals(HealthState.INITIAL) && after.spellbook()==null);
        else {
            if (before != verifiedPredecessor) validateState(before);
            require(!event.kind().equals("INITIALIZED") && sameRoot(before, after) && before.characterClass().equals(after.characterClass()) && after.version() == before.version() + 1);
            if (!advancement(event.kind())) require(before.knownCantrips().equals(after.knownCantrips()));
            if (!equipmentKind(event.kind()) && !Set.of("COMBAT_DAMAGE_APPLIED","COMBAT_ENVIRONMENT_HEALTH",COMBAT_AMMUNITION_SPENT,SCENE_DROPPED_ITEM_RECOVERED).contains(event.kind())) require(before.equipment().equals(after.equipment()));
            if (!healthKind(event.kind()) && !Set.of("TIME_ADVANCED", "REST_COMPLETED", "HIT_DIE_SPENT").contains(event.kind())) require(before.health().equals(after.health()));
            boolean arcaneRecovery = command.restInput() != null && !command.restInput().recoveredSpellSlots().isEmpty();
            if (arcaneRecovery) {
                require(event.kind().equals("REST_COMPLETED") && before.spellbook() != null && after.spellbook() != null
                        && before.rest().active() != null && before.rest().active().kind().equals("SHORT_REST")
                        && before.rest().active().phase().equals("IN_PROGRESS") && !before.rest().active().interrupted()
                        && before.rest().minute() - before.rest().active().startMinute() >= 60
                        && after.rest().active() != null && after.rest().active().phase().equals("SPENDING_HIT_DICE"));
                long day = before.rest().minute() / 1440;
                require(!Objects.equals(before.spellbook().lastArcaneRecoveryDay(), day)
                        && Objects.equals(after.spellbook().lastArcaneRecoveryDay(), day)
                        && before.spellbook().equals(withArcaneRecoveryDay(after.spellbook(), before.spellbook().lastArcaneRecoveryDay())));
            } else if (!spellbookKind(event.kind())) require(Objects.equals(before.spellbook(),after.spellbook()));
            if (spellbookKind(event.kind())) {
                require(event.hitDieRoll()==null && before.rest().active()==null && after.spellbook()!=null
                        && sameCore(before,withSpellbook(after,after.version(),before.spellbook())) && before.hitPoints()==after.hitPoints()
                        && sameRestExceptMinute(before.rest(),after.rest()) && after.rest().minute()>=before.rest().minute()
                        && Objects.equals(before.spellbook()==null?null:before.spellbook().lastArcaneRecoveryDay(), after.spellbook().lastArcaneRecoveryDay()));
            } else if (advancement(event.kind())) {
                require(before.rest().equals(after.rest()));
                require(after.level() == before.level() + 1 && after.features().containsAll(before.features()) && after.feats().containsAll(before.feats()) && after.subclasses().containsAll(before.subclasses()) && after.proficiencies().containsAll(before.proficiencies())
                        && after.knownCantrips().containsAll(before.knownCantrips()));
                RuleIdentity target = command.targetClass() == null ? before.characterClass() : command.targetClass();
                Map<RuleIdentity, Integer> old = new HashMap<>(); before.classes().forEach(value -> old.put(value.characterClass(), value.level()));
                for (ClassLevel value : after.classes()) require(value.level() == old.getOrDefault(value.characterClass(), 0) + (value.characterClass().equals(target) ? 1 : 0));
                require(after.classes().stream().map(ClassLevel::characterClass).toList().containsAll(old.keySet()));
                require(event.hitDieRoll() == null || event.hitDieRoll() >= 1 && event.hitDieRoll() <= 20);
                require("SERVER_ROLL".equals(command.hpChoice()) == (event.hitDieRoll() != null));
                if (event.kind().equals("STATISTICS_ADVANCED")) require(before.abilities().equals(after.abilities()) && before.classes().size() == after.classes().size());
            } else if (event.kind().equals("COMBAT_RESOURCE_SPENT")) {
                require(event.hitDieRoll() == null && before.rest().active() == null && before.rest().equals(after.rest())
                        && before.hitPoints() == after.hitPoints() && before.health().equals(after.health())
                        && sameCoreExceptResources(before, after));
                require(before.resources().size() == after.resources().size()); boolean spent = false;
                for (int i = 0; i < before.resources().size(); i++) {
                    ResourceState old = before.resources().get(i), next = after.resources().get(i);
                    if (old.identity().equals(command.resource())) {
                        require(!spent && old.identity().equals(next.identity()) && !old.unlimited() && !next.unlimited()
                                && old.maximum() == next.maximum() && old.current() >= command.amount()
                                && next.current() == old.current() - command.amount()); spent = true;
                    } else require(old.equals(next));
                }
                require(spent);
            } else if (COMBAT_AMMUNITION_SPENT.equals(event.kind())) {
                EquipmentInput spent = command.equipmentInput();
                require(event.hitDieRoll() == null && before.rest().active() == null && before.hitPoints() > 0
                        && command.combatInput().actorId().equals(before.characterId())
                        && before.equipment().contains(new EquipmentItem(spent.itemId(), spent.item(), spent.location()))
                        && Schema2CombatEquipmentFacts.spendAmmunition(before, spent.itemId()).equals(after));
            } else if (SCENE_DROPPED_ITEM_RECOVERED.equals(event.kind())) {
                var cause = command.combatInput();
                var input = command.equipmentInput();
                var dropped = Schema2CombatEquipmentFacts.droppedItem(before, cause.combatId(), input.itemId());
                require(event.hitDieRoll() == null && cause.actorId().equals(before.characterId())
                        && cause.frameKey().equals(input.itemId()) && input.item().equals(dropped.item())
                        && Schema2CombatEquipmentFacts.recoverDroppedItem(before, cause.combatId(), input.itemId()).equals(after));
            } else if (equipmentKind(event.kind()) || healthKind(event.kind())) {
                require(event.hitDieRoll() == null && before.rest().active() == null && (profileUnchanged || sameCore(before, after)));
                if (equipmentKind(event.kind())) require(before.hitPoints() == after.hitPoints() && before.health().equals(after.health())
                        && after.rest().minute() >= before.rest().minute() && sameRestExceptMinute(before.rest(), after.rest()));
                else {
                    require(event.kind().equals("COMBAT_TIME_ADVANCED") || before.rest().equals(after.rest())); HealthResult result = event.healthResult();
                    require((event.kind().equals("DEATH_SAVE_RESOLVED") || event.kind().equals("COMBAT_DEATH_SAVE_RESOLVED")) ? result.deathD20() != null
                            && (event.kind().equals("COMBAT_DEATH_SAVE_RESOLVED") ? result.dice().size() <= 1 && result.dice().stream().allMatch(d -> d <= 4) : result.dice().isEmpty())
                            : result.deathD20() == null && (result.recoveryD4() == null
                                || event.kind().equals("COMBAT_DAMAGE_APPLIED") && result.dice().isEmpty()
                                && before.hitPoints() > 0 && after.hitPoints() == 0 && after.health().stable()));
                }
            } else if (checkKind(event.kind())) {
                require(event.hitDieRoll() == null && before.rest().active() == null && before.equals(withVersion(after, before.version())));
                CheckInput input = command.checkInput(); CheckResult result = event.checkResult();
                require(PASSIVE_CHECK.equals(event.kind()) == (result.passiveBaseScore() != null));
                if (ROLLED_CHECK.equals(event.kind())) {
                    require((result.effectiveAdvantage() != result.effectiveDisadvantage()) == (result.secondD20() != null));
                    int selected = result.secondD20() == null ? result.firstD20() : result.effectiveAdvantage()
                            ? Math.max(result.firstD20(), result.secondD20()) : Math.min(result.firstD20(), result.secondD20());
                    require(result.selectedD20() == selected);
                }
                require(result.stonecunningRule() == null
                        ? result.proficiencyBonus() == ordinaryCheckProficiency(before, input.proficiency())
                            && Objects.equals(result.expertiseRule(), checkExpertiseSource(before, input.proficiency()))
                        : input.subject().equals(CheckInput.STONEWORK_ORIGIN)
                            && result.proficiencyBonus() >= ordinaryCheckProficiency(before, input.proficiency()));
                require(result.abilityModifier() == Math.floorDiv(before.abilities().get(input.abilityKey()) - 10, 2)
                        && result.baseProficiencyBonus() == before.proficiencyBonus() && result.success() == (result.total() >= input.difficultyClass()));
            } else if (restKind(event.kind())) {
                require(before.abilities().equals(after.abilities()) && before.level() == after.level() && before.classes().equals(after.classes()) && before.subclasses().equals(after.subclasses()) && before.features().equals(after.features()) && before.feats().equals(after.feats()) && before.proficiencies().equals(after.proficiencies()));
                require(event.kind().equals("HIT_DIE_SPENT") ? event.hitDieRoll() != null && event.hitDieRoll() >= 1 && event.hitDieRoll() <= command.restInput().hitDieSides() : event.hitDieRoll() == null);
            } else require(before.rest().equals(after.rest()) && before.abilities().equals(after.abilities()) && before.level() == after.level() && before.proficiencyBonus() == after.proficiencyBonus()
                    && before.hitPoints() == after.hitPoints() && before.maximumHitPoints() == after.maximumHitPoints() && before.classes().equals(after.classes()) && before.hitDicePools().equals(after.hitDicePools())
                    && before.subclasses().equals(after.subclasses()) && before.features().equals(after.features()) && before.feats().equals(after.feats()) && before.proficiencies().equals(after.proficiencies()) && event.hitDieRoll() == null);
        }
        return profileUnchanged;
    }
    private static boolean sameCore(State before, State after) {
        return before.equals(new State(after.identity(), after.campaignId(), after.characterId(), after.preparationOperationId(), after.characterClass(),
                after.abilities(), after.level(), after.proficiencyBonus(), before.hitPoints(), after.maximumHitPoints(), after.classes(), after.hitDicePools(),
                after.subclasses(), after.features(), after.feats(), after.proficiencies(), before.version(), after.resources(), before.rest(), before.equipment(), before.health(), after.spellbook(), after.knownCantrips()));
    }
    private static boolean sameCoreExceptResources(State before, State after) {
        return before.equals(new State(after.identity(), after.campaignId(), after.characterId(), after.preparationOperationId(), after.characterClass(),
                after.abilities(), after.level(), after.proficiencyBonus(), after.hitPoints(), after.maximumHitPoints(), after.classes(), after.hitDicePools(),
                after.subclasses(), after.features(), after.feats(), after.proficiencies(), before.version(), before.resources(), after.rest(), after.equipment(), after.health(), after.spellbook(), after.knownCantrips()));
    }
    public static SpellbookState withArcaneRecoveryDay(SpellbookState book, Long day) {
        return new SpellbookState(book.castingRule(), book.learnedThroughLevel(), book.learned(), book.prepared(),
                book.preparedAtRestMinute(), book.preparedAtRestSecond(), day);
    }
    private static boolean sameRestExceptMinute(RestState before, RestState after) {
        return before.second()==after.second() && Objects.equals(before.lastLongRestEndMinute(), after.lastLongRestEndMinute())
                && Objects.equals(before.lastLongRestEndSecond(),after.lastLongRestEndSecond()) && Objects.equals(before.active(), after.active());
    }
    private static State withVersion(State state, long version) {
        return new State(state.identity(), state.campaignId(), state.characterId(), state.preparationOperationId(), state.characterClass(), state.abilities(),
                state.level(), state.proficiencyBonus(), state.hitPoints(), state.maximumHitPoints(), state.classes(), state.hitDicePools(), state.subclasses(),
                state.features(), state.feats(), state.proficiencies(), version, state.resources(), state.rest(), state.equipment(), state.health(), state.spellbook(), state.knownCantrips());
    }
    public static State withSpellbook(State s,long version,SpellbookState book) {
        return new State(s.identity(),s.campaignId(),s.characterId(),s.preparationOperationId(),s.characterClass(),s.abilities(),s.level(),s.proficiencyBonus(),s.hitPoints(),s.maximumHitPoints(),s.classes(),s.hitDicePools(),s.subclasses(),s.features(),s.feats(),s.proficiencies(),version,s.resources(),s.rest(),s.equipment(),s.health(),book,s.knownCantrips());
    }
    private static void validateState(State state) {
        validateState(state, null);
    }

    /** Only an already verified predecessor can carry its profile. Check every field except
     * version, time and health for equality, regardless of the command's declared kind. */
    private static boolean validateState(State state, State verifiedPredecessor) {
        require(state != null && state.identity() != null);
        require(versionFits(state.version(), 0) && state.hitPoints() >= 0 && state.hitPoints() <= state.maximumHitPoints());
        require(state.health() != null && state.equipment().size() <= MAX_EQUIPMENT);
        RestState rest = state.rest(); require(rest != null && rest.minute() >= 0 && rest.minute() <= 1000000000L && (rest.lastLongRestEndMinute() == null || rest.lastLongRestEndMinute() >= 0 && rest.lastLongRestEndMinute() <= rest.minute()));
        require(state.spellbook() == null || state.spellbook().lastArcaneRecoveryDay() == null
                || state.spellbook().lastArcaneRecoveryDay() <= rest.minute() / 1440);
        if (rest.active() != null) {
            RestAttempt attempt = rest.active(); require(validRule(attempt.rule(), "adventure.rest") && Set.of("SHORT_REST", "LONG_REST").contains(attempt.kind()) && attempt.startMinute() >= 0 && attempt.startMinute() <= rest.minute()
                    && attempt.hitPointsAtStart() >= 0 && attempt.hitPointsAtStart() <= 65535 && attempt.sleepMinutes() >= 0 && attempt.lightMinutes() >= 0 && attempt.strenuousMinutes() >= 0
                    && attempt.sleepMinutes() <= 1000000000L && attempt.lightMinutes() <= 1000000000L && attempt.strenuousMinutes() <= 1000000000L
                    && attempt.sleepMinutes() + attempt.lightMinutes() + attempt.strenuousMinutes() <= rest.minute() - attempt.startMinute()
                    && (attempt.lastActivity() == null || Set.of("SLEEP", "LIGHT", "STRENUOUS").contains(attempt.lastActivity())) && attempt.consecutiveStrenuousMinutes() >= 0 && attempt.consecutiveStrenuousMinutes() <= attempt.strenuousMinutes()
                    && ("IN_PROGRESS".equals(attempt.phase()) || "SPENDING_HIT_DICE".equals(attempt.phase()) && "SHORT_REST".equals(attempt.kind())));
        }
        HealthState health = state.health();
        if (health.dead()) require(state.hitPoints() == 0 && health.deathSuccesses() == 0 && health.deathFailures() == 0 && !health.stable() && health.stableRecoveryMinute() == null);
        else if (state.hitPoints() > 0) require(health.deathSuccesses() == 0 && health.deathFailures() == 0 && !health.stable() && health.stableRecoveryMinute() == null);
        else if (health.stable()) require(health.deathSuccesses() == 0 && health.deathFailures() == 0 && health.stableRecoveryMinute() != null && (health.stableRecoveryMinute() > rest.minute() || health.stableRecoveryMinute()==rest.minute() && health.stableRecoverySecond()>rest.second()));
        else require(health.stableRecoveryMinute() == null);
        if (verifiedPredecessor != null && verifiedPredecessor.equipment().equals(state.equipment())
                && sameCore(verifiedPredecessor, state)) return true;
        uuid(state.campaignId()); uuid(state.characterId()); uuid(state.preparationOperationId());
        require(new HashSet<>(List.of(state.identity().runId(), state.identity().snapshotId(), state.campaignId(), state.characterId(), state.preparationOperationId())).size() == 5);
        require(validRule(state.characterClass(), "character.class"));
        String previousItem = null; int worn = 0, mainHand = 0, offHand = 0;
        for (EquipmentItem item : state.equipment()) {
            require(item != null && (previousItem == null || previousItem.compareTo(item.itemId().toString()) < 0)); previousItem = item.itemId().toString();
            if (item.location().equals("WORN")) worn++;
            if (Set.of("MAIN_HAND", "BOTH_HANDS").contains(item.location())) mainHand++;
            if (Set.of("OFF_HAND", "BOTH_HANDS").contains(item.location())) offHand++;
        }
        require(worn <= 1 && mainHand <= 1 && offHand <= 1);
        require(state.abilities().keySet().equals(Set.copyOf(ABILITIES)) && state.abilities().values().stream().allMatch(value -> value != null && value >= 1 && value <= 30));
        require(state.level() >= 1 && state.level() <= 20 && state.proficiencyBonus() == 2 + (state.level() - 1) / 4 && state.maximumHitPoints() >= 1 && state.maximumHitPoints() <= 65535
                && state.resources().size() <= MAX_RESOURCES && !state.classes().isEmpty() && state.classes().size() <= MAX_CLASSES
                && !state.hitDicePools().isEmpty() && state.hitDicePools().size() <= MAX_HIT_DICE_POOLS && state.subclasses().size() <= MAX_CLASSES && state.features().size() <= MAX_FEATURES && state.feats().size() <= MAX_FEATS && state.proficiencies().size() <= MAX_GRANTS);
        Map<RuleIdentity, Integer> levels = new HashMap<>(); RuleIdentity previousClass = null; int total = 0;
        for (ClassLevel value : state.classes()) { require(value != null && validRule(value.characterClass(), "character.class") && value.level() >= 1 && value.level() <= 20 && (previousClass == null || RULE_ORDER.compare(previousClass, value.characterClass()) < 0)); levels.put(value.characterClass(), value.level()); previousClass = value.characterClass(); total += value.level(); }
        require(total == state.level() && levels.containsKey(state.characterClass()));
        KnownCantrip previousCantrip = null;
        for (KnownCantrip cantrip : state.knownCantrips()) {
            require(cantrip.acquiredAtClassLevel() <= levels.getOrDefault(cantrip.characterClass(), 0)
                    && (previousCantrip == null || CANTRIP_ORDER.compare(previousCantrip, cantrip) < 0));
            previousCantrip = cantrip;
        }
        int previousSides = 0, maximumDice = 0;
        for (HitDicePool pool : state.hitDicePools()) { require(pool != null && Set.of(6, 8, 10, 12).contains(pool.sides()) && pool.sides() > previousSides && pool.maximum() >= 1 && pool.maximum() <= 20 && pool.current() >= 0 && pool.current() <= pool.maximum()); previousSides = pool.sides(); maximumDice += pool.maximum(); }
        require(maximumDice == total);
        Map<RuleIdentity, RuleIdentity> subclassOwners = new HashMap<>(); previousClass = null;
        for (SubclassState value : state.subclasses()) { require(value != null && validRule(value.characterClass(), "character.class") && validRule(value.subclass(), "character.subclass") && levels.containsKey(value.characterClass()) && value.acquiredAtClassLevel() >= 1 && value.acquiredAtClassLevel() <= levels.get(value.characterClass()) && (previousClass == null || RULE_ORDER.compare(previousClass, value.characterClass()) < 0) && subclassOwners.putIfAbsent(value.subclass(), value.characterClass()) == null); previousClass = value.characterClass(); }
        RuleIdentity previous = null;
        for (FeatureState value : state.features()) { require(value != null && validRule(value.feature(), "character.feature") && value.owner() != null && (validRule(value.owner(), "character.class") || validRule(value.owner(), "character.subclass"))); RuleIdentity owner = value.owner().ruleType().equals("character.class") ? value.owner() : subclassOwners.get(value.owner()); require(owner != null && levels.containsKey(owner) && value.acquiredAtClassLevel() >= 1 && value.acquiredAtClassLevel() <= levels.get(owner) && (previous == null || RULE_ORDER.compare(previous, value.feature()) < 0)); previous = value.feature(); }
        previous = null;
        for (FeatState value : state.feats()) { require(value != null && validRule(value.feat(), "character.feat") && validRule(value.characterClass(), "character.class") && levels.containsKey(value.characterClass()) && value.acquiredAtClassLevel() >= 1 && value.acquiredAtClassLevel() <= levels.get(value.characterClass()) && (previous == null || RULE_ORDER.compare(previous, value.feat()) < 0)); previous = value.feat(); }
        ProficiencyState previousGrant = null;
        for (ProficiencyState value : state.proficiencies()) { require(value != null && validProficiencySourceSlot(value.sourceSlot()) && validProficiency(value.target()) && value.acquiredAtTotalLevel() >= 1 && value.acquiredAtTotalLevel() <= state.level()); if (previousGrant != null) { int compare = SLOT_ORDER.compare(previousGrant.sourceSlot(), value.sourceSlot()); require(compare < 0 || compare == 0 && RULE_ORDER.compare(previousGrant.target(), value.target()) < 0); } previousGrant = value; }
        ResourceState previousResource = null;
        for (ResourceState resource : state.resources()) { require(resource != null && validRule(resource.identity(), "character.resource") && resource.current() >= 0 && resource.maximum() >= 0 && resource.maximum() <= 1000000 && resource.current() <= resource.maximum() && (!resource.unlimited() || resource.current() == 0 && resource.maximum() == 0)); require(previousResource == null || RESOURCE_ORDER.compare(previousResource, resource) < 0); previousResource = resource; }
        return false;
    }
    private static boolean validProficiency(RuleIdentity target) { return validRule(target, "character.proficiency") || validRule(target, "character.tool"); }
    private static boolean validProficiencySourceSlot(EntryIdentity slot) {
        if (validSlot(slot)) return true;
        return slot != null && slot.rule() != null && Set.of("character.race", "character.subrace", "character.background", "character.class").contains(slot.rule().ruleType())
                && validRule(slot.rule(), slot.rule().ruleType()) && "proficiency_grants".equals(slot.collectionKey())
                && identifier(slot.moduleKey()) && identifier(slot.entryKey());
    }
    private static boolean validSlot(EntryIdentity slot) {
        return slot != null && validRule(slot.rule(), "character.class_progression") && Set.of("starting_proficiencies", "multiclass_proficiencies").contains(slot.collectionKey())
                && identifier(slot.moduleKey()) && identifier(slot.entryKey());
    }
    private static boolean validRule(RuleIdentity identity, String type) {
        String prefix = switch (type) {
            case "character.resource" -> "resource";
            case "character.class_progression" -> "progression";
            case "character.subclass" -> "subclass";
            case "character.feature" -> "feature";
            case "character.feat" -> "feat";
            case "character.proficiency" -> "proficiency";
            case "adventure.rest" -> "rest";
            case "adventure.check" -> "check";
            case "equipment.item" -> "item";
            case "adventure.health" -> "health";
            case "adventure.vital_effect" -> "vital_effect";
            default -> null;
        };
        return prefix == null ? Schema2FactSyntax.rule(identity, type)
                : Schema2FactSyntax.prefixed(identity, type, prefix);
    }
    private static boolean validAdjudication(String value) {
        if (value == null || !Normalizer.isNormalized(value, Normalizer.Form.NFC)
                || value.isBlank() || value.codePointCount(0, value.length()) > 500) return false;
        for (int index = 0; index < value.length();) {
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) { if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) return false; }
            else if (Character.isLowSurrogate(unit)) return false;
            int point = value.codePointAt(index);
            if (point < 0x20 || point >= 0x7f && point <= 0x9f) return false;
            index += Character.charCount(point);
        }
        return true;
    }
    public static boolean validUuid(UUID value) { return value != null && value.version() == 4 && value.variant() == 2; }
    private static void uuid(UUID value) { require(validUuid(value)); }
    private static void require(boolean valid) { if (!valid) throw new Schema2RuntimeFactsException("S2_CHARACTER_RUNTIME_CORRUPT"); }

    private static boolean sameRoot(State before, State after) {
        return before.identity().equals(after.identity()) && before.campaignId().equals(after.campaignId())
                && before.characterId().equals(after.characterId()) && before.preparationOperationId().equals(after.preparationOperationId());
    }
}
