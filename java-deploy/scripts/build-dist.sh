#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
DEPLOY_DIR="$ROOT_DIR/java-deploy"
STAGE_DIR="$DEPLOY_DIR/dist/codetrace-jdk21"
TAR_FILE="$DEPLOY_DIR/dist/codetrace-jdk21-dist.tar.gz"

if [[ -n "${JDK21_HOME:-}" ]]; then
  export JAVA_HOME="$JDK21_HOME"
elif [[ -d "/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home" ]]; then
  export JAVA_HOME="/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home"
fi
export PATH="$JAVA_HOME/bin:$PATH"
java -version 2>&1 | head -n 1
MVN="${MVN:-$ROOT_DIR/.cache/apache-maven-3.9.11/bin/mvn}"

echo "[1/5] 使用相对路径构建前端静态资源..."
VITE_LAB_URL=/lab/ VITE_MAIL_URL=/mail/ npm --prefix "$ROOT_DIR/web" run build
STATIC_DIR="$DEPLOY_DIR/codetrace-platform/src/main/resources/static"
rm -rf "$STATIC_DIR/assets" "$STATIC_DIR/index.html"
cp -R "$ROOT_DIR/web/dist/"* "$STATIC_DIR/"
# 恢复原 web/dist 为默认本地 Docker 版本，避免影响本地 make demo-up
npm --prefix "$ROOT_DIR/web" run build

echo "[2/5] 编译并打包 JDK 21 Fat JAR..."
cd "$ROOT_DIR"
"$MVN" -s "$ROOT_DIR/deploy/maven.xml" -f "$DEPLOY_DIR/pom.xml" -o -B -ntp package -DskipTests

echo "[3/5] 组装部署目录 $STAGE_DIR ..."
rm -rf "$STAGE_DIR" "$TAR_FILE"
mkdir -p "$STAGE_DIR/data/releases" "$STAGE_DIR/data/evidence" "$STAGE_DIR/data/model" "$STAGE_DIR/data/logs"

cp "$DEPLOY_DIR/codetrace-lab/target/codetrace-lab.jar" "$STAGE_DIR/"
cp "$DEPLOY_DIR/codetrace-platform/target/codetrace-platform.jar" "$STAGE_DIR/"
cp -R "$DEPLOY_DIR/scripts/package/"* "$STAGE_DIR/"
chmod +x "$STAGE_DIR"/*.sh

echo "[4/5] 拷贝 JDK 21 策略类、版本 diff 与中文向量模型..."
cp -R "$ROOT_DIR/.run/releases/"* "$STAGE_DIR/data/releases/"
cp -R "$ROOT_DIR/.run/evidence/"* "$STAGE_DIR/data/evidence/"
cp "$ROOT_DIR/.run/versions.json" "$STAGE_DIR/data/versions.json"
cp "$ROOT_DIR/.cache/model/model_quantized.onnx" "$STAGE_DIR/data/model/"
cp "$ROOT_DIR/.cache/model/tokenizer.json" "$STAGE_DIR/data/model/"

# 统一初始化 3 个服务的 release 指针为 NORMAL
NORMAL_SHA="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["NORMAL"])' "$STAGE_DIR/data/versions.json")"
printf "%s\n" "$NORMAL_SHA" >"$STAGE_DIR/data/releases/order"
printf "%s\n" "$NORMAL_SHA" >"$STAGE_DIR/data/releases/payment"
printf "%s\n" "$NORMAL_SHA" >"$STAGE_DIR/data/releases/ticket"

echo "[5/5] 生成部署压缩包 $TAR_FILE ..."
tar -czf "$TAR_FILE" -C "$DEPLOY_DIR/dist" codetrace-jdk21
ls -lh "$TAR_FILE"
echo "[DONE] 打包完成：$TAR_FILE"
