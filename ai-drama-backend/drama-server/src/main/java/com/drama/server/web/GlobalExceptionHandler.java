package com.drama.server.web;

import com.drama.server.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常处理。
 *
 * <p>这里有一条从事故里学来的原则：**报错信息必须可操作**。
 * 曾经的 NPE 没有消息 ⇒ 手动发布返回 HTTP 500 且看不出原因，排查靠猜（复盘 §2.4）。
 * 所以下面每个分支都往响应里塞一句"你该怎么做"。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(CurrentUser.UnauthorizedException.class)
    public ResponseEntity<Map<String, Object>> unauthorized(CurrentUser.UnauthorizedException e) {
        return body(HttpStatus.UNAUTHORIZED, "未认证", e.getMessage(),
                "请先 POST /api/auth/login 获取令牌，并在请求头带上 Authorization: Bearer <token>");
    }

    @ExceptionHandler(CurrentUser.ForbiddenException.class)
    public ResponseEntity<Map<String, Object>> forbidden(CurrentUser.ForbiddenException e) {
        return body(HttpStatus.FORBIDDEN, "无权限", e.getMessage(),
                "该操作需要更高角色；演示环境可用 admin/admin123 登录后重试");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return body(HttpStatus.BAD_REQUEST, "参数错误", e.getMessage(),
                "请检查请求体字段与取值");
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> conflict(IllegalStateException e) {
        log.warn("[web] 状态冲突: {}", e.getMessage());
        return body(HttpStatus.CONFLICT, "状态不允许", e.getMessage(),
                "请先查看 GET /api/dramas/{id} 的当前状态与任务日志，再从合适阶段重试");
    }

    /**
     * 缺必填 query 参数。
     *
     * <p>没有这个分支时，Spring 抛的 MissingServletRequestParameterException 会掉进兜底
     * 分支被报成 <b>500 服务异常</b>，调用方会去查服务器日志，而真正的原因是"你少传了一个参数"。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> missingParam(MissingServletRequestParameterException e) {
        return body(HttpStatus.BAD_REQUEST, "参数缺失",
                "缺少必填参数 " + e.getParameterName(),
                "请补上该 query 参数后重试");
    }

    /** 参数类型不匹配（如 UUID 位置传了数字）。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> typeMismatch(MethodArgumentTypeMismatchException e) {
        return body(HttpStatus.BAD_REQUEST, "参数类型错误",
                "参数 " + e.getName() + " 取值不合法: " + e.getValue(),
                "请检查该参数的类型与格式");
    }

    /** 请求体不是合法 JSON。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e) {
        String cause = e.getMostSpecificCause() == null ? e.getMessage() : e.getMostSpecificCause().getMessage();
        return body(HttpStatus.BAD_REQUEST, "请求体无法解析", cause,
                "请确认请求体是合法 JSON，且请求头带 Content-Type: application/json");
    }

    /** 路径不存在 ⇒ 404，而不是被兜底成 500。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> notFound(NoResourceFoundException e) {
        return body(HttpStatus.NOT_FOUND, "接口不存在", "/" + e.getResourcePath(),
                "请核对接口路径与 HTTP 方法（GET/POST/PUT/DELETE）");
    }

    /**
     * 路径存在但 HTTP 方法不对 ⇒ 405，而不是被兜底成 500。
     *
     * <p>必须显式声明：Spring MVC 本来由 DefaultHandlerExceptionResolver 把
     * {@code HttpRequestMethodNotSupportedException} 映射成 405，但本类的兜底
     * {@code @ExceptionHandler(Exception.class)} 优先级**高于**那个内置解析器，
     * 于是 405 会被吃成 500 —— 契约错误（用错方法）被伪装成服务端故障，
     * 排查时白跑一趟服务器日志。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> methodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return body(HttpStatus.METHOD_NOT_ALLOWED, "方法不支持",
                e.getMessage(),
                "该路径存在但不支持该方法；允许的方法见响应头 Allow。"
                        + "提示：如 /api/market/own/{id} 只提供 DELETE（无 GET 详情）");
    }

    /**
     * 兜底。
     *
     * <p>刻意把异常类名带上：无消息的异常（如 NPE）在日志里永远查不出源头，
     * 而响应里至少能告诉调用方"是哪类问题"。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> fallback(Exception e) {
        log.error("[web] 未处理异常", e);
        String msg = e.getMessage() == null ? "(无消息)" : e.getMessage();
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "服务异常",
                e.getClass().getSimpleName() + ": " + msg,
                "查看服务端日志的完整堆栈；若是阶段执行失败，可从失败阶段重试（已生成资产会复用）");
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String error,
                                                     String message, String hint) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", error);
        out.put("message", message);
        out.put("hint", hint);
        out.put("status", status.value());
        return ResponseEntity.status(status).body(out);
    }
}
