package com.lightrag.v4.service.topic;

/*
 * ============================================================================
 * PromptProfileService —— 主题级 LightRAG 抽取 prompt 生成器
 * ============================================================================
 *
 * 一句话：每个主题（topic）可以有自己的"抽取 prompt profile"，
 *           LightRAG 启动时按当前主题的 prompt 抽实体/关系。
 *
 * 业务流程（用户创建主题时）：
 *   1) 用户填 title + description
 *   2) 后端用 LLM 把 description 提炼成"抽取 prompt 段落"
 *   3) 把 prompt 写到 LightRAG 容器挂载的 prompt 文件（prompt = 模板 + 提炼段落）
 *   4) 重启 LightRAG 容器，让新 prompt 生效
 *   5) 占着期间拒绝其它写操作（LightRagOccupancyService）
 *
 * 设计：
 *   - prompt 文件路径 = "${prompt.dir}/{topicId}.prompt.txt"
 *   - 模板：包含 LightRAG 内置实体类型 + 当前主题的"重点实体类型" + 描述
 *   - 重启由 SingleLightRagManager.restartContainer() 负责（docker stop+start）
 *
 * ============================================================================
 */

import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.client.LightRagOccupancyService;
import com.lightrag.v4.client.SingleLightRagManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

@Service
public class PromptProfileService {

    private static final Logger log = LoggerFactory.getLogger(PromptProfileService.class);

    /** prompt 文件模板：通用部分（可改） */
    private static final String PROMPT_TEMPLATE = """
            # LightRAG 抽取 Prompt（自动生成）
            # 主题 ID：%s
            # 主题名：%s
            # 主题描述：%s
            # ------

            你是领域知识图谱抽取助手。下面是该主题的特殊说明：

            %s

            ----
            请按主题特征调整：
            1. 实体类型优先级：把上述"重点实体类型"排在识别列表前面
            2. 关系抽取时偏向领域术语（如唐代背景相关关系 = 行政区划、官职、宗族等）
            3. 如果某段文本明显不属于本主题，请忽略而不是强行抽取
            """;

    @Value("${lightrag.prompt.dir:${LIGHTRAG_PROMPT_DIR:/var/lightrag-v4/prompts}}")
    private String promptDir;

    private final LlmClient llmClient;
    private final SingleLightRagManager singleLightRagManager;
    private final LightRagOccupancyService occupancy;

    public PromptProfileService(LlmClient llmClient,
                                SingleLightRagManager singleLightRagManager,
                                LightRagOccupancyService occupancy) {
        this.llmClient = llmClient;
        this.singleLightRagManager = singleLightRagManager;
        this.occupancy = occupancy;
    }

    /**
     * 给主题生成专属 prompt + 写文件 + 重启 LightRAG。
     *
     * 注意：
     *   - 调用方需要先 occupancy.tryAcquire()，否则其它进程可能同时改 prompt
     *   - 这里假设已占用，函数内不重复 acquire
     *   - 完成（或失败）后 caller 负责 occupancy.release()
     *
     * @param topicId    主题 id
     * @param title      主题名
     * @param description 主题描述
     * @return 写到磁盘的 prompt 文件路径
     */
    public String applyAndRestart(String topicId, String title, String description) {
        try {
            // 1) 调 LLM 提炼"重点实体类型 + 抽取建议"
            String refinedPrompt = refineWithLlm(title, description);

            // 2) 拼 prompt 内容
            String body = String.format(PROMPT_TEMPLATE,
                    escape(topicId),
                    escape(title),
                    escape(description == null ? "" : description),
                    refinedPrompt == null ? "（无 LLM 提炼，使用通用模板）" : refinedPrompt);

            // 3) 写到 prompt 文件
            Path dir = Paths.get(promptDir);
            Files.createDirectories(dir);
            Path file = dir.resolve(topicId + ".prompt.txt");
            Files.writeString(file, body, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            log.info("[PromptProfile] 写入 prompt 文件：{}", file);

            // 4) 重启 LightRAG（让 prompt 生效）
            // V4-Native 模式下容器由 SingleLightRagManager 统一管，这里调一下
            // 即使容器没起，重启也是 noop；不会出错
            singleLightRagManager.restartContainer();
            return file.toAbsolutePath().toString();
        } catch (Exception e) {
            log.error("[PromptProfile] applyAndRestart 失败", e);
            throw new RuntimeException("生成 prompt 失败: " + e.getMessage(), e);
        }
    }

    /** 用 LLM 提炼抽取 prompt。失败兜底返 null（用通用模板）。 */
    private String refineWithLlm(String title, String description) {
        try {
            String q = "请用 3-5 行说明：\n" +
                    "1. 该主题\"重点抽取\"的实体类型（不超过 8 类）\n" +
                    "2. 该主题特有的关系类型（不超过 6 类）\n" +
                    "3. 抽取时需要注意的术语或风格\n\n" +
                    "主题名：" + title + "\n" +
                    "主题描述：" + (description == null ? "" : description) + "\n\n" +
                    "直接回答，不要前缀。";
            String out = llmClient.quickChat(q);
            return out == null ? null : out.trim();
        } catch (Exception e) {
            log.warn("[PromptProfile] LLM 提炼失败：{}", e.getMessage());
            return null;
        }
    }

    /** 简单转义（防 prompt 注入到模板）。 */
    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\r", "").replace("<!--", "").replace("-->", "");
    }
}