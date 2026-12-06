package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatHistory;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.IdentityHashMap;
import java.util.Map;
import static com.dndtool.service.storage.CampaignData.*;
import static com.dndtool.service.storage.CampaignJson.*;

/** Complete frozen campaign codec. Reading a file never grants local rule acceptance. */
public final class CampaignCodec {
    public static final String APPLICATION_MODEL = "campaign-spaces-3";
    public static final String STORAGE_MODEL = "sqlite-campaign-3";
    public static final String FILE_DIGEST_DOMAIN = "DND-CAMPAIGN-FILE";
    private static final String BUDGET_FILE_KEY = "00000000-0000-4000-8000-000000000000";
    private static final String BUDGET_DIGEST = "0".repeat(64);
    private static final long NULL_SIZE = canonicalSize(JsonNull.INSTANCE);
    private Map<Object, Long> measuredSubtrees = new IdentityHashMap<>();

    public byte[] encode(Document document) {
        uuid(document.fileKey()); CampaignData.validate(document.snapshot());
        JsonObject root = unsigned(document.snapshot(), document.fileKey(), CampaignDomainCodec.toJson(document.snapshot().domains()));
        root.add("integrity", integrity(digest(FILE_DIGEST_DOMAIN, canonical(root))));
        return canonical(root);
    }

    /** Verifies command candidates before persistence and returns the exact complete archive size. */
    synchronized long validateFileBudget(Snapshot snapshot) {
        CampaignData.validate(snapshot);
        var measurement = new FileMeasurement();
        JsonElement domains = CampaignDomainCodec.toJson(snapshot.domains(), measurement::measureSubtree);
        // The canonical UUID and lowercase SHA-256 hex have fixed widths and need no escaping.
        JsonObject root = unsigned(snapshot, BUDGET_FILE_KEY, domains);
        root.add("integrity", integrity(BUDGET_DIGEST));
        long size = canonicalSize(root) + measurement.omittedBytes;
        requireByteBudget(size);
        measuredSubtrees = measurement.sizes;
        return size;
    }

    private final class FileMeasurement {
        private final Map<Object, Long> sizes = new IdentityHashMap<>();
        private long omittedBytes;

        private JsonElement measureSubtree(Object value) {
            if (!(value instanceof CampaignDomainData.Material || value instanceof CampaignDomainData.Root
                    || value instanceof Schema2CharacterRuntime.Event || value instanceof Schema2CombatHistory.Event
                    || value instanceof CampaignManualData.Card)) return null;
            // These records and their contents are immutable. Identity reuse avoids accepting
            // separately decoded or changed facts based on a binding or digest alone.
            long bytes = sizes.computeIfAbsent(value, subtree -> {
                Long measured = measuredSubtrees.get(subtree);
                return measured == null ? canonicalSize(CampaignDomainCodec.toJson(subtree)) : measured;
            });
            omittedBytes += bytes - NULL_SIZE;
            return JsonNull.INSTANCE;
        }
    }

    private static JsonObject integrity(String digest) {
        JsonObject integrity = new JsonObject();
        integrity.addProperty("algorithm", "SHA-256"); integrity.addProperty("canonicalVersion", 1);
        integrity.addProperty("digest", digest);
        return integrity;
    }

    public Document decode(byte[] bytes) {
        return decode(bytes, null);
    }

    Document decode(byte[] bytes, Snapshot verifiedBase) {
        JsonObject root = read(bytes);
        fields(root, "applicationModel", "campaign", "domains", "fileKey", "fileKind", "formatVersion", "integrity");
        if (!string(root, "fileKind").equals("RULE_BOUND_CAMPAIGN")
                || !string(root, "applicationModel").equals(APPLICATION_MODEL)) throw bad("Unsupported campaign model");
        protocol(root, "formatVersion", 3);
        String key = uuid(string(root, "fileKey"));
        JsonObject integrity = object(root, "integrity"); fields(integrity, "algorithm", "canonicalVersion", "digest");
        protocol(integrity, "canonicalVersion", 1);
        String expected = string(integrity, "digest");
        if (!string(integrity, "algorithm").equals("SHA-256") || !expected.matches("[0-9a-f]{64}")) throw bad("Unsupported integrity binding");
        root.remove("integrity");
        if (!digest(FILE_DIGEST_DOMAIN, canonical(root)).equals(expected)) throw bad("Campaign integrity digest differs");
        JsonObject campaign = object(root, "campaign"); fields(campaign, "campaignKey", "eventTail", "name");
        try {
            var domains = CampaignDomainCodec.fromJson(root.get("domains"), CampaignDomainData.State.class);
            Snapshot snapshot = new Snapshot(string(campaign, "campaignKey"), string(campaign, "name"), domains);
            if (integer(campaign, "eventTail") != snapshot.history().size()) throw bad("Event tail differs from complete domain history");
            return new Document(key, CampaignData.validate(snapshot, verifiedBase));
        } catch (StorageException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw new StorageException("INVALID_FILE", "Campaign domain facts are invalid", invalid);
        }
    }

    private static JsonObject unsigned(Snapshot snapshot, String fileKey, JsonElement domains) {
        JsonObject root = new JsonObject(); root.addProperty("applicationModel", APPLICATION_MODEL);
        JsonObject campaign = new JsonObject(); campaign.addProperty("campaignKey", snapshot.campaignId());
        campaign.addProperty("name", snapshot.name());
        campaign.addProperty("eventTail", Long.toString(snapshot.history().size()));
        root.add("campaign", campaign);
        root.add("domains", domains);
        root.addProperty("fileKind", "RULE_BOUND_CAMPAIGN");
        root.addProperty("formatVersion", 3);
        root.addProperty("fileKey", fileKey);
        return root;
    }
}
