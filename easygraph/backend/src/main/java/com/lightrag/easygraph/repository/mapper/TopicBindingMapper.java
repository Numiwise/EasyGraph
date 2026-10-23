// 包路径：DAO 统一放在 repository.mapper
package com.lightrag.easygraph.repository.mapper;

/*
 * ============================================================================
 * TopicBindingMapper —— topic_binding 表的 DAO
 * ============================================================================
 *
 * 两个使用场景：
 *   1) 写入（抽取完成后）：TopicBindingService 按文档批量插映射；
 *   2) 读取（每次问答）：TopicScopeService 按"用户勾选的主题"批量取
 *      entity / relation key 与文档 md5，交给过滤器裁剪召回结果。
 *
 * 注意：批量插入用 INSERT IGNORE，靠唯一键去重——重抽取/文档换主题时
 * 重复写入不会报错，也不会产生重复行。
 * ============================================================================
 */

// MyBatis-Plus 通用 Mapper：内置 insert/deleteById/selectById/selectList 等单表 CRUD
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 本 Mapper 操作的实体类，泛型参数决定默认表名与列映射
import com.lightrag.easygraph.domain.TopicBinding;
// MyBatis 的 @Mapper：让 MyBatis 为该接口生成动态代理实现并注册成 Spring Bean
import org.apache.ibatis.annotations.Mapper;
// MyBatis 的 @Param：多参数方法里给参数起名，供 XML/注解 SQL 用 #{名字} 引用
import org.apache.ibatis.annotations.Param;

// List 集合：批量查询与批量写入的返回/入参类型
import java.util.List;

/** topic_binding 表 DAO。 */
@Mapper
// 映射 topic_binding 表：一行 = 某个主题下的一个对象（entity/relation）或一篇文档的归属关系
public interface TopicBindingMapper extends BaseMapper<TopicBinding> {

    /**
     * 批量写入 topic_binding（SQL 在 TopicBindingMapper.xml，用 INSERT IGNORE）。
     * list 里每个元素由 MyBatis 的 foreach 展开成一行，唯一键冲突的行被静默跳过。
     * 返回实际插入行数；表名/字段配错会抛 MyBatis 异常，抽取后的主题归属整批丢失，问答过滤随即失效。
     */
    int insertIgnoreBatch(@Param("list") List<TopicBinding> list);

    /**
     * 删除某主题下某文档的全部映射（重抽取前先清旧数据，避免新旧映射混在一起）。
     * 返回删除行数；条件写错会把别的文档映射一起清掉，那些文档之后再也过滤不出实体。
     */
    int deleteByTopicAndDoc(@Param("topicId") String topicId,
                            // 文档 md5：定位"这篇文档在该主题下"的映射行
                            @Param("docMd5") String docMd5);

    /**
     * 删除某主题的全部映射（文档被移出主题、或主题重建时用）。
     * 返回删除行数；删多了该主题的问答会过滤不出任何实体/片段，表现为"检索不到东西"。
     */
    int deleteByTopic(@Param("topicId") String topicId);

    /**
     * 按主题集合 + 对象类型取 obj_key 列表（问答阶段过滤实体/关系用）。
     * 查的是 topic_binding 的 obj_key 列（DISTINCT），objType 决定取 entity 还是 relation。
     * 返回 key 列表；topicIds 为空时返回空列表——调用方必须先判空，空集合表示"不过滤"。
     */
    List<String> selectKeysByTopics(@Param("topicIds") List<String> topicIds,
                                    // obj_type：entity / relation，类型传错等于一个 key 都过滤不到
                                    @Param("objType") String objType);

    /**
     * 按主题集合取涉及的文档 md5（chunk 过滤用，chunk_id 里带这份 md5）。
     * 返回 DISTINCT 的 doc_md5；topicIds 为空返回空列表，调用方需先判空再使用。
     */
    List<String> selectDocMd5ByTopics(@Param("topicIds") List<String> topicIds);

    /**
     * 某主题已写入的映射条数（0 表示还没建映射，需要回填）。
     * 返回 COUNT(*)；主题 id 查错会误判成"需要回填"，白白触发一次回填任务。
     */
    long countByTopic(@Param("topicId") String topicId);
// 接口结束：topic_binding 的写入、清理与问答过滤查询到此收束
}
