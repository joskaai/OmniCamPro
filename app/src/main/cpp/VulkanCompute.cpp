#include "VulkanCompute.h"
#include <dlfcn.h>
#include <vulkan/vulkan.h>
#include <android/log.h>
#include <cstring>

#define LOG_TAG "OmniCam/Vulkan"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace omnicam {
namespace {
struct VulkanState {
    bool probed = false;
    bool available = false;
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    uint32_t computeQueueFamily = 0;
    char driver[256] = {0};
};

VulkanState& state() {
    static VulkanState s;
    return s;
}

bool probe() {
    VulkanState& s = state();
    if (s.probed) return s.available;
    s.probed = true;

    VkApplicationInfo appInfo{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    appInfo.pApplicationName = "OmniCam Pro";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo ci{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ci.pApplicationInfo = &appInfo;
    if (vkCreateInstance(&ci, nullptr, &s.instance) != VK_SUCCESS) {
        LOGW("vkCreateInstance falló: sin backend Vulkan");
        return false;
    }

    uint32_t count = 0;
    vkEnumeratePhysicalDevices(s.instance, &count, nullptr);
    if (count == 0) { LOGW("Sin dispositivos Vulkan"); return false; }
    VkPhysicalDevice devices[8];
    count = count > 8 ? 8 : count;
    vkEnumeratePhysicalDevices(s.instance, &count, devices);
    s.physical = devices[0];

    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(s.physical, &props);
    std::snprintf(s.driver, sizeof(s.driver), "%s %u.%u.%u",
                  props.deviceName,
                  VK_VERSION_MAJOR(props.apiVersion),
                  VK_VERSION_MINOR(props.apiVersion),
                  VK_VERSION_PATCH(props.apiVersion));

    uint32_t qCount = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(s.physical, &qCount, nullptr);
    if (qCount > 0) {
        VkQueueFamilyProperties qs[16];
        qCount = qCount > 16 ? 16 : qCount;
        vkGetPhysicalDeviceQueueFamilyProperties(s.physical, &qCount, qs);
        for (uint32_t i = 0; i < qCount; ++i) {
            if (qs[i].queueFlags & VK_QUEUE_COMPUTE_BIT) { s.computeQueueFamily = i; break; }
        }
    }
    s.available = s.physical != VK_NULL_HANDLE &&
                  (props.apiVersion >= VK_API_VERSION_1_1);
    LOGI("Vulkan: %s (compute=%s)", s.driver, s.available ? "sí" : "no");
    return s.available;
}
}  // namespace

bool VulkanCompute::Available() { return probe(); }

const char* VulkanCompute::DriverVersion() {
    probe();
    return state().driver;
}

}  // namespace omnicam
