// 定义当前类所属的Java包路径
package com.lightrag.easygraph.repository.mapper;

// 文件顶部的多行注释块（说明 TopicFileMapper 的设计背景）
/*
 * ============================================================================
 * TopicFileMapper —— topic_file 表的 DAO（MyBatis-Plus BaseMapper）
 * ============================================================================
 * topic_file 表存上传的文档台账：文件名、存储路径、LightRAG doc_id、
 * 抽取状态与实体/关系数量、去重 share_key 等。
 *
 * 继承 BaseMapper<TopicFile> 后自动获得 insert / updateById / selectById /
 * deleteById 等内置 CRUD；下面只补列表页、统计、软删等需要的自定义 SQL。
 *
 * 升级（迁移后）：
 *   - 加了 sub_topic_id 查询（按子主题看文件）
 *   - 加了 share_key 查询（跨主题找同文件）
 *   - 加了 selectAll（文档管理页）
 *   - 加了软删、existsByDedupKey（跨主题去重）
 *
 * ============================================================================
 */

// 导入 MyBatis-Plus 基类
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 TopicFile 实体
import com.lightrag.easygraph.domain.TopicFile;
// 导入 MyBatis 注解
// Mapper：标记本接口是 MyBatis 的 Mapper，启动扫描时为其生成代理实现
import org.apache.ibatis.annotations.Mapper;
// Param：给方法参数起名字，供 SQL 里 #{topicId} 这类占位符取值
import org.apache.ibatis.annotations.Param;

// 导入 Java List 接口
import java.util.List;

// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 TopicFileMapper 接口继承 BaseMapper<TopicFile>
public interface TopicFileMapper extends BaseMapper<TopicFile> {

    /**
     * 查某主题的所有文件，按更新时间倒序。
     */
    // selectByTopicId 方法声明，按主题 id 查询文件列表
    List<TopicFile> selectByTopicId(@Param("topicId") String topicId);

    /**
     * 查某主题 + status='extracted' 的文件，用于"已抽取文件列表"。
     */
    // selectByTopicIdAndStatus 方法声明，按主题 id 和状态查询文件列表
    List<TopicFile> selectByTopicIdAndStatus(@Param("topicId") String topicId,
                                            // 第二个参数：抽取状态，过滤 pending / extracted / failed 等
                                            @Param("status") String status);

    /**
     * 统计某主题的"已抽取"文件数（用于首页卡片数字）。
     */
    // countExtractedByTopicId 方法声明，统计已抽取文件数量
    long countExtractedByTopicId(@Param("topicId") String topicId);

    /**
     * 按子主题看文件（TopicView 的"某子主题 tab"用）。
     */
    // selectByTopicAndSubTopic 方法声明，按主题和子主题查询文件列表
    List<TopicFile> selectByTopicAndSubTopic(@Param("topicId") String topicId,
                                              // 第二个参数：子主题 id，NULL 表示该主题下不细分
                                              @Param("subTopicId") String subTopicId);

    /**
     * 按 share_key 找跨主题引用（文档管理页"哪些主题引用了这份文件"）。
     */
    // selectByShareKey 方法声明，按共享键查询文件列表
    List<TopicFile> selectByShareKey(@Param("shareKey") String shareKey);

    /**
     * 列全部文件（文档管理页"所有文档"）。
     */
    // selectAll 方法声明，查询所有文件（带限制）
    List<TopicFile> selectAll(@Param("limit") int limit);

    /**
     * 按文件名回查台账（问答引用 [n] 跳文档详情页用）。
     * 文件名可能带路径前缀，SQL 用 LIKE '%name' 兜底；完全匹配的排在最前。
     */
    List<TopicFile> selectByFilename(@Param("name") String name,
                                     // 可选主题 id：同一份文件可能被多个主题引用，优先返回当前主题那条
                                     @Param("topicId") String topicId);

    /**
     * 按 id 软删。
     */
    // softDeleteById 方法声明，软删除文件
    int softDeleteById(@Param("id") String id);

    /**
     * 检查同主题 / 子主题是否已有此 share_key（用于 shareToSubTopic 去重）。
     * @return >0 表示已有记录
     */
    // existsByDedupKey 方法声明，检查去重键是否存在
    int existsByDedupKey(@Param("topicId") String topicId,
                         // 第二个参数：子主题 id，参与"同一子主题内是否已引用"的判断
                         @Param("subTopicId") String subTopicId,
                         // 第三个参数：跨主题共享键，即 content_hash 前 32 位
                         @Param("shareKey") String shareKey);

    /**
     * 分页版列表：按 topicId/subTopicId/status 过滤后取一页（带 OFFSET）。
     * 用户要求："一页 20 个文档，加页面跳转、下一页"。
     */
    // listWithFilters 方法声明，带过滤条件的分页查询
    List<TopicFile> listWithFilters(@Param("topicId") String topicId,
                                   // 第二个参数：子主题 id 过滤条件，可为 NULL
                                   @Param("subTopicId") String subTopicId,
                                   // 第三个参数：抽取状态过滤条件，可为 NULL
                                   @Param("status") String status,
                                   // 第四个参数：本页最多返回多少条（SQL LIMIT）
                                   @Param("limit") int limit,
                                   // 第五个参数：跳过多少条（SQL OFFSET），由页码换算得出
                                   @Param("offset") int offset);

    /**
     * 分页版列表的总数（同条件 count）。
     */
    // countWithFilters 方法声明，带过滤条件的统计查询
    long countWithFilters(@Param("topicId") String topicId,
                          // 第二个参数：子主题 id 过滤条件，与列表查询保持一致
                          @Param("subTopicId") String subTopicId,
                          // 第三个参数：抽取状态过滤条件，与列表查询保持一致
                          @Param("status") String status);
// 接口定义的右花括号
}
