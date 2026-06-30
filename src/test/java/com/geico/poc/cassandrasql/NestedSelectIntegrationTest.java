package com.geico.poc.cassandrasql;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import com.geico.poc.cassandrasql.kv.KvTestBase;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for nested SELECT statements / derived tables (subqueries
 * in the FROM clause), e.g. {@code SELECT * FROM (SELECT ...) AS t}.
 *
 * <p>Supported vs. unsupported behavior was inferred from
 * {@code kv/FromSubqueryTest} and {@code SubqueryEnhancedTest}:
 * <ul>
 *   <li><b>Supported</b>: a simple derived table; a derived table whose inner
 *       query carries its own WHERE while the outer query adds another WHERE;
 *       a derived table that aggregates (GROUP BY); aggregation over a derived
 *       aggregate. These assert exact results.</li>
 *   <li><b>Partial / limitation</b>: a plain {@code SELECT * FROM (SELECT * FROM t) AS x WHERE ...}
 *       with the filter only in the outer query, a derived table JOINed to a
 *       base table, and two-level nested derived tables (the latter is
 *       {@code @Disabled} in {@code FromSubqueryTest}). These use the graceful
 *       convention so they never hard-fail on a correct cluster.</li>
 * </ul>
 *
 * <p>NOTE: Compile-verified only; not executed (no Accord-enabled Cassandra
 * available in this environment).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class NestedSelectIntegrationTest extends KvTestBase {

    private String usersTable;
    private String ordersTable;

    @BeforeEach
    public void setUp() throws Exception {
        usersTable = uniqueTableName("cq_nested_users");
        ordersTable = uniqueTableName("cq_nested_orders");

        queryService.execute("DROP TABLE IF EXISTS " + usersTable);
        queryService.execute("DROP TABLE IF EXISTS " + ordersTable);

        queryService.execute("CREATE TABLE " + usersTable + " (id INT PRIMARY KEY, name TEXT, age INT)");
        queryService.execute("CREATE TABLE " + ordersTable + " (id INT PRIMARY KEY, user_id INT, amount INT)");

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
    // Supported derived-table cases (assert exact results)
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("Simple derived table: SELECT * FROM (SELECT ... WHERE ...) AS t")
    public void testSimpleDerivedTable() throws Exception {
        String sql = String.format(
            "SELECT * FROM (SELECT id, name, age FROM %s WHERE age > 25) AS adults ORDER BY id",
            usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(), "Simple derived table should be supported: " + response.getError());
        assertEquals(3, response.getRowCount(), "Bob, Charlie and Dave have age > 25");
        assertEquals("Bob", response.getRows().get(0).get("name"),
            "Results should preserve the inner projection and ordering");
    }

    @Test
    @Order(2)
    @DisplayName("Derived table with inner WHERE plus an outer WHERE")
    public void testDerivedTableInnerAndOuterWhere() throws Exception {
        // Mirrors kv/FromSubqueryTest#testFromSubqueryWithWhere, which asserts success.
        String sql = String.format(
            "SELECT * FROM (SELECT id, name, age FROM %s WHERE age >= 30) AS adults WHERE age < 40 ORDER BY id",
            usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(),
            "Derived table with inner + outer WHERE should be supported: " + response.getError());
        assertEquals(2, response.getRowCount(), "Bob (30) and Charlie (35) match age >= 30 AND age < 40");
        assertEquals(2, response.getRows().get(0).get("id"), "First row should be Bob");
        assertEquals(3, response.getRows().get(1).get("id"), "Second row should be Charlie");
    }

    @Test
    @Order(3)
    @DisplayName("Derived table that aggregates (GROUP BY) and is selected from")
    public void testDerivedTableWithAggregation() throws Exception {
        String sql = String.format(
            "SELECT user_id, total FROM (SELECT user_id, SUM(amount) AS total FROM %s GROUP BY user_id) AS sums "
                + "ORDER BY total DESC",
            ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(),
            "Derived table with aggregation should be supported: " + response.getError());
        assertEquals(2, response.getRowCount(), "Two distinct users have orders");
        assertEquals(300.0, ((Number) response.getRows().get(0).get("total")).doubleValue(), 0.01,
            "User 1 has the largest total (100 + 200)");
    }

    @Test
    @Order(4)
    @DisplayName("Aggregation over a derived aggregate")
    public void testAggregateOverDerivedAggregate() throws Exception {
        String sql = String.format(
            "SELECT COUNT(*) AS user_count, AVG(total) AS avg_total "
                + "FROM (SELECT user_id, SUM(amount) AS total FROM %s GROUP BY user_id) AS sums",
            ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        assertNull(response.getError(),
            "Aggregate over a derived aggregate should be supported: " + response.getError());
        assertEquals(1, response.getRowCount(), "Aggregating over the derived table yields a single row");
        assertEquals(2, ((Number) response.getRows().get(0).get("user_count")).intValue(),
            "Two users contributed order totals");
        assertEquals(225.0, ((Number) response.getRows().get(0).get("avg_total")).doubleValue(), 0.01,
            "Average of totals 300 and 150 is 225");
    }

    // ========================================================================
    // Partial-support / limitation cases (graceful assertions)
    // ========================================================================

    @Test
    @Order(5)
    @DisplayName("Derived table filtered only by the outer WHERE: assert actual behavior")
    public void testDerivedTableWithOnlyOuterWhere() throws Exception {
        // SubqueryEnhancedTest#testDerivedTableWithOuterWhere treats this as a possible
        // limitation, so we assert gracefully.
        String sql = String.format(
            "SELECT * FROM (SELECT id, name, age FROM %s) AS all_users WHERE age > 25 ORDER BY id",
            usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(3, response.getRowCount(), "Bob, Charlie and Dave have age > 25");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear limitation message for outer-only WHERE, got: " + response.getError());
        }
    }

    @Test
    @Order(6)
    @DisplayName("Two-level nested derived tables: assert actual behavior")
    public void testTwoLevelNestedDerivedTables() throws Exception {
        // kv/FromSubqueryTest#testNestedFromSubqueries is @Disabled, so support is not assumed.
        String sql = String.format(
            "SELECT * FROM (SELECT * FROM (SELECT id, age FROM %s WHERE age > 25) AS inner_sub "
                + "WHERE age < 40) AS outer_sub ORDER BY id",
            usersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            assertEquals(2, response.getRowCount(),
                "Bob (30) and Charlie (35) satisfy age > 25 AND age < 40");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear limitation message for nested derived tables, got: " + response.getError());
        }
    }

    @Test
    @Order(7)
    @DisplayName("Derived table joined to a base table: assert actual behavior")
    public void testDerivedTableJoinedToBaseTable() throws Exception {
        // SubqueryEnhancedTest#testDerivedTableWithJoin treats this as a limitation.
        String sql = String.format(
            "SELECT adults.name, o.amount FROM (SELECT id, name FROM %s WHERE age > 25) AS adults "
                + "JOIN %s o ON adults.id = o.user_id ORDER BY o.amount",
            usersTable, ordersTable
        );

        QueryResponse response = queryService.execute(sql);

        assertNotNull(response);
        if (response.getError() == null) {
            // adults = users 2,3,4; only user 2 (Bob) has an order (150) -> 1 row.
            assertEquals(1, response.getRowCount(),
                "Only Bob among age>25 users has a matching order");
            assertEquals("Bob", response.getRows().get(0).get("name"),
                "Joined row should belong to Bob");
        } else {
            assertFalse(response.getError().isEmpty(),
                "Expected a clear limitation message for derived-table JOIN, got: " + response.getError());
        }
    }
}
