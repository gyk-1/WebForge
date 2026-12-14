package com.gyk.webforge.service;

/**
 * 截图服务
 */
public interface ScreenshotService {

    /**
     * 生成并上传截图
     * @param webUrl 网站地址
     * @return 截图文件名
     */
    String generateAndUploadScreenshot(String webUrl);
}
