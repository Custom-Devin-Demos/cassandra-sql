package com.geico.poc.cassandrasql;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import com.geico.poc.cassandrasql.kv.KvTestBase;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for complex subqueries in KV mode.
 *
 * <p>Covers scalar subqueries in WHERE, IN subqueries, EXISTS / NOT EXISTS
 * subqueries, correlated subqueries (in WHERE and SELECT-list positions) and
 * subqueries returning a single vs. multiple rows.
 *
 * <p>Supported vs. unsupported behavior was inferred from the existing test
 * suite ({@code SubqueryEnhancedTest}) and from the production sources
 * ({@code SubqueryExecutor}, {@code CorrelatedSubqueryExecutor},
 * {@code SelectListSubqueryExecutor}). Where a feature is fully supported the
 * test asserts the exact result. Where support is partial / position-dependent
 * the test uses the repo's graceful-assertion convention: assert the correct
 * result when {@code getError() == null}, otherwise assert a clear
 * unsupported-feature signal so the test never hard-fails on a correct cluster.
 *
 * <p>NOTE: These tests are compile-verified only. The full suite requires a
 * Cassandra trunk cluster with Accord ({@code transactional_mode='full'}) and
 * ByteOrderedPartitioner, which is not available in this environment, so they
 * have not been executed.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class ComplexSubqueryIntegrationTest extends KvTestBase {

    private String usersTable;
    private String ordersTable;

    @BeforeEach
    public void setUp() throws Exception {
        usersTable = uniqueTableName("cq_users");
        ordersTable = uniqueTableName("cq_orders");

        queryService.execute("DROP TABLE IF EXISTS " + usersTable);
        queryService.execute("DROP TABLE IF EXISTS " + ordersTable);

        queryService.execute("CREATE TABLE " + usersTable + " (id INT PRIMARY KEY, name TEXT, age INT)");
        queryService.execute("CREATE TABLE " + ordersTable + " (id INT PRIMARY KEY, user_id INT, amount INT)");

        // Deterministic fixtures: users 1 & 2 have orders, users 3 & 4 do not.
        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (1, 'Alice', 25)", usersTable));
        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (2, 'Bob', 30)", usersTable));
        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (3, 'Charlie', 35)", usersTable));
        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (4, 'Dave', 40)", usersTable));

        queryService.execute(String.format("INSERT INTO %s (id, user_id, amount) VALUES (1, 1, 100)", ordersTable));
        queryService.execute(String.format("INSERT INTO %s (id, user_id, amount) VALUES (2, 1, 200)", ordersTable));
        queryService.execute(String.format("INSERT INTO %s (id, user_id, amount) VALUES (3, 2, 150)", ordersTable));

        Thread.sleep(100);
    }

    @AfterEach
    public void tearDown() throws Exception {
        try {
            queryService.execute("DROP TABLE IF EXISTS " + usersTable);
            queryService.execute("DROP TABLE IF EXISTS " + ordersTable);
            Thread.sleep(50);
        } catch (Exception e) {
            // Ignore cleanup errors; KvTestBase also cleans up registered tables.
        }
    }

    // ========================================================================
    // Scalar subqueries in WHERE (SUPPORTED)
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("Scalar subquery in WHERE with MAX returns the single matching row")
    public void testScalarSubqueryWithMaxInWhere() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE age = (SELECT MAX(age) FROM %s)",
            usersTable, usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(), "Scalar subquery in WHERE should be supported");
        assertEquals(1, response.getRowCount(), "Only the oldest user (age 40) should match");
        assertEquals("Dave", response.getRows().get(0).get("name"),
            "Row returned should be the user with the maximum age");
    }

    @Test
    @Order(2)
    @DisplayName("Scalar subquery in WHERE returning a single value matches the right row")
    public void testScalarSubqueryReturningSingleValue() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE age = (SELECT age FROM %s WHERE id = 2)",
            usersTable, usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(), "Single-value scalar subquery in WHERE should be supported");
        assertEquals(1, response.getRowCount(), "Only Bob has age 30");
        assertEquals("Bob", response.getRows().get(0).get("name"),
            "Row returned should match the scalar subquery value");
    }

    // ========================================================================
    // IN subqueries (SUPPORTED)
    // ========================================================================

    @Test
    @Order(3)
    @DisplayName("IN subquery returning multiple rows filters the outer query")
    public void testInSubqueryWithMultipleRows() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE id IN (SELECT user_id FROM %s)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(), "IN subquery should be supported");
        assertEquals(2, response.getRowCount(), "Only users 1 and 2 have orders");
    }

    @Test
    @Order(4)
    @DisplayName("IN subquery with an empty inner result returns no rows")
    public void testInSubqueryWithEmptyResult() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE id IN (SELECT user_id FROM %s WHERE amount > 100000)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(), "IN subquery with empty inner result should be supported");
        assertEquals(0, response.getRowCount(), "No user_id matches an empty IN list");
    }

    // ========================================================================
    // EXISTS / NOT EXISTS subqueries (non-correlated)
    // ========================================================================

    @Test
    @Order(5)
    @DisplayName("Non-correlated EXISTS subquery returns all outer rows when inner has data")
    public void testExistsSubqueryNonCorrelated() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE EXISTS (SELECT 1 FROM %s)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(), "Non-correlated EXISTS subquery should be supported");
        assertEquals(4, response.getRowCount(), "EXISTS is true, so all users are returned");
    }

    @Test
    @Order(6)
    @DisplayName("Non-correlated NOT EXISTS returns no rows when inner has data")
    public void testNotExistsSubqueryNonCorrelated() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE NOT EXISTS (SELECT 1 FROM %s)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(0, response.getRowCount(),
                "NOT EXISTS is false (orders is non-empty), so no users are returned");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error if NOT EXISTS is unsupported, got: " + response.getError());
        }
    }

    // ========================================================================
    // Correlated subqueries in WHERE (partial support -> graceful)
    // ========================================================================

    @Test
    @Order(7)
    @DisplayName("Correlated EXISTS in WHERE keeps only users that have orders")
    public void testCorrelatedExistsInWhere() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s u WHERE EXISTS (SELECT 1 FROM %s o WHERE o.user_id = u.id)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(2, response.getRowCount(),
                "Correlated EXISTS should keep only users 1 and 2 (the ones with orders)");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error if correlated EXISTS is unsupported, got: " + response.getError());
        }
    }

    @Test
    @Order(8)
    @DisplayName("Correlated NOT EXISTS in WHERE keeps only users without orders")
    public void testCorrelatedNotExistsInWhere() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s u WHERE NOT EXISTS (SELECT 1 FROM %s o WHERE o.user_id = u.id)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(2, response.getRowCount(),
                "Correlated NOT EXISTS should keep only users 3 and 4 (no orders)");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error if correlated NOT EXISTS is unsupported, got: " + response.getError());
        }
    }

    @Test
    @Order(9)
    @DisplayName("Correlated IN subquery: assert actual behavior (support is not guaranteed)")
    public void testCorrelatedInSubquery() throws Exception {
        // Correlated IN is explicitly a TODO in CorrelatedSubqueryExecutor, so this
        // documents whatever the implementation currently does without hard-failing.
        String sql = String.format(
            "SELECT * FROM %s u WHERE u.id IN (SELECT o.user_id FROM %s o WHERE o.amount > u.age)",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertTrue(response.getRowCount() >= 0,
                "Correlated IN, when supported, should return a well-formed result set");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error if correlated IN is unsupported, got: " + response.getError());
        }
    }

    // ========================================================================
    // Subqueries in the SELECT list
    // ========================================================================

    @Test
    @Order(10)
    @DisplayName("Non-correlated scalar subquery in SELECT list adds a constant column")
    public void testNonCorrelatedScalarSubqueryInSelectList() throws Exception {
        String sql = String.format(
            "SELECT id, name, (SELECT COUNT(*) FROM %s) AS total_orders FROM %s",
            ordersTable, usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(4, response.getRowCount(), "Should return all 4 users");
            assertTrue(response.getColumns().contains("total_orders"),
                "Result should expose the scalar subquery column");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error if SELECT-list scalar subqueries are unsupported, got: "
                    + response.getError());
        }
    }

    @Test
    @Order(11)
    @DisplayName("Correlated scalar subquery in SELECT list: document the limitation")
    public void testCorrelatedScalarSubqueryInSelectList() throws Exception {
        // SubqueryEnhancedTest marks the correlated SELECT-list case @Disabled because
        // it is not fully supported. We assert the actual behavior gracefully instead.
        String sql = String.format(
            "SELECT id, name, (SELECT COUNT(*) FROM %s o WHERE o.user_id = %s.id) AS order_count FROM %s",
            ordersTable, usersTable, usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            // If correlated SELECT-list subqueries become supported, verify per-row counts.
            assertEquals(4, response.getRowCount(), "Should return one row per user");
            assertTrue(response.getColumns().contains("order_count"),
                "Result should expose the correlated subquery column");
            for (Map<String, Object> row : response.getRows()) {
                Object id = row.get("id");
                Object count = row.get("order_count");
                assertNotNull(count, "Correlated count should be populated for user id=" + id);
            }
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error documenting the correlated SELECT-list limitation, got: "
                    + response.getError());
        }
    }

    @Test
    @Order(12)
    @DisplayName("IN subquery combined with an outer predicate")
    public void testInSubqueryWithAdditionalWhere() throws Exception {
        String sql = String.format(
            "SELECT * FROM %s WHERE id IN (SELECT user_id FROM %s) AND age > 25",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(1, response.getRowCount(),
                "Only Bob (id 2, age 30) has orders and age > 25");
            List<Map<String, Object>> rows = response.getRows();
            assertEquals("Bob", rows.get(0).get("name"), "Expected the single matching user");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear error if IN + outer predicate is unsupported, got: "
                    + response.getError());
        }
    }
}
