package com.lightrag.v4.storage;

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

import com.lightrag.v4.domain.TopicFile;
import com.lightrag.v4.repository.mapper.TopicFileMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * 对象存储（S3 兼容）：文件 → S3 bucket + topic_file 映射。
 *
 * 设计：单 LightRAG 方案下，本类 = 文件权威管理方。
 *        文件按 "{topicId}/{yyyyMM}/{uuid}_{safeName}" 组织到 S3 object key。
 */
@Component
public class FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);

    /** 文件名过滤：只保留字母/数字/中文/点/下划线/连字符。 */
    private static final java.util.regex.Pattern SAFE_NAME =
            java.util.regex.Pattern.compile("[^\\w\\u4e00-\\u9fa5.\\-]");

    // ===== S3 配置（从 application.yml / application-prod.yml 注入）=====
    @Value("${lightrag.s3.endpoint:http://127.0.0.1:9000}")
    private String s3Endpoint;

    @Value("${lightrag.s3.region:us-east-1}")
    private String s3Region;

    @Value("${lightrag.s3.access-key:lightrag}")
    private String s3AccessKey;

    @Value("${lightrag.s3.secret-key:LightRAG2026v4s3}")
    private String s3SecretKey;

    @Value("${lightrag.s3.bucket:lightrag-v4}")
    private String s3Bucket;

    @Value("${lightrag.s3.path-style-access:true}")
    private boolean pathStyleAccess;

    private final TopicFileMapper topicFileMapper;
    private S3Client s3;

    public FileStorageService(TopicFileMapper topicFileMapper) {
        this.topicFileMapper = topicFileMapper;
    }

    /** 启动时初始化 S3Client + 确保桶可用。 */
    @PostConstruct
    public void init() {
        // 1) 构造 S3Client（支持 LocalStack / MinIO / AWS）
        this.s3 = S3Client.builder()
                .endpointOverride(URI.create(s3Endpoint))
                .region(Region.of(s3Region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(s3AccessKey, s3SecretKey)))
                .forcePathStyle(pathStyleAccess)
                .build();
        // 2) 检查桶是否存在；不存在则创建（兜底，正常情况 v4-s3-init.sh 已建好）
        try {
            s3.headBucket(HeadBucketRequest.builder().bucket(s3Bucket).build());
            log.info("[FileStorageService] S3 桶已存在：{}", s3Bucket);
        } catch (NoSuchBucketException e) {
            log.warn("[FileStorageService] S3 桶不存在，尝试创建：{}", s3Bucket);
            try {
                s3.createBucket(b -> b.bucket(s3Bucket));
                log.info("[FileStorageService] S3 桶已创建：{}", s3Bucket);
            } catch (S3Exception ce) {
                log.error("[FileStorageService] 创建 S3 桶失败：{}", ce.getMessage());
            }
        } catch (S3Exception e) {
            log.warn("[FileStorageService] headBucket 失败（{}），继续运行", e.getMessage());
        }
        log.info("[FileStorageService] S3 初始化完成：endpoint={} bucket={}", s3Endpoint, s3Bucket);
    }

    /**
     * 存文件 + 写 topic_file 映射 + dedup（V4 升级：支持 sub_topic_id 归属 + share_key 回填）。
     *
     * @param topicId     主题 id
     * @param filename    原始文件名（用户上传的）
     * @param content     字节内容
     * @param subTopicId  子主题 id（NULL = 主题全部）
     * @return TopicFile（含 id / storage_path（S3 object key） / status='pending'）
     */
    public TopicFile store(String topicId, String subTopicId, String filename, byte[] content) {
        // 1) 安全文件名
        String safeName = sanitize(filename);
        // 2) 算 sha256
        String hash = sha256Hex(content);
        // 3) share_key：= hash 前 32 hex
        String shareKey = hash.substring(0, Math.min(32, hash.length()));
        // 4) dedup：同 topic + 同子主题 + 相同 share_key 已存在 → 直接返回旧记录
        int exists = topicFileMapper.existsByDedupKey(topicId, subTopicId, shareKey);
        if (exists > 0) {
            // 查出来返第一条 dedup 命中记录（status 取最新更新的那条）
            List<TopicFile> same = topicFileMapper.selectByTopicAndSubTopic(topicId, subTopicId);
            for (TopicFile old : same) {
                if (shareKey.equals(old.getShareKey())) {
                    log.info("[FileStorageService] dedup：文件已存在 id={} shareKey={}", old.getId(), shareKey);
                    return old;
                }
            }
        }
        // 5) 拼 S3 object key：{topicId}/{yyyyMM}/{uuid}_{safeName}
        String yyyymm = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        String objectKey = topicId + "/" + yyyymm + "/" + UUID.randomUUID() + "_" + safeName;
        // 6) 上传到 S3
        try {
            s3.putObject(PutObjectRequest.builder()
                            .bucket(s3Bucket)
                            .key(objectKey)
                            .contentType("application/octet-stream")
                            .build(),
                    RequestBody.fromBytes(content));
        } catch (S3Exception e) {
            log.error("[FileStorageService] S3 上传失败：{}", e.getMessage());
            throw new RuntimeException("S3 上传失败: " + e.getMessage(), e);
        }
        // 7) 写 topic_file
        TopicFile tf = new TopicFile();
        tf.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        tf.setTopicId(topicId);
        tf.setSubTopicId(subTopicId);
        tf.setFilename(safeName);
        tf.setStoragePath(objectKey);
        tf.setContentHash(hash);
        tf.setShareKey(shareKey);
        tf.setChunksCount(0);
        tf.setStatus("pending");
        tf.setUploadedAt(Instant.now());
        tf.setUpdatedAt(Instant.now());
        topicFileMapper.insert(tf);
        log.info("[FileStorageService] 存文件到 S3：{} ({} bytes) shareKey={}",
                objectKey, content.length, shareKey);
        return tf;
    }

    /**
     * 兼容旧签名（subTopicId = null）。保留不让老调用方挂掉。
     */
    public TopicFile store(String topicId, String filename, byte[] content) {
        return store(topicId, null, filename, content);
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
    public TopicFile shareToSubTopic(String fileId, String newTopicId, String newSubTopicId) {
        // 1) 拿原始记录
        TopicFile orig = topicFileMapper.selectById(fileId);
        if (orig == null) {
            throw new IllegalArgumentException("fileId 不存在: " + fileId);
        }
        String shareKey = orig.getShareKey();
        if (shareKey == null || shareKey.isBlank()) {
            // 兜底：旧数据没回填 share_key
            shareKey = orig.getContentHash() == null ? null : orig.getContentHash().substring(0, Math.min(32, orig.getContentHash().length()));
        }
        // 2) 去重检查
        int exists = topicFileMapper.existsByDedupKey(newTopicId, newSubTopicId, shareKey);
        if (exists > 0) {
            log.info("[FileStorageService] shareToSubTopic 已分享过 topic={} sub={} shareKey={}",
                    newTopicId, newSubTopicId, shareKey);
            return null;
        }
        // 3) 插新行（指向同一 storagePath / shareKey）
        TopicFile tf = new TopicFile();
        tf.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        tf.setTopicId(newTopicId);
        tf.setSubTopicId(newSubTopicId);
        tf.setFilename(orig.getFilename());
        tf.setStoragePath(orig.getStoragePath());   // 复用 MinIO object key
        tf.setContentHash(orig.getContentHash());
        tf.setShareKey(shareKey);
        tf.setChunksCount(orig.getChunksCount());   // 引用不重新抽取，复用 chunks_count
        tf.setStatus(orig.getStatus());             // 状态跟原始对齐（通常 extracted）
        tf.setUploadedAt(Instant.now());
        tf.setUpdatedAt(Instant.now());
        topicFileMapper.insert(tf);
        log.info("[FileStorageService] shareToSubTopic OK fileId={} → topic={} sub={}",
                fileId, newTopicId, newSubTopicId);
        return tf;
    }

    /**
     * 读文件字节（IngestService 抽取时用）。
     *
     * @param storagePath S3 object key（topic_file.storage_path 字段）
     */
    public byte[] read(String storagePath) {
        try {
            ResponseInputStream<GetObjectResponse> in = s3.getObject(GetObjectRequest.builder()
                    .bucket(s3Bucket)
                    .key(storagePath)
                    .build());
            return in.readAllBytes();
        } catch (S3Exception e) {
            throw new RuntimeException("从 S3 读文件失败: " + storagePath + " (" + e.getMessage() + ")", e);
        } catch (Exception e) {
            throw new RuntimeException("读文件失败: " + storagePath, e);
        }
    }

    /** 暴露 S3 客户端（导入原文等场景需要"只放字节不插行"）。 */
    public S3Client getS3() { return s3; }

    /** 暴露当前 bucket 名。 */
    public String getBucket() { return s3Bucket; }

    /**
     * 算 sha256 hex。
     */
    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 文件名安全过滤。 */
    private static String sanitize(String name) {
        if (name == null || name.isBlank()) return "unnamed";
        // 去掉路径部分
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        // 替换不安全字符为 _
        String safe = SAFE_NAME.matcher(base).replaceAll("_");
        if (safe.isBlank()) safe = "unnamed";
        // 限制 200 字符
        return safe.length() > 200 ? safe.substring(0, 200) : safe;
    }
}