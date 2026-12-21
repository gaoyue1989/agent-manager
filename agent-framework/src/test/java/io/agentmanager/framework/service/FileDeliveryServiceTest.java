package io.agentmanager.framework.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.AgentManagerProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        assertEquals(url, FileDeliveryService.extractExternalUrl(assets.get(0).storageKey()));
        verify(store).insert(any(FileAssetStore.FileAsset.class));
    }

    @Test
    void captureExternalUrlsIsolatesPerSessionAndPerUser() {
        var store = mock(FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download";
        var service = new FileDeliveryService(store, propsWithPrefixes(
            List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/")));

        var aliceAssets = service.captureExternalUrls("alice", """
            {"file_name":"demo.zip","download_url":"http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download","size":512}
            """);
        var bobAssets = service.captureExternalUrls("bob", """
            {"file_name":"demo.zip","download_url":"http://platform-backend.agent-platform.svc:8080/api/v1/packages/p1/download"}
            """);

        assertEquals(1, aliceAssets.size());
        assertEquals(1, bobAssets.size());
        assertEquals("alice", aliceAssets.get(0).userKey());
        assertEquals("bob", bobAssets.get(0).userKey());
        assertEquals(url, FileDeliveryService.extractExternalUrl(aliceAssets.get(0).storageKey()));
        assertEquals(url, FileDeliveryService.extractExternalUrl(bobAssets.get(0).storageKey()));
        assertNotEquals(aliceAssets.get(0).storageKey(), bobAssets.get(0).storageKey());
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

    @Test
    void resolveDeliveryShouldDeduplicateSameHashAndDeleteNewRow() throws Exception {
        var store = mock(FileAssetStore.class);
        var storage = mock(io.agentmanager.framework.service.storage.FileStorage.class);
        var service = new FileDeliveryService(store, propsWithPrefixes(List.of()), storage);

        var existing = new FileAssetStore.FileAsset(
            "fid-old", "alice", "s1", "r1", "report.pdf", "outputs/report.pdf",
            "application/pdf", 100L, "local", "generated/old.pdf", "generated", "injected", LocalDateTime.now());
        var incoming = new FileAssetStore.FileAsset(
            "fid-new", "alice", null, null, "report.pdf", "outputs/report.pdf",
            "application/pdf", 100L, "local", "generated/new.pdf", "generated", "injected", LocalDateTime.now());
        when(store.getVersioned("fid-new"))
            .thenReturn(Optional.of(new FileAssetStore.VersionedAsset(incoming, "hash-same", 1, null)));
        when(store.findLatestGeneratedByPath("s1", "outputs/report.pdf"))
            .thenReturn(Optional.of(new FileAssetStore.VersionedAsset(existing, "hash-same", 1, null)));

        var resolved = service.resolveDelivery(incoming, "s1", "r2", true);

        assertEquals("fid-old", resolved.id());
        verify(store).delete("fid-new");
        verify(storage).delete("generated/new.pdf");
        verify(store, never()).supersede(anyString(), anyString());
    }

    @Test
    void resolveDeliveryShouldSupersedeAndBumpVersionOnDifferentHash() {
        var store = mock(FileAssetStore.class);
        var service = new FileDeliveryService(store, propsWithPrefixes(List.of()));

        var existing = new FileAssetStore.FileAsset(
            "fid-v1", "alice", "s1", "r1", "report.pdf", "outputs/report.pdf",
            "application/pdf", 100L, "local", "generated/v1.pdf", "generated", "injected", LocalDateTime.now());
        var incoming = new FileAssetStore.FileAsset(
            "fid-v2", "alice", null, null, "report.pdf", "outputs/report.pdf",
            "application/pdf", 120L, "local", "generated/v2.pdf", "generated", "injected", LocalDateTime.now());
        when(store.getVersioned("fid-v2"))
            .thenReturn(Optional.of(new FileAssetStore.VersionedAsset(incoming, "hash-new", 1, null)));
        when(store.findLatestGeneratedByPath("s1", "outputs/report.pdf"))
            .thenReturn(Optional.of(new FileAssetStore.VersionedAsset(existing, "hash-old", 1, null)));

        var resolved = service.resolveDelivery(incoming, "s1", "r2", false);

        assertEquals("fid-v2", resolved.id());
        verify(store).updateVersion("fid-v2", 2);
        verify(store).supersede("fid-v1", "fid-v2");
        verify(store).updateSessionId("fid-v2", "s1");
        verify(store).updateReplyId("fid-v2", "r2");
    }

    @Test
    void resolveDeliveryShouldRebindExternalAssetToLatestSession() {
        var store = mock(FileAssetStore.class);
        var service = new FileDeliveryService(store, propsWithPrefixes(List.of()));

        var external = new FileAssetStore.FileAsset(
            "fid-ext", "alice", "s-prev", "r-prev", "pkg.zip", "pkg.zip",
            "application/zip", 512L, "external", "http://127.0.0.1:8080/pkg.zip",
            "generated", "injected", LocalDateTime.now());

        var resolved = service.resolveDelivery(external, "s-curr", "r-curr", false);

        assertEquals("fid-ext", resolved.id());
        verify(store).updateSessionId("fid-ext", "s-curr");
        verify(store).updateReplyId("fid-ext", "r-curr");
    }
}