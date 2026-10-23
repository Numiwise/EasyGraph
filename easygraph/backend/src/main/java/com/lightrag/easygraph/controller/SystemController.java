// 声明当前类所在的包路径
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * SystemController —— 系统状态 + 关键词检索（/api/system/*）
 * ============================================================================
 *
 * 【业务域】系统监控：把各中间件的连通性聚成一个端点，并提供 ES 关键词检索。
 *
 * 【路由】类级 @RequestMapping("/api/system") 前缀。
 *
 * 【端点】共 2 个：
 *   GET /api/system/status     —— 5 个组件探活总览
 *   GET /api/system/es/search  —— ES 关键词检索（运维/调试用）
 *
 * 【前端/调用方】运维脚本 / 部署自检（curl /api/system/status）；
 * 需要直接打 ES 做关键词检索的场景（文档管理页走的是 /api/docs/search）。
 *
 * 【出错后果】status 是只读探活，不影响业务；es/search 在 ES 没起时
 * 返回空列表（不报错），不会导致页面崩溃。
 * ============================================================================
 */

// 导入 ES 客户端
import com.lightrag.easygraph.client.EsClient;
// 导入 MySQL 键值客户端
import com.lightrag.easygraph.client.MySqlKvClient;
// 导入 Neo4j 客户端
import com.lightrag.easygraph.client.Neo4jClient;
// 导入 Qdrant 向量客户端
import com.lightrag.easygraph.client.QdrantVectorClient;
// 导入 Redis 缓存客户端
import com.lightrag.easygraph.client.RedisCacheClient;
// 导入 Spring 路径变量绑定注解
import org.springframework.web.bind.annotation.PathVariable;
// 导入 Spring GET 请求映射注解
import org.springframework.web.bind.annotation.GetMapping;
// 导入 Spring 请求映射注解
import org.springframework.web.bind.annotation.RequestMapping;
// 导入 Spring 请求参数绑定注解
import org.springframework.web.bind.annotation.RequestParam;
// 导入 Spring REST 控制器注解
import org.springframework.web.bind.annotation.RestController;

// 导入 LinkedHashMap 类
import java.util.LinkedHashMap;
// 导入 Map 接口
import java.util.Map;

/**
 * 系统状态总览 + ES 关键词检索。
 *
 * 架构说明：当前是单 LightRAG 实例 + 单张大图（workspace=all_topics），
 * 不再按子主题动态拉容器，所以这里没有 provision / teardown。
 */
// 标记该类为 Spring REST 控制器，自动注册到 IOC 容器并启用 JSON 序列化
@RestController
// 设置类级别的请求映射前缀，该类下所有方法的路径都会加上/api/system前缀
@RequestMapping("/api/system")
// 定义系统控制器类
public class SystemController {

    // 4 个中间件 + ES
    // 声明final字段，存储Neo4j客户端依赖
    private final Neo4jClient neo4j;
    // 声明final字段，存储Qdrant向量客户端依赖
    private final QdrantVectorClient qdrant;
    // 声明final字段，存储Redis缓存客户端依赖
    private final RedisCacheClient redis;
    // 声明final字段，存储MySQL键值客户端依赖
    private final MySqlKvClient mysql;
    // 声明final字段，存储Elasticsearch客户端依赖
    private final EsClient es;

    // 定义构造函数，Spring容器会自动注入所需的依赖bean
    public SystemController(Neo4jClient neo4j, QdrantVectorClient qdrant,
                            // 第二行参数：Redis 缓存客户端与 MySQL 键值客户端，分别对应缓存与元数据存储
                            RedisCacheClient redis, MySqlKvClient mysql,
                            // 最后一行参数：Elasticsearch 客户端，用于关键词全文检索
                            EsClient es) {
        // 将注入的Neo4j客户端赋值给实例字段
        this.neo4j = neo4j;
        // 将注入的Qdrant客户端赋值给实例字段
        this.qdrant = qdrant;
        // 将注入的Redis客户端赋值给实例字段
        this.redis = redis;
        // 将注入的MySQL客户端赋值给实例字段
        this.mysql = mysql;
        // 将注入的ES客户端赋值给实例字段
        this.es = es;
    // 构造器结束：五个客户端句柄全部固定，后续 ping 探活直接复用
    }

    /**
     * GET /api/system/status —— 系统状态总览。
     *
     * 【业务】逐个 ping 5 个中间件，聚合为一个布尔总览。运维脚本部署后
     * 第一件事就是 curl 这个端点确认环境健康。
     * 【响应】{ ok, components: { neo4j, qdrant, redis, mysql, elasticsearch }, timestamp }
     * 任一组件不通 → ok=false（脚本可 grep 判断）。
     */
    // 映射GET请求到该方法
    @GetMapping("/status")
    // 定义方法，返回Map类型响应体
    public Map<String, Object> status() {
        // 创建LinkedHashMap用于构建响应，保持字段顺序
        Map<String, Object> r = new LinkedHashMap<>();
        // 创建LinkedHashMap用于存储各组件状态
        Map<String, Object> comp = new LinkedHashMap<>();
        // 依次探活：每个 ping 内部都是轻量请求，且各自捕获异常返回布尔值
        // 检测Neo4j连通性
        comp.put("neo4j", neo4j.ping());
        // 检测Qdrant连通性
        comp.put("qdrant", qdrant.ping());
        // 检测Redis连通性
        comp.put("redis", redis.ping());
        // 检测MySQL连通性
        comp.put("mysql", mysql.ping());
        // 检测Elasticsearch连通性
        comp.put("elasticsearch", es.ping());
        // 全部为 true 时 ok 才为 true（stream().allMatch）
        r.put("ok", comp.values().stream().allMatch(v -> Boolean.TRUE.equals(v)));
        // 将组件状态放入响应
        r.put("components", comp);
        // 返回响应Map
        return r;
    // status 方法结束：返回总览 Map，Spring MVC 交给 Jackson 序列化为 JSON
    }

    /**
     * GET /api/system/es/search?keyword=xxx&index=yy —— ES 关键词检索。
     *
     * 【业务】运维/调试用的裸 ES 查询入口。
     * 【与 /api/docs/search 的区别】
     *   - /api/docs/search      文档管理页用，带主题/状态过滤 + MySQL 兜底
     *   - /api/system/es/search 直接打 ES，不做兜底
     * 【出错后果】ES 没起时返回空列表（不报错）。
     */
    // 映射GET请求到该方法
    @GetMapping("/es/search")
    // 定义方法，返回Map类型响应体，接收查询参数keyword、index和limit
    public Map<String, Object> esSearch(
            // 必填参数：检索关键词，缺省时 Spring 直接返回 400，不进方法体
            @RequestParam String keyword,
            // 可选参数：指定 ES 索引名，不传则为 null 由客户端走默认索引
            @RequestParam(required = false) String index,
            // 可选参数：返回条数，不传时 Spring 用 defaultValue 填 10
            @RequestParam(defaultValue = "10") int limit) {
        // 创建LinkedHashMap用于构建响应
        Map<String, Object> resp = new LinkedHashMap<>();
        // 设置响应状态为成功
        resp.put("ok", true);
        // 将搜索关键词放入响应
        resp.put("keyword", keyword);
        // 调用ES客户端执行关键词检索，将结果放入响应
        resp.put("results", es.searchKeyword(index, keyword, limit));
        // 返回响应Map
        return resp;
    // esSearch 方法结束：返回检索结果 Map
    }
// 类体结束：SystemController 定义完毕
}
