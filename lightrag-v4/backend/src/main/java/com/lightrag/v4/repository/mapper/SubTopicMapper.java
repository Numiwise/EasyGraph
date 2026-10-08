package com.lightrag.v4.repository.mapper;

/*
 * ============================================================================
 * SubTopicMapper —— SubTopic 表的 MyBatis-Plus Mapper
 * ============================================================================
 *
 * (1) Mapper 接口 vs Mapper 实现
 *     MyBatis-Plus 默认就会根据这个接口自动生成实现类 —— 你不用写 SQL。
 *     它会扫描方法名（如 selectByTopicId）+ 参数 + 返回类型自己造 SQL。
 *
 *     如果想显式写 SQL，把方法上盖个 @Select("...") 注解、或者用 XML（resources/mapper/）。
 *     本接口里的 selectByTopicId 在 SubTopicMapper.xml 里写了 SQL，是为了说明"复杂条件"
 *     （按 order_idx ASC 排序）才用 XML。
 *
 * (2) BaseMapper<T> 提供了什么？
 *     insert / updateById / selectById / selectList(...) / deleteById / delete 等。
 *     所以你只需要写"自定义"的方法（这里就是 selectByTopicId）。
 *
 * (3) @Mapper 注解
 *     加上它，MyBatis-Plus 就能识别它是 mapper（可被 MapperScanner 注入使用）。
 *     实际上 @MapperScan("com.lightrag.v4.repository.mapper") 在启动类里已经全局包了，
 *     加不加这个注解都行。
 *
 * ============================================================================
 */

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.SubTopic;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * SubTopic 表的 Mapper。
 *
 * 除了继承自 BaseMapper 的通用 CRUD，本接口多了一个 selectByTopicId(topicId)，
 * 用于"查一个主题的所有子主题"。
 */
@Mapper
public interface SubTopicMapper extends BaseMapper<SubTopic> {

    /**
     * 查一个 topic 的所有 sub_topics，按 order_idx 升序。
     * SQL 在 resources/mapper/SubTopicMapper.xml 里。
     *
     * @param topicId 父主题 id（来自 topic.id）
     * @return 该 topic 的所有子主题
     */
    List<SubTopic> selectByTopicId(String topicId);
}
