package com.geico.poc.cassandrasql;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import com.geico.poc.cassandrasql.kv.KvTestBase;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for multi-aggregate / multi-column aggregation queries.
 *
 * <p>Feature area: Aggregations &mdash; multiple aggregate functions in a single SELECT,
 * with and without GROUP BY, including aggregates over several distinct columns in one
 * query, and verification of numeric correctness and AVG precision.</p>
 *
 * <p><b>Supported behavior (verified against {@code KvQueryExecutor#computeAggregate}):</b></p>
 * <ul>
 *   <li>{@code COUNT(*)} returns a {@code Long} equal to the number of rows in the group.</li>
 *   <li>{@code SUM} over an all-integer column returns a {@code Long} (never a {@code Double} /
 *       scientific notation); this matches the existing
 *       {@code AggregationWhereClauseTest} assertions.</li>
 *   <li>{@code AVG} returns a {@code Double} carrying full floating-point precision
 *       (e.g. 16/5 = 3.2, not truncated to an integer).</li>
 *   <li>Multiple aggregates and aggregates over several distinct columns can be combined in
 *       one SELECT; each is exposed under its generated alias ({@code sum_amount},
 *       {@code avg_quantity}, {@code count_all}, ...).</li>
 * </ul>
 *
 * <p><b>Observed implementation detail (asserted by value, not by type):</b> {@code MIN}/{@code MAX}
 * are computed through a {@code double} stream, so the current engine returns them as
 * {@code Double} even for integer columns. To remain correct against a future / fixed engine
 * that returns the column's native type, these tests assert the numeric value via
 * {@code Number} and do not pin the concrete class.</p>
 *
 * <p>NOTE: Compile-verified only &mdash; execution requires an Accord-enabled Cassandra
 * cluster which is not available in this environment.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class MultiColumnAggregationTest extends KvTestBase {

    private String metricsTable;

    @BeforeEach
    public void createFixture() throws Exception {
        metricsTable = uniqueTableName("agg_metrics");

        queryService.execute(
            "CREATE TABLE " + metricsTable + " (" +
            "    id INT PRIMARY KEY," +
            "    category TEXT," +
            "    amount INT," +
            "    quantity INT" +
            ")"
        );

        // Category A: amounts 100,200,300 (sum 600), quantities 2,4,6 (sum 12)
        // Category B: amounts 50,150     (sum 200), quantities 1,3   (sum 4)
        // Overall: amount sum 850, quantity sum 16.
        queryService.execute("INSERT INTO " + metricsTable + " (id, category, amount, quantity) VALUES (1, 'A', 100, 2)");
        queryService.execute("INSERT INTO " + metricsTable + " (id, category, amount, quantity) VALUES (2, 'A', 200, 4)");
        queryService.execute("INSERT INTO " + metricsTable + " (id, category, amount, quantity) VALUES (3, 'A', 300, 6)");
        queryService.execute("INSERT INTO " + metricsTable + " (id, category, amount, quantity) VALUES (4, 'B', 50, 1)");
        queryService.execute("INSERT INTO " + metricsTable + " (id, category, amount, quantity) VALUES (5, 'B', 150, 3)");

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

    private double num(Map<String, Object> row, String key) {
        Object v = ci(row, key);
        assertNotNull(v, "Expected aggregate '" + key + "' in row, keys=" + row.keySet());
        assertTrue(v instanceof Number, "Aggregate '" + key + "' should be numeric, got: " + v.getClass());
        return ((Number) v).doubleValue();
    }

    private Map<String, Object> findByCategory(List<Map<String, Object>> rows, String category) {
        for (Map<String, Object> row : rows) {
            if (category.equals(ci(row, "category"))) {
                return row;
            }
        }
        return null;
    }

    // ========================================================================
    // All five aggregates in a single SELECT, no GROUP BY
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("COUNT/SUM/AVG/MIN/MAX combined in a single SELECT without GROUP BY")
    public void testAllAggregatesNoGroupBy() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT COUNT(*), SUM(amount), AVG(amount), MIN(amount), MAX(amount) FROM " + metricsTable
        );

        assertNotNull(response);
        assertNull(response.getError(), "Combined aggregates should succeed");
        assertEquals(1, response.getRowCount(), "Aggregation without GROUP BY returns exactly one row");

        Map<String, Object> row = response.getRows().get(0);
        assertEquals(5L, ((Number) ci(row, "count_all")).longValue(), "COUNT(*) should be 5");
        assertEquals(850.0, num(row, "sum_amount"), 0.0001, "SUM(amount) should be 850");
        assertEquals(170.0, num(row, "avg_amount"), 0.0001, "AVG(amount) should be 850/5 = 170");
        assertEquals(50.0, num(row, "min_amount"), 0.0001, "MIN(amount) should be 50");
        assertEquals(300.0, num(row, "max_amount"), 0.0001, "MAX(amount) should be 300");
    }

    // ========================================================================
    // SUM over an integer column returns Long (no scientific notation)
    // ========================================================================

    @Test
    @Order(2)
    @DisplayName("SUM of an integer column returns a Long, COUNT(*) returns a Long")
    public void testIntegerSumReturnsLong() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT COUNT(*), SUM(amount) FROM " + metricsTable
        );

        assertNotNull(response);
        assertNull(response.getError(), "COUNT + SUM should succeed");

        Map<String, Object> row = response.getRows().get(0);

        Object count = ci(row, "count_all");
        assertTrue(count instanceof Long, "COUNT(*) should be a Long, got: " + count.getClass());
        assertEquals(5L, ((Number) count).longValue());

        Object sum = ci(row, "sum_amount");
        assertTrue(sum instanceof Long,
            "SUM of an integer column should be a Long (matches AggregationWhereClauseTest), got: "
                + sum.getClass());
        assertEquals(850L, ((Number) sum).longValue());
        assertFalse(sum.toString().toLowerCase().contains("e"),
            "Integer SUM must not render in scientific notation, got: " + sum);
    }

    // ========================================================================
    // Aggregates over multiple distinct columns in a single query
    // ========================================================================

    @Test
    @Order(3)
    @DisplayName("Aggregates over multiple distinct columns in one SELECT")
    public void testAggregatesOverMultipleColumns() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT SUM(amount), SUM(quantity), AVG(amount), AVG(quantity) FROM " + metricsTable
        );

        assertNotNull(response);
        assertNull(response.getError(), "Aggregates over multiple columns should succeed");
        assertEquals(1, response.getRowCount(), "Should return one summary row");

        Map<String, Object> row = response.getRows().get(0);
        assertEquals(850.0, num(row, "sum_amount"), 0.0001, "SUM(amount) = 850");
        assertEquals(16.0, num(row, "sum_quantity"), 0.0001, "SUM(quantity) = 2+4+6+1+3 = 16");
        assertEquals(170.0, num(row, "avg_amount"), 0.0001, "AVG(amount) = 170");
        assertEquals(3.2, num(row, "avg_quantity"), 0.0001, "AVG(quantity) = 16/5 = 3.2");
    }

    // ========================================================================
    // AVG precision: fractional result preserved as a Double
    // ========================================================================

    @Test
    @Order(4)
    @DisplayName("AVG preserves fractional precision and is returned as a Double")
    public void testAvgPrecisionIsDouble() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT AVG(quantity) FROM " + metricsTable
        );

        assertNotNull(response);
        assertNull(response.getError(), "AVG should succeed");

        Map<String, Object> row = response.getRows().get(0);
        Object avg = ci(row, "avg_quantity");
        assertNotNull(avg, "AVG(quantity) should be present");
        assertTrue(avg instanceof Double,
            "AVG is computed as a double average and should be a Double, got: " + avg.getClass());
        // 16 / 5 = 3.2 exactly, demonstrating the fraction is not truncated to an int.
        assertEquals(3.2, ((Number) avg).doubleValue(), 0.0001,
            "AVG(quantity) should retain the fractional value 3.2");
    }

    // ========================================================================
    // All five aggregates per group, with GROUP BY
    // ========================================================================

    @Test
    @Order(5)
    @DisplayName("COUNT/SUM/AVG/MIN/MAX combined per group with GROUP BY")
    public void testAllAggregatesWithGroupBy() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, COUNT(*), SUM(amount), AVG(amount), MIN(amount), MAX(amount) FROM " +
            metricsTable + " GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "Combined aggregates with GROUP BY should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        assertEquals(2, rows.size(), "Should produce 2 groups (A and B)");

        Map<String, Object> a = findByCategory(rows, "A");
        assertNotNull(a, "Group A should exist");
        assertEquals(3L, ((Number) ci(a, "count_all")).longValue(), "A COUNT(*) = 3");
        assertEquals(600.0, num(a, "sum_amount"), 0.0001, "A SUM(amount) = 600");
        assertEquals(200.0, num(a, "avg_amount"), 0.0001, "A AVG(amount) = 200");
        assertEquals(100.0, num(a, "min_amount"), 0.0001, "A MIN(amount) = 100");
        assertEquals(300.0, num(a, "max_amount"), 0.0001, "A MAX(amount) = 300");

        Map<String, Object> b = findByCategory(rows, "B");
        assertNotNull(b, "Group B should exist");
        assertEquals(2L, ((Number) ci(b, "count_all")).longValue(), "B COUNT(*) = 2");
        assertEquals(200.0, num(b, "sum_amount"), 0.0001, "B SUM(amount) = 200");
        assertEquals(100.0, num(b, "avg_amount"), 0.0001, "B AVG(amount) = 100");
        assertEquals(50.0, num(b, "min_amount"), 0.0001, "B MIN(amount) = 50");
        assertEquals(150.0, num(b, "max_amount"), 0.0001, "B MAX(amount) = 150");
    }

    // ========================================================================
    // Multiple SUMs over distinct columns per group
    // ========================================================================

    @Test
    @Order(6)
    @DisplayName("Multiple SUMs over distinct columns computed per group")
    public void testMultipleSumsPerGroup() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, SUM(amount), SUM(quantity) FROM " + metricsTable + " GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "Multiple per-group SUMs should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        assertEquals(2, rows.size(), "Should produce 2 groups");

        Map<String, Object> a = findByCategory(rows, "A");
        assertEquals(600.0, num(a, "sum_amount"), 0.0001, "A SUM(amount) = 600");
        assertEquals(12.0, num(a, "sum_quantity"), 0.0001, "A SUM(quantity) = 2+4+6 = 12");

        Map<String, Object> b = findByCategory(rows, "B");
        assertEquals(200.0, num(b, "sum_amount"), 0.0001, "B SUM(amount) = 200");
        assertEquals(4.0, num(b, "sum_quantity"), 0.0001, "B SUM(quantity) = 1+3 = 4");
    }
}
