package org.gepnic.doors.masterapi.consolidation;
import java.nio.file.*;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.junit.jupiter.api.Assertions.*;
@EnabledIfSystemProperty(named="doors.onboarding.directory",matches=".+")
class DashboardOnboardingDefinitionsTest {
    @Test void fivePreparedDefinitionsMeetTheGovernanceContract()throws Exception {
        Path root=Path.of(System.getProperty("doors.onboarding.directory"));List<Map<String,Object>> hashes=new ArrayList<>();
        try(var files=Files.list(root.resolve("definitions"))) {
            for(Path file:files.filter(p->p.toString().endsWith(".json")).sorted().toList()) {
                var definition=ConsolidationDefinition.parse(Files.readString(file));
                assertEquals(definition.hash(),ConsolidationDefinition.parse(definition.canonical()).hash());
                assertEquals(1,definition.plan().inputs().size());assertFalse(definition.plan().mergeSql().isEmpty());
                assertTrue(definition.plan().historyFunctions().isEmpty());assertTrue(definition.plan().refreshViews().isEmpty());
                hashes.add(Map.of("file",file.getFileName().toString(),"dataset",definition.plan().dataset(),"definitionHash",definition.hash()));
            }
        }
        assertEquals(5,hashes.size());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(root.resolve("definition-hashes.json").toFile(),hashes);
    }
}
