package com.ai.kit.gateway.filter;

import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.net.util.SubnetUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * ================================================================
 * IpWhitelistFilter — IP 白名单全局过滤器
 * ================================================================
 * 
 * 执行时机：所有请求进入 Gateway 后，路由转发之前（Order = -1，最先执行）。
 * 
 * 逻辑：
 *   1. 如果 enabled = false，直接放行
 *   2. 从请求中提取客户端真实 IP（优先 X-Forwarded-For，IPv6 localhost 转 IPv4）
 *   3. 遍历 cidrs 列表，用 SubnetUtils 判断 IP 是否属于任一网段
 *   4. 命中 → 放行；未命中 → 返回 403 Forbidden
 */
@Slf4j
@Component
@ConfigurationProperties(prefix = "gateway.ip-whitelist")
public class IpWhitelistFilter implements GlobalFilter, Ordered {

    @Setter
    private boolean enabled = false;

    @Setter
    private List<String> cidrs = new ArrayList<>();

    @Override
    public int getOrder() {
        return -1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!enabled || cidrs.isEmpty()) {
            return chain.filter(exchange);
        }
        String clientIp = extractClientIp(exchange);
        boolean allowed = cidrs.stream().anyMatch(cidr -> matchCidr(cidr, clientIp));
        if (allowed) {
            log.debug("IP 白名单通过: {}", clientIp);
            return chain.filter(exchange);
        }
        log.warn("IP 白名单拦截: {} 不在白名单内", clientIp);
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
    }

    // ===== 工具方法 =====

    private String extractClientIp(ServerWebExchange exchange) {
        String xff = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        InetSocketAddress remoteAddress = exchange.getRequest().getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        String ip = remoteAddress.getAddress().getHostAddress();
        if ("0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip)) {
            return "127.0.0.1";
        }
        return ip;
    }

    private boolean matchCidr(String cidr, String ip) {
        try {
            String normalizedCidr = cidr.contains("/") ? cidr : cidr + "/32";
            SubnetUtils utils = new SubnetUtils(normalizedCidr);
            utils.setInclusiveHostCount(true);
            return utils.getInfo().isInRange(ip);
        } catch (Exception e) {
            log.error("CIDR 解析失败: {} — {}", cidr, e.getMessage());
            return false;
        }
    }
}
