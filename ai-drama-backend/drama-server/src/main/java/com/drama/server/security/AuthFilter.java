package com.drama.server.security;

import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppUserRepository;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 认证过滤器：解析 Bearer 令牌并绑定当前用户。
 *
 * <p>它**不做拦截决策**——只负责"能认出是谁就绑定，认不出就留空"。
 * 具体的放行/拒绝交给各控制器与 {@link CurrentUser#require()}，
 * 因为"这个接口要不要登录"是业务语义，写在 URL 匹配表里最容易和实际行为脱节。
 */
@Component
@Order(1)
public class AuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);

    /** 完全公开的路径前缀。 */
    private static final List<String> PUBLIC = List.of(
            "/api/auth/login",
            "/api/auth/register",
            "/api/plugins",
            // 素材图预览：<img> 标签带不了 Bearer 头；越界防护在 service 层
            // （previewFile 只放行 projectsRoot 白名单目录），此处按前缀放行。
            // 2026-10-11：/file-raw 同源白名单（视频/JSON/MD 预览，前端 <video>/fetch 也带不了 Bearer）。
            "/api/novel-direct/file",
            "/api/novel-direct/file-raw",
            "/error",
            "/actuator"
    );

    private final PasswordService passwordService;
    private final AppUserRepository userRepo;

    public AuthFilter(PasswordService passwordService, AppUserRepository userRepo) {
        this.passwordService = passwordService;
        this.userRepo = userRepo;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            String header = request.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                Claims claims = passwordService.parse(header.substring(7).trim());
                if (claims != null) {
                    // 每次都回库取：这样"禁用/改角色"立即生效，不用等令牌过期
                    userRepo.findById(claims.getSubject()).ifPresent(u -> {
                        if (u.isEnabled()) {
                            CurrentUser.set(u);
                        } else {
                            log.debug("[auth] 用户 {} 已被禁用，忽略其令牌", u.getUsername());
                        }
                    });
                }
            }
            chain.doFilter(request, response);
        } finally {
            // 虚拟线程下若不清理，线程复用会串号
            CurrentUser.clear();
        }
    }

    /** 公开路径不做认证解析，省一次解析开销。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return PUBLIC.stream().anyMatch(path::startsWith);
    }

    /** 判断某路径是否公开（供异常处理器区分 401 与 403 的措辞）。 */
    public static boolean isPublic(String path) {
        return PUBLIC.stream().anyMatch(path::startsWith);
    }

    /** 便捷：RolesAllowed 风格的角色检查。 */
    public static void requireRole(AppUser.Role... roles) {
        AppUser u = CurrentUser.require();
        for (AppUser.Role r : roles) {
            if (u.getRole() == r) {
                return;
            }
        }
        throw new CurrentUser.ForbiddenException(
                "当前角色 " + u.getRole() + " 无权访问该资源（需要：" + List.of(roles) + "）");
    }
}
