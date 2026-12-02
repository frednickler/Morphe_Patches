#!/usr/bin/env bash
# =============================================================================
# One-command local patch + zipalign + apksigner + optional ADB install helper
# =============================================================================
# Usage:
#   ./scripts/patch-app.sh <intothedead2|truesurf|swellnet> [options]
#
# Options:
#   --input <path>       Custom input .xapk/.apkm/.zip/.apk (defaults to apps/<app>/apks/)
#   --keystore <path>    Custom keystore path (defaults to ~/.android/debug.keystore)
#   --ks-pass <pass>     Keystore password (default: android)
#   --ks-alias <alias>   Key alias (default: androiddebugkey)
#   --install            Install signed APKs to connected device via `adb install-multiple -r`
#   --keep-unsigned      Keep unsigned intermediate APKs in apps/<app>/output/unsigned/
#   --keep-work          Keep Morphe temporary work dir in apps/<app>/work/
#   -h, --help           Show this help text
# =============================================================================

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'
}

if [[ $# -lt 1 ]] || [[ "$1" == "-h" ]] || [[ "$1" == "--help" ]]; then
  usage
  exit 0
fi

APP_KEY="$1"
shift

case "$APP_KEY" in
  intothedead2) GRADLE_TASK=":patches:runIntoTheDead2PatchRunner" ;;
  truesurf)     GRADLE_TASK=":patches:runTrueSurfPatchRunner" ;;
  swellnet)     GRADLE_TASK=":patches:runSwellnetPatchRunner" ;;
  *)
    echo "Error: Unknown app '$APP_KEY'. Expected one of: intothedead2, truesurf, swellnet" >&2
    exit 1
    ;;
esac

INPUT_PATH=""
KEYSTORE="${HOME}/.android/debug.keystore"
KS_PASS="android"
KS_ALIAS="androiddebugkey"
DO_INSTALL=false
KEEP_UNSIGNED=false
KEEP_WORK=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --input|-i)     INPUT_PATH="$2"; shift 2 ;;
    --keystore)     KEYSTORE="$2"; shift 2 ;;
    --ks-pass)      KS_PASS="$2"; shift 2 ;;
    --ks-alias)     KS_ALIAS="$2"; shift 2 ;;
    --install)      DO_INSTALL=true; shift ;;
    --keep-unsigned) KEEP_UNSIGNED=true; shift ;;
    --keep-work)    KEEP_WORK=true; shift ;;
    -h|--help)      usage; exit 0 ;;
    *)
      echo "Error: Unknown option '$1'" >&2
      usage
      exit 1
      ;;
  esac
done

# -----------------------------------------------------------------------------
# 1. Locate JDK and Android SDK build-tools (zipalign & apksigner)
# -----------------------------------------------------------------------------
if [[ -z "${JAVA_HOME:-}" ]] && ! java -version >/dev/null 2>&1; then
  for candidate in \
    "/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" \
    "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
    /Library/Java/JavaVirtualMachines/*/Contents/Home; do
    if [[ -x "$candidate/bin/java" ]]; then
      export JAVA_HOME="$candidate"
      export PATH="$JAVA_HOME/bin:$PATH"
      break
    fi
  done
fi

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" && -f "$REPO_ROOT/local.properties" ]]; then
  SDK_DIR="$(grep -E '^sdk\.dir=' "$REPO_ROOT/local.properties" | head -n 1 | cut -d'=' -f2- | sed 's/\\:/:/g')"
fi

BUILD_TOOLS_DIR=""
if [[ -n "$SDK_DIR" && -d "$SDK_DIR/build-tools" ]]; then
  LATEST_BT="$(ls -1 "$SDK_DIR/build-tools" | sort -V | tail -n 1)"
  if [[ -n "$LATEST_BT" ]]; then
    BUILD_TOOLS_DIR="$SDK_DIR/build-tools/$LATEST_BT"
  fi
fi

ZIPALIGN="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/}zipalign"
APKSIGNER="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/}apksigner"
ADB="${SDK_DIR:+$SDK_DIR/platform-tools/}adb"

command -v "$ZIPALIGN" >/dev/null 2>&1 || ZIPALIGN="$(command -v zipalign || true)"
command -v "$APKSIGNER" >/dev/null 2>&1 || APKSIGNER="$(command -v apksigner || true)"
command -v "$ADB" >/dev/null 2>&1 || ADB="$(command -v adb || true)"

if [[ -z "$ZIPALIGN" || -z "$APKSIGNER" ]]; then
  echo "Error: Could not find zipalign / apksigner." >&2
  echo "Set ANDROID_HOME or add sdk.dir=/path/to/Android/sdk to local.properties." >&2
  exit 1
fi

# -----------------------------------------------------------------------------
# 2. Ensure signing keystore exists
# -----------------------------------------------------------------------------
if [[ ! -f "$KEYSTORE" ]]; then
  echo "Creating debug keystore at: $KEYSTORE"
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$KS_PASS" \
    -alias "$KS_ALIAS" \
    -keypass "$KS_PASS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

# -----------------------------------------------------------------------------
# 3. Run Gradle Morphe PatchRunner
# -----------------------------------------------------------------------------
GRADLE_ARGS=()
[[ -n "$INPUT_PATH" ]] && GRADLE_ARGS+=("-Pinput=$INPUT_PATH")
[[ "$KEEP_WORK" == "true" ]] && GRADLE_ARGS+=("-PkeepWork=true")

echo "==> Running $GRADLE_TASK ..."
(cd "$REPO_ROOT" && ./gradlew "$GRADLE_TASK" "${GRADLE_ARGS[@]}")

# -----------------------------------------------------------------------------
# 4. Zipalign and sign every APK in apps/<app>/output/unsigned/
# -----------------------------------------------------------------------------
UNSIGNED_DIR="$REPO_ROOT/apps/$APP_KEY/output/unsigned"
SIGNED_DIR="$REPO_ROOT/apps/$APP_KEY/output/signed"

rm -rf "$SIGNED_DIR"
mkdir -p "$SIGNED_DIR"

shopt -s nullglob
APKS=("$UNSIGNED_DIR"/*.apk)
shopt -u nullglob

if [[ ${#APKS[@]} -eq 0 ]]; then
  echo "Error: No patched APKs found in $UNSIGNED_DIR" >&2
  exit 1
fi

SIGNED_APKS=()
echo "==> Aligning and signing ${#APKS[@]} APK(s)..."
for apk in "${APKS[@]}"; do
  base="$(basename "$apk")"
  aligned="$SIGNED_DIR/$base"
  "$ZIPALIGN" -f -p 4 "$apk" "$aligned"
  "$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-pass "pass:$KS_PASS" \
    --ks-key-alias "$KS_ALIAS" \
    --key-pass "pass:$KS_PASS" \
    "$aligned"
  "$APKSIGNER" verify --print-certs "$aligned" >/dev/null
  SIGNED_APKS+=("$aligned")
  echo "  [OK] $base"
done

if [[ "$KEEP_UNSIGNED" != "true" ]]; then
  rm -rf "$UNSIGNED_DIR"
fi

echo "==> Signed APK(s) ready in: $SIGNED_DIR"

# -----------------------------------------------------------------------------
# 5. Optional ADB install-multiple
# -----------------------------------------------------------------------------
if [[ "$DO_INSTALL" == "true" ]]; then
  if [[ -z "$ADB" ]]; then
    echo "Error: adb not found. Install Android platform-tools or add adb to PATH." >&2
    exit 1
  fi
  echo "==> Installing via adb install-multiple -r ..."
  "$ADB" install-multiple -r "${SIGNED_APKS[@]}"
  echo "==> Install complete!"
fi
