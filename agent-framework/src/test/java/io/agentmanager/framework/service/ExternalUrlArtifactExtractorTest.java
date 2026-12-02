package io.agentmanager.framework.service;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalUrlArtifactExtractorTest {

    private static final List<String> PREFIXES = List.of(
        "http://platform-backend.agent-platform.svc:8080/api/v1/packages/"
    );

    @Test
    void extractsDownloadUrlFromFlatToolResult() {
        var json = """
            {
              "package_id": "pkg-1",
              "file_name": "weather-agent.zip",
              "download_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-1/download",
              "size": 4096
            }
            """;

        var result = ExternalUrlArtifactExtractor.extract(json, PREFIXES);

        assertEquals(1, result.size());
        var item = result.get(0);
        assertEquals("weather-agent.zip", item.fileName());
        assertEquals("http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-1/download", item.url());
        assertEquals("application/zip", item.mimeType());
        assertEquals(4096L, item.size());
    }

    @Test
    void extractsExplicitDeliverablesArray() {
        var json = """
            {
              "ok": true,
              "_deliverables": [
                {
                  "file_name": "report.pdf",
                  "url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/r1/report.pdf",
                  "mime_type": "application/pdf",
                  "size": 10240
                },
                {
                  "file_name": "blocked.pdf",
                  "url": "https://evil.example.com/blocked.pdf"
                }
              ]
            }
            """;

        var result = ExternalUrlArtifactExtractor.extract(json, PREFIXES);

        assertEquals(1, result.size());
        assertEquals("report.pdf", result.get(0).fileName());
        assertEquals("application/pdf", result.get(0).mimeType());
        assertEquals(10240L, result.get(0).size());
    }

    @Test
    void doesNotFallbackToWalkWhenDeliverablesAllRejected() {
        var json = """
            {
              "_deliverables": [
                {"file_name": "blocked.pdf", "url": "https://evil.example.com/blocked.pdf"}
              ],
              "download_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/fallback/a.zip"
            }
            """;

        assertTrue(ExternalUrlArtifactExtractor.extract(json, PREFIXES).isEmpty());
    }

    @Test
    void skipsErrorPayloadsAndFalseOk() {
        var withError = """
            {
              "error": "build failed",
              "download_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/e1/a.zip"
            }
            """;
        var withFalseOk = """
            {
              "ok": false,
              "download_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/e2/a.zip"
            }
            """;

        assertTrue(ExternalUrlArtifactExtractor.extract(withError, PREFIXES).isEmpty());
        assertTrue(ExternalUrlArtifactExtractor.extract(withFalseOk, PREFIXES).isEmpty());
    }

    @Test
    void rejectsNonWhitelistedAndTraversalUrls() {
        var json = """
            {
              "download_url": "https://other.example.com/a.zip",
              "artifact_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/../secret"
            }
            """;

        var result = ExternalUrlArtifactExtractor.extract(json, PREFIXES);

        assertTrue(result.isEmpty());
    }

    @Test
    void deduplicatesNormalizedUrlsAndFallsBackToPathBasename() {
        var json = """
            {
              "nested": {
                "download_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-2/bundle.zip"
              },
              "file_url": "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-2/bundle.zip"
            }
            """;

        var result = ExternalUrlArtifactExtractor.extract(json, PREFIXES);

        assertEquals(1, result.size());
        assertEquals("bundle.zip", result.get(0).fileName());
        assertEquals("application/zip", result.get(0).mimeType());
    }

    @Test
    void extractsFromArrayWrappedTextAndTruncatesOverlongName() {
        var longName = "a".repeat(260) + ".zip";
        var raw = "prefix [{" +
            "\"file_name\":\"" + longName + "\"," +
            "\"download_url\":\"http://platform-backend.agent-platform.svc:8080/api/v1/packages/p3/x.zip\"" +
            "}] suffix";

        var result = ExternalUrlArtifactExtractor.extract(raw, PREFIXES);

        assertEquals(1, result.size());
        assertTrue(result.get(0).fileName().endsWith(".zip"));
        assertTrue(result.get(0).fileName().length() <= 210);
    }

    @Test
    void handlesEmptyPrefixesAndPlainTextSafely() {
        assertTrue(ExternalUrlArtifactExtractor.extract("{\"download_url\":\"http://platform-backend.agent-platform.svc:8080/api/v1/packages/a\"}", List.of()).isEmpty());
        assertTrue(ExternalUrlArtifactExtractor.extract("plain text without json", PREFIXES).isEmpty());
        assertTrue(ExternalUrlArtifactExtractor.extract(null, PREFIXES).isEmpty());
    }
}
