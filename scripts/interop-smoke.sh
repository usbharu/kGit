#!/bin/sh
# End-to-end interoperability smoke test between kGit and the git CLI.
#
# Requirements:
#   - git 2.56.0 (or a reasonably recent git) on PATH
#   - a built kGit CLI. Build it with:
#       ./gradlew :kgit-cli-launcher:installDist
#     Override the executable with KGIT=/path/to/kgit-cli.
#
# The script creates a temporary repository, exercises init/add/commit/log/diff,
# gc and clone, and verifies each result with git. It never touches an existing
# repository.

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
ROOT_DIR=$(dirname "$SCRIPT_DIR")
KGIT=${KGIT:-"$ROOT_DIR/kgit-cli-launcher/build/install/kgit-cli/bin/kgit-cli"}

if ! command -v git >/dev/null 2>&1; then
    echo "error: git is required on PATH" >&2
    exit 2
fi
if [ ! -x "$KGIT" ]; then
    echo "error: kGit CLI not found or not executable: $KGIT" >&2
    echo "       build it with: ./gradlew :kgit-cli-launcher:installDist" >&2
    echo "       or set KGIT=/path/to/kgit-cli" >&2
    exit 2
fi

TMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/kgit-interop.XXXXXX")
cleanup() {
    rm -rf "$TMP_DIR"
}
trap cleanup 0 1 2 15

EMPTY_CONFIG="$TMP_DIR/empty-gitconfig"
: >"$EMPTY_CONFIG"
FAKE_HOME="$TMP_DIR/home"
mkdir -p "$FAKE_HOME/.config"

# Ignore user/system configuration so diff prefixes and external diff helpers
# cannot change the comparison results. Also clear GIT_CONFIG_COUNT overrides
# and any inherited HOME/XDG settings for both git and kGit.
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

gitc() {
    GIT_CONFIG_GLOBAL="$EMPTY_CONFIG" \
    GIT_CONFIG_NOSYSTEM=1 \
    GIT_TERMINAL_PROMPT=0 \
    GIT_PAGER=cat \
    git "$@"
}

kg_in() {
    kg_dir=$1
    shift
    (
        cd "$kg_dir" && \
        HOME="$FAKE_HOME" \
        XDG_CONFIG_HOME="$FAKE_HOME/.config" \
        GIT_CONFIG_GLOBAL="$EMPTY_CONFIG" \
        GIT_CONFIG_NOSYSTEM=1 \
            "$KGIT" "$@"
    )
}

git_in() {
    git_dir=$1
    shift
    (cd "$git_dir" && gitc "$@")
}

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

pass() {
    echo "PASS: $*"
}

assert_same() {
    assert_name=$1
    assert_expected=$2
    assert_actual=$3
    if [ "$assert_expected" != "$assert_actual" ]; then
        echo "FAIL: $assert_name" >&2
        echo "--- expected ---" >&2
        printf '%s\n' "$assert_expected" >&2
        echo "--- actual ---" >&2
        printf '%s\n' "$assert_actual" >&2
        exit 1
    fi
}

assert_empty() {
    assert_name=$1
    assert_value=$2
    if [ -n "$assert_value" ]; then
        echo "FAIL: $assert_name" >&2
        printf '%s\n' "$assert_value" >&2
        exit 1
    fi
}

# Deterministic identities/dates make log comparisons byte-for-byte stable.
GIT_AUTHOR_NAME="kGit Smoke"
GIT_AUTHOR_EMAIL="smoke@example.com"
GIT_COMMITTER_NAME="kGit Smoke"
GIT_COMMITTER_EMAIL="smoke@example.com"
GIT_AUTHOR_DATE="@1700000000 +0000"
GIT_COMMITTER_DATE="@1700000000 +0000"
export GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL \
    GIT_AUTHOR_DATE GIT_COMMITTER_DATE

REPO="$TMP_DIR/repo"
CLONE="$TMP_DIR/clone"

kg_in "$TMP_DIR" init -q "$REPO"
printf 'hello\n' >"$REPO/regular.txt"
printf '#!/bin/sh\necho kGit\n' >"$REPO/executable.sh"
chmod +x "$REPO/executable.sh"
ln -s regular.txt "$REPO/link.txt"

kg_in "$REPO" add .
kg_in "$REPO" commit -m "initial commit" >/dev/null

git_in "$REPO" fsck --strict
pass "git fsck --strict accepts kGit init/add/commit output"

assert_empty "git status is clean after kGit commit" \
    "$(git_in "$REPO" status --porcelain)"
pass "git status --porcelain is clean"

assert_same "git log sees the kGit commit" "initial commit" \
    "$(git_in "$REPO" log -1 --format=%s)"
pass "git log sees the kGit commit"

assert_same "kgit log --oneline matches git log --oneline" \
    "$(git_in "$REPO" log --oneline)" \
    "$(kg_in "$REPO" log --oneline)"
pass "kgit log --oneline matches git log --oneline"

# Modify a tracked file and compare the unified diff exactly. Global config is
# already empty; the -c overrides document the two settings that commonly alter
# paths and external diff output.
printf 'hello\nworld\n' >"$REPO/regular.txt"
kgit_diff=$(kg_in "$REPO" diff --no-color)
git_diff=$(git_in "$REPO" -c diff.mnemonicPrefix=false -c diff.noprefix=false \
    diff --no-color)
assert_same "kgit diff matches git diff" "$git_diff" "$kgit_diff"
pass "kgit diff matches git diff after a worktree modification"

# gc must produce a pack that git accepts, and the repository must still pass
# fsck after loose objects are removed.
kg_in "$REPO" gc >/dev/null
pack_count=0
for idx in "$REPO"/.git/objects/pack/*.idx; do
    [ -e "$idx" ] || break
    git_in "$REPO" verify-pack -s "$idx" >/dev/null
    pack_count=$((pack_count + 1))
done
[ "$pack_count" -gt 0 ] || fail "kgit gc did not create a pack index"
git_in "$REPO" fsck --strict
pass "git verify-pack and git fsck --strict accept the kGit pack"

kg_in "$TMP_DIR" clone -q repo clone
git_in "$CLONE" fsck --strict
assert_empty "git status is clean in the kGit clone" \
    "$(git_in "$CLONE" status --porcelain)"
assert_same "the clone has the source commit" \
    "$(kg_in "$REPO" rev-parse HEAD)" \
    "$(git_in "$CLONE" rev-parse HEAD)"
assert_same "kgit log --oneline works in the clone" \
    "$(git_in "$CLONE" log --oneline)" \
    "$(kg_in "$CLONE" log --oneline)"
pass "kgit clone is accepted by git fsck and git status"

echo "All kGit interoperability smoke checks passed."
