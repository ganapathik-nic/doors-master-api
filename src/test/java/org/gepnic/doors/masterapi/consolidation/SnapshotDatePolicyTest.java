package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.nio.file.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
class SnapshotDatePolicyTest {
 @Test void indiaMidnightBoundaryAndLegacyHash() throws Exception {
  String raw=Files.readString(Path.of("C:/Users/User/doors-vm-transfer/dashboard-remaining-20261108/definitions/dashboard-user-counts.json"));
  var definition=ConsolidationDefinition.parse(raw);
  var date=LocalDate.of(2026,11,8);
  assertDoesNotThrow(()->definition.validateExtractionDate(date,Clock.fixed(Instant.parse("2026-11-07T18:30:00Z"),ZoneOffset.UTC)));
  assertThrows(IllegalArgumentException.class,()->definition.validateExtractionDate(date,Clock.fixed(Instant.parse("2026-11-07T18:29:59Z"),ZoneOffset.UTC)));
  assertThrows(IllegalArgumentException.class,()->definition.validateExtractionDate(date.minusDays(1),Clock.fixed(Instant.parse("2026-11-08T06:00:00Z"),ZoneOffset.UTC)));
  var legacy=new ConsolidationDefinition(1,definition.destinationAgentId(),definition.plan(),definition.extractSql(),definition.reconciliation());
  assertFalse(legacy.canonical().contains("datePolicy"));
  assertEquals(legacy.hash(),ConsolidationDefinition.parse(legacy.canonical()).hash());
  assertNotEquals(legacy.hash(),definition.hash());
  assertThrows(IllegalArgumentException.class,()->ConsolidationDefinition.parse(raw.replace("EXTRACTION_DAY_ASIA_KOLKATA","UNKNOWN")));
 }
}
