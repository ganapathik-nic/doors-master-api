package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;
import org.gepnic.doors.masterapi.controller.ConsolidationController;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ConsolidationUpdatesTest {
 @Test void returnsChangedStateAndVersion()throws Exception {
 var registry=mock(ConsolidationRegistry.class);var id=UUID.randomUUID();var snapshot=new LinkedHashMap<String,Object>();snapshot.put("status","RUNNING");snapshot.put("stages",List.of(Map.of("status","RUNNING")));when(registry.run(id)).thenReturn(snapshot);
 var controller=new ConsolidationController(registry,null,null,null,null);
 var response=(Map<?,?>)controller.updates(id,"");assertEquals(snapshot,response.get("run"));assertNotNull(response.get("version"));verify(registry).run(id);
 }
 @Test void finishedRunReturnsImmediatelyEvenWithSameVersion()throws Exception {
 var registry=mock(ConsolidationRegistry.class);var id=UUID.randomUUID();var snapshot=Map.<String,Object>of("status","COMPLETED");when(registry.run(id)).thenReturn(snapshot);
 var response=(Map<?,?>)new ConsolidationController(registry,null,null,null,null).updates(id,Integer.toHexString(snapshot.hashCode()));assertEquals(snapshot,response.get("run"));verify(registry).run(id);
 }
}
