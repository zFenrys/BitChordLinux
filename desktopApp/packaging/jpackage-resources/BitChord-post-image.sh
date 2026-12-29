#!/bin/sh
# jpackage, when packaging a predefined app image into an RPM, ignores
# --icon and overwrites lib/BitChord.png with its default Duke icon
# (32x32). This script runs in the staged install tree after the app
# image is populated, so put the real icon back at full resolution.
# build.sh exports BITCHORD_APP_ICON with the absolute path of
# desktopApp/packaging/icons/AppIcon.png on the build machine.
set -eu
: "${BITCHORD_APP_ICON:?BITCHORD_APP_ICON not set; build via ./build.sh}"
dest="${JpAppImageDir:-$PWD}/opt/bitchord/lib/BitChord.png"
mkdir -p "$(dirname "$dest")"
cp "$BITCHORD_APP_ICON" "$dest"
