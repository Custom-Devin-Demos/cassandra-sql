package com.geico.poc.cassandrasql.kv;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for FOREIGN KEY constraint enforcement in KV mode.
 *
 * <p>Tests run through the public {@link com.geico.poc.cassandrasql.QueryService} API and
 * extend {@link KvTestBase}. Parent/child tables use the {@code cons_} prefix. Each test
 * creates its own parent/child pair and drops them child-first (a parent cannot be dropped
 * while referenced); {@link KvTestBase}'s {@code @AfterEach} acts as a backstop.
 *
 * <h2>Supported behavior (verified against {@code ForeignKeyConstraintTest} + src/main)</h2>
 * <ul>
 *   <li>FOREIGN KEY constraints are enforced <em>synchronously</em> at write time (not only
 *       by the background {@code ConstraintViolationCheckerJob}):
 *       <ul>
 *         <li>INSERT of a child referencing an existing parent succeeds; referencing a
 *             non-existent parent returns an error containing
 *             {@code "FOREIGN KEY constraint violation"}.</li>
 *         <li>UPDATE of a child to a non-existent parent is rejected with the same error.</li>
 *         <li>DELETE of a parent that is still referenced is rejected (error mentions the
 *             FK violation / that the row is "referenced by" a child). Deleting the child
 *             first then the parent succeeds (default ON DELETE NO ACTION).</li>
 *         <li>NULL foreign-key values are allowed (they do not reference anything).</li>
 *         <li>Multi-column and named foreign keys behave the same; named-FK violation
 *             errors include the constraint name.</li>
 *         <li>{@code CREATE TABLE} with a FK to a non-existent table fails with an error
 *             containing {@code "does not exist"}.</li>
 *       </ul>
 *       Evidence: {@code ForeignKeyConstraintTest}, {@code KvQueryExecutor} (FK enforcement),
 *       {@code ConstraintViolationCheckerJob#checkForeignKeyConstraints}.</li>
 * </ul>
 *
 * <p><b>Execution note:</b> compile-verified only — the Accord-enabled Cassandra trunk build
 * required by the Spring Boot test context is unavailable in this environment (only
 * {@code cassandra:5.0}, which lacks {@code transactional_mode='full'}). Tests are written
 * to be meaningful against a real Accord-enabled cluster.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("FOREIGN KEY constraint enforcement (integration)")
public class ForeignKeyIntegrationTest extends KvTestBase {

    private void dropChildThenParent(String childTable, String parentTable) {
        try {
            queryService.execute("DROP TABLE IF EXISTS " + childTable);
            Thread.sleep(100);
            queryService.execute("DROP TABLE IF EXISTS " + parentTable);
        } catch (Exception e) {
            // Ignore cleanup errors; base @AfterEach is a backstop.
        }
    }

    @Test
    @Order(1)
    @DisplayName("Valid child reference succeeds; non-existent parent is rejected")
    public void testInsertChildEnforcesForeignKey() throws Exception {
        String parent = uniqueTableName("cons_fk_parent");
        String child = uniqueTableName("cons_fk_child");

        QueryResponse createParent = queryService.execute(
            "CREATE TABLE " + parent + " (id INT PRIMARY KEY, name TEXT)");
        assertNotNull(createParent);
        assertNull(createParent.getError(), "CREATE parent should succeed: " + createParent.getError());

        Thread.sleep(200);

        QueryResponse createChild = queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, parent_id INT, "
                + "FOREIGN KEY (parent_id) REFERENCES " + parent + "(id))");
        assertNotNull(createChild);
        assertNull(createChild.getError(), "CREATE child should succeed: " + createChild.getError());

        Thread.sleep(200);

        assertNull(queryService.execute(
            "INSERT INTO " + parent + " (id, name) VALUES (1, 'Parent 1')").getError());

        Thread.sleep(100);

        // Valid reference.
        QueryResponse validChild = queryService.execute(
            "INSERT INTO " + child + " (id, parent_id) VALUES (1, 1)");
        assertNotNull(validChild);
        assertNull(validChild.getError(), "INSERT child with valid FK should succeed: " + validChild.getError());

        // Invalid reference.
        QueryResponse invalidChild = queryService.execute(
            "INSERT INTO " + child + " (id, parent_id) VALUES (2, 999)");
        assertNotNull(invalidChild);
        assertNotNull(invalidChild.getError(), "INSERT child with invalid FK must be rejected");
        assertTrue(invalidChild.getError().contains("FOREIGN KEY constraint violation"),
            "Error should mention FOREIGN KEY constraint: " + invalidChild.getError());

        dropChildThenParent(child, parent);
    }

    @Test
    @Order(2)
    @DisplayName("NULL foreign key value is allowed")
    public void testForeignKeyAllowsNull() throws Exception {
        String parent = uniqueTableName("cons_fk_parent");
        String child = uniqueTableName("cons_fk_child");

        assertNull(queryService.execute(
            "CREATE TABLE " + parent + " (id INT PRIMARY KEY, name TEXT)").getError());
        Thread.sleep(200);
        assertNull(queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, parent_id INT, "
                + "FOREIGN KEY (parent_id) REFERENCES " + parent + "(id))").getError());
        Thread.sleep(200);

        QueryResponse nullFk = queryService.execute(
            "INSERT INTO " + child + " (id, parent_id) VALUES (1, NULL)");
        assertNotNull(nullFk);
        assertNull(nullFk.getError(), "INSERT child with NULL FK should succeed: " + nullFk.getError());

        dropChildThenParent(child, parent);
    }

    @Test
    @Order(3)
    @DisplayName("Deleting a referenced parent is rejected; child-first delete succeeds")
    public void testDeleteReferencedParentRejected() throws Exception {
        String parent = uniqueTableName("cons_fk_parent");
        String child = uniqueTableName("cons_fk_child");

        assertNull(queryService.execute(
            "CREATE TABLE " + parent + " (id INT PRIMARY KEY, name TEXT)").getError());
        Thread.sleep(200);
        assertNull(queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, parent_id INT, "
                + "FOREIGN KEY (parent_id) REFERENCES " + parent + "(id))").getError());
        Thread.sleep(200);

        assertNull(queryService.execute(
            "INSERT INTO " + parent + " (id, name) VALUES (1, 'Parent 1')").getError());
        assertNull(queryService.execute(
            "INSERT INTO " + child + " (id, parent_id) VALUES (1, 1)").getError());
        Thread.sleep(100);

        // Deleting the still-referenced parent is rejected.
        QueryResponse deleteParent = queryService.execute(
            "DELETE FROM " + parent + " WHERE id = 1");
        assertNotNull(deleteParent);
        assertNotNull(deleteParent.getError(), "DELETE of referenced parent must be rejected");
        assertTrue(deleteParent.getError().contains("FOREIGN KEY constraint violation")
                || deleteParent.getError().contains("referenced by"),
            "Error should mention the FK violation: " + deleteParent.getError());

        // Deleting child first, then parent, succeeds.
        QueryResponse deleteChild = queryService.execute(
            "DELETE FROM " + child + " WHERE id = 1");
        assertNotNull(deleteChild);
        assertNull(deleteChild.getError(), "DELETE child should succeed: " + deleteChild.getError());

        Thread.sleep(100);

        QueryResponse deleteParent2 = queryService.execute(
            "DELETE FROM " + parent + " WHERE id = 1");
        assertNotNull(deleteParent2);
        assertNull(deleteParent2.getError(), "DELETE parent after child should succeed: " + deleteParent2.getError());

        dropChildThenParent(child, parent);
    }

    @Test
    @Order(4)
    @DisplayName("Updating a child to a non-existent parent is rejected")
    public void testUpdateChildToInvalidParentRejected() throws Exception {
        String parent = uniqueTableName("cons_fk_parent");
        String child = uniqueTableName("cons_fk_child");

        assertNull(queryService.execute(
            "CREATE TABLE " + parent + " (id INT PRIMARY KEY, name TEXT)").getError());
        Thread.sleep(200);
        assertNull(queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, parent_id INT, "
                + "FOREIGN KEY (parent_id) REFERENCES " + parent + "(id))").getError());
        Thread.sleep(200);

        assertNull(queryService.execute(
            "INSERT INTO " + parent + " (id, name) VALUES (1, 'Parent 1')").getError());
        Thread.sleep(200);
        assertNull(queryService.execute(
            "INSERT INTO " + child + " (id, parent_id) VALUES (1, 1)").getError());
        Thread.sleep(200);

        QueryResponse update = queryService.execute(
            "UPDATE " + child + " SET parent_id = 999 WHERE id = 1");
        assertNotNull(update);
        assertNotNull(update.getError(), "UPDATE child to a non-existent parent must be rejected");
        assertTrue(update.getError().contains("FOREIGN KEY constraint violation"),
            "Error should mention FOREIGN KEY constraint: " + update.getError());

        dropChildThenParent(child, parent);
    }

    @Test
    @Order(5)
    @DisplayName("Multi-column FOREIGN KEY: valid tuple succeeds, invalid tuple is rejected")
    public void testMultiColumnForeignKey() throws Exception {
        String parent = uniqueTableName("cons_fk_parent");
        String child = uniqueTableName("cons_fk_child");

        assertNull(queryService.execute(
            "CREATE TABLE " + parent + " (dept_id INT, emp_id INT, name TEXT, "
                + "PRIMARY KEY (dept_id, emp_id))").getError());
        Thread.sleep(200);
        assertNull(queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, dept_id INT, emp_id INT, "
                + "FOREIGN KEY (dept_id, emp_id) REFERENCES " + parent + "(dept_id, emp_id))").getError());
        Thread.sleep(200);

        assertNull(queryService.execute(
            "INSERT INTO " + parent + " (dept_id, emp_id, name) VALUES (1, 100, 'Alice')").getError());
        Thread.sleep(100);

        QueryResponse valid = queryService.execute(
            "INSERT INTO " + child + " (id, dept_id, emp_id) VALUES (1, 1, 100)");
        assertNotNull(valid);
        assertNull(valid.getError(), "INSERT with valid multi-column FK should succeed: " + valid.getError());

        QueryResponse invalid = queryService.execute(
            "INSERT INTO " + child + " (id, dept_id, emp_id) VALUES (2, 1, 999)");
        assertNotNull(invalid);
        assertNotNull(invalid.getError(), "INSERT with invalid multi-column FK must be rejected");
        assertTrue(invalid.getError().contains("FOREIGN KEY constraint violation"),
            "Error should mention FOREIGN KEY constraint: " + invalid.getError());

        dropChildThenParent(child, parent);
    }

    @Test
    @Order(6)
    @DisplayName("Named FOREIGN KEY: violation error includes the constraint name")
    public void testNamedForeignKeyErrorMentionsName() throws Exception {
        String parent = uniqueTableName("cons_fk_parent");
        String child = uniqueTableName("cons_fk_child");

        assertNull(queryService.execute(
            "CREATE TABLE " + parent + " (id INT PRIMARY KEY, name TEXT)").getError());
        Thread.sleep(200);
        assertNull(queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, parent_id INT, "
                + "CONSTRAINT fk_cons_parent FOREIGN KEY (parent_id) REFERENCES " + parent + "(id))").getError());
        Thread.sleep(200);

        QueryResponse invalid = queryService.execute(
            "INSERT INTO " + child + " (id, parent_id) VALUES (1, 999)");
        assertNotNull(invalid);
        assertNotNull(invalid.getError(), "INSERT with invalid FK must be rejected");
        assertTrue(invalid.getError().contains("fk_cons_parent"),
            "Error should mention the constraint name 'fk_cons_parent': " + invalid.getError());

        dropChildThenParent(child, parent);
    }

    @Test
    @Order(7)
    @DisplayName("FOREIGN KEY referencing a non-existent table fails at CREATE TABLE")
    public void testForeignKeyReferencesNonExistentTable() throws Exception {
        String child = uniqueTableName("cons_fk_child");

        QueryResponse create = queryService.execute(
            "CREATE TABLE " + child + " (id INT PRIMARY KEY, parent_id INT, "
                + "FOREIGN KEY (parent_id) REFERENCES cons_fk_missing_parent(id))");
        assertNotNull(create);
        assertNotNull(create.getError(), "CREATE TABLE referencing a non-existent table must fail");
        assertTrue(create.getError().contains("does not exist"),
            "Error should mention that the referenced table does not exist: " + create.getError());
    }
}
