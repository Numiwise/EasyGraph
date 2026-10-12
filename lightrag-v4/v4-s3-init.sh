#!/usr/bin/env bash
# v4-s3-init.sh
# LocalStack 启动后自动调用：建好 lightrag-v4 文件桶。
# 该脚本挂载到 /etc/localstack/init/ready.d/，会在 health=ready 时自动跑。

BUCKET_NAME=${LIGHTRAG_S3_BUCKET:-lightrag-v4}
REGION=${AWS_DEFAULT_REGION:-us-east-1}

echo "[v4-s3-init] create bucket: ${BUCKET_NAME} in ${REGION}"

awslocal s3api create-bucket \
    --bucket "${BUCKET_NAME}" \
    --region "${REGION}" \
    --create-bucket-configuration LocationConstraint="${REGION}" \
    2>/dev/null || echo "[v4-s3-init] bucket ${BUCKET_NAME} already exists"

echo "[v4-s3-init] list buckets:"
awslocal s3api list-buckets