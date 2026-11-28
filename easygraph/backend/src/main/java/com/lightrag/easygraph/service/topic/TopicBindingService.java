// 包路径：主题相关服务放在 service.topic
package com.lightrag.easygraph.service.topic;

/*
 * ============================================================================
 * TopicBindingService —— 维护「主题 ↔ 实体/关系/chunk」映射
 * ============================================================================
 *
 * 职责（用户明确要求：LightRAG 不做映射，由 Java 壳结合数据库来做）：
 *   抽取完成后，把这篇文档产出的知识对象与主题的对应关系落到 topic_binding；
 *   问答时由 TopicScopeService 读这张表做精确过滤。
 *
 * 只记标记，不存内容：
 *   实体/关系的正文、chunk 原文、向量都在 LightRAG 自己的库（Neo4j/Qdrant/PG），
 *   本服务只写"哪个对象属于哪个主题"这一行标记。
 *
 * 为什么按文档写入：
 *   LightRAG 一次抽取产出的对象都挂在 doc-<md5> 下（source_id 前缀），
 *   所以"文档"是天然的写入批次，也是重抽取时最干净的清理粒度。
 * ============================================================================
 */

// Neo4jClient —— 按文档 id 查出该文档产出的实体/关系及其 source_id
import com.lightrag.easygraph.client.Neo4jClient;
// TopicBinding —— 映射行实体（topic_binding 表）
import com.lightrag.easygraph.domain.TopicBinding;
// TopicFile —— 文件台账实体，回填时据此拿到已抽取的文档清单
import com.lightrag.easygraph.domain.TopicFile;
// TopicBindingMapper —— 映射表的删/批量写/计数 Mapper
import com.lightrag.easygraph.repository.mapper.TopicBindingMapper;
// TopicFileMapper —— 文件台账 Mapper，按主题与状态查文档
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— 日志工厂
import org.slf4j.LoggerFactory;
// Value —— 从 application.yml 注入 LightRAG 主 label
import org.springframework.beans.factory.annotation.Value;
// Service —— 标记本类为 Spring 业务组件
import org.springframework.stereotype.Service;
// Transactional —— 把"查计数 + 清空 + 逐篇重建"放进同一个事务，
// 其它连接在提交前读不到中间的"已删空、尚未写完"状态
import org.springframework.transaction.annotation.Transactional;

// ArrayList —— 组装待写入的映射行列表
import java.util.ArrayList;
// ConcurrentHashMap —— 每主题一把锁的容器
import java.util.concurrent.ConcurrentHashMap;
// LinkedHashSet —— 实体/关系/chunk key 去重且保持稳定顺序
import java.util.LinkedHashSet;
// List —— 集合类型
import java.util.List;
// Locale —— 小写归一化时固定 ROOT，避免区域化差异
import java.util.Locale;
// Map —— Neo4j 查询结果是松散 map 结构
import java.util.Map;
// Set —— 去重集合的类型
import java.util.Set;

/** 主题映射维护服务。 */
// @Service：注册为 Spring Bean，抽取流水线写入映射、问答链路触发回填都调它
@Service
// 声明主题映射维护服务类
public class TopicBindingService {

    // 本类专属 Logger；绑定/回填结果都打在 [TopicBinding] 前缀下
    private static final Logger log = LoggerFactory.getLogger(TopicBindingService.class);

    /** LightRAG 图里多个来源字段之间的分隔符（GRAPH_FIELD_SEP）。 */
    // 与 LightRAG 侧 GRAPH_FIELD_SEP 保持字面一致，拆 source_id 才不会错
    private static final String FIELD_SEP = "<SEP>";

    /** 关系 key 的内部连接符（不会出现在实体名里的控制字符）。 */
    // 用 \u0001 当分隔符：实体名里不可能出现，拼接后不会产生歧义碰撞
    private static final String REL_JOIN = "\u0001";

    /** 单批写入条数：控制单条 SQL 体积，避免超过 MySQL max_allowed_packet。 */
    // 每批 500 行，既减少往返次数，又不至于把单条 insert 撑爆
    private static final int BATCH = 500;

    /**
     * 每主题一把锁：同一主题的映射回填必须串行，且其它请求要"等待"而不是"跳过"。
     *
     * 为什么不能"抢不到就跳过"（旧实现）：
     *   回填的第一步是 deleteByTopic，把该主题的映射整表删空；
     *   抢不到闸门的请求会立刻去读这张正在重建的表，读到空白名单，
     *   于是本次召回的 chunk / 实体 / 关系被全部裁掉——
     *   表现就是"召回 chunk 20、实体 84，过滤后实体 0、关系 0，模型答不知道"。
     *   改为阻塞等待后，第二个请求拿锁时回填已提交，读到的就是完整映射。
     */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    // Neo4j 客户端：按文档 id 查图侧实体/关系及其 source_id
    private final Neo4jClient neo4j;

    // 映射表 Mapper：删旧映射、批量写入、按主题计数
    private final TopicBindingMapper bindingMapper;

    // 文件台账 Mapper：回填时取该主题已抽取的文档清单
    private final TopicFileMapper topicFileMapper;

    /** LightRAG 的主 label（application.yml 的 lightrag.base-label）。 */
    private final String baseLabel;

    // 构造器注入依赖；baseLabel 由 @Value 从配置读入，缺省 all_topics
    public TopicBindingService(Neo4jClient neo4j,
                               // 参数 2：映射表 Mapper
                               TopicBindingMapper bindingMapper,
                               // 参数 3：文件台账 Mapper
                               TopicFileMapper topicFileMapper,
                               // 参数 4：LightRAG 在 Neo4j 里的主 label，用于圈定查询范围
                               @Value("${lightrag.base-label:all_topics}") String baseLabel) {
        // 保存 Neo4j 客户端
        this.neo4j = neo4j;
        // 保存映射表 Mapper
        this.bindingMapper = bindingMapper;
        // 保存文件台账 Mapper
        this.topicFileMapper = topicFileMapper;
        // 保存主 label；查询时只在这个 label 的节点里找，避免扫到元数据节点
        this.baseLabel = baseLabel;
    // 构造器结束：四个依赖已全部绑定
    }

    /** 实体 key 归一化：去空白 + 小写（查询侧必须用同一规则）。 */
    // 静态归一化：写入与查询共用，规则一旦不一致会导致过滤全部失效
    public static String normEntity(String name) {
        // null 变空串；否则去空白 + 小写（ROOT 区域设置，避免语言相关的大小写差异）
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    // normEntity 方法结束
    }

    /** 关系 key 归一化：两端实体名排序后用控制字符连接，方向无关。 */
    // 关系是无向的，"A→B"与"B→A"必须得到同一个 key
    public static String normRelation(String a, String b) {
        // 先归一化两端实体名
        String x = normEntity(a);
        // 归一化目标端实体名
        String y = normEntity(b);
        // 按字典序固定顺序拼接：小者在前后接控制符；两端相同也稳定
        return x.compareTo(y) <= 0 ? x + REL_JOIN + y : y + REL_JOIN + x;
    // normRelation 方法结束
    }

    /** 从 doc id（doc-<md5>）取 md5；没有前缀就原样返回。 */
    // doc id 拆解工具：映射表里统一存裸 md5，便于与 chunk_id 中段比对
    public static String md5Of(String docId) {
        // null 输入返回空串
        if (docId == null) return "";
        // 去首尾空白，防止上游传参带空格导致前缀判断失败
        String d = docId.trim();
        // 有 doc- 前缀就去掉，没有则说明调用方直接给了 md5
        return d.startsWith("doc-") ? d.substring(4) : d;
    // md5Of 方法结束
    }

    /**
     * 把一篇文档产出的对象绑定到主题（幂等）。
     *
     * 步骤：
     *   1) 先删该主题下这篇文档的旧映射（重抽取后会重新写）；
     *   2) 从 Neo4j 取实体/关系及它们的 source_id；
     *   3) 实体 → entity 行；关系 → relation 行；source_id 里的 chunk id → chunk 行。
     *
     * 出错后果：任何异常只记 warn，不影响抽取主流程（映射缺失会导致问答过滤变严，
     * 由 TopicScopeService 的兜底/回填补齐）。
     *
     * @param topicId    主题 id
     * @param subTopicId 子主题 id（可空）
     * @param docId      LightRAG 文档 id（doc-<md5> 或裸 md5）
     * @return 写入行数（失败返回 -1）
     */
    // 单文档绑定入口：抽取完成后调用，把这篇文档的产出登记到主题名下
    public int bindDoc(String topicId, String subTopicId, String docId) {
        // 关键参数缺失就没法定位批次，直接返回 -1 让调用方知道没绑定
        if (topicId == null || topicId.isBlank() || docId == null || docId.isBlank()) return -1;
        // 统一取裸 md5，作为映射行的 doc_md5 与删除条件
        String md5 = md5Of(docId);
        // 绑定失败不能拖垮抽取任务，所以整段用 try 包住
        try {
            // 1) 清旧映射：同一主题 + 同一文档
            // 重抽取会产出新的一批对象；先删旧行，避免旧实体残留导致问答召回到已删内容
            bindingMapper.deleteByTopicAndDoc(topicId, md5);

            // 2) 取图侧对象（实体/关系 + 来源 chunk）
            // 上限 20000 防止超大文档把整张图拉进内存；查的是该文档产出的对象
            Map<String, Object> data = neo4j.bindingsByDocId(baseLabel, docId, 20000);
            // 抑制泛型转换告警：驱动返回的是原始 Map 列表，这里按约定强转
            @SuppressWarnings("unchecked")
            // 取实体列表；查询没返回该键时用空列表兜底
            List<Map> ents = (List<Map>) data.getOrDefault("entities", List.of());
            // 抑制泛型转换告警（同上）
            @SuppressWarnings("unchecked")
            // 取关系列表；缺失时同样兜底为空列表
            List<Map> rels = (List<Map>) data.getOrDefault("relations", List.of());

            // 用 Set 去重：同一实体可能出现在多个 chunk，relation 也可能重复
            // 实体 key 集合：同一实体只写一行，插入时也靠唯一索引兜底
            Set<String> entityKeys = new LinkedHashSet<>();
            // 关系 key 集合：无向关系去重
            Set<String> relationKeys = new LinkedHashSet<>();
            // chunk id 集合：实体与关系可能引用同一 chunk，去重后只写一行
            Set<String> chunkKeys = new LinkedHashSet<>();

            // 遍历图侧实体，收集实体名与来源 chunk
            for (Map e : ents) {
                // 取实体名（Neo4j 查询里别名固定为 name）
                String name = str(e.get("name"));
                // 名字非空才登记，空名写进映射表永远匹配不上
                if (!name.isBlank()) entityKeys.add(normEntity(name));
                // source_id 是 <SEP> 拼接的 chunk id 串
                // 从 source_id 里拆出 chunk id，补全 chunk 维度的映射
                collectChunks(str(e.get("sourceId")), chunkKeys);
            // 实体遍历结束
            }
            // 遍历图侧关系，收集关系 key 与来源 chunk
            for (Map r : rels) {
                // 关系源端实体名
                String s = str(r.get("source"));
                // 关系目标端实体名
                String t = str(r.get("target"));
                // 两端都有值才登记，否则无法构造无向 key
                if (!s.isBlank() && !t.isBlank()) relationKeys.add(normRelation(s, t));
                // 关系同样带 source_id，用于补 chunk 映射
                collectChunks(str(r.get("sourceId")), chunkKeys);
            // 关系遍历结束
            }

            // 3) 组装行 + 分批写入
            // 预分配容量，避免大文档时 ArrayList 反复扩容
            List<TopicBinding> rows = new ArrayList<>(entityKeys.size() + relationKeys.size() + chunkKeys.size());
            // 实体 → entity 行（obj_key 为归一化实体名）
            for (String k : entityKeys) rows.add(row(topicId, subTopicId, "entity", k, md5));
            // 关系 → relation 行（obj_key 为无向关系 key）
            for (String k : relationKeys) rows.add(row(topicId, subTopicId, "relation", k, md5));
            // chunk → chunk 行（obj_key 为 chunk id）
            for (String k : chunkKeys) rows.add(row(topicId, subTopicId, "chunk", k, md5));

            // 累计实际写入行数（insert ignore 会跳过重复行，返回值可能小于提交数）
            int written = 0;
            // 按 BATCH 切片，逐批写入
            for (int i = 0; i < rows.size(); i += BATCH) {
                // 取 [i, i+BATCH) 这一段；最后一批可能不足 BATCH
                List<TopicBinding> part = rows.subList(i, Math.min(rows.size(), i + BATCH));
                // insert ignore 批量插入：命中唯一索引的重复行直接跳过，保证幂等
                written += bindingMapper.insertIgnoreBatch(part);
            // 分批写入循环结束
            }
            // 记录各类对象数量与实际写入行数，二者差异说明存在重复
            log.info("[TopicBinding] 绑定完成 topic={} doc={} entity={} relation={} chunk={} 写入={}",
                    // 日志参数：主题、md5、三类对象数量与实际写入行数
                    topicId, md5, entityKeys.size(), relationKeys.size(), chunkKeys.size(), written);
            // 返回写入行数供调用方统计
            return written;
        // Neo4j 查询失败 / 数据库写入失败都在这里兜底
        } catch (Exception ex) {
            // 只告警不抛出：抽取本身已成功，映射缺失可在问答前由 ensureBindings 回填
            log.warn("[TopicBinding] 绑定失败（不影响抽取结果）topic={} doc={}: {}", topicId, md5, ex.getMessage());
            // -1 是"本次未绑定成功"的约定返回值
            return -1;
        // catch 分支结束：异常已降级为 warn 日志
        }
    // bindDoc 方法结束
    }

    /**
     * 改一篇文档的子主题归属（只改映射表，不动图）。
     *
     * 为什么需要：文档改子主题时（DocController 的 PATCH /api/docs/{id}/subtopic）
     * 图侧的 sub_ label 会被重打（Neo4jClient.retagDocument），但 topic_binding 里的
     * sub_topic_id 还是旧值 —— 问答按子主题过滤时读到过期归属，
     * 会把内容放错子主题（老子主题里还留着，新子主题里又没有）。
     *
     * @param topicId    主题 id
     * @param docId      LightRAG 文档 id（doc-<md5> 或裸 md5）
     * @param subTopicId 新的子主题 id（空 = 主题级）
     * @return 受影响行数；失败返回 -1
     */
    // 单文档改归属入口：与图侧 retagDocument 配对调用
    public int retagDocSubTopic(String topicId, String docId, String subTopicId) {
        // 参数缺失：主题与文档 id 必须有
        if (topicId == null || topicId.isBlank() || docId == null || docId.isBlank()) return -1;
        // 统一取裸 md5（映射表里存的是裸 md5）
        String md5 = md5Of(docId);
        try {
            // 子主题为空时写成 NULL（= 主题级），与写入侧保持同一语义
            int n = bindingMapper.updateSubTopicByTopicAndDoc(topicId, md5,
                    (subTopicId == null || subTopicId.isBlank()) ? null : subTopicId);
            // 记录一行：改了多少行，便于核对
            log.info("[TopicBinding] 改子主题归属 topic={} doc={} sub={} 影响 {} 行",
                    // 日志参数：主题、md5、新子主题、受影响行数
                    topicId, md5, subTopicId, n);
            // 返回受影响行数
            return n;
        // 写库失败不能拖垮"改子主题"这个主流程，只告警
        } catch (Exception ex) {
            log.warn("[TopicBinding] 改子主题归属失败 topic={} doc={}: {}", topicId, md5, ex.getMessage());
            // -1 表示本次没改成
            return -1;
        // catch 分支结束
        }
    // retagDocSubTopic 方法结束
    }

    /**
     * 重建某主题的全部映射（历史数据回填）。
     *
     * 用途：V13 上线前已经抽取过的文档没有映射；第一次问答发现缺失时调用本方法，
     * 遍历 topic_file 里已抽取且带 docId 的记录逐篇重建。
     *
     * @return 处理的文档数；失败返回 -1
     */
    // 整主题重建入口：老的已抽取文档靠它补齐映射
    public int rebuildTopic(String topicId) {
        // 没有主题 id 无从重建
        if (topicId == null || topicId.isBlank()) return -1;
        // 重建过程中任何异常都不应该让问答挂掉
        try {
            // 先清空该主题：避免文档已移出主题却残留旧映射
            // 清空是安全的，因为紧接着会按当前台账逐篇重建
            bindingMapper.deleteByTopic(topicId);
            // 只取抽取成功的文件；pending/failed 的文档在 LightRAG 里没有产出
            List<TopicFile> files = topicFileMapper.selectByTopicIdAndStatus(topicId, "extracted");
            // 统计实际处理的文档数
            int n = 0;
            // 逐篇重建映射
            for (TopicFile tf : files) {
                // 没有 doc_id 的记录无法定位图侧对象，跳过
                if (tf.getDocId() == null || tf.getDocId().isBlank()) continue;
                // 复用单文档绑定逻辑；内部异常已被吞掉，不会中断循环
                bindDoc(topicId, tf.getSubTopicId(), tf.getDocId());
                // 计数加一（即使该篇绑定内部失败也计入"尝试过"）
                n++;
            // 逐篇回填循环结束
            }
            // 记录回填规模，首次问答变慢时可对照这里
            log.info("[TopicBinding] 回填完成 topic={} docs={}", topicId, n);
            // 返回处理文档数
            return n;
        // 清表或查台账失败
        } catch (Exception ex) {
            // 只告警：回填失败下次问答还会再触发一次
            log.warn("[TopicBinding] 回填失败 topic={}: {}", topicId, ex.getMessage());
            // 约定返回 -1
            return -1;
        // catch 分支结束：回填失败等下次问答重试
        }
    // rebuildTopic 方法结束
    }

    /**
     * 确保所选主题已有映射；没有就同步回填。
     *
     * 设计取舍：回填是同步的（一次问答最多几百毫秒/每文档），
     * 换来的是"第一次问就过滤准确"，不会出现"先泄漏一次、下次才对"。
     *
     * 事务：整段（计数 → 清空 → 逐篇重写）在同一事务里，
     * 别的连接在提交前看到的是旧映射，绝不会读到"删空但没写完"的中间态。
     */
    // @Transactional 必须加在外部调用的方法上（类内自调用不走代理，事务不生效）
    @Transactional
    // 兜底入口：每次问答解析范围前调用，保证映射表不是空的
    public void ensureBindings(List<String> topicIds) {
        // 没有所选主题就无事可做
        if (topicIds == null) return;
        // 逐个主题检查
        for (String tid : topicIds) {
            // 跳过无效 id
            if (tid == null || tid.isBlank()) continue;
            // 取该主题的锁；没有就新建一个（computeIfAbsent 保证同 id 拿到同一把锁）
            Object lock = locks.computeIfAbsent(tid, k -> new Object());
            // 阻塞等待：另一个请求正在回填时等它结束，而不是直接去读空表
            synchronized (lock) {
                // 单个主题回填失败不能影响其他主题
                try {
                    // count=0 说明这个主题从没写过映射（历史数据或首次问答）
                    if (bindingMapper.countByTopic(tid) <= 0) {
                        // 记录触发回填，便于解释首次问答为什么稍慢
                        log.info("[TopicBinding] 主题 {} 无映射，触发同步回填", tid);
                        // 同步重建；阻塞当前问答线程直到写完
                        rebuildTopic(tid);
                    // 无映射判断分支结束
                    }
                // 查询或回填异常
                } catch (Exception ex) {
                    // 回填失败不阻断问答：TopicScopeService 会按"无映射"走严格模式
                    log.warn("[TopicBinding] ensureBindings 失败 topic={}: {}", tid, ex.getMessage());
                // 锁在 finally 之外释放：synchronized 块结束即释放，无需手工 remove
                }
            }
        // 逐个主题检查循环结束
        }
    // ensureBindings 方法结束
    }

    /** 拼一行映射。 */
    // 行工厂：统一字段赋值，避免各处手写 setter 漏字段
    private TopicBinding row(String topicId, String subTopicId, String type, String key, String md5) {
        // 新建一行映射实体
        TopicBinding b = new TopicBinding();
        // 归属主题
        b.setTopicId(topicId);
        // 归属子主题（可空）
        b.setSubTopicId(subTopicId);
        // 对象类型：entity / relation / chunk
        b.setObjType(type);
        // 对象 key：按类型分别编码（已在上层归一化）
        b.setObjKey(key);
        // 来源文档 md5，chunk 过滤时按它比对
        b.setDocMd5(md5);
        // 返回组装好的行
        return b;
    // row 方法结束
    }

    /** 把 "<SEP>" 拼接的 source_id 拆成 chunk id 集合。 */
    // source_id 拆解：LightRAG 用 <SEP> 把多个来源 chunk 拼在一个字符串里
    private void collectChunks(String sourceId, Set<String> out) {
        // null / 空白直接跳过，避免 split 出无意义片段
        if (sourceId == null || sourceId.isBlank()) return;
        // 按 GRAPH_FIELD_SEP 拆分
        for (String part : sourceId.split(FIELD_SEP)) {
            // 去空白，防止拼接时留下的空格污染 chunk id
            String cid = part.trim();
            // 只收 chunk id：实体/关系的 source_id 里可能混入非 chunk 值
            // "-chunk-" 是 LightRAG chunk id 的固定中缀，用它做格式判定
            if (cid.contains("-chunk-")) out.add(cid);
        // 拆分片段遍历结束
        }
    // collectChunks 方法结束
    }

    /** null 安全的字符串取值。 */
    // 取值工具：驱动返回的字段可能为 null，统一转成空串省去调用方判空
    private String str(Object o) {
        // null → 空串；否则用 String.valueOf 做通用转换
        return o == null ? "" : String.valueOf(o);
    // str 方法结束
    }
// TopicBindingService 类结束
}
