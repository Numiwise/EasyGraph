-- ============================================================================
-- V8__topic_prompt_template.sql —— 抽取提示词模板 + 占位符素材
-- ============================================================================
--
-- 用户需求原文：
--   "关于主题抽取 prompt，应该按照 lightrag 官方示例改写，然后又占位符，
--    这些占位符是根据主题填。主题的信息是创建时保存的，用户与 LLM 配合下
--    得到的，如子主题、实体类型等。用到 prompt 时就注入到占位符，再找 LLM。
--    lightrag 部署一次就行了，不需要重新部署就能使用指定位置的提示词。"
--
-- 两列的分工：
--
-- (1) topic.prompt_template —— 主题自己那份「带占位符的提示词模板」。
--     结构与 LightRAG 官方 entity_type_prompt.sample.yml 完全一致
--     （entity_types_guidance / entity_extraction_examples /
--      entity_extraction_json_examples 三个键），区别只有一点：
--     entity_types_guidance 里写的是 `{{entity_types}}` 这样的占位符，
--     而不是一个已经写死的类型清单。
--
-- (2) topic.entity_types —— 占位符 `{{entity_types}}` 的填充素材。
--     它就是「主题的本体」：创建主题时用户 + LLM 共同敲定的实体类型清单，
--     一行一个（`- 类型名：说明`）。同时还有一份 JSON 版的
--     topic.entity_types_json（子主题 / 关系类型 / 抽取风格等结构化信息），
--     供 `{{sub_topics}}`、`{{relation_types}}`、`{{extraction_style}}`
--     这几个占位符使用。
--
-- 为什么要"模板 + 素材"两列，而不是把两者合成一列？
--   模板是稳定的骨架（很少改），素材是用户与 LLM 反复协商的结果（常改）。
--   分开存之后：
--     - 用户只改素材 → 提示词整体重新填充，占位符逻辑不用动
--     - 用户想改骨架 → 编辑模板列，素材原样保留
--   落盘给 LightRAG 的始终是"填充完成的成品"，见 PromptProfileService。
--
-- 为什么存库而不是只存文件？
--   壳（backend）与 lightrag 共享 easygraph_prompts 卷，但卷在重建容器时可能丢；
--   库是权威事实来源，文件只是"给 LightRAG 读的投喂副本"，随时可重建。
-- ============================================================================

-- 带占位符的提示词模板（LightRAG 官方示例骨架 + {{...}} 占位符）
ALTER TABLE topic ADD COLUMN prompt_template TEXT NULL;

-- 占位符素材：实体类型清单（YAML 列表文本，一行一个「- 类型名：说明」）
ALTER TABLE topic ADD COLUMN entity_types TEXT NULL;

-- 占位符素材：结构化主题本体 JSON（子主题 / 实体类型 / 关系类型 / 抽取风格）
ALTER TABLE topic ADD COLUMN entity_types_json TEXT NULL;