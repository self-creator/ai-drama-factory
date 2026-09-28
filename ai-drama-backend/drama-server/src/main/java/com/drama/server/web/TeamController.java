package com.drama.server.web;

import com.drama.server.model.entity.AppTeam;
import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppTeamRepository;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 团队：建团 / 我的团队 / 成员 / 邀请码加入。
 *
 * <p>团队积分与个人积分是两个口径：团队额度只作为"共享池"的展示与结算归属，
 * 阶段扣费始终记在**实际操作人**的账本上——否则 {@code 余额 = Σ(IN) − Σ(OUT)} 这条
 * 对账恒等式会被跨主体的借贷搅乱。
 */
@RestController
@RequestMapping("/api/teams")
public class TeamController {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final AppTeamRepository teamRepo;
    private final AppUserRepository userRepo;

    public TeamController(AppTeamRepository teamRepo, AppUserRepository userRepo) {
        this.teamRepo = teamRepo;
        this.userRepo = userRepo;
    }

    /** 建团（建团者自动成为 owner 并挂到团上）。 */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        String name = str(body, "name");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("团队名称不能为空");
        }
        if (teamRepo.existsByName(name)) {
            throw new IllegalArgumentException("团队名称已存在: " + name);
        }

        AppUser owner = CurrentUser.require();
        AppTeam t = new AppTeam();
        t.setName(name);
        t.setDescription(str(body, "description"));
        t.setOwnerId(owner.getId());
        t.setInviteCode(newInviteCode());
        teamRepo.save(t);

        // 建团者立刻归属该团，否则"我建的团"与"我属于的团"会不一致
        owner.setTeamId(t.getId());
        userRepo.save(owner);

        return detail(t);
    }

    /** 我所属的团队（未归属返回 null）。 */
    @GetMapping("/mine")
    public Map<String, Object> mine() {
        AppUser u = CurrentUser.require();
        if (u.getTeamId() == null) {
            return null;
        }
        return detail(teamRepo.findById(u.getTeamId()).orElse(null));
    }

    /** 全部团队（管理员看板用）。 */
    @GetMapping
    public List<Map<String, Object>> list() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AppTeam t : teamRepo.findAll()) {
            out.add(detail(t));
        }
        return out;
    }

    /**
     * 团队成员。
     *
     * <p><b>★ 修复记录（密钥泄露）</b>：原来只做 {@code CurrentUser.require()}——
     * 任何**已登录的非成员**，只要拿到团队 id，就能读到这个返回体，而里面有两样东西
     * 本来就不该给外人看：
     * <ul>
     *   <li>{@code inviteCode} —— 它就是加入团队的凭证（本类注释自己写着"靠人口头/截图传递"），
     *       泄露它等于**任何人可凭它入团**，密钥也就不再是密钥；</li>
     *   <li>每个成员的 {@code credits} —— 成员余额是各自的账本口径，不该被非成员枚举。</li>
     * </ul>
     * 现在要求调用者**属于该团队**（或为管理员）。注意 {@code /teams/mine} 走的是同一个
     * {@code detail()}，前端团队页也只用 {@code mine().id} 去取成员，所以这个收口不影响正常使用。
     */
    @GetMapping("/{id}/members")
    public Map<String, Object> members(@PathVariable String id) {
        AppUser me = CurrentUser.require();
        AppTeam t = teamRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("团队不存在: " + id));
        if (me.getRole() != AppUser.Role.ADMIN && !id.equals(me.getTeamId())) {
            throw new CurrentUser.ForbiddenException("只能查看自己所属团队的成员");
        }

        List<Map<String, Object>> members = new ArrayList<>();
        for (AppUser u : userRepo.findByTeamId(id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.getId());
            m.put("username", u.getUsername());
            m.put("displayName", u.getDisplayName());
            m.put("role", u.getRole().name());
            m.put("credits", u.getCredits());
            m.put("isOwner", u.getId().equals(t.getOwnerId()));
            members.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("teamId", id);
        out.put("name", t.getName());
        out.put("inviteCode", t.getInviteCode());
        out.put("seats", members.size());
        out.put("members", members);
        return out;
    }

    /**
     * 用邀请码加入团队。
     *
     * <p>邀请码用去混淆字符集（无 I/O/0/1），因为它是靠人口头/截图传递的。
     */
    @PostMapping("/join")
    public Map<String, Object> join(@RequestBody Map<String, Object> body) {
        AppUser u = CurrentUser.require();
        String code = str(body, "inviteCode");
        AppTeam t = teamRepo.findByInviteCode(code == null ? "" : code.trim().toUpperCase())
                .orElseThrow(() -> new IllegalArgumentException("邀请码无效: " + code));
        if (!t.isEnabled()) {
            throw new IllegalStateException("该团队已被停用，无法加入");
        }
        u.setTeamId(t.getId());
        userRepo.save(u);
        return detail(t);
    }

    private Map<String, Object> detail(AppTeam t) {
        if (t == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", t.getId());
        out.put("name", t.getName());
        out.put("description", t.getDescription());
        out.put("ownerId", t.getOwnerId());
        out.put("inviteCode", t.getInviteCode());
        out.put("credits", t.getCredits());
        out.put("enabled", t.isEnabled());
        out.put("memberCount", userRepo.findByTeamId(t.getId()).size());
        out.put("createdAt", t.getCreatedAt());
        return out;
    }

    private String newInviteCode() {
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
