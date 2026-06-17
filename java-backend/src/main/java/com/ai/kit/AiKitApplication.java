package com.ai.kit;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("com.ai.kit.mapper")
public class AiKitApplication {
    public static void main(String[] args) {
        SpringApplication.run(AiKitApplication.class, args);
    }
}
