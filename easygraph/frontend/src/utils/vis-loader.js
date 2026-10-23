/* ============================================================
 * utils/vis-loader.js —— vis-network 的共享加载器
 * ============================================================
 *
 * 一句话：把 vis-network（图可视化库）一次性加载好，GraphView 和
 *   QueryView 共用同一个实例，谁先用到就由谁触发加载。
 *
 * 历史说明：
 *   早期本项目的图谱渲染靠运行时往 <head> 注入
 *   `https://unpkg.com/vis-network/standalone/umd/vis-network.min.js`
 *   从 CDN 拉取，GraphView / QueryView 各自复制了一份相同的加载代码。
 *   这么做有三个真实问题：
 *     1) package.json 里没有这个依赖 —— `npm ci` 装出来的环境照样能跑，
 *        依赖关系是隐形的，换机器/离线环境/CI 就炸；
 *     2) 内网或离线部署时浏览器根本出不去，图谱直接白屏；
 *     3) 两份重复代码还互相不知道对方有没有加载过。
 *   现在 vis-network 已进 dependencies，由 Vite 打包进产物，
 *   加载变成"静态 import"，不再有网络依赖。
 *
 * 为什么保留异步接口而不是直接 export { DataSet, Network }？
 *   调用方全是 `const vis = await ensureVis()` 的写法，改成同步 export
 *   要动两个大文件的十几处调用点。保留 Promise 接口 = 调用方零改动，
 *   而底层已经是本地模块（这个 Promise 第一次 await 时就已 resolved）。
 *
 * ============================================================ */

// 从本地依赖里静态引入 vis-network 的两个核心成员：DataSet 管数据、Network 管画布渲染
import { DataSet, Network } from 'vis-network/standalone/esm/vis-network';

// 只解析一次的单例 Promise：后续调用直接拿到同一份 { DataSet, Network }
// 初始为 null 表示"还没加载过"，第一次调用 ensureVis 时才赋值
let _visPromise = null;

/**
 * 确保 vis-network 可用。
 *
 * @returns {Promise<{DataSet: typeof DataSet, Network: typeof Network}>}
 */
export function ensureVis() {
  // 只有第一次调用才需要创建 Promise，之后走缓存，避免重复构造
  if (!_visPromise) {
    // 静态 import 已经是同步可用的，包一层 Promise 只为兼容旧调用方
    // 包成已 resolved 的 Promise，调用方 await 时不会产生额外延迟
    _visPromise = Promise.resolve({ DataSet, Network });
  }
  // 返回同一个 Promise 实例，调用方 await 后拿到同一份模块对象
  return _visPromise;
}

/** 兼容旧命名（有的地方叫 ensureVisLoaded）。 */
// 直接把同名函数挂到旧名字上，老代码 import ensureVisLoaded 不用改
export const ensureVisLoaded = ensureVis;

// 再按命名导出透传一份，方便直接 import { DataSet } 的写法
export { DataSet, Network };
