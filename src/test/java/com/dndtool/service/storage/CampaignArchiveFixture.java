package com.dndtool.service.storage;

import com.google.gson.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Build an independently sealed claim about altered results, including facts omitted from the wire. */
final class CampaignArchiveFixture {
    private CampaignArchiveFixture() { }

    static JsonObject expand(byte[] original) {
        var file = CampaignJson.read(original);
        var state = new CampaignCodec().decode(original).snapshot().domains();
        var facts = CampaignDomainCodec.toJson(state).getAsJsonObject();
        assertEquals(file.getAsJsonObject("domains"), archive(facts.deepCopy()));
        file.add("domains", facts);
        return file;
    }

    static JsonObject archive(JsonObject facts) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "campaign.Archive");
        result.add("volumes", new JsonArray());
        result.add("material", facts.remove("material"));
        result.add("roots", facts.remove("roots"));
        facts.add("material", JsonNull.INSTANCE);
        facts.add("roots", new JsonArray());
        for (var character : facts.getAsJsonArray("characters"))
            hashEvents(character.getAsJsonObject().getAsJsonObject("history"));
        for (var scene : facts.getAsJsonArray("combats")) hashEvents(scene.getAsJsonObject());
        result.addProperty("resultDigest", CampaignJson.digest("DND-CAMPAIGN-RESULT", CampaignJson.canonical(facts)));
        return result;
    }

    private static void hashEvents(JsonObject history) {
        var events = history.getAsJsonArray("events");
        for (int i = 0; i < events.size(); i++)
            events.set(i, new JsonPrimitive(CampaignJson.digest("DND-CAMPAIGN-EVENT", CampaignJson.canonical(events.get(i)))));
    }

    static byte[] seal(JsonObject file) {
        var facts = file.getAsJsonObject("domains");
        if ("campaign.State".equals(facts.get("type").getAsString())) file.add("domains", archive(facts));
        var integrity = file.remove("integrity").getAsJsonObject();
        integrity.addProperty("digest", CampaignJson.digest("DND-CAMPAIGN-FILE", CampaignJson.canonical(file)));
        file.add("integrity", integrity);
        return CampaignJson.canonical(file);
    }
}
