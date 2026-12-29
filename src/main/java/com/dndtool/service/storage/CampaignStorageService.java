package com.dndtool.service.storage;

import com.dndtool.persistence.storage.*;
import com.dndtool.persistence.storage.CampaignRepository.*;
import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.ProductionSchema2Projection.StoredMember;
import com.dndtool.service.HistorySequence;
import com.dndtool.service.Schema2ChannelDivinityRules;
import com.dndtool.service.Schema2CharacterEquipmentRules;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatRules;
import com.dndtool.service.Schema2CombatState;
import com.google.gson.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static com.dndtool.service.storage.CampaignData.*;

/** One-process finite Host: one private SQLite authority, complete JSON checkpoints and explicit recovery. */
public final class CampaignStorageService implements AutoCloseable {
    /** Internal verified bridge. Never serialize this record into a player response. */
    public record AccessSnapshot(Snapshot snapshot, String runId, long epoch, long revision, JsonObject localControl) {
        public AccessSnapshot { localControl = localControl.deepCopy(); }
        @Override public JsonObject localControl() { return localControl.deepCopy(); }
    }
    @FunctionalInterface public interface CommandGuard { void validate(AccessSnapshot current); }
    public record Status(String state, long epoch, String runId, List<String> residualRunIds, List<String> saveFiles) { }
    public record HostState(Status status, List<SavedCampaign> savedCampaigns, String lastSavedFileKey,
                            boolean lastSavedFileAvailable, String sourceFileKey, Integer sourceEventTail,
                            String runSavedFileKey) { }
    public record HostWorkspace(HostState host, CampaignView campaign) { }
    private record Inspection(Status status, CampaignView campaign) { }
    public record EventView(long sequence, String operationId, String kind, String subjectId) { }
    public record CommandResult(String requestId, boolean replayed, long acceptedRevision, long sequence,
                                String subjectId) { }
    public record CampaignView(String campaignId, String name, long revision, long epoch,
                               List<EventView> history, CommandResult lastCommand, JsonObject domain) { }
    public record SaveResult(String fileKey, long revision, String sha256) { }
    public record ImportResult(String fileKey, String name, long eventTail, String sha256) { }
    public record SaveProgress(String spaceName, String spaceKind, String sceneMode, long clockSecond) { }
    public record SavedCampaign(String fileKey, String name, long eventTail, boolean available,
                                String savedAt, SaveProgress progress) { }
    private record SummaryFile(String key, Path path, BasicFileAttributes attributes, String campaign, long tail) {
        static SummaryFile pending(String key, Path path, BasicFileAttributes attributes) {
            // Canonical files put the campaign header before domains. A missing or untrusted
            // hint can only change inspection order. Full decoding still decides availability.
            try (var input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                var header = CampaignJson.peekObject(input.readNBytes(1024), "campaign");
                return new SummaryFile(key, path, attributes, CampaignJson.uuid(CampaignJson.string(header, "campaignKey")),
                        CampaignJson.integer(header, "eventTail"));
            } catch (IOException | IllegalArgumentException | IllegalStateException | StorageException unavailable) {
                return new SummaryFile(key, path, attributes, "", Long.MAX_VALUE);
            }
        }
    }
    private record SaveEntry(Object fileId, FileTime modified, long size, String digest, SavedCampaign summary) {
        SaveEntry(BasicFileAttributes attrs, String digest, SavedCampaign summary) {
            this(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size(), digest, summary);
        }
        boolean matches(BasicFileAttributes attrs) {
            return Objects.equals(fileId, attrs.fileKey()) && size == attrs.size() && modified.equals(attrs.lastModifiedTime());
        }
    }
    public enum Boundary { AFTER_PREPARATION_DIRECTORY, AFTER_PREPARATION_LOCK, AFTER_INPUT_STAGING_CREATE, DURING_INPUT_WRITE, AFTER_INPUT_LINK, AFTER_INPUT_WRITE,
                           AFTER_ALLOCATION_STAGING_CREATE, DURING_ALLOCATION_WRITE, AFTER_ALLOCATION_LINK, AFTER_ALLOCATION_WRITE, AFTER_PREPARATION_PUBLISH, AFTER_DATABASE_PREPARATION, AFTER_DDL, AFTER_INIT_COMMIT, AFTER_CHARACTER_UPDATE, AFTER_BUSINESS_COMMIT,
                           AFTER_P0, AFTER_TEMP, AFTER_P2, BEFORE_P3_COMMIT, AFTER_P3_COMMIT,
                           AFTER_IMPORT_TEMP, AFTER_IMPORT_PUBLISH, AFTER_DISCARD_ISOLATION, BEFORE_IDLE_SUMMARY_DECODE }
    @FunctionalInterface public interface FaultInjector { void at(Boundary boundary); }
    public static final class InvalidRootException extends IOException {
        InvalidRootException(String message) { super(message); }
    }
    private static final FaultInjector NO_FAULTS = boundary -> { };
    private static final Gson VIEW_JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final Set<String> RUN_FILES = Set.of("run.db", "run.db-journal", "run.lock", "allocation.json", "input.json", "initialized.json", "database-started.json", "cleanup.json");
    private static final Set<String> DISCARD_FILES = Set.of("run.db", "run.db-journal", "run.lock", "allocation.json", "input.json", "initialized.json", "database-started.json", "cleanup.json", "discard.json");
    private static final Set<Path> JVM_ROOT_OWNERS = ConcurrentHashMap.newKeySet();
    private record OwnedLock(FileChannel channel, FileLock lock) { }
    private static final class VerifiedState {
        final Snapshot snapshot;
        final long revision;
        final CampaignDomainRepository.Projection projection;
        final CampaignHistoryView.Pages pages;
        private JsonObject workspace;

        VerifiedState(Snapshot snapshot, long revision, CampaignDomainRepository.Projection projection) {
            this.snapshot = snapshot;
            this.revision = revision;
            this.projection = projection;
            pages = new CampaignHistoryView.Pages(snapshot.domains());
        }

        JsonObject workspace(CommandResult command, CampaignHistoryView.Feedback feedback) {
            // An old receipt can pin an extra root outside the ordinary feedback window.
            if (command != null && command.replayed()) return domainView(snapshot.domains(), command.sequence(), feedback);
            if (workspace == null) workspace = domainView(snapshot.domains(), 0, feedback);
            return workspace.deepCopy();
        }
    }
    private record VerifiedRun(Control control, List<SaveReceipt> saves) { }
    private record DomainCommit(CampaignView view, VerifiedState verified) { }
    private record SavePreparation(SaveReceipt receipt, Snapshot source, byte[] bytes) { }
    private final Path root, runs, saves;
    private final FileChannel instanceChannel;
    private final FileLock instanceLock;
    private final CampaignRepository repository = new CampaignRepository();
    private final CampaignCodec codec = new CampaignCodec();
    private final StorageSchemaCatalog catalog;
    private final FaultInjector faults;
    private final java.util.function.IntUnaryOperator dice;
    private final LocalRuleLibrary ruleLibrary;
    private final CampaignSaveMetadata saveMetadata;
    private final Map<String, SaveEntry> saveSummaries = new HashMap<>();
    private final Object idlePicker = new Object();
    private record ListedHistory(String fileKey, CampaignDomainData.State state, CampaignDomainCommands commands) { }
    private ListedHistory listed;
    private Active active;
    private boolean closed;

    private static final class Active implements AutoCloseable {
        CampaignDomainCommands commands = new CampaignDomainCommands();
        final CampaignHistoryView.Feedback feedback = new CampaignHistoryView.Feedback();
        final String runId; final Path directory, database; final FileChannel lockChannel; final FileLock lock;
        StoragePlan plan; String blocked; String sourceFileKey; Snapshot initialInput; VerifiedState verified;
        Active(String id, Path directory, FileChannel channel, FileLock lock, StoragePlan plan) {
            runId = id; this.directory = directory; database = directory.resolve("run.db"); lockChannel = channel; this.lock = lock; this.plan = plan;
        }
        public void close() throws IOException { try { lock.release(); } finally { lockChannel.close(); } }
    }

    public CampaignStorageService(Path root) throws IOException { this(root, NO_FAULTS); }
    public CampaignStorageService(Path root, FaultInjector faults) throws IOException {
        this(root, faults, sides -> new SecureRandom().nextInt(sides) + 1);
    }
    CampaignStorageService(Path root, FaultInjector faults, java.util.function.IntUnaryOperator dice) throws IOException {
        if (root == null || !root.isAbsolute()) throw new InvalidRootException("Managed storage root must be absolute");
        if (ManagedCampaignFiles.windows() && root.getRoot().toString().startsWith("\\\\"))
            throw new InvalidRootException("Managed storage requires a local Windows drive; UNC roots are unsupported");
        for (Path ancestor = root.normalize(); ancestor != null; ancestor = ancestor.getParent()) {
            if (Files.exists(ancestor.resolve(".git"), LinkOption.NOFOLLOW_LINKS) || Files.exists(ancestor.resolve("WEB-INF"), LinkOption.NOFOLLOW_LINKS)) throw new InvalidRootException("Managed storage must be outside Git and deployed application trees: " + ancestor);
        }
        this.root = root.toAbsolutePath().normalize(); this.faults = Objects.requireNonNull(faults); this.dice = Objects.requireNonNull(dice);
        this.ruleLibrary = new LocalRuleLibrary(this.root);
        ensureDirectory(this.root); ManagedCampaignFiles.privateDirectory(this.root); runs = this.root.resolve("runs"); saves = this.root.resolve("saves");
        ensureDirectory(runs); ensureDirectory(saves);
        for (Path privateDirectory : List.of(this.root, runs, saves)) ManagedCampaignFiles.privateDirectory(privateDirectory);
        OwnedLock ownership = acquireRootLock(this.root);
        instanceChannel = ownership.channel(); instanceLock = ownership.lock();
        try { catalog = StorageSchemaCatalog.bundled(); saveMetadata = new CampaignSaveMetadata(this.root); }
        catch (RuntimeException | Error e) {
            try { releaseRootLock(this.root, ownership); } catch (IOException | RuntimeException | Error release) { e.addSuppressed(release); }
            throw e;
        }
    }

    public synchronized LocalRuleLibrary ruleLibrary() { ensureOpen(); return ruleLibrary; }
    public HostState hostState() { return hostState(false); }

    /** The active workspace needs the latest save and all short-key collisions, not the idle picker. */
    public synchronized HostState hostState(boolean activeSavesOnly) {
        return hostState(status(), activeSavesOnly);
    }

    /** A POST already owns the service monitor. It must never wait for an idle reader. */
    public HostWorkspace hostWorkspace(boolean activeSavesOnly) {
        boolean serialized = Thread.holdsLock(this);
        synchronized (this) {
            if (serialized || active != null) return workspace(inspect(true), activeSavesOnly);
        }
        // Queue only idle GETs. The epoch and seats remain readable during portable replay.
        synchronized (idlePicker) {
            var reader = new PickerReader();
            for (int pass = 0; ; pass++) {
                List<SummaryFile> missing;
                synchronized (this) {
                    Inspection read = inspect(true);
                    if (!"IDLE".equals(read.status().state())) return workspace(read, activeSavesOnly);
                    // Recheck visibility and identity on every return from detached work. Retry
                    // replacements once. Unstable files remain uncached for the next refresh.
                    var scan = scanSummaries(read.status().saveFiles());
                    missing = scan.pending().stream().filter(file -> reader.match(file) == null).toList();
                    if (missing.isEmpty() || pass == 2) {
                        var stamp = saveMetadata.lastAccepted();
                        var summaries = summaries(scan, reader, stamp);
                        return new HostWorkspace(hostState(read.status(), stamp, summaries), null);
                    }
                }
                for (var file : missing) reader.entries.put(file.key(), saveSummary(file, reader));
            }
        }
    }

    private HostWorkspace workspace(Inspection read, boolean activeSavesOnly) {
        return new HostWorkspace(hostState(read.status(), activeSavesOnly), read.campaign());
    }

    private HostState hostState(Status status, boolean activeSavesOnly) {
        var stamp = saveMetadata.lastAccepted();
        List<String> visible = status.saveFiles();
        if (activeSavesOnly && "ACTIVE".equals(status.state()))
            visible = stamp != null && visible.contains(stamp.fileKey()) ? List.of(stamp.fileKey()) : List.of();
        return hostState(status, stamp, summaries(scanSummaries(visible), null, stamp));
    }

    private HostState hostState(Status status, CampaignSaveMetadata.Stamp stamp, List<SavedCampaign> summaries) {
        saveSummaries.keySet().retainAll(new HashSet<>(status.saveFiles()));
        if (listed != null && !saveSummaries.containsKey(listed.fileKey())) listed = null;
        String lastKey = stamp == null ? null : stamp.fileKey();
        SaveEntry lastEntry = saveSummaries.get(lastKey);
        boolean available = stamp != null && lastEntry != null && stamp.digest().equals(lastEntry.digest());
        String source = active == null ? null : active.sourceFileKey;
        Integer sourceEventTail = source == null ? null : active.initialInput.history().size();
        String runSaved = active != null && stamp != null && active.runId.equals(stamp.runId()) ? lastKey : null;
        return new HostState(status, summaries, lastKey, available, source, sourceEventTail, runSaved);
    }
    public synchronized List<SavedCampaign> savedCampaigns() {
        var visible = status().saveFiles();
        saveSummaries.keySet().retainAll(new HashSet<>(visible));
        var scan = scanSummaries(visible);
        return summaries(scan, null, scan.pending().isEmpty() ? null : saveMetadata.lastAccepted());
    }

    private record SummaryScan(List<SavedCampaign> rows, List<SummaryFile> pending) { }

    private SummaryScan scanSummaries(List<String> visible) {
        List<SummaryFile> pending = new ArrayList<>();
        List<SavedCampaign> rows = new ArrayList<>(visible.size());
        for (String key : visible) {
            try {
                Path path = checkedSavePath(key);
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                SaveEntry cached = saveSummaries.get(key);
                if (cached != null && cached.matches(attrs)) rows.add(cached.summary());
                else pending.add(SummaryFile.pending(key, path, attrs));
            } catch (IOException | StorageException unreadable) {
                saveSummaries.remove(key);
                rows.add(unavailableSummary(key));
            }
        }
        // A freshly sealed volume can be smaller than the preceding hot tail.
        pending.sort(Comparator.comparing(SummaryFile::campaign).thenComparingLong(SummaryFile::tail));
        return new SummaryScan(rows, pending);
    }

    private List<SavedCampaign> summaries(SummaryScan scan, PickerReader reader, CampaignSaveMetadata.Stamp last) {
        var rows = scan.rows();
        for (var file : scan.pending()) {
            var entry = reader == null ? saveSummary(file, null) : reader.match(file);
            if (listed != null && listed.fileKey().equals(file.key())) listed = null;
            if (entry == null) {
                saveSummaries.remove(file.key());
                rows.add(unavailableSummary(file.key()));
                continue;
            }
            if (entry.summary().available()) {
                var row = entry.summary();
                var time = saveMetadata.savedAt(file.key(), entry.digest(), last);
                var labeled = new SavedCampaign(row.fileKey(), row.name(), row.eventTail(), true, time, row.progress());
                entry = new SaveEntry(file.attributes(), entry.digest(), labeled);
                if (reader != null && reader.last != null && reader.last.fileKey().equals(file.key()))
                    listed = reader.last;
            }
            saveSummaries.put(file.key(), entry);
            rows.add(entry.summary());
        }
        return rows.stream()
                .sorted(Comparator.comparing(SavedCampaign::available).reversed()
                        .thenComparing(s -> s.savedAt() == null ? null : Instant.parse(s.savedAt()),
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(SavedCampaign::name).thenComparing(SavedCampaign::fileKey)).toList();
    }

    /** One isolated engine per cold scan. Its checked histories are keyed by object identity.
     * Keep at most the last successful verification, never a failed or in-flight replay. */
    private static final class PickerReader {
        private final CampaignCodec codec = new CampaignCodec();
        private final Map<String, SaveEntry> entries = new HashMap<>();
        private CampaignDomainCommands commands;
        private ListedHistory last;

        SaveEntry match(SummaryFile file) {
            var entry = entries.get(file.key());
            return entry != null && entry.matches(file.attributes()) ? entry : null;
        }

        Document decode(byte[] bytes, String key) {
            // Never carry a failed replay's indexes into another verification.
            if (last == null) commands = new CampaignDomainCommands();
            last = null;
            var document = codec.decode(bytes, null, commands);
            if (document.fileKey().equals(key)) last = new ListedHistory(key, document.snapshot().domains(), commands);
            return document;
        }
    }

    // The service owns file access. Only immutable bytes and a private codec leave the monitor.
    private SaveEntry saveSummary(SummaryFile file, PickerReader reader) {
        byte[] bytes;
        synchronized (this) {
            ensureOpen();
            if (reader != null && active != null) return null;
            try {
                bytes = readBounded(file.path());
            } catch (StorageException invalid) {
                return new SaveEntry(file.attributes(), null, unavailableSummary(file.key()));
            } catch (IOException unreadable) {
                return null;
            }
        }
        if (reader != null) faults.at(Boundary.BEFORE_IDLE_SUMMARY_DECODE);
        try {
            Document document = reader == null ? codec.decode(bytes) : reader.decode(bytes, file.key());
            if (!file.key().equals(document.fileKey())) throw CampaignJson.bad("Saved campaign file identity differs");
            return new SaveEntry(file.attributes(), CampaignJson.sha256(bytes), availableSummary(document, null));
        } catch (StorageException invalid) {
            return new SaveEntry(file.attributes(), null, unavailableSummary(file.key()));
        }
    }

    private void cacheSummary(BasicFileAttributes attrs, Document document, String digest) {
        String savedAt = saveMetadata.savedAt(document.fileKey(), digest);
        saveSummaries.put(document.fileKey(), new SaveEntry(attrs, digest, availableSummary(document, savedAt)));
    }

    private static SavedCampaign unavailableSummary(String key) {
        return new SavedCampaign(key, "", 0, false, null, null);
    }

    private static SavedCampaign availableSummary(Document document, String savedAt) {
        Snapshot snapshot = document.snapshot();
        var domain = snapshot.domains();
        var focus = domain.space().focus().space();
        SaveProgress progress = null;
        if (focus != null) {
            long second = domain.space().clock(focus).second();
            if (focus.kind().equals("SCENE")) {
                var scene = domain.space().scene(focus.id());
                progress = new SaveProgress(scene.name(), focus.kind(), scene.mode(), second);
            } else {
                var world = domain.nodes().stream().filter(n -> n.id().equals(focus.id())).findFirst().orElseThrow();
                progress = new SaveProgress(world.name(), focus.kind(), null, second);
            }
        }
        return new SavedCampaign(document.fileKey(), snapshot.name(), snapshot.history().size(), true, savedAt, progress);
    }
    /** Session checks read the current control row without enumerating runs, receipts or files. */
    public synchronized long currentHostEpoch() {
        ensureOpen();
        if (active == null) return 0;
        try (Connection c = connect(active.database)) {
            return repository.control(c).epoch();
        } catch (SQLException e) {
            active.blocked = "INTEGRITY";
            throw database(e);
        } catch (RuntimeException e) {
            active.blocked = "INTEGRITY";
            throw e;
        }
    }

    public synchronized Status status() { return inspect(false).status(); }

    private Inspection inspect(boolean includeCampaign) {
        ensureOpen();
        try {
            List<String> residual = residualRuns();
            if (active == null) {
                Status status = residual.isEmpty() ? new Status("IDLE", 0, "", residual, saveFiles(List.of()))
                        : new Status("RESIDUAL", 0, "", residual, List.of());
                return new Inspection(status, null);
            }
            long epoch = 0;
            String state = active.blocked == null ? "ACTIVE" : "BLOCKED";
            List<SaveReceipt> receipts;
            CampaignView campaign = null;
            boolean verifying = false;
            try (Connection c = connect(active.database)) {
                c.setAutoCommit(false);
                Control control = repository.control(c);
                epoch = control.epoch();
                if (control.sealed()) state = "SEALED";
                if (includeCampaign && "ACTIVE".equals(state)) {
                    verifying = true;
                    verifyControl(c, control);
                    receipts = verifiedRead(c, control).saves();
                    campaign = view(active.verified, control, null);
                } else receipts = repository.saves(c);
            } catch (SQLException | RuntimeException e) {
                active.blocked = "INTEGRITY";
                if (verifying) throw e; // Keep a failed campaign verification visible to the requesting DM.
                return new Inspection(new Status("BLOCKED", epoch, active.runId, residual, List.of()), null);
            }
            return new Inspection(new Status(state, epoch, active.runId, residual, saveFiles(receipts)), campaign);
        } catch (SQLException e) { throw database(e); }
        catch (IOException e) { throw io("Cannot inspect managed storage", e); }
    }

    public synchronized CampaignView current() {
        ensureActive(false);
        try (Connection c = connect(active.database)) { c.setAutoCommit(false); return view(c); }
        catch (SQLException e) { active.blocked = "INTEGRITY"; throw database(e); }
        catch (RuntimeException e) { active.blocked = "INTEGRITY"; throw e; }
    }

    /** The exclusive cursor is only meaningful for this exact verified revision, including reopened files. */
    public synchronized JsonObject historyPage(String runId, long epoch, long revision, long before, boolean notes) {
        var access = accessSnapshot();
        if (!access.runId().equals(runId)) throw new StorageException("STALE_RUN", "History belongs to another run");
        if (access.epoch() != epoch) throw new StorageException("STALE_EPOCH", "History epoch changed");
        if (access.revision() != revision) throw new StorageException("STALE_REVISION", "History changed");
        var page = active.verified.pages.read(before, notes);
        page.add("capacity", VIEW_JSON.toJsonTree(codec.capacity(access.snapshot())));
        page.addProperty("runId", runId);
        page.addProperty("epoch", Long.toString(epoch));
        page.addProperty("revision", revision);
        return page;
    }

    public synchronized CampaignView create(String name) {
        ensureIdle();
        return createWithRules(CampaignJson.name(name), BundledCampaignRules.projection());
    }

    public synchronized CampaignView create(String name, List<StoredMember> members) {
        ensureIdle();
        return createWithRules(CampaignJson.name(name), prepareRules(members).projection());
    }

    private CampaignView createWithRules(String name, ProductionSchema2Projection rules) {
        return initialize(new Snapshot(newId(), name, CampaignDomainData.State.initial(rules)));
    }

    public synchronized CampaignView loadBundledPack(String packKey) {
        ensureIdle();
        return initialize(CampaignPack.instantiate(CampaignPack.bundled(packKey)));
    }

    public synchronized CampaignView loadPack(byte[] bytes) {
        ensureIdle();
        return initialize(CampaignPack.instantiate(bytes));
    }

    public synchronized CampaignRuleContext.Metadata previewRules(List<StoredMember> members) {
        ensureOpen();
        var context = prepareRules(members);
        codec.validateFileBudget(new Snapshot("10000000-0000-4000-8000-000000000002", "Rule preview",
                CampaignDomainData.State.initial(context.projection())));
        return context.metadata();
    }

    private CampaignRuleContext prepareRules(List<StoredMember> members) {
        // The library closes its read guard before any private run allocation or transaction.
        var originalArtifacts = ruleLibrary.readAccepted(members);
        var projection = ProductionSchema2Projection.compose(originalArtifacts);
        CampaignRuleContext context;
        try { context = CampaignRuleSupport.validate(projection); }
        catch (IllegalArgumentException unsupported) {
            throw new LocalRuleLibraryException("RULE_COMPOSITION_UNSUPPORTED", unsupported.getMessage(),
                    new LocalRuleLibraryException.Issue("SUPPORT", null, null, null, null), unsupported);
        }
        return context;
    }

    public synchronized CampaignView open(String fileKey) {
        ensureIdle(); CampaignJson.uuid(fileKey);
        try {
            byte[] bytes = readBounded(checkedSavePath(fileKey));
            Document input = codec.decode(bytes);
            if (!input.fileKey().equals(fileKey)) throw new StorageException("INVALID_FILE", "Filename and portable file identity differ");
            var frozen = input.snapshot().domains().material();
            var members = frozen.binding().members();
            var projection = BundledCampaignRules.standardProjectionFor(members)
                    .orElseGet(() -> prepareRules(members).projection());
            if (!frozen.equals(CampaignDomainData.Material.of(projection)))
                throw new StorageException("RULE_COMPOSITION_MISMATCH", "The original packages differ from the complete frozen campaign material");
            var checked = listed;
            var opened = initialize(input.snapshot(), fileKey, bytes);
            // Opening always rereads the file and independently checks the SQLite projection.
            // Transfer ownership only for the identical verified state, never by key or digest.
            if (checked != null && checked.state() == input.snapshot().domains()
                    && checked.state() == active.verified.snapshot.domains()) active.commands = checked.commands();
            return opened;
        } catch (IOException e) { throw io("Cannot read the selected campaign file", e); }
    }

    /** Imports an independently verified portable file without allocating or activating a run. */
    public synchronized ImportResult importFile(byte[] supplied) {
        ensureIdle();
        if (supplied == null || supplied.length == 0 || supplied.length > CampaignJson.MAX_BYTES) throw CampaignJson.bad("Campaign file size is outside the supported budget");
        byte[] bytes = supplied.clone();
        Document document = codec.decode(bytes); // Complete validation precedes the first filesystem write.
        Path target = saves.resolve(document.fileKey() + ".json"), temporary = saves.resolve(document.fileKey() + ".tmp");
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (matchesImportedCandidate(target, bytes)) removeVerifiedImportStaging(temporary, bytes);
                // Cleanup acknowledges an existing artifact; it never claims a second import succeeded.
                throw new StorageException("FILE_CONFLICT", "A saved file already owns this portable file identity");
            }
            if (!Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) writeNewForced(temporary, bytes);
            verifyImportedCandidate(temporary, bytes); faults.at(Boundary.AFTER_IMPORT_TEMP);
            try { Files.createLink(target, temporary); }
            catch (FileAlreadyExistsException e) { throw new StorageException("FILE_CONFLICT", "A saved file already owns this portable file identity", e); }
            forceDirectory(saves);
            verifyImportedCandidate(target, bytes); faults.at(Boundary.AFTER_IMPORT_PUBLISH);
            // Only the exact, independently verified staging file belongs to this import.
            verifyImportedCandidate(temporary, bytes); Files.delete(temporary); forceDirectory(saves);
            return new ImportResult(document.fileKey(), document.snapshot().name(), document.snapshot().history().size(), CampaignJson.sha256(bytes));
        } catch (IOException e) { throw io("Import did not complete; any published file or exact staging material was retained", e); }
    }

    private static void verifyImportedCandidate(Path path, byte[] bytes) throws IOException {
        if (!Arrays.equals(bytes, readBounded(path))) throw new StorageException("FILE_CONFLICT", "Existing import staging bytes belong to another file");
    }

    // These comparisons use the exact bytes already decoded and validated in this operation.
    private static boolean matchesImportedCandidate(Path path, byte[] bytes) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false;
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.size() != bytes.length) return false;
        return Arrays.equals(bytes, readBounded(path));
    }

    private void removeVerifiedImportStaging(Path temporary, byte[] bytes) throws IOException {
        if (matchesImportedCandidate(temporary, bytes)) { Files.delete(temporary); forceDirectory(saves); }
    }

    /** Removes one managed save only after all local run references have been resolved. */
    public synchronized void deleteSavedFile(String fileKey) {
        ensureIdle(); CampaignJson.uuid(fileKey);
        try {
            Path file = checkedSavePath(fileKey);
            byte[] bytes = readBounded(file); Document document = codec.decode(bytes);
            if (!document.fileKey().equals(fileKey)) throw new StorageException("INVALID_FILE", "Filename differs from the portable file identity");
            // Remove the verified staging name first: interruption must retain the complete artifact.
            removeVerifiedImportStaging(saves.resolve(fileKey + ".tmp"), bytes);
            Files.delete(file);
            saveSummaries.remove(fileKey);
            if (listed != null && listed.fileKey().equals(fileKey)) listed = null;
            forceDirectory(saves);
            saveMetadata.removeStamp(fileKey, CampaignJson.sha256(bytes));
        } catch (IOException e) { throw io("Cannot delete the exact saved file", e); }
    }

    /** Explicitly abandons only an identified, inactive local run; saved artifacts are retained. */
    public synchronized void discardResidual(String runId) {
        ensureOpen(); CampaignJson.uuid(runId);
        if (active != null && (!active.runId.equals(runId) || active.blocked == null)) throw new StorageException("RUN_EXISTS", "A healthy or different active run cannot be abandoned as a residual");
        Path original = runs.resolve(runId), isolated = runs.resolve(".discard-" + runId);
        Active locked = null;
        try {
            Preparation preparation = findPreparation(runId);
            if (preparation != null) { discardPreparation(preparation); return; }
            boolean originalExists = Files.exists(original, LinkOption.NOFOLLOW_LINKS), isolatedExists = Files.exists(isolated, LinkOption.NOFOLLOW_LINKS);
            if (originalExists && isolatedExists) throw new StorageException("CLEANUP_BLOCKED", "Both original and discard directories exist; neither was changed");
            if (!originalExists && !isolatedExists) throw new StorageException("RUN_NOT_FOUND", "The exact residual run does not exist");
            Path directory = originalExists ? original : isolated;
            verifyDiscardFiles(directory);
            if (originalExists) discardAuthorization(runId, directory); // Establish ownership before creating a missing lock.
            // An empty isolated tombstone is the final interrupted unlink, never a new allocation.
            if (isolatedExists && isEmptyDirectory(directory)) { Files.delete(directory); forceDirectory(runs); return; }
            if (active != null) { locked = active; active = null; }
            else locked = lockRun(runId, directory, null);
            verifyDiscardFiles(directory);
            Path markerPath = directory.resolve("discard.json");
            JsonObject marker;
            if (originalExists) {
                marker = discardAuthorization(runId, directory);
                if (Files.exists(markerPath, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Arrays.equals(readBounded(markerPath), CampaignJson.canonical(marker))) throw new StorageException("STORAGE_INTEGRITY", "Discard marker differs from the exact allocation");
                } else { writeNewForced(markerPath, CampaignJson.canonical(marker)); forceDirectory(directory); }
                locked.close(); locked = null;
                ManagedCampaignFiles.moveDirectory(directory, isolated); forceDirectory(runs); directory = isolated;
                locked = lockRun(runId, directory, null);
                faults.at(Boundary.AFTER_DISCARD_ISOLATION);
            } else {
                marker = CampaignJson.read(readBounded(markerPath));
                validateDiscardMarker(runId, marker);
                verifyDiscardProgress(runId, directory, marker);
            }
            verifyDiscardFiles(directory); // Inspect every entry before removing any run material.
            for (String name : List.of("run.db-journal", "run.db", "initialized.json", "database-started.json", "cleanup.json", "input.json", "allocation.json")) {
                Path file = directory.resolve(name);
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) { rejectUnsafeFile(file, false); Files.delete(file); }
            }
            forceDirectory(directory); locked.close(); locked = null;
            Files.deleteIfExists(directory.resolve("run.lock"));
            Files.delete(directory.resolve("discard.json")); forceDirectory(directory);
            Files.delete(directory); forceDirectory(runs);
        } catch (IOException e) { throw new StorageException("CLEANUP_BLOCKED", "Exact residual abandonment remains pending; unrecognized material was retained", e); }
        finally {
            if (locked != null) try { locked.close(); }
            catch (IOException e) { throw io("Cannot release the residual discard lock", e); }
        }
    }

    private JsonObject discardAuthorization(String runId, Path directory) throws IOException {
        byte[] allocationBytes = readBounded(directory.resolve("allocation.json"));
        JsonObject allocation = CampaignJson.read(allocationBytes);
        String source = allocationSource(allocation);
        if (!CampaignJson.string(allocation, "runId").equals(runId) || !CampaignJson.string(allocation, "applicationModel").equals(CampaignCodec.APPLICATION_MODEL)
                || !CampaignJson.string(allocation, "storageModel").equals(CampaignCodec.STORAGE_MODEL)) throw new StorageException("UNSUPPORTED_RUN", "Residual allocation does not belong to this application and run");
        byte[] input = readBounded(directory.resolve("input.json"));
        if (!CampaignJson.sha256(input).equals(CampaignJson.string(allocation, "inputDigest"))) throw new StorageException("STORAGE_INTEGRITY", "Residual input differs from its allocation");
        if (!codec.decode(input).fileKey().equals(source == null ? runId : source)) throw new StorageException("STORAGE_INTEGRITY", "Residual input identity differs");
        StoragePlan plan = catalog.plan(Set.of("runtime"));
        JsonArray modules = new JsonArray(); plan.moduleIds().forEach(modules::add);
        if (!plan.digest().equals(CampaignJson.string(allocation, "planDigest")) || !modules.equals(CampaignJson.array(allocation, "modules"))) throw new StorageException("STORAGE_INTEGRITY", "Residual allocation plan differs");
        JsonObject marker = new JsonObject(); marker.addProperty("runId", runId); marker.addProperty("applicationModel", CampaignCodec.APPLICATION_MODEL);
        marker.addProperty("storageModel", CampaignCodec.STORAGE_MODEL); marker.addProperty("planDigest", plan.digest());
        marker.addProperty("allocationDigest", CampaignJson.sha256(allocationBytes)); marker.addProperty("inputDigest", CampaignJson.sha256(input));
        return marker;
    }

    private static void validateDiscardMarker(String runId, JsonObject marker) {
        CampaignJson.fields(marker, "runId", "applicationModel", "storageModel", "planDigest", "allocationDigest", "inputDigest");
        if (!CampaignJson.string(marker, "runId").equals(runId) || !CampaignJson.string(marker, "applicationModel").equals(CampaignCodec.APPLICATION_MODEL)
                || !CampaignJson.string(marker, "storageModel").equals(CampaignCodec.STORAGE_MODEL)) throw new StorageException("UNSUPPORTED_RUN", "Discard marker does not belong to this application and run");
        for (String field : List.of("planDigest", "allocationDigest", "inputDigest")) if (!CampaignJson.string(marker, field).matches("[0-9a-f]{64}")) throw new StorageException("STORAGE_INTEGRITY", "Malformed discard binding");
    }

    private void verifyDiscardProgress(String runId, Path directory, JsonObject marker) throws IOException {
        boolean allocated = Files.exists(directory.resolve("allocation.json"), LinkOption.NOFOLLOW_LINKS);
        boolean input = Files.exists(directory.resolve("input.json"), LinkOption.NOFOLLOW_LINKS);
        if (allocated && input) {
            if (!Arrays.equals(CampaignJson.canonical(discardAuthorization(runId, directory)), CampaignJson.canonical(marker))) throw new StorageException("STORAGE_INTEGRITY", "Discard authorization differs from the surviving preparation");
            return;
        }
        // The deletion order removes runtime material before input, and allocation last.
        // A marker on its own cannot authorize removal of an unrelated live database.
        for (String file : List.of("run.db-journal", "run.db", "initialized.json", "database-started.json", "cleanup.json"))
            if (Files.exists(directory.resolve(file), LinkOption.NOFOLLOW_LINKS)) throw new StorageException("STORAGE_INTEGRITY", "Discard progress does not match the authorized deletion order");
        if (input) throw new StorageException("STORAGE_INTEGRITY", "Discard allocation disappeared before its input");
        if (allocated) {
            byte[] bytes = readBounded(directory.resolve("allocation.json"));
            JsonObject allocation = CampaignJson.read(bytes);
            allocationSource(allocation);
            for (String field : List.of("runId", "applicationModel", "storageModel", "planDigest", "inputDigest"))
                if (!CampaignJson.string(allocation, field).equals(CampaignJson.string(marker, field))) throw new StorageException("STORAGE_INTEGRITY", "Discard allocation identity differs");
            if (!CampaignJson.sha256(bytes).equals(CampaignJson.string(marker, "allocationDigest"))) throw new StorageException("STORAGE_INTEGRITY", "Discard allocation digest differs");
        }
    }

    private static void verifyDiscardFiles(Path directory) throws IOException {
        rejectUnsafeDirectory(directory);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                if (!DISCARD_FILES.contains(file.getFileName().toString())) throw new StorageException("CLEANUP_BLOCKED", "Unknown content prevents exact residual abandonment");
                rejectUnsafeFile(file, false);
            }
        }
    }

    private static boolean isEmptyDirectory(Path directory) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) { return !stream.iterator().hasNext(); }
    }

    private static final Set<String> PREPARATION_FILES = Set.of("run.lock", "input.part", "input.json", "allocation.part", "allocation.json");
    private record Preparation(String runId, String inputDigest, String planDigest, int inputLength, Path directory) { }
    private record PreparedInput(byte[] bytes, Snapshot snapshot, String sourceFileKey) { }

    private static Preparation preparation(Path path) {
        String[] pieces = path.getFileName().toString().substring(".prepare-".length()).split("_", -1);
        if (pieces.length != 4 || !pieces[1].matches("[0-9a-f]{64}") || !pieces[2].matches("[0-9a-f]{64}") || !pieces[3].matches("[1-9][0-9]{0,7}"))
            throw new StorageException("STORAGE_INTEGRITY", "Unknown preparation directory identity");
        int length = Integer.parseInt(pieces[3]);
        if (length > CampaignJson.MAX_BYTES) throw new StorageException("STORAGE_INTEGRITY", "Preparation length exceeds budget");
        return new Preparation(CampaignJson.uuid(pieces[0]), pieces[1], pieces[2], length, path);
    }

    private static String allocationSource(JsonObject allocation) {
        if (allocation.has("sourceFileKey")) {
            CampaignJson.fields(allocation, "runId", "applicationModel", "storageModel", "planDigest", "inputDigest", "modules", "sourceFileKey");
            return CampaignJson.uuid(CampaignJson.string(allocation, "sourceFileKey"));
        }
        CampaignJson.fields(allocation, "runId", "applicationModel", "storageModel", "planDigest", "inputDigest", "modules");
        return null;
    }

    private JsonObject allocation(String runId, StoragePlan plan, String inputDigest, String sourceFileKey) {
        JsonObject marker = new JsonObject(); marker.addProperty("runId", runId); marker.addProperty("applicationModel", CampaignCodec.APPLICATION_MODEL);
        marker.addProperty("storageModel", CampaignCodec.STORAGE_MODEL); marker.addProperty("planDigest", plan.digest()); marker.addProperty("inputDigest", inputDigest);
        if (sourceFileKey != null) marker.addProperty("sourceFileKey", sourceFileKey);
        JsonArray modules = new JsonArray(); plan.moduleIds().forEach(modules::add); marker.add("modules", modules); return marker;
    }

    private CampaignView initialize(Snapshot input) {
        return initialize(input, null, null);
    }

    private CampaignView initialize(Snapshot input, String sourceFileKey, byte[] decodedBytes) {
        listed = null;
        StoragePlan plan = catalog.plan(Set.of("runtime"));
        String runId = newId(); byte[] inputBytes = codec.encode(new Document(sourceFileKey == null ? runId : sourceFileKey, input));
        // A noncanonical import may encode differently. Only reuse the exact bytes decoded by open().
        PreparedInput opened = Arrays.equals(inputBytes, decodedBytes) ? new PreparedInput(inputBytes, input, sourceFileKey) : null;
        String inputDigest = CampaignJson.sha256(inputBytes);
        Path directory = runs.resolve(".prepare-" + runId + "_" + inputDigest + "_" + plan.digest() + "_" + inputBytes.length);
        // Atomic mkdir publishes the complete ownership binding before any preparation byte or DB exists.
        Active preparing = null;
        try {
            createPrivateDirectory(directory); forceDirectory(runs); faults.at(Boundary.AFTER_PREPARATION_DIRECTORY);
            preparing = lockRun(runId, directory, plan); faults.at(Boundary.AFTER_PREPARATION_LOCK);
            writePreparation(directory, "input", inputBytes, Boundary.DURING_INPUT_WRITE); faults.at(Boundary.AFTER_INPUT_WRITE);
            writePreparation(directory, "allocation", CampaignJson.canonical(allocation(runId, plan, inputDigest, sourceFileKey)), Boundary.DURING_ALLOCATION_WRITE);
            faults.at(Boundary.AFTER_ALLOCATION_WRITE);
            preparing.close(); preparing = null;
            PreparedInput prepared = publishPreparation(preparation(directory), opened);
            if (!prepared.snapshot().equals(input)) throw new StorageException("STORAGE_INTEGRITY", "Prepared input differs from its source campaign");
            active = lockRun(runId, plan); active.initialInput = input; active.sourceFileKey = sourceFileKey; active.blocked = "PREPARING";
            faults.at(Boundary.AFTER_PREPARATION_PUBLISH);
            initializeDatabase(input, inputDigest); faults.at(Boundary.AFTER_INIT_COMMIT);
            if (!Arrays.equals(prepared.bytes(), readBounded(active.directory.resolve("input.json"))))
                throw new StorageException("STORAGE_INTEGRITY", "Published initialization input differs from its verified preparation");
            verifyActive(prepared.snapshot()); saveInternal(newId(), 0, "INITIAL"); active.blocked = null; return current();
        } catch (IOException e) { if (active != null) active.blocked = "PREPARING"; throw io("Initialization remains available for explicit recovery or exact abandonment", e); }
        catch (RuntimeException e) { if (active != null) active.blocked = "PREPARING"; throw e; }
        finally { if (preparing != null) try { preparing.close(); } catch (IOException e) { throw io("Cannot release preparation lock", e); } }
    }

    private void writePreparation(Path directory, String name, byte[] bytes, Boundary during) throws IOException {
        Path partial = directory.resolve(name + ".part");
        try (FileChannel channel = FileChannel.open(partial, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ManagedCampaignFiles.privateAttribute(partial, false))) {
            faults.at(name.equals("input") ? Boundary.AFTER_INPUT_STAGING_CREATE : Boundary.AFTER_ALLOCATION_STAGING_CREATE);
            int split = bytes.length / 2; ByteBuffer first = ByteBuffer.wrap(bytes, 0, split);
            while (first.hasRemaining()) channel.write(first); channel.force(true); faults.at(during);
            ByteBuffer remainder = ByteBuffer.wrap(bytes, split, bytes.length - split);
            while (remainder.hasRemaining()) channel.write(remainder); channel.force(true);
        }
        if (!Arrays.equals(readBounded(partial), bytes)) throw new IOException("Preparation write differs");
        Files.createLink(directory.resolve(name + ".json"), partial); forceDirectory(directory);
        faults.at(name.equals("input") ? Boundary.AFTER_INPUT_LINK : Boundary.AFTER_ALLOCATION_LINK);
        Files.delete(partial); forceDirectory(directory);
    }

    private PreparedInput verifyPreparation(Preparation prep, PreparedInput verified) throws IOException {
        ManagedCampaignFiles.privateDirectory(prep.directory());
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(prep.directory())) {
            for (Path entry : entries) {
                if (!PREPARATION_FILES.contains(entry.getFileName().toString())) throw new StorageException("CLEANUP_BLOCKED", "Unknown material in pre-database preparation");
                rejectUnsafeFile(entry, false);
                if (Files.size(entry) > CampaignJson.MAX_BYTES) throw new StorageException("STORAGE_INTEGRITY", "Preparation entry exceeds budget");
                if (entry.getFileName().toString().equals("run.lock") && Files.size(entry) != 0) throw new StorageException("STORAGE_INTEGRITY", "Preparation lock contains unknown material");
            }
        }
        PreparedInput full = null;
        Path input = prep.directory().resolve("input.json"), partial = prep.directory().resolve("input.part");
        if (Files.exists(input, LinkOption.NOFOLLOW_LINKS)) full = validatePreparationInput(prep, readBounded(input), verified);
        if (Files.exists(partial, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = readPreparationPartial(partial);
            if (bytes.length > prep.inputLength()) throw new StorageException("STORAGE_INTEGRITY", "Preparation input is oversized");
            if (full != null && !prefix(bytes, full.bytes())) throw new StorageException("STORAGE_INTEGRITY", "Staged input differs from its complete input");
            if (bytes.length == prep.inputLength()) {
                if (full == null) full = validatePreparationInput(prep, bytes, verified);
            }
            else {
                JsonObject complete = null;
                try { complete = CampaignJson.read(bytes); } catch (StorageException incomplete) { /* Reserved partial bytes are not an accepted document. */ }
                if (complete != null) throw new StorageException("STORAGE_INTEGRITY", "Preparation input digest differs");
                byte[] header = ("{\"applicationModel\":\"" + CampaignCodec.APPLICATION_MODEL + "\",").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!prefix(Arrays.copyOf(bytes, Math.min(bytes.length, header.length)), header)) throw new StorageException("STORAGE_INTEGRITY", "Staged input does not belong to this preparation protocol");
            }
        }
        for (String name : List.of("allocation.json", "allocation.part")) {
            Path path = prep.directory().resolve(name);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            if (full == null) throw new StorageException("STORAGE_INTEGRITY", "Allocation exists before a complete bound input");
            StoragePlan plan = catalog.plan(Set.of("runtime"));
            byte[] expected = CampaignJson.canonical(allocation(prep.runId(), plan, prep.inputDigest(), full.sourceFileKey()));
            byte[] actual = readPreparationPartial(path);
            if (!(name.endsWith(".part") ? prefix(actual, expected) : Arrays.equals(actual, expected))) throw new StorageException("STORAGE_INTEGRITY", "Allocation differs from its preparation binding");
        }
        return full;
    }

    private static byte[] readPreparationPartial(Path path) throws IOException {
        rejectUnsafeFile(path, false);
        if (Files.size(path) == 0) return new byte[0];
        return readBounded(path);
    }
    private static boolean prefix(byte[] candidate, byte[] expected) {
        return candidate.length <= expected.length && Arrays.equals(candidate, 0, candidate.length, expected, 0, candidate.length);
    }
    private PreparedInput validatePreparationInput(Preparation prep, byte[] bytes, PreparedInput verified) {
        if (bytes.length != prep.inputLength() || !CampaignJson.sha256(bytes).equals(prep.inputDigest())) throw new StorageException("STORAGE_INTEGRITY", "Preparation input digest differs");
        StoragePlan plan = catalog.plan(Set.of("runtime"));
        if (!plan.digest().equals(prep.planDigest())) throw new StorageException("STORAGE_INTEGRITY", "Preparation plan identity differs");
        if (verified != null && Arrays.equals(bytes, verified.bytes())) return verified;
        Document document = codec.decode(bytes);
        // The complete preparation digest binds the opened file identity, or the run identity for new games.
        return new PreparedInput(bytes, document.snapshot(), document.fileKey().equals(prep.runId()) ? null : document.fileKey());
    }
    private PreparedInput publishPreparation(Preparation prep, PreparedInput verified) throws IOException {
        PreparedInput prepared = verifyPreparation(prep, verified);
        Path input = prep.directory().resolve("input.json"), partial = prep.directory().resolve("input.part");
        if (prepared == null)
            throw new StorageException("PREPARATION_INCOMPLETE", "Original input was interrupted; explicitly abandon this exact preparation");
        boolean publishInput = !Files.exists(input, LinkOption.NOFOLLOW_LINKS);
        if (publishInput) { Files.createLink(input, partial); forceDirectory(prep.directory()); }
        StoragePlan plan = catalog.plan(Set.of("runtime"));
        Path marker = prep.directory().resolve("allocation.json"), markerPartial = prep.directory().resolve("allocation.part");
        byte[] expected = CampaignJson.canonical(allocation(prep.runId(), plan, prep.inputDigest(), prepared.sourceFileKey()));
        boolean publishMarker = !Files.exists(marker, LinkOption.NOFOLLOW_LINKS);
        if (publishMarker) {
            if (Files.exists(markerPartial, LinkOption.NOFOLLOW_LINKS)) { // Exact prefix was verified before any mutation.
                byte[] bytes = readPreparationPartial(markerPartial);
                try (FileChannel c = FileChannel.open(markerPartial, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    c.position(bytes.length); ByteBuffer rest = ByteBuffer.wrap(expected, bytes.length, expected.length - bytes.length);
                    while (rest.hasRemaining()) c.write(rest); c.force(true);
                }
                Files.createLink(marker, markerPartial); forceDirectory(prep.directory());
            } else writePreparation(prep.directory(), "allocation", expected, Boundary.DURING_ALLOCATION_WRITE);
        }
        if (publishInput || publishMarker) verifyPreparation(prep, prepared);
        Files.deleteIfExists(partial); Files.deleteIfExists(markerPartial); forceDirectory(prep.directory());
        ManagedCampaignFiles.moveDirectory(prep.directory(), runs.resolve(prep.runId())); forceDirectory(runs);
        return prepared;
    }

    private Preparation findPreparation(String runId) throws IOException {
        Preparation found = null;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(runs, ".prepare-" + runId + "_*")) {
            for (Path entry : entries) { if (found != null) throw new StorageException("STORAGE_INTEGRITY", "Multiple preparations claim one run"); found = preparation(entry); }
        }
        if (found != null) for (String name : List.of(runId, ".cleanup-" + runId, ".discard-" + runId))
            if (Files.exists(runs.resolve(name), LinkOption.NOFOLLOW_LINKS)) throw new StorageException("STORAGE_INTEGRITY", "Published, preparing or cleanup run identities conflict");
        return found;
    }

    private void discardPreparation(Preparation prep) throws IOException {
        PreparedInput prepared = verifyPreparation(prep, null);
        try (Active ownership = lockRun(prep.runId(), prep.directory(), null)) {
            verifyPreparation(prep, prepared);
            // Fixed pre-DB slots only. No recursion; the directory binding survives every interrupted unlink.
            for (String name : List.of("allocation.part", "allocation.json", "input.part", "input.json")) Files.deleteIfExists(prep.directory().resolve(name));
            forceDirectory(prep.directory());
        }
        Files.deleteIfExists(prep.directory().resolve("run.lock")); Files.delete(prep.directory()); forceDirectory(runs);
    }

    private void initializeDatabase(Snapshot input, String inputDigest) {
        try {
            Path started = active.directory.resolve("database-started.json");
            if (!Files.exists(started, LinkOption.NOFOLLOW_LINKS)) {
                if (!CampaignJson.sha256(readBounded(active.directory.resolve("input.json"))).equals(inputDigest))
                    throw new StorageException("STORAGE_INTEGRITY", "Published initialization input differs from its allocation");
                writeNewForced(started, CampaignJson.canonical(allocation(active.runId, active.plan, inputDigest, active.sourceFileKey)));
                forceDirectory(active.directory); faults.at(Boundary.AFTER_DATABASE_PREPARATION);
            }
        } catch (IOException e) { throw io("Database preparation did not complete", e); }
        transaction(c -> {
            active.plan.create(c); faults.at(Boundary.AFTER_DDL);
            var initialControl = new Control(active.runId, input.campaignId(), input.name(), 0, nextEpoch(0), false, false, active.plan.digest());
            var projection = repository.initialize(c, initialControl, active.plan.moduleIds(), input);
            active.plan.verify(c);
            if (!verifiedControl(c).equals(initialControl)) throw new StorageException("STORAGE_INTEGRITY", "Initialized control differs");
            new CampaignDomainRepository().verify(c, projection);
            repository.verifyReceipts(c, 0, input);
            return null;
        }, true);
        try {
            Path completed = active.directory.resolve("initialized.json");
            JsonObject marker = new JsonObject(); marker.addProperty("runId", active.runId); marker.addProperty("planDigest", active.plan.digest());
            writeNewForced(completed, CampaignJson.canonical(marker)); forceDirectory(active.directory);
        } catch (IOException e) { active.blocked = "UNKNOWN"; throw io("Initialization committed; its completion marker requires explicit recovery", e); }
    }

    public synchronized AccessSnapshot accessSnapshot() {
        ensureActive(true);
        try (Connection c = connect(active.database)) { c.setAutoCommit(false); return accessSnapshot(c); }
        catch (SQLException e) { active.blocked = "INTEGRITY"; throw database(e); }
    }
    private AccessSnapshot accessSnapshot(Connection c) throws SQLException {
        Control control = verifiedControl(c);
        return accessSnapshot(c, control, verifiedSnapshot(c, control));
    }
    private AccessSnapshot accessSnapshot(Connection c, Control control, Snapshot snapshot) throws SQLException {
        if (control.sealed()) throw new StorageException("RUN_BLOCKED", "The run is sealed");
        return new AccessSnapshot(snapshot, active.runId, control.epoch(), control.revision(), localPlayerControl(c));
    }
    public synchronized JsonObject localPlayerControl() {
        ensureActive(false);
        try (Connection c = connect(active.database)) { return localPlayerControl(c); }
        catch (SQLException e) { throw database(e); }
    }
    private JsonObject localPlayerControl(Connection c) throws SQLException {
        try (Statement statement = c.createStatement(); ResultSet result = statement.executeQuery("SELECT singleton,document FROM core_player_control")) {
            if (!result.next() || result.getLong(1) != 1) throw new StorageException("STORAGE_INTEGRITY", "Missing local player control");
            byte[] bytes = result.getBytes(2); JsonObject control = CampaignJson.read(bytes);
            if (!Arrays.equals(bytes, CampaignJson.canonical(control)) || result.next()) throw new StorageException("STORAGE_INTEGRITY", "Invalid local player control");
            return control;
        }
    }
    /** Run-local security state. This does not advance game facts or enter a portable file. */
    public synchronized void updateLocalPlayerControl(JsonObject control) {
        ensureActive(true); if (control == null) throw CampaignJson.bad("Missing local player control");
        byte[] bytes = CampaignJson.canonical(control); if (bytes.length > 1024 * 1024) throw CampaignJson.bad("Local player control capacity exceeded");
        transaction(c -> {
            verifiedSnapshot(c);
            try (PreparedStatement statement = c.prepareStatement("UPDATE core_player_control SET document=? WHERE singleton=1")) {
                statement.setString(1, new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                if (statement.executeUpdate() != 1) throw new StorageException("STORAGE_INTEGRITY", "Missing local player control");
            }
            return null;
        });
    }
    public synchronized CampaignView domainCommand(String requestId, long epoch, long expectedRevision, String action, JsonObject input) {
        return domainCommand(requestId, epoch, expectedRevision, action, input, null, current -> { });
    }
    /** Authorization runs in the same serialized transaction, before receipt lookup and all randomness. */
    public synchronized CampaignView domainCommand(String requestId, long epoch, long expectedRevision, String action, JsonObject supplied,
            CampaignParticipationData.Actor requestedActor, CommandGuard guard) {
        ensureActive(true); CampaignJson.uuid(requestId);
        if (action == null || supplied == null || guard == null) throw CampaignJson.bad("Missing domain command or guard");
        JsonObject input = supplied.deepCopy();
        DomainCommit accepted = transaction(c -> {
            Control control = verifiedControl(c);
            if (control.epoch() != epoch) throw new StorageException("STALE_EPOCH", "Refresh the current Host epoch");
            SnapshotRead read = verifiedRead(c, control);
            Snapshot before = read.snapshot();
            AccessSnapshot access = accessSnapshot(c, control, before);
            guard.validate(access);
            var submission = active.commands.bind(before, action, input, UUID.fromString(requestId), expectedRevision, dice, requestedActor);
            String intent = submission.intent();
            CommandReceipt prior = replay(c, requestId, intent, "DOMAIN_COMMAND", read.saves());
            if (prior != null) return new DomainCommit(view(active.verified, control, result(prior, true)), active.verified);
            requireGate(control, expectedRevision, read.saves());
            CampaignDomainData.State domains;
            try {
                domains = submission.execute();
            } catch (IllegalArgumentException invalid) {
                throw new StorageException("DOMAIN_REJECTED", invalid.getMessage() == null ? "Invalid domain request" : invalid.getMessage(), invalid);
            }
            Snapshot after = new Snapshot(before.campaignId(), before.name(), domains);
            if (after.history().size() != before.history().size() + 1
                    || !HistorySequence.startsWith(after.history(), before.history()))
                throw new StorageException("STORAGE_INTEGRITY", "A command must append exactly one root to the verified history");
            var candidate = codec.prepare(after, before, active.commands);
            CampaignHandoff.check(candidate, active.commands);
            after = candidate.snapshot();
            domains = after.domains();
            var repositoryDomains = new CampaignDomainRepository();
            var projection = repositoryDomains.project(domains, read.projection());
            repositoryDomains.applyChanges(c, active.plan, read.projection(), projection);
            faults.at(Boundary.AFTER_CHARACTER_UPDATE);
            var root = domains.roots().getLast();
            repository.acceptCommand(c, requestId, intent, "DOMAIN_COMMAND", expectedRevision, root);
            Control updated = verifiedControl(c);
            var expectedControl = new Control(control.runId(), control.campaignId(), control.name(), expectedRevision + 1,
                    control.epoch(), control.sealed(), control.firstSaved(), control.schemaDigest());
            if (!updated.equals(expectedControl)) throw new StorageException("STORAGE_INTEGRITY", "Domain transaction control differs");
            repositoryDomains.verify(c, projection);
            repository.verifyReceipts(c, updated.revision(), after);
            var verified = new VerifiedState(after, updated.revision(), projection);
            return new DomainCommit(view(verified, updated, new CommandResult(requestId, false, updated.revision(),
                    root.sequence(), root.subjectId().toString())), verified);
        });
        afterBusinessCommit(!accepted.view().lastCommand().replayed());
        active.verified = accepted.verified();
        return accepted.view();
    }
    /** Keep the receipt and the authorized view together for the duration of one response. */
    record ReceiptRead(AccessSnapshot access, CommandReceipt receipt) {
        Optional<CampaignDomainData.Root> match(long originalRevision, String action, JsonObject input,
                CampaignParticipationData.Actor actor) {
            if (receipt == null) return Optional.empty();
            String expected = CampaignDomainCommands.domainIntent(originalRevision, action, input, actor);
            if (!receipt.kind().equals("DOMAIN_COMMAND") || !receipt.intent().equals(expected))
                throw new StorageException("IDEMPOTENCY_CONFLICT", "Receipt does not match the exact original actor and intent");
            // verifyReceipts has already joined every run-local receipt to its exact root sequence.
            var root = access.snapshot().history().get(Math.toIntExact(receipt.sequence() - 1));
            if (!root.operationId().toString().equals(receipt.requestId()) || !root.actor().equals(actor)
                    || !root.kind().equals(action) || !root.intent().equals(expected))
                throw new StorageException("STORAGE_INTEGRITY", "Receipt actor differs from root");
            return Optional.of(root);
        }
    }

    /** Exact read-only result verification. An absent result never proves non-submission. */
    public synchronized Optional<CampaignDomainData.Root> exactDomainReceipt(String requestId, String runId, long originalRevision,
            String action, JsonObject supplied, CampaignParticipationData.Actor actor, CommandGuard guard) {
        if (supplied == null || actor == null || guard == null || action == null) throw CampaignJson.bad("Incomplete exact receipt identity");
        JsonObject input = supplied.deepCopy();
        return readReceipt(requestId, runId, guard).match(originalRevision, action, input, actor);
    }

    synchronized ReceiptRead readReceipt(String requestId, String runId, CommandGuard guard) {
        ensureActive(true); CampaignJson.uuid(requestId); CampaignJson.uuid(runId);
        try (Connection c = connect(active.database)) {
            c.setAutoCommit(false);
            AccessSnapshot access = accessSnapshot(c); if (!active.runId.equals(runId)) throw new StorageException("STALE_RUN", "Receipt belongs to a different run");
            guard.validate(access);
            return new ReceiptRead(access, repository.command(c, requestId));
        } catch (SQLException e) { throw database(e); }
    }

    private void afterBusinessCommit(boolean changed) {
        if (changed) try { faults.at(Boundary.AFTER_BUSINESS_COMMIT); }
        catch (RuntimeException e) {
            active.verified = null;
            active.blocked = "UNKNOWN";
            throw new StorageException("COMMIT_UNKNOWN", "The committed command requires explicit recovery before further writes", e);
        }
    }

    public synchronized SaveResult save(String requestId, long epoch, long expectedRevision) {
        ensureActive(false); CampaignJson.uuid(requestId); requireSaveEpoch(epoch);
        if (active.blocked != null && !active.blocked.equals("SAVE")) throw new StorageException("RUN_BLOCKED", "The run requires explicit recovery");
        return saveInternal(requestId, expectedRevision, "MANUAL");
    }

    public synchronized SaveResult end(String requestId, long epoch, long expectedRevision) {
        ensureActive(false); CampaignJson.uuid(requestId); requireSaveEpoch(epoch);
        if (active.blocked != null && !active.blocked.equals("SAVE")) throw new StorageException("RUN_BLOCKED", "The run requires explicit recovery");
        SaveResult result = saveInternal(requestId, expectedRevision, "FINAL");
        cleanupSealed(); return result;
    }

    public synchronized Path savedFile(String fileKey) {
        ensureOpen(); CampaignJson.uuid(fileKey);
        try {
            if (active == null && !residualRuns().isEmpty()) throw new StorageException("RESIDUAL_RUN", "Recover residual runs before downloading files whose acceptance is unknown");
            Path path = checkedSavePath(fileKey); Document document = codec.decode(readBounded(path));
            if (!document.fileKey().equals(fileKey)) throw new StorageException("INVALID_FILE", "Filename differs from the campaign file identity");
            if (active != null) try (Connection c = connect(active.database)) {
                for (SaveReceipt save : repository.saves(c)) if (save.fileKey().equals(fileKey) && !save.accepted()) throw new StorageException("SAVE_NOT_ACCEPTED", "This file is pending exact save acceptance");
            }
            return path;
        } catch (IOException e) { throw io("Cannot read the selected save", e); }
        catch (SQLException e) { throw database(e); }
    }

    private CampaignView view(Connection c) throws SQLException {
        Control control = verifiedControl(c);
        verifiedRead(c, control);
        return view(active.verified, control, null);
    }
    private CampaignView view(VerifiedState verified, Control control, CommandResult command) {
        Snapshot snapshot = verified.snapshot;
        return new CampaignView(snapshot.campaignId(), snapshot.name(), control.revision(), control.epoch(),
                historyView(snapshot), command, verified.workspace(command, active.feedback));
    }

    private static List<EventView> historyView(Snapshot snapshot) {
        return CampaignHistoryView.recent(CampaignJournal.headers(snapshot.history())).stream()
                .map(r -> new EventView(r.sequence(), r.operationId().toString(), r.kind(), r.subjectId().toString())).toList();
    }

    private static JsonObject domainView(CampaignDomainData.State state, long receipt, CampaignHistoryView.Feedback feedback) {
        if (state == null) return null;
        Gson json = VIEW_JSON;
        JsonObject result = new JsonObject();
        var material = state.material().restore();
        var metadata = material.metadata();
        var selected = CampaignHistoryView.workspace(state, result, receipt, feedback);
        var equipment = new Schema2CharacterEquipmentRules();
        JsonArray characters = new JsonArray();
        for (var c : state.characters()) {
            var current = c.history().current(); JsonObject card = new JsonObject();
            card.addProperty("id", c.id().toString()); card.addProperty("name", c.name()); card.addProperty("kind", c.kind()); card.addProperty("active", c.active());
            card.addProperty("version", Long.toString(current.version())); card.addProperty("level", current.level());
            card.add("expertise", PlayerCampaignProjection.expertise(state, material.projection(), current));
            card.addProperty("hitPoints", current.hitPoints()); card.addProperty("maximumHitPoints", current.maximumHitPoints());
            try {
                card.addProperty("armorClass", equipment.derive(material.projection(), current).armorClass());
            } catch (IllegalArgumentException unsupported) {
                if (current.classes().size() < 2 || !"S2_EQUIPMENT_EFFECT_UNSUPPORTED".equals(unsupported.getMessage())) throw unsupported;
                card.add("armorClass", JsonNull.INSTANCE);
            }
            card.add("state", json.toJsonTree(current)); card.add("initial", json.toJsonTree(c.initial()));
            card.add("history", selected.character(c.history()));
            characters.add(card);
        }
        JsonArray combats = new JsonArray();
        for (var history : state.combats()) {
            JsonObject view = selected.scene(history);
            combats.add(view);
            var battle = history.current();
            boolean focused = CampaignSpaceData.Ref.scene(battle.combatId()).equals(state.space().focus().space());
            if (battle.status() == Schema2CombatState.Status.ENDED
                    || (!focused && battle.status() != Schema2CombatState.Status.ACTIVE)) continue;
            var roster = CampaignCombatView.roster(state, battle, material.projection());
            var candidates = new Schema2CombatRules().sceneCandidates(roster, battle);
            if (focused && battle.activeFlow() == null)
                view.add("castChoices", json.toJsonTree(CampaignCombatView.castChoices(candidates, material.projection())));
            if (battle.status() == Schema2CombatState.Status.ACTIVE) {
                JsonObject budgets = new JsonObject();
                for (var actor : battle.combatParticipants())
                    budgets.add(actor.characterId().toString(), CampaignCombatView.turnBudget(roster, battle, actor));
                view.add("turnBudgets", budgets);
                view.add("weaponTargets", json.toJsonTree(CampaignCombatView.weaponTargets(battle)));
                if (focused) {
                    view.add("monsterAttackChoices", json.toJsonTree(CampaignCombatView.monsterAttackChoices(roster, battle, metadata)));
                    view.addProperty("withdrawAvailable", CampaignCombatView.withdrawAvailable(candidates));
                    view.addProperty("actionSurgeAvailable", CampaignCombatView.actionSurgeAvailable(candidates));
                    view.addProperty("turnUndeadAvailable", CampaignCombatView.turnUndeadAvailable(candidates));
                    view.add("preserveLifeTargets", json.toJsonTree(CampaignCombatView.preserveLifeTargets(roster, battle)));
                    view.addProperty("preserveLifeLimit", Schema2ChannelDivinityRules.MAX_HEALING_POOL);
                    view.add("cunningActions", json.toJsonTree(CampaignCombatView.cunningActions(candidates)));
                    Set<UUID> participants = new HashSet<>();
                    battle.combatants().forEach(actor -> participants.add(actor.characterId()));
                    view.add("cantripChoices", json.toJsonTree(CampaignCombatView.cantripChoices(candidates, participants)));
                    view.add("sculptSpellChoices", json.toJsonTree(CampaignCombatView.sculptSpellChoices(candidates)));
                    view.addProperty("sculptSpellLimit", Schema2CombatState.MAX_SCULPT_TARGETS);
                }
            }
        }
        result.add("characters", characters); result.add("combats", combats); result.add("nodes", json.toJsonTree(state.nodes()));
        result.add("positions", json.toJsonTree(state.positions())); result.add("items", json.toJsonTree(state.items()));
        JsonObject manual = json.toJsonTree(state.manual()).getAsJsonObject();
        manual.add("catalog", json.toJsonTree(CampaignManualData.catalog())); result.add("manual", manual);
        result.add("space", json.toJsonTree(state.space()));
        JsonObject admissionLimits = new JsonObject();
        admissionLimits.addProperty("ruleSubjects", Schema2CombatRules.MAX_COMBATANTS);
        admissionLimits.addProperty("ruleCharacters", Schema2CombatHistory.MAX_CHARACTER_MEMBERS);
        admissionLimits.addProperty("transferSubjects", CampaignSpaceCommands.MAX_TRANSFER_SUBJECTS);
        result.add("sceneAdmissionLimits", admissionLimits);
        JsonArray deadlines = new JsonArray();
        for (var character : state.characters()) {
            var current = character.history().current();
            if (!current.health().stable()) continue;
            var placement = CampaignSpaceCommands.position(state, character.id());
            if (placement == null) continue;
            long deadline = Math.addExact(Math.multiplyExact(current.health().stableRecoveryMinute(), 60), current.health().stableRecoverySecond());
            long personal = Math.addExact(Math.multiplyExact(current.rest().minute(), 60), current.rest().second());
            deadlines.add(json.toJsonTree(new CampaignSpaceData.Deadline(character.id(), placement.space(), deadline,
                    Math.addExact(state.space().clock(placement.space()).second(), deadline - personal))));
        }
        result.add("deadlines", deadlines);
        result.add("participation", json.toJsonTree(state.participation()));
        result.add("rules", json.toJsonTree(metadata)); return result;
    }

    private Control verifiedControl(Connection c) throws SQLException {
        Control control = repository.control(c);
        verifyControl(c, control);
        return control;
    }
    private void verifyControl(Connection c, Control control) throws SQLException {
        if (!control.runId().equals(active.runId) || !control.schemaDigest().equals(active.plan.digest()) || !repository.modules(c).equals(active.plan.moduleIds())) throw new StorageException("STORAGE_INTEGRITY", "Run identity or structure-plan binding differs");
    }
    private Snapshot verifiedSnapshot(Connection c) throws SQLException {
        return verifiedSnapshot(c, verifiedControl(c));
    }
    private Snapshot verifiedSnapshot(Connection c, Control control) throws SQLException {
        return verifiedRead(c, control).snapshot();
    }
    /** The save list belongs to this database read only. Never retain it across a commit. */
    private SnapshotRead verifiedRead(Connection c, Control control) throws SQLException {
        var retained = active.verified;
        var repositoryDomains = new CampaignDomainRepository();
        if (retained != null) {
            Snapshot snapshot = retained.snapshot;
            if (control.revision() != retained.revision || !snapshot.campaignId().equals(control.campaignId())
                    || !snapshot.name().equals(control.name()))
                throw new StorageException("STORAGE_INTEGRITY", "Current campaign identity or revision differs from its verified state");
            repositoryDomains.verify(c, retained.projection);
            return new SnapshotRead(snapshot, repository.verifyReceipts(c, control.revision(), snapshot), retained.projection);
        }
        SnapshotRead read = repository.readSnapshot(c, control);
        Snapshot snapshot = read.snapshot();
        if (active.initialInput != null) verifyInitialBinding(control, snapshot, active.initialInput);
        active.verified = new VerifiedState(snapshot, control.revision(), read.projection());
        return read;
    }
    private static void verifyInitialBinding(Control control, Snapshot snapshot, Snapshot initial) {
        int prefix = initial.history().size();
        if (!snapshot.campaignId().equals(initial.campaignId()) || !snapshot.name().equals(initial.name())
                || snapshot.history().size() < prefix || control.revision() != snapshot.history().size() - (long) prefix
                || !HistorySequence.startsWith(snapshot.history(), initial.history()))
            throw new StorageException("STORAGE_INTEGRITY", "Current run differs from its exact initialization identity, baseline or history prefix");
        // The exact frozen material and ordered roots determine every child and initial profile.
        // Both snapshots have already passed full replay or an exact verified extension.
        if (!snapshot.domains().material().equals(initial.domains().material()))
            throw new StorageException("STORAGE_INTEGRITY", "Imported rule material changed");
    }

    private CommandReceipt replay(Connection c, String requestId, String intent, String kind, List<SaveReceipt> saves) throws SQLException {
        CommandReceipt receipt = repository.command(c, requestId);
        if (receipt == null) {
            if (saves.stream().anyMatch(s -> s.requestId().equals(requestId))) throw new StorageException("IDEMPOTENCY_CONFLICT", "Request UUID is already used by a save");
            return null;
        }
        if (!receipt.intent().equals(intent) || !receipt.kind().equals(kind)) throw new StorageException("IDEMPOTENCY_CONFLICT", "Request UUID is already bound to another intent");
        return receipt;
    }
    private static CommandResult result(CommandReceipt receipt, boolean replayed) {
        return new CommandResult(receipt.requestId(), replayed, receipt.resultRevision(), receipt.sequence(), receipt.subjectId());
    }
    private static void requireGate(Control control, long revision, List<SaveReceipt> saves) {
        if (control.sealed() || !control.firstSaved()) throw new StorageException("RUN_BLOCKED", "The run has no execution qualification");
        if (control.revision() != revision) throw new StorageException("STALE_REVISION", "Refresh the campaign revision");
        if (saves.stream().anyMatch(s -> !s.accepted())) throw new StorageException("SAVE_PENDING", "Complete the exact pending save before changing game facts");
    }

    private static String intent(String action, long revision, String... values) {
        if (revision < 0) throw new StorageException("STALE_REVISION", "Revision must be nonnegative");
        return CampaignJson.commandIntent(action, revision, values);
    }

    // Saving, recovery and the filesystem/transaction boundary are below; no leaf commits.
    private SaveResult saveInternal(String requestId, long expectedRevision, String purpose) {
        String saveIntent = intent("SAVE_" + purpose, expectedRevision);
        SavePreparation prepared = transaction(c -> {
            Control control = verifiedControl(c);
            SnapshotRead read = verifiedRead(c, control);
            Snapshot snapshot = read.snapshot();
            if (repository.command(c, requestId) != null) throw new StorageException("IDEMPOTENCY_CONFLICT", "Request UUID is already a business command");
            List<SaveReceipt> receipts = read.saves();
            SaveReceipt existing = receipts.stream().filter(s -> s.requestId().equals(requestId)).findFirst().orElse(null);
            if (existing != null) {
                if (!existing.intent().equals(saveIntent) || !existing.purpose().equals(purpose)) throw new StorageException("IDEMPOTENCY_CONFLICT", "Save request UUID is bound to another intent");
                return new SavePreparation(existing, snapshot, null);
            }
            if (control.sealed()) throw new StorageException("RUN_SEALED", "The run is sealed");
            if (control.revision() != expectedRevision) throw new StorageException("STALE_REVISION", "Refresh the campaign revision");
            if (receipts.stream().anyMatch(s -> !s.accepted())) throw new StorageException("SAVE_PENDING", "Resume the exact pending save request UUID");
            String fileKey = newId(); byte[] bytes = codec.encode(new Document(fileKey, snapshot));
            SaveReceipt result = new SaveReceipt(requestId, saveIntent, fileKey, expectedRevision, CampaignJson.sha256(bytes), bytes.length, purpose, false);
            repository.registerSave(c, result); return new SavePreparation(result, snapshot, bytes);
        });
        SaveReceipt receipt = prepared.receipt();
        if (receipt.accepted()) {
            try { recoverSaveMetadata(verifyActive(null).saves()); }
            catch (IOException e) { throw new StorageException("SAVE_PENDING", "Accepted save labels require recovery", e); }
            active.blocked = null;
            return new SaveResult(receipt.fileKey(), receipt.revision(), receipt.rawDigest());
        }
        active.blocked = "SAVE";
        try {
            faults.at(Boundary.AFTER_P0);
            Snapshot source;
            try (Connection c = connect(active.database)) {
                c.setAutoCommit(false);
                Control control = verifiedControl(c); source = verifiedSnapshot(c, control);
                if (control.revision() != receipt.revision() || !prepared.source().equals(source))
                    throw new StorageException("STORAGE_INTEGRITY", "Pending save source differs from its exact P0 intent");
            }
            byte[] bytes = prepared.bytes();
            if (bytes == null) {
                bytes = codec.encode(new Document(receipt.fileKey(), source));
                if (bytes.length != receipt.byteSize() || !CampaignJson.sha256(bytes).equals(receipt.rawDigest()))
                    throw new StorageException("STORAGE_INTEGRITY", "Pending save source differs from its exact P0 intent");
            }
            Path target = saves.resolve(receipt.fileKey() + ".json"), temporary = saves.resolve(receipt.fileKey() + ".tmp");
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                    rejectUnsafeFile(temporary, false);
                    if (!Arrays.equals(readBounded(temporary), bytes)) { Files.delete(temporary); forceDirectory(saves); }
                }
                if (!Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                    writeNewForced(temporary, bytes);
                    if (!Arrays.equals(readBounded(temporary), bytes)) throw new StorageException("STORAGE_INTEGRITY", "Staged bytes differ from the registered save");
                }
                faults.at(Boundary.AFTER_TEMP);
                // Creating a same-directory hard link is atomic and fails if any target already exists.
                // ATOMIC_MOVE is deliberately not used: POSIX providers may replace an existing target.
                Files.createLink(target, temporary); forceDirectory(saves);
            }
            var attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Document verified = verifyCandidate(target, receipt, source); faults.at(Boundary.AFTER_P2);
            if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                rejectUnsafeFile(temporary, false);
                if (!Files.isSameFile(target, temporary) && !Arrays.equals(readBounded(temporary), bytes)) throw new StorageException("STORAGE_INTEGRITY", "Save temporary file has another owner");
                Files.delete(temporary); forceDirectory(saves);
            }
            // Keep a pending pointer before P3 so a later restart never selects an older save on uncertainty.
            boolean initial = purpose.equals("INITIAL");
            if (!initial) saveMetadata.stageExplicit(active.runId, receipt);
            transaction(c -> {
                Control control = verifiedControl(c); Snapshot current = verifiedSnapshot(c, control);
                if (control.revision() != receipt.revision() || !source.equals(current)) throw new StorageException("STORAGE_INTEGRITY", "P3 source is not the exact P0 source");
                repository.acceptSave(c, requestId, purpose.equals("FINAL")); faults.at(Boundary.BEFORE_P3_COMMIT); return null;
            });
            faults.at(Boundary.AFTER_P3_COMMIT);
            if (initial) saveMetadata.acceptInitial(active.runId, receipt);
            else saveMetadata.acceptExplicit(active.runId, receipt);
            cacheSummary(attrs, verified, receipt.rawDigest());
            active.blocked = null;
            return new SaveResult(receipt.fileKey(), receipt.revision(), receipt.rawDigest());
        } catch (IOException e) {
            throw new StorageException("SAVE_PENDING", "The exact save intent remains pending; its source run is retained", e);
        } catch (SQLException e) {
            active.blocked = "UNKNOWN"; throw database(e);
        } catch (RuntimeException e) {
            if (active.blocked == null) active.blocked = "UNKNOWN";
            throw e;
        }
    }

    private void recoverSaveMetadata(List<SaveReceipt> receipts) throws IOException {
        var previous = saveMetadata.latest();
        saveMetadata.acceptPending(active.runId, receipts);
        if (previous != null && !previous.accepted()) saveSummaries.remove(previous.stamp().fileKey());
    }

    private Document verifyCandidate(Path path, SaveReceipt receipt, Snapshot source) throws IOException {
        byte[] bytes = readBounded(path);
        if (bytes.length != receipt.byteSize() || !CampaignJson.sha256(bytes).equals(receipt.rawDigest())) throw new StorageException("STORAGE_INTEGRITY", "Candidate bytes differ from the registered save");
        Document decoded = codec.decode(bytes);
        if (!decoded.fileKey().equals(receipt.fileKey()) || !decoded.snapshot().equals(source)) throw new StorageException("STORAGE_INTEGRITY", "Independent candidate decoding differs from the complete source");
        return decoded;
    }

    public synchronized CampaignView recover(String runId) {
        ensureOpen(); CampaignJson.uuid(runId);
        listed = null;
        if (active != null && (!active.runId.equals(runId) || active.blocked == null)) throw new StorageException("RUN_EXISTS", "Another run already owns this Host");
        try {
            Preparation preparation = findPreparation(runId);
            PreparedInput prepared = null;
            if (preparation != null) {
                prepared = verifyPreparation(preparation, null);
                try (Active ownership = lockRun(runId, preparation.directory(), null)) { prepared = verifyPreparation(preparation, prepared); }
                prepared = publishPreparation(preparation, prepared);
            }
            Path directory = runs.resolve(runId);
            if (Files.exists(runs.resolve(".discard-" + runId), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve("discard.json"), LinkOption.NOFOLLOW_LINKS)) throw new StorageException("RUN_DISCARDED", "Explicit abandonment is pending; continue the exact discard operation");
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) directory = runs.resolve(".cleanup-" + runId);
            rejectUnsafeDirectory(directory);
            if (directory.getFileName().toString().startsWith(".cleanup-") && !Files.exists(directory.resolve("cleanup.json"), LinkOption.NOFOLLOW_LINKS)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) { if (stream.iterator().hasNext()) throw new StorageException("CLEANUP_BLOCKED", "An incomplete cleanup tombstone contains unknown material"); }
                Files.delete(directory); forceDirectory(runs); return null;
            }
            if (Files.exists(directory.resolve("cleanup.json"), LinkOption.NOFOLLOW_LINKS)) return resumeCleanup(runId, directory);
            JsonObject marker = CampaignJson.read(readBounded(directory.resolve("allocation.json")));
            String sourceFileKey = allocationSource(marker);
            if (!CampaignJson.string(marker, "runId").equals(runId) || !CampaignJson.string(marker, "applicationModel").equals(CampaignCodec.APPLICATION_MODEL) || !CampaignJson.string(marker, "storageModel").equals(CampaignCodec.STORAGE_MODEL)) throw new StorageException("UNSUPPORTED_RUN", "Residual run uses another application or storage model");
            byte[] inputBytes = readBounded(directory.resolve("input.json"));
            String inputDigest = CampaignJson.string(marker, "inputDigest");
            if (!CampaignJson.sha256(inputBytes).equals(inputDigest)) throw new StorageException("STORAGE_INTEGRITY", "Original initialization input differs from its allocation marker");
            Snapshot original;
            if (prepared != null && Arrays.equals(inputBytes, prepared.bytes())) original = prepared.snapshot();
            else {
                Document document = codec.decode(inputBytes);
                if (!document.fileKey().equals(sourceFileKey == null ? runId : sourceFileKey)) throw new StorageException("STORAGE_INTEGRITY", "Original initialization input identity differs");
                original = document.snapshot();
            }
            StoragePlan plan = catalog.plan(Set.of("runtime"));
            List<String> markedModules = new ArrayList<>();
            for (JsonElement e : CampaignJson.array(marker, "modules")) {
                if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw new StorageException("STORAGE_INTEGRITY", "Invalid marked storage module");
                markedModules.add(e.getAsString());
            }
            if (!plan.digest().equals(CampaignJson.string(marker, "planDigest")) || !plan.moduleIds().equals(markedModules)) throw new StorageException("STORAGE_INTEGRITY", "Residual plan binding differs");
            if (active == null) active = lockRun(runId, plan);
            active.plan = plan; active.initialInput = original; active.sourceFileKey = sourceFileKey; active.verified = null; active.blocked = "RESTART";
            if (!Files.exists(active.database, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.exists(directory.resolve("database-started.json"), LinkOption.NOFOLLOW_LINKS) || Files.exists(directory.resolve("initialized.json"), LinkOption.NOFOLLOW_LINKS))
                    throw new StorageException("STORAGE_INTEGRITY", "Residual database is missing after database preparation; committed progress cannot be replaced");
                initializeDatabase(original, inputDigest);
            } else {
                rejectUnsafeFile(active.database, false);
                boolean empty;
                try (Connection c = connect(active.database); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'")) { r.next(); empty = r.getLong(1) == 0; }
                if (empty) {
                    if (Files.exists(directory.resolve("initialized.json"), LinkOption.NOFOLLOW_LINKS)) throw new StorageException("STORAGE_INTEGRITY", "A committed initialization has lost its schema");
                    initializeDatabase(original, inputDigest); // exact marked original input only; partial schemas never enter this branch
                }
            }
            VerifiedRun verified = verifyActive(original);
            recoverSaveMetadata(verified.saves());
            Control control = verified.control();
            if (control.sealed()) {
                CampaignView sealed;
                try (Connection c = connect(active.database)) { sealed = view(c); }
                cleanupSealed(); return sealed;
            }
            long epoch = nextEpoch(control.epoch());
            transaction(c -> { repository.epoch(c, epoch); return null; });
            SaveReceipt pending = verified.saves().stream().filter(s -> !s.accepted()).findFirst().orElse(null);
            if (pending != null) {
                saveInternal(pending.requestId(), pending.revision(), pending.purpose());
                if (pending.purpose().equals("FINAL")) {
                    CampaignView sealed;
                    try (Connection c = connect(active.database)) { sealed = view(c); }
                    cleanupSealed(); return sealed;
                }
            }
            try (Connection c = connect(active.database)) { control = repository.control(c); }
            if (!control.firstSaved()) saveInternal(newId(), control.revision(), "INITIAL");
            active.blocked = null; return current();
        } catch (IOException e) { if (active != null) active.blocked = "INTEGRITY"; throw io("Residual run could not be verified; it was retained", e); }
        catch (SQLException | RuntimeException e) {
            if (active != null) active.blocked = "INTEGRITY";
            if (e instanceof StorageException storage) throw storage;
            if (e instanceof SQLException sql) throw database(sql);
            throw (RuntimeException) e;
        }
    }

    private VerifiedRun verifyActive(Snapshot verifiedInput) {
        try {
            Snapshot snapshot;
            Control control;
            List<SaveReceipt> receipts;
            try (Connection c = connect(active.database)) {
                c.setAutoCommit(false);
                active.plan.verify(c);
                control = verifiedControl(c);
                SnapshotRead read = verifiedRead(c, control);
                snapshot = read.snapshot();
                receipts = read.saves();
            }
            // Explicit recovery already verified the original input against its allocation before the cold database read.
            Snapshot original = verifiedInput == null ? codec.decode(readBounded(active.directory.resolve("input.json"))).snapshot()
                    : verifiedInput;
            // The cold read and each committed extension already verified active.initialInput.
            if (original != active.initialInput) verifyInitialBinding(control, snapshot, original);
            boolean acceptedInitial = false, acceptedFinal = false;
            Snapshot checkpoint = original;
            for (SaveReceipt receipt : receipts.stream().sorted(Comparator.comparingLong(SaveReceipt::revision)).toList()) {
                if (receipt.accepted()) {
                    Path file = checkedSavePath(receipt.fileKey());
                    var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    byte[] bytes = readBounded(file);
                    if (bytes.length != receipt.byteSize() || !CampaignJson.sha256(bytes).equals(receipt.rawDigest())) throw new StorageException("STORAGE_INTEGRITY", "Accepted save bytes are missing or changed");
                    Document document = codec.decode(bytes, checkpoint); Snapshot saved = document.snapshot();
                    long expectedEvents = snapshot.history().size() - control.revision() + receipt.revision();
                    if (!document.fileKey().equals(receipt.fileKey()) || !saved.campaignId().equals(snapshot.campaignId())
                            || !saved.domains().material().equals(snapshot.domains().material()) || !saved.name().equals(snapshot.name())
                            || saved.history().size() != expectedEvents || !HistorySequence.startsWith(snapshot.history(), saved.history()))
                        throw new StorageException("STORAGE_INTEGRITY", "Accepted checkpoint identity or history differs from its exact live-source revision");
                    cacheSummary(attrs, document, receipt.rawDigest());
                    checkpoint = saved;
                    if (receipt.purpose().equals("INITIAL")) acceptedInitial = true;
                    if (receipt.purpose().equals("FINAL")) acceptedFinal = true;
                }
            }
            if (control.firstSaved() != acceptedInitial || control.sealed() != acceptedFinal) throw new StorageException("STORAGE_INTEGRITY", "Execution/seal qualification differs from accepted checkpoint receipts");
            return new VerifiedRun(control, receipts);
        } catch (IOException e) { throw io("Post-commit full readback failed", e); }
        catch (SQLException e) { throw database(e); }
    }

    private void cleanupSealed() {
        Active sealed = active;
        try {
            SaveReceipt finalReceipt;
            try (Connection c = connect(sealed.database)) {
                c.setAutoCommit(false);
                Control control = verifiedControl(c);
                if (!control.sealed()) throw new StorageException("RUN_BLOCKED", "Only a verified sealed run may be cleaned");
                SnapshotRead read = verifiedRead(c, control);
                finalReceipt = read.saves().stream().filter(s -> s.accepted() && s.purpose().equals("FINAL")).findFirst().orElseThrow(() -> new StorageException("STORAGE_INTEGRITY", "No accepted final save"));
                byte[] finalBytes = readBounded(checkedSavePath(finalReceipt.fileKey()));
                Document finalDocument = codec.decode(finalBytes);
                if (!CampaignJson.sha256(finalBytes).equals(finalReceipt.rawDigest()) || !finalDocument.fileKey().equals(finalReceipt.fileKey()) || !finalDocument.snapshot().equals(read.snapshot())) throw new StorageException("STORAGE_INTEGRITY", "Accepted final save no longer equals the complete source");
            }
            JsonObject tombstone = new JsonObject(); tombstone.addProperty("runId", sealed.runId); tombstone.addProperty("fileKey", finalReceipt.fileKey()); tombstone.addProperty("rawDigest", finalReceipt.rawDigest()); tombstone.addProperty("revision", Long.toString(finalReceipt.revision()));
            Path cleanup = sealed.directory.resolve("cleanup.json");
            if (!Files.exists(cleanup, LinkOption.NOFOLLOW_LINKS)) { writeNewForced(cleanup, CampaignJson.canonical(tombstone)); forceDirectory(sealed.directory); }
            else if (!Arrays.equals(readBounded(cleanup), CampaignJson.canonical(tombstone))) throw new StorageException("STORAGE_INTEGRITY", "Cleanup marker differs from the exact final receipt");
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(sealed.directory)) {
                for (Path path : stream) {
                    if (!RUN_FILES.contains(path.getFileName().toString())) throw new StorageException("CLEANUP_BLOCKED", "Unknown file prevents exact sealed-run cleanup");
                    rejectUnsafeFile(path, false);
                }
            }
            for (String name : List.of("run.db-journal", "input.json", "allocation.json", "initialized.json", "database-started.json", "run.db")) {
                Path path = sealed.directory.resolve(name);
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { rejectUnsafeFile(path, false); Files.delete(path); }
            }
            forceDirectory(sealed.directory); sealed.close(); active = null;
            Files.delete(sealed.directory.resolve("run.lock"));
            Path tombstoneDirectory = runs.resolve(".cleanup-" + sealed.runId);
            if (Files.exists(tombstoneDirectory, LinkOption.NOFOLLOW_LINKS)) throw new StorageException("CLEANUP_BLOCKED", "Cleanup destination already exists");
            ManagedCampaignFiles.moveDirectory(sealed.directory, tombstoneDirectory); forceDirectory(runs);
            Files.delete(tombstoneDirectory.resolve("cleanup.json")); Files.delete(tombstoneDirectory); forceDirectory(runs);
        } catch (IOException | SQLException | RuntimeException e) {
            if (active != null) active.blocked = "CLEANUP";
            if (e instanceof StorageException storage) throw storage;
            throw new StorageException("CLEANUP_BLOCKED", "Final save is accepted; exact sealed-run cleanup remains pending", e);
        }
    }

    private CampaignView resumeCleanup(String runId, Path directory) throws IOException, SQLException {
        JsonObject marker = CampaignJson.read(readBounded(directory.resolve("cleanup.json")));
        CampaignJson.fields(marker, "runId", "fileKey", "rawDigest", "revision");
        if (!CampaignJson.string(marker, "runId").equals(runId)) throw new StorageException("STORAGE_INTEGRITY", "Cleanup run identity differs");
        String fileKey = CampaignJson.uuid(CampaignJson.string(marker, "fileKey"));
        byte[] bytes = readBounded(checkedSavePath(fileKey));
        if (!CampaignJson.sha256(bytes).equals(CampaignJson.string(marker, "rawDigest"))) throw new StorageException("STORAGE_INTEGRITY", "Cleanup's exact final artifact differs");
        Document finalDocument = codec.decode(bytes);
        if (!finalDocument.fileKey().equals(fileKey)) throw new StorageException("STORAGE_INTEGRITY", "Final artifact identity differs");
        StoragePlan plan = catalog.plan(Set.of("runtime"));
        if (active == null) active = lockRun(runId, directory, plan);
        active.plan = plan;
        active.blocked = "CLEANUP";
        long revision = CampaignJson.integer(marker, "revision");
        if (revision > finalDocument.snapshot().history().size()) throw new StorageException("STORAGE_INTEGRITY", "Cleanup revision exceeds its complete final history");
        if (Files.exists(active.database, LinkOption.NOFOLLOW_LINKS)) {
            try (Connection c = connect(active.database)) {
                c.setAutoCommit(false);
                active.plan.verify(c);
                Control control = verifiedControl(c);
                SnapshotRead read = verifiedRead(c, control);
                Snapshot current = read.snapshot();
                SaveReceipt receipt = read.saves().stream().filter(s -> s.accepted() && s.purpose().equals("FINAL") && s.fileKey().equals(fileKey)).findFirst().orElseThrow(() -> new StorageException("STORAGE_INTEGRITY", "Cleanup marker has no exact accepted FINAL receipt"));
                if (!control.sealed() || control.revision() != revision || receipt.revision() != revision || !receipt.rawDigest().equals(CampaignJson.string(marker, "rawDigest")) || !current.equals(finalDocument.snapshot())) throw new StorageException("STORAGE_INTEGRITY", "Existing database does not authorize this cleanup marker");
            }
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                if (!RUN_FILES.contains(file.getFileName().toString())) throw new StorageException("CLEANUP_BLOCKED", "Unknown file prevents exact sealed-run cleanup");
                rejectUnsafeFile(file, false);
            }
        }
        // The forced cleanup marker is written only after the accepted FINAL receipt and independent artifact verification.
        for (String name : List.of("run.db-journal", "input.json", "allocation.json", "initialized.json", "database-started.json", "run.db")) {
            Path path = directory.resolve(name);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { rejectUnsafeFile(path, false); Files.delete(path); }
        }
        forceDirectory(directory); active.close(); active = null;
        Files.deleteIfExists(directory.resolve("run.lock"));
        Path tombstoneDirectory = runs.resolve(".cleanup-" + runId);
        if (!directory.equals(tombstoneDirectory)) {
            if (Files.exists(tombstoneDirectory, LinkOption.NOFOLLOW_LINKS)) throw new StorageException("CLEANUP_BLOCKED", "Cleanup destination already exists");
            ManagedCampaignFiles.moveDirectory(directory, tombstoneDirectory); forceDirectory(runs);
        }
        Files.delete(tombstoneDirectory.resolve("cleanup.json")); Files.delete(tombstoneDirectory); forceDirectory(runs);
        Snapshot s = finalDocument.snapshot();
        return new CampaignView(s.campaignId(), s.name(), revision, 0, historyView(s), null,
                domainView(s.domains(), 0, new CampaignHistoryView.Feedback()));
    }

    @FunctionalInterface private interface Work<T> { T run(Connection connection) throws SQLException; }
    private <T> T transaction(Work<T> work) { return transaction(work, false); }
    private <T> T transaction(Work<T> work, boolean creating) {
        boolean committing = false, begun = false;
        try (Connection c = connect(active.database, creating)) {
            try {
                try (Statement s = c.createStatement()) { s.execute("BEGIN IMMEDIATE"); } begun = true;
                T result = work.run(c); committing = true;
                try (Statement s = c.createStatement()) { s.execute("COMMIT"); }
                begun = false; return result;
            } catch (SQLException | RuntimeException e) {
                if (committing) {
                    active.verified = null;
                    active.blocked = "UNKNOWN";
                    throw new StorageException("COMMIT_UNKNOWN", "Commit outcome requires exclusive explicit recovery", e);
                }
                if (begun) try (Statement s = c.createStatement()) { s.execute("ROLLBACK"); }
                catch (SQLException rollback) {
                    active.verified = null;
                    active.blocked = "UNKNOWN"; e.addSuppressed(rollback);
                    throw new StorageException("COMMIT_UNKNOWN", "Rollback could not be confirmed; explicit recovery is required", e);
                }
                if (e instanceof StorageException storage) throw storage;
                if (e instanceof SQLException sql) throw database(sql);
                throw e;
            }
        } catch (SQLException e) { active.verified = null; active.blocked = "UNKNOWN"; throw database(e); }
    }

    private Connection connect(Path database) throws SQLException { return connect(database, false); }
    private Connection connect(Path database, boolean creating) throws SQLException {
        try { ManagedCampaignFiles.database(database, creating); }
        catch (IOException e) { throw new SQLException("Unsafe SQLite database path", e); }
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=" + (creating ? "rwc" : "rw"));
        try (Statement s = c.createStatement()) {
            try { rejectUnsafeFile(database, false); } catch (IOException e) { throw new SQLException("Database privacy readback failed", e); }
            s.execute("PRAGMA busy_timeout=5000");
            try (ResultSet r = s.executeQuery("PRAGMA encoding")) { if (!r.next() || !"UTF-8".equals(r.getString(1))) throw new SQLException("SQLite UTF-8 encoding is required"); }
            try (ResultSet r = s.executeQuery("PRAGMA journal_mode=DELETE")) { if (!r.next() || !"delete".equalsIgnoreCase(r.getString(1))) throw new SQLException("SQLite rollback journal mode unavailable"); }
            s.execute("PRAGMA synchronous=EXTRA"); s.execute("PRAGMA foreign_keys=ON");
            try (ResultSet r = s.executeQuery("PRAGMA synchronous")) { if (!r.next() || r.getInt(1) != 3) throw new SQLException("SQLite EXTRA durability unavailable"); }
            try (ResultSet r = s.executeQuery("PRAGMA foreign_keys")) { if (!r.next() || r.getInt(1) != 1) throw new SQLException("SQLite foreign keys unavailable"); }
            return c;
        } catch (SQLException | RuntimeException | Error e) { try { c.close(); } catch (SQLException close) { e.addSuppressed(close); } throw e; }
    }

    private void requireSaveEpoch(long epoch) {
        try (Connection c = connect(active.database)) {
            if (repository.control(c).epoch() != epoch) throw new StorageException("STALE_EPOCH", "Refresh the current Host epoch");
        } catch (SQLException e) { throw database(e); }
    }
    private void ensureOpen() { if (closed) throw new StorageException("SERVICE_CLOSED", "Storage service is closed"); }
    private void ensureIdle() {
        ensureOpen(); if (active != null) throw new StorageException("RUN_EXISTS", "A run already owns this Host");
        try { if (!residualRuns().isEmpty()) throw new StorageException("RESIDUAL_RUN", "Explicitly recover the existing residual before opening or creating another run"); }
        catch (IOException e) { throw io("Cannot inspect residual runs", e); }
    }
    private void ensureActive(boolean writing) {
        ensureOpen(); if (active == null) throw new StorageException("NO_ACTIVE_RUN", "No run is active");
        if (writing && active.blocked != null) throw new StorageException("RUN_BLOCKED", "The run requires exact save completion or explicit recovery");
    }
    private Active lockRun(String runId, StoragePlan plan) throws IOException {
        return lockRun(runId, runs.resolve(runId), plan);
    }
    private Active lockRun(String runId, Path directory, StoragePlan plan) throws IOException {
        ManagedCampaignFiles.privateDirectory(directory);
        Path lockPath = directory.resolve("run.lock"); rejectUnsafeFile(lockPath, true);
        FileChannel channel = FileChannel.open(lockPath, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ManagedCampaignFiles.privateAttribute(lockPath, false));
        try {
            rejectUnsafeFile(lockPath, false);
            FileLock lock;
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException e) { throw new StorageException("RUN_LOCKED", "Residual run has another owner", e); }
            if (lock == null) throw new StorageException("RUN_LOCKED", "Residual run has another owner");
            return new Active(runId, directory, channel, lock, plan);
        } catch (IOException | RuntimeException | Error e) {
            try { channel.close(); } catch (IOException close) { e.addSuppressed(close); }
            throw e;
        }
    }
    private static OwnedLock acquireRootLock(Path root) throws IOException {
        // Do not open another channel for the same JVM-owned lock file: on some systems closing
        // that second channel releases the process's existing operating-system lock as well.
        if (!JVM_ROOT_OWNERS.add(root)) throw new StorageException("INSTANCE_LOCKED", "The managed storage root already has an owner in this JVM");
        FileChannel channel = null; FileLock lock = null;
        try {
            Path path = root.resolve("instance.lock"); rejectUnsafeFile(path, true);
            channel = FileChannel.open(path, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ManagedCampaignFiles.privateAttribute(path, false));
            rejectUnsafeFile(path, false);
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException e) { throw new StorageException("INSTANCE_LOCKED", "The managed storage root already has an owner", e); }
            if (lock == null) throw new StorageException("INSTANCE_LOCKED", "The managed storage root already has an owner");
            return new OwnedLock(channel, lock);
        } catch (IOException | RuntimeException | Error e) {
            try {
                if (lock != null) try { lock.release(); } catch (IOException | RuntimeException | Error release) { e.addSuppressed(release); }
                if (channel != null) try { channel.close(); } catch (IOException | RuntimeException | Error close) { e.addSuppressed(close); }
            } finally { JVM_ROOT_OWNERS.remove(root); }
            throw e;
        }
    }
    private static void releaseRootLock(Path root, OwnedLock ownership) throws IOException {
        try { ownership.lock().release(); }
        finally { try { ownership.channel().close(); } finally { JVM_ROOT_OWNERS.remove(root); } }
    }
    private List<String> residualRuns() throws IOException {
        List<String> ids = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(runs)) {
            for (Path path : stream) {
                rejectUnsafeDirectory(path); String name = path.getFileName().toString();
                String id = name.startsWith(".prepare-") ? preparation(path).runId() : name.startsWith(".cleanup-") ? name.substring(9) : name.startsWith(".discard-") ? name.substring(9) : name; CampaignJson.uuid(id);
                if (active == null || !active.runId.equals(id)) ids.add(id);
            }
        }
        if (new HashSet<>(ids).size() != ids.size()) throw new StorageException("STORAGE_INTEGRITY", "Multiple residual entries claim one run");
        Collections.sort(ids); return List.copyOf(ids);
    }
    private List<String> saveFiles(List<SaveReceipt> receipts) throws IOException {
        Set<String> pending = new HashSet<>();
        receipts.stream().filter(s -> !s.accepted()).forEach(s -> pending.add(s.fileKey()));
        List<String> ids = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(saves, "*.json")) {
            for (Path path : stream) {
                String name = path.getFileName().toString();
                String id = name.substring(0, name.length() - 5);
                try { CampaignJson.uuid(id); }
                catch (StorageException unrelated) { continue; }
                if (!pending.contains(id)) ids.add(id);
            }
        }
        Collections.sort(ids); return List.copyOf(ids);
    }
    private Path checkedSavePath(String fileKey) throws IOException {
        Path path = saves.resolve(CampaignJson.uuid(fileKey) + ".json"); rejectUnsafeFile(path, false); return path;
    }
    private static byte[] readBounded(Path path) throws IOException {
        rejectUnsafeFile(path, false);
        try (FileChannel c = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = c.size();
            if (size < 1 || size > CampaignJson.MAX_BYTES) throw new StorageException("INVALID_FILE", "File size outside the supported budget");
            ByteBuffer buffer = ByteBuffer.allocate((int) size);
            while (buffer.hasRemaining()) if (c.read(buffer) < 0) throw new EOFException("Truncated managed file");
            if (c.read(ByteBuffer.allocate(1)) != -1) throw new IOException("Managed file changed during reading");
            return buffer.array();
        }
    }
    private static void writeNewForced(Path path, byte[] bytes) throws IOException {
        rejectUnsafeFile(path, true);
        try (FileChannel c = FileChannel.open(path, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ManagedCampaignFiles.privateAttribute(path, false))) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) c.write(buffer); c.force(true);
        }
        rejectUnsafeFile(path, false);
    }
    private static void ensureDirectory(Path path) throws IOException { ManagedCampaignFiles.ensureDirectory(path); }
    private static void createPrivateDirectory(Path path) throws IOException { ManagedCampaignFiles.createDirectory(path); }
    private static void rejectUnsafeDirectory(Path path) throws IOException { ManagedCampaignFiles.directory(path); }
    private static void rejectUnsafeFile(Path path, boolean allowMissing) throws IOException { ManagedCampaignFiles.file(path, allowMissing); }
    private static void forceDirectory(Path directory) throws IOException { ManagedCampaignFiles.forceDirectory(directory); }
    private static String newId() { return UUID.randomUUID().toString(); }
    private static long nextEpoch(long prior) {
        long epoch; SecureRandom random = new SecureRandom();
        do { epoch = random.nextLong() & Long.MAX_VALUE; } while (epoch == 0 || epoch == prior); return epoch;
    }
    private static StorageException io(String message, IOException e) { return new StorageException("STORAGE_IO", message, e); }
    private static StorageException database(SQLException e) { return new StorageException("STORAGE_DATABASE", "SQLite operation failed; source material is retained", e); }

    /** Shutdown does not perform END, save, seal or data deletion. */
    @Override public synchronized void close() throws IOException {
        if (closed) return;
        listed = null;
        Throwable failure = null;
        if (active != null) try { active.close(); } catch (IOException | RuntimeException | Error e) { failure = e; }
        try { releaseRootLock(root, new OwnedLock(instanceChannel, instanceLock)); }
        catch (IOException | RuntimeException | Error e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        finally { closed = true; }
        if (failure instanceof IOException io) throw io;
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
    }
}
