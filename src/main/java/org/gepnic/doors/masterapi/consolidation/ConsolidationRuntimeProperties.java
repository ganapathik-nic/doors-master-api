package org.gepnic.doors.masterapi.consolidation;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.util.*;
@Data @Component @ConfigurationProperties(prefix="doors.consolidation")
public class ConsolidationRuntimeProperties {
    private String credentialKey;
    private Long scheduledDestinationId;
    private boolean schedulerEnabled=false;
    private boolean workerEnabled=false;
    private boolean agentExecutionEnabled=false;
    private String masterId="master";
    private Map<String,AgentEndpoint> agentEndpoints=new HashMap<>();
    @Data public static class AgentEndpoint {private String baseUrl;private String secret;}
    private List<String> scheduledSources=new ArrayList<>();
    private List<String> scheduledDatasets=new ArrayList<>();
}
