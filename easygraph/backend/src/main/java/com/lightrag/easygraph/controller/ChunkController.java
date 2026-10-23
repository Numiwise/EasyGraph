// 声明包名：该类属于 controller 包；Spring Boot 启动时从 @SpringBootApplication 所在包向下扫描注册组件
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * ChunkController —— 块（chunk）详情 API（/api/chunks/*）
 * ============================================================================
 *
 * 【业务域】"文档管理/洞察页"的块详情：给"块详情页"提供数据 ——
 * 一个块的原文 + 它属于哪个文档 + 它贡献了哪些实体和关系。
 * chunk（块）是 LightRAG 抽取时把长文档切成的原文片段，实体/关系
 * 都是从块里提取出来的，所以块是"溯源的最小单位"。
 *
 * 【路由】类级 @RequestMapping("/api/chunks") 前缀。
 *
 * 【端点】共 2 个：
 *   GET /api/chunks/corpus           块级语料（llm-service BM25 关键词检索用）
 *   GET /api/chunks/{chunkId}/detail 块详情
 *
 * 【数据链路】
 *   chunkId 形如 doc-{32位md5}-chunk-001（LightRAG 给每个原文片段的编号）
 *     1) 解析 md5 → topic_file.share_key 反查所属文档（多条记录可共享同一文件实体）
 *     2) LightRAG PG（lightrag_doc_chunks 表）按 id 取块原文文本
 *     3) Neo4j 查"引用了该块"的实体 / 关系（source_id CONTAINS chunkId）
 *
 * 【前端调用方】洞察页/文档详情页的块列表（点击块进入详情抽屉）。
 *
 * 【出错后果】内部 try/catch 兜底：任一步失败返回 ok=false + 已收集到的部分
 * 数据，页面降级显示而不是白屏。
 * ============================================================================
 */

// 导入 LightRAG PostgreSQL 客户端，用于查询块原文文本
import com.lightrag.easygraph.client.LightRagPgClient;
// 导入 Neo4j 客户端，用于查询块贡献的实体和关系
import com.lightrag.easygraph.client.Neo4jClient;
// 导入 TopicFile 领域模型，表示文档文件实体
import com.lightrag.easygraph.domain.TopicFile;
// 导入 TopicFileMapper，用于数据库操作
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// 导入 GetMapping 注解，标记 GET 请求映射
import org.springframework.web.bind.annotation.GetMapping;
// 导入 PathVariable 注解，从 URL 路径提取参数
import org.springframework.web.bind.annotation.PathVariable;
// 导入 RequestMapping 注解，设置类级别的请求映射前缀
import org.springframework.web.bind.annotation.RequestMapping;
// RequestParam：从查询参数读取 md5s / limit（BM25 语料接口用）
import org.springframework.web.bind.annotation.RequestParam;
// 导入 RestController 注解，标记该类为 REST 控制器
import org.springframework.web.bind.annotation.RestController;

// 导入 ArrayList，用于列表集合
import java.util.ArrayList;
// 导入 LinkedHashMap，用于保持插入顺序的 Map
import java.util.LinkedHashMap;
// 导入 List 接口
import java.util.List;
// 导入 Map 接口
import java.util.Map;

/**
 * 块详情端点（/api/chunks/*）。
 *
 * 依赖（构造器注入）：
 *   - TopicFileMapper：按 share_key 反查文档记录
 *   - LightRagPgClient：直连 LightRAG PG 取块原文
 *   - Neo4jClient：全图查该块贡献的实体 / 关系
 *   - DocController.enrich：文档行补充 topicTitle/subTopicName（跨 Controller 复用，
 *     Spring 允许把另一个 Controller 当 bean 注入）
 */
// 使用 RestController 注解标记该类为 REST 控制器，自动序列化返回对象为 JSON
@RestController
// 设置类级别的请求映射前缀，该类下所有方法的路径都会加上/api/chunks前缀
@RequestMapping("/api/chunks")
// 声明块详情控制器类：/api/chunks/* 的全部端点都在这里，聚合三个数据源客户端做溯源查询
public class ChunkController {

    // 声明final字段，存储TopicFileMapper依赖，通过构造器注入
    private final TopicFileMapper topicFileMapper;
    // 声明final字段，存储LightRAG PostgreSQL客户端依赖
    private final LightRagPgClient lightragPg;
    // 声明final字段，存储Neo4j客户端依赖
    private final Neo4jClient neo4j;
    // 声明final字段，存储DocController依赖，用于复用其enrich方法
    private final DocController docController;

    // 定义构造函数：类只有一个构造器时 Spring 自动用它完成依赖注入，无需写 @Autowired
    public ChunkController(TopicFileMapper topicFileMapper,
                           // 第二个参数：LightRAG PostgreSQL 客户端，负责按 chunkId 取块原文
                           LightRagPgClient lightragPg,
                           // 第三个参数：Neo4j 客户端，负责查该块贡献的实体与关系
                           Neo4jClient neo4j,
                           // 第四个参数：文档控制器，复用它的 enrich 方法把文档行补齐展示字段
                           DocController docController) {
        // 将注入的TopicFileMapper赋值给实例字段
        this.topicFileMapper = topicFileMapper;
        // 将注入的LightRagPgClient赋值给实例字段
        this.lightragPg = lightragPg;
        // 将注入的Neo4jClient赋值给实例字段
        this.neo4j = neo4j;
        // 将注入的DocController赋值给实例字段
        this.docController = docController;
    // 构造器结束：所有依赖已落位到 final 字段，Spring 之后只读使用
    }

    /**
     * GET /api/chunks/corpus —— 块级语料（llm-service 的 BM25 关键词检索数据源）。
     *
     * 【业务】BM25 需要整个语料的词频/文档频率，不能只拿当前召回的几条算分。
     *         llm-service 会按主题范围缓存这份语料，再在 Python 侧建索引。
     * 【参数】md5s  逗号分隔的文档 md5（主题白名单）；为空 = 全库
     *         limit 最多返回多少块（默认 3000，上限由客户端再夹）
     * 【响应】{ok, count, chunks:[{chunkId, content, filePath}]}
     */
    @GetMapping("/corpus")
    public Map<String, Object> corpus(@RequestParam(required = false) String md5s,
                                      @RequestParam(defaultValue = "3000") int limit) {
        // 统一响应结构
        Map<String, Object> resp = new LinkedHashMap<>();
        // md5 → LightRAG 文档 id（doc-<md5>）
        List<String> docIds = new ArrayList<>();
        // 逗号分隔，逐个去空白；空串直接跳过
        if (md5s != null) {
            for (String s : md5s.split(",")) {
                String v = s.trim();
                if (!v.isEmpty()) docIds.add("doc-" + v);
            }
        }
        // 查块正文 + 所属文件路径（PG 直连，低频但要求准确）
        List<Map<String, String>> chunks = lightragPg.listChunkCorpus(docIds, limit);
        // 成功标记：即使语料为空也返回 ok=true，让调用方区分"没数据"和"查询失败"
        resp.put("ok", true);
        // 条数
        resp.put("count", chunks.size());
        // 语料本体
        resp.put("chunks", chunks);
        return resp;
    }

    /**
     * GET /api/chunks/{chunkId}/detail —— 块详情。
     *
     * 【业务】块详情抽屉的唯一数据源，一次请求聚合四个来源：
     * chunkId 解析、LightRAG PG 原文、topic_file 文档归属、Neo4j 图贡献。
     * 【响应】{
     *   ok, chunkId, docMd5,
     *   content        块原文文本（LightRAG PG）,
     *   docs           该块所属文档记录数组（topic_file；可能多条共享同一文件）,
     *   entities       该块贡献的实体（name/type/description）,
     *   relations      该块贡献的关系（source/rel/target/relDesc/relKeywords）
     * }
     * 【出错后果】任一数据源异常都会被 catch 住返回 ok=false，
     * 前端按字段是否为空做降级渲染。
     */
    // 映射GET请求到该方法，路径参数chunkId从URL中提取
    @GetMapping("/{chunkId}/detail")
    // 定义方法，返回Map类型响应体，接收路径参数chunkId
    public Map<String, Object> detail(@PathVariable String chunkId) {
        // 创建LinkedHashMap用于构建响应，保持字段顺序
        Map<String, Object> resp = new LinkedHashMap<>();
        // 开始try块，捕获可能的异常
        try {
            // 1) 解析 chunkId：doc-{md5}-chunk-{NNN}，从固定格式里抠出 md5
            //    （md5 是 LightRAG 对原文文件内容的哈希，也是 topic_file.share_key）
            // 去除chunkId首尾空格
            String cid = chunkId.trim();
            // 声明md5变量，用于存储从chunkId中提取的文档哈希值
            String md5 = "";
            // 查找"-chunk-"最后出现的位置，用于定位md5的结束位置
            int p2 = cid.lastIndexOf("-chunk-");
            // 验证chunkId格式并提取md5部分
            if (cid.startsWith("doc-") && p2 > 4) md5 = cid.substring(4, p2);
            // 设置响应状态为成功
            resp.put("ok", true);
            // 将chunkId放入响应
            resp.put("chunkId", cid);
            // 将提取的md5放入响应
            resp.put("docMd5", md5);

            // 2) 块原文文本（LightRAG PG；查不到则空串，前端显示"暂无文本"）
            // 初始化content变量为空字符串
            String content = "";
            // 遍历LightRAG PG查询结果，获取块原文
            for (Map<String, String> c : lightragPg.getChunkTexts(List.of(cid))) {
                // 从查询结果中提取content字段，如果不存在则返回空字符串
                content = c.getOrDefault("content", "");
            // for 循环结束：若查询无结果，content 保持初始空串
            }
            // 将块原文放入响应
            resp.put("content", content);

            // 3) 所属文档（topic_file 按 share_key 反查；enrich 补 topicTitle/subTopicName）
            // 创建文档行列表
            List<Map<String, Object>> docRows = new ArrayList<>();
            // 如果md5不为空，则查询相关文档
            if (!md5.isBlank()) {
                // 通过share_key查询topic_file表，获取所有引用该文件的记录
                List<TopicFile> tfs = topicFileMapper.selectByShareKey(md5);
                // 调用DocController的enrichPublic方法，补充topicTitle和subTopicName
                docRows.addAll(docController.enrichPublic(tfs));
            // if 块结束：md5 为空时跳过反查，docRows 保持空列表
            }
            // 将文档列表放入响应
            resp.put("docs", docRows);

            // 4) 该块贡献的实体 / 关系（Neo4j 全图查 + 去重，各限 100 条防爆量）
            // 查询该块贡献的实体，限制100条防止数据量过大
            resp.put("entities", neo4j.entitiesByChunk(cid, 100));
            // 查询该块贡献的关系，限制100条防止数据量过大
            resp.put("relations", neo4j.relationsByChunk(cid, 100));
        // 捕获所有异常，避免返回500错误
        } catch (Exception e) {
            // 兜底：不抛 500，返回 ok=false 让前端降级渲染
            // 设置响应状态为失败
            resp.put("ok", false);
            // 将异常信息放入响应
            resp.put("error", e.getMessage());
        // catch 块结束：异常已被吞掉并转成错误字段，方法继续走 return
        }
        // 返回响应Map
        return resp;
    // detail 方法结束：返回聚合好的 Map，Spring 将其序列化为 JSON 响应体
    }
// 类体结束：ChunkController 定义完毕
}
