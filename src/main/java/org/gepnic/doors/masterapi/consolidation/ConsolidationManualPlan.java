package org.gepnic.doors.masterapi.consolidation;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.LocalDate;
import java.util.*;
import static org.gepnic.doors.masterapi.consolidation.ConsolidationRegistry.require;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
public class ConsolidationManualPlan {
    private final JdbcTemplate db;private final ConsolidationRuntimeProperties properties;
    public ConsolidationManualPlan(JdbcTemplate db,ConsolidationRuntimeProperties properties){this.db=db;this.properties=properties;}
    public Map<String,Object> preview(LocalDate date,List<String> sources,List<Long> templates,String reason){return preview(date,sources,templates,reason,null);}
    public Map<String,Object> preview(LocalDate date,List<String> sources,List<Long> templates,String reason,Long destinationId) {
        require(date!=null&&!date.isAfter(LocalDate.now(ConsolidationState.ZONE)),"Choose a business date no later than today",BAD_REQUEST);
        require(sources!=null&&!sources.isEmpty()&&sources.size()<=100&&templates!=null&&!templates.isEmpty()&&templates.size()<=50,"Select sources and approved revisions",BAD_REQUEST);
        require(new HashSet<>(sources).size()==sources.size()&&new HashSet<>(templates).size()==templates.size(),"Duplicate selections are not allowed",BAD_REQUEST);
        require(reason!=null&&!reason.isBlank()&&reason.length()<=4000,"Enter a justification (maximum 4000 characters)",BAD_REQUEST);
        List<String> blockers=new ArrayList<>();List<Map<String,Object>> steps=new ArrayList<>();Set<String> datasets=new HashSet<>();
        var choices=db.queryForList("SELECT d.id,d.destination_key,d.destination_name,d.environment,d.agent_id,d.db_host,d.db_port,d.db_name,d.db_user,a.display_name,a.is_active FROM consolidation_active_destinations d JOIN agents a ON a.agent_id=d.agent_id ORDER BY d.destination_key");
        var destinations=choices.stream().filter(d->destinationId==null||((Number)d.get("id")).longValue()==destinationId).toList();
        if(destinations.size()!=1)destinations=List.of();
        String destination=destinations.isEmpty()?"":destinations.getFirst().get("agent_id").toString();
        if(destination.isEmpty())blockers.add("Select an approved Dashboard database destination in this run; configure and independently approve it first if needed");
        else if(!Boolean.TRUE.equals(destinations.getFirst().get("is_active")))blockers.add("Approved Dashboard Destination Agent is inactive");
        if(!properties.isWorkerEnabled())blockers.add("Manual execution worker is disabled");
        if(!properties.isAgentExecutionEnabled())blockers.add("Live Agent execution is disabled");
        for(String source:sources) {
            var rows=db.queryForList("SELECT source_code,agent_id,profile_key,enabled FROM consolidation_sources WHERE source_code=?",source);
            require(rows.size()==1,"Source is missing: "+source,BAD_REQUEST);
            if(!Boolean.TRUE.equals(rows.getFirst().get("enabled")))blockers.add("Source is excluded from execution (preview only): "+source);
            endpoint(rows.getFirst().get("agent_id").toString(),blockers);
        }
        for(Long id:templates) {
            var rows=db.queryForList("SELECT dataset_code,revision,definition::text AS definition,definition_hash FROM consolidation_template_versions WHERE id=? AND status='APPROVED'",id);
            require(rows.size()==1,"Select approved dataset revisions only",BAD_REQUEST);var row=rows.getFirst();
            require(datasets.add(row.get("dataset_code").toString()),"Select only one revision per dataset",BAD_REQUEST);
            ConsolidationDefinition definition;
            try{definition=ConsolidationDefinition.parse(row.get("definition").toString());}
            catch(IllegalArgumentException e){blockers.add("Revision "+id+" needs a new executable definition: "+e.getMessage());continue;}
            if(!definition.hash().equals(row.get("definition_hash")))blockers.add("Approved definition hash mismatch: "+id);
            if(!definition.plan().dataset().equals(row.get("dataset_code")))blockers.add("Dataset identity mismatch: "+id);
            try {definition.validateExtractionDate(date,java.time.Clock.systemUTC());}catch(IllegalArgumentException e){blockers.add(e.getMessage());}
            if(!destination.isEmpty())endpoint(destination,blockers);
            // Confirmed missing in supplied Dashboard schema; do not silently omit them.
            for(String view:definition.plan().refreshViews())if(Set.of("mv_corrsubctypeyearwise","mv_corrtypeyearwise").contains(view))
                blockers.add("Unresolved Dashboard view: "+view);
            steps.add(Map.of("templateId",id,"dataset",row.get("dataset_code"),"revision",row.get("revision"),
                "definitionHash",definition.hash(),"destinationAgent",destination,"inputs",definition.plan().inputs().keySet(),
                "stages",List.of("Extract and transfer","Load","Merge","History","Reconcile business keys","Refresh"),"refreshViews",definition.plan().refreshViews()));
        }
        return Map.of("dashboardDestination",destinations.isEmpty()?Map.of():destinations.getFirst(),"businessDate",date.toString(),"sources",sources,"datasets",steps,"blockers",blockers.stream().distinct().toList(),"canExecute",blockers.isEmpty(),
            "notice","Preview does not execute SQL. Agent-local permissions, schema, initialized views and indexes are checked when execution is enabled.");
    }
    private void endpoint(String agent,List<String> blockers) {
        var endpoint=properties.getAgentEndpoints().get(agent);
        try {
            var uri=java.net.URI.create(endpoint.getBaseUrl());
            if(!"https".equalsIgnoreCase(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null||endpoint.getSecret()==null||endpoint.getSecret().length()<32)throw new IllegalArgumentException();
        }catch(Exception e){blockers.add("Configure the dedicated HTTPS endpoint and secret for Agent "+agent);}
    }
}
