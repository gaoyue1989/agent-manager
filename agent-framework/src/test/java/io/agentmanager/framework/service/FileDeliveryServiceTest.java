package io.agentmanager.framework.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.AgentManagerProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FileDeliveryServiceTest {

    private static AgentManagerProperties propsWithPrefixes(List<String> prefixes) {
        var fileConfig = mock(AgentManagerProperties.FileConfig.class);
        when(fileConfig.externalUrlPrefixList()).thenReturn(prefixes);
        var props = mock(AgentManagerProperties.class);
        when(props.file()).thenReturn(fileConfig);
        return props;
    }

    @Test
    void captureExternalUrlsInsertsNewAsset() {
        var store = mock(FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download";
        when(store.findByStorage("external", url)).thenReturn(Optional.empty());

        var service = new FileDeliveryService(store, propsWithPrefixes(
            List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/")));

        var assets = service.captureExternalUrls("alice", """
            {"file_name":"demo.zip","download_url":"http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download","size":512}
            """);

        assertEquals(1, assets.size());
        assertEquals("demo.zip", assets.get(0).fileName());
        assertEquals("external", assets.get(0).storageType());
        assertEquals(url, assets.get(0).storageKey());
        verify(store).insert(any(FileAssetStore.FileAsset.class));
    }

    @Test
    void captureExternalUrlsReusesSameUserAssetIdempotently() {
        var store = mock(FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download";
        var existing = new FileAssetStore.FileAsset(
            "existing-id-1", "alice", "s1", "r1", "demo.zip", "demo.zip",
            "application/zip", 512L, "external", url, "generated", "injected", LocalDateTime.now()
        );
        when(store.findByStorage("external", url)).thenReturn(Optional.of(existing));

        var service = new FileDeliveryService(store, propsWithPrefixes(
            List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/")));

        var assets = service.captureExternalUrls("alice", """
            {"file_name":"demo.zip","download_url":"http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download","size":512}
            """);

        assertEquals(1, assets.size());
        assertEquals("existing-id-1", assets.get(0).id());
        verify(store, never()).insert(any());
    }

    @Test
    void rejectsCrossUserReuseOfExistingExternalAsset() {
        var store = mock(FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download";
        var existing = new FileAssetStore.FileAsset(
            "existing-id-1", "alice", "s1", "r1", "demo.zip", "demo.zip",
            "application/zip", 512L, "external", url, "generated", "injected", LocalDateTime.now()
        );
        when(store.findByStorage("external", url)).thenReturn(Optional.of(existing));

        var service = new FileDeliveryService(store, propsWithPrefixes(
            List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/")));

        var assets = service.captureExternalUrls("bob", """
            {"file_name":"demo.zip","download_url":"http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download"}
            """);

        assertTrue(assets.isEmpty());
        verify(store, never()).insert(any());
    }

    @Test
    void bindToSessionIfUnownedProtectsOtherSessionHistory() {
        var store = mock(FileAssetStore.class);
        var service = new FileDeliveryService(store, propsWithPrefixes(List.of()));

        var otherSessionAsset = new FileAssetStore.FileAsset(
            "fid-1", "alice", "s-old", "r-old", "demo.zip", "demo.zip",
            "application/zip", 100L, "external", "http://x/1", "generated", "injected", LocalDateTime.now()
        );
        service.bindToSessionIfUnowned(otherSessionAsset, "s-new", "r-new");
        verify(store, never()).updateSessionId(anyString(), anyString());
        verify(store, never()).updateReplyId(anyString(), anyString());

        var unownedAsset = new FileAssetStore.FileAsset(
            "fid-2", "alice", null, null, "demo.zip", "demo.zip",
            "application/zip", 100L, "external", "http://x/2", "generated", "injected", LocalDateTime.now()
        );
        service.bindToSessionIfUnowned(unownedAsset, "s-new", "r-new");
        verify(store).updateReplyId("fid-2", "r-new");
        verify(store).updateSessionId("fid-2", "s-new");
    }

    @Test
    void rejectsOverlongStorageKeyUrl() {
        var store = mock(FileAssetStore.class);
        var prefix = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/";
        var service = new FileDeliveryService(store, propsWithPrefixes(List.of(prefix)));
        var overlongUrl = prefix + "x".repeat(520);

        assertTrue(service.registerExternalUrl("alice", "a.zip", overlongUrl, "application/zip", 10L).isEmpty());
        verify(store, never()).insert(any());
    }

    @Test
    void buildFileReadyPayloadRespectsForwardedPrefix() {
        var store = mock(FileAssetStore.class);
        var service = new FileDeliveryService(store, propsWithPrefixes(List.of()));
        var asset = new FileAssetStore.FileAsset(
            "fid-1", "alice", "s1", "r1", "demo.zip", "demo.zip",
            "application/zip", 1024L, "external", "http://x/y", "generated", "injected", LocalDateTime.now()
        );

        var direct = service.buildFileReadyPayload(asset, null);
        assertEquals("/files/fid-1", direct.get("download_url"));
        assertEquals("file_ready", direct.get("type"));

        var proxied = service.buildFileReadyPayload(asset, "/agent/release");
        assertEquals("/agent/release/files/fid-1", proxied.get("download_url"));
        assertTrue(service.captureExternalUrls("alice", "{}").isEmpty());
    }
}
