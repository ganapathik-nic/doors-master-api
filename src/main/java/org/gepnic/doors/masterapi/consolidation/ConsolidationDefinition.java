package org.gepnic.doors.masterapi.consolidation;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import java.security.MessageDigest;

/** Versioned governance definition; identical wire model on Master and Agent. */
public record ConsolidationDefinition(int formatVersion,String destinationAgentId,DashboardSqlPlan plan,
    Map<String,String> extractSql,Map<String,Match> reconciliation,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String datePolicy) {
    public ConsolidationDefinition(int version,String agent,DashboardSqlPlan plan,Map<String,String> sql,Map<String,Match> matches) {
        this(version,agent,plan,sql,matches,null);
    }
    public void validateExtractionDate(java.time.LocalDate date,java.time.Clock clock) {
        if("EXTRACTION_DAY_ASIA_KOLKATA".equals(datePolicy) && !date.equals(java.time.LocalDate.now(clock.withZone(java.time.ZoneId.of("Asia/Kolkata")))))
            throw new IllegalArgumentException("User-count snapshots require the actual extraction date (Asia/Kolkata); historical backdating is not supported");
    }
    public record Match(String table,List<String> keys) {
        public Match {DashboardSqlPlan.identifier(table);keys=List.copyOf(keys);if(keys.isEmpty())throw new IllegalArgumentException("Reconciliation keys are required");keys.forEach(DashboardSqlPlan::identifier);}
    }
    public ConsolidationDefinition {
        if(datePolicy!=null && !"EXTRACTION_DAY_ASIA_KOLKATA".equals(datePolicy))throw new IllegalArgumentException("Unsupported dataset date policy");
        if(formatVersion!=1)throw new IllegalArgumentException("Unsupported consolidation definition format");
        if(destinationAgentId!=null&&!destinationAgentId.matches("[A-Za-z0-9_-]{1,100}"))throw new IllegalArgumentException("Invalid legacy destination Agent");
        Objects.requireNonNull(plan);extractSql=Map.copyOf(extractSql);reconciliation=Map.copyOf(reconciliation);
        if(plan.inputs().isEmpty()||!extractSql.keySet().equals(plan.inputs().keySet())||!reconciliation.keySet().equals(plan.inputs().keySet()))throw new IllegalArgumentException("Every input needs extraction SQL and reconciliation keys");
        for(var entry:extractSql.entrySet()) {
            String sql=entry.getValue().strip();
            if(!sql.matches("(?is)COPY\\s*\\(\\s*(SELECT|WITH)\\b.*\\)\\s+TO\\s+STDOUT\\s+WITH\\s+CSV\\s*;?")||!sql.contains(":businessDate"))
                throw new IllegalArgumentException("Extraction must be COPY (SELECT/WITH ... :businessDate ...) TO STDOUT WITH CSV");
        }
        for(var entry:reconciliation.entrySet()) {
            var match=entry.getValue();
            if(!plan.scopedTables().containsKey(match.table()))throw new IllegalArgumentException("Reconciliation target must be a scoped destination");
        }
    }
    public static ConsolidationDefinition parse(String value) {
        try{return new ObjectMapper().readValue(value,ConsolidationDefinition.class);}
        catch(Exception error){throw new IllegalArgumentException("Invalid executable dataset definition: "+error.getMessage(),error);}
    }
    public String canonical() {
        try {var mapper=new ObjectMapper();Object tree=mapper.convertValue(mapper.valueToTree(this),Object.class);
            return mapper.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(tree);}
        catch(Exception e){throw new IllegalArgumentException("Cannot serialize definition",e);}
    }
    public String hash(){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}
