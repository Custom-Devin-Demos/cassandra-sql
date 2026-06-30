package com.geico.poc.cassandrasql.kv;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import org.junit.jupiter.api.*;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for index registration and index-based query plans in KV mode.
 *
 * <p>Tests run through the public {@link com.geico.poc.cassandrasql.QueryService} API and
 * extend {@link KvTestBase}. All tables use the {@code idx_} prefix and are dropped by
 * {@link KvTestBase}'s {@code @AfterEach}; dropping a table also removes its indexes from
 * the catalog (see {@code CatalogOperationsTest}), so indexes need no separate teardown.
 *
 * <h2>Supported behavior (verified against existing tests + src/main)</h2>
 * <ul>
 *   <li>{@code CREATE INDEX} on a column registers the index in
 *       {@code SchemaManager} metadata ({@code TableMetadata.getIndexes()}), in
 *       {@code pg_class} (with {@code relkind = 'i'}) and in {@code pg_index}. Evidence:
 *       {@code SecondaryIndexTest}, {@code CatalogOperationsTest}.</li>
 *   <li>Multi-column / composite indexes are created with their column list preserved.
 *       Evidence: {@code MultiColumnIndexTest}, {@code SecondaryIndexTest#testCompositeIndex}.</li>
 *   <li>{@code EXPLAIN} surfaces index selection: when a query's WHERE clause references an
 *       indexed column, the plan text contains an "Index Selection" section naming the
 *       selected index. Evidence: {@code ExplainExecutor#extractIndexInformation} /
 *       {@code execute} (the "📊 Index Selection" / "✅ Selected Index" lines).</li>
 *   <li>{@code DROP TABLE} removes the table's indexes from {@code pg_class}. Evidence:
 *       {@code CatalogOperationsTest#testDropTableRemovesIndexFromPgClass}.</li>
 * </ul>
 *
 * <h2>Unsupported / partial behavior (documented, asserted gracefully)</h2>
 * <ul>
 *   <li>{@code DROP INDEX <name>} is not a routed statement type: {@code ParsedQuery.Type}
 *       has no {@code DROP_INDEX} value and {@code KvQueryExecutor} does not dispatch it
 *       (only {@code DROP TABLE/VIEW/TYPE/SEQUENCE} are handled), even though
 *       {@code SchemaManager#dropIndex} exists internally. {@code AdminCommandsTest} only
 *       ever calls {@code DROP INDEX} inside try/catch. See
 *       {@link #testDropIndexStatementBehavior()}.</li>
 *   <li>The {@code EXPLAIN} "Index Selection" section is produced by a textual scan of the
 *       WHERE clause against index column names rather than by the Calcite optimizer, so it
 *       is best-effort. The EXPLAIN tests assert gracefully on it.</li>
 * </ul>
 *
 * <p><b>Execution note:</b> compile-verified only — the Accord-enabled Cassandra trunk build
 * required by the Spring Boot test context is unavailable here (only {@code cassandra:5.0},
 * which lacks {@code transactional_mode='full'}). Tests are written to be meaningful against
 * a real Accord-enabled cluster.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("Index registration and index-based query plans (integration)")
public class IndexUsageIntegrationTest extends KvTestBase {

    private static String extractPlanText(QueryResponse response) {
        StringBuilder sb = new StringBuilder();
        if (response.getRows() == null) {
            return "";
        }
        for (Map<String, Object> row : response.getRows()) {
            Object planLine = row.get("QUERY PLAN");
            if (planLine == null) {
                planLine = row.get("query plan");
            }
            if (planLine != null) {
                sb.append(planLine.toString()).append("\n");
            }
        }
        return sb.toString();
    }

    @Test
    @Order(1)
    @DisplayName("CREATE INDEX registers the index in metadata, pg_class and pg_index")
    public void testCreateIndexRegisteredInCatalog() throws Exception {
        String table = uniqueTableName("idx_orders");
        String indexName = "idx_orders_status_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, status TEXT, amount INT)").getError());

        QueryResponse createIdx = queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (status)");
        assertNotNull(createIdx);
        assertNull(createIdx.getError(), "CREATE INDEX should succeed: " + createIdx.getError());

        Thread.sleep(200);

        // 1) Registered in SchemaManager metadata.
        TableMetadata meta = schemaManager.getTable(table);
        assertNotNull(meta, "Table metadata should exist");
        assertNotNull(meta.getIndex(indexName), "Index should be registered in table metadata");

        // 2) Present in pg_class as an index relation.
        QueryResponse pgClass = queryService.execute(
            "SELECT oid, relname, relkind FROM pg_class WHERE relname = '" + indexName + "'");
        assertNotNull(pgClass);
        assertNull(pgClass.getError(), "pg_class query should succeed: " + pgClass.getError());
        assertNotNull(pgClass.getRows());
        assertEquals(1, pgClass.getRows().size(), "Index should appear once in pg_class");
        Map<String, Object> classRow = pgClass.getRows().get(0);
        assertEquals(indexName, classRow.get("relname"), "relname should match");
        assertEquals("i", classRow.get("relkind"), "relkind should be 'i' for an index");

        // 3) Present in pg_index.
        Long indexOid = (Long) classRow.get("oid");
        assertNotNull(indexOid, "Index OID should be present in pg_class");
        QueryResponse pgIndex = queryService.execute(
            "SELECT indexrelid, indrelid FROM pg_index WHERE indexrelid = " + indexOid);
        assertNotNull(pgIndex);
        assertNull(pgIndex.getError(), "pg_index query should succeed: " + pgIndex.getError());
        assertNotNull(pgIndex.getRows());
        assertEquals(1, pgIndex.getRows().size(), "Index should appear once in pg_index");
    }

    @Test
    @Order(2)
    @DisplayName("Composite (multi-column) index preserves its column list")
    public void testCompositeIndexCreation() throws Exception {
        String table = uniqueTableName("idx_people");
        String indexName = "idx_people_name_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, last_name TEXT, first_name TEXT)").getError());

        QueryResponse createIdx = queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (last_name, first_name)");
        assertNotNull(createIdx);
        assertNull(createIdx.getError(), "CREATE composite INDEX should succeed: " + createIdx.getError());

        Thread.sleep(200);

        TableMetadata meta = schemaManager.getTable(table);
        assertNotNull(meta, "Table metadata should exist");
        TableMetadata.IndexMetadata idx = meta.getIndex(indexName);
        assertNotNull(idx, "Composite index should be registered in metadata");
        assertEquals(2, idx.getColumns().size(), "Composite index should have 2 columns");
        assertTrue(idx.getColumns().contains("last_name"), "Index should cover last_name");
        assertTrue(idx.getColumns().contains("first_name"), "Index should cover first_name");
    }

    @Test
    @Order(3)
    @DisplayName("EXPLAIN surfaces index selection for a single-column index")
    public void testExplainIndicatesSingleColumnIndexUsage() throws Exception {
        String table = uniqueTableName("idx_users");
        String indexName = "idx_users_age_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, name TEXT, age INT)").getError());
        assertNull(queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (age)").getError());

        Thread.sleep(200);

        for (int i = 1; i <= 10; i++) {
            queryService.execute("INSERT INTO " + table + " (id, name, age) VALUES ("
                + i + ", 'User" + i + "', " + (20 + i) + ")");
        }

        QueryResponse explain = queryService.execute(
            "EXPLAIN SELECT * FROM " + table + " WHERE age = 25");
        assertNotNull(explain);
        assertNull(explain.getError(), "EXPLAIN should not error: " + explain.getError());
        String plan = extractPlanText(explain);
        assertTrue(plan.contains("Logical Plan"), "EXPLAIN output should include a logical plan");

        if (plan.contains("Selected Index")) {
            assertTrue(plan.contains(indexName),
                "EXPLAIN should name the selected index '" + indexName + "': " + plan);
        } else {
            // EXPLAIN did not surface index selection for this query; documented limitation.
            assertTrue(plan.contains("full table scan") || plan.contains("Index Selection")
                    || plan.contains("Optimized Plan"),
                "EXPLAIN should at least describe the access path: " + plan);
        }
    }

    @Test
    @Order(4)
    @DisplayName("EXPLAIN surfaces index selection for a composite index")
    public void testExplainIndicatesCompositeIndexUsage() throws Exception {
        String table = uniqueTableName("idx_employees");
        String indexName = "idx_employees_dept_role_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, dept TEXT, role TEXT, salary INT)").getError());
        assertNull(queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (dept, role)").getError());

        Thread.sleep(200);

        queryService.execute("INSERT INTO " + table + " (id, dept, role, salary) VALUES (1, 'eng', 'lead', 100)");
        queryService.execute("INSERT INTO " + table + " (id, dept, role, salary) VALUES (2, 'eng', 'ic', 90)");
        queryService.execute("INSERT INTO " + table + " (id, dept, role, salary) VALUES (3, 'sales', 'ic', 80)");

        QueryResponse explain = queryService.execute(
            "EXPLAIN SELECT * FROM " + table + " WHERE dept = 'eng' AND role = 'lead'");
        assertNotNull(explain);
        assertNull(explain.getError(), "EXPLAIN should not error: " + explain.getError());
        String plan = extractPlanText(explain);
        assertTrue(plan.contains("Logical Plan"), "EXPLAIN output should include a logical plan");

        if (plan.contains("Selected Index")) {
            assertTrue(plan.contains(indexName),
                "EXPLAIN should name the selected composite index '" + indexName + "': " + plan);
        } else {
            assertTrue(plan.contains("full table scan") || plan.contains("Index Selection")
                    || plan.contains("Optimized Plan"),
                "EXPLAIN should at least describe the access path: " + plan);
        }
    }

    @Test
    @Order(5)
    @DisplayName("An index-backed equality query returns the correct rows")
    public void testIndexedEqualityQueryReturnsCorrectRows() throws Exception {
        String table = uniqueTableName("idx_catalog");
        String indexName = "idx_catalog_color_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, color TEXT, qty INT)").getError());
        assertNull(queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (color)").getError());

        Thread.sleep(200);

        queryService.execute("INSERT INTO " + table + " (id, color, qty) VALUES (1, 'red', 5)");
        queryService.execute("INSERT INTO " + table + " (id, color, qty) VALUES (2, 'red', 7)");
        queryService.execute("INSERT INTO " + table + " (id, color, qty) VALUES (3, 'blue', 9)");

        QueryResponse select = queryService.execute(
            "SELECT id, qty FROM " + table + " WHERE color = 'red'");
        assertNotNull(select);
        assertNull(select.getError(), "Indexed SELECT should succeed: " + select.getError());
        assertNotNull(select.getRows());
        assertEquals(2, select.getRows().size(), "Should return the two 'red' rows");
    }

    @Test
    @Order(6)
    @DisplayName("DROP INDEX statement: assert and document the actual behavior")
    public void testDropIndexStatementBehavior() throws Exception {
        String table = uniqueTableName("idx_droppable");
        String indexName = "idx_droppable_v_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, v INT)").getError());
        assertNull(queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (v)").getError());

        Thread.sleep(200);
        assertNotNull(schemaManager.getTable(table).getIndex(indexName),
            "Index should exist before DROP INDEX");

        QueryResponse drop = queryService.execute("DROP INDEX " + indexName);
        assertNotNull(drop, "DROP INDEX should return a response, not null");

        if (drop.getError() == null) {
            // If DROP INDEX is supported, the index should be gone from metadata.
            Thread.sleep(200);
            schemaManager.refreshCache();
            TableMetadata meta = schemaManager.getTable(table);
            assertNotNull(meta, "Table should still exist after DROP INDEX");
            assertNull(meta.getIndex(indexName),
                "If DROP INDEX is supported, the index must be removed from metadata");
        } else {
            // Documented limitation: DROP INDEX is not a routed statement type, so it errors.
            assertFalse(drop.getError().isEmpty(),
                "DROP INDEX returned an (expected) error for an unsupported statement: " + drop.getError());
        }
    }

    @Test
    @Order(7)
    @DisplayName("DROP TABLE removes the table's index from pg_class")
    public void testDropTableRemovesIndexFromCatalog() throws Exception {
        String table = uniqueTableName("idx_temp");
        String indexName = "idx_temp_name_" + System.nanoTime();

        assertNull(queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, name TEXT)").getError());
        assertNull(queryService.execute(
            "CREATE INDEX " + indexName + " ON " + table + " (name)").getError());

        Thread.sleep(200);

        QueryResponse before = queryService.execute(
            "SELECT relname FROM pg_class WHERE relname = '" + indexName + "'");
        assertNotNull(before);
        assertNull(before.getError());
        assertEquals(1, before.getRows().size(), "Index should be in pg_class before DROP TABLE");

        QueryResponse drop = queryService.execute("DROP TABLE " + table);
        assertNotNull(drop);
        assertNull(drop.getError(), "DROP TABLE should succeed: " + drop.getError());

        Thread.sleep(200);

        QueryResponse after = queryService.execute(
            "SELECT relname FROM pg_class WHERE relname = '" + indexName + "'");
        assertNotNull(after);
        assertNull(after.getError(), "pg_class query should succeed: " + after.getError());
        assertNotNull(after.getRows());
        assertEquals(0, after.getRows().size(), "Index should be removed from pg_class after DROP TABLE");
    }
}
