package es.in2.issuanceportal.shared.tenant;

import com.eudistack.tenancy.TenantContextKeys;
import com.eudistack.tenancy.web.TenantContext;
import com.zaxxer.hikari.HikariDataSource;
import es.in2.issuanceportal.AdminDatabase;
import es.in2.issuanceportal.TestcontainersConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The isolation the pool gives the portal with the SDK's role-based tenancy (EUD-381 task 5), on a real PostgreSQL with
 * the platform users and the schemas migrated by the SDK at startup: outside a transaction the pool reads nothing, a
 * tenant's transaction reaches only its own schema, and every connection goes back to the pool as the pool user.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TenantIsolationIT {

    private static final TenantId SANDBOX = new TenantId("sandbox");
    private static final TenantId KPMG = new TenantId("kpmg");
    private static final String PERMISSION_DENIED = "42501";
    private static final String UNDEFINED_TABLE = "42P01";
    private static final String POOL_USER = TestcontainersConfiguration.APP_USER;
    /** NFR-2: the same load with 2 and with 10 tenants, more transactions at once than the pool has connections. */
    private static final int CONCURRENT_TRANSACTIONS = 30;
    /** Extra tenants for NFR-2: only their roles, which is all a transaction of theirs needs to assume. */
    private static final List<String> EXTRA_TENANTS =
            IntStream.rangeClosed(1, 8).mapToObj(i -> "isolation%02d".formatted(i)).toList();

    @Autowired
    private DataSource dataSource;
    @Autowired
    private JdbcTemplate pool;
    @Autowired
    private TransactionTemplate transactions;
    @Autowired
    private AdminDatabase admin;

    private UUID sandboxJourney;
    private UUID kpmgJourney;

    @BeforeEach
    void rowsInBothTenants() {
        sandboxJourney = journeyRow(SANDBOX);
        kpmgJourney = journeyRow(KPMG);
    }

    @AfterEach
    void removeRows() {
        for (UUID id : List.of(sandboxJourney, kpmgJourney)) {
            for (TenantId tenant : List.of(SANDBOX, KPMG)) {
                admin.sql("DELETE FROM " + TestTenants.schema(tenant) + ".journey WHERE id = :id").param("id", id)
                        .update();
            }
        }
    }

    @Test
    @DisplayName("AC-02 — portalConfig_readInAutocommitWithTenantInContext_isDenied")
    void portalConfig_readInAutocommitWithTenantInContext_isDenied() {
        // No transaction: the SDK assumes no role, so the pool user cannot reach the tenant's schema at all.
        TestTenants.as(SANDBOX, () ->
                assertSqlState(() -> pool.queryForList("SELECT * FROM \"sandbox_issuance_portal\".portal_config"),
                        PERMISSION_DENIED));
        // Without the schema the name does not even resolve: nothing of the tenant is on the pool user's path.
        TestTenants.as(SANDBOX, () ->
                assertSqlState(() -> pool.queryForList("SELECT * FROM portal_config"), UNDEFINED_TABLE));
    }

    @Test
    @DisplayName("AC-02 — portalConfig_readInATransactionOfTheTenant_isAllowed")
    void portalConfig_readInATransactionOfTheTenant_isAllowed() {
        Long rows = inTransactionOf(SANDBOX, () -> pool.queryForObject("SELECT count(*) FROM portal_config", Long.class));

        assertThat(rows).isNotNull();
    }

    @Test
    @DisplayName("AC-03 — anotherTenantsSchema_qualifiedReadsAndWrites_areDenied")
    void anotherTenantsSchema_qualifiedReadsAndWrites_areDenied() {
        String kpmg = TestTenants.schema(KPMG);
        List<String> statements = List.of(
                "SELECT * FROM " + kpmg + ".journey",
                "SELECT * FROM " + kpmg + ".journey_session",
                "SELECT * FROM " + kpmg + ".portal_config",
                "UPDATE " + kpmg + ".journey SET last_activity = now()",
                "DELETE FROM " + kpmg + ".journey_session",
                "INSERT INTO " + kpmg + ".portal_config (tenant, config) VALUES ('sandbox', '{}'::jsonb)");

        for (String statement : statements) {
            assertSqlState(() -> inTransactionOf(SANDBOX, () -> pool.execute(statement)), PERMISSION_DENIED);
        }
        assertThat(admin.sql("SELECT count(*) FROM " + kpmg + ".journey WHERE id = :id").param("id", kpmgJourney)
                .query(Long.class).single()).isOne();
    }

    @Test
    @DisplayName("AC-03 — journey_readInATransactionOfTheTenant_seesOnlyItsOwnRows")
    void journey_readInATransactionOfTheTenant_seesOnlyItsOwnRows() {
        List<UUID> seen = inTransactionOf(SANDBOX, () ->
                pool.queryForList("SELECT id FROM journey", UUID.class));

        assertThat(seen).contains(sandboxJourney).doesNotContain(kpmgJourney);
    }

    @Test
    @DisplayName("AC-04 — connection_afterCommit_isThePoolUserWithItsSearchPath")
    void connection_afterCommit_isThePoolUserWithItsSearchPath() throws SQLException {
        String userSearchPath = autocommitSearchPathOfAFreshConnection();
        try (Connection connection = dataSource.getConnection()) {
            Map<String, String> inside = TestTenants.as(SANDBOX, () -> inTransaction(connection, false));

            assertThat(inside).containsEntry("user", "role_tenant_sandbox");
            assertThat(inside.get("path")).contains("sandbox_issuance_portal");
            assertThat(session(connection)).containsEntry("user", POOL_USER).containsEntry("path", userSearchPath);
        }
    }

    @Test
    @DisplayName("AC-04 — connection_afterRollbackOnAnError_isThePoolUserWithItsSearchPath")
    void connection_afterRollbackOnAnError_isThePoolUserWithItsSearchPath() throws SQLException {
        String userSearchPath = autocommitSearchPathOfAFreshConnection();
        try (Connection connection = dataSource.getConnection()) {
            Map<String, String> inside = TestTenants.as(SANDBOX, () -> inTransaction(connection, true));

            assertThat(inside).containsEntry("user", "role_tenant_sandbox");
            assertThat(session(connection)).containsEntry("user", POOL_USER).containsEntry("path", userSearchPath);
        }
    }

    @Test
    @DisplayName("AC-04, NFR-1 — springTransactions_committedAndRolledBack_leaveNoPooledConnectionInARole")
    void springTransactions_committedAndRolledBack_leaveNoPooledConnectionInARole() {
        HikariDataSource hikari = hikari();
        int size = hikari.getMaximumPoolSize();
        for (int i = 0; i < size * 2; i++) {
            TenantId tenant = i % 2 == 0 ? SANDBOX : KPMG;
            inTransactionOf(tenant, () -> pool.queryForObject("SELECT count(*) FROM journey", Long.class));
            assertSqlState(() -> inTransactionOf(tenant, () -> pool.execute("SELECT * FROM no_such_table")),
                    UNDEFINED_TABLE);
        }

        // Every connection of the pool, borrowed at once so none is skipped, answers as the pool user.
        List<Connection> borrowed = new ArrayList<>();
        try {
            for (int i = 0; i < size; i++) {
                borrowed.add(dataSource.getConnection());
            }
            for (Connection connection : borrowed) {
                assertThat(session(connection)).containsEntry("user", POOL_USER);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            borrowed.forEach(TenantIsolationIT::closeQuietly);
        }
    }

    @Test
    @DisplayName("AC-10 — tenantSchemas_migratedAtStartup_areOwnedByTheFlywayUserNotByThePool")
    void tenantSchemas_migratedAtStartup_areOwnedByTheFlywayUserNotByThePool() {
        for (TenantId tenant : List.of(SANDBOX, KPMG)) {
            String schema = tenant.value() + "_issuance_portal";
            String schemaOwner = admin.sql("SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = :schema")
                    .param("schema", schema).query(String.class).single();
            List<String> tableOwners = admin.sql("SELECT DISTINCT tableowner FROM pg_tables WHERE schemaname = :schema")
                    .param("schema", schema).query(String.class).list();

            assertThat(schemaOwner).isEqualTo(TestcontainersConfiguration.FLYWAY_USER);
            assertThat(tableOwners).containsExactly(TestcontainersConfiguration.FLYWAY_USER);
        }
    }

    @Test
    @DisplayName("ES-04 — transactionWithoutTenant_tenantSchema_isDeniedAndPublicHasNoBusinessTable")
    void transactionWithoutTenant_tenantSchema_isDeniedAndPublicHasNoBusinessTable() {
        assertThat(TenantContext.current()).isEmpty();

        assertSqlState(() -> transactions.execute(status ->
                pool.queryForList("SELECT * FROM \"sandbox_issuance_portal\".journey")), PERMISSION_DENIED);
        assertSqlState(() -> transactions.execute(status ->
                pool.queryForList("SELECT * FROM \"kpmg_issuance_portal\".journey_session")), PERMISSION_DENIED);
        assertSqlState(() -> transactions.execute(status -> pool.queryForList("SELECT * FROM journey")),
                UNDEFINED_TABLE);
    }

    @Test
    @DisplayName("EC-06 — concurrentTransactionsOfTwoTenants_eachAssumesOnlyItsRoleAndCarriesOnlyItsTenant")
    void concurrentTransactionsOfTwoTenants_eachAssumesOnlyItsRoleAndCarriesOnlyItsTenant() throws Exception {
        int perTenant = 25;
        List<TenantId> work = new ArrayList<>();
        for (int i = 0; i < perTenant; i++) {
            work.add(SANDBOX);
            work.add(KPMG);
        }
        CyclicBarrier start = new CyclicBarrier(work.size());
        List<Map<String, String>> seen = new ArrayList<>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Map<String, String>>> results = work.stream().map(tenant -> threads.submit(() -> {
                start.await();
                return TestTenants.as(tenant, () -> transactions.execute(status -> {
                    Map<String, String> row = Map.of(
                            "tenant", tenant.value(),
                            "user", pool.queryForObject("SELECT current_user", String.class),
                            "rows", String.join(",", pool.queryForList("SELECT id::text FROM journey", String.class)),
                            "mdc", String.valueOf(MDC.get(TenantContextKeys.TENANT)));
                    return row;
                }));
            })).toList();
            for (Future<Map<String, String>> result : results) {
                seen.add(result.get());
            }
        }

        assertThat(seen).hasSize(work.size()).allSatisfy(row -> {
            String tenant = row.get("tenant");
            String other = tenant.equals("sandbox") ? kpmgJourney.toString() : sandboxJourney.toString();
            assertThat(row).containsEntry("user", "role_tenant_" + tenant).containsEntry("mdc", tenant);
            assertThat(row.get("rows")).doesNotContain(other);
        });
    }

    @Test
    @DisplayName("NFR-2 — poolConnections_twoAndTenTenants_doNotGrowWithTheTenants")
    void poolConnections_twoAndTenTenants_doNotGrowWithTheTenants() throws Exception {
        createRoles(EXTRA_TENANTS);
        try {
            HikariDataSource hikari = hikari();
            int ceiling = hikari.getMaximumPoolSize();

            int withTwo = connectionsAfterTransactionsOf(hikari, List.of("sandbox", "kpmg"));
            List<String> ten = new ArrayList<>(List.of("sandbox", "kpmg"));
            ten.addAll(EXTRA_TENANTS);
            int withTen = connectionsAfterTransactionsOf(hikari, ten);

            assertThat(withTwo).isLessThanOrEqualTo(ceiling);
            assertThat(withTen).isEqualTo(withTwo);
        } finally {
            dropRoles(EXTRA_TENANTS);
        }
    }

    /**
     * Runs the same load whatever the tenants, {@link #CONCURRENT_TRANSACTIONS} transactions at once spread over them,
     * and returns the physical connections of the pool ({@code hikaricp.connections}). Only the number of tenants
     * changes between two calls, so a difference could only come from them.
     */
    private int connectionsAfterTransactionsOf(HikariDataSource hikari, List<String> tenants) throws Exception {
        List<String> work = IntStream.range(0, CONCURRENT_TRANSACTIONS)
                .mapToObj(i -> tenants.get(i % tenants.size())).toList();
        CyclicBarrier start = new CyclicBarrier(work.size());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> results = work.stream().map(slug -> threads.submit(() -> {
                start.await();
                String[] user = new String[1];
                TenantContext.runWithTenant(slug, () -> user[0] = transactions.execute(status ->
                        pool.queryForObject("SELECT current_user", String.class)));
                return user[0];
            })).toList();
            for (int i = 0; i < results.size(); i++) {
                assertThat(results.get(i).get()).isEqualTo("role_tenant_" + work.get(i));
            }
        }
        return hikari.getHikariPoolMXBean().getTotalConnections();
    }

    private void createRoles(List<String> slugs) {
        for (String slug : slugs) {
            admin.sql("CREATE ROLE role_tenant_" + slug + " NOLOGIN").update();
            admin.sql("GRANT role_tenant_" + slug + " TO " + POOL_USER + " WITH INHERIT FALSE, SET TRUE").update();
        }
    }

    private void dropRoles(List<String> slugs) {
        for (String slug : slugs) {
            admin.sql("DROP ROLE IF EXISTS role_tenant_" + slug).update();
        }
    }

    private HikariDataSource hikari() {
        try {
            return dataSource.unwrap(HikariDataSource.class);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The search_path of the pool user, as a connection that never ran a transaction has it. */
    private String autocommitSearchPathOfAFreshConnection() {
        return admin.sql("SELECT setting FROM pg_settings WHERE name = 'search_path'").query(String.class).single();
    }

    /**
     * One transaction on this physical connection, as Spring would run it: auto-commit off, the statements, then commit,
     * or a failing statement and rollback. Returns who the connection was inside.
     */
    private static Map<String, String> inTransaction(Connection connection, boolean failing) {
        try {
            connection.setAutoCommit(false);
            Map<String, String> inside = session(connection);
            if (failing) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SELECT * FROM \"kpmg_issuance_portal\".journey");
                } catch (SQLException e) {
                    assertThat(e.getSQLState()).isEqualTo(PERMISSION_DENIED);
                }
                connection.rollback();
            } else {
                connection.commit();
            }
            connection.setAutoCommit(true);
            return inside;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> session(Connection connection) {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT current_user, current_setting('search_path')")) {
            result.next();
            return Map.of("user", result.getString(1), "path", result.getString(2));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T inTransactionOf(TenantId tenant, Supplier<T> work) {
        return TestTenants.as(tenant, () -> transactions.execute(status -> work.get()));
    }

    private void inTransactionOf(TenantId tenant, Runnable work) {
        TestTenants.as(tenant, () -> transactions.executeWithoutResult(status -> work.run()));
    }

    private UUID journeyRow(TenantId tenant) {
        UUID id = UUID.randomUUID();
        admin.sql("INSERT INTO " + TestTenants.schema(tenant) + ".journey (id, state, step, created_at, last_activity) "
                + "VALUES (:id, 'in_progress', 'identified', now(), now())").param("id", id).update();
        return id;
    }

    private static void assertSqlState(Runnable statement, String sqlState) {
        assertThatThrownBy(statement::run).satisfies(error -> assertThat(sqlStateOf(error)).isEqualTo(sqlState));
    }

    private static String sqlStateOf(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // The test is over with it.
        }
    }
}
