#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail

DATA="${IDROID_DATA:-/data}"
DEVICE="${IDROID_DEVICE:-iPhone14,7}"
MAC_DEVICE="MacBookAir10,1"
STATE="$DATA"
if [ "$DEVICE" = "$MAC_DEVICE" ]; then
  # macOS (experimental) keeps its firmware and root beside the phone's, as the Android app
  # does in files/mac/: one /data volume can hold both, and switching IDROID_DEVICE between
  # them never reinstalls either.
  STATE="$DATA/mac"
fi
FW_DIR="$STATE/firmware"
ROOT_DIR="$STATE/root"
PANEL_PORT="${IDROID_PANEL_PORT:-27042}"
WEB_PORT="${IDROID_WEB_PORT:-8080}"
REFRESH="${IDROID_REFRESH:-60}"

mkdir -p "$FW_DIR"

if [ ! -f "$ROOT_DIR/.system-volume" ] || [ ! -f "$ROOT_DIR/private/var/.data-volume" ]; then
  echo "[idroid] rootfs not initialized in $ROOT_DIR (device=$DEVICE)"
  LOCAL_IPSW="$(find "$FW_DIR" -maxdepth 1 -name '*.ipsw' | head -n 1 || true)"
  KEEP_FLAG=()
  if [ "${IDROID_KEEP_FIRMWARE:-0}" = "1" ]; then
    KEEP_FLAG=(-keep)
  fi
  if [ -n "$LOCAL_IPSW" ]; then
    echo "[idroid] installing from local IPSW: $LOCAL_IPSW"
    fwprep install -local-ipsw -firmware "$FW_DIR" -root "$ROOT_DIR" -ikernel /usr/local/bin/ikernel -device "$DEVICE" "${KEEP_FLAG[@]}" < "$LOCAL_IPSW"
  else
    python3 /opt/idroid/docker/fetch-firmware.py --device "$DEVICE" --out "$FW_DIR"
    echo "[idroid] preparing rootfs with fwprep install (device=$DEVICE)..."
    fwprep install -firmware "$FW_DIR" -root "$ROOT_DIR" -ikernel /usr/local/bin/ikernel -device "$DEVICE" "${KEEP_FLAG[@]}"
  fi
fi

# Install optional guest components if mounted under /opt/idroid/guest
REFRESH_JOBS=0
if [ "$DEVICE" = "$MAC_DEVICE" ]; then
  # The macOS builds of the guest components (scripts/build-dns.sh and scripts/build-audio.sh
  # make them next to the iOS ones, with a macOS SDK). The iOS ones are not installed here.
  if [ -f /opt/idroid/guest/idroid-dns-mac ]; then
    mkdir -p "$ROOT_DIR/usr/libexec"
    cp -f /opt/idroid/guest/idroid-dns-mac "$ROOT_DIR/usr/libexec/idroid-dns"
    chmod 755 "$ROOT_DIR/usr/libexec/idroid-dns"
  fi
  if [ -f /opt/idroid/guest/iDroidAudio-mac.driver/Contents/MacOS/iDroidAudio ] \
     && [ -f /opt/idroid/guest/iDroidAudio-mac.driver/Contents/Info.plist ]; then
    HAL_DIR="$ROOT_DIR/Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"
    mkdir -p "$HAL_DIR/Contents/MacOS"
    cp -f /opt/idroid/guest/iDroidAudio-mac.driver/Contents/MacOS/iDroidAudio "$HAL_DIR/Contents/MacOS/iDroidAudio"
    cp -f /opt/idroid/guest/iDroidAudio-mac.driver/Contents/Info.plist "$HAL_DIR/Contents/Info.plist"
    chmod 755 "$HAL_DIR/Contents/MacOS/iDroidAudio"
    chmod 644 "$HAL_DIR/Contents/Info.plist"
  fi
  # fwprep job refreshes macOS's launchd pruning, shared-cache patches and DNS job. The app
  # runs it at every boot, so a root an older image prepared is brought up to date.
  REFRESH_JOBS=1
else
  if [ -f /opt/idroid/guest/idroid-dns ]; then
    mkdir -p "$ROOT_DIR/usr/libexec"
    cp -f /opt/idroid/guest/idroid-dns "$ROOT_DIR/usr/libexec/idroid-dns"
    chmod 755 "$ROOT_DIR/usr/libexec/idroid-dns"
    REFRESH_JOBS=1
  fi

  if [ -f /opt/idroid/guest/idroid-installd ]; then
    mkdir -p "$ROOT_DIR/usr/libexec"
    cp -f /opt/idroid/guest/idroid-installd "$ROOT_DIR/usr/libexec/idroid-installd"
    chmod 755 "$ROOT_DIR/usr/libexec/idroid-installd"
    REFRESH_JOBS=1
  fi

  if [ -f /opt/idroid/guest/iDroidAudio.driver/iDroidAudio ] && [ -f /opt/idroid/guest/iDroidAudio.driver/Info.plist ]; then
    HAL_DIR="$ROOT_DIR/Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"
    mkdir -p "$HAL_DIR"
    cp -f /opt/idroid/guest/iDroidAudio.driver/iDroidAudio "$HAL_DIR/iDroidAudio"
    cp -f /opt/idroid/guest/iDroidAudio.driver/Info.plist "$HAL_DIR/Info.plist"
    chmod 755 "$HAL_DIR/iDroidAudio"
    chmod 644 "$HAL_DIR/Info.plist"
  fi
fi

if [ "$REFRESH_JOBS" = "1" ]; then
  fwprep job -root "$ROOT_DIR" >/dev/null || true
fi

# macOS is a landscape desktop, not a phone: give it a panel (as the app does through
# Device.macPanelGeometry) and a desktop pointer (--touch-rotate 0). Set IDROID_MAC_PANEL
# to WxH[@PPI] for another size; IDROID_ARGS and the command line come later and win.
DEVICE_ARGS=()
WEB_MODE=ios
if [ "$DEVICE" = "$MAC_DEVICE" ]; then
  # macOS's WindowServer (SkyLight) aborts after 30 s without a Metal device, and unlike iOS
  # it has no CPU fallback. The device comes from reims-graphics.bundle (built with Xcode)
  # and gpu-host (Android-only), neither of which this image has.
  if [ ! -e "$ROOT_DIR/System/Library/Extensions/reims-graphics.bundle/Contents/MacOS/reims-graphics" ]; then
    echo "[idroid] WARNING: no Metal driver (reims-graphics.bundle) in the macOS root, and this image" >&2
    echo "[idroid] has no GPU host: expect 'No suitable Metal devices present' and no desktop." >&2
    echo "[idroid] macOS is supported through the Android app; iOS (the default device) works here." >&2
  fi
  DEVICE_ARGS=(--panel "${IDROID_MAC_PANEL:-1920x1080@166}" --touch-rotate 0)
  WEB_MODE=mac
fi

if [ "$WEB_PORT" != "0" ]; then
  python3 /opt/idroid/docker/web-panel.py \
    --panel-host 127.0.0.1 \
    --panel-port "$PANEL_PORT" \
    --listen-host 0.0.0.0 \
    --listen-port "$WEB_PORT" \
    --mode "$WEB_MODE" &
fi

if [ "$#" -gt 0 ]; then
  exec ikernel --root "$ROOT_DIR" --panel-port "$PANEL_PORT" --refresh "$REFRESH" "${DEVICE_ARGS[@]}" "$@"
fi

# shellcheck disable=SC2086
exec ikernel --root "$ROOT_DIR" --panel-port "$PANEL_PORT" --refresh "$REFRESH" "${DEVICE_ARGS[@]}" ${IDROID_ARGS:-} /sbin/launchd
