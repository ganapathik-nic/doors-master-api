package org.gepnic.doors.masterapi.controller;

import org.gepnic.doors.masterapi.consolidation.ConsolidationRegistry;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.*;

/** Admin-plane /master/** security rules apply; this is not a machine gateway. */
@RestController
@RequestMapping("/api/v1/master/consolidation")
public class ConsolidationController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.gepnic.doors.masterapi.consolidation.ConsolidationAgentDriver discovery;
    private final ConsolidationRegistry registry;
    private final org.gepnic.doors.masterapi.consolidation.ConsolidationRunStore runs;
    private final org.gepnic.doors.masterapi.consolidation.ConsolidationDispatcher dispatcher;
    private final org.gepnic.doors.masterapi.consolidation.ConsolidationWorker worker;
    private final org.gepnic.doors.masterapi.consolidation.ConsolidationManualPlan manualPlan;
    public ConsolidationController(ConsolidationRegistry registry,org.gepnic.doors.masterapi.consolidation.ConsolidationRunStore runs,
        org.gepnic.doors.masterapi.consolidation.ConsolidationDispatcher dispatcher,org.gepnic.doors.masterapi.consolidation.ConsolidationWorker worker,org.gepnic.doors.masterapi.consolidation.ConsolidationManualPlan manualPlan) {this.registry=registry;this.runs=runs;this.dispatcher=dispatcher;this.worker=worker;this.manualPlan=manualPlan;}
    @org.springframework.beans.factory.annotation.Autowired private org.gepnic.doors.masterapi.consolidation.ConsolidationScheduleNow scheduleNow;
    @GetMapping("/schedule/preview") public Object previewSchedule(){return scheduleNow.preview();}
    @PostMapping("/schedule/run-now") public Object runScheduleNow(Principal actor){requireWorker();return Map.of("ids",scheduleNow.start(actor.getName()));}
    public record Source(String code,String name,String agentId,String datacentre,String profileKey,boolean enabled) {}
    public record Proposal(String datasetCode,Map<String,Object> definition) {}
    public record Review(boolean approve,String justification) {}
    public record Execution(java.time.LocalDate businessDate,List<String> sources,List<Long> templates,String justification,Long destinationId) {}
    public record Retry(String justification) {}
    private void requireWorker(){if(!worker.ready())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"Database execution is not enabled: a validated Dashboard stage adapter is required");}
    @PostMapping("/runs") public Object execute(@RequestBody Execution execution,Principal actor) {
        var plan=manualPlan.preview(execution.businessDate(),execution.sources(),execution.templates(),execution.justification(),execution.destinationId());
        if(!Boolean.TRUE.equals(plan.get("canExecute")))throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"Manual run blocked: "+plan.get("blockers"));
        requireWorker();return Map.of("id",runs.create(execution.businessDate(),execution.sources(),execution.templates(),actor.getName(),execution.justification(),false,execution.destinationId()));
    }
    @PostMapping("/runs/preview") public Object preview(@RequestBody Execution execution) {return manualPlan.preview(execution.businessDate(),execution.sources(),execution.templates(),execution.justification(),execution.destinationId());}
    @PostMapping("/datasets/{id}/retry") public void retry(@PathVariable UUID id,@RequestBody Retry retry,Principal actor){requireWorker();runs.retryFailed(id,actor.getName(),retry.justification());}
    @PostMapping("/runs/{id}/retry-refresh") public void retryRefresh(@PathVariable UUID id,@RequestBody Retry retry,Principal actor){requireWorker();dispatcher.retryRefresh(id,actor.getName(),retry.justification());}
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public org.springframework.http.ResponseEntity<?> invalid(org.springframework.web.server.ResponseStatusException error) {
        return org.springframework.http.ResponseEntity.status(error.getStatusCode()).body(Map.of("code","CONSOLIDATION_VALIDATION","message",Objects.toString(error.getReason(),"Invalid request")));
    }
    @GetMapping public Object overview() { return registry.overview(); }
    @GetMapping("/history") public Object history() { return registry.history(); }
    /** Authenticated long poll: one outstanding browser request; no Agent calls. */
    @GetMapping("/runs/{id}/updates") public Object updates(@PathVariable UUID id,@RequestParam(defaultValue="") String after) throws InterruptedException {
        var deadline=System.nanoTime()+java.time.Duration.ofSeconds(15).toNanos();
        Map<String,Object> snapshot;String version;
        do {
            snapshot=registry.run(id);
            version=Integer.toHexString(snapshot.hashCode());
            if(!version.equals(after)||!Set.of("QUEUED","RUNNING").contains(snapshot.get("status")))break;
            Thread.sleep(1000);
        } while(System.nanoTime()<deadline);
        return Map.of("version",version,"run",snapshot);
    }
    @GetMapping("/runs/{id}") public Object run(@PathVariable UUID id) { return registry.run(id); }
    @org.springframework.beans.factory.annotation.Autowired private org.gepnic.doors.masterapi.consolidation.ConsolidationAgentDriver progressDriver;
    @GetMapping("/runs/{id}/progress") public Object progress(@PathVariable UUID id) {
        registry.run(id);
        try{return Map.of("items",progressDriver.progress(id));}catch(Exception unavailable){return Map.of("items",List.of(),"message","Agent live progress unavailable; recorded stage results remain authoritative");}
    }
    public record Destination(String destinationKey,String destinationName,String environment,String agentId,String dbHost,Integer dbPort,String dbName,String dbUser,String password,String justification) {}
    @PostMapping("/destination") public Object destination(@RequestBody Destination value,Principal actor){return Map.of("id",registry.proposeDestination(value.destinationKey(),value.destinationName(),value.environment(),value.agentId(),java.util.Objects.requireNonNullElse(value.dbHost(),""),value.dbPort(),value.dbName(),value.dbUser(),value.password(),value.justification(),actor.getName()));}
    @PostMapping("/destination/{id}/review") public void reviewDestination(@PathVariable long id,@RequestBody Review value,Principal actor){registry.reviewDestination(id,value.approve(),value.justification(),actor.getName());}
    public record AgentSources(List<String> agentIds) {}
    @PostMapping("/sources/agents") public Object agentSources(@RequestBody AgentSources sources,Principal actor) {
        return registry.addAgentSources(sources.agentIds(),actor.getName());
    }
    public record AgentSource(String agentId,boolean included) {}
    @PostMapping("/sources/agent") public void agentSource(@RequestBody AgentSource source,Principal actor) {
        registry.agentSource(source.agentId(),source.included(),actor.getName());
    }
    @PostMapping("/sources/discover") public Object discover(@RequestBody Source source) {
        return Map.of("siteCode",discoverCode(source));
    }
    private String discoverCode(Source source) {
        try{return discovery.discover(source.agentId(),source.profileKey());}
        catch(Exception e){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
            e instanceof IllegalArgumentException||e instanceof IllegalStateException?e.getMessage():"Agent discovery unavailable; check the configured HTTPS route and source profile");}
    }
    @PostMapping("/sources") public void source(@RequestBody Source source,Principal actor) {
        String discovered=discoverCode(source);
        if(!discovered.equals(source.code()))throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"Site code changed; discover again before saving");
        registry.source(discovered,source.name(),source.agentId(),source.datacentre(),source.profileKey(),source.enabled(),actor.getName());
    }
    @PostMapping("/templates") public Object propose(@RequestBody Proposal proposal,Principal actor) {
        return Map.of("id",registry.propose(proposal.datasetCode(),proposal.definition(),actor.getName()));
    }
    @GetMapping("/templates/{id}") public Object definition(@PathVariable long id) { return registry.definition(id); }
    @PostMapping("/templates/{id}/review") public void review(@PathVariable long id,@RequestBody Review review,Principal actor) {
        registry.review(id,review.approve(),review.justification(),actor.getName());
    }
}
