package com.gyk.webforge.controller;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.GlobalExceptionHandler;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.service.UserService;
import com.gyk.webforge.service.VueBuildWorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证实际 Spring MVC 路由匹配、认证错误状态与 HTML、JS、CSS 响应。 */
class VueTaskPreviewControllerTest {

    @TempDir
    Path root;
    private UserService users;
    private VueBuildWorkspaceService workspace;
    private MockMvc mvc;

    /** 文件使用真实临时产物，业务归属由服务层测试覆盖，这里仅替换服务定位。 */
    @BeforeEach
    void setUp() throws Exception {
        users = mock(UserService.class);
        workspace = mock(VueBuildWorkspaceService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(7L).build());
        Files.createDirectories(root.resolve("assets"));
        Files.writeString(root.resolve("index.html"), "<html>中文预览</html>");
        Files.writeString(root.resolve("assets/main.js"), "console.log('ready')");
        Files.writeString(root.resolve("assets/main.css"), "body{color:blue}");
        when(workspace.resolvePreviewFile(eq(13L), eq(7L), anyString())).thenAnswer(invocation -> {
            String path = invocation.getArgument(2);
            return root.resolve(path.isEmpty() ? "index.html" : path);
        });
        mvc = MockMvcBuilders.standaloneSetup(new VueTaskPreviewController(users, workspace))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    /** 缺少结尾斜杠时重定向，带 API 上下文的相对资源地址保持正确。 */
    @Test
    void rootRedirectKeepsContextPathAndDirectorySlash() throws Exception {
        mvc.perform(get("/api/vue-tasks/13/preview").contextPath("/api"))
                .andExpect(status().isFound()).andExpect(header().string("Location", "/api/vue-tasks/13/preview/"));
    }

    /** 根页面和嵌套静态资源按正确类型返回，不把 JSON 错误当成成功资源。 */
    @Test
    void servesHtmlJavaScriptAndCssWithCorrectTypes() throws Exception {
        mvc.perform(get("/vue-tasks/13/preview/"))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string("<html>中文预览</html>"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        mvc.perform(get("/vue-tasks/13/preview/assets/main.js"))
                .andExpect(status().isOk()).andExpect(content().string("console.log('ready')"));
        mvc.perform(get("/vue-tasks/13/preview/assets/main.css"))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("text/css"));
        verify(workspace).resolvePreviewFile(13, 7, "assets/main.js");
    }

    /** 未登录返回 401，而且在认证通过之前不访问文件。 */
    @Test
    void unauthenticatedRequestReturns401() throws Exception {
        when(users.getLoginUser(any())).thenThrow(new BusinessException(ErrorCode.NOT_LOGIN_ERROR));
        mvc.perform(get("/vue-tasks/13/preview/"))
                .andExpect(status().isUnauthorized()).andExpect(content().string(""));
        verifyNoInteractions(workspace);
    }

    /** 无权限和未发布资源返回对应的 HTTP 状态，响应不会成为可执行脚本。 */
    @Test
    void permissionAndMissingResourceErrorsHaveHttpStatus() throws Exception {
        when(workspace.resolvePreviewFile(13, 7, "" )).thenThrow(new BusinessException(ErrorCode.NO_AUTH_ERROR));
        mvc.perform(get("/vue-tasks/13/preview/" )).andExpect(status().isForbidden());
        when(workspace.resolvePreviewFile(13, 7, "missing.js")).thenThrow(new BusinessException(ErrorCode.NOT_FOUND_ERROR));
        var result = mvc.perform(get("/vue-tasks/13/preview/missing.js"))
                .andExpect(status().isNotFound()).andReturn();
        assertEquals(0, result.getResponse().getContentAsByteArray().length);
    }

    @Test
    void unavailableArtifactStoreReturns503() throws Exception {
        when(workspace.resolvePreviewFile(13, 7, "")).thenThrow(new BusinessException(ErrorCode.ARTIFACT_STORE_UNAVAILABLE));
        mvc.perform(get("/vue-tasks/13/preview/"))
                .andExpect(status().isServiceUnavailable()).andExpect(content().string(""));
    }

    /** 全局接口异常处理器存在时，资源数据库故障仍返回 500。 */
    @Test
    void unexpectedResourceFailureReturns500InsteadOfJsonSuccess() throws Exception {
        when(workspace.resolvePreviewFile(13, 7, ""))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("模拟数据库故障"));
        mvc.perform(get("/vue-tasks/13/preview/"))
                .andExpect(status().isInternalServerError()).andExpect(content().string(""));
    }

    /** 非数字任务 ID 返回 400，不执行登录或文件查询，也不会误报服务器故障。 */
    @Test
    void malformedTaskIdReturns400() throws Exception {
        mvc.perform(get("/vue-tasks/not-a-number/preview/"))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));
        verifyNoInteractions(users, workspace);
    }
}
