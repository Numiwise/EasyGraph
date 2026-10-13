package com.lightrag.v4.service.demo;

/*
 * ============================================================================
 * DemoQueryService —— 示范主题专用：直接查 Neo4j / Postgres 走 V2 数据
 * ============================================================================
 *
 * 一句话：示范主题（t_demo_lychee_v2）不走 LightRAG Python 容器，
 *        直接用 EasyGraph 的 Neo4jClient + PostgresKvClient 查 V2 复制过来的数据。
 *
 * 业务流程：
 *   queryData(workspace, query)
 *     1) 从 query 里抽 2-4 个关键词（简单 split）
 *     2) 对每个 sub_topic 的 Neo4j label 跑 Neo4jClient.searchEntities()
 *     3) 从 Postgres 查该 workspace 的"已抽取文档"作为 references
 *     4) 拼成 EasyGraph 的 LightRagClient.queryData() 同结构响应给前端
 *
 *   streamRag(workspace, query, onDelta)
 *     1) 同样检索（拿 entities/chunks/references）
 *     2) 用 LLMClient 把这些上下文拼成 prompt，让 LLM 写答案
 *     3) 边生成边回调 onDelta 流给前端
 *
 * 为什么用这种"降级"方案？
 *   V2 抽取的实体已经在 Neo4j + Postgres 里有，V4 直接读就行。
 *   不需要起 V2 的 g01..g06 容器（容器需要 prompts/inputs/rag_storage 等本地目录）。
 *   这样 EasyGraph 后端启动即可用，无需再跑 V2 容器。
 *
 * ============================================================================
 */

// LlmClient —— 调 LLM 生成答案
import com.lightrag.v4.client.LlmClient;
// Neo4jClient —— 查 V2 复制过来的 Neo4j 图谱
import com.lightrag.v4.client.Neo4jClient;
// PostgresKvClient —— 查 V2 复制过来的 Postgres doc_status
import com.lightrag.v4.client.PostgresKvClient;

// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
// Service —— 标记本类是 @Service（业务层）
import org.springframework.stereotype.Service;

// ArrayList —— 动态数组
import java.util.ArrayList;
// HashMap —— 键值对映射（构造返回的 JSON 结构）
import java.util.HashMap;
// LinkedHashMap —— 保留插入顺序
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * 示范主题的检索 + 答案生成服务。
 *
 * 注意：这是个"降级"实现，没真做 RAG 向量检索。
 * 它只做：
 *   - 关键字模糊匹配 Neo4j 实体
 *   - 列已抽取文档作为引用
 *   - 用 LLM 把"问题 + 检索到的实体描述"拼成答案
 *
 * 对 V2 真实数据来说够 demo 用；不做完整 LightRAG 知识图谱遍历。
 */
@Service
public class DemoQueryService {

    // SLF4J logger
    private static final Logger log = LoggerFactory.getLogger(DemoQueryService.class);

    // V2 的 6 个 workspace label（= Neo4j label = sub_topic.neo4j_label）
    private static final List<String> V2_WORKSPACES = List.of(
            "g01_people_literature",
            "g02_places_routes",
            "g03_varieties",
            "g04_history_institutions",
            "g05_lingnan_liwan",
            "g06_industry_tech"
    );

    // 问答的 system prompt：告诉 LLM 角色 + 输出约束（只依据资料、不编造）
    private static final String RAG_SYSTEM =
            "你是荔枝文化知识助手。请严格依据【知识库参考资料】回答用户问题，"
            + "不要编造资料中没有的内容。如果资料不足以回答，请如实说明。回答使用中文。";

    // 给 LLM 的上下文字符预算：防止把 100+ 个实体描述全塞进去导致超出上下文窗口
    private static final int PROMPT_BUDGET_CHARS = 6000;

    // 3 个依赖注入
    private final Neo4jClient neo4jClient;
    private final PostgresKvClient postgresKvClient;
    private final LlmClient llmClient;

    public DemoQueryService(Neo4jClient neo4jClient, PostgresKvClient postgresKvClient, LlmClient llmClient) {
        this.neo4jClient = neo4jClient;
        this.postgresKvClient = postgresKvClient;
        this.llmClient = llmClient;
    }

    /**
     * answerRag —— 同步 RAG 问答（不模拟流式，一次性返回完整答案）。
     *
     * 供 ChatController 同步端点（/api/chat）用：它只想要一个最终答案，
     * 不需要 onDelta 回调，也不做打字机延迟。
     *
     * @param workspace workspace label（g01..g06 之一）
     * @param query     用户问题
     * @return LLM 依据检索到的资料生成的中文答案
     */
    public String answerRag(String workspace, String query) throws Exception {
        // 1) 检索：拿到实体 / chunks / references
        Map<String, Object> data = queryData(workspace, query);
        // 2) 拼 prompt（带字符预算）
        String prompt = buildRagPrompt(data, query);
        // 3) 调 LLM 一次性生成
        return llmClient.chat(RAG_SYSTEM, prompt);
    }

    /**
     * buildRagPrompt —— 把检索结果拼成给 LLM 的 user prompt。
     *
     * 关键点：带字符预算（PROMPT_BUDGET_CHARS）。
     * 检索可能返回 100+ 个实体，每个 desc 动辄几百字，全塞进去会超出 LLM
     * 上下文窗口导致答非所问。这里逐条累加，超预算就提前收尾。
     *
     * @param data  queryData 返回的结构（entities / references）
     * @param query 用户问题
     * @return 形如"【知识库参考资料】...【用户问题】..."的 prompt 字符串
     */
    private String buildRagPrompt(Map<String, Object> data, String query) {
        StringBuilder ctx = new StringBuilder();
        ctx.append("【知识库参考资料】\n");
        int used = 0;   // 已用字符数（只统计资料正文，不含问题）

        // 实体：每个一行「- 实体:名字 (类型) - 描述」
        @SuppressWarnings("unchecked")
        List<Map> entities = (List<Map>) data.get("entities");
        for (Map e : entities) {
            String line = "- 实体:" + e.get("name") + " (" + e.get("type") + ") - " + e.get("desc") + "\n";
            if (used + line.length() > PROMPT_BUDGET_CHARS) break;   // 超预算就停
            ctx.append(line);
            used += line.length();
        }
        // 已抽取文档：每个一行「- 资料[n]: 文件路径」
        @SuppressWarnings("unchecked")
        List<Map> refs = (List<Map>) data.get("references");
        for (Map r : refs) {
            String line = "- 资料[" + r.get("ref_number") + "]: " + r.get("file_path") + "\n";
            if (used + line.length() > PROMPT_BUDGET_CHARS) break;
            ctx.append(line);
            used += line.length();
        }
        // 用户问题放在最后，LLM 会自然把注意力放在问题上
        ctx.append("\n【用户问题】").append(query);
        return ctx.toString();
    }

    /**
     * queryData —— 同步检索（EasyGraph queryData 同结构响应）
     *
     * @param workspace workspace label（g01..g06 之一）
     * @param query     用户问题
     * @return { entities, relationships, chunks, references, workspace, mode }
     */
    public Map<String, Object> queryData(String workspace, String query) {
        // 取 2 个关键词（简单分词；中文按 2-gram 切分）
        List<String> keywords = extractKeywords(query);

        // 收集所有 workspace 命中的实体（多 ws 一起查，再过滤当前 ws）
        List<Map> allEntities = new ArrayList<>();
        for (String ws : V2_WORKSPACES) {
            for (String kw : keywords) {
                // 每个关键词查 5 条
                List<Map> hits = neo4jClient.searchEntities(ws, kw, 5);
                // 标记 workspace，前端能区分
                for (Map hit : hits) {
                    hit.put("workspace", ws);
                }
                allEntities.addAll(hits);
            }
        }
        // Fallback：关键词检索无命中时，用 sampleEntities 拉当前 workspace 的样本实体
        // 避免 demo 主题空查询 / 长尾问题返回空结果
        if (allEntities.isEmpty()) {
            log.info("DemoQueryService: 关键词检索无命中，fallback 到 sampleEntities workspace={}", workspace);
            List<Map> samples = neo4jClient.sampleEntities(workspace, 10);
            for (Map hit : samples) {
                hit.put("workspace", workspace);
            }
            allEntities.addAll(samples);
        }
        // 如果当前 workspace 命中为空（用户没指定），把所有命中的前 10 条当 chunks
        List<Map> chunks = buildChunks(allEntities);

        // 从 Postgres 拿 workspace 的"已抽取文档"作为 references
        List<Map<String, Object>> docs = postgresKvClient.listDocsByWorkspace(workspace, true, 5);
        // 转成 references 结构 [{id, file_path, ...}]
        List<Map> references = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            Map<String, Object> d = docs.get(i);
            Map ref = new LinkedHashMap<>();
            ref.put("id", d.get("doc_id"));
            ref.put("file_path", d.get("file_path"));
            ref.put("chunks_count", d.get("chunks_count"));
            ref.put("updated_at", d.get("updated_at"));
            // references 用 1-based 编号方便前端 [1][2][3] 引用
            ref.put("ref_number", i + 1);
            references.add(ref);
        }

        // 拼 EasyGraph queryData 同结构响应
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entities", allEntities);
        out.put("relationships", List.of());         // 简版不查关系
        out.put("chunks", chunks);
        out.put("references", references);
        out.put("workspace", workspace);
        out.put("mode", "rag");
        return out;
    }

    /**
     * streamRag —— 流式 RAG 问答
     *
     * 1. 先 queryData 拿到实体和 references
     * 2. 拼 prompt：问题 + 实体描述 + 已抽取文档
     * 3. 调 LLM 流式生成，每收到一帧就 onDelta
     *
     * @param workspace workspace label
     * @param query     用户问题
     * @param onDelta   (delta, fullText) => void；前端用 fullText 实时渲染
     * @return 完整累积文本
     */
    public String streamRag(String workspace, String query, DeltaCallback onDelta) throws Exception {
        // 1) 检索
        Map<String, Object> data = queryData(workspace, query);

        // 2) 拼 prompt（带字符预算，避免超出 LLM 上下文）
        String prompt = buildRagPrompt(data, query);
        // 3) 调 LLM 流式
        // 用同步 chat（langchain4j 0.36 没有流式 Java 客户端，用非流式更稳）
        // 切 chunk 模拟流式输出
        String answer = llmClient.chat(RAG_SYSTEM, prompt);
        // 4) 按 5 字符/帧切分模拟流（前端用 onDelta 增量渲染）
        int chunk = 5;
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < answer.length(); i += chunk) {
            int end = Math.min(i + chunk, answer.length());
            String delta = answer.substring(i, end);
            acc.append(delta);
            if (onDelta != null) onDelta.onDelta(delta, acc.toString());
            // 模拟打字机延迟 30ms
            try { Thread.sleep(30); } catch (InterruptedException ignored) {}
        }
        return acc.toString();
    }

    /**
     * streamLlm —— 纯 LLM 流式对话（绕过 RAG）
     */
    public String streamLlm(String query, DeltaCallback onDelta) throws Exception {
        String answer = llmClient.chat("你是一个友好的助手。", "用户：" + query + "\n助手：");
        int chunk = 5;
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < answer.length(); i += chunk) {
            int end = Math.min(i + chunk, answer.length());
            String delta = answer.substring(i, end);
            acc.append(delta);
            if (onDelta != null) onDelta.onDelta(delta, acc.toString());
            try { Thread.sleep(30); } catch (InterruptedException ignored) {}
        }
        return acc.toString();
    }

    /**
     * extractKeywords —— 从用户问题里抽若干关键词
     *
     * 简化策略（EasyGraph demo 用）：
     *   - 先按非中英数字字符切分（处理带空格的英文输入）
     *   - 对纯中文 query 做 2-gram 切分（每 2 字一组）
     *     例："杨贵妃最喜欢吃什么荔枝" → ["杨贵","贵妃","妃最","最喜欢","欢吃","吃什","什么","么荔","荔枝"]
     *     这些 2-gram 至少有一个会命中 Neo4j 里的 entity_id 短词
     *   - 过滤 1 字符 token 和常见停用词
     *   - 取前 5 个非停用词（多了反而拖慢搜索）
     *
     * 实际更好做法：接 LLM 抽实体；这里只是 demo 简化版。
     *
     * @param query 用户问题
     * @return 关键词列表（最多 5 个）
     */
    private List<String> extractKeywords(String query) {
        if (query == null || query.isBlank()) return List.of();
        // 简单的停用词（中文一字词 + 高频虚词）
        String[] stops = {"的", "了", "是", "在", "和", "与", "或", "什么", "怎么", "如何",
                "请问", "请", "谁", "哪", "哪个", "呢", "啊", "哦", "吧"};
        // 1) 先按非中英数字字符切分
        String[] tokens = query.split("[^\\u4e00-\\u9fa5a-zA-Z0-9]+");
        // 2) 收集
        List<String> keywords = new ArrayList<>();
        for (String t : tokens) {
            if (t == null || t.isEmpty()) continue;
            // 2.1) 整词加入（如果 >= 2 字且非停用词）
            if (t.length() >= 2) {
                if (!isStop(t, stops)) keywords.add(t);
            }
            // 2.2) 中文 token 做 2-gram 切分（提高短关键词命中率）
            if (isAllChinese(t) && t.length() >= 3) {
                for (int i = 0; i + 2 <= t.length(); i++) {
                    String gram = t.substring(i, i + 2);
                    if (!isStop(gram, stops)) keywords.add(gram);
                }
            }
            if (keywords.size() >= 5) break;
        }
        // 3) 兜底：没抽到关键词时用原 query 前 4 个字
        if (keywords.isEmpty()) {
            String s = query.trim();
            if (s.length() > 4) s = s.substring(0, 4);
            keywords.add(s);
        }
        return keywords;
    }

    /** 判断字符是不是停用词。 */
    private static boolean isStop(String t, String[] stops) {
        for (String s : stops) {
            if (t.equals(s)) return true;
        }
        return false;
    }

    /** 判断字符串是否全为中文字符（用于决定要不要做 2-gram 切分）。 */
    private static boolean isAllChinese(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '\u4e00' || c > '\u9fa5') return false;
        }
        return true;
    }

    /**
     * buildChunks —— 把命中的实体转成 chunks 结构
     * chunks 形如 [{text, source_doc, ...}, ...]
     */
    private List<Map> buildChunks(List<Map> entities) {
        List<Map> out = new ArrayList<>();
        int n = Math.min(10, entities.size());
        for (int i = 0; i < n; i++) {
            Map e = entities.get(i);
            Map chunk = new LinkedHashMap<>();
            chunk.put("text", "实体 " + e.get("name") + " (" + e.get("type") + "): " + e.get("desc"));
            chunk.put("source", e.get("workspace"));
            chunk.put("entity_name", e.get("name"));
            out.add(chunk);
        }
        return out;
    }

    /**
     * DeltaCallback —— 流式回调接口
     * 前端用 onDelta(delta, fullText) 实时更新 UI
     */
    public interface DeltaCallback {
        void onDelta(String delta, String fullText);
    }
}