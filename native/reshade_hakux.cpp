/*
 * hakuX <-> ReShade FX runtime bridge (round 2 wiring).
 *
 * The runtime is created when the HLE presenter's swapchain is created
 * and destroyed before the swapchain's images go away. On every
 * present, on_present() runs on each presented image (LSFG generated
 * frames first, then the real frame) and the immediate command list is
 * flushed waiting on that image's drawn semaphore; the present then
 * waits on the semaphore the flush signals.
 *
 * Depth effects are hidden from the UI: they compile, but with no
 * depth buffer wired they sample a 1x1 constant and would show wrong
 * output. The scan below marks an effect file as depth-dependent when
 * its source calls ReShade::GetLinearizedDepth() (or GetDepth(),
 * which SMAA and Deband use only behind options that default off —
 * those two are explicitly excepted).
 */
#include "native/reshade_hakux.h"

/* The ReShade headers MUST come before any HakuX header that pulls in
 * volk / the system Vulkan header: glad/vulkan.h refuses to be included
 * after <vulkan/vulkan.h> was already seen (#error "header already
 * included"). The other way round works: glad defines VULKAN_H_ and
 * VULKAN_CORE_H_ itself, so the system header becomes a no-op when
 * volk.h includes it later, and volk then uses glad's identical types. */
#include "runtime.hpp"
#include "vulkan/vulkan_impl_device.hpp"
#include "vulkan/vulkan_impl_swapchain.hpp"
#include "vulkan/vulkan_impl_command_queue.hpp"
#include "vulkan/vulkan_impl_type_convert.hpp"
#include "reshade_api.hpp"
#include "glad/vulkan.h"

#include "native/app/app.h"
#include "hw/xbox/hle/host.h"
#include "hw/xbox/hle/vk/vkdev.h"

#include <android/log.h>
#include <jni.h>
#include <cctype>
#include <cstdio>
#include <stdlib.h>
#include <string.h>
#include <dirent.h>
#include <sys/stat.h>
#include <atomic>
#include <exception>
#include <filesystem>
#include <mutex>
#include <string>
#include <unordered_set>
#include <vector>

namespace fs = std::filesystem;

#define LOG_TAG "hakuX-reshade"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* The runtime's globals (reshade_bridge.cpp): the base path the
 * runtime resolves its preset/config defaults against. */
extern std::filesystem::path g_reshade_base_path;

namespace {

std::mutex g_mutex;

/* Process-lifetime objects (device-level, survive swapchain swaps). */
reshade::vulkan::device_impl *g_device = nullptr;
reshade::vulkan::command_queue_impl *g_queue = nullptr;
/* Swapchain-tied objects (recreated with every swapchain). */
reshade::vulkan::object_data<VK_OBJECT_TYPE_SWAPCHAIN_KHR> *g_sc = nullptr;
reshade::runtime *g_runtime = nullptr;
VkSwapchainKHR g_current_sc = VK_NULL_HANDLE;
bool g_runtime_failed = false; /* set when creation/init fails: do not retry every present */
/* object_data* registered for each swapchain image, keyed by handle:
 * GetPrivateData on a dead surface can return garbage with apparent
 * success (SIGABRT 2026-12-08: free() of string bytes in the destroy
 * loop), so the loop validates the read-back value against this record
 * before deleting anything. Cleared together with g_sc. */
std::unordered_map<VkImage, reshade::vulkan::object_data<VK_OBJECT_TYPE_IMAGE> *> g_registered_images;
/* Why the runtime failed to create (short code for the list status and
 * the log): set at each failure point in on_swapchain. */
std::string g_runtime_fail_reason;
/* Last swapchain the runtime was (re)created for, with a sanitized copy
 * of its create info, so a failed creation can be retried from the UI
 * (after a shader re-download) without waiting for a new swapchain. */
VkSwapchainKHR g_last_sc = VK_NULL_HANDLE;
VkSwapchainCreateInfoKHR g_last_ci = { VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR };
/* Last list status logged (list_json logs once per status change, so a
 * 1 s UI poll does not spam logcat). */
std::string g_last_list_status;

std::string g_shaders_dir; /* filesDir/reshade-shaders, from HAKUX_RESHADE_DIR */
std::unordered_set<std::string> g_depth_effects; /* effect name stems that need depth */

static GLADapiproc reshade_loader(const char *name)
{
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(hle_host_vk_loader());
    if (gipa == nullptr) return nullptr;
    GLADapiproc proc = reinterpret_cast<GLADapiproc>(gipa(g_hvk.inst, name));
    if (proc != nullptr) return proc;
    /* Turnip's vkGetInstanceProcAddr (past the Android loader) returns
     * NULL for some global entry points when called with a valid
     * instance — the same calls succeed with a NULL instance, which is
     * how volk (used by the HLE itself) resolves them. Per the Vulkan
     * spec, vkGetInstanceProcAddr(NULL, ...) must return the global
     * commands, and returns NULL for anything else, so this can only
     * rescue global/instance entry points, never device ones. */
    return reinterpret_cast<GLADapiproc>(gipa(VK_NULL_HANDLE, name));
}

/* Probe how the driver's vkGetInstanceProcAddr answers for the entry
 * points glad needs first, with the instance and with NULL: the HLE
 * resolves the global ones with a NULL instance (volk), and Turnip's
 * gipa is known to answer NULL for some of them when called with a
 * valid instance. Logged before the glad load, so the next device log
 * points at the exact entry point if the load still fails. */
static void log_loader_probes(void)
{
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(hle_host_vk_loader());
    if (gipa == nullptr) {
        LOGW("loader probes: no vkGetInstanceProcAddr");
        return;
    }
    static const char *const names[] = {
        "vkEnumerateInstanceVersion",
        "vkEnumerateInstanceExtensionProperties",
        "vkEnumerateDeviceExtensionProperties",
        "vkGetPhysicalDeviceProperties",
    };
    for (const char *name : names) {
        void *with_inst = reinterpret_cast<void *>(gipa(g_hvk.inst, name));
        void *with_null = reinterpret_cast<void *>(gipa(VK_NULL_HANDLE, name));
        LOGI("loader probe %s: with-instance=%s with-null=%s",
             name, with_inst ? "ok" : "NULL", with_null ? "ok" : "NULL");
    }
}

/* The queue family properties (the command_queue_impl needs them:
 * queue flags pick the immediate command list kind). vkGetPhysical-
 * DeviceQueueFamilyProperties is an instance-level entry point, so it
 * is not in the device table (g_hvk.t): resolve it through the
 * driver's vkGetInstanceProcAddr instead. */
static bool get_queue_family_props(VkQueueFamilyProperties *out)
{
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(hle_host_vk_loader());
    if (gipa == nullptr) return false;
    auto fn = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(
        gipa(g_hvk.inst, "vkGetPhysicalDeviceQueueFamilyProperties"));
    if (fn == nullptr) return false;
    uint32_t count = 0;
    fn(g_hvk.phys, &count, nullptr);
    if (g_hvk.qfam >= count) return false;
    std::vector<VkQueueFamilyProperties> props(count);
    fn(g_hvk.phys, &count, props.data());
    *out = props[g_hvk.qfam];
    return true;
}

/* vkGetSwapchainImagesKHR is NULL in the HLE's device table (g_hvk.t):
 * on this driver vkGetDeviceProcAddr answers NULL for it, while
 * vkGetInstanceProcAddr resolves it (the glad context loads it the
 * same way — it never appears in the loader's "invalid" lines). The
 * bridge called the table's slot and died on it (build 12218a1,
 * tombstone return 0x305E38 at reshade_hakux.cpp:490, SIGSEGV pc=0),
 * so never call that slot: resolve it here and refuse to call a NULL
 * pointer. Resolved once (the device never changes) and cached. */
static PFN_vkGetSwapchainImagesKHR get_swapchain_images_fn(void)
{
    static PFN_vkGetSwapchainImagesKHR fn = nullptr;
    static bool tried = false;
    if (tried) return fn;
    tried = true;
    auto proc = reshade_loader("vkGetSwapchainImagesKHR");
    fn = reinterpret_cast<PFN_vkGetSwapchainImagesKHR>(proc);
    if (fn == nullptr) {
        /* Last resort: the device proc addr for this device. */
        auto gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(
            reshade_loader("vkGetDeviceProcAddr"));
        if (gdpa != nullptr)
            fn = reinterpret_cast<PFN_vkGetSwapchainImagesKHR>(
                gdpa(g_hvk.dev, "vkGetSwapchainImagesKHR"));
    }
    LOGI("vkGetSwapchainImagesKHR: g_hvk.t=%p resolved=%p",
         (void *)g_hvk.t.vkGetSwapchainImagesKHR, (void *)fn);
    return fn;
}

bool ensure_device(void)
{
    if (g_device != nullptr) return true;
    if (!hle_vk_ready()) return false;

    log_loader_probes();
    GladVulkanContext ctx = {};
    if (!gladLoadVulkanContext(&ctx, g_hvk.phys, reshade_loader)) {
        LOGE("gladLoadVulkanContext failed (glad version flags 1.0=%d 1.1=%d 1.2=%d 1.3=%d)",
             ctx.VERSION_1_0, ctx.VERSION_1_1, ctx.VERSION_1_2, ctx.VERSION_1_3);
        return false;
    }
    LOGI("glad loaded (version flags 1.0=%d 1.1=%d 1.2=%d 1.3=%d)",
         ctx.VERSION_1_0, ctx.VERSION_1_1, ctx.VERSION_1_2, ctx.VERSION_1_3);
    g_device = new reshade::vulkan::device_impl(
        g_hvk.dev, g_hvk.phys, g_hvk.inst, ctx, g_hvk.enabled_features,
        VK_API_VERSION_1_3);

    VkQueueFamilyProperties qfam_props = {};
    if (!get_queue_family_props(&qfam_props)) {
        LOGE("could not read queue family %u properties", g_hvk.qfam);
        delete g_device;
        g_device = nullptr;
        return false;
    }
    g_queue = new reshade::vulkan::command_queue_impl(
        g_device, g_hvk.qfam, qfam_props, g_hvk.queue);
    LOGI("device/queue impls created (queue family %u)", g_hvk.qfam);
    return true;
}

/* Scan the downloaded shader packs for depth-dependent effects.
 * An effect file is depth-dependent when its source calls the depth
 * intrinsics. SMAA and Deband are excepted: they only sample depth
 * behind options that default off (predication / enable_depthbuffer),
 * so they are safe to show.
 *
 * This deliberately walks the tree with opendir/readdir (C) instead
 * of std::filesystem::recursive_directory_iterator: on this device the
 * iterator's destruction crashed with SIGSEGV (pc=0, null-pointer call)
 * right after the scan finished (build edd150ce, tombstone return
 * 0x3057A8 in scan_depth_effects). A null function pointer inside
 * libc++'s filesystem machinery cannot be caught by try/catch, so
 * that path is gone. The traversal is depth-first with an explicit
 * stack; the visible behaviour (which stems are hidden, the log
 * lines) is unchanged. */
void scan_depth_effects(const std::string &shaders_root)
{
    g_depth_effects.clear();
    struct stat st;
    if (stat(shaders_root.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) return;
    std::vector<std::string> dirs;
    dirs.push_back(shaders_root);
    while (!dirs.empty()) {
        std::string dir = std::move(dirs.back());
        dirs.pop_back();
        DIR *d = opendir(dir.c_str());
        if (d == nullptr) continue;
        struct dirent *ent;
        while ((ent = readdir(d)) != nullptr) {
            const char *name = ent->d_name;
            if (name[0] == '.' && (name[1] == '\0' ||
                                   (name[1] == '.' && name[2] == '\0')))
                continue;
            std::string path = dir + '/' + name;
            if (ent->d_type == DT_DIR) {
                dirs.push_back(std::move(path));
                continue;
            }
            if (ent->d_type != DT_REG) {
                /* Symlink or a filesystem that does not report the
                 * type: resolve it like is_regular_file() would. */
                if (ent->d_type != DT_LNK && ent->d_type != DT_UNKNOWN)
                    continue;
                struct stat fst;
                if (stat(path.c_str(), &fst) != 0) continue;
                if (S_ISDIR(fst.st_mode)) {
                    dirs.push_back(std::move(path));
                    continue;
                }
                if (!S_ISREG(fst.st_mode)) continue;
            }
            const char *dot = strrchr(name, '.');
            if (dot == nullptr || dot == name || strcmp(dot, ".fx") != 0)
                continue;
            std::string stem(name, (size_t)(dot - name));
            if (stem == "SMAA" || stem == "Deband") continue;
            FILE *f = fopen(path.c_str(), "rb");
            if (f == nullptr) continue;
            std::string src;
            char buf[8192];
            size_t n;
            while ((n = fread(buf, 1, sizeof(buf), f)) > 0) src.append(buf, n);
            fclose(f);
            if (src.find("GetLinearizedDepth") != std::string::npos ||
                src.find("GetDepth(") != std::string::npos) {
                g_depth_effects.insert(stem);
                LOGI("depth effect hidden from UI: %s", stem.c_str());
            }
        }
        closedir(d);
    }
    LOGI("depth scan: %zu depth-dependent effect(s) in %s",
         g_depth_effects.size(), shaders_root.c_str());
}

/* Write ReShade.ini (only when missing) so the runtime finds the
 * downloaded packs and keeps its cache/preset inside the app's
 * private storage. Returns the config path. */
fs::path ensure_config(const fs::path &root)
{
    const fs::path shaders = root / "Shaders";
    const fs::path cache = root / "cache";
    const fs::path preset = root / "ReShadePreset.ini";
    const fs::path config = root / "ReShade.ini";
    std::error_code ec;
    fs::create_directories(cache, ec);
    if (!fs::exists(config, ec)) {
        FILE *f = fopen(config.string().c_str(), "w");
        if (f != nullptr) {
            fprintf(f, "[GENERAL]\n");
            fprintf(f, "EffectSearchPaths=%s\n", shaders.string().c_str());
            fprintf(f, "IntermediateCachePath=%s\n", cache.string().c_str());
            fprintf(f, "PresetPath=%s\n", preset.string().c_str());
            fclose(f);
            LOGI("wrote %s", config.string().c_str());
        } else {
            LOGW("could not write %s", config.string().c_str());
        }
    }
    return config;
}

/* Tear down the swapchain-tied runtime and its swapchain object.
 * Must never throw: it runs on the failure paths of on_swapchain and
 * from the C callers, where an exception would escape into C code and
 * abort the whole app (the #1108 startup crash: an exception thrown
 * from `delete g_sc` crossed the extern "C" boundary and killed the
 * game 6 ms after glad loaded). Every step is guarded and the
 * globals are nulled BEFORE the object is deleted, so a throw
 * mid-teardown can never cause a double delete on the next call — a
 * leaked object is a lesser evil than a crash. `reason` names the
 * call site in the log, so the next device log points at the exact
 * step if a teardown ever throws. */
void destroy_runtime_locked(const char *reason)
{
    LOGI("destroy runtime (%s): runtime=%p sc=%p device=%p",
         reason, (void *)g_runtime, (void *)g_sc, (void *)g_device);
    if (g_runtime != nullptr) {
        /* on_reset destroys the effects (joins the worker threads,
         * waits for the queue to go idle) before the swapchain's
         * images — which the runtime's RTVs reference — are gone. */
        reshade::runtime *rt = g_runtime;
        g_runtime = nullptr;
        try {
            rt->on_reset();
            LOGI("destroy runtime (%s): on_reset ok", reason);
        } catch (const std::exception &e) {
            LOGE("destroy runtime (%s): excecao em on_reset: %s", reason, e.what());
        } catch (...) {
            LOGE("destroy runtime (%s): excecao desconhecida em on_reset", reason);
        }
        try {
            delete rt;
            LOGI("destroy runtime (%s): runtime apagado", reason);
        } catch (const std::exception &e) {
            LOGE("destroy runtime (%s): excecao em delete runtime: %s", reason, e.what());
        } catch (...) {
            LOGE("destroy runtime (%s): excecao desconhecida em delete runtime", reason);
        }
    }
    if (g_sc != nullptr) {
        /* Undo the swapchain-image registration done in on_swapchain:
         * the images go away with the swapchain, and a new swapchain
         * may reuse the handles. Runs while the images still exist
         * (on_swapchain_gone is called before vkDestroySwapchainKHR). */
        reshade::vulkan::object_data<VK_OBJECT_TYPE_SWAPCHAIN_KHR> *sc_obj = g_sc;
        g_sc = nullptr;
        g_current_sc = VK_NULL_HANDLE;
        const size_t nimg = sc_obj->_back_buffers.size();
        if (g_device != nullptr) {
            size_t skipped = 0;
            for (size_t i = 0; i < nimg; ++i) {
                VkImage image = sc_obj->_back_buffers[i];
                try {
                    /* Validate before deleting: after a surface loss
                     * the driver can hand back garbage with apparent
                     * success (SIGABRT 2026-12-08, free() of string
                     * bytes from a dead swapchain image slot). The
                     * read goes through the device's own dispatch
                     * table and slot — the same path register and
                     * unregister use — and is checked against the
                     * pointer saved at registration time. */
                    auto it = g_registered_images.find(image);
                    reshade::vulkan::object_data<VK_OBJECT_TYPE_IMAGE> *expected =
                        (it != g_registered_images.end()) ? it->second : nullptr;
                    reshade::vulkan::object_data<VK_OBJECT_TYPE_IMAGE> *stored =
                        g_device->get_private_data_for_object<VK_OBJECT_TYPE_IMAGE, true>(image);
                    if (expected != nullptr && stored == expected) {
                        g_device->unregister_object<VK_OBJECT_TYPE_IMAGE>(image);
                    } else {
                        /* 0 = already destroyed (e.g. by on_reset);
                         * anything else = garbage from a dead surface.
                         * Either way do NOT delete: a leaked
                         * object_data (~100 bytes) is a lesser evil
                         * than a crash. Just clear the slot. */
                        if (stored != nullptr)
                            LOGE("destroy runtime (%s): imagem %zu (%p): dado privado corrompido %p (esperado %p), pulando delete",
                                 reason, i, (void *)image, (void *)stored, (void *)expected);
                        else
                            LOGW("destroy runtime (%s): imagem %zu (%p): dado privado ja zerado, pulando delete",
                                 reason, i, (void *)image);
                        g_device->unregister_object<VK_OBJECT_TYPE_IMAGE, false>(image);
                        ++skipped;
                    }
                } catch (const std::exception &e) {
                    LOGE("destroy runtime (%s): excecao em unregister imagem: %s", reason, e.what());
                } catch (...) {
                    LOGE("destroy runtime (%s): excecao desconhecida em unregister imagem", reason);
                }
                g_registered_images.erase(image);
            }
            LOGI("destroy runtime (%s): %zu imagem(ns) sem registro (%zu pulada(s))", reason, nimg, skipped);
        }
        /* The vendored ~api_object_impl asserts _private_data.empty():
         * log how many private entries the swapchain object still
         * holds before it is deleted, so the next device log shows
         * whether anything was attached to it. */
        LOGI("destroy runtime (%s): apagando swapchain (%zu imagem(ns), dados privados=%zu)",
             reason, nimg, sc_obj->private_data_count());
        try {
            delete sc_obj;
            LOGI("destroy runtime (%s): swapchain apagado", reason);
        } catch (const std::exception &e) {
            LOGE("destroy runtime (%s): excecao em delete swapchain: %s", reason, e.what());
        } catch (...) {
            LOGE("destroy runtime (%s): excecao desconhecida em delete swapchain", reason);
        }
    }
    g_current_sc = VK_NULL_HANDLE;
}

bool any_technique_enabled_locked(void)
{
    if (g_runtime == nullptr || g_runtime->is_loading()) return false;
    bool any = false;
    /* The template overloads (2-arg enumerate_*, scalar set_uniform_*)
     * live on api::effect_runtime; the concrete runtime class hides
     * them with its virtual overrides, so call through the base. */
    reshade::api::effect_runtime *rt = g_runtime;
    rt->enumerate_techniques(nullptr, [&any](reshade::api::effect_runtime *rt,
                                             reshade::api::effect_technique tech) {
        if (rt->get_technique_state(tech)) any = true;
    });
    return any;
}

size_t technique_count_locked(void)
{
    if (g_runtime == nullptr || g_runtime->is_loading()) return 0;
    size_t count = 0;
    /* See any_technique_enabled_locked: call the template overloads
     * through the base interface (the concrete class hides them). */
    reshade::api::effect_runtime *rt = g_runtime;
    rt->enumerate_techniques(nullptr, [&count](reshade::api::effect_runtime *,
                                               reshade::api::effect_technique) {
        ++count;
    });
    return count;
}

std::string json_escape(const std::string &s)
{
    std::string out;
    for (char c : s) {
        switch (c) {
        case '"': out += "\\\""; break;
        case '\\': out += "\\\\"; break;
        case '\n': out += "\\n"; break;
        case '\r': out += "\\r"; break;
        case '\t': out += "\\t"; break;
        default:
            if (static_cast<unsigned char>(c) < 0x20) {
                char tmp[8];
                snprintf(tmp, sizeof(tmp), "\\u%04x", c);
                out += tmp;
            } else {
                out += c;
            }
        }
    }
    return out;
}

bool is_special_uniform(const std::string &name)
{
    std::string lower;
    lower.reserve(name.size());
    for (char c : name) lower += static_cast<char>(tolower(static_cast<unsigned char>(c)));
    return lower == "frametime" || lower == "framecount" ||
           lower == "random" || lower == "pingpong";
}

} /* namespace */

extern "C" {

void reshade_hakux_on_swapchain(VkSwapchainKHR sc,
                                const struct VkSwapchainCreateInfoKHR *ci)
{
    /* An exception must never escape into the C caller (swapchain.c):
     * an uncaught exception through an extern "C" boundary calls
     * std::terminate and aborts the whole app — the #1108 startup
     * crash (SIGABRT 6 ms after glad loaded, thrown from the
     * swapchain teardown). Post-processing must never kill the game:
     * log it, tear the partial state down, and let the native chain
     * run. The lock_guard is destroyed by unwinding before the catch
     * runs, so the catch below may re-lock safely. */
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (sc == VK_NULL_HANDLE || ci == nullptr) return;
    /* Remember where to retry creation from (sanitized: the pointed-to
     * arrays belong to the caller and may not outlive this call). */
    g_last_sc = sc;
    g_last_ci = *ci;
    g_last_ci.pNext = nullptr;
    g_last_ci.pQueueFamilyIndices = nullptr;
    g_last_ci.oldSwapchain = VK_NULL_HANDLE;
    if (g_runtime != nullptr && sc == g_current_sc) return; /* already wired */

    /* A new swapchain: the old runtime's RTVs reference the old
     * images, which are already gone (or going). Tear it down first. */
    destroy_runtime_locked("on_swapchain:novo");
    g_runtime_failed = false;
    g_runtime_fail_reason.clear();

    const char *dir = getenv("HAKUX_RESHADE_DIR");
    if (dir == nullptr || dir[0] == '\0') {
        LOGW("HAKUX_RESHADE_DIR not set: runtime not created (native chain stays active)");
        g_runtime_fail_reason = "dir_nao_configurado";
        g_runtime_failed = true;
        return;
    }
    g_shaders_dir = dir;
    const fs::path root(g_shaders_dir);
    std::error_code ec;
    if (!fs::is_directory(root / "Shaders", ec)) {
        LOGW("shaders not installed yet (%s): runtime not created",
             (root / "Shaders").string().c_str());
        g_runtime_fail_reason = "shaders_nao_instalados";
        g_runtime_failed = true;
        return;
    }

    if (!ensure_device()) {
        g_runtime_fail_reason = "dispositivo";
        g_runtime_failed = true;
        return;
    }

    /* The runtime reads its config (and preset) at construction. */
    g_reshade_base_path = root;
    const fs::path config = ensure_config(root);
    scan_depth_effects(g_shaders_dir + "/Shaders");

    g_sc = new reshade::vulkan::object_data<VK_OBJECT_TYPE_SWAPCHAIN_KHR>(
        g_device, sc, *ci, nullptr);
    /* _back_buffers is never filled by the vendored swapchain impl
     * (upstream's hook code did that); fill it from the swapchain.
     * Never call g_hvk.t.vkGetSwapchainImagesKHR: that slot is NULL
     * on this driver (see get_swapchain_images_fn). */
    auto get_images = get_swapchain_images_fn();
    if (get_images == nullptr) {
        LOGE("vkGetSwapchainImagesKHR unavailable (g_hvk.t=%p): native chain stays active",
             (void *)g_hvk.t.vkGetSwapchainImagesKHR);
        destroy_runtime_locked("on_swapchain:imagens_resolver");
        g_runtime_fail_reason = "swapchain_imagens";
        g_runtime_failed = true;
        return;
    }
    uint32_t count = 0;
    if (get_images(g_hvk.dev, sc, &count, nullptr) != VK_SUCCESS ||
        count == 0) {
        LOGE("vkGetSwapchainImagesKHR count failed");
        destroy_runtime_locked("on_swapchain:imagens_contagem");
        g_runtime_fail_reason = "swapchain_imagens";
        g_runtime_failed = true;
        return;
    }
    g_sc->_back_buffers.resize(count);
    if (get_images(g_hvk.dev, sc, &count, g_sc->_back_buffers.data()) != VK_SUCCESS) {
        LOGE("vkGetSwapchainImagesKHR failed");
        destroy_runtime_locked("on_swapchain:imagens");
        g_runtime_fail_reason = "swapchain_imagens";
        g_runtime_failed = true;
        return;
    }
    g_sc->_back_buffers.resize(count);

    /* The vendored ReShade device impl only knows images it created
     * itself: get_resource_desc() and create_resource_view() look the
     * image up by private data and return a zero desc / false for
     * anything else. Swapchain images are created by the driver, so
     * register them here with their real create info — without this,
     * on_init() sees a 0x0 back buffer and fails every time
     * (and create_resource_view would fail the same way right after). */
    for (VkImage image : g_sc->_back_buffers) {
        reshade::vulkan::object_data<VK_OBJECT_TYPE_IMAGE> data;
        data.create_info = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO };
        data.create_info.imageType = VK_IMAGE_TYPE_2D;
        data.create_info.format = ci->imageFormat;
        data.create_info.extent = { ci->imageExtent.width, ci->imageExtent.height, 1 };
        data.create_info.mipLevels = 1;
        data.create_info.arrayLayers = ci->imageArrayLayers;
        data.create_info.samples = VK_SAMPLE_COUNT_1_BIT;
        data.create_info.tiling = VK_IMAGE_TILING_OPTIMAL;
        data.create_info.usage = ci->imageUsage;
        data.create_info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        data.create_info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        g_registered_images[image] =
            g_device->register_object<VK_OBJECT_TYPE_IMAGE>(image, std::move(data));
    }
    LOGI("registered %u swapchain image(s) with the ReShade device (%ux%u, format %d)",
         count, ci->imageExtent.width, ci->imageExtent.height, (int)ci->imageFormat);

    g_runtime = new reshade::runtime(g_sc, g_queue, config, false);
    if (!g_runtime->on_init()) {
        LOGE("runtime on_init failed: native chain stays active");
        destroy_runtime_locked("on_swapchain:on_init");
        g_runtime_fail_reason = "on_init";
        g_runtime_failed = true;
        return;
    }
    g_current_sc = sc;
    LOGI("runtime created for swapchain %p (%u back buffers, shaders %s)",
         (void *)sc, count, g_shaders_dir.c_str());
    } catch (const std::exception &e) {
        std::lock_guard<std::mutex> lock(g_mutex);
        LOGE("excecao em reshade_hakux_on_swapchain: %s (runtime nao criado, cadeia nativa continua)", e.what());
        destroy_runtime_locked("on_swapchain:excecao");
        g_runtime_failed = true;
        g_runtime_fail_reason = "excecao";
    } catch (...) {
        std::lock_guard<std::mutex> lock(g_mutex);
        LOGE("excecao desconhecida em reshade_hakux_on_swapchain (runtime nao criado, cadeia nativa continua)");
        destroy_runtime_locked("on_swapchain:excecao");
        g_runtime_failed = true;
        g_runtime_fail_reason = "excecao";
    }
}

void reshade_hakux_on_swapchain_gone(void)
{
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    destroy_runtime_locked("swapchain_gone");
    /* Device/queue impls live on: they are device-level and the next
     * swapchain reuses them. */
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_on_swapchain_gone: %s (cadeia nativa continua)", e.what());
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_on_swapchain_gone (cadeia nativa continua)");
    }
}

bool reshade_hakux_active(void)
{
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_runtime == nullptr || g_runtime_failed) return false;
    if (!nc_present_postfx_master()) return false;
    if (any_technique_enabled_locked()) return true;
    /* The runtime is born with zero techniques and they are only
     * loaded inside on_present() (the first load happens on the
     * runtime's frame 0); with zero techniques this would stay false
     * forever, on_present would never run and the list would stay
     * "sem_efeitos" forever. Let the HLE call present_image while
     * the runtime is loading or still has no technique at all. Once
     * loaded, with techniques and none enabled, this goes back to
     * false and the native chain (Bloom etc.) keeps running. */
    if (g_runtime->is_loading()) return true;
    return technique_count_locked() == 0;
    } catch (const std::exception &e) {
        static std::atomic<bool> logged(false);
        if (!logged.exchange(true))
            LOGE("excecao em reshade_hakux_active: %s (cadeia nativa continua)", e.what());
        return false;
    } catch (...) {
        static std::atomic<bool> logged_unknown(false);
        if (!logged_unknown.exchange(true))
            LOGE("excecao desconhecida em reshade_hakux_active (cadeia nativa continua)");
        return false;
    }
}

bool reshade_hakux_present_image(uint32_t image_index, uint64_t drawn_sem,
                                 uint64_t *out_wait_sem)
{
    if (out_wait_sem == nullptr) return false;
    *out_wait_sem = drawn_sem;
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_runtime == nullptr || g_runtime_failed) return false;
    if (!nc_present_postfx_master()) return false;

    /* One current back buffer per on_present() call: the runtime
     * renders into the image at _swap_index. */
    if (image_index >= g_sc->_back_buffers.size()) return false;
    g_sc->_swap_index = image_index;
    /* The first effect load only happens inside on_present() (the
     * runtime's frame 0); with zero techniques the enabled check
     * below would bar this call forever and the list would never be
     * filled. Call on_present() first; the check still runs after
     * it, skipping the flush when the runtime rendered nothing. */
    g_runtime->on_present();
    if (!any_technique_enabled_locked()) return false;

    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSemaphore wait = reinterpret_cast<VkSemaphore>(drawn_sem);
    VkSubmitInfo info = { VK_STRUCTURE_TYPE_SUBMIT_INFO };
    info.waitSemaphoreCount = 1;
    info.pWaitSemaphores = &wait;
    info.pWaitDstStageMask = &stage;
    /* The flush submits the immediate command list waiting on
     * drawn_sem, then rewrites this info in place to wait on the
     * semaphore it signals. When it rendered nothing (_has_commands
     * false) it returns without submitting or rewriting. */
    g_queue->flush_immediate_command_list(&info);
    if (info.pWaitSemaphores == nullptr || info.pWaitSemaphores[0] == wait) {
        return false; /* runtime rendered nothing: present on drawn_sem */
    }
    *out_wait_sem = reinterpret_cast<uint64_t>(info.pWaitSemaphores[0]);
    return true;
    } catch (const std::exception &e) {
        /* Runs every frame: log only the first exception, then fall
         * back to the native chain. Reset the wait semaphore to the
         * frame's own drawn_sem: the flush may have rewritten it
         * before throwing, and a false return must present on
         * drawn_sem (see the header contract). */
        *out_wait_sem = drawn_sem;
        static std::atomic<bool> logged(false);
        if (!logged.exchange(true))
            LOGE("excecao em reshade_hakux_present_image: %s (cadeia nativa continua)", e.what());
        return false;
    } catch (...) {
        *out_wait_sem = drawn_sem;
        static std::atomic<bool> logged_unknown(false);
        if (!logged_unknown.exchange(true))
            LOGE("excecao desconhecida em reshade_hakux_present_image (cadeia nativa continua)");
        return false;
    }
}

char *reshade_hakux_list_json(void)
{
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    /* The UI needs the state even when there is no runtime: report it
     * instead of nullptr, so the menu can show why the list is empty
     * instead of silently falling back to the 4 native effects. */
    if (g_runtime == nullptr) {
        const std::string status = g_runtime_failed ? "falhou" : "nao_criado";
        if (status != g_last_list_status) {
            g_last_list_status = status;
            LOGW("reshade list: status=%s detail=%s shaders=%s",
                 status.c_str(), g_runtime_fail_reason.c_str(),
                 g_shaders_dir.c_str());
        }
        std::string json = "{\"ready\":false,\"loading\":false,\"active\":false,\"status\":\"";
        json += status + "\",\"detail\":\"" + json_escape(g_runtime_fail_reason) +
                "\",\"effects\":[]}";
        return strdup(json.c_str());
    }

    const bool loading = g_runtime->is_loading();

    /* Group techniques by effect file, first-seen order. Depth
     * effects are skipped entirely (hidden until depth is wired). */
    struct Uniform { std::string name, label; float minv, maxv, value; };
    struct Technique { std::string name; bool enabled; std::vector<Uniform> uniforms; };
    struct Effect { std::string file; std::vector<Technique> techniques; };
    std::vector<Effect> effects;

    if (!loading) {
        /* See any_technique_enabled_locked: call the template overloads
         * through the base interface (the concrete class hides them). */
        reshade::api::effect_runtime *rt_api = g_runtime;
        rt_api->enumerate_techniques(nullptr,
            [&](reshade::api::effect_runtime *rt, reshade::api::effect_technique tech) {
                char effect_name[256] = {};
                rt->get_technique_effect_name(tech, effect_name);
                const std::string effect(effect_name);
                /* Depth effects stay hidden. */
                const std::string stem = fs::path(effect).stem().string();
                if (g_depth_effects.count(stem) != 0) return;
                char tech_name[256] = {};
                rt->get_technique_name(tech, tech_name);
                Technique t;
                t.name = tech_name;
                t.enabled = rt->get_technique_state(tech);
                rt->enumerate_uniform_variables(effect.c_str(),
                    [&](reshade::api::effect_runtime *urt, reshade::api::effect_uniform_variable var) {
                        reshade::api::format base = reshade::api::format::unknown;
                        uint32_t rows = 0, cols = 0;
                        urt->get_uniform_variable_type(var, &base, &rows, &cols);
                        if (base != reshade::api::format::r32_float || rows != 1 || cols != 1) return;
                        char vname[256] = {};
                        urt->get_uniform_variable_name(var, vname);
                        const std::string name(vname);
                        if (is_special_uniform(name)) return;
                        char label[256] = {};
                        size_t label_size = sizeof(label);
                        if (!urt->get_annotation_string_from_uniform_variable(var, "ui_label", label, &label_size) ||
                            label[0] == '\0') return;
                        char ui_type[64] = {};
                        size_t ui_type_size = sizeof(ui_type);
                        if (urt->get_annotation_string_from_uniform_variable(var, "ui_type", ui_type, &ui_type_size) &&
                            ui_type[0] != '\0' &&
                            std::string(ui_type) != "slider" && std::string(ui_type) != "drag") return;
                        float minv = 0.0f, maxv = 1.0f;
                        urt->get_annotation_float_from_uniform_variable(var, "ui_min", &minv, 1);
                        urt->get_annotation_float_from_uniform_variable(var, "ui_max", &maxv, 1);
                        float value = 0.0f;
                        urt->get_uniform_value_float(var, &value, 1);
                        t.uniforms.push_back({ name, label, minv, maxv, value });
                    });
                for (auto &e : effects) {
                    if (e.file == effect) { e.techniques.push_back(std::move(t)); return; }
                }
                Effect e;
                e.file = effect;
                e.techniques.push_back(std::move(t));
                effects.push_back(std::move(e));
            });
    }

    const std::string status =
        loading ? "carregando" : (effects.empty() ? "sem_efeitos" : "pronto");
    if (status != g_last_list_status) {
        g_last_list_status = status;
        LOGI("reshade list: status=%s effects=%zu shaders=%s",
             status.c_str(), effects.size(), g_shaders_dir.c_str());
    }
    std::string json = "{\"ready\":";
    json += (!loading ? "true" : "false");
    json += ",\"loading\":";
    json += (loading ? "true" : "false");
    json += ",\"active\":";
    json += (any_technique_enabled_locked() ? "true" : "false");
    json += ",\"status\":\"" + status + "\"";
    json += ",\"effects\":[";

    bool first_effect = true;
    for (const auto &e : effects) {
        if (!first_effect) json += ",";
        first_effect = false;
        json += "{\"file\":\"" + json_escape(e.file) + "\",\"techniques\":[";
        bool first_tech = true;
        for (const auto &t : e.techniques) {
            if (!first_tech) json += ",";
            first_tech = false;
            json += "{\"name\":\"" + json_escape(t.name) + "\",\"enabled\":";
            json += (t.enabled ? "true" : "false");
            json += ",\"uniforms\":[";
            bool first_u = true;
            for (const auto &u : t.uniforms) {
                if (!first_u) json += ",";
                first_u = false;
                char tmp[256];
                snprintf(tmp, sizeof(tmp), "\"min\":%g,\"max\":%g,\"value\":%g",
                         u.minv, u.maxv, u.value);
                json += "{\"name\":\"" + json_escape(u.name) + "\",\"label\":\"" +
                        json_escape(u.label) + "\"," + tmp + "}";
            }
            json += "]}";
        }
        json += "]}";
    }
    json += "]}";
    return strdup(json.c_str());
    } catch (const std::exception &e) {
        /* Polled once a second by the UI: log only the first
         * exception and report the failure with its real reason, so
         * the menu shows "falhou / excecao" instead of an empty list. */
        static std::atomic<bool> logged(false);
        if (!logged.exchange(true))
            LOGE("excecao em reshade_hakux_list_json: %s", e.what());
        return strdup("{\"ready\":false,\"loading\":false,\"active\":false,\"status\":\"falhou\",\"detail\":\"excecao\",\"effects\":[]}");
    } catch (...) {
        static std::atomic<bool> logged_unknown(false);
        if (!logged_unknown.exchange(true))
            LOGE("excecao desconhecida em reshade_hakux_list_json");
        return strdup("{\"ready\":false,\"loading\":false,\"active\":false,\"status\":\"falhou\",\"detail\":\"excecao\",\"effects\":[]}");
    }
}

/* Retry runtime creation from the last swapchain (UI: "Atualizar lista"
 * / after a shader re-download). Returns true when a runtime exists.
 * on_swapchain locks again internally (non-recursive mutex), so the
 * stored handle/info are copied out first. */
bool reshade_hakux_retry_create(void)
{
    try {
    VkSwapchainKHR sc;
    VkSwapchainCreateInfoKHR ci;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        if (g_runtime != nullptr) return true;
        if (g_last_sc == VK_NULL_HANDLE) return false;
        sc = g_last_sc;
        ci = g_last_ci;
    }
    reshade_hakux_on_swapchain(sc, &ci);
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_runtime != nullptr;
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_retry_create: %s (cadeia nativa continua)", e.what());
        return false;
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_retry_create (cadeia nativa continua)");
        return false;
    }
}

/* Recompile all effects from the search paths (UI: "Atualizar lista" /
 * after a shader re-download). The runtime's reload path only
 * re-loads effects it already knows, so a list that came up empty
 * would stay empty: drop the runtime (and its swapchain object) and
 * rebuild both from the stored swapchain instead — creation re-walks
 * the effect search paths, so new files are picked up. The preset
 * file keeps the user's technique/uniform choices. Returns true when
 * a runtime exists afterwards. */
bool reshade_hakux_reload_effects(void)
{
    try {
    VkSwapchainKHR sc;
    VkSwapchainCreateInfoKHR ci;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        if (g_runtime == nullptr || g_runtime_failed) return false;
        if (g_runtime->is_loading()) return false;
        if (g_last_sc == VK_NULL_HANDLE) return false;
        sc = g_last_sc;
        ci = g_last_ci;
        LOGI("reloading all effects from %s (runtime recreate)", g_shaders_dir.c_str());
        destroy_runtime_locked("reload");
    }
    /* on_swapchain locks again internally (non-recursive mutex). */
    reshade_hakux_on_swapchain(sc, &ci);
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_runtime != nullptr;
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_reload_effects: %s (cadeia nativa continua)", e.what());
        return false;
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_reload_effects (cadeia nativa continua)");
        return false;
    }
}

void reshade_hakux_set_technique(const char *effect_file,
                                 const char *technique, bool enabled)
{
    if (effect_file == nullptr || technique == nullptr) return;
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_runtime == nullptr || g_runtime->is_loading()) return;
    reshade::api::effect_technique tech = g_runtime->find_technique(effect_file, technique);
    if (tech.handle == 0) {
        /* The runtime may report the effect with a path prefix; retry
         * with the bare file stem. */
        const std::string stem = fs::path(effect_file).stem().string();
        if (stem != effect_file)
            tech = g_runtime->find_technique(stem.c_str(), technique);
    }
    if (tech.handle == 0) {
        LOGW("technique not found: %s / %s", effect_file, technique);
        return;
    }
    g_runtime->set_technique_state(tech, enabled);
    g_runtime->save_current_preset();
    nc_present_note_reshade_change();
    LOGI("technique %s / %s -> %s", effect_file, technique, enabled ? "on" : "off");
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_set_technique: %s", e.what());
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_set_technique");
    }
}

void reshade_hakux_set_uniform(const char *effect_file,
                               const char *variable, float value)
{
    if (effect_file == nullptr || variable == nullptr) return;
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_runtime == nullptr || g_runtime->is_loading()) return;
    reshade::api::effect_uniform_variable var =
        g_runtime->find_uniform_variable(effect_file, variable);
    if (var.handle == 0) {
        const std::string stem = fs::path(effect_file).stem().string();
        if (stem != effect_file)
            var = g_runtime->find_uniform_variable(stem.c_str(), variable);
    }
    if (var.handle == 0) {
        LOGW("uniform not found: %s / %s", effect_file, variable);
        return;
    }
    /* The concrete runtime's override has no default for array_index. */
    g_runtime->set_uniform_value_float(var, &value, 1, 0);
    /* No preset save here: sliders call this on every drag step. The
     * UI saves once when the drag ends (reshade_hakux_save_preset). */
    nc_present_note_reshade_change();
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_set_uniform: %s", e.what());
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_set_uniform");
    }
}

void reshade_hakux_save_preset(void)
{
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_runtime == nullptr || g_runtime->is_loading()) return;
    g_runtime->save_current_preset();
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_save_preset: %s", e.what());
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_save_preset");
    }
}

void reshade_hakux_reset(void)
{
    try {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_runtime == nullptr || g_runtime->is_loading()) return;
    /* See any_technique_enabled_locked: template overloads need the base. */
    reshade::api::effect_runtime *rt_api = g_runtime;
    rt_api->enumerate_techniques(nullptr,
        [](reshade::api::effect_runtime *rt, reshade::api::effect_technique tech) {
            rt->set_technique_state(tech, false);
            char effect_name[256] = {};
            rt->get_technique_effect_name(tech, effect_name);
            rt->enumerate_uniform_variables(effect_name,
                [](reshade::api::effect_runtime *urt, reshade::api::effect_uniform_variable var) {
                    urt->reset_uniform_value(var);
                });
        });
    g_runtime->save_current_preset();
    nc_present_note_reshade_change();
    LOGI("all techniques disabled, uniforms reset to defaults");
    } catch (const std::exception &e) {
        LOGE("excecao em reshade_hakux_reset: %s", e.what());
    } catch (...) {
        LOGE("excecao desconhecida em reshade_hakux_reset");
    }
}

} /* extern "C" */

/* ---- JNI: NativeCoreActivity companion object ---- */

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeList(JNIEnv *env, jclass)
{
    char *json = reshade_hakux_list_json();
    if (json == nullptr) return nullptr;
    jstring out = env->NewStringUTF(json);
    free(json);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeRetryCreate(JNIEnv *, jclass)
{
    return reshade_hakux_retry_create() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeReloadEffects(JNIEnv *, jclass)
{
    return reshade_hakux_reload_effects() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeSetTechnique(
    JNIEnv *env, jclass, jstring effect_file, jstring technique, jboolean enabled)
{
    if (effect_file == nullptr || technique == nullptr) return;
    const char *ef = env->GetStringUTFChars(effect_file, nullptr);
    const char *tn = env->GetStringUTFChars(technique, nullptr);
    if (ef != nullptr && tn != nullptr)
        reshade_hakux_set_technique(ef, tn, enabled == JNI_TRUE);
    if (ef != nullptr) env->ReleaseStringUTFChars(effect_file, ef);
    if (tn != nullptr) env->ReleaseStringUTFChars(technique, tn);
}

JNIEXPORT void JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeSetUniform(
    JNIEnv *env, jclass, jstring effect_file, jstring variable, jfloat value)
{
    if (effect_file == nullptr || variable == nullptr) return;
    const char *ef = env->GetStringUTFChars(effect_file, nullptr);
    const char *vn = env->GetStringUTFChars(variable, nullptr);
    if (ef != nullptr && vn != nullptr)
        reshade_hakux_set_uniform(ef, vn, value);
    if (ef != nullptr) env->ReleaseStringUTFChars(effect_file, ef);
    if (vn != nullptr) env->ReleaseStringUTFChars(variable, vn);
}

JNIEXPORT void JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeSavePreset(JNIEnv *, jclass)
{
    reshade_hakux_save_preset();
}

JNIEXPORT void JNICALL
Java_com_rfandango_haku_1x_NativeCoreActivity_nativeReshadeReset(JNIEnv *, jclass)
{
    reshade_hakux_reset();
}

} /* extern "C" */
