/*
 * hakuX <-> ReShade FX runtime bridge (round 2 wiring).
 *
 * Owns the ReShade runtime's Vulkan objects and ties them to the HLE
 * presenter's swapchain: the runtime is created when the swapchain is
 * created, destroyed before the swapchain's images go away, and runs
 * on_present() on every presented image (real frame first, then LSFG
 * generated frames) before vkQueuePresentKHR.
 *
 * The runtime renders into the current back buffer through its own
 * immediate command list; the caller must flush it with a wait
 * semaphore and present on the semaphore the flush signals. Calling
 * render_effects() directly on the HLE command buffer does NOT work:
 * the runtime only renders once per frame (its private
 * _effects_rendered_this_frame flag), so only on_present() covers
 * every image.
 *
 * Threading: every runtime call (present-side and JNI-side) is
 * serialized by one mutex in the manager. The runtime's own worker
 * threads (effect compilation) are its internal protocol and do not
 * take this mutex.
 *
 * The 4 native v1 effects (bloom, vibrance, color, vignette in
 * swapchain.c) stay the fallback: they run only while the runtime
 * has no technique enabled. When the runtime is active the native
 * chain is skipped (no stacking).
 */
#ifndef NATIVE_RESHADE_HAKUX_H
#define NATIVE_RESHADE_HAKUX_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

struct VkSwapchainCreateInfoKHR;
struct VkSwapchainKHR_T;
typedef struct VkSwapchainKHR_T *VkSwapchainKHR;

/* Called from make_swapchain after the swapchain, its images and the
 * output pipelines exist. Creates the ReShade device/queue impls (once
 * per process) and the swapchain impl + runtime for this swapchain.
 * The create info is copied; the caller may free it afterwards. */
void reshade_hakux_on_swapchain(VkSwapchainKHR sc,
                                const struct VkSwapchainCreateInfoKHR *ci);

/* Called before the swapchain's images or the swapchain itself are
 * destroyed (make_swapchain recreation, drop_window/surface loss).
 * Destroys the runtime and swapchain impl; the device/queue impls
 * live on for the next swapchain. Safe to call when nothing exists. */
void reshade_hakux_on_swapchain_gone(void);

/* True when the runtime exists, is initialized, the master switch is
 * on, and at least one technique is enabled. While true, the native
 * v1 post chain must be skipped (no stacking). Cheap: one
 * enumeration per call; returns false while effects are loading, so
 * the native chain stays in charge until the runtime is ready. */
bool reshade_hakux_active(void);

/* Runs the runtime's effects on one presented image, in present
 * order (generated frames first, then the real frame). Must be called
 * with the HLE queue lock held, after the frame command buffer was
 * submitted (its completion signalled by drawn_sem).
 *
 * - Calls runtime->on_present() for this image (its _swap_index is
 *   set to image_index first) and flushes the immediate command list
 *   waiting on drawn_sem.
 * - On return, *out_wait_sem is the semaphore the present must wait
 *   on: the runtime's signal semaphore when it rendered anything,
 *   drawn_sem otherwise. Returns true when the runtime rendered
 *   (the present must then wait on *out_wait_sem even in cpu_wait
 *   mode, or the compositor could read the image mid-render).
 * - Returns false (and leaves *out_wait_sem = drawn_sem) when the
 *   runtime is not active, not initialized, or rendered nothing.
 *   Never blocks the game: any failure degrades to the native chain
 *   (reshade_hakux_active() goes false on the next present). */
bool reshade_hakux_present_image(uint32_t image_index, uint64_t drawn_sem,
                                 uint64_t *out_wait_sem);

/* JNI surface (implemented here; declared in NativeCoreActivity.kt):
 * list the runtime's effects as JSON, set a technique's state, set a
 * float uniform, reset all techniques/uniforms to defaults. The list
 * is null while the runtime does not exist yet. */
char *reshade_hakux_list_json(void); /* malloc'd; the JNI side frees it */
void reshade_hakux_set_technique(const char *effect_file,
                                 const char *technique, bool enabled);
void reshade_hakux_set_uniform(const char *effect_file,
                               const char *variable, float value);
/* Save the current preset (techniques + uniforms) to ReShadePreset.ini.
 * Called by the UI once when a slider drag ends (set_uniform deliberately
 * does not save: it runs on every drag step). */
void reshade_hakux_save_preset(void);
void reshade_hakux_reset(void);

#ifdef __cplusplus
}
#endif

#endif /* NATIVE_RESHADE_HAKUX_H */
