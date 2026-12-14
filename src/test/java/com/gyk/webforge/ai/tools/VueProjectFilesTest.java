package com.gyk.webforge.ai.tools;

import com.gyk.webforge.constant.AppConstant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 工具路径校验与清单/读取行为的离线单测（不触发任何大模型调用）
 */
class VueProjectFilesTest {

    /**
     * 每次运行独立的临时项目，避免碰触业务目录
     */
    @org.junit.jupiter.api.io.TempDir
    private static Path temporaryProject;

    private static VueProjectFiles projectFiles;

    @BeforeAll
    static void init() {
        projectFiles = new VueProjectFiles(temporaryProject);
    }

    @AfterAll
    static void clean() throws IOException {
        Path root = projectFiles.getProjectRoot();
        if (Files.exists(root)) {
            try (var stream = Files.walk(root)) {
                for (Path path : stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    @Test
    void rejectPathTraversalAndAbsolutePath() {
        // 评审文档 §5.3 的 6 类必测用例
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("../../etc/passwd"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("..\\..\\x.vue"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("/absolute/path.vue"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("C:/Windows/system.vue"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("src/../../../tmp/a.vue"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve(""));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve(null));
    }

    @Test
    void rejectNotAllowedSuffix() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("scripts/build.sh"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve("bin/tool.exe"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.resolve(".env"));
    }

    @Test
    void resolvedPathStaysInsideProjectRoot() throws IOException {
        Path target = projectFiles.resolve("src/pages/Home.vue");
        Assertions.assertTrue(target.startsWith(projectFiles.getProjectRoot()));
        Assertions.assertEquals(temporaryProject.resolve("src/pages/Home.vue")
                .toAbsolutePath().normalize(), target);
    }

    @Test
    void writeReturnsCharCountAndManifest() throws IOException {
        String content = "<template>\n  <div>首页</div>\n</template>\n";
        String result = projectFiles.write("src/pages/WriteTest.vue", content);
        Assertions.assertTrue(result.contains("文件写入成功: src/pages/WriteTest.vue（" + content.length() + " 字符）"));
        Assertions.assertTrue(result.contains("当前项目文件清单"));
        Assertions.assertTrue(result.contains("- src/pages/WriteTest.vue"));
        // 清单只允许相对路径，绝不能把服务器绝对路径回灌给模型
        Assertions.assertFalse(result.contains(AppConstant.CODE_OUTPUT_ROOT_DIR));
        // 显式 UTF-8 落盘，中文不能在 Windows 默认编码下变成乱码
        String onDisk = Files.readString(projectFiles.resolve("src/pages/WriteTest.vue"), StandardCharsets.UTF_8);
        Assertions.assertEquals(content, onDisk);
    }

    @Test
    void overwriteIsNotSilent() throws IOException {
        projectFiles.write("src/pages/Dup.vue", "<template>a</template>");
        String second = projectFiles.write("src/pages/Dup.vue", "<template>b</template>");
        Assertions.assertTrue(second.contains("已覆盖已存在文件: src/pages/Dup.vue"));
    }

    @Test
    void rejectOversizedContent() {
        String huge = "x".repeat(512 * 1024 + 1);
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.write("src/Huge.vue", huge));
    }

    @Test
    void readSupportsLineRangeAndRejectsMissingFile() throws IOException {
        StringBuilder builder = new StringBuilder();
        for (int i = 1; i <= 50; i++) {
            builder.append("line-").append(i).append('\n');
        }
        projectFiles.write("src/Long.vue", builder.toString());
        String part = projectFiles.read("src/Long.vue", 10, 5);
        Assertions.assertTrue(part.contains("10: line-10"));
        Assertions.assertTrue(part.contains("14: line-14"));
        Assertions.assertFalse(part.contains("15: line-15"));
        Assertions.assertEquals(50, projectFiles.read("src/Long.vue", null, null).lines().count());
        Assertions.assertThrows(IllegalArgumentException.class, () -> projectFiles.read("src/NotExists.vue", null, null));
    }

    @Test
    void danglingImportIsReportedUntilWritten() throws IOException {
        String first = projectFiles.write("src/dg/main.js",
                "import { createApp } from 'vue'\nimport App from './App.vue'\ncreateApp(App).mount('#app')\n");
        Assertions.assertTrue(first.contains("被引用但项目里还不存在的文件"));
        Assertions.assertTrue(first.contains("- src/dg/App.vue（被 src/dg/main.js 引用）"));
        // 裸包名不参与校验
        Assertions.assertFalse(first.contains("- vue（"));
        // 补写后不再报缺失（只判缺失条目，文件名本身还会出现在清单里）
        projectFiles.write("src/dg/App.vue", "<template><div>根组件</div></template>\n");
        String third = projectFiles.write("src/dg/other.js", "import App from './App.vue'\n");
        Assertions.assertFalse(third.contains("- src/dg/App.vue（被"));
    }

    @Test
    void aliasAndDynamicAndExtensionlessImportsResolve() throws IOException {
        projectFiles.write("src/al/pages/Home.vue", "<template>home</template>\n");
        projectFiles.write("src/al/router/index.js", "export default {}\n");
        String result = projectFiles.write("src/al/router/routes.js",
                "import Home from '@/al/pages/Home.vue'\n"
                        + "const lazy = () => import('@/al/pages/Lazy.vue')\n"
                        + "import './router'\n");
        // @ 别名指向 src，扩展名省略时按目录 index 解析，这两类都不该被判为缺失
        Assertions.assertFalse(result.contains("- src/al/pages/Home.vue（被"));
        Assertions.assertFalse(result.contains("- src/al/router（被"));
        Assertions.assertFalse(result.contains("- src/al/router/index.js（被"));
        // 动态 import 同样纳入扫描
        Assertions.assertTrue(result.contains("- src/al/pages/Lazy.vue（被 src/al/router/routes.js 引用）"));
    }

    @Test
    void cssImportIsChecked() throws IOException {
        String result = projectFiles.write("src/cs/main.css", "@import './theme.css';\nimport './vars.css';\n");
        Assertions.assertTrue(result.contains("- src/cs/vars.css（被"));
    }
}
