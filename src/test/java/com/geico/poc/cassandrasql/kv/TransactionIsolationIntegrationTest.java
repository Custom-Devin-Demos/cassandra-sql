package com.geico.poc.cassandrasql.kv;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import org.junit.jupiter.api.*;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for transaction isolation in KV (Percolator-style) mode.
 *
 * <p>Focus areas:
 * <ul>
 *   <li>Rollback semantics: BEGIN -&gt; INSERT/UPDATE -&gt; ROLLBACK leaves no changes,
 *       rollback of multiple statements, rollback of an UPDATE restores the prior value.</li>
 *   <li>Commit durability: BEGIN -&gt; writes -&gt; COMMIT persists changes that are visible
 *       to a brand new connection.</li>
 *   <li>Read-your-own-writes within a single transaction (same connection only).</li>
 *   <li>Read consistency / isolation: uncommitted writes made inside one connection's open
 *       transaction are NOT visible to other connections (no dirty reads), and a transaction
 *       that has already taken its read snapshot does not observe writes another connection
 *       commits afterwards (snapshot isolation / repeatable read).</li>
 * </ul>
 *
 * <p>Supported-vs-unsupported determinations are inferred from the existing transaction tests
 * in this package (PercolatorTransactionTest, TransactionCorrectnessTest, TransactionAtomicityTest,
 * TransactionSafetyTest) and from the Percolator coordinator implementation. Behaviors that those
 * tests assert directly are asserted directly here; behaviors the existing tests treat as not-yet
 * guaranteed (notably read-your-own-writes of buffered writes) use the repo's graceful-assertion
 * pattern so the test documents the actual behavior without hard-failing on a correct cluster.
 *
 * <p>NOTE: This environment only has stable {@code cassandra:5.0} (no Accord / no
 * {@code transactional_mode='full'}), so these tests are compile-verified only and are meant to
 * run against a real Accord-enabled cluster. All tables use the {@code txniso_} prefix.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class TransactionIsolationIntegrationTest extends KvTestBase {

    private String accounts;

    /** Connection ids opened during a test so they can be explicitly rolled back. */
    private final List<String> openConnections = new ArrayList<>();

    @BeforeEach
    public void setUpFixture() throws Exception {
        accounts = uniqueTableName("txniso_accounts");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + accounts + " (id INT PRIMARY KEY, balance INT, name TEXT)");
        assertNull(create.getError(), "fixture table creation should succeed: " + create.getError());

        // Deterministic fixture rows (auto-commit inserts).
        assertNull(queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (1, 100, 'Alice')").getError(),
            "fixture insert id=1 should succeed");
        assertNull(queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (2, 200, 'Bob')").getError(),
            "fixture insert id=2 should succeed");
        assertNull(queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (3, 300, 'Carol')").getError(),
            "fixture insert id=3 should succeed");

        // Small delay for schema/data propagation, consistent with the existing tests.
        Thread.sleep(100);
    }

    @AfterEach
    public void rollbackOpenConnections() {
        // Be explicit: roll back every transaction this test opened. KvTestBase only rolls back
        // a single fresh connection id, which never matches the ids we create here.
        for (String connId : openConnections) {
            try {
                queryService.execute("ROLLBACK", connId);
            } catch (Exception ignored) {
                // No active transaction on this connection - fine.
            }
        }
        openConnections.clear();
    }

    /** Create and track a unique connection id representing an independent session. */
    private String newConnection(String label) {
        String connId = "txniso-" + label + "-" + System.nanoTime();
        openConnections.add(connId);
        return connId;
    }

    private int balanceOf(int id) throws Exception {
        return balanceOf(id, null);
    }

    private int balanceOf(int id, String connId) throws Exception {
        QueryResponse r = connId == null
            ? queryService.execute("SELECT * FROM " + accounts + " WHERE id = " + id)
            : queryService.execute("SELECT * FROM " + accounts + " WHERE id = " + id, connId);
        assertNull(r.getError(), "SELECT balance for id=" + id + " should succeed: " + r.getError());
        assertNotNull(r.getRows(), "SELECT should return a rows list");
        assertFalse(r.getRows().isEmpty(), "row id=" + id + " should exist");
        return (Integer) r.getRows().get(0).get("balance");
    }

    private int rowCountForId(int id, String connId) throws Exception {
        QueryResponse r = connId == null
            ? queryService.execute("SELECT * FROM " + accounts + " WHERE id = " + id)
            : queryService.execute("SELECT * FROM " + accounts + " WHERE id = " + id, connId);
        assertNotNull(r, "response should not be null");
        assertNull(r.getError(), "SELECT for id=" + id + " should succeed: " + r.getError());
        return r.getRows() == null ? 0 : r.getRows().size();
    }

    // ========================================================================
    // Rollback semantics
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("ROLLBACK after an INSERT leaves no new row")
    public void testRollbackOfInsertLeavesNoChanges() throws Exception {
        String conn = newConnection("rollback-insert");

        assertNull(queryService.execute("BEGIN", conn).getError(), "BEGIN should succeed");
        QueryResponse ins = queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (50, 5000, 'Temp')", conn);
        assertNotNull(ins);
        assertNull(ins.getError(), "INSERT inside transaction should succeed: " + ins.getError());

        assertNull(queryService.execute("ROLLBACK", conn).getError(), "ROLLBACK should succeed");

        // After rollback the inserted row must not exist for any connection.
        assertEquals(0, rowCountForId(50, null),
            "Rolled-back INSERT must leave no row visible to a new auto-commit read");
    }

    @Test
    @Order(2)
    @DisplayName("ROLLBACK of an UPDATE restores the prior value")
    public void testRollbackOfUpdateRestoresPriorValue() throws Exception {
        String conn = newConnection("rollback-update");

        assertNull(queryService.execute("BEGIN", conn).getError(), "BEGIN should succeed");
        QueryResponse upd = queryService.execute(
            "UPDATE " + accounts + " SET balance = 999 WHERE id = 1", conn);
        assertNotNull(upd);
        assertNull(upd.getError(), "UPDATE inside transaction should succeed: " + upd.getError());

        assertNull(queryService.execute("ROLLBACK", conn).getError(), "ROLLBACK should succeed");

        assertEquals(100, balanceOf(1),
            "ROLLBACK must restore the original balance of Alice (100)");
    }

    @Test
    @Order(3)
    @DisplayName("ROLLBACK after multiple statements discards all of them")
    public void testRollbackAfterMultipleStatements() throws Exception {
        String conn = newConnection("rollback-multi");

        assertNull(queryService.execute("BEGIN", conn).getError(), "BEGIN should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 111 WHERE id = 1", conn).getError(),
            "UPDATE id=1 should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 222 WHERE id = 2", conn).getError(),
            "UPDATE id=2 should succeed");
        assertNull(queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (60, 600, 'New') ", conn).getError(),
            "INSERT id=60 should succeed");

        assertNull(queryService.execute("ROLLBACK", conn).getError(), "ROLLBACK should succeed");

        assertEquals(100, balanceOf(1), "id=1 balance should be unchanged after ROLLBACK");
        assertEquals(200, balanceOf(2), "id=2 balance should be unchanged after ROLLBACK");
        assertEquals(0, rowCountForId(60, null), "inserted id=60 should not survive ROLLBACK");
    }

    // ========================================================================
    // Commit durability
    // ========================================================================

    @Test
    @Order(4)
    @DisplayName("COMMIT of an UPDATE is visible to a brand new connection")
    public void testCommitUpdateVisibleToNewConnection() throws Exception {
        String writer = newConnection("commit-update-writer");

        assertNull(queryService.execute("BEGIN", writer).getError(), "BEGIN should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 500 WHERE id = 1", writer).getError(),
            "UPDATE should succeed");
        assertNull(queryService.execute("COMMIT", writer).getError(), "COMMIT should succeed");

        // A fresh connection (and an auto-commit read) must observe the committed value.
        String reader = newConnection("commit-update-reader");
        assertEquals(500, balanceOf(1, reader),
            "Committed UPDATE must be visible to a new connection");
        assertEquals(500, balanceOf(1, null),
            "Committed UPDATE must be visible to an auto-commit read");
    }

    @Test
    @Order(5)
    @DisplayName("COMMIT of an INSERT is visible to a brand new connection")
    public void testCommitInsertVisibleToNewConnection() throws Exception {
        String writer = newConnection("commit-insert-writer");

        assertNull(queryService.execute("BEGIN", writer).getError(), "BEGIN should succeed");
        assertNull(queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (70, 700, 'Dave')", writer).getError(),
            "INSERT should succeed");
        assertNull(queryService.execute("COMMIT", writer).getError(), "COMMIT should succeed");

        String reader = newConnection("commit-insert-reader");
        assertEquals(1, rowCountForId(70, reader),
            "Committed INSERT must be visible to a new connection");
        assertEquals(700, balanceOf(70, reader), "Committed row should carry the inserted balance");
    }

    // ========================================================================
    // Read-your-own-writes (graceful: existing tests mark this as not-yet-guaranteed)
    // ========================================================================

    @Test
    @Order(6)
    @DisplayName("Read-your-own-writes: same connection may observe its uncommitted UPDATE")
    public void testReadYourOwnWritesUpdate() throws Exception {
        String conn = newConnection("ryow-update");

        assertNull(queryService.execute("BEGIN", conn).getError(), "BEGIN should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 777 WHERE id = 1", conn).getError(),
            "UPDATE should succeed");

        QueryResponse selfRead = queryService.execute(
            "SELECT * FROM " + accounts + " WHERE id = 1", conn);
        assertNotNull(selfRead, "self read response should not be null");
        assertNull(selfRead.getError(), "self read should not error: " + selfRead.getError());
        assertNotNull(selfRead.getRows(), "self read should return rows");
        assertFalse(selfRead.getRows().isEmpty(), "self read should still see the row");

        int seen = (Integer) selfRead.getRows().get(0).get("balance");
        // Read-your-own-writes of buffered writes is documented as not-yet-guaranteed in this repo
        // (see PercolatorTransactionTest#testReadYourOwnWrites). Assert the invariant either way:
        // the connection sees EITHER its own uncommitted write (777) OR the pre-transaction
        // snapshot value (100); it must never see a corrupted/unrelated value.
        assertTrue(seen == 777 || seen == 100,
            "Within its own transaction a connection must see either its uncommitted write (777) "
            + "or the snapshot value (100); got: " + seen);

        assertNull(queryService.execute("ROLLBACK", conn).getError(), "ROLLBACK should succeed");
        assertEquals(100, balanceOf(1), "After ROLLBACK the balance must be the original 100");
    }

    // ========================================================================
    // Read consistency / isolation
    // ========================================================================

    @Test
    @Order(7)
    @DisplayName("No dirty reads: an uncommitted UPDATE is invisible to another connection")
    public void testNoDirtyReadsAcrossConnections() throws Exception {
        String writer = newConnection("dirty-writer");
        String reader = newConnection("dirty-reader");

        assertNull(queryService.execute("BEGIN", writer).getError(), "writer BEGIN should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 888 WHERE id = 1", writer).getError(),
            "writer UPDATE should succeed");

        // The writer has NOT committed. A separate connection must not observe the staged write.
        // Percolator staging guarantees this (see TransactionCorrectnessTest#testSingleTransactionWriteStaging).
        assertEquals(100, balanceOf(1, reader),
            "Another connection must not see the writer's uncommitted UPDATE (no dirty read)");
        assertEquals(100, balanceOf(1, null),
            "An auto-commit read must not see the writer's uncommitted UPDATE (no dirty read)");

        assertNull(queryService.execute("ROLLBACK", writer).getError(), "writer ROLLBACK should succeed");
        assertEquals(100, balanceOf(1), "Value remains the original 100 after ROLLBACK");
    }

    @Test
    @Order(8)
    @DisplayName("No dirty reads: an uncommitted INSERT is invisible to another connection")
    public void testNoDirtyReadsForInsert() throws Exception {
        String writer = newConnection("dirty-insert-writer");
        String reader = newConnection("dirty-insert-reader");

        assertNull(queryService.execute("BEGIN", writer).getError(), "writer BEGIN should succeed");
        assertNull(queryService.execute(
            "INSERT INTO " + accounts + " (id, balance, name) VALUES (80, 800, 'Eve')", writer).getError(),
            "writer INSERT should succeed");

        assertEquals(0, rowCountForId(80, reader),
            "Another connection must not see the writer's uncommitted INSERT (no dirty read)");

        assertNull(queryService.execute("ROLLBACK", writer).getError(), "writer ROLLBACK should succeed");
        assertEquals(0, rowCountForId(80, null), "Rolled-back INSERT must not persist");
    }

    @Test
    @Order(9)
    @DisplayName("Snapshot isolation: a reader does not observe writes committed after it began")
    public void testSnapshotIsolationRepeatableRead() throws Exception {
        String reader = newConnection("snap-reader");
        String writer = newConnection("snap-writer");

        // Reader begins and takes its read snapshot.
        assertNull(queryService.execute("BEGIN", reader).getError(), "reader BEGIN should succeed");
        int firstRead = balanceOf(1, reader);
        assertEquals(100, firstRead, "reader should initially see 100");

        // Writer commits a new value concurrently (separate connection).
        assertNull(queryService.execute("BEGIN", writer).getError(), "writer BEGIN should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 250 WHERE id = 1", writer).getError(),
            "writer UPDATE should succeed");
        assertNull(queryService.execute("COMMIT", writer).getError(), "writer COMMIT should succeed");

        // Reader reads again within the SAME transaction: snapshot isolation means it must still
        // observe its snapshot value, not the value the writer committed afterwards.
        int secondRead = balanceOf(1, reader);
        assertEquals(100, secondRead,
            "Snapshot isolation: reader must keep seeing its snapshot value (100), not 250");

        assertNull(queryService.execute("COMMIT", reader).getError(), "reader COMMIT should succeed");

        // A fresh read after both transactions finished sees the committed value.
        assertEquals(250, balanceOf(1, null),
            "After both transactions finish, a new read sees the writer's committed value (250)");
    }

    @Test
    @Order(10)
    @DisplayName("Committed transfer between two rows conserves the total (atomic + durable)")
    public void testCommittedTransferConservesTotal() throws Exception {
        String conn = newConnection("transfer");

        assertNull(queryService.execute("BEGIN", conn).getError(), "BEGIN should succeed");
        int alice = balanceOf(1, conn);
        int bob = balanceOf(2, conn);
        assertEquals(100, alice, "Alice starts at 100");
        assertEquals(200, bob, "Bob starts at 200");

        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = " + (alice - 30) + " WHERE id = 1", conn).getError(),
            "debit Alice should succeed");
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = " + (bob + 30) + " WHERE id = 2", conn).getError(),
            "credit Bob should succeed");
        assertNull(queryService.execute("COMMIT", conn).getError(), "COMMIT should succeed");

        int finalAlice = balanceOf(1, null);
        int finalBob = balanceOf(2, null);
        assertEquals(70, finalAlice, "Alice should end at 70");
        assertEquals(230, finalBob, "Bob should end at 230");
        assertEquals(300, finalAlice + finalBob, "Total across the two rows must be conserved (300)");
    }
}
