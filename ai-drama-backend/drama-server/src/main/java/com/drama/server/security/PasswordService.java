package com.drama.server.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

/**
 * 口令与令牌：PBKDF2 存密码 + JWT 发令牌。
 *
 * <p>两者都用 JDK 自带实现（PBKDF2 用 {@code SecretKeyFactory}），不引第三方密码库：
 * 密码学自己拼装最容易出错，但"用标准 KDF + 足够迭代次数"这件事本身不需要库里 200 个选项。
 */
@Component
public class PasswordService {

    private static final String ALGO = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 120_000;
    private static final int KEY_LENGTH = 256;
    private static final int SALT_BYTES = 16;

    private final SecureRandom random = new SecureRandom();
    private final SecretKey jwtKey;
    private final long ttlHours;

    public PasswordService(@Value("${drama.auth.jwt-secret:change-me-in-production}") String secret,
                           @Value("${drama.auth.jwt-ttl-hours:72}") long ttlHours) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            // HS256 要求至少 256 位；密钥太短就显式补齐，而不是等运行时报错
            byte[] padded = new byte[32];
            System.arraycopy(keyBytes, 0, padded, 0, keyBytes.length);
            // 用 SHA-256 扩展而不是全零补齐，避免不同短密钥补齐后相同
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(keyBytes);
                System.arraycopy(digest, 0, padded, 0, 32);
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 不可用", e);
            }
            keyBytes = padded;
        }
        this.jwtKey = Keys.hmacShaKeyFor(keyBytes);
        this.ttlHours = ttlHours;
    }

    // ------------------------------------------------------------------ 口令

    /** 存储格式：{@code pbkdf2$迭代次数$salt(base64)$hash(base64)}。 */
    public String hash(String rawPassword) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] dk = pbkdf2(rawPassword, salt, ITERATIONS);
        return "pbkdf2$" + ITERATIONS + "$"
                + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(dk);
    }

    /** 验证。用**定长比较**避免时序侧信道。 */
    public boolean verify(String rawPassword, String stored) {
        if (stored == null || !stored.startsWith("pbkdf2$")) {
            return false;
        }
        String[] parts = stored.split("\\$");
        if (parts.length != 4) {
            return false;
        }
        int iter = Integer.parseInt(parts[1]);
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] expected = Base64.getDecoder().decode(parts[3]);
        byte[] actual = pbkdf2(rawPassword, salt, iter);
        return MessageDigest.isEqual(expected, actual);
    }

    private byte[] pbkdf2(String password, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, KEY_LENGTH);
            return SecretKeyFactory.getInstance(ALGO).generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("口令哈希失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ JWT

    public String issue(String userId, String username, String role) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId)
                .claim("username", username)
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlHours * 3600)))
                .signWith(jwtKey)
                .compact();
    }

    /** 解析失败（过期/篡改）返回 {@code null}，由过滤器决定放行还是 401。 */
    public Claims parse(String token) {
        try {
            return Jwts.parser().verifyWith(jwtKey).build()
                    .parseSignedClaims(token).getPayload();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
