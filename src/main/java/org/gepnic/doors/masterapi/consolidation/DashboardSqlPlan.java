package org.gepnic.doors.masterapi.consolidation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Server-resolved approved plan. No public endpoint accepts this object or arbitrary SQL. */
public record DashboardSqlPlan(String dataset,Map<String,Input> inputs,Map<String,String> scopedTables,
                               List<String> mergeSql,List<String> historyFunctions,List<String> refreshViews,
 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) List<String> normalRefreshViews) {
    public DashboardSqlPlan(String dataset,Map<String,Input> inputs,Map<String,String> scopedTables,List<String> mergeSql,List<String> historyFunctions,List<String> refreshViews){this(dataset,inputs,scopedTables,mergeSql,historyFunctions,refreshViews,List.of());}
    public record Input(String siteColumn,List<String> columns) {
        public Input {identifier(siteColumn);columns=List.copyOf(columns);columns.forEach(DashboardSqlPlan::identifier);}
    }
    public DashboardSqlPlan {
        if(dataset==null||!dataset.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Invalid dataset");
        inputs=Map.copyOf(inputs);scopedTables=Map.copyOf(scopedTables);mergeSql=List.copyOf(mergeSql);
        historyFunctions=List.copyOf(historyFunctions);refreshViews=List.copyOf(refreshViews);normalRefreshViews=normalRefreshViews==null?List.of():List.copyOf(normalRefreshViews);
        normalRefreshViews.forEach(DashboardSqlPlan::identifier);
        if(!Collections.disjoint(refreshViews,normalRefreshViews))throw new IllegalArgumentException("A view cannot have two refresh modes");
        inputs.keySet().forEach(DashboardSqlPlan::identifier);scopedTables.forEach((table,site)->{identifier(table);identifier(site);});
        if(!Collections.disjoint(inputs.keySet(),scopedTables.keySet()))throw new IllegalArgumentException("Input and destination relation names must differ");
        historyFunctions.forEach(DashboardSqlPlan::identifier);refreshViews.forEach(DashboardSqlPlan::identifier);
        for(String script:mergeSql)for(String statement:script.split(";"))if(!statement.isBlank()) {
            // Phase-1 legacy merges are unqualified INSERT/UPDATE DML. No shell, DDL,
            // transaction control, schema-qualified bypass or executable comments.
            if(!statement.stripLeading().matches("(?is)(INSERT\\s+INTO|UPDATE|DELETE\\s+FROM)\\s+.*")||statement.contains("--")||statement.contains("/*")||statement.matches("(?is).*\\b(public|pg_catalog|doors_consolidation)\\s*\\..*"))
                throw new IllegalArgumentException("Only approved unqualified INSERT/UPDATE or source-scoped DELETE statements are supported");
            var deletion=java.util.regex.Pattern.compile("(?is)^\\s*DELETE\\s+FROM\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\s*$").matcher(statement);
            if(statement.stripLeading().toUpperCase(Locale.ROOT).startsWith("DELETE") && (!deletion.matches() || !scopedTables.containsKey(deletion.group(1).toLowerCase(Locale.ROOT))))
                throw new IllegalArgumentException("DELETE must target an approved source-scoped destination without extra clauses");
            var references=java.util.regex.Pattern.compile("(?i)\\b(?:INSERT\\s+INTO|UPDATE|FROM|JOIN)\\s+([a-zA-Z_][a-zA-Z0-9_]*)").matcher(statement);
            while(references.find()){String relation=references.group(1).toLowerCase(Locale.ROOT);if(!inputs.containsKey(relation)&&!scopedTables.containsKey(relation))throw new IllegalArgumentException("Merge relation has no approved source scope: "+relation);}
        }
    }
    public String hash() {
        try{var mapper=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(this)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    public void requireApproval(String approvedHash){if(!hash().equals(approvedHash))throw new SecurityException("Plan does not match the approved definition");}
    static String identifier(String name){if(name==null||!name.matches("[a-z][a-z0-9_]{0,62}"))throw new IllegalArgumentException("Invalid SQL identifier");return name;}
    static String quote(String name){return "\""+identifier(name)+"\"";}
}
