package org.gepnic.doors.masterapi.consolidation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ConsolidationRegistryTest {
    @Test void sourceValidationNeverWritesAnInvalidProfile() {
        var db=mock(JdbcTemplate.class);var service=new ConsolidationRegistry(db,new ObjectMapper());
        assertThrows(ResponseStatusException.class,()->service.source("TN","Tamil Nadu","agent","DC1","../../password",true,"manager"));
        verifyNoInteractions(db);
    }
    @Test void rejectionRequiresReason() {
        var db=mock(JdbcTemplate.class);var service=new ConsolidationRegistry(db,new ObjectMapper());
        assertThrows(ResponseStatusException.class,()->service.review(1,false," ","reviewer"));verifyNoInteractions(db);
    }
}
