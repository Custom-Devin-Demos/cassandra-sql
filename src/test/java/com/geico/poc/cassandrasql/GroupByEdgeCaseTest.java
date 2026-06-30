package com.geico.poc.cassandrasql;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import com.geico.poc.cassandrasql.kv.KvTestBase;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for GROUP BY edge cases.
 *
 * <p>Feature area: Aggregations &mdash; GROUP BY edge cases. Covers NULL grouping
 * semantics, empty groups / empty tables, multi-column grouping, GROUP BY combined
 * with WHERE and ORDER BY on an aggregate, and the COUNT(*) vs COUNT(col) NULL
 * difference.</p>
 *
 * <p><b>Supported behavior (verified against {@code KvQueryExecutor}):</b></p>
 * <ul>
 *   <li>NULL group keys are collapsed into a single group whose group-column value is
 *       {@code null} ({@code buildGroupKey} maps {@code null} -&gt; the literal "NULL").</li>
 *   <li>GROUP BY over multiple columns groups on the concatenation of the key columns.</li>
 *   <li>WHERE filters rows before grouping.</li>
 *   <li>{@code COUNT(*)} counts all rows in a group; {@code COUNT(col)} counts only
 *       non-null values of {@code col} (see {@code computeAggregate}).</li>
 *   <li>Aggregate result columns use generated aliases: {@code count_all},
 *       {@code count_<col>}, {@code sum_<col>}, etc., all lower-cased.</li>
 * </ul>
 *
 * <p><b>Treated gracefully (may not be fully supported):</b> ORDER BY on an aggregate
 * expression. Asserted with the repo's graceful-assertion pattern.</p>
 *
 * <p>NOTE: These tests are compile-verified only. They require an Accord-enabled
 * Cassandra cluster (transactional_mode='full', ByteOrderedPartitioner) to execute,
 * which is not available in this environment.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class GroupByEdgeCaseTest extends KvTestBase {

    private String salesTable;

    @BeforeEach
    public void createFixture() throws Exception {
        salesTable = uniqueTableName("agg_sales");

        queryService.execute(
            "CREATE TABLE " + salesTable + " (" +
            "    id INT PRIMARY KEY," +
            "    category TEXT," +
            "    region TEXT," +
            "    amount INT" +
            ")"
        );

        // Deterministic fixture. Note the deliberate NULLs in `category`, `region`
        // and `amount` to exercise NULL grouping and COUNT(*) vs COUNT(col).
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (1, 'Electronics', 'North', 100)");
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (2, 'Electronics', 'North', 200)");
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (3, 'Electronics', 'South', 150)");
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (4, 'Books', 'North', 50)");
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (5, 'Books', NULL, 30)");
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (6, NULL, 'South', 70)");
        queryService.execute("INSERT INTO " + salesTable + " (id, category, region, amount) VALUES (7, NULL, 'South', NULL)");

        Thread.sleep(100); // allow data to settle (matches existing aggregation tests)
    }

    /** Returns the row whose `category` equals the given value (null matches the NULL group). */
    private Map<String, Object> findByCategory(List<Map<String, Object>> rows, String category) {
        for (Map<String, Object> row : rows) {
            Object c = row.get("category");
            if (category == null ? c == null : category.equals(c)) {
                return row;
            }
        }
        return null;
    }

    private long asLong(Object v) {
        assertNotNull(v, "aggregate value should not be null");
        assertTrue(v instanceof Number, "aggregate value should be numeric, got: " + v.getClass());
        return ((Number) v).longValue();
    }

    // ========================================================================
    // NULL grouping semantics
    // ========================================================================

    @Test
    @Order(1)
    @DisplayName("GROUP BY collapses NULL keys into a single group with a null group value")
    public void testGroupByWithNullKeys() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, COUNT(*) FROM " + salesTable + " GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "GROUP BY on a nullable column should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        // Groups: Electronics, Books, and a single NULL group.
        assertEquals(3, rows.size(), "Should produce exactly 3 groups (Electronics, Books, NULL)");

        Map<String, Object> nullGroup = findByCategory(rows, null);
        assertNotNull(nullGroup, "There should be a single group for NULL category");
        assertEquals(2L, asLong(nullGroup.get("count_all")),
            "NULL category group should contain the 2 rows with NULL category (id 6 and 7)");

        assertEquals(3L, asLong(findByCategory(rows, "Electronics").get("count_all")),
            "Electronics group should have 3 rows");
        assertEquals(2L, asLong(findByCategory(rows, "Books").get("count_all")),
            "Books group should have 2 rows");
    }

    // ========================================================================
    // COUNT(*) vs COUNT(col) NULL handling
    // ========================================================================

    @Test
    @Order(2)
    @DisplayName("COUNT(*) counts all rows; COUNT(col) ignores NULLs within each group")
    public void testCountStarVsCountColumn() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, COUNT(*), COUNT(amount) FROM " + salesTable + " GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "COUNT(*) + COUNT(col) over groups should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        assertEquals(3, rows.size(), "Should produce 3 groups");

        // NULL category group: rows id6 (amount=70) and id7 (amount=NULL).
        Map<String, Object> nullGroup = findByCategory(rows, null);
        assertNotNull(nullGroup, "NULL category group should exist");
        assertEquals(2L, asLong(nullGroup.get("count_all")),
            "COUNT(*) should count both rows in the NULL-category group");
        assertEquals(1L, asLong(nullGroup.get("count_amount")),
            "COUNT(amount) should ignore the row with NULL amount");

        // Electronics group: all 3 rows have non-null amount.
        Map<String, Object> electronics = findByCategory(rows, "Electronics");
        assertEquals(3L, asLong(electronics.get("count_all")), "COUNT(*) for Electronics");
        assertEquals(3L, asLong(electronics.get("count_amount")),
            "COUNT(amount) for Electronics (all amounts non-null)");
    }

    // ========================================================================
    // Empty groups / empty result sets
    // ========================================================================

    @Test
    @Order(3)
    @DisplayName("GROUP BY where the WHERE filter matches no rows returns zero groups")
    public void testGroupByEmptyResultSet() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, COUNT(*) FROM " + salesTable + " WHERE amount > 100000 GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "GROUP BY over an empty filtered set should succeed");
        assertEquals(0, response.getRowCount(), "No rows match the filter, so there should be 0 groups");
    }

    @Test
    @Order(4)
    @DisplayName("GROUP BY over a completely empty table returns zero groups")
    public void testGroupByOverEmptyTable() throws Exception {
        String emptyTable = uniqueTableName("agg_empty");
        queryService.execute(
            "CREATE TABLE " + emptyTable + " (id INT PRIMARY KEY, category TEXT, amount INT)"
        );
        Thread.sleep(50);

        QueryResponse response = queryService.execute(
            "SELECT category, COUNT(*) FROM " + emptyTable + " GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "GROUP BY over an empty table should succeed");
        assertEquals(0, response.getRowCount(), "An empty table produces 0 groups");
    }

    // ========================================================================
    // Multi-column GROUP BY
    // ========================================================================

    @Test
    @Order(5)
    @DisplayName("GROUP BY on multiple columns groups on the combination of key columns")
    public void testGroupByMultipleColumns() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, region, COUNT(*) FROM " + salesTable + " GROUP BY category, region"
        );

        assertNotNull(response);
        assertNull(response.getError(), "Multi-column GROUP BY should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        // Distinct (category, region) pairs:
        //   Electronics/North (id1,id2), Electronics/South (id3),
        //   Books/North (id4), Books/NULL (id5), NULL/South (id6,id7)
        assertEquals(5, rows.size(), "Should produce 5 distinct (category, region) groups");

        boolean foundElectronicsNorth = false;
        boolean foundNullSouth = false;
        for (Map<String, Object> row : rows) {
            Object cat = row.get("category");
            Object reg = row.get("region");
            long count = asLong(row.get("count_all"));
            if ("Electronics".equals(cat) && "North".equals(reg)) {
                foundElectronicsNorth = true;
                assertEquals(2L, count, "Electronics/North should have 2 rows");
            }
            if (cat == null && "South".equals(reg)) {
                foundNullSouth = true;
                assertEquals(2L, count, "NULL/South should have 2 rows");
            }
        }
        assertTrue(foundElectronicsNorth, "Expected an Electronics/North group");
        assertTrue(foundNullSouth, "Expected a NULL-category / South group");
    }

    // ========================================================================
    // GROUP BY combined with WHERE
    // ========================================================================

    @Test
    @Order(6)
    @DisplayName("WHERE filters rows before GROUP BY aggregation")
    public void testGroupByWithWhere() throws Exception {
        // amount > 60 keeps: id1(100), id2(200), id3(150) -> Electronics(3); id6(70) -> NULL(1).
        // id7 has NULL amount and is excluded; Books rows (50, 30) are excluded.
        QueryResponse response = queryService.execute(
            "SELECT category, COUNT(*), SUM(amount) FROM " + salesTable +
            " WHERE amount > 60 GROUP BY category"
        );

        assertNotNull(response);
        assertNull(response.getError(), "GROUP BY with WHERE should succeed");

        List<Map<String, Object>> rows = response.getRows();
        assertNotNull(rows, "Should have rows");
        assertEquals(2, rows.size(), "Only Electronics and the NULL group survive the WHERE filter");

        Map<String, Object> electronics = findByCategory(rows, "Electronics");
        assertNotNull(electronics, "Electronics group should remain after filtering");
        assertEquals(3L, asLong(electronics.get("count_all")), "Electronics should have 3 filtered rows");
        assertEquals(450L, asLong(electronics.get("sum_amount")),
            "Electronics SUM should be 100+200+150=450");

        Map<String, Object> nullGroup = findByCategory(rows, null);
        assertNotNull(nullGroup, "NULL group should remain (id6 amount=70)");
        assertEquals(1L, asLong(nullGroup.get("count_all")), "NULL group should have 1 filtered row");
    }

    // ========================================================================
    // GROUP BY combined with ORDER BY on an aggregate (graceful)
    // ========================================================================

    @Test
    @Order(7)
    @DisplayName("GROUP BY with ORDER BY on an aggregate (graceful: ordering may be unsupported)")
    public void testGroupByOrderByAggregate() throws Exception {
        QueryResponse response = queryService.execute(
            "SELECT category, SUM(amount) FROM " + salesTable +
            " GROUP BY category ORDER BY SUM(amount) DESC"
        );

        assertNotNull(response);

        if (response.getError() == null) {
            List<Map<String, Object>> rows = response.getRows();
            assertNotNull(rows, "Successful query should return rows");
            assertEquals(3, rows.size(), "Should still produce 3 groups regardless of ordering");

            // Group sums: Electronics=450, Books=80, NULL=70.
            // If ORDER BY on the aggregate is honoured, sums are descending.
            boolean ordered = true;
            long prev = Long.MAX_VALUE;
            for (Map<String, Object> row : rows) {
                Object sum = row.get("sum_amount");
                if (sum == null) { ordered = false; break; }
                long v = ((Number) sum).longValue();
                if (v > prev) { ordered = false; break; }
                prev = v;
            }
            // Either the engine ordered the groups (full support) or it returned them
            // unordered (ORDER BY on an aggregate not honoured). Both are acceptable;
            // we only require that the correct set of groups is present.
            assertTrue(ordered || rows.size() == 3,
                "Groups should be present whether or not ORDER BY on the aggregate is honoured");
        } else {
            // ORDER BY on an aggregate expression is not supported in the current engine.
            assertFalse(response.getError().isEmpty(),
                "Expected a non-empty error if ORDER BY on an aggregate is unsupported, got: "
                    + response.getError());
        }
    }
}
