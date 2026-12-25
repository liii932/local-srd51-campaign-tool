package com.dndtool.persistence.storage;

import com.dndtool.service.storage.CampaignDomainData.Root;
import com.dndtool.service.storage.CampaignDomainData.State;
import com.dndtool.service.storage.CampaignManualData;
import com.dndtool.service.storage.CampaignParticipationData;
import com.dndtool.service.storage.CampaignRuleFixtures;
import com.dndtool.service.storage.CampaignSpaceData;
import com.dndtool.service.storage.StorageException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CampaignDomainRepositoryTest {
    private final CampaignDomainRepository repository = new CampaignDomainRepository();
    private final StoragePlan plan = StorageSchemaCatalog.bundled().plan(Set.of("runtime"));

    @Test
    void coldReadAndProjectedVerificationCheckExactTextAndCompleteRows() throws Exception {
        State state = withCard();
        var expected = repository.project(state, null);
        try (Connection connection = initialize(state)) {
            assertEquals(state, repository.read(connection));
            repository.verify(connection, expected);

            for (String mutation : List.of(
                    "UPDATE manual_character SET name=CAST(X'FF' AS TEXT)",
                    "UPDATE manual_character SET document=replace(document,'�',CAST(X'FF' AS TEXT))",
                    "UPDATE manual_character SET document=document || ' '",
                    "DELETE FROM manual_character")) {
                execute(connection, "BEGIN IMMEDIATE");
                execute(connection, mutation);
                assertThrows(SQLException.class, () -> repository.read(connection), mutation);
                assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class,
                        () -> repository.verify(connection, expected), mutation).code());
                execute(connection, "ROLLBACK");
            }

            execute(connection, "BEGIN IMMEDIATE");
            execute(connection, "UPDATE scenes_world SET document=document || ' '");
            assertEquals("DOMAIN_DOCUMENT_NOT_CANONICAL", assertThrows(SQLException.class,
                    () -> repository.read(connection)).getMessage());
            assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class,
                    () -> repository.verify(connection, expected)).code());
            execute(connection, "ROLLBACK");
            repository.verify(connection, expected);
        }
    }

    @Test
    void differentialWriteChecksTriggerSideEffectsAndLeavesRollbackToCaller() throws Exception {
        State before = withCard();
        var manual = CampaignManualData.touch(before.manual(), before.manual().characters().getFirst().id());
        State after = new State(before.material(), before.characters(), before.combats(), before.nodes(), before.positions(),
                before.items(), before.roots(), manual, before.participation(), before.space());
        var original = repository.project(before, null);
        var updated = repository.project(after, original);

        try (Connection connection = initialize(before)) {
            execute(connection, "CREATE TRIGGER protect_rules BEFORE UPDATE ON rules_runtime_material"
                    + " BEGIN SELECT RAISE(ABORT, 'unexpected material write'); END");
            execute(connection, "CREATE TRIGGER corrupt_participation AFTER UPDATE ON manual_character"
                    + " BEGIN UPDATE participation_state SET document=document || ' '; END");
            execute(connection, "BEGIN IMMEDIATE");
            repository.applyChanges(connection, plan, original, updated);
            var mismatch = assertThrows(StorageException.class, () -> repository.verify(connection, updated));
            assertEquals("STORAGE_INTEGRITY", mismatch.code());
            assertEquals("DOMAIN_PROJECTION_MISMATCH: participation_state", mismatch.getCause().getMessage());
            execute(connection, "ROLLBACK");
            repository.verify(connection, original);

            execute(connection, "DROP TRIGGER corrupt_participation");
            execute(connection, "BEGIN IMMEDIATE");
            repository.applyChanges(connection, plan, original, updated);
            repository.verify(connection, updated);
            assertEquals(after, repository.read(connection));
            execute(connection, "ROLLBACK");
            assertEquals(before, repository.read(connection));
        }
    }

    @Test
    void candidateProjectionPreservesAuthoritativeReadbackOrderAndDecoderLimits() throws Exception {
        State state = withCard();
        var expected = repository.project(state, null);
        Root first = root(state, 1, List.of());
        Root second = root(state, 2, List.of());
        var outOfOrder = assertThrows(StorageException.class,
                () -> repository.project(withRoots(state, List.of(second, first)), expected));
        assertEquals("STORAGE_INTEGRITY", outOfOrder.code());

        Root oversized = root(state, 2, Collections.nCopies(100001, UUID.randomUUID()));
        var capacity = assertThrows(StorageException.class,
                () -> repository.project(withRoots(state, List.of(first, oversized)), expected));
        assertEquals("INVALID_FILE", capacity.code());

        try (Connection connection = initialize(withRoots(state, List.of(second, first)))) {
            assertEquals(List.of(first, second), repository.read(connection).roots());
        }
    }

    private static Root root(State state, long sequence, List<UUID> operations) {
        UUID subject = state.manual().characters().getFirst().id();
        var audit = CampaignSpaceData.Audit.between(state.space(), state.space(), List.of(), List.of(), "{}");
        return new Root(sequence, sequence - 1, UUID.randomUUID(), "manual-add", subject, "0".repeat(64), "", "", operations,
                null, CampaignParticipationData.Actor.dm(subject, null), audit, List.of());
    }

    private static State withRoots(State state, List<Root> roots) {
        return new State(state.material(), state.characters(), state.combats(), state.nodes(), state.positions(),
                state.items(), roots, state.manual(), state.participation(), state.space());
    }

    private static State withCard() {
        State empty = State.initial(CampaignRuleFixtures.rules().projection());
        var card = CampaignManualData.initial(UUID.randomUUID(), "�", "PC", "blank");
        var manual = new CampaignManualData.State(List.of(new CampaignManualData.ManualCharacter(card, card)));
        return new State(empty.material(), empty.characters(), empty.combats(), empty.nodes(), empty.positions(),
                empty.items(), empty.roots(), manual, empty.participation(), empty.space());
    }

    private Connection initialize(State state) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        try {
            execute(connection, "PRAGMA foreign_keys=ON");
            execute(connection, "BEGIN IMMEDIATE");
            plan.create(connection);
            repository.write(connection, state);
            execute(connection, "COMMIT");
            return connection;
        } catch (SQLException | RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }
}
