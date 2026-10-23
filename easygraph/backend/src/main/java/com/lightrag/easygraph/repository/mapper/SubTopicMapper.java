// 定义当前类所属的Java包路径
package com.lightrag.easygraph.repository.mapper;

// 文件顶部的多行注释块（说明 SubTopicMapper 的设计背景）
/*
 * ============================================================================
 * SubTopicMapper —— sub_topic 表的 mapper
 * ============================================================================
 *
 * 一句话：继承 BaseMapper<SubTopic> 拿到全部 CRUD；多加一个 selectByTopicId 自定义查询。
 *
 * 谁调它？
 *   - TopicService
 *   - ChatController（查 label）
 *   - OrchestratorController（查 label）
 *
 * (1) 为什么 selectByTopicId 要写 XML 而不是用 queryWrapper？
 *     MyBatis-Plus 的 LambdaQueryWrapper 也能拼 "WHERE topic_id=?"，
 *     但 EasyGraph 选择 XML 是因为：
 *       a) SQL 写在 XML 里更"集中"、易审
 *       b) 复杂 ORDER BY / 过滤在 XML 里写更清晰
 *
 * ============================================================================
 */

// BaseMapper —— MyBatis-Plus 提供的 DAO 基类（自带 CRUD 方法）
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// SubTopic —— 子主题实体（本 mapper 对应的表）
import com.lightrag.easygraph.domain.SubTopic;
// Mapper —— MyBatis 注解（标记本接口是 DAO）
import org.apache.ibatis.annotations.Mapper;
// Param —— MyBatis 注解（XML 里参数占位符 #{x} 用 x 对应接口方法参数）
import org.apache.ibatis.annotations.Param;

// List —— java.util.List 接口（selectByTopicId 返回值类型）
import java.util.List;

/**
 * SubTopic 表的 mapper。
 *
 * 继承 BaseMapper<SubTopic> 拿到通用 CRUD；再加 selectByTopicId 自定义查询（写在 XML）。
 */
// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 SubTopicMapper 接口继承 BaseMapper<SubTopic>
public interface SubTopicMapper extends BaseMapper<SubTopic> {

    /**
     * 按 topic_id 查所有 SubTopic，按 order_idx 升序。
     *
     * @param topicId 父主题 id
     * @return List<SubTopic>（可能为空）
     *
     * XML 路径：src/main/resources/mapper/SubTopicMapper.xml
     * SQL：
     *   SELECT * FROM sub_topic
     *   WHERE topic_id = #{topicId}
     *   ORDER BY order_idx ASC
     */
    // selectByTopicId 方法声明，按主题 id 查询子主题列表
    List<SubTopic> selectByTopicId(@Param("topicId") String topicId);
// 接口定义的右花括号
}
