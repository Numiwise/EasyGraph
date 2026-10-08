/*
 * ============================================================================
 * src/composables/useNeo4j.js —— V4 图谱 API 客户端
 * ============================================================================
 *
 * V3 vs V4：
 *   V3 通过 nginx 反代到 FastAPI api-bridge (9630)
 *   V4 直接走 Spring Boot (11450) 的 /api/graph/* 端点
 *
 * 公开 API（V4 只用 2 个端点）：
 *   listWorkspaces()  → 列所有 Neo4j workspace label + 节点数
 *   sampleEntities(label, limit)  → 采样某 workspace 前 N 个实体
 * ============================================================================
 */

/**
 * V4 统一 API 客户端（图谱侧）。
 */
export const api = {
  /**
   * GET /api/graph/workspaces —— 列 Neo4j 上所有 sub_topic label
   * @returns {Promise<{workspaces: [{label, count}]}>}
   */
  async listWorkspaces() {
    const r = await fetch('/api/graph/workspaces');
    return r.json();
  },

  /**
   * GET /api/graph/entities?label=xxx&limit=10 —— 采样前 N 个实体
   * @param {string} label  Neo4j label（= sub_topic.neo4jLabel）
   * @param {number} limit
   * @returns {Promise<{entities: [{name, type}]}>}
   */
  async sampleEntities(label, limit = 10) {
    const r = await fetch(`/api/graph/entities?label=${encodeURIComponent(label)}&limit=${limit}`);
    return r.json();
  },

  /**
   * GET /api/graph/health —— Neo4j 连接是否活着
   */
  async neo4jHealth() {
    const r = await fetch('/api/graph/health');
    return r.json();
  }
};

/* ============================================================
 * workspace 元数据（V3 沿用，作为 fallback）
 * ============================================================
 * V4 改为动态 sub_topic（每个 topic 有自己的 label = g01_xxx, g02_xxx...）
 * 这里只保留 g00_master_all 的静态信息；动态 sub_topic 在
 * useCurrentTopic.js 里维护。
 * ============================================================ */
import { wsMeta as _dynWsMeta } from './useCurrentTopic.js';

/** 兼容 V3 接口：用 wsMeta(id) 查元数据 */
export function wsMeta(id) {
  return _dynWsMeta(id);
}

export const WS_META = [
  { id: 'g00_master_all', name: '总图谱', badge: '总',
    desc: '全部内容合在一起的大图，人物、地点、故事都连起来了', color: '#ffd257' }
];
