package com.gyk.webforge.controller;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.service.UserService;
import com.gyk.webforge.service.VueBuildWorkspaceService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** 按任务版本提供已发布产物，每次文件请求都核验当前登录用户的应用归属。 */
@RestController
@RequestMapping("/vue-tasks")
@Slf4j
public class VueTaskPreviewController {

    private final UserService userService;
    private final VueBuildWorkspaceService workspaceService;

    /** 使用项目现有登录服务，文件定位与归属校验交给构建文件服务。 */
    public VueTaskPreviewController(UserService userService, VueBuildWorkspaceService workspaceService) {
        this.userService = userService;
        this.workspaceService = workspaceService;
    }

    /** 根地址补齐斜杠并返回 index.html，其他相对路径按正确 MIME 返回普通静态文件。 */
    @GetMapping({"/{taskId}/preview", "/{taskId}/preview/{*resourcePath}"})
    public ResponseEntity<Resource> preview(@PathVariable long taskId,
                                             @PathVariable(required = false) String resourcePath,
                                             HttpServletRequest request) {
        User user = userService.getLoginUser(request);
        String path = resourcePath == null ? "" : resourcePath;
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        Path file = workspaceService.resolvePreviewFile(taskId, user.getId(), path);
        if (path.isEmpty() && !request.getRequestURI().endsWith("/")) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, request.getRequestURI() + "/")
                    .cacheControl(CacheControl.noStore()).build();
        }
        MediaType type = MediaTypeFactory.getMediaType(file.getFileName().toString()).orElse(MediaType.APPLICATION_OCTET_STREAM);
        if (type.getType().equals("text") || type.getSubtype().contains("javascript") || type.getSubtype().equals("json")) {
            type = new MediaType(type, StandardCharsets.UTF_8);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(type)
                .header("X-Content-Type-Options", "nosniff").body(new FileSystemResource(file));
    }

    /** 静态资源错误返回真实 HTTP 状态，避免返回 200 JSON 被浏览器当作 HTML 或脚本执行。 */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Void> handlePreviewError(BusinessException error) {
        HttpStatus status = HttpStatus.NOT_FOUND;
        if (error.getCode() == ErrorCode.NOT_LOGIN_ERROR.getCode()) {
            status = HttpStatus.UNAUTHORIZED;
        } else if (error.getCode() == ErrorCode.NO_AUTH_ERROR.getCode()) {
            status = HttpStatus.FORBIDDEN;
        } else if (error.getCode() == ErrorCode.PARAMS_ERROR.getCode()) {
            status = HttpStatus.BAD_REQUEST;
        } else if (error.getCode() == ErrorCode.ARTIFACT_STORE_UNAVAILABLE.getCode()) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    /** 数据库或资源读取异常返回 500，覆盖全局接口处理器默认的 200 JSON 响应。 */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Void> handleUnexpectedPreviewError(RuntimeException error) {
        if (error instanceof MethodArgumentTypeMismatchException) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        log.error("读取 Vue 任务预览失败", error);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).cacheControl(CacheControl.noStore()).build();
    }
}
