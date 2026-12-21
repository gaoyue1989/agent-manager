package io.agentmanager.framework.service;

import java.io.ByteArrayInputStream;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.sandbox.opensandbox.OpenSandbox;
import io.agentmanager.framework.service.storage.FileStorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SandboxOutputAutoPresenterTest {

    private static AgentManagerProperties props(boolean enabled, int maxFiles, int presentMaxMb) {
        var fc = mock(AgentManagerProperties.FileConfig.class);
        when(fc.autoPresentOutputs()).thenReturn(enabled);
        when(fc.autoPresentOutputsDir()).thenReturn("outputs");
        when(fc.autoPresentMaxFilesPerTurn()).thenReturn(maxFiles);
        when(fc.presentMaxMb()).thenReturn(presentMaxMb);
        when(fc.storageType()).thenReturn("local");
        var props = mock(AgentManagerProperties.class);
        when(props.file()).thenReturn(fc);
        return props;
    }

    @Test
    void collectsOnlyNewOrModifiedUnpresentedOutputs() throws Exception {
        var store = mock(FileAssetStore.class);
        var storage = mock(FileStorage.class);
        when(storage.writeBounded(anyString(), any(), anyLong(), anyString())).thenReturn(128L);

        var sandbox = mock(OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        var before = new LinkedHashMap<String, OpenSandbox.OutputFileStamp>();
        before.put("outputs/old.pdf", new OpenSandbox.OutputFileStamp(100L, 1000L));
        var after = new LinkedHashMap<String, OpenSandbox.OutputFileStamp>();
        after.put("outputs/old.pdf", new OpenSandbox.OutputFileStamp(100L, 1000L));
        after.put("outputs/already.pdf", new OpenSandbox.OutputFileStamp(200L, 1001L));
        after.put("outputs/new-report.pdf", new OpenSandbox.OutputFileStamp(128L, 1002L));
        after.put("outputs/empty.txt", new OpenSandbox.OutputFileStamp(0L, 1003L));

        when(sandbox.snapshotOutputsDir("outputs")).thenReturn(before, after);
        when(sandbox.statWorkspaceFile("outputs/new-report.pdf")).thenReturn(128L);
        when(sandbox.openWorkspaceStream("outputs/new-report.pdf"))
            .thenReturn(new ByteArrayInputStream(new byte[128]));

        var presenter = new SandboxOutputAutoPresenter(store, storage, props(true, 10, 50));
        presenter.recordTurnStart("s1", sandbox);
        presenter.markPresented("s1", "/workspace/outputs/already.pdf");

        var delivered = presenter.collectUnpresentedOutputs("s1", "alice");

        assertEquals(1, delivered.size());
        assertEquals("new-report.pdf", delivered.get(0).fileName());
        assertEquals("application/pdf", delivered.get(0).mimeType());
        verify(store).insert(any(FileAssetStore.FileAsset.class), any(), anyInt());
    }

    @Test
    void preservesOriginalBeforeSnapshotAcrossReentryAndRollsBackOnInsertFailure() throws Exception {
        var store = mock(FileAssetStore.class);
        doThrow(new RuntimeException("db down")).when(store).insert(any(), any(), anyInt());
        var storage = mock(FileStorage.class);
        when(storage.writeBounded(anyString(), any(), anyLong(), anyString())).thenReturn(64L);

        var sandbox = mock(OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        var after = Map.of("outputs/pre-hitl.pdf", new OpenSandbox.OutputFileStamp(64L, 200L));
        when(sandbox.snapshotOutputsDir("outputs")).thenReturn(Map.of(), after);
        when(sandbox.statWorkspaceFile("outputs/pre-hitl.pdf")).thenReturn(64L);
        when(sandbox.openWorkspaceStream("outputs/pre-hitl.pdf"))
            .thenReturn(new ByteArrayInputStream(new byte[64]));

        var presenter = new SandboxOutputAutoPresenter(store, storage, props(true, 10, 50));
        presenter.recordTurnStart("s-hitl", sandbox);
        presenter.recordTurnStart("s-hitl", sandbox);

        var delivered = presenter.collectUnpresentedOutputs("s-hitl", "alice");
        assertTrue(delivered.isEmpty());
        verify(storage).delete(anyString());
    }

    @Test
    void rejectsForeignSandboxUserAndRespectsMaxFilesCap() throws Exception {
        var store = mock(FileAssetStore.class);
        var storage = mock(FileStorage.class);
        when(storage.writeBounded(anyString(), any(), anyLong(), anyString())).thenReturn(10L);

        var foreignSandbox = mock(OpenSandbox.class);
        when(foreignSandbox.getUserKey()).thenReturn("bob");
        when(foreignSandbox.snapshotOutputsDir("outputs")).thenReturn(Map.of());
        var presenter = new SandboxOutputAutoPresenter(store, storage, props(true, 1, 50));
        presenter.recordTurnStart("s-foreign", foreignSandbox);
        assertTrue(presenter.collectUnpresentedOutputs("s-foreign", "alice").isEmpty());

        var ownSandbox = mock(OpenSandbox.class);
        when(ownSandbox.getUserKey()).thenReturn("alice");
        var after = new LinkedHashMap<String, OpenSandbox.OutputFileStamp>();
        after.put("outputs/a.txt", new OpenSandbox.OutputFileStamp(10L, 100L));
        after.put("outputs/b.txt", new OpenSandbox.OutputFileStamp(10L, 200L));
        when(ownSandbox.snapshotOutputsDir("outputs")).thenReturn(Map.of(), after);
        when(ownSandbox.statWorkspaceFile(anyString())).thenReturn(10L);
        when(ownSandbox.openWorkspaceStream(anyString())).thenReturn(new ByteArrayInputStream(new byte[10]));

        presenter.recordTurnStart("s-cap", ownSandbox);
        var delivered = presenter.collectUnpresentedOutputs("s-cap", "alice");
        assertEquals(1, delivered.size());
        assertEquals("a.txt", delivered.get(0).fileName());
    }

    @Test
    void skipsWhenDisabledOrOversized() throws Exception {
        var store = mock(FileAssetStore.class);
        var storage = mock(FileStorage.class);
        var sandbox = mock(OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");

        var disabled = new SandboxOutputAutoPresenter(store, storage, props(false, 10, 50));
        disabled.recordTurnStart("s-off", sandbox);
        assertTrue(disabled.collectUnpresentedOutputs("s-off", "alice").isEmpty());
        verify(sandbox, never()).snapshotOutputsDir(anyString());

        var enabled = new SandboxOutputAutoPresenter(store, storage, props(true, 10, 1));
        when(sandbox.snapshotOutputsDir("outputs"))
            .thenReturn(Map.of(), Map.of("outputs/huge.bin", new OpenSandbox.OutputFileStamp(2_000_000L, 100L)));
        when(sandbox.statWorkspaceFile("outputs/huge.bin")).thenReturn(2_000_000L);
        enabled.recordTurnStart("s-big", sandbox);
        assertTrue(enabled.collectUnpresentedOutputs("s-big", "alice").isEmpty());
        verify(storage, never()).writeBounded(anyString(), any(), anyLong(), anyString());
    }
}
