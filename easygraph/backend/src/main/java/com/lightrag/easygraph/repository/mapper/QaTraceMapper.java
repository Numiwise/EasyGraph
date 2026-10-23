// 定义当前类所属的Java包路径
package com.lightrag.easygraph.repository.mapper;

// 导入 MyBatis-Plus 基类
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 QaTrace 实体
import com.lightrag.easygraph.domain.QaTrace;
// 导入 MyBatis 注解
// Mapper：标记本接口为 Mapper，启动时生成代理实现
import org.apache.ibatis.annotations.Mapper;
// Param：给方法参数命名，供 SQL 中 #{topicId} 占位符绑定
import org.apache.ibatis.annotations.Param;
// Select：把 SQL 直接写在方法上，适合这种一句话的简单查询，省去 XML 文件
import org.apache.ibatis.annotations.Select;

// 导入 Java List 接口
import java.util.List;

// 文件顶部的多行注释块（说明 QaTraceMapper 的设计背景）
/*
 * ============================================================================
 * QaTraceMapper —— qa_trace 表的 MyBatis-Plus DAO
 * ============================================================================
 * qa_trace 表存"问答链路追踪"：每次 /api/ask 的检索模式、命中 chunk 数、
 * 耗时、错误信息等，供排障与质量分析。
 *
 * SQL 提供方式：selectByTopicId 用 @Select 注解内联 SQL（简单查询不值得开 XML）；
 * 其余复用 BaseMapper 的 selectById / insert / selectList。
 * ============================================================================
 */

/**
 * qa_trace 表的 MyBatis-Plus Mapper。
 *
 * 复用 BaseMapper 的 selectById / insert / selectList。
 * 新增 selectByTopicId 用于"列某主题全部 trace"。
 */
// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 QaTraceMapper 接口继承 BaseMapper<QaTrace>
public interface QaTraceMapper extends BaseMapper<QaTrace> {

    /**
     * 列某主题的 trace（按时间倒序，最多 limit 条）。
     * 限 limit 上限 500 防止一次拉太多。
     */
    // @Select 注解内联 SQL，按主题 id 查询 trace 列表
    @Select("SELECT * FROM qa_trace WHERE topic_id = #{topicId} ORDER BY created_at DESC LIMIT #{limit}")
    // selectByTopicId 方法声明
    List<QaTrace> selectByTopicId(@Param("topicId") String topicId, @Param("limit") int limit);
// 接口定义的右花括号
}
