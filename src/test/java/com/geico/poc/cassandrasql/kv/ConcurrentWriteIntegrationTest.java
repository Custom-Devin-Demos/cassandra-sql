package com.geico.poc.cassandrasql.kv;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import org.junit.jupiter.api.*;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for concurrent writes under KV (Percolator-style) transactions.
 *
 * <p>Covers:
 * <ul>
 *   <li>Two connections writing DIFFERENT rows concurrently both succeed.</li>
 *   <li>Two connections writing the SAME row concurrently exercise conflict detection -
 *       the asserted property is the invariant that exactly one of the two writes is observed
 *       (the row is never corrupted), mirroring the existing transaction tests.</li>
 *   <li>Many concurrent increments of the same counter never lose updates - the final value
 *       equals the number of successful commits.</li>
 * </ul>
 *
 * <p>Determinism: threads are released together via a {@link CyclicBarrier} (not via
 * {@code Thread.sleep}) so the concurrency is coordinated, and assertions check invariants
 * rather than which specific writer wins. Per-connection transactions are rolled back in
 * teardown to avoid leaking locks.
 *
 * <p>Supported behavior was inferred from the existing tests in this package
 * (PercolatorTransactionTest, TransactionSafetyTest, TransactionAtomicityTest,
 * TransactionCorrectnessTest). This environment has only stable {@code cassandra:5.0}
 * (no Accord), so these tests are compile-verified only and intended to run against an
 * Accord-enabled cluster. All tables use the {@code txniso_} prefix.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class ConcurrentWriteIntegrationTest extends KvTestBase {

    private String accounts;

    @BeforeEach
    public void setUpFixture() throws Exception {
        accounts = uniqueTableName("txniso_concurrent");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + accounts + " (id INT PRIMARY KEY, balance INT, name TEXT)");
        assertNull(create.getError(), "fixture table creation should succeed: " + create.getError());

        for (int i = 1; i <= 5; i++) {
            QueryResponse ins = queryService.execute(
                "INSERT INTO " + accounts + " (id, balance, name) VALUES ("
                    + i + ", " + (i * 100) + ", 'row" + i + "')");
            assertNull(ins.getError(), "fixture insert id=" + i + " should succeed: " + ins.getError());
        }
        Thread.sleep(100);
    }

    private int balanceOf(int id) throws Exception {
        QueryResponse r = queryService.execute("SELECT * FROM " + accounts + " WHERE id = " + id);
        assertNull(r.getError(), "SELECT id=" + id + " should succeed: " + r.getError());
        assertNotNull(r.getRows(), "SELECT should return rows");
        assertFalse(r.getRows().isEmpty(), "row id=" + id + " should exist");
        return (Integer) r.getRows().get(0).get("balance");
    }

    // ========================================================================
    // Concurrent writes to DIFFERENT rows
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("Two connections writing different rows both succeed")
    public void testConcurrentWritesDifferentRowsBothSucceed() throws Exception {
        final CyclicBarrier barrier = new CyclicBarrier(2);
        final CountDownLatch done = new CountDownLatch(2);
        final AtomicInteger successCount = new AtomicInteger(0);
        final AtomicReference<String> failures = new AtomicReference<>("");

        Runnable t1 = () -> runTxnUpdate("c1", 1, 1111, barrier, successCount, failures, done);
        Runnable t2 = () -> runTxnUpdate("c2", 2, 2222, barrier, successCount, failures, done);

        new Thread(t1).start();
        new Thread(t2).start();

        assertTrue(done.await(30, TimeUnit.SECONDS), "both threads should finish");
        assertEquals("", failures.get(), "no unexpected failures; details: " + failures.get());

        // Writing different rows never conflicts: both commits should succeed.
        assertEquals(2, successCount.get(), "both writes to different rows should commit");
        assertEquals(1111, balanceOf(1), "row 1 should hold the first writer's value");
        assertEquals(2222, balanceOf(2), "row 2 should hold the second writer's value");
    }

    private void runTxnUpdate(String label, int rowId, int newBalance, CyclicBarrier barrier,
                              AtomicInteger successCount, AtomicReference<String> failures,
                              CountDownLatch done) {
        String connId = "txniso-" + label + "-" + System.nanoTime();
        try {
            barrier.await(10, TimeUnit.SECONDS);
            QueryResponse begin = queryService.execute("BEGIN", connId);
            if (begin.getError() != null) {
                failures.accumulateAndGet("[" + label + " BEGIN: " + begin.getError() + "]", String::concat);
                return;
            }
            QueryResponse upd = queryService.execute(
                "UPDATE " + accounts + " SET balance = " + newBalance + " WHERE id = " + rowId, connId);
            if (upd.getError() != null) {
                queryService.execute("ROLLBACK", connId);
                failures.accumulateAndGet("[" + label + " UPDATE: " + upd.getError() + "]", String::concat);
                return;
            }
            QueryResponse commit = queryService.execute("COMMIT", connId);
            if (commit.getError() == null) {
                successCount.incrementAndGet();
            } else {
                queryService.execute("ROLLBACK", connId);
                failures.accumulateAndGet("[" + label + " COMMIT: " + commit.getError() + "]", String::concat);
            }
        } catch (Exception e) {
            try {
                queryService.execute("ROLLBACK", connId);
            } catch (Exception ignored) {
                // best effort
            }
            failures.accumulateAndGet("[" + label + " EX: " + e.getMessage() + "]", String::concat);
        } finally {
            done.countDown();
        }
    }

    // ========================================================================
    // Concurrent writes to the SAME row (conflict detection)
    // ========================================================================

    @Test
    @Order(2)
    @DisplayName("Two connections writing the same row: exactly one write is observed")
    public void testConcurrentWritesSameRowConflictInvariant() throws Exception {
        final CyclicBarrier barrier = new CyclicBarrier(2);
        final CountDownLatch done = new CountDownLatch(2);
        final AtomicInteger successCount = new AtomicInteger(0);
        final AtomicInteger conflictCount = new AtomicInteger(0);
        final AtomicInteger errorCount = new AtomicInteger(0);

        // Both transactions target the SAME row (id=1) with distinct candidate values.
        Runnable t1 = sameRowWriter("w1", 100100, barrier, successCount, conflictCount, errorCount, done);
        Runnable t2 = sameRowWriter("w2", 200200, barrier, successCount, conflictCount, errorCount, done);

        new Thread(t1).start();
        new Thread(t2).start();

        assertTrue(done.await(30, TimeUnit.SECONDS), "both threads should finish");

        // Conflict outcome is non-deterministic by nature; assert the invariants.
        assertEquals(0, errorCount.get(),
            "failures should be lock conflicts, not unexpected errors");
        assertTrue(successCount.get() >= 1,
            "at least one of the two same-row writers should commit");
        assertEquals(2, successCount.get() + conflictCount.get(),
            "each writer either commits or is rejected as a conflict");

        // The row must reflect exactly one writer's value (never a corrupted mix), and the row
        // must still exist exactly once.
        QueryResponse finalResp = queryService.execute("SELECT * FROM " + accounts + " WHERE id = 1");
        assertNull(finalResp.getError(), "final SELECT should succeed");
        assertNotNull(finalResp.getRows(), "final SELECT should return rows");
        assertEquals(1, finalResp.getRows().size(), "exactly one row id=1 should exist");

        int finalBalance = (Integer) finalResp.getRows().get(0).get("balance");
        // If both serialized successfully the observed value is one of the two candidates; if only
        // one committed it is that writer's value. Either way it must be one of the candidates.
        assertTrue(finalBalance == 100100 || finalBalance == 200200,
            "row must hold exactly one writer's value (no corruption); got: " + finalBalance);
    }

    private Runnable sameRowWriter(String label, int newBalance, CyclicBarrier barrier,
                                   AtomicInteger successCount, AtomicInteger conflictCount,
                                   AtomicInteger errorCount, CountDownLatch done) {
        return () -> {
            String connId = "txniso-" + label + "-" + System.nanoTime();
            try {
                QueryResponse begin = queryService.execute("BEGIN", connId);
                if (begin.getError() != null) {
                    errorCount.incrementAndGet();
                    return;
                }
                // Release both threads together so the writes race deterministically.
                barrier.await(10, TimeUnit.SECONDS);

                QueryResponse upd = queryService.execute(
                    "UPDATE " + accounts + " SET balance = " + newBalance + " WHERE id = 1", connId);
                if (upd.getError() != null) {
                    queryService.execute("ROLLBACK", connId);
                    if (isConflict(upd.getError())) {
                        conflictCount.incrementAndGet();
                    } else {
                        errorCount.incrementAndGet();
                    }
                    return;
                }

                QueryResponse commit = queryService.execute("COMMIT", connId);
                if (commit.getError() == null) {
                    successCount.incrementAndGet();
                } else {
                    queryService.execute("ROLLBACK", connId);
                    if (isConflict(commit.getError())) {
                        conflictCount.incrementAndGet();
                    } else {
                        errorCount.incrementAndGet();
                    }
                }
            } catch (Exception e) {
                try {
                    queryService.execute("ROLLBACK", connId);
                } catch (Exception ignored) {
                    // best effort
                }
                errorCount.incrementAndGet();
            } finally {
                done.countDown();
            }
        };
    }

    private static boolean isConflict(String error) {
        if (error == null) {
            return false;
        }
        String e = error.toLowerCase();
        return e.contains("conflict") || e.contains("lock") || e.contains("abort")
            || e.contains("retry") || e.contains("serializ");
    }

    // ========================================================================
    // No lost updates under contention
    // ========================================================================

    @Test
    @Order(3)
    @DisplayName("Concurrent increments of one row never lose updates")
    public void testNoLostUpdatesConcurrentSameRow() throws Exception {
        // Reset the contended row to a known starting point.
        assertNull(queryService.execute(
            "UPDATE " + accounts + " SET balance = 0 WHERE id = 1").getError(),
            "reset id=1 to 0 should succeed");
        Thread.sleep(50);

        final int numThreads = 10;
        final CyclicBarrier barrier = new CyclicBarrier(numThreads);
        final CountDownLatch done = new CountDownLatch(numThreads);
        final AtomicInteger successCount = new AtomicInteger(0);

        for (int i = 0; i < numThreads; i++) {
            final int threadId = i;
            new Thread(() -> {
                String connId = "txniso-inc-" + threadId + "-" + System.nanoTime();
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    QueryResponse begin = queryService.execute("BEGIN", connId);
                    if (begin.getError() != null) {
                        return;
                    }
                    QueryResponse read = queryService.execute(
                        "SELECT * FROM " + accounts + " WHERE id = 1", connId);
                    if (read.getRows() == null || read.getRows().isEmpty()) {
                        queryService.execute("ROLLBACK", connId);
                        return;
                    }
                    int current = (Integer) read.getRows().get(0).get("balance");
                    QueryResponse upd = queryService.execute(
                        "UPDATE " + accounts + " SET balance = " + (current + 1) + " WHERE id = 1", connId);
                    if (upd.getError() != null) {
                        queryService.execute("ROLLBACK", connId);
                        return;
                    }
                    QueryResponse commit = queryService.execute("COMMIT", connId);
                    if (commit.getError() == null) {
                        successCount.incrementAndGet();
                    } else {
                        queryService.execute("ROLLBACK", connId);
                    }
                } catch (Exception e) {
                    try {
                        queryService.execute("ROLLBACK", connId);
                    } catch (Exception ignored) {
                        // best effort
                    }
                } finally {
                    done.countDown();
                }
            }).start();
        }

        assertTrue(done.await(60, TimeUnit.SECONDS), "all increment threads should finish");

        int finalBalance = balanceOf(1);
        // Core correctness invariant (mirrors PercolatorTransactionTest#testConcurrentTransactionsOverlapping):
        // the counter equals the number of successful commits - no lost updates, no phantom increments.
        assertTrue(successCount.get() >= 1, "at least one increment should commit");
        assertEquals(successCount.get(), finalBalance,
            "counter must equal successful commits (no lost updates). commits="
                + successCount.get() + ", counter=" + finalBalance);
    }
}
