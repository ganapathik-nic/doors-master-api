package org.gepnic.doors.masterapi.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.gepnic.doors.masterapi.model.DocumentServiceRegistration;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class CurlDocumentDownloaderTest {
    private final AgentExecutionService agentExecution =
            org.mockito.Mockito.mock(AgentExecutionService.class);

    @Test
    void sendsExpectedHeadersAndOmitsApiKeyWhenNotConfigured() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var captured = new java.util.concurrent.atomic.AtomicReference<com.sun.net.httpserver.Headers>();
        server.createContext("/document", exchange -> {
            captured.set(exchange.getRequestHeaders());
            if (!exchange.getRequestURI().getRawQuery().contains("fileName=5.EPaymentintegrityPactetc..pdf")) {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, 1);
            try (var output = exchange.getResponseBody()) { output.write(1); }
        });
        server.start();
        try {
            var registration = new DocumentServiceRegistration();
            registration.setAgentId("mapped-agent");
            var downloader = new CurlDocumentDownloader("curl", "test", "101", false, agentExecution);
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/document?downloadId=42&fileName=5.EPaymentintegrityPactetc..pdf");
            org.mockito.Mockito.when(agentExecution.lookupDocumentApiKey("mapped-agent"))
                    .thenReturn("fixture-key=", (String) null)
                    .thenThrow(new IllegalStateException("Configuration lookup failed"));
            try (var ignored = downloader.download(uri, registration)) {
                assertThat(captured.get().getFirst("SecureKey")).isEqualTo(downloader.buildSecureKey(uri));
                assertThat(captured.get().getFirst("Client-Id")).isEqualTo("101");
                assertThat(captured.get().getFirst("App-Id")).isEqualTo("DOORS");
                assertThat(captured.get().getFirst("Api-Key")).isEqualTo("fixture-key=");
                assertThat(captured.get().getFirst("Authorization")).isNull();
            }
            try (var ignored = downloader.download(uri, registration)) {
                assertThat(captured.get().getFirst("App-Id")).isEqualTo("DOORS");
                assertThat(captured.get().getFirst("Api-Key")).isNull();
            }
            try (var ignored = downloader.download(uri, registration)) {
                assertThat(captured.get().getFirst("App-Id")).isEqualTo("DOORS");
                assertThat(captured.get().getFirst("Api-Key")).isNull();
            }
        } finally { server.stop(0); }
    }


    @Test
    void createsSecureKeyFromDecodedQueryValues() throws Exception {
        CurlDocumentDownloader downloader = new CurlDocumentDownloader(
                "curl", "SecretKeyForReports", "101", true, agentExecution);
        URI uri = URI.create("https://demoetenders.tn.nic.in/nicgep_docs_webservice/Documents/downloadDocuments"
                + "?downloadId=33975&docCode=BIDPCK&fileName=boq%2033975.xls&packetType=Finance");
        String signedValue = "33975|BIDPCK|boq 33975.xls|Finance|SecretKeyForReports";
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512")
                .digest(signedValue.getBytes(StandardCharsets.UTF_8)));

        assertThat(downloader.buildSecureKey(uri)).isEqualTo(expectedHash);
    }

    @Test
    void preservesEmptyPacketTypeInPhpCompatibleSignature() throws Exception {
        CurlDocumentDownloader downloader = new CurlDocumentDownloader(
                "curl", "SecretKeyForReports", "101", true, agentExecution);
        URI uri = URI.create("https://example.test/Documents/downloadDocuments"
                + "?downloadId=15194&docCode=TENDER&fileName=20.pdf&packetType=");
        String signedValue = "15194|TENDER|20.pdf||SecretKeyForReports";
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512")
                .digest(signedValue.getBytes(StandardCharsets.UTF_8)));

        assertThat(downloader.buildSecureKey(uri)).isEqualTo(expectedHash);
    }
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void bypassesRevocationWithoutDisablingCertificateValidation() {
        var downloader = new CurlDocumentDownloader("curl", "secret", "101", true, agentExecution);
        var registration = new DocumentServiceRegistration();
        registration.setVerifyTls(true);
        var command = new ArrayList<String>();

        downloader.addTlsOptions(command, registration);

        assertThat(command).containsExactly("--ssl-no-revoke");
    }

    @Test
    void allowsRevocationChecksToBeRestored() {
        var downloader = new CurlDocumentDownloader("curl", "secret", "101", false, agentExecution);
        var registration = new DocumentServiceRegistration();
        registration.setVerifyTls(true);
        var command = new ArrayList<String>();

        downloader.addTlsOptions(command, registration);

        assertThat(command).isEmpty();
    }

    @Test
    void preservesExplicitServiceTlsSetting() {
        var downloader = new CurlDocumentDownloader("curl", "secret", "101", false, agentExecution);
        var registration = new DocumentServiceRegistration();
        registration.setVerifyTls(false);
        var command = new ArrayList<String>();

        downloader.addTlsOptions(command, registration);

        assertThat(command).containsExactly("--insecure");
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void omitsSchannelOptionOnOtherPlatforms() {
        var downloader = new CurlDocumentDownloader("curl", "secret", "101", true, agentExecution);
        var registration = new DocumentServiceRegistration();
        registration.setVerifyTls(true);
        var command = new ArrayList<String>();

        downloader.addTlsOptions(command, registration);

        assertThat(command).isEmpty();
    }

    @Test
    void upstreamUnavailableReturnsClearProblemWithTrace() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/document", exchange -> {
            byte[] body = "Document not available.".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(406, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            var downloader = new CurlDocumentDownloader("curl", "test", "101", false, agentExecution);
            var registration = new DocumentServiceRegistration();
            var error = org.junit.jupiter.api.Assertions.assertThrows(
                    org.gepnic.doors.masterapi.exception.DoorsApiException.class,
                    () -> downloader.download(URI.create("http://127.0.0.1:" + server.getAddress().getPort()
                            + "/document"), registration));
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            request.setAttribute("X-DOORS-TRACE", "DOORS-TRC-TEST");
            var response = new org.gepnic.doors.masterapi.exception.GlobalExceptionHandler()
                    .handleDoorsApi(error, request);
            assertThat(response.getStatusCode().value()).isEqualTo(406);
            assertThat(response.getBody().getDetail()).isEqualTo("Document not available");
            assertThat(response.getBody().getProperties()).containsEntry("code", "DOCUMENT_NOT_AVAILABLE")
                    .containsEntry("traceId", "DOORS-TRC-TEST").containsEntry("upstreamStatus", 406);
        } finally { server.stop(0); }
    }
}
