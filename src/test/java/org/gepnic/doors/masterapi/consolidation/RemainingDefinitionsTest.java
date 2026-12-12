package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
@EnabledIfSystemProperty(named="doors.controlled.remaining",matches="true")
class RemainingDefinitionsTest {
 @Test void validateDraftsAndPreserveApprovedHashes()throws Exception {
  for(String folder:new String[]{"dashboard-remaining-20261108","dashboard-onboarding"})
   try(var files=Files.list(Path.of("C:/Users/User/doors-vm-transfer",folder,"definitions"))) {
    for(Path file:files.toList()){var d=ConsolidationDefinition.parse(Files.readString(file));assertEquals(d.hash(),ConsolidationDefinition.parse(d.canonical()).hash());}
   }
 }
}
