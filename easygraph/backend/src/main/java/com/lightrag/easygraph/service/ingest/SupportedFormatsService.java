// 包声明：ingest 包负责"上传与抽取执行"
package com.lightrag.easygraph.service.ingest;

// Logger：SLF4J 日志门面
import org.slf4j.Logger;
// LoggerFactory：拿到 Logger 实例
import org.slf4j.LoggerFactory;
// Value：从配置注入字段值
import org.springframework.beans.factory.annotation.Value;
// Service：标记为 Spring 服务 Bean
import org.springframework.stereotype.Service;
// WebClient：LightRAG HTTP 客户端的响应类型
import org.springframework.web.reactive.function.client.WebClient;

// Map：白名单响应的数据结构
import java.util.ArrayList;
// Arrays：把常量数组转成 List
import java.util.Arrays;
// Collections：不可变集合工具
import java.util.Collections;
// LinkedHashSet：保序去重的集合
import java.util.LinkedHashSet;
// List：列表
import java.util.List;
// Map：映射
import java.util.Map;
// Set：集合
import java.util.Set;
// TimeUnit：缓存过期时间单位
import java.util.concurrent.TimeUnit;

/**
 * 上传格式白名单服务 —— 格式白名单的<b>唯一事实源</b>。
 *
 * <p>为什么需要它：系统里有三处曾经各自硬编码一份"支持的后缀"清单
 * （前端上传弹窗、{@code DocController.upload}、{@code UploadController}）。
 * 三份清单必然会漂移——装了解析引擎支持 PDF 时，前端还在弹"暂不支持"，
 * 就是这种漂移的典型表现。
 *
 * <p>现在的事实源是 LightRAG 的 {@code GET /documents/supported_file_types}：
 * 后缀由解析注册表 + {@code LIGHTRAG_PARSER} 路由规则实时推导，装了什么引擎、
 * 配了什么路由，支持的格式就跟着变。本服务把它缓存一小段时间（默认 60 秒），
 * 避免每次上传都打一次 LightRAG。
 *
 * <p>LightRAG 不可用时退回 {@link #FALLBACK_EXTENSIONS} —— 一份保守的兜底
 * 清单，保证"服务刚起来还没连上 LightRAG"时上传功能仍然可用。
 */
@Service
// 标记为 Spring 服务，构造器注入
public class SupportedFormatsService {

    // 日志句柄：只在"取白名单失败退回兜底"这类异常路径上打日志
    private static final Logger log = LoggerFactory.getLogger(SupportedFormatsService.class);

    /**
     * LightRAG 不可用时的兜底白名单。
     *
     * <p>刻意保守：只列当前默认部署一定能解析的几种格式。兜底清单的作用是
     * "别把上传功能整个堵死"，不是"放行一切"。
     */
    // 常量数组：不可变
    private static final List<String> FALLBACK_EXTENSIONS = Collections.unmodifiableList(
            Arrays.asList(".docx", ".pdf", ".md", ".txt", ".pptx", ".xlsx", ".html"));

    // LightRAG HTTP 客户端
    private final com.lightrag.easygraph.client.LightRagClient lightragClient;

    // 单例 workspace 名（解析路由是进程级的，workspace 只是隔离维度）
    private final String singleWorkspace;

    // 缓存的白名单（后缀列表）
    private volatile List<String> cachedExtensions;

    // 缓存的引擎能力矩阵
    private volatile Map<String, List<String>> cachedEngines;

    // 缓存写入时间戳（毫秒）
    private volatile long cachedAt;

    // 缓存有效期（毫秒）
    private final long cacheTtlMillis;

    /** 构造器：注入 LightRAG 客户端与 workspace 配置。 */
    // 构造器注入
    public SupportedFormatsService(
            // 参数：LightRAG HTTP 客户端
            com.lightrag.easygraph.client.LightRagClient lightragClient,
            // 参数：单例 workspace 名
            @Value("${lightrag.single-workspace:all_topics}") String singleWorkspace,
            // 参数：白名单缓存秒数（默认 60 秒）
            @Value("${lightrag.supported-formats-cache-seconds:60}") long cacheSeconds) {
        // 保存客户端句柄
        this.lightragClient = lightragClient;
        // 保存 workspace 名
        this.singleWorkspace = singleWorkspace;
        // 缓存时长换算成毫秒；非正数表示不缓存（每次都问 LightRAG）
        this.cacheTtlMillis = cacheSeconds > 0 ? TimeUnit.SECONDS.toMillis(cacheSeconds) : 0L;
    // 构造器方法体结束
    }

    /**
     * 取服务端实际支持的后缀白名单。
     *
     * @return 带前导点的后缀列表（如 {@code [".docx", ".pdf"]}）；拿不到时返回兜底清单
     */
    // 方法：白名单查询
    public List<String> supportedExtensions() {
    // 方法体开始
        // 缓存未过期就直接返回
        if (isCacheFresh()) {
        // if 体开始
            return cachedExtensions;
        // if 体结束
        }
        // try 包住远端调用：LightRAG 挂了不能连带把上传功能弄挂
        try {
        // try 体开始
            // 问 LightRAG 要白名单（阻塞等待，调用方在 HTTP 线程上）
            Map<String, Object> resp = lightragClient
                    .supportedFileTypes(lightragClient.baseUrl(), singleWorkspace)
                    .block();
            // 变量声明结束
            // 解析出后缀数组
            List<String> exts = extractExtensions(resp);
            // 解析出引擎矩阵
            Map<String, List<String>> engines = extractEngines(resp);
            // 后缀为空说明响应不可用，走兜底
            if (exts.isEmpty()) {
            // if 体开始
                return fallback();
            // if 体结束
            }
            // 写入缓存
            this.cachedExtensions = exts;
            this.cachedEngines = engines;
            this.cachedAt = System.currentTimeMillis();
            // 返回白名单
            return exts;
        // try 体结束
        } catch (Exception e) {
        // catch 体开始
            // 打警告日志说明退回兜底（不是错误，只是降级）
            log.warn("[SupportedFormats] 取 LightRAG 白名单失败，退回兜底清单: {}", e.getMessage());
            // catch 体结束
            return fallback();
        }
    // 方法体结束
    }

    /**
     * 取引擎能力矩阵。
     *
     * @return 引擎名 → 该引擎支持的后缀列表；拿不到时返回空映射
     */
    // 方法：能力矩阵查询
    public Map<String, List<String>> engineCapabilities() {
    // 方法体开始
        // 缓存有效时一并返回
        if (isCacheFresh() && cachedEngines != null) {
        // if 体开始
            return cachedEngines;
        // if 体结束
        }
        // 顺便刷新一次白名单（两个字段同源，一次远端调用即可）
        supportedExtensions();
        // 返回可能为 null 的缓存值（null 时上层按空处理）
        return cachedEngines == null ? Collections.emptyMap() : cachedEngines;
    // 方法体结束
    }

    /**
     * 文件名是否在白名单内。
     *
     * @param filename 文件名（可含路径）
     * @return true 表示该后缀受支持
     */
    // 方法：单个文件名的白名单判定
    public boolean isSupported(String filename) {
    // 方法体开始
        // 空文件名一律不支持
        if (filename == null || filename.isBlank()) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 取小写后缀（含点）
        String lower = filename.toLowerCase();
        // 从最后一个点开始截取
        int dot = lower.lastIndexOf('.');
        // 没有点 → 无后缀 → 不支持
        if (dot < 0) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 截出后缀（含点）
        String suffix = lower.substring(dot);
        // 在白名单里找
        return supportedExtensions().contains(suffix);
    // 方法体结束
    }

    /**
     * 人类可读的格式清单（用于错误提示）。
     *
     * @return 形如 {@code ".docx / .pdf / .md"} 的字符串
     */
    // 方法：拼错误提示文案
    public String describeSupported() {
    // 方法体开始
        // 把后缀列表拼成一行
        return String.join(" / ", supportedExtensions());
    // 方法体结束
    }

    // ---- 内部辅助 ---------------------------------------------------------

    /** 缓存是否仍然新鲜。 */
    // 方法：缓存有效性判定
    private boolean isCacheFresh() {
    // 方法体开始
        // 缓存关闭时永远不过期（即永不使用缓存）
        if (cacheTtlMillis <= 0) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 没缓存过 → 不新鲜
        if (cachedExtensions == null) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 超过 TTL → 不新鲜
        return System.currentTimeMillis() - cachedAt < cacheTtlMillis;
    // 方法体结束
    }

    /** 兜底白名单。 */
    // 方法：兜底清单
    private List<String> fallback() {
    // 方法体开始
        return FALLBACK_EXTENSIONS;
    // 方法体结束
    }

    /** 从响应体里取后缀数组。 */
    // 方法：解析后缀
    @SuppressWarnings("unchecked")
    private List<String> extractExtensions(Map<String, Object> resp) {
    // 方法体开始
        // 响应为空 → 空列表
        if (resp == null) {
        // if 体开始
            return Collections.emptyList();
        // if 体结束
        }
        // 取 supported_extensions 字段
        Object raw = resp.get("supported_extensions");
        // 不是列表 → 空列表
        if (!(raw instanceof List)) {
        // if 体开始
            return Collections.emptyList();
        // if 体结束
        }
        // 逐项转成小写字符串，滤掉非字符串项
        Set<String> out = new LinkedHashSet<>();
        // 遍历原始列表
        for (Object item : (List<Object>) raw) {
        // for 体开始
            // 非字符串跳过
            if (item instanceof String) {
            // if 体开始
                // 统一小写后加入（去重 + 保序）
                out.add(((String) item).toLowerCase());
            // if 体结束
            }
        // for 体结束
        }
        // 转成不可变列表返回
        return Collections.unmodifiableList(new ArrayList<>(out));
    // 方法体结束
    }

    /** 从响应体里取引擎矩阵。 */
    // 方法：解析引擎矩阵
    @SuppressWarnings("unchecked")
    private Map<String, List<String>> extractEngines(Map<String, Object> resp) {
    // 方法体开始
        // 响应为空 → 空映射
        if (resp == null) {
        // if 体开始
            return Collections.emptyMap();
        // if 体结束
        }
        // 取 engines 字段
        Object raw = resp.get("engines");
        // 不是映射 → 空映射
        if (!(raw instanceof Map)) {
        // if 体开始
            return Collections.emptyMap();
        // if 体结束
        }
        // 逐个引擎解析后缀列表
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        // 遍历引擎映射
        for (Map.Entry<String, Object> entry : ((Map<String, Object>) raw).entrySet()) {
        // for 体开始
            // 值不是列表就跳过
            if (!(entry.getValue() instanceof List)) {
            // if 体开始
                continue;
            // if 体结束
            }
            // 收集该引擎的后缀
            List<String> suffixes = new ArrayList<>();
            // 遍历后缀列表
            for (Object item : (List<Object>) entry.getValue()) {
            // for 体开始
                // 字符串项转小写加入
                if (item instanceof String) {
                // if 体开始
                    suffixes.add(((String) item).toLowerCase());
                // if 体结束
                }
            // for 体结束
            }
            // 放进结果映射
            out.put(entry.getKey(), suffixes);
        // for 体结束
        }
        // 返回结果
        return out;
    // 方法体结束
    }
}
