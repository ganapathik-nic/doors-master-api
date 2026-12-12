package org.gepnic.doors.masterapi.consolidation;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;import java.util.*;
import static org.gepnic.doors.masterapi.consolidation.ConsolidationRegistry.require;
import static org.springframework.http.HttpStatus.CONFLICT;
@Service
public class ConsolidationScheduleNow {
 private final ConsolidationSchedule schedule; private final ConsolidationManualPlan plans; private final ConsolidationRunStore store; private final ConsolidationRuntimeProperties properties;
 public ConsolidationScheduleNow(ConsolidationSchedule schedule,ConsolidationManualPlan plans,ConsolidationRunStore store,ConsolidationRuntimeProperties properties){this.schedule=schedule;this.plans=plans;this.store=store;this.properties=properties;}
 public record Group(LocalDate businessDate,List<String> sources,List<Long> templates,Long destinationId,Map<String,Object> preview) {}
 public List<Group> preview(){return preview(Clock.systemUTC());}
 public List<Group> preview(Clock clock){
  var selection=schedule.selection();require(!selection.sources().isEmpty()&&!selection.groups().isEmpty(),"Configure enabled schedule sources and approved datasets first",CONFLICT);
  require(properties.getScheduledDestinationId()!=null,"Configure an approved schedule destination first",CONFLICT);
  var today=LocalDate.now(clock.withZone(ConsolidationState.ZONE));var result=new ArrayList<Group>();
  selection.groups().forEach((policy,ids)->{var date=policy.equals("extraction-day")?today:today.minusDays(1);result.add(new Group(date,selection.sources(),ids,properties.getScheduledDestinationId(),plans.preview(date,selection.sources(),ids,"Run scheduled job now",properties.getScheduledDestinationId())));});return result;
 }
 @Transactional public List<UUID> start(String actor){
  var groups=preview();require(groups.stream().allMatch(g->Boolean.TRUE.equals(g.preview().get("canExecute"))),"Configured schedule cannot execute; review the preview blockers",CONFLICT);
  var ids=new ArrayList<UUID>();for(var g:groups)ids.add(store.create(g.businessDate(),g.sources(),g.templates(),actor,"Run scheduled job now using configured schedule and date policies",false,g.destinationId()));return ids;
 }
}
