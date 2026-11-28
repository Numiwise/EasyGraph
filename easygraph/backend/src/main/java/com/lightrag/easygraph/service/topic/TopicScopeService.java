// 包路径：主题相关服务
package com.lightrag.easygraph.service.topic;

/*
 * ============================================================================
 * TopicScopeService —— 把「用户勾选的主题」翻译成「允许的知识对象范围」
 * ============================================================================
 *
 * 为什么需要它：
 *   LightRAG 是单实例单大图，召回结果天然包含所有主题的内容。多选主题如果只
 *   当参数传下去，答案仍会串主题。必须在召回之后、合并/重排/拼 prompt 之前，
 *   用壳侧维护的映射（topic_binding + topic_file）把不属于所选主题的对象裁掉。
 *
 * 过滤口径（与用户要求一致：确保只把所选主题的 chunk 交给 LLM）：
 *   chunk    —— chunk_id 形如 doc-<md5>-chunk-NNN，md5 必须属于所选主题的文档
 *   entity   —— 实体名（归一化小写）必须出现在所选主题的 entity 映射里
 *   relation —— 两端实体名排序后的 pair 必须出现在所选主题的 relation 映射里
 *
 * 未选主题（topicIds 为空）：不做任何过滤，保持"全图问答"的旧行为。
 * ============================================================================
 */

// TopicFile —— 主题文件台账实体，提供 share_key 作为 chunk 过滤的第二道保险
import com.lightrag.easygraph.domain.TopicFile;
// Neo4jClient —— 按 sub_<id> label 取图侧实体/关系 key（子主题收窄的第二路口径）
import com.lightrag.easygraph.client.Neo4jClient;
// TopicBindingMapper —— 查 topic_binding 里的 entity / relation key 与文档 md5
import com.lightrag.easygraph.repository.mapper.TopicBindingMapper;
// TopicFileMapper —— 查 topic_file 台账，补全允许的文档指纹
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// Logger —— SLF4J 日志接口，打印三类过滤前后的条数
import org.slf4j.Logger;
// LoggerFactory —— 日志工厂，按类名创建 logger
import org.slf4j.LoggerFactory;
// Service —— 标记本类为 Spring 业务组件，由 IOC 容器托管
import org.springframework.stereotype.Service;

// ArrayList —— 构建保持插入顺序的结果列表
import java.util.ArrayList;
// LinkedHashMap —— 去重时保留首次出现顺序（chunk 引用编号才稳定）
import java.util.LinkedHashMap;
// LinkedHashSet —— 白名单集合，去重且保留数据库返回顺序
import java.util.LinkedHashSet;
// List —— 方法入参与返回值的集合类型
import java.util.List;
// Locale —— toLowerCase 指定 ROOT，避免区域化大小写差异
import java.util.Locale;
// Map —— LightRAG 返回的 chunk/entity/relation 都是松散 map 结构
import java.util.Map;
// Set —— 三类白名单的容器类型
import java.util.Set;

/** 主题范围解析 + 召回结果过滤。 */
// @Service：注册为 Spring Bean，问答编排链在召回后调用它裁剪结果
@Service
// 声明主题作用域服务类
public class TopicScopeService {

    // 本类专属 Logger；过滤前后的条数都打在 [TopicScope] 前缀下，便于核对是否误杀
    private static final Logger log = LoggerFactory.getLogger(TopicScopeService.class);

    // 映射表 Mapper：按主题批量取 entity / relation / doc md5 标记
    private final TopicBindingMapper bindingMapper;

    // 文件台账 Mapper：补 share_key，作为 chunk 过滤的第二道保险
    private final TopicFileMapper topicFileMapper;

    // 映射维护服务：历史主题没有映射时触发同步回填
    private final TopicBindingService bindingService;

    // Neo4j 客户端：子主题收窄时按 sub_<id> label 补齐图侧实体/关系 key
    private final Neo4jClient neo4j;

    // 构造器注入四个依赖；全部 final，保证过滤期间使用的映射来源一致
    public TopicScopeService(TopicBindingMapper bindingMapper,
                             // 参数 2：文件台账 Mapper
                             TopicFileMapper topicFileMapper,
                             // 参数 3：映射回填服务
                             TopicBindingService bindingService,
                             // 参数 4：Neo4j 客户端（子主题 label 口径）
                             Neo4jClient neo4j) {
        // 保存映射表 Mapper
        this.bindingMapper = bindingMapper;
        // 保存文件台账 Mapper
        this.topicFileMapper = topicFileMapper;
        // 保存映射回填服务
        this.bindingService = bindingService;
        // 保存 Neo4j 客户端
        this.neo4j = neo4j;
    // 构造器结束：四个 final 依赖已全部绑定
    }

    /**
     * 主题范围。unrestricted=true 表示"未选主题，不做过滤"。
     */
    public static class Scope {
        /** 是否不限范围（未选主题）。 */
        public boolean unrestricted;
        /** 允许的实体 key（小写）。 */
        public final Set<String> entityKeys = new LinkedHashSet<>();
        /** 允许的关系 key（两端排序 + \u0001 连接）。 */
        public final Set<String> relationKeys = new LinkedHashSet<>();
        /** 允许的文档 md5（chunk 过滤依据）。 */
        public final Set<String> docMd5s = new LinkedHashSet<>();
        /** 所选主题的 id（回显/日志用）。 */
        public final List<String> topicIds = new ArrayList<>();
        /** 所选子主题 id（空 = 未细分到子主题，不过滤子主题）。 */
        public String subTopicId;
    // 内部静态类 Scope 结束：五类字段声明完毕
    }

    /**
     * 解析所选主题的范围。
     *
     * 步骤：
     *   1) 无主题 → unrestricted；
     *   2) 确保映射存在（无映射的历史主题同步回填一次）；
     *   3) 取 entity / relation key 与文档 md5；
     *   4) 补 topic_file 的 share_key（双保险：映射表缺 chunk 行时仍能按文档过滤）。
     *
     * 出错后果：数据库异常时退化为"严格空范围"（宁可少答，不串主题），并记 ERROR。
     */
    // 范围解析入口：问答开始前调用一次，结果贯穿整条召回与拼 prompt 链路
    public Scope resolve(List<String> topicIds) {
        // 先建空范围对象，后续往三个集合里填白名单
        Scope scope = new Scope();
        // 一个主题都没选 = 用户要全图问答，直接放开过滤
        if (topicIds == null || topicIds.isEmpty()) {
            // 标记"不限范围"，下游所有 filter 方法会原样返回召回结果
            scope.unrestricted = true;
            // 提前返回，省掉后续所有数据库查询
            return scope;
        // 未选主题分支结束
        }
        // 只保留有效 id
        // 过滤 null / 空白 id，避免拼进 SQL 变成无效 in 条件
        for (String t : topicIds) {
            // 有效 id 去空格后收进范围对象，日志与查询都用这份清洗后的列表
            if (t != null && !t.isBlank()) scope.topicIds.add(t.trim());
        // id 清洗循环结束
        }
        // 清洗后一个有效 id 都没有（前端传了空串数组）也按"不限范围"处理
        if (scope.topicIds.isEmpty()) {
            // 放开过滤，保持旧行为
            scope.unrestricted = true;
            // 提前返回
            return scope;
        // 清洗后为空的分支结束
        }

        // 任何数据库异常都要兜底，不能让问答直接 500
        try {
            // 历史主题第一次被问到时补映射（同步，换来第一次就准确）
            // 幂等：已有映射的主题不会重复回填；失败在内部只打 warn
            bindingService.ensureBindings(scope.topicIds);

            // entity 白名单：从 topic_binding 批量取，再统一小写归一化
            scope.entityKeys.addAll(normalizeAll(
                    // 按主题 + 类型 entity 查 obj_key；一次 SQL 覆盖全部所选主题
                    bindingMapper.selectKeysByTopics(scope.topicIds, "entity")));
            // relation 白名单：key 已按"两端排序 + 控制符"编码，查询侧直接用同一编码比对
            scope.relationKeys.addAll(bindingMapper.selectKeysByTopics(scope.topicIds, "relation"));
            // 文档 md5 白名单：chunk_id 里能解析出 md5，用它判断 chunk 归属
            scope.docMd5s.addAll(bindingMapper.selectDocMd5ByTopics(scope.topicIds));

            // 双保险：topic_file 里记录的 share_key 一定属于所选主题的文档
            // 遍历每个主题的文件台账，把 share_key 也当作允许的文档指纹
            for (String tid : scope.topicIds) {
                // 取该主题下全部文件行（含共享进来的引用行）
                for (TopicFile tf : topicFileMapper.selectByTopicId(tid)) {
                    // share_key 非空才有效，旧的脏数据可能为 null
                    if (tf.getShareKey() != null && !tf.getShareKey().isBlank()) {
                        // 加进 md5 白名单：映射表漏写 chunk 行时仍能按文档放行
                        scope.docMd5s.add(tf.getShareKey().trim());
                    // 单个文件行的 share_key 判断结束
                    }
                // 单个主题的文件台账遍历结束
                }
            // 全部所选主题的台账遍历结束
            }
            // 打印范围规模：过滤过严（数字异常小）或过松时，先看这行
            log.info("[TopicScope] topics={} entity={} relation={} docs={}",
                    // 日志参数：所选主题与三类白名单的规模
                    scope.topicIds, scope.entityKeys.size(), scope.relationKeys.size(), scope.docMd5s.size());
            // 三张白名单全空 = 该主题没有任何已抽取文档（或回填失败）。
            // 此时严格模式会把召回内容全裁掉，用户看到的就是"有召回但答不出"，
            // 用 WARN 把原因钉在日志里，避免再去翻 Neo4j / 映射表
            if (scope.entityKeys.isEmpty() && scope.relationKeys.isEmpty() && scope.docMd5s.isEmpty()) {
                // 明确指出是"主题内没有可用映射"而不是"检索不到"
                log.warn("[TopicScope] 主题 {} 映射为空：本次严格过滤会丢弃全部召回内容，"
                        // 续行：给出排查方向
                        + "请确认该主题下有已抽取成功的文档", scope.topicIds);
            }
            // 返回填好的范围
            return scope;
        // 查库失败（连接池耗尽、SQL 超时、表结构不一致等）
        } catch (Exception ex) {
            // 解析失败：保持空集合 = 严格过滤（不返回 unrestricted，避免串主题）
            // 代价是本次可能答不出内容，但绝不会把别的主题的知识泄漏给用户
            log.error("[TopicScope] 范围解析失败，按严格空范围处理: {}", ex.getMessage());
            // 空集合 + unrestricted=false，即"严格空范围"
            return scope;
        // catch 分支结束：异常已转成严格空范围
        }
    // resolve 方法结束
    }

    /**
     * 解析所选主题 + 子主题的范围（在主题范围之上做**收窄**）。
     *
     * 语义（PROJECT_GUIDE §7.2「子主题视角的检索过滤」）：
     *   - 选了子主题 = 在主题白名单之上再叠一层「属于该子主题」的条件；
     *   - 结果必须同时满足「属于该主题」且「属于该子主题」，子主题过滤是**收窄**不是替代；
     *   - 未选主题时不做任何过滤（与 resolve(topicIds) 行为一致）。
     *
     * 实体/关系用两路口径取交集（更稳）：
     *   ① topic_binding 里 sub_topic_id = 该子主题的行（文档级归属，最准）；
     *   ② Neo4j 上带 sub_<id> label 的节点（文档归属级切片，能覆盖"共享实体"）。
     *   两者取并集，避免"某实体只出现在图上但映射表没记"时被误裁。
     *
     * 块（chunk）按该子主题下文档的 md5 白名单裁剪，与主题级过滤同一机制，只是粒度更细。
     *
     * @param topicIds   所选主题 id（可多选）
     * @param subTopicId 子主题 id（空 = 只做主题级过滤）
     * @return 收窄后的范围；异常时退化为"严格空范围"，绝不放行越界内容
     */
    // 子主题范围解析入口：选了子主题时在主题范围之上做收窄
    public Scope resolve(List<String> topicIds, String subTopicId) {
        // 先按主题级口径解析，拿到主题白名单（这一步的结果是收窄的基准）
        Scope scope = resolve(topicIds);
        // 没选主题：不细分，直接返回主题级范围（全图问答语义不变）
        if (scope.unrestricted) return scope;
        // 子主题为空：只做主题级过滤，不做子主题收窄
        if (subTopicId == null || subTopicId.isBlank()) return scope;
        // 记下本次的子主题，供日志与回显使用
        scope.subTopicId = subTopicId.trim();

        // 子主题收窄任何一步出错都退化为"严格空范围"：宁可答不出，也不能串子主题
        try {
            // ① 映射表口径：该子主题在这个主题下的实体 key（查询已按 topic_id 限定，天然在主题范围内）
            Set<String> subEntities = normalizeAll(
                    bindingMapper.selectKeysByTopicsAndSubTopic(scope.topicIds, scope.subTopicId, "entity"));
            // ② 映射表口径：该子主题在这个主题下的关系 key
            Set<String> subRelations = new LinkedHashSet<>(
                    bindingMapper.selectKeysByTopicsAndSubTopic(scope.topicIds, scope.subTopicId, "relation"));
            // ③ 映射表口径：该子主题在这个主题下的文档 md5（chunk 过滤依据）
            Set<String> subDocs = new LinkedHashSet<>(
                    bindingMapper.selectDocMd5ByTopicsAndSubTopic(scope.topicIds, scope.subTopicId));

            // ④ 图侧口径：带 sub_<id> label 的实体/关系。
            //   Neo4j 查询同时限定了 topic_ 与 sub_ 两个 label，结果天然落在「主题 ∩ 子主题」内，
            //   所以它**不能**再与主题白名单求交集 —— 交集会把"映射表没记、但图上有"的实体误裁掉。
            //   只在主主题上取（子主题从属于单个主题），跨主题提问时子图不适用。
            Set<String> graphEntities = new LinkedHashSet<>();
            // 图侧关系 key
            Set<String> graphRelations = new LinkedHashSet<>();
            if (scope.topicIds.size() == 1) {
                // 主主题 id
                String tid = scope.topicIds.get(0);
                // 图侧实体名（归一化规则与写入侧一致）
                graphEntities = normalizeAll(neo4j.entityKeysByTopicSubLabel(tid, scope.subTopicId));
                // 图侧关系 key（编码规则与写入侧一致）
                graphRelations = new LinkedHashSet<>(
                        neo4j.relationKeysByTopicSubLabel(tid, scope.subTopicId));
            // 跨主题：不做图侧补齐，只用映射表口径
            }

            // ⑤ 台账口径（双保险）：该子主题下的文档清单。
            //   跨主题共享进来的文档没有自己的 topic_binding 行（不重复抽取），
            //   只在 topic_file 里留了一条归属记录；靠它把这类文档补进 md5 白名单。
            //   doc_id 形如 doc-<md5>，取掉前缀就是 chunk_id 里那段 md5。
            for (String tid : scope.topicIds) {
                // 取该主题 + 该子主题下的全部文件行
                for (TopicFile tf : topicFileMapper.selectByTopicAndSubTopic(tid, scope.subTopicId)) {
                    // doc_id 里的 md5
                    String md5 = TopicBindingService.md5Of(tf.getDocId());
                    // md5 非空才有效
                    if (!md5.isEmpty()) subDocs.add(md5);
                    // share_key 非空也一并记上（与主题级口径保持一致）
                    if (tf.getShareKey() != null && !tf.getShareKey().isBlank()) {
                        // 加进子主题 md5 白名单
                        subDocs.add(tf.getShareKey().trim());
                    // 单个文件行的 share_key 判断结束
                    }
                // 单个主题的台账遍历结束
                }
            // 全部所选主题的台账遍历结束
            }

            // ===== 收窄：主题白名单 → 「主题 ∩ 子主题」 =====
            // 实体：主题白名单 ∩ 映射表子主题口径，再并上图侧口径。
            //   图侧那部分已经是「主题 ∩ 子主题」，并进来是为了补上"映射表漏记"的实体。
            Set<String> keptEntities = new LinkedHashSet<>(scope.entityKeys);
            // 先与映射表子主题口径求交集
            keptEntities.retainAll(subEntities);
            // 再并上图侧口径（已在主题与子主题范围内）
            keptEntities.addAll(graphEntities);
            // 关系：同实体口径
            Set<String> keptRelations = new LinkedHashSet<>(scope.relationKeys);
            // 先与映射表子主题口径求交集
            keptRelations.retainAll(subRelations);
            // 再并上图侧口径
            keptRelations.addAll(graphRelations);
            // 文档：主题白名单 ∩ 子主题口径。
            //   映射表口径与台账口径都已按 topic_id 限定，天然在主题范围内，
            //   这里与主题白名单求交，保证"子主题过滤是主题过滤的收窄"这一条始终成立。
            Set<String> keptDocs = new LinkedHashSet<>(scope.docMd5s);
            // 与子主题文档口径求交集
            keptDocs.retainAll(subDocs);

            // 写回范围对象（三类白名单换成收窄后的集合）
            scope.entityKeys.clear();
            // 实体白名单换成收窄结果
            scope.entityKeys.addAll(keptEntities);
            scope.relationKeys.clear();
            // 关系白名单换成收窄结果
            scope.relationKeys.addAll(keptRelations);
            scope.docMd5s.clear();
            // 文档白名单换成收窄结果
            scope.docMd5s.addAll(keptDocs);

            // 打印收窄后的规模：与主题级日志对照就能看出"这次收窄掉了多少"
            log.info("[TopicScope] 子主题收窄 topic={} sub={} entity={} relation={} docs={}",
                    // 日志参数：主题、子主题与收窄后三类白名单的规模
                    scope.topicIds, scope.subTopicId, scope.entityKeys.size(),
                    scope.relationKeys.size(), scope.docMd5s.size());
            // 收窄后全空：说明该子主题下没有可用映射，用 WARN 把原因钉在日志里
            if (scope.entityKeys.isEmpty() && scope.relationKeys.isEmpty() && scope.docMd5s.isEmpty()) {
                log.warn("[TopicScope] 子主题 {} 在主题 {} 下映射为空：本次严格过滤会丢弃全部召回内容",
                        // 续行：主题与子主题
                        scope.subTopicId, scope.topicIds);
            }
            // 返回收窄后的范围
            return scope;
        // 查库 / 图查询失败
        } catch (Exception ex) {
            // 收窄失败：清空三类白名单 = 严格空范围，宁可少答也不串子主题
            log.error("[TopicScope] 子主题范围解析失败，按严格空范围处理: {}", ex.getMessage());
            // 清空实体白名单
            scope.entityKeys.clear();
            // 清空关系白名单
            scope.relationKeys.clear();
            // 清空文档白名单
            scope.docMd5s.clear();
            // 返回严格空范围
            return scope;
        // catch 分支结束：异常已转成严格空范围
        }
    // resolve(topicIds, subTopicId) 方法结束
    }

    /**
     * 过滤 chunk 列表（保持原顺序）。
     *
     * @param chunks LightRAG 返回的 chunk 列表（字段兼容 id/chunk_id、content/text）
     * @param scope  主题范围
     * @return 属于所选主题的 chunk；unrestricted 时原样返回
     */
    // chunk 过滤：chunk 是拼 prompt 的主要依据，必须最先裁干净
    public List<Map<String, Object>> filterChunks(List<Map<String, Object>> chunks, Scope scope) {
        // null 视为没有召回结果，返回空列表而不是 null，省得调用方判空
        if (chunks == null) return List.of();
        // 未选主题：保留全部 chunk（全图问答）
        if (scope.unrestricted) return chunks;
        // 结果容器，按原顺序收集通过的 chunk
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条判断归属
        for (Map<String, Object> c : chunks) {
            // 从 chunk_id（doc-<md5>-chunk-NNN）里解析出文档 md5
            String md5 = chunkMd5(c);
            // chunk id 解析不出 md5：严格模式下丢弃（无法证明属于所选主题）
            if (md5.isEmpty()) continue;
            // md5 在白名单里才保留；白名单来自映射表 + topic_file 双保险
            if (scope.docMd5s.contains(md5)) out.add(c);
        // chunk 遍历结束
        }
        // 打印过滤前后条数，便于发现"召回全是别的主题"这类异常
        log.info("[TopicScope] chunk 过滤 {} → {}", chunks.size(), out.size());
        // 返回保留顺序的过滤结果
        return out;
    // filterChunks 方法结束
    }

    /**
     * 过滤实体（prompt 与证据图都只保留所选主题的实体）。
     */
    // 实体过滤：实体表会拼进 system prompt，串主题等于把别主题的概念喂给模型
    public List<Map<String, Object>> filterEntities(List<Map<String, Object>> entities, Scope scope) {
        // 空输入直接返回空列表
        if (entities == null) return List.of();
        // 未选主题：不做过滤
        if (scope.unrestricted) return entities;
        // 结果容器
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条检查实体名
        for (Map<String, Object> e : entities) {
            // 兼容三种字段名：LightRAG 不同版本/端点返回的实体名键不一致
            String name = firstStr(e, "entity_name", "name", "entity_id");
            // 名字非空且归一化后命中白名单才保留（归一化规则与写入侧必须完全一致）
            if (!name.isBlank() && scope.entityKeys.contains(TopicBindingService.normEntity(name))) {
                // 收进结果
                out.add(e);
            // 单条实体的白名单判断结束
            }
        // entity 遍历结束
        }
        // 记录过滤规模
        log.info("[TopicScope] entity 过滤 {} → {}", entities.size(), out.size());
        // 返回过滤结果
        return out;
    // filterEntities 方法结束
    }

    /**
     * 过滤关系（两端都必须在所选主题的实体范围内）。
     */
    // 关系过滤：关系是图证据的一部分，方向无关，用排序后的 pair 做 key
    public List<Map<String, Object>> filterRelations(List<Map<String, Object>> relations, Scope scope) {
        // 空输入返回空列表
        if (relations == null) return List.of();
        // 未选主题：不过滤
        if (scope.unrestricted) return relations;
        // 结果容器
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条关系判断
        for (Map<String, Object> r : relations) {
            // 取源实体名（兼容 src_id / source 两种字段）
            String s = firstStr(r, "src_id", "source");
            // 取目标实体名（兼容 tgt_id / target）
            String t = firstStr(r, "tgt_id", "target");
            // 任一端缺失就无法定位关系归属，直接丢掉
            if (s.isBlank() || t.isBlank()) continue;
            // 按写入侧的编码规则生成关系 key（两端小写 + 字典序 + 控制符连接）
            String key = TopicBindingService.normRelation(s, t);
            // key 在白名单里才保留
            if (scope.relationKeys.contains(key)) out.add(r);
        // relation 遍历结束
        }
        // 记录过滤规模
        log.info("[TopicScope] relation 过滤 {} → {}", relations.size(), out.size());
        // 返回过滤结果
        return out;
    // filterRelations 方法结束
    }

    /**
     * 按 chunk / 实体 / 关系分别去重（合并阶段的实现）。
     * 单路召回时也会有重复（LightRAG 同一 chunk 可能命中多次），所以始终执行。
     */
    // chunk 去重：多路召回（local/global/naive）合并后同一段落常重复出现
    public List<Map<String, Object>> dedupChunks(List<Map<String, Object>> chunks) {
        // LinkedHashMap 既去重又保留首次出现顺序，引用编号才稳定
        Map<String, Map<String, Object>> seen = new LinkedHashMap<>();
        // 逐条建立 key → chunk 的映射
        for (Map<String, Object> c : chunks) {
            // 优先用 chunk_id 做去重键
            String cid = firstStr(c, "chunk_id", "id");
            // 无 id 的脏数据用正文做兜底 key，避免全部被丢弃
            String key = cid.isBlank() ? ("txt:" + firstStr(c, "content", "text")) : cid;
            // putIfAbsent：先到的保留，后到的同 key 直接忽略
            seen.putIfAbsent(key, c);
        // 去重遍历结束
        }
        // 用 map 的 value 重建有序列表
        return new ArrayList<>(seen.values());
    // dedupChunks 方法结束
    }

    /**
     * 从 chunk 里解析文档 md5：chunk_id 形如 doc-<md5>-chunk-001。
     * 兼容直接给 doc_md5 字段的实现。
     */
    // 静态解析工具：chunk_id 中段就是文档 md5，用于判断 chunk 属于哪篇文档
    public static String chunkMd5(Map<String, Object> c) {
        // 空对象无法解析
        if (c == null) return "";
        // 部分端点直接返回 doc_md5 字段，优先用它
        String direct = firstStr(c, "doc_md5");
        // 直接给值就不必再解析 id
        if (!direct.isBlank()) return direct;
        // 否则从 chunk_id / id 里解析
        String id = firstStr(c, "chunk_id", "id");
        // 只有 doc- 前缀的 id 才符合 doc-<md5>-chunk-NNN 约定
        if (id.startsWith("doc-")) {
            // 定位最后一个 "-chunk-" 的位置，避免 md5 里恰好含该子串造成误切
            int p = id.lastIndexOf("-chunk-");
            // 位置必须大于 4（"doc-" 的长度），否则切出来是空串
            if (p > 4) return id.substring(4, p);
        // "-chunk-" 定位分支结束
        }
        // 不符合约定就返回空串，由严格过滤丢弃
        return "";
    // chunkMd5 方法结束
    }

    /** 取第一个非空字段值。 */
    // 通用取值工具：多个候选键按顺序尝试，返回第一个有内容的值
    public static String firstStr(Map<String, Object> m, String... keys) {
        // 按候选键顺序尝试
        for (String k : keys) {
            // 取出原始值，null 表示该键不存在
            Object v = m.get(k);
            // 只处理非 null 值
            if (v != null) {
                // 统一转字符串并去首尾空白
                String s = String.valueOf(v).trim();
                // 非空即命中，直接返回
                if (!s.isEmpty()) return s;
            // 单个候选键的处理结束
            }
        // 候选键遍历结束
        }
        // 全部候选键都没值，返回空串（调用方按"无值"处理）
        return "";
    // firstStr 方法结束
    }

    /** 实体 key 批量归一化（小写 + 去空白）。 */
    // 归一化工具：写入侧与查询侧必须用同一套规则，否则大小写差异会导致全部过滤掉
    private Set<String> normalizeAll(List<String> keys) {
        // LinkedHashSet 去重并保持数据库返回顺序，方便日志核对
        Set<String> out = new LinkedHashSet<>();
        // null 输入（mapper 查不到）返回空集合而非报错
        if (keys == null) return out;
        // 逐个键归一化
        for (String k : keys) {
            // 非空键去空白 + 小写（Locale.ROOT 避免土耳其语等区域的大小写陷阱）
            if (k != null && !k.isBlank()) out.add(k.trim().toLowerCase(Locale.ROOT));
        // 键归一化遍历结束
        }
        // 返回归一化后的集合
        return out;
    // normalizeAll 方法结束
    }
// TopicScopeService 类结束
}
