package org.gepnic.doors.masterapi.consolidation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

@Service
public class ConsolidationSchedule {
    private final JdbcTemplate db;private final ConsolidationRunStore store;private final ConsolidationRuntimeProperties properties;
    public ConsolidationSchedule(JdbcTemplate db,ConsolidationRunStore store,ConsolidationRuntimeProperties properties){this.db=db;this.store=store;this.properties=properties;}
    @Transactional
    public Optional<UUID> ensureDailyRun(Clock clock) {
        if(!properties.isSchedulerEnabled())return Optional.empty();
        ZonedDateTime now=ZonedDateTime.now(clock.withZone(ConsolidationState.ZONE));
        if(now.toLocalTime().isBefore(LocalTime.of(0,5)))return Optional.empty();
        // Transaction-level lock + unique scheduled date protects multiple Master instances.
        Boolean locked=db.queryForObject("SELECT pg_try_advisory_xact_lock(7700110702)",Boolean.class);
        if(!Boolean.TRUE.equals(locked))return Optional.empty();


        var selection=selection();
        var sources=selection.sources();var groups=selection.groups();
        UUID first=null;
        for(var group:groups.entrySet()) {
            LocalDate date="extraction-day".equals(group.getKey())?now.toLocalDate():now.toLocalDate().minusDays(1);
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM consolidation_runs WHERE business_date=? AND schedule_group=? AND trigger_type='SCHEDULED')",Boolean.class,date,group.getKey())))continue;
            db.queryForObject("SELECT set_config('doors.schedule_group',?,true)",String.class,group.getKey());
            UUID run=store.create(date,sources,group.getValue(),"SCHEDULER","Daily 00:05 Asia/Kolkata consolidation: "+group.getKey(),true,properties.getScheduledDestinationId());
            db.update("UPDATE consolidation_runs SET schedule_group=? WHERE id=?",group.getKey(),run);
            if(first==null)first=run;
        }
        return Optional.ofNullable(first);
    }
    public record Selection(List<String> sources,Map<String,List<Long>> groups) {}
    public Selection selection() {
        var sources=db.queryForList("SELECT source_code FROM consolidation_sources WHERE enabled=true ORDER BY source_code",String.class);
        if(!properties.getScheduledSources().isEmpty())sources=sources.stream().filter(properties.getScheduledSources()::contains).toList();
        if(sources.isEmpty()||properties.getScheduledDatasets().isEmpty())return new Selection(sources,Map.of());
        Map<String,List<Long>> groups=new LinkedHashMap<>();
        for(String dataset:new LinkedHashSet<>(properties.getScheduledDatasets())) {
            var ids=db.queryForList("SELECT id FROM consolidation_template_versions WHERE dataset_code=? AND status='APPROVED' ORDER BY revision DESC LIMIT 1",Long.class,dataset);
            if(ids.isEmpty())throw new IllegalStateException("Scheduled dataset has no approved revision: "+dataset);
            long id=ids.getFirst();
            String policy=db.queryForObject("SELECT definition->>'datePolicy' FROM consolidation_template_versions WHERE id=?",String.class,id);
            groups.computeIfAbsent("EXTRACTION_DAY_ASIA_KOLKATA".equals(policy)?"extraction-day":"previous-day",key->new ArrayList<>()).add(id);
        }
        return new Selection(sources,groups);
    }

}
