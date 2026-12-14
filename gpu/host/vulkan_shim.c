// SPDX-License-Identifier: GPL-3.0-or-later

// libidroid_vulkan.so: the Vulkan loader of a gpu-host given --driver DIR (gpu-host.cpp,
// use_driver), where the device's own driver is below metal2vulkan's floor (Adreno 740's
// Qualcomm driver has no shaderInt64) and DIR holds one that is not (Mesa's Turnip).
//
// Its soname is libvulkan.so.1, the first name metal2vulkan's runtime opens the loader by, so
// once gpu-host has loaded it (and the library's compile helpers have it preloaded, LD_PRELOAD)
// it is the loader the runtime finds. Its one exported function, vkGetInstanceProcAddr, opens at
// its first call the system's own loader through libadrenotools, which has that loader take the
// driver in IDROID_VULKAN_DRIVER_DIR (libvulkan_freedreno.so, or IDROID_VULKAN_DRIVER_NAME) in
// place of the vendor's, with its hooks from IDROID_VULKAN_HOOK_DIR (the package's native
// library directory), and hands every call to it. The system's loader stays the one that
// presents: Android's swapchain is the loader's, over the driver's VK_ANDROID_native_buffer.
//
// The driver DIR names is the one the device is taken from, and no other: libadrenotools returns
// a loader even where the driver given fails to load (its hook then calls the vendor's), so the
// physical devices are asked which driver they are (VK_DRIVER_ID_MESA_TURNIP for Turnip,
// VK_DRIVER_ID_MESA_PANVK for PanVK) and every other one is left out of the count. A host given
// --driver therefore takes the package's driver or no device, where it would otherwise take a
// vendor driver in its place.
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// The types alone: the loader's one exported function is this file's, not the header's.
#define VK_NO_PROTOTYPES 1
#include <vulkan/vulkan.h>

#include <adrenotools/driver.h>

static PFN_vkGetInstanceProcAddr target;
static PFN_vkGetPhysicalDeviceProperties2 real_get_props2;
static PFN_vkCreateDevice real_create_device;
static int require_panvk;
static VkDriverId expected_driver;
static const char* expected_driver_label;
static pthread_once_t once = PTHREAD_ONCE_INIT;

/** The devices the driver DIR names offers, of the last enumeration, up to this many. */
enum { KEPT_MAX = 8 };
static VkPhysicalDevice kept[KEPT_MAX];
static uint32_t kept_count;
static pthread_mutex_t keep_lock = PTHREAD_MUTEX_INITIALIZER;

#if defined(__LP64__)
typedef void* (*MapperGetInstanceFn)(void);
typedef int32_t (*MapperGetModifierFn)(void* instance, const void* handle, uint64_t* modifier);

static pthread_once_t gralloc_once = PTHREAD_ONCE_INIT;
static MapperGetModifierFn gralloc_get_modifier;
static MapperGetInstanceFn gralloc_get_instance;
static void** gralloc_instance_ptr;

static void init_gralloc_modifier(void) {
    void* libui = dlopen("libui.so", RTLD_NOW);
    if (!libui) libui = dlopen("/system/lib64/libui.so", RTLD_NOW);
    if (!libui) return;
    gralloc_get_modifier = (MapperGetModifierFn)dlsym(
        libui, "_ZN7android19GraphicBufferMapper22getPixelFormatModifierEPK13native_handlePm");
    gralloc_get_instance = (MapperGetInstanceFn)dlsym(
        libui, "_ZN7android9SingletonINS_19GraphicBufferMapperEE11getInstanceEv");
    gralloc_instance_ptr = (void**)dlsym(
        libui, "_ZN7android9SingletonINS_19GraphicBufferMapperEE9sInstanceE");
    if (!gralloc_get_modifier || (!gralloc_get_instance && !gralloc_instance_ptr)) {
        gralloc_get_modifier = NULL;
        gralloc_get_instance = NULL;
        gralloc_instance_ptr = NULL;
        dlclose(libui);
    }
}

static int query_gralloc_modifier(const void* handle, uint64_t* modifier) {
    if (!handle || !modifier) return -1;
    pthread_once(&gralloc_once, init_gralloc_modifier);
    if (!gralloc_get_modifier) return -1;
    void* inst = gralloc_get_instance ? gralloc_get_instance()
                                      : (gralloc_instance_ptr ? *gralloc_instance_ptr : NULL);
    if (!inst) return -1;
    return gralloc_get_modifier(inst, handle, modifier) == 0 ? 0 : -1;
}

__attribute__((constructor)) static void publish_gralloc_modifier(void) {
    char spec[64];
    snprintf(spec, sizeof spec, "%ld:%llx", (long)getpid(),
             (unsigned long long)(uintptr_t)&query_gralloc_modifier);
    setenv("MESA_ANDROID_GRALLOC_MODIFIER_FN", spec, 1);
}
#endif

static void open_loader(void) {
    const char* dir = getenv("IDROID_VULKAN_DRIVER_DIR");
    const char* hooks = getenv("IDROID_VULKAN_HOOK_DIR");
    const char* name = getenv("IDROID_VULKAN_DRIVER_NAME");
    if (!name) name = "libvulkan_freedreno.so";
    if (strcmp(name, "libvulkan_panfrost.so") == 0) {
        expected_driver = VK_DRIVER_ID_MESA_PANVK;
        expected_driver_label = "Mesa PanVK";
    } else if (strcmp(name, "libvulkan_freedreno.so") == 0) {
        expected_driver = VK_DRIVER_ID_MESA_TURNIP;
        expected_driver_label = "Mesa's Turnip";
    } else {
        expected_driver = (VkDriverId)0;
        expected_driver_label = NULL;
    }
    require_panvk = expected_driver == VK_DRIVER_ID_MESA_PANVK;
    void* loader = NULL;
    if (dir && hooks)
        loader = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, NULL, hooks, dir,
                                            name, NULL, NULL);
    if (loader) {
        fprintf(stderr, "libidroid_vulkan: the driver %s%s\n", dir, name);
    } else {
        // The loader the vendor's driver is behind: where a bundled driver was named, the
        // enumeration below leaves out every other driver's devices.
        fprintf(stderr, "libidroid_vulkan: no driver %s%s: the system's loader\n", dir ? dir : "",
                name);
        loader = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (loader) target = (PFN_vkGetInstanceProcAddr)dlsym(loader, "vkGetInstanceProcAddr");
}

// vkEnumeratePhysicalDevices, handing on the devices of the driver DIR names alone. The count
// call reads them all, keeps those whose driver matches `expected_driver`, and says how many; the
// fill call hands on what was kept. No device of another driver is a refusal, never the vendor's.
static VkResult VKAPI_CALL enumerate_kept(VkInstance instance, uint32_t* count,
                                          VkPhysicalDevice* devices) {
    PFN_vkEnumeratePhysicalDevices next =
        (PFN_vkEnumeratePhysicalDevices)target(instance, "vkEnumeratePhysicalDevices");
    if (!next) return VK_ERROR_INITIALIZATION_FAILED;
    PFN_vkGetPhysicalDeviceProperties2 properties =
        (PFN_vkGetPhysicalDeviceProperties2)target(instance, "vkGetPhysicalDeviceProperties2");
    if (!devices) {
        uint32_t listed = 0;
        VkResult r = next(instance, &listed, NULL);
        if (r != VK_SUCCESS && r != VK_INCOMPLETE) return r;
        VkPhysicalDevice all[KEPT_MAX];
        uint32_t n = listed < KEPT_MAX ? listed : KEPT_MAX;
        r = next(instance, &n, all);
        if (r != VK_SUCCESS && r != VK_INCOMPLETE) return r;
        VkPhysicalDevice matched[KEPT_MAX];
        uint32_t keep = 0;
        for (uint32_t i = 0; i < n; i++) {
            VkPhysicalDeviceDriverProperties driver = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES,
            };
            VkPhysicalDeviceProperties2 props = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2,
                .pNext = &driver,
            };
            if (properties) properties(all[i], &props);
            if (properties && driver.driverID == expected_driver) {
                matched[keep++] = all[i];
            } else {
                fprintf(stderr, "libidroid_vulkan: %s is driver %u, not %s: left out\n",
                        props.properties.deviceName, (unsigned)driver.driverID,
                        expected_driver_label);
            }
        }
        pthread_mutex_lock(&keep_lock);
        memcpy(kept, matched, keep * sizeof(*kept));
        kept_count = keep;
        pthread_mutex_unlock(&keep_lock);
        if (!keep) {
            fprintf(stderr, "libidroid_vulkan: no device of the driver given: none taken\n");
            return VK_ERROR_INCOMPATIBLE_DRIVER;
        }
        *count = keep;
        return VK_SUCCESS;
    }
    pthread_mutex_lock(&keep_lock);
    uint32_t n = *count < kept_count ? *count : kept_count;
    memcpy(devices, kept, n * sizeof(*devices));
    *count = kept_count;
    pthread_mutex_unlock(&keep_lock);
    return n < kept_count ? VK_INCOMPLETE : VK_SUCCESS;
}

// libadrenotools can silently fall back to the vendor driver if the custom driver fails to load.
// When PanVK was requested, refuse any other driver so a phone's stock driver never enters the
// small-floor PanVK path by mistake.
static VkResult VKAPI_CALL verify_panvk_create_device(VkPhysicalDevice phys,
                                                      const VkDeviceCreateInfo* info,
                                                      const VkAllocationCallbacks* alloc,
                                                      VkDevice* dev) {
    if (!real_get_props2) return VK_ERROR_INCOMPATIBLE_DRIVER;
    VkPhysicalDeviceDriverProperties drv = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES,
    };
    VkPhysicalDeviceProperties2 props = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2,
        .pNext = &drv,
    };
    real_get_props2(phys, &props);
    if (drv.driverID != VK_DRIVER_ID_MESA_PANVK) {
        fprintf(stderr,
                "libidroid_vulkan: expected Mesa PanVK, got driverID %u (%s); refusing\n",
                (unsigned)drv.driverID, props.properties.deviceName);
        return VK_ERROR_INCOMPATIBLE_DRIVER;
    }
    return real_create_device(phys, info, alloc, dev);
}

__attribute__((visibility("default"))) PFN_vkVoidFunction VKAPI_CALL
vkGetInstanceProcAddr(VkInstance instance, const char* name) {
    pthread_once(&once, open_loader);
    if (!target) return NULL;
    PFN_vkVoidFunction fn = target(instance, name);
    if (expected_driver && fn && name && strcmp(name, "vkEnumeratePhysicalDevices") == 0)
        return (PFN_vkVoidFunction)enumerate_kept;
    if (require_panvk && fn && name && strcmp(name, "vkCreateDevice") == 0) {
        real_create_device = (PFN_vkCreateDevice)fn;
        real_get_props2 =
            (PFN_vkGetPhysicalDeviceProperties2)target(instance, "vkGetPhysicalDeviceProperties2");
        return (PFN_vkVoidFunction)verify_panvk_create_device;
    }
    return fn;
}
