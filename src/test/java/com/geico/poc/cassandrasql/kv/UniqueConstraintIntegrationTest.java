package com.geico.poc.cassandrasql.kv;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for UNIQUE constraint enforcement in KV mode.
 *
 * <p>These tests exercise the constraint-enforcement code paths through the public
 * {@link com.geico.poc.cassandrasql.QueryService#execute(String)} API. They extend
 * {@link KvTestBase}, which autowires the query service / schema manager and drops every
 * table created via {@link #uniqueTableName(String)} in {@code @AfterEach}. All tables use
 * the {@code cons_} prefix so they never collide with other test areas.
 *
 * <h2>Supported behavior (verified against existing tests + src/main)</h2>
 * <ul>
 *   <li>Inline column UNIQUE ({@code email TEXT UNIQUE}), table-level UNIQUE
 *       ({@code UNIQUE(col)}), multi-column UNIQUE and named UNIQUE constraints are
 *       enforced <em>synchronously</em> at write time. A duplicate INSERT/UPDATE returns
 *       an error whose message contains {@code "UNIQUE constraint violation"} (and the
 *       constraint name for named constraints). Evidence:
 *       {@code UniqueConstraintTest}, {@code KvQueryExecutor} (UNIQUE enforcement),
 *       {@code ConstraintViolationCheckerJob#checkUniqueConstraints}.</li>
 *   <li>NULLs do not participate in UNIQUE: multiple NULL values are allowed. Evidence:
 *       {@code ConstraintViolationCheckerJob} skips rows with NULL in unique columns;
 *       {@code UniqueConstraintTest#testUniqueConstraintWithNulls}.</li>
 *   <li>Updating a row to its own existing value (no-op) is allowed.</li>
 * </ul>
 *
 * <h2>Unsupported / partial behavior (documented, asserted gracefully)</h2>
 * <ul>
 *   <li>{@code CREATE UNIQUE INDEX} does NOT enforce uniqueness in KV mode. The executor
 *       parses the statement as an ordinary {@code CREATE INDEX} and always creates a
 *       non-unique index ({@code KvQueryExecutor#executeCreateIndex} calls
 *       {@code schemaManager.createIndex(..., /*unique=*&#47; false)}); the {@code UNIQUE}
 *       keyword is dropped. See {@link #testCreateUniqueIndexDoesNotEnforceUniqueness()}.</li>
 * </ul>
 *
 * <p><b>Execution note:</b> these tests are compile-verified only. They cannot be run in
 * this environment because the Accord-enabled Cassandra trunk build required by the Spring
 * Boot test context is unavailable (only {@code cassandra:5.0} which lacks
 * {@code transactional_mode='full'}). They are written to be meaningful when executed
 * against a real Accord-enabled cluster.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("UNIQUE constraint enforcement (integration)")
public class UniqueConstraintIntegrationTest extends KvTestBase {

    @Test
    @Order(1)
    @DisplayName("Inline UNIQUE: distinct values succeed, duplicate INSERT is rejected")
    public void testInlineUniqueRejectsDuplicate() throws Exception {
        String table = uniqueTableName("cons_users");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, email TEXT UNIQUE)");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE with inline UNIQUE should succeed: " + create.getError());

        Thread.sleep(200);

        QueryResponse insert1 = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (1, 'alice@example.com')");
        assertNotNull(insert1);
        assertNull(insert1.getError(), "First INSERT should succeed: " + insert1.getError());

        // Distinct value succeeds.
        QueryResponse insert2 = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (2, 'bob@example.com')");
        assertNotNull(insert2);
        assertNull(insert2.getError(), "INSERT with distinct value should succeed: " + insert2.getError());

        // Duplicate value is rejected synchronously.
        QueryResponse dup = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (3, 'alice@example.com')");
        assertNotNull(dup);
        assertNotNull(dup.getError(), "Duplicate INSERT must return a UNIQUE violation error");
        assertTrue(dup.getError().contains("UNIQUE constraint violation"),
            "Error should mention UNIQUE constraint: " + dup.getError());
    }

    @Test
    @Order(2)
    @DisplayName("Table-level UNIQUE(col): duplicate INSERT is rejected")
    public void testTableLevelUniqueRejectsDuplicate() throws Exception {
        String table = uniqueTableName("cons_accounts");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, email TEXT, UNIQUE(email))");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE with table-level UNIQUE should succeed: " + create.getError());

        Thread.sleep(200);

        QueryResponse insert1 = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (1, 'dup@example.com')");
        assertNotNull(insert1);
        assertNull(insert1.getError(), "First INSERT should succeed: " + insert1.getError());

        QueryResponse dup = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (2, 'dup@example.com')");
        assertNotNull(dup);
        assertNotNull(dup.getError(), "Duplicate INSERT must return a UNIQUE violation error");
        assertTrue(dup.getError().contains("UNIQUE constraint violation"),
            "Error should mention UNIQUE constraint: " + dup.getError());
    }

    @Test
    @Order(3)
    @DisplayName("Multi-column UNIQUE: only the exact tuple is rejected")
    public void testMultiColumnUniqueConstraint() throws Exception {
        String table = uniqueTableName("cons_people");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, first_name TEXT, last_name TEXT, "
                + "UNIQUE(first_name, last_name))");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE with multi-column UNIQUE should succeed: " + create.getError());

        Thread.sleep(200);

        QueryResponse insert1 = queryService.execute(
            "INSERT INTO " + table + " (id, first_name, last_name) VALUES (1, 'John', 'Doe')");
        assertNotNull(insert1);
        assertNull(insert1.getError(), "First INSERT should succeed: " + insert1.getError());

        // Partial overlaps are allowed.
        QueryResponse sameFirst = queryService.execute(
            "INSERT INTO " + table + " (id, first_name, last_name) VALUES (2, 'John', 'Smith')");
        assertNotNull(sameFirst);
        assertNull(sameFirst.getError(), "Same first name, different last name should succeed: " + sameFirst.getError());

        QueryResponse sameLast = queryService.execute(
            "INSERT INTO " + table + " (id, first_name, last_name) VALUES (3, 'Jane', 'Doe')");
        assertNotNull(sameLast);
        assertNull(sameLast.getError(), "Same last name, different first name should succeed: " + sameLast.getError());

        // Exact duplicate tuple is rejected.
        QueryResponse dup = queryService.execute(
            "INSERT INTO " + table + " (id, first_name, last_name) VALUES (4, 'John', 'Doe')");
        assertNotNull(dup);
        assertNotNull(dup.getError(), "Duplicate tuple must return a UNIQUE violation error");
        assertTrue(dup.getError().contains("UNIQUE constraint violation"),
            "Error should mention UNIQUE constraint: " + dup.getError());
    }

    @Test
    @Order(4)
    @DisplayName("UNIQUE allows multiple NULLs (NULLs are distinct)")
    public void testUniqueAllowsMultipleNulls() throws Exception {
        String table = uniqueTableName("cons_optional");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, email TEXT UNIQUE)");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE should succeed: " + create.getError());

        Thread.sleep(200);

        QueryResponse null1 = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (1, NULL)");
        assertNotNull(null1);
        assertNull(null1.getError(), "First NULL INSERT should succeed: " + null1.getError());

        QueryResponse null2 = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (2, NULL)");
        assertNotNull(null2);
        assertNull(null2.getError(), "Second NULL INSERT should succeed (NULLs do not violate UNIQUE): "
            + null2.getError());

        QueryResponse nonNull = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (3, 'present@example.com')");
        assertNotNull(nonNull);
        assertNull(nonNull.getError(), "Non-NULL INSERT should succeed: " + nonNull.getError());
    }

    @Test
    @Order(5)
    @DisplayName("UPDATE to a duplicate value is rejected; UPDATE to a free value succeeds")
    public void testUpdateToDuplicateRejected() throws Exception {
        String table = uniqueTableName("cons_emails");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, email TEXT UNIQUE)");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE should succeed: " + create.getError());

        Thread.sleep(200);

        assertNull(queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (1, 'alice@example.com')").getError());
        assertNull(queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (2, 'bob@example.com')").getError());

        Thread.sleep(100);

        // Update row 2 onto row 1's value -> rejected.
        QueryResponse collide = queryService.execute(
            "UPDATE " + table + " SET email = 'alice@example.com' WHERE id = 2");
        assertNotNull(collide);
        assertNotNull(collide.getError(), "UPDATE to a duplicate value must return a UNIQUE violation error");
        assertTrue(collide.getError().contains("UNIQUE constraint violation"),
            "Error should mention UNIQUE constraint: " + collide.getError());

        // Update row 2 to a free value -> allowed.
        QueryResponse free = queryService.execute(
            "UPDATE " + table + " SET email = 'charlie@example.com' WHERE id = 2");
        assertNotNull(free);
        assertNull(free.getError(), "UPDATE to a free value should succeed: " + free.getError());

        // No-op update of a row to its own value -> allowed.
        QueryResponse noop = queryService.execute(
            "UPDATE " + table + " SET email = 'alice@example.com' WHERE id = 1");
        assertNotNull(noop);
        assertNull(noop.getError(), "No-op UPDATE to same value should succeed: " + noop.getError());
    }

    @Test
    @Order(6)
    @DisplayName("Named UNIQUE constraint: violation error includes the constraint name")
    public void testNamedUniqueConstraintErrorMentionsName() throws Exception {
        String table = uniqueTableName("cons_named");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, email TEXT, "
                + "CONSTRAINT uk_cons_email UNIQUE(email))");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE with named UNIQUE should succeed: " + create.getError());

        Thread.sleep(200);

        assertNull(queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (1, 'named@example.com')").getError());

        QueryResponse dup = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (2, 'named@example.com')");
        assertNotNull(dup);
        assertNotNull(dup.getError(), "Duplicate INSERT must return a UNIQUE violation error");
        assertTrue(dup.getError().contains("uk_cons_email"),
            "Error should mention the constraint name 'uk_cons_email': " + dup.getError());
    }

    /**
     * Documents that {@code CREATE UNIQUE INDEX} does NOT enforce uniqueness in KV mode:
     * the executor treats it as a plain {@code CREATE INDEX} (the {@code UNIQUE} keyword is
     * dropped and the index is created with {@code unique=false}). The test asserts the
     * actual behavior gracefully so it remains correct regardless of whether a future
     * implementation begins enforcing it.
     */
    @Test
    @Order(7)
    @DisplayName("CREATE UNIQUE INDEX does not enforce uniqueness (documented limitation)")
    public void testCreateUniqueIndexDoesNotEnforceUniqueness() throws Exception {
        String table = uniqueTableName("cons_uidx");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + table + " (id INT PRIMARY KEY, email TEXT)");
        assertNotNull(create);
        assertNull(create.getError(), "CREATE TABLE should succeed: " + create.getError());

        QueryResponse createIdx = queryService.execute(
            "CREATE UNIQUE INDEX uidx_cons_email ON " + table + " (email)");
        assertNotNull(createIdx);
        // The statement is accepted (UNIQUE keyword is ignored).
        assertNull(createIdx.getError(), "CREATE UNIQUE INDEX should be accepted: " + createIdx.getError());

        Thread.sleep(200);

        // The created index is registered but NOT unique.
        TableMetadata meta = schemaManager.getTable(table);
        assertNotNull(meta, "Table metadata should exist");
        TableMetadata.IndexMetadata idx = meta.getIndex("uidx_cons_email");
        assertNotNull(idx, "Index should be registered in metadata");
        assertFalse(idx.isUnique(),
            "CREATE UNIQUE INDEX currently creates a NON-unique index (UNIQUE keyword ignored)");

        assertNull(queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (1, 'dupe@example.com')").getError());

        QueryResponse dup = queryService.execute(
            "INSERT INTO " + table + " (id, email) VALUES (2, 'dupe@example.com')");
        assertNotNull(dup);
        if (dup.getError() == null) {
            // Current behavior: uniqueness is NOT enforced for CREATE UNIQUE INDEX.
            QueryResponse select = queryService.execute(
                "SELECT id FROM " + table + " WHERE email = 'dupe@example.com'");
            assertNotNull(select);
            assertNull(select.getError(), "SELECT should succeed: " + select.getError());
            assertEquals(2, select.getRowCount(),
                "Both duplicate rows persist because CREATE UNIQUE INDEX does not enforce uniqueness");
        } else {
            // If a future build starts enforcing it, the error should be a UNIQUE violation.
            assertTrue(dup.getError().toLowerCase().contains("unique"),
                "If enforced, the error should be a UNIQUE violation: " + dup.getError());
        }
    }
}
