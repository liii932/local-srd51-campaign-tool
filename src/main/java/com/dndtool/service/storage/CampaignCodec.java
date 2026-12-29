package com.dndtool.service.storage;

import com.dndtool.persistence.storage.StorageSchemaCatalog;
import com.dndtool.service.HistorySequence;
import com.dndtool.service.storage.CampaignDomainData.Archive;
import com.dndtool.service.storage.CampaignDomainData.Volume;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import static com.dndtool.service.storage.CampaignData.*;
import static com.dndtool.service.storage.CampaignJson.*;

/** Complete frozen campaign codec. Reading a file never grants local rule acceptance. */
public final class CampaignCodec {
    public static final String APPLICATION_MODEL = StorageSchemaCatalog.APPLICATION_MODEL;
    public static final String STORAGE_MODEL = StorageSchemaCatalog.STORAGE_MODEL;
    public static final String FILE_DIGEST_DOMAIN = "DND-CAMPAIGN-FILE";
    public static final int FORMAT = 5;
    private static final String BUDGET_FILE_KEY = "00000000-0000-4000-8000-000000000000";
    private static final String BUDGET_DIGEST = "0".repeat(64);
    private static final long NULL_SIZE = canonicalSize(JsonNull.INSTANCE);
    private CampaignResultProof previous;
    private Measurement measured;

    private static Archive archive(Snapshot snapshot, CampaignResultProof proof) {
        return new Archive(snapshot.domains().material(), CampaignJournal.volumes(snapshot.history()),
                HistorySequence.active(snapshot.history()), proof.finish(snapshot.domains(), null));
    }

    public synchronized byte[] encode(Document document) {
        uuid(document.fileKey());
        var proof = new CampaignResultProof();
        var snapshot = CampaignDomainValidation.validate(document.snapshot(), null, new CampaignDomainCommands(), proof, previous);
        var fragments = new Fragments();
        var domains = CampaignDomainCodec.toJson(archive(snapshot, proof), value ->
                value instanceof CampaignDomainData.Material material
                        ? fragments.reference(CampaignDomainCodec.frozenRules(material)) : null);
        JsonObject root = unsigned(snapshot, document.fileKey(), domains);
        byte[] bytes = fragments.encodeWithDigest(root, FILE_DIGEST_DOMAIN, "integrity", CampaignCodec::integrity);
        previous = proof;
        return bytes;
    }

    long validateFileBudget(Snapshot snapshot) {
        return validateFileBudget(snapshot, null, new CampaignDomainCommands());
    }

    long validateFileBudget(Snapshot snapshot, Snapshot verifiedBase, CampaignDomainCommands commands) {
        return prepare(snapshot, verifiedBase, commands).bytes();
    }

    record Meter(long used, long limit) { }
    record ReplaySize(long used, long perRoot, Meter extra) { }
    record Capacity(int volumes, int openRoots, Meter roots, Meter fileBytes, Meter fileNodes,
                    ReplaySize replayBytes, Meter activeBytes, ReplaySize expandedBytes) { }

    private record Measurement(Snapshot snapshot, Capacity capacity, Map<Object, Size> sizes) { }

    /** Keep the exact measured snapshot and its proof together. Each trial gets its own cursor. */
    static final class Prepared {
        private final Measurement file;
        private final CampaignResultProof proof;

        private Prepared(Measurement file, CampaignResultProof proof) {
            this.file = file;
            this.proof = proof;
        }

        Snapshot snapshot() { return file.snapshot(); }
        long bytes() { return file.capacity().fileBytes().used(); }
        Allowance allowance() { return new Allowance(proof, file.sizes(), MAX_BYTES, MAX_NODES); }
    }

    /** The base is only a replay hint. The same file must fit with or without a cached prefix. */
    synchronized Prepared prepare(Snapshot snapshot, Snapshot verifiedBase, CampaignDomainCommands commands) {
        var proof = new CampaignResultProof();
        var checked = CampaignDomainValidation.validate(snapshot, verifiedBase, commands, proof, previous);
        var measurement = new FileMeasurement(measured == null ? Map.of() : measured.sizes());
        Size size = measurement.measure(checked, proof);
        size.requireFits(MAX_BYTES, MAX_NODES);
        return new Prepared(remember(checked, proof, measurement, size), proof);
    }

    /** Only for a verified DM history read. A freshly opened database has no prior file measurement. */
    synchronized Capacity capacity(Snapshot verified) {
        if (measured != null && measured.snapshot() == verified) return measured.capacity();
        var proof = new CampaignResultProof();
        proof.finish(verified.domains(), previous);
        var measurement = new FileMeasurement(measured == null ? Map.of() : measured.sizes());
        return remember(verified, proof, measurement, measurement.measure(verified, proof)).capacity();
    }

    private Measurement remember(Snapshot snapshot, CampaignResultProof proof, FileMeasurement measurement, Size size) {
        var roots = snapshot.history();
        var replay = proof.usage();
        var usage = new Capacity(HistorySequence.sections(roots).size(), HistorySequence.active(roots).size(),
                new Meter(roots.size(), CampaignVolumes.MAX_ROOTS),
                new Meter(size.bytes(), MAX_BYTES), new Meter(size.nodes(), MAX_NODES),
                new ReplaySize(replay.inputBytes(), CampaignReplayBudget.INPUT_PER_ROOT,
                        new Meter(replay.extraInput(), CampaignReplayBudget.MAX_EXTRA_INPUT)),
                new Meter(proof.activeBytes(), CampaignReplayBudget.MAX_WINDOW),
                new ReplaySize(proof.expandedBytes(), CampaignReplayBudget.EVENTS_PER_ROOT,
                        new Meter(replay.extraEvents(), CampaignReplayBudget.MAX_EXTRA_EVENTS)));
        previous = proof;
        measured = new Measurement(snapshot, usage, measurement.sizes);
        return measured;
    }

    /** A private continuation uses the same encoder and rollover rules, with no cache publication. */
    static final class Allowance {
        private CampaignResultProof proof;
        private Map<Object, Size> sizes;
        private final long bytes, nodes;

        private Allowance(CampaignResultProof proof, Map<Object, Size> sizes, long bytes, long nodes) {
            this.proof = proof;
            this.sizes = sizes;
            this.bytes = bytes;
            this.nodes = nodes;
        }

        static Allowance remaining(Snapshot start, CampaignResultProof proof, long bytes, long nodes) {
            var measurement = new FileMeasurement(Map.of());
            var size = measurement.measure(start, proof);
            return new Allowance(proof, measurement.sizes, size.bytes() + bytes, size.nodes() + nodes);
        }

        Snapshot advance(Snapshot next) {
            var candidate = proof.continuation(next.domains());
            if (candidate.full()) {
                var sealed = CampaignJournal.seal(next.campaignId(), next.name(), next.domains(), candidate, null);
                next = new Snapshot(next.campaignId(), next.name(), sealed);
                candidate.restart(sealed);
            }
            var measurement = new FileMeasurement(sizes);
            Size size = measurement.measure(next, candidate);
            size.requireFits(bytes, nodes);
            proof = candidate;
            sizes = measurement.sizes;
            return next;
        }
    }

    private record Size(long bytes, long nodes) {
        void requireFits(long maxBytes, long maxNodes) {
            CampaignLimit.FILE_BYTES.require(bytes, maxBytes);
            CampaignLimit.FILE_NODES.require(nodes, maxNodes);
        }
    }

    private static final class FileMeasurement {
        private final Map<Object, Size> cached;
        private final Map<Object, Size> sizes = new IdentityHashMap<>();
        private long omittedBytes, omittedNodes;

        FileMeasurement(Map<Object, Size> cached) { this.cached = cached; }

        Size measure(Snapshot snapshot, CampaignResultProof proof) {
            JsonElement domains = CampaignDomainCodec.toJson(archive(snapshot, proof), this::measureSubtree);
            JsonObject root = unsigned(snapshot, BUDGET_FILE_KEY, domains);
            root.add("integrity", integrity(BUDGET_DIGEST));
            return new Size(canonicalSize(root) + omittedBytes, countNodes(root, 0) + omittedNodes);
        }

        private JsonElement measureSubtree(Object value) {
            if (!(value instanceof CampaignDomainData.Material || value instanceof CampaignDomainData.Root
                    || value instanceof Volume)) return null;
            Size size = cached.get(value);
            if (size == null && value instanceof CampaignDomainData.Material material) {
                var rules = CampaignDomainCodec.cachedRules(material);
                if (rules != null) size = new Size(rules.byteSize(), rules.nodesAt(2));
            }
            if (size == null) {
                var document = CampaignDomainCodec.toJson(value);
                size = new Size(canonicalSize(document), countNodes(document, value instanceof CampaignDomainData.Material ? 2 : 3));
            }
            sizes.put(value, size);
            omittedBytes += size.bytes() - NULL_SIZE;
            omittedNodes += size.nodes() - 1;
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

    /** The header is merely a guess at the byte offset. Rebuild it with the canonical writer
     * so neither a nested lookalike nor a string containing a field name can select the subtree. */
    private static byte[] materialPrefix(byte[] bytes, CampaignDomainCodec.FrozenRules rules) {
        if (rules == null || bytes.length < rules.json().byteSize()) return null;
        JsonObject campaign;
        try {
            campaign = peekObject(Arrays.copyOf(bytes, Math.min(1024, bytes.length)), "campaign");
        } catch (IOException | IllegalArgumentException | IllegalStateException | StorageException unavailable) {
            return null;
        }
        JsonObject header = new JsonObject(), domains = new JsonObject();
        header.addProperty("applicationModel", APPLICATION_MODEL);
        header.add("campaign", campaign);
        header.add("domains", domains);
        domains.add("material", JsonNull.INSTANCE);
        byte[] encoded = canonical(header);
        return Arrays.copyOf(encoded, encoded.length - "null}}".length());
    }

    Document decode(byte[] bytes, Snapshot verifiedBase) {
        return decode(bytes, verifiedBase, new CampaignDomainCommands());
    }

    synchronized Document decode(byte[] bytes, Snapshot verifiedBase, CampaignDomainCommands commands) {
        var rules = CampaignDomainCodec.verifiedRules();
        var prefix = materialPrefix(bytes, rules);
        var root = prefix == null ? null : rules.json().readMatchingObject(bytes, prefix, 2);
        var bindings = new IdentityHashMap<JsonElement, Object>();
        if (root == null) {
            root = read(bytes);
        } else {
            bindings.put(object(object(root, "domains"), "material"), rules.material());
        }
        fields(root, "applicationModel", "campaign", "domains", "fileKey", "fileKind", "formatVersion", "integrity");
        if (!string(root, "fileKind").equals("RULE_BOUND_CAMPAIGN")
                || !string(root, "applicationModel").equals(APPLICATION_MODEL)) throw bad("Unsupported campaign model");
        protocol(root, "formatVersion", FORMAT);
        String key = uuid(string(root, "fileKey"));
        JsonObject integrity = object(root, "integrity"); fields(integrity, "algorithm", "canonicalVersion", "digest");
        protocol(integrity, "canonicalVersion", 1);
        String expected = string(integrity, "digest");
        if (!string(integrity, "algorithm").equals("SHA-256") || !expected.matches("[0-9a-f]{64}")) throw bad("Unsupported integrity binding");
        root.remove("integrity");
        byte[] unsigned = canonical(root);
        String actual = bindings.isEmpty() ? digest(FILE_DIGEST_DOMAIN, unsigned)
                : rules.json().digestWithObject(FILE_DIGEST_DOMAIN, unsigned, prefix);
        if (!actual.equals(expected)) throw bad("Campaign integrity digest differs");
        JsonObject campaign = object(root, "campaign"); fields(campaign, "campaignKey", "eventTail", "name");
        try {
            var archive = CampaignDomainCodec.fromJson(object(root, "domains"), Archive.class, bindings);
            long count = archive.roots().size() + (archive.volumes().isEmpty() ? 0L : archive.volumes().getLast().last());
            if (integer(campaign, "eventTail") != count) throw bad("Event tail differs from complete domain history");
            var proof = new CampaignResultProof();
            var snapshot = CampaignDomainValidation.restore(string(campaign, "campaignKey"), string(campaign, "name"),
                    archive, verifiedBase, proof, previous, commands);
            if (bindings.isEmpty()) CampaignDomainCodec.rememberVerifiedRules(snapshot.domains().material());
            previous = proof;
            return new Document(key, snapshot);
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
        root.addProperty("formatVersion", FORMAT);
        root.addProperty("fileKey", fileKey);
        return root;
    }
}
