// 定义当前接口所属的 Java 包路径
package com.lightrag.easygraph.repository.mapper;

/*
 * ============================================================================
 * MessageMapper —— message 表的 DAO
 * ============================================================================
 * message 表存会话里的每一条消息：属于哪个会话、role（user/ai/system）、
 * 文本内容、在会话中的顺序号 position。
 *
 * 继承 MyBatis-Plus BaseMapper<Message> 后自带 insert / selectById /
 * updateById / deleteById 等内置 CRUD；下面只补按会话维度查询需要的自定义 SQL。
 */

// 导入 MyBatis-Plus 基类
// BaseMapper：提供 insert / selectById / updateById / deleteById 等内置 CRUD
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 Message 实体
// 实体上的 @TableName 决定本 Mapper 操作 message 表
import com.lightrag.easygraph.domain.Message;
// 导入 MyBatis 注解
// Mapper：标记本接口为 Mapper，启动扫描时生成代理实现
import org.apache.ibatis.annotations.Mapper;
// Param：给参数命名，供 SQL 占位符 #{conversationId} 绑定
import org.apache.ibatis.annotations.Param;

// 导入 Java List 接口
// List：一行一条消息，查询结果用 List 承载
import java.util.List;

// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 MessageMapper 接口继承 BaseMapper<Message>
public interface MessageMapper extends BaseMapper<Message> {

    /**
     * 查某会话的所有消息，按 position ASC。
     */
    List<Message> selectByConversationId(@Param("conversationId") String conversationId);

    /**
     * 查某会话某 position 之后的消息（用于"自上次摘要以来"的范围）。
     */
    List<Message> selectByConvFromPosition(@Param("conversationId") String conversationId,
                                          // 第二个参数：起始顺序号，只取 position 大于它的消息
                                          @Param("fromPosition") int fromPosition);

    /**
     * 统计某会话的消息数（role=user/ai 都算，system 不算）。
     */
    long countByConversationId(@Param("conversationId") String conversationId);

    /**
     * 某会话的最大 position（-1 = 没有任何消息）。
     */
    int maxPosition(@Param("conversationId") String conversationId);
// 接口定义的右花括号
}