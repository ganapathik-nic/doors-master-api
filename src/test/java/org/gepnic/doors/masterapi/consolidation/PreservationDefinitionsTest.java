package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
@EnabledIfSystemProperty(named="doors.controlled.preservation",matches="true")
class PreservationDefinitionsTest {
 @Test void allElevenDefinitionsParseAndOnlySixNeedReapproval()throws Exception {
  Path root=Path.of("C:/Users/User/doors-vm-transfer");int count=0;Set<String> changed=new TreeSet<>();
  try(var files=Files.list(root.resolve("dashboard-preserved-definitions-20261111/definitions"))){for(var f:files.toList()){
   var next=ConsolidationDefinition.parse(Files.readString(f));var previous=ConsolidationDefinition.parse(Files.readString(root.resolve("dashboard-staging-definitions").resolve(f.getFileName())).replace("\uFEFF",""));
   assertEquals(next.hash(),ConsolidationDefinition.parse(next.canonical()).hash());
   if(!next.hash().equals(previous.hash()))changed.add(next.plan().dataset());count++;
  }}
  assertEquals(11,count);assertEquals(Set.of("dashboard-bid-history","dashboard-bid-locations","dashboard-corrigenda","dashboard-tender-history","dashboard-user-certificates","dashboard-user-counts"),changed);
 }
}
