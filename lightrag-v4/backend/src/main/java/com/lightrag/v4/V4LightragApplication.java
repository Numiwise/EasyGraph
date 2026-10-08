package com.lightrag.v4;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * v4-lightrag Spring Boot 总后端入口。
 *
 * 启动后：
 *   1) 启用 @Async（LightRAG 抽取、文件处理等后台任务）
 *   2) 注册 REST 端点 + SSE 流式响应
 *
 * v1：先 exclude DataSource、Neo4j、ES、langchain4j 自动配置，
 *     等基础设施全部 docker compose up 后再加。
 */
@SpringBootApplication(exclude = {
    DataSourceAutoConfiguration.class,
})
@EnableAsync
public class V4LightragApplication {

    public static void main(String[] args) {
        SpringApplication.run(V4LightragApplication.class, args);
    }
}