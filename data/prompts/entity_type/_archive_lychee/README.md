# _archive_lychee/

v2.0 时期为《图谱探案：妃子笑的身世之谜》专题写的专用 Prompt Profile，已被 v3.0 默认中文通用 Profile 取代。

**为何归档而非删除：**
1. v2.0 部署示例可参照，作为"如何写高度领域定制的 .yml"的范例
2. 历史数据兼容：早期构建的专题数据库可能引用了这些文件名，保留以便溯源
3. 备份可追溯：CHANGELOG / 课程材料里可能提及这些文件名

**如何使用：**
- **不要**在 `.env` 或 `docker-compose.yml` 里把 `ENTITY_TYPE_PROMPT_FILE` 指向本目录文件
- 如确需还原 v2.0 专题的抽取风格，从本目录把文件拷回 `../`（去掉 `-deprecated-v3` 后缀）即可

**v3.0 默认值：**
- `general_zh.yml` —— 18 类中文通用，覆盖人文/历史/教育/科技/产业等多领域
- 见 `../general_zh.yml`

**归档版本：**
- v3.0 重构：2026-09-28（refactor/generalize 分支）
- v2.0 原始提交：见 git log