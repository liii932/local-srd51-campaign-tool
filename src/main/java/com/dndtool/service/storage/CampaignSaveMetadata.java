package com.dndtool.service.storage;

import com.dndtool.persistence.storage.CampaignRepository.SaveReceipt;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Local save labels. The complete file and the run receipt still own save acceptance. */
final class CampaignSaveMetadata {
    record Stamp(String runId, String fileKey, String digest, String savedAt) {
        boolean matches(String runId, SaveReceipt receipt) {
            return this.runId.equals(runId) && matchesFile(receipt.fileKey(), receipt.rawDigest());
        }
        boolean matchesFile(String fileKey, String digest) { return this.fileKey.equals(fileKey) && this.digest.equals(digest); }
    }
    record Latest(Stamp stamp, boolean accepted) { }

    private final Path directory, last;

    CampaignSaveMetadata(Path root) {
        directory = root.resolve("save-metadata");
        last = directory.resolve("last.json");
    }

    Latest latest() {
        JsonObject record = read(last);
        if (record == null) return null;
        try {
            CampaignJson.fields(record, "runId", "fileKey", "digest", "savedAt", "accepted");
            var accepted = record.get("accepted");
            if (!accepted.isJsonPrimitive() || !accepted.getAsJsonPrimitive().isBoolean()) return null;
            return new Latest(stamp(record), accepted.getAsBoolean());
        } catch (StorageException | DateTimeParseException invalid) { return null; }
    }

    Stamp lastAccepted() {
        Latest latest = latest();
        return latest != null && latest.accepted() ? latest.stamp() : null;
    }

    String savedAt(String fileKey, String digest) {
        return savedAt(fileKey, digest, this::lastAccepted);
    }

    String savedAt(String fileKey, String digest, Stamp lastAccepted) {
        return savedAt(fileKey, digest, () -> lastAccepted);
    }

    private String savedAt(String fileKey, String digest, java.util.function.Supplier<Stamp> fallback) {
        Stamp personal = readStamp(directory.resolve(fileKey + ".json"));
        if (personal != null && personal.matchesFile(fileKey, digest)) return personal.savedAt();
        Stamp last = fallback.get();
        return last != null && last.matchesFile(fileKey, digest) ? last.savedAt() : null;
    }

    private static Stamp readStamp(Path path) {
        JsonObject record = read(path);
        if (record == null) return null;
        try {
            CampaignJson.fields(record, "runId", "fileKey", "digest", "savedAt");
            return stamp(record);
        } catch (StorageException | DateTimeParseException invalid) { return null; }
    }

    // Called only after the exact archive has been durably unlinked. Labels cannot undo that result.
    void removeStamp(String fileKey, String digest) {
        Path path = directory.resolve(fileKey + ".json");
        Stamp stamp = readStamp(path);
        if (stamp == null || !stamp.matchesFile(fileKey, digest)) return;
        try {
            ManagedCampaignFiles.file(path, false);
            Files.delete(path);
            ManagedCampaignFiles.forceDirectory(directory);
        } catch (IOException ignored) { /* A retained label remains bound to the original bytes. */ }
    }

    void stageExplicit(String runId, SaveReceipt receipt) throws IOException {
        Latest existing = latest();
        if (existing == null || !existing.stamp().matches(runId, receipt))
            writeLatest(new Latest(newStamp(runId, receipt), false));
    }

    void acceptInitial(String runId, SaveReceipt receipt) throws IOException {
        writeStamp(newStamp(runId, receipt));
    }

    void acceptPending(String runId, List<SaveReceipt> receipts) throws IOException {
        Latest existing = latest();
        if (existing == null || existing.accepted()) return;
        if (receipts.stream().noneMatch(r -> r.accepted() && existing.stamp().matches(runId, r))) return;
        accept(existing);
    }

    void acceptExplicit(String runId, SaveReceipt receipt) throws IOException {
        Latest existing = latest();
        if (existing == null || !existing.stamp().matches(runId, receipt))
            throw new IOException("Exact pending save metadata is missing");
        accept(existing);
    }

    private void accept(Latest existing) throws IOException {
        writeStamp(existing.stamp());
        writeLatest(new Latest(existing.stamp(), true));
    }

    private void writeLatest(Latest latest) throws IOException {
        JsonObject record = record(latest.stamp());
        record.addProperty("accepted", latest.accepted());
        replace(last, record);
    }

    private void writeStamp(Stamp stamp) throws IOException {
        replace(directory.resolve(stamp.fileKey() + ".json"), record(stamp));
    }

    private static Stamp newStamp(String runId, SaveReceipt receipt) {
        return new Stamp(runId, receipt.fileKey(), receipt.rawDigest(), Instant.now().toString());
    }

    private static Stamp stamp(JsonObject record) {
        String digest = CampaignJson.string(record, "digest");
        if (!digest.matches("[0-9a-f]{64}")) throw CampaignJson.bad("Invalid save metadata digest");
        return new Stamp(CampaignJson.uuid(CampaignJson.string(record, "runId")),
                CampaignJson.uuid(CampaignJson.string(record, "fileKey")), digest,
                Instant.parse(CampaignJson.string(record, "savedAt")).toString());
    }

    private static JsonObject record(Stamp stamp) {
        JsonObject result = new JsonObject();
        result.addProperty("runId", stamp.runId());
        result.addProperty("fileKey", stamp.fileKey());
        result.addProperty("digest", stamp.digest());
        result.addProperty("savedAt", stamp.savedAt());
        return result;
    }

    private static JsonObject read(Path path) {
        try {
            // Imported files often have no local label. A miss never authorizes a read.
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
            ManagedCampaignFiles.privateDirectory(path.getParent());
            ManagedCampaignFiles.file(path, false);
            try (var input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(1025);
                return bytes.length <= 1024 ? CampaignJson.read(bytes) : null;
            }
        } catch (IOException | StorageException invalid) { return null; }
    }

    private void replace(Path target, JsonObject value) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            ManagedCampaignFiles.createDirectory(directory);
            ManagedCampaignFiles.forceDirectory(directory.getParent());
        }
        ManagedCampaignFiles.privateDirectory(directory);
        ManagedCampaignFiles.file(target, true);
        Path temporary = directory.resolve("." + UUID.randomUUID() + ".tmp");
        boolean owned = false;
        try {
            try (var channel = FileChannel.open(temporary,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    ManagedCampaignFiles.privateAttribute(temporary, false))) {
                owned = true;
                ByteBuffer bytes = ByteBuffer.wrap(CampaignJson.canonical(value));
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            ManagedCampaignFiles.forceDirectory(directory);
        } finally {
            if (owned) Files.deleteIfExists(temporary);
        }
    }
}
