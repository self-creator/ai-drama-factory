package com.drama.server.security;

import com.drama.server.model.entity.AppUser;

/**
 * 当前请求的登录主体。
 *
 * <p>用 ThreadLocal 而不是 Spring Security 的完整栈是有意的：本项目的权限模型很简单
 * （四角色 + 归属校验），引入 Spring Security 只会让"谁能不能删这个资产"这类判断
 * 散落在注解与配置里，反而更难审。
 */
public final class CurrentUser {

    private CurrentUser() {
    }

    private static final ThreadLocal<AppUser> HOLDER = new ThreadLocal<>();

    public static void set(AppUser user) {
        HOLDER.set(user);
    }

    public static AppUser get() {
        return HOLDER.get();
    }

    public static void clear() {
        HOLDER.remove();
    }

    /** 未登录时抛 401（由全局异常处理器翻译）。 */
    public static AppUser require() {
        AppUser u = HOLDER.get();
        if (u == null) {
            throw new UnauthorizedException("未登录或登录已过期");
        }
        return u;
    }

    public static String requireId() {
        return require().getId();
    }

    public static boolean isAdmin() {
        AppUser u = HOLDER.get();
        return u != null && u.getRole() == AppUser.Role.ADMIN;
    }

    /** 未登录异常。 */
    public static class UnauthorizedException extends RuntimeException {
        public UnauthorizedException(String message) {
            super(message);
        }
    }

    /** 越权异常（403）。 */
    public static class ForbiddenException extends RuntimeException {
        public ForbiddenException(String message) {
            super(message);
        }
    }
}
