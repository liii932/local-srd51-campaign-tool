package com.dndtool.persistence.storage;

import com.dndtool.service.Schema2CombatHistory;

import com.dndtool.service.storage.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.function.Function;
import static com.dndtool.service.storage.CampaignDomainData.*;
import com.dndtool.service.storage.CampaignDomainData.Character;

/** Caller-owned transaction leaves for typed aggregates and independently checked relational projections. */
public final class CampaignDomainRepository {
    private static final List<String> TABLES = List.of("rules_runtime_material", "characters_runtime_character", "scenes_world", "scenes_space", "scenes_clock", "scenes_placement", "monsters_campaign", "combat_scene", "history_runtime_root",
            "resources_character", "equipment_instance", "spellcasting_book", "actions_frame", "effects_instance", "monsters_instance", "manual_character", "participation_state", "participation_member", "participation_control", "participation_share", "participation_exploration");
    private static final Set<String> AGGREGATES = Set.of("rules_runtime_material", "characters_runtime_character", "scenes_world",
            "combat_scene", "history_runtime_root", "participation_state");
    private static final int MAX_ROWS = 100000;

    /** Exact rows derived from an immutable domain state. Every read still verifies the actual database. */
    public static final class Projection {
        private final World world;
        private final Map<String, List<Row>> tables;
        private final Map<Object, byte[]> documents = new IdentityHashMap<>();

        private Projection(World world, Map<String, List<Row>> tables, Projection previous) {
            this.world = world;
            this.tables = tables;
            for (var table : tables.entrySet()) {
                boolean checkReadBack = previous != null && AGGREGATES.contains(table.getKey());
                for (var row : table.getValue()) {
                    Object document = row.document();
                    if (document != null) documents.computeIfAbsent(document, value -> {
                        byte[] retained = previous == null ? null : previous.documents.get(value);
                        return retained == null ? encodeDocument(value, checkReadBack) : retained;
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
            requireStoredOrder(state.roots(), Root::sequence, Comparator.naturalOrder());
        }
        World world = previous == null ? null : previous.world;
        if (world == null || world.nodes() != state.nodes() || world.positions() != state.positions()
                || world.items() != state.items() || world.manual() != state.manual() || world.space() != state.space())
            world = new World(state.nodes(), state.positions(), state.items(), state.manual(), state.space());
        var tables = leaves(state);
        tables.put("rules_runtime_material", List.of(singleton(state.material())));
        tables.put("scenes_world", List.of(singleton(world)));
        tables.put("participation_state", List.of(singleton(state.participation())));
        tables.put("characters_runtime_character", state.characters().stream().map(CampaignDomainRepository::character).toList());
        tables.put("combat_scene", state.combats().stream().map(CampaignDomainRepository::combat).toList());
        tables.put("history_runtime_root", state.roots().stream().map(CampaignDomainRepository::root).toList());
        return new Projection(world, tables, previous);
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

    private static byte[] encodeDocument(Object value, boolean checkReadBack) {
        byte[] bytes = CampaignDomainCodec.encode(value);
        if (checkReadBack) {
            Object decoded = CampaignDomainCodec.decode(bytes, value.getClass());
            if (!value.equals(decoded) || !Arrays.equals(bytes, CampaignDomainCodec.encode(decoded)))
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

    public State read(Connection connection) throws SQLException {
        Material material = singleton(connection, "rules_runtime_material", Material.class);
        World world = singleton(connection, "scenes_world", World.class);
        List<Character> characters = documents(connection, "characters_runtime_character", "character_id",
                Character.class, CampaignDomainRepository::character);
        List<Schema2CombatHistory.History> combats = documents(connection, "combat_scene", "combat_id",
                Schema2CombatHistory.History.class, CampaignDomainRepository::combat);
        List<Root> roots = documents(connection, "history_runtime_root", "sequence", Root.class, CampaignDomainRepository::root);
        var participation = singleton(connection, "participation_state", CampaignParticipationData.State.class);
        State state = new State(material, characters, combats, world.nodes(), world.positions(), world.items(), roots,
                world.manual(), participation, world.space());
        for (var entry : leaves(state).entrySet()) verifyRows(connection, entry.getKey(), entry.getValue(), CampaignDomainCodec::encode);
        return state;
    }

    private static <T> T singleton(Connection connection, String table, Class<T> type) throws SQLException {
        List<T> results = documents(connection, table, "singleton", type, CampaignDomainRepository::singleton);
        if (results.size() != 1) throw new SQLException("DOMAIN_SINGLETON_MISMATCH");
        return results.getFirst();
    }

    private static <T> List<T> documents(Connection connection, String table, String order, Class<T> type,
                                         Function<T, Row> rowFor) throws SQLException {
        List<T> result = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT *, typeof(document) FROM " + table + " ORDER BY " + order)) {
            int documentColumn = rows.getMetaData().getColumnCount() - 1;
            while (rows.next()) {
                byte[] bytes = documentBytes(rows, documentColumn, table);
                T value = CampaignDomainCodec.decode(bytes, type);
                if (value == null) throw new SQLException("DOMAIN_DOCUMENT_MISSING");
                if (!Arrays.equals(bytes, CampaignDomainCodec.encode(value))) throw new SQLException("DOMAIN_DOCUMENT_NOT_CANONICAL");
                if (!rowFor.apply(value).fields().equals(readFields(rows, documentColumn - 1, table))) throw mismatch(table);
                result.add(value);
                if (result.size() > MAX_ROWS) throw new SQLException("DOMAIN_ROW_BUDGET");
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
                if (++count > MAX_ROWS) throw new SQLException("DOMAIN_ROW_BUDGET");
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

    private static Row character(Character character) {
        var current = character.history().current();
        return new Row(character, character.id(), character.name(), character.kind(), character.active() ? 1L : 0L,
                current.version(), current.hitPoints(), current.maximumHitPoints());
    }

    private static Row combat(Schema2CombatHistory.History history) {
        var battle = history.current();
        return new Row(history, battle.combatId(), battle.status().name(), battle.version());
    }

    private static Row root(Root root) {
        return new Row(root, root.sequence(), root.operationId(), root.kind(), root.subjectId());
    }

    private static Map<String, List<Row>> leaves(State state) {
        Map<String, List<Row>> data = new LinkedHashMap<>();
        for (String table : TABLES) if (!AGGREGATES.contains(table)) data.put(table, new ArrayList<>());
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
