package com.lightrag.v4.repository.mapper;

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

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.IngestTrack;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface IngestTrackMapper extends BaseMapper<IngestTrack> {
    // 通用 insert / selectById / updateById / deleteById 已由 BaseMapper 提供
    // 自定义 SQL（如按 topicId 查最新 N 条）放 IngestTrackMapper.xml
}