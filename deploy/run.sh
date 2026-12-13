#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p .run .cache/model
export UV_CACHE_DIR="$PWD/.cache/cu"
if [[ "$(uname)" = Darwin && -z "${DOCKER_CONTEXT:-}" ]] && command -v colima >/dev/null; then
    export DOCKER_CONTEXT=colima-codetrace
    if [[ "${1:-}" = up || "${1:-}" = prepare ]]; then
        docker info >/dev/null 2>&1 || colima start codetrace --cpu 4 --memory 5 --disk 20 --activate=false
    fi
fi
if [[ -z "${STACK:-}" ]]; then
    docker_arch=$(docker info --format '{{.Architecture}}' 2>/dev/null || uname -m)
    if [[ "$(uname)" = Darwin && "$docker_arch" =~ ^(aarch64|arm64)$ ]]; then
        STACK=local
    else
        STACK=standard
    fi
fi
if [[ "$STACK" != local && "$STACK" != standard ]]; then echo "STACK=local 或 standard"; exit 2; fi
dc=(docker compose)
if command -v docker-compose >/dev/null; then dc=(docker-compose); fi
dc+=(-f deploy/compose.yaml)
if [[ -f .env ]]; then dc+=(--env-file "$PWD/.env"); fi
if [[ "$STACK" = local ]]; then dc+=(-f deploy/local.yaml); fi

sha256_check() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum -c -
    else
        shasum -a 256 -c -
    fi
}
download() {
    local hash=$1 file=$2 url=$3
    if echo "$hash  $file" | sha256_check >/dev/null 2>&1; then return; fi
    curl --fail --location --max-time 150 --retry 2 "$url" -o "$file.part"
    echo "$hash  $file.part" | sha256_check
    mv "$file.part" "$file"
}
prepare() {
    if [[ "$(uname)" = Darwin ]]; then export JAVA_HOME="$(/usr/libexec/java_home -v 21)"; fi
    if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
    if [[ ! -x .venv/bin/python ]]; then uv venv --python 3.12 .venv; fi
    local index=${CT_PYPI:-https://mirrors.aliyun.com/pypi/simple}
    uv pip install --index-url "$index" --python .venv/bin/python -r platform/requirements.txt
    local mv=.cache/apache-maven-3.9.11/bin/mvn
    if [[ ! -x "$mv" ]]; then
        download 4b7195b6a4f5c81af4c0212677a32ee8143643401bc6e1e8412e6b06ea82beac .cache/maven.tar.gz "https://maven.aliyun.com/repository/central/org/apache/maven/apache-maven/3.9.11/apache-maven-3.9.11-bin.tar.gz"
        tar -xzf .cache/maven.tar.gz -C .cache
    fi
    "$mv" -s deploy/maven.xml -f lab/pom.xml -B -ntp package
    .venv/bin/python lab/releases.py
    npm --prefix web ci --no-audit --no-fund --cache "$PWD/.cache/cnpm"
    npm --prefix web run build
    local src=${CT_MODEL_SOURCE:-https://hf-mirror.com}/Xenova/bge-small-zh-v1.5/resolve/75c43b069aac4d136ba6bc1122f995fedcfd2781
    download 48cea5d44424912a6fd1ea647bf4fe50b55ab8b1e5879c3275f80e339e8fae26 .cache/model/tokenizer.json "$src/tokenizer.json"
    download 15b717c382bcb518ba457b93ea6850ede7f4f1cd8937454aa06972366cd19bcc .cache/model/model_quantized.onnx "$src/onnx/model_quantized.onnx"
    if [[ "$STACK" = local ]]; then
        [[ "$(docker info --format '{{.Architecture}}')" =~ ^(aarch64|arm64)$ ]] || { echo "使用 make demo-up STACK=standard"; exit 1; }
        uv pip install --index-url "$index" --target .cache/linux --python-version 3.12 --python-platform aarch64-manylinux_2_28 --only-binary=:all: -r platform/requirements.txt
        docker image inspect codetrace-local:24 >/dev/null 2>&1 || bash deploy/build-local.sh
    else
        CT_PYPI="$index" "${dc[@]}" build --build-arg PIP_INDEX_URL="$index" platform control
    fi
    touch .run/prepared-"$STACK"
}
case "$1" in
 prepare) prepare ;;
 up)
    if [[ ! -f .run/prepared-"$STACK" || ! -s web/dist/index.html || ! -s lab/target/lab.jar || ! -s .run/versions.json || ! -s .cache/model/model_quantized.onnx || ! -x .venv/bin/python ]]; then prepare; fi
    "${dc[@]}" up -d
    .venv/bin/python deploy/ready.py ;;
 restart)
    "${dc[@]}" up -d --no-deps --force-recreate platform
    .venv/bin/python deploy/ready.py ;;
 ps) "${dc[@]}" ps -a ;;
 down) "${dc[@]}" down ;;
 logs) "${dc[@]}" logs --tail=50 ;;
 bench) "${dc[@]}" exec -T platform python3 -B - < evaluation/bench.py ;;
esac
