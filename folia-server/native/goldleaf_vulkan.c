/*
 * Zero-link-dependency C11 JNI + dlopen("libvulkan.so.1") Vulkan 1.1+ Compute bridge for
 * GoldLeaf SPIR-V kernels (goldleaf-ADR-029 §3).
 *
 * Design invariants:
 *   - Dynamically loads libvulkan.so.1 via dlopen (no -lvulkan link dependency; fails soft if absent).
 *   - Uniform 3-SSBO (set = 0, binding = 0..2: OutBuf, InBuf, AuxBuf) + 64-byte push_constant ABI
 *     matching VulkanSpirvBackendEmitter in :bytecode-api.
 *   - Strict lock hierarchy (S-002):
 *       Level 1: g_vk_mutex (init / compile / release / shutdown)
 *       Level 2: g_vk_devices[d].dispatch_mutex (buffer resize, descriptor update, queue submit)
 *   - Deterministic teardown of all VkShaderModule, VkPipeline, VkBuffer, VkDeviceMemory, VkFence,
 *     VkCommandPool, VkDescriptorPool, VkDevice, and VkInstance handles (S-002).
 */

#define _POSIX_C_SOURCE 200809L
#define VK_NO_PROTOTYPES

#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <vulkan/vulkan.h>

#define GOLDLEAF_MAX_VK_DEVICES 8
#define GOLDLEAF_VK_PUSH_CONST_BYTES 64

typedef struct {
    VkBuffer buffer;
    VkDeviceMemory memory;
    void* mapped_ptr;
    size_t capacity;
} GoldLeafVkBuffer;

typedef struct {
    VkPhysicalDevice phys;
    VkDevice device;
    uint32_t compute_queue_family;
    VkQueue compute_queue;
    VkCommandPool cmd_pool;
    VkCommandBuffer cmd_buf;
    VkFence fence;
    VkDescriptorSetLayout desc_layout;
    VkPipelineLayout pipeline_layout;
    VkDescriptorPool desc_pool;
    VkDescriptorSet desc_set;
    VkPhysicalDeviceMemoryProperties mem_props;
    char name[256];
    uint32_t vendor_id;
    uint32_t device_type;
    int unified_memory;
    int supports_int64;
    int supports_fp64;
    pthread_mutex_t dispatch_mutex;
    int mutex_initialized;
    GoldLeafVkBuffer out_buf;
    GoldLeafVkBuffer in_buf;
    GoldLeafVkBuffer aux_buf;
    GoldLeafVkBuffer dummy_buf;
    uint64_t dispatch_count;
} GoldLeafVkDeviceState;

typedef struct {
    int device_index;
    VkShaderModule shader_module;
    VkPipeline pipeline;
} GoldLeafVkPipelineHandle;

static pthread_mutex_t g_vk_mutex = PTHREAD_MUTEX_INITIALIZER;
static void* g_vulkan_dl = NULL;
static int g_vk_initialized = 0;
static int g_vk_active_compiles = 0;
static int g_vk_shutting_down = 0;
static VkInstance g_vk_instance = VK_NULL_HANDLE;
static GoldLeafVkDeviceState g_vk_devices[GOLDLEAF_MAX_VK_DEVICES];
static int g_vk_device_count = 0;
static char g_vk_last_error[1024];

/* Dynamically resolved Vulkan function pointers */
static PFN_vkGetInstanceProcAddr fn_vkGetInstanceProcAddr = NULL;
static PFN_vkCreateInstance fn_vkCreateInstance = NULL;
static PFN_vkDestroyInstance fn_vkDestroyInstance = NULL;
static PFN_vkEnumeratePhysicalDevices fn_vkEnumeratePhysicalDevices = NULL;
static PFN_vkGetPhysicalDeviceProperties fn_vkGetPhysicalDeviceProperties = NULL;
static PFN_vkGetPhysicalDeviceFeatures fn_vkGetPhysicalDeviceFeatures = NULL;
static PFN_vkGetPhysicalDeviceQueueFamilyProperties fn_vkGetPhysicalDeviceQueueFamilyProperties = NULL;
static PFN_vkGetPhysicalDeviceMemoryProperties fn_vkGetPhysicalDeviceMemoryProperties = NULL;
static PFN_vkCreateDevice fn_vkCreateDevice = NULL;
static PFN_vkDestroyDevice fn_vkDestroyDevice = NULL;
static PFN_vkGetDeviceQueue fn_vkGetDeviceQueue = NULL;
static PFN_vkCreateCommandPool fn_vkCreateCommandPool = NULL;
static PFN_vkDestroyCommandPool fn_vkDestroyCommandPool = NULL;
static PFN_vkAllocateCommandBuffers fn_vkAllocateCommandBuffers = NULL;
static PFN_vkBeginCommandBuffer fn_vkBeginCommandBuffer = NULL;
static PFN_vkEndCommandBuffer fn_vkEndCommandBuffer = NULL;
static PFN_vkResetCommandBuffer fn_vkResetCommandBuffer = NULL;
static PFN_vkCreateFence fn_vkCreateFence = NULL;
static PFN_vkDestroyFence fn_vkDestroyFence = NULL;
static PFN_vkResetFences fn_vkResetFences = NULL;
static PFN_vkWaitForFences fn_vkWaitForFences = NULL;
static PFN_vkCreateDescriptorSetLayout fn_vkCreateDescriptorSetLayout = NULL;
static PFN_vkDestroyDescriptorSetLayout fn_vkDestroyDescriptorSetLayout = NULL;
static PFN_vkCreatePipelineLayout fn_vkCreatePipelineLayout = NULL;
static PFN_vkDestroyPipelineLayout fn_vkDestroyPipelineLayout = NULL;
static PFN_vkCreateDescriptorPool fn_vkCreateDescriptorPool = NULL;
static PFN_vkDestroyDescriptorPool fn_vkDestroyDescriptorPool = NULL;
static PFN_vkAllocateDescriptorSets fn_vkAllocateDescriptorSets = NULL;
static PFN_vkUpdateDescriptorSets fn_vkUpdateDescriptorSets = NULL;
static PFN_vkCreateShaderModule fn_vkCreateShaderModule = NULL;
static PFN_vkDestroyShaderModule fn_vkDestroyShaderModule = NULL;
static PFN_vkCreateComputePipelines fn_vkCreateComputePipelines = NULL;
static PFN_vkDestroyPipeline fn_vkDestroyPipeline = NULL;
static PFN_vkCreateBuffer fn_vkCreateBuffer = NULL;
static PFN_vkDestroyBuffer fn_vkDestroyBuffer = NULL;
static PFN_vkGetBufferMemoryRequirements fn_vkGetBufferMemoryRequirements = NULL;
static PFN_vkAllocateMemory fn_vkAllocateMemory = NULL;
static PFN_vkFreeMemory fn_vkFreeMemory = NULL;
static PFN_vkBindBufferMemory fn_vkBindBufferMemory = NULL;
static PFN_vkMapMemory fn_vkMapMemory = NULL;
static PFN_vkUnmapMemory fn_vkUnmapMemory = NULL;
static PFN_vkCmdBindPipeline fn_vkCmdBindPipeline = NULL;
static PFN_vkCmdBindDescriptorSets fn_vkCmdBindDescriptorSets = NULL;
static PFN_vkCmdPushConstants fn_vkCmdPushConstants = NULL;
static PFN_vkCmdDispatch fn_vkCmdDispatch = NULL;
static PFN_vkCmdPipelineBarrier fn_vkCmdPipelineBarrier = NULL;
static PFN_vkQueueSubmit fn_vkQueueSubmit = NULL;
static PFN_vkDeviceWaitIdle fn_vkDeviceWaitIdle = NULL;

static uint64_t vk_monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void set_vk_last_error(const char* msg, VkResult res) {
    snprintf(g_vk_last_error, sizeof(g_vk_last_error), "%s (VkResult=%d)", msg, (int)res);
}

static int32_t find_memory_type(
    const VkPhysicalDeviceMemoryProperties* props,
    uint32_t type_filter,
    VkMemoryPropertyFlags required_flags,
    VkMemoryPropertyFlags preferred_flags
) {
    int32_t fallback = -1;
    for (uint32_t i = 0; i < props->memoryTypeCount; i++) {
        if ((type_filter & (1U << i)) == 0U) {
            continue;
        }
        VkMemoryPropertyFlags flags = props->memoryTypes[i].propertyFlags;
        if ((flags & required_flags) == required_flags) {
            if ((flags & preferred_flags) == preferred_flags) {
                return (int32_t)i;
            }
            if (fallback < 0) {
                fallback = (int32_t)i;
            }
        }
    }
    return fallback;
}

static void destroy_vk_buffer_locked(VkDevice device, GoldLeafVkBuffer* buf) {
    if (!buf) {
        return;
    }
    if (buf->mapped_ptr && buf->memory != VK_NULL_HANDLE) {
        fn_vkUnmapMemory(device, buf->memory);
        buf->mapped_ptr = NULL;
    }
    if (buf->buffer != VK_NULL_HANDLE) {
        fn_vkDestroyBuffer(device, buf->buffer, NULL);
        buf->buffer = VK_NULL_HANDLE;
    }
    if (buf->memory != VK_NULL_HANDLE) {
        fn_vkFreeMemory(device, buf->memory, NULL);
        buf->memory = VK_NULL_HANDLE;
    }
    buf->capacity = 0;
}

static VkResult ensure_vk_buffer_locked(
    GoldLeafVkDeviceState* dev,
    GoldLeafVkBuffer* slot,
    size_t required_bytes
) {
    if (required_bytes == 0) {
        required_bytes = 16;
    }
    if (slot->buffer != VK_NULL_HANDLE && slot->capacity >= required_bytes) {
        return VK_SUCCESS;
    }
    destroy_vk_buffer_locked(dev->device, slot);

    size_t alloc_bytes = required_bytes < 4096 ? 4096 : required_bytes;
    VkBufferCreateInfo bci;
    memset(&bci, 0, sizeof(bci));
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = (VkDeviceSize)alloc_bytes;
    bci.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    VkBuffer buf = VK_NULL_HANDLE;
    VkResult res = fn_vkCreateBuffer(dev->device, &bci, NULL, &buf);
    if (res != VK_SUCCESS) {
        return res;
    }

    VkMemoryRequirements mem_req;
    fn_vkGetBufferMemoryRequirements(dev->device, buf, &mem_req);
    VkMemoryPropertyFlags req_flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    VkMemoryPropertyFlags pref_flags = dev->unified_memory
        ? (req_flags | VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
        : (req_flags | VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
    int32_t mem_type = find_memory_type(&dev->mem_props, mem_req.memoryTypeBits, req_flags, pref_flags);
    if (mem_type < 0) {
        fn_vkDestroyBuffer(dev->device, buf, NULL);
        return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    }

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = mem_req.size;
    mai.memoryTypeIndex = (uint32_t)mem_type;

    VkDeviceMemory mem = VK_NULL_HANDLE;
    res = fn_vkAllocateMemory(dev->device, &mai, NULL, &mem);
    if (res != VK_SUCCESS) {
        fn_vkDestroyBuffer(dev->device, buf, NULL);
        return res;
    }

    res = fn_vkBindBufferMemory(dev->device, buf, mem, 0);
    if (res != VK_SUCCESS) {
        fn_vkFreeMemory(dev->device, mem, NULL);
        fn_vkDestroyBuffer(dev->device, buf, NULL);
        return res;
    }

    void* mapped = NULL;
    res = fn_vkMapMemory(dev->device, mem, 0, (VkDeviceSize)alloc_bytes, 0, &mapped);
    if (res != VK_SUCCESS || !mapped) {
        fn_vkFreeMemory(dev->device, mem, NULL);
        fn_vkDestroyBuffer(dev->device, buf, NULL);
        return res != VK_SUCCESS ? res : VK_ERROR_MEMORY_MAP_FAILED;
    }

    slot->buffer = buf;
    slot->memory = mem;
    slot->mapped_ptr = mapped;
    slot->capacity = alloc_bytes;
    return VK_SUCCESS;
}

static void destroy_vk_device_locked(GoldLeafVkDeviceState* dev) {
    if (!dev) {
        return;
    }
    if (dev->device != VK_NULL_HANDLE) {
        if (fn_vkDeviceWaitIdle) {
            fn_vkDeviceWaitIdle(dev->device);
        }
        destroy_vk_buffer_locked(dev->device, &dev->out_buf);
        destroy_vk_buffer_locked(dev->device, &dev->in_buf);
        destroy_vk_buffer_locked(dev->device, &dev->aux_buf);
        destroy_vk_buffer_locked(dev->device, &dev->dummy_buf);
        if (dev->fence != VK_NULL_HANDLE) {
            fn_vkDestroyFence(dev->device, dev->fence, NULL);
            dev->fence = VK_NULL_HANDLE;
        }
        if (dev->cmd_pool != VK_NULL_HANDLE) {
            fn_vkDestroyCommandPool(dev->device, dev->cmd_pool, NULL);
            dev->cmd_pool = VK_NULL_HANDLE;
            dev->cmd_buf = VK_NULL_HANDLE;
        }
        if (dev->desc_pool != VK_NULL_HANDLE) {
            fn_vkDestroyDescriptorPool(dev->device, dev->desc_pool, NULL);
            dev->desc_pool = VK_NULL_HANDLE;
            dev->desc_set = VK_NULL_HANDLE;
        }
        if (dev->pipeline_layout != VK_NULL_HANDLE) {
            fn_vkDestroyPipelineLayout(dev->device, dev->pipeline_layout, NULL);
            dev->pipeline_layout = VK_NULL_HANDLE;
        }
        if (dev->desc_layout != VK_NULL_HANDLE) {
            fn_vkDestroyDescriptorSetLayout(dev->device, dev->desc_layout, NULL);
            dev->desc_layout = VK_NULL_HANDLE;
        }
        fn_vkDestroyDevice(dev->device, NULL);
        dev->device = VK_NULL_HANDLE;
    }
    if (dev->mutex_initialized) {
        pthread_mutex_destroy(&dev->dispatch_mutex);
        dev->mutex_initialized = 0;
    }
}

static int device_priority_rank(VkPhysicalDeviceType type) {
    switch (type) {
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return 0;
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return 1;
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return 2;
        case VK_PHYSICAL_DEVICE_TYPE_CPU: return 3;
        default: return 4;
    }
}

static int detect_vk_unified_memory(
    VkPhysicalDeviceType dev_type,
    const VkPhysicalDeviceMemoryProperties* mem_props
) {
    if (dev_type == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) {
        return 1;
    }
    if (dev_type == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
        return 0;
    }
    /* For non-discrete devices, check if a large (>512 MiB) DEVICE_LOCAL | HOST_VISIBLE heap exists. */
    for (uint32_t i = 0; i < mem_props->memoryTypeCount; i++) {
        VkMemoryPropertyFlags f = mem_props->memoryTypes[i].propertyFlags;
        if ((f & (VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT))
            == (VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) {
            uint32_t heap_idx = mem_props->memoryTypes[i].heapIndex;
            if (heap_idx < mem_props->memoryHeapCount
                && mem_props->memoryHeaps[heap_idx].size >= (512ULL * 1024ULL * 1024ULL)) {
                return 1;
            }
        }
    }
    return 0;
}

static int init_single_vk_device_locked(VkPhysicalDevice phys, GoldLeafVkDeviceState* out) {
    memset(out, 0, sizeof(*out));
    out->phys = phys;

    VkPhysicalDeviceProperties props;
    fn_vkGetPhysicalDeviceProperties(phys, &props);
    VkPhysicalDeviceFeatures feats;
    fn_vkGetPhysicalDeviceFeatures(phys, &feats);
    fn_vkGetPhysicalDeviceMemoryProperties(phys, &out->mem_props);

    uint32_t qf_count = 0;
    fn_vkGetPhysicalDeviceQueueFamilyProperties(phys, &qf_count, NULL);
    if (qf_count == 0) {
        return 0;
    }
    if (qf_count > 32) {
        qf_count = 32;
    }
    VkQueueFamilyProperties qfs[32];
    fn_vkGetPhysicalDeviceQueueFamilyProperties(phys, &qf_count, qfs);

    int32_t chosen_qf = -1;
    for (uint32_t i = 0; i < qf_count; i++) {
        if ((qfs[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0U) {
            if ((qfs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) == 0U) {
                chosen_qf = (int32_t)i;
                break; /* Prefer dedicated compute queue family when available. */
            }
            if (chosen_qf < 0) {
                chosen_qf = (int32_t)i;
            }
        }
    }
    if (chosen_qf < 0) {
        return 0;
    }

    float priority = 1.0f;
    VkDeviceQueueCreateInfo dqci;
    memset(&dqci, 0, sizeof(dqci));
    dqci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    dqci.queueFamilyIndex = (uint32_t)chosen_qf;
    dqci.queueCount = 1;
    dqci.pQueuePriorities = &priority;

    VkPhysicalDeviceFeatures enabled_feats;
    memset(&enabled_feats, 0, sizeof(enabled_feats));
    if (feats.shaderInt64) {
        enabled_feats.shaderInt64 = VK_TRUE;
        out->supports_int64 = 1;
    }
    if (feats.shaderFloat64) {
        enabled_feats.shaderFloat64 = VK_TRUE;
        out->supports_fp64 = 1;
    }

    VkDeviceCreateInfo dci;
    memset(&dci, 0, sizeof(dci));
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &dqci;
    dci.pEnabledFeatures = &enabled_feats;

    VkResult res = fn_vkCreateDevice(phys, &dci, NULL, &out->device);
    if (res != VK_SUCCESS || out->device == VK_NULL_HANDLE) {
        set_vk_last_error("vkCreateDevice failed", res);
        return 0;
    }

    out->compute_queue_family = (uint32_t)chosen_qf;
    fn_vkGetDeviceQueue(out->device, out->compute_queue_family, 0, &out->compute_queue);
    strncpy(out->name, props.deviceName, sizeof(out->name) - 1);
    out->vendor_id = props.vendorID;
    out->device_type = (uint32_t)props.deviceType;
    out->unified_memory = detect_vk_unified_memory(props.deviceType, &out->mem_props);

    VkDescriptorSetLayoutBinding bindings[3];
    memset(bindings, 0, sizeof(bindings));
    for (uint32_t b = 0; b < 3; b++) {
        bindings[b].binding = b;
        bindings[b].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        bindings[b].descriptorCount = 1;
        bindings[b].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    }
    VkDescriptorSetLayoutCreateInfo dslci;
    memset(&dslci, 0, sizeof(dslci));
    dslci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    dslci.bindingCount = 3;
    dslci.pBindings = bindings;
    res = fn_vkCreateDescriptorSetLayout(out->device, &dslci, NULL, &out->desc_layout);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkCreateDescriptorSetLayout failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    VkPushConstantRange pcr;
    memset(&pcr, 0, sizeof(pcr));
    pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    pcr.offset = 0;
    pcr.size = GOLDLEAF_VK_PUSH_CONST_BYTES;

    VkPipelineLayoutCreateInfo plci;
    memset(&plci, 0, sizeof(plci));
    plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plci.setLayoutCount = 1;
    plci.pSetLayouts = &out->desc_layout;
    plci.pushConstantRangeCount = 1;
    plci.pPushConstantRanges = &pcr;
    res = fn_vkCreatePipelineLayout(out->device, &plci, NULL, &out->pipeline_layout);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkCreatePipelineLayout failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    VkDescriptorPoolSize pool_size;
    pool_size.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    pool_size.descriptorCount = 3;
    VkDescriptorPoolCreateInfo dpci;
    memset(&dpci, 0, sizeof(dpci));
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 1;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &pool_size;
    res = fn_vkCreateDescriptorPool(out->device, &dpci, NULL, &out->desc_pool);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkCreateDescriptorPool failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    VkDescriptorSetAllocateInfo dsai;
    memset(&dsai, 0, sizeof(dsai));
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = out->desc_pool;
    dsai.descriptorSetCount = 1;
    dsai.pSetLayouts = &out->desc_layout;
    res = fn_vkAllocateDescriptorSets(out->device, &dsai, &out->desc_set);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkAllocateDescriptorSets failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    VkCommandPoolCreateInfo cpci;
    memset(&cpci, 0, sizeof(cpci));
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    cpci.queueFamilyIndex = out->compute_queue_family;
    res = fn_vkCreateCommandPool(out->device, &cpci, NULL, &out->cmd_pool);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkCreateCommandPool failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    VkCommandBufferAllocateInfo cbai;
    memset(&cbai, 0, sizeof(cbai));
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = out->cmd_pool;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    res = fn_vkAllocateCommandBuffers(out->device, &cbai, &out->cmd_buf);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkAllocateCommandBuffers failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    VkFenceCreateInfo fci;
    memset(&fci, 0, sizeof(fci));
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    res = fn_vkCreateFence(out->device, &fci, NULL, &out->fence);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkCreateFence failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }

    res = ensure_vk_buffer_locked(out, &out->dummy_buf, 64);
    if (res != VK_SUCCESS) {
        set_vk_last_error("dummy SSBO allocation failed", res);
        destroy_vk_device_locked(out);
        return 0;
    }
    memset(out->dummy_buf.mapped_ptr, 0, 64);

    pthread_mutex_init(&out->dispatch_mutex, NULL);
    out->mutex_initialized = 1;
    return 1;
}

JNIEXPORT jint JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeInit(
    JNIEnv* env,
    jclass cls
) {
    (void)env;
    (void)cls;
    pthread_mutex_lock(&g_vk_mutex);
    if (g_vk_initialized) {
        int count = g_vk_device_count;
        pthread_mutex_unlock(&g_vk_mutex);
        return (jint)count;
    }

    g_vulkan_dl = dlopen("libvulkan.so.1", RTLD_LAZY | RTLD_LOCAL);
    if (!g_vulkan_dl) {
        g_vulkan_dl = dlopen("libvulkan.so", RTLD_LAZY | RTLD_LOCAL);
    }
    if (!g_vulkan_dl) {
        snprintf(g_vk_last_error, sizeof(g_vk_last_error), "libvulkan.so.1 not found");
        g_vk_initialized = 1;
        g_vk_device_count = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return -1;
    }

    fn_vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(g_vulkan_dl, "vkGetInstanceProcAddr");
    if (!fn_vkGetInstanceProcAddr) {
        snprintf(g_vk_last_error, sizeof(g_vk_last_error), "vkGetInstanceProcAddr missing");
        dlclose(g_vulkan_dl);
        g_vulkan_dl = NULL;
        g_vk_initialized = 1;
        g_vk_device_count = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return -2;
    }

    fn_vkCreateInstance = (PFN_vkCreateInstance)fn_vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    if (!fn_vkCreateInstance) {
        snprintf(g_vk_last_error, sizeof(g_vk_last_error), "vkCreateInstance missing");
        dlclose(g_vulkan_dl);
        g_vulkan_dl = NULL;
        g_vk_initialized = 1;
        g_vk_device_count = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return -2;
    }

    VkApplicationInfo app;
    memset(&app, 0, sizeof(app));
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "GoldLeaf";
    app.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    app.pEngineName = "GoldLeafCompute";
    app.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    app.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;

    VkResult res = fn_vkCreateInstance(&ici, NULL, &g_vk_instance);
    if (res != VK_SUCCESS || g_vk_instance == VK_NULL_HANDLE) {
        set_vk_last_error("vkCreateInstance failed", res);
        dlclose(g_vulkan_dl);
        g_vulkan_dl = NULL;
        g_vk_initialized = 1;
        g_vk_device_count = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return -3;
    }

#define LOAD_VK_SYM(sym) do { \
    fn_##sym = (PFN_##sym)fn_vkGetInstanceProcAddr(g_vk_instance, #sym); \
    if (!fn_##sym) { \
        snprintf(g_vk_last_error, sizeof(g_vk_last_error), "Missing Vulkan symbol: %s", #sym); \
        if (fn_vkDestroyInstance) fn_vkDestroyInstance(g_vk_instance, NULL); \
        g_vk_instance = VK_NULL_HANDLE; \
        dlclose(g_vulkan_dl); \
        g_vulkan_dl = NULL; \
        g_vk_initialized = 1; \
        g_vk_device_count = 0; \
        pthread_mutex_unlock(&g_vk_mutex); \
        return -2; \
    } \
} while (0)

    LOAD_VK_SYM(vkDestroyInstance);
    LOAD_VK_SYM(vkEnumeratePhysicalDevices);
    LOAD_VK_SYM(vkGetPhysicalDeviceProperties);
    LOAD_VK_SYM(vkGetPhysicalDeviceFeatures);
    LOAD_VK_SYM(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD_VK_SYM(vkGetPhysicalDeviceMemoryProperties);
    LOAD_VK_SYM(vkCreateDevice);
    LOAD_VK_SYM(vkDestroyDevice);
    LOAD_VK_SYM(vkGetDeviceQueue);
    LOAD_VK_SYM(vkCreateCommandPool);
    LOAD_VK_SYM(vkDestroyCommandPool);
    LOAD_VK_SYM(vkAllocateCommandBuffers);
    LOAD_VK_SYM(vkBeginCommandBuffer);
    LOAD_VK_SYM(vkEndCommandBuffer);
    LOAD_VK_SYM(vkResetCommandBuffer);
    LOAD_VK_SYM(vkCreateFence);
    LOAD_VK_SYM(vkDestroyFence);
    LOAD_VK_SYM(vkResetFences);
    LOAD_VK_SYM(vkWaitForFences);
    LOAD_VK_SYM(vkCreateDescriptorSetLayout);
    LOAD_VK_SYM(vkDestroyDescriptorSetLayout);
    LOAD_VK_SYM(vkCreatePipelineLayout);
    LOAD_VK_SYM(vkDestroyPipelineLayout);
    LOAD_VK_SYM(vkCreateDescriptorPool);
    LOAD_VK_SYM(vkDestroyDescriptorPool);
    LOAD_VK_SYM(vkAllocateDescriptorSets);
    LOAD_VK_SYM(vkUpdateDescriptorSets);
    LOAD_VK_SYM(vkCreateShaderModule);
    LOAD_VK_SYM(vkDestroyShaderModule);
    LOAD_VK_SYM(vkCreateComputePipelines);
    LOAD_VK_SYM(vkDestroyPipeline);
    LOAD_VK_SYM(vkCreateBuffer);
    LOAD_VK_SYM(vkDestroyBuffer);
    LOAD_VK_SYM(vkGetBufferMemoryRequirements);
    LOAD_VK_SYM(vkAllocateMemory);
    LOAD_VK_SYM(vkFreeMemory);
    LOAD_VK_SYM(vkBindBufferMemory);
    LOAD_VK_SYM(vkMapMemory);
    LOAD_VK_SYM(vkUnmapMemory);
    LOAD_VK_SYM(vkCmdBindPipeline);
    LOAD_VK_SYM(vkCmdBindDescriptorSets);
    LOAD_VK_SYM(vkCmdPushConstants);
    LOAD_VK_SYM(vkCmdDispatch);
    LOAD_VK_SYM(vkCmdPipelineBarrier);
    LOAD_VK_SYM(vkQueueSubmit);
    LOAD_VK_SYM(vkDeviceWaitIdle);
#undef LOAD_VK_SYM

    uint32_t phys_count = 0;
    res = fn_vkEnumeratePhysicalDevices(g_vk_instance, &phys_count, NULL);
    if (res != VK_SUCCESS || phys_count == 0) {
        g_vk_initialized = 1;
        g_vk_device_count = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return 0;
    }
    if (phys_count > 16) {
        phys_count = 16;
    }
    VkPhysicalDevice phys_list[16];
    res = fn_vkEnumeratePhysicalDevices(g_vk_instance, &phys_count, phys_list);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkEnumeratePhysicalDevices failed", res);
        g_vk_initialized = 1;
        g_vk_device_count = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return 0;
    }

    /* Sort physical devices by priority: discrete GPU -> integrated GPU -> virtual GPU -> CPU. */
    VkPhysicalDeviceProperties phys_props[16];
    int has_hw_gpu = 0;
    for (uint32_t i = 0; i < phys_count; i++) {
        fn_vkGetPhysicalDeviceProperties(phys_list[i], &phys_props[i]);
        if (phys_props[i].deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU
            || phys_props[i].deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) {
            has_hw_gpu = 1;
        }
    }
    for (uint32_t i = 0; i < phys_count; i++) {
        for (uint32_t j = i + 1; j < phys_count; j++) {
            if (device_priority_rank(phys_props[j].deviceType) < device_priority_rank(phys_props[i].deviceType)) {
                VkPhysicalDevice tp = phys_list[i];
                phys_list[i] = phys_list[j];
                phys_list[j] = tp;
                VkPhysicalDeviceProperties tpr = phys_props[i];
                phys_props[i] = phys_props[j];
                phys_props[j] = tpr;
            }
        }
    }

    const char* allow_cpu_env = getenv("GOLDLEAF_VULKAN_ALLOW_CPU");
    int allow_cpu = (allow_cpu_env && strcmp(allow_cpu_env, "1") == 0) ? 1 : 0;

    for (uint32_t i = 0; i < phys_count && g_vk_device_count < GOLDLEAF_MAX_VK_DEVICES; i++) {
        if (phys_props[i].deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU && has_hw_gpu && !allow_cpu) {
            continue;
        }
        if (init_single_vk_device_locked(phys_list[i], &g_vk_devices[g_vk_device_count])) {
            g_vk_device_count++;
        }
    }

    g_vk_initialized = 1;
    int count = g_vk_device_count;
    pthread_mutex_unlock(&g_vk_mutex);
    return (jint)count;
}

JNIEXPORT jint JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceCount(
    JNIEnv* env,
    jclass cls
) {
    (void)env;
    (void)cls;
    return (jint)g_vk_device_count;
}

JNIEXPORT jstring JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceName(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex
) {
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, g_vk_devices[deviceIndex].name);
}

JNIEXPORT jint JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceType(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex
) {
    (void)env;
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        return 0;
    }
    return (jint)g_vk_devices[deviceIndex].device_type;
}

JNIEXPORT jboolean JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceIsUnifiedMemory(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex
) {
    (void)env;
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        return JNI_FALSE;
    }
    return g_vk_devices[deviceIndex].unified_memory ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceSupportsInt64(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex
) {
    (void)env;
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        return JNI_FALSE;
    }
    return g_vk_devices[deviceIndex].supports_int64 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceSupportsFp64(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex
) {
    (void)env;
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        return JNI_FALSE;
    }
    return g_vk_devices[deviceIndex].supports_fp64 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDeviceDispatchCount(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex
) {
    (void)env;
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        return 0;
    }
    return (jlong)g_vk_devices[deviceIndex].dispatch_count;
}

JNIEXPORT jstring JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeLastError(
    JNIEnv* env,
    jclass cls
) {
    (void)cls;
    pthread_mutex_lock(&g_vk_mutex);
    jstring s = (*env)->NewStringUTF(env, g_vk_last_error);
    pthread_mutex_unlock(&g_vk_mutex);
    return s;
}

JNIEXPORT jlong JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeCompileSpirv(
    JNIEnv* env,
    jclass cls,
    jint deviceIndex,
    jbyteArray jSpirvBytes,
    jstring jEntryPoint
) {
    (void)cls;
    if (deviceIndex < 0 || deviceIndex >= g_vk_device_count || !jSpirvBytes || !jEntryPoint) {
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, jSpirvBytes);
    if (len < 20 || (len & 3) != 0) {
        return 0;
    }
    uint32_t* words = (uint32_t*)malloc((size_t)len);
    if (!words) {
        return 0;
    }
    (*env)->GetByteArrayRegion(env, jSpirvBytes, 0, len, (jbyte*)words);
    if (words[0] != 0x07230203U) {
        free(words);
        return 0;
    }
    const char* entry = (*env)->GetStringUTFChars(env, jEntryPoint, NULL);
    if (!entry) {
        free(words);
        return 0;
    }

    pthread_mutex_lock(&g_vk_mutex);
    if (g_vk_shutting_down || deviceIndex < 0 || deviceIndex >= g_vk_device_count) {
        pthread_mutex_unlock(&g_vk_mutex);
        free(words);
        (*env)->ReleaseStringUTFChars(env, jEntryPoint, entry);
        return 0;
    }
    VkDevice vk_device = g_vk_devices[deviceIndex].device;
    VkPipelineLayout vk_layout = g_vk_devices[deviceIndex].pipeline_layout;
    g_vk_active_compiles++;
    pthread_mutex_unlock(&g_vk_mutex);

    VkShaderModuleCreateInfo smci;
    memset(&smci, 0, sizeof(smci));
    smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    smci.codeSize = (size_t)len;
    smci.pCode = words;

    VkShaderModule shader = VK_NULL_HANDLE;
    VkResult res = fn_vkCreateShaderModule(vk_device, &smci, NULL, &shader);
    free(words);
    if (res != VK_SUCCESS || shader == VK_NULL_HANDLE) {
        pthread_mutex_lock(&g_vk_mutex);
        g_vk_active_compiles--;
        set_vk_last_error("vkCreateShaderModule failed", res);
        pthread_mutex_unlock(&g_vk_mutex);
        (*env)->ReleaseStringUTFChars(env, jEntryPoint, entry);
        return 0;
    }

    VkComputePipelineCreateInfo cpci;
    memset(&cpci, 0, sizeof(cpci));
    cpci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
    cpci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    cpci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    cpci.stage.module = shader;
    cpci.stage.pName = entry;
    cpci.layout = vk_layout;

    VkPipeline pipeline = VK_NULL_HANDLE;
    res = fn_vkCreateComputePipelines(vk_device, VK_NULL_HANDLE, 1, &cpci, NULL, &pipeline);
    (*env)->ReleaseStringUTFChars(env, jEntryPoint, entry);
    if (res != VK_SUCCESS || pipeline == VK_NULL_HANDLE) {
        fn_vkDestroyShaderModule(vk_device, shader, NULL);
        pthread_mutex_lock(&g_vk_mutex);
        g_vk_active_compiles--;
        set_vk_last_error("vkCreateComputePipelines failed", res);
        pthread_mutex_unlock(&g_vk_mutex);
        return 0;
    }

    pthread_mutex_lock(&g_vk_mutex);
    g_vk_active_compiles--;
    if (g_vk_shutting_down) {
        pthread_mutex_unlock(&g_vk_mutex);
        fn_vkDestroyPipeline(vk_device, pipeline, NULL);
        fn_vkDestroyShaderModule(vk_device, shader, NULL);
        return 0;
    }
    pthread_mutex_unlock(&g_vk_mutex);

    GoldLeafVkPipelineHandle* handle = (GoldLeafVkPipelineHandle*)calloc(1, sizeof(GoldLeafVkPipelineHandle));
    if (!handle) {
        fn_vkDestroyPipeline(vk_device, pipeline, NULL);
        fn_vkDestroyShaderModule(vk_device, shader, NULL);
        return 0;
    }
    handle->device_index = deviceIndex;
    handle->shader_module = shader;
    handle->pipeline = pipeline;
    return (jlong)(uintptr_t)handle;
}

JNIEXPORT void JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeReleasePipeline(
    JNIEnv* env,
    jclass cls,
    jlong jHandle
) {
    (void)env;
    (void)cls;
    GoldLeafVkPipelineHandle* handle = (GoldLeafVkPipelineHandle*)(uintptr_t)jHandle;
    if (!handle) {
        return;
    }
    pthread_mutex_lock(&g_vk_mutex);
    if (handle->device_index >= 0 && handle->device_index < g_vk_device_count) {
        GoldLeafVkDeviceState* dev = &g_vk_devices[handle->device_index];
        pthread_mutex_lock(&dev->dispatch_mutex);
        fn_vkDeviceWaitIdle(dev->device);
        if (handle->pipeline != VK_NULL_HANDLE) {
            fn_vkDestroyPipeline(dev->device, handle->pipeline, NULL);
            handle->pipeline = VK_NULL_HANDLE;
        }
        if (handle->shader_module != VK_NULL_HANDLE) {
            fn_vkDestroyShaderModule(dev->device, handle->shader_module, NULL);
            handle->shader_module = VK_NULL_HANDLE;
        }
        pthread_mutex_unlock(&dev->dispatch_mutex);
    }
    free(handle);
    pthread_mutex_unlock(&g_vk_mutex);
}

JNIEXPORT jint JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeDispatchCompute(
    JNIEnv* env,
    jclass cls,
    jlong jHandle,
    jobject jInDirectBuf,
    jint jInBytes,
    jobject jOutDirectBuf,
    jint jOutBytes,
    jobject jAuxDirectBuf,
    jint jAuxBytes,
    jintArray jPushConsts,
    jint jGroupX,
    jint jGroupY,
    jint jGroupZ,
    jlongArray jOutTimingsNs
) {
    (void)cls;
    GoldLeafVkPipelineHandle* handle = (GoldLeafVkPipelineHandle*)(uintptr_t)jHandle;
    if (!handle || handle->pipeline == VK_NULL_HANDLE || !jOutDirectBuf || jOutBytes <= 0) {
        return -1;
    }
    if (handle->device_index < 0 || handle->device_index >= g_vk_device_count) {
        return -2;
    }
    if (jGroupX <= 0 || jGroupY <= 0 || jGroupZ <= 0 || jInBytes < 0 || jAuxBytes < 0) {
        return -3;
    }

    const void* in_ptr = NULL;
    if (jInBytes > 0) {
        if (!jInDirectBuf) return -3;
        in_ptr = (*env)->GetDirectBufferAddress(env, jInDirectBuf);
        if (!in_ptr || (*env)->GetDirectBufferCapacity(env, jInDirectBuf) < (jlong)jInBytes) {
            return -4;
        }
    }
    void* out_ptr = (*env)->GetDirectBufferAddress(env, jOutDirectBuf);
    if (!out_ptr || (*env)->GetDirectBufferCapacity(env, jOutDirectBuf) < (jlong)jOutBytes) {
        return -4;
    }
    void* aux_ptr = NULL;
    if (jAuxBytes > 0) {
        if (!jAuxDirectBuf) return -3;
        aux_ptr = (*env)->GetDirectBufferAddress(env, jAuxDirectBuf);
        if (!aux_ptr || (*env)->GetDirectBufferCapacity(env, jAuxDirectBuf) < (jlong)jAuxBytes) {
            return -4;
        }
    }

    int32_t pc[16];
    memset(pc, 0, sizeof(pc));
    if (jPushConsts) {
        jsize pc_len = (*env)->GetArrayLength(env, jPushConsts);
        if (pc_len > 16) pc_len = 16;
        if (pc_len > 0) {
            (*env)->GetIntArrayRegion(env, jPushConsts, 0, pc_len, (jint*)pc);
        }
    }

    GoldLeafVkDeviceState* dev = &g_vk_devices[handle->device_index];
    pthread_mutex_lock(&dev->dispatch_mutex);

    VkResult res = ensure_vk_buffer_locked(dev, &dev->out_buf, (size_t)jOutBytes);
    if (res == VK_SUCCESS && jInBytes > 0) {
        res = ensure_vk_buffer_locked(dev, &dev->in_buf, (size_t)jInBytes);
    }
    if (res == VK_SUCCESS && jAuxBytes > 0) {
        res = ensure_vk_buffer_locked(dev, &dev->aux_buf, (size_t)jAuxBytes);
    }
    if (res != VK_SUCCESS) {
        set_vk_last_error("ensure_vk_buffer_locked failed", res);
        pthread_mutex_unlock(&dev->dispatch_mutex);
        return (jint)res;
    }

    if (jInBytes > 0) {
        memcpy(dev->in_buf.mapped_ptr, in_ptr, (size_t)jInBytes);
    }
    if (jAuxBytes > 0) {
        memcpy(dev->aux_buf.mapped_ptr, aux_ptr, (size_t)jAuxBytes);
    }

    VkDescriptorBufferInfo dbis[3];
    dbis[0].buffer = dev->out_buf.buffer;
    dbis[0].offset = 0;
    dbis[0].range = (VkDeviceSize)jOutBytes;
    dbis[1].buffer = jInBytes > 0 ? dev->in_buf.buffer : dev->dummy_buf.buffer;
    dbis[1].offset = 0;
    dbis[1].range = jInBytes > 0 ? (VkDeviceSize)jInBytes : 64;
    dbis[2].buffer = jAuxBytes > 0 ? dev->aux_buf.buffer : dev->dummy_buf.buffer;
    dbis[2].offset = 0;
    dbis[2].range = jAuxBytes > 0 ? (VkDeviceSize)jAuxBytes : 64;

    VkWriteDescriptorSet writes[3];
    memset(writes, 0, sizeof(writes));
    for (uint32_t b = 0; b < 3; b++) {
        writes[b].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[b].dstSet = dev->desc_set;
        writes[b].dstBinding = b;
        writes[b].descriptorCount = 1;
        writes[b].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writes[b].pBufferInfo = &dbis[b];
    }
    fn_vkUpdateDescriptorSets(dev->device, 3, writes, 0, NULL);

    res = fn_vkResetCommandBuffer(dev->cmd_buf, 0);
    if (res == VK_SUCCESS) {
        VkCommandBufferBeginInfo cbbi;
        memset(&cbbi, 0, sizeof(cbbi));
        cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        res = fn_vkBeginCommandBuffer(dev->cmd_buf, &cbbi);
    }
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkBeginCommandBuffer failed", res);
        pthread_mutex_unlock(&dev->dispatch_mutex);
        return (jint)res;
    }

    fn_vkCmdBindPipeline(dev->cmd_buf, VK_PIPELINE_BIND_POINT_COMPUTE, handle->pipeline);
    fn_vkCmdBindDescriptorSets(dev->cmd_buf, VK_PIPELINE_BIND_POINT_COMPUTE, dev->pipeline_layout, 0, 1, &dev->desc_set, 0, NULL);
    fn_vkCmdPushConstants(dev->cmd_buf, dev->pipeline_layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, GOLDLEAF_VK_PUSH_CONST_BYTES, pc);
    fn_vkCmdDispatch(dev->cmd_buf, (uint32_t)jGroupX, (uint32_t)jGroupY, (uint32_t)jGroupZ);

    VkMemoryBarrier mem_barrier;
    memset(&mem_barrier, 0, sizeof(mem_barrier));
    mem_barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    mem_barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    mem_barrier.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    fn_vkCmdPipelineBarrier(
        dev->cmd_buf,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_HOST_BIT,
        0,
        1, &mem_barrier,
        0, NULL,
        0, NULL
    );

    res = fn_vkEndCommandBuffer(dev->cmd_buf);
    if (res != VK_SUCCESS) {
        set_vk_last_error("vkEndCommandBuffer failed", res);
        pthread_mutex_unlock(&dev->dispatch_mutex);
        return (jint)res;
    }

    uint64_t t0 = vk_monotonic_ns();
    fn_vkResetFences(dev->device, 1, &dev->fence);
    VkSubmitInfo si;
    memset(&si, 0, sizeof(si));
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &dev->cmd_buf;
    res = fn_vkQueueSubmit(dev->compute_queue, 1, &si, dev->fence);
    if (res == VK_SUCCESS) {
        res = fn_vkWaitForFences(dev->device, 1, &dev->fence, VK_TRUE, 30000000000ULL);
    }
    uint64_t t1 = vk_monotonic_ns();

    if (res == VK_SUCCESS) {
        memcpy(out_ptr, dev->out_buf.mapped_ptr, (size_t)jOutBytes);
        if (jAuxBytes > 0) {
            memcpy(aux_ptr, dev->aux_buf.mapped_ptr, (size_t)jAuxBytes);
        }
        dev->dispatch_count++;
    } else {
        set_vk_last_error("vkQueueSubmit/vkWaitForFences failed", res);
    }
    uint64_t t2 = vk_monotonic_ns();

    pthread_mutex_unlock(&dev->dispatch_mutex);

    if (jOutTimingsNs && (*env)->GetArrayLength(env, jOutTimingsNs) >= 2) {
        jlong timings[2] = {
            (jlong)(t1 >= t0 ? (t1 - t0) : 0),
            (jlong)(t2 >= t1 ? (t2 - t1) : 0)
        };
        (*env)->SetLongArrayRegion(env, jOutTimingsNs, 0, 2, timings);
    }
    return (jint)res;
}

JNIEXPORT void JNICALL Java_dev_leafcraft_goldleaf_worldgen_GoldLeafVulkanBridge_nativeShutdown(
    JNIEnv* env,
    jclass cls
) {
    (void)env;
    (void)cls;
    pthread_mutex_lock(&g_vk_mutex);
    g_vk_shutting_down = 1;
    if (g_vk_active_compiles > 0) {
        // Defer native device/dlclose teardown to OS process exit if a daemon thread is
        // still inside vkCreateComputePipelines, preventing SIGABRT/use-after-dlclose.
        g_vk_initialized = 0;
        pthread_mutex_unlock(&g_vk_mutex);
        return;
    }
    for (int i = 0; i < g_vk_device_count; i++) {
        destroy_vk_device_locked(&g_vk_devices[i]);
    }
    g_vk_device_count = 0;
    if (g_vk_instance != VK_NULL_HANDLE && fn_vkDestroyInstance) {
        fn_vkDestroyInstance(g_vk_instance, NULL);
        g_vk_instance = VK_NULL_HANDLE;
    }
    if (g_vulkan_dl) {
        dlclose(g_vulkan_dl);
        g_vulkan_dl = NULL;
    }
    g_vk_initialized = 0;
    pthread_mutex_unlock(&g_vk_mutex);
}
