$ts = Get-Date -Format "yyyyMMdd_HHmmss"
$out = "warhol_diag_$ts.txt"
$pkg = "dev.idroid.panel.warhol"

$lines = [System.Collections.Generic.List[string]]::new()
function Add-Section($title, $content) {
    $lines.Add("===== $title =====")
    if ($content) {
        $content | ForEach-Object { $lines.Add($_.ToString()) }
    } else {
        $lines.Add("(bos)")
    }
    $lines.Add("")
}

Add-Section "ZAMAN VE PAKET" (adb shell dumpsys package $pkg | Select-String -Pattern "versionCode|lastUpdateTime|nativeLibraryDir")
Add-Section "LIB DOSYALARI" (adb shell "su -c 'ls -lh /data/app/*/*warhol*/lib/arm64/ 2>/dev/null'")
Add-Section "YENILEME HIZI (DISPLAY)" (adb shell dumpsys display | Select-String -Pattern "mRefreshRate|renderFrameRate|Vote|ActiveMode" | Select-Object -First 35)
Add-Section "KARE TAKILMA (GFXINFO)" (adb shell dumpsys gfxinfo $pkg | Select-String -Pattern "Total frames|Janky frames|50th|90th|95th|99th|Number ")
Add-Section "SURECLER VE CEKIRDEK (PSR/NI)" (adb shell "su -c 'ps -A -o PID,PSR,NI,NAME'" | Select-String -Pattern "warhol|gpu|ikernel|backboard|SpringBoard")
Add-Section "CPU FREKANSLARI" (adb shell "su -c 'head -n 1 /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq 2>/dev/null'")
Add-Section "GPU CACHE VE DOSYALAR" (adb shell "su -c 'ls -lh /data/data/$pkg/files/gpu /data/data/$pkg/files/gpu/.cache/reims-vgpu-rt 2>/dev/null'")
Add-Section "LIBGPUHOST THREADLER (PS -T)" (adb shell "su -c 'ps -T -o PID,TID,PSR,NI,NAME'" | Select-String -Pattern "libgpuhost" | Select-Object -First 30)
Add-Section "GPU FREKANS VE YUK" (adb shell "su -c 'cat /proc/gpufreqv2/gpufreq_status /sys/class/misc/mali0/device/utilisation 2>/dev/null | head -n 30'")
Add-Section "IDROID-NATIVE LOGCAT" (adb logcat -d -v time -s iDroid-Native AndroidRuntime DEBUG | Select-Object -Last 80)
Add-Section "SURFACEFLINGER MOD (SON 30)" (adb logcat -d -v time -s SurfaceFlinger | Select-String -Pattern "setDesiredMode|initiateModeChange" | Select-Object -Last 30)

$lines | Out-File -FilePath $out -Encoding utf8
Write-Host "Olusturuldu: $out"