# ARM Mali Bifrost/Valhall support via Mesa PanVK (`mali_kbase`)

Unrooted Vulkan hardware acceleration for ARM Mali Bifrost and Valhall GPUs
(such as **MediaTek Helio G99 / G100 / Mali-G57 MC2**) whose vendor Vulkan driver
is below `metal2vulkan-runtime`'s Vulkan 1.3 floor (e.g. Vulkan 1.1.177).

## How it works

1. **Mesa PanVK (`libvulkan_panfrost.so`) via `libadrenotools`:**
   When the device's vendor driver is refused, `Gpu.java` probes `libvulkan_panfrost.so`
   (tested with `JimVulkan/mali-panvk` `mali-panvk-27.0.0-devel-r10`, Mesa 27 over stock
   `/dev/mali0` `mali_kbase`) with `PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1` and `M2V_SMALL_FLOOR=1`
   (512-thread compute workgroups and optional `shaderOutputLayer`).
2. **Truthful `shaderOutputViewportIndex` handling (`gpu/patches/metal2vulkan/0023-*.patch`):**
   Under `M2V_SMALL_FLOOR=1`, `metal2vulkan-runtime` leaves `shaderOutputViewportIndex` disabled
   when unreported by the device (alongside `shaderOutputLayer` and 512-thread workgroups).
   Vulkan queries stay truthful: the translator lowers fragment `ViewportIndex` reads to `0`
   when neither viewport-index capability is enabled and rejects pipelines that write
   `ViewportIndex`.
3. **Zero-copy MediaTek `AHardwareBuffer` display (`gpu/host/display_out.hpp`):**
   When running on PanVK, `DisplayOut` allocates linear uncompressed `AImageReader` buffers
   (`GPU_FRAMEBUFFER | GPU_SAMPLED_IMAGE | CPU_READ_OFTEN`, without `COMPOSER_OVERLAY`, paired
   with `PANVK_DEBUG=noafbc`) and waits on PanVK's acquire fence (`poll`) before handing the
   buffer to `ASurfaceTransaction_setBuffer`, avoiding black frames on MediaTek SurfaceFlinger.
4. **Runtime tuning (`app/src/dev/idroid/panel/Gpu.java`):**
   - Keeps refresh rate at 60 Hz only when running under `M2V_SMALL_FLOOR=1` (e.g. 2-core
     Mali-G57); GPUs that pass the standard floor keep native high refresh rates (e.g. 120 Hz).
   - Enables Mesa's single-file disk shader cache (`MESA_SHADER_CACHE_DIR`, 512 MiB).
5. **PunkVI (`gpu/patches/metal2vulkan/0039-0042`, `gpu/patches/reims-vgpu/0021`):**
   - `0039` lists in the one-path check's `ALLOWED` the identity lines the earlier series added.
   - `0040` maps a `DontCare` store to Vulkan's `DONT_CARE` on a Mali driver
     (`VK_DRIVER_ID_ARM_PROPRIETARY` or `VK_DRIVER_ID_MESA_PANVK`): a tile-based deferred
     renderer's tiles reach memory only where a store action says they do, so the discard
     flushes nothing, and Metal leaves the stored-out texels undefined either way.
   - `0041` takes the two-subpass own-inputs form (loads in an empty subpass 0, draws and
     in-place reads in subpass 1) on a Mali driver too, as the Adreno 840's workaround does,
     keeping the on-chip tile path across loads and `subpassLoad`.
   - `0042` writes the pipeline cache's blob at an eighth's growth on a Mali (a quarter's
     elsewhere): an Android host is killed rather than quiesced, so every write kept is a
     write its next boot need not wait for.
   - `reims 0021` reads `M2V_PIPELINE_CACHE_DIR` on Android alone, and `Gpu.java` sets it to the
     app's external files (`keep`), which a clear of the app's data leaves alone: a boot after
     a wipe compiles from what the last one left, and the lowerings and driver records live
     past the wipe as well.

## Building

Pass a prebuilt `libvulkan_panfrost.so` and its license notices to `scripts/build-gpu.sh driver`:

```sh
PANVK=/path/to/libvulkan_panfrost.so PANVK_NOTICES=/path/to/NOTICE.txt \
    scripts/build-gpu.sh driver
scripts/build.sh && scripts/build-apk.sh
```
