package org.gepnic.doors.masterapi.consolidation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;

@Service
public class ConsolidationRegistry {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ConsolidationRuntimeProperties properties;
    private final ConsolidationWorker worker;
    public ConsolidationRegistry(JdbcTemplate db, ObjectMapper json) {this(db,json,new ConsolidationRuntimeProperties(),null);}
    @org.springframework.beans.factory.annotation.Autowired
    public ConsolidationRegistry(JdbcTemplate db,ObjectMapper json,ConsolidationRuntimeProperties properties,ConsolidationWorker worker){this.db=db;this.json=json;this.properties=properties;this.worker=worker;}

    public Map<String,Object> overview() {
        var result = new LinkedHashMap<String,Object>();
        result.put("sources",db.queryForList("SELECT source_code,display_name,agent_id,datacentre,profile_key,enabled FROM consolidation_sources ORDER BY display_name"));
        result.put("runs",db.queryForList("SELECT * FROM consolidation_runs ORDER BY created_at DESC LIMIT 100"));
        result.put("templates",db.queryForList("SELECT id,dataset_code,revision,definition_hash,status,proposed_by,reviewed_by,review_note,created_at FROM consolidation_template_versions ORDER BY dataset_code,revision DESC"));
        result.put("agents",db.queryForList("SELECT agent_id,display_name FROM agents WHERE is_active=true ORDER BY display_name"));
        result.put("destinations",db.queryForList("SELECT d.id,d.agent_id,d.destination_key,d.destination_name,d.environment,d.db_host,d.db_port,d.db_name,d.db_user,(coalesce(d.db_password_cipher,'')<>'') AS password_configured,d.status,d.proposed_by,d.justification,d.reviewed_by,d.review_note,d.created_at,d.reviewed_at,a.display_name FROM consolidation_destinations d JOIN agents a ON a.agent_id=d.agent_id ORDER BY d.id DESC"));
        result.put("schedulerEnabled",properties.isSchedulerEnabled());
        result.put("workerEnabled",properties.isWorkerEnabled());
        result.put("executionEnabled",worker!=null&&worker.ready());
        result.put("executionStatus",worker!=null&&worker.ready()?"READY":"Execution is disabled. You can review approved definitions and preview a manual run without executing SQL.");
        result.put("schedule","00:05 Asia/Kolkata; transactional datasets = previous day; user-count snapshots = actual extraction day");
        return result;
    }

    public Map<String,Object> run(UUID id) {
        var runs=db.queryForList("SELECT * FROM consolidation_runs WHERE id=?",id);
        require(!runs.isEmpty(),"Run not found",HttpStatus.NOT_FOUND);
        var result=new LinkedHashMap<String,Object>(runs.getFirst());
        result.put("datasets",db.queryForList("SELECT d.*,t.dataset_code,t.revision FROM consolidation_dataset_runs d JOIN consolidation_template_versions t ON t.id=d.template_id WHERE run_id=? ORDER BY source_code,t.dataset_code",id));
        result.put("stages",db.queryForList("SELECT s.* FROM consolidation_stage_runs s JOIN consolidation_dataset_runs d ON d.id=s.dataset_run_id WHERE d.run_id=? ORDER BY d.source_code,d.template_id,s.ordinal",id));
        return result;
    }

    public long proposeDestination(String agent,String reason,String actor){return proposeDestination("dashboard","Dashboard","TESTING",agent,null,null,null,null,"",reason,actor);}
    @Transactional
    public long proposeDestination(String key,String name,String environment,String agent,String host,Integer port,String database,String user,String password,String reason,String actor) {
        require(key!=null&&!key.isEmpty()&&key.length()<=80&&key.codePoints().noneMatch(c -> Character.isWhitespace(c)||Character.isSpaceChar(c)),"Destination code must contain 1-80 characters without spaces or whitespace",HttpStatus.BAD_REQUEST);
        require(name!=null&&!name.isBlank()&&name.length()<=200,"Destination name is required",HttpStatus.BAD_REQUEST);
        require(environment!=null&&Set.of("TESTING","STAGING","PRODUCTION").contains(environment),"Choose a destination environment",HttpStatus.BAD_REQUEST);
        if(host!=null){require(host.matches("[a-zA-Z0-9._-]{1,255}")&&port!=null&&port>=1&&port<=65535&&database!=null&&database.matches("[a-zA-Z0-9_-]{1,100}")&&user!=null&&user.matches("[a-zA-Z0-9_.-]{1,100}"),"Enter valid Dashboard host, port, database and user",HttpStatus.BAD_REQUEST);}
        require(reason!=null&&!reason.isBlank()&&reason.length()<=4000,"Destination justification is required (maximum 4000 characters)",HttpStatus.BAD_REQUEST);
        db.queryForList("SELECT pg_advisory_xact_lock(hashtext('consolidation-destination'))");
        require(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agents WHERE agent_id=? AND is_active=true)",Boolean.class,agent)),"Select an active Remote Agent",HttpStatus.BAD_REQUEST);
        require(db.queryForObject("SELECT count(*) FROM consolidation_destinations WHERE status='PENDING' AND destination_key=?",Integer.class,key)==0,"Review the pending revision for this destination first",HttpStatus.CONFLICT);
        require(password==null||password.length()<=4096,"Database password exceeds the supported length",HttpStatus.BAD_REQUEST);
        String encrypted=DestinationSecrets.encrypt(password,properties.getCredentialKey());
        long id=db.queryForObject("INSERT INTO consolidation_destinations(destination_key,destination_name,environment,agent_id,db_host,db_port,db_name,db_user,db_password_cipher,status,proposed_by,justification) VALUES(?,?,?,?,?,?,?,?,?,'PENDING',?,?) RETURNING id",Long.class,key,name.trim(),environment,agent,host,port,database,user,encrypted,actor,reason.trim());
        event(actor,"DESTINATION_PROPOSED",Map.of("id",id,"agent",agent,"destination",key,"justification",reason));return id;
    }
    @Transactional
    public void reviewDestination(long id,boolean approve,String note,String actor) {
        require(note!=null&&!note.isBlank()&&note.length()<=4000,"Review justification is required",HttpStatus.BAD_REQUEST);
        db.queryForList("SELECT pg_advisory_xact_lock(hashtext('consolidation-destination'))");
        int changed=db.update("""
            UPDATE consolidation_destinations d SET status=?,reviewed_by=?,review_note=?,reviewed_at=now()
            WHERE d.id=? AND d.status='PENDING' AND d.proposed_by<>?
            AND (?=false OR EXISTS(SELECT 1 FROM agents a WHERE a.agent_id=d.agent_id AND a.is_active=true))
            """,approve?"APPROVED":"REJECTED",actor,note,id,actor,approve);
        require(changed==1,"An independent reviewer must review a pending destination; approval requires an active Agent",HttpStatus.CONFLICT);
        event(actor,approve?"DESTINATION_APPROVED":"DESTINATION_REJECTED",Map.of("id",id,"justification",note));
    }

    /** One atomic request; retries preserve existing mappings and their enabled state. */
    @Transactional
    public Map<String,Object> addAgentSources(List<String> agents,String actor) {
        require(agents!=null && !agents.isEmpty() && agents.size()<=500,"Select between 1 and 500 Agents",HttpStatus.BAD_REQUEST);
        require(agents.stream().allMatch(a->a!=null && !a.isBlank()),"Agent IDs must not be blank",HttpStatus.BAD_REQUEST);
        var ids=agents.stream().distinct().sorted().toList();
        for(String id:ids) require(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agents WHERE agent_id=? AND is_active=true)",Boolean.class,id)),"Inactive or missing Remote Agent: "+id,HttpStatus.BAD_REQUEST);
        int created=0;
        for(String id:ids) {
            db.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))","consolidation-agent:"+id);
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM consolidation_sources WHERE agent_id=?)",Boolean.class,id)))continue;
            agentSource(id,false,actor);created++;
        }
        return Map.of("created",created,"existing",ids.size()-created,"agentIds",ids);
    }

    @Transactional
    public void agentSource(String agent,boolean included,String actor) {
        var rows=db.queryForList("SELECT display_name FROM agents WHERE agent_id=? AND is_active=true",agent);
        require(rows.size()==1,"Select an active Remote Agent",HttpStatus.BAD_REQUEST);
        db.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))","consolidation-agent:"+agent);
        var existing=db.queryForList("SELECT source_code FROM consolidation_sources WHERE agent_id=?",String.class,agent);
        require(existing.size()<=1,"Multiple legacy mappings exist for this Agent; review them before migration",HttpStatus.CONFLICT);
        String code=existing.isEmpty()?"agent-"+sha256(agent).substring(0,32):existing.getFirst();
        source(code,rows.getFirst().get("display_name").toString(),agent,"AGENT","registered-agent",included,actor);
    }

    @Transactional
    public void source(String code,String name,String agent,String dc,String profile,boolean enabled,String actor) {
        require(code!=null && code.matches("[a-zA-Z0-9_-]{1,80}"),"Source code must contain letters, numbers, hyphens or underscores",HttpStatus.BAD_REQUEST);
        require(name!=null && !name.isBlank() && name.length()<=200,"Source name is required (maximum 200 characters)",HttpStatus.BAD_REQUEST);
        require(dc!=null && dc.matches("[a-zA-Z0-9_-]{1,80}"),"Datacentre is required",HttpStatus.BAD_REQUEST);
        require(profile!=null && profile.matches("[a-zA-Z0-9_-]{1,100}"),"Agent database profile is required",HttpStatus.BAD_REQUEST);
        require(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agents WHERE agent_id=? AND is_active=true)",Boolean.class,agent)),"Select an active registered Agent",HttpStatus.BAD_REQUEST);
        db.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))","consolidation-source:"+code);
        require(!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM consolidation_sources WHERE source_code=? AND agent_id<>?)",Boolean.class,code,agent)),"Discovered site code is already mapped to another Agent",HttpStatus.CONFLICT);
        require(!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM consolidation_sources WHERE agent_id=? AND profile_key=? AND source_code<>?)",Boolean.class,agent,profile,code)),"Agent site identity differs from its existing mapping; review the database configuration before remapping",HttpStatus.CONFLICT);
        var before=db.queryForList("SELECT source_code,display_name,agent_id,datacentre,profile_key,enabled FROM consolidation_sources WHERE source_code=?",code);
        db.update("""
            INSERT INTO consolidation_sources(source_code,display_name,agent_id,datacentre,profile_key,enabled,created_by)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT(source_code) DO UPDATE SET display_name=excluded.display_name,
            agent_id=excluded.agent_id,datacentre=excluded.datacentre,profile_key=excluded.profile_key,
            enabled=excluded.enabled,updated_at=now()
            """,code,name.trim(),agent,dc,profile,enabled,actor);
        event(actor,"SOURCE_SAVED",Map.of("source",code,"before",before,"after",Map.of("name",name,"agent",agent,"datacentre",dc,"profile",profile,"enabled",enabled)));
    }

    @Transactional
    public long propose(String dataset,Map<String,Object> definition,String actor) {
        require(dataset!=null && dataset.matches("[a-z][a-z0-9_-]{2,79}"),"Dataset code must be 3–80 lowercase letters, digits, hyphens or underscores",HttpStatus.BAD_REQUEST);
        require(definition!=null && !definition.isEmpty(),"Dataset definition is required",HttpStatus.BAD_REQUEST);
        // Serialize concurrent revision creation for this dataset across Master nodes.
        db.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", "consolidation-template:"+dataset);
        ConsolidationDefinition executable;
        try { executable=ConsolidationDefinition.parse(encode(definition)); }
        catch(IllegalArgumentException error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,error.getMessage());}
        require(dataset.equals(executable.plan().dataset()),"Dataset code must match plan.dataset",HttpStatus.BAD_REQUEST);
        String encoded=executable.canonical();
        require(encoded.length()<=200_000,"Dataset definition is too large",HttpStatus.BAD_REQUEST);
        Integer revision=db.queryForObject("SELECT coalesce(max(revision),0)+1 FROM consolidation_template_versions WHERE dataset_code=?",Integer.class,dataset);
        Long id=db.queryForObject("""
            INSERT INTO consolidation_template_versions(dataset_code,revision,definition,definition_hash,status,proposed_by)
            VALUES(?,?,?::jsonb,?,'PENDING',?) RETURNING id
            """,Long.class,dataset,revision,encoded,sha256(encoded),actor);
        event(actor,"TEMPLATE_PROPOSED",Map.of("templateId",id,"dataset",dataset,"revision",revision));
        return id;
    }

    public Object definition(long id) {
        var rows=db.queryForList("SELECT definition::text AS definition FROM consolidation_template_versions WHERE id=?",id);
        require(!rows.isEmpty(),"Template not found",HttpStatus.NOT_FOUND);
        try { return json.readTree(rows.getFirst().get("definition").toString()); }
        catch(Exception ex) { throw new IllegalStateException("Cannot read stored definition",ex); }
    }

    @Transactional
    public void review(long id,boolean approve,String note,String actor) {
        require(note!=null && !note.isBlank() && note.length()<=4000,"Review justification is required (maximum 4000 characters)",HttpStatus.BAD_REQUEST);
        if(approve) { try {ConsolidationDefinition.parse(encode(definition(id)));}catch(IllegalArgumentException error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,error.getMessage());} }
        int changed=db.update("""
            UPDATE consolidation_template_versions SET status=?,reviewed_by=?,review_note=?,reviewed_at=now()
            WHERE id=? AND status='PENDING' AND proposed_by<>?
            """,approve?"APPROVED":"REJECTED",actor,note,id,actor);
        require(changed==1,"An independent reviewer must review a pending revision",HttpStatus.CONFLICT);
        event(actor,approve?"TEMPLATE_APPROVED":"TEMPLATE_REJECTED",Map.of("templateId",id,"justification",note));
    }

    public List<Map<String,Object>> history() { return db.queryForList("SELECT id,actor,action,details::text AS details,occurred_at FROM consolidation_events ORDER BY id DESC LIMIT 200"); }
    private void event(String actor,String action,Object details) { db.update("INSERT INTO consolidation_events(actor,action,details) VALUES(?,?,?::jsonb)",actor,action,encode(details)); }
    private String encode(Object value) { try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("Invalid definition",e);} }
    static String sha256(String value) { try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);} }
    static void require(boolean condition,String message,HttpStatus status) { if(!condition)throw new ResponseStatusException(status,message); }
}
