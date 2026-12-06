#!/usr/bin/env bash
# 构建宿主 APK 和 OTA 清单，准备上传到自有静态服务器的文件。
# 示例：
#   ./scripts/release_ota.sh --version-code 2 --version-name 0.2.0 \
#     --changelog "修复登录与断点续传"

set -euo pipefail

# 定位仓库根目录（无论从哪个工作目录执行脚本均有效）
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

# ------------------------------------------------------------------------------
# 默认发布参数（均可通过命令行参数覆盖）
# ------------------------------------------------------------------------------
BASE_URL=""  # 线上静态目录根地址；留空时自动从 local.properties 的 update.manifest.url 推导
VARIANT="probe"                                  # 构建变体：probe | release | debug
VERSION_CODE=""                                  # 必填：Android versionCode（正整数）
VERSION_NAME=""                                  # 必填：展示版本号，如 0.2.0
CHANGELOG=""                                     # 必填：本次更新日志（显示在更新弹窗中）
FORCE_UPDATE=0                                   # 是否强制更新（1=不可关闭弹窗并自动开下）
SKIP_BUILD=0                                     # 是否跳过 Gradle 编译，复用现有 APK
CUSTOM_APK=""                                    # 可选：手动指定已有 APK 路径（搭配 --skip-build）
OUT_DIR="${ROOT_DIR}/dist/ota-release"           # 输出发布目录（已加入 .gitignore）

# 打印帮助信息
usage() {
  cat <<'EOF'
用法:
  ./scripts/release_ota.sh --version-code <N> --version-name <X.Y.Z> --changelog <说明> [选项]

必填参数:
  --version-code <N>      Android versionCode（必须大于线上旧版本才会触发更新）
  --version-name <X.Y.Z>  版本展示名，如 0.2.0
  --changelog <说明>       更新日志文本

可选参数:
  --base-url <URL>        更新服务器目录 URL（留空时从 local.properties 读取）
  --variant <name>        构建变体：probe | release | debug（默认: probe）
  --out-dir <dir>         发布产物输出目录（默认: dist/ota-release）
  --apk <path>            指定已有 APK 路径（默认自动取构建产物）
  --skip-build            跳过 Gradle 编译，直接使用现有 APK 生成清单
  --force                 标记为强制更新（forceUpdate=true）
  -h, --help              显示此帮助信息
EOF
}

# ------------------------------------------------------------------------------
# 第一步：解析并校验命令行参数
# ------------------------------------------------------------------------------
while [[ $# -gt 0 ]]; do
  case "$1" in
    --version-code)
      VERSION_CODE="${2:-}"
      shift 2
      ;;
    --version-name)
      VERSION_NAME="${2:-}"
      shift 2
      ;;
    --changelog)
      CHANGELOG="${2:-}"
      shift 2
      ;;
    --base-url)
      BASE_URL="${2:-}"
      shift 2
      ;;
    --variant)
      VARIANT="${2:-}"
      shift 2
      ;;
    --out-dir)
      OUT_DIR="${2:-}"
      shift 2
      ;;
    --apk)
      CUSTOM_APK="${2:-}"
      shift 2
      ;;
    --skip-build)
      SKIP_BUILD=1
      shift
      ;;
    --force)
      FORCE_UPDATE=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "[ERROR] 未知参数: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

# 校验必填参数
if [[ -z "${VERSION_CODE}" || -z "${VERSION_NAME}" || -z "${CHANGELOG}" ]]; then
  echo "[ERROR] 必须同时提供 --version-code、--version-name 和 --changelog。" >&2
  usage >&2
  exit 2
fi

if ! [[ "${VERSION_CODE}" =~ ^[1-9][0-9]*$ ]]; then
  echo "[ERROR] --version-code 必须是正整数，当前值: ${VERSION_CODE}" >&2
  exit 2
fi

# 若未显式传入 --base-url，则尝试从 local.properties 的 update.manifest.url 推导目录地址
if [[ -z "${BASE_URL}" && -f "${ROOT_DIR}/local.properties" ]]; then
  LP_URL="$(grep -E '^update\.manifest\.url=' "${ROOT_DIR}/local.properties" | head -n 1 | cut -d= -f2- | tr -d '\r' | xargs || true)"
  if [[ -n "${LP_URL}" ]]; then
    BASE_URL="${LP_URL%/latest.json}"
  fi
fi
if [[ -z "${BASE_URL}" ]]; then
  echo "[ERROR] 请通过 --base-url 指定更新目录 URL，或在 local.properties 配置 update.manifest.url。" >&2
  exit 2
fi

# 去除 BASE_URL 末尾斜杠并拼出编译期固化的清单地址
BASE_URL="${BASE_URL%/}"
MANIFEST_URL="${BASE_URL}/latest.json"

# 根据变体映射 Gradle 任务名与默认 APK 输出路径
case "${VARIANT}" in
  probe)
    GRADLE_TASK=":host:app:assembleProbe"
    DEFAULT_APK="${ROOT_DIR}/host/app/build/outputs/apk/probe/app-probe.apk"
    ;;
  release)
    GRADLE_TASK=":host:app:assembleRelease"
    DEFAULT_APK="${ROOT_DIR}/host/app/build/outputs/apk/release/app-release.apk"
    ;;
  debug)
    GRADLE_TASK=":host:app:assembleDebug"
    DEFAULT_APK="${ROOT_DIR}/host/app/build/outputs/apk/debug/app-debug.apk"
    ;;
  *)
    echo "[ERROR] 不支持的构建变体: ${VARIANT}（仅支持 probe / release / debug）" >&2
    exit 2
    ;;
esac

# ------------------------------------------------------------------------------
# 第二步：查找 Gradle 并编译宿主 APK（除非指定 --skip-build）
# ------------------------------------------------------------------------------
find_gradle() {
  # 优先使用环境变量指定的 gradle，其次优先使用与 AGP 兼容的 Gradle 8.14.3，最后回退到 PATH
  if [[ -n "${GRADLE_BIN:-}" && -x "${GRADLE_BIN}" ]]; then
    echo "${GRADLE_BIN}"
    return 0
  fi
  local cached
  cached="$(ls -d "${HOME}/.gradle/wrapper/dists/gradle-8.14.3-all/"*/gradle-8.14.3/bin/gradle 2>/dev/null | head -n 1 || true)"
  if [[ -n "${cached}" && -x "${cached}" ]]; then
    echo "${cached}"
    return 0
  fi
  if command -v gradle >/dev/null 2>&1; then
    command -v gradle
    return 0
  fi
  echo "[ERROR] 未找到可用的 gradle，请设置 GRADLE_BIN 或安装 Gradle 8.14.3。" >&2
  return 1
}

if [[ "${SKIP_BUILD}" -eq 0 ]]; then
  export ANDROID_HOME="${ANDROID_HOME:-${HOME}/Library/Android/sdk}"
  if [[ -z "${JAVA_HOME:-}" && -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]]; then
    export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
  fi
  GRADLE_CMD="$(find_gradle)"
  echo "==> [1/4] 编译 ${GRADLE_TASK} (v${VERSION_NAME} / code=${VERSION_CODE})"
  echo "    固化更新清单地址: ${MANIFEST_URL}"
  (
    cd "${ROOT_DIR}"
    "${GRADLE_CMD}" "${GRADLE_TASK}" \
      "-PupdateManifestUrl=${MANIFEST_URL}" \
      "-PappVersionCode=${VERSION_CODE}" \
      "-PappVersionName=${VERSION_NAME}" \
      --quiet
  )
else
  echo "==> [1/4] 已指定 --skip-build，跳过 Gradle 编译"
fi

# 确定待打包发布的源 APK 路径
SRC_APK="${CUSTOM_APK:-${DEFAULT_APK}}"
if [[ ! -f "${SRC_APK}" ]]; then
  echo "[ERROR] 找不到 APK 文件: ${SRC_APK}" >&2
  exit 1
fi

# ------------------------------------------------------------------------------
# 第三步：复制并规范化命名 APK，生成 latest.json 与 SHA256SUMS.txt
# ------------------------------------------------------------------------------
echo "==> [2/4] 准备发布目录: ${OUT_DIR}"
mkdir -p "${OUT_DIR}"

# 清洗版本号中的特殊字符，确保文件名在 URL 中安全可读
SAFE_VER_NAME="$(printf '%s' "${VERSION_NAME}" | tr -c 'A-Za-z0-9._-' '_')"
RELEASE_APK_NAME="android-container-v${SAFE_VER_NAME}-${VERSION_CODE}.apk"
RELEASE_APK_PATH="${OUT_DIR}/${RELEASE_APK_NAME}"

# 先清理旧版同名文件，再复制本次构建的 APK
cp -f "${SRC_APK}" "${RELEASE_APK_PATH}"
chmod 0644 "${RELEASE_APK_PATH}"

echo "==> [3/4] 调用 tools/gen_update_manifest.py 生成 latest.json"
GEN_ARGS=(
  "${RELEASE_APK_PATH}"
  --version-code "${VERSION_CODE}"
  --version-name "${VERSION_NAME}"
  --base-url "${BASE_URL}"
  --changelog "${CHANGELOG}"
)
if [[ "${FORCE_UPDATE}" -eq 1 ]]; then
  GEN_ARGS+=(--force)
fi

python3 "${ROOT_DIR}/tools/gen_update_manifest.py" "${GEN_ARGS[@]}"

# 同时生成一份 SHA256SUMS.txt，方便运维核对上传完整性
MANIFEST_PATH="${OUT_DIR}/latest.json"
(
  cd "${OUT_DIR}"
  shasum -a 256 "${RELEASE_APK_NAME}" "latest.json" > SHA256SUMS.txt
)

# ------------------------------------------------------------------------------
# 第四步：反查校验 latest.json 并输出上传指引
# ------------------------------------------------------------------------------
echo "==> [4/4] 校验 latest.json 完整性"
python3 - "${MANIFEST_PATH}" "${RELEASE_APK_PATH}" "${VERSION_CODE}" "${VERSION_NAME}" <<'PY'
import hashlib, json, sys
from pathlib import Path

manifest_path = Path(sys.argv[1])
apk_path = Path(sys.argv[2])
expected_code = int(sys.argv[3])
expected_name = sys.argv[4]

data = json.loads(manifest_path.read_text(encoding="utf-8"))
actual_sha = hashlib.sha256(apk_path.read_bytes()).hexdigest()
actual_size = apk_path.stat().st_size

assert data["versionCode"] == expected_code, f"versionCode mismatch: {data['versionCode']}"
assert data["versionName"] == expected_name, f"versionName mismatch: {data['versionName']}"
assert data["sha256"] == actual_sha, "sha256 mismatch"
assert data["sizeBytes"] == actual_size, "sizeBytes mismatch"
assert data["apkUrl"].endswith("/" + apk_path.name), f"unexpected apkUrl: {data['apkUrl']}"
print("    校验通过: versionCode=%d, versionName=%s, sizeBytes=%d" % (
    data["versionCode"], data["versionName"], data["sizeBytes"]))
print("    apkUrl: %s" % data["apkUrl"])
print("    sha256: %s" % data["sha256"])
PY

echo ""
echo "发布产物已就绪（目录: ${OUT_DIR}）："
ls -lh "${RELEASE_APK_PATH}" "${MANIFEST_PATH}" "${OUT_DIR}/SHA256SUMS.txt"
echo ""
echo "先上传 APK，再发布 latest.json。将 DEPLOY_DEST 设为部署服务器的 SCP 目标："
printf '  scp "%s" "$DEPLOY_DEST"\n' "${RELEASE_APK_PATH}" "${MANIFEST_PATH}"
