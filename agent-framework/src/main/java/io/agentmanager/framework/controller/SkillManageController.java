package io.agentmanager.framework.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import io.agentmanager.framework.service.SkillCatalogService;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.SkillManageService;

/**
 * Skill 管理 API：提供 zip 上传、删除、启停切换、内容读取/修改等操作。
 *
 * <p>所有文件操作直接作用于 /config/skills 目录（L2 仓库事实来源），
 * HarnessSkillMiddleware 下轮推理自动重扫目录，无需重启 Agent。
 */
@RestController
@RequestMapping("/skills")
public class SkillManageController {
    private static final Logger log = LoggerFactory.getLogger(SkillManageController.class);

    private final SkillManageService manageService;
    private final SkillCatalogService catalogService;
    private final SkillInjectionService skillInjectionService;

    public SkillManageController(SkillManageService manageService,
                                 SkillCatalogService catalogService,
                                 SkillInjectionService skillInjectionService) {
        this.manageService = manageService;
        this.catalogService = catalogService;
        this.skillInjectionService = skillInjectionService;
    }

    /**
     * 列出所有 Skill（含启停状态）。
     * 区别于 GET /skills（只返回启用的），此端点返回全部，供管理页面使用。
     */
    @GetMapping("/manage")
    public ResponseEntity<List<Map<String, Object>>> listAll() {
        return ResponseEntity.ok()
            .header("X-Skills-Read-Only", String.valueOf(manageService.isReadOnly()))
            .header("X-Skills-Toggle-Writable", String.valueOf(manageService.isToggleWritable()))
            .body(catalogService.listAll());
    }

    /**
     * 列出可用的 Skill 摘要（供前端 /Skill 提示使用）。
     * 仅返回已启用 Skill 的 name + description + displayName（中文显示名，SKILL.md
     * frontmatter 的 displayName 字段，缺省空串），精简字段降低传输开销。
     * 前端可在输入框中检测 / 符号后调用此接口展示候选列表。
     */
    @GetMapping("/available")
    public List<Map<String, String>> listAvailable(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "skills", required = false) String skills) {
        // 网关注入的 X-User-Id 优先（登录态真实用户）；无则回落查询参数（调试/测试）
        var effective = effectiveUserId(headerUserId, userId);
        // 本轮可用技能列表（session-skill-list-design §6）：缺省/空串 = 不过滤
        return catalogService.availableSkills(effective, ToolController.parseSkillNames(skills));
    }

    /**
     * 解析消息中的 /Skill 引用（预览用）。
     * 前端在输入过程中可调用此接口实时展示已匹配的 Skill 列表。
     * 按 session userId 合并该用户的 L4 个人技能（X-User-Id 头优先）。
     *
     * @param message 用户输入的消息片段
     */
    @GetMapping("/parse-refs")
    public ResponseEntity<Map<String, Object>> parseReferences(
            @RequestParam("message") String message,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "skills", required = false) String skills) {
        var refs = skillInjectionService.parseSkillReferences(
            message, effectiveUserId(headerUserId, userId), ToolController.parseSkillNames(skills));
        return ResponseEntity.ok(Map.of("skills", refs, "count", refs.size()));
    }

    /** 取生效 userId：网关 Header 优先，其次查询参数 */
    private static String effectiveUserId(String headerUserId, String queryUserId) {
        return (headerUserId != null && !headerUserId.isBlank()) ? headerUserId : queryUserId;
    }

    /**
     * 上传 zip 格式的 Skill 包。
     *
     * <p>zip 结构要求：
     * <ul>
     *   <li>根目录直接包含 SKILL.md（扁平结构），或</li>
     *   <li>一层或多层子目录包含 SKILL.md（包裹结构，用户常对整个文件夹压缩）</li>
     * </ul>
     *
     * <p>skill 名称优先取 SKILL.md frontmatter 的 name 字段。
     */
    @PostMapping(value = "/batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadBatch(
            @RequestParam("files") List<MultipartFile> files) {
        if (manageService.isReadOnly()) {
            return err(HttpStatus.FORBIDDEN, "read_only", "当前技能目录为只读挂载，不支持上传系统技能");
        }
        if (files == null || files.isEmpty()) {
            return err(HttpStatus.BAD_REQUEST, "no_file", "请至少选择一个 zip 文件");
        }
        if (files.size() > 20) {
            return err(HttpStatus.BAD_REQUEST, "too_many_files", "单次批量上传最多支持 20 个 Skill 包");
        }
        var zips = new java.util.ArrayList<SkillManageService.UploadedZip>(files.size());
        var openedStreams = new java.util.ArrayList<java.io.InputStream>(files.size());
        try {
            for (var file : files) {
                if (file == null || file.isEmpty()) {
                    return err(HttpStatus.BAD_REQUEST, "no_file", "存在空的上传文件");
                }
                var fileName = file.getOriginalFilename();
                if (fileName == null || !fileName.toLowerCase().endsWith(".zip")) {
                    return err(HttpStatus.BAD_REQUEST, "invalid_format", "仅支持 .zip 格式的 Skill 包");
                }
                if (file.getSize() > 20 * 1024 * 1024) {
                    return err(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large", "文件大小超过 20MB 限制");
                }
                var in = file.getInputStream();
                openedStreams.add(in);
                zips.add(new SkillManageService.UploadedZip(in, fileName));
            }
            var result = manageService.uploadSkillsBatch(zips);
            var resp = new LinkedHashMap<String, Object>();
            resp.put("names", result.names());
            resp.put("count", result.names().size());
            resp.put("revision", result.revision());
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.BAD_REQUEST, "upload_failed", e.getMessage());
        } catch (IOException e) {
            log.warn("Skill batch upload failed: {}", e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "upload_failed", "批量上传失败: " + e.getMessage());
        } finally {
            for (var in : openedStreams) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file) {
        if (manageService.isReadOnly()) {
            return err(HttpStatus.FORBIDDEN, "read_only", "当前技能目录为只读挂载，不支持上传系统技能");
        }
        if (file == null || file.isEmpty()) {
            return err(HttpStatus.BAD_REQUEST, "no_file", "请选择要上传的 zip 文件");
        }
        var fileName = file.getOriginalFilename();
        if (fileName == null || !fileName.toLowerCase().endsWith(".zip")) {
            return err(HttpStatus.BAD_REQUEST, "invalid_format", "仅支持 .zip 格式的 Skill 包");
        }
        // 大小上限 20MB
        if (file.getSize() > 20 * 1024 * 1024) {
            return err(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large", "文件大小超过 20MB 限制");
        }
        try (var in = file.getInputStream()) {
            var name = manageService.uploadSkill(in, fileName);
            var skill = catalogService.listAll().stream()
                .filter(s -> name.equals(s.get("name")))
                .findFirst().orElse(null);
            var resp = new LinkedHashMap<String, Object>();
            resp.put("name", name);
            resp.put("message", "Skill '" + name + "' 上传成功");
            if (skill != null) {
                resp.put("skill", skill);
            }
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.BAD_REQUEST, "upload_failed", e.getMessage());
        } catch (IOException e) {
            log.warn("Skill upload failed: {}", e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "upload_failed", "上传失败: " + e.getMessage());
        }
    }

    /** 删除指定 Skill */
    @DeleteMapping("/{name}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String name) {
        // 安全校验：防止路径注入
        if (name.contains("..") || name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            return err(HttpStatus.BAD_REQUEST, "invalid_name", "无效的 Skill 名称");
        }
        if (manageService.isReadOnly()) {
            return err(HttpStatus.FORBIDDEN, "read_only", "当前技能目录为只读挂载，不支持删除系统技能");
        }
        try {
            var deleted = manageService.deleteSkill(name);
            if (!deleted) {
                return err(HttpStatus.NOT_FOUND, "not_found", "Skill '" + name + "' 不存在");
            }
            return ResponseEntity.ok(Map.of("name", name, "message", "Skill '" + name + "' 已删除"));
        } catch (IOException e) {
            log.warn("Skill delete failed: {}", e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "delete_failed", "删除失败: " + e.getMessage());
        }
    }

    /**
     * 下载指定 Skill 的整目录为 zip。
     *
     * <p>以 {@code /config/skills/{name}} 目录为事实来源，打包技能内全部文件（含 scripts 等资源，
     * 保留原始字节）。技能仅被 frontmatter 声明而无目录（{@code declaredButMissing}）→ 404。
     * 文件名 {@code {name}.zip}（RFC 5987 filename* 编码，支持中文）。
     */
    @GetMapping("/{name}/download")
    public ResponseEntity<?> download(@PathVariable String name) {
        if (name.contains("..") || name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            return err(HttpStatus.BAD_REQUEST, "invalid_name", "无效的 Skill 名称");
        }
        Optional<byte[]> zip;
        try {
            zip = manageService.exportSkillZip(name);
        } catch (IOException e) {
            log.warn("Skill export failed for {}: {}", name, e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "download_failed", "下载失败: " + e.getMessage());
        }
        if (zip.isEmpty()) {
            return err(HttpStatus.NOT_FOUND, "not_found", "Skill '" + name + "' 不存在（可能仅为 frontmatter 声明）");
        }
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentLength(zip.get().length);
        headers.set(HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename*=UTF-8''" + urlEncode(name + ".zip"));
        headers.set("X-Content-Type-Options", "nosniff");
        return ResponseEntity.ok().headers(headers).body(zip.get());
    }

    /** 切换 Skill 启停状态 */
    @PutMapping("/{name}/toggle")
    public ResponseEntity<Map<String, Object>> toggle(@PathVariable String name) {
        if (name.contains("..") || name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            return err(HttpStatus.BAD_REQUEST, "invalid_name", "无效的 Skill 名称");
        }
        if (!manageService.isToggleWritable()) {
            return err(HttpStatus.FORBIDDEN, "read_only", "当前技能目录为只读挂载且未配置共享数据库，不支持切换系统技能状态");
        }
        try {
            var nowEnabled = manageService.toggleSkill(name);
            var status = nowEnabled ? "已启用" : "已禁用";
            return ResponseEntity.ok(Map.of(
                "name", name,
                "enabled", nowEnabled,
                "message", "Skill '" + name + "' " + status
            ));
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.NOT_FOUND, "not_found", e.getMessage());
        } catch (IOException e) {
            log.warn("Skill toggle failed: {}", e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "toggle_failed", "操作失败: " + e.getMessage());
        }
    }

    /** 读取 Skill 的 SKILL.md 内容 */
    @GetMapping("/{name}/content")
    public ResponseEntity<Map<String, Object>> getContent(@PathVariable String name) {
        if (name.contains("..") || name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            return err(HttpStatus.BAD_REQUEST, "invalid_name", "无效的 Skill 名称");
        }
        try {
            var content = manageService.readSkillContent(name);
            return ResponseEntity.ok(Map.of("name", name, "content", content));
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.NOT_FOUND, "not_found", e.getMessage());
        } catch (IOException e) {
            log.warn("Read skill content failed: {}", e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "read_failed", "读取失败: " + e.getMessage());
        }
    }

    /** 修改 Skill 的 SKILL.md 内容 */
    @PutMapping("/{name}/content")
    public ResponseEntity<Map<String, Object>> updateContent(
            @PathVariable String name,
            @RequestBody Map<String, String> body) {
        if (name.contains("..") || name.contains("/") || name.contains("\\") || name.startsWith(".")) {
            return err(HttpStatus.BAD_REQUEST, "invalid_name", "无效的 Skill 名称");
        }
        var content = body.get("content");
        if (content == null || content.isBlank()) {
            return err(HttpStatus.BAD_REQUEST, "empty_content", "内容不能为空");
        }
        // 大小限制 100KB
        if (content.getBytes(StandardCharsets.UTF_8).length > 100 * 1024) {
            return err(HttpStatus.PAYLOAD_TOO_LARGE, "content_too_large", "SKILL.md 内容超过 100KB 限制");
        }
        if (manageService.isReadOnly()) {
            return err(HttpStatus.FORBIDDEN, "read_only", "当前技能目录为只读挂载，不支持编辑系统技能");
        }
        try {
            manageService.writeSkillContent(name, content);
            return ResponseEntity.ok(Map.of("name", name, "message", "Skill '" + name + "' 内容已更新"));
        } catch (IllegalStateException e) {
            return err(HttpStatus.BAD_REQUEST, "invalid_skill_content", e.getMessage());
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.NOT_FOUND, "not_found", e.getMessage());
        } catch (IOException e) {
            log.warn("Write skill content failed: {}", e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "write_failed", "修改失败: " + e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> err(HttpStatus status, String code, String message) {
        var body = new LinkedHashMap<String, Object>();
        body.put("error", code);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }

    /** 文件名 URL 编码（RFC 5987 filename*，支持中文技能名） */
    private static String urlEncode(String name) {
        try {
            return java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        } catch (Exception e) {
            return "skill.zip";
        }
    }
}
