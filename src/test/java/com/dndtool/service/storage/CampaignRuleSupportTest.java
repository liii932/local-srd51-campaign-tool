package com.dndtool.service.storage;

import com.dndtool.module.composition.ProductionRuleArtifact;
import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.Schema2Exception;
import com.dndtool.service.CampaignDomainEngine;
import com.dndtool.service.Schema2CharacterCheckRules;
import com.dndtool.service.Schema2CharacterProgressionRules;
import com.dndtool.service.Schema2CharacterRuntime.CheckInput;
import com.dndtool.service.Schema2CharacterRuntime.Command;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CharacterRuntime.ResourceState;
import com.dndtool.service.Schema2FeatureSupport;
import com.dndtool.service.Schema2PreparationIdentity;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

import static com.dndtool.module.composition.Schema2CompositionKernel.CLERIC_CHANNEL_DIVINITY_RESOURCE;
import static com.dndtool.service.storage.CampaignDomainData.Material;
import static org.junit.jupiter.api.Assertions.*;

class CampaignRuleSupportTest {
    private static final String LOCAL = "local_table_rules";
    private static final String CORE = BundledCampaignRules.CORE_MODULE;
    private static final String CHARACTERS = BundledCampaignRules.CHARACTER_MODULE;

    @Test void acceptsNewContentAndCoverageByActualOwnersAcrossFivePackages() throws Exception {
        var originalCheck = authorRow(CHARACTERS, "rules.json", "rule_key", "check.srd2014");
        var newCheck = declare(originalCheck, LOCAL, "check.local");
        var newLanguage = declare(authorRow(CORE, "rules.json", "rule_key", "language.common"), LOCAL, "language.common");
        newLanguage.addProperty("display_name", "Local Common");
        var originalSlot = authorRow(CORE, "entries.json", "entry_key", "extra_language");
        var newSlot = declareEntry(originalSlot, LOCAL, "extra_language");
        var localGrant = declareEntry(authorRow(CORE, "entries.json", "entry_key", "trade_language"), LOCAL, "local_language");
        localGrant.getAsJsonObject("grant").add("target", newLanguage.getAsJsonObject("identity").deepCopy());
        var athletics = authorRow(CORE, "rules.json", "rule_key", "proficiency.skill.athletics");
        var change = operation("set_field", athletics);
        change.addProperty("field", "ability_key");
        change.addProperty("value", "ability.wisdom");
        var selected = BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD);
        var external = extension(LOCAL, selected, List.of(newCheck, newLanguage), List.of(newSlot, localGrant),
                List.of(disabled(originalCheck), disabled(originalSlot), change));
        var material = compose(selected, external);
        var context = Material.of(material).restore();
        assertEquals(5, context.binding().members().size());
        assertEquals(new RuleIdentity(LOCAL, "adventure.check", "check.local"), context.checkRule());
        assertEquals(context.binding(), CampaignRuleSupport.validate(material).binding());

        var plan = context.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(),
                "fighter", "custom_artisan");
        assertTrue(plan.character().grants().stream().anyMatch(grant -> grant.slot().moduleKey().equals(LOCAL)
                && grant.slot().entryKey().equals("extra_language") && grant.target().ruleKey().equals("language.elvish")));
        assertTrue(plan.character().grants().stream().anyMatch(grant -> grant.target().equals(
                new RuleIdentity(LOCAL, "character.language", "language.common"))));
        var history = new CampaignDomainEngine().initial(context.projection(), plan, UUID.randomUUID(),
                context.initialAbilities("fighter"), context.initialChoices("fighter"), UUID.randomUUID());
        var checks = new Schema2CharacterCheckRules();
        var command = new Command("CHECK_RESOLVED", null, 0, null, null, null, GrowthChoices.EMPTY, null,
                new CheckInput(context.checkRule(), "SKILL", "ability.wisdom",
                        context.rule("character.proficiency", "proficiency.skill.athletics"), 11, false, false, "Check local Athletics."));
        var result = checks.resolve(checks.prepare(context.projection(), history.current(), command), 8, null);
        assertEquals(11, result.total());
        assertTrue(result.success());
        var catalog = context.metadata().catalog();
        assertTrue(catalog.stream().anyMatch(row -> row.key().equals("proficiency.skill.athletics")
                && row.category().equals("SKILL") && row.abilityKey().equals("ability.wisdom")));
        assertTrue(catalog.stream().anyMatch(row -> row.key().equals("check.srd2014") && !row.enabled() && !row.executable()));
        assertEquals(2, catalog.stream().filter(row -> row.key().equals("language.common")).count());
    }

    @Test void compositionRejectsMissingMechanismAndWeaponAttackBeforeRuntime() throws Exception {
        var selected = BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD);
        var health = authorRow(CHARACTERS, "rules.json", "rule_key", "health.srd2014");
        var noHealth = compose(selected, extension(LOCAL, selected, List.of(), List.of(), List.of(disabled(health))));
        assertRejected("STORAGE_RULE_SUPPORT_HEALTH", noHealth);

        var weapon = declare(authorRow(CHARACTERS, "rules.json", "rule_key", "item.longsword"), LOCAL, "item.new_sword");
        var noAttack = compose(selected, extension(LOCAL, selected, List.of(weapon), List.of(), List.of()));
        assertRejected("STORAGE_RULE_SUPPORT_COMBAT", noAttack);
    }

    @Test void eightMemberLocalCompositionRestoresInOrder() throws Exception {
        var selected = new ArrayList<>(BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD));
        var common = authorRow(CORE, "rules.json", "rule_key", "language.common");
        for (int index = 1; index <= 4; index++) {
            String module = "local_metadata_" + index;
            var language = declare(common, module, "language.common");
            selected.add(extension(module, List.of(selected.getFirst()), List.of(language), List.of(), List.of()));
        }
        var projection = ProductionSchema2Projection.compose(selected);
        var context = Material.of(projection).restore();
        assertEquals(8, context.binding().members().size());
        assertEquals("local_metadata_4", context.binding().members().getLast().moduleKey());
    }

    @Test void unownedAutomaticFeatureMustBeDisabledToRemainMetadata() throws Exception {
        var selected = new ArrayList<>(BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD));
        var feature = declare(authorRow(CHARACTERS, "rules.json", "rule_key", "feature.life_domain_spellcasting"),
                LOCAL, "feature.unowned_automatic");
        feature.addProperty("execution_algorithm", "AUTOMATIC_RESOURCE_LIFECYCLE_V1");
        selected.add(extension(LOCAL, selected, List.of(feature), List.of(), List.of()));
        assertRejected("STORAGE_RULE_SUPPORT_FEATURE_OWNER", ProductionSchema2Projection.compose(selected));

        var repaired = compose(selected, extension("local_compatibility", selected, List.of(), List.of(), List.of(disabled(feature))));
        var context = Material.of(repaired).restore();
        var row = context.metadata().catalog().stream().filter(item -> item.key().equals("feature.unowned_automatic"))
                .findFirst().orElseThrow();
        assertFalse(row.enabled());
        assertFalse(row.executable());
        var plan = context.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(), "cleric", "acolyte");
        var history = new CampaignDomainEngine().initial(context.projection(), plan, UUID.randomUUID(),
                context.initialAbilities("cleric"), context.initialChoices("cleric"), UUID.randomUUID());
        assertEquals(List.of("feature.life_domain_spellcasting"), history.current().features().stream()
                .map(acquired -> acquired.feature().ruleKey()).toList());
    }

    @Test void extraAttackChecksTheOriginalDeclarationAndTheFinalComposition() throws Exception {
        var selected = BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD);
        var original = authorRow(CHARACTERS, "rules.json", "rule_key", "feature.fighter_extra_attack");
        var extraAttack = declare(original, LOCAL, "feature.additional_extra_attack");
        var duplicate = extension(LOCAL, selected, List.of(extraAttack), List.of(), List.of());
        assertEquals("S2_EXTRA_ATTACK_AMBIGUOUS",
                assertThrows(Schema2Exception.class, () -> compose(selected, duplicate)).diagnostic().code());

        for (var change : Map.of("level", 4, "source_page", 24).entrySet()) {
            var invalid = extraAttack.deepCopy();
            invalid.addProperty(change.getKey(), change.getValue());
            assertEquals("S2_TYPE", assertThrows(Schema2Exception.class,
                    () -> extension(LOCAL, selected, List.of(invalid), List.of(), List.of())).diagnostic().code());
        }
        for (var change : Map.of("feature_kind", "OPTION", "execution_mode", "BLOCKED").entrySet()) {
            var invalid = extraAttack.deepCopy();
            invalid.addProperty(change.getKey(), change.getValue());
            assertEquals("S2_TYPE", assertThrows(Schema2Exception.class,
                    () -> extension(LOCAL, selected, List.of(invalid), List.of(), List.of())).diagnostic().code());
        }
        var wrongOwner = extraAttack.deepCopy();
        wrongOwner.getAsJsonObject("owner").addProperty("rule_key", "class.wizard");
        assertEquals("S2_TYPE", assertThrows(Schema2Exception.class,
                () -> extension(LOCAL, selected, List.of(wrongOwner), List.of(), List.of())).diagnostic().code());

        var moveGrant = operation("set_field", original);
        moveGrant.addProperty("field", "level");
        moveGrant.addProperty("value", 4);
        var invalidOverride = extension(LOCAL, selected, List.of(), List.of(), List.of(moveGrant));
        assertEquals("S2_TYPE",
                assertThrows(Schema2Exception.class, () -> compose(selected, invalidOverride)).diagnostic().code());

        var disabled = extension(LOCAL, selected, List.of(), List.of(), List.of(disabled(original)));
        var restored = Material.of(compose(selected, disabled)).restore();
        var row = restored.metadata().catalog().stream().filter(item -> item.key().equals("feature.fighter_extra_attack"))
                .findFirst().orElseThrow();
        assertFalse(row.enabled());
        assertFalse(row.executable());
    }

    @Test void clericGrowthPreservesExpendedSlotsAndGrantsOnlyFeatureOwnedChannelDivinity() throws IOException {
        var context = Material.of(ProductionSchema2Projection.compose(CampaignRuleFixtures.lifeClericArtifacts())).restore();
        var material = context.projection();
        var plan = context.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(),
                "cleric", "acolyte");
        var growth = new Schema2CharacterProgressionRules();
        var before = new CampaignDomainEngine().initial(material, plan, UUID.randomUUID(), context.initialAbilities("cleric"),
                context.initialChoices("cleric"), UUID.randomUUID()).current();
        var slots = context.rule("character.resource", "resource.cleric.slot1");
        assertEquals(List.of(new ResourceState(slots, 2, 2, false)), before.resources());
        assertNull(Schema2FeatureSupport.channelDivinity(material, before));
        var spent = growth.spendOrdinary(material, before, slots, 1);
        var prepared = growth.prepareAdvance(material, plan, spent, before.characterClass(), 2, "FIXED_AVERAGE");
        var advanced = growth.advance(material, prepared, null);
        assertEquals(2, advanced.level());
        assertEquals(spent.maximumHitPoints() + 7, advanced.maximumHitPoints());
        assertEquals(List.of("feature.cleric_turn_undead", "feature.life_domain_spellcasting", "feature.life_preserve_life"),
                advanced.features().stream().map(row -> row.feature().ruleKey()).toList());
        assertEquals(before.knownCantrips(), advanced.knownCantrips());
        assertEquals(new ResourceState(slots, 2, 3, false), advanced.resources().stream()
                .filter(row -> row.identity().equals(slots)).findFirst().orElseThrow());
        var channel = Schema2FeatureSupport.channelDivinity(material, advanced);
        assertEquals(CLERIC_CHANNEL_DIVINITY_RESOURCE, channel.resource());
        assertEquals(context.rule("equipment.item", "item.holy_symbol"), channel.holySymbol());
        assertEquals(12, channel.saveDc());
        assertEquals(10, channel.healingPool());
        assertFalse(channel.holdsHolySymbol(advanced));
        assertTrue(context.metadata().catalog().stream().anyMatch(row -> row.key().equals(channel.resource().ruleKey())
                && row.executable() && !row.directResourceSpend()));
        assertEquals("S2_RESOURCE_FEATURE_OWNER_REQUIRED", assertThrows(IllegalArgumentException.class,
                () -> growth.spendOrdinary(material, advanced, channel.resource(), 1)).getMessage());
        assertEquals(new ResourceState(channel.resource(), 1, 1, false), advanced.resources().stream()
                .filter(row -> row.identity().equals(channel.resource())).findFirst().orElseThrow());
        assertEquals("S2_GROWTH_LEVEL_UNSUPPORTED", assertThrows(IllegalArgumentException.class,
                () -> growth.prepareAdvance(material, plan, advanced, before.characterClass(), 3, "FIXED_AVERAGE")).getMessage());
    }

    @Test void channelDivinityRequiresBothTypedGrantsAndItsExactFrozenResource() throws Exception {
        var selected = CampaignRuleFixtures.lifeClericArtifacts();
        var turn = authorRow(selected, CHARACTERS, "rules.json", "rule_key", "feature.cleric_turn_undead");
        var preserve = authorRow(selected, CHARACTERS, "rules.json", "rule_key", "feature.life_preserve_life");
        var resource = authorRow(selected, CHARACTERS, "rules.json", "rule_key", CLERIC_CHANNEL_DIVINITY_RESOURCE.ruleKey());
        for (var feature : List.of(turn, preserve)) {
            var missing = extension(LOCAL, selected, List.of(), List.of(), List.of(disabled(feature)));
            assertRejected("STORAGE_RULE_SUPPORT_CHANNEL_DIVINITY", compose(selected, missing));
        }

        var wrongOwner = declare(preserve, LOCAL, "feature.cleric_preserve_life");
        wrongOwner.getAsJsonObject("owner").addProperty("rule_type", "character.class");
        wrongOwner.getAsJsonObject("owner").addProperty("rule_key", "class.cleric");
        assertEquals("S2_TYPE", assertThrows(Schema2Exception.class,
                () -> extension(LOCAL, selected, List.of(wrongOwner), List.of(), List.of())).diagnostic().code());

        var noResource = extension(LOCAL, selected, List.of(), List.of(), List.of(disabled(resource)));
        assertEquals("S2_REFERENCE_MISSING",
                assertThrows(Schema2Exception.class, () -> compose(selected, noResource)).diagnostic().code());
        var wrongRecovery = operation("set_field", resource);
        wrongRecovery.addProperty("field", "recovery_profile");
        wrongRecovery.addProperty("value", "1-20:LONG_REST");
        var wrongLimit = operation("set_field", resource);
        wrongLimit.addProperty("field", "maximum_profile");
        wrongLimit.addProperty("value", "2-20:2");
        for (var malformed : List.of(wrongRecovery, wrongLimit)) {
            var external = extension(LOCAL, selected, List.of(), List.of(), List.of(malformed));
            assertEquals("S2_TYPE", assertThrows(Schema2Exception.class, () -> compose(selected, external)).diagnostic().code());
        }

        var slotResource = authorRow(CHARACTERS, "rules.json", "rule_key", "resource.cleric.slot1");
        var levelOneSlots = operation("set_field", slotResource);
        levelOneSlots.addProperty("field", "maximum_profile");
        levelOneSlots.addProperty("value", "1-20:2");
        var unsupported = extension(LOCAL, selected, List.of(), List.of(), List.of(levelOneSlots));
        assertRejected("STORAGE_RULE_SUPPORT_LIFE_SLOT_CAPACITY", compose(selected, unsupported));
    }

    @Test void localAdvancementCannotAcquireBlockedFeatOrRollForIt() {
        var context = Material.of(BundledCampaignRules.projection()).restore();
        var plan = context.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var engine = new CampaignDomainEngine();
        var history = engine.initial(context.projection(), plan, UUID.randomUUID(), context.initialAbilities("fighter"),
                context.initialChoices("fighter"), UUID.randomUUID());
        var fighter = context.rule("character.class", "class.fighter");
        var champion = new GrowthChoices(context.rule("character.subclass", "subclass.champion"), Map.of(), null, Map.of());
        for (var choices : List.of(GrowthChoices.EMPTY, champion)) {
            history = engine.executeCharacter(context.projection(), plan, history,
                    new Command("CHARACTER_ADVANCED", null, 0, null, "FIXED_AVERAGE", fighter, choices), UUID.randomUUID(),
                    sides -> { throw new AssertionError("Fixed advancement requested a die"); });
        }
        var atThirdLevel = history;
        var feat = new GrowthChoices(null, Map.of(), context.rule("character.feat", "feat.grappler"), Map.of());
        var failure = assertThrows(IllegalArgumentException.class, () -> engine.executeCharacter(context.projection(), plan,
                atThirdLevel, new Command("CHARACTER_ADVANCED", null, 0, null, "SERVER_ROLL", fighter, feat),
                UUID.randomUUID(), sides -> { throw new AssertionError("Blocked feat requested a die"); }));
        assertEquals("S2_GROWTH_FEAT_UNSUPPORTED", failure.getMessage());
        assertEquals(3, atThirdLevel.current().level());
        assertTrue(atThirdLevel.current().feats().isEmpty());
    }

    @Test void fighterWithExtraAttackCannotCommitAnUnsupportedMulticlassAdvance() {
        var context = Material.of(BundledCampaignRules.projection()).restore();
        var plan = context.initialPlan(UUID.randomUUID(), UUID.randomUUID(), Schema2PreparationIdentity.random(), "fighter", "acolyte");
        var engine = new CampaignDomainEngine();
        var history = engine.initial(context.projection(), plan, UUID.randomUUID(), context.initialAbilities("fighter"),
                context.initialChoices("fighter"), UUID.randomUUID());
        var fighter = context.rule("character.class", "class.fighter");
        var champion = new GrowthChoices(context.rule("character.subclass", "subclass.champion"), Map.of(), null, Map.of());
        var asi = new GrowthChoices(null, Map.of("ability.wisdom", 2), null, Map.of());
        for (var choices : List.of(GrowthChoices.EMPTY, champion, asi, GrowthChoices.EMPTY)) {
            history = engine.executeCharacter(context.projection(), plan, history,
                    new Command("CHARACTER_ADVANCED", null, 0, null, "FIXED_AVERAGE", fighter, choices), UUID.randomUUID(),
                    sides -> { throw new AssertionError("Fixed advancement requested a die"); });
        }
        var fighterAtFive = history;
        assertTrue(fighterAtFive.current().abilities().get("ability.wisdom") >= 13);
        var cleric = context.rule("character.class", "class.cleric");
        var life = new GrowthChoices(context.rule("character.subclass", "subclass.life"), Map.of(), null, Map.of());
        var failure = assertThrows(IllegalArgumentException.class, () -> engine.executeCharacter(context.projection(), plan,
                fighterAtFive, new Command("CHARACTER_ADVANCED", null, 0, null, "SERVER_ROLL", cleric, life),
                UUID.randomUUID(), sides -> { throw new AssertionError("Unsupported advancement requested a die"); }));
        assertEquals("S2_GROWTH_EXTRA_ATTACK_SCOPE", failure.getMessage());
        assertEquals(5, fighterAtFive.current().level());
        assertEquals(5, fighterAtFive.events().size());
        assertEquals(List.of("feature.champion_improved_critical", "feature.fighter_extra_attack", "feature.fighter_second_wind"),
                fighterAtFive.current().features().stream().map(row -> row.feature().ruleKey()).toList());
    }

    @Test void selfConsistentInitialFactsMustStillUseTheCampaignCreationTemplate() {
        var empty = CampaignRuleFixtures.snapshot(UUID.randomUUID().toString(), "Template");
        var input = new JsonObject();
        input.addProperty("name", "Fighter");
        input.addProperty("kind", "PC");
        input.addProperty("classKey", "fighter");
        input.addProperty("backgroundKey", "acolyte");
        UUID operation = UUID.randomUUID();
        var state = new CampaignDomainCommands().apply(empty, "character-create", input, operation, "0".repeat(64),
                sides -> { throw new AssertionError("Character initialization requested a die"); });
        assertDoesNotThrow(() -> CampaignData.validate(new CampaignData.Snapshot(empty.campaignId(), empty.name(), state)));

        var character = state.characters().getFirst();
        var context = state.material().restore();
        var alternate = new java.util.HashMap<>(context.initialAbilities("fighter"));
        alternate.put("ability.strength", 13);
        alternate.put("ability.dexterity", 15);
        var engine = new CampaignDomainEngine();
        var changedHistory = engine.initial(context.projection(), character.initial(),
                character.history().current().preparationOperationId(), alternate, context.initialChoices("fighter"), operation);
        assertDoesNotThrow(() -> engine.validateCharacter(context.projection(), character.initial(), changedHistory));
        var changed = new CampaignDomainData.Character(character.name(), character.kind(), character.active(),
                character.initial(), changedHistory);
        var changedState = new CampaignDomainData.State(state.material(), List.of(changed), state.combats(), state.nodes(),
                state.positions(), state.items(), state.roots(), state.manual(), state.participation(), state.space());
        var rejected = assertThrows(StorageException.class, () -> CampaignData.validate(
                new CampaignData.Snapshot(empty.campaignId(), empty.name(), changedState)));
        assertEquals("INVALID_FILE", rejected.code());
        assertEquals("Complete facts differ from retained root consequences", rejected.getMessage());
    }

    private static void assertRejected(String code, ProductionSchema2Projection projection) {
        assertEquals(code, assertThrows(IllegalArgumentException.class, () -> CampaignRuleSupport.validate(projection)).getMessage());
        var rejected = assertThrows(StorageException.class, Material.of(projection)::restore);
        assertEquals("INVALID_FILE", rejected.code());
        assertEquals(code, rejected.getCause().getMessage());
    }

    private static ProductionSchema2Projection compose(List<ProductionRuleArtifact> selected, ProductionRuleArtifact added) {
        var all = new ArrayList<>(selected);
        all.add(added);
        return ProductionSchema2Projection.compose(all);
    }

    static JsonObject authorRow(String module, String file, String identityKey, String value) {
        return authorRow(BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD), module, file, identityKey, value);
    }

    private static JsonObject authorRow(List<ProductionRuleArtifact> selected, String module, String file,
            String identityKey, String value) {
        var artifact = selected.stream().filter(member -> member.moduleKey().equals(module)).findFirst().orElseThrow();
        return authorRow(authorRows(artifact, file), identityKey, value);
    }

    static JsonArray authorRows(ProductionRuleArtifact artifact, String file) {
        return JsonParser.parseString(new String(artifact.originalMembers().get(file), StandardCharsets.UTF_8)).getAsJsonArray();
    }

    static JsonObject authorRow(JsonArray rows, String identityKey, String value) {
        for (var element : rows) {
            var row = element.getAsJsonObject();
            if (row.getAsJsonObject("identity").get(identityKey).getAsString().equals(value)) return row;
        }
        throw new AssertionError(value);
    }

    private static JsonObject declare(JsonObject row, String module, String key) {
        var declaration = row.deepCopy();
        var identity = declaration.getAsJsonObject("identity");
        identity.addProperty("module_key", module);
        identity.addProperty("rule_key", key);
        return declaration;
    }

    private static JsonObject declareEntry(JsonObject row, String module, String key) {
        var declaration = row.deepCopy();
        var identity = declaration.getAsJsonObject("identity");
        identity.addProperty("module_key", module);
        identity.addProperty("entry_key", key);
        return declaration;
    }

    static JsonObject operation(String type, JsonObject row) {
        var operation = new JsonObject();
        operation.addProperty("op", type);
        operation.add("target", row.getAsJsonObject("identity").deepCopy());
        return operation;
    }

    static JsonObject disabled(JsonObject row) {
        var operation = operation("set_enabled", row);
        operation.addProperty("value", false);
        return operation;
    }

    static ProductionRuleArtifact extension(String module, List<ProductionRuleArtifact> dependencies,
            List<JsonObject> definitions, List<JsonObject> entries, List<JsonObject> changes) throws IOException {
        var files = new JsonArray();
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            addFile(zip, files, "definitions", "rules.json", definitions);
            addFile(zip, files, "entries", "entries.json", entries);
            addFile(zip, files, "changes", "changes.json", changes);
            var manifest = new JsonObject();
            manifest.addProperty("author_schema_version", 2);
            manifest.addProperty("module_key", module);
            manifest.addProperty("release_version", "1");
            manifest.addProperty("package_display_name", "Local table rules");
            manifest.addProperty("role", "extension");
            var declaredDependencies = new JsonArray();
            var tuple = new JsonObject();
            for (var member : dependencies) {
                var dependency = new JsonObject();
                dependency.addProperty("module_key", member.moduleKey());
                var versions = new JsonArray();
                versions.add(member.releaseVersion());
                dependency.add("supported_versions", versions);
                declaredDependencies.add(dependency);
                tuple.addProperty(member.moduleKey(), member.releaseVersion());
            }
            var combinations = new JsonArray();
            combinations.add(tuple);
            manifest.add("dependencies", declaredDependencies);
            manifest.add("compatible_combinations", combinations);
            manifest.add("load_order_constraints", new JsonArray());
            manifest.add("files", files);
            stored(zip, "author-package.json", manifest.toString());
        }
        return ProductionRuleArtifact.read(output.toByteArray());
    }

    private static void addFile(ZipOutputStream zip, JsonArray files, String kind, String path, List<JsonObject> rows)
            throws IOException {
        if (rows.isEmpty()) return;
        var file = new JsonObject();
        file.addProperty("kind", kind);
        file.addProperty("path", path);
        files.add(file);
        var body = new JsonArray();
        rows.forEach(body::add);
        stored(zip, path, body.toString());
    }

    static ProductionRuleArtifact replaceAuthorRows(ProductionRuleArtifact artifact, Map<String, JsonArray> replacements)
            throws IOException {
        var members = new LinkedHashMap<>(artifact.originalMembers());
        for (var replacement : replacements.entrySet())
            members.put(replacement.getKey(), replacement.getValue().toString().getBytes(StandardCharsets.UTF_8));
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            for (var member : members.entrySet()) stored(zip, member.getKey(), member.getValue());
        }
        return ProductionRuleArtifact.read(output.toByteArray());
    }

    private static void stored(ZipOutputStream zip, String path, String text) throws IOException {
        stored(zip, path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void stored(ZipOutputStream zip, String path, byte[] bytes) throws IOException {
        var crc = new CRC32();
        crc.update(bytes);
        var entry = new ZipEntry(path);
        entry.setTimeLocal(LocalDateTime.of(2020, 1, 1, 0, 0));
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }
}
