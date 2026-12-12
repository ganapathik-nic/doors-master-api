package org.gepnic.doors.masterapi.inbound;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class WriteAgentChangeTest {
 @Test void rejectsEnabledMappingsBeforeCreatingReplacement(){
  var db=mock(JdbcTemplate.class);var registry=new InboundRegistry(db,null,null);
  when(db.queryForList(anyString(),eq(7L))).thenReturn(List.of(Map.of("enabled",true)));
  assertThrows(IllegalStateException.class,()->registry.changeAgent(7,new InboundRegistry.AgentChange(2L,"Move to test"),"reviewer"));
  verify(db,never()).update(anyString(),any(Object[].class));
 }
 @Test void requiresReason(){assertThrows(IllegalArgumentException.class,()->new InboundRegistry(mock(JdbcTemplate.class),null,null).changeAgent(7,new InboundRegistry.AgentChange(2L," "),"reviewer"));}
 @Test void retainsOriginalAndCopiesLimitToDisabledReplacement(){
  var db=mock(JdbcTemplate.class);var registry=spy(new InboundRegistry(db,null,null));
  when(db.queryForList(anyString(),eq(7L))).thenReturn(List.of(Map.of("enabled",false,"contract_id",3L,"agent_id","old","instance_id","old-instance","service_code","agreement","client_id",26L,"max_versions",5L)));
  when(db.queryForList(anyString(),eq(2L),eq(3L))).thenReturn(List.of(Map.of("agent_id","new","instance_id","new-instance")));
  doNothing().when(registry).register(any(),anyString());
  registry.changeAgent(7,new InboundRegistry.AgentChange(2L,"Move to test"),"reviewer");
  verify(registry).register(new InboundRegistry.Registration("agreement","new-instance","new",26L,2L),"reviewer");
  verify(db).update("UPDATE inbound_write_routes SET max_versions=? WHERE service_code=? AND instance_id=? AND client_id=? AND retired_at IS NULL",5L,"agreement","new-instance",26L);
 }
 @Test void allowsSameInstanceAndRetiresOriginal(){
  var db=mock(JdbcTemplate.class);var registry=spy(new InboundRegistry(db,null,null));
  when(db.queryForList(anyString(),eq(7L))).thenReturn(List.of(Map.of("enabled",false,"contract_id",3L,"agent_id","old","instance_id","UAT","service_code","agreement","client_id",31L,"max_versions",5L)));
  when(db.queryForList(anyString(),eq(2L),eq(3L))).thenReturn(List.of(Map.of("agent_id","new","instance_id","UAT")));
  doNothing().when(registry).register(any(),anyString());
  registry.changeAgent(7,new InboundRegistry.AgentChange(2L,"Move"),"reviewer");
  verify(registry).register(new InboundRegistry.Registration("agreement","UAT","new",31L,2L),"reviewer");
  verify(db).update("UPDATE inbound_write_routes SET retired_at=CURRENT_TIMESTAMP,retired_by=?,retirement_reason=? WHERE id=?","reviewer","Move",7L);
 }
 @Test void oldRequestCannotBeSentToNewAgent(){
  var db=mock(JdbcTemplate.class);var registry=new InboundRegistry(db,null,null);
  var route=new InboundRegistry.Route(8,"agreement","UAT","new",31,true);
  when(db.queryForList(anyString(),eq(8L))).thenReturn(List.of(Map.of("id",8L)));
  when(db.queryForObject(anyString(),eq(Integer.class),any(),any(),any(),any(),any())).thenReturn(1);
  assertThrows(org.springframework.web.server.ResponseStatusException.class,()->registry.pinRequest(route,UUID.randomUUID()));
  verify(db,never()).update(anyString(),any(Object[].class));
 }
}
