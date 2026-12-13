package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.Identity;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/** Simplified Chinese UI labels for known, unmodified built-in rule text. */
public final class CampaignRuleLabels {
    private static final String RESOURCE = "/storage/campaign-rule-labels-zh-cn.json";
    private static final Map<Identity, Labels> LABELS = load();

    private CampaignRuleLabels() { }

    public static String name(Identity identity, String original) {
        var labels = identity == null ? null : LABELS.get(identity);
        return labels == null ? original : labels.name().translate(original);
    }

    public static String description(RuleIdentity identity, String original) {
        var labels = identity == null ? null : LABELS.get(identity);
        return labels == null || original == null ? original : labels.descriptions().getOrDefault(original, original);
    }

    private static Map<Identity, Labels> load() {
        try (var input = CampaignRuleLabels.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing resource " + RESOURCE);
            var root = CampaignJson.read(input.readAllBytes());
            CampaignJson.fields(root, "rules", "monsterActions");
            Map<Identity, Labels> labels = new HashMap<>();
            for (var row : CampaignJson.array(root, "rules")) {
                var group = row.getAsJsonObject();
                CampaignJson.fields(group, "module", "type", "description", "names");
                String module = CampaignJson.string(group, "module");
                String type = CampaignJson.string(group, "type");
                var descriptions = descriptions(group.get("description"));
                for (var name : CampaignJson.object(group, "names").entrySet()) {
                    var identity = new RuleIdentity(module, type, name.getKey());
                    add(labels, identity, new Labels(translation(name.getValue()), descriptions));
                }
            }
            addMonsterActionNames(labels, CampaignJson.object(root, "monsterActions"));
            return Map.copyOf(labels);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load campaign rule labels", e);
        }
    }

    private static void addMonsterActionNames(Map<Identity, Labels> labels, JsonObject monsters) {
        for (String key : monsters.keySet()) {
            var monster = new RuleIdentity("srd51_magic", "adventure.monster", key);
            for (var action : CampaignJson.object(monsters, key).entrySet()) {
                var identity = new EntryIdentity(monster, "actions", monster.moduleKey(), action.getKey());
                add(labels, identity, new Labels(translation(action.getValue()), Map.of()));
            }
        }
    }

    private static void add(Map<Identity, Labels> labels, Identity identity, Labels text) {
        if (labels.putIfAbsent(identity, text) != null) {
            throw new IllegalStateException("Duplicate campaign rule label: " + identity);
        }
    }

    // A built-in variant may rewrite the description while retaining the same identity and name.
    private static Map<String, String> descriptions(JsonElement value) {
        if (value.isJsonNull()) return Map.of();
        if (!value.isJsonObject()) {
            Translation pair = translation(value);
            return Map.of(pair.source(), pair.localized());
        }
        var texts = new HashMap<String, String>();
        for (var pair : value.getAsJsonObject().entrySet()) {
            if (pair.getKey().isBlank()) throw new IllegalStateException("Empty campaign rule source");
            texts.put(pair.getKey(), text(pair.getValue()));
        }
        return Map.copyOf(texts);
    }

    private static Translation translation(JsonElement value) {
        var pair = value.getAsJsonArray();
        if (pair.size() != 2) throw new IllegalStateException("Expected source and translated text");
        return new Translation(text(pair.get(0)), text(pair.get(1)));
    }

    private static String text(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().isBlank()) {
            throw new IllegalStateException("Expected nonblank campaign rule label text");
        }
        return value.getAsString();
    }

    private record Labels(Translation name, Map<String, String> descriptions) { }

    private record Translation(String source, String localized) {
        String translate(String original) {
            return source.equals(original) ? localized : original;
        }
    }
}
