#!/usr/bin/env bash
set -euo pipefail

SRC_DIR="$(cd "$(dirname "$0")" && pwd)"
HOST_DIR="$(cd "$SRC_DIR/.." && pwd)"
REPO_ROOT="$(cd "$HOST_DIR/.." && pwd)"
BUILD_DIR="$HOST_DIR/build"
cd "$REPO_ROOT"

if [ "$#" -gt 0 ]; then
    echo "Unknown argument: $1" >&2
    exit 2
fi

jdk_version_raw() {
    local bin="$1"
    [ -n "$bin" ] && [ -x "$bin/javac" ] && [ -x "$bin/jar" ] && [ -x "$bin/java" ] || return 1
    local out first raw
    out="$("$bin/javac" -version 2>&1 || true)"
    first="${out%%$'\n'*}"
    first="${first%$'\r'}"
    raw="$(printf '%s\n' "$first" | sed -nE 's/^.*javac[[:space:]]+([0-9][^[:space:]]*).*$/\1/p')"
    [ -n "$raw" ] || return 1
    printf '%s\n' "$raw"
}

jdk_major_from_raw() {
    local raw="$1"
    printf '%s\n' "$raw" | sed -nE 's/^([0-9]+).*$/\1/p'
}

is_jdk25_bin() {
    local raw major
    raw="$(jdk_version_raw "$1")" || return 1
    major="$(jdk_major_from_raw "$raw")"
    [ -n "$major" ] && [ "$major" -ge 25 ]
}

find_jdk25_bin() {
    local c
    local candidates=(
        "${MARROW_JDK25_HOME:+$MARROW_JDK25_HOME/bin}"
        "${MARROW_JDK_HOME:+$MARROW_JDK_HOME/bin}"
        "${JAVA_HOME:+$JAVA_HOME/bin}"
    )
    if [ -n "${MARROW_PRISM_DIR:-}" ]; then
        candidates+=(
            "$MARROW_PRISM_DIR/java/java-runtime-epsilon/bin"
            "$MARROW_PRISM_DIR/java/java-runtime-epsilon/java.bundle/Contents/Home/bin"
        )
    fi
    if [ "$(uname -s)" = "Darwin" ]; then
        candidates+=(
            "$HOME/Library/Application Support/PrismLauncher/java/java-runtime-epsilon/bin"
            "$HOME/Library/Application Support/PrismLauncher/java/java-runtime-epsilon/java.bundle/Contents/Home/bin"
            "/opt/homebrew/opt/openjdk@25/bin"
            "/usr/local/opt/openjdk@25/bin"
        )
        if [ -x /usr/libexec/java_home ]; then
            local mac25
            mac25="$(/usr/libexec/java_home -v 25 2>/dev/null || true)"
            [ -n "$mac25" ] && candidates+=("$mac25/bin")
        fi
    else
        candidates+=("$HOME/.local/share/PrismLauncher/java/java-runtime-epsilon/bin")
        for d in /usr/lib/jvm/*25* /opt/java/*25*; do
            [ -d "$d/bin" ] && candidates+=("$d/bin")
        done
    fi
    for c in "${candidates[@]}"; do
        if [ -n "$c" ] && is_jdk25_bin "$c"; then
            printf '%s\n' "$c"
            return 0
        fi
    done
    if command -v javac >/dev/null 2>&1; then
        c="$(dirname "$(command -v javac)")"
        if is_jdk25_bin "$c"; then
            printf '%s\n' "$c"
            return 0
        fi
    fi
    return 1
}

find_blood_bin() {
    local repo_root="$1"
    if [ -n "${MARROW_BLOOD:-}" ] && [ -f "$MARROW_BLOOD" ]; then
        printf '%s\n' "$MARROW_BLOOD"
        return 0
    fi
    local roots=()
    if [ -n "$repo_root" ]; then
        roots+=("$repo_root")
        if [ -f "$repo_root/.git" ]; then
            local line git_dir rel common_dir parent
            line="$(tr -d '\r\n' < "$repo_root/.git")"
            case "$line" in
                gitdir:*)
                    git_dir="${line#gitdir:}"
                    git_dir="${git_dir#"${git_dir%%[![:space:]]*}"}"
                    case "$git_dir" in
                        /*|[A-Za-z]:/*|[A-Za-z]:\\*) ;;
                        *) git_dir="$repo_root/$git_dir" ;;
                    esac
                    if [ -f "$git_dir/commondir" ]; then
                        rel="$(tr -d '\r\n' < "$git_dir/commondir")"
                        case "$rel" in
                            /*|[A-Za-z]:/*|[A-Za-z]:\\*) common_dir="$rel" ;;
                            *) common_dir="$git_dir/$rel" ;;
                        esac
                        if [ -d "$common_dir" ]; then
                            parent="$(cd "$common_dir/.." && pwd)"
                            [ -n "$parent" ] && roots+=("$parent")
                        fi
                    fi
                    ;;
            esac
        fi
    fi
    local r c
    for r in "${roots[@]}"; do
        for c in \
            "$r/.toolchain/blood/blood" \
            "$r/.toolchain/blood/bin/blood" \
            "$r/.toolchain/blood-win/bin/blood.exe"; do
            if [ -f "$c" ]; then
                printf '%s\n' "$c"
                return 0
            fi
        done
    done
    if command -v blood >/dev/null 2>&1; then
        command -v blood
        return 0
    fi
    return 1
}

if ! JDK_BIN="$(find_jdk25_bin)"; then
    echo "JDK 25+ is required. Set MARROW_JDK25_HOME, MARROW_JDK_HOME, or JAVA_HOME." >&2
    exit 1
fi
JDK_VER="$(jdk_version_raw "$JDK_BIN")"
JDK_MAJOR="$(jdk_major_from_raw "$JDK_VER")"
JAVAC="$JDK_BIN/javac"
JAVA="$JDK_BIN/java"
JAR="$JDK_BIN/jar"
echo "[build-core] JDK $JDK_MAJOR: $JDK_BIN"

# Static hygiene gate.
if LC_ALL=C grep -rn $'\xe2\x80\x94' "$SRC_DIR" >/dev/null 2>&1; then
    echo "Hygiene failure: U+2014 em dash found under $SRC_DIR" >&2
    exit 1
fi
if grep -rnE 'catch[[:space:]]*\([[:space:]]*Throwable[[:space:]]+[A-Za-z0-9_]+[[:space:]]*\)[[:space:]]*\{[[:space:]]*\}' "$SRC_DIR" --include='*.java' >/dev/null 2>&1; then
    echo "Hygiene failure: empty catch (Throwable) block under $SRC_DIR" >&2
    exit 1
fi
if grep -rnE '[A-Za-z]:\\Users\\' "$SRC_DIR" --include='*.java' >/dev/null 2>&1; then
    echo "Hygiene failure: hardcoded user path under $SRC_DIR" >&2
    exit 1
fi
for script in "$SRC_DIR/build-core.sh" "$SRC_DIR/build-core.ps1"; do
    if [ -f "$script" ] && LC_ALL=C grep -q $'\r' "$script"; then
        echo "Hygiene failure: CRLF line ending found in $script" >&2
        exit 1
    fi
done

BRIDGE_CLASSES="$BUILD_DIR/core-classes-bridge"
AGENT_CLASSES="$BUILD_DIR/core-classes-agent"
TEST_CLASSES="$BUILD_DIR/core-classes-test"
BRIDGE_JAR="$BUILD_DIR/marrow-bridge-core.jar"
AGENT_JAR="$BUILD_DIR/marrow-agent-core.jar"
MANIFEST="$BUILD_DIR/core-MANIFEST.MF"

rm -rf "$BRIDGE_CLASSES" "$AGENT_CLASSES" "$TEST_CLASSES" "$BRIDGE_JAR" "$AGENT_JAR" "$MANIFEST"
mkdir -p "$BRIDGE_CLASSES" "$AGENT_CLASSES/META-INF" "$TEST_CLASSES"
JAVAC_FLAGS=(--release 25 -Xlint:all -Werror)

SRC_LIST_DIR="${TMPDIR:-/tmp}"
SRC_LIST_TMP="$(mktemp "${SRC_LIST_DIR%/}/marrow-build-core.XXXXXX")"
trap 'rm -f "$SRC_LIST_TMP"' EXIT

# 1. Compile marrow-bridge-core.jar (JDK 25, java.base only).
BRIDGE_SRC=()
find "$SRC_DIR/bridge" -name '*.java' | sort > "$SRC_LIST_TMP"
while IFS= read -r f; do BRIDGE_SRC+=("$f"); done < "$SRC_LIST_TMP"
"$JAVAC" "${JAVAC_FLAGS[@]}" -d "$BRIDGE_CLASSES" "${BRIDGE_SRC[@]}"
"$JAR" --create --file "$BRIDGE_JAR" -C "$BRIDGE_CLASSES" .
"$JAR" --validate --file "$BRIDGE_JAR"

# 2. Compile hostcore classes (JDK 25, FFM-only).
MAIN_SRC=()
find "$SRC_DIR/main/java" -name '*.java' | sort > "$SRC_LIST_TMP"
while IFS= read -r f; do MAIN_SRC+=("$f"); done < "$SRC_LIST_TMP"
"$JAVAC" "${JAVAC_FLAGS[@]}" -cp "$BRIDGE_JAR" -d "$AGENT_CLASSES" "${MAIN_SRC[@]}"

# 2b. Optionally compile direct-typed Minecraft 26.4.1 adapter when MARROW_MC264_CP is set.
if [ -n "${MARROW_MC264_CP:-}" ]; then
    MC264_SRC=()
    find "$SRC_DIR/mc264/java" -name '*.java' | sort > "$SRC_LIST_TMP"
    while IFS= read -r f; do MC264_SRC+=("$f"); done < "$SRC_LIST_TMP"
    "$JAVAC" --release 25 -Xlint:all,-classfile,-path -Werror -cp "$BRIDGE_JAR:$AGENT_CLASSES:$MARROW_MC264_CP" -d "$AGENT_CLASSES" "${MC264_SRC[@]}"
    echo "[build-core] compiled com.marrow.mc264 (${#MC264_SRC[@]} files)"
fi

# 3. Package marrow-agent-core.jar and validate it.
cp "$BRIDGE_JAR" "$AGENT_CLASSES/META-INF/marrow-bridge-core.jar"
printf 'Manifest-Version: 1.0\nPremain-Class: com.marrow.hostcore.HostCoreAgent\nAgent-Class: com.marrow.hostcore.HostCoreAgent\nMain-Class: com.marrow.hostcore.HostCoreAgent\nBoot-Class-Path: marrow-bridge-core.jar\nClass-Path: marrow-bridge-core.jar\nEnable-Native-Access: ALL-UNNAMED\n\n' > "$MANIFEST"
"$JAR" --create --file "$AGENT_JAR" --manifest "$MANIFEST" -C "$AGENT_CLASSES" .
"$JAR" --validate --file "$AGENT_JAR"

# 4. Compile all hostcore test suites (JDK 25).
TEST_SRC=()
find "$SRC_DIR/test" -name '*.java' | sort > "$SRC_LIST_TMP"
while IFS= read -r f; do TEST_SRC+=("$f"); done < "$SRC_LIST_TMP"
"$JAVAC" "${JAVAC_FLAGS[@]}" -cp "$BRIDGE_JAR:$AGENT_JAR" -d "$TEST_CLASSES" "${TEST_SRC[@]}"

# Every *Test.java with a main method is a suite.
SUITES=()
find "$SRC_DIR/test/com/marrow/hostcore" -maxdepth 1 -type f -name '*Test.java' | sort > "$SRC_LIST_TMP"
while IFS= read -r f; do
    if tr '\r\n' '  ' < "$f" | grep -E '(^|[^A-Za-z0-9_])public[[:space:]]+static[[:space:]]+void[[:space:]]+main[[:space:]]*\(' >/dev/null; then
        base="$(basename "$f")"
        SUITES+=("com.marrow.hostcore.${base%.java}")
    fi
done < "$SRC_LIST_TMP"
if [ "${#SUITES[@]}" -eq 0 ]; then
    echo "[build-core] no test suites found" >&2
    exit 1
fi
echo "[build-core] ${#SUITES[@]} test suites"

CROSS_ARGS=("--repo" "$REPO_ROOT")
if BLOOD_BIN="$(find_blood_bin "$REPO_ROOT")"; then
    echo "[build-core] Blood: $BLOOD_BIN (CrossLangWireTest --require-real)"
    CROSS_ARGS=("--require-real" "--repo" "$REPO_ROOT" "--blood" "$BLOOD_BIN")
else
    echo "[build-core] Blood not found; CrossLangWireTest will skip Blood dump"
fi

# 5. Run test suites and --self-test on JDK 25.
TEST_CP="$BRIDGE_JAR:$AGENT_JAR:$TEST_CLASSES"
JAVA_FLAGS=(--enable-native-access=ALL-UNNAMED)
for suite in "${SUITES[@]}"; do
    if [ "$suite" = "com.marrow.hostcore.CrossLangWireTest" ]; then
        "$JAVA" "${JAVA_FLAGS[@]}" -ea -cp "$TEST_CP" "$suite" "${CROSS_ARGS[@]}"
    else
        "$JAVA" "${JAVA_FLAGS[@]}" -ea -cp "$TEST_CP" "$suite"
    fi
done
"$JAVA" "${JAVA_FLAGS[@]}" -jar "$AGENT_JAR" --self-test

AGENT_BYTES="$(wc -c < "$AGENT_JAR" | tr -d '[:space:]')"
BRIDGE_BYTES="$(wc -c < "$BRIDGE_JAR" | tr -d '[:space:]')"
echo "[build-core] OK: $BRIDGE_JAR ($BRIDGE_BYTES B), $AGENT_JAR ($AGENT_BYTES B)"
