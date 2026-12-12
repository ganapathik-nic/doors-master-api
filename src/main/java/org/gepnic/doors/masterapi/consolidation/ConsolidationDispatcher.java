package org.gepnic.doors.masterapi.consolidation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** Short database transactions surround, but never contain, remote Agent calls. */
@Service
public class ConsolidationDispatcher {
    private final JdbcTemplate db;private final ObjectMapper json;
    public ConsolidationDispatcher(JdbcTemplate db,ObjectMapper json){this.db=db;this.json=json;}
    public List<UUID> runnable() {
        return db.queryForList("""
            SELECT d.id FROM consolidation_dataset_runs d JOIN consolidation_runs r ON r.id=d.run_id
            WHERE d.status IN ('QUEUED','RUNNING') AND r.status IN ('QUEUED','RUNNING')
            AND NOT EXISTS(SELECT 1 FROM consolidation_stage_runs s WHERE s.dataset_run_id=d.id AND s.status IN ('RUNNING','FAILED'))
            AND NOT (
              EXISTS(SELECT 1 FROM consolidation_stage_runs own WHERE own.dataset_run_id=d.id AND own.stage='MERGE' AND own.status='SUCCEEDED')
              AND EXISTS(SELECT 1 FROM consolidation_stage_runs own WHERE own.dataset_run_id=d.id AND own.stage='HISTORY' AND own.status='PENDING')
              AND EXISTS(SELECT 1 FROM consolidation_dataset_runs peer JOIN consolidation_stage_runs m ON m.dataset_run_id=peer.id AND m.stage='MERGE' WHERE peer.run_id=r.id AND peer.source_code=d.source_code AND m.status<>'SUCCEEDED')
            )
            ORDER BY r.created_at,d.source_code,d.id LIMIT 20
            """,UUID.class);
    }
    public ConsolidationStageDriver.Work work(UUID datasetRun,String stage,UUID operation) {
        var row=db.queryForMap("""
            SELECT d.run_id,r.business_date,d.source_snapshot::text AS source,t.definition::text AS definition,t.definition_hash
            FROM consolidation_dataset_runs d JOIN consolidation_runs r ON r.id=d.run_id
            JOIN consolidation_template_versions t ON t.id=d.template_id WHERE d.id=?
            """,datasetRun);
        return new ConsolidationStageDriver.Work((UUID)row.get("run_id"),datasetRun,operation,stage,((java.sql.Date)row.get("business_date")).toLocalDate(),row.get("source").toString(),row.get("definition").toString(),row.get("definition_hash").toString(),0);
    }
    public List<ConsolidationRunStore.Claim> expired(Instant now) {
        return db.query("SELECT * FROM consolidation_stage_runs WHERE status='RUNNING' AND lease_until<? ORDER BY lease_until LIMIT 20",(rs,n)->new ConsolidationRunStore.Claim((UUID)rs.getObject("dataset_run_id"),ConsolidationState.Stage.valueOf(rs.getString("stage")),(UUID)rs.getObject("operation_id"),rs.getInt("attempt")),java.sql.Timestamp.from(now));
    }
    public List<UUID> terminalCandidates() {return db.queryForList("""
        SELECT r.id FROM consolidation_runs r WHERE r.status='RUNNING'
        AND NOT EXISTS(SELECT 1 FROM consolidation_dataset_runs d WHERE d.run_id=r.id AND d.status IN ('QUEUED','RUNNING'))
        ORDER BY r.created_at LIMIT 20
        """,UUID.class);}

    @Transactional
    public Optional<ConsolidationStageDriver.Work> claimRefresh(UUID run,Instant now) {
        var rows=db.queryForList("SELECT * FROM consolidation_runs WHERE id=? FOR UPDATE",run);if(rows.isEmpty())return Optional.empty();
        var row=rows.getFirst();
        if(!"RUNNING".equals(row.get("status")))return Optional.empty();
        long unfinished=db.queryForObject("SELECT count(*) FROM consolidation_dataset_runs WHERE run_id=? AND status IN ('QUEUED','RUNNING')",Long.class,run);
        if(unfinished>0)return Optional.empty();
        long completed=db.queryForObject("SELECT count(*) FROM consolidation_dataset_runs WHERE run_id=? AND status='COMPLETED'",Long.class,run);
        if(completed==0){db.update("UPDATE consolidation_runs SET status='FAILED',completed_at=now() WHERE id=?",run);return Optional.empty();}
        if("RUNNING".equals(row.get("refresh_status"))||"FAILED".equals(row.get("refresh_status")))return Optional.empty();
        long dirty=((Number)row.get("dirty_generation")).longValue();
        if("SUCCEEDED".equals(row.get("refresh_status"))&&((Number)row.get("refreshed_generation")).longValue()==dirty){completeRun(run);return Optional.empty();}
        UUID operation=UUID.randomUUID();
        db.update("UPDATE consolidation_runs SET refresh_status='RUNNING',refresh_started_at=now(),refresh_completed_at=NULL,refresh_operation_id=?,refresh_attempt=refresh_attempt+1,refresh_generation=?,refresh_lease_until=? WHERE id=?",operation,dirty,java.sql.Timestamp.from(now.plusSeconds(120)),run);
        return Optional.of(refreshWork(row,operation,dirty));
    }
    public List<ConsolidationStageDriver.Work> expiredRefresh(Instant now) {
        return db.queryForList("SELECT * FROM consolidation_runs WHERE refresh_status='RUNNING' AND refresh_lease_until<? LIMIT 20",java.sql.Timestamp.from(now)).stream()
            .map(row->refreshWork(row,(UUID)row.get("refresh_operation_id"),((Number)row.get("refresh_generation")).longValue())).toList();
    }
    private ConsolidationStageDriver.Work refreshWork(Map<String,Object> row,UUID operation,long generation) {
        return new ConsolidationStageDriver.Work((UUID)row.get("id"),null,operation,"REFRESH",((java.sql.Date)row.get("business_date")).toLocalDate(),"{}","{}","",generation);
    }
    @Transactional
    public void finishRefresh(ConsolidationStageDriver.Work work,ConsolidationStageDriver.Result result) {
        if(result.state()==ConsolidationStageDriver.State.UNKNOWN)return;
        db.queryForList("SELECT id FROM consolidation_runs WHERE id=? FOR UPDATE",work.runId());
        boolean success=result.state()==ConsolidationStageDriver.State.SUCCEEDED;
        int changed=db.update("""
            UPDATE consolidation_runs SET refresh_status=?,refresh_completed_at=now(),refresh_lease_until=NULL,refresh_error_code=?,
            refreshed_generation=CASE WHEN ? THEN ? ELSE refreshed_generation END
            WHERE id=? AND refresh_status='RUNNING' AND refresh_operation_id=?
            """,success?"SUCCEEDED":"FAILED",result.errorCode(),success,work.generation(),work.runId(),work.operationId());
        if(changed==0)return;
        if(success)completeRun(work.runId());else db.update("UPDATE consolidation_runs SET status='FAILED',completed_at=now() WHERE id=?",work.runId());
    }
    private void completeRun(UUID run) {
        long unfinished=db.queryForObject("SELECT count(*) FROM consolidation_dataset_runs WHERE run_id=? AND status IN ('QUEUED','RUNNING')",Long.class,run);
        if(unfinished>0)return;
        long failed=db.queryForObject("SELECT count(*) FROM consolidation_dataset_runs WHERE run_id=? AND status='FAILED'",Long.class,run);
        db.update("UPDATE consolidation_runs SET status=?,completed_at=now() WHERE id=? AND refreshed_generation=dirty_generation",failed>0?"COMPLETED_WITH_WARNINGS":"COMPLETED",run);
    }
    @Transactional
    public void retryRefresh(UUID run,String actor,String reason) {
        if(reason==null||reason.isBlank())throw new IllegalArgumentException("Retry justification is required");
        int changed=db.update("UPDATE consolidation_runs SET refresh_status='PENDING',refresh_started_at=NULL,refresh_completed_at=NULL,status='RUNNING',completed_at=NULL WHERE id=? AND refresh_status='FAILED'",run);
        if(changed!=1)throw new IllegalArgumentException("No failed refresh to retry");
        try{db.update("INSERT INTO consolidation_events(run_id,actor,action,details) VALUES(?,?,'RETRY_REFRESH',?::jsonb)",run,actor,json.writeValueAsString(Map.of("justification",reason)));}catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
    }
}
