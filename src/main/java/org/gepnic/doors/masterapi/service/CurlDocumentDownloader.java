package org.gepnic.doors.masterapi.service;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.gepnic.doors.masterapi.model.DocumentServiceRegistration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class CurlDocumentDownloader implements DocumentDownloader {

    private static final String WRITE_OUT = "%{http_code}\\n%{content_type}";
    private final AgentExecutionService agentExecutionService;
    private final String executable;
    private final String authorizationSecret;
    private final String authorizationClientId;
    private final boolean sslNoRevoke;

    public CurlDocumentDownloader(
            @Value("${doors.documents.curl-executable:curl}") String executable,
            @Value("${doors.documents.authorization-secret:SecretKeyForReports}") String authorizationSecret,
            @Value("${doors.documents.authorization-client-id:101}") String authorizationClientId,
            @Value("${doors.documents.ssl-no-revoke:true}") boolean sslNoRevoke,
            AgentExecutionService agentExecutionService) {
        this.agentExecutionService = agentExecutionService;
        this.executable = executable;
        this.authorizationSecret = authorizationSecret;
        this.authorizationClientId = authorizationClientId;
        this.sslNoRevoke = sslNoRevoke;
    }

    @Override
    public DownloadResponse download(URI uri, DocumentServiceRegistration registration) {
        String apiKey = null;
        try {
            apiKey = agentExecutionService.lookupDocumentApiKey(registration.getAgentId());
        } catch (IllegalStateException exception) {
            log.warn("NICGEP-DOCS-OPTIONAL-KEY-UNAVAILABLE agent={} service={}; continuing without Api-Key",
                    registration.getAgentId(), registration.getServiceName());
        }
        String headers = String.join("\n", "SecureKey: " + buildSecureKey(uri),
                "Client-Id: " + authorizationClientId, "App-Id: DOORS")
                + (apiKey == null ? "" : "\nApi-Key: " + apiKey) + "\n";
        Path bodyFile = null;
        Path metadataFile = null;
        Path errorFile = null;
        try {
            bodyFile = Files.createTempFile("doors-document-", ".download");
            metadataFile = Files.createTempFile("doors-curl-", ".metadata");
            errorFile = Files.createTempFile("doors-curl-", ".error");

            int connectTimeoutSeconds = seconds(registration.getConnectTimeoutMs(), 10_000);
            int readTimeoutSeconds = seconds(registration.getReadTimeoutMs(), 120_000);
            List<String> command = new ArrayList<>(List.of(
                    executable, "-q",
                    "--silent",
                    "--show-error",
                    "--fail-with-body",
                    "--user-agent", "curl/8.0.0",
                    "--header", "@-",
                    "--connect-timeout", Integer.toString(connectTimeoutSeconds),
                    "--max-time", Integer.toString(readTimeoutSeconds),
                    "--output", bodyFile.toString(),
                    "--write-out", WRITE_OUT));
            addTlsOptions(command, registration);
            command.add(uri.toASCIIString());

            String traceId = currentRequestValue("X-DOORS-TRACE", false);
            String correlationId = currentRequestValue("X-DOORS-CORRELATION", false);
            log.info("[{}] NICGEP-DOCS-REQUEST correlationId={} service={} agent={} method=GET uri={} "
                            + "connectTimeoutSeconds={} maxTimeSeconds={} verifyTls={} authorizationClientId={}",
                    traceId, correlationId, registration.getServiceName(), registration.getAgentId(),
                    uri.toASCIIString(), connectTimeoutSeconds, readTimeoutSeconds,
                    registration.getVerifyTls(), authorizationClientId);

            long startedAt = System.nanoTime();
            Process process = new ProcessBuilder(command)
                    .redirectOutput(metadataFile.toFile())
                    .redirectError(errorFile.toFile())
                    .start();
            try (var input = process.getOutputStream()) {
                input.write(headers.getBytes(StandardCharsets.UTF_8));
            } catch (IOException exception) {
                process.destroyForcibly();
                throw exception;
            }
            boolean finished = process.waitFor(readTimeoutSeconds + 5L, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.error("[{}] NICGEP-DOCS-TIMEOUT correlationId={} service={} uri={} maxTimeSeconds={}",
                        traceId, correlationId, registration.getServiceName(), uri.toASCIIString(),
                        readTimeoutSeconds);
                throw new IllegalStateException("curl document download timed out");
            }

            String metadata = Files.readString(metadataFile, StandardCharsets.UTF_8).trim();
            int status = httpStatus(metadata);
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (status == 406 && "Document not available.".equalsIgnoreCase(safeBody(bodyFile))) {
                log.warn("[{}] NICGEP-DOCS-UNAVAILABLE correlationId={} service={} upstreamHttpStatus=406",
                        traceId, correlationId, registration.getServiceName());
                throw new org.gepnic.doors.masterapi.exception.DoorsApiException(
                        org.springframework.http.HttpStatus.NOT_ACCEPTABLE,
                        "DOCUMENT_NOT_AVAILABLE", "document-not-available", "Document not available",
                        "Document not available", false, java.util.Map.of("upstreamStatus", 406));
            }
            if (process.exitValue() != 0) {
                log.error("[{}] NICGEP-DOCS-FAILED correlationId={} service={} agent={} uri={} "
                                + "curlExitCode={} upstreamHttpStatus={} durationMs={}",
                        traceId, correlationId, registration.getServiceName(), registration.getAgentId(),
                        uri.toASCIIString(), process.exitValue(), status, durationMs);
                throw new IllegalStateException("curl document download failed (exit "
                        + process.exitValue() + ", HTTP " + status + ")");
            }

            String[] values = metadata.split("\\R", 2);
            if (status < 200 || status >= 300) {
                log.error("[{}] NICGEP-DOCS-FAILED correlationId={} service={} agent={} uri={} "
                                + "upstreamHttpStatus={} durationMs={}",
                        traceId, correlationId, registration.getServiceName(), registration.getAgentId(),
                        uri.toASCIIString(), status, durationMs);
                throw new IllegalStateException("Document service returned HTTP " + status);
            }
            MediaType contentType = values.length < 2 || values[1].isBlank()
                    ? MediaType.APPLICATION_OCTET_STREAM
                    : MediaType.parseMediaType(values[1].trim());
            long contentLength = Files.size(bodyFile);
            String sha256 = digest(bodyFile);
            log.info("[{}] NICGEP-DOCS-SUCCESS correlationId={} service={} agent={} uri={} "
                            + "upstreamHttpStatus={} contentType={} contentLength={} durationMs={}",
                    traceId, correlationId, registration.getServiceName(), registration.getAgentId(),
                    uri.toASCIIString(), status, contentType, contentLength, durationMs);
            Path completedBody = bodyFile;
            bodyFile = null; // ownership is transferred to DownloadResponse
            return new DownloadResponse(completedBody, contentLength, sha256, contentType, status);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to execute curl for document download", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("curl document download was interrupted", e);
        } finally {
            deleteQuietly(bodyFile);
            deleteQuietly(metadataFile);
            deleteQuietly(errorFile);
        }
    }

    void addTlsOptions(List<String> command, DocumentServiceRegistration registration) {
        // Windows Schannel may be unable to reach revocation servers over the VPN.
        // This option preserves certificate chain and hostname verification.
        if (sslNoRevoke && System.getProperty("os.name", "").startsWith("Windows")) {
            command.add("--ssl-no-revoke");
        }
        if (Boolean.FALSE.equals(registration.getVerifyTls())) {
            command.add("--insecure");
        }
    }

    private static String digest(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[64 * 1024];
                for (int read; (read = input.read(buffer)) >= 0;) {
                    if (read > 0) digest.update(buffer, 0, read);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static int seconds(Integer milliseconds, int fallback) {
        return Math.max(1, (int) Math.ceil((milliseconds == null ? fallback : milliseconds) / 1000.0));
    }

    String buildSecureKey(URI uri) {
        String downloadId = queryValue(uri, "downloadId");
        String docCode = queryValue(uri, "docCode");
        String fileName = queryValue(uri, "fileName");
        String packetType = queryValue(uri, "packetType");
        String value = downloadId + "|" + docCode + "|" + fileName + "|" + packetType
                + "|" + authorizationSecret;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-512")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 is unavailable", e);
        }
    }

    private static String queryValue(URI uri, String name) {
        return UriQuery.parse(uri.getRawQuery()).value(name);
    }

    private static String safeBody(Path bodyFile) {
        if (bodyFile == null) return "not captured";
        try {
            if (!Files.isRegularFile(bodyFile) || Files.size(bodyFile) == 0) return "empty";
            String body = Files.readString(bodyFile, StandardCharsets.UTF_8)
                    .replaceAll("[\\r\\n\\t]+", " ").trim();
            return body.length() <= 2000 ? body : body.substring(0, 2000) + "...[truncated]";
        } catch (Exception error) {
            return "unreadable: " + error.getClass().getSimpleName();
        }
    }

    private static int httpStatus(String metadata) {
        if (metadata == null || metadata.isBlank()) return 0;
        String firstLine = metadata.split("\\R", 2)[0].trim();
        try { return Integer.parseInt(firstLine); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String currentRequestValue(String name, boolean header) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return "N/A";
        }
        HttpServletRequest request = attributes.getRequest();
        Object value = header ? request.getHeader(name) : request.getAttribute(name);
        return value == null || value.toString().isBlank() ? "N/A" : value.toString();
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Temporary files are also cleaned by the host's temp-file policy.
        }
    }

    private record UriQuery(java.util.Map<String, String> values) {
        private static UriQuery parse(String rawQuery) {
            java.util.Map<String, String> values = new java.util.HashMap<>();
            if (rawQuery != null && !rawQuery.isBlank()) {
                for (String pair : rawQuery.split("&")) {
                    String[] parts = pair.split("=", 2);
                    values.put(decode(parts[0]), parts.length == 2 ? decode(parts[1]) : "");
                }
            }
            return new UriQuery(values);
        }

        private String value(String name) {
            return values.getOrDefault(name, "");
        }

        private static String decode(String value) {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        }
    }

}
