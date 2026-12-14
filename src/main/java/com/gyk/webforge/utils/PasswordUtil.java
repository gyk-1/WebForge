package com.gyk.webforge.utils;

import org.mindrot.jbcrypt.BCrypt;

/**
 * 密码哈希工具，基于jBCrypt，无Spring依赖
 */
public class PasswordUtil {

    /**
     * 密码加密（注册时调用）
     * @param rawPassword 原始明文密码
     * @return 加密后的哈希字符串，存入数据库
     */
    public static String encrypt(String rawPassword) {
        // gensalt() 默认cost=10；数字越大，计算越慢，安全性越高
        String salt = BCrypt.gensalt(10);
        return BCrypt.hashpw(rawPassword, salt);
    }

    /**
     * 密码校验（登录时调用）
     * @param rawPassword 用户输入的明文密码
     * @param dbHashPassword 从数据库取出的哈希密码
     * @return true匹配 / false不匹配
     */
    public static boolean matches(String rawPassword, String dbHashPassword) {
        // 注意：dbHashPassword 不能为null，否则会抛异常，这里简单判空
        if (dbHashPassword == null || dbHashPassword.isBlank()) {
            return false;
        }
        return BCrypt.checkpw(rawPassword, dbHashPassword);
    }
}
