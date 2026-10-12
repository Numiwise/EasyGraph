/**
 * text.js —— 文本处理小工具（v3 通用化分支）
 * --------------------------------------------------------------
 * 职责：纯字符串/路径相关的轻量工具函数。
 *
 *   - splitSep(s)         按 LightRAG 约定的 <SEP> 切多来源字符串
 */
// SEP —— LightRAG 默认的多来源合并分隔符
//   取值 '<SEP>'，详见 lightrag-config.js 里的 export const SEP
//   本文件用来把 "a.md<SEP>b.md" 切成数组
import { SEP } from './lightrag-config.js';


/**
 * splitSep(s) —— 拆分 LightRAG 的"多来源合并字符串"
 *   LightRAG 在合并多个 chunk 来源时，会用 <SEP> 把每个来源串起来。
 *   比如一个实体"杨贵妃"在多个文档里提到，LightRAG 把这些文档路径拼成：
 *      "/path/a.md<SEP>/path/b.md<SEP>/path/c.md"
 *   这个函数把它拆成数组 ['/path/a.md','/path/b.md','/path/c.md']。
 *   SEP 在 utils/lightrag-config.js 里定义（默认 '<SEP>'）。
 */
export function splitSep(s) {
  return String(s || '').split(SEP).map(x => x.trim()).filter(Boolean);
}
