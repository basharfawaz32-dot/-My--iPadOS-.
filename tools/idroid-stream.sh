#!/system/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Keeps scrcpy's server (5.1) ready on this device: iPadOS's Android apps (StreamWindow) are shown
# through it. Started over ADB once for each boot (see tools/idroid-stream.md); it starts the
# server again each time a window ends, which ends the server.
JAR=/data/local/tmp/idroid-scrcpy.jar
while true; do
  CLASSPATH=$JAR app_process / com.genymobile.scrcpy.Server 5.1 \
    scid=1d01 tunnel_forward=true audio=false control=true \
    new_display=1920x1232/280 vd_system_decorations=false \
    max_fps=60 video_bit_rate=16000000 >/data/local/tmp/idroid-stream.log 2>&1
  sleep 1
done
