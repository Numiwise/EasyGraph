// 包声明：本类属于 com.lightrag.easygraph.client 包——客户端层，专职对接外部数据源（Neo4j）
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * Neo4jClient —— EasyGraph 与 Neo4j 5.x 的 Bolt 协议客户端
 * ============================================================================
 *
 * 一句话：本类用 Neo4j Java Driver 5.x 直连图谱，Bolt 协议 binary-over-TCP，
 *           不走 HTTP/REST。
 *
 * 谁调它？
 *   - GraphController.listWorkspaces()   → listWorkspaceLabels()
 *   - GraphController.entities()         → sampleEntities()
 *   - GraphController.debug-entities()  → countByLabel() / driverSession()
 *
 * 它依赖谁？
 *   - org.neo4j.driver.Driver（构造时 new，用 application.yml 的 URI/user/password）
 *
 * 关键概念（给初学者看）
 *
 * (1) Bolt vs HTTP
 *     Neo4j 默认端口 7687（Bolt），7686（HTTP）。改成 7689（避开宿主机默认的 7687）。
 *     Bolt 走 binary 协议，比 HTTP REST 快。Driver 自动维护连接池。
 *
 * (2) AuthTokens.basic(...)
 *     Neo4j 5.x 推荐用法。旧式 driver(uri, user, pwd) 已废弃。
 *
 * (3) Session
 *     Session = 一次"会话"，用来跑 query。try-with-resources 自动 close。
 *     Session.run(cypher, params) → Result；Result 单行 .single() / 多行 .hasNext() 迭代。
 *
 * (4) label 参数化
 *     Cypher 不支持参数化 label —— MATCH (n:$label) 是错的。
 *     必须拼字符串：Cypher 见到 `g01_xxx` 就当 label 处理。
 *     本类只对"我们自己生成的 g0X_xxx"label 做拼接（无注入风险）。
 *
 * (5) Result.list(Function) 的坑
 *     Neo4j 5.x driver 偶尔返空 list。改用 while(hasNext()) 自己迭代更稳。
 *
 * (6) Map<String,Object> 装行
 *     Neo4j Result 一行 = 多个字段（key → value）。我们用 Map<String,Object> 装
 *     然后 put 到外面 List<Map> 返给前端。
 *
 * ============================================================================
 */

// AuthTokens —— Neo4j 鉴权 token 工厂
//   AuthTokens.basic(user, pass)  生成 basic 认证 token
import org.neo4j.driver.AuthTokens;
// Driver —— Neo4j Bolt 协议驱动实例（线程安全，可复用）
import org.neo4j.driver.Driver;
// GraphDatabase —— Neo4j 驱动入口（GraphDatabase.driver(uri, auth) 拿到 Driver）
import org.neo4j.driver.GraphDatabase;
// Session —— Neo4j 会话（短生命周期；每次查都要开用完关）
import org.neo4j.driver.Session;
// Value —— Spring 注解，从 application.yml 里读 ${neo4j.uri} 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component（通用组件）
import org.springframework.stereotype.Component;

// PostConstruct —— 标记初始化方法（容器实例化本类后立刻调用）
import jakarta.annotation.PostConstruct;
// PreDestroy —— 标记销毁方法（容器关闭本类前调用，关闭 Driver 连接）
import jakarta.annotation.PreDestroy;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// ArrayList —— 动态数组（sampleGraph 用）
import java.util.ArrayList;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;
// LinkedHashSet / Set —— 去重且保留插入顺序（entityTagsByDocId 用）
import java.util.LinkedHashSet;
// Set —— 不含重复元素的集合接口：add() 返回 false 即"已存在"，天然用来做去重
import java.util.Set;
// SLF4J Logger（让 sampleGraph 出错能写日志）
import org.slf4j.Logger;
// LoggerFactory —— 日志工厂：按类名生成 Logger 实例（SLF4J 是门面，底层实现可换成 logback 等）
import org.slf4j.LoggerFactory;

/**
 * Neo4j Bolt 客户端。
 *
 * 公开方法：
 *   ping()                          探活（RETURN 1）
 *   countByLabel(label)            某 label 节点数
 *   listWorkspaceLabels()           列"g0X_..."形态的 label + 节点数
 *   sampleEntities(label, limit)    采样前 N 个实体
 *   driverSession()                给 controller 自己开 session 用（debug）
 */
// @Component：把本类注册成 Spring 单例组件，别的类（GraphController 等）注入后即可复用同一个连接池
@Component
// 类定义：Neo4jClient 是访问 Neo4j 的统一门面，内部只持有一个 Driver，所有查询都从 Driver 派生 Session
public class Neo4jClient {

    // 类级日志器：static final 保证全类共用一个实例，按类名建 logger 便于在日志里定位来源
    private static final Logger log = LoggerFactory.getLogger(Neo4jClient.class);

    /** bolt://user:pass@host:port，从 application.yml 的 lightrag.neo4j.uri 读 */
    // 默认 127.0.0.1:7689 适配本机 gradle bootRun 直跑；docker-compose 部署时会被环境变量覆盖为 easygraph-neo4j:7687
    @Value("${lightrag.neo4j.uri:bolt://127.0.0.1:7689}")
    // Neo4j 连接地址字段：Spring 通过反射把配置值写进来，供 init() 建 Driver 用
    private String uri;
    // @Value 注入 Neo4j 登录用户名（冒号后是配置缺失时的默认值兜底）
    @Value("${lightrag.neo4j.user:neo4j}")
    // 用户名字段：与 uri / password 组成 Bolt 连接的鉴权三元组
    private String user;
    // EasyGraph 的 Neo4j 密码（与 docker-compose.yml 的 NEO4J_AUTH 一致）
    @Value("${lightrag.neo4j.password:LightRAG2026neo4j}")
    // 密码字段：init() 里 AuthTokens.basic(user, password) 鉴权时使用
    private String password;

    /** Driver 是长生命周期对象，整个应用一个实例。Spring 关闭时 @PreDestroy 调 close()。 */
    private Driver driver;

    /** Spring 启动完调一次：建立 Driver 实例。 */
    // @PostConstruct：容器完成字段注入后立即回调本方法，此时 uri/user/password 一定已有值
    @PostConstruct
    // 初始化方法：整个应用生命周期只跑一次，把"配置"变成"可用的 Bolt 连接池"
    public void init() {
        // AuthTokens.basic(user, pwd) —— 5.x 推荐用法（替代 driver(uri,user,pwd)）
        // GraphDatabase.driver 是驱动的入口工厂：内部按 URI 建连接池，返回的 Driver 线程安全、可全局复用
        this.driver = GraphDatabase.driver(uri, AuthTokens.basic(user, password));
    // init 结束：Driver 已就绪，后续所有查询都由它派生 Session
    }

    /** Spring 关闭时调：Driver.close() 释放连接池。 */
    // @PreDestroy：容器销毁 Bean 之前回调，用来做优雅关闭
    @PreDestroy
    // 销毁方法：关闭 Driver 会断开池里所有连接，避免 JVM 退出时被残留连接拖住
    public void close() {
        // 先判空再关：Driver 还没初始化（init 没跑到）就 close 会抛 NPE
        // 只有成功建过 Driver 才需要释放，null 时直接跳过
        if (driver != null) driver.close();
    // close 结束：连接池资源已交还操作系统
    }

    /** 给 controller / debug 端点用：直接拿 Driver 自己开 session。 */
    public Session driverSession() {
        // 调用方必须 try-with-resources，否则连接泄漏
        // driver.session() 从连接池借一条连接并包成 Session，close 后连接归还池子而不是断开
        return driver.session();
    // 方法结束：Session 的生命周期交给调用方管理
    }

    /**
     * 暴露 Neo4j 连接 URI（供 controller / debug 端点展示用）。
     */
    public String uri() {
        // 直接返回 Spring 注入的连接串给调用方展示（如 debug 页显示 bolt://host:port）
        return uri;
    // 方法结束：只是读字段，不产生任何网络往返
    }

    /**
     * 连通性测试：跑 "RETURN 1"，拿到 1 就表示通。
     */
    public boolean ping() {
        // try-with-resources：出了 try 块 session 自动 close
        // Session 是短生命周期对象，借连接执行一次 Cypher 就归还，这是驱动推荐用法
        try (Session s = driver.session()) {
            // run() 返 Result；.single() 拿第一行；.get("n") 拿 name=n 字段；.asLong() 转 long
            // "RETURN 1 AS n" 不碰任何 label/数据，是最轻量的探活语句（只验证 Bolt 链路和认证）
            Long n = s.run("RETURN 1 AS n").single().get("n").asLong();
            // 查回来的值确实是 1 才算连通：健康检查据此判断图谱数据库是否在线
            return n != null && n == 1;
        // try 块结束：Session 已自动关闭并向连接池归还连接
        } catch (Exception e) {
            // 失败返 false（不抛异常）—— caller 拿到 false 可以正常降级
            // 健康检查接口靠这个布尔值决定返回 UP 还是 DOWN，不应该因异常冒泡变成 500
            return false;
        // catch 块结束：所有网络/认证异常都在这里被吞成 false
        }
    // ping 结束
    }

    /**
     * 某 label 的节点数。失败返 -1（不是 0：让 caller 区分"空"和"出错"）。
     */
    public long countByLabel(String label) {
        // 开一个短会话执行计数查询，try-with-resources 保证异常时也会关闭
        try (Session s = driver.session()) {
            // MATCH (n:`label`) —— label 不参数化，必须拼
            // count(n) 返 long
            // 反引号包裹 label：Cypher 里 label 名含下划线/数字时用反引号最稳妥，避免被当关键字
            return s.run("MATCH (n:`" + label + "`) RETURN count(n) AS c")
                    // 续行：单行结果取 c 字段并转 long，count() 在 Neo4j 里返回整数
                    .single().get("c").asLong();
        // try 块结束：本次查询连接归还池子
        } catch (Exception e) {
            // 失败返 -1 而不是 0：让调用方（图谱页统计）能区分"没有节点"和"Neo4j 挂了"
            return -1;
        // catch 块结束
        }
    // countByLabel 结束
    }

    /**
     * 列 Neo4j 上"g0X_..."形态的所有 label + 节点数。
     *
     * 拆成两步：
     *   1) 拿所有 label（用 db.labels()）
     *   2) 对每个 label 单独 count
     * 原因：同一个 Session 内不能并行跑两个 query，必须分两步走。
     */
    public List<Map> listWorkspaceLabels() {
        // 结果数组
        // 用 ArrayList 收集"label + 节点数"的行，最终按 label 升序返回给前端
        List<Map> result = new java.util.ArrayList<>();
        // 开一个 Session 覆盖"列 label"和"逐个计数"两步，省去反复建会话的开销
        try (Session s = driver.session()) {
            // ===== 第 1 步：拿所有 label =====
            // db.labels() 是 Neo4j 自带的过程（procedure），返回所有 label
            // =~ 'g[0-9][0-9]_.+' 是 regex：g 后跟 2 个数字再 _ 再任意字符
            // 只收"g01_xxx"这类我们克隆子图时生成的 label，LightRAG 原有的 base 等 label 被正则排除
            List<String> labels = new java.util.ArrayList<>();
            // run() 执行 CALL ... YIELD ... WHERE ... RETURN：先列出全部 label，再在服务端用正则过滤并排序
            var labRes = s.run(
                // CALL db.labels()：调用内建过程，YIELD label 把结果列命名为 label 供后面引用
                "CALL db.labels() YIELD label " +
                // WHERE label =~ '...'：正则过滤，只留 g + 两位数字 + 下划线开头的子图 label
                "WHERE label =~ 'g[0-9][0-9]_.+' " +
                // RETURN ... ORDER BY：把名字按字典序返回，前端下拉框顺序才稳定
                "RETURN label ORDER BY label"
            // 语句拼接结束，交给驱动一次性发送
            );
            // 不用 .list() 改用 while(hasNext) 拿
            // hasNext() 是游标式消费：驱动按批拉取结果，比一次性物化整张表更省内存
            while (labRes.hasNext()) {
                // 逐行取出 label 名（如 g01_people_literature）收进列表
                labels.add(labRes.next().get("label").asString());
            // while 结束：所有匹配的 label 已进入 labels
            }

            // ===== 第 2 步：对每个 label count =====
            // 逐个 label 发计数查询：Cypher 的 label 不能参数化，只能拼进语句
            for (String lab : labels) {
                // 数该 label 下的节点数：图谱页工作区列表用它显示"这个子图有多少实体"
                // 反引号包住 label，避免名字里的数字/下划线被 Cypher 解析成别的记号
                long cnt = s.run("MATCH (n:`" + lab + "`) RETURN count(n) AS c")
                        // 续行：count 结果只有一行，直接 single() 取值
                        .single().get("c").asLong();
                // LinkedHashMap 保留插入顺序（HashMap 不保证）
                Map<String, Object> row = new LinkedHashMap<>();
                // 放进 label 名：前端工作区下拉框显示用
                row.put("label", lab);
                // 放进节点数：前端显示该子图规模
                row.put("count", cnt);
                // 收进结果列表，一个 label 一行
                result.add(row);
            // for 结束：每个 label 都产出一行统计
            }
        // try 块结束：Session 自动关闭
        } catch (Exception e) {
            // 出错返空 list（不抛）
            // 打堆栈是为了在本地开发时能看到是认证失败还是连接超时
            e.printStackTrace();
            // 返回空列表：图谱页工作区下拉为空而不是整页报错
            return List.of();
        // catch 块结束
        }
        // 把"label + 数量"列表返回给 GraphController 渲染工作区选择器
        return result;
    // listWorkspaceLabels 结束
    }

    /**
     * 采样某 workspace label 的前 N 个实体。
     *
     * @param label Neo4j label（= sub_topic.neo4jLabel）
     * @param limit 最多取多少个
     * @return [{name, type}, ...]（name = n.entity_id，type = n.entity_type）
     */
    public List<Map> sampleEntities(String label, int limit) {
        // 结果列表：图谱页"实体列表"面板的数据就放这里
        // ArrayList 有序，保证前端渲染顺序与 Cypher 返回顺序一致
        List<Map> result = new java.util.ArrayList<>();
        // 借一条连接执行"取前 N 个实体"的查询
        try (Session s = driver.session()) {
            // 显式类型参数避免 Map.<> 推断歧义
            // $limit 是参数占位符，下面 Map.of("limit", limit) 填进去
            // 改造：补 desc（Neo4j 实体的 description 字段）
            // 这样 DemoQueryService 的 ctx 拼接才有内容给 LLM
            // run(cypher, params)：Cypher 用 $名 占位，参数由驱动做类型安全的绑定，天然防注入
            var res = s.run(
                // MATCH (n:`label`)：按 label 定位这批实体节点（label 只能字符串拼接）
                "MATCH (n:`" + label + "`) " +
                // RETURN ... AS name：把 entity_id 起别名为 name，Java 端按别名取值
                "RETURN n.entity_id AS name, " +
                // coalesce(字段, 默认值)：属性为空时给默认值，避免 asString() 拿到 null 抛错
                "coalesce(n.entity_type,'其他') AS type, " +
                // 描述同样用 coalesce 兜空串，前端直接展示不会出现 "null" 字样
                "coalesce(n.description,'') AS desc " +
                // LIMIT $limit：限制返回行数，防止大图一次性把全部实体拉进内存
                "LIMIT $limit",
                // 参数 Map：key 必须与 Cypher 里的 $limit 同名，值由驱动编码后发送
                java.util.Map.<String, Object>of("limit", limit)
            // run 调用结束
            );
            // 同样用 while(hasNext) 拿
            // 游标式读取：每 next() 一次才把下一行反序列化成 Record
            while (res.hasNext()) {
                // 游标推进一行：拿到一条实体记录
                var rec = res.next();
                // 用 LinkedHashMap 装这条实体，保证前端拿到的字段顺序稳定
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名（entity_id）：前端实体列表的显示文本
                m.put("name", rec.get("name").asString());
                // 实体类型：前端按类型分组/着色用
                m.put("type", rec.get("type").asString());
                // 实体描述：LLM 抽取时生成的说明文本，列表悬停/详情展示用
                m.put("desc", rec.get("desc").asString());
                // 收进结果列表
                result.add(m);
            // while 结束：所有采样实体已装进 result
            }
        // try 块结束：Session 归还连接
        } catch (Exception e) {
            // 查询失败（最常见是 Neo4j 连不上）打堆栈便于定位
            e.printStackTrace();
            // 返回空列表：实体列表显示为空而不是 500
            return List.of();
        // catch 块结束
        }
        // 把实体列表交给调用方（GraphController → 前端实体面板）
        return result;
    // sampleEntities 结束
    }

    /**
     * 关键字搜索某 workspace 里的实体（兼容用）。
     *
     * 用 entity_id CONTAINS 做简单模糊匹配（抽取的实体都把 entity_id
     * 设成原文里的关键短语 / 人名 / 地点等）。
     *
     * 为什么不直接用 Neo4j 全文索引？
     *   - 抽取时没建全文索引
     *   - CONTAINS 已经够 demo 用
     *
     * @param label   workspace label
     * @param keyword 关键词（用户问题里的关键短语）
     * @param limit   最多返多少
     * @return [{name, type, desc}, ...]
     */
    public List<Map> searchEntities(String label, String keyword, int limit) {
        // 结果列表：兼容检索接口的返回容器
        List<Map> result = new java.util.ArrayList<>();
        // 关键词为空直接返回空列表：不带 where 值去查库既浪费连接，又可能全量捞回
        if (keyword == null || keyword.isBlank()) return result;
        // 打开 Session 执行 CONTAINS 模糊匹配
        try (Session s = driver.session()) {
            // toLower() 让"杨贵妃"也能匹配到"杨贵妃"（数据是中文，entity_id 一般就是原文）
            // 简单的 "包含" 匹配；Neo4j 5.x 支持 STARTS WITH / ENDS WITH / CONTAINS
            // 两个 $kw 都来自参数绑定：WHERE 里不做字符串拼接，避免把用户输入当 Cypher 语法执行
            var res = s.run(
                // MATCH (n:`label`)：先按 label 把搜索范围限定在当前子图
                "MATCH (n:`" + label + "`) " +
                // WHERE ... OR ...：实体名命中 或 描述命中 任一即算命中，扩大召回面
                "WHERE n.entity_id CONTAINS $kw OR coalesce(n.description,'') CONTAINS $kw " +
                // RETURN 把命中实体的三个展示字段挑出来
                "RETURN n.entity_id AS name, " +
                // 类型为空时统一显示"其他"，前端分组逻辑不会遇到 null
                "coalesce(n.entity_type,'其他') AS type, " +
                // 描述为空时给空串，前端摘要区直接渲染
                "coalesce(n.description,'') AS desc " +
                // 限制返回条数，搜索结果不需要全量
                "LIMIT $limit",
                // 参数 Map：kw 与 limit 两个占位符的值
                java.util.Map.<String, Object>of("kw", keyword, "limit", limit)
            // run 调用结束
            );
            // 逐行迭代命中结果（不用 .list()，Neo4j 5.x 偶尔返空 list，自己迭代更稳）
            while (res.hasNext()) {
                // 游标推进一行：拿到一条命中实体
                var rec = res.next();
                // LinkedHashMap 装行，字段顺序稳定前端好处理
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名：前端搜索结果的标题
                m.put("name", rec.get("name").asString());
                // 实体类型：前端搜索结果分组用
                m.put("type", rec.get("type").asString());
                // 实体描述：前端搜索结果摘要
                m.put("desc", rec.get("desc").asString());
                // 收进结果列表
                result.add(m);
            // while 结束：命中结果全部收集完毕
            }
        // try 块结束：Session 自动关闭
        } catch (Exception e) {
            // 查询失败（Neo4j 连不上等）打堆栈定位，不往上抛
            // 这里不 return，让方法末尾统一返回已收集到的部分结果
            e.printStackTrace();
        // catch 块结束：异常被降级为"空结果"
        }
        // 把命中列表交回调用方：Neo4j 挂时前端拿到空列表而不是报错
        return result;
    // searchEntities 结束
    }

    /**
     * 采样某 workspace 的图谱（节点 + 边）—— 给前端 SVG 渲染用。
     *
     * 算法：
     *   1) 拉 limit 个节点（MATCH (n:label) RETURN n LIMIT limit）
     *   2) 拉这些节点之间的所有边
     *   3) 拼 {nodes, edges}
     *
     * @param label Neo4j workspace label
     * @param limit 节点数上限
     * @return {nodes: [{id,type}], edges: [{source,rel,target}]}
     */
    public Map<String, Object> sampleGraph(String label, int limit) {
        // 最终返回给前端的地图结构，固定两把钥匙：nodes（节点数组）和 edges（边数组）
        Map<String, Object> result = new LinkedHashMap<>();
        // 节点数组：哪怕 label 传空也返回空壳，保证前端永远拿到稳定结构（画空图而非报错）
        List<Map> nodes = new ArrayList<>();
        // 边数组：结构同节点，后面组装
        List<Map> edges = new ArrayList<>();
        // 参数兜底：label 为空说明调用方没选到有效子图，直接返回空图；
        // 这样前端拿到的是"空图"而不是 500 报错，页面不会崩
        if (label == null || label.isEmpty()) {
            // 空节点数组塞进返回结构，保证结构完整
            result.put("nodes", nodes);
            // 空边数组塞进返回结构
            result.put("edges", edges);
            // 提前返回空图，不去查库
            return result;
        // if 块结束：无效 label 的快速失败路径
        }
        // 打开 Session，一次会话内先查节点再查边
        try (Session s = driver.session()) {
            // 1) 节点：Cypher 不支持参数化 label，只能把 label 直接拼进字符串
            //    （label 是我们自己生成的 g0X_xxx，无注入风险）；$limit 是参数占位符
            // 只查 id 和 type 两个字段：前端画点只需要这两样，减少传输量
            var nRes = s.run(
                // MATCH (n:`label`)：锁定本子图的全部节点
                "MATCH (n:`" + label + "`) " +
                // RETURN n.entity_id AS id：实体 id 当 SVG 里的节点主键
                "RETURN n.entity_id AS id, " +
                // 类型字段兜底"其他"，前端着色表里一定有对应颜色
                "coalesce(n.entity_type,'其他') AS type " +
                // LIMIT：节点太多会让前端力导向布局卡死，这里做保护
                "LIMIT $limit",
                // 参数绑定：limit 值
                java.util.Map.<String, Object>of("limit", limit)
            // run 结束
            );
            // 逐行迭代节点结果（不用 .list()，Neo4j 5.x 偶尔返空 list，自己迭代更稳）
            while (nRes.hasNext()) {
                // 游标推进一行：拿到一个节点记录
                var rec = nRes.next();
                // LinkedHashMap 装节点，字段顺序稳定
                Map<String, Object> n = new LinkedHashMap<>();
                // 节点 id（entity_id）：前端 SVG 画圆点的唯一标识
                n.put("id", rec.get("id").asString());
                // 节点类型：前端按类型着色用
                n.put("type", rec.get("type").asString());
                // 收进节点数组
                nodes.add(n);
            // while 结束：节点采样完成
            }
            // 2) 边：在这些节点之间
            // 没有节点就没必要再发一次查询，直接跳过边查询
            if (!nodes.isEmpty()) {
                // 查该 label 内部所有关系：图谱页连线数据就靠这条 Cypher；Neo4j 连不上时走 catch 返回空图
                // 模式 (a)-[r]->(b)：只取有向关系，a/b 都限定同一 label 表示子图内部边
                var eRes = s.run(
                    // MATCH 模式：起点、关系、终点，Cypher 用它做图遍历
                    "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                    // WHERE IS NOT NULL：过滤掉没有 entity_id 的脏节点，避免前端画不出端点
                    "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                    // type(r) 取关系类型名；两端 entity_id 作为连线的 source/target
                    "RETURN a.entity_id AS source, type(r) AS rel, b.entity_id AS target " +
                    // 边的数量通常比节点多，所以调用方给的 limit 要放大
                    "LIMIT $limit",
                    // 参数绑定：边上限按节点上限的 4 倍估算
                    java.util.Map.<String, Object>of("limit", limit * 4)
                // run 结束
                );
                // 逐行迭代边结果：不用 .list()，因为 Neo4j 5.x driver 的 .list() 偶尔返回空 list，自己迭代更稳
                while (eRes.hasNext()) {
                    // 游标推进一行：拿到一条关系记录
                    var rec = eRes.next();
                    // LinkedHashMap 装边，字段顺序稳定
                    Map<String, Object> e = new LinkedHashMap<>();
                    // 源实体 entity_id：前端画连线时的起点
                    e.put("source", rec.get("source").asString());
                    // type(r)：关系类型名（如 DIRECTED），是 Neo4j 关系自带的类型标签
                    e.put("rel", rec.get("rel").asString());
                    // 目标实体 entity_id：前端画连线时的终点
                    e.put("target", rec.get("target").asString());
                    // 收进边数组
                    edges.add(e);
                // while 结束：边采样完成
                }
            // if 结束：有节点才查边
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 任何异常都只记一条 warn：图谱页退化为"只有已采到的部分数据"
            log.warn("[Neo4jClient] sampleGraph 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 节点数组挂进返回结构：图谱页 SVG 渲染的数据源
        result.put("nodes", nodes);
        // 边数组挂进返回结构
        result.put("edges", edges);
        // 交给 GraphController 返回给前端画图
        return result;
    // sampleGraph 结束
    }

    /**
     * sampleGraphPruned —— 剪枝后的克隆视图（仅用于前端展示，不参与问答）。
     *
     * 为什么要剪枝？
     *   LightRAG 抽取出的"全图"里有大量游离的小度节点（只连 1 条边、甚至孤立），
     *   直接画出来又乱又糊。为了"节目效果"（用户明确要求前端好看），
     *   展示层把度数 < minDegree 的节点及其边删掉，只留骨干结构。
     *
     * 关键：这是"视图剪枝"，不是改数据。
     *   - 真实图（LightRAG 的 Neo4j 全图）不动，AI 问答仍查全图。
     *   - 这里只是给前端返回一个"删过游离节点"的子图快照。
     *
     * 剪枝算法（k-core 思想的简化版，迭代删度 < minDegree 的节点）：
     *   1) 拉当前 label 的所有节点 + 边（带上 limit 保护）
     *   2) 统计每个节点的度（入+出）
     *   3) 迭代：只要还有度 < minDegree 的节点，就把它和它的边删掉
     *   4) 直到没有可删节点为止（或达到最大迭代轮数，防死循环）
     *
     * @param label      Neo4j label（子图 / 主题的克隆标签）
     * @param limit      节点数上限（保护，防止全图过大）
     * @param minDegree  剪枝阈值：度数 < minDegree 的节点被删（通常传 2）
     * @return {nodes:[{id,type}], edges:[{source,rel,target}], prunedCount, originalCount}
     */
    public Map<String, Object> sampleGraphPruned(String label, int limit, int minDegree) {
        // 返回结构：nodes/edges 给前端画图，prunedCount/originalCount 显示剪枝前后规模
        Map<String, Object> result = new LinkedHashMap<>();
        // 节点数组：剪枝后幸存的节点
        List<Map> nodes = new ArrayList<>();
        // 边数组：剪枝后幸存的边
        List<Map> edges = new ArrayList<>();
        // label 为空（没选到有效子图）：直接返回空壳结构，前端画空图而不是 500
        if (label == null || label.isEmpty()) {
            // 空节点挂进结构
            result.put("nodes", nodes);
            // 空边挂进结构
            result.put("edges", edges);
            // 剪掉 0 个，前端不显示"已精简"
            result.put("prunedCount", 0);
            // 原始 0 个
            result.put("originalCount", 0);
            // 提前返回空图
            return result;
        // if 块结束：无效 label 直接短路
        }
        // 打开 Session：节点、来源信息、边、剪枝都在这一个会话里完成
        try (Session s = driver.session()) {
            // 1) 拉节点（带 type / source_id / file_path，供前端"点节点 → 拉原文"用）
            // 这里一次就把展示所需字段查全，后面第二遍查询只是为了按 id 建立索引
            var nRes = s.run(
                // MATCH 按 label 定位节点；WHERE 过滤掉没有 entity_id 的脏数据
                "MATCH (n:`" + label + "`) " +
                // IS NOT NULL：entity_id 是前端节点主键，缺了就没法画
                "WHERE n.entity_id IS NOT NULL " +
                // 别名 id/type/src/fp/desc 与 Java 端取值 key 一一对应
                "RETURN n.entity_id AS id, coalesce(n.entity_type,'其他') AS type, " +
                // source_id 指向产生该实体的 chunk，file_path 是原文文件名，都兜空串
                "       coalesce(n.source_id,'') AS src, coalesce(n.file_path,'') AS fp, " +
                // description 是 LLM 抽取时写的实体说明
                "       coalesce(n.description,'') AS desc " +
                // LIMIT 防止整图节点一次性灌进内存
                "LIMIT $limit",
                // 参数绑定：节点上限
                java.util.Map.<String, Object>of("limit", limit)
            // run 结束
            );
            // 用 Map 保存 id -> type，同时保住插入顺序（LinkedHashMap）
            Map<String, String> nodeType = new LinkedHashMap<>();
            // 逐行迭代节点：先建 id->type 映射，剪枝就删这个映射里的 key
            while (nRes.hasNext()) {
                // 游标推进一行：拿到一个节点
                var rec = nRes.next();
                // 记录 entity_id -> entity_type，后面统计度数、剪枝都以这份 key 为准
                nodeType.put(rec.get("id").asString(), rec.get("type").asString());
            // while 结束：id->type 映射建好，它同时充当"当前存活节点集合"
            }
            // 同时记一份 id -> (src, fp, desc) 供后面组装节点时回填到 raw
            Map<String, java.util.Map<String, String>> nodeExtra = new LinkedHashMap<>();
            // 先把所有 id 各建一个空 map，下面重查回填（保持与 nodeType 相同的 key 集合）
            // keySet() 返回的是视图，复制进新 List 后再遍历，避免后续 remove 触发并发修改异常
            java.util.List<String> keptIds = new java.util.ArrayList<>(nodeType.keySet());
            // 遍历每个 id 预建空壳：key 集合必须和 nodeType 一致，组装节点时才能一一对应
            for (String id : keptIds) {
                // LinkedHashMap 装该节点的额外字段
                java.util.Map<String, String> e = new LinkedHashMap<>();
                // 我们重跑一遍节点查询拿到完整字段（避免给所有节点都建一份大对象）：
                // 用 dict 形式直接存放供后面聚合
                // 实际我们在下面组装节点时，会按需去查；这里先聚合一份备用。
                // 空壳先占位，第二遍查询按 id 回填 src/fp/desc 三个字段
                nodeExtra.put(id, e);
            // for 结束：每个节点都有了对应的额外字段容器
            }
            // 重新跑一次，把 src/fp/desc 抓全
            // 之所以查两遍：第一遍只取 id/type 做剪枝索引，第二遍按同样顺序取长文本，避免一次性持有太多字符串
            var nRes3 = s.run(
                // 同一个 label + 同样的过滤条件，保证两次扫描的数据集一致
                "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL " +
                // 这次只取来源信息三件套
                "RETURN n.entity_id AS id, coalesce(n.source_id,'') AS src, " +
                // file_path / description 同样 coalesce 兜底，防止 asString() 遇到 null
                "       coalesce(n.file_path,'') AS fp, coalesce(n.description,'') AS desc " +
                // 上限与第一遍完全一致，两遍结果的 id 集合才对得上
                "LIMIT $limit",
                // 参数绑定：节点上限
                java.util.Map.<String, Object>of("limit", limit)
            // run 结束
            );
            // 逐行迭代第二次查询：把来源信息回填到刚才预建的空壳里
            while (nRes3.hasNext()) {
                // 游标推进一行：拿到一条带 src/fp/desc 的记录
                var rec = nRes3.next();
                // 用 id 找到刚才预建的空 map
                String id = rec.get("id").asString();
                // 空壳存在才回填（防止 LIMIT 边界导致两次查询结果不完全一致）
                java.util.Map<String, String> e = nodeExtra.get(id);
                // 只有第一遍见过该 id 才回填，否则丢弃，避免 map 里出现剪枝集合之外的节点
                if (e != null) {
                    // 回填来源 chunk id（点节点看所属块用）
                    e.put("src", rec.get("src").asString());
                    // 回填来源文件路径（点节点看原文用）
                    e.put("fp", rec.get("fp").asString());
                    // 回填实体描述（悬停/详情展示用）
                    e.put("desc", rec.get("desc").asString());
                // if 结束：该条记录的来源信息已回填
                }
            // while 结束：所有节点的 src/fp/desc 都已就位
            }
            // 2) 拉边（只保留两端都在节点集里的）
            //    用户要求"图谱连线显示关系描述而不是 DIRECTED"：
            //    这里把关系的 description（自然语言描述）和 keywords（关键词）一起查出来。
            var eRes = s.run(
                // MATCH 模式匹配同 label 内部的有向关系
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                // 两端都要有 entity_id，否则连线的端点在前端找不到
                "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                // 关系类型 + 自然语言描述 + 关键词一起返回，供前端显示可读的关系名
                "RETURN a.entity_id AS source, type(r) AS rel, " +
                // coalesce 保证 relDesc/relKw 至少是空串，不会把 null 传给前端
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw, " +
                // 终点 id
                "       b.entity_id AS target, " +
                // 起点节点的来源信息：点连线时用来定位原文
                "       coalesce(a.source_id,'') AS srcSrcId, coalesce(a.file_path,'') AS srcFp, " +
                // 终点节点的来源信息：同样用于定位原文
                "       coalesce(b.source_id,'') AS tgtSrcId, coalesce(b.file_path,'') AS tgtFp " +
                // 边上限：由调用方传的节点上限放大 6 倍
                "LIMIT $limit",
                // 参数绑定：边数上限
                java.util.Map.<String, Object>of("limit", limit * 6)
            // run 结束
            );
            // 边用轻量结构存（source/rel/relDesc/relKw/target + 两端节点的 source_id/file_path）
            // 这里故意用 String[] 而不是 Map：剪枝阶段会频繁遍历，省掉 Map 的哈希开销
            List<String[]> edgeList = new ArrayList<>();
            // 逐行迭代边结果
            while (eRes.hasNext()) {
                // 游标推进一行：拿到一条关系记录
                var rec = eRes.next();
                // 源实体 id：边的起点
                String src = rec.get("source").asString();
                // 目标实体 id：边的终点
                String tgt = rec.get("target").asString();
                // 只保留两端都在已采样节点集里的边（否则前端画不出这条边）
                // Neo4j 里同 label 的边可能连到本次 LIMIT 之外的节点，必须在这一层再做一次过滤
                if (nodeType.containsKey(src) && nodeType.containsKey(tgt)) {
                    // 按固定下标收进边数组：0=源 1=关系类型 2=描述 3=关键词 4=目标 5-8=两端来源信息
                    edgeList.add(new String[]{
                            // 下标 0：源实体 id
                            src, rec.get("rel").asString(),
                            // 下标 2、3：自然语言关系描述与关键词
                            rec.get("relDesc").asString(), rec.get("relKw").asString(),
                            // 下标 4：目标实体 id（剪枝时按这个下标取终点）
                            tgt,
                            // 下标 5、6：起点的 source_id / file_path
                            rec.get("srcSrcId").asString(), rec.get("srcFp").asString(),
                            // 下标 7、8：终点的 source_id / file_path
                            rec.get("tgtSrcId").asString(), rec.get("tgtFp").asString()});
                // if 结束：这条边两端都在节点集内，已收录
                }
            // while 结束：边集合采样完成
            }
            // 记住剪枝前的节点总数：前端显示"已精简 N 个节点"要靠它算差值
            int originalCount = nodeType.size();

            // 3) 迭代剪枝：删掉度 < minDegree 的节点（k-core 简化版）
            //    maxRounds 防死循环（最多迭代节点数轮）
            int maxRounds = nodeType.size() + 1;
            // 迭代轮数计数器
            int rounds = 0;
            // "这轮有没有删过东西"的标志：一轮没删说明收敛，可以停
            boolean removedAny = true;
            // 一轮一轮删，直到没有低度节点或达到轮数上限
            while (removedAny && rounds < maxRounds) {
                // 先假设这轮删不了东西：循环里真删了再翻成 true
                removedAny = false;
                // 轮数 +1
                rounds++;
                // 统计当前每个节点的度（入 + 出）
                Map<String, Integer> degree = new LinkedHashMap<>();
                // 先把每个节点的度清零，下面按边累加
                for (String id : nodeType.keySet()) degree.put(id, 0);
                // 扫每条边，给两端节点的度各 +1
                for (String[] e : edgeList) {
                    // 出度：source 端（e[0]）加 1
                    degree.merge(e[0], 1, Integer::sum);
                    // 入度：target 端（下标 4）加 1；入+出合计就是节点总度数
                    degree.merge(e[4], 1, Integer::sum);
                // for 结束：所有边的两端度数已累加完毕
                }
                // 找出这一轮要删的低度节点
                List<String> toRemove = new ArrayList<>();
                // 度数小于阈值的节点都进待删名单
                for (Map.Entry<String, Integer> en : degree.entrySet()) {
                    // 度 < minDegree 说明该节点太"边缘"，保留只会让图更乱
                    if (en.getValue() < minDegree) toRemove.add(en.getKey());
                // for 结束：本轮待删名单确定
                }
                // 名单非空才执行删除，并让外层 while 再跑一轮（删掉节点后邻居度数会变）
                if (!toRemove.isEmpty()) {
                    // 标记这轮删过，外层循环继续
                    removedAny = true;
                    // 从节点集里删
                    for (String id : toRemove) nodeType.remove(id);
                    // 从边集里删（任一端被删，整条边删）
                    // removeIf 内部用 contains 判断，同时检查 source(0) 和 target(4)
                    edgeList.removeIf(e -> toRemove.contains(e[0]) || toRemove.contains(e[4]));
                // if 结束：本轮剪枝执行完毕
                }
            // while 结束：图已收敛（没有低度节点）或达到轮数上限
            }

            // 4) 组装最终结果
            //   节点里带 src/source_id + fp/file_path + desc/description（前端"点节点看原文"用）
            //           遍历剪枝后仍存活的节点
            for (Map.Entry<String, String> en : nodeType.entrySet()) {
                // LinkedHashMap 装节点，字段顺序稳定
                Map<String, Object> n = new LinkedHashMap<>();
                // 节点 id：前端 SVG 圆点标识
                n.put("id", en.getKey());
                // 节点类型：前端着色用
                n.put("type", en.getValue());
                // 取回预存的该节点来源信息
                java.util.Map<String, String> extra = nodeExtra.get(en.getKey());
                // 有预存记录就按前端约定的字段名回填
                if (extra != null) {
                    // 字段命名与前端 ChunkPanel.vue 的 props 保持一致（src / fp / descr）
                    n.put("src", extra.getOrDefault("src", ""));
                    // fp = 原文文件路径，点击节点时用它去对象存储取原文
                    n.put("fp",  extra.getOrDefault("fp", ""));
                    // descr = 实体描述，鼠标悬停时展示
                    n.put("descr", extra.getOrDefault("desc", ""));
                // 没有预存记录（被剪枝或越界）时走兜底分支
                } else {
                    // 没预存到就填空串兜底，前端字段解析不会挂
                    n.put("src", "");
                    // 文件路径兜底空串
                    n.put("fp", "");
                    // 描述兜底空串
                    n.put("descr", "");
                // else 结束：兜底字段已补齐
                }
                // 收进幸存节点数组
                nodes.add(n);
            // for 结束：所有幸存节点都转成了前端结构
            }
            // 遍历幸存边：转成前端要的字段结构
            for (String[] e : edgeList) {
                // LinkedHashMap 装边，字段顺序稳定
                Map<String, Object> m = new LinkedHashMap<>();
                // 边的起点 id
                m.put("source", e[0]);
                // 自然语言关系描述（用户要求"显示关系描述而不是 DIRECTED"）
                m.put("relDesc", e[2]);
                // 关系关键词（如"喜爱""赐予"），作为关系名的退化展示
                m.put("relKw", e[3]);
                // 边的终点 id（下标 4）
                m.put("target", e[4]);
                // 两端节点的 source_id / file_path（前端"点连线→显示原文"用）
                // 用 e.length 判断下标是否存在，兼容不同长度版本的边数组
                m.put("srcSrcId", e.length > 5 ? e[5] : "");
                // 起点文件路径，同样做越界保护
                m.put("srcFp",    e.length > 6 ? e[6] : "");
                // 终点 source_id，越界保护
                m.put("tgtSrcId", e.length > 7 ? e[7] : "");
                // 终点文件路径，越界保护
                m.put("tgtFp",    e.length > 8 ? e[8] : "");
                // 收进幸存边数组
                edges.add(m);
            // for 结束：所有幸存边都转成了前端结构
            }
            // prunedCount = 剪掉多少节点；originalCount = 剪枝前节点总数（前端显示"已精简 N 个节点"）
            // 两个值相减即可得到被剪掉的规模，前端用它渲染提示条
            result.put("prunedCount", originalCount - nodeType.size());
            // 原始总数单独返回，方便前端计算保留比例
            result.put("originalCount", originalCount);
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // Neo4j 不可达时降级：只记 warn，不向上抛 500
            log.warn("[Neo4jClient] sampleGraphPruned 出错：{}", ex.getMessage());
            // 出错时计数清零：前端不显示误导性的剪枝数字
            result.put("prunedCount", 0);
            // 原始计数同样清零，保持两个字段语义一致
            result.put("originalCount", 0);
        // catch 块结束
        }
        // 幸存节点挂进返回结构：图谱页渲染数据源（Neo4j 连不上时这里是空图）
        result.put("nodes", nodes);
        // 幸存边挂进返回结构
        result.put("edges", edges);
        // 交给 GraphController 返回前端
        return result;
    // sampleGraphPruned 结束
    }

    /**
     * sampleGraphUnion —— 多个 label 的并集图（总图谱用）。
     *
     * 设计要点（用户要求"总图=子图并集，不复制数据"）：
     *   - 总图不往 Neo4j 写任何新节点/边（不复制数据）
     *   - 只在"读"的时候把各子图 label 的节点 + 边查出来，
     *     在 Java 层按 entity_id 去重合并（同名实体可能出现在多个子图，
     *     type 取第一个遇到的），最后跑与单 label 相同的 k-core 剪枝。
     *
     * @param labels     子图 label 列表（如 [g01_people_literature, g02_places_routes, ...]）
     * @param limitPerLabel 每个 label 的节点采样上限
     * @param minDegree  剪枝阈值（度数 < minDegree 的节点删除）
     * @return {nodes, edges, prunedCount, originalCount}
     */
    public Map<String, Object> sampleGraphUnion(List<String> labels, int limitPerLabel, int minDegree) {
        // 返回结构：nodes/edges + 剪枝前后计数，字段与单 label 版本保持一致，前端可以复用组件
        Map<String, Object> result = new LinkedHashMap<>();
        // 合并去重后的节点（entity_id -> type）；用 LinkedHashMap 保序
        // putIfAbsent 保证"同名实体只留第一次见到的 type"，不会被子图覆盖
        Map<String, String> merged = new LinkedHashMap<>();
        // 合并去重后的边（source|rel|target 做去重键）
        // 用 String[] 存边，下标约定与单 label 版本相同
        List<String[]> edgeList = new ArrayList<>();
        // edgeKeys 只做去重判定：HashSet 的 add 返回 false 就表示这条边已经收过
        java.util.Set<String> edgeKeys = new java.util.HashSet<>();
        // 节点额外字段缓存（id -> src/fp/desc，前端点节点看原文用）
        Map<String, java.util.Map<String, String>> nodeExtra = new LinkedHashMap<>();
        // 一个 Session 遍历所有子图 label，避免每个 label 都重新建连接
        try (Session s = driver.session()) {
            // 依次处理每个子图 label，把它们的数据并入同一份 merged/edgeList
            for (String label : labels) {
                // 空 label 直接跳过：拼进 Cypher 会变成非法语法
                if (label == null || label.isBlank()) continue;
                // 1) 该 label 的节点（带 src/fp/desc，已存在的不覆盖 type）
                var nRes = s.run(
                    // MATCH 限定当前 label；WHERE 保证 entity_id 存在
                    "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL " +
                    // 返回 id / type / 来源信息
                    "RETURN n.entity_id AS id, coalesce(n.entity_type,'其他') AS type, " +
                    // src/fp 用于"点节点看原文"
                    "       coalesce(n.source_id,'') AS src, coalesce(n.file_path,'') AS fp, " +
                    // desc 是实体描述；LIMIT 控制每个 label 的采样量
                    "       coalesce(n.description,'') AS desc LIMIT $limit",
                    // 参数绑定：每个 label 的上限
                    java.util.Map.<String, Object>of("limit", limitPerLabel)
                // run 结束
                );
                // 逐行消费该 label 的节点
                while (nRes.hasNext()) {
                    // 游标推进一行
                    var rec = nRes.next();
                    // 取出实体 id 作为合并键
                    String id = rec.get("id").asString();
                    // putIfAbsent：跨子图同名实体只保留第一次见到的类型
                    merged.putIfAbsent(id, rec.get("type").asString());
                    // 只在首次见到该实体时记录额外字段，避免重复覆盖
                    if (!nodeExtra.containsKey(id)) {
                        // 为该实体建一份额外字段容器
                        java.util.Map<String, String> e = new LinkedHashMap<>();
                        // 来源 chunk id
                        e.put("src", rec.get("src").asString());
                        // 来源文件路径
                        e.put("fp",  rec.get("fp").asString());
                        // 实体描述
                        e.put("desc", rec.get("desc").asString());
                        // 挂到 id 上，后续组装节点时按 id 取
                        nodeExtra.put(id, e);
                    // if 结束：首次出现的实体已缓存额外字段
                    }
                // while 结束：当前 label 的节点已全部并入
                }
                // 2) 该 label 内部的边（两端都在已采样节点里）
                //    连带关系描述/关键词一起查出来（用户要求"显示关系描述而不是 DIRECTED"）
                var eRes = s.run(
                    // 模式匹配：当前 label 内部的有向关系
                    "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                    // 两端都必须有 entity_id
                    "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                    // 关系类型 + 描述 + 关键词
                    "RETURN a.entity_id AS source, type(r) AS rel, " +
                    // coalesce 保证描述/关键词为空时是空串
                    "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw, " +
                    // 终点
                    "       b.entity_id AS target, " +
                    // 起点的来源信息
                    "       coalesce(a.source_id,'') AS srcSrcId, coalesce(a.file_path,'') AS srcFp, " +
                    // 终点的来源信息
                    "       coalesce(b.source_id,'') AS tgtSrcId, coalesce(b.file_path,'') AS tgtFp " +
                    // 边上限同样按节点上限放大
                    "LIMIT $limit",
                    // 参数绑定：边数上限是节点上限的 6 倍
                    java.util.Map.<String, Object>of("limit", limitPerLabel * 6)
                // run 结束
                );
                // 逐行消费当前 label 的边
                while (eRes.hasNext()) {
                    // 游标推进一行
                    var rec = eRes.next();
                    // 起点 id
                    String src = rec.get("source").asString();
                    // 终点 id
                    String tgt = rec.get("target").asString();
                    // 关系类型
                    String rel = rec.get("rel").asString();
                    // 关系自然语言描述
                    String relDesc = rec.get("relDesc").asString();
                    // 关系关键词
                    String relKw = rec.get("relKw").asString();
                    // 两端只要有一个不在合并节点集里，这条边就画不出来，直接丢弃
                    if (!merged.containsKey(src) || !merged.containsKey(tgt)) continue;
                    // 用 "source|rel|target" 拼成唯一键：同一对实体间不同类型的关系算两条
                    String key = src + "|" + rel + "|" + tgt;
                    // 去重：Set.add 返 false 说明 key 已存在（同一 src-rel-tgt 组合已收录），跳过
                    if (edgeKeys.add(key)) {
                        // 收录这条边，下标顺序与单 label 版本一致
                        edgeList.add(new String[]{src, rel, relDesc, relKw, tgt,
                                // 起点来源信息
                                rec.get("srcSrcId").asString(), rec.get("srcFp").asString(),
                                // 终点来源信息
                                rec.get("tgtSrcId").asString(), rec.get("tgtFp").asString()});
                    // if 结束：该边首次出现，已收录
                    }
                // while 结束：当前 label 的边已并入
                }
            // for 结束：所有子图都合并完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 任一子图查询失败只记 warn：总图退化为"已成功合并的部分"
            log.warn("[Neo4jClient] sampleGraphUnion 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 记录合并后的节点总数，用于算剪枝差值
        int originalCount = merged.size();
        // 3) 与单 label 相同的 k-core 剪枝（迭代删度 < minDegree 的节点）
        // 抽成私有方法，单 label 与并集两条路径共用同一份剪枝逻辑
        pruneByDegree(merged, edgeList, minDegree);
        // 4) 组装返回
        List<Map> nodes = new ArrayList<>();
        // 把 merged 里的 id->type 转成前端节点对象
        for (Map.Entry<String, String> en : merged.entrySet()) {
            // 每个节点一个 LinkedHashMap
            Map<String, Object> n = new LinkedHashMap<>();
            // 节点主键
            n.put("id", en.getKey());
            // 节点类型
            n.put("type", en.getValue());
            // 节点额外字段（src/fp/desc）—前端点节点拉原文用
            java.util.Map<String, String> extra = nodeExtra.get(en.getKey());
            // 有缓存就按前端字段名回填
            if (extra != null) {
                // 来源 chunk id
                n.put("src",   extra.getOrDefault("src", ""));
                // 来源文件路径
                n.put("fp",    extra.getOrDefault("fp", ""));
                // 实体描述（前端字段名叫 descr）
                n.put("descr", extra.getOrDefault("desc", ""));
            // 没有缓存时走兜底
            } else {
                // 三个字段统一填空串，前端无需判空
                n.put("src", ""); n.put("fp", ""); n.put("descr", "");
            // else 结束：兜底字段已补齐
            }
            // 收进节点数组
            nodes.add(n);
        // for 结束：节点数组组装完成
        }
        // 边数组：合并去重后的边，最后转成前端结构
        List<Map> edges = new ArrayList<>();
        // 把 String[] 边转成前端对象
        for (String[] e : edgeList) {
            // 每条边一个 LinkedHashMap
            Map<String, Object> m = new LinkedHashMap<>();
            // 起点 id
            m.put("source", e[0]);
            // 自然语言关系描述（替代 DIRECTED 显示），用户要求连线显示可读描述
            m.put("relDesc", e[2]);
            // 关系关键词（如"喜爱""赐予"），作为关系名的退化展示
            m.put("relKw", e[3]);
            // 终点 id
            m.put("target", e[4]);
            // 两端节点的 source_id / file_path（前端"点连线→显示原文"用）
            m.put("srcSrcId", e.length > 5 ? e[5] : "");
            // 起点文件路径（越界保护）
            m.put("srcFp",    e.length > 6 ? e[6] : "");
            // 终点 source_id（越界保护）
            m.put("tgtSrcId", e.length > 7 ? e[7] : "");
            // 终点文件路径（越界保护）
            m.put("tgtFp",    e.length > 8 ? e[8] : "");
            // 收进边数组
            edges.add(m);
        // for 结束：边数组组装完成
        }
        // 节点数组挂进返回结构
        result.put("nodes", nodes);
        // 边数组挂进返回结构
        result.put("edges", edges);
        // 剪枝前的节点总数
        result.put("originalCount", originalCount);
        // 被剪掉的节点数 = 原始数 - 剪枝后剩余数
        result.put("prunedCount", originalCount - merged.size());
        // 交给 GraphController 返回前端
        return result;
    // sampleGraphUnion 结束
    }

    /**
     * entitiesByDocId —— 按文档 id（doc-xxx）过滤某 label 下的实体。
     *
     * 克隆图节点带 source_id（"<SEP>" 分隔的 chunk id 列表，形如 doc-xxx-chunk-000），
     * 用 CONTAINS 匹配 'doc-{id}' 即可抽出"来自这份文档"的全部实体。
     *
     * @param label  子图 label（哪个子图范围里找）
     * @param docId  LightRAG 文档 id（不带 doc- 前缀也可以，函数自动补）
     * @param limit  上限
     * @return [{name, type, description, filePath}]
     */
    public List<Map> entitiesByDocId(String label, String docId, int limit) {
        // 结果容器：文档详情页"实体"面板的数据
        List<Map> out = new ArrayList<>();
        // 三个入参任一为空都没法查出有意义的结果，直接返回空列表
        if (label == null || docId == null || docId.isBlank()) return out;
        // docId 兼容两种传法：'doc-xxx' 或裸 'xxx'
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 打开 Session 执行按文档过滤的实体查询
        try (Session s = driver.session()) {
            // run(cypher, params)：$needle 是文档前缀，$limit 是条数上限
            var res = s.run(
                // MATCH 按 label 限定子图；CONTAINS 在 source_id 里找该文档的 chunk 前缀
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                // DISTINCT 去重：同一实体可能挂在多个 chunk 上，只返回一次
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                // 文档详情页要展示描述和来源文件，所以这两个字段一并返回
                "coalesce(n.description,'') AS description, coalesce(n.file_path,'') AS filePath " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：needle 与 limit
                java.util.Map.<String, Object>of("needle", needle, "limit", limit)
            // run 结束
            );
            // 逐行消费结果
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 每个实体一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名（= entity_id）：就是原文里抽出的关键短语
                m.put("name", rec.get("name").asString());
                // 实体类型（人物/地点等），coalesce 空值兜底为"其他"
                m.put("type", rec.get("type").asString());
                // LLM 抽取时生成的实体描述文本
                m.put("description", rec.get("description").asString());
                // 实体来源文件路径（可能多个来源用 <SEP> 拼接）
                m.put("filePath", rec.get("filePath").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：该文档的实体已全部收集
            }
        // try 块结束：Session 自动关闭
        } catch (Exception ex) {
            // 查询失败只记 warn：文档详情页退化为空列表
            log.warn("[Neo4jClient] entitiesByDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回实体列表给调用方
        return out;
    // entitiesByDocId 结束
    }

    /**
     * bindingsByDocId —— 取某篇文档产出的实体/关系及其来源 chunk id。
     *
     * 用途：抽取完成后，壳要把「这份文档产出的实体 / 关系 / chunk」写入
     * MySQL 的 topic_binding 表，作为问答时主题过滤的依据。
     * 与 entitiesByDocId 的区别：
     *   - 那个给图视图用（要 description/filePath 等展示字段）；
     *   - 这个只取"对象主键 + source_id"（映射表只需要这两个）。
     *
     * source_id 是 LightRAG 用 GRAPH_FIELD_SEP（`<SEP>`）拼起来的 chunk id 串，
     * 调用方按 `<SEP>` 切分即可得到 chunk id 列表。
     *
     * @param label  主 label（all_topics 对应的 Neo4j label）
     * @param docId  LightRAG 文档 id（doc-xxx，自动补前缀）
     * @param limit  上限（实体、关系各自的上限）
     * @return {entities:[{name, sourceId}], relations:[{source, target, sourceId}]}
     */
    public Map<String, Object> bindingsByDocId(String label, String docId, int limit) {
        // 返回结构：两类对象各自一个列表；任何一步失败都返回已取到的部分
        Map<String, Object> out = new LinkedHashMap<>();
        // 实体列表：每个元素是 {name, sourceId}，对应 MySQL 映射表的一条实体记录
        List<Map> ents = new ArrayList<>();
        // 关系列表：每个元素是 {source, target, sourceId}，对应映射表的一条关系记录
        List<Map> rels = new ArrayList<>();
        // 先挂上实体列表：后面无论查到多少都往这个引用里 add，失败时返回的就是空列表
        out.put("entities", ents);
        // 再挂上关系列表，返回结构从一开始就固定为两段
        out.put("relations", rels);
        // 入参缺失：没有可查的东西
        if (label == null || docId == null || docId.isBlank()) return out;
        // 统一补 doc- 前缀，匹配 source_id 里的 "doc-<md5>-chunk-NNN"
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 借一条 session：Bolt 连接由 driver 池化，用完 try-with-resources 自动归还
        try (Session s = driver.session()) {
            // 实体：entity_id 是对象主键，source_id 给出它来自哪些 chunk
            var res = s.run(
                // 按 label 扫节点，source_id 里含本篇 doc 前缀即算这篇文档产出的实体
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                // 去重后只取主键和来源串：映射表只需要这两个字段
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.source_id,'') AS sid " +
                // 结果封顶，防止超大文档一次把内存拉满
                "LIMIT $limit",
                // 参数化传值：label 拼在语句里（Cypher 不支持标签参数），其余走占位符防注入
                java.util.Map.<String, Object>of("needle", needle, "limit", limit));
            // 逐行消费结果游标，边读边转成 Map，避免多存一份 driver 记录对象
            while (res.hasNext()) {
                // 取下一行记录
                var rec = res.next();
                // 单条实体：保持字段顺序，方便日志对照
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体主键（entity_id），映射表按它关联到具体实体
                m.put("name", rec.get("name").asString());
                // 来源 chunk 串（可能多个 chunk 用 <SEP> 拼接），调用方按分隔符切
                m.put("sourceId", rec.get("sid").asString());
                // 收进实体列表
                ents.add(m);
            // 实体游标遍历结束：本篇文档的实体已全部收集完
            }
            // 关系：只取两端都来自该文档的边（与 relationsByDocId 口径一致）
            var res2 = s.run(
                // 沿同 label 内有向边扫：两端节点都要命中本篇文档，避免把"跨文档关系"写进映射
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                // 两个端点各自的 source_id 都含本篇 doc 前缀才算这篇文档产出的关系
                "WHERE a.source_id CONTAINS $needle AND b.source_id CONTAINS $needle " +
                // 去重后返回起点、终点与边的来源串
                "RETURN DISTINCT a.entity_id AS source, b.entity_id AS target, " +
                // coalesce 兜住没有 source_id 的边，避免 asString() 抛空指针
                "       coalesce(r.source_id,'') AS sid LIMIT $limit",
                // 同样参数化，limit 控制单次最多返回多少条边
                java.util.Map.<String, Object>of("needle", needle, "limit", limit));
            // 逐行消费关系游标
            while (res2.hasNext()) {
                // 取下一行记录
                var rec = res2.next();
                // 单条关系对象
                Map<String, Object> m = new LinkedHashMap<>();
                // 起点实体主键（source 端）
                m.put("source", rec.get("source").asString());
                // 终点实体主键（target 端）
                m.put("target", rec.get("target").asString());
                // 这条边的来源 chunk 串，用于问答时按 chunk 过滤
                m.put("sourceId", rec.get("sid").asString());
                // 收进关系列表
                rels.add(m);
            // 关系游标遍历结束：本篇文档产出的边已全部收集完
            }
        // 查询异常（label 不存在/连接断/超时）落这里
        } catch (Exception ex) {
            // 映射是"增强"：查不到就跳过，不能让抽取结果失败
            log.warn("[Neo4jClient] bindingsByDocId 出错：{}", ex.getMessage());
        // catch 块结束：异常只记录日志，方法继续返回已收集到的部分结果
        }
        // 返回已收集到的实体/关系（可能为空列表），调用方照常写映射表
        return out;
    // 方法结束：返回空列表也合法，映射表按空集处理
    }

    /**
     * entityTagsByDocId —— 取某篇文档的实体标签（供 Elasticsearch 的 tags 字段用）。
     *
     * 与 entitiesByDocId 的区别：那个给图视图用（要 description/filePath 全字段），
     * 这个只给检索索引用，所以只要 "实体名" 和 "实体类型" 两种可读字符串，
     * 去重后按出现顺序返回。ES 的 multi_match 对 tags^2 加权，
     * 用户搜"杨贵妃"或"人物"都能命中这篇文档。
     *
     * 取多少：limit 是 Cypher 侧上限，之后再去重截断到 tagLimit，
     * 避免把上千个实体全塞进一条 ES 文档。
     *
     * @param label    子图 label
     * @param docId    LightRAG 文档 id（自动补 doc- 前缀）
     * @param limit    Cypher 扫描上限
     * @param tagLimit 最终返回的标签个数上限
     * @return 去重后的标签列表，如 ["杨贵妃", "人物", "唐朝"]
     */
    public List<String> entityTagsByDocId(String label, String docId, int limit, int tagLimit) {
        // 结果容器：最终写进 ES 文档 tags 字段的字符串列表
        List<String> out = new ArrayList<>();
        // 关键参数缺失时直接返回空，避免无用查询
        if (label == null || docId == null || docId.isBlank()) return out;
        // docId 兼容两种传法：统一补 "doc-" 前缀成完整文档 id
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 打开 Session 拉取该文档的实体名/类型
        try (Session s = driver.session()) {
            // 只查 name 和 type 两列：ES 索引不需要描述长文本
            var res = s.run(
                    // MATCH + CONTAINS：限定 label 并筛出"引用了该文档"的节点
                    "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                    // DISTINCT 去重，避免同一实体因多个 chunk 重复出现
                    "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type " +
                    // Cypher 侧上限，先拦住超大文档
                    "LIMIT $limit",
                    // 参数绑定：needle 与 limit
                    java.util.Map.<String, Object>of("needle", needle, "limit", limit)
            // run 结束
            );
            // seen 用来做 Java 层去重：LinkedHashSet 既去重又保留首次出现顺序
            Set<String> seen = new LinkedHashSet<>();
            // 双条件循环：还有数据 且 还没凑够 tagLimit 个标签
            while (res.hasNext() && out.size() < tagLimit) {
                // 游标推进一行
                var rec = res.next();
                // 实体名
                String name = rec.get("name").asString();
                // 实体类型
                String type = rec.get("type").asString();
                // add 返回 true 说明是新词，才加入结果；trim 去掉抽取时可能带的空白
                if (name != null && !name.isBlank() && seen.add(name)) out.add(name.trim());
                // 实体名可能一次就把配额占满，提前结束
                if (out.size() >= tagLimit) break;
                // 再把类型当标签加入（"人物""地点"等，让用户搜类型也能命中）
                if (type != null && !type.isBlank() && seen.add(type)) out.add(type.trim());
            // while 结束：标签数量达到上限或数据取完
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn：ES 文档退化为没有 tags 字段，不影响主流程
            log.warn("[Neo4jClient] entityTagsByDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回去重后的标签列表
        return out;
    // entityTagsByDocId 结束
    }

    /**
     * docEntityRelCountsByLabel —— 一次查询返回该 label 下"每篇文档的去重实体数 / 关系数"。
     *
     * 算法（用户最新要求"实体/关系是0 排查，感觉不准确"）：
     *   实体侧：用正则 `(^|<SEP>)doc-{md5}-chunk-.*` 在节点的 source_id 里精确切出"该文档的 chunk 段"，
     *     然后按 (entity_id, 该段) 去重计数。这样不会把"别的文档的 chunk 混入"的实体加进来。
     *   关系侧：两端实体的 source_id 都满足上述正则 → 这条边属于该文档。
     *
     * @param label 子图 label
     * @return key = "doc-{md5}"，value = long[]{entityCount, relationCount}
     */
    public Map<String, long[]> docEntityRelCountsByLabel(String label) {
        // key = 文档 id，value = [实体数, 关系数]；用有序 Map 让前端表格顺序稳定
        Map<String, long[]> out = new LinkedHashMap<>();
        // label 为空说明调用方没指定子图，直接返回空统计
        if (label == null || label.isBlank()) return out;
        // 打开 Session：实体统计和关系统计共用一条连接
        try (Session s = driver.session()) {
            // 1) 实体：扫描所有节点，提取每个节点 source_id 中"属于某 doc"的 chunk 段，
            //    再按 (doc, entity_id) 去重计数。
            //    用正则精确切分，避免跨文档污染。
            var eRes = s.run(
                // MATCH + WHERE：只处理有 source_id 的节点
                "MATCH (n:`" + label + "`) WHERE n.source_id IS NOT NULL " +
                // WITH ... split：source_id 是多值拼接串，先按 <SEP> 拆成列表
                "WITH n, split(n.source_id,'<SEP>') AS srcs " +
                // UNWIND：把列表"炸开"成多行，每个 chunk id 变成一行
                "UNWIND srcs AS src " +
                // 正则过滤：只留 "doc-32位md5-chunk-序号" 这种规范 chunk id
                "WITH n, src WHERE src =~ 'doc-[A-Fa-f0-9]{32}-chunk-.*' " +
                // split(...,'-chunk-')[0] 取出 "doc-md5" 作为文档 key
                "WITH n.entity_id AS ent, split(src,'-chunk-')[0] AS doc " +
                // collect(DISTINCT ent)：同一文档内实体去重
                "WITH doc, collect(DISTINCT ent) AS ents " +
                // size(ents)：去重后的实体数量
                "RETURN doc, size(ents) AS c"
            // run 结束
            );
            // 逐行消费文档级实体统计
            while (eRes.hasNext()) {
                // 游标推进一行
                var rec = eRes.next();
                // 先写实体数，关系数占位 0，等第二步查询回填
                out.put(rec.get("doc").asString(), new long[]{rec.get("c").asLong(), 0});
            // while 结束：实体统计已入库
            }
            // 2) 关系：a 和 b 的 source_id 中都各自有"doc-{md5}-chunk-"段 → 这条边属于该文档。
            //    先按 a/b 各自分解 source_id，再用 doc 做 JOIN。
            var rRes = s.run(
                // MATCH 取出所有关系及其两端节点
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                // 两端都必须有 source_id，否则无法判断归属
                "WHERE a.source_id IS NOT NULL AND b.source_id IS NOT NULL " +
                // 把两端 source_id 都拆成列表
                "WITH a, b, split(a.source_id,'<SEP>') AS asrcs, split(b.source_id,'<SEP>') AS bsrcs " +
                // 双重 UNWIND：两端列表做笛卡尔积，得到所有 chunk 组合
                "UNWIND asrcs AS asrc UNWIND bsrcs AS bsrc " +
                // DISTINCT 去掉重复组合，同时取出两端实体 id
                "WITH DISTINCT a.entity_id AS sa, b.entity_id AS sb, " +
                // 分别算出两端所属文档
                "     split(asrc,'-chunk-')[0] AS adoc, split(bsrc,'-chunk-')[0] AS bdoc " +
                // 只有两端属于同一文档、且格式合法，这条边才算该文档贡献的关系
                "WHERE adoc = bdoc AND adoc =~ 'doc-[A-Fa-f0-9]{32}' " +
                // 按文档分组合计
                "WITH adoc AS doc, count(*) AS c " +
                // 返回文档 id 与关系条数
                "RETURN doc, c"
            // run 结束
            );
            // 逐行消费文档级关系统计
            while (rRes.hasNext()) {
                // 游标推进一行
                var rec = rRes.next();
                // 文档 id
                String doc = rec.get("doc").asString();
                // 取出第一步写入的数组（实体数在里面）
                long[] cur = out.get(doc);
                // 该文档只在关系里出现（没有实体）时补一个全 0 数组
                if (cur == null) { cur = new long[]{0, 0}; out.put(doc, cur); }
                // 下标 1 是关系数
                cur[1] = rec.get("c").asLong();
            // while 结束：关系统计回填完成
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn：统计面板显示 0 而不是 500
            log.warn("[Neo4jClient] docEntityRelCountsByLabel 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回 文档 -> [实体数, 关系数] 的映射
        return out;
    // docEntityRelCountsByLabel 结束
    }

    /**
     * relationsByDocId —— 按文档 id 过滤某 label 下的关系（两端实体都来自该文档）。
     *
     * @param label  子图 label
     * @param docId  LightRAG 文档 id（自动补 doc- 前缀）
     * @param limit  上限
     * @return [{source, rel, target}]
     */
    public List<Map> relationsByDocId(String label, String docId, int limit) {
        // 结果容器：文档详情页"关系"面板的数据
        List<Map> out = new ArrayList<>();
        // 入参缺失直接返回空，避免拼出非法 Cypher
        if (label == null || docId == null || docId.isBlank()) return out;
        // 统一补 doc- 前缀，让调用方传裸 id 也能用
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 打开 Session 查询"两端都属于该文档"的关系
        try (Session s = driver.session()) {
            // 执行 Cypher：第一段是关系模式匹配
            var res = s.run(
                // MATCH 取关系模式，WHERE 要求两端 source_id 都含该文档前缀
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                // CONTAINS 两次：只有两端都来自这篇文档，这条关系才算本文档贡献
                "WHERE a.source_id CONTAINS $needle AND b.source_id CONTAINS $needle " +
                // 把关系 description（自然语言描述）放进 r.description 字段，替代 DIRECTED 占位
                "RETURN DISTINCT a.entity_id AS source, " +
                // 关系类型与终点 id
                "       type(r) AS rel, b.entity_id AS target, " +
                // 关系描述，兜空串
                "       coalesce(r.description,'') AS relDesc, " +
                // 关系关键词，兜空串
                "       coalesce(r.keywords,'')    AS relKw " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：needle 与 limit
                java.util.Map.<String, Object>of("needle", needle, "limit", limit)
            // run 结束
            );
            // 逐行消费关系结果
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 每条关系一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 起点实体 id
                m.put("source", rec.get("source").asString());
                // 关系类型
                m.put("rel", rec.get("rel").asString());
                // 终点实体 id
                m.put("target", rec.get("target").asString());
                // 关系描述
                m.put("relDesc", rec.get("relDesc").asString());
                // 关系关键词（前端字段名 relKeywords）
                m.put("relKeywords", rec.get("relKw").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：该文档的关系已全部收集
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，前端展示空关系列表
            log.warn("[Neo4jClient] relationsByDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回关系列表
        return out;
    // relationsByDocId 结束
    }

    /**
     * filePathOfDocId —— 查某篇文档在克隆图里记录的原文文件名（file_path 属性）。
     *
     * 用途（用户要求"文档格式应该是 Markdown，放进对象存储并建立好管理映射"）：
     *   - topic_file.filename 是 LightRAG 同步时从 content_summary 首行提取的"标题"，
     *     没有 .md 后缀 → 前端格式列显示成 BIN。
     *   - 而克隆图节点的 file_path 属性保留了真实原文件名（如 "01a-妃子笑-xxx.md"）。
     *   - 本方法按 doc-xxx 的 source_id CONTAINS 查出 file_path，供导入原文时改名 + 建映射。
     *
     * @param label 子图 label（可空：空则全图查）
     * @param docId 文档 id（自动补 doc- 前缀）
     * @return 文件名（如 "01a-妃子笑-xxx.md"）；查不到返空串
     */
    public String filePathOfDocId(String label, String docId) {
        // 没有文档 id 就无从查起，直接返回空串（调用方按空串判断"没找到"）
        if (docId == null || docId.isBlank()) return "";
        // 统一补 doc- 前缀，与 source_id 的存储格式对齐
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 打开 Session 执行一次 LIMIT 1 的查询
        try (Session s = driver.session()) {
            // 三元表达式决定查全图还是查某个 label：label 为空时无 label 过滤，命中率更高
            String q = (label == null || label.isBlank())
                // 全图分支：MATCH (n) 不带 label，扫描所有节点
                ? "MATCH (n) WHERE n.source_id CONTAINS $needle " +
                  // 过滤掉空 file_path，保证取到的第一行一定有值
                  "  AND n.file_path IS NOT NULL AND n.file_path <> '' " +
                  // LIMIT 1：只要一个文件名就够，命中即停
                  "RETURN n.file_path AS fp LIMIT 1"
                // 指定 label 分支：把 label 拼进 MATCH，利用 label 索引加速
                : "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                  // 同样的空值过滤条件
                  "  AND n.file_path IS NOT NULL AND n.file_path <> '' " +
                  // 同样只取一条
                  "RETURN n.file_path AS fp LIMIT 1";
            // 执行查询：只有 needle 一个参数
            var res = s.run(q, java.util.Map.<String, Object>of("needle", needle));
            // 有结果说明该文档至少有一个节点记录了文件名
            if (res.hasNext()) {
                // 取第一条记录的 fp 字段
                String fp = res.next().get("fp").asString();
                // file_path 可能是 <SEP> 分隔的多值（多来源），取第一段
                // indexOf 返回 -1 表示没有分隔符，> 0 表示确实有多值
                int sep = fp.indexOf("<SEP>");
                // 截断到第一个 <SEP> 之前
                if (sep > 0) fp = fp.substring(0, sep);
                // 可能带路径前缀（如 "../原始资料/xxx.md"），只取文件名
                // 同时兼容 / 和 \ 两种分隔符，取两者中更靠后的位置
                int slash = Math.max(fp.lastIndexOf('/'), fp.lastIndexOf('\\'));
                // 找到分隔符就截取最后一段
                if (slash >= 0) fp = fp.substring(slash + 1);
                // trim 去掉抽取时可能带上的首尾空白
                return fp.trim();
            // if 结束：已成功返回文件名
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，调用方拿到空串后会退化用标题当文件名
            log.warn("[Neo4jClient] filePathOfDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 没查到或出错统一返回空串
        return "";
    // filePathOfDocId 结束
    }

    /**
     * chunkTextsByDocId —— 把"chunk id 列表"替换为"块原文文本"列表。
     *
     * 数据链路（用户要求"看的块，只是块名称而不是块具体文本，请修正"）：
     *   1) 克隆图节点的 source_id 是 chunk id 列表（doc-xxx-chunk-NNN）
     *   2) chunk 文本本体在 LightRAG 的 PostgreSQL KV 存储，key = chunk id，value = JSON {content, ...}
     *   3) Neo4j 这边只能确认"哪些 chunk id 属于本文档"；文本需另起一个直连 PG 的查询
     *
     * 设计：
     *   - 本方法只负责从 Neo4j 抽出"哪些 chunk id 属于本文档"，并按 chunk idx 排序
     *   - 实际"id → text"在 PostgresKvClient（或别处）里实现；这里只返回 chunk id + chunk idx
     *
     * @param label 子图 label
     * @param docId 文档 id（自动补 doc- 前缀）
     * @return [{chunkId, chunkIdx}]
     */
    public List<Map> chunkIdsWithIdxByDocId(String label, String docId) {
        // 结果容器：每个元素是 {chunkId, chunkIdx}
        List<Map> out = new ArrayList<>();
        // 入参缺失直接返回空列表
        if (label == null || docId == null || docId.isBlank()) return out;
        // 统一补 doc- 前缀，便于拼 "<docId>-chunk-" 前缀做匹配
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // TreeSet<Integer>：既去重又自动按 chunk 序号升序，保证返回顺序稳定
        java.util.TreeSet<Integer> idxs = new java.util.TreeSet<>();
        // 打开 Session 拉取该文档相关节点的 source_id
        try (Session s = driver.session()) {
            // 执行查询：先筛出引用该文档的节点，再取它们的 source_id
            var res = s.run(
                // 只筛出引用了该文档的节点
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                // DISTINCT 避免同一 source_id 重复；LIMIT 500 防止超大文档拖慢
                "RETURN DISTINCT n.source_id AS src LIMIT 500",
                // 参数绑定：needle
                java.util.Map.<String, Object>of("needle", needle)
            // run 结束
            );
            // 逐行消费 source_id
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // isNull() 判断属性是否为空，空值直接跳过，否则 asString() 会抛错
                if (!rec.get("src").isNull()) {
                    // source_id 是多值拼接串，按 <SEP> 拆成单个 chunk id
                    for (String part : rec.get("src").asString().split("<SEP>")) {
                        // 去掉可能存在的首尾空白
                        String p2 = part.trim();
                        // 前缀 = docId + "-chunk-"，用来筛出属于本文档的块
                        String prefix = needle + "-chunk-";
                        // 只处理以该前缀开头的 chunk id
                        if (p2.startsWith(prefix)) {
                            // 解析序号可能失败（后缀不是数字），所以包一层 try
                            try {
                                // substring 去掉前缀，剩下的就是 3 位序号
                                int idx = Integer.parseInt(p2.substring(prefix.length()));
                                // 收进 TreeSet 自动去重排序
                                idxs.add(idx);
                            // 解析失败说明这条 chunk id 不规范，忽略即可
                            } catch (NumberFormatException ignore) {}
                        // if 结束：该 part 属于本文档
                        }
                    // for 结束：一个 source_id 拆完
                    }
                // if 结束：该行 source_id 非空
                }
            // while 结束：所有相关 source_id 处理完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，返回已解析到的部分结果
            log.warn("[Neo4jClient] chunkIdsWithIdxByDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 把序号还原成标准 chunk id 结构返回
        for (Integer i : idxs) {
            // 每个块一个有序 Map
            Map<String, Object> m = new LinkedHashMap<>();
            // %03d：序号补足 3 位，与 LightRAG 生成的 chunk id 格式一致
            String cid = needle + "-chunk-" + String.format("%03d", i);
            // chunk id 全称
            m.put("chunkId", cid);
            // 纯数字序号，前端排序用
            m.put("chunkIdx", i);
            // 收进结果列表
            out.add(m);
        // for 结束：所有 chunk 已转成返回结构
        }
        // 返回按序号升序的块列表
        return out;
    // chunkIdsWithIdxByDocId 结束
    }

    /**
     * tagDocumentToTopic —— 给"这篇文档产生的所有节点"额外打 topic / sub_topic Neo4j label。
     *
     * 关键设计（用户反复要求："lightrag 一个大图，壳负责按主题切子图"）：
     *   - LightRAG 不识主题概念；它的 Neo4jStorage 全部节点挂在单一 workspace label 下
     *     （我们部署统一设 "base"），壳无法靠 Neo4j label 区分主题/子主题
     *   - 壳在文档抽取完毕后，根据 `source_id CONTAINS "doc-{id}"` 找出本次新抽取的节点，
     *     给它们 **set 一个"额外 label"** —— `topic_<topicId>` 和（如果传了 subTopicId）
     *     `sub_<subTopicId>`
     *   - 之后前端 GraphView / TopicGraphCropService 用 `MATCH (n:topic_xxx)` 直接按这个
     *     label 切片读图，O(1) 索引命中，不靠属性过滤
     *   - 边不直接打 label（Neo4j 不允许给关系打 label 的同时保留类型），
     *     但节点带 label 后，`MATCH (a:topic_xxx)-[r]->(b:topic_xxx)` 自然只
     *     取该主题下的边，连"主题子图"也就一并切出来了
     *
     * 与历史 `tagDocumentSubTopic` 的区别：
     *   - 老版：把 sub_topic_id 写到属性里；图视图靠 `coalesce(n.sub_topic_id)` 过滤
     *   - 新版：直接 set label；图视图靠 Neo4j 自带的 label index 切片（速度指数级提升）
     *
     * @param baseLabel    LightRAG workspace 对应的 Neo4j 主 label（如 "base"）
     * @param docId        LightRAG 文档 id（自动补 doc- 前缀）
     * @param topicId      主题 id（必传——会生成 topic_<id> label）
     * @param subTopicId   子主题 id（可空：不打 sub_label 时节点依旧属于主题）
     * @return int 更新的节点数（≥0）；失败返 -1
     */
    public int tagDocumentToTopic(String baseLabel, String docId, String topicId, String subTopicId) {
        // 文档 id 和主题 id 都是必填：缺了就无法定位节点、也生成不出 label，返回 -1 表示参数错误
        if (docId == null || docId.isBlank() || topicId == null || topicId.isBlank()) return -1;
        // 统一补 doc- 前缀，用于 WHERE 里 CONTAINS 匹配
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 主 label 为空时兜底 "base"（LightRAG 默认 workspace label）
        String safeBase = (baseLabel == null || baseLabel.isBlank()) ? "base"
                // 续行：把 label 里非法字符替换成下划线，防止拼进 Cypher 出语法错
                : baseLabel.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 主题 label：topic_ 前缀 + 清洗后的主题 id
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 子主题 label：为空时置 null，表示这次只打主题 label
        String subLabel = (subTopicId == null || subTopicId.isBlank()) ? null
                // 续行：非空时同样拼前缀并清洗非法字符
                : ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // Neo4j 的 label 名有 63 字符上限，超长会导致 SET n:label 报语法错，
        // 所以这里主动截断到 63 保住写入成功
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 打开 Session 执行"批量打 label"的写操作
        try (Session s = driver.session()) {
            // 先 SET topic label（MATCH + SET ... ON CREATE 都不需要 SET 幂等）
            // 用 SET n:topic_xxx 是 Neo4j 5+ 才支持的 label 操作；4.x 也支持
            String cypher = "MATCH (n:`" + safeBase + "`) WHERE n.source_id IS NOT NULL AND n.source_id CONTAINS $needle "
                    // WITH n LIMIT 5000：一次最多处理 5000 个节点，避免长时间持锁拖死库
                    + "WITH n LIMIT 5000 "
                    // SET n:`topic_xxx`：给命中的节点追加一个额外 label（不是覆盖原有 label）
                    + "SET n:`" + topicLabel + "` "
                    // 三元拼接：有子主题时再追加一条 SET，没有则拼空串
                    + (subLabel != null ? "SET n:`" + subLabel + "` " : "")
                    // RETURN count(n)：返回受影响节点数，作为方法返回值
                    + "RETURN count(n) AS c";
            // 执行拼好的 Cypher，只绑 needle 一个参数
            var res = s.run(cypher,
                    // 参数 Map：needle 用于筛出本文档的节点
                    java.util.Map.<String, Object>of("needle", needle));
            // 有结果行就取计数
            if (res.hasNext()) {
                // count 在 Cypher 里是 long，这里强转成 int 返回
                int c = (int) res.next().get("c").asLong();
                // 记 info 日志：把三个 label 和影响节点数都打出来，便于排查"为什么图是空的"
                log.info("[Neo4jClient] tagDocumentToTopic base={} docId={} topic_label={} sub_label={} → {} 节点",
                        // 日志参数：主 label、文档前缀、主题 label、子主题 label（null 显示 <none>）、节点数
                        safeBase, needle, topicLabel, subLabel == null ? "<none>" : subLabel, c);
                // 返回受影响节点数
                return c;
            // if 结束：已拿到计数并返回
            }
            // 没有结果行（理论上不会发生）时返回 0，表示没处理任何节点
            return 0;
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 写操作失败（权限/语法/连接）只记 warn，返回 -1 让上层知道"没成功"
            log.warn("[Neo4jClient] tagDocumentToTopic 出错：{}", ex.getMessage());
            // -1 与"0 个节点"区分开：0 是正常但没命中，-1 是执行失败
            return -1;
        // catch 块结束
        }
    // tagDocumentToTopic 结束
    }

    /**
     * tagOrphanToTopic —— 给"已知属于本主题但还没有 topic_label 的游离节点"打 label。
     *
     * 用法（用户要求"重新抽取旧文档不影响已抽取的"）：
     *   之前抽取的节点（当时还没打 label）可以通过 doc→topic 映射回查出来单独打 label，
     *   而不需要重抽整个文档。
     */
    public int tagOrphanToTopic(String baseLabel, String docId, String topicId, String subTopicId) {
        // 实现与 tagDocumentToTopic 完全一致；保留两个方法名便于读代码
        // 语义差别只在调用场景：这里用于"补打历史游离节点"，不改变实际执行的 Cypher
        return tagDocumentToTopic(baseLabel, docId, topicId, subTopicId);
    // tagOrphanToTopic 结束：直接委托给主实现
    }

    /**
     * retagDocument —— 重新划分一篇文档的子主题归属（先摘旧 sub_ label，再打新 label）。
     *
     * 场景（用户需求"壳要维护好节点关系与子图归属关系"）：
     *   - 上传时前端没传 subTopicId（或传错），topic_file.sub_topic_id 是 NULL / 错的；
     *   - 用户后来在主题页把这篇文档改归到另一个子主题；
     *   - 这时 Neo4j 里这篇文档的节点可能带着旧的 sub_xxx label（甚至没有），
     *     直接 SET 新 label 会让一个节点同时属于两个子图 → 两个子图都能看到它，
     *     统计与渲染都会错。
     *
     * 所以必须"先移除、后添加"：
     *   1) REMOVE n:`sub_<旧id>` —— 把旧子图标签摘掉（Neo4j 的 REMOVE n:Label 是幂等的，
     *      节点本来没有这个 label 也不报错，所以不用先查"有没有"）
     *   2) SET   n:`sub_<新id>`  —— 打上新子图标签（新 id 为空则只摘不打）
     *
     * topic_ label 不动：文档始终属于原主题，主题归属不该被这次操作改变。
     *
     * 注意 LIMIT：和 tagDocumentToTopic 一样用 5000 兜底，防止一次匹配太多节点拖死 Neo4j。
     *
     * @param baseLabel   LightRAG workspace 主 label（如 all_topics）
     * @param docId       LightRAG 文档 id（自动补 doc- 前缀）
     * @param topicId     主题 id（保证 topic_ label 一定存在）
     * @param oldSubTopicId 旧子主题 id（可空：只在需要摘除时传）
     * @param newSubTopicId 新子主题 id（可空：表示"只从旧子图移出，不加入任何子图"）
     * @return 受影响的节点数；失败返回 -1
     */
    public int retagDocument(String baseLabel, String docId, String topicId,
                             // 参数换行：第一个旧子主题 id（可空，表示不需要摘除）
                             String oldSubTopicId, String newSubTopicId) {
        // 文档 id / 主题 id 必填，缺失说明调用方传参有问题，返回 -1
        if (docId == null || docId.isBlank() || topicId == null || topicId.isBlank()) return -1;
        // 统一补 doc- 前缀，用于筛出这篇文档的节点
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 主 label 兜底 "base"，并清洗非法字符
        String safeBase = (baseLabel == null || baseLabel.isBlank()) ? "base"
                // 续行：非法字符替换为下划线，保证拼进 Cypher 合法
                : baseLabel.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 主题 label：topic_ 前缀 + 清洗后的 id
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 超过 Neo4j 的 63 字符上限会报语法错，先截断
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 旧子主题 label：为空时为 null，表示没有旧标签需要摘
        String oldSubLabel = (oldSubTopicId == null || oldSubTopicId.isBlank()) ? null
                // 续行：非空时拼前缀并清洗
                : ("sub_" + oldSubTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 新子主题 label：为空时为 null，表示"只移出、不加入"
        String newSubLabel = (newSubTopicId == null || newSubTopicId.isBlank()) ? null
                // 续行：非空时拼前缀并清洗
                : ("sub_" + newSubTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 旧 label 同样要截断，否则 REMOVE 语句会报错
        if (oldSubLabel != null && oldSubLabel.length() > 63) oldSubLabel = oldSubLabel.substring(0, 63);
        // 新 label 同样截断
        if (newSubLabel != null && newSubLabel.length() > 63) newSubLabel = newSubLabel.substring(0, 63);
        // 打开 Session 执行"先摘后打"的写操作
        try (Session s = driver.session()) {
            // 拼两条语句用分号隔开：先 REMOVE 后 SET。
            // Neo4j 允许在一个 run() 里跑多条语句，返回的是最后一条的 Result（这里是 SET 那条的 count）。
            StringBuilder cypher = new StringBuilder();
            // 第一段：MATCH 出主 label 下引用了该文档的节点
            cypher.append("MATCH (n:`").append(safeBase).append("`) ")
                    // 续行：WHERE 只保留 source_id 非空且包含该文档前缀的节点
                    .append("WHERE n.source_id IS NOT NULL AND n.source_id CONTAINS $needle ");
            // 有旧子主题 label 时才拼 REMOVE 段
            if (oldSubLabel != null) {
                // REMOVE n:`sub_old`：幂等操作，节点没有该 label 也不会报错，所以不用先查
                cypher.append("WITH n LIMIT 5000 REMOVE n:`").append(oldSubLabel).append("` ");
            // if 结束：旧 label 摘除语句已拼入
            }
            // 主体的 SET：保证节点一定带上主题 label（主题归属不因这次重排而改变）
            cypher.append("WITH n LIMIT 5000 SET n:`").append(topicLabel).append("` ");
            // 有新子主题 label 时才拼 SET 段
            if (newSubLabel != null) {
                // SET n:`sub_new`：把节点加入新的子图 label
                cypher.append("WITH n LIMIT 5000 SET n:`").append(newSubLabel).append("` ");
            // if 结束：新 label 已拼入
            }
            // 最后返回受影响节点数
            cypher.append("RETURN count(n) AS c");
            // 执行整条语句；needle 通过参数绑定传入，不参与字符串拼接
            var res = s.run(cypher.toString(), java.util.Map.<String, Object>of("needle", needle));
            // 有结果行就取计数
            if (res.hasNext()) {
                // count 转成 int
                int c = (int) res.next().get("c").asLong();
                // 记 info 日志：文档、主题、旧/新子标签、影响节点数，便于核对重排结果
                log.info("[Neo4jClient] retagDocument docId={} topic={} {} → {} → {} 节点",
                        // 日志参数：文档前缀、主题 label
                        needle, topicLabel,
                        // 旧子标签（null 显示 <none>）
                        oldSubLabel == null ? "<none>" : oldSubLabel,
                        // 新子标签（null 显示 <none>）与节点数
                        newSubLabel == null ? "<none>" : newSubLabel, c);
                // 返回受影响节点数
                return c;
            // if 结束：已拿到计数并返回
            }
            // 没有结果行时返回 0
            return 0;
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 执行失败（语法/权限/连接）记 warn 并返回 -1
            log.warn("[Neo4jClient] retagDocument 出错：{}", ex.getMessage());
            // -1 表示失败，与"0 个节点"区分
            return -1;
        // catch 块结束
        }
    // retagDocument 结束
    }

    /**
     * samplePrunedByTopicLabel —— 直接按 Neo4j topic_* label 切片（新主路径）。
     *
     * 取代 samplePrunedByTopic（按 sub_topic_id 属性过滤）：label 走 Neo4j 索引，
     * 大图场景下速度 10x 提升。subTopicId 为 null 表示主题大图，含 subTopicId
     * 表示在主题基础上再叠 sub_* label 切子图。
     *
     * @param baseLabel    LightRAG workspace label（如 "base"），用于兜底 MATCH
     * @param topicId      主题 id（生成 topic_<id> label）
     * @param subTopicId   子主题 id（可空=主题大图；非空=在该主题 + sub_label 内查）
     * @param limit        节点上限
     * @param minDegree    k-core 剪枝阈值
     */
    public Map<String, Object> samplePrunedByTopicLabel(String baseLabel, String topicId,
                                                     // 参数换行：子主题 id（可空，可空表示看主题大图）
                                                     String subTopicId, int limit, int minDegree) {
        // 返回结构：nodes/edges + 剪枝前后计数，字段与其它图接口统一
        Map<String, Object> result = new LinkedHashMap<>();
        // 节点数组：剪枝后幸存的节点
        List<Map> nodes = new ArrayList<>();
        // 边数组：剪枝后幸存的边
        List<Map> edges = new ArrayList<>();
        // 主题 id 为空说明调用方没选主题，直接返回空图，避免拼出 "topic_" 这种无效 label
        if (topicId == null || topicId.isBlank()) {
            // 空节点数组
            result.put("nodes", nodes);
            // 空边数组
            result.put("edges", edges);
            // 剪掉 0 个
            result.put("prunedCount", 0);
            // 原始 0 个
            result.put("originalCount", 0);
            // 提前返回空壳
            return result;
        // if 结束：无效主题的快速失败
        }
        // 主 label 兜底 "base" 并清洗（本方法最终没用它拼 MATCH，但保留一致的兜底规则）
        String safeBase = (baseLabel == null || baseLabel.isBlank()) ? "base"
                // 续行：非法字符替换为下划线
                : baseLabel.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 主题 label：topic_ + 清洗后的主题 id
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 超过 63 字符会报错，先截断
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 子主题 label：为空时为 null，表示不做二次过滤
        String subLabel = (subTopicId == null || subTopicId.isBlank()) ? null
                // 续行：非空时拼前缀并清洗
                : ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 子 label 同样截断到 63
        if (subLabel != null && subLabel.length() > 63) subLabel = subLabel.substring(0, 63);
        // 打开 Session：节点与边都靠 label 索引查询
        try (Session s = driver.session()) {
            // Cypher 里 MATCH 之后只能有一个 WHERE，所以把"属于主题 label"和
            // "属于子图 label"两个条件合并进同一个 WHERE，用 AND 连接。
            //
            // 早期写法是先拼一个带 WHERE 的 nodeMatch，再在后面补一个 WHERE：
            //   "MATCH (n:`topic_x`) WHERE n:`sub_y` WHERE n.entity_id IS NOT NULL"
            // 这是非法 Cypher，Neo4j 直接抛 SyntaxError，又被外层 catch 吞掉只打一条 warn，
            // 于是子图永远返回空 nodes/edges（症状：主题大图有节点，点子图什么都没有）。
            String nodeMatch = "MATCH (n:`" + topicLabel + "`)";
            // conds 收集所有过滤条件，最后用 AND 拼成一个 WHERE
            java.util.List<String> conds = new java.util.ArrayList<>();
            // 子图模式：追加 "节点必须带 sub label" 这个条件
            if (subLabel != null) conds.add("n:`" + subLabel + "`");
            // 所有模式都要求 entity_id 非空，否则前端没法画点
            conds.add("n.entity_id IS NOT NULL");
            // 用 String.join 拼出 " WHERE a AND b"，保证只有一个 WHERE 关键字
            String nodeWhere = " WHERE " + String.join(" AND ", conds);
            // 节点
            // 执行拼好的 MATCH + WHERE + RETURN
            var nRes = s.run(nodeMatch + nodeWhere
                            // RETURN 取 id/type 以及"点节点看原文"所需的来源字段
                            + " RETURN n.entity_id AS id, coalesce(n.entity_type,'其他') AS type, "
                            // src/fp：来源 chunk 与文件路径
                            + "       coalesce(n.source_id,'') AS src, coalesce(n.file_path,'') AS fp, "
                            // descr：实体描述（别名与前端字段一致）
                            + "       coalesce(n.description,'') AS descr "
                            // 节点数上限
                            + "LIMIT $limit",
                    // 参数绑定：limit 转 long，避免驱动把 int 推成不同数值类型
                    java.util.Map.<String, Object>of("limit", (long) limit));
            // id -> type 映射，同时充当"存活节点集合"
            Map<String, String> nodeType = new LinkedHashMap<>();
            // id -> 额外字段（src/fp/desc）
            Map<String, java.util.Map<String, String>> nodeExtra = new LinkedHashMap<>();
            // 逐行消费节点
            while (nRes.hasNext()) {
                // 游标推进一行
                var rec = nRes.next();
                // 实体 id
                String id = rec.get("id").asString();
                // 记录类型，剪枝时按 key 删除
                nodeType.put(id, rec.get("type").asString());
                // 为该节点建额外字段容器
                java.util.Map<String, String> e = new LinkedHashMap<>();
                // 来源 chunk id
                e.put("src", rec.get("src").asString());
                // 来源文件路径
                e.put("fp", rec.get("fp").asString());
                // 实体描述
                e.put("desc", rec.get("descr").asString());
                // 挂到 id 上
                nodeExtra.put(id, e);
            // while 结束：节点与额外字段都收集完毕
            }
            // 边：两端都要挂在 topicLabel 上（MATCH (a:`topic_x`)-[r]->(b:`topic_x`)）。
            // 子图模式下两端还要同时带 subLabel，否则会把"另一个子图的实体 → 本子图实体"
            // 这种跨界边也捞进来（虽然下面会按 nodeType 过滤掉一部分，但跨界边两端
            // 恰好在子图内时会被误留，且白扫一大片索引）。
            String edgeMatch = "MATCH (a:`" + topicLabel + "`)-[r]->(b:`" + topicLabel + "`) "
                    // WHERE 过滤脏节点，保证连线两端都有 entity_id
                    + "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL "
                    // 子图模式下再追加两端都必须带 subLabel 的条件；主题大图则拼空串
                    + (subLabel == null ? "" : ("AND a:`" + subLabel + "` AND b:`" + subLabel + "` "))
                    // 关系类型与起终点
                    + "RETURN a.entity_id AS source, type(r) AS rel, "
                    // 关系描述/关键词，供前端显示可读关系名
                    + "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw, "
                    // 终点 id
                    + "       b.entity_id AS target, "
                    // 起点来源信息（点连线看原文）
                    + "       coalesce(a.source_id,'') AS srcSrcId, coalesce(a.file_path,'') AS srcFp, "
                    // 终点来源信息
                    + "       coalesce(b.source_id,'') AS tgtSrcId, coalesce(b.file_path,'') AS tgtFp "
                    // 边数上限
                    + "LIMIT $limit";
            // 执行边查询：边上限是节点上限的 6 倍
            var eRes = s.run(edgeMatch, java.util.Map.<String, Object>of("limit", (long) limit * 6));
            // 轻量边集合：每个元素是 9 元 String[]
            List<String[]> edgeList = new ArrayList<>();
            // 逐行消费边
            while (eRes.hasNext()) {
                // 游标推进一行
                var rec = eRes.next();
                // 起点 id
                String src = rec.get("source").asString();
                // 终点 id
                String tgt = rec.get("target").asString();
                // 两端都在采样集合里才收录，否则前端画不出这条线
                if (nodeType.containsKey(src) && nodeType.containsKey(tgt)) {
                    // 按下标约定塞进数组
                    edgeList.add(new String[]{
                            // 0：源
                            src, rec.get("rel").asString(),
                            // 2、3：描述与关键词
                            rec.get("relDesc").asString(), rec.get("relKw").asString(),
                            // 4：目标
                            tgt,
                            // 5、6：起点来源信息
                            rec.get("srcSrcId").asString(), rec.get("srcFp").asString(),
                            // 7、8：终点来源信息
                            rec.get("tgtSrcId").asString(), rec.get("tgtFp").asString()});
                // if 结束：该边两端都在节点集内
                }
            // while 结束：边集合收集完成
            }
            // 记录剪枝前节点数，用于算差值
            int originalCount = nodeType.size();
            // 复用私有剪枝方法：迭代删除度 < minDegree 的节点及其边
            pruneByDegree(nodeType, edgeList, minDegree);
            // 输出
            // 把剪枝后幸存的节点转成前端结构
            for (Map.Entry<String, String> en : nodeType.entrySet()) {
                // 每个节点一个有序 Map
                Map<String, Object> n = new LinkedHashMap<>();
                // 节点 id
                n.put("id", en.getKey());
                // 节点类型
                n.put("type", en.getValue());
                // 取出该节点的来源信息
                java.util.Map<String, String> extra = nodeExtra.get(en.getKey());
                // 有缓存就回填
                if (extra != null) {
                    // 来源 chunk id
                    n.put("src", extra.getOrDefault("src", ""));
                    // 来源文件路径
                    n.put("fp", extra.getOrDefault("fp", ""));
                    // 实体描述（前端字段名 descr）
                    n.put("descr", extra.getOrDefault("desc", ""));
                // 没有缓存走兜底
                } else {
                    // 三个字段统一空串
                    n.put("src", ""); n.put("fp", ""); n.put("descr", "");
                // else 结束：兜底字段已补齐
                }
                // 同时带 sub_topic_id 用于前端兼容
                n.put("sub_topic_id", subTopicId == null ? "" : subTopicId);
                // 收进节点数组
                nodes.add(n);
            // for 结束：节点数组组装完成
            }
            // 把边数组转成前端结构
            for (String[] e : edgeList) {
                // 每条边一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 起点
                m.put("source", e[0]);
                // 关系类型（前端此处会优先显示 relDesc）
                m.put("rel", e[1]);
                // 关系描述
                m.put("relDesc", e[2]);
                // 关系关键词
                m.put("relKw", e[3]);
                // 终点
                m.put("target", e[4]);
                // 起点 source_id（越界保护）
                m.put("srcSrcId", e.length > 5 ? e[5] : "");
                // 起点文件路径（越界保护）
                m.put("srcFp",    e.length > 6 ? e[6] : "");
                // 终点 source_id（越界保护）
                m.put("tgtSrcId", e.length > 7 ? e[7] : "");
                // 终点文件路径（越界保护）
                m.put("tgtFp",    e.length > 8 ? e[8] : "");
                // 收进边数组
                edges.add(m);
            // for 结束：边数组组装完成
            }
            // 被剪掉的节点数
            result.put("prunedCount", originalCount - nodeType.size());
            // 剪枝前总数
            result.put("originalCount", originalCount);
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败（最常见是 label 写错或连接断开）只记 warn
            log.warn("[Neo4jClient] samplePrunedByTopicLabel 出错：{}", ex.getMessage());
            // 计数清零，避免前端显示误导性的剪枝比例
            result.put("prunedCount", 0);
            // 原始计数同样清零
            result.put("originalCount", 0);
        // catch 块结束
        }
        // 节点数组挂进返回结构（异常时是空数组）
        result.put("nodes", nodes);
        // 边数组挂进返回结构
        result.put("edges", edges);
        // 交给调用方渲染
        return result;
    // samplePrunedByTopicLabel 结束
    }

    /**
     * countByTopicLabel —— 数某 topic_label 下 entity / relation 数量。
     * 用 Neo4j label 索引直接 COUNT(*) 即可（极快）。
     */
    public java.util.Map<String, Long> countByTopicLabel(String baseLabel, String topicId) {
        // 结果固定两个 key：entities / relations；Long 而不是 long 是为了统一走 Map
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        // 主题 id 为空时直接返回 0，避免拼出无效 label
        if (topicId == null || topicId.isBlank()) {
            // 实体数 0
            out.put("entities", 0L);
            // 关系数 0
            out.put("relations", 0L);
            // 提前返回
            return out;
        // if 结束
        }
        // 主题 label：topic_ + 清洗后的 id
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 超长会报语法错，先截断
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 打开 Session 执行两条 count 查询
        try (Session s = driver.session()) {
            // 实体数：MATCH 走 label 索引，count(n) 只数索引条目，不用扫属性
            long ent = s.run("MATCH (n:`" + topicLabel + "`) WHERE n.entity_id IS NOT NULL RETURN count(n) AS c")
                    // 单行结果取 c 字段
                    .single().get("c").asLong();
            // 关系数：模式匹配该 label 内部所有关系后计数
            long rel = s.run("MATCH (a:`" + topicLabel + "`)-[r]->(b:`" + topicLabel + "`) RETURN count(r) AS c")
                    // 单行结果取 c 字段
                    .single().get("c").asLong();
            // 实体数写入结果
            out.put("entities", ent);
            // 关系数写入结果
            out.put("relations", rel);
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，前端统计卡片显示 0
            log.warn("[Neo4jClient] countByTopicLabel 出错：{}", ex.getMessage());
            // 实体数兜底 0
            out.put("entities", 0L);
            // 关系数兜底 0
            out.put("relations", 0L);
        // catch 块结束
        }
        // 返回 {entities, relations}
        return out;
    // countByTopicLabel 结束
    }

    /**
     * countByTopicSubLabel —— 数某 sub_label 下 entity / relation 数量。
     */
    public java.util.Map<String, Long> countByTopicSubLabel(String baseLabel, String topicId, String subTopicId) {
        // 结果容器：同样是 entities / relations 两个 key
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        // 子主题为空说明调用方只想看主题大图，直接复用主题统计
        if (subTopicId == null || subTopicId.isBlank()) {
            // 委托给 countByTopicLabel，避免重复实现
            return countByTopicLabel(baseLabel, topicId);
        // if 结束
        }
        // 主题 label：topic_ + 清洗后的 id
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 主题 label 截断
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 子主题 label：sub_ + 清洗后的 id
        String subLabel = ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 子主题 label 截断
        if (subLabel.length() > 63) subLabel = subLabel.substring(0, 63);
        // 打开 Session 执行子图内的计数
        try (Session s = driver.session()) {
            // 实体数：先用 topic label 走索引，再用 WHERE n:`sub_x` 收窄到子图
            long ent = s.run("MATCH (n:`" + topicLabel + "`) WHERE n:`" + subLabel + "` AND n.entity_id IS NOT NULL RETURN count(n) AS c")
                    // 单行取 c
                    .single().get("c").asLong();
            // 关系数：两端都必须带 sub label，才是子图内部的关系
            long rel = s.run("MATCH (a:`" + topicLabel + "`)-[r]->(b:`" + topicLabel + "`) "
                    // WHERE 用两个 label 条件同时约束两端
                    + "WHERE a:`" + subLabel + "` AND b:`" + subLabel + "` RETURN count(r) AS c")
                    // 单行取 c
                    .single().get("c").asLong();
            // 实体数写入结果
            out.put("entities", ent);
            // 关系数写入结果
            out.put("relations", rel);
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] countByTopicSubLabel 出错：{}", ex.getMessage());
            // 实体数兜底 0
            out.put("entities", 0L);
            // 关系数兜底 0
            out.put("relations", 0L);
        // catch 块结束
        }
        // 返回子图统计
        return out;
    // countByTopicSubLabel 结束
    }

    /**
     * entityKeysByTopicSubLabel —— 取某子主题（sub_label）下的实体名白名单。
     *
     * 用途（子主题维度检索过滤）：topic_binding 里只记了"哪篇文档产出哪些实体"，
     * 但一个实体可能被多篇文档共享；而 Neo4j 上的 sub_ label 是**文档归属级**切片，
     * 同一节点可能同时挂多个 sub_ label。用 label 直接取实体名，
     * 得到的就是"该子主题视角下应保留的实体集合"。
     *
     * @param topicId    主题 id（生成 topic_<id> label，限定在该主题内）
     * @param subTopicId 子主题 id（生成 sub_<id> label）
     * @return 实体名列表（已去重）；查不到返回空列表
     */
    public List<String> entityKeysByTopicSubLabel(String topicId, String subTopicId) {
        // 结果容器
        List<String> out = new ArrayList<>();
        // 参数缺失：主题与子主题都必须有，才能定位到唯一的 label 组合
        if (topicId == null || topicId.isBlank() || subTopicId == null || subTopicId.isBlank()) return out;
        // 主题 label：topic_ + 清洗后的 id（清洗规则与写侧完全一致）
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 超过 63 字符会报语法错，先截断
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 子主题 label：sub_ + 清洗后的 id
        String subLabel = ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 子 label 同样截断
        if (subLabel.length() > 63) subLabel = subLabel.substring(0, 63);
        // 打开 Session 查询
        try (Session s = driver.session()) {
            // 先走 topic_ label 的索引，再用 sub_ label 收窄；entity_id 非空才算实体
            var res = s.run("MATCH (n:`" + topicLabel + "`) WHERE n:`" + subLabel + "` AND n.entity_id IS NOT NULL "
                    + "RETURN DISTINCT n.entity_id AS name");
            // 逐行消费
            while (res.hasNext()) {
                // 实体名
                out.add(res.next().get("name").asString());
            // while 结束：实体名已全部收集
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn：调用方拿到空集合，按"严格模式全裁"处理，绝不放行越界内容
            log.warn("[Neo4jClient] entityKeysByTopicSubLabel 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回实体名列表
        return out;
    // entityKeysByTopicSubLabel 结束
    }

    /**
     * relationKeysByTopicSubLabel —— 取某子主题（sub_label）下的关系 key 白名单。
     *
     * 口径与 TopicBindingService.normRelation 一致：两端实体名小写后按字典序排序、
     * 用 U+0001 连接（方向无关）。两端都必须带 sub_ label，才算子主题内部的关系。
     *
     * @param topicId    主题 id
     * @param subTopicId 子主题 id
     * @return 关系 key 列表；查不到返回空列表
     */
    public List<String> relationKeysByTopicSubLabel(String topicId, String subTopicId) {
        // 结果容器
        List<String> out = new ArrayList<>();
        // 参数缺失：同上
        if (topicId == null || topicId.isBlank() || subTopicId == null || subTopicId.isBlank()) return out;
        // 主题 label：topic_ + 清洗后的 id
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 超过 63 字符先截断
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 子主题 label：sub_ + 清洗后的 id
        String subLabel = ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 子 label 同样截断
        if (subLabel.length() > 63) subLabel = subLabel.substring(0, 63);
        // 关系 key 的连接符：必须与 Java 侧 TopicBindingService.REL_JOIN 完全一致
        String relJoin = "\u0001";
        // 打开 Session 查询
        try (Session s = driver.session()) {
            // 两端都带 sub_ label 的边才算子主题内部的关系
            var res = s.run("MATCH (a:`" + topicLabel + "`)-[r]->(b:`" + topicLabel + "`) "
                    + "WHERE a:`" + subLabel + "` AND b:`" + subLabel + "` "
                    + "RETURN DISTINCT a.entity_id AS s, b.entity_id AS t");
            // 逐行消费
            while (res.hasNext()) {
                // 取一行
                var rec = res.next();
                // 源端实体名
                String a = rec.get("s").asString();
                // 目标端实体名
                String b = rec.get("t").asString();
                // 两端归一化（小写去空白）
                String x = a == null ? "" : a.trim().toLowerCase(java.util.Locale.ROOT);
                // 目标端同样归一化
                String y = b == null ? "" : b.trim().toLowerCase(java.util.Locale.ROOT);
                // 空端点无法构造 key，跳过
                if (x.isEmpty() || y.isEmpty()) continue;
                // 按字典序固定顺序拼接，保证与写入侧算出同一个 key
                out.add(x.compareTo(y) <= 0 ? (x + relJoin + y) : (y + relJoin + x));
            // while 结束：关系 key 已全部收集
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn：调用方按"严格模式全裁"处理
            log.warn("[Neo4jClient] relationKeysByTopicSubLabel 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回关系 key 列表
        return out;
    // relationKeysByTopicSubLabel 结束
    }

    /**
     * samplePrunedByTopic —— 单 workspace（=topicId）按 sub_topic_id 属性切子图（视图层）。
     *
     * 与 sampleGraphPruned 的关键差别：
     *   - 多收一个 sub_topic_id 过滤参数
     *   - subTopicId == "" → 不过滤（=主题大图）
     *   - subTopicId == "<null>" 或 "" → 仅取 sub_topic_id 属性为 "" 的节点（"不归属任何子主题"的素材）
     *   - subTopicId == 具体值 → 仅取 sub_topic_id = 这个值的节点（子主题子图）
     *
     * k-core 剪枝：与 sampleGraphPruned 同；前端拿到的 nodes 都额外带 sub_topic_id 属性，前端可视觉化区分。
     *
     * @param workspace  Neo4j label（即 topicId；空则兜底 "g00_master_all"）
     * @param subTopicId 子主题 id（空串="" → "未归属"；null → 不过滤）
     * @param limit      节点数上限
     * @param minDegree  剪枝阈值
     * @return {nodes, edges, originalCount, prunedCount}
     */
    public Map<String, Object> samplePrunedByTopic(String workspace, String subTopicId,
                                                   // 参数换行：节点数上限
                                                   int limit, int minDegree) {
        // 返回结构：nodes/edges + 剪枝前后计数
        Map<String, Object> result = new LinkedHashMap<>();
        // 节点数组
        List<Map> nodes = new ArrayList<>();
        // 边数组
        List<Map> edges = new ArrayList<>();
        // workspace 为空说明没指定要看的 label，返回空图
        if (workspace == null || workspace.isEmpty()) {
            // 空节点数组
            result.put("nodes", nodes);
            // 空边数组
            result.put("edges", edges);
            // 剪掉 0 个
            result.put("prunedCount", 0);
            // 原始 0 个
            result.put("originalCount", 0);
            // 提前返回
            return result;
        // if 结束
        }
        // 打开 Session 执行节点 + 边两次查询
        try (Session s = driver.session()) {
            // 把 workspace 直接当 label 用，先清洗非法字符防止拼出语法错
            String label = workspace.replaceAll("[^a-zA-Z0-9_\\-]", "_");
            // 1) 拉节点（带 sub_topic_id 属性，供前端"按子主题高亮 / 切子图"用）
            //    SUB_TOPIC_FILTER_PARAM 由 Java 拼："$stid IS NULL OR n.sub_topic_id = $stid"
            // 三元表达式生成过滤片段：null 表示不过滤，否则按 sub_topic_id 精确匹配
            String stidCypher = (subTopicId == null)
                    // 不过滤分支（该行原行尾注释已上移）
                    ? "true"
                    // 过滤分支：空串表示"未归属任何子主题"，其他值表示具体子主题
                    : "(n.sub_topic_id IS NULL AND $stid = '') OR n.sub_topic_id = $stid";
            // 执行节点查询：把 stidCypher 片段拼进 WHERE
            var nRes = s.run(
                // MATCH + WHERE：entity_id 必须非空，再叠加子主题过滤
                "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL AND " + stidCypher + " " +
                // 返回 id 与类型
                "RETURN n.entity_id AS id, coalesce(n.entity_type,'其他') AS type, " +
                // 返回来源信息
                "       coalesce(n.source_id,'') AS src, coalesce(n.file_path,'') AS fp, " +
                // 返回描述与 sub_topic_id（后者前端用来高亮分组）
                "       coalesce(n.description,'') AS descr, " +
                // sub_topic_id 兜空串，前端按 "" 归到"未归属"
                "       coalesce(n.sub_topic_id,'') AS sub_topic_id " +
                // 节点上限
                "LIMIT $limit",
                // 参数绑定：limit 与 stid（null 时传空串，避免参数类型报错）
                java.util.Map.<String, Object>of("limit", limit, "stid", subTopicId == null ? "" : subTopicId)
            // run 结束
            );
            // 用 Map 保存 id -> type，同时保住插入顺序（LinkedHashMap）
            Map<String, String> nodeType = new LinkedHashMap<>();
            // id -> 额外字段（src/fp/desc/sub_topic_id）
            Map<String, java.util.Map<String, String>> nodeExtra = new LinkedHashMap<>();
            // 逐行消费节点
            while (nRes.hasNext()) {
                // 游标推进一行
                var rec = nRes.next();
                // 实体 id
                String id = rec.get("id").asString();
                // 记录类型
                nodeType.put(id, rec.get("type").asString());
                // 额外字段容器
                java.util.Map<String, String> e = new LinkedHashMap<>();
                // 来源 chunk id
                e.put("src", rec.get("src").asString());
                // 来源文件路径
                e.put("fp", rec.get("fp").asString());
                // 实体描述
                e.put("desc", rec.get("descr").asString());
                // 子主题 id（可能为空串）
                e.put("sub_topic_id", rec.get("sub_topic_id").asString());
                // 挂到 id 上
                nodeExtra.put(id, e);
            // while 结束：节点收集完毕
            }
            // 2) 拉边（同 label 内 + 两端都在节点集里）
            //    关系本身的 sub_topic_id 不存，关系跟随源节点的 sub_topic_id 走
            //    （LLM 抽取关系时不会给关系打 sub topic 标签；用户的"按 sub topic 切图"用节点 sub_topic_id 已足够）
            var eRes = s.run(
                // 模式匹配同 label 内部的关系
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                // 两端都要有 entity_id
                "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                // 关系类型 + 描述 + 关键词
                "RETURN a.entity_id AS source, type(r) AS rel, " +
                // 描述/关键词兜空串
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw, " +
                // 终点
                "       b.entity_id AS target, " +
                // 起点来源信息
                "       coalesce(a.source_id,'') AS srcSrcId, coalesce(a.file_path,'') AS srcFp, " +
                // 终点来源信息
                "       coalesce(b.source_id,'') AS tgtSrcId, coalesce(b.file_path,'') AS tgtFp " +
                // 边数上限
                "LIMIT $limit",
                // 参数绑定：边上限 = 节点上限 * 6（用 long 运算避免溢出）
                java.util.Map.<String, Object>of("limit", limit * 6L)
            // run 结束
            );
            // 轻量边集合
            List<String[]> edgeList = new ArrayList<>();
            // 逐行消费边
            while (eRes.hasNext()) {
                // 游标推进一行
                var rec = eRes.next();
                // 起点 id
                String src = rec.get("source").asString();
                // 终点 id
                String tgt = rec.get("target").asString();
                // 两端都在节点集内才收录
                if (nodeType.containsKey(src) && nodeType.containsKey(tgt)) {
                    // 按下标约定塞进 9 元数组
                    edgeList.add(new String[]{
                            // 0：源
                            src, rec.get("rel").asString(),
                            // 2、3：描述与关键词
                            rec.get("relDesc").asString(), rec.get("relKw").asString(),
                            // 4：目标
                            tgt,
                            // 5、6：起点来源信息
                            rec.get("srcSrcId").asString(), rec.get("srcFp").asString(),
                            // 7、8：终点来源信息
                            rec.get("tgtSrcId").asString(), rec.get("tgtFp").asString()});
                // if 结束：该边已收录
                }
            // while 结束：边收集完成
            }
            // 记录剪枝前节点数
            int originalCount = nodeType.size();
            // 3) 与单 label 相同的 k-core 剪枝
            // 抽到私有方法里复用，保证所有图接口剪枝口径一致
            pruneByDegree(nodeType, edgeList, minDegree);
            // 4) 组装返回
            // 幸存节点 → 前端结构
            for (Map.Entry<String, String> en : nodeType.entrySet()) {
                // 每个节点一个有序 Map
                Map<String, Object> n = new LinkedHashMap<>();
                // 节点 id
                n.put("id", en.getKey());
                // 节点类型
                n.put("type", en.getValue());
                // 取出额外字段
                java.util.Map<String, String> extra = nodeExtra.get(en.getKey());
                // 有缓存就回填四个字段
                if (extra != null) {
                    // 来源 chunk id
                    n.put("src", extra.getOrDefault("src", ""));
                    // 来源文件路径
                    n.put("fp", extra.getOrDefault("fp", ""));
                    // 实体描述
                    n.put("descr", extra.getOrDefault("desc", ""));
                    // 子主题 id，前端用来高亮/分组
                    n.put("sub_topic_id", extra.getOrDefault("sub_topic_id", ""));
                // 没有缓存时四个字段统一空串
                } else {
                    // 一行补齐兜底字段，前端无需判空
                    n.put("src", ""); n.put("fp", ""); n.put("descr", ""); n.put("sub_topic_id", "");
                // else 结束
                }
                // 收进节点数组
                nodes.add(n);
            // for 结束：节点数组组装完成
            }
            // 幸存边 → 前端结构
            for (String[] e : edgeList) {
                // 每条边一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 起点
                m.put("source", e[0]);
                // 关系类型
                m.put("rel", e[1]);
                // 关系描述
                m.put("relDesc", e[2]);
                // 关系关键词
                m.put("relKw", e[3]);
                // 终点
                m.put("target", e[4]);
                // 起点 source_id（越界保护）
                m.put("srcSrcId", e.length > 5 ? e[5] : "");
                // 起点文件路径（越界保护）
                m.put("srcFp",    e.length > 6 ? e[6] : "");
                // 终点 source_id（越界保护）
                m.put("tgtSrcId", e.length > 7 ? e[7] : "");
                // 终点文件路径（越界保护）
                m.put("tgtFp",    e.length > 8 ? e[8] : "");
                // 收进边数组
                edges.add(m);
            // for 结束：边数组组装完成
            }
            // 被剪掉的节点数
            result.put("prunedCount", originalCount - nodeType.size());
            // 剪枝前节点总数
            result.put("originalCount", originalCount);
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] samplePrunedByTopic 出错：{}", ex.getMessage());
            // 计数清零
            result.put("prunedCount", 0);
            // 原始计数清零
            result.put("originalCount", 0);
        // catch 块结束
        }
        // 节点数组挂进结构
        result.put("nodes", nodes);
        // 边数组挂进结构
        result.put("edges", edges);
        // 返回前端
        return result;
    // samplePrunedByTopic 结束
    }

    /**
     * entitiesBySubTopic —— 按 sub_topic_id 属性过滤某主题的实体（前端"按子主题分页"用）。
     *
     * @param workspace  Neo4j label
     * @param subTopicId 子主题 id（空串 = "未归属"；null = 不过滤）
     * @param limit      上限
     * @return [{name, type, description, sub_topic_id}]
     */
    public List<Map> entitiesBySubTopic(String workspace, String subTopicId, int limit) {
        // 结果容器：子主题分页的实体列表
        List<Map> out = new ArrayList<>();
        // workspace 为空时直接返回空列表
        if (workspace == null || workspace.isBlank()) return out;
        // 打开 Session 执行过滤查询
        try (Session s = driver.session()) {
            // workspace 当 label 用，先清洗非法字符
            String label = workspace.replaceAll("[^a-zA-Z0-9_\\-]", "_");
            // 生成 sub_topic_id 过滤片段：null 表示不过滤
            String stidCypher = (subTopicId == null)
                    // 不过滤分支
                    ? "true"
                    // 过滤分支：空串代表"未归属"，其余按值精确匹配
                    : "(n.sub_topic_id IS NULL AND $stid = '') OR n.sub_topic_id = $stid";
            // 执行查询：label + 子主题过滤 + 去重
            var res = s.run(
                // MATCH + WHERE：entity_id 非空 + 子主题条件
                "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL AND " + stidCypher + " " +
                // DISTINCT 去重实体名
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                // 描述 + sub_topic_id 一并返回
                "       coalesce(n.description,'') AS description, coalesce(n.sub_topic_id,'') AS sub_topic_id " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：stid（null 转空串）与 limit（转 long）
                java.util.Map.<String, Object>of("stid", subTopicId == null ? "" : subTopicId, "limit", (long) limit)
            // run 结束
            );
            // 逐行消费实体
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 每个实体一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名
                m.put("name", rec.get("name").asString());
                // 实体类型
                m.put("type", rec.get("type").asString());
                // 实体描述
                m.put("description", rec.get("description").asString());
                // 所属子主题 id
                m.put("sub_topic_id", rec.get("sub_topic_id").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：实体收集完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] entitiesBySubTopic 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回实体列表
        return out;
    // entitiesBySubTopic 结束
    }

    /**
     * totalEntityRelCountByWorkspace —— 主题统计（用于子主题实体/关系卡）。
     * 给定 Neo4j label（= topicId），同时返回：主题大图统计；以及按 sub_topic_id 拆分的明细。
     *
     * @param workspace Neo4j label
     * @return {
     *   "total": {"entities": int, "relations": int},
     *   "by_sub_topic": { "<sub_id>": {"entities":N, "relations":M}, ... }
     * }
     */
    public Map<String, Object> totalEntityRelCountByWorkspace(String workspace) {
        // 返回结构：total（总数）+ by_sub_topic（按子主题分组）
        Map<String, Object> out = new LinkedHashMap<>();
        // workspace 为空时返回全 0 的空统计，前端卡片显示 0 而不是报错
        if (workspace == null || workspace.isBlank()) {
            // total：实体和关系都 0；Map.of 生成不可变小 Map
            out.put("total", Map.of("entities", 0, "relations", 0));
            // by_sub_topic：空分组
            out.put("by_sub_topic", Map.of());
            // 提前返回
            return out;
        // if 结束
        }
        // 打开 Session 执行四条查询（总数两条 + 分组两条）
        try (Session s = driver.session()) {
            // workspace 当 label 用，先清洗非法字符
            String label = workspace.replaceAll("[^a-zA-Z0-9_\\-]", "_");
            // 主题大图实体数 / 关系数
            // 实体数：label 索引直接 count
            long entTotal = s.run("MATCH (n:`" + label + "`) RETURN count(n) AS c")
                    // 单行取 c
                    .single().get("c").asLong();
            // 关系数：模式匹配该 label 内部关系
            long relTotal = s.run("MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) RETURN count(r) AS c")
                    // 单行取 c
                    .single().get("c").asLong();
            // 组装 total 子对象
            Map<String, Object> total = new LinkedHashMap<>();
            // 实体总数
            total.put("entities", entTotal);
            // 关系总数
            total.put("relations", relTotal);
            // 挂进返回结构
            out.put("total", total);

            // 按 sub_topic_id 分桶统计实体数
            // key = sub_topic_id，value = [实体数, 关系数]，先只填实体数
            java.util.Map<String, long[]> perSub = new LinkedHashMap<>();
            // 执行实体分桶查询
            var eRes = s.run(
                // MATCH + WHERE 过滤脏节点
                "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL " +
                // 按 sub_topic_id 分组计数，空值统一成空串
                "RETURN coalesce(n.sub_topic_id,'') AS s, count(n) AS c"
            // run 结束
            );
            // 逐行消费分组结果
            while (eRes.hasNext()) {
                // 游标推进一行
                var rec = eRes.next();
                // 子主题 key
                String sub = rec.get("s").asString();
                // 实体数放下标 0，关系数占位 0
                perSub.put(sub, new long[]{rec.get("c").asLong(), 0L});
            // while 结束：实体分桶完成
            }
            // 按 sub_topic_id 分桶统计关系数（用源节点 sub_topic_id 当关系归属）
            var rRes = s.run(
                // 关系两端都要有 entity_id
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                // 用起点节点的 sub_topic_id 做分组键：关系归属跟随来源实体
                "RETURN coalesce(a.sub_topic_id,'') AS s, count(r) AS c"
            // run 结束
            );
            // 逐行消费分组结果
            while (rRes.hasNext()) {
                // 游标推进一行
                var rec = rRes.next();
                // 子主题 key
                String sub = rec.get("s").asString();
                // 取出该 key 的数组
                long[] cur = perSub.get(sub);
                // 该子主题只出现在关系里时补一个全 0 数组
                if (cur == null) { cur = new long[]{0L, 0L}; perSub.put(sub, cur); }
                // 下标 1 填关系数
                cur[1] = rec.get("c").asLong();
            // while 结束：关系分桶完成
            }
            // 把 long[] 转成前端友好的 {entities, relations} 对象
            java.util.Map<String, Object> bySub = new LinkedHashMap<>();
            // 遍历每个子主题
            perSub.forEach((k, v) -> {
                // 每个子主题一个有序 Map
                java.util.Map<String, Object> e = new LinkedHashMap<>();
                // 实体数
                e.put("entities", v[0]);
                // 关系数
                e.put("relations", v[1]);
                // 以子主题 id 为 key 挂进结果
                bySub.put(k, e);
            // forEach 结束：分组对象组装完成
            });
            // 挂进返回结构
            out.put("by_sub_topic", bySub);
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，返回全 0 结构
            log.warn("[Neo4jClient] totalEntityRelCountByWorkspace 出错：{}", ex.getMessage());
            // total 兜底 0
            out.put("total", Map.of("entities", 0, "relations", 0));
            // 分组兜底空 Map
            out.put("by_sub_topic", Map.of());
        // catch 块结束
        }
        // 返回 {total, by_sub_topic}
        return out;
    // totalEntityRelCountByWorkspace 结束
    }

    /**
     * subTopicOfDocId —— 在 Neo4j 克隆图里找"这份文档属于哪个子图 label"。
     *
     * 用法（用户要求"壳应该维护所属主题和子主题，而不是都是全部"）：
     *   sync-lightrag 把 LightRAG 文档回填到 topic_file 时，本方法查询 Neo4j 找唯一的
     *   sub-graph label（数据每个文档只在某个具体 label 下被抽取），反查 sub_topic.id 填到
     *   topic_file.sub_topic_id。这样文档管理页能按子主题过滤；详情页也能精确引用一个子图。
     *
     * @param docId LightRAG 文档 id（自动补 doc- 前缀）
     * @return 唯一的子图 label；多个时返回首个；找不到则 0。
     */
    public String subTopicLabelOfDocId(String docId) {
        // 文档 id 为空时返回空串，调用方按空串判断"没找到归属"
        if (docId == null || docId.isBlank()) return "";
        // 统一补 doc- 前缀
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // 打开 Session 查询该文档节点的 label 列表
        try (Session s = driver.session()) {
            // 执行查询：按 source_id 定位节点并取 labels(n)
            var res = s.run(
                // 全图 MATCH（不限 label），用 source_id 定位该文档的节点
                "MATCH (n) WHERE n.source_id CONTAINS $needle " +
                // labels(n) 返回节点的所有 label 列表；DISTINCT + LIMIT 5 只取少量样本
                "RETURN DISTINCT labels(n) AS l LIMIT 5",
                // 参数绑定：needle
                java.util.Map.<String, Object>of("needle", needle)
            // run 结束
            );
            // 逐行消费 label 列表
            while (res.hasNext()) {
                // 取出 labels(n) 的值（Neo4j 的 LIST 类型）
                var labels = res.next().get("l");
                // 非空且长度大于 0 才继续
                if (labels != null && labels.size() > 0) {
                    // 跳过 g00_master_all（这是克隆库的总图，不是某个子图）
                    // asList() 把驱动 Value 转成 Java List，便于逐个遍历
                    for (Object l : labels.asList()) {
                        // 转成字符串比较（Value 的 toString 就是 label 名）
                        String ll = String.valueOf(l);
                        // 第一个不是总图的 label 就是子图 label，直接返回
                        if (!"g00_master_all".equals(ll)) return ll;
                    // for 结束：本例的 label 都检查过了
                    }
                // if 结束：该行有 label
                }
            // while 结束：最多 5 行样本都没找到子图 label
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] subTopicLabelOfDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 找不到归属时返回空串
        return "";
    // subTopicLabelOfDocId 结束
    }

    /* ============================================================
     * insights 页用：按 label 列 实体 / 关系 / 块（不按 docId 过滤）
     * 用户要求："这个主题的实体列表、关系列表、文档列表、chunk 列表"。
     * ============================================================ */

    /**
     * entitiesByLabel —— 列某 label 下的实体（name/type/description）。
     *
     * @param label 子图 label（g01_people_literature / g00_master_all 等）
     * @param limit 上限
     * @return [{name, type, description}]
     */
    public List<Map> entitiesByLabel(String label, int limit) {
        // 结果容器：insights 页"实体列表"面板
        List<Map> out = new ArrayList<>();
        // label 为空时直接返回空列表
        if (label == null || label.isBlank()) return out;
        // 打开 Session 按 label 拉实体
        try (Session s = driver.session()) {
            // 执行查询：label 命中即可，返回实体三字段
            var res = s.run(
                // 只要 label 命中即可，不需要额外的属性过滤
                "MATCH (n:`" + label + "`) " +
                // DISTINCT 去重实体名，附带类型与描述
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                // 描述兜空串
                "       coalesce(n.description,'') AS description " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：limit
                java.util.Map.<String, Object>of("limit", limit)
            // run 结束
            );
            // 逐行消费实体
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 每个实体一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名
                m.put("name", rec.get("name").asString());
                // 实体类型
                m.put("type", rec.get("type").asString());
                // 实体描述
                m.put("description", rec.get("description").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：实体收集完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] entitiesByLabel 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回实体列表
        return out;
    // entitiesByLabel 结束
    }

    /**
     * relationsByLabel —— 列某 label 下的关系（带 relDesc/relKeywords，供"关系名"展示）。
     *
     * @param label 子图 label
     * @param limit 上限
     * @return [{source, rel, target, relDesc, relKeywords}]
     */
    public List<Map> relationsByLabel(String label, int limit) {
        // 结果容器：insights 页"关系列表"面板
        List<Map> out = new ArrayList<>();
        // label 为空时直接返回空列表
        if (label == null || label.isBlank()) return out;
        // 打开 Session 按 label 拉关系
        try (Session s = driver.session()) {
            // 执行查询：关系模式匹配 + 返回描述/关键词
            var res = s.run(
                // 模式匹配该 label 内部的所有关系
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                // DISTINCT 去掉重复三元组；关系描述与关键词一起返回
                "RETURN DISTINCT a.entity_id AS source, type(r) AS rel, b.entity_id AS target, " +
                // 描述/关键词兜空串，前端可以优先展示描述
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：limit
                java.util.Map.<String, Object>of("limit", limit)
            // run 结束
            );
            // 逐行消费关系
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 每条关系一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 起点实体
                m.put("source", rec.get("source").asString());
                // 关系类型
                m.put("rel", rec.get("rel").asString());
                // 终点实体
                m.put("target", rec.get("target").asString());
                // 关系描述
                m.put("relDesc", rec.get("relDesc").asString());
                // 关系关键词（前端字段名 relKeywords）
                m.put("relKeywords", rec.get("relKw").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：关系收集完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] relationsByLabel 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回关系列表
        return out;
    // relationsByLabel 结束
    }

    /**
     * chunkIdsByLabel —— 列某 label 下出现过的 chunk id（去重 + 排序）。
     *
     * 克隆图节点 source_id 是 "<SEP>" 分隔的 chunk id 列表；本方法抽全量去重，
     * 供 insights 页"块列表"面板（不做全文本，文本在文档详情页看）。
     *
     * @param label 子图 label
     * @param limit 扫描节点上限（返回的是扫描范围内去重后的 chunk 数）
     * @return ["doc-xxx-chunk-000", ...]
     */
    public List<String> chunkIdsByLabel(String label, int limit) {
        // 结果容器：排序去重后的 chunk id 列表
        List<String> out = new ArrayList<>();
        // label 为空时直接返回空列表
        if (label == null || label.isBlank()) return out;
        // TreeSet 自动去重并按字典序排序，保证块列表顺序稳定
        java.util.TreeSet<String> seen = new java.util.TreeSet<>();
        // 打开 Session 扫描节点的 source_id
        try (Session s = driver.session()) {
            // 执行查询：取该 label 下所有非空 source_id
            var res = s.run(
                // MATCH + WHERE：只要 label 命中且 source_id 非空
                "MATCH (n:`" + label + "`) WHERE n.source_id IS NOT NULL " +
                // DISTINCT 去重 source_id 字符串；LIMIT 限制扫描节点数
                "RETURN DISTINCT n.source_id AS src LIMIT $limit",
                // 参数绑定：limit
                java.util.Map.<String, Object>of("limit", limit)
            // run 结束
            );
            // 逐行消费 source_id
            while (res.hasNext()) {
                // 把多值串按 <SEP> 拆开，逐个判断是不是 chunk id
                for (String part : res.next().get("src").asString().split("<SEP>")) {
                    // 去掉首尾空白
                    String p = part.trim();
                    // 同时满足 doc- 前缀和 -chunk- 中缀才认为是合法 chunk id
                    if (p.startsWith("doc-") && p.contains("-chunk-")) seen.add(p);
                // for 结束：一个 source_id 拆完
                }
            // while 结束：所有节点扫描完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，返回已收集到的部分 id
            log.warn("[Neo4jClient] chunkIdsByLabel 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 把 TreeSet 的有序内容批量灌进 List
        out.addAll(seen);
        // 返回块 id 列表
        return out;
    // chunkIdsByLabel 结束
    }

    /**
     * sampleNodesOfType —— 按实体类型取样（insights 页"按类型分布"用，可选）。
     *
     * @param label 子图 label
     * @param type  实体类型（entity_type）
     * @param limit 上限
     */
    public List<Map> nodesOfType(String label, String type, int limit) {
        // 结果容器：同一实体类型的样本列表
        List<Map> out = new ArrayList<>();
        // label 或 type 为空都没法筛，直接返回空列表
        if (label == null || type == null) return out;
        // 打开 Session 按类型取样
        try (Session s = driver.session()) {
            // 执行查询：label + entity_type 双重过滤
            var res = s.run(
                // MATCH 用 label 走索引，WHERE 再用 entity_type 精确过滤
                "MATCH (n:`" + label + "`) WHERE n.entity_type = $type " +
                // DISTINCT 去重实体名，返回描述供"类型分布"面板展示
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.description,'') AS description " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：type 与 limit
                java.util.Map.<String, Object>of("type", type, "limit", limit)
            // run 结束
            );
            // 逐行消费样本
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 每个实体一个有序 Map
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名
                m.put("name", rec.get("name").asString());
                // 实体描述
                m.put("description", rec.get("description").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：类型样本收集完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] nodesOfType 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回样本列表
        return out;
    // nodesOfType 结束
    }

    /* ============================================================
     * 块详情页用：按 chunk id（doc-xxx-chunk-NNN）查 实体 / 关系
     * 用户要求："允许点击块，进入块详情，知道属于哪个文档，有哪些实体和关系"。
     * 块粒度比文档细：一个 chunk 的 source_id 出现在哪些节点上，
     * 那些节点就是"这个块贡献的实体"；两端都含该块的边就是"这个块贡献的关系"。
     * 注意：这里不按 label 过滤（块可能横跨主图/子图），全图查 + Java 层去重。
     * ============================================================ */

    /**
     * entitiesByChunk —— 全图查"引用了该块"的实体（去重）。
     *
     * @param chunkId 形如 doc-xxx-chunk-001
     * @param limit   上限
     * @return [{name, type, description}]
     */
    public List<Map> entitiesByChunk(String chunkId, int limit) {
        // 结果容器：该块贡献的实体列表
        List<Map> out = new ArrayList<>();
        // chunkId 为空时直接返回空列表
        if (chunkId == null || chunkId.isBlank()) return out;
        // seen 记录已出现的实体名：同名实体可能挂在主图/子图多个 label 上，需要 Java 层去重
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        // 打开 Session 执行全图查询（块可能横跨多个 label）
        try (Session s = driver.session()) {
            // 执行查询：按 source_id 包含该 chunk id 来找实体
            var res = s.run(
                // 不限定 label：只要节点的 source_id 含该 chunk id 就命中
                "MATCH (n) WHERE n.source_id CONTAINS $needle " +
                // DISTINCT 先做 Cypher 层去重，减少传输
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                // 描述给块详情页展示
                "       coalesce(n.description,'') AS description " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：needle=chunkId 与 limit
                java.util.Map.<String, Object>of("needle", chunkId, "limit", limit)
            // run 结束
            );
            // 逐行消费实体
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 实体名，作为去重键
                String nm = rec.get("name").asString();
                // 同名实体可能同时挂在主图/子图多个 label 上 → 按 name 去重
                // add 返回 false 说明已存在，直接进入下一行
                if (!seen.add(nm)) continue;
                // 该实体首次出现，构造返回对象
                Map<String, Object> m = new LinkedHashMap<>();
                // 实体名
                m.put("name", nm);
                // 实体类型
                m.put("type", rec.get("type").asString());
                // 实体描述
                m.put("description", rec.get("description").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：实体收集完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] entitiesByChunk 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回实体列表
        return out;
    // entitiesByChunk 结束
    }

    /**
     * relationsByChunk —— 全图查"两端都引用了该块"的关系（去重）。
     *
     * @param chunkId 形如 doc-xxx-chunk-001
     * @param limit   上限
     * @return [{source, rel, target, relDesc, relKeywords}]
     */
    public List<Map> relationsByChunk(String chunkId, int limit) {
        // 结果容器：该块贡献的关系列表
        List<Map> out = new ArrayList<>();
        // chunkId 为空时直接返回空列表
        if (chunkId == null || chunkId.isBlank()) return out;
        // seen 记录 "source|target" 组合，做 Java 层去重
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        // 打开 Session 执行全图关系查询
        try (Session s = driver.session()) {
            // 执行查询：两端都引用该块的关系
            var res = s.run(
                // 两端都要引用该块，这条关系才算该块贡献的
                "MATCH (a)-[r]->(b) WHERE a.source_id CONTAINS $needle AND b.source_id CONTAINS $needle " +
                // DISTINCT 去重三元组，附带关系描述/关键词
                "RETURN DISTINCT a.entity_id AS source, type(r) AS rel, b.entity_id AS target, " +
                // 描述/关键词兜空串
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw " +
                // 条数上限
                "LIMIT $limit",
                // 参数绑定：needle=chunkId 与 limit
                java.util.Map.<String, Object>of("needle", chunkId, "limit", limit)
            // run 结束
            );
            // 逐行消费关系
            while (res.hasNext()) {
                // 游标推进一行
                var rec = res.next();
                // 用 source|target 做去重键（同名实体跨 label 时会出现重复三元组）
                String k = rec.get("source").asString() + "|" + rec.get("target").asString();
                // add 返回 false 说明这条关系已收录
                if (!seen.add(k)) continue;
                // 首次出现，构造返回对象
                Map<String, Object> m = new LinkedHashMap<>();
                // 起点
                m.put("source", rec.get("source").asString());
                // 关系类型
                m.put("rel", rec.get("rel").asString());
                // 终点
                m.put("target", rec.get("target").asString());
                // 关系描述
                m.put("relDesc", rec.get("relDesc").asString());
                // 关系关键词（前端字段名 relKeywords）
                m.put("relKeywords", rec.get("relKw").asString());
                // 收进结果列表
                out.add(m);
            // while 结束：关系收集完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn
            log.warn("[Neo4jClient] relationsByChunk 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // 返回关系列表
        return out;
    // relationsByChunk 结束
    }

    /**
     * chunkIdsByDocId —— 提取"来自某文档"的全部 chunk id 列表（文档详情页"块"面板用）。
     *
     * 克隆图节点 source_id 是 "<SEP>" 分隔的 chunk id（doc-xxx-chunk-000 形态）。
     * 查出该 label 下所有含此 doc 的节点的 source_id，
     * 在 Java 层拆 <SEP>、过滤 doc 前缀、去重排序，得到该文档的 chunk id 全集。
     *
     * @param label 子图 label
     * @param docId 文档 id（自动补 doc- 前缀）
     * @return ["doc-xxx-chunk-000", "doc-xxx-chunk-001", ...]
     */
    public List<String> chunkIdsByDocId(String label, String docId) {
        // 结果容器：该文档的全部 chunk id（升序）
        List<String> out = new ArrayList<>();
        // 入参缺失直接返回空列表
        if (label == null || docId == null || docId.isBlank()) return out;
        // 统一补 doc- 前缀，用于拼 "<docId>-chunk-" 前缀
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        // TreeSet 自动排序去重（该行原行尾注释已上移）
        java.util.Set<String> seen = new java.util.TreeSet<>();
        // 打开 Session 扫描该 label 下相关节点的 source_id
        try (Session s = driver.session()) {
            // 执行查询：取引用该文档的节点的 source_id
            var res = s.run(
                // 只要 source_id 含本文档前缀即可
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                // DISTINCT 去重；LIMIT 500 控制扫描量
                "RETURN DISTINCT n.source_id AS src LIMIT 500",
                // 参数绑定：needle
                java.util.Map.<String, Object>of("needle", needle)
            // run 结束
            );
            // 逐行消费 source_id
            while (res.hasNext()) {
                // 每条 source_id 按 <SEP> 拆开，只留属于本文档的 chunk id
                for (String part : res.next().get("src").asString().split("<SEP>")) {
                    // 去掉首尾空白
                    String p = part.trim();
                    // 前缀完全匹配本文档，才收进集合
                    if (p.startsWith(needle + "-chunk-")) seen.add(p);
                // for 结束：一个 source_id 拆完
                }
            // while 结束：所有节点处理完毕
            }
        // try 块结束：Session 关闭
        } catch (Exception ex) {
            // 查询失败只记 warn，返回已收集到的部分 id
            log.warn("[Neo4jClient] chunkIdsByDocId 出错：{}", ex.getMessage());
        // catch 块结束
        }
        // TreeSet 天然有序，直接批量灌进 List
        out.addAll(seen);
        // 返回 chunk id 列表
        return out;
    // chunkIdsByDocId 结束
    }

    /**
     * pruneByDegree —— k-core 简化剪枝（迭代删度 < minDegree 的节点 + 相邻边）。
     *
     * 原地修改入参：
     *   @param nodeType  entity_id -> type（删除的节点从这里移除）
     *   @param edgeList  边数组（任一端被删则整条边删除）
     *   @param minDegree 阈值（度 < 此值的节点被删）
     */
    private static void pruneByDegree(Map<String, String> nodeType, List<String[]> edgeList, int minDegree) {
        // 防死循环上限：最多迭代"节点数 + 1"轮（每轮至少删一个节点才会继续）
        int maxRounds = nodeType.size() + 1;
        // 轮数计数器
        int rounds = 0;
        // 一轮都没删说明已经收敛，初始置 true 保证至少进一次循环
        boolean removedAny = true;
        // 反复剪枝直到收敛或达到轮数上限
        while (removedAny && rounds < maxRounds) {
            // 先假设这轮没有可删节点
            removedAny = false;
            // 轮数递增
            rounds++;
            // 统计当前每个节点的度（入 + 出）
            // 约定：edgeList 每条 e 的 source = e[0]，target = e[e.length-1]（最后一项）
            //   （兼容 3 元组 [src,rel,tgt] 与 5 元组 [src,rel,relDesc,relKw,tgt]）
            Map<String, Integer> degree = new LinkedHashMap<>();
            // 先把所有存活节点的度初始化为 0
            for (String id : nodeType.keySet()) degree.put(id, 0);
            // 遍历每条边，给两端各加 1（无向意义上的度）
            for (String[] e : edgeList) {
                // 起点度数 +1：merge 的第三个参数是"键不存在时用 0"的合并函数
                degree.merge(e[0], 1, Integer::sum);
                // 终点度数 +1：终点固定在数组最后一位，兼容不同长度的边结构
                degree.merge(e[e.length - 1], 1, Integer::sum);
            // for 结束：所有边的两端度数已累计
            }
            // 找出这一轮要删的低度节点
            List<String> toRemove = new ArrayList<>();
            // 遍历度数表，低于阈值的进待删名单
            for (Map.Entry<String, Integer> en : degree.entrySet()) {
                // 度 < minDegree 判定为"游离/边缘"节点
                if (en.getValue() < minDegree) toRemove.add(en.getKey());
            // for 结束：本轮待删名单确定
            }
            // 名单非空才真正执行删除
            if (!toRemove.isEmpty()) {
                // 标记有删除发生，外层 while 会再跑一轮（邻居度数会因这次删除而下降）
                removedAny = true;
                // 从节点集合里移除
                for (String id : toRemove) nodeType.remove(id);
                // 从边集合里移除所有"任一端被删"的边，保持图结构一致
                edgeList.removeIf(e -> toRemove.contains(e[0]) || toRemove.contains(e[e.length - 1]));
            // if 结束：本轮删除完成
            }
        // while 结束：剪枝收敛
        }
    // pruneByDegree 结束
    }
// 类结束：Neo4jClient 的所有图查询工具方法到此为止
}
