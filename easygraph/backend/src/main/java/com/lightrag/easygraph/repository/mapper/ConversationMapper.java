// 定义当前接口所属的 Java 包路径
package com.lightrag.easygraph.repository.mapper;

/*
 * ============================================================================
 * ConversationMapper —— conversation 表的 DAO（MyBatis-Plus BaseMapper）
 * ============================================================================
 * conversation 表存"问答会话"本身：属于哪个主题/子主题、标题、
 * 会话记忆压缩摘要（summary_text / summary_msg_count）、归档状态。
 *
 * 继承 BaseMapper<Conversation> 后自带 insert / updateById / selectById /
 * deleteById 等内置 CRUD；下面只补前端列表页和统计需要的自定义 SQL。
 */

// 导入 MyBatis-Plus 基类
// BaseMapper：泛型父接口，提供 insert / selectById / updateById / deleteById 等内置 CRUD
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 Conversation 实体
// 实体决定本 Mapper 操作哪张表（表名来自实体上的 @TableName）
import com.lightrag.easygraph.domain.Conversation;
// 导入 MyBatis 注解
// Mapper：告诉 MyBatis 这是一个 Mapper 接口，由框架生成实现类
import org.apache.ibatis.annotations.Mapper;
// Param：给方法参数命名，供 XML 中 #{topicId} 占位符绑定
import org.apache.ibatis.annotations.Param;

// 导入 Java List 接口
// List：查询结果是多行时用它承载，保持有序可遍历
import java.util.List;

// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 ConversationMapper 接口继承 BaseMapper<Conversation>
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
                                                // 第二个参数：子主题 id，NULL 表示整个主题不细分
                                                @Param("subTopicId") String subTopicId);

    /**
     * 统计某主题的"active"会话数（首页卡片显示用）。
     */
    long countActiveByTopicId(@Param("topicId") String topicId);
// 接口定义的右花括号
}