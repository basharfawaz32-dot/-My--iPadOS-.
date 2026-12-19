# Android apps as iPadOS windows

From a computer with ADB, with the scrcpy 5.1 folder (it has the file `scrcpy-server`), once for each boot of the tablet:

    adb push scrcpy-server /data/local/tmp/idroid-scrcpy.jar
    adb push idroid-stream.sh /data/local/tmp/idroid-stream.sh
    adb shell "nohup sh /data/local/tmp/idroid-stream.sh >/dev/null 2>&1 &"

The computer can then be unplugged: the script goes on until the tablet is switched off. Opening an
Android app's icon in iPadOS shows it in a window; a swipe up from the bottom edge goes back. Where the
script is not running the app opens as before. The log is /data/local/tmp/idroid-stream.log.
