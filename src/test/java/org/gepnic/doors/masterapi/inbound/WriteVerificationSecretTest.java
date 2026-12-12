package org.gepnic.doors.masterapi.inbound;
import org.junit.jupiter.api.Test;
import org.gepnic.doors.masterapi.repository.AgentRepository;
import org.gepnic.doors.masterapi.model.Agent;
import org.gepnic.doors.inbound.*;
import java.util.*;
import java.net.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class WriteVerificationSecretTest {
 private static final String COMMON="common-test-secret-only-12345678901234567890";
 private static final String SPECIFIC="agent-test-secret-only-12345678901234567890";
 @Test void precedenceAndCaseInsensitiveLookup(){
  var p=new InboundProperties();p.setTransitSecret(COMMON);
  assertEquals(COMMON,p.resolveTransitSecret("Dev-01"));
  p.getAgentSecrets().put("dev-01",SPECIFIC);
  assertEquals(SPECIFIC,p.resolveTransitSecret("Dev-01"));
  p.getAgentSecrets().put("Dev-01",COMMON);
  assertEquals(COMMON,p.resolveTransitSecret("Dev-01"));
 }
 @Test void blankUsesFallbackButShortOverrideFailsClosed(){
  var p=new InboundProperties();p.setTransitSecret(COMMON);p.getAgentSecrets().put("Dev-01"," ");
  assertEquals(COMMON,p.resolveTransitSecret("Dev-01"));
  p.getAgentSecrets().put("Dev-01","short");
  assertThrows(IllegalStateException.class,()->p.resolveTransitSecret("Dev-01"));
  assertThrows(IllegalStateException.class,()->new InboundProperties().resolveTransitSecret("Dev-01"));
 }
 @Test void verificationUsesFallbackAndOverrideWhileWritesDisabled()throws Exception{
  for(boolean override:List.of(false,true)){
   var p=new InboundProperties();p.setTransitSecret(COMMON);if(override)p.getAgentSecrets().put("dev-01",SPECIFIC);
   assertFalse(p.isEnabled());
   var repo=mock(AgentRepository.class);var agent=mock(Agent.class);
   when(repo.findById("Dev-01")).thenReturn(Optional.of(agent));when(agent.getIsActive()).thenReturn(true);when(agent.getBaseUrl()).thenReturn("https://localhost:9443");
   var http=mock(HttpClient.class);
   when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(invocation->{
    HttpRequest request=invocation.getArgument(0);
    var subscriber=HttpResponse.BodySubscribers.ofByteArray();request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
     public void onSubscribe(java.util.concurrent.Flow.Subscription subscription){subscriber.onSubscribe(subscription);}
     public void onNext(java.nio.ByteBuffer item){subscriber.onNext(List.of(item));}
     public void onError(Throwable error){subscriber.onError(error);}
     public void onComplete(){subscriber.onComplete();}
    });
    byte[] body=subscriber.getBody().toCompletableFuture().join();
    assertEquals(InboundProtocol.mac(override?SPECIFIC:COMMON,body),request.headers().firstValue("X-DOORS-INBOUND-MAC").orElseThrow());
    assertTrue(request.uri().getPath().endsWith("/verify"));
    HttpResponse<InputStream> response=mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn(new ByteArrayInputStream(("{\"success\":true,\"operation\":\"verify\",\"definitionHash\":\""+AgreementDefinition.hash()+"\"}").getBytes(StandardCharsets.UTF_8)));
    return response;
   });
   assertEquals(true,new WriteAgentControl(repo,p,http).call("Dev-01","verify","Development",null).get("success"));
  }
 }
}
