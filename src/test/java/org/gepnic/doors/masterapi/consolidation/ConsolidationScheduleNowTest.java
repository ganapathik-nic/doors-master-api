package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;import java.time.*;import java.util.*;import static org.mockito.Mockito.*;import static org.junit.jupiter.api.Assertions.*;
class ConsolidationScheduleNowTest {
 @Test void usesIndiaDateAndSeparatePoliciesWithoutChangingDailySchedule(){
 var schedule=mock(ConsolidationSchedule.class);var plans=mock(ConsolidationManualPlan.class);var store=mock(ConsolidationRunStore.class);var props=new ConsolidationRuntimeProperties();props.setScheduledDestinationId(4L);
 when(schedule.selection()).thenReturn(new ConsolidationSchedule.Selection(List.of("DEPROC"),Map.of("previous-day",List.of(18L),"extraction-day",List.of(19L))));
 when(plans.preview(any(),anyList(),anyList(),anyString(),eq(4L))).thenReturn(Map.of("canExecute",true));
 var service=new ConsolidationScheduleNow(schedule,plans,store,props);var preview=service.preview(Clock.fixed(Instant.parse("2026-11-09T18:31:00Z"),ZoneOffset.UTC));
 assertEquals(LocalDate.of(2026,11,10),preview.stream().filter(g->g.templates().contains(19L)).findFirst().orElseThrow().businessDate());
 assertEquals(LocalDate.of(2026,11,9),preview.stream().filter(g->g.templates().contains(18L)).findFirst().orElseThrow().businessDate());verifyNoInteractions(store);
 service.start("tester");verify(store,times(2)).create(any(),eq(List.of("DEPROC")),anyList(),eq("tester"),anyString(),eq(false),eq(4L));assertFalse(props.isSchedulerEnabled());
 }
 @Test void blockedGroupPreventsAllRunCreation(){
 var schedule=mock(ConsolidationSchedule.class);var plans=mock(ConsolidationManualPlan.class);var store=mock(ConsolidationRunStore.class);var props=new ConsolidationRuntimeProperties();props.setScheduledDestinationId(4L);
 when(schedule.selection()).thenReturn(new ConsolidationSchedule.Selection(List.of("DEPROC"),Map.of("extraction-day",List.of(19L))));when(plans.preview(any(),anyList(),anyList(),anyString(),eq(4L))).thenReturn(Map.of("canExecute",false));assertThrows(Exception.class,()->new ConsolidationScheduleNow(schedule,plans,store,props).start("tester"));verifyNoInteractions(store);
 }
}
