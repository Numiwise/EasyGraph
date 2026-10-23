// 包路径：问答编排相关服务放在 service.answer
package com.lightrag.easygraph.service.answer;

/*
 * ============================================================================
 * AnswerPromptService —— 答案提示词的外置模板 + 占位符注入
 * ============================================================================
 *
 * 用户要求："提示词也是外置，设置占位符，根据主题等外部信息进行注入。"
 *
 * 实现：
 *   模板文件：classpath:prompts/answer-system.txt（改文案不用改 Java 代码）
 *   占位符：  {{topics}} / {{question}} / {{entities}} / {{relations}} / {{context}}
 *   注入来源：所选主题的标题与描述（MySQL）、过滤后的实体/关系/片段（召回结果）。
 *
 * 为什么放在 Java 而不是 llm-service：
 *   主题元数据与"哪些对象属于所选主题"这两件事只有 Java 壳知道；
 *   把模板与注入都放在这里，llm-service 只负责"拿 system prompt 调模型"，
 *   职责边界最清晰，也避免两端各维护一份模板。
 * ============================================================================
 */

// Topic —— 主题实体，提供标题与描述填充 {{topics}}
import com.lightrag.easygraph.domain.Topic;
// TopicMapper —— 按 id 查主题标题/描述的 Mapper
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// PostConstruct —— 标记 Bean 初始化后的回调，用来加载外置模板
import jakarta.annotation.PostConstruct;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— 日志工厂
import org.slf4j.LoggerFactory;
// ClassPathResource —— 从 classpath（含 jar 内）读取模板文件
import org.springframework.core.io.ClassPathResource;
// Service —— 标记本类为 Spring 业务组件
import org.springframework.stereotype.Service;

// InputStream —— 读取模板资源的字节流
import java.io.InputStream;
// StandardCharsets —— 显式指定 UTF-8，避免中文模板乱码
import java.nio.charset.StandardCharsets;
// List —— 主题 id 与检索结果的集合类型
import java.util.List;
// Map —— 召回结果条目是松散 map 结构
import java.util.Map;

/** 答案提示词构建器。 */
// @Service：注册为 Spring Bean，问答编排在调 LLM 前用它拼 system prompt
@Service
// 声明提示词构建服务类
public class AnswerPromptService {

    // 本类专属 Logger；模板加载与占位符异常都打在 [AnswerPrompt] 前缀下
    private static final Logger log = LoggerFactory.getLogger(AnswerPromptService.class);

    /** 模板路径（外置文件，占位符见类注释）。 */
    // 相对 classpath 根目录的路径，打包时随 resources 一起进 jar
    private static final String TEMPLATE = "prompts/answer-system.txt";

    /** 实体/关系最多列多少条：太多会撑爆 prompt（chunk 才是主要依据）。 */
    // 表格行数上限；超过就截断，保证 prompt 长度可控、token 成本可预期
    private static final int MAX_TABLE_ROWS = 50;

    // 主题表 Mapper：按 id 取标题和描述，用于填充 {{topics}}
    private final TopicMapper topicMapper;

    /** 启动时读入模板；读不到就用最小兜底文案（保证服务能起来）。 */
    // 模板内容先给一段内置兜底文案，@PostConstruct 成功加载后会被外置文件覆盖
    private String template = "请依据以下片段回答问题。\n\n## 问题\n{{question}}\n\n## 片段\n{{context}}\n";

    // 构造器注入主题 Mapper；final 保证运行期不会换成别的数据源
    public AnswerPromptService(TopicMapper topicMapper) {
        // 保存主题 Mapper 引用
        this.topicMapper = topicMapper;
    // 构造器结束：主题 Mapper 已绑定
    }

    // @PostConstruct：Bean 构造完成、依赖就绪后执行一次，此时读 classpath 资源
    @PostConstruct
    // 模板加载方法：把外置模板读进内存，避免每次问答都读磁盘/jar
    public void load() {
        // try-with-resources 打开 classpath 资源；流用完自动关闭
        try (InputStream in = new ClassPathResource(TEMPLATE).getInputStream()) {
            // 一次性读完并显式按 UTF-8 解码，防止中文模板在非 UTF-8 默认环境乱码
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            // 记录加载成功与字符数，确认打包时资源没漏
            log.info("[AnswerPrompt] 已加载模板 {} ({} 字符)", TEMPLATE, template.length());
        // 资源不存在 / jar 内路径错误 / 读 IO 异常
        } catch (Exception ex) {
            // 模板缺失不阻断启动：用内置兜底文案；日志要显眼，便于发现打包漏资源
            log.error("[AnswerPrompt] 模板加载失败，使用兜底文案: {}", ex.getMessage());
        // catch 分支结束：模板未覆盖，继续用内置兜底文案
        }
    // load 方法结束
    }

    /**
     * 渲染 system prompt。
     *
     * @param topicIds  所选主题 id（用于取标题/描述）
     * @param entities  已过滤的实体
     * @param relations 已过滤的关系
     * @param chunks    已过滤 + 重排后的片段
     * @param question  用户问题
     * @return 完整 system prompt
     */
    // 渲染入口：按占位符逐段替换，顺序无关（每个占位符独立替换）
    public String build(List<String> topicIds,
                        // 参数 2：过滤后的实体列表，渲染成表格
                        List<Map<String, Object>> entities,
                        // 参数 3：过滤后的关系列表，渲染成三元组表
                        List<Map<String, Object>> relations,
                        // 参数 4：过滤 + 重排后的 chunk，按编号拼成正文
                        List<Map<String, Object>> chunks,
                        // 参数 5：用户原始问题，原样注入
                        String question) {
        // 链式 replace 生成最终 prompt：主题段 → 问题 → 实体表 → 关系表 → 片段段
        String out = template
                // 注入主题标题与描述；未选主题时该段给出"全图检索"提示
                .replace("{{topics}}", topicsBlock(topicIds))
                // 注入用户问题；null 变空串，避免把 "null" 四个字符写进 prompt
                .replace("{{question}}", question == null ? "" : question)
                // 注入实体 Markdown 表格
                .replace("{{entities}}", entityTable(entities))
                // 注入关系 Markdown 表格
                .replace("{{relations}}", relationTable(relations))
                // 注入带编号的片段正文（编号即答案里的引用序号）
                .replace("{{context}}", contextBlock(chunks));
        // 防御：模板里若还有未替换的占位符，直接暴露出来而不是悄悄发脏 prompt
        // 典型原因：改模板时写错占位符名，或新增了本文没处理的占位符
        if (out.contains("{{")) {
            // 只告警不阻断：模型仍能回答，但答案质量可能下降，需要运维及时修模板
            log.warn("[AnswerPrompt] 模板存在未替换占位符，请检查 {} ", TEMPLATE);
        // 未替换占位符检查结束
        }
        // 返回最终 system prompt
        return out;
    // build 方法结束
    }

    /**
     * 渲染"提示词骨架"（只注入主题与问题，证据段留给 llm-service 子管道填）。
     *
     * 为什么这样拆：
     *   过滤/合并/重排都在 llm-service 的 langgraph 子管道里做，Java 在发请求时
     *   还不知道最终证据长什么样。所以这里把主题元数据（只有 Java 有）先注入，
     *   把实体/关系/片段三个占位符换成子管道认识的 <<ENTITIES>> / <<RELATIONS>> /
     *   <<CONTEXT>>，由 Python 侧在重排后再填。
     *
     * @param topicIds 所选主题 id
     * @param question 用户问题
     */
    public String buildTemplate(List<String> topicIds, String question) {
        // 从外置模板出发逐段替换：只填 Java 独有的主题元数据，证据段留空位给 Python 侧
        return template
                // 主题标题与描述：外部信息注入在这里完成
                .replace("{{topics}}", topicsBlock(topicIds))
                // 用户问题
                .replace("{{question}}", question == null ? "" : question)
                // 证据占位符：换成子管道 token（Python: app/graphs/answer.py）
                .replace("{{entities}}", "<<ENTITIES>>")
                // 实体占位符同样换成子管道 token，等它重排完再把实体表填进来
                .replace("{{relations}}", "<<RELATIONS>>")
                // 片段占位符换成子管道 token：漏替换就会让 prompt 里残留 {{context}}，模型只能瞎猜
                .replace("{{context}}", "<<CONTEXT>>");
    // buildTemplate 方法结束：四个占位符已全部换成子管道 token
    }

    /** 主题段：标题 + 描述（描述来自创建主题时保存的元数据）。 */
    // 主题段渲染：让模型知道"这次回答限定在哪几个主题内"
    private String topicsBlock(List<String> topicIds) {
        // 未选主题：明确告诉模型按全图检索，避免它臆测主题范围
        if (topicIds == null || topicIds.isEmpty()) return "（未指定主题，按全图检索）";
        // 用 StringBuilder 逐主题追加，避免字符串反复拼接
        StringBuilder sb = new StringBuilder();
        // 逐个主题渲染
        for (String tid : topicIds) {
            // 跳过无效 id
            if (tid == null || tid.isBlank()) continue;
            // 标题默认用 id 兜底，数据库查不到时至少还能显示标识
            String title = tid;
            // 描述默认空串，表示该主题没有补充说明
            String desc = "";
            // 查库可能失败，也可能主题已被删除，这里单独兜底
            try {
                // 按主键取主题元数据
                Topic t = topicMapper.selectById(tid);
                // 查到才覆盖默认值
                if (t != null) {
                    // 标题为空则继续用 id 兜底
                    title = t.getTitle() == null ? tid : t.getTitle();
                    // 描述为空则保持空串
                    desc = t.getDescription() == null ? "" : t.getDescription();
                // 查到主题才覆盖默认值的分支结束
                }
            // 数据库异常（连接失败、SQL 超时等）
            } catch (Exception ex) {
                // 主题查不到不影响回答：退化成只显示 id
                log.warn("[AnswerPrompt] 读取主题 {} 失败: {}", tid, ex.getMessage());
            // 单主题查询的 try/catch 结束
            }
            // 输出主题小标题，括号里带 id 方便核对
            sb.append("### ").append(title).append("（").append(tid).append("）\n");
            // 有描述才追加一行，避免空行占 token
            if (!desc.isBlank()) sb.append(desc).append('\n');
        // 主题遍历结束
        }
        // 去掉末尾多余换行，让 prompt 排版干净
        return sb.toString().trim();
    // topicsBlock 方法结束
    }

    /** 实体段：Markdown 表格（比 JSON 省 token）。 */
    // 实体段渲染：表格形式比 JSON 少大量括号与引号，token 更省
    private String entityTable(List<Map<String, Object>> entities) {
        // 没有实体时给明确占位，避免模型以为模板坏了
        if (entities == null || entities.isEmpty()) return "（无）";
        // 先写表头，Markdown 表格需要分隔行
        StringBuilder sb = new StringBuilder("| 实体 | 类型 |\n|---|---|\n");
        // 已写入行数，用于触发上限截断
        int n = 0;
        // 逐条实体输出一行
        for (Map<String, Object> e : entities) {
            // 达到行数上限就停，防止 prompt 过长导致模型超上下文
            if (n++ >= MAX_TABLE_ROWS) break;
            // 兼容两种字段名取实体名
            String name = first(e, "entity_name", "name");
            // 兼容两种字段名取实体类型
            String type = first(e, "entity_type", "type");
            // 追加一行表格
            sb.append("| ").append(name).append(" | ").append(type).append(" |\n");
        // 实体遍历结束
        }
        // 返回整张表
        return sb.toString();
    // entityTable 方法结束
    }

    /** 关系段：三元组表格。 */
    // 关系段渲染：源 / 目标 / 关系类型三列，供模型理解图结构
    private String relationTable(List<Map<String, Object>> relations) {
        // 没有关系时给占位
        if (relations == null || relations.isEmpty()) return "（无）";
        // 表头 + 分隔行
        StringBuilder sb = new StringBuilder("| 源 | 目标 | 关系 |\n|---|---|---|\n");
        // 已写入行数
        int n = 0;
        // 逐条关系输出
        for (Map<String, Object> r : relations) {
            // 超过上限截断
            if (n++ >= MAX_TABLE_ROWS) break;
            // 源端实体名（兼容 src_id / source）
            String s = first(r, "src_id", "source");
            // 目标端实体名（兼容 tgt_id / target）
            String t = first(r, "tgt_id", "target");
            // 关系描述（兼容 relationship / type / rel 三种键）
            String type = first(r, "relationship", "type", "rel");
            // 追加一行三元组
            sb.append("| ").append(s).append(" | ").append(t).append(" | ").append(type).append(" |\n");
        // 关系遍历结束
        }
        // 返回整张表
        return sb.toString();
    // relationTable 方法结束
    }

    /** 片段段：带 [编号] 的全文（重排后的顺序即引用顺序）。 */
    // 片段段渲染：编号与最终答案里的引用角标一一对应
    private String contextBlock(List<Map<String, Object>> chunks) {
        // 没有片段时给占位，模型据此说明"资料不足"
        if (chunks == null || chunks.isEmpty()) return "（无）";
        // 逐段拼接
        StringBuilder sb = new StringBuilder();
        // 按重排后的顺序遍历，编号从 1 开始
        for (int i = 0; i < chunks.size(); i++) {
            // 取片段正文（兼容 content / text）
            String text = first(chunks.get(i), "content", "text");
            // 输出 [n] + 正文 + 换行
            sb.append('[').append(i + 1).append("] ").append(text).append('\n');
        // 片段遍历结束
        }
        // 返回整段正文
        return sb.toString();
    // contextBlock 方法结束
    }

    /** 取第一个非空字段。 */
    // 通用取值工具：按候选键顺序找第一个有内容的字段
    private String first(Map<String, Object> m, String... keys) {
        // 依次尝试候选键
        for (String k : keys) {
            // 取值；null 表示该键不存在
            Object v = m.get(k);
            // 只处理非 null
            if (v != null) {
                // 转字符串并去空白
                String s = String.valueOf(v).trim();
                // 非空即命中
                if (!s.isEmpty()) return s;
            // 单个候选键的处理结束
            }
        // 候选键遍历结束
        }
        // 全部缺失返回空串
        return "";
    // first 方法结束
    }
// AnswerPromptService 类结束
}
