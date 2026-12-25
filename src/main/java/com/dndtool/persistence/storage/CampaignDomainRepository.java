package com.dndtool.persistence.storage;

import com.dndtool.service.HistorySequence;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatHistory;

import com.dndtool.service.storage.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import static com.dndtool.service.storage.CampaignDomainData.*;
import com.dndtool.service.storage.CampaignDomainData.Character;

/** Caller-owned transaction leaves for typed aggregates and independently checked relational projections. */
public final class CampaignDomainRepository {
    private static final List<String> TABLES = List.of("rules_runtime_material", "characters_runtime_character", "characters_runtime_event", "scenes_world", "scenes_space", "scenes_clock", "scenes_placement", "monsters_campaign", "combat_scene", "combat_archive", "combat_event", "history_runtime_volume", "history_runtime_root",
            "history_runtime_head", "resources_character", "equipment_instance", "spellcasting_book", "actions_frame", "effects_instance", "monsters_instance", "manual_character", "participation_state", "participation_member", "participation_control", "participation_share", "participation_exploration");
    private static final Set<String> AGGREGATES = Set.of("rules_runtime_material", "characters_runtime_character", "characters_runtime_event", "scenes_world",
            "combat_scene", "combat_archive", "combat_event", "history_runtime_volume", "history_runtime_root", "participation_state");
    private static final int MAX_ROWS = 100000;

    /** Exact rows derived from an immutable domain state. Every read still verifies the actual database. */
    public static final class Projection {
        private final World world;
        private final Map<String, List<Row>> tables;
        private final Map<Schema2CombatHistory.History, SceneState> scenes;
        private final Map<Character, CharacterState> characters;
        private final Map<Object, byte[]> documents;
        private final Map<Schema2CombatHistory.Event, SceneEventArchive.Block> archive = new IdentityHashMap<>();

        private Projection(World world, Map<String, List<Row>> tables,
                Map<Character, CharacterState> characters, Map<Schema2CombatHistory.History, SceneState> scenes, Projection previous,
                Map<Object, byte[]> documents) {
            this.documents = documents;
            this.characters = characters;
            this.scenes = scenes;
            this.world = world;
            this.tables = tables;
            Map<UUID, Schema2CharacterRuntime.History> histories = characterHistories(characters.keySet());
            for (var table : tables.entrySet()) {
                boolean checkReadBack = previous != null && AGGREGATES.contains(table.getKey());
                for (var row : table.getValue()) {
                    Object document = row.document();
                    if (document instanceof SceneEventArchive.Block block) {
                        archive.put(block.events().getFirst(), block);
                        documents.put(block, block.bytes());
                        continue;
                    }
                    if (document != null) documents.computeIfAbsent(document, value -> {
                        byte[] retained = previous == null ? null : previous.documents.get(value);
                        return retained == null ? encodeDocument(value, checkReadBack, histories) : retained;
                    });
                }
            }
        }
    }

    private record Row(List<Object> fields, Object document) {
        private Row(Object document, Object... fields) { this(Arrays.asList(fields), document); }
        private int width() { return fields.size() + (document == null ? 0 : 1); }
    }

    /** Pass a previous projection for a command candidate, or null for an already decoded baseline. */
    public Projection project(State state, Projection previous) {
        if (previous != null) {
            requireStoredOrder(state.characters(), Character::id, Schema2CombatHistory.UUID_ORDER);
            requireStoredOrder(state.combats(), history -> history.current().combatId(), Schema2CombatHistory.UUID_ORDER);
            requireStoredOrder(HistorySequence.active(state.roots()), Root::sequence, Comparator.naturalOrder());
        }
        World world = previous == null ? null : previous.world;
        if (world == null || world.nodes() != state.nodes() || world.positions() != state.positions()
                || world.items() != state.items() || world.manual() != state.manual() || world.space() != state.space())
            world = new World(state.nodes(), state.positions(), state.items(), state.manual(), state.space());
        var tables = leaves(state);
        tables.put("rules_runtime_material", List.of(singleton(state.material())));
        tables.put("scenes_world", List.of(singleton(world)));
        tables.put("participation_state", List.of(singleton(state.participation())));
        var characters = new IdentityHashMap<Character, CharacterState>();
        List<Row> cards = new ArrayList<>(), changes = new ArrayList<>();
        for (var card : state.characters()) {
            var header = previous == null ? null : previous.characters.get(card);
            if (header == null) header = new CharacterState(card.name(), card.kind(), card.active(),
                    card.initial(), card.history().current());
            characters.put(card, header);
            cards.add(character(header));
            for (var event : HistorySequence.active(card.history().events())) changes.add(characterEvent(event));
        }
        tables.put("characters_runtime_character", cards);
        tables.put("characters_runtime_event", changes);
        var scenes = new IdentityHashMap<Schema2CombatHistory.History, SceneState>();
        List<Row> headers = new ArrayList<>(), events = new ArrayList<>(), archive = new ArrayList<>();
        var histories = characterHistories(state.characters());
        var documents = new IdentityHashMap<Object, byte[]>();
        for (var history : state.combats()) {
            var header = previous == null ? null : previous.scenes.get(history);
            if (header == null) header = new SceneState(history.current(), history.members());
            scenes.put(history, header);
            headers.add(combat(header));
            var layout = SceneEventArchive.split(history, previous == null ? Map.of() : previous.archive,
                    event -> documents.computeIfAbsent(event, key -> {
                        byte[] retained = previous == null ? null : previous.documents.get(key);
                        return retained != null ? retained : encodeDocument(key, previous != null, histories);
                    }));
            for (var block : layout.archive()) {
                archive.add(archived(block));
                block.events().forEach(documents::remove);
            }
            for (var event : layout.live()) events.add(combatEvent(event));
        }
        tables.put("combat_scene", headers);
        tables.put("combat_archive", archive);
        tables.put("combat_event", events);
        tables.put("history_runtime_volume", CampaignJournal.volumes(state.roots()).stream().map(CampaignDomainRepository::volume).toList());
        tables.put("history_runtime_root", HistorySequence.active(state.roots()).stream().map(CampaignDomainRepository::root).toList());
        return new Projection(world, tables, characters, scenes, previous, documents);
    }

    private static <T, K> void requireStoredOrder(List<T> documents, Function<T, K> key, Comparator<K> order) {
        K previous = null;
        for (T document : documents) {
            K current = key.apply(document);
            if (previous != null && order.compare(previous, current) >= 0)
                throw new StorageException("STORAGE_INTEGRITY", "Domain document order differs from SQLite readback order");
            previous = current;
        }
    }

    private static Map<UUID, Schema2CharacterRuntime.History> characterHistories(Collection<Character> cards) {
        var histories = new HashMap<UUID, Schema2CharacterRuntime.History>();
        for (var card : cards) histories.put(card.id(), card.history());
        return histories;
    }

    private static byte[] encodeDocument(Object value, boolean checkReadBack,
            Map<UUID, Schema2CharacterRuntime.History> characters) {
        boolean event = value instanceof Schema2CharacterRuntime.Event || value instanceof Schema2CombatHistory.Event;
        byte[] bytes = event ? CampaignEventDocument.encode(value) : CampaignDomainCodec.encode(value);
        if (checkReadBack) {
            Object decoded = event ? CampaignEventDocument.decode(bytes, value.getClass(),
                    value instanceof Schema2CharacterRuntime.Event e ? e.before() : ((Schema2CombatHistory.Event) value).before(),
                    characters) : CampaignDomainCodec.decode(bytes, value.getClass());
            if (!value.equals(decoded))
                throw new StorageException("STORAGE_INTEGRITY", "Domain document does not round-trip exactly");
        }
        return bytes;
    }

    public Projection write(Connection connection, State state) throws SQLException {
        // CampaignStorageService owns an explicit SQLite BEGIN IMMEDIATE. Xerial's
        // JDBC autoCommit flag does not reflect a transaction begun with SQL.
        Projection expected = project(state, null);
        for (String table : TABLES.reversed()) try (Statement statement = connection.createStatement()) { statement.executeUpdate("DELETE FROM " + table); }
        for (String table : TABLES) insert(connection, table, expected.tables.get(table), expected, "");
        return expected;
    }

    private record RemovedRows(StorageSchemaCatalog.Table table, Set<List<Object>> keys) { }

    /** Update parents before their children and retire obsolete children before their parents. */
    public void applyChanges(Connection connection, StoragePlan plan, Projection before, Projection after) throws SQLException {
        List<RemovedRows> removed = new ArrayList<>();
        for (var table : plan.tables()) {
            var oldRows = before.tables.get(table.name());
            var newRows = after.tables.get(table.name());
            if (oldRows == null || oldRows.isEmpty() && newRows.isEmpty()) continue;
            var columns = table.columns().stream().map(StorageSchemaCatalog.Column::name).toList();
            var keyIndices = table.primaryKey().stream().map(columns::indexOf).toList();
            Map<List<Object>, Row> remaining = new LinkedHashMap<>();
            for (var row : oldRows) remaining.put(keyIndices.stream().map(row.fields()::get).toList(), row);
            List<Row> changed = new ArrayList<>();
            for (var row : newRows) {
                var prior = remaining.remove(keyIndices.stream().map(row.fields()::get).toList());
                if (prior == null || !row.fields().equals(prior.fields())
                        || !Arrays.equals(after.documents.get(row.document()), before.documents.get(prior.document()))) changed.add(row);
            }
            if (!changed.isEmpty()) {
                var assignments = columns.stream().filter(column -> !table.primaryKey().contains(column))
                        .map(SqliteSchemaCompiler::quote).map(name -> name + " = excluded." + name).toList();
                String conflict = " ON CONFLICT (" + SqliteSchemaCompiler.columns(table.primaryKey())
                        + ") DO UPDATE SET " + String.join(", ", assignments);
                insert(connection, table.name(), changed, after, conflict);
            }
            if (!remaining.isEmpty()) removed.add(new RemovedRows(table, remaining.keySet()));
        }
        for (var obsolete : removed.reversed()) {
            var table = obsolete.table();
            var predicates = table.primaryKey().stream().map(key -> SqliteSchemaCompiler.quote(key) + " = ?").toList();
            String sql = "DELETE FROM " + SqliteSchemaCompiler.quote(table.name()) + " WHERE " + String.join(" AND ", predicates);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                for (var key : obsolete.keys()) {
                    bind(statement, key);
                    if (statement.executeUpdate() != 1) throw new SQLException("DOMAIN_DELETE_COUNT");
                }
            }
        }
    }

    private static void insert(Connection connection, String table, List<Row> rows, Projection projection, String conflict) throws SQLException {
        if (rows.isEmpty()) return;
        String placeholders = String.join(",", Collections.nCopies(rows.getFirst().width(), "?"));
        String sql = "INSERT INTO " + SqliteSchemaCompiler.quote(table) + " VALUES (" + placeholders + ")" + conflict;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (var row : rows) {
                bind(statement, row.fields());
                if (row.document() != null) statement.setString(row.width(),
                        new String(projection.documents.get(row.document()), StandardCharsets.UTF_8));
                if (statement.executeUpdate() != 1) throw new SQLException("DOMAIN_INSERT_COUNT");
            }
        }
    }

    private static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (value instanceof UUID uuid) statement.setBytes(i + 1, CampaignRepository.uuid(uuid.toString()));
            else statement.setObject(i + 1, value);
        }
    }

    /** Compare every physical row with values from an already validated state. */
    public void verify(Connection connection, Projection expected) throws SQLException {
        try {
            for (String table : TABLES) verifyRows(connection, table, expected.tables.get(table), expected.documents::get);
        } catch (ProjectionMismatch | StorageException mismatch) {
            throw new StorageException("STORAGE_INTEGRITY", "Stored domain projection differs", mismatch);
        }
    }

    record VerifiedProjection(State state, Projection projection) { }

    /** Every run, including one with no sealed volumes yet, has the same authoritative replay path. */
    VerifiedProjection read(Connection connection, CampaignRepository.Control control) throws SQLException {
        try {
            return replay(connection, control, volumes(connection));
        } catch (ProjectionMismatch | StorageException invalid) {
            throw new StorageException("STORAGE_INTEGRITY", "Stored history or domain projection differs", invalid);
        }
    }

    private static List<Volume> volumes(Connection connection) throws SQLException {
        return documents(connection, "history_runtime_volume", "first_sequence", Volume.class, CampaignDomainRepository::volume);
    }

    private VerifiedProjection replay(Connection connection, CampaignRepository.Control control, List<Volume> volumes)
            throws SQLException {
        var material = singleton(connection, "rules_runtime_material", Material.class);
        var roots = documents(connection, "history_runtime_root", "sequence", Root.class, CampaignDomainRepository::root);
        return CampaignDomainValidation.restoreLocal(control.campaignId(), control.name(), material, volumes, roots, state -> {
            var projection = project(state, null);
            verify(connection, projection);
            return new VerifiedProjection(state, projection);
        });
    }

    /** Standalone projection inspection can also read tables without a run or command receipts. */
    public State read(Connection connection) throws SQLException {
        try {
            var volumes = volumes(connection);
            if (!volumes.isEmpty()) return replay(connection, new CampaignRepository().control(connection), volumes).state();
            return readProjection(connection);
        } catch (StorageException invalid) {
            throw new SQLException("DOMAIN_PROJECTION_MISMATCH", invalid);
        }
    }

    private static State readProjection(Connection connection) throws SQLException {
        Material material = singleton(connection, "rules_runtime_material", Material.class);
        var roots = documents(connection, "history_runtime_root", "sequence", Root.class, CampaignDomainRepository::root);
        World world = singleton(connection, "scenes_world", World.class);
        List<Character> characters = readCharacters(connection);
        List<Schema2CombatHistory.History> combats = readCombats(connection, characterHistories(characters));
        var participation = singleton(connection, "participation_state", CampaignParticipationData.State.class);
        State state = new State(material, characters, combats, world.nodes(), world.positions(), world.items(), roots,
                world.manual(), participation, world.space());
        for (var entry : leaves(state).entrySet()) verifyRows(connection, entry.getKey(), entry.getValue(), CampaignDomainCodec::encode);
        return state;
    }

    private static <T> T singleton(Connection connection, String table, Class<T> type) throws SQLException {
        List<T> results = documents(connection, table, "singleton", type, CampaignDomainRepository::singleton);
        if (results.size() != 1) throw new ProjectionMismatch("DOMAIN_SINGLETON_MISMATCH");
        return results.getFirst();
    }

    private static <T> List<T> documents(Connection connection, String table, String order, Class<T> type,
                                         Function<T, Row> rowFor) throws SQLException {
        return documents(connection, table, order, type, rowFor, Map.of());
    }

    private static <T> List<T> documents(Connection connection, String table, String order, Class<T> type,
            Function<T, Row> rowFor, Map<UUID, Schema2CharacterRuntime.History> characters) throws SQLException {
        List<T> result = new ArrayList<>();
        boolean event = type == Schema2CharacterRuntime.Event.class;
        long historyBytes = 0;
        Object prior = null;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT *, typeof(document) FROM " + table + " ORDER BY " + order)) {
            int documentColumn = rows.getMetaData().getColumnCount() - 1;
            while (rows.next()) {
                byte[] bytes = documentBytes(rows, documentColumn, table);
                if ((type == Volume.class || type == Root.class) && (historyBytes += bytes.length) > CampaignJson.MAX_BYTES)
                    throw mismatch(table);
                T value;
                if (event) {
                    try {
                        value = CampaignEventDocument.decode(bytes, type, rows.getLong("version") == 0 ? null : prior, characters);
                        prior = ((Schema2CharacterRuntime.Event) value).after();
                    } catch (StorageException invalid) {
                        throw mismatch(table);
                    }
                } else value = CampaignDomainCodec.decode(bytes, type);
                if (value == null) throw new ProjectionMismatch("DOMAIN_DOCUMENT_MISSING");
                if (!Arrays.equals(bytes, encodeDocument(value, false, characters))) throw new ProjectionMismatch("DOMAIN_DOCUMENT_NOT_CANONICAL");
                if (!rowFor.apply(value).fields().equals(readFields(rows, documentColumn - 1, table))) throw mismatch(table);
                result.add(value);
                if (result.size() > MAX_ROWS) throw new ProjectionMismatch("DOMAIN_ROW_BUDGET");
            }
        }
        return List.copyOf(result);
    }

    private static void verifyRows(Connection connection, String table, List<Row> expected,
                                   Function<Object, byte[]> encode) throws SQLException {
        if (expected.size() > MAX_ROWS) throw new ProjectionMismatch("DOMAIN_ROW_BUDGET");
        boolean hasDocument = !expected.isEmpty() && expected.getFirst().document() != null;
        String query = (hasDocument ? "SELECT *, typeof(document) FROM " : "SELECT * FROM ") + table;
        Map<List<Object>, Row> remaining = new HashMap<>();
        for (Row row : expected) if (remaining.put(row.fields(), row) != null) throw mismatch(table);
        try (Statement statement = connection.createStatement(); ResultSet results = statement.executeQuery(query)) {
            int columns = results.getMetaData().getColumnCount();
            int fields = hasDocument ? columns - 2 : columns;
            int count = 0;
            while (results.next()) {
                if (++count > MAX_ROWS) throw new ProjectionMismatch("DOMAIN_ROW_BUDGET");
                Row row = remaining.remove(readFields(results, fields, table));
                if (row == null || hasDocument && !Arrays.equals(documentBytes(results, fields + 1, table), encode.apply(row.document())))
                    throw mismatch(table);
            }
        }
        if (!remaining.isEmpty()) throw mismatch(table);
    }

    private static byte[] documentBytes(ResultSet results, int column, String table) throws SQLException {
        byte[] bytes = results.getBytes(column);
        if (bytes == null) throw new ProjectionMismatch("DOMAIN_DOCUMENT_MISSING");
        if (!"text".equals(results.getString(column + 1))) throw mismatch(table);
        return bytes;
    }

    private static List<Object> readFields(ResultSet results, int count, String table) throws SQLException {
        List<Object> fields = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            Object value = results.getObject(i);
            if (value instanceof byte[] bytes) value = UUID.fromString(CampaignRepository.uuid(bytes));
            else if (value instanceof Integer number) value = number.longValue();
            else if (value instanceof String text && text.indexOf('\uFFFD') >= 0
                    && !Arrays.equals(results.getBytes(i), text.getBytes(StandardCharsets.UTF_8))) throw mismatch(table);
            fields.add(value);
        }
        return fields;
    }

    private static final class ProjectionMismatch extends SQLException {
        private ProjectionMismatch(String message) { super(message); }
    }

    private static ProjectionMismatch mismatch(String table) { return new ProjectionMismatch("DOMAIN_PROJECTION_MISMATCH: " + table); }
    private static Row singleton(Object document) { return new Row(document, 1L); }

    private static Row character(CharacterState character) {
        var current = character.current();
        return new Row(character, current.characterId(), character.name(), character.kind(), character.active() ? 1L : 0L,
                current.version(), current.hitPoints(), current.maximumHitPoints());
    }

    private static Row characterEvent(Schema2CharacterRuntime.Event event) {
        if (event.after() == null) throw CampaignJson.bad("Missing character outcome");
        return new Row(event, event.after().characterId(), event.after().version(), event.operationId());
    }

    private static List<Character> readCharacters(Connection connection) throws SQLException {
        var headers = documents(connection, "characters_runtime_character", "character_id",
                CharacterState.class, CampaignDomainRepository::character);
        var events = documents(connection, "characters_runtime_event", "character_id, version",
                Schema2CharacterRuntime.Event.class, CampaignDomainRepository::characterEvent);
        var result = new ArrayList<Character>();
        int cursor = 0;
        for (var header : headers) {
            var current = header.current();
            if (!Schema2CharacterRuntime.versionFits(current.version(), 0)) throw mismatch("characters_runtime_character");
            var history = readChain("characters_runtime_event", events, cursor, current, Schema2CharacterRuntime.State::characterId,
                    Schema2CharacterRuntime.State::version, Schema2CharacterRuntime.Event::before, Schema2CharacterRuntime.Event::after);
            cursor += history.size();
            result.add(new Character(header.name(), header.kind(), header.active(), header.initial(),
                    new Schema2CharacterRuntime.History(current, history)));
        }
        if (cursor != events.size()) throw mismatch("characters_runtime_event");
        return List.copyOf(result);
    }

    private static Row combat(SceneState header) {
        var battle = header.current();
        return new Row(header, battle.combatId(), battle.status().name(), battle.version());
    }

    private static Row combatEvent(Schema2CombatHistory.Event event) {
        if (event.resolution() == null || event.after() == null) throw CampaignJson.bad("Missing scene outcome");
        return new Row(event, event.after().combatId(), event.after().version(), event.operationId());
    }

    private static Row archived(SceneEventArchive.Block block) {
        var first = block.events().getFirst().after();
        return new Row(block, first.combatId(), first.version(), block.events().getLast().after().version(), block.rows());
    }

    private static List<Schema2CombatHistory.History> readCombats(Connection connection,
            Map<UUID, Schema2CharacterRuntime.History> characters) throws SQLException {
        var headers = documents(connection, "combat_scene", "combat_id", SceneState.class, CampaignDomainRepository::combat);
        var events = new ArrayList<Schema2CombatHistory.Event>();
        var documents = new IdentityHashMap<Schema2CombatHistory.Event, byte[]>();
        var archive = new ArrayList<Row>();
        // One ordered stream across both tables. Local versions, not row numbers, link predecessors.
        String query = """
                SELECT combat_id, first_version, last_version, child_rows, NULL AS operation_id, document, typeof(document)
                FROM combat_archive
                UNION ALL
                SELECT combat_id, version, version, NULL, operation_id, document, typeof(document)
                FROM combat_event ORDER BY 1, 2
                """;
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(query)) {
            while (rows.next()) {
                boolean sealed = rows.getObject(4) != null;
                String table = sealed ? "combat_archive" : "combat_event";
                byte[] data = documentBytes(rows, 6, table);
                long first = rows.getLong(2), last = rows.getLong(3);
                if (first < 0 || last < first || last >= MAX_ROWS || last - first >= SceneEventArchive.PAGE_EVENTS
                        || data.length > CampaignJson.MAX_BYTES || last > first && data.length > SceneEventArchive.PAGE_BYTES)
                    throw mismatch(table);
                if (sealed) archive.add(new Row(data, readFields(rows, 4, table).toArray()));
                int start = 0;
                for (long version = first; version <= last; version++) {
                    int end = start;
                    while (end < data.length && data[end] != '\n') end++;
                    if (end == start || (version == last) != (end == data.length) || events.size() >= MAX_ROWS)
                        throw mismatch(table);
                    byte[] bytes = first == last ? data : Arrays.copyOfRange(data, start, end);
                    var before = version == 0 || events.isEmpty() ? null : events.getLast().after();
                    try {
                        var event = CampaignEventDocument.decode(bytes, Schema2CombatHistory.Event.class, before, characters);
                        if (event == null || event.after() == null || event.after().version() != version
                                || !event.after().combatId().toString().equals(CampaignRepository.uuid(rows.getBytes(1)))
                                || !sealed && !event.operationId().toString().equals(CampaignRepository.uuid(rows.getBytes(5)))
                                || !Arrays.equals(bytes, CampaignEventDocument.encode(event))) throw mismatch(table);
                        events.add(event);
                        documents.put(event, bytes);
                    } catch (StorageException | IllegalArgumentException invalid) {
                        throw mismatch(table);
                    }
                    start = end + 1;
                }
            }
        }
        var result = new ArrayList<Schema2CombatHistory.History>();
        int cursor = 0, blockIndex = 0;
        for (var header : headers) {
            var battle = header.current();
            if (!Schema2CombatHistory.versionFits(battle.version(), 0)) throw mismatch("combat_scene");
            var history = readChain("combat_event", events, cursor, battle, state -> state.combatId(), state -> state.version(),
                    Schema2CombatHistory.Event::before, Schema2CombatHistory.Event::after);
            cursor += history.size();
            var chain = new Schema2CombatHistory.History(battle, header.members(), history);
            // Equivalent events in the wrong partition, re-cut blocks or falsified costs are corruption.
            for (var block : SceneEventArchive.split(chain, Map.of(), documents::get).archive()) {
                if (blockIndex == archive.size()) throw mismatch("combat_archive");
                var stored = archive.get(blockIndex++);
                if (!stored.fields().equals(archived(block).fields())
                        || !Arrays.equals((byte[]) stored.document(), block.bytes())) throw mismatch("combat_archive");
            }
            result.add(chain);
        }
        if (cursor != events.size() || blockIndex != archive.size()) throw mismatch("combat_event");
        return List.copyOf(result);
    }

    /** Both projections are ordered by owner and zero-based local version. No gap or extra tail is valid. */
    private static <S, E> List<E> readChain(String table, List<E> events, int start, S current,
            Function<S, UUID> owner, ToLongFunction<S> version, Function<E, S> before, Function<E, S> after)
            throws ProjectionMismatch {
        UUID id = owner.apply(current);
        S previous = null;
        int cursor = start;
        long last = version.applyAsLong(current);
        for (long expected = 0; expected <= last; expected++) {
            if (cursor == events.size()) throw mismatch(table);
            E event = events.get(cursor++);
            S next = after.apply(event);
            if (!id.equals(owner.apply(next)) || version.applyAsLong(next) != expected
                    || !Objects.equals(previous, before.apply(event))) throw mismatch(table);
            previous = next;
        }
        if (!current.equals(previous)) throw mismatch(table);
        return events.subList(start, cursor);
    }

    private static Row volume(Volume volume) {
        return new Row(volume, (long) volume.first(), (long) volume.last());
    }

    private static Row root(Root root) {
        return new Row(root, root.sequence(), root.operationId(), root.kind(), root.subjectId());
    }

    private static Map<String, List<Row>> leaves(State state) {
        Map<String, List<Row>> data = new LinkedHashMap<>();
        for (String table : TABLES) if (!AGGREGATES.contains(table)) data.put(table, new ArrayList<>());
        add(data, "history_runtime_head", null, 1L, (long) state.roots().size(), CampaignJournal.checkpoint(state));
        for (var scene : state.space().scenes()) add(data, "scenes_space", scene, scene.id(), scene.nodeId(), scene.resolution(), scene.mode(), scene.version());
        for (var clock : state.space().clocks()) add(data, "scenes_clock", null, clock.space().kind(), clock.space().id(), clock.second(), clock.version());
        for (var position : state.positions()) add(data, "scenes_placement", position, position.characterId(), position.space().kind(), position.space().id(), position.version());
        for (var monster : state.space().monsters()) add(data, "monsters_campaign", monster, monster.id(), (long) monster.hitPoints(), monster.version());
        for (var member : state.participation().members()) add(data, "participation_member", member, member.id(), member.active() ? 1L : 0L, member.version());
        for (var control : state.participation().controls()) add(data, "participation_control", control, control.characterId(), control.memberId(), control.version());
        for (var share : state.participation().shares()) add(data, "participation_share", share, share.id(), share.subjectId(), share.active() ? 1L : 0L, share.version());
        for (var permission : state.participation().exploration()) add(data, "participation_exploration", permission, permission.characterId(), permission.active() ? 1L : 0L, permission.version());
        for (var character : state.manual().characters()) {
            var current = character.current();
            add(data, "manual_character", character, current.id(), current.name(), current.kind(), current.active() ? 1L : 0L, current.version());
        }
        for (Character character : state.characters()) {
            var c = character.history().current(); UUID id = character.id();
            for (var r : c.resources()) add(data, "resources_character", null, id, r.identity().moduleKey() + ":" + r.identity().ruleType() + ":" + r.identity().ruleKey(), r.current(), r.maximum(), r.unlimited() ? 1L : 0L);
            for (var item : c.equipment()) add(data, "equipment_instance", item, item.itemId(), id, item.location());
            if (c.spellbook() != null) add(data, "spellcasting_book", c.spellbook(), id);
        }
        for (var history : state.combats()) {
            var battle = history.current(); UUID id = battle.combatId();
            for (var flow : battle.flows()) for (var frame : flow.frames()) add(data, "actions_frame", frame, frame.frameKey(), id, frame.status().name());
            for (var effect : battle.ongoingEffects()) add(data, "effects_instance", effect, effect.effectKey(), id, effect.status().name());
            for (var monster : battle.monsters()) add(data, "monsters_instance", monster, monster.monsterId(), id, (long) monster.hitPoints());
        }
        return data;
    }

    private static void add(Map<String, List<Row>> rows, String table, Object document, Object... fields) {
        rows.get(table).add(new Row(document, fields));
    }
}
