package com.drama.server.web;

import com.drama.server.billing.CreditService;
import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.security.PasswordService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 注册 / 登录 / 当前用户。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** 注册赠送的试用积分。 */
    private static final long WELCOME_CREDITS = 100L;

    private final AppUserRepository userRepo;
    private final PasswordService passwordService;
    private final CreditService creditService;

    public AuthController(AppUserRepository userRepo, PasswordService passwordService,
                          CreditService creditService) {
        this.userRepo = userRepo;
        this.passwordService = passwordService;
        this.creditService = creditService;
    }

    /** 注册（默认 EDITOR，赠 100 积分便于试用）。 */
    @PostMapping("/register")
    public Map<String, Object> register(@RequestBody Map<String, Object> body) {
        String username = str(body, "username");
        String password = str(body, "password");
        if (username == null || username.isBlank() || password == null || password.length() < 6) {
            throw new IllegalArgumentException("用户名不能为空，密码至少 6 位");
        }
        if (userRepo.existsByUsername(username)) {
            throw new IllegalArgumentException("用户名已存在: " + username);
        }
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setDisplayName(str(body, "displayName") == null ? username : str(body, "displayName"));
        u.setPasswordHash(passwordService.hash(password));
        u.setRole(AppUser.Role.EDITOR);
        // 先挂 0 再走账本发放：直接 setCredits(100) 会让新用户一进「订阅与计费」
        // 就看到「对账不平」（余额 100 而 Σ入账 0），因为期初积分绕过了流水。
        u.setCredits(0);
        userRepo.save(u);

        long after = creditService.grant(u.getId(), WELCOME_CREDITS, "新用户注册赠送");
        u.setCredits(after);   // grant 在新会话里改的余额，回填给返回值
        return token(u);
    }

    /** 登录。 */
    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, Object> body) {
        String username = str(body, "username");
        String password = str(body, "password");
        AppUser u = userRepo.findByUsername(username == null ? "" : username)
                .orElseThrow(() -> new CurrentUser.UnauthorizedException("用户名或密码错误"));
        if (!passwordService.verify(password == null ? "" : password, u.getPasswordHash())) {
            // 刻意不区分"用户不存在"与"密码错误"：不给出用户枚举的便利
            throw new CurrentUser.UnauthorizedException("用户名或密码错误");
        }
        if (!u.isEnabled()) {
            throw new CurrentUser.ForbiddenException("账号已被禁用，请联系管理员");
        }
        return token(u);
    }

    /**
     * 当前用户。
     *
     * <p>注意：这个接口**未登录必须返回 401 而不是 200**——一键启动脚本正是靠
     * "探测 /api/auth/me 得到非 0 状态码"来判断后端是否已就绪。
     */
    @GetMapping("/me")
    public Map<String, Object> me() {
        AppUser u = CurrentUser.require();
        Map<String, Object> out = profile(u);
        out.put("authenticated", true);
        return out;
    }

    /** 已登录时的资料（个人工作台用）。 */
    @GetMapping("/profile")
    public Map<String, Object> profile() {
        return profile(CurrentUser.require());
    }

    private Map<String, Object> profile(AppUser u) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.getId());
        out.put("username", u.getUsername());
        out.put("displayName", u.getDisplayName());
        out.put("role", u.getRole().name());
        out.put("teamId", u.getTeamId());
        out.put("credits", u.getCredits());
        out.put("budgetAlertThreshold", u.getBudgetAlertThreshold());
        out.put("enabled", u.isEnabled());
        return out;
    }

    private Map<String, Object> token(AppUser u) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", passwordService.issue(u.getId(), u.getUsername(), u.getRole().name()));
        out.put("tokenType", "Bearer");
        out.put("user", profile(u));
        return out;
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
