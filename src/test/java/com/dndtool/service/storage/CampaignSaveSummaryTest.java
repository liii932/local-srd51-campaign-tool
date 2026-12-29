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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

    @Test void activeWorkspaceDoesNotReplayDetachedFilesAndStillChecksTheLatestSave() throws Exception {
        var detached = CampaignRuleFixtures.snapshot(id(), "Another expedition");
        String other = id();
        try (var service = new CampaignStorageService(root())) {
            assertEquals(0, service.currentHostEpoch());
            var created = service.create("Beacon");
            var saved = service.save(id(), created.epoch(), 0);
            Files.write(file(other), new CampaignCodec().encode(new Document(other, detached)));
            evictPrefixes();
            assertEquals(created.epoch(), service.currentHostEpoch());
            var workspace = service.hostWorkspace(true);
            assertEquals(created.epoch(), workspace.campaign().epoch());
            var state = workspace.host();
            assertTrue(state.status().saveFiles().contains(other));
            assertEquals(List.of(saved.fileKey()), state.savedCampaigns().stream().map(SavedCampaign::fileKey).toList());
            assertTrue(state.lastSavedFileAvailable());
            assertPrefix(null, detached);

            byte[] original = Files.readAllBytes(file(saved.fileKey()));
            Files.writeString(file(saved.fileKey()), "{}");
            assertFalse(service.hostState(true).lastSavedFileAvailable());
            assertPrefix(null, detached);
            Files.write(file(saved.fileKey()), original);
            assertTrue(service.hostState(true).lastSavedFileAvailable());
            assertEquals(3, service.hostState().savedCampaigns().size());
            assertPrefix(detached, detached);
            service.end(id(), created.epoch(), 0);
            assertEquals(0, service.currentHostEpoch());
            assertEquals(service.hostState(), service.hostState(true));
        }
    }

    @Test void idleDecodeLetsSeatRequestsThroughAndRechecksTheFileBeforePublishing() throws Exception {
        String key = id();
        var decoding = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary == Boundary.BEFORE_IDLE_SUMMARY_DECODE && attempts.incrementAndGet() == 1) {
                decoding.countDown();
                await(proceed);
            }
        }); var pool = Executors.newFixedThreadPool(3)) {
            Files.write(file(key), new CampaignCodec().encode(new Document(key, snapshot())));
            var first = pool.submit(() -> service.hostWorkspace(true));
            try {
                await(decoding);
                var second = pool.submit(() -> service.hostWorkspace(true));
                // The security filter and the player endpoint need the service monitor, not the picker.
                assertEquals(0L, pool.submit(service::currentHostEpoch).get(5, TimeUnit.SECONDS));
                assertEquals("IDLE", pool.submit(service::status).get(5, TimeUnit.SECONDS).state());
                Files.writeString(file(key), "{}");
                proceed.countDown();
                var state = first.get(30, TimeUnit.SECONDS);
                assertFalse(state.host().savedCampaigns().getFirst().available());
                assertEquals(state.host(), second.get(30, TimeUnit.SECONDS).host());
                assertTrue(attempts.get() <= 2, "Each version needs at most one cold reader");
                assertThrows(StorageException.class, () -> service.open(key));
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test void aNewVersionAppearingDuringTheReadIsAlsoDecodedOutsideTheServiceLock() throws Exception {
        var attempts = new AtomicInteger();
        var monitor = new AtomicReference<CampaignStorageService>();
        var replacement = new CampaignCodec().encode(new Document(FILE,
                CampaignRuleFixtures.snapshot(id(), "New version")));
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary != Boundary.BEFORE_IDLE_SUMMARY_DECODE) return;
            assertFalse(Thread.holdsLock(monitor.get()));
            if (attempts.incrementAndGet() == 1) {
                try {
                    Files.write(file(FILE), replacement);
                    Files.setLastModifiedTime(file(FILE), FileTime.fromMillis(1234567890000L));
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
            }
        })) {
            monitor.set(service);
            Files.write(file(FILE), fileBytes());
            var row = service.hostWorkspace(true).host().savedCampaigns().getFirst();
            assertTrue(row.available());
            assertEquals("New version", row.name());
            assertEquals(2, attempts.get());
        }
    }

    @Test void aChangingFileDoesNotMonopolizeThePickerOrCacheAnUnverifiedLabel() throws Exception {
        var attempts = new AtomicInteger();
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary != Boundary.BEFORE_IDLE_SUMMARY_DECODE) return;
            int pass = attempts.incrementAndGet();
            if (pass <= 2) {
                try { Files.setLastModifiedTime(file(FILE), FileTime.fromMillis(1234567890000L + 5000L * pass)); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }
        })) {
            Files.write(file(FILE), fileBytes());
            assertFalse(service.hostWorkspace(true).host().savedCampaigns().getFirst().available());
            assertEquals(2, attempts.get());
            assertTrue(service.hostWorkspace(true).host().savedCampaigns().getFirst().available());
            assertEquals(3, attempts.get());
        }
    }

    @Test void closingDuringListReplayNeverPublishesOrReadsFilesFromAnotherService() throws Exception {
        var decoding = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary == Boundary.BEFORE_IDLE_SUMMARY_DECODE) {
                decoding.countDown();
                await(proceed);
            }
        }); var pool = Executors.newFixedThreadPool(2)) {
            Files.write(file(FILE), fileBytes());
            var first = pool.submit(() -> service.hostWorkspace(false));
            try {
                await(decoding);
                pool.submit(() -> { service.close(); return null; }).get(5, TimeUnit.SECONDS);
                try (var replacement = new CampaignStorageService(root())) {
                    proceed.countDown();
                    var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> first.get(30, TimeUnit.SECONDS));
                    assertEquals("SERVICE_CLOSED", assertInstanceOf(StorageException.class, failure.getCause()).code());
                    assertTrue(replacement.hostWorkspace(true).host().savedCampaigns().getFirst().available());
                }
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test void openingDuringAColdListReturnsOneCoherentActiveWorkspace() throws Exception {
        var decoding = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary == Boundary.BEFORE_IDLE_SUMMARY_DECODE) {
                decoding.countDown();
                await(proceed);
            }
        }); var pool = Executors.newFixedThreadPool(2)) {
            Files.write(file(FILE), fileBytes());
            var picker = pool.submit(() -> service.hostWorkspace(true));
            try {
                await(decoding);
                var accepted = pool.submit(() -> {
                    synchronized (service) {
                        service.open(FILE);
                        return service.hostWorkspace(true);
                    }
                }).get(30, TimeUnit.SECONDS);
                proceed.countDown();
                var current = picker.get(30, TimeUnit.SECONDS);
                assertEquals("ACTIVE", current.host().status().state());
                assertEquals(accepted.host(), current.host());
                assertEquals(FILE, current.host().sourceFileKey());
                assertEquals(accepted.campaign().epoch(), current.campaign().epoch());
                assertEquals(snapshot().history().size(), current.campaign().history().size());
                service.end(id(), current.campaign().epoch(), current.campaign().revision());
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test void concurrentColdPickersDecodeOneCopyAndDoNotRepublishDeletedFiles() throws Exception {
        var decoding = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        try (var service = new CampaignStorageService(root(), boundary -> {
            if (boundary == Boundary.BEFORE_IDLE_SUMMARY_DECODE) {
                attempts.incrementAndGet();
                decoding.countDown();
                await(proceed);
            }
        }); var pool = Executors.newFixedThreadPool(3)) {
            Files.write(file(FILE), fileBytes());
            var first = pool.submit(() -> service.hostWorkspace(false));
            try {
                await(decoding);
                var second = pool.submit(() -> service.hostWorkspace(true));
                pool.submit(() -> service.deleteSavedFile(FILE)).get(30, TimeUnit.SECONDS);
                proceed.countDown();
                assertTrue(first.get(30, TimeUnit.SECONDS).host().savedCampaigns().isEmpty());
                assertTrue(second.get(30, TimeUnit.SECONDS).host().savedCampaigns().isEmpty());
                assertEquals(1, attempts.get());
                Files.write(file(FILE), fileBytes());
                var again = pool.submit(() -> service.hostWorkspace(true));
                var same = pool.submit(() -> service.hostWorkspace(false));
                var restored = again.get(30, TimeUnit.SECONDS);
                assertTrue(restored.host().savedCampaigns().getFirst().available());
                assertEquals(restored, same.get(30, TimeUnit.SECONDS));
                assertEquals(2, attempts.get());
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test void listedHistoryCannotAuthorizeAReplacedSourceWithTheSameKeyAndTail() throws Exception {
        var codec = new CampaignCodec();
        var base = CampaignRuleFixtures.snapshot(id(), "Branch");
        var first = CampaignVerifiedPrefixTest.note(base, "first");
        var other = CampaignVerifiedPrefixTest.note(base, "other");
        try (var service = new CampaignStorageService(root())) {
            byte[] source = codec.encode(new Document(FILE, first));
            Files.write(file(FILE), source);
            assertTrue(service.hostWorkspace(true).host().savedCampaigns().getFirst().available());
            var stamp = Files.getLastModifiedTime(file(FILE));
            source[source.length - 5] ^= 1;
            Files.write(file(FILE), source);
            Files.setLastModifiedTime(file(FILE), stamp);
            assertThrows(StorageException.class, () -> service.open(FILE));
            assertEquals("IDLE", service.status().state());
            Files.write(file(FILE), codec.encode(new Document(FILE, other)));
            var opened = service.open(FILE);
            assertEquals(other, service.accessSnapshot().snapshot());
            assertNotEquals(first, service.accessSnapshot().snapshot());
            var updated = addCard(service, id(), opened.epoch(), 0, "Guard");
            assertEquals(2, updated.lastCommand().sequence());
            var saved = service.end(id(), opened.epoch(), updated.revision());
            var reopened = codec.decode(Files.readAllBytes(file(saved.fileKey()))).snapshot();
            assertEquals(other.history().getFirst(), reopened.history().getFirst());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "Timed out waiting for the list reader");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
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
