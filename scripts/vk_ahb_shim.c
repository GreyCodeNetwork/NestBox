/*
 * Vulkan loader wrapper for libvine_kumquat.so's gfxstream backend
 * (ANDROID_EMU_VK_LOADER_PATH).
 *
 * Linked with -lvulkan so Bionic dlsym() on this library falls through to
 * /system/lib64/libvulkan.so for all unhooked Vulkan core symbols (including
 * vkDestroyDescriptorSetLayout / vkDestroyPipelineLayout / vkCreateInstance).
 *
 * Some Android Vulkan drivers (e.g. Adreno 740 on ColorOS 17) report
 * external AHardwareBuffer support in vkGetPhysicalDeviceImageFormatProperties2
 * for formats such as VK_FORMAT_R8_UNORM and VK_FORMAT_B8G8R8A8_UNORM, yet
 * fail vkAllocateMemory(VkExportMemoryAllocateInfo(ANDROID_HARDWARE_BUFFER))
 * with VK_ERROR_OUT_OF_HOST_MEMORY. When an AHB-exporting allocation fails,
 * this shim allocates the AHardwareBuffer via AHardwareBuffer_allocate() and
 * imports it via VkImportAndroidHardwareBufferInfoANDROID, then hands that
 * AHardwareBuffer back from vkGetMemoryAndroidHardwareBufferANDROID().
 */
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>
#include <android/hardware_buffer.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum { SLOT_EMPTY = 0, SLOT_USED = 1, SLOT_TOMB = 2 };

#define IMG_CAP 32768u
#define MEM_CAP 8192u
#define EXT_FMT_CAP 16

typedef struct {
    uint64_t dev;
    uint64_t img;
    VkFormat fmt;
    uint32_t w;
    uint32_t h;
    uint8_t state;
} ImgSlot;

typedef struct {
    uint64_t dev;
    uint64_t mem;
    AHardwareBuffer *ahb;
    uint8_t state;
} MemSlot;

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static void *g_vk = NULL;
static int g_vk_ready = 0;

static ImgSlot g_imgs[IMG_CAP];
static MemSlot g_mems[MEM_CAP];
static uint64_t g_failed_std_fmts = 0;
static VkFormat g_failed_ext_fmts[EXT_FMT_CAP];
static int g_n_failed_ext = 0;

static PFN_vkGetInstanceProcAddr real_gipa = NULL;
static PFN_vkGetDeviceProcAddr real_gdpa = NULL;
static PFN_vkCreateDevice real_cd = NULL;
static PFN_vkCreateImage real_ci = NULL;
static PFN_vkDestroyImage real_di = NULL;
static PFN_vkAllocateMemory real_am = NULL;
static PFN_vkFreeMemory real_fm = NULL;
static PFN_vkGetMemoryAndroidHardwareBufferANDROID real_gahb = NULL;
static PFN_vkGetAndroidHardwareBufferPropertiesANDROID real_gahbp = NULL;

static uint32_t hash_pair(uint64_t a, uint64_t b, uint32_t mask) {
    uint64_t x = a ^ (b * 0x9e3779b97f4a7c15ULL);
    x = (x ^ (x >> 30)) * 0xbf58476d1ce4e5b9ULL;
    x = (x ^ (x >> 27)) * 0x94d049bb133111ebULL;
    return (uint32_t)((x ^ (x >> 31)) & mask);
}

static void ensure_vk(void) {
    if (__atomic_load_n(&g_vk_ready, __ATOMIC_ACQUIRE)) return;
    pthread_mutex_lock(&g_mu);
    if (!g_vk) {
        g_vk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        if (g_vk) {
            real_gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk, "vkGetInstanceProcAddr");
            real_gdpa = (PFN_vkGetDeviceProcAddr)dlsym(g_vk, "vkGetDeviceProcAddr");
            real_cd = (PFN_vkCreateDevice)dlsym(g_vk, "vkCreateDevice");
            real_ci = (PFN_vkCreateImage)dlsym(g_vk, "vkCreateImage");
            real_di = (PFN_vkDestroyImage)dlsym(g_vk, "vkDestroyImage");
            real_am = (PFN_vkAllocateMemory)dlsym(g_vk, "vkAllocateMemory");
            real_fm = (PFN_vkFreeMemory)dlsym(g_vk, "vkFreeMemory");
            real_gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)dlsym(
                g_vk, "vkGetMemoryAndroidHardwareBufferANDROID");
            real_gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)dlsym(
                g_vk, "vkGetAndroidHardwareBufferPropertiesANDROID");
            __atomic_store_n(&g_vk_ready, 1, __ATOMIC_RELEASE);
        }
    }
    pthread_mutex_unlock(&g_mu);
}

static uint32_t vk_to_ahb_fmt(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_R8_UNORM: return 0x38; /* AHARDWAREBUFFER_FORMAT_R8_UNORM */
        case VK_FORMAT_R8G8B8A8_UNORM: return AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        case VK_FORMAT_R8G8B8_UNORM: return AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM;
        case VK_FORMAT_R5G6B5_UNORM_PACK16: return AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM;
        case VK_FORMAT_B8G8R8A8_UNORM: return 5; /* HAL_PIXEL_FORMAT_BGRA_8888 */
        case VK_FORMAT_R16G16B16A16_SFLOAT: return AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT;
        case VK_FORMAT_A2B10G10R10_UNORM_PACK32: return AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
        case VK_FORMAT_D16_UNORM: return AHARDWAREBUFFER_FORMAT_D16_UNORM;
        case VK_FORMAT_X8_D24_UNORM_PACK32: return AHARDWAREBUFFER_FORMAT_D24_UNORM;
        case VK_FORMAT_D24_UNORM_S8_UINT: return AHARDWAREBUFFER_FORMAT_D24_UNORM_S8_UINT;
        case VK_FORMAT_D32_SFLOAT: return AHARDWAREBUFFER_FORMAT_D32_FLOAT;
        case VK_FORMAT_D32_SFLOAT_S8_UINT: return AHARDWAREBUFFER_FORMAT_D32_FLOAT_S8_UINT;
        case VK_FORMAT_S8_UINT: return AHARDWAREBUFFER_FORMAT_S8_UINT;
        case VK_FORMAT_G8_B8_R8_3PLANE_420_UNORM: return AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420;
        case VK_FORMAT_G8_B8R8_2PLANE_420_UNORM: return AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420;
        case VK_FORMAT_G10X6_B10X6R10X6_2PLANE_420_UNORM_3PACK16: return 0x36; /* P010 */
        default: return 0;
    }
}

static void img_put(uint64_t dev, uint64_t img, VkFormat fmt, uint32_t w, uint32_t h) {
    uint32_t mask = IMG_CAP - 1u;
    uint32_t idx = hash_pair(dev, img, mask);
    int tomb = -1;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < IMG_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_imgs[i].state;
        if (st == SLOT_USED && g_imgs[i].dev == dev && g_imgs[i].img == img) {
            g_imgs[i].fmt = fmt;
            g_imgs[i].w = w;
            g_imgs[i].h = h;
            pthread_mutex_unlock(&g_mu);
            return;
        }
        if (st == SLOT_TOMB && tomb < 0) tomb = (int)i;
        if (st == SLOT_EMPTY) {
            uint32_t dst = tomb >= 0 ? (uint32_t)tomb : i;
            g_imgs[dst] = (ImgSlot){dev, img, fmt, w, h, SLOT_USED};
            pthread_mutex_unlock(&g_mu);
            return;
        }
    }
    if (tomb >= 0) g_imgs[tomb] = (ImgSlot){dev, img, fmt, w, h, SLOT_USED};
    pthread_mutex_unlock(&g_mu);
}

static int img_get_locked(uint64_t dev, uint64_t img, ImgSlot *out) {
    uint32_t mask = IMG_CAP - 1u;
    uint32_t idx = hash_pair(dev, img, mask);
    for (uint32_t n = 0; n < IMG_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_imgs[i].state;
        if (st == SLOT_EMPTY) return 0;
        if (st == SLOT_USED && g_imgs[i].dev == dev && g_imgs[i].img == img) {
            *out = g_imgs[i];
            return 1;
        }
    }
    return 0;
}

static void img_del(uint64_t dev, uint64_t img) {
    uint32_t mask = IMG_CAP - 1u;
    uint32_t idx = hash_pair(dev, img, mask);
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < IMG_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_imgs[i].state;
        if (st == SLOT_EMPTY) break;
        if (st == SLOT_USED && g_imgs[i].dev == dev && g_imgs[i].img == img) {
            g_imgs[i].state = SLOT_TOMB;
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
}

static int mem_put(uint64_t dev, uint64_t mem, AHardwareBuffer *ahb) {
    uint32_t mask = MEM_CAP - 1u;
    uint32_t idx = hash_pair(dev, mem, mask);
    int tomb = -1;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < MEM_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_mems[i].state;
        if (st == SLOT_USED && g_mems[i].dev == dev && g_mems[i].mem == mem) {
            if (g_mems[i].ahb) AHardwareBuffer_release(g_mems[i].ahb);
            g_mems[i].ahb = ahb;
            pthread_mutex_unlock(&g_mu);
            return 1;
        }
        if (st == SLOT_TOMB && tomb < 0) tomb = (int)i;
        if (st == SLOT_EMPTY) {
            uint32_t dst = tomb >= 0 ? (uint32_t)tomb : i;
            g_mems[dst] = (MemSlot){dev, mem, ahb, SLOT_USED};
            pthread_mutex_unlock(&g_mu);
            return 1;
        }
    }
    if (tomb >= 0) {
        g_mems[tomb] = (MemSlot){dev, mem, ahb, SLOT_USED};
        pthread_mutex_unlock(&g_mu);
        return 1;
    }
    pthread_mutex_unlock(&g_mu);
    return 0;
}

static AHardwareBuffer *mem_acquire(uint64_t dev, uint64_t mem) {
    uint32_t mask = MEM_CAP - 1u;
    uint32_t idx = hash_pair(dev, mem, mask);
    AHardwareBuffer *ahb = NULL;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < MEM_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_mems[i].state;
        if (st == SLOT_EMPTY) break;
        if (st == SLOT_USED && g_mems[i].dev == dev && g_mems[i].mem == mem) {
            ahb = g_mems[i].ahb;
            if (ahb) AHardwareBuffer_acquire(ahb);
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
    return ahb;
}

static void mem_del(uint64_t dev, uint64_t mem) {
    uint32_t mask = MEM_CAP - 1u;
    uint32_t idx = hash_pair(dev, mem, mask);
    AHardwareBuffer *ahb = NULL;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < MEM_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_mems[i].state;
        if (st == SLOT_EMPTY) break;
        if (st == SLOT_USED && g_mems[i].dev == dev && g_mems[i].mem == mem) {
            ahb = g_mems[i].ahb;
            g_mems[i].ahb = NULL;
            g_mems[i].state = SLOT_TOMB;
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
    if (ahb) AHardwareBuffer_release(ahb);
}

static int fmt_export_failed_locked(VkFormat fmt) {
    if ((uint32_t)fmt < 64u) return (g_failed_std_fmts & (1ULL << (uint32_t)fmt)) != 0;
    for (int i = 0; i < g_n_failed_ext; i++) {
        if (g_failed_ext_fmts[i] == fmt) return 1;
    }
    return 0;
}

static void mark_fmt_export_failed(VkFormat fmt) {
    pthread_mutex_lock(&g_mu);
    if ((uint32_t)fmt < 64u) {
        g_failed_std_fmts |= (1ULL << (uint32_t)fmt);
    } else if (!fmt_export_failed_locked(fmt) && g_n_failed_ext < EXT_FMT_CAP) {
        g_failed_ext_fmts[g_n_failed_ext++] = fmt;
    }
    pthread_mutex_unlock(&g_mu);
}

static VkResult alloc_via_ahb_import(
        VkDevice dev, const ImgSlot *info, VkImage ded_image,
        const VkAllocationCallbacks *alloc, VkDeviceMemory *out) {
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID gahbp = real_gahbp;
    if (!gahbp && real_gdpa && dev) {
        gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)
            real_gdpa(dev, "vkGetAndroidHardwareBufferPropertiesANDROID");
        if (gahbp) real_gahbp = gahbp;
    }
    if (!gahbp) return VK_ERROR_EXTENSION_NOT_PRESENT;

    uint32_t ahb_fmt = vk_to_ahb_fmt(info->fmt);
    if (!ahb_fmt) return VK_ERROR_FORMAT_NOT_SUPPORTED;

    AHardwareBuffer_Desc desc = {
        info->w ? info->w : 1,
        info->h ? info->h : 1,
        1,
        ahb_fmt,
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER,
        0, 0, 0
    };
    AHardwareBuffer *ahb = NULL;
    if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) {
        desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
        if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    VkAndroidHardwareBufferPropertiesANDROID ahbp = {
        VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, NULL, 0, 0
    };
    if (gahbp(dev, ahb, &ahbp) != VK_SUCCESS || ahbp.memoryTypeBits == 0) {
        AHardwareBuffer_release(ahb);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    VkMemoryDedicatedAllocateInfo new_ded = {
        VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, NULL, ded_image, VK_NULL_HANDLE
    };
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, &new_ded, ahb
    };
    VkMemoryAllocateInfo mai = {
        VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &imp,
        ahbp.allocationSize, (uint32_t)__builtin_ctz(ahbp.memoryTypeBits)
    };
    VkResult r = real_am(dev, &mai, alloc, out);
    if (r == VK_SUCCESS) {
        if (!mem_put((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)*out, ahb)) {
            AHardwareBuffer_release(ahb);
        }
        return VK_SUCCESS;
    }
    AHardwareBuffer_release(ahb);
    return r;
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkCreateImage(
        VkDevice dev, const VkImageCreateInfo *ci,
        const VkAllocationCallbacks *alloc, VkImage *out) {
    if (!real_ci) ensure_vk();
    if (!real_ci) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult r = real_ci(dev, ci, alloc, out);
    if (r == VK_SUCCESS && ci && out) {
        img_put((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)*out,
                ci->format, ci->extent.width, ci->extent.height);
    }
    return r;
}

__attribute__((visibility("default")))
VKAPI_ATTR void VKAPI_CALL vkDestroyImage(
        VkDevice dev, VkImage img, const VkAllocationCallbacks *alloc) {
    if (!real_di) ensure_vk();
    if (img != VK_NULL_HANDLE) img_del((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)img);
    if (real_di) real_di(dev, img, alloc);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkAllocateMemory(
        VkDevice dev, const VkMemoryAllocateInfo *ai,
        const VkAllocationCallbacks *alloc, VkDeviceMemory *out) {
    if (!real_am) ensure_vk();
    if (!real_am) return VK_ERROR_INITIALIZATION_FAILED;
    if (!ai || !out) return real_am(dev, ai, alloc, out);

    const VkExportMemoryAllocateInfo *exp = NULL;
    const VkMemoryDedicatedAllocateInfo *ded = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)ai->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO)
            exp = (const VkExportMemoryAllocateInfo *)p;
        else if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
            ded = (const VkMemoryDedicatedAllocateInfo *)p;
    }
    if (!exp || !(exp->handleTypes & VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID) ||
        !ded || ded->image == VK_NULL_HANDLE) {
        return real_am(dev, ai, alloc, out);
    }

    ImgSlot info = {0};
    int found = 0;
    int skip_export = 0;
    pthread_mutex_lock(&g_mu);
    found = img_get_locked((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)ded->image, &info);
    if (found && vk_to_ahb_fmt(info.fmt) != 0) skip_export = fmt_export_failed_locked(info.fmt);
    pthread_mutex_unlock(&g_mu);

    if (skip_export) {
        VkResult r_imp = alloc_via_ahb_import(dev, &info, ded->image, alloc, out);
        if (r_imp == VK_SUCCESS) return VK_SUCCESS;
    }

    VkResult r = real_am(dev, ai, alloc, out);
    if (r == VK_SUCCESS || !found) return r;

    VkResult r_imp = alloc_via_ahb_import(dev, &info, ded->image, alloc, out);
    if (r_imp == VK_SUCCESS) {
        mark_fmt_export_failed(info.fmt);
        return VK_SUCCESS;
    }
    return r;
}

__attribute__((visibility("default")))
VKAPI_ATTR void VKAPI_CALL vkFreeMemory(
        VkDevice dev, VkDeviceMemory mem, const VkAllocationCallbacks *alloc) {
    if (!real_fm) ensure_vk();
    if (mem != VK_NULL_HANDLE) mem_del((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)mem);
    if (real_fm) real_fm(dev, mem, alloc);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkGetMemoryAndroidHardwareBufferANDROID(
        VkDevice dev, const VkMemoryGetAndroidHardwareBufferInfoANDROID *info,
        struct AHardwareBuffer **out) {
    if (!real_gahb) ensure_vk();
    if (info && out) {
        AHardwareBuffer *ahb = mem_acquire((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)info->memory);
        if (ahb) {
            *out = ahb;
            return VK_SUCCESS;
        }
    }
    PFN_vkGetMemoryAndroidHardwareBufferANDROID gahb = real_gahb;
    if (!gahb && real_gdpa && dev) {
        gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)
            real_gdpa(dev, "vkGetMemoryAndroidHardwareBufferANDROID");
        if (gahb) real_gahb = gahb;
    }
    return gahb ? gahb(dev, info, out) : VK_ERROR_EXTENSION_NOT_PRESENT;
}

static PFN_vkVoidFunction wrap_fn(const char *name, PFN_vkVoidFunction fn) {
    if (!fn || !name) return fn;
    if (!strcmp(name, "vkCreateImage")) {
        if (!real_ci) real_ci = (PFN_vkCreateImage)fn;
        return (PFN_vkVoidFunction)vkCreateImage;
    }
    if (!strcmp(name, "vkDestroyImage")) {
        if (!real_di) real_di = (PFN_vkDestroyImage)fn;
        return (PFN_vkVoidFunction)vkDestroyImage;
    }
    if (!strcmp(name, "vkAllocateMemory")) {
        if (!real_am) real_am = (PFN_vkAllocateMemory)fn;
        return (PFN_vkVoidFunction)vkAllocateMemory;
    }
    if (!strcmp(name, "vkFreeMemory")) {
        if (!real_fm) real_fm = (PFN_vkFreeMemory)fn;
        return (PFN_vkVoidFunction)vkFreeMemory;
    }
    if (!strcmp(name, "vkGetMemoryAndroidHardwareBufferANDROID")) {
        if (!real_gahb) real_gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)fn;
        return (PFN_vkVoidFunction)vkGetMemoryAndroidHardwareBufferANDROID;
    }
    if (!strcmp(name, "vkGetAndroidHardwareBufferPropertiesANDROID")) {
        if (!real_gahbp) real_gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)fn;
        return fn;
    }
    return fn;
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkCreateDevice(
        VkPhysicalDevice pd, const VkDeviceCreateInfo *ci,
        const VkAllocationCallbacks *alloc, VkDevice *dev) {
    if (!real_cd) ensure_vk();
    if (!real_cd) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult r = real_cd(pd, ci, alloc, dev);
    if (r == VK_SUCCESS && dev && *dev && real_gdpa) {
        if (!real_ci) real_ci = (PFN_vkCreateImage)real_gdpa(*dev, "vkCreateImage");
        if (!real_di) real_di = (PFN_vkDestroyImage)real_gdpa(*dev, "vkDestroyImage");
        if (!real_am) real_am = (PFN_vkAllocateMemory)real_gdpa(*dev, "vkAllocateMemory");
        if (!real_fm) real_fm = (PFN_vkFreeMemory)real_gdpa(*dev, "vkFreeMemory");
        if (!real_gahb) real_gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)real_gdpa(*dev, "vkGetMemoryAndroidHardwareBufferANDROID");
        if (!real_gahbp) real_gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)real_gdpa(*dev, "vkGetAndroidHardwareBufferPropertiesANDROID");
    }
    return r;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice dev, const char *name) {
    ensure_vk();
    PFN_vkVoidFunction fn = real_gdpa ? real_gdpa(dev, name) : NULL;
    return wrap_fn(name, fn);
}

__attribute__((visibility("default")))
PFN_vkVoidFunction VKAPI_CALL vkGetInstanceProcAddr(VkInstance inst, const char *name) {
    ensure_vk();
    PFN_vkVoidFunction fn = real_gipa ? real_gipa(inst, name) : NULL;
    if (!fn || !name) return fn;
    if (!strcmp(name, "vkGetDeviceProcAddr")) {
        if (!real_gdpa) real_gdpa = (PFN_vkGetDeviceProcAddr)fn;
        return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
    }
    if (!strcmp(name, "vkCreateDevice")) {
        if (!real_cd) real_cd = (PFN_vkCreateDevice)fn;
        return (PFN_vkVoidFunction)vkCreateDevice;
    }
    return wrap_fn(name, fn);
}
