package org.gepnic.doors.masterapi.consolidation;
import java.time.LocalDate;
import java.util.*;

/** Agent adapter boundary. Implementations must use operation receipts, never at-least-once DML. */
public interface ConsolidationStageDriver {
    record Work(UUID runId,UUID datasetRunId,UUID operationId,String stage,LocalDate businessDate,
                String sourceSnapshot,String definition,String definitionHash,long generation) {}
    enum State { SUCCEEDED, FAILED, UNKNOWN }
    record Result(State state,Map<String,Object> details,String errorCode) {
        public static Result unknown(){return new Result(State.UNKNOWN,Map.of(),"AWAITING_AGENT_RECEIPT");}
    }
    boolean ready();
    Result execute(Work work)throws Exception;
    /** UNKNOWN includes an unreachable Agent; it is never evidence that a mutation did not commit. */
    Result receipt(Work work)throws Exception;
}
