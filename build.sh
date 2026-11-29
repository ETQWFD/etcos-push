#!/usr/bin/env bash
# ETCOS 推送模组离线构建脚本（Minecraft 26.2 / Java 25）
# 依赖全部放在 ../registrationlist/libs（flat-file），不需要 Loom、不需要联网。
# 用法：bash build.sh
set -euo pipefail
cd "$(dirname "$0")"

VERSION="1.26.6+26.3"
OUT="build/etcos-push-${VERSION}.jar"
# 依赖目录：默认复用 registrationlist/libs；CI 里通过 ETCOS_LIBS=libs 指定
LIBS="${ETCOS_LIBS:-../registrationlist/libs}"

find_java25() {
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
        echo "$JAVA_HOME/bin"
        return 0
    fi
    local c
    for c in /usr/lib/jvm/*25*/bin /usr/lib/jvm/*jdk*25*/bin /opt/jdk-25*/bin \
             /opt/*25*/bin /home/*/jdk-25*/bin /home/*/jdk*25*/bin /home/*/.jdks/*25*/bin; do
        if [ -x "$c/javac" ]; then echo "$c"; return 0; fi
    done
    if command -v javac >/dev/null 2>&1; then
        echo "$(dirname "$(command -v javac)")"
        return 0
    fi
    return 1
}

JAVAC_HOME="$(find_java25)" || { echo "错误：找不到 JDK 25" >&2; exit 1; }
echo "[ETCOS] 使用 JDK：$JAVAC_HOME"

if [ ! -d "$LIBS" ]; then
    echo "错误：缺少依赖目录 $LIBS" >&2
    exit 1
fi

# 仓库里图标以 base64 文本保存（GitHub 不接受二进制推送），构建前还原
ICON="src/main/resources/assets/etcos/icon.png"
if [ ! -f "$ICON" ] && [ -f "$ICON.base64" ]; then
    base64 -d "$ICON.base64" > "$ICON"
    echo "[ETCOS] 已从 icon.png.base64 还原图标"
fi

CP="$(find "$LIBS" -name '*.jar' | tr '\n' ':')"

rm -rf build/manual build/stage
mkdir -p build/manual build/stage

echo "[ETCOS] 编译 Java 源码…"
find src/main/java -name '*.java' > build/sources.txt
"$JAVAC_HOME/javac" --release 25 -encoding UTF-8 -cp "$CP" \
    -d build/manual @build/sources.txt

echo "[ETCOS] 打包资源…"
cp -r src/main/resources/. build/stage/
python3 - "$VERSION" <<'PY'
import sys
from pathlib import Path
version = sys.argv[1]
p = Path('build/stage/fabric.mod.json')
p.write_text(p.read_text().replace('"version": "${version}"', f'"version": "{version}"'))
PY
cp -r build/manual/. build/stage/
# base64 图标源文件只用于仓库入库，不进 jar
find build/stage -name '*.base64' -delete

echo "[ETCOS] 生成 $OUT"
(cd build/stage && "$JAVAC_HOME/jar" cf "../etcos-push-${VERSION}.jar" .)
echo "[ETCOS] 完成：$OUT"
