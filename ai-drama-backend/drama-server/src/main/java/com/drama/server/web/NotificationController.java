package com.drama.server.web;

import com.drama.server.model.entity.AppNotification;
import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppNotificationRepository;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.security.CurrentUser;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 站内通知：列表 / 未读数 / 已读 / 全部已读。 */
@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    private final AppNotificationRepository noticeRepo;
    private final AppUserRepository userRepo;

    public NotificationController(AppNotificationRepository noticeRepo, AppUserRepository userRepo) {
        this.noticeRepo = noticeRepo;
        this.userRepo = userRepo;
    }

    /** 通知列表（默认 50 条）。 */
    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "50") int limit) {
        String userId = CurrentUser.requireId();
        int size = Math.max(1, Math.min(limit, 200));

        List<Map<String, Object>> items = new ArrayList<>();
        for (AppNotification n : noticeRepo.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, size))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", n.getId());
            m.put("level", n.getLevel());
            m.put("title", n.getTitle());
            m.put("body", n.getBody());
            m.put("refId", n.getRefId());
            m.put("read", n.isRead());
            m.put("createdAt", n.getCreatedAt());
            items.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("unread", noticeRepo.countByUserIdAndReadFalse(userId));
        return out;
    }

    /** 未读数（前端角标用，轻量）。 */
    @GetMapping("/unread-count")
    public Map<String, Object> unreadCount() {
        String userId = CurrentUser.requireId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unread", noticeRepo.countByUserIdAndReadFalse(userId));
        return out;
    }

    /** 标记单条已读。 */
    @PostMapping("/{id}/read")
    public Map<String, Object> read(@PathVariable String id) {
        String userId = CurrentUser.requireId();
        AppNotification n = noticeRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("通知不存在: " + id));
        // 归属校验：不允许通过猜 ID 标记别人的通知
        if (!userId.equals(n.getUserId())) {
            throw new CurrentUser.ForbiddenException("该通知不属于当前用户");
        }
        n.setRead(true);
        noticeRepo.save(n);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("read", true);
        out.put("unread", noticeRepo.countByUserIdAndReadFalse(userId));
        return out;
    }

    /** 全部已读。 */
    @PostMapping("/read-all")
    public Map<String, Object> readAll() {
        String userId = CurrentUser.requireId();
        List<AppNotification> unread = noticeRepo.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .filter(n -> !n.isRead())
                .toList();
        for (AppNotification n : unread) {
            n.setRead(true);
        }
        noticeRepo.saveAll(unread);

        AppUser u = userRepo.findById(userId).orElseThrow(
                () -> new IllegalArgumentException("用户不存在"));
        u.setLastReadNoticeAt(Instant.now());
        userRepo.save(u);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("marked", unread.size());
        out.put("unread", 0);
        return out;
    }

    /** 清空我的通知。 */
    @DeleteMapping
    @Transactional
    public Map<String, Object> clear() {
        String userId = CurrentUser.requireId();
        long before = noticeRepo.countByUserIdAndReadFalse(userId);
        noticeRepo.deleteByUserId(userId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("removed", true);
        out.put("unreadBefore", before);
        return out;
    }
}
