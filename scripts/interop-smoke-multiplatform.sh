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
#
# Pass one or more backend targets (jvm native js wasm) to verify a subset.
# With no arguments all four backends are verified.
set -eu

ROOT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
TMP_ROOT=$(mktemp -d "${TMPDIR:-/tmp}/kgit-multiplatform.XXXXXX")
trap 'rm -rf "$TMP_ROOT"' EXIT HUP INT TERM

if [ "$#" -eq 0 ]; then
    set -- jvm native js wasm
fi

for target in "$@"; do
    case "$target" in
        jvm|native|js|wasm) ;;
        *)
            echo "unknown backend target: $target" >&2
            echo "usage: $0 [jvm] [native] [js] [wasm]" >&2
            exit 2
            ;;
    esac
done

command -v git >/dev/null 2>&1 || {
    echo "git is required" >&2
    exit 2
}

EMPTY_CONFIG="$TMP_ROOT/empty-gitconfig"
: >"$EMPTY_CONFIG"
FAKE_HOME="$TMP_ROOT/home"
mkdir -p "$FAKE_HOME/.config"

# Isolate git and kGit from user/system configuration and inherited config
# overrides so every backend sees the same deterministic environment.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY \
    GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_EXTERNAL_DIFF GIT_DIFF_OPTS \
    GIT_CONFIG_COUNT GIT_CONFIG_PARAMETERS 2>/dev/null || true
for config_var in $(env | sed -n \
    -e 's/^\(GIT_CONFIG_KEY_[0-9][0-9]*\)=.*/\1/p' \
    -e 's/^\(GIT_CONFIG_VALUE_[0-9][0-9]*\)=.*/\1/p'); do
    unset "$config_var"
done
HOME="$FAKE_HOME"
XDG_CONFIG_HOME="$FAKE_HOME/.config"
GIT_CONFIG_GLOBAL="$EMPTY_CONFIG"
GIT_CONFIG_NOSYSTEM=1
export HOME XDG_CONFIG_HOME GIT_CONFIG_GLOBAL GIT_CONFIG_NOSYSTEM

JVM="$ROOT_DIR/kgit-cli-launcher/build/install/kgit-cli/bin/kgit-cli"
JS_MAIN="$ROOT_DIR/kgit-cli/build/compileSync/js/main/developmentExecutable/kotlin/kgit-kgit-cli.js"
WASM_MAIN="$ROOT_DIR/kgit-cli/build/compileSync/wasmJs/main/developmentExecutable/kotlin/kgit-kgit-cli.mjs"

HOST_OS=$(uname -s)
HOST_ARCH=$(uname -m)

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

quote_sh() {
    printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

make_node_launcher() {
    name=$1
    main=$2
    script="$TMP_ROOT/$name"
    quoted_main=$(quote_sh "$main")
    {
        echo '#!/bin/sh'
        printf 'exec node %s "$@"\n' "$quoted_main"
    } >"$script"
    chmod +x "$script"
    printf '%s\n' "$script"
}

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

for target in "$@"; do
    case "$target" in
        jvm)
            [ -x "$JVM" ] || fail "JVM CLI missing; run ./gradlew :kgit-cli-launcher:installDist"
            verify jvm "$JVM"
            ;;
        native)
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
            [ -x "$NATIVE" ] || fail "native CLI missing; run ./gradlew :kgit-cli:$NATIVE_GRADLE_TASK"
            verify native "$NATIVE"
            ;;
        js)
            command -v node >/dev/null 2>&1 || fail "Node.js 24+ is required for JS/Wasm backends"
            [ -f "$JS_MAIN" ] || fail "JS CLI missing; run ./gradlew :kgit-cli:jsDevelopmentExecutableCompileSync"
            JS_LAUNCHER=$(make_node_launcher kgit-js "$JS_MAIN")
            verify js "$JS_LAUNCHER"
            ;;
        wasm)
            command -v node >/dev/null 2>&1 || fail "Node.js 24+ is required for JS/Wasm backends"
            [ -f "$WASM_MAIN" ] || fail "Wasm CLI missing; run ./gradlew :kgit-cli:wasmJsDevelopmentExecutableCompileSync"
            WASM_LAUNCHER=$(make_node_launcher kgit-wasm "$WASM_MAIN")
            verify wasm "$WASM_LAUNCHER"
            ;;
    esac
done

echo "All requested kGit CLI smoke checks passed: $*"
