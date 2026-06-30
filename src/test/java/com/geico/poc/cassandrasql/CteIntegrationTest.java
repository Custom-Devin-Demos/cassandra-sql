package com.geico.poc.cassandrasql;

import com.geico.poc.cassandrasql.dto.QueryResponse;
import com.geico.poc.cassandrasql.kv.KvTestBase;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for Common Table Expressions (CTEs / {@code WITH} clause).
 *
 * <p><b>Support status: UNSUPPORTED.</b> CTEs are not implemented in this layer.
 * Evidence:
 * <ul>
 *   <li>{@code validation/SqlValidator.preParseValidation} adds the error
 *       "Common Table Expressions (WITH clause) are not yet implemented" for any
 *       statement beginning with {@code WITH }.</li>
 *   <li>{@code CalciteParser.parse} only recognizes statements starting with
 *       SELECT/INSERT/CREATE/etc.; a {@code WITH ...} statement falls through to
 *       {@code throw new IllegalArgumentException("Unsupported SQL type: ...")}.</li>
 * </ul>
 *
 * <p>Because the limitation lives in the Java layer (not in Cassandra/Accord),
 * a {@code WITH} query will be rejected the same way on a real Accord-enabled
 * cluster. These tests therefore assert the limitation, but do so defensively:
 * a thrown exception OR a non-null {@code getError()} both count as the expected
 * "unsupported" signal, and if CTEs ever become supported the success branch
 * verifies correct results instead of hard-failing.
 *
 * <p>NOTE: Compile-verified only; not executed (no Accord-enabled Cassandra
 * available in this environment).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class CteIntegrationTest extends KvTestBase {

    private String usersTable;
    private String ordersTable;

    @BeforeEach
    public void setUp() throws Exception {
        usersTable = uniqueTableName("cq_cte_users");
        ordersTable = uniqueTableName("cq_cte_orders");

        queryService.execute("DROP TABLE IF EXISTS " + usersTable);
        queryService.execute("DROP TABLE IF EXISTS " + ordersTable);

        queryService.execute("CREATE TABLE " + usersTable + " (id INT PRIMARY KEY, name TEXT, age INT)");
        queryService.execute("CREATE TABLE " + ordersTable + " (id INT PRIMARY KEY, user_id INT, amount INT)");

        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (1, 'Alice', 25)", usersTable));
        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (2, 'Bob', 30)", usersTable));
        queryService.execute(String.format("INSERT INTO %s (id, name, age) VALUES (3, 'Charlie', 35)", usersTable));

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

    /**
     * Executes a CTE statement and asserts the current (unsupported) behavior.
     *
     * @param sql                        the {@code WITH ...} statement
     * @param expectedRowCountIfSupported expected rows if CTEs ever become supported
     */
    private void assertCteUnsupportedOrCorrect(String sql, int expectedRowCountIfSupported) {
        QueryResponse response = null;
        String limitationSignal = null;
        try {
            response = queryService.execute(sql);
        } catch (Exception e) {
            limitationSignal = (e.getMessage() != null) ? e.getMessage() : e.toString();
        }

        if (response != null && response.getError() == null) {
            // CTEs are implemented in this build: verify correctness.
            assertEquals(expectedRowCountIfSupported, response.getRowCount(),
                "CTE query should return the expected number of rows when supported");
        } else {
            String signal = (response != null) ? response.getError() : limitationSignal;
            assertNotNull(signal,
                "CTEs are unsupported; expected either an exception or a non-null error response");
            assertFalse(signal.trim().isEmpty(),
                "Unsupported-CTE signal should carry a descriptive message, got: '" + signal + "'");
        }
    }

    @Test
    @Order(1)
    @DisplayName("Single CTE is rejected as unsupported (WITH clause not implemented)")
    public void testSingleCte() {
        String sql = String.format(
            "WITH adults AS (SELECT id, name FROM %s WHERE age >= 30) SELECT * FROM adults",
            usersTable
        );

        // Fixtures: Bob (30) and Charlie (35) -> 2 rows if CTEs were supported.
        assertCteUnsupportedOrCorrect(sql, 2);
    }

    @Test
    @Order(2)
    @DisplayName("Multiple CTEs are rejected as unsupported (WITH clause not implemented)")
    public void testMultipleCtes() {
        String sql = String.format(
            "WITH adults AS (SELECT id, name FROM %s WHERE age >= 30), "
                + "big_orders AS (SELECT user_id FROM %s WHERE amount >= 150) "
                + "SELECT * FROM adults WHERE id IN (SELECT user_id FROM big_orders)",
            usersTable, ordersTable
        );

        // adults = {Bob(2), Charlie(3)}; big_orders user_ids = {1, 2} -> Bob only -> 1 row.
        assertCteUnsupportedOrCorrect(sql, 1);
    }

    @Test
    @Order(3)
    @DisplayName("CTE referenced in a JOIN is rejected as unsupported (WITH clause not implemented)")
    public void testCteReferencedInJoin() {
        String sql = String.format(
            "WITH user_totals AS (SELECT user_id, SUM(amount) AS total FROM %s GROUP BY user_id) "
                + "SELECT u.name, t.total FROM %s u JOIN user_totals t ON u.id = t.user_id",
            ordersTable, usersTable
        );

        // user_totals = {user 1 -> 300, user 2 -> 150}; joined to users -> 2 rows.
        assertCteUnsupportedOrCorrect(sql, 2);
    }
}
