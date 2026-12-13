# Samsung Xclipse (Exynos 2200 / 2400 / 2400e / 2500)

Engineering notes synthesizing on-device diagnostic logs from
`tiann/iDroid#464` (Galaxy S23 FE, Exynos 2200 `s5e9925`, Xclipse 920),
`tiann/iDroid#683` (Galaxy S25 FE, Exynos 2400 `s5e9945`, Xclipse 940 on v0.5 and v0.6),
`tiann/iDroid#597` (Galaxy S24 & S25 FE), and `tiann/iDroid#706`.

## Hardware and driver capability baseline

Both Samsung Xclipse 920 (Exynos 2200, `s5e9925`) and Samsung Xclipse 940 (Exynos 2400 / 2400e,
`s5e9945`) clear `metal2vulkan`'s runtime floor and open `gpu-host` with identical feature masks:

```text
features 0x35a0b7bb9fffba87 ext 0x2d
```

Samsung's Vulkan drivers for Xclipse 920, 940, and 950 do not advertise `VK_KHR_maintenance8`.
Without `VK_KHR_maintenance8`, `metal2vulkan` lowers texture samples that use a runtime-computed
texel offset into a switch over the possible constant offsets (the same lowering path documented
for Mesa Turnip with Android's extension filter in [adreno-740-turnip.md](adreno-740-turnip.md)).

## Why v0.4 / v0.5 froze on Xclipse

Diagnostic ZIPs from `#464` and `#683` showed severe post-boot UI stalls on v0.4 and v0.5:

- At startup, `cameracaptured` eagerly created **4,210–9,383** compute pipeline states that were
  never dispatched.
- Eagerly calling `vkCreateShaderModule` and `vkCreateComputePipelines` for all of them saturated
  the mobile Vulkan driver's compiler and drove `libgpuhost.so` RSS past **1.4 GB** (measured at
  1,421 MB on SM-S731N / Xclipse 940, triggering Android LMK).
- While the driver compiler was saturated, client calls stalled for **50–112 s** on `4/0x105` and
  `4/0x107` — even when `tiann/iDroid#706` was tested on top of v0.5 by itself without deferred
  compute pipeline creation.

## How the three `reims-vgpu` mitigations work together

Three patches in `gpu/patches/reims-vgpu/` combine to keep Xclipse responsive and bounded:

1. **Compile pool fairness (`0017-No-process-s-compiles-take-the-pool-s-last-thread.patch`)**:
   no single guest context may occupy the compile pool's last worker thread for pipelines or
   pre-passes, so a busy background daemon cannot starve the scanout owner (`backboardd`).
2. **Deferred compute pipeline Vulkan creation (`0018-Android-defer-compute-pipeline-Vulkan-creation-to-fi.patch`)**:
   on Android, `RtComputePipeline::finish()` skips eager `vkCreateShaderModule` /
   `vkCreateComputePipelines` and defers driver pipeline creation to first dispatch
   (`prepare_dispatch`). In v0.6 logs from `#683` (S25 FE / Xclipse 940), this reduced peak
   `libgpuhost.so` RSS from 1,421 MB to 142 MB (37 MB idle), cut the maximum `4/0x105` stall to
   **1.34 s**, and sustained **30–50 FPS at 3×** scale and **45–70 FPS at 2×** scale.
3. **30-second per-helper wall-time cap on Android (`0022-Android-cap-a-compile-helper-at-thirty-seconds.patch`)**:
   large shaders past `metal2vulkan-runtime`'s stage bound compile out-of-process in
   `libreims_vgpu_compile.so` (`stage.rs`). Desktop hosts inherit a 10-minute wall-time cap from
   `Limits::of_host()`. On Android, patch `0022` lowers each compile helper's wall-time deadline
   to **30 seconds** (`ANDROID_TIME`) while leaving the memory ceiling and non-Android limits
   unchanged. If a dispatched shader exceeds 30 seconds in a compile helper, the helper is
   terminated and a `StageBreach::Time` is recorded so the same stage is not retried endlessly.

> **Diagnostic note on compiler hangs:** Because Xclipse 920/940/950 drivers lack
> `VK_KHR_maintenance8`, a dispatched shader containing a computed-offset switch could still cause
> Samsung's shader compiler to hang or take excessive time inside a compile helper. Whether
> Samsung's compiler actually hangs on such dispatched shaders remains a hypothesis pending direct
> on-device compiler profiling; the 30-second per-helper deadline bounds the worst-case stall if it
> occurs.

## Unrelated crashes observed in `#597`

The `WidgetKit/ControlAction.swift:58` (`CHSIntentReference`) crashes reported on Galaxy S24 /
S25 FE in `tiann/iDroid#597` are a separate non-GPU guest bootstrap lookup issue, not a Vulkan or
Xclipse driver failure.

## Skipping Mesa Turnip where KGSL is absent

Mesa's Turnip driver (`libvulkan_freedreno.so`) targets Qualcomm Adreno GPUs through `/dev/kgsl-3d0`
and can never open a Samsung Xclipse, ARM Mali, MediaTek, or Google Tensor GPU.

`Gpu.carriesTurnip(Context)` (`app/src/dev/idroid/panel/Gpu.java`) checks `turnipRunsHere()`
before treating Turnip as available:

1. If `/dev/kgsl-3d0` exists, Turnip is eligible.
2. Otherwise, if `ro.soc.manufacturer` is non-empty, Turnip is eligible only when it contains
   `"qualcomm"` or `"qti"` (case-insensitive).
3. If `ro.soc.manufacturer` is unavailable (e.g., older ROMs), `ro.hardware` (falling back to
   `ro.board.platform`) is checked against known non-Qualcomm identifiers (`exynos`, `s5e`,
   `samsungexynos`, `mt6`, `mediatek`, `tensor`, `gs101`, `gs201`, `zuma`); matching devices skip
   Turnip, while unreadable properties fall back safely to allowing Turnip.

Because both `Gpu.drivers()` (used by `Gpu.probe()` and `Gpu.start()`) and `SettingsActivity` gate
on `Gpu.carriesTurnip()`, non-Qualcomm devices skip doomed Turnip probe/start attempts and do not
display Turnip driver options in Settings.
