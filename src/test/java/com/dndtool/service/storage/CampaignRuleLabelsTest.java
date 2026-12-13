package com.dndtool.service.storage;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.CharacterSourceDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.ClassCantripsDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.ClassProgressionDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.FeatureDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.ItemDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.LanguageDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.MonsterActionEntry;
import com.dndtool.module.composition.Schema2CompositionKernel.ProficiencyDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.ResourceDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.SpellDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.SpellcastingDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.SubclassDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.ToolDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.WeaponAttackDefinition;
import com.dndtool.module.composition.Schema2CompositionKernel.WizardSpellcastingDefinition;
import com.dndtool.service.storage.CampaignDomainData.Material;
import com.dndtool.service.storage.CampaignRuleContext.MonsterAttackChoice;
import java.io.IOException;
import java.lang.Character.UnicodeScript;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.storage.BundledCampaignRules.CHARACTER_MODULE;
import static com.dndtool.service.storage.BundledCampaignRules.CORE_MODULE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CampaignRuleLabelsTest {
    private static final String MAGIC = "srd51_magic";
    private static final RuleIdentity STEALTH = new RuleIdentity(CORE_MODULE, "character.proficiency", "proficiency.skill.stealth");
    private static final RuleIdentity EXPERTISE = new RuleIdentity(CHARACTER_MODULE, "character.feature", "feature.rogue_expertise");
    private static final Map<String, Integer> EXPECTED_COUNTS = Map.ofEntries(
            Map.entry("character.race", 2), Map.entry("character.subrace", 1), Map.entry("character.background", 2),
            Map.entry("adventure.environment", 1), Map.entry("adventure.check", 1), Map.entry("adventure.monster", 6),
            Map.entry("adventure.health", 1), Map.entry("adventure.vital_effect", 3),
            Map.entry("character.proficiency", 37), Map.entry("character.tool", 4), Map.entry("equipment.item", 17),
            Map.entry("adventure.spell", 28), Map.entry("character.language", 16), Map.entry("character.feature", 15),
            Map.entry("character.class", 4), Map.entry("character.class_progression", 4),
            Map.entry("character.subclass", 3), Map.entry("character.resource", 7),
            Map.entry("catalog.language_set", 1), Map.entry("catalog.tool_set", 1), Map.entry("catalog.proficiency_set", 4),
            Map.entry("equipment.weapon_attack", 6), Map.entry("character.spellcasting", 1),
            Map.entry("character.wizard_spellcasting", 1), Map.entry("character.class_cantrips", 2));

    @Test void translatesTheScopedRulesAndDescriptionsInBothBundledCombinations(@TempDir Path temporary) throws Exception {
        BundledRuleTestProcess.runPackagedRules(temporary, BundledCoverage.class);
    }

    public static final class BundledCoverage {
        public static void main(String[] args) {
            assertBundledCoverage(BundledCampaignRules.STANDARD);
            assertBundledCoverage(BundledCampaignRules.CHECK_VARIANT);
        }
    }

    private static void assertBundledCoverage(String combination) {
        var bundled = BundledCampaignRules.projection(combination);
        var projection = bundled.projection();
        Map<String, Integer> counts = new HashMap<>();
        for (var row : projection.rules()) {
            var definition = row.definition();
            var identity = row.identity();
            if (!EXPECTED_COUNTS.containsKey(identity.ruleType())) continue;
            String description = switch (definition) {
                case CharacterSourceDefinition value -> value.description();
                case ClassProgressionDefinition value -> value.description();
                case SubclassDefinition value -> value.description();
                case ResourceDefinition value -> value.description();
                case ProficiencyDefinition value -> value.description();
                case ItemDefinition value -> value.description();
                case LanguageDefinition value -> value.description();
                case ToolDefinition value -> value.description();
                case SpellDefinition value -> value.description();
                case FeatureDefinition value -> value.description();
                case WeaponAttackDefinition value -> value.description();
                case SpellcastingDefinition value -> value.description();
                case WizardSpellcastingDefinition value -> value.description();
                case ClassCantripsDefinition value -> value.description();
                default -> null;
            };
            assertTrue(hasHan(CampaignRuleLabels.name(identity, definition.displayName())), () -> "Name: " + identity);
            if (description != null) {
                String localized = CampaignRuleLabels.description(identity, description);
                assertTrue(hasHan(localized), () -> "Description: " + identity);
                if ("background.custom_artisan".equals(identity.ruleKey())) {
                    assertTrue(localized.contains(combination.equals(BundledCampaignRules.STANDARD) ? "矮人语" : "侏儒语"));
                    assertEquals("Table variant", CampaignRuleLabels.description(identity, "Table variant"));
                }
            }
            counts.merge(identity.ruleType(), 1, Integer::sum);
        }
        assertEquals(EXPECTED_COUNTS, counts);

        var weapons = Map.of(
                monsterAction("skeleton", "shortbow"), "短弓", monsterAction("skeleton", "shortsword"), "短剑",
                monsterAction("goblin", "shortbow"), "短弓", monsterAction("goblin", "scimitar"), "弯刀",
                monsterAction("wolf", "bite"), "啮咬", monsterAction("hell_hound", "bite"), "啮咬");
        var expected = new HashMap<>(weapons);
        expected.put(monsterAction("hell_hound", "fire_breath"), "火焰吐息");
        expected.put(monsterAction("commoner", "club"), "木棒");
        expected.put(monsterAction("mummy", "multiattack"), "多重攻击");
        expected.put(monsterAction("mummy", "rotting_fist"), "腐烂之拳");
        expected.put(monsterAction("mummy", "dreadful_glare"), "恐怖凝视");
        Map<EntryIdentity, String> actual = new HashMap<>();
        for (var row : projection.entries()) {
            if (row.entry() instanceof MonsterActionEntry action) {
                actual.put(action.identity(), CampaignRuleLabels.name(action.identity(), action.actionProfile().displayName()));
            }
        }
        assertEquals(expected, actual, combination);

        var material = Material.of(bundled);
        byte[] frozen = CampaignDomainCodec.encode(material);
        var roundTrip = CampaignDomainCodec.decode(frozen, Material.class);
        var context = roundTrip.restore();
        var metadata = context.metadata();
        assertEquals(material.binding(), metadata.binding());
        var displayed = metadata.catalog().stream().flatMap(rule -> rule.monsterAttacks().stream())
                .collect(Collectors.toMap(MonsterAttackChoice::action, MonsterAttackChoice::name));
        assertEquals(weapons, displayed, combination);
        var wolf = context.projection().projection().entries().stream()
                .filter(row -> row.entry().identity().equals(monsterAction("wolf", "bite")))
                .map(row -> (MonsterActionEntry) row.entry()).findFirst().orElseThrow();
        assertEquals("Bite", wolf.actionProfile().displayName());
        assertArrayEquals(frozen, CampaignDomainCodec.encode(roundTrip));
    }

    @Test void distinguishesHomonymsAndPreservesUnrecognizedTextAndIdentities() {
        var shield = new RuleIdentity(CHARACTER_MODULE, "equipment.item", "item.shield");
        var shieldSpell = new RuleIdentity(MAGIC, "adventure.spell", "spell.shield");
        assertEquals("盾牌", CampaignRuleLabels.name(shield, "Shield"));
        assertEquals("护盾术", CampaignRuleLabels.name(shieldSpell, "Shield"));
        assertEquals("隐匿", CampaignRuleLabels.name(STEALTH, "Stealth"));
        assertEquals("专精", CampaignRuleLabels.name(EXPERTISE, "Expertise"));
        assertEquals("Shield", CampaignRuleLabels.name(new RuleIdentity("table_rules", shield.ruleType(), shield.ruleKey()), "Shield"));
        assertEquals("Shield", CampaignRuleLabels.name(null, "Shield"));
        assertEquals("Hunting bow", CampaignRuleLabels.name(monsterAction("goblin", "shortbow"), "Hunting bow"));
        var wolfBite = monsterAction("wolf", "bite");
        assertEquals("Fang Strike", CampaignRuleLabels.name(wolfBite, "Fang Strike"));
        var tableBite = new EntryIdentity(wolfBite.rule(), wolfBite.collectionKey(), "table_rules", wolfBite.entryKey());
        assertEquals("Bite", CampaignRuleLabels.name(tableBite, "Bite"));
        assertNull(CampaignRuleLabels.description(shield, null));
    }

    @Test void translatesBuiltInClassFeatureAndSlotNamesByTheirExactSources() {
        var wizard = new RuleIdentity(CHARACTER_MODULE, "character.class", "class.wizard");
        var evocation = new RuleIdentity(CHARACTER_MODULE, "character.subclass", "subclass.evocation");
        var recovery = new RuleIdentity(MAGIC, "character.feature", "feature.wizard_arcane_recovery");
        var slot = new RuleIdentity(CHARACTER_MODULE, "character.resource", "resource.wizard.slot1");
        assertEquals("法师", CampaignRuleLabels.name(wizard, "Wizard (bounded application)"));
        assertEquals("塑能学派", CampaignRuleLabels.name(evocation, "Evocation"));
        assertEquals("奥术回想", CampaignRuleLabels.name(recovery, "Arcane Recovery"));
        assertEquals("法师一环法术位", CampaignRuleLabels.name(slot, "Wizard Slot1"));
        assertEquals("Court Mage", CampaignRuleLabels.name(wizard, "Court Mage"));
        assertEquals("Our own recovery rule.", CampaignRuleLabels.description(recovery, "Our own recovery rule."));
    }

    @Test void preservesNameAndDescriptionFromAnAuthorOverride() throws IOException {
        var original = CampaignRuleSupportTest.authorRow(CORE_MODULE, "rules.json", "rule_key", STEALTH.ruleKey());
        var rename = CampaignRuleSupportTest.operation("set_field", original);
        rename.addProperty("field", "display_name");
        rename.addProperty("value", "Silent Steps");
        var reword = CampaignRuleSupportTest.operation("set_field", original);
        reword.addProperty("field", "description");
        reword.addProperty("value", "Our table's description for a stealth check.");
        var artifacts = new ArrayList<>(BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD));
        artifacts.add(CampaignRuleSupportTest.extension("table_text", artifacts, List.of(), List.of(), List.of(rename, reword)));
        var projection = ProductionSchema2Projection.compose(artifacts);
        var rule = (ProficiencyDefinition) projection.projection().rules().stream()
                .filter(row -> row.identity().equals(STEALTH)).findFirst().orElseThrow().definition();
        assertEquals("Silent Steps", CampaignRuleLabels.name(rule.identity(), rule.displayName()));
        assertEquals("Our table's description for a stealth check.", CampaignRuleLabels.description(rule.identity(), rule.description()));
    }

    private static boolean hasHan(String value) {
        return value.codePoints().anyMatch(point -> UnicodeScript.of(point) == UnicodeScript.HAN);
    }

    private static EntryIdentity monsterAction(String monster, String action) {
        return new EntryIdentity(new RuleIdentity(MAGIC, "adventure.monster", "monster." + monster), "actions", MAGIC, action);
    }
}
