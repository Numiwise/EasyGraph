package com.lightrag.v4;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * v4-lightrag Spring Boot 总后端入口。
 *
 * 启动后：
 *   1) 启用 @Async（LightRAG 抽取、文件处理等后台任务）
 *   2) 注册 REST 端点 + SSE 流式响应
 *   3) MyBatis-Plus Mapper 扫描（持久化层）
 *
 * v1.0：H2 内嵌 DB + V3 Neo4j 直接查询；v1.1 切 MySQL。
 */
@SpringBootApplication
@EnableAsync
@MapperScan("com.lightrag.v4.repository.mapper")
public class V4LightragApplication {

    public static void main(String[] args) {
        SpringApplication.run(V4LightragApplication.class, args);
    }
}