package com.ai.kit.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * WebMvc 配置。
 * CORS 已上移至 Gateway 统一管理，此处不再处理跨域。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
}
