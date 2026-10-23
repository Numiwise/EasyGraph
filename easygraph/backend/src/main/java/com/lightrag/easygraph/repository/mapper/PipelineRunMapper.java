// 定义当前类所属的Java包路径
package com.lightrag.easygraph.repository.mapper;

// 导入 MyBatis-Plus 基类
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
// 导入 PipelineRun 实体
import com.lightrag.easygraph.domain.PipelineRun;
// 导入 MyBatis 注解
import org.apache.ibatis.annotations.Mapper;

// 文件顶部的多行注释块（说明 PipelineRunMapper 的设计背景）
/*
 * ============================================================================
 * PipelineRunMapper —— pipeline_run 表的 MyBatis-Plus DAO
 * ============================================================================
 * 继承 BaseMapper 拿到全套 CRUD；本项目统一在 application.yml 里配
 * @MapperScan（见 EasyGraphApplication），所以这里不必再标 @Mapper。
 *
 * 典型用法：
 *   insert(run)                     —— 入队时写一行
 *   updateById(upd)                 —— 推进阶段 / 改状态
 *   selectList(wrapper)             —— 列表页
 *
 * ============================================================================
 */

// @Mapper 注解标记本接口为 MyBatis Mapper
@Mapper
// 声明 PipelineRunMapper 接口继承 BaseMapper<PipelineRun>
public interface PipelineRunMapper extends BaseMapper<PipelineRun> {
// 接口定义的右花括号
}
