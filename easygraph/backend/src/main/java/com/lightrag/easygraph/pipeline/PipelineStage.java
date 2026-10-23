// 定义当前枚举所属的 Java 包路径（pipeline 包存放抽取/回答两条管线的编排代码）
package com.lightrag.easygraph.pipeline;

/**
 * 管线阶段。key 是数据库里存的值（稳定不变），label 是给用户看的文案。
 */
// 管线上的"站点表"：数据库只存 key，前端拿 key 查 label 和进度，新增站点只能往这里加
public enum PipelineStage {

    // ====== 抽取管线（kind=extract）======
    // 文件已收下并落到对象存储：前端此时才认为"上传完成"，进度先给 10
    UPLOADING("uploading", "上传文件", 10),
    // 重抽取专用：先删该主题上一轮的图数据，避免新旧实体混在一起
    CLEANING_OLD("cleaning_old", "清理旧数据", 15),
    // 从对象存储读回原文，准备交给 LightRAG
    READING("reading", "读取文件", 30),
    // 切到该主题的抽取提示词：LightRAG 只有一份生效提示词，不切就会用别人的规则抽
    ACTIVATING_PROMPT("activating_prompt", "加载抽取提示词", 40),
    // 最慢的一步：调大模型抽实体和关系，前端会在这里停留几十秒甚至几分钟
    EXTRACTING("extracting", "图谱抽取中", 80),
    // LightRAG 不认识"主题"：壳给产出的节点补 topic_/sub_ 标签，主题隔离靠这一步
    TAGGING("tagging", "标注主题归属", 90),
    // 写 Elasticsearch 索引，文档管理页的关键词搜索才能搜到这篇文档
    INDEXING("indexing", "建立检索索引", 95),
    // 抽取全部成功：进度到 100，前端可以停止轮询
    DONE("done", "完成", 100),

    // ====== 回答管线（kind=answer）======
    // 回答第一步：解析问题、确定检索范围（回答不走队列，是 HTTP 线程上同步跑的）
    PREPARING("preparing", "理解问题", 10),
    // 向 LightRAG 发起图检索，拿回相关实体和关系
    GRAPH_RETRIEVAL("graph_retrieval", "图谱检索", 35),
    // 召回候选片段（chunk），为后续合并做准备
    RECALLING("recalling", "召回候选", 55),
    // ★ 主题过滤：按用户勾选的主题裁剪召回结果（单例大图必须的一步）
    FILTERING("filtering", "主题过滤", 62),
    // 去重合并：同一段文字被多个实体带出来时只留一份，省上下文
    MERGING("merging", "去重合并", 70),
    // 重排取 top-N：把最相关的片段排到前面，塞进给大模型的提示词
    RERANKING("reranking", "重排", 80),
    // 大模型流式生成回答，用户能边生成边看到字
    GENERATING("generating", "生成回答", 95),
    // 落库：写会话消息 + qa_trace，关掉页面后还能回看这次问答
    PERSISTING("persisting", "保存结果", 100),

    // ====== 两种管线共用======
    // 入队后、worker 接手前：任务已在库里，但还没有线程在跑它
    QUEUED("queued", "排队中", 0),
    // 异常终止：进度不推进，失败原因单独写在 pipeline_run.error 列
    FAILED("failed", "失败", 0);

    // 入库值（uploading/extracting...）：对外契约，改名会让历史记录对不上
    private final String key;
    // 给用户看的文案：前端步骤格直接显示它
    private final String label;
    // 到达该阶段时应显示的百分比：前端进度条按它跳，不用自己推算
    private final int progress;

    // 枚举常量在类加载时逐个走这里，把三个值存进不可变字段
    PipelineStage(String key, String label, int progress) {
        // 数据库和接口里用来标识阶段的稳定字符串
        this.key = key;
        // 前端直接展示的中文名
        this.label = label;
        // 该阶段对应的进度百分比（0~100）
        this.progress = progress;
    // 枚举构造器的右花括号
    }

    // 取入库值：pipeline_run.stage 列存的就是它
    public String key() { return key; }
    // 取展示文案：前端步骤格和提示语用它
    public String label() { return label; }
    // 取进度百分比：前端进度条按它推进
    public int progress() { return progress; }

    /**
     * 按 key 反查阶段。找不到返回 null（不抛异常——
     * 前端传来的 key 可能是历史遗留的未知值，不该让整个查询失败）。
     */
    // 反查入口：数据库里的老 key 也要能对上，对不上就交给调用方按未知处理
    public static PipelineStage of(String key) {
        // 空值直接返回 null，省掉一次无意义的遍历
        if (key == null || key.isBlank()) return null;
        // 枚举最多十几个，线性扫一遍比额外维护 Map 更简单
        for (PipelineStage s : values()) {
            // key 是稳定值，一旦相等就是同一个阶段
            if (s.key.equals(key)) return s;
        // for 循环的右花括号
        }
        // 历史遗留的未知 key：返回 null 而不是抛异常，避免一条老记录拖垮整页查询
        return null;
    // of 方法的右花括号
    }

    /**
     * 某条管线应该依次经过哪些阶段（按顺序）。
     * 前端拿这个列表渲染步骤格；后端拿它校验阶段顺序。
     */
    // 抽取管线的完整站点顺序：上传 → 清旧数据 → 读文件 → 切提示词 → 抽取 → 打标签 → 建索引 → 完成
    public static PipelineStage[] extractStages() {
        // 每次调用返回新数组：调用方改了也不会污染枚举本身
        return new PipelineStage[]{
                // 前半段：把文件和提示词准备到位
                UPLOADING, CLEANING_OLD, READING, ACTIVATING_PROMPT,
                // 后半段：跑抽取并把产出落到图库/检索引擎
                EXTRACTING, TAGGING, INDEXING, DONE
        // 数组字面量的右花括号
        };
    // extractStages 方法的右花括号
    }

    // 回答管线的站点顺序：理解问题 → 图检索 → 召回 → 合并 → 重排 → 生成 → 落库
    public static PipelineStage[] answerStages() {
        // 每次调用返回新数组，避免被调用方改坏
        return new PipelineStage[]{
                // 先检索：从问题到候选片段（含主题过滤）
                PREPARING, GRAPH_RETRIEVAL, RECALLING, FILTERING, MERGING,
                // 再生成：重排后交给大模型，最后把结果写回会话
                RERANKING, GENERATING, PERSISTING
        // 数组字面量的右花括号
        };
    // answerStages 方法的右花括号
    }
// 枚举定义的右花括号
}
