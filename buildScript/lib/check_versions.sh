#!/bin/bash

# Fails when the toolchain/dependency versions pinned in several places drift
# apart. Checked:
#   a. modules required by both libcore/go.mod and libcore/sing-box/go.mod must
#      be at the same version (one `go mod tidy` in the wrong module silently
#      bumps only one side); modules replaced with a local path are skipped
#   b. the NDK version in buildScript/init/env_ndk.sh, libcore.yml and
#      build-apk.yml must be identical
#   c. libcore.yml 里两处 go-version 必须是同一个完整版本（x.y.z），且等于 libcore 缓存 key 里的
#      Go 版本；它的主次版本必须等于 libcore/go.mod 的 go 指令
#   d. compileSdk / buildToolsVersion in buildSrc Helpers.kt must match the SDK
#      platform / build-tools installed in build-apk.yml
#   e. libcore/sing-box/ 必须等于上游 tag + libcore/patches/ 里的补丁：
#      克隆上游 tag、应用补丁后与 vendored 树 diff 对比
#   f. AGENTS.md 里写的 Gradle 版本必须等于 gradle-wrapper.properties 的版本；
#      AGENTS.md 被 .gitignore、CI 里不存在，文件不存在时跳过（不报错）
#   g. gradle/wrapper/gradle-wrapper.jar 的 sha256 必须等于固定的官方值
#      （distributionSha256Sum 只校验发行包，不覆盖 wrapper jar 本身）
# Bumping any of these means editing every place it appears; this script is the
# guard that nothing was missed. Run from the repo root: ./run lib check_versions

set -eo pipefail

cd "$(dirname "$0")/../.."

FAILED=0
fail() {
  echo "MISMATCH: $1"
  FAILED=1
}

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

#### a. go.mod module versions

GO_MOD=libcore/go.mod
BOX_MOD=libcore/sing-box/go.mod

# modules replaced with a local path (./sing-box, ./gomobile, ./libneko) carry
# no meaningful upstream version — exclude them from the comparison; covers
# both `replace A => ./dir` and lines inside a replace ( ... ) block
local_replaces() {
  awk '/=>/ && $NF ~ /^\.\.?\// { if ($1 == "replace") print $2; else print $1 }' "$1" | sort -u
}

# "module version" pairs from require directives, stripping // indirect
# comments; single-line `require x v1` is normalized to the block shape first.
# \{1,\} instead of \+: the dev machines ship BSD sed, which silently misparse
# the GNU \+ extension on bracket expressions
requires() {
  sed 's|^require \([^ (]\)|\1|' "$1" \
    | sed -n 's|^[[:space:]]*\([^[:space:]]\{1,\}\)[[:space:]]\{1,\}\(v[^[:space:]]\{1,\}\).*|\1 \2|p' \
    | sort -u
}

for side in core box; do
  mod="$GO_MOD"; [ "$side" = box ] && mod="$BOX_MOD"
  requires "$mod" > "$TMP/$side.all"
  local_replaces "$mod" > "$TMP/$side.skip"
  # FILENAME == ARGV[1] instead of NR==FNR: with an empty skip file NR==FNR
  # stays true for every record of the .all file (NR and FNR increment in
  # lockstep), so the whole file would be swallowed into `skip` and the
  # comparison silently reduced to nothing — sing-box/go.mod has no local
  # replaces, which is exactly the empty-skip-file case
  awk 'FILENAME == ARGV[1] { skip[$1]=1; next } !($1 in skip)' "$TMP/$side.skip" "$TMP/$side.all" > "$TMP/$side"
done

comm -12 <(cut -d' ' -f1 "$TMP/core") <(cut -d' ' -f1 "$TMP/box") > "$TMP/common"
while read -r mod; do
  v_core=$(awk -v m="$mod" '$1 == m { print $2 }' "$TMP/core")
  v_box=$(awk -v m="$mod" '$1 == m { print $2 }' "$TMP/box")
  [ "$v_core" = "$v_box" ] || fail "$mod: $GO_MOD has $v_core but $BOX_MOD has $v_box"
done < "$TMP/common"

#### b. NDK version

# NDK revisions are the only x.y.zzzzzzz (7-digit patch) numbers in these files,
# so build-tools "36.0.0" and friends are not picked up
ndk_of() { grep -oE '[0-9]+\.[0-9]+\.[0-9]{7}' "$1" | sort -u; }
NDK_ENV=$(ndk_of buildScript/init/env_ndk.sh)
NDK_LIBCORE=$(ndk_of .github/workflows/libcore.yml)
NDK_APK=$(ndk_of .github/workflows/build-apk.yml)
if [ -z "$NDK_ENV" ] || [ "$NDK_ENV" != "$NDK_LIBCORE" ] || [ "$NDK_ENV" != "$NDK_APK" ]; then
  fail "NDK version: env_ndk.sh has ${NDK_ENV:-none}, libcore.yml has ${NDK_LIBCORE:-none}, build-apk.yml has ${NDK_APK:-none}"
fi

#### c. Go 版本（libcore.yml 的 go-version 与缓存 key、go.mod 的 go 指令）

LIBCORE_YML=.github/workflows/libcore.yml
# go-version 写的是完整补丁版本：只写 x.y 时 setup-go 用 runner 镜像预装的补丁版本，不取最新
GO_CI=$(grep -oE "go-version: '?[0-9.]+" "$LIBCORE_YML" | grep -oE '[0-9][0-9.]*' | sort -u)
GO_KEY=$(grep -oE 'key: libcore-go[0-9.]+-' "$LIBCORE_YML" | sed -E 's/key: libcore-go([0-9.]+)-/\1/' | sort -u)
GO_MOD_MM=$(awk '$1 == "go" { print $2 }' "$GO_MOD" | cut -d. -f1-2)
if [ "$(echo "$GO_CI" | grep -c .)" != 1 ] || ! [[ "$GO_CI" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  fail "Go version: libcore.yml go-version must be one full x.y.z version, found: $(echo ${GO_CI:-none})"
elif [ "$GO_KEY" != "$GO_CI" ]; then
  fail "Go version: libcore.yml cache key has go${GO_KEY:-none} but go-version is $GO_CI"
elif [ "$(echo "$GO_CI" | cut -d. -f1-2)" != "$GO_MOD_MM" ]; then
  fail "Go version: libcore.yml go-version is $GO_CI but $GO_MOD says go $GO_MOD_MM"
fi

# 实验脚本里写死的补丁版本也要跟 CI 一致
GO_PROBE=$(grep -oE 'go1\.[0-9]+\.[0-9]+' experiments/anytls-compat/run.sh | sort -u)
if [ "$GO_PROBE" != "go$GO_CI" ]; then
  fail "Go version: experiments/anytls-compat/run.sh has ${GO_PROBE:-none} but libcore.yml go-version is $GO_CI"
fi

#### d. compileSdk / buildToolsVersion (Helpers.kt vs build-apk.yml)

HELPERS=buildSrc/src/main/kotlin/Helpers.kt
APK_YML=.github/workflows/build-apk.yml
BTV_HELPERS=$(sed -n 's|.*buildToolsVersion = "\([^"]*\)".*|\1|p' "$HELPERS")
BTV_CI=$(grep -oE 'build-tools[;/][0-9.]+' "$APK_YML" | sed 's|.*[;/]||' | sort -u)
CSDK_HELPERS=$(sed -n 's|.*compileSdk = \([0-9]*\).*|\1|p' "$HELPERS")
CSDK_CI=$(grep -oE 'android-[0-9]+' "$APK_YML" | sed 's|android-||' | sort -u)
if [ -z "$BTV_HELPERS" ] || [ "$BTV_HELPERS" != "$BTV_CI" ]; then
  fail "buildToolsVersion: Helpers.kt has ${BTV_HELPERS:-none} but $APK_YML has ${BTV_CI:-none}"
fi
if [ -z "$CSDK_HELPERS" ] || [ "$CSDK_HELPERS" != "$CSDK_CI" ]; then
  fail "compileSdk: Helpers.kt has ${CSDK_HELPERS:-none} but $APK_YML has android-${CSDK_CI:-none}"
fi

#### e. sing-box vendored tree == upstream tag + patch artifact

# 校验 vendored sing-box 与可重放补丁一致：克隆上游 tag、应用补丁后 diff 对比。
# vendored 树每次改动都必须重新生成补丁（命令见 libcore/sing-box/NEKO.md）。
# 顶层 clients/ 是上游的 git submodule 占位，vendored 树不携带，克隆后直接删掉；
# 不用 --exclude=clients，它按名字匹配，会把 docs/clients/ 一起排除出对比。
# NEKO.md 是补丁集之外的管理文档，不参与生成与对比。tag 可以被移动，克隆后
# 核对它仍指向记录的 commit
BOX_BASE_TAG=v1.14.8
BOX_BASE_SHA=b5576563db0e9cd475f2140d40c269e99dab0085
BOX_PATCH=libcore/patches/sing-box-v1.14.8-neko-1.diff
if [ ! -f "$BOX_PATCH" ]; then
  fail "$BOX_PATCH missing; regenerate it as documented in libcore/sing-box/NEKO.md"
else
  git clone -q -c advice.detachedHead=false --depth 1 --branch "$BOX_BASE_TAG" https://github.com/SagerNet/sing-box "$TMP/box-base"
  BOX_CLONED_SHA=$(git -C "$TMP/box-base" rev-parse HEAD)
  rm -rf "$TMP/box-base/clients"
  if [ "$BOX_CLONED_SHA" != "$BOX_BASE_SHA" ]; then
    fail "sing-box $BOX_BASE_TAG resolves to $BOX_CLONED_SHA, expected $BOX_BASE_SHA"
  elif ! patch -d "$TMP/box-base" -p1 -s -t < "$BOX_PATCH"; then
    fail "$BOX_PATCH does not apply cleanly on sing-box $BOX_BASE_TAG"
  elif ! diff -r -q --exclude=.git --exclude=NEKO.md "$TMP/box-base" libcore/sing-box > "$TMP/box.diff"; then
    fail "sing-box $BOX_BASE_TAG + $BOX_PATCH diverges from libcore/sing-box (regenerate the patch):
$(cat "$TMP/box.diff")"
  fi
fi

#### f. AGENTS.md 声明的 Gradle 版本 vs gradle-wrapper.properties

# AGENTS.md 只在本地存在（CI 里没有），不存在就跳过。以「Gradle x.y.z」的写法为准
if [ -f AGENTS.md ]; then
  GRADLE_WRAPPER=$(sed -n 's|^distributionUrl=.*gradle-\([0-9][0-9.]*\)-bin\.zip.*|\1|p' gradle/wrapper/gradle-wrapper.properties)
  GRADLE_DOC=$(grep -oE 'Gradle [0-9]+\.[0-9]+(\.[0-9]+)?' AGENTS.md | sed 's|Gradle ||' | sort -u)
  # 没写版本号就不比对；写了多个不同的值同样算不一致
  if [ -n "$GRADLE_DOC" ] && [ "$GRADLE_DOC" != "$GRADLE_WRAPPER" ]; then
    fail "Gradle version: AGENTS.md says $(echo $GRADLE_DOC) but gradle-wrapper.properties says ${GRADLE_WRAPPER:-none}"
  fi
fi

#### g. Gradle wrapper jar 的 sha256

# 当前固定值 3b8a2577… 等于官方 9.8.2 发布的 wrapper jar 校验和
# （https://services.gradle.org/distributions/gradle-<版本>-wrapper.jar.sha256，官方站只发 .sha256）。
# 升级 Gradle：先用旧版本跑一次 wrapper 任务改指向，再用新版本跑一次生成 jar 与 gradlew 脚本
# （新版本自带的 kotlin-dsl 插件要先补进 verification-metadata），核对 jar 的 sha256 等于官方 .sha256
# 后更新下面的值。不要从 github.com/gradle/gradle 取 gradlew：那是 Gradle 自己仓库定制过的脚本
WRAPPER_JAR_SHA256=3b8a25775a69158b5ad2b1d17a80a88dc7b40a352a73eb27d06c612a7ce68e98
WRAPPER_JAR_ACTUAL=$(shasum -a 256 gradle/wrapper/gradle-wrapper.jar | cut -d' ' -f1)
if [ "$WRAPPER_JAR_ACTUAL" != "$WRAPPER_JAR_SHA256" ]; then
  fail "gradle-wrapper.jar sha256 is $WRAPPER_JAR_ACTUAL but check_versions.sh pins $WRAPPER_JAR_SHA256"
fi

####

if [ $FAILED -ne 0 ]; then
  echo ">> version consistency check FAILED" >&2
  exit 1
fi
echo ">> version consistency check OK"
