package org.gepnic.doors.masterapi.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.gepnic.doors.masterapi.dto.ReportExecutionRequest;
import org.gepnic.doors.masterapi.dto.ReportResult;
import org.gepnic.doors.masterapi.entity.ApiClient;
import org.gepnic.doors.masterapi.model.DocumentServiceRegistration;
import org.gepnic.doors.masterapi.repository.ApiClientRepository;
import org.gepnic.doors.masterapi.repository.DocumentServiceRegistrationRepository;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class DocumentManifestService {

    private static final Pattern TRAILING_NUMBER = Pattern.compile("(\\d+)(?:\\.[^.]+)?$");

    private final ApiClientRepository clientRepository;
    private final DocumentServiceRegistrationRepository registrationRepository;
    private final ReportViewerService reportViewerService;
    private final ObjectMapper objectMapper;
    private final RegisteredDocumentServiceClient documentServiceClient;
    private final DocumentGrantService grants;
    private final DocumentDownloadOrchestrationService downloadPolicies;

    public Map<String, Object> discover(String serviceName, String queryName, String apiKey, Map<String, Object> request) {
        return discover(serviceName, queryName, apiKey, request, false);
    }

    public Map<String, Object> discover(String serviceName, String queryName, String apiKey,
                                        Map<String, Object> request, boolean previewDocumentCalls) {
        ApiClient caller = clientRepository.findByApiKey(apiKey)
                .filter(value -> Boolean.TRUE.equals(value.getIsActive()))
                .orElseThrow(() -> new SecurityException("API Client credentials are invalid or inactive"));
        DocumentServiceRegistration registration = registrationRepository.findByServiceNameIgnoreCase(serviceName)
                .filter(value -> Boolean.TRUE.equals(value.getIsActive()))
                .orElseThrow(() -> new NoSuchElementException("Active document service not found: " + serviceName));
        if (registration.getManifestQueryName() == null || registration.getManifestClientName() == null) {
            throw new IllegalStateException("Document service has no manifest query and ClientName mapping");
        }
        if (!registration.getManifestClientName().equalsIgnoreCase(caller.getClientName())) {
            throw new SecurityException("API key does not belong to the ClientName mapped to this document service");
        }
        if (!registration.getManifestQueryName().equalsIgnoreCase(queryName)) {
            throw new SecurityException("Query Name does not match the Query mapped to this document service");
        }

        String grantScope = grants.currentScope(caller, registration);
        ReportExecutionRequest execution = ReportExecutionRequest.builder()
                .queryUniqueName(registration.getManifestQueryName())
                .agentId(registration.getAgentId())
                .performedBy(registration.getManifestClientName())
                .params(new LinkedHashMap<>(request))
                .page(1)
                .pageSize(200)
                .build();
        ReportResult source = reportViewerService.executeDocumentReport(execution);
        Object normalizedQueryData = normalizeJsonValues(source.data());
        List<Map<String, Object>> documents = new ArrayList<>();
        collectDocuments(normalizedQueryData, registration, request, documents);
        grants.issue(grantScope, documents, request);
        if (previewDocumentCalls) previewDocuments(registration, documents);
        else prepareDownloads(registration, documents,
                source.nodeResponseCodes().get(registration.getAgentId()));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("docsServiceName", registration.getServiceName());
        response.put("agentId", registration.getAgentId());
        response.put("manifestQueryName", registration.getManifestQueryName());
        response.put("manifestClientName", registration.getManifestClientName());
        response.put("eligibilityMode", "OPEN");
        response.put("documentDownloadPolicyCode", registration.getDocumentDownloadPolicyCode());
        response.put("documentCallMode", previewDocumentCalls ? "PREVIEW" : "ON_DEMAND");
        Map<String, Object> intermediateQueryResponse = new LinkedHashMap<>();
        intermediateQueryResponse.put("data", normalizedQueryData);
        intermediateQueryResponse.put("offlineAgents", source.offlineAgents());
        intermediateQueryResponse.put("nodeErrors", source.nodeErrors());
        intermediateQueryResponse.put("nodeResponseCodes", source.nodeResponseCodes());
        intermediateQueryResponse.put("pagination", source.pagination());
        response.put("intermediateQueryResponse", intermediateQueryResponse);
        response.put("documentCount", documents.size());
        response.put("downloadableDocumentCount", documents.stream()
                .filter(value -> "DOWNLOAD_READY".equals(value.get("retrievalStatus"))).count());
        // Retained for response compatibility. Manifest discovery no longer downloads files.
        response.put("retrievedDocumentCount", 0L);
        response.put("failedDocumentCount", 0L);
        response.put("documents", documents);
        return response;
    }

    private void collectDocuments(Object node, DocumentServiceRegistration registration,
                                  Map<String, Object> request, List<Map<String, Object>> documents) {
        collectDocuments(node, registration, request, documents, null);
    }

    private void collectDocuments(Object node, DocumentServiceRegistration registration,
                                  Map<String, Object> request, List<Map<String, Object>> documents,
                                  String tenderId) {
        if (node instanceof Map<?, ?> map) {
            String currentTenderId = tenderId;
            Object published = value(map, "PUBLISHED_DETAILS");
            if (published instanceof Map<?, ?> publishedDetails) {
                currentTenderId = firstNonBlank(text(value(publishedDetails, "t_ID")), tenderId);
            }
            Object financial = value(map, "FINANCIAL_BID_DOC_DETAILS");
            Object summary = value(map, "TENDER_SUMMARY_DOC_DETAILS");
            Object technicalTenders = value(map, "TENDER");
            if (technicalTenders instanceof Collection<?> tenders) {
                normalizeTechnicalOpening(tenders, registration, request, documents);
            }
            if (financial instanceof Map<?, ?> details) {
                normalizeFinancial(details, registration, request, documents, currentTenderId, value(map, "OPENING_DETAILS"));
            } else if (value(map, "t_CHART_DETAILS") != null || value(map, "t_BID_DOCS") != null) {
                // ReportViewerService flattens one level of nested result maps.
                // Accept that internal representation as well as the original AOC JSON.
                normalizeFinancial(map, registration, request, documents, currentTenderId, value(map, "OPENING_DETAILS"));
            }
            if (summary instanceof Map<?, ?> details) {
                normalizeTenderSummary(details, registration, request, documents);
            } else if (value(map, "t_SUMMARY_DOCS") != null) {
                // Also accept the one-level-flattened representation returned by ReportViewerService.
                normalizeTenderSummary(map, registration, request, documents);
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (financial instanceof Map<?, ?>
                        && "FINANCIAL_BID_DOC_DETAILS".equalsIgnoreCase(String.valueOf(entry.getKey()))) continue;
                if (summary instanceof Map<?, ?>
                        && "TENDER_SUMMARY_DOC_DETAILS".equalsIgnoreCase(String.valueOf(entry.getKey()))) continue;
                collectDocuments(entry.getValue(), registration, request, documents, currentTenderId);
            }
        } else if (node instanceof Collection<?> collection) {
            for (Object child : collection) collectDocuments(child, registration, request, documents, tenderId);
        } else if (node instanceof CharSequence text) {
            String json = text.toString().trim();
            if (json.startsWith("{") || json.startsWith("[")) {
                try {
                    collectDocuments(objectMapper.readValue(json, Object.class), registration, request, documents, tenderId);
                } catch (Exception ignored) {
                    // Ordinary text values are not document manifests.
                }
            }
        }
    }

    private Object normalizeJsonValues(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                normalized.put(String.valueOf(entry.getKey()), normalizeJsonValues(entry.getValue()));
            }
            return normalized;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> normalized = new ArrayList<>();
            for (Object item : collection) normalized.add(normalizeJsonValues(item));
            return normalized;
        }
        if (value instanceof CharSequence text) {
            String candidate = text.toString().trim();
            if (candidate.startsWith("{") || candidate.startsWith("[")) {
                try {
                    return normalizeJsonValues(objectMapper.readValue(candidate, Object.class));
                } catch (Exception ignored) {
                    // Preserve non-JSON text exactly as received.
                }
            }
        }
        return value;
    }

    private void normalizeFinancial(Map<?, ?> details, DocumentServiceRegistration registration,
                                    Map<String, Object> request, List<Map<String, Object>> documents,
                                    String tenderId, Object openingDetails) {
        Object bidDocs = value(details, "t_BID_DOCS");
        String derivedWorkItemRefNo = firstDocumentWorkItemRefNo(bidDocs);
        Object chartDetails = value(details, "t_CHART_DETAILS");
        if (chartDetails instanceof Map<?, ?> chartWrapper) {
            Object chart = value(chartWrapper, "t_CHART");
            if (chart instanceof Map<?, ?> chartMap) {
                String fileName = text(value(chartMap, "t_CHART_NAME"));
                String workItemRefNo = firstNonBlank(text(request.get("workItemRefNo")),
                        firstNonBlank(trailingNumber(fileName), derivedWorkItemRefNo));
                add(documents, registration, "BOQCHART", "BOQCHART", workItemRefNo, fileName,
                        text(request.get("bidId")), workItemRefNo, null, "Finance", tenderId);
            }
        }
        if (bidDocs instanceof Collection<?> bids) {
            for (Object bid : bids) {
                if (!(bid instanceof Map<?, ?> bidMap)) continue;
                String bidId = text(value(bidMap, "t_BID_ID"));
                Object docData = value(bidMap, "t_DOC_DATA");
                if (!(docData instanceof Collection<?> files)) continue;
                for (Object file : files) {
                    if (!(file instanceof Map<?, ?> fileMap)) continue;
                    String fileName = withDefaultExtension(
                            text(value(fileMap, "t_DOC_NAME")), ".xls");
                    String documentType = text(value(fileMap, "t_DOC_TYPE"));
                    // These source types use the upstream bid-packet download code; LOA remains LOA.
                    String serviceDocCode = "BOQ".equalsIgnoreCase(documentType)
                            || "EAGREEMENT".equalsIgnoreCase(documentType) ? "BIDPCK" : documentType;
                    add(documents, registration, documentType, serviceDocCode, bidId,
                            fileName, bidId,
                            firstNonBlank(text(request.get("workItemRefNo")), trailingNumber(fileName)),
                            text(value(fileMap, "t_DOC_CODE")), financialBidPacketType(openingDetails, bidId), null);
                }
            }
        }
    }

    private String financialBidPacketType(Object openingDetails, String bidId) {
        if (openingDetails instanceof Map<?, ?> opening
                && value(opening, "FINANCIAL_OPENING_DETAILS") instanceof Map<?, ?> financial
                && value(financial, "BID_DETAILS") instanceof Collection<?> bids) {
            for (Object bid : bids) {
                if (!(bid instanceof Map<?, ?> fields) || bidId == null
                        || !bidId.equals(text(value(fields, "BID_ID")))) continue;
                String status = text(value(fields, "STATUS"));
                if (status != null) {
                    String packet = status.replaceFirst("^(?:Not )?Admitted-", "");
                    if (!packet.equals(status) && packet.matches("(?:Fee/)?(?:PreQual/)?(?:Technical/)?Finance")) {
                        return packet;
                    }
                }
            }
        }
        return "Finance";
    }

    private void normalizeTenderSummary(Map<?, ?> details, DocumentServiceRegistration registration,
                                        Map<String, Object> request, List<Map<String, Object>> documents) {
        Object summaryDocs = value(details, "t_SUMMARY_DOCS");
        if (!(summaryDocs instanceof Collection<?> summaries)) return;
        for (Object summary : summaries) {
            if (!(summary instanceof Map<?, ?> summaryMap)) continue;
            String summaryId = text(value(summaryMap, "t_SUMMARY_ID"));
            Object docData = value(summaryMap, "t_DOC_DATA");
            if (!(docData instanceof Collection<?> files)) continue;
            for (Object file : files) {
                if (!(file instanceof Map<?, ?> fileMap)) continue;
                String fileName = text(value(fileMap, "t_DOC_NAME"));
                // A blank name describes a summary document that has not been uploaded yet.
                if (fileName == null) continue;
                String sourceCode = text(value(fileMap, "t_DOC_CODE"));
                String documentType = text(value(fileMap, "t_DOC_TYPE"));
                String summaryCode = summaryServiceDocCode(sourceCode, summaryId, documentType);
                // The source document type is the download code; TECH/FIN identify only the packet.
                add(documents, registration, documentType, documentType, summaryId, fileName,
                        null, firstNonBlank(text(request.get("workItemRefNo")), summaryId),
                        sourceCode, summaryPacketType(summaryCode), null);
            }
        }
    }

    private void normalizeTechnicalOpening(Collection<?> tenders,
                                           DocumentServiceRegistration registration,
                                           Map<String, Object> request,
                                           List<Map<String, Object>> documents) {
        for (Object tender : tenders) {
            if (!(tender instanceof Map<?, ?> tenderMap)) continue;
            String tenderId = firstNonBlank(text(value(tenderMap, "TENDER_ID")),
                    text(request.get("p_tenderid")));
            Object bidInfo = value(tenderMap, "Bid_Info");
            if (!(bidInfo instanceof Collection<?> bids)) continue;
            for (Object bid : bids) {
                if (!(bid instanceof Map<?, ?> bidMap)) continue;
                String bidId = text(value(bidMap, "BID_ID"));
                String packetType = technicalBidPacketType(tenderMap, bidMap, request);
                Object docInfo = value(bidMap, "DOC_INFO");
                if (bidId == null || !(docInfo instanceof Collection<?> files)) continue;
                for (Object file : files) {
                    if (!(file instanceof Map<?, ?> fileMap)) continue;
                    String documentType = text(value(fileMap, "t_DOC_TYPE"));
                    String fileName = text(value(fileMap, "t_DOC_NAME"));
                    String sourceCode = text(value(fileMap, "t_DOC_CODE"));
                    add(documents, registration, documentType, documentType, bidId, fileName,
                            bidId, tenderId, sourceCode, packetType, bidId);
                }
            }
        }
    }

    private String technicalBidPacketType(Map<?, ?> tender, Map<?, ?> bid,
                                          Map<String, Object> request) {
        String configured = firstNonBlank(text(value(bid, "PACKET_TYPE")),
                firstNonBlank(text(value(bid, "OPENING_TYPE")),
                        firstNonBlank(text(value(tender, "PACKET_TYPE")),
                                firstNonBlank(text(value(tender, "OPENING_TYPE")),
                                        text(request.get("packetType"))))));
        String status = text(value(bid, "STATUS"));
        if (configured == null) configured = status;
        if (configured != null) {
            configured = configured.replaceFirst("^(?:Not )?Admitted-", "").trim();
            if (!configured.isBlank()) return configured;
        }
        // Legacy technical-opening query responses do not expose OPENING_TYPE.
        // GePNIC's document service rejects the display label "Technical" and
        // expects the actual bid-packet path used by these records.
        return "Fee/PreQual/Technical";
    }

    private String summaryServiceDocCode(String sourceCode, String summaryId, String documentType) {
        if (sourceCode != null && summaryId != null
                && sourceCode.toUpperCase(Locale.ROOT).endsWith(summaryId.toUpperCase(Locale.ROOT))) {
            String prefix = sourceCode.substring(0, sourceCode.length() - summaryId.length());
            if (!prefix.isBlank()) return prefix;
        }
        return firstNonBlank(sourceCode, documentType);
    }

    private String summaryPacketType(String serviceDocCode) {
        if (serviceDocCode == null) return "";
        String normalized = serviceDocCode.toUpperCase(Locale.ROOT);
        if (normalized.startsWith("TECH")) return "Technical";
        if (normalized.startsWith("FIN")) return "Finance";
        return normalized.equals("AOC") ? "AOC" : serviceDocCode;
    }

    private String firstDocumentWorkItemRefNo(Object bidDocs) {
        if (!(bidDocs instanceof Collection<?> bids)) return null;
        for (Object bid : bids) {
            if (!(bid instanceof Map<?, ?> bidMap)) continue;
            Object docData = value(bidMap, "t_DOC_DATA");
            if (!(docData instanceof Collection<?> files)) continue;
            for (Object file : files) {
                if (!(file instanceof Map<?, ?> fileMap)) continue;
                String candidate = trailingNumber(text(value(fileMap, "t_DOC_NAME")));
                if (candidate != null) return candidate;
            }
        }
        return null;
    }

    private void add(List<Map<String, Object>> documents, DocumentServiceRegistration registration,
                     String documentType, String serviceDocCode, String downloadId, String fileName,
                     String bidId, String workItemRefNo, String sourceDocumentCode,
                     String packetType, String outputFilePrefix) {
        if (downloadId == null || fileName == null || serviceDocCode == null) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("docsServiceName", registration.getServiceName());
        item.put("documentType", documentType);
        item.put("serviceDocCode", serviceDocCode);
        item.put("packetType", packetType == null ? "" : packetType);
        item.put("downloadId", downloadId);
        item.put("fileName", fileName);
        item.put("bidId", bidId);
        item.put("workItemRefNo", workItemRefNo);
        item.put("sourceDocumentCode", sourceDocumentCode);
        if (outputFilePrefix != null) item.put("outputFilePrefix", outputFilePrefix);
        documents.add(item);
    }

    private void prepareDownloads(DocumentServiceRegistration registration,
                                  List<Map<String, Object>> documents,
                                  Integer queryResponseCode) {
        for (Map<String, Object> document : documents) {
            String downloadId = required(document.get("downloadId"), "downloadId");
            String serviceDocCode = required(document.get("serviceDocCode"), "serviceDocCode");
            String fileName = required(document.get("fileName"), "fileName");
            String packetType = required(document.get("packetType"), "packetType");
            document.put("retrievalStatus", "DOWNLOAD_READY");
            document.put("documentServiceCall", documentServiceCall(
                    registration, downloadId, serviceDocCode, fileName, packetType));
            document.put("queryResponseCode", queryResponseCode);
            document.put("downloadOperation", downloadOperation(registration, document));
        }
    }

    private void previewDocuments(DocumentServiceRegistration registration,
                                  List<Map<String, Object>> documents) {
        for (Map<String, Object> document : documents) {
            String downloadId = required(document.get("downloadId"), "downloadId");
            String serviceDocCode = required(document.get("serviceDocCode"), "serviceDocCode");
            String fileName = required(document.get("fileName"), "fileName");
            String packetType = required(document.get("packetType"), "packetType");
            document.put("retrievalStatus", "PREVIEW_NOT_EXECUTED");
            document.put("documentServiceCall", documentServiceCall(
                    registration, downloadId, serviceDocCode, fileName, packetType));
        }
    }

    private Map<String, Object> documentServiceCall(DocumentServiceRegistration registration,
                                                    String downloadId, String serviceDocCode,
                                                    String fileName, String packetType) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("method", "GET");
        call.put("endpoint", documentServiceClient.buildDownloadUri(
                registration, downloadId, serviceDocCode, fileName, packetType).toString());
        call.put("downloadId", downloadId);
        call.put("docCode", serviceDocCode);
        call.put("fileName", fileName);
        call.put("packetType", packetType);
        return call;
    }

    private Map<String, Object> downloadOperation(DocumentServiceRegistration registration,
                                                  Map<String, Object> document) {
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("method", "POST");
        operation.put("endpoint", "/api/v1/master/gateway/documents/services/"
                + registration.getServiceName() + "/download");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("downloadId", document.get("downloadId"));
        body.put("docCode", document.get("serviceDocCode"));
        body.put("fileName", document.get("fileName"));
        body.put("packetType", document.get("packetType"));
        body.put("queryResponseCode", document.get("queryResponseCode"));
        operation.put("body", body);
        operation.put("returns", "BINARY_ATTACHMENT");
        return operation;
    }

    public RegisteredDocumentServiceClient.DocumentPayload downloadDocument(
            String serviceName, String apiKey, Map<String, Object> request) {
        ApiClient caller = clientRepository.findByApiKey(apiKey)
                .filter(value -> Boolean.TRUE.equals(value.getIsActive()))
                .orElseThrow(() -> new SecurityException("API Client credentials are invalid or inactive"));
        DocumentServiceRegistration registration = registrationRepository.findByServiceNameIgnoreCase(serviceName)
                .filter(value -> Boolean.TRUE.equals(value.getIsActive()))
                .orElseThrow(() -> new NoSuchElementException(
                        "Active document service not found: " + serviceName));
        if (registration.getManifestClientName() == null
                || !registration.getManifestClientName().equalsIgnoreCase(caller.getClientName())) {
            throw new SecurityException("API key does not belong to the ClientName mapped to this document service");
        }
        var approvedParameters = grants.require(grants.currentScope(caller, registration), request);
        downloadPolicies.authorizeRegisteredDocument(caller, registration, request, approvedParameters);
        return documentServiceClient.download(
                registration,
                required(request.get("downloadId"), "downloadId"),
                required(request.get("docCode"), "docCode"),
                safeDownloadFileName(required(request.get("fileName"), "fileName")),
                text(request.get("packetType")) == null ? "" : text(request.get("packetType")));
    }

    private String safeDownloadFileName(String value) {
        if (value.equals(".") || value.equals("..")
                || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0
                || value.chars().anyMatch(Character::isISOControl)
                || !value.equals(java.nio.file.Path.of(value).getFileName().toString())) {
            throw new IllegalArgumentException("Invalid document filename");
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> objectMap(Object value) {
        return value instanceof Map<?, ?> map ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
    }

    private Object value(Map<?, ?> map, String key) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (key.equalsIgnoreCase(String.valueOf(entry.getKey()))) return entry.getValue();
        }
        return null;
    }

    private String text(Object value) {
        String result = value == null ? "" : String.valueOf(value).trim();
        return result.isBlank() ? null : result;
    }

    private String trailingNumber(String value) {
        if (value == null) return null;
        Matcher matcher = TRAILING_NUMBER.matcher(value);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String firstNonBlank(String first, String second) {
        return first != null ? first : second;
    }

    private String withDefaultExtension(String fileName, String extension) {
        if (fileName == null || fileName.isBlank()) return fileName;
        int lastSlash = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
        int lastDot = fileName.lastIndexOf('.');
        return lastDot > lastSlash ? fileName : fileName + extension;
    }

    private String required(Object value, String field) {
        String result = text(value);
        if (result == null) throw new IllegalArgumentException(field + " is required");
        return result;
    }
}
