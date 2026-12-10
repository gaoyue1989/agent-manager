package io.agentmanager.framework.controller;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.agentmanager.framework.service.SkillCatalogService;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.SkillManageService;

/**
 * SkillManageController 契约测试（MockMvc standalone）：聚焦 Skill 下载端点
 * {@code GET /skills/{name}/download} 的 200（zip + attachment 头）、400（非法名）、
 * 404（技能目录不存在）、500（导出 IO 失败）。
 */
class SkillManageControllerTest {

    private MockMvc mvc;
    private SkillManageService manageService;

    @BeforeEach
    void setUp() {
        manageService = mock(SkillManageService.class);
        mvc = MockMvcBuilders.standaloneSetup(new SkillManageController(
            manageService, mock(SkillCatalogService.class), mock(SkillInjectionService.class))).build();
    }

    @Test
    void downloadShouldReturnZipWithAttachmentHeaders() throws Exception {
        var zip = new byte[] {80, 75, 3, 4};
        when(manageService.exportSkillZip("demo")).thenReturn(Optional.of(zip));

        mvc.perform(get("/skills/demo/download"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Type", "application/zip"))
            .andExpect(header().string("Content-Disposition",
                "attachment; filename*=UTF-8''demo.zip"))
            .andExpect(content().bytes(zip));
    }

    @Test
    void downloadShouldReturn404WhenSkillDirMissing() throws Exception {
        when(manageService.exportSkillZip("ghost")).thenReturn(Optional.empty());

        mvc.perform(get("/skills/ghost/download"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void downloadShouldRejectInvalidName() throws Exception {
        mvc.perform(get("/skills/bad..name/download"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_name"));
    }

    @Test
    void downloadShouldReturn500OnExportFailure() throws Exception {
        when(manageService.exportSkillZip("boom")).thenThrow(new IOException("disk"));

        mvc.perform(get("/skills/boom/download"))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.error").value("download_failed"));
    }

    @Test
    void listAllShouldExposeReadOnlyAndToggleWritableHeaders() throws Exception {
        when(manageService.isReadOnly()).thenReturn(true);
        when(manageService.isToggleWritable()).thenReturn(true);

        mvc.perform(get("/skills/manage"))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Skills-Read-Only", "true"))
            .andExpect(header().string("X-Skills-Toggle-Writable", "true"));
    }

    @Test
    void deleteAndContentUpdateShouldReturn403WhenReadOnly() throws Exception {
        when(manageService.isReadOnly()).thenReturn(true);

        mvc.perform(delete("/skills/demo"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error").value("read_only"));

        mvc.perform(put("/skills/demo/content")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"content\":\"body\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error").value("read_only"));
    }

    @Test
    void toggleShouldReturn403WhenToggleNotWritable() throws Exception {
        when(manageService.isToggleWritable()).thenReturn(false);

        mvc.perform(put("/skills/demo/toggle"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error").value("read_only"));
    }

    // ========== /config/skills/batch 批量上传契约（挂载于 /skills）==========

    private static org.springframework.mock.web.MockMultipartFile zipPart(String name) {
        return new org.springframework.mock.web.MockMultipartFile(
            "files", name, "application/zip", new byte[] {80, 75, 3, 4});
    }

    @Test
    void batchUploadShouldReturn403WhenReadOnly() throws Exception {
        when(manageService.isReadOnly()).thenReturn(true);

        mvc.perform(multipart("/skills/batch").file(zipPart("a.zip")))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error").value("read_only"));
    }

    @Test
    void batchUploadShouldReturn400OverTwentyFiles() throws Exception {
        when(manageService.isReadOnly()).thenReturn(false);
        var request = multipart("/skills/batch");
        for (int i = 0; i < 21; i++) {
            request.file(zipPart("s" + i + ".zip"));
        }

        mvc.perform(request)
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("too_many_files"));
    }

    @Test
    void batchUploadShouldReturn400ForNonZipFile() throws Exception {
        when(manageService.isReadOnly()).thenReturn(false);
        var notZip = new org.springframework.mock.web.MockMultipartFile(
            "files", "bundle.tar.gz", "application/gzip", new byte[] {1});

        mvc.perform(multipart("/skills/batch").file(notZip))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_format"));
    }

    @Test
    void batchUploadShouldReturn413ForOversizedFile() throws Exception {
        // >20MB 是 413 PAYLOAD_TOO_LARGE（单文件维度）
        when(manageService.isReadOnly()).thenReturn(false);
        var big = new org.springframework.mock.web.MockMultipartFile(
            "files", "big.zip", "application/zip", new byte[] {80, 75, 3, 4}) {
            @Override
            public long getSize() {
                return 21L * 1024 * 1024;
            }
        };

        mvc.perform(multipart("/skills/batch").file(big))
            .andExpect(status().isPayloadTooLarge())
            .andExpect(jsonPath("$.error").value("file_too_large"));
    }

    @Test
    void batchUploadShouldReturnNamesCountRevisionOnSuccess() throws Exception {
        when(manageService.isReadOnly()).thenReturn(false);
        when(manageService.uploadSkillsBatch(anyList())).thenReturn(
            new SkillManageService.BatchUploadResult(List.of("alpha", "beta"), 7L));

        mvc.perform(multipart("/skills/batch")
                .file(zipPart("alpha.zip")).file(zipPart("beta.zip")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.names[0]").value("alpha"))
            .andExpect(jsonPath("$.names[1]").value("beta"))
            .andExpect(jsonPath("$.count").value(2))
            .andExpect(jsonPath("$.revision").value(7));
    }
}
