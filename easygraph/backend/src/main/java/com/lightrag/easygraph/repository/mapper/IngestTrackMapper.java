// 定义当前接口所属的 Java 包路径
package com.lightrag.easygraph.repository.mapper;

/*
 * ============================================================================
 * IngestTrackMapper —— ingest_track 表的 MyBatis-Plus DAO
 * ============================================================================
 *
 * 一句话：继承 BaseMapper<T>，自动获得 insert / selectById / updateById / deleteById。
 *
 * 谁用？
 *   - IngestTracker —— 启动后读写进度
 *
 * 关键概念（给初学者看）
 *
 * (1) BaseMapper<IngestTrack>
 *     父接口。所有通用 CRUD 在 com.baomidou.mybatisplus.core.mapper.BaseMapper。
 *     MyBatis-Plus 启动时扫这个接口，自动生成实现类（不需要 XML）。
 *
 * (2) MyBatis-Plus @TableName 自动识别
 *     在 IngestTrack 上 @TableName("ingest_track") 已经声明，本接口无需再标。
 *
 * ============================================================================
 */

// 导入 MyBatis-Plus 基类
// BaseMapper：所有通用 CRUD 都在这个泛型父接口里，MyBatis-Plus 启动时自动生成实现
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 IngestTrack 实体
// 实体上的 @TableName("ingest_track") 已声明表名，本接口无需重复标注
import com.lightrag.easygraph.domain.IngestTrack;
// 导入 MyBatis 注解
// Mapper：标记本接口为 Mapper，交给 Spring 扫描并注入使用
import org.apache.ibatis.annotations.Mapper;

// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 IngestTrackMapper 接口继承 BaseMapper<IngestTrack>
public interface IngestTrackMapper extends BaseMapper<IngestTrack> {
    // 通用 insert / selectById / updateById / deleteById 已由 BaseMapper 提供
    // 自定义 SQL（如按 topicId 查最新 N 条）放 IngestTrackMapper.xml
}