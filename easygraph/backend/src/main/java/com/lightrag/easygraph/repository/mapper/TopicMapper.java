// 定义当前类所属的Java包路径
package com.lightrag.easygraph.repository.mapper;

// 文件顶部的多行注释块（说明 TopicMapper 的设计背景）
/*
 * ============================================================================
 * TopicMapper —— topic 表的 MyBatis-Plus 生成的 mapper
 * ============================================================================
 *
 * 一句话：继承 BaseMapper<Topic> 立刻拿到全部 CRUD 方法；本类不用写 SQL。
 *
 * 谁调它？
 *   - TopicService —— 全部 SQL 都通过这里
 *
 * 关键概念（给初学者看）
 *
 * (1) BaseMapper<T>
 *     MyBatis-Plus 提供的"万能基类"。继承它就免费得到：
 *       insert(entity)              —— 插入
 *       updateById(entity)          —— 按 id 更新（null 字段不动）
 *       selectById(id)              —— 按 id 查
 *       selectList(queryWrapper)    —— 条件查
 *       deleteById(id)              —— 按 id 删
 *       ... 还有 selectCount / selectPage / ...
 *     所有方法都不需要写实现，MP 在启动时按 @TableName("topic") 动态生成代理。
 *
 * (2) @Mapper
 *     加了 @MapperScan（EasyGraphApplication 里），这里不必再标 @Mapper。
 *     但显式加 @Mapper 更"明确"——防止 IDE 找不到 bean 时报错。
 *
 * (3) 为什么 topicMapper 不要 XML？
 *     全是"按主键 / 全表" 这种简单查询，MP 自动生成的 SQL 就够用。
 *
 * ============================================================================
 */

// BaseMapper —— MyBatis-Plus 提供的 DAO 基类
//   自带 insert / updateById / selectById / deleteById / selectList 等 CRUD
//   继承即可拥有；不用手写 XML
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// Topic —— 主题实体（本 mapper 对应的表）
import com.lightrag.easygraph.domain.Topic;
// Mapper —— MyBatis 注解（标记本接口是 DAO，等价于 XML 里 <mapper namespace=...>）
import org.apache.ibatis.annotations.Mapper;

/**
 * Topic 表的 mapper。
 *
 * 继承 BaseMapper<Topic> 后免费获得 insert / updateById / selectById / selectList / deleteById 等。
 */
// @Mapper 注解标记本接口为 MyBatis Mapper（让 Spring 容器扫描并注入）
@Mapper
// 声明 TopicMapper 接口继承 BaseMapper<Topic>，获得通用 CRUD 方法
public interface TopicMapper extends BaseMapper<Topic> {
    // ===== 没有自定义方法 =====
    // 所有 CRUD 用 MP 自带的。
// 接口定义的右花括号
}
