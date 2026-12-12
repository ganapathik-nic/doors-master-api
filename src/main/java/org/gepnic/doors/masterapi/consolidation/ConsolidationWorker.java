package org.gepnic.doors.masterapi.consolidation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import java.time.*;
import org.slf4j.LoggerFactory;

@Service
public class ConsolidationWorker {
    private final ConsolidationRunStore store;private final ConsolidationDispatcher dispatcher;
    private final ObjectProvider<ConsolidationStageDriver> drivers;private final ConsolidationRuntimeProperties properties;
    public ConsolidationWorker(ConsolidationRunStore store,ConsolidationDispatcher dispatcher,ObjectProvider<ConsolidationStageDriver> drivers,ConsolidationRuntimeProperties properties){this.store=store;this.dispatcher=dispatcher;this.drivers=drivers;this.properties=properties;}
    public boolean ready(){var driver=drivers.getIfAvailable();return properties.isWorkerEnabled()&&driver!=null&&driver.ready();}
    public void tick(Clock clock) {
        var driver=drivers.getIfAvailable();if(!properties.isWorkerEnabled()||driver==null||!driver.ready())return;Instant now=clock.instant();
        for(var claim:dispatcher.expired(now)) {
            var result=call(driver,dispatcher.work(claim.datasetRun(),claim.stage().name(),claim.operationId()),true);
            if(result.state()!=ConsolidationStageDriver.State.UNKNOWN)finish(claim,result);
        }
        for(var work:dispatcher.expiredRefresh(now))dispatcher.finishRefresh(work,call(driver,work,true));
        // Drain eligible stages in bounded rounds. Re-query each round to preserve
        // cross-dataset history barriers, leases and failed/unknown-result blocking.
        int budget=100;
        boolean progressed;
        do {
            progressed=false;
            for(var dataset:dispatcher.runnable()) {
                if(budget<=0||Thread.currentThread().isInterrupted())return;
                var claim=store.claim(dataset,clock.instant(),Duration.ofMinutes(2));if(claim.isEmpty())continue;
                budget--;
                var c=claim.get();var result=call(driver,dispatcher.work(dataset,c.stage().name(),c.operationId()),false);
                if(result.state()!=ConsolidationStageDriver.State.UNKNOWN){finish(c,result);progressed=true;}
            }
            for(var run:dispatcher.terminalCandidates())dispatcher.claimRefresh(run,clock.instant()).ifPresent(work->dispatcher.finishRefresh(work,call(driver,work,false)));
        } while(progressed&&budget>0&&!Thread.currentThread().isInterrupted());
    }
    private void finish(ConsolidationRunStore.Claim claim,ConsolidationStageDriver.Result result) {
        try{store.finish(claim,result.state()==ConsolidationStageDriver.State.SUCCEEDED,result.details(),result.errorCode());}
        catch(org.springframework.web.server.ResponseStatusException stale){if(stale.getStatusCode().value()!=409)throw stale;}
    }
    private ConsolidationStageDriver.Result call(ConsolidationStageDriver driver,ConsolidationStageDriver.Work work,boolean receipt) {
        try{return receipt?driver.receipt(work):driver.execute(work);}catch(Exception error){
            LoggerFactory.getLogger(getClass()).warn("Consolidation result unknown run={} operation={} stage={} receipt={} cause={}",work.runId(),work.operationId(),work.stage(),receipt,error.getClass().getSimpleName());
            return ConsolidationStageDriver.Result.unknown();
        }
    }
}
