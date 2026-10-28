#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
批量导入「学科知识图谱」演示数据 —— 完整走前端那条管道。

流程（与前端文档管理页「＋新增文档」完全一致）：
    1) POST /api/topics                     建主题（sub_topic_strategy=user_defined）
    2) POST /api/topics/{id}/sub_topics     建子主题（一文档一子主题）
    3) POST /api/docs/upload               multipart 上传：file / topicId / subTopicId
                                            后端落 S3 → 写 topic_file → 激活本主题抽取提示词
                                            → 投递 RabbitMQ → worker 调 LightRAG 抽取
                                            → 抽取完成给 Neo4j 节点打 topic_/sub_ label
    4) GET  /api/pipeline/{runId}           轮询直到 done / failed

关键设计：
    - 幂等：主题标题已存在就复用（不重复建），子主题同名就复用。
    - 抽取是**串行**的（RabbitMQ prefetch=1 + 单 worker），所以 48 份文档要排队跑，
      脚本上传完统一轮询等待，不阻塞上传阶段。
    - LightRAG 侧 workspace = topicId，各主题的 doc_status 天然隔离，
      同名文件（如 electromagnetism.md 出现在两个学科）不会互相冲突。

用法：
    python import_subjects.py                # 跑全部学科
    python import_subjects.py high-school-physics   # 只跑某几个（逗号分隔）
"""
from __future__ import annotations

import os
import sys
import time
from pathlib import Path

import requests

# ============================================================================
# 常量
# ============================================================================

# 后端基地址（走 nginx，与浏览器同源）
BASE = os.environ.get("EASYGRAPH_API", "http://localhost:12800")

# 演示文档根目录：easygraph/data/demo
DEMO_ROOT = Path(__file__).resolve().parent.parent / "data" / "demo"

# 单次 HTTP 超时（秒）：上传要传文件、创建主题要等 LLM，都给足
HTTP_TIMEOUT = 180

# 等待全部抽取完成的总超时（分钟）：56 份文档串行抽取，按每份 40 秒估算约 40 分钟
WAIT_TIMEOUT_MIN = int(os.environ.get("EASYGRAPH_WAIT_MIN", "120"))

# 失败重抽取的最大轮数：上游模型服务偶发 SSL EOF / 连接重置，重跑通常就好了
RETRY_ROUNDS = int(os.environ.get("EASYGRAPH_RETRY_ROUNDS", "3"))


# ============================================================================
# 学科定义：标题 → 描述 → （文档文件名 → 子主题名）
# 子主题名与文档一一对应，一篇文档归一个子主题（产品要求：文档必须有子主题）
# ============================================================================

SUBJECTS = [
    {
        "key": "high-school-physics",
        "title": "高中物理",
        "description": (
            "高中物理知识图谱专题，覆盖运动学、牛顿运动定律、功与能量、电磁学、"
            "分子动理论与热学、光学与原子物理、物理实验以及物理思想与物理学史。"
        ),
        "subs": {
            "kinematics.md": ("运动学", "质点与直线运动、匀变速运动规律与运动图像"),
            "newton-laws.md": ("牛顿运动定律", "牛顿三大定律、受力分析与常见连接体问题"),
            "work-and-energy.md": ("功与能量", "动能定理、机械能守恒与动量守恒"),
            "electromagnetism.md": ("电磁学", "静电场、恒定电流与电磁感应"),
            "molecular-theory.md": ("分子动理论与热学", "分子动理论、气体实验定律与热力学"),
            "optics-and-atomic.md": ("光学与原子物理", "几何光学、物理光学与原子核物理"),
            "experiments.md": ("物理实验", "高中物理典型实验的设计与数据处理"),
            "history-and-method.md": ("物理思想与物理学史", "物理学史与科学思维方法"),
        },
    },
    {
        "key": "high-school-chemistry",
        "title": "高中化学",
        "description": (
            "高中化学知识图谱专题，覆盖物质结构与元素周期律、化学反应与能量、"
            "化学反应速率与化学平衡、水溶液中的离子反应、氧化还原反应、"
            "元素及其化合物、有机化学基础以及化学实验与计算。"
        ),
        "subs": {
            "structure-and-periodic.md": ("物质结构与元素周期律", "原子结构、周期表与周期律"),
            "reactions-and-energy.md": ("化学反应与能量", "焓变、盖斯定律与燃烧热"),
            "rate-and-equilibrium.md": ("化学反应速率与平衡", "反应速率影响因素与化学平衡"),
            "aqueous-ions.md": ("水溶液中的离子反应", "电解质、电离、水解与离子共存"),
            "redox.md": ("氧化还原反应", "氧化数、电子转移与氧化剂还原剂"),
            "elements-compounds.md": ("元素及其化合物", "常见无机物的性质与转化"),
            "organic-chemistry.md": ("有机化学基础", "烃、烃的衍生物与三大有机物"),
            "experiments-and-calc.md": ("化学实验与计算", "实验操作与物质的量计算"),
        },
    },
    {
        "key": "high-school-biology",
        "title": "高中生物",
        "description": (
            "高中生物知识图谱专题，覆盖细胞与分子基础、代谢与能量、遗传与分子遗传学、"
            "生命活动的调节、生态与环境、生命起源与演化、生物技术与应用以及生物实验方法。"
        ),
        "subs": {
            "cell-and-molecules.md": ("细胞与分子基础", "细胞学说、细胞器与生物大分子"),
            "metabolism.md": ("代谢与能量", "酶、ATP、光合作用与细胞呼吸"),
            "genetics.md": ("遗传与分子遗传学", "基因、中心法则与遗传规律"),
            "regulation.md": ("生命活动的调节", "神经、体液、免疫调节与植物激素"),
            "ecology.md": ("生态与环境", "种群、群落、生态系统与物质循环"),
            "evolution.md": ("生命起源与演化", "生命起源、自然选择与基因频率"),
            "biotechnology.md": ("生物技术与应用", "基因工程、细胞工程与发酵工程"),
            "experiments.md": ("生物实验方法", "显微观察、染色方法与实验设计"),
        },
    },
    {
        "key": "high-school-mathematics",
        "title": "高中数学",
        "description": (
            "高中数学知识图谱专题，覆盖函数与导数、数列与极限、三角函数与解三角形、"
            "立体几何与解析几何、概率与统计、不等式与不等式证明、复数与向量"
            "以及数学思想方法与数学史。"
        ),
        "subs": {
            "functions-and-derivatives.md": ("函数与导数", "函数性质、单调性与导数应用"),
            "sequences-and-limits.md": ("数列与极限", "等差等比数列与极限计算"),
            "trigonometry.md": ("三角函数与解三角形", "三角函数性质、恒等变换与解三角形"),
            "analytic-geometry.md": ("立体几何与解析几何", "空间向量与圆锥曲线"),
            "probability-and-statistics.md": ("概率与统计", "计数原理、概率计算与统计推断"),
            "inequalities.md": ("不等式与不等式证明", "基本不等式与常用证明方法"),
            "complex-and-vectors.md": ("复数与向量", "复数运算、复平面与空间向量"),
            "methods-and-history.md": ("数学思想方法与史", "数形结合、分类讨论与数学家"),
        },
    },
    {
        "key": "university-chemistry",
        "title": "大学化学",
        "description": (
            "大学化学知识图谱专题，覆盖原子结构与元素周期系、化学键与分子结构、"
            "化学热力学、化学平衡与酸碱平衡、化学动力学、无机化学、有机化学"
            "以及分析化学与实验技术。"
        ),
        "subs": {
            "atomic-structure.md": ("原子结构与元素周期系", "量子数、原子轨道与元素周期律"),
            "bonding-and-structure.md": ("化学键与分子结构", "分子轨道理论、分子几何与晶体结构"),
            "chemical-thermodynamics.md": ("化学热力学", "状态函数、熵与吉布斯自由能"),
            "equilibrium-and-acidbase.md": ("化学平衡与酸碱平衡", "平衡常数、缓冲溶液与酸碱理论"),
            "chemical-kinetics.md": ("化学动力学", "速率方程、活化能与催化机理"),
            "inorganic-chemistry.md": ("无机化学", "元素化学性质与配合物"),
            "organic-chemistry.md": ("有机化学", "结构机理、官能团转化与立体化学"),
            "analytical-chemistry.md": ("分析化学与实验技术", "误差处理、滴定与仪器分析"),
        },
    },
    {
        "key": "university-mathematics",
        "title": "大学数学",
        "description": (
            "大学数学知识图谱专题，覆盖数学分析、微积分与级数、常微分方程、线性代数、"
            "概率论与数理统计、复变函数、泛函分析以及抽象代数与几何。"
        ),
        "subs": {
            "mathematical-analysis.md": ("数学分析", "实数完备性、极限理论与一致收敛"),
            "calculus-and-series.md": ("微积分与级数", "多元微积分、泰勒展开与级数"),
            "differential-equations.md": ("常微分方程", "一阶与高阶方程、稳定性与变换法"),
            "linear-algebra.md": ("线性代数", "向量空间、特征值与内积空间"),
            "probability-theory.md": ("概率论与数理统计", "概率空间、大数定律与统计推断"),
            "complex-analysis.md": ("复变函数", "解析函数、柯西积分定理与留数"),
            "functional-analysis.md": ("泛函分析", "巴拿赫空间、希尔伯特空间与谱理论"),
            "abstract-algebra-and-geometry.md": ("抽象代数与几何", "群环域、代数扩张与非欧几何"),
        },
    },
]


# ============================================================================
# HTTP 小工具
# ============================================================================

def log(msg: str) -> None:
    """带时间戳的进度输出（避免刷屏，只在关键节点打）。"""
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def post_json(path: str, payload: dict) -> dict:
    """POST JSON，失败时抛异常（带后端返回的错误文案）。"""
    r = requests.post(f"{BASE}{path}", json=payload, timeout=HTTP_TIMEOUT)
    body = r.json() if r.content else {}
    if r.status_code >= 400 or not body.get("ok"):
        raise RuntimeError(f"POST {path} -> {r.status_code} {body.get('error', body)}")
    return body


def get_json(path: str) -> dict:
    """GET JSON，失败时抛异常。"""
    r = requests.get(f"{BASE}{path}", timeout=HTTP_TIMEOUT)
    body = r.json() if r.content else {}
    if r.status_code >= 400:
        raise RuntimeError(f"GET {path} -> {r.status_code} {body}")
    return body


# ============================================================================
# 步骤 1：建主题（幂等）
# ============================================================================

def ensure_topic(title: str, description: str) -> str:
    """建主题；已存在同名主题就复用它的 id。返回 topicId。"""
    existing = get_json("/api/topics").get("topics", [])
    for t in existing:
        if t.get("title") == title:
            log(f"    主题已存在，复用: {title} ({t['id']})")
            return t["id"]

    body = post_json("/api/topics", {
        "title": title,
        "description": description,
        # user_defined：子主题由本脚本显式建，避免 LLM 拆分结果不可控
        "sub_topic_strategy": "user_defined",
    })
    topic_id = body["topic"]["id"]
    log(f"    主题已创建: {title} ({topic_id})")
    return topic_id


# ============================================================================
# 步骤 2：建子主题（幂等）
# ============================================================================

def ensure_sub_topics(topic_id: str, subs: dict) -> dict:
    """建子主题，返回 {文件名: subTopicId} 映射。已有同名子主题直接复用。"""
    existing = get_json(f"/api/topics/{topic_id}/sub_topics").get("sub_topics", [])
    by_name = {s.get("name"): s.get("id") for s in existing}

    mapping = {}
    for filename, (name, desc) in subs.items():
        if name in by_name and by_name[name]:
            mapping[filename] = by_name[name]
            continue
        body = post_json(f"/api/topics/{topic_id}/sub_topics",
                          {"name": name, "description": desc})
        mapping[filename] = body["sub_topic"]["id"]
        log(f"      + 子主题 {name} ({body['sub_topic']['id']})")
    return mapping


# ============================================================================
# 步骤 3：上传文档（走前端同款 multipart 端点）
# ============================================================================

def upload_doc(topic_id: str, sub_id: str, path: Path) -> str:
    """上传一份文档，返回管线 runId。"""
    with path.open("rb") as f:
        r = requests.post(
            f"{BASE}/api/docs/upload",
            files={"file": (path.name, f.read(), "text/markdown")},
            data={"topicId": topic_id, "subTopicId": sub_id},
            timeout=HTTP_TIMEOUT,
        )
    body = r.json() if r.content else {}
    if r.status_code >= 400 or not body.get("ok"):
        raise RuntimeError(f"上传 {path.name} 失败: {r.status_code} {body.get('error', body)}")
    return body["runId"]


# ============================================================================
# 步骤 4：轮询等待抽取完成
# ============================================================================

def wait_runs(run_ids: list, timeout_min: int) -> tuple:
    """轮询所有 runId 直到全部进入 done / failed。返回 (成功数, 失败 runId 列表)。"""
    deadline = time.time() + timeout_min * 60
    finished = {}
    total = len(run_ids)
    last_report = 0.0

    while len(finished) < total:
        if time.time() > deadline:
            pending = total - len(finished)
            log(f"    WARN 超时：{pending} 份文档在 {timeout_min} 分钟内未完成")
            break
        for rid in run_ids:
            if rid in finished:
                continue
            try:
                j = get_json(f"/api/pipeline/{rid}")
            except Exception:
                continue  # 下一轮重试
            st = j.get("status")
            if st in ("done", "failed"):
                finished[rid] = st
        now = time.time()
        if now - last_report > 20:
            done_n = sum(1 for v in finished.values() if v == "done")
            fail_n = sum(1 for v in finished.values() if v == "failed")
            log(f"    抽取进度: 完成 {done_n} / 失败 {fail_n} / 共 {total}")
            last_report = now
        if len(finished) < total:
            time.sleep(5)

    ok = sum(1 for v in finished.values() if v == "done")
    failed = [rid for rid, st in finished.items() if st == "failed"]
    return ok, failed


# ============================================================================
# 步骤 5：失败文档自动重抽取
# ============================================================================
# 为什么需要：上游模型服务（SiliconFlow）偶发 SSL EOF / 连接重置，
#   LightRAG 内部对 5xx 与连接错误有 tenacity 重试（3 次），但仍会有
#   整个 chunk 抽取失败的文档。文档管理页的「重抽取」端点正是为这种场景准备的，
#   这里复用同一条链路把失败的补回来，而不是重新走一遍上传（会重复建 topic_file 行）。

def reextract_failed(topic_id: str, doc_ids: list) -> list:
    """对失败的文档触发重抽取，返回新的 runId 列表。"""
    new_runs = []
    for did in doc_ids:
        try:
            body = post_json(f"/api/docs/{did}/reextract", {})
            new_runs.append(body["runId"])
        except Exception as e:
            log(f"    !! 重抽取入队失败 doc={did}: {e}")
    return new_runs


def find_failed_docs(topic_id: str) -> list:
    """列出该主题下抽取失败（实体/关系数为 0 或状态非 extracted）的文档 id。"""
    body = get_json(f"/api/files/{topic_id}")
    bad = []
    for f in body.get("files", []):
        # 抽取成功但图里没数据也算失败（上游报错时台账会回填 0）
        if f.get("status") != "extracted" or not f.get("entityCount"):
            bad.append(f["id"])
    return bad


# ============================================================================
# 主流程
# ============================================================================

def run_subject(subject: dict) -> dict:
    """跑一个学科：建主题 → 建子主题 → 上传 → 等待。返回统计。"""
    key = subject["key"]
    doc_dir = DEMO_ROOT / key
    if not doc_dir.is_dir():
        log(f"  !! 文档目录不存在，跳过: {doc_dir}")
        return {"ok": 0, "failed": []}

    log(f"== [{key}] {subject['title']} ==")
    topic_id = ensure_topic(subject["title"], subject["description"])

    # 校验文档是否齐全
    missing = [f for f in subject["subs"] if not (doc_dir / f).is_file()]
    if missing:
        log(f"    缺少文档: {missing}")

    sub_map = ensure_sub_topics(topic_id, subject["subs"])

    run_ids = []
    for filename, (name, _desc) in subject["subs"].items():
        path = doc_dir / filename
        if not path.is_file():
            continue
        try:
            rid = upload_doc(topic_id, sub_map[filename], path)
            run_ids.append(rid)
            log(f"    已入队 {filename} -> {name} (runId={rid})")
        except Exception as e:
            log(f"    !! 上传失败 {filename}: {e}")

    log(f"    共 {len(run_ids)} 份文档已入队，等待抽取...")
    ok, failed = wait_runs(run_ids, WAIT_TIMEOUT_MIN)
    log(f"    [{key}] 首轮抽取完成：成功 {ok} / 失败 {len(failed)}")

    # ===== 失败重抽取：上游模型服务偶发抖动，重跑一次通常就好了 =====
    for attempt in range(1, RETRY_ROUNDS + 1):
        # 失败列表来自管线；另查一遍台账，把"状态非 extracted / 实体数为 0"的也算进来
        bad_docs = find_failed_docs(topic_id)
        if not bad_docs:
            break
        log(f"    第 {attempt} 轮补抽：{len(bad_docs)} 份文档失败，触发重抽取")
        new_runs = reextract_failed(topic_id, bad_docs)
        if not new_runs:
            break
        ok2, failed2 = wait_runs(new_runs, WAIT_TIMEOUT_MIN)
        log(f"    第 {attempt} 轮补抽完成：成功 {ok2} / 失败 {len(failed2)}")
        if not failed2:
            break

    # 终态统计以台账为准（管线状态与实际图数据可能不一致）
    bad_docs = find_failed_docs(topic_id)
    log(f"    [{key}] 抽取完成：成功 {len(run_ids) - len(bad_docs)} / 失败 {len(bad_docs)}")
    return {"ok": len(run_ids) - len(bad_docs), "failed": bad_docs,
            "topic_id": topic_id, "total": len(run_ids)}


def main() -> int:
    # 参数：可选，指定要跑的学科 key（逗号分隔）；不给就全跑
    wanted = set()
    if len(sys.argv) > 1:
        wanted = {s.strip() for s in sys.argv[1].split(",") if s.strip()}

    targets = [s for s in SUBJECTS if not wanted or s["key"] in wanted]
    if not targets:
        log(f"没有匹配的学科，可选: {[s['key'] for s in SUBJECTS]}")
        return 1

    log(f"后端: {BASE}")
    log(f"文档根: {DEMO_ROOT}")
    log(f"待导入学科: {[s['title'] for s in targets]}")

    summary = []
    for subject in targets:
        try:
            summary.append((subject["title"], run_subject(subject)))
        except Exception as e:
            log(f"  !! 学科 {subject['title']} 整体失败: {e}")
            summary.append((subject["title"], {"ok": 0, "failed": [], "total": 0}))

    log("")
    log("==================== 汇总 ====================")
    total_ok = 0
    for title, r in summary:
        total_ok += r.get("ok", 0)
        log(f"  {title:<12} 成功 {r.get('ok', 0)} / {r.get('total', 0)}")
    log(f"  合计成功: {total_ok}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
