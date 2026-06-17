package com.ai.kit.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * ================================================================
 * GatewayApplication — API 统一网关入口
 * ================================================================
 *
 * 职责：前端唯一入口，负责：
 *   1. 路由转发    → 所有 /api/** 转发到 Java 后端（127.0.0.1:8080）
 *   2. IP 白名单   → 仅允许配置的 CIDR 网段访问
 *   3. 限流        → Redis 令牌桶保护 AI 接口
 *   4. CORS 统一   → 跨域策略统一管理，不再由后端各自处理
 *   5. 请求日志    → 记录访问路径 + 耗时 + 状态码
 *
 * 架构意义：
 *   Client → Gateway (:9090) → Java Backend (127.0.0.1:8080) → Python AI (127.0.0.1:8000)
 *   后端服务绑 127.0.0.1，不对外暴露，整个系统只开一个端口。
 */
@SpringBootApplication
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
