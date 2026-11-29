import com.dndtool.module.composition.ProductionRuleArtifact;
import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.service.Schema2ChannelDivinityRules;
import com.dndtool.service.Schema2CharacterCheckRules;
import com.dndtool.service.Schema2CharacterEquipmentRules;
import com.dndtool.service.Schema2CharacterHealthRules;
import com.dndtool.service.Schema2CharacterProgressionRules;
import com.dndtool.service.Schema2CharacterRestRules;
import com.dndtool.service.Schema2CharacterRuntime.CheckInput;
import com.dndtool.service.Schema2CharacterRuntime.Command;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentInput;
import com.dndtool.service.Schema2CharacterRuntime.FeatureState;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CharacterRuntime.ResourceState;
import com.dndtool.service.Schema2CharacterRuntime.RestInput;
import com.dndtool.service.Schema2CharacterRuntime.SpellbookInput;
import com.dndtool.service.Schema2CharacterRuntime.State;
import com.dndtool.service.Schema2CombatRules;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.Schema2FeatureSupport;
import com.dndtool.service.Schema2InitialCharacterPlanService.InitialPlan;
import com.dndtool.service.Schema2ObservationRules;
import com.dndtool.service.Schema2PreparationIdentity;
import com.dndtool.service.Schema2SpellRules;
import com.dndtool.service.Schema2WizardSpellbookRules;
import com.dndtool.service.storage.BundledCampaignRules;
import com.dndtool.service.storage.CampaignData;
import com.dndtool.service.storage.CampaignDomainCodec;
import com.dndtool.service.storage.CampaignDomainCommands;
import com.dndtool.service.storage.CampaignDomainData;
import com.dndtool.service.storage.CampaignGroupCheck;
import com.dndtool.service.storage.CampaignContestCheck;
import com.dndtool.service.storage.CampaignJson;
import com.dndtool.service.storage.CampaignParticipationData;
import com.dndtool.service.storage.CampaignRuleContext;
import com.dndtool.service.storage.CampaignSpaceCommands;
import com.dndtool.service.storage.CampaignSpaceData;
import com.dndtool.service.storage.CampaignStorageService;
import com.dndtool.service.storage.PlayerCandidateFactory;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

import static com.dndtool.module.composition.Schema2CompositionKernel.*;
import com.dndtool.service.Schema2CombatState.Battle;
import com.dndtool.service.Schema2CombatState.CastInput;
import com.dndtool.service.Schema2CombatState.ContestSkill;
import com.dndtool.service.Schema2CombatState.Cover;
import com.dndtool.service.Schema2CombatState.Deployment;
import com.dndtool.service.Schema2CombatState.HandSlot;
import com.dndtool.service.Schema2CombatState.HealingAllocation;
import com.dndtool.service.Schema2CombatState.Kind;
import com.dndtool.service.Schema2CombatState.MeleeInput;
import com.dndtool.service.Schema2CombatState.MonsterDeployment;
import com.dndtool.service.Schema2CombatState.ObservationCellInput;
import com.dndtool.service.Schema2CombatState.OpeningGroup;
import com.dndtool.service.Schema2CombatState.OpeningInput;
import com.dndtool.service.Schema2CombatState.Position;
import com.dndtool.service.Schema2CombatState.Resolution;
import com.dndtool.service.Schema2CombatState.Roll;
import com.dndtool.service.Schema2CombatState.SneakAttackEvidence;
import com.dndtool.service.Schema2CombatState.SneakAttackStatus;

/** Authored expectations for the SRD 5.1 runtime combinations. */
public final class BundledSrd51Scenarios {
    private static final Map<String, Integer> ARRAY = Map.of("ability.strength", 15, "ability.dexterity", 14,
            "ability.constitution", 13, "ability.intelligence", 12, "ability.wisdom", 10, "ability.charisma", 8);

    private final CampaignRuleContext rules;

    private BundledSrd51Scenarios(CampaignRuleContext rules) {
        this.rules = rules;
    }

    public static void main(String[] args) {
        ModuleScenario.run(args, Map.ofEntries(
                scenario("standard-bundle-identity", BundledSrd51Scenarios::verifyStandardBundleIdentity),
                scenario("class-templates", BundledSrd51Scenarios::verifyClassTemplates),
                scenario("fighter-growth", BundledSrd51Scenarios::verifyFighterGrowth),
                scenario("fighter-defense", BundledSrd51Scenarios::verifyFighterDefense),
                scenario("fighter-action-surge", BundledSrd51Scenarios::verifyFighterActionSurge),
                scenario("rogue-expertise", suite -> suite.verifyRogueExpertise(10)),
                scenario("rogue-expertise-variant", suite -> suite.verifyRogueExpertise(12)),
                scenario("rogue-cunning-action", BundledSrd51Scenarios::verifyRogueCunningAction),
                scenario("rogue-sneak-attack", BundledSrd51Scenarios::verifyRogueSneakAttack),
                scenario("rogue-sneak-attack-off-turn", BundledSrd51Scenarios::verifyOffTurnSneakAttack),
                scenario("hill-dwarf-toughness", BundledSrd51Scenarios::verifyHillDwarfToughness),
                scenario("hill-dwarf-toughness-author-edit", BundledSrd51Scenarios::verifyHillDwarfToughnessAuthorEdit),
                scenario("alternate-skill-disabled", BundledSrd51Scenarios::verifyAlternateSkillDisabled),
                scenario("alternate-skill-enabled", BundledSrd51Scenarios::verifyAlternateSkillEnabled),
                scenario("melee-control", checks -> checks.verifyMeleeControl(1)),
                scenario("melee-control-variant", checks -> checks.verifyMeleeControl(2)),
                scenario("contest-check", checks -> checks.verifyContestCheck(1, "INITIATOR_WINS")),
                scenario("contest-check-variant", checks -> checks.verifyContestCheck(2, "UNCHANGED")),
                scenario("group-check", checks -> checks.verifyGroupCheck(1, 2, 2, true)),
                scenario("group-check-variant", checks -> checks.verifyGroupCheck(2, 3, 3, false)),
                scenario("passive-check", checks -> checks.verifyPassiveChecks(10, 5)),
                scenario("passive-check-variant", checks -> checks.verifyPassiveChecks(12, 3)),
                scenario("stonecunning", BundledSrd51Scenarios::verifyStonecunning),
                scenario("stonecunning-variant", BundledSrd51Scenarios::verifyStonecunningVariant),
                scenario("fighter-extra-attack", BundledSrd51Scenarios::verifyFighterExtraAttack),
                scenario("cleric-turn-undead", BundledSrd51Scenarios::verifyClericTurnUndead),
                scenario("cleric-preserve-life", BundledSrd51Scenarios::verifyClericPreserveLife),
                scenario("cleric-preserve-life-construct", suite -> suite.verifyPreserveLifeMonsterTargets(true)),
                scenario("wizard-spellbook", BundledSrd51Scenarios::verifyWizardSpellbook),
                scenario("equipment-profiles", BundledSrd51Scenarios::verifyEquipmentProfiles),
                scenario("plate-armor", BundledSrd51Scenarios::verifyPlateArmor),
                scenario("dwarf-heavy-armor-speed", BundledSrd51Scenarios::verifyDwarfHeavyArmorSpeed),
                scenario("dwarf-speed-author-edit", BundledSrd51Scenarios::verifyDwarfSpeedAuthorEdit),
                scenario("heavy-armor-policy-author-edit", BundledSrd51Scenarios::verifyHeavyArmorPolicyAuthorEdit),
                scenario("weapon-damage", BundledSrd51Scenarios::verifyWeaponDamage),
                scenario("melee-knockout", suite -> suite.verifyMeleeKnockout(true)),
                scenario("melee-knockout-disabled", suite -> suite.verifyMeleeKnockout(false)),
                scenario("scene-withdrawal", BundledSrd51Scenarios::verifySceneWithdrawal),
                scenario("ranged-weapons", suite -> suite.verifyRangedWeapons(false)),
                scenario("ranged-weapons-variant", suite -> suite.verifyRangedWeapons(true)),
                scenario("monster-melee", suite -> suite.verifyMonsterMelee(false)),
                scenario("monster-melee-variant", suite -> suite.verifyMonsterMelee(true)),
                scenario("wolf-bite", suite -> suite.verifyWolfBite(11, Schema2CombatState.OnHitOutcome.SAVE_SUCCEEDED)),
                scenario("wolf-bite-variant", suite -> suite.verifyWolfBite(12, Schema2CombatState.OnHitOutcome.PRONE_APPLIED)),
                scenario("monster-turn-movement", BundledSrd51Scenarios::verifyMonsterTurnMovement),
                scenario("monster-breath-profile", BundledSrd51Scenarios::verifyMonsterBreathProfile),
                scenario("observer-hiding", BundledSrd51Scenarios::verifyObserverHiding),
                scenario("surprise-initiative", BundledSrd51Scenarios::verifySurpriseInitiative),
                scenario("rule-origins", BundledSrd51Scenarios::verifyRuleOrigins),
                scenario("wizard-evocation", BundledSrd51Scenarios::verifyWizardEvocation),
                scenario("wizard-sculpt-spells", BundledSrd51Scenarios::verifyWizardSculptSpells),
                scenario("wizard-shield-reaction", BundledSrd51Scenarios::verifyWizardShieldReaction),
                scenario("burning-hands", BundledSrd51Scenarios::verifyBurningHands),
                scenario("known-combat-cantrips", BundledSrd51Scenarios::verifyKnownCombatCantrips)));
    }

    private static Map.Entry<String, Consumer<CampaignRuleContext>> scenario(String id, Consumer<BundledSrd51Scenarios> check) {
        return Map.entry(id, rules -> check.accept(new BundledSrd51Scenarios(rules)));
    }

    private void verifyStandardBundleIdentity() {
        var delivered = BundledCampaignRules.projection();
        assertEquals(delivered.members(), rules.projection().members());
        assertEquals(delivered.compositionSha256(), rules.projection().compositionSha256());

        var originals = BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD);
        var core = originals.get(0);
        var characters = originals.get(1);
        var magic = originals.get(2);
        var house = originals.get(3);
        expectCompositionRejection("missing character dependency", "S2_DEPENDENCY_MISSING", List.of(core, magic, house));
        expectCompositionRejection("magic before its character dependency", "S2_LOAD_ORDER", List.of(core, magic, characters, house));
        expectCompositionRejection("duplicate house module", "S2_DUPLICATE_MODULE", List.of(core, characters, magic, house, house));
    }

    private static void expectCompositionRejection(String selection, String code, List<ProductionRuleArtifact> originals) {
        try {
            ProductionSchema2Projection.compose(originals);
        } catch (Schema2Exception rejected) {
            assertEquals(Stage.GRAPH, rejected.diagnostic().stage());
            assertEquals(code, rejected.diagnostic().code());
            System.out.printf("REJECT %s (%s)%n", selection, code);
            return;
        }
        throw new AssertionError("Expected composition rejection for " + selection);
    }

    private void verifyClassTemplates() {
        var growth = new Schema2CharacterProgressionRules();
        for (String characterClass : List.of("fighter", "cleric", "wizard", "rogue")) {
            var plan = rules.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(), characterClass, "custom_artisan");
            State state = growth.initial(rules.projection(), plan, UUID.randomUUID(), ARRAY, rules.initialChoices(characterClass));
            expectNumber(switch (characterClass) { case "fighter" -> 11; case "cleric", "rogue" -> 9; default -> 7; }, state.maximumHitPoints());
            expectNumber(1, state.level());
            expectNumber(2, state.proficiencyBonus());
            assertEquals(rules.rule("character.class", "class." + characterClass), state.characterClass());
            assertTrue(plan.character().grants().stream().anyMatch(grant ->
                    grant.target().equals(rules.rule("character.tool", "tool.smith_tools"))));
            expectNumber(characterClass.equals("cleric") ? 1 : 0, state.subclasses().size());
            if (characterClass.equals("fighter")) {
                var defense = rules.rule("character.feature", "feature.fighter_defense");
                var secondWind = (FinalFeature) find("character.feature", "feature.fighter_second_wind");
                expectNumber(24, secondWind.definition().sourcePage());
                assertEquals(FeatureKind.FEATURE, secondWind.definition().kind());
                assertEquals(FeatureExecution.AUTOMATIC, secondWind.definition().executionMode());
                assertEquals(FIGHTER_SECOND_WIND_ALGORITHM, secondWind.definition().executionAlgorithm());
                assertEquals(List.of(new FeatureState(defense, state.characterClass(), 1),
                        new FeatureState(secondWind.identity(), state.characterClass(), 1)), state.features());
                var resource = rules.rule("character.resource", "resource.fighter.second_wind");
                assertEquals(List.of(new ResourceState(resource, 1, 1, false)), state.resources());
                assertTrue(rules.metadata().catalog().stream().anyMatch(row ->
                        row.key().equals(secondWind.identity().ruleKey()) && row.executable()));
            }
        }
        var acolyte = rules.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(), "class.cleric", "background.acolyte");
        expectNumber(4, acolyte.character().grants().size());
        rejection(() -> rules.initialChoices("bard"));
    }

    private void verifyFighterGrowth() {
        var material = rules.projection();
        var growth = new Schema2CharacterProgressionRules();
        RuleIdentity fighter = rules.rule("character.class", "class.fighter");
        var plan = initialPlan("fighter");
        State state = fighterAtLevelFour(growth, plan);
        expectNumber(36, state.maximumHitPoints());
        expectNumber(15, state.abilities().get("ability.constitution"));
        var critical = (FinalFeature) find("character.feature", "feature.champion_improved_critical");
        expectNumber(25, critical.definition().sourcePage());
        assertEquals(CHAMPION_IMPROVED_CRITICAL_ALGORITHM, critical.definition().executionAlgorithm());
        assertEquals(FeatureExecution.AUTOMATIC, critical.definition().executionMode());
        var surge = rules.rule("character.feature", "feature.fighter_action_surge");
        var defense = rules.rule("character.feature", "feature.fighter_defense");
        var secondWind = rules.rule("character.feature", "feature.fighter_second_wind");
        assertEquals(List.of(new FeatureState(critical.identity(), rules.rule("character.subclass", "subclass.champion"), 3),
                new FeatureState(surge, fighter, 2), new FeatureState(defense, fighter, 1),
                new FeatureState(secondWind, fighter, 1)), state.features());
        assertTrue(rules.metadata().catalog().stream().anyMatch(row -> row.key().equals(critical.identity().ruleKey()) && row.executable()));
        expectRejection("taking the first wizard level with Intelligence 12", "S2_GROWTH_PREREQUISITE",
                () -> growth.prepareAdvance(material, plan, state, rules.rule("character.class", "class.wizard"),
                        5, "FIXED_AVERAGE", GrowthChoices.EMPTY));
        expectNumber(4, state.level());
    }

    private void verifyRogueExpertise(int passiveBase) {
        var material = rules.projection();
        var rogue = rules.rule("character.class", "class.rogue");
        var progression = (FinalClassProgression) find("character.class_progression", "progression.rogue");
        assertEquals(rogue, progression.definition().ownerClass());
        expectNumber(8, progression.definition().hitDieSides());
        expectNumber(2, progression.definition().supportedMaximumLevel());
        var expertise = (FinalFeature) find("character.feature", "feature.rogue_expertise");
        assertEquals(rogue, expertise.definition().owner());
        expectNumber(1, expertise.definition().level());
        expectNumber(39, expertise.definition().sourcePage());
        assertEquals(FeatureKind.FEATURE, expertise.definition().kind());
        assertEquals(FeatureExecution.CHOICE, expertise.definition().executionMode());
        assertEquals("SRD_2014_ROGUE_EXPERTISE_V1", expertise.definition().executionAlgorithm());

        var candidates = rules.rule("catalog.proficiency_set", "proficiency_set.rogue_skills");
        var namedSkills = List.of("acrobatics", "athletics", "deception", "insight", "intimidation", "investigation",
                "perception", "performance", "persuasion", "sleight_of_hand", "stealth");
        assertEquals(namedSkills.stream().map(key -> rules.rule("character.proficiency", "proficiency.skill." + key)).toList(),
                material.projection().entries().stream().filter(FinalEntry::enabled).map(FinalEntry::entry)
                        .filter(row -> candidates.equals(row.identity().rule())).map(Entry::target)
                        .sorted(Comparator.comparing(RuleIdentity::ruleKey)).toList());

        var skillKeys = List.of("acrobatics", "investigation", "perception", "stealth");
        var skills = skillKeys.stream().map(key -> rules.rule("character.proficiency", "proficiency.skill." + key)).toList();
        var acrobatics = skills.getFirst();
        var perception = skills.get(2);
        var stealth = skills.getLast();
        var tools = rules.rule("character.tool", "tool.thieves_tools");
        var skillSlot = new EntryIdentity(progression.identity(), "starting_proficiencies", "srd51_characters", "skills");
        var chosen = new GrowthChoices(null, Map.of(), null, Map.of(skillSlot, skills));
        var growth = new Schema2CharacterProgressionRules();
        var plan = initialPlan("rogue");
        State first = growth.initial(material, plan, UUID.randomUUID(), ARRAY, chosen.withExpertise(List.of(perception, stealth)));
        assertEquals(List.of(perception, stealth), first.expertise());
        var sneakAttack = rules.rule("character.feature", "feature.rogue_sneak_attack");
        assertEquals(List.of(new FeatureState(expertise.identity(), rogue, 1, List.of(perception, stealth)),
                new FeatureState(sneakAttack, rogue, 1)), first.features());
        expectNumber(1, first.maximumHitDice());
        expectNumber(8, first.hitDicePools().getFirst().sides());
        expectNumber(9, first.maximumHitPoints());
        expectNumber(2, first.proficiencyBonus());
        var expectedProficiencies = new HashSet<>(skills);
        for (String key : List.of("armor.light", "save.dexterity", "save.intelligence", "weapon.simple", "weapon.hand_crossbow",
                "weapon.longsword", "weapon.rapier", "weapon.shortsword", "weapon.dagger", "weapon.mace", "weapon.shortbow"))
            expectedProficiencies.add(rules.rule("character.proficiency", "proficiency." + key));
        expectedProficiencies.add(tools);
        expectedProficiencies.add(rules.rule("character.tool", "tool.smith_tools"));
        assertEquals(expectedProficiencies, Set.copyOf(first.proficiencies().stream().map(row -> row.target()).toList()));

        verifySkillResult(plan, first, skillCheck("ability.dexterity", "stealth", 16, CheckInput.GENERAL), 2, 4, 16, true, null);
        verifySkillResult(plan, first, skillCheck("ability.dexterity", "acrobatics", 16, CheckInput.GENERAL), 2, 2, 14, false, null);
        var checks = new Schema2CharacterCheckRules();
        var passive = checks.resolvePassive(checks.prepare(material, plan, first, perceptionCheck("PASSIVE_CHECK_RESOLVED", false, false)));
        expectNumber(4, passive.proficiencyBonus());
        expectNumber(passiveBase + 4, passive.total());
        assertEquals(null, passive.selectedD20());

        var toolCheck = new Command("CHECK_RESOLVED", null, 0, null, null, null, GrowthChoices.EMPTY, null,
                new CheckInput(rules.checkRule(), "TOOL", "ability.dexterity", tools, 16, false, false,
                        "The DM checks careful work using the actual tool."));
        State secondRogue = growth.initial(material, plan, UUID.randomUUID(), ARRAY, chosen.withExpertise(List.of(tools, acrobatics)));
        expectRejection("checking with unprepared thieves’ tools", "S2_CHECK_TOOL_UNAVAILABLE",
                () -> checks.prepare(material, plan, secondRogue, toolCheck));
        State prepared = acquireAndEquip(secondRogue, UUID.randomUUID(), "thieves_tools", "MAIN_HAND");
        verifySkillResult(plan, prepared, toolCheck, 2, 4, 16, true, null);
        verifyRogueCreationChoices(skills, stealth, tools);
    }

    private void verifyRogueCreationChoices(List<RuleIdentity> skills, RuleIdentity stealth, RuleIdentity tools) {
        var campaign = new CheckParty(rules);
        var input = fields("name", "Rogue", "kind", "PC", "classKey", "rogue", "backgroundKey", "custom_artisan");
        var skillKeys = new JsonArray();
        skills.stream().map(RuleIdentity::ruleKey).forEach(skillKeys::add);
        input.add("skillKeys", skillKeys);
        var first = campaign.state;
        expectRejection("omitting the Expertise selections", "S2_ROGUE_EXPERTISE_CHOICES", () -> campaign.apply("character-create", input));
        for (String invalid : List.of(stealth.ruleKey(), "proficiency.skill.performance", "tool.smith_tools")) {
            var expertiseKeys = new JsonArray();
            expertiseKeys.add(stealth.ruleKey());
            expertiseKeys.add(invalid);
            input.add("expertiseKeys", expertiseKeys);
            expectRejection("selecting an ineligible Expertise option", "S2_ROGUE_EXPERTISE_CHOICES",
                    () -> campaign.apply("character-create", input));
        }
        var expertiseKeys = new JsonArray();
        expertiseKeys.add(stealth.ruleKey());
        expertiseKeys.add(tools.ruleKey());
        input.add("expertiseKeys", expertiseKeys);
        var tooFew = input.deepCopy();
        tooFew.getAsJsonArray("skillKeys").remove(0);
        expectRejection("selecting three starting skills", "S2_ROGUE_SKILL_CHOICES", () -> campaign.apply("character-create", tooFew));
        assertEquals(first, campaign.state);
        campaign.apply("character-create", input);
        var created = campaign.state.characters().getFirst().history().current();
        expectNumber(2, created.expertise().size());
        assertEquals(Set.of(stealth, tools), Set.copyOf(created.expertise()));
    }

    private void verifyRogueCunningAction() {
        var material = rules.projection();
        UUID campaign = UUID.randomUUID(), rogue = UUID.randomUUID(), guard = UUID.randomUUID();
        var preparation = Schema2PreparationIdentity.random();
        var plan = rules.initialPlan(campaign, rogue, preparation, "rogue", "acolyte");
        var guardPlan = rules.initialPlan(campaign, guard, preparation, "fighter", "acolyte");
        var stealth = rules.rule("character.proficiency", "proficiency.skill.stealth");
        var perception = rules.rule("character.proficiency", "proficiency.skill.perception");
        var skills = List.of("acrobatics", "investigation", "perception", "stealth").stream()
                .map(key -> rules.rule("character.proficiency", "proficiency.skill." + key)).toList();
        var progression = rules.rule("character.class_progression", "progression.rogue");
        var slot = new EntryIdentity(progression, "starting_proficiencies", "srd51_characters", "skills");
        var choices = new GrowthChoices(null, Map.of(), null, Map.of(slot, skills)).withExpertise(List.of(perception, stealth));
        var growth = new Schema2CharacterProgressionRules();
        State first = growth.initial(material, plan, UUID.randomUUID(), ARRAY, choices);
        State armedGuard = acquireAndEquip(initial(guardPlan, "fighter"), UUID.randomUUID(), "longsword", "MAIN_HAND");
        var opponent = new Schema2CombatRules.Context(material, guardPlan, armedGuard);
        var combat = new Schema2CombatRules();
        var rookieRoster = Map.of(rogue, new Schema2CombatRules.Context(material, plan, first), guard, opponent);
        var rookieBattle = startBattle(combat, UUID.randomUUID(), campaign, rookieRoster, rogue, guard);
        var dash = Schema2CombatState.Command.action(Kind.CUNNING_DASH, rogue);
        expectRejection("using Cunning Action before acquiring it", "S2_CUNNING_ACTION_UNAVAILABLE",
                () -> meleeStep(combat, rookieRoster, rookieBattle, dash, List.of()));

        State second = growth.advance(material, growth.prepareAdvance(material, plan, first, first.characterClass(), 2,
                "FIXED_AVERAGE", GrowthChoices.EMPTY), null);
        var feature = (FinalFeature) find("character.feature", "feature.rogue_cunning_action");
        expectNumber(2, feature.definition().level());
        expectNumber(40, feature.definition().sourcePage());
        assertEquals(FeatureKind.FEATURE, feature.definition().kind());
        assertEquals(FeatureExecution.AUTOMATIC, feature.definition().executionMode());
        assertEquals("SRD_2014_ROGUE_CUNNING_ACTION_V1", feature.definition().executionAlgorithm());
        assertEquals(new FeatureState(feature.identity(), first.characterClass(), 2), second.features().getFirst());
        assertEquals(first.features(), second.features().subList(1, second.features().size()));
        assertEquals(first.expertise(), second.expertise());
        expectNumber(15, second.maximumHitPoints());
        expectNumber(2, second.maximumHitDice());
        expectRejection("advancing the Rogue to level 3", "S2_GROWTH_LEVEL_UNSUPPORTED", () ->
                growth.prepareAdvance(material, plan, second, first.characterClass(), 3, "FIXED_AVERAGE", GrowthChoices.EMPTY));

        var roster = Map.of(rogue, new Schema2CombatRules.Context(material, plan, second), guard, opponent);
        verifyRogueDash(combat, roster, campaign, rogue, guard);
        verifyRogueDashAndShortbow(combat, roster, campaign, rogue, guard);
        verifyRogueDisengageAndHide(combat, roster, campaign, rogue, guard);
    }

    private static void verifyRogueDash(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            UUID campaign, UUID rogue, UUID guard) {
        UUID scene = UUID.randomUUID();
        var opened = startBattle(combat, scene, campaign, roster, rogue, guard, new Position(1, 20), List.of(18, 9));
        var bonus = turnAction(combat, scene, campaign, roster, opened, rogue, Kind.CUNNING_DASH);
        assertCunningBudget(bonus, 1);
        expectNumber(30, activeCombatant(bonus).movementBonus());
        expectRejection("taking a second Cunning Action", "S2_COMBAT_BONUS_ACTION_UNAVAILABLE", () ->
                meleeStep(combat, roster, bonus, Schema2CombatState.Command.action(Kind.CUNNING_DISENGAGE, rogue), List.of()));
        var dashed = turnAction(combat, scene, campaign, roster, bonus, rogue, Kind.DASH);
        assertCunningBudget(dashed, 0);
        expectNumber(60, activeCombatant(dashed).movementBonus());
        var path = IntStream.rangeClosed(1, 18).mapToObj(x -> new Position(x, 0)).toList();
        var moved = meleeStep(combat, roster, dashed, Schema2CombatState.Command.move(rogue, path), List.of());
        expectNumber(180, activeCombatant(moved).movementSpentHalfFeet());
        expectNumber(0, activeCombatant(moved).remainingMovementHalfFeet(combat.speed(roster, moved, rogue)));
    }

    private void verifyRogueDashAndShortbow(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            UUID campaign, UUID rogue, UUID guard) {
        UUID bow = UUID.randomUUID(), arrow = UUID.randomUUID();
        var archer = roster.get(rogue);
        State withoutArrow = acquireAndEquip(archer.character(), bow, "shortbow", "BOTH_HANDS");
        State supplied = new Schema2CharacterEquipmentRules().apply(archer.material(), withoutArrow,
                equipmentCommand("ITEM_ACQUIRED", arrow, rules.rule("equipment.item", "item.arrow"), "CARRIED"), arrow);
        for (boolean hasArrow : List.of(false, true)) {
            UUID scene = UUID.randomUUID();
            var archers = Map.of(rogue, new Schema2CombatRules.Context(archer.material(), archer.initial(),
                    hasArrow ? supplied : withoutArrow), guard, roster.get(guard));
            var opened = startBattle(combat, scene, campaign, archers, rogue, guard, new Position(1, 12), List.of(18, 9));
            var dashed = turnAction(combat, scene, campaign, archers, opened, rogue, Kind.CUNNING_DASH);
            var path = IntStream.rangeClosed(1, 7).mapToObj(y -> new Position(0, y)).toList();
            var moved = meleeStep(combat, archers, dashed, Schema2CombatState.Command.move(rogue, path), List.of());
            expectNumber(70, activeCombatant(moved).movementSpentHalfFeet());
            assertCunningBudget(moved, 1);
            var aiming = turnAction(combat, scene, campaign, archers, moved, rogue, Kind.BEGIN_ATTACK);
            var shot = Schema2CombatState.Command.attack(rogue, guard, bow);
            if (hasArrow) {
                var missed = resolveCombatDice(combat, archers, aiming, shot, List.of(new Roll("ATTACK_D20", rogue, 20, 1)));
                assertCunningBudget(missed.after(), 0);
                expectNumber(1, missed.ammunitionUses().size());
                assertEquals(arrow, missed.ammunitionUses().getFirst().itemId());
            } else {
                expectRejection("shooting without an arrow after Cunning Dash", "S2_COMBAT_AMMUNITION_UNAVAILABLE", () ->
                        meleeStep(combat, archers, aiming, shot, List.of()));
            }
        }
    }

    private static void verifyRogueDisengageAndHide(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            UUID campaign, UUID rogue, UUID guard) {
        UUID scene = UUID.randomUUID();
        var opened = startBattle(combat, scene, campaign, roster, rogue, guard);
        var route = Schema2CombatState.Command.move(rogue, List.of(new Position(0, 1), new Position(0, 2)));
        assertTrue(meleeStep(combat, roster, opened, route, List.of()).activeFlow() != null);
        var disengaged = turnAction(combat, scene, campaign, roster, opened, rogue, Kind.CUNNING_DISENGAGE);
        assertCunningBudget(disengaged, 1);
        var moved = meleeStep(combat, roster, disengaged, route, List.of());
        assertEquals(null, moved.activeFlow());
        assertEquals(new Position(0, 2), activeCombatant(moved).position());
        assertTrue(moved.combatants().stream().anyMatch(row -> guard.equals(row.characterId()) && row.reactionAvailable()));

        var hide = Schema2CombatState.Command.action(Kind.CUNNING_HIDE, rogue);
        expectRejection("hiding on an unmarked square", "S2_HIDE_UNAVAILABLE",
                () -> meleeStep(combat, roster, opened, hide, List.of()));
        var setCell = Schema2CombatState.Command.setObservationCell(new ObservationCellInput(new Position(0, 0),
                true, false, Cover.NONE));
        var marked = meleeStep(combat, roster, opened, setCell, List.of());
        var hidden = meleeStep(combat, roster, marked, hide, List.of(8));
        assertCunningBudget(hidden, 1);
        var check = hidden.observation().checks().getLast();
        assertEquals(new Schema2CombatState.ObservationRoll(8, null, 8, 2, 4, false, 14), check.roll());
        assertTrue(!Schema2ObservationRules.visible(hidden, guard, rogue));
    }

    private static void assertCunningBudget(Battle battle, int actionsRemaining) {
        var actor = activeCombatant(battle);
        expectNumber(actionsRemaining, actor.actionsRemaining());
        expectNumber(0, actor.bonusActionsRemaining());
        assertTrue(actor.reactionAvailable());
    }

    private void verifyRogueSneakAttack() {
        var material = rules.projection();
        var roguePlan = initialPlan("rogue");
        UUID campaign = roguePlan.campaignId(), rogue = roguePlan.characterId();
        UUID target = UUID.randomUUID(), ally = UUID.randomUUID();
        var targetPlan = rules.initialPlan(campaign, target, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var allyPlan = rules.initialPlan(campaign, ally, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var targetContext = new Schema2CombatRules.Context(material, targetPlan, initial(targetPlan, "fighter"));
        var allyContext = new Schema2CombatRules.Context(material, allyPlan, initial(allyPlan, "fighter"));
        var feature = (FinalFeature) find("character.feature", "feature.rogue_sneak_attack");
        var rogueClass = rules.rule("character.class", "class.rogue");
        assertTrue(feature.enabled());
        assertEquals(rogueClass, feature.definition().owner());
        assertEquals(FeatureKind.FEATURE, feature.definition().kind());
        assertEquals(FeatureExecution.AUTOMATIC, feature.definition().executionMode());
        assertEquals("SRD_2014_ROGUE_SNEAK_ATTACK_V1", feature.definition().executionAlgorithm());
        expectNumber(39, feature.definition().sourcePage());

        var combat = new Schema2CombatRules();
        State first = initial(roguePlan, "rogue");
        var grant = new FeatureState(feature.identity(), rogueClass, 1);
        assertTrue(first.features().contains(grant));
        UUID rapier = UUID.randomUUID();
        var fencer = acquireAndEquip(first, rapier, "rapier", "MAIN_HAND");
        var fencingRoster = Map.of(rogue, new Schema2CombatRules.Context(material, roguePlan, fencer),
                target, targetContext);
        var fencing = startBattle(combat, UUID.randomUUID(), campaign, fencingRoster, target, rogue);
        fencing = meleeStep(combat, fencingRoster, fencing, Schema2CombatState.Command.action(Kind.DROP_PRONE, target), List.of());
        fencing = meleeStep(combat, fencingRoster, fencing, Schema2CombatState.Command.action(Kind.END_TURN, target), List.of());
        fencing = meleeStep(combat, fencingRoster, fencing, Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, rogue), List.of());
        var rapierHit = sneakAttackStep(combat, fencingRoster, fencing, Schema2CombatState.Command.attack(rogue, target, rapier),
                new Roll("ATTACK_D20", rogue, 20, 16), new Roll("ATTACK_D20_SECOND", rogue, 20, 4));
        assertTrue(rapierHit.healthChanges().isEmpty());
        fencing = rapierHit.after();
        assertSneakAttackPending(fencing, null);
        assertTrue(fencing.activeFlow().attacks().getLast().advantage());
        var declined = sneakAttackStep(combat, fencingRoster, fencing, sneakAttackChoice(fencing, rogue, Kind.DECLINE_SNEAK_ATTACK),
                new Roll("DAMAGE", rogue, 8, 3));
        var declinedAttack = declined.after().flows().getLast().attacks().getLast();
        assertEquals(new SneakAttackEvidence(SneakAttackStatus.DECLINED, fencing.turnNumber(), null, List.of()),
                declinedAttack.sneakAttack());
        expectNumber(5, declined.healthChanges().getFirst().damageAmount());

        var growth = new Schema2CharacterProgressionRules();
        var second = growth.advance(material, growth.prepareAdvance(material, roguePlan, first, rogueClass, 2,
                "FIXED_AVERAGE", GrowthChoices.EMPTY), null);
        assertTrue(second.features().contains(grant));
        UUID bow = UUID.randomUUID(), arrow = UUID.randomUUID(), scene = UUID.randomUUID();
        var readyBow = acquireAndEquip(second, bow, "shortbow", "BOTH_HANDS");
        var archer = new Schema2CharacterEquipmentRules().apply(material, readyBow,
                equipmentCommand("ITEM_ACQUIRED", arrow, rules.rule("equipment.item", "item.arrow"), "CARRIED"), arrow);
        var archeryRoster = Map.of(rogue, new Schema2CombatRules.Context(material, roguePlan, archer),
                target, targetContext, ally, allyContext);
        var archery = startSneakAttackBattle(combat, scene, campaign, archeryRoster, rogue, target, ally, 12);
        archery = meleeStep(combat, archeryRoster, archery, Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, rogue), List.of());
        var shot = sneakAttackStep(combat, archeryRoster, archery, Schema2CombatState.Command.attack(rogue, target, bow),
                new Roll("ATTACK_D20", rogue, 20, 20));
        expectNumber(1, shot.ammunitionUses().size());
        assertEquals(arrow, shot.ammunitionUses().getFirst().itemId());
        assertTrue(shot.healthChanges().isEmpty());
        assertSneakAttackPending(shot.after(), ally);
        var critical = sneakAttackStep(combat, archeryRoster, shot.after(), sneakAttackChoice(shot.after(), rogue, Kind.USE_SNEAK_ATTACK),
                new Roll("DAMAGE", rogue, 6, 1), new Roll("DAMAGE", rogue, 6, 2),
                new Roll("SNEAK_ATTACK_DAMAGE", rogue, 6, 3), new Roll("SNEAK_ATTACK_DAMAGE", rogue, 6, 4));
        var criticalAttack = critical.after().flows().getLast().attacks().getLast();
        assertTrue(criticalAttack.critical());
        assertEquals(new SneakAttackEvidence(SneakAttackStatus.USED, archery.turnNumber(), ally, List.of(3, 4)),
                criticalAttack.sneakAttack());
        assertEquals(List.of(1, 2), criticalAttack.damageDice());
        expectNumber(12, criticalAttack.damageAmount());
        expectNumber(1, critical.healthChanges().size());
        expectNumber(12, critical.healthChanges().getFirst().damageAmount());
        assertTrue(critical.ammunitionUses().isEmpty());
    }

    private void verifyOffTurnSneakAttack() {
        var material = rules.projection();
        var roguePlan = initialPlan("rogue");
        UUID campaign = roguePlan.campaignId(), rogue = roguePlan.characterId();
        UUID target = UUID.randomUUID(), ally = UUID.randomUUID(), dagger = UUID.randomUUID();
        var targetPlan = rules.initialPlan(campaign, target, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var allyPlan = rules.initialPlan(campaign, ally, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var roster = new HashMap<>(Map.of(
                rogue, new Schema2CombatRules.Context(material, roguePlan,
                        acquireAndEquip(initial(roguePlan, "rogue"), dagger, "dagger", "MAIN_HAND")),
                target, new Schema2CombatRules.Context(material, targetPlan, initial(targetPlan, "fighter")),
                ally, new Schema2CombatRules.Context(material, allyPlan, initial(allyPlan, "fighter"))));
        var combat = new Schema2CombatRules();
        var opened = startSneakAttackBattle(combat, UUID.randomUUID(), campaign, roster, rogue, target, ally, 1);
        var begun = meleeStep(combat, roster, opened, Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, rogue), List.of());
        var hit = sneakAttackStep(combat, roster, begun, Schema2CombatState.Command.attack(rogue, target, dagger),
                new Roll("ATTACK_D20", rogue, 20, 15)).after();
        assertSneakAttackPending(hit, ally);
        var ownTurn = sneakAttackStep(combat, roster, hit, sneakAttackChoice(hit, rogue, Kind.USE_SNEAK_ATTACK),
                new Roll("DAMAGE", rogue, 4, 1), new Roll("SNEAK_ATTACK_DAMAGE", rogue, 6, 1));
        assertEquals(new SneakAttackEvidence(SneakAttackStatus.USED, opened.turnNumber(), ally, List.of(1)),
                ownTurn.after().flows().getLast().attacks().getLast().sneakAttack());
        expectNumber(4, ownTurn.healthChanges().getFirst().damageAmount());
        roster.put(target, new Schema2CombatRules.Context(material, targetPlan, ownTurn.healthChanges().getFirst().after()));

        var targetTurn = meleeStep(combat, roster, ownTurn.after(), Schema2CombatState.Command.action(Kind.END_TURN, rogue), List.of());
        assertEquals(target, targetTurn.activeActor());
        var destination = new Position(2, 0);
        var movement = meleeStep(combat, roster, targetTurn, Schema2CombatState.Command.move(target, List.of(destination)), List.of());
        var movementFlow = movement.activeFlow();
        var window = movementFlow.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        assertEquals(rogue, opportunity.actorId());
        var opportunityAttack = Schema2CombatState.Command.reaction(Kind.DECLARE_OPPORTUNITY_ATTACK, rogue, dagger,
                movementFlow.flowKey(), movementFlow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
        var paused = sneakAttackStep(combat, roster, movement, opportunityAttack, new Roll("ATTACK_D20", rogue, 20, 16)).after();
        assertSneakAttackPending(paused, ally);
        var offTurn = sneakAttackStep(combat, roster, paused, sneakAttackChoice(paused, rogue, Kind.USE_SNEAK_ATTACK),
                new Roll("DAMAGE", rogue, 4, 1), new Roll("SNEAK_ATTACK_DAMAGE", rogue, 6, 1));
        assertEquals(new SneakAttackEvidence(SneakAttackStatus.USED, targetTurn.turnNumber(), ally, List.of(1)),
                offTurn.after().flows().getLast().attacks().getLast().sneakAttack());
        assertEquals(target, offTurn.after().activeActor());
        expectNumber(4, offTurn.healthChanges().getFirst().damageAmount());
        roster.put(target, new Schema2CombatRules.Context(material, targetPlan, offTurn.healthChanges().getFirst().after()));
        var continuation = Schema2CombatState.Command.continuation(target, movementFlow.flowKey(),
                offTurn.after().activeFlow().leafFrameKey(), window.windowKey());
        var moved = meleeStep(combat, roster, offTurn.after(), continuation, List.of());
        assertEquals(destination, activeCombatant(moved).position());
    }

    private static Battle startSneakAttackBattle(Schema2CombatRules combat, UUID scene, UUID campaign,
            Map<UUID, Schema2CombatRules.Context> roster, UUID rogue, UUID target, UUID ally, int targetX) {
        var start = Schema2CombatState.Command.start(List.of(new Deployment(rogue, new Position(0, 0), 0),
                new Deployment(target, new Position(targetX, 0), 1), new Deployment(ally, new Position(targetX, 1), 0)),
                List.of(rogue, target, ally));
        var rolls = new ArrayDeque<>(List.of(18, 9, 3));
        var opened = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, null, start), sides -> {
            expectNumber(20, sides);
            return rolls.removeFirst();
        }).after();
        assertTrue(rolls.isEmpty());
        assertEquals(rogue, opened.activeActor());
        return opened;
    }

    private static Resolution sneakAttackStep(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            Battle battle, Schema2CombatState.Command command, Roll... expected) {
        var dice = new ArrayDeque<>(List.of(expected));
        var resolved = combat.resolve(combat.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster,
                battle, command), sides -> {
            var die = dice.removeFirst();
            expectNumber(die.sides(), sides);
            return die.value();
        });
        assertTrue(dice.isEmpty());
        assertEquals(List.of(expected), resolved.rolls());
        return resolved;
    }

    private static void assertSneakAttackPending(Battle battle, UUID nearbyEnemy) {
        var flow = battle.activeFlow();
        var frame = flow.frames().stream().filter(row -> row.frameKey().equals(flow.leafFrameKey())).findFirst().orElseThrow();
        assertEquals(Schema2CombatState.Stage.SNEAK_ATTACK_CHOICE, frame.stage());
        assertEquals(Schema2CombatState.FrameStatus.WAITING_CHOICE, frame.status());
        assertEquals(null, frame.windowKey());
        assertEquals(new SneakAttackEvidence(SneakAttackStatus.PENDING, battle.turnNumber(), nearbyEnemy, List.of()),
                flow.attacks().getLast().sneakAttack());
    }

    private static Schema2CombatState.Command sneakAttackChoice(Battle battle, UUID rogue, Kind kind) {
        var flow = battle.activeFlow();
        return Schema2CombatState.Command.sneakAttack(kind, rogue, flow.flowKey(), flow.leafFrameKey());
    }

    private void verifyHillDwarfToughness() {
        verifyDwarvenToughness(1, 1);
    }

    private void verifyHillDwarfToughnessAuthorEdit() {
        var trait = rules.rule("character.subrace_hit_points", "subrace_hit_points.hill_dwarf");
        for (Field field : List.of(Field.FIRST_LEVEL_BONUS, Field.PER_ADDITIONAL_LEVEL_BONUS)) {
            var chain = rules.projection().projection().chains().stream()
                    .filter(row -> row.target().equals(trait) && row.field() == field).findFirst().orElseThrow();
            assertEquals("dm_runtime_house_rules", chain.steps().getLast().provider().moduleKey());
        }
        verifyDwarvenToughness(2, 0);
    }

    private void verifyDwarvenToughness(int firstLevelBonus, int perAdditionalLevelBonus) {
        var race = rules.rule("character.race", "race.dwarf");
        var subrace = (FinalCharacterSource) find("character.subrace", "subrace.hill_dwarf");
        var trait = (FinalSubraceHitPoints) find("character.subrace_hit_points", "subrace_hit_points.hill_dwarf");
        assertEquals(race, subrace.definition().parentRace());
        assertEquals(subrace.identity(), trait.definition().owner());
        assertEquals(SUBRACE_HIT_POINTS_ALGORITHM, trait.definition().algorithm());
        expectNumber(4, trait.definition().sourcePage());
        expectNumber(firstLevelBonus, trait.definition().firstLevelBonus());
        expectNumber(perAdditionalLevelBonus, trait.definition().perAdditionalLevelBonus());

        UUID campaign = UUID.randomUUID();
        var identity = Schema2PreparationIdentity.random();
        var dwarf = rules.initialPlan(campaign, UUID.randomUUID(), identity, "fighter", "custom_artisan", "dwarf");
        var hillDwarf = rules.initialPlan(campaign, UUID.randomUUID(), identity, "fighter", "custom_artisan",
                "dwarf", "subrace.hill_dwarf");
        assertEquals(race, dwarf.character().sources().race());
        assertEquals(null, dwarf.character().sources().subrace());
        assertEquals(race, hillDwarf.character().sources().race());
        assertEquals(subrace.identity(), hillDwarf.character().sources().subrace());
        verifyToughnessGrowth(dwarf, 0, 0);
        verifyToughnessGrowth(hillDwarf, firstLevelBonus, perAdditionalLevelBonus);
    }

    private void verifyToughnessGrowth(InitialPlan plan, int firstLevelBonus, int perAdditionalLevelBonus) {
        var material = rules.projection();
        var growth = new Schema2CharacterProgressionRules();
        var first = initial(plan, "fighter");
        verifyHitPoints(first, 1, 11 + firstLevelBonus, 0);
        var injured = new Schema2CharacterHealthRules().applyDamage(material, first, 3, false).state();
        var second = advanceFighter(growth, plan, injured, 2, GrowthChoices.EMPTY);
        verifyHitPoints(second, 2, 18 + firstLevelBonus + perAdditionalLevelBonus, 3);
        var champion = new GrowthChoices(rules.rule("character.subclass", "subclass.champion"), Map.of(), null, Map.of());
        var rolled = growth.prepareAdvance(material, plan, second, first.characterClass(), 3, "SERVER_ROLL", champion);
        var third = growth.advance(material, rolled, 3);
        verifyHitPoints(third, 3, 22 + firstLevelBonus + 2 * perAdditionalLevelBonus, 3);
    }

    private static void verifyHitPoints(State state, int level, int maximum, int missing) {
        expectNumber(level, state.level());
        expectNumber(level, state.maximumHitDice());
        expectNumber(maximum, state.maximumHitPoints());
        expectNumber(maximum - missing, state.hitPoints());
        assertEquals(ARRAY, state.abilities());
    }

    private void verifyAlternateSkillDisabled() {
        verifyAlternateSkillSetting(false);
        var plan = initialPlan("fighter");
        var fighter = initial(plan, "fighter");
        var swim = skillCheck("ability.constitution", "athletics", 13, CheckInput.GENERAL);
        expectRejection("Constitution (Athletics) in the standard composition", "S2_CHECK_SKILL_UNSUPPORTED",
                () -> new Schema2CharacterCheckRules().prepare(rules.projection(), plan, fighter, swim));
    }

    private void verifyAlternateSkillEnabled() {
        verifyAlternateSkillSetting(true);
        var swim = skillCheck("ability.constitution", "athletics", 13, CheckInput.GENERAL);
        var fighter = initialPlan("fighter");
        verifySkillResult(fighter, initial(fighter, "fighter"), swim, 1, 2, 13, true, null);
        var cleric = initialPlan("cleric");
        verifySkillResult(cleric, initial(cleric, "cleric"), swim, 1, 0, 11, false, null);
    }

    private void verifyAlternateSkillSetting(boolean allowed) {
        var check = (FinalCheck) find("adventure.check", "check.srd2014");
        assertEquals(rules.checkRule(), check.identity());
        assertEquals(allowed, check.definition().allowAlternateSkillAbility());
        verifyCheckField(check.identity(), Field.ALLOW_ALTERNATE_SKILL_ABILITY, new BooleanValue(false), new BooleanValue(allowed));
    }

    private void verifyGroupCheck(int numerator, int denominator, int required, boolean expectedSuccess) {
        var check = (FinalCheck) find("adventure.check", "check.srd2014");
        verifyCheckField(check.identity(), Field.GROUP_SUCCESS_THRESHOLD, new GroupSuccessThreshold(1, 2),
                new GroupSuccessThreshold(numerator, denominator));

        var campaign = checkParty("Swamp", List.of("Ash", "Brook", "Clay", "Dale", "Elm"));
        var request = new JsonObject();
        request.add("rule", CampaignDomainCodec.toJson(rules.checkRule()));
        request.addProperty("kind", "SKILL");
        request.addProperty("abilityKey", "ability.wisdom");
        request.add("proficiency", CampaignDomainCodec.toJson(rules.rule("character.proficiency", "proficiency.skill.perception")));
        request.addProperty("difficultyClass", "14");
        request.addProperty("adjudication", "The party looks for a dry crossing.");
        request.addProperty("successMessage", "The party finds a crossing.");
        request.addProperty("failureMessage", "The party must turn back.");
        // One member reaches the DC exactly. Four adventurers split evenly, then the fifth joins them.
        checkGroupRolls(campaign, request, List.of(14, 11, 9, 6), List.of(true, true, false, false),
                numerator, denominator, required, expectedSuccess);
        checkGroupRolls(campaign, request, List.of(14, 11, 9, 6, 18), List.of(true, true, false, false, true),
                numerator, denominator, expectedSuccess ? 3 : 4, expectedSuccess);
    }

    private static void checkGroupRolls(CheckParty campaign, JsonObject request, List<Integer> rolls,
            List<Boolean> individualSuccess, int numerator, int denominator, int required, boolean expectedSuccess) {
        var party = campaign.state.characters().subList(0, rolls.size());
        var participants = new JsonArray();
        for (var character : party.reversed()) {
            var participant = new JsonObject();
            participant.addProperty("characterId", character.id().toString());
            participant.addProperty("characterVersion", Long.toString(character.history().current().version()));
            participant.addProperty("advantage", false);
            participant.addProperty("disadvantage", false);
            participants.add(participant);
        }
        request.add("participants", participants);
        campaign.dice.addAll(rolls);
        var root = campaign.apply("group-check", request);
        assertTrue(campaign.dice.isEmpty());
        assertEquals(rolls, root.rolls().stream().map(CampaignSpaceData.Die::value).toList());
        var audit = CampaignDomainCodec.fromJson(JsonParser.parseString(root.after()), CampaignGroupCheck.Audit.class);
        expectNumber(numerator, audit.successNumerator());
        expectNumber(denominator, audit.successDenominator());
        expectNumber(required, audit.requiredSuccessCount());
        expectNumber((int) individualSuccess.stream().filter(Boolean::booleanValue).count(), audit.successCount());
        assertEquals(expectedSuccess, audit.success());
        assertEquals(expectedSuccess ? "The party finds a crossing." : "The party must turn back.", audit.message());
        expectNumber(rolls.size(), audit.participants().size());
        for (int i = 0; i < rolls.size(); i++) {
            var member = campaign.state.characters().get(i);
            var event = member.history().events().getLast();
            assertEquals(member.id(), audit.participants().get(i).characterId());
            assertEquals(event.operationId(), audit.participants().get(i).checkOperationId());
            assertEquals(rolls.get(i), event.checkResult().firstD20());
            expectNumber(rolls.get(i) + 3, event.checkResult().total());
            assertEquals(individualSuccess.get(i), event.checkResult().success());
        }
    }

    private void verifyContestCheck(int expectedMargin, String narrowOutcome) {
        var check = (FinalCheck) find("adventure.check", "check.srd2014");
        verifyCheckField(check.identity(), Field.CONTEST_MINIMUM_WINNING_MARGIN, new IntegerValue(1), new IntegerValue(expectedMargin));
        var campaign = checkParty("River crossing", List.of("Ash", "Brook"));
        var request = new JsonObject();
        request.add("rule", CampaignDomainCodec.toJson(rules.checkRule()));
        request.addProperty("adjudication", "Who retrieves the loose mooring line?");
        var characters = campaign.state.characters();
        // Perception (+1 Wisdom, +2 proficiency) competes against a plain Strength check (+2).
        request.add("initiator", contestSide(characters.getFirst(), "ability.wisdom",
                rules.rule("character.proficiency", "proficiency.skill.perception"), true));
        request.add("responder", contestSide(characters.getLast(), "ability.strength", null, false));
        checkContestRolls(campaign, request, List.of(4, 13, 13), 16, 15, expectedMargin, narrowOutcome);
        checkContestRolls(campaign, request, List.of(4, 12, 13), 15, 15, expectedMargin, "UNCHANGED");
        checkContestRolls(campaign, request, List.of(4, 11, 14), 14, 16, expectedMargin, "RESPONDER_WINS");
    }

    private static JsonObject contestSide(CampaignDomainData.Character character, String ability,
            RuleIdentity skill, boolean advantage) {
        var side = new JsonObject();
        side.addProperty("characterId", character.id().toString());
        side.addProperty("characterVersion", Long.toString(character.history().current().version()));
        side.addProperty("kind", skill == null ? "ABILITY" : "SKILL");
        side.addProperty("abilityKey", ability);
        side.add("proficiency", CampaignDomainCodec.toJson(skill));
        side.addProperty("advantage", advantage);
        side.addProperty("disadvantage", false);
        return side;
    }

    private static void checkContestRolls(CheckParty campaign, JsonObject request, List<Integer> rolls,
            int initiatorTotal, int responderTotal, int expectedMargin, String outcome) {
        var characters = campaign.state.characters();
        campaign.dice.addAll(rolls);
        var root = campaign.apply("contest-check", request);
        assertTrue(campaign.dice.isEmpty());
        assertEquals(characters, campaign.state.characters());
        assertEquals(rolls, root.rolls().stream().map(CampaignSpaceData.Die::value).toList());
        var audit = CampaignDomainCodec.fromJson(JsonParser.parseString(root.after()), CampaignContestCheck.Audit.class);
        expectNumber(expectedMargin, audit.minimumWinningMargin());
        assertEquals(outcome, audit.outcome().name());
        var initiator = audit.initiator();
        var responder = audit.responder();
        assertEquals(characters.getFirst().id(), initiator.characterId());
        assertEquals(characters.getLast().id(), responder.characterId());
        expectNumber(rolls.get(0), initiator.firstD20());
        assertEquals(rolls.get(1), initiator.secondD20());
        expectNumber(rolls.get(1), initiator.selectedD20());
        expectNumber(1, initiator.abilityModifier());
        expectNumber(2, initiator.proficiencyBonus());
        expectNumber(initiatorTotal, initiator.total());
        expectNumber(rolls.get(2), responder.firstD20());
        assertEquals(null, responder.secondD20());
        expectNumber(rolls.get(2), responder.selectedD20());
        expectNumber(2, responder.abilityModifier());
        expectNumber(0, responder.proficiencyBonus());
        expectNumber(responderTotal, responder.total());
    }

    private CheckParty checkParty(String place, List<String> names) {
        var campaign = new CheckParty(rules);
        var node = new JsonObject();
        node.addProperty("name", place);
        UUID nodeId = campaign.apply("node-create", node).subjectId();
        var focus = new JsonObject();
        focus.add("target", CampaignSpaceCommands.refJson(CampaignSpaceData.Ref.world(nodeId)));
        campaign.apply("focus-set", focus);
        for (String name : names) {
            var fighter = new JsonObject();
            fighter.addProperty("name", name);
            fighter.addProperty("kind", "PC");
            fighter.addProperty("classKey", "fighter");
            fighter.addProperty("backgroundKey", "acolyte");
            fighter.addProperty("fightingStyleKey", "feature.fighter_defense");
            UUID id = campaign.apply("character-create", fighter).subjectId();
            var position = new JsonObject();
            position.addProperty("characterId", id.toString());
            position.addProperty("nodeId", nodeId.toString());
            campaign.apply("position", position);
        }
        return campaign;
    }

    private static final class CheckParty {
        private final String campaignId = UUID.randomUUID().toString();
        private final CampaignDomainCommands commands = new CampaignDomainCommands();
        private final ArrayDeque<Integer> dice = new ArrayDeque<>();
        private CampaignDomainData.State state;

        CheckParty(CampaignRuleContext rules) {
            state = CampaignDomainData.State.initial(rules.projection());
        }

        CampaignDomainData.Root apply(String action, JsonObject input) {
            return apply(action, input, sides -> {
                expectNumber(20, sides);
                return dice.removeFirst();
            });
        }

        CampaignDomainData.Root apply(String action, JsonObject input, IntUnaryOperator rolls) {
            input.add("focus", CampaignSpaceCommands.focusPayload(state));
            var snapshot = new CampaignData.Snapshot(campaignId, "Crossing", state);
            state = commands.apply(snapshot, action, input, UUID.randomUUID(),
                    CampaignJson.digest("AUTHOR-SCENARIO", CampaignJson.canonical(input)), rolls);
            return state.roots().getLast();
        }

        UUID equipment(UUID actor, Command command) {
            var character = state.characters().stream().filter(c -> actor.equals(c.id())).findFirst().orElseThrow();
            var input = fields("characterId", actor.toString(), "characterVersion", Long.toString(character.history().current().version()));
            input.add("command", CampaignDomainCodec.toJson(command));
            return apply("character-command", input).operationId();
        }

        void share(String kind, UUID subject) {
            var input = fields("shareVersion", "0", "kind", kind, "subjectId", subject.toString());
            input.add("shareId", com.google.gson.JsonNull.INSTANCE);
            input.addProperty("active", true);
            input.add("audience", CampaignDomainCodec.toJson(new CampaignParticipationData.Audience(
                    CampaignParticipationData.AudienceKind.ALL, List.of())));
            apply("share-set", input);
        }

        void combat(Schema2CombatState.Command command, CampaignSpaceData.Die... expected) {
            var battle = CampaignSpaceCommands.currentBattle(state).current();
            var input = fields("combatId", battle.combatId().toString(), "combatVersion", Long.toString(battle.version()));
            input.add("command", CampaignDomainCodec.toJson(command));
            var rolls = new ArrayDeque<>(List.of(expected));
            var root = apply("combat-command", input, sides -> {
                var die = rolls.removeFirst();
                expectNumber(die.sides(), sides);
                return die.value();
            });
            assertTrue(rolls.isEmpty());
            assertEquals(List.of(expected), root.rolls());
        }
    }

    private static JsonObject fields(String... pairs) {
        var result = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) result.addProperty(pairs[i], pairs[i + 1]);
        return result;
    }

    private void verifyPassiveChecks(int baseScore, int modeAdjustment) {
        var check = (FinalCheck) find("adventure.check", "check.srd2014");
        assertEquals(rules.checkRule(), check.identity());
        expectNumber(baseScore, check.definition().passiveBaseScore());
        expectNumber(modeAdjustment, check.definition().passiveAdvantageAdjustment());
        verifyCheckField(check.identity(), Field.PASSIVE_BASE_SCORE, new IntegerValue(10), new IntegerValue(baseScore));
        verifyCheckField(check.identity(), Field.PASSIVE_ADVANTAGE_ADJUSTMENT, new IntegerValue(5), new IntegerValue(modeAdjustment));

        var plan = initialPlan("fighter");
        State fighter = new Schema2CharacterProgressionRules().initial(rules.projection(), plan, UUID.randomUUID(),
                rules.initialAbilities("fighter"), rules.initialChoices("fighter"));
        verifyPassiveResult(plan, fighter, false, false, baseScore, 0);
        verifyPassiveResult(plan, fighter, true, false, baseScore, modeAdjustment);
        verifyPassiveResult(plan, fighter, false, true, baseScore, -modeAdjustment);
        verifyPassiveResult(plan, fighter, true, true, baseScore, 0);

        var checks = new Schema2CharacterCheckRules();
        var rolled = checks.prepare(rules.projection(), plan, fighter, perceptionCheck("CHECK_RESOLVED", true, false));
        var result = checks.resolve(rolled, 4, 11);
        assertEquals(4, result.firstD20());
        assertEquals(11, result.secondD20());
        assertEquals(11, result.selectedD20());
        assertEquals(null, result.passiveBaseScore());
        assertEquals(null, result.passiveAdjustment());
        expectNumber(14, result.total());
        assertTrue(result.success());
    }

    private void verifyPassiveResult(InitialPlan plan, State fighter, boolean advantage, boolean disadvantage,
            int baseScore, int adjustment) {
        var checks = new Schema2CharacterCheckRules();
        var command = perceptionCheck("PASSIVE_CHECK_RESOLVED", advantage, disadvantage);
        var prepared = checks.prepare(rules.projection(), plan, fighter, command);
        var result = checks.resolvePassive(prepared);
        assertEquals(null, result.firstD20());
        assertEquals(null, result.secondD20());
        assertEquals(null, result.selectedD20());
        assertEquals(baseScore, result.passiveBaseScore());
        assertEquals(adjustment, result.passiveAdjustment());
        assertEquals(advantage, result.effectiveAdvantage());
        assertEquals(disadvantage, result.effectiveDisadvantage());
        expectNumber(1, result.abilityModifier());
        expectNumber(2, result.proficiencyBonus());
        int score = baseScore + 1 + 2 + adjustment;
        expectNumber(score, result.total());
        assertEquals(score >= 14, result.success());
    }

    private Command perceptionCheck(String kind, boolean advantage, boolean disadvantage) {
        var input = new CheckInput(rules.checkRule(), "SKILL", "ability.wisdom",
                rules.rule("character.proficiency", "proficiency.skill.perception"), 14, advantage, disadvantage,
                "The DM checks whether the fighter notices a hidden creature.");
        return new Command(kind, null, 0, null, null, null, GrowthChoices.EMPTY, null, input);
    }

    private void verifyCheckField(RuleIdentity rule, Field field, FieldValue original, FieldValue finalValue) {
        var chain = rules.projection().projection().chains().stream()
                .filter(row -> row.target().equals(rule) && row.field() == field)
                .findFirst().orElseThrow();
        boolean overridden = !original.equals(finalValue);
        expectNumber(overridden ? 2 : 1, chain.steps().size());
        var declaration = chain.steps().getFirst();
        assertEquals("declared", declaration.origin());
        assertEquals("srd51_characters", declaration.provider().moduleKey());
        assertEquals(new FieldState(StateKind.PRESENT, original), declaration.after());
        if (overridden) {
            var override = chain.steps().getLast();
            assertEquals("set_field", override.op());
            assertEquals("dm_runtime_house_rules", override.provider().moduleKey());
            assertEquals(declaration.after(), override.before());
            assertEquals(new FieldState(StateKind.PRESENT, finalValue), override.after());
        }
    }

    private void verifyStonecunning() {
        var trait = (FinalStonecunning) find("character.stonecunning", "stonecunning.dwarf");
        var history = rules.rule("character.proficiency", "proficiency.skill.history");
        assertEquals(rules.rule("character.race", "race.dwarf"), trait.definition().owner());
        assertEquals(history, trait.definition().skill());
        expectNumber(3, trait.definition().sourcePage());
        expectNumber(2, trait.definition().proficiencyMultiplier());

        var dwarf = stonecunningPlan("fighter", "dwarf", null);
        State fighter = initial(dwarf, "fighter");
        assertTrue(fighter.proficiencies().stream().noneMatch(grant -> grant.target().equals(history)));
        verifyStoneworkCheck(dwarf, fighter, CheckInput.STONEWORK_ORIGIN, 4, trait.identity());
        verifyStoneworkCheck(dwarf, fighter, CheckInput.GENERAL, 0, null);

        var hillDwarf = stonecunningPlan("cleric", "dwarf", "subrace.hill_dwarf");
        State cleric = initial(hillDwarf, "cleric");
        assertTrue(cleric.proficiencies().stream().anyMatch(grant -> grant.target().equals(history)));
        verifyStoneworkCheck(hillDwarf, cleric, CheckInput.STONEWORK_ORIGIN, 4, trait.identity());
        verifyStoneworkCheck(hillDwarf, cleric, CheckInput.GENERAL, 2, null);

        var human = stonecunningPlan("cleric", "human", null);
        verifyStoneworkCheck(human, initial(human, "cleric"), CheckInput.STONEWORK_ORIGIN, 2, null);
    }

    private void verifyStonecunningVariant() {
        var trait = (FinalStonecunning) find("character.stonecunning", "stonecunning.dwarf");
        expectNumber(3, trait.definition().proficiencyMultiplier());
        var chain = rules.projection().projection().chains().stream()
                .filter(row -> row.target().equals(trait.identity()) && row.field() == Field.PROFICIENCY_MULTIPLIER)
                .findFirst().orElseThrow();
        assertEquals("dm_runtime_house_rules", chain.steps().getLast().provider().moduleKey());

        var dwarf = stonecunningPlan("fighter", "dwarf", "subrace.hill_dwarf");
        var growth = new Schema2CharacterProgressionRules();
        State fifth = advanceFighter(growth, dwarf, fighterAtLevelFour(growth, dwarf), 5, GrowthChoices.EMPTY);
        expectNumber(3, fifth.proficiencyBonus());
        verifyStoneworkCheck(dwarf, fifth, CheckInput.STONEWORK_ORIGIN, 9, trait.identity());
        verifyStoneworkCheck(dwarf, fifth, CheckInput.GENERAL, 0, null);
        var alternateHistory = skillCheck("ability.constitution", "history", 15, CheckInput.GENERAL);
        verifySkillResult(dwarf, fifth, alternateHistory, 2, 0, 12, false, null);
        expectRejection("the stonework subject with Constitution (History)", "S2_CHARACTER_CHECK_INPUT",
                () -> skillCheck("ability.constitution", "history", 15, CheckInput.STONEWORK_ORIGIN));
        expectRejection("the stonework subject with Intelligence (Athletics)", "S2_CHARACTER_CHECK_INPUT",
                () -> skillCheck("ability.intelligence", "athletics", 15, CheckInput.STONEWORK_ORIGIN));
    }

    private InitialPlan stonecunningPlan(String characterClass, String race, String subrace) {
        return rules.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(),
                characterClass, "custom_artisan", race, subrace);
    }

    private void verifyStoneworkCheck(InitialPlan plan, State state, String subject, int bonus, RuleIdentity source) {
        var command = skillCheck("ability.intelligence", "history", 15, subject);
        verifySkillResult(plan, state, command, 1, bonus, 11 + bonus, 11 + bonus >= 15, source);
    }

    private Command skillCheck(String ability, String skill, int dc, String subject) {
        var input = new CheckInput(rules.checkRule(), "SKILL", ability,
                rules.rule("character.proficiency", "proficiency.skill." + skill), dc, false, false,
                "The DM specifies the purpose of the skill check.", subject);
        return new Command("CHECK_RESOLVED", null, 0, null, null, null, GrowthChoices.EMPTY, null, input);
    }

    private void verifySkillResult(InitialPlan plan, State state, Command command, int modifier, int bonus,
            int total, boolean success, RuleIdentity source) {
        var checks = new Schema2CharacterCheckRules();
        var result = checks.resolve(checks.prepare(rules.projection(), plan, state, command), 10, null);
        expectNumber(10, result.firstD20());
        expectNumber(10, result.selectedD20());
        expectNumber(modifier, result.abilityModifier());
        expectNumber(state.proficiencyBonus(), result.baseProficiencyBonus());
        expectNumber(bonus, result.proficiencyBonus());
        expectNumber(total, result.total());
        assertEquals(success, result.success());
        assertEquals(source, result.stonecunningRule());
    }

    private void verifyMeleeControl(int margin) {
        UUID campaign = UUID.randomUUID(), scene = UUID.randomUUID();
        UUID fighter = UUID.randomUUID(), guard = UUID.randomUUID();
        var identity = Schema2PreparationIdentity.random();
        var plan = rules.initialPlan(campaign, fighter, identity, "fighter", "acolyte");
        var defenderPlan = rules.initialPlan(campaign, guard, identity, "fighter", "acolyte");
        var growth = new Schema2CharacterProgressionRules();
        var fighterState = growth.initial(rules.projection(), plan, UUID.randomUUID(),
                rules.initialAbilities("fighter"), rules.initialChoices("fighter"));
        for (int level = 2; level <= 5; level++) {
            var choices = new GrowthChoices(level == 3 ? rules.rule("character.subclass", "subclass.champion") : null,
                    level == 4 ? Map.of("ability.strength", 2) : Map.of(), null, Map.of());
            fighterState = advanceFighter(growth, plan, fighterState, level, choices);
        }
        var defender = growth.initial(rules.projection(), defenderPlan, UUID.randomUUID(),
                rules.initialAbilities("fighter"), rules.initialChoices("fighter"));
        var roster = Map.of(fighter, new Schema2CombatRules.Context(rules.projection(), plan, fighterState),
                guard, new Schema2CombatRules.Context(rules.projection(), defenderPlan, defender));
        var combat = new Schema2CombatRules();
        Battle battle = startBattle(combat, scene, campaign, roster, fighter, guard);
        battle = turnAction(combat, scene, campaign, roster, battle, fighter, Kind.BEGIN_ATTACK);
        var sequence = activeCombatant(battle).sequence();
        expectNumber(2, sequence.limit());
        for (int ordinal = 0; ordinal < 2; ordinal++) {
            boolean first = ordinal == 0;
            var attempt = new MeleeInput(sequence.sequenceKey(), ordinal, null, first ? HandSlot.MAIN_HAND : null, null, null);
            battle = meleeStep(combat, roster, battle, Schema2CombatState.Command.melee(first ? Kind.GRAPPLE : Kind.SHOVE_PRONE,
                    fighter, guard, null, null, attempt), List.of());
            var flow = battle.activeFlow();
            var skill = new MeleeInput(null, null, null, null, ContestSkill.ACROBATICS, null);
            battle = meleeStep(combat, roster, battle, Schema2CombatState.Command.melee(Kind.CHOOSE_MELEE_DEFENSE,
                    guard, null, flow.flowKey(), flow.leafFrameKey(), skill), first ? List.of(10, 14) : List.of(17, 4));
            var contest = battle.meleeControl().contests().getLast();
            expectNumber(first ? 10 : 17, contest.initiator().firstD20());
            expectNumber(first ? 14 : 4, contest.responder().firstD20());
            expectNumber(first ? 16 : 23, contest.initiator().total());
            expectNumber(first ? 15 : 5, contest.responder().total());
            expectNumber(margin, contest.minimumWinningMargin());
            assertEquals(first && margin == 2 ? "UNCHANGED" : "INITIATOR_WINS", contest.outcome().name());
            expectNumber(ordinal + 1, activeCombatant(battle).sequence().performed());
            expectNumber(margin == 1 ? 1 : 0, battle.meleeControl().grapples().stream().filter(g -> g.active()).count());
        }
        assertTrue(battle.combatants().stream().anyMatch(c -> c.characterId().equals(guard) && c.prone()));
    }

    private static Battle meleeStep(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            Battle battle, Schema2CombatState.Command command, List<Integer> raw) {
        var dice = new ArrayDeque<>(raw);
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(),
                roster, battle, command), sides -> {
            expectNumber(20, sides);
            return dice.removeFirst();
        });
        assertTrue(dice.isEmpty());
        return result.after();
    }

    private void verifyFighterExtraAttack() {
        var material = rules.projection();
        var growth = new Schema2CharacterProgressionRules();
        var fighter = rules.rule("character.class", "class.fighter");
        var feature = (FinalFeature) find("character.feature", "feature.fighter_extra_attack");
        expectNumber(25, feature.definition().sourcePage());
        assertEquals(FIGHTER_EXTRA_ATTACK_ALGORITHM, feature.definition().executionAlgorithm());
        assertEquals(FeatureExecution.AUTOMATIC, feature.definition().executionMode());
        assertTrue(rules.metadata().catalog().stream().anyMatch(row -> row.key().equals(feature.identity().ruleKey()) && row.executable()));

        var plan = initialPlan("fighter");
        State fourth = fighterAtLevelFour(growth, plan);
        expectNumber(1, Schema2FeatureSupport.attacksPerAttackAction(material, fourth));
        State fifth = advanceFighter(growth, plan, fourth, 5, GrowthChoices.EMPTY);
        expectNumber(3, fifth.proficiencyBonus());
        var acquired = new FeatureState(feature.identity(), fighter, 5);
        assertEquals(fourth.features(), fifth.features().stream().filter(row -> !row.equals(acquired)).toList());
        expectNumber(1, fifth.features().stream().filter(acquired::equals).count());
        expectNumber(2, Schema2FeatureSupport.attacksPerAttackAction(material, fifth));
        State sixth = advanceFighter(growth, plan, fifth, 6, new GrowthChoices(null, Map.of("ability.strength", 2), null, Map.of()));
        assertEquals(fifth.features(), sixth.features());
        expectNumber(2, Schema2FeatureSupport.attacksPerAttackAction(material, sixth));
    }

    private void verifyFighterDefense() {
        var defense = (FinalFeature) find("character.feature", "feature.fighter_defense");
        expectNumber(24, defense.definition().sourcePage());
        expectNumber(1, defense.definition().level());
        assertEquals(FeatureKind.FEATURE, defense.definition().kind());
        assertEquals(FeatureExecution.CHOICE, defense.definition().executionMode());
        assertEquals("SRD_2014_FIGHTER_DEFENSE_V1", defense.definition().executionAlgorithm());

        var material = rules.projection();
        var equipment = new Schema2CharacterEquipmentRules();
        var fighterPlan = initialPlan("fighter");
        State initial = initial(fighterPlan, "fighter");
        assertEquals(defense.identity(), rules.initialChoices("fighter").fightingStyle());
        assertTrue(initial.features().contains(new FeatureState(defense.identity(), initial.characterClass(), 1)));
        expectNumber(12, equipment.derive(material, initial).armorClass());
        expectNumber(14, equipment.derive(material, acquireAndEquip(initial, UUID.randomUUID(), "leather", "WORN")).armorClass());
        expectNumber(17, equipment.derive(material, acquireAndEquip(initial, UUID.randomUUID(), "scale_mail", "WORN")).armorClass());

        UUID shield = UUID.randomUUID(), plate = UUID.randomUUID();
        State shieldOnly = acquireAndEquip(initial, shield, "shield", "OFF_HAND");
        expectNumber(14, equipment.derive(material, shieldOnly).armorClass());
        State shieldAndPlate = acquireAndEquip(shieldOnly, plate, "plate", "WORN");
        expectNumber(21, equipment.derive(material, shieldAndPlate).armorClass());
        State doffed = equipment.apply(material, shieldAndPlate,
                equipmentCommand("ITEM_UNEQUIPPED", plate, null, null), UUID.randomUUID());
        expectNumber(14, equipment.derive(material, doffed).armorClass());

        UUID campaign = fighterPlan.campaignId(), defender = fighterPlan.characterId();
        UUID attacker = UUID.randomUUID(), cleric = UUID.randomUUID(), weapon = UUID.randomUUID();
        var attackerPlan = rules.initialPlan(campaign, attacker, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var clericPlan = rules.initialPlan(campaign, cleric, Schema2PreparationIdentity.random(), "cleric", "acolyte");
        State wielding = acquireAndEquip(initial(attackerPlan, "fighter"), weapon, "longsword", "MAIN_HAND");
        State armoredFighter = acquireAndEquip(initial, UUID.randomUUID(), "plate", "WORN");
        State armoredCleric = acquireAndEquip(initial(clericPlan, "cleric"), UUID.randomUUID(), "plate", "WORN");
        var source = new Schema2CombatRules.Context(material, attackerPlan, wielding, 0);
        verifyDefenseThreshold(source, new Schema2CombatRules.Context(material, fighterPlan, armoredFighter, 0),
                weapon, defender, 19, false);
        verifyDefenseThreshold(source, new Schema2CombatRules.Context(material, clericPlan, armoredCleric, 0),
                weapon, cleric, 18, true);
    }

    private static void verifyDefenseThreshold(Schema2CombatRules.Context attacker, Schema2CombatRules.Context defender,
            UUID weapon, UUID target, int expectedArmorClass, boolean expectedHit) {
        UUID actor = attacker.character().characterId(), campaign = defender.character().campaignId(), scene = UUID.randomUUID();
        var roster = Map.of(actor, attacker, target, defender);
        var combat = new Schema2CombatRules();
        var opened = startBattle(combat, scene, campaign, roster, actor, target);
        var begun = turnAction(combat, scene, campaign, roster, opened, actor, Kind.BEGIN_ATTACK);
        var dice = new ArrayDeque<>(expectedHit ? List.of(14, 1) : List.of(14));
        var strike = Schema2CombatState.Command.attack(actor, target, weapon);
        var resolution = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, begun, strike), sides -> {
            expectNumber(dice.size() == (expectedHit ? 2 : 1) ? 20 : 8, sides);
            return dice.removeFirst();
        });
        assertTrue(dice.isEmpty());
        var attack = resolution.after().flows().getLast().attacks().getFirst();
        expectNumber(18, attack.selectedD20() + attack.abilityModifier() + attack.proficiencyBonus());
        expectNumber(expectedArmorClass, attack.finalArmorClass());
        assertEquals(expectedHit, attack.hit());
        expectNumber(expectedHit ? 3 : 0, attack.damageAmount());
    }

    private State acquireAndEquip(State state, UUID item, String key, String location) {
        var material = rules.projection();
        var equipment = new Schema2CharacterEquipmentRules();
        State carrying = equipment.apply(material, state, equipmentCommand("ITEM_ACQUIRED", item,
                rules.rule("equipment.item", "item." + key), "CARRIED"), item);
        return equipment.apply(material, carrying, equipmentCommand("ITEM_EQUIPPED", item, null, location), UUID.randomUUID());
    }

    private void verifyFighterActionSurge() {
        var feature = (FinalFeature) find("character.feature", "feature.fighter_action_surge");
        expectNumber(25, feature.definition().sourcePage());
        assertEquals(FeatureKind.FEATURE, feature.definition().kind());
        assertEquals(FeatureExecution.AUTOMATIC, feature.definition().executionMode());
        assertEquals("SRD_2014_FIGHTER_ACTION_SURGE_V1", feature.definition().executionAlgorithm());
        var fighterPlan = initialPlan("fighter");
        var growth = new Schema2CharacterProgressionRules();
        State first = initial(fighterPlan, "fighter");
        var resource = rules.rule("character.resource", "resource.fighter.action_surge");
        assertTrue(first.features().stream().noneMatch(row -> row.feature().equals(feature.identity())));
        assertTrue(first.resources().stream().noneMatch(row -> row.identity().equals(resource)));
        State second = advanceFighter(growth, fighterPlan, first, 2, GrowthChoices.EMPTY);
        assertTrue(second.features().contains(new FeatureState(feature.identity(), first.characterClass(), 2)));
        assertTrue(second.resources().contains(new ResourceState(resource, 1, 1, false)));

        UUID actor = fighterPlan.characterId(), guard = UUID.randomUUID(), campaign = fighterPlan.campaignId();
        var guardPlan = rules.initialPlan(campaign, guard, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var defender = new Schema2CombatRules.Context(rules.projection(), guardPlan, initial(guardPlan, "fighter"));
        var combat = new Schema2CombatRules();
        var noGrant = Map.of(actor, new Schema2CombatRules.Context(rules.projection(), fighterPlan, first), guard, defender);
        var firstLevel = startBattle(combat, UUID.randomUUID(), campaign, noGrant, actor, guard);
        var surge = Schema2CombatState.Command.action(Kind.ACTION_SURGE, actor);
        expectRejection("first-level Action Surge", "S2_COMBAT_ACTION_SURGE_UNAVAILABLE", () ->
                combat.preflight(UUID.randomUUID(), firstLevel.combatId(), campaign, noGrant, firstLevel, surge));

        State fifth = advanceFighter(growth, fighterPlan, fighterAtLevelFour(growth, fighterPlan), 5, GrowthChoices.EMPTY);
        verifySurgeAttackSequences(second, fighterPlan, defender, resource, 1);
        verifySurgeAttackSequences(fifth, fighterPlan, defender, resource, 2);
        verifySurgeDash(second, fighterPlan, defender, resource);
    }

    private void verifySurgeAttackSequences(State fighter, InitialPlan plan, Schema2CombatRules.Context defender,
            RuleIdentity resource, int limit) {
        UUID actor = fighter.characterId(), target = defender.character().characterId(), weapon = UUID.randomUUID();
        var roster = new HashMap<>(Map.of(actor, new Schema2CombatRules.Context(rules.projection(), plan,
                acquireAndEquip(fighter, weapon, "longsword", "MAIN_HAND")), target, defender));
        var combat = new Schema2CombatRules();
        UUID scene = UUID.randomUUID(), campaign = fighter.campaignId();
        var opened = startBattle(combat, scene, campaign, roster, actor, target);
        var begun = turnAction(combat, scene, campaign, roster, opened, actor, Kind.BEGIN_ATTACK);
        var first = activeCombatant(begun).sequence();
        expectNumber(limit, first.limit());
        var strike = Schema2CombatState.Command.attack(actor, target, weapon);
        var firstStrike = meleeStep(combat, roster, begun, strike, List.of(1));
        expectNumber(0, activeCombatant(firstStrike).actionsRemaining());

        var surged = activateSurge(combat, roster, firstStrike, resource);
        expectNumber(1, activeCombatant(surged).actionsRemaining());
        assertEquals(activeCombatant(firstStrike).sequence(), activeCombatant(surged).sequence());
        Battle firstComplete = limit == 1 ? surged : meleeStep(combat, roster, surged, strike, List.of(1));
        var firstSequence = activeCombatant(firstComplete).sequence();
        assertTrue(firstSequence.closed());
        expectNumber(limit, firstSequence.performed());

        var next = turnAction(combat, scene, campaign, roster, firstComplete, actor, Kind.BEGIN_ATTACK);
        var second = activeCombatant(next).sequence();
        assertTrue(!first.sequenceKey().equals(second.sequenceKey()));
        expectNumber(limit, second.limit());
        expectNumber(0, activeCombatant(next).actionsRemaining());
        for (int ordinal = 0; ordinal < limit; ordinal++) {
            next = meleeStep(combat, roster, next, strike, List.of(1));
            var attack = next.flows().getLast().attacks().getFirst();
            assertEquals(second.sequenceKey(), attack.sequenceKey());
            expectNumber(ordinal, attack.attackOrdinal());
        }
        expectNumber(limit, activeCombatant(next).sequence().performed());
        assertTrue(activeCombatant(next).sequence().closed());
        assertEquals(IntStream.range(0, limit).boxed().toList(), next.flows().stream().flatMap(flow -> flow.attacks().stream())
                .filter(attack -> first.sequenceKey().equals(attack.sequenceKey())).map(Schema2CombatState.AttackAttempt::attackOrdinal).toList());
        Battle exhausted = next;
        expectRejection("starting a third Attack action", "S2_COMBAT_ACTION_UNAVAILABLE", () ->
                combat.preflight(UUID.randomUUID(), scene, campaign, roster, exhausted, Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, actor)));
    }

    private void verifySurgeDash(State fighter, InitialPlan plan, Schema2CombatRules.Context defender, RuleIdentity resource) {
        UUID actor = fighter.characterId(), target = defender.character().characterId();
        UUID scene = UUID.randomUUID(), campaign = fighter.campaignId();
        var roster = new HashMap<>(Map.of(actor, new Schema2CombatRules.Context(rules.projection(), plan, fighter), target, defender));
        var combat = new Schema2CombatRules();
        var opened = startBattle(combat, scene, campaign, roster, actor, target, new Position(1, 20), List.of(18, 9));
        var alreadyMoved = meleeStep(combat, roster, opened, Schema2CombatState.Command.move(actor, List.of(new Position(1, 0))), List.of());
        expectNumber(10, activeCombatant(alreadyMoved).movementSpentHalfFeet());
        var surged = activateSurge(combat, roster, alreadyMoved, resource);
        expectNumber(2, activeCombatant(surged).actionsRemaining());
        var dashed = turnAction(combat, scene, campaign, roster, surged, actor, Kind.DASH);
        expectNumber(1, activeCombatant(dashed).actionsRemaining());
        dashed = turnAction(combat, scene, campaign, roster, dashed, actor, Kind.DASH);
        expectNumber(0, activeCombatant(dashed).actionsRemaining());
        expectNumber(60, activeCombatant(dashed).movementBonus());
        var path = IntStream.rangeClosed(2, 18).mapToObj(x -> new Position(x, 0)).toList();
        var moved = meleeStep(combat, roster, dashed, Schema2CombatState.Command.move(actor, path), List.of());
        expectNumber(180, activeCombatant(moved).movementSpentHalfFeet());
        expectNumber(0, activeCombatant(moved).remainingMovementHalfFeet(combat.speed(roster, moved, actor)));
        expectRejection("walking beyond the combined Dash allowance", "S2_COMBAT_MOVEMENT_ALLOWANCE", () ->
                combat.preflight(UUID.randomUUID(), scene, campaign, roster, moved,
                        Schema2CombatState.Command.move(actor, List.of(new Position(19, 0)))));
    }

    private static Battle activateSurge(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            Battle before, RuleIdentity resource) {
        UUID actor = before.activeActor(), operation = UUID.randomUUID();
        var command = Schema2CombatState.Command.action(Kind.ACTION_SURGE, actor);
        var result = combat.resolve(combat.preflight(operation, before.combatId(), before.campaignId(), roster, before, command),
                sides -> { throw new AssertionError("Action Surge drew a die"); });
        combat.verify(operation, before.combatId(), before.campaignId(), roster, before, command, result);
        assertEquals(List.of(), result.rolls());
        expectNumber(1, result.healthChanges().size());
        var payment = result.healthChanges().getFirst();
        assertEquals(actor, payment.characterId());
        assertEquals(resource, payment.resource());
        expectNumber(1, payment.resourceAmount());
        var prior = roster.get(actor);
        assertEquals(prior.character(), payment.before());
        assertEquals(payment.before().resources().stream().map(row -> row.identity().equals(resource)
                ? new ResourceState(resource, 0, 1, false) : row).toList(), payment.after().resources());
        roster.put(actor, new Schema2CombatRules.Context(prior.material(), prior.initial(), payment.after(), prior.sceneSecond()));
        var after = result.after();
        var was = activeCombatant(before);
        var now = activeCombatant(after);
        expectNumber(was.actionsRemaining() + 1, now.actionsRemaining());
        expectNumber(was.bonusActionsRemaining(), now.bonusActionsRemaining());
        expectNumber(was.movementSpentHalfFeet(), now.movementSpentHalfFeet());
        expectNumber(was.movementBonus(), now.movementBonus());
        assertEquals(was.reactionAvailable(), now.reactionAvailable());
        expectRejection("using Action Surge twice in one turn", "S2_COMBAT_ACTION_SURGE_ALREADY_USED", () ->
                combat.preflight(UUID.randomUUID(), before.combatId(), before.campaignId(), roster, after, command));
        return after;
    }

    private void verifyClericTurnUndead() {
        UUID campaign = UUID.randomUUID(), cleric = UUID.randomUUID();
        UUID failed = UUID.fromString("00000000-0000-4000-8000-000000000001");
        UUID saved = UUID.fromString("00000000-0000-4000-8000-000000000002");
        UUID far = UUID.randomUUID(), goblin = UUID.randomUUID();
        var material = rules.projection();
        var growth = new Schema2CharacterProgressionRules();
        var plan = rules.initialPlan(campaign, cleric, Schema2PreparationIdentity.random(), "cleric", "acolyte");
        State levelOne = growth.initial(material, plan, UUID.randomUUID(), rules.initialAbilities("cleric"),
                rules.initialChoices("cleric"));
        UUID focus = UUID.randomUUID();
        levelOne = acquireAndEquip(levelOne, focus, "holy_symbol", "OFF_HAND");
        State levelTwo = growth.advance(material, growth.prepareAdvance(material, plan, levelOne,
                levelOne.characterClass(), 2, "FIXED_AVERAGE"), null);
        var skeleton = rules.rule("adventure.monster", "monster.skeleton");
        var start = Schema2CombatState.Command.start(List.of(new Deployment(cleric, new Position(0, 0), 0)),
                List.of(new MonsterDeployment(failed, skeleton, new Position(4, 0), 1),
                        new MonsterDeployment(saved, skeleton, new Position(0, 6), 1),
                        new MonsterDeployment(far, skeleton, new Position(7, 1), 1),
                        new MonsterDeployment(goblin, rules.rule("adventure.monster", "monster.goblin"), new Position(0, 1), 1)),
                List.of(cleric, failed, saved, far, goblin));
        var roster = new HashMap<UUID, Schema2CombatRules.Context>();
        roster.put(cleric, new Schema2CombatRules.Context(material, plan, levelTwo));
        var combat = new Schema2CombatRules();
        var opening = resolveOpening(combat, campaign, roster, start, List.of(20, 15, 12, 8, 3)).after();
        assertEquals(cleric, opening.activeActor());
        var covered = meleeStep(combat, roster, opening, Schema2CombatState.Command.setObservationCell(
                new ObservationCellInput(new Position(2, 0), false, false, Cover.TOTAL)), List.of());
        var turn = Schema2CombatState.Command.action(Kind.TURN_UNDEAD, cleric);
        var inexperienced = Map.of(cleric, new Schema2CombatRules.Context(material, plan, levelOne));
        expectRejection("using Turn Undead at Cleric level one", "S2_CHANNEL_DIVINITY_UNAVAILABLE",
                () -> meleeStep(combat, inexperienced, covered, turn, List.of()));

        var dice = new ArrayDeque<>(List.of(5, 18));
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), covered.combatId(), campaign, roster, covered, turn),
                sides -> { expectNumber(20, sides); return dice.removeFirst(); });
        assertTrue(dice.isEmpty());
        assertEquals(List.of(new Roll("TURN_UNDEAD_WIS_D20", failed, 20, 5),
                new Roll("TURN_UNDEAD_WIS_D20", saved, 20, 18)), result.rolls());
        var saves = result.turnUndeadSaves();
        assertEquals(List.of(failed, saved), saves.stream().map(Schema2CombatState.TurnUndeadSave::targetId).toList());
        assertTrue(!saves.getFirst().sawCaster() && saves.getFirst().heardCaster());
        assertTrue(saves.getLast().sawCaster() && saves.getLast().heardCaster());
        assertTrue(!saves.getFirst().check().success() && saves.getLast().check().success());
        for (var save : saves) {
            assertEquals("ability.wisdom", save.check().abilityKey());
            expectNumber(12, save.check().difficultyClass());
        }
        var effect = result.after().monsters().stream().filter(monster -> monster.monsterId().equals(failed))
                .findFirst().orElseThrow().turned();
        assertEquals(cleric, effect.casterId());
        expectNumber(60, effect.expiresAtSecond() - effect.startedAtSecond());
        assertTrue(result.after().monsters().stream().filter(monster -> !monster.monsterId().equals(failed))
                .allMatch(monster -> monster.turned() == null));
        expectNumber(0, activeCombatant(result.after()).actionsRemaining());
        var cost = result.healthChanges().getFirst();
        assertEquals(CLERIC_CHANNEL_DIVINITY_RESOURCE, cost.resource());
        expectNumber(0, resource(cost.after(), cost.resource()).current());
        expectNumber(3, resource(cost.after(), rules.rule("character.resource", "resource.cleric.slot1")).current());
        roster.put(cleric, new Schema2CombatRules.Context(material, plan, cost.after()));

        var monsterTurn = meleeStep(combat, roster, result.after(), Schema2CombatState.Command.action(Kind.END_TURN, cleric), List.of());
        assertEquals(failed, monsterTurn.activeActor());
        var bow = new EntryIdentity(skeleton, "actions", skeleton.moduleKey(), "shortbow");
        expectRejection("attacking while turned", "S2_TURN_UNDEAD_ACTION",
                () -> meleeStep(combat, roster, monsterTurn, Schema2CombatState.Command.monsterAttack(failed, cleric, bow), List.of()));
        expectRejection("moving toward the cleric while turned", "S2_TURN_UNDEAD_PATH",
                () -> meleeStep(combat, roster, monsterTurn, Schema2CombatState.Command.move(failed, List.of(new Position(3, 0))), List.of()));
        expectRejection("dodging while a retreat is possible", "S2_TURN_UNDEAD_MUST_FLEE",
                () -> meleeStep(combat, roster, monsterTurn, Schema2CombatState.Command.action(Kind.DODGE, failed), List.of()));
        var dash = meleeStep(combat, roster, monsterTurn, Schema2CombatState.Command.action(Kind.DASH, failed), List.of());
        var farther = new Position(5, 0);
        var moved = meleeStep(combat, roster, dash, Schema2CombatState.Command.move(failed, List.of(farther)), List.of());
        assertEquals(farther, activeCombatant(moved).position());
        expectNumber(0, activeCombatant(moved).actionsRemaining());
        var endTurn = Schema2CombatState.Command.action(Kind.END_TURN, failed);
        expectRejection("ending while more retreat is possible", "S2_TURN_UNDEAD_MUST_FLEE",
                () -> meleeStep(combat, roster, moved, endTurn, List.of()));
        var remaining = IntStream.rangeClosed(6, 16).mapToObj(x -> new Position(x, 0)).toList();
        var retreated = meleeStep(combat, roster, moved, Schema2CombatState.Command.move(failed, remaining), List.of());
        assertEquals(new Position(16, 0), activeCombatant(retreated).position());
        expectNumber(120, activeCombatant(retreated).movementSpentHalfFeet());
        assertEquals(saved, meleeStep(combat, roster, retreated, endTurn, List.of()).activeActor());
    }

    private void verifyClericPreserveLife() {
        UUID campaign = UUID.randomUUID(), cleric = UUID.randomUUID(), fighter = UUID.randomUUID();
        UUID focus = UUID.randomUUID(), undead = UUID.randomUUID();
        var material = rules.projection();
        var plan = rules.initialPlan(campaign, cleric, Schema2PreparationIdentity.random(), "cleric", "acolyte");
        var fighterPlan = rules.initialPlan(campaign, fighter, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var growth = new Schema2CharacterProgressionRules();
        var health = new Schema2CharacterHealthRules();
        RuleIdentity slots = rules.rule("character.resource", "resource.cleric.slot1");
        State spent = growth.spendOrdinary(material, initial(plan, "cleric"), slots, 1);
        assertEquals(new ResourceState(slots, 1, 2, false), resource(spent, slots));
        State advanced = growth.advance(material, growth.prepareAdvance(material, plan, spent, spent.characterClass(),
                2, "FIXED_AVERAGE"), null);
        assertEquals(new ResourceState(slots, 2, 3, false), resource(advanced, slots));
        assertEquals(spent.knownCantrips(), advanced.knownCantrips());
        expectRejection("advancing a Life cleric to level three", "S2_GROWTH_LEVEL_UNSUPPORTED",
                () -> growth.prepareAdvance(material, plan, advanced, advanced.characterClass(), 3, "FIXED_AVERAGE"));
        expectRejection("spending Channel Divinity as an ordinary resource", "S2_RESOURCE_FEATURE_OWNER_REQUIRED",
                () -> growth.spendOrdinary(material, advanced, CLERIC_CHANNEL_DIVINITY_RESOURCE, 1));

        State wounded = health.applyDamage(material, advanced, 14, false).state();
        State freshFighter = growth.initial(material, fighterPlan, UUID.randomUUID(), rules.initialAbilities("fighter"),
                rules.initialChoices("fighter"));
        State woundedFighter = health.applyDamage(material, freshFighter, 11, false).state();
        expectNumber(1, wounded.hitPoints());
        expectNumber(1, woundedFighter.hitPoints());
        var roster = new HashMap<UUID, Schema2CombatRules.Context>();
        roster.put(cleric, new Schema2CombatRules.Context(material, plan, wounded));
        roster.put(fighter, new Schema2CombatRules.Context(material, fighterPlan, woundedFighter));
        var combat = new Schema2CombatRules();
        var start = Schema2CombatState.Command.start(List.of(new Deployment(cleric, new Position(0, 0), 0),
                new Deployment(fighter, new Position(1, 0), 0)),
                List.of(new MonsterDeployment(undead, rules.rule("adventure.monster", "monster.skeleton"), new Position(0, 1), 1)),
                List.of(cleric, fighter, undead));
        var battle = resolveOpening(combat, campaign, roster, start, List.of(20, 9, 4)).after();
        var preserve = Schema2CombatState.Command.preserveLife(cleric,
                List.of(new HealingAllocation(cleric, 6), new HealingAllocation(fighter, 4)));
        expectRejection("presenting no holy symbol", "S2_CHANNEL_DIVINITY_UNAVAILABLE",
                () -> meleeStep(combat, roster, battle, preserve, List.of()));
        State equipped = acquireAndEquip(wounded, focus, "holy_symbol", "OFF_HAND");
        roster.put(cleric, new Schema2CombatRules.Context(material, plan, equipped));

        verifyClericLevelTwoCasts(combat, roster, battle, cleric, fighter, undead, focus, slots);

        for (var invalid : List.of(List.of(new HealingAllocation(cleric, 7)),
                List.of(new HealingAllocation(cleric, 6), new HealingAllocation(fighter, 5)),
                List.of(new HealingAllocation(undead, 1)))) {
            expectRejection("allocating more healing than the target can receive", "S2_PRESERVE_LIFE_ALLOCATION",
                    () -> meleeStep(combat, roster, battle, Schema2CombatState.Command.preserveLife(cleric, invalid), List.of()));
        }
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), battle.combatId(), campaign, roster, battle, preserve),
                sides -> { throw new AssertionError("Preserve Life rolled a die"); });
        expectNumber(0, activeCombatant(result.after()).actionsRemaining());
        assertTrue(result.rolls().isEmpty());
        var changes = result.healthChanges();
        expectNumber(3, changes.size());
        var cost = changes.getFirst();
        assertEquals(CLERIC_CHANNEL_DIVINITY_RESOURCE, cost.resource());
        assertEquals(new ResourceState(slots, 2, 3, false), resource(cost.after(), slots));
        var self = changes.stream().filter(change -> change.healing() && change.characterId().equals(cleric)).findFirst().orElseThrow();
        var ally = changes.stream().filter(change -> change.healing() && change.characterId().equals(fighter)).findFirst().orElseThrow();
        assertEquals(cost.after(), self.before());
        expectNumber(7, self.after().hitPoints());
        expectNumber(5, ally.after().hitPoints());
        assertEquals(self.after().maximumHitPoints() / 2, self.after().hitPoints());
        assertTrue(ally.after().hitPoints() <= ally.after().maximumHitPoints() / 2);
        expectNumber(0, resource(self.after(), cost.resource()).current());
        verifyChannelDivinityRest(growth, self.after(), slots);
        verifyPreserveLifeMonsterTargets(false);
    }

    private void verifyClericLevelTwoCasts(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> initialRoster,
            Battle opening, UUID cleric, UUID fighter, UUID undead, UUID focus, RuleIdentity slots) {
        var roster = new HashMap<>(initialRoster);
        var lifeCasting = rules.rule("character.spellcasting", "spellcasting.life_domain");
        var bless = new CastInput(lifeCasting, rules.rule("adventure.spell", "spell.bless"), List.of(fighter), focus);
        var blessed = castClericSpell(combat, roster, opening, cleric, bless, List.of());
        assertEquals(List.of(fighter), blessed.after().ongoingEffects().getFirst().targets());
        assertEquals(new ResourceState(slots, 1, 3, false), resource(roster.get(cleric).character(), slots));

        var next = nextClericTurn(combat, roster, blessed.after(), cleric);
        var cure = new CastInput(lifeCasting, rules.rule("adventure.spell", "spell.cure_wounds"), List.of(fighter), null);
        var cured = castClericSpell(combat, roster, next, cleric, cure,
                List.of(new Roll("CURE_WOUNDS_HEALING", cleric, 8, 4)));
        var exhaustedSlots = new ResourceState(slots, 0, 3, false);
        assertEquals(exhaustedSlots, resource(roster.get(cleric).character(), slots));
        expectNumber(8, roster.get(fighter).character().hitPoints());

        var readyForCantrip = nextClericTurn(combat, roster, cured.after(), cleric);
        expectRejection("casting another ranked spell with exhausted slots", "S2_SPELL_SLOT_UNAVAILABLE",
                () -> castClericSpell(combat, roster, readyForCantrip, cleric, cure, List.of()));
        assertEquals(exhaustedSlots, resource(roster.get(cleric).character(), slots));
        var flame = knownCantrip("cleric", "spell.sacred_flame", undead);
        var burned = castClericSpell(combat, roster, readyForCantrip, cleric, flame,
                List.of(new Roll("SACRED_FLAME_DEX_D20", undead, 20, 7), new Roll("SACRED_FLAME_DAMAGE", cleric, 8, 4)));
        assertTrue(burned.healthChanges().stream().noneMatch(change -> change.resource() != null));
        assertEquals(exhaustedSlots, resource(roster.get(cleric).character(), slots));
        expectNumber(9, burned.after().monsters().getFirst().hitPoints());
    }

    private static Battle nextClericTurn(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            Battle battle, UUID cleric) {
        do {
            var prepared = combat.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster, battle,
                    Schema2CombatState.Command.action(Kind.END_TURN, battle.activeActor()));
            var ended = combat.resolve(prepared, sides -> { throw new AssertionError("Turn change drew a die"); });
            applyCharacterChanges(roster, ended);
            battle = ended.after();
        } while (!cleric.equals(battle.activeActor()));
        return battle;
    }

    private static void applyCharacterChanges(Map<UUID, Schema2CombatRules.Context> roster, Resolution result) {
        for (var change : result.healthChanges()) {
            var prior = roster.get(change.characterId());
            assertEquals(prior.character(), change.before());
            roster.put(change.characterId(), new Schema2CombatRules.Context(prior.material(), prior.initial(),
                    change.after(), prior.sceneSecond() + change.seconds(), prior.sceneGrid()));
        }
    }

    private static Resolution castClericSpell(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            Battle battle, UUID caster, CastInput spell, List<Roll> expected) {
        var result = resolveCombatDice(combat, roster, battle, Schema2CombatState.Command.cast(caster, spell), expected);
        var cast = result.after().flows().getLast().casts().getFirst();
        assertEquals(Schema2CombatState.CastStatus.RESOLVED, cast.status());
        expectNumber(spell.slotLevel(), cast.slotLevel());
        assertEquals(spell.spell(), cast.spell());
        applyCharacterChanges(roster, result);
        return result;
    }

    private static Resolution resolveCombatDice(Schema2CombatRules combat, Map<UUID, Schema2CombatRules.Context> roster,
            Battle battle, Schema2CombatState.Command command, List<Roll> expected) {
        var dice = new ArrayDeque<>(expected);
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(),
                roster, battle, command), sides -> {
            var roll = dice.removeFirst();
            expectNumber(roll.sides(), sides);
            return roll.value();
        });
        assertTrue(dice.isEmpty());
        assertEquals(expected, result.rolls());
        return result;
    }

    private void verifyPreserveLifeMonsterTargets(boolean includeConstruct) {
        UUID campaign = UUID.randomUUID(), cleric = UUID.randomUUID();
        UUID near = UUID.randomUUID(), far = UUID.randomUUID(), undead = UUID.randomUUID();
        var material = rules.projection();
        var plan = rules.initialPlan(campaign, cleric, Schema2PreparationIdentity.random(), "cleric", "acolyte");
        var growth = new Schema2CharacterProgressionRules();
        State firstLevel = initial(plan, "cleric");
        State advanced = growth.advance(material, growth.prepareAdvance(material, plan, firstLevel,
                firstLevel.characterClass(), 2, "FIXED_AVERAGE"), null);
        State equipped = acquireAndEquip(advanced, UUID.randomUUID(), "holy_symbol", "OFF_HAND");
        var wolf = rules.rule("adventure.monster", "monster.wolf");
        var skeleton = rules.rule("adventure.monster", "monster.skeleton");
        var monsters = new ArrayList<>(List.of(new MonsterDeployment(near, wolf, new Position(6, 0), 1),
                new MonsterDeployment(far, wolf, new Position(7, 0), 1),
                new MonsterDeployment(undead, skeleton, new Position(0, 2), 1)));
        var excluded = new ArrayList<>(List.of(far, undead));
        if (includeConstruct) {
            UUID construct = UUID.randomUUID();
            var fixture = (FinalMonster) find("adventure.monster", "monster.preserve_life_construct_fixture");
            assertEquals(MonsterCreatureType.CONSTRUCT, fixture.definition().statBlock().creatureType());
            monsters.add(new MonsterDeployment(construct, fixture.identity(), new Position(0, 3), 1));
            excluded.add(construct);
        }

        var order = new ArrayList<UUID>();
        order.add(cleric);
        monsters.forEach(monster -> order.add(monster.monsterId()));
        var initiative = IntStream.range(0, order.size()).mapToObj(index -> index == 0 ? 20 : index).toList();
        var roster = Map.of(cleric, new Schema2CombatRules.Context(material, plan, equipped));
        var combat = new Schema2CombatRules();
        var start = Schema2CombatState.Command.start(List.of(new Deployment(cleric, new Position(0, 0), 0)),
                monsters, order);
        var opening = resolveOpening(combat, campaign, roster, start, initiative).after();
        // Every monster starts this probe at 1 HP so a full HP cap cannot explain exclusions.
        var wounded = new Battle(opening.combatId(), opening.campaignId(), opening.combatRule(), opening.status(),
                opening.round(), opening.turnNumber(), opening.activeOrdinal(), opening.version(), opening.combatants(),
                opening.initiative(), opening.flows(), opening.ongoingEffects(), opening.readyPreparations(),
                opening.triggerFacts(), opening.shields(), opening.concentrationHolders(), opening.environmentZones(),
                opening.suppressionCauses(), opening.monsters().stream().map(monster -> monster.withHitPoints(1)).toList(),
                opening.saveDamageBatches(), opening.monsterRests(), opening.meleeControl(), opening.observation());
        assertEquals(Map.of(near, 4), Schema2ChannelDivinityRules.preserveLifeTargets(roster, wounded, cleric));
        for (UUID target : excluded) {
            var rejected = Schema2CombatState.Command.preserveLife(cleric, List.of(new HealingAllocation(target, 1)));
            expectRejection("healing an ineligible wounded monster", "S2_PRESERVE_LIFE_ALLOCATION",
                    () -> meleeStep(combat, roster, wounded, rejected, List.of()));
        }
        var heal = Schema2CombatState.Command.preserveLife(cleric, List.of(new HealingAllocation(near, 4)));
        var resolved = meleeStep(combat, roster, wounded, heal, List.of());
        for (var monster : resolved.monsters())
            expectNumber(monster.monsterId().equals(near) ? 5 : 1, monster.hitPoints());
    }

    private void verifyChannelDivinityRest(Schema2CharacterProgressionRules growth, State spent, RuleIdentity slots) {
        var material = rules.projection();
        var rest = new Schema2CharacterRestRules();
        var shortStart = rest.apply(material, spent, restCommand("REST_STARTED", "SHORT_REST", null, 0), null);
        var elapsed = rest.apply(material, shortStart, restCommand("TIME_ADVANCED", null, "LIGHT", 60), null);
        var shortRest = rest.apply(material, elapsed, restCommand("REST_COMPLETED", null, null, 0), null);
        expectNumber(1, resource(shortRest, CLERIC_CHANNEL_DIVINITY_RESOURCE).current());
        expectNumber(2, resource(shortRest, slots).current());
        var ready = rest.apply(material, shortRest, restCommand("REST_ENDED", null, null, 0), null);
        var used = growth.spend(material, ready, CLERIC_CHANNEL_DIVINITY_RESOURCE, 1);
        var longStart = rest.apply(material, used, restCommand("REST_STARTED", "LONG_REST", null, 0), null);
        var slept = rest.apply(material, longStart, restCommand("TIME_ADVANCED", null, "SLEEP", 480), null);
        var longRest = rest.apply(material, slept, restCommand("REST_COMPLETED", null, null, 0), null);
        expectNumber(1, resource(longRest, CLERIC_CHANNEL_DIVINITY_RESOURCE).current());
        expectNumber(3, resource(longRest, slots).current());
    }

    private static Command restCommand(String kind, String rest, String activity, int minutes) {
        return new Command(kind, null, 0, null, null, null, GrowthChoices.EMPTY,
                new RestInput(rest, activity, minutes, 0, Map.of()));
    }

    private static ResourceState resource(State state, RuleIdentity identity) {
        return state.resources().stream().filter(row -> row.identity().equals(identity)).findFirst().orElseThrow();
    }

    private void verifyWizardSpellbook() {
        var books = new Schema2WizardSpellbookRules();
        State wizard = initializeSpellbook(books, initial("wizard"));
        expectNumber(6, wizard.spellbook().learned().size());
        expectNumber(2, wizard.spellbook().prepared().size());
        books.validateState(rules.projection(), wizard);
        assertTrue(rules.metadata().catalog().stream().anyMatch(row -> row.key().equals("spell.burning_hands") && row.executable()));
        assertTrue(rules.metadata().catalog().stream().anyMatch(row -> row.key().equals("spell.alarm") && !row.executable()));
        assertTrue(rules.metadata().catalog().stream().anyMatch(row -> row.key().equals("feature.wizard_arcane_recovery") && row.executable()));
        rejection(() -> rules.rule("adventure.spell", "spell.fireball"));
    }

    private void verifyEquipmentProfiles() {
        FinalItem plate = (FinalItem) find("equipment.item", "item.plate");
        expectNumber(18, plate.definition().armorClass());
        expectNumber(15, plate.definition().strengthMinimum());
        FinalWeaponAttack greatsword = (FinalWeaponAttack) find("equipment.weapon_attack", "weapon_attack.greatsword");
        expectNumber(2, greatsword.definition().diceCount());
        expectNumber(6, greatsword.definition().diceSides());
        assertEquals(WeaponAbilityPolicy.STRENGTH, greatsword.definition().abilityPolicy());
        assertEquals(DamageType.SLASHING, greatsword.definition().damageType());
        FinalWeaponAttack rapier = (FinalWeaponAttack) find("equipment.weapon_attack", "weapon_attack.rapier");
        assertEquals(WeaponAbilityPolicy.FINESSE, rapier.definition().abilityPolicy());
    }

    private void verifyMonsterMelee(boolean variant) {
        UUID campaign = UUID.randomUUID(), hound = UUID.randomUUID(), guard = UUID.randomUUID(), witness = UUID.randomUUID();
        var material = rules.projection();
        var identity = Schema2PreparationIdentity.random();
        var guardPlan = rules.initialPlan(campaign, guard, identity, "fighter", "acolyte");
        var witnessPlan = rules.initialPlan(campaign, witness, identity, "fighter", "acolyte");
        var roster = Map.of(guard, new Schema2CombatRules.Context(material, guardPlan, initial(guardPlan, "fighter")),
                witness, new Schema2CombatRules.Context(material, witnessPlan, initial(witnessPlan, "fighter")));
        var combat = new Schema2CombatRules();
        var monster = rules.rule("adventure.monster", "monster.hell_hound");
        var bite = new EntryIdentity(monster, "actions", monster.moduleKey(), "bite");
        for (int d20 : List.of(6, 12)) {
            UUID scene = UUID.randomUUID();
            var start = Schema2CombatState.Command.start(List.of(
                    new Schema2CombatState.Deployment(guard, new Schema2CombatState.Position(1, 0), 0),
                    new Schema2CombatState.Deployment(witness, new Schema2CombatState.Position(4, 4), 0)),
                    List.of(new Schema2CombatState.MonsterDeployment(hound, monster, new Schema2CombatState.Position(0, 0), 1)),
                    List.of(hound, guard, witness));
            var initiative = new ArrayDeque<>(List.of(3, 2, 20));
            var battle = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, null, start),
                    sides -> initiative.removeFirst()).after();
            assertTrue(initiative.isEmpty());
            assertEquals(hound, battle.activeActor());
            boolean hit = variant || d20 == 12;
            var values = new ArrayDeque<Integer>();
            var dieSizes = new ArrayDeque<Integer>();
            values.add(d20);
            dieSizes.add(20);
            if (hit) {
                values.addAll(List.of(2, 1, 2));
                dieSizes.addAll(variant ? List.of(8, 8, 6) : List.of(8, 6, 6));
            }
            var result = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, battle,
                    Schema2CombatState.Command.monsterAttack(hound, guard, bite)), sides -> {
                expectNumber(dieSizes.removeFirst(), sides);
                return values.removeFirst();
            });
            assertTrue(values.isEmpty() && dieSizes.isEmpty());
            var attack = result.after().flows().getLast().attacks().getFirst();
            assertEquals(bite, attack.monsterAttack().action());
            expectNumber(variant ? 7 : 5, attack.monsterAttack().hitBonus());
            expectNumber(variant ? 10 : 5, attack.monsterAttack().reachFeet());
            expectNumber(d20, attack.firstD20());
            expectNumber(12, attack.armorClass());
            assertEquals(hit, attack.hit());
            expectNumber(hit ? 1 : 0, result.healthChanges().size());
            assertTrue(!activeCombatant(result.after()).actionAvailable() && activeCombatant(result.after()).reactionAvailable());
            if (hit) {
                var components = attack.monsterAttack().damageComponents();
                assertEquals(List.of(DamageType.PIERCING, DamageType.FIRE), components.stream().map(c -> c.damageType()).toList());
                expectNumber(variant ? 7 : 5, components.getFirst().effectiveDamage());
                expectNumber(3, components.getLast().effectiveDamage());
                var health = result.healthChanges().getFirst();
                expectNumber(variant ? 10 : 8, attack.damageAmount());
                expectNumber(attack.damageAmount(), health.before().hitPoints() - health.after().hitPoints());
            }
        }
    }

    private void verifyWolfBite(int dc, Schema2CombatState.OnHitOutcome expectedOutcome) {
        UUID campaign = UUID.randomUUID(), scene = UUID.randomUUID();
        UUID attacker = UUID.randomUUID(), target = UUID.randomUUID(), ally = UUID.randomUUID();
        var material = rules.projection();
        var wolf = (FinalMonster) find("adventure.monster", "monster.wolf");
        assertTrue(wolf.enabled());
        var definition = wolf.definition();
        expectNumber(393, definition.sourcePage());
        var block = definition.statBlock();
        assertEquals(MonsterCreatureType.BEAST, block.creatureType());
        assertEquals(new MonsterAbilities(12, 15, 12, 3, 12, 6), block.abilities());
        expectNumber(13, block.armorClass());
        expectNumber(40, block.walkSpeedFeet());
        assertEquals(List.of(MonsterTraitScope.PERCEPTION_HEARING_SMELL_ONLY,
                MonsterTraitScope.ATTACK_ROLL_PACK_TACTICS_ONLY), block.traits().stream().map(MonsterTrait::scope).toList());

        var bite = new EntryIdentity(wolf.identity(), "actions", "srd51_magic", "bite");
        var profile = material.projection().entries().stream().filter(FinalEntry::enabled).map(FinalEntry::entry)
                .filter(MonsterActionEntry.class::isInstance).map(MonsterActionEntry.class::cast)
                .filter(entry -> entry.identity().equals(bite)).findFirst().orElseThrow().actionProfile();
        expectNumber(393, profile.sourcePage());
        assertEquals(new MonsterOnHitSave(dc), profile.attackProfile().onHit());

        var plan = rules.initialPlan(campaign, ally, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var roster = Map.of(ally, new Schema2CombatRules.Context(material, plan, initial(plan, "fighter")));
        var start = Schema2CombatState.Command.start(
                List.of(new Schema2CombatState.Deployment(ally, new Schema2CombatState.Position(1, 1), 1)),
                List.of(new Schema2CombatState.MonsterDeployment(attacker, wolf.identity(), new Schema2CombatState.Position(0, 0), 1),
                        new Schema2CombatState.MonsterDeployment(target, wolf.identity(), new Schema2CombatState.Position(1, 0), 0)),
                List.of(attacker, target, ally));
        var combat = new Schema2CombatRules();
        var initiative = new ArrayDeque<>(List.of(3, 20, 2));
        var battle = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, null, start), sides -> {
            expectNumber(20, sides);
            return initiative.removeFirst();
        }).after();
        assertTrue(initiative.isEmpty());
        assertEquals(attacker, battle.activeActor());
        expectNumber(11, battle.monsters().stream().filter(monster -> monster.monsterId().equals(target))
                .findFirst().orElseThrow().hitPoints());
        assertTrue(!battle.combatants().stream().filter(actor -> actor.characterId().equals(target)).findFirst().orElseThrow().prone());

        var values = new ArrayDeque<>(List.of(12, 5, 2, 3, 10));
        var dieSizes = new ArrayDeque<>(List.of(20, 20, 4, 4, 20));
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, battle,
                Schema2CombatState.Command.monsterAttack(attacker, target, bite)), sides -> {
            expectNumber(dieSizes.removeFirst(), sides);
            return values.removeFirst();
        });
        assertTrue(values.isEmpty() && dieSizes.isEmpty());
        assertEquals(List.of(new Schema2CombatState.Roll("ATTACK_D20", attacker, 20, 12),
                new Schema2CombatState.Roll("ATTACK_D20_SECOND", attacker, 20, 5),
                new Schema2CombatState.Roll("MONSTER_ATTACK_DAMAGE_PIERCING", attacker, 4, 2),
                new Schema2CombatState.Roll("MONSTER_ATTACK_DAMAGE_PIERCING", attacker, 4, 3),
                new Schema2CombatState.Roll("MONSTER_HIT_STR_D20", target, 20, 10)), result.rolls());
        var attack = result.after().flows().getLast().attacks().getFirst();
        assertTrue(attack.hit() && !attack.critical() && attack.advantage());
        expectNumber(12, attack.firstD20());
        expectNumber(5, attack.secondD20());
        expectNumber(12, attack.selectedD20());
        expectNumber(13, attack.armorClass());
        var evidence = attack.monsterAttack();
        assertEquals(bite, evidence.action());
        expectNumber(4, evidence.hitBonus());
        expectNumber(5, evidence.reachFeet());
        assertEquals(List.of(ally), evidence.packTacticsAllies());
        assertEquals(List.of(new Schema2CombatState.AttackDamageComponent(DamageType.PIERCING, 2, 4, 2,
                List.of(2, 3), 7, 7, List.of())), evidence.damageComponents());
        expectNumber(7, attack.damageAmount());
        expectNumber(4, result.after().monsters().stream().filter(monster -> monster.monsterId().equals(target))
                .findFirst().orElseThrow().hitPoints());

        var onHit = evidence.onHit();
        assertEquals(expectedOutcome, onHit.outcome());
        expectNumber(dc, onHit.difficultyClass());
        expectNumber(10, onHit.selectedD20());
        var save = onHit.savingThrow();
        assertEquals("ability.strength", save.abilityKey());
        assertEquals(Schema2CombatState.CheckMode.ROLL, save.mode());
        expectNumber(10, save.firstD20());
        assertEquals(null, save.secondD20());
        expectNumber(1, save.abilityModifier());
        expectNumber(0, save.proficiencyBonus());
        expectNumber(dc, save.difficultyClass());
        expectNumber(11, save.total());
        assertEquals(expectedOutcome == Schema2CombatState.OnHitOutcome.SAVE_SUCCEEDED, save.success());
        assertEquals(expectedOutcome == Schema2CombatState.OnHitOutcome.PRONE_APPLIED, result.after().combatants().stream()
                .filter(actor -> actor.characterId().equals(target)).findFirst().orElseThrow().prone());
    }

    private void verifyMonsterBreathProfile() {
        var breath = rules.projection().projection().entries().stream().map(FinalEntry::entry)
                .filter(MonsterActionEntry.class::isInstance).map(MonsterActionEntry.class::cast)
                .filter(row -> row.identity().entryKey().equals("fire_breath")).findFirst().orElseThrow().actionProfile();
        expectNumber(12, breath.savePolicy().dc());
        expectNumber(6, breath.damageProfile().diceCount());
        expectNumber(15, breath.area().lengthFeet());
        expectNumber(5, breath.recharge().minimumRoll());
    }

    private void verifyObserverHiding() {
        UUID campaign = UUID.randomUUID(), scene = UUID.randomUUID();
        UUID goblin = UUID.randomUUID(), wizard = UUID.randomUUID(), fighter = UUID.randomUUID();
        var goblinRule = (FinalMonster) find("adventure.monster", "monster.goblin");
        assertEquals("srd51_magic", goblinRule.identity().moduleKey());
        expectNumber(315, goblinRule.definition().sourcePage());
        var block = goblinRule.definition().statBlock();
        assertEquals(MonsterSize.SMALL, block.size());
        expectNumber(15, block.armorClass());
        expectNumber(7, block.hitPoints());
        expectNumber(9, block.passivePerception());
        assertEquals(List.of(new MonsterSkillBonus("skill.stealth", 6)), block.skills());
        var scimitar = new EntryIdentity(goblinRule.identity(), "actions", "srd51_magic", "scimitar");
        var scimitarProfile = rules.projection().projection().entries().stream().filter(FinalEntry::enabled)
                .map(FinalEntry::entry).filter(MonsterActionEntry.class::isInstance).map(MonsterActionEntry.class::cast)
                .filter(action -> action.identity().equals(scimitar)).findFirst().orElseThrow().actionProfile();
        assertEquals(new MonsterAttackProfile(4, 5, List.of(new MonsterAttackDamage(DamageType.SLASHING, 1, 6, 2)), null),
                scimitarProfile.attackProfile());

        var identity = Schema2PreparationIdentity.random();
        var wizardPlan = rules.initialPlan(campaign, wizard, identity, "wizard", "acolyte");
        var fighterPlan = rules.initialPlan(campaign, fighter, identity, "fighter", "acolyte");
        var material = rules.projection();
        var roster = Map.of(wizard, new Schema2CombatRules.Context(material, wizardPlan, initial(wizardPlan, "wizard")),
                fighter, new Schema2CombatRules.Context(material, fighterPlan, initial(fighterPlan, "fighter")));
        var hidingCell = new Position(1, 1);
        var intervening = new Position(2, 1);
        var wizardCell = new Position(4, 1);
        var start = Schema2CombatState.Command.start(
                List.of(new Deployment(wizard, wizardCell, 0), new Deployment(fighter, new Position(1, 4), 0)),
                List.of(new MonsterDeployment(goblin, goblinRule.identity(), hidingCell, 1)),
                List.of(goblin, wizard, fighter));
        var combat = new Schema2CombatRules();
        var initiative = new ArrayDeque<>(List.of(12, 8, 20));
        var opening = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, null, start), sides -> {
            expectNumber(20, sides);
            return initiative.removeFirst();
        }).after();
        assertTrue(initiative.isEmpty());
        assertEquals(goblin, opening.activeActor());
        var ready = meleeStep(combat, roster, opening, Schema2CombatState.Command.setObservationCell(
                new ObservationCellInput(hidingCell, true, false, Cover.NONE)), List.of());
        var covered = meleeStep(combat, roster, ready, Schema2CombatState.Command.setObservationCell(
                new ObservationCellInput(intervening, false, false, Cover.HALF)), List.of());
        var hidden = meleeStep(combat, roster, covered, Schema2CombatState.Command.action(Kind.NIMBLE_HIDE, goblin), List.of(5));
        var hide = hidden.observation().checks().getLast();
        assertEquals(goblinRule.identity(), hide.rule());
        assertEquals("skill.stealth", hide.monsterSkill());
        assertEquals(new Schema2CombatState.ObservationRoll(5, null, 5, 2, 4, false, 11), hide.roll());
        var contests = new HashMap<UUID, Integer>();
        hide.contests().forEach(contest -> contests.put(contest.counterpartId(), contest.opposingScore()));
        assertEquals(Map.of(wizard, 10, fighter, 12), contests);
        assertTrue(hide.nimbleEscape() && !Schema2ObservationRules.visible(hidden, wizard, goblin));
        assertTrue(Schema2ObservationRules.visible(hidden, fighter, goblin));
        assertEquals(hidingCell, Schema2ObservationRules.knownPosition(hidden, wizard, goblin));
        expectNumber(1, activeCombatant(hidden).actionsRemaining());
        expectNumber(0, activeCombatant(hidden).bonusActionsRemaining());
        var disengage = Schema2CombatState.Command.action(Kind.NIMBLE_DISENGAGE, goblin);
        expectRejection("taking a second Nimble Escape bonus action", "S2_COMBAT_BONUS_ACTION_UNAVAILABLE",
                () -> meleeStep(combat, roster, hidden, disengage, List.of()));
        var disengaged = meleeStep(combat, roster, covered, disengage, List.of());
        assertTrue(activeCombatant(disengaged).disengaged());
        expectNumber(1, activeCombatant(disengaged).actionsRemaining());
        expectNumber(0, activeCombatant(disengaged).bonusActionsRemaining());

        var bow = new EntryIdentity(goblinRule.identity(), "actions", "srd51_magic", "shortbow");
        var shot = Schema2CombatState.Command.monsterAttack(goblin, wizard, bow);
        var attacked = meleeStep(combat, roster, hidden, shot, List.of(7, 9));
        var attack = attacked.flows().getLast().attacks().getFirst();
        assertTrue(attack.advantage() && !attack.targetSeesAttacker() && !attack.hit());
        assertEquals(Cover.HALF, attack.targetCover());
        assertEquals(wizardCell, attack.aimedPosition());
        expectNumber(14, attack.armorClass());
        expectNumber(9, attack.selectedD20());
        expectNumber(4, attack.monsterAttack().hitBonus());
        expectNumber(80, attack.rangedAttack().normalRangeFeet());
        expectNumber(320, attack.rangedAttack().longRangeFeet());
        assertTrue(Schema2ObservationRules.visible(attacked, wizard, goblin));

        var blocked = meleeStep(combat, roster, hidden, Schema2CombatState.Command.setObservationCell(
                new ObservationCellInput(intervening, false, false, Cover.TOTAL)), List.of());
        assertTrue(!Schema2ObservationRules.visible(blocked, goblin, wizard));
        assertEquals(wizardCell, Schema2ObservationRules.knownPosition(blocked, goblin, wizard));
        expectRejection("shooting through total cover", "S2_COMBAT_TOTAL_COVER",
                () -> meleeStep(combat, roster, blocked, shot, List.of()));

        var wizardTurn = meleeStep(combat, roster, hidden, Schema2CombatState.Command.action(Kind.END_TURN, goblin), List.of());
        assertEquals(wizard, wizardTurn.activeActor());
        var searched = meleeStep(combat, roster, wizardTurn, Schema2CombatState.Command.action(Kind.SEARCH, wizard), List.of(12));
        var search = searched.observation().checks().getLast();
        assertEquals(rules.rule("character.proficiency", "proficiency.skill.perception"), search.skill());
        expectNumber(12, search.roll().total());
        assertEquals(List.of(new Schema2CombatState.ObservationContest(goblin, 11, hide.operationId(), false)), search.contests());
        assertTrue(Schema2ObservationRules.visible(searched, wizard, goblin));
        expectNumber(0, activeCombatant(searched).actionsRemaining());
        expectNumber(1, activeCombatant(searched).bonusActionsRemaining());
    }

    private void verifySurpriseInitiative() {
        UUID campaign = UUID.randomUUID(), lookout = UUID.randomUUID(), scout = UUID.randomUUID();
        UUID goblin = UUID.randomUUID(), partner = UUID.randomUUID();
        UUID skeleton = UUID.randomUUID(), secondSkeleton = UUID.randomUUID();
        var identity = Schema2PreparationIdentity.random();
        var roster = Map.of(lookout, openingFighter(campaign, lookout, identity, "ability.intelligence"),
                scout, openingFighter(campaign, scout, identity, "ability.dexterity"));
        var characters = List.of(new Deployment(lookout, new Position(0, 0), 0), new Deployment(scout, new Position(0, 1), 0));
        var goblinRule = rules.rule("adventure.monster", "monster.goblin");
        var skeletonRule = rules.rule("adventure.monster", "monster.skeleton");
        var firstGoblin = new MonsterDeployment(goblin, goblinRule, new Position(3, 0), 1);
        var combat = new Schema2CombatRules();
        var single = Schema2CombatState.Command.start(characters, List.of(firstGoblin), List.of(lookout, scout, goblin))
                .withOpening(new OpeningInput(List.of(new OpeningGroup(List.of(goblin))), List.of()));
        var first = resolveOpening(combat, campaign, roster, single, List.of(8, 19, 12, 1)).after();
        var check = first.observation().checks().getFirst();
        expectNumber(14, check.roll().total());
        var passive = new HashMap<UUID, Integer>();
        check.contests().forEach(contest -> passive.put(contest.counterpartId(), contest.opposingScore()));
        assertEquals(Map.of(lookout, 13, scout, 14), passive);
        assertEquals(lookout, first.activeActor());
        assertTrue(first.surprised(lookout) && !first.surprised(scout));
        assertTrue(!Schema2ObservationRules.visible(first, lookout, goblin) && Schema2ObservationRules.visible(first, scout, goblin));
        var afterTurn = meleeStep(combat, roster, first, Schema2CombatState.Command.action(Kind.END_TURN, lookout), List.of());
        expectNumber(1, afterTurn.round());
        assertTrue(!afterTurn.surprised(lookout));
        assertTrue(afterTurn.combatants().stream().filter(actor -> actor.characterId().equals(lookout)).findFirst().orElseThrow().reactionAvailable());

        var goblins = new OpeningGroup(List.of(goblin, partner));
        var skeletons = new OpeningGroup(List.of(skeleton, secondSkeleton));
        var monsters = List.of(firstGoblin, new MonsterDeployment(partner, goblinRule, new Position(3, 1), 1),
                new MonsterDeployment(skeleton, skeletonRule, new Position(4, 0), 1),
                new MonsterDeployment(secondSkeleton, skeletonRule, new Position(4, 1), 1));
        var ties = List.of(lookout, scout, secondSkeleton, skeleton, partner, goblin);
        var grouped = Schema2CombatState.Command.start(characters, monsters, ties)
                .withOpening(new OpeningInput(List.of(goblins), List.of(goblins, skeletons)));
        var result = resolveOpening(combat, campaign, roster, grouped, List.of(8, 19, 2, 9, 9));
        var battle = result.after();
        assertEquals(List.of(lookout, scout, goblin, skeleton), result.rolls().stream()
                .filter(roll -> roll.purpose().equals("INITIATIVE")).map(Schema2CombatState.Roll::subjectId).toList());
        assertEquals(List.of(lookout, secondSkeleton, skeleton, partner, goblin, scout),
                battle.initiative().stream().map(Schema2CombatState.Initiative::characterId).toList());
        for (var group : List.of(goblins, skeletons)) for (UUID member : group.members()) {
            var row = battle.initiative().stream().filter(entry -> entry.characterId().equals(member)).findFirst().orElseThrow();
            assertEquals(group.members().getFirst(), row.rollSource());
            expectNumber(9, row.d20());
            expectNumber(11, row.total());
        }
        expectNumber(2, battle.observation().checks().size());
        for (var hidden : battle.observation().checks()) {
            assertEquals(goblin, hidden.rollSource());
            expectNumber(14, hidden.roll().total());
        }
        assertTrue(!battle.surprised(lookout) && !Schema2ObservationRules.visible(battle, lookout, goblin));
    }

    private Schema2CombatRules.Context openingFighter(UUID campaign, UUID id, Schema2PreparationIdentity identity,
            String exchangeWithWisdom) {
        var plan = rules.initialPlan(campaign, id, identity, "fighter", "acolyte");
        var abilities = new HashMap<>(ARRAY);
        abilities.put("ability.wisdom", ARRAY.get(exchangeWithWisdom));
        abilities.put(exchangeWithWisdom, ARRAY.get("ability.wisdom"));
        var state = new Schema2CharacterProgressionRules().initial(rules.projection(), plan, UUID.randomUUID(), abilities,
                rules.initialChoices("fighter"));
        return new Schema2CombatRules.Context(rules.projection(), plan, state);
    }

    private static Schema2CombatState.Resolution resolveOpening(Schema2CombatRules combat, UUID campaign,
            Map<UUID, Schema2CombatRules.Context> roster, Schema2CombatState.Command command, List<Integer> raw) {
        var dice = new ArrayDeque<>(raw);
        var prepared = combat.preflight(UUID.randomUUID(), UUID.randomUUID(), campaign, roster, null, command);
        var result = combat.resolve(prepared, sides -> {
            expectNumber(20, sides);
            return dice.removeFirst();
        });
        assertTrue(dice.isEmpty());
        return result;
    }

    private void verifyMonsterTurnMovement() {
        UUID campaign = UUID.randomUUID(), scene = UUID.randomUUID();
        UUID wolfId = UUID.randomUUID(), guard = UUID.randomUUID(), longsword = UUID.randomUUID();
        var material = rules.projection();
        var wolf = (FinalMonster) find("adventure.monster", "monster.wolf");
        expectNumber(40, wolf.definition().statBlock().walkSpeedFeet());

        var plan = rules.initialPlan(campaign, guard, Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var equipment = new Schema2CharacterEquipmentRules();
        State carrying = equipment.apply(material, initial(plan, "fighter"), equipmentCommand("ITEM_ACQUIRED",
                longsword, rules.rule("equipment.item", "item.longsword"), "CARRIED"), longsword);
        State wielding = equipment.apply(material, carrying,
                equipmentCommand("ITEM_EQUIPPED", longsword, null, "MAIN_HAND"), UUID.randomUUID());
        var roster = Map.of(guard, new Schema2CombatRules.Context(material, plan, wielding));
        var start = Schema2CombatState.Command.start(
                List.of(new Schema2CombatState.Deployment(guard, new Schema2CombatState.Position(0, 1), 0)),
                List.of(new Schema2CombatState.MonsterDeployment(wolfId, wolf.identity(), new Schema2CombatState.Position(0, 0), 1)),
                List.of(wolfId, guard));
        var combat = new Schema2CombatRules();
        var initiative = new ArrayDeque<>(List.of(3, 20));
        var opening = combat.resolve(combat.preflight(UUID.randomUUID(), scene, campaign, roster, null, start), sides -> {
            expectNumber(20, sides);
            return initiative.removeFirst();
        }).after();
        assertTrue(initiative.isEmpty());
        assertEquals(wolfId, opening.activeActor());

        var path = IntStream.rangeClosed(1, 9).mapToObj(x -> new Schema2CombatState.Position(x, 0)).toList();
        expectRejection("walking the wolf 45 feet", "S2_COMBAT_MOVEMENT_ALLOWANCE", () ->
                meleeStep(combat, roster, opening, Schema2CombatState.Command.move(wolfId, path), List.of()));
        var paused = meleeStep(combat, roster, opening, Schema2CombatState.Command.move(wolfId, path.subList(0, 8)), List.of());
        var flow = paused.activeFlow();
        var window = flow.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        assertEquals(Schema2CombatState.TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE, window.trigger().kind());
        assertEquals(wolfId, window.trigger().subjectId());
        assertEquals(guard, opportunity.actorId());
        assertEquals(List.of(longsword), opportunity.allowedItems());
        assertEquals(path.getFirst(), activeCombatant(paused).position());
        expectNumber(1, flow.movement().cursor());
        expectNumber(10, activeCombatant(paused).movementSpentHalfFeet());

        var attack = Schema2CombatState.Command.reaction(Kind.DECLARE_OPPORTUNITY_ATTACK, guard, longsword,
                flow.flowKey(), flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
        var afterAttack = meleeStep(combat, roster, paused, attack, List.of(1));
        assertEquals(path.getFirst(), activeCombatant(afterAttack).position());
        assertTrue(afterAttack.combatants().stream().noneMatch(actor -> actor.characterId().equals(guard) && actor.reactionAvailable()));
        var resume = Schema2CombatState.Command.continuation(wolfId, flow.flowKey(), afterAttack.activeFlow().leafFrameKey(), window.windowKey());
        var completed = meleeStep(combat, roster, afterAttack, resume, List.of());
        assertEquals(null, completed.activeFlow());
        assertEquals(path.get(7), activeCombatant(completed).position());
        expectNumber(80, activeCombatant(completed).movementSpentHalfFeet());
        expectNumber(80, completed.flows().getLast().movement().spentHalfFeet());
        expectNumber(activeCombatant(opening).actionsRemaining(), activeCombatant(completed).actionsRemaining());
        expectRejection("walking beyond the wolf's paid limit", "S2_COMBAT_MOVEMENT_ALLOWANCE", () ->
                meleeStep(combat, roster, completed, Schema2CombatState.Command.move(wolfId, List.of(path.getLast())), List.of()));
    }

    private void verifyRuleOrigins() {
        assertEquals("dm_runtime_house_rules", rules.rule("adventure.environment", "environment.antimagic_zone").moduleKey());
        assertEquals("srd51_magic", rules.rule("adventure.spell", "spell.shield").moduleKey());
    }

    private void verifyPlateArmor() {
        State fighter = initial("fighter");
        var equipment = new Schema2CharacterEquipmentRules();
        UUID plate = UUID.randomUUID();
        fighter = equipment.apply(rules.projection(), fighter, equipmentCommand("ITEM_ACQUIRED", plate,
                rules.rule("equipment.item", "item.plate"), "CARRIED"), plate);
        fighter = equipment.apply(rules.projection(), fighter, equipmentCommand("ITEM_EQUIPPED", plate, null, "WORN"), UUID.randomUUID());
        expectNumber(19, equipment.derive(rules.projection(), fighter).armorClass());
    }

    private void verifyDwarfHeavyArmorSpeed() {
        verifyArmorPair(25, 25, 20);
    }

    private void verifyDwarfSpeedAuthorEdit() {
        verifyArmorPair(30, 30, 20);
    }

    private void verifyHeavyArmorPolicyAuthorEdit() {
        verifyArmorPair(25, 20, 30);
        armoredWizard(UUID.randomUUID(), UUID.randomUUID(), "dwarf", 14, 25, 25);
    }

    private void verifyArmorPair(int dwarfBaseSpeed, int dwarfArmoredSpeed, int humanArmoredSpeed) {
        var movement = (FinalMovement) find("character.movement", "movement.dwarf");
        assertEquals(rules.rule("character.race", "race.dwarf"), movement.definition().owner());
        assertEquals("SRD_2014_WALKING_SPEED_V1", movement.definition().algorithm());
        expectNumber(3, movement.definition().sourcePage());
        expectNumber(dwarfBaseSpeed, movement.definition().walkSpeedFeet());

        UUID campaign = UUID.randomUUID(), dwarf = UUID.randomUUID(), human = UUID.randomUUID();
        var roster = Map.of(dwarf, armoredWizard(campaign, dwarf, "dwarf", 8, dwarfBaseSpeed, dwarfArmoredSpeed),
                human, armoredWizard(campaign, human, "human", 8, 30, humanArmoredSpeed));
        verifyArmoredMovement(campaign, roster, dwarf, human, dwarfArmoredSpeed);
        verifyArmoredMovement(campaign, roster, human, dwarf, humanArmoredSpeed);
    }

    private Schema2CombatRules.Context armoredWizard(UUID campaign, UUID actor, String race, int strength,
            int baseSpeed, int armoredSpeed) {
        var material = rules.projection();
        var plan = rules.initialPlan(campaign, actor, Schema2PreparationIdentity.random(), "wizard", "custom_artisan", race);
        assertEquals(rules.rule("character.race", "race." + race), plan.character().sources().race());
        Map<String, Integer> abilities = new HashMap<>(rules.initialAbilities("wizard"));
        String strengthKey = "ability.strength";
        String oldAbility = abilities.entrySet().stream().filter(entry -> entry.getValue() == strength)
                .findFirst().orElseThrow().getKey();
        int oldStrength = abilities.put(strengthKey, strength);
        abilities.put(oldAbility, oldStrength);
        State initial = new Schema2CharacterProgressionRules().initial(material, plan, UUID.randomUUID(), abilities,
                rules.initialChoices("wizard"));
        expectNumber(strength, initial.abilities().get(strengthKey));
        State wizard = initializeSpellbook(new Schema2WizardSpellbookRules(), initial);
        var equipment = new Schema2CharacterEquipmentRules();
        var plate = rules.rule("equipment.item", "item.plate");
        UUID armor = UUID.randomUUID();
        State carrying = equipment.apply(material, wizard, equipmentCommand("ITEM_ACQUIRED", armor, plate, "CARRIED"), armor);
        expectNumber(baseSpeed, equipment.walkingSpeed(material, plan, carrying));
        State wearing = equipment.apply(material, carrying,
                equipmentCommand("ITEM_EQUIPPED", armor, null, "WORN"), UUID.randomUUID());
        expectNumber(armoredSpeed, equipment.walkingSpeed(material, plan, wearing));
        var armorEffects = equipment.derive(material, wearing);
        expectNumber(18, armorEffects.armorClass());
        assertTrue(armorEffects.castingForbidden());
        assertTrue(armorEffects.physicalCheckDisadvantage());
        assertTrue(armorEffects.stealthSkills().contains(rules.rule("character.proficiency", "proficiency.skill.stealth")));
        return new Schema2CombatRules.Context(material, plan, wearing);
    }

    private void verifyArmoredMovement(UUID campaign, Map<UUID, Schema2CombatRules.Context> roster,
            UUID actor, UUID opponent, int expectedSpeed) {
        var combat = new Schema2CombatRules();
        UUID combatId = UUID.randomUUID();
        int cells = expectedSpeed / 5;
        var battle = startBattle(combat, combatId, campaign, roster, actor, opponent,
                new Schema2CombatState.Position(2, cells), List.of(18, 14, 9, 5));
        assertEquals(List.of(14, 5), battle.initiative().stream().map(Schema2CombatState.Initiative::d20).toList());
        var path = IntStream.rangeClosed(1, cells + 1).mapToObj(y -> new Schema2CombatState.Position(0, y)).toList();
        expectRejection("moving five feet beyond armor-adjusted speed", "S2_COMBAT_MOVEMENT_ALLOWANCE", () -> combat.preflight(
                UUID.randomUUID(), combatId, campaign, roster, battle, Schema2CombatState.Command.move(actor, path)));
        var move = Schema2CombatState.Command.move(actor, path.subList(0, cells));
        var moved = combat.resolve(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, battle, move),
                sides -> { throw new AssertionError("Ordinary movement drew a die"); });
        assertEquals(Schema2CombatState.MovementStatus.COMPLETED, moved.after().flows().getLast().movement().status());

        var casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
        var burningHands = rules.rule("adventure.spell", "spell.burning_hands");
        var spell = new Schema2CombatState.CastInput(casting, burningHands, List.of(), null, 1, null, 0);
        expectRejection("casting after movement in untrained plate armor", "S2_SPELL_ARMOR", () -> combat.preflight(
                UUID.randomUUID(), combatId, campaign, roster, moved.after(), Schema2CombatState.Command.cast(actor, spell)));

        var dashed = turnAction(combat, combatId, campaign, roster, moved.after(), actor, Schema2CombatState.Kind.DASH);
        var mover = activeCombatant(dashed);
        assertEquals(path.get(cells - 1), mover.position());
        expectNumber(expectedSpeed * 2, mover.movementSpentHalfFeet());
        expectNumber(expectedSpeed, mover.movementBonus());
        var prone = turnAction(combat, combatId, campaign, roster, dashed, actor, Schema2CombatState.Kind.DROP_PRONE);
        assertTrue(activeCombatant(prone).prone());
        var standing = turnAction(combat, combatId, campaign, roster, prone, actor, Schema2CombatState.Kind.STAND_UP);
        var standingMover = activeCombatant(standing);
        assertEquals(false, standingMover.prone());
        expectNumber(expectedSpeed, standingMover.movementSpentHalfFeet() - mover.movementSpentHalfFeet());
    }

    private static Schema2CombatState.Combatant activeCombatant(Schema2CombatState.Battle battle) {
        return battle.combatants().stream().filter(row -> row.characterId().equals(battle.activeActor())).findFirst().orElseThrow();
    }

    private static Schema2CombatState.Battle turnAction(Schema2CombatRules combat, UUID combatId, UUID campaign,
            Map<UUID, Schema2CombatRules.Context> roster, Schema2CombatState.Battle battle, UUID actor, Schema2CombatState.Kind kind) {
        var command = Schema2CombatState.Command.action(kind, actor);
        return combat.resolve(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, battle, command),
                sides -> { throw new AssertionError(kind + " drew a die"); }).after();
    }

    private void verifyMeleeKnockout(boolean enabled) {
        var health = (FinalHealth) find("adventure.health", "health.srd2014");
        expectNumber(98, health.definition().sourcePage());
        assertEquals(enabled, health.definition().allowMeleeKnockout());
        var ordinary = verifyZeroHitPoints(enabled ? Kind.DECLINE_KNOCKOUT : null, false);
        if (enabled) {
            var knockout = verifyZeroHitPoints(Kind.KNOCK_OUT, false);
            assertEquals(ordinary, knockout);
        }
        verifyZeroHitPoints(null, true);
    }

    private List<CampaignSpaceData.Die> verifyZeroHitPoints(Kind disposition, boolean ranged) {
        var campaign = checkParty("Goblin pass", List.of("Fighter"));
        UUID attacker = campaign.state.characters().getFirst().id();
        String weaponKey = ranged ? "item.shortbow" : "item.longsword";
        UUID weapon = campaign.equipment(attacker, equipmentCommand("ITEM_ACQUIRED", UUID.randomUUID(),
                rules.rule("equipment.item", weaponKey), "CARRIED"));
        if (ranged)
            campaign.equipment(attacker, equipmentCommand("ITEM_ACQUIRED", UUID.randomUUID(),
                    rules.rule("equipment.item", "item.arrow"), "CARRIED"));
        campaign.equipment(attacker, equipmentCommand("ITEM_EQUIPPED", weapon, null, ranged ? "BOTH_HANDS" : "MAIN_HAND"));

        var create = fields("name", "Goblin");
        create.add("monster", CampaignDomainCodec.toJson(rules.rule("adventure.monster", "monster.goblin")));
        UUID target = campaign.apply("monster-create", create).subjectId();
        UUID scene = enterRuleScene(campaign, "Goblin pass", List.of(
                new Deployment(attacker, new Position(0, 0), 0),
                new Deployment(target, new Position(ranged ? 3 : 1, 0), 1)));
        startSceneCombat(campaign, attacker, target);
        campaign.combat(Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, attacker));
        campaign.combat(Schema2CombatState.Command.attack(attacker, target, weapon),
                new CampaignSpaceData.Die(20, 19), new CampaignSpaceData.Die(ranged ? 6 : 8, 6));
        var history = CampaignSpaceCommands.currentBattle(campaign.state);
        var strike = history.current().flows().getLast().attacks().getFirst();
        expectNumber(19, strike.firstD20());
        assertEquals(List.of(6), strike.damageDice());
        expectNumber(ranged ? 7 : 8, strike.damageAmount());
        assertTrue(strike.hit() && !strike.critical());
        var rolls = history.events().getLast().resolution().rolls().stream()
                .map(roll -> new CampaignSpaceData.Die(roll.sides(), roll.value())).toList();

        if (disposition != null) {
            var pending = history.current().activeFlow();
            assertEquals(Schema2CombatState.AttackStatus.DAMAGE_PENDING_OUTCOME, strike.status());
            assertEquals(Schema2CombatState.KnockoutDisposition.PENDING, strike.knockout().disposition());
            expectNumber(7, history.current().monsters().getFirst().hitPoints());
            assertTrue(history.events().getLast().resolution().healthChanges().isEmpty());
            var choice = Schema2CombatState.Command.knockout(disposition, attacker, pending.flowKey(), pending.leafFrameKey());
            if (disposition == Kind.KNOCK_OUT) campaign.combat(choice, new CampaignSpaceData.Die(4, 2));
            else campaign.combat(choice);
        } else {
            assertEquals(null, history.current().activeFlow());
            assertEquals(null, strike.knockout());
        }

        var after = CampaignSpaceCommands.currentBattle(campaign.state).current();
        var settled = after.flows().getLast().attacks().getFirst();
        assertEquals(strike.frameKey(), settled.frameKey());
        expectNumber(strike.selectedD20(), settled.selectedD20());
        assertEquals(strike.damageDice(), settled.damageDice());
        assertEquals(Schema2CombatState.AttackStatus.RESOLVED, settled.status());
        boolean stable = disposition == Kind.KNOCK_OUT;
        if (disposition != null)
            assertEquals(stable ? Schema2CombatState.KnockoutDisposition.KNOCKED_OUT : Schema2CombatState.KnockoutDisposition.DECLINED,
                    settled.knockout().disposition());
        assertEquals(null, after.activeFlow());
        var monster = campaign.state.space().monsters().stream().filter(row -> row.id().equals(target)).findFirst().orElseThrow();
        expectNumber(0, monster.hitPoints());
        assertEquals(!stable, monster.dead());
        assertTrue(monster.prone());
        assertEquals(stable ? 7200L : null, monster.stableRecoverySecond());
        assertEquals(CampaignSpaceData.Ref.scene(scene), CampaignSpaceCommands.position(campaign.state, target).space());
        return rolls;
    }

    private void verifySceneWithdrawal() {
        var campaign = checkParty("Crossing", List.of("Scout", "Sentry"));
        UUID anchor = campaign.state.nodes().getFirst().id();
        UUID scout = campaign.state.characters().getFirst().id(), sentry = campaign.state.characters().getLast().id();
        UUID sword = campaign.equipment(sentry, equipmentCommand("ITEM_ACQUIRED", UUID.randomUUID(),
                rules.rule("equipment.item", "item.longsword"), "CARRIED"));
        campaign.equipment(sentry, equipmentCommand("ITEM_EQUIPPED", sword, null, "MAIN_HAND"));
        var initial = new Position(0, 0);
        var sentryCell = new Position(0, 1);
        var first = new Position(1, 0);
        var exit = new Position(2, 0);
        UUID scene = enterRuleScene(campaign, "Crossing", List.of(
                new Deployment(scout, initial, 0), new Deployment(sentry, sentryCell, 1)));
        startSceneCombat(campaign, scout, sentry);
        campaign.combat(Schema2CombatState.Command.setSceneExit(exit));
        var withdraw = Schema2CombatState.Command.action(Kind.WITHDRAW, scout);
        expectRejection("withdrawing before reaching the exit", "S2_COMBAT_EXIT_NOT_REACHED", () -> campaign.combat(withdraw));
        campaign.combat(Schema2CombatState.Command.move(scout, List.of(first, exit)));
        var paused = CampaignSpaceCommands.currentBattle(campaign.state).current();
        assertEquals(first, activeCombatant(paused).position());
        expectNumber(10, activeCombatant(paused).movementSpentHalfFeet());
        assertTrue(paused.handoff().arrivals().isEmpty());
        expectRejection("withdrawing during an opportunity", "ACTION_FLOW_BUSY", () -> campaign.combat(withdraw));
        var confirmCeasefire = Schema2CombatState.Command.action(Kind.CONFIRM_CEASEFIRE, null);
        expectRejection("confirming ceasefire during an opportunity", "ACTION_FLOW_BUSY", () -> campaign.combat(confirmCeasefire));
        var flow = paused.activeFlow();
        var window = flow.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        assertEquals(sentry, opportunity.actorId());
        assertEquals(List.of(sword), opportunity.allowedItems());
        campaign.combat(Schema2CombatState.Command.reaction(Kind.PASS_REACTION, sentry, null, flow.flowKey(),
                flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey()));
        var returned = CampaignSpaceCommands.currentBattle(campaign.state).current().activeFlow();
        campaign.combat(Schema2CombatState.Command.continuation(scout, returned.flowKey(),
                returned.leafFrameKey(), window.windowKey()));
        var atExit = CampaignSpaceCommands.currentBattle(campaign.state).current();
        assertEquals(exit, activeCombatant(atExit).position());
        expectNumber(20, activeCombatant(atExit).movementSpentHalfFeet());
        assertEquals(List.of(scout), atExit.handoff().arrivals());

        campaign.combat(withdraw);
        var retreat = CampaignSpaceCommands.currentBattle(campaign.state).current();
        assertEquals(Schema2CombatState.Status.ACTIVE, retreat.status());
        assertEquals(sentry, retreat.activeActor());
        assertEquals(scout, retreat.handoff().withdrawals().getFirst().actorId());
        assertEquals(exit, retreat.handoff().withdrawals().getFirst().position());
        var returnedToAnchor = CampaignSpaceCommands.position(campaign.state, scout);
        assertEquals(CampaignSpaceData.Ref.world(anchor), returnedToAnchor.space());
        assertEquals(null, returnedToAnchor.grid());

        long second = campaign.state.space().clock(CampaignSpaceData.Ref.scene(scene)).second();
        campaign.combat(confirmCeasefire);
        var ceasefire = CampaignSpaceCommands.currentBattle(campaign.state).current();
        assertEquals(Schema2CombatState.Status.EXPLORATION, ceasefire.status());
        assertEquals("EXPLORATION", campaign.state.space().scene(scene).mode());
        assertEquals(CampaignSpaceData.Ref.scene(scene), CampaignSpaceCommands.position(campaign.state, sentry).space());
        assertEquals(sentryCell, CampaignSpaceCommands.position(campaign.state, sentry).grid());
        assertEquals(retreat.handoff().withdrawals(), ceasefire.handoff().withdrawals());
        expectNumber(second + 6, campaign.state.space().clock(CampaignSpaceData.Ref.scene(scene)).second());
    }

    private static UUID enterRuleScene(CheckParty campaign, String name, List<Deployment> subjects) {
        UUID world = campaign.state.nodes().getFirst().id();
        UUID scene = campaign.apply("scene-create", fields("name", name, "nodeId", world.toString(), "width", "5",
                "height", "5", "resolution", "RULES")).subjectId();
        var enter = fields("sceneId", scene.toString());
        var placements = new JsonArray();
        for (var subject : subjects) {
            UUID id = subject.characterId();
            long version = CampaignSpaceCommands.position(campaign.state, id).version();
            placements.add(fields("id", id.toString(), "version", Long.toString(version),
                    "x", Integer.toString(subject.position().x()), "y", Integer.toString(subject.position().y()),
                    "side", Integer.toString(subject.side())));
        }
        enter.add("subjects", placements);
        campaign.apply("scene-enter", enter);
        return scene;
    }

    private static void startSceneCombat(CheckParty campaign, UUID first, UUID second) {
        var battle = CampaignSpaceCommands.currentBattle(campaign.state).current();
        var initiative = battle.combatants().stream().map(actor -> new CampaignSpaceData.Die(20,
                actor.characterId().equals(first) ? 20 : 5)).toArray(CampaignSpaceData.Die[]::new);
        campaign.combat(Schema2CombatState.Command.reenter(first, List.of(first, second)), initiative);
        assertEquals(first, CampaignSpaceCommands.currentBattle(campaign.state).current().activeActor());
    }

    private void verifyRangedWeapons(boolean extendedRange) {
        var campaign = checkParty("Archery field", List.of("Archer"));
        UUID world = campaign.state.nodes().getFirst().id(), archer = campaign.state.characters().getFirst().id();
        UUID bow = campaign.equipment(archer, equipmentCommand("ITEM_ACQUIRED", UUID.randomUUID(),
                rules.rule("equipment.item", "item.shortbow"), "CARRIED"));
        UUID arrow = campaign.equipment(archer, equipmentCommand("ITEM_ACQUIRED", UUID.randomUUID(),
                rules.rule("equipment.item", "item.arrow"), "CARRIED"));
        campaign.equipment(archer, equipmentCommand("ITEM_EQUIPPED", bow, null, "BOTH_HANDS"));
        RuleIdentity skeleton = rules.rule("adventure.monster", "monster.skeleton");
        var create = fields("name", "Skeleton");
        create.add("monster", CampaignDomainCodec.toJson(skeleton));
        UUID target = campaign.apply("monster-create", create).subjectId();
        UUID scene = campaign.apply("scene-create", fields("name", "Range", "nodeId", world.toString(),
                "width", "24", "height", "4", "resolution", "RULES")).subjectId();
        var enter = fields("sceneId", scene.toString());
        var placements = new JsonArray();
        for (UUID id : List.of(archer, target)) {
            long version = CampaignSpaceCommands.position(campaign.state, id).version();
            placements.add(fields("id", id.toString(), "version", Long.toString(version), "x", id.equals(archer) ? "0" : "17",
                    "y", "0", "side", id.equals(archer) ? "0" : "1"));
        }
        enter.add("subjects", placements);
        campaign.apply("scene-enter", enter);
        UUID member = campaign.apply("member-add", fields("name", "Archer's player")).subjectId();
        campaign.apply("control-set", fields("characterId", archer.toString(), "memberId", member.toString(), "controlVersion", "0"));
        campaign.share("SCENE", scene);
        campaign.share("MONSTER", target);
        campaign.combat(Schema2CombatState.Command.reenter(archer, List.of(archer, target)),
                new CampaignSpaceData.Die(20, 18), new CampaignSpaceData.Die(20, 3));
        campaign.combat(Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, archer));

        var access = new CampaignStorageService.AccessSnapshot(new CampaignData.Snapshot(campaign.campaignId, "Range", campaign.state),
                campaign.campaignId, 1, campaign.state.roots().size(), new JsonObject());
        var shot = Schema2CombatState.Command.attack(archer, target, bow);
        var offered = PlayerCandidateFactory.candidates(access, member).stream()
                .filter(option -> CampaignDomainCodec.toJson(shot).equals(option.input().get("command"))).toList();
        expectNumber(1, offered.size());
        assertTrue(offered.getFirst().label().endsWith(extendedRange ? "85 尺（正常射程）" : "85 尺（长射程）"));
        var first = new CampaignSpaceData.Die(20, 15);
        var second = extendedRange ? new CampaignSpaceData.Die(6, 4) : new CampaignSpaceData.Die(20, 6);
        campaign.combat(shot, first, second);
        var battle = CampaignSpaceCommands.currentBattle(campaign.state).current();
        var attack = battle.flows().getLast().attacks().getFirst();
        expectNumber(extendedRange ? 100 : 80, attack.rangedAttack().normalRangeFeet());
        expectNumber(320, attack.rangedAttack().longRangeFeet());
        expectNumber(85, attack.rangedAttack().distanceFeet());
        assertEquals(arrow, attack.rangedAttack().ammunitionItemId());
        assertTrue(campaign.state.characters().getFirst().history().current().equipment().stream().noneMatch(item -> arrow.equals(item.itemId())));
        assertEquals(!extendedRange, attack.disadvantage());
        expectNumber(extendedRange ? 15 : 6, attack.selectedD20());
        assertEquals(extendedRange, attack.hit());
        expectNumber(extendedRange ? 5 : 0, attack.damageAmount());
        expectNumber(extendedRange ? 8 : 13, battle.monsters().getFirst().hitPoints());

        campaign.combat(Schema2CombatState.Command.action(Kind.END_TURN, archer));
        var monsterBow = new EntryIdentity(skeleton, "actions", skeleton.moduleKey(), "shortbow");
        campaign.combat(Schema2CombatState.Command.monsterAttack(target, archer, monsterBow),
                new CampaignSpaceData.Die(20, 18), new CampaignSpaceData.Die(20, 12), new CampaignSpaceData.Die(6, 3));
        var response = CampaignSpaceCommands.currentBattle(campaign.state).current().flows().getLast().attacks().getFirst();
        assertEquals(monsterBow, response.monsterAttack().action());
        expectNumber(80, response.rangedAttack().normalRangeFeet());
        assertTrue(response.disadvantage() && response.hit());
        expectNumber(12, response.selectedD20());
        expectNumber(5, response.damageAmount());
    }

    private void verifyWeaponDamage() {
        var material = rules.projection();
        UUID campaign = UUID.randomUUID(), attacker = UUID.randomUUID(), target = UUID.randomUUID();
        Schema2PreparationIdentity identity = Schema2PreparationIdentity.random();
        var attackerPlan = rules.initialPlan(campaign, attacker, identity, "fighter", "custom_artisan");
        var targetPlan = rules.initialPlan(campaign, target, identity, "fighter", "custom_artisan");
        var equipment = new Schema2CharacterEquipmentRules();
        UUID greatsword = UUID.randomUUID();
        State carrying = equipment.apply(material, initial(attackerPlan, "fighter"), equipmentCommand("ITEM_ACQUIRED",
                greatsword, rules.rule("equipment.item", "item.greatsword"), "CARRIED"), greatsword);
        var oneHanded = equipmentCommand("ITEM_EQUIPPED", greatsword, null, "MAIN_HAND");
        expectRejection("equipping the greatsword in one hand", "S2_EQUIPMENT_HANDS", () ->
                equipment.apply(material, carrying, oneHanded, UUID.randomUUID()));
        State fighter = equipment.apply(material, carrying,
                equipmentCommand("ITEM_EQUIPPED", greatsword, null, "BOTH_HANDS"), UUID.randomUUID());
        var roster = Map.of(attacker, new Schema2CombatRules.Context(material, attackerPlan, fighter),
                target, new Schema2CombatRules.Context(material, targetPlan, initial(targetPlan, "fighter")));
        var combat = new Schema2CombatRules();
        UUID combatId = UUID.randomUUID();
        var battle = startBattle(combat, combatId, campaign, roster, attacker, target);
        var begin = Schema2CombatState.Command.action(Schema2CombatState.Kind.BEGIN_ATTACK, attacker);
        battle = combat.resolve(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, battle, begin),
                sides -> { throw new AssertionError("Beginning the attack drew a die"); }).after();
        var strike = Schema2CombatState.Command.attack(attacker, target, greatsword);
        var dice = new ArrayDeque<>(List.of(14, 3, 4));
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, battle, strike),
                sides -> dice.removeFirst());
        assertTrue(dice.isEmpty());
        assertEquals(List.of(new Schema2CombatState.Roll("ATTACK_D20", attacker, 20, 14),
                new Schema2CombatState.Roll("DAMAGE", attacker, 6, 3),
                new Schema2CombatState.Roll("DAMAGE", attacker, 6, 4)), result.rolls());
        var attack = result.after().flows().getLast().attacks().getFirst();
        assertEquals(greatsword, attack.itemId());
        assertTrue(attack.hit());
        assertEquals(false, attack.critical());
        expectNumber(2, attack.abilityModifier());
        expectNumber(2, attack.proficiencyBonus());
        expectNumber(12, attack.finalArmorClass());
        assertEquals(List.of(3, 4), attack.damageDice());
        expectNumber(9, attack.damageAmount());
        expectNumber(1, result.healthChanges().size());
        var damage = result.healthChanges().getFirst();
        assertEquals(target, damage.characterId());
        expectNumber(11, damage.before().hitPoints());
        expectNumber(9, damage.healthResult().appliedAmount());
        expectNumber(2, damage.after().hitPoints());
    }

    private void verifyWizardEvocation() {
        evocationWizard(initialPlan("wizard"));
    }

    private State evocationWizard(InitialPlan plan) {
        var material = rules.projection();
        var growth = new Schema2CharacterProgressionRules();
        var books = new Schema2WizardSpellbookRules();
        RuleIdentity casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
        var evocation = rules.rule("character.subclass", EVOCATION_SUBCLASS_KEY);
        var sculpt = rules.rule("character.feature", SCULPT_SPELLS_FEATURE_KEY);
        var savant = rules.rule("character.feature", "feature.evocation_savant");
        var choices = rules.initialChoices("wizard", List.of("spell.fire_bolt", "spell.light", "spell.mage_hand"));
        State wizard = initializeSpellbook(books, growth.initial(material, plan, UUID.randomUUID(),
                rules.initialAbilities("wizard"), choices));
        assertTrue(Schema2FeatureSupport.sculptSpellsSource(rules, wizard).isEmpty());
        wizard = growth.advance(material, growth.prepareAdvance(material, plan, wizard,
                rules.rule("character.class", "class.wizard"), 2, "FIXED_AVERAGE",
                new GrowthChoices(evocation, Map.of(), null, Map.of())), null);
        expectNumber(1, wizard.spellbook().learnedThroughLevel());
        assertEquals(evocation, wizard.subclasses().getFirst().subclass());
        assertEquals(List.of(new FeatureState(sculpt, evocation, 2)), wizard.features().stream()
                .filter(row -> row.feature().equals(sculpt)).toList());
        assertTrue(wizard.features().stream().noneMatch(row -> row.feature().equals(savant)));
        wizard = books.apply(material, wizard, Command.spellbook("SPELLBOOK_ADVANCED", new SpellbookInput(casting,
                List.of(rules.rule("adventure.spell", "spell.detect_magic"), rules.rule("adventure.spell", "spell.disguise_self")),
                rules.initialWizardPrepared())));
        expectNumber(2, wizard.spellbook().learnedThroughLevel());
        expectNumber(8, wizard.spellbook().learned().size());
        assertEquals(Set.copyOf(rules.initialWizardPrepared()), Set.copyOf(wizard.spellbook().prepared()));
        var slot = rules.rule("character.resource", "resource.wizard.slot1");
        assertEquals(new ResourceState(slot, 3, 3, false), resource(wizard, slot));
        assertEquals(sculpt, Schema2FeatureSupport.sculptSpellsSource(rules, wizard).orElseThrow());
        books.validateState(material, wizard);
        return wizard;
    }

    private void verifyWizardSculptSpells() {
        UUID campaign = UUID.randomUUID(), wizard = UUID.randomUUID(), ally = UUID.randomUUID();
        UUID firstMonster = UUID.randomUUID(), secondMonster = UUID.randomUUID();
        var material = rules.projection();
        var wizardPlan = rules.initialPlan(campaign, wizard, Schema2PreparationIdentity.random(), "wizard", "custom_artisan");
        var allyPlan = rules.initialPlan(campaign, ally, Schema2PreparationIdentity.random(), "fighter", "custom_artisan");
        var allyContext = new Schema2CombatRules.Context(material, allyPlan, initial(allyPlan, "fighter"));
        var arrow = UUID.randomUUID();
        State restedCaster = new Schema2CharacterEquipmentRules().apply(material, evocationWizard(wizardPlan),
                equipmentCommand("ITEM_ACQUIRED", arrow, rules.rule("equipment.item", "item.arrow"), "CARRIED"), arrow);
        State caster = restedCaster;
        var skeleton = rules.rule("adventure.monster", "monster.skeleton");
        var slots = rules.rule("character.resource", "resource.wizard.slot1");
        var casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
        var burning = rules.rule("adventure.spell", "spell.burning_hands");
        var sculpt = rules.rule("character.feature", SCULPT_SPELLS_FEATURE_KEY);
        var combat = new Schema2CombatRules();
        var start = Schema2CombatState.Command.start(List.of(new Deployment(wizard, new Position(0, 0), 0),
                        new Deployment(ally, new Position(1, 0), 0)),
                List.of(new MonsterDeployment(firstMonster, skeleton, new Position(2, 0), 1),
                        new MonsterDeployment(secondMonster, skeleton, new Position(3, 0), 1)),
                List.of(wizard, ally, firstMonster, secondMonster));
        var allyOnly = List.of(ally);
        var selections = List.of(List.<UUID>of(), List.of(firstMonster), List.of(ally, firstMonster), allyOnly);
        for (var protectedTargets : selections) {
            // Run the ally-only cast separately so the original three casts still exhaust their shared pool.
            boolean separateCast = protectedTargets.equals(allyOnly);
            State beforeCast = separateCast ? restedCaster : caster;
            var roster = new HashMap<>(Map.of(wizard, new Schema2CombatRules.Context(material, wizardPlan, beforeCast), ally, allyContext));
            var battle = resolveOpening(combat, campaign, roster, start, List.of(20, 12, 7, 3)).after();
            assertEquals(wizard, battle.activeActor());
            var input = new CastInput(casting, burning, List.of(), null, 1, null, 0, protectedTargets);
            var released = resolveCombatDice(combat, roster, battle, Schema2CombatState.Command.cast(wizard, input),
                    List.of(new Roll("SPELL_SHARED_DAMAGE", wizard, 6, 1), new Roll("SPELL_SHARED_DAMAGE", wizard, 6, 2),
                            new Roll("SPELL_SHARED_DAMAGE", wizard, 6, 3)));
            var pending = released.after().activeFlow();
            var batch = released.after().saveDamageBatches().getLast();
            var targetIds = batch.targetProof().targets().stream().map(Schema2CombatState.CreatureRef::creatureId).toList();
            assertEquals(Set.of(ally, firstMonster, secondMonster), Set.copyOf(targetIds));
            assertEquals(Set.copyOf(protectedTargets), Set.copyOf(batch.spellSource().sculptedTargets()));
            assertEquals(List.of(1, 2, 3), batch.sharedRoll().dice());
            expectNumber(6, batch.sharedRoll().rawTotal());
            expectNumber(0, activeCombatant(released.after()).actionsRemaining());
            var payment = released.healthChanges().getFirst();
            expectNumber(1, released.healthChanges().size());
            assertEquals(slots, payment.resource());
            expectNumber(1, payment.resourceAmount());
            applyCharacterChanges(roster, released);
            State afterCast = roster.get(wizard).character();
            expectNumber(resource(beforeCast, slots).current() - 1, resource(afterCast, slots).current());
            if (!separateCast) caster = afterCast;

            boolean ordinarilySaves = protectedTargets.size() == 1;
            int d20 = ordinarilySaves ? 18 : 3;
            var expectedSaves = targetIds.stream().filter(id -> !protectedTargets.contains(id))
                    .map(id -> new Roll("SPELL_DEX_D20", id, 20, d20)).toList();
            var completed = resolveCombatDice(combat, roster, released.after(),
                    Schema2CombatState.Command.continueBreath(wizard, pending.flowKey(), pending.leafFrameKey()), expectedSaves);
            assertEquals(null, completed.after().activeFlow());
            var cast = completed.after().flows().getLast().casts().getFirst();
            assertEquals(Schema2CombatState.CastStatus.RESOLVED, cast.status());
            if (protectedTargets.isEmpty()) assertEquals(null, cast.sculptSpells());
            else assertEquals(new Schema2CombatState.SculptSpellSelection(sculpt, input.sculptedTargets()), cast.sculptSpells());
            var done = completed.after().saveDamageBatches().getLast();
            for (int index = 0; index < targetIds.size(); index++) {
                UUID targetId = targetIds.get(index);
                boolean protectedBySculpt = protectedTargets.contains(targetId);
                var check = done.checks().get(index);
                var damage = done.packets().get(index);
                expectNumber(12, check.difficultyClass());
                assertEquals(protectedBySculpt ? Schema2CombatState.CheckMode.AUTO_SUCCESS : Schema2CombatState.CheckMode.ROLL, check.mode());
                assertEquals(protectedBySculpt ? null : Integer.valueOf(d20), check.firstD20());
                assertEquals(protectedBySculpt || ordinarilySaves, check.success());
                int expectedDamage = protectedBySculpt ? 0 : ordinarilySaves ? 3 : 6;
                expectNumber(expectedDamage, damage.damageAmount());
                expectNumber(damage.beforeHitPoints() - expectedDamage, damage.afterHitPoints());
                assertEquals(done.sharedRoll().rollKey(), damage.sharedRollKey());
                if (targetId.equals(ally)) {
                    expectNumber(protectedBySculpt ? 0 : 1, completed.healthChanges().stream()
                            .filter(change -> change.characterId().equals(ally)).count());
                } else {
                    expectNumber(damage.afterHitPoints(), completed.after().monsters().stream()
                            .filter(monster -> monster.monsterId().equals(targetId)).findFirst().orElseThrow().hitPoints());
                }
            }
        }

        UUID scene = UUID.randomUUID();
        var roster = Map.of(wizard, new Schema2CombatRules.Context(material, wizardPlan, caster), ally, allyContext);
        var open = startBattle(combat, scene, campaign, roster, wizard, ally, new Position(4, 0), List.of(20, 5));
        expectRejection("casting Burning Hands after spending the third slot", "S2_SPELL_SLOT_UNAVAILABLE", () ->
                combat.preflight(UUID.randomUUID(), scene, campaign, roster, open, Schema2CombatState.Command.cast(wizard,
                        new CastInput(casting, burning, List.of(), null, 1, null, 0))));
        var bolt = resolveKnownCantrip(combat, scene, campaign, roster, open, wizard,
                knownCantrip("wizard", "spell.fire_bolt", ally), List.of(15, 4));
        assertEquals(List.of(new Roll("ATTACK_D20", wizard, 20, 15), new Roll("FIRE_BOLT_DAMAGE", wizard, 10, 4)), bolt.rolls());
        assertTrue(bolt.ammunitionUses().isEmpty());
        expectNumber(0, resource(caster, slots).current());
        assertEquals(List.of(arrow), caster.equipment().stream().map(item -> item.itemId()).toList());
    }

    private void verifyWizardShieldReaction() {
        UUID campaign = UUID.randomUUID(), wizard = UUID.randomUUID(), attacker = UUID.randomUUID(), weapon = UUID.randomUUID();
        var material = rules.projection();
        var wizardPlan = rules.initialPlan(campaign, wizard, Schema2PreparationIdentity.random(), "wizard", "custom_artisan");
        var fighterPlan = rules.initialPlan(campaign, attacker, Schema2PreparationIdentity.random(), "fighter", "custom_artisan");
        var roster = new HashMap<>(Map.of(wizard, new Schema2CombatRules.Context(material, wizardPlan, evocationWizard(wizardPlan)),
                attacker, new Schema2CombatRules.Context(material, fighterPlan,
                        acquireAndEquip(initial(fighterPlan, "fighter"), weapon, "longsword", "MAIN_HAND"))));
        var combat = new Schema2CombatRules();
        var opening = startBattle(combat, UUID.randomUUID(), campaign, roster, attacker, wizard);
        var begun = meleeStep(combat, roster, opening, Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, attacker), List.of());
        var hit = resolveCombatDice(combat, roster, begun, Schema2CombatState.Command.attack(attacker, wizard, weapon),
                List.of(new Roll("ATTACK_D20", attacker, 20, 10)));
        var paused = hit.after().activeFlow();
        var initialAttack = paused.attacks().getFirst();
        assertTrue(initialAttack.initialHit());
        expectNumber(12, initialAttack.armorClass());
        var window = paused.windows().getLast();
        var opportunity = window.opportunities().getFirst();
        assertEquals(wizard, opportunity.actorId());
        var shield = new CastInput(rules.rule("character.wizard_spellcasting", "spellcasting.wizard"),
                rules.rule("adventure.spell", "spell.shield"), List.of(wizard), null);
        var reaction = Schema2CombatState.Command.reactionSpell(Kind.DECLARE_SHIELD, wizard, shield, paused.flowKey(),
                paused.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
        var protectedWizard = resolveCombatDice(combat, roster, hit.after(), reaction, List.of());
        applyCharacterChanges(roster, protectedWizard);
        var slots = rules.rule("character.resource", "resource.wizard.slot1");
        assertEquals(new ResourceState(slots, 2, 3, false), resource(roster.get(wizard).character(), slots));
        var resume = Schema2CombatState.Command.continuation(attacker, paused.flowKey(),
                protectedWizard.after().activeFlow().leafFrameKey(), window.windowKey());
        var resolved = resolveCombatDice(combat, roster, protectedWizard.after(), resume, List.of());
        var attack = resolved.after().flows().getLast().attacks().getFirst();
        expectNumber(10, attack.selectedD20());
        expectNumber(17, attack.finalArmorClass());
        assertTrue(attack.initialHit());
        assertEquals(false, attack.hit());
        assertTrue(attack.damageDice().isEmpty());
        assertTrue(resolved.healthChanges().isEmpty());
    }

    private void verifyBurningHands() {
        var material = rules.projection();
        UUID campaign = UUID.randomUUID(), wizardId = UUID.randomUUID(), fighterId = UUID.randomUUID();
        Schema2PreparationIdentity identity = Schema2PreparationIdentity.random();
        var wizardPlan = rules.initialPlan(campaign, wizardId, identity, "wizard", "custom_artisan");
        var fighterPlan = rules.initialPlan(campaign, fighterId, identity, "fighter", "custom_artisan");
        State wizard = initializeSpellbook(new Schema2WizardSpellbookRules(), initial(wizardPlan, "wizard"));
        State fighter = initial(fighterPlan, "fighter");
        var roster = Map.of(wizardId, new Schema2CombatRules.Context(material, wizardPlan, wizard),
                fighterId, new Schema2CombatRules.Context(material, fighterPlan, fighter));
        var combat = new Schema2CombatRules();
        UUID combatId = UUID.randomUUID();
        var battle = startBattle(combat, combatId, campaign, roster, wizardId, fighterId);
        RuleIdentity casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
        var burning = new Schema2CombatState.CastInput(casting, rules.rule("adventure.spell", "spell.burning_hands"), List.of(), null, 1, null, 0);
        var spell = new Schema2SpellRules().prepare(roster, battle, wizardId, burning);
        assertEquals(Schema2SpellRules.BURNING_HANDS, spell.spell().algorithm());
        Objects.requireNonNull(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, battle,
                Schema2CombatState.Command.cast(wizardId, burning)));

        var mutableRoster = new HashMap<>(roster);
        var emptyCone = new CastInput(casting, burning.spell(), List.of(), null, 1, null, 4);
        var declaration = resolveCombatDice(combat, mutableRoster, battle, Schema2CombatState.Command.cast(wizardId, emptyCone), List.of());
        applyCharacterChanges(mutableRoster, declaration);
        var flow = declaration.after().activeFlow();
        assertEquals(Schema2CombatState.BatchStatus.ROLLED, declaration.after().saveDamageBatches().getLast().status());
        var completion = resolveCombatDice(combat, mutableRoster, declaration.after(),
                Schema2CombatState.Command.continueBreath(wizardId, flow.flowKey(), flow.leafFrameKey()), List.of());
        assertEquals(Schema2CombatState.BatchStatus.NO_TARGETS, completion.after().saveDamageBatches().getLast().status());
        assertEquals(null, completion.after().activeFlow());

        verifyUpcastBurningHands(combat, wizardPlan, fighterPlan, fighter);
    }

    private void verifyUpcastBurningHands(Schema2CombatRules combat, InitialPlan wizardPlan, InitialPlan fighterPlan, State fighter) {
        var material = rules.projection();
        var growth = new Schema2CharacterProgressionRules();
        var books = new Schema2WizardSpellbookRules();
        var casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
        var burning = rules.rule("adventure.spell", "spell.burning_hands");
        var secondLevel = evocationWizard(wizardPlan);
        var advanced = growth.advance(material, growth.prepareAdvance(material, wizardPlan, secondLevel,
                secondLevel.characterClass(), 3, "FIXED_AVERAGE", GrowthChoices.EMPTY), null);
        var wizard = books.apply(material, advanced, Command.spellbook("SPELLBOOK_ADVANCED", new SpellbookInput(casting,
                List.of(rules.rule("adventure.spell", "spell.expeditious_retreat"), rules.rule("adventure.spell", "spell.false_life")),
                advanced.spellbook().prepared())));
        UUID wizardId = wizardPlan.characterId(), fighterId = fighterPlan.characterId();
        var roster = new HashMap<>(Map.of(wizardId, new Schema2CombatRules.Context(material, wizardPlan, wizard),
                fighterId, new Schema2CombatRules.Context(material, fighterPlan, fighter)));
        var battle = startBattle(combat, UUID.randomUUID(), wizardPlan.campaignId(), roster, wizardId, fighterId);
        var invalid = new CastInput(casting, burning, List.of(), null, 2, null, 0, List.of(fighterId));
        expectRejection("protecting a target with second-rank Burning Hands", "S2_SPELL_SCULPT_UNAVAILABLE", () ->
                combat.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster, battle,
                        Schema2CombatState.Command.cast(wizardId, invalid)));
        var ordinary = new CastInput(casting, burning, List.of(), null, 2, null, 0);
        var released = resolveCombatDice(combat, roster, battle, Schema2CombatState.Command.cast(wizardId, ordinary),
                Collections.nCopies(4, new Roll("SPELL_SHARED_DAMAGE", wizardId, 6, 1)));
        applyCharacterChanges(roster, released);
        var slots = rules.rule("character.resource", "resource.wizard.slot2");
        assertEquals(new ResourceState(slots, 1, 2, false), resource(roster.get(wizardId).character(), slots));
        var flow = released.after().activeFlow();
        var ended = resolveCombatDice(combat, roster, released.after(),
                Schema2CombatState.Command.continueBreath(wizardId, flow.flowKey(), flow.leafFrameKey()),
                List.of(new Roll("SPELL_DEX_D20", fighterId, 20, 16)));
        var batch = ended.after().saveDamageBatches().getLast();
        assertTrue(batch.spellSource().sculptedTargets().isEmpty());
        expectNumber(4, batch.sharedRoll().rawTotal());
        assertTrue(batch.checks().getFirst().success());
        expectNumber(2, batch.packets().getFirst().damageAmount());
    }

    private void verifyKnownCombatCantrips() {
        UUID campaign = UUID.randomUUID(), wizard = UUID.randomUUID(), cleric = UUID.randomUUID();
        var wizardContext = cantripCharacter(campaign, wizard, "wizard", List.of("spell.fire_bolt", "spell.light", "spell.mage_hand"));
        var clericContext = cantripCharacter(campaign, cleric, "cleric", List.of("spell.sacred_flame", "spell.guidance", "spell.thaumaturgy"));
        var roster = Map.of(wizard, wizardContext, cleric, clericContext);
        assertEquals(null, wizardContext.character().spellbook());

        var combat = new Schema2CombatRules();
        UUID fireScene = UUID.randomUUID();
        var fireBattle = startBattle(combat, fireScene, campaign, roster, wizard, cleric, new Position(24, 0), List.of(18, 9));
        var fireBolt = knownCantrip("wizard", "spell.fire_bolt", cleric);
        var bolt = resolveKnownCantrip(combat, fireScene, campaign, roster, fireBattle, wizard, fireBolt, List.of(20, 2, 3));
        assertEquals(List.of(new Schema2CombatState.Roll("ATTACK_D20", wizard, 20, 20),
                new Schema2CombatState.Roll("FIRE_BOLT_DAMAGE", wizard, 10, 2),
                new Schema2CombatState.Roll("FIRE_BOLT_DAMAGE", wizard, 10, 3)), bolt.rolls());
        var attack = bolt.after().flows().getLast().attacks().getFirst();
        assertTrue(attack.hit() && attack.critical());
        expectNumber(120, attack.rangedAttack().distanceFeet());
        expectNumber(2, attack.abilityModifier());
        expectNumber(2, attack.proficiencyBonus());
        assertEquals(DamageType.FIRE, attack.spellAttack().damage().damageType());
        assertEquals(List.of(2, 3), attack.spellAttack().damage().dice());
        expectNumber(5, bolt.healthChanges().getFirst().damageAmount());
        assertTrue(bolt.ammunitionUses().isEmpty());

        UUID flameScene = UUID.randomUUID();
        var flameBattle = startBattle(combat, flameScene, campaign, roster, cleric, wizard, new Position(12, 0), List.of(18, 9));
        var cover = Schema2CombatState.Command.setObservationCell(new ObservationCellInput(new Position(3, 0),
                false, false, Cover.THREE_QUARTERS));
        flameBattle = combat.resolve(combat.preflight(UUID.randomUUID(), flameScene, campaign, roster, flameBattle, cover),
                sides -> { throw new AssertionError("Changing cover drew a die"); }).after();
        assertEquals(Cover.THREE_QUARTERS, Schema2ObservationRules.cover(flameBattle, cleric, wizard));
        assertTrue(Schema2ObservationRules.visible(flameBattle, cleric, wizard));
        var sacredFlame = knownCantrip("cleric", "spell.sacred_flame", wizard);
        var flame = resolveKnownCantrip(combat, flameScene, campaign, roster, flameBattle, cleric, sacredFlame, List.of(9, 4));
        assertEquals(List.of(new Schema2CombatState.Roll("SACRED_FLAME_DEX_D20", wizard, 20, 9),
                new Schema2CombatState.Roll("SACRED_FLAME_DAMAGE", cleric, 8, 4)), flame.rolls());
        var outcome = flame.after().flows().getLast().casts().getFirst().sacredFlame();
        assertEquals("ability.dexterity", outcome.savingThrow().abilityKey());
        expectNumber(12, outcome.savingThrow().difficultyClass());
        expectNumber(11, outcome.savingThrow().total());
        assertEquals(false, outcome.savingThrow().success());
        assertEquals(DamageType.RADIANT, outcome.damage().damageType());
        assertEquals(List.of(4), outcome.damage().dice());
        expectNumber(4, flame.healthChanges().getFirst().damageAmount());
    }

    private Schema2CombatRules.Context cantripCharacter(UUID campaign, UUID actor, String characterClass, List<String> spells) {
        var plan = rules.initialPlan(campaign, actor, Schema2PreparationIdentity.random(), characterClass, "custom_artisan");
        var state = new Schema2CharacterProgressionRules().initial(rules.projection(), plan, UUID.randomUUID(),
                rules.initialAbilities(characterClass), rules.initialChoices(characterClass, spells));
        assertEquals(spells.stream().sorted().toList(),
                state.knownCantrips().stream().map(known -> known.spell().ruleKey()).toList());
        return new Schema2CombatRules.Context(rules.projection(), plan, state);
    }

    private Schema2CombatState.CastInput knownCantrip(String characterClass, String spell, UUID target) {
        return new Schema2CombatState.CastInput(rules.rule("character.class_cantrips", "cantrips." + characterClass),
                rules.rule("adventure.spell", spell), List.of(target), null, 0, null);
    }

    private static Schema2CombatState.Resolution resolveKnownCantrip(Schema2CombatRules combat, UUID combatId, UUID campaign,
            Map<UUID, Schema2CombatRules.Context> roster, Battle before, UUID caster, Schema2CombatState.CastInput input,
            List<Integer> scriptedRolls) {
        expectNumber(1, activeCombatant(before).actionsRemaining());
        var dice = new ArrayDeque<>(scriptedRolls);
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, before,
                Schema2CombatState.Command.cast(caster, input)), sides -> dice.removeFirst());
        assertTrue(dice.isEmpty());
        expectNumber(0, activeCombatant(result.after()).actionsRemaining());
        var cast = result.after().flows().getLast().casts().getFirst();
        assertEquals(Schema2CombatState.CastStatus.RESOLVED, cast.status());
        assertEquals(input.spell(), cast.spell());
        expectNumber(0, cast.slotLevel());
        assertEquals(null, cast.slotResource());
        expectNumber(1, result.healthChanges().size());
        assertEquals(input.targets().getFirst(), result.healthChanges().getFirst().characterId());
        assertEquals(null, result.healthChanges().getFirst().resource());
        return result;
    }

    private State initializeSpellbook(Schema2WizardSpellbookRules books, State wizard) {
        return books.apply(rules.projection(), wizard, Command.spellbook("SPELLBOOK_INITIALIZED",
                new SpellbookInput(rules.rule("character.wizard_spellcasting", "spellcasting.wizard"),
                        rules.initialWizardBook(), rules.initialWizardPrepared())));
    }

    private static Schema2CombatState.Battle startBattle(Schema2CombatRules combat, UUID combatId, UUID campaign,
            Map<UUID, Schema2CombatRules.Context> roster, UUID actor, UUID target) {
        return startBattle(combat, combatId, campaign, roster, actor, target,
                new Schema2CombatState.Position(1, 0), List.of(18, 9));
    }

    private static Schema2CombatState.Battle startBattle(Schema2CombatRules combat, UUID combatId, UUID campaign,
            Map<UUID, Schema2CombatRules.Context> roster, UUID actor, UUID target,
            Schema2CombatState.Position targetPosition, List<Integer> initiativeDice) {
        var start = Schema2CombatState.Command.start(List.of(
                new Schema2CombatState.Deployment(actor, new Schema2CombatState.Position(0, 0), 0),
                new Schema2CombatState.Deployment(target, targetPosition, 1)), List.of(actor, target));
        var dice = new ArrayDeque<>(initiativeDice);
        var result = combat.resolve(combat.preflight(UUID.randomUUID(), combatId, campaign, roster, null, start),
                sides -> dice.removeFirst());
        assertTrue(dice.isEmpty());
        assertEquals(actor, result.after().activeActor());
        return result.after();
    }

    private static Command equipmentCommand(String kind, UUID item, RuleIdentity rule, String location) {
        return new Command(kind, null, 0, null, null, null, GrowthChoices.EMPTY, null, null,
                new EquipmentInput(item, rule, location, "DM confirms ownership and ordinary noncombat preparation."), null);
    }

    private State fighterAtLevelFour(Schema2CharacterProgressionRules growth, InitialPlan plan) {
        State state = advanceFighter(growth, plan, initial(plan, "fighter"), 2, GrowthChoices.EMPTY);
        var champion = new GrowthChoices(rules.rule("character.subclass", "subclass.champion"), Map.of(), null, Map.of());
        state = advanceFighter(growth, plan, state, 3, champion);
        return advanceFighter(growth, plan, state, 4, new GrowthChoices(null, Map.of("ability.constitution", 2), null, Map.of()));
    }

    private State advanceFighter(Schema2CharacterProgressionRules growth, InitialPlan plan, State state, int level, GrowthChoices choices) {
        var material = rules.projection();
        return growth.advance(material, growth.prepareAdvance(material, plan, state,
                rules.rule("character.class", "class.fighter"), level, "FIXED_AVERAGE", choices), null);
    }

    private InitialPlan initialPlan(String characterClass) {
        return rules.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(),
                characterClass, "custom_artisan");
    }

    private State initial(String characterClass) {
        return initial(initialPlan(characterClass), characterClass);
    }

    private State initial(InitialPlan plan, String characterClass) {
        return new Schema2CharacterProgressionRules().initial(rules.projection(), plan, UUID.randomUUID(), ARRAY, rules.initialChoices(characterClass));
    }

    private FinalRule find(String type, String key) {
        return rules.projection().projection().rules().stream().filter(row -> row.identity().equals(rules.rule(type, key)))
                .findFirst().orElseThrow();
    }

    private static void expectNumber(long expected, long actual) {
        if (expected != actual) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static void assertTrue(boolean matched) {
        if (!matched) throw new AssertionError("Expected the standard module condition to hold");
    }

    private static void expectRejection(String action, String expected, Runnable operation) {
        String actual;
        try {
            operation.run();
            actual = "success";
        } catch (IllegalArgumentException rejected) {
            actual = rejected.getMessage();
        }
        if (!expected.equals(actual)) {
            throw new AssertionError(action + " expected " + expected + ", got " + actual);
        }
    }

    private static IllegalArgumentException rejection(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException rejected) {
            return rejected;
        }
        throw new AssertionError("Expected the application to reject this choice");
    }
}
