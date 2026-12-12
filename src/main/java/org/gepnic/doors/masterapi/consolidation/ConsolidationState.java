package org.gepnic.doors.masterapi.consolidation;

import java.time.*;
import java.util.*;

/** Business date and retry ordering are independent of the wall clock of a retry. */
public final class ConsolidationState {
    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    public enum Stage { EXTRACT, LOAD, MERGE, HISTORY, RECONCILE }
    public enum Status { PENDING, RUNNING, SUCCEEDED, FAILED }
    private ConsolidationState() {}

    public static LocalDate scheduledDate(Clock clock) {
        return LocalDate.now(clock.withZone(ZONE)).minusDays(1);
    }

    public static Optional<Stage> next(Map<Stage, Status> states) {
        for (Stage stage : Stage.values()) {
            Status status = states.getOrDefault(stage, Status.PENDING);
            if (status == Status.RUNNING) return Optional.empty();
            if (status != Status.SUCCEEDED) return Optional.of(stage);
        }
        return Optional.empty();
    }

    public static String terminalStatus(long succeeded, long failed, long unfinished, boolean refreshSucceeded) {
        if (unfinished > 0) return "RUNNING";
        if (succeeded == 0 || !refreshSucceeded) return "FAILED";
        return failed > 0 ? "COMPLETED_WITH_WARNINGS" : "COMPLETED";
    }
}
