// 声明本类所属的包路径（ingest 子包，负责上传进度的持久化与失败诊断）
package com.lightrag.easygraph.service.ingest;

/*
 * ============================================================================
 * UploadDiagnosticService —— 上传失败的可读诊断包（F7）
 * ============================================================================
 *
 * 一句话：把"LightRAG 拒绝了这次上传"翻译成一句用户看得懂、
 *        管理员改得动的结构化说明，并把它落进 service_log。
 *
 * 问题出在哪？
 *   LightRAG 的准入校验（admission gate）会用 HTTP 400 拒绝不合格的文件，
 *   真正的中文说明写在响应体的 detail 字段里：
 *       {"detail":"文件校验未通过：文件已加密，无法读取正文。（ENCRYPTED）"}
 *   而 WebClient 的 retrieve() 抛出的异常只有一句 "400 Bad Request from POST ..."，
 *   前端拿到这个字符串，用户只知道"失败了"，管理员不知道该改哪个文件、
 *   换哪个引擎。
 *
 * 本类做三件事：
 *   1) build(...)   —— 从异常里解析出 {reason, codes, message, hint}；
 *   2) record(...)  —— 把诊断包写进 service_log（运维日志中心可见）；
 *   3) friendly(...)—— 给出可直接展示给用户的中文一句话。
 *
 * 为什么诊断要落库而不是只回给前端？
 *   前端提示是"一次性"的：用户关掉弹窗就没了。而失败的诊断恰恰是
 *   事后复盘最需要的东西——管理员要能回答"上周那批 PDF 为什么全被拒了"。
 *   service_log 是项目里唯一的运行日志表（PROJECT_GUIDE §6.4）。
 *
 * ============================================================================
 */

// Jackson：把诊断包序列化成 JSON 存进 service_log.payload
import com.fasterxml.jackson.databind.ObjectMapper;
// ServiceLog：service_log 表的实体
import com.lightrag.easygraph.domain.ServiceLog;
// ServiceLogMapper：service_log 表的 DAO
import com.lightrag.easygraph.repository.mapper.ServiceLogMapper;
// LightRagUpstreamException：LightRAG 明确拒绝时抛出的结构化异常
import com.lightrag.easygraph.client.LightRagUpstreamException;
// Logger：日志门面
import org.slf4j.Logger;
// LoggerFactory：Logger 工厂
import org.slf4j.LoggerFactory;
// Service：Spring 服务层组件
import org.springframework.stereotype.Service;

// Instant：日志写入时刻
import java.time.Instant;
// ArrayList：原因码列表的实现
import java.util.ArrayList;
// LinkedHashMap：保持字段顺序
import java.util.LinkedHashMap;
// List：原因码列表
import java.util.List;
// Map：诊断包本体
import java.util.Map;

/**
 * 上传失败诊断服务：把上游的"技术拒绝"翻译成"可执行的中文说明"。
 */
@Service
// 标记为 Spring 服务，构造器注入 service_log 的 Mapper
public class UploadDiagnosticService {

    // 日志句柄：写库失败只留痕，不影响上传主流程
    private static final Logger log = LoggerFactory.getLogger(UploadDiagnosticService.class);

    // JSON 序列化器（线程安全，可复用）
    private static final ObjectMapper OM = new ObjectMapper();

    // service_log 的 DAO
    private final ServiceLogMapper serviceLogMapper;

    /**
     * 构造器：注入 service_log 的 Mapper。
     *
     * @param serviceLogMapper service_log 表 DAO
     */
    // 构造器注入
    public UploadDiagnosticService(ServiceLogMapper serviceLogMapper) {
        // 保存 Mapper 引用
        this.serviceLogMapper = serviceLogMapper;
    // 构造器结束
    }

    /**
     * build —— 从异常里解析出结构化诊断包。
     *
     * <p>只有"上游明确拒绝"（{@link LightRagUpstreamException}）才会产出诊断包：
     * 其它异常（磁盘满、数据库断）没有上游说辞，硬编一个诊断反而会误导。
     *
     * @param e 上传过程中抛出的异常
     * @return 诊断包 {@code {reason, codes, message, hint, statusCode}}；
     *         无法识别时返回 null（调用方按"没有诊断"处理）
     */
    // 方法：解析诊断包
    public Map<String, Object> build(Throwable e) {
        // 沿 cause 链找上游异常：包装层（CompletionException 等）可能把它埋了一层
        Throwable t = e;
        // 最多往下挖 6 层，防止异常链成环
        int guard = 0;
        // 逐层解包
        while (t != null && guard++ < 6) {
            // 找到上游拒绝异常就按它解析
            if (t instanceof LightRagUpstreamException) {
                // 转成诊断包
                return fromUpstream((LightRagUpstreamException) t);
            // if 结束
            }
            // 继续往下一层找
            t = t.getCause();
        // while 结束
        }
        // 没有上游拒绝异常：不是"文件不合格"，而是环境/网络问题
        if (e != null && isUpstreamUnreachable(e)) {
            // 产出"上游不可达"的诊断
            return unreachable(e);
        // if 结束
        }
        // 无法识别：返回 null，调用方不展示诊断（只展示原始错误）
        return null;
    // build 方法结束
    }

    /**
     * fromUpstream —— 把 LightRAG 的拒绝翻译成诊断包。
     *
     * <p>LightRAG 的准入拒绝 detail 形状固定：
     * {@code 文件校验未通过：<中文说明>（<原因码,原因码>）}。
     * 括号里的原因码是机器可读的（EMPTY_FILE / ENCRYPTED / ...），
     * 中间那段是给人看的，括号后面是"该怎么改"的线索。
     */
    // 私有方法：翻译上游拒绝
    private Map<String, Object> fromUpstream(LightRagUpstreamException ex) {
        // 诊断包容器（保持字段顺序，前端读起来稳定）
        Map<String, Object> d = new LinkedHashMap<>();
        // 上游状态码：前端可据此决定要不要提示"稍后重试"
        d.put("statusCode", ex.getStatusCode());
        // 原因码列表：从 detail 尾部括号里解析
        List<String> codes = parseCodes(ex.getDetail());
        // 原因码列表落进诊断包
        d.put("codes", codes);
        // 原因码列表的第一项作为主原因码（没有则用状态码兜底）
        d.put("reason", codes.isEmpty() ? reasonOfStatus(ex.getStatusCode()) : codes.get(0));
        // 中文说明：上游 detail 去掉原因码括号后的那段（没有就用通用文案）
        d.put("message", chineseMessage(ex, codes));
        // 修复建议：按原因码给一句"该做什么"
        d.put("hint", hintFor(codes, ex.getStatusCode()));
        // 返回诊断包
        return d;
    // fromUpstream 方法结束
    }

    /**
     * unreachable —— 上游不可达（连接失败 / 超时）时的诊断包。
     */
    // 私有方法：构造"上游不可达"诊断
    private Map<String, Object> unreachable(Throwable e) {
        // 诊断包容器
        Map<String, Object> d = new LinkedHashMap<>();
        // 状态码没有（压根没拿到 HTTP 响应）
        d.put("statusCode", null);
        // 原因码只有一个
        d.put("codes", List.of("UPSTREAM_UNREACHABLE"));
        // 主原因码
        d.put("reason", "UPSTREAM_UNREACHABLE");
        // 中文说明
        d.put("message", "LightRAG 服务暂时不可达（连接失败或请求超时），文件尚未提交到抽取队列。");
        // 修复建议
        d.put("hint", "请检查 LightRAG 容器是否在运行（docker ps / docker logs easygraph-lightrag），稍后重试。");
        // 把原始异常消息塞进 hint 后半段，便于运维定位
        d.put("detail", e == null ? null : e.getMessage());
        // 返回诊断包
        return d;
    // unreachable 方法结束
    }

    /**
     * parseCodes —— 从 detail 尾部括号里解析原因码。
     *
     * <p>LightRAG 的准入拒绝 detail 形如
     * {@code 文件校验未通过：文件已加密，无法读取正文。（ENCRYPTED）}，
     * 括号里是逗号分隔的原因码。解析不出来就返回空列表，
     * 调用方退回按 HTTP 状态码判断。
     */
    // 私有静态方法：解析原因码
    private static List<String> parseCodes(String detail) {
        // 结果列表
        List<String> out = new ArrayList<>();
        // 空 detail 没有可解析的东西
        if (detail == null || detail.isBlank()) return out;
        // 找最后一对圆括号（中文全角括号也要认）
        int open = Math.max(detail.lastIndexOf('('), detail.lastIndexOf('（'));
        int close = Math.max(detail.lastIndexOf(')'), detail.lastIndexOf('）'));
        // 括号不成对就不解析
        if (open < 0 || close <= open) return out;
        // 取括号里的内容
        String inner = detail.substring(open + 1, close).trim();
        // 空内容说明不是原因码括号
        if (inner.isEmpty()) return out;
        // 逗号分隔，逐个去空白；只保留"像原因码"的项（大写字母 / 下划线）
        for (String part : inner.split("[,，]")) {
            // 去空白
            String p = part.trim();
            // 空项跳过
            if (p.isEmpty()) continue;
            // 不是原因码形态（如 "Status: processed"）就跳过
            if (!p.matches("[A-Z][A-Z0-9_]*")) continue;
            // 收进结果
            out.add(p);
        // for 结束
        }
        // 返回解析到的原因码
        return out;
    // parseCodes 方法结束
    }

    /**
     * chineseMessage —— 组织给用户看的中文说明。
     *
     * <p>优先用上游 detail 里的中文说明（它已经说清了"哪里不合格"）；
     * 上游没给中文（英文错误）时才用我们自己的兜底文案。
     */
    // 私有方法：拼中文说明
    private static String chineseMessage(LightRagUpstreamException ex, List<String> codes) {
        // 上游 detail 去掉原因码括号后的正文
        String body = stripCodes(ex.getDetail());
        // 上游给了中文说明就直接用
        if (body != null && !body.isBlank() && containsChinese(body)) {
            // 去掉上游前缀"文件校验未通过："，壳自己加一句更友好的引导
            String cleaned = body.replaceFirst("^文件校验未通过[：:]\\s*", "");
            // 返回清理后的正文
            return cleaned;
        // if 结束
        }
        // 上游没给中文说明：按状态码兜底
        return defaultMessage(ex.getStatusCode(), codes);
    // chineseMessage 方法结束
    }

    /**
     * defaultMessage —— 按 HTTP 状态码给出的兜底中文说明。
     */
    // 私有静态方法：状态码兜底文案
    private static String defaultMessage(int status, List<String> codes) {
        // 409：同名/同内容重复
        if (status == 409) {
            return "该文件（或同名文件）已经存在于 LightRAG 中，重复上传会被拒绝。";
        // if 结束
        }
        // 413：文件超过上限
        if (status == 413) {
            return "文件超过 LightRAG 的单次上传大小上限。";
        // if 结束
        }
        // 422：分块配置非法
        if (status == 422) {
            return "分块配置不合法，LightRAG 拒绝了这次请求。";
        // if 结束
        }
        // 400：泛化的"文件不合格"
        if (status == 400) {
            return "文件未通过 LightRAG 的准入校验，未进入抽取队列。";
        // if 结束
        }
        // 500：上游内部错误
        if (status >= 500) {
            return "LightRAG 内部错误（HTTP " + status + "），文件未进入抽取队列。";
        // if 结束
        }
        // 其它状态码
        return "LightRAG 拒绝了这次上传（HTTP " + status + "），文件未进入抽取队列。";
    // defaultMessage 方法结束
    }

    /**
     * hintFor —— 按原因码给一句"接下来该做什么"。
     *
     * <p>这是诊断包最有价值的部分：用户看到"文件已加密"不知道怎么办，
     * 看到"请去掉密码后重新导出"才知道怎么办。
     */
    // 私有静态方法：按原因码给修复建议
    private static String hintFor(List<String> codes, int status) {
        // 逐个原因码看有没有认识的
        for (String c : codes) {
            // 空文件
            if ("EMPTY_FILE".equals(c)) {
                return "文件内容为空，请确认导出时没有丢失内容后重新上传。";
            // if 结束
            }
            // 加密文档
            if ("ENCRYPTED".equals(c)) {
                return "文件已加密，请去掉打开密码后重新导出为 PDF/Word 再上传。";
            // if 结束
            }
            // 损坏 / 无法解析
            if ("CORRUPT_UNREADABLE".equals(c)) {
                return "文件已损坏或无法解析，请用 Word/PDF 另存一份后重新上传。";
            // if 结束
            }
            // 格式不支持
            if ("UNSUPPORTED_FORMAT".equals(c) || "EXTENSION_MISMATCH".equals(c)) {
                return "文件后缀与实际格式不一致，请确认扩展名正确，或另存为 .docx / .pdf / .md。";
            // if 结束
            }
            // 文件过大
            if ("TOO_LARGE".equals(c)) {
                return "文件超过单次上传上限，请拆分或压缩后再上传。";
            // if 结束
            }
            // 扫描件 / 纯图片：需要 OCR 分支
            if ("SCAN_NO_TEXT_LAYER".equals(c) || "IMAGE_ONLY".equals(c)) {
                return "该文件没有可提取的文字层（扫描件或纯图片），需要走 OCR 解析引擎，请联系管理员确认解析路由配置。";
            // if 结束
            }
        // for 结束
        }
        // 没匹配到已知原因码：按状态码给通用建议
        if (status == 409) {
            return "请先在文档管理页删除同名文件的旧记录，再重新上传。";
        // if 结束
        }
        if (status == 413) {
            return "请把文件拆分成几份分别上传，或先做压缩。";
        // if 结束
        }
        if (status == 422) {
            return "请联系管理员检查 LightRAG 的分块参数配置（process_options）。";
        // if 结束
        }
        // 兜底建议
        return "请查看文档管理页的运行日志（service_log / upload_diagnostic）获取完整上下文。";
    // hintFor 方法结束
    }

    /**
     * reasonOfStatus —— 没有原因码时，用状态码兜一个主原因码。
     */
    // 私有静态方法：状态码 → 兜底原因码
    private static String reasonOfStatus(int status) {
        // 冲突
        if (status == 409) return "DUPLICATE_DOCUMENT";
        // 过大
        if (status == 413) return "TOO_LARGE";
        // 校验类
        if (status == 400 || status == 422) return "ADMISSION_REJECTED";
        // 上游错误
        if (status >= 500) return "UPSTREAM_ERROR";
        // 兜底
        return "UNKNOWN";
    // reasonOfStatus 方法结束
    }

    /**
     * record —— 把诊断包写进 service_log。
     *
     * <p>写库失败只留 warn：诊断写不进去不该让上传流程反过来失败。
     *
     * @param diag     诊断包（build 的返回值）
     * @param topicId  关联主题 id（可空）
     * @param docId    关联文档 id（可空）
     * @param filename 文件名（写进 message 便于辨认）
     */
    // 方法：诊断落库
    public void record(Map<String, Object> diag, String topicId, String docId, String filename) {
        // 没有诊断包就不用写
        if (diag == null || diag.isEmpty()) return;
        // try 包住整个写库过程
        try {
            // 新建 service_log 行
            ServiceLog sl = new ServiceLog();
            // 来源服务：壳自己（区别于 llm-service 推来的日志）
            sl.setService("easygraph-backend");
            // 模块名：抽取链路
            sl.setModule("ingest");
            // 事件名：日志中心按它筛"上传失败诊断"
            sl.setEvent("upload_diagnostic");
            // 级别：ERROR
            sl.setLevel("ERROR");
            // 正文：文件名 + 中文说明（一眼能认出是哪次上传）
            sl.setMessage("上传被 LightRAG 拒绝：" + (filename == null ? "" : filename)
                    + " — " + diag.get("message"));
            // 关联主题
            sl.setTopicId(topicId);
            // 关联文档
            sl.setDocId(docId);
            // payload：整个诊断包序列化进 JSON，运维可展开看全部字段
            sl.setPayload(OM.writeValueAsString(diag));
            // 写入时刻
            sl.setCreatedAt(Instant.now());
            // 落库
            serviceLogMapper.insert(sl);
        // catch 分支：写库失败只留痕
        } catch (Exception e) {
            // 诊断写不进去不该影响上传主流程
            log.warn("[UploadDiagnostic] 写 service_log 失败: {}", e.getMessage());
        // catch 结束
        }
    // record 方法结束
    }

    /**
     * recordFailure —— 把**抽取阶段**的结构化诊断写进 service_log。
     *
     * <p>与 {@link #record(Map, String, String, String)} 的区别：前者记的是
     * "上传被 LightRAG 拒绝"（准入校验没过，HTTP 400，文档根本没进队列）；
     * 本方法记的是"文档进了队列但抽取失败"（转换 / 保真 / 解析 / 抽取 / 合并）。
     *
     * <p>两者的字段形状不同——准入诊断是 {@code {reason, codes, message, hint,
     * statusCode}}，抽取诊断是 LightRAG 的 {@code {stage, stageLabel, reason,
     * message, hint, codes, details}}。本方法把抽取诊断归一化成日志中心能筛的
     * 形状（module=extract / event=parse_failed），并把完整诊断包塞进 payload。
     *
     * <p>为什么落库：前端提示是一次性的，关掉弹窗就没了；而失败的诊断恰恰是
     * 事后复盘最需要的东西——管理员要能回答"上周那批文档为什么全死在保真闸门"。
     *
     * @param diag     抽取诊断包（LightRAG 的 diagnostic 字段）；为空时不写
     * @param topicId  关联主题 id（可空）
     * @param docId    关联 LightRAG 文档 id（可空）
     * @param filename 文件名（写进 message 便于辨认）
     */
    // 方法：抽取失败诊断落库
    public void recordFailure(Map<String, Object> diag, String topicId, String docId, String filename) {
        // 没有诊断包就不用写
        if (diag == null || diag.isEmpty()) return;
        // try 包住整个写库过程
        try {
            // 新建 service_log 行
            ServiceLog sl = new ServiceLog();
            // 来源服务：壳自己（区别于 llm-service 推来的日志）
            sl.setService("easygraph-backend");
            // 模块名：抽取链路（与准入诊断的 ingest 区分开，日志中心可分别筛）
            sl.setModule("extract");
            // 事件名：日志中心按它筛"抽取失败诊断"
            sl.setEvent("parse_failed");
            // 级别：ERROR
            sl.setLevel("ERROR");
            // 正文：文件名 + 失败阶段 + 中文说明（一眼能认出是哪篇、卡在哪层）
            sl.setMessage("文档抽取失败：" + (filename == null ? "" : filename)
                    + " — [" + stageLabelOf(diag) + "] " + diag.get("message"));
            // 关联主题
            sl.setTopicId(topicId);
            // 关联文档
            sl.setDocId(docId);
            // payload：整个诊断包序列化进 JSON，运维可展开看全部字段
            sl.setPayload(OM.writeValueAsString(diag));
            // 写入时刻
            sl.setCreatedAt(Instant.now());
            // 落库
            serviceLogMapper.insert(sl);
        // catch 分支：写库失败只留痕
        } catch (Exception e) {
            // 诊断写不进去不该影响抽取主流程
            log.warn("[UploadDiagnostic] 写抽取失败 service_log 失败: {}", e.getMessage());
        // catch 结束
        }
    // recordFailure 方法结束
    }

    /**
     * stageLabelOf —— 取诊断包的阶段中文名。
     *
     * <p>上游给了 {@code stageLabel} 就用它（LightRAG 侧算好的中文名）；
     * 没有就退回 {@code stage} 本身，再没有就写"未知阶段"。
     */
    // 私有静态方法：阶段中文名
    private static String stageLabelOf(Map<String, Object> diag) {
        // 上游算好的中文标签
        Object label = diag.get("stageLabel");
        // 有就用
        if (label != null && !String.valueOf(label).isBlank()) return String.valueOf(label);
        // 退回机器可读的阶段名
        Object stage = diag.get("stage");
        // 有就用
        if (stage != null && !String.valueOf(stage).isBlank()) return String.valueOf(stage);
        // 都没有
        return "未知阶段";
    // stageLabelOf 方法结束
    }

    /**
     * friendly —— 给出可直接展示给用户的一句话（用于 pipeline 的失败提示）。
     *
     * @param diag 诊断包
     * @return 中文一句话；诊断包为空时返回 null
     */
    // 方法：拼一句话提示
    public static String friendly(Map<String, Object> diag) {
        // 没有诊断包
        if (diag == null) return null;
        // 取中文说明与修复建议
        Object msg = diag.get("message");
        Object hint = diag.get("hint");
        // 说明为空时用兜底
        String m = msg == null ? "文件未通过校验" : String.valueOf(msg);
        // 建议为空时不拼后半句
        if (hint == null || String.valueOf(hint).isBlank()) return m;
        // 说明 + 建议
        return m + " " + hint;
    // friendly 方法结束
    }

    /**
     * stripCodes —— 去掉 detail 尾部的"（原因码）"，留下纯正文。
     */
    // 私有静态方法：剥离原因码括号
    private static String stripCodes(String detail) {
        // 空 detail
        if (detail == null || detail.isBlank()) return null;
        // 找最后一对括号
        int open = Math.max(detail.lastIndexOf('('), detail.lastIndexOf('（'));
        int close = Math.max(detail.lastIndexOf(')'), detail.lastIndexOf('）'));
        // 没有成对的括号就原样返回
        if (open < 0 || close <= open) return detail;
        // 返回括号之前的部分
        return detail.substring(0, open).trim();
    // stripCodes 方法结束
    }

    /**
     * containsChinese —— 判断文本里有没有中文（判断上游是否给了人话）。
     */
    // 私有静态方法：是否含中文
    private static boolean containsChinese(String s) {
        // 逐字符扫，命中 CJK 区间就返回 true
        for (int i = 0; i < s.length(); i++) {
            // 中文常用字区间
            if (s.charAt(i) >= 0x4E00 && s.charAt(i) <= 0x9FFF) return true;
        // for 结束
        }
        // 没有中文字符
        return false;
    // containsChinese 方法结束
    }

    /**
     * isUpstreamUnreachable —— 判断异常是不是"连不上 LightRAG"。
     */
    // 私有静态方法：是否为连接类故障
    private static boolean isUpstreamUnreachable(Throwable e) {
        // 沿 cause 链找连接/超时类异常
        Throwable t = e;
        // 层数上限
        int guard = 0;
        // 逐层解包
        while (t != null && guard++ < 6) {
            // 类名带 Timeout / Connect / UnknownHost 的都是连不上
            String cn = t.getClass().getSimpleName();
            if (cn.contains("TimeoutException") || cn.contains("ConnectException")
                    || cn.contains("UnknownHostException") || cn.contains("WebClientRequestException")) {
                return true;
            // if 结束
            }
            // 继续往下一层
            t = t.getCause();
        // while 结束
        }
        // 没找到
        return false;
    // isUpstreamUnreachable 方法结束
    }
}
// 类结束
