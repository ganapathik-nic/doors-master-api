package org.gepnic.doors.masterapi.controller;
import org.gepnic.doors.masterapi.model.SqlTemplate;
import org.gepnic.doors.masterapi.repository.SqlTemplateRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
@ExtendWith(MockitoExtension.class)
class TemplateApprovalSecurityTest {
 @Mock SqlTemplateRepository repository;
 @InjectMocks TemplateController controller;
 final String sql="SELECT wi.workitemrefno FROM gep_tender_work_items wi WHERE false";
 SqlTemplate fixture(String status) {
  SqlTemplate t=new SqlTemplate();t.setQueryId(71L);t.setStatus(status);t.setSqlText(sql);
  t.setProposerId("proposer");t.setApproverId("reviewer");
  when(repository.findById(71L)).thenReturn(Optional.of(t));return t;
 }
 UsernamePasswordAuthenticationToken actor(String name) {
  return new UsernamePasswordAuthenticationToken(name,"unused",List.of());
 }
 @ParameterizedTest @ValueSource(strings={"PENDING","DISABLED","APPROVED"})
 void selfApprovalAlwaysRejected(String status) {
  fixture(status);
  assertThatThrownBy(()->controller.approveAndMap(71L,Map.of("status","APPROVED","approverId","reviewer"),actor("PROPOSER")))
   .isInstanceOf(SecurityException.class);
  verify(repository,never()).save(any());
 }
 @ParameterizedTest @ValueSource(strings={"PENDING","REJECTED"})
 void cannotLaunderUnapprovedStatusThroughDisabled(String status) {
  fixture(status);
  assertThatThrownBy(()->controller.approveAndMap(71L,Map.of("status","DISABLED"),actor("reviewer")))
   .isInstanceOf(SecurityException.class);
  verify(repository,never()).save(any());
 }
 @ParameterizedTest @ValueSource(strings={"PENDING","DISABLED","APPROVED"})
 void sqlCannotChangeDuringApproval(String status) {
  fixture(status);
  assertThatThrownBy(()->controller.approveAndMap(71L,Map.of("status","APPROVED","sqlText",sql+" AND true"),actor("reviewer")))
   .isInstanceOf(SecurityException.class);
  verify(repository,never()).save(any());
 }
 @ParameterizedTest @ValueSource(strings={"PENDING","DISABLED"})
 void independentReviewerCanApproveUnchangedSql(String status) {
  SqlTemplate t=fixture(status);when(repository.save(any())).thenAnswer(i->i.getArgument(0));
  assertThat(controller.approveAndMap(71L,Map.of("status","APPROVED","approverId","forged"),actor("reviewer")).getStatusCode().value()).isEqualTo(200);
  assertThat(t.getApproverId()).isEqualTo("reviewer");
 }
 @Test void revisionInvalidatesApprovalAndTestEvidence() {
  SqlTemplate t=fixture("DISABLED");t.setLastTestedAgent("Dev-01");t.setLastTestResult("SUCCESS");
  when(repository.save(any())).thenAnswer(i->i.getArgument(0));
  controller.approveAndMap(71L,Map.of("status","PENDING","sqlText",sql+" AND true","note","Revise test"),actor("reviewer"));
  assertThat(t.getApproverId()).isNull();assertThat(t.getLastTestResult()).isNull();assertThat(t.getLastTestedAgent()).isNull();
  assertThat(t.getProposerId()).isEqualTo("reviewer");
 }
}
