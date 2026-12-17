package org.gepnic.doors.masterapi.service;

import org.gepnic.doors.masterapi.model.Agent;
import org.gepnic.doors.masterapi.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentApiKeyLookupTest {
    @Test
    void usesMappedDatabaseAndDistinguishesNoKeyFromLookupFailure() {
        var repository = mock(AgentRepository.class);
        var http = mock(RestTemplate.class);
        var agent = new Agent();
        agent.setAgentId("mapped");
        agent.setIsActive(true);
        agent.setBaseUrl("https://agent.example.test/doorsagent/mapped");
        agent.setTargetDbHost("gepnic-db");
        agent.setTargetDbPort(5432);
        agent.setTargetDbName("gepnic");
        agent.setTargetDbUser("doors");
        when(repository.findById("mapped")).thenReturn(Optional.of(agent));
        var noKey = new HashMap<String, Object>();
        noKey.put("apikey", null);
        when(http.postForObject(eq("https://agent.example.test/doorsagent/v1/agent/query/document-eligibility"),
                anyMap(), eq(Map.class)))
                .thenAnswer(invocation -> {
                    Map<?, ?> payload = invocation.getArgument(1);
                    assertThat(payload.get("dbHost")).isEqualTo("gepnic-db");
                    assertThat(payload.get("dbName")).isEqualTo("gepnic");
                    assertThat(payload.get("eligibilitySql").toString())
                            .contains("gep_doc_download_service_configuration", "isactive = true",
                                    "apikeyreuired = true", "applicationpath = 'DOORS'");
                    return Map.of("success", true, "decision", "ALLOW", "result", Map.of("apikey", "fixture="));
                })
                .thenReturn(Map.of("success", true, "decision", "ALLOW", "result", noKey))
                .thenReturn(Map.of("success", false, "decision", "DENY"));
        var service = new AgentExecutionService(repository, null, null, null, http);
        assertThat(service.lookupDocumentApiKey("mapped")).isEqualTo("fixture=");
        assertThat(service.lookupDocumentApiKey("mapped")).isNull();
        assertThatThrownBy(() -> service.lookupDocumentApiKey("mapped"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("mapped GePNIC");
    }
}
