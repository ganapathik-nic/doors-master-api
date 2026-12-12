package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.gepnic.doors.masterapi.consolidation.ConsolidationState.*;
class ConsolidationStateTest {
    @Test void scheduleUsesIndianMidnightNotUtcDate() {
        assertEquals(LocalDate.of(2026,11,6),scheduledDate(Clock.fixed(Instant.parse("2026-11-06T18:35:00Z"),ZoneOffset.UTC)));
    }
    @Test void retryUsesRetainedSpoolAfterExtractSucceeded() {
        assertEquals(Stage.LOAD,next(Map.of(Stage.EXTRACT,Status.SUCCEEDED,Stage.LOAD,Status.FAILED)).orElseThrow());
    }
    @Test void runningStageDoesNotStartAnotherStage() {
        assertTrue(next(Map.of(Stage.EXTRACT,Status.RUNNING)).isEmpty());
    }
    @Test void completedStagesAreNotRepeated() {
        var map=new EnumMap<Stage,Status>(Stage.class);for(Stage stage:Stage.values())map.put(stage,Status.SUCCEEDED);
        assertTrue(next(map).isEmpty());
    }
    @Test void oneUnavailableSourceDoesNotHideFortySuccesses() {
        assertEquals("COMPLETED_WITH_WARNINGS",terminalStatus(40,1,0,true));
        assertEquals("FAILED",terminalStatus(0,41,0,true));
        assertEquals("FAILED",terminalStatus(41,0,0,false));
        assertEquals("RUNNING",terminalStatus(40,0,1,false));
    }
}
