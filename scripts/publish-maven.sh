#!/usr/bin/env bash
# NexusSky SDK Java - Maven Central 发布脚本（Bash 版，CI 兼容）
#
# 用法:
#   ./publish-maven.sh --dry-run
#   ./publish-maven.sh --sonatype-username USER --sonatype-password PASS --gpg-key-id KEYID
#
# 环境变量（CI 推荐）:
#   SONATYPE_USERNAME, SONATYPE_PASSWORD, GPG_KEY_ID

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SDK_JAVA_DIR="$PROJECT_ROOT/sdk-java"

# 参数解析
DRY_RUN=false
SONATYPE_USERNAME="${SONATYPE_USERNAME:-}"
SONATYPE_PASSWORD="${SONATYPE_PASSWORD:-}"
GPG_KEY_ID="${GPG_KEY_ID:-}"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --dry-run) DRY_RUN=true; shift ;;
        --sonatype-username) SONATYPE_USERNAME="$2"; shift 2 ;;
        --sonatype-password) SONATYPE_PASSWORD="$2"; shift 2 ;;
        --gpg-key-id) GPG_KEY_ID="$2"; shift 2 ;;
        *) echo "[ERROR] 未知参数: $1"; exit 1 ;;
    esac
done

# 输出函数
step() { echo -e "\n[STEP] $1"; }
ok() { echo "[OK] $1"; }
warn() { echo "[WARN] $1"; }
err() { echo "[ERROR] $1"; }

# ====== 1. 环境检查 ======
step "环境检查"

if ! command -v java &>/dev/null; then
    err "java 未找到，需要 JDK 17+"
    exit 1
fi
JAVA_VERSION=$(java -version 2>&1 | head -1)
ok "java: $JAVA_VERSION"

if ! command -v mvn &>/dev/null; then
    err "mvn 未找到，需要 Maven 3.6+"
    exit 1
fi
MVN_VERSION=$(mvn --version 2>&1 | head -1)
ok "mvn: $MVN_VERSION"

if [ "$DRY_RUN" = false ]; then
    if ! command -v gpg &>/dev/null; then
        err "gpg 未找到，非 dry-run 模式需要 GPG 签名"
        exit 1
    fi
    ok "gpg: $(gpg --version 2>&1 | head -1)"

    # 仓库凭据不再从命令行/环境变量收：口令进命令行会留在进程列表与 shell history 里。
    # 改为检查 ~/.m2/settings.xml 里有没有与 distributionManagement 同 id 的 server。
    if [ ! -f "${HOME}/.m2/settings.xml" ]; then
        err "找不到 ~/.m2/settings.xml —— 发布仓库凭据请写在那里（<server> 的 <id> 与 pom 的 distributionManagement 一致）"
        exit 1
    fi
    if ! grep -q "<server>" "${HOME}/.m2/settings.xml"; then
        err "~/.m2/settings.xml 里没有 <server> 条目 —— 无从取发布仓库凭据"
        exit 1
    fi
    if [ -z "$GPG_KEY_ID" ]; then
        err "非 dry-run 模式需要 --gpg-key-id 或 GPG_KEY_ID 环境变量"
        exit 1
    fi
    if ! gpg --list-secret-keys "$GPG_KEY_ID" >/dev/null 2>&1; then
        err "gpg keyring 里找不到密钥 $GPG_KEY_ID —— 请先 import（CI 的 release.yml 会自动 import）"
        exit 1
    fi
fi

ok "环境检查通过"

# ====== 2. 构建 JAR + Sources JAR + Javadoc JAR ======
step "构建 JAR + Sources JAR + Javadoc JAR"

cd "$SDK_JAVA_DIR"
echo "执行: mvn clean package -DskipTests"
mvn clean package -DskipTests

# 验证产物
JAR_FILE=$(find target -name "nexussky-sdk-java-*.jar" ! -name "*-sources*" ! -name "*-javadoc*" | head -1)
if [ -z "$JAR_FILE" ]; then
    err "主 JAR 文件未找到"
    exit 1
fi
ok "主 JAR: $(basename "$JAR_FILE")"

SOURCES_JAR=$(find target -name "*-sources.jar" | head -1)
if [ -n "$SOURCES_JAR" ]; then
    ok "Sources JAR: $(basename "$SOURCES_JAR")"
else
    warn "Sources JAR 未找到，尝试单独构建..."
    mvn source:jar -DskipTests
    SOURCES_JAR=$(find target -name "*-sources.jar" | head -1)
    if [ -n "$SOURCES_JAR" ]; then
        ok "Sources JAR: $(basename "$SOURCES_JAR")"
    else
        warn "Sources JAR 仍未找到"
    fi
fi

JAVADOC_JAR=$(find target -name "*-javadoc.jar" | head -1)
if [ -n "$JAVADOC_JAR" ]; then
    ok "Javadoc JAR: $(basename "$JAVADOC_JAR")"
else
    warn "Javadoc JAR 未找到，尝试单独构建..."
    mvn javadoc:jar -DskipTests
    JAVADOC_JAR=$(find target -name "*-javadoc.jar" | head -1)
    if [ -n "$JAVADOC_JAR" ]; then
        ok "Javadoc JAR: $(basename "$JAVADOC_JAR")"
    else
        warn "Javadoc JAR 仍未找到"
    fi
fi

# ====== 3. GPG 签名 ======
if [ "$DRY_RUN" = false ]; then
    step "GPG 签名"
    # 走 release profile：gpg 插件在 sdk-java/pom.xml 的 release profile 里
    # （sign-artifacts 绑在 verify 阶段）。此前这里直接调 `mvn gpg:sign`，
    # 而插件只在 profile 内、默认构建根本不解析它 ⇒ 那条命令会因"插件未配置"而失败。
    echo "执行: mvn -P release gpg:sign -Dgpg.keyname=$GPG_KEY_ID -DskipTests"
    mvn -P release gpg:sign -Dgpg.keyname="$GPG_KEY_ID" -DskipTests
    if [ $? -ne 0 ]; then
        err "GPG 签名失败。请确认密钥 ID 正确且 GPG agent 可用。"
        echo "提示: 如果 GPG 提示输入密码，设置 GPG_TTY 环境变量:"
        echo "  export GPG_TTY=\$(tty)"
        echo "或用 passphrase 方式：-Dgpg.passphrase=...（CI 的 release.yml 走这条）"
        exit 1
    fi
    ok "GPG 签名完成"
else
    step "GPG 签名（跳过 - dry-run 模式）"
fi

# ====== 4. 上传到 Maven 仓库 ======
if [ "$DRY_RUN" = false ]; then
    step "上传到 Maven 仓库"
    # 凭据走 ~/.m2/settings.xml 的 <server>（id 与 distributionManagement 的 <id> 一致），
    # 不再用 -Dsonatype.username/password 传口令——命令行参数会进进程列表。
    echo "执行: mvn deploy -P release（仓库凭据取自 ~/.m2/settings.xml）"
    mvn deploy -DskipTests \
        -P release \
        -Dgpg.keyname="$GPG_KEY_ID"
    if [ $? -ne 0 ]; then
        err "上传到 Maven 仓库失败"
        echo "常见原因:"
        echo "  1. 凭证错误 - 检查 ~/.m2/settings.xml 里与 distributionManagement 同 id 的 server"
        echo "  2. 仓库 URL 未配置 - 加 -Drelease.repository.url=<仓库地址>"
        echo "  3. GPG 签名未通过 - 检查密钥是否已导入本机 keyring（gpg --list-secret-keys）"
        echo "  4. POM 配置问题 - release profile 里应带 maven-gpg-plugin 与 distributionManagement（见 sdk-java/pom.xml）"
        exit 1
    fi
    ok "上传到 Maven 仓库完成"
    echo ""
    echo "下一步: 若目标是 staging 形态的仓库，需在仓库后台确认并 release（见 docs/RELEASE.md）"
else
    step "上传到 Maven 仓库（跳过 - dry-run 模式）"
fi

# ====== 完成 ======
step "发布流程完成"
if [ "$DRY_RUN" = true ]; then
    echo "Dry-run 模式: 已完成构建验证，未执行签名和上传。"
    echo "要执行实际发布，请去掉 --dry-run 参数并提供凭证。"
else
    ok "NexusSky SDK Java 已发布到 Maven Central（staging）"
fi