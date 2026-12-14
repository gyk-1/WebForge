package com.gyk.webforge.controller;

import com.gyk.webforge.constant.AppConstant;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 静态资源访问
 */
@RestController
@RequestMapping("/static")
public class StaticResourceController {

    // 应用生成根目录（用于浏览）
    private static final String PREVIEW_ROOT_DIR = AppConstant.CODE_OUTPUT_ROOT_DIR;

    /**
     * 提供静态资源访问，支持目录重定向
     * 访问格式：http://localhost:8123/api/static/{deployKey}[/{fileName}]
     */
    @GetMapping("/{deployKey}/**")
    public ResponseEntity<Resource> serveStaticResource(
            @PathVariable String deployKey,
            HttpServletRequest request) {
        try {
            // 获取资源路径
            String resourcePath = (String) request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
            resourcePath = resourcePath.substring(("/static/" + deployKey).length());
            // 如果是目录访问（不带斜杠），重定向到带斜杠的URL
            if (resourcePath.isEmpty()) {
                HttpHeaders headers = new HttpHeaders();
                headers.add("Location", request.getRequestURI() + "/");
                return new ResponseEntity<>(headers, HttpStatus.MOVED_PERMANENTLY);
            }
            if (resourcePath.startsWith("/")) {
                resourcePath = resourcePath.substring(1);
            }
            // 解析并锁死在预览根目录内：这段拼接原本没有任何越界检查
            Path root = Paths.get(PREVIEW_ROOT_DIR).toAbsolutePath().normalize();
            Path target = root.resolve(deployKey + "/" + resourcePath).normalize();
            if (!target.startsWith(root)) {
                return ResponseEntity.notFound().build();
            }
            // 目录只在其下存在 index.html 时可访问，否则 404：
            // 把目录本身当资源写进 ResponseEntity 写不出去，原本一律抛成 500（复盘 02 §3.4）
            Path file = target;
            if (Files.isDirectory(target)) {
                // Vue 工程根目录下放的是 Vite 源码版 index.html（引用 /src/main.js），
                // 静态目录下该路径 404 ⇒ 手敲根地址必定白屏；有产物时先把根地址引到 dist/
                if (resourcePath.isEmpty() && Files.isRegularFile(target.resolve("dist/index.html"))) {
                    HttpHeaders redirectHeaders = new HttpHeaders();
                    redirectHeaders.add("Location", request.getRequestURI() + "dist/");
                    return new ResponseEntity<>(redirectHeaders, HttpStatus.FOUND);
                }
                Path indexHtml = target.resolve("index.html");
                if (!Files.isRegularFile(indexHtml)) {
                    return ResponseEntity.notFound().build();
                }
                file = indexHtml;
            } else if (!Files.isRegularFile(target)) {
                return ResponseEntity.notFound().build();
            }
            String filePath = file.toString();
            Resource resource = new FileSystemResource(file.toFile());
            if (!resource.exists()) {
                return ResponseEntity.notFound().build();
            }
            return ResponseEntity.ok()
                    .header("Content-Type", getContentTypeWithCharset(filePath))
                    .body(resource);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    /**
     * 根据文件扩展名返回带字符编码的 Content-Type
     */
    private String getContentTypeWithCharset(String filePath) {
        if (filePath.endsWith(".html")) return "text/html; charset=UTF-8";
        if (filePath.endsWith(".css")) return "text/css; charset=UTF-8";
        if (filePath.endsWith(".js")) return "application/javascript; charset=UTF-8";
        if (filePath.endsWith(".png")) return "image/png";
        if (filePath.endsWith(".jpg")) return "image/jpeg";
        return "application/octet-stream";
    }
}