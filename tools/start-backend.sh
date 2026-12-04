#!/bin/bash
# 启动 MoLan 后端（21160，context-path=/api）
set -a
. ~/.student-env
set +a

export SERVER_PORT="${STUDENT_BACKEND_PORT:-21160}"
export SERVER_CONTEXT_PATH=/api

export MYSQL_HOST=127.0.0.1
export MYSQL_PORT=3306
export MYSQL_DATABASE="$STUDENT_DB_NAME"
export MYSQL_USERNAME="$STUDENT_DB_USER"
export MYSQL_PASSWORD="$STUDENT_DB_PASSWORD"

export MONGODB_HOST=127.0.0.1
export MONGODB_PORT=27017
export MONGODB_DATABASE="$STUDENT_MONGODB_DB"
export MONGODB_USERNAME="$STUDENT_MONGODB_USER"
export MONGODB_PASSWORD="$STUDENT_MONGODB_PASSWORD"
export MONGODB_AUTH_DATABASE="$STUDENT_MONGODB_DB"

export REDIS_HOST=127.0.0.1
export REDIS_PORT=6379
export REDIS_USERNAME="$STUDENT_REDIS_USER"
export REDIS_PASSWORD="$STUDENT_REDIS_PASSWORD"
export REDIS_KEY_PREFIX="${STUDENT_REDIS_KEY_PREFIX:-xpb:}"

export MILVUS_URI="http://127.0.0.1:19530"
export MILVUS_USERNAME="$STUDENT_MILVUS_USER"
export MILVUS_PASSWORD="$STUDENT_MILVUS_PASSWORD"
export MILVUS_DATABASE="$STUDENT_MILVUS_DB"

# JWT 密钥：必须由环境变量提供（>=32 字节且非占位值），持久化到本地文件避免每次重启变化
JWT_FILE="$HOME/.molan/jwt_secret"
if [ ! -s "$JWT_FILE" ]; then
  mkdir -p "$(dirname "$JWT_FILE")"
  openssl rand -base64 48 > "$JWT_FILE"
  chmod 600 "$JWT_FILE"
fi
export JWT_SECRET="$(cat "$JWT_FILE")"

cd /home/xingpengbo/projects/MoLan/backend
exec mvn -q spring-boot:run
