// 定义当前类所属的 Java 包路径（storage 包存放对象存储与文件台账逻辑）
package com.lightrag.easygraph.storage;

/*
 * ============================================================================
 * FileStorageService —— EasyGraph 后端"对象存储"（S3 兼容版）
 * ============================================================================
 *
 * 一句话：用户上传的文件落到 S3 兼容对象存储（LocalStack / MinIO / 阿里 OSS），
 *        EasyGraph 后端做权威存储。
 *        LightRAG 实例只是个"抽取工具人"，不能直接管理文件。
 *
 * 谁调它？
 *   - UploadController —— 上传时存文件 + 写 topic_file 映射
 *   - IngestService —— 抽取时读文件字节（从 S3 下载到内存）
 *
 * 关键概念（给初学者看）
 *
 * (1) 为什么换 S3？
 *     用户要求"对象存储不要用文件系统，用成熟的对象存储"。
 *     - 单机文件系统：扩容难、迁移难、不能跨实例复用
 *     - S3 接口：业界标准（AWS / MinIO / 阿里 OSS / 七牛都兼容）
 *     - 本机用 LocalStack 模拟；生产换 AWS S3 改 endpoint 即可
 *
 * (2) 单 LightRAG 方案下的存储
 *     单容器方案：所有 topic 共用一个 LightRAG 实例，文件按 topic_id 隔离。
 *     - 上传时把文件存到 S3 bucket，object key = "{topicId}/{yyyyMM}/{uuid}_{filename}"
 *     - LightRAG 抽取时由 EasyGraph 后端从 S3 下载字节，forwarded 给 LightRAG 的 /documents/upload
 *
 * (3) sha256 dedup
 *     同一文件不重复抽取：上传时算 content_hash；如果 topic_file 里已有相同 hash → 跳过
 *
 * (4) storage_path 字段语义
 *     现在存的是 S3 object key（不是文件系统路径），业务代码不要再拼 basePath 了。
 *
 * ============================================================================
 */

// TopicFile —— 文件台账实体，store/shareToSubTopic 产出的对象就是它
import com.lightrag.easygraph.domain.TopicFile;
// TopicFileMapper —— topic_file 表的 DAO，负责文件台账的增删查（dedup / 共享都依赖它）
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// PostConstruct —— JSR-250 注解，Bean 依赖注入完成后自动执行初始化方法（此刻 @Value 才已生效）
import jakarta.annotation.PostConstruct;
// Logger —— SLF4J 日志门面接口，只定义 API，实现由 classpath 上的 logback 提供
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 工厂类，按类名创建带名字的 Logger
import org.slf4j.LoggerFactory;
// Value —— Spring 属性注入注解，支持 ${key:默认值} 语法，把 yml 配置读进字段
import org.springframework.beans.factory.annotation.Value;
// Component —— Spring 构造型注解，把本类注册为单例 Bean 交给容器管理
import org.springframework.stereotype.Component;
// AwsBasicCredentials —— AWS SDK 的静态密钥凭证对象（AK + SK）
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
// StaticCredentialsProvider —— 把固定凭证包装成 CredentialsProvider，供每个请求签名使用
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
// ResponseInputStream —— S3 getObject 返回的响应流（带响应头 + 可读字节流）
import software.amazon.awssdk.core.ResponseInputStream;
// RequestBody —— putObject 的请求体抽象，fromBytes 表示一次性把内存字节作为内容
import software.amazon.awssdk.core.sync.RequestBody;
// Region —— AWS 区域对象，S3 签名 V4 必须指定（MinIO 填任意值即可）
import software.amazon.awssdk.regions.Region;
// S3Client —— AWS SDK 的 S3 客户端，线程安全，全进程复用一个实例即可
import software.amazon.awssdk.services.s3.S3Client;
// GetObjectRequest —— 下载对象的请求模型（桶名 + object key）
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
// GetObjectResponse —— 下载响应的元数据（长度、ETag 等），与输入流配对使用
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
// HeadBucketRequest —— HEAD 桶探测请求，用于启动时判断桶是否存在
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
// NoSuchBucketException —— 桶不存在时抛出的专用异常，比通用 404 更精确
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
// PutObjectRequest —— 上传对象的请求模型（桶名 + key + contentType）
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
// S3Exception —— S3 调用失败的通用异常（权限、网络、配额等都会归到它）
import software.amazon.awssdk.services.s3.model.S3Exception;

// URI —— 用于把配置里的 endpoint 字符串解析成 SDK 需要的 URI 对象
import java.net.URI;
// MessageDigest —— JCA 摘要 API，计算文件内容的 SHA-256 指纹
import java.security.MessageDigest;
// Instant —— UTC 时间戳类型，与数据库 timestamp 列对应，避免时区歧义
import java.time.Instant;

// StandardCharsets：订正稿按 UTF-8 编码写入对象存储
import java.nio.charset.StandardCharsets;
// LocalDate —— 只含日期的类型，用于生成 yyyyMM 形式的 object key 前缀
import java.time.LocalDate;
// DateTimeFormatter —— 日期格式化器，把 LocalDate 格式化成 "yyyyMM" 字符串
import java.time.format.DateTimeFormatter;
// List —— 列表接口，去重时承接同一主题下的多条文件记录
import java.util.List;
// UUID —— 生成随机标识，用于 object key 前缀与台账主键
import java.util.UUID;

/**
 * 对象存储（S3 兼容）：文件 → S3 bucket + topic_file 映射。
 *
 * 设计：单 LightRAG 方案下，本类 = 文件权威管理方。
 *        文件按 "{topicId}/{yyyyMM}/{uuid}_{safeName}" 组织到 S3 object key。
 */
// @Component：注册为 Spring 单例 Bean，UploadController 与 IngestService 按类型注入
@Component
// 声明文件存储服务类
public class FileStorageService {

    // 本类专属 SLF4J Logger；日志统一带 [FileStorageService] 前缀，便于按类排查 S3 问题
    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);

    /** 文件名过滤：只保留字母/数字/中文/点/下划线/连字符。 */
    // 非法字符正则：不在白名单里的字符（路径分隔符、空格、控制字符等）会被替换成下划线
    private static final java.util.regex.Pattern SAFE_NAME =
            // 预编译一次复用（static final），避免每次上传都重新编译正则
            java.util.regex.Pattern.compile("[^\\w\\u4e00-\\u9fa5.\\-]");

    // ===== S3 配置（从 application.yml / application-prod.yml 注入）=====
    // @Value 注入 S3 端点；没配时默认指向本机 MinIO / LocalStack，保证开发环境开箱可用
    @Value("${lightrag.s3.endpoint:http://127.0.0.1:9000}")
    // S3 端点字段，init() 里用它覆盖 AWS 默认地址
    private String s3Endpoint;

    // @Value 注入 region；S3 的签名 V4 算法要求必填，MinIO/LocalStack 填任意值即可
    @Value("${lightrag.s3.region:us-east-1}")
    // region 字段
    private String s3Region;

    // @Value 注入访问密钥 AK；生产环境应改为 IAM 角色 / STS 临时凭证，避免硬编码
    @Value("${lightrag.s3.access-key:lightrag}")
    // access key 字段
    private String s3AccessKey;

    // @Value 注入访问密钥 SK；与 AK 成对使用，泄露等于把桶交给别人
    @Value("${lightrag.s3.secret-key:LightRAG2026s3}")
    // secret key 字段
    private String s3SecretKey;

    // @Value 注入桶名；所有对象都写进这个桶，业务上不再按主题建桶（用 key 前缀区分）
    @Value("${lightrag.s3.bucket:easygraph}")
    // 桶名字段
    private String s3Bucket;

    // @Value 注入是否走 path-style 访问；MinIO 必须 true，AWS 默认 virtual-host 风格
    @Value("${lightrag.s3.path-style-access:true}")
    // path-style 开关字段
    private boolean pathStyleAccess;

    // MyBatis Mapper：读写 topic_file 表（文件台账），dedup 与共享都靠它
    private final TopicFileMapper topicFileMapper;

    // S3 客户端：@PostConstruct 的 init() 里构造；构造前为 null，构造后整进程复用
    private S3Client s3;

    // 构造器注入 Mapper；Spring 单例 Bean 构造时自动传入，final 字段保证构造后不变
    public FileStorageService(TopicFileMapper topicFileMapper) {
        // 保存文件台账 Mapper 引用，供 store / shareToSubTopic 使用
        this.topicFileMapper = topicFileMapper;
    // 构造器的右花括号
    }

    /** 启动时初始化 S3Client + 确保桶可用。 */
    // @PostConstruct：所有 @Value 注入完成后执行一次，此时配置才可用
    @PostConstruct
    // 初始化入口：构造 S3 客户端，并探测/创建桶
    public void init() {
        // 1) 构造 S3Client（支持 LocalStack / MinIO / AWS）
        // 用建造者模式组装客户端；endpoint / region / 凭证 / 寻址风格四个要素缺一不可
        this.s3 = S3Client.builder()
                // 把请求地址指向自建/模拟的 S3，而不是官方 AWS 域名
                .endpointOverride(URI.create(s3Endpoint))
                // S3 签名 V4 必须带 region，MinIO 不校验值但字段不能空
                .region(Region.of(s3Region))
                // 凭证提供者：用配置文件里的静态 AK/SK 签名每个请求
                .credentialsProvider(StaticCredentialsProvider.create(
                        // 把 AK/SK 包成 AWS 凭证对象；生产建议换成 IAM 角色或 STS
                        AwsBasicCredentials.create(s3AccessKey, s3SecretKey)))
                // 寻址风格：true = http://host/bucket/key（MinIO 必须），false = bucket.host/key（AWS 默认）
                .forcePathStyle(pathStyleAccess)
                // 建造完成，得到线程安全的 S3 客户端
                .build();
        // 2) 检查桶是否存在；不存在则创建（兜底，正常情况 s3-init.sh 已建好）
        // try 包住探测，桶不存在时 SDK 会抛专用异常，由下面的 catch 分支接住
        try {
            // HEAD 请求探测桶；桶不存在时 SDK 抛 NoSuchBucketException（比 404 更精确）
            s3.headBucket(HeadBucketRequest.builder().bucket(s3Bucket).build());
            // 桶已就绪，记录 info 便于确认配置的桶名正确
            log.info("[FileStorageService] S3 桶已存在：{}", s3Bucket);
        // 捕获"桶不存在"这一种明确情况，进入自动建桶分支
        } catch (NoSuchBucketException e) {
            // 桶不存在不算致命错误，先尝试创建，失败再降级
            log.warn("[FileStorageService] S3 桶不存在，尝试创建：{}", s3Bucket);
            // 建桶本身也可能失败（权限不足/网络问题），单独 try 一层
            try {
                // 调用建桶接口；桶名需全局唯一且符合 S3 命名规则
                s3.createBucket(b -> b.bucket(s3Bucket));
                // 建桶成功，后续 putObject 才有地方落数据
                log.info("[FileStorageService] S3 桶已创建：{}", s3Bucket);
            // 建桶失败（如 AK 无 CreateBucket 权限）只记错误，不让应用起不来
            } catch (S3Exception ce) {
                // 这里吞掉异常是有意的：启动不阻断，但真正上传时 store() 会再抛错暴露问题
                log.error("[FileStorageService] 创建 S3 桶失败：{}", ce.getMessage());
            // 建桶 try/catch 的右花括号
            }
        // 桶不存在 catch 分支的右花括号
        // 其他 S3 异常（网络不通、凭证错误、端点写错）统一兜底
        } catch (S3Exception e) {
            // 启动阶段只告警：S3 可能稍后才可用，读写失败会在具体业务调用点抛给前端
            log.warn("[FileStorageService] headBucket 失败（{}），继续运行", e.getMessage());
        // 通用 S3 异常 catch 分支的右花括号
        }
        // 输出最终生效的配置，排查"文件到底传到哪个桶"时先看这行
        log.info("[FileStorageService] S3 初始化完成：endpoint={} bucket={}", s3Endpoint, s3Bucket);
    // init 方法的右花括号
    }

    /**
     * 存文件 + 写 topic_file 映射 + dedup（升级：支持 sub_topic_id 归属 + share_key 回填）。
     *
     * @param topicId     主题 id
     * @param filename    原始文件名（用户上传的）
     * @param content     字节内容
     * @param subTopicId  子主题 id（NULL = 主题全部）
     * @return TopicFile（含 id / storage_path（S3 object key） / status='pending'）
     */
    // 上传主入口：先算指纹做去重，再存 S3，最后落台账；三步顺序不能反
    public TopicFile store(String topicId, String subTopicId, String filename, byte[] content) {
        // 1) 安全文件名（剥路径 + 替换非法字符，防止路径穿越/非法 object key）
        // 清洗用户文件名：去掉目录部分并把特殊字符换成下划线，防止写出桶外的 key
        String safeName = sanitize(filename);
        // 2) 算 sha256（内容指纹，dedup 与 share_key 的基础）
        // 对完整字节算摘要；同内容必然同摘要，是"不重复抽取"的判定依据
        String hash = sha256Hex(content);
        // 3) share_key：= hash 前 32 hex（短指纹，跨主题共享时用做匹配键）
        // 截短是为了索引更短，同时保留足够区分度；跨主题共享靠它对齐同一份文件
        String shareKey = hash.substring(0, Math.min(32, hash.length()));
        // 4) dedup：同 topic + 同子主题 + 相同 share_key 已存在 → 直接返回旧记录
        // 先做一次轻量 count 查询，命中才去取列表，避免每次都加载整批文件
        int exists = topicFileMapper.existsByDedupKey(topicId, subTopicId, shareKey);
        // 只有确实命中才走"复用旧记录"的逻辑，否则继续正常上传
        if (exists > 0) {
            // 查出来返第一条 dedup 命中记录（status 取最新更新的那条）
            // 取该主题+子主题下的全部文件行，再在内存里挑 share_key 相同的那条
            List<TopicFile> same = topicFileMapper.selectByTopicAndSubTopic(topicId, subTopicId);
            // 逐条比对：同一主题下可能存了多份不同文件，不能只看条数
            for (TopicFile old : same) {
                // share_key 相等 = 同一份内容，直接复用旧行，跳过 S3 上传与插表
                if (shareKey.equals(old.getShareKey())) {
                    // 记录去重命中，方便核对"为什么这次没新增文件"
                    log.info("[FileStorageService] dedup：文件已存在 id={} shareKey={}", old.getId(), shareKey);
                    // 返回已有记录：调用方拿到的是同一 fileId，后续抽取不会重复跑
                    return old;
                // 短指纹相等判断 if 的右花括号
                }
            // 遍历同主题文件 for 的右花括号
            }
        // 去重命中 if 的右花括号
        }
        // 5) 拼 S3 object key：{topicId}/{yyyyMM}/{uuid}_{safeName}
        //    月份分桶便于生命周期管理；UUID 前缀防同名覆盖
        // 取当前年月作为二级前缀，方便以后按月份批量清理或迁移
        String yyyymm = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        // 最终 object key：主题隔离 + 月份分桶 + 随机前缀 + 安全文件名
        String objectKey = topicId + "/" + yyyymm + "/" + UUID.randomUUID() + "_" + safeName;
        // 6) 上传到 S3
        // 上传失败必须让整个 store 失败，否则台账会指向不存在的对象
        try {
            // putObject：把字节整体写成一个对象；bucket + key 决定最终位置
            s3.putObject(PutObjectRequest.builder()
                            // 目标桶：所有主题共用一个桶，用 key 前缀隔离
                            .bucket(s3Bucket)
                            // 目标对象键：即后面写进 topic_file.storage_path 的值
                            .key(objectKey)
                            // 统一按二进制流存，下载时再按文件扩展名判断真实类型
                            .contentType("application/octet-stream")
                            // 请求参数组装完毕
                            .build(),
                    // 请求体：整块字节一次读入内存再发送，大文件场景应改流式上传
                    RequestBody.fromBytes(content));
        // 捕获 S3 上传异常（网络中断、桶不存在、权限不足、配额超限等）
        } catch (S3Exception e) {
            // 上传失败必须抛：不能出现"S3 没存上但 topic_file 有行"的悬空记录
            log.error("[FileStorageService] S3 上传失败：{}", e.getMessage());
            // 包装成运行时异常上抛，调用方据此把上传请求判失败，事务/状态不会继续推进
            throw new RuntimeException("S3 上传失败: " + e.getMessage(), e);
        // 上传 try/catch 的右花括号
        }
        // 7) 写 topic_file
        // 字节已经安全落到 S3，下面才允许写台账；顺序反了会留下指向空对象的脏行
        TopicFile tf = new TopicFile();
        // 主键：24 位短 id（去连字符后截断），比 UUID 全串短，报表/URL 更好看
        tf.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        // 归属主题：问答时按它做主题过滤
        tf.setTopicId(topicId);
        // 归属子主题：null 表示这份文件属于整个主题
        tf.setSubTopicId(subTopicId);
        // 存清洗后的文件名（与 object key 尾部一致，避免展示名与存储名对不上）
        tf.setFilename(safeName);
        // 存 S3 object key；读取时直接拿它 getObject，不要再拼任何本地路径
        tf.setStoragePath(objectKey);
        // 存 sha256 全文指纹，后续可用于完整性校验或更强的去重
        tf.setContentHash(hash);
        // 存短指纹，跨主题共享时用它匹配"同一份文件"
        tf.setShareKey(shareKey);
        // 初始 chunks 数为 0，抽取完成后由 IngestService 回填真实段落数
        tf.setChunksCount(0);
        // 状态 pending：表示已上传待抽取，前端据此显示"排队中"
        tf.setStatus("pending");
        // 上传时间：用 UTC Instant，避免多时区部署时时间错乱
        tf.setUploadedAt(Instant.now());
        // 更新时间与上传时间一致，后续每次状态变更都会刷新它
        tf.setUpdatedAt(Instant.now());
        // 插入台账行；失败会抛异常，让调用方知道文件虽已上传但未被登记
        topicFileMapper.insert(tf);
        // 记录落库结果与字节数，便于对照"上传大小是否符合预期"
        log.info("[FileStorageService] 存文件到 S3：{} ({} bytes) shareKey={}",
                // 日志参数：object key、字节数、短指纹
                objectKey, content.length, shareKey);
        // 返回完整台账对象，调用方拿 id 去创建抽取任务
        return tf;
    // store 方法的右花括号
    }

    /**
     * 兼容旧签名（subTopicId = null）。保留不让老调用方挂掉。
     */
    // 旧版三参重载：子主题传 null，等价于"文件属于整个主题"
    public TopicFile store(String topicId, String filename, byte[] content) {
        // 直接委托四参版本，避免两份上传逻辑各自演化
        return store(topicId, null, filename, content);
    // 三参重载的右花括号
    }

    /**
     * shareToSubTopic —— 跨主题 / 跨子主题共享一份文件（不重复抽取，不重复存 MinIO）。
     *
     * 场景：用户上传过一份 "妃子笑.md" 到 topic A 的 sub-topic g03。
     *       现在想在 topic B 的 sub-topic g05 也用它。
     *
     * 行为：
     *   - 不再写 MinIO（字节已在第一个主题存储里；用原 storagePath + content_hash 复用）
     *   - 也不再调 LightRAG（Neo4j + LightRAG 已包含这份文件的全图数据；仅做引用即可）
     *   - 只在 topic_file 插一条新行：指向同一 storagePath + 同一 share_key
     *
     * @param fileId        原始文件记录 id（任意 topic_file.id，用于找原 storagePath + share_key）
     * @param newTopicId    新归属主题
     * @param newSubTopicId 新归属子主题（NULL = 主题全部）
     * @return 新插的 TopicFile 记录；share_key 已存在同位置则返 null（不重复插）
     */
    // 共享入口：只复制台账引用，不复制字节、不触发重新抽取
    public TopicFile shareToSubTopic(String fileId, String newTopicId, String newSubTopicId) {
        // 1) 拿原始记录
        // 先按 id 取出被共享的那行，后面所有字段都从它复制
        TopicFile orig = topicFileMapper.selectById(fileId);
        // 源记录不存在说明 fileId 传错或已被删除，无法推导 storagePath，立刻失败
        if (orig == null) {
            // 抛非法参数异常：属于调用方输入错误，由全局异常处理转 4xx
            throw new IllegalArgumentException("fileId 不存在: " + fileId);
        // 源记录为空判断 if 的右花括号
        }
        // 取源记录的短指纹；新行沿用同一个值，问答过滤才能把它认成同一份文档
        String shareKey = orig.getShareKey();
        // 老数据可能没回填 share_key，需要从 content_hash 兜底推导
        if (shareKey == null || shareKey.isBlank()) {
            // 兜底：旧数据没回填 share_key → 从 content_hash 现算前 32 位
            // content_hash 也可能为空；为空时 shareKey 保持 null，去重查询会自然落空
            shareKey = orig.getContentHash() == null ? null : orig.getContentHash().substring(0, Math.min(32, orig.getContentHash().length()));
        // 短指纹兜底 if 的右花括号
        }
        // 2) 去重检查（新位置已有同 share_key → 不重复插，返回 null 由调用方提示"已分享"）
        // 按目标主题 + 目标子主题 + 短指纹查一次，防止同一文件在同一位置被插两行
        int exists = topicFileMapper.existsByDedupKey(newTopicId, newSubTopicId, shareKey);
        // 已存在就到此为止，既不重复插行也不报错
        if (exists > 0) {
            // 记录"重复分享"便于前端/日志核对，不算异常
            log.info("[FileStorageService] shareToSubTopic 已分享过 topic={} sub={} shareKey={}",
                    // 日志参数：目标主题、目标子主题、命中的短指纹
                    newTopicId, newSubTopicId, shareKey);
            // 返回 null 是约定：调用方据此提示"该文件已在目标位置"
            return null;
        // 重复分享判断 if 的右花括号
        }
        // 3) 插新行（指向同一 storagePath / shareKey）—— 纯引用，零拷贝
        // 新建台账对象，字节仍在原对象上，这里只写"新主题也拥有它"
        TopicFile tf = new TopicFile();
        // 新行必须有独立主键，否则会和源行冲突
        tf.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        // 目标主题：共享后该主题的问答能检索到这份内容
        tf.setTopicId(newTopicId);
        // 目标子主题：null 表示挂在整个主题下
        tf.setSubTopicId(newSubTopicId);
        // 文件名沿用源记录，前端展示保持一致
        tf.setFilename(orig.getFilename());
        // 复用同一个 S3 object key：不重复占存储，也不会产生第二份抽取
        tf.setStoragePath(orig.getStoragePath());
        // 内容指纹沿用源记录，保证内容级去重仍然成立
        tf.setContentHash(orig.getContentHash());
        // 短指纹沿用（可能是上面兜底算出来的值）
        tf.setShareKey(shareKey);
        // 段落数直接复制：引用不重新抽取，不能写成 0 否则统计会少算
        tf.setChunksCount(orig.getChunksCount());
        // 状态跟源记录对齐（通常已是 extracted），避免前端显示成待抽取
        tf.setStatus(orig.getStatus());
        // 共享（新增引用）的时间
        tf.setUploadedAt(Instant.now());
        // 行更新时间
        tf.setUpdatedAt(Instant.now());
        // 插入新台账行；自此目标主题也能看到并使用这份文件
        topicFileMapper.insert(tf);
        // 记录共享结果，便于追溯"哪个文件被分享到哪个主题"
        log.info("[FileStorageService] shareToSubTopic OK fileId={} → topic={} sub={}",
                // 日志参数：源文件 id、目标主题、目标子主题
                fileId, newTopicId, newSubTopicId);
        // 返回新行，调用方可用它的 id 做后续展示或再次共享
        return tf;
    // shareToSubTopic 方法的右花括号
    }

    /**
     * 读文件字节（IngestService 抽取时用）。
     *
     * @param storagePath S3 object key（topic_file.storage_path 字段）
     */
    // 读取入口：抽取前把对象字节取回内存，再转给 LightRAG
    public byte[] read(String storagePath) {
        // 读失败必须上抛：抽取流程要据此把文件标记为 failed，而不是拿空内容硬跑
        try {
            // GET object：SDK 返回流式 ResponseInputStream（不读完不会占满内存，但这里一次读完）
            // 请求只需要桶名 + object key，二者都来自台账，不接受外部拼接的路径
            ResponseInputStream<GetObjectResponse> in = s3.getObject(GetObjectRequest.builder()
                    // 桶名：与写入时同一个桶
                    .bucket(s3Bucket)
                    // object key：台账里的 storage_path 原值
                    .key(storagePath)
                    // 组装请求
                    .build());
            // 全量读入内存（抽取场景文件通常 < 几十 MB 可接受），读完即关闭流
            return in.readAllBytes();
        // S3 层面的错误：key 不存在（404）、无权限（403）、网络中断等
        } catch (S3Exception e) {
            // 404（key 不存在）/ 403 等：包成 RuntimeException 上抛，抽取任务标记失败
            throw new RuntimeException("从 S3 读文件失败: " + storagePath + " (" + e.getMessage() + ")", e);
        // S3 异常 catch 分支的右花括号
        // 非 S3 异常（IO 中断、流读取失败）也要统一成运行时异常，避免调用方到处 catch 受检异常
        } catch (Exception e) {
            // 保留原始异常链，排障时能看到根因
            throw new RuntimeException("读文件失败: " + storagePath, e);
        // 兜底 catch 分支的右花括号
        }
    // read 方法的右花括号
    }

    /**
     * 存一份"人工订正后的 Markdown"（F4），返回它的 object key。
     *
     * <p>与 {@link #store} 的区别：{@code store} 插一行台账（一个新的文件
     * 记录），本方法**只放字节、不插行** —— 订正内容是"这份已上传文件的
     * 附属产物"，它的台账指针写在 {@code topic_file.markdown_path} 上。
     *
     * <p>对象 key 固定以 {@code .md} 结尾：抽取链路会把这份字节按 Markdown
     * 交给 LightRAG（native 引擎），标题层级 / 表格 / 公式都还在，是最保真的
     * 入队路径；而 {@code .md} 后缀也是 LightRAG 路由规则识别 native 引擎的
     * 依据。
     *
     * @param topicId  主题 id（key 前缀，做主题隔离）
     * @param baseName 原始文件名（不含扩展名，用作订正稿的文件名主干）
     * @param markdown 订正后的 Markdown 文本（UTF-8）
     * @return object key（写进 topic_file.markdown_path）
     */
    // 私有方法：写订正稿到 S3，返回 object key
    public String storeCorrectedMarkdown(String topicId, String baseName, String markdown) {
        // 空内容没有意义：调用方应在上传前就拦掉
        if (markdown == null || markdown.isBlank()) {
            // 抛运行时异常：调用方据此判定"没有订正内容"，走原始文件路径
            throw new IllegalArgumentException("订正后的 Markdown 内容为空");
        }
        // 文件名主干清洗（复用 store 的同一套规则）+ 固定 .md 后缀
        String stem = sanitize(baseName == null || baseName.isBlank() ? "document" : baseName);
        // 去掉原扩展名：原名可能是 "教材.pdf"，订正稿叫 "教材.md"
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        // 月份分桶 + UUID 前缀，与 store 的 key 结构保持一致（便于清理策略统一）
        String yyyymm = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        // 最终 key：主题隔离 + 月份分桶 + 随机前缀 + "<原名>.md"
        String objectKey = topicId + "/" + yyyymm + "/" + UUID.randomUUID() + "_" + stem + ".md";
        // 上传失败必须抛：台账指向不存在的对象比上传失败更糟
        try {
            // putObject：把订正稿整体写成一个对象
            s3.putObject(PutObjectRequest.builder()
                    // 目标桶：与原件同一个桶
                    .bucket(s3Bucket)
                    // 目标对象键
                    .key(objectKey)
                    // 统一按二进制流存，下载时按扩展名判断真实类型
                    .contentType("application/octet-stream")
                    // 请求参数组装完毕
                    .build(),
                    // 请求体：UTF-8 字节
                    RequestBody.fromBytes(markdown.getBytes(StandardCharsets.UTF_8)));
        // 捕获 S3 上传异常（网络中断、桶不存在、权限不足、配额超限等）
        } catch (S3Exception e) {
            // 上传失败必须抛：不能出现"订正稿没存上但台账写了 key"的悬空记录
            log.error("[FileStorageService] 订正稿 S3 上传失败：{}", e.getMessage());
            // 包装成运行时异常上抛，调用方据此把上传请求判失败
            throw new RuntimeException("S3 上传失败: " + e.getMessage(), e);
        // catch 块结束
        }
        // 记录落库结果与字节数，便于对照
        log.info("[FileStorageService] 存人工订正 Markdown：{} ({} bytes)",
                // 日志参数：object key、字节数
                objectKey, markdown.getBytes(StandardCharsets.UTF_8).length);
        // 返回 object key
        return objectKey;
    // storeCorrectedMarkdown 方法的右花括号
    }

    /** 暴露 S3 客户端（导入原文等场景需要"只放字节不插行"）。 */
    // 直接返回客户端，供少数只写对象、不写台账的场景使用
    public S3Client getS3() { return s3; }

    /** 暴露当前 bucket 名。 */
    // 返回配置的桶名，调用方拼 object key 或做健康检查时用
    public String getBucket() { return s3Bucket; }

    /**
     * 算 sha256 hex。
     */
    // 静态工具：对任意字节算 SHA-256 十六进制串，用于内容指纹
    public static String sha256Hex(byte[] data) {
        // 摘要算法在 JDK 内置，正常不会失败，但仍需处理受检异常
        try {
            // JCA 标准摘要 API：SHA-256 无碰撞需求场景够用（dedup 指纹）
            // 每次调用新建实例，避免多线程共享 MessageDigest 造成状态串扰
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            // 一次性喂入全部字节并得到 32 字节摘要
            byte[] hash = md.digest(data);
            // 用 StringBuilder 逐字节拼十六进制字符串
            StringBuilder sb = new StringBuilder();
            // 每字节转两位 hex（%02x 保证前导零，且避免 byte 符号位扩展出错）
            for (byte b : hash) sb.append(String.format("%02x", b));
            // 得到 64 位小写十六进制指纹
            return sb.toString();
        // NoSuchAlgorithmException 理论上不会发生（SHA-256 是 JDK 内置算法）
        } catch (Exception e) {
            // 包装成运行时异常；宁可上传失败，也不要拿空指纹继续去重
            throw new RuntimeException(e);
        // 摘要 try/catch 的右花括号
        }
    // sha256Hex 方法的右花括号
    }

    /** 文件名安全过滤。 */
    // 工具方法：把用户文件名变成可安全放进 object key 的名字
    private static String sanitize(String name) {
        // 空文件名给个占位名，避免生成以 "_" 结尾的怪异 object key
        if (name == null || name.isBlank()) return "unnamed";
        // 去掉路径部分（只留 basename，防 " ../../etc/passwd" 类路径穿越）
        // 同时找两种分隔符：浏览器可能传 Windows 反斜杠或 Unix 正斜杠
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        // 有分隔符就取最后一段；没有则整个名字就是 basename
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        // 替换不安全字符为 _（SAFE_NAME 正则取反匹配：字母/数字/中文/./_/- 之外全部替换）
        String safe = SAFE_NAME.matcher(base).replaceAll("_");
        // 清洗后可能全被替换成下划线或为空，兜底成 unnamed
        if (safe.isBlank()) safe = "unnamed";
        // 限制 200 字符（防超长文件名撑爆 MySQL 列/URL）
        // 超长就截断，保证列宽与 object key 长度都在可控范围
        return safe.length() > 200 ? safe.substring(0, 200) : safe;
    // sanitize 方法的右花括号
    }
// 类的右花括号
}
