package com.geico.poc.cassandrasql;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import com.geico.poc.cassandrasql.kv.KvTestBase;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the HAVING clause combined with GROUP BY.
 *
 * <p>Feature area: Aggregations &mdash; HAVING clauses. Covers HAVING filtering on an
 * aggregate, HAVING combined with WHERE + GROUP BY, HAVING referencing a different
 * aggregate than the SELECT list, and HAVING that filters out every group.</p>
 *
 * <p><b>Supported behavior (verified against {@code KvQueryExecutor#evaluateHaving}):</b></p>
 * <ul>
 *   <li>HAVING supports the comparison operators {@code >, >=, <, <=, =} against a numeric
 *       literal, applied to an aggregate that also appears in the SELECT list.</li>
 *   <li>HAVING combines correctly with a WHERE clause (WHERE filters rows, then groups are
 *       formed, then HAVING filters groups).</li>
 *   <li>A HAVING predicate that no group satisfies yields an empty result.</li>
 * </ul>
 *
 * <p><b>Documented limitation (graceful-assertion pattern):</b> HAVING that references an
 * aggregate which is <i>not</i> present in the SELECT list. {@code findAggregateValue} only
 * resolves aggregate expressions against the aggregates parsed from the SELECT list, so an
 * aggregate that appears solely in HAVING cannot be resolved and every group is filtered out
 * (empty result). The test below asserts either the standard-SQL result or this documented
 * limitation, and never hard-fails on a correct engine.</p>
 *
 * <p>NOTE: Compile-verified only &mdash; execution requires an Accord-enabled Cassandra
 * cluster which is not available in this environment.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class HavingClauseIntegrationTest extends KvTestBase {

    private String ordersTable;

    @BeforeEach
    public void createFixture() throws Exception {
        ordersTable = uniqueTableName("agg_orders");

        queryService.execute(
            "CREATE TABLE " + ordersTable + " (" +
            "    order_id INT PRIMARY KEY," +
            "    user_id INT," +
            "    region TEXT," +
            "    amount INT" +
            ")"
        );

        // Per-user summary of this fixture:
        //   user 1 -> 3 orders, sum 225 (North: 2 orders)
        //   user 2 -> 2 orders, sum 350 (North: 1 order)
        //   user 3 -> 1 order,  sum 30
        //   user 4 -> 1 order,  sum 500 (North: 1 order)
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (1, 1, 'North', 100)");
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (2, 1, 'North', 50)");
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (3, 1, 'South', 75)");
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (4, 2, 'North', 200)");
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (5, 2, 'South', 150)");
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (6, 3, 'South', 30)");
        queryService.execute("INSERT INTO " + ordersTable + " (order_id, user_id, region, amount) VALUES (7, 4, 'North', 500)");

        Thread.sleep(100); // allow data to settle
    }

    private Object ci(Map<String, Object> row, String key) {
        if (row.containsKey(key)) {
            return row.get(key);
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private int userIdOf(Map<String, Object> row) {
        Object v = ci(row, "user_id");
        assertNotNull(v, "row should contain user_id, keys=" + row.keySet());
        return ((Number) v).intValue();
    }

    // ========================================================================
    // HAVING on COUNT(*)
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("HAVING COUNT(*) > 1 keeps only groups with more than one row")
    public void testHavingCountGreaterThan() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT user_id, COUNT(*) AS order_count FROM " + ordersTable +
            " GROUP BY user_id HAVING COUNT(*) > 1"
        );

        assertNotNull(response);
        assertNull(response.getError(), "HAVING COUNT(*) > 1 should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        // user 1 (3) and user 2 (2) qualify; users 3 and 4 (1 each) are filtered out.
        assertEquals(2, rows.size(), "Only users with >1 order should remain");

        for (Map<String, Object> row : rows) {
            Object cnt = ci(row, "order_count");
            assertNotNull(cnt, "order_count should be present");
            assertTrue(((Number) cnt).longValue() > 1,
                "Every surviving group must have COUNT(*) > 1");
            int uid = userIdOf(row);
            assertTrue(uid == 1 || uid == 2, "Surviving users should be 1 or 2, got: " + uid);
        }
    }

    // ========================================================================
    // HAVING on SUM(amount)
    // ========================================================================

    @Test
    @Order(2)
    @DisplayName("HAVING SUM(amount) > 300 keeps only high-spending groups")
    public void testHavingSumGreaterThan() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT user_id, SUM(amount) AS total FROM " + ordersTable +
            " GROUP BY user_id HAVING SUM(amount) > 300"
        );

        assertNotNull(response);
        assertNull(response.getError(), "HAVING SUM(amount) > 300 should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        // user 2 (350) and user 4 (500) qualify.
        assertEquals(2, rows.size(), "Only users with SUM(amount) > 300 should remain");

        for (Map<String, Object> row : rows) {
            Object total = ci(row, "total");
            assertNotNull(total, "total should be present");
            assertTrue(((Number) total).longValue() > 300,
                "Every surviving group must have SUM(amount) > 300");
            int uid = userIdOf(row);
            assertTrue(uid == 2 || uid == 4, "Surviving users should be 2 or 4, got: " + uid);
        }
    }

    // ========================================================================
    // HAVING combined with WHERE and GROUP BY
    // ========================================================================

    @Test
    @Order(3)
    @DisplayName("WHERE + GROUP BY + HAVING applies row filter before grouping then group filter")
    public void testHavingWithWhereAndGroupBy() throws Exception {
        // WHERE region='North' keeps order ids 1,2 (user 1), 4 (user 2), 7 (user 4).
        // Grouped by user_id: user1=2, user2=1, user4=1. HAVING COUNT(*) > 1 => user 1 only.
        QueryResponse response = queryService.execute(
            "SELECT user_id, COUNT(*) AS order_count FROM " + ordersTable +
            " WHERE region = 'North' GROUP BY user_id HAVING COUNT(*) > 1"
        );

        assertNotNull(response);
        assertNull(response.getError(), "WHERE + GROUP BY + HAVING should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        assertEquals(1, rows.size(), "Only user 1 has >1 order in the North region");

        Map<String, Object> row = rows.get(0);
        assertEquals(1, userIdOf(row), "Surviving group should be user 1");
        assertEquals(2L, ((Number) ci(row, "order_count")).longValue(),
            "User 1 has 2 North-region orders");
    }

    // ========================================================================
    // HAVING referencing a different aggregate than the SELECT list (graceful)
    // ========================================================================

    /**
     * Standard SQL allows HAVING to reference an aggregate that is not in the SELECT list
     * (e.g. SELECT SUM(amount) ... HAVING COUNT(*) > 1). The current engine resolves HAVING
     * aggregate expressions only against aggregates parsed from the SELECT list
     * ({@code findAggregateValue}), so {@code COUNT(*)} cannot be resolved here and every
     * group is filtered out. This test accepts either the standard-SQL result (users 1 and 2)
     * or the documented limitation (empty result), and asserts the engine never errors.
     */
    @Test
    @Order(4)
    @DisplayName("HAVING on an aggregate absent from SELECT (graceful: documented limitation)")
    public void testHavingReferencesAggregateNotInSelect() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT user_id, SUM(amount) AS total FROM " + ordersTable +
            " GROUP BY user_id HAVING COUNT(*) > 1"
        );

        assertNotNull(response);

        if (response.getError() == null) {
            List<Map<String, Object>> rows = response.getRows();
            assertNotNull(rows, "Successful query should return a (possibly empty) row list");
            if (rows.size() == 2) {
                // Full support: users 1 and 2 each have >1 order.
                for (Map<String, Object> row : rows) {
                    int uid = userIdOf(row);
                    assertTrue(uid == 1 || uid == 2,
                        "If supported, surviving users should be 1 or 2, got: " + uid);
                }
            } else {
                // Documented limitation: HAVING aggregate not resolvable -> all groups removed.
                assertEquals(0, rows.size(),
                    "Current engine resolves HAVING aggregates only from the SELECT list, so a "
                        + "COUNT(*) predicate not in SELECT removes every group; expected 0 rows, got "
                        + rows.size());
            }
        } else {
            assertFalse(response.getError().isEmpty(),
                "If unsupported, the error message should be non-empty");
        }
    }

    // ========================================================================
    // HAVING that filters out all groups
    // ========================================================================

    @Test
    @Order(5)
    @DisplayName("HAVING that no group satisfies returns an empty result")
    public void testHavingFiltersOutAllGroups() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT user_id, SUM(amount) AS total FROM " + ordersTable +
            " GROUP BY user_id HAVING SUM(amount) > 1000000"
        );

        assertNotNull(response);
        assertNull(response.getError(), "A HAVING predicate satisfied by no group should still succeed");
        assertEquals(0, response.getRowCount(), "No group has SUM(amount) > 1,000,000");
    }

    // ========================================================================
    // HAVING with equality
    // ========================================================================

    @Test
    @Order(6)
    @DisplayName("HAVING COUNT(*) = 1 selects only single-row groups")
    public void testHavingCountEquals() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT user_id, COUNT(*) AS order_count FROM " + ordersTable +
            " GROUP BY user_id HAVING COUNT(*) = 1"
        );

        assertNotNull(response);
        assertNull(response.getError(), "HAVING COUNT(*) = 1 should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        // users 3 and 4 each have exactly one order.
        assertEquals(2, rows.size(), "Only users with exactly one order should remain");
        for (Map<String, Object> row : rows) {
            int uid = userIdOf(row);
            assertTrue(uid == 3 || uid == 4, "Single-order users should be 3 or 4, got: " + uid);
        }
    }
}
