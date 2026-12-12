package org.gepnic.doors.masterapi.consolidation;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import java.time.Clock;
import java.util.concurrent.*;

/** Own timer avoids enabling unrelated @Scheduled methods anywhere in the application. */
@Component
public class ConsolidationRuntime implements SmartLifecycle {
    private final ConsolidationSchedule schedule;private final ConsolidationWorker worker;private final ConsolidationRuntimeProperties properties;
    private volatile boolean running;private ScheduledExecutorService executor;
    public ConsolidationRuntime(ConsolidationSchedule schedule,ConsolidationWorker worker,ConsolidationRuntimeProperties properties){this.schedule=schedule;this.worker=worker;this.properties=properties;}
    @Override public synchronized void start(){
        if(running||(!properties.isSchedulerEnabled()&&!properties.isWorkerEnabled()))return;
        executor=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"doors-consolidation");t.setDaemon(true);return t;});running=true;
        executor.scheduleWithFixedDelay(()->{
            try{schedule.ensureDailyRun(Clock.systemUTC());worker.tick(Clock.systemUTC());}
            catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).error("Consolidation coordinator failed",e);}
        },10,15,TimeUnit.SECONDS);
    }
    @Override public synchronized void stop(){running=false;if(executor!=null)executor.shutdownNow();}
    @Override public boolean isRunning(){return running;}
}
