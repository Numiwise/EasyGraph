# ============================================================
# easygraph-backend 后端镜像 —— 多阶段构建
# ============================================================
# 一句话：用 vendored 的 Gradle 8.10.2 跑 bootJar，产物 jar 拷到一个
#        极简 JRE 镜像里跑出来。这样镜像小、启动快、可移植。
#
# 两阶段：
#   builder  —— JDK 23（项目 toolchain 写死 23）+ Gradle 8.10.2（vendored）
#   runtime  —— eclipse-temurin:23-jre + 复制 jar + 启动命令
#
# 谁调它？
#   - docker-compose.yml 的 backend service（image: easygraph-backend）
#
# 关键概念（给初学者看）
#
# (1) 多阶段构建 (multi-stage build)
#     AS builder 给第一阶段起名；最后 FROM builder 引用它的产物。
#     这样最后镜像里只有 JRE + jar，没有 Gradle 缓存 / 源码。
#
# (2) COPY --from=builder
#     跨阶段拷贝文件。"从 builder 阶段的 /app/build/libs/*.jar 拷到当前阶段"。
#
# (3) ENTRYPOINT vs CMD
#     ENTRYPOINT = 容器启动时执行的命令（可被 docker run 的参数追加）。
#     CMD = 默认参数（可被 docker run 整体覆盖）。
#     这里我们 ENTRYPOINT 是 java -jar，CMD 是 jar 文件名（兜底）。
#
# (4) EXPOSE
#     只是文档作用，告诉读者"这个容器用 11450"，并不会真的发布端口。
#     真正的端口发布在 compose ports 里。
#
# (5) gradlew vs gradle.bat
#     gradlew 是 *nix 用的 shell 脚本；gradle.bat 是 Windows 用的。
#     容器是 Linux，所以用 gradlew。但本项目 vendored 的是 gradle-8.10.2/bin/gradle。
#     这里直接用 vendored 路径，避开 wrapper 自动下载（容器里没网也能 build）。
#
# (6) 镜像内端口
#     容器内 Spring Boot 听 11450（application.yml 写死）。
#     宿主机端口由 compose 映射决定；这里不写死。
#
# ============================================================

# ===== 第一阶段：构建 jar =====
FROM eclipse-temurin:23-jdk AS builder
# 镜像内的工作目录：所有后续 COPY/RUN 都相对这里
WORKDIR /app

# 1) 先只拷 Gradle 配置 + vendored Gradle —— 利用 Docker 层缓存
#    只要 build.gradle / settings.gradle / gradle.properties 没变，
#    后面再拷源码时这一步会复用缓存，build 速度大幅提升。
COPY build.gradle settings.gradle gradle.properties ./
# 拷 vendored 的 Gradle 发行版：容器内直接用它跑构建，避免 wrapper 联网下载
COPY gradle-8.10.2 ./gradle-8.10.2

# 2) 拷源码（src 整个目录）
COPY src ./src

# 3) 跑 bootJar 任务产出可执行 jar
#    产物路径：build/libs/easygraph-backend-0.1.0.jar
#    --no-daemon 关闭后台守护进程（容器里用不上）
RUN ./gradle-8.10.2/bin/gradle bootJar --no-daemon -x test

# ===== 第二阶段：极小运行时镜像 =====
FROM eclipse-temurin:23-jre
# 镜像内工作目录
WORKDIR /app

# 4) 拷 jar
#    --from=builder 跨阶段引用；通配符匹配 build/libs/*.jar
#    rename 成 app.jar（避免暴露版本号到镜像层名）
COPY --from=builder /app/build/libs/*.jar /app/app.jar

# 5) 时区：PRC（Asia/Shanghai）
#    容器默认 UTC，Java 打印时间会差 8 小时。装一个 tzdata 然后设 TZ。
ENV TZ=Asia/Shanghai

# 6) JVM 默认参数
#    -XX:+UseContainerSupport  自动识别 cgroup 内存限制
#    -XX:MaxRAMPercentage=75.0 最大堆内存 = 容器内存的 75%
#    -Dfile.encoding=UTF-8     防止某些 Linux 镜像默认编码非 UTF-8
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Dfile.encoding=UTF-8"

# 7) 暴露端口（仅文档作用）
EXPOSE 11450

# 8) 入口
#    shell 形式（带 sh -c）让 $JAVA_OPTS 环境变量展开
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]