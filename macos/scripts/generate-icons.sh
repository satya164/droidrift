#!/bin/sh

set -e

icons="$SRCROOT/../assets/icons"
resources="$SRCROOT/DroidRift"

cp "$icons/status.svg" "$resources/Assets.xcassets/MenuBarIcon.imageset/MenuBarIcon.svg"
cp "$icons/status-off.svg" "$resources/Assets.xcassets/MenuBarIconOff.imageset/MenuBarIconOff.svg"

mkdir -p "$resources/AppIcon.icon/Assets"
cp "$icons/app-board.svg" "$icons/app-board-mono.svg" "$icons/app-droid.svg" "$resources/AppIcon.icon/Assets/"
