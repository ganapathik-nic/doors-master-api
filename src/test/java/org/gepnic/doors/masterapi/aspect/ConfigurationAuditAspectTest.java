package org.gepnic.doors.masterapi.aspect;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.gepnic.doors.masterapi.service.ConfigurationAuditService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Savepoint;
import java.util.Map;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class ConfigurationAuditAspectTest {
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="doors.audit.postgresTest", matches="true")
    void postgresSnapshotsSurviveFailuresAndCaptureStatusChanges() throws Exception {
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
            "jdbc:postgresql://localhost:5433/doors_dashboard_adapter_test_preserve_20261111", "postgres", "");
        try (Connection connection = ds.getConnection()) {
            connection.setAutoCommit(false);
            TransactionSynchronizationManager.bindResource(ds, new ConnectionHolder(connection));
            try {
                JdbcTemplate db = new JdbcTemplate(ds);
                db.execute("CREATE TEMP TABLE sql_templates(query_id bigint PRIMARY KEY,unique_name text,status text,sql_text text,governance_note text,proposer_id text,approver_id text) ON COMMIT DROP");
                db.execute("CREATE TEMP TABLE sql_template_authorized_agents(query_id bigint,agent_id text) ON COMMIT DROP");
                db.update("INSERT INTO sql_templates(query_id,unique_name,status) VALUES (121,'audit-test','PENDING')");
                var aspect = new ConfigurationAuditAspect(mock(ConfigurationAuditService.class), db, new ObjectMapper());
                Object entity = ReflectionTestUtils.invokeMethod(aspect, "entity", "/templates/status/121", Map.of());
                for (String status : new String[]{"APPROVED", "REJECTED", "DISABLED", "APPROVED"}) {
                    db.update("UPDATE sql_templates SET status=? WHERE query_id=121", status);
                    Map<?,?> snapshot = ReflectionTestUtils.invokeMethod(aspect, "snapshot", entity);
                    assertThat(snapshot.get("status")).isEqualTo(status);
                }
                db.execute("ALTER TABLE sql_templates RENAME COLUMN governance_note TO temporarily_missing");
                assertThat((Object) ReflectionTestUtils.invokeMethod(aspect, "snapshot", entity))
                    .isEqualTo(Map.of("snapshot", "UNAVAILABLE"));
                // The preceding successful mutation remains visible and the transaction is usable.
                assertThat(db.queryForObject("SELECT status FROM sql_templates WHERE query_id=121", String.class)).isEqualTo("APPROVED");
                db.execute("ALTER TABLE sql_templates RENAME COLUMN temporarily_missing TO governance_note");
                Map<?,?> recovered = ReflectionTestUtils.invokeMethod(aspect, "snapshot", entity);
                assertThat(recovered.get("status")).isEqualTo("APPROVED");
            } finally {
                connection.rollback();
                TransactionSynchronizationManager.unbindResource(ds);
            }
        }
    }

    @Test void numericIdsAndAgentIdsUseTheirDatabaseTypes() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        DataSource ds = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(db.getDataSource()).thenReturn(ds);
        when(ds.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        var aspect = new ConfigurationAuditAspect(mock(ConfigurationAuditService.class), db, new ObjectMapper());
        for (String path : new String[]{"/templates/status/121", "/templates/mapping/121", "/admin/users/121/approve"}) {
            Object entity = ReflectionTestUtils.invokeMethod(aspect, "entity", path, Map.of());
            ReflectionTestUtils.invokeMethod(aspect, "snapshot", entity);
        }
        verify(db, times(3)).query(anyString(), any(ResultSetExtractor.class), eq(121L));
        Object agent = ReflectionTestUtils.invokeMethod(aspect, "entity", "/infrastructure/update/Dev-01", Map.of());
        ReflectionTestUtils.invokeMethod(aspect, "snapshot", agent);
        verify(db).query(anyString(), any(ResultSetExtractor.class), eq("Dev-01"));
    }

    @Test void failedSnapshotRollsBackToSavepointWithoutRollingBackBusinessTransaction() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        DataSource ds = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Savepoint checkpoint = mock(Savepoint.class);
        when(db.getDataSource()).thenReturn(ds);
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.setSavepoint()).thenReturn(checkpoint);
        when(db.query(anyString(), any(ResultSetExtractor.class), eq(121L)))
            .thenThrow(new org.springframework.jdbc.BadSqlGrammarException("snapshot", "query", new java.sql.SQLException("bad lookup")));
        var aspect = new ConfigurationAuditAspect(mock(ConfigurationAuditService.class), db, new ObjectMapper());
        TransactionSynchronizationManager.bindResource(ds, new ConnectionHolder(connection));
        try {
            Object entity = ReflectionTestUtils.invokeMethod(aspect, "entity", "/templates/status/121", Map.of());
            Object result = ReflectionTestUtils.invokeMethod(aspect, "snapshot", entity);
            assertThat(result).isEqualTo(Map.of("snapshot", "UNAVAILABLE"));
            verify(connection).rollback(checkpoint);
            verify(connection).releaseSavepoint(checkpoint);
            verify(connection, never()).rollback();
            verify(connection, never()).close();
        } finally { TransactionSynchronizationManager.unbindResource(ds); }
    }
}
