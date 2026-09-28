package com.drama.server.web;

import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.DistributionAccount;
import com.drama.server.repo.DistributionAccountRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分发账号（MD 域）：绑定 / 列表 / 授权状态 / 启停 / 解绑。
 *
 * <p>账号只存**平台侧标识与授权标记**，不存密码、不存 token：
 * 真实凭证一律由插件从环境变量/密钥管理读取。库里存明文凭证是那种"上线当天就该修"的问题。
 */
@RestController
@RequestMapping("/api/accounts")
public class AccountController {

    private final DistributionAccountRepository accountRepo;

    public AccountController(DistributionAccountRepository accountRepo) {
        this.accountRepo = accountRepo;
    }

    /** 我的账号（可按平台过滤）。 */
    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String platformId) {
        String ownerId = CurrentUser.requireId();
        List<DistributionAccount> accounts = (platformId == null || platformId.isBlank())
                ? accountRepo.findByOwnerIdOrderByCreatedAtDesc(ownerId)
                : accountRepo.findByOwnerIdAndPlatformId(ownerId, normalize(platformId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (DistributionAccount a : accounts) {
            out.add(view(a));
        }
        return out;
    }

    /** 绑定账号。 */
    @PostMapping
    public Map<String, Object> bind(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        String ownerId = CurrentUser.requireId();

        String platformId = str(body, "platformId");
        if (platformId == null || platformId.isBlank()) {
            throw new IllegalArgumentException("platformId 不能为空");
        }
        String accountName = str(body, "accountName");
        if (accountName == null || accountName.isBlank()) {
            throw new IllegalArgumentException("accountName 不能为空");
        }

        DistributionAccount a = new DistributionAccount();
        a.setOwnerId(ownerId);
        a.setPlatformId(normalize(platformId));
        a.setAccountName(accountName);
        a.setExternalAccountId(str(body, "externalAccountId"));
        a.setAvatarUrl(str(body, "avatarUrl"));
        // 绑定时默认为未授权：授权是平台侧的事，不能由本地一个字段自我宣称成功
        a.setAuthorized(false);
        accountRepo.save(a);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", view(a));
        out.put("message", "已绑定；请完成平台侧授权后调用 /authorize 标记为可用");
        return out;
    }

    /** 更新账号信息。 */
    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        DistributionAccount a = requireOwned(id);

        if (body.containsKey("accountName") && str(body, "accountName") != null) {
            a.setAccountName(str(body, "accountName"));
        }
        if (body.containsKey("avatarUrl")) {
            a.setAvatarUrl(str(body, "avatarUrl"));
        }
        if (body.containsKey("externalAccountId")) {
            a.setExternalAccountId(str(body, "externalAccountId"));
        }
        if (body.containsKey("followers")) {
            a.setFollowers(longOf(body, "followers", a.getFollowers()));
        }
        accountRepo.save(a);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", view(a));
        return out;
    }

    /** 标记授权状态（模拟完成平台侧 OAuth 后的回调结果）。 */
    @PostMapping("/{id}/authorize")
    public Map<String, Object> authorize(@PathVariable String id,
                                         @RequestBody(required = false) Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        DistributionAccount a = requireOwned(id);
        boolean authorized = body == null || !body.containsKey("authorized")
                || Boolean.parseBoolean(String.valueOf(body.get("authorized")));
        a.setAuthorized(authorized);
        accountRepo.save(a);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", view(a));
        out.put("message", authorized ? "已标记为已授权" : "已标记为未授权");
        return out;
    }

    /**
     * 启停。
     *
     * <p>**语义是"设为某值"，不是"翻转"**：前端 `accountApi.toggle(id, enabled)` 传的是
     * 目标值、并会据此提示"已启用/已停用"，界面上那个开关也按目标值渲染。
     * 早先这里是个无参盲翻转（`setEnabled(!a.isEnabled())`），前端传的 `enabled` 被
     * Spring 静默丢弃 ⇒ 只要本地状态与服务端不同步（刷新慢半拍、连点两次、
     * 或上面 authorize 那条 bug 引起的重载），界面提示的与库里落下的就会相反。
     * 现在显式取值；body 不带 `enabled` 时才退回"翻转"以兼容老调用方。
     */
    @PostMapping("/{id}/toggle")
    public Map<String, Object> toggle(@PathVariable String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        DistributionAccount a = requireOwned(id);
        boolean enabled = (body == null || !body.containsKey("enabled"))
                ? !a.isEnabled()
                : Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        a.setEnabled(enabled);
        accountRepo.save(a);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", view(a));
        out.put("message", enabled ? "已启用" : "已停用");
        return out;
    }

    /** 解绑。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> unbind(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        DistributionAccount a = requireOwned(id);
        accountRepo.delete(a);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unbound", id);
        return out;
    }

    /** 各平台已绑定账号数（管理员看板）。 */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", accountRepo.count());
        out.put("note", "按平台统计需遍历已知平台；此处给出总数，明细见 GET /api/distributions/platforms");
        return out;
    }

    // ------------------------------------------------------------------ 内部

    /** 归属校验：只能操作自己的账号（管理员例外）。 */
    private DistributionAccount requireOwned(String id) {
        DistributionAccount a = accountRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("账号不存在: " + id));
        AppUser u = CurrentUser.require();
        if (u.getRole() != AppUser.Role.ADMIN && !u.getId().equals(a.getOwnerId())) {
            throw new CurrentUser.ForbiddenException("该分发账号不属于当前用户");
        }
        return a;
    }

    private Map<String, Object> view(DistributionAccount a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("platformId", a.getPlatformId());
        m.put("accountName", a.getAccountName());
        m.put("externalAccountId", a.getExternalAccountId());
        m.put("authorized", a.isAuthorized());
        m.put("enabled", a.isEnabled());
        m.put("avatarUrl", a.getAvatarUrl());
        m.put("followers", a.getFollowers());
        m.put("createdAt", a.getCreatedAt());
        return m;
    }

    private String normalize(String raw) {
        return raw == null ? "unknown" : raw.trim().toLowerCase().replace('-', '_');
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private long longOf(Map<String, Object> body, String key, long fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null ? fallback : Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
