package com.gyk.webforge.service.impl;

import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Immutable versions on a provisioned shared filesystem. Database references contain no host paths. */
@Component
public final class VueSharedArtifacts {
    private static final String PREFIX = "shared-v1/";
    private static final Pattern REFERENCE = Pattern.compile(
            "shared-v1/([1-9][0-9]*)/([1-9][0-9]*)/(source|dist)-([1-9][0-9]*)/([0-9a-f]{64})");
    private final VueVersionFiles files;

    public VueSharedArtifacts(@Value("${web-forge.vue-task.artifact-root:}") String root) {
        files = root.isBlank() ? null : new VueVersionFiles(Path.of(root));
    }

    boolean enabled() { return files != null; }

    static boolean isShared(String reference) { return reference.startsWith(PREFIX); }

    private void requireMount() {
        ThrowUtils.throwIf(!enabled() || !Files.isDirectory(files.root, LinkOption.NOFOLLOW_LINKS),
                ErrorCode.ARTIFACT_STORE_UNAVAILABLE, "共享制品目录未配置或不可用");
    }

    String publishSource(long app, long task, long attempt, VueVersionFiles local, Path project,
                         String expectedHash, Runnable checkClaim) throws IOException {
        return publish(app, task, "source-" + attempt, local, project, expectedHash, checkClaim);
    }

    String publishDist(long app, long task, long attempt, VueVersionFiles local, Path dist,
                       Runnable checkClaim) throws IOException {
        return publish(app, task, "dist-" + attempt, local, dist, null, checkClaim);
    }

    private String publish(long app, long task, String version, VueVersionFiles local, Path from,
                           String expectedSourceHash, Runnable checkClaim) throws IOException {
        requireMount();
        local.directory(from);
        ThrowUtils.throwIf(files.root.toRealPath().startsWith(from.toRealPath()), ErrorCode.OPERATION_ERROR,
                "共享制品目录不能位于待发布目录内");
        boolean source = expectedSourceHash != null;
        String prefix = PREFIX + app + "/" + task + "/" + version + "/";
        Path parent = files.root.resolve(prefix);
        files.createParents(parent);
        Path staging = Files.createTempDirectory(parent, ".incoming-");
        try {
            local.copy(from, staging, source);
            String hash = files.hash(staging, source);
            if (source) {
                ThrowUtils.throwIf(!hash.equals(expectedSourceHash), ErrorCode.OPERATION_ERROR, "发布时源码摘要发生变化");
            } else {
                ThrowUtils.throwIf(!Files.isRegularFile(staging.resolve("index.html"), LinkOption.NOFOLLOW_LINKS),
                        ErrorCode.OPERATION_ERROR, "发布产物缺少 index.html");
            }
            checkClaim.run();
            Path destination = parent.resolve(hash);
            files.check(destination);
            if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
                    return prefix + hash;
                } catch (IOException raceOrFailure) {
                    if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw raceOrFailure;
                }
            }
            // A retry or another writer may already have published exactly these bytes.
            ThrowUtils.throwIf(!hash.equals(files.hash(destination, source)), ErrorCode.OPERATION_ERROR,
                    "已保存的制品与版本摘要不一致");
            return prefix + hash;
        } finally {
            VueVersionFiles.discardStaging(staging);
        }
    }

    void restoreSource(String ref, long app, long task, VueVersionFiles local, Path target) throws IOException {
        String hash = validate(ref, app, task, "source", null);
        requireMount();
        files.copy(files.root.resolve(ref), target, true);
        ThrowUtils.throwIf(!hash.equals(local.hash(target, true)), ErrorCode.OPERATION_ERROR, "恢复后的源码与版本摘要不一致");
    }

    Path previewFile(String ref, long app, long task, long attempt, String relativePath) throws IOException {
        validate(ref, app, task, "dist", attempt);
        requireMount();
        return files.previewFile(files.root.resolve(ref), relativePath);
    }

    private static String validate(String ref, long app, long task, String kind, Long attempt) {
        var match = matchVersion(ref, app, task, kind, attempt);
        ThrowUtils.throwIf(match == null, ErrorCode.OPERATION_ERROR, "制品引用不属于预期应用、任务或版本");
        return match.group(5);
    }

    static boolean isSourceFor(String ref, long app, long task) {
        return matchVersion(ref, app, task, "source", null) != null;
    }

    private static Matcher matchVersion(String ref, long app, long task, String kind, Long attempt) {
        if (ref == null) return null;
        var match = REFERENCE.matcher(ref);
        if (!match.matches() || !match.group(1).equals(Long.toString(app))
                || !match.group(2).equals(Long.toString(task)) || !match.group(3).equals(kind)
                || (attempt != null && !match.group(4).equals(attempt.toString()))) return null;
        return match;
    }
}
