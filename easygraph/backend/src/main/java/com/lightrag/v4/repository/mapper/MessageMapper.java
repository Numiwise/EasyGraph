package com.lightrag.v4.repository.mapper;

/*
 * ============================================================================
 * MessageMapper —— message 表的 DAO
 * ============================================================================
 */

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.Message;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface MessageMapper extends BaseMapper<Message> {

    /**
     * 查某会话的所有消息，按 position ASC。
     */
    List<Message> selectByConversationId(@Param("conversationId") String conversationId);

    /**
     * 查某会话某 position 之后的消息（用于"自上次摘要以来"的范围）。
     */
    List<Message> selectByConvFromPosition(@Param("conversationId") String conversationId,
                                          @Param("fromPosition") int fromPosition);

    /**
     * 统计某会话的消息数（role=user/ai 都算，system 不算）。
     */
    long countByConversationId(@Param("conversationId") String conversationId);

    /**
     * 某会话的最大 position（-1 = 没有任何消息）。
     */
    int maxPosition(@Param("conversationId") String conversationId);
}