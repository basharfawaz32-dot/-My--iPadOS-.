#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

set -eu
cd "$(dirname "$0")/.."
O=build/guest-dns
mkdir -p "$O"
# Invalidate the stamp before replacing the binary, even if compilation/signing fails.
rm -f "$O/idroid-dns.inputs"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fblocks \
  -framework CoreFoundation -framework SystemConfiguration \
  guest/dns/idroid-dns.c -o "$O/idroid-dns"
# Its entitlement lets it publish en0's service to configd as mobile (guest/dns/idroid-dns.c).
codesign -f -s - --entitlements guest/dns/idroid-dns.entitlements "$O/idroid-dns"
# The APK builder also accepts an artifact built on another machine. The source
# inputs, rather than a copied file's timestamps, decide whether it is current.
cksum guest/dns/idroid-dns.c guest/dns/idroid-dns.entitlements scripts/build-dns.sh "$O/idroid-dns" > "$O/idroid-dns.inputs"

xcrun -sdk macosx clang -arch arm64e -mmacosx-version-min=27.0 -O1 -Wall -fblocks \
  -framework CoreFoundation -framework SystemConfiguration \
  guest/dns/idroid-dns.c -o "$O/idroid-dns-mac"
codesign -f -s - --entitlements guest/dns/idroid-dns.entitlements "$O/idroid-dns-mac"
