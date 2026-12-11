package es.in2.issuanceportal;

import org.springframework.jdbc.core.simple.JdbcClient;

import javax.sql.DataSource;

/**
 * The test database as its superuser, outside the service's pool: fixtures and checks of a tenant's tables, which the
 * pool only reaches inside a transaction of that tenant. Name the tables with their schema
 * ({@code TestTenants.schema}).
 */
public final class AdminDatabase {

    private final JdbcClient jdbc;

    public AdminDatabase(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    public JdbcClient.StatementSpec sql(String sql) {
        return jdbc.sql(sql);
    }
}
