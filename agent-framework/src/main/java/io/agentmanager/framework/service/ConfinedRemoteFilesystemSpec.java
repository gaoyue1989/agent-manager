package io.agentmanager.framework.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.workspace.LocalFsMode;

public class ConfinedRemoteFilesystemSpec extends RemoteFilesystemSpec {

    private static final int DEFAULT_MAX_FILE_SIZE_MB = 10;

    private static final Set<String> EXACT_FILE_ROUTES = Set.of(
            "AGENTS.md",
            "MEMORY.md",
            "tools.json"
    );

    public static final Set<String> BASE_RESERVED_SEGMENTS = Set.of(
            "skills",
            "memory",
            "subagents",
            "knowledge",
            "plans",
            "agents",
            "agents.md",
            "memory.md",
            "tools.json",
            "tmp",
            "rules",
            "large_tool_results",
            ".index",
            ".skills-cache",
            ".agents.sha256",
            ".agentscope"
    );

    public static boolean isReservedTopLevelSegment(String segment) {
        if (segment == null || segment.isBlank()) {
            return true;
        }
        String trimmed = segment.trim();
        if (trimmed.startsWith(".")) {
            return true;
        }
        return BASE_RESERVED_SEGMENTS.contains(trimmed.toLowerCase(Locale.ROOT));
    }

    private final Set<String> trackedExtraPrefixes = new LinkedHashSet<>();

    public ConfinedRemoteFilesystemSpec() {
        super();
    }

    public ConfinedRemoteFilesystemSpec(BaseStore store) {
        super(store);
    }

    @Override
    public RemoteFilesystemSpec addSharedPrefix(String prefix) {
        if (prefix != null && !prefix.isBlank()) {
            String normalized = prefix.replace('\\', '/').strip();
            while (normalized.startsWith("/")) {
                normalized = normalized.substring(1);
            }
            if (!normalized.isEmpty()) {
                trackedExtraPrefixes.add(normalized);
            }
        }
        return super.addSharedPrefix(prefix);
    }

    @Override
    public AbstractFilesystem toFilesystem(
            Path workspace, String agentId, NamespaceFactory localNamespaceFactory) {
        AbstractFilesystem built = super.toFilesystem(workspace, agentId, localNamespaceFactory);
        if (!(built instanceof CompositeFilesystem base)) {
            return built;
        }
        String effectiveAgentId =
                (agentId == null || agentId.isBlank()) ? "HarnessAgent" : agentId;
        List<String> routeKeys = new ArrayList<>(List.of(
                "AGENTS.md",
                "MEMORY.md",
                "tools.json",
                "memory/",
                "skills/",
                "subagents/",
                "knowledge/",
                "plans/",
                "agents/" + effectiveAgentId + "/sessions/",
                "agents/" + effectiveAgentId + "/tasks/"
        ));
        routeKeys.addAll(trackedExtraPrefixes);
        Set<String> reservedSegments = new LinkedHashSet<>(BASE_RESERVED_SEGMENTS);
        for (String extra : trackedExtraPrefixes) {
            int slash = extra.indexOf('/');
            String firstSeg = (slash >= 0 ? extra.substring(0, slash) : extra).trim().toLowerCase(Locale.ROOT);
            if (!firstSeg.isEmpty()) {
                reservedSegments.add(firstSeg);
            }
        }
        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        for (String key : routeKeys) {
            AbstractFilesystem backend = base.filesystemFor(key);
            if (EXACT_FILE_ROUTES.contains(key)) {
                backend = new ExactFileGuardFilesystem(backend, key, workspace);
            }
            routes.put(key, backend);
        }
        AbstractFilesystem confinedLocal =
                new ConfinedLocalFilesystem(
                        workspace, DEFAULT_MAX_FILE_SIZE_MB, localNamespaceFactory, reservedSegments);
        return new CompositeFilesystem(confinedLocal, routes);
    }

    private static GrepResult grepSingleContent(
            String displayPath, String content, String pattern, String glob) {
        if (glob != null && !glob.isBlank()) {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob);
            Path p = Path.of(displayPath);
            Path fileName = p.getFileName();
            if (!matcher.matches(p) && (fileName == null || !matcher.matches(fileName))) {
                return GrepResult.success(List.of());
            }
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            return GrepResult.fail("Invalid regex pattern: " + e.getMessage());
        }
        if (content == null || content.isEmpty()) {
            return GrepResult.success(List.of());
        }
        String[] lines = content.split("\r?\n", -1);
        List<GrepMatch> matches = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (compiled.matcher(lines[i]).find()) {
                matches.add(new GrepMatch(displayPath, i + 1, lines[i]));
            }
        }
        return GrepResult.success(matches);
    }

    static final class ExactFileGuardFilesystem implements AbstractFilesystem {

        private final AbstractFilesystem delegate;
        private final String exactFilename;
        private final Path workspace;

        ExactFileGuardFilesystem(AbstractFilesystem delegate, String exactFilename, Path workspace) {
            this.delegate = delegate;
            this.exactFilename = exactFilename;
            this.workspace = workspace;
        }

        private boolean isExactPath(String path) {
            if (path == null || path.isBlank()) {
                return false;
            }
            String stripped = path.startsWith("/") ? path.substring(1) : path;
            return exactFilename.equals(stripped);
        }

        private void verifyWorkspaceFileSymlinkSafety() {
            if (workspace == null) {
                return;
            }
            Path candidate = workspace.resolve(exactFilename);
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try {
                Path workspaceReal = workspace.toRealPath();
                Path candidateReal = candidate.toRealPath();
                if (!candidateReal.startsWith(workspaceReal)) {
                    throw new SecurityException(
                            "Access denied: symbolic link escapes workspace: " + exactFilename);
                }
            } catch (IOException e) {
                throw new SecurityException(
                        "Access denied: cannot verify file containment: " + exactFilename, e);
            }
        }

        @Override
        public LsResult ls(RuntimeContext runtimeContext, String path) {
            if (!isExactPath(path)) {
                return LsResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.ls(runtimeContext, path);
            } catch (SecurityException e) {
                return LsResult.fail(e.getMessage());
            }
        }

        @Override
        public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
            if (!isExactPath(filePath)) {
                return ReadResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.read(runtimeContext, filePath, offset, limit);
            } catch (SecurityException e) {
                return ReadResult.fail(e.getMessage());
            }
        }

        @Override
        public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
            if (!isExactPath(filePath)) {
                return WriteResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.write(runtimeContext, filePath, content);
            } catch (SecurityException e) {
                return WriteResult.fail(e.getMessage());
            }
        }

        @Override
        public EditResult edit(
                RuntimeContext runtimeContext,
                String filePath,
                String oldString,
                String newString,
                boolean replaceAll) {
            if (!isExactPath(filePath)) {
                return EditResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.edit(runtimeContext, filePath, oldString, newString, replaceAll);
            } catch (SecurityException e) {
                return EditResult.fail(e.getMessage());
            }
        }

        @Override
        public GrepResult grep(
                RuntimeContext runtimeContext, String pattern, String path, String glob) {
            if (!isExactPath(path)) {
                return GrepResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                ReadResult read = delegate.read(runtimeContext, path, 0, Integer.MAX_VALUE);
                if (!read.isSuccess() || read.fileData() == null) {
                    return GrepResult.success(List.of());
                }
                return grepSingleContent(exactFilename, read.fileData().content(), pattern, glob);
            } catch (SecurityException e) {
                return GrepResult.fail(e.getMessage());
            }
        }

        @Override
        public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
            if (!isExactPath(path)) {
                return GlobResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.glob(runtimeContext, pattern, path);
            } catch (SecurityException e) {
                return GlobResult.fail(e.getMessage());
            }
        }

        @Override
        public List<FileUploadResponse> uploadFiles(
                RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
            FileUploadResponse[] out = new FileUploadResponse[files.size()];
            List<Map.Entry<String, byte[]>> allowed = new ArrayList<>();
            List<Integer> allowedIdx = new ArrayList<>();
            for (int i = 0; i < files.size(); i++) {
                Map.Entry<String, byte[]> entry = files.get(i);
                if (!isExactPath(entry.getKey())) {
                    out[i] = FileUploadResponse.fail(
                            entry.getKey(),
                            "Access denied: path outside exact file route: " + exactFilename);
                } else {
                    try {
                        verifyWorkspaceFileSymlinkSafety();
                        allowed.add(entry);
                        allowedIdx.add(i);
                    } catch (SecurityException e) {
                        out[i] = FileUploadResponse.fail(entry.getKey(), e.getMessage());
                    }
                }
            }
            if (!allowed.isEmpty()) {
                List<FileUploadResponse> delegated = delegate.uploadFiles(runtimeContext, allowed);
                for (int i = 0; i < allowedIdx.size() && i < delegated.size(); i++) {
                    out[allowedIdx.get(i)] = delegated.get(i);
                }
            }
            return Arrays.asList(out);
        }

        @Override
        public List<FileDownloadResponse> downloadFiles(
                RuntimeContext runtimeContext, List<String> paths) {
            FileDownloadResponse[] out = new FileDownloadResponse[paths.size()];
            List<String> allowed = new ArrayList<>();
            List<Integer> allowedIdx = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) {
                String p = paths.get(i);
                if (!isExactPath(p)) {
                    out[i] = FileDownloadResponse.fail(
                            p,
                            "Access denied: path outside exact file route: " + exactFilename);
                } else {
                    try {
                        verifyWorkspaceFileSymlinkSafety();
                        allowed.add(p);
                        allowedIdx.add(i);
                    } catch (SecurityException e) {
                        out[i] = FileDownloadResponse.fail(p, e.getMessage());
                    }
                }
            }
            if (!allowed.isEmpty()) {
                List<FileDownloadResponse> delegated = delegate.downloadFiles(runtimeContext, allowed);
                for (int i = 0; i < allowedIdx.size() && i < delegated.size(); i++) {
                    out[allowedIdx.get(i)] = delegated.get(i);
                }
            }
            return Arrays.asList(out);
        }

        @Override
        public WriteResult delete(RuntimeContext runtimeContext, String path) {
            if (!isExactPath(path)) {
                return WriteResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.delete(runtimeContext, path);
            } catch (SecurityException e) {
                return WriteResult.fail(e.getMessage());
            }
        }

        @Override
        public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
            if (!isExactPath(fromPath) || !isExactPath(toPath)) {
                return WriteResult.fail("Access denied: path outside exact file route: " + exactFilename);
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.move(runtimeContext, fromPath, toPath);
            } catch (SecurityException e) {
                return WriteResult.fail(e.getMessage());
            }
        }

        @Override
        public boolean exists(RuntimeContext runtimeContext, String path) {
            if (!isExactPath(path)) {
                return false;
            }
            try {
                verifyWorkspaceFileSymlinkSafety();
                return delegate.exists(runtimeContext, path);
            } catch (SecurityException e) {
                return false;
            }
        }
    }

    static final class ConfinedLocalFilesystem extends LocalFilesystem {

        private final Set<String> reservedSegments;

        ConfinedLocalFilesystem(
                Path rootDir,
                int maxFileSizeMb,
                NamespaceFactory namespaceFactory,
                Set<String> reservedSegments) {
            super(rootDir, LocalFsMode.UNRESTRICTED, null, maxFileSizeMb, namespaceFactory);
            this.reservedSegments = reservedSegments;
        }

        @Override
        protected Path resolvePath(RuntimeContext rc, String key) {
            Path anchor = anchorFor(rc);
            if (key == null || key.isBlank() || ".".equals(key) || "./".equals(key) || "/".equals(key)) {
                return anchor;
            }
            if (key.indexOf('\0') >= 0 || key.startsWith("~")) {
                throw new SecurityException("Path traversal not allowed: " + key);
            }
            Path target;
            if (isAbsoluteKey(key)) {
                target = Path.of(key).toAbsolutePath().normalize();
                if (!target.startsWith(anchor)) {
                    throw new SecurityException("Access denied: path outside user workspace: " + key);
                }
            } else {
                target = anchor.resolve(key).normalize();
                if (!target.startsWith(anchor)) {
                    throw new SecurityException("Path traversal not allowed: " + key);
                }
            }
            enforceRealPathContainment(anchor, target, key);
            return target;
        }

        private Path anchorFor(RuntimeContext rc) {
            Path cwd = getCwd();
            NamespaceFactory nf = getNamespaceFactory();
            if (nf == null) {
                return cwd;
            }
            List<String> ns = nf.getNamespace(rc);
            if (ns == null || ns.isEmpty()) {
                throw new SecurityException("Workspace namespace is required");
            }
            Path anchored = cwd;
            boolean first = true;
            for (String seg : ns) {
                if (seg == null || seg.isBlank()) {
                    throw new SecurityException("Invalid workspace namespace segment");
                }
                String trimmed = seg.trim();
                if (trimmed.startsWith(".")
                        || seg.contains("..")
                        || seg.contains("/")
                        || seg.contains("\\")
                        || seg.indexOf('\0') >= 0) {
                    throw new SecurityException("Invalid workspace namespace segment");
                }
                if (first && reservedSegments.contains(trimmed.toLowerCase(Locale.ROOT))) {
                    throw new SecurityException("Reserved workspace namespace segment");
                }
                first = false;
                anchored = anchored.resolve(seg);
            }
            anchored = anchored.normalize();
            if (!anchored.startsWith(cwd) || anchored.equals(cwd)) {
                throw new SecurityException("Workspace namespace escapes root");
            }
            if (Files.exists(anchored, LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(anchored) || !Files.isDirectory(anchored))) {
                throw new SecurityException("Workspace namespace anchor must be a directory");
            }
            return anchored;
        }

        private static void enforceRealPathContainment(Path anchor, Path target, String rawKey) {
            if (Files.isSymbolicLink(anchor)) {
                throw new SecurityException("Access denied: workspace anchor is a symbolic link");
            }
            if (!Files.exists(anchor, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            Path anchorReal;
            try {
                anchorReal = anchor.toRealPath();
            } catch (IOException e) {
                throw new SecurityException("Access denied: cannot resolve workspace anchor", e);
            }
            Path probe = target;
            while (!probe.equals(anchor) && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                probe = probe.getParent();
                if (probe == null || !probe.startsWith(anchor)) {
                    return;
                }
            }
            if (Files.isSymbolicLink(probe)) {
                try {
                    Path resolvedLink = probe.toRealPath();
                    if (!resolvedLink.startsWith(anchorReal)) {
                        throw new SecurityException(
                                "Access denied: symbolic link escapes user workspace: " + rawKey);
                    }
                } catch (IOException e) {
                    throw new SecurityException(
                            "Access denied: unresolvable symbolic link: " + rawKey, e);
                }
                return;
            }
            try {
                Path probeReal = probe.toRealPath();
                if (!probeReal.startsWith(anchorReal)) {
                    throw new SecurityException(
                            "Access denied: path resolves outside user workspace: " + rawKey);
                }
            } catch (IOException e) {
                throw new SecurityException(
                        "Access denied: cannot verify path containment: " + rawKey, e);
            }
        }

        private static boolean isAbsoluteKey(String key) {
            if (key.startsWith("/") || key.startsWith("\\\\")) {
                return true;
            }
            return key.length() >= 3
                    && Character.isLetter(key.charAt(0))
                    && key.charAt(1) == ':'
                    && (key.charAt(2) == '\\' || key.charAt(2) == '/');
        }

        @Override
        public LsResult ls(RuntimeContext runtimeContext, String path) {
            try {
                return super.ls(runtimeContext, path);
            } catch (SecurityException e) {
                return LsResult.fail(e.getMessage());
            }
        }

        @Override
        public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
            try {
                return super.read(runtimeContext, filePath, offset, limit);
            } catch (SecurityException e) {
                return ReadResult.fail(e.getMessage());
            }
        }

        @Override
        public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
            try {
                return super.write(runtimeContext, filePath, content);
            } catch (SecurityException e) {
                return WriteResult.fail(e.getMessage());
            }
        }

        @Override
        public EditResult edit(
                RuntimeContext runtimeContext,
                String filePath,
                String oldString,
                String newString,
                boolean replaceAll) {
            try {
                return super.edit(runtimeContext, filePath, oldString, newString, replaceAll);
            } catch (SecurityException e) {
                return EditResult.fail(e.getMessage());
            }
        }

        @Override
        public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
            try {
                return super.glob(runtimeContext, pattern, path);
            } catch (SecurityException e) {
                return GlobResult.fail(e.getMessage());
            }
        }

        @Override
        public GrepResult grep(
                RuntimeContext runtimeContext, String pattern, String path, String glob) {
            try {
                Path anchor = anchorFor(runtimeContext);
                Path target = resolvePath(runtimeContext, path != null ? path : ".");
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return GrepResult.success(List.of());
                }
                if (Files.isRegularFile(target)) {
                    String content = Files.readString(target, StandardCharsets.UTF_8);
                    String rel = anchor.relativize(target).toString().replace('\\', '/');
                    return grepSingleContent(rel, content, pattern, glob);
                }
                return super.grep(runtimeContext, pattern, path, glob);
            } catch (SecurityException e) {
                return GrepResult.fail(e.getMessage());
            } catch (IOException e) {
                return GrepResult.fail(e.getMessage());
            }
        }

        @Override
        public WriteResult delete(RuntimeContext runtimeContext, String path) {
            try {
                return super.delete(runtimeContext, path);
            } catch (SecurityException e) {
                return WriteResult.fail(e.getMessage());
            }
        }

        @Override
        public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
            try {
                return super.move(runtimeContext, fromPath, toPath);
            } catch (SecurityException e) {
                return WriteResult.fail(e.getMessage());
            }
        }
    }
}
