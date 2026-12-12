package org.gepnic.doors.masterapi.consolidation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Only dispatches stored approved definitions over configured, authenticated HTTPS routes. */
@Component
public class ConsolidationAgentDriver implements ConsolidationStageDriver {
    private final ConsolidationRuntimeProperties properties;private final JdbcTemplate db;private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    public ConsolidationAgentDriver(ConsolidationRuntimeProperties properties,JdbcTemplate db,ObjectMapper json){this.properties=properties;this.db=db;this.json=json;}
    public boolean ready(){return properties.isAgentExecutionEnabled()&&!properties.getAgentEndpoints().isEmpty();}
    public Result execute(Work work)throws Exception {
        if(!ready())throw new IllegalStateException("Agent execution disabled");
        if("REFRESH".equals(work.stage())) {
            var rows=db.queryForList("""
                SELECT DISTINCT t.id,t.definition::text AS definition,t.definition_hash
                FROM consolidation_dataset_runs d JOIN consolidation_template_versions t ON t.id=d.template_id
                WHERE d.run_id=? AND d.status='COMPLETED' ORDER BY t.id
                """,work.runId());
            Map<String,Object> results=new LinkedHashMap<>();
            for(var row:rows) {
                var definition=ConsolidationDefinition.parse(row.get("definition").toString());
                UUID child=UUID.nameUUIDFromBytes((work.operationId()+":"+row.get("id")).getBytes(StandardCharsets.UTF_8));
                var refreshPayload=new LinkedHashMap<>(command(child,work.runId(),"REFRESH",work.businessDate().toString(),"refresh","",row.get("definition_hash").toString(),definition));
                refreshPayload.put("destinationAgentId",destinationAgent(work.runId(),definition));
                attachDestination(work.runId(),destinationAgent(work.runId(),definition),refreshPayload);
                Result result=send(destinationAgent(work.runId(),definition),refreshPayload);
                if(result.state()!=State.SUCCEEDED)return result;
                results.put(row.get("id").toString(),result.details());
            }
            if(rows.isEmpty())return new Result(State.FAILED,Map.of(),"NO_COMPLETED_DATASETS");
            return new Result(State.SUCCEEDED,results,null);
        }
        var definition=ConsolidationDefinition.parse(work.definition());
        if(!definition.hash().equals(work.definitionHash()))return new Result(State.FAILED,Map.of(),"DEFINITION_HASH_MISMATCH");
        var source=json.readTree(work.sourceSnapshot());
        String target="EXTRACT".equals(work.stage())?source.path("agent_id").asText():destinationAgent(work.runId(),definition);
        boolean registered="registered-agent".equals(source.path("profile_key").asText());
        String site=source.path("source_code").asText();
        if(registered&&!"EXTRACT".equals(work.stage())) {
            site=db.queryForObject("SELECT result->>'siteCode' FROM consolidation_stage_runs WHERE dataset_run_id=? AND stage='EXTRACT' AND status='SUCCEEDED'",String.class,work.datasetRunId());
            if(site==null||!site.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalStateException("Extraction has no validated site identity");
            Integer duplicates=db.queryForObject("SELECT count(*) FROM consolidation_stage_runs s JOIN consolidation_dataset_runs d ON d.id=s.dataset_run_id WHERE d.run_id=? AND d.source_code<>? AND s.stage='EXTRACT' AND s.status='SUCCEEDED' AND s.result->>'siteCode'=?",Integer.class,work.runId(),source.path("source_code").asText(),site);
            if(duplicates>0)throw new IllegalStateException("Two source Agents returned the same site identity; consolidation blocked");
        }
        var payload=new LinkedHashMap<>(command(work.operationId(),work.datasetRunId(),work.stage(),work.businessDate().toString(),site,source.path("profile_key").asText(),work.definitionHash(),definition));
        if(registered&&"EXTRACT".equals(work.stage())) {
            var connections=db.queryForList("SELECT target_db_host,target_db_port,target_db_name,target_db_user,target_db_password FROM agents WHERE agent_id=? AND is_active=true",target);
            if(connections.size()!=1)throw new IllegalStateException("Source Agent is inactive or missing");
            var c=connections.getFirst();var connection=new LinkedHashMap<String,Object>();
            for(String field:List.of("host","port","name","user")){Object value=c.get("target_db_"+field);if(value==null||value.toString().isBlank())throw new IllegalStateException("Complete the source connection in Remote Agents");connection.put(field,value);}
            String password=Objects.toString(c.get("target_db_password"),"");
            connection.put("securePass",password.isBlank()?"":org.gepnic.doors.masterapi.util.EncryptionUtils.encrypt(password.trim(),properties.getAgentEndpoints().get(target).getSecret()));
            payload.put("sourceConnection",connection);
        }
        payload.put("destinationAgentId",destinationAgent(work.runId(),definition));
        if(!"EXTRACT".equals(work.stage()))attachDestination(work.runId(),target,payload);
        return send(target,payload);
    }
    // Resolve the immutable destination revision pinned to this run, never the latest destination.
    String destinationAgent(UUID run,ConsolidationDefinition definition) {
        var rows=db.queryForList("SELECT r.destination_id,d.agent_id,d.status FROM consolidation_runs r LEFT JOIN consolidation_destinations d ON d.id=r.destination_id WHERE r.id=?",run);
        if(rows.size()!=1)throw new IllegalStateException("Consolidation run not found");
        var row=rows.getFirst();
        if(row.get("destination_id")!=null) {
            if(!"APPROVED".equals(row.get("status"))||row.get("agent_id")==null)throw new IllegalStateException("Pinned destination is unavailable or not approved");
            return row.get("agent_id").toString();
        }
        if(definition.destinationAgentId()==null)throw new IllegalStateException("Historical run has no destination");
        return definition.destinationAgentId();
    }
    private void attachDestination(UUID run,String target,Map<String,Object> payload)throws Exception {
        var rows=db.queryForList("SELECT d.agent_id,d.db_host,d.db_port,d.db_name,d.db_user,d.db_password_cipher FROM consolidation_runs r JOIN consolidation_destinations d ON d.id=r.destination_id WHERE r.id=? AND d.status='APPROVED'",run);
        if(rows.isEmpty())return; // historical runs retain Agent-local destination compatibility
        var d=rows.getFirst();if(!target.equals(d.get("agent_id")))throw new IllegalStateException("Pinned Dashboard Agent differs from dataset target");
        if(d.get("db_host")==null)return; // approved legacy Agent-local connection
        var connection=new LinkedHashMap<String,Object>();for(String field:List.of("host","port","name","user"))connection.put(field,d.get("db_"+field));
        String password=DestinationSecrets.decrypt(Objects.toString(d.get("db_password_cipher"),""),properties.getCredentialKey());
        connection.put("securePass",password.isEmpty()?"":org.gepnic.doors.masterapi.util.EncryptionUtils.encrypt(password,properties.getAgentEndpoints().get(target).getSecret()));
        payload.put("destinationConnection",connection);
    }
    // Safe recovery: deterministic retained batches and transactional mutation receipts
    // recheck the SAME operation before performing any work. Never mint a new ID here.
    public List<Map<String,Object>> progress(UUID run)throws Exception {
        List<Map<String,Object>> output=new ArrayList<>();
        var active=db.queryForList("SELECT s.operation_id,s.stage,t.definition::text AS definition,d.source_snapshot::text AS source FROM consolidation_stage_runs s JOIN consolidation_dataset_runs d ON d.id=s.dataset_run_id JOIN consolidation_template_versions t ON t.id=d.template_id WHERE d.run_id=? AND (s.status='RUNNING' OR (s.stage='EXTRACT' AND s.status='SUCCEEDED')) ORDER BY s.stage LIMIT 100",run);
        for(var row:active){var def=ConsolidationDefinition.parse(row.get("definition").toString());String agent="EXTRACT".equals(row.get("stage"))?json.readTree(row.get("source").toString()).path("agent_id").asText():destinationAgent(run,def);
            var result=send(agent,Map.of("progressOnly",true,"operationId",row.get("operation_id")));output.add(Map.of("agent",agent,"dataset",def.plan().dataset(),"stage",row.get("stage"),"progress",result.details()));}
        var refresh=db.queryForList("SELECT refresh_operation_id FROM consolidation_runs WHERE id=? AND refresh_status IN ('RUNNING','SUCCEEDED')",run);
        if(!refresh.isEmpty())for(var row:db.queryForList("SELECT DISTINCT t.id,t.definition::text AS definition FROM consolidation_dataset_runs d JOIN consolidation_template_versions t ON t.id=d.template_id WHERE d.run_id=? AND d.status='COMPLETED'",run)){
            var def=ConsolidationDefinition.parse(row.get("definition").toString());if(def.plan().refreshViews().isEmpty()&&def.plan().normalRefreshViews().isEmpty())continue;
            UUID child=UUID.nameUUIDFromBytes((refresh.getFirst().get("refresh_operation_id")+":"+row.get("id")).getBytes(StandardCharsets.UTF_8));
            var result=send(destinationAgent(run,def),Map.of("progressOnly",true,"operationId",child));output.add(Map.of("agent",destinationAgent(run,def),"dataset",def.plan().dataset(),"stage","REFRESH","progress",result.details()));}
        return output;
    }
    public Result receipt(Work work)throws Exception{return execute(work);}
    private Map<String,Object> command(UUID operation,UUID dataset,String stage,String date,String source,String profile,String hash,ConsolidationDefinition definition){
        return Map.of("operationId",operation,"datasetRunId",dataset,"stage",stage,"businessDate",date,"source",source,"profileKey",profile,"definitionHash",hash,"definition",definition);
    }
    public String discover(String agent,String profile)throws Exception {
        if(!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agents WHERE agent_id=? AND is_active=true)",Boolean.class,agent)))throw new IllegalArgumentException("Select an active Remote Agent");
        Result result=send(agent,Map.of("profileKey",Objects.toString(profile,"")),"stages/discover");
        if(result.state()!=State.SUCCEEDED)throw new IllegalArgumentException(Objects.toString(result.details().get("message"),"Site discovery failed: check Agent HTTPS route, secret and source profile"));
        String code=Objects.toString(result.details().get("siteCode"),"");
        if(!code.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Agent returned an invalid site code");
        return code;
    }
    private Result send(String target,Map<String,Object> command)throws Exception {return send(target,command,"stages/execute");}
    private Result send(String target,Map<String,Object> command,String action)throws Exception {
        var endpoint=properties.getAgentEndpoints().get(target);
        if(endpoint==null)throw new IllegalStateException("Agent endpoint not configured");
        URI base=URI.create(endpoint.getBaseUrl());
        if(!"https".equalsIgnoreCase(base.getScheme())||base.getHost()==null||base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null)throw new IllegalStateException("Configured Agent endpoint must be HTTPS");
        String secret=endpoint.getSecret();if(secret==null||secret.length()<32)throw new IllegalStateException("Dedicated Agent secret missing");
        byte[] body=json.writeValueAsBytes(command);long timestamp=java.time.Instant.now().getEpochSecond();String nonce=UUID.randomUUID().toString();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        String canonical="DOORS-CONSOLIDATION-1\nPOST\n"+properties.getMasterId()+"\n"+target+"\n"+action+"\n"+timestamp+"\n"+nonce+"\n"+hash;
        Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        String signature=HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        var request=HttpRequest.newBuilder(URI.create(endpoint.getBaseUrl().replaceAll("/+$","")+"/"+action)).timeout(Duration.ofSeconds(Boolean.TRUE.equals(command.get("progressOnly")) ? 3 : 150))
            .header("Content-Type","application/json").header("X-DOORS-Peer",properties.getMasterId()).header("X-DOORS-Recipient",target)
            .header("X-DOORS-Time",Long.toString(timestamp)).header("X-DOORS-Nonce",nonce).header("X-DOORS-MAC",signature).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
        try(var stream=response.body()) {
            byte[] bytes=stream.readNBytes(262145);if(bytes.length>262144)return Result.unknown();
            if(response.statusCode()!=200)return Result.unknown();
            var value=json.readTree(bytes);State state=State.valueOf(value.path("state").asText());
            Map<String,Object> details=json.convertValue(value.path("details"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
            return new Result(state,details,value.path("errorCode").isTextual()?value.path("errorCode").asText():null);
        }
    }
}
