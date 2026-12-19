#!/usr/bin/env bash
#
# install-deps.sh
#
# Installs everything needed to build the JT Control Android app on Arch,
# Debian/Ubuntu or Fedora:
#
#   - a JDK 17-21 (Gradle 8.7 cannot run on newer Java releases)
#   - unzip and curl
#   - Android SDK command-line tools, platform-tools, platform 34 and
#     build-tools 34.0.0
#   - Gradle 8.7 (AGP 8.5 does not support Gradle 9)
#
# It also writes android/local.properties so Gradle finds the SDK.
#
# Usage:
#   ./install-deps.sh [--check] [--sdk-dir DIR] [--gradle-dir DIR]
#
# Environment:
#   ANDROID_HOME           SDK location (default: $HOME/Android/Sdk)
#   JT_CONTROL_GRADLE_DIR  where Gradle is unpacked (default: $HOME/gradle)

set -u

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
GRADLE_ROOT="${JT_CONTROL_GRADLE_DIR:-$HOME/gradle}"
GRADLE_VERSION="8.7"
GRADLE_HOME="$GRADLE_ROOT/gradle-$GRADLE_VERSION"
CMDLINE_TOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
GRADLE_URL="https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
ANDROID_PLATFORM="platforms;android-34"
BUILD_TOOLS="build-tools;34.0.0"

CHECK_ONLY=0
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$SCRIPT_DIR"

usage() {
    cat <<'EOF'
Usage: install-deps.sh [--check] [--sdk-dir DIR] [--gradle-dir DIR]

Installs the build dependencies for the JT Control APK (Arch / Debian /
Fedora): JDK 17-21, unzip, curl, the Android SDK (platform 34, build-tools
34.0.0, platform-tools) and Gradle 8.7.

Options:
  --check          report what is installed and what is missing, then exit
  --sdk-dir DIR    Android SDK location (default: $ANDROID_HOME or
                   $HOME/Android/Sdk)
  --gradle-dir DIR where Gradle is unpacked (default: $HOME/gradle)
  -h, --help       show this help
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --check)
            CHECK_ONLY=1
            shift
            ;;
        --sdk-dir)
            SDK_DIR="${2:?--sdk-dir needs a directory}"
            shift 2
            ;;
        --sdk-dir=*)
            SDK_DIR="${1#*=}"
            shift
            ;;
        --gradle-dir)
            GRADLE_ROOT="${2:?--gradle-dir needs a directory}"
            GRADLE_HOME="$GRADLE_ROOT/gradle-$GRADLE_VERSION"
            shift 2
            ;;
        --gradle-dir=*)
            GRADLE_ROOT="${1#*=}"
            GRADLE_HOME="$GRADLE_ROOT/gradle-$GRADLE_VERSION"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "error: unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

# Distro detection, same families as the other JT install helpers.
DISTRO_ID="unknown"
DISTRO_LIKE=""
if [ -r /etc/os-release ]; then
    # shellcheck disable=SC1091
    . /etc/os-release
    DISTRO_ID="${ID:-unknown}"
    DISTRO_LIKE="${ID_LIKE:-}"
fi

case " $DISTRO_ID $DISTRO_LIKE " in
    *arch*|*manjaro*|*endeavouros*|*artix*)
        PKG_FAMILY=arch
        PACKAGES=(unzip curl)
        JDK_PACKAGES=(jdk21-openjdk jdk17-openjdk)
        ;;
    *debian*|*ubuntu*|*mint*|*pop*)
        PKG_FAMILY=debian
        PACKAGES=(unzip curl ca-certificates)
        JDK_PACKAGES=(openjdk-21-jdk-headless openjdk-17-jdk-headless)
        ;;
    *fedora*|*rhel*|*centos*|*rocky*|*alma*)
        PKG_FAMILY=fedora
        PACKAGES=(unzip curl)
        JDK_PACKAGES=(java-21-openjdk-devel java-17-openjdk-devel)
        ;;
    *)
        PKG_FAMILY=unknown
        PACKAGES=()
        JDK_PACKAGES=()
        ;;
esac

# First installed JDK whose major version Gradle 8.7 supports (17..22).
find_jdk() {
    candidates=()
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
        candidates+=("$JAVA_HOME")
    fi
    for dir in /usr/lib/jvm/*; do
        [ -x "$dir/bin/java" ] && candidates+=("$dir")
    done
    for dir in "${candidates[@]}"; do
        version=$("$dir/bin/java" -version 2>&1 \
            | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1)
        [ -n "$version" ] || continue
        if [ "$version" -ge 17 ] && [ "$version" -le 22 ]; then
            echo "$dir"
            return 0
        fi
    done
    return 1
}

SDKMANAGER="$SDK_DIR/cmdline-tools/latest/bin/sdkmanager"

if [ "$CHECK_ONLY" -eq 1 ]; then
    echo "build dependency check"
    echo "detected distro : $DISTRO_ID ($PKG_FAMILY)"
    echo
    echo "Android SDK     : $SDK_DIR"
    if [ -x "$SDKMANAGER" ]; then
        echo "  [ok]      sdkmanager"
    else
        echo "  [MISSING] sdkmanager"
    fi
    if [ -d "$SDK_DIR/platforms/android-34" ]; then
        echo "  [ok]      platform android-34"
    else
        echo "  [MISSING] platform android-34"
    fi
    if [ -d "$SDK_DIR/build-tools/34.0.0" ]; then
        echo "  [ok]      build-tools 34.0.0"
    else
        echo "  [MISSING] build-tools 34.0.0"
    fi
    if [ -d "$SDK_DIR/platform-tools" ]; then
        echo "  [ok]      platform-tools"
    else
        echo "  [MISSING] platform-tools"
    fi
    echo
    echo "Gradle          : $GRADLE_HOME"
    if [ -x "$GRADLE_HOME/bin/gradle" ]; then
        echo "  [ok]      gradle $GRADLE_VERSION"
    else
        echo "  [MISSING] gradle $GRADLE_VERSION"
    fi
    echo
    echo "commands:"
    for c in unzip curl; do
        if command -v "$c" >/dev/null 2>&1; then
            echo "  [ok]      $c"
        else
            echo "  [MISSING] $c"
        fi
    done
    if JDK_HOME_FOUND=$(find_jdk); then
        echo "  [ok]      java ($JDK_HOME_FOUND)"
    else
        echo "  [MISSING] java 17-21"
    fi
    exit 0
fi

# ---------------------------------------------------------------------------
# System packages (single elevated pass, one password prompt)
# ---------------------------------------------------------------------------

if [ "$PKG_FAMILY" = unknown ]; then
    echo "note: automatic package installation is not supported on this distro;" >&2
    echo "      install unzip, curl and a JDK 17-21 yourself." >&2
else
    if command -v doas >/dev/null 2>&1; then
        PRIV=(doas)
    elif command -v sudo >/dev/null 2>&1; then
        PRIV=(sudo)
    else
        echo "error: neither doas nor sudo is available" >&2
        exit 1
    fi

    worker="$(mktemp "${TMPDIR:-/tmp}/install-jtcontrol-deps.XXXXXX")"
    trap 'rm -f "$worker"' EXIT
    cat > "$worker" <<'WORKER'
#!/usr/bin/env bash
set -u
family=$1; shift
packages=()
while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do
    packages+=("$1")
    shift
done
shift
jdk_packages=("$@")

install_jdk() {
    for pkg in "${jdk_packages[@]}"; do
        echo "--> installing $pkg"
        case "$family" in
            arch)   pacman -S --needed --noconfirm "$pkg" && return 0 ;;
            debian) DEBIAN_FRONTEND=noninteractive apt-get install -y "$pkg" && return 0 ;;
            fedora) dnf install -y "$pkg" && return 0 ;;
        esac
    done
    return 1
}

case "$family" in
    arch)
        pacman -S --needed --noconfirm "${packages[@]}" || exit 1
        ;;
    debian)
        apt-get update -qq || exit 1
        DEBIAN_FRONTEND=noninteractive apt-get install -y "${packages[@]}" || exit 1
        ;;
    fedora)
        dnf install -y "${packages[@]}" || exit 1
        ;;
esac
install_jdk || exit 1
WORKER
    chmod 644 "$worker"

    echo "==> installing packages ($PKG_FAMILY)"
    if ! "${PRIV[@]}" bash "$worker" "$PKG_FAMILY" \
            "${PACKAGES[@]}" -- "${JDK_PACKAGES[@]}"; then
        echo "error: package installation failed" >&2
        exit 1
    fi
fi

if ! JDK_HOME=$(find_jdk); then
    echo "error: no JDK 17-21 found; Gradle $GRADLE_VERSION cannot run on newer Java" >&2
    exit 1
fi
echo "==> using JDK: $JDK_HOME"

# ---------------------------------------------------------------------------
# Android SDK
# ---------------------------------------------------------------------------

mkdir -p "$SDK_DIR/cmdline-tools"
if [ ! -x "$SDKMANAGER" ]; then
    echo "==> downloading Android command-line tools"
    tmp="$(mktemp -d "${TMPDIR:-/tmp}/android-cmdline.XXXXXX")"
    trap 'rm -rf "$tmp"' EXIT
    if ! curl -fL --progress-bar -o "$tmp/tools.zip" "$CMDLINE_TOOLS_URL"; then
        echo "error: could not download $CMDLINE_TOOLS_URL" >&2
        exit 1
    fi
    unzip -q "$tmp/tools.zip" -d "$tmp"
    rm -rf "$SDK_DIR/cmdline-tools/latest"
    mv "$tmp/cmdline-tools" "$SDK_DIR/cmdline-tools/latest"
    rm -rf "$tmp"
    trap - EXIT
fi

echo "==> accepting Android SDK licenses"
yes | JAVA_HOME="$JDK_HOME" "$SDKMANAGER" --sdk_root="$SDK_DIR" --licenses >/dev/null

echo "==> installing Android SDK packages"
if ! JAVA_HOME="$JDK_HOME" "$SDKMANAGER" --sdk_root="$SDK_DIR" \
        "platform-tools" "$ANDROID_PLATFORM" "$BUILD_TOOLS"; then
    echo "error: sdkmanager failed" >&2
    exit 1
fi

printf 'sdk.dir=%s\n' "$SDK_DIR" > "$PROJECT_DIR/local.properties"

# ---------------------------------------------------------------------------
# Gradle
# ---------------------------------------------------------------------------

if [ ! -x "$GRADLE_HOME/bin/gradle" ]; then
    echo "==> downloading Gradle $GRADLE_VERSION"
    mkdir -p "$GRADLE_ROOT"
    tmp="$(mktemp -d "${TMPDIR:-/tmp}/gradle.XXXXXX")"
    trap 'rm -rf "$tmp"' EXIT
    if ! curl -fL --progress-bar -o "$tmp/gradle.zip" "$GRADLE_URL"; then
        echo "error: could not download $GRADLE_URL" >&2
        exit 1
    fi
    unzip -q "$tmp/gradle.zip" -d "$GRADLE_ROOT"
    rm -rf "$tmp"
    trap - EXIT
fi

# ---------------------------------------------------------------------------
# Done
# ---------------------------------------------------------------------------

echo
echo "all dependencies installed."
echo
echo "Build the app with:"
echo "  cd $PROJECT_DIR"
echo "  JAVA_HOME=$JDK_HOME $GRADLE_HOME/bin/gradle assembleDebug"
echo
echo "The APK ends up in app/build/outputs/apk/debug/app-debug.apk."
echo "Release builds are signed with keystore.properties if it exists."
