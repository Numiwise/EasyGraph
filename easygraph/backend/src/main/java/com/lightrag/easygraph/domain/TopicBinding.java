// 包路径：领域实体统一放在 domain 下
package com.lightrag.easygraph.domain;

/*
 * ============================================================================
 * TopicBinding —— topic_binding 表的实体（主题 ↔ 知识对象映射）
 * ============================================================================
 *
 * 一句话：壳的"主题过滤"唯一事实来源。一行 = 某个主题拥有某个实体/关系/chunk。
 *
 * 为什么需要它：
 *   LightRAG 是单实例单大图，它自己不区分主题。壳必须在抽取完成后，把
 *   「这篇文档产出了哪些实体、哪些关系、哪些 chunk」显式记下来，问答时才
 *   能按用户勾选的主题过滤召回结果。否则多选主题只是"传了个参数"，检索
 *   仍然会串到别的主题。
 *
 * 与其他表的分工：
 *   topic_file      —— 文档维度（哪个文件属于哪个主题）
 *   topic_binding   —— 知识对象维度（哪个实体/关系/chunk 属于哪个主题）
 *   Neo4j/Qdrant/PG —— 真正的图、向量、chunk 正文（壳不复制这些数据）
 *
 * obj_key 的编码规则（与 TopicBindingService 必须一致）：
 *   entity   → 实体名（LightRAG entity_id）
 *   relation → "<源实体>\u0001<目标实体>"，两端按字典序排序，方向无关
 *   chunk    → chunk_id（doc-<md5>-chunk-NNN）
 * ============================================================================
 */

// MyBatis-Plus 主键策略枚举：指定 id 由数据库自增还是由程序塞值
import com.baomidou.mybatisplus.annotation.IdType;
// MyBatis-Plus 主键注解：标记哪个字段是主键，并声明主键生成方式
import com.baomidou.mybatisplus.annotation.TableId;
// MyBatis-Plus 表名注解：告诉框架这个实体对应哪张物理表
import com.baomidou.mybatisplus.annotation.TableName;
// Lombok：生成"全参数构造器"，方便单测与手工 new 对象
import lombok.AllArgsConstructor;
// Lombok：生成 getter/setter/toString/equals/hashCode，省掉样板代码
import lombok.Data;
// Lombok：生成无参构造器，MyBatis 反射创建实体时必须要有
import lombok.NoArgsConstructor;

// 标记可序列化：实体可能被放入缓存或跨进程传输，需要序列化协议支持
import java.io.Serializable;
// Java 8 时间类型：与 MySQL datetime 列对应，比 java.util.Date 更安全
import java.time.LocalDateTime;

/** topic_binding 表实体。 */
// @Data：Lombok 生成 getter/setter/equals/hashCode/toString
@Data
// @NoArgsConstructor：生成无参构造，MyBatis 反射实例化需要
@NoArgsConstructor
// @AllArgsConstructor：生成全参构造，便于测试与手工造行
@AllArgsConstructor
// @TableName：声明物理表名，MyBatis-Plus 据此拼 SQL
@TableName("topic_binding")
// 声明映射实体类；实现 Serializable 便于放入缓存或跨进程传输
public class TopicBinding implements Serializable {

    /** 自增主键（数据库 AUTO_INCREMENT）。 */
    @TableId(type = IdType.AUTO)
    // 主键字段：由数据库自增生成，插入时不赋值
    private Long id;

    /** 主题 id。 */
    private String topicId;

    /** 子主题 id；NULL 表示主题级（未细分到子主题）。 */
    private String subTopicId;

    /** 对象类型：entity / relation / chunk。 */
    private String objType;

    /** 对象稳定主键（编码规则见类注释）。 */
    private String objKey;

    /** 来源文档 md5（= topic_file.share_key），chunk 过滤按它比对。 */
    private String docMd5;

    /** 写入时间（数据库默认值填充）。 */
    // 记录这行映射是何时建立的，排查"节点归属错乱"时用来排序
    private LocalDateTime createdAt;
// 类体结束：TopicBinding 实体到此定义完成
}
