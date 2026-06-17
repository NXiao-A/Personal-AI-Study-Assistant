package com.ai.kit.gateway.filter;

import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ================================================================
 * RateLimitFilter — 纯内存令牌桶限流
 * ================================================================
 * 
 * 不依赖 Redis，基于 ConcurrentHashMap 存储每个 IP 的令牌桶。
 * Gateway 重启后清零，适合单机部署。
 * 
 * 原理：
 *   每个 IP 维度的令牌桶 { 剩余令牌, 上次补充时间 }
 *   请求进来 → 根据时间差补充令牌 → 有令牌就扣 1 放行 → 没令牌返回 429
 */
@Slf4j
@Component
@ConfigurationProperties(prefix = "gateway.rate-limit")
public class RateLimitFilter implements GlobalFilter, Ordered {

    /** 限流开关 */
    @Setter
    private boolean enabled = true;

    /** 每秒补充令牌数 */
    @Setter
    private int replenishRate = 2;

    /** 桶最大容量 */
    @Setter
    private int burstCapacity = 5;

    /** 需要限流的路径（逗号分隔），为空则不限 */
    @Setter
    private String paths = "/api/study/ask,/api/study/upload";

    /** 执行顺序：0，在 IP 白名单（-1）之后 */
    @Override
    public int getOrder() {
        return 0;
    }

    /** 令牌桶： { "IP地址" -> { "tokens": 剩余令牌, "lastRefill": 上次补充时间戳 } } */
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!enabled || paths == null || paths.isBlank()) {
            return chain.filter(exchange);
        }

        String requestPath = exchange.getRequest().getPath().value();
        boolean needLimit = false;
        for (String p : paths.split(",")) {
            if (requestPath.startsWith(p.trim())) {
                needLimit = true;
                break;
            }
        }
        if (!needLimit) {
            return chain.filter(exchange);
        }

        String clientIp = extractIp(exchange);
        Bucket bucket = buckets.computeIfAbsent(clientIp, k -> new Bucket(burstCapacity, System.currentTimeMillis()));

        synchronized (bucket) {
            long now = System.currentTimeMillis();
            long elapsed = now - bucket.lastRefill;
            // 按时间差补充令牌
            long addTokens = elapsed * replenishRate / 1000;
            if (addTokens > 0) {
                bucket.tokens = Math.min(burstCapacity, bucket.tokens + addTokens);
                bucket.lastRefill = now;
            }
            if (bucket.tokens >= 1) {
                bucket.tokens--;
                log.debug("限流通行: IP={}, 剩余令牌={}", clientIp, bucket.tokens);
                return chain.filter(exchange);
            }
        }

        log.warn("限流拒绝: IP={}, 请求={}", clientIp, requestPath);
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        return exchange.getResponse().setComplete();
    }

    private String extractIp(ServerWebExchange exchange) {
        String xff = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote == null) return "unknown";
        String ip = remote.getAddress().getHostAddress();
        if ("0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip)) return "127.0.0.1";
        return ip;
    }

    // ===== 内部类：每个 IP 的令牌桶 =====
    private static class Bucket {
        long tokens;
        long lastRefill;
        Bucket(long tokens, long lastRefill) {
            this.tokens = tokens;
            this.lastRefill = lastRefill;
        }
    }
}
