package org.gepnic.doors.masterapi.consolidation;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ConsolidationManualPlanTest {
    @Test void previewDoesNotWriteOrEnableAnything() {
        var db=mock(JdbcTemplate.class);var properties=new ConsolidationRuntimeProperties();
        when(db.queryForList(contains("consolidation_sources"),eq("TN"))).thenReturn(List.of(Map.of("agent_id","source","enabled",false)));
        var definition=definition();
        when(db.queryForList(contains("consolidation_template_versions"),eq(1L))).thenReturn(List.of(Map.of("dataset_code","tenders","revision",1,"definition",definition.canonical(),"definition_hash",definition.hash())));
        var result=new ConsolidationManualPlan(db,properties).preview(LocalDate.of(2026,1,1),List.of("TN"),List.of(1L),"Review only");
        assertEquals(false,result.get("canExecute"));assertTrue(result.get("blockers").toString().contains("disabled"));
        assertTrue(result.get("blockers").toString().contains("preview only"));
        verify(db).queryForList(contains("consolidation_sources"),eq("TN"));
        verify(db).queryForList(contains("consolidation_template_versions"),eq(1L));verify(db).queryForList(contains("consolidation_active_destinations"));verifyNoMoreInteractions(db);
    }
    @Test void definitionRequiresEveryInputAndApprovedTarget() {
        var valid=definition();assertEquals(valid.hash(),ConsolidationDefinition.parse(valid.canonical()).hash());
        assertThrows(IllegalArgumentException.class,()->new ConsolidationDefinition(1,"dest",valid.plan(),Map.of(),valid.reconciliation()));
        assertThrows(IllegalArgumentException.class,()->new ConsolidationDefinition(1,"dest",valid.plan(),valid.extractSql(),Map.of("input",new ConsolidationDefinition.Match("unapproved",List.of("id")))));
    }
    @Test void invalidSelectionCannotTouchDatabase() {
        var db=mock(JdbcTemplate.class);assertThrows(Exception.class,()->new ConsolidationManualPlan(db,new ConsolidationRuntimeProperties()).preview(null,List.of(),List.of(),""));
        verifyNoInteractions(db);
    }
    private ConsolidationDefinition definition() {
        var plan=new DashboardSqlPlan("tenders",Map.of("input",new DashboardSqlPlan.Input("site",List.of("site","id"))),Map.of("target","site"),List.of("INSERT INTO target SELECT * FROM input"),List.of(),List.of());
        return new ConsolidationDefinition(1,"dest",plan,Map.of("input","COPY (SELECT * FROM input WHERE date(updateddate)=:businessDate) TO STDOUT WITH CSV"),Map.of("input",new ConsolidationDefinition.Match("target",List.of("id"))));
    }
}
