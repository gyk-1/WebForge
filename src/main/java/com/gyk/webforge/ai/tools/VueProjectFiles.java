package com.gyk.webforge.ai.tools;

import com.gyk.webforge.constant.AppConstant;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Vue 项目文件访问：所有读写限定在构造时确定的项目根目录之内。
 */
@Slf4j
public class VueProjectFiles {

    /**
     * 单文件内容上限（字符）
     */
    private static final int MAX_CONTENT_CHARS = 512 * 1024;

    /**
     * 允许写入的扩展名
     */
    private static final Set<String> ALLOWED_SUFFIX = Set.of("vue", "js", "ts", "css", "json", "html", "md");

    /**
     * 清单最多列出的文件数
     */
    private static final int MAX_MANIFEST_FILES = 60;

    /**
     * 单次读取返回的字符上限：读全文本身就会重新放大输入，超限必须让模型改用行范围
     */
    private static final int MAX_READ_CHARS = 20000;

    /**
     * 悬空引用最多报告条数
     */
    private static final int MAX_DANGLING_REPORTED = 20;

    /**
     * 参与引用扫描的文件数上限，防止扫盘本身失控
     */
    private static final int MAX_SCANNED_FILES = 200;

    /**
     * 单个参与扫描的文件字符上限
     */
    private static final int MAX_SCANNED_FILE_CHARS = 64 * 1024;

    private static final Pattern DRIVE_LETTER = Pattern.compile("^[A-Za-z]:.*");

    /**
     * 项目内部模块引用：from '...'、import '...'、import('...')、require('...')，
     * 只取以 ./ ../ @/ 开头的相对或别名路径，裸包名（vue、vue-router）不参与校验
     */
    private static final Pattern INTERNAL_IMPORT = Pattern.compile(
            "(?:from|import|require)\\s*\\(?\\s*[\"']((?:\\./|\\.\\./|@/)[^\"']+)[\"']");

    /**
     * 模块解析时补齐的扩展名，顺序与 Vite 默认 resolve.extensions 一致
     */
    private static final List<String> RESOLVE_SUFFIXES = List.of("", ".vue", ".js", ".ts", ".jsx", ".tsx", ".css", ".json");

    /**
     * 只有代码/样式文件参与引用扫描
     */
    private static final Set<String> SCANNABLE_SUFFIX = Set.of("vue", "js", "ts", "jsx", "tsx", "css");

    private final Path projectRoot;

    /** 旧调用继续按应用定位固定项目目录。 */
    public VueProjectFiles(Long appId) {
        this(Paths.get(AppConstant.CODE_OUTPUT_ROOT_DIR, AppConstant.VUE_PROJECT_DIR_PREFIX + appId));
    }

    /** 新任务使用后端准备好的目录，模型仍只能传项目内相对路径。 */
    public VueProjectFiles(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
    }

    /** 返回本次文件入口绑定的根目录。 */
    public Path getProjectRoot() {
        return projectRoot;
    }

    /**
     * 把模型给的相对路径解析为项目内的绝对路径（不校验文件类型，目录也可用）
     * 空路径返回项目根目录
     *
     * @throws IllegalArgumentException 路径非法，消息内容可直接回灌给模型自我纠正
     */
    public Path resolveWithinProject(String relativeFilePath) {
        if (relativeFilePath == null || relativeFilePath.isBlank()) {
            requireNoSymbolicLinks(projectRoot);
            return projectRoot;
        }
        String normalized = relativeFilePath.trim().replace('\\', '/');
        if (normalized.startsWith("/") || DRIVE_LETTER.matcher(normalized).matches()) {
            throw new IllegalArgumentException("禁止绝对路径，只允许项目内相对路径，例如 src/App.vue");
        }
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("禁止 .. 越出项目目录");
            }
        }
        Path target = projectRoot.resolve(normalized).normalize();
        if (!target.startsWith(projectRoot)) {
            throw new IllegalArgumentException("路径解析后越出项目目录");
        }
        requireNoSymbolicLinks(target);
        return target;
    }

    /** 拒绝项目根目录及目标路径经过符号链接，避免相对路径绕到其他任务目录。 */
    private void requireNoSymbolicLinks(Path target) {
        Path current = projectRoot;
        if (Files.isSymbolicLink(current)) {
            throw new IllegalArgumentException("项目目录包含符号链接");
        }
        for (Path part : projectRoot.relativize(target)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("项目路径包含符号链接");
            }
        }
    }

    /**
     * 把模型给的相对路径解析为项目内某个可写类型文件的绝对路径
     *
     * @throws IllegalArgumentException 路径非法，消息内容可直接回灌给模型自我纠正
     */
    public Path resolve(String relativeFilePath) {
        if (relativeFilePath == null || relativeFilePath.isBlank()) {
            throw new IllegalArgumentException("路径为空");
        }
        Path target = resolveWithinProject(relativeFilePath);
        String suffix = suffixOf(target.getFileName().toString());
        if (!ALLOWED_SUFFIX.contains(suffix)) {
            throw new IllegalArgumentException("不支持的文件类型 ." + suffix + "，仅允许 " + String.join("/", ALLOWED_SUFFIX));
        }
        return target;
    }

    /**
     * 写入文件
     *
     * @return 写入结果描述，覆盖已有文件时明确提示
     * @throws IOException              磁盘写入失败
     * @throws IllegalArgumentException 路径或内容非法
     */
    public String write(String relativeFilePath, String content) throws IOException {
        Path target = resolve(relativeFilePath);
        if (content == null) {
            throw new IllegalArgumentException("内容不能为空");
        }
        if (content.length() > MAX_CONTENT_CHARS) {
            throw new IllegalArgumentException("内容过长（" + content.length() + " 字符，上限 "
                    + MAX_CONTENT_CHARS + " 字符），请拆分为更小的文件");
        }
        boolean overwritten = Files.exists(target);
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(target, content.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        String prefix = (overwritten ? "已覆盖已存在文件: " : "文件写入成功: ")
                + relativeFilePath + "（" + content.length() + " 字符）";
        String result = prefix + "\n\n当前项目文件清单：\n" + manifest();
        String dangling = danglingReferences();
        if (!dangling.isEmpty()) {
            result = result + "\n\n" + dangling;
        }
        return result;
    }

    /**
     * 找出"已被某个文件引用、但磁盘上还不存在"的路径。
     * 文件清单只能阻止重复写，却不能阻止遗漏：本轮 main.js 第 4 个落盘并 import './App.vue'，
     * 而 App.vue 从未写出，清单里"没有它"不构成任何提示，构建直到流结束后才报错。
     *
     * @return 缺失清单文本，无缺失时返回空串
     */
    public String danglingReferences() {
        Map<String, String> missingToImporter = new LinkedHashMap<>();
        int scanned = 0;
        for (Path file : listProjectFiles()) {
            if (scanned >= MAX_SCANNED_FILES) {
                break;
            }
            String fileName = file.getFileName().toString();
            if (!isScannable(fileName)) {
                continue;
            }
            scanned++;
            String text;
            try {
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                log.warn("引用扫描跳过无法读取的文件: {}", e.getMessage());
                continue;
            }
            if (text.length() > MAX_SCANNED_FILE_CHARS) {
                text = text.substring(0, MAX_SCANNED_FILE_CHARS);
            }
            String relativeImporter = relativize(file);
            Matcher matcher = INTERNAL_IMPORT.matcher(text);
            while (matcher.find()) {
                String specifier = matcher.group(1);
                Path target = resolveSpecifier(file, specifier);
                if (target == null || existsAsModule(target)) {
                    continue;
                }
                missingToImporter.putIfAbsent(relativize(target), relativeImporter);
            }
        }
        if (missingToImporter.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        builder.append("被引用但项目里还不存在的文件（必须补写，否则构建一定失败）：\n");
        int reported = 0;
        for (Map.Entry<String, String> entry : missingToImporter.entrySet()) {
            if (reported >= MAX_DANGLING_REPORTED) {
                builder.append("- …还有 ").append(missingToImporter.size() - reported).append(" 条未列出\n");
                break;
            }
            builder.append("- ").append(entry.getKey())
                    .append("（被 ").append(entry.getValue()).append(" 引用）\n");
            reported++;
        }
        return builder.toString().trim();
    }

    /**
     * 读取文件内容
     *
     * @param offset 起始行（从 1 开始，可为 null）
     * @param limit  读取行数（可为 null）
     */
    public String read(String relativeFilePath, Integer offset, Integer limit) throws IOException {
        Path target = resolve(relativeFilePath);
        if (!Files.exists(target)) {
            throw new IllegalArgumentException("文件不存在: " + relativeFilePath + "，请先查看项目文件清单确认路径");
        }
        String text = Files.readString(target, StandardCharsets.UTF_8);
        if (offset == null && limit == null) {
            return truncateWithNote(text, relativeFilePath);
        }
        List<String> lines = text.lines().toList();
        int from = Math.max(1, offset == null ? 1 : offset);
        int to = limit == null || limit <= 0 ? lines.size() : Math.min(lines.size(), from + limit - 1);
        if (from > lines.size()) {
            return "（文件共 " + lines.size() + " 行，offset 超出范围）";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = from; i <= to; i++) {
            builder.append(i).append(": ").append(lines.get(i - 1)).append('\n');
        }
        return truncateWithNote(builder.toString(), relativeFilePath);
    }

    /**
     * 读取结果超长时截断，并告诉模型怎么继续取
     */
    private String truncateWithNote(String text, String relativeFilePath) {
        if (text.length() <= MAX_READ_CHARS) {
            return text;
        }
        return text.substring(0, MAX_READ_CHARS) + "\n（已截断，本次返回 " + text.length()
                + " 字符，请改用 offset/limit 分段读取 " + relativeFilePath + "）";
    }

    /**
     * 扫描磁盘生成项目文件清单，这是文件是否存在的唯一真相源
     */
    public String manifest() {
        List<Path> files = listProjectFiles();
        if (files.isEmpty()) {
            return "（项目目录为空）";
        }
        StringBuilder builder = new StringBuilder();
        int shown = Math.min(files.size(), MAX_MANIFEST_FILES);
        for (int i = 0; i < shown; i++) {
            builder.append("- ").append(relativize(files.get(i))).append('\n');
        }
        builder.append("合计 ").append(files.size()).append(" 个文件");
        if (files.size() > shown) {
            builder.append("（仅列出前 ").append(shown).append(" 个）");
        }
        return builder.toString();
    }

    /**
     * 项目内参与清单/引用扫描的文件，按路径排序
     */
    private List<Path> listProjectFiles() {
        if (!Files.exists(projectRoot)) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(projectRoot)) {
            stream.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !path.getFileName().toString().equals("package-lock.json"))
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return !name.equals("node_modules") && !name.startsWith(".");
                    })
                    .filter(path -> !path.toString().replace('\\', '/').contains("/node_modules/"))
                    .filter(path -> !path.toString().replace('\\', '/').contains("/dist/"))
                    .forEach(files::add);
        } catch (IOException e) {
            log.error("扫描项目目录失败: {}", e.getMessage());
            return List.of();
        }
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    /** 将项目内路径转换为模型可理解的相对路径。 */
    private String relativize(Path file) {
        return projectRoot.relativize(file).toString().replace('\\', '/');
    }

    /** 仅代码和样式文件参与模块引用扫描。 */
    private boolean isScannable(String fileName) {
        return SCANNABLE_SUFFIX.contains(suffixOf(fileName));
    }

    /**
     * 把 import 说明符解析为项目内绝对路径；解析不出或越出项目时返回 null（不参与校验）
     */
    private Path resolveSpecifier(Path importer, String specifier) {
        String cleaned = specifier.trim().replace('\\', '/');
        Path base = cleaned.startsWith("@/")
                ? projectRoot.resolve("src").resolve(cleaned.substring(2))
                : importer.getParent().resolve(cleaned);
        Path normalized = base.normalize();
        return normalized.startsWith(projectRoot) ? normalized : null;
    }

    /**
     * 按 Vite 的解析规则判断一个引用目标是否存在：补扩展名，或当作目录找 index
     */
    private boolean existsAsModule(Path base) {
        String baseName = base.getFileName().toString();
        Path parent = base.getParent();
        if (parent == null) {
            return false;
        }
        for (String suffix : RESOLVE_SUFFIXES) {
            if (Files.isRegularFile(parent.resolve(baseName + suffix))) {
                return true;
            }
        }
        if (Files.isDirectory(base)) {
            for (String suffix : RESOLVE_SUFFIXES) {
                if (suffix.isEmpty()) {
                    continue;
                }
                if (Files.isRegularFile(base.resolve("index" + suffix))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 返回已有调用方使用的根目录访问形式。 */
    public Path projectRoot() {
        return projectRoot;
    }

    /** 提取不区分大小写的文件后缀。 */
    private String suffixOf(String fileName) {
        int index = fileName.lastIndexOf('.');
        return index < 0 ? "" : fileName.substring(index + 1).toLowerCase(Locale.ROOT);
    }
}
