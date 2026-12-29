package com.dndtool.service.storage;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import static com.dndtool.service.storage.CampaignData.*;
import static org.junit.jupiter.api.Assertions.*;

class CampaignCodecTest {
    private final CampaignCodec codec = new CampaignCodec();

    @Test void interruptedTypeDiscoveryNeverPublishesAPartialRegistry(@TempDir Path temporary) throws Exception {
        BundledRuleTestProcess.runPackagedRules(temporary, RegistryProbe.class);
    }

    /** The registry belongs to an application class loader. Exercise its very first access in isolation. */
    public static final class RegistryProbe {
        public static void main(String[] args) {
            var submitted = new AtomicInteger();
            assertThrows(RejectedExecutionException.class, () -> CampaignDomainCodec.prepareTypes(task -> {
                if (submitted.incrementAndGet() == 2) throw new RejectedExecutionException();
                task.run();
            }));
            var node = new CampaignDomainData.Node(UUID.randomUUID(), "Ferry", List.of());
            var json = CampaignDomainCodec.toJson(node).getAsJsonObject();
            assertEquals("campaign.Node", json.get("type").getAsString());
            assertEquals(node, CampaignDomainCodec.fromJson(json, CampaignDomainData.Node.class));
            json.addProperty("type", node.getClass().getName());
            assertThrows(StorageException.class, () -> CampaignDomainCodec.fromJson(json, CampaignDomainData.Node.class));
            assertThrows(StorageException.class, () -> CampaignDomainCodec.toJson(new CampaignCodec.Meter(1, 2)));
            CampaignDomainCodec.prepareTypes(task -> fail("A completed registry must be reused"));
        }
    }

    @Test void typedIdsAndExternalTextBothRequireCanonicalVersionFour() {
        var id = UUID.fromString("deadbeef-1234-4678-9abc-123456789abc");
        assertEquals(id.toString(), CampaignDomainCodec.toJson(id).getAsString());
        assertThrows(StorageException.class, () -> CampaignJson.uuid(id.toString().toUpperCase(Locale.ROOT)));
        for (var invalid : List.of("deadbeef-1234-3678-9abc-123456789abc", "deadbeef-1234-4678-cabc-123456789abc")) {
            assertThrows(StorageException.class, () -> CampaignJson.uuid(invalid));
            assertThrows(StorageException.class, () -> CampaignDomainCodec.toJson(UUID.fromString(invalid)));
        }
    }

    @Test void anOversizedImmutableFragmentCannotRemainInTheNextEvent() {
        var fragments = new CampaignJson.Fragments();
        var branch = new JsonArray();
        branch.add("桥".repeat(1 << 20));
        fragments.retain(branch);
        assertArrayEquals(CampaignJson.canonical(branch), fragments.encode(branch));
        assertTrue(fragments.full());
        fragments.clear();
        assertFalse(fragments.full());
        var shortEvent = new JsonPrimitive("短");
        assertArrayEquals(CampaignJson.canonical(shortEvent), fragments.encode(shortEvent));
    }

    @Test void repeatedCanonicalSubtreesStillCountEveryOccurrenceAtItsActualDepth() {
        var fragments = new CampaignJson.Fragments();
        var branch = new JsonArray();
        branch.add("山谷 🗺 \\\"印记");
        fragments.retain(branch);
        assertArrayEquals(CampaignJson.canonical(branch), fragments.encode(branch));
        JsonElement nested = branch;
        for (int i = 0; i < 31; i++) {
            var outer = new JsonArray();
            outer.add(nested);
            nested = outer;
        }
        assertArrayEquals(CampaignJson.canonical(nested), fragments.encode(nested));
        var tooDeep = new JsonArray();
        tooDeep.add(nested);
        assertThrows(StorageException.class, () -> fragments.encode(tooDeep));

        var row = new JsonArray();
        for (int i = 0; i < 999; i++) row.add(false);
        fragments.retain(row);
        var many = new JsonArray();
        for (int i = 0; i < 999; i++) many.add(row);
        assertArrayEquals(CampaignJson.canonical(many), fragments.encode(many));
        many.add(row);
        assertThrows(StorageException.class, () -> fragments.encode(many));
    }

    @Test void frozenRulesRequireAllRowsAndNeverShareWritableBytes() {
        var original = CampaignLifecycleFixture.snapshot().domains().material();
        byte[] expected = CampaignJson.canonical(CampaignDomainCodec.toJson(original));
        byte[] exposed = CampaignDomainCodec.encode(original);
        assertArrayEquals(expected, exposed);
        Arrays.fill(exposed, (byte) 0);
        var same = CampaignDomainCodec.decode(expected, CampaignDomainData.Material.class);
        assertArrayEquals(expected, CampaignDomainCodec.encode(same));
        var incomplete = new CampaignDomainData.Material(original.interpretation(), original.binding(),
                original.rules().subList(1, original.rules().size()), original.entries(), original.chains());
        var changed = CampaignDomainCodec.encode(incomplete);
        assertFalse(Arrays.equals(expected, changed));
        assertNull(CampaignDomainCodec.verifiedRules());
        assertArrayEquals(CampaignJson.canonical(CampaignDomainCodec.toJson(incomplete)), changed);
        assertThrows(StorageException.class, incomplete::restore);
        assertArrayEquals(expected, CampaignDomainCodec.encode(original));
    }

    @Test void frozenSubtreesAndDigestBindingShareTheWholeDocumentBudget() {
        var row = new JsonArray();
        for (int i = 0; i < 999; i++) row.add(false);
        var frozen = new CampaignJson.Frozen(row);
        row.add(true);
        assertEquals(1000, frozen.nodesAt(31));
        assertThrows(StorageException.class, () -> frozen.nodesAt(32));
        var fragments = new CampaignJson.Fragments();
        var root = new JsonObject();
        var rows = new JsonArray();
        root.add("a", rows);
        for (int i = 0; i < 999; i++) rows.add(fragments.reference(frozen));
        for (int i = 0; i < 996; i++) rows.add(false);
        // 999,998 nodes before the binding, then one object and one digest.
        Function<String, JsonObject> wrap = hash -> {
            var binding = new JsonObject();
            binding.addProperty("digest", hash);
            return binding;
        };
        assertTrue(fragments.encodeWithDigest(root, "TEST", "b", wrap).length > 0);
        assertThrows(IllegalArgumentException.class, () -> fragments.encodeWithDigest(root, "TEST", "a", wrap));
        rows.add(false);
        assertThrows(StorageException.class, () -> fragments.encodeWithDigest(root, "TEST", "b", wrap));
        var nested = new JsonArray();
        nested.add(fragments.reference(frozen));
        for (int i = 0; i < 31; i++) {
            var outer = new JsonArray();
            outer.add(nested);
            nested = outer;
        }
        var tooDeep = nested;
        assertThrows(StorageException.class, () -> fragments.encode(tooDeep));
    }

    @Test void canonicalPortableProjectionHasAnIndependentKnownFieldVectorAndRoundTripsAllFacts() {
        byte[] bytes = CampaignLifecycleFixture.fileBytes();
        assertEquals(new Document(CampaignLifecycleFixture.FILE, CampaignLifecycleFixture.snapshot()), codec.decode(bytes));
        JsonObject o = CampaignJson.read(bytes);
        assertEquals(Set.of("applicationModel", "campaign", "domains", "fileKey", "fileKind", "formatVersion", "integrity"), o.keySet());
        assertEquals("RULE_BOUND_CAMPAIGN", o.get("fileKind").getAsString());
        assertEquals("{\"a\":\"测试\",\"b\":\"quote\\\"slash\\\\\"}", new String(CampaignJson.canonical(JsonParser.parseString("{\"b\":\"quote\\\"slash\\\\\",\"a\":\"测试\"}")), StandardCharsets.UTF_8));
    }

    @Test void verifiedRuleBytesNeverStandInForTheEnvelopeTailOrChangedRows() {
        byte[] source = CampaignLifecycleFixture.fileBytes();
        Document checked = codec.decode(source);
        var rules = CampaignDomainCodec.verifiedRules();
        assertNotNull(rules);
        assertEquals(checked.snapshot().domains().material(), rules.material());
        assertEquals(checked, new CampaignCodec().decode(source));

        String canonical = new String(source, StandardCharsets.UTF_8);
        // A different layout is still a valid portable file and takes the strict full-reader path.
        String spaced = canonical.replace("\"domains\":{", "\"domains\" : { ");
        assertNotEquals(canonical, spaced);
        assertEquals(checked, codec.decode(spaced.getBytes(StandardCharsets.UTF_8)));
        String spacedTail = canonical.replace("\"resultDigest\":", " \"resultDigest\" : ");
        assertNotEquals(canonical, spacedTail);
        assertEquals(checked, codec.decode(spacedTail.getBytes(StandardCharsets.UTF_8)));
        String twice = canonical.replace("\"resultDigest\":", "\"material\":{},\"resultDigest\":");
        assertNotEquals(canonical, twice);
        assertThrows(StorageException.class, () -> codec.decode(twice.getBytes(StandardCharsets.UTF_8)));
        var forged = CampaignJson.read(source);
        forged.addProperty("fileKey", UUID.randomUUID().toString());
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(forged)));
        var domains = forged.getAsJsonObject("domains");
        domains.getAsJsonObject("material").getAsJsonArray("chains").remove(0);
        resign(forged);
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(forged)));
        assertEquals(checked, codec.decode(source));
        Arrays.fill(source, (byte) 0);
        assertArrayEquals(CampaignLifecycleFixture.fileBytes(), codec.encode(checked));
    }

    @Test void matchingFrozenObjectFeedsTheExactCanonicalBytesToTheFileDigest() {
        var rules = new JsonObject();
        rules.addProperty("text", "雪 🧭 \"a\" \\");
        var frozen = new CampaignJson.Frozen(rules);
        var prefix = "{\"a\":".getBytes(StandardCharsets.UTF_8);
        var original = new JsonObject();
        original.add("a", rules);
        original.addProperty("末", "保留后缀");
        byte[] full = CampaignJson.canonical(original);
        var compact = frozen.readMatchingObject(full, prefix, 1);
        assertTrue(compact.getAsJsonObject("a").isEmpty());
        assertEquals(CampaignJson.digest(CampaignCodec.FILE_DIGEST_DOMAIN, full),
                frozen.digestWithObject(CampaignCodec.FILE_DIGEST_DOMAIN, CampaignJson.canonical(compact), prefix));
        compact.addProperty("A", "new leading field");
        assertThrows(StorageException.class, () ->
                frozen.digestWithObject(CampaignCodec.FILE_DIGEST_DOMAIN, CampaignJson.canonical(compact), prefix));
        full[prefix.length] = ' ';
        assertNull(frozen.readMatchingObject(full, prefix, 1));
    }

    @Test void matchedRuleObjectsCountTheirFullSizeDepthAndNodesIncludingTheSuffix() {
        var values = new JsonArray();
        for (int i = 0; i < 999; i++) values.add(false);
        var many = new JsonArray();
        for (int i = 0; i < 999; i++) many.add(values);
        var object = new JsonObject();
        object.add("a", many);
        var frozen = new CampaignJson.Frozen(object);
        byte[] prefix = "{\"domains\":{\"material\":".getBytes(StandardCharsets.UTF_8);
        String start = new String(prefix, StandardCharsets.UTF_8) + new String(frozen.bytes(), StandardCharsets.UTF_8);
        assertNotNull(frozen.readMatchingObject((start + "}}").getBytes(StandardCharsets.UTF_8), prefix, 2));
        String full = start + "},\"integrity\":[" + "0,".repeat(995) + "0]}";
        assertThrows(StorageException.class, () -> frozen.readMatchingObject(full.getBytes(StandardCharsets.UTF_8), prefix, 2));
        assertThrows(StorageException.class, () -> frozen.readMatchingObject((start + "}}").getBytes(StandardCharsets.UTF_8), prefix, 31));
        assertThrows(StorageException.class, () -> frozen.readMatchingObject(new byte[CampaignJson.MAX_BYTES + 1], prefix, 2));
    }

    @Test void eachFileKeyAndChangedTailProduceIndependentCanonicalBytes() {
        var original = CampaignLifecycleFixture.snapshot();
        var extended = CampaignVerifiedPrefixTest.note(original, "雪地 🧭 \"记号\" \\");
        for (var snapshot : List.of(original, original, extended, original)) {
            var key = UUID.randomUUID().toString();
            var document = new Document(key, snapshot);
            byte[] actual = codec.encode(document);
            var parsed = CampaignJson.read(actual);
            assertEquals(key, parsed.get("fileKey").getAsString());
            assertEquals(CampaignDomainCodec.toJson(snapshot.domains().material()),
                    parsed.getAsJsonObject("domains").get("material"));
            resign(parsed);
            assertArrayEquals(CampaignJson.canonical(parsed), actual);
            assertEquals(document, new CampaignCodec().decode(actual));
            assertEquals(actual.length, codec.validateFileBudget(snapshot));
            assertEquals(CampaignJson.countNodes(parsed, 0), codec.capacity(snapshot).fileNodes().used());
            Arrays.fill(actual, (byte) 0);
            assertArrayEquals(CampaignJson.canonical(parsed), codec.encode(document));
        }
    }

    @Test void reopenedRevisionsRemainDistinctAndResignedRevisionGapsAreRejected() {
        var original = CampaignLifecycleFixture.snapshot();
        var input = new JsonObject();
        input.addProperty("text", "新运行");
        var commands = new CampaignDomainCommands();
        var state = commands.bind(original, "note", input, UUID.randomUUID(), 0,
                sides -> { throw new AssertionError("Unexpected die"); }, null).execute();
        var reopened = new Snapshot(original.campaignId(), original.name(), state);
        var continued = CampaignVerifiedPrefixTest.note(reopened, "继续");
        var file = codec.encode(new Document(CampaignLifecycleFixture.FILE, continued));
        assertEquals(List.of(0L, 1L, 0L, 1L), codec.decode(file).snapshot().history().stream()
                .map(CampaignDomainData.Root::revision).toList());
        var changed = CampaignJson.read(file);
        var domains = changed.getAsJsonObject("domains");
        assertEquals(Set.of("type", "material", "volumes", "roots", "resultDigest"), domains.keySet());
        var last = domains.getAsJsonArray("roots").asList().getLast().getAsJsonObject();
        var root = continued.history().getLast();
        var request = CampaignJson.read(root.space().request().getBytes(StandardCharsets.UTF_8));
        last.addProperty("revision", "2");
        last.addProperty("intent", CampaignDomainCommands.domainIntent(2, root.kind(), request, root.actor()));
        var failure = assertThrows(StorageException.class, () -> codec.decode(CampaignArchiveFixture.seal(changed)));
        assertEquals("INVALID_FILE", failure.code());
        assertEquals("Discontinuous run revision", failure.getCause().getMessage());
        assertEquals(continued, codec.decode(file).snapshot());
    }

    @Test void commandBudgetMatchesCompleteArchiveWithNewAndRetainedFacts() {
        Snapshot initial = CampaignLifecycleFixture.snapshot();
        Snapshot before = new Snapshot(initial.campaignId(), "é 测试 😀 \" \\", initial.domains());
        assertEquals(codec.encode(new Document(CampaignLifecycleFixture.FILE, before)).length, codec.validateFileBudget(before));

        JsonObject input = new JsonObject();
        input.addProperty("text", before.name());
        var domains = new CampaignDomainCommands().apply(before, "note", input,
                UUID.fromString("00000000-0000-4000-8000-000000000006"), sides -> { throw new AssertionError("Note does not roll"); });
        Snapshot after = new Snapshot(before.campaignId(), before.name(), domains);
        assertSame(before.history().getFirst(), after.history().getFirst());
        byte[] bytes = codec.encode(new Document(CampaignLifecycleFixture.FILE, after));
        assertEquals(bytes.length, codec.validateFileBudget(after));
        assertEquals(bytes.length, codec.validateFileBudget(codec.decode(bytes).snapshot()));
    }

    @Test void commandBudgetRejectsAlteredHistoryAfterMeasuringTheOriginal() {
        Snapshot original = CampaignLifecycleFixture.snapshot();
        codec.validateFileBudget(original);
        JsonObject domains = CampaignDomainCodec.toJson(original.domains()).getAsJsonObject();
        JsonArray roots = domains.getAsJsonArray("roots");
        roots.get(roots.size() - 1).getAsJsonObject().addProperty("after", "forged");
        Snapshot altered = new Snapshot(original.campaignId(), original.name(),
                CampaignDomainCodec.fromJson(domains, CampaignDomainData.State.class));
        assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> codec.validateFileBudget(altered)).code());
        assertEquals("INVALID_FILE", assertThrows(StorageException.class,
                () -> codec.validateFileBudget(altered, original, new CampaignDomainCommands())).code());
    }

    @Test void canonicalSizeAcceptsExactLimitAndCountsAnAdditionalUtf8CodePoint() {
        String prefix = "é测试😀\"\\";
        int padding = CampaignJson.MAX_BYTES - CampaignJson.canonical(new JsonPrimitive(prefix)).length;
        String text = prefix + "x".repeat(padding);
        assertEquals(CampaignJson.MAX_BYTES, CampaignJson.canonicalSize(new JsonPrimitive(text)));
        CampaignJson.requireByteBudget(CampaignJson.canonicalSize(new JsonPrimitive(text)));
        long overBudget = CampaignJson.canonicalSize(new JsonPrimitive(text + "😀"));
        assertEquals(CampaignJson.MAX_BYTES + 4L, overBudget);
        assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> CampaignJson.requireByteBudget(overBudget)).code());
        var unsigned = new JsonObject();
        unsigned.addProperty("a", "x".repeat(CampaignJson.MAX_BYTES - 8));
        assertEquals(CampaignJson.MAX_BYTES, CampaignJson.canonicalSize(unsigned));
        assertThrows(StorageException.class, () -> new CampaignJson.Fragments()
                .encodeWithDigest(unsigned, "TEST", "b", hash -> new JsonObject()));
    }

    @Test void largeDocumentsRequireValidUtf8AcrossChunksAndThroughTheEnd() {
        String label = "a".repeat(8185) + "🧭 汉字".repeat(80);
        String json = "{\"a\":\"" + label + "\"}";
        byte[] valid = json.getBytes(StandardCharsets.UTF_8);
        assertEquals(label, CampaignJson.read(valid).get("a").getAsString());
        byte[] damaged = valid.clone();
        damaged[8192] = (byte) 0xff;
        byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        trailing[valid.length] = (byte) 0xc3;
        for (byte[] invalid : List.of(damaged, trailing, ("\ufeff" + json).getBytes(StandardCharsets.UTF_8),
                (json + "{}").getBytes(StandardCharsets.UTF_8))) {
            assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> CampaignJson.read(invalid)).code());
        }
    }

    @Test void strictReaderRejectsInvalidUtf8BomDuplicateKeysTrailingContentUnknownFieldsAndLoneSurrogates() {
        for (byte[] bad : List.of(new byte[]{(byte) 0xc3, 0x28}, "\ufeff{}".getBytes(StandardCharsets.UTF_8), "{\"x\":1,\"x\":2}".getBytes(StandardCharsets.UTF_8), "{} {}".getBytes(StandardCharsets.UTF_8), "{\"x\":\"\\ud800\"}".getBytes(StandardCharsets.UTF_8))) assertThrows(StorageException.class, () -> CampaignJson.read(bad));
        JsonObject root = CampaignJson.read(CampaignLifecycleFixture.fileBytes()); root.addProperty("unknown", true);
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(root)));
    }

    @Test void validDigestDoesNotPermitHistoricalDiscontinuityWrongCurrentHpOrUnknownRules() {
        JsonObject wrongHistory = CampaignJson.read(CampaignLifecycleFixture.fileBytes());
        wrongHistory.getAsJsonObject("domains").getAsJsonArray("roots").get(1).getAsJsonObject().addProperty("sequence", "3");
        resign(wrongHistory);
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(wrongHistory)));
        JsonObject wrongHp = CampaignArchiveFixture.expand(CampaignLifecycleFixture.fileBytes());
        var fields = wrongHp.getAsJsonObject("domains").getAsJsonObject("manual").getAsJsonArray("characters")
                .get(0).getAsJsonObject().getAsJsonObject("current").getAsJsonArray("fields");
        fields.asList().stream().map(JsonElement::getAsJsonArray)
                .filter(row -> row.get(0).getAsString().equals("hp.current")).findFirst().orElseThrow()
                .set(1, new JsonPrimitive("9"));
        resign(wrongHp);
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(wrongHp)));
        JsonObject unknownRules = CampaignJson.read(CampaignLifecycleFixture.fileBytes());
        unknownRules.getAsJsonObject("domains").getAsJsonObject("material").addProperty("interpretation", "unknown");
        resign(unknownRules);
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(unknownRules)));
    }

    @Test void invalidRuleCharacterHistoryReturnsTheStableFileErrorAfterDigestVerification() {
        var file = ruleCharacterFile();
        file.getAsJsonObject("domains").getAsJsonArray("characters").get(0).getAsJsonObject()
                .getAsJsonObject("history").getAsJsonArray("events").get(0).getAsJsonObject()
                .getAsJsonObject("after").addProperty("version", "1");
        resign(file);

        var invalid = assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(file)));
        assertEquals("INVALID_FILE", invalid.code());
        assertEquals("Complete facts differ from retained root consequences", invalid.getMessage());
    }

    @Test void forgedInitialGrantCannotOpenEvenWithAnUpdatedFileDigest() {
        var file = ruleCharacterFile();
        var plan = file.getAsJsonObject("domains").getAsJsonArray("characters").get(0).getAsJsonObject()
                .getAsJsonObject("initial").getAsJsonObject("character");
        var grants = plan.getAsJsonArray("grants");
        var fixedGrant = grants.asList().stream().map(JsonElement::getAsJsonObject)
                .filter(grant -> grant.get("kind").getAsString().endsWith("FIXED")).findFirst().orElseThrow();
        fixedGrant.addProperty("suppressed", !fixedGrant.get("suppressed").getAsBoolean());
        resign(file);

        var invalid = assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(file)));
        assertEquals("INVALID_FILE", invalid.code());
        assertEquals("Complete facts differ from retained root consequences", invalid.getMessage());
    }

    private JsonObject ruleCharacterFile() {
        Snapshot empty = CampaignRuleFixtures.snapshot(CampaignLifecycleFixture.CAMPAIGN, "测试");
        JsonObject input = new JsonObject();
        input.addProperty("name", "战士");
        input.addProperty("kind", "PC");
        input.addProperty("classKey", "fighter");
        input.addProperty("backgroundKey", "custom_artisan");
        var domains = new CampaignDomainCommands().apply(empty, "character-create", input,
                UUID.fromString("00000000-0000-4000-8000-000000000005"), sides -> { throw new AssertionError("Character creation does not roll"); });
        var snapshot = new Snapshot(empty.campaignId(), empty.name(), domains);
        return CampaignArchiveFixture.expand(codec.encode(new Document(CampaignLifecycleFixture.FILE, snapshot)));
    }

    @Test void codePointsNfcAndBusinessIntegerGrammarAreStrict() {
        assertEquals("😀".repeat(80), CampaignJson.name("😀".repeat(80)));
        for (String name : List.of("😀".repeat(81), "e\u0301", "x\u0085", "x\u007f", " ")) assertThrows(StorageException.class, () -> CampaignJson.name(name));
        JsonObject changed = CampaignJson.read(CampaignLifecycleFixture.fileBytes());
        changed.getAsJsonObject("campaign").addProperty("eventTail", "020"); resign(changed);
        assertThrows(StorageException.class, () -> codec.decode(CampaignJson.canonical(changed)));
    }
    private static void resign(JsonObject root) {
        CampaignArchiveFixture.seal(root);
    }
}
