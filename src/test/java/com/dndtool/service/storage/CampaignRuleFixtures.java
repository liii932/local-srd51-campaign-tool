package com.dndtool.service.storage;

import com.dndtool.module.composition.ProductionSchema2Projection.StoredMember;
import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2RulesBinding;
import com.dndtool.service.Schema2CharacterCheckRules;
import com.dndtool.service.Schema2CharacterRequest;
import com.dndtool.service.Schema2InitialCharacterPlanService.InitialPlan;
import com.dndtool.module.composition.ProductionRuleArtifact;
import com.dndtool.service.CampaignDomainEngine;
import com.dndtool.service.Schema2CharacterRuntime;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.dndtool.module.composition.Schema2CompositionKernel.CLERIC_RANK_ONE_SLOT_PROFILE;
import static com.dndtool.module.composition.Schema2CompositionKernel.CLERIC_TURN_UNDEAD_ALGORITHM;
import static com.dndtool.module.composition.Schema2CompositionKernel.LIFE_PRESERVE_LIFE_ALGORITHM;
import static com.dndtool.service.storage.BundledCampaignRules.CHARACTER_MODULE;
import static com.dndtool.service.storage.BundledCampaignRules.CORE_MODULE;

/** Explicit package import and DM acceptance for current-model integration fixtures. */
public final class CampaignRuleFixtures {
    private static final CampaignRuleContext RULES = CampaignDomainData.Material.of(BundledCampaignRules.projection()).restore();
    private CampaignRuleFixtures() { }
    public static CampaignRuleContext rules() { return RULES; }

    /** Fill a real card up to a specified number of clocks and checks. */
    static CampaignDomainData.State fillChecks(CampaignDomainData.State state, UUID id,
            Schema2CharacterRuntime.Command command, int clocks, int checks) {
        var card = state.characters().stream().filter(character -> id.equals(character.id())).findFirst().orElseThrow();
        var material = state.material().restore().projection();
        var history = fillCheckHistory(material, card.initial(), card.history(), command,
                clocks * Schema2CharacterRuntime.CLOCK_ROWS + checks * 2L);
        var characters = CampaignSpaceCommands.merge(state.characters(), List.of(new CampaignDomainEngine.CharacterRecord(
                card.name(), card.kind(), card.initial(), history)));
        return new CampaignDomainData.State(state.material(), characters, state.combats(), state.nodes(), state.positions(),
                state.items(), state.roots(), state.manual(), state.participation(), state.space());
    }

    /** Build the prefix linearly. The operation under test still verifies each request and result. */
    public static Schema2CharacterRuntime.History fillCheckHistory(ProductionSchema2Projection material, InitialPlan plan,
            Schema2CharacterRuntime.History history, Schema2CharacterRuntime.Command command, long reserve) {
        var events = new ArrayList<>(history.events());
        var rules = new Schema2CharacterCheckRules();
        var binding = Schema2RulesBinding.from(material);
        var state = history.current();
        for (long left = history.remainingRows(); left >= reserve + 2; left -= 2) {
            var prepared = rules.prepare(material, plan, state, command);
            var request = new Schema2CharacterRequest(UUID.randomUUID(), state.identity(), state.campaignId(),
                    state.characterId(), state.preparationOperationId(), binding, state.version(), command, Map.of());
            events.add(new Schema2CharacterRuntime.Event(request.operationId(), request.digest(), command, null,
                    state, prepared.capacityState(), rules.resolve(prepared, 10, null)));
            state = prepared.capacityState();
        }
        return new Schema2CharacterRuntime.History(state, events);
    }
    static JsonObject chooseTemplateStyle(CampaignRuleContext rules, String classKey, JsonObject input) {
        var style = rules.initialChoices(classKey).fightingStyle();
        if (style != null) input.addProperty("fightingStyleKey", style.ruleKey());
        return input;
    }
    public static List<StoredMember> install(CampaignStorageService service) { return install(service, BundledCampaignRules.STANDARD); }
    public static List<StoredMember> install(CampaignStorageService service, String combination) {
        return install(service, BundledCampaignRules.artifacts(combination));
    }
    private static List<StoredMember> install(CampaignStorageService service, List<ProductionRuleArtifact> artifacts) {
        var library = service.ruleLibrary();
        return artifacts.stream().map(artifact -> {
            var member = library.importArtifact(UUID.randomUUID().toString(), artifact.originalZip()).imported().member();
            library.accept(UUID.randomUUID().toString(), member, LocalRuleLibrary.REVIEW_PROTOCOL, "local-dm");
            return member;
        }).toList();
    }
    static List<ProductionRuleArtifact> fighterFeatureArtifacts() throws IOException {
        var base = BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD);
        String module = "test_fighter_features";
        var defense = fighterFeature(module, "feature.fighter_fighting_style", "feature.fighter_defense",
                "CHOICE", "SRD_2014_FIGHTER_DEFENSE_V1");
        var surge = fighterFeature(module, "feature.fighter_action_surge", "feature.test_action_surge",
                "AUTOMATIC", "SRD_2014_FIGHTER_ACTION_SURGE_V1");
        var artifacts = new ArrayList<>(base);
        artifacts.add(CampaignRuleSupportTest.extension(module, base, List.of(defense, surge), List.of(), List.of()));
        return List.copyOf(artifacts);
    }
    private static JsonObject fighterFeature(String module, String template, String key, String mode, String algorithm) {
        var feature = CampaignRuleSupportTest.authorRow(CHARACTER_MODULE, "rules.json", "rule_key", template);
        feature.getAsJsonObject("identity").addProperty("module_key", module);
        feature.getAsJsonObject("identity").addProperty("rule_key", key);
        feature.addProperty("feature_kind", "FEATURE");
        feature.addProperty("execution_mode", mode);
        feature.addProperty("execution_algorithm", algorithm);
        return feature;
    }
    static List<StoredMember> installFighterFeatures(CampaignStorageService service) throws IOException {
        return install(service, fighterFeatureArtifacts());
    }
    static List<ProductionRuleArtifact> lifeClericArtifacts() throws IOException {
        var artifacts = new ArrayList<>(BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD));
        var characters = artifacts.get(1);
        var rules = CampaignRuleSupportTest.authorRows(characters, "rules.json");
        var entries = CampaignRuleSupportTest.authorRows(characters, "entries.json");
        var cleric = CampaignRuleSupportTest.authorRow(rules, "rule_key", "progression.cleric");
        cleric.addProperty("supported_maximum_level", 2);
        var slots = CampaignRuleSupportTest.authorRow(rules, "rule_key", "resource.cleric.slot1");
        slots.addProperty("maximum_profile", CLERIC_RANK_ONE_SLOT_PROFILE);
        var resource = slots.deepCopy();
        resource.getAsJsonObject("identity").addProperty("rule_key", "resource.channel_divinity");
        resource.addProperty("source_page", 16);
        resource.addProperty("maximum_profile", "2-5:1,6-17:2,18-20:3");
        resource.addProperty("recovery_profile", "1-20:SHORT_REST");
        rules.add(resource);

        var domain = CampaignRuleSupportTest.authorRow(rules, "rule_key", "feature.life_domain_spellcasting");
        var turn = clericFeature(domain, "feature.cleric_turn_undead", 16, CLERIC_TURN_UNDEAD_ALGORITHM);
        turn.add("owner", cleric.getAsJsonObject("owner_class").deepCopy());
        rules.add(turn);
        rules.add(clericFeature(domain, "feature.life_preserve_life", 17, LIFE_PRESERVE_LIFE_ALGORITHM));

        var level = entries.asList().stream().map(entry -> entry.getAsJsonObject()).filter(entry ->
                entry.getAsJsonObject("identity").getAsJsonObject("rule").equals(cleric.getAsJsonObject("identity"))
                        && entry.getAsJsonObject("identity").get("entry_key").getAsString().equals("level_1"))
                .findFirst().orElseThrow().deepCopy();
        level.getAsJsonObject("identity").addProperty("entry_key", "level_2");
        level.addProperty("level", 2);
        entries.add(level);
        artifacts.set(1, CampaignRuleSupportTest.replaceAuthorRows(characters, Map.of("rules.json", rules, "entries.json", entries)));
        return List.copyOf(artifacts);
    }

    private static JsonObject clericFeature(JsonObject domain, String key, int page, String algorithm) {
        var feature = domain.deepCopy();
        feature.getAsJsonObject("identity").addProperty("rule_key", key);
        feature.addProperty("level", 2);
        feature.addProperty("source_page", page);
        feature.addProperty("execution_algorithm", algorithm);
        return feature;
    }

    public static CampaignStorageService.CampaignView create(CampaignStorageService service, String name) {
        return create(service, name, BundledCampaignRules.STANDARD);
    }
    public static CampaignStorageService.CampaignView create(CampaignStorageService service, String name, String combination) {
        return service.create(name, install(service, combination));
    }
    static CampaignStorageService.CampaignView createWithArmorMovement(CampaignStorageService service, String name,
            int dwarfWalkSpeed, String dwarfPolicy, String humanPolicy, int penaltyFeet, int plateStrengthMinimum) throws IOException {
        var base = BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD);
        var changes = new ArrayList<JsonObject>();
        override(changes, CORE_MODULE, "movement.dwarf", "walk_speed_feet", new JsonPrimitive(dwarfWalkSpeed));
        override(changes, CORE_MODULE, "movement.dwarf", "heavy_armor_speed_policy", new JsonPrimitive(dwarfPolicy));
        override(changes, CORE_MODULE, "movement.human", "heavy_armor_speed_policy", new JsonPrimitive(humanPolicy));
        override(changes, CHARACTER_MODULE, "armor_movement.heavy_armor", "heavy_armor_speed_penalty_feet", new JsonPrimitive(penaltyFeet));
        override(changes, CHARACTER_MODULE, "item.plate", "strength_minimum", new JsonPrimitive(plateStrengthMinimum));
        var extension = CampaignRuleSupportTest.extension("test_armor_movement", base, List.of(), List.of(), changes);
        var members = new ArrayList<>(install(service));
        var library = service.ruleLibrary();
        var member = library.importArtifact(UUID.randomUUID().toString(), extension.originalZip()).imported().member();
        library.accept(UUID.randomUUID().toString(), member, LocalRuleLibrary.REVIEW_PROTOCOL, "local-dm");
        members.add(member);
        return service.create(name, members);
    }
    private static void override(List<JsonObject> changes, String module, String key, String field, JsonPrimitive value) {
        var row = CampaignRuleSupportTest.authorRow(module, "rules.json", "rule_key", key);
        if (value.equals(row.get(field))) return;
        var change = CampaignRuleSupportTest.operation("set_field", row);
        change.addProperty("field", field);
        change.add("value", value);
        changes.add(change);
    }

    public static CampaignData.Snapshot snapshot(String id, String name) {
        return new CampaignData.Snapshot(id, name, CampaignDomainData.State.initial(rules().projection()));
    }
}
