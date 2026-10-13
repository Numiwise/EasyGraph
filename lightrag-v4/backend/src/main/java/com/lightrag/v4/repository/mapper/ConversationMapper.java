package com.lightrag.v4.repository.mapper;

/*
 * ============================================================================
 * ConversationMapper —— conversation 表的 DAO（MyBatis-Plus BaseMapper）
 * ============================================================================
 */

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.Conversation;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface ConversationMapper extends BaseMapper<Conversation> {

    /**
     * 列某主题的所有会话（按 updatedAt DESC）。
     */
    List<Conversation> selectByTopicId(@Param("topicId") String topicId);

    /**
     * 列全部会话（按 updatedAt DESC）——历史会话列表页用。
     */
    List<Conversation> selectAll();

    /**
     * 列某主题 + 子主题的会话。
     */
    List<Conversation> selectByTopicAndSubTopic(@Param("topicId") String topicId,
                                                @Param("subTopicId") String subTopicId);

    /**
     * 统计某主题的"active"会话数（首页卡片显示用）。
     */
    long countActiveByTopicId(@Param("topicId") String topicId);
}