package com.lightrag.v4.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查（轻量：返回 Spring 进程 + 时间戳）。
 * 完整版会查 MySQL/Neo4j/ES/LightRAG 各自健康。
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    @GetMapping({"/health", "/"})
    public Map<String, Object> health() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", "UP");
        r.put("service", "v4-lightrag-backend");
        r.put("version", "0.1.0");
        r.put("timestamp", Instant.now().toString());
        return r;
    }

    @GetMapping("/hello")
    public Map<String, Object> hello() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("msg", "hello from v4-lightrag Spring Boot backend");
        r.put("timestamp", Instant.now().toString());
        return r;
    }
}