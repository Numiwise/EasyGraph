package com.lightrag.v4.repository.mapper;

/*
 * ============================================================================
 * TopicFileMapper —— topic_file 表的 DAO（MyBatis-Plus BaseMapper）
 * ============================================================================
 *
 * 一句话：本类继承 MP BaseMapper，自动获得 insert / select / delete / update 等方法。
 *         加上少量按 topicId 查的便捷方法。
 *
 * V4 升级（V3 迁移后）：
 *   - 加了 sub_topic_id 查询（按子主题看文件）
 *   - 加了 share_key 查询（跨主题找同文件）
 *   - 加了 selectAll（文档管理页）
 *   - 加了软删、existsByDedupKey（跨主题去重）
 *
 * ============================================================================
 */

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.TopicFile;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface TopicFileMapper extends BaseMapper<TopicFile> {

    /**
     * 查某主题的所有文件，按更新时间倒序。
     */
    List<TopicFile> selectByTopicId(@Param("topicId") String topicId);

    /**
     * 查某主题 + status='extracted' 的文件，用于"已抽取文件列表"。
     */
    List<TopicFile> selectByTopicIdAndStatus(@Param("topicId") String topicId,
                                            @Param("status") String status);

    /**
     * 统计某主题的"已抽取"文件数（用于首页卡片数字）。
     */
    long countExtractedByTopicId(@Param("topicId") String topicId);

    /**
     * 按子主题看文件（TopicView 的"某子主题 tab"用）。
     */
    List<TopicFile> selectByTopicAndSubTopic(@Param("topicId") String topicId,
                                              @Param("subTopicId") String subTopicId);

    /**
     * 按 share_key 找跨主题引用（文档管理页"哪些主题引用了这份文件"）。
     */
    List<TopicFile> selectByShareKey(@Param("shareKey") String shareKey);

    /**
     * 列全部文件（文档管理页"所有文档"）。
     */
    List<TopicFile> selectAll(@Param("limit") int limit);

    /**
     * 按 id 软删。
     */
    int softDeleteById(@Param("id") String id);

    /**
     * 检查同主题 / 子主题是否已有此 share_key（用于 shareToSubTopic 去重）。
     * @return >0 表示已有记录
     */
    int existsByDedupKey(@Param("topicId") String topicId,
                         @Param("subTopicId") String subTopicId,
                         @Param("shareKey") String shareKey);

    /**
     * 分页版列表：按 topicId/subTopicId/status 过滤后取一页（带 OFFSET）。
     * 用户要求："一页 20 个文档，加页面跳转、下一页"。
     */
    List<TopicFile> listWithFilters(@Param("topicId") String topicId,
                                   @Param("subTopicId") String subTopicId,
                                   @Param("status") String status,
                                   @Param("limit") int limit,
                                   @Param("offset") int offset);

    /**
     * 分页版列表的总数（同条件 count）。
     */
    long countWithFilters(@Param("topicId") String topicId,
                          @Param("subTopicId") String subTopicId,
                          @Param("status") String status);
}