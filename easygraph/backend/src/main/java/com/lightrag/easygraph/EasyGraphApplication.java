// 定义当前类所属的 Java 包路径（本包是 Spring Boot 扫描的根包）
package com.lightrag.easygraph;

/*
 * ============================================================================
 * EasyGraphApplication —— EasyGraph 总后端的"启动器" / 入口类
 * ============================================================================
 *
 * 这个文件只有 ~25 行，但它是整个 Spring Boot 后端跑起来的关键。
 *
 * ----------------------------------------------------------------------------
 * 一句话解释
 * ----------------------------------------------------------------------------
 *   跑这个 main() 方法，Spring Boot 就会帮我们：
 *     - 自动读取 src/main/resources/application.yml 里的配置
 *     - 启动 Tomcat web 服务器（监听 11450）
 *     - 实例化并管理所有标注了 @Component / @Service / @Controller / @RestController 的类
 *     - 自动装配 MyBatis-Plus、Neo4j Driver、Lettuce（Redis）、WebClient 等依赖
 *
 * ----------------------------------------------------------------------------
 * 用"非全栈开发者"能懂的话解释（按顺序）
 * ----------------------------------------------------------------------------
 *
 * (1) Java 的 main() 是啥？
 *     任何 Java 程序都是从某个 main() 函数启动的。这就像 C 程序的 int main()
 *     一样。Java 虚拟机（JVM）加载这个类，先执行 static 块的初始化，然后调用
 *     main(args) 开始整个程序。
 *
 * (2) SpringApplication.run(...) 这一行做了什么？
 *     SpringApplication 是 Spring 框架自带的"启动器"。调用它的 run() 后：
 *       - 它会扫描本类所在包 (com.lightrag.easygraph) 以及所有子包
 *       - 找到标注了 @Component / @Service / @RestController 等的类
 *       - 把它们"实例化"（new）并放到"应用上下文"中（这个上下文也叫 IOC 容器）
 *       - 把这些实例之间的依赖关系连起来（这叫依赖注入 / DI）
 *       - 最后启动内嵌 Tomcat，开始接收 HTTP 请求
 *
 * (3) 我们没在代码里写 new Tomcat()，但 Tomcat 还是启动了？
 *     因为 spring-boot-starter-web 这个依赖（POM 文件 build.gradle 里的），
 *     Spring Boot 检测到它在 classpath，就自动给我们配一个内嵌 Tomcat。
 *     这就是"约定优于配置"。
 *
 * (4) args 是啥？传什么进来？
 *     args 是命令行参数。例如：
 *         java -jar app.jar --server.port=8080
 *     args[0] 就是 "--server.port=8080"。
 *     Spring Boot 会读这些参数覆盖 application.yml 的配置。
 *
 * ----------------------------------------------------------------------------
 * 上面 2 个注解分别做什么？
 * ----------------------------------------------------------------------------
 *
 * @SpringBootApplication
 *   这是一个"复合注解"，相当于同时加了：
 *     @SpringBootConfiguration —— 标记这是 Spring Boot 的配置类
 *     @EnableAutoConfiguration —— 启用自动装配（自动配 Tomcat / JDBC / Web）
 *     @ComponentScan         —— 扫描本包及子包下所有 @Component 类
 *
 * @MapperScan("com.lightrag.easygraph.repository.mapper")
 *   告诉 MyBatis-Plus 去哪个包下找"Mapper 接口"（UserMapper.java、TopicMapper.java 等）。
 *   它会为每个 Mapper 接口动态生成实现类（即代码里的 SQL 不用手写）。
 *
 * ----------------------------------------------------------------------------
 * 启动之后会发生什么？
 * ----------------------------------------------------------------------------
 * 1. Tomcat 启动并监听 11450（端口见 application.yml）
 * 2. 以下接口开始可以调用：
 *      GET  /api/health
 *      GET  /api/health/components
 *      POST /api/topics
 *      GET  /api/topics
 *      GET  /api/topics/{id}
 *      DELETE /api/topics/{id}
 *      POST /api/upload?topicId=xxx            抽取管线入口（多文件）
 *      POST /api/docs/upload                  抽取管线入口（单文件，文档管理页用）
 *      GET  /api/ingest/{trackId}
 *      GET  /api/pipeline/{runId}             管线进度
 *      GET  /api/pipeline/list                管线列表
 *      GET  /api/pipeline/queue               队列积压
 *      GET  /api/pipeline/stages              阶段定义
 *      POST /api/chat
 *      POST /api/chat/stream
 *      GET  /api/topics/{id}/graph
 *      GET  /api/system/status                各中间件连通性
 *      GET  /api/system/es/search?keyword=xxx Elasticsearch关键词检索
 * 3. 这些接口的具体逻辑分别在 controller/ 包下对应的类里。
 *
 * ----------------------------------------------------------------------------
 * 启动方式（开发时）
 * ----------------------------------------------------------------------------
 *   cd easygraph/backend
 *   ./gradle-8.10.2/bin/gradle bootRun
 *
 * 启动方式（生产时）
 * ----------------------------------------------------------------------------
 *   ./gradle bootJar         # 打包到 build/libs/easygraph-backend-0.1.0.jar
 *   java -jar build/libs/easygraph-backend-0.1.0.jar
 *
 * ============================================================================
 */

// MapperScan —— MyBatis 扫描 Mapper 接口（com.lightrag.easygraph.repository.mapper.*），
//   自动把这些接口注册成 Spring Bean，不用每个接口都加 @Mapper
import org.mybatis.spring.annotation.MapperScan;
// SpringApplication —— Spring Boot 启动器，调用 .run(...) 拉起整个应用
import org.springframework.boot.SpringApplication;
// SpringBootApplication —— 三注解组合（@Configuration + @EnableAutoConfiguration + @ComponentScan）
//   本类用它标记为"启动类"，告诉 Spring 从这个包开始扫所有 @Component
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * EasyGraph 总后端启动类。跑这个 main()，整个 Spring Boot 应用就起来了。
 *
 * 任何带 @Component / @Service / @RestController 的类，都会被自动扫描、实例化、
 * 放进 IOC 容器，并按依赖关系连起来。开发时只需要专心写业务逻辑（@Service），
 * 不要去管"谁先 new 谁"——那是 Spring 帮你做的事。
 */
@SpringBootApplication
// @MapperScan 指定 Mapper 接口所在包，MyBatis-Plus 会为其中每个接口生成代理实现并注册成 Bean
@MapperScan("com.lightrag.easygraph.repository.mapper")
// 声明启动类本体：main() 在这里把控制权交给 SpringApplication
public class EasyGraphApplication {

    /**
     * Java 程序的入口。JVM 启动时先调用这个 main()。
     *
     * @param args 命令行参数，由 SpringApplication 自动解析
     *             用于覆盖 application.yml 里的配置项。
     */
    // main 方法：JVM 启动后固定从这个静态方法进入，args 是命令行参数
    public static void main(String[] args) {
        // 这一行把控制权交给 Spring Boot。
        // 之后的事（实例化所有 bean、启动 Tomcat、监听 11450）都是 Spring 框架在做。
        SpringApplication.run(EasyGraphApplication.class, args);
    // main 方法的右花括号
    }
// 启动类的右花括号
}
