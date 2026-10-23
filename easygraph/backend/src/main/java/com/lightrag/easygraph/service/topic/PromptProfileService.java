// 声明本类所属的包路径（topic 子包，负责主题级提示词管理）
package com.lightrag.easygraph.service.topic;

/*
 * ============================================================================
 * PromptProfileService —— 主题级"抽取提示词"（Extract Prompt）管理器（）
 * ============================================================================
 *
 * 【一句话】
 *   用户在"主题页"里编辑的那段抽取提示词，由本类负责：
 *     1) 存进数据库（topic.extract_prompt 列）；
 *     2) 落盘成 LightRAG 真正会去读的 YAML 文件；
 *     3) 在每篇文档上传前"激活"成当前 workspace 的提示词。
 *
 * ----------------------------------------------------------------------------
 * 【为什么要这么绕？—— 先看懂 LightRAG 到底读哪个文件】
 * ----------------------------------------------------------------------------
 * LightRAG（本仓库里的 Python fork）在 `operate.py` 的 `extract_entities()` 里，
 * 每次抽取前都会执行：
 *
 *     workspace = global_config["workspace"]          # 本部署固定 = all_topics
 *     prompt_profile = load_workspace_prompt_profile(workspace, use_json)
 *
 * 而 `prompt.py::load_workspace_prompt_profile()` 的查找顺序是：
 *
 *     PROMPT_DIR/entity_type/{workspace}.yml     ← 主题/工作区专属
 *     PROMPT_DIR/entity_type/_default.yml        ← 缺失时官方兜底
 *
 * 也就是说：**LightRAG 只认一个文件名**，就是 `{workspace}.yml`。
 * 本项目的 docker-compose.yml 把 lightrag 容器的 WORKSPACE 固定成
 * `all_topics`（详见 application.yml 的 lightrag.base-label 注释：是
 * "一张大图 + 壳负责切片"的架构），所以：
 *
 *     LightRAG 实际永远只读 PROMPT_DIR/entity_type/all_topics.yml
 *
 * 那"每个主题有自己的提示词"怎么实现？答案是**双文件 + 上传前激活**：
 *
 *   ① 归档文件：PROMPT_DIR/entity_type/{topicId}.yml
 *      —— 每个主题一份，永不互相覆盖。作用是"留档 / 用户回看 / 二次编辑"。
 *
 *   ② 激活文件：PROMPT_DIR/entity_type/{workspace}.yml（= all_topics.yml）
 *      —— LightRAG 真正读的那份。IngestService 在**每次上传文档之前**调用
 *         activateForTopic(topicId)，把该主题的归档文件内容复制到激活文件上。
 *
 * 这样虽然"物理上只能有一份生效"，但"逻辑上每篇文档用的都是它所属主题的提示词"，
 * 而且 topic_file.extract_prompt 会把当时的提示词正文快照存下来 —— 事后可追溯
 * "这篇文档当初是用哪版提示词抽的"。
 *
 * ----------------------------------------------------------------------------
 * 【改完立即生效吗？—— 是的，不需要重启】
 * ----------------------------------------------------------------------------
 * `load_workspace_prompt_profile()` 里有一个 mtime 缓存：
 *
 *     cached = _workspace_profile_mtime_cache.get(cache_key)
 *     if cached is not None and cached[0] == current_mtime:
 *         return cached[1]      # 文件没改 → 用缓存
 *     # 文件改了 → 重新读 + 校验 + 缓存
 *
 * 我们写文件时用"临时文件 + 原子 move"（见 writeAtomic），mtime 必然变化，
 * 所以 LightRAG 下一次抽取就会读到新内容。**全程不需要重启 lightrag 容器**，
 * 这是 相对 （改 prompt 就 restartContainer）的核心改进。
 *
 * ----------------------------------------------------------------------------
 * 【YAML 必须长什么样？】
 * ----------------------------------------------------------------------------
 * `prompt.py::load_entity_extraction_prompt_profile()` 只认三个字段：
 *
 *     entity_types_guidance: |          # 必填（非空字符串）：实体类型清单 + 分类规则
 *     entity_extraction_examples:       # text 模式必填（列表，每项一个字符串）
 *       - |
 *         entity{tuple_delimiter}<实体名>...
 *     entity_extraction_json_examples:  # json 模式必填（列表）
 *       - |
 *         { "entities": [...], "relationships": [...] }
 *
 * 注意 `ENTITY_EXTRACTION_USE_JSON` 这个环境变量：
 *   - = true  → 只校验 entity_extraction_json_examples
 *   - = false → 只校验 entity_extraction_examples
 * 本部署是 true（见 .env），llm-service 的抽取骨架**两个 examples 都写**，切换模式不会崩。
 *
 * 还有一个坑：text 模式的 examples 会被 `str.format(**ctx)` 渲染，
 * 里面的 `{tuple_delimiter}` / `{completion_delimiter}` 是**占位符**，
 * 必须原样保留（不能写成中文全角花括号），否则 .format 会抛 KeyError。
 * ============================================================================
 */

// 引入 Jackson 的 ObjectMapper（JSON 序列化/反序列化）
import com.fasterxml.jackson.databind.ObjectMapper;
// 引入 LLM 客户端（让 LLM 从主题描述提炼实体类型清单）
import com.lightrag.easygraph.client.LlmServiceClient;
// 引入子主题实体（读取子主题名列表）
import com.lightrag.easygraph.domain.SubTopic;
// 引入主题实体（读写主题提示词）
import com.lightrag.easygraph.domain.Topic;
// 引入 SLF4J Logger 接口
import org.slf4j.Logger;
// 引入 SLF4J LoggerFactory（按类名创建 Logger 实例）
import org.slf4j.LoggerFactory;
// 引入 Spring 的 @Value（从配置文件注入参数）
import org.springframework.beans.factory.annotation.Value;
// 引入 Spring 的 @Service（注册为业务层 Bean）
import org.springframework.stereotype.Service;

// 引入 IOException（文件读写异常）
import java.io.IOException;
// 引入 StandardCharsets（UTF-8 字符集常量）
import java.nio.charset.StandardCharsets;
// 引入 Files（文件读写工具类）
import java.nio.file.Files;
// 引入 Path（文件路径抽象）
import java.nio.file.Path;
// 引入 Paths（Path 工厂类）
import java.nio.file.Paths;
// 引入 StandardCopyOption（原子 move 操作选项）
import java.nio.file.StandardCopyOption;
// 引入 Instant（UTC 时间戳）
import java.time.Instant;
// 引入 LinkedHashMap（保持插入顺序的 Map）
import java.util.LinkedHashMap;
// 引入 Map（键值对接口）
import java.util.Map;

/**
 * 主题级抽取提示词的"读写 + 落盘 + 激活"。
 *
 * 依赖：
 *   - LlmServiceClient —— 主题创建时用 LLM 从 title/description 提炼实体类型清单
 *   - TopicService —— 读写 topic.extract_prompt 列
 *
 * 被谁调：
 *   - TopicController（GET/PUT /api/topics/{id}/extract_prompt，创建主题时 ensurePrompt）
 *   - IngestService（上传每篇文档前调 activateForTopic）
 */
// @Service：注册为 Spring 单例 Bean，供 Controller 依赖注入
@Service
// 声明公共类 PromptProfileService
public class PromptProfileService {
// 类体开始的花括号

    // 创建本类专属的 SLF4J Logger（static final：类级别唯一）
    private static final Logger log = LoggerFactory.getLogger(PromptProfileService.class);
    // 日志字段声明结束

    /** entity_types_json 的读写工具（与 AdminLogController 各自一份，互不依赖）。 */
    // 静态常量：Jackson ObjectMapper（线程安全，全局共享）
    private static final ObjectMapper JSON = new ObjectMapper();
    // 常量声明结束

    /**
     * LightRAG 的 PROMPT_DIR。
     *
     * 取值链路：Spring 配置 `lightrag.prompt.dir`
     *        → 环境变量 `LIGHTRAG_PROMPT_DIR`（docker-compose.yml 已注入）
     *        → 默认 `/var/lightrag/prompts`
     *
     * 这个目录在 docker-compose 里是 named volume `easygraph_prompts`，
     * lightrag 容器与 backend 容器**共同挂载**，所以 backend 写进去的东西
     * lightrag 立刻能读到（两个容器看到的是同一份文件）。
     */
    // 字段：LightRAG 提示词目录路径，@Value 从配置注入
    @Value("${lightrag.prompt.dir:${LIGHTRAG_PROMPT_DIR:/var/lightrag/prompts}}")
    // 提示词目录字段：归档版与"当前生效版" yml 都写在这个共享卷里，两个容器看到同一份文件
    private String promptDir;
    // 字段声明结束

    /**
     * LightRAG 的工作区名（= lightrag 容器环境变量 WORKSPACE）。
     *
     * 本部署固定 `all_topics`：所有文档都抽进同一张"大图"，
     * 主题/子主题的切分由壳层（Neo4j 额外 label）负责。
     *
     * 这个值决定了"激活文件"叫什么名字 —— 必须是 all_topics.yml，
     * 因为 lightrag 内部就是按 `{workspace}.yml` 拼文件名的。
     */
    // 字段：LightRAG 工作区名，@Value 从配置注入
    @Value("${lightrag.single-workspace:${LIGHTRAG_SINGLE_WORKSPACE:all_topics}}")
    // 工作区名：决定激活文件名（{workspace}.yml），必须与 LightRAG 容器的 WORKSPACE 完全一致
    private String workspace;
    // 字段声明结束

    // 依赖：llm-service 客户端（提示词骨架与渲染都在 Python 侧，Java 不持有提示词）
    private final LlmServiceClient llmService;
    // 字段声明结束
    // 依赖：主题服务（读写 topic 表）
    private final TopicService topicService;
    // 字段声明结束

    // 公共构造器：Spring 按参数类型自动注入依赖
    public PromptProfileService(LlmServiceClient llmService, TopicService topicService) {
    // 方法体开始
        // 保存 llm-service 客户端引用
        this.llmService = llmService;
        // 赋值语句结束
        // 保存主题服务引用
        this.topicService = topicService;
        // 赋值语句结束
    }
    // 构造器声明结束

    // ========================================================================
    // 一、对外主入口（Controller / IngestService 调用）
    // ========================================================================

    /**
     * 读取某主题"当前"的抽取提示词（完整 YAML 文本）。
     *
     * 查找顺序（保证前端"打开就有内容可编辑"）：
     *   1) 数据库 topic.extract_prompt（用户最后一次保存的版本，最权威）
     *   2) 归档文件 entity_type/{topicId}.yml（DB 被清空但文件还在时兜底）
     *   3) 返回 null —— 调用方决定是否向 llm-service 取骨架现场渲染一份
     *
     * @param topicId 主题 id
     * @return YAML 全文；三处都没有则为 null
     */
    // 公共方法：读取主题的抽取提示词（三级回退）
    public String readPrompt(String topicId) {
    // 方法体开始
        // 主题 id 为空则直接返回 null
        if (topicId == null || topicId.isBlank()) return null;
        // 防御语句结束

        // ---- 1) 数据库优先 ----
        // try 块：数据库读取异常兜底
        try {
        // try 体开始
            // 按主题 id 查询
            Topic t = topicService.findById(topicId);
            // 查询语句结束
            // 找到主题且 extract_prompt 非空则返回
            if (t != null && t.getExtractPrompt() != null && !t.getExtractPrompt().isBlank()) {
            // 判断语句开始
                return t.getExtractPrompt();
            // 返回语句结束
            }
            // if 语句结束
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：数据库异常
            // 记警告日志
            log.warn("[PromptProfile] 读库失败 topicId={}: {}", topicId, e.getMessage());
        // 日志语句结束
        }
        // try-catch 语句结束

        // ---- 2) 归档文件兜底 ----
        // 计算归档文件路径
        Path archive = archivePath(topicId);
        // 路径计算结束
        // 文件存在则读取
        if (archive != null && Files.isRegularFile(archive)) {
        // 判断语句开始
            // try 块：文件读取异常兜底
            try {
            // try 体开始
                // 按 UTF-8 读取文件内容
                return Files.readString(archive, StandardCharsets.UTF_8);
            // 返回语句结束
            } catch (IOException e) {
            // catch 体开始：IO 异常
                // 记警告日志
                log.warn("[PromptProfile] 读归档文件失败 {}: {}", archive, e.getMessage());
            // 日志语句结束
            }
            // try-catch 语句结束
        }
        // if 语句结束
        // 三处都没有则返回 null
        return null;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 保存某主题的抽取提示词，并立即"激活"（对后续抽取生效）。
     *
     * 做四件事：
     *   1) 把用户输入交给 llm-service 渲染成合法 YAML（用户只写一段中文说明时，
     *      由 Python 侧包进 `entity_types_guidance: |` 骨架）
     *   2) 写库 topic.extract_prompt（刷新页面能回显）
     *   3) 写归档文件 entity_type/{topicId}.yml（每主题独立留档）
     *   4) 写激活文件 entity_type/{workspace}.yml（LightRAG 真正读的那份）
     *
     * @param topicId 主题 id
     * @param raw     用户提交的文本（完整 YAML，或一段纯中文实体类型说明）
     * @return 实际落盘的规范化 YAML 全文
     */
    // 公共方法：保存提示词并激活（写库 + 归档 + 激活）
    public String savePrompt(String topicId, String raw) {
    // 方法体开始
        // 按主题 id 查询
        Topic t = topicService.findById(topicId);
        // 查询语句结束
        // 主题不存在则抛异常
        if (t == null) {
        // 判断语句开始
            throw new IllegalArgumentException("主题不存在: " + topicId);
        // 抛出语句结束
        }
        // if 语句结束

        // 1) 渲染（用户可能只贴了一段中文说明；填充与 YAML 校验都在 llm-service）
        //    - 含 entity_types_guidance 的视为完整模板，直接填占位符
        //    - 否则把这段文字当作"实体类型清单"塞进官方骨架
        String yml;
        if (raw != null && raw.contains("entity_types_guidance:")) {
            yml = renderWith(raw, t);
        } else {
            yml = renderWith(t == null ? null : t.getPromptTemplate(), t,
                    subTopicNames(topicId), raw);
        }
        // 渲染语句结束

        // 2) 写库
        // 设置规范化后的提示词
        t.setExtractPrompt(yml);
        // 赋值语句结束
        // 更新数据库
        topicService.update(t);
        // 更新语句结束

        // 3) 归档（每个主题一份，永不互相覆盖）
        // 原子写入归档文件
        writeAtomic(archivePath(topicId), yml);
        // 写入语句结束

        // 4) 激活（LightRAG 下一次抽取就读到它）
        // 原子写入激活文件
        writeAtomic(activePath(), yml);
        // 写入语句结束

        // 记录日志
        log.info("[PromptProfile] 主题 {} 的抽取提示词已保存并激活 -> {}", topicId, activePath());
        // 日志语句结束
        // 返回规范化后的 YAML
        return yml;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 把某主题的提示词"激活"为当前 workspace 的提示词（上传文档前调用）。
     *
     * 这是"每篇文档用自己主题提示词"的关键：
     *   IngestService 的抽取链路在真正 POST /documents/upload 之前调一次，
     *   于是该文档在 LightRAG 里就是按它所属主题的提示词抽取的。
     *
     * 幂等：主题没有自定义提示词时**什么都不做**（保持 all_topics.yml 现状），
     * 这样不会把别人刚设好的提示词误清掉。
     *
     * @param topicId 主题 id
     * @return 实际激活的 YAML 文本；没有可激活内容时返回 null
     */
    // 公共方法：激活主题提示词（上传文档前调用）
    public String activateForTopic(String topicId) {
    // 方法体开始
        // 读取主题提示词
        String yml = readPrompt(topicId);
        // 读取语句结束
        // 提示词为空则不激活
        if (yml == null || yml.isBlank()) {
        // 判断语句开始
            // 记录日志说明沿用当前
            log.info("[PromptProfile] 主题 {} 无自定义提示词，沿用当前 {}",
            // 日志参数换行续写
                    topicId, activeFileName());
            // 日志参数结束
            // 返回 null（未激活）
            return null;
        // 返回语句结束
        }
        // if 语句结束
        // 只写激活文件，不再回写库/归档（activate 是高频调用，尽量轻）
        writeAtomic(activePath(), yml);
        // 写入语句结束
        // 记录激活日志
        log.info("[PromptProfile] 已激活主题 {} 的抽取提示词 -> {}", topicId, activePath());
        // 日志语句结束
        // 返回激活的 YAML
        return yml;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 确保主题有一份可用的抽取提示词（创建主题时调用）。
     *
     * 流程：
     *   - 已有（DB 或归档文件）→ 直接返回，不打扰用户已编辑的内容
     *   - 没有 → 让 llm-service 从 title + description 提炼"实体类型清单"，
     *     再用它渲染 YAML，最后走 savePrompt 落库 + 落盘
     *
     * AI 失败会向上抛错（由调用方决定如何提示），不再用内置清单静默兜底。
     *
     * @return 最终生效的 YAML 文本
     */
    // 公共方法：确保主题有可用提示词（创建主题时调用）
    public String ensurePrompt(Topic t) {
    // 方法体开始
        // 主题或 id 为空则返回 null
        if (t == null || t.getId() == null) return null;
        // 防御语句结束

        // ---- 素材（实体类型 / 关系类型 / 抽取风格）只在第一次生成 ----
        // 生成之后由用户随时编辑（PUT /materials），这里不覆盖。
        // 判断是否需要生成素材
        boolean needMaterials = (t.getEntityTypes() == null || t.getEntityTypes().isBlank());
        // 判断语句结束

        // 读取已有提示词
        String existing = readPrompt(t.getId());
        // 读取语句结束
        // 不需要素材且已有提示词则直接返回
        if (!needMaterials && existing != null && !existing.isBlank()) {
        // 判断语句开始
            return existing;
        // 返回语句结束
        }
        // if 语句结束

        // 让 LLM 从 title + description 提炼本主题的实体类型清单
        // 调 LLM 提炼实体类型清单
        String guidance = suggestGuidance(t.getTitle(), t.getDescription());
        // LLM 调用结束
        // try 块：写入主题素材异常兜底
        try {
        // try 体开始
            // 需要素材则写入
            if (needMaterials) {
            // 判断语句开始
                // 设置实体类型
                t.setEntityTypes(guidance);
                // 赋值语句结束
                // 新建结构化本体 Map
                Map<String, Object> p = new LinkedHashMap<>();
                // Map 初始化结束
                // 写入实体类型列表
                p.put("entityTypes", splitTypeNames(guidance));
                // Map 赋值结束
                // 写入语言
                p.put("language", "中文");
                // Map 赋值结束
                // 序列化并写入 JSON
                t.setEntityTypesJson(toJson(p));
                // 赋值语句结束
            }
            // if 语句结束
            // 模板为空则向 llm-service 取官方骨架（提示词内容不在 Java 里）
            if (t.getPromptTemplate() == null || t.getPromptTemplate().isBlank()) {
            // 判断语句开始
                // 骨架文本由 llm-service 的 prompts/extraction_skeleton.yml 提供
                t.setPromptTemplate(skeleton());
            // 赋值语句结束
            }
            // if 语句结束
            // 刷新更新时间
            t.setUpdatedAt(Instant.now());
            // 赋值语句结束
            // 更新数据库
            topicService.update(t);
        // 更新语句结束
        } catch (Exception e) {
        // catch 体开始：写入异常
            // 记警告日志（不影响提示词生成）
            log.warn("[PromptProfile] 写入主题本体素材失败（不影响提示词生成）: {}", e.getMessage());
        // 日志语句结束
        }
        // try-catch 语句结束

        // 渲染主题提示词
        String yml = renderTopic(t, subTopicNames(t.getId()));
        // 渲染语句结束
        // try 块：保存提示词异常兜底
        try {
        // try 体开始
            // 保存提示词并激活
            return savePrompt(t.getId(), yml);
        // 返回语句结束
        } catch (Exception e) {
        // catch 体开始：保存异常
            // 记警告日志（不影响主题创建）
            log.warn("[PromptProfile] 初始化提示词失败（不影响主题创建）: {}", e.getMessage());
            // 返回渲染的 YAML（即使保存失败也能返回）
            return yml;
        // 返回语句结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /** 某主题的子主题名列表（读失败时返回空表，不阻断提示词生成）。 */
    // 私有方法：获取子主题名列表
    private java.util.List<String> subTopicNames(String topicId) {
    // 方法体开始
        // 新建结果列表
        java.util.List<String> names = new java.util.ArrayList<>();
        // 列表初始化结束
        // try 块：读取子主题异常兜底
        try {
        // try 体开始
            // 遍历子主题
            for (SubTopic st : topicService.findSubTopicsByTopicId(topicId)) {
            // 循环体开始
                // 名字非空则加入列表
                if (st.getName() != null && !st.getName().isBlank()) {
                // 判断语句开始
                    names.add(st.getName());
                // 添加语句结束
                }
                // if 语句结束
            // 循环体结束
            }
            // for 循环声明结束
        } catch (Exception e) {
        // catch 体开始：读取异常
            // 记警告日志
            log.warn("[PromptProfile] 读子主题失败 topicId={}: {}", topicId, e.getMessage());
        // 日志语句结束
        }
        // try-catch 语句结束
        // 返回子主题名列表
        return names;
    // 返回语句结束
    }
    // 方法体结束


    /**
     * 用某主题当前的模板 + 素材现场渲染一份成品（不落盘）。
     *
     * 前端"预览填充结果"用：用户改了实体类型，想先看看提示词长什么样，
     * 再决定要不要保存。真正的保存走 refreshPrompt()。
     */
    // 公共方法：渲染主题提示词（不落盘，仅预览）
    public String renderTopic(Topic t, java.util.List<String> subs) {
    // 方法体开始
        // 模板 + 主题素材一起交给 llm-service 渲染，Java 不再做占位符替换
        return renderWith(t == null ? null : t.getPromptTemplate(), t, subs);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 渲染抽取提示词：把模板与主题素材交给 llm-service。
     *
     * Java 只负责取数据（模板、子主题名、实体类型、关系偏好、风格），
     * 占位符替换、默认值兜底、YAML 合法性校验全部在 Python 侧完成。
     */
    private String renderWith(String template, Topic t) {
        // 子主题名：没有传时按主题 id 现查，保证渲染出的提示词包含最新子主题
        java.util.List<String> subs = (t == null || t.getId() == null)
                ? java.util.List.of() : subTopicNames(t.getId());
        return renderWith(template, t, subs);
    }

    // 渲染重载：显式传入子主题名列表，避免重复查库
    private String renderWith(String template, Topic t, java.util.List<String> subs) {
        return renderWith(template, t, subs, null);
    }

    /**
     * 渲染重载：可以覆盖实体类型清单。
     *
     * @param entityTypesOverride 非空时以它为准（用户在编辑器里直接贴了一段类型说明）
     */
    private String renderWith(String template, Topic t, java.util.List<String> subs,
                              String entityTypesOverride) {
        // 主题为空时给空值，llm-service 会用默认值兜底
        String title = t == null ? "" : t.getTitle();
        String desc = t == null ? "" : t.getDescription();
        // 实体类型清单：显式覆盖优先，否则走四级回退
        String entityTypes = (entityTypesOverride == null || entityTypesOverride.isBlank())
                ? resolveEntityTypes(t) : entityTypesOverride;
        // 结构化本体里的关系类型与抽取风格
        Map<String, Object> p = parseProfile(t == null ? null : t.getEntityTypesJson());
        // 调 llm-service：填充占位符 + 补 examples + 返回成品 YAML
        return llmService.renderExtraction(template, title, desc, subs,
                entityTypes, str(p.get("relationTypes")), str(p.get("extractionStyle")), "中文");
    }

    /**
     * 取抽取提示词骨架（内容在 llm-service 的 prompts/extraction_skeleton.yml）。
     */
    public String skeleton() {
        return llmService.extractionSkeleton();
    }

    /**
     * 取某主题"当前的实体类型清单"，三级回退。
     *
     *   1) topic.entity_types      —— V8 之后用户/LLM 敲定的素材（权威）
     *   2) entity_types_json.entityTypes —— 结构化本体里的兜底
     *   3) 旧版 extract_prompt 里的 entity_types_guidance 块 —— V8 之前的存量主题
     *   4) 都没有 → 返回空串，由 llm-service 用默认清单兜底
     *
     * 第 3 步是为了不把存量主题"降级"：V8 之前 LLM 提炼的物理类型写在成品
     * YAML 里，如果这里直接跳到第 4 步，用户会觉得自己的本体丢了。
     */
    // 公共方法：解析实体类型清单（三级回退）
    public String resolveEntityTypes(Topic t) {
    // 方法体开始
        // 主题为空则返回空串（由 llm-service 用默认清单兜底）
        if (t == null) return "";
        // 防御语句结束

        // 第一级：直接取 entity_types 字段
        String entityTypes = t.getEntityTypes();
        // 取出语句结束
        // 非空则返回
        if (entityTypes != null && !entityTypes.isBlank()) {
        // 判断语句开始
            return entityTypes.trim();
        // 返回语句结束
        }
        // if 语句结束
        // 第二级：从结构化本体解析
        String fromProfile = entityTypesFromProfile(parseProfile(t.getEntityTypesJson()));
        // 解析语句结束
        // 非空则返回
        if (fromProfile != null && !fromProfile.isBlank()) {
        // 判断语句开始
            return fromProfile;
        // 返回语句结束
        }
        // if 语句结束
        // 第三级：从旧版成品 YAML 提取
        String legacy = legacyGuidance(t.getExtractPrompt());
        // 提取语句结束
        // 非空则返回
        if (legacy != null && !legacy.isBlank()) {
        // 判断语句开始
            return legacy;
        // 返回语句结束
        }
        // if 语句结束
        // 四级都没有则返回空串：llm-service 渲染时会用内置默认清单
        return "";
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 主题的模板或素材变了之后，重新填充并落盘（对后续抽取立即生效）。
     *
     * 不重启 lightrag 容器：PromptProfileService 写的是
     * PROMPT_DIR/entity_type/all_topics.yml，LightRAG 的
     * load_workspace_prompt_profile() 每次抽取前按 mtime 比对，改了就重载。
     *
     * @return 填充完成后落盘的 YAML 全文
     */
    // 公共方法：刷新主题提示词（重新填充并落盘）
    public String refreshPrompt(String topicId) {
    // 方法体开始
        // 查询主题
        Topic t = topicService.findById(topicId);
        // 查询语句结束
        // 主题不存在则抛异常
        if (t == null) {
        // 判断语句开始
            throw new IllegalArgumentException("主题不存在: " + topicId);
        // 抛异常语句结束
        }
        // if 语句结束
        // 渲染主题提示词
        String yml = renderTopic(t, subTopicNames(topicId));
        // 渲染语句结束
        // 落库 + 归档 + 激活三步走（savePrompt 已包含）
        return savePrompt(topicId, yml);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 保存"占位符素材"（实体类型 / 关系类型 / 抽取风格），并自动重新填充落盘。
     *
     * 这是"用户与 LLM 配合敲定主题本体"的落地点：
     * 前端把用户编辑（或 LLM 生成）的实体类型清单提交到这里，
     * 存进 topic.entity_types / topic.entity_types_json，
     * 随后 refreshPrompt() 用它们填模板 → 写 all_topics.yml。
     *
     * @param topicId       主题 id
     * @param entityTypes   实体类型清单正文（可空 = 沿用现有）
     * @param relationTypes 关系类型偏好（可空 = 沿用现有）
     * @param style         抽取风格（可空 = 沿用现有）
     * @param language      输出语言（可空 = 中文）
     * @return { yml: 填充后的成品, profile: 存下的结构化本体 }
     */
    // 公共方法：保存主题素材（实体类型/关系类型/抽取风格）
    public Map<String, Object> saveMaterials(String topicId, String entityTypes,
    // 参数列表换行续写
                                             String relationTypes, String style, String language) {
    // 参数列表结束，方法体开始
        // 查询主题
        Topic t = topicService.findById(topicId);
        // 查询语句结束
        // 主题不存在则抛异常
        if (t == null) {
        // 判断语句开始
            throw new IllegalArgumentException("主题不存在: " + topicId);
        // 抛异常语句结束
        }
        // if 语句结束
        // 解析结构化本体
        Map<String, Object> p = parseProfile(t.getEntityTypesJson());
        // 解析语句结束
        // 实体类型非空则更新
        if (entityTypes != null && !entityTypes.isBlank()) {
        // 判断语句开始
            t.setEntityTypes(entityTypes.trim());
        // 赋值语句结束
        }
        // if 语句结束
        // 关系类型非空则更新
        if (relationTypes != null && !relationTypes.isBlank()) {
        // 判断语句开始
            p.put("relationTypes", relationTypes.trim());
        // Map 赋值结束
        }
        // if 语句结束
        // 抽取风格非空则更新
        if (style != null && !style.isBlank()) {
        // 判断语句开始
            p.put("extractionStyle", style.trim());
        // Map 赋值结束
        }
        // if 语句结束
        // 设置语言（空则默认中文）
        p.put("language", (language == null || language.isBlank()) ? "中文" : language.trim());
        // Map 赋值结束
        // 序列化并写入 JSON
        t.setEntityTypesJson(toJson(p));
        // 赋值语句结束
        // 刷新更新时间
        t.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 更新数据库
        topicService.update(t);
        // 更新语句结束
        // 刷新提示词
        String yml = refreshPrompt(topicId);
        // 刷新语句结束
        // 构建返回结果
        Map<String, Object> resp = new LinkedHashMap<>();
        // Map 初始化结束
        // 放入成品 YAML
        resp.put("yml", yml);
        // Map 赋值结束
        // 放入结构化本体
        resp.put("profile", p);
        // Map 赋值结束
        // 返回结果
        return resp;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 保存"模板骨架"（用户自定义带占位符的模板），并重新填充落盘。
     *
     * 若用户提交的模板里漏了某个必需键，llm-service 渲染时会补齐 examples，
     * 避免 LightRAG 侧抛 ValueError 让整次抽取失败。
     */
    // 公共方法：保存模板骨架（用户自定义模板）
    public String saveTemplate(String topicId, String template) {
    // 方法体开始
        // 查询主题
        Topic t = topicService.findById(topicId);
        // 查询语句结束
        // 主题不存在则抛异常
        if (t == null) {
        // 判断语句开始
            throw new IllegalArgumentException("主题不存在: " + topicId);
        // 抛异常语句结束
        }
        // if 语句结束
        // 模板为空则向 llm-service 取官方骨架
        String tpl = (template == null || template.isBlank()) ? skeleton() : template;
        // 模板选择语句结束
        // 设置模板
        t.setPromptTemplate(tpl);
        // 赋值语句结束
        // 刷新更新时间
        t.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 更新数据库
        topicService.update(t);
        // 更新语句结束
        // 刷新提示词并返回
        return refreshPrompt(topicId);
    // 返回语句结束
    }
    // 方法体结束


    // ========================================================================
    // 三、LLM：从主题描述提炼实体类型清单
    // ========================================================================

    /**
     * 让 LLM 根据主题名 + 描述，产出"该领域应该关注哪些实体类型"的中文清单。
     *
     * 提示词在 llm-service 的 prompts/suggest_entity_types.txt；
     * 这里只转发数据，失败直接抛错（不静默用兜底清单，避免掩盖 AI 服务故障）。
     */
    // 公共方法：让 LLM 提炼实体类型清单
    public String suggestGuidance(String title, String description) {
        // 空结果由 llm-service 视为上游故障抛错，这里不再做本地兜底
        return llmService.suggestEntityTypes(title, description);
    }
    // 方法体结束

    // ========================================================================
    // 四、文件路径与原子写
    // ========================================================================

    /** 归档文件：PROMPT_DIR/entity_type/{topicId}.yml —— 每个主题一份。 */
    // 私有方法：获取归档文件路径
    private Path archivePath(String topicId) {
    // 方法体开始
        // topicId 由 ASSIGN_UUID 生成（32 位十六进制），天然不含路径分隔符。
        // 这里仍做一次防御性校验：LightRAG 的 sandbox 只接受"裸文件名"，
        // 带 `/`、`\`、`..` 的文件名会被拒绝加载。
        // 校验 topicId 合法性
        if (topicId == null || topicId.isBlank()
        // 判断语句续写
                || topicId.contains("/") || topicId.contains("\\") || topicId.contains("..")) {
        // 判断语句结束
            // 记警告日志
            log.warn("[PromptProfile] 非法 topicId，跳过归档文件: {}", topicId);
            // 日志语句结束
            // 返回 null
            return null;
        // 返回语句结束
        }
        // if 语句结束
        // 构建归档文件路径
        return Paths.get(promptDir, "entity_type", topicId + ".yml");
    // 返回语句结束
    }
    // 方法体结束

    /** 激活文件：PROMPT_DIR/entity_type/{workspace}.yml —— LightRAG 唯一会读的那份。 */
    // 私有方法：获取激活文件路径
    private Path activePath() {
    // 方法体开始
        // 构建激活文件路径
        return Paths.get(promptDir, "entity_type", workspace + ".yml");
    // 返回语句结束
    }
    // 方法体结束

    /** 激活文件的文件名（日志用）。 */
    // 私有方法：获取激活文件名
    private String activeFileName() {
    // 方法体开始
        // 返回工作区 + .yml
        return workspace + ".yml";
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 原子写：先写同目录临时文件，再 `Files.move(..., ATOMIC_MOVE)` 覆盖目标。
     *
     * 为什么要原子写？
     *   LightRAG 可能在任意时刻 stat/读取这个文件。如果直接
     *   `Files.writeString(target)`，写一半时被读到 → YAML 解析失败 →
     *   该次抽取直接抛异常。原子 move 保证"读到的要么是旧版，要么是新版"。
     *
     * 为什么不会破坏 mtime 缓存？
     *   move 后目标文件的 mtime = 临时文件写入时刻（最新），
     *   `load_workspace_prompt_profile()` 比对 mtime 发现变了 → 重新加载。
     */
    // 私有方法：原子写入文件
    private void writeAtomic(Path target, String content) {
    // 方法体开始
        // 目标为空则直接返回
        if (target == null) return;
        // 返回语句结束
        // try 块：文件写入异常兜底
        try {
        // try 体开始
            // 创建父目录
            Files.createDirectories(target.getParent());
            // 创建语句结束
            // 构建临时文件路径
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            // 构建语句结束
            // 写入临时文件
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            // 写入语句结束
            // try 块：原子移动异常兜底
            try {
            // try 体开始
                // 原子移动临时文件到目标
                Files.move(tmp, target,
                // move 参数换行续写
                        StandardCopyOption.REPLACE_EXISTING,
                        // 替换已存在文件
                        StandardCopyOption.ATOMIC_MOVE);
                // 原子移动选项
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            // catch 体开始：原子移动不支持
                // 某些文件系统（含部分 Docker Desktop bind mount）不支持原子 move
                // 降级为普通移动
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                // 移动语句结束
            }
            // try-catch 语句结束
            // 记录写入日志
            log.info("[PromptProfile] 写入 {}", target.toAbsolutePath());
            // 日志语句结束
        } catch (IOException e) {
        // catch 体开始：IO 异常
            // 落盘失败要抛出去：调用方（savePrompt）需要知道"用户以为保存了其实没生效"
            throw new RuntimeException("写入抽取提示词失败: " + target + " — " + e.getMessage(), e);
        // 抛异常语句结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    // ========================================================================
    // 五、小工具
    // ========================================================================

    /** 取字符串（null → 空串）。 */
    // 私有静态方法：对象转字符串
    private static String str(Object v) {
    // 方法体开始
        // null 则返回空串，否则转字符串
        return v == null ? "" : String.valueOf(v);
    // 返回语句结束
    }
    // 方法体结束

    /** 解析 topic.entity_types_json（非法 JSON 时返回空表，不抛异常）。 */
    // 私有静态方法：解析 JSON 为 Map
    private static Map<String, Object> parseProfile(String json) {
    // 方法体开始
        // 新建结果 Map
        Map<String, Object> out = new LinkedHashMap<>();
        // Map 初始化结束
        // JSON 为空则返回空 Map
        if (json == null || json.isBlank()) return out;
        // 返回语句结束
        // try 块：JSON 解析异常兜底
        try {
        // try 体开始
            // 解析 JSON 为 Map
            Object o = JSON.readValue(json, Map.class);
            // 解析语句结束
            // 判断解析结果是否为 Map
            if (o instanceof Map<?, ?> m) {
            // 判断语句开始
                // 遍历 Map 条目
                for (Map.Entry<?, ?> e : m.entrySet()) {
                // 循环体开始
                    // 复制到结果 Map
                    out.put(String.valueOf(e.getKey()), e.getValue());
                    // Map 赋值结束
                }
                // 循环体结束
            }
            // if 语句结束
        } catch (Exception e) {
        // catch 体开始：解析异常
            // 记警告日志
            log.warn("[PromptProfile] 解析 entity_types_json 失败，按空处理: {}", e.getMessage());
            // 日志语句结束
        }
        // try-catch 语句结束
        // 返回解析结果
        return out;
    // 返回语句结束
    }
    // 方法体结束

    // 私有静态方法：对象转 JSON 字符串
    private static String toJson(Object o) {
    // 方法体开始
        // try 块：序列化异常兜底
        try {
        // try 体开始
            // 序列化为 JSON
            return JSON.writeValueAsString(o);
        // 返回语句结束
        } catch (Exception e) {
        // catch 体开始：序列化异常
            // 返回空 JSON 对象
            return "{}";
        // 返回语句结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /**
     * 从结构化本体里取出实体类型清单文本。
     *
     * 存量数据（V8 迁移之前创建的主题）entity_types 可能为空，
     * 但 entity_types_json 里已经有 LLM 写的类型 —— 这里做一次兜底，
     * 免得老主题的提示词只剩通用清单。
     */
    // 私有静态方法：从结构化本体提取实体类型清单
    @SuppressWarnings("unchecked")
    // 方法签名：从本体 Map 里尝试取 entityTypes，取不到返回空串由上层走默认清单
    private static String entityTypesFromProfile(Map<String, Object> p) {
    // 方法体开始
        // 取出 entityTypes 字段
        Object v = p.get("entityTypes");
        // 取出语句结束
        // entityTypes 是 List 则拼接成文本
        if (v instanceof java.util.List<?> list && !list.isEmpty()) {
        // 判断语句开始
            // 新建 StringBuilder
            StringBuilder sb = new StringBuilder();
            // 初始化语句结束
            // 遍历列表
            for (Object o : list) {
            // 循环体开始
                // 拼接每项（带 - 前缀）
                sb.append("- ").append(String.valueOf(o)).append('\n');
                // 拼接语句结束
            }
            // 循环体结束
            // 返回拼接结果
            return sb.toString().trim();
        // 返回语句结束
        }
        // if 语句结束
        // entityTypes 是 String 则直接返回
        if (v instanceof String s && !s.isBlank()) {
        // 判断语句开始
            return s;
        // 返回语句结束
        }
        // if 语句结束
        // 否则返回 null
        return null;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 把「- 类型名：说明」这样的多行清单拆成类型名数组（存进 profile 方便前端渲染标签）。
     *
     * 容忍各种写法：`- 人物：真实的人`、`- 人物`、`人物：xxx`。
     * 拆不出来就整行原样返回（宁可存原文，也不要静默丢内容）。
     */
    // 私有静态方法：拆分类型名列表
    private static java.util.List<String> splitTypeNames(String guidance) {
    // 方法体开始
        // 新建结果列表
        java.util.List<String> out = new java.util.ArrayList<>();
        // 列表初始化结束
        // 输入为空则返回空列表
        if (guidance == null || guidance.isBlank()) return out;
        // 返回语句结束
        // 遍历每一行
        for (String rawLine : guidance.replace("\r\n", "\n").split("\n")) {
        // 循环体开始
            // 去除首尾空格
            String line = rawLine.trim();
            // trim 语句结束
            // 空行则跳过
            if (line.isEmpty()) continue;
            // continue 语句结束
            // 去除列表符号
            if (line.startsWith("-") || line.startsWith("•") || line.startsWith("*")) {
            // 判断语句开始
                // 去除首字符并 trim
                line = line.substring(1).trim();
                // substring 语句结束
            }
            // if 语句结束
            // 去除列表符号后为空则跳过
            if (line.isEmpty()) continue;
            // continue 语句结束
            // 查找中文冒号位置
            int colon = line.indexOf('：');
            // 查找语句结束
            // 没有中文冒号则查找英文冒号
            if (colon < 0) colon = line.indexOf(':');
            // 查找语句结束
            // 有冒号则截取冒号前部分
            if (colon > 0) line = line.substring(0, colon).trim();
            // substring 语句结束
            // 非空则加入结果列表
            if (!line.isEmpty()) out.add(line);
            // 添加语句结束
        }
        // 循环体结束
        // 返回类型名列表
        return out;
    // 返回语句结束
    }
    // 方法体结束

    // 方法体结束

    /**
     * 从旧版成品 YAML 的 `entity_types_guidance: |` 块里抠出类型清单。
     *
     * V8 之前提示词是"一整块写死的 guidance"，类型清单混在指令句里。
     * 这里只做一件事：把这个块标量的正文整体取出来当素材用 ——
     * 宁可多带几句旧指令，也不要把用户已有的本体丢掉。
     *
     * @return 块正文；找不到该键或块为空时返回 null
     */
    // 私有静态方法：从旧版 YAML 提取类型清单
    private static String legacyGuidance(String yml) {
    // 方法体开始
        // YAML 为空则返回 null
        if (yml == null || yml.isBlank()) return null;
        // 返回语句结束
        // 统一换行符并按行分割
        String[] lines = yml.replace("\r\n", "\n").split("\n", -1);
        // 分割语句结束
        // 记录 guidance 块起始行
        int start = -1;
        // 初始化语句结束
        // 遍历行查找 guidance 键
        for (int i = 0; i < lines.length; i++) {
        // 循环体开始
            // 找到 guidance 键则记录下一行
            if (lines[i].startsWith("entity_types_guidance:")) {
            // 判断语句开始
                start = i + 1;
                // 赋值语句结束
                break;
                // 跳出循环
            }
            // if 语句结束
        }
        // 循环体结束
        // 未找到或超出范围则返回 null
        if (start < 0 || start >= lines.length) return null;
        // 返回语句结束

        // 块标量的正文 = 紧跟着的、缩进大于 0 的行（遇到下一个顶层键就停）
        StringBuilder sb = new StringBuilder();
        // 初始化语句结束
        // 从起始行开始遍历
        for (int i = start; i < lines.length; i++) {
        // 循环体开始
            // 取出当前行
            String line = lines[i];
            // 取出语句结束
            // 空行则保留换行
            if (line.isBlank()) {
            // 判断语句开始
                sb.append('\n');
                // 添加语句结束
                continue;
                // 跳过本次循环
            }
            // if 语句结束
            // 顶层键（非缩进）则停止
            if (!Character.isWhitespace(line.charAt(0))) break;
            // 跳出循环
            // 去除前导缩进并添加
            sb.append(line.stripLeading()).append('\n');
            // 添加语句结束
        }
        // 循环体结束
        // trim 结果
        String body = sb.toString().trim();
        // trim 语句结束
        // 块为空则返回 null
        if (body.isEmpty()) return null;
        // 返回语句结束

        // 旧块里通常既有「- 类型：说明」清单，也有「抽取要求：1)…」这类指令句。
        // 类型清单才是我们要的素材，指令句由新模板承载 —— 有清单就只取清单。
        StringBuilder bullets = new StringBuilder();
        // 初始化语句结束
        // 统计列表项数量
        int n = 0;
        // 初始化语句结束
        // 遍历块内容提取列表项
        for (String line : body.split("\n")) {
        // 循环体开始
            // trim 行
            String s = line.trim();
            // trim 语句结束
            // 列表项则加入结果
            if (s.startsWith("- ") || s.startsWith("• ") || s.startsWith("* ")) {
            // 判断语句开始
                bullets.append(s).append('\n');
                // 添加语句结束
                n++;
                // 计数语句结束
            }
            // if 语句结束
        }
        // 循环体结束
        // 列表项≥2 则返回清单，否则返回整块
        return n >= 2 ? bullets.toString().trim() : body;
    // 返回语句结束
    }
    // 方法体结束
}
