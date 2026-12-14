package com.gyk.webforge.service.impl;

import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/** File operations constrained to one workspace or artifact mount. */
@Slf4j
final class VueVersionFiles {
    private static final Set<String> SOURCE_EXCLUSIONS = Set.of("node_modules", "dist", ".git");
    final Path root;

    VueVersionFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    void check(Path path) throws IOException {
        ThrowUtils.throwIf(!path.startsWith(root) || !path.equals(path.normalize()), ErrorCode.OPERATION_ERROR, "路径超出存储范围");
        Path current = root;
        ThrowUtils.throwIf(Files.isSymbolicLink(root), ErrorCode.OPERATION_ERROR, "存储根目录是符号链接");
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            ThrowUtils.throwIf(Files.isSymbolicLink(current), ErrorCode.OPERATION_ERROR, "存储路径包含符号链接");
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                ThrowUtils.throwIf(!current.toRealPath().startsWith(root.toRealPath()), ErrorCode.OPERATION_ERROR, "路径超出存储范围");
            }
        }
    }

    void directory(Path path) throws IOException {
        check(path);
        ThrowUtils.throwIf(!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS), ErrorCode.OPERATION_ERROR, "存储目录不存在");
    }

    void createParents(Path path) throws IOException {
        directory(root);
        check(path);
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            Files.createDirectories(current);
            directory(current);
        }
    }

    private static boolean excluded(Path path, boolean source) {
        return source && SOURCE_EXCLUSIONS.contains(path.getFileName().toString().toLowerCase(Locale.ROOT));
    }

    Path previewFile(Path published, String relativePath) throws IOException {
        String name = relativePath == null || relativePath.isEmpty() ? "index.html" : relativePath.replace('\\', '/');
        ThrowUtils.throwIf(name.startsWith("/") || name.contains(":") || java.util.Arrays.asList(name.split("/", -1)).contains(".."),
                ErrorCode.NOT_FOUND_ERROR, "预览路径无效");
        Path file = published.resolve(name).normalize();
        check(file);
        ThrowUtils.throwIf(!file.startsWith(published) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
                ErrorCode.NOT_FOUND_ERROR, "预览文件不存在");
        return file;
    }

    /** Directory membership and file contents use the same traversal rules for copying and hashing. */
    private void walk(Path from, boolean source, SimpleFileVisitor<Path> visitor) throws IOException {
        directory(from);
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(from) && excluded(dir, source)) return FileVisitResult.SKIP_SUBTREE;
                directory(dir);
                return visitor.preVisitDirectory(dir, attrs);
            }
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (excluded(file, source)) return FileVisitResult.CONTINUE;
                ThrowUtils.throwIf(!attrs.isRegularFile(), ErrorCode.OPERATION_ERROR, "版本包含链接或特殊文件");
                return visitor.visitFile(file, attrs);
            }
        });
    }

    void copy(Path from, Path target, boolean source) throws IOException {
        directory(from);
        ThrowUtils.throwIf(target.toRealPath().startsWith(from.toRealPath()), ErrorCode.OPERATION_ERROR, "源目录包含目标目录");
        walk(from, source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(target.resolve(from.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path copied = target.resolve(from.relativize(file));
                Files.copy(file, copied, LinkOption.NOFOLLOW_LINKS);
                ThrowUtils.throwIf(!Files.isRegularFile(copied, LinkOption.NOFOLLOW_LINKS), ErrorCode.OPERATION_ERROR, "复制文件类型异常");
                return FileVisitResult.CONTINUE;
            }
        });
    }

    String hash(Path from, boolean source) throws IOException {
        var files = new ArrayList<Path>();
        walk(from, source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        files.sort(Comparator.comparing(file -> relativeName(from, file)));
        MessageDigest tree = digest();
        for (Path file : files) {
            check(file);
            MessageDigest content = digest();
            try (var input = new DigestInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), content)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            byte[] path = relativeName(from, file).getBytes(StandardCharsets.UTF_8);
            tree.update(ByteBuffer.allocate(Integer.BYTES).putInt(path.length).array());
            tree.update(path);
            tree.update(content.digest());
        }
        return HexFormat.of().formatHex(tree.digest());
    }

    private static String relativeName(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static void discardStaging(Path staging) {
        if (staging == null || !Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            Files.walkFileTree(staging, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                    if (error != null) throw error;
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException error) {
            log.warn("清理 Vue 临时目录失败：{}", staging, error);
        }
    }
}
