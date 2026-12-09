#!/bin/bash

# 在设备 / 模拟器上采集旧配置输出的基线：构建并安装 oss debug 包 →
# 经 content call 触发 debug 包里的采集入口 → 等它跑完 → 用 run-as 取回产物。
# 产物格式见 app/src/test/resources/golden/README.md。
#
# 用法（在仓库根目录）：
#   ANDROID_SERIAL=emulator-5554 ./run golden collect [选项]
# 选项：
#   --golden        写到 app/src/test/resources/golden/（保留已有的 README.md，其余全部替换）
#   --out <目录>    写到指定目录（必须不存在或为空）
#   --allow-wipe    设备上的数据库里有不是采集入口建的节点 / 分组 / 规则时，仍然清空后采集
#   --no-build      不构建，直接安装上一次构建（按 output-metadata.json 清单）产出的 APK
#   --no-install    不构建也不安装，直接用设备上已装的 debug 包
# 不带 --golden / --out 时写到一个新建的临时目录。失败时返回非零并打印原因。

set -eo pipefail

cd "$(dirname "$0")/../.."

usage() {
  sed -n '3,16p' "$0" | sed 's/^# \{0,1\}//'
}

DEST=""
GOLDEN=0
ALLOW_WIPE=0
BUILD=1
INSTALL=1
while [ $# -gt 0 ]; do
  case "$1" in
  --golden) GOLDEN=1 ;;
  --out)
    [ -n "$2" ] || { echo "--out needs a directory" >&2; exit 2; }
    DEST="$2"
    shift
    ;;
  --allow-wipe) ALLOW_WIPE=1 ;;
  --no-build) BUILD=0 ;;
  --no-install) BUILD=0; INSTALL=0 ;;
  -h | --help) usage; exit 0 ;;
  *) echo "unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done
if [ "$GOLDEN" = 1 ] && [ -n "$DEST" ]; then
  echo "--golden and --out are mutually exclusive" >&2
  exit 2
fi

command -v python3 > /dev/null || { echo "python3 is required to verify the collection manifest" >&2; exit 1; }
source buildScript/golden/lib.sh
golden_setup_device

# 内置核心的版本与上游 sha256 以 plugins.sh 为准（只读取，不执行它），并核对 app/executableSo
# 下打进包的源文件确是这一版
source buildScript/init/verify_sha256.sh
ABI_VAR=${ABI//-/_}
XRAY_VERSION=$(golden_pinned XRAY_VERSION)
XRAY_PINNED=$(golden_pinned "XRAY_SHA256_$ABI_VAR")
for v in XRAY_VERSION XRAY_PINNED; do
  [ -n "${!v}" ] || { echo "cannot read $v for ABI $ABI from buildScript/lib/plugins.sh" >&2; exit 1; }
done
verify_sha256 "app/executableSo/$ABI/libxray.so" "$XRAY_PINNED" || { echo "run ./run lib plugins first" >&2; exit 1; }

# 采集时主机工作区的提交；工作区不干净时记下有改动的路径（含未跟踪文件）。路径可能多达数千条，
# 而 content call 的命令行有长度上限，所以只传总数与排序后的前 DIRTY_TOP 条（换行分隔后
# Base64，"-" 表示没有）。「代码改动」指不在 app/src/debug/、app/src/test/、buildScript/golden/、
# doc/ 之下的路径：它们才可能影响配置输出
DIRTY_TOP=50
CODE_FILTER='^(app/src/debug/|app/src/test/|buildScript/golden/|doc/)'
COMMIT=$(git rev-parse HEAD)
DIRTY_LIST=$(git status --porcelain=v1 --untracked-files=all | cut -c4- | sed 's/^.* -> //' | LC_ALL=C sort)
CODE_LIST=""
[ -z "$DIRTY_LIST" ] || CODE_LIST=$(printf '%s\n' "$DIRTY_LIST" | grep -v -E "$CODE_FILTER" || true)
count_lines() { [ -z "$1" ] && echo 0 || printf '%s\n' "$1" | wc -l | tr -d ' '; }
top_b64() { [ -z "$1" ] && echo - || printf '%s\n' "$1" | sed -n "1,${DIRTY_TOP}p" | base64 | tr -d '\n'; }
DIRTY_COUNT=$(count_lines "$DIRTY_LIST")
CODE_COUNT=$(count_lines "$CODE_LIST")
DIRTY_TOP_B64=$(top_b64 "$DIRTY_LIST")
CODE_TOP_B64=$(top_b64 "$CODE_LIST")
if [ "$DIRTY_COUNT" != 0 ]; then
  echo ">> working tree is dirty ($DIRTY_COUNT paths, $CODE_COUNT outside the golden tooling), recorded in manifest.json"
fi

BOX_VERSION=$(sed -n 's/^var Version = "\([A-Za-z0-9._+-]\{1,64\}\)"$/\1/p' libcore/sing-box/constant/version.go)
[ -n "$BOX_VERSION" ] || { echo "cannot read workspace sing-box version" >&2; exit 1; }
APK_MODE=prebuilt
if [ "$BUILD" = 1 ]; then
  APK_MODE=built
  echo ">> building oss debug APK"
  ./gradlew --no-daemon -q app:assembleOssDebug
fi
golden_select_apk
XRAY_PACKAGED=$(unzip -p "$APK" "lib/$ABI/libxray.so" | shasum -a 256 | awk '{print $1}')
if [ "$XRAY_PACKAGED" != "$XRAY_PINNED" ]; then
  if [ "$BUILD" = 1 ]; then
    echo "packaged Xray for $ABI differs from the pinned binary" >&2
    exit 1
  fi
  # 旧 APK 中的 Xray 经 AGP strip。用已核验的原件重现变换，才能给它记录当前版本。
  source buildScript/init/env_ndk.sh
  strip_tools=("$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-strip)
  XRAY_STRIPPED=$("${strip_tools[0]}" --strip-unneeded -o - "app/executableSo/$ABI/libxray.so" | shasum -a 256 | awk '{print $1}')
  if [ "$XRAY_PACKAGED" != "$XRAY_STRIPPED" ]; then
    echo "packaged Xray for $ABI matches neither the pinned binary nor its stripped form; rebuild the APK" >&2
    exit 1
  fi
fi
golden_check_other_session golden-measure.owned
golden_install_apk "$INSTALL"
[ "$INSTALL" = 1 ] || APK_MODE=installed
APK_SHA256=$(shasum -a 256 < "$APK" | awk '{print $1}')
# ABI 包与 universal 均为单 APK。拒绝额外 split，避免只核对 base.apk 的一部分代码。
DEVICE_APK=$("$ADB" shell pm path "$PACKAGE" | tr -d '\r')
if [[ ! "$DEVICE_APK" =~ ^package:(/[^[:space:]]+\.apk)$ ]]; then
  echo "expected exactly one installed APK for $PACKAGE" >&2
  exit 1
fi
INSTALLED_SHA256=$("$ADB" shell sha256sum "${BASH_REMATCH[1]}" | awk '{print $1}')
if [ "$INSTALLED_SHA256" != "$APK_SHA256" ]; then
  echo "installed APK sha256 $INSTALLED_SHA256 differs from $APK ($APK_SHA256); reinstall before collecting" >&2
  exit 1
fi

if [ "$GOLDEN" = 1 ]; then
  DEST=app/src/test/resources/golden
elif [ -z "$DEST" ]; then
  DEST=$(mktemp -d "${TMPDIR:-/tmp}/golden.XXXXXX")
elif [ -e "$DEST" ] && [ -n "$(ls -A "$DEST")" ]; then
  echo "output directory $DEST is not empty" >&2
  exit 1
fi

EXTRAS=(
  --extra "commit:s:$COMMIT"
  --extra "dirtyCount:i:$DIRTY_COUNT"
  --extra "dirtyTop:s:$DIRTY_TOP_B64"
  --extra "codeDirtyCount:i:$CODE_COUNT"
  --extra "codeDirtyTop:s:$CODE_TOP_B64"
  --extra "singBoxVersion:s:$BOX_VERSION"
  --extra "xrayVersion:s:$XRAY_VERSION"
  --extra "xrayPinnedSha256:s:$XRAY_PINNED"
  --extra "xrayPackagedSha256:s:$XRAY_PACKAGED"
)
[ "$ALLOW_WIPE" = 1 ] && EXTRAS+=(--extra "allowWipe:b:true")

echo ">> collecting on $ANDROID_SERIAL ($ABI)"
START=$(date +%s)
# call 同步返回：采集跑完才有结果；Bundle 里 status=ok 才算成功
RESULT=$("$ADB" shell content call --uri "content://$AUTHORITY" --method collect "${EXTRAS[@]}" 2>&1 | tr -d '\r') || true
ELAPSED=$(($(date +%s) - START))
if ! printf '%s' "$RESULT" | grep -q 'status=ok'; then
  echo "collection failed after ${ELAPSED}s:" >&2
  printf '%s\n' "$RESULT" >&2
  echo "(adb logcat may hold more detail)" >&2
  exit 1
fi
echo "$RESULT"

# 产物在应用私有目录，经 run-as 打包取回
STAGE=$(mktemp -d "${TMPDIR:-/tmp}/golden-stage.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
"$ADB" exec-out run-as "$PACKAGE" tar -cf - -C files golden-out > "$STAGE/out.tar"
tar -xf "$STAGE/out.tar" -C "$STAGE"
[ -f "$STAGE/golden-out/manifest.json" ] || { echo "pulled output has no manifest.json" >&2; exit 1; }
"$ADB" shell run-as "$PACKAGE" rm -rf files/golden-out

# 旧 APK 的采集入口会忽略新的版本参数。因此发布前始终复核运行时版本，
# 并把主机的 git 信息与本次实际运行的 APK 分开记录。
python3 - "$STAGE/golden-out/manifest.json" "$BOX_VERSION" "$APK_MODE" "$APK_SHA256" <<'PYTHON'
import json
import sys
from pathlib import Path

path, expected, mode, sha256 = sys.argv[1:]
manifest = json.loads(Path(path).read_text(encoding="utf-8"))
actual = manifest["cores"]["sing-box"]["version"]
if actual != expected:
    sys.exit(f"collected sing-box {actual}, workspace expects {expected}; rebuild libcore and the APK")
if "collectorWorkspace" in manifest:
    if manifest["apk"]["sha256"] != sha256:
        sys.exit("the collecting process reported a different APK sha256")
else:
    # 旧采集器未自行计算摘要，使用调用前已核对的设备安装包。
    manifest["collectorWorkspace"] = {"commit": manifest.pop("commit"), "dirty": manifest.pop("dirty")}
    manifest["apk"] = {"sha256": sha256}
manifest["apk"]["mode"] = mode
Path(path).write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
PYTHON

mkdir -p "$DEST"
if [ "$GOLDEN" = 1 ]; then
  # 基线目录整体替换，只保留手写的 README.md
  find "$DEST" -mindepth 1 -maxdepth 1 ! -name README.md -exec rm -rf {} +
fi
cp -R "$STAGE/golden-out/." "$DEST/"

echo ">> collected in ${ELAPSED}s into $DEST"
