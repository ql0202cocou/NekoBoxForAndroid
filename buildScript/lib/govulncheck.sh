#!/bin/bash

# 对 AAR 里的 Go 代码跑 govulncheck：Android arm64 与 x86_64，构建标签与 AAR 相同（libcore/build_tags.sh）。
# Go 工具链、内置核心或 Go 依赖升级后执行：./run lib govulncheck
# 两个架构都没有发现时退出码 0；有发现或扫描失败时非 0，输出里有每条漏洞的编号与所在模块。
#
# 跑法上的两个坑：
# - govulncheck 内部调 go list，不认 GOTOOLCHAIN=go1.26.x 这种切换；系统 Go 版本更高时要把 1.26 工具链自己的
#   bin 放到 PATH 最前并设 GOTOOLCHAIN=local，否则扫的是系统 Go 的标准库。这里的版本取 libcore.yml 的
#   go-version，与 CI 和 AAR 一致。
# - libcore 的 Android 文件用 cgo，CC 要指到 NDK 的 <triple>-linux-android24-clang，否则报
#   could not import C。

set -eo pipefail

cd "$(dirname "$0")/../.."

source buildScript/init/env_ndk.sh

# 固定 govulncheck 的版本，结果才能前后对比；升级时改这里
GOVULNCHECK_VERSION=v1.10.0

GO_VERSION=$(grep -oE "go-version: '?[0-9.]+" .github/workflows/libcore.yml | grep -oE '[0-9][0-9.]*' | sort -u)
if ! [[ "$GO_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "cannot read the Go version from .github/workflows/libcore.yml: ${GO_VERSION:-none}" >&2
  exit 1
fi
# 让 go 命令取到（必要时下载）这个版本的工具链，再直接用它的 bin
GOROOT_PINNED=$(GOTOOLCHAIN="go$GO_VERSION" go env GOROOT)
export PATH="$GOROOT_PINNED/bin:$PATH" GOTOOLCHAIN=local
echo ">> $(go version)"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
GOBIN="$TMP" go install "golang.org/x/vuln/cmd/govulncheck@$GOVULNCHECK_VERSION"

NDK_BIN=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)
if [ ! -d "$NDK_BIN" ]; then
  echo "NDK toolchain not found under $NDK/toolchains/llvm/prebuilt" >&2
  exit 1
fi

cd libcore
source ./build_tags.sh

STATUS=0
for target in arm64:aarch64 amd64:x86_64; do
  arch=${target%:*}
  triple=${target#*:}
  echo ">> govulncheck $GOVULNCHECK_VERSION android/$arch, tags $LIBCORE_BUILD_TAGS"
  if ! CC="$NDK_BIN/$triple-linux-android24-clang" GOOS=android GOARCH=$arch CGO_ENABLED=1 \
    "$TMP/govulncheck" -show verbose -tags "$LIBCORE_BUILD_TAGS" . > "$TMP/$arch.log" 2>&1; then
    STATUS=1
  fi
  # 只打印结论与漏洞条目：-show verbose 还会列出扫描过的每个模块
  grep -E '^(Vulnerability #|=== |No vulnerabilities|Your code is affected|Scanner:|DB updated:)|^\s+(Found in:|Fixed in:|More info:)|could not import|^govulncheck:' "$TMP/$arch.log" || true
  if grep -q 'GO-[0-9]' "$TMP/$arch.log"; then
    STATUS=1
  fi
done

if [ "$STATUS" = 0 ]; then
  echo ">> govulncheck: no vulnerabilities found"
else
  echo ">> govulncheck: findings or scan errors above" >&2
fi
exit $STATUS
