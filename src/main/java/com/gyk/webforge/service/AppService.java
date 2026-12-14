package com.gyk.webforge.service;

import com.gyk.webforge.model.dto.app.AppAddRequest;
import com.gyk.webforge.model.dto.app.AppQueryRequest;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.vo.app.AppBuildStatusVO;
import com.gyk.webforge.model.vo.app.AppVO;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.service.IService;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 应用 服务层。
 *
 * @author GongY
 */
public interface AppService extends IService<App> {

    /**
     * 通过对话生成应用代码
     *
     * @param appId 应用 ID
     * @param message 提示词
     * @param loginUser 登录用户
     * @return
     */
    Flux<String> chatToGenCode(Long appId, String message, User loginUser);

    /**
     * 创建应用
     *
     * @param appAddRequest
     * @param loginUser
     * @return
     */

    Long createApp(AppAddRequest appAddRequest, User loginUser);

    /**
     * 应用部署
     *
     * @param appId 应用 ID
     * @param loginUser 登录用户
     * @return 可访问的部署地址
     */
    String deployApp(Long appId, User loginUser);

    /**
     * 生成应用截图（异步）
     *
     * @param appId 应用 ID
     * @param appUrl 应用地址
     */
    void generateAppScreenshotAsync(Long appId, String appUrl);

    /**
     * 查询应用产物的构建状态（Vue 工程需要 npm 构建，产物不是写完就就绪）
     *
     * @param appId 应用 ID
     * @param loginUser 登录用户
     * @return 构建状态
     */
    AppBuildStatusVO getBuildStatus(Long appId, User loginUser);

    /**
     * 重新构建应用产物，构建失败后给用户的重试入口
     *
     * @param appId 应用 ID
     * @param loginUser 登录用户
     * @return 触发后的构建状态
     */
    AppBuildStatusVO rebuildApp(Long appId, User loginUser);

    /**
     * 获取应用封装类
     *
     * @param app
     * @return
     */
    AppVO getAppVO(App app);

    /**
     * 获取应用封装类列表
     *
     * @param appList
     * @return
     */
    List<AppVO> getAppVOList(List<App> appList);

    /**
     * 构造应用查询条件
     *
     * @param appQueryRequest
     * @return
     */
    QueryWrapper getQueryWrapper(AppQueryRequest appQueryRequest);

}
