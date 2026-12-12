package org.gepnic.doors.masterapi.inbound;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.transaction.support.TransactionTemplate;
import org.gepnic.doors.masterapi.repository.*;
import org.gepnic.doors.masterapi.model.Agent;
import org.gepnic.doors.masterapi.entity.ApiClient;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
@EnabledIfEnvironmentVariable(named="DOORS_TEST_DB_URL",matches=".+")
class WriteAgentReplacementDatabaseTest {
 JdbcTemplate db,admin; TransactionTemplate tx; InboundRegistry registry; String schema;
 @BeforeEach void setup() throws Exception {
  String url=System.getenv("DOORS_TEST_DB_URL");
  var root=new DriverManagerDataSource(url,"postgres","");admin=new JdbcTemplate(root);
  schema="agent_replacement_"+UUID.randomUUID().toString().replace("-","");
  admin.execute("CREATE SCHEMA "+schema);
  var ds=new DriverManagerDataSource(url+"?currentSchema="+schema,"postgres","");
  db=new JdbcTemplate(ds);tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
  db.execute("CREATE TABLE agents(agent_id varchar(255) PRIMARY KEY)");
  db.execute("CREATE TABLE external_api_clients(client_id bigint PRIMARY KEY)");
  try(var connection=ds.getConnection()){
   ScriptUtils.executeSqlScript(connection,new FileSystemResource("src/main/resources/db/migration/V2026101601__inbound_write_registry.sql"));
  }
  db.execute("CREATE TABLE write_contracts(id bigint PRIMARY KEY, service_code text, status text, definition_hash text, definition_json jsonb)");
  db.execute("CREATE TABLE write_deployments(id bigint PRIMARY KEY,contract_id bigint,instance_id text,agent_id text,status text, UNIQUE(contract_id,instance_id))");
  db.execute("ALTER TABLE inbound_write_routes ADD deployment_id bigint, ADD max_versions bigint");
  try(var connection=ds.getConnection()){
   ScriptUtils.executeSqlScript(connection,new FileSystemResource("src/main/resources/db/migration/V2026112401__write_agent_replacement.sql"));
  }
  db.update("INSERT INTO agents VALUES('old'),('new')");db.update("INSERT INTO external_api_clients VALUES(31)");
  db.update("INSERT INTO write_contracts VALUES(3,'agreement','APPROVED','test','{\"kind\":\"json-write-v1\"}')");
  db.update("INSERT INTO write_deployments VALUES(1,3,'UAT','old','VERIFIED'),(2,3,'UAT','new','VERIFIED')");
  db.update("INSERT INTO inbound_write_routes(service_code,instance_id,agent_id,client_id,created_by,deployment_id,max_versions) VALUES('agreement','UAT','old',31,'test',1,5)");
  var agents=mock(AgentRepository.class);var clients=mock(ApiClientRepository.class);
  var agent=new Agent();agent.setIsActive(true);when(agents.findById(anyString())).thenReturn(Optional.of(agent));
  var client=new ApiClient();client.setIsActive(true);when(clients.findById(31L)).thenReturn(Optional.of(client));
  registry=new InboundRegistry(db,agents,clients);
 }
 @AfterEach void cleanup(){if(admin!=null&&schema!=null)admin.execute("DROP SCHEMA "+schema+" CASCADE");}
 void change(){tx.executeWithoutResult(s->registry.changeAgent(1,new InboundRegistry.AgentChange(2L,"Staging switch"),"reviewer"));}
 @Test void replacementPreservesHistoryLimitsAndRequestDestination(){
  tx.executeWithoutResult(s->registry.enable(1,true));
  UUID previous=UUID.randomUUID();
  tx.executeWithoutResult(s->registry.pinRequest(registry.require("agreement","UAT",31),previous));
  tx.executeWithoutResult(s->registry.enable(1,false));change();
  assertEquals(2,db.queryForObject("SELECT count(*) FROM inbound_write_routes",Integer.class));
  assertEquals(1,db.queryForObject("SELECT count(*) FROM inbound_write_routes WHERE retired_at IS NOT NULL AND NOT enabled AND agent_id='old'",Integer.class));
  var row=db.queryForMap("SELECT * FROM inbound_write_routes WHERE retired_at IS NULL");long id=((Number)row.get("id")).longValue();
  assertEquals(false,row.get("enabled"));assertEquals(5L,((Number)row.get("max_versions")).longValue());
  assertThrows(SecurityException.class,()->tx.executeWithoutResult(s->registry.enable(1,true)));
  tx.executeWithoutResult(s->registry.enable(id,true));
  var route=registry.require("agreement","UAT",31);assertEquals("new",route.agent());
  assertThrows(org.springframework.web.server.ResponseStatusException.class,()->tx.executeWithoutResult(s->registry.pinRequest(route,previous)));
  UUID fresh=UUID.randomUUID();tx.executeWithoutResult(s->registry.pinRequest(route,fresh));tx.executeWithoutResult(s->registry.pinRequest(route,fresh));
  assertEquals(1,db.queryForObject("SELECT count(*) FROM inbound_write_request_destinations WHERE request_id=?",Integer.class,fresh));
  assertThrows(RuntimeException.class,()->db.update("INSERT INTO inbound_write_routes(service_code,instance_id,agent_id,client_id,created_by) VALUES('agreement','UAT','old',31,'duplicate')"));
 }
 @Test void failedVerificationRollsBackRetirement(){
  db.update("UPDATE write_deployments SET status='NOT_PROVISIONED' WHERE id=2");
  assertThrows(SecurityException.class,this::change);
  assertEquals(1,db.queryForObject("SELECT count(*) FROM inbound_write_routes WHERE retired_at IS NULL AND agent_id='old'",Integer.class));
 }
 @Test void historicalAuditedRequestsCannotCrossAgents(){
  UUID old=UUID.randomUUID();db.update("INSERT INTO inbound_write_audit(request_id,client_id,service_code,instance_id,agent_id,outcome,http_status,payload_sha256) VALUES(?,31,'agreement','UAT','old','STORED',201,?)",old,"a".repeat(64));
  change();long id=db.queryForObject("SELECT id FROM inbound_write_routes WHERE retired_at IS NULL",Long.class);
  tx.executeWithoutResult(s->registry.enable(id,true));
  assertThrows(org.springframework.web.server.ResponseStatusException.class,()->tx.executeWithoutResult(s->registry.pinRequest(registry.require("agreement","UAT",31),old)));
 }
}
