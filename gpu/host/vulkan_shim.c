// SPDX-License-Identifier: GPL-3.0-or-later

// libidroid_vulkan.so: the Vulkan loader of a gpu-host given --driver DIR (gpu-host.cpp,
// use_driver), where the device's own driver is below metal2vulkan's floor (Adreno 740's
// Qualcomm driver has no shaderInt64) and DIR holds one that is not (Mesa's Turnip).
//
// Its soname is libvulkan.so.1, the first name metal2vulkan's runtime opens the loader by, so
// once gpu-host has loaded it (and the library's compile helpers have it preloaded, LD_PRELOAD)
// it is the loader the runtime finds. Its one function, vkGetInstanceProcAddr, opens at its first
// call the system's own loader through libadrenotools, which has that loader take the driver in
// IDROID_VULKAN_DRIVER_DIR (libvulkan_freedreno.so, or IDROID_VULKAN_DRIVER_NAME) in place of the
// vendor's, with its hooks from IDROID_VULKAN_HOOK_DIR (the package's native library directory),
// and hands every call to it. The system's loader stays the one that presents: Android's
// swapchain is the loader's, over the driver's VK_ANDROID_native_buffer. Where adrenotools opens
// nothing, the system's loader with the vendor's driver, as without --driver.
#include <dlfcn.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <adrenotools/driver.h>
#include <vulkan/vulkan.h>

typedef void (*VoidFunction)(void);
typedef VoidFunction (*GetInstanceProcAddr)(void* instance, const char* name);
typedef PFN_vkCreateDevice CreateDevice;
typedef PFN_vkEnumerateDeviceExtensionProperties EnumerateDeviceExtensionProperties;

static GetInstanceProcAddr target;
static CreateDevice real_create_device;
static EnumerateDeviceExtensionProperties real_enumerate_device_extension_properties;
static pthread_once_t once = PTHREAD_ONCE_INIT;

static bool has_extension(const char* const* extensions, uint32_t count, const char* name) {
    for (uint32_t i = 0; i < count; ++i) {
        if (extensions[i] && strcmp(extensions[i], name) == 0) return true;
    }
    return false;
}

static bool device_supports_extension(VkPhysicalDevice physical_device,
                                     EnumerateDeviceExtensionProperties enumerate,
                                     const char* name) {
    uint32_t count = 0;
    VkResult result = enumerate(physical_device, NULL, &count, NULL);
    if ((result != VK_SUCCESS && result != VK_INCOMPLETE) || count == 0) return false;

    VkExtensionProperties* properties = malloc((size_t)count * sizeof(*properties));
    if (!properties) return false;

    result = enumerate(physical_device, NULL, &count, properties);
    bool supported = false;
    if (result == VK_SUCCESS || result == VK_INCOMPLETE) {
        for (uint32_t i = 0; i < count; ++i) {
            if (strcmp(properties[i].extensionName, name) == 0) {
                supported = true;
                break;
            }
        }
    }
    free(properties);
    return supported;
}

static VkResult shim_create_device(VkPhysicalDevice physical_device,
                                   const VkDeviceCreateInfo* create_info,
                                   const VkAllocationCallbacks* allocator,
                                   VkDevice* device) {
    CreateDevice create = __atomic_load_n(&real_create_device, __ATOMIC_ACQUIRE);
    EnumerateDeviceExtensionProperties enumerate =
        __atomic_load_n(&real_enumerate_device_extension_properties, __ATOMIC_ACQUIRE);
    if (!create) return VK_ERROR_INITIALIZATION_FAILED;
    if (!create_info || !create_info->ppEnabledExtensionNames || !enumerate ||
        has_extension(create_info->ppEnabledExtensionNames, create_info->enabledExtensionCount,
                      VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME) ||
        !has_extension(create_info->ppEnabledExtensionNames, create_info->enabledExtensionCount,
                       "VK_KHR_swapchain_maintenance1") ||
        !device_supports_extension(physical_device, enumerate,
                                   VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME)) {
        return create(physical_device, create_info, allocator, device);
    }

    if (create_info->enabledExtensionCount == UINT32_MAX) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t count = create_info->enabledExtensionCount;
    const char** extensions = malloc(((size_t)count + 1) * sizeof(*extensions));
    if (!extensions) return VK_ERROR_OUT_OF_HOST_MEMORY;

    memcpy(extensions, create_info->ppEnabledExtensionNames, (size_t)count * sizeof(*extensions));
    extensions[count] = VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME;
    VkDeviceCreateInfo modified = *create_info;
    modified.enabledExtensionCount = count + 1;
    modified.ppEnabledExtensionNames = extensions;

    fprintf(stderr, "libidroid_vulkan: enabled %s for %s\n",
            VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME,
            "VK_KHR_swapchain_maintenance1");
    VkResult result = create(physical_device, &modified, allocator, device);
    free(extensions);
    return result;
}

static void open_loader(void) {
    const char* dir = getenv("IDROID_VULKAN_DRIVER_DIR");
    const char* hooks = getenv("IDROID_VULKAN_HOOK_DIR");
    const char* name = getenv("IDROID_VULKAN_DRIVER_NAME");
    if (!name) name = "libvulkan_freedreno.so";
    void* loader = NULL;
    if (dir && hooks)
        loader = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, NULL, hooks, dir,
                                            name, NULL, NULL);
    if (loader) {
        fprintf(stderr, "libidroid_vulkan: the driver %s%s\n", dir, name);
    } else {
        fprintf(stderr, "libidroid_vulkan: no driver %s%s: the system's\n", dir ? dir : "", name);
        loader = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (loader) target = (GetInstanceProcAddr)dlsym(loader, "vkGetInstanceProcAddr");
}

__attribute__((visibility("default"))) VoidFunction vkGetInstanceProcAddr(void* instance,
                                                                          const char* name) {
    pthread_once(&once, open_loader);
    if (target && instance && name && strcmp(name, "vkCreateDevice") == 0) {
        CreateDevice create = (CreateDevice)target(instance, name);
        EnumerateDeviceExtensionProperties enumerate =
            (EnumerateDeviceExtensionProperties)target(
                instance, "vkEnumerateDeviceExtensionProperties");
        if (create && enumerate) {
            __atomic_store_n(&real_enumerate_device_extension_properties, enumerate,
                             __ATOMIC_RELEASE);
            __atomic_store_n(&real_create_device, create, __ATOMIC_RELEASE);
            return (VoidFunction)shim_create_device;
        }
    }
    return target ? target(instance, name) : NULL;
}
