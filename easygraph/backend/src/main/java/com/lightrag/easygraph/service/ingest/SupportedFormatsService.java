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

// Map：白名单响应的数据结构
import java.util.ArrayList;
// Arrays：把常量数组转成 List / 截取字节样本
import java.util.Arrays;
// Collections：不可变集合工具
import java.util.Collections;
// Duration：远端调用超时时长
import java.time.Duration;
// LinkedHashSet：保序去重的集合
import java.util.LinkedHashSet;
// List：列表
import java.util.List;
// Map：映射
import java.util.Map;
// Set：集合
import java.util.Set;
// StandardCharsets：内容嗅探时的解码字符集
import java.nio.charset.StandardCharsets;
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
 * <p>LightRAG 不可用时退回 {@link #FALLBACK_EXTENSIONS} —— 一份与解析注册表
 * {@code _LEGACY_SUFFIXES} 对齐的兜底清单，保证"服务刚起来还没连上 LightRAG"
 * 时上传功能仍然可用。
 *
 * <p><b>一致性保证</b>：白名单与引擎矩阵永远来自同一个不可变 {@link Snapshot}
 * 对象（见 {@link #snapshot()}）。调用方一次拿到后，两份数据必然同源，
 * 不会出现"extensions 是新快照、engines 是旧快照"的撕裂读。
 */
@Service
// 标记为 Spring 服务，构造器注入
public class SupportedFormatsService {

    // 日志句柄：只在"取白名单失败退回兜底"这类异常路径上打日志
    private static final Logger log = LoggerFactory.getLogger(SupportedFormatsService.class);

    /**
     * LightRAG 不可用时的兜底白名单。
     *
     * <p>与 Python 侧 {@code lightrag/parser/registry.py} 的 {@code _LEGACY_SUFFIXES}
     * <b>逐项对齐</b>（带前导点）：legacy 引擎能解析的就是这些格式，
     * 少写一个就等于在 LightRAG 挂掉时把合法文件误拒（例如 {@code .epub}）。
     * 兜底清单的作用是"别把上传功能整个堵死"，不是"放行一切"——
     * 因此只收 legacy 引擎确定能处理的类型，不含 mineru / docling / baidu
     * 那些需要额外端点的格式（没有端点时它们同样解析不了）。
     */
    // 常量数组：不可变
    private static final List<String> FALLBACK_EXTENSIONS = Collections.unmodifiableList(
            Arrays.asList(
                    // 文档类
                    ".pdf", ".docx", ".pptx", ".xlsx", ".rtf", ".odt", ".epub",
                    // 纯文本 / 标记类
                    ".txt", ".md", ".mdx", ".tex", ".html", ".htm",
                    // 结构化数据类
                    ".csv", ".json", ".xml", ".yaml", ".yml",
                    // 配置 / 日志类
                    ".log", ".conf", ".ini", ".properties", ".sql",
                    // 脚本 / 源码类
                    ".bat", ".sh", ".c", ".h", ".cpp", ".hpp", ".py", ".java",
                    ".js", ".ts", ".swift", ".go", ".rb", ".php",
                    ".css", ".scss", ".less"));

    /**
     * 文本类后缀白名单 —— "这个后缀的字节按 UTF-8 解码后是不是可读文本"。
     *
     * <p>只有这些格式才能安全降级到 {@code /documents/text}（纯文本入口）：
     * 它们的字节解码后就是正文；PDF / Word / PPT / Excel 解码后是乱码，
     * 降级上传等于把垃圾写进图谱。
     *
     * <p>与 {@link #FALLBACK_EXTENSIONS} 同源（legacy 引擎的文本子集），
     * 额外保留 {@code .markdown} / {@code .text} 两个历史别名。
     */
    // 常量集合：不可变
    private static final Set<String> TEXTUAL_EXTENSIONS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    // 标记 / 纯文本
                    ".md", ".markdown", ".mdx", ".txt", ".text", ".tex",
                    ".html", ".htm",
                    // 结构化数据（本质是文本）
                    ".csv", ".json", ".xml", ".yaml", ".yml",
                    // 配置 / 日志 / SQL
                    ".log", ".conf", ".ini", ".properties", ".sql",
                    // 脚本 / 源码
                    ".bat", ".sh", ".c", ".h", ".cpp", ".hpp", ".py", ".java",
                    ".js", ".ts", ".swift", ".go", ".rb", ".php",
                    ".css", ".scss", ".less")));

    /**
     * 内容嗅探：U+FFFD（UTF-8 解码失败产生的替换字符）占比上限。
     *
     * <p>超过这个比例说明这份字节根本不是 UTF-8 文本（多半是被改了后缀的二进制）。
     */
    private static final double MAX_REPLACEMENT_RATIO = 0.02d;

    /**
     * 内容嗅探：控制字符占比上限（\t \n \r 除外）。
     *
     * <p>合法文本里不会有一堆控制字符；占比高说明是二进制。
     */
    private static final double MAX_CONTROL_RATIO = 0.05d;

    /**
     * 内容嗅探：只嗅探文件头部这么多字节。
     *
     * <p>够用且快：二进制文件的头部就足以暴露；大文件不必全量扫描。
     */
    private static final int SNIFF_SAMPLE_BYTES = 64 * 1024;

    // LightRAG HTTP 客户端
    private final com.lightrag.easygraph.client.LightRagClient lightragClient;

    // 单例 workspace 名（解析路由是进程级的，workspace 只是隔离维度）
    private final String singleWorkspace;

    /**
     * 缓存快照 —— 唯一可变状态。
     *
     * <p>白名单与引擎矩阵打包在同一个不可变对象里，一次替换即可同时生效，
     * 从根上杜绝"两次调用读到不同快照"的撕裂读。
     */
    private volatile Snapshot snapshot;

    // 缓存有效期（毫秒）：远端成功取到白名单时用
    private final long cacheTtlMillis;

    // 兜底缓存有效期（毫秒）：远端不可用时用，比正常 TTL 短，LightRAG 恢复后能尽快切回
    private final long fallbackTtlMillis;

    /**
     * 不可变快照 —— 白名单与引擎矩阵的唯一载体。
     *
     * @param exts    受支持的后缀列表（带前导点）
     * @param engines 引擎名 → 该引擎支持的后缀列表
     * @param at      生成时刻（毫秒），用于算 TTL
     * @param fallback 是否为兜底快照（true 表示远端不可用，TTL 更短）
     */
    // record：不可变值对象，字段在构造后不可变，天然适合做"一次性替换"的快照
    public record Snapshot(List<String> exts, Map<String, List<String>> engines, long at, boolean fallback) {
    // record 体结束
    }

    /** 构造器：注入 LightRAG 客户端与 workspace 配置。 */
    // 构造器注入
    public SupportedFormatsService(
            // 参数：LightRAG HTTP 客户端
            com.lightrag.easygraph.client.LightRagClient lightragClient,
            // 参数：单例 workspace 名
            @Value("${lightrag.single-workspace:all_topics}") String singleWorkspace,
            // 参数：白名单缓存秒数（默认 60 秒）
            @Value("${lightrag.supported-formats-cache-seconds:60}") long cacheSeconds,
            // 参数：兜底缓存秒数（默认 15 秒）
            // 兜底 TTL 必须存在（不能是 0）：否则远端返回 200 但 supported_extensions
            // 为空时，每次上传请求都会重新打一次 LightRAG，一个批次 N 个文件 = N 次阻塞调用。
            // 15s 落在 10~30s 区间：既能压住放大，又能较快切回真实白名单。
            @Value("${lightrag.supported-formats-fallback-cache-seconds:15}") long fallbackSeconds) {
        // 保存客户端句柄
        this.lightragClient = lightragClient;
        // 保存 workspace 名
        this.singleWorkspace = singleWorkspace;
        // 缓存时长换算成毫秒；非正数表示不缓存（每次都问 LightRAG）
        this.cacheTtlMillis = cacheSeconds > 0 ? TimeUnit.SECONDS.toMillis(cacheSeconds) : 0L;
        // 兜底 TTL 换算成毫秒；同样支持非正数（=不缓存兜底，每次都问）
        this.fallbackTtlMillis = fallbackSeconds > 0 ? TimeUnit.SECONDS.toMillis(fallbackSeconds) : 0L;
    // 构造器方法体结束
    }

    /**
     * 取当前快照（白名单 + 引擎矩阵，同源）。
     *
     * <p>缓存仍新鲜时直接返回；过期时向 LightRAG 重新拉一次并整体替换。
     *
     * @return 不可变快照对象；拿不到远端时返回兜底快照
     */
    // 方法：快照查询（对外的唯一一致性入口）
    public Snapshot snapshot() {
    // 方法体开始
        // 先读一次 volatile 字段：拿到当前快照
        Snapshot s = this.snapshot;
        // 快照仍在有效期内 → 直接复用，不再打远端
        if (s != null && !isExpired(s)) {
        // if 体开始
            return s;
        // if 体结束
        }
        // 缓存已过期（或从未缓存）：重新拉一次远端并整体替换快照
        return refresh();
    // 方法体结束
    }

    /**
     * 取服务端实际支持的后缀白名单。
     *
     * @return 带前导点的后缀列表（如 {@code [".docx", ".pdf"]}）；拿不到时返回兜底清单
     */
    // 方法：白名单查询
    public List<String> supportedExtensions() {
    // 方法体开始
        // 直接取快照里的后缀字段：与引擎矩阵必然同源
        return snapshot().exts();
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
        // 直接取快照里的引擎字段：与后缀白名单必然同源
        return snapshot().engines();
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
        String suffix = suffixOf(filename);
        // 没后缀 → 不支持
        if (suffix.isEmpty()) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 在白名单里找
        return supportedExtensions().contains(suffix);
    // 方法体结束
    }

    /**
     * 这个后缀是不是"本来就是文本"的格式。
     *
     * <p>只有文本类格式才能安全地降级到 {@code /documents/text}（纯文本入口）：
     * 它们的字节按 UTF-8 解码后就是可读文本；二进制格式（PDF / Word / PPT /
     * Excel）解码后是乱码，降级上传等于把垃圾写进图谱。
     *
     * <p>本方法是后缀规则的<b>唯一事实源</b>：上传降级判定（IngestService）
     * 只调它，不再另写一份 {@code endsWith} 清单——那正是"清单漂移"的来源。
     *
     * @param filename 文件名（可含路径）
     * @return true 表示可以按纯文本降级
     */
    // 方法：文本类后缀判定（后缀事实源）
    public boolean isTextualFormat(String filename) {
    // 方法体开始
        // 没有文件名就当二进制处理（保守：宁可不降级）
        if (filename == null || filename.isBlank()) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 取后缀（带点、小写）
        String suffix = suffixOf(filename);
        // 无后缀 → 判为非文本
        if (suffix.isEmpty()) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 命中文本类后缀集合即为文本格式
        return TEXTUAL_EXTENSIONS.contains(suffix);
    // 方法体结束
    }

    /**
     * 内容嗅探：这份字节看起来是不是文本。
     *
     * <p>为什么要二次确认：后缀可以骗人。把一个 PDF 改名成 {@code .md}，
     * 光看后缀会以为它是文本，于是构造出一份"乱码降级载荷"塞进图谱。
     * 这里按两条硬信号判二进制：
     * <ol>
     *   <li>出现 NUL 字节（{@code 0x00}）——文本文件里几乎不会出现；</li>
     *   <li>UTF-8 宽松解码后 U+FFFD 替换字符占比过高，或控制字符占比过高。</li>
     * </ol>
     *
     * @param content 文件字节
     * @return true 表示看起来是可读文本
     */
    // 方法：内容嗅探（二进制二次确认）
    public boolean looksTextualContent(byte[] content) {
    // 方法体开始
        // 空内容没有可读性可言，判为非文本
        if (content == null || content.length == 0) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 只嗅探文件头部：够判断性质，又不用扫描整篇大文件
        byte[] sample = content.length > SNIFF_SAMPLE_BYTES
                // 超过上限就截取头部
                ? Arrays.copyOf(content, SNIFF_SAMPLE_BYTES)
                // 没超过就用全部
                : content;
        // NUL 字节是二进制最硬的信号：先扫一遍
        for (byte b : sample) {
        // for 体开始
            // 命中 NUL 立即判二进制
            if (b == 0) {
            // if 体开始
                return false;
            // if 体结束
            }
        // for 体结束
        }
        // 宽松解码：非法 UTF-8 序列会变成 U+FFFD 替换字符
        String text = new String(sample, StandardCharsets.UTF_8);
        // 解码后空串：不是可读文本
        if (text.isEmpty()) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 统计替换字符与控制字符个数
        int replacement = 0;
        // 替换字符计数
        int control = 0;
        // 控制字符计数
        for (int i = 0; i < text.length(); i++) {
        // for 体开始
            // 取当前字符
            char ch = text.charAt(i);
            // U+FFFD：解码失败的替换字符
            if (ch == '�') {
            // if 体开始
                replacement++;
            // if 体结束
            // 其余控制字符（制表 / 换行 / 回车 除外）也算二进制信号
            } else if (ch < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') {
            // if 体开始
                control++;
            // if 体结束
            }
        // for 体结束
        }
        // 替换字符占比过高 → 不是 UTF-8 文本
        if ((double) replacement / text.length() > MAX_REPLACEMENT_RATIO) {
        // if 体开始
            return false;
        // if 体结束
        }
        // 控制字符占比过高 → 不是文本
        return (double) control / text.length() <= MAX_CONTROL_RATIO;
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

    /**
     * 重新拉远端并整体替换快照。
     *
     * <p>无论成功、返回空、还是抛异常，最终都只写一个快照进去，
     * 读取方永远看到"后缀 + 引擎矩阵"同源的一份数据。
     */
    // 方法：刷新快照
    private Snapshot refresh() {
    // 方法体开始
        // try 包住远端调用：LightRAG 挂了不能连带把上传功能弄挂
        try {
        // try 体开始
            // 问 LightRAG 要白名单（阻塞等待，调用方在 HTTP 线程上）
            Map<String, Object> resp = lightragClient
                    .supportedFileTypes(lightragClient.baseUrl(), singleWorkspace)
                    // 10s 超时：LightRAG 假死时不设超时会把 Tomcat 工作线程无限期占住，
                    // 而这个调用在每个上传请求里都会发生
                    .timeout(Duration.ofSeconds(10))
                    // 阻塞等待结果
                    .block();
            // 变量声明结束
            // 解析出后缀数组
            List<String> exts = extractExtensions(resp);
            // 解析出引擎矩阵
            Map<String, List<String>> engines = extractEngines(resp);
            // 后缀为空说明响应不可用，走兜底
            if (exts.isEmpty()) {
            // if 体开始
                // 返回兜底快照（短 TTL 缓存）：否则每次上传都会打一次 LightRAG，
                // LightRAG 慢时形成放大攻击
                return fallbackSnapshot();
            // if 体结束
            }
            // 组装正式快照：后缀与引擎矩阵同源
            Snapshot fresh = new Snapshot(exts, engines, System.currentTimeMillis(), false);
            // 一次性替换整个快照（volatile 写）：读方要么看到旧的完整快照，要么看到新的完整快照
            this.snapshot = fresh;
            // 返回白名单
            return fresh;
        // try 体结束
        } catch (Exception e) {
        // catch 体开始
            // 打警告日志说明退回兜底（不是错误，只是降级）
            log.warn("[SupportedFormats] 取 LightRAG 白名单失败，退回兜底清单: {}", e.getMessage());
            // catch 体结束
            // 返回兜底快照
            return fallbackSnapshot();
        }
    // 方法体结束
    }

    /** 兜底快照（短 TTL）。 */
    // 方法：兜底快照
    private Snapshot fallbackSnapshot() {
    // 方法体开始
        // 组装兜底快照：后缀用兜底清单，引擎矩阵留空（远端不可用，拿不到真实矩阵）
        Snapshot fb = new Snapshot(FALLBACK_EXTENSIONS, Collections.emptyMap(),
                // 记录生成时刻
                System.currentTimeMillis(),
                // 标记为兜底快照 → 用更短的 TTL
                true);
        // 写入缓存：兜底也要有 TTL，否则每次上传都会打一次 LightRAG
        this.snapshot = fb;
        // 返回兜底快照
        return fb;
    // 方法体结束
    }

    /** 快照是否已过期。 */
    // 方法：快照有效性判定
    private boolean isExpired(Snapshot s) {
    // 方法体开始
        // 取本快照该用的 TTL：兜底快照用短 TTL，正式快照用正常 TTL
        long ttl = s.fallback() ? fallbackTtlMillis : cacheTtlMillis;
        // TTL 关闭（<=0）表示不缓存：永远视为过期
        if (ttl <= 0) {
        // if 体开始
            return true;
        // if 体结束
        }
        // 超过 TTL → 过期
        return System.currentTimeMillis() - s.at() >= ttl;
    // 方法体结束
    }

    /** 取文件名后缀（带点、小写；无后缀返回空串）。 */
    // 方法：后缀提取
    private static String suffixOf(String filename) {
    // 方法体开始
        // 统一小写做后缀判断，避免 .MD / .Txt 被误判
        String lower = filename.toLowerCase();
        // 从最后一个点开始截取
        int dot = lower.lastIndexOf('.');
        // 没有点 → 无后缀
        if (dot < 0) {
        // if 体开始
            return "";
        // if 体结束
        }
        // 截出后缀（含点）
        return lower.substring(dot);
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
            for (Object item : (List<String>) entry.getValue()) {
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
            out.put(entry.getKey(), Collections.unmodifiableList(suffixes));
        // for 体结束
        }
        // 返回结果
        return Collections.unmodifiableMap(out);
    // 方法体结束
    }
}
