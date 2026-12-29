#!/usr/bin/env bash
# Builds the Linux packages (RPM + AppImage) into dist/.
#
# Usage:
#   ./build.sh [version]
#
# Versioning follows the fork scheme: .release-base is the upstream BitChord
# version (e.g. 1.10.1), stable fork releases append a counter (1.10.1.1,
# 1.10.1.2, ...), CI test builds pass an explicit version such as
# 1.10.1.1-test.87.abc1234. With no argument this builds a local snapshot
# named after the next stable version, e.g. 1.10.1.1-local.abc1234, so a
# hand-built package never masquerades as a release.
#
# PACKAGE_BUILD overrides the numeric package build (CI passes 1000+run);
# locally it increments from .build-state so RPM upgrades keep working.
set -euo pipefail
cd "$(dirname "$0")"

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
fi

# JDK 21 is required; honour an existing JAVA_HOME, fall back to the Fedora
# Temurin path only when it actually exists.
if [[ -z "${JAVA_HOME:-}" ]]; then
  for candidate in /usr/lib/jvm/temurin-21-jdk /usr/lib/jvm/*21*; do
    if [[ -x "$candidate/bin/java" ]]; then
      export JAVA_HOME="$candidate"
      break
    fi
  done
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
java_version=$(java -version 2>&1 | head -1)
case "$java_version" in
  *'"21.'*) ;;
  *)
    echo "BitChordLinux needs JDK 21, found: $java_version" >&2
    echo "Set JAVA_HOME to a JDK 21, e.g. export JAVA_HOME=/usr/lib/jvm/temurin-21-jdk" >&2
    exit 1
    ;;
esac

STATE=".build-state"
LAST_BUILD=33
if [[ -f "$STATE" ]]; then
  read -r _ LAST_BUILD < "$STATE" || true
  [[ "$LAST_BUILD" =~ ^[0-9]+$ ]] || LAST_BUILD=33
fi
PACKAGE_BUILD="${PACKAGE_BUILD:-$(( LAST_BUILD + 1 ))}"

if [[ -n "${1:-}" ]]; then
  VERSION="$1"
else
  BASE=$(tr -d '[:space:]' < .release-base)
  LAST_FORK=$(git tag -l "v$BASE.*" 2>/dev/null \
    | grep -E "^v${BASE//./\\.}\.[0-9]+$" | sort -V | tail -1 || true)
  if [[ -n "$LAST_FORK" ]]; then
    COUNTER=$(( ${LAST_FORK##*.} + 1 ))
  else
    COUNTER=1
  fi
  SHA=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)
  VERSION="$BASE.$COUNTER-local.$SHA"
fi
if [[ ! "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?(-[0-9A-Za-z.-]+)?$ ]]; then
  echo "Bad version '$VERSION' (expected e.g. 1.10.1.1 or 1.10.1.1-test.87.abc1234)" >&2
  exit 1
fi

export LISTEN_TOGETHER_SERVER="${LISTEN_TOGETHER_SERVER:-https://bitchord-listen-together.onrender.com}"

# Pinned AppImage tooling, verified by checksum before anything runs.
# Bump deliberately: update version and sha256 together.
APPIMAGETOOL_VERSION="1.9.1"
APPIMAGETOOL_SHA256="ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0"
APPIMAGETOOL="appimagetool-$APPIMAGETOOL_VERSION-x86_64.AppImage"
RUNTIME_VERSION="20251108"
RUNTIME_SHA256="2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d"
RUNTIME="runtime-x86_64-$RUNTIME_VERSION"

fetch_verified() {
  local file="$1" url="$2" sha="$3"
  if [[ ! -f "$file" ]] || ! echo "$sha  $file" | sha256sum -c - > /dev/null 2>&1; then
    echo "Downloading $file"
    curl -fsSL -o "$file.tmp" "$url"
    echo "$sha  $file.tmp" | sha256sum -c - > /dev/null
    mv "$file.tmp" "$file"
  fi
}
fetch_verified "$APPIMAGETOOL" \
  "https://github.com/AppImage/appimagetool/releases/download/$APPIMAGETOOL_VERSION/appimagetool-x86_64.AppImage" \
  "$APPIMAGETOOL_SHA256"
fetch_verified "$RUNTIME" \
  "https://github.com/AppImage/type2-runtime/releases/download/$RUNTIME_VERSION/runtime-x86_64" \
  "$RUNTIME_SHA256"
chmod +x "$APPIMAGETOOL"

# JDK 27 is needed for exactly one thing: its jpackage generates the native
# launcher. The JDK 21 launcher segfaults before the JVM starts when the
# kernel grants only small pipes (JDK-8380085, exposed by glibc 2.44 on
# Fedora 45); the fix is only in JDK 27. The app still builds and runs on
# Java 21 -- see desktopApp/packaging/fix-jpackage-launcher.sh.
# BITCHORD_JPACKAGE_HOME points at an existing JDK 27 (CI sets it); otherwise
# a pinned Temurin 27 is downloaded once, checksum-verified, and cached.
JDK27_VERSION="27.0.1.1_4"
JDK27_SHA256="005e57ee860978acfeeff1be2b30f770664fe2b941e9b803c61c76992086d107"
JDK27_TARBALL="OpenJDK27U-jdk_x64_linux_hotspot_$JDK27_VERSION.tar.gz"
JDK27_CACHE=".jdk27-jpackage"
if [[ -n "${BITCHORD_JPACKAGE_HOME:-}" && -x "$BITCHORD_JPACKAGE_HOME/bin/jpackage" ]]; then
  JDK27_HOME="$BITCHORD_JPACKAGE_HOME"
else
  JDK27_HOME=""
  for candidate in /usr/lib/jvm/*27*; do
    if [[ -x "$candidate/bin/jpackage" ]]; then
      JDK27_HOME="$candidate"
      break
    fi
  done
  if [[ -z "$JDK27_HOME" ]]; then
    fetch_verified "$JDK27_TARBALL" \
      "https://github.com/adoptium/temurin27-binaries/releases/download/jdk-27.0.1.1%2B4/$JDK27_TARBALL" \
      "$JDK27_SHA256"
    if [[ ! -x "$JDK27_CACHE/bin/jpackage" ]]; then
      rm -rf "$JDK27_CACHE.tmp" "$JDK27_CACHE"
      mkdir -p "$JDK27_CACHE.tmp"
      tar -xzf "$JDK27_TARBALL" -C "$JDK27_CACHE.tmp" --strip-components=1
      mv "$JDK27_CACHE.tmp" "$JDK27_CACHE"
    fi
    JDK27_HOME="$PWD/$JDK27_CACHE"
  fi
fi
echo "jpackage launcher JDK: $JDK27_HOME ($("$JDK27_HOME/bin/jpackage" --version))"

touch local.properties
chmod +x gradlew
rm -rf dist desktopApp/build/compose/binaries/main/rpm
mkdir -p dist

# Distributable only: packageRpm would bake the broken JDK 21 launcher into
# the RPM. The RPM is built below from the patched app image instead, with
# the same metadata Compose would have passed to jpackage.
BITCHORD_DESKTOP_ONLY=true ./gradlew :desktopApp:createDistributable \
  -Pbitchord.version="$VERSION" -Pbitchord.packageBuild="$PACKAGE_BUILD"

APP_IMAGE="desktopApp/build/compose/binaries/main/app/BitChord"
# The description also lands in .jpackage.xml, which the fix script
# regenerates with jpackage 27 so the RPM step below accepts the image.
desktopApp/packaging/fix-jpackage-launcher.sh "$APP_IMAGE" "$JDK27_HOME" \
  "Aesthetic YouTube Music client"

# The distributable carries jpackage's default Duke icon (32x32) in
# lib/BitChord.png; put the real one there at full resolution so the
# app image and the AppImage built from it show BitChord, not Duke.
cp desktopApp/packaging/icons/AppIcon.png "$APP_IMAGE/lib/BitChord.png"
# The RPM step below needs the same rescue: packaging a predefined app
# image, jpackage ignores --icon and overwrites the staged icon with
# Duke again. BitChord-post-image.sh in the resource dir copies this
# file over the staged one; it inherits the environment from here.
export BITCHORD_APP_ICON="$PWD/desktopApp/packaging/icons/AppIcon.png"

# Native package version, same scheme as desktopApp/build.gradle.kts:
# MAJOR.MINOR.<packageBuild>, so RPM upgrades keep ordering correctly.
NATIVE_VERSION="$(echo "$VERSION" | cut -d. -f1,2).$PACKAGE_BUILD"
mkdir -p desktopApp/build/compose/binaries/main/rpm
# --install-dir is the parent: jpackage appends the linux package name, so
# /opt yields /opt/bitchord/bin/BitChord (the path shortcuts and the old
# Compose-built RPM used). /opt/bitchord would nest it one level deeper.
"$JDK27_HOME/bin/jpackage" \
  --type rpm \
  --app-image "$APP_IMAGE" \
  --name BitChord \
  --app-version "$NATIVE_VERSION" \
  --dest desktopApp/build/compose/binaries/main/rpm \
  --install-dir /opt \
  --resource-dir desktopApp/packaging/jpackage-resources \
  --description "Aesthetic YouTube Music client" \
  --vendor "BitChord contributors" \
  --copyright "Copyright © 2026 BitChord contributors" \
  --linux-package-name bitchord \
  --linux-menu-group Audio \
  --linux-app-category "AudioVideo;Audio;Player" \
  --linux-rpm-license-type "GPL-3.0" \
  --linux-shortcut

desktopApp/packaging/appimage.sh \
  "$APP_IMAGE" \
  "dist/BitChord-$VERSION-linux-x86_64.AppImage" \
  "$PWD/$APPIMAGETOOL" \
  "$PWD/$RUNTIME"

# Same naming for both formats, so local and CI outputs are identical.
rpm=$(ls desktopApp/build/compose/binaries/main/rpm/*.rpm)
cp "$rpm" "dist/BitChord-$VERSION-linux-x86_64.rpm"

ls -lh dist
echo "$VERSION $PACKAGE_BUILD" > "$STATE"
echo "Built $VERSION (package build $PACKAGE_BUILD)"
