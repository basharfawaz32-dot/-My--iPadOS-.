#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the App Store that runs inside iPadOS (guest/appstore) and the stub app that stands in
# for an Android app (bridge-stub), with the iOS SDK, as the other scripts/build-*.sh do (a Mac,
# xcrun: GitHub's `xcode-27` runner builds it in the APK workflow). Into
#   build/guest-appstore/Payload/GuestAppStore.app   (the app, ad hoc signed)
#   build/guest-appstore/bridge-stub/bridge-stub     (the stub's program, ad hoc signed)
# which build-apk.sh puts into the APK's assets, and the app puts into the guest (StoreGuest,
# StoreBackend).
set -e
cd "$(dirname "$0")/.."
O=build/guest-appstore
rm -rf "$O"
app="$O/Payload/GuestAppStore.app"
mkdir -p "$app" "$O/bridge-stub"
xcrun -sdk iphoneos clang -arch arm64 -miphoneos-version-min=16.0 -O1 -Wall -fobjc-arc \
  -framework Foundation -framework UIKit -framework QuartzCore -framework CoreGraphics guest/appstore/main.m -o "$app/GuestAppStore"
cp guest/appstore/Info.plist "$app/Info.plist"
codesign -f -s - "$app"
xcrun -sdk iphoneos clang -arch arm64 -miphoneos-version-min=16.0 -O1 -Wall -fobjc-arc \
  -framework Foundation -framework UIKit -framework QuartzCore -framework CoreGraphics bridge-stub/main.m -o "$O/bridge-stub/bridge-stub"
codesign -f -s - "$O/bridge-stub/bridge-stub"
ls -l "$app/GuestAppStore" "$O/bridge-stub/bridge-stub"
