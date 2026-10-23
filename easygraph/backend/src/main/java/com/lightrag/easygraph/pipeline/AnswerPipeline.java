// 定义当前类所属的 Java 包路径（pipeline 包存放抽取/回答两条管线的编排代码）
package com.lightrag.easygraph.pipeline;

// 导入SLF4J日志接口
import org.slf4j.Logger;
// 导入SLF4J日志工厂
import org.slf4j.LoggerFactory;
// 导入Spring的Component注解
import org.springframework.stereotype.Component;

/**
 * 回答管线。
 */
// 声明为Spring组件，自动实例化并注入IOC容器
@Component
// 声明 AnswerPipeline 类，负责回答流程的阶段推进
public class AnswerPipeline {

    // SLF4J logger实例，用于记录日志
    private static final Logger log = LoggerFactory.getLogger(AnswerPipeline.class);

    // 管线运行记录服务（依赖注入）
    private final PipelineRunService runService;

    // 构造器注入PipelineRunService
    public AnswerPipeline(PipelineRunService runService) {
        // 赋值runService字段
        this.runService = runService;
    // 构造器的右花括号
    }

    /**
     * 建一条回答管线记录（在ChatController 收到请求时调）。
     *
     * @param topicId主主题 id（可空）
     * @param qaId    qa_trace主键（可空，落库后再回填）
     * @param question 用户问题（列表里展示用）
     * @return runId
     */
    // 开始一条回答管线记录
    public String begin(String topicId, String qaId, String question) {
        // 调用runService的enqueue方法，类型为answer
        return runService.enqueue("answer", topicId, null, qaId, question, null);
    // begin 方法的右花括号
    }

    /**
     * 推进阶段（如 PREPARING → GENERATING）。
     * 本质是转发给 PipelineRunService.stage()，让前端轮询能看到当前进度。
     *
     * @param runId begin() 返回的记录 id；为 null 时 PipelineRunService 会静默跳过
     * @param note  展示在进度条下方的备注（可为 null）
     */
    // 推进管线到指定阶段
    public void stage(String runId, PipelineStage stage, String note) {
        // 调用runService的stage方法记录阶段
        runService.stage(runId, stage, note);
    // stage 方法的右花括号
    }

    // 回答完成：状态置 done，前端轮询到即停止进度显示
    public void finish(String runId) {
        // 调用runService的finish方法标记完成
        runService.finish(runId);
    // finish 方法的右花括号
    }

    // 异常结束
    public void fail(String runId, String error) {
        // 记录失败日志
        log.warn("[AnswerPipeline] 失败 runId={}: {}", runId, error);
        // 调用runService的fail方法标记失败
        runService.fail(runId, error);
    // fail 方法的右花括号
    }
// 类的右花括号
}
