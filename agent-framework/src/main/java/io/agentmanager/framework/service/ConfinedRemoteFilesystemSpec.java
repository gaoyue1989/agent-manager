package io.agentmanager.framework.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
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
        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        for (String key : routeKeys) {
            routes.put(key, base.filesystemFor(key));
        }
        AbstractFilesystem confinedLocal =
                new ConfinedLocalFilesystem(workspace, DEFAULT_MAX_FILE_SIZE_MB, localNamespaceFactory);
        return new CompositeFilesystem(confinedLocal, routes);
    }

    static final class ConfinedLocalFilesystem extends LocalFilesystem {

        ConfinedLocalFilesystem(
                Path rootDir, int maxFileSizeMb, NamespaceFactory namespaceFactory) {
            super(rootDir, LocalFsMode.UNRESTRICTED, null, maxFileSizeMb, namespaceFactory);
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
                return cwd;
            }
            Path anchored = cwd;
            for (String seg : ns) {
                if (seg == null
                        || seg.isBlank()
                        || seg.contains("..")
                        || seg.contains("/")
                        || seg.contains("\\")
                        || seg.indexOf('\0') >= 0) {
                    throw new SecurityException("Invalid workspace namespace segment");
                }
                anchored = anchored.resolve(seg);
            }
            anchored = anchored.normalize();
            if (!anchored.startsWith(cwd)) {
                throw new SecurityException("Workspace namespace escapes root");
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
                resolvePath(runtimeContext, path != null ? path : ".");
                return super.grep(runtimeContext, pattern, path, glob);
            } catch (SecurityException e) {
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
