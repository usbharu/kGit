#!/bin/sh
# Multiplatform kGit interoperability smoke test.
#
# Prerequisites (from the repository root):
#   ./gradlew :kgit-cli-launcher:installDist \
#             :kgit-cli:linkDebugExecutableMacosArm64 \
#             :kgit-cli:jsDevelopmentExecutableCompileSync \
#             :kgit-cli:wasmJsDevelopmentExecutableCompileSync
#
# On Linux x86_64 use :kgit-cli:linkDebugExecutableLinuxX64 instead of the
# macOS Arm64 native link task. Native smoke coverage is available on Darwin
# arm64 and Linux x86_64.
# Requires git and, for JS/Wasm, Node.js 24+.
set -eu

ROOT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
TMP_ROOT=$(mktemp -d "${TMPDIR:-/tmp}/kgit-multiplatform.XXXXXX")
trap 'rm -rf "$TMP_ROOT"' EXIT HUP INT TERM

command -v git >/dev/null 2>&1 || {
    echo "git is required" >&2
    exit 2
}

JVM="$ROOT_DIR/kgit-cli-launcher/build/install/kgit-cli/bin/kgit-cli"
JS_MAIN="$ROOT_DIR/kgit-cli/build/compileSync/js/main/developmentExecutable/kotlin/kgit-kgit-cli.js"
WASM_MAIN="$ROOT_DIR/kgit-cli/build/compileSync/wasmJs/main/developmentExecutable/kotlin/kgit-kgit-cli.mjs"

HOST_OS=$(uname -s)
HOST_ARCH=$(uname -m)
case "$HOST_OS:$HOST_ARCH" in
    Darwin:arm64)
        NATIVE_TARGET_DIR="macosArm64"
        NATIVE_GRADLE_TASK="linkDebugExecutableMacosArm64"
        NATIVE_LABEL="macOS Arm64"
        ;;
    Linux:x86_64)
        NATIVE_TARGET_DIR="linuxX64"
        NATIVE_GRADLE_TASK="linkDebugExecutableLinuxX64"
        NATIVE_LABEL="Linux x64"
        ;;
    *)
        echo "unsupported native host: $HOST_OS $HOST_ARCH" >&2
        echo "supported hosts are Darwin arm64 and Linux x86_64" >&2
        exit 2
        ;;
esac
NATIVE="$ROOT_DIR/kgit-cli/build/bin/$NATIVE_TARGET_DIR/debugExecutable/kgit-cli.kexe"

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

make_node_launcher() {
    name=$1
    main=$2
    script="$TMP_ROOT/$name"
    {
        echo '#!/bin/sh'
        printf 'exec node "%s" "$@"\n' "$main"
    } >"$script"
    chmod +x "$script"
    printf '%s\n' "$script"
}

[ -x "$JVM" ] || fail "JVM CLI missing; run ./gradlew :kgit-cli-launcher:installDist"
[ -x "$NATIVE" ] || fail "native CLI missing; run ./gradlew :kgit-cli:$NATIVE_GRADLE_TASK"
[ -f "$JS_MAIN" ] || fail "JS CLI missing; run ./gradlew :kgit-cli:jsDevelopmentExecutableCompileSync"
[ -f "$WASM_MAIN" ] || fail "Wasm CLI missing; run ./gradlew :kgit-cli:wasmJsDevelopmentExecutableCompileSync"
command -v node >/dev/null 2>&1 || fail "Node.js is required for JS/Wasm backends"

JS_LAUNCHER=$(make_node_launcher kgit-js "$JS_MAIN")
WASM_LAUNCHER=$(make_node_launcher kgit-wasm "$WASM_MAIN")

verify() {
    label=$1
    cli=$2
    work="$TMP_ROOT/$label"
    mkdir -p "$work"
    cd "$work"

    "$cli" --version >/dev/null || fail "$label: --version failed"
    "$cli" init -q repo || fail "$label: init failed"
    cd repo
    git config user.name "kGit Test"
    git config user.email "kgit@example.com"

    printf 'hello from %s\n' "$label" >hello.txt
    printf '#!/bin/sh\necho hi\n' >run.sh
    chmod +x run.sh
    ln -s hello.txt link.txt

    "$cli" add . || fail "$label: add failed"
    modes=$(git ls-files -s | awk '{print $1}' | sort | tr '\n' ' ')
    [ "$modes" = "100644 100755 120000 " ] || fail "$label: unexpected modes: $modes"

    GIT_AUTHOR_NAME="kGit Test" GIT_AUTHOR_EMAIL="kgit@example.com" \
    GIT_COMMITTER_NAME="kGit Test" GIT_COMMITTER_EMAIL="kgit@example.com" \
    GIT_AUTHOR_DATE='@1700000000 +0000' GIT_COMMITTER_DATE='@1700000000 +0000' \
        "$cli" commit -m "commit from $label" >/dev/null || fail "$label: commit failed"

    git fsck --strict --no-dangling >/dev/null 2>&1 || fail "$label: git fsck rejected repository"
    [ -z "$(git status --porcelain)" ] || fail "$label: git status is not clean"
    [ "$("$cli" status --porcelain)" = "" ] || fail "$label: kgit status is not clean"
    [ "$("$cli" log --oneline)" = "$(git log --oneline)" ] || fail "$label: log mismatch"

    printf 'PASS: %s backend accepted by git\n' "$label"
}

verify jvm "$JVM"
verify native "$NATIVE"
verify js "$JS_LAUNCHER"
verify wasm "$WASM_LAUNCHER"

echo "All kGit CLI backends passed (JVM, $NATIVE_LABEL, JS/Node, Wasm/Node)."
