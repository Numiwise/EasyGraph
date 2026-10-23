/*
 * ============================================================================
 * usePipeline.js —— 壳侧管线进度（前端侧）
 * ============================================================================
 *
 * 一句话：轮询后端 /api/pipeline/* 拿到抽取/回答的阶段进度，供组件渲染进度条。
 *
 * 为什么要有这个 composable？
 *   管线进度是一个"多组件共用"的关注点：上传弹窗要看、问答页要看、
 *   管线监控页要看。如果每个组件各写一遍轮询逻辑，会出现三套不一致的
 *   定时器管理（尤其是"组件销毁时要停掉定时器"这件事，最容易漏）。
 *   收在一处后，组件只管调用与渲染。
 *
 * 阶段从哪来？
 *   GET /api/pipeline/stages —— 后端的 PipelineStage 枚举是唯一事实来源。
 *   前端不硬编码阶段名，后端加一个阶段前端不用改代码就能显示。
 *
 * 用法：
 *   const { progress, stageLabel, stages, done, start, stop } = usePipeline(runId)
 *   start()  —— 开始轮询
 *   stop()   —— 组件卸载时务必调
 *
 * ============================================================================
 */

// 从 vue 引入三样东西：ref 造响应式状态、computed 造派生值、onUnmounted 挂卸载钩子
import { ref, computed, onUnmounted } from 'vue'

/**
 * usePipeline —— 组合式函数：跟踪一条管线 run 的实时进度。
 * （composable = Vue 3 的"可复用响应式逻辑单元"：普通函数返回
 *   ref/computed/方法，谁调用谁持有，多个组件互不干扰，
 *   但都走同一套轮询与定时器管理逻辑。）
 *
 * 业务：上传弹窗 / 问答页 / 管线监控页用它轮询 GET /api/pipeline/{runId}
 * 渲染进度条。组件卸载时通过 onUnmounted 自动 stop()，防止定时器泄漏。
 *
 * 返回对象各字段的含义（类型见下方 @returns）：
 *   status     —— 当前状态：queued 排队 / running 执行 / done 完成 / failed 失败
 *   stage      —— 当前阶段 key（后端枚举值），用来高亮步骤格
 *   stageLabel —— 当前阶段中文名，后端直接给，前端不维护映射表
 *   progress   —— 进度百分比 0-100，进度条宽度绑这个
 *   error      —— 失败原因，failed 时显示在红色提示条里
 *   title      —— run 标题（弹窗头部显示"正在处理 xxx 文档"）
 *   stages     —— 已完成的阶段快照
 *   stageDefs  —— 该管线的完整阶段定义（渲染"未到达"的步骤格）
 *   done       —— done 或 failed 都为真，模板据此隐藏进度条、显示结果区
 *   failed     —— 是否失败，只有失败才显示错误文案与重试按钮
 *   start      —— 开始轮询；可传 kind 加载对应阶段定义
 *   stop       —— 停止轮询（组件卸载自动调）
 *   poll       —— 手动拉一次（暴露出来便于"立即刷新"按钮）
 *
 * @param {string} runId  pipeline_run.id，为空时轮询直接空转不请求
 * @returns {{
 *   status:  import('vue').Ref<string>,
 *   stage:   import('vue').Ref<string>,
 *   stageLabel: import('vue').Ref<string>,
 *   progress:   import('vue').Ref<number>,
 *   error:   import('vue').Ref<string>,
 *   title:   import('vue').Ref<string>,
 *   stages:  import('vue').Ref<Array>,
 *   stageDefs: import('vue').Ref<Array>,
 *   done:    import('vue').ComputedRef<boolean>,
 *   failed:  import('vue').ComputedRef<boolean>,
 *   start:   Function,
 *   stop:    Function,
 *   poll:    Function,
 * }}
 */
export function usePipeline(runId) {
  // 当前状态：queued / running / done / failed
  const status = ref('')
  // 当前阶段 key（后端枚举值），用来高亮步骤格
  const stage = ref('')
  // 当前阶段的中文名，后端直接给，前端不维护映射表
  const stageLabel = ref('')
  // 进度百分比 0-100，进度条宽度绑这个
  const progress = ref(0)
  // 失败原因，failed 时显示在红色提示条里
  const error = ref('')
  // run 标题（弹窗头部显示"正在处理 xxx 文档"）
  const title = ref('')
  // 已完成的阶段快照：[{key,label,progress,note,at}]
  const stages = ref([])
  // 该管线的完整阶段定义（从 /stages 拿），用于渲染"未到达"的步骤格
  const stageDefs = ref([])

  // 定时器句柄：stop() 靠它清表，null 表示当前没有挂起的轮询
  let timer = null
  // 停止标志：stop 后即使还有回调在飞，也会在下一处检查点短路
  let stopped = false

  /** 轮询间隔：排队阶段 1.5s（等得急），执行阶段 1s。 */
  const interval = computed(() => (status.value === 'queued' ? 1500 : 1000))

  // done 覆盖"成功"与"失败"两种终态：模板据此隐藏进度条、显示结果区
  const done = computed(() => status.value === 'done' || status.value === 'failed')
  // failed 单独拆出来：只有失败才需要显示错误文案与重试按钮
  const failed = computed(() => status.value === 'failed')

  /** 拉一次阶段定义（按 kind 缓存到当前实例：同实例重复 start 不会重复打 /stages）。 */
  const defsCache = {}
  // 内部函数：start() 时异步触发，命中缓存就立即返回，不阻塞首帧进度
  async function loadStageDefs(kind) {
    // 缓存必须放在实例内：若放到模块级，第二个实例会复用第一个实例的 Promise，
    // 而 then 里写的是第一个实例的 stageDefs，导致第二个实例的步骤格永远是空的
    if (defsCache[kind]) return defsCache[kind]
    // 发起请求并链式处理；按 kind 存进缓存，同一实例切换抽取/问答管道时不会拿到上一种定义
    defsCache[kind] = fetch('/api/pipeline/stages')
      // 后端返回 {extract:[...], chat:[...]} 形状
      .then((r) => r.json())
      // 拿到响应对象后按 kind 取出对应阶段数组
      .then((d) => {
        // 按调用方要的 kind 取阶段定义；kind 不认识时兜底用 extract 的定义
        stageDefs.value = (d && (d[kind] || d.extract)) || []
        // 把结果返回给链式调用方，便于 start() 里感知加载完成
        return stageDefs.value
      // 关闭 then 回调
      })
      // 定义拉不到不阻塞轮询，只是"未到达"格没有文案
      .catch(() => {
        // 失败不落缓存：否则一次网络抖动会把步骤格永久钉成空，后续 start 再也不重试
        delete defsCache[kind]
        // 返回空数组，调用方无需再判 null
        return []
      })
    // 先把缓存的 Promise 交出去，同一实例的后续调用直接复用
    return defsCache[kind]
  }

  /** 手动拉一次进度（"立即刷新"按钮 / start() 内部首拉共用）。 */
  async function poll() {
    // 已停止或没有 runId 时空转：避免组件销毁后还发请求 / 没 run 就打 404
    if (stopped || !runId) return
    // 一次拉取的任何失败都只 warn，不能让异常冒到组件生命周期里
    try {
      // GET /api/pipeline/{runId}：runId 不存在时后端返 404
      const resp = await fetch(`/api/pipeline/${runId}`)
      // fetch 对 4xx/5xx 不会 reject，必须自己判 ok，否则会把错误体当进度解析
      if (!resp.ok) throw new Error('HTTP ' + resp.status)
      // 反序列化后端返回的进度快照
      const d = await resp.json()
      // 逐字段写入响应式 ref：模板/进度条绑定会自动更新
      // queued/running/done/failed
      status.value = d.status || ''
      // 当前阶段 key，用于高亮步骤格
      stage.value = d.stage || ''
      // 阶段中文名（后端给，前端不维护映射表）
      stageLabel.value = d.stageLabel || ''
      // 非 number 兜 0，防 NaN
      progress.value = typeof d.progress === 'number' ? d.progress : 0
      // failed 时的错误信息
      error.value = d.error || ''
      // run 标题（弹窗头部）
      title.value = d.title || ''
      // 阶段快照整体替换
      if (Array.isArray(d.stages)) stages.value = d.stages

      // 结束就停表，不要空转：done/failed 后再轮询是纯浪费请求
      if (d.status === 'done' || d.status === 'failed') {
        // 走到终态立刻清掉定时器，否则这条 run 会一直每 1s 打一次接口
        stop()
      }
    // 无论哪种错误都落到这里：poll 不向外抛，轮询循环才不会被一次抖动打断
    } catch (e) {
      // 网络抖动不该让 UI 崩；只 warn 不 throw，下一轮 setTimeout 会继续试
      console.warn('[usePipeline] 轮询失败', e)
    }
  }

  // 内部函数：每轮 poll 结束后由它续排下一轮，stop() 之后不再续
  function schedule() {
    // 已停止就不再排下一轮，否则会出现"幽灵轮询"
    if (stopped) return
    // setTimeout 自递归而非 setInterval：poll 是异步的，间隔从"上一次完成"起算更稳
    timer = setTimeout(async () => {
      // 等本次拉取完成再排下一轮，避免请求堆积
      await poll()
      // 递归排程；interval.value 响应式，queued/running 间隔自动切换
      schedule()
    // 定时器时长取自上面的 computed，status 变化后下一轮自动换档
    }, interval.value)
  }

  /** 开始轮询（可传 kind 以加载对应的阶段定义）。 */
  function start(kind = 'extract') {
    // 复位 stopped：允许同一个实例 stop 后重新 start
    stopped = false
    // 异步加载阶段定义，不 await —— 不阻塞首轮 poll
    loadStageDefs(kind)
    // 先立即 poll 拿一次数据再排程，避免用户白等一个 interval 才见首帧
    poll().then(schedule)
  }

  /** 停止轮询。组件卸载时会自动调。 */
  function stop() {
    // stopped 标志让 schedule/poll 的后续分支短路
    stopped = true
    // 清掉挂起的定时器；不清的话下个 tick 还会触发一次 poll
    if (timer) {
      // 取消还没到点的 setTimeout，否则回调仍会执行一次
      clearTimeout(timer)
      // 句柄置空，避免 stop 重复调用时对已失效的 id 再清一次
      timer = null
    }
  }

  // 组件卸载时自动停表；漏掉这行会定时器泄漏（组件没了请求还在发）
  onUnmounted(stop)

  // 把状态、派生值与动作一次性交出去，组件解构后即可绑定使用
  return {
    // 状态类：进度条/文案/错误提示直接绑这些
    status, stage, stageLabel, progress, error, title,
    // 阶段类：已完成快照 + 完整定义，用来画步骤格
    stages, stageDefs,
    // 派生布尔：模板用 v-if 控制展示分支
    done, failed,
    // 行为：start 开始、stop 停止、poll 立即刷新一次
    start, stop, poll,
  }
}

/**
 * useQueueStats —— 组合式函数：拉取管线队列概览（仅管线监控页用）。
 * 轮询 GET /api/pipeline/queue，3s 一次 setInterval；组件卸载自动停表。
 * 返回 { queueSizes, processingSizes, statusCounts, refresh, startPoll, stop }
 *   - refresh()      手动刷新一次
 *   - startPoll()    开始 3s 轮询（内部先立即刷一次再起定时器）
 *   - stop()         停止轮询
 */
export function useQueueStats() {
  // 各队列积压数，按 kind（如 extract）分键；默认给 extract:0 让面板首帧有形状
  const queueSizes = ref({ extract: 0 })
  // 各队列正在处理的数量，同样按 kind 分键
  const processingSizes = ref({ extract: 0 })
  // 各状态计数（排队/执行/完成/失败），面板顶部四个数字卡用
  const statusCounts = ref({ queued: 0, running: 0, done: 0, failed: 0 })
  // setInterval 句柄，stop() 靠它清表
  let timer = null

  // 内部函数：拉一次队列概览，三个 ref 分别对应面板的三块内容
  async function refresh() {
    // 监控面板是次要 UI：出错只 warn，不能把异常抛给调用方
    try {
      // GET /api/pipeline/queue：后端一次性给出所有管线的队列概览
      const resp = await fetch('/api/pipeline/queue')
      // 解析概览 JSON（后端少字段由下面的判空兜住）
      const d = await resp.json()
      // 逐字段判空再写 ref：后端少返一个字段不至于把面板刷成 undefined
      if (d.queueSizes) queueSizes.value = d.queueSizes
      // 正在处理数同样判空后再覆盖，避免一次异常响应把面板清空
      if (d.processingSizes) processingSizes.value = d.processingSizes
      // 状态计数同样判空后再覆盖
      if (d.statusCounts) statusCounts.value = d.statusCounts
    // 任何刷新异常都在这里吞掉，让下一次 setInterval 继续尝试
    } catch (e) {
      // 只 warn 不抛：监控面板是次要 UI，请求失败不该影响主流程
      console.warn('[useQueueStats] 刷新失败', e)
    }
  }

  // 开始 3s 轮询；内部先停掉上一轮，重复调用不会叠加定时器
  function startPoll() {
    // 先清掉上一轮的 interval：不清理的话重复 startPoll 会起多个 3s 轮询，
    // 组件卸载时 onUnmounted 只清得掉最后一个，前面几个变成清不掉的幽灵请求
    stop()
    // 先立即刷一次，让面板首屏就有数据，而不是等 3s
    refresh()
    // setInterval 固定间隔轮询；refresh 是同步发起的 async，连续失败也只 warn
    timer = setInterval(refresh, 3000)
  }

  // 停止轮询；onUnmounted 会兜底调，手动调用于"切走页面"时提前省流量
  function stop() {
    // 清 interval；不 stop 会定时器泄漏（onUnmounted 兜底，但手动调更明确）
    if (timer) { clearInterval(timer); timer = null }
  }

  // 组件卸载兜底停表：防止面板关了还在每 3s 打接口
  onUnmounted(stop)

  // 把状态与三个动作交给调用方，模板直接绑 queueSizes 等 ref
  return { queueSizes, processingSizes, statusCounts, refresh, startPoll, stop }
}
