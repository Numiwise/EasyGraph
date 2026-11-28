<!--
  ParserCapabilityView.vue —— 解析引擎能力矩阵页（F3）
  ------------------------------------------------------------
  路由：/parser/capability

  回答一个问题："我现在到底能上传哪些格式？这些格式最后走哪条解析链路？"

  数据来源：GET /api/docs/supported-formats
    { ok: true,
      extensions: [".docx", ".pdf", ".md", ...],
      engines: { "native": [".docx", ".md"], "mdconv": [".pptx"], "baidu": [".pdf"], ... } }

  这份数据不是前端写死的清单，而是后端从 LightRAG 的解析注册表实时推导的：
    · 后缀白名单 = 当前 LIGHTRAG_PARSER 路由规则下"真的能解析"的后缀
    · 引擎矩阵   = 每个**可用**引擎（endpoint 已配置）声明的后缀集合
  所以"装了 docling / 改了路由 / 配了百度 Key"之后，这个页面会立刻跟着变，
  不存在界面说支持、后端说不支持的漂移。

  页面结构（四块）：
    1) 概览卡   —— 支持格式总数 / 已启用引擎数 / 多引擎认领的格式数
    2) 引擎能力矩阵 —— 行=引擎，列=该引擎支持的后缀（el-tag）
    3) 格式 → 引擎反查表 —— 每个后缀最终由哪些引擎认领（可能多个引擎都声称支持）
    4) 说明区块 —— 数据来源、docling 需显式启动等注意事项

  说明区块额外提醒：某些引擎（如 docling）需要显式启动
  （compose 里挂在 profiles: ["docling"] 下，默认不启动），
  因此矩阵里可能出现"后缀存在但引擎不可用"的情况。
-->
<template>
  <div class="pc-page">
    <!-- 顶部工具条：标题 + 数据来源说明 + 刷新 -->
    <div class="pc-bar">
      <el-button size="small" @click="goBack">‹ 返回</el-button>
      <span class="title">🧩 解析能力矩阵</span>
      <span class="hint">当前部署实际生效的解析能力（后端从 LightRAG 解析注册表实时推导）</span>
      <span class="spacer"></span>
      <el-button size="small" type="primary" :loading="loading" @click="load">🔄 刷新</el-button>
    </div>

    <!-- 首屏加载中 -->
    <div v-if="loading && !loaded" class="pc-empty">
      <div class="pc-empty-icon">⏳</div>
      <div class="pc-empty-text">正在读取解析能力…</div>
    </div>

    <!-- 拉取失败 / 数据为空：给明确提示，不白屏 -->
    <div v-else-if="errorText" class="pc-empty">
      <div class="pc-empty-icon">⚠️</div>
      <div class="pc-empty-text">{{ errorText }}</div>
      <div class="pc-empty-hint">暂无法获取解析能力，请确认 LightRAG 服务状态</div>
      <el-button size="small" type="primary" plain style="margin-top:12px" @click="load">重试</el-button>
    </div>

    <template v-else>
      <!-- ============ 1. 顶部概览卡 ============ -->
      <div class="pc-overview">
        <div class="ov-card">
          <div class="ov-value">{{ extensions.length }}</div>
          <div class="ov-key">当前支持格式数</div>
          <div class="ov-desc">可直接上传的后缀总数</div>
        </div>
        <div class="ov-card">
          <div class="ov-value">{{ engineRows.length }}</div>
          <div class="ov-key">已启用引擎数</div>
          <div class="ov-desc">endpoint 已配置、可实际调用的解析引擎</div>
        </div>
        <div class="ov-card">
          <div class="ov-value">{{ multiEngineCount }}</div>
          <div class="ov-key">多引擎认领格式</div>
          <div class="ov-desc">同一后缀有多个引擎声称支持，最终按路由规则选一条</div>
        </div>
      </div>

      <!-- ============ 2. 引擎能力矩阵 ============ -->
      <div class="pc-card">
        <div class="pc-card-title">🧱 引擎能力矩阵</div>
        <div class="pc-card-desc">
          行 = 解析引擎，列 = 该引擎支持的后缀。本表反映的是**当前部署实际生效**的能力，
          由后端从 LightRAG 的解析注册表实时拉取；引擎不可用（未配置 endpoint / 服务未启动）时不会出现在这里。
        </div>
        <el-table :data="engineRows" stripe size="small" style="width:100%"
                  empty-text="没有可用引擎（后端未返回引擎能力矩阵）">
          <el-table-column label="解析引擎" min-width="150">
            <template #default="{ row }">
              <el-tag size="small" effect="plain" :type="engineTagType(row.name)">{{ row.name }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="支持的后缀" min-width="420">
            <template #default="{ row }">
              <!-- 后缀多时用标签云平铺；没有后缀的引擎显示占位文案 -->
              <div v-if="row.extensions.length" class="pc-tags">
                <el-tag v-for="ext in row.extensions" :key="ext" size="small"
                        effect="plain" class="pc-ext-tag">{{ ext }}</el-tag>
              </div>
              <span v-else class="pc-dim">该引擎未声明可解析的后缀</span>
            </template>
          </el-table-column>
          <el-table-column label="后缀数" width="90" align="right">
            <template #default="{ row }">{{ row.extensions.length }}</template>
          </el-table-column>
        </el-table>
      </div>

      <!-- ============ 3. 格式 → 引擎反查表 ============ -->
      <div class="pc-card">
        <div class="pc-card-title">🔀 格式 → 引擎映射</div>
        <div class="pc-card-desc">
          反查视角：每个后缀最终会走哪条解析链路。同一个后缀可能有多个引擎声称支持，
          实际由 <code>LIGHTRAG_PARSER</code> 路由规则决定走哪一条。
          「在上传白名单内」列由后端按当前路由规则算出——白名单是"真能解析"的范围，
          与"某引擎声称支持"不是一回事。
        </div>
        <el-table :data="formatRows" stripe size="small" style="width:100%"
                  empty-text="没有可解析的格式">
          <el-table-column label="后缀" width="120">
            <template #default="{ row }">
              <span class="pc-ext">{{ row.ext }}</span>
            </template>
          </el-table-column>
          <el-table-column label="在上传白名单内" width="130" align="center">
            <template #default="{ row }">
              <!-- 白名单 = 后端按当前路由规则算出的"真能解析"的后缀，与引擎声明不完全重合 -->
              <el-tag v-if="row.uploadable" size="small" effect="plain" type="success">可上传</el-tag>
              <el-tag v-else size="small" effect="plain" type="info">不在白名单</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="可认领该格式的引擎" min-width="380">
            <template #default="{ row }">
              <div v-if="row.engines.length" class="pc-tags">
                <el-tag v-for="e in row.engines" :key="e" size="small"
                        effect="plain" :type="engineTagType(e)">{{ e }}</el-tag>
              </div>
              <span v-else class="pc-dim">当前没有可用引擎声明该后缀（引擎未启动 / endpoint 未配置）</span>
            </template>
          </el-table-column>
          <el-table-column label="链路数" width="90" align="right">
            <template #default="{ row }">
              <span :class="{ 'pc-warn': row.engines.length > 1 }">{{ row.engines.length }}</span>
            </template>
          </el-table-column>
          <el-table-column label="说明" min-width="200">
            <template #default="{ row }">
              <span class="pc-dim">{{ chainText(row) }}</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <!-- ============ 4. 说明区块 ============ -->
      <div class="pc-card pc-note">
        <div class="pc-card-title">ℹ️ 这份数据是怎么来的</div>
        <ul class="pc-notes">
          <li>
            数据来自 LightRAG 的解析注册表<b>实时推导</b>（<code>GET /documents/supported_file_types</code> → <code>GET /api/docs/supported-formats</code>），
            随 <code>LIGHTRAG_PARSER</code> 路由规则与已配置的在线解析服务变化；装了新引擎或改了路由规则，这里立刻跟着变。
          </li>
          <li>
            某些引擎（如 <b>docling</b>）需要显式启动——它在 compose 里挂在 <code>profiles: ["docling"]</code> 下，
            默认<b>不启动</b>。因此可能出现"<b>后缀存在但引擎不可用</b>"的情况：后缀在注册表里声明着，
            但引擎对应的服务没跑或 endpoint 没配，文档实际不会走它。
          </li>
          <li>
            PDF 默认走百度 PaddleOCR-VL 在线解析（<code>baidu</code> 引擎）；未配置 <code>BAIDU_API_KEY</code> +
            <code>BAIDU_SECRET_KEY</code> 时会落到 <code>legacy</code>，系统照常工作，只是版面信息丢失。
          </li>
          <li>
            矩阵里的"支持"只代表<b>能被解析</b>，不代表一定被路由选中。真正走哪条链路，以
            <code>LIGHTRAG_PARSER</code> 的匹配顺序为准（第一条命中的规则生效，<code>*</code> 是兜底规则）。
          </li>
        </ul>
      </div>
    </template>
  </div>
</template>

<script setup>
// ref 存加载态与数据；computed 派生矩阵/反查表；onMounted 首屏拉一次
import { ref, computed, onMounted } from 'vue';
// 编程式导航：返回上一页（文档管理页）
import { useRouter } from 'vue-router';

/* ============================================================
 * 数据状态
 * ============================================================ */
// 加载中标志：刷新按钮转圈；loaded 区分"从未成功加载"和"已加载"（决定首屏显示加载文案还是空态）
const loading = ref(false);
const loaded = ref(false);
// 错误文案：非空时页面显示友好空态而不是白屏
const errorText = ref('');
// 后端返回的支持后缀列表（带前导点，如 '.docx'）
const extensions = ref([]);
// 后端返回的引擎能力矩阵：引擎名 → 后缀数组
const engines = ref({});

/* ============================================================
 * 派生数据
 * ============================================================ */
/**
 * 引擎矩阵行：把 engines 映射成表格行（引擎名 + 它支持的后缀数组）。
 * 后缀已统一转小写并去掉可能的"点"，展示时再补回前导点。
 */
const engineRows = computed(() => {
  // engines 可能是 null / 非对象，兜底成空数组，避免 map 报错
  return Object.keys(engines.value || {}).map((name) => ({
    name,
    extensions: uniqExts(engines.value[name])
  }));
});

/**
 * 格式 → 引擎反查行：遍历引擎矩阵，把后缀归并到"后缀 → 引擎数组"。
 * 后缀总数比引擎数多得多，所以按后缀建索引更贴近"用户上传什么"这个视角。
 */
const formatRows = computed(() => {
  // 先建一张 后缀 → 引擎名[] 的索引
  const index = new Map();
  // 白名单里的后缀先建好空条目：这样"白名单有、但没引擎认领"的后缀也会出现在表里（提示为不可用）
  for (const ext of extensions.value) index.set(ext, []);
  // 遍历每个引擎及其支持的后缀
  for (const row of engineRows.value) {
    for (const ext of row.extensions) {
      // 该后缀还没有任何引擎 → 新建一个列表
      if (!index.has(ext)) index.set(ext, []);
      // 把当前引擎追加进去（一个后缀可以被多个引擎认领）
      index.get(ext).push(row.name);
    }
  }
  // 白名单集合：判断某个后缀能不能真的上传
  const allow = new Set(extensions.value);
  // 后缀按字母序排，表格读起来稳定
  return Array.from(index.keys()).sort().map((ext) => ({
    ext,
    engines: index.get(ext),
    // 是否在上传白名单内（后端按当前路由规则算出的"真能解析"范围）
    uploadable: allow.has(ext)
  }));
});

/**
 * 多引擎认领的格式数：同一后缀被 2 个以上引擎声称支持的数量。
 * 这类格式才是"路由规则一改，链路就变"的高风险项。
 */
const multiEngineCount = computed(() => formatRows.value.filter(r => r.engines.length > 1).length);

/* ============================================================
 * 工具方法
 * ============================================================ */
/**
 * normalizeExt —— 后缀归一：统一小写、保证带前导点。
 * 后端已给带点的后缀，这里做一次防御（空值 / 大写 / 缺点都规整掉）。
 */
function normalizeExt(e) {
  // 非字符串直接丢弃
  if (typeof e !== 'string') return '';
  const s = e.trim().toLowerCase();
  // 空串丢弃
  if (!s) return '';
  // 补前导点：后端约定是 ".docx"，缺点的补上
  return s.startsWith('.') ? s : '.' + s;
}

/**
 * uniqExts —— 后缀数组归一 + 去重。
 * 后端给的是带点的小写后缀，这里做防御性规整（空值丢弃、缺点补点、重复去重）。
 */
function uniqExts(list) {
  // 非数组兜底成空数组
  if (!Array.isArray(list)) return [];
  // 归一后用 Set 去重，再转回数组
  return Array.from(new Set(list.map(normalizeExt).filter(Boolean)));
}

/**
 * engineTagType —— 引擎名 → el-tag 的 type。
 * 按引擎语义分色，方便一眼区分"本地引擎"和"在线服务引擎"。
 */
function engineTagType(name) {
  // native / mdconv / legacy 是本地引擎
  if (['native', 'mdconv', 'legacy'].includes(name)) return 'info';
  // baidu / mineru / docling 是走在线或外部服务的引擎
  if (['baidu', 'mineru', 'docling'].includes(name)) return 'warning';
  // 其余未知引擎用默认色
  return '';
}

/**
 * chainText —— 给某个后缀写一句"实际走哪条链路"的说明。
 * 单引擎：直接说是哪条链路；多引擎：提示由路由规则决定；无引擎：说明当前不可用。
 */
function chainText(row) {
  // 没有引擎认领：这个后缀当前没有可用链路
  if (!row.engines.length) return '当前无可用链路';
  // 只有一个引擎：链路确定
  if (row.engines.length === 1) return `走 ${row.engines[0]} 链路`;
  // 多个引擎：由 LIGHTRAG_PARSER 路由顺序决定
  return `由路由规则决定（${row.engines.join(' / ')}）`;
}

/* ============================================================
 * 数据加载
 * ============================================================ */
/**
 * load —— 拉取后端的解析能力数据。
 * 失败时写 errorText，模板据此显示"暂无法获取解析能力"的空态，不会白屏。
 */
async function load() {
  // 亮加载态：刷新按钮转圈
  loading.value = true;
  // 清掉上一次的错误文案，否则重试成功后错误提示还挂着
  errorText.value = '';
  try {
    // 拉白名单 + 引擎矩阵（nginx 只代理 /api/，路径不能漏前缀）
    const r = await fetch('/api/docs/supported-formats');
    // HTTP 层出错（后端 5xx / 网关异常）：这里抛，落到 catch
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const j = await r.json();
    // 业务失败：后端可能带 error / message 文案
    if (!j || j.ok === false) {
      errorText.value = (j && (j.error || j.message)) || '后端返回了失败的响应';
      return;
    }
    // extensions：后端给的是带点的后缀数组；空数组说明拿不到能力清单
    extensions.value = uniqExts(j.extensions);
    // engines：引擎名 → 后缀数组；不是对象时兜底成空对象
    engines.value = (j.engines && typeof j.engines === 'object') ? j.engines : {};
    // 标记已成功加载：首屏"加载中"文案切走
    loaded.value = true;
    // 两项都空说明后端连兜底清单都没给出来，按"拿不到能力"处理
    if (!extensions.value.length && !Object.keys(engines.value).length) {
      errorText.value = '后端未返回可用的解析能力数据';
    }
  // 网络异常 / 响应不是 JSON：统一给出可读的提示
  } catch (e) {
    errorText.value = '读取解析能力失败：' + (e && e.message ? e.message : e);
  // finally 保证 loading 复位，否则刷新按钮永久转圈
  } finally {
    loading.value = false;
  }
}

// 返回上一页（用户多半是从文档管理页点进来的）
function goBack() { router.push('/doc'); }

// 路由实例
const router = useRouter();

// 首屏拉一次数据
onMounted(load);
</script>

<style scoped>
/* ============================================================
 * 页面根容器
 * ============================================================ */
.pc-page {
  padding: 14px 20px 22px;
  height: 100%;
  overflow: auto;
  box-sizing: border-box;
  font-size: 14px;
}

/* ---------- 顶部工具条（与 DocView 的 .docbar 同一套视觉） ---------- */
.pc-bar {
  display: flex; align-items: center; gap: 12px;
  margin-bottom: 14px;
  padding: 12px 18px;
  background: rgba(255, 255, 255, .82);
  border: 1px solid var(--border);
  border-radius: 12px;
  backdrop-filter: blur(4px);
}
.pc-bar .title { font-size: 22px; font-weight: 800; color: var(--text-1); }
.pc-bar .hint { font-size: 15px; color: var(--text-2); font-weight: 500; }
.pc-bar .spacer { flex: 1; }

/* ---------- 空态 / 错误态 ---------- */
.pc-empty {
  text-align: center;
  padding: 70px 20px;
  color: var(--text-2);
  background: rgba(255, 255, 255, .72);
  border: 1px solid var(--border);
  border-radius: 12px;
}
.pc-empty-icon { font-size: 48px; margin-bottom: 8px; }
.pc-empty-text { font-size: 16px; font-weight: 700; color: var(--text-1); margin-bottom: 6px; }
.pc-empty-hint { font-size: 13px; color: var(--text-3); }

/* ---------- 概览卡 ---------- */
.pc-overview {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}
.ov-card {
  padding: 16px 18px;
  background: rgba(255, 255, 255, .84);
  border: 1px solid var(--border);
  border-left: 4px solid var(--primary);
  border-radius: 12px;
}
.ov-value {
  font-size: 30px; font-weight: 800; color: var(--text-1);
  font-variant-numeric: tabular-nums; line-height: 1.2;
}
.ov-key { font-size: 14px; font-weight: 700; color: var(--text-1); margin-top: 2px; }
.ov-desc { font-size: 12.5px; color: var(--text-3); margin-top: 2px; }

/* ---------- 通用卡片 ---------- */
.pc-card {
  padding: 16px 18px;
  margin-bottom: 14px;
  background: rgba(255, 255, 255, .84);
  border: 1px solid var(--border);
  border-radius: 12px;
}
.pc-card-title {
  font-size: 15px; font-weight: 800; color: var(--text-1);
  padding-left: 9px; position: relative; margin-bottom: 6px;
}
/* 标题左侧色条（与日志页 .bd-title 同款） */
.pc-card-title::before {
  content: ''; position: absolute; left: 0; top: 2px; bottom: 2px;
  width: 4px; border-radius: 2px;
  background: linear-gradient(180deg, var(--primary), var(--tint-purple-bd));
}
.pc-card-desc {
  font-size: 12.5px; color: var(--text-2); line-height: 1.7;
  margin-bottom: 12px;
}
.pc-card-desc code, .pc-note code {
  font-family: Consolas, "Courier New", monospace;
  font-size: 12px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--primary-soft);
  color: var(--primary-strong);
}

/* ---------- 后缀标签云 ---------- */
.pc-tags { display: flex; flex-wrap: wrap; gap: 6px; }
.pc-ext-tag { margin: 0; }
.pc-ext {
  font-family: Consolas, "Courier New", monospace;
  font-weight: 700; color: var(--primary-strong);
}
.pc-dim { font-size: 12.5px; color: var(--text-3); }
/* 多引擎认领时给个警示色，提醒"这条链路会随路由变化" */
.pc-warn { color: var(--gold); font-weight: 700; }

/* ---------- 说明区块 ---------- */
.pc-notes { margin: 4px 0 0; padding-left: 22px; }
.pc-notes li {
  font-size: 13px; color: var(--text-2); line-height: 1.9; margin-bottom: 6px;
}
.pc-notes b { color: var(--text-1); }
</style>
