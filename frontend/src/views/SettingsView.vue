<!--
  SettingsView.vue —— v3.0 P12 用户友好的 LLM / Embedding 配置页
  ================================================================
  目标：让不懂 .env 的教师能自己填写 LLM 配置，立刻测试连通。

  行业实践：
    - API key 输入框：通连后自动掩码 + "显示完整" 按钮（30s 后再掩）
    - 字段分两大块：LLM / Embedding，可分开测试
    - 提供 6 个常见 provider 模板（OpenAI / DeepSeek / SiliconFlow / 智谱 / 月之暗面 / Ollama）
    - 一键测试连通：调 /api/settings/test/{llm,embedding}
    - 已通连的字段显示 ✓ 绿色标记 + 上次测试时间

  路由：/settings
-->
<template>
  <div class="settings-page">
    <div class="bar">
      <span class="brand">⚙ 系统设置</span>
      <el-button size="small" @click="goBack">‹ 返回</el-button>
    </div>

    <div class="container">
      <div class="status-card" :class="statusOkClass">
        <div class="status-icon">{{ status.fernetOk && !status.needsSetup ? '✓' : '⚠' }}</div>
        <div class="status-info">
          <div class="status-title">{{ status.fernetOk && !status.needsSetup ? '系统已就绪' : '需要配置' }}</div>
          <div class="status-desc">
            <template v-if="!status.fernetOk">FERNET_KEY 不可用：{{ status.fernetMessage || '未知错误' }}</template>
            <template v-else-if="status.needsSetup">请填写 LLM 与 Embedding 配置，并测试连通</template>
            <template v-else>LLM 与 Embedding 均已配置 · 最后更新 {{ formatTime(status.meta?.updatedAt) }}</template>
          </div>
        </div>
      </div>

      <div class="config-card">
        <div class="card-head">
          <div class="head-l">
            <span class="head-icon">🤖</span>
            <span class="head-title">大语言模型（LLM）</span>
            <el-tag v-if="llmTested" :type="llmOk ? 'success' : 'danger'" size="small">
              {{ llmOk ? '✓ 已连通' : '✗ 测试失败' }}
            </el-tag>
          </div>
          <el-button :loading="testing.llm" size="small" @click="testConn('llm')">测试连通</el-button>
        </div>

        <el-form label-width="120px" size="default">
          <el-form-item label="服务提供方">
            <el-select v-model="providerPreset.llm" @change="applyPreset('llm')" style="width: 240px">
              <el-option v-for="(p, key) in PRESETS" :key="key" :label="p.label" :value="key" />
            </el-select>
            <span class="form-tip">预设 11 家国内外供应商 + 自定义；选错可改右侧"协议"</span>
          </el-form-item>

          <el-form-item label="Base URL">
            <el-input v-model="form.llm.bindingHost" placeholder="https://api.openai.com" clearable />
          </el-form-item>

          <el-form-item label="端点路径">
            <el-input v-model="form.llm.endpoint" placeholder="/v1/chat/completions">
              <template #append>
                <el-select v-model="form.llm.protocol" style="width: 130px">
                  <el-option label="OpenAI 协议" value="openai" />
                  <el-option label="Anthropic 协议" value="anthropic" />
                  <el-option label="Gemini 协议" value="gemini" />
                </el-select>
              </template>
            </el-input>
            <span class="form-tip">不同协议差异：OpenAI=Authorization / Anthropic=x-api-key / Gemini={model} in path</span>
          </el-form-item>

          <el-form-item label="模型名">
            <el-input v-model="form.llm.modelName" placeholder="如 deepseek-ai/DeepSeek-V3" clearable />
          </el-form-item>

          <el-form-item label="API Key">
            <el-input
              v-model="form.llm.apiKey"
              :type="llmShowPlain ? 'text' : 'password'"
              :placeholder="form.llm.apiKey ? '已设置（掩码显示）' : 'sk-...'">
              <template #prefix>🔑</template>
              <template #append>
                <el-button text size="small" @click="togglePlain('llm')">
                  {{ llmShowPlain ? '隐藏' : '显示完整' }}
                </el-button>
              </template>
            </el-input>
            <span class="form-tip">通连后默认掩码；点击"显示完整"临时查看明文（30s 后自动重新掩码）</span>
          </el-form-item>

          <div v-if="llmTestResult" class="test-result" :class="llmOk ? 'ok' : 'fail'">
            {{ llmTestResult }}
          </div>
        </el-form>
      </div>

      <div class="config-card">
        <div class="card-head">
          <div class="head-l">
            <span class="head-icon">📊</span>
            <span class="head-title">Embedding 模型</span>
            <el-tag v-if="embedTested" :type="embedOk ? 'success' : 'danger'" size="small">
              {{ embedOk ? '✓ 已连通' : '✗ 测试失败' }}
            </el-tag>
          </div>
          <el-button :loading="testing.embed" size="small" @click="testConn('embed')">测试连通</el-button>
        </div>

        <el-form label-width="120px" size="default">
          <el-form-item label="服务提供方">
            <el-select v-model="providerPreset.embed" @change="applyPreset('embed')" style="width: 240px">
              <el-option v-for="(p, key) in PRESETS" :key="key" :label="p.label" :value="key" />
            </el-select>
          </el-form-item>

          <el-form-item label="Base URL">
            <el-input v-model="form.embedding.bindingHost" placeholder="https://api.openai.com" clearable />
          </el-form-item>

          <el-form-item label="端点路径">
            <el-input v-model="form.embedding.endpoint" placeholder="/v1/embeddings">
              <template #append>
                <el-select v-model="form.embedding.protocol" style="width: 130px">
                  <el-option label="OpenAI 协议" value="openai" />
                  <el-option label="Gemini 协议" value="gemini" />
                </el-select>
              </template>
            </el-input>
          </el-form-item>

          <el-form-item label="模型名">
            <el-input v-model="form.embedding.modelName" placeholder="如 BAAI/bge-m3" clearable />
          </el-form-item>

          <el-form-item label="向量维度">
            <el-input-number v-model="form.embedding.dim" :min="128" :max="4096" :step="128" />
          </el-form-item>

          <el-form-item label="API Key">
            <el-input
              v-model="form.embedding.apiKey"
              :type="embedShowPlain ? 'text' : 'password'"
              :placeholder="form.embedding.apiKey ? '已设置（掩码显示）' : 'sk-...'">
              <template #prefix>🔑</template>
              <template #append>
                <el-button text size="small" @click="togglePlain('embed')">
                  {{ embedShowPlain ? '隐藏' : '显示完整' }}
                </el-button>
              </template>
            </el-input>
          </el-form-item>

          <div v-if="embedTestResult" class="test-result" :class="embedOk ? 'ok' : 'fail'">
            {{ embedTestResult }}
          </div>
        </el-form>
      </div>

      <div class="action-bar">
        <el-button @click="reset">恢复默认</el-button>
        <el-button type="primary" :loading="saving" size="large" @click="save">保存配置</el-button>
      </div>

      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="关于 API Key 安全"
        description="所有 API Key 用 Fernet 对称加密后存到 config/settings.enc.json，主密钥走环境变量 FERNET_KEY。"
        style="margin-top: 16px;" />
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import {
  getSettingsApi, updateSettingsApi,
  getSettingsStatus, testLlmConn, testEmbedConn,
  revealKeyApi,
} from '../composables/useTopics.js';

const router = useRouter();

const status = ref({ fernetOk: false, needsSetup: true, meta: {} });
const statusOkClass = computed(() =>
  status.value.fernetOk && !status.value.needsSetup ? 'ok' : 'warn'
);
const saving = ref(false);
const testing = reactive({ llm: false, embed: false });
const llmTested = ref(false);
const llmOk = ref(false);
const llmTestResult = ref('');
const embedTested = ref(false);
const embedOk = ref(false);
const embedTestResult = ref('');

const llmShowPlain = ref(false);
const embedShowPlain = ref(false);
let _llmHideTimer = null;
let _embedHideTimer = null;
const llmOriginalKey = ref('');
const embedOriginalKey = ref('');

const form = reactive({
  llm: { provider: 'openai', bindingHost: '', endpoint: '/v1/chat/completions',
         protocol: 'openai', modelName: '', apiKey: '' },
  embedding: { provider: 'openai', bindingHost: '', endpoint: '/v1/embeddings',
               protocol: 'openai', modelName: '', apiKey: '', dim: 1024 },
});
const providerPreset = reactive({ llm: 'custom', embed: 'custom' });

// 预设字典（参考各供应商官方文档的端点路径）
//   行业实践：不同供应商即使都"兼容 OpenAI"，端点路径差异：
//     OpenAI / SiliconFlow / DeepSeek / Ollama / vLLM：/v1/chat/completions
//     Anthropic Claude：/v1/messages（特殊 header x-api-key）
//     Google Gemini：/v1beta/models/{model}:generateContent（不同 body）
//     智谱 GLM：/api/paas/v4/chat/completions（专属 path）
//   所以 PRESETS 同时记录 baseURL 和 端点路径+鉴权方式，方便后端正确调用。
const PRESETS = {
  openai: {
    label: 'OpenAI',
    llm: { bindingHost: 'https://api.openai.com', endpoint: '/v1/chat/completions',
           llmModel: 'gpt-4o-mini', authHeader: 'Authorization' },
    embed: { bindingHost: 'https://api.openai.com', endpoint: '/v1/embeddings',
             embedModel: 'text-embedding-3-small', embedDim: 1536, authHeader: 'Authorization' },
    protocol: 'openai',
  },
  siliconflow: {
    label: 'SiliconFlow（硅基流动）',
    llm: { bindingHost: 'https://api.siliconflow.cn', endpoint: '/v1/chat/completions',
           llmModel: 'deepseek-ai/DeepSeek-V3', authHeader: 'Authorization' },
    embed: { bindingHost: 'https://api.siliconflow.cn', endpoint: '/v1/embeddings',
             embedModel: 'BAAI/bge-m3', embedDim: 1024, authHeader: 'Authorization' },
    protocol: 'openai',
  },
  deepseek: {
    label: 'DeepSeek',
    llm: { bindingHost: 'https://api.deepseek.com', endpoint: '/v1/chat/completions',
           llmModel: 'deepseek-chat', authHeader: 'Authorization' },
    embed: { bindingHost: '', endpoint: '', embedModel: '', embedDim: 1024, authHeader: '' },
    protocol: 'openai',
  },
  zhipu: {
    label: '智谱 GLM',
    llm: { bindingHost: 'https://open.bigmodel.cn', endpoint: '/api/paas/v4/chat/completions',
           llmModel: 'glm-4-flash', authHeader: 'Authorization' },
    embed: { bindingHost: 'https://open.bigmodel.cn', endpoint: '/api/paas/v4/embeddings',
             embedModel: 'embedding-2', embedDim: 1024, authHeader: 'Authorization' },
    protocol: 'openai',
  },
  moonshot: {
    label: '月之暗面 Kimi',
    llm: { bindingHost: 'https://api.moonshot.cn', endpoint: '/v1/chat/completions',
           llmModel: 'moonshot-v1-8k', authHeader: 'Authorization' },
    embed: { bindingHost: '', endpoint: '', embedModel: '', embedDim: 1024, authHeader: '' },
    protocol: 'openai',
  },
  qwen_dashscope: {
    label: '阿里云百炼 / 通义千问',
    llm: { bindingHost: 'https://dashscope.aliyuncs.com', endpoint: '/compatible-mode/v1/chat/completions',
           llmModel: 'qwen-plus', authHeader: 'Authorization' },
    embed: { bindingHost: 'https://dashscope.aliyuncs.com', endpoint: '/compatible-mode/v1/embeddings',
             embedModel: 'text-embedding-v3', embedDim: 1024, authHeader: 'Authorization' },
    protocol: 'openai',
  },
  anthropic: {
    label: 'Anthropic Claude',
    llm: { bindingHost: 'https://api.anthropic.com', endpoint: '/v1/messages',
           llmModel: 'claude-3-5-haiku-20241022', authHeader: 'x-api-key' },
    embed: { bindingHost: '', endpoint: '', embedModel: '', embedDim: 1024, authHeader: '' },
    protocol: 'anthropic',
  },
  gemini: {
    label: 'Google Gemini',
    llm: { bindingHost: 'https://generativelanguage.googleapis.com', endpoint: '/v1beta/models/{model}:generateContent',
           llmModel: 'gemini-2.0-flash-exp', authHeader: 'x-goog-api-key' },
    embed: { bindingHost: 'https://generativelanguage.googleapis.com', endpoint: '/v1beta/models/{model}:embedContent',
             embedModel: 'text-embedding-004', embedDim: 768, authHeader: 'x-goog-api-key' },
    protocol: 'gemini',
  },
  ollama: {
    label: 'Ollama（本地）',
    llm: { bindingHost: 'http://127.0.0.1:11434', endpoint: '/v1/chat/completions',
           llmModel: 'qwen2.5', authHeader: 'Authorization' },
    embed: { bindingHost: 'http://127.0.0.1:11434', endpoint: '/v1/embeddings',
             embedModel: 'nomic-embed-text', embedDim: 768, authHeader: 'Authorization' },
    protocol: 'openai',
  },
  vllm: {
    label: 'vLLM（本地 / 自建）',
    llm: { bindingHost: 'http://127.0.0.1:8000', endpoint: '/v1/chat/completions',
           llmModel: 'meta-llama/Llama-3-8B-Instruct', authHeader: 'Authorization' },
    embed: { bindingHost: 'http://127.0.0.1:8000', endpoint: '/v1/embeddings',
             embedModel: 'BAAI/bge-m3', embedDim: 1024, authHeader: 'Authorization' },
    protocol: 'openai',
  },
  custom: {
    label: '🔧 自定义（任意 OpenAI 兼容 / 自建网关）',
    llm: { bindingHost: '', endpoint: '/v1/chat/completions', llmModel: '', authHeader: 'Authorization' },
    embed: { bindingHost: '', endpoint: '/v1/embeddings', embedModel: '', embedDim: 1024, authHeader: 'Authorization' },
    protocol: 'openai',
  },
};

function applyPreset(section) {
  const presetName = section === 'llm' ? providerPreset.llm : providerPreset.embed;
  if (presetName === 'custom') return;  // 自定义不覆盖现有值
  const p = PRESETS[presetName];
  if (!p) return;
  if (section === 'llm') {
    form.llm.bindingHost = p.llm.bindingHost;
    form.llm.endpoint = p.llm.endpoint;
    form.llm.protocol = p.protocol;
    form.llm.provider = p.protocol;       // provider 与协议同步（V2 兼容字段）
    if (p.llm.llmModel) form.llm.modelName = p.llm.llmModel;
  } else {
    form.embedding.bindingHost = p.embed.bindingHost;
    form.embedding.endpoint = p.embed.endpoint;
    form.embedding.protocol = p.protocol;
    form.embedding.provider = p.protocol;
    if (p.embed.embedModel) form.embedding.modelName = p.embed.embedModel;
    if (p.embed.embedDim) form.embedding.dim = p.embed.embedDim;
  }
}

/**
 * matchPreset —— 拿 settings 后端，按当前 form 内容自动识别预设
 *   匹配规则：baseURL + endpoint 两者都相等 → 命中预设；否则 "custom"
 */
function matchPreset(section) {
  const sec = section === 'llm' ? form.llm : form.embedding;
  const base = (sec.bindingHost || '').replace(/\/$/, '');
  const ep = sec.endpoint || '';
  for (const [key, p] of Object.entries(PRESETS)) {
    if (key === 'custom') continue;
    const preset = section === 'llm' ? p.llm : p.embed;
    if (!preset || !preset.bindingHost) continue;
    if (preset.bindingHost.replace(/\/$/, '') === base && preset.endpoint === ep) {
      return key;
    }
  }
  return 'custom';
}

function togglePlain(section) {
  if (section === 'llm') {
    if (llmShowPlain.value) {
      llmShowPlain.value = false;
      form.llm.apiKey = llmOriginalKey.value || form.llm.apiKey;
      if (_llmHideTimer) { clearTimeout(_llmHideTimer); _llmHideTimer = null; }
      return;
    }
    revealKeyApi('llm').then(r => {
      if (r.plainKey) {
        llmOriginalKey.value = form.llm.apiKey;
        form.llm.apiKey = r.plainKey;
        llmShowPlain.value = true;
        ElMessage.info('明文已显示，30 秒后自动重新掩码');
        if (_llmHideTimer) clearTimeout(_llmHideTimer);
        _llmHideTimer = setTimeout(() => {
          form.llm.apiKey = llmOriginalKey.value;
          llmShowPlain.value = false;
        }, 30000);
      } else {
        ElMessage.warning('该 section 未配置 API Key');
      }
    }).catch(e => ElMessage.error('取明文失败：' + e.message));
  } else {
    if (embedShowPlain.value) {
      embedShowPlain.value = false;
      form.embedding.apiKey = embedOriginalKey.value || form.embedding.apiKey;
      if (_embedHideTimer) { clearTimeout(_embedHideTimer); _embedHideTimer = null; }
      return;
    }
    revealKeyApi('embed').then(r => {
      if (r.plainKey) {
        embedOriginalKey.value = form.embedding.apiKey;
        form.embedding.apiKey = r.plainKey;
        embedShowPlain.value = true;
        ElMessage.info('明文已显示，30 秒后自动重新掩码');
        if (_embedHideTimer) clearTimeout(_embedHideTimer);
        _embedHideTimer = setTimeout(() => {
          form.embedding.apiKey = embedOriginalKey.value;
          embedShowPlain.value = false;
        }, 30000);
      } else {
        ElMessage.warning('该 section 未配置 API Key');
      }
    }).catch(e => ElMessage.error('取明文失败：' + e.message));
  }
}

async function loadSettings() {
  try {
    const [s, st] = await Promise.all([getSettingsApi(), getSettingsStatus()]);
    status.value = st;
    if (s.llm) form.llm = { ...form.llm, ...s.llm };
    if (s.embedding) form.embedding = { ...form.embedding, ...s.embedding };
    // 智能匹配：拿 settings 后端 matchPreset（按 baseURL + endpoint + model 自动选预设）
    if (s.llm?.bindingHost) providerPreset.llm = matchPreset('llm');
    if (s.embedding?.bindingHost) providerPreset.embed = matchPreset('embed');
    if (st.meta && st.meta.llmLastTestOk !== null && st.meta.llmLastTestOk !== undefined) {
      llmTested.value = true;
      llmOk.value = !!st.meta.llmLastTestOk;
      llmTestResult.value = st.meta.llmLastTestMessage || (llmOk.value ? '上次测试成功' : '上次测试失败');
    }
    if (st.meta && st.meta.embeddingLastTestOk !== null && st.meta.embeddingLastTestOk !== undefined) {
      embedTested.value = true;
      embedOk.value = !!st.meta.embeddingLastTestOk;
      embedTestResult.value = st.meta.embeddingLastTestMessage || (embedOk.value ? '上次测试成功' : '上次测试失败');
    }
  } catch (e) {
    ElMessage.error('加载设置失败：' + e.message);
  }
}

async function save() {
  saving.value = true;
  try {
    const patch = {
      llm: {
        provider: form.llm.provider,           // 兼容字段
        protocol: form.llm.protocol,
        bindingHost: form.llm.bindingHost,
        endpoint: form.llm.endpoint,
        modelName: form.llm.modelName,
      },
      embedding: {
        provider: form.embedding.provider,
        protocol: form.embedding.protocol,
        bindingHost: form.embedding.bindingHost,
        endpoint: form.embedding.endpoint,
        modelName: form.embedding.modelName,
        dim: form.embedding.dim,
      },
    };
    // apiKey 不为空且不是 ENC: 密文 → 当作新明文提交
    if (form.llm.apiKey && !form.llm.apiKey.startsWith('ENC:')) patch.llm.apiKey = form.llm.apiKey;
    if (form.embedding.apiKey && !form.embedding.apiKey.startsWith('ENC:')) patch.embedding.apiKey = form.embedding.apiKey;
    const r = await updateSettingsApi(patch);
    form.llm = { ...form.llm, ...r.llm };
    form.embedding = { ...form.embedding, ...r.embedding };
    ElMessage.success('已保存');
    const st = await getSettingsStatus();
    status.value = st;
    llmShowPlain.value = false;
    embedShowPlain.value = false;
  } catch (e) {
    ElMessage.error('保存失败：' + e.message);
  } finally {
    saving.value = false;
  }
}

async function testConn(section) {
  testing[section] = true;
  try {
    const isLlm = section === 'llm';
    if (isLlm) {
      if (form.llm.apiKey && !form.llm.apiKey.startsWith('ENC:')) {
        await updateSettingsApi({ llm: {
          provider: form.llm.provider, protocol: form.llm.protocol,
          bindingHost: form.llm.bindingHost, endpoint: form.llm.endpoint,
          modelName: form.llm.modelName, apiKey: form.llm.apiKey,
        } });
        form.llm = (await getSettingsApi()).llm;
      }
      const r = await testLlmConn();
      llmTested.value = true; llmOk.value = r.ok;
      llmTestResult.value = (r.ok ? '✓ ' : '✗ ') + r.message;
      ElMessage[r.ok ? 'success' : 'error'](llmTestResult.value);
    } else {
      if (form.embedding.apiKey && !form.embedding.apiKey.startsWith('ENC:')) {
        await updateSettingsApi({ embedding: {
          provider: form.embedding.provider, protocol: form.embedding.protocol,
          bindingHost: form.embedding.bindingHost, endpoint: form.embedding.endpoint,
          modelName: form.embedding.modelName, dim: form.embedding.dim,
          apiKey: form.embedding.apiKey,
        } });
        form.embedding = (await getSettingsApi()).embedding;
      }
      const r = await testEmbedConn();
      embedTested.value = true; embedOk.value = r.ok;
      embedTestResult.value = (r.ok ? '✓ ' : '✗ ') + r.message;
      ElMessage[r.ok ? 'success' : 'error'](embedTestResult.value);
    }
    const st = await getSettingsStatus();
    status.value = st;
  } catch (e) {
    ElMessage.error('测试失败：' + e.message);
  } finally {
    testing[section] = false;
  }
}

function reset() {
  form.llm = { provider: 'openai', bindingHost: '', modelName: '', apiKey: '' };
  form.embedding = { provider: 'openai', bindingHost: '', modelName: '', apiKey: '', dim: 1024 };
  providerPreset.llm = 'custom';
  providerPreset.embed = 'custom';
  ElMessage.info('已重置（未保存）');
}

function formatTime(ts) {
  if (!ts) return '';
  const d = new Date(typeof ts === 'number' ? ts * 1000 : ts);
  return d.toLocaleString('zh-CN');
}

function goBack() { router.back(); }

onMounted(() => {
  document.title = '系统设置';
  loadSettings();
});

onBeforeUnmount(() => {
  if (_llmHideTimer) clearTimeout(_llmHideTimer);
  if (_embedHideTimer) clearTimeout(_embedHideTimer);
});
</script>

<style scoped>
.settings-page {
  width: 100%;
  height: 100%;
  overflow-y: auto;
  background: linear-gradient(135deg, #d9e4f5 0%, #d2def0 50%, #e0d6ee 100%);
}
.bar {
  display: flex; align-items: center; gap: 10px;
  padding: 9px 16px;
  background: linear-gradient(95deg, var(--chrome, #1f2d3d), var(--chrome-2, #2a4365));
  color: #fff;
  box-shadow: 0 2px 10px rgba(20, 30, 55, .28);
}
.bar .brand { font-size: 16px; font-weight: 700; flex: 1; }
.container { max-width: 820px; margin: 18px auto; padding: 0 16px; }

.status-card {
  display: flex; gap: 14px; align-items: center;
  background: rgba(255, 255, 255, .92);
  border: 1px solid var(--border, #dbe6f5);
  border-left: 4px solid #94a3b8;
  border-radius: 10px;
  padding: 14px 18px;
  margin-bottom: 16px;
}
.status-card.ok { border-left-color: #10b981; }
.status-card.warn { border-left-color: #f59e0b; }
.status-icon {
  font-size: 28px; font-weight: 900; width: 44px; height: 44px;
  border-radius: 50%; background: #f3f4f6; color: #6b7280;
  display: flex; align-items: center; justify-content: center;
}
.status-card.ok .status-icon { background: #d1fae5; color: #059669; }
.status-card.warn .status-icon { background: #fef3c7; color: #d97706; }
.status-title { font-size: 16px; font-weight: 800; }
.status-desc { font-size: 13px; color: var(--text-2, #4a5876); margin-top: 2px; }

.config-card {
  background: rgba(255, 255, 255, .92);
  border: 1px solid var(--border, #dbe6f5);
  border-radius: 12px;
  padding: 16px 20px 20px;
  margin-bottom: 16px;
  box-shadow: 0 4px 14px rgba(28, 39, 66, .06);
}
.card-head {
  display: flex; align-items: center; justify-content: space-between;
  margin-bottom: 14px; padding-bottom: 10px;
  border-bottom: 1px solid var(--border-2, #e5e9f0);
}
.head-l { display: flex; align-items: center; gap: 8px; }
.head-icon { font-size: 22px; }
.head-title { font-size: 15px; font-weight: 800; }
.form-tip { font-size: 12px; color: var(--text-3, #8590a3); margin-left: 10px; }

.test-result {
  margin-top: 6px;
  padding: 8px 12px;
  border-radius: 6px;
  font-size: 13px;
  font-family: 'Consolas', 'Courier New', monospace;
}
.test-result.ok { background: #d1fae5; color: #059669; border: 1px solid #6ee7b7; }
.test-result.fail { background: #fee2e2; color: #dc2626; border: 1px solid #fca5a5; }

.action-bar { display: flex; justify-content: flex-end; gap: 10px; margin-top: 10px; }
</style>