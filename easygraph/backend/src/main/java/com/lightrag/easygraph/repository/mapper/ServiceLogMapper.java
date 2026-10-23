// 定义当前接口所属的 Java 包路径
package com.lightrag.easygraph.repository.mapper;

// 导入 MyBatis-Plus 基类
// BaseMapper：提供 insert / selectList / selectById 等内置 CRUD，日志表只用到这两类
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 ServiceLog 实体
// 实体上的 @TableName 决定本 Mapper 操作 service_log 表
import com.lightrag.easygraph.domain.ServiceLog;
// 导入 MyBatis 注解
// Mapper：标记本接口为 Mapper，启动扫描时生成代理实现
import org.apache.ibatis.annotations.Mapper;

/*
 * ============================================================================
 * ServiceLogMapper —— service_log 表的 MyBatis-Plus DAO
 * ============================================================================
 * service_log 表存服务的运行日志（module / event / level / message 等），
 * 给管理后台"日志页"看。继承 BaseMapper<ServiceLog> 后自带 insert /
 * selectList 等内置 CRUD。
 *
 * 只有 append（insert）与查询，没有更新需求。
 *
 * ============================================================================
 */
// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 ServiceLogMapper 接口继承 BaseMapper<ServiceLog>，空接口即够用
public interface ServiceLogMapper extends BaseMapper<ServiceLog> {
// 接口定义的右花括号
}