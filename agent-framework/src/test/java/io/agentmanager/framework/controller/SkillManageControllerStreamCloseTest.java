package io.agentmanager.framework.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import io.agentmanager.framework.service.SkillCatalogService;
import io.agentmanager.framework.service.SkillManageService;

class SkillManageControllerStreamCloseTest {

    private static MultipartFile trackingZip(String filename, AtomicBoolean closedFlag) {
        return new MockMultipartFile("files", filename, "application/zip", new byte[] { 1, 2, 3 }) {
            @Override
            public InputStream getInputStream() throws IOException {
                return new ByteArrayInputStream(new byte[] { 1, 2, 3 }) {
                    @Override
                    public void close() throws IOException {
                        closedFlag.set(true);
                        super.close();
                    }
                };
            }
        };
    }

    @Test
    void uploadShouldCloseInputStream() throws Exception {
        var manage = mock(SkillManageService.class);
        var catalog = mock(SkillCatalogService.class);
        when(manage.isReadOnly()).thenReturn(false);
        when(manage.uploadSkill(any(InputStream.class), anyString())).thenReturn("demo");
        when(catalog.listAll()).thenReturn(List.of());

        var controller = new SkillManageController(manage, catalog, null);
        var closed = new AtomicBoolean(false);
        var resp = controller.upload(trackingZip("demo.zip", closed));
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertTrue(closed.get());
    }

    @Test
    void uploadBatchShouldCloseAllOpenedStreamsEvenOnEarlyValidationFailure() throws Exception {
        var manage = mock(SkillManageService.class);
        var catalog = mock(SkillCatalogService.class);
        when(manage.isReadOnly()).thenReturn(false);
        when(manage.uploadSkillsBatch(anyList())).thenReturn(new SkillManageService.BatchUploadResult(List.of("a"), 1L));

        var controller = new SkillManageController(manage, catalog, null);
        var closed1 = new AtomicBoolean(false);
        var invalidFile = new MockMultipartFile("files", "bad.txt", "text/plain", new byte[] { 1 });

        var resp = controller.uploadBatch(List.of(trackingZip("a.zip", closed1), invalidFile));
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertTrue(closed1.get());
    }
}
