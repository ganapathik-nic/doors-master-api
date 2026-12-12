package org.gepnic.doors.masterapi.consolidation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.web.server.ResponseStatusException;
import java.sql.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in test: all objects and fixture data are isolated and rolled back, including DDL. */
@EnabledIfSystemProperty(named="doors.consolidation.testJdbcUrl",matches="jdbc:postgresql:.*")
class ConsolidationPersistenceTest {
    Connection connection;JdbcTemplate db;ConsolidationRegistry registry;ConsolidationRunStore runs;
    @BeforeEach void setup()throws Exception {
        connection=DriverManager.getConnection(System.getProperty("doors.consolidation.testJdbcUrl"),"postgres","");
        connection.setAutoCommit(false);
        String schema="consolidation_test_"+UUID.randomUUID().toString().replace("-","");
        try(var statement=connection.createStatement()) {
            statement.execute("CREATE SCHEMA "+schema);
            statement.execute("SET LOCAL search_path TO "+schema);
            statement.execute("CREATE TABLE agents(agent_id varchar(255) PRIMARY KEY, display_name text,is_active boolean)");
            statement.execute("INSERT INTO agents VALUES('dc1','DC1 Agent',true)");
        }
        ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V2026110701__consolidation_foundation.sql"));
        ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V2026110702__consolidation_dispatch.sql"));
        ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V2026110801__consolidation_destination_approval.sql"));
        ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V2026110901__dashboard_database_destinations.sql"));
        ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V2026110902__consolidation_schedule_date_groups.sql"));
        ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V2026111001__consolidation_refresh_timing.sql"));
        db=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
        registry=new ConsolidationRegistry(db,new ObjectMapper());runs=new ConsolidationRunStore(db,new ObjectMapper());
        long destination=registry.proposeDestination("dc1","Isolated test destination","proposer");
        registry.reviewDestination(destination,true,"Reviewed","reviewer");
        registry.source("TN","Tamil Nadu","dc1","DC1","tn-source",true,"proposer");
    }
    @AfterEach void cleanup()throws Exception {if(connection!=null){try{connection.rollback();}finally{connection.close();}}}
    private Map<String,Object> definition() {
        var plan=new DashboardSqlPlan("tenders",Map.of("input",new DashboardSqlPlan.Input("site",List.of())),Map.of("target","site"),List.of("INSERT INTO target SELECT * FROM input"),List.of(),List.of());
        var definition=new ConsolidationDefinition(1,"dc1",plan,Map.of("input","COPY (SELECT :businessDate) TO STDOUT WITH CSV"),Map.of("input",new ConsolidationDefinition.Match("target",List.of("id"))));
        return new ObjectMapper().convertValue(definition,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
    }
    private long approved() {
        long id=registry.propose("tenders",definition(),"proposer");
        registry.review(id,true,"Reviewed for isolated test","reviewer");return id;
    }
    @Test void bulkAdds41AgentsAndRetriesPreserveExistingEnabledSources() {
        var ids=new ArrayList<String>();
        for(int i=0;i<41;i++){String id="bulk-"+i;ids.add(id);db.update("INSERT INTO agents VALUES(?,?,true)",id,id);}
        assertEquals(41,registry.addAgentSources(ids,"manager").get("created"));
        assertEquals(41,db.queryForObject("SELECT count(*) FROM consolidation_sources WHERE agent_id LIKE 'bulk-%' AND enabled=false",Integer.class));
        registry.agentSource(ids.getFirst(),true,"manager");
        assertEquals(0,registry.addAgentSources(ids,"manager").get("created"));
        assertEquals(true,db.queryForObject("SELECT enabled FROM consolidation_sources WHERE agent_id=?",Boolean.class,ids.getFirst()));
        db.update("INSERT INTO agents VALUES('valid-new','New',true)");
        assertThrows(ResponseStatusException.class,()->registry.addAgentSources(List.of("valid-new","missing"),"manager"));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM consolidation_sources WHERE agent_id='valid-new'",Integer.class));
    }
    @Test void destinationCodesPreserveCaseAndPunctuationButRejectWhitespace() {
        String code="Development_01.@+";
        long id=registry.proposeDestination(code,"Development","TESTING","dc1","localhost",5433,"dashboard","postgres","","test","proposer");
        assertEquals(code,db.queryForObject("SELECT destination_key FROM consolidation_destinations WHERE id=?",String.class,id));
        for(String invalid:List.of("has space","tab\there","new\nline","non\u00a0breaking",""))
            assertThrows(ResponseStatusException.class,()->registry.proposeDestination(invalid,"Development","TESTING","dc1","localhost",5433,"dashboard","postgres","","test","proposer"));
    }
    @Test void namedDatabasesRequireExplicitChoiceAndPinApprovedRevision() {
        long staging=registry.proposeDestination("dashboard-staging","Staging","STAGING","dc1","localhost",5433,"isolated_staging","doors","","Staging destination","proposer");
        registry.reviewDestination(staging,true,"reviewed","reviewer");long template=approved();
        assertThrows(ResponseStatusException.class,()->runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(template),"manager","ambiguous",false));
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(template),"manager","explicit staging",false,staging);
        assertEquals(staging,db.queryForObject("SELECT destination_id FROM consolidation_runs WHERE id=?",Long.class,run));
        long revision=registry.proposeDestination("dashboard-staging","Staging","STAGING","dc1","localhost",5433,"revised_staging","doors","","New revision","proposer");
        registry.reviewDestination(revision,true,"reviewed","reviewer");
        assertEquals(staging,db.queryForObject("SELECT destination_id FROM consolidation_runs WHERE id=?",Long.class,run));
        assertThrows(ResponseStatusException.class,()->runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(template),"manager","old revision",false,staging));
        var preview=new ConsolidationManualPlan(db,new ConsolidationRuntimeProperties()).preview(LocalDate.of(2026,10,1),List.of("TN"),List.of(template),"preview",revision);
        assertEquals("revised_staging",((Map<?,?>)preview.get("dashboardDestination")).get("db_name"));
        assertFalse(preview.toString().contains("db_password_cipher"));
    }
    @Test void destinationPasswordIsEncryptedAndNotReturned() {
        var props=new ConsolidationRuntimeProperties();props.setCredentialKey(Base64.getEncoder().encodeToString(new byte[32]));
        var secured=new ConsolidationRegistry(db,new ObjectMapper(),props,null);
        long id=secured.proposeDestination("dashboard-secure","Secure","TESTING","dc1","localhost",5433,"isolated","doors","test-secret","fixture","proposer");
        String encrypted=db.queryForObject("SELECT db_password_cipher FROM consolidation_destinations WHERE id=?",String.class,id);
        assertFalse(secured.overview().get("destinations").toString().contains("test-secret"));assertFalse(secured.overview().get("destinations").toString().contains(encrypted));
        assertNotEquals("test-secret",encrypted);assertEquals("test-secret",DestinationSecrets.decrypt(encrypted,props.getCredentialKey()));
        assertThrows(IllegalStateException.class,()->DestinationSecrets.decrypt(encrypted,Base64.getEncoder().encodeToString(new byte[31])));
    }
    @Test void destinationRequiresIndependentApprovalAndMatchingDatasets() {
        db.update("INSERT INTO agents VALUES('dc2','Alternate Agent',true)");
        long id=registry.proposeDestination("dc2","Change destination","proposer");
        assertThrows(ResponseStatusException.class,()->registry.reviewDestination(id,true,"self","proposer"));
        assertThrows(ResponseStatusException.class,()->registry.proposeDestination("dc1","duplicate pending","manager"));
        registry.reviewDestination(id,true,"Reviewed independently","reviewer");
        long dataset=approved();
        UUID reusableRun=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(dataset),"manager","selected destination",false);
        var driver=new ConsolidationAgentDriver(new ConsolidationRuntimeProperties(),db,new ObjectMapper());
        assertEquals("dc2",driver.destinationAgent(reusableRun,ConsolidationDefinition.parse(new ObjectMapper().valueToTree(definition()).toString())));
        var preview=new ConsolidationManualPlan(db,new ConsolidationRuntimeProperties()).preview(LocalDate.of(2026,10,1),List.of("TN"),List.of(dataset),"Preview");
        assertFalse((Boolean)preview.get("canExecute"));assertFalse(preview.get("blockers").toString().contains("new dataset revision"));
        assertEquals("dc2",((Map<?,?>)preview.get("dashboardDestination")).get("agent_id"));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM consolidation_runs",Integer.class));
    }
    @Test void agentOnlyRegistrationPreservesLegacyIdentityAndStaysDisabled() {
        registry.agentSource("dc1",false,"manager");
        var row=db.queryForMap("SELECT * FROM consolidation_sources WHERE agent_id='dc1'");
        assertEquals("TN",row.get("source_code"));assertEquals("registered-agent",row.get("profile_key"));assertEquals(false,row.get("enabled"));
        registry.agentSource("dc1",false,"manager");assertEquals(1,db.queryForObject("SELECT count(*) FROM consolidation_sources",Integer.class));
    }
    @Test void historyWaitsForAllMergesAndUnblocksOnSuccess() {
        var second=definition();
        ((Map<String,Object>)second.get("plan")).put("dataset","history");
        long secondId=registry.propose("history",second,"proposer");
        registry.review(secondId,true,"Reviewed","reviewer");
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(approved(),secondId),"manager","barrier",false);
        var ids=db.queryForList("SELECT id FROM consolidation_dataset_runs WHERE run_id=? ORDER BY source_code",UUID.class,run);
        for(int i=0;i<3;i++) {var c=runs.claim(ids.get(0),Instant.now(),Duration.ofMinutes(2)).orElseThrow();runs.finish(c,true,Map.of(),null);}
        assertTrue(runs.claim(ids.get(0),Instant.now(),Duration.ofMinutes(2)).isEmpty());
        assertFalse(new ConsolidationDispatcher(db,new ObjectMapper()).runnable().contains(ids.get(0)));
        for(int i=0;i<3;i++) {var c=runs.claim(ids.get(1),Instant.now(),Duration.ofMinutes(2)).orElseThrow();runs.finish(c,true,Map.of(),null);}
        assertEquals(ConsolidationState.Stage.HISTORY,runs.claim(ids.get(0),Instant.now(),Duration.ofMinutes(2)).orElseThrow().stage());
    }
    @Test void selfApprovalAndUnapprovedExecutionAreRejected() {
        long id=registry.propose("tenders",definition(),"proposer");
        assertThrows(ResponseStatusException.class,()->registry.review(id,true,"self review","proposer"));
        assertThrows(ResponseStatusException.class,()->runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(id),"manager","test",false));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM consolidation_runs",Integer.class));
    }
    @Test void retryRetainsDateOperationIdAndCompletedExtraction() {
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(approved()),"manager","recovery",false);
        UUID dataset=db.queryForObject("SELECT id FROM consolidation_dataset_runs WHERE run_id=?",UUID.class,run);
        var extraction=runs.claim(dataset,Instant.now(),Duration.ofMinutes(5)).orElseThrow();
        assertEquals(ConsolidationState.Stage.EXTRACT,extraction.stage());
        assertTrue(runs.claim(dataset,Instant.now(),Duration.ofMinutes(5)).isEmpty());
        runs.finish(extraction,true,Map.of("rows",10),null);
        var load=runs.claim(dataset,Instant.now(),Duration.ofMinutes(5)).orElseThrow();
        runs.finish(load,false,Map.of(),"TARGET_UNAVAILABLE");
        runs.retryFailed(dataset,"manager","target restored");
        var retry=runs.claim(dataset,Instant.now(),Duration.ofMinutes(5)).orElseThrow();
        assertEquals(ConsolidationState.Stage.LOAD,retry.stage());assertEquals(load.operationId(),retry.operationId());assertEquals(2,retry.attempt());
        assertThrows(ResponseStatusException.class,()->runs.finish(load,true,Map.of(),null));
        runs.finish(retry,true,Map.of("rows",10),null);
        assertEquals(LocalDate.of(2026,10,1),db.queryForObject("SELECT business_date FROM consolidation_runs WHERE id=?",LocalDate.class,run));
        assertEquals(1,db.queryForObject("SELECT attempt FROM consolidation_stage_runs WHERE dataset_run_id=? AND stage='EXTRACT'",Integer.class,dataset));
    }
    @Test void queuedRunKeepsSourceConfigurationSnapshot() {
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(approved()),"manager","recovery",false);
        registry.source("TN","Renamed","dc1","DC1","new-profile",true,"manager");
        assertEquals("registered-agent",db.queryForObject("SELECT source_snapshot->>'profile_key' FROM consolidation_dataset_runs WHERE run_id=?",String.class,run));
    }
    @Test void scheduleSeparatesExtractionDayAndIsIdempotent() {
        approved();var counts=definition();counts.put("datePolicy","EXTRACTION_DAY_ASIA_KOLKATA");
        ((Map<String,Object>)counts.get("plan")).put("dataset","counts");
        long id=registry.propose("counts",counts,"proposer");registry.review(id,true,"reviewed","reviewer");
        var props=new ConsolidationRuntimeProperties();props.setSchedulerEnabled(true);props.setScheduledSources(List.of("TN"));props.setScheduledDatasets(List.of("tenders","counts"));
        var schedule=new ConsolidationSchedule(db,runs,props);var clock=Clock.fixed(Instant.parse("2026-11-08T18:35:00Z"),ZoneOffset.UTC);
        assertTrue(schedule.ensureDailyRun(clock).isPresent());assertTrue(schedule.ensureDailyRun(clock).isEmpty());
        assertEquals(LocalDate.of(2026,11,9),db.queryForObject("SELECT business_date FROM consolidation_runs WHERE schedule_group='extraction-day'",LocalDate.class));
        assertEquals(LocalDate.of(2026,11,8),db.queryForObject("SELECT business_date FROM consolidation_runs WHERE schedule_group='previous-day'",LocalDate.class));
        assertEquals(2,db.queryForObject("SELECT count(*) FROM consolidation_runs",Integer.class));
    }
    @Test void scheduleStartsAt0005AndCreatesOnlyOneRunForDate() {
        approved();var properties=new ConsolidationRuntimeProperties();properties.setSchedulerEnabled(true);properties.setScheduledDatasets(List.of("tenders"));properties.setScheduledSources(List.of("TN"));registry.source("EXCLUDED","Other","dc1","DC1","other",true,"proposer");
        var schedule=new ConsolidationSchedule(db,runs,properties);
        assertTrue(schedule.ensureDailyRun(Clock.fixed(Instant.parse("2026-11-06T18:34:59Z"),ZoneOffset.UTC)).isEmpty());
        UUID run=schedule.ensureDailyRun(Clock.fixed(Instant.parse("2026-11-06T18:35:00Z"),ZoneOffset.UTC)).orElseThrow();
        assertTrue(schedule.ensureDailyRun(Clock.fixed(Instant.parse("2026-11-06T19:00:00Z"),ZoneOffset.UTC)).isEmpty());
        assertEquals(1,db.queryForObject("SELECT count(*) FROM consolidation_dataset_runs WHERE run_id=?",Integer.class,run));
        assertEquals(LocalDate.of(2026,11,6),db.queryForObject("SELECT business_date FROM consolidation_runs WHERE id=?",LocalDate.class,run));
    }
    private ConsolidationWorker worker(ConsolidationStageDriver driver) {
        var factory=new org.springframework.beans.factory.support.StaticListableBeanFactory();factory.addBean("driver",driver);
        var properties=new ConsolidationRuntimeProperties();properties.setWorkerEnabled(true);
        return new ConsolidationWorker(runs,new ConsolidationDispatcher(db,new ObjectMapper()),factory.getBeanProvider(ConsolidationStageDriver.class),properties);
    }
    @Test void successfulStagesDrainInOneTickInOrder() {
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(approved()),"manager","prompt stage test",false);
        var order=new ArrayList<String>();
        var driver=new ConsolidationStageDriver(){public boolean ready(){return true;}public Result execute(Work work){order.add(work.stage());return new Result(State.SUCCEEDED,Map.of(),null);}public Result receipt(Work work){return Result.unknown();}};
        worker(driver).tick(Clock.systemUTC());
        assertEquals(List.of("EXTRACT","LOAD","MERGE","HISTORY","RECONCILE","REFRESH"),order);
        assertEquals("COMPLETED",db.queryForObject("SELECT status FROM consolidation_runs WHERE id=?",String.class,run));
    }
    @Test void unknownResultRecoversByReceiptWithoutRepeatingExtraction() {
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(approved()),"manager","test",false);
        var calls=new java.util.concurrent.atomic.AtomicInteger();var receipts=new java.util.concurrent.atomic.AtomicInteger();
        var driver=new ConsolidationStageDriver(){
            public boolean ready(){return true;}
            public Result execute(Work work){if(work.stage().equals("EXTRACT")){calls.incrementAndGet();return Result.unknown();}return new Result(State.SUCCEEDED,Map.of(),null);}
            public Result receipt(Work work){receipts.incrementAndGet();return new Result(State.SUCCEEDED,Map.of(),null);}
        };
        var worker=worker(driver);Clock start=Clock.fixed(Instant.parse("2026-11-07T10:00:00Z"),ZoneOffset.UTC);
        worker.tick(start);worker.tick(start);assertEquals(1,calls.get());assertEquals(0,receipts.get());
        Clock later=Clock.offset(start,Duration.ofMinutes(3));for(int i=0;i<5;i++)worker.tick(later);
        assertEquals(1,calls.get());assertEquals(1,receipts.get());
        assertEquals("COMPLETED",db.queryForObject("SELECT status FROM consolidation_runs WHERE id=?",String.class,run));
    }
    @Test void failedSourceDoesNotPreventOtherSourceAndRecoveryRefreshesAgain() {
        registry.source("KL","Kerala","dc1","DC1","kl-source",true,"proposer");
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN","KL"),List.of(approved()),"manager","test",false);
        var fail=new java.util.concurrent.atomic.AtomicBoolean(true);var refreshes=new java.util.concurrent.atomic.AtomicInteger();
        var driver=new ConsolidationStageDriver(){
            public boolean ready(){return true;}
            public Result execute(Work work){if(work.stage().equals("REFRESH"))refreshes.incrementAndGet();if(work.stage().equals("EXTRACT")&&work.sourceSnapshot().contains("Kerala")&&fail.get())return new Result(State.FAILED,Map.of(),"SOURCE_OFFLINE");return new Result(State.SUCCEEDED,Map.of(),null);}
            public Result receipt(Work work){return Result.unknown();}
        };
        var worker=worker(driver);for(int i=0;i<6;i++)worker.tick(Clock.systemUTC());
        assertEquals("COMPLETED_WITH_WARNINGS",db.queryForObject("SELECT status FROM consolidation_runs WHERE id=?",String.class,run));assertEquals(1,refreshes.get());
        UUID dataset=db.queryForObject("SELECT id FROM consolidation_dataset_runs WHERE run_id=? AND source_code='KL'",UUID.class,run);
        fail.set(false);runs.retryFailed(dataset,"manager","source restored");for(int i=0;i<6;i++)worker.tick(Clock.systemUTC());
        assertEquals("COMPLETED",db.queryForObject("SELECT status FROM consolidation_runs WHERE id=?",String.class,run));assertEquals(2,refreshes.get());
    }
    @Test void refreshFailureRetriesOnlyRefresh() {
        UUID run=runs.create(LocalDate.of(2026,10,1),List.of("TN"),List.of(approved()),"manager","test",false);
        var stageCalls=new java.util.concurrent.atomic.AtomicInteger();var fail=new java.util.concurrent.atomic.AtomicBoolean(true);
        var driver=new ConsolidationStageDriver(){
            public boolean ready(){return true;}
            public Result execute(Work work){if(work.stage().equals("REFRESH")&&fail.get())return new Result(State.FAILED,Map.of(),"REFRESH_FAILED");if(!work.stage().equals("REFRESH"))stageCalls.incrementAndGet();return new Result(State.SUCCEEDED,Map.of(),null);}
            public Result receipt(Work work){return Result.unknown();}
        };
        var worker=worker(driver);for(int i=0;i<6;i++)worker.tick(Clock.systemUTC());assertEquals("FAILED",db.queryForObject("SELECT status FROM consolidation_runs WHERE id=?",String.class,run));
        fail.set(false);new ConsolidationDispatcher(db,new ObjectMapper()).retryRefresh(run,"manager","retry refresh");worker.tick(Clock.systemUTC());
        assertEquals(5,stageCalls.get());assertEquals("COMPLETED",db.queryForObject("SELECT status FROM consolidation_runs WHERE id=?",String.class,run));
    }
}
