package io.agentmanager.framework.controller;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.storage.FileStorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileArchiveControllerTest {

    private static FileAssetStore.FileAsset localAsset(String id, String name, long size, String key) {
        return new FileAssetStore.FileAsset(
            id, "alice", "s1", "r1", name, "outputs/" + name,
            "application/pdf", size, "local", key, "generated", "injected", LocalDateTime.now());
    }

    @Test
    void streamsZipForOwnedSessionWithDeduplicatedNames() throws Exception {
        var assetStore = mock(FileAssetStore.class);
        var storage = mock(FileStorage.class);
        var sessionUserStore = mock(SessionUserStore.class);

        when(sessionUserStore.findUserIdBySession("s1")).thenReturn("alice");
        var a1 = localAsset("id-1", "report.pdf", 5L, "generated/202612/id-1-report.pdf");
        var a2 = localAsset("id-2", "report.pdf", 6L, "generated/202612/id-2-report.pdf");
        var ext = new FileAssetStore.FileAsset(
            "id-3", "alice", "s1", "r1", "ext.zip", "ext.zip",
            "application/zip", 999L, "external", "http://x/y", "generated", "injected", LocalDateTime.now());
        var missingBig = localAsset("id-4", "missing-huge.bin", 99L * 1024 * 1024, "generated/202612/missing");
        when(assetStore.listGeneratedByReply("s1", "r1")).thenReturn(List.of(a1, a2, ext, missingBig));
        when(storage.exists(a1.storageKey())).thenReturn(true);
        when(storage.exists(a2.storageKey())).thenReturn(true);
        when(storage.exists(missingBig.storageKey())).thenReturn(false);
        when(storage.read(a1.storageKey())).thenReturn(new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));
        when(storage.read(a2.storageKey())).thenReturn(new ByteArrayInputStream("world!".getBytes(StandardCharsets.UTF_8)));

        var ctrl = new FileArchiveController(assetStore, storage, sessionUserStore, FileControllerTest.testProps());
        var resp = ctrl.downloadArchive("s1", "r1", "alice");

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals("nosniff", resp.getHeaders().getFirst("X-Content-Type-Options"));

        var out = new ByteArrayOutputStream();
        resp.getBody().writeTo(out);
        var entries = new HashMap<String, String>();
        try (var zis = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            var entry = zis.getNextEntry();
            while (entry != null) {
                entries.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                entry = zis.getNextEntry();
            }
        }
        assertEquals(2, entries.size());
        assertEquals("hello", entries.get("report.pdf"));
        assertEquals("world!", entries.get("report (1).pdf"));
    }

    @Test
    void enforcesAuthLimitsAndFailureStatusCodes() throws Exception {
        var assetStore = mock(FileAssetStore.class);
        var storage = mock(FileStorage.class);
        var sessionUserStore = mock(SessionUserStore.class);
        when(sessionUserStore.findUserIdBySession("s-alice")).thenReturn("alice");

        var ctrl = new FileArchiveController(assetStore, storage, sessionUserStore, FileControllerTest.testProps());
        assertEquals(HttpStatus.NOT_FOUND, ctrl.downloadArchive("s-alice", null, "bob").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, ctrl.downloadArchive("___", null, "alice").getStatusCode());

        when(assetStore.listGeneratedBySession("s-alice")).thenThrow(new IllegalStateException("db down"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ctrl.downloadArchive("s-alice", null, "alice").getStatusCode());

        var oversized = localAsset("id-big", "huge.bin", 60L * 1024 * 1024, "generated/202612/huge.bin");
        org.mockito.Mockito.doReturn(List.of(oversized)).when(assetStore).listGeneratedBySession("s-alice");
        when(storage.exists(oversized.storageKey())).thenReturn(true);
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, ctrl.downloadArchive("s-alice", null, "alice").getStatusCode());

        var fcDisabled = mock(AgentManagerProperties.FileConfig.class);
        when(fcDisabled.downloadEnabled()).thenReturn(false);
        var propsDisabled = mock(AgentManagerProperties.class);
        when(propsDisabled.file()).thenReturn(fcDisabled);
        var disabledCtrl = new FileArchiveController(assetStore, storage, sessionUserStore, propsDisabled);
        assertEquals(HttpStatus.FORBIDDEN, disabledCtrl.downloadArchive("s-alice", null, "alice").getStatusCode());
    }

    @Test
    void sanitizesWindowsReservedNames() {
        assertEquals("_CON.txt", FileArchiveController.sanitizeEntryName("CON.txt"));
        assertEquals("safe.pdf", FileArchiveController.sanitizeEntryName("../../safe.pdf"));
        assertEquals("file", FileArchiveController.sanitizeEntryName("..."));
    }
}
