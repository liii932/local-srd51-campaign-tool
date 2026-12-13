package com.dndtool.service.storage;

import com.dndtool.service.storage.CampaignData.Document;
import com.dndtool.service.storage.CampaignData.Snapshot;
import com.dndtool.service.storage.CampaignStorageService.Boundary;
import com.dndtool.service.storage.CampaignStorageService.SavedCampaign;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.dndtool.service.storage.CampaignLifecycleFixture.*;
import static com.dndtool.service.storage.CampaignVerifiedPrefixTest.assertPrefix;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class CampaignSaveSummaryTest {
    @TempDir Path temporary;
    private Path root() { return temporary.resolve("managed"); }
    private Path file(String key) { return root().resolve("saves").resolve(key + ".json"); }
    private static String id() { return UUID.randomUUID().toString(); }

    @Test void firstListAfterAcceptanceDoesNotDecodeTheSameCheckpointAgain() throws Exception {
        try (var service = new CampaignStorageService(root())) {
            var created = service.create("Accepted");
            var snapshot = service.accessSnapshot().snapshot();
            var initial = service.status().saveFiles().getFirst();
            assertReadyWithoutReplay(service, initial, snapshot);
            var manual = service.save(id(), created.epoch(), created.revision()).fileKey();
            assertReadyWithoutReplay(service, manual, snapshot);
            var end = service.end(id(), created.epoch(), created.revision()).fileKey();
            assertReadyWithoutReplay(service, end, snapshot);
            assertEquals(end, service.hostState().lastSavedFileKey());
            assertTrue(service.hostState().lastSavedFileAvailable());
        }
    }

    private static void assertReadyWithoutReplay(CampaignStorageService service, String key,
                                                 Snapshot saved) throws Exception {
        // Evict the campaign's verified prefix. A second decode for the list would put it back.
        evictPrefixes();
        assertPrefix(null, saved);
        var row = service.savedCampaigns().stream().filter(s -> s.fileKey().equals(key)).findFirst().orElseThrow();
        assertTrue(row.available());
        assertEquals(saved.name(), row.name());
        assertNotNull(row.savedAt());
        assertPrefix(null, saved);
    }

    private static void evictPrefixes() {
        CampaignData.validate(CampaignRuleFixtures.snapshot(id(), "Other one"));
        CampaignData.validate(CampaignRuleFixtures.snapshot(id(), "Other two"));
    }

    @Test void coldListChecksShorterSavesFirstWithoutChangingDisplayOrderOrTrustingSize() throws Exception {
        var codec = new CampaignCodec();
        var first = CampaignRuleFixtures.snapshot(id(), "Shared title");
        var middle = CampaignVerifiedPrefixTest.note(first, "First note");
        var last = CampaignVerifiedPrefixTest.note(middle, "Later note");
        List<String> keys = List.of("00000000-0000-4000-8000-000000000011", "00000000-0000-4000-8000-000000000012",
                "00000000-0000-4000-8000-000000000013");
        try (var service = new CampaignStorageService(root())) {
            var snapshots = List.of(last, middle, first);
            for (int i = 0; i < keys.size(); ++i) {
                service.importFile(codec.encode(new Document(keys.get(i), snapshots.get(i))));
            }
            evictPrefixes();
            var rows = service.savedCampaigns();
            assertEquals(keys, rows.stream().map(SavedCampaign::fileKey).toList());
            assertEquals(List.of(2L, 1L, 0L), rows.stream().map(SavedCampaign::eventTail).toList());
            assertPrefix(last, last);
            assertPrefix(middle, middle);
            var path = file(keys.getFirst());
            var original = Files.readAllBytes(path);
            var modified = Files.getLastModifiedTime(path);
            Files.write(path, new byte[original.length]);
            Files.setLastModifiedTime(path, FileTime.fromMillis(modified.toMillis() + 5000));
            var damaged = service.savedCampaigns();
            assertEquals(List.of(true, true, false), damaged.stream().map(SavedCampaign::available).toList());
            assertEquals(keys.getFirst(), damaged.getLast().fileKey());
            assertThrows(StorageException.class, () -> service.open(keys.getFirst()));
            assertThrows(StorageException.class, () -> service.savedFile(keys.getFirst()));
            assertEquals("IDLE", service.status().state());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preparationReusesOnlyTheExactBytesDecodedByOpen(boolean extraWhitespace) throws Exception {
        byte[] canonical = fileBytes();
        byte[] source = extraWhitespace ? Arrays.copyOf(canonical, canonical.length + 1) : canonical;
        if (extraWhitespace) source[canonical.length] = '\n';
        Snapshot saved = snapshot();
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary == Boundary.AFTER_ALLOCATION_WRITE) evictPrefixes();
            // The next operation rebuilds SQLite. Only a fresh decode of input.json can fill this gap.
            if (boundary == Boundary.AFTER_PREPARATION_PUBLISH)
                assertDoesNotThrow(() -> assertPrefix(extraWhitespace ? saved : null, saved));
        })) {
            var key = service.importFile(source).fileKey();
            var opened = service.open(key);
            assertEquals(2, opened.history().size());
            assertEquals(key, service.hostState().sourceFileKey());
            Path prepared = root().resolve("runs").resolve(service.status().runId()).resolve("input.json");
            assertArrayEquals(canonical, Files.readAllBytes(prepared));
            assertArrayEquals(source, Files.readAllBytes(file(key)));
        }
    }

    @Test void reopenedInputChangedDuringPreparationCannotUseTheVerifiedSource() throws Exception {
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary != Boundary.AFTER_ALLOCATION_WRITE) return;
            try (var runs = Files.list(root().resolve("runs"))) {
                Path path = runs.findFirst().orElseThrow().resolve("input.json");
                byte[] bytes = Files.readAllBytes(path);
                bytes[bytes.length / 2] ^= 1;
                Files.write(path, bytes);
            } catch (IOException e) { throw new UncheckedIOException(e); }
        })) {
            String key = service.importFile(fileBytes()).fileKey();
            assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class, () -> service.open(key)).code());
            assertArrayEquals(fileBytes(), Files.readAllBytes(file(key)));
            assertEquals("RESIDUAL", service.status().state());
            try (var runs = Files.list(root().resolve("runs"))) {
                assertFalse(Files.exists(runs.findFirst().orElseThrow().resolve("run.db")));
            }
        }
    }
}
