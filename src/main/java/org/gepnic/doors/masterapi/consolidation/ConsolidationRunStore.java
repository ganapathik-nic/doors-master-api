package org.gepnic.doors.masterapi.consolidation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import static org.gepnic.doors.masterapi.consolidation.ConsolidationRegistry.require;
import static org.springframework.http.HttpStatus.*;

/** Internal persistence boundary. No execution endpoint until the Agent worker is integrated. */
@Service
public class ConsolidationRunStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    public ConsolidationRunStore(JdbcTemplate db,ObjectMapper json) {this.db=db;this.json=json;}

    @Transactional
    public UUID create(LocalDate date,List<String> sources,List<Long> templates,String actor,String reason,boolean scheduled){return create(date,sources,templates,actor,reason,scheduled,null);}
    @Transactional
    public UUID create(LocalDate date,List<String> sources,List<Long> templates,String actor,String reason,boolean scheduled,Long destinationId) {
        require(date!=null && !date.isAfter(LocalDate.now(ConsolidationState.ZONE)),"Business date cannot be in the future",BAD_REQUEST);
        require(sources!=null && !sources.isEmpty() && templates!=null && !templates.isEmpty(),"Select sources and approved datasets",BAD_REQUEST);
        require(new HashSet<>(sources).size()==sources.size() && new HashSet<>(templates).size()==templates.size(),"Duplicate selections are not allowed",BAD_REQUEST);
        require(reason!=null && !reason.isBlank(),"Execution justification is required",BAD_REQUEST);
        db.queryForList("SELECT pg_advisory_xact_lock(hashtext('consolidation-destination'))");
        var available=db.queryForList("SELECT d.id,d.agent_id,a.is_active FROM consolidation_active_destinations d JOIN agents a ON a.agent_id=d.agent_id ORDER BY d.destination_key");
        var approvedDestinations=available.stream().filter(d->destinationId==null||((Number)d.get("id")).longValue()==destinationId).toList();
        require(approvedDestinations.size()==1&&Boolean.TRUE.equals(approvedDestinations.getFirst().get("is_active")),"Select one independently approved active Dashboard database destination",CONFLICT);
        long approvedDestinationId=((Number)approvedDestinations.getFirst().get("id")).longValue();
        String destination=approvedDestinations.getFirst().get("agent_id").toString();
        List<Map<String,Object>> selected=new ArrayList<>();
        for(String code:sources) {
            var rows=db.queryForList("SELECT source_code,display_name,agent_id,datacentre,'registered-agent' AS profile_key FROM consolidation_sources WHERE source_code=? AND enabled=true FOR SHARE",code);
            require(rows.size()==1,"Source is missing or disabled: "+code,CONFLICT);
            selected.add(rows.getFirst());
        }
        Set<String> datasets=new HashSet<>();
        for(long id:templates) {
            var rows=db.queryForList("SELECT dataset_code,definition->>'destinationAgentId' AS destination FROM consolidation_template_versions WHERE id=? AND status='APPROVED' FOR SHARE",id);
            require(rows.size()==1,"All dataset revisions must be approved",CONFLICT);

            require(datasets.add(rows.getFirst().get("dataset_code").toString()),"Select only one revision per dataset",BAD_REQUEST);
        }
        UUID run=UUID.randomUUID();
        db.update("INSERT INTO consolidation_runs(id,business_date,trigger_type,status,requested_by,justification,destination_id,schedule_group) VALUES(?,?,?,'QUEUED',?,?,?,coalesce(nullif(current_setting('doors.schedule_group',true),''),'legacy'))",run,date,scheduled?"SCHEDULED":"MANUAL",actor,reason,approvedDestinationId);
        for(var source:selected) for(long template:templates) {
            UUID datasetRun=UUID.randomUUID();
            db.update("INSERT INTO consolidation_dataset_runs(id,run_id,source_code,source_snapshot,template_id) VALUES(?,?,?,?::jsonb,?)",datasetRun,run,source.get("source_code"),encode(source),template);
            for(var stage:ConsolidationState.Stage.values())
                db.update("INSERT INTO consolidation_stage_runs(dataset_run_id,stage,ordinal,operation_id) VALUES(?,?,?,?)",datasetRun,stage.name(),stage.ordinal(),UUID.randomUUID());
        }
        db.update("INSERT INTO consolidation_events(run_id,actor,action,details) VALUES(?,?,'RUN_CREATED',?::jsonb)",run,actor,encode(Map.of("businessDate",date.toString(),"sources",sources,"templates",templates,"justification",reason,"scheduled",scheduled,"dashboardDestination",destination)));
        return run;
    }

    public record Claim(UUID datasetRun,ConsolidationState.Stage stage,UUID operationId,int attempt) {}

    @Transactional
    public Optional<Claim> claim(UUID datasetRun,Instant now,Duration lease) {
        require(!lease.isNegative() && !lease.isZero() && lease.compareTo(Duration.ofHours(2))<=0,"Invalid stage lease",BAD_REQUEST);
        var datasets=db.queryForList("SELECT id,run_id,source_code FROM consolidation_dataset_runs WHERE id=? FOR UPDATE",datasetRun);
        require(!datasets.isEmpty(),"Dataset run not found",NOT_FOUND);
        var rows=db.queryForList("SELECT * FROM consolidation_stage_runs WHERE dataset_run_id=? ORDER BY ordinal",datasetRun);
        for(var row:rows) {
            String status=row.get("status").toString();
            if("SUCCEEDED".equals(status)) continue;
            // Expired work must be reconciled against the Agent receipt, not blindly dispatched again.
            if("RUNNING".equals(status) || "FAILED".equals(status))return Optional.empty();
            var stage=ConsolidationState.Stage.valueOf(row.get("stage").toString());
            // Cross-dataset history must never race an unfinished base/buffer merge.
            if(stage==ConsolidationState.Stage.HISTORY) {
                long pendingMerges=db.queryForObject("""
                    SELECT count(*) FROM consolidation_dataset_runs d
                    JOIN consolidation_stage_runs s ON s.dataset_run_id=d.id AND s.stage='MERGE'
                    WHERE d.run_id=? AND d.source_code=? AND s.status<>'SUCCEEDED'
                    """,Long.class,datasets.getFirst().get("run_id"),datasets.getFirst().get("source_code"));
                if(pendingMerges>0)return Optional.empty();
            }
            int attempt=((Number)row.get("attempt")).intValue()+1;
            db.update("UPDATE consolidation_stage_runs SET status='RUNNING',attempt=?,started_at=?,lease_until=? WHERE dataset_run_id=? AND stage=?",attempt,java.sql.Timestamp.from(now),java.sql.Timestamp.from(now.plus(lease)),datasetRun,stage.name());
            db.update("UPDATE consolidation_dataset_runs SET status='RUNNING' WHERE id=?",datasetRun);
            db.update("UPDATE consolidation_runs SET status='RUNNING' WHERE id=?",datasets.getFirst().get("run_id"));
            return Optional.of(new Claim(datasetRun,stage,(UUID)row.get("operation_id"),attempt));
        }
        return Optional.empty();
    }

    @Transactional
    public void finish(Claim claim,boolean success,Map<String,Object> result,String errorCode) {
        // Lock order matches claim. Attempt fences late responses from older workers.
        db.queryForList("SELECT id FROM consolidation_dataset_runs WHERE id=? FOR UPDATE",claim.datasetRun());
        int changed=db.update("""
            UPDATE consolidation_stage_runs SET status=?,completed_at=now(),lease_until=NULL,result=?::jsonb,error_code=?
            WHERE dataset_run_id=? AND stage=? AND status='RUNNING' AND operation_id=? AND attempt=?
            """,success?"SUCCEEDED":"FAILED",encode(result==null?Map.of():result),errorCode,claim.datasetRun(),claim.stage().name(),claim.operationId(),claim.attempt());
        require(changed==1,"Stage result is stale or already recorded",CONFLICT);
        if(success) {
            db.update("UPDATE consolidation_dataset_runs SET last_completed_stage=?,status=? WHERE id=?",claim.stage().name(),claim.stage()==ConsolidationState.Stage.RECONCILE?"COMPLETED":"RUNNING",claim.datasetRun());
            if(claim.stage()==ConsolidationState.Stage.MERGE)
                db.update("UPDATE consolidation_runs SET dirty_generation=dirty_generation+1 WHERE id=(SELECT run_id FROM consolidation_dataset_runs WHERE id=?)",claim.datasetRun());
        } else db.update("UPDATE consolidation_dataset_runs SET status='FAILED' WHERE id=?",claim.datasetRun());
    }

    @Transactional
    public void retryFailed(UUID datasetRun,String actor,String reason) {
        require(reason!=null && !reason.isBlank(),"Retry justification is required",BAD_REQUEST);
        var rows=db.queryForList("SELECT run_id FROM consolidation_dataset_runs WHERE id=? AND status='FAILED' FOR UPDATE",datasetRun);
        require(!rows.isEmpty(),"Only failed dataset runs can be retried",CONFLICT);
        int changed=db.update("UPDATE consolidation_stage_runs SET status='PENDING' WHERE dataset_run_id=? AND status='FAILED'",datasetRun);
        require(changed==1,"Expected one failed stage",CONFLICT);
        db.update("UPDATE consolidation_dataset_runs SET status='QUEUED' WHERE id=?",datasetRun);
        db.update("UPDATE consolidation_runs SET status='RUNNING',completed_at=NULL WHERE id=?",rows.getFirst().get("run_id"));
        db.update("INSERT INTO consolidation_events(run_id,actor,action,details) VALUES(?,?,'RETRY_FAILED',?::jsonb)",rows.getFirst().get("run_id"),actor,encode(Map.of("datasetRun",datasetRun,"justification",reason)));
    }

    private String encode(Object value) {try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("Invalid run metadata",e);}}
}
