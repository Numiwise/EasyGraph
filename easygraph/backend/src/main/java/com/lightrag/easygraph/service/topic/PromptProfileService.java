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
 * 本部署是 true（见 .env），但 buildYml() **两个都写**，这样切换模式不会崩。
 *
 * 还有一个坑：text 模式的 examples 会被 `str.format(**ctx)` 渲染，
 * 里面的 `{tuple_delimiter}` / `{completion_delimiter}` 是**占位符**，
 * 必须原样保留（不能写成中文全角花括号），否则 .format 会抛 KeyError。
 * ============================================================================
 */

// 引入 Jackson 的 ObjectMapper（JSON 序列化/反序列化）
import com.fasterxml.jackson.databind.ObjectMapper;
// 引入 LLM 客户端（让 LLM 从主题描述提炼实体类型清单）
import com.lightrag.easygraph.client.LlmClient;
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
 *   - LlmClient    —— 主题创建时用 LLM 从 title/description 提炼实体类型清单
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

    // 依赖：LLM 客户端（final 保证构造后不可变）
    private final LlmClient llmClient;
    // 字段声明结束
    // 依赖：主题服务（读写 topic 表）
    private final TopicService topicService;
    // 字段声明结束

    // 公共构造器：Spring 按参数类型自动注入依赖
    public PromptProfileService(LlmClient llmClient, TopicService topicService) {
    // 方法体开始
        // 保存 LLM 客户端引用
        this.llmClient = llmClient;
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
     *   3) 返回 null —— 调用方决定是否用 buildYml() 现场造一份默认值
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
     *   1) 把用户输入规范成合法 YAML（如果用户只写了一段中文说明，自动包成
     *      `entity_types_guidance: |` 结构 —— 见 normalizeToYml）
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

        // 1) 规范化（用户可能只贴了一段中文说明）
        // 规范化用户输入为合法 YAML
        String yml = normalizeToYml(raw, t.getTitle(), t.getDescription());
        // 规范化语句结束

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
     *   - 没有 → 让 LLM 从 title + description 提炼"实体类型清单"，拼成 YAML，
     *     再走 savePrompt 落库 + 落盘
     *
     * LLM 失败不影响主题创建：回落到内置的中文通用类型清单。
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
            // 模板为空则使用官方模板
            if (t.getPromptTemplate() == null || t.getPromptTemplate().isBlank()) {
            // 判断语句开始
                // 设置官方模板
                t.setPromptTemplate(officialTemplate());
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

    // ========================================================================
    // 二、模板（骨架）+ 占位符填充
    // ------------------------------------------------------------------------
    // 用户需求原文：
    //   "关于主题抽取 prompt，应该按照 lightrag 官方示例改写，然后又占位符，
    //    这些占位符是根据主题填。主题的信息是创建时保存的，用户与 LLM 配合
    //    下得到的，如子主题、实体类型等。用到 prompt 时就注入到占位符，再找 LLM。"
    //
    // 拆成两个阶段：
    //   ① 骨架（officialTemplate）—— 照抄 LightRAG 官方
    //      prompts/samples/entity_type_prompt.sample.yml 的三段式结构，
    //      唯一的差别是 guidance 段里写 {{...}} 而不是写死的类型清单。
    //   ② 填充（fillPlaceholders）—— 把主题的本体（子主题 / 实体类型 /
    //      关系类型 / 抽取风格）替换进占位符，产出 LightRAG 真正读的成品。
    //
    // 为什么占位符用双花括号 {{x}} 而不是单花括号 {x}？
    //   LightRAG 在 text 模式下会对 entity_extraction_examples 做
    //   `str.format(**ctx)`（见 operate.py）。单花括号会被 format 吃掉，
    //   双花括号虽然会被 format 还原成单花括号，但我们**填充发生在
    //   写盘之前**，落盘时占位符早已被替换成真实内容，因此不会与 format 冲突。
    //   LightRAG 自己的 {tuple_delimiter} / {completion_delimiter} 保持单花括号，
    //   原样透传给 format —— 这点绝对不能动。
    // ========================================================================

    /**
     * 主题级抽取提示词的骨架模板（带占位符）。
     *
     * 结构逐行对齐 LightRAG 官方 `prompts/samples/entity_type_prompt.sample.yml`，
     * 保证 `load_entity_extraction_prompt_profile()` 的三个键都能通过校验：
     *   - entity_types_guidance           必填（非空字符串）
     *   - entity_extraction_examples      text 模式必填
     *   - entity_extraction_json_examples json 模式必填（本部署 ENTITY_EXTRACTION_USE_JSON=true）
     *
     * 占位符清单：
     *   {{topic_title}}       主题名
     *   {{topic_description}} 主题描述
     *   {{entity_types}}      实体类型清单（本主题的本体，核心）
     *   {{sub_topics}}        子主题列表
     *   {{relation_types}}    关系类型偏好
     *   {{extraction_style}}  抽取风格（学术 / 通俗 / 纪实 …）
     *   {{language}}          输出语言
     */
    // 公共方法：返回官方模板骨架（带占位符）
    public String officialTemplate() {
    // 方法体开始
        // 返回 YAML 骨架：逐行字符串拼接（每行单独一行，便于逐行写注释讲解；最终文本与原文本块逐字节一致）
        return
                // 顶部说明分隔线
                "# ============================================================================\n" +
                // 模板标题：说明这是"骨架、未填充"版本
                "# EasyGraph 主题抽取提示词模板（骨架，未填充）\n" +
                // 占位符清单第一行
                "# 可用占位符（双花括号包裹）：topic_title / topic_description /\n" +
                // 占位符清单续行
                "#   entity_types / sub_topics / relation_types / extraction_style / language\n" +
                // 说明这份骨架的填充者与落盘目标
                "# 由 PromptProfileService 在每次使用时按主题填充后落盘给 LightRAG。\n" +
                // 底部说明分隔线
                "# ============================================================================\n" +
                // 空行：YAML 顶层键之间留白
                "\n" +
                // guidance 块标量键：LightRAG 校验的必填字段之一
                "entity_types_guidance: |\n" +
                // 一句话交代抽取任务
                "  你正在为一个知识图谱专题抽取实体与关系。\n" +
                // 空行：分隔任务说明与专题信息
                "\n" +
                // 小标题：本专题信息段
                "  ---本专题---\n" +
                // 注入主题名（{{topic_title}} 由 fillPlaceholders 替换）
                "  主题名称：{{topic_title}}\n" +
                // 注入主题描述
                "  主题描述：{{topic_description}}\n" +
                // 注入子主题名列表
                "  覆盖的子主题：{{sub_topics}}\n" +
                // 空行：分隔专题信息与实体类型段
                "\n" +
                // 小标题：实体类型段
                "  ---实体类型---\n" +
                // 给出归类规则，并约定兜底类型「其他」
                "  请从文本中识别实体，并用下列类型之一归类；若都不合适，使用「其他」。\n" +
                // 空行：让类型清单独立成段
                "\n" +
                // 实体类型清单占位符（顶格：清单本身按块级文本插入）
                "{{entity_types}}\n" +
                // 小标题：关系偏好段
                "  ---关系偏好---\n" +
                // 关系类型偏好占位符
                "{{relation_types}}\n" +
                // 小标题：抽取要求段
                "  ---抽取要求---\n" +
                // 要求 1：实体名保持原文，避免 LLM 改写导致实体对不上
                "  1) 实体名必须使用文本中的原始表述（不要改写、不要翻译、不要补全）；\n" +
                // 要求 2：描述语言由 {{language}} 决定，并规定描述要写清什么
                "  2) 实体描述用{{language}}，说明它在文本中\"是什么、有什么关键属性、处于什么位置\"；\n" +
                // 要求 3：只抽显式出现的内容，抑制模型幻觉
                "  3) 只抽取文本中明确出现的实体与关系，不要凭空补充常识；\n" +
                // 要求 4：多实体句拆成二元关系，保证图结构规整
                "  4) 一句话里若涉及三个及以上实体，拆成多条二元关系分别输出。\n" +
                // 抽取风格占位符（学术 / 通俗 / 纪实 …）
                "  抽取风格：{{extraction_style}}\n" +
                // 空行：分隔 guidance 与 text 模式示例
                "\n" +
                // text 模式示例键：ENTITY_EXTRACTION_USE_JSON=false 时校验此段
                "entity_extraction_examples:\n" +
                // 块标量起始标记
                "  - |\n" +
                // 实体行示例；单花括号是 LightRAG 的 format 占位符，必须原样保留
                "    entity{tuple_delimiter}<实体名>{tuple_delimiter}<实体类型>{tuple_delimiter}<实体描述>\n" +
                // 关系行示例，字段顺序与 LightRAG 解析器一致
                "    relation{tuple_delimiter}<源实体>{tuple_delimiter}<目标实体>{tuple_delimiter}<关系关键词>{tuple_delimiter}<关系描述>\n" +
                // 完成符：告知 LightRAG 本次输出结束
                "    {completion_delimiter}\n" +
                // 空行：分隔 text 与 json 模式示例
                "\n" +
                // json 模式示例键：本部署 USE_JSON=true 时校验此段
                "entity_extraction_json_examples:\n" +
                // 块标量起始标记
                "  - |\n" +
                // JSON 对象开始
                "    {\n" +
                // entities 数组开始
                "      \"entities\": [\n" +
                // 第一个实体对象开始
                "        {\n" +
                // 实体名字段
                "          \"name\": \"<实体名>\",\n" +
                // 实体类型字段
                "          \"type\": \"<实体类型>\",\n" +
                // 实体描述字段
                "          \"description\": \"<实体描述：含来源、属性、关键事实>\"\n" +
                // 第一个实体对象结束
                "        },\n" +
                // 第二个实体对象开始
                "        {\n" +
                // 相关实体名字段
                "          \"name\": \"<相关实体名>\",\n" +
                // 相关实体类型字段
                "          \"type\": \"<相关实体类型>\",\n" +
                // 相关实体描述字段
                "          \"description\": \"<相关实体描述>\"\n" +
                // 第二个实体对象结束
                "        }\n" +
                // entities 数组结束
                "      ],\n" +
                // relationships 数组开始
                "      \"relationships\": [\n" +
                // 关系对象开始
                "        {\n" +
                // 关系起点字段
                "          \"source\": \"<实体名>\",\n" +
                // 关系终点字段
                "          \"target\": \"<相关实体名>\",\n" +
                // 关系关键词字段
                "          \"keywords\": \"<关系关键词，逗号分隔>\",\n" +
                // 关系描述字段
                "          \"description\": \"<关系描述：说明两实体如何关联，含依据>\"\n" +
                // 关系对象结束
                "        }\n" +
                // relationships 数组结束
                "      ]\n" +
                // JSON 对象结束；末尾换行供 YAML 块标量收尾
                "    }\n";
    // return 语句结束
    }
    // 方法体结束

    /**
     * 把骨架模板里的占位符替换成主题的真实内容。
     *
     * 这是"提示词注入占位符"的唯一入口：LightRAG 只认识填充后的成品，
     * 它从不解析 {{...}}，因此填充必须发生在写盘之前。
     *
     * 幂等：模板里没有某个占位符就跳过（不报错），
     * 这样用户可以自由裁剪模板，不会因为少一个占位符而 500。
     *
     * @param template 骨架模板（可为空 → 用 officialTemplate()）
     * @param title    主题名
     * @param desc     主题描述
     * @param subs     子主题名列表（可为空）
     * @param entityTypes  实体类型清单正文（可为空 → 用 defaultGuidance()）
     * @param relationTypes 关系类型偏好（可为空）
     * @param style    抽取风格（可为空）
     * @return 填充完成的 YAML 成品
     */
    // 公共方法：填充模板占位符
    public String fillPlaceholders(String template, String title, String desc,
    // 参数列表换行续写
                                   java.util.List<String> subs,
                                   // 参数：实体类型清单正文（本主题的本体，决定抽取粒度）
                                   String entityTypes, String relationTypes, String style) {
    // 参数列表结束，方法体开始
        // 模板为空则使用官方模板
        String tpl = (template == null || template.isBlank()) ? officialTemplate() : template;
        // 模板选择语句结束

        // 子主题文本：空列表时用占位说明
        String subText = (subs == null || subs.isEmpty())
        // 三目条件
                ? "（本主题暂未拆分子主题，按主题描述整体抽取）"
                // 真分支：占位说明
                : String.join("、", subs);
                // 假分支：用顿号连接子主题名
        // 子主题文本赋值结束

        // 关系类型文本：空时用默认列表
        String relText = (relationTypes == null || relationTypes.isBlank())
        // 三目条件
                ? "- 关系类型：相关、引用、影响、属于、发生于、位于、参与。"
                // 真分支：默认关系类型
                : relationTypes.trim();
                // 假分支：使用传入值
        // 关系类型文本赋值结束

        // 抽取风格文本：空时用默认风格
        String styleText = (style == null || style.isBlank())
        // 三目条件
                ? "依据原文事实，不过度推断。"
                // 真分支：默认风格
                : style.trim();
                // 假分支：使用传入值
        // 抽取风格文本赋值结束

        // 复制模板作为起始输出
        String out = tpl;
        // 赋值语句结束
        // 替换主题标题占位符
        out = replace(out, "{{topic_title}}", nz(title));
        // 替换语句结束
        // 替换主题描述占位符（单行化）
        out = replace(out, "{{topic_description}}", oneLine(nz(desc)));
        // 替换语句结束
        // 替换子主题占位符
        out = replace(out, "{{sub_topics}}", subText);
        // 替换语句结束
        // 替换实体类型占位符（空时用默认，缩进2格）
        out = replace(out, "{{entity_types}}", indentBlock(
        // 替换参数换行续写
                (entityTypes == null || entityTypes.isBlank()) ? defaultGuidance() : entityTypes.trim(), 2));
                // 三目选择：空则用默认
        // 替换语句结束
        // 替换关系类型占位符（缩进2格）
        out = replace(out, "{{relation_types}}", indentBlock(relText, 2));
        // 替换语句结束
        // 替换抽取风格占位符
        out = replace(out, "{{extraction_style}}", styleText);
        // 替换语句结束
        // 替换语言占位符（固定中文）
        out = replace(out, "{{language}}", "中文");
        // 替换语句结束
        // 返回填充后的模板
        return out;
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
        // 解析实体类型清单
        String entityTypes = resolveEntityTypes(t);
        // 解析语句结束
        // 解析结构化本体
        Map<String, Object> p = parseProfile(t == null ? null : t.getEntityTypesJson());
        // 解析语句结束
        // 取出模板
        String template = (t == null) ? null : t.getPromptTemplate();
        // 取出语句结束
        // 模板为空则使用官方模板
        if (template == null || template.isBlank()) {
        // 判断语句开始
            template = officialTemplate();
        // 赋值语句结束
        }
        // if 语句结束
        // 填充占位符并返回
        return fillPlaceholders(template,
        // return 参数换行续写
                t == null ? "" : t.getTitle(),
                // 主题名参数
                t == null ? "" : t.getDescription(),
                // 主题描述参数
                subs,
                // 子主题列表参数
                entityTypes,
                // 实体类型参数
                str(p.get("relationTypes")),
                // 关系类型参数
                str(p.get("extractionStyle")));
                // 抽取风格参数
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 取某主题"当前的实体类型清单"，三级回退。
     *
     *   1) topic.entity_types      —— V8 之后用户/LLM 敲定的素材（权威）
     *   2) entity_types_json.entityTypes —— 结构化本体里的兜底
     *   3) 旧版 extract_prompt 里的 entity_types_guidance 块 —— V8 之前的存量主题
     *   4) defaultGuidance()       —— 内置通用清单
     *
     * 第 3 步是为了不把存量主题"降级"：V8 之前 LLM 提炼的物理类型写在成品
     * YAML 里，如果这里直接跳到第 4 步，用户会觉得自己的本体丢了。
     */
    // 公共方法：解析实体类型清单（三级回退）
    public String resolveEntityTypes(Topic t) {
    // 方法体开始
        // 主题为空则返回默认清单
        if (t == null) return defaultGuidance();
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
        // 第四级：返回内置默认清单
        return defaultGuidance();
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
     * 若用户提交的模板里漏了某个必需键，normalizeToYml 会补齐，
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
        // 模板为空则使用官方模板
        String tpl = (template == null || template.isBlank()) ? officialTemplate() : template;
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

    /**
     * 根据"主题名 + 主题描述 + 实体类型说明"生成一份标准三段式 YAML（成品）。
     *
     * 现在的语义 = officialTemplate() + fillPlaceholders()，
     * 保留这个方法是为了兼容既有调用方（TopicController 的 GET 端点）。
     *
     * @param title       主题名（写进 YAML 注释，方便人看）
     * @param description 主题描述
     * @param guidance    实体类型清单正文（多行中文）
     */
    // 公共方法：构建标准三段式 YAML
    public String buildYml(String title, String description, String guidance) {
    // 方法体开始
        // 调用填充占位符方法生成 YAML
        return fillPlaceholders(officialTemplate(), title, description,
        // return 参数换行续写
                java.util.List.of(), guidance, null, null);
        // 子主题/关系类型/风格为空
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 把用户提交的文本规范成一份合法 YAML。
     *
     * 两种输入形态都支持（前端只给一个 textarea，对用户友好）：
     *   (a) 完整 YAML（含 `entity_types_guidance:` 字样）→ 原样使用
     *   (b) 一段纯中文实体类型说明 → 用 buildYml 包成三段式
     *
     * 为什么要判断 (a)：高级用户可能想自己写 examples，我们不能强行覆盖。
     */
    // 公共方法：规范化文本为合法 YAML
    public String normalizeToYml(String raw, String title, String description) {
    // 方法体开始
        // 输入为空则使用默认清单构建
        if (raw == null || raw.isBlank()) {
        // 判断语句开始
            return buildYml(title, description, defaultGuidance());
        // 返回语句结束
        }
        // if 语句结束
        // 统一换行符
        String text = raw.replace("\r\n", "\n").replace("\r", "\n");
        // 替换语句结束
        // 只要出现了这个 key，就认为用户提交的是完整 YAML
        if (text.contains("entity_types_guidance:")) {
        // 判断语句开始
            // 但 json 模式的 examples 缺了会让 LightRAG 报 ValueError，
            // 这里做一次"体检"：缺哪个补哪个（只补 examples，不动 guidance）
            return ensureExamples(text);
        // 返回语句结束
        }
        // if 语句结束
        // 否则用 buildYml 包成三段式
        return buildYml(title, description, text);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 若用户手写 YAML 漏了 examples 段，补上标准示例。
     *
     * 背景：`resolve_entity_extraction_prompt_profile()` 会检查
     *       “use_json 为 true 时必须存在 entity_extraction_json_examples”，
     *       缺了直接抛 ValueError → 该次抽取全失败。
     *       与其让用户踩坑，不如这里补一段通用示例。
     */
    // 私有方法：确保 YAML 包含 examples 段
    private String ensureExamples(String yml) {
    // 方法体开始
        // 复制 YAML 到 StringBuilder
        StringBuilder sb = new StringBuilder(yml);
        // 初始化语句结束
        // 缺少 text 模式 examples 则补上
        if (!yml.contains("entity_extraction_examples:")) {
        // 判断语句开始
            // 添加 text 模式 examples 段
            sb.append("\n\nentity_extraction_examples:\n");
            // 添加语句结束
            // 添加示例模板
            sb.append("  - |\n");
            // 添加语句结束
            // 添加实体示例格式
            sb.append("    entity{tuple_delimiter}<实体名>{tuple_delimiter}<实体类型>{tuple_delimiter}<实体描述>\n");
            // 添加语句结束
            // 添加关系示例格式
            sb.append("    relation{tuple_delimiter}<源实体>{tuple_delimiter}<目标实体>{tuple_delimiter}<关系关键词>{tuple_delimiter}<关系描述>\n");
            // 添加语句结束
            // 添加完成符
            sb.append("    {completion_delimiter}\n");
            // 添加语句结束
        }
        // if 语句结束
        // 缺少 json 模式 examples 则补上
        if (!yml.contains("entity_extraction_json_examples:")) {
        // 判断语句开始
            // 添加 json 模式 examples 段
            sb.append("\n\nentity_extraction_json_examples:\n");
            // 添加语句结束
            // 添加示例模板
            sb.append("  - |\n");
            // 添加语句结束
            // 添加 entities 数组开始
            sb.append("    {\"entities\": [{\"name\": \"<实体名>\", \"type\": \"<实体类型>\", ");
            // 添加语句结束
            // 添加实体描述
            sb.append("\"description\": \"<实体描述>\"}], ");
            // 添加语句结束
            // 添加 relationships 数组开始
            sb.append("\"relationships\": [{\"source\": \"<源实体名>\", \"target\": \"<目标实体名>\", ");
            // 添加语句结束
            // 添加关系描述
            sb.append("\"keywords\": \"<关系关键词>\", \"description\": \"<关系描述>\"}]}\n");
            // 添加语句结束
        }
        // if 语句结束
        // 返回补全后的 YAML
        return sb.toString();
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 内置中文通用实体类型清单（LLM 不可用时的兜底）。
     *
     * 之所以内置而不是读 `_default.yml`：容器里的 `_default.yml` 未必存在，
     * 而且它的类型偏英文/通用（Person/Concept/...），中文语料下识别率一般。
     *
     * 只给「类型清单」本身，不含"请识别实体…抽取要求"这类指令 ——
     * 那些指令由 officialTemplate() 承载，这里再写一遍会重复。
     */
    // 公共方法：返回内置中文通用实体类型清单
    public String defaultGuidance() {
    // 方法体开始
        // 返回类型清单：逐行字符串拼接（每条类型单独一行，便于逐条注释）
        return
                // 人物：覆盖真实/虚构个体
                "- 人物：真实或虚构的个人（含字号、别称、身份）\n" +
                // 地点：覆盖行政区划与自然地理
                "- 地点：地理位置（国家、城市、山川、建筑、场所）\n" +
                // 组织：覆盖各类机构团体
                "- 组织：机构、团体、部门、企业、学校\n" +
                // 作品：覆盖文献与文艺作品
                "- 作品：书籍、论文、文章、诗词、影视、法规、标准\n" +
                // 事件：覆盖历史与当下发生的事
                "- 事件：历史事件、会议、实验、竞赛、节庆\n" +
                // 概念：覆盖抽象理论与思想
                "- 概念：理论、原理、定理、定义、思想、方法论\n" +
                // 技术：覆盖方法与工具链
                "- 技术：方法、工艺、算法、流程、工具链\n" +
                // 物产：覆盖实体材料与生物
                "- 物产：材料、器件、动植物、产品、样品\n" +
                // 数据：覆盖可量化的指标参数
                "- 数据：指标、参数、数值、统计量、公式\n" +
                // 时间：最后一行不带换行，保持与原文本块一致的结尾
                "- 时间：年份、年代、时期、阶段";
    // return 语句结束
    }
    // 方法体结束

    // ========================================================================
    // 三、LLM：从主题描述提炼实体类型清单
    // ========================================================================

    /**
     * 让 LLM 根据主题名 + 描述，产出"该领域应该关注哪些实体类型"的中文清单。
     *
     * 输出直接喂给 buildYml 的 guidance 参数，所以要求：
     *   - 纯文本、每行一个类型、`- 类型名：解释` 格式
     *   - 不要 markdown 代码块（会被 YAML 块标量当成正文，虽然不致命但难看）
     *
     * 失败兜底：返回 defaultGuidance()，保证调用方永远拿到可用内容。
     */
    // 公共方法：让 LLM 提炼实体类型清单
    public String suggestGuidance(String title, String description) {
    // 方法体开始
        // try 块：LLM 调用异常兜底
        try {
        // try 体开始
            // 构建提示词
            String q = "你是一个知识图谱本体设计助手。\n" +
            // 拼接语句续写
                    "主题名：" + (title == null ? "" : title) + "\n" +
                    // 拼接主题名
                    "主题描述：" + (description == null ? "" : description) + "\n\n" +
                    // 拼接主题描述
                    "请为该主题设计一套实体类型（8-12 个），用于后续从文档中抽取实体。\n" +
                    // 拼接要求
                    "输出格式（严格遵守，纯文本，不要代码块、不要编号、不要额外说明）：\n" +
                    // 拼接格式说明
                    "- 类型名：该类型包含什么（一句话）\n" +
                    // 拼接格式示例
                    "- 类型名：该类型包含什么（一句话）\n" +
                    // 拼接格式示例
                    "…\n\n" +
                    // 拼接省略号
                    "只输出类型清单本身，不要写「请从文本中识别实体」之类的指令句" +
                    // 拼接限制说明
                    "（指令由固定模板承载，你只负责类型清单）。";
            // 拼接结束
            // 调用 LLM 快速对话
            String out = llmClient.quickChat(q);
            // 调用语句结束
            // 输出为空则返回默认清单
            if (out == null || out.isBlank()) return defaultGuidance();
            // 返回语句结束

            // 去掉 LLM 偶尔包上的 ``` 代码围栏
            String cleaned = out.trim()
            // trim 语句续写
                    .replaceAll("^```[a-zA-Z]*\\n", "")
                    // 去除开头代码围栏
                    .replaceAll("\\n```$", "")
                    // 去除结尾代码围栏
                    .trim();
            // trim 语句结束
            // 清空则返回默认清单
            return cleaned.isEmpty() ? defaultGuidance() : cleaned;
            // 返回语句结束
        } catch (Exception e) {
        // catch 体开始：LLM 调用异常
            // 记警告日志
            log.warn("[PromptProfile] LLM 提炼实体类型失败，用内置兜底: {}", e.getMessage());
            // 日志语句结束
            // 返回默认清单
            return defaultGuidance();
        // 返回语句结束
        }
        // try-catch 语句结束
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

    /**
     * 字面量替换占位符（不用 String.replaceAll —— 后者会把替换串里的
     * `$` / `\` 当成正则反向引用，实体描述里出现美元符号就会抛异常）。
     */
    // 私有静态方法：字面量替换占位符
    private static String replace(String text, String placeholder, String value) {
    // 方法体开始
        // 文本为空则返回 null
        if (text == null) return null;
        // 返回语句结束
        // 使用 String.replace 进行字面量替换
        return text.replace(placeholder, value == null ? "" : value);
    // 返回语句结束
    }
    // 方法体结束

    /** null → 空串。 */
    // 私有静态方法：null 转空串
    private static String nz(String s) {
    // 方法体开始
        // null 则返回空串，否则返回原值
        return s == null ? "" : s;
    // 返回语句结束
    }
    // 方法体结束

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

    /** 把多行文本整体缩进 n 个空格（用于 YAML 块标量 `|` 的子内容）。 */
    // 私有静态方法：多行文本缩进
    private static String indentBlock(String text, int n) {
    // 方法体开始
        // 生成缩进空格
        String pad = " ".repeat(n);
        // repeat 语句结束
        // 新建 StringBuilder
        StringBuilder sb = new StringBuilder();
        // 初始化语句结束
        // 遍历每一行（保留空行）
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
        // 循环体开始
            // 空行则只加换行符
            if (line.isEmpty()) {
            // 判断语句开始
                sb.append('\n');
                // 添加语句结束
            } else {
            // else 体开始
                // 非空行则加缩进 + 内容 + 换行
                sb.append(pad).append(line).append('\n');
                // 添加语句结束
            }
            // if-else 语句结束
        }
        // 循环体结束
        // 返回缩进后的文本
        return sb.toString();
    // 返回语句结束
    }
    // 方法体结束

    /** 去掉换行（写进 YAML 注释时用，否则注释会被截断成多行非法结构）。 */
    // 私有静态方法：多行文本转单行
    private static String oneLine(String s) {
    // 方法体开始
        // null 则返回空串，否则替换换行符为空格
        return s == null ? "" : s.replace("\r", " ").replace("\n", " ").trim();
    // 返回语句结束
    }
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
