package com.dndtool.service.storage;

import com.dndtool.persistence.storage.CampaignDomainRepository;
import com.dndtool.service.HistorySequence;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import static com.dndtool.service.storage.CampaignData.*;
import static com.dndtool.service.storage.CampaignDomainData.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class CampaignVolumeTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static Snapshot start() { return CampaignRuleFixtures.snapshot(id(), "卷边界"); }
    private static JsonObject note(String text) {
        var input = new JsonObject();
        input.addProperty("text", text);
        return input;
    }
    private static Snapshot append(Snapshot snapshot, int count, String text) {
        var commands = new CampaignDomainCommands();
        for (int i = 0; i < count; i++) {
            var state = commands.apply(snapshot, "note", note(text + i), UUID.randomUUID(), sides -> fail("Unexpected die"));
            snapshot = new Snapshot(snapshot.campaignId(), snapshot.name(), state);
        }
        return snapshot;
    }

    @Test void sealedHistoryIsPagedByAbsoluteSequenceAndOnlyMatchingCheckpointsAreReused() throws Exception {
        Snapshot cut = append(start(), 512, "早期记事 ");
        Snapshot left = append(cut, 120, "分支甲 ");
        var codec = new CampaignCodec();
        byte[] file = codec.encode(new Document(id(), left));
        assertEquals(file.length, codec.validateFileBudget(left));
        var domains = CampaignJson.read(file).getAsJsonObject("domains");
        assertEquals(2, domains.getAsJsonArray("volumes").size());
        assertEquals(120, domains.getAsJsonArray("roots").size());
        assertEquals(512, HistorySequence.archivedSize(left.history()));
        verifyNoteCheckpoints(left, domains);
        assertEquals(left, codec.decode(file).snapshot());

        Snapshot right = append(cut, 1, "分支乙 ");
        assertSame(cut.domains(), CampaignDomainValidation.verifiedPrefix(right));
        assertEquals(right, codec.decode(codec.encode(new Document(id(), right))).snapshot());
        assertNotEquals(left.history().get(512).operationId(), right.history().getLast().operationId());
        assertThrows(StorageException.class, () -> new CampaignDomainCommands().apply(right, "note",
                note("重复"), cut.history().getFirst().operationId(), sides -> fail("Unexpected die")));

        // A fresh replay session, independent of the two recent snapshots in the process.
        var replay = new CampaignReplay(new CampaignReplay.Source(left), null, new CampaignDomainCommands(),
                new CampaignResultProof(), null);
        var cold = replay.run().domains();
        var pages = new CampaignHistoryView.Pages(cold);
        CampaignHistoryView.workspace(cold, new JsonObject(), 0);
        assertEquals(100, pages.read(0, false).getAsJsonArray("roots").size());
        assertEquals(0, CampaignJournal.pageLoads(cold));
        var middle = pages.read(302, true).getAsJsonArray("roots");
        assertEquals(202, middle.get(0).getAsJsonObject().get("sequence").getAsInt());
        assertEquals(301, middle.asList().getLast().getAsJsonObject().get("sequence").getAsInt());
        assertEquals(2, CampaignJournal.pageLoads(cold));
        assertEquals(middle, pages.read(302, false).getAsJsonArray("roots"));
        assertEquals(2, CampaignJournal.pageLoads(cold));
        assertEquals(left.domains(), cold);
    }

    @Test void earlierVolumeAndDivergentSiblingCanResumeWithoutTrustingTheLaterSuffix() {
        var origin = append(start(), 2 * CampaignVolumes.ROOTS, "共享 ");
        var earlier = append(origin, 3, "短分支 ");
        var later = append(origin, 4 * CampaignVolumes.ROOTS, "较长分支 ");
        var codec = new CampaignCodec();
        byte[] left = codec.encode(new Document(id(), earlier));
        byte[] right = codec.encode(new Document(id(), later));
        append(start(), 512, "其他战役 ");
        assertNull(CampaignDomainValidation.verifiedPrefix(later));

        var restored = codec.decode(right).snapshot();
        var prefix = CampaignDomainValidation.verifiedPrefix(earlier);
        assertNotNull(prefix);
        assertEquals(origin.history().size(), prefix.roots().size());
        assertSame(HistorySequence.sections(restored.history()).get(1), HistorySequence.sections(prefix.roots()).getLast());
        var shorter = codec.decode(left).snapshot();
        assertSame(HistorySequence.sections(prefix.roots()), HistorySequence.sections(shorter.history()));
        assertEquals(0, CampaignJournal.pageLoads(shorter.domains()));
        assertEquals(earlier.history().getLast(), shorter.history().getLast());
        // Evict both recent tails without producing a new volume. Visiting the old save
        // must leave the later verified part of the chain available.
        CampaignData.validate(start());
        CampaignData.validate(start());
        assertSame(restored.domains(), CampaignDomainValidation.verifiedPrefix(later));
        var sibling = append(earlier, CampaignVolumes.ROOTS, "分叉 ");
        assertEquals(origin.history().size(), CampaignDomainValidation.verifiedPrefix(later).roots().size());
        assertEquals(sibling, codec.decode(codec.encode(new Document(id(), sibling))).snapshot());
    }

    @Test void aHotPrefixCanContinueInsideTheNextVolumeOnlyAfterComparingItsActualRecords() {
        var base = append(start(), 256, "共同 ");
        var hot = append(base, 255, "未封卷 ");
        var sealed = append(hot, 2, "继续 ");
        var other = append(append(base, 255, "不同 "), 2, "继续 ");
        var input = new CampaignReplay.Source(sealed);
        assertTrue(input.extendsPrefix(hot));
        assertFalse(new CampaignReplay.Source(other).extendsPrefix(hot));
        var proof = new CampaignResultProof();
        var replay = new CampaignReplay(input, hot.domains(), new CampaignDomainCommands(), proof, null);
        var resumed = replay.run();
        assertEquals(1, replay.cuts.size());
        assertEquals(sealed, resumed);
        var fresh = new CampaignResultProof();
        assertEquals(fresh.finish(sealed.domains(), null), proof.digest());
        assertEquals(fresh.usage(), proof.usage());
        // Re-signing a bad checkpoint cannot bypass the remaining root and its cut.
        var bad = new ArrayList<>(CampaignJournal.volumes(sealed.history()));
        var last = bad.removeLast();
        bad.add(new Volume(last.first(), last.last(), last.rawBytes(), last.digest(), "0".repeat(64), last.payload()));
        var forged = new CampaignReplay.Source(sealed.campaignId(), sealed.name(), sealed.domains().material(),
                bad, HistorySequence.active(sealed.history()));
        assertTrue(forged.extendsPrefix(hot));
        assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> new CampaignReplay(forged,
                hot.domains(), new CampaignDomainCommands(), new CampaignResultProof(), null).run()).code());
    }

    // Notes leave the derived state unchanged. This independently checks the framing and
    // chain across two cuts and a non-empty tail without calling the production proof builder.
    private static void verifyNoteCheckpoints(Snapshot snapshot, JsonObject domains) throws Exception {
        var origin = new JsonArray();
        origin.add("campaign-spaces-6");
        origin.add(snapshot.campaignId());
        origin.add(snapshot.name());
        origin.add(domains.get("material"));
        String prior = digest("DND-CAMPAIGN-ORIGIN", CampaignJson.canonical(origin));
        String result = CampaignArchiveFixture.archive(CampaignDomainCodec.toJson(snapshot.domains()).getAsJsonObject())
                .get("resultDigest").getAsString();
        String terminal = result;
        int next = 1;
        for (var element : domains.getAsJsonArray("volumes")) {
            var volume = element.getAsJsonObject();
            int last = volume.get("last").getAsInt();
            assertEquals(next, volume.get("first").getAsInt());
            var expected = new ByteArrayOutputStream();
            for (; next <= last; next++) {
                expected.writeBytes(CampaignDomainCodec.encode(snapshot.history().get(next - 1)));
                expected.write('\n');
            }
            byte[] packed = Base64.getDecoder().decode(volume.get("payload").getAsString());
            try (var input = new InflaterInputStream(new ByteArrayInputStream(packed))) {
                assertArrayEquals(expected.toByteArray(), input.readAllBytes());
            }
            assertEquals(expected.size(), volume.get("rawBytes").getAsInt());
            String hash = digest("DND-CAMPAIGN-VOLUME", expected.toByteArray());
            assertEquals(hash, volume.get("digest").getAsString());
            var checkpoint = new JsonArray();
            checkpoint.add(prior);
            checkpoint.add(volume.get("first"));
            checkpoint.add(volume.get("last"));
            checkpoint.add(hash);
            checkpoint.add(terminal);
            prior = digest("DND-CAMPAIGN-CHECKPOINT", CampaignJson.canonical(checkpoint));
            assertEquals(prior, volume.get("checkpoint").getAsString());
            var suffix = new JsonArray();
            suffix.add(prior);
            suffix.add(result);
            terminal = digest("DND-CAMPAIGN-RESULT-TAIL", CampaignJson.canonical(suffix));
        }
        assertEquals(terminal, domains.get("resultDigest").getAsString());
    }

    private static String digest(String domain, byte[] raw) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        sha.update((domain + "\0" + "1\0").getBytes(StandardCharsets.US_ASCII));
        return HexFormat.of().formatHex(sha.digest(raw));
    }

    @Test void byteCutRetainsTheCompleteRequestAndRoundTripsTheVolume() {
        var source = append(start(), 55, "行".repeat(4050));
        var document = new Document(id(), source);
        var codec = new CampaignCodec();
        var bytes = codec.encode(document);
        var volumes = CampaignJournal.volumes(source.history());
        assertEquals(1, volumes.size());
        Volume volume = volumes.getFirst();
        assertTrue(volume.last() < 55 && volume.rawBytes() >= CampaignVolumes.TARGET_BYTES);
        long extra = source.history().stream()
                .mapToLong(r -> Math.max(0, CampaignDomainCodec.encode(r).length + 1L - 4096)).sum();
        assertTrue(extra > 0);
        var usage = codec.capacity(source);
        assertEquals(extra, usage.replayBytes().extra().used());
        assertEquals(0, usage.expandedBytes().extra().used());
        var cold = new CampaignReplay(new CampaignReplay.Source(source), null,
                new CampaignDomainCommands(), new CampaignResultProof(), null).run();
        assertEquals(usage, new CampaignCodec().capacity(cold));
        var last = CampaignVolumes.open(volume).getLast();
        assertTrue(volume.rawBytes() - CampaignDomainCodec.encode(last).length - 1 < CampaignVolumes.TARGET_BYTES);
        assertEquals(last, source.history().get(volume.last() - 1));

        var decoded = new CampaignCodec().decode(bytes);
        assertEquals(document, decoded);
        assertArrayEquals(bytes, codec.encode(decoded));
    }

    @Test void importRejectsUnsegmentedFormatBeforePublishingASave(@TempDir Path root) throws Exception {
        byte[] current = CampaignLifecycleFixture.fileBytes();
        var old = CampaignJson.read(current);
        old.addProperty("formatVersion", 4);
        old.getAsJsonObject("domains").remove("volumes");
        byte[] rejected = CampaignArchiveFixture.seal(old);
        try (var service = new CampaignStorageService(root)) {
            assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> service.importFile(rejected)).code());
            try (var files = Files.list(root.resolve("saves"))) {
                assertEquals(0, files.count());
            }
            assertEquals(CampaignLifecycleFixture.FILE, service.importFile(current).fileKey());
        }
    }

    @Test void aResignedEnvelopeCannotChangeOrderingPayloadBoundariesCheckpointsOrResults() {
        var codec = new CampaignCodec();
        var source = append(start(), 513, "记录 ");
        var file = CampaignJson.read(codec.encode(new Document(id(), source)));
        for (int unsupported : List.of(1, 2, 3, 4, 6)) {
            var changed = file.deepCopy();
            changed.addProperty("formatVersion", unsupported);
            assertInvalid(codec, CampaignArchiveFixture.seal(changed));
        }
        var wrongType = file.deepCopy();
        wrongType.addProperty("formatVersion", "5");
        assertInvalid(codec, CampaignArchiveFixture.seal(wrongType));
        List<Consumer<JsonObject>> mutations = List.of(
                d -> d.remove("volumes"),
                d -> d.getAsJsonArray("volumes").remove(0),
                d -> Collections.swap(d.getAsJsonArray("volumes").asList(), 0, 1),
                d -> d.getAsJsonArray("volumes").add(first(d).deepCopy()),
                d -> first(d).addProperty("last", "255"),
                d -> first(d).addProperty("rawBytes", Long.toString(Long.MAX_VALUE)),
                d -> first(d).addProperty("rawBytes", Long.toString(first(d).get("rawBytes").getAsLong() + 1)),
                d -> first(d).addProperty("rawBytes", Long.toString(first(d).get("rawBytes").getAsLong() - 1)),
                d -> first(d).addProperty("payload", "%%%"),
                d -> first(d).addProperty("digest", "0".repeat(64)),
                d -> first(d).addProperty("checkpoint", "0".repeat(64)),
                d -> d.addProperty("resultDigest", "0".repeat(64)),
                d -> resizePayload(first(d), -1),
                d -> resizePayload(first(d), 1),
                d -> rewriteRoot(first(d)));
        for (var mutate : mutations) {
            var changed = file.deepCopy();
            mutate.accept(changed.getAsJsonObject("domains"));
            assertInvalid(codec, CampaignArchiveFixture.seal(changed));
        }
        assertEquals(source, codec.decode(CampaignJson.canonical(file)).snapshot());
        var invalidRecord = file.deepCopy();
        first(invalidRecord.getAsJsonObject("domains")).addProperty("rawBytes", "0");
        assertEquals("INVALID_DOMAIN_DOCUMENT", assertThrows(StorageException.class,
                () -> codec.decode(CampaignArchiveFixture.seal(invalidRecord))).code());
        var renamed = file.deepCopy();
        renamed.getAsJsonObject("campaign").addProperty("name", "另一战役");
        assertInvalid(codec, CampaignArchiveFixture.seal(renamed));
        var allHot = file.deepCopy();
        allHot.add("domains", CampaignArchiveFixture.archive(CampaignDomainCodec.toJson(source.domains()).getAsJsonObject()));
        assertInvalid(codec, CampaignArchiveFixture.seal(allHot));
    }

    @Test void aSmallerLaterFileIsStillVerifiedAfterItsLongerUncompressedPredecessors(@TempDir Path temp)
            throws Exception {
        var codec = new CampaignCodec();
        var early = append(start(), 254, "待封存 ");
        var middle = append(early, 1, "卷前 ");
        var latest = append(middle, 2, "跨卷 ");
        var compressed = codec.encode(new Document(id(), latest));
        var uncompressed = codec.encode(new Document(id(), middle));
        assertTrue(compressed.length < uncompressed.length);
        try (var service = new CampaignStorageService(temp)) {
            service.importFile(compressed);
            service.importFile(uncompressed);
            service.importFile(codec.encode(new Document(id(), early)));
            // An otherwise valid noncanonical input need not have a usable scheduling hint.
            byte[] other = codec.encode(new Document(id(), start()));
            var padded = new ByteArrayOutputStream();
            padded.writeBytes(" ".repeat(1200).getBytes(StandardCharsets.US_ASCII));
            padded.writeBytes(other);
            service.importFile(padded.toByteArray());
        }
        append(start(), 512, "另一个战役 ");
        try (var service = new CampaignStorageService(temp)) {
            assertEquals(4, service.savedCampaigns().stream().filter(CampaignStorageService.SavedCampaign::available).count());
            CampaignVerifiedPrefixTest.assertPrefix(latest, latest);
            CampaignVerifiedPrefixTest.assertPrefix(middle, middle);
        }
    }

    @Test void aFailedColdSuffixCannotPublishIntermediateCheckpoints() {
        var codec = new CampaignCodec();
        var source = append(start(), 513, "原战役 ");
        byte[] file = codec.encode(new Document(id(), source));
        // Evict both recently validated states and replace the verified volume index.
        append(start(), 512, "另一个战役 ");
        assertNull(CampaignDomainValidation.verifiedPrefix(source));
        var invalid = CampaignJson.read(file);
        invalid.getAsJsonObject("domains").addProperty("resultDigest", "0".repeat(64));
        assertInvalid(codec, CampaignArchiveFixture.seal(invalid));
        assertNull(CampaignDomainValidation.verifiedPrefix(source));
        var accepted = codec.decode(file).snapshot();
        assertEquals(source, accepted);
        assertSame(accepted.domains(), CampaignDomainValidation.verifiedPrefix(source));
    }

    private static JsonObject first(JsonObject domains) {
        return domains.getAsJsonArray("volumes").get(0).getAsJsonObject();
    }

    private static void resizePayload(JsonObject v, int delta) {
        var bytes = Base64.getDecoder().decode(v.get("payload").getAsString());
        v.addProperty("payload", Base64.getEncoder().encodeToString(Arrays.copyOf(bytes, bytes.length + delta)));
    }

    private static void rewriteRoot(JsonObject v) {
        var raw = CampaignVolumes.expand(Base64.getDecoder().decode(v.get("payload").getAsString()), v.get("rawBytes").getAsInt());
        var altered = new String(raw, StandardCharsets.UTF_8).replaceFirst("记录 0", "改写 0").getBytes(StandardCharsets.UTF_8);
        assertFalse(Arrays.equals(raw, altered));
        v.addProperty("digest", CampaignJson.digest("DND-CAMPAIGN-VOLUME", altered));
        v.addProperty("payload", Base64.getEncoder().encodeToString(CampaignVolumes.compress(altered)));
    }

    private static void assertInvalid(CampaignCodec codec, byte[] bytes) {
        assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> codec.decode(bytes)).code());
    }

    @Test void expansionIsChargedAcrossVolumesBeforeAnyUntrustedPayloadIsInflated() {
        var volumes = new ArrayList<Volume>();
        for (int i = 1; i <= 4; i++) volumes.add(new Volume(i, i, CampaignVolumes.MAX_VOLUME_BYTES,
                "a".repeat(64), "b".repeat(64), "broken"));
        var error = assertThrows(StorageException.class, () -> CampaignVolumes.checkManifest(volumes, 0));
        assertEquals("REPLAY_CAPACITY", error.code());
        // The same aggregate length can fit when it represents full ordinary volumes.
        volumes.clear();
        for (int i = 0; i < 68; i++) volumes.add(new Volume(i * 256 + 1, (i + 1) * 256,
                1 << 20, "a".repeat(64), "b".repeat(64), "broken"));
        assertEquals(68 * 256, CampaignVolumes.checkManifest(volumes, 0));
        assertThrows(StorageException.class, () -> CampaignVolumes.checkManifest(List.of(), CampaignVolumes.ROOTS));
    }

    @Test void aBranchRecoversItsPendingSaveAndOpensAloneWithoutTheOriginalFile(@TempDir Path temp) throws Exception {
        var origin = new Document(id(), append(start(), 255, "共同前缀 "));
        var codec = new CampaignCodec();
        var parent = temp.resolve("parent");
        String request = id(), run;
        Snapshot branch;
        var interrupt = new AtomicBoolean();
        try (var host = new CampaignStorageService(parent, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_P2 && interrupt.getAndSet(false))
                throw new IllegalStateException("interrupted after writing the branch");
        })) {
            host.importFile(codec.encode(origin));
            var session = host.open(origin.fileKey());
            run = host.status().runId();
            host.domainCommand(id(), session.epoch(), 0, "note", note("分支卷末"));
            host.domainCommand(id(), session.epoch(), 1, "note", note("首条热记录"));
            branch = host.accessSnapshot().snapshot();
            interrupt.set(true);
            assertThrows(IllegalStateException.class, () -> host.save(request, session.epoch(), 2));
            assertFalse(interrupt.get());
        }
        String key;
        byte[] bytes;
        try (var host = new CampaignStorageService(parent)) {
            var session = host.recover(run);
            assertEquals(branch, host.accessSnapshot().snapshot());
            key = host.save(request, session.epoch(), 2).fileKey();
            assertNotEquals(origin.fileKey(), key);
            bytes = Files.readAllBytes(host.savedFile(key));
            assertEquals(origin, codec.decode(Files.readAllBytes(host.savedFile(origin.fileKey()))));
        }
        append(start(), 512, "挤出进程缓存 ");
        assertNull(CampaignDomainValidation.verifiedPrefix(branch));
        try (var host = new CampaignStorageService(temp.resolve("portable"))) {
            host.importFile(bytes);
            var session = host.open(key);
            assertEquals(branch, host.accessSnapshot().snapshot());
            assertEquals(256, HistorySequence.archivedSize(branch.history()));
            host.domainCommand(id(), session.epoch(), 0, "note", note("独立继续"));
            var saved = host.end(id(), session.epoch(), 1);
            var resumed = codec.decode(Files.readAllBytes(host.savedFile(saved.fileKey()))).snapshot();
            assertTrue(HistorySequence.startsWith(resumed.history(), branch.history()));
            assertEquals(258, resumed.history().size());
        }
    }

    @Test void aDamagedLocalCheckpointBlocksRecoveryAndPreservesTheRun(@TempDir Path temp) throws Exception {
        var origin = new Document(id(), append(start(), 256, "已存 "));
        var codec = new CampaignCodec();
        String run;
        try (var service = new CampaignStorageService(temp)) {
            service.importFile(codec.encode(origin));
            var opened = service.open(origin.fileKey());
            run = service.status().runId();
            service.domainCommand(id(), opened.epoch(), 0, "note", note("尚未另存"));
        }
        var database = temp.resolve("runs").resolve(run).resolve("run.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                var sql = connection.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE history_runtime_volume SET document="
                    + "json_set(document,'$.checkpoint',lower(hex(zeroblob(32))))"));
        }
        try (var service = new CampaignStorageService(temp)) {
            assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class, () -> service.recover(run)).code());
            assertEquals("BLOCKED", service.status().state());
            assertTrue(Files.exists(database));
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                var sql = connection.createStatement();
                var records = sql.executeQuery("SELECT sequence FROM history_runtime_root")) {
            assertTrue(records.next());
            assertEquals(257, records.getLong(1));
            assertFalse(records.next());
        }
    }

    @Test void aCutRollsBackAsOneOperationAndADeletedNotesOnlyVolumeCannotPassColdRead(@TempDir Path temp)
            throws Exception {
        var base = append(start(), 255, "笔记 ");
        var codec = new CampaignCodec();
        var document = new Document(id(), base);
        var fault = new AtomicBoolean();
        String request = id();
        String run;
        try (var service = new CampaignStorageService(temp, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE && fault.getAndSet(false))
                throw new IllegalStateException("injected");
        })) {
            service.importFile(codec.encode(document));
            var active = service.open(document.fileKey());
            run = service.status().runId();
            var input = note("卷末");
            fault.set(true);
            assertThrows(RuntimeException.class, () -> service.domainCommand(request, active.epoch(), 0, "note", input));
            assertEquals(base, service.accessSnapshot().snapshot());
            assertFalse(service.domainCommand(request, active.epoch(), 0, "note", input).lastCommand().replayed());
            assertTrue(service.domainCommand(request, active.epoch(), 0, "note", input).lastCommand().replayed());
            assertEquals(1, CampaignJournal.volumes(service.accessSnapshot().snapshot().history()).size());
        }
        try (var service = new CampaignStorageService(temp)) {
            var current = service.recover(run);
            assertTrue(service.domainCommand(request, current.epoch(), 0, "note", note("卷末")).lastCommand().replayed());
            assertEquals(256, service.accessSnapshot().snapshot().history().size());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("runs").resolve(run).resolve("run.db"));
                    var sql = connection.createStatement()) {
                sql.execute("BEGIN IMMEDIATE");
                try {
                    assertEquals(1, sql.executeUpdate("DELETE FROM history_runtime_volume"));
                    assertThrows(SQLException.class, () -> new CampaignDomainRepository().read(connection));
                } finally {
                    sql.execute("ROLLBACK");
                }
            }
            assertEquals(256, service.accessSnapshot().snapshot().history().size());
        }
    }
}
